package com.adagiostream.android.service.persistence

import com.adagiostream.android.model.CarResumeStation
import com.adagiostream.android.testutil.TestFixtures
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File

/** beads_adagio-fgnl: the startup stream, car resume station and last played follow a channel's new ID. */
@RunWith(RobolectricTestRunner::class)
class ChannelIdPersistenceTest {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val service = PersistenceService(RuntimeEnvironment.getApplication(), json)
    private val settingsFile = File(RuntimeEnvironment.getApplication().filesDir, "settings.json")
    private val lastPlayedFile = File(RuntimeEnvironment.getApplication().filesDir, "last_played.txt")
    private val ids = mapOf("a:L" to "a:N")

    @Test
    fun `the startup stream and car resume station get their new IDs, once`() = runTest {
        service.saveSettings(service.loadSettings().copy(startupStreamID = "a:L", carResumeStation = CarResumeStation("a:L", "BBC One")))

        assertTrue(service.renameChannelIdsInSettings(ids))
        val renamed = service.loadSettings()
        assertEquals("a:N", renamed.startupStreamID)
        assertEquals(CarResumeStation("a:N", "BBC One"), renamed.carResumeStation)
        assertEquals("a:N", service.settings.value.startupStreamID)

        assertFalse(service.renameChannelIdsInSettings(ids))
    }

    @Test
    fun `unmapped settings stay and are not written`() = runTest {
        service.saveSettings(service.loadSettings().copy(startupStreamID = "u:other"))
        val text = settingsFile.readText()
        assertFalse(service.renameChannelIdsInSettings(ids))
        assertEquals(text, settingsFile.readText())
    }

    @Test
    fun `settings that can't be read are never written`() = runTest {
        val broken = """{"startupStreamID":"a:L", not json"""
        settingsFile.writeText(broken)
        assertFalse(service.renameChannelIdsInSettings(ids))
        assertEquals(broken, settingsFile.readText())
    }

    @Test
    fun `the last played channel gets its new ID, others stay as they are`() = runTest {
        service.saveLastPlayed(LastPlayed.Channel("a:L"))
        assertTrue(service.renameLastPlayedChannel(ids))
        assertEquals(LastPlayed.Channel("a:N"), service.loadLastPlayed())
        assertFalse(service.renameLastPlayedChannel(ids))

        service.saveLastPlayed(LastPlayed.Channel("u:other"))
        assertFalse(service.renameLastPlayedChannel(ids))
        assertEquals(LastPlayed.Channel("u:other"), service.loadLastPlayed())

        val track = LastPlayed.LibraryTrack(queue = TestFixtures.makeTracks(1), index = 0, positionMs = 5L, albumTitle = "A")
        service.saveLastPlayed(track)
        val text = lastPlayedFile.readText()
        assertFalse(service.renameLastPlayedChannel(ids))
        assertEquals(text, lastPlayedFile.readText())
    }

    @Test
    fun `a legacy plain-text last played is found too`() = runTest {
        lastPlayedFile.writeText("a:L")
        assertTrue(service.renameLastPlayedChannel(ids))
        assertEquals(LastPlayed.Channel("a:N"), service.loadLastPlayed())
    }
}
