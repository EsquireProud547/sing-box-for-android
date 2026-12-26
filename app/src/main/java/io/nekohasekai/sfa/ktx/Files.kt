package io.nekohasekai.sfa.ktx

import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.UUID

/**
 * Atomically writes [content] to this file via a sibling temporary file, fsync, and [File.renameTo],
 * preventing half-written/truncated configuration files on crash or power loss.
 */
fun File.writeTextAtomically(content: String, ownerOnly: Boolean = false) {
    parentFile?.mkdirs()
    val tmp = File(parentFile, "$name.${UUID.randomUUID()}.tmp")
    try {
        val bytes = content.toByteArray(StandardCharsets.UTF_8)
        val ownerFd: FileDescriptor? = if (ownerOnly) {
            try {
                Os.open(
                    tmp.absolutePath,
                    OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_WRONLY,
                    0b110_000_000,
                )
            } catch (_: UnsupportedOperationException) {
                null
            } catch (_: RuntimeException) {
                // JVM unit tests use stubbed android.system.Os; fall back below.
                null
            }
        } else {
            null
        }
        val fos = if (ownerFd != null) {
            FileOutputStream(ownerFd)
        } else {
            if (ownerOnly) {
                tmp.createNewFile()
                tmp.setReadable(false, false)
                tmp.setWritable(false, false)
                tmp.setExecutable(false, false)
                tmp.setReadable(true, true)
                tmp.setWritable(true, true)
            }
            FileOutputStream(tmp)
        }
        try {
            fos.use { stream ->
                stream.write(bytes)
                stream.flush()
                runCatching { stream.fd.sync() }
            }
        } finally {
            // FileOutputStream(FileDescriptor) does not take ownership of ownerFd on Android libcore,
            // so close the raw descriptor explicitly to avoid leaking an OS FD on every atomic write.
            if (ownerFd != null) {
                runCatching { Os.close(ownerFd) }
            }
        }
        if (!tmp.renameTo(this)) {
            error("Failed to atomically replace $name")
        }
    } catch (e: Throwable) {
        runCatching { tmp.delete() }
        throw e
    }
}
