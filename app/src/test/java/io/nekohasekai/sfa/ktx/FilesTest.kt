package io.nekohasekai.sfa.ktx

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission

class FilesTest {
    @Test
    fun `writeTextAtomically creates and overwrites target without leaving temporary files`() {
        val dir = Files.createTempDirectory("narabox-atomic-write").toFile()
        try {
            val target = File(dir, "nested/config.json")
            target.writeTextAtomically("""{"version":1}""")
            assertEquals("""{"version":1}""", target.readText())

            target.writeTextAtomically("""{"version":2}""")
            assertEquals("""{"version":2}""", target.readText())

            val leftovers = target.parentFile!!.listFiles()?.filter { it.name.endsWith(".tmp") }.orEmpty()
            assertTrue("No temporary files should remain after atomic write", leftovers.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `writeTextAtomically restricts permissions to owner when ownerOnly is true`() {
        val dir = Files.createTempDirectory("narabox-atomic-perm").toFile()
        try {
            val target = File(dir, "runtime-root.json")
            target.writeTextAtomically("""{"secret":true}""", ownerOnly = true)
            assertEquals("""{"secret":true}""", target.readText())

            val perms = Files.getPosixFilePermissions(target.toPath())
            assertEquals(
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                perms,
            )
        } finally {
            dir.deleteRecursively()
        }
    }
}
