package io.nekohasekai.sfa.bg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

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
        assertFalse(
            "cleanup script must not rely on awk (absent on legacy Android API 23-28)",
            script.contains("awk "),
        )
        assertTrue(script.contains("extract_singtun_del_rules"))
        assertTrue(script.contains("extract_singtun_chains"))
        assertTrue(script.contains("\"-D \${line#-A }\""))
        assertTrue(script.contains("--noflush -w 2"))
        assertTrue(
            "iptables-restore failure must fall back to per-rule deletion instead of swallowing with || true",
            script.contains("""if ! restore_apply "${'$'}restore_bin" "${'$'}tbl" "${'$'}del_rules"; then"""),
        )
        assertTrue(script.contains("narabox-dns-mark"))
        assertTrue(script.contains("inet_mark)"))
        assertTrue(script.contains("inet6_mark)"))
        assertTrue(script.contains("flush_pref1_tables"))
        assertTrue(script.contains("set -f"))
        assertTrue(script.contains("clean_singtun_iptables"))
        assertTrue(script.contains("table 2022"))
        assertTrue(script.contains("ip rule del pref 1"))
        assertTrue(script.contains("ip -6 rule del pref 1"))
        assertTrue(script.contains("-D \"\$hk\" -p \"\$proto\" --dport 53 -j \"\$ch\""))
        assertTrue(script.contains("-D \"\$hk\" -j \"\$ch\""))
        assertTrue(script.contains("inet_goto)"))
        assertTrue(script.contains("inet6_goto)"))
        val trimmedLines = script.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        assertEquals("(", trimmedLines.first())
        assertEquals(listOf("exit \"\$clean_rc\"", ")"), trimmedLines.takeLast(2))
        // Flush loop must appear before delete loop so cross-chain references do not block -X.
        val flushIdx = script.indexOf("-F \"\$ch\"")
        val deleteIdx = script.indexOf("-X \"\$ch\"")
        assertTrue(flushIdx in 0 until deleteIdx)
    }

    @Test
    fun `buildResidualCleanupScript includes custom iproute2 route tables when provided`() {
        val script = RootDaemonController.buildResidualCleanupScript(
            rulesFilePath = "/data/user/0/io.narabox.android/files/root-tun/root-tun-dns.rules",
            legacyRulesFilePath = "/data/user/0/io.narabox.android/files/root-tun-dns.rules",
            legacyPrioFilePath = "/data/user/0/io.narabox.android/files/root-tun-dns.prio",
            includeSharedSingTun = true,
            extraRouteTables = setOf(2099),
        )
        assertTrue(script.contains("table 2022"))
        assertTrue(script.contains("table 2099"))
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
        assertTrue(script.contains("clean_chain \"\$IP6T\" mangle POSTROUTING narabox-dns-v6guard"))
        assertTrue(
            "cleanup script must sweep the IPv4 postrouting guard from iptables mangle",
            script.contains("clean_chain \"\$IPT\" mangle POSTROUTING narabox-dns-v4guard"),
        )
        assertTrue(script.contains("clean_chain \"\$IPT\" mangle OUTPUT narabox-mss-out"))
        assertTrue(script.contains("clean_chain \"\$IP6T\" mangle PREROUTING narabox-mss-in"))
        assertFalse(script.contains("clean_singtun_iptables \"\$IPT\""))
        assertFalse(script.contains("table 2022"))
        assertFalse(script.contains("ip rule del pref 1"))
    }

    @Test
    fun `buildBootScript falls back to startservice for legacy Android APIs`() {
        val script = RootDaemonController.buildBootScript("io.narabox.android")
        assertTrue(script.contains("am start-foreground-service --user 0 -n \"\$PKG/io.nekohasekai.sfa.bg.RootTunService\""))
        assertTrue(script.contains("am startservice --user 0 -n \"\$PKG/io.nekohasekai.sfa.bg.RootTunService\""))
    }

    @Test
    fun `buildStartCommand omits OOM limit flags when oomKillerEnabled is false and includes them when true`() {
        val defaultCmd = RootDaemonController.buildStartCommand(
            binPath = "/data/app/libboxcore.so",
            configPath = "/files/runtime-root.json",
            baseDirPath = "/files/root-tun",
            workingDirPath = "/ext/files",
            tempDirPath = "/cache",
            uid = 10123,
            gid = 10123,
            pidPath = "/files/root-tun.pid",
            logPath = "/files/root-stderr.log",
            oomKillerEnabled = false,
            oomKillerDisabled = true,
            oomMemoryLimitMB = 50,
        )
        assertFalse(defaultCmd.contains("--oom-killer-enabled"))
        assertFalse(defaultCmd.contains("--oom-killer-disabled"))
        assertFalse(defaultCmd.contains("--oom-memory-limit"))
        assertTrue(defaultCmd.contains("--stderr-log '/files/root-stderr.log'"))
        assertFalse(defaultCmd.contains(" >> '/files/root-stderr.log'"))
        assertTrue(defaultCmd.contains(">/dev/null 2>&1 </dev/null"))

        val enabledCmd = RootDaemonController.buildStartCommand(
            binPath = "/data/app/libboxcore.so",
            configPath = "/files/runtime-root.json",
            baseDirPath = "/files/root-tun",
            workingDirPath = "/ext/files",
            tempDirPath = "/cache",
            uid = 10123,
            gid = 10123,
            pidPath = "/files/root-tun.pid",
            logPath = "/files/root-stderr.log",
            oomKillerEnabled = true,
            oomKillerDisabled = true,
            oomMemoryLimitMB = 64,
        )
        assertTrue(enabledCmd.contains("--oom-killer-enabled"))
        assertTrue(enabledCmd.contains("--oom-killer-disabled"))
        assertTrue(enabledCmd.contains("--oom-memory-limit 67108864"))
        assertFalse(defaultCmd.contains("--tcp-mss"))

        val clampCmd = RootDaemonController.buildStartCommand(
            binPath = "/data/app/libboxcore.so",
            configPath = "/files/runtime-root.json",
            baseDirPath = "/files/root-tun",
            workingDirPath = "/ext/files",
            tempDirPath = "/cache",
            uid = 10123,
            gid = 10123,
            pidPath = "/files/root-tun.pid",
            logPath = "/files/root-stderr.log",
            oomKillerEnabled = false,
            oomKillerDisabled = false,
            oomMemoryLimitMB = 0,
            tcpMss = 1160,
        )
        assertTrue(clampCmd.contains(" --tcp-mss 1160"))
    }

    @Test
    fun `buildVerifiedSignalScript checks non-zombie state and starttime ticks before signaling`() {
        val script = RootDaemonController.buildVerifiedSignalScript(pid = 4321, expectedTicks = 987654L, signal = "USR1")
        assertTrue(script.contains("IFS= read -r stat_line < /proc/4321/stat 2>/dev/null || exit 0"))
        assertFalse(script.contains("cat /proc/4321/stat"))
        assertTrue(script.contains("set -f"))
        assertTrue(script.contains("\"\$1\" != \"Z\""))
        assertTrue(script.contains("\"\${20}\" = \"987654\""))
        assertTrue(script.contains("kill -USR1 4321"))
    }

    @Test
    fun `buildStopAndWaitScript verifies starttime ticks before SIGTERM and SIGKILL in one shell`() {
        val verified = RootDaemonController.buildStopAndWaitScript(pid = 4321, expectedTicks = 987654L)
        assertTrue(verified.contains("IFS= read -r stat_line < /proc/4321/stat 2>/dev/null || return 1"))
        assertFalse(verified.contains("cat /proc/4321/stat"))
        assertTrue(verified.contains("set -f"))
        assertTrue(verified.contains("\"\$1\" != \"Z\""))
        assertTrue(verified.contains("\"\${20}\" = \"987654\""))
        assertTrue(verified.contains("kill -TERM 4321"))
        assertTrue(verified.contains("kill -KILL 4321"))
        assertTrue(verified.contains("echo EXITED_CLEAN"))
        assertTrue(verified.contains("echo KILLED"))

        val fallback = RootDaemonController.buildStopAndWaitScript(pid = 4321, expectedTicks = 0L)
        assertFalse(fallback.contains("\"\${20}\" = \"0\""))
        assertTrue(fallback.contains("[ \"\$1\" != \"Z\" ] && true"))
        // Legacy toybox without fractional sleep must advance by 10 tenths on 1s fallback.
        assertTrue(verified.contains("if sleep 0.1 2>/dev/null; then"))
        assertTrue(verified.contains("i=\$((i + 10))"))
    }

    @Test
    fun `formatSharedDirtyMarker and parseSharedDirtyTables preserve custom route tables`() {
        val marker = RootDaemonController.formatSharedDirtyMarker(setOf(2022, 2099, 2050, 0, -1))
        assertEquals("2050,2099", marker)
        assertEquals("dirty", RootDaemonController.formatSharedDirtyMarker(emptySet()))

        val tmp = File.createTempFile("narabox-shared-dirty-test", ".tmp")
        try {
            tmp.writeText(marker)
            assertEquals(setOf(2050, 2099), RootDaemonController.parseSharedDirtyTables(tmp))

            tmp.writeText("dirty")
            assertEquals(emptySet<Int>(), RootDaemonController.parseSharedDirtyTables(tmp))
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun `readLogTail returns only bounded tail lines without loading full file`() {
        val tmp = File.createTempFile("narabox-stderr-test", ".log")
        try {
            val content = (1..200).joinToString("\n") { "line-$it" }
            tmp.writeText(content)
            val tail = RootDaemonController.readLogTail(tmp, maxLines = 3, maxBytes = 64)
            assertEquals("line-198\nline-199\nline-200", tail)
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun `parseState accepts valid pid and ticks and rejects zero or malformed entries`() {
        val valid = RootDaemonController.parseState(" 4321:987654\n")
        assertEquals(4321, valid?.pid)
        assertEquals(987654L, valid?.startTimeTicks)

        for (bad in listOf("", "4321", "4321:0", "0:987654", "-1:987654", "4321:-5", "abc:123", "1:2:3")) {
            assertEquals("Expected null for state '$bad'", null, RootDaemonController.parseState(bad))
        }
    }

    @Test
    fun `extractConfiguredRouteTables returns custom TUN table indices excluding default 2022`() {
        val tmp = File.createTempFile("narabox-rt-test", ".json")
        try {
            tmp.writeText(
                """
                {
                  "inbounds": [
                    { "type": "tun", "iproute2_table_index": 2022 },
                    { "type": "tun", "iproute2_table_index": 2099 },
                    { "type": "tun", "iproute2_table_index": 0 },
                    { "type": "mixed", "iproute2_table_index": 3000 }
                  ]
                }
                """.trimIndent(),
            )
            assertEquals(setOf(2099), RootDaemonController.extractConfiguredRouteTables(tmp))

            tmp.writeText("not-valid-json{{{")
            assertEquals(emptySet<Int>(), RootDaemonController.extractConfiguredRouteTables(tmp))
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun `buildBootScript guards FBE files timeout and passes user 0`() {
        val script = RootDaemonController.buildBootScript("io.narabox.android")
        assertTrue(
            script.contains("[ -d \"/data/user/0/\$PKG/files\" ] && [ -r \"/data/user/0/\$PKG/files\" ] || exit 0"),
        )
        assertTrue(script.contains("am start-foreground-service --user 0 -n \"\$PKG/io.nekohasekai.sfa.bg.RootTunService\""))
        assertTrue(script.contains("am startservice --user 0 -n \"\$PKG/io.nekohasekai.sfa.bg.RootTunService\""))
    }

    @Test
    fun `buildResidualCleanupScript resolves iptables and restore binary via command -v`() {
        val script = RootDaemonController.buildResidualCleanupScript(
            rulesFilePath = "/data/user/0/io.narabox.android/files/root-tun/root-tun-dns.rules",
            legacyRulesFilePath = "/data/user/0/io.narabox.android/files/root-tun-dns.rules",
            legacyPrioFilePath = "/data/user/0/io.narabox.android/files/root-tun-dns.prio",
        )
        assertTrue(script.contains("command -v iptables"))
        assertTrue(script.contains("command -v ip6tables"))
        assertTrue(script.contains("command -v \"\$rb\""))
        assertFalse(script.contains("[ ! -x \"\$restore_bin\" ]"))
    }

    @Test
    fun `buildResidualCleanupScript returns non-zero on xtables lock and zero on clean POSIX sh run`() {
        val shBin = File("/bin/sh")
        if (!shBin.exists()) return
        val tempDir = Files.createTempDirectory("narabox-cleanup-sh-").toFile()
        try {
            val rulesFile = File(tempDir, "root-tun-dns.rules").apply {
                writeText("inet 8999 2022 172.19.0.2/32\ninet_goto 8998 9010 0x4000000 1.1.1.1/32\ninet_nop 9000\n")
            }
            val legacyRules = File(tempDir, "legacy.rules")
            val legacyPrio = File(tempDir, "legacy.prio")
            val ipLog = File(tempDir, "ip.log")

            // Mock binaries on PATH (override /system/bin fallback via script edit to use PATH lookup).
            File(tempDir, "ip").apply {
                writeText("#!/bin/sh\necho \"\$*\" >> ${ipLog.absolutePath}\nexit 1\n")
                setExecutable(true)
            }
            File(tempDir, "ndc").apply {
                writeText("#!/bin/sh\nexit 0\n")
                setExecutable(true)
            }
            val ipt = File(tempDir, "iptables").apply {
                writeText(
                    """
                    #!/bin/sh
                    case " $* " in
                      *" -D "*) exit 1 ;;
                      *" -S "*) exit 0 ;;
                    esac
                    exit 0
                    """.trimIndent() + "\n",
                )
                setExecutable(true)
            }
            val ip6t = File(tempDir, "ip6tables").apply {
                writeText(ipt.readText())
                setExecutable(true)
            }
            val script = RootDaemonController.buildResidualCleanupScript(
                rulesFilePath = rulesFile.absolutePath,
                legacyRulesFilePath = legacyRules.absolutePath,
                legacyPrioFilePath = legacyPrio.absolutePath,
                includeSharedSingTun = true,
            )
                .replace("IPT=/system/bin/iptables", "IPT=${ipt.absolutePath}")
                .replace("IP6T=/system/bin/ip6tables", "IP6T=${ip6t.absolutePath}")

            val pbOk = ProcessBuilder("/bin/sh", "-c", script).apply {
                environment()["PATH"] = "${tempDir.absolutePath}:${System.getenv("PATH")}"
            }.start()
            assertEquals(0, pbOk.waitFor())
            assertFalse(rulesFile.exists())
            val loggedIp = ipLog.readText()
            assertTrue(loggedIp.contains("rule del prio 8999 table 2022 to 172.19.0.2/32"))
            assertTrue(loggedIp.contains("rule del prio 8998 fwmark 0x4000000/0x4000000 to 1.1.1.1/32 goto 9010"))
            assertTrue(loggedIp.contains("rule del prio 9000 nop"))
            assertTrue(loggedIp.contains("rule del prio 9000"))
            assertTrue(loggedIp.contains("rule del prio 9010"))
            assertTrue(loggedIp.contains("-6 rule del prio 9000"))
            assertTrue(loggedIp.contains("-6 rule del prio 9010"))

            // Simulate xtables lock (exit 4): script must return non-zero instead of 0.
            ipt.writeText("#!/bin/sh\nexit 4\n")
            val pbLock = ProcessBuilder("/bin/sh", "-c", script).apply {
                environment()["PATH"] = "${tempDir.absolutePath}:${System.getenv("PATH")}"
            }.start()
            assertEquals(1, pbLock.waitFor())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `buildResidualCleanupScript and shared dirty marker handle custom iproute2_rule_index`() {
        val tempDir = Files.createTempDirectory("narabox-rule-index-").toFile()
        try {
            val cfgFile = File(tempDir, "runtime-root.json").apply {
                writeText(
                    """
                    {
                      "inbounds": [
                        { "type": "tun", "iproute2_table_index": 2099, "iproute2_rule_index": 9100 }
                      ]
                    }
                    """.trimIndent(),
                )
            }
            val tables = RootDaemonController.extractConfiguredRouteTables(cfgFile)
            val ruleIndexes = RootDaemonController.extractConfiguredRuleIndexes(cfgFile)
            assertEquals(setOf(2099), tables)
            assertEquals(setOf(9100), ruleIndexes)

            val markerFile = File(tempDir, "root-tun.shared-dirty").apply {
                writeText(RootDaemonController.formatSharedDirtyMarker(tables, ruleIndexes))
            }
            assertEquals("2099,rule:9100", markerFile.readText())
            assertEquals(setOf(2099), RootDaemonController.parseSharedDirtyTables(markerFile))
            assertEquals(setOf(9100), RootDaemonController.parseSharedDirtyRuleIndexes(markerFile))

            val script = RootDaemonController.buildResidualCleanupScript(
                rulesFilePath = "/data/user/0/io.narabox.android/files/root-tun/root-tun-dns.rules",
                legacyRulesFilePath = "/data/user/0/io.narabox.android/files/root-tun-dns.rules",
                legacyPrioFilePath = "/data/user/0/io.narabox.android/files/root-tun-dns.prio",
                includeSharedSingTun = true,
                extraRouteTables = tables,
                extraRuleIndexes = ruleIndexes,
            )
            assertTrue(script.contains("p=9000"))
            assertTrue(script.contains("p=9100"))
            assertTrue(script.contains("-le 9110"))
            assertTrue(script.contains("inet_nop)"))
            assertTrue(script.contains("inet6_nop)"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `buildResidualCleanupScript avoids subshell lock loss, rechecks jumps, and loops persisted rules`() {
        val script = RootDaemonController.buildResidualCleanupScript(
            rulesFilePath = "/data/user/0/io.narabox.android/files/root-tun/root-tun-dns.rules",
            legacyRulesFilePath = "/data/user/0/io.narabox.android/files/root-tun-dns.rules",
            legacyPrioFilePath = "/data/user/0/io.narabox.android/files/root-tun-dns.prio",
            includeSharedSingTun = true,
        )
        assertTrue(script.contains("done <<EOF"))
        assertTrue(script.contains("""[ "${'$'}rc" -eq 4 ] && clean_rc=1"""))
        assertTrue(script.contains("""extract_singtun_del_rules)" ]"""))
        assertTrue(script.contains("del_persisted_rule()"))
        assertTrue(script.contains("""[ "${'$'}rf_clean" -eq 1 ] && [ "${'$'}clean_rc" -eq 0 ] && rm -f "${'$'}RF""""))
        assertTrue(ServiceTransitions.STOP_EVERYTHING_TIMEOUT_MS >= 30_000L)
    }

    @Test
    fun `buildResidualCleanupScript clean_chain probes -S and skips redundant deletes on missing chain`() {
        val shBin = File("/bin/sh")
        if (!shBin.exists()) return
        val tempDir = Files.createTempDirectory("narabox-cleanup-skip-").toFile()
        try {
            val iptLog = File(tempDir, "ipt.log")
            val ipt = File(tempDir, "iptables").apply {
                writeText(
                    """
                    #!/bin/sh
                    echo "$*" >> ${iptLog.absolutePath}
                    echo "iptables: No chain/target/match by that name." >&2
                    exit 1
                    """.trimIndent() + "\n",
                )
                setExecutable(true)
            }
            val ip6t = File(tempDir, "ip6tables").apply {
                writeText(ipt.readText())
                setExecutable(true)
            }
            val script = RootDaemonController.buildResidualCleanupScript(
                rulesFilePath = File(tempDir, "missing.rules").absolutePath,
                legacyRulesFilePath = File(tempDir, "missing-legacy.rules").absolutePath,
                legacyPrioFilePath = File(tempDir, "missing.prio").absolutePath,
                includeSharedSingTun = false,
            )
                .replace("IPT=/system/bin/iptables", "IPT=${ipt.absolutePath}")
                .replace("IP6T=/system/bin/ip6tables", "IP6T=${ip6t.absolutePath}")
            val pb = ProcessBuilder("/bin/sh", "-c", script).apply {
                environment()["PATH"] = "${tempDir.absolutePath}:${System.getenv("PATH")}"
            }.start()
            assertEquals(0, pb.waitFor())
            val lines = iptLog.readLines().filter { it.isNotBlank() }
            // One -S probe per chain: 5 in iptables (incl. mangle POSTROUTING narabox-dns-v4guard and
            // the two TCP MSS clamp chains) + 8 in ip6tables.
            assertEquals(13, lines.size)
            assertTrue(lines.all { it.contains(" -S ") })
            assertTrue(lines.any { it.contains("-t mangle -S narabox-dns-v4guard") })
            assertTrue(lines.any { it.contains("-t mangle -S narabox-mss-out") })
            assertTrue(lines.any { it.contains("-t mangle -S narabox-mss-in") })
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `buildResidualCleanupScript clean_chain removes tcp-mss SYN-scoped hook`() {
        val shBin = File("/bin/sh")
        if (!shBin.exists()) return
        val tempDir = Files.createTempDirectory("narabox-cleanup-mss-").toFile()
        try {
            val iptLog = File(tempDir, "ipt.log")
            val removed = File(tempDir, "removed")
            val fake = """
                #!/bin/sh
                echo "${'$'}*" >> ${iptLog.absolutePath}
                case "${'$'}*" in
                  *"-t mangle -S narabox-mss-out"*) exit 0 ;;
                  *"-D OUTPUT -p tcp --tcp-flags SYN,RST SYN -j narabox-mss-out"*)
                    if [ -f ${removed.absolutePath} ]; then echo "Bad rule" >&2; exit 1; fi
                    : > ${removed.absolutePath}
                    exit 0 ;;
                  *"-D "*) echo "iptables: Bad rule" >&2; exit 1 ;;
                  *"-F narabox-mss-out"*|*"-X narabox-mss-out"*) exit 0 ;;
                  *"-S "*) echo "iptables: No chain/target/match by that name." >&2; exit 1 ;;
                esac
                exit 0
            """.trimIndent() + "\n"
            val ipt = File(tempDir, "iptables").apply {
                writeText(fake)
                setExecutable(true)
            }
            val ip6t = File(tempDir, "ip6tables").apply {
                writeText(fake)
                setExecutable(true)
            }
            val script = RootDaemonController.buildResidualCleanupScript(
                rulesFilePath = File(tempDir, "missing.rules").absolutePath,
                legacyRulesFilePath = File(tempDir, "missing-legacy.rules").absolutePath,
                legacyPrioFilePath = File(tempDir, "missing.prio").absolutePath,
                includeSharedSingTun = false,
            )
                .replace("IPT=/system/bin/iptables", "IPT=${ipt.absolutePath}")
                .replace("IP6T=/system/bin/ip6tables", "IP6T=${ip6t.absolutePath}")
            val pb = ProcessBuilder("/bin/sh", "-c", script).apply {
                environment()["PATH"] = "${tempDir.absolutePath}:${System.getenv("PATH")}"
            }.start()
            val output = pb.inputStream.bufferedReader().readText() + pb.errorStream.bufferedReader().readText()
            assertEquals(output, 0, pb.waitFor())
            val lines = iptLog.readLines()
            assertTrue(lines.any { it.contains("-D OUTPUT -p tcp --tcp-flags SYN,RST SYN -j narabox-mss-out") })
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `buildResidualCleanupScript uses 1024 rule cap and fails on non-missing -X errors`() {
        val script = RootDaemonController.buildResidualCleanupScript(
            rulesFilePath = "/data/user/0/io.narabox.android/files/root-tun/root-tun-dns.rules",
            legacyRulesFilePath = "/data/user/0/io.narabox.android/files/root-tun-dns.rules",
            legacyPrioFilePath = "/data/user/0/io.narabox.android/files/root-tun-dns.prio",
            includeSharedSingTun = true,
        )
        assertTrue(script.contains("-lt 1024"))

        val shBin = File("/bin/sh")
        if (!shBin.exists()) return
        val tempDir = Files.createTempDirectory("narabox-cleanup-xerr-").toFile()
        try {
            val ipt = File(tempDir, "iptables").apply {
                writeText(
                    """
                    #!/bin/sh
                    for a in "$@"; do
                      if [ "${'$'}a" = "-D" ]; then exit 1; fi
                      if [ "${'$'}a" = "-X" ]; then
                        echo "iptables: Too many links." >&2
                        exit 1
                      fi
                    done
                    exit 0
                    """.trimIndent() + "\n",
                )
                setExecutable(true)
            }
            val ip6t = File(tempDir, "ip6tables").apply {
                writeText(ipt.readText())
                setExecutable(true)
            }
            val execScript = RootDaemonController.buildResidualCleanupScript(
                rulesFilePath = File(tempDir, "missing.rules").absolutePath,
                legacyRulesFilePath = File(tempDir, "missing-legacy.rules").absolutePath,
                legacyPrioFilePath = File(tempDir, "missing.prio").absolutePath,
                includeSharedSingTun = false,
            )
                .replace("IPT=/system/bin/iptables", "IPT=${ipt.absolutePath}")
                .replace("IP6T=/system/bin/ip6tables", "IP6T=${ip6t.absolutePath}")
            val pb = ProcessBuilder("/bin/sh", "-c", execScript).apply {
                environment()["PATH"] = "${tempDir.absolutePath}:${System.getenv("PATH")}"
            }.start()
            assertEquals(1, pb.waitFor())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `buildResidualCleanupScript handles legacy iptables wait fallback, intra-chain skip, after_dump error, and pref 1 table flush`() {
        val shBin = File("/bin/sh")
        if (!shBin.exists()) return
        val tempDir = Files.createTempDirectory("narabox-cleanup-edge-").toFile()
        try {
            val rulesFile = File(tempDir, "root-tun-dns.rules").apply {
                writeText("inet_mark 8999 2022 0x200000 8.8.8.8/32\n")
            }
            val ipLog = File(tempDir, "ip.log")
            val restoreLog = File(tempDir, "restore.log")

            // Mock ip returning custom numeric table 21337 and system table 254 on pref 1.
            File(tempDir, "ip").apply {
                writeText(
                    """
                    #!/bin/sh
                    echo "$*" >> ${ipLog.absolutePath}
                    case "$*" in
                      *"rule show"*)
                        echo "1: from all fwmark 0x200000/0x200000 lookup 21337"
                        echo "1: from all lookup 254"
                        exit 0
                        ;;
                      *"route flush table"*)
                        exit 0
                        ;;
                    esac
                    exit 1
                    """.trimIndent() + "\n",
                )
                setExecutable(true)
            }
            File(tempDir, "ndc").apply {
                writeText("#!/bin/sh\nexit 0\n")
                setExecutable(true)
            }
            // Legacy iptables 1.4.20 rejecting "-w 2" with "Bad argument '2'", returning a sing-box
            // chain with an intra-chain jump and an external OUTPUT jump on first -S, and clean on second -S.
            val dumpCount = File(tempDir, "dump.count")
            val ipt = File(tempDir, "iptables").apply {
                writeText(
                    """
                    #!/bin/sh
                    if [ "$1" = "-w" ] && [ "$2" = "2" ]; then
                      echo "Bad argument '2'" >&2
                      exit 2
                    fi
                    case " $* " in
                      *" -S narabox-"*)
                        echo "iptables: No chain/target/match by that name." >&2
                        exit 1
                        ;;
                      *" -t nat -S "*)
                        n=$(cat ${dumpCount.absolutePath} 2>/dev/null || echo 0)
                        n=$((n + 1))
                        echo "${'$'}n" > ${dumpCount.absolutePath}
                        if [ "${'$'}n" -eq 1 ]; then
                          echo "-N sing-box-output"
                          echo "-N sing-box-local"
                          echo "-A OUTPUT -j sing-box-output"
                          echo "-A sing-box-output -j sing-box-local"
                        fi
                        exit 0
                        ;;
                      *" -S "*)
                        exit 0
                        ;;
                    esac
                    exit 0
                    """.trimIndent() + "\n",
                )
                setExecutable(true)
            }
            // Legacy iptables-restore rejecting "--noflush -w 2" with "Can't open 2", accepting "--noflush -w".
            File(tempDir, "iptables-restore").apply {
                writeText(
                    """
                    #!/bin/sh
                    if [ "$2" = "-w" ] && [ "$3" = "2" ]; then
                      echo "Can't open 2: No such file or directory" >&2
                      exit 1
                    fi
                    cat >> ${restoreLog.absolutePath}
                    exit 0
                    """.trimIndent() + "\n",
                )
                setExecutable(true)
            }
            val ip6t = File(tempDir, "ip6tables").apply {
                writeText(
                    """
                    #!/bin/sh
                    case " $* " in
                      *" -S narabox-"*)
                        echo "ip6tables: No chain/target/match by that name." >&2
                        exit 1
                        ;;
                    esac
                    exit 0
                    """.trimIndent() + "\n",
                )
                setExecutable(true)
            }
            val script = RootDaemonController.buildResidualCleanupScript(
                rulesFilePath = rulesFile.absolutePath,
                legacyRulesFilePath = File(tempDir, "missing.rules").absolutePath,
                legacyPrioFilePath = File(tempDir, "missing.prio").absolutePath,
                includeSharedSingTun = true,
            )
                .replace("IPT=/system/bin/iptables", "IPT=${ipt.absolutePath}")
                .replace("IP6T=/system/bin/ip6tables", "IP6T=${ip6t.absolutePath}")

            val pb = ProcessBuilder("/bin/sh", "-c", script).apply {
                environment()["PATH"] = "${tempDir.absolutePath}:${System.getenv("PATH")}"
            }.start()
            assertEquals(0, pb.waitFor())

            val ipLogged = ipLog.readText()
            assertTrue(ipLogged.contains("route flush table 21337"))
            assertFalse(ipLogged.contains("route flush table 254"))
            assertTrue(ipLogged.contains("rule del prio 8999 fwmark 0x200000/0x200000 to 8.8.8.8/32 table 2022"))

            val restoreLogged = restoreLog.readText()
            assertTrue(restoreLogged.contains("-D OUTPUT -j sing-box-output"))
            assertFalse(
                "intra-sing-box chain jumps must not be emitted as -D rules",
                restoreLogged.contains("-D sing-box-output -j sing-box-local"),
            )

            // Verify non-4 error on after_dump fails the script with exit 1.
            dumpCount.delete()
            ipt.writeText(
                """
                #!/bin/sh
                case " $* " in
                  *" -S narabox-"*)
                    echo "iptables: No chain/target/match by that name." >&2
                    exit 1
                    ;;
                  *" -t nat -S "*)
                    n=$(cat ${dumpCount.absolutePath} 2>/dev/null || echo 0)
                    n=$((n + 1))
                    echo "${'$'}n" > ${dumpCount.absolutePath}
                    if [ "${'$'}n" -eq 1 ]; then
                      echo "-N sing-box-output"
                      echo "-A OUTPUT -j sing-box-output"
                      exit 0
                    fi
                    exit 2
                    ;;
                esac
                exit 0
                """.trimIndent() + "\n",
            )
            val pbFail = ProcessBuilder("/bin/sh", "-c", script).apply {
                environment()["PATH"] = "${tempDir.absolutePath}:${System.getenv("PATH")}"
            }.start()
            assertEquals(1, pbFail.waitFor())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `buildResidualCleanupScript flushes Android 10+ netd cache per active netId without masking clean_rc`() {
        val shBin = File("/bin/sh")
        if (!shBin.exists()) return
        val tempDir = Files.createTempDirectory("narabox-cleanup-ndc-").toFile()
        try {
            val ndcLog = File(tempDir, "ndc.log")
            File(tempDir, "ip").apply {
                writeText(
                    """
                    #!/bin/sh
                    case "$*" in
                      *"-6 rule show"*)
                        echo "16000: from all fwmark 0x10068/0x1ffff iif lo lookup wlan0"
                        echo "16000: from all fwmark 0x1006c/0x1ffff iif lo lookup rmnet_data1"
                        exit 0
                        ;;
                      *"rule show"*)
                        echo "16000: from all fwmark 0x10063/0x1ffff iif lo lookup local"
                        echo "16000: from all fwmark 0x10068/0x1ffff iif lo lookup wlan0"
                        echo "20000: from all fwmark 0x20000/0x20000 lookup main"
                        exit 0
                        ;;
                    esac
                    exit 0
                    """.trimIndent() + "\n",
                )
                setExecutable(true)
            }
            File(tempDir, "ndc").apply {
                writeText(
                    """
                    #!/bin/sh
                    echo "$*" >> ${ndcLog.absolutePath}
                    exit 0
                    """.trimIndent() + "\n",
                )
                setExecutable(true)
            }
            val ipt = File(tempDir, "iptables").apply {
                writeText(
                    """
                    #!/bin/sh
                    echo "iptables: No chain/target/match by that name." >&2
                    exit 1
                    """.trimIndent() + "\n",
                )
                setExecutable(true)
            }
            val ip6t = File(tempDir, "ip6tables").apply {
                writeText(ipt.readText())
                setExecutable(true)
            }
            val script = RootDaemonController.buildResidualCleanupScript(
                rulesFilePath = File(tempDir, "missing.rules").absolutePath,
                legacyRulesFilePath = File(tempDir, "missing-legacy.rules").absolutePath,
                legacyPrioFilePath = File(tempDir, "missing.prio").absolutePath,
                includeSharedSingTun = false,
            )
                .replace("IPT=/system/bin/iptables", "IPT=${ipt.absolutePath}")
                .replace("IP6T=/system/bin/ip6tables", "IP6T=${ip6t.absolutePath}")

            val pb = ProcessBuilder("/bin/sh", "-c", script).apply {
                environment()["PATH"] = "${tempDir.absolutePath}:${System.getenv("PATH")}"
            }.start()
            assertEquals(0, pb.waitFor())

            val ndcLines = ndcLog.readLines()
            assertTrue(ndcLines.contains("resolver flushdefaultif"))
            assertTrue(ndcLines.contains("resolver flushnet 104"))
            assertTrue(ndcLines.contains("resolver flushnet 108"))
            assertFalse("netId 99 (local_network) must not be flushed", ndcLines.contains("resolver flushnet 99"))
            assertEquals(
                "duplicate netId 104 across v4/v6 rules must only be flushed once",
                1,
                ndcLines.count { it == "resolver flushnet 104" },
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `buildResidualCleanupScript cleans narabox-v6-blk and buildStartCommand includes reload-fifo`() {
        val script = RootDaemonController.buildResidualCleanupScript(
            rulesFilePath = "/data/user/0/io.narabox.android/files/root-tun/root-tun-dns.rules",
            legacyRulesFilePath = "/data/user/0/io.narabox.android/files/root-tun-dns.rules",
            legacyPrioFilePath = "/data/user/0/io.narabox.android/files/root-tun-dns.prio",
            includeSharedSingTun = false,
        )
        assertTrue(script.contains("""clean_chain "${'$'}IP6T" filter OUTPUT narabox-v6-blk"""))

        val cmd = RootDaemonController.buildStartCommand(
            binPath = "/app/libboxcore.so",
            configPath = "/files/root-tun/startup.fifo",
            baseDirPath = "/files/root-tun",
            workingDirPath = "/work",
            tempDirPath = "/tmp",
            uid = 10350,
            gid = 10350,
            pidPath = "/files/root-tun.pid",
            logPath = "/files/root-stderr.log",
            oomKillerEnabled = false,
            oomKillerDisabled = true,
            oomMemoryLimitMB = 50,
            reloadFifoPath = "/files/root-tun/reload.fifo",
            fallbackConfigPath = "/files/root-tun/reload-fallback.json",
        )
        assertTrue(cmd.contains("--config-file '/files/root-tun/startup.fifo'"))
        assertTrue(cmd.contains("--reload-fifo '/files/root-tun/reload.fifo'"))
        assertTrue(cmd.contains("--fallback-config-file '/files/root-tun/reload-fallback.json'"))
    }

    @Test
    fun `formatRuntimeMeta and parseRuntimeMeta round-trip non-sensitive proxy and routing metadata`() {
        val meta = RootDaemonController.RuntimeMeta(
            localProxy = "127.0.0.1" to 2081,
            localSocks = "::1" to 1080,
            extraTables = setOf(2022, 2099, 2050),
            extraRuleIndexes = setOf(9000, 9100),
            extraFallbackRuleIndexes = setOf(32768, 32800),
        )
        val formatted = RootDaemonController.formatRuntimeMeta(meta)
        assertTrue(formatted.contains("local_proxy=127.0.0.1:2081"))
        assertTrue(formatted.contains("local_socks=[::1]:1080"))
        assertTrue(formatted.contains("tables=2050,2099"))
        assertTrue(formatted.contains("rules=9100"))
        assertTrue(formatted.contains("fallback_rules=32800"))

        val parsed = RootDaemonController.parseRuntimeMeta(formatted)
        assertEquals("127.0.0.1" to 2081, parsed.localProxy)
        assertEquals("::1" to 1080, parsed.localSocks)
        assertEquals(setOf(2050, 2099), parsed.extraTables)
        assertEquals(setOf(9100), parsed.extraRuleIndexes)
        assertEquals(setOf(32800), parsed.extraFallbackRuleIndexes)
    }

    @Test
    fun `subshell-wrapped libsu scripts preserve persistent root shell stdin and clean fallback prio 32768`() {
        val shBin = File("/bin/sh")
        if (!shBin.exists()) return
        val tempDir = Files.createTempDirectory("narabox-persistent-sh-").toFile()
        try {
            val ipLog = File(tempDir, "ip.log")
            File(tempDir, "ip").apply {
                writeText(
                    """
                    #!/bin/sh
                    echo "$*" >> ${ipLog.absolutePath}
                    case "$*" in
                      *"rule show"*)
                        echo "32768: not from all fwmark 0x200000/0x600000 lookup 987654321"
                        echo "32766: from all lookup main"
                        exit 0
                        ;;
                      *"rule del prio 32768 table 987654321"*)
                        if grep -q "rule del prio 32768 table 987654321" ${ipLog.absolutePath} 2>/dev/null; then
                          count=${'$'}(grep -c "rule del prio 32768 table 987654321" ${ipLog.absolutePath})
                          [ "${'$'}count" -le 1 ] && exit 0
                        fi
                        exit 1
                        ;;
                    esac
                    exit 1
                    """.trimIndent() + "\n",
                )
                setExecutable(true)
            }
            File(tempDir, "ndc").apply {
                writeText("#!/bin/sh\nexit 0\n")
                setExecutable(true)
            }
            val ipt = File(tempDir, "iptables").apply {
                writeText("#!/bin/sh\necho \"iptables: No chain/target/match by that name.\" >&2\nexit 1\n")
                setExecutable(true)
            }
            val ip6t = File(tempDir, "ip6tables").apply {
                writeText(ipt.readText())
                setExecutable(true)
            }

            val cleanupScript = RootDaemonController.buildResidualCleanupScript(
                rulesFilePath = File(tempDir, "missing.rules").absolutePath,
                legacyRulesFilePath = File(tempDir, "missing-legacy.rules").absolutePath,
                legacyPrioFilePath = File(tempDir, "missing.prio").absolutePath,
                includeSharedSingTun = true,
            )
                .replace("IPT=/system/bin/iptables", "IPT=${ipt.absolutePath}")
                .replace("IP6T=/system/bin/ip6tables", "IP6T=${ip6t.absolutePath}")

            val stopScript = RootDaemonController.buildStopAndWaitScript(pid = 999999, expectedTicks = 12345L)
            val signalScript = RootDaemonController.buildVerifiedSignalScript(pid = 999999, expectedTicks = 12345L, signal = "USR1")

            // Simulate libsu's persistent shell feeding multiple jobs followed by END_CMD markers on stdin:
            // previously bare `exit` killed /bin/sh before `__RET=$?; echo END_MARKER:$__RET` could run!
            val persistentStdin = buildString {
                append(signalScript).append("\n__RET=\$?; echo MARK_SIG:\$__RET\n")
                append(stopScript).append("\n__RET=\$?; echo MARK_STOP:\$__RET\n")
                append(cleanupScript).append("\n__RET=\$?; echo MARK_CLEAN:\$__RET\n")
            }
            val proc = ProcessBuilder("/bin/sh").apply {
                environment()["PATH"] = "${tempDir.absolutePath}:${System.getenv("PATH")}"
                redirectErrorStream(true)
            }.start()
            proc.outputStream.use { it.write(persistentStdin.toByteArray()) }
            val out = proc.inputStream.bufferedReader().readText()
            assertEquals(0, proc.waitFor())
            assertTrue("signal script must not kill persistent shell: $out", out.contains("MARK_SIG:0"))
            assertTrue("stop script must not kill persistent shell: $out", out.contains("MARK_STOP:0"))
            assertTrue("cleanup script must not kill persistent shell: $out", out.contains("MARK_CLEAN:0"))

            val loggedIp = ipLog.readText()
            assertTrue(loggedIp.contains("route flush table 2022"))
            assertTrue(loggedIp.contains("-6 route flush table 2022"))
            assertTrue(loggedIp.contains("rule del prio 32768 table 987654321"))
            assertTrue(loggedIp.contains("route flush table 987654321"))
            assertFalse(loggedIp.contains("32766"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `buildStopAndWaitScript reports STILL_ALIVE if process survives SIGKILL and clean_singtun uses per-line restore fallback`() {
        val stopScript = RootDaemonController.buildStopAndWaitScript(pid = 4242, expectedTicks = 9999L)
        assertTrue(
            "stop script must report STILL_ALIVE when target survives SIGKILL",
            stopScript.contains("if is_target_alive; then") && stopScript.contains("echo STILL_ALIVE"),
        )
        val cleanupScript = RootDaemonController.buildResidualCleanupScript(
            rulesFilePath = "/tmp/rules",
            legacyRulesFilePath = "/tmp/legacy",
            legacyPrioFilePath = "/tmp/prio",
            includeSharedSingTun = true,
        )
        assertTrue(
            "clean_singtun_iptables fallback should retry per-line restore_apply before set -- split",
            cleanupScript.contains("if ! restore_apply \"\${'$'}restore_bin\" \"\${'$'}tbl\" \"\${'$'}line\"; then") ||
                cleanupScript.contains("if ! restore_apply \"\$restore_bin\" \"\$tbl\" \"\$line\"; then"),
        )
        assertTrue(
            "cleanup script must clean narabox-v6-blk-fwd from filter FORWARD",
            cleanupScript.contains("clean_chain \"\$IP6T\" filter FORWARD narabox-v6-blk-fwd"),
        )
        assertTrue(
            "cleanup_rules_file must reject symlinks before reading persisted rules",
            cleanupScript.contains("[ ! -L \"\$RF\" ] && [ -f \"\$RF\" ] && [ -r \"\$RF\" ]"),
        )
        assertTrue(
            "cleanup_rules_file must validate numeric prio/table fields",
            cleanupScript.contains("''|*[!0-9]*) continue ;;"),
        )
    }
}
