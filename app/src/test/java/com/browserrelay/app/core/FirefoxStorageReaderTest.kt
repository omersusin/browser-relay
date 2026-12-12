package com.browserrelay.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FirefoxStorageReaderTest {

    @Test
    fun parsesEscapedUuidPref() {
        val prefs = """
            user_pref("browser.startup.page", 3);
            user_pref("extensions.webextensions.uuids", "{\"uBlock0@raymondhill.net\":\"d8d20b79-5c3e-4b1a-9f2d-1a2b3c4d5e6f\",\"addon@darkreader.org\":\"f01f750f-1111-2222-3333-444455556666\"}");
            user_pref("extensions.enabledScopes", 15);
        """.trimIndent()

        val map = FirefoxStorageReader.parseExtensionUuidMap(prefs)

        assertEquals(2, map.size)
        assertEquals(
            "d8d20b79-5c3e-4b1a-9f2d-1a2b3c4d5e6f",
            map["uBlock0@raymondhill.net"]
        )
        assertEquals(
            "f01f750f-1111-2222-3333-444455556666",
            map["addon@darkreader.org"]
        )
    }

    @Test
    fun returnsEmptyWhenPrefIsMissing() {
        assertTrue(FirefoxStorageReader.parseExtensionUuidMap("user_pref(\"a\", 1);").isEmpty())
    }

    @Test
    fun ignoresMalformedJsonInsteadOfCrashing() {
        val prefs = "user_pref(\"extensions.webextensions.uuids\", \"{bad json}\");"
        assertTrue(FirefoxStorageReader.parseExtensionUuidMap(prefs).isEmpty())
    }

    @Test
    fun handlesEmptyJsonObject() {
        val prefs = "user_pref(\"extensions.webextensions.uuids\", \"{}\");"
        assertTrue(FirefoxStorageReader.parseExtensionUuidMap(prefs).isEmpty())
    }
}
