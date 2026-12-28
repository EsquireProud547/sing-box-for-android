package io.nekohasekai.sfa.bg

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.TimeUnit

class UpdateProfileWorkScheduleTest {
    @Test
    fun `computeNextScheduleTime clamps zero lastUpdated and past timestamps to future lead time`() {
        val now = 1_700_000_000_000L

        // Newly created remote override with lastUpdated == 0 must not produce a 1970 epoch timestamp.
        val zeroOverride = UpdateProfileWork.computeNextScheduleTime(
            nowMs = now,
            profileSchedules = emptyList(),
            overrideLastUpdatedMs = listOf(0L),
        )
        assertEquals(now + UpdateProfileWork.MIN_SCHEDULE_LEAD_MS, zeroOverride)

        // Overdue profile/override in the past clamps to now + 1m rather than a past timestamp.
        val overdue = UpdateProfileWork.computeNextScheduleTime(
            nowMs = now,
            profileSchedules = listOf((now - TimeUnit.HOURS.toMillis(5)) to 60L),
            overrideLastUpdatedMs = listOf(now - TimeUnit.HOURS.toMillis(3)),
        )
        assertEquals(now + UpdateProfileWork.MIN_SCHEDULE_LEAD_MS, overdue)
    }

    @Test
    fun `computeNextScheduleTime selects earliest future schedule across profiles and overrides`() {
        val now = 1_700_000_000_000L
        val profileDue = now + TimeUnit.MINUTES.toMillis(45)
        val overrideLast = now - TimeUnit.MINUTES.toMillis(40) // due in 20m (60m interval)

        val next = UpdateProfileWork.computeNextScheduleTime(
            nowMs = now,
            profileSchedules = listOf((profileDue - TimeUnit.MINUTES.toMillis(60)) to 60L),
            overrideLastUpdatedMs = listOf(overrideLast),
        )
        assertEquals(overrideLast + TimeUnit.MINUTES.toMillis(60), next)
    }
}
