package dev.essencia.mobile

import org.junit.Assert.assertTrue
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

    private fun scan(needle: String, skipFileName: String? = null): List<String> {
        val root = locateSourcesDir()
            ?: error("could not locate android sources from ${System.getProperty("user.dir")}")
        val violations = mutableListOf<String>()
        root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { it.name != skipFileName }
            .forEach { file ->
                file.readLines().forEachIndexed { index, line ->
                    if (line.contains(needle)) {
                        violations += "${file.path}:${index + 1}: ${line.trim()}"
                    }
                }
            }
        return violations
    }

    @Test
    fun noDirectLitePackChecksOutsideRegistry() {
        val violations = scan("isPackActive(\"lite\")", skipFileName = "ModelRegistry.kt")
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
}
