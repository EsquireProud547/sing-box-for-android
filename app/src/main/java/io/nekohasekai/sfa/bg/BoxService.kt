package io.nekohasekai.sfa.bg

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.PowerManager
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
import io.nekohasekai.sfa.override.RuntimeTunParams
import io.nekohasekai.sfa.override.YamlJsonCodec
import io.nekohasekai.sfa.utils.AppLanguage
import io.nekohasekai.sfa.vendor.Vendor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.File

class BoxService(private val service: Service, private val platformInterface: PlatformInterface) : CommandServerHandler {
    companion object {
        private const val PROFILE_UPDATE_INTERVAL = 15L * 60 * 1000 // 15 minutes in milliseconds
        private const val TAG = "BoxService"

        private val activeServiceStatus = MutableStateFlow(Status.Stopped)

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
            Settings.dataStore.initialize()
            withContext(Dispatchers.IO) {
                Settings.rebuildServiceMode()
                if (Settings.serviceMode != ServiceMode.ROOT_TUN) {
                    ServiceTransitions.prepareNonRootStart()
                }
                ServiceTransitions.awaitStoppingFinished()
            }
            val intent = Intent(Application.application, Settings.serviceClass())
            ContextCompat.startForegroundService(Application.application, intent)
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

    var fileDescriptor: ParcelFileDescriptor? = null

    private val status = MutableLiveData(Status.Stopped)
    private val binder = ServiceBinder(status)

    private fun setServiceStatus(newStatus: Status) {
        status.value = newStatus
        activeServiceStatus.value = newStatus
    }
    private val notification = ServiceNotification(status, service)
    private val commandServerLock = Any()
    private var commandServer: CommandServer? = null
    private val idleModeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var idleModeUpdates: Channel<Boolean>? = null
    private var idleModeJob: Job? = null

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
                if (idle) {
                    commandServer.pause()
                } else {
                    commandServer.wake()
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

    private suspend fun startService() {
        try {
            val selectedProfileId = Settings.selectedProfile
            if (selectedProfileId == -1L) {
                stopAndAlert(Alert.EmptyConfiguration)
                return
            }

            val profile = ProfileManager.get(selectedProfileId)
            if (profile == null) {
                stopAndAlert(Alert.EmptyConfiguration)
                return
            }

            val rawContent = try {
                File(profile.typed.path).readText()
            } catch (e: Exception) {
                stopAndAlert(Alert.EmptyConfiguration, e.message)
                return
            }
            if (rawContent.isBlank()) {
                stopAndAlert(Alert.EmptyConfiguration)
                return
            }

            val content = compileForVpnOrNormal(profile.id, rawContent)
            if (status.value != Status.Starting) return

            lastProfileName = profile.name
            withContext(Dispatchers.Main) {
                if (status.value == Status.Starting) {
                    notification.show(lastProfileName, R.string.status_starting)
                }
            }
            if (status.value != Status.Starting) return

            val server = synchronized(commandServerLock) { commandServer } ?: return
            DefaultNetworkMonitor.start()

            try {
                server.startOrReloadService(content, overrideOptions())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (status.value == Status.Stopping || status.value == Status.Stopped) {
                    DefaultNetworkMonitor.stop()
                    return
                }
                stopAndAlert(Alert.CreateService, e.message)
                return
            }

            if (server.needWIFIState()) {
                val wifiPermission =
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                        android.Manifest.permission.ACCESS_FINE_LOCATION
                    } else {
                        android.Manifest.permission.ACCESS_BACKGROUND_LOCATION
                    }
                if (!service.hasPermission(wifiPermission)) {
                    stopAndAlert(Alert.RequestLocationPermission)
                    return
                }
            }

            val transitioned = withContext(Dispatchers.Main) {
                if (status.value != Status.Starting) {
                    false
                } else {
                    setServiceStatus(Status.Started)
                    notification.show(lastProfileName, R.string.status_started)
                    true
                }
            }
            if (!transitioned) {
                // Stopped/cancelled while startOrReloadService was in flight: close and do not resurrect.
                val pfd = fileDescriptor
                if (pfd != null) {
                    runCatching { pfd.close() }
                    fileDescriptor = null
                }
                if (service is VPNService) {
                    VPNService.activeHttpProxy = null
                }
                DefaultNetworkMonitor.stop()
                closeCommandServer()
                return
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && Application.powerManager.isDeviceIdleMode) {
                serviceUpdateIdleMode()
            }
            notification.start()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (status.value != Status.Stopping && status.value != Status.Stopped) {
                stopAndAlert(Alert.StartService, e.message)
            }
            return
        }
    }

    override fun serviceStop() {
        notification.close()
        activeServiceStatus.value = Status.Starting
        status.postValue(Status.Starting)
        val pfd = fileDescriptor
        if (pfd != null) {
            pfd.close()
            fileDescriptor = null
        }
        commandServer?.let(::closeService)
    }

    override fun serviceReload() {
        runBlocking {
            serviceReload0()
        }
    }

    suspend fun serviceReload0() {
        val selectedProfileId = Settings.selectedProfile
        if (selectedProfileId == -1L) {
            stopAndAlert(Alert.EmptyConfiguration)
            return
        }

        val profile = ProfileManager.get(selectedProfileId)
        if (profile == null) {
            stopAndAlert(Alert.EmptyConfiguration)
            return
        }

        val rawContent = try {
            File(profile.typed.path).readText()
        } catch (e: Exception) {
            stopAndAlert(Alert.EmptyConfiguration, e.message)
            return
        }
        if (rawContent.isBlank()) {
            stopAndAlert(Alert.EmptyConfiguration)
            return
        }
        val content = try {
            compileForVpnOrNormal(profile.id, rawContent)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            stopAndAlert(Alert.CreateService, e.message)
            return
        }
        lastProfileName = profile.name
        val server = commandServer ?: return
        try {
            server.startOrReloadService(content, overrideOptions())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            stopAndAlert(Alert.CreateService, e.message)
            return
        }

        if (server.needWIFIState()) {
            val wifiPermission =
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    android.Manifest.permission.ACCESS_FINE_LOCATION
                } else {
                    android.Manifest.permission.ACCESS_BACKGROUND_LOCATION
                }
            if (!service.hasPermission(wifiPermission)) {
                stopAndAlert(Alert.RequestLocationPermission)
                return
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
            // Strip any "#userId" multi-user suffix left in shared settings from ROOT_TUN mode;
            // VpnService per-app package APIs only accept plain package names on Android.
            val appList = Settings.getEffectivePerAppProxyList().map { it.substringBefore('#') }.distinct()
            if (Settings.getEffectivePerAppProxyMode() == Settings.PER_APP_PROXY_INCLUDE) {
                includePackage = (appList + Application.application.packageName).toList()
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
        serviceReload()
    }

    @RequiresApi(Build.VERSION_CODES.M)
    private fun serviceUpdateIdleMode() {
        idleModeUpdates?.trySend(Application.powerManager.isDeviceIdleMode)
    }

    @OptIn(DelicateCoroutinesApi::class)
    private fun stopService() {
        if (status.value != Status.Started && status.value != Status.Starting) return
        setServiceStatus(Status.Stopping)
        if (receiverRegistered) {
            runCatching { service.unregisterReceiver(receiver) }
            receiverRegistered = false
        }
        notification.close()
        GlobalScope.launch(Dispatchers.IO) {
            val pfd = fileDescriptor
            if (pfd != null) {
                pfd.close()
                fileDescriptor = null
            }
            if (service is VPNService) {
                VPNService.activeHttpProxy = null
            }
            DefaultNetworkMonitor.stop()
            closeCommandServer()
            discardPowerReportDraft()
            PowerReportManager.refresh()
            Settings.startedByUser = false
            Settings.dataStore.flush()
            withContext(Dispatchers.Main) {
                notification.close()
                service.stopSelf()
                setServiceStatus(Status.Stopped)
            }
        }
    }

    private suspend fun closeCommandServer() {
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
        updates?.cancel()
        job?.cancelAndJoin()
        if (server != null) {
            closeService(server)
            server.use {
                it.goClose()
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

    private suspend fun stopAndAlert(type: Alert, message: String? = null) {
        Settings.startedByUser = false
        Settings.dataStore.flush()
        val pfd = fileDescriptor
        if (pfd != null) {
            pfd.close()
            fileDescriptor = null
        }
        if (service is VPNService) {
            VPNService.activeHttpProxy = null
        }
        DefaultNetworkMonitor.stop()
        closeCommandServer()
        withContext(Dispatchers.Main) {
            binder.broadcast { callback ->
                callback.onServiceAlert(type.ordinal, message)
            }
            if (status.value == Status.Stopping) {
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

    @OptIn(DelicateCoroutinesApi::class)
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
            notification.show(lastProfileName, textRes)
            return Service.START_NOT_STICKY
        }
        setServiceStatus(Status.Starting)
        notification.show(lastProfileName, R.string.status_starting)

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

        GlobalScope.launch(Dispatchers.IO) {
            Settings.startedByUser = true
            try {
                Application.application.setupLibbox()
                startCommandServer()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (status.value != Status.Stopping && status.value != Status.Stopped) {
                    stopAndAlert(Alert.StartCommandServer, e.message)
                }
                return@launch
            }
            if (status.value != Status.Starting) {
                closeCommandServer()
                return@launch
            }
            startService()
        }
        return Service.START_NOT_STICKY
    }

    internal fun onBind(): IBinder = binder

    internal fun onDestroy() {
        val updates = synchronized(commandServerLock) {
            idleModeUpdates.also { idleModeUpdates = null }
        }
        updates?.cancel()
        idleModeScope.cancel()
        if (status.value != Status.Stopped) {
            activeServiceStatus.value = Status.Stopped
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

    private suspend fun compileForVpnOrNormal(profileId: Long, rawContent: String): String {
        val overrides = OverrideManager.listEnabledForProfile(profileId).map { item ->
            OverrideEntry(item, OverrideManager.readContent(item))
        }
        val fullParams = RuntimeTunParams(
            // Use the concrete service type as ground truth rather than global DataStore state.
            runMode = if (service is VPNService) ServiceMode.VPN else ServiceMode.NORMAL,
            mtu = Settings.tunMtu,
            ipv6Enabled = Settings.tunIpv6Enabled,
            strictRoute = Settings.tunStrictRoute,
            bypassPrivateNetwork = Settings.tunBypassPrivateNetwork,
            stack = Settings.tunStack,
            udpMapping = Settings.tunUdpMapping,
            udpFiltering = Settings.tunUdpFiltering,
            udpTimeout = Settings.tunUdpTimeout,
            udpNatMax = Settings.tunUdpNatMax,
            appendHttpProxy = Settings.tunAppendHttpProxy,
            dnsOptimisticEnabled = Settings.dnsOptimisticEnabled,
            dnsOptimisticTimeout = Settings.dnsOptimisticTimeout,
            cacheStoreDns = Settings.cacheStoreDns,
            dnsStrategy = Settings.dnsStrategy,
            dnsTimeout = Settings.dnsTimeout,
            dnsCacheCapacity = Settings.dnsCacheCapacity,
            networkStrategy = Settings.routeNetworkStrategy,
            fallbackDelay = Settings.routeFallbackDelay,
            findProcess = Settings.routeFindProcess,
            sniffMode = Settings.routeSniffMode,
            sniffTimeout = Settings.routeSniffTimeout,
            tcpFastOpen = Settings.dialerTcpFastOpen,
            tcpMultiPath = Settings.dialerTcpMultiPath,
            udpFragment = Settings.dialerUdpFragment,
            connectTimeout = Settings.dialerConnectTimeout,
            tcpKeepAliveMode = Settings.dialerTcpKeepAliveMode,
        )
        // If the user explicitly runs VPN Service on a profile that lacks a tun inbound,
        // a TUN inbound must be provided or VpnService will have no tunnel fd (0 traffic).
        val rawHasTun = fullParams.runMode == ServiceMode.VPN &&
            runCatching { hasTunInbound(rawContent) }.getOrDefault(false)
        val needEnsureTun = fullParams.runMode == ServiceMode.VPN && !rawHasTun
        val needsLegacyStackMigration = fullParams.runMode == ServiceMode.VPN && hasLegacyGvisorStack(rawContent)

        // Fast path (upstream default behavior): pass the original profile bytes straight to libbox
        // when the profile already has TUN, has no unsupported legacy gvisor/mixed stack, and no
        // custom overrides / explicit tuning are active.
        if (
            shouldSkipCompilation(
                needEnsureTun,
                Settings.disableAllOverrides,
                overrides.isEmpty(),
                fullParams.hasNonDefaultTuning(),
                needsLegacyStackMigration,
            )
        ) {
            return rawContent
        }
        val tunParams = fullParams.copy(
            autoRedirect = false,
            perAppEnabled = false,
            // Re-check after overrides run: an override may remove or replace the profile's tun inbound.
            ensureTunInbound = fullParams.runMode == ServiceMode.VPN,
        )
        val result = ConfigCompiler.compile(
            rawConfig = rawContent,
            overrides = overrides,
            tunParams = tunParams,
            disableAllOverrides = Settings.disableAllOverrides,
            prettyPrint = false,
            validator = { checkConfig(it) },
        )
        if (result.error != null) {
            error(result.error)
        }
        return result.compiledJson
    }
}
