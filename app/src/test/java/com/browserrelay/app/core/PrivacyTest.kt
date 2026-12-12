package com.browserrelay.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivacyTest {

    @Test
    fun stripsQueryAndPathFromUrls() {
        val input = "Open https://www.google.com/search?q=secret&sxsrf=abc123 now"
        val out = Privacy.redact(input)
        assertEquals("Open https://www.google.com/[redacted] now", out)
    }

    @Test
    fun stripsCredentials() {
        val out = Privacy.reduceUrl("https://user:pass@example.com/private?token=1")
        assertEquals("https://example.com/[redacted]", out)
    }

    @Test
    fun masksSensitiveParametersOutsideUrls() {
        val out = Privacy.redact("token=abc123 sxsrf=xyz sca_esv=1 keep=this")
        assertFalse(out.contains("abc123"))
        assertFalse(out.contains("xyz"))
        assertTrue(out.contains("keep=this"))
    }

    @Test
    fun leavesPlainTextAlone() {
        assertEquals("Copied places.sqlite", Privacy.redact("Copied places.sqlite"))
    }
}
