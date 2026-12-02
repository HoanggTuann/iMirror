package dev.imirror.desktop

import com.formdev.flatlaf.FlatDarkLaf
import dev.imirror.desktop.ui.DesktopLogBuffer
import dev.imirror.desktop.ui.MainWindow
import dev.imirror.receiver.util.Logger
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import javax.swing.JDialog
import javax.swing.JFrame
import javax.swing.SwingUtilities
import javax.swing.UIManager

fun main() {
    configureLogging()
    configureLookAndFeel()

    val receiver = WindowsAirPlayReceiver()
    Runtime.getRuntime().addShutdownHook(Thread { receiver.stop() })

    SwingUtilities.invokeLater {
        val window = MainWindow(receiver)
        window.isVisible = true
        receiver.start()
    }
}

private fun configureLogging() {
    val fmt = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
    Logger.sink = Logger.LogSink { level, message, throwable ->
        val ts = LocalTime.now().format(fmt)
        val line = "[$ts/${level.name.first()}] $message"
        DesktopLogBuffer.append(line)
        System.err.println(line)
        if (throwable != null) {
            DesktopLogBuffer.append("  ${throwable::class.simpleName}: ${throwable.message}")
            throwable.printStackTrace(System.err)
        }
    }
}

private fun configureLookAndFeel() {
    System.setProperty("sun.java2d.d3d", "true")
    System.setProperty("flatlaf.useWindowDecorations", "true")
    FlatDarkLaf.setup()
    JFrame.setDefaultLookAndFeelDecorated(true)
    JDialog.setDefaultLookAndFeelDecorated(true)
    UIManager.put("Component.arc", 10)
    UIManager.put("Button.arc", 10)
    UIManager.put("TextComponent.arc", 8)
}
