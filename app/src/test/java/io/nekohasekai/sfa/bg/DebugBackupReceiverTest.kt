package io.nekohasekai.sfa.bg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DebugBackupReceiverTest {
    @Test
    fun `validateFileName accepts safe zip basenames and rejects traversal or non-zip names`() {
        assertEquals("backup.zip", DebugBackupReceiver.validateFileName("backup.zip"))
        assertEquals("NaraBox-backup-20261230_120000.zip", DebugBackupReceiver.validateFileName("  NaraBox-backup-20261230_120000.zip  "))
        assertEquals("a.b_c-1.zip", DebugBackupReceiver.validateFileName("a.b_c-1.zip"))

        for (bad in listOf(
            null,
            "",
            "   ",
            ".hidden.zip",
            "../evil.zip",
            "sub/backup.zip",
            "sub\\backup.zip",
            "/sdcard/backup.zip",
            "backup..zip",
            "backup.tar.gz",
            "backup.ZIP",
            "backup name.zip",
            "a".repeat(130) + ".zip",
        )) {
            assertNull("Expected '$bad' to be rejected", DebugBackupReceiver.validateFileName(bad))
        }
    }

    @Test
    fun `parseRestoreMode defaults to MERGE and rejects unknown values`() {
        assertEquals(BackupRestoreMode.MERGE, DebugBackupReceiver.parseRestoreMode(null))
        assertEquals(BackupRestoreMode.MERGE, DebugBackupReceiver.parseRestoreMode(""))
        assertEquals(BackupRestoreMode.MERGE, DebugBackupReceiver.parseRestoreMode("merge"))
        assertEquals(BackupRestoreMode.MERGE, DebugBackupReceiver.parseRestoreMode(" MERGE "))
        assertEquals(BackupRestoreMode.REPLACE, DebugBackupReceiver.parseRestoreMode("replace"))
        assertEquals(BackupRestoreMode.REPLACE, DebugBackupReceiver.parseRestoreMode("Replace"))

        assertNull(DebugBackupReceiver.parseRestoreMode("overwrite"))
        assertNull(DebugBackupReceiver.parseRestoreMode("drop"))
    }
}
