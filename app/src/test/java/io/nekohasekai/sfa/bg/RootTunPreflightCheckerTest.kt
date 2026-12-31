package io.nekohasekai.sfa.bg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RootTunPreflightCheckerTest {
    @Test
    fun `buildProbeScript wraps commands in POSIX subshell without awk or top-level exit`() {
        val script = RootTunPreflightChecker.buildProbeScript(
            baseDirPath = "/data/user/0/io.narabox.android/files/root-tun",
            sharedDirtyPath = "/data/user/0/io.narabox.android/files/root-tun.shared-dirty",
        )
        assertTrue(script.trimStart().startsWith("("))
        assertTrue(script.trimEnd().endsWith(")"))
        assertFalse("must not use awk", script.contains("awk"))
        assertFalse("must not call exit inside libsu job", Regex("""\bexit\b""").containsMatchIn(script))
        assertTrue(script.contains("root-tun-dns.dirty"))
        assertTrue(script.contains("root-tun.shared-dirty"))
        assertTrue(script.contains("narabox-dns-v6guard"))
        assertTrue(script.contains("narabox-v6-blk"))
        assertTrue(
            "preflight must probe the IPv4 postrouting guard in iptables mangle",
            script.contains("mangle:narabox-dns-v4guard"),
        )
    }

    @Test
    fun `parseProbeOutput reports UNSUPPORTED when root is denied`() {
        val report = RootTunPreflightChecker.parseProbeOutput(
            lines = emptyList(),
            rootGranted = false,
            rootTunActive = false,
        )
        assertEquals(PreflightResult.UNSUPPORTED, report.result)
        assertEquals(1, report.failCount)
        assertEquals(PreflightCheckId.ROOT_ACCESS, report.findings.single().id)
    }

    @Test
    fun `parseProbeOutput reports PASSED on full healthy Android kernel`() {
        val lines = listOf(
            "UID=0",
            "KERNEL=4.19.325-perf+",
            "ARCH=aarch64",
            "TUN_DEV=/dev/tun",
            "IPT_BIN=/system/bin/iptables",
            "IPT6_BIN=/system/bin/ip6tables",
            "IPTR_BIN=/system/bin/iptables-restore",
            "IPT6R_BIN=/system/bin/ip6tables-restore",
            "IPT_WAIT=w2",
            "IPT_NAT=ok",
            "IPT_MANGLE=ok",
            "IPT6_FILTER=ok",
            "IPT6_MANGLE=ok",
            "IP4_RULE=ok",
            "IP6_RULE=ok",
            "IPT_TARGETS=REDIRECT TPROXY MARK CONNMARK NFQUEUE",
            "IPT_MATCHES=owner mac conntrack mark connmark",
            "NFQUEUE_PROC=present",
            "DIRTY_FILES=",
            "NARABOX_CHAINS=2",
        )
        val report = RootTunPreflightChecker.parseProbeOutput(
            lines = lines,
            rootGranted = true,
            rootTunActive = true,
        )
        assertEquals(PreflightResult.PASSED, report.result)
        assertEquals("4.19.325-perf+", report.kernelRelease)
        assertEquals("aarch64", report.architecture)
        assertEquals(8, report.passCount)
        assertEquals(0, report.warnCount)
        assertEquals(0, report.failCount)
    }

    @Test
    fun `parseProbeOutput flags leftover chains and dirty state when stopped`() {
        val lines = listOf(
            "UID=0",
            "KERNEL=5.15.100",
            "ARCH=aarch64",
            "TUN_DEV=/dev/tun",
            "IPT_BIN=/system/bin/iptables",
            "IPT6_BIN=/system/bin/ip6tables",
            "IPTR_BIN=/system/bin/iptables-restore",
            "IPT6R_BIN=missing",
            "IPT_WAIT=w",
            "IPT_NAT=ok",
            "IPT_MANGLE=ok",
            "IPT6_FILTER=ok",
            "IPT6_MANGLE=ok",
            "IP4_RULE=ok",
            "IP6_RULE=ok",
            "IPT_TARGETS=unreadable",
            "IPT_MATCHES=unreadable",
            "NFQUEUE_PROC=absent",
            "DIRTY_FILES=",
            "NARABOX_CHAINS=3",
        )
        val report = RootTunPreflightChecker.parseProbeOutput(
            lines = lines,
            rootGranted = true,
            rootTunActive = false,
        )
        assertEquals(PreflightResult.PASSED_WITH_WARNINGS, report.result)
        val residual = report.findings.first { it.id == PreflightCheckId.RESIDUAL_STATE }
        assertEquals(PreflightStatus.WARN, residual.status)
        assertTrue(residual.detail.contains("3 leftover"))
        val restore = report.findings.first { it.id == PreflightCheckId.IPTABLES_RESTORE }
        assertEquals(PreflightStatus.WARN, restore.status)
    }

    @Test
    fun `parseProbeOutput reports UNSUPPORTED when dev tun is missing`() {
        val lines = listOf(
            "UID=0",
            "KERNEL=6.1.0",
            "ARCH=aarch64",
            "TUN_DEV=missing",
            "IPT_BIN=/system/bin/iptables",
            "IPT_WAIT=w2",
            "IPT_NAT=ok",
            "IPT_MANGLE=ok",
            "IP4_RULE=ok",
            "IP6_RULE=ok",
        )
        val report = RootTunPreflightChecker.parseProbeOutput(
            lines = lines,
            rootGranted = true,
            rootTunActive = false,
        )
        assertEquals(PreflightResult.UNSUPPORTED, report.result)
        assertEquals(
            PreflightStatus.FAIL,
            report.findings.first { it.id == PreflightCheckId.TUN_DEVICE }.status,
        )
    }

    @Test
    fun `buildProbeScript does not retry unbounded iptables -w on rc=4 xtables lock timeout`() {
        val script = RootTunPreflightChecker.buildProbeScript(
            baseDirPath = "/tmp/root-tun",
            sharedDirtyPath = "/tmp/shared.dirty",
        )
        assertTrue("preflight script must define ipt_exec helper", script.contains("ipt_exec()"))
        assertTrue("preflight script must short-circuit on rc=4 lock timeout", script.contains("-eq 4"))
        assertFalse(
            "preflight script must not unconditionally chain || iptables -w after -w 2 failure",
            script.contains("|| \"\$IPT\" -w -t"),
        )
    }
}
