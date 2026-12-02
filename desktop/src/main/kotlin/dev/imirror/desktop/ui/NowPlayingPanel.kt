package dev.imirror.desktop.ui

import dev.imirror.desktop.WindowsDacpClient
import dev.imirror.receiver.airplay.NowPlayingInfo
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.GridBagLayout
import java.awt.Image
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.ImageIcon
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JPanel

/**
 * Audio-only AirPlay now-playing card with album artwork and DACP playback controls.
 */
class NowPlayingPanel(
    private val onDacpCommand: (String) -> Unit,
    private val onDisconnect: () -> Unit,
) : JPanel(BorderLayout()) {

    private val artLabel = JLabel().apply {
        preferredSize = Dimension(240, 240)
        maximumSize = Dimension(240, 240)
        alignmentX = Component.CENTER_ALIGNMENT
    }

    private val titleLabel = JLabel("Audio Streaming").apply {
        font = Font("Segoe UI", Font.BOLD, 24)
        foreground = Color.WHITE
        alignmentX = Component.CENTER_ALIGNMENT
    }

    private val artistLabel = JLabel("").apply {
        font = Font("Segoe UI", Font.PLAIN, 16)
        foreground = Color(0xD1D5DB)
        alignmentX = Component.CENTER_ALIGNMENT
    }

    private val albumLabel = JLabel("").apply {
        font = Font("Segoe UI", Font.PLAIN, 14)
        foreground = Color(0x9CA3AF)
        alignmentX = Component.CENTER_ALIGNMENT
    }

    private var lastArtwork: ByteArray? = null

    init {
        background = Color(0x0D0F15)

        val center = JPanel(GridBagLayout()).apply { isOpaque = false }
        val card = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            border = BorderFactory.createEmptyBorder(24, 32, 24, 32)
        }

        val controls = JPanel(FlowLayout(FlowLayout.CENTER, 12, 0)).apply {
            isOpaque = false
            add(mediaButton("Prev") { onDacpCommand(WindowsDacpClient.CMD_PREV) })
            add(mediaButton("Play / Pause", primary = true) { onDacpCommand(WindowsDacpClient.CMD_PLAY_PAUSE) })
            add(mediaButton("Next") { onDacpCommand(WindowsDacpClient.CMD_NEXT) })
            add(mediaButton("Disconnect") { onDisconnect() })
        }

        artLabel.icon = ImageIcon(AppIcon.renderIcon(200))

        card.add(artLabel)
        card.add(Box.createVerticalStrut(20))
        card.add(titleLabel)
        card.add(Box.createVerticalStrut(6))
        card.add(artistLabel)
        card.add(Box.createVerticalStrut(4))
        card.add(albumLabel)
        card.add(Box.createVerticalStrut(22))
        card.add(controls)

        center.add(card)
        add(center, BorderLayout.CENTER)
    }

    fun update(info: NowPlayingInfo?) {
        if (info == null) return
        titleLabel.text = info.title ?: "Audio from ${info.senderName}"
        artistLabel.text = info.artist.orEmpty()
        albumLabel.text = info.album.orEmpty()

        val artBytes = info.artwork
        if (artBytes !== lastArtwork) {
            lastArtwork = artBytes
            val img = artBytes?.let { bytes ->
                runCatching { ImageIO.read(ByteArrayInputStream(bytes)) }.getOrNull()
            }
            artLabel.icon = if (img != null) {
                ImageIcon(img.getScaledInstance(240, 240, Image.SCALE_SMOOTH))
            } else {
                ImageIcon(AppIcon.renderIcon(200))
            }
        }
    }

    private fun mediaButton(text: String, primary: Boolean = false, onClick: () -> Unit): JButton =
        JButton(text).apply {
            font = Font("Segoe UI", Font.BOLD, 13)
            background = if (primary) Color(0x0A84FF) else Color(0x232734)
            foreground = Color.WHITE
            isFocusPainted = false
            border = BorderFactory.createEmptyBorder(9, 18, 9, 18)
            addActionListener { onClick() }
        }
}
