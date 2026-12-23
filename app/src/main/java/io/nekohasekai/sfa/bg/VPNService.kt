package io.nekohasekai.sfa.bg

import android.content.Intent
import android.content.pm.PackageManager.NameNotFoundException
import android.net.IpPrefix
import android.net.ProxyInfo
import android.net.VpnService
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.annotation.RequiresApi
import io.nekohasekai.libbox.DNSModeDisabled
import io.nekohasekai.libbox.Notification
import io.nekohasekai.libbox.RoutePrefix
import io.nekohasekai.libbox.TunOptions
import io.nekohasekai.sfa.database.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.net.InetAddress

class VPNService :
    VpnService(),
    PlatformInterfaceWrapper {
    companion object {
        private const val TAG = "VPNService"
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
        service.onDestroy()
    }

    override fun onRevoke() {
        runBlocking {
            withContext(Dispatchers.Main) {
                service.onRevoke()
            }
        }
    }

    override fun autoDetectInterfaceControl(fd: Int) {
        protect(fd)
    }

    var systemProxyAvailable = false
    var systemProxyEnabled = false

    override fun openTun(options: TunOptions): Int {
        if (prepare(this) != null) error("android: missing vpn permission")

        val builder =
            Builder()
                .setSession("NaraBox")
                .setMtu(options.mtu)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }

        if (Settings.allowBypass) {
            builder.allowBypass()
        }

        val inet4Address = options.inet4Address
        for (address in inet4Address) {
            builder.tryAddAddress(address)
        }

        val inet6Address = options.inet6Address
        for (address in inet6Address) {
            builder.tryAddAddress(address)
        }

        if (options.autoRoute) {
            if (options.dnsMode != DNSModeDisabled) {
                for (dnsServer in options.dnsServerAddress) {
                    builder.tryAddDnsServer(dnsServer)
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val inet4RouteAddress = options.inet4RouteAddress
                if (inet4RouteAddress.isNotEmpty()) {
                    for (address in inet4RouteAddress) {
                        builder.tryAddRoute(address)
                    }
                } else if (inet4Address.isNotEmpty()) {
                    builder.addRoute("0.0.0.0", 0)
                }

                val inet6RouteAddress = options.inet6RouteAddress
                if (inet6RouteAddress.isNotEmpty()) {
                    for (address in inet6RouteAddress) {
                        builder.tryAddRoute(address)
                    }
                } else if (inet6Address.isNotEmpty()) {
                    builder.addRoute("::", 0)
                }

                for (address in options.inet4RouteExcludeAddress) {
                    builder.tryAddRoute(address, exclude = true)
                }

                for (address in options.inet6RouteExcludeAddress) {
                    builder.tryAddRoute(address, exclude = true)
                }
            } else {
                for (address in options.inet4RouteRange) {
                    builder.tryAddRouteLegacy(address)
                }

                for (address in options.inet6RouteRange) {
                    builder.tryAddRouteLegacy(address)
                }
            }

            for (nextPackage in options.includePackage) {
                try {
                    builder.addAllowedApplication(nextPackage)
                    Log.d("VPNService", "addAllowedApplication: $nextPackage")
                } catch (e: NameNotFoundException) {
                    Log.e("VPNService", "addAllowedApplication failed", e)
                }
            }

            for (nextPackage in options.excludePackage) {
                try {
                    builder.addDisallowedApplication(nextPackage)
                    Log.d("VPNService", "addDisallowedApplication: $nextPackage")
                } catch (e: NameNotFoundException) {
                    Log.e("VPNService", "addDisallowedApplication failed", e)
                }
            }
        }

        if (options.httpProxyEnabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            systemProxyAvailable = true
            systemProxyEnabled = Settings.systemProxyEnabled
            if (systemProxyEnabled) {
                builder.setHttpProxy(
                    ProxyInfo.buildDirectProxy(
                        options.httpProxyServer,
                        options.httpProxyServerPort,
                        options.httpProxyBypassDomain,
                    ),
                )
            }
        } else {
            systemProxyAvailable = false
            systemProxyEnabled = false
        }

        val pfd =
            builder.establish() ?: error("android: the application is not prepared or is revoked")
        service.fileDescriptor = pfd
        return pfd.fd
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun RoutePrefix.toIpPrefix() = IpPrefix(InetAddress.getByName(address), prefix)

    // VpnService.Builder throws IllegalArgumentException("Bad address") for loopback/any
    // addresses or invalid prefixes. Skip offending entries with a log instead of aborting
    // the whole VPN start (e.g. a profile route_exclude_address containing 127.0.0.0/8).
    private fun VpnService.Builder.tryAddAddress(address: RoutePrefix) {
        try {
            addAddress(address.address, address.prefix)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "skip invalid tun address ${address.address}/${address.prefix}: ${e.message}")
        }
    }

    private fun VpnService.Builder.tryAddDnsServer(dnsServer: String) {
        try {
            addDnsServer(dnsServer)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "skip invalid tun dns server $dnsServer: ${e.message}")
        }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun VpnService.Builder.tryAddRoute(address: RoutePrefix, exclude: Boolean = false) {
        try {
            val prefix = address.toIpPrefix()
            if (exclude) excludeRoute(prefix) else addRoute(prefix)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "skip invalid tun route ${address.address}/${address.prefix}: ${e.message}")
        }
    }

    private fun VpnService.Builder.tryAddRouteLegacy(address: RoutePrefix) {
        try {
            addRoute(address.address, address.prefix)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "skip invalid tun route ${address.address}/${address.prefix}: ${e.message}")
        }
    }

    override fun sendNotification(notification: Notification) = service.sendNotification(notification)

    override fun cancelNotification(identifier: String, typeID: Int) = service.cancelNotification(identifier, typeID)
}
