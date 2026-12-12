package com.browserrelay.app.core

import android.content.Context
import com.browserrelay.app.model.BrowserType
import com.browserrelay.app.model.MigrationResult
import com.browserrelay.app.root.RootHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Orchestrates a Chromium <-> Gecko migration.
 *
 * Data is copied through the app's private cache by root, converted with
 * Android's SQLiteDatabase/JSON APIs, then written back by root. This works on
 * rooted phones that do not have a sqlite3 binary installed.
 */
class CrossEngineMigrator(private val context: Context) {

    companion object {
        private const val WORK_DIR = "/data/local/tmp/browser_relay"
        private const val PUBLIC_REPORT_DIR = "/sdcard/Download/BrowserRelay"
        private const val LOG_FILE = "$WORK_DIR/migration.log"
    }

    private val cacheRoot = File(context.cacheDir, "cross_engine")

    suspend fun migrate(
        sourcePkg: String,
        targetPkg: String,
        sourceEngine: BrowserType,
        targetEngine: BrowserType,
        options: MigrationOptions = MigrationOptions(),
        onProgress: suspend (MigrationResult.Progress) -> Unit
    ): MigrationResult = withContext(Dispatchers.IO) {
        val warnings = mutableListOf<String>()
        var backupPath: String? = null
        try {
            emit(onProgress, 0, "Cross-engine", "Preparing ${sourceEngine.name} -> ${targetEngine.name} migration...", 4)

            if (!RootHelper.checkRoot()) {
                return@withContext MigrationResult.Failure("Root access is required for cross-engine migration.")
            }
            RootHelper.exec(
                "mkdir -p ${BrowserPaths.q(WORK_DIR)}; : > ${BrowserPaths.q(LOG_FILE)}"
            )
            appendLog("=== Cross-engine migration: $sourcePkg ($sourceEngine) -> $targetPkg ($targetEngine) ===")

            if (options.includeExtensions &&
                targetEngine == BrowserType.CHROMIUM &&
                !BrowserCatalog.chromiumExtensionUiAvailable(targetPkg)
            ) {
                warnings.add(
                    "Extensions: $targetPkg is Chrome for Android, which does not load desktop " +
                        "extensions. The extension report and data bridge still run, but the " +
                        "target UI cannot show those extensions. Use an extension-capable build."
                )
            }

            val sourceChromium = if (sourceEngine == BrowserType.CHROMIUM) {
                BrowserPaths.chromiumProfile(sourcePkg)
            } else {
                null
            }
            val sourceGecko = if (sourceEngine == BrowserType.GECKO) {
                BrowserPaths.geckoProfile(sourcePkg)
            } else {
                null
            }

            if (sourceEngine == BrowserType.CHROMIUM && sourceChromium == null) {
                return@withContext MigrationResult.Failure(
                    "Chrome profile not found for $sourcePkg. Open the source browser once, then retry."
                )
            }
            if (sourceEngine == BrowserType.GECKO &&
                (sourceGecko == null || !BrowserPaths.exists(sourceGecko.placesDb))
            ) {
                return@withContext MigrationResult.Failure(
                    "Firefox places.sqlite not found for $sourcePkg. Open the source browser once, then retry."
                )
            }

            var targetChromium = if (targetEngine == BrowserType.CHROMIUM) {
                BrowserPaths.chromiumProfile(targetPkg)
            } else {
                null
            }
            var targetGecko = if (targetEngine == BrowserType.GECKO) {
                BrowserPaths.geckoProfile(targetPkg)
            } else {
                null
            }

            val targetNeedsInit =
                (targetEngine == BrowserType.CHROMIUM &&
                    (targetChromium == null || !BrowserPaths.exists(targetChromium.history))) ||
                    (targetEngine == BrowserType.GECKO &&
                        (targetGecko == null || !BrowserPaths.exists(targetGecko.placesDb)))

            if (targetNeedsInit) {
                emit(onProgress, 0, "Cross-engine", "Target has no profile yet. Opening $targetPkg once; finish its setup if shown...", 8)
                if (targetEngine == BrowserType.CHROMIUM) {
                    BrowserPaths.ensureChromiumProfile(targetPkg)
                } else {
                    BrowserPaths.ensureGeckoProfile(targetPkg)
                }
                delay(1_500)
                if (targetEngine == BrowserType.CHROMIUM) {
                    targetChromium = BrowserPaths.chromiumProfile(targetPkg)
                } else {
                    targetGecko = BrowserPaths.geckoProfile(targetPkg)
                }
            }

            if (targetEngine == BrowserType.CHROMIUM &&
                (targetChromium == null || !BrowserPaths.exists(targetChromium.history))
            ) {
                return@withContext MigrationResult.Failure(
                    "Chromium target History not found for $targetPkg. Open the target browser once, then retry."
                )
            }
            if (targetEngine == BrowserType.GECKO &&
                (targetGecko == null || !BrowserPaths.exists(targetGecko.placesDb))
            ) {
                return@withContext MigrationResult.Failure(
                    "Target profile is not ready for $targetPkg. Open the target browser once, " +
                        "complete any first-run/setup screen, close it, then retry. " +
                        "Trestle will not copy data into an unused synthetic profile."
                )
            }

            emit(onProgress, 0, "Cross-engine", "Stopping browsers...", 10)
            // Browsers flush their live tab session and preferences from
            // onStop(); a plain force-stop loses the newest tabs. Pause the
            // source first, then stop it.
            RootHelper.exec(
                "input keyevent 3 >/dev/null 2>&1 || true; " +
                    "am start -a android.intent.action.MAIN -c android.intent.category.HOME " +
                    ">/dev/null 2>&1 || true; sleep 3; " +
                    "am force-stop ${BrowserPaths.q(sourcePkg)}; sleep 1; " +
                    "am force-stop ${BrowserPaths.q(targetPkg)}"
            )

            emit(onProgress, 0, "Cross-engine", "Backing up target data...", 12)
            val backup = backupTarget(
                targetPkg, targetEngine, targetChromium, targetGecko
            )
            if (backup == null) {
                warnings.add("Could not create a target backup. Continuing without one.")
            } else {
                backupPath = backup
            }

            cacheRoot.mkdirs()
            warnings.add(
                "Passwords and extension binaries are not converted. Website cookies are " +
                    "merged into the target so existing sessions stay signed in; Chrome's own " +
                    "Google account is managed by Android and is never copied."
            )

            val result = when {
                sourceEngine == BrowserType.CHROMIUM && targetEngine == BrowserType.GECKO ->
                    chromiumToGecko(
                        targetPkg,
                        sourceChromium!!,
                        targetGecko!!,
                        onProgress,
                        warnings
                    )

                sourceEngine == BrowserType.GECKO && targetEngine == BrowserType.CHROMIUM ->
                    geckoToChromium(
                        targetPkg,
                        sourceGecko!!,
                        targetChromium!!,
                        onProgress,
                        warnings
                    )

                else -> ConversionResult(
                    false,
                    "Unsupported cross-engine pair: ${sourceEngine.name} -> ${targetEngine.name}"
                )
            }

            if (!result.success) {
                appendLog("FAILED: ${result.message}")
                val detail = if (!backupPath.isNullOrBlank()) {
                    "${result.message}\nTarget backup: $backupPath"
                } else {
                    result.message
                }
                return@withContext MigrationResult.Failure(detail, "", LOG_FILE)
            }

            // Extension store pages must be opened *after* the tab restore.
            // openInTarget force-stops the target; opening a store page
            // earlier would silently discard it.
            val pendingStoreUrls = mutableListOf<String>()
            val extensionSummary = if (options.includeExtensions) {
                migrateExtensionInventory(
                    sourcePkg = sourcePkg,
                    targetPkg = targetPkg,
                    sourceEngine = sourceEngine,
                    targetEngine = targetEngine,
                    sourceChromium = sourceChromium,
                    sourceGecko = sourceGecko,
                    targetChromium = targetChromium,
                    targetGecko = targetGecko,
                    onProgress = onProgress,
                    warnings = warnings,
                    pendingStoreUrls = pendingStoreUrls
                )
            } else {
                null
            }

            val tabSummary = if (options.includeOpenTabs) {
                try {
                    restoreOpenTabs(
                        sourceEngine = sourceEngine,
                        sourceChromium = sourceChromium,
                        sourceGecko = sourceGecko,
                        targetEngine = targetEngine,
                        targetChromium = targetChromium,
                        targetGecko = targetGecko,
                        targetPkg = targetPkg,
                        onProgress = onProgress,
                        warnings = warnings
                    )
                } catch (e: Exception) {
                    warnings.add("Open tabs could not be transferred: ${e.message}")
                    null
                }
            } else {
                null
            }

            if (pendingStoreUrls.isNotEmpty()) {
                val openedStores = openExtensionStorePages(targetPkg, pendingStoreUrls)
                if (openedStores > 0) {
                    warnings.add(
                        "Opened $openedStores extension store/search page(s) in the target. " +
                            "Tap Add to Chrome for each matching extension."
                    )
                } else {
                    warnings.add(
                        "Could not open the extension store pages automatically. " +
                            "Use the links in the extension report."
                    )
                }
            }

            val summary = buildString {
                append("Cross-engine migration completed. ")
                append(result.message)
                if (extensionSummary != null) {
                    append(' ')
                    append(extensionSummary)
                }
                if (tabSummary != null) {
                    append(' ')
                    append(tabSummary)
                }
                if (!backupPath.isNullOrBlank()) {
                    append(" Backup: ")
                    append(backupPath)
                }
            }
            appendLog(summary)
            for (warning in warnings) appendLog("WARN: $warning")
            MigrationResult.Success(
                summary,
                warnings.distinct(),
                LOG_FILE
            )
        } catch (e: Exception) {
            appendLog("ERROR: ${e.message}")
            MigrationResult.Failure(
                "Cross-engine error: ${e.message}",
                e.stackTraceToString().take(1500),
                LOG_FILE
            )
        } finally {
            exportLogToPublic()
            cleanupCache()
        }
    }

    /**
     * Open tabs are read from the source engine's session files and launched
     * in the target browser as ordinary VIEW intents. This is intentionally
     * not a binary session-file transplant: SNSS and MozLz4 session formats
     * are private, engine-specific, and unsafe to write across browsers.
     */
    private suspend fun restoreOpenTabs(
        sourceEngine: BrowserType,
        sourceChromium: ChromiumProfile?,
        sourceGecko: GeckoProfile?,
        targetEngine: BrowserType,
        targetChromium: ChromiumProfile?,
        targetGecko: GeckoProfile?,
        targetPkg: String,
        onProgress: suspend (MigrationResult.Progress) -> Unit,
        warnings: MutableList<String>
    ): String? {
        emit(onProgress, 4, "Open tabs", "Reading source browser tabs...", 92)
        val read = try {
            when (sourceEngine) {
                BrowserType.CHROMIUM -> {
                    val profile = sourceChromium
                    if (profile == null) TabMigrator.ReadResult(
                        emptyList(), "Source Chromium profile is unavailable."
                    ) else TabMigrator.collectChromium(profile) { source, name ->
                        exportToCache(source, name)
                    }
                }
                BrowserType.GECKO -> {
                    val profile = sourceGecko
                    if (profile == null) TabMigrator.ReadResult(
                        emptyList(), "Source Gecko profile is unavailable."
                    ) else TabMigrator.collectGecko(profile) { source, name ->
                        exportToCache(source, name)
                    }
                }
                else -> TabMigrator.ReadResult(
                    emptyList(), "Unsupported source engine for open tabs."
                )
            }
        } catch (e: Exception) {
            TabMigrator.ReadResult(emptyList(), "Could not read open tabs: ${e.message}")
        }

        if (read.tabs.isEmpty()) {
            read.warning?.let { warnings.add(it) }
            return null
        }

        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val listPath = writeWorkText(
            read.tabs.joinToString("\n") { "${it.title}\t${it.url}" },
            "$WORK_DIR/open_tabs_$stamp.txt"
        )
        if (listPath != null) {
            warnings.add("Open-tab URL list: $listPath")
        }

        emit(
            onProgress, 4, "Open tabs",
            "Opening ${read.tabs.size} source tab(s) in the target browser...",
            96
        )
        val opened = TabMigrator.openInTarget(targetPkg, read.tabs)
        if (opened.opened > 0) {
            warnings.add(
                "Open tabs were launched as new tabs in the target browser. " +
                    "Tab groups, pinned state, and per-tab back/forward history are not preserved."
            )
            if (opened.warning != null) warnings.add(opened.warning)

            val timedTabs = opened.openedTabs.filter { it.lastAccessMillis > 0 }
            if (timedTabs.isNotEmpty()) {
                emit(
                    onProgress, 4, "Open tabs",
                    "Restoring the original visit dates for ${timedTabs.size} tab(s)...", 97
                )
                val repaired = repairRestoredTabVisits(
                    targetPkg = targetPkg,
                    targetEngine = targetEngine,
                    targetChromium = targetChromium,
                    targetGecko = targetGecko,
                    tabs = opened.openedTabs,
                    openedAtMillis = opened.openedAtMillis,
                    warnings = warnings
                )
                if (repaired > 0) {
                    warnings.add(
                        "Restored $repaired open-tab history visit(s) to their original " +
                            "browsing dates instead of the migration time."
                    )
                } else {
                    warnings.add(
                        "Open tabs could not be re-dated; they appear in the target history " +
                            "at migration time. Imported history still keeps its original dates."
                    )
                }
            } else {
                warnings.add(
                    "The source browser did not record access times for its open tabs, " +
                        "so they appear in the target history at migration time."
                )
            }
            return "Opened ${opened.opened} of ${read.tabs.size} source tab(s) in the target browser."
        }

        warnings.add(opened.warning ?: "The target browser did not accept any open-tab intents.")
        return null
    }

    /**
     * VIEW intents insert a history visit at the moment the tab opens. Once
     * the target has flushed its session, stop it, rewrite those new visits
     * to the source tab timestamps, and start it again. This keeps the tab
     * list and its original dates instead of showing every restored tab as
     * "visited just now".
     */
    private suspend fun repairRestoredTabVisits(
        targetPkg: String,
        targetEngine: BrowserType,
        targetChromium: ChromiumProfile?,
        targetGecko: GeckoProfile?,
        tabs: List<TabMigrator.OpenTab>,
        openedAtMillis: Long,
        warnings: MutableList<String>
    ): Int {
        val now = System.currentTimeMillis()
        // Access times from the session file are Unix milliseconds. Reject
        // obviously broken values instead of writing year-1601 or future
        // history rows into the target.
        val timed = tabs.filter {
            it.lastAccessMillis in 946_684_800_000L..(now + 86_400_000L)
        }
        if (timed.isEmpty()) return 0
        // Only visits created by the launch are candidates. Imported history
        // was written before the target started, so a five-second margin
        // keeps a tab's original visit out of the rewrite set.
        val since = if (openedAtMillis > 0) openedAtMillis - 5_000L
            else now - 10 * 60 * 1000L

        // Let the target write its session on pause before force-stopping it.
        RootHelper.exec(
            "input keyevent 3 >/dev/null 2>&1 || true; " +
                "am start -a android.intent.action.MAIN -c android.intent.category.HOME " +
                ">/dev/null 2>&1 || true; sleep 2; " +
                "am force-stop ${BrowserPaths.q(targetPkg)}; sleep 1"
        )

        val dbPath = when (targetEngine) {
            BrowserType.CHROMIUM -> targetChromium?.history
                ?: BrowserPaths.chromiumProfile(targetPkg)?.history
            BrowserType.GECKO -> targetGecko?.placesDb
                ?: BrowserPaths.geckoProfile(targetPkg)?.placesDb
            else -> null
        }
        if (dbPath == null) {
            warnings.add("Open-tab dates: target history database was not found.")
            restartTarget(targetPkg)
            return 0
        }

        val local = exportToCache(dbPath, "tab_visit_repair.db")
        if (local == null) {
            warnings.add("Open-tab dates: target history could not be copied for repair.")
            restartTarget(targetPkg)
            return 0
        }
        val visits = timed.map {
            TabVisit(it.url, it.lastAccessMillis)
        }
        val repaired = try {
            when (targetEngine) {
                BrowserType.CHROMIUM ->
                    CrossEngineConverter.repairChromiumTabVisits(local, visits, since)
                BrowserType.GECKO ->
                    CrossEngineConverter.repairGeckoTabVisits(local, visits, since)
                else -> 0
            }
        } catch (e: Exception) {
            warnings.add("Open-tab dates: repair failed (${e.message}).")
            0
        }

        if (repaired > 0 && !writeToTarget(local, dbPath, targetPkg)) {
            warnings.add("Open-tab dates: repaired history could not be written back.")
        }

        // Leave the target running, as it was before the repair.
        restartTarget(targetPkg)
        return repaired
    }

    private suspend fun restartTarget(pkg: String) {
        RootHelper.exec(
            "am start -a android.intent.action.MAIN " +
                "-c android.intent.category.LAUNCHER -p ${BrowserPaths.q(pkg)} " +
                ">/dev/null 2>&1 || true"
        )
    }

    private suspend fun migrateExtensionInventory(
        sourcePkg: String,
        targetPkg: String,
        sourceEngine: BrowserType,
        targetEngine: BrowserType,
        sourceChromium: ChromiumProfile?,
        sourceGecko: GeckoProfile?,
        targetChromium: ChromiumProfile?,
        targetGecko: GeckoProfile?,
        onProgress: suspend (MigrationResult.Progress) -> Unit,
        warnings: MutableList<String>,
        pendingStoreUrls: MutableList<String>
    ): String? {
        return try {
            val source = when (sourceEngine) {
                BrowserType.CHROMIUM -> sourceChromium?.let {
                    ExtensionMigrator.collectChromium(it)
                }.orEmpty()
                BrowserType.GECKO -> sourceGecko?.let {
                    ExtensionMigrator.collectGecko(it)
                }.orEmpty()
                else -> emptyList()
            }
            val target = when (targetEngine) {
                BrowserType.CHROMIUM -> targetChromium?.let {
                    ExtensionMigrator.collectChromium(it)
                }.orEmpty()
                BrowserType.GECKO -> targetGecko?.let {
                    ExtensionMigrator.collectGecko(it)
                }.orEmpty()
                else -> emptyList()
            }

            val report = ExtensionMigrator.buildReport(
                sourceEngine, targetEngine, source, target
            )
            if (report.source.isEmpty()) {
                warnings.add("No source extensions were found to inventory.")
                return null
            }

            // Firefox -> Chromium is the direction where reinstallation and
            // storage conversion are technically possible. Do it before the
            // report is written so the report can include the outcome.
            val bridge = if (sourceEngine == BrowserType.GECKO &&
                targetEngine == BrowserType.CHROMIUM &&
                sourceGecko != null && targetChromium != null
            ) {
                bridgeGeckoExtensions(
                    sourceGecko, targetChromium, targetPkg, source, target,
                    onProgress, warnings, pendingStoreUrls
                )
            } else {
                emptyList()
            }

            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val jsonPath = writeWorkText(
                report.json,
                "$WORK_DIR/extension_report_$stamp.json"
            )
            val htmlPath = writeWorkText(
                report.html,
                "$WORK_DIR/extension_report_$stamp.html"
            )
            warnings.addAll(report.warnings)
            val archive = exportExtensionData(
                sourceEngine, sourceChromium, sourceGecko, stamp
            )
            if (archive != null) {
                warnings.add(
                    "Raw extension data backup: $archive"
                )
            }
            if (bridge.isNotEmpty()) {
                warnings.add(
                    "Extension bridge: ${bridge.count { it.imported > 0 }} extension(s) had " +
                        "settings converted; ${bridge.count { it.alreadyInstalled }} were already " +
                        "installed and skipped the store; ${bridge.count { it.crxPath != null }} " +
                        "CRX file(s) were downloaded. Store pages open after the tab restore; " +
                        "tap Add to Chrome."
                )
            }
            val path = htmlPath ?: jsonPath
            if (path != null) {
                warnings.add(
                    "Extension report: $path (also copied to $PUBLIC_REPORT_DIR when writable)"
                )
                if (bridge.isNotEmpty()) {
                    val lines = bridge.joinToString("\n") { it.describe() }
                    val bridgePath = writeWorkText(
                        lines,
                        "$WORK_DIR/extension_bridge_$stamp.txt"
                    )
                    if (bridgePath != null) warnings.add("Extension bridge log: $bridgePath")
                }
                if (archive != null) {
                    "Extension report: $path (archive: $archive)"
                } else {
                    "Extension report: $path"
                }
            } else {
                warnings.add("Could not write the extension report to $WORK_DIR.")
                null
            }
        } catch (e: Exception) {
            warnings.add("Extension inventory failed: ${e.message}")
            null
        }
    }

    private data class BridgeOutcome(
        val sourceName: String,
        val targetId: String,
        val targetName: String,
        val storeUrl: String,
        val imported: Int,
        val crxPath: String?,
        val alreadyInstalled: Boolean = false,
        val warning: String? = null
    ) {
        fun describe(): String = buildString {
            append(sourceName)
            append(" -> ")
            append(targetName)
            append(" (")
            append(targetId)
            append(") imported=")
            append(imported)
            if (alreadyInstalled) append(" already-installed")
            append(" crx=")
            append(crxPath ?: "-")
            append(" store=")
            append(storeUrl)
            if (!warning.isNullOrBlank()) {
                append(" warning=")
                append(warning)
            }
        }
    }

    /**
     * Resolve each source extension in the Chrome Web Store, download the CRX
     * and convert Firefox storage.local into Chromium LevelDB. Store pages are
     * queued in [pendingStoreUrls] and opened after the tab restore, because
     * TabMigrator force-stops the target while launching the source tabs.
     */
    private suspend fun bridgeGeckoExtensions(
        sourceGecko: GeckoProfile,
        targetChromium: ChromiumProfile,
        targetPkg: String,
        source: List<ExtensionMigrator.Extension>,
        target: List<ExtensionMigrator.Extension>,
        onProgress: suspend (MigrationResult.Progress) -> Unit,
        warnings: MutableList<String>,
        pendingStoreUrls: MutableList<String>
    ): List<BridgeOutcome> {
        // Do not cap the list: a dropped extension is silent data loss. The
        // progress screen shows one extension at a time and each has its own
        // 90-second timeout, so a large profile degrades gracefully.
        val candidates = source.filter { it.enabled }.distinctBy { it.id }
        if (candidates.isEmpty()) return emptyList()
        val outcomes = mutableListOf<BridgeOutcome>()
        val publicDir = "$PUBLIC_REPORT_DIR/extensions"

        // Every importData() writes a LevelDB under the target profile. The
        // target was stopped before the migration, but be defensive: a prior
        // step or a stray launch must not race that write.
        RootHelper.exec(
            "am force-stop ${BrowserPaths.q(targetPkg)} >/dev/null 2>&1 || true; sleep 1"
        )

        for ((index, ext) in candidates.withIndex()) {
            emit(
                onProgress, 4, "Extensions",
                "Resolving ${ext.name} (${index + 1}/${candidates.size})...",
                88
            )
            val outcome = try {
                withTimeoutOrNull(90_000) {
                    bridgeOneGeckoExtension(
                        sourceGecko, targetChromium, targetPkg, ext, target, publicDir, warnings
                    )
                }
            } catch (e: Exception) {
                BridgeOutcome(
                    ext.name, "", ext.name, "", 0, null,
                    warning = "bridge error: ${e.message}"
                )
            }
            if (outcome == null) {
                warnings.add("${ext.name}: extension bridge timed out.")
                outcomes.add(
                    BridgeOutcome(
                        ext.name, "", ext.name, "", 0, null,
                        warning = "timed out"
                    )
                )
            } else {
                outcome.warning?.let {
                    if (!it.isBlank()) warnings.add("${ext.name}: $it")
                }
                outcomes.add(outcome)
                if (outcome.storeUrl.isNotBlank()) {
                    pendingStoreUrls.add(outcome.storeUrl)
                }
            }
            delay(800)
        }
        return outcomes
    }

    private suspend fun bridgeOneGeckoExtension(
        sourceGecko: GeckoProfile,
        targetChromium: ChromiumProfile,
        targetPkg: String,
        ext: ExtensionMigrator.Extension,
        target: List<ExtensionMigrator.Extension>,
        publicDir: String,
        warnings: MutableList<String>
    ): BridgeOutcome {
        // The exact same add-on may already be installed (same ID or name).
        // Resolving it through a web search and opening its store page would
        // risk installing it twice and writing settings into the wrong ID;
        // import straight into the installed extension instead.
        val installed = target.firstOrNull { it.id.equals(ext.id, ignoreCase = true) }
            ?: target.firstOrNull {
                it.normalizedName.isNotBlank() && it.normalizedName == ext.normalizedName
            }
        if (installed != null) {
            val (imported, warning) = importFirefoxStorage(
                sourceGecko, targetChromium, targetPkg, ext, installed.id, warnings
            )
            return BridgeOutcome(
                sourceName = ext.name,
                targetId = installed.id,
                targetName = installed.name,
                storeUrl = "",
                imported = imported,
                crxPath = null,
                alreadyInstalled = true,
                warning = listOfNotNull(
                    "already installed in the target; settings imported in place",
                    warning
                ).joinToString("; ")
            )
        }

        val store = ExtensionBridge.resolveStore(ext.name)
            ?: run {
                // Equivalent add-ons sometimes use a different store title.
                // Keep the search URL in the report and open it with the
                // other store pages after the target tab restore.
                val searchUrl = ExtensionBridge.storeSearchUrl(ext.name)
                return BridgeOutcome(
                    ext.name, "", ext.name, searchUrl, 0, null,
                    warning = "no exact Chrome Web Store match; a store search page will open"
                )
            }

        val (imported, storageWarning) = importFirefoxStorage(
            sourceGecko, targetChromium, targetPkg, ext, store.id, warnings
        )
        var warning = storageWarning

        // Download the signed package for Bare's Install CRX flow. If the
        // store install succeeds, Chrome ignores the extra file.
        val crx = try {
            ExtensionBridge.downloadCrx(store.id, store.name, cacheRoot, publicDir)
        } catch (_: Exception) {
            null
        }

        if (crx != null) {
            warning = listOfNotNull(
                warning,
                "CRX is in $publicDir and /sdcard/Download for Bare's Install CRX flow"
            ).joinToString("; ")
        }

        return BridgeOutcome(
            sourceName = ext.name,
            targetId = store.id,
            targetName = store.name,
            storeUrl = store.storeUrl,
            imported = imported,
            crxPath = crx,
            warning = warning
        )
    }

    /**
     * Read Firefox storage.local and convert it into the target Chromium
     * extension's LevelDB. Kept separate so the already-installed path and the
     * store-install path cannot drift apart.
     */
    private suspend fun importFirefoxStorage(
        sourceGecko: GeckoProfile,
        targetChromium: ChromiumProfile,
        targetPkg: String,
        ext: ExtensionMigrator.Extension,
        targetId: String,
        warnings: MutableList<String>
    ): Pair<Int, String?> {
        val storage = try {
            FirefoxStorageReader.read(sourceGecko, ext.id, cacheRoot)
        } catch (e: Exception) {
            warnings.add("${ext.name}: Firefox storage read failed: ${e.message}")
            null
        }
        if (storage == null || storage.values.isEmpty()) {
            return 0 to "no storage.local data was found in Firefox"
        }
        storage.warning?.let { warnings.add("${ext.name}: $it") }
        val result = ExtensionBridge.importData(
            targetPkg = targetPkg,
            targetProfileDir = targetChromium.profileDir,
            targetId = targetId,
            targetName = ext.name,
            values = storage.values,
            source = storage.source,
            cacheDir = cacheRoot
        ) ?: return 0 to "storage conversion produced no values"
        return result.valuesImported to result.warning
    }

    /**
     * Open the store/search pages after the target tab restore. Doing this
     * earlier would be undone by TabMigrator.openInTarget(), which
     * force-stops the target before launching the source tabs.
     */
    private suspend fun openExtensionStorePages(pkg: String, urls: List<String>): Int {
        val unique = urls.filter { it.isNotBlank() }.distinct()
        if (unique.isEmpty()) return 0
        val commands = mutableListOf<String>()
        unique.forEachIndexed { index, url ->
            commands.add(
                "am start ${if (index == 0) "-W " else ""}" +
                    "-a android.intent.action.VIEW " +
                    "-d ${BrowserPaths.q(url)} -p ${BrowserPaths.q(pkg)} " +
                    ">/dev/null 2>&1 && echo STORE_OK_$index || echo STORE_FAIL_$index"
            )
            commands.add("sleep 0.35")
        }
        val result = RootHelper.execMultiple(commands)
        return result.stdout.lineSequence()
            .count { it.trim().startsWith("STORE_OK_") }
    }

    private suspend fun exportExtensionData(
        engine: BrowserType,
        chromium: ChromiumProfile?,
        gecko: GeckoProfile?,
        stamp: String
    ): String? {
        val base = when (engine) {
            BrowserType.CHROMIUM -> chromium?.profileDir
            BrowserType.GECKO -> gecko?.profileDir ?: gecko?.filesDir
            else -> null
        } ?: return null
        val archive = "$WORK_DIR/extension_data_$stamp.tar.gz"
        val items = when (engine) {
            BrowserType.CHROMIUM -> listOf(
                "Local Extension Settings",
                "Sync Extension Settings",
                "Extension State",
                "Extension Rules",
                "IndexedDB/chrome-extension_*"
            )
            BrowserType.GECKO -> listOf(
                "extensions.json",
                "extension-preferences.json",
                "browser-extension-data",
                "storage/default/moz-extension+++*"
            )
            else -> return null
        }
        val command = "cd ${BrowserPaths.q(base)} 2>/dev/null && " +
            "command -v tar >/dev/null 2>&1 && " +
            "tar -czf ${BrowserPaths.q(archive)} ${items.joinToString(" ")} " +
            "2>/dev/null; " +
            "if [ -s ${BrowserPaths.q(archive)} ]; then " +
            "cp -f ${BrowserPaths.q(archive)} ${BrowserPaths.q(PUBLIC_REPORT_DIR)}/ " +
            "2>/dev/null || true; fi"
        RootHelper.exec(command)
        return if (BrowserPaths.exists(archive)) archive else null
    }

    private suspend fun writeWorkText(content: String, target: String): String? {
        cacheRoot.mkdirs()
        val temp = File(cacheRoot, "report_${System.currentTimeMillis()}.txt")
        val publicTemp = File(cacheRoot, "report_public_${System.currentTimeMillis()}.txt")
        return try {
            temp.writeText(content, Charsets.UTF_8)
            publicTemp.writeText(Privacy.redact(content), Charsets.UTF_8)
            val result = RootHelper.execMultiple(listOf(
                "mkdir -p ${BrowserPaths.q(WORK_DIR)}",
                "cp -f ${BrowserPaths.q(temp.absolutePath)} ${BrowserPaths.q(target)}",
                "chmod 600 ${BrowserPaths.q(target)}",
                "mkdir -p ${BrowserPaths.q(PUBLIC_REPORT_DIR)} 2>/dev/null || true",
                "cp -f ${BrowserPaths.q(publicTemp.absolutePath)} " +
                    "${BrowserPaths.q(PUBLIC_REPORT_DIR)}/$(target.substringAfterLast('/')) " +
                    "2>/dev/null || true",
                "chmod 600 ${BrowserPaths.q("$PUBLIC_REPORT_DIR/${target.substringAfterLast('/')}")} " +
                    "2>/dev/null || true",
                "command -v restorecon >/dev/null 2>&1 && " +
                    "restorecon -F ${BrowserPaths.q(target)} 2>/dev/null || true"
            ))
            if (result.success && BrowserPaths.exists(target)) target else null
        } catch (_: Exception) {
            null
        } finally {
            temp.delete()
            publicTemp.delete()
        }
    }

    // ------------------------------------------------------------------
    //  Direction handlers
    // ------------------------------------------------------------------

    private suspend fun chromiumToGecko(
        targetPkg: String,
        source: ChromiumProfile,
        target: GeckoProfile,
        onProgress: suspend (MigrationResult.Progress) -> Unit,
        warnings: MutableList<String>
    ): ConversionResult {
        emit(onProgress, 1, "Reading Chrome", "Copying Chrome History and Bookmarks...", 18)

        val history = exportToCache(source.history, "chrome_history.db")
        if (history == null) {
            warnings.add("Chrome History not found; only bookmarks will be imported.")
        }
        val bookmarksRaw = readRootText(source.bookmarks)
        if (bookmarksRaw == null) {
            warnings.add("Chrome Bookmarks file not found; only history will be imported.")
        }

        val targetPlaces = exportToCache(target.placesDb, "gecko_places.db")
            ?: return ConversionResult(false, "Could not copy the target places.sqlite")

        val data = try {
            CrossEngineConverter.readChromium(history, bookmarksRaw)
        } catch (e: Exception) {
            return ConversionResult(false, "Could not read Chrome data: ${e.message}")
        }

        if (data.places.isEmpty() && data.bookmarks.isEmpty()) {
            return ConversionResult(
                false,
                "Chrome has no bookmarks or history to import. " +
                    "Open Chrome, browse a page or add a bookmark, then retry."
            )
        }

        emit(onProgress, 2, "Importing into Firefox", "Writing bookmarks and history...", 55)
        val imported = CrossEngineConverter.importIntoGecko(targetPlaces, data)
        if (!imported.success) return imported

        emit(onProgress, 3, "Writing Firefox data", "Restoring places.sqlite...", 85)
        if (!writeToTarget(targetPlaces, target.placesDb, targetPkg)) {
            return ConversionResult(false, "Could not write the target places.sqlite")
        }

        transferCookiesToGecko(source, target, warnings)

        return ConversionResult(true, imported.message, warnings)
    }

    private suspend fun geckoToChromium(
        targetPkg: String,
        source: GeckoProfile,
        target: ChromiumProfile,
        onProgress: suspend (MigrationResult.Progress) -> Unit,
        warnings: MutableList<String>
    ): ConversionResult {
        emit(onProgress, 1, "Reading Firefox", "Copying Firefox places.sqlite...", 18)

        val sourcePlaces = exportToCache(source.placesDb, "gecko_places.db")
            ?: return ConversionResult(false, "Could not copy the source places.sqlite")
        val targetHistory = exportToCache(target.history, "chromium_history.db")
            ?: return ConversionResult(
                false,
                "Chrome History not found. Open the target browser once, then retry."
            )
        val targetBookmarksRaw = readRootText(target.bookmarks)

        val data = try {
            CrossEngineConverter.readGecko(sourcePlaces)
        } catch (e: Exception) {
            return ConversionResult(false, "Could not read Firefox data: ${e.message}")
        }

        if (data.places.isEmpty() && data.bookmarks.isEmpty()) {
            return ConversionResult(
                false,
                "Firefox has no bookmarks or history to import. " +
                    "Open Firefox, browse a page or add a bookmark, then retry."
            )
        }

        emit(onProgress, 2, "Importing into Chrome", "Writing bookmarks and history...", 55)
        val imported = CrossEngineConverter.importIntoChromium(targetHistory, data)
        if (!imported.success) return imported

        emit(onProgress, 3, "Writing Chrome data", "Restoring History and Bookmarks...", 85)
        if (!writeToTarget(targetHistory, target.history, targetPkg)) {
            return ConversionResult(false, "Could not write the target History database")
        }

        val bookmarksJson = CrossEngineConverter.mergeChromiumBookmarks(
            targetBookmarksRaw, data.bookmarks
        )
        if (!writeTextToTarget(bookmarksJson.json, target.bookmarks, targetPkg)) {
            return ConversionResult(false, "Could not write the target Bookmarks file")
        }
        // Without checksum Chromium rebuilds it, but only if an old .bak does
        // not win the recovery path. The backup copy is in WORK_DIR already.
        RootHelper.exec(
            "rm -f ${BrowserPaths.q(target.bookmarks + ".bak")} " +
                "${BrowserPaths.q(target.bookmarks + ".tmp")}"
        )

        transferCookiesToChromium(source, target, warnings)

        return ConversionResult(
            true,
            "${imported.message} ${bookmarksJson.added} new bookmark(s) were merged into Chrome" +
                if (bookmarksJson.skipped > 0) {
                    " (${bookmarksJson.skipped} already existed)."
                } else {
                    "."
                },
            warnings
        )
    }

    // ------------------------------------------------------------------
    //  Site sessions / cookies
    // ------------------------------------------------------------------

    private suspend fun transferCookiesToGecko(
        source: ChromiumProfile,
        target: GeckoProfile,
        warnings: MutableList<String>
    ) {
        try {
            val sourcePath = BrowserPaths.chromiumCookies(source)
            val targetPath = BrowserPaths.geckoCookies(target)
            if (sourcePath == null) {
                warnings.add(
                    "Chrome has no cookie database yet; website sessions could not be imported."
                )
                return
            }
            if (targetPath == null) {
                warnings.add(
                    "Firefox has no cookie database yet; open it once, then migrate again for website sessions."
                )
                return
            }
            val sourceCopy = exportToCache(sourcePath, "chrome_cookies.db") ?: run {
                warnings.add("Could not read Chrome cookies; website sessions were not imported.")
                return
            }
            val targetCopy = exportToCache(targetPath, "gecko_cookies.db") ?: run {
                warnings.add("Could not read Firefox cookies; website sessions were not imported.")
                return
            }
            val read = try {
                CrossEngineConverter.readChromiumCookies(sourceCopy)
            } catch (e: Exception) {
                warnings.add("Chrome cookie read failed: ${e.message}")
                return
            }
            if (read.cookies.isEmpty()) {
                warnings.add("Chrome returned no readable cookies; website sessions were not imported.")
                return
            }
            val result = CrossEngineConverter.importCookiesIntoGecko(targetCopy, read.cookies)
            if (result.imported == 0) {
                warnings.add(result.message)
                return
            }
            val targetPkg = target.dataDir.substringAfterLast('/')
            if (!writeToTarget(targetCopy, targetPath, targetPkg)) {
                warnings.add("Could not write Firefox cookies; website sessions were not imported.")
                return
            }
            warnings.add(result.message)
            val googleCookies = CrossEngineConverter.googleAuthCookieCount(read.cookies)
            if (googleCookies > 0 && result.imported > 0) {
                warnings.add(
                    "Google sign-in cookies: $googleCookies were included in the import. " +
                        "Open google.com in Firefox and verify the session. Google's Android " +
                        "account is not copied; Firefox Account sign-in is handled separately."
                )
            }
            if (read.encryptedSkipped > 0) {
                warnings.add(
                    "${read.encryptedSkipped} encrypted Chrome cookie(s) were skipped; " +
                        "those sites may ask you to sign in again."
                )
            }
        } catch (e: Exception) {
            warnings.add("Cookie transfer failed: ${e.message}")
        }
    }

    private suspend fun transferCookiesToChromium(
        source: GeckoProfile,
        target: ChromiumProfile,
        warnings: MutableList<String>
    ) {
        try {
            val sourcePath = BrowserPaths.geckoCookies(source)
            val targetPath = BrowserPaths.chromiumCookies(target)
            if (sourcePath == null) {
                warnings.add(
                    "Firefox has no cookie database; website sessions could not be imported."
                )
                return
            }
            if (targetPath == null) {
                warnings.add(
                    "Chrome has no cookie database yet; open it once, then migrate again for website sessions."
                )
                return
            }
            val sourceCopy = exportToCache(sourcePath, "gecko_cookies.db") ?: run {
                warnings.add("Could not read Firefox cookies; website sessions were not imported.")
                return
            }
            val targetCopy = exportToCache(targetPath, "chrome_cookies.db") ?: run {
                warnings.add("Could not read Chrome cookies; website sessions were not imported.")
                return
            }
            val read = try {
                CrossEngineConverter.readGeckoCookies(sourceCopy)
            } catch (e: Exception) {
                warnings.add("Firefox cookie read failed: ${e.message}")
                return
            }
            if (read.cookies.isEmpty()) {
                warnings.add("Firefox returned no cookies; website sessions were not imported.")
                return
            }
            val result = CrossEngineConverter.importCookiesIntoChromium(targetCopy, read.cookies)
            if (result.imported == 0) {
                warnings.add(result.message)
                return
            }
            val targetPkg = target.dataDir.substringAfterLast('/')
            if (!writeToTarget(targetCopy, targetPath, targetPkg)) {
                warnings.add("Could not write Chrome cookies; website sessions were not imported.")
                return
            }
            warnings.add(result.message)
            val googleCookies = CrossEngineConverter.googleAuthCookieCount(read.cookies)
            if (googleCookies > 0 && result.imported > 0) {
                warnings.add(
                    "Google sign-in cookies: $googleCookies were included in the import. " +
                        "Open google.com in Chrome and verify the session. Google's Android " +
                        "account is not copied; Chrome can use the device account separately."
                )
            }
        } catch (e: Exception) {
            warnings.add("Cookie transfer failed: ${e.message}")
        }
    }

    // ------------------------------------------------------------------
    //  Root file plumbing
    // ------------------------------------------------------------------

    private suspend fun backupTarget(
        targetPkg: String,
        engine: BrowserType,
        chromium: ChromiumProfile?,
        gecko: GeckoProfile?
    ): String? {
        val source = if (engine == BrowserType.CHROMIUM) chromium?.profileDir else gecko?.filesDir
        if (source == null) return null

        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val backup = "$WORK_DIR/backup_$stamp"
        val dest = if (engine == BrowserType.CHROMIUM) {
            "$backup/target_original_profile"
        } else {
            "$backup/target_files"
        }
        val profile = chromium?.profileDir ?: gecko?.profileDir.orEmpty()
        val dataDir = chromium?.dataDir ?: gecko?.dataDir.orEmpty()
        val manifest = buildString {
            appendLine("TARGET=$targetPkg")
            appendLine("TARGET_PACKAGE=$targetPkg")
            appendLine("ENGINE=${engine.name}")
            appendLine("PROFILE=$profile")
            appendLine("TARGET_PROFILE=$profile")
            appendLine("DATA_DIR=$dataDir")
            appendLine("TARGET_DATA_DIR=$dataDir")
            appendLine("BACKUP_KIND=${if (engine == BrowserType.CHROMIUM) "profile" else "files"}")
            appendLine("DATE=${Date()}")
        }

        val sharedSrc = if (engine == BrowserType.GECKO) {
            gecko?.let { "${it.dataDir}/shared_prefs" }
        } else {
            null
        }
        val backupCmd = buildString {
            append("set -e\n")
            append("mkdir -p ${BrowserPaths.q(dest)}\n")
            append(
                "cp -a ${BrowserPaths.q(source)}/. ${BrowserPaths.q(dest)}/ 2>/dev/null || " +
                    "cp -rf ${BrowserPaths.q(source)}/. ${BrowserPaths.q(dest)}/\n"
            )
            if (sharedSrc != null) {
                append("mkdir -p ${BrowserPaths.q("$backup/target_shared_prefs")}\n")
                append(
                    "cp -a ${BrowserPaths.q(sharedSrc)}/. " +
                        "${BrowserPaths.q("$backup/target_shared_prefs")}/ 2>/dev/null || " +
                        "cp -rf ${BrowserPaths.q(sharedSrc)}/. " +
                        "${BrowserPaths.q("$backup/target_shared_prefs")}/ 2>/dev/null || true\n"
                )
            }
            append("cat > ${BrowserPaths.q("$backup/manifest.txt")} <<'EOF'\n")
            append(manifest)
            append("EOF\n")
            append("touch ${BrowserPaths.q("$backup/COMPLETE")}\n")
        }
        val result = RootHelper.exec(backupCmd)
        if (!result.success) return null
        val hasFile = RootHelper.exec(
            "find ${BrowserPaths.q(dest)} -type f 2>/dev/null | head -1"
        ).stdout.lineSequence().firstOrNull { it.isNotBlank() } != null
        return if (hasFile) backup else null
    }

    /**
     * Copy a root-only file into the app's cache. Root also changes ownership
     * so SQLiteDatabase can open and, where needed, write the copy.
     */
    private suspend fun exportToCache(source: String, name: String): String? {
        cacheRoot.mkdirs()
        val dest = File(cacheRoot, name)
        val path = dest.absolutePath
        val uid = android.os.Process.myUid()

        val commands = mutableListOf(
            "rm -f ${BrowserPaths.q(path)} ${BrowserPaths.q("$path-wal")} " +
                "${BrowserPaths.q("$path-shm")} ${BrowserPaths.q("$path-journal")}",
            "cp -f ${BrowserPaths.q(source)} ${BrowserPaths.q(path)} 2>/dev/null"
        )
        for (suffix in listOf("-wal", "-shm", "-journal")) {
            commands.add(
                "[ -f ${BrowserPaths.q(source + suffix)} ] && " +
                    "cp -f ${BrowserPaths.q(source + suffix)} ${BrowserPaths.q(path + suffix)} " +
                    "2>/dev/null || true"
            )
        }
        commands.add("chown $uid:$uid ${BrowserPaths.q(path)} 2>/dev/null || true")
        commands.add("chmod 600 ${BrowserPaths.q(path)}")
        for (suffix in listOf("-wal", "-shm", "-journal")) {
            commands.add(
                "[ -f ${BrowserPaths.q(path + suffix)} ] && " +
                    "chown $uid:$uid ${BrowserPaths.q(path + suffix)} 2>/dev/null || true"
            )
            commands.add(
                "[ -f ${BrowserPaths.q(path + suffix)} ] && " +
                    "chmod 600 ${BrowserPaths.q(path + suffix)} 2>/dev/null || true"
            )
        }

        RootHelper.execMultiple(commands)
        return if (dest.isFile && dest.length() > 0) path else null
    }

    private suspend fun writeToTarget(local: String, target: String, pkg: String): Boolean {
        val uid = BrowserPaths.uid(pkg)
        val commands = mutableListOf(
            "rm -f ${BrowserPaths.q("$target-wal")} ${BrowserPaths.q("$target-shm")} " +
                "${BrowserPaths.q("$target-journal")}",
            "cp -f ${BrowserPaths.q(local)} ${BrowserPaths.q(target)}",
            "chmod 600 ${BrowserPaths.q(target)}"
        )
        if (!uid.isNullOrBlank()) {
            commands.add("chown $uid:$uid ${BrowserPaths.q(target)} 2>/dev/null || true")
        }
        // Gecko writes cookies in WAL mode. SQLite may not have checkpointed
        // the cache copy when we close it, so carry the sidecars along instead
        // of silently discarding the newest cookies.
        for (suffix in listOf("-wal", "-shm", "-journal")) {
            commands.add(
                "if [ -f ${BrowserPaths.q(local + suffix)} ]; then " +
                    "cp -f ${BrowserPaths.q(local + suffix)} ${BrowserPaths.q(target + suffix)} && " +
                    "chmod 600 ${BrowserPaths.q(target + suffix)}; fi"
            )
            if (!uid.isNullOrBlank()) {
                commands.add(
                    "if [ -f ${BrowserPaths.q(target + suffix)} ]; then " +
                        "chown $uid:$uid ${BrowserPaths.q(target + suffix)} 2>/dev/null || true; fi"
                )
            }
            commands.add(
                "if [ -f ${BrowserPaths.q(target + suffix)} ]; then " +
                    "command -v restorecon >/dev/null 2>&1 && " +
                    "restorecon -F ${BrowserPaths.q(target + suffix)} 2>/dev/null || true; fi"
            )
        }
        commands.add(
            "command -v restorecon >/dev/null 2>&1 && " +
                "restorecon -F ${BrowserPaths.q(target)} 2>/dev/null || true"
        )
        val result = RootHelper.execMultiple(commands)
        return result.success && BrowserPaths.exists(target)
    }

    private suspend fun writeTextToTarget(content: String, target: String, pkg: String): Boolean {
        cacheRoot.mkdirs()
        val tmp = File(cacheRoot, "write_${System.currentTimeMillis()}.json")
        return try {
            tmp.writeText(content, Charsets.UTF_8)
            writeToTarget(tmp.absolutePath, target, pkg)
        } catch (_: Exception) {
            false
        } finally {
            tmp.delete()
        }
    }

    private suspend fun readRootText(path: String): String? {
        val result = RootHelper.exec("cat ${BrowserPaths.q(path)} 2>/dev/null")
        return if (result.success && result.stdout.isNotBlank()) result.stdout else null
    }

    private suspend fun emit(
        callback: suspend (MigrationResult.Progress) -> Unit,
        phase: Int,
        name: String,
        detail: String,
        percent: Int
    ) = withContext(Dispatchers.Main) {
        callback(MigrationResult.Progress(phase, name, detail, percent))
    }

    private suspend fun appendLog(message: String) {
        val safe = message.replace("\r", "")
        RootHelper.exec(
            "mkdir -p ${BrowserPaths.q(WORK_DIR)}; " +
                "cat >> ${BrowserPaths.q(LOG_FILE)} <<'CE_LOG'\n$safe\nCE_LOG"
        )
    }

    /**
     * Same-engine runs export their log through DataMover; cross-engine runs
     * used to leave it only in /data/local/tmp. Keep a copy next to the
     * extension reports so the user can send one file after a failed bridge.
     */
    private suspend fun exportLogToPublic() {
        try {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val raw = try {
                RootHelper.exec("cat ${BrowserPaths.q(LOG_FILE)} 2>/dev/null").stdout
            } catch (_: Exception) { "" }
            val redacted = Privacy.redact(raw)
            val tmp = File(context.cacheDir, "cross_engine_log_${System.currentTimeMillis()}.txt")
            tmp.writeText(redacted, Charsets.UTF_8)
            RootHelper.exec(
                "mkdir -p ${BrowserPaths.q(PUBLIC_REPORT_DIR)} 2>/dev/null || true; " +
                    "cp -f ${BrowserPaths.q(tmp.absolutePath)} " +
                    "${BrowserPaths.q("$PUBLIC_REPORT_DIR/cross-engine-$stamp.log")} " +
                    "2>/dev/null || true; " +
                    "cp -f ${BrowserPaths.q(tmp.absolutePath)} " +
                    "${BrowserPaths.q("$PUBLIC_REPORT_DIR/cross-engine-latest.log")} " +
                    "2>/dev/null || true; " +
                    "chmod 600 ${BrowserPaths.q("$PUBLIC_REPORT_DIR/cross-engine-latest.log")} " +
                    "2>/dev/null || true"
            )
            tmp.delete()
        } catch (_: Exception) {
        }
    }

    private fun cleanupCache() {
        try {
            cacheRoot.listFiles()?.forEach { it.delete() }
            cacheRoot.delete()
        } catch (_: Exception) {
        }
    }
}
