package dev.imirror.desktop.ui

import java.io.File

/**
 * CLI helper invoked during packaging (`:desktop:generateWindowsIcon`) to write `iMirror.ico`.
 */
fun main(args: Array<String>) {
    val outPath = args.firstOrNull() ?: "build/iMirror.ico"
    val file = File(outPath)
    file.parentFile?.mkdirs()
    file.writeBytes(AppIcon.buildIcoBytes())
    println("Wrote Windows icon: ${file.absolutePath} (${file.length()} bytes)")
}
