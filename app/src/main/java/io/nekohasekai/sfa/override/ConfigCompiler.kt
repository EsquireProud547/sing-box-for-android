package io.nekohasekai.sfa.override

import io.nekohasekai.sfa.database.OverrideItem
import kotlinx.serialization.json.JsonObject

data class OverrideEntry(
    val item: OverrideItem,
    val content: String,
)

data class CompileResult(
    val compiledJson: String,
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
        jsRuntime: JsRuntime = QuickJsRuntime,
        validator: ((String) -> Unit)? = null,
    ): CompileResult {
        if (disableAllOverrides) {
            val validationErr = validator?.let { check ->
                runCatching { check(rawConfig) }.exceptionOrNull()?.message
            }
            return CompileResult(
                compiledJson = rawConfig,
                error = validationErr,
            )
        }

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

        currentObj = RuntimeTunInjector.inject(currentObj, tunParams)
        val compiledJson = YamlJsonCodec.prettyJson(currentObj)

        val validationErr = validator?.let { check ->
            runCatching { check(compiledJson) }.exceptionOrNull()?.message
        }

        return CompileResult(
            compiledJson = compiledJson,
            logs = allLogs,
            appliedOverrideNames = appliedNames,
            error = validationErr,
        )
    }
}
