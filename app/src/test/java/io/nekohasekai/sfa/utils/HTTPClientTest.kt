package io.nekohasekai.sfa.utils

import io.nekohasekai.sfa.constant.ServiceMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.net.URL

class HTTPClientTest {
    @Test
    fun `parseSubscriptionUserInfo parses complete, partial, and case-insensitive headers`() {
        val full = HTTPClient.parseSubscriptionUserInfo(
            "upload=1024; DOWNLOAD=2048; Total=1048576; expire=1800000000",
        )
        assertEquals(
            SubscriptionUserInfo(
                upload = 1024L,
                download = 2048L,
                total = 1048576L,
                expire = 1800000000L,
            ),
            full,
        )

        val partial = HTTPClient.parseSubscriptionUserInfo("total=500000; garbage; unknown=123; expire=bad")
        assertEquals(
            SubscriptionUserInfo(
                upload = -1L,
                download = -1L,
                total = 500000L,
                expire = -1L,
            ),
            partial,
        )
    }

    @Test
    fun `parseSubscriptionUserInfo returns null for blank or invalid headers`() {
        assertNull(HTTPClient.parseSubscriptionUserInfo(null))
        assertNull(HTTPClient.parseSubscriptionUserInfo("   "))
        assertNull(HTTPClient.parseSubscriptionUserInfo("foo=bar; baz=1"))
        assertNull(HTTPClient.parseSubscriptionUserInfo("upload=abc; total=xyz"))
    }

    @Test
    fun `validateRedirectUrl allows same-protocol and upgrade redirects and rejects non-http or downgrade`() {
        assertEquals(
            "https://example.com/sub2",
            HTTPClient.validateRedirectUrl(URL("https://example.com/sub1"), "/sub2").toString(),
        )
        assertEquals(
            "https://example.com/sub",
            HTTPClient.validateRedirectUrl(URL("http://example.com/sub"), "https://example.com/sub").toString(),
        )
        for (bad in listOf("file:///etc/passwd", "http://example.com/downgrade")) {
            try {
                HTTPClient.validateRedirectUrl(URL("https://example.com/sub"), bad)
                fail("Expected redirect rejection for $bad")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test
    fun `selectProxyCandidateFiles includes runtime-root json only in ROOT_TUN mode`() {
        val filesDir = File("/tmp/narabox-files")
        val profilePath = "/tmp/narabox-files/profile_1.json"

        val rootCandidates = HTTPClient.selectProxyCandidateFiles(ServiceMode.ROOT_TUN, filesDir, profilePath)
        assertEquals(listOf(File(filesDir, "runtime-root.json"), File(profilePath)), rootCandidates)

        val vpnCandidates = HTTPClient.selectProxyCandidateFiles(ServiceMode.VPN, filesDir, profilePath)
        assertEquals(listOf(File(profilePath)), vpnCandidates)

        val normalCandidates = HTTPClient.selectProxyCandidateFiles(ServiceMode.NORMAL, filesDir, profilePath)
        assertEquals(listOf(File(profilePath)), normalCandidates)
    }

    @Test
    fun `validateInitialUrl accepts http and https and rejects unsupported schemes`() {
        assertEquals("https://example.com/sub", HTTPClient.validateInitialUrl("https://example.com/sub").toString())
        assertEquals("http://example.com/sub", HTTPClient.validateInitialUrl("http://example.com/sub").toString())
        for (bad in listOf("file:///etc/passwd", "ftp://example.com/sub")) {
            try {
                HTTPClient.validateInitialUrl(bad)
                fail("Expected initial URL rejection for $bad")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test
    fun `getWithHeaders rejects unsupported URL scheme even when useProxy is false`() {
        HTTPClient().use { client ->
            try {
                client.getWithHeaders("file:///etc/passwd", customUserAgent = "test-ua", useProxy = false)
                fail("Expected scheme rejection on default non-proxy path")
            } catch (_: IllegalArgumentException) {
            }
        }
    }
}
