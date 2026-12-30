package io.nekohasekai.sfa.bg

import io.nekohasekai.sfa.constant.SettingsKey
import io.nekohasekai.sfa.database.OverrideItem
import io.nekohasekai.sfa.database.TypedProfile
import io.nekohasekai.sfa.database.preference.KeyValueEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class LocalBackupManagerTest {
    @Test
    fun `KeyValueEntity stringSet round-trips multi-byte UTF-8 entries without corruption`() {
        val values = setOf("中文规则集", "节点-香港🇭🇰", "ascii-tag", "日本語テスト")
        val entity = KeyValueEntity("tun_bypass_rule_set_tags").put(values)
        assertEquals(values, entity.stringSet)

        // Malformed/truncated buffer must not throw NegativeArraySizeException or BufferUnderflowException.
        val corrupted = KeyValueEntity("corrupted").apply {
            valueType = KeyValueEntity.TYPE_STRING_SET
            value = byteArrayOf(0x7F, 0x7F, 0x7F, 0x7F, 0x01)
        }
        assertEquals(emptySet<String>(), corrupted.stringSet)

        val shortLong = KeyValueEntity("short_long").apply {
            valueType = KeyValueEntity.TYPE_LONG
            value = byteArrayOf(0x01, 0x02)
        }
        assertNull(shortLong.long)
    }

    @Test
    fun `writeBundleToZip and readBundleFromZip preserve profiles overrides and all setting types`() {
        val original = BackupBundle(
            version = BackupBundle.FORMAT_VERSION,
            appVersion = "1.15.0-beta.7",
            exportedAtMs = 1_767_000_000_000L,
            selectedProfileIndex = 1,
            profiles = listOf(
                BackupProfileRecord(
                    userOrder = 0L,
                    name = "本地配置",
                    icon = "local",
                    type = TypedProfile.Type.Local,
                    remoteUrl = "",
                    lastUpdatedMs = 1000L,
                    autoUpdate = false,
                    autoUpdateInterval = 60,
                    customUserAgent = "",
                    updateViaProxy = false,
                    subscriptionUpload = -1L,
                    subscriptionDownload = -1L,
                    subscriptionTotal = -1L,
                    subscriptionExpire = -1L,
                    content = """{"log":{"level":"info"}}""",
                ),
                BackupProfileRecord(
                    userOrder = 1L,
                    name = "订阅配置",
                    icon = null,
                    type = TypedProfile.Type.Remote,
                    remoteUrl = "https://example.com/sub",
                    lastUpdatedMs = 2000L,
                    autoUpdate = true,
                    autoUpdateInterval = 120,
                    customUserAgent = "NaraBox-Test",
                    updateViaProxy = true,
                    subscriptionUpload = 100L,
                    subscriptionDownload = 200L,
                    subscriptionTotal = 1000L,
                    subscriptionExpire = 9_999_999L,
                    content = """{"inbounds":[{"type":"tun"}]}""",
                ),
            ),
            overrides = listOf(
                BackupOverrideRecord(
                    userOrder = 0L,
                    name = "无泄露DNS",
                    type = OverrideItem.TYPE_JS,
                    enabled = true,
                    scopeProfileIndex = -1,
                    remoteUrl = "",
                    autoUpdate = false,
                    updateViaProxy = false,
                    lastUpdatedMs = 0L,
                    scriptOptionsJson = """{"启用FakeIP":true}""",
                    content = "function main(config) { return config; }",
                ),
                BackupOverrideRecord(
                    userOrder = 1L,
                    name = "单配置补丁",
                    type = OverrideItem.TYPE_YAML,
                    enabled = false,
                    scopeProfileIndex = 1,
                    remoteUrl = "https://example.com/patch.yaml",
                    autoUpdate = true,
                    updateViaProxy = true,
                    lastUpdatedMs = 3000L,
                    scriptOptionsJson = "{}",
                    content = "log:\n  level: debug\n",
                ),
            ),
            settings = listOf(
                BackupSettingEntry(key = SettingsKey.TUN_AUTO_REDIRECT, valueType = KeyValueEntity.TYPE_BOOLEAN, booleanValue = true),
                BackupSettingEntry(key = SettingsKey.TUN_MTU, valueType = KeyValueEntity.TYPE_LONG, longValue = 9000L),
                BackupSettingEntry(key = SettingsKey.RUN_MODE, valueType = KeyValueEntity.TYPE_STRING, stringValue = "root_tun"),
                BackupSettingEntry(
                    key = SettingsKey.TUN_BYPASS_RULE_SET_TAGS,
                    valueType = KeyValueEntity.TYPE_STRING_SET,
                    stringSetValue = listOf("中文标签", "geoip-cn"),
                ),
            ),
        )

        val baos = ByteArrayOutputStream()
        LocalBackupManager.writeBundleToZip(original, baos)
        val restored = LocalBackupManager.readBundleFromZip(ByteArrayInputStream(baos.toByteArray()))

        assertEquals(original.appVersion, restored.appVersion)
        assertEquals(original.exportedAtMs, restored.exportedAtMs)
        assertEquals(original.selectedProfileIndex, restored.selectedProfileIndex)
        assertEquals(original.profiles, restored.profiles)
        assertEquals(original.overrides, restored.overrides)
        assertEquals(original.settings, restored.settings)
    }

    @Test
    fun `backupSettingToEntity filters out non-portable runtime keys and converts valid types`() {
        for (blockedKey in LocalBackupManager.NON_PORTABLE_SETTING_KEYS) {
            val res = LocalBackupManager.backupSettingToEntity(
                BackupSettingEntry(key = blockedKey, valueType = KeyValueEntity.TYPE_BOOLEAN, booleanValue = true),
            )
            assertNull("Non-portable key $blockedKey must not be restored", res)
        }
        val entity = LocalBackupManager.backupSettingToEntity(
            BackupSettingEntry(
                key = SettingsKey.TUN_BYPASS_RULE_SET_TAGS,
                valueType = KeyValueEntity.TYPE_STRING_SET,
                stringSetValue = listOf("中文规则", "geosite-cn"),
            ),
        )
        assertNotNull(entity)
        assertEquals(setOf("中文规则", "geosite-cn"), entity!!.stringSet)
        val roundTripped = LocalBackupManager.entityToBackupSetting(entity)
        assertEquals(listOf("geosite-cn", "中文规则"), roundTripped?.stringSetValue)
    }

    @Test
    fun `readBundleFromZip rejects zip slip entries and missing manifest`() {
        assertTrue(LocalBackupManager.isSafeZipEntryName("manifest.json"))
        assertTrue(LocalBackupManager.isSafeZipEntryName("profiles/0.json"))
        assertFalse(LocalBackupManager.isSafeZipEntryName("../evil.json"))
        assertFalse(LocalBackupManager.isSafeZipEntryName("/etc/passwd"))
        assertFalse(LocalBackupManager.isSafeZipEntryName("profiles\\0.json"))

        val slipZip = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { zos ->
                zos.putNextEntry(ZipEntry("../evil.txt"))
                zos.write("boom".toByteArray(StandardCharsets.UTF_8))
                zos.closeEntry()
            }
        }.toByteArray()
        val slipErr = runCatching { LocalBackupManager.readBundleFromZip(ByteArrayInputStream(slipZip)) }.exceptionOrNull()
        assertNotNull("ZIP slip entry must be rejected", slipErr)

        val noManifestZip = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { zos ->
                zos.putNextEntry(ZipEntry("profiles/0.json"))
                zos.write("{}".toByteArray(StandardCharsets.UTF_8))
                zos.closeEntry()
            }
        }.toByteArray()
        val manifestErr = runCatching { LocalBackupManager.readBundleFromZip(ByteArrayInputStream(noManifestZip)) }.exceptionOrNull()
        assertNotNull("Missing manifest must be rejected", manifestErr)
    }

    @Test
    fun `resolveRestoredOverrideScope disables out-of-range profile overrides instead of promoting them globally`() {
        val ids = listOf(101L, 202L)
        assertEquals(OverrideItem.SCOPE_GLOBAL to true, LocalBackupManager.resolveRestoredOverrideScope(-1, true, ids))
        assertEquals(OverrideItem.SCOPE_GLOBAL to false, LocalBackupManager.resolveRestoredOverrideScope(-1, false, ids))
        assertEquals(202L to true, LocalBackupManager.resolveRestoredOverrideScope(1, true, ids))
        // Corrupted/out-of-range profile index must degrade to disabled global override rather than active global.
        assertEquals(OverrideItem.SCOPE_GLOBAL to false, LocalBackupManager.resolveRestoredOverrideScope(5, true, ids))
        assertEquals(OverrideItem.SCOPE_GLOBAL to false, LocalBackupManager.resolveRestoredOverrideScope(0, true, emptyList()))
    }

    @Test
    fun `readBundleFromZip rejects manifest referencing missing contentFile and excludes ACTIVE_REMOTE_SERVER_ID`() {
        assertTrue(
            "ACTIVE_REMOTE_SERVER_ID must be non-portable",
            SettingsKey.ACTIVE_REMOTE_SERVER_ID in LocalBackupManager.NON_PORTABLE_SETTING_KEYS,
        )
        assertTrue(
            "GITHUB_TOKEN must never be exported in portable backup archives",
            SettingsKey.GITHUB_TOKEN in LocalBackupManager.NON_PORTABLE_SETTING_KEYS,
        )
        assertTrue(
            "DEBUG_CLI_BACKUP_ENABLED must remain device-local and excluded from backups",
            SettingsKey.DEBUG_CLI_BACKUP_ENABLED in LocalBackupManager.NON_PORTABLE_SETTING_KEYS,
        )
        assertTrue(
            "SERVICE_MODE must be derived via rebuildServiceMode and excluded from raw backup restore",
            SettingsKey.SERVICE_MODE in LocalBackupManager.NON_PORTABLE_SETTING_KEYS,
        )
        val duplicateRefZip = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { zos ->
                zos.putNextEntry(ZipEntry("profiles/0.json"))
                zos.write("{}".toByteArray(StandardCharsets.UTF_8))
                zos.closeEntry()
                zos.putNextEntry(ZipEntry(LocalBackupManager.MANIFEST_ENTRY))
                zos.write(
                    """{"version":1,"appVersion":"1.15.0","exportedAtMs":1,"selectedProfileIndex":0,"profiles":[{"name":"P1","contentFile":"profiles/0.json"},{"name":"P2","contentFile":"profiles/0.json"}],"overrides":[],"settings":[]}"""
                        .toByteArray(StandardCharsets.UTF_8),
                )
                zos.closeEntry()
            }
        }.toByteArray()
        val dupErr = runCatching { LocalBackupManager.readBundleFromZip(ByteArrayInputStream(duplicateRefZip)) }.exceptionOrNull()
        assertNotNull("Manifest referencing the same contentFile twice must be rejected", dupErr)
        val missingContentZip = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { zos ->
                zos.putNextEntry(ZipEntry(LocalBackupManager.MANIFEST_ENTRY))
                zos.write(
                    """{"version":1,"appVersion":"1.15.0","exportedAtMs":1,"selectedProfileIndex":0,"profiles":[{"name":"P","contentFile":"profiles/0.json"}],"overrides":[],"settings":[]}"""
                        .toByteArray(StandardCharsets.UTF_8),
                )
                zos.closeEntry()
            }
        }.toByteArray()
        val err = runCatching { LocalBackupManager.readBundleFromZip(ByteArrayInputStream(missingContentZip)) }.exceptionOrNull()
        assertNotNull("Missing profile contentFile entry must be rejected", err)
    }
}
