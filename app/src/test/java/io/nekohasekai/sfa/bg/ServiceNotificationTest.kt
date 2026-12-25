package io.nekohasekai.sfa.bg

import org.junit.Assert.assertEquals
import org.junit.Test

class ServiceNotificationTest {
    @Test
    fun `formatSpeedText formats uplink and downlink values consistently`() {
        val formatted = ServiceNotification.formatSpeedText(
            uplink = 1024L,
            downlink = 2048L,
            formatter = { "${it}B" },
        )
        assertEquals("1024B/s ↑\t2048B/s ↓", formatted)
    }
}
