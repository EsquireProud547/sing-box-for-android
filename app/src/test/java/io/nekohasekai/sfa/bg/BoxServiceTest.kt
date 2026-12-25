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
    }
}
