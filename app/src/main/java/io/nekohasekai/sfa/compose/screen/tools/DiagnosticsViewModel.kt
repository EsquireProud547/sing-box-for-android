package io.nekohasekai.sfa.compose.screen.tools

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.nekohasekai.sfa.bg.PreflightCheckId
import io.nekohasekai.sfa.bg.PreflightFinding
import io.nekohasekai.sfa.bg.PreflightResult
import io.nekohasekai.sfa.bg.PreflightStatus
import io.nekohasekai.sfa.bg.RootTunPreflightChecker
import io.nekohasekai.sfa.bg.RootTunPreflightReport
import io.nekohasekai.sfa.constant.ServiceMode
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.override.RuntimeConfigHelper
import io.nekohasekai.sfa.override.RuntimeTunInjector
import io.nekohasekai.sfa.override.RuntimeTunParams
import io.nekohasekai.sfa.utils.DiagnosticRedaction
import io.nekohasekai.sfa.utils.ExitInfoClient
import io.nekohasekai.sfa.utils.ExitNetworkInfo
import io.nekohasekai.sfa.utils.HTTPClient
import io.nekohasekai.sfa.utils.ProbeRoutingKind
import io.nekohasekai.sfa.utils.ResolvedProbeRouting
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
import java.net.HttpURLConnection
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Proxy
import java.net.URL
import java.util.concurrent.atomic.AtomicLong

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
    val bypassedCore: Boolean = false,
)

@Immutable
data class ConnectivityProbeItem(
    val name: String,
    val url: String,
    val disallowRedirects: Boolean = false,
    val loading: Boolean = false,
    val reachable: Boolean? = null,
    val httpCode: Int? = null,
    val latencyMs: Long? = null,
    val error: String? = null,
)

@Immutable
data class DiagnosticsUiState(
    val routingKind: ProbeRoutingKind = ProbeRoutingKind.DIRECT_STOPPED,
    val activeServiceMode: String = "",
    val proxyEndpointLabel: String = "",
    val dnsBypassesCore: Boolean = false,
    val exitInfo: ExitNetworkInfo? = null,
    val exitLoading: Boolean = false,
    val exitError: String? = null,
    val hideExitIp: Boolean = false,
    val dnsQuery: String = "www.google.com",
    val dnsLoading: Boolean = false,
    val dnsResult: DnsLookupResult? = null,
    val connectivityTesting: Boolean = false,
    val probes: List<ConnectivityProbeItem> = defaultProbes(),
    val preflightLoading: Boolean = false,
    val preflightReport: RootTunPreflightReport? = null,
) {
    companion object {
        fun defaultProbes(): List<ConnectivityProbeItem> = listOf(
            ConnectivityProbeItem("Google", "https://www.gstatic.com/generate_204", disallowRedirects = true),
            ConnectivityProbeItem("Cloudflare", "https://cp.cloudflare.com/generate_204", disallowRedirects = true),
            ConnectivityProbeItem("GitHub", "https://github.com/robots.txt"),
            ConnectivityProbeItem("Apple", "https://captive.apple.com/hotspot-detect.html", disallowRedirects = true),
            ConnectivityProbeItem("Baidu", "https://www.baidu.com/favicon.ico"),
        )
    }
}

class DiagnosticsViewModel : ViewModel() {
    companion object {
        private const val PROBE_TIMEOUT_MS = 5_000
        private const val MAX_HTTPS_PROBE_REDIRECTS = 2
        private val SCHEME_PREFIX_REGEX = Regex("""^[a-zA-Z][a-zA-Z0-9+.-]*://""")

        /**
         * Extracts a clean hostname or IP literal from user input (handling uppercase/custom URL
         * schemes, `user:pass@` userinfo without leaking credentials, paths, query/fragment
         * parameters, `host:port`, and bracketed IPv6 `[2001:db8::1]:443`).
         */
        internal fun extractLookupHost(rawInput: String): String {
            var s = rawInput.trim()
            if (s.isEmpty()) return ""
            s = SCHEME_PREFIX_REGEX.replaceFirst(s, "")
            // Strip path, query, or fragment delimiters before inspecting authority.
            val cutIdx = s.indexOfAny(charArrayOf('/', '?', '#'))
            if (cutIdx >= 0) {
                s = s.substring(0, cutIdx)
            }
            // Strip any userinfo@ prefix so pasted subscription URLs never query or leak credentials.
            val atIdx = s.lastIndexOf('@')
            if (atIdx >= 0) {
                s = s.substring(atIdx + 1)
            }
            s = s.trim()
            if (s.isEmpty()) return ""
            if (s.startsWith('[')) {
                val closeBracket = s.indexOf(']')
                return if (closeBracket > 1) {
                    s.substring(1, closeBracket).substringBefore('%').trim()
                } else {
                    ""
                }
            }
            val colonCount = s.count { it == ':' }
            return when {
                colonCount == 0 -> s
                colonCount == 1 -> s.substringBefore(':').trim()
                else -> s.substringBefore('%').trim()
            }
        }

        internal fun isHttpStatusReachable(code: Int, disallowRedirects: Boolean): Boolean = if (disallowRedirects) {
            // Captive-portal detection endpoints (generate_204 / hotspot-detect) must NOT treat
            // HTTP 301/302/307 login redirects as reachable.
            code in 200..299
        } else {
            code in 200..299
        }

        internal fun computeDnsBypassesCore(
            routing: ResolvedProbeRouting,
            tunRootProcessPolicy: String,
            tunDnsMode: String,
            perAppProxyEnabled: Boolean,
            perAppProxyMode: Int,
        ): Boolean = when (routing.kind) {
            ProbeRoutingKind.DIRECT_STOPPED -> true
            ProbeRoutingKind.VPN_TUN -> false
            ProbeRoutingKind.LOCAL_PROXY, ProbeRoutingKind.MISSING_LOCAL_PROXY -> {
                routing.activeServiceMode == ServiceMode.NORMAL ||
                    (
                        routing.activeServiceMode == ServiceMode.ROOT_TUN &&
                            (
                                tunDnsMode == "disabled" ||
                                    tunRootProcessPolicy == RuntimeTunParams.ROOT_POLICY_EXCLUDE ||
                                    (
                                        perAppProxyEnabled &&
                                            perAppProxyMode == Settings.PER_APP_PROXY_INCLUDE &&
                                            tunRootProcessPolicy == RuntimeTunParams.ROOT_POLICY_DEFAULT
                                        )
                                )
                        )
            }
        }

        /**
         * Identifies sing-box / Clash FakeIP addresses:
         * - IPv4 198.18.0.0/15 (198.18.x.x - 198.19.x.x), including IPv4-mapped IPv6 `::ffff:198.18.x.x`
         * - IPv6 2001:2::/48 (RFC 5180 benchmarking, sing-box 1.15 default)
         * - IPv6 fc00::/18 (legacy Clash/sing-box FakeIP range)
         * - Any custom `fakeip` `inet4_range` / `inet6_range` configured in the active profile.
         */
        internal fun isFakeIpAddress(
            address: InetAddress,
            extraFakeIpCidrs: List<String> = emptyList(),
        ): Boolean {
            val bytes = address.address
            if (bytes.size == 4) {
                val b0 = bytes[0].toInt() and 0xFF
                val b1 = bytes[1].toInt() and 0xFF
                if (b0 == 198 && (b1 == 18 || b1 == 19)) return true
            } else if (bytes.size == 16) {
                val isV4Mapped = (0..9).all { bytes[it] == 0.toByte() } &&
                    bytes[10] == 0xFF.toByte() &&
                    bytes[11] == 0xFF.toByte()
                if (isV4Mapped) {
                    val b0 = bytes[12].toInt() and 0xFF
                    val b1 = bytes[13].toInt() and 0xFF
                    if (b0 == 198 && (b1 == 18 || b1 == 19)) return true
                } else {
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
            }
            if (extraFakeIpCidrs.isNotEmpty()) {
                val cleanIp = address.hostAddress?.substringBefore('%').orEmpty()
                if (cleanIp.isNotEmpty() && extraFakeIpCidrs.any { RuntimeTunInjector.cidrsOverlap(it, cleanIp) }) {
                    return true
                }
            }
            return false
        }
    }

    private val _uiState = MutableStateFlow(buildInitialUiState())
    val uiState: StateFlow<DiagnosticsUiState> = _uiState.asStateFlow()

    private var exitJob: Job? = null
    private var dnsJob: Job? = null
    private var probeJob: Job? = null
    private var preflightJob: Job? = null
    private val exitSeq = AtomicLong(0L)
    private val dnsSeq = AtomicLong(0L)
    private val probeSeq = AtomicLong(0L)

    init {
        viewModelScope.launch {
            ExitInfoClient.cachedInfo.collect { info ->
                val routing = HTTPClient.resolveActiveProbeRouting()
                val contextPrefix = "${routing.kind.name}|${routing.activeServiceMode}|${routing.endpointLabel}|"
                val matchingInfo = info?.takeIf { it.contextKey.isEmpty() || it.contextKey.startsWith(contextPrefix) }
                _uiState.update { state ->
                    applyRoutingSnapshot(state, routing).copy(
                        exitInfo = matchingInfo,
                        exitError = if (matchingInfo != null) null else state.exitError,
                    )
                }
            }
        }
    }

    private fun buildInitialUiState(): DiagnosticsUiState {
        val routing = HTTPClient.resolveActiveProbeRouting()
        val contextPrefix = "${routing.kind.name}|${routing.activeServiceMode}|${routing.endpointLabel}|"
        val cached = ExitInfoClient.cachedInfo.value
            ?.takeIf { it.contextKey.isEmpty() || it.contextKey.startsWith(contextPrefix) }
        return applyRoutingSnapshot(DiagnosticsUiState(exitInfo = cached), routing)
    }

    private fun computeDnsBypassesCore(routing: ResolvedProbeRouting): Boolean = computeDnsBypassesCore(
        routing = routing,
        tunRootProcessPolicy = Settings.tunRootProcessPolicy,
        tunDnsMode = Settings.tunDnsMode,
        perAppProxyEnabled = Settings.perAppProxyEnabled,
        perAppProxyMode = Settings.getEffectivePerAppProxyMode(),
    )

    private fun applyRoutingSnapshot(
        state: DiagnosticsUiState,
        routing: ResolvedProbeRouting = HTTPClient.resolveActiveProbeRouting(),
    ): DiagnosticsUiState = state.copy(
        routingKind = routing.kind,
        activeServiceMode = routing.activeServiceMode,
        proxyEndpointLabel = routing.endpointLabel,
        dnsBypassesCore = computeDnsBypassesCore(routing),
    )

    fun refreshRoutingStatus() {
        _uiState.update { applyRoutingSnapshot(it) }
    }

    fun toggleHideExitIp() {
        _uiState.update { it.copy(hideExitIp = !it.hideExitIp) }
    }

    fun refreshExitInfo() {
        exitJob?.cancel()
        val reqId = exitSeq.incrementAndGet()
        exitJob = viewModelScope.launch(Dispatchers.IO) {
            val routing = HTTPClient.resolveActiveProbeRouting()
            _uiState.update { applyRoutingSnapshot(it, routing).copy(exitLoading = true, exitError = null) }
            val result = ExitInfoClient.fetchExitInfo(forceRefresh = true)
            if (exitSeq.get() != reqId) return@launch
            result.onSuccess { info ->
                _uiState.update { it.copy(exitInfo = info, exitLoading = false, exitError = null) }
            }.onFailure { err ->
                if (err is CancellationException) throw err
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
        val host = extractLookupHost(overrideHost ?: _uiState.value.dnsQuery)
        if (host.isBlank()) return
        _uiState.update { it.copy(dnsQuery = host) }
        dnsJob?.cancel()
        val reqId = dnsSeq.incrementAndGet()
        dnsJob = viewModelScope.launch(Dispatchers.IO) {
            val routing = HTTPClient.resolveActiveProbeRouting()
            val bypassedCore = computeDnsBypassesCore(routing)
            _uiState.update { applyRoutingSnapshot(it, routing).copy(dnsLoading = true) }
            val extraFakeIpCidrs = RuntimeConfigHelper.discoverActiveFakeIpCidrs()
            val startNs = System.nanoTime()
            val result = try {
                val addrs = InetAddress.getAllByName(host)
                val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
                val entries = addrs.mapNotNull { addr ->
                    val ipText = addr.hostAddress?.substringBefore('%') ?: return@mapNotNull null
                    DnsLookupEntry(
                        address = ipText,
                        isIpv6 = addr is Inet6Address,
                        isFakeIp = isFakeIpAddress(addr, extraFakeIpCidrs),
                    )
                }.distinctBy { it.address }.sortedBy { if (it.isIpv6) 1 else 0 }
                DnsLookupResult(
                    host = host,
                    elapsedMs = elapsedMs,
                    entries = entries,
                    bypassedCore = bypassedCore,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
                DnsLookupResult(
                    host = host,
                    elapsedMs = elapsedMs,
                    error = DiagnosticRedaction.formatThrowable(e),
                    bypassedCore = bypassedCore,
                )
            }
            if (dnsSeq.get() != reqId) return@launch
            _uiState.update { it.copy(dnsLoading = false, dnsResult = result) }
        }
    }

    fun runRootTunPreflight() {
        preflightJob?.cancel()
        preflightJob = viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(preflightLoading = true) }
            val report = try {
                RootTunPreflightChecker.runPreflight()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                RootTunPreflightReport(
                    result = PreflightResult.INCONCLUSIVE,
                    findings = listOf(
                        PreflightFinding(
                            id = PreflightCheckId.ROOT_ACCESS,
                            status = PreflightStatus.UNKNOWN,
                            required = true,
                            detail = DiagnosticRedaction.formatThrowable(e),
                        ),
                    ),
                )
            }
            _uiState.update { it.copy(preflightLoading = false, preflightReport = report) }
        }
    }

    fun runConnectivityProbes() {
        probeJob?.cancel()
        val reqId = probeSeq.incrementAndGet()
        probeJob = viewModelScope.launch(Dispatchers.IO) {
            val targets = DiagnosticsUiState.defaultProbes()
            val routing = HTTPClient.resolveActiveProbeRouting()
            if (routing.kind == ProbeRoutingKind.MISSING_LOCAL_PROXY) {
                val msg = ExitInfoClient.missingLocalProxyMessage(routing.activeServiceMode)
                _uiState.update { state ->
                    applyRoutingSnapshot(state, routing).copy(
                        connectivityTesting = false,
                        probes = targets.map { p ->
                            p.copy(loading = false, reachable = false, httpCode = null, latencyMs = null, error = msg)
                        },
                    )
                }
                return@launch
            }
            _uiState.update { state ->
                applyRoutingSnapshot(state, routing).copy(
                    connectivityTesting = true,
                    probes = targets.map { p -> p.copy(loading = true) },
                )
            }
            val deferred = targets.mapIndexed { index, target ->
                async {
                    val outcome = probeSingle(target, routing.proxy)
                    if (probeSeq.get() != reqId) return@async outcome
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
            if (probeSeq.get() != reqId) return@launch
            _uiState.update { it.copy(connectivityTesting = false) }
        }
    }

    private fun probeSingle(target: ConnectivityProbeItem, proxy: Proxy?): ConnectivityProbeItem {
        val startNs = System.nanoTime()
        return try {
            var currentUrl = URL(target.url)
            var redirects = 0
            var code: Int
            while (true) {
                val conn = (if (proxy != null) currentUrl.openConnection(proxy) else currentUrl.openConnection()) as HttpURLConnection
                try {
                    conn.requestMethod = "GET"
                    conn.connectTimeout = PROBE_TIMEOUT_MS
                    conn.readTimeout = PROBE_TIMEOUT_MS
                    conn.instanceFollowRedirects = false
                    conn.setRequestProperty("Connection", "close")
                    conn.setRequestProperty("User-Agent", HTTPClient.defaultUserAgent)
                    conn.connect()
                    code = conn.responseCode
                    if (!target.disallowRedirects && code in listOf(301, 302, 303, 307, 308) && redirects < MAX_HTTPS_PROBE_REDIRECTS) {
                        val location = conn.getHeaderField("Location")?.takeIf { it.isNotBlank() }
                        if (location != null) {
                            runCatching { conn.inputStream?.close() }
                            runCatching { conn.errorStream?.close() }
                            val nextUrl = HTTPClient.validateRedirectUrl(currentUrl, location)
                            redirects++
                            currentUrl = nextUrl
                            continue
                        }
                    }
                    runCatching { (if (code in 200..299) conn.inputStream else conn.errorStream)?.close() }
                    break
                } finally {
                    conn.disconnect()
                }
            }
            val latencyMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
            target.copy(
                loading = false,
                reachable = isHttpStatusReachable(code, target.disallowRedirects),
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
        }
    }
}
