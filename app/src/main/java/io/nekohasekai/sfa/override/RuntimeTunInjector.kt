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

    // Loopback (127.0.0.0/8, ::1/128) is deliberately absent: Android VpnService.Builder rejects
    // loopback routes with IllegalArgumentException("Bad address"), and loopback never enters TUN.
    private val privateIpv4Cidrs = listOf(
        "10.0.0.0/8",
        "100.64.0.0/10",
        "169.254.0.0/16",
        "172.16.0.0/12",
        "192.168.0.0/16",
    )
    private val privateIpv6Cidrs = listOf(
        "fc00::/7",
        "fe80::/10",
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
                        filtered.add(createLocalMixedInbound(filtered))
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
                defaultTunInbound(params.ipv6Enabled)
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
            if ((tunMap["stack"] as? JsonPrimitive)?.contentOrNull == "system") {
                // sing-box protocol/tun rejects multi_queue with stack: "system" in all modes.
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
                if (params.runMode == ServiceMode.ROOT_TUN && params.autoRedirect) {
                    // Under ROOT_TUN + auto_redirect, sing-tun already bypasses local interface
                    // subnets after DNS hijack rules. Injecting broad private CIDRs (including
                    // 172.16.0.0/12 and fc00::/7, which cover TUN 172.19.0.1/30 and fdfe:.../126,
                    // plus 192.168.0.0/16 and fe80::/10) into route_exclude_address conflicts with
                    // auto_redirect DNS hijack & table 2022. Use a rule-level ip_is_private bypass
                    // after sniff/hijack-dns instead (paired with a direct outbound so post-sniff
                    // userspace matchRule never skips it).
                    if (ensurePrivateIpBypassRule(root, routeObj, useKernelBypass = true)) {
                        routeModified = true
                    }
                } else {
                    val protectedRanges = collectProtectedPrivateRanges(root, tunMap)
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
                    injectVpnHttpProxy(tunMap, inboundsList)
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
                        if (cleanedSharedIfaces.isNotEmpty()) {
                            val existingIfaces = asStringList(tunMap["include_interface"])
                            val ifaces = (listOf("lo") + existingIfaces + cleanedSharedIfaces).distinct()
                            tunMap["include_interface"] = JsonArray(ifaces.map { JsonPrimitive(it) })
                            tunMap.remove("exclude_interface")
                        }
                    }
                    RuntimeTunParams.IFACE_FILTER_EXCLUDE -> {
                        val cleanedExcludeIfaces = params.excludeInterfaces
                            .map { it.trim() }
                            .filter { it.isNotEmpty() && isValidInterfaceName(it) }
                        if (cleanedExcludeIfaces.isNotEmpty()) {
                            val existingExcludes = asStringList(tunMap["exclude_interface"])
                            val ifaces = (existingExcludes + cleanedExcludeIfaces).distinct()
                            tunMap["exclude_interface"] = JsonArray(ifaces.map { JsonPrimitive(it) })
                            tunMap.remove("include_interface")
                        }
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
                        parsedMark == 0L ||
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
                    inboundsList.add(createLocalMixedInbound(inboundsList))
                }
                routeModified = true
            }

            val updatedTun = JsonObject(tunMap)
            if (tunIndex >= 0) {
                inboundsList[tunIndex] = updatedTun
                root["inbounds"] = JsonArray(inboundsList)
            } else if (params.runMode == ServiceMode.ROOT_TUN || params.ensureTunInbound) {
                // ROOT_TUN always needs a TUN; VPN injects one only when explicitly requested
                // (user selected VPN Service on a profile without a tun inbound).
                inboundsList.add(0, updatedTun)
                root["inbounds"] = JsonArray(inboundsList)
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

    private fun createLocalMixedInbound(existingInbounds: List<JsonElement>): JsonObject {
        val usedPorts = existingInbounds.mapNotNull { elem ->
            ((elem as? JsonObject)?.get("listen_port") as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
        }.toSet()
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
        // and applying explicit rootProcessPolicy overrides.
        val existingInclude = asIntList(tunMap["include_uid"])
        val existingIncludeRanges = asStringList(tunMap["include_uid_range"])
        val existingExclude = asIntList(tunMap["exclude_uid"])
        val excludeSet = LinkedHashSet<Int>(existingExclude)
        if (params.myUid >= 0) {
            excludeSet.add(params.myUid)
        }
        when (rootPolicy) {
            RuntimeTunParams.ROOT_POLICY_INCLUDE -> {
                if (params.myUid != 0) {
                    excludeSet.remove(0)
                }
                if (existingInclude.isNotEmpty() || existingIncludeRanges.isNotEmpty()) {
                    val nextInclude = (existingInclude + 0).filter { it != params.myUid }.distinct().sorted()
                    tunMap["include_uid"] = JsonArray(nextInclude.map { JsonPrimitive(it) })
                }
            }
            RuntimeTunParams.ROOT_POLICY_EXCLUDE -> {
                excludeSet.add(0)
                if (existingInclude.isNotEmpty()) {
                    val nextInclude = existingInclude.filter { it != 0 }.distinct().sorted()
                    if (nextInclude.isEmpty() && existingIncludeRanges.isEmpty()) {
                        tunMap.remove("include_uid")
                        tunMap["exclude_uid_range"] = JsonArray(
                            (asStringList(tunMap["exclude_uid_range"]) + RuntimeTunParams.ALL_UID_EXCLUDE_RANGE)
                                .distinct()
                                .map { JsonPrimitive(it) },
                        )
                    } else if (nextInclude.isNotEmpty()) {
                        tunMap["include_uid"] = JsonArray(nextInclude.map { JsonPrimitive(it) })
                    } else {
                        tunMap.remove("include_uid")
                    }
                }
            }
        }
        if (excludeSet.isNotEmpty()) {
            tunMap["exclude_uid"] = JsonArray(excludeSet.sorted().map { JsonPrimitive(it) })
        } else if (tunMap.containsKey("exclude_uid")) {
            tunMap.remove("exclude_uid")
        }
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
            val mixed = createLocalMixedInbound(inboundsList)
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
        for (dnsAddr in asStringList(tunMap["dns_address"])) {
            if (tunAddresses.none { cidrsOverlap(it, dnsAddr) }) {
                protected.add(dnsAddr)
            }
        }
        return protected
    }

    private fun cidrsOverlap(cidrA: String, cidrB: String): Boolean {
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

    private fun ensurePrivateIpBypassRule(
        root: LinkedHashMap<String, JsonElement>,
        routeObj: LinkedHashMap<String, JsonElement>,
        useKernelBypass: Boolean,
    ): Boolean {
        val rules = (routeObj["rules"] as? JsonArray)?.toMutableList() ?: mutableListOf()
        val hasPrivateRule = rules.any { elem ->
            val obj = elem as? JsonObject ?: return@any false
            (obj["ip_is_private"] as? JsonPrimitive)?.booleanOrNull == true &&
                (obj["invert"] as? JsonPrimitive)?.booleanOrNull != true
        }
        if (hasPrivateRule) return false
        var lastPreRuleIndex = -1
        for (i in rules.indices) {
            val obj = rules[i] as? JsonObject ?: continue
            val action = (obj["action"] as? JsonPrimitive)?.contentOrNull
            val protocols = asStringList(obj["protocol"])
            if (action == "sniff" || action == "hijack-dns" || "dns" in protocols) {
                lastPreRuleIndex = i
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
            updatedRules.add(0, JsonObject(sniffRule))
            routeObj["rules"] = JsonArray(updatedRules)
            return true
        }
        if (foundSniff && sniffTimeout.isNotBlank()) {
            routeObj["rules"] = JsonArray(updatedRules)
            return true
        }
        return false
    }

    fun isValidTunAddress(raw: String): Boolean {
        val text = raw.trim()
        return isValidCidr(text) && !isInvalidInterfaceOrDnsAddress(text)
    }

    fun isValidClientSubnet(raw: String): Boolean {
        val text = raw.trim()
        return isValidIpAddress(text) || isValidCidr(text)
    }

    fun isValidInterfaceName(raw: String): Boolean {
        val text = raw.trim()
        if (text.isEmpty() || text.length > 15) return false
        if (text == "." || text == "..") return false
        return text.all { ch -> ch.code in 0x21..0x7E && ch != '/' }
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
        val stripFakeIpV6 = !params.ipv6Enabled && params.runMode != ServiceMode.NORMAL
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

    private fun defaultTunInbound(ipv6Enabled: Boolean): JsonObject {
        val addresses = if (ipv6Enabled) {
            listOf(DEFAULT_TUN_ADDRESS, DEFAULT_TUN_ADDRESS_V6)
        } else {
            listOf(DEFAULT_TUN_ADDRESS)
        }
        return JsonObject(
            mapOf(
                "type" to JsonPrimitive("tun"),
                "tag" to JsonPrimitive("tun-in"),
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
        // DERP service mesh_with (DialerOptions) and verify_client_url (HTTPClientOptions) embed routing_mark.
        val services = root["services"] as? JsonArray
        if (services != null) {
            var servicesChanged = false
            val updatedServices = services.map { elem ->
                val obj = elem as? JsonObject ?: return@map elem
                var map: LinkedHashMap<String, JsonElement>? = null
                val meshWith = obj["mesh_with"] as? JsonArray
                if (meshWith != null) {
                    val (strippedMesh, meshChanged) = stripRoutingMarksFromArray(meshWith)
                    if (meshChanged) {
                        map = LinkedHashMap(obj)
                        map["mesh_with"] = strippedMesh
                    }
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

        // Tailcat inbound embeds DialerOptions directly (option/tailcat.go TailcatInboundOptions).
        if ((inboundMap["type"] as? JsonPrimitive)?.contentOrNull == "tailcat" &&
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
