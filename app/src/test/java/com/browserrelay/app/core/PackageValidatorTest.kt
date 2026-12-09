package com.browserrelay.app.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PackageValidatorTest {
    @Test fun acceptsNormalPackages() {
        assertTrue(PackageValidator.isValid("org.mozilla.firefox_beta"))
        assertTrue(PackageValidator.isValid("com.jhaiian.clint.gecko"))
        assertTrue(PackageValidator.isValid("org.barebrowser"))
    }

    @Test fun rejectsShellMetacharacters() {
        listOf(
            "org.mozilla.firefox;id",
            "org.mozilla.firefox|id",
            "org.mozilla.firefox`id`",
            "org.mozilla.firefox$(id)",
            "org.mozilla.firefox id",
            "org.mozilla.firefox\nid",
            "org.mozilla.firefox'id",
            "org.mozilla.firefox\"id"
        ).forEach { assertFalse("should reject: $it", PackageValidator.isValid(it)) }
    }

    @Test fun rejectsMalformedNames() {
        listOf("", "firefox", ".org.mozilla.firefox", "org.mozilla.firefox.", "1org.mozilla.firefox", "org..firefox")
            .forEach { assertFalse("should reject: $it", PackageValidator.isValid(it)) }
    }

    @Test fun shellQuoteEscapesSingleQuotes() {
        assertTrue(BrowserPaths.q("/data/data/org.mozilla.firefox/Profile 1") ==
            "'/data/data/org.mozilla.firefox/Profile 1'")
        assertTrue(BrowserPaths.q("a'b") == "'a'\\''b'")
    }
}
