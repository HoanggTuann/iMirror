package dev.imirror.desktop.ui

import dev.imirror.desktop.usb.UsbConnectionState
import dev.imirror.desktop.usb.UsbStatusSnapshot
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Desktop
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Frame
import java.net.URI
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTextArea
import javax.swing.SwingUtilities

/**
 * Interactive USB wired mirroring setup & diagnostics dialog.
 * Covers both:
 *  1) USB Personal Hotspot AirPlay (`Apple Mobile Device Ethernet` — zero driver change)
 *  2) Direct QuickTime USB AV capture (`libusb-win32` via Zadig — zero Wi-Fi / zero hotspot)
 */
class UsbSetupDialog(
    owner: Frame,
    initialStatus: UsbStatusSnapshot,
    private val onRefresh: () -> UsbStatusSnapshot,
    private val onConnectDirectUsb: () -> Unit,
    private val onFirewallHelp: () -> Unit,
) : JDialog(owner, "Wired USB Mirroring Setup (Zero Wi-Fi Latency)", false) {

    private val statusLabel = JLabel("").apply {
        font = Font("Segoe UI", Font.BOLD, 14)
        foreground = Color.WHITE
    }

    private val diagnosticsArea = JTextArea().apply {
        isEditable = false
        lineWrap = true
        wrapStyleWord = true
        font = Font(Font.MONOSPACED, Font.PLAIN, 12)
        background = Color(0x141720)
        foreground = Color(0xD1D5DB)
        border = BorderFactory.createEmptyBorder(10, 10, 10, 10)
    }

    init {
        defaultCloseOperation = DISPOSE_ON_CLOSE
        val root = JPanel(BorderLayout(12, 12)).apply {
            background = Color(0x0F1117)
            border = BorderFactory.createEmptyBorder(16, 18, 16, 18)
        }

        val headerPanel = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            add(statusLabel)
            add(Box.createVerticalStrut(8))

            val guide = JTextArea(
                """
                Two ways to mirror your iPhone/iPad screen + audio to Windows over a USB cable (bypassing slow Wi-Fi):

                OPTION 1 — USB Personal Hotspot AirPlay (Uses Official Apple Driver — No Zadig)
                  • Works using Apple's own "Apple Mobile Device Ethernet" USB network driver.
                  • (If Windows only shows MTP/WINUSB when plugged in, install "Apple Devices" free from Microsoft Store first so Windows gets Apple's USB Ethernet driver.)
                  1. Plug in iPhone/iPad via USB and tap "Trust This Computer".
                  2. Open iPhone Settings -> Personal Hotspot -> turn ON "Allow Others to Join" ("USB Only" if prompted; AirPlay runs locally over the USB cable using 0 cellular data).
                  3. Swipe down Control Centre -> Screen Mirroring -> select this PC.

                OPTION 2 — Direct QuickTime USB Stream (No Hotspot · Clean 9:41 Status Bar)
                  • Why Apple's default USB driver (usbaapl64 / WINUSB) cannot do this directly:
                    QuickTime USB requires switching the iPhone to a hidden Configuration #5 (subclass 0x2A), which Microsoft WINUSB / Apple drivers reject on Windows.
                  • To enable Direct QuickTime USB:
                    1. Download Zadig (https://zadig.akeo.ie) and run it as Administrator.
                    2. Menu: Options -> Check "List All Devices".
                    3. Select the PARENT device: "Apple Mobile Device USB Composite Device" (VID 05AC, WITHOUT "MI_00" or "MI_01").
                       (Do NOT pick MI_01 "Apple Mobile Device USB Device" — only the Composite parent can switch USB configurations.)
                    4. Choose "libusb-win32" in the target driver box and click "Replace Driver".
                    5. Click "Retry Direct USB" below — video + 48kHz PCM audio start automatically over USB.
                  • (To restore normal Windows/iTunes mode later: Device Manager -> right-click device -> Update Driver -> "USB Composite Device".)
                """.trimIndent()
            ).apply {
                isEditable = false
                lineWrap = true
                wrapStyleWord = true
                font = Font("Segoe UI", Font.PLAIN, 12)
                background = Color(0x181B24)
                foreground = Color(0xE5E7EB)
                border = BorderFactory.createCompoundBorder(
                    BorderFactory.createLineBorder(Color(0x2A2F3E)),
                    BorderFactory.createEmptyBorder(12, 14, 12, 14)
                )
            }
            add(guide)
        }

        val diagScroll = JScrollPane(diagnosticsArea).apply {
            preferredSize = Dimension(680, 170)
            border = BorderFactory.createTitledBorder(
                BorderFactory.createLineBorder(Color(0x2A2F3E)),
                "Live USB & Adapter Diagnostics"
            )
        }

        val actions = JPanel(FlowLayout(FlowLayout.RIGHT, 8, 4)).apply {
            isOpaque = false
            add(JButton("Retry Direct USB").apply {
                background = Color(0x0A84FF)
                foreground = Color.WHITE
                addActionListener {
                    onConnectDirectUsb()
                    Thread {
                        Thread.sleep(600)
                        val snap = onRefresh()
                        SwingUtilities.invokeLater { updateSnapshot(snap) }
                    }.start()
                }
            })
            add(JButton("Refresh Scan").apply {
                addActionListener { updateSnapshot(onRefresh()) }
            })
            add(JButton("Download Zadig").apply {
                addActionListener {
                    runCatching { Desktop.getDesktop().browse(URI("https://zadig.akeo.ie/")) }
                }
            })
            add(JButton("Firewall Check").apply {
                addActionListener { onFirewallHelp() }
            })
            add(JButton("Close").apply {
                addActionListener { dispose() }
            })
        }

        root.add(headerPanel, BorderLayout.NORTH)
        root.add(diagScroll, BorderLayout.CENTER)
        root.add(actions, BorderLayout.SOUTH)

        contentPane = root
        updateSnapshot(initialStatus)
        pack()
        setLocationRelativeTo(owner)
    }

    fun updateSnapshot(snap: UsbStatusSnapshot) {
        statusLabel.text = "Status: ${snap.summary}"
        statusLabel.foreground = when (snap.state) {
            UsbConnectionState.STREAMING, UsbConnectionState.USB_HOTSPOT_READY -> Color(0x30D158)
            UsbConnectionState.ACTIVATING -> Color(0x60A5FA)
            UsbConnectionState.NEEDS_DRIVER, UsbConnectionState.UNAVAILABLE -> Color(0xFF9F0A)
            UsbConnectionState.NO_DEVICE -> Color(0xE5E7EB)
        }

        val sb = StringBuilder()
        sb.appendLine("USB Network Adapters (Hotspot/NCM): ${snap.usbNetworkIps.ifEmpty { listOf("None detected") }.joinToString(", ")}")
        sb.appendLine("Detected Apple USB Devices (${snap.devices.size}):")
        if (snap.devices.isEmpty()) {
            sb.appendLine("  (None — make sure Lightning/USB-C data cable is connected and iPhone is unlocked)")
        } else {
            for (d in snap.devices) {
                sb.appendLine("  • ${d.productName} [VID:PID ${d.vidPidHex}] serial=${d.serial}")
                sb.appendLine("    backend=${d.backend}, openable=${d.canOpen}, qtConfig=${d.qtConfigValue}, muxConfig=${d.muxConfigValue}")
                sb.appendLine("    note: ${d.statusNote}")
            }
        }
        snap.detail?.let {
            sb.appendLine("Last notice: $it")
        }
        diagnosticsArea.text = sb.toString()
        diagnosticsArea.caretPosition = 0
    }
}
