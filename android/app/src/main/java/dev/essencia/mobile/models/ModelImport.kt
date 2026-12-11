package dev.essencia.mobile.models

/**
 * Custom model file validation (ADR-0008 §4): magic-byte sniffing for
 * GGUF and whisper.cpp ggml files. Pure/JVM-testable.
 */
enum class CustomModelKind { GGUF, WHISPER_BIN }

object ModelImport {

    /** Detects the model kind from the first bytes of a file, or null. */
    fun detectKind(header: ByteArray): CustomModelKind? = when {
        isGguf(header) -> CustomModelKind.GGUF
        isWhisperBin(header) -> CustomModelKind.WHISPER_BIN
        else -> null
    }

    /** GGUF files start with the ASCII magic `GGUF`. */
    fun isGguf(header: ByteArray): Boolean =
        header.size >= 4 &&
            header[0] == 'G'.code.toByte() &&
            header[1] == 'G'.code.toByte() &&
            header[2] == 'U'.code.toByte() &&
            header[3] == 'F'.code.toByte()

    /**
     * whisper.cpp (.bin) files start with the ggml magic 0x67676d6c.
     * Stored little-endian that is `ggml` reversed in memory
     * (6c 6d 67 67); some writers emit ASCII order — accept both.
     */
    fun isWhisperBin(header: ByteArray): Boolean {
        if (header.size < 4) return false
        val le = header[0] == 0x6c.toByte() && header[1] == 0x6d.toByte() &&
            header[2] == 0x67.toByte() && header[3] == 0x67.toByte()
        val be = header[0] == 'g'.code.toByte() && header[1] == 'g'.code.toByte() &&
            header[2] == 'm'.code.toByte() && header[3] == 'l'.code.toByte()
        return le || be
    }

    /** Task/kind pairing rules (ADR-0008 §4): GGUF serves text/vision,
     *  whisper bins serve speech only. */
    fun kindSupportsTask(kind: CustomModelKind, task: ModelTask): Boolean = when (kind) {
        CustomModelKind.GGUF -> task == ModelTask.TEXT || task == ModelTask.VISION
        CustomModelKind.WHISPER_BIN -> task == ModelTask.SPEECH
    }

    /** Safe storage file name for an imported model (no path traversal,
     *  no surprises from picker display names). */
    fun safeFileName(displayName: String?): String {
        val cleaned = (displayName ?: "model")
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .trim('.', '_')
        return cleaned.ifEmpty { "model" }
    }
}
