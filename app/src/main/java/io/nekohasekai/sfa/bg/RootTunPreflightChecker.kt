package io.nekohasekai.sfa.bg

import androidx.compose.runtime.Immutable
import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.utils.DiagnosticRedaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

enum class PreflightStatus {
    PASS,
    WARN,
    FAIL,
    UNKNOWN,
}

enum class PreflightResult {
    PASSED,
    PASSED_WITH_WARNINGS,
    UNSUPPORTED,
    INCONCLUSIVE,
}

enum class PreflightCheckId {
    ROOT_ACCESS,
    TUN_DEVICE,
    IPTABLES,
    IPTABLES_RESTORE,
    IP6TABLES,
    AUTO_REDIRECT,
    IPV6_POLICY_ROUTE,
    RESIDUAL_STATE,
}

@Immutable
data class PreflightFinding(
    val id: PreflightCheckId,
    val status: PreflightStatus,
    val required: Boolean,
    val detail: String = "",
)

@Immutable
data class RootTunPreflightReport(
    val kernelRelease: String = "",
    val architecture: String = "",
    val result: PreflightResult = PreflightResult.INCONCLUSIVE,
    val findings: List<PreflightFinding> = emptyList(),
) {
    val passCount: Int get() = findings.count { it.status == PreflightStatus.PASS }
    val warnCount: Int get() = findings.count { it.status == PreflightStatus.WARN }
    val failCount: Int get() = findings.count { it.status == PreflightStatus.FAIL }
    val unknownCount: Int get() = findings.count { it.status == PreflightStatus.UNKNOWN }

    fun toPlainTextReport(
        labelForCheck: (PreflightCheckId) -> String,
        labelForResult: (PreflightResult) -> String,
    ): String = buildString {
        appendLine("NaraBox Root TUN Preflight: ${labelForResult(result)}")
        if (kernelRelease.isNotBlank() || architecture.isNotBlank()) {
            appendLine("Kernel: ${listOf(kernelRelease, architecture).filter { it.isNotBlank() }.joinToString(" / ")}")
        }
        appendLine("Summary: PASS=$passCount WARN=$warnCount FAIL=$failCount UNKNOWN=$unknownCount")
        for (item in findings) {
            val tag = if (item.required) "REQUIRED" else "OPTIONAL"
            append("[${item.status.name}][$tag] ${labelForCheck(item.id)}")
            if (item.detail.isNotBlank()) {
                append(": ${item.detail}")
            }
            appendLine()
        }
    }.trim()
}

/**
 * Read-only kernel & userspace capability preflight checker for Root TUN mode.
 * Never modifies iptables rules, routes, or daemon state.
 */
object RootTunPreflightChecker {
    private const val PREFLIGHT_TIMEOUT_MS = 12_000L

    /**
     * Builds a pure-POSIX subshell probe script (no `awk`, no top-level `exit` so libsu's
     * persistent root shell is never terminated) that inspects kernel & netfilter capabilities.
     */
    internal fun buildProbeScript(
        baseDirPath: String,
        sharedDirtyPath: String,
    ): String {
        val quotedDnsDirty = shellQuote(File(baseDirPath, "root-tun-dns.dirty").absolutePath)
        val quotedSharedDirty = shellQuote(sharedDirtyPath)
        return """
            (
                echo "UID=$(id -u 2>/dev/null || echo unknown)"
                echo "KERNEL=$(uname -r 2>/dev/null || true)"
                echo "ARCH=$(uname -m 2>/dev/null || true)"
                if [ -c /dev/tun ]; then
                    echo "TUN_DEV=/dev/tun"
                elif [ -c /dev/net/tun ]; then
                    echo "TUN_DEV=/dev/net/tun"
                else
                    echo "TUN_DEV=missing"
                fi

                IPT=""
                for p in /system/bin/iptables /vendor/bin/iptables /sbin/iptables /usr/sbin/iptables; do
                    if [ -x "${'$'}p" ]; then IPT="${'$'}p"; break; fi
                done
                if [ -z "${'$'}IPT" ]; then IPT=$(command -v iptables 2>/dev/null || true); fi
                echo "IPT_BIN=${'$'}{IPT:-missing}"

                IPT6=""
                for p in /system/bin/ip6tables /vendor/bin/ip6tables /sbin/ip6tables /usr/sbin/ip6tables; do
                    if [ -x "${'$'}p" ]; then IPT6="${'$'}p"; break; fi
                done
                if [ -z "${'$'}IPT6" ]; then IPT6=$(command -v ip6tables 2>/dev/null || true); fi
                echo "IPT6_BIN=${'$'}{IPT6:-missing}"

                IPTR=""
                for p in /system/bin/iptables-restore /vendor/bin/iptables-restore /sbin/iptables-restore /usr/sbin/iptables-restore; do
                    if [ -x "${'$'}p" ]; then IPTR="${'$'}p"; break; fi
                done
                if [ -z "${'$'}IPTR" ]; then IPTR=$(command -v iptables-restore 2>/dev/null || true); fi
                echo "IPTR_BIN=${'$'}{IPTR:-missing}"

                IPT6R=""
                for p in /system/bin/ip6tables-restore /vendor/bin/ip6tables-restore /sbin/ip6tables-restore /usr/sbin/ip6tables-restore; do
                    if [ -x "${'$'}p" ]; then IPT6R="${'$'}p"; break; fi
                done
                if [ -z "${'$'}IPT6R" ]; then IPT6R=$(command -v ip6tables-restore 2>/dev/null || true); fi
                echo "IPT6R_BIN=${'$'}{IPT6R:-missing}"

                ipt_exec() {
                    bin="${'$'}1"; shift
                    out=${'$'}("${'$'}bin" -w 2 "${'$'}@" 2>&1)
                    rc=${'$'}?
                    if [ "${'$'}rc" -eq 0 ] || [ "${'$'}rc" -eq 4 ]; then
                        return "${'$'}rc"
                    fi
                    case "${'$'}out" in
                        *"Bad argument"*|*"unknown option"*|*"Can't open 2"*|*"unrecognized option"*|*"invalid option"*|*"requires an argument"*)
                            out=${'$'}("${'$'}bin" -w "${'$'}@" 2>&1)
                            rc=${'$'}?
                            if [ "${'$'}rc" -eq 0 ] || [ "${'$'}rc" -eq 4 ]; then
                                return "${'$'}rc"
                            fi
                            case "${'$'}out" in
                                *"unknown option"*|*"unrecognized option"*|*"invalid option"*|*"Bad argument"*)
                                    "${'$'}bin" "${'$'}@" >/dev/null 2>&1
                                    return ${'$'}?
                                    ;;
                            esac
                            ;;
                    esac
                    return "${'$'}rc"
                }

                if [ -n "${'$'}IPT" ]; then
                    wait_out=${'$'}("${'$'}IPT" -w 2 -t filter -S OUTPUT 2>&1)
                    wait_rc=${'$'}?
                    if [ "${'$'}wait_rc" -eq 0 ]; then
                        echo "IPT_WAIT=w2"
                    elif [ "${'$'}wait_rc" -eq 4 ]; then
                        echo "IPT_WAIT=fail"
                    else
                        case "${'$'}wait_out" in
                            *"Bad argument"*|*"unknown option"*|*"Can't open 2"*|*"unrecognized option"*|*"invalid option"*|*"requires an argument"*)
                                wait_out2=${'$'}("${'$'}IPT" -w -t filter -S OUTPUT 2>&1)
                                wait_rc2=${'$'}?
                                if [ "${'$'}wait_rc2" -eq 0 ]; then
                                    echo "IPT_WAIT=w"
                                elif [ "${'$'}wait_rc2" -eq 4 ]; then
                                    echo "IPT_WAIT=fail"
                                else
                                    case "${'$'}wait_out2" in
                                        *"unknown option"*|*"unrecognized option"*|*"invalid option"*|*"Bad argument"*)
                                            if "${'$'}IPT" -t filter -S OUTPUT >/dev/null 2>&1; then
                                                echo "IPT_WAIT=none"
                                            else
                                                echo "IPT_WAIT=fail"
                                            fi
                                            ;;
                                        *)
                                            echo "IPT_WAIT=fail"
                                            ;;
                                    esac
                                fi
                                ;;
                            *)
                                echo "IPT_WAIT=fail"
                                ;;
                        esac
                    fi
                    if ipt_exec "${'$'}IPT" -t nat -S OUTPUT; then
                        echo "IPT_NAT=ok"
                    else
                        echo "IPT_NAT=fail"
                    fi
                    if ipt_exec "${'$'}IPT" -t mangle -S OUTPUT; then
                        echo "IPT_MANGLE=ok"
                    else
                        echo "IPT_MANGLE=fail"
                    fi
                else
                    echo "IPT_WAIT=missing"
                    echo "IPT_NAT=missing"
                    echo "IPT_MANGLE=missing"
                fi

                if [ -n "${'$'}IPT6" ]; then
                    if ipt_exec "${'$'}IPT6" -t filter -S OUTPUT; then
                        echo "IPT6_FILTER=ok"
                    else
                        echo "IPT6_FILTER=fail"
                    fi
                    if ipt_exec "${'$'}IPT6" -t mangle -S POSTROUTING; then
                        echo "IPT6_MANGLE=ok"
                    else
                        echo "IPT6_MANGLE=fail"
                    fi
                else
                    echo "IPT6_FILTER=missing"
                    echo "IPT6_MANGLE=missing"
                fi

                if ip rule show >/dev/null 2>&1; then
                    echo "IP4_RULE=ok"
                else
                    echo "IP4_RULE=fail"
                fi
                if ip -6 rule show >/dev/null 2>&1; then
                    echo "IP6_RULE=ok"
                else
                    echo "IP6_RULE=fail"
                fi

                if [ -r /proc/net/ip_tables_targets ]; then
                    TARGETS=$(tr '\n' ' ' < /proc/net/ip_tables_targets 2>/dev/null || true)
                    echo "IPT_TARGETS=${'$'}TARGETS"
                else
                    echo "IPT_TARGETS=unreadable"
                fi
                if [ -r /proc/net/ip_tables_matches ]; then
                    MATCHES=$(tr '\n' ' ' < /proc/net/ip_tables_matches 2>/dev/null || true)
                    echo "IPT_MATCHES=${'$'}MATCHES"
                else
                    echo "IPT_MATCHES=unreadable"
                fi
                if [ -r /proc/net/netfilter/nf_queue ]; then
                    echo "NFQUEUE_PROC=present"
                else
                    echo "NFQUEUE_PROC=absent"
                fi

                DIRTY=""
                if [ -e $quotedDnsDirty ]; then DIRTY="${'$'}DIRTY dns-dirty"; fi
                if [ -e $quotedSharedDirty ]; then DIRTY="${'$'}DIRTY shared-dirty"; fi
                echo "DIRTY_FILES=${'$'}{DIRTY# }"

                CHAINS=0
                if [ -n "${'$'}IPT" ]; then
                    for pair in nat:narabox-dns-out mangle:narabox-dns-mark mangle:narabox-dns-v4guard; do
                        tbl=${'$'}{pair%%:*}
                        ch=${'$'}{pair#*:}
                        if ipt_exec "${'$'}IPT" -t "${'$'}tbl" -S "${'$'}ch"; then
                            CHAINS=${'$'}((CHAINS + 1))
                        fi
                    done
                fi
                if [ -n "${'$'}IPT6" ]; then
                    for pair in nat:narabox-dns-out mangle:narabox-dns-mark mangle:narabox-dns-v6guard filter:narabox-dns-v6blk filter:narabox-v6-blk filter:narabox-v6-blk-fwd; do
                        tbl=${'$'}{pair%%:*}
                        ch=${'$'}{pair#*:}
                        if ipt_exec "${'$'}IPT6" -t "${'$'}tbl" -S "${'$'}ch"; then
                            CHAINS=${'$'}((CHAINS + 1))
                        fi
                    done
                fi
                echo "NARABOX_CHAINS=${'$'}CHAINS"
                true
            )
        """.trimIndent()
    }

    internal fun parseProbeOutput(
        lines: List<String>,
        rootGranted: Boolean,
        rootTunActive: Boolean,
        ipv6Expected: Boolean = true,
        autoRedirectExpected: Boolean = true,
    ): RootTunPreflightReport {
        if (!rootGranted) {
            return RootTunPreflightReport(
                result = PreflightResult.UNSUPPORTED,
                findings = listOf(
                    PreflightFinding(
                        id = PreflightCheckId.ROOT_ACCESS,
                        status = PreflightStatus.FAIL,
                        required = true,
                        detail = "su unavailable or denied",
                    ),
                ),
            )
        }

        val kv = HashMap<String, String>(24)
        for (rawLine in lines) {
            val idx = rawLine.indexOf('=')
            if (idx <= 0) continue
            val key = rawLine.substring(0, idx).trim()
            val value = rawLine.substring(idx + 1).trim()
            if (key.isNotEmpty()) {
                kv[key] = value
            }
        }

        val kernel = kv["KERNEL"].orEmpty()
        val arch = kv["ARCH"].orEmpty()
        val findings = ArrayList<PreflightFinding>(8)

        // 1. Root access
        val uid = kv["UID"].orEmpty()
        findings.add(
            if (uid == "0") {
                PreflightFinding(PreflightCheckId.ROOT_ACCESS, PreflightStatus.PASS, required = true, detail = "uid=0")
            } else {
                PreflightFinding(
                    PreflightCheckId.ROOT_ACCESS,
                    PreflightStatus.FAIL,
                    required = true,
                    detail = "uid=${uid.ifBlank { "unknown" }}",
                )
            },
        )

        // 2. /dev/tun device node
        val tunDev = kv["TUN_DEV"].orEmpty()
        findings.add(
            if (tunDev == "/dev/tun" || tunDev == "/dev/net/tun") {
                PreflightFinding(PreflightCheckId.TUN_DEVICE, PreflightStatus.PASS, required = true, detail = tunDev)
            } else {
                PreflightFinding(PreflightCheckId.TUN_DEVICE, PreflightStatus.FAIL, required = true, detail = "missing /dev/tun")
            },
        )

        // 3. iptables + wait flag
        val iptBin = kv["IPT_BIN"].orEmpty()
        val iptWait = kv["IPT_WAIT"].orEmpty()
        val iptNat = kv["IPT_NAT"].orEmpty()
        val iptMangle = kv["IPT_MANGLE"].orEmpty()
        findings.add(
            when {
                iptBin.isBlank() || iptBin == "missing" ->
                    PreflightFinding(PreflightCheckId.IPTABLES, PreflightStatus.FAIL, required = true, detail = "iptables not found")
                iptWait == "fail" || iptNat != "ok" ->
                    PreflightFinding(
                        PreflightCheckId.IPTABLES,
                        PreflightStatus.FAIL,
                        required = true,
                        detail = "$iptBin (nat=$iptNat, wait=$iptWait)",
                    )
                iptWait == "w2" ->
                    PreflightFinding(PreflightCheckId.IPTABLES, PreflightStatus.PASS, required = true, detail = "$iptBin (-w 2)")
                else ->
                    PreflightFinding(
                        PreflightCheckId.IPTABLES,
                        PreflightStatus.WARN,
                        required = true,
                        detail = "$iptBin (fallback wait=$iptWait)",
                    )
            },
        )

        // 4. iptables-restore / ip6tables-restore (optional performance)
        val iptrBin = kv["IPTR_BIN"].orEmpty()
        val ipt6rBin = kv["IPT6R_BIN"].orEmpty()
        val hasIptr = iptrBin.isNotBlank() && iptrBin != "missing"
        val hasIpt6r = ipt6rBin.isNotBlank() && ipt6rBin != "missing"
        findings.add(
            when {
                hasIptr && hasIpt6r ->
                    PreflightFinding(
                        PreflightCheckId.IPTABLES_RESTORE,
                        PreflightStatus.PASS,
                        required = false,
                        detail = "iptables-restore + ip6tables-restore",
                    )
                hasIptr ->
                    PreflightFinding(
                        PreflightCheckId.IPTABLES_RESTORE,
                        PreflightStatus.WARN,
                        required = false,
                        detail = "ip6tables-restore missing (sequential fallback)",
                    )
                else ->
                    PreflightFinding(
                        PreflightCheckId.IPTABLES_RESTORE,
                        PreflightStatus.WARN,
                        required = false,
                        detail = "missing (sequential fallback)",
                    )
            },
        )

        // 5. ip6tables
        val ipt6Bin = kv["IPT6_BIN"].orEmpty()
        val ipt6Filter = kv["IPT6_FILTER"].orEmpty()
        val ipt6Mangle = kv["IPT6_MANGLE"].orEmpty()
        findings.add(
            when {
                ipt6Bin.isBlank() || ipt6Bin == "missing" ->
                    PreflightFinding(
                        PreflightCheckId.IP6TABLES,
                        if (ipv6Expected) PreflightStatus.WARN else PreflightStatus.PASS,
                        required = false,
                        detail = "ip6tables not found",
                    )
                ipt6Filter == "ok" && ipt6Mangle == "ok" ->
                    PreflightFinding(PreflightCheckId.IP6TABLES, PreflightStatus.PASS, required = false, detail = "$ipt6Bin (filter + mangle)")
                ipt6Filter == "ok" ->
                    PreflightFinding(
                        PreflightCheckId.IP6TABLES,
                        PreflightStatus.WARN,
                        required = false,
                        detail = "$ipt6Bin (mangle=$ipt6Mangle)",
                    )
                else ->
                    PreflightFinding(
                        PreflightCheckId.IP6TABLES,
                        PreflightStatus.WARN,
                        required = false,
                        detail = "$ipt6Bin (filter=$ipt6Filter, mangle=$ipt6Mangle)",
                    )
            },
        )

        // 6. Auto Redirect kernel readiness (nat + mangle + ip rule + targets/matches)
        val ip4Rule = kv["IP4_RULE"].orEmpty()
        val rawTargets = kv["IPT_TARGETS"].orEmpty()
        val rawMatches = kv["IPT_MATCHES"].orEmpty()
        val targets = if (rawTargets == "unreadable") emptySet() else rawTargets.split(Regex("\\s+")).filter { it.isNotEmpty() }.toSet()
        val matches = if (rawMatches == "unreadable") emptySet() else rawMatches.split(Regex("\\s+")).filter { it.isNotEmpty() }.toSet()
        val nfqueuePresent = kv["NFQUEUE_PROC"] == "present" || "NFQUEUE" in targets
        val missingCoreTables = buildList {
            if (iptNat != "ok") add("nat")
            if (iptMangle != "ok") add("mangle")
            if (ip4Rule != "ok") add("ip rule")
        }
        findings.add(
            when {
                missingCoreTables.isNotEmpty() ->
                    PreflightFinding(
                        PreflightCheckId.AUTO_REDIRECT,
                        if (autoRedirectExpected) PreflightStatus.FAIL else PreflightStatus.WARN,
                        required = autoRedirectExpected,
                        detail = "missing ${missingCoreTables.joinToString(", ")}",
                    )
                targets.isEmpty() && matches.isEmpty() ->
                    PreflightFinding(
                        PreflightCheckId.AUTO_REDIRECT,
                        PreflightStatus.PASS,
                        required = false,
                        detail = "nat + mangle + ip rule ready" + if (nfqueuePresent) " (NFQUEUE)" else "",
                    )
                else -> {
                    val missingOptional = buildList {
                        if (targets.isNotEmpty() && "REDIRECT" !in targets && "TPROXY" !in targets) add("REDIRECT/TPROXY")
                        if (targets.isNotEmpty() && "MARK" !in targets && "CONNMARK" !in targets) add("MARK")
                        if (matches.isNotEmpty() && "owner" !in matches) add("owner")
                        if (matches.isNotEmpty() && "mac" !in matches) add("mac")
                    }
                    if (missingOptional.isEmpty()) {
                        val extras = buildList {
                            if ("TPROXY" in targets) add("TPROXY")
                            if ("REDIRECT" in targets) add("REDIRECT")
                            if (nfqueuePresent) add("NFQUEUE")
                            if ("mac" in matches) add("mac")
                        }
                        PreflightFinding(
                            PreflightCheckId.AUTO_REDIRECT,
                            PreflightStatus.PASS,
                            required = false,
                            detail = if (extras.isNotEmpty()) extras.joinToString(", ") else "nat + mangle + ip rule ready",
                        )
                    } else {
                        PreflightFinding(
                            PreflightCheckId.AUTO_REDIRECT,
                            PreflightStatus.WARN,
                            required = false,
                            detail = "missing xt modules: ${missingOptional.joinToString(", ")}",
                        )
                    }
                }
            },
        )

        // 7. IPv6 policy routing
        val ip6Rule = kv["IP6_RULE"].orEmpty()
        findings.add(
            if (ip6Rule == "ok") {
                PreflightFinding(PreflightCheckId.IPV6_POLICY_ROUTE, PreflightStatus.PASS, required = false, detail = "ip -6 rule ok")
            } else {
                PreflightFinding(
                    PreflightCheckId.IPV6_POLICY_ROUTE,
                    if (ipv6Expected) PreflightStatus.WARN else PreflightStatus.PASS,
                    required = false,
                    detail = "ip -6 rule unavailable",
                )
            },
        )

        // 8. Residual chains & dirty markers
        val dirtyFiles = kv["DIRTY_FILES"].orEmpty()
        val chainCount = kv["NARABOX_CHAINS"]?.toIntOrNull() ?: 0
        findings.add(
            when {
                dirtyFiles.isNotBlank() ->
                    PreflightFinding(
                        PreflightCheckId.RESIDUAL_STATE,
                        PreflightStatus.WARN,
                        required = false,
                        detail = "dirty=$dirtyFiles, chains=$chainCount",
                    )
                !rootTunActive && chainCount > 0 ->
                    PreflightFinding(
                        PreflightCheckId.RESIDUAL_STATE,
                        PreflightStatus.WARN,
                        required = false,
                        detail = "$chainCount leftover narabox-* chain(s) while stopped",
                    )
                rootTunActive ->
                    PreflightFinding(
                        PreflightCheckId.RESIDUAL_STATE,
                        PreflightStatus.PASS,
                        required = false,
                        detail = "active ($chainCount narabox-* chain(s))",
                    )
                else ->
                    PreflightFinding(
                        PreflightCheckId.RESIDUAL_STATE,
                        PreflightStatus.PASS,
                        required = false,
                        detail = "clean",
                    )
            },
        )

        val result = when {
            findings.any { it.required && it.status == PreflightStatus.FAIL } -> PreflightResult.UNSUPPORTED
            findings.any { it.required && it.status == PreflightStatus.UNKNOWN } -> PreflightResult.INCONCLUSIVE
            findings.any { it.status == PreflightStatus.WARN || it.status == PreflightStatus.FAIL || it.status == PreflightStatus.UNKNOWN } ->
                PreflightResult.PASSED_WITH_WARNINGS
            else -> PreflightResult.PASSED
        }

        return RootTunPreflightReport(
            kernelRelease = kernel,
            architecture = arch,
            result = result,
            findings = findings,
        )
    }

    suspend fun runPreflight(): RootTunPreflightReport = withContext(Dispatchers.IO) {
        val hasRoot = try {
            withTimeoutOrNull(PREFLIGHT_TIMEOUT_MS) {
                RootClient.checkRootAvailable()
            } ?: false
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            false
        }
        val rootTunActive = RootTunService.isActiveOrStarting()
        if (!hasRoot) {
            return@withContext parseProbeOutput(
                lines = emptyList(),
                rootGranted = false,
                rootTunActive = rootTunActive,
                ipv6Expected = Settings.tunIpv6Enabled,
                autoRedirectExpected = Settings.tunAutoRedirect,
            )
        }
        val filesDir = Application.application.filesDir
        val baseDir = File(filesDir, "root-tun")
        val sharedDirty = File(filesDir, "root-tun.shared-dirty")
        val script = buildProbeScript(baseDir.absolutePath, sharedDirty.absolutePath)
        val lines = try {
            withTimeoutOrNull(PREFLIGHT_TIMEOUT_MS) {
                LibsuConfig.job(script).exec().out
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            return@withContext RootTunPreflightReport(
                result = PreflightResult.INCONCLUSIVE,
                findings = listOf(
                    PreflightFinding(
                        id = PreflightCheckId.ROOT_ACCESS,
                        status = PreflightStatus.UNKNOWN,
                        required = true,
                        detail = DiagnosticRedaction.formatThrowable(e),
                    ),
                ),
            )
        }
        if (lines.isNullOrEmpty()) {
            return@withContext RootTunPreflightReport(
                result = PreflightResult.INCONCLUSIVE,
                findings = listOf(
                    PreflightFinding(
                        id = PreflightCheckId.ROOT_ACCESS,
                        status = PreflightStatus.UNKNOWN,
                        required = true,
                        detail = if (lines == null) "probe timed out" else "empty probe output",
                    ),
                ),
            )
        }
        parseProbeOutput(
            lines = lines,
            rootGranted = true,
            rootTunActive = rootTunActive,
            ipv6Expected = Settings.tunIpv6Enabled,
            autoRedirectExpected = Settings.tunAutoRedirect,
        )
    }

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\"'\"'") + "'"
}
