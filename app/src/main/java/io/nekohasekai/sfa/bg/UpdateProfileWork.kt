package io.nekohasekai.sfa.bg

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.compose.screen.override.fetchRemoteOverrideBody
import io.nekohasekai.sfa.compose.screen.override.validateRemoteOverrideBody
import io.nekohasekai.sfa.constant.ServiceMode
import io.nekohasekai.sfa.database.OverrideItem
import io.nekohasekai.sfa.database.OverrideManager
import io.nekohasekai.sfa.database.ProfileManager
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.database.TypedProfile
import io.nekohasekai.sfa.ktx.writeTextAtomically
import io.nekohasekai.sfa.override.RuntimeConfigHelper
import io.nekohasekai.sfa.utils.HTTPClient
import kotlinx.coroutines.CancellationException
import java.io.File
import java.util.Date
import java.util.concurrent.TimeUnit

class UpdateProfileWork {
    companion object {
        private const val WORK_NAME = "UpdateProfile"
        private const val TAG = "UpdateProfileWork"
        internal const val OVERRIDE_AUTO_UPDATE_INTERVAL_MINUTES = 60L
        internal const val MIN_SCHEDULE_LEAD_MS = 60_000L

        internal fun computeNextScheduleTime(
            nowMs: Long,
            profileSchedules: List<Pair<Long, Long>>,
            overrideLastUpdatedMs: List<Long>,
        ): Long {
            val profileNextTime = profileSchedules.minOfOrNull { (lastUpdatedMs, intervalMinutes) ->
                val intervalMs = TimeUnit.MINUTES.toMillis(intervalMinutes.coerceAtLeast(15L))
                if (lastUpdatedMs <= 0L) nowMs + MIN_SCHEDULE_LEAD_MS else lastUpdatedMs + intervalMs
            }
            val overrideIntervalMs = TimeUnit.MINUTES.toMillis(OVERRIDE_AUTO_UPDATE_INTERVAL_MINUTES)
            val overrideNextTime = overrideLastUpdatedMs.minOfOrNull { lastUpdatedMs ->
                if (lastUpdatedMs <= 0L) nowMs + MIN_SCHEDULE_LEAD_MS else lastUpdatedMs + overrideIntervalMs
            }
            val earliest = listOfNotNull(profileNextTime, overrideNextTime).minOrNull()
                ?: (nowMs + overrideIntervalMs)
            return earliest.coerceAtLeast(nowMs + MIN_SCHEDULE_LEAD_MS)
        }

        suspend fun reconfigureUpdater() {
            runCatching {
                reconfigureUpdater0()
            }.onFailure {
                Log.e(TAG, "reconfigureUpdater", it)
            }
        }

        private suspend fun reconfigureUpdater0() {
            val remoteProfiles =
                ProfileManager.list()
                    .filter { it.typed.type == TypedProfile.Type.Remote && it.typed.autoUpdate }
            val remoteOverrides =
                OverrideManager.list()
                    .filter { it.remoteUrl.isNotBlank() && it.autoUpdate }
            if (remoteProfiles.isEmpty() && remoteOverrides.isEmpty()) {
                WorkManager.getInstance(Application.application).cancelUniqueWork(WORK_NAME)
                return
            }

            val profileMinInterval = remoteProfiles.minOfOrNull { it.typed.autoUpdateInterval.toLong() }
            val overrideInterval = if (remoteOverrides.isNotEmpty()) OVERRIDE_AUTO_UPDATE_INTERVAL_MINUTES else null
            val updateInterval = listOfNotNull(profileMinInterval, overrideInterval).min().coerceAtLeast(15L)

            val nextUpdateTime = computeNextScheduleTime(
                nowMs = System.currentTimeMillis(),
                profileSchedules = remoteProfiles.map { it.typed.lastUpdated.time to it.typed.autoUpdateInterval.toLong() },
                overrideLastUpdatedMs = remoteOverrides.map { it.lastUpdated },
            )

            WorkManager.getInstance(Application.application).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                PeriodicWorkRequest.Builder(UpdateTask::class.java, updateInterval, TimeUnit.MINUTES)
                    .setNextScheduleTimeOverride(nextUpdateTime)
                    .setBackoffCriteria(BackoffPolicy.LINEAR, 15, TimeUnit.MINUTES)
                    .build(),
            )
        }
    }

    class UpdateTask(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
        override suspend fun doWork(): Result {
            Settings.dataStore.initialize()
            Application.application.setupLibbox()
            var needsReload = false
            val remoteProfiles =
                ProfileManager.list()
                    .filter { it.typed.type == TypedProfile.Type.Remote && it.typed.autoUpdate }
            val remoteOverrides =
                OverrideManager.list()
                    .filter { it.remoteUrl.isNotBlank() && it.autoUpdate }
            if (remoteProfiles.isEmpty() && remoteOverrides.isEmpty()) return Result.success()
            var success = true
            val selectedProfile = Settings.selectedProfile
            for (profile in remoteProfiles) {
                val lastSeconds =
                    (System.currentTimeMillis() - profile.typed.lastUpdated.time) / 1000L
                if (lastSeconds < profile.typed.autoUpdateInterval * 60) {
                    continue
                }
                try {
                    val fetchRes = HTTPClient().use {
                        it.getWithHeaders(
                            url = profile.typed.remoteURL,
                            customUserAgent = profile.typed.customUserAgent,
                            useProxy = profile.typed.updateViaProxy,
                        )
                    }
                    val content = fetchRes.body
                    RuntimeConfigHelper.validateRemoteProfileContent(profile.id, content)
                    // Re-read the latest profile row so we never recreate a deleted profile's
                    // file or clobber concurrent user edits made while the download was in flight.
                    val latest = ProfileManager.get(profile.id) ?: continue
                    val file = File(latest.typed.path)
                    if (!file.exists() || file.readText() != content) {
                        file.writeTextAtomically(content)
                        if (latest.id == selectedProfile) {
                            needsReload = true
                        }
                    }
                    fetchRes.userInfo?.let { info ->
                        latest.typed.subscriptionUpload = info.upload
                        latest.typed.subscriptionDownload = info.download
                        latest.typed.subscriptionTotal = info.total
                        latest.typed.subscriptionExpire = info.expire
                    }
                    latest.typed.lastUpdated = Date()
                    ProfileManager.update(latest)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "update profile ${profile.name}", e)
                    success = false
                }
            }
            val allowProxyFallback = Settings.serviceMode == ServiceMode.ROOT_TUN ||
                Settings.serviceMode == ServiceMode.NORMAL
            for (item in remoteOverrides) {
                val lastSeconds = (System.currentTimeMillis() - item.lastUpdated) / 1000L
                if (lastSeconds < OVERRIDE_AUTO_UPDATE_INTERVAL_MINUTES * 60L) {
                    continue
                }
                try {
                    val body = fetchRemoteOverrideBody(
                        url = item.remoteUrl,
                        preferProxy = item.updateViaProxy,
                        allowProxyFallback = !item.updateViaProxy && allowProxyFallback,
                    )
                    validateRemoteOverrideBody(body = body, type = item.type)
                    val latest = OverrideManager.get(item.id) ?: continue
                    val prevContent = OverrideManager.readContent(latest)
                    val contentChanged = prevContent != body
                    val updated = latest.copy(lastUpdated = System.currentTimeMillis())
                    if (contentChanged) {
                        OverrideManager.update(updated, body)
                        val appliesToSelected = latest.enabled &&
                            !Settings.disableAllOverrides &&
                            (latest.scopeProfileId == OverrideItem.SCOPE_GLOBAL || latest.scopeProfileId == selectedProfile)
                        if (appliesToSelected) {
                            needsReload = true
                        }
                    } else {
                        OverrideManager.update(updated)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "update override ${item.name}", e)
                    success = false
                }
            }
            if (needsReload) {
                runCatching {
                    BoxService.reload()
                }
            }
            return if (success) {
                Result.success()
            } else {
                Result.retry()
            }
        }
    }
}
