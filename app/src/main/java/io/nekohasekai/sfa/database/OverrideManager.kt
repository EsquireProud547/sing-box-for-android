package io.nekohasekai.sfa.database

import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.bg.UpdateProfileWork
import io.nekohasekai.sfa.ktx.writeTextAtomically
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.FileNotFoundException

@Suppress("RedundantSuspendModifier")
object OverrideManager {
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

    private fun dao(): OverrideItem.Dao = ProfileManager.overrideDao()

    fun overridesDir(): File = File(Application.application.filesDir, "overrides").apply {
        mkdirs()
    }

    fun fileFor(id: Long, type: String): File {
        val ext = when (type) {
            OverrideItem.TYPE_YAML -> "yaml"
            OverrideItem.TYPE_JSON -> "json"
            else -> "js"
        }
        return File(overridesDir(), "override_$id.$ext")
    }

    suspend fun nextOrder(): Long = dao().nextOrder() ?: 0L

    suspend fun get(id: Long): OverrideItem? = dao().get(id)

    suspend fun list(): List<OverrideItem> = dao().list()

    suspend fun listEnabledForProfile(profileId: Long): List<OverrideItem> = dao().listEnabledForProfile(profileId)

    fun listEnabledForProfileBlocking(profileId: Long): List<OverrideItem> = dao().listEnabledForProfile(profileId)

    suspend fun create(item: OverrideItem, content: String): OverrideItem {
        val created = mutationMutex.withLock {
            item.userOrder = nextOrder()
            item.id = dao().insert(item)
            val file = fileFor(item.id, item.type)
            try {
                file.writeTextAtomically(content)
                item.path = file.absolutePath
                dao().update(item)
            } catch (e: Throwable) {
                runCatching { file.delete() }
                runCatching { dao().delete(item) }
                throw e
            }
            item
        }
        onOverridesChanged()
        return created
    }

    suspend fun update(item: OverrideItem, content: String? = null): Int {
        val res = mutationMutex.withLock {
            // Verify the row still exists under mutationMutex so a concurrent delete cannot be
            // followed by writing an orphan file on disk.
            val existing = dao().get(item.id) ?: return@withLock 0
            val desiredFile = fileFor(item.id, item.type)
            val oldPath = existing.path.ifBlank { item.path }
            if (content != null) {
                desiredFile.writeTextAtomically(content)
                if (oldPath.isNotBlank() && oldPath != desiredFile.absolutePath) {
                    runCatching { File(oldPath).delete() }
                }
                item.path = desiredFile.absolutePath
            } else if (oldPath.isNotBlank() && oldPath != desiredFile.absolutePath) {
                val oldFile = File(oldPath)
                if (oldFile.exists()) {
                    desiredFile.parentFile?.mkdirs()
                    val moved = if (oldFile.renameTo(desiredFile)) {
                        true
                    } else {
                        // Fallback across rename failures: write atomically to target then remove old file.
                        runCatching {
                            desiredFile.writeTextAtomically(oldFile.readText())
                            oldFile.delete()
                            true
                        }.getOrDefault(false)
                    }
                    if (moved) {
                        item.path = desiredFile.absolutePath
                    }
                }
            }
            dao().update(item)
        }
        if (res > 0) {
            onOverridesChanged()
        }
        return res
    }

    suspend fun update(items: List<OverrideItem>): Int {
        val res = mutationMutex.withLock {
            dao().update(items)
        }
        if (res > 0) {
            onOverridesChanged()
        }
        return res
    }

    /**
     * Atomically verifies [itemId] still exists and matches [validator] under [mutationMutex],
     * writes [content] if changed, and updates only `path`/`lastUpdated` on the fresh DB row so
     * concurrent user edits (`enabled`, `name`, `scopeProfileId`, `scriptOptionsJson`, `userOrder`)
     * or deletes are never clobbered.
     */
    suspend fun commitRemoteUpdate(
        itemId: Long,
        content: String,
        lastUpdated: Long,
        validator: (OverrideItem) -> Boolean,
    ): Pair<OverrideItem, Boolean>? {
        val result = mutationMutex.withLock {
            val fresh = dao().get(itemId) ?: return@withLock null
            if (!validator(fresh)) return@withLock null
            val desiredFile = fileFor(fresh.id, fresh.type)
            val prevContent = if (fresh.path.isNotBlank()) {
                runCatching { File(fresh.path).readText() }.getOrNull()
            } else {
                null
            }
            val contentChanged = prevContent == null || prevContent != content
            var updatedPath = fresh.path
            if (contentChanged) {
                desiredFile.writeTextAtomically(content)
                if (fresh.path.isNotBlank() && fresh.path != desiredFile.absolutePath) {
                    runCatching { File(fresh.path).delete() }
                }
                updatedPath = desiredFile.absolutePath
            }
            val updated = fresh.copy(path = updatedPath, lastUpdated = lastUpdated)
            val rows = dao().update(updated)
            if (rows <= 0) return@withLock null
            updated to contentChanged
        }
        if (result != null) {
            onOverridesChanged()
        }
        return result
    }

    suspend fun move(itemId: Long, delta: Int): Boolean {
        val moved = mutationMutex.withLock {
            val current = dao().list()
            val index = current.indexOfFirst { it.id == itemId }
            val targetIndex = index + delta
            if (index !in current.indices || targetIndex !in current.indices) {
                return@withLock false
            }
            val reordered = current.mapIndexed { idx, item ->
                val source = when (idx) {
                    index -> current[targetIndex]
                    targetIndex -> current[index]
                    else -> item
                }
                source.copy(userOrder = idx.toLong())
            }
            dao().update(reordered)
            true
        }
        if (moved) {
            notifyChanged()
        }
        return moved
    }

    suspend fun delete(item: OverrideItem): Int {
        val res = mutationMutex.withLock {
            val existing = dao().get(item.id)
            val deleted = dao().delete(item)
            if (deleted > 0) {
                val paths = linkedSetOf<String>()
                if (!existing?.path.isNullOrBlank()) paths.add(existing.path)
                if (item.path.isNotBlank()) paths.add(item.path)
                for (path in paths) {
                    runCatching { File(path).delete() }
                }
            }
            deleted
        }
        if (res > 0) {
            onOverridesChanged()
        }
        return res
    }

    /** Cleans up profile-scoped overrides when their owning profile(s) are deleted. */
    suspend fun deleteByScopeProfileIds(profileIds: Collection<Long>): Int {
        val removed = mutationMutex.withLock {
            val targetIds = profileIds.filter { it > 0L }.toSet()
            if (targetIds.isEmpty()) return@withLock 0
            val scoped = dao().list().filter { it.scopeProfileId in targetIds }
            if (scoped.isEmpty()) return@withLock 0
            var count = 0
            for (item in scoped) {
                val deleted = dao().delete(item)
                if (deleted > 0) {
                    count += deleted
                    if (item.path.isNotBlank()) {
                        runCatching { File(item.path).delete() }
                    }
                }
            }
            count
        }
        if (removed > 0) {
            onOverridesChanged()
        }
        return removed
    }

    fun readContent(item: OverrideItem): String {
        if (item.path.isBlank()) return ""
        return try {
            val file = File(item.path)
            if (file.exists()) file.readText() else ""
        } catch (_: FileNotFoundException) {
            ""
        }
    }

    private suspend fun onOverridesChanged() {
        UpdateProfileWork.reconfigureUpdater()
        notifyChanged()
    }

    private fun notifyChanged() {
        val snapshot = synchronized(callbacks) { callbacks.toList() }
        snapshot.forEach { it() }
    }
}
