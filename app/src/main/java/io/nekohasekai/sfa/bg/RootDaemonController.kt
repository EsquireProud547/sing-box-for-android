package io.nekohasekai.sfa.bg

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process
import android.util.Log
import io.nekohasekai.libbox.newStandaloneCommandClient
import io.nekohasekai.libbox.setCommandSocketPath
import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.ktx.writeTextAtomically
import io.nekohasekai.sfa.override.YamlJsonCodec
import io.nekohasekai.sfa.utils.DiagnosticRedaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

object RootDaemonController {
    private const val STATE_FILE_NAME = "root-tun.state"
    private const val SHARED_DIRTY_FILE_NAME = "root-tun.shared-dirty"
    private const val CONFIG_FILE_NAME = "runtime-root.json"
    private const val STDERR_FILE_NAME = "root-stderr.log"
    private const val PID_FILE_NAME = "root-tun.pid"
    private const val DNS_RULES_FILE_NAME = "root-tun-dns.rules"
    private const val DNS_DIRTY_FILE_NAME = "root-tun-dns.dirty"
    private const val BOOT_SCRIPT_PATH = "/data/adb/service.d/narabox_start.sh"
    private const val TERM_WAIT_MS = 9_000L
    private const val KILL_WAIT_MS = 3_000L

    private val stopping = AtomicBoolean(false)
    private val operationMutex = Mutex()
    private val bootScriptMutex = Mutex()
    private val _isSyncingBootScript = MutableStateFlow(false)
    val isSyncingBootScript: StateFlow<Boolean> = _isSyncingBootScript.asStateFlow()
    private val launchGeneration = AtomicLong(0L)
    private val rpcThreadSeq = AtomicInteger(0)
    private val rpcExecutor = ThreadPoolExecutor(
        0,
        4,
        15L,
        TimeUnit.SECONDS,
        SynchronousQueue(),
        ThreadFactory { r ->
            Thread(r, "narabox-root-rpc-${rpcThreadSeq.incrementAndGet()}").apply { isDaemon = true }
        },
        ThreadPoolExecutor.CallerRunsPolicy(),
    )
    private val WHITESPACE_REGEX = Regex("\\s+")

    fun currentGeneration(): Long = launchGeneration.get()

    private data class ProcStat(
        val ticks: Long,
        val state: Char,
    )

    internal data class DaemonState(
        val pid: Int,
        val startTimeTicks: Long,
    )

    private fun filesDir(): File = Application.application.filesDir

    private fun workingDir(): File = Application.application.getExternalFilesDir(null) ?: filesDir()

    private fun binaryFile(): File = File(Application.application.applicationInfo.nativeLibraryDir, "libboxcore.so")

    private fun stateFile(): File = File(filesDir(), STATE_FILE_NAME)

    private fun sharedDirtyFile(): File = File(filesDir(), SHARED_DIRTY_FILE_NAME)

    private fun configFile(): File = File(filesDir(), CONFIG_FILE_NAME)

    private fun stderrFile(): File = File(filesDir(), STDERR_FILE_NAME)

    private fun pidFile(): File = File(filesDir(), PID_FILE_NAME)

    // Dedicated directory for the root daemon: NEVER share filesDir/command.sock with libbox CommandServer.
    private fun rootBaseDir(): File = File(filesDir(), "root-tun")

    private fun dnsRulesFile(): File = File(rootBaseDir(), DNS_RULES_FILE_NAME)

    private fun dnsDirtyFile(): File = File(rootBaseDir(), DNS_DIRTY_FILE_NAME)

    private fun commandSockFile(): File = File(rootBaseDir(), "command.sock")

    private fun commandSockTmpFile(): File = File(rootBaseDir(), "command.sock.tmp")

    /** Point libbox standalone command clients at the root daemon socket while Root TUN is active. */
    private val commandSocketPathLock = Any()
    private var commandSocketPathState: String? = null

    private fun applyCommandSocketPath(active: Boolean) {
        val target = if (active) commandSockFile().absolutePath else ""
        synchronized(commandSocketPathLock) {
            if (commandSocketPathState == target) return
            val ok = runCatching { setCommandSocketPath(target) }
                .onFailure { Log.w("RootDaemonController", "setCommandSocketPath failed: ${it.message}") }
                .isSuccess
            commandSocketPathState = if (ok) target else null
        }
    }

    /**
     * Sync client socket path from live command socket reachability (no su shell spawned, so cold
     * startup never blocks setupAccess or prompts for root).
     */
    fun syncCommandSocketPathFromState() {
        applyCommandSocketPath(isCommandSocketReady())
    }

    /** Restore default libbox command socket path (<filesDir>/command.sock). */
    fun clearCommandSocketPathOverride() {
        applyCommandSocketPath(false)
    }

    internal fun parseState(raw: String): DaemonState? {
        val parts = raw.trim().split(":")
        if (parts.size != 2) return null
        val pid = parts[0].toIntOrNull() ?: return null
        val ticks = parts[1].toLongOrNull() ?: return null
        if (pid <= 0 || ticks <= 0L) return null
        return DaemonState(pid, ticks)
    }

    private fun readState(): DaemonState? {
        val file = stateFile()
        if (!file.exists()) return null
        val content = runCatching { file.readText() }.getOrNull() ?: return null
        return parseState(content)
    }

    private fun writeState(state: DaemonState) {
        stateFile().writeTextAtomically("${state.pid}:${state.startTimeTicks}")
    }

    internal fun readLogTail(file: File, maxLines: Int = 12, maxBytes: Int = 8192): String = runCatching {
        if (!file.exists()) return@runCatching ""
        RandomAccessFile(file, "r").use { raf ->
            val length = raf.length()
            if (length <= 0L) return@runCatching ""
            val readLen = minOf(length, maxBytes.toLong()).toInt()
            raf.seek(length - readLen)
            val buf = ByteArray(readLen)
            raf.readFully(buf)
            String(buf, StandardCharsets.UTF_8).lines().takeLast(maxLines).joinToString("\n")
        }
    }.getOrDefault("")

    private fun readProcStat(pid: Int): ProcStat? {
        if (pid <= 0) return null
        val res = LibsuConfig.job("IFS= read -r stat_line < /proc/$pid/stat 2>/dev/null && printf '%s\\n' \"\$stat_line\"").exec()
        if (!res.isSuccess || res.out.isEmpty()) return null
        val statLine = res.out.firstOrNull() ?: return null
        val rparen = statLine.lastIndexOf(')')
        if (rparen < 0 || rparen + 2 >= statLine.length) return null
        val fields = statLine.substring(rparen + 2).trim().split(WHITESPACE_REGEX)
        val stateChar = fields.getOrNull(0)?.firstOrNull() ?: return null
        // Field 22 in /proc/pid/stat is starttime; after comm (2), index 0 is state (3), so index 19 is field 22.
        val ticks = fields.getOrNull(19)?.toLongOrNull() ?: return null
        return ProcStat(ticks, stateChar)
    }

    private fun isProcessAlive(state: DaemonState): Boolean {
        val current = readProcStat(state.pid) ?: return false
        return current.state != 'Z' && current.ticks == state.startTimeTicks
    }

    private fun isNaraboxDaemonPid(pid: Int): Boolean {
        val res = LibsuConfig.job("tr '\\000' ' ' < /proc/$pid/cmdline 2>/dev/null").exec()
        if (!res.isSuccess) return false
        return res.out.joinToString(" ").contains("narabox-root")
    }

    private fun readPidFile(): Int? {
        val f = pidFile()
        if (!f.exists()) return null
        return runCatching { f.readText().trim().toIntOrNull() }.getOrNull()?.takeIf { it > 0 }
    }

    /** Resolve a live daemon process we can prove is ours, using state, pid file, or an explicit launched PID. */
    private fun resolveTargetDaemon(fallbackPid: Int? = null): DaemonState? {
        val state = readState()
        if (state != null && isProcessAlive(state)) return state
        val pidFromFile = readPidFile()
        if (pidFromFile != null) {
            val st = readProcStat(pidFromFile)
            if (st != null && st.state != 'Z' && isNaraboxDaemonPid(pidFromFile)) {
                return DaemonState(pidFromFile, st.ticks)
            }
        }
        if (fallbackPid != null && fallbackPid > 0) {
            val st = readProcStat(fallbackPid)
            if (st != null && st.state != 'Z' && isNaraboxDaemonPid(fallbackPid)) {
                return DaemonState(fallbackPid, st.ticks)
            }
        }
        return null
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
        operationMutex.withLock {
            val target = resolveTargetDaemon()
            if (target != null) {
                if (readState() == null && target.startTimeTicks > 0L) {
                    runCatching { writeState(target) }
                }
                val ready = isCommandSocketReady()
                if (ready) applyCommandSocketPath(true)
                return@withLock ready
            }
            // Only clean narabox-owned artifacts during probe (never touch shared sing-box/table 2022
            // here in case VPN auto_redirect is active). Persist a shared-dirty marker so the next
            // stopInternal() / ServiceTransitions pass still cleans crashed sing-tun chains & routes.
            if (hasNaraboxLeftoverArtifacts()) {
                val (extraTables, extraRuleIndexes) = extractConfiguredTunRouting(configFile())
                val mergedTables = parseSharedDirtyTables(sharedDirtyFile()) + extraTables
                val mergedRuleIndexes = parseSharedDirtyRuleIndexes(sharedDirtyFile()) + extraRuleIndexes
                runCatching {
                    sharedDirtyFile().writeTextAtomically(formatSharedDirtyMarker(mergedTables, mergedRuleIndexes))
                }
                val ownCleanOk = runResidualCleanupShell(includeSharedSingTun = false)
                if (ownCleanOk) {
                    dnsDirtyFile().delete()
                }
                stateFile().delete()
                pidFile().delete()
                commandSockFile().delete()
                commandSockTmpFile().delete()
            }
            applyCommandSocketPath(false)
            false
        }
    }

    private fun hasNaraboxLeftoverArtifacts(): Boolean {
        val legacyRules = File(filesDir(), DNS_RULES_FILE_NAME)
        return stateFile().exists() || pidFile().exists() ||
            commandSockFile().exists() || commandSockTmpFile().exists() ||
            dnsRulesFile().exists() || dnsDirtyFile().exists() || legacyRules.exists()
    }

    /** Pure file check (no root shell spawned): detects leftover Root TUN state before VPN starts. */
    fun hasLeftoverState(): Boolean = hasNaraboxLeftoverArtifacts() || sharedDirtyFile().exists()

    internal fun formatSharedDirtyMarker(
        extraTables: Set<Int>,
        extraRuleIndexes: Set<Int> = emptySet(),
    ): String {
        val tableTokens = extraTables
            .filter { it > 0 && it != 2022 }
            .sorted()
            .map { it.toString() }
        val ruleTokens = extraRuleIndexes
            .filter { it > 0 && it != 9000 }
            .sorted()
            .map { "rule:$it" }
        return (tableTokens + ruleTokens)
            .joinToString(",")
            .ifEmpty { "dirty" }
    }

    internal fun parseSharedDirtyTables(file: File): Set<Int> {
        if (!file.exists()) return emptySet()
        return runCatching {
            file.readText()
                .split(',', '\n', ' ')
                .mapNotNull { it.trim().toIntOrNull() }
                .filter { it > 0 && it != 2022 }
                .toSet()
        }.getOrDefault(emptySet())
    }

    internal fun parseSharedDirtyRuleIndexes(file: File): Set<Int> {
        if (!file.exists()) return emptySet()
        return runCatching {
            file.readText()
                .split(',', '\n', ' ')
                .mapNotNull { token ->
                    val trimmed = token.trim()
                    if (!trimmed.startsWith("rule:")) return@mapNotNull null
                    trimmed.removePrefix("rule:").toIntOrNull()
                }
                .filter { it > 0 && it != 9000 }
                .toSet()
        }.getOrDefault(emptySet())
    }

    suspend fun start(
        compiledJson: String,
        onGenerationAssigned: ((Long) -> Unit)? = null,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        operationMutex.withLock {
            var launchedPid: Int? = null
            try {
                val bin = binaryFile()
                require(bin.exists()) { "libboxcore.so missing at ${bin.absolutePath}" }

                if (hasLeftoverState() || resolveTargetDaemon() != null) {
                    stopInternal()
                }
                stopping.set(false)
                val gen = launchGeneration.incrementAndGet()
                onGenerationAssigned?.invoke(gen)

                val cfg = configFile()
                cfg.writeTextAtomically(compiledJson, ownerOnly = true)

                val logFile = stderrFile()
                logFile.delete()
                logFile.writeText("")

                val myUid = Process.myUid()
                val workDir = workingDir().apply { mkdirs() }
                val tempDir = Application.application.cacheDir.apply { mkdirs() }
                val baseDir = rootBaseDir().apply { mkdirs() }
                val pidPath = pidFile().absolutePath

                val cmd = buildStartCommand(
                    binPath = bin.absolutePath,
                    configPath = cfg.absolutePath,
                    baseDirPath = baseDir.absolutePath,
                    workingDirPath = workDir.absolutePath,
                    tempDirPath = tempDir.absolutePath,
                    uid = myUid,
                    gid = myUid,
                    pidPath = pidPath,
                    logPath = logFile.absolutePath,
                    oomKillerEnabled = Settings.oomKillerEnabled,
                    oomKillerDisabled = Settings.oomKillerDisabled,
                    oomMemoryLimitMB = Settings.oomMemoryLimitMB,
                )

                val launchRes = runCancellableRootCommand(cmd)
                if (!launchRes.isSuccess) {
                    val sanitizedErr = DiagnosticRedaction.sanitizeRootOutput(launchRes.err.joinToString("\n"))
                    error("Failed to launch narabox-root: $sanitizedErr")
                }
                val pid = launchRes.out.lastOrNull { it.trim().toIntOrNull() != null }?.trim()?.toInt()
                    ?: error("Failed to capture narabox-root PID")
                launchedPid = pid

                var trackedPid = pid
                var ticks = readProcStat(trackedPid)?.ticks ?: 0L
                var state = DaemonState(trackedPid, ticks)
                if (ticks > 0L) {
                    writeState(state)
                }

                val deadline = System.currentTimeMillis() + 15_000L
                var pollCount = 0
                while (System.currentTimeMillis() < deadline) {
                    if (isCommandSocketReady()) {
                        if (ticks == 0L) {
                            // Retry briefly (and check pidFile written by daemon) so we never
                            // succeed while persisting an unreadable "pid:0" state file.
                            for (attempt in 0 until 5) {
                                val candidatePid = readPidFile() ?: trackedPid
                                val refreshed = readProcStat(candidatePid)
                                if (refreshed != null && refreshed.state != 'Z' && refreshed.ticks > 0L) {
                                    trackedPid = candidatePid
                                    ticks = refreshed.ticks
                                    state = DaemonState(trackedPid, ticks)
                                    writeState(state)
                                    break
                                }
                                delay(50L)
                            }
                        }
                        if (ticks <= 0L) {
                            val tail = DiagnosticRedaction.sanitizeRootOutput(readLogTail(logFile))
                            stopInternal(fallbackPid = trackedPid)
                            error("Failed to record narabox-root process start time\n$tail")
                        }
                        applyCommandSocketPath(true)
                        return@withLock Result.success(Unit)
                    }
                    // Poll LocalSocket every 100ms (0 su forks), but only spawn su for /proc/<pid>/stat
                    // when ticks is missing or every 4th iteration (~400ms) to cut startup shell churn.
                    if (ticks == 0L) {
                        val refreshed = readProcStat(trackedPid)
                        if (refreshed != null && refreshed.state != 'Z' && refreshed.ticks > 0L) {
                            ticks = refreshed.ticks
                            state = DaemonState(trackedPid, ticks)
                            writeState(state)
                        } else if (refreshed == null || refreshed.state == 'Z') {
                            val tail = DiagnosticRedaction.sanitizeRootOutput(readLogTail(logFile))
                            stopInternal(fallbackPid = trackedPid)
                            error("narabox-root exited early:\n$tail")
                        }
                    } else if (pollCount % 4 == 3) {
                        if (!isProcessAlive(state)) {
                            val tail = DiagnosticRedaction.sanitizeRootOutput(readLogTail(logFile))
                            stopInternal(fallbackPid = trackedPid)
                            error("narabox-root exited early:\n$tail")
                        }
                    }
                    pollCount++
                    delay(100L)
                }
                val tail = DiagnosticRedaction.sanitizeRootOutput(readLogTail(logFile))
                stopInternal(fallbackPid = trackedPid)
                error("Timed out waiting for narabox-root command.sock\n$tail")
            } catch (e: CancellationException) {
                stopInternal(fallbackPid = launchedPid)
                throw e
            } catch (e: Throwable) {
                // Never leave a half-launched daemon, config or state file behind on errors
                // after the initial stopInternal().
                runCatching { stopInternal(fallbackPid = launchedPid) }
                Result.failure(e)
            }
        }
    }

    suspend fun reload(compiledJson: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val cfg = configFile()
            val (state, oldContent, generation) = operationMutex.withLock {
                val currentState = readState() ?: error("Root TUN daemon is not running")
                if (!isProcessAlive(currentState)) {
                    applyCommandSocketPath(false)
                    error("Root TUN daemon process is gone")
                }
                // Point standalone command clients at <filesDir>/root-tun/command.sock while the root daemon runs.
                applyCommandSocketPath(true)
                val previous = if (cfg.exists()) cfg.readText() else null
                cfg.writeTextAtomically(compiledJson, ownerOnly = true)
                Triple(currentState, previous, launchGeneration.get())
            }

            var rpcSucceeded = false
            try {
                // Use the same synchronous gRPC ManagedService.ReloadService path as VPN mode
                // so config errors or failed reloads are reported to the caller immediately.
                // Go's naraboxroot.ServiceReload enforces a 40s server-side deadline; the 45s
                // outer timeout guards against transport-level hangs and is converted to a failure.
                // operationMutex is deliberately released across the blocking RPC so stop() can
                // abort the daemon promptly instead of waiting 45s.
                Application.application.setupLibbox()
                if (stopping.get() || launchGeneration.get() != generation) {
                    error("Root TUN daemon stopped or restarted during reload")
                }
                withTimeout(45_000L) {
                    callCancellableReload()
                    rpcSucceeded = true
                }
                if (!isProcessAlive(state)) {
                    error("Root TUN daemon exited during reload")
                }
                Result.success(Unit)
            } catch (e: TimeoutCancellationException) {
                withContext(NonCancellable) {
                    operationMutex.withLock {
                        if (!rpcSucceeded && oldContent != null && !stopping.get() && launchGeneration.get() == generation && stateFile().exists()) {
                            restoreConfigFile(cfg, oldContent)
                        }
                    }
                }
                Result.failure(IllegalStateException("Timed out waiting for Root TUN reload", e))
            } catch (t: Throwable) {
                // Daemon rolls back in memory to its last good config; restore disk config to match
                // unless the daemon is being stopped (which deletes runtime-root.json) or restarted.
                // Run under NonCancellable so caller cancellation does not skip the mutex/restore.
                withContext(NonCancellable) {
                    operationMutex.withLock {
                        if (!rpcSucceeded && oldContent != null && !stopping.get() && launchGeneration.get() == generation && stateFile().exists()) {
                            restoreConfigFile(cfg, oldContent)
                        }
                    }
                }
                throw t
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }
    }

    private suspend fun callCancellableReload() = suspendCancellableCoroutine<Unit> { cont ->
        val client = checkNotNull(newStandaloneCommandClient())
        cont.invokeOnCancellation {
            // Closing the underlying gRPC connection cancels Go's c.ctx and unblocks JNI serviceReload().
            runCatching { client.disconnect() }
        }
        rpcExecutor.execute {
            try {
                client.use { it.serviceReload() }
                if (cont.isActive) cont.resume(Unit)
            } catch (t: Throwable) {
                if (cont.isActive) cont.resumeWithException(t)
            }
        }
    }

    private fun restoreConfigFile(cfg: File, oldContent: String) {
        runCatching {
            cfg.writeTextAtomically(oldContent, ownerOnly = true)
        }
    }

    /** Signals the running root daemon to pause/wake on Android Doze transitions (SIGUSR1/SIGUSR2). */
    suspend fun setDeviceIdle(idle: Boolean) = withContext(Dispatchers.IO) {
        if (stopping.get()) return@withContext
        val state = readState()
        val signal = if (idle) "USR1" else "USR2"
        if (state != null) {
            // Single root shell round-trip: verify starttime ticks match our recorded daemon before signaling.
            runCatching {
                LibsuConfig.job(buildVerifiedSignalScript(state.pid, state.startTimeTicks, signal)).exec()
            }
            return@withContext
        }
        val target = resolveTargetDaemon() ?: return@withContext
        runCatching {
            if (target.startTimeTicks > 0L) {
                LibsuConfig.job(buildVerifiedSignalScript(target.pid, target.startTimeTicks, signal)).exec()
            } else {
                LibsuConfig.job("kill -$signal ${target.pid} 2>/dev/null || true").exec()
            }
        }
    }

    internal fun buildStartCommand(
        binPath: String,
        configPath: String,
        baseDirPath: String,
        workingDirPath: String,
        tempDirPath: String,
        uid: Int,
        gid: Int,
        pidPath: String,
        logPath: String,
        oomKillerEnabled: Boolean,
        oomKillerDisabled: Boolean,
        oomMemoryLimitMB: Int,
    ): String = buildString {
        append("nohup ")
        append(shellQuote(binPath))
        append(" narabox-root")
        append(" --config-file ").append(shellQuote(configPath))
        append(" --base-dir ").append(shellQuote(baseDirPath))
        append(" --working-dir ").append(shellQuote(workingDirPath))
        append(" --temp-dir ").append(shellQuote(tempDirPath))
        append(" --uid ").append(uid)
        append(" --gid ").append(gid)
        append(" --pid-file ").append(shellQuote(pidPath))
        // Only pass OOM limit / killer-disabled flags when the user explicitly enabled OOM killer;
        // otherwise narabox-root runs in monitor-only available-memory mode without a 50 MB hard cap.
        if (oomKillerEnabled) {
            append(" --oom-killer-enabled")
            if (oomKillerDisabled) {
                append(" --oom-killer-disabled")
            }
            if (oomMemoryLimitMB > 0) {
                append(" --oom-memory-limit ").append(oomMemoryLimitMB.toLong() * 1024L * 1024L)
            }
        }
        append(" > ").append(shellQuote(logPath))
        append(" 2>&1 </dev/null & echo $!")
    }

    internal fun buildVerifiedSignalScript(pid: Int, expectedTicks: Long, signal: String): String = """
        IFS= read -r stat_line < /proc/$pid/stat 2>/dev/null || exit 0
        rest=${'$'}{stat_line##*) }
        set -f
        set -- ${'$'}rest
        set +f
        [ "${'$'}1" != "Z" ] && [ "${'$'}{20}" = "$expectedTicks" ] && kill -$signal $pid 2>/dev/null || true
    """.trimIndent()

    /**
     * Single-shell stop script: verifies non-zombie state and starttime ticks (when expectedTicks > 0)
     * before sending SIGTERM and before escalating to SIGKILL, avoiding PID-reuse TOCTOU and replacing
     * up to ~120 per-100ms Java->su round-trips with one root shell invocation (using POSIX sh
     * builtin `read` to avoid forking `cat` on every poll iteration).
     */
    internal fun buildStopAndWaitScript(
        pid: Int,
        expectedTicks: Long,
        termWaitTenths: Int = (TERM_WAIT_MS / 100L).toInt(),
        killWaitTenths: Int = (KILL_WAIT_MS / 100L).toInt(),
    ): String {
        val ticksCheck = if (expectedTicks > 0L) {
            """[ "${'$'}{20}" = "$expectedTicks" ]"""
        } else {
            "true"
        }
        return """
            is_target_alive() {
              IFS= read -r stat_line < /proc/$pid/stat 2>/dev/null || return 1
              rest=${'$'}{stat_line##*) }
              set -f
              set -- ${'$'}rest
              set +f
              [ "${'$'}1" != "Z" ] && $ticksCheck
            }
            if ! is_target_alive; then
              echo NOT_RUNNING
              exit 0
            fi
            kill -TERM $pid 2>/dev/null || true
            i=0
            while [ "${'$'}i" -lt $termWaitTenths ]; do
              if ! is_target_alive; then
                echo EXITED_CLEAN
                exit 0
              fi
              if sleep 0.1 2>/dev/null; then
                i=${'$'}((i + 1))
              else
                sleep 1
                i=${'$'}((i + 10))
              fi
            done
            if is_target_alive; then
              kill -KILL $pid 2>/dev/null || true
              i=0
              while [ "${'$'}i" -lt $killWaitTenths ]; do
                if ! is_target_alive; then
                  break
                fi
                if sleep 0.1 2>/dev/null; then
                  i=${'$'}((i + 1))
                else
                  sleep 1
                  i=${'$'}((i + 10))
                fi
              done
              echo KILLED
            else
              echo EXITED_CLEAN
            fi
        """.trimIndent()
    }

    internal fun extractConfiguredTunRouting(cfg: File): Pair<Set<Int>, Set<Int>> {
        if (!cfg.exists()) return emptySet<Int>() to emptySet()
        return runCatching {
            val obj = YamlJsonCodec.parseConfigToJsonObject(cfg.readText())
            val inbounds = obj["inbounds"] as? JsonArray ?: return@runCatching emptySet<Int>() to emptySet()
            val tables = LinkedHashSet<Int>()
            val ruleIndexes = LinkedHashSet<Int>()
            for (elem in inbounds) {
                val inb = elem as? JsonObject ?: continue
                if ((inb["type"] as? JsonPrimitive)?.contentOrNull != "tun") continue
                (inb["iproute2_table_index"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
                    ?.takeIf { it > 0 && it != 2022 }
                    ?.let(tables::add)
                (inb["iproute2_rule_index"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
                    ?.takeIf { it > 0 && it != 9000 }
                    ?.let(ruleIndexes::add)
            }
            tables.toSet() to ruleIndexes.toSet()
        }.getOrDefault(emptySet<Int>() to emptySet())
    }

    internal fun extractConfiguredRouteTables(cfg: File): Set<Int> = extractConfiguredTunRouting(cfg).first

    internal fun extractConfiguredRuleIndexes(cfg: File): Set<Int> = extractConfiguredTunRouting(cfg).second

    /**
     * Signals SIGTERM to the running daemon without deleting files or touching shared iptables,
     * used to unblock an in-flight synchronous reload RPC promptly before serialized stop() runs.
     */
    suspend fun signalTerminateIfRunning() = withContext(Dispatchers.IO) {
        stopping.set(true)
        val state = readState()
        if (state != null) {
            runCatching {
                LibsuConfig.job(buildVerifiedSignalScript(state.pid, state.startTimeTicks, "TERM")).exec()
            }
            return@withContext
        }
        val target = resolveTargetDaemon() ?: return@withContext
        runCatching {
            if (target.startTimeTicks > 0L) {
                LibsuConfig.job(buildVerifiedSignalScript(target.pid, target.startTimeTicks, "TERM")).exec()
            } else {
                LibsuConfig.job("kill -TERM ${target.pid} 2>/dev/null || true").exec()
            }
        }
    }

    suspend fun stop(expectedGeneration: Long? = null) = withContext(Dispatchers.IO) {
        operationMutex.withLock {
            if (expectedGeneration != null && launchGeneration.get() != expectedGeneration) {
                return@withLock
            }
            stopInternal()
        }
    }

    private fun stopInternal(fallbackPid: Int? = null) {
        stopping.set(true)
        // Restore the default client socket path first so VPN/NORMAL standalone clients never dial root-tun.
        applyCommandSocketPath(false)
        val hadLeftovers = hasLeftoverState()
        val hadSharedDirty = sharedDirtyFile().exists()
        val (cfgTables, cfgRuleIndexes) = extractConfiguredTunRouting(configFile())
        val extraTables = cfgTables + parseSharedDirtyTables(sharedDirtyFile())
        val extraRuleIndexes = cfgRuleIndexes + parseSharedDirtyRuleIndexes(sharedDirtyFile())
        var target: DaemonState? = null
        var exitedCleanlyOnTerm = false
        var needsResidualCleanup = false
        var sharedCleanupSucceeded = !hadSharedDirty
        try {
            target = resolveTargetDaemon(fallbackPid)
            if (target != null) {
                // Single verified root shell handles SIGTERM, wait up to TERM_WAIT_MS (~9s),
                // and SIGKILL escalation while re-checking starttime ticks to prevent PID-reuse kills.
                val stopRes = LibsuConfig.job(buildStopAndWaitScript(target.pid, target.startTimeTicks)).exec()
                val outcome = stopRes.out.lastOrNull { it.isNotBlank() }?.trim()
                // Only treat EXITED_CLEAN as a verified graceful SIGTERM shutdown; NOT_RUNNING
                // means the daemon vanished unexpectedly (e.g. SIGKILL/lmkd) and still needs cleanup.
                exitedCleanlyOnTerm = outcome == "EXITED_CLEAN"
            }
            // On clean SIGTERM exit, narabox-root's cleanup() already tore down iptables/routes,
            // flushed DNS, removed rulesFile/dirtyFile/pid/sock, and chowned workingDir. Run the full
            // residual shell cleanup when a daemon crashed/was SIGKILLed, Go cleanup reported dirty,
            // or leftover files exist (never when stop() is called after a pre-launch failure with
            // no running daemon or state).
            needsResidualCleanup = hadSharedDirty ||
                (target != null && !exitedCleanlyOnTerm) ||
                (target == null && hadLeftovers) ||
                dnsRulesFile().exists() ||
                dnsDirtyFile().exists() ||
                File(filesDir(), DNS_RULES_FILE_NAME).exists() ||
                commandSockFile().exists() ||
                commandSockTmpFile().exists()
            if (needsResidualCleanup) {
                sharedCleanupSucceeded = runCatching {
                    runResidualCleanupShell(
                        includeSharedSingTun = true,
                        extraRouteTables = extraTables,
                        extraRuleIndexes = extraRuleIndexes,
                    )
                }.getOrDefault(false)
            }
        } finally {
            stateFile().delete()
            pidFile().delete()
            configFile().delete()
            commandSockFile().delete()
            commandSockTmpFile().delete()
            if (sharedCleanupSucceeded) {
                sharedDirtyFile().delete()
                dnsDirtyFile().delete()
            } else if (needsResidualCleanup) {
                runCatching {
                    sharedDirtyFile().writeTextAtomically(formatSharedDirtyMarker(extraTables, extraRuleIndexes))
                }
            }

            val needsChown = hadSharedDirty || (target != null && !exitedCleanlyOnTerm) || (target == null && hadLeftovers)
            if (needsChown) {
                val myUid = Process.myUid()
                val workDir = workingDir()
                // -h prevents chown from dereferencing symlinks pointing outside workingDir.
                runCatching {
                    LibsuConfig.job("chown -h -R $myUid:$myUid ${shellQuote(workDir.absolutePath)} 2>/dev/null || true").exec()
                }
            }
        }
    }

    private fun runResidualCleanupShell(
        includeSharedSingTun: Boolean = true,
        extraRouteTables: Set<Int> = emptySet(),
        extraRuleIndexes: Set<Int> = emptySet(),
    ): Boolean {
        val script = buildResidualCleanupScript(
            rulesFilePath = dnsRulesFile().absolutePath,
            legacyRulesFilePath = File(filesDir(), DNS_RULES_FILE_NAME).absolutePath,
            legacyPrioFilePath = File(filesDir(), "root-tun-dns.prio").absolutePath,
            includeSharedSingTun = includeSharedSingTun,
            extraRouteTables = extraRouteTables,
            extraRuleIndexes = extraRuleIndexes,
        )
        return LibsuConfig.job(script).exec().isSuccess
    }

    internal fun buildResidualCleanupScript(
        rulesFilePath: String,
        legacyRulesFilePath: String,
        legacyPrioFilePath: String,
        includeSharedSingTun: Boolean = true,
        extraRouteTables: Set<Int> = emptySet(),
        extraRuleIndexes: Set<Int> = emptySet(),
    ): String {
        val rulesPath = shellQuote(rulesFilePath)
        val rulesTmpPath = shellQuote("$rulesFilePath.tmp")
        val legacyRulesPath = shellQuote(legacyRulesFilePath)
        val legacyRulesTmpPath = shellQuote("$legacyRulesFilePath.tmp")
        val legacyPrioPath = shellQuote(legacyPrioFilePath)
        val tablesToClean = (setOf(2022) + extraRouteTables.filter { it > 0 }).sorted()
        val ruleIndexesToClean = (setOf(9000) + extraRuleIndexes.filter { it > 0 }).sorted()
        val sharedCleanScript = if (includeSharedSingTun) {
            val tableLoops = tablesToClean.joinToString("\n") { table ->
                """
            i=0
            while [ "${'$'}i" -lt 1024 ] && ip rule del table $table >/dev/null 2>&1; do i=${'$'}((i + 1)); done
            [ "${'$'}i" -ge 1024 ] && clean_rc=1
            i=0
            while [ "${'$'}i" -lt 1024 ] && ip -6 rule del table $table >/dev/null 2>&1; do i=${'$'}((i + 1)); done
            [ "${'$'}i" -ge 1024 ] && clean_rc=1
                """.trimIndent()
            }
            // Mirror sing-tun unsetRules(): remove all rules in [ruleStart, ruleStart + 10] so
            // non-table rules (strict_route unreachable, UID/iif goto, nop) cannot survive a crash.
            // Use 1024 cap because sing-tun places all per-UID exclude/include rules at the same prio.
            val ruleIndexLoops = ruleIndexesToClean.joinToString("\n") { ruleStart ->
                val ruleEnd = ruleStart + 10
                """
            p=$ruleStart
            while [ "${'$'}p" -le $ruleEnd ]; do
              i=0
              while [ "${'$'}i" -lt 1024 ] && ip rule del prio "${'$'}p" >/dev/null 2>&1; do i=${'$'}((i + 1)); done
              [ "${'$'}i" -ge 1024 ] && clean_rc=1
              i=0
              while [ "${'$'}i" -lt 1024 ] && ip -6 rule del prio "${'$'}p" >/dev/null 2>&1; do i=${'$'}((i + 1)); done
              [ "${'$'}i" -ge 1024 ] && clean_rc=1
              p=${'$'}((p + 1))
            done
                """.trimIndent()
            }
            """
            clean_singtun_iptables "${'$'}IPT"
            clean_singtun_iptables "${'$'}IP6T"

            $tableLoops
            $ruleIndexLoops
            flush_pref1_tables ""
            i=0
            while [ "${'$'}i" -lt 32 ] && ip rule del pref 1 >/dev/null 2>&1; do i=${'$'}((i + 1)); done
            [ "${'$'}i" -ge 32 ] && clean_rc=1
            flush_pref1_tables -6
            i=0
            while [ "${'$'}i" -lt 32 ] && ip -6 rule del pref 1 >/dev/null 2>&1; do i=${'$'}((i + 1)); done
            [ "${'$'}i" -ge 32 ] && clean_rc=1
            """
        } else {
            ""
        }
        return """
            clean_rc=0
            IPT=/system/bin/iptables
            [ -x "${'$'}IPT" ] || IPT=${'$'}(command -v iptables 2>/dev/null || echo iptables)
            IP6T=/system/bin/ip6tables
            [ -x "${'$'}IP6T" ] || IP6T=${'$'}(command -v ip6tables 2>/dev/null || echo ip6tables)

            ipt_exec() {
              b="${'$'}1"; shift
              out=${'$'}("${'$'}b" -w 2 "${'$'}@" 2>&1)
              rc=${'$'}?
              if [ "${'$'}rc" -ne 0 ] && [ "${'$'}rc" -ne 4 ]; then
                case "${'$'}out" in
                  *"Bad argument"*|*"unknown option"*|*"unrecognized option"*|*"invalid option"*)
                    out=${'$'}("${'$'}b" -w "${'$'}@" 2>&1)
                    rc=${'$'}?
                    if [ "${'$'}rc" -ne 0 ] && [ "${'$'}rc" -ne 4 ]; then
                      case "${'$'}out" in
                        *"Bad argument"*|*"unknown option"*|*"unrecognized option"*|*"invalid option"*)
                          out=${'$'}("${'$'}b" "${'$'}@" 2>&1)
                          rc=${'$'}?
                          ;;
                      esac
                    fi
                    ;;
                esac
              fi
              [ -n "${'$'}out" ] && printf '%s\n' "${'$'}out"
              return "${'$'}rc"
            }

            restore_apply() {
              rb="${'$'}1"; tbl_arg="${'$'}2"; rules_arg="${'$'}3"
              command -v "${'$'}rb" >/dev/null 2>&1 || return 1
              rout=${'$'}(printf '*%s\n%s\nCOMMIT\n' "${'$'}tbl_arg" "${'$'}rules_arg" | "${'$'}rb" --noflush -w 2 2>&1)
              rrc=${'$'}?
              if [ "${'$'}rrc" -ne 0 ] && [ "${'$'}rrc" -ne 4 ]; then
                case "${'$'}rout" in
                  *"Bad argument"*|*"unknown option"*|*"unrecognized option"*|*"invalid option"*|*"Can't open 2"*)
                    rout=${'$'}(printf '*%s\n%s\nCOMMIT\n' "${'$'}tbl_arg" "${'$'}rules_arg" | "${'$'}rb" --noflush -w 2>&1)
                    rrc=${'$'}?
                    if [ "${'$'}rrc" -ne 0 ] && [ "${'$'}rrc" -ne 4 ]; then
                      case "${'$'}rout" in
                        *"Bad argument"*|*"unknown option"*|*"unrecognized option"*|*"invalid option"*)
                          printf '*%s\n%s\nCOMMIT\n' "${'$'}tbl_arg" "${'$'}rules_arg" | "${'$'}rb" --noflush >/dev/null 2>&1
                          rrc=${'$'}?
                          ;;
                      esac
                    fi
                    ;;
                esac
              fi
              return "${'$'}rrc"
            }

            flush_pref1_tables() {
              fam="${'$'}1"
              if [ -n "${'$'}fam" ]; then
                rule_out=${'$'}(ip "${'$'}fam" rule show 2>/dev/null || true)
              else
                rule_out=${'$'}(ip rule show 2>/dev/null || true)
              fi
              while IFS= read -r line; do
                case "${'$'}line" in
                  1:*)
                    prev=""
                    set -f
                    set -- ${'$'}line
                    set +f
                    for tok in "${'$'}@"; do
                      if [ "${'$'}prev" = "lookup" ]; then
                        case "${'$'}tok" in
                          ""|*[!0-9]*) ;;
                          0|253|254|255) ;;
                          *)
                            if [ -n "${'$'}fam" ]; then
                              ip "${'$'}fam" route flush table "${'$'}tok" >/dev/null 2>&1 || true
                            else
                              ip route flush table "${'$'}tok" >/dev/null 2>&1 || true
                            fi
                            ;;
                        esac
                      fi
                      prev="${'$'}tok"
                    done
                    ;;
                esac
              done <<EOF
${'$'}rule_out
EOF
            }

            clean_chain() {
              bin="${'$'}1"; tbl="${'$'}2"; hk="${'$'}3"; ch="${'$'}4"
              command -v "${'$'}bin" >/dev/null 2>&1 || return 0
              check_out=${'$'}(ipt_exec "${'$'}bin" -t "${'$'}tbl" -S "${'$'}ch")
              check_rc=${'$'}?
              if [ "${'$'}check_rc" -eq 4 ]; then
                clean_rc=1
                return 0
              elif [ "${'$'}check_rc" -ne 0 ]; then
                case "${'$'}check_out" in
                  *"No chain/target/match"*|*"does not exist"*|*"can't initialize"*|*"Table does not exist"*)
                    return 0
                    ;;
                esac
              fi
              for proto in udp tcp; do
                i=0
                while [ "${'$'}i" -lt 32 ]; do
                  ipt_exec "${'$'}bin" -t "${'$'}tbl" -D "${'$'}hk" -p "${'$'}proto" --dport 53 -j "${'$'}ch" >/dev/null
                  rc=${'$'}?
                  if [ "${'$'}rc" -eq 0 ]; then
                    i=${'$'}((i + 1))
                  elif [ "${'$'}rc" -eq 4 ]; then
                    clean_rc=1
                    break
                  else
                    break
                  fi
                done
                [ "${'$'}i" -ge 32 ] && clean_rc=1
              done
              i=0
              while [ "${'$'}i" -lt 32 ]; do
                ipt_exec "${'$'}bin" -t "${'$'}tbl" -D "${'$'}hk" -j "${'$'}ch" >/dev/null
                rc=${'$'}?
                if [ "${'$'}rc" -eq 0 ]; then
                  i=${'$'}((i + 1))
                elif [ "${'$'}rc" -eq 4 ]; then
                  clean_rc=1
                  break
                else
                  break
                fi
              done
              [ "${'$'}i" -ge 32 ] && clean_rc=1
              flush_out=${'$'}(ipt_exec "${'$'}bin" -t "${'$'}tbl" -F "${'$'}ch")
              flush_rc=${'$'}?
              if [ "${'$'}flush_rc" -eq 4 ]; then
                clean_rc=1
              elif [ "${'$'}flush_rc" -ne 0 ]; then
                case "${'$'}flush_out" in
                  *"No chain/target/match"*|*"does not exist"*) ;;
                  *) clean_rc=1 ;;
                esac
              fi
              del_out=${'$'}(ipt_exec "${'$'}bin" -t "${'$'}tbl" -X "${'$'}ch")
              del_rc=${'$'}?
              if [ "${'$'}del_rc" -eq 4 ]; then
                clean_rc=1
              elif [ "${'$'}del_rc" -ne 0 ]; then
                case "${'$'}del_out" in
                  *"No chain/target/match"*|*"does not exist"*) ;;
                  *) clean_rc=1 ;;
                esac
              fi
            }

            clean_chain "${'$'}IPT" nat OUTPUT narabox-dns-out
            clean_chain "${'$'}IPT" mangle OUTPUT narabox-dns-mark
            clean_chain "${'$'}IP6T" nat OUTPUT narabox-dns-out
            clean_chain "${'$'}IP6T" mangle OUTPUT narabox-dns-mark
            clean_chain "${'$'}IP6T" filter OUTPUT narabox-dns-v6blk

            extract_singtun_del_rules() {
              while IFS= read -r line; do
                case "${'$'}line" in
                  "-A sing-box "*|"-A sing-box-"*)
                    ;;
                  "-A "*)
                    case "${'$'}line" in
                      *" -j sing-box"|*" -j sing-box "*|*" -j sing-box-"*)
                        printf '%s\n' "-D ${'$'}{line#-A }"
                        ;;
                    esac
                    ;;
                esac
              done
            }

            extract_singtun_chains() {
              while IFS= read -r line; do
                case "${'$'}line" in
                  "-N sing-box"|"-N sing-box-"*)
                    set -f
                    set -- ${'$'}line
                    set +f
                    [ -n "${'$'}2" ] && printf '%s\n' "${'$'}2"
                    ;;
                esac
              done
            }

            clean_singtun_iptables() {
              bin="${'$'}1"
              command -v "${'$'}bin" >/dev/null 2>&1 || return 0
              restore_bin="${'$'}{bin}-restore"
              for tbl in nat mangle filter; do
                rules_dump=${'$'}(ipt_exec "${'$'}bin" -t "${'$'}tbl" -S)
                dump_rc=${'$'}?
                if [ "${'$'}dump_rc" -eq 4 ]; then
                  clean_rc=1
                  continue
                elif [ "${'$'}dump_rc" -ne 0 ]; then
                  case "${'$'}rules_dump" in
                    *"does not exist"*|*"can't initialize"*|*"Table does not exist"*|*"No chain/target/match"*) ;;
                    *) clean_rc=1 ;;
                  esac
                  continue
                fi
                [ -z "${'$'}rules_dump" ] && continue
                del_rules=${'$'}(printf '%s\n' "${'$'}rules_dump" | extract_singtun_del_rules)
                if [ -n "${'$'}del_rules" ]; then
                  if ! restore_apply "${'$'}restore_bin" "${'$'}tbl" "${'$'}del_rules"; then
                    while IFS= read -r line; do
                      [ -z "${'$'}line" ] && continue
                      set -f
                      set -- ${'$'}line
                      set +f
                      ipt_exec "${'$'}bin" -t "${'$'}tbl" "${'$'}@" >/dev/null
                      rc=${'$'}?
                      [ "${'$'}rc" -eq 4 ] && clean_rc=1
                    done <<EOF
${'$'}del_rules
EOF
                  fi
                fi
                chains=${'$'}(printf '%s\n' "${'$'}rules_dump" | extract_singtun_chains)
                for ch in ${'$'}chains; do
                  ipt_exec "${'$'}bin" -t "${'$'}tbl" -F "${'$'}ch" >/dev/null
                  [ "${'$'}?" -eq 4 ] && clean_rc=1
                done
                for ch in ${'$'}chains; do
                  ipt_exec "${'$'}bin" -t "${'$'}tbl" -X "${'$'}ch" >/dev/null
                  [ "${'$'}?" -eq 4 ] && clean_rc=1
                done
                if [ -n "${'$'}chains" ] || [ -n "${'$'}del_rules" ]; then
                  after_dump=${'$'}(ipt_exec "${'$'}bin" -t "${'$'}tbl" -S)
                  after_rc=${'$'}?
                  if [ "${'$'}after_rc" -ne 0 ] || [ -n "${'$'}(printf '%s\n' "${'$'}after_dump" | extract_singtun_chains)" ] || [ -n "${'$'}(printf '%s\n' "${'$'}after_dump" | extract_singtun_del_rules)" ]; then
                    clean_rc=1
                  fi
                fi
              done
            }

            del_persisted_rule() {
              fam_flag="${'$'}1"; shift
              i=0
              while [ "${'$'}i" -lt 32 ]; do
                if [ -n "${'$'}fam_flag" ]; then
                  err_out=${'$'}(ip "${'$'}fam_flag" rule del "${'$'}@" 2>&1)
                else
                  err_out=${'$'}(ip rule del "${'$'}@" 2>&1)
                fi
                rc=${'$'}?
                if [ "${'$'}rc" -eq 0 ]; then
                  i=${'$'}((i + 1))
                else
                  case "${'$'}err_out" in
                    *"Operation not permitted"*|*"Permission denied"*|*"Device or resource busy"*)
                      rf_clean=0
                      clean_rc=1
                      ;;
                  esac
                  break
                fi
              done
              if [ "${'$'}i" -ge 32 ]; then
                rf_clean=0
                clean_rc=1
              fi
            }

            cleanup_rules_file() {
              RF="${'$'}1"
              if [ -r "${'$'}RF" ]; then
                rf_clean=1
                while read -r fam a1 a2 a3 a4; do
                  case "${'$'}fam" in
                    inet6) del_persisted_rule -6 prio "${'$'}a1" table "${'$'}a2" to "${'$'}a3" ;;
                    inet) del_persisted_rule "" prio "${'$'}a1" table "${'$'}a2" to "${'$'}a3" ;;
                    inet6_mark)
                      del_persisted_rule -6 prio "${'$'}a1" fwmark "${'$'}a3/${'$'}a3" to "${'$'}a4" table "${'$'}a2"
                      del_persisted_rule -6 prio "${'$'}a1" to "${'$'}a4" table "${'$'}a2"
                      ;;
                    inet_mark)
                      del_persisted_rule "" prio "${'$'}a1" fwmark "${'$'}a3/${'$'}a3" to "${'$'}a4" table "${'$'}a2"
                      del_persisted_rule "" prio "${'$'}a1" to "${'$'}a4" table "${'$'}a2"
                      ;;
                    inet6_goto)
                      del_persisted_rule -6 prio "${'$'}a1" fwmark "${'$'}a3/${'$'}a3" to "${'$'}a4" goto "${'$'}a2"
                      del_persisted_rule -6 prio "${'$'}a1" to "${'$'}a4"
                      ;;
                    inet_goto)
                      del_persisted_rule "" prio "${'$'}a1" fwmark "${'$'}a3/${'$'}a3" to "${'$'}a4" goto "${'$'}a2"
                      del_persisted_rule "" prio "${'$'}a1" to "${'$'}a4"
                      ;;
                    inet6_nop)
                      del_persisted_rule -6 prio "${'$'}a1" nop
                      del_persisted_rule -6 prio "${'$'}a1"
                      ;;
                    inet_nop)
                      del_persisted_rule "" prio "${'$'}a1" nop
                      del_persisted_rule "" prio "${'$'}a1"
                      ;;
                  esac
                done < "${'$'}RF"
                [ "${'$'}rf_clean" -eq 1 ] && [ "${'$'}clean_rc" -eq 0 ] && rm -f "${'$'}RF"
              fi
            }
            $sharedCleanScript
            cleanup_rules_file $rulesPath
            cleanup_rules_file $legacyRulesPath
            [ "${'$'}clean_rc" -eq 0 ] && rm -f $rulesTmpPath $legacyRulesTmpPath $legacyPrioPath
            flush_android_dns_cache() {
              ndc resolver flushdefaultif >/dev/null 2>&1 || true
              seen_nids=" "
              nid_count=0
              for rule_mark in ${'$'}( (ip rule show 2>/dev/null; ip -6 rule show 2>/dev/null) | sed -n 's/.*fwmark \([^ ]*\).*/\1/p' ); do
                case "${'$'}rule_mark" in
                  */*)
                    mark_hex="${'$'}{rule_mark%%/*}"
                    mask_hex="${'$'}{rule_mark#*/}"
                    ;;
                  *) continue ;;
                esac
                case "${'$'}mark_hex" in
                  0x*|0X*) ;;
                  *) continue ;;
                esac
                case "${'$'}mask_hex" in
                  *ffff|*FFFF) ;;
                  *) continue ;;
                esac
                nid=${'$'}(( ${'$'}mark_hex & 65535 )) 2>/dev/null || continue
                if [ "${'$'}nid" -ge 100 ] && [ "${'$'}nid" -lt 65535 ]; then
                  case "${'$'}seen_nids" in
                    *" ${'$'}nid "*) continue ;;
                  esac
                  seen_nids="${'$'}{seen_nids}${'$'}{nid} "
                  ndc resolver flushnet "${'$'}nid" >/dev/null 2>&1 || true
                  nid_count=${'$'}((nid_count + 1))
                  [ "${'$'}nid_count" -ge 16 ] && break
                fi
              done
            }
            flush_android_dns_cache
            exit "${'$'}clean_rc"
        """.trimIndent()
    }

    suspend fun syncBootScript(enabled: Boolean): Result<Unit> = withContext(Dispatchers.IO) {
        bootScriptMutex.withLock {
            _isSyncingBootScript.value = true
            try {
                if (!enabled) {
                    val res = LibsuConfig.job("rm -f ${shellQuote(BOOT_SCRIPT_PATH)}").exec()
                    if (!res.isSuccess) {
                        error("Failed to remove boot script: ${res.err.joinToString("\n")}")
                    }
                    return@withLock Result.success(Unit)
                }
                val script = buildBootScript(Application.application.packageName)
                val tmpPath = "$BOOT_SCRIPT_PATH.tmp"
                val res = LibsuConfig.job(
                    "mkdir -p /data/adb/service.d && { printf '%s\\n' ${shellQuote(script)} > ${shellQuote(tmpPath)} && chmod 755 ${shellQuote(tmpPath)} && mv -f ${shellQuote(tmpPath)} ${shellQuote(BOOT_SCRIPT_PATH)}; } || { rm -f ${shellQuote(tmpPath)}; exit 1; }",
                ).exec()
                if (!res.isSuccess) {
                    error("Failed to write boot script: ${res.err.joinToString("\n")}")
                }
                Result.success(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Result.failure(e)
            } finally {
                _isSyncingBootScript.value = false
            }
        }
    }

    internal fun buildBootScript(pkg: String): String = """
        #!/system/bin/sh
        PKG="$pkg"
        i=0
        while [ "${'$'}(getprop sys.boot_completed)" != "1" ] && [ "${'$'}i" -lt 150 ]; do
          sleep 2
          i=${'$'}((i + 1))
        done
        [ "${'$'}(getprop sys.boot_completed)" = "1" ] || exit 0
        i=0
        while { [ ! -d "/data/user/0/${'$'}PKG/files" ] || [ ! -r "/data/user/0/${'$'}PKG/files" ]; } && [ "${'$'}i" -lt 150 ]; do
          sleep 2
          i=${'$'}((i + 1))
        done
        [ -d "/data/user/0/${'$'}PKG/files" ] && [ -r "/data/user/0/${'$'}PKG/files" ] || exit 0
        pm path "${'$'}PKG" >/dev/null 2>&1 || exit 0
        sleep 2
        am start-foreground-service --user 0 -n "${'$'}PKG/io.nekohasekai.sfa.bg.RootTunService" >/dev/null 2>&1 \
          || am startservice --user 0 -n "${'$'}PKG/io.nekohasekai.sfa.bg.RootTunService" >/dev/null 2>&1 \
          || true
    """.trimIndent()

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\"'\"'") + "'"
}
