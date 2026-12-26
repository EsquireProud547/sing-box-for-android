package io.nekohasekai.sfa.bg

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.nekohasekai.libbox.checkConfig
import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.database.ProfileManager
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.database.TypedProfile
import io.nekohasekai.sfa.ktx.writeTextAtomically
import io.nekohasekai.sfa.utils.HTTPClient
import kotlinx.coroutines.CancellationException
import java.io.File
import java.util.Date
import java.util.concurrent.TimeUnit

class UpdateProfileWork {
    companion object {
        private const val WORK_NAME = "UpdateProfile"
        private const val TAG = "UpdateProfileWork"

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
            if (remoteProfiles.isEmpty()) {
                WorkManager.getInstance(Application.application).cancelUniqueWork(WORK_NAME)
                return
            }

            val updateInterval = remoteProfiles.minOf { it.typed.autoUpdateInterval }.toLong()
            val nextUpdateTime =
                remoteProfiles.minOf { it.typed.lastUpdated.time + TimeUnit.MINUTES.toMillis(it.typed.autoUpdateInterval.toLong()) }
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
            Application.application.setupLibbox()
            var selectedProfileUpdated = false
            val remoteProfiles =
                ProfileManager.list()
                    .filter { it.typed.type == TypedProfile.Type.Remote && it.typed.autoUpdate }
            if (remoteProfiles.isEmpty()) return Result.success()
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
                    checkConfig(content)
                    // Re-read the latest profile row so we never recreate a deleted profile's
                    // file or clobber concurrent user edits made while the download was in flight.
                    val latest = ProfileManager.get(profile.id) ?: continue
                    val file = File(latest.typed.path)
                    if (!file.exists() || file.readText() != content) {
                        file.writeTextAtomically(content)
                        if (latest.id == selectedProfile) {
                            selectedProfileUpdated = true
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
            if (selectedProfileUpdated) {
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
