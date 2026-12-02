package dev.imirror.desktop.ui

import dev.imirror.desktop.DesktopSettings
import dev.imirror.desktop.ResolutionPreset
import dev.imirror.desktop.WindowsIdentity
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Frame
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTextArea
import javax.swing.JTextField
import javax.swing.SwingUtilities

/**
 * In-memory ring buffer of recent logs for the desktop Log Viewer dialog.
 */
object DesktopLogBuffer {
    private const val MAX_LINES = 500
    private val lines = CopyOnWriteArrayList<String>()

    fun append(line: String) {
        lines.add(line)
        while (lines.size > MAX_LINES) {
            runCatching { lines.removeAt(0) }
        }
    }

    fun snapshot(): String = lines.joinToString("\n")
    fun clear() = lines.clear()
}

/**
 * Modal AirPlay PIN overlay shown when PIN pairing is enabled and an iOS/macOS device connects.
 */
class PinOverlayPanel : JPanel(GridBagLayout()) {
    private val codeLabel = JLabel("0000").apply {
        font = Font("Consolas", Font.BOLD, 56)
        foreground = Color.WHITE
        alignmentX = Component.CENTER_ALIGNMENT
    }

    init {
        background = Color(0, 0, 0, 195)
        isOpaque = true

        val box = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            background = Color(0x1C1F2A)
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(Color(0x3B82F6), 2),
                BorderFactory.createEmptyBorder(28, 44, 28, 44)
            )
            val title = JLabel("AirPlay Pairing PIN").apply {
                font = Font("Segoe UI", Font.BOLD, 20)
                foreground = Color.WHITE
                alignmentX = Component.CENTER_ALIGNMENT
            }
            val sub = JLabel("Enter this code on your iPhone, iPad, or Mac").apply {
                font = Font("Segoe UI", Font.PLAIN, 13)
                foreground = Color(0x9CA3AF)
                alignmentX = Component.CENTER_ALIGNMENT
            }
            add(title)
            add(Box.createVerticalStrut(8))
            add(sub)
            add(Box.createVerticalStrut(18))
            add(codeLabel)
        }
        add(box)
    }

    fun setPin(pin: String?) {
        if (pin != null) codeLabel.text = pin
        isVisible = pin != null
    }
}

class SettingsDialog(
    owner: Frame,
    current: DesktopSettings,
    private val onSave: (DesktopSettings) -> Unit
) : JDialog(owner, "iMirror Settings", true) {

    private val nameField = JTextField(current.displayName, 24).apply {
        putClientProperty("JTextField.placeholderText", WindowsIdentity.systemDeviceName())
    }
    private val resolutionCombo = JComboBox(ResolutionPreset.entries.toTypedArray()).apply {
        selectedItem = current.resolutionPreset
        renderer = object : javax.swing.DefaultListCellRenderer() {
            override fun getListCellRendererComponent(
                list: javax.swing.JList<*>, value: Any?, index: Int, isSelected: Boolean, cellHasFocus: Boolean
            ): Component {
                val label = (value as? ResolutionPreset)?.label ?: value.toString()
                return super.getListCellRendererComponent(list, label, index, isSelected, cellHasFocus)
            }
        }
    }
    private val audioCheck = JCheckBox("Enable AirPlay audio (AAC-ELD / AAC-LC / ALAC)", current.audioEnabled)
    private val pinCheck = JCheckBox("Require 4-digit PIN when connecting", current.pinAuthEnabled)
    private val onTopCheck = JCheckBox("Keep window always on top", current.alwaysOnTop)
    private val trayCheck = JCheckBox("Minimize to system tray when closed", current.minimizeToTray)
    private val debugCheck = JCheckBox("Show live FPS / debug HUD overlay (F12)", current.showDebugOverlay)

    init {
        defaultCloseOperation = DISPOSE_ON_CLOSE
        val form = JPanel(GridBagLayout()).apply {
            border = BorderFactory.createEmptyBorder(18, 20, 12, 20)
        }
        val gbc = GridBagConstraints().apply {
            anchor = GridBagConstraints.WEST
            fill = GridBagConstraints.HORIZONTAL
            insets = Insets(6, 4, 6, 4)
        }

        fun addRow(row: Int, label: String, comp: Component) {
            gbc.gridx = 0; gbc.gridy = row; gbc.weightx = 0.0
            form.add(JLabel(label), gbc)
            gbc.gridx = 1; gbc.weightx = 1.0
            form.add(comp, gbc)
        }

        addRow(0, "Receiver Name:", nameField)
        addRow(1, "Max Resolution:", resolutionCombo)

        gbc.gridx = 0; gbc.gridwidth = 2; gbc.weightx = 1.0
        gbc.gridy = 2; form.add(audioCheck, gbc)
        gbc.gridy = 3; form.add(pinCheck, gbc)
        gbc.gridy = 4; form.add(onTopCheck, gbc)
        gbc.gridy = 5; form.add(trayCheck, gbc)
        gbc.gridy = 6; form.add(debugCheck, gbc)

        val note = JLabel("iMirror is 100% free & open-source (GPL-3.0) — no watermark, no time or resolution limits.").apply {
            font = Font("Segoe UI", Font.PLAIN, 11)
            foreground = Color(0x9CA3AF)
        }
        gbc.gridy = 7
        gbc.insets = Insets(12, 4, 4, 4)
        form.add(note, gbc)

        val buttons = JPanel(FlowLayout(FlowLayout.RIGHT, 8, 10)).apply {
            val cancel = JButton("Cancel").apply { addActionListener { dispose() } }
            val save = JButton("Save & Apply").apply {
                background = Color(0x0A84FF)
                foreground = Color.WHITE
                addActionListener {
                    val updated = DesktopSettings(
                        displayName = nameField.text.trim().take(63),
                        resolutionPreset = resolutionCombo.selectedItem as ResolutionPreset,
                        audioEnabled = audioCheck.isSelected,
                        pinAuthEnabled = pinCheck.isSelected,
                        alwaysOnTop = onTopCheck.isSelected,
                        minimizeToTray = trayCheck.isSelected,
                        showDebugOverlay = debugCheck.isSelected,
                    )
                    dispose()
                    onSave(updated)
                }
            }
            add(cancel)
            add(save)
        }

        layout = BorderLayout()
        add(form, BorderLayout.CENTER)
        add(buttons, BorderLayout.SOUTH)
        pack()
        setLocationRelativeTo(owner)
    }
}

class LogsDialog(owner: Frame) : JDialog(owner, "iMirror Logs", false) {
    private val area = JTextArea(DesktopLogBuffer.snapshot()).apply {
        isEditable = false
        font = Font(Font.MONOSPACED, Font.PLAIN, 12)
    }

    init {
        layout = BorderLayout()
        add(JScrollPane(area).apply { preferredSize = Dimension(760, 420) }, BorderLayout.CENTER)
        val actions = JPanel(FlowLayout(FlowLayout.RIGHT)).apply {
            add(JButton("Refresh").apply { addActionListener { area.text = DesktopLogBuffer.snapshot() } })
            add(JButton("Copy All").apply {
                addActionListener {
                    Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(area.text), null)
                }
            })
            add(JButton("Clear").apply {
                addActionListener { DesktopLogBuffer.clear(); area.text = "" }
            })
            add(JButton("Close").apply { addActionListener { dispose() } })
        }
        add(actions, BorderLayout.SOUTH)
        pack()
        setLocationRelativeTo(owner)
    }
}

object FirewallHelper {
    fun showAndConfigure(owner: Frame) {
        val exePath = currentExecutablePath()
        val msg = """
            If your iPhone or iPad does not see this PC or fails to connect:
            1. Make sure your Wi-Fi network profile in Windows is set to "Private" (not Public).
            2. Windows Defender Firewall must allow inbound TCP port 7000 and UDP ports 5353, 6001, 6002 (or allow this app executable).

            Program path:
            $exePath

            Click "Add Firewall Rule (UAC)" to automatically allow this program through Windows Defender Firewall.
        """.trimIndent()

        val choices = arrayOf("Add Firewall Rule (UAC)", "Close")
        val selected = JOptionPane.showOptionDialog(
            owner,
            msg,
            "Windows Firewall Check",
            JOptionPane.YES_NO_OPTION,
            JOptionPane.INFORMATION_MESSAGE,
            null,
            choices,
            choices[0]
        )
        if (selected == 0) {
            Thread {
                val ok = addFirewallRulesElevated(exePath)
                SwingUtilities.invokeLater {
                    JOptionPane.showMessageDialog(
                        owner,
                        if (ok) "Windows Firewall rule added for iMirror!"
                        else "Could not add firewall rule automatically (UAC cancelled or failed).",
                        "Windows Firewall",
                        if (ok) JOptionPane.INFORMATION_MESSAGE else JOptionPane.WARNING_MESSAGE
                    )
                }
            }.start()
        }
    }

    private fun currentExecutablePath(): String {
        val cmd = ProcessHandle.current().info().command().orElse(null)
        if (!cmd.isNullOrBlank() && File(cmd).exists()) return cmd
        return File(System.getProperty("java.home"), "bin\\javaw.exe").absolutePath
    }

    private fun addFirewallRulesElevated(programPath: String): Boolean = runCatching {
        val escaped = programPath.replace("'", "''")
        val netshScript =
            "netsh advfirewall firewall delete rule name='iMirror AirPlay Receiver' 2>NUL 1>NUL; " +
            "netsh advfirewall firewall add rule name='iMirror AirPlay Receiver' dir=in action=allow program='$escaped' enable=yes profile=any"
        val pb = ProcessBuilder(
            "powershell.exe",
            "-NoProfile",
            "-Command",
            "Start-Process -FilePath 'powershell.exe' -Verb RunAs -Wait -ArgumentList '-NoProfile -ExecutionPolicy Bypass -Command \"$netshScript\"'"
        )
        pb.start().waitFor() == 0
    }.getOrDefault(false)
}
