package io.nekohasekai.sfa.utils

import io.nekohasekai.sfa.bg.ServiceTransitions
import io.nekohasekai.sfa.constant.ServiceMode
import io.nekohasekai.sfa.database.Settings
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
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.nio.charset.StandardCharsets

data class ExitNetworkInfo(
    val ip: String,
    val asn: String = "",
    val organization: String = "",
    val country: String = "",
    val countryCode: String = "",
    val fetchedAtMs: Long = System.currentTimeMillis(),
) {
    val asnOperatorSummary: String
        get() = listOf(asn, organization)
            .filter { it.isNotBlank() }
            .joinToString(" · ")
}

/**
 * Probes the observed egress IP and ASN/operator metadata with multi-endpoint fallback and
 * in-memory caching shared between the Dashboard card and the Diagnostics screen.
 */
object ExitInfoClient {
    private const val MAX_JSON_BYTES = 64 * 1024
    private const val CONNECT_TIMEOUT_MS = 6_000
    private const val READ_TIMEOUT_MS = 8_000

    private val ENDPOINTS = listOf(
        "https://api.ip.sb/geoip",
        "https://ipwho.is/",
        "https://ipinfo.io/json",
    )

    private val _cachedInfo = MutableStateFlow<ExitNetworkInfo?>(null)
    val cachedInfo: StateFlow<ExitNetworkInfo?> = _cachedInfo.asStateFlow()

    fun clearCache() {
        _cachedInfo.value = null
    }

    /** Masks the middle segments of an IPv4 or IPv6 address for privacy display. */
    fun maskIpAddress(ip: String): String {
        val trimmed = ip.trim()
        if (trimmed.isEmpty()) return ""
        val ipv4Parts = trimmed.split('.')
        if (ipv4Parts.size == 4 && ipv4Parts.all { it.toIntOrNull() in 0..255 }) {
            return "${ipv4Parts[0]}.•••.•••.${ipv4Parts[3]}"
        }
        if (trimmed.contains(':')) {
            val parts = trimmed.split(':').filter { it.isNotEmpty() }
            return when {
                parts.size >= 2 -> "${parts.first()}:••••:••••:${parts.last()}"
                else -> "••••:••••"
            }
        }
        return "••••••"
    }

    private val json = Json { ignoreUnknownKeys = true }

    private fun JsonObject.stringField(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()

    private fun JsonObject.longField(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull

    /** Parses GeoIP/ASN JSON responses from ip.sb, ipwho.is, or ipinfo.io. */
    internal fun parseExitInfoJson(rawJson: String, nowMs: Long = System.currentTimeMillis()): ExitNetworkInfo? {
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

        // ipinfo.io encodes "AS13335 Cloudflare, Inc." inside `org`
        if (asn.isEmpty() && org.isEmpty()) {
            val rawOrg = obj.stringField("org")
            if (rawOrg.startsWith("AS", ignoreCase = true)) {
                val spaceIdx = rawOrg.indexOf(' ')
                if (spaceIdx > 2) {
                    asn = rawOrg.substring(0, spaceIdx).uppercase()
                    org = rawOrg.substring(spaceIdx + 1).trim()
                } else {
                    asn = rawOrg.uppercase()
                }
            } else {
                org = rawOrg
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
            country = if (country.length == 2 && country == countryCode) "" else country,
            countryCode = countryCode,
            fetchedAtMs = nowMs,
        )
    }

    suspend fun fetchExitInfo(forceRefresh: Boolean = true): Result<ExitNetworkInfo> = withContext(Dispatchers.IO) {
        if (!forceRefresh) {
            _cachedInfo.value?.let { existing ->
                if (System.currentTimeMillis() - existing.fetchedAtMs < 60_000L) {
                    return@withContext Result.success(existing)
                }
            }
        }

        val proxy = resolveActiveLocalProxy()
        var lastError: Throwable? = null
        for (endpoint in ENDPOINTS) {
            currentCoroutineContext().ensureActive()
            try {
                val raw = fetchEndpoint(endpoint, proxy)
                val parsed = parseExitInfoJson(raw)
                if (parsed != null) {
                    _cachedInfo.value = parsed
                    return@withContext Result.success(parsed)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                lastError = e
            }
        }
        Result.failure(lastError ?: IllegalStateException("Unable to query exit IP/ASN"))
    }

    private fun resolveActiveLocalProxy(): Proxy? {
        if (!ServiceTransitions.isAnyServiceActive()) return null
        // In NORMAL mode there is no TUN, and in ROOT_TUN mode NaraBox's own UID is excluded from
        // TUN to prevent routing loops; routing through an active local loopback proxy (when
        // present) probes the actual proxy exit IP/ASN instead of bypassing directly to the ISP.
        if (Settings.serviceMode != ServiceMode.NORMAL && Settings.serviceMode != ServiceMode.ROOT_TUN) {
            return null
        }
        val (host, port) = HTTPClient.resolveOptionalLocalProxyEndpoint() ?: return null
        return Proxy(Proxy.Type.HTTP, InetSocketAddress(host, port))
    }

    private fun fetchEndpoint(urlStr: String, proxy: Proxy?): String {
        val url = URL(urlStr)
        val conn = (if (proxy != null) url.openConnection(proxy) else url.openConnection()) as HttpURLConnection
        try {
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("User-Agent", HTTPClient.defaultUserAgent)
            conn.connect()
            val code = conn.responseCode
            if (code !in 200..299) {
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
