package dev.imirror.desktop

import dev.imirror.receiver.airplay.MdnsConfig
import dev.imirror.receiver.airplay.UnicastMdnsResponder
import dev.imirror.receiver.airplay.handshake.DeviceIdentity
import dev.imirror.receiver.service.ProtocolState
import dev.imirror.receiver.util.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import javax.jmdns.JmDNS
import javax.jmdns.ServiceEvent
import javax.jmdns.ServiceInfo
import javax.jmdns.ServiceListener

/**
 * Windows mDNS advertiser using pure-Java JmDNS across all active LAN IPv4 interfaces plus
 * [UnicastMdnsResponder] so iOS and macOS devices discover this PC even on restrictive routers.
 */
class WindowsMdnsService(
    private val identityProvider: () -> DeviceIdentity,
    private val onStateChange: (ProtocolState) -> Unit = {},
    private val onActualNameRegistered: (String) -> Unit = {},
) {
    private val instances = CopyOnWriteArrayList<JmDNS>()
    private var unicastResponder: UnicastMdnsResponder? = null
    @Volatile private var started = false
    @Volatile var registeredName: String = ""
        private set

    @Synchronized
    fun start(displayNameOverride: String? = null) {
        if (started) return
        started = true

        val identity = identityProvider()
        val effectiveName = WindowsIdentity.resolveDisplayName(displayNameOverride ?: identity.deviceName)
        val addresses = WindowsIdentity.activeLanAddresses()
        val mac = identity.macAddress
        val uuid = identity.persistentUuid

        val airPlayTxt = MdnsConfig.airPlayTxtRecords(mac, uuid)
        val raopTxt = MdnsConfig.raopTxtRecords()

        Logger.i("Starting Windows mDNS advertising as '$effectiveName' on ${addresses.size} LAN interface(s): ${addresses.map { it.hostAddress }}")

        var registeredAny = false
        var actualName = effectiveName

        val bindTargets: List<Inet4Address?> = if (addresses.isNotEmpty()) addresses else listOf(null)
        for (addr in bindTargets) {
            runCatching {
                val hostLabel = "iMirror-${mac.replace(":", "")}-${addr?.hostAddress?.replace('.', '-') ?: "default"}"
                val jmdns = if (addr != null) JmDNS.create(addr, hostLabel) else JmDNS.create()
                instances.add(jmdns)

                val raopInfo = ServiceInfo.create(
                    "${MdnsConfig.SERVICE_TYPE_RAOP}.local.",
                    MdnsConfig.raopServiceName(mac, effectiveName),
                    MdnsConfig.AIRPLAY_PORT,
                    0,
                    0,
                    raopTxt
                )
                jmdns.registerService(raopInfo)

                val airPlayInfo = ServiceInfo.create(
                    "${MdnsConfig.SERVICE_TYPE_AIRPLAY}.local.",
                    effectiveName,
                    MdnsConfig.AIRPLAY_PORT,
                    0,
                    0,
                    airPlayTxt
                )
                jmdns.registerService(airPlayInfo)

                actualName = airPlayInfo.name.ifBlank { effectiveName }
                registeredAny = true
                Logger.i("JmDNS registered _airplay._tcp & _raop._tcp as '$actualName' on ${addr?.hostAddress ?: "default"}")
            }.onFailure { e ->
                Logger.w("JmDNS registration error on ${addr?.hostAddress}: ${e.message}")
            }
        }

        registeredName = actualName
        onActualNameRegistered(actualName)

        // Start UnicastMdnsResponder alongside JmDNS to handle routers that drop multicast replies.
        runCatching {
            val responder = UnicastMdnsResponder(
                displayName = actualName,
                macAddress = mac,
                airPlayPort = MdnsConfig.AIRPLAY_PORT,
                airPlayTxt = airPlayTxt,
                raopTxt = raopTxt,
                localAddressProvider = { WindowsIdentity.primaryLanIpv4() }
            )
            responder.start()
            unicastResponder = responder
        }.onFailure { e ->
            Logger.w("UnicastMdnsResponder failed to start (non-fatal): ${e.message}")
        }

        if (registeredAny || unicastResponder != null) {
            onStateChange(ProtocolState.ADVERTISING)
        } else {
            started = false
            onStateChange(ProtocolState.ERROR)
        }
    }

    @Synchronized
    fun stop() {
        try {
            unicastResponder?.stop()
        } catch (e: Exception) {
            Logger.w("UnicastMdnsResponder stop error: ${e.message}")
        } finally {
            unicastResponder = null
        }

        for (jmdns in instances) {
            runCatching { jmdns.unregisterAllServices() }
            runCatching { jmdns.close() }
        }
        instances.clear()
        started = false
        onStateChange(ProtocolState.DISABLED)
        Logger.i("Windows mDNS advertising stopped")
    }

    fun restart(displayNameOverride: String? = null) {
        stop()
        start(displayNameOverride)
    }

    fun activeJmDnsInstances(): List<JmDNS> = instances.toList()
}

/**
 * Windows DACP reverse-remote client using JmDNS discovery for `_dacp._tcp.local.`.
 */
class WindowsDacpClient(
    private val jmDnsProvider: () -> List<JmDNS>
) {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @Volatile private var dacpId: String? = null
    @Volatile private var activeRemote: String? = null
    @Volatile private var resolvedHost: String? = null
    @Volatile private var resolvedPort: Int = 0
    private var attachedListeners: MutableList<Pair<JmDNS, ServiceListener>> = mutableListOf()

    val isAvailable: Boolean get() = activeRemote != null

    fun configure(newDacpId: String?, newActiveRemote: String?) {
        if (newDacpId.isNullOrBlank() || newActiveRemote.isNullOrBlank()) return
        if (newDacpId == dacpId && newActiveRemote == activeRemote) return
        dacpId = newDacpId
        activeRemote = newActiveRemote
        resolvedHost = null
        resolvedPort = 0
        startDiscovery("iTunes_Ctrl_$newDacpId")
    }

    fun sendCommand(command: String) {
        val token = activeRemote ?: return
        val host = resolvedHost ?: return
        val port = resolvedPort.takeIf { it > 0 } ?: return
        scope.launch {
            runCatching {
                val conn = URI.create("http://$host:$port/ctrl-int/1/$command").toURL().openConnection() as HttpURLConnection
                conn.requestMethod = "GET"
                conn.setRequestProperty("Active-Remote", token)
                conn.connectTimeout = 2000
                conn.readTimeout = 2000
                val code = conn.responseCode
                conn.disconnect()
                Logger.i("DACP $command -> HTTP $code")
            }.onFailure { Logger.w("DACP $command failed: ${it.message}") }
        }
    }

    fun stop() {
        clearListeners()
        scope.cancel()
    }

    private fun startDiscovery(targetName: String) {
        clearListeners()
        val type = "_dacp._tcp.local."
        for (jmdns in jmDnsProvider()) {
            val listener = object : ServiceListener {
                override fun serviceAdded(event: ServiceEvent) {
                    if (event.name == targetName) {
                        jmdns.requestServiceInfo(type, event.name, true)
                    }
                }

                override fun serviceRemoved(event: ServiceEvent) {}

                override fun serviceResolved(event: ServiceEvent) {
                    if (event.name == targetName) {
                        val host = event.info.inet4Addresses.firstOrNull()?.hostAddress
                            ?: event.info.inetAddresses.firstOrNull()?.hostAddress
                        if (host != null && event.info.port > 0) {
                            resolvedHost = host
                            resolvedPort = event.info.port
                            Logger.i("DACP resolved: $resolvedHost:$resolvedPort")
                        }
                    }
                }
            }
            runCatching {
                jmdns.addServiceListener(type, listener)
                attachedListeners.add(jmdns to listener)
            }
        }
    }

    private fun clearListeners() {
        val type = "_dacp._tcp.local."
        for ((jmdns, listener) in attachedListeners) {
            runCatching { jmdns.removeServiceListener(type, listener) }
        }
        attachedListeners.clear()
    }

    companion object {
        const val CMD_PLAY_PAUSE = "playpause"
        const val CMD_NEXT = "nextitem"
        const val CMD_PREV = "previtem"
        const val CMD_VOLUME_UP = "volumeup"
        const val CMD_VOLUME_DOWN = "volumedown"
    }
}
