package dev.imirror.receiver.airplay.handshake

import dev.imirror.receiver.airplay.MdnsConfig

/**
 * InfoResponder — builds the binary-plist body for `GET /info`, the first request an iOS/macOS
 * AirPlay sender makes. It advertises the receiver's identity and capability bits so the
 * sender knows to continue with pairing -> FairPlay -> mirroring.
 */
object InfoResponder {

    fun build(
        identity: DeviceIdentity,
        pairingKeys: PairingKeys,
        width: Int = 1920,
        height: Int = 1080,
        pinRequired: Boolean = false
    ): ByteArray {
        val mac = identity.macAddress
        val statusFlags = if (pinRequired) STATUS_FLAGS or STATUS_FLAG_PIN_REQUIRED else STATUS_FLAGS
        val info = mapOf(
            "deviceID" to mac,
            "macAddress" to mac,
            "features" to MdnsConfig.AIRPLAY_FEATURES_LONG,
            "statusFlags" to statusFlags,
            "model" to MdnsConfig.AIRPLAY_MODEL,
            "name" to identity.deviceName,
            "sourceVersion" to MdnsConfig.AIRPLAY_SERVER_VERSION,
            "pi" to identity.persistentUuid,
            "pk" to pairingKeys.edPublic,
            "vv" to 2L,
            "protovers" to "1.1",
            "keepAliveLowPower" to true,
            "keepAliveSendStatsAsBody" to true,
            "audioFormats" to listOf(
                mapOf("type" to 100L, "audioInputFormats" to 67108860L, "audioOutputFormats" to 67108860L),
                mapOf("type" to 101L, "audioInputFormats" to 67108860L, "audioOutputFormats" to 67108860L)
            ),
            "audioLatencies" to listOf(
                mapOf("type" to 100L, "audioType" to "default", "inputLatencyMicros" to 0L, "outputLatencyMicros" to 0L),
                mapOf("type" to 101L, "audioType" to "default", "inputLatencyMicros" to 0L, "outputLatencyMicros" to 0L)
            ),
            "displays" to listOf(
                mapOf(
                    "uuid" to "e0ff8a27-6738-3d56-8a16-cc53aacee925",
                    "widthPhysical" to 0L,
                    "heightPhysical" to 0L,
                    "width" to width.toLong(),
                    "height" to height.toLong(),
                    "widthPixels" to width.toLong(),
                    "heightPixels" to height.toLong(),
                    "rotation" to false,
                    "refreshRate" to (1.0 / 60.0),
                    "overscanned" to false,
                    "features" to 14L
                )
            )
        )
        return PlistCodec.encode(info)
    }

    private const val STATUS_FLAGS = 68L
    private const val STATUS_FLAG_PIN_REQUIRED = 0x8L
}
