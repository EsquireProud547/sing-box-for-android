package io.nekohasekai.sfa.override

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal
import java.math.BigInteger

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

    @Test
    fun `parseConfigToJsonObject returns empty object for comments-only YAML and JSONC`() {
        assertEquals(0, YamlJsonCodec.parseConfigToJsonObject("# comment only\n# second line\n").size)
        assertEquals(0, YamlJsonCodec.parseConfigToJsonObject("// line comment\n/* block comment */\n").size)
    }

    @Test
    fun `anyToJsonElement preserves BigInteger and BigDecimal precision`() {
        val bigInt = BigInteger("922337203685477580712345")
        val bigDec = BigDecimal("12345678901234567890.123456789")
        val obj = YamlJsonCodec.parseConfigToJsonObject(
            "big_int: 922337203685477580712345\n",
        )
        assertEquals("922337203685477580712345", obj["big_int"]?.jsonPrimitive?.content)
        assertEquals(bigInt.toString(), YamlJsonCodec.anyToJsonElement(bigInt).jsonPrimitive.content)
        assertEquals(bigDec.toPlainString(), YamlJsonCodec.anyToJsonElement(bigDec).jsonPrimitive.content)
    }

    @Test
    fun `stripJsonCommentsAndTrailingCommas preserves token separation for block comments and rejects unterminated comments`() {
        val stripped = YamlJsonCodec.stripJsonCommentsAndTrailingCommas("{\"a\":1/*c*/, \"b\":/*sep*/true}")
        val obj = YamlJsonCodec.parseConfigToJsonObject(stripped)
        assertEquals("1", obj["a"]?.jsonPrimitive?.content)
        assertEquals("true", obj["b"]?.jsonPrimitive?.content)

        val unterminated = runCatching {
            YamlJsonCodec.stripJsonCommentsAndTrailingCommas("{\"a\": 1 /* unclosed")
        }
        assertTrue(unterminated.isFailure)
    }

    @Test
    fun `jsonElementToAny preserves BigInteger above Long MAX_VALUE`() {
        val obj = YamlJsonCodec.parseConfigToJsonObject("big: 922337203685477580712345\n")
        val value = YamlJsonCodec.jsonElementToAny(obj["big"]!!)
        assertEquals(BigInteger("922337203685477580712345"), value)
    }

    @Test
    fun `non-finite YAML floats serialize cleanly without JsonEncodingException`() {
        val obj = YamlJsonCodec.parseConfigToJsonObject(
            """
            pos_inf: .inf
            neg_inf: -.inf
            not_num: .nan
            """.trimIndent(),
        )
        val json = YamlJsonCodec.compactJson(obj)
        assertTrue(json.contains("Infinity"))
        assertTrue(json.contains("NaN"))
    }

    @Test
    fun `parseConfigToJsonObject falls back to YAML for flow mappings starting with brace`() {
        val obj = YamlJsonCodec.parseConfigToJsonObject("{ log: { level: 'info' }, outbounds: [ { type: direct, tag: direct } ] }")
        assertEquals("info", obj["log"]!!.jsonObject["level"]!!.jsonPrimitive.content)
        assertEquals("direct", obj["outbounds"]!!.jsonArray[0].jsonObject["tag"]!!.jsonPrimitive.content)
    }
}
