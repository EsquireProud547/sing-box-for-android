package io.nekohasekai.sfa.compose.screen.dashboard

import io.nekohasekai.sfa.compose.screen.tools.DiagnosticsViewModel
import io.nekohasekai.sfa.constant.ServiceMode
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.override.RuntimeTunParams
import io.nekohasekai.sfa.utils.ExitInfoClient
import io.nekohasekai.sfa.utils.ProbeRoutingKind
import io.nekohasekai.sfa.utils.ResolvedProbeRouting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class RouteBreadcrumbsAndExitInfoTest {
    @Test
    fun `buildRouteBreadcrumbs walks chain with delay and middle ellipsis`() {
        val groups = listOf(
            RouteGroupNode("Proxy", selectable = true, selected = "Region", itemDelays = mapOf("Region" to 0)),
            RouteGroupNode("Region", selectable = true, selected = "HK", itemDelays = mapOf("HK" to 0)),
            RouteGroupNode("HK", selectable = true, selected = "HK-Auto", itemDelays = mapOf("HK-Auto" to 0)),
            RouteGroupNode("HK-Auto", selectable = false, selected = "HK-01", itemDelays = mapOf("HK-01" to 42)),
        )
        val summary = buildRouteBreadcrumbs(groups, maxVisible = 4)
        assertEquals(listOf("Proxy", "Region", "HK", "HK-Auto", "HK-01"), summary.fullPath)
        assertEquals(listOf("Proxy", "Region", "…", "HK-Auto", "HK-01"), summary.displaySegments)
        assertEquals(42, summary.leafDelayMs)
        assertTrue(summary.truncated)
    }

    @Test
    fun `buildRouteBreadcrumbs guards cycles`() {
        val groups = listOf(
            RouteGroupNode("A", selectable = true, selected = "B"),
            RouteGroupNode("B", selectable = true, selected = "A"),
        )
        val summary = buildRouteBreadcrumbs(groups)
        assertEquals(listOf("A", "B"), summary.fullPath)
        assertFalse(summary.truncated)
    }

    @Test
    fun `ExitInfoClient parses multiple providers and masks IP`() {
        val ipSb = ExitInfoClient.parseExitInfoJson(
            """{"ip":"1.2.3.4","asn":13335,"asn_organization":"Cloudflare, Inc.","country":"United States","country_code":"US"}""",
        )
        assertNotNull(ipSb)
        assertEquals("1.2.3.4", ipSb!!.ip)
        assertEquals("AS13335", ipSb.asn)
        assertEquals("AS13335 · Cloudflare, Inc.", ipSb.asnOperatorSummary)
        assertEquals("US", ipSb.countryCode)

        val ipWho = ExitInfoClient.parseExitInfoJson(
            """{"success":true,"ip":"2001:db8::1","country":"Japan","country_code":"JP","connection":{"asn":2497,"org":"IIJ"}}""",
        )
        assertNotNull(ipWho)
        assertEquals("AS2497 · IIJ", ipWho!!.asnOperatorSummary)

        val ipInfo = ExitInfoClient.parseExitInfoJson(
            """{"ip":"8.8.8.8","country":"US","org":"AS15169 Google LLC"}""",
        )
        assertNotNull(ipInfo)
        assertEquals("AS15169", ipInfo!!.asn)
        assertEquals("Google LLC", ipInfo.organization)

        // Separate asn + org fields and lowercase 2-letter country must preserve org without duplicate country.
        val ipApiStyle = ExitInfoClient.parseExitInfoJson(
            """{"ip":"9.9.9.9","asn":"AS19281","org":"Quad9","country":"ch"}""",
        )
        assertNotNull(ipApiStyle)
        assertEquals("AS19281", ipApiStyle!!.asn)
        assertEquals("Quad9", ipApiStyle.organization)
        assertEquals("CH", ipApiStyle.countryCode)
        assertEquals("", ipApiStyle.country)

        assertNull(ExitInfoClient.parseExitInfoJson("""{"success":false,"ip":"1.2.3.4"}"""))

        assertEquals("1.•••.•••.4", ExitInfoClient.maskIpAddress("1.2.3.4"))
        assertEquals("2001:••••:••••:1", ExitInfoClient.maskIpAddress("2001:db8::1"))
        val maskedMapped = ExitInfoClient.maskIpAddress("::ffff:198.51.100.42")
        assertFalse("IPv4-mapped IPv6 privacy mask must never leak full IPv4: $maskedMapped", maskedMapped.contains("198.51.100.42"))
        assertTrue(maskedMapped.endsWith(".42"))
    }

    @Test
    fun `fakeip detection matches sing-box ranges mapped IPv6 and custom profile fakeip CIDRs`() {
        assertTrue(DiagnosticsViewModel.isFakeIpAddress(InetAddress.getByName("198.18.0.1")))
        assertTrue(DiagnosticsViewModel.isFakeIpAddress(InetAddress.getByName("198.19.255.254")))
        assertTrue(DiagnosticsViewModel.isFakeIpAddress(InetAddress.getByName("2001:2::1")))
        assertTrue(DiagnosticsViewModel.isFakeIpAddress(InetAddress.getByName("fc00::1234")))
        val mappedFakeV4 = InetAddress.getByAddress(
            byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, -1, -1, 198.toByte(), 18, 0, 9),
        )
        assertTrue(DiagnosticsViewModel.isFakeIpAddress(mappedFakeV4))
        assertTrue(
            DiagnosticsViewModel.isFakeIpAddress(
                InetAddress.getByName("10.255.0.5"),
                extraFakeIpCidrs = listOf("10.255.0.0/16", "fd00:dead::/48"),
            ),
        )
        assertTrue(
            DiagnosticsViewModel.isFakeIpAddress(
                InetAddress.getByName("fd00:dead::9"),
                extraFakeIpCidrs = listOf("10.255.0.0/16", "fd00:dead::/48"),
            ),
        )

        assertFalse(DiagnosticsViewModel.isFakeIpAddress(InetAddress.getByName("1.1.1.1")))
        assertFalse(DiagnosticsViewModel.isFakeIpAddress(InetAddress.getByName("198.20.0.1")))
        assertFalse(DiagnosticsViewModel.isFakeIpAddress(InetAddress.getByName("2606:4700:4700::1111")))
        assertFalse(DiagnosticsViewModel.isFakeIpAddress(InetAddress.getByName("fd00::1")))
    }

    @Test
    fun `diagnostics host parser handles uppercase schemes credentials query strings and bracketed IPv6`() {
        assertEquals("www.google.com", DiagnosticsViewModel.extractLookupHost("  HTTPS://www.google.com/generate_204?x=1  "))
        assertEquals("sub.example.com", DiagnosticsViewModel.extractLookupHost("https://user:s3cr3t@sub.example.com:8443/api?token=abc"))
        assertEquals("example.org", DiagnosticsViewModel.extractLookupHost("example.org?foo=bar#baz"))
        assertEquals("2001:4860:4860::8888", DiagnosticsViewModel.extractLookupHost("[2001:4860:4860::8888]:443"))
        assertEquals("2001:4860:4860::8888", DiagnosticsViewModel.extractLookupHost("2001:4860:4860::8888"))
        assertEquals("", DiagnosticsViewModel.extractLookupHost("   "))

        // Captive-portal 302 redirects on generate_204 / hotspot-detect must NOT be marked reachable.
        assertTrue(DiagnosticsViewModel.isHttpStatusReachable(204, disallowRedirects = true))
        assertTrue(DiagnosticsViewModel.isHttpStatusReachable(200, disallowRedirects = false))
        assertFalse(DiagnosticsViewModel.isHttpStatusReachable(302, disallowRedirects = true))
        assertFalse(DiagnosticsViewModel.isHttpStatusReachable(302, disallowRedirects = false))
    }

    @Test
    fun `computeDnsBypassesCore detects disabled dns mode exclude root and whitelist default root policy`() {
        val rootLocal = ResolvedProbeRouting(
            kind = ProbeRoutingKind.LOCAL_PROXY,
            activeServiceMode = ServiceMode.ROOT_TUN,
            endpointLabel = "http://127.0.0.1:7894",
        )
        assertFalse(
            DiagnosticsViewModel.computeDnsBypassesCore(
                routing = rootLocal,
                tunRootProcessPolicy = RuntimeTunParams.ROOT_POLICY_INCLUDE,
                tunDnsMode = "hijack",
                perAppProxyEnabled = false,
                perAppProxyMode = Settings.PER_APP_PROXY_EXCLUDE,
            ),
        )
        assertTrue(
            DiagnosticsViewModel.computeDnsBypassesCore(
                routing = rootLocal,
                tunRootProcessPolicy = RuntimeTunParams.ROOT_POLICY_INCLUDE,
                tunDnsMode = "disabled",
                perAppProxyEnabled = false,
                perAppProxyMode = Settings.PER_APP_PROXY_EXCLUDE,
            ),
        )
        assertTrue(
            DiagnosticsViewModel.computeDnsBypassesCore(
                routing = rootLocal,
                tunRootProcessPolicy = RuntimeTunParams.ROOT_POLICY_EXCLUDE,
                tunDnsMode = "hijack",
                perAppProxyEnabled = false,
                perAppProxyMode = Settings.PER_APP_PROXY_EXCLUDE,
            ),
        )
        assertTrue(
            DiagnosticsViewModel.computeDnsBypassesCore(
                routing = rootLocal,
                tunRootProcessPolicy = RuntimeTunParams.ROOT_POLICY_DEFAULT,
                tunDnsMode = "hijack",
                perAppProxyEnabled = true,
                perAppProxyMode = Settings.PER_APP_PROXY_INCLUDE,
            ),
        )
        assertFalse(
            DiagnosticsViewModel.computeDnsBypassesCore(
                routing = ResolvedProbeRouting(ProbeRoutingKind.VPN_TUN, ServiceMode.VPN),
                tunRootProcessPolicy = RuntimeTunParams.ROOT_POLICY_EXCLUDE,
                tunDnsMode = "disabled",
                perAppProxyEnabled = true,
                perAppProxyMode = Settings.PER_APP_PROXY_INCLUDE,
            ),
        )
    }
}
