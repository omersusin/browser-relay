package com.browserrelay.app.core

import com.browserrelay.app.model.BrowserType
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtensionMigratorTest {

    private fun extension(
        id: String,
        name: String,
        version: String = "1.0",
        engine: BrowserType = BrowserType.GECKO
    ) = ExtensionMigrator.Extension(
        id = id,
        name = name,
        version = version,
        engine = engine,
        packagePath = null,
        dataPaths = emptyList()
    )

    @Test
    fun matchesByExactIdEvenWhenNamesDiffer() {
        val source = listOf(extension("uBlock0@raymondhill.net", "uBlock Origin", "1.0"))
        val target = listOf(
            extension("uBlock0@raymondhill.net", "uBlock Origin (renamed)", "2.0", BrowserType.CHROMIUM)
        )

        val report = ExtensionMigrator.buildReport(
            BrowserType.GECKO, BrowserType.CHROMIUM, source, target
        )

        assertEquals(1, report.matched.size)
        val row = JSONObject(report.json).getJSONArray("source").getJSONObject(0)
        assertTrue(row.getBoolean("installedInTarget"))
        assertEquals("id", row.getString("matchedBy"))
        assertEquals("uBlock0@raymondhill.net", row.getString("targetId"))
    }

    @Test
    fun fallsBackToNameWhenIdsDiffer() {
        val source = listOf(extension("firefox-id", "Dark Reader", "4.9"))
        val target = listOf(extension("chromium-id", "dark  reader!", "4.8"))

        val report = ExtensionMigrator.buildReport(
            BrowserType.GECKO, BrowserType.CHROMIUM, source, target
        )

        assertEquals(1, report.matched.size)
        val row = JSONObject(report.json).getJSONArray("source").getJSONObject(0)
        assertTrue(row.getBoolean("installedInTarget"))
        assertEquals("name", row.getString("matchedBy"))
    }

    @Test
    fun installedExtensionDoesNotGetAStoreSearchLink() {
        val source = listOf(extension("id-1", "Already Here"))
        val target = listOf(extension("id-1", "Already Here", engine = BrowserType.CHROMIUM))

        val report = ExtensionMigrator.buildReport(
            BrowserType.GECKO, BrowserType.CHROMIUM, source, target
        )

        assertTrue(report.html.contains("installed — no store page"))
        assertFalse(report.html.contains("search target store</a>"))
    }

    @Test
    fun missingExtensionKeepsStoreSearchLink() {
        val source = listOf(extension("id-1", "Not Installed"))
        val target = listOf(extension("id-2", "Something Else", engine = BrowserType.CHROMIUM))

        val report = ExtensionMigrator.buildReport(
            BrowserType.GECKO, BrowserType.CHROMIUM, source, target
        )

        assertTrue(report.matched.isEmpty())
        val row = JSONObject(report.json).getJSONArray("source").getJSONObject(0)
        assertFalse(row.getBoolean("installedInTarget"))
        assertTrue(report.html.contains("search target store</a>"))
    }
}
