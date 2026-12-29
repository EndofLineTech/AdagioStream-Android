package com.adagiostream.android.ui.screens.settings

import com.adagiostream.android.model.AppSettings
import com.adagiostream.android.model.AppearanceMode
import com.adagiostream.android.model.CarResume
import com.adagiostream.android.model.CarResumeStation
import com.adagiostream.android.model.Channel
import com.adagiostream.android.model.ChannelGroup
import com.adagiostream.android.model.SortMode
import com.adagiostream.android.model.TextSizeMode
import com.adagiostream.android.service.account.AccountManager
import com.adagiostream.android.service.metadata.ESPNScoreService
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.service.persistence.SettingsLoadException
import com.adagiostream.android.service.persistence.StoredDataUnreadableException
import com.adagiostream.android.service.persistence.StoredForExport
import com.adagiostream.android.service.player.VLCPlayerWrapper
import com.adagiostream.android.testutil.MainDispatcherRule
import com.adagiostream.android.testutil.TestFixtures
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val updatedSettings = mutableListOf<AppSettings>()
    private val persistenceService = mockk<PersistenceService>(relaxed = true) {
        coEvery { loadSettings() } returns AppSettings()
        coEvery { updateSettings(any()) } coAnswers {
            firstArg<(AppSettings) -> AppSettings>().invoke(AppSettings()).also(updatedSettings::add)
        }
    }
    private val renamedChannelIds = MutableStateFlow<Map<String, String>>(emptyMap())
    private val accountManager = mockk<AccountManager>(relaxed = true) {
        coEvery { storedAccountsProblem() } returns null
        every { renamedChannelIds } returns this@SettingsViewModelTest.renamedChannelIds
        every { channelId(any()) } answers { this@SettingsViewModelTest.renamedChannelIds.value[firstArg()] ?: firstArg() }
    }
    private val vlcPlayerWrapper = mockk<VLCPlayerWrapper>(relaxed = true)
    private val espnScoreService = mockk<ESPNScoreService>(relaxed = true)
    private val downloadManager = mockk<com.adagiostream.android.service.download.DownloadManager>(relaxed = true)
    private val musicLibraryRepository =
        mockk<com.adagiostream.android.service.library.MusicLibraryRepository>(relaxed = true)
    private val progressQueue =
        mockk<com.adagiostream.android.service.audiobookshelf.ABSProgressSyncQueue>(relaxed = true)
    private val books =
        mockk<com.adagiostream.android.service.audiobookshelf.AudiobookPlaybackCoordinator>(relaxed = true)
    private val audiobookDownloads =
        mockk<com.adagiostream.android.service.download.AudiobookDownloadManager>(relaxed = true)
    private val memoryCache = mockk<coil3.memory.MemoryCache>(relaxed = true)
    private val diskCache = mockk<coil3.disk.DiskCache>(relaxed = true)
    private val imageLoader = mockk<coil3.ImageLoader>(relaxed = true) {
        every { memoryCache } returns this@SettingsViewModelTest.memoryCache
        every { diskCache } returns this@SettingsViewModelTest.diskCache
    }

    private fun createViewModel(): SettingsViewModel {
        return SettingsViewModel(
            persistenceService,
            accountManager,
            vlcPlayerWrapper,
            espnScoreService,
            downloadManager,
            musicLibraryRepository,
            progressQueue,
            books,
            audiobookDownloads,
            imageLoader,
        )
    }

    // --- Buffer Duration ---

    @Test
    fun `updateBufferDuration clamps below minimum`() = runTest {
        val vm = createViewModel()
        advanceUntilIdle()
        vm.updateBufferDuration(1)
        assertEquals(2, vm.settings.value.bufferDurationSeconds)
        vm.updateBufferDuration(2)
        assertEquals(2, vm.settings.value.bufferDurationSeconds)
    }

    @Test
    fun `updateBufferDuration clamps above maximum`() = runTest {
        val vm = createViewModel()
        advanceUntilIdle()
        vm.updateBufferDuration(20)
        assertEquals(15, vm.settings.value.bufferDurationSeconds)
    }

    @Test
    fun `updateBufferDuration accepts value in range`() = runTest {
        val vm = createViewModel()
        advanceUntilIdle()
        vm.updateBufferDuration(8)
        assertEquals(8, vm.settings.value.bufferDurationSeconds)
    }

    @Test
    fun `updateBufferDuration notifies VLCPlayerWrapper`() = runTest {
        val vm = createViewModel()
        advanceUntilIdle()
        vm.updateBufferDuration(12)
        verify { vlcPlayerWrapper.updateBufferDuration(12) }
    }

    @Test
    fun `updateBufferDuration persists settings`() = runTest {
        val vm = createViewModel()
        advanceUntilIdle()
        vm.updateBufferDuration(10)
        advanceUntilIdle()
        assertTrue(updatedSettings.any { it.bufferDurationSeconds == 10 })
    }

    // --- Save audio when paused (beads_adagio-6ir) ---

    @Test
    fun `updateSaveAudioWhenPaused reaches the player and is persisted`() = runTest {
        val vm = createViewModel()
        advanceUntilIdle()
        vm.updateSaveAudioWhenPaused(false)
        advanceUntilIdle()
        assertFalse(vm.settings.value.saveAudioWhenPaused)
        verify { vlcPlayerWrapper.saveAudioWhenPaused = false }
        assertFalse(updatedSettings.last().saveAudioWhenPaused)
    }

    // --- Android Auto, On Reconnect (parity-t68.14) ---

    @Test
    fun `the car resume setting and its station are persisted, and the station outlives the setting`() = runTest {
        var stored = AppSettings()
        coEvery { persistenceService.updateSettings(any()) } coAnswers {
            firstArg<(AppSettings) -> AppSettings>().invoke(stored).also { stored = it; updatedSettings += it }
        }
        val vm = createViewModel()
        advanceUntilIdle()
        vm.updateCarResume(CarResume.SPECIFIC_STATION)
        vm.updateCarResumeStation(TestFixtures.makeChannel(id = "x:2", name = "News", streamURL = "http://h/user/pass/2"))
        vm.updateCarResume(CarResume.OFF)
        advanceUntilIdle()
        assertEquals(CarResumeStation("x:2", "News"), updatedSettings.last().carResumeStation)
        assertEquals(CarResume.OFF, updatedSettings.last().carResume)

        vm.updateCarResumeStation(null)
        advanceUntilIdle()
        assertNull(updatedSettings.last().carResumeStation)
    }

    /** parity-t68.58 */
    @Test
    fun `the startup station steps through the channels that are shown`() = runTest {
        val jazz = TestFixtures.makeChannel(id = "x:1")
        val shown = listOf(jazz, TestFixtures.makeChannel(id = "x:2"))
        every { accountManager.channels } returns MutableStateFlow(shown + TestFixtures.makeChannel(id = "hidden"))
        every { accountManager.listWithoutTap(jazz) } returns shown
        val vm = createViewModel()
        advanceUntilIdle()
        vm.updateStartupStream("x:1")
        vm.playStartupStream()
        verify { vlcPlayerWrapper.playStartupStation(jazz, shown) }
    }

    @Test
    fun `the station row shows the channel's name now, the saved one while it is gone, or Choose`() {
        val news = TestFixtures.makeChannel(id = "x:2", name = "News 24")
        assertEquals("News 24", carResumeStationLabel(CarResumeStation("x:2", "News"), listOf(news)))
        assertEquals("News", carResumeStationLabel(CarResumeStation("x:2", "News"), emptyList()))
        assertEquals("Choose\u2026", carResumeStationLabel(null, listOf(news)))
    }

    @Test
    fun `searching the station picker keeps the groups that match`() {
        val news = TestFixtures.makeChannel(id = "x:2", name = "World News")
        val jazz = TestFixtures.makeChannel(id = "x:1", name = "Jazz")
        val groups = listOf(ChannelGroup("Music", listOf(jazz)), ChannelGroup("Talk", listOf(news, jazz)))
        assertEquals(groups, stationSearch(groups, " "))
        assertEquals(listOf(ChannelGroup("Talk", listOf(news))), stationSearch(groups, "news"))
    }

    // --- Appearance Mode ---

    @Test
    fun `updateAppearanceMode updates settings`() = runTest {
        val vm = createViewModel()
        advanceUntilIdle()
        vm.updateAppearanceMode(AppearanceMode.DARK)
        assertEquals(AppearanceMode.DARK, vm.settings.value.appearanceMode)
    }

    @Test
    fun `updateAppearanceMode persists`() = runTest {
        val vm = createViewModel()
        advanceUntilIdle()
        vm.updateAppearanceMode(AppearanceMode.LIGHT)
        advanceUntilIdle()
        assertTrue(updatedSettings.any { it.appearanceMode == AppearanceMode.LIGHT })
    }

    @Test
    fun `non-SXM save failure is exposed and can be retried`() = runTest {
        coEvery { persistenceService.updateSettings(any()) } throws
            SettingsLoadException(IllegalArgumentException("corrupt settings"))
        val vm = createViewModel()
        advanceUntilIdle()

        vm.updateAppearanceMode(AppearanceMode.DARK)
        advanceUntilIdle()

        assertEquals("Could not save settings. The existing settings file was not changed.", vm.settingsSaveError.value)

        coEvery { persistenceService.updateSettings(any()) } coAnswers {
            firstArg<(AppSettings) -> AppSettings>().invoke(AppSettings()).also(updatedSettings::add)
        }
        vm.retrySettingsSave()
        advanceUntilIdle()

        assertNull(vm.settingsSaveError.value)
        assertTrue(updatedSettings.any { it.appearanceMode == AppearanceMode.DARK })
    }

    @Test
    fun `settings save cancellation is not converted to a save error`() = runTest {
        coEvery { persistenceService.updateSettings(any()) } throws CancellationException("screen stopped")
        val vm = createViewModel()
        advanceUntilIdle()

        vm.updateAppearanceMode(AppearanceMode.DARK)
        advanceUntilIdle()

        assertNull(vm.settingsSaveError.value)
    }

    // --- Offline Mode (baw.12) ---

    @Test
    fun `updateOfflineMode updates settings and persists`() = runTest {
        val vm = createViewModel()
        advanceUntilIdle()
        vm.updateOfflineMode(true)
        advanceUntilIdle()
        assertEquals(true, vm.settings.value.offlineMode)
        assertTrue(updatedSettings.any { it.offlineMode })

        vm.updateOfflineMode(false)
        advanceUntilIdle()
        assertEquals(false, vm.settings.value.offlineMode)
        assertTrue(updatedSettings.any { !it.offlineMode })
    }

    // --- Tab reorg tip (beads_adagio-15x.4) ---

    @Test
    fun `markTabReorgTipSeen flips the flag and persists`() = runTest {
        val vm = createViewModel()
        advanceUntilIdle()
        assertEquals(false, vm.settings.value.hasSeenTabReorgTip)

        vm.markTabReorgTipSeen()
        advanceUntilIdle()

        assertEquals(true, vm.settings.value.hasSeenTabReorgTip)
        assertTrue(updatedSettings.any { it.hasSeenTabReorgTip })
    }

    // --- Text Size ---

    @Test
    fun `updateTextSizeMode updates settings`() = runTest {
        val vm = createViewModel()
        advanceUntilIdle()
        vm.updateTextSizeMode(TextSizeMode.XL)
        assertEquals(TextSizeMode.XL, vm.settings.value.textSizeMode)
    }

    // --- Sort Mode ---

    @Test
    fun `updateSortMode updates settings and notifies AccountManager`() = runTest {
        val vm = createViewModel()
        advanceUntilIdle()
        vm.updateSortMode(SortMode.NATURAL)
        assertEquals(SortMode.NATURAL, vm.settings.value.sortMode)
        verify { accountManager.updateSortMode(SortMode.NATURAL) }
    }

    @Test
    fun `updateGroupSortMode updates settings and notifies AccountManager`() = runTest {
        val vm = createViewModel()
        advanceUntilIdle()
        vm.updateGroupSortMode(SortMode.ACCOUNT_ORDER)
        assertEquals(SortMode.ACCOUNT_ORDER, vm.settings.value.groupSortMode)
        verify { accountManager.updateGroupSortMode(SortMode.ACCOUNT_ORDER) }
    }

    // --- Clear Favorites ---

    @Test
    fun `the startup stream and car station follow a channel's new ID (beads_adagio-fgnl)`() = runTest {
        val channel = Channel(id = "a:N", name = "One", streamURL = "http://h/1", group = "g")
        every { accountManager.channels } returns MutableStateFlow(listOf(channel))
        every { accountManager.listWithoutTap(channel) } returns listOf(channel)
        coEvery { persistenceService.loadSettings() } returns
            AppSettings(startupStreamID = "a:L", carResumeStation = CarResumeStation("a:L", "One"))
        val vm = createViewModel()
        advanceUntilIdle()

        renamedChannelIds.value = mapOf("a:L" to "a:N")
        advanceUntilIdle()

        assertEquals("a:N", vm.settings.value.startupStreamID)
        assertEquals(CarResumeStation("a:N", "One"), vm.settings.value.carResumeStation)
        vm.playStartupStream()
        verify(exactly = 1) { vlcPlayerWrapper.playStartupStation(channel, listOf(channel)) }
        // Not a change of the user's: never written by the next save.
        vm.updateBufferDuration(5)
        advanceUntilIdle()
        assertEquals(null, updatedSettings.last().startupStreamID)
    }

    @Test
    fun `the startup station starts once, also when the screen is recreated`() = runTest {
        val channel = Channel(id = "c1", name = "One", streamURL = "http://h/1", group = "g")
        every { accountManager.channels } returns MutableStateFlow(listOf(channel))
        every { accountManager.listWithoutTap(channel) } returns listOf(channel)
        coEvery { persistenceService.loadSettings() } returns AppSettings(startupStreamID = "c1")
        val vm = createViewModel()
        advanceUntilIdle()
        vm.playStartupStream()
        vm.playStartupStream() // after a rotation
        verify(exactly = 1) { vlcPlayerWrapper.playStartupStation(channel, listOf(channel)) }
    }

    /** beads_adagio-6xcy: the healthy accounts' channels come first; the one attempt waits for the retried account. */
    @Test
    fun `a startup station on the retried account plays once its retry loads`() = runTest {
        val a = Channel(id = "a:1", name = "A", streamURL = "http://h/a", group = "g")
        val b = Channel(id = "b:1", name = "B", streamURL = "http://h/b", group = "g")
        val channels = MutableStateFlow(listOf(a))
        val retrying = MutableStateFlow(true)
        every { accountManager.channels } returns channels
        every { accountManager.accountsRetrying } returns retrying
        every { accountManager.listWithoutTap(b) } returns listOf(a, b)
        coEvery { persistenceService.loadSettings() } returns AppSettings(startupStreamID = "b:1")
        val vm = createViewModel()
        advanceUntilIdle()
        vm.playStartupStream() // the early publish
        verify(exactly = 0) { vlcPlayerWrapper.playStartupStation(any(), any()) }
        channels.value = listOf(a, b)
        retrying.value = false
        vm.playStartupStream() // the full one
        vm.playStartupStream()
        verify(exactly = 1) { vlcPlayerWrapper.playStartupStation(b, listOf(a, b)) }
    }

    @Test
    fun `a startup station whose account fails its retry too uses up the attempt`() = runTest {
        val a = Channel(id = "a:1", name = "A", streamURL = "http://h/a", group = "g")
        val b = Channel(id = "b:1", name = "B", streamURL = "http://h/b", group = "g")
        val channels = MutableStateFlow(listOf(a))
        val retrying = MutableStateFlow(true)
        every { accountManager.channels } returns channels
        every { accountManager.accountsRetrying } returns retrying
        coEvery { persistenceService.loadSettings() } returns AppSettings(startupStreamID = "b:1")
        val vm = createViewModel()
        advanceUntilIdle()
        vm.playStartupStream()
        retrying.value = false
        vm.playStartupStream() // the retry failed: the attempt is used
        channels.value = listOf(a, b) // a later refresh brings it back
        vm.playStartupStream()
        verify(exactly = 0) { vlcPlayerWrapper.playStartupStation(any(), any()) }
    }

    @Test
    fun `clearAllFavorites delegates to AccountManager`() = runTest {
        val vm = createViewModel()
        advanceUntilIdle()
        vm.clearAllFavorites()
        advanceUntilIdle()
        coVerify { accountManager.clearAllFavorites() }
    }

    // --- Init loads settings ---

    @Test
    fun `init loads persisted settings`() = runTest {
        coEvery { persistenceService.loadSettings() } returns AppSettings(bufferDurationSeconds = 12)
        val vm = createViewModel()
        advanceUntilIdle()
        assertEquals(12, vm.settings.value.bufferDurationSeconds)
    }

    @Test
    fun `SXM group toggle delegates immediate save to account manager`() = runTest {
        val vm = createViewModel()
        advanceUntilIdle()

        vm.toggleSxmChannelGroup("Arbitrary Group")
        advanceUntilIdle()

        verify { accountManager.requestToggleSxmChannelGroup("Arbitrary Group") }
    }

    @Test
    fun `SXM inventory retry delegates provider and custom reload`() = runTest {
        val vm = createViewModel()
        advanceUntilIdle()

        vm.retrySxmChannelGroupInventory()
        advanceUntilIdle()

        coVerify { accountManager.retrySxmChannelGroupInventory() }
    }

    @Test
    fun `the export leaves out old M3U IDs that could not be moved (beads_adagio-fgnl Q1)`() = runTest {
        val old = "acct:c3e50abc-d4d8-36ec-8bc0-86344c6b30a0"
        val entries = listOf("$old#2", "acct:m3u2-7154ef3cf5ff759b277311f540abbf07", "acct:12").map {
            com.adagiostream.android.model.CustomPlaylistEntry(name = "E", streamURL = "http://h.example/1", sourceChannelID = it)
        }
        val playlist = com.adagiostream.android.model.CustomPlaylist(
            name = "P", groups = listOf(com.adagiostream.android.model.CustomPlaylistGroup(name = "G", entries = entries)),
        )
        val persisted = AppSettings(startupStreamID = old, carResumeStation = CarResumeStation(old, "BBC One"))
        coEvery { persistenceService.loadForExport() } returns StoredForExport(emptyList(), listOf(playlist), persisted)
        every { accountManager.accounts } returns MutableStateFlow(emptyList())
        val vm = createViewModel()
        advanceUntilIdle()

        vm.exportMyData()
        advanceUntilIdle()

        val text = requireNotNull(vm.exportJson.value)
        assertFalse(text, text.contains("c3e50abc"))
        val root = Json.parseToJsonElement(text).jsonObject
        val settings = root.getValue("settings").jsonObject
        assertEquals("null", settings.getValue("startupStreamID").toString())
        assertEquals("null", settings.getValue("carResumeStation").toString())
        val sources = root.getValue("customPlaylists").jsonArray.single().jsonObject.getValue("groups").jsonArray.single()
            .jsonObject.getValue("entries").jsonArray.map { it.jsonObject.getValue("sourceChannelID").toString() }
        assertEquals(listOf("null", "\"acct:m3u2-7154ef3cf5ff759b277311f540abbf07\"", "\"acct:12\""), sources)
    }

    @Test
    fun `old M3U IDs are UUID v3 only, bare or after an account, with their #n`() {
        val old = "c3e50abc-d4d8-36ec-8bc0-86344c6b30a0"
        for (id in listOf(old, "a:$old", "a:$old#3")) assertTrue(id, SettingsViewModel.isOldM3UId(id))
        for (id in listOf("a:m3u2-7154ef3cf5ff759b277311f540abbf07", "a:12", "a:bbc1", "a:${old.uppercase()}",
            "a:c3e50abc-d4d8-46ec-8bc0-86344c6b30a0", "a:c3e50abc-d4d8-36ec-cbc0-86344c6b30a0", "a:$old#x")) {
            assertFalse(id, SettingsViewModel.isOldM3UId(id))
        }
    }

    @Test
    fun `data export includes exact SXM group selection in settings`() = runTest {
        val selected = setOf("SiriusXM", "Arbitrary Group")
        val persisted = AppSettings(sxmChannelGroups = selected)
        every { persistenceService.loadSettingsSync() } returns persisted
        coEvery { persistenceService.loadForExport() } returns StoredForExport(emptyList(), emptyList(), persisted)
        every { accountManager.accounts } returns MutableStateFlow(emptyList())
        every { accountManager.channels } returns MutableStateFlow(emptyList())
        val vm = createViewModel()
        advanceUntilIdle()

        vm.exportMyData()
        advanceUntilIdle()

        val root = Json.parseToJsonElement(requireNotNull(vm.exportJson.value)).jsonObject
        val exported = root.getValue("settings").jsonObject
            .getValue("sxmChannelGroups").jsonArray
            .map { it.jsonPrimitive.content }
            .toSet()
        assertEquals(selected, exported)
    }

    @Test
    fun `data export includes explicit empty SXM group selection`() = runTest {
        val persisted = AppSettings(sxmChannelGroups = emptySet())
        every { persistenceService.loadSettingsSync() } returns persisted
        coEvery { persistenceService.loadForExport() } returns StoredForExport(emptyList(), emptyList(), persisted)
        every { accountManager.accounts } returns MutableStateFlow(emptyList())
        every { accountManager.channels } returns MutableStateFlow(emptyList())
        val vm = createViewModel()
        advanceUntilIdle()

        vm.exportMyData()
        advanceUntilIdle()

        val settings = Json.parseToJsonElement(requireNotNull(vm.exportJson.value))
            .jsonObject.getValue("settings").jsonObject
        assertTrue(settings.containsKey("sxmChannelGroups"))
        assertTrue(settings.getValue("sxmChannelGroups").jsonArray.isEmpty())
    }

    /** beads_adagio-g9c: an export that leaves out what can't be read would look complete, so there is none. */
    @Test
    fun `an export that can't read a part says which, and makes no file`() = runTest {
        coEvery { persistenceService.loadForExport() } throws StoredDataUnreadableException("loved songs", forGood = false)
        every { accountManager.accounts } returns MutableStateFlow(emptyList())
        every { accountManager.channels } returns MutableStateFlow(emptyList())
        val vm = createViewModel()
        advanceUntilIdle()

        vm.exportMyData()
        advanceUntilIdle()

        assertNull(vm.exportJson.value)
        assertFalse(vm.isExporting.value)
        assertEquals("Your loved songs can't be read right now. Restart your phone and try again. If this keeps happening, start over with Settings → Advanced → Delete All My Data.", vm.exportError.value)
        vm.clearExportError()
        assertNull(vm.exportError.value)
    }

    /** deuc.6: a part this version can't understand says so, with the way out (as iOS's .undecodable). */
    @Test
    fun `an export with a part this version can't understand says so, and makes no file`() = runTest {
        coEvery { persistenceService.loadForExport() } throws StoredDataUnreadableException("playlists", forGood = true)
        every { accountManager.accounts } returns MutableStateFlow(emptyList())
        every { accountManager.channels } returns MutableStateFlow(emptyList())
        val vm = createViewModel()
        advanceUntilIdle()

        vm.exportMyData()
        advanceUntilIdle()

        assertNull(vm.exportJson.value)
        assertEquals(
            "Your playlists can't be read by this version of the app. Update the app, " +
                "or start over with Settings → Advanced → Delete All My Data.",
            vm.exportError.value,
        )
    }

    @Test
    fun `an export while the accounts can't be read says so, and makes no file`() = runTest {
        val problem = com.adagiostream.android.service.persistence.AccountsUnreadableException().message
        coEvery { accountManager.storedAccountsProblem() } returns problem
        every { accountManager.accounts } returns MutableStateFlow(emptyList())
        every { accountManager.channels } returns MutableStateFlow(emptyList())
        val vm = createViewModel()
        advanceUntilIdle()

        vm.exportMyData()
        advanceUntilIdle()

        assertNull(vm.exportJson.value)
        assertEquals(problem, vm.exportError.value)
    }

    /** beads_adagio-lqf4: iOS's message, and no file. */
    @Test
    fun `an export while an account of an unknown type is stored says so, and makes no file`() = runTest {
        coEvery { persistenceService.loadForExport() } throws
            com.adagiostream.android.service.persistence.UnknownAccountsException()
        every { accountManager.accounts } returns MutableStateFlow(emptyList())
        every { accountManager.channels } returns MutableStateFlow(emptyList())
        val vm = createViewModel()
        advanceUntilIdle()

        vm.exportMyData()
        advanceUntilIdle()

        assertNull(vm.exportJson.value)
        assertEquals(
            "Some of your saved accounts can't be read by this version of the app, so nothing was exported. " +
                "Update the app and try again.",
            vm.exportError.value,
        )
    }

    /** beads_adagio-lqf4: accounts that can't be read when exporting give their own message, not the generic one. */
    @Test
    fun `an export that finds the accounts unreadable says so, and makes no file`() = runTest {
        val problem = com.adagiostream.android.service.persistence.AccountsUnreadableException()
        coEvery { persistenceService.loadForExport() } throws problem
        every { accountManager.accounts } returns MutableStateFlow(emptyList())
        every { accountManager.channels } returns MutableStateFlow(emptyList())
        val vm = createViewModel()
        advanceUntilIdle()

        vm.exportMyData()
        advanceUntilIdle()

        assertNull(vm.exportJson.value)
        assertEquals(problem.message, vm.exportError.value)
    }

    /** The export's favourites: channel name, and account name when known (PO, parity-a41). */
    private fun favoritesOf(json: String) = Json.parseToJsonElement(json).jsonObject.getValue("favorites").jsonArray.map { f ->
        f.jsonObject.let { it.getValue("channelName").jsonPrimitive.content to it["accountName"]?.jsonPrimitive?.content }
    }

    /**
     * beads_adagio-63ba (parity-a41, parity-59e): favourites are exported as channel name and the account's display
     * name only: no channel ID, no host (one can hold a per-user token, as bob.sesame here), no user name. A display
     * name that holds a login gives the account type's default instead.
     */
    @Test
    fun `favourites are exported by channel and account name, with no ID, host or login`() = runTest {
        every { persistenceService.loadSettingsSync() } returns AppSettings()
        coEvery { persistenceService.loadForExport() } returns StoredForExport(
            emptyList(), emptyList(), AppSettings(),
            favorites = listOf(
                "a:1\nbob.sesame.cdn.example\nhash1\n1\nJazz FM",
                "Old|http://tv.example:8080/live/fan/made-up-pw/2.ts",
                // B7: a channel not loaded, as an account that is off may not be: named from what finds it again.
                "b:7\nbob.sesame.cdn.example\nhash2\n7\nOff Air",
                "c:9\nx\n9\nOdd",
                "entry-1",
            ),
        )
        val tv = com.adagiostream.android.model.AccountType.XtreamCodes("http://bob.sesame.cdn.example", "fan", "made-up-pw")
        every { accountManager.accounts } returns MutableStateFlow(
            listOf(
                com.adagiostream.android.model.Account("a", "My TV", tv),
                com.adagiostream.android.model.Account("b", "fan's box", tv, isEnabled = false),
            ),
        )
        every { accountManager.channelsOfEveryAccount } returns listOf(
            TestFixtures.makeChannel(name = "Jazz FM")
                .copy(id = "a:1", accountId = "a", streamURL = "http://bob.sesame.cdn.example/live/fan/made-up-pw/1.ts"),
            // A playlist entry with a share's default name: its host.
            TestFixtures.makeChannel(name = "bob.sesame.cdn.example").copy(id = "entry-1", streamURL = "http://bob.sesame.cdn.example/2.ts"),
        )
        val vm = createViewModel()
        advanceUntilIdle()

        vm.exportMyData()
        advanceUntilIdle()

        val json = requireNotNull(vm.exportJson.value)
        assertEquals(
            listOf("Jazz FM" to "My TV", "Old" to null, "Off Air" to "Xtream Codes", "(channel from a disabled account)" to null, "Shared Stream" to null),
            favoritesOf(json),
        )
        for (secret in listOf("bob", "sesame", "fan", "made-up-pw", "tv.example", "a:1", "b:7", "hash1", "://")) {
            assertFalse(secret, json.contains(secret))
        }
    }

    /** parity-0l4 (a3ev): an account that is off is not loaded; its favourite is exported by its stored name and account. */
    @Test
    fun `a favourite of an account that is off is exported by its stored name`() = runTest {
        every { persistenceService.loadSettingsSync() } returns AppSettings()
        coEvery { persistenceService.loadForExport() } returns StoredForExport(
            emptyList(), emptyList(), AppSettings(),
            favorites = listOf("b:7\nbob.sesame.cdn.example\nhash2\n7\nOff Air"),
        )
        val tv = com.adagiostream.android.model.AccountType.XtreamCodes("http://bob.sesame.cdn.example", "fan", "made-up-pw")
        every { accountManager.accounts } returns MutableStateFlow(
            listOf(com.adagiostream.android.model.Account("b", "Kitchen TV", tv, isEnabled = false)),
        )
        every { accountManager.channelsOfEveryAccount } returns emptyList()
        val vm = createViewModel()
        advanceUntilIdle()

        vm.exportMyData()
        advanceUntilIdle()

        val json = requireNotNull(vm.exportJson.value)
        assertEquals(listOf("Off Air" to "Kitchen TV"), favoritesOf(json))
        assertFalse(json.contains("b:7"))
    }

    /** beads_adagio-lqf4: also those of accounts that are off or failed to load; never a login or host of their address. */
    @Test
    fun `the export lists the stored favourites, not those in memory, without logins`() = runTest {
        every { persistenceService.loadSettingsSync() } returns AppSettings()
        coEvery { persistenceService.loadForExport() } returns StoredForExport(
            emptyList(), emptyList(), AppSettings(),
            favorites = listOf(
                "Jazz FM|http://tv.example:8080/bob/sesame/42.ts", "Off|Air|rtsp://alice:hunter2@cam.example/s",
                "UK|BBC: One|http://carol:pw3@h/x", "FR|TF1:HD|http://h.example/1.ts",
                "V6|http://[2001:db8::1]:8080/live/dave/pw4/7.ts", "No address",
                // cahj: the kept copy of an old favourite.
                "\u0000abc123\nKept|http://kept.example (ts)",
                "http://erin:pw5@bare.example/1.ts",
            ),
        )
        every { accountManager.accounts } returns MutableStateFlow(emptyList())
        every { accountManager.channels } returns MutableStateFlow(
            listOf(TestFixtures.makeChannel(name = "In memory").copy(isFavorite = true)),
        )
        val vm = createViewModel()
        advanceUntilIdle()

        vm.exportMyData()
        advanceUntilIdle()

        val json = requireNotNull(vm.exportJson.value)
        assertEquals(
            listOf("Jazz FM", "Off|Air", "UK|BBC: One", "FR|TF1:HD", "V6", "No address", "Kept", "Shared Stream").map { it to null },
            favoritesOf(json),
        )
        for (secret in listOf(
            "bob", "sesame", "alice", "hunter2", "carol", "pw3", "dave", "pw4", "erin", "pw5", "abc123", ".example", "2001", "://",
        )) assertFalse(secret, json.contains(secret))
    }

    /**
     * beads_adagio-p1bk (iOS 879a), 63ba: a saved song and the car's station keep the name their channel had, and a
     * shared stream saved before tkxx could be named with its address, login included. The export names such a
     * channel "Shared Stream", never its host, which can hold a per-user token, and writes nothing back. Saved songs
     * go under "savedSongs" (parity-omx), without their artwork address.
     */
    @Test
    fun `the export holds no login in a saved song's or the car station's channel name, and saves nothing`() = runTest {
        val names = listOf(
            "http://dave:pw7secret@tv.example/live/1.ts", "dave:pw7secret@tv.example",
            "http://tv.example/get.php?username=dave&password=pw7secret", "Hits 1",
        )
        val songs = names.map {
            com.adagiostream.android.model.LovedTrack(
                artist = "A", title = "Song", album = "LP", channelName = it, lovedAt = 42,
                albumArtURL = "http://art.example/rest/getCoverArt.view?u=frank&t=tok2",
            )
        }
        val settings = AppSettings(carResumeStation = CarResumeStation("c1", names[0]))
        every { persistenceService.loadSettingsSync() } returns AppSettings()
        coEvery { persistenceService.loadForExport() } returns StoredForExport(songs, emptyList(), settings)
        every { accountManager.accounts } returns MutableStateFlow(emptyList())
        val vm = createViewModel()
        advanceUntilIdle()
        io.mockk.clearMocks(persistenceService, answers = false)

        vm.exportMyData()
        advanceUntilIdle()

        val json = requireNotNull(vm.exportJson.value)
        for (secret in listOf("dave", "pw7secret", "tv.example", "art.example", "frank", "loved", "://")) {
            assertFalse(secret, json.contains(secret, ignoreCase = true))
        }
        val export = Json.parseToJsonElement(json).jsonObject
        val saved = export.getValue("savedSongs").jsonArray.map { it.jsonObject }
        assertEquals(listOf("Shared Stream", "Shared Stream", "Shared Stream", "Hits 1"), saved.map { it.getValue("channelName").jsonPrimitive.content })
        assertEquals(setOf("artist", "title", "album", "channelName", "savedAt"), saved.first().keys)
        assertEquals("42", saved.first().getValue("savedAt").jsonPrimitive.content)
        val station = export.getValue("settings").jsonObject.getValue("carResumeStation").jsonObject
        assertEquals("Shared Stream", station.getValue("name").jsonPrimitive.content)
        assertEquals("c1", station.getValue("id").jsonPrimitive.content)
        coVerify(exactly = 0) { persistenceService.saveLovedTracks(any()) }
        coVerify(exactly = 0) { persistenceService.saveSettings(any()) }
        coVerify(exactly = 0) { persistenceService.updateSettings(any()) }
        coVerify(exactly = 0) { persistenceService.saveCustomPlaylists(any()) }
    }

    @Test
    fun `an export that fails otherwise says so, without the cause`() = runTest {
        coEvery { persistenceService.loadForExport() } throws java.io.IOException("https://u:p@secret.example")
        every { accountManager.accounts } returns MutableStateFlow(emptyList())
        every { accountManager.channels } returns MutableStateFlow(emptyList())
        val vm = createViewModel()
        advanceUntilIdle()

        vm.exportMyData()
        advanceUntilIdle()

        assertNull(vm.exportJson.value)
        assertEquals("Your data could not be exported. Try again.", vm.exportError.value)
    }

    @Test
    fun `data export redacts credentials in M3U urls and custom playlist entries`() = runTest {
        val playlist = com.adagiostream.android.model.CustomPlaylist(
            name = "Mine",
            groups = listOf(
                com.adagiostream.android.model.CustomPlaylistGroup(
                    name = "G",
                    entries = listOf(
                        com.adagiostream.android.model.CustomPlaylistEntry(
                            name = "Cam",
                            streamURL = "rtsp://alice:hunter2@cam.example/stream",
                            logoURL = "http://logos.example/cam.png?token=tok1",
                        ),
                        com.adagiostream.android.model.CustomPlaylistEntry(
                            name = "TV",
                            streamURL = "http://tv.example:8080/bob/sesame/42.ts",
                        ),
                        com.adagiostream.android.model.CustomPlaylistEntry(
                            name = "Spaced",
                            streamURL = "http://tv.example/gina/s3 cret/43.ts",
                        ),
                        com.adagiostream.android.model.CustomPlaylistEntry(
                            name = "http://mona:pw11@tv.example/x",
                            streamURL = "http://hank:123/s3cret@tv.example/x",
                        ),
                        // Saved before tkxx: renamed in the export too, as the manager renames it on load (t1vs).
                        com.adagiostream.android.model.CustomPlaylistEntry(
                            name = "Kitchen olga99",
                            streamURL = "http://olga:olga99@radio.example/k.mp3",
                        ),
                    ),
                ),
            ),
        )
        val account = com.adagiostream.android.model.Account(
            id = "a1",
            name = "List",
            type = com.adagiostream.android.model.AccountType.M3U(
                url = "http://h/get.php?username=carol&password=pw3",
                epgUrl = "http://dave:pw4@h/epg.xml",
            ),
        )
        val types = listOf(
            com.adagiostream.android.model.AccountType.XtreamCodes("http://erin:pw5@h:8080", "x", "pw6"),
            com.adagiostream.android.model.AccountType.Subsonic("http://erin:pw5@h", "x", "pw6"),
            com.adagiostream.android.model.AccountType.Audiobookshelf(host = "http://erin:pw5@h"),
            com.adagiostream.android.model.AccountType.M3U(url = "http://ivan:1234#s3cret@h/get.php?type=m3u"),
            com.adagiostream.android.model.AccountType.XtreamCodes("http://jill:1234#pw7@h:8080", "x", "pw6"),
            com.adagiostream.android.model.AccountType.Subsonic("https://kate:pw8@music.example/navidrome", "x", "pw6"),
            com.adagiostream.android.model.AccountType.Subsonic("https://music.example/navidrome", "x", "pw6"),
            com.adagiostream.android.model.AccountType.Audiobookshelf(host = "http://h/abs/leo/pw9"),
            com.adagiostream.android.model.AccountType.Subsonic("https://music.example/rest;token=tok3", "x", "pw6"),
            com.adagiostream.android.model.AccountType.Subsonic("https://music.example/x%3Fpassword%3Dpw10", "x", "pw6"),
        )
        every { persistenceService.loadSettingsSync() } returns AppSettings()
        coEvery { persistenceService.loadForExport() } returns StoredForExport(
            listOf(
                com.adagiostream.android.model.LovedTrack(
                    artist = "A", title = "T", channelName = "C",
                    albumArtURL = "http://art.example/rest/getCoverArt.view?u=frank&t=tok2&s=salt2&id=1",
                ),
            ),
            listOf(playlist),
            AppSettings(),
        )
        every { accountManager.accounts } returns MutableStateFlow(
            listOf(account) + types.mapIndexed { i, type -> account.copy(id = "b$i", type = type) },
        )
        every { accountManager.channels } returns MutableStateFlow(emptyList())
        val vm = createViewModel()
        advanceUntilIdle()

        vm.exportMyData()
        advanceUntilIdle()

        val json = requireNotNull(vm.exportJson.value)
        // 63ba: no user name, and no address or host at all, as any host can hold a per-user token.
        for (secret in listOf(
            "alice", "hunter2", "bob", "sesame", "carol", "pw3", "dave", "pw4", "erin", "pw5", "pw6", "tok1", "frank", "tok2",
            "salt2", "gina", "s3 cret", "hank", "s3cret", "ivan", "1234#", "jill", "pw7", "kate", "pw8", "leo", "pw9", "tok3", "pw10", "mona", "pw11", "olga",
            "://", ".example", "\"h\"", "username", "\"x\"",
        )) {
            assertTrue("leaked '$secret' in export", !json.contains(secret))
        }
        val root = Json.parseToJsonElement(json).jsonObject
        val exported = root.getValue("accounts").jsonArray.map { it.jsonObject }
        assertEquals(setOf("id", "name", "isEnabled", "type"), exported.flatMap { it.keys }.toSet())
        assertEquals(listOf("List"), exported.map { it.getValue("name").jsonPrimitive.content }.distinct())
        val entries = root.getValue("customPlaylists").jsonArray.single().jsonObject.getValue("groups").jsonArray.single()
            .jsonObject.getValue("entries").jsonArray.map { it.jsonObject }
        // Named by its host before (radio.example): a host, so the default.
        assertEquals(listOf("Cam", "TV", "Spaced", "Shared Stream", "Shared Stream"), entries.map { it.getValue("name").jsonPrimitive.content })
        assertTrue(entries.none { "streamURL" in it || "logoURL" in it })
    }

    /** 63ba (parity-59e): an account's display name that holds its login, or is its host, exports as the type's default. */
    @Test
    fun `an account named with its login or host exports with its type's default name`() = runTest {
        val accounts = listOf(
            "Living room" to com.adagiostream.android.model.AccountType.XtreamCodes("http://tv.example", "carol", "pw3"),
            "carol's TV" to com.adagiostream.android.model.AccountType.XtreamCodes("http://tv.example", "carol", "pw3"),
            "Box pw3" to com.adagiostream.android.model.AccountType.XtreamCodes("http://tv.example", "carol", "pw3"),
            "music.example" to com.adagiostream.android.model.AccountType.Subsonic("https://music.example", "dave", "pw4"),
            "dave@music" to com.adagiostream.android.model.AccountType.Subsonic("https://music.example", "dave", "pw4"),
            "erin" to com.adagiostream.android.model.AccountType.Audiobookshelf(host = "http://books.example", username = "erin"),
            "Books" to com.adagiostream.android.model.AccountType.Audiobookshelf(host = "http://books.example"),
            "http://h/get.php?username=fay" to com.adagiostream.android.model.AccountType.M3U("http://h/get.php?username=fay"),
            "fay's list" to com.adagiostream.android.model.AccountType.M3U("http://h/get.php?username=fay&password=pw5"),
            "News" to com.adagiostream.android.model.AccountType.M3U("http://h/get.php?username=fay&password=pw5"),
        ).mapIndexed { i, (name, type) -> com.adagiostream.android.model.Account("id$i", name, type) }
        every { persistenceService.loadSettingsSync() } returns AppSettings()
        coEvery { persistenceService.loadForExport() } returns StoredForExport(emptyList(), emptyList(), AppSettings())
        every { accountManager.accounts } returns MutableStateFlow(accounts)
        val vm = createViewModel()
        advanceUntilIdle()

        vm.exportMyData()
        advanceUntilIdle()

        val json = requireNotNull(vm.exportJson.value)
        assertEquals(
            listOf(
                "Living room", "Xtream Codes", "Xtream Codes", "Navidrome", "Navidrome",
                "Audiobookshelf", "Books", "M3U", "M3U", "News",
            ),
            Json.parseToJsonElement(json).jsonObject.getValue("accounts").jsonArray.map { it.jsonObject.getValue("name").jsonPrimitive.content },
        )
        for (secret in listOf("carol", "pw3", "dave", "pw4", "erin", "fay", "pw5", ".example")) assertFalse(secret, json.contains(secret))
    }

    /**
     * 63ba round 2: with every field filled, no host, address or login is anywhere in the file. A share's default
     * name is its host, so a loved song, the car station or a favourite can carry one; By Provider group names are
     * raw account names; an account can be named with a bare domain. Ordinary names stay.
     */
    @Test
    fun `an export with every field filled holds no host or login anywhere`() = runTest {
        val accounts = listOf(
            com.adagiostream.android.model.Account(
                "a", "example.tv", com.adagiostream.android.model.AccountType.XtreamCodes("http://line.example.tv:8080", "zed", "zpw123"),
            ),
            com.adagiostream.android.model.Account(
                "b", "radio.example.net", com.adagiostream.android.model.AccountType.M3U("http://radio.example.net/list.m3u?token=tk9"),
            ),
            com.adagiostream.android.model.Account(
                "c", "Living Room", com.adagiostream.android.model.AccountType.XtreamCodes("http://tv.example.com", "yan", "ypw456"),
            ),
        )
        val playlist = com.adagiostream.android.model.CustomPlaylist(
            name = "my.example.club",
            groups = listOf(
                com.adagiostream.android.model.CustomPlaylistGroup(
                    name = "grp.example.biz",
                    entries = listOf(
                        com.adagiostream.android.model.CustomPlaylistEntry(
                            name = "cdn.example.cc", streamURL = "http://cdn.example.cc/1.mp3", logoURL = "http://logo.example.cc/l.png",
                        ),
                        com.adagiostream.android.model.CustomPlaylistEntry(name = "Kitchen", streamURL = "http://k.example.cc/2.mp3"),
                    ),
                ),
            ),
        )
        val settings = AppSettings(
            carResumeStation = CarResumeStation("c1", "10.0.0.5:8000"),
            startupStreamID = "a:1",
            favoriteGroupOrder = listOf("radio.example.net", "example.tv", "News", "radio.example.net \u2014 News", "gone.example.org \u2014 Talk"),
            enabledGroups = setOf("radio.example.net", "News"),
            sxmChannelGroups = setOf("example.tv", "SiriusXM"),
        )
        every { persistenceService.loadSettingsSync() } returns AppSettings()
        coEvery { persistenceService.loadForExport() } returns StoredForExport(
            listOf(
                com.adagiostream.android.model.LovedTrack(artist = "A", title = "T", channelName = "stream.example.com"),
                com.adagiostream.android.model.LovedTrack(artist = "B", title = "U", channelName = "Hits 1"),
            ),
            listOf(playlist),
            settings,
            favorites = listOf(
                "a:1\nline.example.tv\nhash\n1\nplay.example.io",
                "\u0000abc\nradio.example|http://radio.example (mp3)",
                "c:2\ntv.example.com\nhash\n2\nJazz FM",
            ),
        )
        every { accountManager.accounts } returns MutableStateFlow(accounts)
        val vm = createViewModel()
        advanceUntilIdle()

        vm.exportMyData()
        advanceUntilIdle()

        val json = requireNotNull(vm.exportJson.value)
        for (secret in listOf("example", "10.0.0.5", "zed", "zpw123", "yan", "ypw456", "tk9", "://")) {
            assertFalse("leaked '$secret': $json", json.contains(secret))
        }
        for (kept in listOf("Living Room", "News", "SiriusXM", "Hits 1", "Kitchen", "Jazz FM")) assertTrue(kept, json.contains(kept))
        val root = Json.parseToJsonElement(json).jsonObject
        assertEquals(
            listOf("M3U", "Xtream Codes", "News", "M3U \u2014 News", "Shared Stream \u2014 Talk"),
            root.getValue("favoriteGroups").jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals(
            listOf("Shared Stream" to "Xtream Codes", "Shared Stream" to null, "Jazz FM" to "Living Room"),
            favoritesOf(json),
        )
        assertEquals("a:1", root.getValue("settings").jsonObject.getValue("startupStreamID").jsonPrimitive.content)
    }

    /** beads_adagio-8c9: this screen's copy is from launch, or defaults when that read failed. */
    @Test
    fun `a change writes only that setting`() = runTest {
        var stored = AppSettings(
            enabledGroups = setOf("News"), favoriteGroupOrder = listOf("News"),
            appearanceMode = AppearanceMode.DARK, shuffleEnabled = true,
        )
        coEvery { persistenceService.updateSettings(any()) } answers {
            firstArg<(AppSettings) -> AppSettings>()(stored).also { stored = it }
        }
        val before = stored
        val vm = createViewModel() // shows AppSettings()
        advanceUntilIdle()

        vm.updateBufferDuration(12)
        vm.updateDebugLogging(true)
        vm.updateDebugLogging(false) // and back, before anything is written
        advanceUntilIdle()
        assertEquals(before.copy(bufferDurationSeconds = 12), stored)
        assertNull(vm.settingsSaveError.value)
    }

    @Test
    fun `a change that failed is written with the next one`() = runTest {
        val vm = createViewModel()
        advanceUntilIdle()
        coEvery { persistenceService.updateSettings(any()) } throws java.io.IOException("full")
        vm.updateBufferDuration(12)
        advanceUntilIdle()
        coEvery { persistenceService.updateSettings(any()) } answers {
            firstArg<(AppSettings) -> AppSettings>()(AppSettings()).also(updatedSettings::add)
        }
        vm.updateTextSizeMode(TextSizeMode.entries.last())
        advanceUntilIdle()
        assertEquals(AppSettings(bufferDurationSeconds = 12, textSizeMode = TextSizeMode.entries.last()), updatedSettings.last())
    }

    @Test
    fun `delete all data goes through the account manager, which holds back account changes`() = runTest {
        val vm = mainDispatcherRule.track(createViewModel())
        vm.deleteAllData()
        vm.awaitDeletion()
        coVerify(exactly = 1) { accountManager.deleteAllData() }
        coVerify(exactly = 0) { persistenceService.deleteAllData() }
        // The book stops first, there and then: its last place is read before the queue is deleted, so the queue
        // refuses it. Through the player only, it is read later on another thread (beads_adagio-wewf).
        io.mockk.coVerifyOrder {
            books.stop()
            vlcPlayerWrapper.stop()
            progressQueue.deleteAll()
        }
        assertTrue(vm.dataDeleted.value)
    }

    @Test
    fun `delete all data sends the book places while the accounts are there, and stops the downloads before their folders go`() = runTest {
        val accounts = listOf(
            com.adagiostream.android.model.Account(
                id = "a1",
                name = "Books",
                type = com.adagiostream.android.model.AccountType.Audiobookshelf(host = "http://books.example"),
            ),
        )
        every { accountManager.accounts } returns kotlinx.coroutines.flow.MutableStateFlow(accounts)
        val vm = mainDispatcherRule.track(createViewModel())
        vm.deleteAllData()
        vm.awaitDeletion()
        io.mockk.coVerifyOrder {
            books.stop()
            books.sendQueuedPlaces(accounts)
            audiobookDownloads.deleteAll()
            downloadManager.deleteAll()
            accountManager.deleteAllData()
            progressQueue.deleteAll()
        }
        assertTrue(vm.dataDeleted.value)
    }

    @Test
    fun `delete all data goes on when the book places can't be sent`() = runTest {
        coEvery { books.sendQueuedPlaces(any()) } throws java.io.IOException("offline")
        val vm = mainDispatcherRule.track(createViewModel())
        vm.deleteAllData()
        vm.awaitDeletion()
        assertTrue(vm.dataDeleted.value)
        coVerify(exactly = 1) { progressQueue.deleteAll() }
    }

    @Test
    fun `delete all data clears the pictures and the book places, the files off Main`() = runTest {
        val vm = mainDispatcherRule.track(createViewModel())
        val main = Thread.currentThread()
        val threads = mutableListOf<Thread>()
        every { progressQueue.deleteAll() } answers { threads += Thread.currentThread() }
        every { diskCache.clear() } answers { threads += Thread.currentThread() }
        vm.deleteAllData()
        vm.awaitDeletion()
        assertTrue(vm.dataDeleted.value)
        coVerify(exactly = 1) { books.deletePlaces() }
        verify(exactly = 1) { memoryCache.clear() }
        assertEquals(2, threads.size)
        assertTrue("on Main: $threads", threads.none { it == main })
    }

    @Test
    fun `delete all data goes on after a failure and does not say that everything is gone`() = runTest {
        val vm = mainDispatcherRule.track(createViewModel())
        val failures = listOf<suspend io.mockk.MockKMatcherScope.() -> Unit>(
            { accountManager.deleteAllData() },
            { downloadManager.deleteAll() },
            { audiobookDownloads.deleteAll() },
            { musicLibraryRepository.clearLibraryCache() },
            { progressQueue.deleteAll() },
            { books.deletePlaces() },
            { diskCache.clear() },
        )
        for (failing in failures) {
            coEvery(failing) throws java.io.IOException("full")
            vm.deleteAllData()
            vm.awaitDeletion()
            assertFalse(vm.dataDeleted.value)
            assertEquals("Some of your data could not be deleted. Try again.", vm.deleteError.value)
            coEvery(failing) returns Unit
        }
        coVerify(exactly = 7) { downloadManager.deleteAll() }
        coVerify(exactly = 7) { audiobookDownloads.deleteAll() }
        coVerify(exactly = 7) { musicLibraryRepository.clearLibraryCache() }
        coVerify(exactly = 7) { progressQueue.deleteAll() }
        coVerify(exactly = 7) { books.deletePlaces() }
        verify(exactly = 7) { diskCache.clear() }

        vm.deleteAllData()
        vm.awaitDeletion()
        assertTrue(vm.dataDeleted.value)
        assertNull(vm.deleteError.value)
    }

    /** Some steps run on Dispatchers.IO, which advanceUntilIdle doesn't wait for. */
    private suspend fun SettingsViewModel.awaitDeletion() =
        combine(dataDeleted, deleteError) { deleted, error -> deleted || error != null }.first { it }
}
