package io.nekohasekai.sfa.override

import com.dokar.quickjs.quickJs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

@Serializable
data class ScriptLogEntry(
    val level: String,
    val message: String,
)

data class ScriptOptionSchema(
    val key: String,
    val defaultValue: Boolean,
    val group: String? = null,
)

data class ScriptMetadata(
    val options: List<ScriptOptionSchema> = emptyList(),
    val policyGroupOptions: List<String> = emptyList(),
)

data class ScriptExecutionResult(
    val config: JsonObject? = null,
    val logs: List<ScriptLogEntry> = emptyList(),
    val error: String? = null,
)

interface JsRuntime {
    suspend fun eval(script: String, timeoutMs: Long = 10_000L): String
}

object QuickJsRuntime : JsRuntime {
    override suspend fun eval(script: String, timeoutMs: Long): String {
        // quickJs(dispatcher, block) is a non-suspend block; coroutine withTimeout alone cannot
        // preempt a blocking native JS_Eval. Setting native evaluationTimeoutMillis makes QuickJS's
        // own interrupt handler abort runaway scripts on the engine thread.
        // Use withTimeoutOrNull instead of catching TimeoutCancellationException so an outer
        // coroutine timeout is never swallowed or converted to IllegalStateException.
        return withTimeoutOrNull(timeoutMs + 1_000L) {
            quickJs(Dispatchers.Default) {
                memoryLimit = 64L * 1024L * 1024L
                maxStackSize = 512L * 1024L
                evaluationTimeoutMillis = timeoutMs
                evaluate<String>(script)
            }
        } ?: throw IllegalStateException("JavaScript override execution timed out (${timeoutMs}ms)")
    }
}

object JsOverrideEngine {
    private val json = Json { ignoreUnknownKeys = true }
    private const val MAX_RESULT_CHARS = 8 * 1024 * 1024

    private const val DEEP_MERGE_JS = """
              function __nb_deepMerge(target, patch) {
                if (!target || typeof target !== 'object' || Array.isArray(target)) return patch;
                if (!patch || typeof patch !== 'object' || Array.isArray(patch)) return patch;
                var out = Object.assign({}, target);
                var keys = Object.keys(patch);
                for (var i = 0; i < keys.length; i++) {
                  var k = keys[i];
                  if (patch[k] && typeof patch[k] === 'object' && !Array.isArray(patch[k]) &&
                      out[k] && typeof out[k] === 'object' && !Array.isArray(out[k])) {
                    out[k] = __nb_deepMerge(out[k], patch[k]);
                  } else {
                    out[k] = patch[k];
                  }
                }
                return out;
              }
    """

    @Serializable
    private data class RawScriptResult(
        val ok: Boolean,
        val config: JsonObject? = null,
        val logs: List<ScriptLogEntry> = emptyList(),
        val error: String? = null,
    )

    suspend fun extractScriptOptions(
        scriptContent: String,
        runtime: JsRuntime = QuickJsRuntime,
    ): ScriptMetadata {
        if (scriptContent.isBlank()) return ScriptMetadata()
        val wrapper = """
            (function() {
              var __nb_console = { log: function(){}, info: function(){}, warn: function(){}, error: function(){}, debug: function(){} };
              $DEEP_MERGE_JS
              return (function(console, deepMerge) {
                return (function() {
                  try {
                    $scriptContent
                    var __nb_opts = {};
                    if (typeof NARABOX_OPTIONS !== 'undefined' && NARABOX_OPTIONS && typeof NARABOX_OPTIONS === 'object') {
                      Object.assign(__nb_opts, NARABOX_OPTIONS);
                    }
                    if (typeof ruleOptionsEnable !== 'undefined' && ruleOptionsEnable && typeof ruleOptionsEnable === 'object') {
                      Object.assign(__nb_opts, ruleOptionsEnable);
                    }
                    var __nb_policyGroups = [];
                    var __nb_compat = (typeof Compatible_With_NaraBox !== 'undefined' && Compatible_With_NaraBox)
                      || (typeof Compatible_With_Bettbox !== 'undefined' && Compatible_With_Bettbox);
                    if (__nb_compat && Array.isArray(__nb_compat.policyGroupOptions)) {
                      __nb_policyGroups = __nb_compat.policyGroupOptions.map(String);
                    }
                    return JSON.stringify({ options: __nb_opts, policyGroupOptions: __nb_policyGroups });
                  } catch (__nb_e) {
                    return JSON.stringify({ options: {}, policyGroupOptions: [] });
                  }
                })();
              })(__nb_console, __nb_deepMerge);
            })()
        """.trimIndent()
        return try {
            val raw = runtime.eval(wrapper, timeoutMs = 2_000L)
            val root = json.parseToJsonElement(raw).jsonObject
            val policyGroups = root["policyGroupOptions"]?.jsonArray?.mapNotNull {
                it.jsonPrimitive.content
            } ?: emptyList()
            val policySet = policyGroups.toSet()
            val optsObj = root["options"]?.jsonObject ?: JsonObject(emptyMap())
            val options = optsObj.entries.mapNotNull { (k, v) ->
                val boolVal = (v as? JsonPrimitive)?.booleanOrNull ?: return@mapNotNull null
                ScriptOptionSchema(
                    key = k,
                    defaultValue = boolVal,
                    group = if (k in policySet) "policy" else null,
                )
            }
            ScriptMetadata(options = options, policyGroupOptions = policyGroups)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            ScriptMetadata()
        }
    }

    suspend fun executeScript(
        config: JsonObject,
        scriptContent: String,
        userOptionsJson: String = "{}",
        contextMeta: Map<String, Any?> = emptyMap(),
        runtime: JsRuntime = QuickJsRuntime,
    ): ScriptExecutionResult {
        if (scriptContent.isBlank()) {
            return ScriptExecutionResult(config = config)
        }
        val configJsonString = JsonPrimitive(JsonObject(config).toString()).toString()
        val sanitizedUserOpts = runCatching {
            val elem = json.parseToJsonElement(userOptionsJson.ifBlank { "{}" })
            if (elem is JsonObject) elem.toString() else "{}"
        }.getOrDefault("{}")
        val userOptsJsonString = JsonPrimitive(sanitizedUserOpts).toString()
        val contextJsonString = JsonPrimitive(YamlJsonCodec.anyToJsonElement(contextMeta).toString()).toString()

        val wrapper = """
            (function() {
              var __nb_logs = [];
              var __nb_maxLogs = 200;
              var __nb_maxLogLen = 512;
              function __nb_pushLog(level, args) {
                if (__nb_logs.length >= __nb_maxLogs) return;
                var msg = __nb_formatArgs(args);
                if (msg.length > __nb_maxLogLen) msg = msg.slice(0, __nb_maxLogLen) + '...';
                __nb_logs.push({ level: level, message: msg });
              }
              function __nb_formatArgs(args) {
                var out = [];
                for (var i = 0; i < args.length; i++) {
                  var a = args[i];
                  if (typeof a === 'string') out.push(a);
                  else {
                    try { out.push(JSON.stringify(a)); } catch (_) { out.push(String(a)); }
                  }
                }
                return out.join(' ');
              }
              var __nb_console = {
                log: function() { __nb_pushLog('info', arguments); },
                info: function() { __nb_pushLog('info', arguments); },
                warn: function() { __nb_pushLog('warn', arguments); },
                error: function() { __nb_pushLog('error', arguments); },
                debug: function() { __nb_pushLog('debug', arguments); }
              };
              $DEEP_MERGE_JS
              return (function(console, deepMerge) {
                return (function() {
                  try {
                    $scriptContent
                    var __nb_userOpts = JSON.parse($userOptsJsonString);
                    var __nb_hasUserOpts = __nb_userOpts && typeof __nb_userOpts === 'object' && Object.keys(__nb_userOpts).length > 0;
                    if (__nb_hasUserOpts && typeof NARABOX_OPTIONS !== 'undefined' && NARABOX_OPTIONS && typeof NARABOX_OPTIONS === 'object') {
                      Object.assign(NARABOX_OPTIONS, __nb_userOpts);
                    }
                    if (__nb_hasUserOpts && typeof ruleOptionsEnable !== 'undefined' && ruleOptionsEnable && typeof ruleOptionsEnable === 'object') {
                      Object.assign(ruleOptionsEnable, __nb_userOpts);
                    }
                    if (typeof main !== 'function') {
                      return JSON.stringify({ ok: false, logs: __nb_logs, error: 'Override script must define main(config, ctx)' });
                    }
                    var __nb_cfg = JSON.parse($configJsonString);
                    var __nb_ctx = JSON.parse($contextJsonString);
                    var __nb_res = main(__nb_cfg, __nb_ctx);
                    if (__nb_res && typeof __nb_res.then === 'function') {
                      return JSON.stringify({ ok: false, logs: __nb_logs, error: 'async main() is not supported; return config synchronously' });
                    }
                    if (__nb_res === undefined || __nb_res === null) {
                      __nb_res = __nb_cfg;
                    }
                    if (typeof __nb_res !== 'object' || Array.isArray(__nb_res)) {
                      return JSON.stringify({ ok: false, logs: __nb_logs, error: 'main() must return a config object' });
                    }
                    return JSON.stringify({ ok: true, config: __nb_res, logs: __nb_logs });
                  } catch (__nb_e) {
                    return JSON.stringify({ ok: false, logs: __nb_logs, error: String(__nb_e && __nb_e.stack ? __nb_e.stack : __nb_e) });
                  }
                })();
              })(__nb_console, __nb_deepMerge);
            })()
        """.trimIndent()

        return try {
            val raw = runtime.eval(wrapper, timeoutMs = 10_000L)
            if (raw.length > MAX_RESULT_CHARS) {
                return ScriptExecutionResult(error = "Override script output exceeded maximum allowed size")
            }
            val parsed = json.decodeFromString(RawScriptResult.serializer(), raw)
            if (parsed.ok && parsed.config != null) {
                ScriptExecutionResult(config = parsed.config, logs = parsed.logs)
            } else {
                ScriptExecutionResult(logs = parsed.logs, error = parsed.error ?: "Unknown script error")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            ScriptExecutionResult(error = e.message ?: e.toString())
        }
    }
}
