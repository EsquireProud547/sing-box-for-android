package io.nekohasekai.sfa.compose.screen.profile

import android.app.Application
import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.nekohasekai.sfa.R
import io.nekohasekai.sfa.bg.BoxService
import io.nekohasekai.sfa.bg.ServiceTransitions
import io.nekohasekai.sfa.bg.SubscriptionCommitStatus
import io.nekohasekai.sfa.bg.SubscriptionUpdateCoordinator
import io.nekohasekai.sfa.constant.ServiceMode
import io.nekohasekai.sfa.database.Profile
import io.nekohasekai.sfa.database.ProfileManager
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.database.TypedProfile
import io.nekohasekai.sfa.utils.DiagnosticRedaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class EditProfileUiState(
    val profile: Profile? = null,
    val name: String = "",
    val icon: String? = null,
    val profileType: TypedProfile.Type? = null,
    val remoteUrl: String = "",
    val autoUpdate: Boolean = false,
    val autoUpdateInterval: Int = 60,
    val autoUpdateIntervalText: String = "60",
    val customUserAgent: String = "",
    val updateViaProxy: Boolean = false,
    val lastUpdated: Date? = null,
    // Original values for change detection
    val originalName: String = "",
    val originalIcon: String? = null,
    val originalRemoteUrl: String = "",
    val originalAutoUpdate: Boolean = false,
    val originalAutoUpdateInterval: Int = 60,
    val originalCustomUserAgent: String = "",
    val originalUpdateViaProxy: Boolean = false,
    // State flags
    val hasChanges: Boolean = false,
    val isLoading: Boolean = true,
    val isUpdating: Boolean = false,
    val showUpdateSuccess: Boolean = false,
    val isSaving: Boolean = false,
    val errorMessage: String? = null,
    val autoUpdateIntervalError: String? = null,
    val showIconDialog: Boolean = false,
)

class EditProfileViewModel(application: Application) : AndroidViewModel(application) {
    private val _uiState = MutableStateFlow(EditProfileUiState())
    val uiState: StateFlow<EditProfileUiState> = _uiState.asStateFlow()

    // Store the content to export when user selects a file location
    var pendingExportContent: String? = null
    var pendingExportFileName: String? = null

    fun loadProfile(profileId: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val profile = ProfileManager.get(profileId)
                if (profile == null) {
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            errorMessage = getApplication<Application>().getString(R.string.error_profile_not_found),
                        )
                    }
                    return@launch
                }

                val typedProfile = profile.typed
                _uiState.update {
                    it.copy(
                        profile = profile,
                        name = profile.name,
                        originalName = profile.name,
                        icon = profile.icon,
                        originalIcon = profile.icon,
                        profileType = typedProfile.type,
                        remoteUrl = typedProfile.remoteURL,
                        originalRemoteUrl = typedProfile.remoteURL,
                        autoUpdate = typedProfile.autoUpdate,
                        originalAutoUpdate = typedProfile.autoUpdate,
                        autoUpdateInterval = typedProfile.autoUpdateInterval,
                        autoUpdateIntervalText = typedProfile.autoUpdateInterval.toString(),
                        originalAutoUpdateInterval = typedProfile.autoUpdateInterval,
                        customUserAgent = typedProfile.customUserAgent,
                        originalCustomUserAgent = typedProfile.customUserAgent,
                        updateViaProxy = typedProfile.updateViaProxy,
                        originalUpdateViaProxy = typedProfile.updateViaProxy,
                        lastUpdated = typedProfile.lastUpdated,
                        isLoading = false,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        errorMessage = DiagnosticRedaction.formatThrowable(e),
                    )
                }
            }
        }
    }

    fun updateName(name: String) {
        _uiState.update { state ->
            state.copy(
                name = name,
                hasChanges =
                checkHasChanges(
                    state.copy(name = name),
                ),
            )
        }
    }

    fun updateIcon(icon: String?) {
        _uiState.update { state ->
            state.copy(
                icon = icon,
                hasChanges =
                checkHasChanges(
                    state.copy(icon = icon),
                ),
            )
        }
    }

    fun showIconDialog() {
        _uiState.update { it.copy(showIconDialog = true) }
    }

    fun hideIconDialog() {
        _uiState.update { it.copy(showIconDialog = false) }
    }

    fun updateRemoteUrl(url: String) {
        _uiState.update { state ->
            state.copy(
                remoteUrl = url,
                hasChanges =
                checkHasChanges(
                    state.copy(remoteUrl = url),
                ),
            )
        }
    }

    fun updateAutoUpdate(enabled: Boolean) {
        _uiState.update { state ->
            state.copy(
                autoUpdate = enabled,
                hasChanges =
                checkHasChanges(
                    state.copy(autoUpdate = enabled),
                ),
            )
        }
    }

    fun updateCustomUserAgent(ua: String) {
        _uiState.update { state ->
            state.copy(
                customUserAgent = ua,
                hasChanges = checkHasChanges(state.copy(customUserAgent = ua)),
            )
        }
    }

    fun updateViaProxy(enabled: Boolean) {
        _uiState.update { state ->
            state.copy(
                updateViaProxy = enabled,
                hasChanges = checkHasChanges(state.copy(updateViaProxy = enabled)),
            )
        }
    }

    fun updateAutoUpdateInterval(interval: String) {
        val parsed = interval.trim().toIntOrNull()
        val error =
            when {
                interval.isBlank() -> getApplication<Application>().getString(R.string.profile_input_required)
                parsed == null || parsed < 15 -> getApplication<Application>().getString(R.string.profile_auto_update_interval_minimum_hint)
                else -> null
            }

        _uiState.update { state ->
            val nextInterval = parsed ?: state.autoUpdateInterval
            state.copy(
                autoUpdateInterval = nextInterval,
                autoUpdateIntervalText = interval,
                autoUpdateIntervalError = error,
                hasChanges =
                if (error == null) {
                    checkHasChanges(state.copy(autoUpdateInterval = nextInterval))
                } else {
                    state.hasChanges
                },
            )
        }
    }

    private fun checkHasChanges(state: EditProfileUiState): Boolean = state.name != state.originalName ||
        state.icon != state.originalIcon ||
        state.remoteUrl != state.originalRemoteUrl ||
        state.autoUpdate != state.originalAutoUpdate ||
        state.autoUpdateInterval != state.originalAutoUpdateInterval ||
        state.customUserAgent != state.originalCustomUserAgent ||
        state.updateViaProxy != state.originalUpdateViaProxy

    fun saveChanges() {
        val state = _uiState.value
        val profile = state.profile ?: return

        if (state.autoUpdateIntervalError != null) {
            return
        }

        // Run persistence and any follow-up service reload on Application-lived ServiceTransitions.scope
        // so navigating back immediately after tapping Save cannot abort the Room update mid-flight.
        ServiceTransitions.scope.launch {
            _uiState.update { it.copy(isSaving = true) }

            try {
                val trimmedUa = state.customUserAgent.trim()
                val saved = SubscriptionUpdateCoordinator.withProfilesLock(listOf(profile.id)) {
                    // Re-read the latest row so concurrent subscription updates (userinfo/lastUpdated)
                    // are not clobbered and a concurrently deleted profile is never resurrected.
                    val latest = ProfileManager.get(profile.id) ?: return@withProfilesLock null
                    latest.name = state.name
                    latest.icon = state.icon
                    latest.typed.remoteURL = state.remoteUrl
                    latest.typed.autoUpdate = state.autoUpdate
                    latest.typed.autoUpdateInterval = state.autoUpdateInterval
                    latest.typed.customUserAgent = trimmedUa
                    latest.typed.updateViaProxy = state.updateViaProxy
                    ProfileManager.update(latest)
                    latest
                }
                if (saved == null) {
                    _uiState.update {
                        it.copy(
                            isSaving = false,
                            errorMessage = getApplication<Application>().getString(R.string.error_profile_not_found),
                        )
                    }
                    return@launch
                }

                // If proxy update was just enabled in ROOT_TUN mode, reload so the on-demand
                // local loopback mixed inbound becomes available immediately.
                if (!state.originalUpdateViaProxy && state.updateViaProxy && Settings.serviceMode == ServiceMode.ROOT_TUN) {
                    runCatching { BoxService.reload() }
                }

                // Update UI state with new original values
                _uiState.update {
                    it.copy(
                        profile = saved,
                        lastUpdated = saved.typed.lastUpdated,
                        customUserAgent = trimmedUa,
                        originalName = state.name,
                        originalIcon = state.icon,
                        originalRemoteUrl = state.remoteUrl,
                        originalAutoUpdate = state.autoUpdate,
                        originalAutoUpdateInterval = state.autoUpdateInterval,
                        originalCustomUserAgent = trimmedUa,
                        originalUpdateViaProxy = state.updateViaProxy,
                        hasChanges = false,
                        isSaving = false,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isSaving = false,
                        errorMessage = DiagnosticRedaction.formatThrowable(e),
                    )
                }
            }
        }
    }

    fun updateRemoteProfile() {
        val state = _uiState.value
        val profile = state.profile ?: return

        if (profile.typed.type != TypedProfile.Type.Remote) return

        viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(isUpdating = true) }

            try {
                // Fetch remote config using current visible UI values so editing UA/proxy/URL
                // and tapping Update immediately honors the user's changes.
                val effectiveUrl = state.remoteUrl.ifBlank { profile.typed.remoteURL }
                val effectiveUa = state.customUserAgent.trim()
                val effectiveUseProxy = state.updateViaProxy
                val outcome = SubscriptionUpdateCoordinator.updateProfile(
                    profile = profile,
                    overrideUrl = effectiveUrl,
                    overrideUserAgent = effectiveUa,
                    overrideUseProxy = effectiveUseProxy,
                )
                val latest = outcome.profile
                if (
                    latest == null ||
                    outcome.status == SubscriptionCommitStatus.DELETED_SKIPPED ||
                    outcome.status == SubscriptionCommitStatus.STALE_SKIPPED
                ) {
                    _uiState.update { it.copy(isUpdating = false) }
                    return@launch
                }

                // Update UI state with success indicator while preserving unsaved form fields
                _uiState.update {
                    it.copy(
                        profile = latest,
                        lastUpdated = latest.typed.lastUpdated,
                        isUpdating = false,
                        showUpdateSuccess = true,
                    )
                }

                // Reload service if needed
                if (outcome.contentChanged && latest.id == Settings.selectedProfile) {
                    try {
                        BoxService.reload()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Service reload errors are not critical
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isUpdating = false,
                        errorMessage = DiagnosticRedaction.formatThrowable(e),
                    )
                }
            }
        }
    }

    fun clearError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    fun clearUpdateSuccess() {
        _uiState.update { it.copy(showUpdateSuccess = false) }
    }

    fun prepareExport(context: Context): String? {
        val state = _uiState.value
        val profile = state.profile ?: return null

        return try {
            // Read the configuration file
            val configFile = File(profile.typed.path)
            if (!configFile.exists()) {
                Toast.makeText(context, R.string.error_configuration_file_not_found, Toast.LENGTH_SHORT).show()
                return null
            }

            val content = configFile.readText()
            val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val fileName = "${profile.name.replace(" ", "_")}_$timestamp.json"

            // Store content for later when user picks location
            pendingExportContent = content
            pendingExportFileName = fileName

            fileName
        } catch (e: Exception) {
            Toast.makeText(
                context,
                context.getString(
                    R.string.failed_read_configuration,
                    DiagnosticRedaction.formatThrowable(e),
                ),
                Toast.LENGTH_SHORT,
            ).show()
            null
        }
    }

    fun saveExportToUri(context: Context, uri: Uri) {
        val content = pendingExportContent ?: return

        viewModelScope.launch(Dispatchers.IO) {
            try {
                context.contentResolver.openOutputStream(uri)?.use { outputStream ->
                    outputStream.write(content.toByteArray())
                }

                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        context,
                        R.string.success_configuration_exported,
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        context,
                        context.getString(
                            R.string.failed_export_configuration,
                            DiagnosticRedaction.formatThrowable(e),
                        ),
                        Toast.LENGTH_LONG,
                    ).show()
                }
            } finally {
                // Clear pending export data
                pendingExportContent = null
                pendingExportFileName = null
            }
        }
    }
}
