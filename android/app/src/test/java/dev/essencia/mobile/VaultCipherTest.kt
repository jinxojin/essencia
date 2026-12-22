package dev.essencia.mobile

import dev.essencia.mobile.identity.VaultCipher
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

class VaultCipherTest {

    // Test-only key derivation (never in production code paths).
    private fun testKey(): SecretKeySpec {
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val key = factory.generateSecret(
            PBEKeySpec("test-passphrase".toCharArray(), byteArrayOf(1, 2, 3, 4), 1000, 256),
        )
        return SecretKeySpec(key.encoded, "AES")
    }

    @Test
    fun encryptDecryptRoundTrips() {
        val cipher = VaultCipher(testKey())
        val plaintext = "vault-key-material".toByteArray(Charsets.UTF_8)
        val stored = cipher.encrypt(plaintext)
        assertFalse(stored.contains("vault-key-material"))
        assertArrayEquals(plaintext, cipher.decrypt(stored))
    }

    @Test
    fun wrongKeyFailsAuthentication() {
        val stored = VaultCipher(testKey()).encrypt(byteArrayOf(1, 2, 3, 4, 5))
        val other = VaultCipher(
            SecretKeySpec(ByteArray(32) { 9 }, "AES"),
        )
        assertThrows(Exception::class.java) { other.decrypt(stored) }
    }

    @Test
    fun wrongKeyFailureIsGeneralSecurityException() {
        // DeviceIdentityStore.load() catches exactly GeneralSecurityException
        // to fail closed (2026-12-22 security). A wrong or rotated Keystore
        // key must land in that catch, never escape as an unrelated type
        // and never read as "first run" (which would mint a replacement
        // key over captures sealed under the old one).
        val stored = VaultCipher(testKey()).encrypt("vault-key-material".toByteArray())
        val other = VaultCipher(SecretKeySpec(ByteArray(32) { 9 }, "AES"))
        assertThrows(java.security.GeneralSecurityException::class.java) {
            other.decrypt(stored)
        }
    }

    @Test
    fun tamperedCiphertextFailsAuthentication() {
        val cipher = VaultCipher(testKey())
        val stored = cipher.encrypt("secret".toByteArray(Charsets.UTF_8))
        val tampered = stored.dropLast(2) + "AA"
        assertThrows(Exception::class.java) { cipher.decrypt(tampered) }
    }
}
