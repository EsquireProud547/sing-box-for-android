package io.nekohasekai.sfa.bg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamingRootProcessAndDedupTest {
    @Test
    fun `streaming command wraps script and extracts child pid`() {
        val cmd = StreamingRootCommand.create("nohup /bin/true & echo \$!", marker = "__pid__:")
        assertTrue(cmd.shellCommand.startsWith("sh -c "))
        assertTrue(cmd.shellCommand.contains("exec sh -c "))
        assertEquals(4242L, cmd.extractPidOrNull("__pid__:4242"))
        assertNull(cmd.extractPidOrNull("__pid__:0"))
        assertNull(cmd.extractPidOrNull("__pid__:-5"))
        assertNull(cmd.extractPidOrNull("regular output"))
    }

    @Test
    fun `lifetime cancel after publish terminates process once`() {
        val killed = mutableListOf<Long>()
        val lifetime = StreamingProcessLifetime { killed.add(it) }
        lifetime.publishProcessId(1001L)
        assertEquals(1001L, lifetime.currentPidOrNull())
        lifetime.cancel()
        lifetime.cancel()
        assertEquals(listOf(1001L), killed)
    }

    @Test
    fun `lifetime cancel before publish terminates upon publish`() {
        val killed = mutableListOf<Long>()
        val lifetime = StreamingProcessLifetime { killed.add(it) }
        lifetime.cancel()
        assertTrue(killed.isEmpty())
        lifetime.publishProcessId(2002L)
        assertEquals(listOf(2002L), killed)
    }

    @Test
    fun `deduplicator blocks duplicate alerts for same session and window`() {
        val dedup = RootFailureDeduplicator()
        assertTrue(dedup.shouldDeliver(sessionId = 1L, rawMessage = "err https://a.com", nowMs = 1_000L))
        // Same session blocked even with a different message
        assertFalse(dedup.shouldDeliver(sessionId = 1L, rawMessage = "other err", nowMs = 1_100L))
        // Different session with same redacted message within window blocked
        assertFalse(dedup.shouldDeliver(sessionId = 2L, rawMessage = "err https://b.com", nowMs = 2_000L))
        // After window expires, new session delivers
        assertTrue(dedup.shouldDeliver(sessionId = 3L, rawMessage = "err https://b.com", nowMs = 10_000L))
        // Resetting a new session allows delivery immediately
        dedup.resetSession(4L)
        assertTrue(dedup.shouldDeliver(sessionId = 4L, rawMessage = "err https://c.com", nowMs = 10_100L))
    }
}
