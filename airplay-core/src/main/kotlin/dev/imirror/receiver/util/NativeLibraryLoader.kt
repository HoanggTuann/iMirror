package dev.imirror.receiver.util

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * NativeLibraryLoader — loads JNI libraries (`playfair`, `alac`) on both Android and Windows/JVM.
 *
 * First tries standard `System.loadLibrary(name)` (used on Android APK and packaged `jpackage`
 * app-images where native DLLs live on `java.library.path`). If not found, checks for a bundled
 * resource at `/native/<os-arch>/<mappedName>` and extracts it to a persistent cache directory.
 */
object NativeLibraryLoader {

    private val loaded = HashSet<String>()

    @Synchronized
    fun load(name: String) {
        if (name in loaded) return
        val primaryError = try {
            System.loadLibrary(name)
            loaded.add(name)
            return
        } catch (t: UnsatisfiedLinkError) {
            t
        }

        val mapped = System.mapLibraryName(name)
        val platformDir = detectPlatformDir()
        val resourcePaths = listOf(
            "/native/$platformDir/$mapped",
            "/native/$mapped",
            "/$mapped"
        )

        for (resPath in resourcePaths) {
            val stream = NativeLibraryLoader::class.java.getResourceAsStream(resPath) ?: continue
            val targetDir = cacheDir()
            targetDir.mkdirs()
            val outFile = File(targetDir, mapped)
            stream.use { input ->
                val tmp = File(targetDir, "$mapped.tmp")
                Files.copy(input, tmp.toPath(), StandardCopyOption.REPLACE_EXISTING)
                runCatching { Files.move(tmp.toPath(), outFile.toPath(), StandardCopyOption.REPLACE_EXISTING) }
                    .onFailure {
                        if (!outFile.exists()) throw it
                        tmp.delete()
                    }
            }
            System.load(outFile.absolutePath)
            Logger.i("Loaded bundled native library: ${outFile.absolutePath}")
            loaded.add(name)
            return
        }

        throw primaryError
    }

    private fun detectPlatformDir(): String {
        val os = System.getProperty("os.name", "").lowercase()
        val arch = System.getProperty("os.arch", "").lowercase()
        val osPart = when {
            os.contains("win") -> "windows"
            os.contains("mac") || os.contains("darwin") -> "macos"
            else -> "linux"
        }
        val archPart = when {
            arch == "amd64" || arch == "x86_64" -> "x86_64"
            arch == "aarch64" || arch == "arm64" -> "arm64"
            else -> arch
        }
        return "$osPart-$archPart"
    }

    private fun cacheDir(): File {
        val localAppData = System.getenv("LOCALAPPDATA")
        val base = if (!localAppData.isNullOrBlank()) File(localAppData, "iMirror/native")
        else File(System.getProperty("java.io.tmpdir"), "imirror-native")
        return base
    }
}
