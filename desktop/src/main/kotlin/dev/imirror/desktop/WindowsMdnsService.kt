package dev.imirror.desktop

import dev.imirror.receiver.airplay.MdnsConfig
import dev.imirror.receiver.airplay.UnicastMdnsResponder
import dev.imirror.receiver.airplay.handshake.DeviceIdentity
import dev.imirror.receiver.service.ProtocolState
import dev.imirror.receiver.util.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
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
    private val onNetworkInterfacesChanged: (List<String>, List<String>) -> Unit = { _, _ -> },
) {
    private val boundInstances = ConcurrentHashMap<String, JmDNS>()
    private var defaultFallbackInstance: JmDNS? = null
    private var unicastResponder: UnicastMdnsResponder? = null
    private var monitorScope: CoroutineScope? = null
    private var monitorJob: Job? = null
    private var cachedEffectiveName: String = ""
    private var cachedMac: String = ""
    private var cachedAirPlayTxt: Map<String, String> = emptyMap()
    private var cachedRaopTxt: Map<String, String> = emptyMap()
    private var lastKnownIps: Set<String> = emptySet()
    @Volatile private var started = false
    @Volatile var registeredName: String = ""
        private set

    @Synchronized
    fun start(displayNameOverride: String? = null) {
        if (started) return
        started = true

        val identity = identityProvider()
        val effectiveName = WindowsIdentity.resolveDisplayName(displayNameOverride ?: identity.deviceName)
        val mac = identity.macAddress
        val uuid = identity.persistentUuid

        cachedEffectiveName = effectiveName
        cachedMac = mac
        cachedAirPlayTxt = MdnsConfig.airPlayTxtRecords(mac, uuid)
        cachedRaopTxt = MdnsConfig.raopTxtRecords()

        val lanInterfaces = WindowsIdentity.discoverLanInterfaces().let { list ->
            val phys = list.filter { it.score >= 100 }
            phys.ifEmpty { list }
        }
        val addresses = lanInterfaces.map { it.ipv4 }
        lastKnownIps = addresses.map { it.hostAddress }.toSet()

        Logger.i("Starting Windows mDNS advertising as '$effectiveName' on ${addresses.size} LAN/USB interface(s): ${addresses.map { it.hostAddress }}")

        var registeredAny = false
        var actualName = effectiveName

        if (addresses.isNotEmpty()) {
            for (addr in addresses) {
                val registered = registerOnAddress(addr, effectiveName, mac, cachedAirPlayTxt, cachedRaopTxt)
                if (registered != null) {
                    actualName = registered
                    registeredAny = true
                }
            }
        } else {
            runCatching {
                val jmdns = JmDNS.create()
                defaultFallbackInstance = jmdns
                actualName = registerServices(jmdns, null, effectiveName, mac, cachedAirPlayTxt, cachedRaopTxt)
                registeredAny = true
            }.onFailure { e ->
                Logger.w("Default JmDNS registration error: ${e.message}")
            }
        }

        registeredName = actualName
        onActualNameRegistered(actualName)
        onNetworkInterfacesChanged(
            lanInterfaces.map { it.ipv4.hostAddress },
            lanInterfaces.filter { it.isUsbNetwork }.map { it.ipv4.hostAddress }
        )

        // Start UnicastMdnsResponder alongside JmDNS to handle routers and USB Ethernet adapters.
        runCatching {
            val responder = UnicastMdnsResponder(
                displayName = actualName,
                macAddress = mac,
                airPlayPort = MdnsConfig.AIRPLAY_PORT,
                airPlayTxt = cachedAirPlayTxt,
                raopTxt = cachedRaopTxt,
                localAddressProvider = { WindowsIdentity.primaryLanIpv4() },
                localAddressForPeerProvider = { peer -> WindowsIdentity.matchingAddressForPeer(peer) }
            )
            responder.start()
            unicastResponder = responder
        }.onFailure { e ->
            Logger.w("UnicastMdnsResponder failed to start (non-fatal): ${e.message}")
        }

        if (registeredAny || unicastResponder != null) {
            onStateChange(ProtocolState.ADVERTISING)
            startInterfaceHotplugMonitor()
        } else {
            started = false
            onStateChange(ProtocolState.ERROR)
        }
    }

    private fun registerOnAddress(
        addr: Inet4Address,
        effectiveName: String,
        mac: String,
        airPlayTxt: Map<String, String>,
        raopTxt: Map<String, String>,
    ): String? {
        val ip = addr.hostAddress
        if (boundInstances.containsKey(ip)) return registeredName.ifBlank { effectiveName }
        return runCatching {
            val hostLabel = "iMirror-${mac.replace(":", "")}-${ip.replace('.', '-')}"
            val jmdns = JmDNS.create(addr, hostLabel)
            boundInstances[ip] = jmdns
            registerServices(jmdns, addr, effectiveName, mac, airPlayTxt, raopTxt)
        }.onFailure { e ->
            Logger.w("JmDNS registration error on $ip: ${e.message}")
        }.getOrNull()
    }

    private fun registerServices(
        jmdns: JmDNS,
        addr: Inet4Address?,
        effectiveName: String,
        mac: String,
        airPlayTxt: Map<String, String>,
        raopTxt: Map<String, String>,
    ): String {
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

        val actual = airPlayInfo.name.ifBlank { effectiveName }
        Logger.i("JmDNS registered _airplay._tcp & _raop._tcp as '$actual' on ${addr?.hostAddress ?: "default"}")
        return actual
    }

    private fun startInterfaceHotplugMonitor() {
        monitorJob?.cancel()
        monitorScope?.cancel()
        val sc = CoroutineScope(Dispatchers.IO + SupervisorJob())
        monitorScope = sc
        monitorJob = sc.launch {
            while (isActive && started) {
                delay(2000L)
                runCatching { reconcileInterfaces() }
            }
        }
    }

    @Synchronized
    private fun reconcileInterfaces() {
        if (!started) return
        val discovered = WindowsIdentity.discoverLanInterfaces().let { list ->
            val phys = list.filter { it.score >= 100 }
            phys.ifEmpty { list }
        }
        val currentMap = discovered.associateBy { it.ipv4.hostAddress }
        val currentIps = currentMap.keys

        if (currentIps == lastKnownIps) return

        val removed = lastKnownIps - currentIps
        val added = currentIps - lastKnownIps

        for (ip in removed) {
            boundInstances.remove(ip)?.let { jmdns ->
                Logger.i("Network/USB interface $ip disconnected — removing JmDNS binding")
                runCatching { jmdns.unregisterAllServices() }
                runCatching { jmdns.close() }
            }
        }

        if (added.isNotEmpty()) {
            defaultFallbackInstance?.let { jmdns ->
                runCatching { jmdns.unregisterAllServices() }
                runCatching { jmdns.close() }
                defaultFallbackInstance = null
            }
            for (ip in added) {
                val iface = currentMap[ip] ?: continue
                val label = if (iface.isUsbNetwork) "USB network interface" else "LAN interface"
                Logger.i("Detected new $label $ip (${iface.nif.displayName}) — binding AirPlay mDNS")
                registerOnAddress(iface.ipv4, cachedEffectiveName, cachedMac, cachedAirPlayTxt, cachedRaopTxt)
            }
        }

        lastKnownIps = currentIps.toSet()
        unicastResponder?.refreshMulticastInterfaces()
        onNetworkInterfacesChanged(
            discovered.map { it.ipv4.hostAddress },
            discovered.filter { it.isUsbNetwork }.map { it.ipv4.hostAddress }
        )
    }

    @Synchronized
    fun stop() {
        started = false
        monitorJob?.cancel()
        monitorJob = null
        monitorScope?.cancel()
        monitorScope = null

        try {
            unicastResponder?.stop()
        } catch (e: Exception) {
            Logger.w("UnicastMdnsResponder stop error: ${e.message}")
        } finally {
            unicastResponder = null
        }

        for (jmdns in boundInstances.values) {
            runCatching { jmdns.unregisterAllServices() }
            runCatching { jmdns.close() }
        }
        boundInstances.clear()
        defaultFallbackInstance?.let { jmdns ->
            runCatching { jmdns.unregisterAllServices() }
            runCatching { jmdns.close() }
        }
        defaultFallbackInstance = null
        lastKnownIps = emptySet()
        onStateChange(ProtocolState.DISABLED)
        Logger.i("Windows mDNS advertising stopped")
    }

    fun restart(displayNameOverride: String? = null) {
        stop()
        start(displayNameOverride)
    }

    fun activeJmDnsInstances(): List<JmDNS> =
        (boundInstances.values + listOfNotNull(defaultFallbackInstance)).toList()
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
