package com.browserrelay.app.core

import com.browserrelay.app.root.RootHelper
import kotlinx.coroutines.delay
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Shared, root-aware browser data discovery.
 *
 * Every method talks to the device through [RootHelper]; the app process itself
 * cannot read /data/data directly.
 */
data class ChromiumProfile(
    val dataDir: String,
    val baseDir: String,
    val profileDir: String
) {
    val history: String get() = "$profileDir/History"
    val bookmarks: String get() = "$profileDir/Bookmarks"
    val preferences: String get() = "$profileDir/Preferences"
    val securePreferences: String get() = "$profileDir/Secure Preferences"
    val networkCookies: String get() = "$profileDir/Network/Cookies"
    val legacyCookies: String get() = "$profileDir/Cookies"
}

data class GeckoProfile(
    val dataDir: String,
    val filesDir: String,
    val profileDir: String?,
    val placesDb: String
)

object BrowserPaths {

    private val CHROMIUM_BASE_DIRS = listOf(
        "app_chrome", "app_chromium", "app_brave", "app_vivaldi",
        "app_edge", "app_sbrowser", "app_kiwi", "app_opera",
        "app_ddg", "app_yandex", "app_mi", "app_uc", "app_quark",
        "app_barebrowser", "app_chrome_beta", "app_helium"
    )

    /** Shell-quote a value so it is safe inside a single-quoted string. */
    fun q(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    suspend fun exists(path: String): Boolean {
        val r = RootHelper.exec("test -e ${q(path)} && echo YES || echo NO")
        return r.stdout.contains("YES")
    }

    /** Batch existence checks into one root shell instead of one process per path. */
    suspend fun existsAll(paths: List<String>): Set<String> {
        if (paths.isEmpty()) return emptySet()
        val cmd = paths.mapIndexed { i, path -> "[ -e ${q(path)} ] && echo $i" }
            .joinToString("; ")
        val found = RootHelper.exec(cmd).stdout.lineSequence()
            .mapNotNull { it.trim().toIntOrNull() }
            .toSet()
        return paths.filterIndexed { i, _ -> i in found }.toSet()
    }

    private val dataDirCache = ConcurrentHashMap<String, String>()

    suspend fun dataDir(pkg: String): String? {
        dataDirCache[pkg]?.let { return it }
        val candidates = listOf("/data/data/$pkg", "/data/user/0/$pkg")
        val existing = existsAll(candidates)
        for (candidate in candidates) {
            if (candidate in existing) {
                dataDirCache[pkg] = candidate
                return candidate
            }
        }
        // Fall back to PackageManager, which also handles secondary users.
        val r = RootHelper.exec(
            "dumpsys package ${q(pkg)} 2>/dev/null | grep -m1 'dataDir=' | " +
                "sed 's/.*dataDir=//' | tr -d ' \\r'"
        )
        for (line in r.stdout.lineSequence()) {
            val path = line.trim()
            if (path.startsWith("/") && exists(path)) {
                dataDirCache[pkg] = path
                return path
            }
        }
        return null
    }

    suspend fun chromiumProfile(pkg: String): ChromiumProfile? {
        val dd = dataDir(pkg) ?: return null

        var base: String? = null
        val baseCandidates = CHROMIUM_BASE_DIRS.map { "$dd/$it" }
        val existingBases = existsAll(baseCandidates)
        base = baseCandidates.firstOrNull { it in existingBases }

        if (base == null) {
            val found = RootHelper.exec(
                "find ${q(dd)} -maxdepth 4 -type f \\( -name History -o -name Bookmarks \\) " +
                    "2>/dev/null | head -1"
            ).stdout.lineSequence().firstOrNull { it.startsWith("/") }?.trim()
            if (found != null) {
                base = File(found).parentFile?.parentFile?.absolutePath
            }
        }
        if (base == null) return null

        val profile = selectChromiumProfile(base) ?: return null
        return ChromiumProfile(dd, base, profile)
    }

    /**
     * Pick the profile that actually contains data instead of blindly using
     * "Default". Chrome creates "Profile 1", "Profile 2", ... for extra users.
     */
    private suspend fun selectChromiumProfile(base: String): String? {
        val default = "$base/Default"
        val candidates = mutableListOf<String>()

        val listed = RootHelper.exec(
            "find ${q(base)} -mindepth 1 -maxdepth 1 -type d 2>/dev/null"
        ).outputLines.filter { it.startsWith("/") }.filter { dir ->
            val name = dir.substringAfterLast('/')
            name == "Default" || name.startsWith("Profile")
        }
        if (listed.isNotEmpty()) candidates.addAll(listed)
        if (exists(default) && default !in candidates) candidates.add(0, default)

        if (candidates.isEmpty()) return null

        // One root shell for every candidate size instead of stat-per-profile.
        val fragments = candidates.joinToString("; ") { dir ->
            val files = listOf("$dir/History", "$dir/Bookmarks", "$dir/Preferences")
                .joinToString(" ") { q(it) }
            "s=0; for f in $files; do if [ -f \"\$f\" ]; then " +
                "n=\$(stat -c '%s' \"\$f\" 2>/dev/null); n=\${n:-0}; s=\$((s+n)); fi; done; " +
                "printf '%s %s\\n' \"\$s\" ${q(dir)}"
        }
        var best: String? = null
        var bestScore = -1L
        for (line in RootHelper.exec(fragments).stdout.lineSequence()) {
            val size = line.substringBefore(' ').trim().toLongOrNull() ?: 0L
            val dir = line.substringAfter(' ', "").trim()
            if (dir.isBlank()) continue
            // A profile with real data wins. Default wins ties.
            val score = if (dir == default && size > 0) size + 1 else size
            if (score > bestScore) {
                bestScore = score
                best = dir
            }
        }
        return best
    }

    suspend fun ensureChromiumProfile(pkg: String): ChromiumProfile? {
        // A directory alone is not enough: a fresh Chromium fork can create
        // app_chrome/Default without ever writing History or Bookmarks. Start
        // it once so there is a real database to merge into.
        val existing = chromiumProfile(pkg)
        if (existing != null && exists(existing.history)) {
            return existing
        }

        startAndStop(pkg)
        delay(8_000)
        val afterStart = chromiumProfile(pkg)
        if (afterStart != null && exists(afterStart.history)) {
            return afterStart
        }

        // Last resort: create the conventional directory. The browser fills in
        // the rest on its next launch; the migration only needs the directory.
        val dd = dataDir(pkg) ?: return null
        val base = "$dd/${guessChromiumBase(pkg)}"
        val profile = "$base/Default"
        RootHelper.execMultiple(listOf(
            "mkdir -p ${q(profile)}",
            "chmod 700 ${q(profile)}"
        ))
        return chromiumProfile(pkg)
    }

    private fun guessChromiumBase(pkg: String): String = when {
        pkg.contains("brave") -> "app_brave"
        pkg.contains("vivaldi") -> "app_vivaldi"
        pkg.contains("emmx") || pkg.contains("edge") -> "app_edge"
        pkg.contains("sbrowser") -> "app_sbrowser"
        pkg.contains("kiwi") -> "app_kiwi"
        pkg.contains("opera") -> "app_opera"
        pkg.contains("duckduckgo") -> "app_ddg"
        pkg.contains("barebrowser") -> "app_barebrowser"
        pkg.contains("helium") -> "app_helium"
        else -> "app_chrome"
    }

    /**
     * Firefox writes several profiles over time. Always using the first
     * Path= in profiles.ini can copy data into a profile the browser no
     * longer opens. Prefer the [Install*] default, then the profile marked
     * Default=1, then the profile with the newest places.sqlite.
     */
    private suspend fun selectGeckoProfile(mozilla: String, ini: String): String? {
        if (!exists(ini)) return null

        val text = RootHelper.exec("cat ${q(ini)} 2>/dev/null").stdout
        var section = ""
        var currentPath = ""
        var installDefault = ""
        var profileDefault = ""
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.startsWith("[") && line.endsWith("]")) {
                section = line
                currentPath = ""
                continue
            }
            if (line.startsWith("Path=")) {
                currentPath = line.substringAfter('=').trim()
            }
            if (section.startsWith("[Install") && line.startsWith("Default=")) {
                installDefault = line.substringAfter('=').trim()
            }
            if (section.startsWith("[Profile") && line == "Default=1") {
                profileDefault = currentPath
            }
        }

        for (candidate in listOf(installDefault, profileDefault)) {
            if (candidate.isBlank()) continue
            val path = if (candidate.startsWith("/")) candidate else "$mozilla/$candidate"
            if (exists(path)) return path
        }

        val dirs = RootHelper.exec(
            "find ${q(mozilla)} -mindepth 1 -maxdepth 1 -type d 2>/dev/null"
        ).outputLines.filter { it.startsWith("/") }
        if (dirs.isEmpty()) return null

        val fragments = dirs.joinToString("; ") { dir ->
            "printf '%s %s\\n' \"\$(stat -c %Y ${q("$dir/places.sqlite")} 2>/dev/null || echo 0)\" ${q(dir)}"
        }
        var best: String? = null
        var bestTime = -1L
        for (line in RootHelper.exec(fragments).stdout.lineSequence()) {
            val time = line.substringBefore(' ').trim().toLongOrNull() ?: 0L
            val dir = line.substringAfter(' ', "").trim()
            if (dir.isBlank()) continue
            if (time > bestTime) {
                bestTime = time
                best = dir
            }
        }
        return best
    }

    private suspend fun isLikelyGeckoProfile(dir: String): Boolean =
        likelyGeckoProfiles(listOf(dir)).isNotEmpty()

    private suspend fun likelyGeckoProfiles(dirs: List<String>): Set<String> {
        if (dirs.isEmpty()) return emptySet()
        val markers = listOf("prefs.js", "times.json", "compatibility.ini", "places.sqlite", "extensions.json")
        val existing = existsAll(dirs.flatMap { dir -> markers.map { "$dir/$it" } })
        return dirs.filter { dir -> markers.any { "$dir/$it" in existing } }.toSet()
    }

    suspend fun geckoProfile(pkg: String): GeckoProfile? {
        val dd = dataDir(pkg) ?: return null
        val files = "$dd/files"
        val mozilla = "$files/mozilla"

        val ini = "$mozilla/profiles.ini"
        var profile = selectGeckoProfile(mozilla, ini)

        if (profile == null && exists(mozilla)) {
            val dirs = RootHelper.exec(
                "find ${q(mozilla)} -mindepth 1 -maxdepth 1 -type d 2>/dev/null"
            ).outputLines.filter { it.startsWith("/") }
            val likely = likelyGeckoProfiles(dirs)
            profile = dirs.firstOrNull { it.contains(".default") && it in likely }
                ?: dirs.firstOrNull { it in likely }
        }

        val places = when {
            exists("$files/places.sqlite") -> "$files/places.sqlite"
            profile != null && exists("$profile/places.sqlite") -> "$profile/places.sqlite"
            else -> null
        }

        if (profile == null && places == null) return null
        return GeckoProfile(dd, files, profile, places ?: "$files/places.sqlite")
    }

    /**
     * Old Trestle builds created migrator.<timestamp>.default profiles without
     * the browser's consent. Trust such a profile only after Gecko has written
     * its startup markers. Profiles created by the browser itself are trusted.
     */
    private suspend fun geckoProfileInitialized(profile: GeckoProfile): Boolean {
        val dir = profile.profileDir ?: return false
        // Only old Trestle fallback profiles need the extra proof. A profile
        // created by the browser itself is trusted even if a fork does not
        // write times.json/compatibility.ini.
        if (!File(dir).name.startsWith("migrator.")) return true
        return exists("$dir/times.json") || exists("$dir/compatibility.ini")
    }

    suspend fun ensureGeckoProfile(pkg: String): GeckoProfile? {
        geckoProfile(pkg)?.let {
            if (geckoProfileInitialized(it) && exists(it.placesDb)) return it
        }

        startAndStop(pkg)
        delay(10_000)
        geckoProfile(pkg)?.let {
            if (geckoProfileInitialized(it) && exists(it.placesDb)) return it
        }

        // Never synthesize a Gecko profile. Firefox-family browsers choose a
        // profile from profiles.ini and can create another one on the next
        // launch, which leaves the synthetic profile (and everything copied
        // into it) unused. The caller must ask the user to finish the target's
        // first-run setup instead.
        return null
    }

    /**
     * Cookie databases are created lazily. Chromium moved them from
     * `Default/Cookies` to `Default/Network/Cookies`; both layouts are still
     * found in the wild on Android forks.
     */
    suspend fun chromiumCookies(profile: ChromiumProfile): String? = when {
        exists(profile.networkCookies) -> profile.networkCookies
        exists(profile.legacyCookies) -> profile.legacyCookies
        else -> null
    }

    /** Gecko keeps cookies either in files/ (Fenix) or in the profile. */
    suspend fun geckoCookies(profile: GeckoProfile): String? {
        val candidates = listOf(
            "${profile.filesDir}/cookies.sqlite",
            profile.profileDir?.let { "$it/cookies.sqlite" }
        ).filterNotNull()
        return candidates.firstOrNull { exists(it) }
    }

    suspend fun startAndStop(pkg: String): Boolean {
        val r = RootHelper.execMultiple(listOf(
            "am force-stop ${q(pkg)}",
            "act=\$(cmd package resolve-activity --brief ${q(pkg)} 2>/dev/null | tail -1)",
            "if [ -n \"\$act\" ]; then am start -n \"\$act\" >/dev/null 2>&1; " +
                "else monkey -p ${q(pkg)} -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1; fi"
        ))
        return r.success
    }

    suspend fun uid(pkg: String): String? {
        val dd = dataDir(pkg) ?: return null
        val r = RootHelper.exec("stat -c '%u' ${q(dd)} 2>/dev/null")
        return r.stdout.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }
    }
}
