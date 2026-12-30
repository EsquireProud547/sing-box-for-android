package io.nekohasekai.sfa.bg

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.utils.DiagnosticRedaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * Optional debug-only ADB / shell backup exporter & importer.
 *
 * Security invariants:
 * - Protected by `android.permission.DUMP` in `AndroidManifest.xml` (only `adb shell` UID 2000,
 *   `root` UID 0, and system components can invoke it; third-party apps are rejected by Android).
 * - Gated by `Settings.debugCliBackupEnabled` (OFF by default, excluded from portable backups).
 * - Restricted to an app-private directory (`<filesDir>/cli-backups`, mode `0700`) with strict
 *   single-basename validation (`^[A-Za-z0-9._-]+\.zip$`), `O_NOFOLLOW`, and mode `0600` files,
 *   eliminating path traversal, symlink attacks, and world-readable `/sdcard` secret exposure.
 */
class DebugBackupReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_EXPORT = "io.narabox.android.DEBUG_EXPORT_BACKUP"
        const val ACTION_IMPORT = "io.narabox.android.DEBUG_IMPORT_BACKUP"
        const val EXTRA_FILE = "file"
        const val EXTRA_MODE = "mode"
        const val BACKUP_DIR_NAME = "cli-backups"

        private val SAFE_FILENAME_REGEX = Regex("""^[A-Za-z0-9][A-Za-z0-9._-]{0,127}\.zip$""")

        internal fun validateFileName(raw: String?): String? {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.isEmpty()) return null
            if (trimmed.contains('/') || trimmed.contains('\\') || trimmed.contains("..")) return null
            if (!SAFE_FILENAME_REGEX.matches(trimmed)) return null
            return trimmed
        }

        internal fun parseRestoreMode(raw: String?): BackupRestoreMode? = when (raw?.trim()?.lowercase()) {
            null, "", "merge" -> BackupRestoreMode.MERGE
            "replace" -> BackupRestoreMode.REPLACE
            else -> null
        }

        internal fun cliBackupDir(filesDir: File): File = File(filesDir, BACKUP_DIR_NAME)
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != ACTION_EXPORT && action != ACTION_IMPORT) return
        val pending = goAsync()
        val appContext = context.applicationContext
        val requestedFile = intent.getStringExtra(EXTRA_FILE)
        val requestedMode = intent.getStringExtra(EXTRA_MODE)
        ServiceTransitions.scope.launch(Dispatchers.IO) {
            try {
                Settings.dataStore.initialize()
                if (!Settings.debugCliBackupEnabled) {
                    pending.setResult(
                        Activity.RESULT_CANCELED,
                        "error: CLI backup export/import is disabled (enable it in App Settings -> Backup & Restore)",
                        null,
                    )
                    return@launch
                }
                val dir = cliBackupDir(appContext.filesDir)
                ensurePrivateDir(dir)
                when (action) {
                    ACTION_EXPORT -> handleExport(dir, requestedFile, pending)
                    ACTION_IMPORT -> handleImport(dir, requestedFile, requestedMode, pending)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                DiagnosticRedaction.logError("DebugBackupReceiver", "cli backup action=$action failed", e)
                pending.setResult(
                    Activity.RESULT_CANCELED,
                    "error: ${DiagnosticRedaction.formatThrowable(e)}",
                    null,
                )
            } finally {
                pending.finish()
            }
        }
    }

    private fun lstatOrNull(file: File): StructStat? = try {
        Os.lstat(file.absolutePath)
    } catch (e: ErrnoException) {
        if (e.errno == OsConstants.ENOENT) null else throw e
    }

    private fun ensurePrivateDir(dir: File) {
        val st = lstatOrNull(dir)
        if (st != null) {
            if (!OsConstants.S_ISDIR(st.st_mode)) {
                error("Backup directory path is not a real directory")
            }
        } else if (!dir.mkdirs()) {
            error("Failed to create CLI backup directory")
        }
        runCatching { Os.chmod(dir.absolutePath, 0x1C0) } // 0700
    }

    private suspend fun handleExport(
        dir: File,
        requestedFile: String?,
        pending: PendingResult,
    ) {
        val fileName = if (requestedFile.isNullOrBlank()) {
            LocalBackupManager.defaultBackupFileName()
        } else {
            validateFileName(requestedFile)
                ?: error("Invalid file name (must match [A-Za-z0-9._-]+.zip with no path separators)")
        }
        val target = File(dir, fileName)
        val tmp = File(dir, ".$fileName.${System.nanoTime()}.tmp")
        var summary: BackupSummary? = null
        try {
            val fd = Os.open(
                tmp.absolutePath,
                OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_NOFOLLOW,
                0x180, // 0600
            )
            try {
                FileOutputStream(fd).use { out ->
                    summary = LocalBackupManager.exportToStream(out)
                    out.flush()
                    runCatching { out.fd.sync() }
                }
            } finally {
                runCatching { Os.close(fd) }
            }
            val existingStat = lstatOrNull(target)
            if (existingStat != null && !OsConstants.S_ISREG(existingStat.st_mode)) {
                error("Refusing to overwrite non-regular target file")
            }
            if (!tmp.renameTo(target)) {
                error("Failed to finalize backup archive")
            }
        } catch (e: Throwable) {
            runCatching { tmp.delete() }
            throw e
        }
        val info = summary!!
        pending.setResult(
            Activity.RESULT_OK,
            "ok: ${target.absolutePath} (profiles=${info.profileCount}, overrides=${info.overrideCount}, settings=${info.settingCount})",
            null,
        )
    }

    private suspend fun handleImport(
        dir: File,
        requestedFile: String?,
        requestedMode: String?,
        pending: PendingResult,
    ) {
        val fileName = validateFileName(requestedFile)
            ?: error("Missing or invalid --es file <name.zip> inside ${dir.absolutePath}")
        val mode = parseRestoreMode(requestedMode)
            ?: error("Invalid --es mode (expected 'merge' or 'replace')")
        val source = File(dir, fileName)
        val preStat = lstatOrNull(source)
            ?: error("Backup file not found: ${source.absolutePath}")
        if (!OsConstants.S_ISREG(preStat.st_mode)) {
            error("Refusing to import non-regular file")
        }
        val fd = Os.open(
            source.absolutePath,
            OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW,
            0,
        )
        val bundle = try {
            val st = Os.fstat(fd)
            if (!OsConstants.S_ISREG(st.st_mode)) {
                error("Refusing to import non-regular file")
            }
            FileInputStream(fd).use { input ->
                LocalBackupManager.inspectFromStream(input)
            }
        } finally {
            runCatching { Os.close(fd) }
        }
        val summary = LocalBackupManager.restoreBundle(bundle, mode)
        pending.setResult(
            Activity.RESULT_OK,
            "ok: imported ${source.name} (mode=${mode.name.lowercase()}, profiles=${summary.profileCount}, overrides=${summary.overrideCount}, settings=${summary.settingCount})",
            null,
        )
    }
}
