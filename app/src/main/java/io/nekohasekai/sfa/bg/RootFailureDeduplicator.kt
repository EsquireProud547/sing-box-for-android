package io.nekohasekai.sfa.bg

import io.nekohasekai.sfa.utils.DiagnosticRedaction

/**
 * Deduplicates Root TUN startup/runtime failure alerts per service session and message fingerprint
 * so a single failed start attempt cannot trigger duplicate error dialogs from both synchronous
 * error handling and async catch/watcher paths.
 */
internal class RootFailureDeduplicator {
    private val lock = Any()
    private var lastReportedSessionId: Long = -1L
    private var lastReportedFingerprint: String = ""
    private var lastReportedAtMs: Long = 0L

    /**
     * Returns true if this failure should be surfaced to the user, or false if it duplicates an
     * alert already emitted for the same [sessionId] (or an identical fingerprint within [windowMs]).
     */
    fun shouldDeliver(
        sessionId: Long,
        rawMessage: String?,
        nowMs: Long = System.currentTimeMillis(),
        windowMs: Long = 5_000L,
    ): Boolean {
        val fingerprint = DiagnosticRedaction.redact(rawMessage.orEmpty()).trim()
        synchronized(lock) {
            if (sessionId > 0L && sessionId == lastReportedSessionId) {
                return false
            }
            if (
                fingerprint.isNotEmpty() &&
                fingerprint == lastReportedFingerprint &&
                nowMs - lastReportedAtMs in 0L..windowMs
            ) {
                return false
            }
            lastReportedSessionId = sessionId
            lastReportedFingerprint = fingerprint
            lastReportedAtMs = nowMs
            return true
        }
    }

    fun resetSession(sessionId: Long) {
        synchronized(lock) {
            if (sessionId > 0L && sessionId != lastReportedSessionId) {
                lastReportedFingerprint = ""
                lastReportedAtMs = 0L
            }
        }
    }
}
