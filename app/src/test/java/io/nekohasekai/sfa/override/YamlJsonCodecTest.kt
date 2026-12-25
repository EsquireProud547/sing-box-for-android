package io.nekohasekai.sfa.override

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class YamlJsonCodecTest {
    @Test
    fun `stripJsonCommentsAndTrailingCommas handles comments and trailing commas`() {
        val raw = """
            {
              // line comment
              "log": {
                "level": "info", /* block comment */
              },
              "url": "https://example.com//path",
              "arr": [1, 2,],
            }
        """.trimIndent()
        val obj = YamlJsonCodec.parseConfigToJsonObject(raw)
        assertEquals("info", obj["log"]?.jsonObject?.get("level")?.jsonPrimitive?.content)
        assertEquals("https://example.com//path", obj["url"]?.jsonPrimitive?.content)
        assertEquals(2, obj["arr"]?.jsonArray?.size)
    }

    @Test
    fun `parseConfigToJsonObject handles UTF-8 BOM and leading comments in JSONC`() {
        val raw = "\uFEFF// header comment\n/* block */\n{ \"log\": { \"level\": \"debug\", } }"
        val obj = YamlJsonCodec.parseConfigToJsonObject(raw)
        assertEquals("debug", obj["log"]?.jsonObject?.get("level")?.jsonPrimitive?.content)
    }

    @Test
    fun `parseConfigToJsonObject parses YAML into JsonObject`() {
        val yaml = """
            log:
              level: warn
            inbounds:
              - type: tun
                tag: tun-in
                mtu: 9000
        """.trimIndent()
        val obj = YamlJsonCodec.parseConfigToJsonObject(yaml)
        assertEquals("warn", obj["log"]?.jsonObject?.get("level")?.jsonPrimitive?.content)
        val inbounds = obj["inbounds"]?.jsonArray
        assertTrue(inbounds != null && inbounds.size == 1)
        assertEquals(JsonPrimitive(9000), inbounds!![0].jsonObject["mtu"])

        val roundTripped = YamlJsonCodec.parseConfigToJsonObject(YamlJsonCodec.jsonElementToYaml(obj))
        assertEquals(obj, roundTripped)
    }

    @Test
    fun `parseConfigToJsonObject rejects non-object root`() {
        val result = runCatching { YamlJsonCodec.parseConfigToJsonObject("[1, 2, 3]") }
        assertTrue(result.isFailure)
    }
}
