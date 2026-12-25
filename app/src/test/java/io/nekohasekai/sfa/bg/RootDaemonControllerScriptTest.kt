package io.nekohasekai.sfa.bg

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RootDaemonControllerScriptTest {
    @Test
    fun `buildResidualCleanupScript quotes rules tmp paths and cleans sing-box prefixed chains in two passes`() {
        val script = RootDaemonController.buildResidualCleanupScript(
            rulesFilePath = "/data/user/0/io.narabox.android/files/root-tun/root-tun-dns.rules",
            legacyRulesFilePath = "/data/user/0/io.narabox.android/files/root-tun-dns.rules",
            legacyPrioFilePath = "/data/user/0/io.narabox.android/files/root-tun-dns.prio",
            includeSharedSingTun = true,
        )
        assertTrue(
            script.contains("'/data/user/0/io.narabox.android/files/root-tun/root-tun-dns.rules.tmp'"),
        )
        assertTrue(
            script.contains("'/data/user/0/io.narabox.android/files/root-tun-dns.rules.tmp'"),
        )
        assertFalse(
            "shell must not reference unset Kotlin variable names",
            script.contains("\${rulesPath}") || script.contains("\${legacyRulesPath}"),
        )
        assertTrue(script.contains("/-j sing-box(-[A-Za-z0-9_.-]+)?( |\$)/"))
        assertTrue(script.contains("clean_singtun_iptables"))
        assertTrue(script.contains("table 2022"))
        // Flush loop must appear before delete loop so cross-chain references do not block -X.
        val flushIdx = script.indexOf("-F \"\$ch\"")
        val deleteIdx = script.indexOf("-X \"\$ch\"")
        assertTrue(flushIdx in 0 until deleteIdx)
    }

    @Test
    fun `buildResidualCleanupScript skips shared sing-tun and table 2022 when includeSharedSingTun is false`() {
        val script = RootDaemonController.buildResidualCleanupScript(
            rulesFilePath = "/data/user/0/io.narabox.android/files/root-tun/root-tun-dns.rules",
            legacyRulesFilePath = "/data/user/0/io.narabox.android/files/root-tun-dns.rules",
            legacyPrioFilePath = "/data/user/0/io.narabox.android/files/root-tun-dns.prio",
            includeSharedSingTun = false,
        )
        assertTrue(script.contains("narabox-dns-out"))
        assertTrue(script.contains("narabox-dns-v6blk"))
        assertFalse(script.contains("clean_singtun_iptables \"\$IPT\""))
        assertFalse(script.contains("table 2022"))
    }
}
