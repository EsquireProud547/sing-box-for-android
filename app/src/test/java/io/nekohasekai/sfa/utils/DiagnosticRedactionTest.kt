package io.nekohasekai.sfa.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticRedactionTest {
    @Test
    fun `redact masks URLs secrets keys and private paths`() {
        val raw = "Failed to fetch https://sub.example.com/link?token=abc123 " +
            "from /data/user/0/io.narabox.android/files/runtime-root.json " +
            "with password=\"s3cr3t\" uuid:11111111-2222-3333-4444-555555555555 " +
            "Authorization: Bearer xyz999 key=AGE-SECRET-KEY-1ABCDEFG tskey-auth-12345"
        val redacted = DiagnosticRedaction.redact(raw)

        assertFalse(redacted.contains("sub.example.com"))
        assertFalse(redacted.contains("s3cr3t"))
        assertFalse(redacted.contains("11111111-2222"))
        assertFalse(redacted.contains("xyz999"))
        assertFalse(redacted.contains("AGE-SECRET-KEY"))
        assertFalse(redacted.contains("tskey-auth-12345"))
        assertFalse(redacted.contains("/data/user/0"))
        assertTrue(redacted.contains("<url>"))
        assertTrue(redacted.contains("<path>/runtime-root.json"))
        assertTrue(redacted.contains("<redacted>"))
    }

    @Test
    fun `sanitizeRootOutput strips SELinux noise`() {
        val raw = "Loaded file context from: /plat_file_contexts\n" +
            "Loaded file context from: /vendor_file_contexts\n" +
            "ERROR: cannot open /data/local/tmp/secret.json"
        val sanitized = DiagnosticRedaction.sanitizeRootOutput(raw)
        assertEquals("ERROR: cannot open <path>/secret.json", sanitized)
    }

    @Test
    fun `formatThrowable strips embedded JSON and deduplicates`() {
        val root = IllegalStateException("parse failed at token=mysecret {\"inbounds\": []}\nextra line")
        val wrapped = RuntimeException("wrapper https://a.example/b", root)
        val formatted = DiagnosticRedaction.formatThrowable(wrapped)
        assertTrue(formatted.contains("wrapper <url>"))
        assertTrue(formatted.contains("parse failed at token=<redacted>"))
        assertFalse(formatted.contains("inbounds"))
        assertFalse(formatted.contains("mysecret"))
    }

    @Test
    fun `redact masks underscore camelCase proxy secrets PEM keys and JWTs`() {
        val raw = "obfs_password=myobfs access_token=tok_123 client_secret=\"cs_456\" " +
            "psk=wireguardpsk short_id=abcd1234 privateKey=priv999 " +
            "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.signatureVal123 " +
            "-----BEGIN PRIVATE KEY-----\nMIIEvQIBADANBgkqhkiG9w0BAQEFAASCBKcw\n-----END PRIVATE KEY-----"
        val redacted = DiagnosticRedaction.redact(raw)

        for (secret in listOf("myobfs", "tok_123", "cs_456", "wireguardpsk", "abcd1234", "priv999", "signatureVal123", "MIIEvQIBADAN")) {
            assertFalse("Secret '$secret' must be redacted: $redacted", redacted.contains(secret))
        }
        assertTrue(redacted.contains("<redacted-private-key>"))
        assertTrue(redacted.contains("<redacted>"))
    }
}
