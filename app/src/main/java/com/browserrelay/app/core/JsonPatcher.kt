package com.browserrelay.app.core

import android.content.Context
import com.browserrelay.app.root.RootHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class JsonPatcher(private val context: Context) {

    companion object {
        private const val WORK_DIR = "/data/local/tmp/browser_relay"
    }

    data class PatchResult(
        val success: Boolean,
        val message: String
    )

    private suspend fun rootReadFile(path: String): String? =
        withContext(Dispatchers.IO) {
            val result = RootHelper.exec("cat ${BrowserPaths.q(path)} 2>/dev/null")
            if (result.success && result.stdout.isNotBlank()) result.stdout else null
        }

    private suspend fun rootWriteFile(path: String, content: String): Boolean =
        withContext(Dispatchers.IO) {
            val stamp = System.currentTimeMillis()
            val tempFile = File(context.cacheDir, "jpatch_$stamp.tmp")
            try {
                tempFile.writeText(content, Charsets.UTF_8)
                val destTmp = "$path.trestle-tmp"
                val qTmp = BrowserPaths.q(tempFile.absolutePath)
                val qDest = BrowserPaths.q(path)
                val qDestTmp = BrowserPaths.q(destTmp)
                // One chained command: a failed copy must not be masked by a
                // later chmod succeeding on the old file. Write beside the
                // destination, preserve its owner, then rename atomically.
                val cmd = "cp -f $qTmp $qDestTmp && chmod 600 $qDestTmp && " +
                    "(test ! -e $qDest || chown \"\$(stat -c '%u:%g' $qDest)\" $qDestTmp) && " +
                    "(command -v restorecon >/dev/null 2>&1 && restorecon $qDestTmp || true) && " +
                    "mv -f $qDestTmp $qDest"
                val result = RootHelper.exec(cmd)
                if (!result.success) {
                    RootHelper.exec("rm -f $qDestTmp 2>/dev/null || true")
                }
                result.success
            } catch (_: Exception) {
                false
            } finally {
                try { tempFile.delete() } catch (_: Exception) { }
            }
        }

    suspend fun mergeChromiumSecurePreferences(
        securePrefsPath: String
    ): PatchResult = withContext(Dispatchers.IO) {
        try {
            val raw = rootReadFile(securePrefsPath)
                ?: return@withContext PatchResult(false,
                    "Could not read Secure Preferences: $securePrefsPath")

            val json = try { JSONObject(raw) }
            catch (e: Exception) {
                return@withContext PatchResult(false,
                    "Secure Prefs JSON parse error: ${e.message}")
            }

            // Sign-in state is package-bound and must not travel to another
            // browser. Never touch "protection": its per-extension HMACs are
            // what keep extensions.settings trusted after the copy.
            val removed = mutableListOf<String>()
            for (key in listOf("gaia_cookie", "account_id_hash", "account_info")) {
                if (json.has(key)) {
                    json.remove(key)
                    removed.add(key)
                }
            }

            // The script keeps the pre-migration target file next to the
            // copied one. Add registrations that only the target had so an
            // extension installed in the target is not uninstalled by the
            // migration.
            var merged = 0
            val beforePath = "$securePrefsPath.trestle-target"
            val beforeRaw = rootReadFile(beforePath)
            if (beforeRaw != null) {
                try {
                    merged = mergeChromiumExtensionEntries(
                        json, JSONObject(beforeRaw)
                    )
                } catch (_: Exception) {
                    // A broken backup must not block the source profile.
                }
            }

            val written = rootWriteFile(securePrefsPath, json.toString(2))
            if (written && beforeRaw != null) {
                RootHelper.exec("rm -f ${BrowserPaths.q(beforePath)} 2>/dev/null || true")
            }
            PatchResult(
                written,
                if (!written) "Could not write Secure Prefs"
                else "Secure Prefs patched" +
                    (if (removed.isNotEmpty()) "; removed ${removed.joinToString()}" else "") +
                    (if (merged > 0) "; $merged target extension(s) preserved" else "")
            )
        } catch (e: Exception) {
            PatchResult(false, "Secure Prefs error: ${e.message}")
        }
    }

    /**
     * Copy extension registrations that exist only in [before] into [current].
     * A registration is split across `extensions.settings` and its
     * `protection.macs.extensions.settings` authenticator, so both are merged.
     * Keeping the source values byte-for-byte preserves their HMACs.
     */
    private fun mergeChromiumExtensionEntries(
        current: JSONObject,
        before: JSONObject
    ): Int {
        val beforeExtensions = before.optJSONObject("extensions") ?: return 0
        val currentExtensions = current.optJSONObject("extensions")
            ?: JSONObject().also { current.put("extensions", it) }

        var added = 0
        val beforeSettings = beforeExtensions.optJSONObject("settings")
        if (beforeSettings != null) {
            val currentSettings = currentExtensions.optJSONObject("settings")
                ?: JSONObject().also { currentExtensions.put("settings", it) }
            for (id in beforeSettings.keys()) {
                if (!currentSettings.has(id)) {
                    currentSettings.put(id, beforeSettings.get(id))
                    added++
                }
            }
        }

        val beforeMacs = before.optJSONObject("protection")
            ?.optJSONObject("macs")
            ?.optJSONObject("extensions")
            ?.optJSONObject("settings")
        if (beforeMacs != null) {
            val protection = current.optJSONObject("protection")
                ?: JSONObject().also { current.put("protection", it) }
            val macs = protection.optJSONObject("macs")
                ?: JSONObject().also { protection.put("macs", it) }
            val extensionMacs = macs.optJSONObject("extensions")
                ?: JSONObject().also { macs.put("extensions", it) }
            val settingsMacs = extensionMacs.optJSONObject("settings")
                ?: JSONObject().also { extensionMacs.put("settings", it) }
            for (id in beforeMacs.keys()) {
                if (!settingsMacs.has(id)) {
                    settingsMacs.put(id, beforeMacs.get(id))
                }
            }
        }
        return added
    }

    suspend fun patchPreferences(
        prefsPath: String,
        srcPkg: String,
        dstPkg: String,
        srcBaseDir: String = "app_chrome",
        dstBaseDir: String = "app_chrome"
    ): PatchResult = withContext(Dispatchers.IO) {
        try {
            val raw = rootReadFile(prefsPath)
                ?: return@withContext PatchResult(false, "Could not read Preferences")

            var s = raw
            s = s.replace("/data/data/$srcPkg/", "/data/data/$dstPkg/")
            s = s.replace(srcPkg, dstPkg)
            if (srcBaseDir != dstBaseDir) s = s.replace(srcBaseDir, dstBaseDir)

            val validated = try { JSONObject(s) }
            catch (e: Exception) {
                return@withContext PatchResult(false,
                    "Patched Preferences invalid: ${e.message}")
            }

            patchDownloadPaths(validated, srcPkg, dstPkg)

            // Older Chromium builds keep extensions.settings in Preferences
            // instead of Secure Preferences. Preserve target-only entries
            // there as well.
            var merged = 0
            val beforePath = "$prefsPath.trestle-target"
            val beforeRaw = rootReadFile(beforePath)
            if (beforeRaw != null) {
                try {
                    merged = mergeChromiumExtensionEntries(
                        validated, JSONObject(beforeRaw)
                    )
                } catch (_: Exception) {
                }
            }

            val written = rootWriteFile(prefsPath, validated.toString(2))
            if (written && beforeRaw != null) {
                RootHelper.exec("rm -f ${BrowserPaths.q(beforePath)} 2>/dev/null || true")
            }
            PatchResult(
                written,
                when {
                    !written -> "Write failed"
                    merged > 0 -> "Preferences patched; $merged target extension(s) preserved"
                    else -> "Preferences patched"
                }
            )
        } catch (e: Exception) {
            PatchResult(false, "Preferences error: ${e.message}")
        }
    }

    suspend fun patchLocalState(
        localStatePath: String,
        srcPkg: String,
        dstPkg: String
    ): PatchResult = withContext(Dispatchers.IO) {
        try {
            val raw = rootReadFile(localStatePath)
                ?: return@withContext PatchResult(false, "Could not read Local State")

            val s = raw.replace(srcPkg, dstPkg)

            try { JSONObject(s) }
            catch (e: Exception) {
                return@withContext PatchResult(false,
                    "Local State invalid: ${e.message}")
            }

            val written = rootWriteFile(localStatePath, s)
            PatchResult(written,
                if (written) "Local State patched" else "Write failed")
        } catch (e: Exception) {
            PatchResult(false, "Local State error: ${e.message}")
        }
    }

    /**
     * Chrome on Android stores the signed-in Google account in Android's
     * AccountManager, not in the profile. Importing the source profile's
     * sign-in preferences would leave the target pointing at an account that
     * its own AccountManager cannot resolve. Strip those keys after the copy;
     * the target can then show the accounts that actually exist on this device.
     */
    suspend fun sanitizeChromiumAccountState(prefsPath: String): PatchResult =
        withContext(Dispatchers.IO) {
            try {
                val raw = rootReadFile(prefsPath)
                    ?: return@withContext PatchResult(false, "Could not read $prefsPath")
                val json = try { JSONObject(raw) }
                catch (e: Exception) {
                    return@withContext PatchResult(false,
                        "Account-state parse error: ${e.message}")
                }

                val removed = mutableListOf<String>()
                for (key in listOf(
                    "account_info",
                    "account_id_migration_state",
                    "account_tracker_service",
                    "gaia_cookie",
                    "google",
                    "signin",
                    "sync"
                )) {
                    if (json.has(key)) {
                        json.remove(key)
                        removed.add(key)
                    }
                }
                val profile = json.optJSONObject("profile")
                if (profile != null) {
                    for (key in listOf("account_id", "user_name", "gaia_id", "gaia_name")) {
                        if (profile.has(key)) {
                            profile.remove(key)
                            removed.add("profile.$key")
                        }
                    }
                }

                val written = rootWriteFile(prefsPath, json.toString(2))
                PatchResult(
                    written,
                    if (written) {
                        if (removed.isEmpty()) "No account keys to remove"
                        else "Account keys cleared: ${removed.joinToString()}"
                    } else {
                        "Could not write account-cleaned preferences"
                    }
                )
            } catch (e: Exception) {
                PatchResult(false, "Account-state cleanup error: ${e.message}")
            }
        }

    suspend fun patchGeckoExtensionsJson(
        extensionsJsonPath: String,
        srcPkg: String,
        dstPkg: String,
        srcProfileName: String,
        dstProfileName: String
    ): PatchResult = withContext(Dispatchers.IO) {
        try {
            val raw = rootReadFile(extensionsJsonPath)
                ?: return@withContext PatchResult(false, "Could not read extensions.json")

            val rewritten = rewriteGeckoPaths(
                raw, srcPkg, dstPkg, srcProfileName, dstProfileName
            )
            val manifest = try {
                JSONObject(rewritten)
            } catch (e: Exception) {
                return@withContext PatchResult(false,
                    "extensions.json invalid: ${e.message}")
            }

            // The migration script overwrites the target manifest so the
            // source add-ons win. Keep a copy of the pre-migration target
            // manifest beside it; merge target-only entries back here. This
            // preserves Firefox's built-in/system entries and any extension
            // that only exists in the target profile.
            var mergedCount = 0
            val beforePath = "$extensionsJsonPath.trestle-target"
            val beforeRaw = rootReadFile(beforePath)
            if (beforeRaw != null) {
                try {
                    val before = JSONObject(beforeRaw)
                    val beforeAddons = before.optJSONArray("addons")
                    val currentAddons = manifest.optJSONArray("addons") ?: JSONArray()
                    val currentIds = mutableSetOf<String>()
                    for (i in 0 until currentAddons.length()) {
                        currentAddons.optJSONObject(i)?.optString("id")
                            ?.takeIf { it.isNotBlank() }?.let { currentIds.add(it) }
                    }
                    if (beforeAddons != null) {
                        for (i in 0 until beforeAddons.length()) {
                            val addon = beforeAddons.optJSONObject(i) ?: continue
                            val id = addon.optString("id")
                            if (id.isBlank() || id in currentIds) continue
                            val addonText = addon.toString()
                            val mergedAddon = if (
                                addonText.contains(srcPkg) ||
                                addonText.contains(srcProfileName)
                            ) {
                                JSONObject(rewriteGeckoPaths(
                                    addonText, srcPkg, dstPkg,
                                    srcProfileName, dstProfileName
                                ))
                            } else {
                                addon
                            }
                            currentAddons.put(mergedAddon)
                            currentIds.add(id)
                            mergedCount++
                        }
                    }
                    manifest.put("addons", currentAddons)
                } catch (_: Exception) {
                    // A broken pre-migration copy must not fail the transfer;
                    // the source manifest is still valid and usable.
                }
            }

            val written = rootWriteFile(extensionsJsonPath, manifest.toString())
            if (written) {
                RootHelper.exec("rm -f ${BrowserPaths.q(beforePath)} 2>/dev/null || true")
            }
            PatchResult(
                written,
                when {
                    !written -> "Write failed"
                    mergedCount > 0 -> "extensions.json patched; $mergedCount target entr(y/ies) preserved"
                    else -> "extensions.json patched"
                }
            )
        } catch (e: Exception) {
            PatchResult(false, "extensions.json error: ${e.message}")
        }
    }

    suspend fun syncGeckoUuids(
        srcPrefsPath: String,
        dstPrefsPath: String
    ): PatchResult = withContext(Dispatchers.IO) {
        try {
            val srcContent = rootReadFile(srcPrefsPath)
                ?: return@withContext PatchResult(false, "Source prefs.js could not be read")

            val dstContent0 = rootReadFile(dstPrefsPath)
                ?: return@withContext PatchResult(false, "Target prefs.js could not be read")
            var dstContent = dstContent0
            var mergedUuids = 0

            val uuidPref = "extensions.webextensions.uuids"
            val sourceUuids = prefJson(srcContent, uuidPref)
            if (sourceUuids != null) {
                val targetUuids = prefJson(dstContent, uuidPref) ?: JSONObject()
                for (key in sourceUuids.keys()) {
                    targetUuids.put(key, sourceUuids.get(key))
                    mergedUuids++
                }
                val value = targetUuids.toString()
                    .replace("\\", "\\\\")
                    .replace("\"", "\\\"")
                val line = "user_pref(\"$uuidPref\", \"$value\");"
                dstContent = replacePrefLine(dstContent, uuidPref, line)
            }

            val otherPrefs = listOf(
                "extensions.webextensions.ExtensionStorageIDB.enabled",
                "extensions.enabledScopes",
                "extensions.webextensions.enabledScopes"
            )
            var injectedCount = 0
            for (prefName in otherPrefs) {
                val srcLine = srcContent.lines().lastOrNull {
                    it.trimStart().startsWith("user_pref(\"$prefName\"")
                } ?: continue
                dstContent = replacePrefLine(dstContent, prefName, srcLine)
                injectedCount++
            }

            if (sourceUuids == null && injectedCount == 0) {
                return@withContext PatchResult(true,
                    "UUID sync: Extension UUID not found in source")
            }

            val written = rootWriteFile(dstPrefsPath, dstContent)
            PatchResult(
                written,
                when {
                    !written -> "Could not write prefs.js"
                    mergedUuids > 0 ->
                        "UUID sync: $mergedUuids UUID(s) merged, $injectedCount pref(s) injected"
                    else -> "UUID sync: $injectedCount pref(s) injected"
                }
            )
        } catch (e: Exception) {
            PatchResult(false, "UUID sync error: ${e.message}")
        }
    }

    private fun rewriteGeckoPaths(
        raw: String,
        srcPkg: String,
        dstPkg: String,
        srcProfileName: String,
        dstProfileName: String
    ): String {
        var s = raw
        // Extension paths may use /data/data or /data/user/0, and the
        // profile directory name changes between source and target.
        for (prefix in listOf("/data/data", "/data/user/0")) {
            s = s.replace(
                "$prefix/$srcPkg/files/mozilla/$srcProfileName",
                "$prefix/$dstPkg/files/mozilla/$dstProfileName"
            )
            s = s.replace("$prefix/$srcPkg/", "$prefix/$dstPkg/")
        }
        if (srcProfileName != dstProfileName) {
            s = s.replace(
                "/files/mozilla/$srcProfileName",
                "/files/mozilla/$dstProfileName"
            )
        }
        return s.replace(srcPkg, dstPkg)
    }

    /**
     * Read the JSON object carried by a `user_pref("name", "<json>");` line.
     * The pref value is a JSON string literal, so wrapping it in an object
     * lets the platform parser do the escaping instead of hand-rolled code.
     */
    private fun prefJson(content: String, prefName: String): JSONObject? {
        val line = content.lines().lastOrNull {
            it.trimStart().startsWith("user_pref(\"$prefName\"")
        } ?: return null
        val nameEnd = line.indexOf(prefName) + prefName.length
        val comma = line.indexOf(',', nameEnd)
        val start = line.indexOf('"', comma)
        if (start < 0) return null
        val end = line.lastIndexOf("\");")
        if (end <= start) return null
        val literal = line.substring(start, end + 1) // includes both quotes
        return try {
            JSONObject("{\"value\":$literal}").optString("value")
                .takeIf { it.isNotBlank() }
                ?.let { JSONObject(it) }
        } catch (_: Exception) {
            null
        }
    }

    private fun replacePrefLine(content: String, prefName: String, line: String): String {
        val without = content.lines()
            .filter { !it.trimStart().startsWith("user_pref(\"$prefName\"") }
            .joinToString("\n")
            .trimEnd()
        return "$without\n$line\n"
    }

    private fun patchDownloadPaths(json: JSONObject, srcPkg: String, dstPkg: String) {
        try {
            for (key in listOf("download", "savefile")) {
                if (json.has(key)) {
                    val obj = json.optJSONObject(key) ?: continue
                    if (obj.has("default_directory")) {
                        obj.put("default_directory",
                            obj.getString("default_directory").replace(srcPkg, dstPkg))
                    }
                }
            }
        } catch (_: Exception) { }
    }
}
