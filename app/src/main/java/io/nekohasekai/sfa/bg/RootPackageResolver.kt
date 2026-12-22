package io.nekohasekai.sfa.bg

import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class MultiUserPackageEntry(
    val packageName: String,
    val userId: Int,
    val uid: Int,
) {
    val spec: String
        get() = if (userId == 0) packageName else "$packageName#$userId"
}

object RootPackageResolver {
    private const val CACHE_TTL_MS = 5 * 60 * 1000L

    @Volatile
    private var cachedEntries: List<MultiUserPackageEntry> = emptyList()

    @Volatile
    private var cachedAtMs: Long = 0L

    fun parseSpec(spec: String): Pair<String, Int> {
        val idx = spec.indexOf('#')
        if (idx < 0) return spec to 0
        val pkg = spec.substring(0, idx)
        val userId = spec.substring(idx + 1).toIntOrNull() ?: 0
        return pkg to userId
    }

    suspend fun listAllUserPackages(forceRefresh: Boolean = false): List<MultiUserPackageEntry> =
        withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            if (!forceRefresh && cachedEntries.isNotEmpty() && now - cachedAtMs < CACHE_TTL_MS) {
                return@withContext cachedEntries
            }
            val result = Shell.cmd("cmd package list packages --user all -U").exec()
            if (!result.isSuccess) {
                return@withContext cachedEntries
            }
            val parsed = parsePackageListOutput(result.out)
            cachedEntries = parsed
            cachedAtMs = now
            parsed
        }

    suspend fun resolveUids(specs: Set<String>): List<Int> {
        if (specs.isEmpty()) return emptyList()
        val all = listAllUserPackages()
        val uidMap = HashMap<Pair<String, Int>, Int>(all.size)
        for (entry in all) {
            uidMap[entry.packageName to entry.userId] = entry.uid
        }
        return specs.mapNotNull { spec ->
            val (pkg, userId) = parseSpec(spec)
            uidMap[pkg to userId]
        }.distinct()
    }

    internal fun parsePackageListOutput(lines: List<String>): List<MultiUserPackageEntry> {
        val out = ArrayList<MultiUserPackageEntry>(lines.size)
        for (line in lines) {
            // Format: package:com.example uid:10123 or package:com.example uid:1010123
            if (!line.startsWith("package:")) continue
            val uidIdx = line.indexOf(" uid:")
            if (uidIdx < 0) continue
            val pkg = line.substring(8, uidIdx).trim()
            val uidToken = line.substring(uidIdx + 5).trim().substringBefore(' ').substringBefore(',')
            val uid = uidToken.toIntOrNull() ?: continue
            val userId = uid / 100_000
            out.add(MultiUserPackageEntry(pkg, userId, uid))
        }
        return out
    }
}
