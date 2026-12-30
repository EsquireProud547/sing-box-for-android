package io.nekohasekai.sfa.bg

import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import io.nekohasekai.libbox.InterfaceUpdateListenerRef
import io.nekohasekai.sfa.Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.NetworkInterface

object DefaultNetworkMonitor {

    private const val FALLBACK_POLL_INTERVAL_MS = 3_000L
    private val monitorScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    var defaultNetwork: Network? = null
    private val lock = Any()
    private val deliveryLock = Any()
    private var fallbackPollJob: Job? = null

    @Volatile
    private var listener: CloseableLease<InterfaceUpdateListenerRef>? = null
    private var lastNetwork: Network? = null
    private var lastInterfaceName: String? = null
    private var lastInterfaceIndex: Int = -1
    private var lastDnsSignature: List<String>? = null
    private var lastNonEmptyDnsSignature: List<String>? = null

    @Volatile
    private var underlyingNetworkObserver: ((Network?) -> Unit)? = null

    @Volatile
    private var dnsChangedObserver: (() -> Unit)? = null

    fun setUnderlyingNetworkObserver(observer: ((Network?) -> Unit)?) {
        synchronized(lock) {
            underlyingNetworkObserver = observer
        }
        observer?.invoke(defaultNetwork)
    }

    fun clearUnderlyingNetworkObserver(observer: (Network?) -> Unit) {
        synchronized(lock) {
            if (underlyingNetworkObserver === observer) {
                underlyingNetworkObserver = null
            }
        }
    }

    fun setDnsChangedObserver(observer: (() -> Unit)?) {
        synchronized(lock) {
            dnsChangedObserver = observer
        }
    }

    fun clearDnsChangedObserver(observer: () -> Unit) {
        synchronized(lock) {
            if (dnsChangedObserver === observer) {
                dnsChangedObserver = null
            }
        }
    }

    suspend fun start() {
        defaultNetwork = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Application.connectivity.activeNetwork?.takeUnless(::isVPN)
        } else {
            null
        }
        underlyingNetworkObserver?.invoke(defaultNetwork)
        DefaultNetworkListener.start(this) { rawNetwork ->
            val physical = rawNetwork?.takeUnless(::isVPN)
            defaultNetwork = physical
            underlyingNetworkObserver?.invoke(physical)
            checkDefaultInterfaceUpdate(physical)
        }
        if (DefaultNetworkListener.isFallback && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            startFallbackPolling()
        } else {
            stopFallbackPolling()
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            defaultNetwork = DefaultNetworkListener.get().takeUnless(::isVPN)
            underlyingNetworkObserver?.invoke(defaultNetwork)
        }
    }

    private fun startFallbackPolling() {
        val previous: Job?
        val job = monitorScope.launch {
            while (isActive) {
                delay(FALLBACK_POLL_INTERVAL_MS)
                val physical = runCatching {
                    Application.connectivity.activeNetwork?.takeUnless(::isVPN)
                }.getOrNull()
                val changed = defaultNetwork != physical
                defaultNetwork = physical
                if (changed) {
                    underlyingNetworkObserver?.invoke(physical)
                }
                checkDefaultInterfaceUpdate(physical)
            }
        }
        synchronized(lock) {
            previous = fallbackPollJob
            fallbackPollJob = job
        }
        previous?.cancel()
    }

    private fun stopFallbackPolling() {
        val job = synchronized(lock) {
            fallbackPollJob.also { fallbackPollJob = null }
        }
        job?.cancel()
    }

    private fun isVPN(network: Network): Boolean {
        val capabilities = Application.connectivity.getNetworkCapabilities(network)
        if (capabilities != null) {
            return capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }
        val iface = runCatching { Application.connectivity.getLinkProperties(network)?.interfaceName }.getOrNull()
        return iface != null && (iface.startsWith("tun") || iface.startsWith("narabox"))
    }

    suspend fun stop() {
        stopFallbackPolling()
        DefaultNetworkListener.stop(this)
        synchronized(lock) {
            defaultNetwork = null
            lastNetwork = null
            lastInterfaceName = null
            lastInterfaceIndex = -1
            lastDnsSignature = null
            lastNonEmptyDnsSignature = null
        }
    }

    suspend fun require(): Network {
        val network = defaultNetwork
        if (network != null) {
            return network
        }
        return DefaultNetworkListener.get()
    }

    fun setListener(listener: InterfaceUpdateListenerRef?) {
        val previous: CloseableLease<InterfaceUpdateListenerRef>?
        val current: CloseableLease<InterfaceUpdateListenerRef>?
        synchronized(lock) {
            previous = this.listener
            if (previous != null && previous.value === listener) {
                return
            }
            current = listener?.let(::CloseableLease)
            this.listener = current
            lastNetwork = null
            lastInterfaceName = null
            lastInterfaceIndex = -1
            lastDnsSignature = null
            lastNonEmptyDnsSignature = null
        }
        previous?.close()
        if (current != null) {
            checkDefaultInterfaceUpdate(defaultNetwork)
        }
    }

    private fun checkDefaultInterfaceUpdate(newNetwork: Network?) {
        val listener = listener ?: return
        if (newNetwork != null) {
            for (times in 0 until 10) {
                if (listener.isClosed) return
                val linkProperties = Application.connectivity.getLinkProperties(newNetwork)
                if (linkProperties == null) {
                    Thread.sleep(100)
                    continue
                }
                val name = linkProperties.interfaceName
                if (name == null) {
                    Thread.sleep(100)
                    continue
                }
                val dnsSignature = linkProperties.dnsServers
                    .mapNotNull { it.hostAddress }
                    .sorted()
                val unchanged = synchronized(lock) {
                    this.listener === listener &&
                        lastNetwork == newNetwork &&
                        lastInterfaceName == name &&
                        lastInterfaceIndex >= 0 &&
                        lastDnsSignature == dnsSignature
                }
                if (unchanged) {
                    return
                }
                val interfaceIndex = try {
                    NetworkInterface.getByName(name)?.index ?: run {
                        Thread.sleep(100)
                        continue
                    }
                } catch (e: Exception) {
                    Thread.sleep(100)
                    continue
                }
                synchronized(deliveryLock) {
                    var dnsChangedOnSameInterface = false
                    val shouldNotify = synchronized(lock) {
                        if (this.listener !== listener || listener.isClosed || defaultNetwork != newNetwork) {
                            false
                        } else if (
                            lastNetwork == newNetwork &&
                            lastInterfaceName == name &&
                            lastInterfaceIndex == interfaceIndex &&
                            lastDnsSignature == dnsSignature
                        ) {
                            false
                        } else {
                            val prevNonEmptyDns = lastNonEmptyDnsSignature
                            dnsChangedOnSameInterface =
                                lastNetwork == newNetwork &&
                                lastInterfaceName == name &&
                                lastInterfaceIndex == interfaceIndex &&
                                prevNonEmptyDns != null &&
                                dnsSignature.isNotEmpty() &&
                                prevNonEmptyDns != dnsSignature
                            lastNetwork = newNetwork
                            lastInterfaceName = name
                            lastInterfaceIndex = interfaceIndex
                            lastDnsSignature = dnsSignature
                            if (dnsSignature.isNotEmpty()) {
                                lastNonEmptyDnsSignature = dnsSignature
                            }
                            true
                        }
                    }
                    if (shouldNotify) {
                        listener.use { it.updateDefaultInterface(name, interfaceIndex, false, false) }
                        if (dnsChangedOnSameInterface) {
                            dnsChangedObserver?.invoke()
                        }
                    }
                }
                return
            }
        } else {
            synchronized(deliveryLock) {
                val alreadyCleared = synchronized(lock) {
                    if (this.listener !== listener || listener.isClosed || defaultNetwork != null) {
                        true
                    } else if (lastNetwork == null && lastInterfaceName == "" && lastInterfaceIndex == -1) {
                        true
                    } else {
                        lastNetwork = null
                        lastInterfaceName = ""
                        lastInterfaceIndex = -1
                        lastDnsSignature = null
                        lastNonEmptyDnsSignature = null
                        false
                    }
                }
                if (!alreadyCleared) {
                    listener.use { it.updateDefaultInterface("", -1, false, false) }
                }
            }
        }
    }
}

internal class CloseableLease<T : AutoCloseable>(val value: T) {
    private var active = 1

    @Volatile
    var isClosed = false
        private set

    fun <R> use(block: (T) -> R): R? {
        synchronized(this) {
            if (isClosed) return null
            active++
        }
        return try {
            block(value)
        } finally {
            val shouldClose = synchronized(this) {
                --active == 0
            }
            if (shouldClose) {
                value.close()
            }
        }
    }

    fun close() {
        val shouldClose = synchronized(this) {
            if (isClosed) return
            isClosed = true
            --active == 0
        }
        if (shouldClose) {
            value.close()
        }
    }
}
