package dev.essencia.mobile.localapi

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dev.essencia.mobile.identity.VaultCipher
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/** Bind scope for the local API listener (ADR-0105 phase 2b). */
enum class LocalApiBindMode {
    /** Loopback only — reachable via `adb forward` from a desktop. */
    LOOPBACK,

    /** All interfaces — reachable from trusted Wi-Fi / Tailscale. */
    LAN,
}

/**
 * Pure, JVM-testable rules for the local API config and access surface
 * (ADR-0105 phases 2b/3, extended by ADR-0106): bind-address formatting,
 * port validation, token masking, the copyable MCP endpoint URL, and
 * the opt-in scope display rules. ADR-0106 adds three mutable scopes —
 * `write`, `update`, `delete` — every one default OFF, so the default
 * configuration is still the v1 read-only contract ([isReadOnly]).
 */
object LocalApiRules {

    /** Default TCP port (matches the ADR-0105 loopback example). */
    const val DEFAULT_PORT = 8765
    const val MIN_PORT = 1024
    const val MAX_PORT = 65535

    /** The server is off until the user explicitly starts it. */
    const val DEFAULT_ENABLED = false

    /** LAN snippet host: the phone has no stable public address, so the
     *  copyable JSON keeps a clear placeholder the user fills in. */
    const val LAN_HOST_PLACEHOLDER = "<phone-ip-or-tailscale-ip>"

    fun isValidPort(port: Int): Boolean = port in MIN_PORT..MAX_PORT

    /** True when no mutable scope is enabled (the v1 contract). */
    fun isReadOnly(write: Boolean, update: Boolean, delete: Boolean): Boolean =
        !write && !update && !delete

    /** Enabled scope names in canonical order (read first). */
    fun scopeNames(write: Boolean, update: Boolean, delete: Boolean): List<String> =
        buildList {
            add("READ")
            if (write) add("WRITE")
            if (update) add("UPDATE")
            if (delete) add("DELETE")
        }

    /** Status chip label: READ-ONLY when nothing mutable is on,
     *  FULL ACCESS when all three are, otherwise the canonical
     *  "READ · WRITE · …" list. */
    fun scopeChipLabel(write: Boolean, update: Boolean, delete: Boolean): String = when {
        isReadOnly(write, update, delete) -> "READ-ONLY"
        write && update && delete -> "FULL ACCESS"
        else -> scopeNames(write, update, delete).joinToString(" · ")
    }

    /** One-line Permissions summary: what clients may do right now. */
    fun scopeSummary(write: Boolean, update: Boolean, delete: Boolean): String =
        if (isReadOnly(write, update, delete)) {
            "Reads only. Enable a scope below to let clients create, " +
                "change, or delete vault data."
        } else {
            "Enabled: ${scopeNames(write, update, delete).joinToString(", ").lowercase()}."
        }

    /** Listener bind host per mode: loopback vs all interfaces. */
    fun bindHost(mode: LocalApiBindMode): String = when (mode) {
        LocalApiBindMode.LOOPBACK -> "127.0.0.1"
        LocalApiBindMode.LAN -> "0.0.0.0"
    }

    /** Full "host:port" bind address handed to the FFI `start`. */
    fun bindAddress(mode: LocalApiBindMode, port: Int): String =
        "${bindHost(mode)}:$port"

    /** Host shown in the MCP snippet: the real loopback host, or the
     *  placeholder for LAN/Tailscale (no zero-permission IP detection —
     *  a clear placeholder beats a wrong guess). */
    fun snippetHost(mode: LocalApiBindMode): String = when (mode) {
        LocalApiBindMode.LOOPBACK -> bindHost(mode)
        LocalApiBindMode.LAN -> LAN_HOST_PLACEHOLDER
    }

    /** Masked token display: bullet bulk + last 4 chars (tabular mono
     *  renders it); never the full secret in normal UI state. */
    fun maskToken(token: String): String =
        if (token.length <= 4) "••••" else "••••••••${token.takeLast(4)}"

    /** Client-agnostic MCP Streamable HTTP endpoint URL. */
    fun mcpEndpointUrl(host: String, port: Int): String =
        "http://$host:$port/mcp"
}

/** One local API configuration snapshot (persisted, non-secret). The
 *  three scope flags (ADR-0106) are all default OFF: the persisted
 *  default is byte-for-byte the v1 read-only contract. */
data class LocalApiSettings(
    val enabled: Boolean = LocalApiRules.DEFAULT_ENABLED,
    val bindMode: LocalApiBindMode = LocalApiBindMode.LOOPBACK,
    val port: Int = LocalApiRules.DEFAULT_PORT,
    /** `create_capture` / `create_task` / `create_collection`. */
    val writeEnabled: Boolean = false,
    /** `update_*` / `rename_collection` / `restore_capture`. */
    val updateEnabled: Boolean = false,
    /** `trash_capture` / `delete_task` / `delete_collection`. */
    val deleteEnabled: Boolean = false,
)

/**
 * Local API config + bearer token persistence (ADR-0105 phase 2b):
 * non-secret settings (enabled/bind mode/port) live in plain
 * SharedPreferences, while the 256-bit bearer token exists only as
 * AES-GCM ciphertext under a dedicated Android Keystore key — the exact
 * pattern of `DeviceIdentityStore`. The token is never written in the
 * clear, never enters the database, and is never logged. Backup
 * exclusion (manifest `dataExtractionRules`) covers this file too.
 */
class LocalApiStore(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Current settings; corrupt/invalid stored values normalize to defaults. */
    fun loadSettings(): LocalApiSettings {
        val mode = prefs.getString(KEY_BIND_MODE, null)
            ?.let { name -> LocalApiBindMode.entries.firstOrNull { it.name == name } }
            ?: LocalApiBindMode.LOOPBACK
        val port = prefs.getInt(KEY_PORT, LocalApiRules.DEFAULT_PORT)
        return LocalApiSettings(
            enabled = prefs.getBoolean(KEY_ENABLED, LocalApiRules.DEFAULT_ENABLED),
            bindMode = mode,
            port = if (LocalApiRules.isValidPort(port)) port else LocalApiRules.DEFAULT_PORT,
            writeEnabled = prefs.getBoolean(KEY_WRITE, false),
            updateEnabled = prefs.getBoolean(KEY_UPDATE, false),
            deleteEnabled = prefs.getBoolean(KEY_DELETE, false),
        )
    }

    fun saveSettings(settings: LocalApiSettings) {
        prefs.edit()
            .putBoolean(KEY_ENABLED, settings.enabled)
            .putString(KEY_BIND_MODE, settings.bindMode.name)
            .putInt(KEY_PORT, settings.port)
            .putBoolean(KEY_WRITE, settings.writeEnabled)
            .putBoolean(KEY_UPDATE, settings.updateEnabled)
            .putBoolean(KEY_DELETE, settings.deleteEnabled)
            .commit()
    }

    /** The stored bearer token, or null when absent or undecryptable
     *  (a Keystore key loss degrades to "regenerate", never a crash). */
    fun loadToken(): String? {
        val encrypted = prefs.getString(KEY_TOKEN_ENC, null) ?: return null
        return runCatching {
            VaultCipher(keystoreKey()).decrypt(encrypted).toString(Charsets.UTF_8)
        }.getOrNull()
    }

    /** Persists the token Keystore-encrypted. [token] comes from
     *  `generateLocalApiToken()` and must not be logged by callers. */
    fun saveToken(token: String) {
        prefs.edit()
            .putString(
                KEY_TOKEN_ENC,
                VaultCipher(keystoreKey()).encrypt(token.toByteArray(Charsets.UTF_8)),
            )
            .commit()
    }

    fun clearToken() {
        prefs.edit().remove(KEY_TOKEN_ENC).commit()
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
        const val KEY_ALIAS = "essencia_local_api_token"
        const val PREFS_NAME = "essencia_local_api"
        const val KEY_ENABLED = "enabled"
        const val KEY_BIND_MODE = "bind_mode"
        const val KEY_PORT = "port"
        const val KEY_WRITE = "scope_write"
        const val KEY_UPDATE = "scope_update"
        const val KEY_DELETE = "scope_delete"
        const val KEY_TOKEN_ENC = "bearer_token.enc"
    }
}