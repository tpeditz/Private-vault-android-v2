package com.tpeditz.privatevault.v2.security

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SafeVaultLoggerTest {

    @Test
    fun sanitizeRedactsSensitiveTokensUrisEmailsAndQueries() {
        val raw = "Failed import for content://com.android.providers.downloads/doc/42 " +
            "from user@example.com with bearer eyJhbGciOiJIUzI1NiJ9.payload.sig " +
            "and password=MySecret123&token=abc https://example.com/api?apikey=secret123"

        val cleaned = SafeVaultLogger.sanitize(raw)

        assertFalse(cleaned.contains("com.android.providers.downloads"))
        assertFalse(cleaned.contains("user@example.com"))
        assertFalse(cleaned.contains("eyJhbGciOiJIUzI1NiJ9"))
        assertFalse(cleaned.contains("MySecret123"))
        assertFalse(cleaned.contains("secret123"))
        assertTrue(cleaned.contains("[REDACTED]"))
        assertTrue(cleaned.contains("[REDACTED_EMAIL]"))
        assertTrue(cleaned.contains("[REDACTED_URL]"))
    }
}
