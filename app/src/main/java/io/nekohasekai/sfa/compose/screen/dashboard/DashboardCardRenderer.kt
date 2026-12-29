package io.nekohasekai.sfa.compose.screen.dashboard

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import io.nekohasekai.sfa.compose.navigation.NewProfileArgs
import io.nekohasekai.sfa.constant.Status
import io.nekohasekai.sfa.database.Profile
import io.nekohasekai.sfa.utils.CommandClient
import kotlinx.coroutines.flow.StateFlow

@Composable
fun DashboardCardRenderer(
    cardGroup: CardGroup,
    uiState: DashboardUiState,
    debugMetricsFlow: StateFlow<DashboardDebugMetrics>,
    connectionsMetricsFlow: StateFlow<DashboardConnectionsMetrics>,
    trafficMetricsFlow: StateFlow<DashboardTrafficMetrics>,
    serviceStatus: Status = Status.Stopped,
    onClashModeSelected: (String) -> Unit,
    onSystemProxyToggle: (Boolean) -> Unit,
    onToggleHideExitIp: () -> Unit = {},
    onRefreshExitInfo: () -> Unit = {},
    // Profile card specific props
    profiles: List<Profile> = emptyList(),
    selectedProfileId: Long = -1L,
    isLoading: Boolean = false,
    showAddProfileSheet: Boolean = false,
    showProfilePickerSheet: Boolean = false,
    updatingProfileId: Long? = null,
    updatedProfileId: Long? = null,
    onProfileSelected: (Long) -> Unit = {},
    onProfileEdit: (Profile) -> Unit = {},
    onProfileDelete: (Profile) -> Unit = {},
    onProfileShare: (Profile) -> Unit = {},
    onProfileShareURL: (Profile) -> Unit = {},
    onProfileUpdate: (Profile) -> Unit = {},
    onProfileMove: (Int, Int) -> Unit = { _, _ -> },
    onShowAddProfileSheet: () -> Unit = {},
    onHideAddProfileSheet: () -> Unit = {},
    onShowProfilePickerSheet: () -> Unit = {},
    onHideProfilePickerSheet: () -> Unit = {},
    onOpenNewProfile: (NewProfileArgs) -> Unit = {},
    commandClient: CommandClient? = null,
    modifier: Modifier = Modifier,
) {
    when (cardGroup) {
        CardGroup.RouteExit -> {
            if (uiState.isStatusVisible) {
                RouteExitCard(
                    breadcrumbs = uiState.routeBreadcrumbs,
                    clashMode = uiState.selectedClashMode,
                    exitInfo = uiState.exitInfo,
                    exitInfoLoading = uiState.exitInfoLoading,
                    exitInfoError = uiState.exitInfoError,
                    hideExitIp = uiState.hideExitIp,
                    onToggleHideExitIp = onToggleHideExitIp,
                    onRefreshExitInfo = onRefreshExitInfo,
                    modifier = modifier,
                )
            }
        }

        CardGroup.ClashMode -> {
            if (uiState.clashModeVisible) {
                ClashModeCard(
                    modes = uiState.clashModes,
                    selectedMode = uiState.selectedClashMode,
                    onModeSelected = onClashModeSelected,
                    modifier = modifier,
                )
            }
        }

        CardGroup.UploadTraffic -> {
            if (uiState.trafficVisible) {
                LiveUploadTrafficCard(
                    trafficMetricsFlow = trafficMetricsFlow,
                    modifier = modifier,
                )
            }
        }

        CardGroup.DownloadTraffic -> {
            if (uiState.trafficVisible) {
                LiveDownloadTrafficCard(
                    trafficMetricsFlow = trafficMetricsFlow,
                    modifier = modifier,
                )
            }
        }

        CardGroup.Debug -> {
            if (uiState.isStatusVisible) {
                LiveDebugCard(
                    debugMetricsFlow = debugMetricsFlow,
                    modifier = modifier,
                )
            }
        }

        CardGroup.Connections -> {
            if (uiState.trafficVisible) {
                LiveConnectionsCard(
                    connectionsMetricsFlow = connectionsMetricsFlow,
                    modifier = modifier,
                )
            }
        }

        CardGroup.SystemProxy -> {
            if (uiState.systemProxyVisible) {
                SystemProxyCard(
                    enabled = uiState.systemProxyEnabled,
                    isSwitching = uiState.systemProxySwitching,
                    onToggle = onSystemProxyToggle,
                    modifier = modifier,
                )
            }
        }

        CardGroup.Profiles -> {
            ProfilesCard(
                profiles = profiles,
                selectedProfileId = selectedProfileId,
                isLoading = isLoading,
                showAddProfileSheet = showAddProfileSheet,
                showProfilePickerSheet = showProfilePickerSheet,
                updatingProfileId = updatingProfileId,
                updatedProfileId = updatedProfileId,
                onProfileSelected = onProfileSelected,
                onProfileEdit = onProfileEdit,
                onProfileDelete = onProfileDelete,
                onProfileShare = onProfileShare,
                onProfileShareURL = onProfileShareURL,
                onProfileUpdate = onProfileUpdate,
                onProfileMove = onProfileMove,
                onShowAddProfileSheet = onShowAddProfileSheet,
                onHideAddProfileSheet = onHideAddProfileSheet,
                onShowProfilePickerSheet = onShowProfilePickerSheet,
                onHideProfilePickerSheet = onHideProfilePickerSheet,
                onOpenNewProfile = onOpenNewProfile,
            )
        }
    }
}

@Composable
private fun LiveUploadTrafficCard(
    trafficMetricsFlow: StateFlow<DashboardTrafficMetrics>,
    modifier: Modifier = Modifier,
) {
    val metrics by trafficMetricsFlow.collectAsState()
    UploadTrafficCard(
        uplink = metrics.uplink,
        uplinkTotal = metrics.uplinkTotal,
        uplinkHistory = metrics.uplinkHistory,
        modifier = modifier,
    )
}

@Composable
private fun LiveDownloadTrafficCard(
    trafficMetricsFlow: StateFlow<DashboardTrafficMetrics>,
    modifier: Modifier = Modifier,
) {
    val metrics by trafficMetricsFlow.collectAsState()
    DownloadTrafficCard(
        downlink = metrics.downlink,
        downlinkTotal = metrics.downlinkTotal,
        downlinkHistory = metrics.downlinkHistory,
        modifier = modifier,
    )
}

@Composable
private fun LiveDebugCard(
    debugMetricsFlow: StateFlow<DashboardDebugMetrics>,
    modifier: Modifier = Modifier,
) {
    val metrics by debugMetricsFlow.collectAsState()
    DebugCard(
        memory = metrics.memory,
        goroutines = metrics.goroutines,
        modifier = modifier,
    )
}

@Composable
private fun LiveConnectionsCard(
    connectionsMetricsFlow: StateFlow<DashboardConnectionsMetrics>,
    modifier: Modifier = Modifier,
) {
    val metrics by connectionsMetricsFlow.collectAsState()
    ConnectionsCard(
        connectionsIn = metrics.connectionsIn,
        connectionsOut = metrics.connectionsOut,
        modifier = modifier,
    )
}
