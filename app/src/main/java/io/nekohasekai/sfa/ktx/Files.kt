package io.nekohasekai.sfa.ktx

import java.io.File

/**
 * Atomically writes [content] to this file via a sibling temporary file and [File.renameTo],
 * preventing half-written/truncated configuration files on crash or power loss.
 */
fun File.writeTextAtomically(content: String, ownerOnly: Boolean = false) {
    parentFile?.mkdirs()
    val tmp = File(parentFile, "$name.${System.nanoTime()}.tmp")
    try {
        tmp.writeText(content)
        if (ownerOnly) {
            tmp.setReadable(false, false)
            tmp.setWritable(false, false)
            tmp.setExecutable(false, false)
            tmp.setReadable(true, true)
            tmp.setWritable(true, true)
        }
        if (!tmp.renameTo(this)) {
            error("Failed to atomically replace $name")
        }
    } catch (e: Throwable) {
        runCatching { tmp.delete() }
        throw e
    }
}
