package com.browserrelay.app.core

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import java.util.UUID

/**
 * Same-engine Gecko merge.
 *
 * `gecko_migrate.sh` stages the source places/cookies/formhistory databases
 * next to the target instead of replacing them. This object merges the staged
 * copy into the target and never runs before the target has been backed up.
 * The source database is opened read-only and the target copy is disposable:
 * a failure leaves the real target database untouched.
 *
 * The merge is column-aware. Firefox forks ship slightly different schemas
 * (url_hash, origin_id, local/remote visit columns), so only columns present
 * in both databases are written. Unknown columns keep their defaults.
 */
internal object GeckoMerge {

    data class Pending(val kind: String, val source: String, val target: String)

    data class Outcome(
        val kind: String,
        val ok: Boolean,
        val detail: String
    )

    private data class SourceFolder(
        val id: Long,
        val parent: Long,
        val title: String?,
        val position: Long,
        val dateAdded: Long,
        val lastModified: Long
    )

    private val KINDS = setOf("places", "cookies", "formhistory", "permissions")

    private val PLACE_COLUMNS = listOf(
        "url", "title", "rev_host", "visit_count", "hidden", "typed",
        "frecency", "last_visit_date", "last_visit_date_local",
        "last_visit_date_remote", "visit_count_local", "visit_count_remote",
        "guid", "foreign_count", "url_hash", "description", "preview_image_url"
    )

    private val VISIT_COLUMNS = listOf(
        "place_id", "visit_date", "visit_type", "session", "visit_duration"
    )

    fun parseManifest(text: String): List<Pending> =
        text.lineSequence().mapNotNull { line ->
            val parts = line.split('\t')
            if (parts.size != 3) return@mapNotNull null
            val kind = parts[0].trim()
            val source = parts[1].trim()
            val target = parts[2].trim()
            if (kind !in KINDS) return@mapNotNull null
            if (!source.startsWith("/") || !target.startsWith("/")) return@mapNotNull null
            Pending(kind, source, target)
        }.toList()

    fun merge(pending: Pending): Outcome = try {
        when (pending.kind) {
            "places" -> mergePlaces(pending.source, pending.target)
            "cookies" -> mergeCookies(pending.source, pending.target)
            "formhistory" -> mergeFormHistory(pending.source, pending.target)
            "permissions" -> mergePermissions(pending.source, pending.target)
            else -> Outcome(pending.kind, false, "Unknown merge kind: ${pending.kind}")
        }
    } catch (e: Exception) {
        Outcome(
            pending.kind,
            false,
            "${pending.kind}: merge failed (${e.message ?: e.javaClass.simpleName}); " +
                "the target database was preserved"
        )
    }

    // ------------------------------------------------------------------
    //  places.sqlite — history, visits and bookmarks
    // ------------------------------------------------------------------

    private fun mergePlaces(sourcePath: String, targetPath: String): Outcome {
        val src = openReadWrite(sourcePath)
        try {
            val dst = openReadWrite(targetPath)
            try {
                val srcPlaceCols = columns(src, "moz_places")
                val dstPlaceCols = columns(dst, "moz_places")
                if ("id" !in srcPlaceCols || "url" !in srcPlaceCols ||
                    "id" !in dstPlaceCols || "url" !in dstPlaceCols
                ) {
                    return Outcome("places", false, "places.sqlite has no usable moz_places table")
                }

                val placeInsertCols = PLACE_COLUMNS.filter { it in srcPlaceCols && it in dstPlaceCols }
                val idMap = HashMap<Long, Long>()
                var placesAdded = 0
                var visitsAdded = 0
                var bookmarksAdded = 0

                dst.beginTransaction()
                try {
                    val placeCursor = src.rawQuery("SELECT * FROM moz_places", null)
                    try {
                        while (placeCursor.moveToNext()) {
                            val srcId = placeCursor.getLong(placeCursor.getColumnIndexOrThrow("id"))
                            val url = placeCursor.getString(placeCursor.getColumnIndexOrThrow("url"))
                                ?: continue
                            val existing = findPlaceId(dst, url)
                            if (existing != null) {
                                idMap[srcId] = existing
                                updatePlaceStats(dst, existing, placeCursor, placeInsertCols)
                                continue
                            }
                            val values = ContentValues()
                            for (column in placeInsertCols) {
                                if (column == "guid") continue
                                putTyped(values, column, value(placeCursor, column))
                            }
                            if ("guid" in placeInsertCols) values.put("guid", newGuid())
                            if ("url_hash" in placeInsertCols && !values.containsKey("url_hash")) {
                                values.put("url_hash", geckoUrlHash(url))
                            }
                            val row = dst.insertWithOnConflict(
                                "moz_places", null, values, SQLiteDatabase.CONFLICT_IGNORE
                            )
                            val targetId = if (row > 0) row else findPlaceId(dst, url)
                            if (targetId == null) {
                                throw IllegalStateException("could not insert place: $url")
                            }
                            idMap[srcId] = targetId
                            if (row > 0) placesAdded++
                        }
                    } finally {
                        placeCursor.close()
                    }

                    visitsAdded = mergeVisits(src, dst, idMap)
                    bookmarksAdded = mergeBookmarks(src, dst, idMap)

                    dst.setTransactionSuccessful()
                } finally {
                    dst.endTransaction()
                }

                val totalPlaces = count(dst, "moz_places", null)
                val totalVisits = count(dst, "moz_historyvisits", null)
                val totalBookmarks = count(dst, "moz_bookmarks", "type = 1")
                return Outcome(
                    "places",
                    true,
                    "places +$placesAdded, visits +$visitsAdded, bookmarks +$bookmarksAdded " +
                        "(now $totalPlaces places / $totalVisits visits / $totalBookmarks bookmarks)"
                )
            } finally {
                dst.close()
            }
        } finally {
            src.close()
        }
    }

    private fun mergeVisits(
        src: SQLiteDatabase,
        dst: SQLiteDatabase,
        idMap: Map<Long, Long>
    ): Int {
        val srcCols = columns(src, "moz_historyvisits")
        val dstCols = columns(dst, "moz_historyvisits")
        if ("place_id" !in srcCols || "place_id" !in dstCols) return 0
        val insertCols = VISIT_COLUMNS.filter { it in srcCols && it in dstCols }
        if ("visit_date" !in insertCols) return 0

        var added = 0
        val visitCursor = src.rawQuery("SELECT * FROM moz_historyvisits", null)
        try {
            while (visitCursor.moveToNext()) {
                val sourcePlace = visitCursor.getLong(visitCursor.getColumnIndexOrThrow("place_id"))
                val targetPlace = idMap[sourcePlace] ?: continue
                val date = visitCursor.getLong(visitCursor.getColumnIndexOrThrow("visit_date"))
                if (existsVisit(dst, targetPlace, date)) continue

                val values = ContentValues()
                for (column in insertCols) {
                    if (column == "place_id") {
                        values.put(column, targetPlace)
                    } else {
                        putTyped(values, column, value(visitCursor, column))
                    }
                }
                val row = dst.insertWithOnConflict(
                    "moz_historyvisits", null, values, SQLiteDatabase.CONFLICT_IGNORE
                )
                if (row > 0) added++
            }
        } finally {
            visitCursor.close()
        }
        return added
    }

    private fun mergeBookmarks(
        src: SQLiteDatabase,
        dst: SQLiteDatabase,
        idMap: Map<Long, Long>
    ): Int {
        val srcCols = columns(src, "moz_bookmarks")
        val dstCols = columns(dst, "moz_bookmarks")
        if ("id" !in srcCols || "parent" !in srcCols || "type" !in srcCols) return 0
        if ("id" !in dstCols || "parent" !in dstCols || "type" !in dstCols) return 0

        val folders = LinkedHashMap<Long, SourceFolder>()
        src.rawQuery(
            "SELECT id, parent, title, position, dateAdded, lastModified " +
                "FROM moz_bookmarks WHERE type = 2",
            null
        ).use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                folders[id] = SourceFolder(
                    id = id,
                    parent = c.getLong(1),
                    title = if (c.isNull(2)) null else c.getString(2),
                    position = if (c.isNull(3)) 0L else c.getLong(3),
                    dateAdded = if (c.isNull(4)) 0L else c.getLong(4),
                    lastModified = if (c.isNull(5)) 0L else c.getLong(5)
                )
            }
        }

        val rootId = findBookmarkRoot(dst, "mobile______")
            ?: findBookmarkRoot(dst, "menu________")
            ?: findBookmarkRoot(dst, "root________")
            ?: return 0
        val importId = ensureImportFolder(dst, rootId)

        val folderMap = HashMap<Long, Long>()
        val visiting = HashSet<Long>()

        fun mapFolder(sourceId: Long, depth: Int): Long? {
            folderMap[sourceId]?.let { return it }
            if (depth > 32 || !visiting.add(sourceId)) return null
            val folder = folders[sourceId]
            if (folder == null) {
                visiting.remove(sourceId)
                return null
            }
            // Firefox's six built-in roots (ids 1..6) are not copied; their
            // children become children of the "Trestle import" folder.
            if (folder.id in 1L..6L || folder.parent == 0L) {
                folderMap[sourceId] = importId
                visiting.remove(sourceId)
                return importId
            }
            val parentTarget = mapFolder(folder.parent, depth + 1) ?: importId
            val values = ContentValues()
            values.put("type", 2)
            values.put("parent", parentTarget)
            values.put("position", folder.position)
            values.put("title", folder.title ?: "Imported folder")
            if ("dateAdded" in dstCols) values.put("dateAdded", folder.dateAdded)
            if ("lastModified" in dstCols) values.put("lastModified", folder.lastModified)
            if ("guid" in dstCols) values.put("guid", newGuid())
            val row = dst.insertWithOnConflict(
                "moz_bookmarks", null, values, SQLiteDatabase.CONFLICT_IGNORE
            )
            val mapped = if (row > 0) row else importId
            folderMap[sourceId] = mapped
            visiting.remove(sourceId)
            return mapped
        }

        if ("fk" !in srcCols || "fk" !in dstCols) return 0
        var added = 0
        val bookmarkCursor = src.rawQuery(
            "SELECT id, parent, position, title, dateAdded, lastModified, fk, guid " +
                "FROM moz_bookmarks WHERE type = 1",
            null
        )
        try {
            while (bookmarkCursor.moveToNext()) {
                val sourcePlace = if (bookmarkCursor.isNull(6)) null
                    else bookmarkCursor.getLong(6)
                val targetPlace = sourcePlace?.let { idMap[it] } ?: continue
                if (bookmarkExists(dst, targetPlace)) continue

                val parentSource = bookmarkCursor.getLong(1)
                val parentTarget = mapFolder(parentSource, 0) ?: importId
                val values = ContentValues()
                values.put("type", 1)
                values.put("parent", parentTarget)
                values.put("fk", targetPlace)
                values.put(
                    "position",
                    if (bookmarkCursor.isNull(2)) 0L else bookmarkCursor.getLong(2)
                )
                putTyped(
                    values, "title",
                    if (bookmarkCursor.isNull(3)) null else bookmarkCursor.getString(3)
                )
                if ("dateAdded" in dstCols) {
                    values.put(
                        "dateAdded",
                        if (bookmarkCursor.isNull(4)) 0L else bookmarkCursor.getLong(4)
                    )
                }
                if ("lastModified" in dstCols) {
                    values.put(
                        "lastModified",
                        if (bookmarkCursor.isNull(5)) 0L else bookmarkCursor.getLong(5)
                    )
                }
                if ("guid" in dstCols) values.put("guid", newGuid())
                val row = dst.insertWithOnConflict(
                    "moz_bookmarks", null, values, SQLiteDatabase.CONFLICT_IGNORE
                )
                if (row > 0) added++
            }
        } finally {
            bookmarkCursor.close()
        }
        return added
    }

    private fun findBookmarkRoot(db: SQLiteDatabase, guid: String): Long? {
        db.rawQuery("SELECT id FROM moz_bookmarks WHERE guid = ? LIMIT 1", arrayOf(guid)).use {
            if (it.moveToFirst()) return it.getLong(0)
        }
        return null
    }

    private fun ensureImportFolder(db: SQLiteDatabase, parentId: Long): Long {
        db.rawQuery(
            "SELECT id FROM moz_bookmarks WHERE type = 2 AND parent = ? " +
                "AND title = 'Trestle import' LIMIT 1",
            arrayOf(parentId.toString())
        ).use {
            if (it.moveToFirst()) return it.getLong(0)
        }
        val position = scalar(
            db,
            "SELECT COALESCE(MAX(position), 0) + 1 FROM moz_bookmarks WHERE parent = ?",
            arrayOf(parentId.toString())
        ) ?: 1L
        val values = ContentValues()
        values.put("type", 2)
        values.put("parent", parentId)
        values.put("position", position)
        values.put("title", "Trestle import")
        values.put("dateAdded", System.currentTimeMillis())
        values.put("lastModified", System.currentTimeMillis())
        values.put("guid", newGuid())
        val row = db.insertWithOnConflict(
            "moz_bookmarks", null, values, SQLiteDatabase.CONFLICT_IGNORE
        )
        return if (row > 0) row else parentId
    }

    private fun findPlaceId(db: SQLiteDatabase, url: String): Long? {
        db.rawQuery("SELECT id FROM moz_places WHERE url = ? LIMIT 1", arrayOf(url)).use {
            return if (it.moveToFirst()) it.getLong(0) else null
        }
    }

    /**
     * Keep the target row's counters at least as high as the source's when the
     * URL exists on both sides. Without this the target's History list shows
     * the imported visits but its visit count and "last visited" stay stale.
     */
    private fun updatePlaceStats(
        db: SQLiteDatabase,
        placeId: Long,
        cursor: Cursor,
        columns: List<String>
    ) {
        val countColumn = when {
            "visit_count_local" in columns -> "visit_count_local"
            "visit_count" in columns -> "visit_count"
            else -> null
        }
        if (countColumn != null) {
            val count = value(cursor, countColumn) as? Long ?: 0L
            if (count > 0) {
                db.execSQL(
                    "UPDATE moz_places SET $countColumn = " +
                        "MAX(COALESCE($countColumn, 0), ?) WHERE id = ?",
                    arrayOf<Any>(count, placeId)
                )
            }
        }
        val dateColumn = when {
            "last_visit_date_local" in columns -> "last_visit_date_local"
            "last_visit_date" in columns -> "last_visit_date"
            else -> null
        }
        if (dateColumn != null) {
            val date = value(cursor, dateColumn) as? Long ?: 0L
            if (date > 0) {
                db.execSQL(
                    "UPDATE moz_places SET $dateColumn = " +
                        "MAX(COALESCE($dateColumn, 0), ?) WHERE id = ?",
                    arrayOf<Any>(date, placeId)
                )
            }
        }
    }

    private fun existsVisit(db: SQLiteDatabase, placeId: Long, visitDate: Long): Boolean {
        db.rawQuery(
            "SELECT 1 FROM moz_historyvisits WHERE place_id = ? AND visit_date = ? LIMIT 1",
            arrayOf(placeId.toString(), visitDate.toString())
        ).use {
            return it.moveToFirst()
        }
    }

    private fun bookmarkExists(db: SQLiteDatabase, placeId: Long): Boolean {
        db.rawQuery(
            "SELECT 1 FROM moz_bookmarks WHERE fk = ? AND type = 1 LIMIT 1",
            arrayOf(placeId.toString())
        ).use {
            return it.moveToFirst()
        }
    }

    // ------------------------------------------------------------------
    //  cookies.sqlite
    // ------------------------------------------------------------------

    private fun mergeCookies(sourcePath: String, targetPath: String): Outcome {
        val src = openReadWrite(sourcePath)
        try {
            val dst = openReadWrite(targetPath)
            try {
                val srcCols = columns(src, "moz_cookies")
                val dstCols = columns(dst, "moz_cookies")
                if ("host" !in srcCols || "name" !in srcCols || "path" !in srcCols ||
                    "host" !in dstCols || "name" !in dstCols || "path" !in dstCols
                ) {
                    return Outcome("cookies", false, "cookies.sqlite has no usable moz_cookies table")
                }
                val insertCols = COOKIE_COLUMNS.filter { it in srcCols && it in dstCols }
                var added = 0
                dst.beginTransaction()
                try {
                    val cookieCursor = src.rawQuery("SELECT * FROM moz_cookies", null)
                    try {
                        while (cookieCursor.moveToNext()) {
                            if (cookieExists(dst, cookieCursor, dstCols)) continue
                            val values = ContentValues()
                            for (column in insertCols) {
                                putTyped(values, column, value(cookieCursor, column))
                            }
                            val row = dst.insertWithOnConflict(
                                "moz_cookies", null, values, SQLiteDatabase.CONFLICT_IGNORE
                            )
                            if (row > 0) added++
                        }
                    } finally {
                        cookieCursor.close()
                    }
                    dst.setTransactionSuccessful()
                } finally {
                    dst.endTransaction()
                }
                val total = count(dst, "moz_cookies", null)
                return Outcome("cookies", true, "cookies +$added (now $total)")
            } finally {
                dst.close()
            }
        } finally {
            src.close()
        }
    }

    private fun cookieExists(
        db: SQLiteDatabase,
        cursor: Cursor,
        dstCols: Set<String>
    ): Boolean {
        val sql = StringBuilder(
            "SELECT 1 FROM moz_cookies WHERE host = ? AND name = ? AND path = ?"
        )
        val args = mutableListOf(
            cursor.getString(cursor.getColumnIndexOrThrow("host")) ?: "",
            cursor.getString(cursor.getColumnIndexOrThrow("name")) ?: "",
            cursor.getString(cursor.getColumnIndexOrThrow("path")) ?: ""
        )
        if ("originAttributes" in dstCols) {
            val index = cursor.getColumnIndex("originAttributes")
            val attrs = if (index >= 0) cursor.getString(index) else ""
            sql.append(" AND originAttributes = ?")
            args.add(attrs ?: "")
        }
        db.rawQuery(sql.toString(), args.toTypedArray()).use {
            return it.moveToFirst()
        }
    }

    // ------------------------------------------------------------------
    //  formhistory.sqlite
    // ------------------------------------------------------------------

    private fun mergeFormHistory(sourcePath: String, targetPath: String): Outcome {
        val src = openReadWrite(sourcePath)
        try {
            val dst = openReadWrite(targetPath)
            try {
                val srcCols = columns(src, "moz_formhistory")
                val dstCols = columns(dst, "moz_formhistory")
                if ("fieldname" !in srcCols || "value" !in srcCols ||
                    "fieldname" !in dstCols || "value" !in dstCols
                ) {
                    return Outcome("formhistory", false, "formhistory.sqlite has no usable table")
                }
                val insertCols = listOf(
                    "fieldname", "value", "timesUsed", "firstUsed", "lastUsed", "guid"
                ).filter { it in srcCols && it in dstCols }
                var added = 0
                dst.beginTransaction()
                try {
                    val formCursor = src.rawQuery("SELECT * FROM moz_formhistory", null)
                    try {
                        while (formCursor.moveToNext()) {
                            val field = formCursor.getString(
                                formCursor.getColumnIndexOrThrow("fieldname")
                            )
                            val fieldValue = formCursor.getString(
                                formCursor.getColumnIndexOrThrow("value")
                            )
                            if (formEntryExists(dst, field, fieldValue)) continue
                            val values = ContentValues()
                            for (column in insertCols) {
                                if (column == "guid") {
                                    values.put("guid", newGuid())
                                } else {
                                    putTyped(values, column, value(formCursor, column))
                                }
                            }
                            val row = dst.insertWithOnConflict(
                                "moz_formhistory", null, values, SQLiteDatabase.CONFLICT_IGNORE
                            )
                            if (row > 0) added++
                        }
                    } finally {
                        formCursor.close()
                    }
                    dst.setTransactionSuccessful()
                } finally {
                    dst.endTransaction()
                }
                val total = count(dst, "moz_formhistory", null)
                return Outcome("formhistory", true, "form history +$added (now $total)")
            } finally {
                dst.close()
            }
        } finally {
            src.close()
        }
    }

    private fun formEntryExists(
        db: SQLiteDatabase,
        field: String?,
        value: String?
    ): Boolean {
        db.rawQuery(
            "SELECT 1 FROM moz_formhistory WHERE fieldname = ? AND value = ? LIMIT 1",
            arrayOf(field ?: "", value ?: "")
        ).use {
            return it.moveToFirst()
        }
    }

    // ------------------------------------------------------------------
    //  permissions.sqlite
    // ------------------------------------------------------------------

    private fun mergePermissions(sourcePath: String, targetPath: String): Outcome {
        val src = openReadWrite(sourcePath)
        try {
            val dst = openReadWrite(targetPath)
            try {
                val permsSrc = columns(src, "moz_perms")
                val permsDst = columns(dst, "moz_perms")
                val table: String
                val keyColumns: List<String>
                val tableColsSrc: Set<String>
                val tableColsDst: Set<String>
                if ("origin" in permsSrc && "origin" in permsDst) {
                    table = "moz_perms"
                    keyColumns = listOf("origin", "type")
                    tableColsSrc = permsSrc
                    tableColsDst = permsDst
                } else {
                    val oldSrc = columns(src, "moz_hosts")
                    val oldDst = columns(dst, "moz_hosts")
                    if ("host" !in oldSrc || "host" !in oldDst ||
                        "type" !in oldSrc || "type" !in oldDst
                    ) {
                        return Outcome(
                            "permissions", true,
                            "site permissions not merged (unsupported schema); target permissions preserved"
                        )
                    }
                    table = "moz_hosts"
                    keyColumns = listOf("host", "type", "appId", "isInBrowserElement")
                    tableColsSrc = oldSrc
                    tableColsDst = oldDst
                }

                val insertCols = PERMISSION_COLUMNS.filter {
                    it in tableColsSrc && it in tableColsDst
                }
                var added = 0
                dst.beginTransaction()
                try {
                    val cursor = src.rawQuery("SELECT * FROM $table", null)
                    try {
                        while (cursor.moveToNext()) {
                            if (permissionExists(dst, table, cursor, keyColumns)) continue
                            val values = ContentValues()
                            for (column in insertCols) {
                                putTyped(values, column, value(cursor, column))
                            }
                            val row = dst.insertWithOnConflict(
                                table, null, values, SQLiteDatabase.CONFLICT_IGNORE
                            )
                            if (row > 0) added++
                        }
                    } finally {
                        cursor.close()
                    }
                    dst.setTransactionSuccessful()
                } finally {
                    dst.endTransaction()
                }
                val total = count(dst, table, null)
                return Outcome("permissions", true, "site permissions +$added (now $total)")
            } finally {
                dst.close()
            }
        } finally {
            src.close()
        }
    }

    private fun permissionExists(
        db: SQLiteDatabase,
        table: String,
        cursor: Cursor,
        keyColumns: List<String>
    ): Boolean {
        val present = keyColumns.filter { cursor.getColumnIndex(it) >= 0 }
        if (present.isEmpty()) return false
        val sql = StringBuilder("SELECT 1 FROM $table WHERE ")
        val args = mutableListOf<String>()
        present.forEachIndexed { index, column ->
            if (index > 0) sql.append(" AND ")
            sql.append("$column = ?")
            args.add(cursor.getString(cursor.getColumnIndexOrThrow(column)) ?: "")
        }
        sql.append(" LIMIT 1")
        db.rawQuery(sql.toString(), args.toTypedArray()).use {
            return it.moveToFirst()
        }
    }

    // ------------------------------------------------------------------
    //  Shared helpers
    // ------------------------------------------------------------------

    private val COOKIE_COLUMNS = listOf(
        "originAttributes", "name", "value", "host", "path", "expiry",
        "lastAccessed", "creationTime", "isSecure", "isHttpOnly", "isSession",
        "baseDomain", "appId", "inBrowserElement", "sameSite", "rawSameSite",
        "schemeMap"
    )

    private val PERMISSION_COLUMNS = listOf(
        "origin", "host", "type", "permission", "expireType", "expireTime",
        "modificationTime", "appId", "isInBrowserElement"
    )

    private fun openReadWrite(path: String): SQLiteDatabase {
        val db = SQLiteDatabase.openDatabase(
            path, null,
            SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS
        )
        // The files are disposable cache copies. Move them out of WAL mode so
        // every committed row lands in the main database before it is copied
        // back; otherwise the browser would see a database without its -wal.
        try {
            db.rawQuery("PRAGMA journal_mode=DELETE", null).use { it.moveToFirst() }
        } catch (_: Exception) {
        }
        return db
    }

    private fun columns(db: SQLiteDatabase, table: String): Set<String> {
        val out = LinkedHashSet<String>()
        try {
            db.rawQuery("PRAGMA table_info($table)", null).use { c ->
                while (c.moveToNext()) out.add(c.getString(1))
            }
        } catch (_: Exception) {
        }
        return out
    }

    private fun value(cursor: Cursor, column: String): Any? {
        val index = cursor.getColumnIndex(column)
        if (index < 0) return null
        return when (cursor.getType(index)) {
            Cursor.FIELD_TYPE_NULL -> null
            Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(index)
            Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(index)
            Cursor.FIELD_TYPE_BLOB -> cursor.getBlob(index)
            else -> cursor.getString(index)
        }
    }

    private fun putTyped(values: ContentValues, column: String, value: Any?) {
        when (value) {
            null -> values.putNull(column)
            is Long -> values.put(column, value)
            is Int -> values.put(column, value)
            is Double -> values.put(column, value)
            is Float -> values.put(column, value)
            is ByteArray -> values.put(column, value)
            is Boolean -> values.put(column, value)
            else -> values.put(column, value.toString())
        }
    }

    private fun count(db: SQLiteDatabase, table: String, where: String?): Long =
        scalar(
            db,
            "SELECT COUNT(*) FROM $table" + if (where == null) "" else " WHERE $where",
            null
        ) ?: 0L

    private fun scalar(db: SQLiteDatabase, sql: String, args: Array<String>?): Long? {
        db.rawQuery(sql, args).use {
            return if (it.moveToFirst()) it.getLong(0) else null
        }
    }

    private fun newGuid(): String =
        UUID.randomUUID().toString().replace("-", "").take(12)

    /**
     * Firefox's places URL hash. Old Gecko schemas declare moz_places.url_hash
     * as NOT NULL, so a new row in an older target needs the same value the
     * browser would have written itself.
     */
    private fun geckoUrlHash(url: String): Long {
        val colon = url.take(50).indexOf(':')
        return if (colon > 0) {
            val prefix = mozillaHashString(url.substring(0, colon)) and 0xFFFFL
            val full = mozillaHashString(url) and 0xFFFFFFFFL
            (prefix shl 32) + full
        } else {
            mozillaHashString(url) and 0xFFFFFFFFL
        }
    }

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
}
