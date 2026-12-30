package io.nekohasekai.sfa.utils

import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.R
import io.nekohasekai.sfa.constant.ServiceMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicLong

data class ExitNetworkInfo(
    val ip: String,
    val asn: String = "",
    val organization: String = "",
    val country: String = "",
    val countryCode: String = "",
    val fetchedAtMs: Long = System.currentTimeMillis(),
    val contextKey: String = "",
) {
    val asnOperatorSummary: String
        get() = listOf(asn, organization)
            .filter { it.isNotBlank() }
            .joinToString(" · ")
}

/**
 * Probes the observed egress IP and ASN/operator metadata with multi-endpoint fallback and
 * context-scoped caching shared between the Dashboard card and the Diagnostics screen.
 */
object ExitInfoClient {
    private const val MAX_JSON_BYTES = 64 * 1024
    private const val CONNECT_TIMEOUT_MS = 6_000
    private const val READ_TIMEOUT_MS = 8_000
    private const val CACHE_TTL_MS = 60_000L
    private const val MAX_REDIRECTS = 3

    private val LEADING_ASN_REGEX = Regex("""^(?i)AS\d+\s+""")

    private val ENDPOINTS = listOf(
        "https://api.ip.sb/geoip",
        "https://ipwho.is/",
        "https://ipinfo.io/json",
    )

    private val cacheGeneration = AtomicLong(0L)

    @Volatile
    private var activeRouteLeaf: String = ""

    @Volatile
    private var activeClashMode: String = ""

    private val _cachedInfo = MutableStateFlow<ExitNetworkInfo?>(null)
    val cachedInfo: StateFlow<ExitNetworkInfo?> = _cachedInfo.asStateFlow()

    fun updateActiveRouteContext(routeLeaf: String, clashMode: String) {
        activeRouteLeaf = routeLeaf
        activeClashMode = clashMode
    }

    fun clearCache() {
        cacheGeneration.incrementAndGet()
        activeRouteLeaf = ""
        activeClashMode = ""
        _cachedInfo.value = null
    }

    /**
     * Builds a fingerprint of the active routing state so cached pre-VPN (Stopped) ISP exit info
     * or an earlier proxy node's exit info is never served after starting/switching routes.
     */
    internal fun buildRoutingContextKey(
        routing: ResolvedProbeRouting,
        routeLeaf: String = "",
        clashMode: String = "",
    ): String = "${routing.kind.name}|${routing.activeServiceMode}|${routing.endpointLabel}|$clashMode|$routeLeaf"

    fun currentRoutingContextKey(
        routeLeaf: String = "",
        clashMode: String = "",
    ): String = buildRoutingContextKey(HTTPClient.resolveActiveProbeRouting(), routeLeaf, clashMode)

    private fun isValidIpv4Address(text: String): Boolean {
        val parts = text.split('.')
        return parts.size == 4 && parts.all { part ->
            part.isNotEmpty() && part.length <= 3 && part.all { it in '0'..'9' } && part.toIntOrNull() in 0..255
        }
    }

    /** Masks the middle segments of an IPv4 or IPv6 (including IPv4-mapped IPv6) address for privacy display. */
    fun maskIpAddress(ip: String): String {
        val trimmed = ip.trim().substringBefore('%')
        if (trimmed.isEmpty()) return ""
        if (isValidIpv4Address(trimmed)) {
            val ipv4Parts = trimmed.split('.')
            return "${ipv4Parts[0]}.•••.•••.${ipv4Parts[3]}"
        }
        if (trimmed.contains(':')) {
            val rawParts = trimmed.split(':').filter { it.isNotEmpty() }
            if (rawParts.isEmpty()) return "••••:••••"
            val tail = rawParts.last()
            if (isValidIpv4Address(tail)) {
                // Never leave embedded IPv4 (e.g. ::ffff:1.2.3.4 or 64:ff9b::1.2.3.4) unmasked.
                val v4Last = tail.substringAfterLast('.')
                val head = rawParts.first()
                return "$head:••••:•••.$v4Last"
            }
            return when {
                rawParts.size >= 2 -> "${rawParts.first()}:••••:••••:$tail"
                else -> "${rawParts.first()}:••••:••••"
            }
        }
        return "••••••"
    }

    private val json = Json { ignoreUnknownKeys = true }

    private fun JsonObject.stringField(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()

    private fun JsonObject.longField(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull

    /** Parses GeoIP/ASN JSON responses from ip.sb, ipwho.is, ipinfo.io, or ipapi-compatible providers. */
    internal fun parseExitInfoJson(
        rawJson: String,
        nowMs: Long = System.currentTimeMillis(),
        contextKey: String = "",
    ): ExitNetworkInfo? {
        if (rawJson.isBlank()) return null
        val obj = runCatching { json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull() ?: return null
        val successVal = (obj["success"] as? JsonPrimitive)?.booleanOrNull
        if (successVal == false) return null

        val ip = obj.stringField("ip")
        if (ip.isEmpty()) return null

        var asn = ""
        var org = ""

        val connObj = obj["connection"] as? JsonObject
        if (connObj != null) {
            val connAsn = connObj.longField("asn") ?: -1L
            if (connAsn > 0L) asn = "AS$connAsn"
            org = connObj.stringField("org").ifBlank { connObj.stringField("isp") }
        }

        if (asn.isEmpty()) {
            val numericAsn = obj.longField("asn") ?: -1L
            if (numericAsn > 0L) {
                asn = "AS$numericAsn"
            } else {
                val strAsn = obj.stringField("asn")
                if (strAsn.isNotEmpty()) {
                    asn = if (strAsn.startsWith("AS", ignoreCase = true)) strAsn.uppercase() else "AS$strAsn"
                }
            }
        }

        if (org.isEmpty()) {
            org = obj.stringField("asn_organization")
                .ifBlank { obj.stringField("organization") }
                .ifBlank { obj.stringField("isp") }
        }

        // ipinfo.io & ipapi formats encode org in `org` (either "AS13335 Cloudflare, Inc." or
        // plain "Cloudflare, Inc." alongside a separate `asn` field).
        if (org.isEmpty()) {
            val rawOrg = obj.stringField("org")
            if (rawOrg.isNotEmpty()) {
                if (asn.isEmpty() && rawOrg.startsWith("AS", ignoreCase = true)) {
                    val spaceIdx = rawOrg.indexOf(' ')
                    if (spaceIdx > 2 && rawOrg.substring(2, spaceIdx).all { it.isDigit() }) {
                        asn = rawOrg.substring(0, spaceIdx).uppercase()
                        org = rawOrg.substring(spaceIdx + 1).trim()
                    } else if (rawOrg.substring(2).all { it.isDigit() }) {
                        asn = rawOrg.uppercase()
                    } else {
                        org = rawOrg
                    }
                } else {
                    org = rawOrg.replace(LEADING_ASN_REGEX, "").trim()
                }
            }
        }

        val country = obj.stringField("country")
        val countryCode = obj.stringField("country_code")
            .ifBlank { if (country.length == 2) country else "" }
            .uppercase()

        return ExitNetworkInfo(
            ip = ip,
            asn = asn,
            organization = org,
            country = if (country.length == 2 && country.equals(countryCode, ignoreCase = true)) "" else country,
            countryCode = countryCode,
            fetchedAtMs = nowMs,
            contextKey = contextKey,
        )
    }

    internal fun missingLocalProxyMessage(activeServiceMode: String): String {
        val resId = if (activeServiceMode == ServiceMode.ROOT_TUN) {
            R.string.diagnostics_missing_root_local_proxy
        } else {
            R.string.diagnostics_missing_normal_local_proxy
        }
        return runCatching { Application.application.getString(resId) }.getOrElse {
            if (activeServiceMode == ServiceMode.ROOT_TUN) {
                "No local loopback proxy active; enable Local loopback proxy in Service settings to probe through Root TUN"
            } else {
                "No local unauthenticated mixed/http/socks inbound found in active profile"
            }
        }
    }

    suspend fun fetchExitInfo(
        forceRefresh: Boolean = true,
        routeLeaf: String = "",
        clashMode: String = "",
    ): Result<ExitNetworkInfo> = withContext(Dispatchers.IO) {
        val startGen = cacheGeneration.get()
        val effectiveLeaf = routeLeaf.ifBlank { activeRouteLeaf }
        val effectiveClash = clashMode.ifBlank { activeClashMode }
        val routing = HTTPClient.resolveActiveProbeRouting()
        if (routing.kind == ProbeRoutingKind.MISSING_LOCAL_PROXY) {
            return@withContext Result.failure(IllegalStateException(missingLocalProxyMessage(routing.activeServiceMode)))
        }
        val contextKey = buildRoutingContextKey(routing, effectiveLeaf, effectiveClash)
        if (!forceRefresh) {
            _cachedInfo.value?.let { existing ->
                val sameRouteContext = existing.contextKey == contextKey ||
                    (
                        effectiveLeaf.isEmpty() &&
                            effectiveClash.isEmpty() &&
                            existing.contextKey.startsWith("${routing.kind.name}|${routing.activeServiceMode}|${routing.endpointLabel}|")
                        )
                if (sameRouteContext && System.currentTimeMillis() - existing.fetchedAtMs < CACHE_TTL_MS) {
                    return@withContext Result.success(existing)
                }
            }
        }

        var lastError: Throwable? = null
        for (endpoint in ENDPOINTS) {
            currentCoroutineContext().ensureActive()
            try {
                val raw = fetchEndpoint(endpoint, routing.proxy)
                currentCoroutineContext().ensureActive()
                val parsed = parseExitInfoJson(raw, contextKey = contextKey)
                if (parsed != null) {
                    val liveLeaf = routeLeaf.ifBlank { activeRouteLeaf }
                    val liveClash = clashMode.ifBlank { activeClashMode }
                    val liveContextKey = buildRoutingContextKey(
                        HTTPClient.resolveActiveProbeRouting(),
                        liveLeaf,
                        liveClash,
                    )
                    if (cacheGeneration.get() == startGen && liveContextKey == contextKey) {
                        _cachedInfo.value = parsed
                        return@withContext Result.success(parsed)
                    }
                    return@withContext Result.failure(CancellationException("Routing context changed during exit IP probe"))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                lastError = e
            }
        }
        Result.failure(lastError ?: IllegalStateException("Unable to query exit IP/ASN"))
    }

    private fun fetchEndpoint(urlStr: String, proxy: Proxy?): String {
        var currentUrl = URL(urlStr)
        var redirects = 0
        while (true) {
            val conn = (if (proxy != null) currentUrl.openConnection(proxy) else currentUrl.openConnection()) as HttpURLConnection
            try {
                conn.connectTimeout = CONNECT_TIMEOUT_MS
                conn.readTimeout = READ_TIMEOUT_MS
                conn.instanceFollowRedirects = false
                conn.setRequestProperty("Accept", "application/json")
                conn.setRequestProperty("Connection", "close")
                conn.setRequestProperty("User-Agent", HTTPClient.defaultUserAgent)
                conn.connect()
                val code = conn.responseCode
                if (code in listOf(301, 302, 303, 307, 308)) {
                    val location = conn.getHeaderField("Location")?.takeIf { it.isNotBlank() }
                    runCatching { conn.inputStream?.close() }
                    runCatching { conn.errorStream?.close() }
                    if (location != null && redirects < MAX_REDIRECTS) {
                        currentUrl = HTTPClient.validateRedirectUrl(currentUrl, location)
                        redirects++
                        continue
                    }
                    error("HTTP $code")
                }
                if (code !in 200..299) {
                    runCatching { conn.errorStream?.close() }
                    error("HTTP $code")
                }
                val out = ByteArrayOutputStream()
                val buf = ByteArray(4096)
                var total = 0
                conn.inputStream.use { input ->
                    while (true) {
                        val read = input.read(buf)
                        if (read < 0) break
                        total += read
                        if (total > MAX_JSON_BYTES) error("Response too large")
                        out.write(buf, 0, read)
                    }
                }
                return String(out.toByteArray(), StandardCharsets.UTF_8)
            } finally {
                conn.disconnect()
            }
        }
    }
}
