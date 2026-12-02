package dev.imirror.desktop.ui

import java.awt.BasicStroke
import java.awt.Color
import java.awt.GradientPaint
import java.awt.Image
import java.awt.RenderingHints
import java.awt.geom.Path2D
import java.awt.geom.RoundRectangle2D
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import javax.imageio.ImageIO

/**
 * Generates clean multi-resolution vector icons for the window, system tray, and Windows `.ico`.
 */
object AppIcon {

    fun createWindowIcons(): List<Image> =
        listOf(16, 32, 48, 64, 128, 256).map { renderIcon(it) }

    fun renderIcon(size: Int): BufferedImage {
        val img = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)

        val pad = size * 0.06f
        val box = size - pad * 2f
        val arc = size * 0.24f

        g.paint = GradientPaint(0f, 0f, Color(0x0A84FF), size.toFloat(), size.toFloat(), Color(0x5E5CE6))
        g.fill(RoundRectangle2D.Float(pad, pad, box, box, arc, arc))

        // Inner screen outline
        val strokeW = (size * 0.065f).coerceAtLeast(1.4f)
        g.stroke = BasicStroke(strokeW, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
        g.color = Color.WHITE

        val sx = size * 0.24f
        val sy = size * 0.27f
        val sw = size * 0.52f
        val sh = size * 0.36f
        g.draw(RoundRectangle2D.Float(sx, sy, sw, sh, size * 0.07f, size * 0.07f))

        // AirPlay-style bottom triangle
        val tri = Path2D.Float().apply {
            moveTo(size * 0.50f, size * 0.56f)
            lineTo(size * 0.35f, size * 0.76f)
            lineTo(size * 0.65f, size * 0.76f)
            closePath()
        }
        g.fill(tri)
        g.dispose()
        return img
    }

    /** Encodes a multi-size Windows `.ico` (PNG-compressed entries, Windows Vista+ compatible). */
    fun buildIcoBytes(): ByteArray {
        val sizes = listOf(16, 32, 48, 64, 128, 256)
        val pngEntries = sizes.map { s ->
            val baos = ByteArrayOutputStream()
            ImageIO.write(renderIcon(s), "PNG", baos)
            s to baos.toByteArray()
        }

        val out = ByteArrayOutputStream()
        val dos = DataOutputStream(out)
        fun writeLE16(v: Int) { dos.write(v and 0xFF); dos.write((v ushr 8) and 0xFF) }
        fun writeLE32(v: Int) {
            dos.write(v and 0xFF)
            dos.write((v ushr 8) and 0xFF)
            dos.write((v ushr 16) and 0xFF)
            dos.write((v ushr 24) and 0xFF)
        }

        writeLE16(0) // reserved
        writeLE16(1) // ICO type
        writeLE16(pngEntries.size)

        var offset = 6 + pngEntries.size * 16
        for ((size, png) in pngEntries) {
            dos.write(if (size >= 256) 0 else size)
            dos.write(if (size >= 256) 0 else size)
            dos.write(0) // palette
            dos.write(0) // reserved
            writeLE16(1) // color planes
            writeLE16(32) // bpp
            writeLE32(png.size)
            writeLE32(offset)
            offset += png.size
        }
        for ((_, png) in pngEntries) {
            dos.write(png)
        }
        dos.flush()
        return out.toByteArray()
    }
}
