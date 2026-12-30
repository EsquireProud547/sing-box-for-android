package io.nekohasekai.sfa.override

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

    @Test
    fun `merge preserves endpoint tags in groups and remaps direct node references`() {
        val p1 = """
            {
              "endpoints": [
                { "type": "wireguard", "tag": "wg-ep" }
              ],
              "dns": {
                "servers": [
                  { "type": "udp", "tag": "remote", "server": "1.1.1.1", "detour": "nodeA" }
                ]
              },
              "outbounds": [
                { "type": "selector", "tag": "proxy", "outbounds": ["wg-ep", "nodeA", "direct"] },
                { "type": "socks", "tag": "nodeA", "server": "1.1.1.1", "server_port": 1080 },
                { "type": "direct", "tag": "direct" }
              ],
              "route": {
                "final": "nodeA",
                "rules": [
                  { "domain": ["example.com"], "outbound": "nodeA" }
                ],
                "rule_set": [
                  { "type": "remote", "tag": "rs", "url": "https://example.com/rs.srs", "download_detour": "nodeA" }
                ]
              }
            }
        """.trimIndent()
        val p2 = """
            {
              "outbounds": [
                { "type": "socks", "tag": "nodeB", "server": "2.2.2.2", "server_port": 1080 }
              ]
            }
        """.trimIndent()

        val merged = YamlJsonCodec.parseConfigToJsonObject(
            ProfileMerger.merge(listOf("S1" to p1, "S2" to p2), addPrefix = true, deduplicate = false),
        )
        val outbounds = merged["outbounds"]!!.jsonArray.associateBy { it.jsonObject["tag"]!!.jsonPrimitive.content }
        val members = outbounds["proxy"]!!.jsonObject["outbounds"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("wg-ep", "direct", "[S1] nodeA", "[S2] nodeB"), members)

        val route = merged["route"]!!.jsonObject
        assertEquals("[S1] nodeA", route["final"]!!.jsonPrimitive.content)
        assertEquals("[S1] nodeA", route["rules"]!!.jsonArray[0].jsonObject["outbound"]!!.jsonPrimitive.content)
        assertEquals("[S1] nodeA", route["rule_set"]!!.jsonArray[0].jsonObject["download_detour"]!!.jsonPrimitive.content)
        assertEquals("[S1] nodeA", merged["dns"]!!.jsonObject["servers"]!!.jsonArray[0].jsonObject["detour"]!!.jsonPrimitive.content)
    }

    @Test
    fun `merge remaps outbound references inside nested logical rules`() {
        val p1 = """
            {
              "outbounds": [
                { "type": "socks", "tag": "nodeA", "server": "1.1.1.1", "server_port": 1080 }
              ],
              "route": {
                "rules": [
                  {
                    "type": "logical",
                    "mode": "and",
                    "rules": [
                      { "domain_suffix": ["example.com"], "outbound": "nodeA" },
                      {
                        "type": "logical",
                        "mode": "or",
                        "rules": [
                          { "port": [443], "outbound": "nodeA" }
                        ]
                      }
                    ]
                  }
                ]
              }
            }
        """.trimIndent()
        val p2 = """
            {
              "outbounds": [
                { "type": "socks", "tag": "nodeB", "server": "2.2.2.2", "server_port": 1080 }
              ]
            }
        """.trimIndent()
        val merged = YamlJsonCodec.parseConfigToJsonObject(
            ProfileMerger.merge(listOf("S1" to p1, "S2" to p2), addPrefix = true, deduplicate = true),
        )
        val outer = merged["route"]!!.jsonObject["rules"]!!.jsonArray[0].jsonObject
        val inner = outer["rules"]!!.jsonArray[0].jsonObject
        assertEquals("[S1] nodeA", inner["outbound"]!!.jsonPrimitive.content)
        val deep = outer["rules"]!!.jsonArray[1].jsonObject["rules"]!!.jsonArray[0].jsonObject
        assertEquals("[S1] nodeA", deep["outbound"]!!.jsonPrimitive.content)
    }

    @Test
    fun `merge avoids empty selector, deduplicates nested key order, and remaps parameterized outbound refs`() {
        val builtInOnly1 = """{"outbounds":[{"type":"direct","tag":"direct"}]}"""
        val builtInOnly2 = """{"outbounds":[{"type":"block","tag":"block"}]}"""
        val mergedBuiltIn = YamlJsonCodec.parseConfigToJsonObject(
            ProfileMerger.merge(listOf("A" to builtInOnly1, "B" to builtInOnly2)),
        )
        val builtInSelector = mergedBuiltIn["outbounds"]!!.jsonArray[0].jsonObject
        assertEquals("selector", builtInSelector["type"]!!.jsonPrimitive.content)
        assertEquals(listOf("direct"), builtInSelector["outbounds"]!!.jsonArray.map { it.jsonPrimitive.content })

        val p1 = """
            {
              "outbounds": [
                {
                  "type": "trojan",
                  "tag": "nodeA",
                  "server": "1.1.1.1",
                  "server_port": 443,
                  "tls": { "enabled": true, "server_name": "example.com" }
                }
              ],
              "route": {
                "final": { "tag": "nodeA", "peer": "p1" },
                "rules": [
                  { "domain": ["a.com"], "outbound": { "tag": "nodeA", "exit_node": "e1" } }
                ]
              }
            }
        """.trimIndent()
        val p2 = """
            {
              "outbounds": [
                {
                  "type": "trojan",
                  "tag": "dupA",
                  "server": "1.1.1.1",
                  "server_port": 443,
                  "tls": { "server_name": "example.com", "enabled": true }
                }
              ]
            }
        """.trimIndent()
        val merged = YamlJsonCodec.parseConfigToJsonObject(
            ProfileMerger.merge(listOf("S1" to p1, "S2" to p2), addPrefix = true, deduplicate = true),
        )
        val outbounds = merged["outbounds"]!!.jsonArray
        assertEquals(2, outbounds.size) // selector + deduplicated [S1] nodeA
        val route = merged["route"]!!.jsonObject
        assertEquals("[S1] nodeA", route["final"]!!.jsonObject["tag"]!!.jsonPrimitive.content)
        assertEquals("p1", route["final"]!!.jsonObject["peer"]!!.jsonPrimitive.content)
        assertEquals(
            "[S1] nodeA",
            route["rules"]!!.jsonArray[0].jsonObject["outbound"]!!.jsonObject["tag"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun `merge preserves object outbound refs in existing groups, remaps object detours, and avoids empty existing groups`() {
        val emptyGroup1 = """
            {
              "outbounds": [
                { "type": "selector", "tag": "proxy", "outbounds": ["gone-node"] },
                { "type": "direct", "tag": "direct" }
              ]
            }
        """.trimIndent()
        val emptyGroup2 = """{"outbounds":[{"type":"block","tag":"block"}]}"""
        val mergedEmpty = YamlJsonCodec.parseConfigToJsonObject(
            ProfileMerger.merge(listOf("A" to emptyGroup1, "B" to emptyGroup2)),
        )
        val selector = mergedEmpty["outbounds"]!!.jsonArray[0].jsonObject
        assertEquals(listOf("direct"), selector["outbounds"]!!.jsonArray.map { it.jsonPrimitive.content })

        val p1 = """
            {
              "endpoints": [
                { "type": "wireguard", "tag": "wg-ep", "detour": { "tag": "relay", "peer": "x" } }
              ],
              "outbounds": [
                { "type": "selector", "tag": "proxy", "outbounds": [{ "tag": "wg-ep", "peer": "p1" }, "relay"] },
                { "type": "socks", "tag": "relay", "server": "1.1.1.1", "server_port": 1080 },
                { "type": "socks", "tag": "exit", "server": "2.2.2.2", "server_port": 1080, "detour": { "tag": "relay", "opt": "v" } }
              ]
            }
        """.trimIndent()
        val p2 = """
            {
              "outbounds": [
                { "type": "socks", "tag": "other", "server": "3.3.3.3", "server_port": 1080 }
              ]
            }
        """.trimIndent()
        val merged = YamlJsonCodec.parseConfigToJsonObject(
            ProfileMerger.merge(listOf("S1" to p1, "S2" to p2), addPrefix = true, deduplicate = true),
        )
        val mergedSelector = merged["outbounds"]!!.jsonArray[0].jsonObject
        val members = mergedSelector["outbounds"]!!.jsonArray
        assertEquals("wg-ep", members[0].jsonObject["tag"]!!.jsonPrimitive.content)
        assertEquals("p1", members[0].jsonObject["peer"]!!.jsonPrimitive.content)

        val exitOb = merged["outbounds"]!!.jsonArray
            .first { it.jsonObject["tag"]!!.jsonPrimitive.content == "[S1] exit" }.jsonObject
        assertEquals("[S1] relay", exitOb["detour"]!!.jsonObject["tag"]!!.jsonPrimitive.content)

        val ep = merged["endpoints"]!!.jsonArray[0].jsonObject
        assertEquals("[S1] relay", ep["detour"]!!.jsonObject["tag"]!!.jsonPrimitive.content)
    }

    @Test
    fun `deduplication distinguishes chained detours pointing to different relays and merges equivalent chains`() {
        val p1 = """
            {
              "outbounds": [
                { "type": "socks", "tag": "relay", "server": "1.1.1.1", "server_port": 1080 },
                { "type": "socks", "tag": "exit", "server": "9.9.9.9", "server_port": 1080, "detour": "relay" }
              ]
            }
        """.trimIndent()
        val p2 = """
            {
              "outbounds": [
                { "type": "socks", "tag": "relay", "server": "2.2.2.2", "server_port": 1080 },
                { "type": "socks", "tag": "exit", "server": "9.9.9.9", "server_port": 1080, "detour": "relay" }
              ]
            }
        """.trimIndent()
        val diffChains = YamlJsonCodec.parseConfigToJsonObject(
            ProfileMerger.merge(listOf("A" to p1, "B" to p2), addPrefix = true, deduplicate = true),
        )
        val diffExits = diffChains["outbounds"]!!.jsonArray.filter {
            it.jsonObject["server"]?.jsonPrimitive?.content == "9.9.9.9"
        }
        assertEquals(2, diffExits.size)

        val p3 = """
            {
              "outbounds": [
                { "type": "socks", "tag": "hop-alt", "server": "1.1.1.1", "server_port": 1080 },
                { "type": "socks", "tag": "exit-alt", "server": "9.9.9.9", "server_port": 1080, "detour": "hop-alt" }
              ]
            }
        """.trimIndent()
        val sameChains = YamlJsonCodec.parseConfigToJsonObject(
            ProfileMerger.merge(listOf("A" to p1, "C" to p3), addPrefix = true, deduplicate = true),
        )
        val sameExits = sameChains["outbounds"]!!.jsonArray.filter {
            it.jsonObject["server"]?.jsonPrimitive?.content == "9.9.9.9"
        }
        assertEquals(1, sameExits.size)
    }

    @Test
    fun `route final pointing to a dropped empty group is cleaned up`() {
        val p1 = """
            {
              "outbounds": [
                { "type": "selector", "tag": "empty-grp", "outbounds": ["missing-node"] }
              ],
              "route": { "final": "empty-grp" }
            }
        """.trimIndent()
        val p2 = """
            {
              "outbounds": []
            }
        """.trimIndent()
        val merged = YamlJsonCodec.parseConfigToJsonObject(
            ProfileMerger.merge(listOf("A" to p1, "B" to p2)),
        )
        assertTrue(merged["outbounds"]!!.jsonArray.isEmpty())
        assertEquals(null, merged["route"]!!.jsonObject["final"])
    }

    @Test
    fun `merge remaps nested endpoint and service dialer detours`() {
        val p1 = """
            {
              "outbounds": [
                { "type": "socks", "tag": "nodeA", "server": "1.1.1.1", "server_port": 1080 }
              ],
              "endpoints": [
                { "type": "tailscale", "tag": "ts", "derp_dialer": { "detour": "nodeA" } }
              ],
              "services": [
                { "type": "derp", "tag": "d", "control_dialer": { "detour": "nodeA" } }
              ]
            }
        """.trimIndent()
        val p2 = """
            {
              "outbounds": [
                { "type": "socks", "tag": "nodeB", "server": "2.2.2.2", "server_port": 1080 }
              ]
            }
        """.trimIndent()
        val merged = YamlJsonCodec.parseConfigToJsonObject(
            ProfileMerger.merge(listOf("S1" to p1, "S2" to p2), addPrefix = true, deduplicate = false),
        )
        assertEquals(
            "[S1] nodeA",
            merged["endpoints"]!!.jsonArray[0].jsonObject["derp_dialer"]!!.jsonObject["detour"]!!.jsonPrimitive.content,
        )
        assertEquals(
            "[S1] nodeA",
            merged["services"]!!.jsonArray[0].jsonObject["control_dialer"]!!.jsonObject["detour"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun `merge avoids proxy selector tag collision and remaps ntp detour`() {
        val p1 = """
            {
              "outbounds": [
                { "type": "socks", "tag": "proxy", "server": "1.1.1.1", "server_port": 1080 }
              ],
              "ntp": { "enabled": true, "server": "time.apple.com", "detour": "proxy" }
            }
        """.trimIndent()
        val p2 = """
            {
              "outbounds": [
                { "type": "socks", "tag": "nodeB", "server": "2.2.2.2", "server_port": 1080 }
              ]
            }
        """.trimIndent()
        val mergedNoPrefix = YamlJsonCodec.parseConfigToJsonObject(
            ProfileMerger.merge(listOf("S1" to p1, "S2" to p2), addPrefix = false, deduplicate = false),
        )
        val tags = mergedNoPrefix["outbounds"]!!.jsonArray.map { it.jsonObject["tag"]!!.jsonPrimitive.content }
        assertEquals(tags.size, tags.distinct().size)
        assertEquals("proxy (2)", tags.first())

        val mergedWithPrefix = YamlJsonCodec.parseConfigToJsonObject(
            ProfileMerger.merge(listOf("S1" to p1, "S2" to p2), addPrefix = true, deduplicate = false),
        )
        assertEquals(
            "[S1] proxy",
            mergedWithPrefix["ntp"]!!.jsonObject["detour"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun `merge remaps base built-in detour and preserves secondary custom built-in detour`() {
        val p1 = """
            {
              "outbounds": [
                { "type": "direct", "tag": "direct", "detour": "jump" },
                { "type": "socks", "tag": "jump", "server": "1.1.1.1", "server_port": 1080 }
              ]
            }
        """.trimIndent()
        val p2 = """
            {
              "outbounds": [
                { "type": "direct", "tag": "direct-v4", "domain_strategy": "ipv4_only" },
                { "type": "selector", "tag": "p2-group", "outbounds": ["nodeB"] },
                { "type": "socks", "tag": "nodeB", "server": "2.2.2.2", "server_port": 1080, "detour": "direct-v4" },
                { "type": "socks", "tag": "nodeC", "server": "3.3.3.3", "server_port": 1080, "detour": "p2-group" }
              ]
            }
        """.trimIndent()
        val merged = YamlJsonCodec.parseConfigToJsonObject(
            ProfileMerger.merge(listOf("S1" to p1, "S2" to p2), addPrefix = true, deduplicate = false),
        )
        val outbounds = merged["outbounds"]!!.jsonArray.map { it.jsonObject }
        val byTag = outbounds.associateBy { it["tag"]!!.jsonPrimitive.content }

        assertEquals("[S1] jump", byTag["direct"]!!["detour"]!!.jsonPrimitive.content)
        assertNotNull(byTag["direct-v4"])
        assertEquals("direct-v4", byTag["[S2] nodeB"]!!["detour"]!!.jsonPrimitive.content)
        assertNull(byTag["[S2] nodeC"]!!["detour"])
    }

    @Test
    fun `merge drops secondary endpoint detour and same-name secondary group cyclic detour`() {
        val p1 = """
            {
              "outbounds": [
                { "type": "selector", "tag": "auto", "outbounds": ["nodeA"] },
                { "type": "socks", "tag": "nodeA", "server": "1.1.1.1", "server_port": 1080 },
                { "type": "direct", "tag": "direct" }
              ]
            }
        """.trimIndent()
        val p2 = """
            {
              "endpoints": [
                { "type": "wireguard", "tag": "wg-ep" }
              ],
              "outbounds": [
                { "type": "urltest", "tag": "auto", "outbounds": ["nodeB"] },
                { "type": "socks", "tag": "nodeB", "server": "2.2.2.2", "server_port": 1080, "detour": "auto" },
                { "type": "socks", "tag": "nodeC", "server": "3.3.3.3", "server_port": 1080, "detour": "wg-ep" }
              ]
            }
        """.trimIndent()
        val merged = YamlJsonCodec.parseConfigToJsonObject(
            ProfileMerger.merge(listOf("S1" to p1, "S2" to p2), addPrefix = true, deduplicate = false),
        )
        val byTag = merged["outbounds"]!!.jsonArray.associateBy { it.jsonObject["tag"]!!.jsonPrimitive.content }
        assertNull(byTag["[S2] nodeB"]!!.jsonObject["detour"])
        assertNull(byTag["[S2] nodeC"]!!.jsonObject["detour"])
    }

    @Test
    fun `merge remaps dropped group references across route rules and dns servers`() {
        val p1 = """
            {
              "endpoints": [{ "type": "wireguard", "tag": "wg-ep" }],
              "outbounds": [
                { "type": "selector", "tag": "dead-child", "outbounds": [] },
                { "type": "selector", "tag": "keep-grp", "outbounds": ["wg-ep", "dead-child"] }
              ],
              "route": {
                "final": "dead-child",
                "rules": [{ "domain": ["example.com"], "outbound": "dead-child" }]
              },
              "dns": {
                "servers": [{ "tag": "remote", "type": "https", "server": "1.1.1.1", "detour": "dead-child" }]
              }
            }
        """.trimIndent()
        val p2 = """
            {
              "outbounds": []
            }
        """.trimIndent()
        val merged = YamlJsonCodec.parseConfigToJsonObject(
            ProfileMerger.merge(listOf("S1" to p1, "S2" to p2), addPrefix = false, deduplicate = false),
        )
        assertEquals("keep-grp", merged["route"]!!.jsonObject["final"]!!.jsonPrimitive.content)
        assertEquals(
            "keep-grp",
            merged["route"]!!.jsonObject["rules"]!!.jsonArray[0].jsonObject["outbound"]!!.jsonPrimitive.content,
        )
        assertEquals(
            "keep-grp",
            merged["dns"]!!.jsonObject["servers"]!!.jsonArray[0].jsonObject["detour"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun `merge remaps object-form selector default and extended 1_15 detour references`() {
        val p1 = """
            {
              "inbounds": [
                {
                  "type": "cloudflared",
                  "tag": "cf-in",
                  "control_dialer": { "detour": "nodeA" },
                  "tunnel_dialer": { "detour": { "tag": "nodeA", "network": "tcp" } }
                },
                {
                  "type": "tailcat",
                  "tag": "tc-in",
                  "detour": "nodeA"
                },
                {
                  "type": "mixed",
                  "tag": "mixed-in",
                  "detour": "other-in"
                }
              ],
              "outbounds": [
                {
                  "type": "selector",
                  "tag": "proxy",
                  "outbounds": ["nodeA"],
                  "default": { "tag": "nodeA", "network": "tcp" }
                },
                { "type": "socks", "tag": "nodeA", "server": "1.1.1.1", "server_port": 1080 },
                { "type": "direct", "tag": "direct" }
              ],
              "route": {
                "geoip": { "download_detour": "nodeA" },
                "geosite": { "download_detour": "nodeA" },
                "rule_set": [
                  { "tag": "rs1", "type": "remote", "url": "https://example.com/a.srs", "http_client": { "detour": "nodeA" } }
                ]
              },
              "services": [
                {
                  "type": "derp",
                  "tag": "d",
                  "mesh_with": [{ "server": "m.example.com", "server_port": 443, "detour": "nodeA" }],
                  "verify_client_url": [{ "url": "https://v.example.com", "detour": "nodeA" }]
                }
              ],
              "experimental": {
                "clash_api": { "external_ui_download_detour": "nodeA" }
              }
            }
        """.trimIndent()
        val p2 = """
            {
              "outbounds": [
                { "type": "socks", "tag": "nodeB", "server": "2.2.2.2", "server_port": 1080 }
              ]
            }
        """.trimIndent()
        val merged = YamlJsonCodec.parseConfigToJsonObject(
            ProfileMerger.merge(listOf("S1" to p1, "S2" to p2), addPrefix = true, deduplicate = false),
        )
        val proxyGrp = merged["outbounds"]!!.jsonArray.first { it.jsonObject["tag"]!!.jsonPrimitive.content == "proxy" }.jsonObject
        val defaultObj = proxyGrp["default"]!!.jsonObject
        assertEquals("[S1] nodeA", defaultObj["tag"]!!.jsonPrimitive.content)
        assertEquals("tcp", defaultObj["network"]!!.jsonPrimitive.content)

        val route = merged["route"]!!.jsonObject
        assertEquals("[S1] nodeA", route["geoip"]!!.jsonObject["download_detour"]!!.jsonPrimitive.content)
        assertEquals("[S1] nodeA", route["geosite"]!!.jsonObject["download_detour"]!!.jsonPrimitive.content)
        assertEquals(
            "[S1] nodeA",
            route["rule_set"]!!.jsonArray[0].jsonObject["http_client"]!!.jsonObject["detour"]!!.jsonPrimitive.content,
        )
        assertEquals(
            "[S1] nodeA",
            merged["experimental"]!!.jsonObject["clash_api"]!!.jsonObject["external_ui_download_detour"]!!.jsonPrimitive.content,
        )
        val derp = merged["services"]!!.jsonArray[0].jsonObject
        assertEquals("[S1] nodeA", derp["mesh_with"]!!.jsonArray[0].jsonObject["detour"]!!.jsonPrimitive.content)
        assertEquals("[S1] nodeA", derp["verify_client_url"]!!.jsonArray[0].jsonObject["detour"]!!.jsonPrimitive.content)

        val inboundsByTag = merged["inbounds"]!!.jsonArray.associateBy { it.jsonObject["tag"]!!.jsonPrimitive.content }
        assertEquals("[S1] nodeA", inboundsByTag["cf-in"]!!.jsonObject["control_dialer"]!!.jsonObject["detour"]!!.jsonPrimitive.content)
        assertEquals(
            "[S1] nodeA",
            inboundsByTag["cf-in"]!!.jsonObject["tunnel_dialer"]!!.jsonObject["detour"]!!.jsonObject["tag"]!!.jsonPrimitive.content,
        )
        assertEquals("[S1] nodeA", inboundsByTag["tc-in"]!!.jsonObject["detour"]!!.jsonPrimitive.content)
        // Non-tailcat ListenOptions.detour references another inbound tag and must NOT be remapped.
        assertEquals("other-in", inboundsByTag["mixed-in"]!!.jsonObject["detour"]!!.jsonPrimitive.content)
    }

    @Test
    fun `merge remaps detours in certificate_providers and api service dashboard and tls acme`() {
        val p1 = """
            {
              "certificate_providers": [
                { "type": "acme", "tag": "acme-p", "http_client": { "detour": "nodeA" } }
              ],
              "services": [
                {
                  "type": "api",
                  "tag": "api-svc",
                  "dashboard": { "enabled": true, "http_client": { "detour": "nodeA" } },
                  "tls": { "acme": { "detour": "nodeA", "http_client": { "detour": { "tag": "nodeA" } } } }
                }
              ],
              "outbounds": [
                { "type": "socks", "tag": "nodeA", "server": "1.1.1.1", "server_port": 1080 },
                { "type": "direct", "tag": "direct" }
              ]
            }
        """.trimIndent()
        val p2 = """
            {
              "outbounds": [
                { "type": "socks", "tag": "nodeB", "server": "2.2.2.2", "server_port": 1080 }
              ]
            }
        """.trimIndent()
        val merged = YamlJsonCodec.parseConfigToJsonObject(
            ProfileMerger.merge(listOf("S1" to p1, "S2" to p2), addPrefix = true, deduplicate = false),
        )
        assertEquals(
            "[S1] nodeA",
            merged["certificate_providers"]!!.jsonArray[0].jsonObject["http_client"]!!.jsonObject["detour"]!!.jsonPrimitive.content,
        )
        val apiSvc = merged["services"]!!.jsonArray[0].jsonObject
        assertEquals(
            "[S1] nodeA",
            apiSvc["dashboard"]!!.jsonObject["http_client"]!!.jsonObject["detour"]!!.jsonPrimitive.content,
        )
        val acme = apiSvc["tls"]!!.jsonObject["acme"]!!.jsonObject
        assertEquals("[S1] nodeA", acme["detour"]!!.jsonPrimitive.content)
        assertEquals("[S1] nodeA", acme["http_client"]!!.jsonObject["detour"]!!.jsonObject["tag"]!!.jsonPrimitive.content)
    }

    @Test
    fun `merge remaps inline tls certificate_provider, service reality handshake, and secondary http_client detour`() {
        val p1 = """
            {
              "inbounds": [
                {
                  "type": "vless",
                  "tag": "vless-in",
                  "tls": {
                    "certificate_provider": {
                      "type": "acme",
                      "http_client": { "detour": "nodeA" }
                    }
                  }
                }
              ],
              "services": [
                {
                  "type": "derp",
                  "tag": "derp-svc",
                  "tls": {
                    "certificate_provider": {
                      "type": "cloudflare_origin_ca",
                      "http_client": { "detour": "nodeA" }
                    },
                    "reality": {
                      "handshake": { "detour": "nodeA" }
                    }
                  }
                }
              ],
              "outbounds": [
                { "type": "socks", "tag": "nodeA", "server": "1.1.1.1", "server_port": 1080 },
                { "type": "direct", "tag": "direct" }
              ]
            }
        """.trimIndent()
        val p2 = """
            {
              "outbounds": [
                { "type": "socks", "tag": "nodeA", "server": "2.2.2.2", "server_port": 1080 },
                { "type": "tailcat", "tag": "tc2", "server_public_key": "pk", "server_disco_key": "dk", "http_client": { "detour": "nodeA" } }
              ]
            }
        """.trimIndent()
        val merged = YamlJsonCodec.parseConfigToJsonObject(
            ProfileMerger.merge(listOf("S1" to p1, "S2" to p2), addPrefix = true, deduplicate = false),
        )
        val vlessIn = merged["inbounds"]!!.jsonArray[0].jsonObject
        assertEquals(
            "[S1] nodeA",
            vlessIn["tls"]!!.jsonObject["certificate_provider"]!!.jsonObject["http_client"]!!.jsonObject["detour"]!!.jsonPrimitive.content,
        )
        val derpSvc = merged["services"]!!.jsonArray[0].jsonObject
        assertEquals(
            "[S1] nodeA",
            derpSvc["tls"]!!.jsonObject["certificate_provider"]!!.jsonObject["http_client"]!!.jsonObject["detour"]!!.jsonPrimitive.content,
        )
        assertEquals(
            "[S1] nodeA",
            derpSvc["tls"]!!.jsonObject["reality"]!!.jsonObject["handshake"]!!.jsonObject["detour"]!!.jsonPrimitive.content,
        )
        val tc2 = merged["outbounds"]!!.jsonArray.first { it.jsonObject["tag"]!!.jsonPrimitive.content == "[S2] tc2" }.jsonObject
        assertEquals("[S2] nodeA", tc2["http_client"]!!.jsonObject["detour"]!!.jsonPrimitive.content)
    }

    @Test
    fun `merge dropped group fallback avoids block outbound and self-detour cycles`() {
        val p1 = """
            {
              "outbounds": [
                { "type": "selector", "tag": "empty-grp", "outbounds": ["ghost"] },
                { "type": "block", "tag": "block" },
                { "type": "direct", "tag": "direct", "detour": "empty-grp" }
              ],
              "route": { "final": "empty-grp" }
            }
        """.trimIndent()
        val p2 = """
            {
              "outbounds": []
            }
        """.trimIndent()
        val merged = YamlJsonCodec.parseConfigToJsonObject(
            ProfileMerger.merge(listOf("S1" to p1, "S2" to p2), addPrefix = true, deduplicate = false),
        )
        // empty-grp falls back to built-in direct/block? Wait: empty-grp gets builtInTags when nodes are empty.
        // Force an actual dropped group by having zero nodes and zero built-ins in groups:
        val p1Drop = """
            {
              "outbounds": [
                { "type": "selector", "tag": "grpA", "outbounds": ["grpB"] },
                { "type": "selector", "tag": "grpB", "outbounds": ["ghost"] },
                { "type": "block", "tag": "block" },
                { "type": "direct", "tag": "direct", "detour": "grpB" }
              ],
              "route": { "final": "grpB" }
            }
        """.trimIndent()
        val merged2 = YamlJsonCodec.parseConfigToJsonObject(
            ProfileMerger.merge(listOf("S1" to p1Drop, "S2" to p2), addPrefix = true, deduplicate = false),
        )
        val direct = merged2["outbounds"]!!.jsonArray.first { it.jsonObject["tag"]!!.jsonPrimitive.content == "direct" }.jsonObject
        assertTrue(direct["detour"]?.jsonPrimitive?.content != "direct")
        assertTrue(merged["route"]!!.jsonObject["final"]!!.jsonPrimitive.content != "block")
    }

    @Test
    fun `merge keeps base selector proxy nodes when secondary built-in shares original base proxy tag and remaps realm http_client`() {
        val p1 = """
            {
              "outbounds": [
                { "type": "selector", "tag": "proxy", "outbounds": ["my-direct"] },
                { "type": "socks", "tag": "my-direct", "server": "1.1.1.1", "server_port": 1080 },
                { "type": "direct", "tag": "direct" }
              ]
            }
        """.trimIndent()
        val p2 = """
            {
              "outbounds": [
                { "type": "direct", "tag": "my-direct", "bind_interface": "eth1" },
                { "type": "direct", "tag": "direct-hc", "bind_interface": "eth2" },
                { "type": "socks", "tag": "node2", "server": "2.2.2.2", "server_port": 1080, "detour": "my-direct" },
                {
                  "type": "hysteria2",
                  "tag": "hy2",
                  "server": "3.3.3.3",
                  "server_port": 443,
                  "realm": { "server_url": "https://r.test", "realm_id": "id", "http_client": { "detour": "direct-hc" } }
                }
              ]
            }
        """.trimIndent()
        val merged = YamlJsonCodec.parseConfigToJsonObject(
            ProfileMerger.merge(listOf("S1" to p1, "S2" to p2), addPrefix = true, deduplicate = false),
        )
        val outbounds = merged["outbounds"]!!.jsonArray
        val proxyGroup = outbounds.first { it.jsonObject["tag"]!!.jsonPrimitive.content == "proxy" }.jsonObject
        val members = proxyGroup["outbounds"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertTrue("[S1] my-direct" in members)
        assertTrue("[S2] node2" in members)
        assertTrue("[S2] hy2" in members)
        assertFalse("my-direct" in members)

        val hy2 = outbounds.first { it.jsonObject["tag"]!!.jsonPrimitive.content == "[S2] hy2" }.jsonObject
        assertEquals(
            "direct-hc",
            hy2["realm"]!!.jsonObject["http_client"]!!.jsonObject["detour"]!!.jsonPrimitive.content,
        )
        assertTrue(outbounds.any { it.jsonObject["tag"]!!.jsonPrimitive.content == "direct-hc" })
    }

    @Test
    fun `deduplicate distinguishes nested http_client detours and preserves differing secondary direct outbound`() {
        val p1 = """
            {
              "outbounds": [
                { "type": "direct", "tag": "direct", "bind_interface": "wlan0" },
                { "type": "socks", "tag": "relay1", "server": "10.0.0.1", "server_port": 1080 },
                {
                  "type": "vless",
                  "tag": "node",
                  "server": "edge.test",
                  "server_port": 443,
                  "http_client": { "detour": "relay1" }
                }
              ]
            }
        """.trimIndent()
        val p2 = """
            {
              "outbounds": [
                { "type": "direct", "tag": "direct", "bind_interface": "rmnet0" },
                { "type": "socks", "tag": "relay2", "server": "10.0.0.2", "server_port": 1080 },
                {
                  "type": "vless",
                  "tag": "node",
                  "server": "edge.test",
                  "server_port": 443,
                  "http_client": { "detour": "relay2" }
                },
                { "type": "socks", "tag": "viaDirect", "server": "2.2.2.2", "server_port": 1080, "detour": "direct" }
              ]
            }
        """.trimIndent()
        val merged = YamlJsonCodec.parseConfigToJsonObject(
            ProfileMerger.merge(listOf("S1" to p1, "S2" to p2), addPrefix = true, deduplicate = true),
        )
        val outbounds = merged["outbounds"]!!.jsonArray.associateBy { it.jsonObject["tag"]!!.jsonPrimitive.content }
        assertTrue(outbounds.containsKey("[S1] node"))
        assertTrue(outbounds.containsKey("[S2] node"))
        assertEquals("wlan0", outbounds["direct"]!!.jsonObject["bind_interface"]!!.jsonPrimitive.content)
        val viaDirectDetour = outbounds["[S2] viaDirect"]!!.jsonObject["detour"]!!.jsonPrimitive.content
        assertEquals("direct (2)", viaDirectDetour)
        assertEquals("rmnet0", outbounds["direct (2)"]!!.jsonObject["bind_interface"]!!.jsonPrimitive.content)
    }

    @Test
    fun `merge transitively preserves chained secondary custom built-in outbounds`() {
        val p1 = """
            {
              "outbounds": [
                { "type": "direct", "tag": "direct" }
              ]
            }
        """.trimIndent()
        val p2 = """
            {
              "outbounds": [
                { "type": "direct", "tag": "direct-hop2", "bind_interface": "eth0" },
                { "type": "direct", "tag": "direct-hop1", "detour": "direct-hop2" },
                { "type": "socks", "tag": "edge", "server": "2.2.2.2", "server_port": 1080, "detour": "direct-hop1" }
              ]
            }
        """.trimIndent()
        val merged = YamlJsonCodec.parseConfigToJsonObject(
            ProfileMerger.merge(listOf("S1" to p1, "S2" to p2), addPrefix = true, deduplicate = true),
        )
        val outbounds = merged["outbounds"]!!.jsonArray.associateBy { it.jsonObject["tag"]!!.jsonPrimitive.content }
        assertEquals("direct-hop1", outbounds["[S2] edge"]!!.jsonObject["detour"]!!.jsonPrimitive.content)
        assertEquals("direct-hop2", outbounds["direct-hop1"]!!.jsonObject["detour"]!!.jsonPrimitive.content)
        assertEquals("eth0", outbounds["direct-hop2"]!!.jsonObject["bind_interface"]!!.jsonPrimitive.content)
    }

    @Test
    fun `merge does not remap non-usbip-client services ListenOptions detour`() {
        val p1 = """
            {
              "inbounds": [
                { "type": "direct", "tag": "edge-in" }
              ],
              "outbounds": [
                { "type": "socks", "tag": "edge-in", "server": "1.1.1.1", "server_port": 1080 },
                { "type": "direct", "tag": "direct" }
              ],
              "services": [
                { "type": "api", "tag": "api-svc", "detour": "edge-in" },
                { "type": "usbip-client", "tag": "usb-svc", "detour": "edge-in" }
              ]
            }
        """.trimIndent()
        val p2 = """
            {
              "outbounds": [
                { "type": "socks", "tag": "other", "server": "2.2.2.2", "server_port": 1080 }
              ]
            }
        """.trimIndent()
        val merged = YamlJsonCodec.parseConfigToJsonObject(
            ProfileMerger.merge(listOf("Base" to p1, "Sub" to p2), addPrefix = true, deduplicate = false),
        )
        val services = merged["services"]!!.jsonArray.associateBy { it.jsonObject["tag"]!!.jsonPrimitive.content }
        assertEquals("edge-in", services["api-svc"]!!.jsonObject["detour"]!!.jsonPrimitive.content)
        assertEquals("[Base] edge-in", services["usb-svc"]!!.jsonObject["detour"]!!.jsonPrimitive.content)
    }

    @Test
    fun `merge distinguishes secondary built-ins detouring to same-named but different proxy nodes`() {
        val p1 = """
            {
              "outbounds": [
                { "type": "socks", "tag": "relay", "server": "1.1.1.1", "server_port": 1080 },
                { "type": "direct", "tag": "direct-relay", "detour": "relay" }
              ]
            }
        """.trimIndent()
        val p2 = """
            {
              "outbounds": [
                { "type": "socks", "tag": "relay", "server": "2.2.2.2", "server_port": 1080 },
                { "type": "direct", "tag": "direct-relay", "detour": "relay" },
                { "type": "socks", "tag": "exit", "server": "3.3.3.3", "server_port": 1080, "detour": "direct-relay" }
              ]
            }
        """.trimIndent()
        val merged = YamlJsonCodec.parseConfigToJsonObject(
            ProfileMerger.merge(listOf("Base" to p1, "Sub2" to p2), addPrefix = true, deduplicate = true),
        )
        val outbounds = merged["outbounds"]!!.jsonArray.associateBy { it.jsonObject["tag"]!!.jsonPrimitive.content }
        assertEquals("[Base] relay", outbounds["direct-relay"]!!.jsonObject["detour"]!!.jsonPrimitive.content)
        assertEquals("direct-relay (2)", outbounds["[Sub2] exit"]!!.jsonObject["detour"]!!.jsonPrimitive.content)
        assertEquals("[Sub2] relay", outbounds["direct-relay (2)"]!!.jsonObject["detour"]!!.jsonPrimitive.content)
    }

    @Test
    fun `merge excludes block from empty group fallback, remaps v2ray_api stats, cleans null-fallback refs, and deduplicates chained built-ins`() {
        // 1) Empty group fallback excludes type="block".
        val pBlock = """
            {
              "outbounds": [
                { "type": "selector", "tag": "proxy", "outbounds": ["gone"] },
                { "type": "block", "tag": "block" },
                { "type": "direct", "tag": "direct" }
              ]
            }
        """.trimIndent()
        val mergedNoBlock = YamlJsonCodec.parseConfigToJsonObject(
            ProfileMerger.merge(listOf("A" to pBlock, "B" to """{"outbounds":[]}""")),
        )
        val proxyMembers = mergedNoBlock["outbounds"]!!.jsonArray[0].jsonObject["outbounds"]!!.jsonArray.map {
            it.jsonPrimitive.content
        }
        assertEquals(listOf("direct"), proxyMembers)

        // 2) experimental.v2ray_api.stats.outbounds remapping.
        val pV2ray = """
            {
              "outbounds": [
                { "type": "socks", "tag": "nodeA", "server": "1.1.1.1", "server_port": 1080 }
              ],
              "experimental": {
                "v2ray_api": {
                  "stats": { "enabled": true, "outbounds": ["nodeA"] }
                }
              }
            }
        """.trimIndent()
        val mergedV2ray = YamlJsonCodec.parseConfigToJsonObject(
            ProfileMerger.merge(
                listOf("S1" to pV2ray, "S2" to """{"outbounds":[{"type":"socks","tag":"nodeB","server":"2.2.2.2","server_port":1080}]}"""),
                addPrefix = true,
            ),
        )
        val statsOutbounds = mergedV2ray["experimental"]!!.jsonObject["v2ray_api"]!!.jsonObject["stats"]!!
            .jsonObject["outbounds"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("[S1] nodeA"), statsOutbounds)

        // 3) When fallbackTag == null, dangling references in route.rules/rule_set/dns/ntp/experimental are cleaned.
        val pAllDropped = """
            {
              "outbounds": [
                { "type": "selector", "tag": "dead-grp", "outbounds": ["missing"] }
              ],
              "route": {
                "final": "dead-grp",
                "rules": [
                  { "domain": ["a.com"], "outbound": "dead-grp" },
                  { "protocol": "dns", "action": "hijack-dns" }
                ],
                "rule_set": [
                  { "type": "remote", "tag": "rs", "url": "https://a.test/rs.srs", "download_detour": "dead-grp" }
                ]
              },
              "dns": {
                "servers": [{ "type": "udp", "tag": "remote", "server": "1.1.1.1", "detour": "dead-grp" }]
              },
              "ntp": { "enabled": true, "server": "time.apple.com", "detour": "dead-grp" },
              "experimental": {
                "clash_api": { "external_ui_download_detour": "dead-grp" },
                "v2ray_api": { "stats": { "outbounds": ["dead-grp"] } }
              }
            }
        """.trimIndent()
        val mergedDropped = YamlJsonCodec.parseConfigToJsonObject(
            ProfileMerger.merge(listOf("A" to pAllDropped, "B" to """{"outbounds":[]}""")),
        )
        val routeDropped = mergedDropped["route"]!!.jsonObject
        assertNull(routeDropped["final"])
        assertEquals(1, routeDropped["rules"]!!.jsonArray.size)
        assertNull(routeDropped["rule_set"]!!.jsonArray[0].jsonObject["download_detour"])
        assertNull(mergedDropped["dns"]!!.jsonObject["servers"]!!.jsonArray[0].jsonObject["detour"])
        assertNull(mergedDropped["ntp"]!!.jsonObject["detour"])
        assertNull(mergedDropped["experimental"]!!.jsonObject["clash_api"]!!.jsonObject["external_ui_download_detour"])
        assertTrue(
            mergedDropped["experimental"]!!.jsonObject["v2ray_api"]!!.jsonObject["stats"]!!
                .jsonObject["outbounds"]!!.jsonArray.isEmpty(),
        )

        // 4) Transitive chained secondary built-ins compare against final mapped leaf tags.
        val pChainBase = """
            {
              "outbounds": [
                { "type": "direct", "tag": "hop2", "bind_interface": "eth0" },
                { "type": "direct", "tag": "hop1", "detour": "hop2" }
              ]
            }
        """.trimIndent()
        val pChainSub = """
            {
              "outbounds": [
                { "type": "direct", "tag": "hop2", "bind_interface": "wlan0" },
                { "type": "direct", "tag": "hop1", "detour": "hop2" },
                { "type": "socks", "tag": "exit", "server": "9.9.9.9", "server_port": 1080, "detour": "hop1" }
              ]
            }
        """.trimIndent()
        val mergedChain = YamlJsonCodec.parseConfigToJsonObject(
            ProfileMerger.merge(listOf("Base" to pChainBase, "Sub" to pChainSub), addPrefix = true),
        )
        val chainByTag = mergedChain["outbounds"]!!.jsonArray.associateBy { it.jsonObject["tag"]!!.jsonPrimitive.content }
        assertEquals("hop1 (2)", chainByTag["[Sub] exit"]!!.jsonObject["detour"]!!.jsonPrimitive.content)
        assertEquals("hop2 (2)", chainByTag["hop1 (2)"]!!.jsonObject["detour"]!!.jsonPrimitive.content)
        assertEquals("wlan0", chainByTag["hop2 (2)"]!!.jsonObject["bind_interface"]!!.jsonPrimitive.content)
    }

    @Test
    fun `cleanupDroppedGroupReferences cleans endpoints services inbounds and secondary group detour dedup`() {
        val pAllDropped = """
            {
              "inbounds": [
                { "type": "tailcat", "tag": "tc-in", "detour": "dead-grp", "http_client": { "detour": "dead-grp" } }
              ],
              "endpoints": [
                { "type": "tailscale", "tag": "ts-ep", "detour": "dead-grp", "derp_dialer": { "detour": "dead-grp" } }
              ],
              "http_clients": [
                { "tag": "hc-1", "detour": "dead-grp" }
              ],
              "certificate_providers": [
                { "type": "acme", "tag": "cp-1", "http_client": { "detour": "dead-grp" } }
              ],
              "services": [
                { "type": "usbip-client", "tag": "usb-1", "detour": "dead-grp" },
                { "type": "derp", "tag": "derp-1", "mesh_with": [{ "server": "d.test", "detour": "dead-grp" }] }
              ],
              "outbounds": [
                { "type": "selector", "tag": "dead-grp", "outbounds": ["missing-node"] }
              ]
            }
        """.trimIndent()
        val merged = YamlJsonCodec.parseConfigToJsonObject(
            ProfileMerger.merge(listOf("A" to pAllDropped, "B" to """{"outbounds":[]}""")),
        )
        val tcIn = merged["inbounds"]!!.jsonArray[0].jsonObject
        assertNull(tcIn["detour"])
        assertNull(tcIn["http_client"]!!.jsonObject["detour"])
        val tsEp = merged["endpoints"]!!.jsonArray[0].jsonObject
        assertNull(tsEp["detour"])
        assertNull(tsEp["derp_dialer"]!!.jsonObject["detour"])
        assertNull(merged["http_clients"]!!.jsonArray[0].jsonObject["detour"])
        assertNull(merged["certificate_providers"]!!.jsonArray[0].jsonObject["http_client"]!!.jsonObject["detour"])
        assertNull(merged["services"]!!.jsonArray[0].jsonObject["detour"])
        assertNull(merged["services"]!!.jsonArray[1].jsonObject["mesh_with"]!!.jsonArray[0].jsonObject["detour"])

        // Secondary node whose detour pointed to a secondary group (stripped during merge) must
        // deduplicate against an identical base node with no detour, not against a base node with active group detour.
        val pBase = """
            {
              "outbounds": [
                { "type": "selector", "tag": "Proxy", "outbounds": ["plain-node"] },
                { "type": "socks", "tag": "plain-node", "server": "1.2.3.4", "server_port": 1080 }
              ]
            }
        """.trimIndent()
        val pSub = """
            {
              "outbounds": [
                { "type": "selector", "tag": "SubGroup", "outbounds": ["sub-node"] },
                { "type": "socks", "tag": "sub-node", "server": "1.2.3.4", "server_port": 1080, "detour": "SubGroup" }
              ]
            }
        """.trimIndent()
        val mergedDedup = YamlJsonCodec.parseConfigToJsonObject(
            ProfileMerger.merge(listOf("Base" to pBase, "Sub" to pSub), addPrefix = true, deduplicate = true),
        )
        val socksNodes = mergedDedup["outbounds"]!!.jsonArray
            .map { it.jsonObject }
            .filter { it["type"]?.jsonPrimitive?.content == "socks" }
        assertEquals(1, socksNodes.size)
        assertEquals("[Base] plain-node", socksNodes[0]["tag"]?.jsonPrimitive?.content)
    }

    @Test
    fun `merge resolves leaf built-in before dependent built-in even when leaf is also directly referenced`() {
        val base = """
            {
              "outbounds": [
                { "type": "direct", "tag": "d2", "bind_interface": "wlan0" },
                { "type": "direct", "tag": "d1", "detour": "d2" },
                { "type": "socks", "tag": "b1", "server": "1.1.1.1", "server_port": 1080, "detour": "d1" }
              ]
            }
        """.trimIndent()
        // P2 directly references d2 BEFORE P1 references d1 -> d2; BFS visits d2 first, so
        // post-order DFS is required to map d2 -> "d2 (2)" before checking whether d1 collides with base d1.
        val sub = """
            {
              "outbounds": [
                { "type": "direct", "tag": "d2", "bind_interface": "rmnet0" },
                { "type": "direct", "tag": "d1", "detour": "d2" },
                { "type": "socks", "tag": "p2", "server": "2.2.2.2", "server_port": 1080, "detour": "d2" },
                { "type": "socks", "tag": "p1", "server": "3.3.3.3", "server_port": 1080, "detour": "d1" }
              ]
            }
        """.trimIndent()
        val merged = YamlJsonCodec.parseConfigToJsonObject(
            ProfileMerger.merge(listOf("Base" to base, "Sub" to sub), addPrefix = true, deduplicate = true),
        )
        val outbounds = merged["outbounds"]!!.jsonArray.associateBy { it.jsonObject["tag"]!!.jsonPrimitive.content }
        assertEquals("d2 (2)", outbounds["[Sub] p2"]!!.jsonObject["detour"]!!.jsonPrimitive.content)
        assertEquals("d1 (2)", outbounds["[Sub] p1"]!!.jsonObject["detour"]!!.jsonPrimitive.content)
        assertEquals("d2 (2)", outbounds["d1 (2)"]!!.jsonObject["detour"]!!.jsonPrimitive.content)
        assertEquals("rmnet0", outbounds["d2 (2)"]!!.jsonObject["bind_interface"]!!.jsonPrimitive.content)
    }

    @Test
    fun `merge remaps and cleans single-object services mesh_with detour`() {
        val base = """
            {
              "outbounds": [
                { "type": "socks", "tag": "relay", "server": "1.1.1.1", "server_port": 1080 },
                { "type": "direct", "tag": "direct" }
              ],
              "services": [
                {
                  "type": "derp",
                  "tag": "derp-single",
                  "mesh_with": { "server": "derp.example", "detour": "relay" }
                }
              ]
            }
        """.trimIndent()
        val sub = """
            {
              "outbounds": [
                { "type": "socks", "tag": "other", "server": "2.2.2.2", "server_port": 1080 }
              ]
            }
        """.trimIndent()
        val merged = YamlJsonCodec.parseConfigToJsonObject(
            ProfileMerger.merge(listOf("Base" to base, "Sub" to sub), addPrefix = true, deduplicate = false),
        )
        val meshObj = merged["services"]!!.jsonArray[0].jsonObject["mesh_with"]!!.jsonObject
        assertEquals("[Base] relay", meshObj["detour"]!!.jsonPrimitive.content)
    }

    @Test
    fun `merge strips secondary node detour targeting unmerged secondary endpoint even when base shares endpoint tag`() {
        val base = """
            {
              "endpoints": [
                { "type": "wireguard", "tag": "wg-ep" }
              ],
              "outbounds": [
                { "type": "selector", "tag": "Proxy", "outbounds": ["base-node"] },
                { "type": "socks", "tag": "base-node", "server": "1.1.1.1", "server_port": 1080, "detour": "wg-ep" }
              ]
            }
        """.trimIndent()
        val sub = """
            {
              "endpoints": [
                { "type": "tailscale", "tag": "wg-ep" }
              ],
              "outbounds": [
                { "type": "socks", "tag": "sub-node", "server": "2.2.2.2", "server_port": 1080, "detour": "wg-ep" }
              ]
            }
        """.trimIndent()
        val merged = YamlJsonCodec.parseConfigToJsonObject(
            ProfileMerger.merge(listOf("Base" to base, "Sub" to sub), addPrefix = true, deduplicate = true),
        )
        val outbounds = merged["outbounds"]!!.jsonArray.associateBy { it.jsonObject["tag"]!!.jsonPrimitive.content }
        assertEquals("wg-ep", outbounds["[Base] base-node"]!!.jsonObject["detour"]!!.jsonPrimitive.content)
        assertNull(
            "secondary node detour pointing to unmerged secondary endpoint must not silently route into base endpoint",
            outbounds["[Sub] sub-node"]!!.jsonObject["detour"],
        )
    }

    @Test
    fun `merge remaps endpoints tls and certificate_provider detours and avoids circular detour fallback on dropped group`() {
        val base = """
            {
              "endpoints": [
                {
                  "type": "masque",
                  "tag": "m-ep",
                  "tls": { "acme": { "http_client": { "detour": "relay" } } }
                },
                {
                  "type": "ikev2",
                  "tag": "i-ep",
                  "certificate_provider": { "http_client": { "detour": "relay" } }
                }
              ],
              "outbounds": [
                { "type": "selector", "tag": "Proxy", "outbounds": ["relay"] },
                { "type": "socks", "tag": "relay", "server": "1.1.1.1", "server_port": 1080 },
                { "type": "direct", "tag": "direct" }
              ]
            }
        """.trimIndent()
        val sub = """
            {
              "outbounds": [
                { "type": "socks", "tag": "sub-node", "server": "2.2.2.2", "server_port": 1080 }
              ]
            }
        """.trimIndent()
        val merged = YamlJsonCodec.parseConfigToJsonObject(
            ProfileMerger.merge(listOf("Base" to base, "Sub" to sub), addPrefix = true, deduplicate = false),
        )
        val endpoints = merged["endpoints"]!!.jsonArray.associateBy { it.jsonObject["tag"]!!.jsonPrimitive.content }
        assertEquals(
            "[Base] relay",
            endpoints["m-ep"]!!.jsonObject["tls"]!!.jsonObject["acme"]!!.jsonObject["http_client"]!!.jsonObject["detour"]!!.jsonPrimitive.content,
        )
        assertEquals(
            "[Base] relay",
            endpoints["i-ep"]!!.jsonObject["certificate_provider"]!!.jsonObject["http_client"]!!.jsonObject["detour"]!!.jsonPrimitive.content,
        )

        // When a group is dropped while only another group + block remain, outbound detour must
        // be removed rather than remapped back onto the surviving group (which would form a cycle).
        val dropBase = """
            {
              "endpoints": [{ "type": "wireguard", "tag": "wg-ep" }],
              "outbounds": [
                { "type": "selector", "tag": "EmptyGroup", "outbounds": ["ghost"] },
                { "type": "selector", "tag": "SurvivingGroup", "outbounds": ["wg-ep"] },
                { "type": "block", "tag": "block", "detour": "EmptyGroup" }
              ]
            }
        """.trimIndent()
        val dropSub = """{ "outbounds": [] }"""
        val dropMerged = YamlJsonCodec.parseConfigToJsonObject(
            ProfileMerger.merge(listOf("Base" to dropBase, "Sub" to dropSub), addPrefix = false, deduplicate = false),
        )
        val dropOutbounds = dropMerged["outbounds"]!!.jsonArray.associateBy { it.jsonObject["tag"]!!.jsonPrimitive.content }
        assertNull("EmptyGroup must be dropped", dropOutbounds["EmptyGroup"])
        assertNull(
            "outbound detour must not be remapped onto a surviving selector group",
            dropOutbounds["block"]!!.jsonObject["detour"],
        )
    }
}
