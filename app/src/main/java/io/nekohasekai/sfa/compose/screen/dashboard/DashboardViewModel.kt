package io.nekohasekai.sfa.compose.screen.dashboard

import androidx.compose.runtime.Immutable
import androidx.lifecycle.viewModelScope
import io.nekohasekai.libbox.OutboundGroup
import io.nekohasekai.libbox.StatusMessage
import io.nekohasekai.libbox.formatBytes
import io.nekohasekai.libbox.newStandaloneCommandClient
import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.R
import io.nekohasekai.sfa.bg.BoxService
import io.nekohasekai.sfa.bg.ServiceTransitions
import io.nekohasekai.sfa.bg.SubscriptionCommitStatus
import io.nekohasekai.sfa.bg.SubscriptionUpdateCoordinator
import io.nekohasekai.sfa.compose.base.BaseViewModel
import io.nekohasekai.sfa.compose.base.UiEvent
import io.nekohasekai.sfa.constant.ServiceMode
import io.nekohasekai.sfa.constant.Status
import io.nekohasekai.sfa.database.Profile
import io.nekohasekai.sfa.database.ProfileManager
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.database.TypedProfile
import io.nekohasekai.sfa.utils.AppLifecycleObserver
import io.nekohasekai.sfa.utils.CommandClient
import io.nekohasekai.sfa.utils.CommandTarget
import io.nekohasekai.sfa.utils.DiagnosticRedaction
import io.nekohasekai.sfa.utils.ExitInfoClient
import io.nekohasekai.sfa.utils.ExitNetworkInfo
import io.nekohasekai.sfa.utils.RemoteControlManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import java.util.Collections

internal val ZERO_TRAFFIC_HISTORY: List<Float> = List(30) { 0f }

enum class CardGroup(val pairGroup: CardPairGroup? = null) {
    RouteExit,
    ClashMode,
    UploadTraffic(CardPairGroup.Traffic),
    DownloadTraffic(CardPairGroup.Traffic),
    Debug(CardPairGroup.Statistics),
    Connections(CardPairGroup.Statistics),
    SystemProxy,
    Profiles,
}

enum class CardPairGroup {
    Traffic,
    Statistics,
}

@Immutable
data class DashboardDebugMetrics(
    val memory: String = "",
    val goroutines: String = "",
)

@Immutable
data class DashboardConnectionsMetrics(
    val connectionsIn: String = "0",
    val connectionsOut: String = "0",
    val connectionsCount: Int = 0,
)

@Immutable
data class DashboardTrafficMetrics(
    val uplink: String = "0 B/s",
    val downlink: String = "0 B/s",
    val uplinkTotal: String = "0 B",
    val downlinkTotal: String = "0 B",
    val uplinkHistory: List<Float> = ZERO_TRAFFIC_HISTORY,
    val downlinkHistory: List<Float> = ZERO_TRAFFIC_HISTORY,
)

data class DashboardUiState(
    val serviceStatus: Status = Status.Stopped,
    val profiles: List<Profile> = emptyList(),
    val selectedProfileId: Long = -1L,
    val selectedProfileName: String? = null,
    val isLoading: Boolean = false,
    val hasGroups: Boolean = false,
    val groupsCount: Int = 0,
    val serviceStartTime: Long? = null,
    val deprecatedNotes: List<DeprecatedNote> = emptyList(),
    val showDeprecatedDialog: Boolean = false,
    val showAddProfileSheet: Boolean = false,
    val showProfilePickerSheet: Boolean = false,
    val updatingProfileId: Long? = null,
    val updatedProfileId: Long? = null,
    // Status visibility (structural; high-frequency metrics live in separate StateFlows)
    val isStatusVisible: Boolean = false,
    val trafficVisible: Boolean = false,
    // Clash Mode
    val clashModeVisible: Boolean = false,
    val clashModes: List<String> = emptyList(),
    val selectedClashMode: String = "",
    // Route Breadcrumbs & Observed Exit ASN
    val routeBreadcrumbs: RouteBreadcrumbSummary = RouteBreadcrumbSummary(),
    val exitInfo: ExitNetworkInfo? = null,
    val exitInfoLoading: Boolean = false,
    val exitInfoError: String? = null,
    val hideExitIp: Boolean = false,
    // System Proxy
    val systemProxyVisible: Boolean = false,
    val systemProxyEnabled: Boolean = false,
    val systemProxySwitching: Boolean = false,
    // Card visibility settings
    val visibleCards: Set<CardGroup> =
        setOf(
            CardGroup.RouteExit,
            CardGroup.ClashMode,
            CardGroup.UploadTraffic,
            CardGroup.DownloadTraffic,
            CardGroup.Debug,
            CardGroup.Connections,
            CardGroup.SystemProxy,
            CardGroup.Profiles,
        ),
    val cardOrder: List<CardGroup> =
        listOf(
            CardGroup.RouteExit,
            CardGroup.UploadTraffic,
            CardGroup.DownloadTraffic,
            CardGroup.Debug,
            CardGroup.Connections,
            CardGroup.SystemProxy,
            CardGroup.ClashMode,
            CardGroup.Profiles,
        ),
    val showCardSettingsDialog: Boolean = false,
) {
    data class DeprecatedNote(val message: String, val migrationLink: String?)
}

// DashboardViewModel now only uses UiEvent for all events
// No need for DashboardEvent anymore as all events are handled globally

class DashboardViewModel :
    BaseViewModel<DashboardUiState, UiEvent>(),
    CommandClient.Handler {
    private val _serviceStatus = MutableStateFlow(Status.Stopped)
    val serviceStatus: StateFlow<Status> = _serviceStatus.asStateFlow()

    // Dedicated high-frequency telemetry streams so 1 Hz updates only recompose leaf cards
    // instead of MainActivity.App(), NavHost, DashboardScreen, and unrelated cards.
    private val _debugMetrics = MutableStateFlow(DashboardDebugMetrics())
    val debugMetrics: StateFlow<DashboardDebugMetrics> = _debugMetrics.asStateFlow()

    private val _connectionsMetrics = MutableStateFlow(DashboardConnectionsMetrics())
    val connectionsMetrics: StateFlow<DashboardConnectionsMetrics> = _connectionsMetrics.asStateFlow()

    private val _trafficMetrics = MutableStateFlow(DashboardTrafficMetrics())
    val trafficMetrics: StateFlow<DashboardTrafficMetrics> = _trafficMetrics.asStateFlow()

    private var reloadStartedAtJob: Job? = null
    private var exitInfoJob: Job? = null

    // Raw status caches (Main thread only) to avoid per-second JNI formatBytes() & list churn while idle.
    private var lastMemoryBytes: Long = -1L
    private var lastMemoryFormatted: String = ""
    private var lastUplinkBytes: Long = -1L
    private var lastUplinkFormatted: String = "0 B/s"
    private var lastDownlinkBytes: Long = -1L
    private var lastDownlinkFormatted: String = "0 B/s"
    private var lastUplinkTotalBytes: Long = -1L
    private var lastUplinkTotalFormatted: String = "0 B"
    private var lastDownlinkTotalBytes: Long = -1L
    private var lastDownlinkTotalFormatted: String = "0 B"
    private var lastGoroutines: Int = -1
    private var lastGoroutinesFormatted: String = ""
    private var lastConnectionsIn: Int = -1
    private var lastConnectionsInFormatted: String = "0"
    private var lastConnectionsOut: Int = -1
    private var lastConnectionsOutFormatted: String = "0"
    private var uplinkHistoryHasNonZero: Boolean = false
    private var downlinkHistoryHasNonZero: Boolean = false

    private fun resetStatusCaches(resetHistoryFlags: Boolean) {
        lastMemoryBytes = -1L
        lastMemoryFormatted = ""
        lastUplinkBytes = -1L
        lastUplinkFormatted = "0 B/s"
        lastDownlinkBytes = -1L
        lastDownlinkFormatted = "0 B/s"
        lastUplinkTotalBytes = -1L
        lastUplinkTotalFormatted = "0 B"
        lastDownlinkTotalBytes = -1L
        lastDownlinkTotalFormatted = "0 B"
        lastGoroutines = -1
        lastGoroutinesFormatted = ""
        lastConnectionsIn = -1
        lastConnectionsInFormatted = "0"
        lastConnectionsOut = -1
        lastConnectionsOutFormatted = "0"
        if (resetHistoryFlags) {
            uplinkHistoryHasNonZero = false
            downlinkHistoryHasNonZero = false
        }
    }

    internal val commandClient =
        CommandClient(
            viewModelScope,
            listOf(
                CommandClient.ConnectionType.Status,
                CommandClient.ConnectionType.ClashMode,
                CommandClient.ConnectionType.Groups,
            ),
            this,
        )

    override fun createInitialState(): DashboardUiState {
        val savedOrder = loadItemOrder()
        val disabledItems = loadDisabledItems()

        // Calculate visible items (all items minus disabled)
        val allItems = CardGroup.values().toSet()
        val visibleCards = allItems - disabledItems

        return DashboardUiState(
            cardOrder = savedOrder,
            visibleCards = visibleCards,
        )
    }

    init {
        loadProfiles()
        ProfileManager.registerCallback(::onProfilesChanged)

        viewModelScope.launch {
            combine(
                AppLifecycleObserver.isForeground,
                RemoteControlManager.remoteServer,
                RemoteControlManager.isConnected,
                _serviceStatus,
            ) { foreground, remoteServer, remoteConnected, status ->
                SessionTarget(
                    connect = foreground &&
                        if (remoteServer != null) remoteConnected else status == Status.Started,
                    remoteServerId = remoteServer?.id,
                )
            }.distinctUntilChanged().collect { target ->
                if (target.connect) {
                    commandClient.connect()
                } else {
                    commandClient.disconnect()
                }
            }
        }
        viewModelScope.launch {
            ExitInfoClient.cachedInfo.collect { info ->
                if (_serviceStatus.value != Status.Started || RemoteControlManager.remoteServer.value != null) {
                    return@collect
                }
                if (info != null) {
                    val stateSnapshot = currentState
                    val routeLeaf = stateSnapshot.routeBreadcrumbs.fullPath.lastOrNull().orEmpty()
                    val clashMode = stateSnapshot.selectedClashMode
                    val expectedKey = ExitInfoClient.currentRoutingContextKey(routeLeaf, clashMode)
                    val expectedPrefix = expectedKey.substringBeforeLast('|').substringBeforeLast('|') + "|"
                    val matches = info.contextKey == expectedKey ||
                        (routeLeaf.isEmpty() && clashMode.isEmpty() && info.contextKey.startsWith(expectedPrefix))
                    if (matches) {
                        updateState { copy(exitInfo = info, exitInfoError = null) }
                    }
                } else {
                    updateState { copy(exitInfo = null) }
                }
            }
        }
    }

    private data class SessionTarget(val connect: Boolean, val remoteServerId: Long?)

    override fun onCleared() {
        super.onCleared()
        ProfileManager.unregisterCallback(::onProfilesChanged)
        commandClient.disconnect()
    }

    private var loadProfilesJob: Job? = null
    private val moveProfileMutex = Mutex()

    private fun onProfilesChanged() {
        loadProfiles()
    }

    private fun loadProfiles() {
        loadProfilesJob?.cancel()
        loadProfilesJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val profiles = ProfileManager.list()
                val selectedId = Settings.selectedProfile

                withContext(Dispatchers.Main) {
                    updateState {
                        copy(
                            profiles = profiles,
                            selectedProfileId = selectedId,
                            selectedProfileName = profiles.find { it.id == selectedId }?.name,
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                sendError(e)
            }
        }
    }

    private fun checkDeprecatedNotes() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                // Check if deprecated warnings are disabled
                if (Settings.disableDeprecatedWarnings) {
                    return@launch
                }

                val notes = checkNotNull(newStandaloneCommandClient()).use { it.getDeprecatedNotes() }
                if (notes.isNotEmpty()) {
                    val notesList = notes.map { note ->
                        DashboardUiState.DeprecatedNote(
                            message = note.message,
                            migrationLink = note.migrationLink,
                        )
                    }
                    withContext(Dispatchers.Main) {
                        updateState {
                            copy(
                                deprecatedNotes = notesList,
                                showDeprecatedDialog = notesList.isNotEmpty(),
                            )
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
            }
        }
    }

    fun toggleService() {
        when (currentState.serviceStatus) {
            Status.Starting, Status.Started -> stopService()
            Status.Stopped -> sendGlobalEvent(UiEvent.RequestStartService)
            else -> { /* Ignore while transitioning */ }
        }
    }

    private fun stopService() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                BoxService.stop()
                // Status will be updated via updateServiceStatus callback
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                sendError(e)
            }
        }
    }

    fun dismissDeprecatedNote() {
        val notes = currentState.deprecatedNotes
        if (notes.isNotEmpty()) {
            updateState {
                copy(
                    deprecatedNotes = notes.drop(1),
                    showDeprecatedDialog = notes.size > 1,
                )
            }
        }
    }

    fun selectProfile(profileId: Long) {
        if (currentState.isLoading) return

        viewModelScope.launch(Dispatchers.IO) {
            try {
                updateState { copy(isLoading = true) }
                ProfileManager.get(profileId) ?: return@launch

                Settings.selectedProfile = profileId
                applySelectedProfile()

                withContext(Dispatchers.Main) {
                    loadProfiles()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                sendError(e)
            } finally {
                updateState { copy(isLoading = false) }
            }
        }
    }

    private suspend fun applySelectedProfile() {
        if (_serviceStatus.value != Status.Started) return
        if (Settings.detectServiceMode() == Settings.serviceMode) {
            BoxService.reload()
            return
        }
        val stoppedCleanly = if (Settings.serviceMode == ServiceMode.ROOT_TUN) {
            ServiceTransitions.stopEverything()
        } else {
            BoxService.stop()
            for (i in 0 until 120) {
                if (_serviceStatus.value == Status.Stopped) {
                    break
                }
                delay(100L)
            }
            _serviceStatus.value == Status.Stopped
        }
        if (stoppedCleanly) {
            sendGlobalEvent(UiEvent.RequestStartService)
        }
    }

    fun editProfile(profile: Profile) {
        updateState { copy(showProfilePickerSheet = false) }
        sendGlobalEvent(UiEvent.EditProfile(profile.id))
    }

    fun deleteProfile(profile: Profile) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                // Update UI immediately for responsiveness
                withContext(Dispatchers.Main) {
                    updateState {
                        copy(
                            profiles = profiles.filter { p -> p.id != profile.id },
                        )
                    }
                }
                // Then delete from database
                ProfileManager.delete(profile)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Reload profiles if deletion fails
                loadProfiles()
                sendError(e)
            }
        }
    }

    fun shareProfile(profile: Profile) {
        // Handled directly in ProfilesCard
    }

    fun shareProfileURL(profile: Profile) {
        // Handled directly in ProfilesCard
    }

    fun updateProfile(profile: Profile) {
        if (profile.typed.type != TypedProfile.Type.Remote) return

        viewModelScope.launch(Dispatchers.IO) {
            withContext(Dispatchers.Main) {
                updateState { copy(updatingProfileId = profile.id) }
            }

            try {
                val outcome = SubscriptionUpdateCoordinator.updateProfile(profile = profile)
                if (
                    outcome.status == SubscriptionCommitStatus.DELETED_SKIPPED ||
                    outcome.status == SubscriptionCommitStatus.STALE_SKIPPED
                ) {
                    loadProfiles()
                    withContext(Dispatchers.Main) {
                        updateState { copy(updatingProfileId = null) }
                    }
                    return@launch
                }

                if (outcome.contentChanged && profile.id == Settings.selectedProfile) {
                    try {
                        applySelectedProfile()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        sendError(e)
                    }
                }

                loadProfiles()

                withContext(Dispatchers.Main) {
                    updateState { copy(updatingProfileId = null, updatedProfileId = profile.id) }
                }

                withContext(Dispatchers.Main) {
                    delay(1500)
                    updateState { copy(updatedProfileId = null) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                sendErrorMessage(
                    Application.application.getString(
                        R.string.failed_update_profile,
                        DiagnosticRedaction.formatThrowable(e),
                    ),
                )
                withContext(Dispatchers.Main) {
                    updateState { copy(updatingProfileId = null) }
                }
            }
        }
    }

    fun moveProfile(from: Int, to: Int) {
        val currentProfiles = currentState.profiles.toMutableList()
        if (from !in currentProfiles.indices || to !in currentProfiles.indices || from == to) {
            return
        }

        if (from < to) {
            for (i in from until to) {
                Collections.swap(currentProfiles, i, i + 1)
            }
        } else {
            for (i in from downTo to + 1) {
                Collections.swap(currentProfiles, i, i - 1)
            }
        }

        // Update UI immediately
        updateState { copy(profiles = currentProfiles) }

        val desiredOrderIds = currentProfiles.map { it.id }
        // Persist user order using fresh DB rows under mutex so concurrent subscription/profile
        // edits are never overwritten by stale UI Profile snapshots.
        viewModelScope.launch(Dispatchers.IO) {
            try {
                moveProfileMutex.lock()
                try {
                    val latestById = ProfileManager.list().associateBy { it.id }
                    val updated = mutableListOf<Profile>()
                    var nextOrder = 0L
                    for (id in desiredOrderIds) {
                        val row = latestById[id] ?: continue
                        row.userOrder = nextOrder++
                        updated.add(row)
                    }
                    for ((id, row) in latestById) {
                        if (id !in desiredOrderIds) {
                            row.userOrder = nextOrder++
                            updated.add(row)
                        }
                    }
                    if (updated.isNotEmpty()) {
                        ProfileManager.update(updated)
                    }
                } finally {
                    moveProfileMutex.unlock()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                sendError(e)
            }
        }
    }

    fun showAddProfileSheet() {
        updateState { copy(showAddProfileSheet = true) }
    }

    fun hideAddProfileSheet() {
        updateState { copy(showAddProfileSheet = false) }
    }

    fun showProfilePickerSheet() {
        updateState { copy(showProfilePickerSheet = true) }
    }

    fun hideProfilePickerSheet() {
        updateState { copy(showProfilePickerSheet = false) }
    }

    fun updateServiceStatus(status: Status) {
        viewModelScope.launch {
            _serviceStatus.emit(status)
            updateState {
                copy(
                    serviceStatus = status,
                    isStatusVisible =
                    if (RemoteControlManager.remoteServer.value != null) {
                        isStatusVisible
                    } else {
                        status == Status.Starting || status == Status.Started
                    },
                )
            }
            handleServiceStatusChange(status)
        }
    }

    private fun handleServiceStatusChange(status: Status) {
        val isRemote = RemoteControlManager.remoteServer.value != null
        when (status) {
            Status.Started -> {
                checkDeprecatedNotes()
                if (isRemote) {
                    return
                }
                reloadSystemProxyStatus()
                reloadStartedAt()
                if (CardGroup.RouteExit in currentState.visibleCards) {
                    refreshExitInfo(forceRefresh = false, initialDelayMs = 800L)
                }
            }

            Status.Stopped -> {
                reloadStartedAtJob?.cancel()
                reloadStartedAtJob = null
                exitInfoJob?.cancel()
                exitInfoJob = null
                ExitInfoClient.clearCache()
                if (isRemote) {
                    return
                }
                resetStatusCaches(resetHistoryFlags = true)
                _debugMetrics.value = DashboardDebugMetrics()
                _connectionsMetrics.value = DashboardConnectionsMetrics()
                _trafficMetrics.value = DashboardTrafficMetrics()
                updateState {
                    copy(
                        hasGroups = false,
                        groupsCount = 0,
                        serviceStartTime = null,
                        clashModeVisible = false,
                        routeBreadcrumbs = RouteBreadcrumbSummary(),
                        exitInfo = null,
                        exitInfoLoading = false,
                        exitInfoError = null,
                        systemProxyVisible = false,
                        trafficVisible = false,
                    )
                }
            }

            else -> {}
        }
    }

    private fun reloadStartedAt() {
        reloadStartedAtJob?.cancel()
        reloadStartedAtJob = viewModelScope.launch(Dispatchers.IO) {
            repeat(6) { attempt ->
                try {
                    val startedAt = checkNotNull(newStandaloneCommandClient()).use { it.getStartedAt() }
                    if (startedAt > 0L) {
                        withContext(Dispatchers.Main) {
                            updateState {
                                copy(serviceStartTime = startedAt)
                            }
                        }
                        return@launch
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
                if (attempt < 5) {
                    delay(400L)
                }
            }
            withContext(Dispatchers.Main) {
                updateState {
                    copy(serviceStartTime = null)
                }
            }
        }
    }

    private fun reloadSystemProxyStatus() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val status = checkNotNull(newStandaloneCommandClient()).use { it.getSystemProxyStatus() }
                withContext(Dispatchers.Main) {
                    updateState {
                        copy(
                            systemProxyVisible = status.available,
                            systemProxyEnabled = status.enabled,
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Ignore errors
            }
        }
    }

    fun toggleSystemProxy(enabled: Boolean) {
        if (currentState.systemProxySwitching) return

        viewModelScope.launch(Dispatchers.IO) {
            try {
                updateState { copy(systemProxySwitching = true) }
                Settings.systemProxyEnabled = enabled
                checkNotNull(newStandaloneCommandClient()).use { it.setSystemProxyEnabled(enabled) }
                delay(1000L)
                withContext(Dispatchers.Main) {
                    updateState {
                        copy(
                            systemProxyEnabled = enabled,
                            systemProxySwitching = false,
                        )
                    }
                }
            } catch (e: CancellationException) {
                updateState { copy(systemProxySwitching = false) }
                throw e
            } catch (e: Exception) {
                sendError(e)
                updateState { copy(systemProxySwitching = false) }
            }
        }
    }

    fun selectClashMode(mode: String) {
        val changed = mode != currentState.selectedClashMode
        viewModelScope.launch(Dispatchers.IO) {
            try {
                CommandTarget.useStandaloneClient { it.setClashMode(mode) }
                // Update UI state directly without reconnecting
                withContext(Dispatchers.Main) {
                    updateState {
                        copy(selectedClashMode = mode)
                    }
                    if (changed && _serviceStatus.value == Status.Started && CardGroup.RouteExit in currentState.visibleCards) {
                        refreshExitInfo(forceRefresh = true, initialDelayMs = 400L)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                sendError(e)
            }
        }
    }

    // CommandClient.Handler implementation
    override fun onConnected() {
        viewModelScope.launch(Dispatchers.Main) {
            updateState { copy(isStatusVisible = true) }
            // Returning from remote control skipped the local reloads that
            // normally run when the service starts.
            if (RemoteControlManager.remoteServer.value == null && _serviceStatus.value == Status.Started) {
                reloadSystemProxyStatus()
                reloadStartedAt()
            }
        }
    }

    override fun onDisconnected() {
        viewModelScope.launch(Dispatchers.Main) {
            resetStatusCaches(resetHistoryFlags = false)
            _debugMetrics.value = DashboardDebugMetrics()
            updateState {
                copy(
                    isStatusVisible = false,
                )
            }
        }
    }

    private fun advanceTrafficHistory(
        current: List<Float>,
        nextBytes: Long,
        hadNonZero: Boolean,
    ): Pair<List<Float>, Boolean> {
        if (nextBytes == 0L && !hadNonZero) {
            return current to false
        }
        val nextVal = nextBytes.toFloat()
        val size = current.size.coerceAtLeast(1)
        var hasNonZero = nextVal != 0f
        val updated = ArrayList<Float>(size)
        for (i in 1 until size) {
            val v = current[i]
            if (v != 0f) hasNonZero = true
            updated.add(v)
        }
        updated.add(nextVal)
        return if (hasNonZero) {
            updated to true
        } else {
            ZERO_TRAFFIC_HISTORY to false
        }
    }

    override fun updateStatus(status: StatusMessage) {
        viewModelScope.launch(Dispatchers.Main) {
            val memoryBytes = status.memory
            val newMemory = if (memoryBytes == lastMemoryBytes) {
                lastMemoryFormatted
            } else {
                formatBytes(memoryBytes).also {
                    lastMemoryBytes = memoryBytes
                    lastMemoryFormatted = it
                }
            }
            val goroutinesCount = status.goroutines
            val newGoroutines = if (goroutinesCount == lastGoroutines) {
                lastGoroutinesFormatted
            } else {
                goroutinesCount.toString().also {
                    lastGoroutines = goroutinesCount
                    lastGoroutinesFormatted = it
                }
            }
            val connsIn = status.connectionsIn
            val newConnectionsIn = if (connsIn == lastConnectionsIn) {
                lastConnectionsInFormatted
            } else {
                connsIn.toString().also {
                    lastConnectionsIn = connsIn
                    lastConnectionsInFormatted = it
                }
            }
            val connsOut = status.connectionsOut
            val newConnectionsOut = if (connsOut == lastConnectionsOut) {
                lastConnectionsOutFormatted
            } else {
                connsOut.toString().also {
                    lastConnectionsOut = connsOut
                    lastConnectionsOutFormatted = it
                }
            }
            val uplinkBytes = status.uplink
            val newUplink = if (uplinkBytes == lastUplinkBytes) {
                lastUplinkFormatted
            } else {
                "${formatBytes(uplinkBytes)}/s".also {
                    lastUplinkBytes = uplinkBytes
                    lastUplinkFormatted = it
                }
            }
            val downlinkBytes = status.downlink
            val newDownlink = if (downlinkBytes == lastDownlinkBytes) {
                lastDownlinkFormatted
            } else {
                "${formatBytes(downlinkBytes)}/s".also {
                    lastDownlinkBytes = downlinkBytes
                    lastDownlinkFormatted = it
                }
            }
            val uplinkTotalBytes = status.uplinkTotal
            val newUplinkTotal = if (uplinkTotalBytes == lastUplinkTotalBytes) {
                lastUplinkTotalFormatted
            } else {
                formatBytes(uplinkTotalBytes).also {
                    lastUplinkTotalBytes = uplinkTotalBytes
                    lastUplinkTotalFormatted = it
                }
            }
            val downlinkTotalBytes = status.downlinkTotal
            val newDownlinkTotal = if (downlinkTotalBytes == lastDownlinkTotalBytes) {
                lastDownlinkTotalFormatted
            } else {
                formatBytes(downlinkTotalBytes).also {
                    lastDownlinkTotalBytes = downlinkTotalBytes
                    lastDownlinkTotalFormatted = it
                }
            }

            if (status.trafficAvailable && !currentState.trafficVisible) {
                // Only flip trafficVisible once per service session; never emit uiState on 1 Hz ticks.
                updateState {
                    if (trafficVisible) this else copy(trafficVisible = true)
                }
            }

            val curDebug = _debugMetrics.value
            if (newMemory != curDebug.memory || newGoroutines != curDebug.goroutines) {
                _debugMetrics.value = DashboardDebugMetrics(
                    memory = newMemory,
                    goroutines = newGoroutines,
                )
            }

            val curConns = _connectionsMetrics.value
            if (
                connsIn != curConns.connectionsCount ||
                newConnectionsIn != curConns.connectionsIn ||
                newConnectionsOut != curConns.connectionsOut
            ) {
                _connectionsMetrics.value = DashboardConnectionsMetrics(
                    connectionsIn = newConnectionsIn,
                    connectionsOut = newConnectionsOut,
                    connectionsCount = connsIn,
                )
            }

            val curTraffic = _trafficMetrics.value
            val (newUplinkHistory, upNonZero) = advanceTrafficHistory(
                curTraffic.uplinkHistory,
                uplinkBytes,
                uplinkHistoryHasNonZero,
            )
            uplinkHistoryHasNonZero = upNonZero
            val (newDownlinkHistory, downNonZero) = advanceTrafficHistory(
                curTraffic.downlinkHistory,
                downlinkBytes,
                downlinkHistoryHasNonZero,
            )
            downlinkHistoryHasNonZero = downNonZero
            if (
                newUplink != curTraffic.uplink ||
                newDownlink != curTraffic.downlink ||
                newUplinkTotal != curTraffic.uplinkTotal ||
                newDownlinkTotal != curTraffic.downlinkTotal ||
                newUplinkHistory !== curTraffic.uplinkHistory ||
                newDownlinkHistory !== curTraffic.downlinkHistory
            ) {
                _trafficMetrics.value = DashboardTrafficMetrics(
                    uplink = newUplink,
                    downlink = newDownlink,
                    uplinkTotal = newUplinkTotal,
                    downlinkTotal = newDownlinkTotal,
                    uplinkHistory = newUplinkHistory,
                    downlinkHistory = newDownlinkHistory,
                )
            }
        }
    }

    override fun initializeClashMode(modeList: List<String>, currentMode: String) {
        viewModelScope.launch(Dispatchers.Main) {
            updateState {
                copy(
                    clashModeVisible = modeList.size > 1,
                    clashModes = modeList,
                    selectedClashMode = currentMode,
                )
            }
        }
    }

    override fun updateClashMode(newMode: String) {
        viewModelScope.launch(Dispatchers.Main) {
            val prevMode = currentState.selectedClashMode
            updateState {
                copy(selectedClashMode = newMode)
            }
            if (prevMode.isNotBlank() && prevMode != newMode && _serviceStatus.value == Status.Started && CardGroup.RouteExit in currentState.visibleCards) {
                refreshExitInfo(forceRefresh = true, initialDelayMs = 400L)
            }
        }
    }

    fun toggleHideExitIp() {
        updateState { copy(hideExitIp = !hideExitIp) }
    }

    fun refreshExitInfo(forceRefresh: Boolean = true, initialDelayMs: Long = 0L) {
        if (RemoteControlManager.remoteServer.value != null) return
        exitInfoJob?.cancel()
        exitInfoJob = viewModelScope.launch(Dispatchers.IO) {
            if (initialDelayMs > 0L) {
                delay(initialDelayMs)
            }
            if (_serviceStatus.value != Status.Started) return@launch
            val stateSnapshot = currentState
            val routeLeaf = stateSnapshot.routeBreadcrumbs.fullPath.lastOrNull().orEmpty()
            val clashMode = stateSnapshot.selectedClashMode
            ExitInfoClient.updateActiveRouteContext(routeLeaf, clashMode)
            withContext(Dispatchers.Main) {
                updateState { copy(exitInfoLoading = true, exitInfoError = null) }
            }
            val result = ExitInfoClient.fetchExitInfo(
                forceRefresh = forceRefresh,
                routeLeaf = routeLeaf,
                clashMode = clashMode,
            )
            withContext(Dispatchers.Main) {
                if (_serviceStatus.value != Status.Started) {
                    updateState { copy(exitInfoLoading = false) }
                    return@withContext
                }
                result.onSuccess { info ->
                    updateState { copy(exitInfo = info, exitInfoLoading = false, exitInfoError = null) }
                }.onFailure { err ->
                    if (err is CancellationException) {
                        updateState { copy(exitInfoLoading = false) }
                        return@onFailure
                    }
                    updateState {
                        copy(
                            exitInfoLoading = false,
                            exitInfoError = DiagnosticRedaction.formatThrowable(err),
                        )
                    }
                }
            }
        }
    }

    override fun updateGroups(newGroups: MutableList<OutboundGroup>) {
        val breadcrumbs = newGroups.toRouteBreadcrumbSummary()
        val hasGroups = newGroups.isNotEmpty()
        val count = newGroups.size
        viewModelScope.launch(Dispatchers.Main) {
            val prevLeaf = currentState.routeBreadcrumbs.fullPath.lastOrNull().orEmpty()
            val newLeaf = breadcrumbs.fullPath.lastOrNull().orEmpty()
            val leafSwitched = prevLeaf.isNotEmpty() && newLeaf.isNotEmpty() && prevLeaf != newLeaf
            updateState {
                if (hasGroups == this.hasGroups && count == this.groupsCount && breadcrumbs == this.routeBreadcrumbs) {
                    this
                } else {
                    copy(
                        hasGroups = hasGroups,
                        groupsCount = count,
                        routeBreadcrumbs = breadcrumbs,
                    )
                }
            }
            if (leafSwitched && _serviceStatus.value == Status.Started && CardGroup.RouteExit in currentState.visibleCards) {
                refreshExitInfo(forceRefresh = true, initialDelayMs = 600L)
            }
        }
    }

    fun toggleCardSettingsDialog() {
        updateState {
            copy(showCardSettingsDialog = !showCardSettingsDialog)
        }
    }

    fun toggleCardVisibility(cardGroup: CardGroup) {
        // Profiles card cannot be disabled
        if (cardGroup == CardGroup.Profiles) {
            return
        }

        updateState {
            val newVisibleCards =
                if (visibleCards.contains(cardGroup)) {
                    visibleCards - cardGroup
                } else {
                    visibleCards + cardGroup
                }
            // Save disabled items to settings
            saveDisabledItems(newVisibleCards)
            // Also save the current order if not already saved (indicates user has configured dashboard)
            if (Settings.dashboardItemOrder.isBlank()) {
                saveItemOrder(cardOrder)
            }
            copy(visibleCards = newVisibleCards)
        }
    }

    fun closeCardSettingsDialog() {
        updateState {
            copy(showCardSettingsDialog = false)
        }
    }

    fun reorderCards(newOrder: List<CardGroup>) {
        updateState {
            saveItemOrder(newOrder)
            copy(cardOrder = newOrder)
        }
    }

    fun resetCardOrder() {
        // Clear saved settings to restore defaults
        Settings.dashboardItemOrder = ""
        Settings.dashboardDisabledItems = emptySet()

        updateState {
            copy(
                cardOrder = getDefaultItemOrder(),
                visibleCards = CardGroup.values().toSet(),
            )
        }
    }

    // Helper functions for serialization
    private fun getDefaultItemOrder() = listOf(
        CardGroup.RouteExit,
        CardGroup.UploadTraffic,
        CardGroup.DownloadTraffic,
        CardGroup.Debug,
        CardGroup.Connections,
        CardGroup.SystemProxy,
        CardGroup.ClashMode,
        CardGroup.Profiles,
    )

    private fun loadItemOrder(): List<CardGroup> {
        val savedOrder = Settings.dashboardItemOrder
        if (savedOrder.isBlank()) {
            return getDefaultItemOrder()
        }

        return try {
            val jsonArray = JSONArray(savedOrder)
            val order = mutableListOf<CardGroup>()

            for (i in 0 until jsonArray.length()) {
                val itemName = jsonArray.getString(i)
                stringToCardGroup(itemName)?.let { order.add(it) }
            }

            // Add any new items that aren't in the saved order
            val allItems = CardGroup.values().toSet()
            val savedItems = order.toSet()
            val newItems = allItems - savedItems

            order.addAll(newItems)
            order
        } catch (e: JSONException) {
            getDefaultItemOrder()
        }
    }

    private fun saveItemOrder(order: List<CardGroup>) {
        val jsonArray = JSONArray()
        order.forEach { item ->
            jsonArray.put(cardGroupToString(item))
        }
        Settings.dashboardItemOrder = jsonArray.toString()
    }

    private fun loadDisabledItems(): Set<CardGroup> {
        val savedDisabled = Settings.dashboardDisabledItems
        // Filter out Profiles from disabled items (it cannot be disabled)
        return savedDisabled.mapNotNull { stringToCardGroup(it) }
            .filter { it != CardGroup.Profiles }
            .toSet()
    }

    private fun saveDisabledItems(visibleCards: Set<CardGroup>) {
        val allItems = CardGroup.values().toSet()
        // Always ensure Profiles is in visibleCards (cannot be disabled)
        val actualVisibleCards = visibleCards + CardGroup.Profiles
        val disabledItems = allItems - actualVisibleCards
        Settings.dashboardDisabledItems = disabledItems.map { cardGroupToString(it) }.toSet()
    }

    private fun cardGroupToString(card: CardGroup): String = card.name

    private fun stringToCardGroup(name: String): CardGroup? = try {
        CardGroup.valueOf(name)
    } catch (e: IllegalArgumentException) {
        null
    }
}
