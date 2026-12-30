package io.nekohasekai.sfa.vendor

import io.nekohasekai.libbox.newHTTPClient
import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.update.UpdateState
import io.nekohasekai.sfa.utils.HTTPClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File

class ApkDownloader : Closeable {
    private val client = checkNotNull(newHTTPClient()).apply {
        modernTLS()
        keepAlive()
    }

    suspend fun download(url: String): File = withContext(Dispatchers.IO) {
        val cacheDir = File(Application.application.cacheDir, "updates")
        cacheDir.mkdirs()
        val apkFile = File(cacheDir, "update.apk")
        val tmpFile = File(cacheDir, "update.apk.tmp")

        if (tmpFile.exists()) tmpFile.delete()

        try {
            checkNotNull(client.newRequest()).use { request ->
                request.setUserAgent(HTTPClient.userAgent)
                request.setURL(url)
                checkNotNull(request.execute()).use { response ->
                    response.writeToWithProgress(tmpFile.absolutePath) { progress, total ->
                        UpdateState.downloadProgress.value =
                            if (total > 0) progress.toFloat() / total.toFloat() else null
                    }
                }
            }

            if (!tmpFile.exists() || tmpFile.length() == 0L) {
                throw Exception("Download failed: empty file")
            }

            if (apkFile.exists()) apkFile.delete()
            if (!tmpFile.renameTo(apkFile)) {
                throw Exception("Download failed: unable to finalize APK file")
            }
        } catch (e: Throwable) {
            runCatching { tmpFile.delete() }
            throw e
        }

        UpdateState.saveApkPath(apkFile)
        apkFile
    }

    override fun close() {
        client.use { it.goClose() }
    }
}
