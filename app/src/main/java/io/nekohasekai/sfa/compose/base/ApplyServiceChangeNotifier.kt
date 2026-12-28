package io.nekohasekai.sfa.compose.base

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import io.nekohasekai.sfa.bg.ServiceTransitions
import io.nekohasekai.sfa.constant.Status

@Composable
fun rememberApplyServiceChangeNotifier(
    serviceStatus: Status,
): (UiEvent.ApplyServiceChange.Mode) -> Unit {
    val latestStatus by rememberUpdatedState(serviceStatus)
    return remember {
        { mode ->
            // Read live status rather than a stale click-time capture so async callbacks finishing
            // after Starting -> Started still surface the Apply/Reload snackbar (MainActivity
            // performs the authoritative check against currentServiceStatus before showing it).
            if (latestStatus == Status.Started || ServiceTransitions.isAnyServiceStarted()) {
                GlobalEventBus.tryEmit(UiEvent.ApplyServiceChange(mode))
            }
        }
    }
}
