package io.nekohasekai.sfa.database

import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.ktx.writeTextAtomically
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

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

    suspend fun create(item: OverrideItem, content: String): OverrideItem {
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
        notifyChanged()
        return item
    }

    suspend fun update(item: OverrideItem, content: String? = null): Int {
        val desiredFile = fileFor(item.id, item.type)
        val oldPath = item.path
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
                if (oldFile.renameTo(desiredFile)) {
                    item.path = desiredFile.absolutePath
                }
            }
        }
        val res = dao().update(item)
        notifyChanged()
        return res
    }

    suspend fun update(items: List<OverrideItem>): Int {
        val res = dao().update(items)
        notifyChanged()
        return res
    }

    suspend fun move(itemId: Long, delta: Int): Boolean = mutationMutex.withLock {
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
        notifyChanged()
        true
    }

    suspend fun delete(item: OverrideItem): Int = mutationMutex.withLock {
        if (item.path.isNotBlank()) {
            runCatching { File(item.path).delete() }
        }
        val res = dao().delete(item)
        notifyChanged()
        res
    }

    fun readContent(item: OverrideItem): String {
        if (item.path.isBlank()) return ""
        val file = File(item.path)
        return if (file.exists()) file.readText() else ""
    }

    private fun notifyChanged() {
        val snapshot = synchronized(callbacks) { callbacks.toList() }
        snapshot.forEach { it() }
    }
}
