package io.nekohasekai.sfa.bg

import io.nekohasekai.sfa.BuildConfig
import io.nekohasekai.sfa.constant.ServiceMode
import io.nekohasekai.sfa.constant.SettingsKey
import io.nekohasekai.sfa.database.OverrideItem
import io.nekohasekai.sfa.database.OverrideManager
import io.nekohasekai.sfa.database.Profile
import io.nekohasekai.sfa.database.ProfileManager
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.database.TypedProfile
import io.nekohasekai.sfa.database.preference.KeyValueEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

enum class BackupRestoreMode {
    REPLACE,
    MERGE,
}

data class BackupProfileRecord(
    val userOrder: Long,
    val name: String,
    val icon: String?,
    val type: TypedProfile.Type,
    val remoteUrl: String,
    val lastUpdatedMs: Long,
    val autoUpdate: Boolean,
    val autoUpdateInterval: Int,
    val customUserAgent: String,
    val updateViaProxy: Boolean,
    val subscriptionUpload: Long,
    val subscriptionDownload: Long,
    val subscriptionTotal: Long,
    val subscriptionExpire: Long,
    val content: String,
)

data class BackupOverrideRecord(
    val userOrder: Long,
    val name: String,
    val type: String,
    val enabled: Boolean,
    val scopeProfileIndex: Int, // -1 for global, >= 0 index into BackupBundle.profiles
    val remoteUrl: String,
    val autoUpdate: Boolean,
    val updateViaProxy: Boolean,
    val lastUpdatedMs: Long,
    val scriptOptionsJson: String,
    val content: String,
)

data class BackupSettingEntry(
    val key: String,
    val valueType: Int,
    val booleanValue: Boolean? = null,
    val floatValue: Float? = null,
    val longValue: Long? = null,
    val stringValue: String? = null,
    val stringSetValue: List<String>? = null,
)

data class BackupBundle(
    val version: Int = FORMAT_VERSION,
    val appVersion: String = "",
    val exportedAtMs: Long = System.currentTimeMillis(),
    val selectedProfileIndex: Int = -1,
    val profiles: List<BackupProfileRecord> = emptyList(),
    val overrides: List<BackupOverrideRecord> = emptyList(),
    val settings: List<BackupSettingEntry> = emptyList(),
) {
    companion object {
        const val FORMAT_VERSION = 1
    }
}

data class BackupSummary(
    val appVersion: String,
    val exportedAtMs: Long,
    val profileCount: Int,
    val overrideCount: Int,
    val settingCount: Int,
)

/**
 * Local full-configuration backup & restore manager for NaraBox.
 * Exports/imports all profiles (with config files), overrides (with scripts/patches and
 * profile-scope remapping), and portable app/service/tuning settings in a single ZIP archive.
 */
object LocalBackupManager {
    internal const val MANIFEST_ENTRY = "manifest.json"
    private const val MAX_ENTRY_COUNT = 1024
    private const val MAX_SINGLE_ENTRY_BYTES = 16L * 1024L * 1024L
    private const val MAX_TOTAL_EXTRACTED_BYTES = 64L * 1024L * 1024L

    /** Runtime/device-local keys excluded from portable backups so restores never pollute state. */
    internal val NON_PORTABLE_SETTING_KEYS = setOf(
        SettingsKey.SELECTED_PROFILE,
        SettingsKey.STARTED_BY_USER,
        SettingsKey.SERVICE_MODE,
        SettingsKey.CACHED_UPDATE_INFO,
        SettingsKey.CACHED_APK_PATH,
        SettingsKey.LAST_SHOWN_UPDATE_VERSION,
        SettingsKey.ROOT_BOOT_SCRIPT_ENABLED,
        SettingsKey.ACTIVE_REMOTE_SERVER_ID,
        SettingsKey.GITHUB_TOKEN,
        SettingsKey.DEBUG_CLI_BACKUP_ENABLED,
    )

    private val operationMutex = Mutex()
    private val prettyJson = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
    }

    fun defaultBackupFileName(nowMs: Long = System.currentTimeMillis()): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(nowMs))
        return "NaraBox-backup-$stamp.zip"
    }

    suspend fun exportToStream(outputStream: OutputStream): BackupSummary = withContext(Dispatchers.IO) {
        operationMutex.withLock {
            Settings.dataStore.initialize()
            Settings.dataStore.flush()

            val profiles = ProfileManager.list()
            val profileIdToIndex = HashMap<Long, Int>(profiles.size)
            val profileRecords = profiles.mapIndexed { idx, profile ->
                profileIdToIndex[profile.id] = idx
                val content = if (profile.typed.path.isNotBlank()) {
                    val file = File(profile.typed.path)
                    if (file.exists()) runCatching { file.readText() }.getOrDefault("") else ""
                } else {
                    ""
                }
                BackupProfileRecord(
                    userOrder = profile.userOrder,
                    name = profile.name,
                    icon = profile.icon,
                    type = profile.typed.type,
                    remoteUrl = profile.typed.remoteURL,
                    lastUpdatedMs = profile.typed.lastUpdated.time,
                    autoUpdate = profile.typed.autoUpdate,
                    autoUpdateInterval = profile.typed.autoUpdateInterval,
                    customUserAgent = profile.typed.customUserAgent,
                    updateViaProxy = profile.typed.updateViaProxy,
                    subscriptionUpload = profile.typed.subscriptionUpload,
                    subscriptionDownload = profile.typed.subscriptionDownload,
                    subscriptionTotal = profile.typed.subscriptionTotal,
                    subscriptionExpire = profile.typed.subscriptionExpire,
                    content = content,
                )
            }

            val overrides = OverrideManager.list()
            val overrideRecords = overrides.map { item ->
                val scopeIdx = if (item.scopeProfileId > 0L) {
                    profileIdToIndex[item.scopeProfileId] ?: -1
                } else {
                    -1
                }
                BackupOverrideRecord(
                    userOrder = item.userOrder,
                    name = item.name,
                    type = item.type,
                    enabled = item.enabled,
                    scopeProfileIndex = scopeIdx,
                    remoteUrl = item.remoteUrl,
                    autoUpdate = item.autoUpdate,
                    updateViaProxy = item.updateViaProxy,
                    lastUpdatedMs = item.lastUpdated,
                    scriptOptionsJson = item.scriptOptionsJson,
                    content = OverrideManager.readContent(item),
                )
            }

            val settingEntries = Settings.dataStore.snapshotAll()
                .filter { it.key.isNotBlank() && it.key !in NON_PORTABLE_SETTING_KEYS }
                .sortedBy { it.key }
                .mapNotNull(::entityToBackupSetting)

            val selectedIdx = profileIdToIndex[Settings.selectedProfile] ?: -1
            val bundle = BackupBundle(
                version = BackupBundle.FORMAT_VERSION,
                appVersion = BuildConfig.VERSION_NAME,
                exportedAtMs = System.currentTimeMillis(),
                selectedProfileIndex = selectedIdx,
                profiles = profileRecords,
                overrides = overrideRecords,
                settings = settingEntries,
            )

            writeBundleToZip(bundle, outputStream)
            BackupSummary(
                appVersion = bundle.appVersion,
                exportedAtMs = bundle.exportedAtMs,
                profileCount = bundle.profiles.size,
                overrideCount = bundle.overrides.size,
                settingCount = bundle.settings.size,
            )
        }
    }

    suspend fun inspectFromStream(inputStream: InputStream): BackupBundle = withContext(Dispatchers.IO) {
        readBundleFromZip(inputStream)
    }

    suspend fun restoreBundle(
        bundle: BackupBundle,
        mode: BackupRestoreMode,
    ): BackupSummary = withContext(Dispatchers.IO) {
        operationMutex.withLock {
            Settings.dataStore.initialize()
            val wasRunning = ServiceTransitions.isAnyServiceActive()
            if (mode == BackupRestoreMode.REPLACE && wasRunning) {
                if (!ServiceTransitions.stopEverything()) {
                    error("Timed out stopping active service before restore")
                }
            }

            // Capture existing data before writing new entries so any I/O failure during
            // creation rolls back the new entries without wiping the user's current config.
            val existingOverrides = if (mode == BackupRestoreMode.REPLACE) OverrideManager.list() else emptyList()
            val existingProfiles = if (mode == BackupRestoreMode.REPLACE) ProfileManager.list() else emptyList()

            val createdProfiles = ArrayList<Profile>(bundle.profiles.size)
            val createdOverrides = ArrayList<OverrideItem>(bundle.overrides.size)
            val newProfileIds = ArrayList<Long>(bundle.profiles.size)
            try {
                for (record in bundle.profiles) {
                    val profile = Profile(
                        name = record.name.ifBlank { "Imported Profile" },
                        icon = record.icon,
                        typed = TypedProfile().apply {
                            type = record.type
                            remoteURL = record.remoteUrl
                            lastUpdated = Date(record.lastUpdatedMs.coerceAtLeast(0L))
                            autoUpdate = record.autoUpdate
                            autoUpdateInterval = record.autoUpdateInterval.coerceAtLeast(15)
                            customUserAgent = record.customUserAgent
                            updateViaProxy = record.updateViaProxy
                            subscriptionUpload = record.subscriptionUpload
                            subscriptionDownload = record.subscriptionDownload
                            subscriptionTotal = record.subscriptionTotal
                            subscriptionExpire = record.subscriptionExpire
                        },
                    )
                    val created = ProfileManager.createWithConfig(
                        profile = profile,
                        configContent = record.content,
                        andSelect = false,
                    )
                    createdProfiles.add(created)
                    newProfileIds.add(created.id)
                }

                for (record in bundle.overrides) {
                    val normalizedType = when (record.type) {
                        OverrideItem.TYPE_YAML, OverrideItem.TYPE_JSON, OverrideItem.TYPE_JS -> record.type
                        else -> OverrideItem.TYPE_JS
                    }
                    val (mappedScopeId, effectiveEnabled) = resolveRestoredOverrideScope(
                        scopeProfileIndex = record.scopeProfileIndex,
                        enabled = record.enabled,
                        newProfileIds = newProfileIds,
                    )
                    val item = OverrideItem(
                        name = record.name.ifBlank { "Imported Override" },
                        type = normalizedType,
                        enabled = effectiveEnabled,
                        scopeProfileId = mappedScopeId,
                        remoteUrl = record.remoteUrl,
                        autoUpdate = record.autoUpdate,
                        updateViaProxy = record.updateViaProxy,
                        lastUpdated = record.lastUpdatedMs.coerceAtLeast(0L),
                        scriptOptionsJson = record.scriptOptionsJson.ifBlank { "{}" },
                    )
                    createdOverrides.add(OverrideManager.create(item, record.content))
                }

                if (mode == BackupRestoreMode.REPLACE) {
                    val entities = bundle.settings.mapNotNull(::backupSettingToEntity)
                    Settings.dataStore.replacePortable(entities, NON_PORTABLE_SETTING_KEYS)
                    Settings.selectedProfile = when {
                        bundle.selectedProfileIndex in newProfileIds.indices -> newProfileIds[bundle.selectedProfileIndex]
                        newProfileIds.isNotEmpty() -> newProfileIds.first()
                        else -> -1L
                    }
                    Settings.rebuildServiceMode()
                    // When REPLACE switches away from ROOT_TUN, remove any installed Magisk boot
                    // script so the next reboot does not force-launch RootTunService and overwrite mode.
                    if (Settings.runMode != ServiceMode.ROOT_TUN && Settings.rootBootScriptEnabled) {
                        val removeRes = RootDaemonController.syncBootScript(false)
                        if (removeRes.isSuccess) {
                            Settings.rootBootScriptEnabled = false
                        }
                    }
                    Settings.dataStore.flush()
                } else if (Settings.selectedProfile == -1L && newProfileIds.isNotEmpty()) {
                    val targetIdx = bundle.selectedProfileIndex.takeIf { it in newProfileIds.indices } ?: 0
                    Settings.selectedProfile = newProfileIds[targetIdx]
                    Settings.dataStore.flush()
                }
            } catch (e: Throwable) {
                for (item in createdOverrides.asReversed()) {
                    runCatching { OverrideManager.delete(item) }
                }
                if (createdProfiles.isNotEmpty()) {
                    runCatching { ProfileManager.delete(createdProfiles) }
                }
                throw e
            }

            if (mode == BackupRestoreMode.REPLACE) {
                for (item in existingOverrides) {
                    runCatching { OverrideManager.delete(item) }
                }
                if (existingProfiles.isNotEmpty()) {
                    runCatching { ProfileManager.delete(existingProfiles) }
                }
            }

            try {
                UpdateProfileWork.reconfigureUpdater()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
            }

            BackupSummary(
                appVersion = bundle.appVersion,
                exportedAtMs = bundle.exportedAtMs,
                profileCount = bundle.profiles.size,
                overrideCount = bundle.overrides.size,
                settingCount = if (mode == BackupRestoreMode.REPLACE) bundle.settings.size else 0,
            )
        }
    }

    /**
     * Resolves the restored override's scope and enabled state. If a profile-scoped override
     * references an out-of-range profile index (e.g. from a hand-edited or damaged archive),
     * degrade safely to disabled global scope rather than silently promoting it to an active
     * global override affecting every profile.
     */
    internal fun resolveRestoredOverrideScope(
        scopeProfileIndex: Int,
        enabled: Boolean,
        newProfileIds: List<Long>,
    ): Pair<Long, Boolean> = when {
        scopeProfileIndex < 0 -> OverrideItem.SCOPE_GLOBAL to enabled
        scopeProfileIndex in newProfileIds.indices -> newProfileIds[scopeProfileIndex] to enabled
        else -> OverrideItem.SCOPE_GLOBAL to false
    }

    internal fun entityToBackupSetting(entity: KeyValueEntity): BackupSettingEntry? = when (entity.valueType) {
        KeyValueEntity.TYPE_BOOLEAN -> entity.boolean?.let {
            BackupSettingEntry(key = entity.key, valueType = entity.valueType, booleanValue = it)
        }
        KeyValueEntity.TYPE_FLOAT -> entity.float?.let {
            BackupSettingEntry(key = entity.key, valueType = entity.valueType, floatValue = it)
        }
        KeyValueEntity.TYPE_LONG -> entity.long?.let {
            BackupSettingEntry(key = entity.key, valueType = entity.valueType, longValue = it)
        }
        KeyValueEntity.TYPE_STRING -> entity.string?.let {
            BackupSettingEntry(key = entity.key, valueType = entity.valueType, stringValue = it)
        }
        KeyValueEntity.TYPE_STRING_SET -> entity.stringSet?.let {
            BackupSettingEntry(key = entity.key, valueType = entity.valueType, stringSetValue = it.sorted())
        }
        else -> null
    }

    internal fun backupSettingToEntity(entry: BackupSettingEntry): KeyValueEntity? {
        if (entry.key.isBlank() || entry.key in NON_PORTABLE_SETTING_KEYS) return null
        return when (entry.valueType) {
            KeyValueEntity.TYPE_BOOLEAN -> entry.booleanValue?.let { KeyValueEntity(entry.key).put(it) }
            KeyValueEntity.TYPE_FLOAT -> entry.floatValue?.let { KeyValueEntity(entry.key).put(it) }
            KeyValueEntity.TYPE_LONG -> entry.longValue?.let { KeyValueEntity(entry.key).put(it) }
            KeyValueEntity.TYPE_STRING -> entry.stringValue?.let { KeyValueEntity(entry.key).put(it) }
            KeyValueEntity.TYPE_STRING_SET -> entry.stringSetValue?.let { KeyValueEntity(entry.key).put(it.toSet()) }
            else -> null
        }
    }

    internal fun writeBundleToZip(bundle: BackupBundle, outputStream: OutputStream) {
        ZipOutputStream(outputStream).use { zos ->
            val profileJsonList = bundle.profiles.mapIndexed { idx, p ->
                val contentFile = "profiles/$idx.json"
                writeZipEntry(zos, contentFile, p.content.toByteArray(StandardCharsets.UTF_8))
                buildJsonObjectMap(
                    "userOrder" to JsonPrimitive(p.userOrder),
                    "name" to JsonPrimitive(p.name),
                    "icon" to p.icon?.let(::JsonPrimitive),
                    "type" to JsonPrimitive(p.type.name),
                    "remoteUrl" to JsonPrimitive(p.remoteUrl),
                    "lastUpdatedMs" to JsonPrimitive(p.lastUpdatedMs),
                    "autoUpdate" to JsonPrimitive(p.autoUpdate),
                    "autoUpdateInterval" to JsonPrimitive(p.autoUpdateInterval),
                    "customUserAgent" to JsonPrimitive(p.customUserAgent),
                    "updateViaProxy" to JsonPrimitive(p.updateViaProxy),
                    "subscriptionUpload" to JsonPrimitive(p.subscriptionUpload),
                    "subscriptionDownload" to JsonPrimitive(p.subscriptionDownload),
                    "subscriptionTotal" to JsonPrimitive(p.subscriptionTotal),
                    "subscriptionExpire" to JsonPrimitive(p.subscriptionExpire),
                    "contentFile" to JsonPrimitive(contentFile),
                )
            }

            val overrideJsonList = bundle.overrides.mapIndexed { idx, o ->
                val ext = when (o.type) {
                    OverrideItem.TYPE_YAML -> "yaml"
                    OverrideItem.TYPE_JSON -> "json"
                    else -> "js"
                }
                val contentFile = "overrides/$idx.$ext"
                writeZipEntry(zos, contentFile, o.content.toByteArray(StandardCharsets.UTF_8))
                buildJsonObjectMap(
                    "userOrder" to JsonPrimitive(o.userOrder),
                    "name" to JsonPrimitive(o.name),
                    "type" to JsonPrimitive(o.type),
                    "enabled" to JsonPrimitive(o.enabled),
                    "scopeProfileIndex" to JsonPrimitive(o.scopeProfileIndex),
                    "remoteUrl" to JsonPrimitive(o.remoteUrl),
                    "autoUpdate" to JsonPrimitive(o.autoUpdate),
                    "updateViaProxy" to JsonPrimitive(o.updateViaProxy),
                    "lastUpdatedMs" to JsonPrimitive(o.lastUpdatedMs),
                    "scriptOptionsJson" to JsonPrimitive(o.scriptOptionsJson),
                    "contentFile" to JsonPrimitive(contentFile),
                )
            }

            val settingJsonList = bundle.settings.mapNotNull { s ->
                val valueElem: JsonElement = when (s.valueType) {
                    KeyValueEntity.TYPE_BOOLEAN -> JsonPrimitive(s.booleanValue ?: return@mapNotNull null)
                    KeyValueEntity.TYPE_FLOAT -> JsonPrimitive(s.floatValue ?: return@mapNotNull null)
                    KeyValueEntity.TYPE_LONG -> JsonPrimitive(s.longValue ?: return@mapNotNull null)
                    KeyValueEntity.TYPE_STRING -> JsonPrimitive(s.stringValue ?: return@mapNotNull null)
                    KeyValueEntity.TYPE_STRING_SET -> JsonArray((s.stringSetValue ?: return@mapNotNull null).map(::JsonPrimitive))
                    else -> return@mapNotNull null
                }
                buildJsonObjectMap(
                    "key" to JsonPrimitive(s.key),
                    "valueType" to JsonPrimitive(s.valueType),
                    "value" to valueElem,
                )
            }

            val manifest = buildJsonObjectMap(
                "version" to JsonPrimitive(bundle.version),
                "appVersion" to JsonPrimitive(bundle.appVersion),
                "exportedAtMs" to JsonPrimitive(bundle.exportedAtMs),
                "selectedProfileIndex" to JsonPrimitive(bundle.selectedProfileIndex),
                "profiles" to JsonArray(profileJsonList),
                "overrides" to JsonArray(overrideJsonList),
                "settings" to JsonArray(settingJsonList),
            )
            val manifestBytes = prettyJson.encodeToString(JsonObject.serializer(), manifest)
                .toByteArray(StandardCharsets.UTF_8)
            writeZipEntry(zos, MANIFEST_ENTRY, manifestBytes)
            zos.finish()
        }
    }

    internal fun readBundleFromZip(inputStream: InputStream): BackupBundle {
        val entries = HashMap<String, ByteArray>()
        var totalBytes = 0L
        var entryCount = 0
        ZipInputStream(inputStream).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                entryCount++
                require(entryCount <= MAX_ENTRY_COUNT) { "Backup archive contains too many entries" }
                val name = entry.name
                require(isSafeZipEntryName(name)) { "Unsafe backup entry path: $name" }
                require(!entries.containsKey(name)) { "Duplicate backup archive entry: $name" }
                if (!entry.isDirectory) {
                    val bytes = readBoundedBytes(zis, MAX_SINGLE_ENTRY_BYTES)
                    totalBytes += bytes.size
                    require(totalBytes <= MAX_TOTAL_EXTRACTED_BYTES) { "Backup archive exceeds maximum supported size" }
                    entries[name] = bytes
                }
                zis.closeEntry()
            }
        }
        val manifestBytes = entries[MANIFEST_ENTRY]
            ?: throw IllegalArgumentException("Invalid backup archive: missing $MANIFEST_ENTRY")
        val manifestText = String(manifestBytes, StandardCharsets.UTF_8)
        val manifest = prettyJson.parseToJsonElement(manifestText) as? JsonObject
            ?: throw IllegalArgumentException("Invalid backup manifest JSON")

        val version = (manifest["version"] as? JsonPrimitive)?.intOrNull
            ?: throw IllegalArgumentException("Missing backup format version")
        require(version in 1..BackupBundle.FORMAT_VERSION) {
            "Unsupported backup format version: $version"
        }

        val appVersion = (manifest["appVersion"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val exportedAtMs = (manifest["exportedAtMs"] as? JsonPrimitive)?.longOrNull ?: 0L
        val selectedProfileIndex = (manifest["selectedProfileIndex"] as? JsonPrimitive)?.intOrNull ?: -1

        val rawProfiles = (manifest["profiles"] as? JsonArray) ?: emptyList()
        val rawOverrides = (manifest["overrides"] as? JsonArray) ?: emptyList()
        require(rawProfiles.size <= MAX_ENTRY_COUNT) { "Backup manifest contains too many profiles" }
        require(rawOverrides.size <= MAX_ENTRY_COUNT) { "Backup manifest contains too many overrides" }
        val consumedContentFiles = HashSet<String>(rawProfiles.size + rawOverrides.size)

        val profiles = rawProfiles.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val contentFile = (obj["contentFile"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            require(consumedContentFiles.add(contentFile)) {
                "Backup manifest references duplicate content entry: $contentFile"
            }
            val rawBytes = entries.remove(contentFile)
                ?: throw IllegalArgumentException("Backup archive missing profile content entry: $contentFile")
            val content = String(rawBytes, StandardCharsets.UTF_8)
            val typeStr = (obj["type"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val type = if (typeStr.equals(TypedProfile.Type.Remote.name, ignoreCase = true)) {
                TypedProfile.Type.Remote
            } else {
                TypedProfile.Type.Local
            }
            BackupProfileRecord(
                userOrder = (obj["userOrder"] as? JsonPrimitive)?.longOrNull ?: 0L,
                name = (obj["name"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                icon = (obj["icon"] as? JsonPrimitive)?.contentOrNull,
                type = type,
                remoteUrl = (obj["remoteUrl"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                lastUpdatedMs = (obj["lastUpdatedMs"] as? JsonPrimitive)?.longOrNull ?: 0L,
                autoUpdate = (obj["autoUpdate"] as? JsonPrimitive)?.booleanOrNull ?: false,
                autoUpdateInterval = (obj["autoUpdateInterval"] as? JsonPrimitive)?.intOrNull ?: 60,
                customUserAgent = (obj["customUserAgent"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                updateViaProxy = (obj["updateViaProxy"] as? JsonPrimitive)?.booleanOrNull ?: false,
                subscriptionUpload = (obj["subscriptionUpload"] as? JsonPrimitive)?.longOrNull ?: -1L,
                subscriptionDownload = (obj["subscriptionDownload"] as? JsonPrimitive)?.longOrNull ?: -1L,
                subscriptionTotal = (obj["subscriptionTotal"] as? JsonPrimitive)?.longOrNull ?: -1L,
                subscriptionExpire = (obj["subscriptionExpire"] as? JsonPrimitive)?.longOrNull ?: -1L,
                content = content,
            )
        }

        val overrides = rawOverrides.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val contentFile = (obj["contentFile"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            require(consumedContentFiles.add(contentFile)) {
                "Backup manifest references duplicate content entry: $contentFile"
            }
            val rawBytes = entries.remove(contentFile)
                ?: throw IllegalArgumentException("Backup archive missing override content entry: $contentFile")
            val content = String(rawBytes, StandardCharsets.UTF_8)
            BackupOverrideRecord(
                userOrder = (obj["userOrder"] as? JsonPrimitive)?.longOrNull ?: 0L,
                name = (obj["name"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                type = (obj["type"] as? JsonPrimitive)?.contentOrNull ?: OverrideItem.TYPE_JS,
                enabled = (obj["enabled"] as? JsonPrimitive)?.booleanOrNull ?: true,
                scopeProfileIndex = (obj["scopeProfileIndex"] as? JsonPrimitive)?.intOrNull ?: -1,
                remoteUrl = (obj["remoteUrl"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                autoUpdate = (obj["autoUpdate"] as? JsonPrimitive)?.booleanOrNull ?: false,
                updateViaProxy = (obj["updateViaProxy"] as? JsonPrimitive)?.booleanOrNull ?: false,
                lastUpdatedMs = (obj["lastUpdatedMs"] as? JsonPrimitive)?.longOrNull ?: 0L,
                scriptOptionsJson = (obj["scriptOptionsJson"] as? JsonPrimitive)?.contentOrNull ?: "{}",
                content = content,
            )
        }

        val settings = ((manifest["settings"] as? JsonArray) ?: emptyList()).mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val key = (obj["key"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val valueType = (obj["valueType"] as? JsonPrimitive)?.intOrNull ?: return@mapNotNull null
            val valueElem = obj["value"] ?: return@mapNotNull null
            when (valueType) {
                KeyValueEntity.TYPE_BOOLEAN -> (valueElem as? JsonPrimitive)?.booleanOrNull?.let {
                    BackupSettingEntry(key = key, valueType = valueType, booleanValue = it)
                }
                KeyValueEntity.TYPE_FLOAT -> (valueElem as? JsonPrimitive)?.doubleOrNull?.toFloat()?.let {
                    BackupSettingEntry(key = key, valueType = valueType, floatValue = it)
                }
                KeyValueEntity.TYPE_LONG -> (valueElem as? JsonPrimitive)?.longOrNull?.let {
                    BackupSettingEntry(key = key, valueType = valueType, longValue = it)
                }
                KeyValueEntity.TYPE_STRING -> (valueElem as? JsonPrimitive)?.contentOrNull?.let {
                    BackupSettingEntry(key = key, valueType = valueType, stringValue = it)
                }
                KeyValueEntity.TYPE_STRING_SET -> (valueElem as? JsonArray)?.mapNotNull {
                    (it as? JsonPrimitive)?.contentOrNull
                }?.let {
                    BackupSettingEntry(key = key, valueType = valueType, stringSetValue = it)
                }
                else -> null
            }
        }

        return BackupBundle(
            version = version,
            appVersion = appVersion,
            exportedAtMs = exportedAtMs,
            selectedProfileIndex = selectedProfileIndex,
            profiles = profiles,
            overrides = overrides,
            settings = settings,
        )
    }

    internal fun isSafeZipEntryName(name: String): Boolean {
        if (name.isBlank() || name.startsWith('/') || name.contains('\\')) return false
        return name.split('/').none { it == ".." }
    }

    private fun writeZipEntry(zos: ZipOutputStream, name: String, bytes: ByteArray) {
        zos.putNextEntry(ZipEntry(name))
        zos.write(bytes)
        zos.closeEntry()
    }

    private fun readBoundedBytes(input: InputStream, maxBytes: Long): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            require(total <= maxBytes) { "Backup entry exceeds maximum allowed size" }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun buildJsonObjectMap(vararg pairs: Pair<String, JsonElement?>): JsonObject {
        val map = LinkedHashMap<String, JsonElement>(pairs.size)
        for ((k, v) in pairs) {
            if (v != null) map[k] = v
        }
        return JsonObject(map)
    }
}
