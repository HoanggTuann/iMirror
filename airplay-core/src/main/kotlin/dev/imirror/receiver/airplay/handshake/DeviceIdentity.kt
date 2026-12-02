package dev.imirror.receiver.airplay.handshake

/**
 * Receiver hardware/network identity advertised in mDNS and `GET /info` / `GET /server-info`.
 */
data class DeviceIdentity(
    val deviceName: String,
    val macAddress: String,
    val persistentUuid: String,
)
