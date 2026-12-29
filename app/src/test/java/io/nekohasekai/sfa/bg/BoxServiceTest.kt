package io.nekohasekai.sfa.bg

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BoxServiceTest {
    @Test
    fun `shouldSkipCompilation still compiles when non-default tuning is enabled even if disableAllOverrides is true`() {
        assertTrue(
            BoxService.shouldSkipCompilation(
                needEnsureTun = false,
                disableAllOverrides = true,
                overridesEmpty = false,
                hasNonDefaultTuning = false,
            ),
        )
        assertTrue(
            BoxService.shouldSkipCompilation(
                needEnsureTun = false,
                disableAllOverrides = false,
                overridesEmpty = true,
                hasNonDefaultTuning = false,
            ),
        )
        assertFalse(
            BoxService.shouldSkipCompilation(
                needEnsureTun = false,
                disableAllOverrides = true,
                overridesEmpty = true,
                hasNonDefaultTuning = true,
            ),
        )
        assertFalse(
            BoxService.shouldSkipCompilation(
                needEnsureTun = false,
                disableAllOverrides = false,
                overridesEmpty = false,
                hasNonDefaultTuning = false,
            ),
        )
        assertFalse(
            BoxService.shouldSkipCompilation(
                needEnsureTun = true,
                disableAllOverrides = true,
                overridesEmpty = true,
                hasNonDefaultTuning = false,
            ),
        )
        assertFalse(
            BoxService.shouldSkipCompilation(
                needEnsureTun = false,
                disableAllOverrides = true,
                overridesEmpty = true,
                hasNonDefaultTuning = false,
                needsLegacyStackMigration = true,
            ),
        )
    }

    @Test
    fun `hasLegacyGvisorStack detects gvisor or mixed TUN stack without matching unrelated configs`() {
        assertTrue(
            BoxService.hasLegacyGvisorStack(
                """{"inbounds":[{"type":"tun","tag":"tun-in","stack":"gvisor"}]}""",
            ),
        )
        assertTrue(
            BoxService.hasLegacyGvisorStack(
                """{"inbounds":[{"type":"tun","tag":"tun-in","stack":"mixed"}]}""",
            ),
        )
        assertFalse(
            BoxService.hasLegacyGvisorStack(
                """{"inbounds":[{"type":"tun","tag":"tun-in","stack":"system"},{"type":"mixed","listen_port":2080}]}""",
            ),
        )
        assertFalse(
            BoxService.hasLegacyGvisorStack(
                """{"inbounds":[{"type":"tun","tag":"tun-in"}]}""",
            ),
        )
        // Fast-path pre-check: profiles with "type": "mixed" but no "stack" key skip DOM parsing altogether.
        assertFalse(
            BoxService.hasLegacyGvisorStack(
                """not-valid-json-but-contains-mixed-and-gvisor-without-stack-key""",
            ),
        )
    }

    @Test
    fun `needsVpnTunNormalization detects legacy tun address fields, gso, and multi_queue`() {
        assertTrue(
            BoxService.needsVpnTunNormalization(
                """{"inbounds":[{"type":"tun","tag":"tun-in","inet4_address":"172.19.0.1/30"}]}""",
            ),
        )
        assertTrue(
            BoxService.needsVpnTunNormalization(
                """{"inbounds":[{"type":"tun","tag":"tun-in","address":["172.19.0.1/30"],"gso":true}]}""",
            ),
        )
        assertTrue(
            BoxService.needsVpnTunNormalization(
                """{"inbounds":[{"type":"tun","tag":"tun-in","address":["172.19.0.1/30"],"multi_queue":true}]}""",
            ),
        )
        assertFalse(
            BoxService.needsVpnTunNormalization(
                """{"inbounds":[{"type":"tun","tag":"tun-in","address":["172.19.0.1/30"],"multi_queue":false}]}""",
            ),
        )
    }
}
