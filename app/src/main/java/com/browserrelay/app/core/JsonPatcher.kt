package com.browserrelay.app.core

import android.content.Context
import com.browserrelay.app.root.RootHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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

    suspend fun neutralizeSecurePreferences(
        securePrefsPath: String,
        srcPkg: String,
        dstPkg: String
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

            var s = json.toString()
            s = s.replace("/data/data/$srcPkg/", "/data/data/$dstPkg/")
            s = s.replace(srcPkg, dstPkg)

            val patched = JSONObject(s)

            val removed = mutableListOf<String>()
            for (key in listOf("protection", "super_mac", "gaia_cookie", "account_id_hash")) {
                if (patched.has(key)) {
                    patched.remove(key)
                    removed.add(key)
                }
            }

            val written = rootWriteFile(securePrefsPath, patched.toString(2))
            PatchResult(written,
                if (written) "Secure Prefs patched. Removed: ${removed.joinToString()}"
                else "Could not write Secure Prefs")
        } catch (e: Exception) {
            PatchResult(false, "Secure Prefs error: ${e.message}")
        }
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

            val written = rootWriteFile(prefsPath, validated.toString(2))
            PatchResult(written,
                if (written) "Preferences patched" else "Write failed")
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
            s = s.replace(srcPkg, dstPkg)

            try { JSONObject(s) }
            catch (e: Exception) {
                return@withContext PatchResult(false,
                    "extensions.json invalid: ${e.message}")
            }

            val written = rootWriteFile(extensionsJsonPath, s)
            PatchResult(written,
                if (written) "extensions.json patched" else "Write failed")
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

            val targetPrefs = listOf(
                "extensions.webextensions.uuids",
                "extensions.webextensions.ExtensionStorageIDB.enabled",
                "extensions.enabledScopes",
                "extensions.webextensions.enabledScopes"
            )

            var injectedCount = 0

            for (prefName in targetPrefs) {
                val srcLine = srcContent.lines().lastOrNull {
                    it.trimStart().startsWith("user_pref(\"$prefName\"")
                } ?: continue

                dstContent = dstContent.lines()
                    .filter { !it.trimStart().startsWith("user_pref(\"$prefName\"") }
                    .joinToString("\n")

                dstContent = dstContent.trimEnd() + "\n$srcLine\n"
                injectedCount++
            }

            if (injectedCount == 0) {
                return@withContext PatchResult(true,
                    "UUID sync: Extension UUID not found in source")
            }

            val written = rootWriteFile(dstPrefsPath, dstContent)
            PatchResult(written,
                if (written) "UUID sync: $injectedCount pref injected"
                else "Could not write prefs.js")
        } catch (e: Exception) {
            PatchResult(false, "UUID sync error: ${e.message}")
        }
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
