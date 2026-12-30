package com.adagiostream.android.ui.screens.audiobooks

import io.mockk.coVerify
import io.mockk.coEvery
import com.adagiostream.android.service.audiobookshelf.AudiobookPlaybackCoordinator
import androidx.lifecycle.SavedStateHandle
import app.cash.turbine.test
import kotlin.time.Duration.Companion.seconds
import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.service.account.AccountManager
import com.adagiostream.android.service.account.AccountRepository
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfApi
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfApiFactory
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfApiProvider
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfAuth
import com.adagiostream.android.testutil.MainDispatcherRule
import com.adagiostream.android.testutil.awaitSettled
import com.adagiostream.android.testutil.mockSlow
import com.adagiostream.android.testutil.testHttpClient
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * AudiobookListViewModel tests (beads_adagio-59p.1.4): book-list state
 * machine plus the Continue Listening shelf pipeline (books only, started
 * and unfinished — the fine-grained boundary cases live in
 * [AudiobookProgressTest]).
 *
 * The server dispatcher is path-keyed because the books and shelf requests
 * run concurrently — enqueue order can't be trusted.
 */
class AudiobookListViewModelTest {

    private val playback = mockk<AudiobookPlaybackCoordinator>(relaxed = true)

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private lateinit var server: MockWebServer
    private lateinit var viewModel: AudiobookListViewModel

    private val fakeAccountsFlow = MutableStateFlow<List<Account>>(emptyList())
    private val fakeAccountRepository = object : AccountRepository {
        override val accounts: StateFlow<List<Account>> = fakeAccountsFlow
    }

    private val itemsBody = """{"results":[
        {"id":"bk1","media":{"metadata":{"title":"Annihilation","authorName":"Jeff VanderMeer"}}},
        {"id":"bk2","media":{"metadata":{"title":"Borne","authorName":"Jeff VanderMeer"}}}]}"""

    // Shelf: one resumable book, one finished book, one podcast episode.
    private val inProgressBody = """{"libraryItems":[
        {"id":"bk2","media":{"metadata":{"title":"Borne"}},
         "userMediaProgress":{"progress":0.4,"isFinished":false}},
        {"id":"bk9","media":{"metadata":{"title":"Done"}},
         "userMediaProgress":{"progress":0.999,"currentTime":3596.4,"isFinished":false}},
        {"id":"show1","recentEpisode":{"id":"ep1","title":"Episode 1"},
         "userMediaProgress":{"progress":0.5}}]}"""

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                when (request.url.encodedPath) {
                    "/api/libraries/lib1/items" -> mockJson(200, itemsBody)
                    "/api/me/items-in-progress" -> mockJson(200, inProgressBody)
                    else -> mockJson(404, """{"error":"not found"}""")
                }
        }

        val client = testHttpClient()

        val factory = AudiobookshelfApiFactory { host, username, password, tokens, onTokensChanged ->
            AudiobookshelfApi(
                client = client,
                host = host,
                auth = AudiobookshelfAuth(
                    client = client,
                    host = host,
                    username = username,
                    password = password,
                    initialTokens = tokens,
                    onTokensChanged = onTokensChanged,
                ),
            )
        }

        // Token persistence path reads accounts.value — stub it to the fake flow.
        val accountManager = mockk<AccountManager>(relaxed = true) {
            every { accounts } returns fakeAccountsFlow
        }

        viewModel = AudiobookListViewModel(
            accountRepository = fakeAccountRepository,
            playback = playback,
            apiProvider = AudiobookshelfApiProvider(
                accountManager = accountManager,
                factory = factory,
            ),
            savedStateHandle = SavedStateHandle(mapOf("libraryId" to "lib1")),
        )
        mainDispatcherRule.track(viewModel)
    }

    @After
    fun tearDown() {
        server.close()
    }

    private fun mockJson(code: Int, body: String): MockResponse =
        MockResponse.Builder().code(code).body(body).build()

    private fun setAbsAccount() {
        fakeAccountsFlow.value = listOf(
            Account(
                id = "test-abs",
                name = "My Audiobookshelf",
                type = AccountType.Audiobookshelf(
                    host = server.url("/").toString().trimEnd('/'),
                    username = "alice",
                    accessToken = "acc-1",
                    refreshToken = "ref-1",
                ),
            ),
        )
    }

    @Test
    fun `loading the list first sends the queued places, then fetches the books and the shelf (beads_adagio-xgsk)`() = runTest {
        setAbsAccount()
        val requestsBefore = 0
        val sent = kotlinx.coroutines.CompletableDeferred<Unit>()
        coEvery { playback.sendAllQueuedPlaces(any()) } coAnswers { sent.await() }
        viewModel.booksState.test(timeout = 10.seconds) {
            assertEquals(AbsLoadState.Idle, awaitItem())
            viewModel.load()
            assertEquals(AbsLoadState.Loading, awaitItem())
            Thread.sleep(300) // a fetch run alongside the send would reach the server meanwhile
            assertEquals("the fetch waits for the send", requestsBefore, server.requestCount)
            sent.complete(Unit)
            assertEquals(AbsLoadState.Loaded, awaitSettled(AbsLoadState.Loading))
            cancelAndIgnoreRemainingEvents()
        }
        coVerify(exactly = 1) { playback.sendAllQueuedPlaces(any()) }
        assertTrue("then fetched", server.requestCount > requestsBefore)
    }

    @Test
    fun `libraryId comes from the nav arg`() {
        assertEquals("lib1", viewModel.libraryId)
    }

    @Test
    fun `load transitions to Loaded and keeps server book order`() = runTest {
        setAbsAccount()

        viewModel.booksState.test(timeout = 10.seconds) {
            assertEquals(AbsLoadState.Idle, awaitItem())
            viewModel.load()
            assertEquals(AbsLoadState.Loaded, awaitSettled(AbsLoadState.Loading))
            cancelAndIgnoreRemainingEvents()
        }
        assertEquals(listOf("bk1", "bk2"), viewModel.books.value.map { it.id })
    }

    @Test
    fun `continue listening keeps only started unfinished books`() = runTest {
        setAbsAccount()

        viewModel.continueListening.test(timeout = 10.seconds) {
            assertEquals(emptyList<Any>(), awaitItem())
            viewModel.load()
            // bk9 (3.6 s from the end) and the podcast episode are filtered out.
            assertEquals(listOf("bk2"), awaitItem().map { it.id })
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `shelf failure never blocks the book list`() = runTest {
        // Books succeed, items-in-progress 500s — list must still load.
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                when (request.url.encodedPath) {
                    "/api/libraries/lib1/items" -> mockJson(200, itemsBody)
                    else -> mockJson(500, """{"error":"boom"}""")
                }
        }
        setAbsAccount()

        viewModel.booksState.test(timeout = 10.seconds) {
            assertEquals(AbsLoadState.Idle, awaitItem())
            viewModel.load()
            assertEquals(AbsLoadState.Loaded, awaitSettled(AbsLoadState.Loading))
            cancelAndIgnoreRemainingEvents()
        }
        assertEquals(emptyList<Any>(), viewModel.continueListening.value)
    }

    // --- Account switch (beads_adagio-et6b, parity-lm8) ---

    private fun absAccount(id: String, host: String, access: String = "acc-$id") = Account(
        id = id,
        name = id,
        type = AccountType.Audiobookshelf(host = host, username = "alice", accessToken = access, refreshToken = "ref-$id"),
    )

    /** A second server: its own book library "libB" holds "other1". */
    private fun otherServer(): MockWebServer = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                when (request.url.encodedPath) {
                    "/api/libraries" -> mockJson(200, """{"libraries":[{"id":"pod","name":"P","mediaType":"podcast"},{"id":"libB","name":"B","mediaType":"book"}]}""")
                    "/api/libraries/libB/items" -> mockJson(200, """{"results":[{"id":"other1","media":{"metadata":{"title":"Other"}}}]}""")
                    "/api/me/items-in-progress" -> mockJson(200, """{"libraryItems":[]}""")
                    else -> mockJson(404, """{"error":"not found"}""")
                }
        }
        start()
    }

    private fun MockWebServer.host() = url("/").toString().trimEnd('/')

    private suspend fun loadedBooks(): List<String> {
        viewModel.booksState.test(timeout = 10.seconds) {
            while (awaitItem() != AbsLoadState.Loaded) Unit
            cancelAndIgnoreRemainingEvents()
        }
        return viewModel.books.value.map { it.id }
    }

    @Test
    fun `switching the account reloads the list with the new account's books, and back again`() = runTest {
        val other = otherServer()
        try {
            fakeAccountsFlow.value = listOf(absAccount("a", server.host()))
            viewModel.load()
            assertEquals(listOf("bk1", "bk2"), loadedBooks())

            // B becomes the active account: its server has no lib1, so its first book library shows.
            fakeAccountsFlow.value = listOf(absAccount("a", server.host()).copy(isEnabled = false), absAccount("b", other.host()))
            assertEquals(listOf("other1"), loadedBooks())
            assertEquals("libB", viewModel.libraryId)

            // Back to A: the list is on libB now, which A lacks, so A's own library comes back.
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    when (request.url.encodedPath) {
                        "/api/libraries" -> mockJson(200, """{"libraries":[{"id":"lib1","name":"A","mediaType":"book"}]}""")
                        "/api/libraries/lib1/items" -> mockJson(200, itemsBody)
                        "/api/me/items-in-progress" -> mockJson(200, inProgressBody)
                        else -> mockJson(404, """{"error":"not found"}""")
                    }
            }
            fakeAccountsFlow.value = listOf(absAccount("a", server.host()))
            assertEquals(listOf("bk1", "bk2"), loadedBooks())
            assertEquals(listOf("bk2"), viewModel.continueListening.value.map { it.id })
        } finally {
            other.close()
        }
    }

    @Test
    fun `a switch clears the old rows at once`() = runTest {
        val other = otherServer()
        try {
            fakeAccountsFlow.value = listOf(absAccount("a", server.host()))
            viewModel.load()
            loadedBooks()
            other.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = mockSlow("{}")
            }
            fakeAccountsFlow.value = listOf(absAccount("b", other.host()))
            assertEquals(AbsLoadState.Loading, viewModel.booksState.value)
            assertEquals(emptyList<Any>(), viewModel.books.value)
            assertEquals(emptyList<Any>(), viewModel.continueListening.value)
        } finally {
            other.close()
        }
    }

    @Test
    fun `the same account re-emitted, as on a token refresh, does not reload`() = runTest {
        fakeAccountsFlow.value = listOf(absAccount("a", server.host()))
        viewModel.load()
        loadedBooks()
        val requests = server.requestCount
        fakeAccountsFlow.value = listOf(absAccount("a", server.host(), access = "rotated"))
        Thread.sleep(300)
        assertEquals(AbsLoadState.Loaded, viewModel.booksState.value)
        assertEquals(requests, server.requestCount)
    }
}
