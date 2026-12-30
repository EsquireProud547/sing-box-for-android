package io.nekohasekai.sfa.database

import androidx.room.Room
import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.bg.UpdateProfileWork
import io.nekohasekai.sfa.constant.Path
import io.nekohasekai.sfa.ktx.writeTextAtomically
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

@Suppress("RedundantSuspendModifier")
object ProfileManager {
    private val callbacks = mutableListOf<() -> Unit>()
    private val mutationMutex = Mutex()

    fun registerCallback(callback: () -> Unit) {
        synchronized(callbacks) {
            callbacks.add(callback)
        }
    }

    fun unregisterCallback(callback: () -> Unit) {
        synchronized(callbacks) {
            callbacks.remove(callback)
        }
    }

    @OptIn(DelicateCoroutinesApi::class)
    private val instance by lazy {
        Application.application.getDatabasePath(Path.PROFILES_DATABASE_PATH).parentFile?.mkdirs()
        Room
            .databaseBuilder(
                Application.application,
                ProfileDatabase::class.java,
                Path.PROFILES_DATABASE_PATH,
            )
            .addMigrations(
                ProfileDatabase.MIGRATION_1_2,
                ProfileDatabase.MIGRATION_2_3,
                ProfileDatabase.MIGRATION_3_4,
                ProfileDatabase.MIGRATION_4_5,
            )
            .fallbackToDestructiveMigrationOnDowngrade()
            .enableMultiInstanceInvalidation()
            .setQueryExecutor { GlobalScope.launch { it.run() } }
            .build()
    }

    suspend fun nextOrder(): Long = instance.profileDao().nextOrder() ?: 0

    suspend fun nextFileID(): Long = instance.profileDao().nextFileID() ?: 1

    suspend fun get(id: Long): Profile? = instance.profileDao().get(id)

    fun getBlocking(id: Long): Profile? = instance.profileDao().get(id)

    suspend fun create(profile: Profile, andSelect: Boolean = false): Profile {
        val created = mutationMutex.withLock {
            profile.id = instance.profileDao().insert(profile)
            if (andSelect) {
                Settings.selectedProfile = profile.id
            }
            profile
        }
        onProfilesChanged()
        return created
    }

    /**
     * Atomically allocates a unique `configs/<fileID>.json` path, writes [configContent] to disk,
     * assigns `userOrder`, and inserts [profile] under [mutationMutex] so concurrent imports,
     * creations, or profile merges can never allocate the same file ID and overwrite each other.
     */
    suspend fun createWithConfig(
        profile: Profile,
        configContent: String,
        configDirectory: File = File(Application.application.filesDir, "configs"),
        andSelect: Boolean = false,
    ): Profile {
        val created = mutationMutex.withLock {
            configDirectory.mkdirs()
            var candidateId = instance.profileDao().nextFileID() ?: 1L
            var configFile = File(configDirectory, "$candidateId.json")
            while (configFile.exists()) {
                candidateId++
                configFile = File(configDirectory, "$candidateId.json")
            }
            profile.userOrder = instance.profileDao().nextOrder() ?: 0L
            profile.typed.path = configFile.path
            configFile.writeTextAtomically(configContent)
            try {
                profile.id = instance.profileDao().insert(profile)
                if (andSelect) {
                    Settings.selectedProfile = profile.id
                }
                profile
            } catch (e: Throwable) {
                runCatching { configFile.delete() }
                throw e
            }
        }
        onProfilesChanged()
        return created
    }

    suspend fun update(profile: Profile): Int {
        val res = mutationMutex.withLock {
            instance.profileDao().update(profile)
        }
        if (res > 0) {
            onProfilesChanged()
        }
        return res
    }

    suspend fun update(profiles: List<Profile>): Int {
        val res = mutationMutex.withLock {
            instance.profileDao().update(profiles)
        }
        if (res > 0) {
            onProfilesChanged()
        }
        return res
    }

    /**
     * Atomically verifies [profileId] still exists and satisfies [validator] under [mutationMutex],
     * writes [content] to disk if changed, and updates only subscription metadata fields on the
     * fresh DB row so concurrent deletes or user edits (name/icon/autoUpdate/order) are never clobbered.
     */
    suspend fun commitSubscriptionUpdate(
        profileId: Long,
        content: String,
        validator: (Profile?) -> Boolean,
        applyMetadata: (Profile) -> Unit,
    ): Pair<Profile, Boolean>? {
        val result = mutationMutex.withLock {
            val fresh = instance.profileDao().get(profileId)
            if (fresh == null || !validator(fresh)) {
                return@withLock null
            }
            val file = File(fresh.typed.path)
            val previousContent = if (file.exists()) runCatching { file.readText() }.getOrNull() else null
            val contentChanged = previousContent == null || previousContent != content
            if (contentChanged) {
                file.writeTextAtomically(content)
            }
            applyMetadata(fresh)
            val updatedRows = instance.profileDao().update(fresh)
            if (updatedRows <= 0) {
                return@withLock null
            }
            fresh to contentChanged
        }
        if (result != null) {
            onProfilesChanged()
        }
        return result
    }

    suspend fun delete(profile: Profile): Int {
        val res = mutationMutex.withLock {
            val existing = instance.profileDao().get(profile.id)
            val deleted = instance.profileDao().delete(profile)
            if (deleted > 0) {
                if (Settings.selectedProfile == profile.id) {
                    Settings.selectedProfile = -1L
                }
                val paths = linkedSetOf<String>()
                if (!existing?.typed?.path.isNullOrBlank()) paths.add(existing.typed.path)
                if (profile.typed.path.isNotBlank()) paths.add(profile.typed.path)
                for (path in paths) {
                    runCatching { File(path).delete() }
                }
            }
            deleted
        }
        if (res > 0) {
            withContext(NonCancellable) {
                try {
                    OverrideManager.deleteByScopeProfileIds(listOf(profile.id))
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                }
                onProfilesChanged()
            }
        }
        return res
    }

    suspend fun delete(profiles: List<Profile>): Int {
        val deletedProfiles = mutationMutex.withLock {
            val deletedList = mutableListOf<Profile>()
            for (profile in profiles) {
                val existing = instance.profileDao().get(profile.id)
                if (instance.profileDao().delete(profile) > 0) {
                    deletedList.add(existing ?: profile)
                    if (Settings.selectedProfile == profile.id) {
                        Settings.selectedProfile = -1L
                    }
                    val paths = linkedSetOf<String>()
                    if (!existing?.typed?.path.isNullOrBlank()) paths.add(existing.typed.path)
                    if (profile.typed.path.isNotBlank()) paths.add(profile.typed.path)
                    for (path in paths) {
                        runCatching { File(path).delete() }
                    }
                }
            }
            deletedList
        }
        if (deletedProfiles.isNotEmpty()) {
            withContext(NonCancellable) {
                try {
                    OverrideManager.deleteByScopeProfileIds(deletedProfiles.map { it.id })
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                }
                onProfilesChanged()
            }
        }
        return deletedProfiles.size
    }

    suspend fun list(): List<Profile> = instance.profileDao().list()

    private suspend fun onProfilesChanged() {
        UpdateProfileWork.reconfigureUpdater()
        val snapshot = synchronized(callbacks) { callbacks.toList() }
        for (callback in snapshot) {
            callback()
        }
    }

    fun remoteServerDao(): RemoteServer.Dao = instance.remoteServerDao()

    fun overrideDao(): OverrideItem.Dao = instance.overrideDao()
}
