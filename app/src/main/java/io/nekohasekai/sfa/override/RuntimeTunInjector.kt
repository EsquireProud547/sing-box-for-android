package io.nekohasekai.sfa.override

import io.nekohasekai.sfa.bg.VpnPackagePolicy
import io.nekohasekai.sfa.constant.ServiceMode
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

data class RuntimeTunParams(
    val runMode: String = ServiceMode.VPN,
    val coreLogLevel: String = "",
    val interfaceName: String = "",
    val tunAddresses: List<String> = emptyList(),
    val mtu: Int = 0,
    val ipv6Enabled: Boolean = true,
    val strictRoute: Boolean = false,
    val bypassPrivateNetwork: Boolean = false,
    val dnsMode: String = "",
    val dnsAddresses: List<String> = emptyList(),
    val routeAddresses: List<String> = emptyList(),
    val routeExcludeAddresses: List<String> = emptyList(),
    val autoRedirect: Boolean = false,
    val vpnAutoRedirectActive: Boolean = false,
    val rootBypassDirect: Boolean = false,
    val multiQueue: Boolean = false,
    val overrideAndroidVpn: Boolean = false,
    val rootProcessPolicy: String = ROOT_POLICY_INCLUDE,
    val perAppEnabled: Boolean = false,
    val perAppMode: Int = PER_APP_EXCLUDE,
    val perAppPackages: Set<String> = emptySet(),
    val resolvedUids: List<Int> = emptyList(),
    val myUid: Int = -1,
    val myUserId: Int = 0,
    val myPackageName: String = "",
    val interfaceFilterMode: String = "",
    val sharedInterfaces: List<String> = emptyList(),
    val excludeInterfaces: List<String> = emptyList(),
    val macFilterMode: String = "",
    val includeMacAddresses: List<String> = emptyList(),
    val excludeMacAddresses: List<String> = emptyList(),
    val bypassPorts: List<String> = emptyList(),
    val loopbackAddresses: List<String> = emptyList(),
    val bypassRuleSetTags: List<String> = emptyList(),
    val routeRuleSetTags: List<String> = emptyList(),
    // P1 & P2 Network Performance Tuning
    val stack: String = "",
    val udpMapping: String = "",
    val udpFiltering: String = "",
    val udpTimeout: String = "",
    val udpNatMax: Int = 0,
    val appendHttpProxy: Boolean = false,
    val dnsOptimisticEnabled: Boolean = false,
    val dnsOptimisticTimeout: String = "3d",
    val cacheStoreDns: Boolean = false,
    val cacheStoreFakeIp: Boolean = false,
    val dnsReverseMapping: Boolean = false,
    val dnsClientSubnet: String = "",
    val dnsDisableCache: Boolean = false,
    val dnsStrategy: String = "",
    val dnsTimeout: String = "",
    val dnsCacheCapacity: Int = 0,
    val networkStrategy: String = "",
    val fallbackDelay: String = "",
    val findProcess: String = "",
    val sniffMode: String = "",
    val sniffTimeout: String = "",
    val tcpFastOpen: Boolean = false,
    val tcpMultiPath: Boolean = false,
    val udpFragment: Boolean = false,
    val connectTimeout: String = "",
    val tcpKeepAliveMode: String = "",
    // Explicit opt-in to add a default VPN TUN inbound when runMode is VPN and none exists.
    val ensureTunInbound: Boolean = false,
    // On-demand local loopback mixed inbound for ROOT_TUN (e.g. proxy-based subscription/override updates).
    val ensureLocalProxyInbound: Boolean = false,
) {
    /**
     * Whether any explicit non-default tuning option is set (for VPN / NORMAL compilation).
     * Used to skip JSON round-trip compilation entirely when everything is at defaults.
     * Per-app and autoRedirect are intentionally excluded because upstream libbox
     * OverrideOptions applies them natively on the VPN path.
     */
    fun hasNonDefaultTuning(): Boolean {
        val commonTuning = coreLogLevel.isNotBlank() ||
            dnsOptimisticEnabled ||
            cacheStoreDns ||
            cacheStoreFakeIp ||
            dnsReverseMapping ||
            dnsClientSubnet.isNotBlank() ||
            dnsDisableCache ||
            dnsStrategy.isNotBlank() ||
            dnsTimeout.isNotBlank() ||
            dnsCacheCapacity >= 1024 ||
            findProcess.isNotBlank() ||
            sniffMode.isNotBlank() ||
            sniffTimeout.isNotBlank() ||
            tcpFastOpen ||
            tcpMultiPath ||
            udpFragment ||
            connectTimeout.isNotBlank() ||
            tcpKeepAliveMode.isNotBlank()
        if (runMode == ServiceMode.NORMAL) {
            return commonTuning || networkStrategy.isNotBlank()
        }
        return commonTuning ||
            networkStrategy.isNotBlank() ||
            tunAddresses.any { it.isNotBlank() } ||
            mtu > 0 ||
            !ipv6Enabled ||
            strictRoute ||
            bypassPrivateNetwork ||
            dnsMode.isNotBlank() ||
            (dnsMode != "disabled" && dnsAddresses.any { it.isNotBlank() }) ||
            routeAddresses.any { it.isNotBlank() } ||
            routeExcludeAddresses.any { it.isNotBlank() } ||
            bypassPorts.any { it.isNotBlank() } ||
            stack.isNotBlank() ||
            udpMapping.isNotBlank() ||
            udpFiltering.isNotBlank() ||
            udpTimeout.isNotBlank() ||
            udpNatMax > 0 ||
            appendHttpProxy
    }

    companion object {
        const val PER_APP_EXCLUDE = 1
        const val PER_APP_INCLUDE = 2
        const val ROOT_POLICY_DEFAULT = "default"
        const val ROOT_POLICY_INCLUDE = "include"
        const val ROOT_POLICY_EXCLUDE = "exclude"
        const val IFACE_FILTER_ALL = "all"
        const val IFACE_FILTER_INCLUDE = "include"
        const val IFACE_FILTER_EXCLUDE = "exclude"
        const val MAC_FILTER_ALL = "all"
        const val MAC_FILTER_INCLUDE = "include"
        const val MAC_FILTER_EXCLUDE = "exclude"
        const val ALL_UID_EXCLUDE_RANGE = "0:4294967294"
    }
}

object RuntimeTunInjector {
    const val DEFAULT_ROOT_TUN_MARK = 0x04000000
    private const val ANDROID_RESERVED_MARK_MASK = 0xE31FFFFFL
    private const val DEFAULT_TUN_ADDRESS = "172.19.0.1/30"
    private const val DEFAULT_TUN_ADDRESS_V6 = "fdfe:dcba:9876::1/126"

    private val DIALER_OUTBOUND_TYPES = setOf(
        "direct",
        "socks",
        "http",
        "shadowsocks",
        "shadowsocksr",
        "vmess",
        "trojan",
        "naive",
        "hysteria",
        "shadowtls",
        "vless",
        "tuic",
        "hysteria2",
        "anytls",
        "ssh",
        "tor",
        "snell",
        "openvpn",
        "openconnect",
        "ikev2",
        "sstp",
        "masque",
        "tailcat",
    )

    // Direct outbounds configuring any of these fields alter routing, destination, interface
    // binding, or fragmentation and must NOT be converted to kernel-level `action: "bypass"`.
    private val NON_BYPASSABLE_DIRECT_KEYS = setOf(
        "detour",
        "override_address",
        "override_port",
        "bind_interface",
        "inet4_bind_address",
        "inet6_bind_address",
        "bind_address_no_port",
        "netns",
        "protect_path",
        "network_strategy",
        "network_type",
        "fallback_network_type",
        "fallback_delay",
        "domain_resolver",
        "domain_strategy",
        "tcp_fragment",
        "tls_fragment",
        "tls_record_fragment",
        "fragment",
        "fragment_fallback_delay",
    )

    // Route rules carrying any of these RawRouteOptionsActionOptions fields rely on userspace
    // handling (destination override, TLS fragment/spoof, UDP options, etc.) and must NOT be
    // converted to kernel-level `action: "bypass"`.
    private val NON_BYPASSABLE_RULE_KEYS = setOf(
        "override_address",
        "override_port",
        "network_strategy",
        "fallback_delay",
        "udp_disable_domain_unmapping",
        "udp_connect",
        "udp_timeout",
        "tls_fragment",
        "tls_record_fragment",
        "tls_fragment_fallback_delay",
        "tls_spoof",
        "tls_spoof_method",
    )

    // Loopback (127.0.0.0/8, ::1/128) and unspecified ::/128 are deliberately absent: Android
    // VpnService.Builder rejects them with IllegalArgumentException("Bad address"), and loopback
    // never enters TUN. Include RFC 1918/6598/3927, documentation, NAT64, and multicast ranges.
    private val privateIpv4Cidrs = listOf(
        "0.0.0.0/8",
        "10.0.0.0/8",
        "100.64.0.0/10",
        "169.254.0.0/16",
        "172.16.0.0/12",
        "192.0.0.0/24",
        "192.0.2.0/24",
        "192.168.0.0/16",
        "198.51.100.0/24",
        "203.0.113.0/24",
        "224.0.0.0/4",
        "240.0.0.0/4",
    )
    private val privateIpv6Cidrs = listOf(
        "100::/64",
        "2001:db8::/32",
        "fc00::/7",
        "fe80::/10",
        "ff00::/8",
    )

    private val NON_NARROWING_DNS_RULE_KEYS = setOf(
        "type",
        "mode",
        "action",
        "invert",
        "inbound",
        "network",
        "protocol",
        "port",
        "port_range",
        "rules",
        "outbound",
        "method",
        "no_drop",
        "sniffer",
        "timeout",
        "override_address",
        "override_port",
        "network_strategy",
        "fallback_delay",
        "udp_disable_domain_unmapping",
        "udp_connect",
        "udp_timeout",
        "tls_fragment",
        "tls_fragment_fallback_delay",
        "tls_record_fragment",
        "tls_spoof",
        "tls_spoof_method",
    )

    private val NON_NARROWING_PRIVATE_RULE_KEYS = setOf(
        "ip_is_private",
        "invert",
        "action",
        "outbound",
    )

    private val NON_NARROWING_PORT853_REJECT_KEYS = setOf(
        "action",
        "invert",
        "inbound",
        "network",
        "port",
        "port_range",
        "ip_cidr",
        "method",
        "no_drop",
    )

    data class DnsHijackCoverage(
        val hasRouteRules: Boolean,
        val hasUdp53Hijack: Boolean,
        val hasTcp53Hijack: Boolean,
    )

    fun inject(base: JsonObject, params: RuntimeTunParams): JsonObject {
        val root = LinkedHashMap<String, JsonElement>(base)
        val routeObj = LinkedHashMap<String, JsonElement>((root["route"] as? JsonObject) ?: emptyMap())
        var routeModified = root.containsKey("route")

        if (params.runMode == ServiceMode.NORMAL) {
            // ProxyService cannot open a TUN fd; strip any TUN inbounds. If stripping TUN leaves
            // no local proxy inbound on a TUN-only profile, inject a local mixed inbound so
            // proxy-only mode remains usable, while leaving inbound-less configs untouched.
            val existingInbounds = root["inbounds"] as? JsonArray
            if (existingInbounds != null) {
                val filtered = existingInbounds.filterNot {
                    ((it as? JsonObject)?.get("type") as? JsonPrimitive)?.contentOrNull == "tun"
                }.toMutableList()
                val strippedTun = filtered.size != existingInbounds.size
                if (strippedTun) {
                    val hasLocalProxy = filtered.any { elem ->
                        val obj = elem as? JsonObject ?: return@any false
                        val type = (obj["type"] as? JsonPrimitive)?.contentOrNull
                        type == "mixed" || type == "http" || type == "socks"
                    }
                    if (!hasLocalProxy) {
                        filtered.add(createLocalMixedInbound(filtered, root))
                    }
                    root["inbounds"] = JsonArray(filtered)
                }
            }
        } else {
            val inboundsList = (root["inbounds"] as? JsonArray)?.toMutableList() ?: mutableListOf()
            val tunIndex = inboundsList.indexOfFirst {
                ((it as? JsonObject)?.get("type") as? JsonPrimitive)?.contentOrNull == "tun"
            }

            val existingTun = if (tunIndex >= 0) {
                inboundsList[tunIndex].jsonObject
            } else {
                defaultTunInbound(params.ipv6Enabled, inboundsList)
            }

            val tunMap = LinkedHashMap<String, JsonElement>(existingTun)
            normalizeLegacyTunFields(tunMap)

            val cleanedAddresses = params.tunAddresses
                .map { it.trim() }
                .filter { it.isNotEmpty() && isValidTunAddress(it) }
                .distinct()
            if (cleanedAddresses.isNotEmpty()) {
                tunMap["address"] = JsonArray(cleanedAddresses.map { JsonPrimitive(it) })
            }

            if (params.mtu > 0) {
                tunMap["mtu"] = JsonPrimitive(params.mtu)
            }

            if (params.dnsMode in setOf("hijack", "native", "disabled")) {
                tunMap["dns_mode"] = JsonPrimitive(params.dnsMode)
            }

            if (params.dnsMode != "disabled") {
                val cleanedDnsAddresses = params.dnsAddresses
                    .map { it.trim() }
                    .filter { it.isNotEmpty() && isValidDnsAddress(it) }
                    .distinct()
                if (cleanedDnsAddresses.isNotEmpty()) {
                    tunMap["dns_address"] = JsonArray(cleanedDnsAddresses.map { JsonPrimitive(it) })
                }
            }

            val cleanedRouteAddresses = params.routeAddresses
                .map { it.trim() }
                .filter { it.isNotEmpty() && isValidRouteAddress(it) }
                .distinct()
            if (cleanedRouteAddresses.isNotEmpty()) {
                val mergedRoutes = (asStringList(tunMap["route_address"]) + cleanedRouteAddresses).distinct()
                tunMap["route_address"] = JsonArray(mergedRoutes.map { JsonPrimitive(it) })
            }

            val cleanedRouteExcludes = params.routeExcludeAddresses
                .map { it.trim() }
                .filter { it.isNotEmpty() && isValidRouteExcludeAddress(it) }
                .distinct()
            if (cleanedRouteExcludes.isNotEmpty()) {
                val mergedExcludes = (asStringList(tunMap["route_exclude_address"]) + cleanedRouteExcludes).distinct()
                tunMap["route_exclude_address"] = JsonArray(mergedExcludes.map { JsonPrimitive(it) })
            }

            when (params.stack) {
                // In sing-box 1.15+ (built without with_gvisor), omitting `stack` selects sing-tun's
                // native Go stack without deprecation warnings; also auto-migrate legacy saved gvisor/mixed.
                "go", "gvisor", "mixed" -> tunMap.remove("stack")
                "" -> {
                    val existingStack = (tunMap["stack"] as? JsonPrimitive)?.contentOrNull
                    if (existingStack == "gvisor" || existingStack == "mixed") {
                        tunMap.remove("stack")
                    }
                }
                else -> tunMap["stack"] = JsonPrimitive(params.stack)
            }
            if ((tunMap["stack"] as? JsonPrimitive)?.contentOrNull == "system" || params.runMode == ServiceMode.VPN) {
                // sing-box protocol/tun rejects multi_queue with stack: "system" and whenever
                // usePlatformInterface is true (Android VpnService mode).
                tunMap.remove("multi_queue")
            }

            if (params.udpMapping.isNotBlank()) {
                tunMap["udp_mapping"] = JsonPrimitive(params.udpMapping)
            }

            if (params.udpFiltering.isNotBlank()) {
                tunMap["udp_filtering"] = JsonPrimitive(params.udpFiltering)
            }

            if (params.udpTimeout.isNotBlank()) {
                tunMap["udp_timeout"] = JsonPrimitive(params.udpTimeout)
            }

            if (params.udpNatMax > 0) {
                tunMap["udp_nat_max"] = JsonPrimitive(params.udpNatMax)
            }

            if (!params.ipv6Enabled) {
                filterOutPrefixes(tunMap, "address") { it.contains(":") }
                filterOutPrefixes(tunMap, "dns_address") { it.contains(":") }
                filterOutPrefixes(tunMap, "loopback_address") { it.contains(":") }
                filterOutPrefixes(tunMap, "route_address") { it.contains(":") }
                filterOutPrefixes(tunMap, "route_exclude_address") { it.contains(":") }
            }
            // Loopback/unspecified interface & DNS addresses are rejected by Android VpnService.Builder
            // ("Bad address" / "Bad prefix"). For route_address / route_exclude_address, keep valid
            // network prefixes such as 0.0.0.0/0, 0.0.0.0/1, 0.0.0.0/8, ::/0, ::/1.
            filterOutPrefixes(tunMap, "address") { isInvalidInterfaceOrDnsAddress(it) }
            filterOutPrefixes(tunMap, "dns_address") { isInvalidInterfaceOrDnsAddress(it) }
            filterOutPrefixes(tunMap, "route_address") { isInvalidRouteAddress(it) }
            filterOutPrefixes(tunMap, "route_exclude_address") { isInvalidRouteExcludeAddress(it) }
            if (asStringList(tunMap["address"]).isEmpty()) {
                tunMap["address"] = JsonArray(listOf(JsonPrimitive(DEFAULT_TUN_ADDRESS)))
            }

            if (params.strictRoute) {
                tunMap["strict_route"] = JsonPrimitive(true)
            }

            if (params.bypassPrivateNetwork) {
                val vpnAutoRouteEnabled = (tunMap["auto_route"] as? JsonPrimitive)?.booleanOrNull == true
                val effectiveAutoRedirect =
                    (params.runMode == ServiceMode.ROOT_TUN && params.autoRedirect) ||
                        (params.runMode == ServiceMode.VPN && vpnAutoRouteEnabled && (params.autoRedirect || params.vpnAutoRedirectActive))
                if (effectiveAutoRedirect) {
                    // Under auto_redirect (Root TUN or VPN platform auto_redirect), sing-tun already
                    // bypasses local interface subnets after DNS hijack rules. Injecting broad private
                    // CIDRs (172.16.0.0/12, fc00::/7) into route_exclude_address conflicts with TUN
                    // subnets & auto_redirect DNS hijack. Use a rule-level ip_is_private bypass after
                    // sniff/hijack-dns instead (paired with a direct outbound so post-sniff userspace
                    // matchRule never skips it).
                    if (ensurePrivateIpBypassRule(root, routeObj, useKernelBypass = true)) {
                        routeModified = true
                    }
                } else {
                    val protectedRanges = collectProtectedPrivateRanges(
                        root = root,
                        tunMap = tunMap,
                        protectTunSubnets = params.runMode == ServiceMode.ROOT_TUN,
                    )
                    val existingExcludes = asStringList(tunMap["route_exclude_address"]).toMutableList()
                    var skippedCollidingPrivateCidr = false
                    val candidateCidrs = buildList {
                        addAll(privateIpv4Cidrs)
                        if (params.ipv6Enabled) addAll(privateIpv6Cidrs)
                    }
                    for (cidr in candidateCidrs) {
                        if (protectedRanges.any { cidrsOverlap(cidr, it) }) {
                            skippedCollidingPrivateCidr = true
                        } else if (cidr !in existingExcludes) {
                            existingExcludes.add(cidr)
                        }
                    }
                    if (existingExcludes.isNotEmpty()) {
                        tunMap["route_exclude_address"] = JsonArray(existingExcludes.map { JsonPrimitive(it) })
                    }
                    if (skippedCollidingPrivateCidr && ensurePrivateIpBypassRule(root, routeObj, useKernelBypass = false)) {
                        routeModified = true
                    }
                }
            }

            if (params.runMode == ServiceMode.VPN) {
                // Match upstream daemon OverrideOptions: AutoRedirect = override && AutoRoute.
                val autoRoute = (tunMap["auto_route"] as? JsonPrimitive)?.booleanOrNull ?: false
                tunMap["auto_redirect"] = JsonPrimitive(params.autoRedirect && autoRoute)
                // Never strip profile TUN fields (include_uid, exclude_interface, etc.) in VPN mode:
                // upstream libbox only overrides auto_redirect and package lists via OverrideOptions.
                if (params.perAppEnabled) {
                    val pkgs = params.perAppPackages
                        .mapNotNull { VpnPackagePolicy.normalize(it, params.myUserId) }
                        .toSet()
                    // Match upstream OverrideOptions append semantics: preserve package lists
                    // already present in the profile instead of replacing them.
                    if (params.perAppMode == RuntimeTunParams.PER_APP_INCLUDE) {
                        val merged = if (params.myPackageName.isNotBlank()) {
                            asStringList(tunMap["include_package"]) + pkgs + params.myPackageName
                        } else {
                            asStringList(tunMap["include_package"]) + pkgs
                        }
                        tunMap["include_package"] = JsonArray(merged.distinct().sorted().map { JsonPrimitive(it) })
                    } else {
                        val baseExclude = asStringList(tunMap["exclude_package"])
                        val excludeList = if (params.myPackageName.isNotBlank()) {
                            baseExclude + (pkgs - params.myPackageName)
                        } else {
                            baseExclude + pkgs
                        }
                        tunMap["exclude_package"] = JsonArray(excludeList.distinct().sorted().map { JsonPrimitive(it) })
                    }
                }
                if (params.appendHttpProxy && (tunIndex >= 0 || params.ensureTunInbound)) {
                    injectVpnHttpProxy(tunMap, inboundsList, root)
                }
            } else if (params.runMode == ServiceMode.ROOT_TUN) {
                val cleanedIfaceName = params.interfaceName.trim()
                if (cleanedIfaceName.isNotEmpty() && isValidInterfaceName(cleanedIfaceName)) {
                    tunMap["interface_name"] = JsonPrimitive(cleanedIfaceName)
                }
                tunMap["auto_route"] = JsonPrimitive(true)
                tunMap["auto_redirect"] = JsonPrimitive(params.autoRedirect)
                val effectiveStack = (tunMap["stack"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                if (params.multiQueue && (effectiveStack.isEmpty() || effectiveStack == "go")) {
                    tunMap["multi_queue"] = JsonPrimitive(true)
                } else if (effectiveStack == "system") {
                    tunMap.remove("multi_queue")
                }
                tunMap.remove("platform")
                tunMap.remove("include_package")
                tunMap.remove("exclude_package")

                val uids = params.resolvedUids.distinct()
                val rootPolicy = when (params.rootProcessPolicy) {
                    RuntimeTunParams.ROOT_POLICY_DEFAULT,
                    RuntimeTunParams.ROOT_POLICY_INCLUDE,
                    RuntimeTunParams.ROOT_POLICY_EXCLUDE,
                    -> params.rootProcessPolicy
                    else -> RuntimeTunParams.ROOT_POLICY_INCLUDE
                }
                applyRootUidPolicy(tunMap, params, uids, rootPolicy)

                val effectiveIfaceMode = when (params.interfaceFilterMode) {
                    RuntimeTunParams.IFACE_FILTER_ALL,
                    RuntimeTunParams.IFACE_FILTER_INCLUDE,
                    RuntimeTunParams.IFACE_FILTER_EXCLUDE,
                    -> params.interfaceFilterMode
                    else -> if (params.sharedInterfaces.any { it.isNotBlank() }) {
                        RuntimeTunParams.IFACE_FILTER_INCLUDE
                    } else {
                        RuntimeTunParams.IFACE_FILTER_ALL
                    }
                }
                when (effectiveIfaceMode) {
                    RuntimeTunParams.IFACE_FILTER_INCLUDE -> {
                        val cleanedSharedIfaces = params.sharedInterfaces
                            .map { it.trim() }
                            .filter { it.isNotEmpty() && isValidInterfaceName(it) }
                        // Always keep "lo" in include_interface even when sharedInterfaces is empty:
                        // in sing-tun (redirect_linux.go / tun_linux.go), omitting include_interface
                        // degrades to capturing every forwarded/hotspot ingress interface, whereas
                        // ["lo"] preserves local OUTPUT capture while blocking all forwarded ingress.
                        val existingIfaces = asStringList(tunMap["include_interface"])
                            .filter { isValidInterfaceName(it) }
                        val ifaces = (listOf("lo") + existingIfaces + cleanedSharedIfaces).distinct()
                        tunMap["include_interface"] = JsonArray(ifaces.map { JsonPrimitive(it) })
                        tunMap.remove("exclude_interface")
                    }
                    RuntimeTunParams.IFACE_FILTER_EXCLUDE -> {
                        val cleanedExcludeIfaces = params.excludeInterfaces
                            .map { it.trim() }
                            .filter { it.isNotEmpty() && it != "lo" && isValidInterfaceName(it) }
                        if (cleanedExcludeIfaces.isNotEmpty()) {
                            val existingExcludes = asStringList(tunMap["exclude_interface"])
                                .filter { it != "lo" && isValidInterfaceName(it) }
                            val ifaces = (existingExcludes + cleanedExcludeIfaces).distinct()
                            tunMap["exclude_interface"] = JsonArray(ifaces.map { JsonPrimitive(it) })
                            tunMap.remove("include_interface")
                        }
                    }
                    else -> {
                        // Even when using profile-defined interface filters under ROOT_TUN, never
                        // allow excluding "lo" or omitting "lo" from non-empty include_interface:
                        // sing-tun skips ALL OUTPUT hijack chains when "lo" is excluded.
                        val existingInc = asStringList(tunMap["include_interface"])
                            .filter { isValidInterfaceName(it) }
                        if (existingInc.isNotEmpty() && "lo" !in existingInc) {
                            tunMap["include_interface"] = JsonArray((listOf("lo") + existingInc).distinct().map { JsonPrimitive(it) })
                        }
                        val existingExc = asStringList(tunMap["exclude_interface"])
                        if ("lo" in existingExc) {
                            val filteredExc = existingExc.filter { it != "lo" && isValidInterfaceName(it) }
                            if (filteredExc.isNotEmpty()) {
                                tunMap["exclude_interface"] = JsonArray(filteredExc.map { JsonPrimitive(it) })
                            } else {
                                tunMap.remove("exclude_interface")
                            }
                        }
                    }
                }

                // Downstream MAC filtering & custom loopback redirect addresses apply in sing-tun
                // auto_redirect iptables PREROUTING/OUTPUT rules.
                if (params.autoRedirect) {
                    val effectiveMacMode = when (params.macFilterMode) {
                        RuntimeTunParams.MAC_FILTER_ALL,
                        RuntimeTunParams.MAC_FILTER_INCLUDE,
                        RuntimeTunParams.MAC_FILTER_EXCLUDE,
                        -> params.macFilterMode
                        else -> RuntimeTunParams.MAC_FILTER_ALL
                    }
                    when (effectiveMacMode) {
                        RuntimeTunParams.MAC_FILTER_INCLUDE -> {
                            val cleanedMacs = params.includeMacAddresses
                                .mapNotNull(::normalizeMacAddress)
                                .distinct()
                            if (cleanedMacs.isNotEmpty()) {
                                val existingMacs = asStringList(tunMap["include_mac_address"])
                                    .mapNotNull(::normalizeMacAddress)
                                val merged = (existingMacs + cleanedMacs).distinct()
                                tunMap["include_mac_address"] = JsonArray(merged.map { JsonPrimitive(it) })
                                tunMap.remove("exclude_mac_address")
                            }
                        }
                        RuntimeTunParams.MAC_FILTER_EXCLUDE -> {
                            val cleanedMacs = params.excludeMacAddresses
                                .mapNotNull(::normalizeMacAddress)
                                .distinct()
                            if (cleanedMacs.isNotEmpty()) {
                                val existingMacs = asStringList(tunMap["exclude_mac_address"])
                                    .mapNotNull(::normalizeMacAddress)
                                val merged = (existingMacs + cleanedMacs).distinct()
                                tunMap["exclude_mac_address"] = JsonArray(merged.map { JsonPrimitive(it) })
                                tunMap.remove("include_mac_address")
                            }
                        }
                    }

                    val cleanedLoopbacks = params.loopbackAddresses
                        .map { it.trim() }
                        .filter { it.isNotEmpty() && isValidLoopbackAddress(it) && (params.ipv6Enabled || !it.contains(':')) }
                        .distinct()
                    if (cleanedLoopbacks.isNotEmpty()) {
                        tunMap["loopback_address"] = JsonArray(cleanedLoopbacks.map { JsonPrimitive(it) })
                    }
                }

                if (params.bypassRuleSetTags.isNotEmpty() || params.routeRuleSetTags.isNotEmpty()) {
                    val definedRuleSets = (routeObj["rule_set"] as? JsonArray)
                        ?.flatMap { asStringList((it as? JsonObject)?.get("tag")) }
                        ?.toSet() ?: emptySet()
                    if (params.bypassRuleSetTags.isNotEmpty()) {
                        val validBypassTags = params.bypassRuleSetTags.filter { it in definedRuleSets }.distinct()
                        if (validBypassTags.isNotEmpty()) {
                            val existingExcludeSets = asStringList(tunMap["route_exclude_address_set"])
                            val mergedExcludeSets = (existingExcludeSets + validBypassTags).distinct()
                            tunMap["route_exclude_address_set"] = JsonArray(mergedExcludeSets.map { JsonPrimitive(it) })
                        }
                    }
                    if (params.routeRuleSetTags.isNotEmpty()) {
                        val validRouteTags = params.routeRuleSetTags.filter { it in definedRuleSets }.distinct()
                        if (validRouteTags.isNotEmpty()) {
                            val existingRouteSets = asStringList(tunMap["route_address_set"])
                            val mergedRouteSets = (existingRouteSets + validRouteTags).distinct()
                            tunMap["route_address_set"] = JsonArray(mergedRouteSets.map { JsonPrimitive(it) })
                        }
                    }
                }

                routeObj["auto_detect_interface"] = JsonPrimitive(true)
                if (params.autoRedirect) {
                    // sing-box v1.15 forbids route.default_mark and any DialerOptions.routing_mark when tun.auto_redirect is enabled.
                    routeObj.remove("default_mark")
                } else {
                    // Keep Kotlin and root daemon mark semantics aligned: null, empty, or 0 falls back
                    // to DEFAULT_ROOT_TUN_MARK (Go parseOptionalMark treats null/0 as unset).
                    val currentMark = (routeObj["default_mark"] as? JsonPrimitive)?.contentOrNull
                    val parsedMark = currentMark?.trim()?.let { raw ->
                        when {
                            raw.startsWith("0x", ignoreCase = true) -> raw.substring(2).toLongOrNull(16)
                            else -> raw.toLongOrNull()
                        }
                    }
                    if (
                        !routeObj.containsKey("default_mark") ||
                        parsedMark == null ||
                        parsedMark !in 1L..0xFFFF_FFFFL ||
                        (parsedMark and ANDROID_RESERVED_MARK_MASK) != 0L
                    ) {
                        routeObj["default_mark"] = JsonPrimitive(DEFAULT_ROOT_TUN_MARK)
                    }
                }
                if (params.overrideAndroidVpn) {
                    routeObj["override_android_vpn"] = JsonPrimitive(true)
                }
                if (params.autoRedirect && params.rootBypassDirect) {
                    applyRootBypassDirect(root, routeObj)
                }
                if (params.ensureLocalProxyInbound && !hasUnauthenticatedLocalProxyInbound(inboundsList)) {
                    inboundsList.add(createLocalMixedInbound(inboundsList, root))
                }
                routeModified = true
            }

            val updatedTun = JsonObject(tunMap)
            val hasEffectiveTun = tunIndex >= 0 || params.runMode == ServiceMode.ROOT_TUN || params.ensureTunInbound
            val injectedNewTun = tunIndex < 0 && (params.runMode == ServiceMode.ROOT_TUN || params.ensureTunInbound)
            if (tunIndex >= 0) {
                inboundsList[tunIndex] = updatedTun
                root["inbounds"] = JsonArray(inboundsList)
            } else if (injectedNewTun) {
                // ROOT_TUN always needs a TUN; VPN injects one only when explicitly requested
                // (user selected VPN Service on a profile without a tun inbound).
                inboundsList.add(0, updatedTun)
                root["inbounds"] = JsonArray(inboundsList)
            }

            if (hasEffectiveTun && params.bypassPorts.isNotEmpty()) {
                val useKernelBypass = params.runMode == ServiceMode.ROOT_TUN && params.autoRedirect
                if (ensurePortBypassRule(root, routeObj, params.bypassPorts, useKernelBypass)) {
                    routeModified = true
                }
            }

            // Fast-reject Android Opportunistic Private DNS (TCP/853) directed at the virtual TUN
            // DNS IP(s) inside the TUN subnet: in sing-box 1.15 protocol/tun/inbound.go, TCP
            // connections to dnsHijackAddress are stamped Protocol="dns" regardless of port for
            // both dns_mode="hijack" and dns_mode="native" when dns_address is unset, so a TLS
            // ClientHello on port 853 would otherwise hang inside the plaintext DNS parser.
            if (hasEffectiveTun) {
                val rawDnsMode = (tunMap["dns_mode"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                val tunAutoRoute = (tunMap["auto_route"] as? JsonPrimitive)?.booleanOrNull == true ||
                    (tunMap["auto_redirect"] as? JsonPrimitive)?.booleanOrNull == true
                val effectiveDnsMode = rawDnsMode.ifBlank { if (tunAutoRoute) "hijack" else "disabled" }
                if (effectiveDnsMode == "hijack" || effectiveDnsMode == "native") {
                    if (injectedNewTun && ensureInjectedTunDnsHijackRule(root, routeObj, tunMap, params.sniffMode)) {
                        routeModified = true
                    }
                    val virtualTunDns = resolveVirtualTunDnsAddresses(tunMap)
                    val tunTag = (tunMap["tag"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    if (virtualTunDns.isNotEmpty() && ensurePrivateDnsPort853RejectRule(routeObj, virtualTunDns, tunTag)) {
                        routeModified = true
                    }
                }
            }
        }

        // Network strategy (supported in VPN & NORMAL where libbox PlatformInterface is registered;
        // ignored in ROOT_TUN which runs without PlatformInterface).
        if (params.runMode != ServiceMode.ROOT_TUN && params.networkStrategy.isNotBlank()) {
            routeObj["default_network_strategy"] = JsonPrimitive(params.networkStrategy)
            routeObj["auto_detect_interface"] = JsonPrimitive(true)
            routeObj.remove("default_interface")
            if (params.networkStrategy == "fallback" && params.fallbackDelay.isNotBlank()) {
                routeObj["default_fallback_delay"] = JsonPrimitive(params.fallbackDelay)
            } else {
                routeObj.remove("default_fallback_delay")
            }
            routeModified = true
        }

        // Route find_process & sniff (applied across all modes including NORMAL when explicitly tuned)
        when (params.findProcess) {
            "enabled" -> {
                routeObj["find_process"] = JsonPrimitive(true)
                routeModified = true
            }
            "disabled" -> {
                routeObj["find_process"] = JsonPrimitive(false)
                routeModified = true
            }
        }
        if (applySniffOptions(routeObj, params.sniffMode, params.sniffTimeout)) {
            routeModified = true
        }

        if (routeModified) {
            root["route"] = JsonObject(routeObj)
        }

        // Core log level override (applies across VPN, ROOT_TUN, NORMAL)
        applyLogOptions(root, params.coreLogLevel)

        // DNS tuning
        applyDnsOptions(root, params)

        // Experimental cache_file persistence (store_dns / store_fakeip)
        if (params.cacheStoreDns || params.cacheStoreFakeIp) {
            val expObj = LinkedHashMap<String, JsonElement>((root["experimental"] as? JsonObject) ?: emptyMap())
            val cacheObj = LinkedHashMap<String, JsonElement>((expObj["cache_file"] as? JsonObject) ?: emptyMap())
            cacheObj["enabled"] = JsonPrimitive(true)
            if (params.cacheStoreDns) {
                cacheObj["store_dns"] = JsonPrimitive(true)
            }
            if (params.cacheStoreFakeIp) {
                cacheObj["store_fakeip"] = JsonPrimitive(true)
            }
            expObj["cache_file"] = JsonObject(cacheObj)
            root["experimental"] = JsonObject(expObj)
        }

        // Global outbound dialer options
        applyDialerOptions(root, params)

        if (params.runMode == ServiceMode.ROOT_TUN && params.autoRedirect) {
            stripRoutingMarks(root)
        }

        return JsonObject(root)
    }

    private fun createLocalMixedInbound(
        existingInbounds: List<JsonElement>,
        root: Map<String, JsonElement> = emptyMap(),
    ): JsonObject {
        val usedPorts = existingInbounds.mapNotNull { elem ->
            ((elem as? JsonObject)?.get("listen_port") as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
        }.toMutableSet()
        extractExternalControllerPort(root)?.let(usedPorts::add)
        val usedTags = existingInbounds.mapNotNull { elem ->
            ((elem as? JsonObject)?.get("tag") as? JsonPrimitive)?.contentOrNull
        }.toSet()
        var candidate = 2080
        while (candidate in usedPorts) {
            candidate++
        }
        var tagCandidate = "narabox-mixed-in"
        if (tagCandidate in usedTags) {
            var idx = 2
            while ("narabox-mixed-in-$idx" in usedTags) idx++
            tagCandidate = "narabox-mixed-in-$idx"
        }
        return JsonObject(
            mapOf(
                "type" to JsonPrimitive("mixed"),
                "tag" to JsonPrimitive(tagCandidate),
                "listen" to JsonPrimitive("127.0.0.1"),
                "listen_port" to JsonPrimitive(candidate),
            ),
        )
    }

    private fun extractExternalControllerPort(root: Map<String, JsonElement>): Int? {
        val expObj = root["experimental"] as? JsonObject ?: return null
        val clashApi = expObj["clash_api"] as? JsonObject ?: return null
        val controller = (clashApi["external_controller"] as? JsonPrimitive)?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() } ?: return null
        val colonIdx = controller.lastIndexOf(':')
        if (colonIdx < 0 || colonIdx == controller.lastIndex) return null
        return controller.substring(colonIdx + 1).toIntOrNull()?.takeIf { it in 1..65535 }
    }

    private fun applyRootUidPolicy(
        tunMap: LinkedHashMap<String, JsonElement>,
        params: RuntimeTunParams,
        uids: List<Int>,
        rootPolicy: String,
    ) {
        if (params.perAppEnabled) {
            // Remove stale UID range / Android user filters from the profile so app per-app
            // selection is the single source of truth in ROOT_TUN mode.
            tunMap.remove("include_uid_range")
            tunMap.remove("exclude_uid_range")
            tunMap.remove("include_android_user")
            if (params.perAppMode == RuntimeTunParams.PER_APP_INCLUDE) {
                val baseInclude = when (rootPolicy) {
                    // Include root (0) and Android tether dnsmasq (1052) when taking over root.
                    RuntimeTunParams.ROOT_POLICY_INCLUDE -> uids + 0 + 1052
                    RuntimeTunParams.ROOT_POLICY_EXCLUDE -> uids.filter { it != 0 }
                    else -> uids
                }
                val includeUids = baseInclude
                    .filter { it != params.myUid }
                    .distinct()
                    .sorted()
                val excludeUids = buildList {
                    if (rootPolicy == RuntimeTunParams.ROOT_POLICY_EXCLUDE) add(0)
                    if (params.myUid >= 0) add(params.myUid)
                }.distinct().sorted()
                if (includeUids.isEmpty()) {
                    // Empty include_uid means "proxy all UIDs" in sing-tun; block all valid UIDs
                    // explicitly so an empty whitelist does not silently hijack everything.
                    tunMap.remove("include_uid")
                    tunMap["exclude_uid_range"] = JsonArray(listOf(JsonPrimitive(RuntimeTunParams.ALL_UID_EXCLUDE_RANGE)))
                    tunMap.remove("exclude_uid")
                } else {
                    tunMap["include_uid"] = JsonArray(includeUids.map { JsonPrimitive(it) })
                    if (excludeUids.isNotEmpty()) {
                        tunMap["exclude_uid"] = JsonArray(excludeUids.map { JsonPrimitive(it) })
                    } else {
                        tunMap.remove("exclude_uid")
                    }
                }
            } else {
                val excludeUids = buildList {
                    addAll(uids)
                    if (params.myUid >= 0) add(params.myUid)
                    if (rootPolicy == RuntimeTunParams.ROOT_POLICY_EXCLUDE) add(0)
                }.let { list ->
                    if (rootPolicy == RuntimeTunParams.ROOT_POLICY_INCLUDE && params.myUid != 0) {
                        list.filter { it != 0 }
                    } else {
                        list
                    }
                }.distinct().sorted()
                if (excludeUids.isNotEmpty()) {
                    tunMap["exclude_uid"] = JsonArray(excludeUids.map { JsonPrimitive(it) })
                } else {
                    tunMap.remove("exclude_uid")
                }
                tunMap.remove("include_uid")
            }
            return
        }

        // Per-app disabled: preserve profile UID filters while ensuring myUid is excluded
        // and applying explicit rootProcessPolicy overrides with full interval normalization.
        val existingInclude = asLongList(tunMap["include_uid"]).filter { it in 0L..0xFFFF_FFFFL }
        val existingIncludeRanges = asStringList(tunMap["include_uid_range"])
        val existingExclude = asLongList(tunMap["exclude_uid"]).filter { it in 0L..0xFFFF_FFFFL }
        val existingExcludeRanges = asStringList(tunMap["exclude_uid_range"])
        val hadIncludeFilter = existingInclude.isNotEmpty() || existingIncludeRanges.isNotEmpty()

        val includeUidsWork = existingInclude.toMutableList()
        var includeRangesWork = existingIncludeRanges.toList()
        val excludeUidsWork = existingExclude.toMutableList()
        var excludeRangesWork = existingExcludeRanges.toList()
        if (params.myUid >= 0) {
            excludeUidsWork.add(params.myUid.toLong())
        }

        when (rootPolicy) {
            RuntimeTunParams.ROOT_POLICY_INCLUDE -> {
                if (params.myUid != 0) {
                    val (normExUids, normExRanges) = stripUidFromIntervals(
                        targetUid = 0L,
                        uids = excludeUidsWork,
                        ranges = excludeRangesWork,
                    )
                    excludeUidsWork.clear()
                    excludeUidsWork.addAll(normExUids)
                    excludeRangesWork = normExRanges
                }
                if (hadIncludeFilter && params.myUid != 0) {
                    includeUidsWork.add(0L)
                }
                // If profile specifies include_android_user without user 0, include user 0 so
                // UID 0 (root / netd) is not silently excluded by user-space filtering.
                val existingUsers = asIntList(tunMap["include_android_user"])
                if (existingUsers.isNotEmpty() && 0 !in existingUsers) {
                    tunMap["include_android_user"] = JsonArray((listOf(0) + existingUsers).distinct().sorted().map { JsonPrimitive(it) })
                }
            }
            RuntimeTunParams.ROOT_POLICY_EXCLUDE -> {
                excludeUidsWork.add(0L)
                if (hadIncludeFilter) {
                    val (normIncUids, normIncRanges) = stripUidFromIntervals(
                        targetUid = 0L,
                        uids = includeUidsWork,
                        ranges = includeRangesWork,
                    )
                    includeUidsWork.clear()
                    includeUidsWork.addAll(normIncUids)
                    includeRangesWork = normIncRanges
                }
            }
        }

        val (finalIncUids, finalIncRanges) = normalizeUidIntervals(includeUidsWork, includeRangesWork)
        val (finalExUids, finalExRanges) = normalizeUidIntervals(excludeUidsWork, excludeRangesWork)

        if (hadIncludeFilter && finalIncUids.isEmpty() && finalIncRanges.isEmpty()) {
            // Stripping UID 0 emptied a profile's include filter; keep blocking all valid UIDs
            // so sing-tun does not treat empty include as "capture every UID".
            tunMap.remove("include_uid")
            tunMap.remove("include_uid_range")
            val mergedAllEx = normalizeUidIntervals(
                finalExUids,
                finalExRanges + RuntimeTunParams.ALL_UID_EXCLUDE_RANGE,
            )
            writeUidFilterFields(tunMap, "exclude_uid", "exclude_uid_range", mergedAllEx.first, mergedAllEx.second)
        } else {
            writeUidFilterFields(tunMap, "include_uid", "include_uid_range", finalIncUids, finalIncRanges)
            writeUidFilterFields(tunMap, "exclude_uid", "exclude_uid_range", finalExUids, finalExRanges)
        }
    }

    private fun writeUidFilterFields(
        tunMap: LinkedHashMap<String, JsonElement>,
        uidKey: String,
        rangeKey: String,
        uids: List<Long>,
        ranges: List<String>,
    ) {
        if (uids.isNotEmpty()) {
            tunMap[uidKey] = JsonArray(uids.map { JsonPrimitive(it) })
        } else if (tunMap.containsKey(uidKey)) {
            tunMap.remove(uidKey)
        }
        if (ranges.isNotEmpty()) {
            tunMap[rangeKey] = JsonArray(ranges.map { JsonPrimitive(it) })
        } else if (tunMap.containsKey(rangeKey)) {
            tunMap.remove(rangeKey)
        }
    }

    private data class UidInterval(val start: Long, val end: Long)

    private fun parseUidIntervalToken(raw: String): UidInterval? {
        val colonIdx = raw.indexOf(':')
        if (colonIdx <= 0 || colonIdx == raw.lastIndex) return null
        val start = parseUint32Literal(raw.substring(0, colonIdx)) ?: return null
        val end = parseUint32Literal(raw.substring(colonIdx + 1)) ?: return null
        if (start > end) return null
        return UidInterval(start, end)
    }

    private fun parseUint32Literal(raw: String): Long? {
        val s = raw.trim()
        if (s.isEmpty()) return null
        val parsed = if (s.startsWith("0x", ignoreCase = true)) {
            s.substring(2).toLongOrNull(16)
        } else {
            s.toLongOrNull(10)
        } ?: return null
        return parsed.takeIf { it in 0L..0xFFFF_FFFFL }
    }

    /**
     * Sorts and merges single UIDs and `start:end` ranges using 64-bit bounds to avoid uint32
     * overflow, returning minimal single UIDs and disjoint ranges.
     */
    internal fun normalizeUidIntervals(
        uids: List<Long>,
        ranges: List<String>,
    ): Pair<List<Long>, List<String>> {
        val intervals = ArrayList<UidInterval>(uids.size + ranges.size)
        for (uid in uids) {
            if (uid in 0L..0xFFFF_FFFFL) {
                intervals.add(UidInterval(uid, uid))
            }
        }
        val unparsedRanges = mutableListOf<String>()
        for (raw in ranges) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) continue
            val parsed = parseUidIntervalToken(trimmed)
            if (parsed != null) {
                intervals.add(parsed)
            } else {
                unparsedRanges.add(trimmed)
            }
        }
        if (intervals.isEmpty()) {
            return emptyList<Long>() to unparsedRanges.distinct()
        }
        intervals.sortWith(compareBy<UidInterval>({ it.start }, { it.end }))
        val merged = ArrayList<UidInterval>(intervals.size)
        for (curr in intervals) {
            if (merged.isEmpty() || curr.start > merged.last().end + 1L) {
                merged.add(curr)
            } else if (curr.end > merged.last().end) {
                merged[merged.lastIndex] = merged.last().copy(end = curr.end)
            }
        }
        val outUids = ArrayList<Long>()
        val outRanges = ArrayList<String>()
        for (iv in merged) {
            if (iv.start == iv.end) {
                outUids.add(iv.start)
            } else {
                outRanges.add("${iv.start}:${iv.end}")
            }
        }
        outRanges.addAll(unparsedRanges.distinct())
        return outUids to outRanges
    }

    /**
     * Removes a single [targetUid] from UID lists and splits any interval containing it
     * (e.g. removing UID 0 from `0:999` yields `1:999`, or removing 0 from `0:1` yields single UID 1).
     */
    internal fun stripUidFromIntervals(
        targetUid: Long,
        uids: List<Long>,
        ranges: List<String>,
    ): Pair<List<Long>, List<String>> {
        val (normUids, normRanges) = normalizeUidIntervals(uids, ranges)
        val outUids = normUids.filterTo(ArrayList()) { it != targetUid }
        val outRanges = ArrayList<String>()
        for (raw in normRanges) {
            val iv = parseUidIntervalToken(raw)
            if (iv == null || targetUid !in iv.start..iv.end) {
                outRanges.add(raw)
                continue
            }
            if (iv.start < targetUid) {
                val leftEnd = targetUid - 1L
                if (iv.start == leftEnd) outUids.add(iv.start) else outRanges.add("${iv.start}:$leftEnd")
            }
            if (iv.end > targetUid) {
                val rightStart = targetUid + 1L
                if (rightStart == iv.end) outUids.add(iv.end) else outRanges.add("$rightStart:${iv.end}")
            }
        }
        return normalizeUidIntervals(outUids, outRanges)
    }

    /**
     * Strictly parses numeric IPv4/IPv6 literals into 4- or 16-byte arrays without ever invoking
     * DNS resolution (safe on Android Main thread) and rejects leading zeros in IPv4 octets.
     */
    private fun parseIpv4Bytes(raw: String): ByteArray? {
        val parts = raw.split('.')
        if (parts.size != 4) return null
        val out = ByteArray(4)
        for (i in 0..3) {
            val part = parts[i]
            if (part.isEmpty() || part.length > 3 || !part.all { it in '0'..'9' }) return null
            if (part.length > 1 && part[0] == '0') return null
            val num = part.toIntOrNull() ?: return null
            if (num !in 0..255) return null
            out[i] = num.toByte()
        }
        return out
    }

    private fun parseIpv6Bytes(raw: String): ByteArray? {
        if (raw.isEmpty() || !raw.contains(':')) return null
        val doubleColonIdx = raw.indexOf("::")
        if (doubleColonIdx >= 0 && raw.indexOf("::", doubleColonIdx + 2) >= 0) return null

        val headStr = if (doubleColonIdx >= 0) raw.substring(0, doubleColonIdx) else raw
        val tailStr = if (doubleColonIdx >= 0) raw.substring(doubleColonIdx + 2) else ""
        val headParts = if (headStr.isEmpty()) emptyList() else headStr.split(':')
        val tailParts = if (tailStr.isEmpty()) emptyList() else tailStr.split(':')

        fun parseGroupList(parts: List<String>, allowTrailingIpv4: Boolean): List<Int>? {
            val groups = ArrayList<Int>(parts.size + 1)
            for (i in parts.indices) {
                val part = parts[i]
                if (part.contains('.')) {
                    if (!allowTrailingIpv4 || i != parts.lastIndex) return null
                    val v4 = parseIpv4Bytes(part) ?: return null
                    groups.add(((v4[0].toInt() and 0xFF) shl 8) or (v4[1].toInt() and 0xFF))
                    groups.add(((v4[2].toInt() and 0xFF) shl 8) or (v4[3].toInt() and 0xFF))
                } else {
                    if (part.isEmpty() || part.length > 4) return null
                    if (!part.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
                    groups.add(part.toInt(16))
                }
            }
            return groups
        }

        val headGroups = parseGroupList(headParts, allowTrailingIpv4 = doubleColonIdx < 0) ?: return null
        val tailGroups = if (doubleColonIdx >= 0) {
            parseGroupList(tailParts, allowTrailingIpv4 = true) ?: return null
        } else {
            emptyList()
        }
        val missing = 8 - headGroups.size - tailGroups.size
        if (doubleColonIdx >= 0) {
            if (missing < 1) return null
        } else {
            if (missing != 0) return null
        }
        val allGroups = IntArray(8)
        var pos = 0
        for (g in headGroups) allGroups[pos++] = g
        if (doubleColonIdx >= 0) pos += missing
        for (g in tailGroups) allGroups[pos++] = g
        val out = ByteArray(16)
        for (i in 0..7) {
            out[i * 2] = ((allGroups[i] ushr 8) and 0xFF).toByte()
            out[i * 2 + 1] = (allGroups[i] and 0xFF).toByte()
        }
        return out
    }

    private fun parseNumericIpBytes(raw: String): ByteArray? {
        val text = raw.trim()
        if (text.isEmpty() || text.contains('/') || text.any { it.isWhitespace() }) return null
        return if (text.contains(':')) parseIpv6Bytes(text) else parseIpv4Bytes(text)
    }

    private fun isMappedIpv4(bytes: ByteArray): Boolean {
        if (bytes.size != 16) return false
        for (i in 0..9) {
            if (bytes[i] != 0.toByte()) return false
        }
        return bytes[10] == 0xFF.toByte() && bytes[11] == 0xFF.toByte()
    }

    private fun isLoopbackBytes(bytes: ByteArray): Boolean = when {
        bytes.size == 4 -> (bytes[0].toInt() and 0xFF) == 127
        bytes.size == 16 && isMappedIpv4(bytes) -> (bytes[12].toInt() and 0xFF) == 127
        bytes.size == 16 -> {
            (0..14).all { bytes[it] == 0.toByte() } && bytes[15] == 1.toByte()
        }
        else -> false
    }

    private fun isUnspecifiedBytes(bytes: ByteArray): Boolean = when {
        bytes.size == 4 -> bytes.all { it == 0.toByte() }
        bytes.size == 16 && isMappedIpv4(bytes) -> (12..15).all { bytes[it] == 0.toByte() }
        bytes.size == 16 -> bytes.all { it == 0.toByte() }
        else -> false
    }

    fun isValidIpAddress(raw: String): Boolean = parseNumericIpBytes(raw) != null

    fun isValidDnsAddress(raw: String): Boolean {
        val bytes = parseNumericIpBytes(raw) ?: return false
        return !isLoopbackBytes(bytes) && !isUnspecifiedBytes(bytes)
    }

    private fun isMulticastBytes(bytes: ByteArray): Boolean = when {
        bytes.size == 4 -> (bytes[0].toInt() and 0xF0) == 0xE0
        bytes.size == 16 && isMappedIpv4(bytes) -> (bytes[12].toInt() and 0xF0) == 0xE0
        bytes.size == 16 -> (bytes[0].toInt() and 0xFF) == 0xFF
        else -> false
    }

    /**
     * Validates a numeric IP address for `tun.loopback_address` (used by sing-tun `auto_redirect`
     * to reroute loopback-targeted TCP traffic). Rejects CIDRs, hostnames, unspecified, and multicast.
     */
    fun isValidLoopbackAddress(raw: String): Boolean {
        val bytes = parseNumericIpBytes(raw) ?: return false
        return !isUnspecifiedBytes(bytes) && !isMulticastBytes(bytes)
    }

    /**
     * Validates and normalizes an Ethernet MAC address (`aa:bb:cc:dd:ee:ff` or `aa-bb-cc-dd-ee-ff`)
     * to lowercase colon form. Rejects all-zero and broadcast (`ff:ff:ff:ff:ff:ff`) addresses.
     */
    fun normalizeMacAddress(raw: String): String? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        val sep = when {
            text.contains(':') && !text.contains('-') -> ':'
            text.contains('-') && !text.contains(':') -> '-'
            else -> return null
        }
        val parts = text.split(sep)
        if (parts.size != 6) return null
        val normalized = ArrayList<String>(6)
        for (part in parts) {
            if (part.length != 2 || !part.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
                return null
            }
            normalized.add(part.lowercase())
        }
        val result = normalized.joinToString(":")
        if (result == "00:00:00:00:00:00" || result == "ff:ff:ff:ff:ff:ff") return null
        return result
    }

    fun isValidMacAddress(raw: String): Boolean = normalizeMacAddress(raw) != null

    /**
     * Validates and normalizes a port (`22`) or port range (`6881:6889` / `6881-6889`) token
     * into sing-box `port` / `port_range` format (`1..65535`).
     */
    fun normalizeBypassPortToken(raw: String): String? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        val sepIdx = text.indexOfAny(charArrayOf(':', '-'))
        if (sepIdx < 0) {
            if (!text.all { it in '0'..'9' }) return null
            val port = text.toIntOrNull() ?: return null
            return if (port in 1..65535) port.toString() else null
        }
        if (text.indexOfAny(charArrayOf(':', '-'), sepIdx + 1) >= 0) return null
        val startStr = text.substring(0, sepIdx).trim()
        val endStr = text.substring(sepIdx + 1).trim()
        if (startStr.isEmpty() || endStr.isEmpty()) return null
        if (!startStr.all { it in '0'..'9' } || !endStr.all { it in '0'..'9' }) return null
        val start = startStr.toIntOrNull() ?: return null
        val end = endStr.toIntOrNull() ?: return null
        if (start !in 1..65535 || end !in 1..65535 || start > end) return null
        return if (start == end) start.toString() else "$start:$end"
    }

    fun isValidBypassPortToken(raw: String): Boolean = normalizeBypassPortToken(raw) != null

    internal fun parseBypassPortTokens(tokens: List<String>): Pair<List<Int>, List<String>> {
        val singlePorts = LinkedHashSet<Int>()
        val portRanges = LinkedHashSet<String>()
        for (raw in tokens) {
            val normalized = normalizeBypassPortToken(raw) ?: continue
            if (':' in normalized) {
                portRanges.add(normalized)
            } else {
                singlePorts.add(normalized.toInt())
            }
        }
        return singlePorts.sorted() to portRanges.toList()
    }

    private fun parsePrefixLength(raw: String): Int? {
        if (raw.isEmpty() || (raw.length > 1 && raw[0] == '0') || !raw.all { it in '0'..'9' }) return null
        return raw.toIntOrNull()
    }

    fun isValidCidr(raw: String): Boolean {
        val text = raw.trim()
        val slash = text.indexOf('/')
        if (slash <= 0 || slash == text.length - 1 || text.indexOf('/', slash + 1) >= 0) return false
        val ipPart = text.substring(0, slash)
        val prefix = parsePrefixLength(text.substring(slash + 1)) ?: return false
        val bytes = parseNumericIpBytes(ipPart) ?: return false
        val maxPrefix = if (bytes.size == 16) 128 else 32
        return prefix in 0..maxPrefix
    }

    fun isValidRouteAddress(raw: String): Boolean = isValidCidr(raw) && !isInvalidRouteAddress(raw)

    fun isValidRouteExcludeAddress(raw: String): Boolean = isValidCidr(raw) && !isInvalidRouteExcludeAddress(raw)

    private fun hasUnauthenticatedLocalProxyInbound(inboundsList: List<JsonElement>): Boolean = inboundsList.any { elem ->
        val obj = elem as? JsonObject ?: return@any false
        val type = (obj["type"] as? JsonPrimitive)?.contentOrNull
        val port = (obj["listen_port"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0
        val usersElem = obj["users"]
        val hasUsers = (usersElem as? JsonArray)?.isNotEmpty() == true || usersElem is JsonObject
        val tlsEnabled = ((obj["tls"] as? JsonObject)?.get("enabled") as? JsonPrimitive)?.booleanOrNull == true
        (type == "mixed" || type == "http") && port in 1..65535 && !hasUsers && !tlsEnabled
    }

    private fun injectVpnHttpProxy(
        tunMap: LinkedHashMap<String, JsonElement>,
        inboundsList: MutableList<JsonElement>,
        root: Map<String, JsonElement> = emptyMap(),
    ) {
        val existingProxyInbound = inboundsList.firstNotNullOfOrNull { elem ->
            val obj = elem as? JsonObject ?: return@firstNotNullOfOrNull null
            val type = (obj["type"] as? JsonPrimitive)?.contentOrNull
            val port = (obj["listen_port"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0
            val usersElem = obj["users"]
            val hasUsers = (usersElem as? JsonArray)?.isNotEmpty() == true || usersElem is JsonObject
            val tlsEnabled = ((obj["tls"] as? JsonObject)?.get("enabled") as? JsonPrimitive)?.booleanOrNull == true
            if ((type == "mixed" || type == "http") && port in 1..65535 && !hasUsers && !tlsEnabled) obj else null
        }

        val host: String
        val port: Int
        if (existingProxyInbound != null) {
            val rawListen = (existingProxyInbound["listen"] as? JsonPrimitive)?.contentOrNull.orEmpty().trim()
            host = when (rawListen) {
                "", "0.0.0.0", "::", "[::]" -> "127.0.0.1"
                else -> rawListen.removeSurrounding("[", "]")
            }
            port = existingProxyInbound["listen_port"]!!.jsonPrimitive.content.toInt()
        } else {
            val mixed = createLocalMixedInbound(inboundsList, root)
            host = mixed["listen"]!!.jsonPrimitive.content
            port = mixed["listen_port"]!!.jsonPrimitive.content.toInt()
            inboundsList.add(mixed)
        }

        val platformObj = LinkedHashMap<String, JsonElement>((tunMap["platform"] as? JsonObject) ?: emptyMap())
        val httpProxyObj = LinkedHashMap<String, JsonElement>((platformObj["http_proxy"] as? JsonObject) ?: emptyMap())
        httpProxyObj["enabled"] = JsonPrimitive(true)
        httpProxyObj["server"] = JsonPrimitive(host)
        httpProxyObj["server_port"] = JsonPrimitive(port)
        platformObj["http_proxy"] = JsonObject(httpProxyObj)
        tunMap["platform"] = JsonObject(platformObj)
    }

    private fun collectProtectedPrivateRanges(
        root: LinkedHashMap<String, JsonElement>,
        tunMap: LinkedHashMap<String, JsonElement>,
        protectTunSubnets: Boolean = false,
    ): List<String> {
        val protected = mutableListOf<String>()
        val dnsServers = (root["dns"] as? JsonObject)?.get("servers") as? JsonArray
        if (dnsServers != null) {
            for (elem in dnsServers) {
                val obj = elem as? JsonObject ?: continue
                if ((obj["type"] as? JsonPrimitive)?.contentOrNull != "fakeip") continue
                (obj["inet4_range"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let(protected::add)
                (obj["inet6_range"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let(protected::add)
            }
        }
        val tunAddresses = asStringList(tunMap["address"])
        if (protectTunSubnets) {
            protected.addAll(tunAddresses)
        }
        for (dnsAddr in asStringList(tunMap["dns_address"])) {
            if (tunAddresses.none { cidrsOverlap(it, dnsAddr) }) {
                protected.add(dnsAddr)
            }
        }
        return protected
    }

    internal fun cidrsOverlap(cidrA: String, cidrB: String): Boolean {
        val (bytesA, prefixA) = parseCidrBytes(cidrA) ?: return false
        val (bytesB, prefixB) = parseCidrBytes(cidrB) ?: return false
        if (bytesA.size != bytesB.size) return false
        val minPrefix = minOf(prefixA, prefixB)
        val fullBytes = minPrefix / 8
        val remBits = minPrefix % 8
        for (i in 0 until fullBytes) {
            if (bytesA[i] != bytesB[i]) return false
        }
        if (remBits > 0) {
            val mask = (0xFF shl (8 - remBits)) and 0xFF
            if ((bytesA[fullBytes].toInt() and mask) != (bytesB[fullBytes].toInt() and mask)) return false
        }
        return true
    }

    private fun parseCidrBytes(raw: String): Pair<ByteArray, Int>? {
        val text = raw.trim()
        val slash = text.indexOf('/')
        val ipPart = if (slash >= 0) text.substring(0, slash) else text
        val bytes = parseNumericIpBytes(ipPart) ?: return null
        val maxPrefix = bytes.size * 8
        val prefix = if (slash >= 0) {
            parsePrefixLength(text.substring(slash + 1))?.takeIf { it in 0..maxPrefix } ?: return null
        } else {
            maxPrefix
        }
        return bytes to prefix
    }

    private fun resolveOrCreateDirectOutbound(root: LinkedHashMap<String, JsonElement>): Pair<String, Boolean> {
        val outbounds = (root["outbounds"] as? JsonArray)?.toMutableList() ?: mutableListOf()
        var fallbackDirectTag: String? = null
        val usedTags = HashSet<String>()
        for (elem in outbounds) {
            val obj = elem as? JsonObject ?: continue
            val tag = (obj["tag"] as? JsonPrimitive)?.contentOrNull
            if (!tag.isNullOrBlank()) usedTags.add(tag)
            if ((obj["type"] as? JsonPrimitive)?.contentOrNull != "direct" || tag.isNullOrBlank()) continue
            if (obj.keys.none { it in NON_BYPASSABLE_DIRECT_KEYS }) {
                return tag to true
            }
            if (fallbackDirectTag == null) {
                fallbackDirectTag = tag
            }
        }
        if (fallbackDirectTag != null) {
            return fallbackDirectTag to false
        }
        var newTag = "narabox-direct"
        var idx = 2
        while (newTag in usedTags) {
            newTag = "narabox-direct-$idx"
            idx++
        }
        outbounds.add(
            JsonObject(
                mapOf(
                    "type" to JsonPrimitive("direct"),
                    "tag" to JsonPrimitive(newTag),
                ),
            ),
        )
        root["outbounds"] = JsonArray(outbounds)
        return newTag to true
    }

    private fun ensurePortBypassRule(
        root: LinkedHashMap<String, JsonElement>,
        routeObj: LinkedHashMap<String, JsonElement>,
        bypassPortTokens: List<String>,
        useKernelBypass: Boolean,
    ): Boolean {
        val (ports, portRanges) = parseBypassPortTokens(bypassPortTokens)
        if (ports.isEmpty() && portRanges.isEmpty()) return false
        val rules = (routeObj["rules"] as? JsonArray)?.toMutableList() ?: mutableListOf()
        val (directTag, isPlainDirect) = resolveOrCreateDirectOutbound(root)
        val ruleMap = LinkedHashMap<String, JsonElement>()
        if (ports.isNotEmpty()) {
            ruleMap["port"] = JsonArray(ports.map { JsonPrimitive(it) })
        }
        if (portRanges.isNotEmpty()) {
            ruleMap["port_range"] = JsonArray(portRanges.map { JsonPrimitive(it) })
        }
        ruleMap["outbound"] = JsonPrimitive(directTag)
        if (useKernelBypass && isPlainDirect) {
            ruleMap["action"] = JsonPrimitive("bypass")
        }
        // Insert before the first `sniff` rule so sing-box `auto_redirect` can honor this rule
        // during kernel pre-match, while staying after any leading non-sniff `hijack-dns` rules.
        var insertIndex = 0
        for (i in rules.indices) {
            val obj = rules[i] as? JsonObject ?: continue
            val action = (obj["action"] as? JsonPrimitive)?.contentOrNull
            if (action == "sniff") {
                insertIndex = i
                break
            }
            if (action == "hijack-dns") {
                insertIndex = i + 1
            } else {
                break
            }
        }
        rules.add(insertIndex, JsonObject(ruleMap))
        routeObj["rules"] = JsonArray(rules)
        return true
    }

    private fun ensurePrivateIpBypassRule(
        root: LinkedHashMap<String, JsonElement>,
        routeObj: LinkedHashMap<String, JsonElement>,
        useKernelBypass: Boolean,
    ): Boolean {
        val rules = (routeObj["rules"] as? JsonArray)?.toMutableList() ?: mutableListOf()
        val hasPrivateRule = rules.any { elem ->
            val obj = elem as? JsonObject ?: return@any false
            if ((obj["ip_is_private"] as? JsonPrimitive)?.booleanOrNull != true) return@any false
            if ((obj["invert"] as? JsonPrimitive)?.booleanOrNull == true) return@any false
            if (obj.keys.any { it !in NON_NARROWING_PRIVATE_RULE_KEYS }) return@any false
            val action = (obj["action"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            // An outbound-less `action: "bypass"` is skipped in sing-box post-sniff matchRule().
            if (action == "bypass" && extractOutboundRefTag(obj["outbound"]) == null) return@any false
            action.isEmpty() || action == "route" || action == "bypass"
        }
        if (hasPrivateRule) return false
        var lastPreRuleIndex = -1
        for (i in rules.indices) {
            val obj = rules[i] as? JsonObject ?: continue
            val action = (obj["action"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val protocols = asStringList(obj["protocol"])
            when {
                action == "sniff" || action == "hijack-dns" || "dns" in protocols -> {
                    lastPreRuleIndex = i
                }
                action == "reject" || action == "bypass" -> {
                    // Leading reject (e.g. port 853) or bypass (e.g. bypassPorts) may precede
                    // sniff/hijack-dns; keep scanning for trailing pre-rules without advancing
                    // past subsequent routing rules.
                }
                else -> break
            }
        }
        val (directTag, isPlainDirect) = resolveOrCreateDirectOutbound(root)
        val ruleMap = LinkedHashMap<String, JsonElement>()
        ruleMap["ip_is_private"] = JsonPrimitive(true)
        ruleMap["outbound"] = JsonPrimitive(directTag)
        if (useKernelBypass && isPlainDirect) {
            ruleMap["action"] = JsonPrimitive("bypass")
        }
        rules.add(lastPreRuleIndex + 1, JsonObject(ruleMap))
        routeObj["rules"] = JsonArray(rules)
        return true
    }

    private fun applyRootBypassDirect(
        root: LinkedHashMap<String, JsonElement>,
        routeObj: LinkedHashMap<String, JsonElement>,
    ) {
        val rules = routeObj["rules"] as? JsonArray ?: return
        val outboundsArray = root["outbounds"] as? JsonArray
        val hasDirectOutbound = outboundsArray?.any { elem ->
            ((elem as? JsonObject)?.get("type") as? JsonPrimitive)?.contentOrNull == "direct"
        } == true
        val directTags = outboundsArray
            ?.mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                val type = (obj["type"] as? JsonPrimitive)?.contentOrNull
                val tag = (obj["tag"] as? JsonPrimitive)?.contentOrNull
                if (type != "direct" || tag.isNullOrBlank()) return@mapNotNull null
                if (obj.keys.any { it in NON_BYPASSABLE_DIRECT_KEYS }) return@mapNotNull null
                tag
            }
            ?.toSet()
            ?: emptySet()
        val effectiveDirectTags = if (hasDirectOutbound) directTags else setOf("direct")
        if (effectiveDirectTags.isEmpty()) return

        var changed = false
        val updated = rules.map { elem ->
            val obj = elem as? JsonObject ?: return@map elem
            val action = (obj["action"] as? JsonPrimitive)?.contentOrNull
            if (!action.isNullOrBlank() && action != "route") {
                return@map elem
            }
            if (obj.keys.any { it in NON_BYPASSABLE_RULE_KEYS }) {
                return@map elem
            }
            // Only convert plain tag references (or tag-only objects) to kernel bypass:
            // sing-box 1.15 parameterized OutboundReference objects carry extra per-rule fields
            // that would be silently lost if bypassed in the kernel.
            val outboundElem = obj["outbound"]
            val isPlainOutboundRef = outboundElem is JsonPrimitive ||
                (outboundElem is JsonObject && outboundElem.keys.size == 1 && outboundElem.containsKey("tag"))
            val outbound = if (isPlainOutboundRef) extractOutboundRefTag(outboundElem) else null
            if (outbound != null && outbound in effectiveDirectTags) {
                changed = true
                val map = LinkedHashMap<String, JsonElement>(obj)
                map["action"] = JsonPrimitive("bypass")
                JsonObject(map)
            } else {
                elem
            }
        }
        if (changed) {
            routeObj["rules"] = JsonArray(updated)
        }
    }

    private fun applySniffOptions(
        routeObj: LinkedHashMap<String, JsonElement>,
        sniffMode: String,
        sniffTimeout: String,
    ): Boolean {
        if (sniffMode.isBlank() && sniffTimeout.isBlank()) return false
        val rules = (routeObj["rules"] as? JsonArray)?.toMutableList() ?: mutableListOf()
        if (sniffMode == "disabled") {
            val filtered = rules.filterNot { elem ->
                ((elem as? JsonObject)?.get("action") as? JsonPrimitive)?.contentOrNull == "sniff"
            }
            if (filtered.size != rules.size) {
                routeObj["rules"] = JsonArray(filtered)
                return true
            }
            return false
        }

        var foundSniff = false
        val updatedRules = rules.map { elem ->
            val obj = elem as? JsonObject ?: return@map elem
            val action = (obj["action"] as? JsonPrimitive)?.contentOrNull
            if (action == "sniff") {
                foundSniff = true
                if (sniffTimeout.isNotBlank()) {
                    val map = LinkedHashMap<String, JsonElement>(obj)
                    map["timeout"] = JsonPrimitive(sniffTimeout)
                    JsonObject(map)
                } else {
                    elem
                }
            } else {
                elem
            }
        }.toMutableList()

        if (!foundSniff && sniffMode == "enabled") {
            val sniffRule = LinkedHashMap<String, JsonElement>()
            sniffRule["action"] = JsonPrimitive("sniff")
            if (sniffTimeout.isNotBlank()) {
                sniffRule["timeout"] = JsonPrimitive(sniffTimeout)
            }
            // Insert after any leading pre-match bypass/reject rules (e.g. bypassPorts, virtual
            // TUN TCP/853 reject) so sniffing never defeats kernel PreMatch bypass or stalls 853.
            var insertIdx = 0
            while (insertIdx < updatedRules.size) {
                val obj = updatedRules[insertIdx] as? JsonObject ?: break
                val action = (obj["action"] as? JsonPrimitive)?.contentOrNull
                if (action == "bypass" || action == "reject") {
                    insertIdx++
                } else {
                    break
                }
            }
            updatedRules.add(insertIdx, JsonObject(sniffRule))
            routeObj["rules"] = JsonArray(updatedRules)
            return true
        }
        if (foundSniff && sniffTimeout.isNotBlank()) {
            routeObj["rules"] = JsonArray(updatedRules)
            return true
        }
        return false
    }

    /**
     * When NaraBox injects a default TUN inbound onto a TUN-less profile that configures DNS
     * (or explicit tun.dns_address), ensure `{ protocol: "dns", action: "hijack-dns" }` exists so
     * TUN DNS traffic (TCP/53 and explicit dns_address) is hijacked instead of leaking to route.final.
     * Avoids injecting `{ action: "sniff" }` unless explicit dns_address is configured (virtual TUN
     * DNS already stamps Protocol="dns" without sniffing, and unsolicited sniff breaks PreMatch bypass).
     */
    private fun ensureInjectedTunDnsHijackRule(
        root: Map<String, JsonElement>,
        routeObj: LinkedHashMap<String, JsonElement>,
        tunMap: Map<String, JsonElement>,
        sniffMode: String,
    ): Boolean {
        val hasExplicitDnsAddr = asStringList(tunMap["dns_address"]).isNotEmpty()
        if (root["dns"] !is JsonObject && !hasExplicitDnsAddr) return false
        val rules = (routeObj["rules"] as? JsonArray)?.toMutableList() ?: mutableListOf()
        val tunTag = (tunMap["tag"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val snapshot = LinkedHashMap<String, JsonElement>(root)
        snapshot["route"] = JsonObject(routeObj)
        val coverage = analyzeDnsHijackCoverage(JsonObject(snapshot))
        if (coverage.hasUdp53Hijack && coverage.hasTcp53Hijack) return false
        var insertIdx = 0
        var hasLeadingDnsSniff = false
        while (insertIdx < rules.size) {
            val obj = rules[insertIdx] as? JsonObject ?: break
            val action = (obj["action"] as? JsonPrimitive)?.contentOrNull
            if (action == "sniff") {
                val isInverted = (obj["invert"] as? JsonPrimitive)?.booleanOrNull == true
                val sniffers = asStringList(obj["sniffer"])
                if (!isInverted &&
                    (obj["type"] as? JsonPrimitive)?.contentOrNull != "logical" &&
                    obj.keys.none { it !in NON_NARROWING_DNS_RULE_KEYS } &&
                    inboundMatchesTun(asStringList(obj["inbound"]), tunTag) &&
                    asStringList(obj["protocol"]).isEmpty() &&
                    (sniffers.isEmpty() || "dns" in sniffers) &&
                    asStringList(obj["network"]).isEmpty() &&
                    asIntList(obj["port"]).isEmpty() &&
                    asStringList(obj["port_range"]).isEmpty()
                ) {
                    hasLeadingDnsSniff = true
                }
                insertIdx++
            } else if (action == "bypass" || action == "reject") {
                insertIdx++
            } else {
                break
            }
        }
        if (hasExplicitDnsAddr && !hasLeadingDnsSniff && sniffMode != "disabled") {
            rules.add(insertIdx, JsonObject(mapOf("action" to JsonPrimitive("sniff"))))
            insertIdx++
        }
        rules.add(
            insertIdx,
            JsonObject(
                mapOf(
                    "protocol" to JsonPrimitive("dns"),
                    "action" to JsonPrimitive("hijack-dns"),
                ),
            ),
        )
        routeObj["rules"] = JsonArray(rules)
        return true
    }

    fun isValidTunAddress(raw: String): Boolean {
        val text = raw.trim()
        return isValidCidr(text) && !isInvalidInterfaceOrDnsAddress(text)
    }

    fun isValidClientSubnet(raw: String): Boolean {
        val text = raw.trim()
        return isValidIpAddress(text) || isValidCidr(text)
    }

    private fun resolveVirtualTunDnsAddresses(tunMap: LinkedHashMap<String, JsonElement>): List<String> {
        val tunAddresses = asStringList(tunMap["address"])
        if (tunAddresses.isEmpty()) return emptyList()
        // Mirror upstream protocol/tun/inbound.go:340: t.dnsHijackAddress is only populated when
        // tun.dns_address is empty; explicit dns_address does not stamp Protocol="dns" on TCP/853.
        if (asStringList(tunMap["dns_address"]).isNotEmpty()) {
            return emptyList()
        }
        val out = mutableListOf<String>()
        val firstV4 = tunAddresses.firstOrNull { !it.contains(':') }
        if (firstV4 != null) {
            nextHostAddressInPrefix(firstV4)?.let(out::add)
        }
        val firstV6 = tunAddresses.firstOrNull { it.contains(':') }
        if (firstV6 != null) {
            nextHostAddressInPrefix(firstV6)?.let(out::add)
        }
        return out
    }

    private fun nextHostAddressInPrefix(cidr: String): String? {
        val (bytes, prefix) = parseCidrBytes(cidr) ?: return null
        val maxPrefix = bytes.size * 8
        // Mirror sing-tun HasNextAddress(p, 1): supports /31 (RFC 3021) and /127 (RFC 6164)
        // as long as addr.Next() remains inside the prefix.
        if (prefix >= maxPrefix) return null
        val next = bytes.copyOf()
        var carry = 1
        for (i in next.lastIndex downTo 0) {
            val sum = (next[i].toInt() and 0xFF) + carry
            next[i] = (sum and 0xFF).toByte()
            carry = sum ushr 8
            if (carry == 0) break
        }
        if (carry != 0) return null
        val formatted = formatNumericIpBytes(next)
        return if (cidrsOverlap(cidr, formatted)) formatted else null
    }

    private fun formatNumericIpBytes(bytes: ByteArray): String {
        if (bytes.size == 4) {
            return "${bytes[0].toInt() and 0xFF}.${bytes[1].toInt() and 0xFF}.${bytes[2].toInt() and 0xFF}.${bytes[3].toInt() and 0xFF}"
        }
        val groups = IntArray(8) { i ->
            ((bytes[i * 2].toInt() and 0xFF) shl 8) or (bytes[i * 2 + 1].toInt() and 0xFF)
        }
        // RFC 5952 longest zero-run compression
        var bestStart = -1
        var bestLen = 1
        var curStart = -1
        var curLen = 0
        for (i in 0..7) {
            if (groups[i] == 0) {
                if (curStart < 0) curStart = i
                curLen++
                if (curLen > bestLen) {
                    bestStart = curStart
                    bestLen = curLen
                }
            } else {
                curStart = -1
                curLen = 0
            }
        }
        val sb = StringBuilder()
        var i = 0
        while (i < 8) {
            if (i == bestStart) {
                sb.append("::")
                i += bestLen
            } else {
                if (sb.isNotEmpty() && sb[sb.lastIndex] != ':') sb.append(':')
                sb.append(groups[i].toString(16))
                i++
            }
        }
        return sb.toString()
    }

    private fun ensurePrivateDnsPort853RejectRule(
        routeObj: LinkedHashMap<String, JsonElement>,
        virtualTunDnsIps: List<String>,
        tunTag: String = "",
    ): Boolean {
        val targetCidrs = virtualTunDnsIps.map { ip ->
            if (ip.contains(':')) "$ip/128" else "$ip/32"
        }.distinct()
        if (targetCidrs.isEmpty()) return false
        val rules = (routeObj["rules"] as? JsonArray)?.toMutableList() ?: mutableListOf()
        // Only rules strictly BEFORE the first hijack-dns rule can intercept virtual TUN DNS TCP/853
        // before sing-box 1.15's protocol/tun/inbound.go:651 Protocol="dns" stamp hits hijack-dns.
        val firstHijackIdx = rules.indexOfFirst { elem ->
            ((elem as? JsonObject)?.get("action") as? JsonPrimitive)?.contentOrNull == "hijack-dns"
        }
        val prefixRules = if (firstHijackIdx >= 0) rules.subList(0, firstHijackIdx) else rules
        val alreadyCovered = prefixRules.any { elem ->
            val obj = elem as? JsonObject ?: return@any false
            if ((obj["action"] as? JsonPrimitive)?.contentOrNull != "reject") return@any false
            if ((obj["invert"] as? JsonPrimitive)?.booleanOrNull == true) return@any false
            if (obj.keys.any { it !in NON_NARROWING_PORT853_REJECT_KEYS }) return@any false
            val inbounds = asStringList(obj["inbound"])
            if (!inboundMatchesTun(inbounds, tunTag)) return@any false
            val networks = asStringList(obj["network"]).map { it.lowercase() }
            if (networks.isNotEmpty() && "tcp" !in networks) return@any false
            val ports = asIntList(obj["port"])
            val portRanges = asStringList(obj["port_range"])
            if (853 !in ports && portRanges.none { portRangeContains(it, 853) }) return@any false
            val ruleCidrs = asStringList(obj["ip_cidr"])
            ruleCidrs.isEmpty() || targetCidrs.all { target -> ruleCidrs.any { cidrsOverlap(it, target) } }
        }
        if (alreadyCovered) return false
        val ruleMap = LinkedHashMap<String, JsonElement>()
        ruleMap["network"] = JsonPrimitive("tcp")
        ruleMap["port"] = JsonPrimitive(853)
        ruleMap["ip_cidr"] = JsonArray(targetCidrs.map { JsonPrimitive(it) })
        ruleMap["action"] = JsonPrimitive("reject")
        rules.add(0, JsonObject(ruleMap))
        routeObj["rules"] = JsonArray(rules)
        return true
    }

    fun analyzeDnsHijackCoverage(config: JsonObject): DnsHijackCoverage {
        val tunInbounds = (config["inbounds"] as? JsonArray)
            ?.mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                if ((obj["type"] as? JsonPrimitive)?.contentOrNull != "tun") return@mapNotNull null
                val netNs = (obj["netns"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                if (netNs.isNotEmpty()) return@mapNotNull null
                obj
            }.orEmpty()
        val tunObj = tunInbounds.firstOrNull { obj ->
            val rawDnsMode = (obj["dns_mode"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val autoRoute = (obj["auto_route"] as? JsonPrimitive)?.booleanOrNull == true ||
                (obj["auto_redirect"] as? JsonPrimitive)?.booleanOrNull == true
            rawDnsMode.ifBlank { if (autoRoute) "hijack" else "disabled" } == "hijack"
        } ?: tunInbounds.firstOrNull { obj ->
            val rawDnsMode = (obj["dns_mode"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            rawDnsMode.isEmpty() && obj["auto_route"] == null && obj["auto_redirect"] == null
        } ?: return DnsHijackCoverage(hasRouteRules = false, hasUdp53Hijack = false, hasTcp53Hijack = false)
        val tunTag = (tunObj["tag"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val explicitDnsAddress = asStringList(tunObj["dns_address"]).isNotEmpty()
        val rules = (config["route"] as? JsonObject)?.get("rules") as? JsonArray
        if (rules == null || rules.isEmpty()) {
            return DnsHijackCoverage(hasRouteRules = false, hasUdp53Hijack = false, hasTcp53Hijack = false)
        }
        var seenUdpSniff = false
        var seenTcpSniff = false
        var udpShadowed = false
        var tcpShadowed = false
        var hasUdp53 = false
        var hasTcp53 = false
        for (elem in rules) {
            val obj = elem as? JsonObject ?: continue
            val isInverted = (obj["invert"] as? JsonPrimitive)?.booleanOrNull == true
            val action = (obj["action"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val allowUdpProtoDns = !explicitDnsAddress || seenUdpSniff
            val allowTcpProtoDns = !explicitDnsAddress || seenTcpSniff
            when (action) {
                "sniff" -> {
                    if (!isInverted &&
                        (obj["type"] as? JsonPrimitive)?.contentOrNull != "logical" &&
                        obj.keys.none { it !in NON_NARROWING_DNS_RULE_KEYS } &&
                        inboundMatchesTun(asStringList(obj["inbound"]), tunTag) &&
                        asStringList(obj["protocol"]).isEmpty() &&
                        snifferAllowsDns(asStringList(obj["sniffer"])) &&
                        rulePortAllows53(asIntList(obj["port"]), asStringList(obj["port_range"]))
                    ) {
                        val (uNet, tNet) = networksAllowDns(asStringList(obj["network"]))
                        if (uNet) seenUdpSniff = true
                        if (tNet) seenTcpSniff = true
                    }
                }
                "hijack-dns" -> {
                    if (!isInverted) {
                        val (u, t) = ruleCoversDns53(obj, tunTag, allowUdpProtoDns, allowTcpProtoDns)
                        if (u && !udpShadowed) hasUdp53 = true
                        if (t && !tcpShadowed) hasTcp53 = true
                    }
                }
                "", "route", "reject", "bypass" -> {
                    val (u, t) = if (isInverted) {
                        invertedRuleCoversDns53(obj, tunTag, allowUdpProtoDns, allowTcpProtoDns)
                    } else {
                        ruleCoversDns53(obj, tunTag, allowUdpProtoDns, allowTcpProtoDns)
                    }
                    if (u) udpShadowed = true
                    if (t && (action != "bypass" || extractOutboundRefTag(obj["outbound"]) != null)) {
                        tcpShadowed = true
                    }
                }
            }
            if (hasUdp53 && hasTcp53) break
        }
        return DnsHijackCoverage(hasRouteRules = true, hasUdp53Hijack = hasUdp53, hasTcp53Hijack = hasTcp53)
    }

    private fun snifferAllowsDns(sniffers: List<String>): Boolean = sniffers.isEmpty() || sniffers.any { it.trim().equals("dns", ignoreCase = true) }

    private fun rulePortAllows53(ports: List<Int>, portRanges: List<String>): Boolean = (ports.isEmpty() && portRanges.isEmpty()) || 53 in ports || portRanges.any { portRangeContains(it, 53) }

    private fun invertedRuleCoversDns53(
        rule: JsonObject,
        tunTag: String,
        allowUdpProtoDns: Boolean,
        allowTcpProtoDns: Boolean,
    ): Pair<Boolean, Boolean> {
        if ((rule["type"] as? JsonPrimitive)?.contentOrNull == "logical") return false to false
        if (rule.keys.any { it !in NON_NARROWING_DNS_RULE_KEYS }) return false to false
        if (!inboundMatchesTun(asStringList(rule["inbound"]), tunTag)) return true to true
        if (!rulePortAllows53(asIntList(rule["port"]), asStringList(rule["port_range"]))) return true to true
        val (uNet, tNet) = networksAllowDns(asStringList(rule["network"]))
        val protocols = asStringList(rule["protocol"])
        val hasDnsProto = protocols.any { it.trim().equals("dns", ignoreCase = true) }
        val uProto = protocols.isEmpty() || (allowUdpProtoDns && hasDnsProto)
        val tProto = protocols.isEmpty() || (allowTcpProtoDns && hasDnsProto)
        return !(uNet && uProto) to !(tNet && tProto)
    }

    private fun inboundMatchesTun(inbounds: List<String>, tunTag: String): Boolean {
        if (inbounds.isEmpty()) return true
        if (tunTag.isEmpty()) return false
        return tunTag in inbounds
    }

    private fun ruleCoversDns53(
        rule: JsonObject,
        tunTag: String,
        allowUdpProtoDns: Boolean,
        allowTcpProtoDns: Boolean,
    ): Pair<Boolean, Boolean> {
        if ((rule["invert"] as? JsonPrimitive)?.booleanOrNull == true) return false to false
        if (rule.keys.any { it !in NON_NARROWING_DNS_RULE_KEYS }) return false to false
        if ((rule["type"] as? JsonPrimitive)?.contentOrNull == "logical") {
            val subRules = rule["rules"] as? JsonArray ?: return false to false
            if (subRules.isEmpty()) return false to false
            val mode = (rule["mode"] as? JsonPrimitive)?.contentOrNull
            if (mode == "and") {
                var udpOk = true
                var tcpOk = true
                for (subElem in subRules) {
                    val sub = subElem as? JsonObject ?: return false to false
                    val (su, st) = ruleCoversDns53(sub, tunTag, allowUdpProtoDns, allowTcpProtoDns)
                    if (!su && !st) return false to false
                    udpOk = udpOk && su
                    tcpOk = tcpOk && st
                }
                return udpOk to tcpOk
            }
            var udp = false
            var tcp = false
            for (subElem in subRules) {
                val sub = subElem as? JsonObject ?: continue
                val (su, st) = ruleCoversDns53(sub, tunTag, allowUdpProtoDns, allowTcpProtoDns)
                udp = udp || su
                tcp = tcp || st
            }
            return udp to tcp
        }
        if (!inboundMatchesTun(asStringList(rule["inbound"]), tunTag)) return false to false
        val (uDns, tDns) = ruleSpecifiesDns53PerTransport(rule, allowUdpProtoDns, allowTcpProtoDns)
        if (!uDns && !tDns) return false to false
        val (uNet, tNet) = networksAllowDns(asStringList(rule["network"]))
        return (uDns && uNet) to (tDns && tNet)
    }

    private fun networksAllowDns(networks: List<String>): Pair<Boolean, Boolean> {
        if (networks.isEmpty()) return true to true
        val lower = networks.map { it.trim().lowercase() }
        return ("udp" in lower) to ("tcp" in lower)
    }

    private fun ruleSpecifiesDns53PerTransport(
        rule: JsonObject,
        allowUdpProtoDns: Boolean,
        allowTcpProtoDns: Boolean,
    ): Pair<Boolean, Boolean> {
        val protocols = asStringList(rule["protocol"])
        val ports = asIntList(rule["port"])
        val portRanges = asStringList(rule["port_range"])
        val hasProto = protocols.isNotEmpty()
        val hasPort = ports.isNotEmpty() || portRanges.isNotEmpty()
        if (!hasProto && !hasPort) return true to true
        if (hasPort && !rulePortAllows53(ports, portRanges)) return false to false
        if (!hasProto) return true to true
        if (!protocols.any { it.trim().equals("dns", ignoreCase = true) }) return false to false
        return allowUdpProtoDns to allowTcpProtoDns
    }

    private fun portRangeContains(raw: String, targetPort: Int): Boolean {
        val parts = raw.trim().split(':', limit = 2)
        if (parts.size != 2) return false
        val startStr = parts[0].trim()
        val endStr = parts[1].trim()
        val start = if (startStr.isEmpty()) 0 else startStr.toIntOrNull() ?: return false
        val end = if (endStr.isEmpty()) 65535 else endStr.toIntOrNull() ?: return false
        return targetPort in start..end
    }

    fun isValidInterfaceName(raw: String): Boolean {
        val text = raw.trim()
        if (text.isEmpty() || text.toByteArray(Charsets.UTF_8).size > 15) return false
        if (text == "." || text == ".." || text.endsWith('+')) return false
        return text.all { ch ->
            ch.code in 0x21..0x7E &&
                ch != '/' &&
                ch != '*' &&
                ch != '"' &&
                ch != '\'' &&
                ch != '\\'
        }
    }

    private fun applyLogOptions(
        root: LinkedHashMap<String, JsonElement>,
        coreLogLevel: String,
    ) {
        val normalized = coreLogLevel.trim().lowercase()
        if (normalized.isEmpty()) return
        val logMap = LinkedHashMap<String, JsonElement>((root["log"] as? JsonObject) ?: emptyMap())
        when (normalized) {
            "disabled" -> {
                logMap["disabled"] = JsonPrimitive(true)
                logMap.remove("level")
            }
            "trace", "debug", "info", "warn", "error" -> {
                logMap.remove("disabled")
                logMap["level"] = JsonPrimitive(normalized)
            }
            else -> return
        }
        root["log"] = JsonObject(logMap)
    }

    private fun applyDnsOptions(
        root: LinkedHashMap<String, JsonElement>,
        params: RuntimeTunParams,
    ) {
        val dnsElem = root["dns"] as? JsonObject ?: return
        val cleanedSubnet = params.dnsClientSubnet.trim().takeIf { it.isNotEmpty() && isValidClientSubnet(it) }
        val hasAny = params.dnsDisableCache ||
            params.dnsOptimisticEnabled ||
            params.dnsReverseMapping ||
            cleanedSubnet != null ||
            params.dnsStrategy.isNotBlank() ||
            params.dnsTimeout.isNotBlank() ||
            params.dnsCacheCapacity >= 1024
        val effectiveTunAddresses = (root["inbounds"] as? JsonArray)
            ?.mapNotNull { it as? JsonObject }
            ?.firstOrNull { (it["type"] as? JsonPrimitive)?.contentOrNull == "tun" }
            ?.let { asStringList(it["address"]) }
        val tunLacksIpv6 = effectiveTunAddresses != null && effectiveTunAddresses.none { it.contains(':') }
        val stripFakeIpV6 = params.runMode != ServiceMode.NORMAL && (!params.ipv6Enabled || tunLacksIpv6)
        if (!hasAny && !stripFakeIpV6) return

        val dnsMap = LinkedHashMap<String, JsonElement>(dnsElem)
        var changed = hasAny
        if (stripFakeIpV6) {
            val servers = dnsMap["servers"] as? JsonArray
            if (servers != null) {
                var serversChanged = false
                val updatedServers = servers.map { elem ->
                    val obj = elem as? JsonObject ?: return@map elem
                    if ((obj["type"] as? JsonPrimitive)?.contentOrNull != "fakeip") return@map elem
                    val hasV4 = !(obj["inet4_range"] as? JsonPrimitive)?.contentOrNull.isNullOrBlank()
                    if (hasV4 && obj.containsKey("inet6_range")) {
                        serversChanged = true
                        JsonObject(obj.filterKeys { it != "inet6_range" })
                    } else {
                        elem
                    }
                }
                if (serversChanged) {
                    dnsMap["servers"] = JsonArray(updatedServers)
                    changed = true
                }
            }
        }
        if (!changed) return
        if (params.dnsDisableCache) {
            // sing-box rejects `optimistic` combined with `disable_cache`.
            dnsMap["disable_cache"] = JsonPrimitive(true)
            dnsMap.remove("optimistic")
        } else if (params.dnsOptimisticEnabled) {
            dnsMap.remove("disable_cache")
            dnsMap.remove("disable_expire")
            val timeout = params.dnsOptimisticTimeout.trim()
            dnsMap["optimistic"] = if (timeout.isEmpty() || timeout == "3d") {
                JsonPrimitive(true)
            } else {
                JsonObject(
                    mapOf(
                        "enabled" to JsonPrimitive(true),
                        "timeout" to JsonPrimitive(timeout),
                    ),
                )
            }
        }
        if (params.dnsReverseMapping) {
            dnsMap["reverse_mapping"] = JsonPrimitive(true)
        }
        if (cleanedSubnet != null) {
            dnsMap["client_subnet"] = JsonPrimitive(cleanedSubnet)
        }
        if (params.dnsStrategy.isNotBlank()) {
            dnsMap["strategy"] = JsonPrimitive(params.dnsStrategy)
        }
        if (params.dnsTimeout.isNotBlank()) {
            dnsMap["timeout"] = JsonPrimitive(params.dnsTimeout)
        }
        if (params.dnsCacheCapacity >= 1024) {
            dnsMap["cache_capacity"] = JsonPrimitive(params.dnsCacheCapacity)
        }
        root["dns"] = JsonObject(dnsMap)
    }

    private fun applyDialerOptions(
        root: LinkedHashMap<String, JsonElement>,
        params: RuntimeTunParams,
    ) {
        val hasAny = params.tcpFastOpen ||
            params.tcpMultiPath ||
            params.udpFragment ||
            params.connectTimeout.isNotBlank() ||
            params.tcpKeepAliveMode.isNotBlank()
        if (!hasAny) return

        val outbounds = root["outbounds"] as? JsonArray ?: return
        val updated = outbounds.map { elem ->
            val obj = elem as? JsonObject ?: return@map elem
            val type = (obj["type"] as? JsonPrimitive)?.contentOrNull ?: return@map elem
            if (type !in DIALER_OUTBOUND_TYPES) return@map elem
            if (extractOutboundRefTag(obj["detour"]) != null) return@map elem

            val map = LinkedHashMap<String, JsonElement>(obj)
            // anytls rejects tcp_fast_open (protocol/anytls/outbound.go), and dialer.NewDefault
            // rejects tcp_fast_open combined with network_strategy / network_type.
            val tfoConflicts = type == "anytls" ||
                obj.containsKey("network_strategy") ||
                obj.containsKey("network_type")
            if (params.tcpFastOpen && !tfoConflicts) {
                map["tcp_fast_open"] = JsonPrimitive(true)
            }
            if (params.tcpMultiPath) {
                map["tcp_multi_path"] = JsonPrimitive(true)
            }
            if (params.udpFragment) {
                map["udp_fragment"] = JsonPrimitive(true)
            }
            if (params.connectTimeout.isNotBlank()) {
                map["connect_timeout"] = JsonPrimitive(params.connectTimeout)
            }
            when (params.tcpKeepAliveMode) {
                "disabled" -> {
                    map["disable_tcp_keep_alive"] = JsonPrimitive(true)
                    map.remove("tcp_keep_alive")
                    map.remove("tcp_keep_alive_interval")
                    // openconnect rejects tcp_keep_alive_enabled combined with disable_tcp_keep_alive.
                    map.remove("tcp_keep_alive_enabled")
                }
                "power_save" -> {
                    map.remove("disable_tcp_keep_alive")
                    map["tcp_keep_alive"] = JsonPrimitive("10m")
                    map["tcp_keep_alive_interval"] = JsonPrimitive("120s")
                }
                "keep_fresh" -> {
                    map.remove("disable_tcp_keep_alive")
                    map["tcp_keep_alive"] = JsonPrimitive("1m")
                    map["tcp_keep_alive_interval"] = JsonPrimitive("30s")
                }
            }
            JsonObject(map)
        }
        root["outbounds"] = JsonArray(updated)
    }

    private fun defaultTunInbound(
        ipv6Enabled: Boolean,
        existingInbounds: List<JsonElement> = emptyList(),
    ): JsonObject {
        val usedTags = existingInbounds.mapNotNull { elem ->
            ((elem as? JsonObject)?.get("tag") as? JsonPrimitive)?.contentOrNull
        }.toSet()
        val tag = if ("tun-in" !in usedTags) {
            "tun-in"
        } else {
            var suffix = 2
            var candidate = "narabox-tun-in"
            while (candidate in usedTags) {
                candidate = "narabox-tun-in-$suffix"
                suffix++
            }
            candidate
        }
        val addresses = if (ipv6Enabled) {
            listOf(DEFAULT_TUN_ADDRESS, DEFAULT_TUN_ADDRESS_V6)
        } else {
            listOf(DEFAULT_TUN_ADDRESS)
        }
        return JsonObject(
            mapOf(
                "type" to JsonPrimitive("tun"),
                "tag" to JsonPrimitive(tag),
                "address" to JsonArray(addresses.map { JsonPrimitive(it) }),
                "auto_route" to JsonPrimitive(true),
            ),
        )
    }

    private fun asStringList(element: JsonElement?): List<String> = when (element) {
        is JsonArray -> element.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        is JsonPrimitive -> listOfNotNull(element.contentOrNull)
        else -> emptyList()
    }

    private fun asIntList(element: JsonElement?): List<Int> = when (element) {
        is JsonArray -> element.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.toIntOrNull() }
        is JsonPrimitive -> listOfNotNull(element.contentOrNull?.toIntOrNull())
        else -> emptyList()
    }

    private fun asLongList(element: JsonElement?): List<Long> = when (element) {
        is JsonArray -> element.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.toLongOrNull() }
        is JsonPrimitive -> listOfNotNull(element.contentOrNull?.toLongOrNull())
        else -> emptyList()
    }

    private fun extractOutboundRefTag(elem: JsonElement?): String? = when (elem) {
        is JsonPrimitive -> elem.contentOrNull?.takeIf { it.isNotBlank() }
        is JsonObject -> (elem["tag"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        else -> null
    }

    private fun stripRoutingMarkFromObject(
        obj: JsonObject,
        nestedDialerKeys: List<String> = emptyList(),
    ): Pair<JsonObject, Boolean> {
        var changed = false
        val map = LinkedHashMap<String, JsonElement>(obj)
        if (map.remove("routing_mark") != null) {
            changed = true
        }
        for (nestedKey in nestedDialerKeys) {
            val nestedObj = map[nestedKey] as? JsonObject ?: continue
            if (nestedObj.containsKey("routing_mark")) {
                map[nestedKey] = JsonObject(nestedObj.filterKeys { it != "routing_mark" })
                changed = true
            }
        }
        return (if (changed) JsonObject(map) else obj) to changed
    }

    private fun stripRoutingMarksFromArray(
        array: JsonArray,
        nestedDialerKeys: List<String> = emptyList(),
    ): Pair<JsonArray, Boolean> {
        var changed = false
        val updated = array.map { elem ->
            val obj = elem as? JsonObject ?: return@map elem
            val (stripped, itemChanged) = stripRoutingMarkFromObject(obj, nestedDialerKeys)
            if (itemChanged) changed = true
            stripped
        }
        return JsonArray(updated) to changed
    }

    private fun stripRoutingMarks(root: LinkedHashMap<String, JsonElement>) {
        val arraySections = mapOf(
            "outbounds" to listOf("http_client"),
            "endpoints" to listOf("derp_dialer", "wireguard_dialer", "relay_dialer"),
            "http_clients" to emptyList(),
            "certificate_providers" to listOf("http_client"),
            "services" to listOf("control_dialer", "tunnel_dialer"),
        )
        for ((section, nestedKeys) in arraySections) {
            val array = root[section] as? JsonArray ?: continue
            val (updated, changed) = stripRoutingMarksFromArray(array, nestedKeys)
            if (changed) {
                root[section] = updated
            }
        }
        // Hysteria2 outbound realm.http_client embeds DialerOptions (option/hysteria2.go).
        val outbounds = root["outbounds"] as? JsonArray
        if (outbounds != null) {
            var outboundsChanged = false
            val updatedOutbounds = outbounds.map { elem ->
                val obj = elem as? JsonObject ?: return@map elem
                val realmObj = obj["realm"] as? JsonObject ?: return@map elem
                val realmHc = realmObj["http_client"] as? JsonObject ?: return@map elem
                if (!realmHc.containsKey("routing_mark")) return@map elem
                outboundsChanged = true
                val realmMap = LinkedHashMap<String, JsonElement>(realmObj)
                realmMap["http_client"] = JsonObject(realmHc.filterKeys { it != "routing_mark" })
                val obMap = LinkedHashMap<String, JsonElement>(obj)
                obMap["realm"] = JsonObject(realmMap)
                JsonObject(obMap)
            }
            if (outboundsChanged) {
                root["outbounds"] = JsonArray(updatedOutbounds)
            }
        }
        // MASQUE/SSTP server endpoints embed InboundTLSOptionsContainer; IKEv2 server endpoints
        // embed top-level certificate_provider (with http_client.routing_mark).
        val endpoints = root["endpoints"] as? JsonArray
        if (endpoints != null) {
            var endpointsChanged = false
            val updatedEndpoints = endpoints.map { elem ->
                val obj = elem as? JsonObject ?: return@map elem
                var map: LinkedHashMap<String, JsonElement>? = null
                val tlsObj = obj["tls"] as? JsonObject
                if (tlsObj != null) {
                    val (strippedTls, tlsChanged) = stripInboundTlsRoutingMarks(tlsObj)
                    if (tlsChanged) {
                        map = LinkedHashMap(obj)
                        map["tls"] = strippedTls
                    }
                }
                val certProviderObj = (map ?: obj)["certificate_provider"] as? JsonObject
                if (certProviderObj != null) {
                    val (strippedCp, cpChanged) = stripRoutingMarkFromObject(certProviderObj, listOf("http_client"))
                    if (cpChanged) {
                        if (map == null) map = LinkedHashMap(obj)
                        map["certificate_provider"] = strippedCp
                    }
                }
                if (map != null) {
                    endpointsChanged = true
                    JsonObject(map)
                } else {
                    elem
                }
            }
            if (endpointsChanged) {
                root["endpoints"] = JsonArray(updatedEndpoints)
            }
        }
        // DERP service mesh_with (Listable<DERPMeshOptions>, DialerOptions) and verify_client_url (HTTPClientOptions) embed routing_mark.
        val services = root["services"] as? JsonArray
        if (services != null) {
            var servicesChanged = false
            val updatedServices = services.map { elem ->
                val obj = elem as? JsonObject ?: return@map elem
                var map: LinkedHashMap<String, JsonElement>? = null
                when (val meshWith = obj["mesh_with"]) {
                    is JsonArray -> {
                        val (strippedMesh, meshChanged) = stripRoutingMarksFromArray(meshWith)
                        if (meshChanged) {
                            map = LinkedHashMap(obj)
                            map["mesh_with"] = strippedMesh
                        }
                    }
                    is JsonObject -> {
                        val (strippedMesh, meshChanged) = stripRoutingMarkFromObject(meshWith)
                        if (meshChanged) {
                            map = LinkedHashMap(obj)
                            map["mesh_with"] = strippedMesh
                        }
                    }
                    else -> {}
                }
                val verifyUrls = (map ?: obj)["verify_client_url"]
                when (verifyUrls) {
                    is JsonArray -> {
                        val (strippedUrls, urlsChanged) = stripRoutingMarksFromArray(verifyUrls)
                        if (urlsChanged) {
                            if (map == null) map = LinkedHashMap(obj)
                            map["verify_client_url"] = strippedUrls
                        }
                    }
                    is JsonObject -> {
                        val (strippedUrl, urlChanged) = stripRoutingMarkFromObject(verifyUrls)
                        if (urlChanged) {
                            if (map == null) map = LinkedHashMap(obj)
                            map["verify_client_url"] = strippedUrl
                        }
                    }
                    else -> {}
                }
                val dashboardObj = (map ?: obj)["dashboard"] as? JsonObject
                val dashboardHttpClient = dashboardObj?.get("http_client") as? JsonObject
                if (dashboardObj != null && dashboardHttpClient != null && dashboardHttpClient.containsKey("routing_mark")) {
                    if (map == null) map = LinkedHashMap(obj)
                    val dashboardMap = LinkedHashMap<String, JsonElement>(dashboardObj)
                    dashboardMap["http_client"] = JsonObject(dashboardHttpClient.filterKeys { it != "routing_mark" })
                    map["dashboard"] = JsonObject(dashboardMap)
                }
                val tlsObj = (map ?: obj)["tls"] as? JsonObject
                if (tlsObj != null) {
                    val (strippedTls, tlsChanged) = stripInboundTlsRoutingMarks(tlsObj)
                    if (tlsChanged) {
                        if (map == null) map = LinkedHashMap(obj)
                        map["tls"] = strippedTls
                    }
                }
                if (map != null) {
                    servicesChanged = true
                    JsonObject(map)
                } else {
                    elem
                }
            }
            if (servicesChanged) {
                root["services"] = JsonArray(updatedServices)
            }
        }
        val inbounds = root["inbounds"] as? JsonArray
        if (inbounds != null) {
            var inboundsChanged = false
            val updatedInbounds = inbounds.map { elem ->
                val obj = elem as? JsonObject ?: return@map elem
                val (stripped, changed) = stripInboundRoutingMarks(obj)
                if (changed) inboundsChanged = true
                stripped
            }
            if (inboundsChanged) {
                root["inbounds"] = JsonArray(updatedInbounds)
            }
        }
        val routeElem = root["route"] as? JsonObject
        val ruleSets = routeElem?.get("rule_set") as? JsonArray
        if (routeElem != null && ruleSets != null) {
            val (updatedRuleSets, rsChanged) = stripRoutingMarksFromArray(ruleSets, listOf("http_client"))
            if (rsChanged) {
                val routeMap = LinkedHashMap<String, JsonElement>(routeElem)
                routeMap["rule_set"] = updatedRuleSets
                root["route"] = JsonObject(routeMap)
            }
        }
        val ntpElem = root["ntp"] as? JsonObject
        if (ntpElem != null) {
            val (updatedNtp, changed) = stripRoutingMarkFromObject(ntpElem)
            if (changed) {
                root["ntp"] = updatedNtp
            }
        }
        val dnsElem = root["dns"] as? JsonObject
        val dnsServers = dnsElem?.get("servers") as? JsonArray
        if (dnsElem != null && dnsServers != null) {
            val (updatedServers, changed) = stripRoutingMarksFromArray(dnsServers)
            if (changed) {
                val dnsMap = LinkedHashMap<String, JsonElement>(dnsElem)
                dnsMap["servers"] = updatedServers
                root["dns"] = JsonObject(dnsMap)
            }
        }
    }

    private fun stripInboundRoutingMarks(obj: JsonObject): Pair<JsonObject, Boolean> {
        var changed = false
        val inboundMap = LinkedHashMap<String, JsonElement>(obj)

        // Tailcat inbound embeds DialerOptions directly (option/tailcat.go TailcatInboundOptions);
        // Hysteria2 inbound copies ListenOptions.RoutingMark into mappingDialerOptions when
        // realm.port_mapping.enabled == true (protocol/hysteria2/inbound.go:176-185).
        val inboundType = (inboundMap["type"] as? JsonPrimitive)?.contentOrNull
        val hy2PortMappingEnabled = inboundType == "hysteria2" &&
            (((inboundMap["realm"] as? JsonObject)?.get("port_mapping") as? JsonObject)?.get("enabled") as? JsonPrimitive)?.booleanOrNull == true
        if ((inboundType == "tailcat" || hy2PortMappingEnabled) &&
            inboundMap.remove("routing_mark") != null
        ) {
            changed = true
        }

        // Cloudflared inbound (control_dialer, tunnel_dialer) & Tailcat inbound (inline http_client).
        for (nestedKey in listOf("control_dialer", "tunnel_dialer", "http_client")) {
            val nestedObj = inboundMap[nestedKey] as? JsonObject ?: continue
            if (nestedObj.containsKey("routing_mark")) {
                inboundMap[nestedKey] = JsonObject(nestedObj.filterKeys { it != "routing_mark" })
                changed = true
            }
        }

        // Hysteria2 inbound realm.http_client embeds DialerOptions (option/hysteria2.go).
        val realmObj = inboundMap["realm"] as? JsonObject
        val realmHttpClient = realmObj?.get("http_client") as? JsonObject
        if (realmObj != null && realmHttpClient != null && realmHttpClient.containsKey("routing_mark")) {
            val realmMap = LinkedHashMap<String, JsonElement>(realmObj)
            realmMap["http_client"] = JsonObject(realmHttpClient.filterKeys { it != "routing_mark" })
            inboundMap["realm"] = JsonObject(realmMap)
            changed = true
        }

        val tlsObj = inboundMap["tls"] as? JsonObject
        if (tlsObj != null) {
            val (strippedTls, tlsChanged) = stripInboundTlsRoutingMarks(tlsObj)
            if (tlsChanged) {
                inboundMap["tls"] = strippedTls
                changed = true
            }
        }

        // ShadowTLS inbound handshake / handshake_for_server_name embed DialerOptions.
        val handshakeObj = inboundMap["handshake"] as? JsonObject
        if (handshakeObj != null && handshakeObj.containsKey("routing_mark")) {
            inboundMap["handshake"] = JsonObject(handshakeObj.filterKeys { it != "routing_mark" })
            changed = true
        }
        val handshakeBySni = inboundMap["handshake_for_server_name"] as? JsonObject
        if (handshakeBySni != null) {
            var sniChanged = false
            val sniMap = LinkedHashMap<String, JsonElement>(handshakeBySni)
            for ((sni, hsElem) in handshakeBySni) {
                val hsObj = hsElem as? JsonObject ?: continue
                if (hsObj.containsKey("routing_mark")) {
                    sniMap[sni] = JsonObject(hsObj.filterKeys { it != "routing_mark" })
                    sniChanged = true
                }
            }
            if (sniChanged) {
                inboundMap["handshake_for_server_name"] = JsonObject(sniMap)
                changed = true
            }
        }

        return (if (changed) JsonObject(inboundMap) else obj) to changed
    }

    private fun stripInboundTlsRoutingMarks(tlsObj: JsonObject): Pair<JsonObject, Boolean> {
        val tlsMap = LinkedHashMap<String, JsonElement>(tlsObj)
        var tlsChanged = false
        val acmeObj = tlsMap["acme"] as? JsonObject
        if (acmeObj != null) {
            val (strippedAcme, acmeChanged) = stripRoutingMarkFromObject(acmeObj, listOf("http_client"))
            if (acmeChanged) {
                tlsMap["acme"] = strippedAcme
                tlsChanged = true
            }
        }
        val certProviderObj = tlsMap["certificate_provider"] as? JsonObject
        if (certProviderObj != null) {
            val (strippedProvider, providerChanged) = stripRoutingMarkFromObject(certProviderObj, listOf("http_client"))
            if (providerChanged) {
                tlsMap["certificate_provider"] = strippedProvider
                tlsChanged = true
            }
        }
        val realityObj = tlsMap["reality"] as? JsonObject
        val realityHandshake = realityObj?.get("handshake") as? JsonObject
        if (realityObj != null && realityHandshake != null && realityHandshake.containsKey("routing_mark")) {
            val realityMap = LinkedHashMap<String, JsonElement>(realityObj)
            realityMap["handshake"] = JsonObject(realityHandshake.filterKeys { it != "routing_mark" })
            tlsMap["reality"] = JsonObject(realityMap)
            tlsChanged = true
        }
        return (if (tlsChanged) JsonObject(tlsMap) else tlsObj) to tlsChanged
    }

    private fun normalizeLegacyTunFields(tunMap: LinkedHashMap<String, JsonElement>) {
        mergeLegacyListField(tunMap, "address", "inet4_address", "inet6_address")
        mergeLegacyListField(tunMap, "route_address", "inet4_route_address", "inet6_route_address")
        mergeLegacyListField(tunMap, "route_exclude_address", "inet4_route_exclude_address", "inet6_route_exclude_address")
        // Deprecated in sing-box 1.11.0 and hard-rejected in 1.12.0+.
        tunMap.remove("gso")
    }

    private fun mergeLegacyListField(
        tunMap: LinkedHashMap<String, JsonElement>,
        canonicalKey: String,
        legacyV4Key: String,
        legacyV6Key: String,
    ) {
        val hasV4 = tunMap.containsKey(legacyV4Key)
        val hasV6 = tunMap.containsKey(legacyV6Key)
        if (!hasV4 && !hasV6) return
        val merged = (
            asStringList(tunMap[canonicalKey]) +
                asStringList(tunMap.remove(legacyV4Key)) +
                asStringList(tunMap.remove(legacyV6Key))
            ).distinct()
        if (merged.isNotEmpty()) {
            tunMap[canonicalKey] = JsonArray(merged.map { JsonPrimitive(it) })
        }
    }

    private fun filterOutPrefixes(
        map: LinkedHashMap<String, JsonElement>,
        key: String,
        predicate: (String) -> Boolean,
    ) {
        when (val elem = map[key]) {
            is JsonArray -> {
                val filtered = elem.filter { item ->
                    val str = (item as? JsonPrimitive)?.contentOrNull ?: return@filter true
                    !predicate(str)
                }
                if (filtered.isEmpty() && key != "address") {
                    map.remove(key)
                } else {
                    map[key] = JsonArray(filtered)
                }
            }
            is JsonPrimitive -> {
                val str = elem.contentOrNull
                if (str != null && predicate(str)) {
                    map.remove(key)
                }
            }
            else -> return
        }
    }

    private fun isInvalidInterfaceOrDnsAddress(cidr: String): Boolean {
        val bytes = parseNumericIpBytes(cidr.substringBefore('/')) ?: return false
        return isLoopbackBytes(bytes) || isUnspecifiedBytes(bytes)
    }

    private fun isInvalidRouteAddress(cidr: String): Boolean {
        val trimmed = cidr.trim()
        val slash = trimmed.indexOf('/')
        val ipPart = if (slash >= 0) trimmed.substring(0, slash) else trimmed
        val bytes = parseNumericIpBytes(ipPart) ?: return false
        if (isLoopbackBytes(bytes)) return true
        val prefix = if (slash >= 0) parsePrefixLength(trimmed.substring(slash + 1).trim()) else null
        if (isUnspecifiedBytes(bytes)) {
            val maxPrefix = if (bytes.size == 16) 128 else 32
            return prefix == null || prefix == maxPrefix
        }
        return false
    }

    private fun isInvalidRouteExcludeAddress(cidr: String): Boolean {
        val trimmed = cidr.trim()
        val slash = trimmed.indexOf('/')
        val ipPart = if (slash >= 0) trimmed.substring(0, slash) else trimmed
        val bytes = parseNumericIpBytes(ipPart) ?: return false
        if (isLoopbackBytes(bytes)) return true
        val prefix = if (slash >= 0) parsePrefixLength(trimmed.substring(slash + 1).trim()) else null
        if (isUnspecifiedBytes(bytes)) {
            val maxPrefix = if (bytes.size == 16) 128 else 32
            return prefix == null || prefix == 0 || prefix == maxPrefix
        }
        return false
    }
}
