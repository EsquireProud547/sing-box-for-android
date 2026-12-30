package io.nekohasekai.sfa.bg

import io.nekohasekai.libbox.newStandaloneCommandClient
import io.nekohasekai.sfa.Application
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Serializes mode transitions between Root TUN and VPN/NORMAL services so old daemons,
 * iptables routes, and command sockets are fully cleaned up before a new service starts.
 */
object ServiceTransitions {
    internal const val STOP_EVERYTHING_TIMEOUT_MS = 40_000L
    private val transitionMutex = Mutex()
    private val probeThreadSeq = AtomicInteger(0)
    private val probeExecutor = ThreadPoolExecutor(
        0,
        4,
        15L,
        TimeUnit.SECONDS,
        SynchronousQueue(),
        ThreadFactory { r ->
            Thread(r, "narabox-probe-${probeThreadSeq.incrementAndGet()}").apply { isDaemon = true }
        },
        ThreadPoolExecutor.AbortPolicy(),
    )
    private val _isSwitchingMode = MutableStateFlow(false)

    /** Global mode-switch guard shared across recompositions and navigation away from Settings. */
    val isSwitchingMode: StateFlow<Boolean> = _isSwitchingMode.asStateFlow()

    fun tryBeginModeSwitch(): Boolean = _isSwitchingMode.compareAndSet(expect = false, update = true)

    fun endModeSwitch() {
        _isSwitchingMode.value = false
    }

    /** Application-lived scope so UI navigation away from Settings cannot cancel a mode switch halfway. */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Live check across both Root TUN and VPN/NORMAL services, immune to stale Compose snapshots. */
    fun isAnyServiceActive(): Boolean = RootTunService.isActiveOrStarting() || BoxService.isActiveOrStarting()

    /** Live check for whether either Root TUN or VPN/NORMAL service is currently Started. */
    fun isAnyServiceStarted(): Boolean = RootTunService.isStarted() || BoxService.isStarted()

    /** Live check for whether either Root TUN or VPN/NORMAL service is currently Stopping. */
    fun isAnyServiceStopping(): Boolean = RootTunService.isStopping() || BoxService.isStopping()

    /** Waits only if a service is currently in Status.Stopping so rapid stop->start is not dropped. */
    suspend fun awaitStoppingFinished(timeoutMs: Long = 10_000L) {
        RootTunService.awaitStoppingFinished(timeoutMs)
        BoxService.awaitStoppingFinished(timeoutMs)
    }

    /**
     * Called before starting a non-Root (VPN / NORMAL) service. Avoids spawning a root shell
     * unless Root TUN state files actually exist on disk (no `su` prompt for VPN-only users).
     * Returns true when any leftover Root TUN state was cleaned up before timeout.
     */
    suspend fun prepareNonRootStart(): Boolean = transitionMutex.withLock {
        prepareNonRootStartLocked()
    }

    /**
     * Used by explicit UI mode switches. Returns true when prior services/daemons finished
     * tearing down cleanly before returning, or false if cleanup timed out.
     */
    suspend fun prepareForSwitch(wasRunning: Boolean): Boolean = transitionMutex.withLock {
        if (wasRunning || RootDaemonController.hasLeftoverState()) {
            withTimeoutOrNull(STOP_EVERYTHING_TIMEOUT_MS) {
                stopEverythingLocked()
                true
            } ?: false
        } else {
            prepareNonRootStartLocked()
        }
    }

    /** Stops all foreground services and root daemon and awaits completion. */
    suspend fun stopEverything(timeoutMs: Long = STOP_EVERYTHING_TIMEOUT_MS): Boolean = transitionMutex.withLock {
        withTimeoutOrNull(timeoutMs) {
            stopEverythingLocked()
            true
        } ?: false
    }

    /** Awaits BoxService (VPN/NORMAL) teardown and libbox CommandServer control plane closure. */
    suspend fun awaitLibboxStopped(timeoutMs: Long = 5_000L) {
        BoxService.awaitStopped(timeoutMs)
        awaitLibboxStoppedInternal(timeoutMs)
    }

    private suspend fun prepareNonRootStartLocked(): Boolean = if (RootDaemonController.hasLeftoverState()) {
        withTimeoutOrNull(STOP_EVERYTHING_TIMEOUT_MS) {
            stopEverythingLocked()
            true
        } ?: false
    } else {
        RootDaemonController.clearCommandSocketPathOverride()
        true
    }

    private suspend fun stopEverythingLocked() {
        // Broadcast stops BoxService (VPN/NORMAL) and RootTunService foreground services.
        BoxService.stop()
        // Wait for RootTunService.stopService() to finish updating startedByUser, releasing its
        // foreground notification, and stopping the daemon before proceeding (16s covers 9s SIGTERM
        // + 3s SIGKILL + residual cleanup so a lagging stopService() never clobbers a new start).
        RootTunService.awaitStopped(16_000L)
        // Wait for BoxService.stopService() tail cleanup (Settings.startedByUser = false, flush,
        // stopSelf, Status.Stopped) so switching to ROOT_TUN or restarting VPN cannot race with it.
        BoxService.awaitStopped(12_000L)
        // Ensure any orphaned root daemon (e.g. if RootTunService was not running) is stopped
        // and cleaned up synchronously. Serialized by RootDaemonController's operationMutex.
        RootDaemonController.stop()
        // If RootTunService was still finishing its post-stop Main-thread tail, wait briefly.
        RootTunService.awaitStopped(2_000L)
        // Await libbox CommandServer control socket closure so old daemon cannot answer reloads.
        awaitLibboxStoppedInternal(5_000L)
    }

    private suspend fun awaitLibboxStoppedInternal(timeoutMs: Long) {
        // Ensure libbox basePath is initialized on cold starts before dialing <filesDir>/command.sock.
        runCatching { Application.application.setupLibbox() }
        // Always probe libbox's default <filesDir>/command.sock, never a leftover root-tun override.
        RootDaemonController.clearCommandSocketPathOverride()
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val alive = withContext(Dispatchers.IO) {
                // A timed-out probe means the command server is still busy, not stopped:
                // treat it as alive and keep probing until the overall deadline.
                withTimeoutOrNull(1_000L) {
                    try {
                        probeCommandServerAlive()
                        true
                    } catch (e: CancellationException) {
                        // Must propagate TimeoutCancellationException so withTimeoutOrNull returns
                        // null -> treated as alive (still busy), not stopped.
                        throw e
                    } catch (_: RejectedExecutionException) {
                        // Bounded probe pool saturated by hung probes means server is still busy.
                        true
                    } catch (_: Throwable) {
                        false
                    }
                } ?: true
            }
            if (!alive) return
            delay(200L)
        }
    }

    private suspend fun probeCommandServerAlive() = suspendCancellableCoroutine<Unit> { cont ->
        val client = checkNotNull(newStandaloneCommandClient())
        cont.invokeOnCancellation {
            runCatching { client.disconnect() }
        }
        try {
            probeExecutor.execute {
                try {
                    client.use { it.getStartedAt() }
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
}
