package com.browserrelay.app.core

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.UUID

/**
 * Converts bookmarks and history between Chromium and Gecko on-device.
 *
 * SQLiteDatabase is used instead of the sqlite3 binary: most rooted phones do
 * not ship sqlite3, and making the whole migration depend on it is what made
 * the old Chromium transfer silently skip its database patching.
 */
internal object CrossEngineConverter {

    private const val CHROME_EPOCH_OFFSET = 11_644_473_600_000_000L
    private const val CHROME_EPOCH_MILLIS = 11_644_473_600_000L
    private const val UNIX_MICROSECOND_MIN = 100_000_000_000_000L
    private const val UNIX_MILLISECOND_MIN = 100_000_000_000L
    private const val CHROME_MICROSECOND_MIN = 10_000_000_000_000_000L
    private const val CHROME_MILLISECOND_MIN = 10_000_000_000_000L

    // ------------------------------------------------------------------
    //  Reading
    // ------------------------------------------------------------------

    fun readChromium(historyPath: String?, bookmarksRaw: String?): ChromiumData {
        val places = historyPath?.let { readChromiumHistory(it) } ?: emptyList()
        val bookmarks = bookmarksRaw?.let { parseChromiumBookmarks(it) } ?: emptyList()
        return ChromiumData(places, bookmarks)
    }

    private fun readChromiumHistory(path: String): List<SourcePlace> {
        val db = SQLiteDatabase.openDatabase(
            path, null,
            SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
        )
        try {
            val byId = LinkedHashMap<Long, SourcePlace>()
            db.rawQuery(
                "SELECT id,url,title,visit_count,last_visit_time,typed_count FROM urls",
                null
            ).use { c ->
                while (c.moveToNext()) {
                    val url = c.getString(1) ?: continue
                    if (!isImportableUrl(url)) continue
                    val last = chromeToUnixMicros(c.getLong(4))
                    byId[c.getLong(0)] = SourcePlace(
                        url = url,
                        title = c.getString(2) ?: "",
                        visitCount = c.getInt(3),
                        lastVisitMicros = last,
                        typed = c.getInt(5) > 0
                    )
                }
            }

            try {
                db.rawQuery("SELECT url,visit_time FROM visits", null).use { c ->
                    while (c.moveToNext()) {
                        val place = byId[c.getLong(0)] ?: continue
                        val time = chromeToUnixMicros(c.getLong(1))
                        if (time > 0) place.visits.add(time)
                    }
                }
            } catch (_: Exception) {
                // Older/corrupt databases may not have visits; last_visit_time
                // still gives a usable history entry.
            }

            for (place in byId.values) {
                if (place.visits.isEmpty() && place.lastVisitMicros > 0) {
                    place.visits.add(place.lastVisitMicros)
                }
            }
            return byId.values.toList()
        } finally {
            db.close()
        }
    }

    private fun parseChromiumBookmarks(raw: String): List<SourceBookmark> {
        val result = mutableListOf<SourceBookmark>()
        val root = try { JSONObject(raw) } catch (_: Exception) { return result }
        val roots = root.optJSONObject("roots") ?: return result

        fun walk(node: JSONObject, path: List<String>, depth: Int = 0) {
            if (depth > 64) return
            val type = node.optString("type")
            if (type == "url") {
                val url = node.optString("url", "")
                if (isImportableUrl(url)) {
                    result.add(
                        SourceBookmark(
                            title = node.optString("name", ""),
                            url = url,
                            path = path,
                            dateAddedMillis = chromeStringToMillis(node.optString("date_added"))
                        )
                    )
                }
                return
            }

            val name = node.optString("name", "").trim()
            val next = if (name.isEmpty()) path else path + name
            val children = node.optJSONArray("children") ?: return
            for (i in 0 until children.length()) {
                children.optJSONObject(i)?.let { walk(it, next, depth + 1) }
            }
        }

        val labels = listOf(
            "bookmark_bar" to "Bookmarks Bar",
            "other" to "Other Bookmarks",
            "synced" to "Mobile Bookmarks"
        )
        for ((key, label) in labels) {
            val node = roots.optJSONObject(key) ?: continue
            val children = node.optJSONArray("children") ?: continue
            for (i in 0 until children.length()) {
                children.optJSONObject(i)?.let { walk(it, listOf(label)) }
            }
        }
        return result
    }

    fun readGecko(placesPath: String): GeckoData {
        val db = SQLiteDatabase.openDatabase(placesPath, null, SQLiteDatabase.OPEN_READONLY)
        try {
            val placeCols = columns(db, "moz_places")
            if ("id" !in placeCols || "url" !in placeCols) {
                throw IllegalStateException(
                    "Not a Gecko places database (moz_places columns: " +
                        placeCols.sorted().joinToString(", ") + ")"
                )
            }

            val visitCols = columns(db, "moz_historyvisits")
            val androidPlaces = isAndroidPlaces(placeCols, visitCols)

            // Older Firefox forks and some Android builds do not have every
            // column used by desktop Places. Select only what exists instead
            // of failing the whole transfer with "no such column".
            //
            // Fenix (and every current Firefox for Android build) uses the
            // Application Services Places schema: visits are stored in
            // milliseconds, with last_visit_date_local / visit_count_local.
            // Desktop Firefox uses microseconds and a single visit_count.
            // Mixing the two is what made imported history appear in 1601 or
            // in the far future.
            val titleExpr = if ("title" in placeCols) "title" else "''"
            val visitCountExpr = when {
                "visit_count_local" in placeCols && "visit_count_remote" in placeCols ->
                    "COALESCE(visit_count_local,0)+COALESCE(visit_count_remote,0)"
                "visit_count_local" in placeCols ->
                    "COALESCE(visit_count_local,0)"
                "visit_count" in placeCols -> "visit_count"
                else -> "0"
            }
            val lastVisitExpr = when {
                "last_visit_date_local" in placeCols && "last_visit_date_remote" in placeCols ->
                    "MAX(COALESCE(last_visit_date_local,0),COALESCE(last_visit_date_remote,0))"
                "last_visit_date_local" in placeCols ->
                    "COALESCE(last_visit_date_local,0)"
                "last_visit_date" in placeCols -> "last_visit_date"
                else -> "NULL"
            }
            val typedExpr = if ("typed" in placeCols) "typed" else "0"

            val placesById = LinkedHashMap<Long, SourcePlace>()
            db.rawQuery(
                "SELECT id,url,$titleExpr,$visitCountExpr,$lastVisitExpr,$typedExpr " +
                    "FROM moz_places",
                null
            ).use { c ->
                while (c.moveToNext()) {
                    val url = c.getString(1) ?: continue
                    if (!isImportableUrl(url)) continue
                    placesById[c.getLong(0)] = SourcePlace(
                        url = url,
                        title = c.getString(2) ?: "",
                        visitCount = c.getInt(3),
                        lastVisitMicros = if (c.isNull(4)) 0L else
                            geckoRawToUnixMicros(c.getLong(4), androidPlaces),
                        typed = c.getInt(5) > 0
                    )
                }
            }

            if ("place_id" in visitCols) {
                val dateExpr = if ("visit_date" in visitCols) "visit_date" else "NULL"
                val typeExpr = if ("visit_type" in visitCols) "visit_type" else "0"
                try {
                    db.rawQuery(
                        "SELECT place_id,$dateExpr,$typeExpr FROM moz_historyvisits",
                        null
                    ).use { c ->
                        while (c.moveToNext()) {
                            val place = placesById[c.getLong(0)] ?: continue
                            val rawTime = if (c.isNull(1)) 0L else c.getLong(1)
                            val time = geckoRawToUnixMicros(rawTime, androidPlaces)
                            if (time > 0) place.visits.add(time)
                            if (c.getInt(2) == 2) place.typed = true
                        }
                    }
                } catch (_: Exception) {
                }
            }

            for (place in placesById.values) {
                if (place.visits.isEmpty() && place.lastVisitMicros > 0) {
                    place.visits.add(place.lastVisitMicros)
                }
            }

            return GeckoData(
                placesById.values.toList(),
                readGeckoBookmarks(db, placesById, androidPlaces)
            )
        } finally {
            db.close()
        }
    }

    private data class GeckoNode(
        val id: Long,
        val parent: Long,
        val type: Int,
        val title: String,
        val fk: Long?,
        val dateAdded: Long
    )

    private fun readGeckoBookmarks(
        db: SQLiteDatabase,
        placesById: Map<Long, SourcePlace>,
        androidPlaces: Boolean
    ): List<SourceBookmark> {
        val nodes = LinkedHashMap<Long, GeckoNode>()
        try {
            val cols = columns(db, "moz_bookmarks")
            if ("id" !in cols || "parent" !in cols || "type" !in cols) return emptyList()
            val titleExpr = if ("title" in cols) "title" else "''"
            val fkExpr = if ("fk" in cols) "fk" else "NULL"
            val dateExpr = if ("dateAdded" in cols) "dateAdded" else "0"
            db.rawQuery(
                "SELECT id,parent,type,$titleExpr,$fkExpr,$dateExpr " +
                    "FROM moz_bookmarks WHERE type IN (1,2)",
                null
            ).use { c ->
                while (c.moveToNext()) {
                    nodes[c.getLong(0)] = GeckoNode(
                        id = c.getLong(0),
                        parent = c.getLong(1),
                        type = c.getInt(2),
                        title = c.getString(3) ?: "",
                        fk = if (c.isNull(4)) null else c.getLong(4),
                        dateAdded = if (c.isNull(5)) 0L else c.getLong(5)
                    )
                }
            }
        } catch (_: Exception) {
            return emptyList()
        }

        fun rootOf(id: Long): Long {
            var cur = id
            var guard = 0
            while (guard++ < 256) {
                if (cur in 2L..6L) return cur
                val node = nodes[cur] ?: return 1L
                if (node.parent == 0L || node.parent == 1L) return 1L
                cur = node.parent
            }
            return 1L
        }

        fun folderPath(id: Long): List<String> {
            val parts = mutableListOf<String>()
            var cur = nodes[id]?.parent ?: 1L
            var guard = 0
            while (guard++ < 256 && cur != 0L && cur !in 1L..6L) {
                val node = nodes[cur] ?: break
                if (node.type == 2) parts.add(node.title)
                cur = node.parent
            }
            return parts.asReversed().toList()
        }

        fun rootLabel(root: Long): String = when (root) {
            3L -> "Bookmarks Bar"
            4L -> "Other Bookmarks"
            5L -> "Mobile Bookmarks"
            2L -> "Bookmarks Menu"
            else -> "Other Bookmarks"
        }

        val result = mutableListOf<SourceBookmark>()
        for (node in nodes.values) {
            if (node.type != 1) continue
            val root = rootOf(node.id)
            if (root == 6L) continue // tags are not real bookmarks
            val place = node.fk?.let { placesById[it] } ?: continue
            result.add(
                SourceBookmark(
                    title = node.title.ifBlank { place.title },
                    url = place.url,
                    path = listOf(rootLabel(root)) + folderPath(node.id),
                    dateAddedMillis = if (node.dateAdded > 0) {
                        geckoRawToUnixMillis(node.dateAdded, androidPlaces)
                    } else {
                        System.currentTimeMillis()
                    }
                )
            )
        }
        return result
    }

    // ------------------------------------------------------------------
    //  Writing: Chromium -> Gecko
    // ------------------------------------------------------------------

    fun importIntoGecko(placesPath: String, data: ChromiumData): ConversionResult {
        val db = try {
            SQLiteDatabase.openDatabase(placesPath, null, SQLiteDatabase.OPEN_READWRITE)
        } catch (e: Exception) {
            return ConversionResult(false, "Could not open target places.sqlite: ${e.message}")
        }

        try {
            val placeCols = columns(db, "moz_places")
            val bookmarkCols = columns(db, "moz_bookmarks")
            val visitCols = columns(db, "moz_historyvisits")
            if (placeCols.isEmpty() || bookmarkCols.isEmpty()) {
                return ConversionResult(
                    false,
                    "Target is not a Gecko places database. Open the target browser once, then retry."
                )
            }
            val androidPlaces = isAndroidPlaces(placeCols, visitCols)
            if (androidPlaces) {
                // A 2.2.4-and-earlier Chrome -> Firefox transfer wrote Unix
                // microseconds into Fenix's millisecond columns. Normalize
                // those rows before importing so a retry repairs the visible
                // dates instead of leaving them in the year 57000.
                repairGeckoTimestamps(db, placeCols, visitCols, bookmarkCols, androidPlaces)
            }

            var importedPlaces = 0
            var importedVisits = 0
            var importedBookmarks = 0

            db.beginTransaction()
            try {
                val placeIds = HashMap<String, Long>()
                for (place in data.places) {
                    val id = upsertGeckoPlace(db, placeCols, place, androidPlaces)
                    placeIds[place.url] = id
                    importedPlaces++
                    for (time in place.visits) {
                        if (insertGeckoVisit(db, visitCols, id, time, androidPlaces)) {
                            importedVisits++
                        }
                    }
                }

                val rootId = geckoRootId(db) ?: return ConversionResult(
                    false,
                    "Target places.sqlite has no bookmark roots. Open the target browser once, then retry."
                )

                for (bookmark in data.bookmarks) {
                    val label = bookmark.path.firstOrNull().orEmpty()
                    var parent = geckoRootForLabel(db, label) ?: rootId
                    for (folder in bookmark.path.drop(1)) {
                        parent = ensureGeckoFolder(
                            db, bookmarkCols, parent, folder,
                            bookmark.dateAddedMillis, androidPlaces
                        )
                    }
                    val placeId = placeIds[bookmark.url]
                        ?: upsertGeckoPlace(
                            db, placeCols,
                            SourcePlace(
                                bookmark.url, bookmark.title, 1, 0, false
                            ),
                            androidPlaces
                        ).also { placeIds[bookmark.url] = it }

                    if (insertGeckoBookmark(
                            db, bookmarkCols, parent, placeId, bookmark, androidPlaces
                        )
                    ) importedBookmarks++
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }

            try {
                db.execSQL("PRAGMA wal_checkpoint(TRUNCATE)")
            } catch (_: Exception) {
            }
            if (!sqliteQuickCheck(db)) {
                return ConversionResult(
                    false,
                    "Imported data failed the Firefox places integrity check. " +
                        "Restore the target backup and retry."
                )
            }

            return ConversionResult(
                true,
                "Imported $importedBookmarks bookmarks and $importedVisits history visits " +
                    "($importedPlaces URLs).",
                emptyList()
            )
        } catch (e: Exception) {
            return ConversionResult(false, "Gecko import failed: ${e.message}")
        } finally {
            db.close()
        }
    }

    private fun geckoRootId(db: SQLiteDatabase): Long? {
        for (guid in listOf("mobile______", "unfiled_____", "menu________")) {
            val id = queryLong(db, "SELECT id FROM moz_bookmarks WHERE guid=?", arrayOf(guid))
            if (id != null) return id
        }
        return queryLong(db, "SELECT id FROM moz_bookmarks WHERE parent=0 ORDER BY id LIMIT 1", null)
    }

    private fun geckoRootForLabel(db: SQLiteDatabase, label: String): Long? {
        val guid = when (label) {
            "Bookmarks Bar" -> "toolbar_____"
            "Other Bookmarks" -> "unfiled_____"
            "Mobile Bookmarks" -> "mobile______"
            "Bookmarks Menu" -> "menu________"
            else -> null
        } ?: return null
        return queryLong(db, "SELECT id FROM moz_bookmarks WHERE guid=?", arrayOf(guid))
    }

    private fun upsertGeckoPlace(
        db: SQLiteDatabase,
        cols: Set<String>,
        place: SourcePlace,
        androidPlaces: Boolean
    ): Long {
        val existing = queryLong(db, "SELECT id FROM moz_places WHERE url=?", arrayOf(place.url))
        val lastVisit = when {
            place.lastVisitMicros > 0 -> place.lastVisitMicros
            place.visits.isNotEmpty() -> place.visits.maxOrNull() ?: 0L
            else -> 0L
        }
        val visitCount = maxOf(place.visitCount, place.visits.size)
        val rawLastVisit = geckoUnixMicrosToRaw(lastVisit, androidPlaces)

        if (existing != null) {
            val update = ContentValues()
            if (place.title.isNotBlank() && "title" in cols) update.put("title", place.title)
            if (place.typed && "typed" in cols) update.put("typed", 1)
            if (update.size() > 0) {
                db.update("moz_places", update, "id=?", arrayOf(existing.toString()))
            }
            if (androidPlaces) {
                if ("visit_count_local" in cols) {
                    db.execSQL(
                        "UPDATE moz_places SET visit_count_local=" +
                            "MAX(COALESCE(visit_count_local,0),?) WHERE id=?",
                        arrayOf<Any>(visitCount, existing)
                    )
                }
                if ("last_visit_date_local" in cols && rawLastVisit > 0) {
                    db.execSQL(
                        "UPDATE moz_places SET last_visit_date_local=" +
                            "MAX(COALESCE(last_visit_date_local,0),?) WHERE id=?",
                        arrayOf<Any>(rawLastVisit, existing)
                    )
                }
            } else {
                if ("visit_count" in cols) {
                    db.execSQL(
                        "UPDATE moz_places SET visit_count=" +
                            "MAX(COALESCE(visit_count,0),?) WHERE id=?",
                        arrayOf<Any>(visitCount, existing)
                    )
                }
                if ("last_visit_date" in cols && rawLastVisit > 0) {
                    db.execSQL(
                        "UPDATE moz_places SET last_visit_date=" +
                            "MAX(COALESCE(last_visit_date,0),?) WHERE id=?",
                        arrayOf<Any>(rawLastVisit, existing)
                    )
                }
            }
            if ("url_hash" in cols) {
                db.execSQL(
                    "UPDATE moz_places SET url_hash=? WHERE id=?",
                    arrayOf<Any>(geckoUrlHash(place.url), existing)
                )
            }
            return existing
        }

        val values = ContentValues()
        values.put("url", place.url)
        if ("title" in cols) values.put("title", place.title)
        if ("rev_host" in cols) values.put("rev_host", revHost(place.url))
        if (androidPlaces) {
            if ("visit_count_local" in cols) values.put("visit_count_local", visitCount)
            if ("last_visit_date_local" in cols && rawLastVisit > 0) {
                values.put("last_visit_date_local", rawLastVisit)
            }
        } else {
            if ("visit_count" in cols) values.put("visit_count", visitCount)
            if ("last_visit_date" in cols && rawLastVisit > 0) {
                values.put("last_visit_date", rawLastVisit)
            }
        }
        if ("hidden" in cols) values.put("hidden", 0)
        if ("typed" in cols) values.put("typed", if (place.typed) 1 else 0)
        if ("frecency" in cols) values.put("frecency", -1)
        if ("guid" in cols) values.put("guid", geckoGuid())
        if ("url_hash" in cols) values.put("url_hash", geckoUrlHash(place.url))
        return db.insertOrThrow("moz_places", null, values)
    }

    private fun insertGeckoVisit(
        db: SQLiteDatabase,
        cols: Set<String>,
        placeId: Long,
        time: Long,
        androidPlaces: Boolean
    ): Boolean {
        if (cols.isEmpty()) return false
        val rawTime = geckoUnixMicrosToRaw(time, androidPlaces)
        if (rawTime <= 0) return false
        val exists = queryLong(
            db,
            "SELECT 1 FROM moz_historyvisits WHERE place_id=? AND visit_date=? LIMIT 1",
            arrayOf(placeId.toString(), rawTime.toString())
        )
        if (exists != null) return false

        val values = ContentValues()
        values.put("place_id", placeId)
        values.put("visit_date", rawTime)
        if ("visit_type" in cols) values.put("visit_type", 1)
        if (androidPlaces) {
            // Application Services marks local visits with is_local=1. The
            // column is NOT NULL with no default, so leaving it to
            // fillRequired() would mark every imported visit as remote.
            if ("is_local" in cols) values.put("is_local", 1)
        } else {
            if ("session" in cols) values.put("session", 0)
            if ("source" in cols) values.put("source", 0)
        }
        fillRequired(db, "moz_historyvisits", values)
        return try {
            db.insertOrThrow("moz_historyvisits", null, values)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun ensureGeckoFolder(
        db: SQLiteDatabase,
        cols: Set<String>,
        parent: Long,
        name: String,
        dateAddedMillis: Long,
        androidPlaces: Boolean
    ): Long {
        val existing = queryLong(
            db,
            "SELECT id FROM moz_bookmarks WHERE parent=? AND type=2 AND title=? LIMIT 1",
            arrayOf(parent.toString(), name)
        )
        if (existing != null) return existing

        val position = queryLong(
            db,
            "SELECT COALESCE(MAX(position), -1) + 1 FROM moz_bookmarks WHERE parent=?",
            arrayOf(parent.toString())
        ) ?: 0L
        val nowMillis = System.currentTimeMillis()
        val added = geckoUnixMillisToRaw(
            if (dateAddedMillis > 0) dateAddedMillis else nowMillis,
            androidPlaces
        )
        val modified = geckoUnixMillisToRaw(nowMillis, androidPlaces)

        val values = ContentValues()
        values.put("type", 2)
        values.put("parent", parent)
        values.put("position", position)
        values.put("title", name)
        if ("dateAdded" in cols) values.put("dateAdded", added)
        if ("lastModified" in cols) values.put("lastModified", modified)
        if ("guid" in cols) values.put("guid", geckoGuid())
        fillRequired(db, "moz_bookmarks", values)
        return db.insertOrThrow("moz_bookmarks", null, values)
    }

    private fun insertGeckoBookmark(
        db: SQLiteDatabase,
        cols: Set<String>,
        parent: Long,
        placeId: Long,
        bookmark: SourceBookmark,
        androidPlaces: Boolean
    ): Boolean {
        val duplicate = queryLong(
            db,
            "SELECT b.id FROM moz_bookmarks b JOIN moz_places p ON b.fk=p.id " +
                "WHERE b.type=1 AND b.parent=? AND p.url=? LIMIT 1",
            arrayOf(parent.toString(), bookmark.url)
        )
        if (duplicate != null) return false

        val position = queryLong(
            db,
            "SELECT COALESCE(MAX(position), -1) + 1 FROM moz_bookmarks WHERE parent=?",
            arrayOf(parent.toString())
        ) ?: 0L
        val nowMillis = System.currentTimeMillis()
        val added = geckoUnixMillisToRaw(
            if (bookmark.dateAddedMillis > 0) bookmark.dateAddedMillis else nowMillis,
            androidPlaces
        )
        val modified = geckoUnixMillisToRaw(nowMillis, androidPlaces)

        val values = ContentValues()
        values.put("type", 1)
        values.put("parent", parent)
        values.put("position", position)
        values.put("title", bookmark.title)
        values.put("fk", placeId)
        if ("dateAdded" in cols) values.put("dateAdded", added)
        if ("lastModified" in cols) values.put("lastModified", modified)
        if ("guid" in cols) values.put("guid", geckoGuid())
        fillRequired(db, "moz_bookmarks", values)
        return try {
            db.insertOrThrow("moz_bookmarks", null, values)
            true
        } catch (_: Exception) {
            false
        }
    }

    // ------------------------------------------------------------------
    //  Writing: Gecko -> Chromium
    // ------------------------------------------------------------------

    fun importIntoChromium(historyPath: String, data: GeckoData): ConversionResult {
        val db = try {
            SQLiteDatabase.openDatabase(
                historyPath, null,
                SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS
            )
        } catch (e: Exception) {
            return ConversionResult(false, "Could not open target History: ${e.message}")
        }

        try {
            if (columns(db, "urls").isEmpty()) {
                return ConversionResult(
                    false,
                    "Target is not a Chromium History database. Open the target browser once, then retry."
                )
            }

            var importedPlaces = 0
            var importedVisits = 0
            val urlCols = columns(db, "urls")
            val visitCols = columns(db, "visits")
            // 2.2.4-and-earlier Firefox -> Chrome transfers read Fenix's
            // millisecond visits as if they were microseconds, producing
            // Chrome rows dated 1601. Repair those rows on the next transfer.
            repairChromiumTimestamps(db, urlCols, visitCols)

            db.beginTransaction()
            try {
                for (place in data.places) {
                    val urlId = upsertChromiumUrl(db, urlCols, place)
                    importedPlaces++
                    for (time in place.visits) {
                        if (insertChromiumVisit(db, visitCols, urlId, time)) importedVisits++
                    }
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }

            try {
                db.execSQL("PRAGMA wal_checkpoint(TRUNCATE)")
            } catch (_: Exception) {
            }
            if (!sqliteQuickCheck(db)) {
                return ConversionResult(
                    false,
                    "Imported data failed the Chromium History integrity check. " +
                        "Restore the target backup and retry."
                )
            }

            return ConversionResult(
                true,
                "Imported $importedVisits history visits ($importedPlaces URLs).",
                emptyList()
            )
        } catch (e: Exception) {
            return ConversionResult(false, "Chromium import failed: ${e.message}")
        } finally {
            db.close()
        }
    }

    private fun upsertChromiumUrl(
        db: SQLiteDatabase,
        cols: Set<String>,
        place: SourcePlace
    ): Long {
        val last = unixToChromeMicros(
            if (place.lastVisitMicros > 0) place.lastVisitMicros
            else place.visits.maxOrNull() ?: 0L
        )
        val existing = queryLong(db, "SELECT id FROM urls WHERE url=?", arrayOf(place.url))

        if (existing != null) {
            val update = ContentValues()
            if (place.title.isNotBlank() && "title" in cols) update.put("title", place.title)
            if (place.typed && "typed_count" in cols) update.put("typed_count", 1)
            if (update.size() > 0) {
                db.update("urls", update, "id=?", arrayOf(existing.toString()))
            }
            if ("visit_count" in cols) {
                db.execSQL(
                    "UPDATE urls SET visit_count=MAX(COALESCE(visit_count,0),?) WHERE id=?",
                    arrayOf<Any>(maxOf(place.visitCount, place.visits.size), existing)
                )
            }
            if ("last_visit_time" in cols && last > 0) {
                db.execSQL(
                    "UPDATE urls SET last_visit_time=MAX(COALESCE(last_visit_time,0),?) WHERE id=?",
                    arrayOf<Any>(last, existing)
                )
            }
            return existing
        }

        val values = ContentValues()
        if ("url" in cols) values.put("url", place.url)
        if ("title" in cols) values.put("title", place.title)
        if ("visit_count" in cols) values.put("visit_count", maxOf(place.visitCount, place.visits.size))
        if ("typed_count" in cols) values.put("typed_count", if (place.typed) 1 else 0)
        if ("last_visit_time" in cols) values.put("last_visit_time", last)
        if ("hidden" in cols) values.put("hidden", 0)
        fillRequired(db, "urls", values)
        return db.insertOrThrow("urls", null, values)
    }

    private fun insertChromiumVisit(
        db: SQLiteDatabase,
        cols: Set<String>,
        urlId: Long,
        timeMicros: Long
    ): Boolean {
        if (cols.isEmpty()) return false
        val chromeTime = unixToChromeMicros(timeMicros)
        if (chromeTime <= 0) return false

        val exists = queryLong(
            db,
            "SELECT 1 FROM visits WHERE url=? AND visit_time=? LIMIT 1",
            arrayOf(urlId.toString(), chromeTime.toString())
        )
        if (exists != null) return false

        val values = ContentValues()
        if ("url" in cols) values.put("url", urlId)
        if ("visit_time" in cols) values.put("visit_time", chromeTime)
        if ("from_visit" in cols) values.put("from_visit", 0)
        if ("transition" in cols) values.put("transition", 0)
        if ("segment_id" in cols) values.put("segment_id", 0)
        if ("visit_duration" in cols) values.put("visit_duration", 0)
        if ("visit_source" in cols) values.put("visit_source", 0)
        fillRequired(db, "visits", values)
        return try {
            db.insertOrThrow("visits", null, values)
            true
        } catch (_: Exception) {
            false
        }
    }

    // ------------------------------------------------------------------
    //  Chromium Bookmarks JSON
    // ------------------------------------------------------------------

    data class BookmarkMergeResult(
        val json: String,
        val added: Int,
        val skipped: Int
    )

    fun mergeChromiumBookmarks(
        targetRaw: String?,
        bookmarks: List<SourceBookmark>
    ): BookmarkMergeResult {
        val root = try {
            if (targetRaw.isNullOrBlank()) JSONObject() else JSONObject(targetRaw)
        } catch (_: Exception) {
            JSONObject()
        }
        val roots = root.optJSONObject("roots") ?: JSONObject().also { root.put("roots", it) }
        repairChromiumBookmarkDates(root)

        val bar = ensureRoot(roots, "bookmark_bar", "Bookmarks bar", 1L)
        val other = ensureRoot(roots, "other", "Other bookmarks", 2L)
        val synced = ensureRoot(roots, "synced", "Mobile bookmarks", 3L)

        var nextId = maxOf(3L, maxChromiumId(root)) + 1
        val existingUrls = mutableSetOf<String>()
        collectChromiumUrls(root, existingUrls)
        var added = 0

        fun add(bookmark: SourceBookmark, parent: JSONObject) {
            if (!existingUrls.add(bookmark.url)) return
            val children = parent.optJSONArray("children")
                ?: JSONArray().also { parent.put("children", it) }
            children.put(chromiumUrlJson(bookmark, nextId++))
            added++
        }

        for (bookmark in bookmarks) {
            val label = bookmark.path.firstOrNull()
            val folders = bookmark.path.drop(1)
            var parent = when (label) {
                "Bookmarks Bar" -> bar
                "Mobile Bookmarks" -> synced
                else -> other
            }
            for (folder in folders) {
                parent = ensureChromiumFolder(parent, folder, nextId++)
            }
            add(bookmark, parent)
        }

        root.put("version", 1)
        root.remove("checksum")
        root.remove("checksum_sha256")
        return BookmarkMergeResult(
            root.toString(2),
            added,
            (bookmarks.size - added).coerceAtLeast(0)
        )
    }

    fun emptyChromiumBookmarks(): String {
        val root = JSONObject()
        root.put("version", 1)
        val roots = JSONObject()
        roots.put("bookmark_bar", chromiumFolderJson("Bookmarks bar", 1L, 0L))
        roots.put("other", chromiumFolderJson("Other bookmarks", 2L, 0L))
        roots.put("synced", chromiumFolderJson("Mobile bookmarks", 3L, 0L))
        root.put("roots", roots)
        return root.toString(2)
    }

    private fun ensureRoot(
        roots: JSONObject,
        key: String,
        name: String,
        id: Long
    ): JSONObject {
        var root = roots.optJSONObject(key)
        if (root == null) {
            root = chromiumFolderJson(name, id, 0L)
            roots.put(key, root)
        }
        if (root.optJSONArray("children") == null) root.put("children", JSONArray())
        return root
    }

    private fun ensureChromiumFolder(
        parent: JSONObject,
        name: String,
        id: Long
    ): JSONObject {
        val children = parent.optJSONArray("children")
            ?: JSONArray().also { parent.put("children", it) }
        for (i in 0 until children.length()) {
            val child = children.optJSONObject(i) ?: continue
            if (child.optString("type") == "folder" && child.optString("name") == name) {
                return child
            }
        }
        val folder = chromiumFolderJson(name, id, System.currentTimeMillis())
        children.put(folder)
        return folder
    }

    private fun chromiumFolderJson(name: String, id: Long, dateAddedMillis: Long): JSONObject =
        JSONObject().apply {
            put("children", JSONArray())
            put("date_added", chromeTimeString(dateAddedMillis))
            put("date_last_used", "0")
            put("date_modified", chromeTimeString(System.currentTimeMillis()))
            put("guid", UUID.randomUUID().toString())
            put("id", id.toString())
            put("name", name)
            put("type", "folder")
        }

    private fun chromiumUrlJson(bookmark: SourceBookmark, id: Long): JSONObject =
        JSONObject().apply {
            put("date_added", chromeTimeString(bookmark.dateAddedMillis))
            put("date_last_used", "0")
            put("guid", UUID.randomUUID().toString())
            put("id", id.toString())
            put("name", bookmark.title.ifBlank { bookmark.url })
            put("type", "url")
            put("url", bookmark.url)
        }

    private fun maxChromiumId(node: JSONObject): Long {
        var max = 0L
        fun walk(obj: JSONObject, depth: Int = 0) {
            if (depth > 64) return
            obj.optString("id").toLongOrNull()?.let { if (it > max) max = it }
            val children = obj.optJSONArray("children") ?: return
            for (i in 0 until children.length()) {
                children.optJSONObject(i)?.let { walk(it, depth + 1) }
            }
        }
        walk(node)
        return max
    }

    private fun collectChromiumUrls(node: JSONObject, out: MutableSet<String>, depth: Int = 0) {
        if (depth > 64) return
        if (node.optString("type") == "url") {
            node.optString("url").takeIf { it.isNotBlank() }?.let { out.add(it) }
        }
        val children = node.optJSONArray("children") ?: return
        for (i in 0 until children.length()) {
            children.optJSONObject(i)?.let { collectChromiumUrls(it, out, depth + 1) }
        }
    }

    // ------------------------------------------------------------------
    //  Small helpers
    // ------------------------------------------------------------------
    //  Cookies
    // ------------------------------------------------------------------

    fun readChromiumCookies(path: String): CookieReadResult {
        val db = SQLiteDatabase.openDatabase(
            path, null,
            SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
        )
        try {
            val cols = columns(db, "cookies")
            if ("host_key" !in cols || "name" !in cols) {
                return CookieReadResult(emptyList())
            }
            val cookies = mutableListOf<SourceCookie>()
            var encrypted = 0
            db.rawQuery("SELECT * FROM cookies", null).use { c ->
                val hostIdx = c.getColumnIndex("host_key")
                val nameIdx = c.getColumnIndex("name")
                val valueIdx = c.getColumnIndex("value")
                val encIdx = c.getColumnIndex("encrypted_value")
                val pathIdx = c.getColumnIndex("path")
                val expIdx = c.getColumnIndex("expires_utc")
                val secureIdx = c.getColumnIndex("is_secure")
                val httpIdx = c.getColumnIndex("is_httponly")
                val sameIdx = c.getColumnIndex("samesite")
                while (c.moveToNext()) {
                    val host = if (hostIdx >= 0) c.getString(hostIdx) else null
                    val name = if (nameIdx >= 0) c.getString(nameIdx) else null
                    if (host.isNullOrBlank() || name.isNullOrBlank()) continue
                    val plain = if (valueIdx >= 0) c.getString(valueIdx) else null
                    val enc = if (encIdx >= 0 && !c.isNull(encIdx)) c.getBlob(encIdx) else null
                    if (plain.isNullOrEmpty() && enc != null && enc.isNotEmpty()) {
                        // Android Chromium normally ships without an OSCrypt
                        // delegate, so this is rare. Never import ciphertext;
                        // it would be unreadable inside the other engine.
                        encrypted++
                        continue
                    }
                    val expiry = if (expIdx >= 0) c.getLong(expIdx) else 0L
                    cookies.add(
                        SourceCookie(
                            host = host,
                            name = name,
                            value = plain.orEmpty(),
                            path = if (pathIdx >= 0) c.getString(pathIdx) ?: "/" else "/",
                            expiryEpochSeconds = chromeCookieExpiryToUnix(expiry),
                            secure = secureIdx >= 0 && c.getInt(secureIdx) != 0,
                            httpOnly = httpIdx >= 0 && c.getInt(httpIdx) != 0,
                            sameSite = chromeSameSiteToGecko(
                                if (sameIdx >= 0) c.getInt(sameIdx) else -1
                            )
                        )
                    )
                }
            }
            return CookieReadResult(cookies, encrypted)
        } finally {
            db.close()
        }
    }

    fun readGeckoCookies(path: String): CookieReadResult {
        val db = SQLiteDatabase.openDatabase(
            path, null, SQLiteDatabase.OPEN_READONLY
        )
        try {
            val cols = columns(db, "moz_cookies")
            if ("host" !in cols || "name" !in cols) {
                return CookieReadResult(emptyList())
            }
            val cookies = mutableListOf<SourceCookie>()
            // Firefox switched moz_cookies.expiry from seconds to milliseconds
            // in schema 16. Reading the version avoids turning every imported
            // cookie into either a 1970 or a year-57000 cookie.
            val geckoSchema = try {
                db.version
            } catch (_: Exception) {
                0
            }
            db.rawQuery("SELECT * FROM moz_cookies", null).use { c ->
                val hostIdx = c.getColumnIndex("host")
                val nameIdx = c.getColumnIndex("name")
                val valueIdx = c.getColumnIndex("value")
                val pathIdx = c.getColumnIndex("path")
                val expIdx = c.getColumnIndex("expiry")
                val secureIdx = c.getColumnIndex("isSecure")
                val httpIdx = c.getColumnIndex("isHttpOnly")
                val sameIdx = c.getColumnIndex("sameSite")
                while (c.moveToNext()) {
                    val host = if (hostIdx >= 0) c.getString(hostIdx) else null
                    val name = if (nameIdx >= 0) c.getString(nameIdx) else null
                    if (host.isNullOrBlank() || name.isNullOrBlank()) continue
                    cookies.add(
                        SourceCookie(
                            host = host,
                            name = name,
                            value = if (valueIdx >= 0) c.getString(valueIdx).orEmpty() else "",
                            path = if (pathIdx >= 0) c.getString(pathIdx) ?: "/" else "/",
                            expiryEpochSeconds = if (expIdx >= 0) {
                                geckoCookieExpiryToUnix(c.getLong(expIdx), geckoSchema)
                            } else {
                                0L
                            },
                            secure = secureIdx >= 0 && c.getInt(secureIdx) != 0,
                            httpOnly = httpIdx >= 0 && c.getInt(httpIdx) != 0,
                            sameSite = if (sameIdx >= 0) c.getInt(sameIdx) else 256
                        )
                    )
                }
            }
            return CookieReadResult(cookies)
        } finally {
            db.close()
        }
    }

    fun importCookiesIntoGecko(
        cookiesPath: String,
        cookies: List<SourceCookie>
    ): CookieImportResult {
        val db = try {
            SQLiteDatabase.openDatabase(cookiesPath, null, SQLiteDatabase.OPEN_READWRITE)
        } catch (e: Exception) {
            return CookieImportResult(0, cookies.size,
                "Could not open the Firefox cookie database: ${e.message}")
        }
        try {
            val cols = columns(db, "moz_cookies")
            if ("host" !in cols || "name" !in cols || "value" !in cols) {
                return CookieImportResult(0, cookies.size,
                    "Target is not a Firefox cookie database.")
            }
            val nowMicros = System.currentTimeMillis() * 1000
            val nowSeconds = System.currentTimeMillis() / 1000
            val geckoSchema = try {
                db.version
            } catch (_: Exception) {
                0
            }
            var imported = 0
            var skipped = 0
            db.beginTransaction()
            try {
                for (cookie in cookies) {
                    if (!isUsableCookie(cookie, nowSeconds)) {
                        skipped++
                        continue
                    }
                    try {
                        db.delete(
                            "moz_cookies",
                            "host=? AND name=? AND path=?",
                            arrayOf(cookie.host, cookie.name, cookie.path)
                        )
                        val values = ContentValues()
                        values.put("host", cookie.host)
                        values.put("name", cookie.name)
                        values.put("value", cookie.value)
                        values.put("path", cookie.path)
                        // Chromium reports session cookies with expiry 0.
                        // Firefox does not persist session cookies from the
                        // DB, so give those a short persistent window instead
                        // of writing an instantly-expired row.
                        val expirySeconds = if (cookie.expiryEpochSeconds > 0) {
                            cookie.expiryEpochSeconds
                        } else {
                            nowSeconds + 30L * 24L * 60L * 60L
                        }
                        values.put("expiry", unixToGeckoExpiry(expirySeconds, geckoSchema))
                        values.put("isSecure", if (cookie.secure) 1 else 0)
                        values.put("isHttpOnly", if (cookie.httpOnly) 1 else 0)
                        values.put("sameSite", cookie.sameSite)
                        values.put("creationTime", nowMicros)
                        values.put("lastAccessed", nowMicros)
                        if ("updateTime" in cols) values.put("updateTime", nowMicros)
                        values.put("originAttributes", "")
                        if ("schemeMap" in cols) values.put("schemeMap", 0)
                        if ("rawSameSite" in cols) values.put("rawSameSite", cookie.sameSite)
                        if ("isPartitioned" in cols) values.put("isPartitioned", 0)
                        fillRequired(db, "moz_cookies", values)
                        db.insertOrThrow("moz_cookies", null, values)
                        imported++
                    } catch (_: Exception) {
                        skipped++
                    }
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            try {
                db.execSQL("PRAGMA wal_checkpoint(TRUNCATE)")
            } catch (_: Exception) {
            }
            val integrityNote = if (sqliteQuickCheck(db)) "" else
                " Warning: cookie database integrity check failed."
            return CookieImportResult(
                imported, skipped,
                "Imported $imported cookie(s) into Firefox" +
                    (if (skipped > 0) " ($skipped skipped)." else ".") + integrityNote
            )
        } finally {
            db.close()
        }
    }

    fun importCookiesIntoChromium(
        cookiesPath: String,
        cookies: List<SourceCookie>
    ): CookieImportResult {
        val db = try {
            SQLiteDatabase.openDatabase(
                cookiesPath, null,
                SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS
            )
        } catch (e: Exception) {
            return CookieImportResult(0, cookies.size,
                "Could not open the Chrome cookie database: ${e.message}")
        }
        try {
            val cols = columns(db, "cookies")
            if ("host_key" !in cols || "name" !in cols || "value" !in cols) {
                return CookieImportResult(0, cookies.size,
                    "Target is not a Chromium cookie database.")
            }
            val nowChrome = System.currentTimeMillis() * 1000 + CHROME_EPOCH_OFFSET
            val nowSeconds = System.currentTimeMillis() / 1000
            var imported = 0
            var skipped = 0
            db.beginTransaction()
            try {
                for (cookie in cookies) {
                    if (!isUsableCookie(cookie, nowSeconds)) {
                        skipped++
                        continue
                    }
                    try {
                        db.delete(
                            "cookies",
                            "host_key=? AND name=? AND path=?",
                            arrayOf(cookie.host, cookie.name, cookie.path)
                        )
                        val values = ContentValues()
                        values.put("host_key", cookie.host)
                        values.put("name", cookie.name)
                        // Android Chromium has no cookie crypto delegate, so a
                        // plaintext value with an empty encrypted_value is read
                        // back normally. Never copy ciphertext across engines.
                        values.put("value", cookie.value)
                        values.put("encrypted_value", ByteArray(0))
                        values.put("path", cookie.path)
                        // Firefox persists session cookies, while Chromium
                        // marks them as non-persistent and drops them on exit.
                        // Give imported session cookies the same 30-day window
                        // used in the opposite direction so a Google/site
                        // session does not disappear when Chrome is closed
                        // right after migration.
                        val expirySeconds = if (cookie.expiryEpochSeconds > 0) {
                            cookie.expiryEpochSeconds
                        } else {
                            nowSeconds + 30L * 24L * 60L * 60L
                        }
                        values.put(
                            "expires_utc",
                            expirySeconds * 1_000_000 + CHROME_EPOCH_OFFSET
                        )
                        values.put("is_secure", if (cookie.secure) 1 else 0)
                        values.put("is_httponly", if (cookie.httpOnly) 1 else 0)
                        values.put("creation_utc", nowChrome)
                        values.put("last_access_utc", nowChrome)
                        values.put("last_update_utc", nowChrome)
                        values.put("has_expires", 1)
                        values.put("is_persistent", 1)
                        values.put("priority", 1)
                        values.put("samesite", geckoSameSiteToChrome(cookie.sameSite))
                        values.put("source_scheme", if (cookie.secure) 2 else 1)
                        values.put("source_port", -1)
                        if ("top_frame_site_key" in cols) values.put("top_frame_site_key", "")
                        if ("has_cross_site_ancestor" in cols) values.put("has_cross_site_ancestor", 0)
                        fillRequired(db, "cookies", values)
                        db.insertOrThrow("cookies", null, values)
                        imported++
                    } catch (_: Exception) {
                        skipped++
                    }
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            try {
                db.execSQL("PRAGMA wal_checkpoint(TRUNCATE)")
            } catch (_: Exception) {
            }
            val integrityNote = if (sqliteQuickCheck(db)) "" else
                " Warning: cookie database integrity check failed."
            return CookieImportResult(
                imported, skipped,
                "Imported $imported cookie(s) into Chrome" +
                    (if (skipped > 0) " ($skipped skipped)." else ".") + integrityNote
            )
        } finally {
            db.close()
        }
    }

    private fun sqliteQuickCheck(db: SQLiteDatabase): Boolean = try {
        db.rawQuery("PRAGMA quick_check", null).use { c ->
            c.moveToFirst() && !c.isNull(0) && c.getString(0) == "ok"
        }
    } catch (_: Exception) {
        false
    }

    private fun isUsableCookie(cookie: SourceCookie, nowSeconds: Long): Boolean {
        if (cookie.host.isBlank() || cookie.name.isBlank()) return false
        if (cookie.host.any { it.isWhitespace() }) return false
        if (cookie.path.isBlank()) return false
        return cookie.expiryEpochSeconds <= 0 || cookie.expiryEpochSeconds > nowSeconds
    }

    /**
     * Google keeps its web sign-in in a small set of cookies. The Android
     * AccountManager entry is not copied, but these cookies are what make
     * google.com and YouTube open already signed in after a move. Counting
     * them lets the result screen tell the user what to verify instead of
     * silently claiming that every account was transferred.
     */
    fun googleAuthCookieCount(cookies: List<SourceCookie>): Int {
        val authNames = setOf(
            "SID", "HSID", "SSID", "APISID", "SAPISID", "LSID",
            "__Secure-1PSID", "__Secure-3PSID",
            "__Secure-1PAPISID", "__Secure-3PAPISID"
        )
        return cookies.count { cookie ->
            val host = cookie.host.trimStart('.').lowercase()
            val googleHost = host == "google.com" || host.endsWith(".google.com") ||
                host == "youtube.com" || host.endsWith(".youtube.com")
            googleHost && cookie.name in authNames
        }
    }

    private fun chromeCookieExpiryToUnix(value: Long): Long =
        if (value > 0) (value - CHROME_EPOCH_OFFSET) / 1_000_000 else 0L

    // Chromium DB values: -1 unspecified, 0 no_restriction, 1 lax,
    // 2 strict, 3 deprecated extended.
    // Gecko values: 0 None, 1 Lax, 2 Strict, 256 Unset.
    private fun chromeSameSiteToGecko(value: Int): Int = when (value) {
        0 -> 0 // no_restriction
        1 -> 1 // lax
        2 -> 2 // strict
        else -> 256 // unspecified
    }

    private fun geckoSameSiteToChrome(value: Int): Int = when (value) {
        0 -> 0 // no_restriction
        1 -> 1 // lax
        2 -> 2 // strict
        else -> -1 // unspecified
    }

    // ------------------------------------------------------------------

    private fun columns(db: SQLiteDatabase, table: String): Set<String> {
        val result = mutableSetOf<String>()
        try {
            db.rawQuery("PRAGMA table_info(`$table`)", null).use { c ->
                val idx = c.getColumnIndex("name")
                if (idx < 0) return result
                while (c.moveToNext()) result.add(c.getString(idx))
            }
        } catch (_: Exception) {
        }
        return result
    }

    private fun queryLong(
        db: SQLiteDatabase,
        sql: String,
        args: Array<String>?
    ): Long? = try {
        db.rawQuery(sql, args).use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null
        }
    } catch (_: Exception) {
        null
    }

    private fun fillRequired(
        db: SQLiteDatabase,
        table: String,
        values: ContentValues
    ) {
        try {
            db.rawQuery("PRAGMA table_info(`$table`)", null).use { c ->
                val nameIdx = c.getColumnIndex("name")
                val typeIdx = c.getColumnIndex("type")
                val notNullIdx = c.getColumnIndex("notnull")
                val defaultIdx = c.getColumnIndex("dflt_value")
                val pkIdx = c.getColumnIndex("pk")
                if (nameIdx < 0) return
                while (c.moveToNext()) {
                    val name = c.getString(nameIdx) ?: continue
                    if (values.containsKey(name)) continue
                    val notNull = notNullIdx >= 0 && c.getInt(notNullIdx) == 1
                    val hasDefault = defaultIdx >= 0 && !c.isNull(defaultIdx)
                    val isPk = pkIdx >= 0 && c.getInt(pkIdx) != 0
                    if (!notNull || hasDefault || isPk) continue
                    val type = if (typeIdx >= 0) c.getString(typeIdx).uppercase() else ""
                    if (type.contains("INT") || type.contains("REAL") ||
                        type.contains("NUM") || type.contains("BOOL")
                    ) {
                        values.put(name, 0)
                    } else {
                        values.put(name, "")
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun isImportableUrl(url: String): Boolean {
        val u = url.trim()
        if (u.isEmpty() || u.length > 8_192) return false
        if (u.any { it.isWhitespace() || it.isISOControl() }) return false
        return u.startsWith("http://", true) ||
            u.startsWith("https://", true) ||
            u.startsWith("ftp://", true)
    }

    private fun revHost(url: String): String = try {
        URI(url).host?.let { it.reversed() + "." } ?: "."
    } catch (_: Exception) {
        "."
    }

    private fun geckoGuid(): String =
        UUID.randomUUID().toString().replace("-", "").take(12)

    /**
     * Firefox's places URL hash (toolkit/components/places). It is not a
     * uniqueness constraint, but the address bar and duplicate checks look
     * rows up through url_hash; leaving it at zero makes imported places hard
     * to find.
     */
    private fun geckoUrlHash(url: String): Long {
        // Places hashes at most the first 1500 UTF-8 bytes of the spec and
        // only looks for a scheme colon inside the first 50 characters.
        val colon = url.take(50).indexOf(':')
        return if (colon > 0) {
            val prefixHash = mozillaHashString(url.substring(0, colon)) and 0xFFFFL
            val urlHash = mozillaHashString(url) and 0xFFFFFFFFL
            (prefixHash shl 32) + urlHash
        } else {
            mozillaHashString(url) and 0xFFFFFFFFL
        }
    }

    /**
     * mozilla::HashString / PlacesHashString: the golden-ratio mix runs over
     * the UTF-8 bytes (nsACString), not Kotlin's UTF-16 code units, and only
     * the first 1500 bytes are hashed.
     */
    private fun mozillaHashString(value: String): Long {
        val bytes = value.toByteArray(Charsets.UTF_8)
        val limit = minOf(bytes.size, 1500)
        var hash = 0L
        for (i in 0 until limit) {
            val byte = bytes[i].toLong() and 0xFFL
            val rotated = ((hash shl 5) or (hash ushr 27)) and 0xFFFFFFFFL
            hash = (0x9E3779B9L * (rotated xor byte)) and 0xFFFFFFFFL
        }
        return hash
    }

    /**
     * Firefox's cookies.sqlite schema 16 stores expiry in milliseconds since
     * the Unix epoch; older versions stored seconds. A magnitude check keeps
     * this correct even when user_version was lost or reset.
     */
    private fun geckoCookieExpiryToUnix(expiry: Long, schemaVersion: Int): Long {
        if (expiry <= 0) return 0
        return if (schemaVersion >= 16 || expiry > 100_000_000_000L) {
            expiry / 1000L
        } else {
            expiry
        }
    }

    private fun unixToGeckoExpiry(seconds: Long, schemaVersion: Int): Long {
        if (seconds <= 0) return 0
        return if (schemaVersion >= 16) seconds * 1000L else seconds
    }

    internal fun chromeToUnixMicros(value: Long): Long {
        if (value <= 0) return 0L
        return when {
            value >= CHROME_MICROSECOND_MIN -> {
                val unix = value - CHROME_EPOCH_OFFSET
                if (unix >= UNIX_MICROSECOND_MIN) unix
                else if (unix >= UNIX_MILLISECOND_MIN) unix * 1000L
                else unix
            }
            value >= UNIX_MICROSECOND_MIN -> value
            value >= CHROME_MILLISECOND_MIN -> value * 1000L - CHROME_EPOCH_OFFSET
            value >= UNIX_MILLISECOND_MIN -> value * 1000L
            value >= 10_000_000_000L -> value * 1_000_000L - CHROME_EPOCH_OFFSET
            value >= 100_000_000L -> value * 1_000_000L
            else -> 0L
        }
    }

    internal fun unixToChromeMicros(value: Long): Long {
        if (value <= 0) return 0L
        val micros = when {
            value >= UNIX_MICROSECOND_MIN -> value
            value >= UNIX_MILLISECOND_MIN -> value * 1000L
            value >= 100_000_000L -> value * 1_000_000L
            else -> value
        }
        return micros + CHROME_EPOCH_OFFSET
    }

    /**
     * Fenix and other current Firefox for Android builds use Application
     * Services Places, whose timestamps are milliseconds. Desktop Firefox
     * uses PRTime microseconds. The local/remote columns are the reliable
     * marker, so detect the layout instead of guessing from the package name.
     */
    private fun isAndroidPlaces(
        placeCols: Set<String>,
        visitCols: Set<String>
    ): Boolean =
        "last_visit_date_local" in placeCols ||
            "visit_count_local" in placeCols ||
            "is_local" in visitCols

    internal fun geckoRawToUnixMicros(value: Long, androidPlaces: Boolean): Long {
        if (value <= 0) return 0L
        return when {
            value >= CHROME_MICROSECOND_MIN -> {
                val unix = value - CHROME_EPOCH_OFFSET
                if (unix >= UNIX_MICROSECOND_MIN) unix
                else if (unix >= UNIX_MILLISECOND_MIN) unix * 1000L
                else unix
            }
            value >= UNIX_MICROSECOND_MIN -> value
            value >= CHROME_MILLISECOND_MIN -> value * 1000L - CHROME_EPOCH_OFFSET
            value >= UNIX_MILLISECOND_MIN -> value * 1000L
            value >= 10_000_000_000L ->
                if (androidPlaces) value * 1000L else value * 1_000_000L - CHROME_EPOCH_OFFSET
            value >= 100_000_000L ->
                if (androidPlaces) value * 1000L else value * 1_000_000L
            else -> if (androidPlaces) value * 1000L else value
        }
    }

    private fun geckoRawToUnixMillis(value: Long, androidPlaces: Boolean): Long =
        geckoRawToUnixMicros(value, androidPlaces) / 1000L

    private fun geckoUnixMicrosToRaw(value: Long, androidPlaces: Boolean): Long =
        if (value <= 0) 0L else if (androidPlaces) value / 1000L else value

    private fun geckoUnixMillisToRaw(value: Long, androidPlaces: Boolean): Long =
        if (value <= 0) 0L else if (androidPlaces) value else value * 1000L

    /**
     * Restored tabs are opened with VIEW intents, which makes the target
     * insert a brand-new history visit at migration time. Replace that visit
     * with the tab's original access time so the imported history keeps the
     * dates the user actually browsed. Only visits newer than [sinceMillis]
     * and belonging to one of [tabs] are touched.
     *
     * Returns the number of history rows repaired. The target browser must be
     * stopped; the caller copies the database out and back.
     */
    fun repairGeckoTabVisits(
        placesPath: String,
        tabs: List<TabVisit>,
        sinceMillis: Long
    ): Int {
        if (tabs.isEmpty() || sinceMillis <= 0) return 0
        val db = try {
            SQLiteDatabase.openDatabase(placesPath, null, SQLiteDatabase.OPEN_READWRITE)
        } catch (_: Exception) {
            return 0
        }
        try {
            val placeCols = columns(db, "moz_places")
            val visitCols = columns(db, "moz_historyvisits")
            if ("visit_date" !in visitCols || "place_id" !in visitCols) return 0
            val androidPlaces = isAndroidPlaces(placeCols, visitCols)
            val sinceRaw = geckoUnixMicrosToRaw(sinceMillis * 1000L, androidPlaces)
            if (sinceRaw <= 0) return 0

            val maxValid = System.currentTimeMillis() + 86_400_000L
            var repaired = 0
            db.beginTransaction()
            try {
                for (tab in tabs) {
                    if (tab.lastAccessMillis !in 946_684_800_000L..maxValid) continue
                    val placeId = queryLong(
                        db, "SELECT id FROM moz_places WHERE url=?",
                        arrayOf(tab.url)
                    ) ?: continue
                    val desired = geckoUnixMicrosToRaw(
                        tab.lastAccessMillis * 1000L, androidPlaces
                    )
                    if (desired <= 0) continue

                    val newRows = mutableListOf<Long>()
                    db.rawQuery(
                        "SELECT id FROM moz_historyvisits " +
                            "WHERE place_id=? AND visit_date>=? ORDER BY id",
                        arrayOf(placeId.toString(), sinceRaw.toString())
                    ).use { c ->
                        while (c.moveToNext()) newRows.add(c.getLong(0))
                    }
                    if (newRows.isEmpty()) continue

                    val existing = queryLong(
                        db,
                        "SELECT id FROM moz_historyvisits " +
                            "WHERE place_id=? AND visit_date=? LIMIT 1",
                        arrayOf(placeId.toString(), desired.toString())
                    )
                    if (existing != null) {
                        // The imported history already has this exact visit.
                        // Keep it and drop only the duplicate created by the
                        // tab launch; never delete the imported row.
                        for (id in newRows) {
                            if (id == existing) continue
                            db.delete("moz_historyvisits", "id=?", arrayOf(id.toString()))
                        }
                    } else {
                        db.update(
                            "moz_historyvisits",
                            ContentValues().apply { put("visit_date", desired) },
                            "id=?",
                            arrayOf(newRows.first().toString())
                        )
                        for (id in newRows.drop(1)) {
                            db.delete("moz_historyvisits", "id=?", arrayOf(id.toString()))
                        }
                    }
                    repaired++

                    if (androidPlaces) {
                        if ("visit_count_local" in placeCols) {
                            db.execSQL(
                                "UPDATE moz_places SET visit_count_local=" +
                                    "(SELECT COUNT(*) FROM moz_historyvisits WHERE place_id=?) " +
                                    "WHERE id=?",
                                arrayOf<Any>(placeId, placeId)
                            )
                        }
                        if ("last_visit_date_local" in placeCols) {
                            db.execSQL(
                                "UPDATE moz_places SET last_visit_date_local=COALESCE(" +
                                    "(SELECT MAX(visit_date) FROM moz_historyvisits WHERE place_id=?),0) " +
                                    "WHERE id=?",
                                arrayOf<Any>(placeId, placeId)
                            )
                        }
                    } else {
                        if ("visit_count" in placeCols) {
                            db.execSQL(
                                "UPDATE moz_places SET visit_count=" +
                                    "(SELECT COUNT(*) FROM moz_historyvisits WHERE place_id=?) " +
                                    "WHERE id=?",
                                arrayOf<Any>(placeId, placeId)
                            )
                        }
                        if ("last_visit_date" in placeCols) {
                            db.execSQL(
                                "UPDATE moz_places SET last_visit_date=COALESCE(" +
                                    "(SELECT MAX(visit_date) FROM moz_historyvisits WHERE place_id=?),0) " +
                                    "WHERE id=?",
                                arrayOf<Any>(placeId, placeId)
                            )
                        }
                    }
                    if ("frecency" in placeCols) {
                        db.execSQL(
                            "UPDATE moz_places SET frecency=-1 WHERE id=?",
                            arrayOf<Any>(placeId)
                        )
                    }
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            try { db.execSQL("PRAGMA wal_checkpoint(TRUNCATE)") } catch (_: Exception) {}
            return repaired
        } catch (_: Exception) {
            return 0
        } finally {
            db.close()
        }
    }

    /**
     * Chromium counterpart of [repairGeckoTabVisits]. Chromium's History is
     * microseconds since 1601; the newly created visit is moved to the tab's
     * original access time and the URL counters are recomputed.
     */
    fun repairChromiumTabVisits(
        historyPath: String,
        tabs: List<TabVisit>,
        sinceMillis: Long
    ): Int {
        if (tabs.isEmpty() || sinceMillis <= 0) return 0
        val db = try {
            SQLiteDatabase.openDatabase(
                historyPath, null,
                SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS
            )
        } catch (_: Exception) {
            return 0
        }
        try {
            val urlCols = columns(db, "urls")
            val visitCols = columns(db, "visits")
            if ("visit_time" !in visitCols || "url" !in visitCols) return 0
            val sinceRaw = sinceMillis * 1000L + CHROME_EPOCH_OFFSET

            val maxValid = System.currentTimeMillis() + 86_400_000L
            var repaired = 0
            db.beginTransaction()
            try {
                for (tab in tabs) {
                    if (tab.lastAccessMillis !in 946_684_800_000L..maxValid) continue
                    val urlId = queryLong(
                        db, "SELECT id FROM urls WHERE url=?", arrayOf(tab.url)
                    ) ?: continue
                    val desired = tab.lastAccessMillis * 1000L + CHROME_EPOCH_OFFSET
                    if (desired <= 0) continue

                    val newRows = mutableListOf<Long>()
                    db.rawQuery(
                        "SELECT id FROM visits WHERE url=? AND visit_time>=? ORDER BY id",
                        arrayOf(urlId.toString(), sinceRaw.toString())
                    ).use { c ->
                        while (c.moveToNext()) newRows.add(c.getLong(0))
                    }
                    if (newRows.isEmpty()) continue

                    val existing = queryLong(
                        db,
                        "SELECT id FROM visits WHERE url=? AND visit_time=? LIMIT 1",
                        arrayOf(urlId.toString(), desired.toString())
                    )
                    if (existing != null) {
                        // Keep the visit imported from the source history and
                        // remove only the duplicate written by the tab open.
                        for (id in newRows) {
                            if (id == existing) continue
                            db.delete("visits", "id=?", arrayOf(id.toString()))
                        }
                    } else {
                        db.update(
                            "visits",
                            ContentValues().apply { put("visit_time", desired) },
                            "id=?",
                            arrayOf(newRows.first().toString())
                        )
                        for (id in newRows.drop(1)) {
                            db.delete("visits", "id=?", arrayOf(id.toString()))
                        }
                    }
                    repaired++

                    if ("visit_count" in urlCols) {
                        db.execSQL(
                            "UPDATE urls SET visit_count=" +
                                "(SELECT COUNT(*) FROM visits WHERE url=?) WHERE id=?",
                            arrayOf<Any>(urlId, urlId)
                        )
                    }
                    if ("last_visit_time" in urlCols) {
                        db.execSQL(
                            "UPDATE urls SET last_visit_time=COALESCE(" +
                                "(SELECT MAX(visit_time) FROM visits WHERE url=?),0) WHERE id=?",
                            arrayOf<Any>(urlId, urlId)
                        )
                    }
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            try { db.execSQL("PRAGMA wal_checkpoint(TRUNCATE)") } catch (_: Exception) {}
            return repaired
        } catch (_: Exception) {
            return 0
        } finally {
            db.close()
        }
    }

    /**
     * Repairs data written by older Trestle versions. Android Places columns
     * are milliseconds, so microsecond values from 2.2.4 are recognizable by
     * magnitude; the same applies to Chrome's 1601-epoch rows. Values that
     * are already valid local milliseconds are left untouched.
     */
    private fun repairGeckoTimestamps(
        db: SQLiteDatabase,
        placeCols: Set<String>,
        visitCols: Set<String>,
        bookmarkCols: Set<String>,
        androidPlaces: Boolean
    ) {
        try {
            if (androidPlaces) {
                if ("visit_date" in visitCols) {
                    repairAndroidTimestampColumn(db, "moz_historyvisits", "visit_date")
                }
                for (column in listOf("last_visit_date_local", "last_visit_date_remote")) {
                    if (column in placeCols) {
                        repairAndroidTimestampColumn(db, "moz_places", column)
                    }
                }
                for (column in listOf("dateAdded", "lastModified")) {
                    if (column in bookmarkCols) {
                        repairAndroidTimestampColumn(db, "moz_bookmarks", column)
                    }
                }
            } else {
                if ("visit_date" in visitCols) {
                    repairDesktopTimestampColumn(db, "moz_historyvisits", "visit_date")
                }
                if ("last_visit_date" in placeCols) {
                    repairDesktopTimestampColumn(db, "moz_places", "last_visit_date")
                }
                for (column in listOf("dateAdded", "lastModified")) {
                    if (column in bookmarkCols) {
                        repairDesktopTimestampColumn(db, "moz_bookmarks", column)
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun repairAndroidTimestampColumn(
        db: SQLiteDatabase,
        table: String,
        column: String
    ) {
        val c = "`$column`"
        db.execSQL(
            "UPDATE `$table` SET $c=($c-$CHROME_EPOCH_OFFSET)/1000 " +
                "WHERE $c>=$CHROME_MICROSECOND_MIN"
        )
        db.execSQL(
            "UPDATE `$table` SET $c=$c/1000 " +
                "WHERE $c>=$UNIX_MICROSECOND_MIN AND $c<$CHROME_MICROSECOND_MIN"
        )
        db.execSQL(
            "UPDATE `$table` SET $c=$c-$CHROME_EPOCH_MILLIS " +
                "WHERE $c>=$CHROME_MILLISECOND_MIN AND $c<$UNIX_MICROSECOND_MIN"
        )
    }

    private fun repairDesktopTimestampColumn(
        db: SQLiteDatabase,
        table: String,
        column: String
    ) {
        val c = "`$column`"
        db.execSQL(
            "UPDATE `$table` SET $c=$c-$CHROME_EPOCH_OFFSET " +
                "WHERE $c>=$CHROME_MICROSECOND_MIN"
        )
        db.execSQL(
            "UPDATE `$table` SET $c=$c*1000 " +
                "WHERE $c>=$UNIX_MILLISECOND_MIN AND $c<$UNIX_MICROSECOND_MIN"
        )
    }

    private fun repairChromiumTimestamps(
        db: SQLiteDatabase,
        urlCols: Set<String>,
        visitCols: Set<String>
    ) {
        fun fixed(column: String): String {
            val delta = "(`$column`-$CHROME_EPOCH_OFFSET)"
            return "CASE WHEN $delta BETWEEN $UNIX_MILLISECOND_MIN AND 9999999999999 " +
                "THEN $CHROME_EPOCH_OFFSET+$delta*1000 ELSE `$column` END"
        }
        try {
            if ("visit_time" in visitCols) {
                db.execSQL("UPDATE visits SET visit_time=${fixed("visit_time")}")
            }
            if ("last_visit_time" in urlCols) {
                db.execSQL("UPDATE urls SET last_visit_time=${fixed("last_visit_time")}")
            }
        } catch (_: Exception) {
        }
    }

    private fun repairChromiumBookmarkDates(node: JSONObject, depth: Int = 0) {
        if (depth > 64) return
        for (key in listOf("date_added", "date_modified", "date_last_used")) {
            val raw = node.optString(key).toLongOrNull() ?: continue
            if (raw <= 0) continue
            val unix = raw - CHROME_EPOCH_OFFSET
            if (unix in UNIX_MILLISECOND_MIN..9_999_999_999_999L) {
                node.put(key, (CHROME_EPOCH_OFFSET + unix * 1000L).toString())
            }
        }
        val children = node.optJSONArray("children") ?: return
        for (i in 0 until children.length()) {
            children.optJSONObject(i)?.let { repairChromiumBookmarkDates(it, depth + 1) }
        }
    }


    private fun chromeTimeString(millis: Long): String {
        val ms = if (millis > 0) millis else System.currentTimeMillis()
        return unixToChromeMicros(ms * 1000).toString()
    }

    private fun chromeStringToMillis(value: String): Long {
        val chrome = value.toLongOrNull() ?: 0L
        val unix = chromeToUnixMicros(chrome)
        return if (unix > 0) unix / 1000 else System.currentTimeMillis()
    }
}
