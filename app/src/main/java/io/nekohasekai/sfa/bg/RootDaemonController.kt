package io.nekohasekai.sfa.bg

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process
import com.topjohnwu.superuser.Shell
import io.nekohasekai.sfa.Application
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

object RootDaemonController {
    private const val STATE_FILE_NAME = "root-tun.state"
    private const val CONFIG_FILE_NAME = "runtime-root.json"
    private const val STDERR_FILE_NAME = "root-stderr.log"
    private const val PID_FILE_NAME = "root-tun.pid"
    private const val DNS_PRIO_FILE_NAME = "root-tun-dns.prio"
    private const val BOOT_SCRIPT_PATH = "/data/adb/service.d/narabox_start.sh"

    private data class DaemonState(
        val pid: Int,
        val startTimeTicks: Long,
    )

    private fun filesDir(): File = Application.application.filesDir

    private fun workingDir(): File = Application.application.getExternalFilesDir(null) ?: filesDir()

    private fun binaryFile(): File =
        File(Application.application.applicationInfo.nativeLibraryDir, "libboxcore.so")

    private fun stateFile(): File = File(filesDir(), STATE_FILE_NAME)

    private fun configFile(): File = File(filesDir(), CONFIG_FILE_NAME)

    private fun stderrFile(): File = File(filesDir(), STDERR_FILE_NAME)

    private fun pidFile(): File = File(filesDir(), PID_FILE_NAME)

    private fun dnsPrioFile(): File = File(filesDir(), DNS_PRIO_FILE_NAME)

    private fun commandSockFile(): File = File(filesDir(), "command.sock")

    private fun readState(): DaemonState? {
        val file = stateFile()
        if (!file.exists()) return null
        val parts = runCatching { file.readText().trim().split(":") }.getOrNull() ?: return null
        if (parts.size != 2) return null
        val pid = parts[0].toIntOrNull() ?: return null
        val ticks = parts[1].toLongOrNull() ?: return null
        return DaemonState(pid, ticks)
    }

    private fun writeState(state: DaemonState) {
        stateFile().writeText("${state.pid}:${state.startTimeTicks}")
    }

    private fun readStartTimeTicks(pid: Int): Long? {
        val res = Shell.cmd("cat /proc/$pid/stat 2>/dev/null").exec()
        if (!res.isSuccess || res.out.isEmpty()) return null
        val statLine = res.out.firstOrNull() ?: return null
        val rparen = statLine.lastIndexOf(')')
        if (rparen < 0 || rparen + 2 >= statLine.length) return null
        val fields = statLine.substring(rparen + 2).trim().split(Regex("\\s+"))
        // Field 22 in /proc/pid/stat is starttime; after comm (2), index 0 is state (3), so index 19 is field 22.
        return fields.getOrNull(19)?.toLongOrNull()
    }

    private fun isProcessAlive(state: DaemonState): Boolean {
        val currentTicks = readStartTimeTicks(state.pid) ?: return false
        return currentTicks == state.startTimeTicks
    }

    private fun isCommandSocketReady(): Boolean {
        val sock = commandSockFile()
        if (!sock.exists()) return false
        return runCatching {
            LocalSocket().use { client ->
                client.connect(LocalSocketAddress(sock.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
            }
            true
        }.getOrDefault(false)
    }

    suspend fun probeRunning(): Boolean = withContext(Dispatchers.IO) {
        val state = readState() ?: return@withContext false
        if (!isProcessAlive(state)) {
            stateFile().delete()
            return@withContext false
        }
        isCommandSocketReady()
    }

    suspend fun start(compiledJson: String, disableNftables: Boolean): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val bin = binaryFile()
            require(bin.exists()) { "libboxcore.so missing at ${bin.absolutePath}" }

            stopInternal()

            val cfg = configFile()
            cfg.writeText(compiledJson)
            Shell.cmd("chmod 600 ${shellQuote(cfg.absolutePath)}").exec()

            val logFile = stderrFile()
            logFile.writeText("")

            val myUid = Process.myUid()
            val workDir = workingDir().apply { mkdirs() }
            val tempDir = Application.application.cacheDir.apply { mkdirs() }
            val baseDir = filesDir().apply { mkdirs() }
            val pidPath = pidFile().absolutePath

            val envPrefix = if (disableNftables) "DISABLE_NFTABLES=1 " else ""
            val cmd = buildString {
                append(envPrefix)
                append("nohup ")
                append(shellQuote(bin.absolutePath))
                append(" narabox-root")
                append(" --config-file ").append(shellQuote(cfg.absolutePath))
                append(" --base-dir ").append(shellQuote(baseDir.absolutePath))
                append(" --working-dir ").append(shellQuote(workDir.absolutePath))
                append(" --temp-dir ").append(shellQuote(tempDir.absolutePath))
                append(" --uid ").append(myUid)
                append(" --gid ").append(myUid)
                append(" --pid-file ").append(shellQuote(pidPath))
                append(" > ").append(shellQuote(logFile.absolutePath))
                append(" 2>&1 </dev/null & echo $!")
            }

            val launchRes = Shell.cmd(cmd).exec()
            if (!launchRes.isSuccess) {
                error("Failed to launch narabox-root: ${launchRes.err.joinToString("\n")}")
            }
            val pid = launchRes.out.firstOrNull()?.trim()?.toIntOrNull()
                ?: error("Failed to capture narabox-root PID")

            var ticks = readStartTimeTicks(pid) ?: 0L
            var state = DaemonState(pid, ticks)
            writeState(state)

            val deadline = System.currentTimeMillis() + 15_000L
            while (System.currentTimeMillis() < deadline) {
                if (ticks == 0L) {
                    val refreshed = readStartTimeTicks(pid)
                    if (refreshed != null && refreshed != 0L) {
                        ticks = refreshed
                        state = DaemonState(pid, ticks)
                        writeState(state)
                    }
                }
                if (isCommandSocketReady()) {
                    if (ticks == 0L) {
                        val refreshed = readStartTimeTicks(pid)
                        if (refreshed != null && refreshed != 0L) {
                            state = DaemonState(pid, refreshed)
                            writeState(state)
                        }
                    }
                    return@withContext Result.success(Unit)
                }
                val alive = if (ticks != 0L) isProcessAlive(state) else readStartTimeTicks(pid) != null
                if (!alive) {
                    val tail = runCatching { logFile.readText().lines().takeLast(12).joinToString("\n") }.getOrDefault("")
                    error("narabox-root exited early:\n$tail")
                }
                delay(150L)
            }
            val tail = runCatching { logFile.readText().lines().takeLast(12).joinToString("\n") }.getOrDefault("")
            stopInternal()
            error("Timed out waiting for narabox-root command.sock\n$tail")
        } catch (e: CancellationException) {
            stopInternal()
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }
    }

    suspend fun reload(compiledJson: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val state = readState() ?: error("Root TUN daemon is not running")
            if (!isProcessAlive(state)) {
                error("Root TUN daemon process is gone")
            }
            val cfg = configFile()
            val tmpCfg = File(cfg.parentFile, "$CONFIG_FILE_NAME.tmp")
            tmpCfg.writeText(compiledJson)
            Shell.cmd("chmod 600 ${shellQuote(tmpCfg.absolutePath)}").exec()
            if (!tmpCfg.renameTo(cfg)) {
                tmpCfg.delete()
                error("Failed to atomically replace runtime config")
            }
            val res = Shell.cmd("kill -HUP ${state.pid}").exec()
            if (!res.isSuccess) {
                error("Failed to signal SIGHUP: ${res.err.joinToString("\n")}")
            }
        }
    }

    suspend fun stop() = withContext(Dispatchers.IO) {
        stopInternal()
    }

    private fun stopInternal() {
        val state = readState()
        if (state != null && isProcessAlive(state)) {
            Shell.cmd("kill -TERM ${state.pid}").exec()
            val deadline = System.currentTimeMillis() + 3_000L
            while (System.currentTimeMillis() < deadline) {
                if (!isProcessAlive(state)) break
                Thread.sleep(100L)
            }
            if (isProcessAlive(state)) {
                Shell.cmd("kill -KILL ${state.pid}").exec()
            }
        }
        val dnsPrios = linkedSetOf<Int>()
        runCatching { dnsPrioFile().readText().trim().toIntOrNull() }
            .getOrNull()
            ?.takeIf { it in 100..32765 }
            ?.let { dnsPrios.add(it) }
        val prioCleanup = dnsPrios.joinToString("; ") { prio ->
            "ip rule del prio $prio 2>/dev/null || true; ip -6 rule del prio $prio 2>/dev/null || true"
        }
        val prioSuffix = if (prioCleanup.isNotEmpty()) "$prioCleanup; " else ""
        Shell.cmd(
            "iptables -w 2 -t nat -D OUTPUT -j narabox-dns-out 2>/dev/null || true; " +
                "iptables -w 2 -t nat -F narabox-dns-out 2>/dev/null || true; " +
                "iptables -w 2 -t nat -X narabox-dns-out 2>/dev/null || true; " +
                "ip6tables -w 2 -t nat -D OUTPUT -j narabox-dns-out 2>/dev/null || true; " +
                "ip6tables -w 2 -t nat -F narabox-dns-out 2>/dev/null || true; " +
                "ip6tables -w 2 -t nat -X narabox-dns-out 2>/dev/null || true; " +
                "ip6tables -w 2 -t filter -D OUTPUT -j narabox-dns-v6blk 2>/dev/null || true; " +
                "ip6tables -w 2 -t filter -F narabox-dns-v6blk 2>/dev/null || true; " +
                "ip6tables -w 2 -t filter -X narabox-dns-v6blk 2>/dev/null || true; " +
                prioSuffix +
                "ndc resolver flushdefaultif 2>/dev/null || true",
        ).exec()
        stateFile().delete()
        pidFile().delete()
        dnsPrioFile().delete()
        configFile().delete()
        commandSockFile().delete()

        val myUid = Process.myUid()
        val workDir = workingDir()
        Shell.cmd("chown -R $myUid:$myUid ${shellQuote(workDir.absolutePath)} 2>/dev/null || true").exec()
    }

    suspend fun syncBootScript(enabled: Boolean): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            if (!enabled) {
                Shell.cmd("rm -f ${shellQuote(BOOT_SCRIPT_PATH)}").exec()
                return@runCatching
            }
            val pkg = Application.application.packageName
            val script = """
                #!/system/bin/sh
                until [ "${'$'}(getprop sys.boot_completed)" = "1" ]; do sleep 2; done
                # Wait for user 0 credential-encrypted storage (FBE unlock) before accessing Room DB/filesDir.
                until [ -d "/data/user/0/$pkg/files" ] && [ -r "/data/user/0/$pkg/files" ]; do sleep 2; done
                sleep 2
                if [ ! -S "/data/user/0/$pkg/files/command.sock" ]; then
                  am start-foreground-service -n $pkg/io.nekohasekai.sfa.bg.RootTunService
                fi
            """.trimIndent()
            val res = Shell.cmd(
                "mkdir -p /data/adb/service.d && printf '%s\\n' ${shellQuote(script)} > ${shellQuote(BOOT_SCRIPT_PATH)} && chmod 755 ${shellQuote(BOOT_SCRIPT_PATH)}",
            ).exec()
            if (!res.isSuccess) {
                error("Failed to write boot script: ${res.err.joinToString("\n")}")
            }
        }
    }

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\"'\"'") + "'"
}
