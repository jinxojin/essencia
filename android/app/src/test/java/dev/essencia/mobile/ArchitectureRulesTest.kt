package dev.essencia.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * Architecture guards: cross-cutting model/trash policy must live
 * behind its single owning abstraction rather than being duplicated
 * as literal checks at call sites.
 */
class ArchitectureRulesTest {

    private fun locateSourcesDir(): File? {
        val start = System.getProperty("user.dir") ?: return null
        var dir: File? = File(start)
        while (dir != null) {
            val candidates = listOf(
                File(dir, "src/main/java/dev/essencia/mobile"),
                File(dir, "android/app/src/main/java/dev/essencia/mobile"),
                File(dir, "app/src/main/java/dev/essencia/mobile"),
            )
            candidates.firstOrNull { it.isDirectory }?.let { return it }
            dir = dir.parentFile
        }
        return null
    }

    private fun relativeSourcePath(root: File, file: File): String =
        file.relativeTo(root).invariantSeparatorsPath

    private fun verifySkipPathsExist(root: File, skipPaths: Set<String>) {
        val missing = skipPaths.filterNot { File(root, it).isFile }.sorted()
        assertTrue(
            "Allowlisted source path(s) do not exist under ${root.path}: $missing",
            missing.isEmpty(),
        )
    }

    /**
     * Strips `//` line comments and `/* ... */` block comments outside
     * Kotlin string/char literals while preserving every `\n` so match
     * offsets map 1-to-1 back to source line numbers.
     */
    private fun stripKotlinComments(text: String): String {
        val out = StringBuilder(text.length)
        var i = 0
        val n = text.length
        while (i < n) {
            val c = text[i]
            val next = if (i + 1 < n) text[i + 1] else '\u0000'
            when {
                // Triple-quoted raw string.
                c == '"' && next == '"' && i + 2 < n && text[i + 2] == '"' -> {
                    out.append("\"\"\"")
                    i += 3
                    while (i < n) {
                        if (text[i] == '"' && i + 2 < n && text[i + 1] == '"' && text[i + 2] == '"') {
                            out.append("\"\"\"")
                            i += 3
                            break
                        }
                        out.append(text[i])
                        i++
                    }
                }
                // Standard double-quoted string literal (protects "https://...").
                c == '"' -> {
                    out.append(c)
                    i++
                    while (i < n) {
                        val ch = text[i]
                        out.append(ch)
                        i++
                        if (ch == '\\' && i < n) {
                            out.append(text[i])
                            i++
                        } else if (ch == '"') {
                            break
                        }
                    }
                }
                // Char literal.
                c == '\'' -> {
                    out.append(c)
                    i++
                    while (i < n) {
                        val ch = text[i]
                        out.append(ch)
                        i++
                        if (ch == '\\' && i < n) {
                            out.append(text[i])
                            i++
                        } else if (ch == '\'') {
                            break
                        }
                    }
                }
                // Single-line comment.
                c == '/' && next == '/' -> {
                    i += 2
                    while (i < n && text[i] != '\n') {
                        i++
                    }
                }
                // Block comment (preserve newlines for accurate line numbers).
                c == '/' && next == '*' -> {
                    i += 2
                    while (i < n) {
                        if (text[i] == '*' && i + 1 < n && text[i + 1] == '/') {
                            i += 2
                            break
                        }
                        if (text[i] == '\n') out.append('\n')
                        i++
                    }
                }
                else -> {
                    out.append(c)
                    i++
                }
            }
        }
        return out.toString()
    }

    private fun lineNumberAt(text: String, offset: Int): Int =
        text.substring(0, offset.coerceIn(0, text.length)).count { it == '\n' } + 1

    private fun snippetAt(text: String, offset: Int): String {
        val lineStart = text.lastIndexOf('\n', (offset - 1).coerceAtLeast(0)).let { if (it < 0) 0 else it + 1 }
        val lineEnd = text.indexOf('\n', offset).let { if (it < 0) text.length else it }
        return text.substring(lineStart, lineEnd).trim()
    }

    private fun scanTextForNeedles(
        files: Map<String, String>,
        needles: List<String>,
        skipPaths: Set<String> = emptySet(),
    ): List<String> {
        val violations = mutableListOf<String>()
        files.entries
            .filter { (relPath, _) -> relPath !in skipPaths }
            .sortedBy { it.key }
            .forEach { (relPath, raw) ->
                val code = stripKotlinComments(raw)
                needles.forEach { needle ->
                    var start = code.indexOf(needle)
                    while (start >= 0) {
                        val lineNo = lineNumberAt(code, start)
                        violations += "$relPath:$lineNo: ${snippetAt(code, start)} (matched $needle)"
                        start = code.indexOf(needle, start + needle.length)
                    }
                }
            }
        return violations
    }

    private fun scanTextForRegex(
        files: Map<String, String>,
        regex: Regex,
        skipPaths: Set<String> = emptySet(),
    ): List<String> {
        val violations = mutableListOf<String>()
        files.entries
            .filter { (relPath, _) -> relPath !in skipPaths }
            .sortedBy { it.key }
            .forEach { (relPath, raw) ->
                val code = stripKotlinComments(raw)
                regex.findAll(code).forEach { match ->
                    val lineNo = lineNumberAt(code, match.range.first)
                    violations += "$relPath:$lineNo: ${snippetAt(code, match.range.first)}"
                }
            }
        return violations
    }

    private fun loadKotlinSources(root: File): Map<String, String> =
        root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .associate { relativeSourcePath(root, it) to it.readText() }

    private fun scan(needle: String, skipPaths: Set<String> = emptySet()): List<String> =
        scanExcluding(listOf(needle), skipPaths)

    /** Whole-file, comment-stripped, path-allowlisted multi-needle scan. */
    private fun scanExcluding(needles: List<String>, skipPaths: Set<String>): List<String> {
        val root = locateSourcesDir()
            ?: error("could not locate android sources from ${System.getProperty("user.dir")}")
        verifySkipPathsExist(root, skipPaths)
        return scanTextForNeedles(loadKotlinSources(root), needles, skipPaths)
    }

    @Test
    fun noDirectLitePackChecksOutsideRegistry() {
        val violations = scan("isPackActive(\"lite\")", skipPaths = setOf("models/ModelRegistry.kt"))
        assertTrue(
            "Lite reasoning gate must go through ModelRegistry.isReasoningAllowed():\n" +
                violations.joinToString("\n"),
            violations.isEmpty(),
        )
    }

    @Test
    fun noMagic50TrashListCap() {
        val violations = scan("listTrashedCaptures(50u)")
        assertTrue(
            "Trash list reads must share TRASH_LIST_LIMIT instead of a magic 50:\n" +
                violations.joinToString("\n"),
            violations.isEmpty(),
        )
    }

    @Test
    fun captureProcessorNeverBlocksTheMainThread() {
        // Regression guard: drainQueue's stale-snapshot fallback used to
        // runBlocking-bridge a Dispatchers.IO store read straight onto
        // the main thread. The drain now runs on its own worker.
        val sourcesDir = locateSourcesDir()
            ?: error("could not locate android sources from ${System.getProperty("user.dir")}")
        val processorFiles = File(sourcesDir, "home")
            .listFiles { file -> file.isFile && file.name.startsWith("CaptureProcessor") && file.extension == "kt" }
            ?.sortedBy { it.name }
            .orEmpty()
        assertTrue("expected home/CaptureProcessor*.kt files", processorFiles.isNotEmpty())
        val sources = processorFiles.associate { relativeSourcePath(sourcesDir, it) to it.readText() }
        val violations = scanTextForNeedles(sources, listOf("runBlocking"))
        assertTrue(
            "CaptureProcessor must never runBlocking-bridge blocking store reads:\n" +
                violations.joinToString("\n"),
            violations.isEmpty(),
        )
    }

    @Test
    fun debugShortcutsStayInParityWithMainShortcuts() {
        val sourcesDir = locateSourcesDir()
            ?: error("could not locate android sources from ${System.getProperty("user.dir")}")
        // Walk up from .../app/src/main/java/dev/essencia/mobile to .../app/src.
        val srcRoot = generateSequence(sourcesDir) { it.parentFile }
            .firstOrNull { it.name == "src" && File(it, "main/res/xml/shortcuts.xml").isFile }
            ?: error("could not locate app/src from $sourcesDir")
        val mainShortcuts = File(srcRoot, "main/res/xml/shortcuts.xml")
        val debugShortcuts = File(srcRoot, "debug/res/xml/shortcuts.xml")
        assertTrue("missing debug shortcuts.xml at $debugShortcuts", debugShortcuts.isFile)

        val expectedNormalized = mainShortcuts.readText()
            .replace("android:targetPackage=\"dev.essencia.mobile\"", "android:targetPackage=\"dev.essencia.mobile.debug\"")
        fun shortcutEntries(xml: String): List<String> =
            Regex("""<shortcut\s[\s\S]*?</shortcut>""")
                .findAll(xml.replace("\r\n", "\n"))
                .map { it.value.trim() }
                .toList()

        val mainEntries = shortcutEntries(expectedNormalized)
        val debugEntries = shortcutEntries(debugShortcuts.readText())
        assertTrue("expected non-empty shortcuts in main shortcuts.xml", mainEntries.isNotEmpty())
        assertTrue(
            "debug shortcuts.xml must mirror main shortcuts.xml with dev.essencia.mobile.debug targetPackage",
            mainEntries == debugEntries,
        )
    }

    private fun locateManifest(): File {
        val sourcesDir = locateSourcesDir()
            ?: error("could not locate android sources from ${System.getProperty("user.dir")}")
        // Walk up from .../app/src/main/java/dev/essencia/mobile to .../app.
        val appRoot = generateSequence(sourcesDir) { it.parentFile }
            .firstOrNull { it.name == "app" && File(it, "src/main/AndroidManifest.xml").isFile }
            ?: error("could not locate app/ from $sourcesDir")
        return File(appRoot, "src/main/AndroidManifest.xml")
    }

    /** One `<receiver ...>` block from the manifest text: a self-closing
     *  tag, or the full element up to its `</receiver>`. */
    private fun receiverBlock(manifest: String, className: String): String? {
        val open = Regex("""<receiver\b[^>]*?>""")
        return open.findAll(manifest)
            .map { start ->
                val head = start.value
                if (head.endsWith("/>")) {
                    head
                } else {
                    val end = manifest.indexOf("</receiver>", start.range.last)
                    if (end < 0) head else manifest.substring(start.range.first, end + "</receiver>".length)
                }
            }
            .firstOrNull { it.contains(className) }
    }

    @Test
    fun reminderAlarmReceiverStaysNonExported() {
        // 2026-12-22 security split (ADR-0099): the alarm receiver is
        // targeted explicitly by TaskReminderScheduler, so exporting it
        // would let any app fire vault work. The exported receiver keeps
        // only the protected boot/time broadcasts.
        val manifest = locateManifest().readText()
        val alarm = receiverBlock(manifest, "TaskReminderAlarmReceiver")
        assertTrue("missing TaskReminderAlarmReceiver receiver block", alarm != null)
        assertTrue(
            "TaskReminderAlarmReceiver must be exported=\"false\"\n$alarm",
            alarm!!.contains("""android:exported="false""""),
        )
        assertTrue(
            "TaskReminderAlarmReceiver must carry no intent-filter\n$alarm",
            !alarm.contains("<intent-filter>"),
        )

        val system = receiverBlock(manifest, "TaskReminderReceiver")
        assertTrue("missing TaskReminderReceiver receiver block", system != null)
        assertTrue(
            "TaskReminderReceiver must stay exported=\"true\" for system broadcasts\n$system",
            system!!.contains("""android:exported="true""""),
        )
        val actions = Regex("""android.intent.action\.(\w+)""")
            .findAll(system).map { it.groupValues[1] }.toSet()
        assertTrue(
            "TaskReminderReceiver must answer only BOOT_COMPLETED, TIME_SET and " +
                "TIMEZONE_CHANGED, found: $actions",
            actions == setOf("BOOT_COMPLETED", "TIME_SET", "TIMEZONE_CHANGED"),
        )
    }

    @Test
    fun networkPolicyAllowsPrivateCleartextAndSystemCasOnly() {
        // 2026-12-27 private LAN/Tailscale HTTP slice: the custom endpoint
        // form accepts http:// for loopback/RFC1918/CGNAT/.local hosts,
        // gated in code by CustomEndpointConfig.validateUrl. The platform
        // config therefore permits cleartext in base-config; downloads and
        // self-updates keep their own HTTPS-only gates (pinned below).
        val manifest = locateManifest().readText()
        assertTrue(
            "manifest must reference android:networkSecurityConfig",
            manifest.contains("android:networkSecurityConfig="),
        )
        assertTrue(
            "manifest must not re-pin usesCleartextTraffic=\"false\" — the network config owns the cleartext policy",
            !manifest.contains("""android:usesCleartextTraffic="false""""),
        )

        val sourcesDir = locateSourcesDir()
            ?: error("could not locate android sources")
        val appRoot = generateSequence(sourcesDir) { it.parentFile }
            .firstOrNull { it.name == "app" }
            ?: error("could not locate app/")
        val config = File(appRoot, "src/main/res/xml/network_security_config.xml")
        assertTrue("missing network_security_config.xml at $config", config.isFile)
        val text = config.readText()
        assertTrue(
            "base-config must permit cleartext for private LAN/Tailscale endpoints",
            text.contains("""cleartextTrafficPermitted="true""""),
        )
        assertTrue(
            "trust anchors must include the system store",
            text.contains("""<certificates src="system" />"""),
        )
        assertTrue(
            "no user CA trust anchor may ship in the release config",
            !text.contains("""src="user""""),
        )
    }

    @Test
    fun downloadAndUpdateUrlGatesStayHttpsOnly() {
        // The private-cleartext allowance (2026-12-27) must never leak
        // into model downloads or the self-update check: both keep their
        // code-level HTTPS-only scheme gates.
        val sourcesDir = locateSourcesDir()
            ?: error("could not locate android sources")
        val downloader = File(sourcesDir, "models/ModelDownloader.kt").readText()
        assertTrue(
            "ModelDownloader must keep its HTTPS-only requireHttpsUrl gate",
            downloader.contains("""!uri.scheme.equals("https", ignoreCase = true)"""),
        )
        val updater = File(sourcesDir, "update/UpdateChecker.kt").readText()
        assertTrue(
            "UpdateChecker must keep its HTTPS-only scheme gate",
            updater.contains("""!uri.scheme.equals("https", ignoreCase = true)"""),
        )
    }

    @Test
    fun pairingSecretSheetsSetSecureFlagOnDialogWindow() {
        val sourcesDir = locateSourcesDir()
            ?: error("could not locate android sources")
        // Wave 2 split (2026-12-23): both reveal sheets moved to
        // PairingSecretSheets.kt; the secure = true guards stay pinned
        // there (PairingScreen keeps the screen-level SecureScreenEffect).
        val pairing = File(sourcesDir, "pairing/PairingSecretSheets.kt")
        val text = pairing.readText()
        assertTrue(
            "QR reveal sheet must set secure = true so FLAG_SECURE applies to its Dialog window",
            text.contains("""EssenciaModalSheet(onDismiss = { showQrModal = false }, secure = true)"""),
        )
        assertTrue(
            "Fingerprint/ESSA2 reveal sheet must set secure = true so FLAG_SECURE applies to its Dialog window",
            text.contains("""EssenciaModalSheet(onDismiss = { showFingerprintModal = false }, secure = true)"""),
        )
    }

    @Test
    fun noHardcodedColorHexOutsideThemeTokens() {
        // Design-system rule (docs/DESIGN_SYSTEM.md): zero Color(0x...)
        // outside theme/Tokens.kt / theme/GeneratedTokens.kt, which are
        // generated from the desktop TOKENS.toml via scripts/gen_tokens.py.
        val violations = scanExcluding(
            listOf("Color(0x"),
            setOf("theme/Tokens.kt", "theme/GeneratedTokens.kt"),
        )
        assertTrue(
            "Color(0x...) hex literals must live only in theme/Tokens.kt and theme/GeneratedTokens.kt:\n" +
                violations.joinToString("\n"),
            violations.isEmpty(),
        )
    }

    @Test
    fun noBannedMaterialOrEffectApis() {
        // Design-system rule: depth comes from solid surface tiers + 1.dp
        // hairlines only — never Material colorScheme, M3 tonal/shadow
        // elevation, gradient brushes, or blur. Always use
        // EssenciaTheme.colors.
        val violations = scanExcluding(
            listOf(
                "MaterialTheme.colorScheme",
                "dynamicDarkColorScheme",
                "dynamicLightColorScheme",
                ".shadow(",
                "shadowElevation",
                "tonalElevation",
                "Brush.linearGradient",
                "Brush.radialGradient",
                "Brush.sweepGradient",
                ".blur(",
            ),
            emptySet(),
        )
        assertTrue(
            "Banned Material/effect APIs (use EssenciaTheme.colors + solid surface tiers):\n" +
                violations.joinToString("\n"),
            violations.isEmpty(),
        )
    }

    @Test
    fun noDirectUiIconDrawablesOutsideTheme() {
        // Icon-pack rule (2026-12-24 icon handout): every in-app UI glyph
        // routes through theme/EssenciaIcons.kt so the Classic and Dot
        // Matrix packs stay swappable from one place. Launcher assets
        // (ic_launcher*, ic_shortcut_*, ic_tile) are system surfaces and
        // stay direct: AppIconManager (adaptive icons) and the Quick
        // Settings tile services (EssenciaTileService, MeetingTileService).
        val violations = scanExcluding(
            listOf("R.drawable.ic_"),
            setOf(
                "theme/EssenciaIcons.kt",
                "settings/AppIconManager.kt",
                "capture/EssenciaTileService.kt",
                "capture/MeetingTileService.kt",
            ),
        )
        assertTrue(
            "UI icon drawables must route through theme/EssenciaIcons.kt " +
                "(launcher/shortcut/tile assets excepted):\n" +
                violations.joinToString("\n"),
            violations.isEmpty(),
        )
    }

    private fun scanRegexExcluding(
        regex: Regex,
        skipPaths: Set<String> = emptySet(),
    ): List<String> {
        val root = locateSourcesDir()
            ?: error("could not locate android sources from ${System.getProperty("user.dir")}")
        verifySkipPathsExist(root, skipPaths)
        return scanTextForRegex(loadKotlinSources(root), regex, skipPaths)
    }

    @Test
    fun noLegacyEssenciaCardInScreens() {
        val violations = scanRegexExcluding(Regex("""\bEssenciaCard\s*[({]"""))
        assertTrue(
            "EssenciaCard is retired; use AdwBoxedList (+ AdwRowContainer):\n" +
                violations.joinToString("\n"),
            violations.isEmpty(),
        )
    }

    @Test
    fun noLegacyEssenciaButtonOutsideAllowlist() {
        val allowlist = setOf("components/Controls.kt", "capture/ComposerContent.kt")
        val violations = scanRegexExcluding(Regex("""\bEssenciaButton\s*[({]"""), allowlist)
        assertTrue(
            "EssenciaButton is retired outside Controls.kt and pill ComposerContent.kt; use AdwButton:\n" +
                violations.joinToString("\n"),
            violations.isEmpty(),
        )
    }

    @Test
    fun noInlineEssenciaBannerOutsideAllowlist() {
        val allowlist = setOf(
            "components/Feedback.kt",
            "ScaffoldScreen.kt",
            "ScaffoldBanners.kt",
            "capture/TapeRecorderSheet.kt",
            "settings/LocalModelsPickerSheets.kt",
            "settings/SettingsLocalModelsPage.kt",
            "library/CaptureInspector.kt",
            "settings/VaultKeyBackup.kt",
            "settings/CustomEndpointForm.kt",
        )
        val violations = scanRegexExcluding(Regex("""\bEssenciaBanner\s*[({]"""), allowlist)
        assertTrue(
            "Non-modal screen errors must float via AppToasts; EssenciaBanner is allowlisted only for startup/overlay/modal-trapped errors:\n" +
                violations.joinToString("\n"),
            violations.isEmpty(),
        )

        val modalFiles = setOf(
            "capture/TapeRecorderSheet.kt",
            "settings/LocalModelsPickerSheets.kt",
            "settings/SettingsLocalModelsPage.kt",
            "library/CaptureInspector.kt",
            "settings/VaultKeyBackup.kt",
            "settings/CustomEndpointForm.kt",
        )
        val root = locateSourcesDir()
            ?: error("could not locate android sources from ${System.getProperty("user.dir")}")
        verifySkipPathsExist(root, modalFiles)
        val missingDismiss = mutableListOf<String>()
        val callPattern = Regex("""\bEssenciaBanner\s*\(""")
        modalFiles.sorted().forEach { relPath ->
            val file = File(root, relPath)
            val text = stripKotlinComments(file.readText())
            callPattern.findAll(text).forEach { match ->
                var depth = 0
                var end = match.range.last
                for (i in match.range.last until text.length) {
                    when (text[i]) {
                        '(' -> depth++
                        ')' -> {
                            depth--
                            if (depth == 0) {
                                end = i
                                break
                            }
                        }
                    }
                }
                val callArgs = text.substring(match.range.first, end + 1)
                if (!callArgs.contains("onDismiss")) {
                    val lineNo = lineNumberAt(text, match.range.first)
                    missingDismiss += "$relPath:$lineNo: EssenciaBanner call missing onDismiss"
                }
            }
        }
        assertTrue(
            "Every modal-trapped EssenciaBanner must pass onDismiss:\n" +
                missingDismiss.joinToString("\n"),
            missingDismiss.isEmpty(),
        )
    }

    @Test
    fun noEndAlignedButtonRowsInModalSheets() {
        val root = locateSourcesDir()
            ?: error("could not locate android sources from ${System.getProperty("user.dir")}")
        val pattern = Regex("""Arrangement\.spacedBy\([^)]{0,160}Alignment\.End""")
        val violations = mutableListOf<String>()
        loadKotlinSources(root).entries.sortedBy { it.key }.forEach { (relPath, raw) ->
            val text = stripKotlinComments(raw)
            if (text.contains("EssenciaModalSheet")) {
                pattern.findAll(text).forEach { match ->
                    val lineNo = lineNumberAt(text, match.range.first)
                    violations += "$relPath:$lineNo: ${match.value}"
                }
            }
        }
        assertTrue(
            "Modal sheet button rows must use equal-weight Modifier.weight(1f), never Alignment.End:\n" +
                violations.joinToString("\n"),
            violations.isEmpty(),
        )
    }

    @Test
    fun essenciaTileServiceTargetsComposerWithDisjointRequestCode() {
        val root = locateSourcesDir()
            ?: error("could not locate android sources from ${System.getProperty("user.dir")}")
        val tileFile = File(root, "capture/EssenciaTileService.kt")
        val tileText = stripKotlinComments(tileFile.readText())
        assertTrue(
            "EssenciaTileService must route through ShortcutTrampolineActivity",
            tileText.contains("ShortcutTrampolineActivity::class.java"),
        )
        assertTrue(
            "EssenciaTileService must use the shade-screenshot text action",
            tileText.contains("ACTION_SHADE_SCREENSHOT_TEXT"),
        )
        assertTrue(
            "EssenciaTileService must not target EssenciaActivity::class.java",
            !tileText.contains("EssenciaActivity::class.java"),
        )
        assertTrue(
            "EssenciaTileService must wrap locked launch with unlockAndRun(",
            tileText.contains("unlockAndRun("),
        )

        val codePattern = Regex("""\bOPEN_ACTIVITY_REQUEST_CODE\s*=\s*(\d+)""")
        val codesByFile = mutableMapOf<String, Int>()
        loadKotlinSources(root).forEach { (relPath, raw) ->
            val text = stripKotlinComments(raw)
            codePattern.find(text)?.groupValues?.get(1)?.toIntOrNull()?.let { code ->
                codesByFile[relPath] = code
            }
        }
        val tileCode = codesByFile["capture/EssenciaTileService.kt"]
            ?: error("capture/EssenciaTileService.kt must define OPEN_ACTIVITY_REQUEST_CODE")
        val captureCode = codesByFile["capture/CaptureNotification.kt"]
            ?: error("capture/CaptureNotification.kt must define OPEN_ACTIVITY_REQUEST_CODE")
        val meetingCode = codesByFile["capture/MeetingTileService.kt"]
            ?: error("capture/MeetingTileService.kt must define OPEN_ACTIVITY_REQUEST_CODE")
        assertTrue(
            "EssenciaTileService request code ($tileCode) must differ from CaptureNotification ($captureCode) and MeetingTileService ($meetingCode)",
            tileCode != captureCode && tileCode != meetingCode,
        )
        val duplicates = codesByFile.entries
            .groupBy({ it.value }, { it.key })
            .filterValues { it.size > 1 }
        assertTrue(
            "OPEN_ACTIVITY_REQUEST_CODE values must be unique across files: $duplicates",
            duplicates.isEmpty(),
        )
    }

    @Test
    fun captureNotificationUsesActivityPendingIntents() {
        val root = locateSourcesDir()
            ?: error("could not locate android sources from ${System.getProperty("user.dir")}")
        val text = stripKotlinComments(
            File(root, "capture/CaptureNotification.kt").readText(),
        )
        assertTrue(
            "CaptureNotification must not use broadcast PendingIntents " +
                "(they leave the shade open over the screenshot)",
            !text.contains("PendingIntent.getBroadcast("),
        )
        assertTrue(
            "CaptureNotification actions must be activity PendingIntents",
            text.contains("PendingIntent.getActivity("),
        )
        assertTrue(
            "CaptureNotification must offer the Tape action",
            text.contains("\"Tape\""),
        )
        assertTrue(
            "CaptureNotification must not offer an Open action " +
                "(the body tap opens Essencia)",
            !text.contains("\"Open\""),
        )
    }

    @Test
    fun lanMutableWarningHasSingleOwner() {
        // ADR-0106 LAN+mutable warning copy lives as a pinned toast in
        // LocalApiUiParts.kt only; the const stays declared in
        // LocalApiStore.kt (unqualified) — no duplicate copy strings at
        // call sites.
        val violations = scanExcluding(
            listOf("LocalApiRules.LAN_MUTABLE_WARNING"),
            setOf("localapi/LocalApiUiParts.kt"),
        )
        assertTrue(
            "LocalApiRules.LAN_MUTABLE_WARNING may only be referenced in localapi/LocalApiUiParts.kt:\n" +
                violations.joinToString("\n"),
            violations.isEmpty(),
        )
    }

    @Test
    fun guardSelfTestCatchesMultilineCalls() {
        val sample = mapOf(
            "screens/Bad.kt" to """
                fun demo() {
                    EssenciaButton
                        (label = "Old")
                    EssenciaBanner
                    (message = "Bad")
                }
            """.trimIndent(),
        )
        val buttonHits = scanTextForRegex(sample, Regex("""\bEssenciaButton\s*[({]"""))
        val bannerHits = scanTextForRegex(sample, Regex("""\bEssenciaBanner\s*[({]"""))
        assertEquals(1, buttonHits.size)
        assertTrue(buttonHits[0].startsWith("screens/Bad.kt:2:"))
        assertEquals(1, bannerHits.size)
        assertTrue(bannerHits[0].startsWith("screens/Bad.kt:4:"))
    }

    @Test
    fun guardSelfTestIgnoresCommentsAndPreservesUrlsAndTrailingCode() {
        val raw = """
            // EssenciaButton(label = "line comment")
            /* EssenciaBanner(
               message = "block comment"
            ) */
            val url = "https://example.com" /* inline comment */ ; EssenciaButton(label = "live")
        """.trimIndent()
        val stripped = stripKotlinComments(raw)
        assertTrue(stripped.contains("\"https://example.com\""))
        assertFalse(stripped.contains("line comment"))
        assertFalse(stripped.contains("block comment"))
        val buttonHits = scanTextForRegex(mapOf("a.kt" to raw), Regex("""\bEssenciaButton\s*[({]"""))
        val bannerHits = scanTextForRegex(mapOf("a.kt" to raw), Regex("""\bEssenciaBanner\s*[({]"""))
        assertEquals(1, buttonHits.size)
        assertTrue(buttonHits[0].startsWith("a.kt:5:"))
        assertTrue(bannerHits.isEmpty())
    }

    @Test
    fun guardSelfTestAllowlistIsPathScoped() {
        val files = mapOf(
            "settings/AppIconManager.kt" to "val ok = R.drawable.ic_launcher",
            "other/AppIconManager.kt" to "val bad = R.drawable.ic_launcher",
        )
        val hits = scanTextForNeedles(
            files,
            listOf("R.drawable.ic_"),
            skipPaths = setOf("settings/AppIconManager.kt"),
        )
        assertEquals(1, hits.size)
        assertTrue(hits[0].startsWith("other/AppIconManager.kt:1:"))
    }

    @Test
    fun guardSelfTestRejectsMissingAllowlistPath() {
        val root = locateSourcesDir()
            ?: error("could not locate android sources from ${System.getProperty("user.dir")}")
        try {
            verifySkipPathsExist(root, setOf("does/not/Exist.kt"))
            fail("expected verifySkipPathsExist to fail on a nonexistent path")
        } catch (_: AssertionError) {
            // Expected.
        }
    }
}
