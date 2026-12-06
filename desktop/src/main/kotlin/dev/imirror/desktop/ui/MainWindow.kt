package dev.imirror.desktop.ui

import dev.imirror.desktop.DesktopUiState
import dev.imirror.desktop.WindowsAirPlayReceiver
import dev.imirror.receiver.airplay.StreamStats
import dev.imirror.receiver.service.ProtocolState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.swing.Swing
import java.awt.CardLayout
import java.awt.Dimension
import java.awt.MenuItem
import java.awt.PopupMenu
import java.awt.Rectangle
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.event.KeyEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import javax.swing.AbstractAction
import javax.swing.JComponent
import javax.swing.JFrame
import javax.swing.JPanel
import javax.swing.KeyStroke
import kotlin.system.exitProcess

/**
 * Main desktop window hosting Waiting, Video/Photo, Now Playing, PIN overlay,
 * fullscreen support, and System Tray integration.
 */
class MainWindow(
    private val receiver: WindowsAirPlayReceiver
) : JFrame("iMirror — AirPlay Receiver for Windows") {

    private val uiScope = CoroutineScope(Dispatchers.Swing + SupervisorJob())
    private val cards = CardLayout()
    private val cardPanel = JPanel(cards)

    private var isFullscreen = false
    private var windowedBounds: Rectangle? = null
    private var trayIcon: TrayIcon? = null
    private var lastState = DesktopUiState()

    private val pinOverlay = PinOverlayPanel().apply { isVisible = false }

    private val videoPanel: VideoCanvasPanel = VideoCanvasPanel(
        frameHolder = receiver.frameHolder,
        onToggleFullscreen = { toggleFullscreen() },
        onToggleAlwaysOnTop = { onTop ->
            isAlwaysOnTop = onTop
            receiver.setAlwaysOnTop(onTop)
        },
        onOpenSettings = { openSettings() },
        onDisconnect = { receiver.disconnectActiveSession() }
    )

    private val waitingPanel = WaitingPanel(
        onOpenSettings = { openSettings() },
        onUsbHelp = { openUsbSetupDialog() },
        onRestart = {
            Thread { receiver.applySettingsAndRestart(receiver.currentSettings()) }.start()
        },
        onFirewallHelp = {
            FirewallHelper.showAndConfigure(this) { checkFirewallStatusAsync() }
        },
        onOpenLogs = { LogsDialog(this).isVisible = true },
        onToggleFullscreen = { toggleFullscreen() }
    )

    private var usbSetupDialog: UsbSetupDialog? = null

    private fun openUsbSetupDialog() {
        val existing = usbSetupDialog
        if (existing != null && existing.isDisplayable) {
            existing.updateSnapshot(receiver.refreshUsbStatus())
            existing.toFront()
            return
        }
        val dlg = UsbSetupDialog(
            owner = this,
            initialStatus = receiver.refreshUsbStatus(),
            onRefresh = { receiver.refreshUsbStatus() },
            onConnectDirectUsb = { receiver.connectUsbNow() },
            onFirewallHelp = {
            FirewallHelper.showAndConfigure(this) { checkFirewallStatusAsync() }
        },
        )
        usbSetupDialog = dlg
        dlg.isVisible = true
    }

    private fun checkFirewallStatusAsync() {
        uiScope.launch(Dispatchers.IO) {
            val missing = FirewallHelper.isFirewallRuleMissing()
            launch(Dispatchers.Swing) {
                waitingPanel.setFirewallWarning(missing)
            }
        }
    }

    private val nowPlayingPanel = NowPlayingPanel(
        onDacpCommand = { cmd -> receiver.sendRemoteCommand(cmd) },
        onDisconnect = { receiver.disconnectActiveSession() }
    )

    init {
        iconImages = AppIcon.createWindowIcons()
        minimumSize = Dimension(720, 480)
        size = Dimension(1120, 700)
        setLocationRelativeTo(null)
        isAlwaysOnTop = receiver.currentSettings().alwaysOnTop
        defaultCloseOperation = DO_NOTHING_ON_CLOSE

        cardPanel.add(waitingPanel, CARD_WAITING)
        cardPanel.add(videoPanel, CARD_VIDEO)
        cardPanel.add(nowPlayingPanel, CARD_NOW_PLAYING)
        contentPane = cardPanel
        glassPane = pinOverlay

        installShortcuts()
        setupTrayIcon()
        checkFirewallStatusAsync()

        addWindowListener(object : WindowAdapter() {
            override fun windowClosing(e: WindowEvent) {
                if (receiver.currentSettings().minimizeToTray && trayIcon != null) {
                    isVisible = false
                } else {
                    shutdownAndExit()
                }
            }
        })

        uiScope.launch {
            receiver.uiState.collectLatest { state ->
                renderState(state)
            }
        }
    }

    private fun renderState(state: DesktopUiState) {
        lastState = state
        waitingPanel.update(state)
        usbSetupDialog?.takeIf { it.isShowing }?.updateSnapshot(state.usbStatus)
        pinOverlay.setPin(state.pairingPin)

        val showVideoOrPhoto = state.protocolState == ProtocolState.CONNECTED &&
            (state.hasVideoStream || state.photo != null)
        val showNowPlaying = state.protocolState == ProtocolState.CONNECTED &&
            !showVideoOrPhoto &&
            state.nowPlaying != null

        when {
            showVideoOrPhoto -> {
                videoPanel.setSessionInfo(
                    sender = state.senderName,
                    photo = state.photo,
                    fullscreen = isFullscreen,
                    onTop = isAlwaysOnTop
                )
                videoPanel.startHudTimer()
                cards.show(cardPanel, CARD_VIDEO)
            }
            showNowPlaying -> {
                videoPanel.stopHudTimer()
                nowPlayingPanel.update(state.nowPlaying)
                cards.show(cardPanel, CARD_NOW_PLAYING)
            }
            else -> {
                videoPanel.stopHudTimer()
                cards.show(cardPanel, CARD_WAITING)
            }
        }
    }

    private fun openSettings() {
        val current = receiver.currentSettings()
        SettingsDialog(this, current) { updated ->
            isAlwaysOnTop = updated.alwaysOnTop
            val needsRestart = updated.displayName != current.displayName ||
                updated.resolutionPreset != current.resolutionPreset ||
                updated.audioEnabled != current.audioEnabled ||
                updated.pinAuthEnabled != current.pinAuthEnabled
            if (needsRestart) {
                Thread { receiver.applySettingsAndRestart(updated) }.start()
            } else {
                receiver.setDebugOverlay(updated.showDebugOverlay)
                receiver.setAlwaysOnTop(updated.alwaysOnTop)
            }
        }.isVisible = true
    }

    fun toggleFullscreen() {
        setFullscreen(!isFullscreen)
    }

    private fun setFullscreen(enable: Boolean) {
        if (isFullscreen == enable) return
        isFullscreen = enable
        if (enable) {
            windowedBounds = bounds
            dispose()
            isUndecorated = true
            val screenBounds = graphicsConfiguration.bounds
            bounds = screenBounds
            isVisible = true
        } else {
            dispose()
            isUndecorated = false
            windowedBounds?.let { bounds = it }
            isVisible = true
        }
        renderState(lastState)
    }

    private fun installShortcuts() {
        val im = rootPane.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW)
        val am = rootPane.actionMap

        im.put(KeyStroke.getKeyStroke(KeyEvent.VK_F11, 0), "toggleFullscreen")
        am.put("toggleFullscreen", object : AbstractAction() {
            override fun actionPerformed(e: java.awt.event.ActionEvent?) = toggleFullscreen()
        })

        im.put(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), "exitFullscreen")
        am.put("exitFullscreen", object : AbstractAction() {
            override fun actionPerformed(e: java.awt.event.ActionEvent?) {
                if (isFullscreen) setFullscreen(false)
            }
        })

        im.put(KeyStroke.getKeyStroke(KeyEvent.VK_F12, 0), "toggleDebug")
        am.put("toggleDebug", object : AbstractAction() {
            override fun actionPerformed(e: java.awt.event.ActionEvent?) {
                receiver.setDebugOverlay(!StreamStats.overlayEnabled)
                videoPanel.repaint()
            }
        })

        im.put(KeyStroke.getKeyStroke(KeyEvent.VK_SPACE, 0), "playPause")
        am.put("playPause", object : AbstractAction() {
            override fun actionPerformed(e: java.awt.event.ActionEvent?) {
                receiver.sendRemoteCommand("playpause")
            }
        })
    }

    private fun setupTrayIcon() {
        if (!SystemTray.isSupported()) return
        runCatching {
            val tray = SystemTray.getSystemTray()
            val menu = PopupMenu().apply {
                add(MenuItem("Show iMirror").apply {
                    addActionListener { isVisible = true; extendedState = NORMAL; toFront() }
                })
                add(MenuItem("Settings...").apply {
                    addActionListener { isVisible = true; openSettings() }
                })
                add(MenuItem("Restart Receiver").apply {
                    addActionListener {
                        Thread { receiver.applySettingsAndRestart(receiver.currentSettings()) }.start()
                    }
                })
                addSeparator()
                add(MenuItem("Quit").apply {
                    addActionListener { shutdownAndExit() }
                })
            }
            val icon = TrayIcon(AppIcon.renderIcon(16), "iMirror AirPlay Receiver", menu).apply {
                isImageAutoSize = true
                addActionListener { isVisible = true; extendedState = NORMAL; toFront() }
            }
            tray.add(icon)
            trayIcon = icon
        }
    }

    fun shutdownAndExit() {
        uiScope.cancel()
        trayIcon?.let { runCatching { SystemTray.getSystemTray().remove(it) } }
        receiver.stop()
        dispose()
        exitProcess(0)
    }

    companion object {
        private const val CARD_WAITING = "waiting"
        private const val CARD_VIDEO = "video"
        private const val CARD_NOW_PLAYING = "now_playing"
    }
}
