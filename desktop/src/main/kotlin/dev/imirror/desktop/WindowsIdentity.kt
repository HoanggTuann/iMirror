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
        val score: Int,
        val isUsbNetwork: Boolean = false,
        val prefixLength: Int = 24,
    )

    internal fun isUsbTetheringAdapter(displayName: String, ipHost: String): Boolean {
        val lower = displayName.lowercase()
        return "apple mobile device ethernet" in lower ||
            ("apple" in lower && ("ethernet" in lower || "usb" in lower)) ||
            "usb ncm" in lower ||
            ipHost.startsWith("172.20.10.")
    }

    /**
     * Enumerates active LAN IPv4 interfaces ordered by preference (USB Ethernet / Wi-Fi / Ethernet first).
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
            val prefixLen = nif.interfaceAddresses.firstOrNull { it.address == ipv4 }
                ?.networkPrefixLength?.toInt()?.coerceIn(1, 32) ?: 24
            val mac = runCatching { nif.hardwareAddress }
                .getOrNull()
                ?.takeIf { it.size == 6 }
                ?.joinToString(":") { "%02x".format(it) }
            val (score, usbNet) = scoreInterface(
                displayLower = displayLower,
                ipv4 = ipv4,
                hasMac = mac != null,
                supportsMulticast = nif.supportsMulticast()
            )

            LanInterface(nif, ipv4, mac, score, isUsbNetwork = usbNet, prefixLength = prefixLen)
        }.sortedByDescending { it.score }
    } catch (e: Exception) {
        Logger.w("Failed enumerating network interfaces: ${e.message}")
        emptyList()
    }

    internal fun scoreInterface(
        displayLower: String,
        ipv4: Inet4Address,
        hasMac: Boolean,
        supportsMulticast: Boolean,
    ): Pair<Int, Boolean> {
        val isVirtualName = VIRTUAL_TOKENS.any { it in displayLower }
        val usbNet = isUsbTetheringAdapter(displayLower, ipv4.hostAddress)
        val isVirtualDirect = "wi-fi direct virtual adapter" in displayLower || "hosted network" in displayLower
        var score = 0
        if (!isVirtualName) score += 100
        if (ipv4.isSiteLocalAddress) score += 50
        if (hasMac) score += 20
        if (usbNet) score += 25
        if (!isVirtualDirect && ("wi-fi" in displayLower || "wifi" in displayLower || "wireless" in displayLower || "wlan" in displayLower)) score += 15
        if (isVirtualDirect) score += 5
        if ("ethernet" in displayLower || "realtek" in displayLower || "intel" in displayLower) score += 10
        if (supportsMulticast) score += 10
        return score to usbNet
    }

    /** Returns non-virtual LAN IPv4 addresses (falls back to any site-local IPv4 if all filtered). */
    fun activeLanAddresses(): List<Inet4Address> {
        val discovered = discoverLanInterfaces()
        val physical = discovered.filter { it.score >= 100 }.map { it.ipv4 }
        return if (physical.isNotEmpty()) physical else discovered.map { it.ipv4 }
    }

    fun activeUsbAddresses(): List<Inet4Address> =
        discoverLanInterfaces().filter { it.score >= 100 && it.isUsbNetwork }.map { it.ipv4 }

    fun matchingAddressForPeer(peer: InetAddress): Inet4Address? {
        val peerIpv4 = peer as? Inet4Address ?: return primaryLanIpv4()
        return matchSubnetAddress(peerIpv4, discoverLanInterfaces()) ?: primaryLanIpv4()
    }

    internal fun matchSubnetAddress(peer: Inet4Address, candidates: List<LanInterface>): Inet4Address? {
        val peerInt = ipv4ToInt(peer)
        val eligible = candidates.filter { it.score >= 100 }.ifEmpty { candidates }
        return eligible.firstOrNull { iface ->
            val mask = if (iface.prefixLength >= 32) -1 else (-1 shl (32 - iface.prefixLength))
            (ipv4ToInt(iface.ipv4) and mask) == (peerInt and mask)
        }?.ipv4
    }

    private fun ipv4ToInt(addr: Inet4Address): Int {
        val b = addr.address
        return ((b[0].toInt() and 0xFF) shl 24) or
            ((b[1].toInt() and 0xFF) shl 16) or
            ((b[2].toInt() and 0xFF) shl 8) or
            (b[3].toInt() and 0xFF)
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
