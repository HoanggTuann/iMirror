package dev.imirror.desktop

import dev.imirror.receiver.airplay.handshake.DeviceIdentity
import dev.imirror.receiver.airplay.handshake.KeyValueStore
import dev.imirror.receiver.util.Logger
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.UUID

/**
 * Resolves the Windows PC's physical LAN IPv4 addresses, MAC address, sanitized hostname,
 * and persistent `pi` UUID while filtering out virtual adapters (WSL, Hyper-V, VPN, Miniport).
 */
object WindowsIdentity {

    private const val KEY_UUID = "imirror_device_uuid"
    private const val FALLBACK_MAC = "aa:bb:cc:dd:ee:ff"

    private val VIRTUAL_TOKENS = listOf(
        "miniport", "filter", "scheduler", "hyper-v", "vethernet", "wsl",
        "vmware", "virtualbox", "vbox", "tap-", "tun", "wireguard", "zerotier",
        "tailscale", "loopback", "bluetooth", "teredo", "isatap", "npcap", "docker"
    )

    data class LanInterface(
        val nif: NetworkInterface,
        val ipv4: Inet4Address,
        val macAddress: String?,
        val score: Int
    )

    /**
     * Enumerates active LAN IPv4 interfaces ordered by preference (physical Wi-Fi / Ethernet first).
     */
    fun discoverLanInterfaces(): List<LanInterface> = try {
        val all = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        all.mapNotNull { nif ->
            if (!nif.isUp || nif.isLoopback || nif.isPointToPoint || nif.isVirtual) return@mapNotNull null
            val ipv4 = nif.inetAddresses.toList()
                .filterIsInstance<Inet4Address>()
                .firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
                ?: return@mapNotNull null

            val displayLower = (nif.displayName + " " + nif.name).lowercase()
            val isVirtualName = VIRTUAL_TOKENS.any { it in displayLower }
            val mac = runCatching { nif.hardwareAddress }
                .getOrNull()
                ?.takeIf { it.size == 6 }
                ?.joinToString(":") { "%02x".format(it) }

            var score = 0
            if (!isVirtualName) score += 100
            if (ipv4.isSiteLocalAddress) score += 50
            if (mac != null) score += 20
            if ("wi-fi" in displayLower || "wifi" in displayLower || "wireless" in displayLower || "wlan" in displayLower) score += 15
            if ("ethernet" in displayLower || "realtek" in displayLower || "intel" in displayLower) score += 10
            if (nif.supportsMulticast()) score += 10

            LanInterface(nif, ipv4, mac, score)
        }.sortedByDescending { it.score }
    } catch (e: Exception) {
        Logger.w("Failed enumerating network interfaces: ${e.message}")
        emptyList()
    }

    /** Returns non-virtual LAN IPv4 addresses (falls back to any site-local IPv4 if all filtered). */
    fun activeLanAddresses(): List<Inet4Address> {
        val discovered = discoverLanInterfaces()
        val physical = discovered.filter { it.score >= 100 }.map { it.ipv4 }
        return if (physical.isNotEmpty()) physical else discovered.map { it.ipv4 }
    }

    fun primaryLanIpv4(): Inet4Address? = activeLanAddresses().firstOrNull()

    fun primaryMacAddress(): String {
        val fromScored = discoverLanInterfaces().firstOrNull { it.macAddress != null }?.macAddress
        if (fromScored != null) return fromScored

        return try {
            NetworkInterface.getNetworkInterfaces()?.toList()
                .orEmpty()
                .filter { !it.isLoopback && it.isUp && it.hardwareAddress != null }
                .mapNotNull { nif ->
                    nif.hardwareAddress?.takeIf { it.size == 6 }?.joinToString(":") { "%02x".format(it) }
                }
                .firstOrNull() ?: FALLBACK_MAC
        } catch (_: Exception) {
            FALLBACK_MAC
        }
    }

    fun systemDeviceName(): String {
        val raw = System.getenv("COMPUTERNAME")?.takeIf { it.isNotBlank() }
            ?: runCatching { InetAddress.getLocalHost().hostName }.getOrNull()
            ?: "Windows PC"
        val sanitized = raw.replace(Regex("[^A-Za-z0-9 _\\-]"), "").trim()
        return if (sanitized.isNotEmpty()) sanitized else "iMirror Windows"
    }

    fun resolveDisplayName(override: String?): String {
        val trimmed = override?.trim()?.replace(Regex("[^A-Za-z0-9 _\\-().]"), "")?.trim() ?: ""
        return if (trimmed.isNotEmpty()) trimmed.take(63) else systemDeviceName().take(63)
    }

    fun getPersistentUuid(store: KeyValueStore): String {
        val existing = store.getString(KEY_UUID)
        if (!existing.isNullOrBlank()) return existing
        val created = UUID.randomUUID().toString()
        store.putString(KEY_UUID, created)
        return created
    }

    fun buildDeviceIdentity(store: KeyValueStore, displayNameOverride: String?): DeviceIdentity =
        DeviceIdentity(
            deviceName = resolveDisplayName(displayNameOverride),
            macAddress = primaryMacAddress(),
            persistentUuid = getPersistentUuid(store),
        )
}
