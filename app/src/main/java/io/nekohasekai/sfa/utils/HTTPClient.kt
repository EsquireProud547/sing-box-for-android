package io.nekohasekai.sfa.utils

import io.nekohasekai.libbox.newHTTPClient
import io.nekohasekai.libbox.version
import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.bg.BoxService
import io.nekohasekai.sfa.bg.RootDaemonController
import io.nekohasekai.sfa.bg.RootTunService
import io.nekohasekai.sfa.bg.ServiceTransitions
import io.nekohasekai.sfa.bg.VPNService
import io.nekohasekai.sfa.constant.ServiceMode
import io.nekohasekai.sfa.database.ProfileManager
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.override.RuntimeConfigHelper
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.zip.GZIPInputStream
import java.util.zip.InflaterInputStream
import java.util.zip.ZipException
import kotlin.math.abs

data class SubscriptionUserInfo(
    val upload: Long = -1L,
    val download: Long = -1L,
    val total: Long = -1L,
    val expire: Long = -1L,
)

data class HttpFetchResult(
    val body: String,
    val userInfo: SubscriptionUserInfo? = null,
)

enum class ProbeRoutingKind {
    DIRECT_STOPPED,
    VPN_TUN,
    LOCAL_PROXY,
    MISSING_LOCAL_PROXY,
}

data class ResolvedProbeRouting(
    val kind: ProbeRoutingKind,
    val activeServiceMode: String,
    val proxy: Proxy? = null,
    val endpointLabel: String = "",
)

class HTTPClient : Closeable {
    companion object {
        private const val DEFAULT_MAX_BYTES = 16 * 1024 * 1024
        internal const val MAX_DECOMPRESSED_BYTES = 64 * 1024 * 1024
        private const val MAX_REDIRECTS = 5
        internal const val METERED_EXPIRE_TOLERANCE_SECONDS = 30L
        private val coreVersion by lazy { version() }

        val defaultUserAgent: String
            get() {
                var ua = "NaraBox (sing-box "
                ua += coreVersion
                ua += "; language "
                ua += AppLanguage.primaryLocaleTag(Application.application).replace("-", "_")
                ua += ")"
                return ua
            }

        val userAgent: String
            get() = Settings.customUserAgent.takeIf { it.isNotBlank() } ?: defaultUserAgent

        internal fun parseHttpDateEpochSeconds(dateHeader: String?): Long? {
            if (dateHeader.isNullOrBlank()) return null
            val patterns = arrayOf(
                "EEE, dd MMM yyyy HH:mm:ss zzz",
                "EEEE, dd-MMM-yy HH:mm:ss zzz",
                "EEE MMM d HH:mm:ss yyyy",
            )
            for (pattern in patterns) {
                runCatching {
                    val fmt = SimpleDateFormat(pattern, Locale.US).apply {
                        timeZone = TimeZone.getTimeZone("GMT")
                    }
                    fmt.parse(dateHeader.trim())?.time?.div(1000L)
                }.getOrNull()?.let { return it }
            }
            return null
        }

        /**
         * Parses `subscription-userinfo`. If [responseDateEpochSeconds] is available and `expire`
         * is within ±30 seconds of the server `Date` header (a common pay-as-you-go / metered
         * airport convention), normalizes `total = 0` and `expire = 0` so the UI does not falsely
         * display the subscription as expired.
         */
        fun parseSubscriptionUserInfo(
            header: String?,
            responseDateEpochSeconds: Long? = null,
        ): SubscriptionUserInfo? {
            if (header.isNullOrBlank()) return null
            var upload = -1L
            var download = -1L
            var total = -1L
            var expire = -1L
            for (part in header.split(";")) {
                val kv = part.trim().split("=", limit = 2)
                if (kv.size != 2) continue
                val key = kv[0].trim().lowercase(Locale.US)
                val value = kv[1].trim().toLongOrNull() ?: continue
                when (key) {
                    "upload" -> upload = value
                    "download" -> download = value
                    "total" -> total = value
                    "expire" -> expire = value
                }
            }
            if (upload < 0 && download < 0 && total < 0 && expire < 0) return null
            if (
                expire > 0L &&
                responseDateEpochSeconds != null &&
                abs(expire - responseDateEpochSeconds) <= METERED_EXPIRE_TOLERANCE_SECONDS
            ) {
                total = 0L
                expire = 0L
            }
            return SubscriptionUserInfo(upload, download, total, expire)
        }

        /** Rejects obvious HTML error/captive pages before overwriting a profile on disk. */
        internal fun validateNonHtmlPayload(body: String) {
            val trimmed = body.removePrefix("\uFEFF").trimStart()
            if (trimmed.isEmpty()) {
                throw IllegalArgumentException("Empty subscription response")
            }
            val head = trimmed.take(256).lowercase(Locale.US)
            if (
                head.startsWith("<!doctype html") ||
                head.startsWith("<html") ||
                head.startsWith("<head>") ||
                (head.startsWith("<!--") && head.contains("<html"))
            ) {
                throw IllegalArgumentException("Subscription returned an HTML page instead of a configuration")
            }
        }

        internal fun validateInitialUrl(url: String): URL {
            val parsed = URL(url)
            val scheme = parsed.protocol.lowercase(Locale.US)
            require(scheme == "http" || scheme == "https") {
                "Unsupported URL scheme: $scheme"
            }
            return parsed
        }

        internal fun validateRedirectUrl(currentUrl: URL, location: String): URL {
            val nextUrl = URL(currentUrl, location)
            val nextScheme = nextUrl.protocol.lowercase(Locale.US)
            require(nextScheme == "http" || nextScheme == "https") {
                "Unsupported redirect URL scheme: $nextScheme"
            }
            if (currentUrl.protocol.equals("https", ignoreCase = true) && nextScheme == "http") {
                throw IllegalArgumentException("Refusing insecure redirect from HTTPS to HTTP")
            }
            return nextUrl
        }

        internal fun selectProxyCandidateFiles(
            serviceMode: String,
            filesDir: File,
            activeProfilePath: String?,
        ): List<File> = buildList {
            if (serviceMode == ServiceMode.ROOT_TUN) {
                add(File(filesDir, "runtime-root.json"))
            }
            activeProfilePath?.takeIf { it.isNotBlank() }?.let { add(File(it)) }
        }

        /** Best-effort lookup of an active local unauthenticated HTTP/mixed proxy endpoint. */
        internal fun resolveOptionalLocalProxyEndpoint(explicitPort: Int? = null): Pair<String, Int>? = runCatching { resolveLocalProxyEndpoint(explicitPort) }.getOrNull()

        private fun formatEndpointLabel(type: Proxy.Type, host: String, port: Int): String {
            val scheme = if (type == Proxy.Type.SOCKS) "socks5" else "http"
            val formattedHost = if (host.contains(':') && !host.startsWith('[')) "[$host]" else host
            return "$scheme://$formattedHost:$port"
        }

        /**
         * Resolves the exact routing path for Exit IP and Connectivity diagnostics based on the
         * live running service (never falling back to direct unproxied sockets when ROOT_TUN or
         * NORMAL is active without a local proxy inbound, which would either hit a FakeIP blackhole
         * over physical Wi-Fi/cellular or falsely display the user's domestic ISP IP).
         */
        internal fun resolveActiveProbeRouting(): ResolvedProbeRouting {
            val rootActive = RootTunService.isActiveOrStarting()
            val boxActive = BoxService.isActiveOrStarting()
            if (!rootActive && !boxActive && !ServiceTransitions.isAnyServiceActive()) {
                return ResolvedProbeRouting(
                    kind = ProbeRoutingKind.DIRECT_STOPPED,
                    activeServiceMode = "",
                )
            }
            val effectiveMode = when {
                rootActive -> ServiceMode.ROOT_TUN
                Settings.serviceMode == ServiceMode.NORMAL -> ServiceMode.NORMAL
                Settings.serviceMode == ServiceMode.VPN -> ServiceMode.VPN
                Settings.runMode == ServiceMode.NORMAL -> ServiceMode.NORMAL
                else -> ServiceMode.VPN
            }
            if (effectiveMode == ServiceMode.VPN) {
                return ResolvedProbeRouting(
                    kind = ProbeRoutingKind.VPN_TUN,
                    activeServiceMode = ServiceMode.VPN,
                )
            }
            val httpPair = if (effectiveMode == ServiceMode.ROOT_TUN) {
                RootDaemonController.readActiveLocalHttpProxy()
            } else {
                BoxService.activeNormalHttpProxy
            }
            if (httpPair != null && httpPair.first.isNotBlank() && httpPair.second in 1..65535) {
                return ResolvedProbeRouting(
                    kind = ProbeRoutingKind.LOCAL_PROXY,
                    activeServiceMode = effectiveMode,
                    proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress(httpPair.first, httpPair.second)),
                    endpointLabel = formatEndpointLabel(Proxy.Type.HTTP, httpPair.first, httpPair.second),
                )
            }
            val socksPair = if (effectiveMode == ServiceMode.ROOT_TUN) {
                RootDaemonController.readActiveLocalSocksProxy()
            } else {
                BoxService.activeNormalSocksProxy
            }
            if (socksPair != null && socksPair.first.isNotBlank() && socksPair.second in 1..65535) {
                return ResolvedProbeRouting(
                    kind = ProbeRoutingKind.LOCAL_PROXY,
                    activeServiceMode = effectiveMode,
                    proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress(socksPair.first, socksPair.second)),
                    endpointLabel = formatEndpointLabel(Proxy.Type.SOCKS, socksPair.first, socksPair.second),
                )
            }
            return ResolvedProbeRouting(
                kind = ProbeRoutingKind.MISSING_LOCAL_PROXY,
                activeServiceMode = effectiveMode,
            )
        }

        private fun resolveLocalJavaProxy(explicitPort: Int?): Proxy {
            if (explicitPort != null && explicitPort in 1..65535) {
                return Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", explicitPort))
            }
            val effectiveMode = when {
                RootTunService.isActiveOrStarting() -> ServiceMode.ROOT_TUN
                BoxService.isActiveOrStarting() && Settings.serviceMode == ServiceMode.NORMAL -> ServiceMode.NORMAL
                BoxService.isActiveOrStarting() -> ServiceMode.VPN
                else -> Settings.serviceMode
            }
            when (effectiveMode) {
                ServiceMode.VPN -> {
                    (VPNService.activeHttpProxy ?: BoxService.activeVpnLocalHttpProxy)?.let { (host, port) ->
                        if (host.isNotBlank() && port in 1..65535) {
                            return Proxy(Proxy.Type.HTTP, InetSocketAddress(host, port))
                        }
                    }
                    BoxService.activeVpnLocalSocksProxy?.let { (host, port) ->
                        if (host.isNotBlank() && port in 1..65535) {
                            return Proxy(Proxy.Type.SOCKS, InetSocketAddress(host, port))
                        }
                    }
                }
                ServiceMode.NORMAL -> {
                    BoxService.activeNormalHttpProxy?.let { (host, port) ->
                        if (host.isNotBlank() && port in 1..65535) {
                            return Proxy(Proxy.Type.HTTP, InetSocketAddress(host, port))
                        }
                    }
                    BoxService.activeNormalSocksProxy?.let { (host, port) ->
                        if (host.isNotBlank() && port in 1..65535) {
                            return Proxy(Proxy.Type.SOCKS, InetSocketAddress(host, port))
                        }
                    }
                }
                ServiceMode.ROOT_TUN -> {
                    RootDaemonController.readActiveLocalHttpProxy()?.let { (host, port) ->
                        if (host.isNotBlank() && port in 1..65535) {
                            return Proxy(Proxy.Type.HTTP, InetSocketAddress(host, port))
                        }
                    }
                    RootDaemonController.readActiveLocalSocksProxy()?.let { (host, port) ->
                        if (host.isNotBlank() && port in 1..65535) {
                            return Proxy(Proxy.Type.SOCKS, InetSocketAddress(host, port))
                        }
                    }
                }
            }
            val serviceActive = RootTunService.isActiveOrStarting() || BoxService.isActiveOrStarting()
            val activeProfilePath = if (serviceActive && (effectiveMode == ServiceMode.ROOT_TUN || effectiveMode == ServiceMode.NORMAL)) {
                // Trust live runtime endpoints (and runtime-root.json) for active ROOT_TUN/NORMAL
                // services rather than raw on-disk profiles that may be unedited/unreloaded.
                null
            } else {
                Settings.selectedProfile
                    .takeIf { it != -1L }
                    ?.let { id -> runCatching { ProfileManager.getBlocking(id) }.getOrNull()?.typed?.path }
            }
            val candidateFiles = selectProxyCandidateFiles(
                serviceMode = effectiveMode,
                filesDir = Application.application.filesDir,
                activeProfilePath = activeProfilePath,
            )
            for (file in candidateFiles) {
                if (!file.exists()) continue
                val text = runCatching { file.readText() }.getOrNull() ?: continue
                RuntimeConfigHelper.extractLocalProxyEndpoint(text)?.let { (host, port) ->
                    return Proxy(Proxy.Type.HTTP, InetSocketAddress(host, port))
                }
                RuntimeConfigHelper.extractLocalSocksEndpoint(text)?.let { (host, port) ->
                    return Proxy(Proxy.Type.SOCKS, InetSocketAddress(host, port))
                }
            }
            if (effectiveMode == ServiceMode.ROOT_TUN) {
                error(
                    "No local unauthenticated mixed/http/socks inbound found for proxy update; " +
                        "enable Local loopback proxy in Service settings or save and reload the service",
                )
            }
            error("No local unauthenticated mixed/http/socks inbound found for proxy update")
        }

        private fun resolveLocalProxyEndpoint(explicitPort: Int?): Pair<String, Int> {
            if (explicitPort != null && explicitPort in 1..65535) {
                return "127.0.0.1" to explicitPort
            }
            val effectiveMode = when {
                RootTunService.isActiveOrStarting() -> ServiceMode.ROOT_TUN
                BoxService.isActiveOrStarting() && Settings.serviceMode == ServiceMode.NORMAL -> ServiceMode.NORMAL
                BoxService.isActiveOrStarting() -> ServiceMode.VPN
                else -> Settings.serviceMode
            }
            if (effectiveMode == ServiceMode.VPN) {
                (VPNService.activeHttpProxy ?: BoxService.activeVpnLocalHttpProxy)?.let { (host, port) ->
                    if (host.isNotBlank() && port in 1..65535) {
                        return host to port
                    }
                }
            } else if (effectiveMode == ServiceMode.NORMAL) {
                BoxService.activeNormalHttpProxy?.let { (host, port) ->
                    if (host.isNotBlank() && port in 1..65535) {
                        return host to port
                    }
                }
            } else if (effectiveMode == ServiceMode.ROOT_TUN) {
                RootDaemonController.readActiveLocalHttpProxy()?.let { (host, port) ->
                    if (host.isNotBlank() && port in 1..65535) {
                        return host to port
                    }
                }
            }
            val serviceActive = RootTunService.isActiveOrStarting() || BoxService.isActiveOrStarting()
            val activeProfilePath = if (serviceActive && (effectiveMode == ServiceMode.ROOT_TUN || effectiveMode == ServiceMode.NORMAL)) {
                // Trust live runtime endpoints (and runtime-root.json) for active ROOT_TUN/NORMAL
                // services rather than raw on-disk profiles that may be unedited/unreloaded.
                null
            } else {
                Settings.selectedProfile
                    .takeIf { it != -1L }
                    ?.let { id -> runCatching { ProfileManager.getBlocking(id) }.getOrNull()?.typed?.path }
            }
            val candidateFiles = selectProxyCandidateFiles(
                serviceMode = effectiveMode,
                filesDir = Application.application.filesDir,
                activeProfilePath = activeProfilePath,
            )
            for (file in candidateFiles) {
                if (!file.exists()) continue
                val endpoint = runCatching {
                    RuntimeConfigHelper.extractLocalProxyEndpoint(file.readText())
                }.getOrNull()
                if (endpoint != null) return endpoint
            }
            if (effectiveMode == ServiceMode.ROOT_TUN) {
                error(
                    "No local unauthenticated mixed/http/socks inbound found for proxy update; " +
                        "enable Local loopback proxy in Service settings or save and reload the service",
                )
            }
            error("No local unauthenticated mixed/http/socks inbound found for proxy update")
        }
    }

    private val libboxClientLazy = lazy {
        checkNotNull(newHTTPClient()).apply {
            modernTLS()
        }
    }

    fun getString(url: String): String = checkNotNull(libboxClientLazy.value.newRequest()).use { request ->
        request.setUserAgent(userAgent)
        request.setURL(url)
        checkNotNull(request.execute()).use { it.getContent() }
    }

    fun getWithHeaders(
        url: String,
        customUserAgent: String? = null,
        useProxy: Boolean = false,
        proxyPort: Int? = null,
        maxBytes: Int = DEFAULT_MAX_BYTES,
    ): HttpFetchResult {
        val ua = customUserAgent?.takeIf { it.isNotBlank() } ?: userAgent
        var currentUrl = validateInitialUrl(url)
        if (!useProxy) {
            // Default subscription updates use the upstream libbox HTTP client (modernTLS, HTTP/2,
            // Go redirect & dialer stack) instead of HttpURLConnection to avoid regressing upstream
            // network behavior. libbox HTTPResponse does not expose response headers, so userInfo
            // is only populated on the explicit useProxy path below.
            val body = checkNotNull(libboxClientLazy.value.newRequest()).use { request ->
                request.setUserAgent(ua)
                request.setURL(currentUrl.toString())
                checkNotNull(request.execute()).use { it.getContent() }
            }
            if (body.toByteArray(StandardCharsets.UTF_8).size > maxBytes) {
                throw IllegalArgumentException("Response exceeds maximum size limit ($maxBytes bytes)")
            }
            return HttpFetchResult(body = body, userInfo = null)
        }
        val effectiveProxy = resolveLocalJavaProxy(proxyPort)
        return try {
            fetchViaProxy(
                initialUrl = currentUrl,
                proxy = effectiveProxy,
                ua = ua,
                maxBytes = maxBytes,
                forceIdentityEncoding = false,
            )
        } catch (e: ZipException) {
            fetchViaProxy(
                initialUrl = currentUrl,
                proxy = effectiveProxy,
                ua = ua,
                maxBytes = maxBytes,
                forceIdentityEncoding = true,
            )
        } catch (e: EOFException) {
            fetchViaProxy(
                initialUrl = currentUrl,
                proxy = effectiveProxy,
                ua = ua,
                maxBytes = maxBytes,
                forceIdentityEncoding = true,
            )
        }
    }

    private fun fetchViaProxy(
        initialUrl: URL,
        proxy: Proxy,
        ua: String,
        maxBytes: Int,
        forceIdentityEncoding: Boolean,
    ): HttpFetchResult {
        var currentUrl = initialUrl
        var redirects = 0
        while (true) {
            val connection = currentUrl.openConnection(proxy) as HttpURLConnection
            try {
                connection.connectTimeout = 15_000
                connection.readTimeout = 20_000
                connection.instanceFollowRedirects = false
                connection.setRequestProperty("User-Agent", ua)
                connection.setRequestProperty("Connection", "close")
                connection.setRequestProperty(
                    "Accept-Encoding",
                    if (forceIdentityEncoding) "identity" else "gzip, deflate",
                )
                connection.connect()
                val code = connection.responseCode
                if (code in listOf(301, 302, 303, 307, 308)) {
                    val location = connection.getHeaderField("Location")?.takeIf { it.isNotBlank() }
                        ?: error("HTTP $code redirect missing Location header")
                    runCatching { connection.inputStream?.close() }
                    runCatching { connection.errorStream?.close() }
                    if (redirects >= MAX_REDIRECTS) {
                        error("Too many HTTP redirects (>$MAX_REDIRECTS)")
                    }
                    redirects++
                    currentUrl = validateRedirectUrl(currentUrl, location)
                    continue
                }
                val rawStream = if (code in 200..299) connection.inputStream else connection.errorStream
                val encoding = connection.contentEncoding?.trim()?.lowercase(Locale.US).orEmpty()
                val effectiveLimit = minOf(maxBytes, MAX_DECOMPRESSED_BYTES)
                val body = rawStream?.use { stream ->
                    val decoded = when (encoding) {
                        "gzip" -> GZIPInputStream(stream)
                        "deflate" -> InflaterInputStream(stream)
                        else -> stream
                    }
                    decoded.use { readStreamLimited(it, effectiveLimit) }
                } ?: ""
                if (code !in 200..299) {
                    error("HTTP $code: ${DiagnosticRedaction.redact(body.take(200))}")
                }
                val headerVal = connection.getHeaderField("subscription-userinfo")
                    ?: connection.getHeaderField("Subscription-Userinfo")
                val dateEpoch = parseHttpDateEpochSeconds(connection.getHeaderField("Date"))
                return HttpFetchResult(
                    body = body,
                    userInfo = parseSubscriptionUserInfo(headerVal, dateEpoch),
                )
            } finally {
                connection.disconnect()
            }
        }
    }

    private fun readStreamLimited(stream: InputStream, maxBytes: Int): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val read = stream.read(buf)
            if (read < 0) break
            total += read
            if (total > maxBytes) {
                throw IllegalArgumentException("Response exceeds maximum size limit ($maxBytes bytes)")
            }
            out.write(buf, 0, read)
        }
        return String(out.toByteArray(), StandardCharsets.UTF_8)
    }

    override fun close() {
        if (libboxClientLazy.isInitialized()) {
            libboxClientLazy.value.use { it.goClose() }
        }
    }
}
