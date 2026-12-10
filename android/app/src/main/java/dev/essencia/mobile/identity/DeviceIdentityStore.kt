package dev.essencia.mobile.identity

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * Persisted device identity + vault key (PRINCIPLES §6): the device id is
 * stored in plain preferences (it is public pairing material), while the
 * device secret, vault key, and endpoint secret exist in preferences only
 * as AES-GCM ciphertext under an Android Keystore key. Secrets never
 * touch disk in the clear and never enter the database.
 *
 * Backup exclusion (manifest `dataExtractionRules`) covers this file too.
 */
data class StoredIdentity(
    val deviceId: String,
    val secretKeyBase64: String,
    val vaultKeyBase64: String,
    /** iroh endpoint secret (ADR-0006 §5); empty on pre-slice-6 installs
     *  until first launch generates and persists one. */
    val endpointSecretBase64: String = "",
)

class DeviceIdentityStore(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): StoredIdentity? {
        val deviceId = prefs.getString(KEY_DEVICE_ID, null) ?: return null
        val secretEnc = prefs.getString(KEY_SECRET_ENC, null) ?: return null
        val vaultEnc = prefs.getString(KEY_VAULT_ENC, null) ?: return null
        val cipher = VaultCipher(keystoreKey())
        val endpointEnc = prefs.getString(KEY_ENDPOINT_ENC, null)
        return StoredIdentity(
            deviceId = deviceId,
            secretKeyBase64 = cipher.decrypt(secretEnc).toString(Charsets.UTF_8),
            vaultKeyBase64 = cipher.decrypt(vaultEnc).toString(Charsets.UTF_8),
            endpointSecretBase64 = endpointEnc?.let {
                cipher.decrypt(it).toString(Charsets.UTF_8)
            } ?: "",
        )
    }

    fun save(identity: StoredIdentity) {
        val cipher = VaultCipher(keystoreKey())
        prefs.edit()
            .putString(KEY_DEVICE_ID, identity.deviceId)
            .putString(
                KEY_SECRET_ENC,
                cipher.encrypt(identity.secretKeyBase64.toByteArray(Charsets.UTF_8)),
            )
            .putString(
                KEY_VAULT_ENC,
                cipher.encrypt(identity.vaultKeyBase64.toByteArray(Charsets.UTF_8)),
            )
            .putString(
                KEY_ENDPOINT_ENC,
                cipher.encrypt(identity.endpointSecretBase64.toByteArray(Charsets.UTF_8)),
            )
            .commit()
    }

    private fun keystoreKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE_ANDROID)
        keyStore.load(null)
        (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let {
            return it.secretKey
        }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_ANDROID)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val KEYSTORE_ANDROID = "AndroidKeyStore"
        const val KEY_ALIAS = "essencia_vault_key"
        const val PREFS_NAME = "essencia_identity"
        const val KEY_DEVICE_ID = "device_id"
        const val KEY_SECRET_ENC = "secret_key_b64.enc"
        const val KEY_VAULT_ENC = "vault_key_b64.enc"
        const val KEY_ENDPOINT_ENC = "endpoint_secret_b64.enc"
    }
}
