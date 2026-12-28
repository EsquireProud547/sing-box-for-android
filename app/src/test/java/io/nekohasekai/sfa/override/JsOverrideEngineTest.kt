package io.nekohasekai.sfa.override

import io.nekohasekai.sfa.constant.ServiceMode
import io.nekohasekai.sfa.database.OverrideItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class JsOverrideEngineTest {
    private class FakeJsRuntime(
        private val handler: (String, Long) -> String,
    ) : JsRuntime {
        var lastScript: String = ""
        var lastTimeoutMs: Long = 0L

        override suspend fun eval(script: String, timeoutMs: Long): String {
            lastScript = script
            lastTimeoutMs = timeoutMs
            return handler(script, timeoutMs)
        }
    }

    @Test
    fun `extractScriptOptions parses boolean options and policy groups`() = runBlocking {
        val runtime = FakeJsRuntime { _, _ ->
            """
            {
              "options": { "enableProxy": true, "blockAds": false, "ignoredString": "x" },
              "policyGroupOptions": ["enableProxy"]
            }
            """.trimIndent()
        }
        val meta = JsOverrideEngine.extractScriptOptions("var NARABOX_OPTIONS = {};", runtime)
        assertEquals(2_000L, runtime.lastTimeoutMs)
        assertTrue(runtime.lastScript.contains("return (function(console, deepMerge)"))
        assertTrue(runtime.lastScript.contains("function __nb_deepMerge"))
        assertEquals(listOf("enableProxy"), meta.policyGroupOptions)
        assertEquals(2, meta.options.size)
        assertEquals(ScriptOptionSchema("enableProxy", true, "policy"), meta.options[0])
        assertEquals(ScriptOptionSchema("blockAds", false, null), meta.options[1])
    }

    @Test
    fun `executeScript passes sanitized userOptionsJson, parses config and logs, and handles errors`() = runBlocking {
        val runtime = FakeJsRuntime { _, _ ->
            """
            {
              "ok": true,
              "config": { "log": { "level": "debug" } },
              "logs": [{ "level": "info", "message": "patched" }]
            }
            """.trimIndent()
        }
        val base = JsonObject(mapOf("log" to JsonObject(mapOf("level" to JsonPrimitive("info")))))
        val okRes = JsOverrideEngine.executeScript(
            config = base,
            scriptContent = "function main(cfg) { return cfg; }",
            userOptionsJson = "not-valid-json",
            contextMeta = mapOf("runMode" to ServiceMode.VPN),
            runtime = runtime,
        )
        assertNull(okRes.error)
        assertEquals("debug", okRes.config!!["log"]!!.jsonObject["level"]!!.jsonPrimitive.content)
        assertEquals(listOf(ScriptLogEntry("info", "patched")), okRes.logs)
        assertTrue(runtime.lastScript.contains("JSON.parse(\"{}\")"))

        val errRuntime = FakeJsRuntime { _, _ ->
            """{"ok": false, "logs": [{"level": "warn", "message": "oops"}], "error": "main() missing"}"""
        }
        val compiled = ConfigCompiler.compile(
            rawConfig = """{"outbounds":[{"type":"direct","tag":"direct"}]}""",
            overrides = listOf(
                OverrideEntry(
                    item = OverrideItem(name = "bad-js", type = OverrideItem.TYPE_JS, enabled = true),
                    content = "const x = 1;",
                ),
            ),
            tunParams = RuntimeTunParams(runMode = ServiceMode.NORMAL),
            jsRuntime = errRuntime,
        )
        assertTrue(compiled.error!!.contains("Script 'bad-js' error: main() missing"))
        assertEquals(1, compiled.logs.size)
    }

    @Test
    fun `executeScript returns original config unchanged for blank script`() = runBlocking {
        val base = JsonObject(mapOf("a" to JsonPrimitive(1)))
        val res = JsOverrideEngine.executeScript(
            config = base,
            scriptContent = "   ",
            runtime = FakeJsRuntime { _, _ -> error("should not eval blank script") },
        )
        assertNull(res.error)
        assertEquals(base, res.config)
    }

    @Test
    fun `executeScript isolates helper bindings in outer scope so user script can shadow console or deepMerge`() = runBlocking {
        val runtime = FakeJsRuntime { _, _ -> """{"ok": true, "config": {}, "logs": []}""" }
        JsOverrideEngine.executeScript(
            config = JsonObject(emptyMap()),
            scriptContent = "const console = {}; const deepMerge = () => ({}); function main(c) { return c; }",
            runtime = runtime,
        )
        assertTrue(runtime.lastScript.contains("return (function(console, deepMerge)"))
        assertTrue(runtime.lastScript.contains("return (function() {"))
        assertTrue(runtime.lastScript.contains("typeof __nb_res.then === 'function'"))
        assertTrue(runtime.lastScript.contains("Object.keys(__nb_userOpts).length > 0"))
    }

    @Test
    fun `executeScript and extractScriptOptions rethrow CancellationException`() = runBlocking {
        val cancellingRuntime = FakeJsRuntime { _, _ -> throw CancellationException("cancelled") }
        try {
            JsOverrideEngine.executeScript(
                config = JsonObject(emptyMap()),
                scriptContent = "function main(c) { return c; }",
                runtime = cancellingRuntime,
            )
            fail("Expected CancellationException to propagate from executeScript")
        } catch (_: CancellationException) {
        }

        try {
            JsOverrideEngine.extractScriptOptions("var NARABOX_OPTIONS = {};", cancellingRuntime)
            fail("Expected CancellationException to propagate from extractScriptOptions")
        } catch (_: CancellationException) {
        }
    }

    @Test
    fun `executeScript catches native Error without crashing caller`() = runBlocking {
        val crashingRuntime = FakeJsRuntime { _, _ -> throw AssertionError("native quickjs failure") }
        val res = JsOverrideEngine.executeScript(
            config = JsonObject(emptyMap()),
            scriptContent = "function main(c) { return c; }",
            runtime = crashingRuntime,
        )
        assertNull(res.config)
        assertTrue(res.error!!.contains("native quickjs failure"))
    }
}
