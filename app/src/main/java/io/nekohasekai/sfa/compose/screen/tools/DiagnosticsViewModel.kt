package io.nekohasekai.sfa.compose.screen.tools

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.nekohasekai.sfa.bg.ServiceTransitions
import io.nekohasekai.sfa.constant.ServiceMode
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.utils.DiagnosticRedaction
import io.nekohasekai.sfa.utils.ExitInfoClient
import io.nekohasekai.sfa.utils.ExitNetworkInfo
import io.nekohasekai.sfa.utils.HTTPClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL

@Immutable
data class DnsLookupEntry(
    val address: String,
    val isIpv6: Boolean,
    val isFakeIp: Boolean,
)

@Immutable
data class DnsLookupResult(
    val host: String,
    val elapsedMs: Long,
    val entries: List<DnsLookupEntry> = emptyList(),
    val error: String? = null,
)

@Immutable
data class ConnectivityProbeItem(
    val name: String,
    val url: String,
    val loading: Boolean = false,
    val reachable: Boolean? = null,
    val httpCode: Int? = null,
    val latencyMs: Long? = null,
    val error: String? = null,
)

@Immutable
data class DiagnosticsUiState(
    val exitInfo: ExitNetworkInfo? = null,
    val exitLoading: Boolean = false,
    val exitError: String? = null,
    val hideExitIp: Boolean = false,
    val dnsQuery: String = "www.google.com",
    val dnsLoading: Boolean = false,
    val dnsResult: DnsLookupResult? = null,
    val connectivityTesting: Boolean = false,
    val probes: List<ConnectivityProbeItem> = defaultProbes(),
) {
    companion object {
        fun defaultProbes(): List<ConnectivityProbeItem> = listOf(
            ConnectivityProbeItem("Google", "https://www.gstatic.com/generate_204"),
            ConnectivityProbeItem("Cloudflare", "https://cp.cloudflare.com/generate_204"),
            ConnectivityProbeItem("GitHub", "https://github.com/robots.txt"),
            ConnectivityProbeItem("Apple", "https://captive.apple.com/hotspot-detect.html"),
            ConnectivityProbeItem("Baidu", "https://www.baidu.com/favicon.ico"),
        )
    }
}

class DiagnosticsViewModel : ViewModel() {
    companion object {
        private const val PROBE_TIMEOUT_MS = 5_000

        /**
         * Identifies sing-box / Clash FakeIP addresses:
         * - IPv4 198.18.0.0/15 (198.18.x.x - 198.19.x.x)
         * - IPv6 2001:2::/48 (RFC 5180 benchmarking, sing-box 1.15 default)
         * - IPv6 fc00::/18 (legacy Clash/sing-box FakeIP range)
         */
        internal fun isFakeIpAddress(address: InetAddress): Boolean {
            val bytes = address.address
            if (bytes.size == 4) {
                val b0 = bytes[0].toInt() and 0xFF
                val b1 = bytes[1].toInt() and 0xFF
                return b0 == 198 && (b1 == 18 || b1 == 19)
            }
            if (bytes.size == 16) {
                val b0 = bytes[0].toInt() and 0xFF
                val b1 = bytes[1].toInt() and 0xFF
                val b2 = bytes[2].toInt() and 0xFF
                val b3 = bytes[3].toInt() and 0xFF
                val b4 = bytes[4].toInt() and 0xFF
                val b5 = bytes[5].toInt() and 0xFF
                // 2001:0002:0000::/48
                if (b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && b3 == 0x02 && b4 == 0x00 && b5 == 0x00) {
                    return true
                }
                // fc00::/18 -> first 16 bits 0xfc00, top 2 bits of byte[2] == 0
                if (b0 == 0xFC && b1 == 0x00 && (b2 and 0xC0) == 0) {
                    return true
                }
            }
            return false
        }
    }

    private val _uiState = MutableStateFlow(
        DiagnosticsUiState(exitInfo = ExitInfoClient.cachedInfo.value),
    )
    val uiState: StateFlow<DiagnosticsUiState> = _uiState.asStateFlow()

    private var exitJob: Job? = null
    private var dnsJob: Job? = null
    private var probeJob: Job? = null

    init {
        viewModelScope.launch {
            ExitInfoClient.cachedInfo.collect { info ->
                if (info != null) {
                    _uiState.update { it.copy(exitInfo = info, exitError = null) }
                }
            }
        }
    }

    fun toggleHideExitIp() {
        _uiState.update { it.copy(hideExitIp = !it.hideExitIp) }
    }

    fun refreshExitInfo() {
        exitJob?.cancel()
        exitJob = viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(exitLoading = true, exitError = null) }
            val result = ExitInfoClient.fetchExitInfo(forceRefresh = true)
            result.onSuccess { info ->
                _uiState.update { it.copy(exitInfo = info, exitLoading = false, exitError = null) }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        exitLoading = false,
                        exitError = DiagnosticRedaction.formatThrowable(err),
                    )
                }
            }
        }
    }

    fun updateDnsQuery(query: String) {
        _uiState.update { it.copy(dnsQuery = query) }
    }

    fun runDnsLookup(overrideHost: String? = null) {
        val raw = (overrideHost ?: _uiState.value.dnsQuery).trim()
            .removePrefix("https://")
            .removePrefix("http://")
            .substringBefore('/')
        val host = if (raw.count { it == ':' } == 1) raw.substringBefore(':') else raw.removeSurrounding("[", "]")
        if (host.isBlank()) return
        if (overrideHost != null) {
            _uiState.update { it.copy(dnsQuery = host) }
        }
        dnsJob?.cancel()
        dnsJob = viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(dnsLoading = true) }
            val startNs = System.nanoTime()
            val result = try {
                val addrs = InetAddress.getAllByName(host)
                val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
                val entries = addrs.mapNotNull { addr ->
                    val ipText = addr.hostAddress ?: return@mapNotNull null
                    DnsLookupEntry(
                        address = ipText,
                        isIpv6 = addr is Inet6Address,
                        isFakeIp = isFakeIpAddress(addr),
                    )
                }.sortedBy { if (it.isIpv6) 1 else 0 }
                DnsLookupResult(host = host, elapsedMs = elapsedMs, entries = entries)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
                DnsLookupResult(
                    host = host,
                    elapsedMs = elapsedMs,
                    error = DiagnosticRedaction.formatThrowable(e),
                )
            }
            _uiState.update { it.copy(dnsLoading = false, dnsResult = result) }
        }
    }

    fun runConnectivityProbes() {
        probeJob?.cancel()
        probeJob = viewModelScope.launch(Dispatchers.IO) {
            val targets = DiagnosticsUiState.defaultProbes()
            _uiState.update {
                it.copy(
                    connectivityTesting = true,
                    probes = targets.map { p -> p.copy(loading = true) },
                )
            }
            val proxy = resolveActiveLocalProxy()
            val deferred = targets.mapIndexed { index, target ->
                async {
                    val outcome = probeSingle(target, proxy)
                    _uiState.update { state ->
                        val next = state.probes.toMutableList()
                        if (index in next.indices) {
                            next[index] = outcome
                        }
                        state.copy(probes = next)
                    }
                    outcome
                }
            }
            deferred.awaitAll()
            _uiState.update { it.copy(connectivityTesting = false) }
        }
    }

    private fun resolveActiveLocalProxy(): Proxy? {
        if (!ServiceTransitions.isAnyServiceActive()) return null
        if (Settings.serviceMode != ServiceMode.NORMAL && Settings.serviceMode != ServiceMode.ROOT_TUN) {
            return null
        }
        val (host, port) = HTTPClient.resolveOptionalLocalProxyEndpoint() ?: return null
        return Proxy(Proxy.Type.HTTP, InetSocketAddress(host, port))
    }

    private fun probeSingle(target: ConnectivityProbeItem, proxy: Proxy?): ConnectivityProbeItem {
        val startNs = System.nanoTime()
        var conn: HttpURLConnection? = null
        return try {
            val url = URL(target.url)
            conn = (if (proxy != null) url.openConnection(proxy) else url.openConnection()) as HttpURLConnection
            conn.requestMethod = "GET"
            conn.connectTimeout = PROBE_TIMEOUT_MS
            conn.readTimeout = PROBE_TIMEOUT_MS
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("User-Agent", HTTPClient.defaultUserAgent)
            conn.connect()
            val code = conn.responseCode
            val latencyMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
            target.copy(
                loading = false,
                reachable = code in 200..399,
                httpCode = code,
                latencyMs = latencyMs,
                error = null,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            target.copy(
                loading = false,
                reachable = false,
                httpCode = null,
                latencyMs = null,
                error = DiagnosticRedaction.formatThrowable(e),
            )
        } finally {
            conn?.disconnect()
        }
    }
}
