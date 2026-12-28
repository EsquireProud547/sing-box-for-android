package io.nekohasekai.sfa.bg

import com.topjohnwu.superuser.CallbackList
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

internal fun posixShellQuote(raw: String): String = "'" + raw.replace("'", "'\"'\"'") + "'"

/**
 * Wraps a shell command so its first stdout line emits the spawned shell PID behind a unique
 * marker before `exec sh -c <quoted>` replaces the wrapper shell in-place with the target
 * subshell at the exact same PID. This works for both simple binaries and compound/background
 * scripts while allowing cancellation to terminate the exact child PID.
 */
internal class StreamingRootCommand private constructor(
    val shellCommand: String,
    private val marker: String,
) {
    fun extractPidOrNull(line: String): Long? {
        if (!line.startsWith(marker)) return null
        return line.substring(marker.length).trim().toLongOrNull()?.takeIf { it > 0L }
    }

    companion object {
        fun create(
            command: String,
            marker: String = "__narabox_stream_pid_${UUID.randomUUID()}__:",
        ): StreamingRootCommand {
            require(marker.isNotEmpty() && '\n' !in marker && '\r' !in marker)
            val payload = "printf '%s%s\\n' ${posixShellQuote(marker)} \"\$\$\"; exec sh -c ${posixShellQuote(command)}"
            return StreamingRootCommand(
                shellCommand = "sh -c ${posixShellQuote(payload)}",
                marker = marker,
            )
        }
    }
}

/**
 * Lock-free cancellation guard for streaming root shell commands:
 * - If [cancel] arrives after [publishProcessId], [terminateProcess] runs immediately.
 * - If [cancel] arrives before [publishProcessId], [publishProcessId] sees [CANCELLED] and
 *   terminates the process as soon as the marker line arrives.
 */
internal class StreamingProcessLifetime(
    private val terminateProcess: (Long) -> Unit,
) {
    private val state = AtomicLong(UNAVAILABLE)

    fun publishProcessId(pid: Long) {
        require(pid > 0L)
        if (!state.compareAndSet(UNAVAILABLE, pid) && state.get() == CANCELLED) {
            terminateProcess(pid)
        }
    }

    fun cancel() {
        val pid = state.getAndSet(CANCELLED)
        if (pid > 0L) {
            terminateProcess(pid)
        }
    }

    fun currentPidOrNull(): Long? = state.get().takeIf { it > 0L }

    private companion object {
        const val CANCELLED = -1L
        const val UNAVAILABLE = 0L
    }
}

internal data class StreamingRootResult(
    val code: Int,
    val isSuccess: Boolean,
    val out: List<String>,
    val err: List<String>,
)

/**
 * Executes a shell command on a dedicated libsu root shell with streaming stdout capture and
 * guaranteed child-PID termination via the shared main shell if the calling coroutine is cancelled
 * (avoiding main-shell queue deadlock while the streaming command is active).
 */
internal suspend fun runCancellableRootCommand(
    command: String,
    onLine: ((String) -> Unit)? = null,
): StreamingRootResult {
    LibsuConfig.ensure()
    val wrapped = StreamingRootCommand.create(command)
    val dedicatedShell = runCatching {
        Shell.Builder.create()
            .setFlags(Shell.FLAG_MOUNT_MASTER)
            .setTimeout(10)
            .build()
    }.getOrNull()

    val lifetime = StreamingProcessLifetime { pid ->
        Shell.EXECUTOR.execute {
            runCatching {
                LibsuConfig.job("kill -TERM $pid 2>/dev/null || true").exec()
            }
            if (dedicatedShell != null) {
                runCatching { dedicatedShell.close() }
            }
        }
    }

    return suspendCancellableCoroutine { cont ->
        val outLines = mutableListOf<String>()
        val errLines = mutableListOf<String>()

        val stdoutCallback = object : CallbackList<String>(null) {
            override fun onAddElement(line: String?) {
                if (line == null) return
                val pid = wrapped.extractPidOrNull(line)
                if (pid != null) {
                    lifetime.publishProcessId(pid)
                    return
                }
                synchronized(outLines) {
                    outLines.add(line)
                }
                onLine?.invoke(line)
            }
        }

        val stderrCallback = object : CallbackList<String>(null) {
            override fun onAddElement(line: String?) {
                if (line == null) return
                synchronized(errLines) {
                    errLines.add(line)
                }
            }
        }

        cont.invokeOnCancellation {
            lifetime.cancel()
            if (dedicatedShell != null && lifetime.currentPidOrNull() == null) {
                Shell.EXECUTOR.execute {
                    runCatching { dedicatedShell.close() }
                }
            }
        }

        if (!cont.isActive) {
            if (dedicatedShell != null) {
                Shell.EXECUTOR.execute {
                    runCatching { dedicatedShell.close() }
                }
            }
            return@suspendCancellableCoroutine
        }

        val job = if (dedicatedShell != null) {
            dedicatedShell.newJob().add(wrapped.shellCommand)
        } else {
            LibsuConfig.job(wrapped.shellCommand)
        }
        job.to(stdoutCallback, stderrCallback).submit { result ->
            if (dedicatedShell != null) {
                runCatching { dedicatedShell.close() }
            }
            if (cont.isActive) {
                val outCopy = synchronized(outLines) { outLines.toList() }
                val errCopy = synchronized(errLines) { errLines.toList() }
                cont.resume(
                    StreamingRootResult(
                        code = result.code,
                        isSuccess = result.isSuccess,
                        out = outCopy,
                        err = errCopy,
                    ),
                )
            }
        }
    }
}
