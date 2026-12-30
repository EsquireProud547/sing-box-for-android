package io.nekohasekai.sfa.bg

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.lifecycle.MutableLiveData
import io.nekohasekai.libbox.checkConfig
import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.R
import io.nekohasekai.sfa.constant.Action
import io.nekohasekai.sfa.constant.Alert
import io.nekohasekai.sfa.constant.ServiceMode
import io.nekohasekai.sfa.constant.Status
import io.nekohasekai.sfa.database.OverrideManager
import io.nekohasekai.sfa.database.ProfileManager
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.override.ConfigCompiler
import io.nekohasekai.sfa.override.OverrideEntry
import io.nekohasekai.sfa.override.RuntimeConfigHelper
import io.nekohasekai.sfa.utils.DiagnosticRedaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class RootTunService : Service() {
    companion object {
        private const val TAG = "RootTunService"
        private const val ON_DESTROY_STOP_TIMEOUT_MS = 15_000L
        private const val DAEMON_WATCHDOG_INTERVAL_MS = 5_000L
        private const val DAEMON_WATCHDOG_RETRY_DELAY_MS = 300L

        private val activeServiceStatus = MutableStateFlow(Status.Stopped)

        fun isActiveOrStarting(): Boolean = activeServiceStatus.value == Status.Started || activeServiceStatus.value == Status.Starting

        fun isStarted(): Boolean = activeServiceStatus.value == Status.Started

        fun isStopping(): Boolean = activeServiceStatus.value == Status.Stopping

        /** Waits until any active RootTunService instance finishes stopping and reaches Stopped. */
        suspend fun awaitStopped(timeoutMs: Long = 10_000L) {
            if (activeServiceStatus.value == Status.Stopped) return
            withTimeoutOrNull(timeoutMs) {
                activeServiceStatus.first { it == Status.Stopped }
            }
        }

        /** Waits only while RootTunService is in Status.Stopping so rapid restart intents are not dropped. */
        suspend fun awaitStoppingFinished(timeoutMs: Long = 10_000L) {
            if (activeServiceStatus.value != Status.Stopping) return
            withTimeoutOrNull(timeoutMs) {
                activeServiceStatus.first { it != Status.Stopping }
            }
        }
    }

    private val status = MutableLiveData(Status.Stopped)
    private val binder = ServiceBinder(status)
    private val notification = ServiceNotification(status, this)
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lifecycleMutex = Mutex()
    private val idleModeLock = Any()

    @Volatile
    private var startJob: Job? = null

    private val pendingReloads = AtomicInteger(0)
    private val reloadQueued = AtomicBoolean(false)
    private val idleModeUpdates = Channel<Boolean>(Channel.CONFLATED)

    @Volatile
    private var idleModeJob: Job? = null

    @Volatile
    private var daemonWatchdogJob: Job? = null

    @Volatile
    private var stoppedIntentionally = false

    @Volatile
    private var startedBySelf = false

    @Volatile
    private var activeLaunchGeneration = 0L
    private val serviceSessionSeq = AtomicLong(0L)
    private val failureDeduplicator = RootFailureDeduplicator()
    private val stopInProgress = AtomicBoolean(false)
    private var receiverRegistered = false
    private var lastProfileName = ""

    private fun setServiceStatus(newStatus: Status) {
        status.value = newStatus
        activeServiceStatus.value = newStatus
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Action.SERVICE_CLOSE -> {
                    if (!intent.getBooleanExtra(Action.EXTRA_SKIP_ROOT, false)) stopService()
                }
                Action.SERVICE_RELOAD -> reloadService()
                PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && status.value == Status.Started) {
                        ensureIdleModeConsumer()
                        idleModeUpdates.trySend(Application.powerManager.isDeviceIdleMode)
                    }
                }
            }
        }
    }

    private fun ensureIdleModeConsumer() {
        synchronized(idleModeLock) {
            if (idleModeJob?.isActive == true) return
            idleModeJob = serviceScope.launch {
                for (idle in idleModeUpdates) {
                    try {
                        if (status.value == Status.Started && !stoppedIntentionally) {
                            RootDaemonController.setDeviceIdle(idle)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        Log.w(TAG, "idle mode transition (idle=$idle) failed: ${e.message}")
                    }
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val currentStatus = status.value
        if (currentStatus != Status.Stopped) {
            // Always satisfy Android's startForegroundService() contract even if the service is
            // Stopping (after stopService called notification.close()) or Started via onBind().
            val textRes = when (currentStatus) {
                Status.Stopping -> R.string.status_stopping
                Status.Started -> R.string.status_started
                else -> R.string.status_starting
            }
            notification.show(lastProfileName, textRes)
            if (currentStatus == Status.Started) {
                startedBySelf = true
                stoppedIntentionally = false
                serviceScope.launch {
                    notification.start()
                }
            }
            return START_NOT_STICKY
        }
        // Reset on every start: a bound Service instance stays alive after stopSelf().
        val sessionId = serviceSessionSeq.incrementAndGet()
        failureDeduplicator.resetSession(sessionId)
        stoppedIntentionally = false
        startedBySelf = true
        setServiceStatus(Status.Starting)
        notification.show(lastProfileName, R.string.status_starting)
        registerReceiversIfNeeded()

        startJob = serviceScope.launch {
            try {
                // Ensure DataStore & libbox are initialized on cold start (e.g. Magisk boot script).
                Settings.dataStore.initialize()
                Application.application.setupLibbox()
                lifecycleMutex.withLock {
                    if (!isActive || status.value != Status.Starting || serviceSessionSeq.get() != sessionId) return@withLock
                    // Keep DataStore mode flags aligned even when launched directly (e.g. boot script),
                    // so ServiceConnection, BoxService.reload(), and UI target RootTunService.
                    Settings.runMode = ServiceMode.ROOT_TUN
                    Settings.serviceMode = ServiceMode.ROOT_TUN
                    Settings.startedByUser = true
                    startInternal(sessionId)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                DiagnosticRedaction.logError(TAG, "root tun start failed", e)
                if (currentCoroutineContext().isActive && status.value == Status.Starting && serviceSessionSeq.get() == sessionId) {
                    runCatching { stopAndAlert(Alert.StartService, DiagnosticRedaction.formatThrowable(e), sessionId) }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent): IBinder {
        registerReceiversIfNeeded()
        if (status.value == Status.Stopped) {
            serviceScope.launch {
                // Ensure DataStore & libbox are initialized on cold process recovery before
                // probing the root daemon or connecting the notification command client.
                Settings.dataStore.initialize()
                Application.application.setupLibbox()
                lifecycleMutex.withLock {
                    if (status.value != Status.Stopped) return@withLock
                    if (!RootDaemonController.probeRunning()) return@withLock
                    val profileName = Settings.selectedProfile
                        .takeIf { it != -1L }
                        ?.let { runCatching { ProfileManager.get(it)?.name }.getOrNull() }
                        .orEmpty()
                    val transitioned = withContext(Dispatchers.Main) {
                        if (status.value != Status.Stopped) {
                            false
                        } else {
                            serviceSessionSeq.incrementAndGet()
                            lastProfileName = profileName
                            activeLaunchGeneration = RootDaemonController.currentGeneration()
                            setServiceStatus(Status.Started)
                            // Best-effort foreground notification restore (may throw on API 31+ if app is backgrounded).
                            runCatching { notification.show(lastProfileName, R.string.status_started) }
                            true
                        }
                    }
                    if (transitioned) {
                        // Promote bound-only recovery to a started foreground service so unbinding UI
                        // does not destroy RootTunService and let Android kill the app process (which
                        // would trigger Go's 30s App-UID watchdog and drop connectivity).
                        runCatching {
                            ContextCompat.startForegroundService(
                                this@RootTunService,
                                Intent(this@RootTunService, RootTunService::class.java),
                            )
                        }
                        ensureIdleModeConsumer()
                        startDaemonWatchdog(serviceSessionSeq.get())
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && Application.powerManager.isDeviceIdleMode) {
                            idleModeUpdates.trySend(true)
                        }
                        runCatching { notification.start() }
                    }
                }
            }
        }
        return binder
    }

    override fun onDestroy() {
        if (receiverRegistered) {
            runCatching { unregisterReceiver(receiver) }
            receiverRegistered = false
        }
        val expectedGen = activeLaunchGeneration.takeIf { it > 0L }
        val shouldSpawnDestroyStop = startedBySelf && !stoppedIntentionally && !stopInProgress.get() && expectedGen != null
        val destroySessionSeq = serviceSessionSeq.get()
        if (shouldSpawnDestroyStop) {
            activeServiceStatus.value = Status.Stopping
            // Service is being torn down by the system without stopService(): do not leak
            // the root TUN daemon and its global DNS rules. Run the blocking stop off the main
            // thread (Thread.sleep + libsu cleanup can take seconds; blocking onDestroy risks ANR).
            // Only run when this Service instance actually started the daemon; a bound-only
            // Stopped service (e.g. during ROOT_TUN -> VPN switch) must never trigger su cleanup.
            // Pass expectedGeneration so a lagging onDestroy thread cannot kill a newly started daemon.
            // The daemon's own App-UID watchdog is a second safety net if this is interrupted.
            Thread({
                try {
                    runBlocking(Dispatchers.IO) {
                        withTimeoutOrNull(ON_DESTROY_STOP_TIMEOUT_MS) {
                            runCatching { RootDaemonController.stop(expectedGeneration = expectedGen) }
                        }
                    }
                } finally {
                    if (serviceSessionSeq.get() == destroySessionSeq && activeServiceStatus.value == Status.Stopping) {
                        activeServiceStatus.value = Status.Stopped
                    }
                }
            }, "root-tun-stop").start()
        }
        startedBySelf = false
        activeLaunchGeneration = 0L
        // If stopService() or onDestroy() async teardown is still finishing RootDaemonController.stop(),
        // keep activeServiceStatus in Status.Stopping so awaitStopped() waits for actual daemon teardown.
        if (!stopInProgress.get() && !shouldSpawnDestroyStop) {
            activeServiceStatus.value = Status.Stopped
        }
        runCatching { notification.close() }
        idleModeUpdates.close()
        serviceScope.cancel()
        binder.close()
        super.onDestroy()
    }

    private fun registerReceiversIfNeeded() {
        if (receiverRegistered) return
        ContextCompat.registerReceiver(
            this,
            receiver,
            IntentFilter().apply {
                addAction(Action.SERVICE_CLOSE)
                addAction(Action.SERVICE_RELOAD)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
                }
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        receiverRegistered = true
    }

    private suspend fun compileActiveProfile(): Result<Pair<String, String>> = try {
        val selectedId = Settings.selectedProfile
        if (selectedId == -1L) error(getString(R.string.error_empty_configuration))
        val profile = ProfileManager.get(selectedId) ?: error(getString(R.string.error_empty_configuration))
        val raw = File(profile.typed.path).readText()
        if (raw.isBlank()) error(getString(R.string.error_empty_configuration))

        val overrides = OverrideManager.listEnabledForProfile(profile.id).map { item ->
            OverrideEntry(item, OverrideManager.readContent(item))
        }
        val perAppMode = Settings.getEffectivePerAppProxyMode()
        val resolvedUids = if (Settings.perAppProxyEnabled) {
            RootPackageResolver.resolveUidsForStart(Settings.getEffectivePerAppProxyList(), perAppMode)
        } else {
            emptyList()
        }
        val tunParams = RuntimeConfigHelper.buildRuntimeTunParams(
            runMode = ServiceMode.ROOT_TUN,
            packageName = packageName,
            myUid = Process.myUid(),
            resolvedUids = resolvedUids,
            includeVpnPerAppAndAutoRedirect = false,
            ensureTunInbound = false,
            ensureLocalProxyInbound = RuntimeConfigHelper.shouldEnsureRootLocalProxy(),
        )
        val compiled = ConfigCompiler.compile(
            rawConfig = raw,
            overrides = overrides,
            tunParams = tunParams,
            disableAllOverrides = Settings.disableAllOverrides,
            prettyPrint = false,
            validator = { checkConfig(it) },
        )
        if (compiled.error != null) {
            error(compiled.error)
        }
        Result.success(profile.name to compiled.compiledJson)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Result.failure(e)
    }

    private suspend fun startInternal(sessionId: Long) {
        val startingProfileId = Settings.selectedProfile
        val compileResult = compileActiveProfile()
        val (profileName, compiledJson) = compileResult.getOrElse { err ->
            if (!currentCoroutineContext().isActive || status.value != Status.Starting || serviceSessionSeq.get() != sessionId) return
            stopAndAlert(Alert.CreateService, err.message, sessionId)
            return
        }
        if (!currentCoroutineContext().isActive || status.value != Status.Starting || serviceSessionSeq.get() != sessionId) return
        lastProfileName = profileName
        withContext(Dispatchers.Main) {
            notification.show(lastProfileName, R.string.status_starting)
        }

        // Ensure any Android VpnService / NORMAL libbox service is stopped before kernel TUN comes up.
        // Use the box-only broadcast so this service does not receive SERVICE_CLOSE and cancel its own start.
        BoxService.stopBoxOnly()
        ServiceTransitions.awaitLibboxStopped(10_000L)

        val startRes = RootDaemonController.start(
            compiledJson = compiledJson,
            onGenerationAssigned = { gen ->
                if (serviceSessionSeq.get() == sessionId) {
                    activeLaunchGeneration = gen
                }
            },
        )
        if (startRes.isFailure) {
            if (!currentCoroutineContext().isActive || status.value != Status.Starting || serviceSessionSeq.get() != sessionId) return
            stopAndAlert(Alert.StartService, startRes.exceptionOrNull()?.message, sessionId)
            return
        }
        val startedGen = RootDaemonController.currentGeneration().takeIf { it > 0L }
        if (!currentCoroutineContext().isActive || status.value != Status.Starting || serviceSessionSeq.get() != sessionId) {
            withContext(NonCancellable) {
                RootDaemonController.stop(expectedGeneration = startedGen)
            }
            return
        }

        val transitioned = withContext(Dispatchers.Main) {
            if (status.value != Status.Starting || stoppedIntentionally || serviceSessionSeq.get() != sessionId) {
                false
            } else {
                activeLaunchGeneration = startedGen ?: RootDaemonController.currentGeneration()
                setServiceStatus(Status.Started)
                notification.show(lastProfileName, R.string.status_started)
                true
            }
        }
        if (!transitioned) {
            withContext(NonCancellable) {
                RootDaemonController.stop(expectedGeneration = startedGen)
            }
            return
        }
        ensureIdleModeConsumer()
        startDaemonWatchdog(sessionId)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && Application.powerManager.isDeviceIdleMode) {
            idleModeUpdates.trySend(true)
        }
        notification.start()
        if (Settings.selectedProfile != startingProfileId && Settings.selectedProfile != -1L) {
            // User switched profiles while Root TUN startup was in flight; apply the new selection.
            reloadService()
        }
    }

    private fun reloadService() {
        if (status.value != Status.Started || stoppedIntentionally) return
        // Coalesce burst reload requests (e.g. toggling multiple settings quickly) so at most
        // one follow-up reload is queued behind an in-flight reload.
        if (!reloadQueued.compareAndSet(false, true)) return
        pendingReloads.incrementAndGet()
        serviceScope.launch {
            var clearedQueued = false
            try {
                lifecycleMutex.withLock {
                    reloadQueued.set(false)
                    clearedQueued = true
                    if (status.value != Status.Started || stoppedIntentionally) return@withLock
                    val compileResult = compileActiveProfile()
                    val (profileName, compiledJson) = compileResult.getOrElse { err ->
                        val safeMsg = DiagnosticRedaction.formatThrowable(err)
                        DiagnosticRedaction.logError(TAG, "Reload compile failed", err)
                        if (status.value == Status.Started && !stoppedIntentionally) {
                            binder.broadcast { it.onServiceAlert(Alert.CreateService.ordinal, safeMsg) }
                        }
                        return@withLock
                    }
                    lastProfileName = profileName
                    val reloadRes = RootDaemonController.reload(compiledJson)
                    if (status.value != Status.Started || stoppedIntentionally) return@withLock
                    if (reloadRes.isFailure) {
                        val err = reloadRes.exceptionOrNull()
                        val msg = err?.let { DiagnosticRedaction.formatThrowable(it) }
                        DiagnosticRedaction.logError(TAG, "Reload failed", err)
                        if (err is RootDaemonController.DaemonGoneException) {
                            // Daemon died (OOM/crash): tear down cleanly so Status.Started and
                            // residual iptables/DNS hijack rules are not left stranded.
                            stopAndAlert(Alert.StartService, msg, serviceSessionSeq.get())
                        } else {
                            binder.broadcast { it.onServiceAlert(Alert.StartService.ordinal, msg) }
                        }
                    } else {
                        withContext(Dispatchers.Main) {
                            if (status.value == Status.Started && !stoppedIntentionally) {
                                notification.show(lastProfileName, R.string.status_started)
                            }
                        }
                    }
                }
            } finally {
                if (!clearedQueued) {
                    reloadQueued.set(false)
                }
                pendingReloads.decrementAndGet()
            }
        }
    }

    private fun stopService() {
        if (status.value != Status.Started && status.value != Status.Starting) return
        val targetSession = serviceSessionSeq.get()
        stoppedIntentionally = true
        setServiceStatus(Status.Stopping)
        if (receiverRegistered) {
            runCatching { unregisterReceiver(receiver) }
            receiverRegistered = false
        }
        notification.close()
        val pendingStart = startJob
        startJob = null
        daemonWatchdogJob?.cancel()
        daemonWatchdogJob = null
        stopInProgress.set(true)
        // Run teardown on Application-lived ServiceTransitions.scope so Android calling onDestroy()
        // mid-stop (which cancels serviceScope) cannot abort RootDaemonController.stop() and leak
        // an orphaned root daemon.
        ServiceTransitions.scope.launch {
            try {
                runCatching { pendingStart?.cancelAndJoin() }
                // A reload blocked in the synchronous command-client RPC holds lifecycleMutex.
                // Send SIGTERM first so the RPC fails promptly instead of delaying stop cleanup,
                // then run the serialized stop() under lifecycleMutex.
                if (pendingReloads.get() > 0 && serviceSessionSeq.get() == targetSession) {
                    runCatching { RootDaemonController.signalTerminateIfRunning() }
                }
                lifecycleMutex.withLock {
                    // Guard against a newer start session overtaking this stale stop coroutine.
                    if (serviceSessionSeq.get() != targetSession || status.value != Status.Stopping) return@withLock
                    val expectedGen = activeLaunchGeneration.takeIf { it > 0L }
                        ?: RootDaemonController.currentGeneration()
                    runCatching { RootDaemonController.stop(expectedGeneration = expectedGen) }
                    if (serviceSessionSeq.get() == targetSession) {
                        Settings.startedByUser = false
                        runCatching { Settings.dataStore.flush() }
                    }
                }
            } finally {
                stopInProgress.set(false)
                withContext(NonCancellable + Dispatchers.Main) {
                    if (serviceSessionSeq.get() == targetSession && status.value == Status.Stopping) {
                        startedBySelf = false
                        activeLaunchGeneration = 0L
                        runCatching { notification.close() }
                        setServiceStatus(Status.Stopped)
                        stopSelf()
                    } else if (serviceSessionSeq.get() == targetSession && activeServiceStatus.value == Status.Stopping) {
                        activeServiceStatus.value = Status.Stopped
                    }
                }
            }
        }
    }

    private fun startDaemonWatchdog(sessionId: Long) {
        daemonWatchdogJob?.cancel()
        daemonWatchdogJob = serviceScope.launch {
            while (isActive && status.value == Status.Started && !stoppedIntentionally && serviceSessionSeq.get() == sessionId) {
                delay(DAEMON_WATCHDOG_INTERVAL_MS)
                if (!isActive || status.value != Status.Started || stoppedIntentionally || serviceSessionSeq.get() != sessionId) break
                if (pendingReloads.get() > 0) continue
                if (RootDaemonController.isCommandSocketReady()) continue
                delay(DAEMON_WATCHDOG_RETRY_DELAY_MS)
                if (!isActive || status.value != Status.Started || stoppedIntentionally || serviceSessionSeq.get() != sessionId) break
                if (pendingReloads.get() > 0 || RootDaemonController.isCommandSocketReady()) continue
                lifecycleMutex.withLock {
                    if (status.value != Status.Started || stoppedIntentionally || serviceSessionSeq.get() != sessionId) return@withLock
                    if (pendingReloads.get() > 0 || RootDaemonController.isCommandSocketReady()) return@withLock
                    if (!RootDaemonController.probeRunning()) {
                        Log.w(TAG, "Root TUN daemon died unexpectedly; tearing down service and residual rules")
                        stopAndAlert(Alert.StartService, "Root TUN daemon exited unexpectedly", sessionId)
                    }
                }
                break
            }
        }
    }

    private suspend fun stopAndAlert(type: Alert, message: String? = null, sessionId: Long) {
        stoppedIntentionally = true
        daemonWatchdogJob?.cancel()
        daemonWatchdogJob = null
        val safeMessage = message?.let { DiagnosticRedaction.redact(it) }
        val shouldBroadcast = failureDeduplicator.shouldDeliver(sessionId, safeMessage)
        withContext(NonCancellable) {
            val expectedGen = activeLaunchGeneration.takeIf { it > 0L }
                ?: RootDaemonController.currentGeneration()
            Settings.startedByUser = false
            Settings.dataStore.flush()
            RootDaemonController.stop(expectedGeneration = expectedGen)
            withContext(Dispatchers.Main) {
                if (shouldBroadcast) {
                    binder.broadcast { callback ->
                        callback.onServiceAlert(type.ordinal, safeMessage)
                    }
                }
                // If stopService() already took ownership (Status.Stopping) or a newer start session
                // has begun, do not prematurely flip to Stopped / call stopSelf() and break awaitStopped().
                if (serviceSessionSeq.get() != sessionId || status.value == Status.Stopping) {
                    return@withContext
                }
                startedBySelf = false
                activeLaunchGeneration = 0L
                if (receiverRegistered) {
                    runCatching { unregisterReceiver(receiver) }
                    receiverRegistered = false
                }
                notification.close()
                setServiceStatus(Status.Stopped)
                stopSelf()
            }
        }
    }
}
