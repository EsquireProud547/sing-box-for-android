package io.nekohasekai.sfa.bg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnPackagePolicyTest {
    @Test
    fun `exclude list is used when include is empty`() {
        val plan = VpnPackagePolicy.resolve(emptyList(), listOf("com.example.a", " com.example.a ", "com.example.b#0", ""))
        assertTrue(plan.allowed.isEmpty())
        assertEquals(listOf("com.example.a", "com.example.b"), plan.disallowed)
        assertTrue(plan.droppedDisallowed.isEmpty())
    }

    @Test
    fun `include list wins over exclude because Builder rejects mixing`() {
        val plan =
            VpnPackagePolicy.resolve(
                includePackage = listOf("com.example.include"),
                excludePackage = listOf("com.example.exclude"),
            )
        assertEquals(listOf("com.example.include"), plan.allowed)
        assertTrue(plan.disallowed.isEmpty())
        assertEquals(listOf("com.example.exclude"), plan.droppedDisallowed)
    }

    @Test
    fun `overlapping exclude entries are subtracted from include when allowed remains non-empty`() {
        val plan =
            VpnPackagePolicy.resolve(
                includePackage = listOf("com.example.a", "com.example.b"),
                excludePackage = listOf("com.example.b", "com.example.c"),
            )
        assertEquals(listOf("com.example.a"), plan.allowed)
        assertTrue(plan.disallowed.isEmpty())
        assertEquals(listOf("com.example.c"), plan.droppedDisallowed)

        // When subtracting exclude would empty allowed, preserve include to avoid inverting to global VPN.
        val fullOverlap =
            VpnPackagePolicy.resolve(
                includePackage = listOf("com.example.only"),
                excludePackage = listOf("com.example.only"),
            )
        assertEquals(listOf("com.example.only"), fullOverlap.allowed)
        assertEquals(listOf("com.example.only"), fullOverlap.droppedDisallowed)
    }

    @Test
    fun `blank entries are ignored`() {
        val plan = VpnPackagePolicy.resolve(listOf("", "  "), emptyList())
        assertTrue(plan.allowed.isEmpty())
        assertTrue(plan.disallowed.isEmpty())
        assertTrue(plan.droppedDisallowed.isEmpty())
    }

    @Test
    fun `secondary user specs are ignored in VPN mode while user 0 specs are retained`() {
        val plan = VpnPackagePolicy.resolve(
            includePackage = emptyList(),
            excludePackage = listOf("com.example.work#10", "com.example.dual#999", "com.example.main#0", "com.example.plain"),
        )
        assertTrue(plan.allowed.isEmpty())
        assertEquals(listOf("com.example.main", "com.example.plain"), plan.disallowed)

        // When running inside a secondary Android user (e.g. work profile user 10), retain
        // user 10 specs and drop user 0 / other-user specs.
        val workPlan = VpnPackagePolicy.resolve(
            includePackage = emptyList(),
            excludePackage = listOf("com.example.work#10", "com.example.dual#999", "com.example.main#0", "com.example.plain"),
            currentUserId = 10,
        )
        assertTrue(workPlan.allowed.isEmpty())
        assertEquals(listOf("com.example.work", "com.example.plain"), workPlan.disallowed)
    }

    @Test
    fun `malformed non-numeric user suffix is rejected instead of treated as current user`() {
        val plan = VpnPackagePolicy.resolve(
            includePackage = listOf("com.example.bad#abc", "com.example.good#0"),
            excludePackage = emptyList(),
            currentUserId = 0,
        )
        assertEquals(listOf("com.example.good"), plan.allowed)
    }
}
