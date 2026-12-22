package io.nekohasekai.sfa.override

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

class ProfileMergerTest {
    @Test
    fun `merge combines outbounds, deduplicates identical nodes, and updates selector`() {
        val p1 = """
            {
              "outbounds": [
                { "type": "selector", "tag": "proxy", "outbounds": ["nodeA"] },
                { "type": "socks", "tag": "nodeA", "server": "1.1.1.1", "server_port": 1080 },
                { "type": "direct", "tag": "direct" }
              ]
            }
        """.trimIndent()
        val p2 = """
            {
              "outbounds": [
                { "type": "socks", "tag": "dupA", "server": "1.1.1.1", "server_port": 1080 },
                { "type": "socks", "tag": "nodeB", "server": "2.2.2.2", "server_port": 1080 }
              ]
            }
        """.trimIndent()

        val merged = YamlJsonCodec.parseConfigToJsonObject(
            ProfileMerger.merge(listOf("Sub1" to p1, "Sub2" to p2), addPrefix = true, deduplicate = true),
        )
        val outbounds = merged["outbounds"]!!.jsonArray
        val tags = outbounds.map { it.jsonObject["tag"]!!.jsonPrimitive.content }
        assertEquals(listOf("proxy", "direct", "[Sub1] nodeA", "[Sub2] nodeB"), tags)
        val selectorMembers = outbounds[0].jsonObject["outbounds"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("[Sub1] nodeA", "[Sub2] nodeB"), selectorMembers)
    }

    @Test
    fun `merge preserves custom built-in tags, remaps detour and default, and avoids group tag collision`() {
        val p1 = """
            {
              "outbounds": [
                { "type": "selector", "tag": "proxy", "default": "nodeA", "outbounds": ["nodeA", "DIRECT"] },
                { "type": "selector", "tag": "final", "outbounds": ["proxy", "DIRECT"] },
                { "type": "socks", "tag": "nodeA", "server": "1.1.1.1", "server_port": 1080 },
                { "type": "socks", "tag": "chainA", "server": "3.3.3.3", "server_port": 1080, "detour": "nodeA" },
                { "type": "direct", "tag": "DIRECT" }
              ]
            }
        """.trimIndent()
        val p2 = """
            {
              "outbounds": [
                { "type": "socks", "tag": "proxy", "server": "2.2.2.2", "server_port": 1080 }
              ]
            }
        """.trimIndent()

        val merged = YamlJsonCodec.parseConfigToJsonObject(
            ProfileMerger.merge(listOf("Sub1" to p1, "Sub2" to p2), addPrefix = false, deduplicate = true),
        )
        val outbounds = merged["outbounds"]!!.jsonArray.associateBy { it.jsonObject["tag"]!!.jsonPrimitive.content }
        // Group tag "proxy" did not collide with node "proxy" from Sub2 -> renamed to "proxy (2)"
        assertEquals(true, outbounds.containsKey("proxy (2)"))
        // Group "proxy" preserved custom built-in "DIRECT" and kept valid default
        val proxyGroup = outbounds["proxy"]!!.jsonObject
        assertEquals("nodeA", proxyGroup["default"]!!.jsonPrimitive.content)
        val proxyMembers = proxyGroup["outbounds"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("DIRECT", "nodeA", "chainA", "proxy (2)"), proxyMembers)
        // Group "final" only contained group+built-in members so it was not polluted with raw nodes
        val finalMembers = outbounds["final"]!!.jsonObject["outbounds"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("proxy", "DIRECT"), finalMembers)
        // Chain detour still points to valid tag
        assertEquals("nodeA", outbounds["chainA"]!!.jsonObject["detour"]!!.jsonPrimitive.content)
    }
}
