package io.nekohasekai.sfa.bg

import android.util.Log
import io.nekohasekai.sfa.override.RuntimeTunParams
import kotlinx.coroutines.CancellationException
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
    private const val TAG = "RootPackageResolver"
    private const val CACHE_TTL_MS = 5 * 60 * 1000L
    private const val PACKAGE_LIST_CMD = "cmd package list packages --user all -U 2>/dev/null || pm list packages -U 2>/dev/null"

    @Volatile
    private var cachedEntries: List<MultiUserPackageEntry> = emptyList()

    @Volatile
    private var cachedAtMs: Long = 0L

    private var cacheGeneration: Long = 0L

    fun invalidateCache() {
        synchronized(this) {
            cacheGeneration++
            cachedEntries = emptyList()
            cachedAtMs = 0L
        }
    }

    fun parseSpec(spec: String): Pair<String, Int> {
        val idx = spec.indexOf('#')
        if (idx < 0) return spec to 0
        val pkg = spec.substring(0, idx)
        val userId = spec.substring(idx + 1).toIntOrNull() ?: 0
        return pkg to userId
    }

    suspend fun listAllUserPackages(forceRefresh: Boolean = false): List<MultiUserPackageEntry> = listAllUserPackagesResult(forceRefresh).getOrElse {
        synchronized(this) { cachedEntries }
    }

    /**
     * Queries all user packages via root shell and returns a [Result] so callers can distinguish
     * a failed root query from a genuine empty result (preventing accidental loss of secondary-user
     * per-app selections when root is temporarily unavailable).
     */
    suspend fun listAllUserPackagesResult(forceRefresh: Boolean = false): Result<List<MultiUserPackageEntry>> = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val startGen = synchronized(this@RootPackageResolver) {
            if (!forceRefresh && cachedEntries.isNotEmpty() && now - cachedAtMs < CACHE_TTL_MS) {
                return@withContext Result.success(cachedEntries)
            }
            cacheGeneration
        }
        val result = try {
            LibsuConfig.job(PACKAGE_LIST_CMD).exec()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            return@withContext Result.failure(e)
        }
        if (!result.isSuccess) {
            return@withContext Result.failure(
                IllegalStateException("Package list query failed: ${result.err.joinToString("\n")}"),
            )
        }
        val parsed = parsePackageListOutput(result.out)
        synchronized(this@RootPackageResolver) {
            if (cacheGeneration == startGen) {
                cachedEntries = parsed
                cachedAtMs = System.currentTimeMillis()
            }
        }
        Result.success(parsed)
    }

    suspend fun resolveUids(specs: Set<String>): List<Int> {
        if (specs.isEmpty()) return emptyList()
        val all = listAllUserPackages()
        return mapSpecsToUids(all, specs).first
    }

    /**
     * Strict resolution for starting/reloading root TUN: always queries a fresh package list
     * and fails loudly if the shell query fails or any requested package/user cannot be resolved.
     */
    suspend fun resolveUidsStrict(specs: Set<String>): List<Int> {
        if (specs.isEmpty()) return emptyList()
        val parsed = queryFreshPackages()
        val (uids, missing) = mapSpecsToUids(parsed, specs)
        require(missing.isEmpty()) {
            "Cannot resolve UIDs for per-app packages (uninstalled for user or unavailable): ${missing.joinToString(", ")}"
        }
        return uids
    }

    /**
     * Mode-aware resolution for starting/reloading Root TUN:
     * - Fails loudly if the package query shell itself fails or returns empty (avoids silent bypass/inversion).
     * - In EXCLUDE mode, uninstalled packages cannot generate traffic and are skipped with a warning
     *   so uninstalling an app never locks the user out of Root TUN.
     * - In INCLUDE mode, warns and skips uninstalled apps as long as at least one selected app resolves;
     *   fails only when none of the selected apps can be resolved (which would invert include semantics).
     */
    suspend fun resolveUidsForStart(specs: Set<String>, perAppMode: Int): List<Int> {
        if (specs.isEmpty()) return emptyList()
        val parsed = queryFreshPackages()
        return resolveForStartFromEntries(parsed, specs, perAppMode)
    }

    internal fun resolveForStartFromEntries(
        entries: List<MultiUserPackageEntry>,
        specs: Set<String>,
        perAppMode: Int,
        onMissing: (List<String>) -> Unit = { missing ->
            runCatching {
                Log.w(TAG, "Skipping unavailable/uninstalled per-app packages: ${missing.joinToString(", ")}")
            }
        },
    ): List<Int> {
        if (specs.isEmpty()) return emptyList()
        val (uids, missing) = mapSpecsToUids(entries, specs)
        if (missing.isNotEmpty()) {
            onMissing(missing)
            if (perAppMode == RuntimeTunParams.PER_APP_INCLUDE && uids.isEmpty()) {
                throw IllegalArgumentException(
                    "None of the selected include per-app packages could be resolved: ${missing.joinToString(", ")}",
                )
            }
        }
        return uids
    }

    private suspend fun queryFreshPackages(): List<MultiUserPackageEntry> {
        val startGen = synchronized(this) { cacheGeneration }
        val result = withContext(Dispatchers.IO) {
            LibsuConfig.job(PACKAGE_LIST_CMD).exec()
        }
        check(result.isSuccess) {
            "Failed to query packages for per-app UID resolution: ${result.err.joinToString("\n")}"
        }
        val parsed = parsePackageListOutput(result.out)
        check(parsed.isNotEmpty()) { "Package query returned no packages for per-app UID resolution" }
        synchronized(this) {
            if (cacheGeneration == startGen) {
                cachedEntries = parsed
                cachedAtMs = System.currentTimeMillis()
            }
        }
        return parsed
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
                val uid = uidPart.trim().toIntOrNull()?.takeIf { it >= 0 } ?: continue
                val userId = uid / 100_000
                if (seen.add(pkg to userId)) {
                    out.add(MultiUserPackageEntry(pkg, userId, uid))
                }
            }
        }
        return out
    }
}
