package dev.essencia.mobile

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Mechanical enforcement of the compose-design skill §0: no hardcoded hex,
 * shadows/elevation, gradients, blur, or stock Material color calls in
 * hand-written Kotlin under `dev/essencia/mobile/` (theme/Tokens.kt and the
 * generated theme/GeneratedTokens.kt are the only places hex literals may
 * live; generated `uniffi/` is not scanned).
 */
class DesignRulesTest {

    private val banned = listOf(
        "Color(0x",
        ".shadow(",
        "shadowElevation",
        "tonalElevation",
        "Brush.linearGradient",
        "Brush.radialGradient",
        "Brush.sweepGradient",
        ".blur(",
        "MaterialTheme.colorScheme",
        "dynamicDarkColorScheme",
        "dynamicLightColorScheme",
    )

    /** theme/Tokens.kt (mobile-only tokens) + generated theme/GeneratedTokens.kt. */
    private val HEX_LITERALS_ALLOWED_FILES = setOf("Tokens.kt", "GeneratedTokens.kt")

    private fun locateSourcesDir(): File? {
        var dir: File? = File(System.getProperty("user.dir"))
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

    @Test
    fun noBannedPatternsInHandWrittenKotlin() {
        val root = locateSourcesDir()
            ?: error("could not locate android sources from ${System.getProperty("user.dir")}")
        val violations = mutableListOf<String>()
        root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" && it.name !in HEX_LITERALS_ALLOWED_FILES }
            .forEach { file ->
                file.readLines().forEachIndexed { index, line ->
                    for (pattern in banned) {
                        if (line.contains(pattern)) {
                            violations += "${file.path}:${index + 1}: '$pattern' in: ${line.trim()}"
                        }
                    }
                }
            }
        assertTrue(
            "Design §0 violations:\n" + violations.joinToString("\n"),
            violations.isEmpty(),
        )
    }
}
