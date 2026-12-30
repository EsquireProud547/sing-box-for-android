package io.nekohasekai.sfa.bg

import android.content.Context
import android.os.Build
import android.system.Os
import android.system.OsConstants
import android.util.Log
import io.nekohasekai.sfa.utils.DiagnosticRedaction
import io.nekohasekai.sfa.utils.HookErrorClient
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

object DebugInfoExporter {
    private const val TAG = "DebugInfoExporter"
    private const val BUFFER_SIZE = 128 * 1024

    fun export(context: Context, outputPath: String, packageName: String): String {
        val redactedOutput = DiagnosticRedaction.redact(outputPath)
        Log.i(TAG, "export start: output=$redactedOutput, package=$packageName")
        val outFile = File(outputPath)
        if (!outFile.name.lowercase(Locale.US).endsWith(".zip")) {
            Log.e(TAG, "export failed: output path must end with .zip")
            throw IllegalArgumentException("output path must end with .zip")
        }
        val parent = outFile.parentFile
        if (parent != null) {
            if (parent.exists()) {
                val pStat = Os.lstat(parent.absolutePath)
                if (!OsConstants.S_ISDIR(pStat.st_mode)) {
                    throw IllegalArgumentException("output parent is not a real directory")
                }
            } else {
                Log.i(TAG, "creating output directory: ${DiagnosticRedaction.redact(parent.path)}")
                if (!parent.mkdirs()) {
                    Log.e(TAG, "export failed: failed to create output directory: ${DiagnosticRedaction.redact(parent.path)}")
                    throw IllegalStateException("failed to create output directory")
                }
            }
        }
        val warnings = mutableListOf<String>()
        var entriesAdded = 0
        try {
            // Open with O_NOFOLLOW + 0600 so root never follows a symlink planted in cacheDir and
            // never leaves diagnostic bundles world-readable (chown to parent dir owner UID so the
            // app UID can still read and share via FileProvider).
            val fd = Os.open(
                outFile.absolutePath,
                OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_TRUNC or OsConstants.O_NOFOLLOW,
                0x180,
            )
            try {
                val st = Os.fstat(fd)
                if (!OsConstants.S_ISREG(st.st_mode)) {
                    throw IllegalArgumentException("output path is not a regular file")
                }
                if (parent != null) {
                    runCatching {
                        val pStat = Os.stat(parent.absolutePath)
                        if (pStat.st_uid > 0) {
                            Os.fchown(fd, pStat.st_uid, pStat.st_gid)
                        }
                    }
                }
                ZipOutputStream(BufferedOutputStream(FileOutputStream(fd))).use { zip ->
                    Log.i(TAG, "adding export_info.txt")
                    addTextEntry(zip, "system/export_info.txt", buildExportInfo(context, packageName))
                    entriesAdded++
                    Log.i(TAG, "adding framework entries")
                    val frameworkCount = addFrameworkEntries(zip, warnings)
                    entriesAdded += frameworkCount
                    Log.i(TAG, "added $frameworkCount framework entries")
                    Log.i(TAG, "adding apex entries")
                    val apexCount = addApexEntries(zip, warnings)
                    entriesAdded += apexCount
                    Log.i(TAG, "added $apexCount apex entries")
                    Log.i(TAG, "adding log entries")
                    val logCount = addLogEntries(zip, warnings, context)
                    entriesAdded += logCount
                    Log.i(TAG, "added $logCount log entries")
                    Log.i(TAG, "adding system entries")
                    val systemCount = addSystemEntries(zip, warnings, packageName)
                    entriesAdded += systemCount
                    Log.i(TAG, "added $systemCount system entries")
                    if (warnings.isNotEmpty()) {
                        addTextEntry(zip, "logs/debug_export.txt", DiagnosticRedaction.redact(warnings.joinToString("\n")))
                        entriesAdded++
                    }
                }
            } finally {
                runCatching { Os.close(fd) }
            }
            Log.i(TAG, "zip closed, total entries: $entriesAdded, file size: ${outFile.length()}")
        } catch (e: Throwable) {
            outFile.delete()
            val error = buildError("zip", "export failed", e, warnings, outputPath)
            Log.e(TAG, error)
            throw e
        }
        if (outFile.length() == 0L) {
            val error = "output file is empty after writing $entriesAdded entries"
            Log.e(TAG, error)
            outFile.delete()
            throw IllegalStateException(error)
        }
        if (warnings.isNotEmpty()) {
            Log.w(TAG, "export finished with ${warnings.size} warnings, output size: ${outFile.length()}")
        } else {
            Log.i(TAG, "export finished: output=$redactedOutput, size=${outFile.length()}")
        }
        return outFile.absolutePath
    }

    private fun buildExportInfo(context: Context, packageName: String): String {
        val sb = StringBuilder()
        sb.append("package=").append(packageName).append('\n')
        sb.append("timestamp=").append(System.currentTimeMillis()).append('\n')
        sb.append("context_class=").append(context.javaClass.name).append('\n')
        return sb.toString()
    }

    private fun addFrameworkEntries(zip: ZipOutputStream, warnings: MutableList<String>): Int {
        var count = 0
        val root = File("/system/framework")
        if (!root.isDirectory) return 0
        val targetFiles = setOf("framework.jar", "services.jar")
        val files = root.listFiles() ?: emptyArray()
        for (file in files) {
            if (!file.isFile) continue
            if (file.name !in targetFiles) continue
            if (addFileEntry(zip, file, "framework/${file.name}", warnings, noCompression = true)) {
                count++
            }
        }
        return count
    }

    private fun addApexEntries(zip: ZipOutputStream, warnings: MutableList<String>): Int {
        val file = File("/apex/com.android.tethering/javalib/service-connectivity.jar")
        if (!file.isFile) {
            warnings.add("missing file: ${file.path}")
            return 0
        }
        return if (addFileEntry(zip, file, "framework/apex_com.android.tethering/service-connectivity.jar", warnings, noCompression = true)) 1 else 0
    }

    private fun addLogEntries(zip: ZipOutputStream, warnings: MutableList<String>, context: Context): Int {
        var count = 0
        if (streamCommandToZip(zip, "logs/logcat.txt", warnings, listOf("logcat", "-d", "-b", "all"), redactLines = true) != null) count++
        if (streamCommandToZip(zip, "logs/dmesg.txt", warnings, listOf("dmesg"), redactLines = true) != null) count++
        val serviceLogsResult = HookErrorClient.query(context)
        if (serviceLogsResult.logs.isNotEmpty()) {
            val formatted = DiagnosticRedaction.redact(formatLogEntries(serviceLogsResult.logs))
            addTextEntry(zip, "logs/service_logs.txt", formatted)
            count++
        } else if (serviceLogsResult.failure != null) {
            warnings.add("service logs: ${serviceLogsResult.failure}${serviceLogsResult.detail?.let { " ($it)" } ?: ""}")
        }
        val lspdDir = File("/data/adb/lspd/log")
        if (lspdDir.isDirectory) {
            val files = lspdDir.listFiles() ?: emptyArray()
            for (file in files) {
                val isRegularNoFollow = runCatching {
                    OsConstants.S_ISREG(Os.lstat(file.absolutePath).st_mode)
                }.getOrDefault(false)
                if (!isRegularNoFollow) continue
                if (addFileEntry(zip, file, "logs/lspd/${file.name}", warnings, redactLines = true)) count++
            }
        } else {
            warnings.add("lspd logs not found: /data/adb/lspd/log")
        }
        return count
    }

    private fun formatLogEntries(entries: List<LogEntry>): String {
        val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        return entries.joinToString("\n---\n") { entry ->
            val levelName = when (entry.level) {
                LogEntry.LEVEL_DEBUG -> "DEBUG"
                LogEntry.LEVEL_INFO -> "INFO"
                LogEntry.LEVEL_WARN -> "WARN"
                LogEntry.LEVEL_ERROR -> "ERROR"
                else -> "UNKNOWN"
            }
            val timestamp = dateFormat.format(Date(entry.timestamp))
            buildString {
                append(levelName).append("[").append(timestamp).append("] ")
                append("[").append(entry.source).append("]: ")
                append(entry.message)
                if (!entry.stackTrace.isNullOrEmpty()) {
                    append("\n").append(entry.stackTrace)
                }
            }
        }
    }

    private fun addSystemEntries(zip: ZipOutputStream, warnings: MutableList<String>, packageName: String): Int {
        var count = 0
        if (streamCommandToZip(zip, "system/getprop.txt", warnings, listOf("getprop")) != null) count++
        if (streamCommandToZip(zip, "system/uname.txt", warnings, listOf("uname", "-a")) != null) count++
        if (streamCommandToZip(zip, "system/id.txt", warnings, listOf("id")) != null) count++
        if (addFileEntry(zip, File("/proc/version"), "system/proc_version.txt", warnings)) count++
        if (addFileEntry(zip, File("/proc/cpuinfo"), "system/cpuinfo.txt", warnings)) count++
        if (addFileEntry(zip, File("/proc/meminfo"), "system/meminfo.txt", warnings)) count++
        if (addFileEntry(zip, File("/proc/pressure/cpu"), "system/pressure_cpu.txt", warnings)) count++
        if (addFileEntry(zip, File("/proc/pressure/memory"), "system/pressure_memory.txt", warnings)) count++
        if (addFileEntry(zip, File("/proc/pressure/io"), "system/pressure_io.txt", warnings)) count++
        val cmdPackages =
            streamCommandToZip(
                zip,
                "system/packages_cmd.txt",
                warnings,
                listOf("cmd", "package", "list", "packages", "-f"),
            )
        if (cmdPackages != null) count++
        if (cmdPackages == null || cmdPackages.bytes == 0L || cmdPackages.exitCode != 0) {
            if (streamCommandToZip(
                    zip,
                    "system/packages_pm.txt",
                    warnings,
                    listOf("pm", "list", "packages", "-f"),
                ) != null
            ) {
                count++
            }
        }
        if (streamCommandToZip(
                zip,
                "system/dumpsys_package_$packageName.txt",
                warnings,
                listOf("dumpsys", "package", packageName),
            ) != null
        ) {
            count++
        }
        return count
    }

    private fun addFileEntry(
        zip: ZipOutputStream,
        file: File,
        entryName: String,
        warnings: MutableList<String>,
        noCompression: Boolean = false,
        redactLines: Boolean = false,
    ): Boolean {
        if (!file.isFile) {
            warnings.add("missing file: ${file.path}")
            return false
        }
        var entryOpened = false
        try {
            FileInputStream(file).use { rawInput ->
                if (noCompression) zip.setLevel(Deflater.NO_COMPRESSION)
                zip.putNextEntry(ZipEntry(entryName))
                entryOpened = true
                if (redactLines) {
                    rawInput.bufferedReader().use { reader ->
                        while (true) {
                            val line = reader.readLine() ?: break
                            zip.write((DiagnosticRedaction.redact(line) + "\n").toByteArray())
                        }
                    }
                } else {
                    BufferedInputStream(rawInput).use { input ->
                        val buffer = ByteArray(BUFFER_SIZE)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            zip.write(buffer, 0, read)
                        }
                    }
                }
                zip.closeEntry()
                entryOpened = false
            }
            if (noCompression) zip.setLevel(Deflater.DEFAULT_COMPRESSION)
            return true
        } catch (e: Exception) {
            if (entryOpened) {
                runCatching { zip.closeEntry() }
            }
            warnings.add("zip failed ${DiagnosticRedaction.redact(file.path)}: ${DiagnosticRedaction.formatThrowable(e)}")
            if (noCompression) zip.setLevel(Deflater.DEFAULT_COMPRESSION)
            return false
        }
    }

    private fun addTextEntry(zip: ZipOutputStream, entryName: String, content: String) {
        val entry = ZipEntry(entryName)
        zip.putNextEntry(entry)
        val bytes = content.toByteArray()
        zip.write(bytes)
        zip.closeEntry()
    }

    private data class CommandResult(val exitCode: Int, val bytes: Long)

    private fun streamCommandToZip(
        zip: ZipOutputStream,
        entryName: String,
        warnings: MutableList<String>,
        command: List<String>,
        redactLines: Boolean = false,
    ): CommandResult? {
        var process: Process? = null
        var entryOpened = false
        val timedOut = AtomicBoolean(false)
        val watchdogDone = AtomicBoolean(false)
        var watchdogThread: Thread? = null
        return try {
            val proc = ProcessBuilder(command).redirectErrorStream(true).start()
            process = proc
            runCatching { proc.outputStream.close() }
            // Arm the 15s timeout BEFORE draining stdout so a hung subprocess holding stdout
            // open cannot block inputStream.read() indefinitely on any Android API level.
            watchdogThread = Thread(
                {
                    try {
                        Thread.sleep(15_000L)
                        if (!watchdogDone.get()) {
                            timedOut.set(true)
                            destroyProcess(proc)
                        }
                    } catch (_: InterruptedException) {
                    }
                },
                "narabox-export-watchdog",
            ).apply {
                isDaemon = true
                start()
            }
            zip.putNextEntry(ZipEntry(entryName))
            entryOpened = true
            var bytes = 0L
            var writeErr: Exception? = null
            try {
                if (redactLines) {
                    proc.inputStream.bufferedReader().use { reader ->
                        while (true) {
                            val line = reader.readLine() ?: break
                            val encoded = (DiagnosticRedaction.redact(line) + "\n").toByteArray()
                            try {
                                zip.write(encoded)
                            } catch (we: Exception) {
                                writeErr = we
                                throw we
                            }
                            bytes += encoded.size
                        }
                    }
                } else {
                    proc.inputStream.use { input ->
                        val buffer = ByteArray(BUFFER_SIZE)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            try {
                                zip.write(buffer, 0, read)
                            } catch (we: Exception) {
                                writeErr = we
                                throw we
                            }
                            bytes += read
                        }
                    }
                }
            } catch (readErr: Exception) {
                // Always propagate zip.write() errors (e.g. disk full) even if timeout fired concurrently.
                val pendingWriteErr = writeErr
                if (pendingWriteErr != null) throw pendingWriteErr
                if (!timedOut.get()) throw readErr
            }
            zip.closeEntry()
            entryOpened = false
            val finished = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                proc.waitFor(15, TimeUnit.SECONDS)
            } else {
                proc.waitFor()
                true
            }
            watchdogDone.set(true)
            watchdogThread.interrupt()
            if (timedOut.get() || !finished) {
                destroyProcess(proc)
                warnings.add("command timed out (${command.joinToString(" ")})")
                return CommandResult(-1, bytes)
            }
            val code = proc.exitValue()
            if (code != 0) {
                warnings.add("command failed (${command.joinToString(" ")}): exit=$code")
            }
            CommandResult(code, bytes)
        } catch (e: Exception) {
            watchdogDone.set(true)
            watchdogThread?.interrupt()
            process?.let(::destroyProcess)
            warnings.add("command failed (${command.joinToString(" ")}): ${DiagnosticRedaction.formatThrowable(e)}")
            if (entryOpened) {
                runCatching { zip.closeEntry() }
            }
            null
        }
    }

    private fun destroyProcess(proc: Process) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            proc.destroyForcibly()
        } else {
            proc.destroy()
        }
    }

    private fun buildError(stage: String, detail: String, throwable: Throwable?, warnings: List<String>, outputPath: String?): String {
        val sb = StringBuilder()
        sb.append("stage=").append(stage).append('\n')
        if (!outputPath.isNullOrBlank()) {
            sb.append("output=").append(DiagnosticRedaction.redact(outputPath)).append('\n')
        }
        if (detail.isNotBlank()) {
            sb.append("detail=").append(DiagnosticRedaction.redact(detail)).append('\n')
        }
        if (throwable != null) {
            sb.append("exception=").append(throwable.javaClass.name)
                .append(": ").append(DiagnosticRedaction.formatThrowable(throwable)).append('\n')
            val sw = StringWriter()
            throwable.printStackTrace(PrintWriter(sw))
            sb.append(DiagnosticRedaction.redact(sw.toString()))
        }
        if (warnings.isNotEmpty()) {
            if (!sb.endsWith('\n')) sb.append('\n')
            sb.append("warnings:\n").append(DiagnosticRedaction.redact(warnings.joinToString("\n")))
        }
        return sb.toString().trimEnd()
    }
}
