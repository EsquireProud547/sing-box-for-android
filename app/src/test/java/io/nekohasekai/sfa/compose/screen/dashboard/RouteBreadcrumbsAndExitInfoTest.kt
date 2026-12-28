package io.nekohasekai.sfa.compose.screen.dashboard

import io.nekohasekai.sfa.compose.screen.tools.DiagnosticsViewModel
import io.nekohasekai.sfa.utils.ExitInfoClient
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

        assertNull(ExitInfoClient.parseExitInfoJson("""{"success":false,"ip":"1.2.3.4"}"""))

        assertEquals("1.•••.•••.4", ExitInfoClient.maskIpAddress("1.2.3.4"))
        assertEquals("2001:••••:••••:1", ExitInfoClient.maskIpAddress("2001:db8::1"))
    }

    @Test
    fun `fakeip detection matches sing-box ranges only`() {
        assertTrue(DiagnosticsViewModel.isFakeIpAddress(InetAddress.getByName("198.18.0.1")))
        assertTrue(DiagnosticsViewModel.isFakeIpAddress(InetAddress.getByName("198.19.255.254")))
        assertTrue(DiagnosticsViewModel.isFakeIpAddress(InetAddress.getByName("2001:2::1")))
        assertTrue(DiagnosticsViewModel.isFakeIpAddress(InetAddress.getByName("fc00::1234")))

        assertFalse(DiagnosticsViewModel.isFakeIpAddress(InetAddress.getByName("1.1.1.1")))
        assertFalse(DiagnosticsViewModel.isFakeIpAddress(InetAddress.getByName("198.20.0.1")))
        assertFalse(DiagnosticsViewModel.isFakeIpAddress(InetAddress.getByName("2606:4700:4700::1111")))
        assertFalse(DiagnosticsViewModel.isFakeIpAddress(InetAddress.getByName("fd00::1")))
    }
}
