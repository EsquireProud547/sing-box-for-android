package io.nekohasekai.sfa.override

import io.nekohasekai.sfa.constant.ServiceMode
import io.nekohasekai.sfa.database.OverrideItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ConfigCompilerTest {
    private class FakeJsRuntime(
        private val handler: (String, Long) -> String,
    ) : JsRuntime {
        override suspend fun eval(script: String, timeoutMs: Long): String = handler(script, timeoutMs)
    }

    @Test
    fun `disableAllOverrides skips user overrides but keeps Root TUN injection`() = runTest {
        val raw = """
            {
              "outbounds": [{"type": "direct", "tag": "direct"}],
              "route": {"rules": []}
            }
        """.trimIndent()
        val userOverride = OverrideEntry(
            item = OverrideItem(name = "user", type = OverrideItem.TYPE_JSON, enabled = true),
            content = """{"log":{"level":"debug"}}""",
        )
        val res = ConfigCompiler.compile(
            rawConfig = raw,
            overrides = listOf(userOverride),
            tunParams = RuntimeTunParams(
                runMode = ServiceMode.ROOT_TUN,
                autoRedirect = true,
                myUid = 10234,
            ),
            disableAllOverrides = true,
        )
        assertNull(res.error)
        assertTrue(res.appliedOverrideNames.isEmpty())
        val root = Json.parseToJsonElement(res.compiledJson).jsonObject
        assertNull(root["log"])
        val tun = root["inbounds"]!!.jsonArray.first().jsonObject
        assertEquals("tun", tun["type"]!!.jsonPrimitive.content)
        assertEquals("true", tun["auto_route"]!!.jsonPrimitive.content)
        assertEquals("true", tun["auto_redirect"]!!.jsonPrimitive.content)
        val excludeUids = tun["exclude_uid"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertTrue("10234" in excludeUids)
    }

    @Test
    fun `disableAllOverrides in NORMAL mode leaves base config untouched`() = runTest {
        val raw = """
            {
              "outbounds": [{"type": "direct", "tag": "direct"}],
              "route": {"rules": []}
            }
        """.trimIndent()
        val res = ConfigCompiler.compile(
            rawConfig = raw,
            overrides = emptyList(),
            tunParams = RuntimeTunParams(runMode = ServiceMode.NORMAL),
            disableAllOverrides = true,
        )
        assertNull(res.error)
        val root = Json.parseToJsonElement(res.compiledJson).jsonObject
        assertNull(root["inbounds"])
    }

    @Test
    fun `VPN mode reinjects TUN inbound when an override removes it`() = runTest {
        val raw = """
            {
              "inbounds": [{"type": "tun", "tag": "tun-in", "address": ["172.19.0.1/30"], "auto_route": true}],
              "outbounds": [{"type": "direct", "tag": "direct"}]
            }
        """.trimIndent()
        val stripTunOverride = OverrideEntry(
            item = OverrideItem(name = "strip-tun", type = OverrideItem.TYPE_JSON, enabled = true),
            content = """{"inbounds!": [{"type": "mixed", "tag": "mixed-in", "listen": "127.0.0.1", "listen_port": 7890}]}""",
        )
        val res = ConfigCompiler.compile(
            rawConfig = raw,
            overrides = listOf(stripTunOverride),
            tunParams = RuntimeTunParams(
                runMode = ServiceMode.VPN,
                ensureTunInbound = true,
            ),
        )
        assertNull(res.error)
        val inbounds = Json.parseToJsonElement(res.compiledJson).jsonObject["inbounds"]!!.jsonArray
        assertEquals(2, inbounds.size)
        assertEquals("tun", inbounds[0].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("mixed", inbounds[1].jsonObject["type"]!!.jsonPrimitive.content)
    }

    @Test
    fun `compile applies JSON, YAML, and JS overrides in order and skips disabled entries`() = runTest {
        val raw = """{"log":{"level":"info"},"outbounds":[{"type":"direct","tag":"direct"}]}"""
        val jsRuntime = FakeJsRuntime { _, _ ->
            """{"ok":true,"config":{"log":{"level":"error","timestamp":true},"outbounds":[{"type":"direct","tag":"direct"}]},"logs":[{"level":"info","message":"js-ran"}]}"""
        }
        val res = ConfigCompiler.compile(
            rawConfig = raw,
            overrides = listOf(
                OverrideEntry(
                    item = OverrideItem(name = "disabled-json", type = OverrideItem.TYPE_JSON, enabled = false),
                    content = """{"log":{"level":"panic"}}""",
                ),
                OverrideEntry(
                    item = OverrideItem(name = "json-step", type = OverrideItem.TYPE_JSON, enabled = true),
                    content = """{"log":{"level":"warn"}}""",
                ),
                OverrideEntry(
                    item = OverrideItem(name = "yaml-step", type = OverrideItem.TYPE_YAML, enabled = true),
                    content = "log:\n  timestamp: true\n",
                ),
                OverrideEntry(
                    item = OverrideItem(name = "js-step", type = OverrideItem.TYPE_JS, enabled = true),
                    content = "function main(c) { return c; }",
                ),
            ),
            tunParams = RuntimeTunParams(runMode = ServiceMode.NORMAL),
            jsRuntime = jsRuntime,
        )
        assertNull(res.error)
        assertEquals(listOf("json-step", "yaml-step", "js-step"), res.appliedOverrideNames)
        assertEquals(listOf(ScriptLogEntry("info", "js-ran")), res.logs)
        val logObj = Json.parseToJsonElement(res.compiledJson).jsonObject["log"]!!.jsonObject
        assertEquals("error", logObj["level"]!!.jsonPrimitive.content)
        assertEquals("true", logObj["timestamp"]!!.jsonPrimitive.content)
    }

    @Test
    fun `compile stops at failing override while preserving prior logs and maps validator errors`() = runTest {
        val raw = """{"outbounds":[{"type":"direct","tag":"direct"}]}"""
        val jsRuntime = FakeJsRuntime { _, _ ->
            """{"ok":true,"config":{"outbounds":[{"type":"direct","tag":"direct"}]},"logs":[{"level":"info","message":"step1"}]}"""
        }
        val parseErr = ConfigCompiler.compile(
            rawConfig = raw,
            overrides = listOf(
                OverrideEntry(
                    item = OverrideItem(name = "good-js", type = OverrideItem.TYPE_JS, enabled = true),
                    content = "function main(c) { return c; }",
                ),
                OverrideEntry(
                    item = OverrideItem(name = "bad-yaml", type = OverrideItem.TYPE_YAML, enabled = true),
                    content = "[1, 2, 3]",
                ),
            ),
            tunParams = RuntimeTunParams(runMode = ServiceMode.NORMAL),
            jsRuntime = jsRuntime,
        )
        assertTrue(parseErr.error!!.contains("Override 'bad-yaml' parse error"))
        assertEquals(listOf("good-js"), parseErr.appliedOverrideNames)
        assertEquals(listOf(ScriptLogEntry("info", "step1")), parseErr.logs)

        val validationErr = ConfigCompiler.compile(
            rawConfig = raw,
            overrides = emptyList(),
            tunParams = RuntimeTunParams(runMode = ServiceMode.NORMAL),
            validator = { throw IllegalArgumentException("invalid route rule") },
        )
        assertEquals("invalid route rule", validationErr.error)
    }

    @Test
    fun `compile emits compact JSON when prettyPrint is false`() = runTest {
        val raw = """
            {
              "outbounds": [{"type": "direct", "tag": "direct"}],
              "route": {"rules": []}
            }
        """.trimIndent()
        val pretty = ConfigCompiler.compile(
            rawConfig = raw,
            overrides = emptyList(),
            tunParams = RuntimeTunParams(runMode = ServiceMode.NORMAL),
            prettyPrint = true,
        )
        val compact = ConfigCompiler.compile(
            rawConfig = raw,
            overrides = emptyList(),
            tunParams = RuntimeTunParams(runMode = ServiceMode.NORMAL),
            prettyPrint = false,
        )
        assertNull(compact.error)
        assertTrue(pretty.compiledJson.contains("\n"))
        assertTrue(!compact.compiledJson.contains("\n"))
        assertEquals(
            Json.parseToJsonElement(pretty.compiledJson),
            Json.parseToJsonElement(compact.compiledJson),
        )
    }

    @Test
    fun `compile reports non-null error when validator throws exception with null message and rethrows cancellation`() = runTest {
        val raw = """{"outbounds":[{"type":"direct","tag":"direct"}]}"""
        val nullMsgErr = ConfigCompiler.compile(
            rawConfig = raw,
            overrides = emptyList(),
            tunParams = RuntimeTunParams(runMode = ServiceMode.NORMAL),
            validator = { throw IllegalStateException() },
        )
        assertNotNull(nullMsgErr.error)
        assertTrue(nullMsgErr.error!!.contains("IllegalStateException"))

        try {
            ConfigCompiler.compile(
                rawConfig = raw,
                overrides = emptyList(),
                tunParams = RuntimeTunParams(runMode = ServiceMode.NORMAL),
                validator = { throw CancellationException("canceled") },
            )
            fail("Expected CancellationException to propagate")
        } catch (_: CancellationException) {
        }
    }

    @Test
    fun `compile exposes compiledObject so callers can extract local proxy without reparsing`() = runTest {
        val raw = """
            {
              "inbounds": [
                { "type": "tun", "tag": "tun-in", "address": ["172.19.0.1/30"], "auto_route": true }
              ],
              "outbounds": [
                { "type": "direct", "tag": "direct" }
              ]
            }
        """.trimIndent()
        val compiled = ConfigCompiler.compile(
            rawConfig = raw,
            overrides = emptyList(),
            tunParams = RuntimeTunParams(runMode = ServiceMode.NORMAL),
            prettyPrint = false,
        )
        assertNull(compiled.error)
        assertNotNull(compiled.compiledObject)
        assertEquals(
            "127.0.0.1" to 2080,
            RuntimeConfigHelper.extractLocalProxyEndpoint(compiled.compiledObject!!),
        )
        assertEquals(
            "127.0.0.1" to 2080,
            RuntimeConfigHelper.extractLocalProxyEndpoint(compiled.compiledJson),
        )
    }
}
