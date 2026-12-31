package io.nekohasekai.sfa.bg

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import io.nekohasekai.libbox.newStandaloneCommandClient
import io.nekohasekai.libbox.setCommandSocketPath
import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.ktx.writeTextAtomically
import io.nekohasekai.sfa.override.RuntimeConfigHelper
import io.nekohasekai.sfa.override.YamlJsonCodec
import io.nekohasekai.sfa.utils.DiagnosticRedaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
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
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

object RootDaemonController {
    private const val STATE_FILE_NAME = "root-tun.state"
    private const val SHARED_DIRTY_FILE_NAME = "root-tun.shared-dirty"
    private const val CONFIG_FILE_NAME = "runtime-root.json"
    private const val META_FILE_NAME = "root-tun.meta"
    private const val BLOCK_IPV6_FLAG_FILE_NAME = "root-tun.block-ipv6"
    private const val STARTUP_FIFO_NAME = "startup.fifo"
    private const val RELOAD_FIFO_NAME = "reload.fifo"
    private const val RELOAD_FALLBACK_FILE_NAME = "reload-fallback.json"
    private const val STDERR_FILE_NAME = "root-stderr.log"
    private const val PID_FILE_NAME = "root-tun.pid"
    private const val DNS_RULES_FILE_NAME = "root-tun-dns.rules"
    private const val DNS_DIRTY_FILE_NAME = "root-tun-dns.dirty"
    private const val BOOT_SCRIPT_PATH = "/data/adb/service.d/narabox_start.sh"
    private const val TERM_WAIT_MS = 9_000L
    private const val KILL_WAIT_MS = 3_000L
    private const val SOCKET_PROBE_TIMEOUT_MS = 1_500L
    private const val STARTUP_FIFO_WRITE_TIMEOUT_MS = 10_000L

    private val stopping = AtomicBoolean(false)
    private val operationMutex = Mutex()
    private val reloadMutex = Mutex()
    private val bootScriptMutex = Mutex()
    private val _isSyncingBootScript = MutableStateFlow(false)
    val isSyncingBootScript: StateFlow<Boolean> = _isSyncingBootScript.asStateFlow()
    private val launchGeneration = AtomicLong(0L)

    @Volatile
    private var cachedLocalHttpProxy: Pair<String, Int>? = null

    @Volatile
    private var cachedLocalSocksProxy: Pair<String, Int>? = null
    private val rpcThreadSeq = AtomicInteger(0)

    // Dedicated bounded executor with AbortPolicy so stalled reload RPCs can never fall back to
    // CallerRunsPolicy and bypass withTimeout(45_000L) / invokeOnCancellation on the caller thread.
    private val rpcExecutor = ThreadPoolExecutor(
        0,
        4,
        15L,
        TimeUnit.SECONDS,
        SynchronousQueue(),
        ThreadFactory { r ->
            Thread(r, "narabox-root-rpc-${rpcThreadSeq.incrementAndGet()}").apply { isDaemon = true }
        },
        ThreadPoolExecutor.AbortPolicy(),
    )
    private val probeThreadSeq = AtomicInteger(0)

    // Dedicated bounded executor with AbortPolicy so stalled probes can never fall back to
    // CallerRunsPolicy and bypass SOCKET_PROBE_TIMEOUT_MS on the caller thread.
    private val probeExecutor = ThreadPoolExecutor(
        0,
        2,
        15L,
        TimeUnit.SECONDS,
        SynchronousQueue(),
        ThreadFactory { r ->
            Thread(r, "narabox-sock-probe-${probeThreadSeq.incrementAndGet()}").apply { isDaemon = true }
        },
        ThreadPoolExecutor.AbortPolicy(),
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

    internal data class RuntimeMeta(
        val localProxy: Pair<String, Int>? = null,
        val localSocks: Pair<String, Int>? = null,
        val extraTables: Set<Int> = emptySet(),
        val extraRuleIndexes: Set<Int> = emptySet(),
        val extraFallbackRuleIndexes: Set<Int> = emptySet(),
    )

    internal class DaemonGoneException(message: String) : IllegalStateException(message)

    private class FifoDelivery(
        private val fifoFile: File,
        private val payload: ByteArray,
    ) {
        private val done = CountDownLatch(1)
        private val doneDeferred = CompletableDeferred<Unit>()
        private val errorRef = AtomicReference<Throwable?>(null)
        private val fdLock = Any()
        private var activeFd: FileDescriptor? = null
        private val aborted = AtomicBoolean(false)
        private val cleanedUp = AtomicBoolean(false)
        private val writerThread = Thread(
            {
                try {
                    // Open strictly with O_WRONLY | O_NONBLOCK (NO O_CREAT / O_TRUNC) so:
                    // 1) if narabox-root timed out and unlinked the FIFO, we fail with ENOENT
                    //    instead of creating a plaintext regular config file on disk;
                    // 2) ENXIO retries are interruptible without ever stranding a thread inside
                    //    blocking open(O_WRONLY) on an unlinked FIFO;
                    // 3) non-blocking Os.write() under fdLock prevents concurrent Os.close(fd)
                    //    from racing with write() onto a recycled file descriptor.
                    var openedFd: FileDescriptor? = null
                    while (!aborted.get()) {
                        try {
                            openedFd = Os.open(
                                fifoFile.absolutePath,
                                OsConstants.O_WRONLY or OsConstants.O_NONBLOCK,
                                0,
                            )
                            break
                        } catch (e: ErrnoException) {
                            if (e.errno == OsConstants.ENXIO) {
                                try {
                                    Thread.sleep(10L)
                                } catch (_: InterruptedException) {
                                    if (aborted.get()) return@Thread
                                }
                                continue
                            }
                            throw e
                        }
                    }
                    val fd = openedFd ?: return@Thread
                    synchronized(fdLock) {
                        if (aborted.get()) {
                            runCatching { Os.close(fd) }
                            return@Thread
                        }
                        val st = Os.fstat(fd)
                        if (!OsConstants.S_ISFIFO(st.st_mode)) {
                            runCatching { Os.close(fd) }
                            throw IOException("Refusing to write config to non-FIFO path")
                        }
                        activeFd = fd
                    }
                    var offset = 0
                    while (offset < payload.size && !aborted.get()) {
                        var retryEagain = false
                        synchronized(fdLock) {
                            val currentFd = activeFd
                            if (aborted.get() || currentFd == null || !currentFd.valid()) {
                                return@Thread
                            }
                            try {
                                val written = Os.write(currentFd, payload, offset, payload.size - offset)
                                if (written <= 0) {
                                    throw IOException("Short write to config FIFO")
                                }
                                offset += written
                            } catch (e: ErrnoException) {
                                if (e.errno == OsConstants.EAGAIN || e.errno == OsConstants.EINTR) {
                                    retryEagain = true
                                } else {
                                    throw e
                                }
                            }
                        }
                        if (retryEagain) {
                            try {
                                Thread.sleep(5L)
                            } catch (_: InterruptedException) {
                                if (aborted.get()) return@Thread
                            }
                        }
                    }
                } catch (t: Throwable) {
                    if (!aborted.get()) {
                        errorRef.compareAndSet(null, t)
                    }
                } finally {
                    closeOwnedFd()
                    done.countDown()
                    doneDeferred.complete(Unit)
                }
            },
            "narabox-fifo-writer",
        ).apply { isDaemon = true }

        private fun closeOwnedFd() {
            synchronized(fdLock) {
                val fd = activeFd ?: return
                activeFd = null
                if (fd.valid()) {
                    runCatching { Os.close(fd) }
                }
            }
        }

        fun start(): FifoDelivery {
            writerThread.start()
            return this
        }

        suspend fun awaitWritten(timeoutMs: Long): Boolean = withTimeoutOrNull(timeoutMs) {
            doneDeferred.await()
            true
        } ?: false

        fun error(): Throwable? = errorRef.get()

        fun abortAndCleanup() {
            if (!cleanedUp.compareAndSet(false, true)) return
            aborted.set(true)
            if (done.count > 0L) {
                closeOwnedFd()
                writerThread.interrupt()
                done.await(500L, TimeUnit.MILLISECONDS)
            }
            closeOwnedFd()
            runCatching { fifoFile.delete() }
        }
    }

    private fun filesDir(): File = Application.application.filesDir

    private fun workingDir(): File = Application.application.getExternalFilesDir(null) ?: filesDir()

    private fun binaryFile(): File = File(Application.application.applicationInfo.nativeLibraryDir, "libboxcore.so")

    private fun stateFile(): File = File(filesDir(), STATE_FILE_NAME)

    private fun sharedDirtyFile(): File = File(filesDir(), SHARED_DIRTY_FILE_NAME)

    private fun configFile(): File = File(filesDir(), CONFIG_FILE_NAME)

    private fun metaFile(): File = File(filesDir(), META_FILE_NAME)

    private fun stderrFile(): File = File(filesDir(), STDERR_FILE_NAME)

    private fun pidFile(): File = File(filesDir(), PID_FILE_NAME)

    // Dedicated directory for the root daemon: NEVER share filesDir/command.sock with libbox CommandServer.
    private fun rootBaseDir(): File = File(filesDir(), "root-tun")

    private fun blockIpv6FlagFile(): File = File(rootBaseDir(), BLOCK_IPV6_FLAG_FILE_NAME)

    private fun startupFifoFile(): File = File(rootBaseDir(), STARTUP_FIFO_NAME)

    private fun reloadFifoFile(): File = File(rootBaseDir(), RELOAD_FIFO_NAME)

    private fun reloadFallbackFile(): File = File(rootBaseDir(), RELOAD_FALLBACK_FILE_NAME)

    private fun dnsRulesFile(): File = File(rootBaseDir(), DNS_RULES_FILE_NAME)

    private fun dnsDirtyFile(): File = File(rootBaseDir(), DNS_DIRTY_FILE_NAME)

    private fun commandSockFile(): File = File(rootBaseDir(), "command.sock")

    private fun commandSockTmpFile(): File = File(rootBaseDir(), "command.sock.tmp")

    private fun formatHostPort(host: String, port: Int): String = if (host.contains(':') && !host.startsWith('[')) "[$host]:$port" else "$host:$port"

    private fun parseHostPort(value: String): Pair<String, Int>? {
        val colon = value.lastIndexOf(':')
        if (colon <= 0 || colon >= value.lastIndex) return null
        val host = value.substring(0, colon).trim().removeSurrounding("[", "]")
        val port = value.substring(colon + 1).trim().toIntOrNull() ?: return null
        return if (host.isNotBlank() && port in 1..65535) host to port else null
    }

    internal fun formatRuntimeMeta(meta: RuntimeMeta): String = buildString {
        meta.localProxy?.let { (host, port) ->
            if (host.isNotBlank() && port in 1..65535) {
                append("local_proxy=").append(formatHostPort(host, port)).append('\n')
            }
        }
        meta.localSocks?.let { (host, port) ->
            if (host.isNotBlank() && port in 1..65535) {
                append("local_socks=").append(formatHostPort(host, port)).append('\n')
            }
        }
        val tables = meta.extraTables.filter { it > 0 && it != 2022 }.sorted()
        if (tables.isNotEmpty()) {
            append("tables=").append(tables.joinToString(",")).append('\n')
        }
        val rules = meta.extraRuleIndexes.filter { it > 0 && it != 9000 }.sorted()
        if (rules.isNotEmpty()) {
            append("rules=").append(rules.joinToString(",")).append('\n')
        }
        val fallbackRules = meta.extraFallbackRuleIndexes.filter { it > 0 && it != 32768 }.sorted()
        if (fallbackRules.isNotEmpty()) {
            append("fallback_rules=").append(fallbackRules.joinToString(",")).append('\n')
        }
    }

    internal fun parseRuntimeMeta(raw: String): RuntimeMeta {
        var localProxy: Pair<String, Int>? = null
        var localSocks: Pair<String, Int>? = null
        val tables = LinkedHashSet<Int>()
        val rules = LinkedHashSet<Int>()
        val fallbackRules = LinkedHashSet<Int>()
        for (line in raw.lineSequence()) {
            val trimmed = line.trim()
            val eq = trimmed.indexOf('=')
            if (eq <= 0) continue
            val key = trimmed.substring(0, eq).trim()
            val value = trimmed.substring(eq + 1).trim()
            when (key) {
                "local_proxy" -> parseHostPort(value)?.let { localProxy = it }
                "local_socks" -> parseHostPort(value)?.let { localSocks = it }
                "tables" -> value.split(',').mapNotNull { it.trim().toIntOrNull() }
                    .filter { it > 0 && it != 2022 }
                    .forEach(tables::add)
                "rules" -> value.split(',').mapNotNull { it.trim().toIntOrNull() }
                    .filter { it > 0 && it != 9000 }
                    .forEach(rules::add)
                "fallback_rules" -> value.split(',').mapNotNull { it.trim().toIntOrNull() }
                    .filter { it > 0 && it != 32768 }
                    .forEach(fallbackRules::add)
            }
        }
        return RuntimeMeta(
            localProxy = localProxy,
            localSocks = localSocks,
            extraTables = tables.toSet(),
            extraRuleIndexes = rules.toSet(),
            extraFallbackRuleIndexes = fallbackRules.toSet(),
        )
    }

    private fun extractRuntimeMetaFromJson(compiledJson: String): RuntimeMeta {
        val routing = extractConfiguredTunRoutingSpecFromText(compiledJson)
        val localProxy = RuntimeConfigHelper.extractLocalProxyEndpoint(compiledJson)
        val localSocks = RuntimeConfigHelper.extractLocalSocksEndpoint(compiledJson)
        return RuntimeMeta(
            localProxy = localProxy,
            localSocks = localSocks,
            extraTables = routing.tables,
            extraRuleIndexes = routing.ruleIndexes,
            extraFallbackRuleIndexes = routing.fallbackRuleIndexes,
        )
    }

    private fun writeRuntimeMeta(meta: RuntimeMeta) {
        cachedLocalHttpProxy = meta.localProxy
        cachedLocalSocksProxy = meta.localSocks
        val text = formatRuntimeMeta(meta)
        val file = metaFile()
        if (text.isEmpty()) {
            file.delete()
        } else {
            runCatching { file.writeTextAtomically(text, ownerOnly = true) }
        }
    }

    private fun readRuntimeMeta(): RuntimeMeta {
        val file = metaFile()
        if (!file.exists()) return RuntimeMeta()
        val raw = runCatching { file.readText() }.getOrNull() ?: return RuntimeMeta()
        return parseRuntimeMeta(raw)
    }

    /** Non-sensitive active local loopback HTTP/mixed proxy endpoint for ROOT_TUN mode. */
    fun readActiveLocalHttpProxy(): Pair<String, Int>? = cachedLocalHttpProxy ?: readRuntimeMeta().localProxy.also {
        if (it != null) cachedLocalHttpProxy = it
    }

    /** Non-sensitive active local loopback SOCKS5 proxy endpoint for ROOT_TUN mode. */
    fun readActiveLocalSocksProxy(): Pair<String, Int>? = cachedLocalSocksProxy ?: readRuntimeMeta().localSocks.also {
        if (it != null) cachedLocalSocksProxy = it
    }

    private fun writeBlockIpv6Flag(enabled: Boolean) {
        val baseDir = rootBaseDir().apply { mkdirs() }
        val file = File(baseDir, BLOCK_IPV6_FLAG_FILE_NAME)
        runCatching {
            file.writeTextAtomically(if (enabled) "1\n" else "0\n", ownerOnly = true)
        }
    }

    private fun readBlockIpv6FlagText(): String? {
        val file = blockIpv6FlagFile()
        if (!file.exists()) return null
        return runCatching { file.readText() }.getOrNull()
    }

    private fun createConfigFifo(fifo: File): Boolean = runCatching {
        fifo.parentFile?.mkdirs()
        fifo.delete()
        Os.mkfifo(fifo.absolutePath, 0b110_000_000)
        true
    }.getOrDefault(false)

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
        val res = runCatching {
            LibsuConfig.job("IFS= read -r stat_line < /proc/$pid/stat 2>/dev/null && printf '%s\\n' \"\$stat_line\"").exec()
        }.getOrNull() ?: return null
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
        val res = runCatching {
            LibsuConfig.job("tr '\\000' ' ' < /proc/$pid/cmdline 2>/dev/null").exec()
        }.getOrNull() ?: return false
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

    internal fun isCommandSocketReady(): Boolean {
        val sock = commandSockFile()
        if (!sock.exists()) return false
        val client = LocalSocket()
        val future = try {
            probeExecutor.submit<Boolean> {
                try {
                    // Do NOT call client.soTimeout before connect(): Android LocalSocket has no
                    // underlying fd until connect() runs and throws IOException("socket not created").
                    // The connect() call is bounded externally by future.get(SOCKET_PROBE_TIMEOUT_MS).
                    client.connect(LocalSocketAddress(sock.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
                    true
                } finally {
                    runCatching { client.close() }
                }
            }
        } catch (_: Throwable) {
            runCatching { client.close() }
            return false
        }
        return try {
            future.get(SOCKET_PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
            runCatching { client.close() }
            future.cancel(true)
            false
        }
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
                val cfgRouting = extractConfiguredTunRoutingSpec(configFile())
                val meta = readRuntimeMeta()
                val mergedTables = parseSharedDirtyTables(sharedDirtyFile()) + cfgRouting.tables + meta.extraTables
                val mergedRuleIndexes = parseSharedDirtyRuleIndexes(sharedDirtyFile()) + cfgRouting.ruleIndexes + meta.extraRuleIndexes
                val mergedFallbackIndexes =
                    parseSharedDirtyFallbackRuleIndexes(sharedDirtyFile()) + cfgRouting.fallbackRuleIndexes + meta.extraFallbackRuleIndexes
                runCatching {
                    sharedDirtyFile().writeTextAtomically(
                        formatSharedDirtyMarker(mergedTables, mergedRuleIndexes, mergedFallbackIndexes),
                    )
                }
                val ownCleanOk = runResidualCleanupShell(includeSharedSingTun = false)
                if (ownCleanOk) {
                    dnsDirtyFile().delete()
                }
                stateFile().delete()
                pidFile().delete()
                cachedLocalHttpProxy = null
                cachedLocalSocksProxy = null
                metaFile().delete()
                blockIpv6FlagFile().delete()
                startupFifoFile().delete()
                reloadFifoFile().delete()
                reloadFallbackFile().delete()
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
            metaFile().exists() || blockIpv6FlagFile().exists() ||
            startupFifoFile().exists() || reloadFifoFile().exists() || reloadFallbackFile().exists() ||
            commandSockFile().exists() || commandSockTmpFile().exists() ||
            dnsRulesFile().exists() || dnsDirtyFile().exists() || legacyRules.exists()
    }

    /** Pure file check (no root shell spawned): detects leftover Root TUN state before VPN starts. */
    fun hasLeftoverState(): Boolean = hasNaraboxLeftoverArtifacts() || sharedDirtyFile().exists()

    internal fun formatSharedDirtyMarker(
        extraTables: Set<Int>,
        extraRuleIndexes: Set<Int> = emptySet(),
        extraFallbackRuleIndexes: Set<Int> = emptySet(),
    ): String {
        val tableTokens = extraTables
            .filter { it > 0 && it != 2022 }
            .sorted()
            .map { it.toString() }
        val ruleTokens = extraRuleIndexes
            .filter { it > 0 && it != 9000 }
            .sorted()
            .map { "rule:$it" }
        val fallbackTokens = extraFallbackRuleIndexes
            .filter { it > 0 && it != 32768 }
            .sorted()
            .map { "fallback:$it" }
        return (tableTokens + ruleTokens + fallbackTokens)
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

    internal fun parseSharedDirtyFallbackRuleIndexes(file: File): Set<Int> {
        if (!file.exists()) return emptySet()
        return runCatching {
            file.readText()
                .split(',', '\n', ' ')
                .mapNotNull { token ->
                    val trimmed = token.trim()
                    if (!trimmed.startsWith("fallback:")) return@mapNotNull null
                    trimmed.removePrefix("fallback:").toIntOrNull()
                }
                .filter { it > 0 && it != 32768 }
                .toSet()
        }.getOrDefault(emptySet())
    }

    suspend fun start(
        compiledJson: String,
        onGenerationAssigned: ((Long) -> Unit)? = null,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        operationMutex.withLock {
            var launchedPid: Int? = null
            var startupFifoDelivery: FifoDelivery? = null
            try {
                val bin = binaryFile()
                require(bin.exists()) { "libboxcore.so missing at ${bin.absolutePath}" }

                if (hasLeftoverState() || resolveTargetDaemon() != null) {
                    stopInternal()
                }
                stopping.set(false)
                val gen = launchGeneration.incrementAndGet()
                onGenerationAssigned?.invoke(gen)

                val myUid = Process.myUid()
                val workDir = workingDir().apply { mkdirs() }
                val tempDir = Application.application.cacheDir.apply { mkdirs() }
                val baseDir = rootBaseDir().apply { mkdirs() }
                val pidPath = pidFile().absolutePath

                // Clear any legacy plaintext runtime-root.json on disk and persist only
                // non-sensitive runtime metadata (local proxy port & custom table/rule indexes).
                configFile().delete()
                writeRuntimeMeta(extractRuntimeMetaFromJson(compiledJson))
                writeBlockIpv6Flag(!Settings.tunIpv6Enabled && Settings.tunRootBlockIpv6)

                val startupFifo = startupFifoFile()
                val reloadFifo = reloadFifoFile().apply { delete() }
                val reloadFallback = reloadFallbackFile().apply { delete() }
                val configArgPath: String
                if (createConfigFifo(startupFifo)) {
                    configArgPath = startupFifo.absolutePath
                    startupFifoDelivery = FifoDelivery(
                        startupFifo,
                        compiledJson.toByteArray(StandardCharsets.UTF_8),
                    ).start()
                } else {
                    val cfg = configFile()
                    cfg.writeTextAtomically(compiledJson, ownerOnly = true)
                    configArgPath = cfg.absolutePath
                }

                val logFile = stderrFile()
                logFile.delete()
                logFile.writeText("")

                val cmd = buildStartCommand(
                    binPath = bin.absolutePath,
                    configPath = configArgPath,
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
                    reloadFifoPath = reloadFifo.absolutePath,
                    fallbackConfigPath = reloadFallback.absolutePath,
                    tcpMss = Settings.tunTcpMss,
                )

                val launchRes = runCancellableRootCommand(cmd)
                if (!launchRes.isSuccess) {
                    startupFifoDelivery?.abortAndCleanup()
                    val sanitizedErr = DiagnosticRedaction.sanitizeRootOutput(launchRes.err.joinToString("\n"))
                    error("Failed to launch narabox-root: $sanitizedErr")
                }
                val pid = launchRes.out.lastOrNull { it.trim().toIntOrNull() != null }?.trim()?.toInt()
                    ?: error("Failed to capture narabox-root PID")
                launchedPid = pid

                if (startupFifoDelivery != null) {
                    val written = startupFifoDelivery.awaitWritten(STARTUP_FIFO_WRITE_TIMEOUT_MS)
                    val writeErr = startupFifoDelivery.error()
                    startupFifoDelivery.abortAndCleanup()
                    startupFifoDelivery = null
                    if (!written || writeErr != null) {
                        val tail = DiagnosticRedaction.sanitizeRootOutput(readLogTail(logFile))
                        stopInternal(fallbackPid = pid)
                        val detail = writeErr?.message ?: "timed out delivering config over FIFO"
                        error("Failed to pass config to narabox-root: $detail\n$tail")
                    }
                }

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
                        // Remove plaintext fallback config file if mkfifo was unavailable.
                        configFile().delete()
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
                startupFifoDelivery?.abortAndCleanup()
                stopInternal(fallbackPid = launchedPid)
                throw e
            } catch (e: Throwable) {
                startupFifoDelivery?.abortAndCleanup()
                // Never leave a half-launched daemon, config or state file behind on errors
                // after the initial stopInternal().
                runCatching { stopInternal(fallbackPid = launchedPid) }
                Result.failure(e)
            }
        }
    }

    suspend fun reload(compiledJson: String): Result<Unit> = withContext(Dispatchers.IO) {
        reloadMutex.withLock {
            try {
                val reloadFifo = reloadFifoFile()
                val reloadFallback = reloadFallbackFile()
                var reloadFifoDelivery: FifoDelivery? = null
                var wroteFallbackFile = false
                val previousBlockFlag: String?
                val (state, generation) = operationMutex.withLock {
                    val currentState = readState() ?: throw DaemonGoneException("Root TUN daemon is not running")
                    if (!isProcessAlive(currentState)) {
                        applyCommandSocketPath(false)
                        throw DaemonGoneException("Root TUN daemon process is gone")
                    }
                    // Point standalone command clients at <filesDir>/root-tun/command.sock while the root daemon runs.
                    applyCommandSocketPath(true)
                    previousBlockFlag = readBlockIpv6FlagText()
                    writeBlockIpv6Flag(!Settings.tunIpv6Enabled && Settings.tunRootBlockIpv6)
                    reloadFallback.delete()
                    if (createConfigFifo(reloadFifo)) {
                        reloadFifoDelivery = FifoDelivery(
                            reloadFifo,
                            compiledJson.toByteArray(StandardCharsets.UTF_8),
                        ).start()
                    } else {
                        // Dedicated ephemeral fallback file read and immediately unlinked by narabox-root.
                        reloadFallback.writeTextAtomically(compiledJson, ownerOnly = true)
                        wroteFallbackFile = true
                    }
                    currentState to launchGeneration.get()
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
                        throw DaemonGoneException("Root TUN daemon exited during reload")
                    }
                    operationMutex.withLock {
                        if (!stopping.get() && launchGeneration.get() == generation && stateFile().exists()) {
                            writeRuntimeMeta(extractRuntimeMetaFromJson(compiledJson))
                        }
                    }
                    Result.success(Unit)
                } catch (e: TimeoutCancellationException) {
                    withContext(NonCancellable) {
                        reloadFifoDelivery?.abortAndCleanup()
                        if (wroteFallbackFile) runCatching { reloadFallback.delete() }
                        operationMutex.withLock {
                            if (!rpcSucceeded && !stopping.get() && launchGeneration.get() == generation && stateFile().exists()) {
                                restoreBlockIpv6Flag(previousBlockFlag)
                            }
                        }
                    }
                    Result.failure(IllegalStateException("Timed out waiting for Root TUN reload", e))
                } catch (t: Throwable) {
                    // Daemon rolls back in memory to lastGoodConfig + lastGoodBlockIPv6Data; restore
                    // disk flag file to match and remove any ephemeral fallback file.
                    withContext(NonCancellable) {
                        reloadFifoDelivery?.abortAndCleanup()
                        if (wroteFallbackFile) runCatching { reloadFallback.delete() }
                        operationMutex.withLock {
                            if (!rpcSucceeded && !stopping.get() && launchGeneration.get() == generation && stateFile().exists()) {
                                restoreBlockIpv6Flag(previousBlockFlag)
                            }
                        }
                    }
                    throw t
                } finally {
                    reloadFifoDelivery?.abortAndCleanup()
                    if (wroteFallbackFile) runCatching { reloadFallback.delete() }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Result.failure(e)
            }
        }
    }

    private fun restoreBlockIpv6Flag(previousBlockFlag: String?) {
        val file = blockIpv6FlagFile()
        if (previousBlockFlag != null) {
            runCatching { file.writeTextAtomically(previousBlockFlag, ownerOnly = true) }
        } else {
            runCatching { file.delete() }
        }
    }

    private suspend fun callCancellableReload() = suspendCancellableCoroutine<Unit> { cont ->
        val client = checkNotNull(newStandaloneCommandClient())
        cont.invokeOnCancellation {
            // Closing the underlying gRPC connection cancels Go's c.ctx and unblocks JNI serviceReload().
            runCatching { client.disconnect() }
        }
        try {
            rpcExecutor.execute {
                try {
                    client.use { it.serviceReload() }
                    if (cont.isActive) cont.resume(Unit)
                } catch (t: Throwable) {
                    if (cont.isActive) cont.resumeWithException(t)
                }
            }
        } catch (e: RejectedExecutionException) {
            runCatching { client.disconnect() }
            if (cont.isActive) cont.resumeWithException(e)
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
        reloadFifoPath: String? = null,
        fallbackConfigPath: String? = null,
        tcpMss: Int = -1,
    ): String = buildString {
        append("nohup ")
        append(shellQuote(binPath))
        append(" narabox-root")
        append(" --config-file ").append(shellQuote(configPath))
        if (!reloadFifoPath.isNullOrBlank()) {
            append(" --reload-fifo ").append(shellQuote(reloadFifoPath))
        }
        if (!fallbackConfigPath.isNullOrBlank()) {
            append(" --fallback-config-file ").append(shellQuote(fallbackConfigPath))
        }
        append(" --base-dir ").append(shellQuote(baseDirPath))
        append(" --working-dir ").append(shellQuote(workingDirPath))
        append(" --temp-dir ").append(shellQuote(tempDirPath))
        append(" --uid ").append(uid)
        append(" --gid ").append(gid)
        append(" --pid-file ").append(shellQuote(pidPath))
        append(" --stderr-log ").append(shellQuote(logPath))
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
        // Clamp the daemon's own TCP MSS (owner UID 0 + connmark scoped) to recover from paths
        // whose MTU is far below the local link (e.g. 1240 bytes) while kernels ship tcp_mtu_probing=0.
        if (tcpMss in 0..1460) {
            append(" --tcp-mss ").append(tcpMss)
        }
        // Let narabox-root open --stderr-log itself with O_APPEND|O_NOFOLLOW|O_NONBLOCK so the
        // launching root shell never performs a symlink-following `>>` redirect in app storage.
        append(" >/dev/null 2>&1 </dev/null & echo $!")
    }

    internal fun buildVerifiedSignalScript(pid: Int, expectedTicks: Long, signal: String): String = """
        (
          IFS= read -r stat_line < /proc/$pid/stat 2>/dev/null || exit 0
          rest=${'$'}{stat_line##*) }
          set -f
          set -- ${'$'}rest
          set +f
          [ "${'$'}1" != "Z" ] && [ "${'$'}{20}" = "$expectedTicks" ] && kill -$signal $pid 2>/dev/null || true
        )
    """.trimIndent()

    /**
     * Single-shell stop script: verifies non-zombie state and starttime ticks (when expectedTicks > 0)
     * before sending SIGTERM and before escalating to SIGKILL, avoiding PID-reuse TOCTOU and replacing
     * up to ~120 per-100ms Java->su round-trips with one root shell invocation (using POSIX sh
     * builtin `read` to avoid forking `cat` on every poll iteration). Wrapped in a POSIX subshell
     * `(...)` so `exit` never terminates libsu's persistent `su` shell process.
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
            (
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
                if is_target_alive; then
                  echo STILL_ALIVE
                else
                  echo KILLED
                fi
              else
                echo EXITED_CLEAN
              fi
            )
        """.trimIndent()
    }

    internal data class ConfiguredTunRoutingSpec(
        val tables: Set<Int> = emptySet(),
        val ruleIndexes: Set<Int> = emptySet(),
        val fallbackRuleIndexes: Set<Int> = emptySet(),
    )

    internal fun extractConfiguredTunRoutingSpec(cfg: File): ConfiguredTunRoutingSpec {
        if (!cfg.exists()) return ConfiguredTunRoutingSpec()
        return runCatching {
            extractConfiguredTunRoutingSpecFromText(cfg.readText())
        }.getOrDefault(ConfiguredTunRoutingSpec())
    }

    internal fun extractConfiguredTunRoutingSpecFromText(rawText: String): ConfiguredTunRoutingSpec = runCatching {
        val obj = YamlJsonCodec.parseConfigToJsonObject(rawText)
        val inbounds = obj["inbounds"] as? JsonArray ?: return@runCatching ConfiguredTunRoutingSpec()
        val tables = LinkedHashSet<Int>()
        val ruleIndexes = LinkedHashSet<Int>()
        val fallbackRuleIndexes = LinkedHashSet<Int>()
        for (elem in inbounds) {
            val inb = elem as? JsonObject ?: continue
            if ((inb["type"] as? JsonPrimitive)?.contentOrNull != "tun") continue
            (inb["iproute2_table_index"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
                ?.takeIf { it > 0 && it != 2022 }
                ?.let(tables::add)
            (inb["iproute2_rule_index"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
                ?.takeIf { it > 0 && it != 9000 }
                ?.let(ruleIndexes::add)
            (inb["iproute2_auto_redirect_fallback_rule_index"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
                ?.takeIf { it > 0 && it != 32768 }
                ?.let(fallbackRuleIndexes::add)
        }
        ConfiguredTunRoutingSpec(
            tables = tables.toSet(),
            ruleIndexes = ruleIndexes.toSet(),
            fallbackRuleIndexes = fallbackRuleIndexes.toSet(),
        )
    }.getOrDefault(ConfiguredTunRoutingSpec())

    internal fun extractConfiguredTunRouting(cfg: File): Pair<Set<Int>, Set<Int>> {
        val spec = extractConfiguredTunRoutingSpec(cfg)
        return spec.tables to spec.ruleIndexes
    }

    internal fun extractConfiguredTunRoutingFromText(rawText: String): Pair<Set<Int>, Set<Int>> {
        val spec = extractConfiguredTunRoutingSpecFromText(rawText)
        return spec.tables to spec.ruleIndexes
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
        val cfgRouting = extractConfiguredTunRoutingSpec(configFile())
        val meta = readRuntimeMeta()
        val extraTables = cfgRouting.tables + meta.extraTables + parseSharedDirtyTables(sharedDirtyFile())
        val extraRuleIndexes = cfgRouting.ruleIndexes + meta.extraRuleIndexes + parseSharedDirtyRuleIndexes(sharedDirtyFile())
        val extraFallbackRuleIndexes =
            cfgRouting.fallbackRuleIndexes + meta.extraFallbackRuleIndexes + parseSharedDirtyFallbackRuleIndexes(sharedDirtyFile())
        var target: DaemonState? = null
        var exitedCleanlyOnTerm = false
        var processConfirmedStopped = true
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
                processConfirmedStopped = stopRes.isSuccess &&
                    (outcome == "EXITED_CLEAN" || outcome == "KILLED" || outcome == "NOT_RUNNING")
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
            if (needsResidualCleanup && processConfirmedStopped) {
                sharedCleanupSucceeded = runCatching {
                    runResidualCleanupShell(
                        includeSharedSingTun = true,
                        extraRouteTables = extraTables,
                        extraRuleIndexes = extraRuleIndexes,
                        extraFallbackRuleIndexes = extraFallbackRuleIndexes,
                    )
                }.getOrDefault(false)
            }
        } finally {
            if (processConfirmedStopped) {
                stateFile().delete()
                pidFile().delete()
                commandSockFile().delete()
                commandSockTmpFile().delete()
                cachedLocalHttpProxy = null
                cachedLocalSocksProxy = null
                metaFile().delete()
                blockIpv6FlagFile().delete()
            } else {
                Log.w("RootDaemonController", "Root daemon stop was not confirmed; retaining state/pid/meta files for retry")
            }
            configFile().delete()
            startupFifoFile().delete()
            reloadFifoFile().delete()
            reloadFallbackFile().delete()
            if (sharedCleanupSucceeded && processConfirmedStopped) {
                sharedDirtyFile().delete()
                dnsDirtyFile().delete()
            } else if (needsResidualCleanup || !processConfirmedStopped) {
                runCatching {
                    sharedDirtyFile().writeTextAtomically(
                        formatSharedDirtyMarker(extraTables, extraRuleIndexes, extraFallbackRuleIndexes),
                    )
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
        extraFallbackRuleIndexes: Set<Int> = emptySet(),
    ): Boolean {
        val script = buildResidualCleanupScript(
            rulesFilePath = dnsRulesFile().absolutePath,
            legacyRulesFilePath = File(filesDir(), DNS_RULES_FILE_NAME).absolutePath,
            legacyPrioFilePath = File(filesDir(), "root-tun-dns.prio").absolutePath,
            includeSharedSingTun = includeSharedSingTun,
            extraRouteTables = extraRouteTables,
            extraRuleIndexes = extraRuleIndexes,
            extraFallbackRuleIndexes = extraFallbackRuleIndexes,
        )
        val res = LibsuConfig.job(script).exec()
        if (!res.isSuccess) {
            val diag = DiagnosticRedaction.sanitizeRootOutput((res.err + res.out).takeLast(8).joinToString(" | "))
            Log.w("RootDaemonController", "residual cleanup shell failed (shared=$includeSharedSingTun, code=${res.code}): $diag")
        }
        return res.isSuccess
    }

    internal fun buildResidualCleanupScript(
        rulesFilePath: String,
        legacyRulesFilePath: String,
        legacyPrioFilePath: String,
        includeSharedSingTun: Boolean = true,
        extraRouteTables: Set<Int> = emptySet(),
        extraRuleIndexes: Set<Int> = emptySet(),
        extraFallbackRuleIndexes: Set<Int> = emptySet(),
    ): String {
        val rulesPath = shellQuote(rulesFilePath)
        val rulesTmpPath = shellQuote("$rulesFilePath.tmp")
        val legacyRulesPath = shellQuote(legacyRulesFilePath)
        val legacyRulesTmpPath = shellQuote("$legacyRulesFilePath.tmp")
        val legacyPrioPath = shellQuote(legacyPrioFilePath)
        val tablesToClean = (setOf(2022) + extraRouteTables.filter { it > 0 }).sorted()
        val ruleIndexesToClean = (setOf(9000) + extraRuleIndexes.filter { it > 0 }).sorted()
        val fallbackRuleIndexesToClean = (setOf(32768) + extraFallbackRuleIndexes.filter { it > 0 }).sorted()
        val sharedCleanScript = if (includeSharedSingTun) {
            val tableLoops = tablesToClean.joinToString("\n") { table ->
                """
            i=0
            while [ "${'$'}i" -lt 1024 ] && ip rule del table $table >/dev/null 2>&1; do i=${'$'}((i + 1)); done
            [ "${'$'}i" -ge 1024 ] && clean_rc=1
            ip route flush table $table >/dev/null 2>&1 || true
            i=0
            while [ "${'$'}i" -lt 1024 ] && ip -6 rule del table $table >/dev/null 2>&1; do i=${'$'}((i + 1)); done
            [ "${'$'}i" -ge 1024 ] && clean_rc=1
            ip -6 route flush table $table >/dev/null 2>&1 || true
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
            val fallbackLoops = fallbackRuleIndexesToClean.joinToString("\n") { fbPrio ->
                """
            clean_fallback_prio "" $fbPrio
            clean_fallback_prio -6 $fbPrio
                """.trimIndent()
            }
            """
            clean_singtun_iptables "${'$'}IPT"
            clean_singtun_iptables "${'$'}IP6T"

            $tableLoops
            $ruleIndexLoops
            $fallbackLoops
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
            (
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

            clean_fallback_prio() {
              fam="${'$'}1"; fb_prio="${'$'}2"
              if [ -n "${'$'}fam" ]; then
                rule_out=${'$'}(ip "${'$'}fam" rule show 2>/dev/null || true)
              else
                rule_out=${'$'}(ip rule show 2>/dev/null || true)
              fi
              while IFS= read -r line; do
                case "${'$'}line" in
                  "${'$'}fb_prio":*fwmark*lookup*)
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
                            i=0
                            if [ -n "${'$'}fam" ]; then
                              while [ "${'$'}i" -lt 64 ] && ip "${'$'}fam" rule del prio "${'$'}fb_prio" table "${'$'}tok" >/dev/null 2>&1; do i=${'$'}((i + 1)); done
                              ip "${'$'}fam" route flush table "${'$'}tok" >/dev/null 2>&1 || true
                            else
                              while [ "${'$'}i" -lt 64 ] && ip rule del prio "${'$'}fb_prio" table "${'$'}tok" >/dev/null 2>&1; do i=${'$'}((i + 1)); done
                              ip route flush table "${'$'}tok" >/dev/null 2>&1 || true
                            fi
                            [ "${'$'}i" -ge 64 ] && clean_rc=1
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
              case "${'$'}ch" in
                narabox-mss-out|narabox-mss-in)
                  i=0
                  while [ "${'$'}i" -lt 32 ]; do
                    ipt_exec "${'$'}bin" -t "${'$'}tbl" -D "${'$'}hk" -p tcp --tcp-flags SYN,RST SYN -j "${'$'}ch" >/dev/null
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
                  ;;
              esac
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
            clean_chain "${'$'}IPT" mangle POSTROUTING narabox-dns-v4guard
            clean_chain "${'$'}IP6T" nat OUTPUT narabox-dns-out
            clean_chain "${'$'}IP6T" mangle OUTPUT narabox-dns-mark
            clean_chain "${'$'}IP6T" filter OUTPUT narabox-dns-v6blk
            clean_chain "${'$'}IP6T" mangle POSTROUTING narabox-dns-v6guard
            clean_chain "${'$'}IP6T" filter OUTPUT narabox-v6-blk
            clean_chain "${'$'}IP6T" filter FORWARD narabox-v6-blk-fwd
            clean_chain "${'$'}IPT" mangle OUTPUT narabox-mss-out
            clean_chain "${'$'}IPT" mangle PREROUTING narabox-mss-in
            clean_chain "${'$'}IP6T" mangle OUTPUT narabox-mss-out
            clean_chain "${'$'}IP6T" mangle PREROUTING narabox-mss-in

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
                      if ! restore_apply "${'$'}restore_bin" "${'$'}tbl" "${'$'}line"; then
                        set -f
                        set -- ${'$'}line
                        set +f
                        ipt_exec "${'$'}bin" -t "${'$'}tbl" "${'$'}@" >/dev/null
                        rc=${'$'}?
                        [ "${'$'}rc" -eq 4 ] && clean_rc=1
                      fi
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
              if [ ! -L "${'$'}RF" ] && [ -f "${'$'}RF" ] && [ -r "${'$'}RF" ]; then
                rf_clean=1
                while read -r fam a1 a2 a3 a4; do
                  case "${'$'}a1" in
                    ''|*[!0-9]*) continue ;;
                  esac
                  case "${'$'}fam" in
                    inet6|inet|inet6_mark|inet_mark|inet6_goto|inet_goto)
                      case "${'$'}a2" in
                        ''|*[!0-9]*) continue ;;
                      esac
                      ;;
                  esac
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
            )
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
                    "( mkdir -p /data/adb/service.d && { printf '%s\\n' ${shellQuote(script)} > ${shellQuote(tmpPath)} && chmod 755 ${shellQuote(tmpPath)} && mv -f ${shellQuote(tmpPath)} ${shellQuote(BOOT_SCRIPT_PATH)}; } || { rm -f ${shellQuote(tmpPath)}; exit 1; } )",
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
