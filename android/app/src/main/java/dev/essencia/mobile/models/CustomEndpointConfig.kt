package dev.essencia.mobile.models

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dev.essencia.mobile.identity.VaultCipher
import java.net.URI
import java.security.KeyStore
import java.util.Locale
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * Configuration for an opt-in OpenAI-compatible custom AI endpoint
 * (`/v1/chat/completions`, optional Bearer API key, optional Vision).
 *
 * Pure value type — no Android APIs so validation and URL handling are
 * JVM-unit-testable. The API key is never stored here; it lives only
 * in [CustomEndpointStore] encrypted under the Android Keystore.
 */
data class CustomEndpointConfig(
    val baseUrl: String = "",
    val modelId: String = "",
    val supportsVision: Boolean = true,
) {
    val isConfigured: Boolean
        get() = validate() == null

    /** Trimmed base URL with trailing `/` and any pasted `/chat/completions` suffix removed. */
    fun normalizedBaseUrl(): String {
        var trimmed = baseUrl.trim().trimEnd('/')
        if (trimmed.endsWith(CHAT_COMPLETIONS_SUFFIX, ignoreCase = true)) {
            trimmed = trimmed.dropLast(CHAT_COMPLETIONS_SUFFIX.length).trimEnd('/')
        }
        return trimmed
    }

    /** Full Chat Completions endpoint URL. */
    fun chatCompletionsUrl(): String = "${normalizedBaseUrl()}$CHAT_COMPLETIONS_SUFFIX"

    /** Host (plus non-default port) for compact UI meta labels. */
    fun hostLabel(): String {
        val uri = parseUriOrNull() ?: return normalizedBaseUrl()
        val host = uri.host?.takeIf { it.isNotBlank() } ?: return normalizedBaseUrl()
        val port = uri.port
        val defaultPort = when (uri.scheme?.lowercase(Locale.ROOT)) {
            "https" -> 443
            "http" -> 80
            else -> -1
        }
        return if (port > 0 && port != defaultPort) "$host:$port" else host
    }

    /** True iff the URL points at loopback (`localhost`, `127.0.0.1`, or `::1`). */
    fun isLocalhost(): Boolean {
        val host = parseUriOrNull()?.host?.lowercase(Locale.ROOT) ?: return false
        return host == "localhost" || host == "127.0.0.1" || host == "::1" || host == "[::1]"
    }

    /** True iff the host is loopback, an RFC1918 LAN address (10/8,
     *  172.16/12, 192.168/16), a CGNAT/Tailscale address (100.64/10),
     *  or a `.local` mDNS name (private LAN/Tailscale HTTP slice,
     *  2026-12-27). Public hosts stay HTTPS-only. */
    fun isPrivateNetworkHost(): Boolean {
        val host = parseUriOrNull()?.host?.lowercase(Locale.ROOT) ?: return false
        if (host.isEmpty()) return false
        if (host == "localhost" || host == "::1" || host == "[::1]") return true
        if (host.endsWith(".local")) return true
        return isPrivateIPv4(host)
    }

    /** Plain decimal IPv4 range check. Anything that is not four dotted
     *  0–255 octets is public — userinfo cannot spoof the host, since
     *  `URI` parses the part after `@` as the host (see
     *  `ModelDownloader.requireHttpsUrl`). */
    private fun isPrivateIPv4(host: String): Boolean {
        val parts = host.split('.')
        if (parts.size != 4) return false
        val octets = IntArray(4)
        for (index in parts.indices) {
            val octet = parts[index].toIntOrNull() ?: return false
            if (octet < 0 || octet > 255) return false
            octets[index] = octet
        }
        return when (octets[0]) {
            10 -> true                          // 10.0.0.0/8
            127 -> true                         // 127.0.0.0/8 loopback
            172 -> octets[1] in 16..31          // 172.16.0.0/12
            192 -> octets[1] == 168             // 192.168.0.0/16
            100 -> octets[1] in 64..127         // 100.64.0.0/10 CGNAT/Tailscale
            else -> false
        }
    }

    /** Returns a user-facing validation error, or null when valid and ready. */
    fun validate(): String? {
        val urlError = validateUrl()
        if (urlError != null) return urlError
        if (modelId.trim().isEmpty()) return "Enter a model name."
        return null
    }

    /** Validates only the base URL (useful for inline feedback while typing).
     *  HTTPS is required for public hosts; plain HTTP is allowed for
     *  loopback, RFC1918 LAN, CGNAT/Tailscale, and `.local` hosts only.
     *  User info, a query, and a fragment are always rejected: credentials
     *  belong in the API-key field, and the driver appends its own path. */
    fun validateUrl(): String? {
        val normalized = normalizedBaseUrl()
        if (normalized.isEmpty()) return "Enter an endpoint URL."
        val uri = parseUriOrNull() ?: return "Enter a valid URL."
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        val host = uri.host
        if (scheme.isNullOrBlank() || host.isNullOrBlank()) {
            return "Enter a valid URL."
        }
        if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) {
            return URL_PARTS_ERROR
        }
        return when {
            scheme == "https" -> null
            scheme == "http" && isPrivateNetworkHost() -> null
            else -> PUBLIC_HOST_HTTP_ERROR
        }
    }

    private fun parseUriOrNull(): URI? = runCatching {
        URI(normalizedBaseUrl())
    }.getOrNull()

    private companion object {
        const val CHAT_COMPLETIONS_SUFFIX = "/chat/completions"

        /** Cause + next action for user info, a query, or a fragment. */
        const val URL_PARTS_ERROR =
            "Remove the user name, query, and fragment from the URL."

        /** Cause + next action for a public host on plain HTTP. */
        const val PUBLIC_HOST_HTTP_ERROR =
            "Use https:// for public hosts. http:// is allowed for localhost, LAN and Tailscale addresses only."
    }
}

/**
 * Persistence for [CustomEndpointConfig] plus its optional API key.
 *
 * Non-secret fields live in private SharedPreferences excluded from
 * Android backup/device transfer. The API key is encrypted at rest
 * with AES-256-GCM under an Android Keystore key via [VaultCipher]
 * (mirroring `DeviceIdentityStore`) and is never logged.
 */
object CustomEndpointStore {

    private const val PREFS_NAME = "essencia_custom_endpoint"
    private const val KEY_BASE_URL = "base_url"
    private const val KEY_MODEL_ID = "model_id"
    private const val KEY_SUPPORTS_VISION = "supports_vision"
    private const val KEY_API_KEY_ENC = "api_key.enc"

    private const val KEYSTORE_ANDROID = "AndroidKeyStore"
    private const val KEY_ALIAS = "essencia_custom_endpoint_key"

    fun load(context: Context): CustomEndpointConfig {
        val prefs = prefs(context)
        return CustomEndpointConfig(
            baseUrl = prefs.getString(KEY_BASE_URL, "").orEmpty().trim(),
            modelId = prefs.getString(KEY_MODEL_ID, "").orEmpty().trim(),
            supportsVision = prefs.getBoolean(KEY_SUPPORTS_VISION, true),
        )
    }

    fun save(context: Context, config: CustomEndpointConfig) {
        prefs(context).edit()
            .putString(KEY_BASE_URL, config.normalizedBaseUrl())
            .putString(KEY_MODEL_ID, config.modelId.trim())
            .putBoolean(KEY_SUPPORTS_VISION, config.supportsVision)
            .commit()
    }

    fun hasApiKey(context: Context): Boolean =
        !prefs(context).getString(KEY_API_KEY_ENC, null).isNullOrEmpty()

    /** Returns the decrypted API key, or `""` if absent or unreadable. Never throws. */
    fun loadApiKey(context: Context): String {
        val enc = prefs(context).getString(KEY_API_KEY_ENC, null) ?: return ""
        return runCatching {
            VaultCipher(keystoreKey()).decrypt(enc).toString(Charsets.UTF_8)
        }.getOrDefault("")
    }

    fun saveApiKey(context: Context, apiKey: String) {
        val trimmed = apiKey.trim()
        if (trimmed.isEmpty()) {
            clearApiKey(context)
            return
        }
        val cipher = VaultCipher(keystoreKey())
        prefs(context).edit()
            .putString(
                KEY_API_KEY_ENC,
                cipher.encrypt(trimmed.toByteArray(Charsets.UTF_8)),
            )
            .commit()
    }

    fun clearApiKey(context: Context) {
        prefs(context).edit().remove(KEY_API_KEY_ENC).commit()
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

    private fun prefs(context: Context) = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
