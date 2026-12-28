package io.nekohasekai.sfa.override

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class DeclarativePatcherTest {
    @Test
    fun `supports prepend, append, force, delete, and tag-aware merge`() {
        val base = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "log": { "level": "info", "timestamp": true },
              "inbounds": [
                { "type": "tun", "tag": "tun-in", "mtu": 9000 },
                { "type": "mixed", "tag": "mixed-in", "listen_port": 2080 }
              ],
              "route": {
                "rules": [
                  { "protocol": "dns", "action": "hijack-dns" }
                ]
              }
            }
            """.trimIndent(),
        )
        val patch = YamlJsonCodec.parseConfigToJsonObject(
            """
            log!:
              level: debug
            inbounds:
              - tag: tun-in
                mtu: 1400
              - tag: mixed-in
                _delete: true
              - type: socks
                tag: socks-in
                listen_port: 1080
            route:
              +rules:
                - domain: ["example.com"]
                  outbound: direct
              rules+:
                - ip_is_private: true
                  outbound: direct
              -nonexistent: true
            """.trimIndent(),
        )

        val result = DeclarativePatcher.applyPatch(base, patch)

        // log! replaced completely (timestamp removed)
        val logObj = result["log"]!!.jsonObject
        assertEquals("debug", logObj["level"]!!.jsonPrimitive.content)
        assertNull(logObj["timestamp"])

        // inbounds merged by tag: tun-in updated, mixed-in deleted, socks-in added
        val inbounds = result["inbounds"]!!.jsonArray
        assertEquals(2, inbounds.size)
        assertEquals("tun-in", inbounds[0].jsonObject["tag"]!!.jsonPrimitive.content)
        assertEquals(JsonPrimitive(1400), inbounds[0].jsonObject["mtu"])
        assertEquals("socks-in", inbounds[1].jsonObject["tag"]!!.jsonPrimitive.content)

        // rules prepended + appended
        val rules = result["route"]!!.jsonObject["rules"]!!.jsonArray
        assertEquals(3, rules.size)
        assertEquals("example.com", rules[0].jsonObject["domain"]!!.jsonArray[0].jsonPrimitive.content)
        assertEquals("hijack-dns", rules[1].jsonObject["action"]!!.jsonPrimitive.content)
        assertEquals("direct", rules[2].jsonObject["outbound"]!!.jsonPrimitive.content)
        assertFalse(result["route"]!!.jsonObject.containsKey("-nonexistent"))
    }

    @Test
    fun `prepend and append preserve existing single-value Listable fields`() {
        val base = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                { "type": "tun", "tag": "tun-in", "address": "172.19.0.1/30" }
              ]
            }
            """.trimIndent(),
        )
        val patch = YamlJsonCodec.parseConfigToJsonObject(
            """
            inbounds:
              - tag: tun-in
                address+:
                  - "fdfe:dcba:9876::1/126"
            """.trimIndent(),
        )
        val result = DeclarativePatcher.applyPatch(base, patch)
        val addrs = result["inbounds"]!!.jsonArray[0].jsonObject["address"]!!.jsonArray
            .map { it.jsonPrimitive.content }
        assertEquals(listOf("172.19.0.1/30", "fdfe:dcba:9876::1/126"), addrs)
    }

    @Test
    fun `prepend and append deduplicate by tag with patch winning`() {
        val base = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "outbounds": [
                { "type": "socks", "tag": "nodeA", "server": "1.1.1.1", "server_port": 1080 },
                { "type": "socks", "tag": "nodeB", "server": "2.2.2.2", "server_port": 1080 }
              ]
            }
            """.trimIndent(),
        )
        val patch = YamlJsonCodec.parseConfigToJsonObject(
            """
            +outbounds:
              - type: direct
                tag: nodeA
            """.trimIndent(),
        )
        val result = DeclarativePatcher.applyPatch(base, patch)
        val outbounds = result["outbounds"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("nodeA", "nodeB"), outbounds.map { it["tag"]!!.jsonPrimitive.content })
        assertEquals("direct", outbounds[0]["type"]!!.jsonPrimitive.content)

        val appendPatch = YamlJsonCodec.parseConfigToJsonObject(
            """
            outbounds-start:
              - type: block
                tag: nodeB
            """.trimIndent(),
        )
        val result2 = DeclarativePatcher.applyPatch(base, appendPatch)
        val tags2 = result2["outbounds"]!!.jsonArray.map { it.jsonObject["tag"]!!.jsonPrimitive.content }
        assertEquals(listOf("nodeB", "nodeA"), tags2)
    }

    @Test
    fun `supports _replace, key-force, key-end, and ignores -key false`() {
        val base = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "keep": "yes",
              "log": { "level": "info", "timestamp": true },
              "inbounds": [
                { "type": "tun", "tag": "tun-in", "mtu": 9000, "strict_route": true }
              ],
              "route": {
                "rules": [{ "protocol": "dns", "action": "hijack-dns" }]
              }
            }
            """.trimIndent(),
        )
        val patch = YamlJsonCodec.parseConfigToJsonObject(
            """
            -keep: false
            log-force:
              level: error
            inbounds:
              - tag: tun-in
                type: tun
                mtu: 1400
                _replace: true
            route:
              rules-end:
                - ip_is_private: true
                  outbound: direct
            """.trimIndent(),
        )

        val result = DeclarativePatcher.applyPatch(base, patch)
        assertEquals("yes", result["keep"]!!.jsonPrimitive.content)
        assertEquals("error", result["log"]!!.jsonObject["level"]!!.jsonPrimitive.content)
        assertNull(result["log"]!!.jsonObject["timestamp"])
        val tun = result["inbounds"]!!.jsonArray[0].jsonObject
        assertEquals(JsonPrimitive(1400), tun["mtu"])
        assertNull(tun["strict_route"])
        assertNull(tun["_replace"])
        val rules = result["route"]!!.jsonObject["rules"]!!.jsonArray
        assertEquals(2, rules.size)
        assertEquals("direct", rules[1].jsonObject["outbound"]!!.jsonPrimitive.content)
    }

    @Test
    fun `prepend and append strip _replace and honor _delete on tag-keyed sections`() {
        val base = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "outbounds": [
                { "type": "direct", "tag": "direct" },
                { "type": "block", "tag": "block" }
              ]
            }
            """.trimIndent(),
        )
        val patch = YamlJsonCodec.parseConfigToJsonObject(
            """
            +outbounds:
              - tag: block
                _delete: true
              - tag: direct
                type: direct
                _replace: true
            """.trimIndent(),
        )
        val result = DeclarativePatcher.applyPatch(base, patch)
        val outbounds = result["outbounds"]!!.jsonArray
        assertEquals(1, outbounds.size)
        val ob = outbounds[0].jsonObject
        assertEquals("direct", ob["tag"]!!.jsonPrimitive.content)
        assertNull(ob["_replace"])
        assertNull(ob["_delete"])
    }

    @Test
    fun `empty array replaces tag-keyed section while empty prepend keeps existing`() {
        val base = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "outbounds": [
                { "type": "direct", "tag": "direct" }
              ]
            }
            """.trimIndent(),
        )
        val clearPatch = YamlJsonCodec.parseConfigToJsonObject("outbounds: []")
        val cleared = DeclarativePatcher.applyPatch(base, clearPatch)
        assertEquals(0, cleared["outbounds"]!!.jsonArray.size)

        val emptyPrepend = YamlJsonCodec.parseConfigToJsonObject("+outbounds: []")
        val preserved = DeclarativePatcher.applyPatch(base, emptyPrepend)
        assertEquals(1, preserved["outbounds"]!!.jsonArray.size)
    }

    @Test
    fun `null tag does not trigger tag merge and missing target strips _delete and _replace`() {
        val base = YamlJsonCodec.parseConfigToJsonObject("{}")
        val patchMissing = YamlJsonCodec.parseConfigToJsonObject(
            """
            outbounds:
              - tag: gone
                _delete: true
              - tag: kept
                type: direct
                _replace: true
            """.trimIndent(),
        )
        val mergedMissing = DeclarativePatcher.applyPatch(base, patchMissing)
        val outbounds = mergedMissing["outbounds"]!!.jsonArray
        assertEquals(1, outbounds.size)
        assertEquals("kept", outbounds[0].jsonObject["tag"]!!.jsonPrimitive.content)
        assertNull(outbounds[0].jsonObject["_replace"])
        assertNull(outbounds[0].jsonObject["_delete"])

        val patchNullTag = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "items": [{ "tag": null, "value": 1 }]
            }
            """.trimIndent(),
        )
        val mergedNull = DeclarativePatcher.applyPatch(base, patchNullTag)
        assertEquals(1, mergedNull["items"]!!.jsonArray.size)
    }

    @Test
    fun `modifiers inside newly created nested objects and newly added tagged items are evaluated`() {
        val base = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [],
              "outbounds": [{ "type": "direct", "tag": "direct" }]
            }
            """.trimIndent(),
        )
        val patch = YamlJsonCodec.parseConfigToJsonObject(
            """
            route:
              rules+:
                - domain_suffix: example.com
                  outbound: direct
              -unused_key: true
            outbounds:
              - tag: new-out
                type: socks
                server!: 127.0.0.1
            """.trimIndent(),
        )
        val result = DeclarativePatcher.applyPatch(base, patch)
        val route = result["route"]!!.jsonObject
        assertNull(route["rules+"])
        assertNull(route["-unused_key"])
        val rules = route["rules"]!!.jsonArray
        assertEquals(1, rules.size)
        assertEquals("example.com", rules[0].jsonObject["domain_suffix"]!!.jsonPrimitive.content)

        val newOut = result["outbounds"]!!.jsonArray[1].jsonObject
        assertEquals("new-out", newOut["tag"]!!.jsonPrimitive.content)
        assertNull(newOut["server!"])
        assertEquals("127.0.0.1", newOut["server"]!!.jsonPrimitive.content)
    }

    @Test
    fun `force modifiers normalize nested directives and mixed multi-tag rule_set arrays merge without leaking meta keys`() {
        val base = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "route": {
                "final": "old",
                "rule_set": [
                  { "tag": "geosite-cn", "type": "remote", "url": "https://a.test/cn.srs" },
                  { "tag": ["geoip-cn", "geoip-priv"], "type": "remote", "url": "https://a.test/{tag}.srs" }
                ]
              }
            }
            """.trimIndent(),
        )
        val forcePatch = YamlJsonCodec.parseConfigToJsonObject(
            """
            route!:
              final: direct
              -stale: true
              rules+:
                - outbound: direct
            """.trimIndent(),
        )
        val forced = DeclarativePatcher.applyPatch(base, forcePatch)
        val forcedRoute = forced["route"]!!.jsonObject
        assertEquals("direct", forcedRoute["final"]!!.jsonPrimitive.content)
        assertNull(forcedRoute["-stale"])
        assertNull(forcedRoute["rules+"])
        assertEquals(1, forcedRoute["rules"]!!.jsonArray.size)

        val mixedPatch = YamlJsonCodec.parseConfigToJsonObject(
            """
            route:
              rule_set:
                - tag: geosite-cn
                  _delete: true
                - tag: ["geoip-cn", "geoip-priv"]
                  download_detour: direct
            """.trimIndent(),
        )
        val mixed = DeclarativePatcher.applyPatch(base, mixedPatch)
        val ruleSets = mixed["route"]!!.jsonObject["rule_set"]!!.jsonArray
        assertEquals(1, ruleSets.size)
        assertEquals("direct", ruleSets[0].jsonObject["download_detour"]!!.jsonPrimitive.content)
        assertNull(ruleSets[0].jsonObject["_delete"])
    }

    @Test
    fun `prepend and append modifiers deduplicate sing-box 1 15 multi-tag rule_set arrays`() {
        val base = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "route": {
                "rule_set": [
                  { "tag": ["geoip-cn", "geoip-priv"], "type": "remote", "url": "https://old.test/{tag}.srs" },
                  { "tag": "geosite-ads", "type": "remote", "url": "https://old.test/ads.srs" }
                ]
              }
            }
            """.trimIndent(),
        )
        val patch = YamlJsonCodec.parseConfigToJsonObject(
            """
            route:
              +rule_set:
                - tag: ["geoip-cn", "geoip-priv"]
                  type: remote
                  url: https://new.test/{tag}.srs
            """.trimIndent(),
        )
        val merged = DeclarativePatcher.applyPatch(base, patch)
        val ruleSets = merged["route"]!!.jsonObject["rule_set"]!!.jsonArray
        assertEquals(2, ruleSets.size)
        assertEquals("https://new.test/{tag}.srs", ruleSets[0].jsonObject["url"]!!.jsonPrimitive.content)
        assertEquals("geosite-ads", ruleSets[1].jsonObject["tag"]!!.jsonPrimitive.content)
    }

    @Test
    fun `merge matches multi-tag arrays regardless of element order or single-tag overlap`() {
        val base = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "route": {
                "rule_set": [
                  { "tag": ["geoip-cn", "geoip-priv"], "type": "remote", "url": "https://old.test/{tag}.srs" }
                ]
              }
            }
            """.trimIndent(),
        )
        val reorderPatch = YamlJsonCodec.parseConfigToJsonObject(
            """
            route:
              rule_set:
                - tag: ["geoip-priv", "geoip-cn"]
                  download_detour: direct
            """.trimIndent(),
        )
        val updated = DeclarativePatcher.applyPatch(base, reorderPatch)["route"]!!.jsonObject["rule_set"]!!.jsonArray
        assertEquals(1, updated.size)
        assertEquals("direct", updated[0].jsonObject["download_detour"]!!.jsonPrimitive.content)

        val deletePatch = YamlJsonCodec.parseConfigToJsonObject(
            """
            route:
              rule_set:
                - tag: geoip-cn
                  _delete: true
            """.trimIndent(),
        )
        val afterDelete = DeclarativePatcher.applyPatch(base, deletePatch)["route"]!!.jsonObject["rule_set"]!!.jsonArray
        assertEquals(0, afterDelete.size)
    }

    @Test
    fun `multi-tag delete and replace remove all colliding base entries`() {
        val base = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "route": {
                "rule_set": [
                  { "tag": "geosite-cn", "type": "remote", "url": "https://a.test/1.srs" },
                  { "tag": "geoip-cn", "type": "remote", "url": "https://a.test/2.srs" },
                  { "tag": "keep-me", "type": "remote", "url": "https://a.test/3.srs" }
                ]
              }
            }
            """.trimIndent(),
        )
        val deletePatch = YamlJsonCodec.parseConfigToJsonObject(
            """
            route:
              rule_set:
                - tag: ["geosite-cn", "geoip-cn"]
                  _delete: true
            """.trimIndent(),
        )
        val afterDelete = DeclarativePatcher.applyPatch(base, deletePatch)["route"]!!.jsonObject["rule_set"]!!.jsonArray
        assertEquals(1, afterDelete.size)
        assertEquals("keep-me", afterDelete[0].jsonObject["tag"]!!.jsonPrimitive.content)

        val replacePatch = YamlJsonCodec.parseConfigToJsonObject(
            """
            route:
              rule_set:
                - tag: ["geosite-cn", "geoip-cn"]
                  _replace: true
                  type: local
                  path: /data/cn.srs
            """.trimIndent(),
        )
        val afterReplace = DeclarativePatcher.applyPatch(base, replacePatch)["route"]!!.jsonObject["rule_set"]!!.jsonArray
        assertEquals(2, afterReplace.size)
        assertEquals("/data/cn.srs", afterReplace[0].jsonObject["path"]!!.jsonPrimitive.content)
        assertEquals("keep-me", afterReplace[1].jsonObject["tag"]!!.jsonPrimitive.content)
    }

    @Test
    fun `array prepend and append ignore null YAML blocks without injecting JsonNull`() {
        val base = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "route": {
                "rules": [{ "domain": "example.com", "outbound": "direct" }]
              }
            }
            """.trimIndent(),
        )
        val emptyBlockPatch = YamlJsonCodec.parseConfigToJsonObject(
            """
            route:
              +rules:
                # commented out
              rules+:
            """.trimIndent(),
        )
        val rules = DeclarativePatcher.applyPatch(base, emptyBlockPatch)["route"]!!.jsonObject["rules"]!!.jsonArray
        assertEquals(1, rules.size)
        assertEquals("example.com", rules[0].jsonObject["domain"]!!.jsonPrimitive.content)
    }

    @Test
    fun `free-form header and host maps preserve keys with modifier-like suffixes and combineArray honors intra-batch delete`() {
        val base = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "outbounds": [
                { "type": "direct", "tag": "direct" },
                { "type": "socks", "tag": "keep", "server": "1.1.1.1", "server_port": 1080 }
              ]
            }
            """.trimIndent(),
        )
        val patch = YamlJsonCodec.parseConfigToJsonObject(
            """
            outbounds:
              - tag: keep
                transport:
                  type: ws
                  headers:
                    x-front-end: "v1"
                    x-force: "true"
                    -custom-dash: "lit"
            outbounds+:
              - tag: temp-node
                type: socks
                server: "2.2.2.2"
                server_port: 1080
              - tag: temp-node
                _delete: true
            """.trimIndent(),
        )
        val res = DeclarativePatcher.applyPatch(base, patch)
        val outbounds = res["outbounds"]!!.jsonArray.associateBy { it.jsonObject["tag"]!!.jsonPrimitive.content }
        assertFalse("later _delete: true in same patch array must remove earlier temp-node", outbounds.containsKey("temp-node"))
        val headers = outbounds["keep"]!!.jsonObject["transport"]!!.jsonObject["headers"]!!.jsonObject
        assertEquals("v1", headers["x-front-end"]?.jsonPrimitive?.content)
        assertEquals("true", headers["x-force"]?.jsonPrimitive?.content)
        assertEquals("lit", headers["-custom-dash"]?.jsonPrimitive?.content)
    }

    @Test
    fun `single-tag property merge preserves sibling tags on multi-tag rule_set entries`() {
        val base = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "route": {
                "rule_set": [
                  { "tag": ["geoip-cn", "geoip-private"], "type": "remote", "url": "https://a.test/1.srs" }
                ]
              }
            }
            """.trimIndent(),
        )
        val mergePatch = YamlJsonCodec.parseConfigToJsonObject(
            """
            route:
              rule_set:
                - tag: geoip-cn
                  update_interval: 1d
            """.trimIndent(),
        )
        val merged = DeclarativePatcher.applyPatch(base, mergePatch)
        val rsMerged = merged["route"]!!.jsonObject["rule_set"]!!.jsonArray[0].jsonObject
        assertEquals(
            listOf("geoip-cn", "geoip-private"),
            rsMerged["tag"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals("1d", rsMerged["update_interval"]?.jsonPrimitive?.content)
    }

    @Test
    fun `selector outbounds with sing-box 1_15 object OutboundReference replaces cleanly without duplicates`() {
        val base = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "outbounds": [
                { "type": "selector", "tag": "proxy", "outbounds": ["node-a", "node-b", "stale-node"] }
              ]
            }
            """.trimIndent(),
        )
        val patch = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "outbounds": [
                {
                  "tag": "proxy",
                  "outbounds": [
                    { "tag": "node-a", "override_address": "1.1.1.1" },
                    "node-b"
                  ]
                }
              ]
            }
            """.trimIndent(),
        )
        val result = DeclarativePatcher.applyPatch(base, patch)
        val members = result["outbounds"]!!.jsonArray[0].jsonObject["outbounds"]!!.jsonArray
        assertEquals(2, members.size)
        assertEquals("node-a", members[0].jsonObject["tag"]!!.jsonPrimitive.content)
        assertEquals("1.1.1.1", members[0].jsonObject["override_address"]!!.jsonPrimitive.content)
        assertEquals("node-b", members[1].jsonPrimitive.content)
    }
}
