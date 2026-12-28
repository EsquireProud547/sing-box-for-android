package io.nekohasekai.sfa.override

import io.nekohasekai.sfa.database.OverrideItem
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject

data class OverrideEntry(
    val item: OverrideItem,
    val content: String,
)

data class CompileResult(
    val compiledJson: String,
    val compiledObject: JsonObject? = null,
    val logs: List<ScriptLogEntry> = emptyList(),
    val appliedOverrideNames: List<String> = emptyList(),
    val error: String? = null,
)

object ConfigCompiler {
    suspend fun compile(
        rawConfig: String,
        overrides: List<OverrideEntry>,
        tunParams: RuntimeTunParams,
        disableAllOverrides: Boolean = false,
        prettyPrint: Boolean = true,
        jsRuntime: JsRuntime = QuickJsRuntime,
        validator: ((String) -> Unit)? = null,
    ): CompileResult {
        var currentObj: JsonObject = try {
            YamlJsonCodec.parseConfigToJsonObject(rawConfig)
        } catch (e: Exception) {
            return CompileResult(
                compiledJson = rawConfig,
                error = "Parse base config failed: ${e.message}",
            )
        }

        val allLogs = mutableListOf<ScriptLogEntry>()
        val appliedNames = mutableListOf<String>()

        if (!disableAllOverrides) {
            val contextMeta = mapOf(
                "runMode" to tunParams.runMode,
                "ipv6" to tunParams.ipv6Enabled,
                "mtu" to tunParams.mtu,
            )

            for (entry in overrides) {
                if (!entry.item.enabled || entry.content.isBlank()) continue
                when (entry.item.type) {
                    OverrideItem.TYPE_YAML, OverrideItem.TYPE_JSON -> {
                        val patchObj = try {
                            YamlJsonCodec.parseConfigToJsonObject(entry.content)
                        } catch (e: Exception) {
                            return CompileResult(
                                compiledJson = YamlJsonCodec.prettyJson(currentObj),
                                logs = allLogs,
                                appliedOverrideNames = appliedNames,
                                error = "Override '${entry.item.name}' parse error: ${e.message}",
                            )
                        }
                        currentObj = DeclarativePatcher.applyPatch(currentObj, patchObj)
                        appliedNames.add(entry.item.name)
                    }
                    OverrideItem.TYPE_JS -> {
                        val res = JsOverrideEngine.executeScript(
                            config = currentObj,
                            scriptContent = entry.content,
                            userOptionsJson = entry.item.scriptOptionsJson,
                            contextMeta = contextMeta,
                            runtime = jsRuntime,
                        )
                        allLogs.addAll(res.logs)
                        if (res.error != null || res.config == null) {
                            return CompileResult(
                                compiledJson = YamlJsonCodec.prettyJson(currentObj),
                                logs = allLogs,
                                appliedOverrideNames = appliedNames,
                                error = "Script '${entry.item.name}' error: ${res.error}",
                            )
                        }
                        currentObj = res.config
                        appliedNames.add(entry.item.name)
                    }
                }
            }
        }

        // Always run RuntimeTunInjector so ROOT_TUN keeps auto_route/exclude_uid/default_mark/auto_redirect
        // even when user overrides are disabled. NORMAL mode returns the base object unchanged.
        currentObj = RuntimeTunInjector.inject(currentObj, tunParams)
        val compiledJson = if (prettyPrint) {
            YamlJsonCodec.prettyJson(currentObj)
        } else {
            YamlJsonCodec.compactJson(currentObj)
        }

        val validationErr = validator?.let { check ->
            try {
                check(compiledJson)
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                e.message ?: e.toString()
            }
        }

        return CompileResult(
            compiledJson = compiledJson,
            compiledObject = currentObj,
            logs = allLogs,
            appliedOverrideNames = appliedNames,
            error = validationErr,
        )
    }
}
