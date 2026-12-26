package io.nekohasekai.sfa.utils

import io.nekohasekai.libbox.newHTTPClient
import io.nekohasekai.libbox.version
import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.bg.BoxService
import io.nekohasekai.sfa.bg.VPNService
import io.nekohasekai.sfa.constant.ServiceMode
import io.nekohasekai.sfa.database.ProfileManager
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.override.YamlJsonCodec
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Locale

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

class HTTPClient : Closeable {
    companion object {
        private const val DEFAULT_MAX_BYTES = 16 * 1024 * 1024
        private const val MAX_REDIRECTS = 5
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

        fun parseSubscriptionUserInfo(header: String?): SubscriptionUserInfo? {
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
            return SubscriptionUserInfo(upload, download, total, expire)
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

        private fun resolveLocalProxyEndpoint(explicitPort: Int?): Pair<String, Int> {
            if (explicitPort != null && explicitPort in 1..65535) {
                return "127.0.0.1" to explicitPort
            }
            if (Settings.serviceMode == ServiceMode.VPN) {
                VPNService.activeHttpProxy?.let { (host, port) ->
                    if (host.isNotBlank() && port in 1..65535) {
                        return host to port
                    }
                }
            } else if (Settings.serviceMode == ServiceMode.NORMAL) {
                BoxService.activeNormalHttpProxy?.let { (host, port) ->
                    if (host.isNotBlank() && port in 1..65535) {
                        return host to port
                    }
                }
            }
            val activeProfilePath = Settings.selectedProfile
                .takeIf { it != -1L }
                ?.let { id -> runCatching { ProfileManager.getBlocking(id) }.getOrNull()?.typed?.path }
            val candidateFiles = selectProxyCandidateFiles(
                serviceMode = Settings.serviceMode,
                filesDir = Application.application.filesDir,
                activeProfilePath = activeProfilePath,
            )
            for (file in candidateFiles) {
                if (!file.exists()) continue
                val endpoint = runCatching {
                    val obj = YamlJsonCodec.parseConfigToJsonObject(file.readText())
                    val inbounds = obj["inbounds"] as? JsonArray ?: return@runCatching null
                    inbounds.firstNotNullOfOrNull { elem ->
                        val inb = elem as? JsonObject ?: return@firstNotNullOfOrNull null
                        val type = (inb["type"] as? JsonPrimitive)?.contentOrNull
                        val listenPort = (inb["listen_port"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0
                        val usersElem = inb["users"]
                        val hasUsers = (usersElem as? JsonArray)?.isNotEmpty() == true || usersElem is JsonObject
                        val tlsEnabled = ((inb["tls"] as? JsonObject)?.get("enabled") as? JsonPrimitive)?.booleanOrNull == true
                        if ((type == "mixed" || type == "http") && listenPort in 1..65535 && !hasUsers && !tlsEnabled) {
                            val rawListen = (inb["listen"] as? JsonPrimitive)?.contentOrNull.orEmpty().trim()
                            val host = when (rawListen) {
                                "", "0.0.0.0", "::", "[::]" -> "127.0.0.1"
                                else -> rawListen.removeSurrounding("[", "]")
                            }
                            host to listenPort
                        } else {
                            null
                        }
                    }
                }.getOrNull()
                if (endpoint != null) return endpoint
            }
            error("No local unauthenticated mixed/http inbound found for proxy update")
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
        val (host, port) = resolveLocalProxyEndpoint(proxyPort)
        val effectiveProxy = Proxy(Proxy.Type.HTTP, InetSocketAddress(host, port))

        var redirects = 0
        while (true) {
            val connection = currentUrl.openConnection(effectiveProxy) as HttpURLConnection
            try {
                connection.connectTimeout = 15_000
                connection.readTimeout = 20_000
                connection.instanceFollowRedirects = false
                connection.setRequestProperty("User-Agent", ua)
                connection.connect()
                val code = connection.responseCode
                if (code in listOf(301, 302, 303, 307, 308)) {
                    val location = connection.getHeaderField("Location")?.takeIf { it.isNotBlank() }
                        ?: error("HTTP $code redirect missing Location header")
                    if (redirects >= MAX_REDIRECTS) {
                        error("Too many HTTP redirects (>$MAX_REDIRECTS)")
                    }
                    redirects++
                    currentUrl = validateRedirectUrl(currentUrl, location)
                    continue
                }
                val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                val body = stream?.use { readStreamLimited(it, maxBytes) } ?: ""
                if (code !in 200..299) {
                    error("HTTP $code: ${body.take(200)}")
                }
                val headerVal = connection.getHeaderField("subscription-userinfo")
                    ?: connection.getHeaderField("Subscription-Userinfo")
                return HttpFetchResult(
                    body = body,
                    userInfo = parseSubscriptionUserInfo(headerVal),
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
