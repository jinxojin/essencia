package dev.essencia.mobile.localapi

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dev.essencia.mobile.identity.VaultCipher
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.KeyStore
import java.util.Collections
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

    /** ADR-0106 LAN+mutable warning copy — floats as a pinned toast
     *  with a Close action on both the Settings page and the
     *  onboarding Permissions box (2026-12-22 maintainer request). */
    const val LAN_MUTABLE_WARNING =
        "LAN bind with mutable scopes is on: devices on the network can " +
            "create, change, or delete vault data with the token. Switch " +
            "bind to Loopback or turn a scope off to lock it down."

    /** Default TCP port (matches the ADR-0105 loopback example). */
    const val DEFAULT_PORT = 8765
    const val MIN_PORT = 1024
    const val MAX_PORT = 65535

    /** LAN snippet host: the phone has no stable public address, so the
     *  copyable JSON keeps a clear placeholder the user fills in. */
    const val LAN_HOST_PLACEHOLDER = "<phone-ip-or-tailscale-ip>"

    /** A discovered IPv4 host tagged with the interface that carries it,
     *  so selection can prefer Tailscale tunnels and Wi-Fi/Ethernet LAN
     *  over carrier (cellular) data interfaces. */
    data class DetectedIpv4(val interfaceName: String, val host: String)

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

    /** Host shown in the MCP snippet. Loopback is exact; LAN uses the
     *  first detected Tailscale address, then a private LAN address, and
     *  only falls back to the placeholder when neither exists. The
     *  wildcard bind address `0.0.0.0` is never a client host. */
    fun snippetHost(mode: LocalApiBindMode, addresses: List<String> = emptyList()): String =
        when (mode) {
            LocalApiBindMode.LOOPBACK -> bindHost(mode)
            LocalApiBindMode.LAN -> pickLanHost(addresses)
        }

    /** Interface-aware snippet host: same contract as [snippetHost], but
     *  selection runs over [DetectedIpv4] entries so cellular interfaces
     *  never win and tunnels/LAN interfaces are prioritized. */
    fun snippetHostFromEntries(
        mode: LocalApiBindMode,
        entries: List<DetectedIpv4> = emptyList(),
    ): String =
        when (mode) {
            LocalApiBindMode.LOOPBACK -> bindHost(mode)
            LocalApiBindMode.LAN -> pickLanHostFromEntries(entries)
        }

    /** Tailscale uses the CGNAT range `100.64.0.0/10`. */
    fun isTailscaleIpv4(host: String): Boolean {
        val parts = ipv4Parts(host) ?: return false
        return parts[0] == 100 && parts[1] in 64..127
    }

    /** RFC-1918 private LAN ranges: `10.0.0.0/8`, `172.16.0.0/12`, and
     *  `192.168.0.0/16`. */
    fun isPrivateLanIpv4(host: String): Boolean {
        val parts = ipv4Parts(host) ?: return false
        return when (parts[0]) {
            10 -> true
            172 -> parts[1] in 16..31
            192 -> parts[1] == 168
            else -> false
        }
    }

    /** Cellular (carrier data) interfaces are never a reachable client
     *  host — their addresses (including carrier CGNAT `100.64.0.0/10`)
     *  are unusable from a desktop. Android names include `rmnet_data*`,
     *  `v4-rmnet*`, `ccmni*`, `pdp_*`, `wwan*`, `seth_lte*`, `epdg*`,
     *  and `ims*` (matched case-insensitively by prefix). */
    fun isCellularInterface(interfaceName: String): Boolean =
        CELLULAR_INTERFACE_PREFIXES.any { interfaceName.lowercase().startsWith(it) }

    /** VPN/tunnel interfaces (Tailscale `tun0`/`tailscale*`, WireGuard
     *  `wg*`, `tap*`) — the strongest preferred family for the snippet. */
    fun isTunnelInterface(interfaceName: String): Boolean =
        TUNNEL_INTERFACE_PREFIXES.any { interfaceName.lowercase().startsWith(it) }

    /** Local-area interfaces (Wi-Fi `wlan*`, Ethernet `eth*`/`en*`,
     *  hotspot `ap*`) — the fallback family when no tunnel exists. */
    fun isLanInterface(interfaceName: String): Boolean =
        LAN_INTERFACE_PREFIXES.any { interfaceName.lowercase().startsWith(it) }

    /** Zero-permission host discovery. Android needs no runtime permission
     *  for `NetworkInterface`; enumeration is deliberately defensive and
     *  excludes loopback, inactive interfaces, cellular data
     *  interfaces, and the wildcard address. */
    fun detectLocalIpv4Entries(): List<DetectedIpv4> = runCatching {
        Collections.list(NetworkInterface.getNetworkInterfaces())
            .asSequence()
            .filter { network -> network.isUp && !network.isLoopback }
            .filter { network -> !isCellularInterface(network.name.orEmpty()) }
            .flatMap { network ->
                Collections.list(network.inetAddresses).asSequence()
                    .filterIsInstance<Inet4Address>()
                    .mapNotNull { address ->
                        address.hostAddress?.let { host ->
                            DetectedIpv4(network.name.orEmpty(), host)
                        }
                    }
            }
            .filter { entry -> entry.host != bindHost(LocalApiBindMode.LAN) }
            .distinctBy { entry -> entry.host }
            .toList()
    }.getOrDefault(emptyList())

    /** String-only compatibility view of [detectLocalIpv4Entries]. */
    fun detectLocalIpv4Addresses(): List<String> =
        detectLocalIpv4Entries().map { entry -> entry.host }

    /** Preferred client host: Tailscale first, private LAN second, clear
     *  placeholder last. Never returns `0.0.0.0` or a loopback address. */
    fun pickLanHost(addresses: List<String>): String {
        val usable = addresses.filter { host ->
            host != bindHost(LocalApiBindMode.LAN) && !host.startsWith("127.")
        }
        return usable.firstOrNull { host -> isTailscaleIpv4(host) }
            ?: usable.firstOrNull { host -> isPrivateLanIpv4(host) }
            ?: LAN_HOST_PLACEHOLDER
    }

    /** Interface-aware preferred client host. Priority: (1) Tailscale
     *  CGNAT on a tunnel interface, (2) RFC-1918 on a LAN interface,
     *  (3) any non-cellular Tailscale address, (4) any non-cellular
     *  RFC-1918 address, (5) the placeholder. Cellular entries never
     *  participate — carrier CGNAT is not a reachable client host. */
    fun pickLanHostFromEntries(entries: List<DetectedIpv4>): String {
        val usable = entries.filter { entry ->
            entry.host != bindHost(LocalApiBindMode.LAN) &&
                !entry.host.startsWith("127.") &&
                !isCellularInterface(entry.interfaceName)
        }
        return usable.firstOrNull { entry ->
            isTunnelInterface(entry.interfaceName) && isTailscaleIpv4(entry.host)
        }?.host
            ?: usable.firstOrNull { entry ->
                isLanInterface(entry.interfaceName) && isPrivateLanIpv4(entry.host)
            }?.host
            ?: usable.firstOrNull { entry -> isTailscaleIpv4(entry.host) }?.host
            ?: usable.firstOrNull { entry -> isPrivateLanIpv4(entry.host) }?.host
            ?: LAN_HOST_PLACEHOLDER
    }

    /** The other usable network family when both Tailscale and LAN exist;
     *  shown as a quiet alternate, never as the primary endpoint. */
    fun alternateLanHost(addresses: List<String>, selectedHost: String): String? {
        val preferTailscale = isTailscaleIpv4(selectedHost)
        val candidates = addresses.filter { host ->
            host != selectedHost &&
                host != bindHost(LocalApiBindMode.LAN) &&
                !host.startsWith("127.")
        }
        return if (preferTailscale) {
            candidates.firstOrNull { host -> isPrivateLanIpv4(host) }
        } else {
            candidates.firstOrNull { host -> isTailscaleIpv4(host) }
        }
    }

    /** Interface-aware alternate: the other usable non-cellular network
     *  family (tunnel + CGNAT vs LAN interface + RFC-1918, preferring the
     *  interface-tagged families), or null when only one family exists. */
    fun alternateLanHostFromEntries(entries: List<DetectedIpv4>, selectedHost: String): String? {
        val usable = entries.filter { entry ->
            entry.host != selectedHost &&
                entry.host != bindHost(LocalApiBindMode.LAN) &&
                !entry.host.startsWith("127.") &&
                !isCellularInterface(entry.interfaceName)
        }
        return if (isTailscaleIpv4(selectedHost)) {
            usable.firstOrNull { entry ->
                isLanInterface(entry.interfaceName) && isPrivateLanIpv4(entry.host)
            }?.host
                ?: usable.firstOrNull { entry -> isPrivateLanIpv4(entry.host) }?.host
        } else {
            usable.firstOrNull { entry ->
                isTunnelInterface(entry.interfaceName) && isTailscaleIpv4(entry.host)
            }?.host
                ?: usable.firstOrNull { entry -> isTailscaleIpv4(entry.host) }?.host
        }
    }

    /** Plain-English agent instructions. The bearer token is never an
     *  argument here: users supply it separately through the masked token
     *  action, so this prompt cannot leak it. */
    fun agentSetupPrompt(
        endpointUrl: String,
        port: Int,
        scopesLabel: String,
        isLan: Boolean,
    ): String = buildString {
        appendLine("Connect to my Essencia Local API using MCP Streamable HTTP.")
        appendLine("Endpoint: $endpointUrl")
        appendLine("Allowed scopes: $scopesLabel.")
        appendLine(
            "Authentication: the bearer token is not included in this " +
                "prompt. I will enter it separately when my agent asks.",
        )
        if (isLan) {
            appendLine(
                "If this network address is unreachable, run " +
                    "`adb forward tcp:$port tcp:$port` on the computer " +
                    "and use `http://127.0.0.1:$port/mcp`.",
            )
        } else {
            appendLine(
                "Run `adb forward tcp:$port tcp:$port` on the computer, " +
                    "then use `http://127.0.0.1:$port/mcp`.",
            )
        }
        appendLine(
            "This local endpoint uses plain HTTP. If your client only " +
                "accepts HTTPS, bridge it with a loopback-only reverse " +
                "proxy; never expose the token or vault publicly.",
        )
    }

    private fun ipv4Parts(host: String): List<Int>? {
        val parts = host.split('.').mapNotNull { part -> part.toIntOrNull() }
        return if (parts.size == 4 && parts.all { octet -> octet in 0..255 }) parts else null
    }

    private val CELLULAR_INTERFACE_PREFIXES = listOf(
        "rmnet", "v4-rmnet", "ccmni", "pdp", "wwan", "seth_lte", "epdg", "ims",
    )
    private val TUNNEL_INTERFACE_PREFIXES = listOf("tun", "tap", "wg", "tailscale")
    private val LAN_INTERFACE_PREFIXES = listOf("wlan", "eth", "en", "ap")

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
 * non-secret settings (bind mode/port, ADR-0106 scope flags) live in
 * plain SharedPreferences, while the 256-bit bearer token exists only as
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
            bindMode = mode,
            port = if (LocalApiRules.isValidPort(port)) port else LocalApiRules.DEFAULT_PORT,
            writeEnabled = prefs.getBoolean(KEY_WRITE, false),
            updateEnabled = prefs.getBoolean(KEY_UPDATE, false),
            deleteEnabled = prefs.getBoolean(KEY_DELETE, false),
        )
    }

    fun saveSettings(settings: LocalApiSettings) {
        prefs.edit()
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
        const val KEY_BIND_MODE = "bind_mode"
        const val KEY_PORT = "port"
        const val KEY_WRITE = "scope_write"
        const val KEY_UPDATE = "scope_update"
        const val KEY_DELETE = "scope_delete"
        const val KEY_TOKEN_ENC = "bearer_token.enc"
    }
}