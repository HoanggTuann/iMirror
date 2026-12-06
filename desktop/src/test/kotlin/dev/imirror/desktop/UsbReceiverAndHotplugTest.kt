package dev.imirror.desktop

import dev.imirror.desktop.media.DoubleBufferedFrameHolder
import dev.imirror.desktop.usb.BinIO
import dev.imirror.desktop.usb.CMTime
import dev.imirror.desktop.usb.CoreMediaMagic
import dev.imirror.desktop.usb.NativeUsbDevice
import dev.imirror.desktop.usb.QuickTimePacketMagic
import dev.imirror.desktop.usb.QuickTimeUsbReceiver
import dev.imirror.desktop.usb.UsbConnectionState
import dev.imirror.desktop.usb.UsbReadResult
import dev.imirror.desktop.usb.UsbSessionHandle
import dev.imirror.desktop.usb.UsbTransport
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class UsbReceiverAndHotplugTest {

    @Test
    fun `detects Apple USB tethering adapters and matches peer subnets`() {
        assertTrue(WindowsIdentity.isUsbTetheringAdapter("Apple Mobile Device Ethernet", "172.20.10.2"))
        assertTrue(WindowsIdentity.isUsbTetheringAdapter("Generic Adapter", "172.20.10.4"))
        assertTrue(WindowsIdentity.isUsbTetheringAdapter("USB NCM Host Device", "192.168.42.10"))
        assertFalse(WindowsIdentity.isUsbTetheringAdapter("Intel(R) Wi-Fi 6 AX201", "192.168.1.50"))

        val fakeNif = mockk<NetworkInterface>(relaxed = true)
        val wifiIp = InetAddress.getByName("192.168.1.50") as Inet4Address
        val usbIp = InetAddress.getByName("172.20.10.2") as Inet4Address

        val candidates = listOf(
            WindowsIdentity.LanInterface(fakeNif, wifiIp, "aa:bb:cc:dd:ee:01", score = 185, isUsbNetwork = false, prefixLength = 24),
            WindowsIdentity.LanInterface(fakeNif, usbIp, "aa:bb:cc:dd:ee:02", score = 195, isUsbNetwork = true, prefixLength = 28),
        )

        val phoneOnUsb = InetAddress.getByName("172.20.10.1") as Inet4Address
        val phoneOnWifi = InetAddress.getByName("192.168.1.24") as Inet4Address

        assertEquals(usbIp, WindowsIdentity.matchSubnetAddress(phoneOnUsb, candidates))
        assertEquals(wifiIp, WindowsIdentity.matchSubnetAddress(phoneOnWifi, candidates))

        val (physScore, _) = WindowsIdentity.scoreInterface(
            "intel(r) dual band wireless-ac 8260 wi-fi",
            wifiIp,
            hasMac = true,
            supportsMulticast = true
        )
        val (hotspotScore, _) = WindowsIdentity.scoreInterface(
            "microsoft wi-fi direct virtual adapter #2",
            InetAddress.getByName("192.168.137.1") as Inet4Address,
            hasMac = true,
            supportsMulticast = true
        )
        assertTrue("Physical Wi-Fi ($physScore) should rank above Wi-Fi Direct virtual adapter ($hotspotScore)", physScore > hotspotScore)
    }

    @Test
    fun `QuickTimeUsbReceiver reports NEEDS_DRIVER when only default Apple driver is active`() {
        val transport = object : UsbTransport {
            override val isAvailable = true
            override val unavailableReason: String? = null
            override fun listAppleDevices() = listOf(
                NativeUsbDevice(
                    serial = "000081100001",
                    productName = "iPhone 15 Pro",
                    vendorId = 0x05AC,
                    productId = 0x12A8,
                    backend = "apple_driver",
                    qtConfigValue = -1,
                    muxConfigValue = 4,
                    canOpen = false,
                    statusNote = "Windows is using default Apple driver"
                )
            )
            override fun enableQtConfig(serial: String) = -1
            override fun disableQtConfig(serial: String) = -1
            override fun openQtSession(serial: String) = null to "blocked"
        }

        val receiver = QuickTimeUsbReceiver(
            frameSink = DoubleBufferedFrameHolder(),
            transport = transport
        )
        val snap = receiver.refreshDiagnosticsOnly()
        assertEquals(UsbConnectionState.NEEDS_DRIVER, snap.state)
        assertTrue(snap.summary.contains("iPhone 15 Pro"))
    }

    @Test
    fun `QuickTimeUsbReceiver activates QT config, connects, and dispatches handshake`() = runBlocking {
        val qtActivated = AtomicInteger(0)
        val inboundFrames = ConcurrentLinkedQueue<UsbReadResult>()
        inboundFrames.add(UsbReadResult.Frame(buildPingPayload()))
        inboundFrames.add(UsbReadResult.Frame(buildCwpaPayload()))
        inboundFrames.add(UsbReadResult.Frame(buildCvrpPayload()))

        val outboundCount = AtomicInteger(0)
        val startedLatch = CountDownLatch(1)
        val stoppedLatch = CountDownLatch(1)
        var startedName = ""

        val transport = object : UsbTransport {
            override val isAvailable = true
            override val unavailableReason: String? = null
            override fun listAppleDevices() = listOf(
                NativeUsbDevice(
                    serial = "TESTSERIAL123",
                    productName = "iPhone USB Test",
                    vendorId = 0x05AC,
                    productId = 0x12A8,
                    backend = "libusb0",
                    qtConfigValue = if (qtActivated.get() > 0) 5 else -1,
                    muxConfigValue = 4,
                    canOpen = true,
                    statusNote = "ready"
                )
            )
            override fun enableQtConfig(serial: String): Int {
                qtActivated.incrementAndGet()
                return 0
            }
            override fun disableQtConfig(serial: String) = 0
            override fun openQtSession(serial: String): Pair<UsbSessionHandle?, String?> {
                val handle = object : UsbSessionHandle {
                    override fun readFrame(timeoutMs: Int): UsbReadResult {
                        val next = inboundFrames.poll()
                        if (next != null) return next
                        return if (outboundCount.get() >= 7) {
                            UsbReadResult.Error(-2, "test end")
                        } else {
                            Thread.sleep(10)
                            UsbReadResult.Timeout
                        }
                    }

                    override fun writeFrame(frameWithLengthPrefix: ByteArray, timeoutMs: Int): Int {
                        outboundCount.incrementAndGet()
                        return frameWithLengthPrefix.size
                    }

                    override fun close() {}
                }
                return handle to null
            }
        }

        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val receiver = QuickTimeUsbReceiver(
            frameSink = DoubleBufferedFrameHolder(),
            transport = transport,
            onDirectStreamStarted = { name ->
                startedName = name
                startedLatch.countDown()
            },
            onDirectStreamStopped = {
                stoppedLatch.countDown()
            }
        )
        try {
            receiver.start(scope)

            assertTrue("Direct USB session should start after 0x40/0x52 activation", startedLatch.await(5, TimeUnit.SECONDS))
            assertTrue(startedName.contains("iPhone USB Test"))
            assertTrue("Expected clean session stop after test frames", stoppedLatch.await(5, TimeUnit.SECONDS))
            assertEquals(1, qtActivated.get())
            // PING(1) + CWPA(4: HPD1, HPD1, RPLY, HPA1) + CVRP(2: NEED, RPLY) = 7 outbound packets before HPA0/HPD0
            assertTrue("Expected at least 7 outbound control packets, got ${outboundCount.get()}", outboundCount.get() >= 7)
        } finally {
            receiver.stop()
            scope.cancel()
        }
    }

    private fun buildPingPayload(): ByteArray = ByteArray(12).apply {
        BinIO.putI32LE(this, 0, QuickTimePacketMagic.PING)
        BinIO.putI64LE(this, 4, QuickTimePacketMagic.PING_HEADER)
    }

    private fun buildCwpaPayload(): ByteArray = ByteArray(32).apply {
        BinIO.putI32LE(this, 0, QuickTimePacketMagic.SYNC)
        BinIO.putI64LE(this, 4, QuickTimePacketMagic.EMPTY_CF_TYPE)
        BinIO.putI32LE(this, 12, QuickTimePacketMagic.CWPA)
        BinIO.putI64LE(this, 16, 111L)
        BinIO.putI64LE(this, 24, 222L)
    }

    private fun buildCvrpPayload(): ByteArray {
        val emptyDict = ByteArray(8).apply { BinIO.writeLengthAndMagic(this, 0, 8, CoreMediaMagic.DICTIONARY) }
        return ByteArray(32 + emptyDict.size).apply {
            BinIO.putI32LE(this, 0, QuickTimePacketMagic.SYNC)
            BinIO.putI64LE(this, 4, QuickTimePacketMagic.EMPTY_CF_TYPE)
            BinIO.putI32LE(this, 12, QuickTimePacketMagic.CVRP)
            BinIO.putI64LE(this, 16, 333L)
            BinIO.putI64LE(this, 24, 444L)
            System.arraycopy(emptyDict, 0, this, 32, emptyDict.size)
        }
    }
}
