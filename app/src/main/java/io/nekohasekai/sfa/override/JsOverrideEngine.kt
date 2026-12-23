package io.nekohasekai.sfa.override

import com.dokar.quickjs.quickJs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withTimeout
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
        val result = withTimeout(timeoutMs + 1_000L) {
            quickJs(Dispatchers.Default) {
                memoryLimit = 64L * 1024L * 1024L
                maxStackSize = 512L * 1024L
                evaluationTimeoutMillis = timeoutMs
                evaluate<String>(script)
            }
        }
        return result
    }
}

object JsOverrideEngine {
    private val json = Json { ignoreUnknownKeys = true }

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
              var console = { log: function(){}, info: function(){}, warn: function(){}, error: function(){}, debug: function(){} };
              try {
                $scriptContent
                var opts = {};
                if (typeof NARABOX_OPTIONS !== 'undefined' && NARABOX_OPTIONS && typeof NARABOX_OPTIONS === 'object') {
                  Object.assign(opts, NARABOX_OPTIONS);
                }
                if (typeof ruleOptionsEnable !== 'undefined' && ruleOptionsEnable && typeof ruleOptionsEnable === 'object') {
                  Object.assign(opts, ruleOptionsEnable);
                }
                var policyGroups = [];
                var compat = (typeof Compatible_With_NaraBox !== 'undefined' && Compatible_With_NaraBox)
                  || (typeof Compatible_With_Bettbox !== 'undefined' && Compatible_With_Bettbox);
                if (compat && Array.isArray(compat.policyGroupOptions)) {
                  policyGroups = compat.policyGroupOptions.map(String);
                }
                return JSON.stringify({ options: opts, policyGroupOptions: policyGroups });
              } catch (e) {
                return JSON.stringify({ options: {}, policyGroupOptions: [] });
              }
            })()
        """.trimIndent()
        return runCatching {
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
        }.getOrDefault(ScriptMetadata())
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
              var __logs = [];
              function __formatArgs(args) {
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
              var console = {
                log: function() { __logs.push({ level: 'info', message: __formatArgs(arguments) }); },
                info: function() { __logs.push({ level: 'info', message: __formatArgs(arguments) }); },
                warn: function() { __logs.push({ level: 'warn', message: __formatArgs(arguments) }); },
                error: function() { __logs.push({ level: 'error', message: __formatArgs(arguments) }); },
                debug: function() { __logs.push({ level: 'debug', message: __formatArgs(arguments) }); }
              };
              function deepMerge(target, patch) {
                if (!target || typeof target !== 'object' || Array.isArray(target)) return patch;
                if (!patch || typeof patch !== 'object' || Array.isArray(patch)) return patch;
                var out = Object.assign({}, target);
                var keys = Object.keys(patch);
                for (var i = 0; i < keys.length; i++) {
                  var k = keys[i];
                  if (patch[k] && typeof patch[k] === 'object' && !Array.isArray(patch[k]) &&
                      out[k] && typeof out[k] === 'object' && !Array.isArray(out[k])) {
                    out[k] = deepMerge(out[k], patch[k]);
                  } else {
                    out[k] = patch[k];
                  }
                }
                return out;
              }
              try {
                $scriptContent
                var __userOpts = JSON.parse($userOptsJsonString);
                if (typeof NARABOX_OPTIONS !== 'undefined' && NARABOX_OPTIONS && typeof NARABOX_OPTIONS === 'object') {
                  Object.assign(NARABOX_OPTIONS, __userOpts);
                }
                if (typeof ruleOptionsEnable !== 'undefined' && ruleOptionsEnable && typeof ruleOptionsEnable === 'object') {
                  Object.assign(ruleOptionsEnable, __userOpts);
                }
                if (typeof main !== 'function') {
                  return JSON.stringify({ ok: false, logs: __logs, error: 'Override script must define main(config, ctx)' });
                }
                var __cfg = JSON.parse($configJsonString);
                var __ctx = JSON.parse($contextJsonString);
                var __res = main(__cfg, __ctx);
                if (__res === undefined || __res === null) {
                  __res = __cfg;
                }
                if (typeof __res !== 'object' || Array.isArray(__res)) {
                  return JSON.stringify({ ok: false, logs: __logs, error: 'main() must return a config object' });
                }
                return JSON.stringify({ ok: true, config: __res, logs: __logs });
              } catch (e) {
                return JSON.stringify({ ok: false, logs: __logs, error: String(e && e.stack ? e.stack : e) });
              }
            })()
        """.trimIndent()

        return try {
            val raw = runtime.eval(wrapper, timeoutMs = 10_000L)
            val parsed = json.decodeFromString(RawScriptResult.serializer(), raw)
            if (parsed.ok && parsed.config != null) {
                ScriptExecutionResult(config = parsed.config, logs = parsed.logs)
            } else {
                ScriptExecutionResult(logs = parsed.logs, error = parsed.error ?: "Unknown script error")
            }
        } catch (e: Exception) {
            ScriptExecutionResult(error = e.message ?: e.toString())
        }
    }
}
