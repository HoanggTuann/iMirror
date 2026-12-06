package dev.imirror.desktop.ui

import dev.imirror.desktop.DesktopUiState
import dev.imirror.desktop.usb.UsbConnectionState
import dev.imirror.receiver.service.ProtocolState
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GridBagLayout
import java.awt.GridLayout
import java.awt.RenderingHints
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.ImageIcon
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.SwingConstants

/**
 * Sleek dark welcome screen shown while waiting for an iPhone, iPad, or Mac to connect.
 */
class WaitingPanel(
    private val onOpenSettings: () -> Unit,
    private val onUsbHelp: () -> Unit,
    private val onRestart: () -> Unit,
    private val onFirewallHelp: () -> Unit,
    private val onOpenLogs: () -> Unit,
    private val onToggleFullscreen: () -> Unit,
) : JPanel(BorderLayout()) {

    private val statusDot = JLabel("●").apply {
        font = Font("Segoe UI", Font.BOLD, 14)
        foreground = Color(0xFF9F0A)
    }

    private val statusText = JLabel("Starting AirPlay receiver...").apply {
        font = Font("Segoe UI", Font.BOLD, 14)
        foreground = Color(0xE5E7EB)
    }

    private val deviceNameLabel = JLabel("iMirror").apply {
        font = Font("Segoe UI", Font.BOLD, 30)
        foreground = Color.WHITE
        alignmentX = Component.CENTER_ALIGNMENT
    }

    private val networkLabel = JLabel("Detecting LAN IP...").apply {
        font = Font("Segoe UI", Font.PLAIN, 14)
        foreground = Color(0x9CA3AF)
        alignmentX = Component.CENTER_ALIGNMENT
    }

    private val usbDot = JLabel("●").apply {
        font = Font("Segoe UI", Font.BOLD, 12)
        foreground = Color(0x6B7280)
    }

    private val usbStatusLabel = JLabel("USB: Ready for wired iPhone/iPad connection").apply {
        font = Font("Segoe UI", Font.PLAIN, 13)
        foreground = Color(0x9CA3AF)
    }

    private val firewallBanner = JLabel("⚠ Windows Firewall is blocking incoming connections — click Allow Firewall below").apply {
        font = Font("Segoe UI", Font.BOLD, 12)
        foreground = Color(0xFF9F0A)
        alignmentX = Component.CENTER_ALIGNMENT
        isVisible = false
    }

    private lateinit var firewallButton: JButton

    private val step3Body = JLabel("Tap Screen Mirroring and select this PC").apply {
        font = Font("Segoe UI", Font.PLAIN, 13)
        foreground = Color(0xD1D5DB)
    }

    private var currentIpsText = ""

    init {
        background = Color(0x0F1117)

        val centerWrap = JPanel(GridBagLayout()).apply {
            isOpaque = false
        }

        val content = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            border = BorderFactory.createEmptyBorder(32, 36, 32, 36)
            maximumSize = Dimension(880, 700)
        }

        val iconLabel = JLabel(ImageIcon(AppIcon.renderIcon(72))).apply {
            alignmentX = Component.CENTER_ALIGNMENT
        }

        val titleLabel = JLabel("iMirror for Windows").apply {
            font = Font("Segoe UI", Font.BOLD, 24)
            foreground = Color.WHITE
            alignmentX = Component.CENTER_ALIGNMENT
        }

        val badgeLabel = JLabel("AirPlay 2 + Wired USB · No Watermark · No Ads · Unlimited").apply {
            font = Font("Segoe UI", Font.PLAIN, 13)
            foreground = Color(0x60A5FA)
            alignmentX = Component.CENTER_ALIGNMENT
        }

        val identityCard = RoundedCard(Color(0x181B24), Color(0x2A2F3E)).apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = BorderFactory.createEmptyBorder(22, 32, 22, 32)
            alignmentX = Component.CENTER_ALIGNMENT

            val statusRow = JPanel(FlowLayout(FlowLayout.CENTER, 8, 0)).apply {
                isOpaque = false
                add(statusDot)
                add(statusText)
            }
            val caption = JLabel("APPEARS IN IOS / MACOS SCREEN MIRRORING AS").apply {
                font = Font("Segoe UI", Font.BOLD, 11)
                foreground = Color(0x6B7280)
                alignmentX = Component.CENTER_ALIGNMENT
            }
            val usbRow = JPanel(FlowLayout(FlowLayout.CENTER, 6, 0)).apply {
                isOpaque = false
                add(usbDot)
                add(usbStatusLabel)
            }
            add(statusRow)
            add(Box.createVerticalStrut(10))
            add(caption)
            add(Box.createVerticalStrut(6))
            add(deviceNameLabel)
            add(Box.createVerticalStrut(6))
            add(networkLabel)
            add(Box.createVerticalStrut(8))
            add(usbRow)
            add(Box.createVerticalStrut(6))
            add(firewallBanner)
        }

        val stepsRow = JPanel(GridLayout(1, 3, 14, 0)).apply {
            isOpaque = false
            alignmentX = Component.CENTER_ALIGNMENT
            maximumSize = Dimension(820, 148)
            add(stepCard("1. Wi-Fi or USB Cable", JLabel("<html>Connect on the same Wi-Fi, OR plug USB cable (Personal Hotspot / Direct QuickTime USB) for zero router lag.</html>").apply {
                font = Font("Segoe UI", Font.PLAIN, 13)
                foreground = Color(0xD1D5DB)
            }))
            add(stepCard("2. Control Centre", JLabel("<html>Swipe down on iPhone/iPad (or Menu Bar on Mac) to open Screen Mirroring, or connect directly via USB.</html>").apply {
                font = Font("Segoe UI", Font.PLAIN, 13)
                foreground = Color(0xD1D5DB)
            }))
            add(stepCard("3. Tap to Mirror", step3Body))
        }

        val actionBar = JPanel(FlowLayout(FlowLayout.CENTER, 10, 6)).apply {
            isOpaque = false
            alignmentX = Component.CENTER_ALIGNMENT
            add(actionButton("Settings", primary = true) { onOpenSettings() })
            add(actionButton("USB Setup") { onUsbHelp() })
            add(actionButton("Restart Receiver") { onRestart() })
            firewallButton = actionButton("Firewall Check") { onFirewallHelp() }
            add(firewallButton)
            add(actionButton("Copy IP") {
                if (currentIpsText.isNotBlank()) {
                    Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(currentIpsText), null)
                }
            })
            add(actionButton("Logs") { onOpenLogs() })
            add(actionButton("Fullscreen (F11)") { onToggleFullscreen() })
        }

        content.add(iconLabel)
        content.add(Box.createVerticalStrut(14))
        content.add(titleLabel)
        content.add(Box.createVerticalStrut(4))
        content.add(badgeLabel)
        content.add(Box.createVerticalStrut(24))
        content.add(identityCard)
        content.add(Box.createVerticalStrut(20))
        content.add(stepsRow)
        content.add(Box.createVerticalStrut(24))
        content.add(actionBar)

        centerWrap.add(content)
        add(centerWrap, BorderLayout.CENTER)
    }

    fun update(state: DesktopUiState) {
        val name = state.registeredName.ifBlank { "iMirror" }
        deviceNameLabel.text = name
        step3Body.text = "<html>Select <b>$name</b> to mirror your screen and audio in full resolution.</html>"

        currentIpsText = state.lanAddresses.joinToString(", ")
        networkLabel.text = if (currentIpsText.isNotEmpty()) {
            "LAN IP: $currentIpsText  ·  Port 7000"
        } else {
            "No active Wi-Fi/LAN IPv4 address detected"
        }

        when (state.protocolState) {
            ProtocolState.ADVERTISING -> {
                statusDot.foreground = Color(0x30D158)
                statusText.text = "Ready for AirPlay & USB connections"
            }
            ProtocolState.CONNECTED -> {
                statusDot.foreground = Color(0x0A84FF)
                statusText.text = "Connected: ${state.senderName}"
            }
            ProtocolState.ERROR -> {
                statusDot.foreground = Color(0xFF453A)
                statusText.text = state.errorMessage ?: "Receiver error — check port 7000 / firewall"
            }
            ProtocolState.DISABLED -> {
                statusDot.foreground = Color(0xFF9F0A)
                statusText.text = "Starting AirPlay receiver..."
            }
        }

        val usb = state.usbStatus
        usbStatusLabel.text = "USB: ${usb.summary}"
        usbDot.foreground = when (usb.state) {
            UsbConnectionState.STREAMING, UsbConnectionState.USB_HOTSPOT_READY -> Color(0x30D158)
            UsbConnectionState.ACTIVATING -> Color(0x60A5FA)
            UsbConnectionState.NEEDS_DRIVER, UsbConnectionState.UNAVAILABLE -> Color(0xFF9F0A)
            UsbConnectionState.NO_DEVICE -> Color(0x6B7280)
        }
    }

    fun setFirewallWarning(missingRule: Boolean) {
        firewallBanner.isVisible = missingRule
        if (::firewallButton.isInitialized) {
            firewallButton.text = if (missingRule) "⚠ Allow Firewall" else "Firewall Check"
            firewallButton.background = if (missingRule) Color(0xB45309) else Color(0x232734)
        }
    }

    private fun stepCard(title: String, bodyLabel: JLabel): JPanel =
        RoundedCard(Color(0x161922), Color(0x262B38)).apply {
            layout = BorderLayout(0, 8)
            border = BorderFactory.createEmptyBorder(14, 16, 14, 16)
            val header = JLabel(title).apply {
                font = Font("Segoe UI", Font.BOLD, 14)
                foreground = Color.WHITE
            }
            bodyLabel.verticalAlignment = SwingConstants.TOP
            add(header, BorderLayout.NORTH)
            add(bodyLabel, BorderLayout.CENTER)
        }

    private fun actionButton(label: String, primary: Boolean = false, onClick: () -> Unit): JButton =
        JButton(label).apply {
            font = Font("Segoe UI", if (primary) Font.BOLD else Font.PLAIN, 13)
            background = if (primary) Color(0x0A84FF) else Color(0x232734)
            foreground = Color.WHITE
            isFocusPainted = false
            border = BorderFactory.createEmptyBorder(9, 16, 9, 16)
            addActionListener { onClick() }
        }
}

private class RoundedCard(
    private val fillColor: Color,
    private val borderColor: Color
) : JPanel() {
    init {
        isOpaque = false
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g2.color = fillColor
        g2.fillRoundRect(0, 0, width - 1, height - 1, 18, 18)
        g2.color = borderColor
        g2.drawRoundRect(0, 0, width - 1, height - 1, 18, 18)
        g2.dispose()
        super.paintComponent(g)
    }
}
