package io.nekohasekai.sfa.database

import android.os.Build
import androidx.room.Room
import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.BuildConfig
import io.nekohasekai.sfa.bg.ProxyService
import io.nekohasekai.sfa.bg.RootTunService
import io.nekohasekai.sfa.bg.VPNService
import io.nekohasekai.sfa.constant.Path
import io.nekohasekai.sfa.constant.ServiceMode
import io.nekohasekai.sfa.constant.SettingsKey
import io.nekohasekai.sfa.database.preference.KeyValueDatabase
import io.nekohasekai.sfa.database.preference.RoomPreferenceDataStore
import io.nekohasekai.sfa.ktx.boolean
import io.nekohasekai.sfa.ktx.int
import io.nekohasekai.sfa.ktx.long
import io.nekohasekai.sfa.ktx.map
import io.nekohasekai.sfa.ktx.string
import io.nekohasekai.sfa.ktx.stringSet
import io.nekohasekai.sfa.update.FDroidMirror
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch

object Settings {
    @OptIn(DelicateCoroutinesApi::class)
    private val instance by lazy {
        Application.application.getDatabasePath(Path.SETTINGS_DATABASE_PATH).parentFile?.mkdirs()
        Room.databaseBuilder(
            Application.application,
            KeyValueDatabase::class.java,
            Path.SETTINGS_DATABASE_PATH,
        ).fallbackToDestructiveMigration()
            .enableMultiInstanceInvalidation()
            .setQueryExecutor { GlobalScope.launch { it.run() } }
            .build()
    }
    val dataStore = RoomPreferenceDataStore { instance.keyValuePairDao() }
    var selectedProfile by dataStore.long(SettingsKey.SELECTED_PROFILE) { -1L }
    var serviceMode by dataStore.string(SettingsKey.SERVICE_MODE) { ServiceMode.VPN }
    var startedByUser by dataStore.boolean(SettingsKey.STARTED_BY_USER)

    var updateSource by dataStore.string(SettingsKey.UPDATE_SOURCE) { "github" }
    var checkUpdateEnabled by dataStore.boolean(SettingsKey.CHECK_UPDATE_ENABLED) { false }
    var updateCheckPrompted by dataStore.boolean(SettingsKey.UPDATE_CHECK_PROMPTED) { false }
    var updateTrack by dataStore.string(SettingsKey.UPDATE_TRACK) {
        val versionName = BuildConfig.VERSION_NAME.lowercase()
        if (versionName.contains("-alpha") ||
            versionName.contains("-beta") ||
            versionName.contains("-rc")
        ) {
            "beta"
        } else {
            "stable"
        }
    }
    var githubToken by dataStore.string(SettingsKey.GITHUB_TOKEN) { "" }
    var silentInstallEnabled by dataStore.boolean(SettingsKey.SILENT_INSTALL_ENABLED) { false }
    var silentInstallMethod by dataStore.string(SettingsKey.SILENT_INSTALL_METHOD) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            "PACKAGE_INSTALLER"
        } else {
            "SHIZUKU"
        }
    }
    var fdroidCustomMirrors by dataStore.stringSet(SettingsKey.FDROID_CUSTOM_MIRRORS) { emptySet() }
    var fdroidMirror: FDroidMirror
        get() {
            val url = dataStore.getString(SettingsKey.FDROID_MIRROR_URL) ?: return FDroidMirror.default
            FDroidMirror.builtin.firstOrNull { it.url == url }?.let { return it }
            fdroidCustomMirrors.asSequence().map(FDroidMirror::fromCustom).firstOrNull { it.url == url }?.let { return it }
            dataStore.remove(SettingsKey.FDROID_MIRROR_URL)
            return FDroidMirror.default
        }
        set(value) = dataStore.putString(SettingsKey.FDROID_MIRROR_URL, value.url)

    var autoUpdateEnabled by dataStore.boolean(SettingsKey.AUTO_UPDATE_ENABLED) { false }
    var dynamicNotification by dataStore.boolean(SettingsKey.DYNAMIC_NOTIFICATION) { true }
    var disableDeprecatedWarnings by dataStore.boolean(SettingsKey.DISABLE_DEPRECATED_WARNINGS) { false }
    var excludeFromRecents by dataStore.boolean(SettingsKey.EXCLUDE_FROM_RECENTS) { false }

    const val PER_APP_PROXY_DISABLED = 0
    const val PER_APP_PROXY_EXCLUDE = 1
    const val PER_APP_PROXY_INCLUDE = 2

    var autoRedirect by dataStore.boolean(SettingsKey.AUTO_REDIRECT) { false }
    var perAppProxyEnabled by dataStore.boolean(SettingsKey.PER_APP_PROXY_ENABLED) { false }
    var perAppProxyMode by dataStore.int(SettingsKey.PER_APP_PROXY_MODE) { PER_APP_PROXY_EXCLUDE }
    var perAppProxyList by dataStore.stringSet(SettingsKey.PER_APP_PROXY_LIST) { emptySet() }
    var perAppProxyManagedMode by dataStore.boolean(SettingsKey.PER_APP_PROXY_MANAGED_MODE) { false }
    var perAppProxyManagedList by dataStore.stringSet(SettingsKey.PER_APP_PROXY_MANAGED_LIST) { emptySet() }

    const val PACKAGE_QUERY_MODE_SHIZUKU = "SHIZUKU"
    const val PACKAGE_QUERY_MODE_ROOT = "ROOT"
    var perAppProxyPackageQueryMode by dataStore.string(SettingsKey.PER_APP_PROXY_PACKAGE_QUERY_MODE) { PACKAGE_QUERY_MODE_SHIZUKU }

    fun getEffectivePerAppProxyMode(): Int = if (perAppProxyManagedMode) {
        PER_APP_PROXY_EXCLUDE
    } else {
        perAppProxyMode
    }

    fun getEffectivePerAppProxyList(): Set<String> = if (perAppProxyManagedMode) {
        perAppProxyManagedList
    } else {
        perAppProxyList
    }

    var allowBypass by dataStore.boolean(SettingsKey.ALLOW_BYPASS) { false }
    var systemProxyEnabled by dataStore.boolean(SettingsKey.SYSTEM_PROXY_ENABLED) { true }

    // NaraBox P0 Run Mode & TUN / Override Settings
    var runMode by dataStore.string(SettingsKey.RUN_MODE) { ServiceMode.VPN }
    var coreLogLevel by dataStore.string(SettingsKey.CORE_LOG_LEVEL) { "" }
    var tunInterfaceName by dataStore.string(SettingsKey.TUN_INTERFACE_NAME) { "" }
    var tunAddresses by dataStore.stringSet(SettingsKey.TUN_ADDRESSES) { emptySet() }
    var tunMtu by dataStore.int(SettingsKey.TUN_MTU) { 0 }
    var tunIpv6Enabled by dataStore.boolean(SettingsKey.TUN_IPV6_ENABLED) { true }
    var tunStrictRoute by dataStore.boolean(SettingsKey.TUN_STRICT_ROUTE) { false }
    var tunBypassPrivateNetwork by dataStore.boolean(SettingsKey.TUN_BYPASS_PRIVATE_NETWORK) { false }
    var tunDnsMode by dataStore.string(SettingsKey.TUN_DNS_MODE) { "" }
    var tunDnsAddresses by dataStore.stringSet(SettingsKey.TUN_DNS_ADDRESSES) { emptySet() }
    var tunRouteAddresses by dataStore.stringSet(SettingsKey.TUN_ROUTE_ADDRESSES) { emptySet() }
    var tunRouteExcludeAddresses by dataStore.stringSet(SettingsKey.TUN_ROUTE_EXCLUDE_ADDRESSES) { emptySet() }

    private fun readOrderedTokens(orderedKey: String, legacyFallback: Set<String>): List<String> {
        val raw = dataStore.getString(orderedKey)
            ?: return legacyFallback.toList().sorted()
        return raw.split('\n').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    }

    private fun writeOrderedTokens(orderedKey: String, items: List<String>, writeLegacy: (Set<String>) -> Unit) {
        val cleaned = items.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        dataStore.putString(orderedKey, cleaned.joinToString("\n"))
        writeLegacy(cleaned.toSet())
    }

    var tunAddressesOrdered: List<String>
        get() = readOrderedTokens(SettingsKey.TUN_ADDRESSES_ORDERED, tunAddresses)
        set(value) = writeOrderedTokens(SettingsKey.TUN_ADDRESSES_ORDERED, value) { tunAddresses = it }

    var tunDnsAddressesOrdered: List<String>
        get() = readOrderedTokens(SettingsKey.TUN_DNS_ADDRESSES_ORDERED, tunDnsAddresses)
        set(value) = writeOrderedTokens(SettingsKey.TUN_DNS_ADDRESSES_ORDERED, value) { tunDnsAddresses = it }

    var tunRouteAddressesOrdered: List<String>
        get() = readOrderedTokens(SettingsKey.TUN_ROUTE_ADDRESSES_ORDERED, tunRouteAddresses)
        set(value) = writeOrderedTokens(SettingsKey.TUN_ROUTE_ADDRESSES_ORDERED, value) { tunRouteAddresses = it }

    var tunRouteExcludeAddressesOrdered: List<String>
        get() = readOrderedTokens(SettingsKey.TUN_ROUTE_EXCLUDE_ADDRESSES_ORDERED, tunRouteExcludeAddresses)
        set(value) = writeOrderedTokens(SettingsKey.TUN_ROUTE_EXCLUDE_ADDRESSES_ORDERED, value) { tunRouteExcludeAddresses = it }
    var tunAutoRedirect by dataStore.boolean(SettingsKey.TUN_AUTO_REDIRECT) { true }
    var tunRootBlockIpv6 by dataStore.boolean(SettingsKey.TUN_ROOT_BLOCK_IPV6) { false }
    var tunTcpMss by dataStore.int(SettingsKey.TUN_TCP_MSS) { 1160 }
    var tunRootLocalProxy by dataStore.boolean(SettingsKey.TUN_ROOT_LOCAL_PROXY) { true }
    var tunRootBypassDirect by dataStore.boolean(SettingsKey.TUN_ROOT_BYPASS_DIRECT) { false }
    var tunMultiQueue by dataStore.boolean(SettingsKey.TUN_MULTI_QUEUE) { false }
    var tunOverrideAndroidVpn by dataStore.boolean(SettingsKey.TUN_OVERRIDE_ANDROID_VPN) { false }
    var tunRootProcessPolicy by dataStore.string(SettingsKey.TUN_ROOT_PROCESS_POLICY) { "include" }
    var tunInterfaceFilterMode by dataStore.string(SettingsKey.TUN_INTERFACE_FILTER_MODE) { "" }
    var tunSharedInterfaces by dataStore.stringSet(SettingsKey.TUN_SHARED_INTERFACES) { emptySet() }
    var tunExcludeInterfaces by dataStore.stringSet(SettingsKey.TUN_EXCLUDE_INTERFACES) { emptySet() }
    var tunMacFilterMode by dataStore.string(SettingsKey.TUN_MAC_FILTER_MODE) { "" }
    var tunIncludeMacAddresses by dataStore.stringSet(SettingsKey.TUN_INCLUDE_MAC_ADDRESSES) { emptySet() }
    var tunExcludeMacAddresses by dataStore.stringSet(SettingsKey.TUN_EXCLUDE_MAC_ADDRESSES) { emptySet() }
    var tunBypassPorts by dataStore.stringSet(SettingsKey.TUN_BYPASS_PORTS) { emptySet() }
    var tunBypassPortsOrdered: List<String>
        get() = readOrderedTokens(SettingsKey.TUN_BYPASS_PORTS_ORDERED, tunBypassPorts)
        set(value) = writeOrderedTokens(SettingsKey.TUN_BYPASS_PORTS_ORDERED, value) { tunBypassPorts = it }
    var tunLoopbackAddresses by dataStore.stringSet(SettingsKey.TUN_LOOPBACK_ADDRESSES) { emptySet() }
    var tunLoopbackAddressesOrdered: List<String>
        get() = readOrderedTokens(SettingsKey.TUN_LOOPBACK_ADDRESSES_ORDERED, tunLoopbackAddresses)
        set(value) = writeOrderedTokens(SettingsKey.TUN_LOOPBACK_ADDRESSES_ORDERED, value) { tunLoopbackAddresses = it }
    var tunBypassRuleSetTags by dataStore.stringSet(SettingsKey.TUN_BYPASS_RULE_SET_TAGS) { emptySet() }
    var tunRouteRuleSetTags by dataStore.stringSet(SettingsKey.TUN_ROUTE_RULE_SET_TAGS) { emptySet() }
    var disableAllOverrides by dataStore.boolean(SettingsKey.DISABLE_ALL_OVERRIDES) { false }
    var customUserAgent by dataStore.string(SettingsKey.CUSTOM_USER_AGENT) { "" }
    var rootBootScriptEnabled by dataStore.boolean(SettingsKey.ROOT_BOOT_SCRIPT_ENABLED) { false }

    // NaraBox Network Performance Tuning (P1 & P2)
    var tunStack by dataStore.string(SettingsKey.TUN_STACK) { "" }
    var tunUdpMapping by dataStore.string(SettingsKey.TUN_UDP_MAPPING) { "" }
    var tunUdpFiltering by dataStore.string(SettingsKey.TUN_UDP_FILTERING) { "" }
    var tunUdpTimeout by dataStore.string(SettingsKey.TUN_UDP_TIMEOUT) { "" }
    var tunUdpNatMax by dataStore.int(SettingsKey.TUN_UDP_NAT_MAX) { 0 }
    var tunAppendHttpProxy by dataStore.boolean(SettingsKey.TUN_APPEND_HTTP_PROXY) { false }

    var dnsOptimisticEnabled by dataStore.boolean(SettingsKey.DNS_OPTIMISTIC_ENABLED) { false }
    var dnsOptimisticTimeout by dataStore.string(SettingsKey.DNS_OPTIMISTIC_TIMEOUT) { "3d" }
    var cacheStoreDns by dataStore.boolean(SettingsKey.CACHE_STORE_DNS) { false }
    var cacheStoreFakeIp by dataStore.boolean(SettingsKey.CACHE_STORE_FAKEIP) { false }
    var dnsReverseMapping by dataStore.boolean(SettingsKey.DNS_REVERSE_MAPPING) { false }
    var dnsClientSubnet by dataStore.string(SettingsKey.DNS_CLIENT_SUBNET) { "" }
    var dnsDisableCache by dataStore.boolean(SettingsKey.DNS_DISABLE_CACHE) { false }
    var dnsStrategy by dataStore.string(SettingsKey.DNS_STRATEGY) { "" }
    var dnsTimeout by dataStore.string(SettingsKey.DNS_TIMEOUT) { "" }
    var dnsCacheCapacity by dataStore.int(SettingsKey.DNS_CACHE_CAPACITY) { 0 }

    var routeNetworkStrategy by dataStore.string(SettingsKey.ROUTE_NETWORK_STRATEGY) { "" }
    var routeFallbackDelay by dataStore.string(SettingsKey.ROUTE_FALLBACK_DELAY) { "" }
    var routeFindProcess by dataStore.string(SettingsKey.ROUTE_FIND_PROCESS) { "" }
    var routeSniffMode by dataStore.string(SettingsKey.ROUTE_SNIFF_MODE) { "" }
    var routeSniffTimeout by dataStore.string(SettingsKey.ROUTE_SNIFF_TIMEOUT) { "" }

    var dialerTcpFastOpen by dataStore.boolean(SettingsKey.DIALER_TCP_FAST_OPEN) { false }
    var dialerTcpMultiPath by dataStore.boolean(SettingsKey.DIALER_TCP_MULTI_PATH) { false }
    var dialerUdpFragment by dataStore.boolean(SettingsKey.DIALER_UDP_FRAGMENT) { false }
    var dialerConnectTimeout by dataStore.string(SettingsKey.DIALER_CONNECT_TIMEOUT) { "" }
    var dialerTcpKeepAliveMode by dataStore.string(SettingsKey.DIALER_TCP_KEEP_ALIVE_MODE) { "" }

    fun resetNetworkTuning() {
        tunUdpMapping = ""
        tunUdpFiltering = ""
        tunUdpTimeout = ""
        tunUdpNatMax = 0
        tunAppendHttpProxy = false
        dnsOptimisticEnabled = false
        dnsOptimisticTimeout = "3d"
        cacheStoreDns = false
        cacheStoreFakeIp = false
        dnsReverseMapping = false
        dnsClientSubnet = ""
        dnsDisableCache = false
        dnsStrategy = ""
        dnsTimeout = ""
        dnsCacheCapacity = 0
        routeNetworkStrategy = ""
        routeFallbackDelay = ""
        routeFindProcess = ""
        routeSniffMode = ""
        routeSniffTimeout = ""
        dialerTcpFastOpen = false
        dialerTcpMultiPath = false
        dialerUdpFragment = false
        dialerConnectTimeout = ""
        dialerTcpKeepAliveMode = ""
    }

    var privilegeSettingsEnabled by dataStore.boolean(SettingsKey.PRIVILEGE_SETTINGS_ENABLED) { false }
    var privilegeSettingsList by dataStore.stringSet(SettingsKey.PRIVILEGE_SETTINGS_LIST) { emptySet() }
    var privilegeSettingsInterfaceRenameEnabled by dataStore.boolean(
        SettingsKey.PRIVILEGE_SETTINGS_INTERFACE_RENAME_ENABLED,
    ) { false }
    var privilegeSettingsInterfacePrefix by dataStore.string(SettingsKey.PRIVILEGE_SETTINGS_INTERFACE_PREFIX) { "wlan" }

    var oomKillerEnabled by dataStore.boolean(SettingsKey.OOM_KILLER_ENABLED) { false }
    var oomKillerDisabled by dataStore.boolean(SettingsKey.OOM_KILLER_DISABLED) { true }
    var oomMemoryLimitMB by dataStore.int(SettingsKey.OOM_MEMORY_LIMIT_MB) { 50 }

    var powerReportEnabled by dataStore.boolean(SettingsKey.POWER_REPORT_ENABLED) { false }

    var dashboardItemOrder by dataStore.string(SettingsKey.DASHBOARD_ITEM_ORDER) { "" }
    var dashboardDisabledItems by dataStore.stringSet(SettingsKey.DASHBOARD_DISABLED_ITEMS) { emptySet() }

    var activeRemoteServerId by dataStore.long(SettingsKey.ACTIVE_REMOTE_SERVER_ID) { 0L }
    var debugCliBackupEnabled by dataStore.boolean(SettingsKey.DEBUG_CLI_BACKUP_ENABLED) { false }

    // Tailscale SSH
    var tailscaleSSHRememberedUsernames by dataStore.map(SettingsKey.TAILSCALE_SSH_REMEMBERED_USERNAMES)
    var tailscaleSSHRememberedTerminalTypes by dataStore.map(SettingsKey.TAILSCALE_SSH_REMEMBERED_TERMINAL_TYPES)
    var tailscaleSSHQuickConnectPeers by dataStore.stringSet(SettingsKey.TAILSCALE_SSH_QUICK_CONNECT_PEERS)
    var tailscaleSSHLightTheme by dataStore.string(SettingsKey.TAILSCALE_SSH_LIGHT_THEME) { "Alabaster" }
    var tailscaleSSHDarkTheme by dataStore.string(SettingsKey.TAILSCALE_SSH_DARK_THEME) { "Afterglow" }
    var tailscaleSSHFontFamily by dataStore.string(SettingsKey.TAILSCALE_SSH_FONT_FAMILY)
    var tailscaleSSHFontSize by dataStore.int(SettingsKey.TAILSCALE_SSH_FONT_SIZE) { 14 }
    var tailscaleSSHCustomFontPath by dataStore.string(SettingsKey.TAILSCALE_SSH_CUSTOM_FONT_PATH)
    var tailscaleSSHLightConfig by dataStore.string(SettingsKey.TAILSCALE_SSH_LIGHT_CONFIG)
    var tailscaleSSHDarkConfig by dataStore.string(SettingsKey.TAILSCALE_SSH_DARK_CONFIG)
    var tailscaleSSHFontFollowTheme by dataStore.boolean(SettingsKey.TAILSCALE_SSH_FONT_FOLLOW_THEME) { true }

    var cachedUpdateInfo by dataStore.string(SettingsKey.CACHED_UPDATE_INFO) { "" }
    var cachedApkPath by dataStore.string(SettingsKey.CACHED_APK_PATH) { "" }
    var lastShownUpdateVersion by dataStore.int(SettingsKey.LAST_SHOWN_UPDATE_VERSION) { 0 }

    fun serviceClass(): Class<*> = when (serviceMode) {
        ServiceMode.VPN -> VPNService::class.java
        ServiceMode.ROOT_TUN -> RootTunService::class.java
        else -> ProxyService::class.java
    }

    suspend fun rebuildServiceMode() {
        val newMode = detectServiceMode()
        if (serviceMode != newMode) {
            serviceMode = newMode
        }
    }

    suspend fun detectServiceMode(): String {
        // NaraBox exposes an explicit Run Mode switch (VPN Service / TUN Root); honor it
        // instead of silently downgrading VPN selection to NORMAL ProxyService when a
        // profile lacks a tun inbound (BoxService injects a TUN inbound in that case).
        return when (runMode) {
            ServiceMode.ROOT_TUN -> ServiceMode.ROOT_TUN
            ServiceMode.NORMAL -> ServiceMode.NORMAL
            else -> ServiceMode.VPN
        }
    }
}
