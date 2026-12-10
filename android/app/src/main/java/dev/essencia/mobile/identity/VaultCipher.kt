package dev.essencia.mobile.identity

import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * AES-GCM encryption for device secret / vault key material at rest.
 *
 * Pure `javax.crypto` (no Android APIs) so it is JVM-unit-testable; in the
 * app the [SecretKey] comes from the Android Keystore and never leaves
 * hardware-backed storage. Stored form is `base64(iv):base64(ciphertext)`.
 * Tampering or a wrong key fails GCM authentication on decrypt.
 */
class VaultCipher(private val key: SecretKey) {

    fun encrypt(plaintext: ByteArray): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val ciphertext = cipher.doFinal(plaintext)
        val encoder = Base64.getEncoder()
        return encoder.encodeToString(cipher.iv) + ":" + encoder.encodeToString(ciphertext)
    }

    fun decrypt(stored: String): ByteArray {
        val separator = stored.indexOf(':')
        require(separator > 0) { "malformed vault ciphertext" }
        val decoder = Base64.getDecoder()
        val iv = decoder.decode(stored.substring(0, separator))
        val ciphertext = decoder.decode(stored.substring(separator + 1))
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        return cipher.doFinal(ciphertext)
    }

    private companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val TAG_BITS = 128
    }
}
