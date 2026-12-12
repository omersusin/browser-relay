package com.browserrelay.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GeckoMergeTest {

    @Test
    fun parsesValidManifestLines() {
        val manifest = """
            places	/data/local/tmp/browser_relay/x/places.sqlite.trestle-src	/data/data/org.mozilla.firefox/files/places.sqlite
            cookies	/data/local/tmp/browser_relay/x/cookies.sqlite.trestle-src	/data/data/org.mozilla.firefox/files/cookies.sqlite
        """.trimIndent()

        val pending = GeckoMerge.parseManifest(manifest)

        assertEquals(2, pending.size)
        assertEquals("places", pending[0].kind)
        assertTrue(pending[0].source.endsWith("places.sqlite.trestle-src"))
        assertEquals("cookies", pending[1].kind)
    }

    @Test
    fun ignoresUnknownKindsAndMalformedLines() {
        val manifest = """
            places	/data/x	/data/y
            evil	/data/x	/data/y
            places	relative/path	/data/y
            broken
        """.trimIndent()

        val pending = GeckoMerge.parseManifest(manifest)

        assertEquals(1, pending.size)
        assertEquals("places", pending[0].kind)
    }

    @Test
    fun ignoresEmptyManifest() {
        assertTrue(GeckoMerge.parseManifest("").isEmpty())
        assertTrue(GeckoMerge.parseManifest("\n\n").isEmpty())
    }

    @Test
    fun rejectsTraversalLikeTargets() {
        // The manifest is produced by our own script, but it is read back from
        // shared root storage; never accept a path that is not absolute.
        val pending = GeckoMerge.parseManifest("places\t../../etc/passwd\t/tmp/x")
        assertFalse(pending.isNotEmpty())
    }
}
