package io.nekohasekai.sfa.bg

import android.content.Intent
import android.net.InetAddresses
import android.net.IpPrefix
import android.net.ProxyInfo
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.util.Log
import androidx.annotation.RequiresApi
import io.nekohasekai.libbox.DNSModeDisabled
import io.nekohasekai.libbox.Notification
import io.nekohasekai.libbox.RoutePrefix
import io.nekohasekai.libbox.TunOptions
import io.nekohasekai.sfa.database.Settings

class VPNService :
    VpnService(),
    PlatformInterfaceWrapper {
    companion object {
        private const val TAG = "VPNService"

        @Volatile
        var activeHttpProxy: Pair<String, Int>? = null
    }

    private val service = BoxService(this, this)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int) = service.onStartCommand()

    override fun onBind(intent: Intent): IBinder {
        val binder = super.onBind(intent)
        if (binder != null) {
            return binder
        }
        return service.onBind()
    }

    override fun onDestroy() {
        activeHttpProxy = null
        service.onDestroy()
    }

    override fun onRevoke() {
        // May be called on a binder thread; BoxService.stopService touches LiveData on main.
        // Post instead of runBlocking so a main-thread callback cannot deadlock.
        Handler(Looper.getMainLooper()).post { service.onRevoke() }
    }

    override fun autoDetectInterfaceControl(fd: Int) {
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
            for (nextPackage in packagePlan.allowed) {
                builder.tryAddApplication(nextPackage, allow = true)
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

    private fun VpnService.Builder.tryAddApplication(packageName: String, allow: Boolean) {
        val label = if (allow) "addAllowedApplication" else "addDisallowedApplication"
        try {
            if (allow) addAllowedApplication(packageName) else addDisallowedApplication(packageName)
            Log.d(TAG, "$label: $packageName")
        } catch (e: Exception) {
            Log.e(TAG, "$label failed for $packageName", e)
        }
    }

    override fun sendNotification(notification: Notification) = service.sendNotification(notification)

    override fun cancelNotification(identifier: String, typeID: Int) = service.cancelNotification(identifier, typeID)
}
