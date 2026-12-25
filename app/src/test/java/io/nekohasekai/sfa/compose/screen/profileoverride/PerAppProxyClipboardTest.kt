package io.nekohasekai.sfa.compose.screen.profileoverride

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PerAppProxyClipboardTest {
    @Test
    fun `parseClipboardPackageSpecs trims lines and skips blanks`() {
        val parsed = parseClipboardPackageSpecs("  com.whatsapp#10 \n\ncom.example.app\r\n  com.whatsapp#10  ")
        assertEquals(setOf("com.whatsapp#10", "com.example.app"), parsed)
        assertTrue(parseClipboardPackageSpecs("  \n \t ").isEmpty())
        assertTrue(parseClipboardPackageSpecs(null).isEmpty())
    }

    @Test
    fun `matchImportedPackageSpec distinguishes multi-user specs from user 0 bare packages`() {
        val imported = parseClipboardPackageSpecs("com.whatsapp#10\ncom.telegram.messenger")
        // Secondary user spec matches only user 10, not user 0.
        assertTrue(matchImportedPackageSpec("com.whatsapp#10", "com.whatsapp", 10, imported))
        assertFalse(matchImportedPackageSpec("com.whatsapp", "com.whatsapp", 0, imported))
        // Bare package matches user 0 only, not secondary user clones.
        assertTrue(matchImportedPackageSpec("com.telegram.messenger", "com.telegram.messenger", 0, imported))
        assertFalse(matchImportedPackageSpec("com.telegram.messenger#10", "com.telegram.messenger", 10, imported))
    }

    @Test
    fun `buildExportPackageSpecs preserves multi-user specs and deduplicates`() {
        val exported = buildExportPackageSpecs(
            selectedSpecs = listOf("com.whatsapp", "com.whatsapp#10", "com.example.app"),
            preservedSecondarySpecs = setOf("com.whatsapp#10", "com.work.app#11"),
        )
        assertEquals(
            listOf("com.whatsapp", "com.whatsapp#10", "com.example.app", "com.work.app#11"),
            exported,
        )
    }

    @Test
    fun `resolveImportedPreservedSecondarySpecs replaces secondary specs when clipboard has multi-user entries`() {
        val existing = setOf("com.old#10")
        assertEquals(
            setOf("com.new#11", "com.work#999"),
            resolveImportedPreservedSecondarySpecs(
                importedSpecs = setOf("com.plain", "com.new#11", "com.work#999"),
                existingPreserved = existing,
            ),
        )
        // Bare user-0 clipboard import in VPN mode keeps existing Root TUN secondary specs intact.
        assertEquals(
            existing,
            resolveImportedPreservedSecondarySpecs(
                importedSpecs = setOf("com.plain", "com.other"),
                existingPreserved = existing,
            ),
        )
    }
}
