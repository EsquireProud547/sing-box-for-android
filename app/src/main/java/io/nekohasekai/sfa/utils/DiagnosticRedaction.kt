package io.nekohasekai.sfa.utils

import android.util.Log
import io.nekohasekai.sfa.BuildConfig

/**
 * Redacts sensitive tokens, subscription URLs, credentials, private keys, and private storage paths
 * before surfacing diagnostic messages to UI alerts, Logcat, or exported debug bundles.
 */
object DiagnosticRedaction {
    private const val PATH_PLACEHOLDER = "<path>"
    private const val MAX_LINE_LENGTH = 1024
    private const val MAX_CAUSE_DEPTH = 6
    private const val MAX_DEBUG_STACK_FRAMES = 12

    private val privatePathRegex = Regex("""(?:/data|/storage|/sdcard|/mnt)(?:/[^\s"',;)\]}>]*)+""")
    private val urlRegex = Regex("""(?i)\b[a-z][a-z0-9+.-]*://[^\s"'<>]+""")
    private val ruleBodyRegex = Regex("""(?i)(\brules\[\d+\])\s+\[.*?\]\s+(?=error:)""")
    private val secretKvRegex = Regex(
        """(?i)(\b(?:[a-z0-9_-]*[-_])?(?:password|passwd|pass|token|secret|psk|short[-_]?id|auth[-_]?str|cookie|set[-_]?cookie|private[-_]?key|pre[-_]?shared[-_]?key|api[-_]?key|auth(?:[-_]?key)?|uuid|authorization|age[-_]?secret[-_]?key|privatekey|presharedkey|apikey|authkey|clientsecret|accesstoken|refreshtoken)["']?\s*[:=]\s*)(?:"[^"]*"|'[^']*'|(?:Bearer\s+|Basic\s+)?[^\s,;}]+)""",
    )
    private val pemPrivateKeyRegex = Regex(
        """-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----""",
    )
    private val literalKeyRegex = Regex(
        """AGE-SECRET-KEY-[A-Z0-9]+|tskey-[A-Za-z0-9_-]+|gh[pousr]_[A-Za-z0-9_]+|github_pat_[A-Za-z0-9_]+|\beyJ[A-Za-z0-9_-]{8,}\.eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\b""",
    )
    private val selinuxNoiseLineRegex = Regex("""(?i)^\s*Loaded file context from:.*$""")

    fun redact(text: String): String {
        if (text.isEmpty()) return text
        val summary = ruleBodyRegex.replace(text) { it.groupValues[1] + " " }
        val withoutPem = pemPrivateKeyRegex.replace(summary, "<redacted-private-key>")
        val withoutUrls = urlRegex.replace(withoutPem, "<url>")
        val withoutSecrets = secretKvRegex.replace(withoutUrls) { it.groupValues[1] + "<redacted>" }
        val withoutKeys = literalKeyRegex.replace(withoutSecrets, "<redacted>")
        return privatePathRegex.replace(withoutKeys) { match ->
            val basename = match.value.trimEnd('/').substringAfterLast('/')
            if (basename.isEmpty()) PATH_PLACEHOLDER else "$PATH_PLACEHOLDER/$basename"
        }
    }

    /** Strips noisy SELinux launcher lines and redacts sensitive fields from stderr/log output. */
    fun sanitizeRootOutput(text: String): String {
        if (text.isBlank()) return ""
        val cleaned = text.lineSequence()
            .filterNot { selinuxNoiseLineRegex.matches(it) }
            .joinToString("\n")
            .trim()
        return redact(cleaned)
    }

    /**
     * Builds a concise, redacted message from a Throwable chain without dumping embedded profile
     * JSON payloads or raw credentials.
     */
    fun formatThrowable(error: Throwable): String {
        val fallback = error.javaClass.simpleName.ifBlank { error.javaClass.name }
        val messages = generateSequence(error) { it.cause }
            .take(MAX_CAUSE_DEPTH)
            .mapNotNull { cause ->
                cause.message?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim()
            }
            .map { line ->
                val detail = line.substringBefore('{').trimEnd().ifEmpty { fallback }
                redact(detail).take(MAX_LINE_LENGTH)
            }
            .distinct()
            .toList()
        return messages.joinToString("\n").ifBlank { fallback }
    }

    /**
     * Logs an error safely: always redacts message/URLs/keys, omits raw Throwable stack traces in
     * Release builds (recording exception/cause type names instead), and caps debug stack frames.
     */
    fun logError(tag: String, contextMessage: String, error: Throwable? = null) {
        val redactedCtx = redact(contextMessage)
        if (error == null) {
            Log.e(tag, redactedCtx)
            return
        }
        val detail = formatThrowable(error)
        val typeInfo = buildString {
            append(error.javaClass.simpleName.ifBlank { error.javaClass.name })
            error.cause?.let { cause ->
                append(" | cause=").append(cause.javaClass.simpleName.ifBlank { cause.javaClass.name })
            }
        }
        val line = "$redactedCtx: $detail | type=$typeInfo"
        if (BuildConfig.DEBUG) {
            val frames = error.stackTrace.take(MAX_DEBUG_STACK_FRAMES).joinToString("\n  at ")
            if (frames.isNotEmpty()) {
                Log.e(tag, "$line\n  at $frames")
            } else {
                Log.e(tag, line)
            }
        } else {
            Log.e(tag, line)
        }
    }
}
