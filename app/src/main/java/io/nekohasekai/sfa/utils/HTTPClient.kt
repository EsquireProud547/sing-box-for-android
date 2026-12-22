package io.nekohasekai.sfa.utils

import io.nekohasekai.libbox.newHTTPClient
import io.nekohasekai.libbox.version
import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.database.Settings
import java.io.Closeable
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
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
    }

    private val client = checkNotNull(newHTTPClient())

    init {
        client.modernTLS()
    }

    fun getString(url: String): String = checkNotNull(client.newRequest()).use { request ->
        request.setUserAgent(userAgent)
        request.setURL(url)
        checkNotNull(request.execute()).use { it.getContent() }
    }

    fun getWithHeaders(
        url: String,
        customUserAgent: String? = null,
        useProxy: Boolean = false,
        proxyPort: Int = 2080,
    ): HttpFetchResult {
        val ua = customUserAgent?.takeIf { it.isNotBlank() } ?: userAgent
        val parsedUrl = URL(url)
        val connection = if (useProxy) {
            val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", proxyPort))
            parsedUrl.openConnection(proxy) as HttpURLConnection
        } else {
            parsedUrl.openConnection() as HttpURLConnection
        }
        return try {
            connection.connectTimeout = 15_000
            connection.readTimeout = 20_000
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("User-Agent", ua)
            connection.connect()
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() } ?: ""
            if (code !in 200..299) {
                error("HTTP $code: ${body.take(200)}")
            }
            val headerVal = connection.getHeaderField("subscription-userinfo")
                ?: connection.getHeaderField("Subscription-Userinfo")
            HttpFetchResult(
                body = body,
                userInfo = parseSubscriptionUserInfo(headerVal),
            )
        } finally {
            connection.disconnect()
        }
    }

    override fun close() {
        client.use { it.goClose() }
    }
}
