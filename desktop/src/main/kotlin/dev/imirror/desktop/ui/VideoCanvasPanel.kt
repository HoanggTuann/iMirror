package dev.imirror.desktop.ui

import dev.imirror.desktop.PhotoFrameData
import dev.imirror.desktop.media.DoubleBufferedFrameHolder
import dev.imirror.receiver.airplay.StreamStats
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseMotionAdapter
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.SwingUtilities
import javax.swing.Timer

/**
 * Pure black aspect-fit video & photo canvas with zero watermarks.
 * Shows an auto-hiding top control bar on mouse movement; double-click or F11 toggles fullscreen.
 */
class VideoCanvasPanel(
    private val frameHolder: DoubleBufferedFrameHolder,
    private val onToggleFullscreen: () -> Unit,
    private val onToggleAlwaysOnTop: (Boolean) -> Unit,
    private val onOpenSettings: () -> Unit,
    private val onDisconnect: () -> Unit,
) : JPanel(BorderLayout()) {

    @Volatile private var photoImage: BufferedImage? = null
    @Volatile private var lastPhotoRef: PhotoFrameData? = null
    @Volatile private var senderTitle: String = "AirPlay"
    @Volatile private var isFullscreen = false
    @Volatile private var alwaysOnTop = false

    private val titleLabel = JLabel("Connected").apply {
        foreground = Color.WHITE
        font = Font("Segoe UI", Font.BOLD, 13)
    }

    private val statsBadge = JLabel("").apply {
        foreground = Color(0xA1A1AA)
        font = Font("Segoe UI", Font.PLAIN, 12)
    }

    private val pinTopBtn = overlayButton("Pin on Top") {
        alwaysOnTop = !alwaysOnTop
        updatePinButton()
        onToggleAlwaysOnTop(alwaysOnTop)
    }

    private val fullscreenBtn = overlayButton("Fullscreen (F11)") { onToggleFullscreen() }
    private val settingsBtn = overlayButton("Settings") { onOpenSettings() }
    private val disconnectBtn = overlayButton("Disconnect", Color(0x991B1B)) { onDisconnect() }

    private val topBar = JPanel(BorderLayout()).apply {
        background = Color(20, 20, 26, 215)
        border = BorderFactory.createEmptyBorder(8, 14, 8, 14)
        isVisible = false
    }

    private val hideControlsTimer = Timer(2500) {
        topBar.isVisible = false
        cursor = Cursor.getDefaultCursor()
    }.apply { isRepeats = false }

    private val hudRefreshTimer = Timer(250) {
        updateStatsBadge()
        if (StreamStats.overlayEnabled) repaint()
    }

    init {
        background = Color.BLACK
        isOpaque = true

        val leftInfo = JPanel(FlowLayout(FlowLayout.LEFT, 10, 0)).apply {
            isOpaque = false
            val dot = JLabel("●").apply {
                foreground = Color(0x30D158)
                font = Font("Segoe UI", Font.BOLD, 12)
            }
            add(dot)
            add(titleLabel)
            add(statsBadge)
        }
        val rightActions = JPanel(FlowLayout(FlowLayout.RIGHT, 8, 0)).apply {
            isOpaque = false
            add(pinTopBtn)
            add(fullscreenBtn)
            add(settingsBtn)
            add(disconnectBtn)
        }
        topBar.add(leftInfo, BorderLayout.WEST)
        topBar.add(rightActions, BorderLayout.EAST)
        add(topBar, BorderLayout.NORTH)

        frameHolder.onNewFrame = {
            SwingUtilities.invokeLater { repaint() }
        }

        addMouseMotionListener(object : MouseMotionAdapter() {
            override fun mouseMoved(e: MouseEvent) = revealOverlay()
            override fun mouseDragged(e: MouseEvent) = revealOverlay()
        })

        addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2 && SwingUtilities.isLeftMouseButton(e)) {
                    onToggleFullscreen()
                } else {
                    revealOverlay()
                }
            }
        })
    }

    fun startHudTimer() {
        if (!hudRefreshTimer.isRunning) hudRefreshTimer.start()
    }

    fun stopHudTimer() {
        hudRefreshTimer.stop()
        hideControlsTimer.stop()
        topBar.isVisible = false
    }

    fun setSessionInfo(sender: String, photo: PhotoFrameData?, fullscreen: Boolean, onTop: Boolean) {
        senderTitle = sender.ifBlank { "AirPlay" }
        titleLabel.text = senderTitle
        isFullscreen = fullscreen
        fullscreenBtn.text = if (fullscreen) "Exit Fullscreen (Esc)" else "Fullscreen (F11)"
        alwaysOnTop = onTop
        updatePinButton()

        if (photo !== lastPhotoRef) {
            lastPhotoRef = photo
            photoImage = if (photo != null) {
                runCatching { ImageIO.read(ByteArrayInputStream(photo.bytes)) }.getOrNull()
            } else {
                null
            }
            repaint()
        }
    }

    private fun updatePinButton() {
        pinTopBtn.text = if (alwaysOnTop) "Pinned" else "Pin on Top"
        pinTopBtn.background = if (alwaysOnTop) Color(0x0A84FF) else Color(0x2C2C34)
    }

    private fun revealOverlay() {
        if (!topBar.isVisible) topBar.isVisible = true
        hideControlsTimer.restart()
    }

    private fun updateStatsBadge() {
        val w = StreamStats.videoWidth
        val h = StreamStats.videoHeight
        val fps = StreamStats.videoFps
        statsBadge.text = when {
            photoImage != null -> "Photo (${photoImage!!.width}x${photoImage!!.height})"
            w > 0 && h > 0 && fps > 0 -> "${w}x$h · ${fps} fps"
            w > 0 && h > 0 -> "${w}x$h"
            else -> ""
        }
    }

    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        val g2 = g as Graphics2D
        g2.color = Color.BLACK
        g2.fillRect(0, 0, width, height)

        val img = photoImage ?: frameHolder.currentFrame()
        if (img != null && img.width > 0 && img.height > 0 && width > 0 && height > 0) {
            val scale = minOf(width.toDouble() / img.width, height.toDouble() / img.height)
            val drawW = (img.width * scale).toInt().coerceAtLeast(1)
            val drawH = (img.height * scale).toInt().coerceAtLeast(1)
            val drawX = (width - drawW) / 2
            val drawY = (height - drawH) / 2

            if (drawW != img.width || drawH != img.height) {
                g2.setRenderingHint(
                    RenderingHints.KEY_INTERPOLATION,
                    RenderingHints.VALUE_INTERPOLATION_BILINEAR
                )
            }
            g2.drawImage(img, drawX, drawY, drawW, drawH, null)
        } else {
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            g2.color = Color(0x8E8E93)
            g2.font = Font("Segoe UI", Font.PLAIN, 15)
            val msg = "Connecting AirPlay stream..."
            val fm = g2.fontMetrics
            g2.drawString(msg, (width - fm.stringWidth(msg)) / 2, height / 2)
        }

        if (StreamStats.overlayEnabled) {
            drawDebugHud(g2)
        }
    }

    private fun drawDebugHud(g2: Graphics2D) {
        g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        val lines = StreamStats.summary().lines()
        val font = Font(Font.MONOSPACED, Font.PLAIN, 12)
        g2.font = font
        val fm = g2.fontMetrics
        val pad = 10
        val boxW = (lines.maxOfOrNull { fm.stringWidth(it) } ?: 200) + pad * 2
        val boxH = lines.size * fm.height + pad * 2
        val yOffset = if (topBar.isVisible) topBar.height + 16 else 18

        g2.color = Color(0, 0, 0, 175)
        g2.fillRoundRect(18, yOffset, boxW, boxH, 10, 10)
        g2.color = Color(0x00FF66)
        lines.forEachIndexed { idx, line ->
            g2.drawString(line, 18 + pad, yOffset + pad + fm.ascent + idx * fm.height)
        }
    }

    private fun overlayButton(text: String, bg: Color = Color(0x2C2C34), onClick: () -> Unit): JButton =
        JButton(text).apply {
            background = bg
            foreground = Color.WHITE
            font = Font("Segoe UI", Font.PLAIN, 12)
            isFocusPainted = false
            border = BorderFactory.createEmptyBorder(6, 12, 6, 12)
            addActionListener { onClick() }
        }
}
