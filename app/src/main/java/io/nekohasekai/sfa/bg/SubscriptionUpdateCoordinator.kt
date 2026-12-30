package io.nekohasekai.sfa.bg

import io.nekohasekai.sfa.database.Profile
import io.nekohasekai.sfa.database.ProfileManager
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.database.TypedProfile
import io.nekohasekai.sfa.override.RuntimeConfigHelper
import io.nekohasekai.sfa.utils.DiagnosticRedaction
import io.nekohasekai.sfa.utils.HTTPClient
import io.nekohasekai.sfa.utils.HttpFetchResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Snapshot of the profile fields that govern a subscription fetch. Compared optimistically right
 * before committing a downloaded body so concurrent user edits or deletions are never clobbered.
 */
data class ProfileFetchIdentity(
    val type: TypedProfile.Type,
    val remoteUrl: String,
    val customUserAgent: String,
    val updateViaProxy: Boolean,
)

fun Profile.fetchIdentity(): ProfileFetchIdentity = ProfileFetchIdentity(
    type = typed.type,
    remoteUrl = typed.remoteURL,
    customUserAgent = typed.customUserAgent,
    updateViaProxy = typed.updateViaProxy,
)

enum class SubscriptionCommitStatus {
    UPDATED,
    UNCHANGED,
    STALE_SKIPPED,
    DELETED_SKIPPED,
}

data class SubscriptionUpdateOutcome(
    val status: SubscriptionCommitStatus,
    val profile: Profile? = null,
    val contentChanged: Boolean = false,
)

/**
 * Coordinates remote subscription updates across Dashboard, EditProfile, and WorkManager:
 * - Per-profile [Mutex] prevents racing downloads/writes on the same profile.
 * - Sorted-ID multi-profile locking prevents deadlocks during batch operations.
 * - Optimistic [ProfileFetchIdentity] guard avoids clobbering concurrent user edits or deleted rows.
 * - Rejects HTML error pages & invalid configs before writing disk.
 * - Coalesces burst reload/restart requests with a sticky restart flag.
 */
object SubscriptionUpdateCoordinator {
    private const val TAG = "SubscriptionUpdate"
    private const val RELOAD_COALESCE_DELAY_MS = 1_500L

    private val profileMutexes = ConcurrentHashMap<Long, Mutex>()
    private val reloadExecutionMutex = Mutex()
    private val reloadSignals = Channel<Unit>(Channel.CONFLATED)
    private val restartRequired = AtomicBoolean(false)
    private val reloadConsumerStarted = AtomicBoolean(false)

    internal fun mutexFor(profileId: Long): Mutex = profileMutexes.computeIfAbsent(profileId) { Mutex() }

    /** Acquires locks in ascending profile ID order to guarantee deadlock freedom. */
    suspend fun <T> withProfilesLock(profileIds: Collection<Long>, block: suspend () -> T): T {
        val sortedIds = profileIds.distinct().sorted()
        val acquired = ArrayList<Mutex>(sortedIds.size)
        try {
            for (id in sortedIds) {
                val m = mutexFor(id)
                m.lock()
                acquired.add(m)
            }
            return block()
        } finally {
            for (i in acquired.lastIndex downTo 0) {
                acquired[i].unlock()
            }
        }
    }

    /**
     * Evaluates whether a downloaded payload may still be committed to [latest] given the
     * [expectedIdentity] captured before network I/O. Pure helper for unit testing.
     */
    internal fun canCommit(
        latest: Profile?,
        expectedIdentity: ProfileFetchIdentity,
        requireAutoUpdate: Boolean,
    ): SubscriptionCommitStatus {
        if (latest == null) return SubscriptionCommitStatus.DELETED_SKIPPED
        if (latest.fetchIdentity() != expectedIdentity) return SubscriptionCommitStatus.STALE_SKIPPED
        if (requireAutoUpdate) {
            if (!latest.typed.autoUpdate) return SubscriptionCommitStatus.STALE_SKIPPED
        }
        return SubscriptionCommitStatus.UPDATED
    }

    internal fun isAutoUpdateStillDue(
        latest: Profile,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val elapsedSec = (nowMs - latest.typed.lastUpdated.time) / 1000L
        return elapsedSec >= latest.typed.autoUpdateInterval * 60L
    }

    suspend fun updateProfile(
        profile: Profile,
        overrideUrl: String? = null,
        overrideUserAgent: String? = null,
        overrideUseProxy: Boolean? = null,
        requireAutoUpdate: Boolean = false,
        fetcher: suspend (url: String, ua: String, useProxy: Boolean) -> HttpFetchResult = { url, ua, useProxy ->
            HTTPClient().use {
                it.getWithHeaders(
                    url = url,
                    customUserAgent = ua,
                    useProxy = useProxy,
                )
            }
        },
        validator: suspend (Long, String) -> Unit = { id, content ->
            RuntimeConfigHelper.validateRemoteProfileContent(id, content)
        },
    ): SubscriptionUpdateOutcome = withContext(Dispatchers.IO) {
        val expectedIdentity = profile.fetchIdentity()
        val effectiveUrl = overrideUrl?.takeIf { it.isNotBlank() } ?: profile.typed.remoteURL
        val effectiveUa = overrideUserAgent ?: profile.typed.customUserAgent
        val effectiveUseProxy = overrideUseProxy ?: profile.typed.updateViaProxy

        mutexFor(profile.id).withLock {
            // Re-check before network I/O in case another coroutine already deleted, edited,
            // or just finished updating this profile.
            val currentBeforeFetch = ProfileManager.get(profile.id)
            val preCheck = canCommit(currentBeforeFetch, expectedIdentity, requireAutoUpdate)
            if (preCheck != SubscriptionCommitStatus.UPDATED || currentBeforeFetch == null) {
                return@withLock SubscriptionUpdateOutcome(status = preCheck)
            }
            if (requireAutoUpdate && !isAutoUpdateStillDue(currentBeforeFetch)) {
                return@withLock SubscriptionUpdateOutcome(
                    status = SubscriptionCommitStatus.UNCHANGED,
                    profile = currentBeforeFetch,
                    contentChanged = false,
                )
            }

            val fetchRes = fetcher(effectiveUrl, effectiveUa, effectiveUseProxy)
            val content = fetchRes.body
            HTTPClient.validateNonHtmlPayload(content)
            validator(profile.id, content)

            val committed = ProfileManager.commitSubscriptionUpdate(
                profileId = profile.id,
                content = content,
                validator = { fresh ->
                    canCommit(fresh, expectedIdentity, requireAutoUpdate) == SubscriptionCommitStatus.UPDATED
                },
                applyMetadata = { fresh ->
                    fetchRes.userInfo?.let { info ->
                        fresh.typed.subscriptionUpload = info.upload
                        fresh.typed.subscriptionDownload = info.download
                        fresh.typed.subscriptionTotal = info.total
                        fresh.typed.subscriptionExpire = info.expire
                    }
                    fresh.typed.lastUpdated = Date()
                },
            )
            if (committed == null) {
                val latest = ProfileManager.get(profile.id)
                val status = canCommit(latest, expectedIdentity, requireAutoUpdate).let {
                    if (it == SubscriptionCommitStatus.UPDATED) SubscriptionCommitStatus.DELETED_SKIPPED else it
                }
                return@withLock SubscriptionUpdateOutcome(status = status)
            }
            val (updatedProfile, contentChanged) = committed

            SubscriptionUpdateOutcome(
                status = if (contentChanged) SubscriptionCommitStatus.UPDATED else SubscriptionCommitStatus.UNCHANGED,
                profile = updatedProfile,
                contentChanged = contentChanged,
            )
        }
    }

    /**
     * Coalesces burst reload/restart requests (e.g. background batch updates) into a single core
     * apply after [RELOAD_COALESCE_DELAY_MS]. A pending restart is never downgraded to a reload.
     */
    fun requestCoalescedReload(requireRestart: Boolean = false) {
        if (requireRestart) {
            restartRequired.set(true)
        }
        ensureReloadConsumer()
        reloadSignals.trySend(Unit)
    }

    /**
     * Executes a serialized reload/restart immediately and suspends until finished (for WorkManager
     * jobs that must complete core reload before returning and releasing their WakeLock).
     */
    suspend fun executeReloadNow(requireRestart: Boolean = false) {
        if (requireRestart) {
            restartRequired.set(true)
        }
        applyReloadInternal()
    }

    private suspend fun applyReloadInternal() {
        reloadExecutionMutex.withLock {
            val needsRestart = restartRequired.getAndSet(false)
            if (!ServiceTransitions.isAnyServiceActive()) return@withLock
            try {
                if (needsRestart) {
                    // Capture startedByUser BEFORE stopEverything() clears it during teardown.
                    val wasStartedByUser = Settings.startedByUser
                    val stopped = ServiceTransitions.stopEverything()
                    if (stopped && wasStartedByUser) {
                        BoxService.start()
                    }
                } else {
                    BoxService.reload()
                }
            } catch (e: CancellationException) {
                if (needsRestart) {
                    restartRequired.set(true)
                }
                throw e
            } catch (e: Throwable) {
                DiagnosticRedaction.logError(TAG, "Coalesced reload failed", e)
            }
        }
    }

    private fun ensureReloadConsumer() {
        if (!reloadConsumerStarted.compareAndSet(false, true)) return
        ServiceTransitions.scope.launch(Dispatchers.IO) {
            for (@Suppress("UNUSED_VARIABLE") signal in reloadSignals) {
                delay(RELOAD_COALESCE_DELAY_MS)
                // Drain any signals queued during the settle window.
                while (reloadSignals.tryReceive().isSuccess) {
                    // drained
                }
                applyReloadInternal()
            }
        }
    }
}
