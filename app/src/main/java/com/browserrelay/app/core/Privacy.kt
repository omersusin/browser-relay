package com.browserrelay.app.core

/**
 * Redaction for files that leave the app's private storage.
 *
 * Trestle mirrors logs and reports to /sdcard/Download so a failed migration
 * can be diagnosed without root. Those files are world-readable, so URLs must
 * lose their query/fragment and credentials before they are copied. The
 * private copy keeps the full text for local debugging.
 */
object Privacy {

    private val URL_RE = Regex("""(?i)\bhttps?://[^\s"'<>]+""")

    /** Headers or query keys that commonly carry session/auth material. */
    private val SENSITIVE_KEY_RE = Regex(
        "(?i)\\b(sxsrf|sca_esv|ei|ved|usg|gclid|fbclid|token|access_token|" +
            "refresh_token|id_token|auth|authorization|key|api_key|apikey|secret|" +
            "password|passwd|session|sessionid|sid|sig|signature|code|email)=" +
            "([^&\\s\"'<>]+)"
    )

    fun redact(text: String): String {
        var out = URL_RE.replace(text) { match ->
            reduceUrl(match.value)
        }
        out = SENSITIVE_KEY_RE.replace(out) { match ->
            "${match.groupValues[1]}=[redacted]"
        }
        return out
    }

    /**
     * Keep only the scheme and host. Paths on mobile sites often contain
     * account indexes or signed tokens (for example Gmail's /mail/u/...).
     */
    internal fun reduceUrl(url: String): String {
        val schemeEnd = url.indexOf("://")
        if (schemeEnd <= 0) return "[url]"
        val scheme = url.substring(0, schemeEnd)
        val rest = url.substring(schemeEnd + 3)
        val authority = rest.substringBefore('/')
            .substringBefore('?')
            .substringBefore('#')
            .substringAfterLast('@')
        if (authority.isBlank()) return "$scheme://[redacted]"
        return "$scheme://$authority/[redacted]"
    }
}
