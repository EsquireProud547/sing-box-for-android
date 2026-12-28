package io.nekohasekai.sfa.compose.screen.configuration

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import io.nekohasekai.libbox.ProfileContent
import io.nekohasekai.libbox.ProfileTypeLocal
import io.nekohasekai.libbox.ProfileTypeRemote
import io.nekohasekai.libbox.ProfileTypeiCloud
import io.nekohasekai.libbox.decodeProfileContent
import io.nekohasekai.libbox.parseRemoteProfileImportLink
import io.nekohasekai.sfa.R
import io.nekohasekai.sfa.database.Profile
import io.nekohasekai.sfa.database.ProfileManager
import io.nekohasekai.sfa.database.TypedProfile
import io.nekohasekai.sfa.ktx.writeTextAtomically
import io.nekohasekai.sfa.override.RuntimeConfigHelper
import io.nekohasekai.sfa.utils.DiagnosticRedaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.Date

class ProfileImportHandler(private val context: Context) {
    sealed class ImportResult {
        data class Success(val profile: Profile) : ImportResult()

        data class Error(val message: String) : ImportResult()
    }

    sealed class QRCodeParseResult {
        data class RemoteProfile(val name: String, val host: String, val url: String) : QRCodeParseResult()

        data class LocalProfile(val name: String) : QRCodeParseResult()

        data class Error(val message: String) : QRCodeParseResult()
    }

    sealed class QRSParseResult {
        data class Success(val name: String) : QRSParseResult()

        data class Error(val message: String) : QRSParseResult()
    }

    sealed class UriParseResult {
        data class Success(val name: String) : UriParseResult()

        data class Error(val message: String) : UriParseResult()
    }

    private fun readStreamLimited(input: InputStream, maxBytes: Int = 16 * 1024 * 1024): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val read = input.read(buf)
            if (read < 0) break
            total += read
            if (total > maxBytes) {
                throw IllegalArgumentException("Profile file exceeds maximum size limit ($maxBytes bytes)")
            }
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }

    suspend fun importFromUri(uri: Uri): ImportResult = withContext(Dispatchers.IO) {
        try {
            val data =
                context.contentResolver.openInputStream(uri)?.use { readStreamLimited(it) }
                    ?: return@withContext ImportResult.Error(context.getString(R.string.error_empty_file))

            // Get the filename from the URI
            val filename = getFileNameFromUri(uri)

            // Try to detect if it's a JSON configuration file
            val dataString = String(data)
            if (isJsonConfiguration(dataString)) {
                // It's a JSON configuration, import it directly as a local profile
                return@withContext importJsonConfiguration(dataString, filename)
            }

            // Try to decode as ProfileContent (the old way)
            val content =
                try {
                    decodeProfileContent(data)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return@withContext ImportResult.Error(
                        context.getString(R.string.error_decode_profile, DiagnosticRedaction.formatThrowable(e)),
                    )
                }

            importProfile(content)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ImportResult.Error(DiagnosticRedaction.formatThrowable(e))
        }
    }

    suspend fun parseUri(uri: Uri): UriParseResult = withContext(Dispatchers.IO) {
        try {
            val data =
                context.contentResolver.openInputStream(uri)?.use { readStreamLimited(it) }
                    ?: return@withContext UriParseResult.Error(context.getString(R.string.error_empty_file))

            val filename = getFileNameFromUri(uri)
            val dataString = String(data)

            if (isJsonConfiguration(dataString)) {
                return@withContext UriParseResult.Success(name = filename)
            }

            val content =
                try {
                    decodeProfileContent(data)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return@withContext UriParseResult.Error(
                        context.getString(R.string.error_decode_profile, DiagnosticRedaction.formatThrowable(e)),
                    )
                }

            UriParseResult.Success(name = content.name)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            UriParseResult.Error(DiagnosticRedaction.formatThrowable(e))
        }
    }

    suspend fun parseQRCode(data: String): QRCodeParseResult = withContext(Dispatchers.IO) {
        try {
            // Check if it's a sing-box remote profile import link
            if (data.startsWith("sing-box://import-remote-profile")) {
                try {
                    val profileInfo = parseRemoteProfileImportLink(data)
                    return@withContext QRCodeParseResult.RemoteProfile(
                        name = profileInfo.name,
                        host = profileInfo.host,
                        url = profileInfo.url,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return@withContext QRCodeParseResult.Error(
                        context.getString(R.string.error_decode_profile, DiagnosticRedaction.formatThrowable(e)),
                    )
                }
            }

            // Check if it's a direct URL
            if (data.startsWith("http://") || data.startsWith("https://")) {
                val profileName = extractProfileNameFromUrl(data)
                return@withContext QRCodeParseResult.RemoteProfile(
                    name = profileName,
                    host = extractHostFromUrl(data),
                    url = data,
                )
            }

            // Try to decode as profile content
            val content =
                try {
                    decodeProfileContent(data.toByteArray())
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return@withContext QRCodeParseResult.Error(
                        context.getString(R.string.error_decode_profile, DiagnosticRedaction.formatThrowable(e)),
                    )
                }

            return@withContext QRCodeParseResult.LocalProfile(name = content.name)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            QRCodeParseResult.Error(DiagnosticRedaction.formatThrowable(e))
        }
    }

    suspend fun importFromQRCode(data: String): ImportResult = withContext(Dispatchers.IO) {
        try {
            // Check if it's a sing-box remote profile import link
            if (data.startsWith("sing-box://import-remote-profile")) {
                try {
                    val profileInfo = parseRemoteProfileImportLink(data)
                    return@withContext importRemoteProfile(profileInfo.name, profileInfo.url)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return@withContext ImportResult.Error(
                        context.getString(R.string.error_decode_profile, DiagnosticRedaction.formatThrowable(e)),
                    )
                }
            }

            // Check if it's a URL or direct profile content
            if (data.startsWith("http://") || data.startsWith("https://")) {
                // Handle remote profile URL
                val profileName = extractProfileNameFromUrl(data)
                importRemoteProfile(profileName, data)
            } else {
                // Try to decode as profile content
                val content =
                    try {
                        decodeProfileContent(data.toByteArray())
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        return@withContext ImportResult.Error(
                            context.getString(R.string.error_decode_profile, DiagnosticRedaction.formatThrowable(e)),
                        )
                    }
                importProfile(content)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ImportResult.Error(DiagnosticRedaction.formatThrowable(e))
        }
    }

    suspend fun parseQRSData(data: ByteArray): QRSParseResult = withContext(Dispatchers.IO) {
        try {
            val content = try {
                decodeProfileContent(data)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@withContext QRSParseResult.Error(
                    context.getString(R.string.error_decode_profile, DiagnosticRedaction.formatThrowable(e)),
                )
            }
            QRSParseResult.Success(name = content.name)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            QRSParseResult.Error(DiagnosticRedaction.formatThrowable(e))
        }
    }

    suspend fun importFromQRSData(data: ByteArray): ImportResult = withContext(Dispatchers.IO) {
        try {
            val content = try {
                decodeProfileContent(data)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@withContext ImportResult.Error(
                    context.getString(R.string.error_decode_profile, DiagnosticRedaction.formatThrowable(e)),
                )
            }
            importProfile(content)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ImportResult.Error(DiagnosticRedaction.formatThrowable(e))
        }
    }

    private suspend fun importProfile(content: ProfileContent): ImportResult {
        val typedProfile = TypedProfile()
        val profile = Profile(name = content.name, typed = typedProfile)
        profile.userOrder = ProfileManager.nextOrder()

        when (content.type) {
            ProfileTypeLocal -> {
                typedProfile.type = TypedProfile.Type.Local
            }
            ProfileTypeiCloud -> {
                return ImportResult.Error(context.getString(R.string.icloud_profile_unsupported))
            }
            ProfileTypeRemote -> {
                typedProfile.type = TypedProfile.Type.Remote
                typedProfile.remoteURL = content.remotePath
                typedProfile.autoUpdate = content.autoUpdate
                typedProfile.autoUpdateInterval = content.autoUpdateInterval
                typedProfile.lastUpdated = Date(content.lastUpdated)
            }
        }

        // Save config file
        val fileID = ProfileManager.nextFileID()
        val configDirectory = File(context.filesDir, "configs").also { it.mkdirs() }
        val configFile = File(configDirectory, "$fileID.json")
        configFile.writeTextAtomically(content.config)
        typedProfile.path = configFile.path

        try {
            // Create profile in database and select it
            ProfileManager.create(profile, andSelect = true)
        } catch (e: Throwable) {
            runCatching { configFile.delete() }
            throw e
        }

        return ImportResult.Success(profile)
    }

    private suspend fun importRemoteProfile(name: String, url: String): ImportResult {
        val typedProfile =
            TypedProfile().apply {
                type = TypedProfile.Type.Remote
                remoteURL = url
                autoUpdate = true
                autoUpdateInterval = 60
                lastUpdated = Date()
            }

        val profile =
            Profile(name = name, typed = typedProfile).apply {
                userOrder = ProfileManager.nextOrder()
            }

        // Create empty config file for remote profile
        val fileID = ProfileManager.nextFileID()
        val configDirectory = File(context.filesDir, "configs").also { it.mkdirs() }
        val configFile = File(configDirectory, "$fileID.json")
        configFile.writeTextAtomically("{}")
        typedProfile.path = configFile.path

        try {
            // Create profile in database and select it
            ProfileManager.create(profile, andSelect = true)
        } catch (e: Throwable) {
            runCatching { configFile.delete() }
            throw e
        }

        return ImportResult.Success(profile)
    }

    private fun extractProfileNameFromUrl(url: String): String {
        // Extract name from URL or use default
        return url.substringAfterLast("/")
            .substringBeforeLast(".")
            .takeIf { it.isNotEmpty() }
            ?: "Remote Profile"
    }

    private fun extractHostFromUrl(url: String): String = try {
        val uri = Uri.parse(url)
        uri.host ?: url
    } catch (e: Exception) {
        url
    }

    private fun getFileNameFromUri(uri: Uri): String {
        var filename = "Imported Profile"

        // Try to get filename from content resolver
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (nameIndex >= 0 && cursor.moveToFirst()) {
                filename = cursor.getString(nameIndex)
                    ?.substringBeforeLast(".") // Remove extension
                    ?.takeIf { it.isNotEmpty() }
                    ?: filename
            }
        }

        // Fallback to getting from URI path
        if (filename == "Imported Profile") {
            uri.lastPathSegment?.let { segment ->
                filename = segment
                    .substringBeforeLast(".")
                    .takeIf { it.isNotEmpty() }
                    ?: filename
            }
        }

        return filename
    }

    private fun isJsonConfiguration(content: String): Boolean {
        val trimmed = content.trimStart()
        return trimmed.startsWith("{") || trimmed.startsWith("[")
    }

    private suspend fun importJsonConfiguration(jsonContent: String, profileName: String): ImportResult {
        return try {
            // Validate the configuration (supports YAML/JSONC/legacy stack via ConfigCompiler fallback)
            try {
                RuntimeConfigHelper.validateRemoteProfileContent(null, jsonContent)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Configuration validation failed
                return ImportResult.Error(
                    context.getString(R.string.error_invalid_configuration, DiagnosticRedaction.formatThrowable(e)),
                )
            }

            // Create a local profile with the JSON configuration
            val typedProfile =
                TypedProfile().apply {
                    type = TypedProfile.Type.Local
                }

            val profile =
                Profile(
                    name = profileName.ifEmpty { "Imported Profile" },
                    typed = typedProfile,
                ).apply {
                    userOrder = ProfileManager.nextOrder()
                }

            // Save the configuration file atomically
            val fileID = ProfileManager.nextFileID()
            val configDirectory = File(context.filesDir, "configs").also { it.mkdirs() }
            val configFile = File(configDirectory, "$fileID.json")
            configFile.writeTextAtomically(jsonContent)
            typedProfile.path = configFile.path

            try {
                // Create profile in database and select it
                ProfileManager.create(profile, andSelect = true)
            } catch (e: Throwable) {
                runCatching { configFile.delete() }
                throw e
            }

            ImportResult.Success(profile)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ImportResult.Error(DiagnosticRedaction.formatThrowable(e))
        }
    }
}
