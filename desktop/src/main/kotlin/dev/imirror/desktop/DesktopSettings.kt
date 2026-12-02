package dev.imirror.desktop

import dev.imirror.receiver.airplay.handshake.KeyValueStore
import dev.imirror.receiver.util.Logger
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Properties

enum class ResolutionPreset(val label: String, val width: Int, val height: Int) {
    P1080("1080p Full HD (1920x1080)", 1920, 1080),
    P1440("1440p QHD (2560x1440)", 2560, 1440),
    P2160("4K UHD (3840x2160)", 3840, 2160),
    AUTO("Auto (Monitor Native)", 0, 0);

    fun resolveDimensions(monitorWidth: Int, monitorHeight: Int): Pair<Int, Int> {
        if (this != AUTO) return width to height
        val w = monitorWidth.coerceIn(1280, 3840)
        val h = monitorHeight.coerceIn(720, 2160)
        return w to h
    }
}

data class DesktopSettings(
    val displayName: String = "",
    val resolutionPreset: ResolutionPreset = ResolutionPreset.P1080,
    val audioEnabled: Boolean = true,
    val pinAuthEnabled: Boolean = false,
    val alwaysOnTop: Boolean = false,
    val minimizeToTray: Boolean = false,
    val showDebugOverlay: Boolean = false,
) {
    val effectiveDisplayName: String
        get() = displayName.trim().take(63)
}

/**
 * File-backed [KeyValueStore] stored in `%APPDATA%\iMirror\` (or `~/.imirror`).
 */
class PropertiesKeyValueStore(private val file: File) : KeyValueStore {
    private val lock = Any()
    private val props = Properties()

    init {
        load()
    }

    private fun load() {
        synchronized(lock) {
            if (file.exists()) {
                runCatching {
                    FileInputStream(file).use { props.load(it) }
                }.onFailure { Logger.w("Failed loading properties from ${file.absolutePath}: ${it.message}") }
            }
        }
    }

    private fun save() {
        runCatching {
            file.parentFile?.mkdirs()
            FileOutputStream(file).use { props.store(it, "iMirror Windows data") }
        }.onFailure { Logger.e("Failed saving properties to ${file.absolutePath}", it) }
    }

    override fun getString(key: String): String? = synchronized(lock) {
        props.getProperty(key)
    }

    override fun putString(key: String, value: String) {
        synchronized(lock) {
            props.setProperty(key, value)
            save()
        }
    }

    override fun getInt(key: String, default: Int): Int = synchronized(lock) {
        props.getProperty(key)?.toIntOrNull() ?: default
    }

    override fun putInt(key: String, value: Int) {
        synchronized(lock) {
            props.setProperty(key, value.toString())
            save()
        }
    }

    override fun remove(key: String) {
        synchronized(lock) {
            props.remove(key)
            save()
        }
    }

    override fun allKeys(): Set<String> = synchronized(lock) {
        props.stringPropertyNames().toSet()
    }
}

object DesktopAppStorage {
    fun appDataDir(): File {
        val appData = System.getenv("APPDATA")
        return if (!appData.isNullOrBlank()) {
            File(appData, "iMirror")
        } else {
            File(System.getProperty("user.home"), ".imirror")
        }
    }

    fun settingsStore(): KeyValueStore = PropertiesKeyValueStore(File(appDataDir(), "settings.properties"))
    fun identityStore(): KeyValueStore = PropertiesKeyValueStore(File(appDataDir(), "identity.properties"))
    fun pairingStore(): KeyValueStore = PropertiesKeyValueStore(File(appDataDir(), "pairings.properties"))
}

class DesktopSettingsRepository(
    private val store: KeyValueStore = DesktopAppStorage.settingsStore()
) {
    fun load(): DesktopSettings {
        val presetName = store.getString(KEY_RESOLUTION)
        val preset = ResolutionPreset.entries.firstOrNull { it.name == presetName } ?: ResolutionPreset.P1080
        return DesktopSettings(
            displayName = store.getString(KEY_DISPLAY_NAME).orEmpty(),
            resolutionPreset = preset,
            audioEnabled = store.getString(KEY_AUDIO_ENABLED)?.toBooleanStrictOrNull() ?: true,
            pinAuthEnabled = store.getString(KEY_PIN_AUTH)?.toBooleanStrictOrNull() ?: false,
            alwaysOnTop = store.getString(KEY_ALWAYS_ON_TOP)?.toBooleanStrictOrNull() ?: false,
            minimizeToTray = store.getString(KEY_MINIMIZE_TO_TRAY)?.toBooleanStrictOrNull() ?: false,
            showDebugOverlay = store.getString(KEY_DEBUG_OVERLAY)?.toBooleanStrictOrNull() ?: false,
        )
    }

    fun save(settings: DesktopSettings) {
        store.putString(KEY_DISPLAY_NAME, settings.displayName.trim().take(63))
        store.putString(KEY_RESOLUTION, settings.resolutionPreset.name)
        store.putString(KEY_AUDIO_ENABLED, settings.audioEnabled.toString())
        store.putString(KEY_PIN_AUTH, settings.pinAuthEnabled.toString())
        store.putString(KEY_ALWAYS_ON_TOP, settings.alwaysOnTop.toString())
        store.putString(KEY_MINIMIZE_TO_TRAY, settings.minimizeToTray.toString())
        store.putString(KEY_DEBUG_OVERLAY, settings.showDebugOverlay.toString())
    }

    companion object {
        private const val KEY_DISPLAY_NAME = "display_name"
        private const val KEY_RESOLUTION = "resolution_preset"
        private const val KEY_AUDIO_ENABLED = "audio_enabled"
        private const val KEY_PIN_AUTH = "pin_auth_enabled"
        private const val KEY_ALWAYS_ON_TOP = "always_on_top"
        private const val KEY_MINIMIZE_TO_TRAY = "minimize_to_tray"
        private const val KEY_DEBUG_OVERLAY = "debug_overlay"
    }
}
