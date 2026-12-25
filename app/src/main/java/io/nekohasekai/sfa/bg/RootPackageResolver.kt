package io.nekohasekai.sfa.bg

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

    suspend fun listAllUserPackages(forceRefresh: Boolean = false): List<MultiUserPackageEntry> = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        if (!forceRefresh && cachedEntries.isNotEmpty() && now - cachedAtMs < CACHE_TTL_MS) {
            return@withContext cachedEntries
        }
        val result = LibsuConfig.job("cmd package list packages --user all -U").exec()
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
        return mapSpecsToUids(all, specs).first
    }

    /**
     * Strict resolution for starting/reloading root TUN: always queries a fresh package list
     * and fails loudly if the shell query fails or any requested package/user cannot be resolved.
     * Falling back silently here would invert per-app include/exclude scopes.
     */
    suspend fun resolveUidsStrict(specs: Set<String>): List<Int> {
        if (specs.isEmpty()) return emptyList()
        val result = withContext(Dispatchers.IO) {
            LibsuConfig.job("cmd package list packages --user all -U").exec()
        }
        check(result.isSuccess) {
            "Failed to query packages for per-app UID resolution: ${result.err.joinToString("\n")}"
        }
        val parsed = parsePackageListOutput(result.out)
        check(parsed.isNotEmpty()) { "Package query returned no packages for per-app UID resolution" }
        synchronized(this) {
            cachedEntries = parsed
            cachedAtMs = System.currentTimeMillis()
        }
        val (uids, missing) = mapSpecsToUids(parsed, specs)
        require(missing.isEmpty()) {
            "Cannot resolve UIDs for per-app packages (uninstalled for user or unavailable): ${missing.joinToString(", ")}"
        }
        return uids
    }

    internal fun mapSpecsToUids(
        entries: List<MultiUserPackageEntry>,
        specs: Set<String>,
    ): Pair<List<Int>, List<String>> {
        val uidMap = HashMap<Pair<String, Int>, Int>(entries.size)
        for (entry in entries) {
            uidMap[entry.packageName to entry.userId] = entry.uid
        }
        val missing = ArrayList<String>()
        val uids = ArrayList<Int>()
        for (spec in specs.sorted()) {
            val (pkg, userId) = parseSpec(spec)
            val uid = uidMap[pkg to userId]
            if (uid == null) {
                missing.add(spec)
            } else {
                uids.add(uid)
            }
        }
        return uids.distinct().sorted() to missing
    }

    internal fun parsePackageListOutput(lines: List<String>): List<MultiUserPackageEntry> {
        val out = ArrayList<MultiUserPackageEntry>(lines.size)
        val seen = HashSet<Pair<String, Int>>(lines.size)
        for (line in lines) {
            // Format: package:com.example uid:10123 or package:com.example uid:10123,1010123
            if (!line.startsWith("package:")) continue
            val uidIdx = line.indexOf(" uid:")
            if (uidIdx < 0) continue
            val pkg = line.substring(8, uidIdx).trim()
            if (pkg.isEmpty()) continue
            val uidListToken = line.substring(uidIdx + 5).trim().substringBefore(' ')
            for (uidPart in uidListToken.split(',')) {
                val uid = uidPart.trim().toIntOrNull() ?: continue
                val userId = uid / 100_000
                if (seen.add(pkg to userId)) {
                    out.add(MultiUserPackageEntry(pkg, userId, uid))
                }
            }
        }
        return out
    }
}
