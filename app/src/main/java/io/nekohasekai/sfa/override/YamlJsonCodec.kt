package io.nekohasekai.sfa.override

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import org.snakeyaml.engine.v2.api.Dump
import org.snakeyaml.engine.v2.api.DumpSettings
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import org.snakeyaml.engine.v2.common.FlowStyle
import java.math.BigDecimal
import java.math.BigInteger

object YamlJsonCodec {
    val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
    }

    private val compactJsonCodec = Json {
        ignoreUnknownKeys = true
        prettyPrint = false
        encodeDefaults = true
    }

    private val loadSettings = LoadSettings.builder().build()
    private val dumpSettings = DumpSettings.builder()
        .setDefaultFlowStyle(FlowStyle.BLOCK)
        .build()

    /**
     * Strips `//` line comments, `/* ... */` block comments, and trailing commas
     * outside JSON string literals so sing-box JSONC configs parse cleanly.
     */
    fun stripJsonCommentsAndTrailingCommas(input: String): String {
        val noComments = StringBuilder(input.length)
        var i = 0
        var inString = false
        var escape = false
        while (i < input.length) {
            val c = input[i]
            if (inString) {
                noComments.append(c)
                if (escape) {
                    escape = false
                } else if (c == '\\') {
                    escape = true
                } else if (c == '"') {
                    inString = false
                }
                i++
                continue
            }
            if (c == '"') {
                inString = true
                noComments.append(c)
                i++
                continue
            }
            if (c == '/' && i + 1 < input.length) {
                val next = input[i + 1]
                if (next == '/') {
                    i += 2
                    while (i < input.length && input[i] != '\n') i++
                    continue
                }
                if (next == '*') {
                    i += 2
                    var closed = false
                    while (i + 1 < input.length) {
                        if (input[i] == '*' && input[i + 1] == '/') {
                            i += 2
                            closed = true
                            break
                        }
                        i++
                    }
                    if (!closed) {
                        throw IllegalArgumentException("Unterminated block comment in JSON")
                    }
                    // Preserve token separation where a block comment sat between adjacent tokens.
                    noComments.append(' ')
                    continue
                }
            }
            noComments.append(c)
            i++
        }

        // Remove trailing commas before } or ] outside strings
        val out = StringBuilder(noComments.length)
        i = 0
        inString = false
        escape = false
        while (i < noComments.length) {
            val c = noComments[i]
            if (inString) {
                out.append(c)
                if (escape) {
                    escape = false
                } else if (c == '\\') {
                    escape = true
                } else if (c == '"') {
                    inString = false
                }
                i++
                continue
            }
            if (c == '"') {
                inString = true
                out.append(c)
                i++
                continue
            }
            if (c == ',') {
                var j = i + 1
                while (j < noComments.length && noComments[j].isWhitespace()) j++
                if (j < noComments.length && (noComments[j] == '}' || noComments[j] == ']')) {
                    i++
                    continue
                }
            }
            out.append(c)
            i++
        }
        return out.toString()
    }

    fun parseConfigToJsonObject(content: String): JsonObject {
        val withoutBom = content.removePrefix("\uFEFF")
        val trimmed = withoutBom.trimStart()
        if (trimmed.isEmpty()) {
            return JsonObject(emptyMap())
        }
        val cleaned = if (trimmed.startsWith("{") || trimmed.startsWith("//") || trimmed.startsWith("/*")) {
            stripJsonCommentsAndTrailingCommas(withoutBom)
        } else {
            null
        }
        if (cleaned != null && cleaned.trim().isEmpty()) {
            return JsonObject(emptyMap())
        }
        val element = if (cleaned != null && cleaned.trimStart().startsWith("{")) {
            try {
                json.parseToJsonElement(cleaned)
            } catch (_: Exception) {
                // Valid YAML flow mappings (e.g. unquoted keys or single-quoted strings) also start with '{'.
                yamlToJsonElement(withoutBom)
            }
        } else {
            yamlToJsonElement(withoutBom)
        }
        if (element is JsonNull) {
            return JsonObject(emptyMap())
        }
        return element as? JsonObject
            ?: error("Configuration root must be a JSON/YAML object")
    }

    fun yamlToJsonElement(yaml: String): JsonElement {
        val loader = Load(loadSettings)
        val loaded = loader.loadFromString(yaml)
        return anyToJsonElement(loaded)
    }

    fun jsonElementToYaml(element: JsonElement): String {
        val dumper = Dump(dumpSettings)
        return dumper.dumpToString(jsonElementToAny(element))
    }

    fun prettyJson(element: JsonElement): String = json.encodeToString(JsonElement.serializer(), element)

    fun compactJson(element: JsonElement): String = compactJsonCodec.encodeToString(JsonElement.serializer(), element)

    @OptIn(ExperimentalSerializationApi::class)
    fun anyToJsonElement(value: Any?): JsonElement = when (value) {
        null -> JsonNull
        is JsonElement -> value
        is Boolean -> JsonPrimitive(value)
        is Byte -> JsonPrimitive(value.toInt())
        is Short -> JsonPrimitive(value.toInt())
        is Int -> JsonPrimitive(value)
        is Long -> JsonPrimitive(value)
        is Float -> if (value.isFinite()) JsonPrimitive(value) else JsonPrimitive(value.toString())
        is Double -> if (value.isFinite()) JsonPrimitive(value) else JsonPrimitive(value.toString())
        is BigInteger -> JsonUnquotedLiteral(value.toString())
        is BigDecimal -> JsonUnquotedLiteral(value.toPlainString())
        is Number -> {
            val d = value.toDouble()
            if (d.isFinite()) JsonPrimitive(d) else JsonPrimitive(value.toString())
        }
        is String -> JsonPrimitive(value)
        is Map<*, *> -> {
            val map = linkedMapOf<String, JsonElement>()
            for ((k, v) in value) {
                if (k != null) {
                    map[k.toString()] = anyToJsonElement(v)
                }
            }
            JsonObject(map)
        }
        is Iterable<*> -> JsonArray(value.map { anyToJsonElement(it) })
        is Array<*> -> JsonArray(value.map { anyToJsonElement(it) })
        else -> JsonPrimitive(value.toString())
    }

    fun jsonElementToAny(element: JsonElement): Any? = when (element) {
        JsonNull -> null
        is JsonPrimitive -> {
            if (element.isString) {
                element.content
            } else {
                element.booleanOrNull
                    ?: element.longOrNull
                    ?: element.content.toBigIntegerOrNull()
                    ?: element.doubleOrNull
                    ?: element.contentOrNull
            }
        }
        is JsonArray -> element.map { jsonElementToAny(it) }
        is JsonObject -> {
            val map = linkedMapOf<String, Any?>()
            for ((k, v) in element) {
                map[k] = jsonElementToAny(v)
            }
            map
        }
    }
}
