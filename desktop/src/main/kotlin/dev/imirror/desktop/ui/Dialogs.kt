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
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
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
    fun currentExecutablePath(): String {
        val cmd = ProcessHandle.current().info().command().orElse(null)
        if (!cmd.isNullOrBlank() && File(cmd).exists()) return cmd
        return File(System.getProperty("java.home"), "bin\\javaw.exe").absolutePath
    }

    /**
     * Checks whether Windows Defender Firewall is active without an inbound allow rule for the
     * running executable (`iMirror.exe` or `javaw.exe`). Non-elevated, safe to call on IO thread.
     */
    fun isFirewallRuleMissing(): Boolean {
        val os = System.getProperty("os.name").orEmpty()
        if (!os.contains("Windows", ignoreCase = true)) return false
        val exePath = currentExecutablePath()
        return runCatching {
            val escaped = exePath.replace("'", "''")
            val script = """
                ${'$'}anyEnabled = @(Get-NetFirewallProfile -ErrorAction SilentlyContinue | Where-Object { ${'$'}_.Enabled -eq ${'$'}true }).Count -gt 0
                if (-not ${'$'}anyEnabled) { 'OK'; exit 0 }
                ${'$'}apps = Get-NetFirewallApplicationFilter -ErrorAction SilentlyContinue | Where-Object { ${'$'}_.Program -ieq '$escaped' }
                ${'$'}allowed = ${'$'}apps | Get-NetFirewallRule -ErrorAction SilentlyContinue | Where-Object {
                    ${'$'}_.Enabled -eq 'True' -and ${'$'}_.Direction -eq 'Inbound' -and ${'$'}_.Action -eq 'Allow'
                }
                if (${'$'}allowed) { 'OK' } else { 'MISSING' }
            """.trimIndent()
            val b64 = Base64.getEncoder().encodeToString(script.toByteArray(Charsets.UTF_16LE))
            val p = ProcessBuilder("powershell.exe", "-NoProfile", "-EncodedCommand", b64)
                .redirectErrorStream(true)
                .start()
            val out = p.inputStream.bufferedReader().readText().trim()
            p.waitFor(5, TimeUnit.SECONDS)
            out.contains("MISSING")
        }.getOrDefault(false)
    }

    fun showAndConfigure(owner: Frame, onRuleUpdated: () -> Unit = {}) {
        val exePath = currentExecutablePath()
        val missing = isFirewallRuleMissing()
        val statusLine = if (missing) {
            "STATUS: NO inbound Windows Firewall rule found for iMirror — iPhone/iPad can see this PC name via mDNS, but TCP port 7000 connection will fail until allowed!\n\n"
        } else {
            "STATUS: Inbound Windows Firewall allow rule appears present for this program.\n\n"
        }
        val msg = statusLine + """
            Checklist if iPhone/iPad sees this PC name but fails to connect:
            1. Click "Add Firewall Rule (UAC)" below to allow this executable on all profiles (Private & Public / Hotspot).
            2. If you enabled "Require 4-digit PIN" in Settings, try turning PIN OFF while testing first.

            Program path:
            $exePath
        """.trimIndent()

        val choices = arrayOf("Add Firewall Rule (UAC)", "Close")
        val selected = JOptionPane.showOptionDialog(
            owner,
            msg,
            "Windows Firewall Check",
            JOptionPane.YES_NO_OPTION,
            if (missing) JOptionPane.WARNING_MESSAGE else JOptionPane.INFORMATION_MESSAGE,
            null,
            choices,
            choices[0]
        )
        if (selected == 0) {
            Thread {
                val ok = addFirewallRulesElevated(exePath)
                onRuleUpdated()
                SwingUtilities.invokeLater {
                    JOptionPane.showMessageDialog(
                        owner,
                        if (ok) "Windows Firewall rule added for iMirror!\nTry Screen Mirroring on your iPhone/iPad now."
                        else "Could not add firewall rule automatically (UAC cancelled or failed).",
                        "Windows Firewall",
                        if (ok) JOptionPane.INFORMATION_MESSAGE else JOptionPane.WARNING_MESSAGE
                    )
                }
            }.start()
        }
    }

    private fun addFirewallRulesElevated(programPath: String): Boolean = runCatching {
        val escaped = programPath.replace("'", "''")
        val innerScript = """
            Remove-NetFirewallRule -DisplayName 'iMirror AirPlay Receiver' -ErrorAction SilentlyContinue
            New-NetFirewallRule -DisplayName 'iMirror AirPlay Receiver' -Direction Inbound -Action Allow -Program '$escaped' -Profile Any -Enabled True | Out-Null
        """.trimIndent()
        val innerB64 = Base64.getEncoder().encodeToString(innerScript.toByteArray(Charsets.UTF_16LE))
        val outerScript = "\$p = Start-Process -FilePath 'powershell.exe' -Verb RunAs -Wait -PassThru -ArgumentList '-NoProfile','-ExecutionPolicy','Bypass','-EncodedCommand','$innerB64'; exit \$p.ExitCode"
        val outerB64 = Base64.getEncoder().encodeToString(outerScript.toByteArray(Charsets.UTF_16LE))
        val pb = ProcessBuilder("powershell.exe", "-NoProfile", "-EncodedCommand", outerB64)
        val proc = pb.start()
        proc.waitFor(30, TimeUnit.SECONDS) && proc.exitValue() == 0
    }.getOrDefault(false)
}
