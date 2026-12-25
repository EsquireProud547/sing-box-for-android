package io.nekohasekai.sfa.override

import io.nekohasekai.sfa.constant.ServiceMode
import io.nekohasekai.sfa.database.OverrideItem
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigCompilerTest {
    @Test
    fun disableAllOverridesSkipsUserOverridesButKeepsRootTunInjection() = runBlocking {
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
    fun disableAllOverridesNormalModeLeavesConfigUntouched() = runBlocking {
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
    fun vpnModeReinjectsTunWhenOverrideRemovesIt() = runBlocking {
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
}
