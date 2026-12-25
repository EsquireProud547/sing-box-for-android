package io.nekohasekai.sfa.bg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RootPackageResolverTest {
    @Test
    fun `parsePackageListOutput extracts package userId and uid`() {
        val parsed = RootPackageResolver.parsePackageListOutput(
            listOf(
                "package:com.example.app uid:10123",
                "package:com.example.app uid:1010123",
                "package:com.dual app uid:2000105",
                "garbage line",
            ),
        )
        assertEquals(3, parsed.size)
        assertEquals(0, parsed[0].userId)
        assertEquals(10, parsed[1].userId)
        assertEquals(20, parsed[2].userId)
        assertEquals("com.example.app", parsed[1].packageName)
    }

    @Test
    fun `parsePackageListOutput splits comma separated multi-user uids`() {
        val parsed = RootPackageResolver.parsePackageListOutput(
            listOf(
                "package:com.tencent.mm uid:10234,1010234,99910234",
                "package:com.tencent.mm uid:10234",
                "package:com.work.only uid:1010555",
            ),
        )
        assertEquals(4, parsed.size)
        assertEquals(
            listOf(
                MultiUserPackageEntry("com.tencent.mm", 0, 10234),
                MultiUserPackageEntry("com.tencent.mm", 10, 1010234),
                MultiUserPackageEntry("com.tencent.mm", 999, 99910234),
                MultiUserPackageEntry("com.work.only", 10, 1010555),
            ),
            parsed,
        )
        val (uids, missing) = RootPackageResolver.mapSpecsToUids(
            parsed,
            setOf("com.tencent.mm", "com.tencent.mm#999", "com.work.only#10"),
        )
        assertEquals(listOf(10234, 1010555, 99910234), uids)
        assertTrue(missing.isEmpty())
    }

    @Test
    fun `mapSpecsToUids reports missing packages and user variants instead of dropping silently`() {
        val entries = listOf(
            MultiUserPackageEntry("com.a", 0, 10001),
            MultiUserPackageEntry("com.a", 10, 101001),
        )
        val (okUids, okMissing) = RootPackageResolver.mapSpecsToUids(entries, setOf("com.a", "com.a#10"))
        assertEquals(listOf(10001, 101001), okUids)
        assertTrue(okMissing.isEmpty())

        val (uids, missing) = RootPackageResolver.mapSpecsToUids(entries, setOf("com.a", "com.gone", "com.a#99"))
        assertEquals(listOf(10001), uids)
        assertEquals(listOf("com.a#99", "com.gone"), missing)
    }
}
