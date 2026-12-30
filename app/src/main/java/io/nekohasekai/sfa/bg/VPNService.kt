package io.nekohasekai.sfa.bg

import android.content.Intent
import android.net.InetAddresses
import android.net.IpPrefix
import android.net.Network
import android.net.ProxyInfo
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresApi
import io.nekohasekai.libbox.DNSModeDisabled
import io.nekohasekai.libbox.Notification
import io.nekohasekai.libbox.RoutePrefix
import io.nekohasekai.libbox.TunOptions
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.override.RuntimeTunInjector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicLong

class VPNService :
    VpnService(),
    PlatformInterfaceWrapper {
    internal sealed interface UnderlyingNetworkMode {
        data object FollowSystemDefault : UnderlyingNetworkMode

        data object Offline : UnderlyingNetworkMode

        data class Explicit(val network: Network) : UnderlyingNetworkMode
    }

    companion object {
        private const val TAG = "VPNService"
        private const val OFFLINE_UNDERLYING_DEBOUNCE_MS = 3_000L
        private const val FD_GUARD_LOG_COOLDOWN_MS = 5_000L
        private const val MIN_FD_WATERMARK = 256

        @Volatile
        var activeHttpProxy: Pair<String, Int>? = null

        private val fdLimitWatermark: Int by lazy {
            val softLimit = runCatching {
                parseSoftNoFileLimit(File("/proc/self/limits").readText())
            }.getOrNull() ?: return@lazy 0
            computeFdWatermark(softLimit)
        }

        internal fun parseSoftNoFileLimit(limitsContent: String): Int? {
            for (line in limitsContent.lineSequence()) {
                val trimmed = line.trim()
                if (!trimmed.startsWith("Max open files")) continue
                val remainder = trimmed.removePrefix("Max open files").trim()
                val firstToken = remainder.split(Regex("\\s+")).firstOrNull() ?: return null
                if (firstToken.equals("unlimited", ignoreCase = true)) return null
                return firstToken.toIntOrNull()?.takeIf { it > 0 }
            }
            return null
        }

        internal fun computeFdWatermark(softLimit: Int): Int {
            if (softLimit <= MIN_FD_WATERMARK) return 0
            val computed = ((softLimit.toLong() * 3L) / 4L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            return maxOf(MIN_FD_WATERMARK, computed)
        }

        internal fun resolveUnderlyingNetworkMode(
            sdkInt: Int,
            defaultNetwork: Network?,
        ): UnderlyingNetworkMode = when {
            defaultNetwork == null -> UnderlyingNetworkMode.Offline
            sdkInt == Build.VERSION_CODES.P -> UnderlyingNetworkMode.Explicit(defaultNetwork)
            else -> UnderlyingNetworkMode.FollowSystemDefault
        }

        internal fun isAddressWithinPrefixes(address: String, prefixes: List<RoutePrefix>): Boolean {
            val trimmed = address.trim()
            if (trimmed.isEmpty()) return false
            return prefixes.any { prefix ->
                RuntimeTunInjector.cidrsOverlap("${prefix.address}/${prefix.prefix}", trimmed)
            }
        }
    }

    private val service = BoxService(this, this)
    private val underlyingScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val underlyingLock = Any()
    private val underlyingSyncRequests = Channel<Unit>(Channel.CONFLATED)

    @Volatile
    private var isVpnEstablished = false

    @Volatile
    private var appliedUnderlyingMode: UnderlyingNetworkMode? = null
    private var tunnelGeneration: Long = 0L
    private var offlineSinceElapsedMs: Long = 0L
    private var offlineDebounceJob: Job? = null
    private val underlyingObserver: (Network?) -> Unit = { _ ->
        underlyingSyncRequests.trySend(Unit)
    }
    private val lastFdGuardLogAtMs = AtomicLong(0L)

    init {
        underlyingScope.launch {
            for (ignored in underlyingSyncRequests) {
                processUnderlyingNetworkSync()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int) = service.onStartCommand()

    override fun onBind(intent: Intent): IBinder {
        val binder = super.onBind(intent)
        if (binder != null) {
            return binder
        }
        return service.onBind()
    }

    override fun onDestroy() {
        onTunnelClosed()
        underlyingSyncRequests.close()
        underlyingScope.cancel()
        activeHttpProxy = null
        service.onDestroy()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        service.onTrimMemory(level)
    }

    override fun onRevoke() {
        onTunnelClosed()
        // May be called on a binder thread; BoxService.stopService touches LiveData on main.
        // Post instead of runBlocking so a main-thread callback cannot deadlock.
        Handler(Looper.getMainLooper()).post { service.onRevoke() }
    }

    internal fun onTunnelClosed() {
        synchronized(underlyingLock) {
            tunnelGeneration++
            isVpnEstablished = false
            appliedUnderlyingMode = null
            offlineSinceElapsedMs = 0L
            offlineDebounceJob?.cancel()
            offlineDebounceJob = null
        }
        DefaultNetworkMonitor.clearUnderlyingNetworkObserver(underlyingObserver)
    }

    private fun processUnderlyingNetworkSync() {
        if (!isVpnEstablished) return
        // Always read the current defaultNetwork fresh so out-of-order callbacks cannot apply a stale Network.
        val currentNetwork = DefaultNetworkMonitor.defaultNetwork
        val targetMode = resolveUnderlyingNetworkMode(Build.VERSION.SDK_INT, currentNetwork)
        val syncPlan: Pair<UnderlyingNetworkMode, Long>? = synchronized(underlyingLock) {
            if (!isVpnEstablished) return
            val gen = tunnelGeneration
            if (targetMode is UnderlyingNetworkMode.Offline) {
                if (appliedUnderlyingMode == UnderlyingNetworkMode.Offline) return
                val now = SystemClock.elapsedRealtime()
                if (offlineSinceElapsedMs == 0L) {
                    offlineSinceElapsedMs = now
                }
                val elapsed = now - offlineSinceElapsedMs
                if (elapsed < OFFLINE_UNDERLYING_DEBOUNCE_MS) {
                    if (offlineDebounceJob?.isActive != true) {
                        val remainingMs = (OFFLINE_UNDERLYING_DEBOUNCE_MS - elapsed).coerceAtLeast(50L)
                        // Never call setUnderlyingNetworks directly from the timer coroutine:
                        // feed back into underlyingSyncRequests so ALL underlying-network IPCs
                        // execute serially on the single consumer coroutine without racing
                        // a concurrent Wi-Fi/cellular recovery.
                        offlineDebounceJob = underlyingScope.launch {
                            delay(remainingMs)
                            underlyingSyncRequests.trySend(Unit)
                        }
                    }
                    null
                } else {
                    offlineDebounceJob = null
                    UnderlyingNetworkMode.Offline to gen
                }
            } else {
                offlineSinceElapsedMs = 0L
                offlineDebounceJob?.cancel()
                offlineDebounceJob = null
                if (appliedUnderlyingMode == targetMode) null else targetMode to gen
            }
        }
        if (syncPlan != null) {
            applyUnderlyingModeSerialized(syncPlan.first, syncPlan.second)
        }
    }

    private fun applyUnderlyingModeSerialized(mode: UnderlyingNetworkMode, expectedGeneration: Long) {
        val stillValid = synchronized(underlyingLock) {
            isVpnEstablished && tunnelGeneration == expectedGeneration && appliedUnderlyingMode != mode
        }
        if (!stillValid) return
        if (mode is UnderlyingNetworkMode.Offline && DefaultNetworkMonitor.defaultNetwork != null) {
            // Physical network recovered right before IPC; queue a fresh sync pass instead.
            underlyingSyncRequests.trySend(Unit)
            return
        }
        val networks: Array<Network>? = when (mode) {
            UnderlyingNetworkMode.FollowSystemDefault -> null
            UnderlyingNetworkMode.Offline -> emptyArray()
            is UnderlyingNetworkMode.Explicit -> arrayOf(mode.network)
        }
        // Perform Binder IPC outside underlyingLock so main-thread onDestroy/onRevoke never stalls.
        val ok = runCatching {
            setUnderlyingNetworks(networks)
        }.onFailure {
            Log.w(TAG, "setUnderlyingNetworks($mode) failed: ${it.message}")
        }.isSuccess
        if (ok) {
            synchronized(underlyingLock) {
                if (isVpnEstablished && tunnelGeneration == expectedGeneration) {
                    appliedUnderlyingMode = mode
                }
            }
        }
    }

    override fun autoDetectInterfaceControl(fd: Int) {
        val watermark = fdLimitWatermark
        if (watermark > 0 && fd >= watermark) {
            val now = SystemClock.elapsedRealtime()
            val prev = lastFdGuardLogAtMs.get()
            if (now - prev >= FD_GUARD_LOG_COOLDOWN_MS && lastFdGuardLogAtMs.compareAndSet(prev, now)) {
                Log.w(TAG, "socket fd circuit breaker triggered: fd=$fd >= watermark=$watermark")
            }
            error("android: socket fd limit guard ($fd >= $watermark)")
        }
        protect(fd)
    }

    @Volatile
    var systemProxyAvailable = false

    @Volatile
    var systemProxyEnabled = false

    override fun openTun(options: TunOptions): Int {
        if (prepare(this) != null) error("android: missing vpn permission")

        val builder = Builder().setSession("NaraBox")
        if (options.mtu > 0) {
            try {
                builder.setMtu(options.mtu)
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "skip invalid tun mtu ${options.mtu}: ${e.message}")
            }
        } else {
            Log.w(TAG, "skip invalid tun mtu ${options.mtu}")
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }

        if (Settings.allowBypass) {
            builder.allowBypass()
        }

        var addedInet4 = false
        val inet4Address = options.inet4Address
        for (address in inet4Address) {
            if (builder.tryAddAddress(address)) addedInet4 = true
        }

        var addedInet6 = false
        val inet6Address = options.inet6Address
        for (address in inet6Address) {
            if (builder.tryAddAddress(address)) addedInet6 = true
        }
        var usedFallbackInet4 = false
        if (!addedInet4 && !addedInet6) {
            Log.w(TAG, "all tun addresses invalid, falling back to 172.19.0.1/30")
            addedInet4 = builder.tryAddAddress("172.19.0.1", 30)
            usedFallbackInet4 = addedInet4
        }

        if (options.autoRoute) {
            if (options.dnsMode != DNSModeDisabled) {
                for (dnsServer in options.dnsServerAddress) {
                    builder.tryAddDnsServer(dnsServer)
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val inet4RouteAddress = options.inet4RouteAddress
                var addedInet4Route = false
                for (address in inet4RouteAddress) {
                    if (builder.tryAddRoute(address)) addedInet4Route = true
                }
                if (!addedInet4Route && addedInet4) {
                    if (inet4RouteAddress.isNotEmpty()) {
                        Log.w(TAG, "all inet4 route_address entries invalid, falling back to 0.0.0.0/0")
                    }
                    builder.tryAddRouteString("0.0.0.0", 0)
                }

                val inet6RouteAddress = options.inet6RouteAddress
                var addedInet6Route = false
                for (address in inet6RouteAddress) {
                    if (builder.tryAddRoute(address)) addedInet6Route = true
                }
                if (!addedInet6Route && addedInet6) {
                    if (inet6RouteAddress.isNotEmpty()) {
                        Log.w(TAG, "all inet6 route_address entries invalid, falling back to ::/0")
                    }
                    builder.tryAddRouteString("::", 0)
                }

                for (address in options.inet4RouteExcludeAddress) {
                    builder.tryAddRoute(address, exclude = true)
                }

                for (address in options.inet6RouteExcludeAddress) {
                    builder.tryAddRoute(address, exclude = true)
                }
            } else {
                val inet4RouteRange = options.inet4RouteRange.toList()
                var addedInet4Range = false
                for (address in inet4RouteRange) {
                    if (builder.tryAddRouteLegacy(address)) addedInet4Range = true
                }
                if (!addedInet4Range && addedInet4 && (inet4RouteRange.isNotEmpty() || inet4Address.isEmpty() || usedFallbackInet4)) {
                    if (inet4RouteRange.isNotEmpty()) {
                        Log.w(TAG, "all legacy inet4 route_range entries invalid, falling back to 0.0.0.0/0")
                    }
                    builder.tryAddRouteString("0.0.0.0", 0)
                }

                val inet6RouteRange = options.inet6RouteRange.toList()
                var addedInet6Range = false
                for (address in inet6RouteRange) {
                    if (builder.tryAddRouteLegacy(address)) addedInet6Range = true
                }
                if (!addedInet6Range && addedInet6 && (inet6RouteRange.isNotEmpty() || inet6Address.isEmpty())) {
                    if (inet6RouteRange.isNotEmpty()) {
                        Log.w(TAG, "all legacy inet6 route_range entries invalid, falling back to ::/0")
                    }
                    builder.tryAddRouteString("::", 0)
                }
            }

            // Explicitly pin virtual TUN DNS host routes (/32 and /128) inside the TUN's own
            // address prefixes into the VPN table so private route_exclude_address (e.g.
            // 172.16.0.0/12 or fc00::/7) cannot exclude TUN DNS on API < 33 or API 33+.
            // Never pin external dns_address values outside the TUN subnet (e.g. 192.168.1.1).
            if (options.dnsMode != DNSModeDisabled) {
                val tunPrefixes = inet4Address + inet6Address
                for (dnsServer in options.dnsServerAddress) {
                    val isV6 = dnsServer.contains(':')
                    val withinTunPrefix = isAddressWithinPrefixes(dnsServer, tunPrefixes) ||
                        (usedFallbackInet4 && !isV6 && RuntimeTunInjector.cidrsOverlap("172.19.0.1/30", dnsServer))
                    if (((isV6 && addedInet6) || (!isV6 && addedInet4)) && withinTunPrefix) {
                        builder.tryAddRouteString(dnsServer, if (isV6) 128 else 32)
                    }
                }
            }

            val packagePlan =
                VpnPackagePolicy.resolve(
                    options.includePackage.toList(),
                    options.excludePackage.toList(),
                    currentUserId = Process.myUid() / 100_000,
                )
            if (packagePlan.droppedDisallowed.isNotEmpty()) {
                Log.w(
                    TAG,
                    "VpnService.Builder cannot mix allowed and disallowed packages; " +
                        "ignoring exclude_package: ${packagePlan.droppedDisallowed}",
                )
            }
            var addedAllowed = 0
            var addedNonSelfAllowed = 0
            val selfPackage = packageName
            val hasNonSelfAllowed = packagePlan.allowed.any { it != selfPackage }
            for (nextPackage in packagePlan.allowed) {
                if (builder.tryAddApplication(nextPackage, allow = true)) {
                    addedAllowed++
                    if (nextPackage != selfPackage) {
                        addedNonSelfAllowed++
                    }
                }
            }
            if (packagePlan.allowed.isNotEmpty() && (addedAllowed == 0 || (hasNonSelfAllowed && addedNonSelfAllowed == 0))) {
                error("None of the configured include_package apps are installed")
            }
            for (nextPackage in packagePlan.disallowed) {
                builder.tryAddApplication(nextPackage, allow = false)
            }
        }

        if (options.httpProxyEnabled) {
            val proxyHost = options.httpProxyServer
            val proxyPort = options.httpProxyServerPort
            val proxyValid = proxyHost.isNotBlank() && proxyPort in 1..65535
            activeHttpProxy = if (proxyValid) proxyHost to proxyPort else null
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                systemProxyAvailable = proxyValid
                systemProxyEnabled = proxyValid && Settings.systemProxyEnabled
                if (systemProxyEnabled) {
                    try {
                        builder.setHttpProxy(
                            ProxyInfo.buildDirectProxy(
                                proxyHost,
                                proxyPort,
                                options.httpProxyBypassDomain,
                            ),
                        )
                    } catch (e: Exception) {
                        Log.w(TAG, "skip invalid http proxy $proxyHost:$proxyPort: ${e.message}")
                        systemProxyEnabled = false
                    }
                } else if (!proxyValid) {
                    Log.w(TAG, "skip invalid http proxy $proxyHost:$proxyPort")
                }
            } else {
                systemProxyAvailable = false
                systemProxyEnabled = false
            }
        } else {
            systemProxyAvailable = false
            systemProxyEnabled = false
            activeHttpProxy = null
        }

        val pfd =
            builder.establish() ?: error("android: the application is not prepared or is revoked")
        service.replaceFileDescriptor(pfd)
        synchronized(underlyingLock) {
            tunnelGeneration++
            isVpnEstablished = true
            appliedUnderlyingMode = null
            offlineSinceElapsedMs = 0L
            offlineDebounceJob?.cancel()
            offlineDebounceJob = null
        }
        DefaultNetworkMonitor.setUnderlyingNetworkObserver(underlyingObserver)
        return pfd.fd
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun RoutePrefix.toIpPrefix() = IpPrefix(InetAddresses.parseNumericAddress(address), prefix)

    // VpnService.Builder throws IllegalArgumentException("Bad address") for loopback/any
    // addresses or invalid prefixes, and UnsupportedOperationException when allowed and
    // disallowed packages are mixed. Skip offending entries with a log instead of aborting
    // the whole VPN start (e.g. a profile route_exclude_address containing 127.0.0.0/8).
    private fun VpnService.Builder.tryAddAddress(address: RoutePrefix): Boolean = tryAddAddress(address.address, address.prefix)

    private fun VpnService.Builder.tryAddAddress(address: String, prefix: Int): Boolean = try {
        addAddress(address, prefix)
        true
    } catch (e: Exception) {
        Log.w(TAG, "skip invalid tun address $address/$prefix: ${e.message}")
        false
    }

    private fun VpnService.Builder.tryAddDnsServer(dnsServer: String) {
        try {
            addDnsServer(dnsServer)
        } catch (e: Exception) {
            Log.w(TAG, "skip invalid tun dns server $dnsServer: ${e.message}")
        }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun VpnService.Builder.tryAddRoute(address: RoutePrefix, exclude: Boolean = false): Boolean = try {
        val prefix = address.toIpPrefix()
        if (exclude) excludeRoute(prefix) else addRoute(prefix)
        true
    } catch (e: Exception) {
        Log.w(TAG, "skip invalid tun route ${address.address}/${address.prefix}: ${e.message}")
        false
    }

    private fun VpnService.Builder.tryAddRouteString(address: String, prefix: Int): Boolean = try {
        addRoute(address, prefix)
        true
    } catch (e: Exception) {
        Log.w(TAG, "skip invalid tun route $address/$prefix: ${e.message}")
        false
    }

    private fun VpnService.Builder.tryAddRouteLegacy(address: RoutePrefix): Boolean = tryAddRouteString(address.address, address.prefix)

    private fun VpnService.Builder.tryAddApplication(packageName: String, allow: Boolean): Boolean {
        val label = if (allow) "addAllowedApplication" else "addDisallowedApplication"
        return try {
            if (allow) addAllowedApplication(packageName) else addDisallowedApplication(packageName)
            Log.d(TAG, "$label: $packageName")
            true
        } catch (e: Exception) {
            Log.e(TAG, "$label failed for $packageName", e)
            false
        }
    }

    override fun sendNotification(notification: Notification) = service.sendNotification(notification)

    override fun cancelNotification(identifier: String, typeID: Int) = service.cancelNotification(identifier, typeID)
}
