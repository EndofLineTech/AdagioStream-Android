package com.adagiostream.android.ui

import android.Manifest
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasContentDescriptionExactly
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.printToString
import androidx.compose.ui.text.TextLayoutResult
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.adagiostream.android.MainActivity
import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.model.Channel
import com.adagiostream.android.model.PlaybackState
import com.adagiostream.android.service.audiobookshelf.AudiobookPlaybackCoordinator
import com.adagiostream.android.service.navidrome.NavidromeApi
import com.adagiostream.android.service.navidrome.Track
import com.adagiostream.android.service.player.MusicPlaybackCoordinator
import com.adagiostream.android.service.player.PlaybackSource
import com.adagiostream.android.service.player.TimeShiftStatus
import com.adagiostream.android.service.player.VLCPlayerWrapper
import com.adagiostream.android.ui.components.MiniPlayerBar
import com.adagiostream.android.ui.screens.nowplaying.NowPlayingSheet
import com.adagiostream.android.ui.screens.nowplaying.NowPlayingViewModel
import com.adagiostream.android.ui.screens.nowplaying.UpNextSheet
import com.adagiostream.android.ui.screens.settings.SettingsSaveErrorCard
import com.adagiostream.android.ui.screens.settings.SettingsScreen
import com.adagiostream.android.ui.screens.settings.SettingsViewModel
import com.adagiostream.android.ui.theme.AdagioStreamTheme
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * beads_adagio-ayw: what TalkBack gets from the player and Settings, with the app's own view models and
 * a real player. Run it again with `settings put system font_scale 2.0`: [check] also finds cut-off text.
 */
class TalkBackTest {
    private val instr = InstrumentationRegistry.getInstrumentation()

    @get:Rule(order = 0)
    val permission = object : ExternalResource() {
        override fun before() =
            instr.uiAutomation.grantRuntimePermission(instr.targetContext.packageName, Manifest.permission.POST_NOTIFICATIONS)
    }

    @get:Rule(order = 1)
    val rule = createAndroidComposeRule<MainActivity>()

    private lateinit var server: ServerSocket
    private val vm by lazy { ViewModelProvider(rule.activity)[NowPlayingViewModel::class.java] }
    private val books get() = rule.activity.audiobookPlaybackCoordinator
    private val player by lazy { field<AudiobookPlaybackCoordinator, VLCPlayerWrapper>(books, "player") }
    private val host get() = "http://127.0.0.1:${server.localPort}"

    private inline fun <reified T, reified R> field(owner: T, name: String): R =
        T::class.java.getDeclaredField(name).apply { isAccessible = true }.get(owner) as R

    @Before
    fun setUp() {
        server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val s = try { server.accept() } catch (_: Exception) { break }
                thread(isDaemon = true) { runCatching { s.use(::serve) } }
            }
        }
    }

    @After
    fun tearDown() {
        rule.runOnUiThread { player.stop() }
        server.close()
    }

    private fun serve(s: Socket) {
        val path = s.getInputStream().bufferedReader().run { readLine().also { while (!readLine().isNullOrEmpty()) Unit } }.split(" ")[1]
        if (path.startsWith("/never")) { Thread.sleep(60_000); return } // a station that never answers
        val (type, body) = if (path.contains("/play")) {
            "application/json" to """{"id":"s","currentTime":5,"duration":60,"displayTitle":"Dune",
                "mediaMetadata":{"title":"Dune","authorName":"Frank Herbert"},
                "chapters":[{"id":0,"title":"One","start":0,"end":40},{"id":1,"title":"Two","start":40,"end":60}],
                "audioTracks":[{"index":0,"startOffset":0,"duration":60,"contentUrl":"/file.mp3"}]}""".toByteArray()
        } else {
            "audio/mpeg" to instr.context.assets.open("timeshift.mp3").use { it.readBytes() }
        }
        s.getOutputStream().apply {
            write("HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
            write(body)
            flush()
        }
    }

    private fun show(content: @Composable () -> Unit) {
        rule.runOnUiThread { rule.activity.setContent { AdagioStreamTheme(content = content) } }
        rule.waitForIdle()
    }

    private fun waitFor(what: String, condition: () -> Boolean) =
        rule.waitUntil("$what, but ${player.playbackState.value}", 20_000) { condition() }

    private fun waitUntilPlaying() = waitFor("playing") { player.playbackState.value is PlaybackState.Playing }

    private val station get() = Channel(id = "jazz", name = "Jazz FM", streamURL = "$host/live.mp3", group = "Music")

    private fun openRadio() {
        rule.runOnUiThread { player.play(station) }
        show { NowPlayingSheet({}, viewModel = vm) }
        waitUntilPlaying()
    }

    private fun openMusic() {
        val tracks = listOf("One", "Two", "Three").map {
            Track(id = it, title = "Song $it", artist = "Band", albumId = "a", artistId = "b", duration = 60, updatedAt = 0)
        }
        rule.runOnUiThread {
            field<NowPlayingViewModel, MusicPlaybackCoordinator>(vm, "musicPlaybackCoordinator")
                .playAlbum(tracks, 1, NavidromeApi(OkHttpClient(), host, "u", "p"), "Album")
        }
        show { NowPlayingSheet({}, viewModel = vm) }
        waitUntilPlaying()
    }

    private fun openBook() {
        val type = AccountType.Audiobookshelf(host = host, username = "u", accessToken = "a", refreshToken = "r")
        runBlocking { books.playAudiobook(Account("abs", "ABS", type), "dune") }
        show { NowPlayingSheet({}, viewModel = vm) }
        waitUntilPlaying()
    }

    private fun named(label: String): SemanticsNodeInteraction = rule.onNode(hasContentDescriptionExactly(label))

    private fun SemanticsNodeInteraction.assertState(state: String) =
        assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, state))

    private fun SemanticsNodeInteraction.state() =
        fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription)

    private fun SemanticsNode.walk(): List<SemanticsNode> = listOf(this) + children.flatMap { it.walk() }

    private fun SemanticsNode.words(): List<String> = listOfNotNull(
        config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString(),
        config.getOrNull(SemanticsProperties.Text)?.joinToString(),
        config.getOrNull(SemanticsProperties.EditableText)?.text,
    ).filter { it.isNotBlank() }

    /** Bounds are clipped to what is on screen, so a small one may have to be scrolled to. */
    private fun touchTarget(node: SemanticsNode, min: Float): Rect {
        val touch = node.touchBoundsInRoot
        if (touch.width >= min && touch.height >= min) return touch
        val same = rule.onNode(SemanticsMatcher("same node") { it.id == node.id })
        return try { same.performScrollTo().fetchSemanticsNode().touchBoundsInRoot } catch (_: AssertionError) { touch }
    }

    /** Not hasVisualOverflow: semantics lay the text out again, and then it is always true. */
    private fun isCutOff(t: TextLayoutResult) = t.multiParagraph.didExceedMaxLines || t.multiParagraph.height > t.size.height + 1 ||
        (0 until t.lineCount).any { t.isLineEllipsized(it) || t.getLineRight(it) - t.getLineLeft(it) > t.size.width + 1 }

    /** Every control has a name and a 48 dp target, and no text is cut off. */
    private fun check(screen: String) {
        val min = 48 * rule.activity.resources.displayMetrics.density - 1
        val problems = mutableListOf<String>()
        for (root in rule.onAllNodes(isRoot()).fetchSemanticsNodes()) {
            for (node in root.walk()) {
                val acts = SemanticsActions.OnClick in node.config || SemanticsActions.SetProgress in node.config
                // Sliders take touches in 48 dp too, but Compose reports that for clickable nodes only.
                val clicks = SemanticsActions.OnClick in node.config
                val touch = if (clicks) touchTarget(node, min) else Rect.Zero
                val named = node.words().isNotEmpty()
                val scrim = SemanticsActions.Dismiss in node.config || SemanticsActions.Collapse in node.config
                if (acts && !named) problems += "no name: ${node.config}"
                if (clicks && !scrim && (touch.width < min || touch.height < min)) problems += "small ${touch.size}: ${node.words()}"
            }
        }
        for (root in rule.onAllNodes(isRoot(), useUnmergedTree = true).fetchSemanticsNodes()) {
            for (node in root.walk()) {
                val layouts = mutableListOf<TextLayoutResult>()
                node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.let { get -> rule.runOnUiThread { get(layouts) } }
                val cut = layouts.firstOrNull(::isCutOff) ?: continue
                problems += "cut off: ${cut.layoutInput.text} in ${cut.size}"
            }
        }
        rule.onAllNodes(isRoot()).printToString(Int.MAX_VALUE).lines().forEach { Log.i("TALKBACK", "$screen $it") }
        log(screen)
        assertEquals("", problems.joinToString("\n"))
    }

    private fun log(screen: String) = instr.uiAutomation.rootInActiveWindow?.let { log(screen, it, 0) }

    /** What TalkBack itself is given, the Cast button included (a View). */
    private fun log(screen: String, node: AccessibilityNodeInfo, depth: Int) {
        val says = listOfNotNull(node.contentDescription?.let { "label=$it" }, node.text?.let { "text=$it" }, node.stateDescription?.let { "state=$it" }, node.hintText?.let { "hint=$it" })
        Log.i("TALKBACK", "node $screen ${"  ".repeat(depth)}${node.className} $says focus=${node.isScreenReaderFocusable || node.isClickable}")
        for (i in 0 until node.childCount) node.getChild(i)?.let { log(screen, it, depth + 1) }
    }

    @Test
    fun radio() {
        openRadio()
        check("radio")
        named("Previous channel").assertExists()
        named("Next channel").assertExists()
        // Run this with `wm density 540` too, a 320 dp wide screen. Touch bounds don't tell: they are widened to 48 dp.
        assertEquals("Stop is squeezed", named("Next channel").fetchSemanticsNode().size, named("Stop").fetchSemanticsNode().size)
        named("Add Jazz FM to favorites").assertState("Not favorited")
        assertEquals("the logo doesn't repeat the name", 0, rule.onAllNodesWithContentDescription("Jazz FM").fetchSemanticsNodes().size)
        named("Pause").performClick()
        waitFor("paused") { player.playbackState.value is PlaybackState.Paused }
        named("Play").assertExists()
    }

    /** TalkBack speaks every change of a label or state in what it has focused, a row's parts included. */
    private fun assertQuiet(screen: String) {
        val said = mutableMapOf<Int, MutableSet<String>>()
        val end = SystemClock.elapsedRealtime() + 6_000
        rule.waitUntil("6 s of $screen", 10_000) {
            for (root in rule.onAllNodes(isRoot(), useUnmergedTree = true).fetchSemanticsNodes()) for (node in root.walk()) {
                val label = node.config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString()
                val state = node.config.getOrNull(SemanticsProperties.StateDescription)
                if (label != null || state != null) said.getOrPut(node.id) { mutableSetOf() } += "$label / $state"
            }
            SystemClock.elapsedRealtime() > end
        }
        // Steps of ten seconds, and the seek bar leaving its start.
        val chatty = said.values.filter { it.size > 2 }
        assertEquals("$screen keeps talking", emptyList<Set<String>>(), chatty)
    }

    @Test
    fun radioKeepsQuietWhilePlaying() {
        openRadio()
        waitFor("time shown") { rule.onAllNodes(hasText("Playing \u00B7 0:0", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithContentDescription("Playing").assertExists()
        assertQuiet("radio")
    }

    @Test
    fun musicKeepsQuietWhilePlaying() {
        openMusic()
        assertQuiet("music")
    }

    @Test
    fun bookKeepsQuietWhilePlaying() {
        openBook()
        assertQuiet("book")
    }

    @Test
    fun miniPlayerKeepsQuietWhilePlaying() {
        val start = SystemClock.elapsedRealtime()
        show {
            MiniPlayerBar(
                source = PlaybackSource.Radio(station),
                playbackState = PlaybackState.Playing,
                listeningSegmentStartMs = start,
                onPlayPause = {}, onStop = {}, onClick = {},
            )
        }
        assertQuiet("mini player")
    }

    /** A value that isn't one step away, as from Voice Access, is the place itself. */
    @Test
    fun seekBarTakesAnAbsolutePosition() {
        openMusic()
        waitFor("5 s played") { player.currentPositionMs() > 5_000 }
        named("Seek").performSemanticsAction(SemanticsActions.SetProgress) { it(45f) }
        waitFor("sought") { player.currentPositionMs() > 44_000 }
        assertEquals(true, player.currentPositionMs() < 48_000)
    }

    @Test
    fun pausedSeekBarIsExact() {
        openMusic()
        waitFor("5 s played") { player.currentPositionMs() > 5_000 }
        rule.runOnUiThread { player.pause() }
        waitFor("paused") { player.playbackState.value is PlaybackState.Paused }
        val seconds = player.currentPositionMs() / 1000
        rule.waitUntil("$seconds seconds", 3_000) { named("Seek").state()?.startsWith("$seconds second") == true }
    }

    @Test
    fun connectingStation() {
        rule.runOnUiThread { player.play(station.copy(id = "never", streamURL = "$host/never.mp3")) }
        show { NowPlayingSheet({}, viewModel = vm) }
        waitFor("buffering") { player.playbackState.value is PlaybackState.Buffering }
        named("Pause").assertExists() // what a tap does
        check("connecting")
    }

    @Test
    fun music() {
        openMusic()
        check("music")
        named("Previous track").assertExists()
        named("Pause").assertExists()
        named("Next track").assertExists()
        named("Up Next").assertExists()
        named("Shuffle").assertExists()
        named("Repeat").assertExists()
    }

    @Test
    fun seekBarSaysTheTimeAndMovesTenSeconds() {
        openMusic()
        val bar = named("Seek")
        assertEquals(true, bar.state()?.matches(Regex("\\d+ seconds? of 1 minute")))
        val range = bar.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo]
        assertEquals(0f..60f, range.range)
        assertEquals("TalkBack's step is the range / (steps + 1)", 5, range.steps)
        val before = player.currentPositionMs()
        bar.performSemanticsAction(SemanticsActions.SetProgress) { it(range.current + 10f) }
        val spoken = bar.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current
        bar.performSemanticsAction(SemanticsActions.SetProgress) { it(spoken + 10f) }
        waitFor("sought") { player.currentPositionMs() >= before + 19_000 }
        assertEquals(true, player.currentPositionMs() < before + 25_000)
    }

    @Test
    fun upNext() {
        openMusic()
        show { UpNextSheet({}, viewModel = vm) }
        check("upNext")
        rule.onNode(isHeading()).assert(hasText("Up Next"))
        named("Song Two, now playing").assertExists()
        val actions = named("Song One, track 1").fetchSemanticsNode().config[SemanticsActions.CustomActions]
        assertEquals(listOf("Move Down"), actions.map { it.label })
        rule.runOnUiThread { actions.single().action() }
        named("Song One, track 2").assertExists()
        named("Reorder").assertDoesNotExist()
        rule.onNodeWithText("Song One").assertDoesNotExist() // it would be read after the label
        rule.runOnIdle { assertEquals(listOf("Two", "One", "Three"), vm.libraryQueue.value.map { it.id }) }
    }

    @Test
    fun book() {
        openBook()
        check("book")
        named("Previous chapter").assertExists()
        named("Next chapter").assertExists()
        named("Seek within chapter").assertExists()
        named("Playback speed").assertState("1x").performClick()
        rule.onNodeWithText("1x").assert(SemanticsMatcher.expectValue(SemanticsProperties.Selected, true))
        rule.onNodeWithText("1.5x").assert(SemanticsMatcher.expectValue(SemanticsProperties.Selected, false))
        check("speed")
    }

    @Test
    fun bookChapters() {
        openBook()
        named("Chapters").performClick()
        rule.onNode(isHeading()).assert(hasText("Chapters"))
        rule.onNodeWithContentDescription("starts at 40 seconds", useUnmergedTree = true).assertExists()
        check("chapters")
    }

    @Test
    fun sleepTimer() {
        openRadio()
        named("Sleep timer, off").performScrollTo().performClick()
        check("sleep")
    }

    @Test
    fun miniPlayer() {
        val tracks = listOf(Track(id = "t", title = "Song", artist = "Band", albumId = "a", artistId = "b", updatedAt = 0))
        show {
            Box(Modifier.fillMaxSize(), Alignment.BottomCenter) {
                MiniPlayerBar(
                    source = PlaybackSource.Library(tracks, 0),
                    playbackState = PlaybackState.Buffering,
                    isSleepTimerOn = true,
                    onPlayPause = {}, onStop = {}, onClick = {},
                )
            }
        }
        check("mini music")
        named("Buffering").assertExists()
        show {
            Box(Modifier.fillMaxSize(), Alignment.BottomCenter) {
                MiniPlayerBar(
                    source = PlaybackSource.Radio(station),
                    playbackState = PlaybackState.Playing,
                    listeningTimeMs = 65_000,
                    onPlayPause = {}, onStop = {}, onClick = {},
                )
            }
        }
        check("mini radio")
        rule.onNodeWithContentDescription("Playing", useUnmergedTree = true).assertExists()
        show {
            Box(Modifier.fillMaxSize(), Alignment.BottomCenter) {
                MiniPlayerBar(
                    source = PlaybackSource.Radio(station),
                    playbackState = PlaybackState.Playing,
                    timeShift = TimeShiftStatus(TimeShiftStatus.Mode.Behind, 65_000),
                    onPlayPause = {}, onStop = {}, onClick = {},
                )
            }
        }
        check("mini behind live")
        show {
            Box(Modifier.fillMaxSize(), Alignment.BottomCenter) {
                MiniPlayerBar(
                    source = PlaybackSource.Radio(station),
                    playbackState = PlaybackState.Paused,
                    timeShift = TimeShiftStatus(TimeShiftStatus.Mode.Interrupted, 65_000),
                    onPlayPause = {}, onStop = {}, onClick = {},
                )
            }
        }
        check("mini interrupted")
        named("Jump to live").assertExists()
    }

    @Test
    fun settings() {
        val settings = ViewModelProvider(rule.activity)[SettingsViewModel::class.java]
        show { SettingsScreen(settings, {}, {}, {}, {}, {}, {}, {}) }
        check("settings")
        val headings = rule.onAllNodes(isHeading()).fetchSemanticsNodes().flatMap { it.words() }
        for (title in listOf("Settings", "Accounts & Channels", "Appearance", "Theme", "Playback", "Buffer Duration", "Live Data", "Advanced", "Debug Logs", "About")) {
            assertEquals("$title in $headings", true, title in headings)
        }
        for (row in listOf("Prefer Live Scores", "Offline Mode", "Save audio when paused", "Enable Logging")) {
            rule.onNodeWithText(row).assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.ToggleableState))
        }
        val offline = settings.settings.value.offlineMode // the real setting
        try {
            rule.onNodeWithText("Offline Mode").performScrollTo().performClick()
            rule.waitUntil("switched", 5_000) { settings.settings.value.offlineMode != offline }
            rule.onNodeWithText("Offline Mode").assert(
                SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState(!offline)),
            )
        } finally {
            settings.updateOfflineMode(offline)
        }
        rule.onNodeWithText("Favorites").assert(hasText("0"))
        val seconds = settings.settings.value.bufferDurationSeconds
        named("Buffer Duration").assertState("$seconds seconds")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo(seconds.toFloat(), 2f..15f, 12)))
        named("Go to Accounts").assertDoesNotExist()
        named("Text Size").assert(hasText(settings.settings.value.textSizeMode.displayName)) // read with the label
        named("Startup Stream").assert(hasText("None")).performScrollTo()
        log("startup")
        named("New prefix").assertExists().performScrollTo()
        log("prefix")
        named("Add prefix").assertExists()
        for (prefix in settings.settings.value.sortPrefixes) named("Remove prefix $prefix").assertExists()
    }

    @Test
    fun saveErrorIsAnnounced() {
        show { SettingsSaveErrorCard("Couldn't save", {}, {}) }
        rule.onNodeWithText("Couldn't save").assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
    }
}
