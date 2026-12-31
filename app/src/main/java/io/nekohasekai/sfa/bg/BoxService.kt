package io.nekohasekai.sfa.bg

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.MutableLiveData
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.CommandServerHandler
import io.nekohasekai.libbox.Notification
import io.nekohasekai.libbox.OverrideOptions
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.SystemProxyStatus
import io.nekohasekai.libbox.checkConfig
import io.nekohasekai.libbox.discardPowerReportDraft
import io.nekohasekai.libbox.hasTunInbound
import io.nekohasekai.libbox.newCommandServer
import io.nekohasekai.libbox.newStandaloneCommandClient
import io.nekohasekai.libbox.promoteOOMDraft
import io.nekohasekai.libbox.purgeMemory
import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.R
import io.nekohasekai.sfa.compose.MainActivity
import io.nekohasekai.sfa.constant.Action
import io.nekohasekai.sfa.constant.Alert
import io.nekohasekai.sfa.constant.ServiceMode
import io.nekohasekai.sfa.constant.Status
import io.nekohasekai.sfa.database.OverrideManager
import io.nekohasekai.sfa.database.ProfileManager
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.ktx.hasPermission
import io.nekohasekai.sfa.override.ConfigCompiler
import io.nekohasekai.sfa.override.OverrideEntry
import io.nekohasekai.sfa.override.RuntimeConfigHelper
import io.nekohasekai.sfa.override.YamlJsonCodec
import io.nekohasekai.sfa.utils.AppLanguage
import io.nekohasekai.sfa.vendor.Vendor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class BoxService(private val service: Service, private val platformInterface: PlatformInterface) : CommandServerHandler {
    companion object {
        private const val TAG = "BoxService"
        private const val CLOSE_SERVER_TIMEOUT_MS = 8_000L
        private const val TRIM_MEMORY_COOLDOWN_MS = 15_000L
        private const val DNS_RESET_DEBOUNCE_MS = 1_000L

        @Volatile
        var activeNormalHttpProxy: Pair<String, Int>? = null

        @Volatile
        var activeNormalSocksProxy: Pair<String, Int>? = null

        @Volatile
        var activeVpnLocalHttpProxy: Pair<String, Int>? = null

        @Volatile
        var activeVpnLocalSocksProxy: Pair<String, Int>? = null

        private val activeServiceStatus = MutableStateFlow(Status.Stopped)
        private val activeBoxOwner = AtomicReference<BoxService?>(null)

        fun isActiveOrStarting(): Boolean = activeServiceStatus.value == Status.Started || activeServiceStatus.value == Status.Starting

        fun isStarted(): Boolean = activeServiceStatus.value == Status.Started

        fun isStopping(): Boolean = activeServiceStatus.value == Status.Stopping

        /** Waits until any active BoxService (VPN/NORMAL) finishes stopping and reaches Stopped. */
        suspend fun awaitStopped(timeoutMs: Long = 10_000L) {
            if (activeServiceStatus.value == Status.Stopped) return
            withTimeoutOrNull(timeoutMs) {
                activeServiceStatus.first { it == Status.Stopped }
            }
        }

        /** Waits only while BoxService is in Status.Stopping so rapid restart intents are not dropped. */
        suspend fun awaitStoppingFinished(timeoutMs: Long = 10_000L) {
            if (activeServiceStatus.value != Status.Stopping) return
            withTimeoutOrNull(timeoutMs) {
                activeServiceStatus.first { it != Status.Stopping }
            }
        }

        @OptIn(DelicateCoroutinesApi::class)
        fun start() = GlobalScope.launch(Dispatchers.Main.immediate) {
            if (ServiceTransitions.isSwitchingMode.value) return@launch
            Settings.dataStore.initialize()
            val cleaned = withContext(Dispatchers.IO) {
                runCatching { Application.application.setupLibbox() }
                Settings.rebuildServiceMode()
                val nonRootReady = if (Settings.serviceMode != ServiceMode.ROOT_TUN) {
                    ServiceTransitions.prepareNonRootStart()
                } else {
                    true
                }
                ServiceTransitions.awaitStoppingFinished()
                nonRootReady
            }
            if (!cleaned) {
                Log.w(TAG, "Skipping non-root start because previous Root TUN cleanup timed out")
                return@launch
            }
            if (ServiceTransitions.isSwitchingMode.value) return@launch
            val intent = Intent(Application.application, Settings.serviceClass())
            try {
                ContextCompat.startForegroundService(Application.application, intent)
            } catch (e: Exception) {
                Log.w(TAG, "startForegroundService rejected by system: ${e.message}")
            }
        }

        fun stop() {
            Application.application.sendBroadcast(
                Intent(Action.SERVICE_CLOSE).setPackage(
                    Application.application.packageName,
                ),
            )
        }

        /** Stops only the libbox foreground service; RootTunService ignores this broadcast. */
        fun stopBoxOnly() {
            Application.application.sendBroadcast(
                Intent(Action.SERVICE_CLOSE).setPackage(
                    Application.application.packageName,
                ).putExtra(Action.EXTRA_SKIP_ROOT, true),
            )
        }

        /** Returns true when VPN/NORMAL compilation can be skipped to pass raw profile bytes straight to libbox. */
        internal fun shouldSkipCompilation(
            needEnsureTun: Boolean,
            disableAllOverrides: Boolean,
            overridesEmpty: Boolean,
            hasNonDefaultTuning: Boolean,
            needsLegacyStackMigration: Boolean = false,
        ): Boolean = !needEnsureTun && !needsLegacyStackMigration && (disableAllOverrides || overridesEmpty) && !hasNonDefaultTuning

        /**
         * Detects legacy `stack: "gvisor"` or `"mixed"` in a profile's TUN inbound so VPN fast-path
         * can migrate it to sing-tun's native Go stack (libbox.aar is built without with_gvisor).
         */
        internal fun hasLegacyGvisorStack(rawContent: String): Boolean {
            // Fast pre-check: avoid full JSON/YAML DOM parse on profiles that do not configure
            // a TUN `stack` key (previously checking "mixed" alone matched `"type": "mixed"`).
            if (!rawContent.contains("stack")) return false
            if (!rawContent.contains("gvisor") && !rawContent.contains("mixed")) return false
            return runCatching {
                val obj = YamlJsonCodec.parseConfigToJsonObject(rawContent)
                val inbounds = obj["inbounds"] as? JsonArray ?: return@runCatching false
                inbounds.any { elem ->
                    val inb = elem as? JsonObject ?: return@any false
                    if ((inb["type"] as? JsonPrimitive)?.contentOrNull != "tun") return@any false
                    val stack = (inb["stack"] as? JsonPrimitive)?.contentOrNull
                    stack == "gvisor" || stack == "mixed"
                }
            }.getOrDefault(false)
        }

        /**
         * Detects TUN options in raw profile text that sing-box 1.15 parses in HasTunInbound()
         * but rejects at VPN startup (legacy gvisor/mixed stack, removed inet4_/inet6_ address/route
         * fields, removed gso=true, or multi_queue=true which is unsupported under VpnService).
         */
        internal fun needsVpnTunNormalization(rawContent: String): Boolean {
            if (hasLegacyGvisorStack(rawContent)) return true
            val maybeRelevant = rawContent.contains("inet4_") ||
                rawContent.contains("inet6_") ||
                rawContent.contains("multi_queue") ||
                rawContent.contains("\"gso\"") ||
                rawContent.contains("gso:")
            if (!maybeRelevant) return false
            return runCatching {
                val obj = YamlJsonCodec.parseConfigToJsonObject(rawContent)
                val inbounds = obj["inbounds"] as? JsonArray ?: return@runCatching false
                inbounds.any { elem ->
                    val inb = elem as? JsonObject ?: return@any false
                    if ((inb["type"] as? JsonPrimitive)?.contentOrNull != "tun") return@any false
                    inb.containsKey("inet4_address") ||
                        inb.containsKey("inet6_address") ||
                        inb.containsKey("inet4_route_address") ||
                        inb.containsKey("inet6_route_address") ||
                        inb.containsKey("inet4_route_exclude_address") ||
                        inb.containsKey("inet6_route_exclude_address") ||
                        (inb["gso"] as? JsonPrimitive)?.booleanOrNull == true ||
                        (inb["multi_queue"] as? JsonPrimitive)?.booleanOrNull == true
                }
            }.getOrDefault(false)
        }

        fun reload() {
            if (Settings.serviceMode == ServiceMode.ROOT_TUN) {
                Application.application.sendBroadcast(
                    Intent(Action.SERVICE_RELOAD).setPackage(
                        Application.application.packageName,
                    ),
                )
            } else {
                checkNotNull(newStandaloneCommandClient()).use { it.serviceReload() }
            }
        }
    }

    private val fileDescriptorRef = AtomicReference<ParcelFileDescriptor?>(null)

    internal fun replaceFileDescriptor(pfd: ParcelFileDescriptor?) {
        val previous = fileDescriptorRef.getAndSet(pfd)
        if (previous != null && previous !== pfd) {
            runCatching { previous.close() }
        }
    }

    private fun closeFileDescriptor() {
        (service as? VPNService)?.onTunnelClosed()
        val pfd = fileDescriptorRef.getAndSet(null)
        if (pfd != null) {
            runCatching { pfd.close() }
        }
    }

    private val status = MutableLiveData(Status.Stopped)
    private val binder = ServiceBinder(status)

    private fun setServiceStatus(newStatus: Status) {
        status.value = newStatus
        when (newStatus) {
            Status.Starting, Status.Started -> {
                activeBoxOwner.set(this)
                activeServiceStatus.value = newStatus
            }
            Status.Stopping -> {
                if (activeBoxOwner.get() === this || activeBoxOwner.get() == null) {
                    activeServiceStatus.value = newStatus
                }
            }
            Status.Stopped -> {
                if (activeBoxOwner.compareAndSet(this, null) || activeBoxOwner.get() == null) {
                    activeServiceStatus.value = newStatus
                }
            }
        }
    }
    private val notification = ServiceNotification(status, service)
    private val commandServerLock = Any()
    private var commandServer: CommandServer? = null
    private val stopInProgress = AtomicBoolean(false)
    private val lifecycleMutex = Mutex()
    private val serviceSessionSeq = AtomicLong(0L)
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var startJob: Job? = null
    private val idleModeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var idleModeUpdates: Channel<Boolean>? = null
    private var idleModeJob: Job? = null

    @Volatile
    private var lastGoodContent: String? = null
    private val lastTrimMemoryAtMs = AtomicLong(0L)
    private val dnsResetLock = Any()
    private var dnsResetJob: Job? = null
    private val dnsChangedObserver: () -> Unit = {
        scheduleDnsNetworkReset()
    }

    private var receiverRegistered = false
    private val receiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    Action.SERVICE_CLOSE -> {
                        stopService()
                    }

                    PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            serviceUpdateIdleMode()
                        }
                    }
                }
            }
        }

    private fun startCommandServer() {
        AppLanguage.applyCoreLocale(service)
        promoteOOMDraft()
        discardPowerReportDraft()
        val commandServer = checkNotNull(newCommandServer(this, platformInterface))
        try {
            commandServer.start()
        } catch (e: Throwable) {
            commandServer.use { it.goClose() }
            throw e
        }
        val updates = Channel<Boolean>(Channel.CONFLATED)
        val job = idleModeScope.launch {
            for (idle in updates) {
                try {
                    if (idle) {
                        commandServer.pause()
                        runCatching { purgeMemory(true) }
                    } else {
                        commandServer.wake()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    Log.w(TAG, "idle mode transition (idle=$idle) failed: ${e.message}")
                }
            }
        }
        synchronized(commandServerLock) {
            this.commandServer = commandServer
            idleModeUpdates = updates
            idleModeJob = job
        }
    }

    private var lastProfileName = ""

    private fun clearActiveHttpProxy() {
        if (service is VPNService) {
            VPNService.activeHttpProxy = null
            activeVpnLocalHttpProxy = null
            activeVpnLocalSocksProxy = null
        } else {
            activeNormalHttpProxy = null
            activeNormalSocksProxy = null
        }
    }

    private suspend fun startService(sessionId: Long) {
        try {
            if (status.value != Status.Starting || serviceSessionSeq.get() != sessionId) return
            val selectedProfileId = Settings.selectedProfile
            if (selectedProfileId == -1L) {
                stopAndAlert(Alert.EmptyConfiguration, sessionId = sessionId)
                return
            }

            val profile = ProfileManager.get(selectedProfileId)
            if (profile == null) {
                stopAndAlert(Alert.EmptyConfiguration, sessionId = sessionId)
                return
            }

            val rawContent = try {
                File(profile.typed.path).readText()
            } catch (e: Exception) {
                if (serviceSessionSeq.get() == sessionId && status.value == Status.Starting) {
                    stopAndAlert(Alert.EmptyConfiguration, e.message, sessionId = sessionId)
                }
                return
            }
            if (rawContent.isBlank()) {
                stopAndAlert(Alert.EmptyConfiguration, sessionId = sessionId)
                return
            }

            val (content, localEndpoints) = compileForVpnOrNormal(profile.id, rawContent)
            if (status.value != Status.Starting || serviceSessionSeq.get() != sessionId) return

            lastProfileName = profile.name
            withContext(Dispatchers.Main) {
                if (status.value == Status.Starting && serviceSessionSeq.get() == sessionId) {
                    notification.show(lastProfileName, R.string.status_starting)
                }
            }
            if (status.value != Status.Starting || serviceSessionSeq.get() != sessionId) return

            val server = synchronized(commandServerLock) { commandServer } ?: return
            DefaultNetworkMonitor.setDnsChangedObserver(dnsChangedObserver)
            DefaultNetworkMonitor.start()

            try {
                server.startOrReloadService(content, overrideOptions())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (serviceSessionSeq.get() != sessionId || status.value == Status.Stopping || status.value == Status.Stopped) {
                    if (serviceSessionSeq.get() == sessionId) {
                        DefaultNetworkMonitor.clearDnsChangedObserver(dnsChangedObserver)
                        DefaultNetworkMonitor.stop()
                    }
                    return
                }
                stopAndAlert(Alert.CreateService, e.message, sessionId = sessionId)
                return
            }
            applyActiveLocalProxies(localEndpoints)
            lastGoodContent = content

            if (server.needWIFIState()) {
                val wifiPermission =
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                        Manifest.permission.ACCESS_FINE_LOCATION
                    } else {
                        Manifest.permission.ACCESS_BACKGROUND_LOCATION
                    }
                if (!service.hasPermission(wifiPermission)) {
                    stopAndAlert(Alert.RequestLocationPermission, sessionId = sessionId)
                    return
                }
            }

            val transitioned = withContext(Dispatchers.Main) {
                if (status.value != Status.Starting || serviceSessionSeq.get() != sessionId) {
                    false
                } else {
                    setServiceStatus(Status.Started)
                    notification.show(lastProfileName, R.string.status_started)
                    true
                }
            }
            if (!transitioned) {
                // Stopped/cancelled while startOrReloadService was in flight: close only if this
                // session still owns the resources so a newer session cannot be torn down.
                withContext(NonCancellable) {
                    if (serviceSessionSeq.get() == sessionId) {
                        DefaultNetworkMonitor.clearDnsChangedObserver(dnsChangedObserver)
                        closeFileDescriptor()
                        clearActiveHttpProxy()
                        DefaultNetworkMonitor.stop()
                        closeCommandServer()
                    }
                }
                return
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && Application.powerManager.isDeviceIdleMode) {
                serviceUpdateIdleMode()
            }
            notification.start()
            if (Settings.selectedProfile != selectedProfileId && Settings.selectedProfile != -1L) {
                // User switched profiles while VPN/NORMAL startup was in flight; apply the new selection.
                serviceReload()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (serviceSessionSeq.get() == sessionId && status.value != Status.Stopping && status.value != Status.Stopped) {
                stopAndAlert(Alert.StartService, e.message, sessionId = sessionId)
            }
            return
        }
    }

    override fun serviceStop() {
        // Trigger full async teardown on Main so the gRPC StopService handler can return cleanly
        // without deadlocking on commandServer.goClose() or leaving status wedged in Starting.
        Handler(Looper.getMainLooper()).post {
            stopService()
        }
    }

    override fun serviceReload() {
        runBlocking {
            serviceReload0()
        }
    }

    private suspend fun alertWithoutStopping(type: Alert, message: String? = null) {
        withContext(Dispatchers.Main) {
            binder.broadcast { callback ->
                callback.onServiceAlert(type.ordinal, message)
            }
        }
    }

    private data class CompiledLocalProxies(
        val http: Pair<String, Int>? = null,
        val socks: Pair<String, Int>? = null,
    )

    private fun applyActiveLocalProxies(endpoints: CompiledLocalProxies) {
        if (service is VPNService) {
            activeVpnLocalHttpProxy = endpoints.http
            activeVpnLocalSocksProxy = endpoints.socks
        } else {
            activeNormalHttpProxy = endpoints.http
            activeNormalSocksProxy = endpoints.socks
        }
    }

    private fun scheduleDnsNetworkReset() {
        if (status.value != Status.Started) return
        synchronized(dnsResetLock) {
            dnsResetJob?.cancel()
            dnsResetJob = serviceScope.launch {
                delay(DNS_RESET_DEBOUNCE_MS)
                lifecycleMutex.withLock {
                    if (status.value != Status.Started) return@withLock
                    val server = synchronized(commandServerLock) { commandServer } ?: return@withLock
                    // Reset DNS transports only (never call resetNetwork(), which invokes
                    // ConnectionManager.CloseAll() and kills active TCP/UDP user connections on RA churn).
                    runCatching { server.resetDNS() }
                        .onFailure { Log.w(TAG, "resetDNS on DNS change failed: ${it.message}") }
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    internal fun onTrimMemory(level: Int) {
        if (status.value != Status.Started && status.value != Status.Starting) return
        val shouldPurge = level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
        if (!shouldPurge) return
        val now = SystemClock.elapsedRealtime()
        val prev = lastTrimMemoryAtMs.get()
        if ((prev != 0L && now - prev < TRIM_MEMORY_COOLDOWN_MS) || !lastTrimMemoryAtMs.compareAndSet(prev, now)) {
            return
        }
        val aggressive = level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
        serviceScope.launch {
            runCatching { purgeMemory(aggressive) }
        }
    }

    suspend fun serviceReload0() = lifecycleMutex.withLock {
        if (status.value != Status.Started) {
            return@withLock
        }
        val selectedProfileId = Settings.selectedProfile
        if (selectedProfileId == -1L) {
            alertWithoutStopping(Alert.EmptyConfiguration)
            return@withLock
        }

        val profile = ProfileManager.get(selectedProfileId)
        if (profile == null) {
            alertWithoutStopping(Alert.EmptyConfiguration)
            return@withLock
        }

        val rawContent = try {
            File(profile.typed.path).readText()
        } catch (e: Exception) {
            if (status.value == Status.Stopping || status.value == Status.Stopped) {
                return@withLock
            }
            alertWithoutStopping(Alert.EmptyConfiguration, e.message)
            return@withLock
        }
        if (rawContent.isBlank()) {
            alertWithoutStopping(Alert.EmptyConfiguration)
            return@withLock
        }
        val (content, localEndpoints) = try {
            val compiledPair = compileForVpnOrNormal(profile.id, rawContent)
            // Pre-validate even when fast-path skipped compilation so a broken profile never
            // tears down the active VPN tunnel inside daemon.StartedService.StartOrReloadService.
            checkConfig(compiledPair.first)
            compiledPair
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (status.value == Status.Stopping || status.value == Status.Stopped) {
                return@withLock
            }
            alertWithoutStopping(Alert.CreateService, e.message)
            return@withLock
        }
        if (status.value != Status.Started) {
            return@withLock
        }
        val server = synchronized(commandServerLock) { commandServer } ?: return@withLock
        val previousContent = lastGoodContent
        try {
            server.startOrReloadService(content, overrideOptions())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (status.value == Status.Stopping || status.value == Status.Stopped) {
                return@withLock
            }
            if (previousContent != null) {
                val rollbackError = runCatching {
                    server.startOrReloadService(previousContent, overrideOptions())
                }.exceptionOrNull()
                if (rollbackError == null && status.value == Status.Started) {
                    alertWithoutStopping(Alert.CreateService, "${e.message} (rolled back)")
                    return@withLock
                }
            }
            stopAndAlert(Alert.CreateService, e.message)
            return@withLock
        }
        applyActiveLocalProxies(localEndpoints)
        lastGoodContent = content
        lastProfileName = profile.name

        if (server.needWIFIState()) {
            val wifiPermission =
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    Manifest.permission.ACCESS_FINE_LOCATION
                } else {
                    Manifest.permission.ACCESS_BACKGROUND_LOCATION
                }
            if (!service.hasPermission(wifiPermission)) {
                stopAndAlert(Alert.RequestLocationPermission)
                return@withLock
            }
        }
        withContext(Dispatchers.Main) {
            if (status.value == Status.Started) {
                notification.show(lastProfileName, R.string.status_started)
            }
        }
    }

    private fun overrideOptions(): OverrideOptions {
        var includePackage = emptyList<String>()
        var excludePackage = emptyList<String>()
        if (Vendor.isPerAppProxyAvailable() && Settings.perAppProxyEnabled) {
            // Filter out other-user "#userId" entries shared from ROOT_TUN mode;
            // VpnService per-app package APIs only target the app's own Android user.
            val currentUserId = Process.myUid() / 100_000
            val appList = Settings.getEffectivePerAppProxyList()
                .mapNotNull { VpnPackagePolicy.normalize(it, currentUserId) }
                .distinct()
            if (Settings.getEffectivePerAppProxyMode() == Settings.PER_APP_PROXY_INCLUDE) {
                if (appList.isNotEmpty()) {
                    includePackage = (appList + Application.application.packageName).distinct()
                }
            } else {
                excludePackage = (appList - Application.application.packageName).toList()
            }
        }
        return OverrideOptions(Settings.autoRedirect, includePackage, excludePackage)
    }

    override fun getSystemProxyStatus(): SystemProxyStatus = if (service is VPNService) {
        SystemProxyStatus(service.systemProxyAvailable, service.systemProxyEnabled)
    } else {
        SystemProxyStatus(available = false, enabled = false)
    }

    override fun setSystemProxyEnabled(enabled: Boolean) {
        Settings.systemProxyEnabled = enabled
        serviceReload()
    }

    @RequiresApi(Build.VERSION_CODES.M)
    private fun serviceUpdateIdleMode() {
        idleModeUpdates?.trySend(Application.powerManager.isDeviceIdleMode)
    }

    private fun stopService() {
        if (status.value != Status.Started && status.value != Status.Starting) return
        val targetSession = serviceSessionSeq.get()
        setServiceStatus(Status.Stopping)
        if (receiverRegistered) {
            runCatching { service.unregisterReceiver(receiver) }
            receiverRegistered = false
        }
        notification.close()
        val pendingStart = startJob
        startJob = null
        stopInProgress.set(true)
        // Run teardown on Application-lived ServiceTransitions.scope so Android calling onDestroy()
        // mid-stop cannot abort commandServer / TUN teardown and leak command.sock into ROOT_TUN.
        ServiceTransitions.scope.launch {
            try {
                if (pendingStart?.isActive == true) {
                    // Interrupt an in-flight blocking JNI startOrReloadService() before awaiting
                    // cancelAndJoin(); Go's StartedService.CloseService() calls interruptStart()
                    // without waiting for lifecycleAccess.
                    val inFlightServer = synchronized(commandServerLock) { commandServer }
                    if (inFlightServer != null) {
                        Thread(
                            { runCatching { inFlightServer.closeService() } },
                            "narabox-interrupt-start",
                        ).apply { isDaemon = true }.start()
                    }
                }
                runCatching { pendingStart?.cancelAndJoin() }
                lifecycleMutex.withLock {
                    if (serviceSessionSeq.get() != targetSession || status.value != Status.Stopping) return@withLock
                    lastGoodContent = null
                    synchronized(dnsResetLock) {
                        dnsResetJob?.cancel()
                        dnsResetJob = null
                    }
                    runCatching { DefaultNetworkMonitor.clearDnsChangedObserver(dnsChangedObserver) }
                    runCatching { closeFileDescriptor() }
                    runCatching { clearActiveHttpProxy() }
                    if (activeBoxOwner.get() === this@BoxService) {
                        runCatching { DefaultNetworkMonitor.stop() }
                    }
                    runCatching { closeCommandServer() }
                    runCatching { discardPowerReportDraft() }
                    runCatching { PowerReportManager.refresh() }
                    if (serviceSessionSeq.get() == targetSession) {
                        Settings.startedByUser = false
                        runCatching { Settings.dataStore.flush() }
                    }
                }
            } finally {
                stopInProgress.set(false)
                withContext(NonCancellable + Dispatchers.Main) {
                    if (serviceSessionSeq.get() == targetSession && status.value == Status.Stopping) {
                        runCatching { notification.close() }
                        service.stopSelf()
                        setServiceStatus(Status.Stopped)
                    } else if (serviceSessionSeq.get() == targetSession && activeServiceStatus.value == Status.Stopping) {
                        activeServiceStatus.value = Status.Stopped
                    }
                }
            }
        }
    }

    private suspend fun closeCommandServer() {
        // Run under NonCancellable so an already-cancelled startup coroutine never clears
        // commandServer to null and then aborts at cancelAndJoin() before closing the server.
        withContext(NonCancellable) {
            val updates: Channel<Boolean>?
            val job: Job?
            val server: CommandServer?
            synchronized(commandServerLock) {
                updates = idleModeUpdates
                idleModeUpdates = null
                job = idleModeJob
                idleModeJob = null
                server = commandServer
                commandServer = null
            }
            val pendingDnsReset = synchronized(dnsResetLock) {
                dnsResetJob.also { dnsResetJob = null }
            }
            pendingDnsReset?.cancelAndJoin()
            updates?.cancel()
            job?.cancelAndJoin()
            if (server != null) {
                // Bound native teardown so a wedged closeService()/goClose() cannot freeze
                // Status.Stopping forever (never killProcess since UI shares this process).
                val closed = CompletableDeferred<Unit>()
                Thread(
                    {
                        try {
                            closeService(server)
                            server.use { it.goClose() }
                        } finally {
                            closed.complete(Unit)
                        }
                    },
                    "narabox-close-server",
                ).apply { isDaemon = true }.start()
                if (withTimeoutOrNull(CLOSE_SERVER_TIMEOUT_MS) { closed.await() } == null) {
                    Log.w(TAG, "closeCommandServer timed out after ${CLOSE_SERVER_TIMEOUT_MS}ms; continuing stop")
                }
            }
        }
    }

    private fun closeService(server: CommandServer) {
        runCatching {
            server.closeService()
        }.onFailure {
            server.setError("android: close service: ${it.message}")
        }
    }

    private suspend fun stopAndAlert(type: Alert, message: String? = null, sessionId: Long? = null) {
        withContext(NonCancellable) {
            val stillOwner = sessionId == null || serviceSessionSeq.get() == sessionId
            if (stillOwner && status.value != Status.Stopping) {
                lastGoodContent = null
                synchronized(dnsResetLock) {
                    dnsResetJob?.cancel()
                    dnsResetJob = null
                }
                DefaultNetworkMonitor.clearDnsChangedObserver(dnsChangedObserver)
                Settings.startedByUser = false
                Settings.dataStore.flush()
                closeFileDescriptor()
                clearActiveHttpProxy()
                if (activeBoxOwner.get() === this@BoxService) {
                    DefaultNetworkMonitor.stop()
                }
                closeCommandServer()
            }
            withContext(Dispatchers.Main) {
                binder.broadcast { callback ->
                    callback.onServiceAlert(type.ordinal, message)
                }
                if ((sessionId != null && serviceSessionSeq.get() != sessionId) || status.value == Status.Stopping) {
                    return@withContext
                }
                if (receiverRegistered) {
                    runCatching { service.unregisterReceiver(receiver) }
                    receiverRegistered = false
                }
                notification.close()
                service.stopSelf()
                setServiceStatus(Status.Stopped)
            }
        }
    }

    @Suppress("SameReturnValue")
    internal fun onStartCommand(): Int {
        val currentStatus = status.value
        if (currentStatus != Status.Stopped) {
            // Always satisfy Android 12+'s startForegroundService() contract even during Stopping.
            val textRes = when (currentStatus) {
                Status.Stopping -> R.string.status_stopping
                Status.Started -> R.string.status_started
                else -> R.string.status_starting
            }
            try {
                notification.show(lastProfileName, textRes)
            } catch (e: SecurityException) {
                // Upstream ef69c3e: the system refused the foreground service; stop instead of crashing.
                GlobalScope.launch(Dispatchers.IO) {
                    stopAndAlert(Alert.StartService, e.message)
                }
            }
            return Service.START_NOT_STICKY
        }
        val sessionId = serviceSessionSeq.incrementAndGet()
        setServiceStatus(Status.Starting)
        try {
            notification.show(lastProfileName, R.string.status_starting)
        } catch (e: SecurityException) {
            GlobalScope.launch(Dispatchers.IO) {
                stopAndAlert(Alert.StartService, e.message, sessionId)
            }
            return Service.START_NOT_STICKY
        }

        if (!receiverRegistered) {
            ContextCompat.registerReceiver(
                service,
                receiver,
                IntentFilter().apply {
                    addAction(Action.SERVICE_CLOSE)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
                    }
                },
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            receiverRegistered = true
        }

        startJob = serviceScope.launch {
            Settings.dataStore.initialize()
            lifecycleMutex.withLock {
                if (!currentCoroutineContext().isActive || status.value != Status.Starting || serviceSessionSeq.get() != sessionId) {
                    return@withLock
                }
                Settings.startedByUser = true
                try {
                    Application.application.setupLibbox()
                    if (!currentCoroutineContext().isActive || status.value != Status.Starting || serviceSessionSeq.get() != sessionId) {
                        return@withLock
                    }
                    startCommandServer()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (serviceSessionSeq.get() == sessionId && status.value != Status.Stopping && status.value != Status.Stopped) {
                        stopAndAlert(Alert.StartCommandServer, e.message, sessionId = sessionId)
                    }
                    return@withLock
                }
                if (!currentCoroutineContext().isActive || status.value != Status.Starting || serviceSessionSeq.get() != sessionId) {
                    if (serviceSessionSeq.get() == sessionId) {
                        closeCommandServer()
                    }
                    return@withLock
                }
                startService(sessionId)
            }
        }
        return Service.START_NOT_STICKY
    }

    internal fun onBind(): IBinder = binder

    internal fun onDestroy() {
        if (receiverRegistered) {
            runCatching { service.unregisterReceiver(receiver) }
            receiverRegistered = false
        }
        val updates = synchronized(commandServerLock) {
            idleModeUpdates.also { idleModeUpdates = null }
        }
        updates?.cancel()
        lastGoodContent = null
        synchronized(dnsResetLock) {
            dnsResetJob?.cancel()
            dnsResetJob = null
        }
        DefaultNetworkMonitor.clearDnsChangedObserver(dnsChangedObserver)
        val pendingStart = startJob
        startJob = null
        idleModeScope.cancel()
        serviceScope.cancel()
        if (!stopInProgress.get()) {
            notification.close()
            closeFileDescriptor()
            clearActiveHttpProxy()
            val inFlightServer = synchronized(commandServerLock) { commandServer }
            if (pendingStart?.isActive == true && inFlightServer != null) {
                Thread(
                    { runCatching { inFlightServer.closeService() } },
                    "narabox-interrupt-start",
                ).apply { isDaemon = true }.start()
            }
            if (inFlightServer != null || status.value != Status.Stopped) {
                val destroyOwner = this
                val isCurrentOwner = activeBoxOwner.get() === destroyOwner || activeBoxOwner.get() == null
                if (isCurrentOwner) {
                    activeServiceStatus.value = Status.Stopping
                }
                ServiceTransitions.scope.launch {
                    try {
                        lifecycleMutex.withLock {
                            if (activeBoxOwner.get() === destroyOwner) {
                                runCatching { DefaultNetworkMonitor.stop() }
                            }
                            runCatching { closeCommandServer() }
                        }
                    } finally {
                        if (activeBoxOwner.compareAndSet(destroyOwner, null) || activeBoxOwner.get() == null) {
                            if (activeServiceStatus.value == Status.Stopping) {
                                activeServiceStatus.value = Status.Stopped
                            }
                        }
                    }
                }
            }
        }
        if (service is VPNService) {
            activeVpnLocalHttpProxy = null
            activeVpnLocalSocksProxy = null
        } else {
            activeNormalHttpProxy = null
            activeNormalSocksProxy = null
        }
        binder.close()
    }

    internal fun onRevoke() {
        stopService()
    }

    internal fun sendNotification(notification: Notification) {
        val channel = "notification-${notification.typeID}"
        val builder =
            NotificationCompat.Builder(service, channel).setShowWhen(false)
                .setContentTitle(notification.title).setContentText(notification.body)
                .setOnlyAlertOnce(true).setSmallIcon(R.drawable.ic_menu)
                .setCategory(NotificationCompat.CATEGORY_EVENT)
                .setPriority(NotificationCompat.PRIORITY_HIGH).setAutoCancel(true)
        if (notification.subtitle.isNotBlank()) {
            builder.setContentInfo(notification.subtitle)
        }
        if (notification.openURL.isNotBlank()) {
            builder.setContentIntent(
                PendingIntent.getActivity(
                    service,
                    0,
                    Intent(
                        service,
                        MainActivity::class.java,
                    ).apply {
                        setAction(Action.OPEN_URL).setData(Uri.parse(notification.openURL))
                        setFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                    },
                    ServiceNotification.flags,
                ),
            )
        }
        GlobalScope.launch(Dispatchers.Main) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Application.notification.createNotificationChannel(
                    NotificationChannel(
                        channel,
                        notification.typeName,
                        NotificationManager.IMPORTANCE_HIGH,
                    ),
                )
            }
            Application.notification.notify(notification.identifier, notification.typeID, builder.build())
        }
    }

    internal fun cancelNotification(identifier: String, typeID: Int) {
        GlobalScope.launch(Dispatchers.Main) {
            Application.notification.cancel(identifier, typeID)
        }
    }

    override fun triggerNativeCrash() {
        Thread {
            Thread.sleep(200)
            throw RuntimeException("debug native crash")
        }.start()
    }

    override fun writeDebugMessage(message: String) {
        Log.d("sing-box", message)
    }

    override fun connectSSHAgent(): Int = -1

    private suspend fun compileForVpnOrNormal(profileId: Long, rawContent: String): Pair<String, CompiledLocalProxies> {
        val overrides = OverrideManager.listEnabledForProfile(profileId).map { item ->
            OverrideEntry(item, OverrideManager.readContent(item))
        }
        // Use the concrete service type as ground truth rather than global DataStore state.
        val effectiveRunMode = if (service is VPNService) ServiceMode.VPN else ServiceMode.NORMAL
        val fullParams = RuntimeConfigHelper.buildRuntimeTunParams(
            runMode = effectiveRunMode,
            packageName = service.packageName,
            includeVpnPerAppAndAutoRedirect = false,
            ensureTunInbound = effectiveRunMode == ServiceMode.VPN,
        )
        // VPN requires a TUN inbound (inject one if missing); NORMAL (ProxyService) cannot open
        // a TUN fd and requires stripping TUN inbounds / ensuring a local proxy inbound.
        // If native libbox hasTunInbound() rejects the raw profile (e.g. YAML or legacy TUN fields),
        // force compilation so ConfigCompiler can normalize it instead of passing raw bytes to libbox.
        val rawHasTunResult = runCatching { hasTunInbound(rawContent) }
        val rawParseFailed = rawHasTunResult.isFailure
        val rawHasTun = rawHasTunResult.getOrDefault(false)
        val needInboundAdjustment = rawParseFailed || when (effectiveRunMode) {
            ServiceMode.VPN -> !rawHasTun
            ServiceMode.NORMAL -> rawHasTun
            else -> false
        }
        val needsLegacyStackMigration = effectiveRunMode == ServiceMode.VPN && needsVpnTunNormalization(rawContent)

        // Fast path (upstream default behavior): pass the original profile bytes straight to libbox
        // when inbound shape is already compatible, no unsupported legacy gvisor/mixed stack exists,
        // and no custom overrides / explicit tuning are active.
        if (
            shouldSkipCompilation(
                needInboundAdjustment,
                Settings.disableAllOverrides,
                overrides.isEmpty(),
                fullParams.hasNonDefaultTuning(),
                needsLegacyStackMigration,
            )
        ) {
            val localEndpoints = CompiledLocalProxies(
                http = RuntimeConfigHelper.extractLocalProxyEndpoint(rawContent),
                socks = RuntimeConfigHelper.extractLocalSocksEndpoint(rawContent),
            )
            return rawContent to localEndpoints
        }
        val result = ConfigCompiler.compile(
            rawConfig = rawContent,
            overrides = overrides,
            tunParams = fullParams,
            disableAllOverrides = Settings.disableAllOverrides,
            prettyPrint = false,
            validator = { checkConfig(it) },
        )
        if (result.error != null) {
            error(result.error)
        }
        val localEndpoints = CompiledLocalProxies(
            http = result.compiledObject?.let(RuntimeConfigHelper::extractLocalProxyEndpoint)
                ?: RuntimeConfigHelper.extractLocalProxyEndpoint(result.compiledJson),
            socks = result.compiledObject?.let(RuntimeConfigHelper::extractLocalSocksEndpoint)
                ?: RuntimeConfigHelper.extractLocalSocksEndpoint(result.compiledJson),
        )
        return result.compiledJson to localEndpoints
    }
}
