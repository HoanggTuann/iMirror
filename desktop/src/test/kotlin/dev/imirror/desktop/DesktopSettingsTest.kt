package dev.imirror.desktop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DesktopSettingsTest {

    @Rule
    @JvmField
    val tmp = TemporaryFolder()

    @Test
    fun `settings roundtrip persists all options`() {
        val file = File(tmp.root, "settings.properties")
        val repo = DesktopSettingsRepository(PropertiesKeyValueStore(file))
        val original = DesktopSettings(
            displayName = "Living Room PC",
            resolutionPreset = ResolutionPreset.P2160,
            audioEnabled = false,
            pinAuthEnabled = true,
            alwaysOnTop = true,
            minimizeToTray = true,
            showDebugOverlay = true
        )
        repo.save(original)

        val reloaded = DesktopSettingsRepository(PropertiesKeyValueStore(file)).load()
        assertEquals(original, reloaded)
    }

    @Test
    fun `resolution presets resolve exact dimensions and AUTO clamps monitor size`() {
        assertEquals(1920 to 1080, ResolutionPreset.P1080.resolveDimensions(3840, 2160))
        assertEquals(2560 to 1440, ResolutionPreset.P1440.resolveDimensions(1920, 1080))
        assertEquals(3840 to 2160, ResolutionPreset.P2160.resolveDimensions(1920, 1080))
        assertEquals(2560 to 1440, ResolutionPreset.AUTO.resolveDimensions(2560, 1440))
        assertEquals(1280 to 720, ResolutionPreset.AUTO.resolveDimensions(800, 600))
    }

    @Test
    fun `display name resolution trims and caps at 63 chars`() {
        val longName = "A".repeat(80)
        assertEquals(63, WindowsIdentity.resolveDisplayName(longName).length)
        assertFalse(WindowsIdentity.resolveDisplayName("").isBlank())
    }

    @Test
    fun `persistent uuid remains stable across loads`() {
        val file = File(tmp.root, "id.properties")
        val store = PropertiesKeyValueStore(file)
        val first = WindowsIdentity.getPersistentUuid(store)
        val second = WindowsIdentity.getPersistentUuid(PropertiesKeyValueStore(file))
        assertEquals(first, second)
        assertTrue(first.length >= 32)
    }
}
