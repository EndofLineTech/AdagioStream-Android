package com.adagiostream.android.model

import com.adagiostream.android.service.player.RepeatMode
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppSettingsTest {

    @Test
    fun `TextSizeMode XS has scale factor 0_8`() {
        assertEquals(0.8f, TextSizeMode.XS.scaleFactor)
    }

    @Test
    fun `TextSizeMode M has scale factor 1_0`() {
        assertEquals(1.0f, TextSizeMode.M.scaleFactor)
    }

    @Test
    fun `TextSizeMode ACCESSIBILITY_3 has scale factor 1_8`() {
        assertEquals(1.8f, TextSizeMode.ACCESSIBILITY_3.scaleFactor)
    }

    @Test
    fun `SortMode displayNames are correct`() {
        assertEquals("Account Order", SortMode.ACCOUNT_ORDER.displayName)
        assertEquals("Natural", SortMode.NATURAL.displayName)
        assertEquals("A-Z", SortMode.ALPHABETICAL.displayName)
    }

    @Test
    fun `AppSettings defaults are sensible`() {
        val defaults = AppSettings()
        assertEquals(5, defaults.bufferDurationSeconds) // iOS parity (parity-t68.62)
        assertEquals(true, defaults.saveAudioWhenPaused)
        assertEquals(AppearanceMode.SYSTEM, defaults.appearanceMode)
        assertEquals(TextSizeMode.M, defaults.textSizeMode)
        assertEquals(SortMode.ALPHABETICAL, defaults.sortMode)
        assertEquals(SortMode.ALPHABETICAL, defaults.groupSortMode)
        assertEquals(AutoSourceOrder.STREAMING_FIRST, defaults.autoSourceOrder)
    }

    @Test
    fun `offlineMode defaults false and survives a JSON round-trip`() {
        val json = Json { ignoreUnknownKeys = true }
        assertEquals(false, AppSettings().offlineMode)

        val decoded = json.decodeFromString<AppSettings>(
            json.encodeToString(AppSettings.serializer(), AppSettings(offlineMode = true)),
        )
        assertEquals(true, decoded.offlineMode)

        // Settings blobs written before baw.12 have no offlineMode key — must decode to false.
        assertEquals(false, json.decodeFromString<AppSettings>("{}").offlineMode)
    }

    @Test
    fun `expandedGroups defaults empty and survives a JSON round-trip`() {
        val json = Json { ignoreUnknownKeys = true }
        assertTrue(AppSettings().expandedGroups.isEmpty())

        // Includes the NUL-sentinel Favorites key alongside a real group named
        // "Favorites" — both must survive serialization as distinct entries.
        val keys = setOf("\u0000favorites", "Favorites", "Rock")
        val decoded = json.decodeFromString<AppSettings>(
            json.encodeToString(AppSettings.serializer(), AppSettings(expandedGroups = keys)),
        )
        assertEquals(keys, decoded.expandedGroups)

        // Settings blobs written before beads_adagio-59p.4.1 have no
        // expandedGroups key — must decode to empty (all collapsed).
        assertTrue(json.decodeFromString<AppSettings>("{}").expandedGroups.isEmpty())
    }

    @Test
    fun `TextSizeMode values are ordered by scale`() {
        val factors = TextSizeMode.entries.map { it.scaleFactor }
        assertEquals(factors.sorted(), factors)
    }

    @Test
    fun `TextSizeMode displayNames are all non-empty`() {
        TextSizeMode.entries.forEach { mode ->
            assert(mode.displayName.isNotBlank()) { "${mode.name} has blank displayName" }
        }
    }

    // ---- shuffle/repeat persistence round-trip (baw.9.4 / baw.16) -----------

    @Test
    fun `AppSettings round-trips shuffleEnabled and repeatMode through JSON`() {
        val json = Json { encodeDefaults = true }
        val settings = AppSettings(shuffleEnabled = true, repeatMode = RepeatMode.All)

        val encoded = json.encodeToString(AppSettings.serializer(), settings)
        val decoded = json.decodeFromString(AppSettings.serializer(), encoded)

        assertEquals(settings, decoded)
        // Pin the on-disk key/value shape — a silent rename here would strand
        // every user's persisted shuffle/repeat state on the next app read.
        assertTrue(
            "expected shuffleEnabled:true in persisted JSON but was: $encoded",
            encoded.contains("\"shuffleEnabled\":true"),
        )
        assertTrue(
            "expected repeatMode:All in persisted JSON but was: $encoded",
            encoded.contains("\"repeatMode\":\"All\""),
        )
    }

    @Test
    fun `AppSettings defaults shuffleEnabled false and repeatMode Off`() {
        val defaults = AppSettings()
        assertEquals(false, defaults.shuffleEnabled)
        assertEquals(RepeatMode.Off, defaults.repeatMode)
    }

    // ---- tab reorg (beads_adagio-15x) ---------------------------------------

    @Test
    fun `hasSeenTabReorgTip defaults false and survives a JSON round-trip`() {
        val json = Json { ignoreUnknownKeys = true }
        assertEquals(false, AppSettings().hasSeenTabReorgTip)

        val decoded = json.decodeFromString<AppSettings>(
            json.encodeToString(AppSettings.serializer(), AppSettings(hasSeenTabReorgTip = true)),
        )
        assertEquals(true, decoded.hasSeenTabReorgTip)

        // No key at all (pre-15x.4 blob) must decode to false, not throw.
        assertEquals(false, json.decodeFromString<AppSettings>("{}").hasSeenTabReorgTip)
    }

    @Test
    fun `a settings blob with the removed musicTabEnabled key still decodes`() {
        // beads_adagio-15x.3 removed AppSettings.musicTabEnabled. Pre-upgrade
        // users have this key sitting in their on-disk settings.json;
        // ignoreUnknownKeys must let it decode instead of falling back to
        // all-defaults (which would silently reset every other setting too).
        val json = Json { ignoreUnknownKeys = true }
        val legacyBlob = """{"musicTabEnabled":true,"debugLoggingEnabled":true}"""

        val decoded = json.decodeFromString<AppSettings>(legacyBlob)

        assertEquals(true, decoded.debugLoggingEnabled)
        assertEquals(false, decoded.hasSeenTabReorgTip)
    }

    /** parity-t68.14: AC1 and AC7. */
    @Test
    fun `settings saved before the car resume setting load whole, with it off`() {
        val old = """{"setupCompleted":true,"bufferDurationSeconds":12,"startupStreamID":"x:1","enabledGroups":["A"]}"""
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val loaded = json.decodeFromString<AppSettings>(old)
        assertEquals(AppSettings(setupCompleted = true, bufferDurationSeconds = 12, startupStreamID = "x:1", enabledGroups = setOf("A")), loaded)
        assertEquals(CarResume.OFF, loaded.carResume)
        val chosen = loaded.copy(carResume = CarResume.SPECIFIC_STATION, carResumeStation = CarResumeStation("x:2", "News"))
        assertEquals(chosen, json.decodeFromString<AppSettings>(json.encodeToString(AppSettings.serializer(), chosen)))
    }

    @Test
    fun `the car resume options read as on iOS`() {
        assertEquals(listOf("Off", "Last Played", "Specific Station"), CarResume.entries.map { it.displayName })
    }
}
