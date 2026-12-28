package io.nekohasekai.sfa.override

import android.content.Context
import android.os.Process
import io.nekohasekai.libbox.checkConfig
import io.nekohasekai.sfa.R
import io.nekohasekai.sfa.bg.RootPackageResolver
import io.nekohasekai.sfa.constant.ServiceMode
import io.nekohasekai.sfa.database.OverrideItem
import io.nekohasekai.sfa.database.OverrideManager
import io.nekohasekai.sfa.database.ProfileManager
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.database.TypedProfile
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import java.io.File
import java.net.NetworkInterface

object RuntimeConfigHelper {
    fun buildRuntimeTunParams(
        runMode: String,
        packageName: String = "",
        myUid: Int = Process.myUid(),
        resolvedUids: List<Int> = emptyList(),
        includeVpnPerAppAndAutoRedirect: Boolean = false,
        ensureTunInbound: Boolean = runMode == ServiceMode.VPN,
        ensureLocalProxyInbound: Boolean = false,
    ): RuntimeTunParams {
        val isRootTun = runMode == ServiceMode.ROOT_TUN
        val effectivePerApp = isRootTun || (runMode == ServiceMode.VPN && includeVpnPerAppAndAutoRedirect)
        val userId = if (myUid >= 0) myUid / 100_000 else 0
        return RuntimeTunParams(
            runMode = runMode,
            coreLogLevel = Settings.coreLogLevel,
            interfaceName = Settings.tunInterfaceName,
            tunAddresses = Settings.tunAddressesOrdered,
            mtu = Settings.tunMtu,
            ipv6Enabled = Settings.tunIpv6Enabled,
            strictRoute = Settings.tunStrictRoute,
            bypassPrivateNetwork = Settings.tunBypassPrivateNetwork,
            dnsMode = Settings.tunDnsMode,
            dnsAddresses = Settings.tunDnsAddressesOrdered,
            routeAddresses = Settings.tunRouteAddressesOrdered,
            routeExcludeAddresses = Settings.tunRouteExcludeAddressesOrdered,
            autoRedirect = when {
                isRootTun -> Settings.tunAutoRedirect
                runMode == ServiceMode.VPN && includeVpnPerAppAndAutoRedirect -> Settings.autoRedirect
                else -> false
            },
            rootBypassDirect = Settings.tunRootBypassDirect,
            multiQueue = Settings.tunMultiQueue,
            overrideAndroidVpn = Settings.tunOverrideAndroidVpn,
            rootProcessPolicy = Settings.tunRootProcessPolicy,
            perAppEnabled = if (effectivePerApp) Settings.perAppProxyEnabled else false,
            perAppMode = Settings.getEffectivePerAppProxyMode(),
            perAppPackages = if (effectivePerApp) Settings.getEffectivePerAppProxyList() else emptySet(),
            resolvedUids = if (isRootTun) resolvedUids else emptyList(),
            myUid = if (isRootTun) myUid else -1,
            myUserId = userId,
            myPackageName = packageName,
            interfaceFilterMode = Settings.tunInterfaceFilterMode,
            sharedInterfaces = Settings.tunSharedInterfaces.toList().sorted(),
            excludeInterfaces = Settings.tunExcludeInterfaces.toList().sorted(),
            bypassRuleSetTags = Settings.tunBypassRuleSetTags.toList().sorted(),
            routeRuleSetTags = Settings.tunRouteRuleSetTags.toList().sorted(),
            stack = Settings.tunStack,
            udpMapping = Settings.tunUdpMapping,
            udpFiltering = Settings.tunUdpFiltering,
            udpTimeout = Settings.tunUdpTimeout,
            udpNatMax = Settings.tunUdpNatMax,
            appendHttpProxy = Settings.tunAppendHttpProxy,
            dnsOptimisticEnabled = Settings.dnsOptimisticEnabled,
            dnsOptimisticTimeout = Settings.dnsOptimisticTimeout,
            cacheStoreDns = Settings.cacheStoreDns,
            cacheStoreFakeIp = Settings.cacheStoreFakeIp,
            dnsReverseMapping = Settings.dnsReverseMapping,
            dnsClientSubnet = Settings.dnsClientSubnet,
            dnsDisableCache = Settings.dnsDisableCache,
            dnsStrategy = Settings.dnsStrategy,
            dnsTimeout = Settings.dnsTimeout,
            dnsCacheCapacity = Settings.dnsCacheCapacity,
            networkStrategy = Settings.routeNetworkStrategy,
            fallbackDelay = Settings.routeFallbackDelay,
            findProcess = Settings.routeFindProcess,
            sniffMode = Settings.routeSniffMode,
            sniffTimeout = Settings.routeSniffTimeout,
            tcpFastOpen = Settings.dialerTcpFastOpen,
            tcpMultiPath = Settings.dialerTcpMultiPath,
            udpFragment = Settings.dialerUdpFragment,
            connectTimeout = Settings.dialerConnectTimeout,
            tcpKeepAliveMode = Settings.dialerTcpKeepAliveMode,
            ensureTunInbound = ensureTunInbound,
            ensureLocalProxyInbound = isRootTun && ensureLocalProxyInbound,
        )
    }

    /**
     * Returns true when ROOT_TUN should inject a local loopback mixed inbound on demand (if the
     * profile does not already provide one) so proxy-based subscription/override updates work.
     */
    suspend fun shouldEnsureRootLocalProxy(): Boolean {
        if (Settings.tunRootLocalProxy) return true
        val hasProxyProfile = try {
            ProfileManager.list().any { it.typed.type == TypedProfile.Type.Remote && it.typed.updateViaProxy }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            false
        }
        if (hasProxyProfile) return true
        return try {
            OverrideManager.list().any { it.remoteUrl.isNotBlank() && (it.updateViaProxy || it.autoUpdate) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Validates a freshly fetched remote profile: fast-paths native libbox checkConfig() for plain
     * sing-box JSON, and falls back to ConfigCompiler when the subscription uses YAML/JSONC, legacy
     * `stack: "gvisor"`/`"mixed"`, or depends on enabled overrides to produce a valid 1.15 config.
     */
    suspend fun validateRemoteProfileContent(
        profileId: Long?,
        rawContent: String,
    ) {
        val directErr = try {
            checkConfig(rawContent)
            return
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            e
        }
        val overrides = if (!Settings.disableAllOverrides) {
            try {
                OverrideManager.listEnabledForProfile(profileId ?: OverrideItem.SCOPE_GLOBAL).map { item ->
                    OverrideEntry(item, OverrideManager.readContent(item))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                emptyList()
            }
        } else {
            emptyList()
        }
        val runMode = Settings.runMode
        val tunParams = buildRuntimeTunParams(
            runMode = runMode,
            ensureTunInbound = runMode == ServiceMode.VPN,
            ensureLocalProxyInbound = runMode == ServiceMode.ROOT_TUN && shouldEnsureRootLocalProxy(),
        )
        val compiled = ConfigCompiler.compile(
            rawConfig = rawContent,
            overrides = overrides,
            tunParams = tunParams,
            disableAllOverrides = Settings.disableAllOverrides,
            prettyPrint = false,
            validator = { checkConfig(it) },
        )
        if (compiled.error != null) {
            throw IllegalArgumentException(compiled.error, directErr)
        }
    }

    fun extractLocalProxyEndpoint(config: JsonObject): Pair<String, Int>? {
        val inbounds = config["inbounds"] as? JsonArray ?: return null
        return inbounds.firstNotNullOfOrNull { elem ->
            val inb = elem as? JsonObject ?: return@firstNotNullOfOrNull null
            val type = (inb["type"] as? JsonPrimitive)?.contentOrNull
            val listenPort = (inb["listen_port"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0
            val usersElem = inb["users"]
            val hasUsers = (usersElem as? JsonArray)?.isNotEmpty() == true || usersElem is JsonObject
            val tlsEnabled = ((inb["tls"] as? JsonObject)?.get("enabled") as? JsonPrimitive)?.booleanOrNull == true
            if ((type == "mixed" || type == "http") && listenPort in 1..65535 && !hasUsers && !tlsEnabled) {
                val rawListen = (inb["listen"] as? JsonPrimitive)?.contentOrNull.orEmpty().trim()
                val host = when (rawListen) {
                    "", "0.0.0.0", "::", "[::]" -> "127.0.0.1"
                    else -> rawListen.removeSurrounding("[", "]")
                }
                host to listenPort
            } else {
                null
            }
        }
    }

    fun extractLocalProxyEndpoint(rawContent: String): Pair<String, Int>? {
        // Lightweight keyword pre-check avoids parsing profiles with no mixed/http inbound,
        // and parses the DOM at most once (instead of parsing twice via hasLocalProxyInbound).
        if (!rawContent.contains("mixed") && !rawContent.contains("http")) return null
        return runCatching {
            extractLocalProxyEndpoint(YamlJsonCodec.parseConfigToJsonObject(rawContent))
        }.getOrNull()
    }

    fun hasLocalProxyInbound(rawContent: String): Boolean {
        if (
            !rawContent.contains("mixed") &&
            !rawContent.contains("http") &&
            !rawContent.contains("socks")
        ) {
            return false
        }
        return runCatching {
            val obj = YamlJsonCodec.parseConfigToJsonObject(rawContent)
            val inbounds = obj["inbounds"] as? JsonArray ?: return@runCatching false
            inbounds.any { elem ->
                val type = ((elem as? JsonObject)?.get("type") as? JsonPrimitive)?.contentOrNull
                type == "mixed" || type == "http" || type == "socks"
            }
        }.getOrDefault(false)
    }

    fun extractRuleSetTagsFromConfig(config: JsonObject): List<String> {
        val routeObj = config["route"] as? JsonObject ?: return emptyList()
        val ruleSets = routeObj["rule_set"] as? JsonArray ?: return emptyList()
        val tags = LinkedHashSet<String>()
        for (elem in ruleSets) {
            val obj = elem as? JsonObject ?: continue
            when (val tagElem = obj["tag"]) {
                is JsonPrimitive -> tagElem.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let(tags::add)
                is JsonArray -> {
                    for (item in tagElem) {
                        (item as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let(tags::add)
                    }
                }
                else -> {}
            }
        }
        return tags.toList().sorted()
    }

    suspend fun discoverActiveProfileRuleSetTags(): List<String> {
        val selectedId = Settings.selectedProfile
        if (selectedId == -1L) return emptyList()
        val profile = ProfileManager.get(selectedId) ?: return emptyList()
        val raw = runCatching { File(profile.typed.path).readText() }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: return emptyList()
        val overrides = if (Settings.disableAllOverrides) {
            emptyList()
        } else {
            OverrideManager.listEnabledForProfile(profile.id).map { item ->
                OverrideEntry(item, OverrideManager.readContent(item))
            }
        }
        val compiled = try {
            ConfigCompiler.compile(
                rawConfig = raw,
                overrides = overrides,
                tunParams = RuntimeTunParams(runMode = Settings.runMode),
                disableAllOverrides = Settings.disableAllOverrides,
                prettyPrint = false,
                validator = null,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        val parsed = compiled?.compiledObject
            ?: compiled?.compiledJson?.takeIf { it.isNotBlank() }?.let {
                runCatching { YamlJsonCodec.parseConfigToJsonObject(it) }.getOrNull()
            } ?: runCatching { YamlJsonCodec.parseConfigToJsonObject(raw) }.getOrNull()
            ?: return emptyList()
        return extractRuleSetTagsFromConfig(parsed)
    }

    fun discoverNetworkInterfaces(): List<String> = runCatching {
        val all = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        all.mapNotNull { it.name?.trim()?.takeIf { name -> name.isNotEmpty() } }
            .filterNot { name ->
                name == "lo" ||
                    name.startsWith("tun") ||
                    name.startsWith("dummy") ||
                    name.startsWith("ip_vti") ||
                    name.startsWith("ip6_vti") ||
                    name.startsWith("sit") ||
                    name.startsWith("gre") ||
                    name.startsWith("ip6tnl")
            }
            .distinct()
            .sortedWith(
                compareBy<String>(
                    {
                        when {
                            it.startsWith("wlan") || it.startsWith("ap") || it.startsWith("swlan") -> 0
                            it.startsWith("rndis") || it.startsWith("usb") || it.startsWith("ncm") -> 1
                            it.startsWith("eth") || it.startsWith("en") -> 2
                            it.startsWith("rmnet") || it.startsWith("ccmni") -> 3
                            else -> 4
                        }
                    },
                    { it },
                ),
            )
    }.getOrDefault(emptyList())

    suspend fun compileEffectivePreview(context: Context): EffectivePreviewResult = try {
        val selectedId = Settings.selectedProfile
        if (selectedId == -1L) {
            EffectivePreviewResult(error = context.getString(R.string.error_empty_configuration))
        } else {
            val profile = ProfileManager.get(selectedId)
            if (profile == null) {
                EffectivePreviewResult(error = context.getString(R.string.error_empty_configuration))
            } else {
                val raw = File(profile.typed.path).readText()
                if (raw.isBlank()) {
                    EffectivePreviewResult(
                        profileName = profile.name,
                        error = context.getString(R.string.error_empty_configuration),
                    )
                } else {
                    val overrides = OverrideManager.listEnabledForProfile(profile.id).map { item ->
                        OverrideEntry(item, OverrideManager.readContent(item))
                    }
                    val runMode = Settings.runMode
                    val resolvedUids = if (runMode == ServiceMode.ROOT_TUN && Settings.perAppProxyEnabled) {
                        // Use cached/best-effort UID lookup in preview so opening preview never blocks on
                        // or fails solely due to missing root authorization.
                        try {
                            RootPackageResolver.resolveUids(Settings.getEffectivePerAppProxyList())
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            emptyList()
                        }
                    } else {
                        emptyList()
                    }
                    val tunParams = buildRuntimeTunParams(
                        runMode = runMode,
                        packageName = context.packageName,
                        resolvedUids = resolvedUids,
                        includeVpnPerAppAndAutoRedirect = true,
                        ensureTunInbound = runMode == ServiceMode.VPN,
                        ensureLocalProxyInbound = runMode == ServiceMode.ROOT_TUN && shouldEnsureRootLocalProxy(),
                    )
                    val compiled = ConfigCompiler.compile(
                        rawConfig = raw,
                        overrides = overrides,
                        tunParams = tunParams,
                        disableAllOverrides = Settings.disableAllOverrides,
                        prettyPrint = true,
                        validator = { checkConfig(it) },
                    )
                    EffectivePreviewResult(
                        profileName = profile.name,
                        runMode = runMode,
                        compiledJson = compiled.compiledJson,
                        error = compiled.error,
                    )
                }
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        EffectivePreviewResult(error = e.message ?: e.toString())
    }
}

data class EffectivePreviewResult(
    val profileName: String = "",
    val runMode: String = "",
    val compiledJson: String = "",
    val error: String? = null,
)
