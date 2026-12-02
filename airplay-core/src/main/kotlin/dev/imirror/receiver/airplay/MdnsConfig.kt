package dev.imirror.receiver.airplay

/**
 * Shared AirPlay 2 and RAOP mDNS service metadata and TXT records.
 *
 * Kept identical across Android and Windows so iPhone, iPad, and macOS senders
 * discover every iMirror receiver identically.
 */
object MdnsConfig {
    const val SERVICE_TYPE_AIRPLAY = "_airplay._tcp"
    const val SERVICE_TYPE_RAOP = "_raop._tcp"
    const val AIRPLAY_PORT = 7000

    const val AIRPLAY_FEATURES_STR = "0x5A7FFFF7,0x1E"
    const val AIRPLAY_FEATURES_LONG = 0x1E5A7FFFF7L
    const val AIRPLAY_MODEL = "AppleTV5,3"
    const val AIRPLAY_SERVER_VERSION = "220.68"

    fun airPlayTxtRecords(macAddress: String, persistentUuid: String): Map<String, String> = mapOf(
        "deviceid" to macAddress,
        "features" to AIRPLAY_FEATURES_STR,
        "model" to AIRPLAY_MODEL,
        "srcvers" to AIRPLAY_SERVER_VERSION,
        "vv" to "2",
        "pi" to persistentUuid,
        "flags" to "0x4",
    )

    fun raopTxtRecords(): Map<String, String> = mapOf(
        "cn" to "0,1,2,3",
        "da" to "true",
        "et" to "0,3,5",
        "md" to "0,1,2",
        "sv" to "false",
        "tp" to "UDP",
        "vn" to "65537",
        "vs" to AIRPLAY_SERVER_VERSION,
        "am" to AIRPLAY_MODEL,
    )

    fun raopServiceName(macAddress: String, displayName: String): String {
        val macHex = macAddress.replace(":", "").uppercase()
        return "$macHex@$displayName"
    }
}
