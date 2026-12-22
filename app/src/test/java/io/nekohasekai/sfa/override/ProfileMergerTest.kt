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
}
