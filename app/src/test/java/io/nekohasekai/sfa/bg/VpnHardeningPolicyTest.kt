package io.nekohasekai.sfa.bg

import android.os.Build
import io.nekohasekai.libbox.RoutePrefix
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnHardeningPolicyTest {
    @Test
    fun `parseSoftNoFileLimit extracts soft limit and ignores unlimited`() {
        val sample =
            """
            Limit                     Soft Limit           Hard Limit           Units
            Max cpu time              unlimited            unlimited            seconds
            Max open files            1024                 32768                files
            Max processes             12345                12345                processes
            """.trimIndent()
        assertEquals(1024, VPNService.parseSoftNoFileLimit(sample))

        val highSample = "Max open files            32768                32768                files\n"
        assertEquals(32768, VPNService.parseSoftNoFileLimit(highSample))

        val unlimitedSample = "Max open files            unlimited            unlimited            files\n"
        assertNull(VPNService.parseSoftNoFileLimit(unlimitedSample))
        assertNull(VPNService.parseSoftNoFileLimit("unrelated content"))
    }

    @Test
    fun `computeFdWatermark applies 75 percent guard without Int overflow and disables below floor`() {
        assertEquals(768, VPNService.computeFdWatermark(1024))
        assertEquals(24576, VPNService.computeFdWatermark(32768))
        // 1073741824 * 3 would overflow 32-bit Int if computed without Long arithmetic.
        assertEquals(805306368, VPNService.computeFdWatermark(1_073_741_824))
        assertEquals(0, VPNService.computeFdWatermark(256))
        assertEquals(0, VPNService.computeFdWatermark(128))
    }

    @Test
    fun `isAddressWithinPrefixes pins virtual TUN DNS only and skips external DNS servers`() {
        val tunPrefixes = listOf(
            RoutePrefix("172.19.0.1", 30, "255.255.255.252"),
            RoutePrefix("fdfe:dcba:9876::1", 126, ""),
        )
        assertTrue(VPNService.isAddressWithinPrefixes("172.19.0.2", tunPrefixes))
        assertTrue(VPNService.isAddressWithinPrefixes("fdfe:dcba:9876::2", tunPrefixes))
        assertFalse("external LAN DNS must not be pinned into VPN", VPNService.isAddressWithinPrefixes("192.168.1.1", tunPrefixes))
        assertFalse("external public DNS must not be pinned into VPN", VPNService.isAddressWithinPrefixes("223.5.5.5", tunPrefixes))
        assertFalse(VPNService.isAddressWithinPrefixes("", tunPrefixes))
    }

    @Test
    fun `resolveUnderlyingNetworkMode uses Offline when defaultNetwork is null`() {
        assertEquals(
            VPNService.UnderlyingNetworkMode.Offline,
            VPNService.resolveUnderlyingNetworkMode(Build.VERSION_CODES.P, null),
        )
        assertEquals(
            VPNService.UnderlyingNetworkMode.Offline,
            VPNService.resolveUnderlyingNetworkMode(Build.VERSION_CODES.UPSIDE_DOWN_CAKE, null),
        )
    }
}
