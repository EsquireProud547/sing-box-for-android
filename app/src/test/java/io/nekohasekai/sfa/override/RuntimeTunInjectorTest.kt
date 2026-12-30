package io.nekohasekai.sfa.override

import io.nekohasekai.sfa.constant.ServiceMode
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeTunInjectorTest {
    private val baseConfig = YamlJsonCodec.parseConfigToJsonObject(
        """
        {
          "inbounds": [
            {
              "type": "tun",
              "tag": "tun-in",
              "address": ["172.19.0.1/30", "fdfe:dcba:9876::1/126"],
              "include_uid": [1000],
              "include_interface": ["wlan0"],
              "auto_route": true
            }
          ],
          "route": {
            "rule_set": [
              { "tag": "geoip-cn", "type": "local", "format": "binary", "path": "cn.srs" }
            ]
          }
        }
        """.trimIndent(),
    )

    @Test
    fun `VPN mode preserves profile UID and interface fields and merges package list`() {
        val params = RuntimeTunParams(
            runMode = ServiceMode.VPN,
            mtu = 1500,
            ipv6Enabled = false,
            bypassPrivateNetwork = true,
            perAppEnabled = true,
            perAppMode = RuntimeTunParams.PER_APP_EXCLUDE,
            perAppPackages = setOf("com.tencent.mm#0", "io.narabox.android"),
            myPackageName = "io.narabox.android",
        )
        val out = RuntimeTunInjector.inject(baseConfig, params)
        val tun = out["inbounds"]!!.jsonArray[0].jsonObject

        assertEquals(1500, tun["mtu"]!!.jsonPrimitive.int)
        assertFalse(tun["auto_redirect"]!!.jsonPrimitive.boolean)
        assertEquals(listOf(1000), tun["include_uid"]!!.jsonArray.map { it.jsonPrimitive.int })
        assertEquals(listOf("wlan0"), tun["include_interface"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(listOf("172.19.0.1/30"), tun["address"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertTrue(tun["route_exclude_address"]!!.jsonArray.any { it.jsonPrimitive.content == "192.168.0.0/16" })
        val excludeCidrs = tun["route_exclude_address"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertFalse("loopback route makes VpnService.Builder throw Bad address", excludeCidrs.contains("127.0.0.0/8"))
        assertFalse("loopback route makes VpnService.Builder throw Bad address", excludeCidrs.contains("::1/128"))
        assertEquals(listOf("com.tencent.mm"), tun["exclude_package"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertNull(out["route"]?.jsonObject?.get("default_mark"))
    }

    @Test
    fun `ROOT_TUN mode sets auto_redirect, UIDs with 0 and 1052, hotspot lo, and rule_set`() {
        val params = RuntimeTunParams(
            runMode = ServiceMode.ROOT_TUN,
            mtu = 9000,
            ipv6Enabled = true,
            strictRoute = true,
            autoRedirect = true,
            overrideAndroidVpn = true,
            perAppEnabled = true,
            perAppMode = RuntimeTunParams.PER_APP_INCLUDE,
            resolvedUids = listOf(10123, 10010123),
            myUid = 10999,
            sharedInterfaces = listOf("wlan2", "ap0"),
            bypassRuleSetTags = listOf("geoip-cn", "nonexistent-tag"),
        )
        val out = RuntimeTunInjector.inject(baseConfig, params)
        val tun = out["inbounds"]!!.jsonArray[0].jsonObject

        assertTrue(tun["auto_route"]!!.jsonPrimitive.boolean)
        assertTrue(tun["auto_redirect"]!!.jsonPrimitive.boolean)
        assertTrue(tun["strict_route"]!!.jsonPrimitive.boolean)
        assertEquals(listOf(0, 1052, 10123, 10010123), tun["include_uid"]!!.jsonArray.map { it.jsonPrimitive.int })
        assertEquals(listOf(10999), tun["exclude_uid"]!!.jsonArray.map { it.jsonPrimitive.int })
        assertEquals(listOf("lo", "wlan0", "wlan2", "ap0"), tun["include_interface"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(listOf("geoip-cn"), tun["route_exclude_address_set"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(JsonPrimitive(true), out["route"]!!.jsonObject["override_android_vpn"])
        // sing-box v1.15 forbids route.default_mark when tun.auto_redirect is enabled.
        assertNull(out["route"]!!.jsonObject["default_mark"])
    }

    @Test
    fun `ROOT_TUN mode without auto_redirect sets default_mark and preserves custom mark`() {
        val outDefault = RuntimeTunInjector.inject(
            baseConfig,
            RuntimeTunParams(runMode = ServiceMode.ROOT_TUN, autoRedirect = false),
        )
        assertEquals(RuntimeTunInjector.DEFAULT_ROOT_TUN_MARK, outDefault["route"]!!.jsonObject["default_mark"]!!.jsonPrimitive.int)

        val customConfig = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                {
                  "type": "tun",
                  "tag": "tun-in",
                  "address": ["172.19.0.1/30"]
                }
              ],
              "route": {
                "default_mark": 134217728
              }
            }
            """.trimIndent(),
        )
        val out = RuntimeTunInjector.inject(
            customConfig,
            RuntimeTunParams(runMode = ServiceMode.ROOT_TUN, autoRedirect = false),
        )
        assertEquals(134217728, out["route"]!!.jsonObject["default_mark"]!!.jsonPrimitive.int)

        val outAutoRedirect = RuntimeTunInjector.inject(
            customConfig,
            RuntimeTunParams(runMode = ServiceMode.ROOT_TUN, autoRedirect = true),
        )
        assertNull(outAutoRedirect["route"]!!.jsonObject["default_mark"])
    }

    @Test
    fun `ROOT_TUN mode with auto_redirect and rootBypassDirect rewrites direct rules to bypass`() {
        val cfg = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                { "type": "tun", "tag": "tun-in", "address": ["172.19.0.1/30"] }
              ],
              "outbounds": [
                { "type": "direct", "tag": "my-direct" },
                { "type": "selector", "tag": "proxy", "outbounds": ["my-direct"] }
              ],
              "route": {
                "rules": [
                  { "action": "sniff" },
                  { "protocol": "dns", "action": "hijack-dns" },
                  { "ip_is_private": true, "outbound": "my-direct" },
                  { "rule_set": ["geoip-cn"], "action": "route", "outbound": "my-direct" },
                  { "domain_suffix": ["google.com"], "outbound": "proxy" }
                ]
              }
            }
            """.trimIndent(),
        )
        val bypassed = RuntimeTunInjector.inject(
            cfg,
            RuntimeTunParams(
                runMode = ServiceMode.ROOT_TUN,
                autoRedirect = true,
                rootBypassDirect = true,
            ),
        )
        val rules = nonPort853Rules(bypassed["route"]!!.jsonObject)
        assertEquals("sniff", rules[0]["action"]!!.jsonPrimitive.content)
        assertEquals("hijack-dns", rules[1]["action"]!!.jsonPrimitive.content)
        assertEquals("bypass", rules[2]["action"]!!.jsonPrimitive.content)
        assertEquals("my-direct", rules[2]["outbound"]!!.jsonPrimitive.content)
        assertEquals("bypass", rules[3]["action"]!!.jsonPrimitive.content)
        assertEquals("my-direct", rules[3]["outbound"]!!.jsonPrimitive.content)
        assertNull(rules[4]["action"])

        val noAutoRedirect = RuntimeTunInjector.inject(
            cfg,
            RuntimeTunParams(
                runMode = ServiceMode.ROOT_TUN,
                autoRedirect = false,
                rootBypassDirect = true,
            ),
        )
        assertNull(nonPort853Rules(noAutoRedirect["route"]!!.jsonObject)[2]["action"])

        val vpnMode = RuntimeTunInjector.inject(
            cfg,
            RuntimeTunParams(
                runMode = ServiceMode.VPN,
                autoRedirect = true,
                rootBypassDirect = true,
            ),
        )
        assertNull(nonPort853Rules(vpnMode["route"]!!.jsonObject)[2]["action"])
    }

    @Test
    fun `VPN mode injects P1 and P2 tuning options and resolves conflicts`() {
        val fullConfig = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "dns": {
                "servers": [
                  { "tag": "remote", "type": "udp", "server": "8.8.8.8" }
                ],
                "disable_cache": true,
                "disable_expire": true
              },
              "inbounds": [
                {
                  "type": "tun",
                  "tag": "tun-in",
                  "address": ["172.19.0.1/30"],
                  "exclude_mptcp": true,
                  "auto_route": true
                }
              ],
              "outbounds": [
                { "type": "selector", "tag": "proxy", "outbounds": ["node1"] },
                { "type": "urltest", "tag": "auto", "outbounds": ["node1"] },
                { "type": "vless", "tag": "node1", "server": "1.2.3.4", "server_port": 443, "uuid": "00000000-0000-0000-0000-000000000000" },
                { "type": "vless", "tag": "node2", "server": "1.2.3.5", "server_port": 443, "uuid": "00000000-0000-0000-0000-000000000000", "detour": "node1" },
                { "type": "direct", "tag": "direct" },
                { "type": "block", "tag": "block" }
              ],
              "route": {
                "default_interface": "wlan0",
                "rules": [
                  { "action": "sniff" },
                  { "outbound": "direct", "ip_is_private": true }
                ]
              }
            }
            """.trimIndent(),
        )
        val out = RuntimeTunInjector.inject(
            fullConfig,
            RuntimeTunParams(
                runMode = ServiceMode.VPN,
                stack = "system",
                udpMapping = "address_dependent",
                udpFiltering = "endpoint_independent",
                udpTimeout = "3m",
                udpNatMax = 8192,
                appendHttpProxy = true,
                dnsOptimisticEnabled = true,
                dnsOptimisticTimeout = "7d",
                cacheStoreDns = true,
                dnsStrategy = "prefer_ipv4",
                dnsTimeout = "5s",
                dnsCacheCapacity = 4096,
                networkStrategy = "fallback",
                fallbackDelay = "200ms",
                findProcess = "disabled",
                sniffMode = "enabled",
                sniffTimeout = "100ms",
                tcpFastOpen = true,
                tcpMultiPath = true,
                udpFragment = true,
                connectTimeout = "5s",
                tcpKeepAliveMode = "power_save",
            ),
        )
        val tun = out["inbounds"]!!.jsonArray[0].jsonObject
        assertEquals("system", tun["stack"]!!.jsonPrimitive.content)
        assertEquals("address_dependent", tun["udp_mapping"]!!.jsonPrimitive.content)
        assertEquals("endpoint_independent", tun["udp_filtering"]!!.jsonPrimitive.content)
        assertEquals("3m", tun["udp_timeout"]!!.jsonPrimitive.content)
        assertEquals(8192, tun["udp_nat_max"]!!.jsonPrimitive.int)
        assertTrue(tun["exclude_mptcp"]!!.jsonPrimitive.boolean)
        val httpProxy = tun["platform"]!!.jsonObject["http_proxy"]!!.jsonObject
        assertTrue(httpProxy["enabled"]!!.jsonPrimitive.boolean)
        assertEquals("127.0.0.1", httpProxy["server"]!!.jsonPrimitive.content)
        assertEquals(2080, httpProxy["server_port"]!!.jsonPrimitive.int)
        assertEquals(2, out["inbounds"]!!.jsonArray.size)

        val dns = out["dns"]!!.jsonObject
        assertNull(dns["disable_cache"])
        assertNull(dns["disable_expire"])
        assertEquals("7d", dns["optimistic"]!!.jsonObject["timeout"]!!.jsonPrimitive.content)
        assertEquals("prefer_ipv4", dns["strategy"]!!.jsonPrimitive.content)
        assertEquals("5s", dns["timeout"]!!.jsonPrimitive.content)
        assertEquals(4096, dns["cache_capacity"]!!.jsonPrimitive.int)

        val cacheFile = out["experimental"]!!.jsonObject["cache_file"]!!.jsonObject
        assertTrue(cacheFile["enabled"]!!.jsonPrimitive.boolean)
        assertTrue(cacheFile["store_dns"]!!.jsonPrimitive.boolean)

        val route = out["route"]!!.jsonObject
        assertEquals("fallback", route["default_network_strategy"]!!.jsonPrimitive.content)
        assertEquals("200ms", route["default_fallback_delay"]!!.jsonPrimitive.content)
        assertTrue(route["auto_detect_interface"]!!.jsonPrimitive.boolean)
        assertNull(route["default_interface"])
        assertFalse(route["find_process"]!!.jsonPrimitive.boolean)
        val routeRules = nonPort853Rules(route)
        assertEquals("100ms", routeRules[0]["timeout"]!!.jsonPrimitive.content)
        assertNull(routeRules[1]["action"])

        val outbounds = out["outbounds"]!!.jsonArray.associateBy { it.jsonObject["tag"]!!.jsonPrimitive.content }
        assertNull(outbounds["proxy"]!!.jsonObject["tcp_fast_open"])
        assertNull(outbounds["auto"]!!.jsonObject["tcp_fast_open"])
        assertNull(outbounds["block"]!!.jsonObject["tcp_fast_open"])
        assertNull(outbounds["node2"]!!.jsonObject["tcp_fast_open"])
        val node1 = outbounds["node1"]!!.jsonObject
        assertTrue(node1["tcp_fast_open"]!!.jsonPrimitive.boolean)
        assertTrue(node1["tcp_multi_path"]!!.jsonPrimitive.boolean)
        assertTrue(node1["udp_fragment"]!!.jsonPrimitive.boolean)
        assertEquals("5s", node1["connect_timeout"]!!.jsonPrimitive.content)
        assertEquals("10m", node1["tcp_keep_alive"]!!.jsonPrimitive.content)
        assertEquals("120s", node1["tcp_keep_alive_interval"]!!.jsonPrimitive.content)
        assertTrue(outbounds["direct"]!!.jsonObject["tcp_fast_open"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun `ROOT_TUN mode ignores VPN-only options and VPN mode reuses existing mixed inbound`() {
        val cfg = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                { "type": "tun", "tag": "tun-in", "address": ["172.19.0.1/30"] },
                { "type": "mixed", "tag": "local", "listen": "0.0.0.0", "listen_port": 7890 }
              ],
              "outbounds": [
                { "type": "direct", "tag": "direct" }
              ],
              "route": {
                "rules": [
                  { "action": "sniff" },
                  { "ip_is_private": true, "outbound": "direct" }
                ]
              }
            }
            """.trimIndent(),
        )
        val rootOut = RuntimeTunInjector.inject(
            cfg,
            RuntimeTunParams(
                runMode = ServiceMode.ROOT_TUN,
                autoRedirect = true,
                networkStrategy = "hybrid",
                appendHttpProxy = true,
                sniffMode = "disabled",
                tcpKeepAliveMode = "disabled",
            ),
        )
        val rootTun = rootOut["inbounds"]!!.jsonArray[0].jsonObject
        assertNull(rootTun["platform"])
        assertNull(rootOut["route"]!!.jsonObject["default_network_strategy"])
        val rootRules = nonPort853Rules(rootOut["route"]!!.jsonObject)
        assertEquals(1, rootRules.size)
        assertNull(rootRules[0]["action"])
        assertEquals("direct", rootRules[0]["outbound"]!!.jsonPrimitive.content)
        assertTrue(rootOut["outbounds"]!!.jsonArray[0].jsonObject["disable_tcp_keep_alive"]!!.jsonPrimitive.boolean)

        val vpnOut = RuntimeTunInjector.inject(
            cfg,
            RuntimeTunParams(runMode = ServiceMode.VPN, appendHttpProxy = true),
        )
        val httpProxy = vpnOut["inbounds"]!!.jsonArray[0].jsonObject["platform"]!!.jsonObject["http_proxy"]!!.jsonObject
        assertEquals("127.0.0.1", httpProxy["server"]!!.jsonPrimitive.content)
        assertEquals(7890, httpProxy["server_port"]!!.jsonPrimitive.int)
        assertEquals(2, vpnOut["inbounds"]!!.jsonArray.size)
    }

    @Test
    fun `VPN mode skips auth or TLS mixed inbound for http_proxy and strips default_fallback_delay on hybrid`() {
        val cfg = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                { "type": "tun", "tag": "tun-in", "address": ["172.19.0.1/30"], "route_address": "fdfe::/64" },
                { "type": "mixed", "tag": "auth-in", "listen": "127.0.0.1", "listen_port": 7890, "users": [{"username": "u", "password": "p"}] },
                { "type": "http", "tag": "tls-in", "listen": "127.0.0.1", "listen_port": 7891, "tls": {"enabled": true} }
              ],
              "route": {
                "default_fallback_delay": "300ms"
              }
            }
            """.trimIndent(),
        )
        val out = RuntimeTunInjector.inject(
            cfg,
            RuntimeTunParams(
                runMode = ServiceMode.VPN,
                ipv6Enabled = false,
                appendHttpProxy = true,
                networkStrategy = "hybrid",
                fallbackDelay = "500ms",
            ),
        )
        val tun = out["inbounds"]!!.jsonArray[0].jsonObject
        assertNull(tun["route_address"])
        val httpProxy = tun["platform"]!!.jsonObject["http_proxy"]!!.jsonObject
        assertEquals(2080, httpProxy["server_port"]!!.jsonPrimitive.int)
        assertEquals(4, out["inbounds"]!!.jsonArray.size)
        val route = out["route"]!!.jsonObject
        assertEquals("hybrid", route["default_network_strategy"]!!.jsonPrimitive.content)
        assertNull(route["default_fallback_delay"])
    }

    @Test
    fun `preserves single-value Listable fields, filters dns_address, falls back empty IPv6-only address, and strips outbound routing_mark on auto_redirect`() {
        val cfg = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                {
                  "type": "tun",
                  "tag": "tun-in",
                  "address": ["fdfe:dcba:9876::1/126"],
                  "dns_address": ["172.19.0.2", "fdfe:dcba:9876::2"],
                  "route_exclude_address": "198.51.100.0/24",
                  "exclude_uid": 10050
                }
              ],
              "outbounds": [
                { "type": "direct", "tag": "direct", "routing_mark": "0x200000" }
              ],
              "route": {
                "default_mark": "0x04000000"
              }
            }
            """.trimIndent(),
        )
        val out = RuntimeTunInjector.inject(
            cfg,
            RuntimeTunParams(
                runMode = ServiceMode.ROOT_TUN,
                ipv6Enabled = false,
                bypassPrivateNetwork = true,
                autoRedirect = true,
                myUid = 10234,
            ),
        )
        val tun = out["inbounds"]!!.jsonArray[0].jsonObject
        assertEquals(listOf("172.19.0.1/30"), tun["address"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(listOf("172.19.0.2"), tun["dns_address"]!!.jsonArray.map { it.jsonPrimitive.content })
        val excludesElem = tun["route_exclude_address"]!!
        val excludes = when (excludesElem) {
            is kotlinx.serialization.json.JsonArray -> excludesElem.map { it.jsonPrimitive.content }
            else -> listOf(excludesElem.jsonPrimitive.content)
        }
        assertEquals(listOf("198.51.100.0/24"), excludes)
        val excludeUids = tun["exclude_uid"]!!.jsonArray.map { it.jsonPrimitive.int }
        assertEquals(listOf(10050, 10234), excludeUids)
        val route = out["route"]!!.jsonObject
        val routeRules = route["rules"]!!.jsonArray
        assertTrue(
            routeRules.any { elem ->
                val obj = elem.jsonObject
                obj["ip_is_private"]?.jsonPrimitive?.boolean == true &&
                    obj["action"]?.jsonPrimitive?.content == "bypass"
            },
        )
        assertNull(route["default_mark"])
        val direct = out["outbounds"]!!.jsonArray[0].jsonObject
        assertNull(direct["routing_mark"])
    }

    @Test
    fun `ROOT_TUN explicit zero default_mark falls back to DEFAULT_ROOT_TUN_MARK`() {
        val cfg = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                { "type": "tun", "tag": "tun-in", "address": "172.19.0.1/30" }
              ],
              "route": { "default_mark": 0 }
            }
            """.trimIndent(),
        )
        val out = RuntimeTunInjector.inject(
            cfg,
            RuntimeTunParams(
                runMode = ServiceMode.ROOT_TUN,
                autoRedirect = false,
                myUid = 10234,
            ),
        )
        assertEquals(
            RuntimeTunInjector.DEFAULT_ROOT_TUN_MARK,
            out["route"]!!.jsonObject["default_mark"]!!.jsonPrimitive.int,
        )

        val cfgHex = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                { "type": "tun", "tag": "tun-in", "address": "172.19.0.1/30" }
              ],
              "route": { "default_mark": "0x0" }
            }
            """.trimIndent(),
        )
        val outHex = RuntimeTunInjector.inject(
            cfgHex,
            RuntimeTunParams(runMode = ServiceMode.ROOT_TUN, autoRedirect = false, myUid = 10234),
        )
        assertEquals(
            RuntimeTunInjector.DEFAULT_ROOT_TUN_MARK,
            outHex["route"]!!.jsonObject["default_mark"]!!.jsonPrimitive.int,
        )
    }

    @Test
    fun `VPN mode preserves upstream route_exclude_address_set and merges package lists`() {
        val cfg = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                {
                  "type": "tun",
                  "tag": "tun-in",
                  "address": "172.19.0.1/30",
                  "auto_route": true,
                  "route_exclude_address_set": ["cn-ip"],
                  "include_package": ["com.profile.app"],
                  "exclude_package": ["com.profile.excluded"]
                }
              ],
              "route": {
                "rule_set": [{ "tag": "cn-ip", "type": "inline", "rules": [] }]
              }
            }
            """.trimIndent(),
        )
        val out = RuntimeTunInjector.inject(
            cfg,
            RuntimeTunParams(
                runMode = ServiceMode.VPN,
                autoRedirect = true,
                perAppEnabled = true,
                perAppMode = RuntimeTunParams.PER_APP_INCLUDE,
                perAppPackages = setOf("com.user.included", "com.profile.app"),
                myPackageName = "io.narabox.android",
            ),
        )
        val tun = out["inbounds"]!!.jsonArray[0].jsonObject
        assertEquals(
            listOf("cn-ip"),
            tun["route_exclude_address_set"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals(
            listOf("com.profile.app", "com.user.included", "io.narabox.android"),
            tun["include_package"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals(
            listOf("com.profile.excluded"),
            tun["exclude_package"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals(true, tun["auto_redirect"]!!.jsonPrimitive.booleanOrNull)

        // Without auto_route, upstream OverrideOptions keeps auto_redirect false.
        val noAutoRouteCfg = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                { "type": "tun", "tag": "tun-in", "address": "172.19.0.1/30" }
              ]
            }
            """.trimIndent(),
        )
        val outNoRoute = RuntimeTunInjector.inject(
            noAutoRouteCfg,
            RuntimeTunParams(runMode = ServiceMode.VPN, autoRedirect = true),
        )
        assertEquals(
            false,
            outNoRoute["inbounds"]!!.jsonArray[0].jsonObject["auto_redirect"]!!.jsonPrimitive.booleanOrNull,
        )
    }

    @Test
    fun `VPN mode only injects TUN inbound when ensureTunInbound is requested`() {
        val nonTunCfg = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                { "type": "mixed", "tag": "mixed-in", "listen": "127.0.0.1", "listen_port": 7890 }
              ]
            }
            """.trimIndent(),
        )
        val defaultOut = RuntimeTunInjector.inject(nonTunCfg, RuntimeTunParams(runMode = ServiceMode.VPN))
        assertEquals(1, defaultOut["inbounds"]!!.jsonArray.size)
        assertEquals("mixed", defaultOut["inbounds"]!!.jsonArray[0].jsonObject["type"]!!.jsonPrimitive.content)

        val ensuredOut = RuntimeTunInjector.inject(
            nonTunCfg,
            RuntimeTunParams(runMode = ServiceMode.VPN, ensureTunInbound = true, autoRedirect = false),
        )
        assertEquals(2, ensuredOut["inbounds"]!!.jsonArray.size)
        val tun = ensuredOut["inbounds"]!!.jsonArray[0].jsonObject
        assertEquals("tun", tun["type"]!!.jsonPrimitive.content)
        assertEquals(true, tun["auto_route"]!!.jsonPrimitive.boolean)
        assertEquals(false, tun["auto_redirect"]!!.jsonPrimitive.booleanOrNull)
        assertNull(tun["include_package"])
        assertNull(tun["exclude_package"])
        assertEquals(
            listOf("172.19.0.1/30", "fdfe:dcba:9876::1/126"),
            tun["address"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals("mixed", ensuredOut["inbounds"]!!.jsonArray[1].jsonObject["type"]!!.jsonPrimitive.content)

        val ipv4OnlyOut = RuntimeTunInjector.inject(
            nonTunCfg,
            RuntimeTunParams(runMode = ServiceMode.VPN, ensureTunInbound = true, ipv6Enabled = false),
        )
        val tun4 = ipv4OnlyOut["inbounds"]!!.jsonArray[0].jsonObject
        assertEquals(listOf("172.19.0.1/30"), tun4["address"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    @Test
    fun `VPN mode ignores root-only parameters even when non-default values are passed`() {
        val out = RuntimeTunInjector.inject(
            baseConfig,
            RuntimeTunParams(
                runMode = ServiceMode.VPN,
                autoRedirect = false,
                rootBypassDirect = true,
                overrideAndroidVpn = true,
                sharedInterfaces = listOf("eth0"),
                bypassRuleSetTags = listOf("geoip-cn"),
                myUid = 10234,
            ),
        )
        val tun = out["inbounds"]!!.jsonArray[0].jsonObject
        val route = out["route"]!!.jsonObject
        assertNull(route["default_mark"])
        assertNull(route["override_android_vpn"])
        assertEquals(listOf("wlan0"), tun["include_interface"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertNull(tun["route_exclude_address_set"])
        assertNull(tun["exclude_uid"])
        assertEquals(listOf(1000), tun["include_uid"]!!.jsonArray.map { it.jsonPrimitive.int })
        // Must not add applyRootBypassDirect rules into profile route rules
        assertTrue(nonPort853Rules(route).isEmpty())
    }

    @Test
    fun `loopback and unspecified tun prefixes are stripped and address falls back`() {
        val cfg = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                {
                  "type": "tun",
                  "tag": "tun-in",
                  "address": ["127.0.0.1/30", "::1/128", "0.0.0.0/30"],
                  "dns_address": ["127.0.0.1", "8.8.8.8"],
                  "route_address": ["127.0.0.0/8", "10.0.0.0/8"],
                  "route_exclude_address": ["127.0.0.0/8", "192.168.0.0/16"],
                  "auto_route": true
                }
              ]
            }
            """.trimIndent(),
        )
        for (mode in listOf(ServiceMode.VPN, ServiceMode.ROOT_TUN)) {
            val out = RuntimeTunInjector.inject(cfg, RuntimeTunParams(runMode = mode))
            val tun = out["inbounds"]!!.jsonArray[0].jsonObject
            assertEquals(listOf("172.19.0.1/30"), tun["address"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertEquals(listOf("8.8.8.8"), tun["dns_address"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertEquals(listOf("10.0.0.0/8"), tun["route_address"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertEquals(
                listOf("192.168.0.0/16"),
                tun["route_exclude_address"]!!.jsonArray.map { it.jsonPrimitive.content },
            )
        }

        // A profile containing only loopback route entries must drop the key entirely.
        val onlyLoopbackRoutes = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                {
                  "type": "tun",
                  "tag": "tun-in",
                  "address": ["172.19.0.1/30"],
                  "route_address": ["127.0.0.0/8"],
                  "route_exclude_address": ["127.0.0.0/8"]
                }
              ]
            }
            """.trimIndent(),
        )
        val cleaned = RuntimeTunInjector.inject(onlyLoopbackRoutes, RuntimeTunParams(runMode = ServiceMode.VPN))
        val cleanedTun = cleaned["inbounds"]!!.jsonArray[0].jsonObject
        assertNull(cleanedTun["route_address"])
        assertNull(cleanedTun["route_exclude_address"])
        assertEquals(listOf("172.19.0.1/30"), cleanedTun["address"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    @Test
    fun `hasNonDefaultTuning ignores libbox native overrides and detects explicit tuning`() {
        assertTrue(!RuntimeTunParams().hasNonDefaultTuning())
        assertTrue(
            !RuntimeTunParams(autoRedirect = true, perAppEnabled = true, perAppPackages = setOf("com.example")).hasNonDefaultTuning(),
        )
        assertTrue(RuntimeTunParams(findProcess = "disabled").hasNonDefaultTuning())
        assertTrue(RuntimeTunParams(stack = "system").hasNonDefaultTuning())
        assertTrue(RuntimeTunParams(ipv6Enabled = false).hasNonDefaultTuning())
    }

    @Test
    fun `route_address keeps valid default and split prefixes while stripping loopback and host-unspecified`() {
        val cfg = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                {
                  "type": "tun",
                  "tag": "tun-in",
                  "address": ["172.19.0.1/30", "fdfe:dcba:9876::1/126"],
                  "route_address": ["0.0.0.0/0", "0.0.0.0/1", "128.0.0.0/1", "::/0", "::/1", "0.0.0.0/32", "::/128", "127.0.0.0/8"],
                  "route_exclude_address": ["0.0.0.0/8", "0.0.0.0/0", "::/0", "0.0.0.0/32", "127.0.0.0/8", "192.168.0.0/16"],
                  "auto_route": true
                }
              ]
            }
            """.trimIndent(),
        )
        for (mode in listOf(ServiceMode.VPN, ServiceMode.ROOT_TUN)) {
            val out = RuntimeTunInjector.inject(cfg, RuntimeTunParams(runMode = mode))
            val tun = out["inbounds"]!!.jsonArray[0].jsonObject
            assertEquals(
                listOf("0.0.0.0/0", "0.0.0.0/1", "128.0.0.0/1", "::/0", "::/1"),
                tun["route_address"]!!.jsonArray.map { it.jsonPrimitive.content },
            )
            assertEquals(
                listOf("0.0.0.0/8", "192.168.0.0/16"),
                tun["route_exclude_address"]!!.jsonArray.map { it.jsonPrimitive.content },
            )
        }
    }

    @Test
    fun `ROOT_TUN strips stale uid ranges on per-app and strips routing_mark across all dialer sections`() {
        val cfg = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                {
                  "type": "tun",
                  "tag": "tun-in",
                  "address": ["172.19.0.1/30"],
                  "include_uid_range": ["10000:19999"],
                  "exclude_uid_range": ["20000:29999"],
                  "include_android_user": [0, 10]
                }
              ],
              "endpoints": [
                { "type": "wireguard", "tag": "wg-ep", "routing_mark": 1234 }
              ],
              "outbounds": [
                { "type": "direct", "tag": "direct", "routing_mark": 5678 }
              ],
              "dns": {
                "servers": [
                  { "type": "udp", "tag": "remote", "server": "1.1.1.1", "routing_mark": 999 }
                ]
              },
              "http_clients": [
                { "tag": "hc", "routing_mark": 777 }
              ],
              "route": {
                "default_mark": 111
              }
            }
            """.trimIndent(),
        )
        val out = RuntimeTunInjector.inject(
            cfg,
            RuntimeTunParams(
                runMode = ServiceMode.ROOT_TUN,
                autoRedirect = true,
                perAppEnabled = true,
                perAppMode = RuntimeTunParams.PER_APP_EXCLUDE,
                resolvedUids = listOf(10200),
                myUid = 10100,
            ),
        )
        val tun = out["inbounds"]!!.jsonArray[0].jsonObject
        assertNull(tun["include_uid_range"])
        assertNull(tun["exclude_uid_range"])
        assertNull(tun["include_android_user"])
        assertNull(out["route"]!!.jsonObject["default_mark"])
        assertNull(out["outbounds"]!!.jsonArray[0].jsonObject["routing_mark"])
        assertNull(out["endpoints"]!!.jsonArray[0].jsonObject["routing_mark"])
        assertNull(out["dns"]!!.jsonObject["servers"]!!.jsonArray[0].jsonObject["routing_mark"])
        assertNull(out["http_clients"]!!.jsonArray[0].jsonObject["routing_mark"])
    }

    @Test
    fun `applyDialerOptions skips parameterized object detour and applyRootBypassDirect handles object outbound`() {
        val cfg = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                { "type": "tun", "tag": "tun-in", "address": ["172.19.0.1/30"], "auto_route": true }
              ],
              "outbounds": [
                { "type": "direct", "tag": "direct" },
                { "type": "socks", "tag": "hop-obj", "server": "1.1.1.1", "server_port": 1080, "detour": { "tag": "wg-ep", "peer": "p1" } },
                { "type": "socks", "tag": "plain", "server": "2.2.2.2", "server_port": 1080 }
              ],
              "route": {
                "rules": [
                  { "domain": ["direct.example"], "outbound": { "tag": "direct" } }
                ]
              }
            }
            """.trimIndent(),
        )
        val out = RuntimeTunInjector.inject(
            cfg,
            RuntimeTunParams(
                runMode = ServiceMode.ROOT_TUN,
                autoRedirect = true,
                rootBypassDirect = true,
                tcpFastOpen = true,
                connectTimeout = "5s",
            ),
        )
        val outbounds = out["outbounds"]!!.jsonArray
        val hopObj = outbounds.first { it.jsonObject["tag"]!!.jsonPrimitive.content == "hop-obj" }.jsonObject
        val plain = outbounds.first { it.jsonObject["tag"]!!.jsonPrimitive.content == "plain" }.jsonObject
        assertNull("must not inject dialer options onto outbound with object detour", hopObj["tcp_fast_open"])
        assertNull(hopObj["connect_timeout"])
        assertEquals("true", plain["tcp_fast_open"]!!.jsonPrimitive.content)
        assertEquals("5s", plain["connect_timeout"]!!.jsonPrimitive.content)

        val rule = nonPort853Rules(out["route"]!!.jsonObject)[0]
        assertEquals("bypass", rule["action"]!!.jsonPrimitive.content)
    }

    @Test
    fun `ROOT_TUN auto_redirect strips nested routing_mark in ntp, services, endpoints dialers, and acme`() {
        val cfg = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                {
                  "type": "tun",
                  "tag": "tun-in",
                  "address": ["172.19.0.1/30"],
                  "tls": { "acme": { "routing_mark": 10 } }
                }
              ],
              "endpoints": [
                {
                  "type": "tailscale",
                  "tag": "ts",
                  "routing_mark": 11,
                  "derp_dialer": { "routing_mark": 12 },
                  "wireguard_dialer": { "routing_mark": 13 }
                }
              ],
              "services": [
                {
                  "type": "cloudflared",
                  "tag": "cf",
                  "routing_mark": 14,
                  "control_dialer": { "routing_mark": 15 },
                  "tunnel_dialer": { "routing_mark": 16 }
                }
              ],
              "ntp": { "enabled": true, "server": "time.apple.com", "routing_mark": 17 }
            }
            """.trimIndent(),
        )
        val out = RuntimeTunInjector.inject(
            cfg,
            RuntimeTunParams(runMode = ServiceMode.ROOT_TUN, autoRedirect = true),
        )
        assertNull(out["inbounds"]!!.jsonArray[0].jsonObject["tls"]!!.jsonObject["acme"]!!.jsonObject["routing_mark"])
        val ep = out["endpoints"]!!.jsonArray[0].jsonObject
        assertNull(ep["routing_mark"])
        assertNull(ep["derp_dialer"]!!.jsonObject["routing_mark"])
        assertNull(ep["wireguard_dialer"]!!.jsonObject["routing_mark"])
        val svc = out["services"]!!.jsonArray[0].jsonObject
        assertNull(svc["routing_mark"])
        assertNull(svc["control_dialer"]!!.jsonObject["routing_mark"])
        assertNull(svc["tunnel_dialer"]!!.jsonObject["routing_mark"])
        assertNull(out["ntp"]!!.jsonObject["routing_mark"])
    }

    @Test
    fun `injectVpnHttpProxy trims and unbrackets IPv6 listen address`() {
        val cfg = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                { "type": "tun", "tag": "tun-in", "address": ["172.19.0.1/30"], "auto_route": true },
                { "type": "mixed", "tag": "mixed-in", "listen": " [::1] ", "listen_port": 7890 }
              ]
            }
            """.trimIndent(),
        )
        val out = RuntimeTunInjector.inject(
            cfg,
            RuntimeTunParams(runMode = ServiceMode.VPN, appendHttpProxy = true),
        )
        val httpProxy = out["inbounds"]!!.jsonArray[0].jsonObject["platform"]!!.jsonObject["http_proxy"]!!.jsonObject
        assertEquals("::1", httpProxy["server"]!!.jsonPrimitive.content)
        assertEquals("7890", httpProxy["server_port"]!!.jsonPrimitive.content)
    }

    @Test
    fun `legacy gvisor and mixed stacks migrate to native go stack and multiQueue applies only on ROOT_TUN go stack`() {
        val cfg = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                { "type": "tun", "tag": "tun-in", "address": ["172.19.0.1/30"], "stack": "gvisor", "auto_route": true }
              ]
            }
            """.trimIndent(),
        )
        // Legacy gvisor/mixed saved in params or profile must be stripped so build without with_gvisor starts cleanly.
        for (legacyStack in listOf("", "gvisor", "mixed")) {
            val out = RuntimeTunInjector.inject(
                cfg,
                RuntimeTunParams(runMode = ServiceMode.ROOT_TUN, stack = legacyStack, multiQueue = true),
            )
            val tun = out["inbounds"]!!.jsonArray[0].jsonObject
            assertNull("legacy stack $legacyStack must be omitted for native Go stack", tun["stack"])
            assertEquals("true", tun["multi_queue"]!!.jsonPrimitive.content)
        }

        // System stack must not keep multi_queue (upstream rejects multi_queue with non-Go stack).
        val sysOut = RuntimeTunInjector.inject(
            cfg,
            RuntimeTunParams(runMode = ServiceMode.ROOT_TUN, stack = "system", multiQueue = true),
        )
        val sysTun = sysOut["inbounds"]!!.jsonArray[0].jsonObject
        assertEquals("system", sysTun["stack"]!!.jsonPrimitive.content)
        assertNull(sysTun["multi_queue"])

        // VPN mode must never inject multi_queue (Linux native TUN only).
        val vpnOut = RuntimeTunInjector.inject(
            cfg,
            RuntimeTunParams(runMode = ServiceMode.VPN, stack = "go", multiQueue = true),
        )
        assertNull(vpnOut["inbounds"]!!.jsonArray[0].jsonObject["multi_queue"])
    }

    @Test
    fun `legacy inet4 and inet6 TUN fields are normalized, blank sharedInterfaces ignored, and single-object users skipped`() {
        val legacyCfg = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                {
                  "type": "tun",
                  "tag": "tun-in",
                  "inet4_address": "172.19.0.1/30",
                  "inet6_address": "fdfe:dcba:9876::1/126",
                  "inet6_route_address": "::/0",
                  "auto_route": true
                },
                {
                  "type": "mixed",
                  "tag": "auth-mixed",
                  "listen": "127.0.0.1",
                  "listen_port": 7890,
                  "users": { "username": "u", "password": "p" }
                }
              ]
            }
            """.trimIndent(),
        )
        val rootOut = RuntimeTunInjector.inject(
            legacyCfg,
            RuntimeTunParams(
                runMode = ServiceMode.ROOT_TUN,
                ipv6Enabled = false,
                sharedInterfaces = listOf("", "   "),
            ),
        )
        val rootTun = rootOut["inbounds"]!!.jsonArray[0].jsonObject
        assertNull(rootTun["inet4_address"])
        assertNull(rootTun["inet6_address"])
        assertNull(rootTun["inet6_route_address"])
        assertNull(rootTun["route_address"])
        assertNull(rootTun["include_interface"])
        assertEquals(
            listOf("172.19.0.1/30"),
            rootTun["address"]!!.jsonArray.map { it.jsonPrimitive.content },
        )

        val vpnOut = RuntimeTunInjector.inject(
            legacyCfg,
            RuntimeTunParams(runMode = ServiceMode.VPN, appendHttpProxy = true),
        )
        val httpProxy = vpnOut["inbounds"]!!.jsonArray[0].jsonObject["platform"]!!.jsonObject["http_proxy"]!!.jsonObject
        // Single-object authenticated mixed inbound (port 7890) must not be reused; inject dedicated local mixed.
        assertEquals("2080", httpProxy["server_port"]!!.jsonPrimitive.content)
    }

    @Test
    fun `NORMAL mode applies non-TUN tuning without injecting TUN and VPN http proxy deduplicates tag`() {
        val normalCfg = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "dns": { "servers": [{ "tag": "local", "type": "local" }] },
              "outbounds": [{ "type": "direct", "tag": "direct" }],
              "route": { "rules": [] }
            }
            """.trimIndent(),
        )
        val normalOut = RuntimeTunInjector.inject(
            normalCfg,
            RuntimeTunParams(
                runMode = ServiceMode.NORMAL,
                dnsOptimisticEnabled = true,
                dnsStrategy = "prefer_ipv4",
                cacheStoreDns = true,
                tcpFastOpen = true,
                sniffMode = "enabled",
            ),
        )
        assertNull(normalOut["inbounds"])
        assertEquals("prefer_ipv4", normalOut["dns"]!!.jsonObject["strategy"]!!.jsonPrimitive.content)
        assertEquals("true", normalOut["dns"]!!.jsonObject["optimistic"]!!.jsonPrimitive.content)
        assertEquals(
            "true",
            normalOut["experimental"]!!.jsonObject["cache_file"]!!.jsonObject["store_dns"]!!.jsonPrimitive.content,
        )
        assertEquals("true", normalOut["outbounds"]!!.jsonArray[0].jsonObject["tcp_fast_open"]!!.jsonPrimitive.content)
        assertEquals(
            "sniff",
            normalOut["route"]!!.jsonObject["rules"]!!.jsonArray[0].jsonObject["action"]!!.jsonPrimitive.content,
        )

        val dupTagCfg = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                { "type": "tun", "tag": "tun-in", "address": ["172.19.0.1/30"], "auto_route": true },
                { "type": "socks", "tag": "narabox-mixed-in", "listen": "127.0.0.1", "listen_port": 2080 }
              ]
            }
            """.trimIndent(),
        )
        val vpnOut = RuntimeTunInjector.inject(
            dupTagCfg,
            RuntimeTunParams(runMode = ServiceMode.VPN, appendHttpProxy = true),
        )
        val inboundTags = vpnOut["inbounds"]!!.jsonArray.map { it.jsonObject["tag"]!!.jsonPrimitive.content }
        assertEquals(inboundTags.size, inboundTags.distinct().size)
        assertEquals("narabox-mixed-in-2", inboundTags.last())
    }

    @Test
    fun `auto_redirect strips routing_mark from reality and shadowtls inbound handshakes`() {
        val cfg = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                {
                  "type": "vless",
                  "tag": "vless-in",
                  "tls": {
                    "enabled": true,
                    "reality": {
                      "enabled": true,
                      "handshake": { "server": "example.com", "server_port": 443, "routing_mark": 256 }
                    }
                  }
                },
                {
                  "type": "shadowtls",
                  "tag": "stls-in",
                  "handshake": { "server": "example.com", "server_port": 443, "routing_mark": 512 },
                  "handshake_for_server_name": {
                    "a.example.com": { "server": "a.example.com", "server_port": 443, "routing_mark": 768 }
                  }
                }
              ],
              "outbounds": [{ "type": "direct", "tag": "direct" }]
            }
            """.trimIndent(),
        )
        val out = RuntimeTunInjector.inject(
            cfg,
            RuntimeTunParams(
                runMode = ServiceMode.ROOT_TUN,
                autoRedirect = true,
                myUid = 10100,
            ),
        )
        val inbounds = out["inbounds"]!!.jsonArray
        val vless = inbounds.first { it.jsonObject["tag"]?.jsonPrimitive?.content == "vless-in" }.jsonObject
        val realityHs = vless["tls"]!!.jsonObject["reality"]!!.jsonObject["handshake"]!!.jsonObject
        assertNull(realityHs["routing_mark"])

        val stls = inbounds.first { it.jsonObject["tag"]?.jsonPrimitive?.content == "stls-in" }.jsonObject
        assertNull(stls["handshake"]!!.jsonObject["routing_mark"])
        assertNull(stls["handshake_for_server_name"]!!.jsonObject["a.example.com"]!!.jsonObject["routing_mark"])
    }

    @Test
    fun `vpn appendHttpProxy does not inject mixed inbound when no tun exists and ensureTunInbound is false`() {
        val cfg = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [{ "type": "socks", "tag": "socks-in", "listen": "127.0.0.1", "listen_port": 1080 }],
              "outbounds": [{ "type": "direct", "tag": "direct" }]
            }
            """.trimIndent(),
        )
        val out = RuntimeTunInjector.inject(
            cfg,
            RuntimeTunParams(
                runMode = ServiceMode.VPN,
                ensureTunInbound = false,
                appendHttpProxy = true,
            ),
        )
        val inbounds = out["inbounds"]!!.jsonArray
        assertEquals(1, inbounds.size)
        assertEquals("socks-in", inbounds[0].jsonObject["tag"]!!.jsonPrimitive.content)
    }

    @Test
    fun `applyDialerOptions skips tcp_fast_open for anytls and network_strategy outbounds`() {
        val cfg = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "outbounds": [
                { "type": "anytls", "tag": "anytls-out", "server": "1.1.1.1", "server_port": 443 },
                { "type": "vless", "tag": "vless-ns", "server": "2.2.2.2", "server_port": 443, "network_strategy": "hybrid" },
                { "type": "vless", "tag": "vless-nt", "server": "3.3.3.3", "server_port": 443, "network_type": ["wifi"] },
                { "type": "vless", "tag": "vless-plain", "server": "4.4.4.4", "server_port": 443 }
              ]
            }
            """.trimIndent(),
        )
        val out = RuntimeTunInjector.inject(
            cfg,
            RuntimeTunParams(
                runMode = ServiceMode.NORMAL,
                tcpFastOpen = true,
                connectTimeout = "5s",
            ),
        )
        val byTag = out["outbounds"]!!.jsonArray.associateBy { it.jsonObject["tag"]!!.jsonPrimitive.content }
        assertNull(byTag["anytls-out"]!!.jsonObject["tcp_fast_open"])
        assertEquals("5s", byTag["anytls-out"]!!.jsonObject["connect_timeout"]!!.jsonPrimitive.content)
        assertNull(byTag["vless-ns"]!!.jsonObject["tcp_fast_open"])
        assertNull(byTag["vless-nt"]!!.jsonObject["tcp_fast_open"])
        assertEquals("true", byTag["vless-plain"]!!.jsonObject["tcp_fast_open"]!!.jsonPrimitive.content)
    }

    @Test
    fun `NORMAL mode applies networkStrategy, ignores TUN-only hasNonDefaultTuning, and ROOT_TUN handles null default_mark`() {
        assertTrue(!RuntimeTunParams(runMode = ServiceMode.NORMAL, mtu = 1400, ipv6Enabled = false, stack = "system").hasNonDefaultTuning())
        assertTrue(RuntimeTunParams(runMode = ServiceMode.NORMAL, networkStrategy = "fallback").hasNonDefaultTuning())

        val normalCfg = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "outbounds": [{ "type": "direct", "tag": "direct" }],
              "route": { "default_interface": "wlan0" }
            }
            """.trimIndent(),
        )
        val normalOut = RuntimeTunInjector.inject(
            normalCfg,
            RuntimeTunParams(
                runMode = ServiceMode.NORMAL,
                networkStrategy = "fallback",
                fallbackDelay = "300ms",
            ),
        )
        val route = normalOut["route"]!!.jsonObject
        assertEquals("fallback", route["default_network_strategy"]!!.jsonPrimitive.content)
        assertEquals("300ms", route["default_fallback_delay"]!!.jsonPrimitive.content)
        assertEquals("true", route["auto_detect_interface"]!!.jsonPrimitive.content)
        assertNull(route["default_interface"])

        val nullMarkCfg = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "outbounds": [{ "type": "direct", "tag": "direct" }],
              "route": { "default_mark": null }
            }
            """.trimIndent(),
        )
        val rootOut = RuntimeTunInjector.inject(
            nullMarkCfg,
            RuntimeTunParams(
                runMode = ServiceMode.ROOT_TUN,
                autoRedirect = false,
                myUid = 10100,
            ),
        )
        assertEquals(
            RuntimeTunInjector.DEFAULT_ROOT_TUN_MARK.toString(),
            rootOut["route"]!!.jsonObject["default_mark"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun `auto_redirect strips routing_mark from derp mesh_with and tailcat inbound`() {
        val cfg = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                { "type": "tailcat", "tag": "tc-in", "private_key": "k", "routing_mark": 256 }
              ],
              "services": [
                {
                  "type": "derp",
                  "tag": "derp-svc",
                  "mesh_with": [
                    { "server": "mesh.example.com", "server_port": 443, "routing_mark": 512 }
                  ]
                }
              ],
              "outbounds": [{ "type": "direct", "tag": "direct" }]
            }
            """.trimIndent(),
        )
        val out = RuntimeTunInjector.inject(
            cfg,
            RuntimeTunParams(runMode = ServiceMode.ROOT_TUN, autoRedirect = true, myUid = 10100),
        )
        val tailcatIn = out["inbounds"]!!.jsonArray.first { it.jsonObject["tag"]?.jsonPrimitive?.content == "tc-in" }.jsonObject
        assertNull(tailcatIn["routing_mark"])
        val meshEntry = out["services"]!!.jsonArray[0].jsonObject["mesh_with"]!!.jsonArray[0].jsonObject
        assertNull(meshEntry["routing_mark"])
    }

    @Test
    fun `auto_redirect strips routing_mark from cloudflared dialers and inline http_client options`() {
        val cfg = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                {
                  "type": "cloudflared",
                  "tag": "cf-in",
                  "control_dialer": { "routing_mark": 100 },
                  "tunnel_dialer": { "routing_mark": 101 }
                },
                {
                  "type": "hysteria2",
                  "tag": "hy2-in",
                  "realm": { "http_client": { "routing_mark": 102 } },
                  "tls": { "acme": { "http_client": { "routing_mark": 103 } } }
                },
                {
                  "type": "tailcat",
                  "tag": "tc-in",
                  "http_client": { "routing_mark": 104 }
                }
              ],
              "outbounds": [
                { "type": "tailcat", "tag": "tc-out", "http_client": { "routing_mark": 105 } },
                { "type": "direct", "tag": "direct" }
              ],
              "services": [
                {
                  "type": "derp",
                  "tag": "derp-svc",
                  "verify_client_url": [
                    "https://plain.example.com",
                    { "url": "https://verify.example.com", "routing_mark": 106 }
                  ]
                }
              ],
              "route": {
                "rule_set": [
                  { "tag": "rs-remote", "type": "remote", "url": "https://example.com/rs.srs", "http_client": { "routing_mark": 107 } }
                ]
              }
            }
            """.trimIndent(),
        )
        val out = RuntimeTunInjector.inject(
            cfg,
            RuntimeTunParams(runMode = ServiceMode.ROOT_TUN, autoRedirect = true, myUid = 10100),
        )
        val inboundsByTag = out["inbounds"]!!.jsonArray.associateBy { it.jsonObject["tag"]?.jsonPrimitive?.content }
        assertNull(inboundsByTag["cf-in"]!!.jsonObject["control_dialer"]!!.jsonObject["routing_mark"])
        assertNull(inboundsByTag["cf-in"]!!.jsonObject["tunnel_dialer"]!!.jsonObject["routing_mark"])
        assertNull(inboundsByTag["hy2-in"]!!.jsonObject["realm"]!!.jsonObject["http_client"]!!.jsonObject["routing_mark"])
        assertNull(
            inboundsByTag["hy2-in"]!!.jsonObject["tls"]!!.jsonObject["acme"]!!.jsonObject["http_client"]!!.jsonObject["routing_mark"],
        )
        assertNull(inboundsByTag["tc-in"]!!.jsonObject["http_client"]!!.jsonObject["routing_mark"])
        val tcOut = out["outbounds"]!!.jsonArray.first { it.jsonObject["tag"]?.jsonPrimitive?.content == "tc-out" }.jsonObject
        assertNull(tcOut["http_client"]!!.jsonObject["routing_mark"])
        val verifyObj = out["services"]!!.jsonArray[0].jsonObject["verify_client_url"]!!.jsonArray[1].jsonObject
        assertNull(verifyObj["routing_mark"])
        val rsHttpClient = out["route"]!!.jsonObject["rule_set"]!!.jsonArray[0].jsonObject["http_client"]!!.jsonObject
        assertNull(rsHttpClient["routing_mark"])
    }

    @Test
    fun `bypassRuleSetTags matches sing-box 1_15 multi-tag rule_set array entries`() {
        val cfg = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "route": {
                "rule_set": [
                  { "tag": ["geoip-cn", "geoip-private"], "type": "remote", "url": "https://example.com/{tag}.srs" },
                  { "tag": "geosite-cn", "type": "remote", "url": "https://example.com/geosite-cn.srs" }
                ]
              },
              "outbounds": [{ "type": "direct", "tag": "direct" }]
            }
            """.trimIndent(),
        )
        val out = RuntimeTunInjector.inject(
            cfg,
            RuntimeTunParams(
                runMode = ServiceMode.ROOT_TUN,
                myUid = 10100,
                bypassRuleSetTags = listOf("geoip-cn", "geosite-cn", "nonexistent"),
            ),
        )
        val tun = out["inbounds"]!!.jsonArray.first { it.jsonObject["type"]?.jsonPrimitive?.content == "tun" }.jsonObject
        val excludeSets = tun["route_exclude_address_set"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("geoip-cn", "geosite-cn"), excludeSets)
    }

    @Test
    fun `auto_redirect strips routing_mark from certificate_providers and api or derp service nested http_client and acme`() {
        val cfg = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "certificate_providers": [
                {
                  "type": "acme",
                  "tag": "acme-provider",
                  "http_client": { "routing_mark": 201 }
                },
                {
                  "type": "cloudflare_origin_ca",
                  "tag": "cf-ca",
                  "http_client": { "routing_mark": 202 }
                }
              ],
              "services": [
                {
                  "type": "api",
                  "tag": "api-svc",
                  "dashboard": { "enabled": true, "http_client": { "routing_mark": 203 } },
                  "tls": { "acme": { "routing_mark": 204, "http_client": { "routing_mark": 205 } } }
                }
              ],
              "outbounds": [{ "type": "direct", "tag": "direct" }]
            }
            """.trimIndent(),
        )
        val out = RuntimeTunInjector.inject(
            cfg,
            RuntimeTunParams(runMode = ServiceMode.ROOT_TUN, autoRedirect = true, myUid = 10100),
        )
        val providers = out["certificate_providers"]!!.jsonArray
        assertNull(providers[0].jsonObject["http_client"]!!.jsonObject["routing_mark"])
        assertNull(providers[1].jsonObject["http_client"]!!.jsonObject["routing_mark"])
        val apiSvc = out["services"]!!.jsonArray[0].jsonObject
        assertNull(apiSvc["dashboard"]!!.jsonObject["http_client"]!!.jsonObject["routing_mark"])
        assertNull(apiSvc["tls"]!!.jsonObject["acme"]!!.jsonObject["routing_mark"])
        assertNull(apiSvc["tls"]!!.jsonObject["acme"]!!.jsonObject["http_client"]!!.jsonObject["routing_mark"])
    }

    @Test
    fun `auto_redirect strips routing_mark from inline tls certificate_provider and service reality handshake`() {
        val cfg = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                {
                  "type": "vless",
                  "tag": "vless-in",
                  "tls": {
                    "enabled": true,
                    "certificate_provider": {
                      "type": "acme",
                      "http_client": { "routing_mark": 301 }
                    }
                  }
                }
              ],
              "services": [
                {
                  "type": "derp",
                  "tag": "derp-svc",
                  "tls": {
                    "enabled": true,
                    "certificate_provider": {
                      "type": "cloudflare_origin_ca",
                      "http_client": { "routing_mark": 302 }
                    },
                    "reality": {
                      "enabled": true,
                      "handshake": { "server": "example.com", "server_port": 443, "routing_mark": 303 }
                    }
                  }
                }
              ],
              "outbounds": [{ "type": "direct", "tag": "direct" }]
            }
            """.trimIndent(),
        )
        val out = RuntimeTunInjector.inject(
            cfg,
            RuntimeTunParams(runMode = ServiceMode.ROOT_TUN, autoRedirect = true, myUid = 10100),
        )
        val vlessIn = out["inbounds"]!!.jsonArray.first { it.jsonObject["tag"]?.jsonPrimitive?.content == "vless-in" }.jsonObject
        assertNull(
            vlessIn["tls"]!!.jsonObject["certificate_provider"]!!.jsonObject["http_client"]!!.jsonObject["routing_mark"],
        )
        val derpSvc = out["services"]!!.jsonArray[0].jsonObject
        assertNull(
            derpSvc["tls"]!!.jsonObject["certificate_provider"]!!.jsonObject["http_client"]!!.jsonObject["routing_mark"],
        )
        assertNull(
            derpSvc["tls"]!!.jsonObject["reality"]!!.jsonObject["handshake"]!!.jsonObject["routing_mark"],
        )
    }

    @Test
    fun `rootBypassDirect skips custom direct outbounds with detour, bind_interface, or fragment`() {
        val cfg = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "outbounds": [
                { "type": "direct", "tag": "direct" },
                { "type": "direct", "tag": "direct-frag", "tls_fragment": true },
                { "type": "direct", "tag": "direct-bind", "bind_interface": "eth0" },
                { "type": "direct", "tag": "direct-detour", "detour": "relay" },
                { "type": "socks", "tag": "relay", "server": "1.2.3.4", "server_port": 1080 }
              ],
              "route": {
                "rules": [
                  { "domain_suffix": "plain.test", "outbound": "direct" },
                  { "domain_suffix": "frag.test", "outbound": "direct-frag" },
                  { "domain_suffix": "bind.test", "outbound": "direct-bind" },
                  { "domain_suffix": "detour.test", "outbound": "direct-detour" }
                ]
              }
            }
            """.trimIndent(),
        )
        val out = RuntimeTunInjector.inject(
            cfg,
            RuntimeTunParams(
                runMode = ServiceMode.ROOT_TUN,
                autoRedirect = true,
                rootBypassDirect = true,
                myUid = 10100,
            ),
        )
        val rules = nonPort853Rules(out["route"]!!.jsonObject)
        assertEquals("bypass", rules[0]["action"]?.jsonPrimitive?.content)
        assertNull(rules[1]["action"])
        assertNull(rules[2]["action"])
        assertNull(rules[3]["action"])
    }

    @Test
    fun `sharedInterfaces and bypassRuleSetTags merge with existing fields and ipv6 disabled filters loopback_address`() {
        val cfg = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                {
                  "type": "tun",
                  "tag": "tun-in",
                  "address": ["172.19.0.1/30", "fdfe:dcba:9876::1/126"],
                  "loopback_address": ["10.7.0.2", "fd00::2"],
                  "include_interface": ["wlan0"],
                  "route_exclude_address_set": ["existing-set"]
                }
              ],
              "route": {
                "rule_set": [
                  { "tag": "existing-set", "type": "remote", "url": "https://example.com/a.srs" },
                  { "tag": "geoip-cn", "type": "remote", "url": "https://example.com/b.srs" }
                ]
              },
              "outbounds": [{ "type": "direct", "tag": "direct" }]
            }
            """.trimIndent(),
        )
        val out = RuntimeTunInjector.inject(
            cfg,
            RuntimeTunParams(
                runMode = ServiceMode.ROOT_TUN,
                ipv6Enabled = false,
                myUid = 10100,
                sharedInterfaces = listOf("ap0"),
                bypassRuleSetTags = listOf("geoip-cn"),
            ),
        )
        val tun = out["inbounds"]!!.jsonArray[0].jsonObject
        assertEquals(listOf("10.7.0.2"), tun["loopback_address"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(listOf("lo", "wlan0", "ap0"), tun["include_interface"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(
            listOf("existing-set", "geoip-cn"),
            tun["route_exclude_address_set"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
    }

    @Test
    fun `disabled tcpKeepAlive strips openconnect tcp_keep_alive_enabled and autoRedirect strips outbound realm routing_mark`() {
        val cfg = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "outbounds": [
                {
                  "type": "openconnect",
                  "tag": "oc",
                  "server": "oc.example.com",
                  "server_port": 443,
                  "tcp_keep_alive_enabled": true,
                  "tcp_keep_alive": "5m"
                },
                {
                  "type": "hysteria2",
                  "tag": "hy2",
                  "server": "hy2.example.com",
                  "server_port": 443,
                  "realm": {
                    "server_url": "https://realm.example.com",
                    "realm_id": "r1",
                    "http_client": { "routing_mark": 1234 }
                  }
                },
                { "type": "direct", "tag": "direct" }
              ],
              "route": {
                "rules": [
                  { "domain_suffix": "plain.test", "outbound": "direct" },
                  { "domain_suffix": "override.test", "outbound": "direct", "override_address": "1.1.1.1" },
                  { "domain_suffix": "frag.test", "outbound": "direct", "tls_fragment": true },
                  { "domain_suffix": "spoof.test", "outbound": "direct", "tls_spoof": "sni" }
                ]
              }
            }
            """.trimIndent(),
        )
        val out = RuntimeTunInjector.inject(
            cfg,
            RuntimeTunParams(
                runMode = ServiceMode.ROOT_TUN,
                autoRedirect = true,
                rootBypassDirect = true,
                tcpKeepAliveMode = "disabled",
                myUid = 10100,
            ),
        )
        val outbounds = out["outbounds"]!!.jsonArray
        val oc = outbounds[0].jsonObject
        assertEquals("true", oc["disable_tcp_keep_alive"]!!.jsonPrimitive.content)
        assertNull(oc["tcp_keep_alive_enabled"])
        assertNull(oc["tcp_keep_alive"])

        val hy2 = outbounds[1].jsonObject
        assertNull(hy2["realm"]!!.jsonObject["http_client"]!!.jsonObject["routing_mark"])

        val rules = nonPort853Rules(out["route"]!!.jsonObject)
        assertEquals("bypass", rules[0]["action"]?.jsonPrimitive?.content)
        assertNull(rules[1]["action"])
        assertNull(rules[2]["action"])
        assertNull(rules[3]["action"])
    }

    @Test
    fun `NORMAL mode strips tun inbound and injects local mixed inbound only when needed`() {
        val tunOnly = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                { "type": "tun", "tag": "tun-in", "address": ["172.19.0.1/30"] }
              ]
            }
            """.trimIndent(),
        )
        val out = RuntimeTunInjector.inject(tunOnly, RuntimeTunParams(runMode = ServiceMode.NORMAL))
        val inbounds = out["inbounds"]!!.jsonArray
        assertEquals(1, inbounds.size)
        val mixed = inbounds[0].jsonObject
        assertEquals("mixed", mixed["type"]!!.jsonPrimitive.content)
        assertEquals("127.0.0.1", mixed["listen"]!!.jsonPrimitive.content)
        assertEquals(2080, mixed["listen_port"]!!.jsonPrimitive.int)

        val withExistingProxy = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                { "type": "tun", "tag": "tun-in", "address": ["172.19.0.1/30"] },
                { "type": "socks", "tag": "socks-in", "listen": "127.0.0.1", "listen_port": 1080 }
              ]
            }
            """.trimIndent(),
        )
        val outExisting = RuntimeTunInjector.inject(withExistingProxy, RuntimeTunParams(runMode = ServiceMode.NORMAL))
        val keptInbounds = outExisting["inbounds"]!!.jsonArray
        assertEquals(1, keptInbounds.size)
        assertEquals("socks", keptInbounds[0].jsonObject["type"]!!.jsonPrimitive.content)
        assertTrue(RuntimeConfigHelper.hasLocalProxyInbound("""{"inbounds":[{"type":"socks","listen_port":1080}]}"""))
        assertFalse(RuntimeConfigHelper.hasLocalProxyInbound("""{"inbounds":[{"type":"tun","tag":"tun-in"}]}"""))
    }

    @Test
    fun `TUN dns_mode, custom dns_address, and custom route CIDRs are injected and filtered for IPv6`() {
        val params = RuntimeTunParams(
            runMode = ServiceMode.VPN,
            ipv6Enabled = false,
            dnsMode = "hijack",
            dnsAddresses = listOf("1.1.1.1", "2606:4700:4700::1111", "127.0.0.1", "not-an-ip"),
            routeAddresses = listOf("0.0.0.0/0", "2000::/3", "bad-cidr"),
            routeExcludeAddresses = listOf("100.64.0.0/10", "fd00::/8", "127.0.0.0/8"),
        )
        assertTrue(params.hasNonDefaultTuning())
        val out = RuntimeTunInjector.inject(baseConfig, params)
        val tun = out["inbounds"]!!.jsonArray[0].jsonObject
        assertEquals("hijack", tun["dns_mode"]!!.jsonPrimitive.content)
        assertEquals(listOf("1.1.1.1"), tun["dns_address"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(listOf("0.0.0.0/0"), tun["route_address"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(listOf("100.64.0.0/10"), tun["route_exclude_address"]!!.jsonArray.map { it.jsonPrimitive.content })

        assertTrue(RuntimeTunInjector.isValidIpAddress("1.1.1.1"))
        assertTrue(RuntimeTunInjector.isValidIpAddress("2606:4700:4700::1111"))
        assertFalse(RuntimeTunInjector.isValidIpAddress("1.1.1.1/32"))
        assertFalse(RuntimeTunInjector.isValidIpAddress("example.com"))
        assertTrue(RuntimeTunInjector.isValidCidr("100.64.0.0/10"))
        assertTrue(RuntimeTunInjector.isValidCidr("fd00::/8"))
        assertFalse(RuntimeTunInjector.isValidCidr("100.64.0.0/33"))
        assertFalse(RuntimeTunInjector.isValidCidr("100.64.0.1"))
    }

    @Test
    fun `ROOT_TUN rootProcessPolicy handles default, exclude, and empty whitelist safeguard`() {
        // Empty whitelist with default policy must exclude all UIDs instead of proxying everything.
        val emptyWhitelist = RuntimeTunInjector.inject(
            baseConfig,
            RuntimeTunParams(
                runMode = ServiceMode.ROOT_TUN,
                perAppEnabled = true,
                perAppMode = RuntimeTunParams.PER_APP_INCLUDE,
                resolvedUids = emptyList(),
                rootProcessPolicy = RuntimeTunParams.ROOT_POLICY_DEFAULT,
                myUid = 10999,
            ),
        )
        val tunEmpty = emptyWhitelist["inbounds"]!!.jsonArray[0].jsonObject
        assertNull(tunEmpty["include_uid"])
        assertEquals(
            listOf(RuntimeTunParams.ALL_UID_EXCLUDE_RANGE),
            tunEmpty["exclude_uid_range"]!!.jsonArray.map { it.jsonPrimitive.content },
        )

        // Exclude root policy in blacklist mode adds UID 0 to exclude_uid.
        val excludeRootBlacklist = RuntimeTunInjector.inject(
            baseConfig,
            RuntimeTunParams(
                runMode = ServiceMode.ROOT_TUN,
                perAppEnabled = true,
                perAppMode = RuntimeTunParams.PER_APP_EXCLUDE,
                resolvedUids = listOf(10200),
                rootProcessPolicy = RuntimeTunParams.ROOT_POLICY_EXCLUDE,
                myUid = 10999,
            ),
        )
        val tunExcludeBl = excludeRootBlacklist["inbounds"]!!.jsonArray[0].jsonObject
        assertEquals(listOf(0, 10200, 10999), tunExcludeBl["exclude_uid"]!!.jsonArray.map { it.jsonPrimitive.int })

        // Exclude root policy in whitelist mode keeps selected apps and excludes UID 0 + myUid.
        val excludeRootWhitelist = RuntimeTunInjector.inject(
            baseConfig,
            RuntimeTunParams(
                runMode = ServiceMode.ROOT_TUN,
                perAppEnabled = true,
                perAppMode = RuntimeTunParams.PER_APP_INCLUDE,
                resolvedUids = listOf(0, 10200),
                rootProcessPolicy = RuntimeTunParams.ROOT_POLICY_EXCLUDE,
                myUid = 10999,
            ),
        )
        val tunExcludeWl = excludeRootWhitelist["inbounds"]!!.jsonArray[0].jsonObject
        assertEquals(listOf(10200), tunExcludeWl["include_uid"]!!.jsonArray.map { it.jsonPrimitive.int })
        assertEquals(listOf(0, 10999), tunExcludeWl["exclude_uid"]!!.jsonArray.map { it.jsonPrimitive.int })
    }

    @Test
    fun `ROOT_TUN interface exclude mode and route_address_set with multi-tag rule_set discovery`() {
        val cfg = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                {
                  "type": "tun",
                  "tag": "tun-in",
                  "address": ["172.19.0.1/30"],
                  "include_interface": ["wlan0"]
                }
              ],
              "route": {
                "rule_set": [
                  { "tag": "geoip-cn", "type": "local", "format": "binary", "path": "cn.srs" },
                  { "tag": ["geoip-us", "geoip-jp"], "type": "local", "format": "binary", "path": "intl.srs" }
                ]
              }
            }
            """.trimIndent(),
        )
        assertEquals(listOf("geoip-cn", "geoip-jp", "geoip-us"), RuntimeConfigHelper.extractRuleSetTagsFromConfig(cfg))

        val out = RuntimeTunInjector.inject(
            cfg,
            RuntimeTunParams(
                runMode = ServiceMode.ROOT_TUN,
                interfaceFilterMode = RuntimeTunParams.IFACE_FILTER_EXCLUDE,
                excludeInterfaces = listOf("rndis0", "wlan2"),
                routeRuleSetTags = listOf("geoip-us", "missing"),
                bypassRuleSetTags = listOf("geoip-cn"),
                myUid = 10999,
            ),
        )
        val tun = out["inbounds"]!!.jsonArray[0].jsonObject
        assertNull(tun["include_interface"])
        assertEquals(listOf("rndis0", "wlan2"), tun["exclude_interface"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(listOf("geoip-us"), tun["route_address_set"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(listOf("geoip-cn"), tun["route_exclude_address_set"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    @Test
    fun `TUN interface_name, custom addresses, DNS advanced tuning, and log level override work cleanly`() {
        val cfg = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "log": { "disabled": true, "level": "warn" },
              "dns": {
                "servers": [{ "tag": "remote", "type": "udp", "server": "8.8.8.8" }],
                "optimistic": true
              },
              "inbounds": [
                { "type": "tun", "tag": "tun-in", "address": ["172.19.0.1/30"] }
              ]
            }
            """.trimIndent(),
        )
        val rootParams = RuntimeTunParams(
            runMode = ServiceMode.ROOT_TUN,
            coreLogLevel = "debug",
            interfaceName = "narabox0",
            tunAddresses = listOf("10.19.0.1/30", "fd19::1/126", "127.0.0.1/8"),
            ipv6Enabled = false,
            dnsDisableCache = true,
            dnsOptimisticEnabled = true,
            dnsReverseMapping = true,
            dnsClientSubnet = "1.2.3.0/24",
            cacheStoreFakeIp = true,
            myUid = 10999,
        )
        assertTrue(rootParams.hasNonDefaultTuning())
        val rootOut = RuntimeTunInjector.inject(cfg, rootParams)

        val log = rootOut["log"]!!.jsonObject
        assertNull(log["disabled"])
        assertEquals("debug", log["level"]!!.jsonPrimitive.content)

        val tun = rootOut["inbounds"]!!.jsonArray[0].jsonObject
        assertEquals("narabox0", tun["interface_name"]!!.jsonPrimitive.content)
        assertEquals(listOf("10.19.0.1/30"), tun["address"]!!.jsonArray.map { it.jsonPrimitive.content })

        val dns = rootOut["dns"]!!.jsonObject
        assertTrue(dns["disable_cache"]!!.jsonPrimitive.boolean)
        assertNull("disable_cache must remove conflicting optimistic", dns["optimistic"])
        assertTrue(dns["reverse_mapping"]!!.jsonPrimitive.boolean)
        assertEquals("1.2.3.0/24", dns["client_subnet"]!!.jsonPrimitive.content)

        val cache = rootOut["experimental"]!!.jsonObject["cache_file"]!!.jsonObject
        assertTrue(cache["enabled"]!!.jsonPrimitive.boolean)
        assertTrue(cache["store_fakeip"]!!.jsonPrimitive.boolean)

        // Log disabled works in NORMAL mode; VPN mode ignores interface_name.
        val disabledLog = RuntimeTunInjector.inject(
            cfg,
            RuntimeTunParams(
                runMode = ServiceMode.VPN,
                coreLogLevel = "disabled",
                interfaceName = "narabox0",
            ),
        )
        assertTrue(disabledLog["log"]!!.jsonObject["disabled"]!!.jsonPrimitive.boolean)
        assertNull(disabledLog["log"]!!.jsonObject["level"])
        assertNull(disabledLog["inbounds"]!!.jsonArray[0].jsonObject["interface_name"])

        assertTrue(RuntimeTunInjector.isValidInterfaceName("narabox0"))
        assertFalse(RuntimeTunInjector.isValidInterfaceName("too-long-interface-name"))
        assertFalse(RuntimeTunInjector.isValidInterfaceName("bad/name"))
        assertFalse(RuntimeTunInjector.isValidInterfaceName(".."))
        assertTrue(RuntimeTunInjector.isValidTunAddress("10.19.0.1/30"))
        assertFalse(RuntimeTunInjector.isValidTunAddress("127.0.0.1/8"))
        assertFalse(RuntimeTunInjector.isValidTunAddress("10.19.0.1"))
        assertTrue(RuntimeTunInjector.isValidClientSubnet("1.2.3.4"))
        assertTrue(RuntimeTunInjector.isValidClientSubnet("1.2.3.0/24"))
        assertFalse(RuntimeTunInjector.isValidClientSubnet("not-valid"))
    }

    @Test
    fun `strict IP and CIDR validators reject leading zeros, expanded loopback, and preserve order`() {
        assertFalse(RuntimeTunInjector.isValidIpAddress("010.0.0.1"))
        assertFalse(RuntimeTunInjector.isValidIpAddress("999.999.999.999"))
        assertFalse(RuntimeTunInjector.isValidIpAddress("1::2::3"))
        assertFalse(RuntimeTunInjector.isValidDnsAddress("127.0.0.1"))
        assertFalse(RuntimeTunInjector.isValidDnsAddress("0.0.0.0"))
        assertFalse(RuntimeTunInjector.isValidDnsAddress("::1"))
        assertFalse(RuntimeTunInjector.isValidDnsAddress("0000:0000:0000:0000:0000:0000:0000:0001"))
        assertFalse(RuntimeTunInjector.isValidDnsAddress("::0001"))
        assertFalse(RuntimeTunInjector.isValidDnsAddress("::ffff:7f00:1"))
        assertFalse(RuntimeTunInjector.isValidDnsAddress("0:0:0:0:0:0:0:0"))
        assertTrue(RuntimeTunInjector.isValidDnsAddress("1.1.1.1"))
        assertTrue(RuntimeTunInjector.isValidDnsAddress("2606:4700:4700::1111"))

        assertFalse(RuntimeTunInjector.isValidRouteAddress("0000:0000:0000:0000:0000:0000:0000:0001/128"))
        assertFalse(RuntimeTunInjector.isValidRouteAddress("0:0:0:0:0:0:0:0/128"))
        assertTrue(RuntimeTunInjector.isValidRouteAddress("0.0.0.0/0"))
        assertTrue(RuntimeTunInjector.isValidRouteAddress("::/0"))
        assertFalse(RuntimeTunInjector.isValidRouteExcludeAddress("0.0.0.0/0"))
        assertFalse(RuntimeTunInjector.isValidRouteExcludeAddress("::/0"))
        assertFalse(RuntimeTunInjector.isValidRouteExcludeAddress("::ffff:7f00:1/128"))
        assertTrue(RuntimeTunInjector.isValidRouteExcludeAddress("0.0.0.0/8"))

        val orderedOut = RuntimeTunInjector.inject(
            baseConfig,
            RuntimeTunParams(
                runMode = ServiceMode.ROOT_TUN,
                tunAddresses = listOf("172.19.0.1/30", "10.0.0.1/30"),
                dnsAddresses = listOf("8.8.8.8", "1.1.1.1", "127.0.0.1"),
                routeAddresses = listOf("10.0.0.0/8", "1.0.0.0/8", "127.0.0.0/8"),
                routeExcludeAddresses = listOf("192.168.0.0/16", "10.0.0.0/8", "0.0.0.0/0"),
            ),
        )
        val tun = orderedOut["inbounds"]!!.jsonArray[0].jsonObject
        assertEquals(listOf("172.19.0.1/30", "10.0.0.1/30"), tun["address"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(listOf("8.8.8.8", "1.1.1.1"), tun["dns_address"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(listOf("10.0.0.0/8", "1.0.0.0/8"), tun["route_address"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(listOf("192.168.0.0/16", "10.0.0.0/8"), tun["route_exclude_address"]!!.jsonArray.map { it.jsonPrimitive.content })

        val proxyJson = """
            {
              "inbounds": [
                { "type": "mixed", "listen": "0.0.0.0", "listen_port": 2080, "users": [{"username":"u","password":"p"}] },
                { "type": "http", "listen": "0.0.0.0", "listen_port": 2081 }
              ]
            }
        """.trimIndent()
        assertEquals("127.0.0.1" to 2081, RuntimeConfigHelper.extractLocalProxyEndpoint(proxyJson))
    }

    @Test
    fun `isValidCidr rejects signed prefix lengths and injectVpnHttpProxy validates port bounds`() {
        assertFalse(RuntimeTunInjector.isValidCidr("10.0.0.0/+24"))
        assertFalse(RuntimeTunInjector.isValidCidr("0.0.0.0/+0"))
        assertFalse(RuntimeTunInjector.isValidRouteAddress("0.0.0.0/+0"))
        assertFalse(RuntimeTunInjector.isValidRouteExcludeAddress("10.0.0.0/-8"))
        assertTrue(RuntimeTunInjector.isValidCidr("10.0.0.0/24"))

        val badPortCfg = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                { "type": "tun", "tag": "tun-in", "address": ["172.19.0.1/30"], "auto_route": true },
                { "type": "mixed", "listen": "127.0.0.1", "listen_port": 70000 }
              ]
            }
            """.trimIndent(),
        )
        val out = RuntimeTunInjector.inject(
            badPortCfg,
            RuntimeTunParams(
                runMode = ServiceMode.VPN,
                appendHttpProxy = true,
            ),
        )
        val httpProxy = out["inbounds"]!!.jsonArray[0].jsonObject["platform"]!!.jsonObject["http_proxy"]!!.jsonObject
        assertEquals(2080, httpProxy["server_port"]!!.jsonPrimitive.int)
    }

    @Test
    fun `rootBypassDirect upgrades direct outbound with routing_mark and strips mark under auto_redirect`() {
        val base = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "outbounds": [
                { "type": "direct", "tag": "direct", "routing_mark": 255 }
              ],
              "route": {
                "rules": [
                  { "rule_set": "geoip-cn", "outbound": "direct" }
                ]
              }
            }
            """.trimIndent(),
        )
        val out = RuntimeTunInjector.inject(
            base,
            RuntimeTunParams(
                runMode = ServiceMode.ROOT_TUN,
                autoRedirect = true,
                rootBypassDirect = true,
            ),
        )
        val directOut = out["outbounds"]!!.jsonArray[0].jsonObject
        assertFalse(directOut.containsKey("routing_mark"))
        val rule = nonPort853Rules(out["route"]!!.jsonObject)[0]
        assertEquals("bypass", rule["action"]!!.jsonPrimitive.content)
    }

    @Test
    fun `dns_address skipped when dnsMode disabled, multi_queue stripped for VPN system stack, and CIDR edge cases validated`() {
        assertFalse(RuntimeTunInjector.isValidCidr("172.19.0.1/030"))
        assertFalse(RuntimeTunInjector.isValidRouteAddress("::ffff:0.0.0.0/128"))
        assertFalse(RuntimeTunInjector.isValidRouteExcludeAddress("::ffff:0.0.0.0/128"))

        val base = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                { "type": "tun", "tag": "tun-in", "address": ["172.19.0.1/30"], "multi_queue": true, "auto_route": true }
              ],
              "route": {
                "default_mark": "abc"
              }
            }
            """.trimIndent(),
        )
        val vpnOut = RuntimeTunInjector.inject(
            base,
            RuntimeTunParams(
                runMode = ServiceMode.VPN,
                stack = "system",
                dnsMode = "disabled",
                dnsAddresses = listOf("1.1.1.1"),
            ),
        )
        val vpnTun = vpnOut["inbounds"]!!.jsonArray[0].jsonObject
        assertFalse(vpnTun.containsKey("multi_queue"))
        assertFalse(vpnTun.containsKey("dns_address"))

        val rootOut = RuntimeTunInjector.inject(
            base,
            RuntimeTunParams(
                runMode = ServiceMode.ROOT_TUN,
                autoRedirect = false,
                interfaceFilterMode = RuntimeTunParams.IFACE_FILTER_INCLUDE,
                sharedInterfaces = listOf("wlan0", "bad iface", "too_long_interface_name"),
            ),
        )
        assertEquals(
            RuntimeTunInjector.DEFAULT_ROOT_TUN_MARK,
            rootOut["route"]!!.jsonObject["default_mark"]!!.jsonPrimitive.int,
        )
        val includeIfaces = rootOut["inbounds"]!!.jsonArray[0].jsonObject["include_interface"]!!.jsonArray.map {
            it.jsonPrimitive.content
        }
        assertEquals(listOf("lo", "wlan0"), includeIfaces)
    }

    @Test
    fun `applyRootBypassDirect skips parameterized OutboundReference objects and fallback_delay direct outbounds`() {
        val base = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                { "type": "tun", "tag": "tun-in", "address": ["172.19.0.1/30"], "auto_route": true, "auto_redirect": true }
              ],
              "outbounds": [
                { "type": "direct", "tag": "direct" },
                { "type": "direct", "tag": "direct-delayed", "fallback_delay": "300ms" }
              ],
              "route": {
                "rules": [
                  { "domain": ["plain.example"], "outbound": "direct" },
                  { "domain": ["tagonly.example"], "outbound": { "tag": "direct" } },
                  { "domain": ["param.example"], "outbound": { "tag": "direct", "peer": "p1" } },
                  { "domain": ["delayed.example"], "outbound": "direct-delayed" }
                ]
              }
            }
            """.trimIndent(),
        )
        val out = RuntimeTunInjector.inject(
            base,
            RuntimeTunParams(
                runMode = ServiceMode.ROOT_TUN,
                autoRedirect = true,
                rootBypassDirect = true,
            ),
        )
        val rules = nonPort853Rules(out["route"]!!.jsonObject)
        assertEquals("bypass", rules[0]["action"]?.jsonPrimitive?.content)
        assertEquals("bypass", rules[1]["action"]?.jsonPrimitive?.content)
        assertNull("parameterized OutboundReference must not be downgraded to kernel bypass", rules[2]["action"])
        assertNull("direct outbound with fallback_delay must not be bypassed", rules[3]["action"])
    }

    private fun nonPort853Rules(route: JsonObject): List<JsonObject> = route["rules"]?.jsonArray?.map { it.jsonObject }?.filterNot {
        it["action"]?.jsonPrimitive?.content == "reject" && it["port"]?.jsonPrimitive?.content == "853"
    }.orEmpty()

    @Test
    fun `root tun replaces Android-reserved default_mark and injects local loopback mixed on demand`() {
        val base = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                { "type": "tun", "tag": "tun-in", "address": ["172.19.0.1/30"], "auto_route": true }
              ],
              "outbounds": [
                { "type": "direct", "tag": "direct" }
              ],
              "route": {
                "default_mark": 255
              }
            }
            """.trimIndent(),
        )
        val out = RuntimeTunInjector.inject(
            base,
            RuntimeTunParams(
                runMode = ServiceMode.ROOT_TUN,
                autoRedirect = false,
                ensureLocalProxyInbound = true,
            ),
        )
        assertEquals(
            "desktop default_mark overlapping Android netd bits must be replaced",
            RuntimeTunInjector.DEFAULT_ROOT_TUN_MARK,
            out["route"]!!.jsonObject["default_mark"]!!.jsonPrimitive.int,
        )
        val inbounds = out["inbounds"]!!.jsonArray.map { it.jsonObject }
        val injectedMixed = inbounds.firstOrNull { it["type"]?.jsonPrimitive?.content == "mixed" }
        assertNotNull("on-demand local loopback mixed inbound should be injected", injectedMixed)
        assertEquals("127.0.0.1", injectedMixed!!["listen"]?.jsonPrimitive?.content)
        assertEquals(2080, injectedMixed["listen_port"]?.jsonPrimitive?.int)

        // When profile already has an unauthenticated non-TLS local http inbound, do not add a duplicate.
        val withHttp = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                { "type": "tun", "tag": "tun-in", "address": ["172.19.0.1/30"], "auto_route": true },
                { "type": "http", "tag": "http-in", "listen": "127.0.0.1", "listen_port": 7890 }
              ],
              "outbounds": [{ "type": "direct", "tag": "direct" }]
            }
            """.trimIndent(),
        )
        val outExisting = RuntimeTunInjector.inject(
            withHttp,
            RuntimeTunParams(
                runMode = ServiceMode.ROOT_TUN,
                autoRedirect = true,
                ensureLocalProxyInbound = true,
            ),
        )
        assertEquals(2, outExisting["inbounds"]!!.jsonArray.size)
        assertFalse(outExisting["inbounds"]!!.jsonArray.any { it.jsonObject["type"]?.jsonPrimitive?.content == "mixed" })
    }

    @Test
    fun `ROOT_TUN bypassPrivateNetwork places ip_is_private with direct outbound after last hijack-dns and ignores inverted rule`() {
        val base = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                { "type": "tun", "tag": "tun-in", "address": ["172.19.0.1/30"], "auto_route": true }
              ],
              "outbounds": [
                { "type": "selector", "tag": "proxy", "outbounds": ["direct"] },
                { "type": "direct", "tag": "direct" }
              ],
              "route": {
                "rules": [
                  { "action": "sniff" },
                  { "port": 853, "action": "reject" },
                  { "protocol": "dns", "action": "hijack-dns" },
                  { "ip_is_private": true, "invert": true, "outbound": "proxy" }
                ]
              }
            }
            """.trimIndent(),
        )
        val out = RuntimeTunInjector.inject(
            base,
            RuntimeTunParams(
                runMode = ServiceMode.ROOT_TUN,
                autoRedirect = true,
                bypassPrivateNetwork = true,
                myUid = 10350,
            ),
        )
        val rules = out["route"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
        val privateRuleIdx = rules.indexOfFirst {
            it["ip_is_private"]?.jsonPrimitive?.boolean == true &&
                it["invert"]?.jsonPrimitive?.boolean != true
        }
        val hijackIdx = rules.indexOfFirst { it["action"]?.jsonPrimitive?.content == "hijack-dns" }
        assertTrue("ip_is_private bypass rule must be inserted after last hijack-dns", privateRuleIdx > hijackIdx)
        val privateRule = rules[privateRuleIdx]
        assertEquals("bypass", privateRule["action"]?.jsonPrimitive?.content)
        assertEquals("direct", privateRule["outbound"]?.jsonPrimitive?.content)
    }

    @Test
    fun `VPN bypassPrivateNetwork skips private CIDR colliding with legacy fc00 FakeIPv6 and falls back to rule-level direct`() {
        val base = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "dns": {
                "servers": [
                  { "tag": "fakeip", "type": "fakeip", "inet4_range": "198.18.0.0/15", "inet6_range": "fc00::/18" }
                ]
              },
              "inbounds": [
                { "type": "tun", "tag": "tun-in", "address": ["172.19.0.1/30", "fdfe:dcba:9876::1/126"], "auto_route": true }
              ],
              "outbounds": [
                { "type": "direct", "tag": "direct" }
              ],
              "route": {
                "rules": [
                  { "action": "sniff" },
                  { "protocol": "dns", "action": "hijack-dns" }
                ]
              }
            }
            """.trimIndent(),
        )
        val out = RuntimeTunInjector.inject(
            base,
            RuntimeTunParams(
                runMode = ServiceMode.VPN,
                ipv6Enabled = true,
                bypassPrivateNetwork = true,
            ),
        )
        val tun = out["inbounds"]!!.jsonArray[0].jsonObject
        val excludes = tun["route_exclude_address"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertFalse("fc00::/7 must not exclude legacy fc00::/18 FakeIPv6", "fc00::/7" in excludes)
        assertTrue("192.168.0.0/16" in excludes)
        assertTrue("fe80::/10" in excludes)
        val rules = out["route"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
        val privateRule = rules.firstOrNull { it["ip_is_private"]?.jsonPrimitive?.boolean == true }
        assertNotNull("colliding private CIDR should trigger rule-level ip_is_private direct fallback", privateRule)
        assertEquals("direct", privateRule!!["outbound"]?.jsonPrimitive?.content)
        assertNull("VPN mode fallback rule should use route action rather than kernel bypass", privateRule["action"])
    }

    @Test
    fun `disabling TUN IPv6 strips fakeip inet6_range when inet4_range is present`() {
        val base = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "dns": {
                "servers": [
                  { "tag": "fakeip", "type": "fakeip", "inet4_range": "198.18.0.0/15", "inet6_range": "2001:2::/48" },
                  { "tag": "fakeip-v6-only", "type": "fakeip", "inet6_range": "2001:2::/48" }
                ]
              },
              "inbounds": [
                { "type": "tun", "tag": "tun-in", "address": ["172.19.0.1/30", "fdfe:dcba:9876::1/126"], "auto_route": true }
              ]
            }
            """.trimIndent(),
        )
        val out = RuntimeTunInjector.inject(
            base,
            RuntimeTunParams(
                runMode = ServiceMode.ROOT_TUN,
                ipv6Enabled = false,
                autoRedirect = true,
            ),
        )
        val servers = out["dns"]!!.jsonObject["servers"]!!.jsonArray.map { it.jsonObject }
        val dualFakeIp = servers.first { it["tag"]?.jsonPrimitive?.content == "fakeip" }
        assertEquals("198.18.0.0/15", dualFakeIp["inet4_range"]?.jsonPrimitive?.content)
        assertNull("inet6_range must be stripped when TUN IPv6 is disabled", dualFakeIp["inet6_range"])
        val v6OnlyFakeIp = servers.first { it["tag"]?.jsonPrimitive?.content == "fakeip-v6-only" }
        assertEquals("2001:2::/48", v6OnlyFakeIp["inet6_range"]?.jsonPrimitive?.content)
    }

    @Test
    fun `Private DNS TCP 853 reject rule is prepended for virtual TUN DNS only and skips external DoT`() {
        val base = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                { "type": "tun", "tag": "tun-in", "address": ["172.19.0.1/30", "fdfe:dcba:9876::1/126"], "auto_route": true }
              ],
              "route": {
                "rules": [
                  { "action": "sniff" },
                  { "protocol": "dns", "action": "hijack-dns" }
                ]
              }
            }
            """.trimIndent(),
        )
        val out = RuntimeTunInjector.inject(
            base,
            RuntimeTunParams(runMode = ServiceMode.ROOT_TUN, ipv6Enabled = true, autoRedirect = true),
        )
        val rules = out["route"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
        val firstRule = rules[0]
        assertEquals("reject", firstRule["action"]?.jsonPrimitive?.content)
        assertEquals("tcp", firstRule["network"]?.jsonPrimitive?.content)
        assertEquals(853, firstRule["port"]?.jsonPrimitive?.int)
        assertEquals(
            listOf("172.19.0.2/32", "fdfe:dcba:9876::2/128"),
            firstRule["ip_cidr"]!!.jsonArray.map { it.jsonPrimitive.content },
        )

        // External dns_address (outside TUN subnet) must NOT get a port 853 reject rule.
        val externalDnsOut = RuntimeTunInjector.inject(
            base,
            RuntimeTunParams(
                runMode = ServiceMode.ROOT_TUN,
                ipv6Enabled = false,
                dnsAddresses = listOf("1.1.1.1"),
            ),
        )
        val externalRules = externalDnsOut["route"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
        assertFalse(
            "real external DoT server 1.1.1.1:853 must not be rejected",
            externalRules.any { it["port"]?.jsonPrimitive?.content == "853" && it["action"]?.jsonPrimitive?.content == "reject" },
        )

        // dns_mode disabled or native must NOT inject a port 853 reject rule.
        val disabledOut = RuntimeTunInjector.inject(
            base,
            RuntimeTunParams(runMode = ServiceMode.ROOT_TUN, dnsMode = "disabled"),
        )
        val disabledRules = disabledOut["route"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
        assertFalse(disabledRules.any { it["port"]?.jsonPrimitive?.content == "853" })

        // An existing port 853 reject rule AFTER hijack-dns (like no-dns-leak.js) or narrowed by
        // package_name must NOT suppress prepending the virtual TUN DNS 853 reject rule before hijack-dns.
        val afterHijackAndNarrow = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                { "type": "tun", "tag": "tun-in", "address": ["172.19.0.1/30"], "auto_route": true }
              ],
              "route": {
                "rules": [
                  { "package_name": ["com.example.one"], "port": 853, "action": "reject" },
                  { "action": "sniff" },
                  { "protocol": "dns", "action": "hijack-dns" },
                  { "port": 853, "action": "reject" }
                ]
              }
            }
            """.trimIndent(),
        )
        val fixedOut = RuntimeTunInjector.inject(
            afterHijackAndNarrow,
            RuntimeTunParams(runMode = ServiceMode.ROOT_TUN, ipv6Enabled = false, autoRedirect = true),
        )
        val fixedRules = fixedOut["route"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
        assertEquals("reject", fixedRules[0]["action"]?.jsonPrimitive?.content)
        assertEquals(853, fixedRules[0]["port"]?.jsonPrimitive?.int)
        assertEquals(listOf("172.19.0.2/32"), fixedRules[0]["ip_cidr"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    @Test
    fun `IFACE_FILTER_INCLUDE with empty sharedInterfaces writes lo and isValidInterfaceName blocks wildcards and UTF-8 overflow`() {
        val base = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                { "type": "tun", "tag": "tun-in", "address": ["172.19.0.1/30"], "exclude_interface": ["rndis0"] }
              ]
            }
            """.trimIndent(),
        )
        val out = RuntimeTunInjector.inject(
            base,
            RuntimeTunParams(
                runMode = ServiceMode.ROOT_TUN,
                interfaceFilterMode = RuntimeTunParams.IFACE_FILTER_INCLUDE,
                sharedInterfaces = emptyList(),
            ),
        )
        val tun = out["inbounds"]!!.jsonArray[0].jsonObject
        assertEquals(listOf("lo"), tun["include_interface"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertNull(tun["exclude_interface"])

        assertFalse(RuntimeTunInjector.isValidInterfaceName("wlan+"))
        assertFalse(RuntimeTunInjector.isValidInterfaceName("eth*"))
        assertFalse(RuntimeTunInjector.isValidInterfaceName("bad\"name"))
        assertFalse(RuntimeTunInjector.isValidInterfaceName("bad'name"))
        assertFalse(RuntimeTunInjector.isValidInterfaceName("bad\\name"))
        // 6 CJK chars = 18 UTF-8 bytes > IFNAMSIZ-1 (15)
        assertFalse(RuntimeTunInjector.isValidInterfaceName("接口名称超长"))
        assertTrue(RuntimeTunInjector.isValidInterfaceName("wlan0"))
        assertTrue(RuntimeTunInjector.isValidInterfaceName("rmnet_data0"))
    }

    @Test
    fun `bypassPrivateNetwork includes reserved and multicast CIDRs and local mixed avoids clash_api port`() {
        val base = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                { "type": "tun", "tag": "tun-in", "address": ["172.19.0.1/30", "fdfe:dcba:9876::1/126"], "auto_route": true }
              ],
              "experimental": {
                "clash_api": { "external_controller": "127.0.0.1:2080" }
              }
            }
            """.trimIndent(),
        )
        val vpnOut = RuntimeTunInjector.inject(
            base,
            RuntimeTunParams(
                runMode = ServiceMode.VPN,
                ipv6Enabled = true,
                bypassPrivateNetwork = true,
                appendHttpProxy = true,
            ),
        )
        val tun = vpnOut["inbounds"]!!.jsonArray[0].jsonObject
        val excludes = tun["route_exclude_address"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertTrue("0.0.0.0/8" in excludes)
        assertTrue("224.0.0.0/4" in excludes)
        assertTrue("240.0.0.0/4" in excludes)
        assertTrue("ff00::/8" in excludes)
        assertFalse("NAT64 64:ff9b::/96 must not be excluded by default", "64:ff9b::/96" in excludes)
        assertFalse("127.0.0.0/8" in excludes)
        val httpProxyPort = tun["platform"]!!.jsonObject["http_proxy"]!!.jsonObject["server_port"]!!.jsonPrimitive.int
        assertEquals(2081, httpProxyPort)
    }

    @Test
    fun `analyzeDnsHijackCoverage handles logical OR, AND, protocol dns, port 53, and inverted rules`() {
        val logicalOr = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [{ "type": "tun", "tag": "tun-in" }],
              "route": {
                "rules": [
                  { "type": "logical", "mode": "or", "rules": [{ "protocol": "dns" }, { "port": 53 }], "action": "hijack-dns" }
                ]
              }
            }
            """.trimIndent(),
        )
        val covOr = RuntimeTunInjector.analyzeDnsHijackCoverage(logicalOr)
        assertTrue(covOr.hasRouteRules && covOr.hasUdp53Hijack && covOr.hasTcp53Hijack)

        val udpOnlyAndInverted = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [{ "type": "tun", "tag": "tun-in" }],
              "route": {
                "rules": [
                  { "network": "udp", "port": 53, "action": "hijack-dns" },
                  { "network": "tcp", "port": 53, "invert": true, "action": "hijack-dns" }
                ]
              }
            }
            """.trimIndent(),
        )
        val covUdpOnly = RuntimeTunInjector.analyzeDnsHijackCoverage(udpOnlyAndInverted)
        assertTrue(covUdpOnly.hasRouteRules)
        assertTrue(covUdpOnly.hasUdp53Hijack)
        assertFalse(covUdpOnly.hasTcp53Hijack)

        // Preceding short-circuit rule, narrowing domain rule, unnamed TUN + inbound, and
        // explicit dns_address with protocol:dns but no preceding sniff must NOT count as coverage.
        val shadowed = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [{ "type": "tun", "dns_address": ["172.19.0.2"] }],
              "route": {
                "rules": [
                  { "domain": ["only.example"], "action": "hijack-dns" },
                  { "inbound": ["other-in"], "port": 53, "action": "hijack-dns" },
                  { "protocol": "dns", "action": "hijack-dns" },
                  { "port": 53, "action": "reject" },
                  { "port": 53, "action": "hijack-dns" }
                ]
              }
            }
            """.trimIndent(),
        )
        val covShadowed = RuntimeTunInjector.analyzeDnsHijackCoverage(shadowed)
        assertTrue(covShadowed.hasRouteRules)
        assertFalse(covShadowed.hasUdp53Hijack)
        assertFalse(covShadowed.hasTcp53Hijack)

        // Multi-TUN where first TUN has dns_mode: disabled and second has hijack, plus non-DNS sniffer vs DNS sniffer,
        // inverted terminal rule shadowing UDP/53, and empty-outbound bypass leaving TCP/53 reachable.
        val multiTunAndSniffers = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                { "type": "tun", "tag": "tun-disabled", "dns_mode": "disabled", "address": ["172.19.0.5/30"] },
                { "type": "tun", "tag": "tun-hijack", "auto_route": true, "address": ["172.19.0.1/30"], "dns_address": ["172.19.0.2"] }
              ],
              "route": {
                "rules": [
                  { "action": "sniff", "sniffer": ["tls", "http"] },
                  { "port": 53, "action": "bypass" },
                  { "inbound": ["tun-hijack"], "port": 53, "action": "sniff", "sniffer": ["dns"] },
                  { "inbound": ["tun-hijack"], "protocol": "dns", "action": "hijack-dns" }
                ]
              }
            }
            """.trimIndent(),
        )
        val covMulti = RuntimeTunInjector.analyzeDnsHijackCoverage(multiTunAndSniffers)
        assertFalse("empty-outbound bypass shadows UDP PreMatch", covMulti.hasUdp53Hijack)
        assertTrue("empty-outbound bypass does not shadow TCP matchRule and DNS sniffer unlocks protocol:dns", covMulti.hasTcp53Hijack)
    }

    @Test
    fun `stripRoutingMarks removes hysteria2 inbound routing_mark when port_mapping is enabled and ensurePrivateIpBypassRule replaces broken rule`() {
        val base = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                { "type": "tun", "tag": "tun-in", "address": ["172.19.0.1/30"] },
                {
                  "type": "hysteria2",
                  "tag": "hy2-in",
                  "listen": "::",
                  "listen_port": 8443,
                  "routing_mark": "0x1234",
                  "realm": { "port_mapping": { "enabled": true } }
                }
              ],
              "outbounds": [
                { "type": "direct", "tag": "direct" }
              ],
              "route": {
                "rules": [
                  { "action": "sniff" },
                  { "protocol": "dns", "action": "hijack-dns" },
                  { "domain": ["nas.local"], "ip_is_private": true, "outbound": "direct" },
                  { "ip_is_private": true, "action": "bypass" }
                ]
              }
            }
            """.trimIndent(),
        )
        val out = RuntimeTunInjector.inject(
            base,
            RuntimeTunParams(
                runMode = ServiceMode.ROOT_TUN,
                autoRedirect = true,
                bypassPrivateNetwork = true,
                myUid = 10350,
            ),
        )
        val hy2In = out["inbounds"]!!.jsonArray.first { it.jsonObject["tag"]?.jsonPrimitive?.content == "hy2-in" }.jsonObject
        assertNull("hysteria2 inbound with port_mapping.enabled must strip routing_mark under auto_redirect", hy2In["routing_mark"])

        val rules = out["route"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
        assertTrue(
            "narrowed or outbound-less ip_is_private rule must not suppress valid direct bypass injection",
            rules.any {
                it["ip_is_private"]?.jsonPrimitive?.boolean == true &&
                    it["outbound"]?.jsonPrimitive?.content == "direct" &&
                    it["action"]?.jsonPrimitive?.content == "bypass" &&
                    !it.containsKey("domain")
            },
        )
    }

    @Test
    fun `analyzeDnsHijackCoverage skips non-root netns TUN inbounds`() {
        val cfg = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                { "type": "tun", "tag": "ns-tun", "netns": "isolated", "auto_route": true, "address": ["172.19.1.1/30"] },
                { "type": "tun", "tag": "root-tun", "auto_route": true, "address": ["172.19.0.1/30"] }
              ],
              "route": {
                "rules": [
                  { "inbound": ["root-tun"], "port": 53, "action": "hijack-dns" }
                ]
              }
            }
            """.trimIndent(),
        )
        val cov = RuntimeTunInjector.analyzeDnsHijackCoverage(cfg)
        assertTrue(cov.hasRouteRules)
        assertTrue(cov.hasUdp53Hijack)
        assertTrue(cov.hasTcp53Hijack)
    }

    @Test
    fun `mac address filter injects include or exclude MACs under auto_redirect and strips conflicting key`() {
        val cfg = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                {
                  "type": "tun",
                  "tag": "tun-in",
                  "address": ["172.19.0.1/30"],
                  "exclude_mac_address": ["11:22:33:44:55:66"]
                }
              ],
              "outbounds": [{ "type": "direct", "tag": "direct" }]
            }
            """.trimIndent(),
        )
        val outInc = RuntimeTunInjector.inject(
            cfg,
            RuntimeTunParams(
                runMode = ServiceMode.ROOT_TUN,
                autoRedirect = true,
                macFilterMode = RuntimeTunParams.MAC_FILTER_INCLUDE,
                includeMacAddresses = listOf("AA-BB-CC-DD-EE-FF", "00:00:00:00:00:00", "ff:ff:ff:ff:ff:ff"),
                myUid = 10350,
            ),
        )
        val tunInc = outInc["inbounds"]!!.jsonArray[0].jsonObject
        assertEquals(listOf("aa:bb:cc:dd:ee:ff"), tunInc["include_mac_address"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertNull(tunInc["exclude_mac_address"])

        val outExc = RuntimeTunInjector.inject(
            cfg,
            RuntimeTunParams(
                runMode = ServiceMode.ROOT_TUN,
                autoRedirect = true,
                macFilterMode = RuntimeTunParams.MAC_FILTER_EXCLUDE,
                excludeMacAddresses = listOf("DE:AD:BE:EF:00:01"),
                myUid = 10350,
            ),
        )
        val tunExc = outExc["inbounds"]!!.jsonArray[0].jsonObject
        assertEquals(
            listOf("11:22:33:44:55:66", "de:ad:be:ef:00:01"),
            tunExc["exclude_mac_address"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertNull(tunExc["include_mac_address"])
    }

    @Test
    fun `pre-match bypass ports injects action bypass before sniff and after leading hijack-dns`() {
        val cfg = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                { "type": "tun", "tag": "tun-in", "address": ["172.19.0.1/30"] }
              ],
              "outbounds": [{ "type": "direct", "tag": "direct" }],
              "route": {
                "rules": [
                  { "port": 53, "action": "hijack-dns" },
                  { "action": "sniff" },
                  { "protocol": "dns", "action": "hijack-dns" }
                ]
              }
            }
            """.trimIndent(),
        )
        val out = RuntimeTunInjector.inject(
            cfg,
            RuntimeTunParams(
                runMode = ServiceMode.ROOT_TUN,
                autoRedirect = true,
                bypassPorts = listOf("22", "6881-6889", "5353", "invalid", "70000"),
                myUid = 10350,
            ),
        )
        val rules = nonPort853Rules(out["route"]!!.jsonObject)
        assertEquals("hijack-dns", rules[0]["action"]?.jsonPrimitive?.content)
        val bypassRule = rules[1]
        assertEquals("bypass", bypassRule["action"]?.jsonPrimitive?.content)
        assertEquals("direct", bypassRule["outbound"]?.jsonPrimitive?.content)
        assertEquals(listOf(22, 5353), bypassRule["port"]!!.jsonArray.map { it.jsonPrimitive.int })
        assertEquals(listOf("6881:6889"), bypassRule["port_range"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("sniff", rules[2]["action"]?.jsonPrimitive?.content)
    }

    @Test
    fun `root policy include splits 0-based exclude_uid_range and preserves user 0 in include_android_user`() {
        val cfg = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                {
                  "type": "tun",
                  "tag": "tun-in",
                  "address": ["172.19.0.1/30"],
                  "exclude_uid": [0, 1000, 1001],
                  "exclude_uid_range": ["0:999", "2000:2005"],
                  "include_android_user": [10]
                }
              ],
              "outbounds": [{ "type": "direct", "tag": "direct" }]
            }
            """.trimIndent(),
        )
        val out = RuntimeTunInjector.inject(
            cfg,
            RuntimeTunParams(
                runMode = ServiceMode.ROOT_TUN,
                rootProcessPolicy = RuntimeTunParams.ROOT_POLICY_INCLUDE,
                myUid = 10350,
            ),
        )
        val tun = out["inbounds"]!!.jsonArray[0].jsonObject
        assertEquals(listOf(10350), tun["exclude_uid"]!!.jsonArray.map { it.jsonPrimitive.int })
        assertEquals(
            listOf("1:1001", "2000:2005"),
            tun["exclude_uid_range"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals(listOf(0, 10), tun["include_android_user"]!!.jsonArray.map { it.jsonPrimitive.int })
    }

    @Test
    fun `loopback_address validates numeric IPs and strips IPv6 when tun ipv6 is disabled`() {
        assertTrue(RuntimeTunInjector.isValidLoopbackAddress("10.7.0.1"))
        assertTrue(RuntimeTunInjector.isValidLoopbackAddress("fd00::1"))
        assertFalse(RuntimeTunInjector.isValidLoopbackAddress("0.0.0.0"))
        assertFalse(RuntimeTunInjector.isValidLoopbackAddress("224.0.0.1"))
        assertFalse(RuntimeTunInjector.isValidLoopbackAddress("10.7.0.1/32"))

        val cfg = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                { "type": "tun", "tag": "tun-in", "address": ["172.19.0.1/30", "fdfe:dcba:9876::1/126"] }
              ],
              "outbounds": [{ "type": "direct", "tag": "direct" }]
            }
            """.trimIndent(),
        )
        val out = RuntimeTunInjector.inject(
            cfg,
            RuntimeTunParams(
                runMode = ServiceMode.ROOT_TUN,
                autoRedirect = true,
                ipv6Enabled = false,
                loopbackAddresses = listOf("10.7.0.1", "fd00::1", "0.0.0.0"),
                myUid = 10350,
            ),
        )
        val tun = out["inbounds"]!!.jsonArray[0].jsonObject
        assertEquals(listOf("10.7.0.1"), tun["loopback_address"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    @Test
    fun `parseNeighborMacs extracts valid hotspot clients first and ignores failed entries`() {
        val ipNeigh = """
            192.168.1.1 dev wlan0 lladdr 11:22:33:44:55:66 REACHABLE
            192.168.43.25 dev ap0 lladdr AA:BB:CC:DD:EE:FF STALE
            192.168.43.99 dev ap0 FAILED
            fe80::1 dev wlan0 lladdr 00:00:00:00:00:00 INCOMPLETE
        """.trimIndent()
        val parsed = RuntimeConfigHelper.parseNeighborMacs(ipNeigh)
        assertEquals(2, parsed.size)
        assertEquals("aa:bb:cc:dd:ee:ff", parsed[0].mac)
        assertEquals("ap0", parsed[0].iface)
        assertEquals("11:22:33:44:55:66", parsed[1].mac)
        assertEquals(RuntimeConfigHelper.InterfaceRole.HOTSPOT, RuntimeConfigHelper.classifyInterfaceRole("ap0"))
        assertEquals(RuntimeConfigHelper.InterfaceRole.USB_TETHER, RuntimeConfigHelper.classifyInterfaceRole("rndis0"))
        assertEquals(RuntimeConfigHelper.InterfaceRole.LOCAL, RuntimeConfigHelper.classifyInterfaceRole("lo"))
    }

    @Test
    fun `vpn mode strips multi_queue and legacy gso and uses rule-level private bypass when vpn auto_redirect is active`() {
        val cfg = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                {
                  "type": "tun",
                  "tag": "tun-in",
                  "inet4_address": ["172.19.0.1/30"],
                  "gso": true,
                  "multi_queue": true,
                  "auto_route": true
                }
              ],
              "route": {
                "rules": [
                  { "action": "sniff" },
                  { "protocol": "dns", "action": "hijack-dns" }
                ]
              },
              "outbounds": [{ "type": "direct", "tag": "direct" }]
            }
            """.trimIndent(),
        )
        val out = RuntimeTunInjector.inject(
            cfg,
            RuntimeTunParams(
                runMode = ServiceMode.VPN,
                bypassPrivateNetwork = true,
                vpnAutoRedirectActive = true,
            ),
        )
        val tun = out["inbounds"]!!.jsonArray[0].jsonObject
        assertFalse(tun.containsKey("gso"))
        assertFalse(tun.containsKey("multi_queue"))
        assertFalse(tun.containsKey("inet4_address"))
        assertEquals(listOf("172.19.0.1/30"), tun["address"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertFalse(
            "VPN with platform auto_redirect must not inject overlapping private route_exclude_address",
            tun.containsKey("route_exclude_address"),
        )
        val rules = out["route"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
        assertTrue(rules.any { it["ip_is_private"]?.jsonPrimitive?.booleanOrNull == true && it["outbound"]?.jsonPrimitive?.content == "direct" })
    }

    @Test
    fun `sniffMode enabled inserts sniff after bypassPorts and TCP 853 reject rules`() {
        val cfg = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                { "type": "tun", "tag": "tun-in", "address": ["172.19.0.1/30"], "auto_route": true, "dns_mode": "native" }
              ],
              "route": { "rules": [] },
              "outbounds": [{ "type": "direct", "tag": "direct" }]
            }
            """.trimIndent(),
        )
        val out = RuntimeTunInjector.inject(
            cfg,
            RuntimeTunParams(
                runMode = ServiceMode.ROOT_TUN,
                autoRedirect = true,
                bypassPorts = listOf("51820"),
                sniffMode = "enabled",
                myUid = 10350,
            ),
        )
        val rules = out["route"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
        val rejectIdx = rules.indexOfFirst { it["action"]?.jsonPrimitive?.content == "reject" && it["port"]?.jsonPrimitive?.int == 853 }
        val bypassIdx = rules.indexOfFirst { it["action"]?.jsonPrimitive?.content == "bypass" }
        val sniffIdx = rules.indexOfFirst { it["action"]?.jsonPrimitive?.content == "sniff" }
        assertTrue("native dns_mode must still inject TCP/853 reject rule", rejectIdx >= 0)
        assertTrue("bypassPorts rule must exist", bypassIdx >= 0)
        assertTrue("sniff rule must exist", sniffIdx >= 0)
        assertTrue("sniff must come after TCP/853 reject ($rejectIdx < $sniffIdx)", rejectIdx < sniffIdx)
        assertTrue("sniff must come after bypassPorts ($bypassIdx < $sniffIdx)", bypassIdx < sniffIdx)
    }

    @Test
    fun `injecting default TUN deduplicates tag and ensures dns hijack rule on tun-less profile`() {
        val cfg = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [
                { "type": "mixed", "tag": "tun-in", "listen": "127.0.0.1", "listen_port": 2080 }
              ],
              "dns": {
                "servers": [{ "type": "local", "tag": "local" }]
              },
              "route": { "rules": [] },
              "outbounds": [{ "type": "direct", "tag": "direct" }]
            }
            """.trimIndent(),
        )
        val out = RuntimeTunInjector.inject(
            cfg,
            RuntimeTunParams(
                runMode = ServiceMode.VPN,
                ensureTunInbound = true,
            ),
        )
        val inbounds = out["inbounds"]!!.jsonArray.map { it.jsonObject }
        val tun = inbounds.first { it["type"]!!.jsonPrimitive.content == "tun" }
        assertEquals("narabox-tun-in", tun["tag"]!!.jsonPrimitive.content)
        val rules = out["route"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
        assertTrue(rules.any { it["action"]?.jsonPrimitive?.content == "hijack-dns" })
    }

    @Test
    fun `ROOT_TUN auto_redirect strips routing_mark from endpoints tls, certificate_provider, and single-object service mesh_with`() {
        val cfg = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [{ "type": "tun", "tag": "tun-in", "address": ["172.19.0.1/30"], "auto_route": true }],
              "endpoints": [
                {
                  "type": "masque",
                  "tag": "masque-ep",
                  "tls": {
                    "acme": { "http_client": { "routing_mark": 255 } },
                    "certificate_provider": { "http_client": { "routing_mark": 256 } },
                    "reality": { "handshake": { "routing_mark": 257 } }
                  }
                },
                {
                  "type": "ikev2",
                  "tag": "ikev2-ep",
                  "certificate_provider": { "http_client": { "routing_mark": 258 } }
                }
              ],
              "services": [
                {
                  "type": "derp",
                  "tag": "derp-svc",
                  "mesh_with": { "server": "example.com", "routing_mark": 259 }
                }
              ],
              "outbounds": [{ "type": "direct", "tag": "direct" }]
            }
            """.trimIndent(),
        )
        val out = RuntimeTunInjector.inject(
            cfg,
            RuntimeTunParams(
                runMode = ServiceMode.ROOT_TUN,
                autoRedirect = true,
                myUid = 10350,
            ),
        )
        val text = out.toString()
        assertFalse("all nested routing_mark fields must be stripped under auto_redirect: $text", text.contains("routing_mark"))
    }

    @Test
    fun `ensurePrivateIpBypassRule stops before routing rules and does not jump past catch-all to trailing dns rule`() {
        val cfg = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [{ "type": "tun", "tag": "tun-in", "address": ["172.19.0.1/30"], "auto_route": true }],
              "outbounds": [
                { "type": "selector", "tag": "proxy", "outbounds": ["direct"] },
                { "type": "direct", "tag": "direct" }
              ],
              "route": {
                "rules": [
                  { "action": "sniff" },
                  { "protocol": "dns", "action": "hijack-dns" },
                  { "domain_suffix": ["example.com"], "outbound": "proxy" },
                  { "protocol": "dns", "outbound": "proxy" }
                ]
              }
            }
            """.trimIndent(),
        )
        val out = RuntimeTunInjector.inject(
            cfg,
            RuntimeTunParams(
                runMode = ServiceMode.ROOT_TUN,
                autoRedirect = true,
                bypassPrivateNetwork = true,
                myUid = 10350,
            ),
        )
        val rules = out["route"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
        val privateIdx = rules.indexOfFirst { it["ip_is_private"]?.jsonPrimitive?.booleanOrNull == true }
        val exampleIdx = rules.indexOfFirst { it["domain_suffix"] != null }
        assertTrue("ip_is_private must be placed before normal routing rules ($privateIdx < $exampleIdx)", privateIdx in 0 until exampleIdx)
    }

    @Test
    fun `VPN bypassPrivateNetwork ignores vpnAutoRedirectActive when tun auto_route is false`() {
        val cfg = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [{ "type": "tun", "tag": "tun-in", "address": ["172.19.0.1/30"], "auto_route": false }],
              "outbounds": [{ "type": "direct", "tag": "direct" }]
            }
            """.trimIndent(),
        )
        val out = RuntimeTunInjector.inject(
            cfg,
            RuntimeTunParams(
                runMode = ServiceMode.VPN,
                autoRedirect = true,
                vpnAutoRedirectActive = true,
                bypassPrivateNetwork = true,
            ),
        )
        val tun = out["inbounds"]!!.jsonArray[0].jsonObject
        val excludes = tun["route_exclude_address"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
        assertTrue("192.168.0.0/16 must be added to route_exclude_address when auto_route is false", "192.168.0.0/16" in excludes)
    }

    @Test
    fun `ROOT_TUN preserves uint32 UIDs above Int MAX_VALUE and handles slash-31 virtual DNS 853 and explicit dns_address`() {
        val cfg = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [{
                "type": "tun",
                "tag": "tun-in",
                "address": ["172.19.0.0/31"],
                "auto_route": true,
                "include_uid": [3000000000]
              }],
              "route": { "default_mark": "0x100000000", "rules": [] },
              "outbounds": [{ "type": "direct", "tag": "direct" }]
            }
            """.trimIndent(),
        )
        val out = RuntimeTunInjector.inject(
            cfg,
            RuntimeTunParams(
                runMode = ServiceMode.ROOT_TUN,
                autoRedirect = false,
                myUid = 10350,
            ),
        )
        val tun = out["inbounds"]!!.jsonArray[0].jsonObject
        val includeUids = tun["include_uid"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
        assertTrue("uint32 UID > Int.MAX_VALUE must be preserved", "3000000000" in includeUids)
        assertEquals(
            RuntimeTunInjector.DEFAULT_ROOT_TUN_MARK,
            out["route"]!!.jsonObject["default_mark"]!!.jsonPrimitive.int,
        )
        val rules = out["route"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
        val reject853 = rules.firstOrNull { it["action"]?.jsonPrimitive?.content == "reject" && it["port"]?.jsonPrimitive?.int == 853 }
        assertNotNull("/31 TUN prefix must inject virtual DNS TCP/853 reject rule", reject853)
        assertEquals(listOf("172.19.0.1/32"), reject853!!["ip_cidr"]!!.jsonArray.map { it.jsonPrimitive.content })

        // Explicit dns_address inside TUN subnet must NOT trigger virtual TUN TCP/853 reject.
        val cfgExplicit = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "inbounds": [{
                "type": "tun",
                "tag": "tun-in",
                "address": ["10.0.0.1/24"],
                "dns_address": ["10.0.0.53"],
                "auto_route": true
              }],
              "route": { "rules": [] },
              "outbounds": [{ "type": "direct", "tag": "direct" }]
            }
            """.trimIndent(),
        )
        val outExplicit = RuntimeTunInjector.inject(cfgExplicit, RuntimeTunParams(runMode = ServiceMode.VPN))
        val explicitRules = outExplicit["route"]?.jsonObject?.get("rules")?.jsonArray?.map { it.jsonObject }.orEmpty()
        assertFalse(
            "explicit dns_address must not trigger virtual TUN TCP/853 reject",
            explicitRules.any { it["action"]?.jsonPrimitive?.content == "reject" && it["port"]?.jsonPrimitive?.int == 853 },
        )
    }

    @Test
    fun `ROOT_TUN never puts lo in exclude_interface and strips FakeIPv6 when active TUN lacks IPv6`() {
        val cfg = YamlJsonCodec.parseConfigToJsonObject(
            """
            {
              "dns": {
                "servers": [
                  {
                    "tag": "fakeip",
                    "type": "fakeip",
                    "inet4_range": "198.18.0.0/15",
                    "inet6_range": "fc00::/18"
                  }
                ]
              },
              "inbounds": [
                {
                  "type": "tun",
                  "tag": "tun-in",
                  "address": ["172.19.0.1/30"],
                  "exclude_interface": ["lo", "rmnet0"]
                }
              ],
              "outbounds": [
                { "type": "direct", "tag": "direct" }
              ]
            }
            """.trimIndent(),
        )
        val outExclude = RuntimeTunInjector.inject(
            cfg,
            RuntimeTunParams(
                runMode = ServiceMode.ROOT_TUN,
                ipv6Enabled = true,
                autoRedirect = true,
                interfaceFilterMode = RuntimeTunParams.IFACE_FILTER_EXCLUDE,
                excludeInterfaces = listOf("lo", "wlan0"),
            ),
        )
        val tunExclude = outExclude["inbounds"]!!.jsonArray[0].jsonObject
        val excludeIfaces = tunExclude["exclude_interface"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
        assertFalse("lo must never remain in exclude_interface", "lo" in excludeIfaces)
        assertTrue("wlan0" in excludeIfaces)

        val fakeipServer = outExclude["dns"]!!.jsonObject["servers"]!!.jsonArray[0].jsonObject
        assertEquals("198.18.0.0/15", fakeipServer["inet4_range"]?.jsonPrimitive?.content)
        assertNull(
            "FakeIPv6 inet6_range must be stripped when active TUN inbound has no IPv6 address",
            fakeipServer["inet6_range"],
        )

        val outAll = RuntimeTunInjector.inject(
            cfg,
            RuntimeTunParams(
                runMode = ServiceMode.ROOT_TUN,
                ipv6Enabled = true,
                autoRedirect = true,
                interfaceFilterMode = RuntimeTunParams.IFACE_FILTER_ALL,
            ),
        )
        val tunAll = outAll["inbounds"]!!.jsonArray[0].jsonObject
        val allExcludeIfaces = tunAll["exclude_interface"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
        assertFalse("profile-provided lo must be filtered out of exclude_interface in ALL mode", "lo" in allExcludeIfaces)
        assertEquals(listOf("rmnet0"), allExcludeIfaces)
    }
}
