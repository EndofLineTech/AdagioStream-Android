package com.adagiostream.android.ui.screens.accounts

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.service.account.AccountManager
import com.adagiostream.android.service.persistence.AccountsUnreadableException
import com.adagiostream.android.service.audiobookshelf.AbsServerStatus
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfApi
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfApiException
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfApiFactory
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfAuth
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfOidc
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfOidcCallbackBus
import com.adagiostream.android.service.navidrome.NavidromeApi
import com.adagiostream.android.service.navidrome.NavidromeApiException
import com.adagiostream.android.service.navidrome.NavidromeApiFactory
import com.adagiostream.android.testutil.MainDispatcherRule
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AddAccountViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val accountManager = mockk<AccountManager>(relaxed = true) {
        every { accounts } returns MutableStateFlow(emptyList())
    }

    private val navidromeApi = mockk<NavidromeApi>(relaxed = true)
    private val navidromeApiFactory = NavidromeApiFactory { _, _, _ -> navidromeApi }

    private val absAuth = mockk<AudiobookshelfAuth>(relaxed = true)
    private val absApi = mockk<AudiobookshelfApi>(relaxed = true) {
        every { auth } returns absAuth
    }
    private val absApiFactory = AudiobookshelfApiFactory { _, _, _, _, _ -> absApi }

    private val oidc = mockk<AudiobookshelfOidc>()
    private val oidcCallbacks = AudiobookshelfOidcCallbackBus()

    private fun createViewModel(
        savedState: Map<String, Any?> = emptyMap(),
    ): AddAccountViewModel {
        val handle = SavedStateHandle(savedState)
        return AddAccountViewModel(
            accountManager, navidromeApiFactory, absApiFactory, oidc, oidcCallbacks, handle,
        )
    }

    /** Builds a Subsonic VM pre-populated with valid host/username/password. */
    private fun subsonicViewModel(): AddAccountViewModel {
        val vm = createViewModel()
        vm.setIsSubsonic(true)
        vm.setHost("https://music.example.com")
        vm.setUsername("alice")
        vm.setPassword("sesame")
        return vm
    }

    // --- Cleartext http warning (beads_adagio-2pa) ---

    @Test
    fun `isHostCleartextHttp ignores surrounding whitespace and scheme case`() {
        val vm = createViewModel()
        vm.setHost("  HTTP://music.local:4533 ")
        assertTrue(vm.isHostCleartextHttp())
        vm.setHost("https://music.example.com")
        assertFalse(vm.isHostCleartextHttp())
    }

    @Test
    fun `isCleartextHttpUrl trims and ignores scheme case`() {
        assertTrue(isCleartextHttpUrl("  HTTP://music.local:4533 "))
        assertFalse(isCleartextHttpUrl("https://music.example.com"))
        assertFalse(isCleartextHttpUrl(""))
    }

    @Test
    fun `cleartext warning shows for xtream, subsonic and audiobookshelf on http`() {
        listOf<(AddAccountViewModel) -> Unit>(
            { it.setIsXtream(true) },
            { it.setIsSubsonic(true) },
            { it.setIsAudiobookshelf(true) },
        ).forEach { selectType ->
            val vm = createViewModel()
            selectType(vm)
            vm.setHost("http://192.168.1.10:8080")
            assertTrue(vm.showsCleartextWarning())
            vm.setHost("https://example.com")
            assertFalse(vm.showsCleartextWarning())
        }
    }

    @Test
    fun `cleartext warning never shows for m3u and epg urls`() {
        val vm = createViewModel()
        vm.setM3uUrl("http://example.com/playlist.m3u")
        vm.setEpgUrl("http://example.com/epg.xml")
        assertFalse(vm.showsCleartextWarning())
        // A stale http host from another type must not leak into the M3U form.
        vm.setIsXtream(true)
        vm.setHost("http://example.com")
        vm.setIsXtream(false)
        assertFalse(vm.showsCleartextWarning())
    }

    @Test
    fun `cleartext warning copy matches iOS and does not claim token auth is safe`() {
        assertEquals(
            "This connection is not encrypted. Your credentials and library info could be " +
                "visible on the network. Use https if your server supports it.",
            CLEARTEXT_HTTP_WARNING,
        )
    }

    // --- Validation ---

    @Test
    fun `isValid returns false when name is blank`() {
        val vm = createViewModel()
        vm.setM3uUrl("http://example.com/playlist.m3u")
        assertFalse(vm.isValid())
    }

    @Test
    fun `isValid returns false for M3U when url is blank`() {
        val vm = createViewModel()
        vm.setName("My Account")
        assertFalse(vm.isValid())
    }

    @Test
    fun `isValid returns true for valid M3U`() {
        val vm = createViewModel()
        vm.setName("My Account")
        vm.setM3uUrl("http://example.com/playlist.m3u")
        assertTrue(vm.isValid())
    }

    @Test
    fun `isValid returns false for Xtream when host is blank`() {
        val vm = createViewModel()
        vm.setName("Xtream")
        vm.setIsXtream(true)
        vm.setUsername("user")
        vm.setPassword("pass")
        assertFalse(vm.isValid())
    }

    @Test
    fun `isValid returns false for Xtream when username is blank`() {
        val vm = createViewModel()
        vm.setName("Xtream")
        vm.setIsXtream(true)
        vm.setHost("http://host.com")
        vm.setPassword("pass")
        assertFalse(vm.isValid())
    }

    @Test
    fun `isValid returns false for Xtream when password is blank`() {
        val vm = createViewModel()
        vm.setName("Xtream")
        vm.setIsXtream(true)
        vm.setHost("http://host.com")
        vm.setUsername("user")
        assertFalse(vm.isValid())
    }

    @Test
    fun `isValid returns true for valid Xtream`() {
        val vm = createViewModel()
        vm.setName("Xtream")
        vm.setIsXtream(true)
        vm.setHost("http://host.com")
        vm.setUsername("user")
        vm.setPassword("pass")
        assertTrue(vm.isValid())
    }

    // --- Field setters ---

    @Test
    fun `setName updates name flow`() {
        val vm = createViewModel()
        vm.setName("New Name")
        assertEquals("New Name", vm.name.value)
    }

    @Test
    fun `setIsXtream updates isXtream flow`() {
        val vm = createViewModel()
        vm.setIsXtream(true)
        assertTrue(vm.isXtream.value)
    }

    @Test
    fun `setM3uUrl updates m3uUrl flow`() {
        val vm = createViewModel()
        vm.setM3uUrl("http://url.com/list.m3u")
        assertEquals("http://url.com/list.m3u", vm.m3uUrl.value)
    }

    @Test
    fun `setHost updates host flow`() {
        val vm = createViewModel()
        vm.setHost("http://myhost.com")
        assertEquals("http://myhost.com", vm.host.value)
    }

    @Test
    fun `setEpgUrl updates epgUrl flow`() {
        val vm = createViewModel()
        vm.setEpgUrl("http://epg.com/guide.xml")
        assertEquals("http://epg.com/guide.xml", vm.epgUrl.value)
    }

    // --- Save ---

    @Test
    fun `save sets error when invalid`() {
        val vm = createViewModel()
        vm.save()
        assertEquals("Please fill in all required fields", vm.errorMessage.value)
    }

    @Test
    fun `save calls addAccount for new M3U account`() = runTest {
        val vm = createViewModel()
        vm.setName("My Account")
        vm.setM3uUrl("http://example.com/playlist.m3u")
        vm.save()
        advanceUntilIdle()

        coVerify { accountManager.addAccount(match { it.name == "My Account" }) }
        assertTrue(vm.saveComplete.value)
    }

    @Test
    fun `save calls addAccount for new Xtream account`() = runTest {
        val vm = createViewModel()
        vm.setName("Xtream Account")
        vm.setIsXtream(true)
        vm.setHost("http://host.com")
        vm.setUsername("user")
        vm.setPassword("pass")
        vm.save()
        advanceUntilIdle()

        coVerify {
            accountManager.addAccount(match {
                it.name == "Xtream Account" && it.type is AccountType.XtreamCodes
            })
        }
    }

    // --- Edit mode ---

    @Test
    fun `isEditing is false when no accountId in saved state`() {
        val vm = createViewModel()
        assertFalse(vm.isEditing)
    }

    @Test
    fun `isEditing is true when accountId is in saved state`() {
        val account = Account(
            id = "p1",
            name = "Existing",
            type = AccountType.M3U(url = "http://example.com/list.m3u"),
        )
        every { accountManager.accounts } returns MutableStateFlow(listOf(account))
        val vm = createViewModel(mapOf("accountId" to "p1"))
        assertTrue(vm.isEditing)
    }

    @Test
    fun `edit mode pre-fills M3U fields`() {
        val account = Account(
            id = "p1",
            name = "Existing",
            type = AccountType.M3U(url = "http://example.com/list.m3u", epgUrl = "http://epg.com"),
        )
        every { accountManager.accounts } returns MutableStateFlow(listOf(account))
        val vm = createViewModel(mapOf("accountId" to "p1"))

        assertEquals("Existing", vm.name.value)
        assertEquals("http://example.com/list.m3u", vm.m3uUrl.value)
        assertEquals("http://epg.com", vm.epgUrl.value)
        assertFalse(vm.isXtream.value)
    }

    @Test
    fun `edit mode pre-fills Xtream fields`() {
        val account = Account(
            id = "p2",
            name = "Xtream",
            type = AccountType.XtreamCodes(host = "http://host.com", username = "user", password = "pass"),
        )
        every { accountManager.accounts } returns MutableStateFlow(listOf(account))
        val vm = createViewModel(mapOf("accountId" to "p2"))

        assertEquals("Xtream", vm.name.value)
        assertTrue(vm.isXtream.value)
        assertEquals("http://host.com", vm.host.value)
        assertEquals("user", vm.username.value)
        assertEquals("pass", vm.password.value)
    }

    // --- Error state ---

    @Test
    fun `initial error is null`() {
        val vm = createViewModel()
        assertNull(vm.errorMessage.value)
    }

    @Test
    fun `initial isSaving is false`() {
        val vm = createViewModel()
        assertFalse(vm.isSaving.value)
    }

    // --- Subsonic: type selection + validation ---

    @Test
    fun `setIsSubsonic clears isXtream`() {
        val vm = createViewModel()
        vm.setIsXtream(true)
        vm.setIsSubsonic(true)
        assertTrue(vm.isSubsonic.value)
        assertFalse(vm.isXtream.value)
    }

    @Test
    fun `setIsXtream clears isSubsonic`() {
        val vm = createViewModel()
        vm.setIsSubsonic(true)
        vm.setIsXtream(true)
        assertTrue(vm.isXtream.value)
        assertFalse(vm.isSubsonic.value)
    }

    @Test
    fun `isValid for Subsonic requires host username and password but not name`() {
        val vm = createViewModel()
        vm.setIsSubsonic(true)
        vm.setHost("https://music.example.com")
        vm.setUsername("alice")
        vm.setPassword("sesame")
        // Name intentionally left blank — optional for Subsonic.
        assertTrue(vm.isValid())
    }

    @Test
    fun `isValid for Subsonic is false when password blank`() {
        val vm = createViewModel()
        vm.setIsSubsonic(true)
        vm.setHost("https://music.example.com")
        vm.setUsername("alice")
        assertFalse(vm.isValid())
    }

    // --- Subsonic: Test Connection state machine ---

    @Test
    fun `connectionTestState is initially Idle`() {
        val vm = createViewModel()
        assertEquals(ConnectionTestState.Idle, vm.connectionTestState.value)
    }

    @Test
    fun `testConnection transitions to Success on ping ok`() = runTest {
        coEvery { navidromeApi.ping() } returns Unit
        val vm = subsonicViewModel()
        vm.testConnection()
        advanceUntilIdle()
        assertEquals(ConnectionTestState.Success, vm.connectionTestState.value)
    }

    @Test
    fun `testConnection shows Testing while ping in flight`() = runTest {
        val gate = CompletableDeferred<Unit>()
        coEvery { navidromeApi.ping() } coAnswers { gate.await() }
        val vm = subsonicViewModel()
        vm.testConnection()
        // Ping is suspended at the gate — state must read Testing.
        assertEquals(ConnectionTestState.Testing, vm.connectionTestState.value)
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(ConnectionTestState.Success, vm.connectionTestState.value)
    }

    @Test
    fun `testConnection maps AuthFailed to incorrect credentials message`() = runTest {
        coEvery { navidromeApi.ping() } throws NavidromeApiException.AuthFailed
        val vm = subsonicViewModel()
        vm.testConnection()
        advanceUntilIdle()
        val state = vm.connectionTestState.value
        assertTrue(state is ConnectionTestState.Error)
        assertEquals("Incorrect username or password", (state as ConnectionTestState.Error).message)
    }

    @Test
    fun `testConnection maps Unreachable to cannot reach server message`() = runTest {
        coEvery { navidromeApi.ping() } throws NavidromeApiException.Unreachable(RuntimeException("no route"))
        val vm = subsonicViewModel()
        vm.testConnection()
        advanceUntilIdle()
        val state = vm.connectionTestState.value
        assertTrue(state is ConnectionTestState.Error)
        assertEquals("Can't reach server — check the URL", (state as ConnectionTestState.Error).message)
    }

    @Test
    fun `testConnection maps TimedOut to cannot reach server message`() = runTest {
        coEvery { navidromeApi.ping() } throws NavidromeApiException.TimedOut
        val vm = subsonicViewModel()
        vm.testConnection()
        advanceUntilIdle()
        val state = vm.connectionTestState.value
        assertTrue(state is ConnectionTestState.Error)
        assertEquals("Can't reach server — check the URL", (state as ConnectionTestState.Error).message)
    }

    @Test
    fun `testConnection maps NotSubsonicServer to not-a-subsonic-server message`() = runTest {
        coEvery { navidromeApi.ping() } throws NavidromeApiException.NotSubsonicServer
        val vm = subsonicViewModel()
        vm.testConnection()
        advanceUntilIdle()
        val state = vm.connectionTestState.value
        assertTrue(state is ConnectionTestState.Error)
        assertEquals(
            "That doesn't look like a Subsonic/Navidrome server",
            (state as ConnectionTestState.Error).message,
        )
    }

    @Test
    fun `testConnection maps ServerError to distinct server-error message`() = runTest {
        coEvery { navidromeApi.ping() } throws NavidromeApiException.ServerError(500)
        val vm = subsonicViewModel()
        vm.testConnection()
        advanceUntilIdle()
        val state = vm.connectionTestState.value
        assertTrue(state is ConnectionTestState.Error)
        assertTrue((state as ConnectionTestState.Error).message.contains("500"))
    }

    @Test
    fun `changing a credential field after success resets connection test to Idle`() = runTest {
        coEvery { navidromeApi.ping() } returns Unit
        val vm = subsonicViewModel()
        vm.testConnection()
        advanceUntilIdle()
        assertEquals(ConnectionTestState.Success, vm.connectionTestState.value)

        vm.setPassword("different")
        assertEquals(ConnectionTestState.Idle, vm.connectionTestState.value)
    }

    // --- Subsonic: save gating ---

    @Test
    fun `save Subsonic is rejected when connection not verified`() = runTest {
        val vm = subsonicViewModel()
        vm.save()
        advanceUntilIdle()
        coVerify(exactly = 0) { accountManager.addAccount(any(), any()) }
        assertNull(vm.saveComplete.value.takeIf { it })
        assertEquals("Test the connection before saving", vm.errorMessage.value)
    }

    @Test
    fun `save Subsonic persists after successful test`() = runTest {
        coEvery { navidromeApi.ping() } returns Unit
        val vm = subsonicViewModel()
        vm.setName("Home Navidrome")
        vm.testConnection()
        advanceUntilIdle()

        vm.save()
        advanceUntilIdle()

        coVerify {
            accountManager.addAccount(
                match {
                    val type = it.type
                    it.name == "Home Navidrome" &&
                        type is AccountType.Subsonic &&
                        type.host == "https://music.example.com"
                },
                any(),
            )
        }
    }

    @Test
    fun `save Subsonic defaults blank name to host`() = runTest {
        coEvery { navidromeApi.ping() } returns Unit
        val vm = subsonicViewModel()
        // Name left blank.
        vm.testConnection()
        advanceUntilIdle()

        vm.save()
        advanceUntilIdle()

        coVerify {
            accountManager.addAccount(
                match { it.name == "music.example.com" && it.type is AccountType.Subsonic },
                any(),
            )
        }
    }

    // --- Subsonic: edit mode ---

    @Test
    fun `edit mode pre-fills Subsonic fields and requires re-test`() {
        val account = Account(
            id = "s1",
            name = "My Navidrome",
            type = AccountType.Subsonic(
                host = "https://nav.example.com",
                username = "bob",
                password = "hunter2",
            ),
        )
        every { accountManager.accounts } returns MutableStateFlow(listOf(account))
        val vm = createViewModel(mapOf("accountId" to "s1"))

        assertEquals("My Navidrome", vm.name.value)
        assertTrue(vm.isSubsonic.value)
        assertEquals("https://nav.example.com", vm.host.value)
        assertEquals("bob", vm.username.value)
        assertEquals("hunter2", vm.password.value)
        // Must re-validate before saving an edit.
        assertEquals(ConnectionTestState.Idle, vm.connectionTestState.value)
    }

    // --- Audiobookshelf: type selection + discovery ---

    /** Builds an ABS VM pre-populated with valid host/username/password. */
    private fun absViewModel(): AddAccountViewModel {
        val vm = createViewModel()
        vm.setIsAudiobookshelf(true)
        vm.setHost("https://abs.example.com")
        vm.setUsername("alice")
        vm.setPassword("sesame")
        return vm
    }

    private fun stubAbsLogin(
        tokens: AudiobookshelfAuth.Tokens = AudiobookshelfAuth.Tokens("acc-1", "ref-1"),
    ) {
        coEvery { absAuth.login() } returns AudiobookshelfAuth.Session(
            tokens = tokens,
            canDownload = true,
            mediaProgress = emptyList(),
        )
    }

    @Test
    fun `setIsAudiobookshelf clears the other selections`() {
        val vm = createViewModel()
        vm.setIsSubsonic(true)
        vm.setIsAudiobookshelf(true)
        assertTrue(vm.isAudiobookshelf.value)
        assertFalse(vm.isSubsonic.value)
        assertFalse(vm.isXtream.value)
    }

    @Test
    fun `discoverAbsServer surfaces local and openid support`() = runTest {
        coEvery { absApi.getStatus() } returns AbsServerStatus(
            isInit = true,
            authMethods = listOf("local", "openid"),
        )
        val vm = absViewModel()

        vm.discoverAbsServer()
        advanceUntilIdle()

        val state = vm.absDiscoveryState.value
        assertTrue(state is AbsDiscoveryState.Discovered)
        assertTrue((state as AbsDiscoveryState.Discovered).supportsLocal)
        assertTrue(state.supportsOpenId)
    }

    @Test
    fun `discoverAbsServer maps unreachable server to user message`() = runTest {
        coEvery { absApi.getStatus() } throws
            AudiobookshelfApiException.Unreachable(RuntimeException("no route"))
        val vm = absViewModel()

        vm.discoverAbsServer()
        advanceUntilIdle()

        val state = vm.absDiscoveryState.value
        assertTrue(state is AbsDiscoveryState.Error)
        assertEquals("Can't reach server — check the URL", (state as AbsDiscoveryState.Error).message)
    }

    @Test
    fun `changing the host resets ABS discovery to Idle`() = runTest {
        coEvery { absApi.getStatus() } returns AbsServerStatus(authMethods = listOf("local"))
        val vm = absViewModel()
        vm.discoverAbsServer()
        advanceUntilIdle()
        assertTrue(vm.absDiscoveryState.value is AbsDiscoveryState.Discovered)

        vm.setHost("https://other.example.com")

        assertEquals(AbsDiscoveryState.Idle, vm.absDiscoveryState.value)
    }

    // --- Audiobookshelf: Test Connection (login) + save gating ---

    @Test
    fun `testConnection logs in to ABS and transitions to Success`() = runTest {
        stubAbsLogin()
        val vm = absViewModel()

        vm.testConnection()
        advanceUntilIdle()

        assertEquals(ConnectionTestState.Success, vm.connectionTestState.value)
        coVerify(exactly = 1) { absAuth.login() }
    }

    @Test
    fun `testConnection maps ABS LoginFailed to incorrect credentials message`() = runTest {
        coEvery { absAuth.login() } throws AudiobookshelfApiException.LoginFailed(401)
        val vm = absViewModel()

        vm.testConnection()
        advanceUntilIdle()

        val state = vm.connectionTestState.value
        assertTrue(state is ConnectionTestState.Error)
        assertEquals("Incorrect username or password", (state as ConnectionTestState.Error).message)
    }

    @Test
    fun `save ABS is rejected when connection not verified`() = runTest {
        val vm = absViewModel()

        vm.save()
        advanceUntilIdle()

        coVerify(exactly = 0) { accountManager.addAccount(any(), any()) }
        assertEquals("Test the connection before saving", vm.errorMessage.value)
    }

    @Test
    fun `save ABS persists host username and the login token pair`() = runTest {
        stubAbsLogin(AudiobookshelfAuth.Tokens("acc-7", "ref-7"))
        val vm = absViewModel()
        vm.setName("Home ABS")
        vm.testConnection()
        advanceUntilIdle()

        vm.save()
        advanceUntilIdle()

        coVerify {
            accountManager.addAccount(
                match {
                    val type = it.type
                    it.name == "Home ABS" &&
                        type is AccountType.Audiobookshelf &&
                        type.host == "https://abs.example.com" &&
                        type.username == "alice" &&
                        type.accessToken == "acc-7" &&
                        type.refreshToken == "ref-7"
                },
                any(),
            )
        }
    }

    @Test
    fun `save ABS defaults blank name to host`() = runTest {
        stubAbsLogin()
        val vm = absViewModel()
        // Name left blank.
        vm.testConnection()
        advanceUntilIdle()

        vm.save()
        advanceUntilIdle()

        coVerify {
            accountManager.addAccount(
                match { it.name == "abs.example.com" && it.type is AccountType.Audiobookshelf },
                any(),
            )
        }
    }

    @Test
    fun `changing password after ABS success resets test and discards tokens`() = runTest {
        stubAbsLogin()
        val vm = absViewModel()
        vm.testConnection()
        advanceUntilIdle()
        assertEquals(ConnectionTestState.Success, vm.connectionTestState.value)

        vm.setPassword("different")
        vm.save()
        advanceUntilIdle()

        // Stale tokens must not be saved after inputs changed.
        assertEquals(ConnectionTestState.Idle, vm.connectionTestState.value)
        coVerify(exactly = 0) { accountManager.addAccount(any(), any()) }
    }

    // --- Audiobookshelf: OIDC/SSO flow (59p.1.2) ---

    /** Builds an ABS VM with only a host — the SSO path needs no credentials. */
    private fun absSsoViewModel(): AddAccountViewModel {
        val vm = createViewModel()
        vm.setIsAudiobookshelf(true)
        vm.setHost("https://abs.example.com")
        return vm
    }

    @Test
    fun `startSso publishes the authorize URL and returns to Idle for the browser trip`() = runTest {
        coEvery { oidc.startAuthorization(any(), any(), any()) } returns
            AudiobookshelfOidc.Authorization("https://idp.example.com/auth", "auth_method=openid")
        val vm = absSsoViewModel()

        vm.startSso()
        advanceUntilIdle()

        assertEquals("https://idp.example.com/auth", vm.ssoAuthorizeUrl.value)
        // Idle (not Testing) while the user is in the browser — a cancelled
        // sign-in leaves the form usable and the flow restartable.
        assertEquals(ConnectionTestState.Idle, vm.connectionTestState.value)
        coVerify { oidc.startAuthorization(eq("https://abs.example.com"), any(), any()) }

        vm.ssoLaunchHandled()
        assertNull(vm.ssoAuthorizeUrl.value)
    }

    @Test
    fun `startSso requires a host first`() {
        val vm = createViewModel()
        vm.setIsAudiobookshelf(true)

        vm.startSso()

        val state = vm.connectionTestState.value
        assertTrue(state is ConnectionTestState.Error)
        assertEquals("Enter the server URL first", (state as ConnectionTestState.Error).message)
    }

    @Test
    fun `SSO callback exchanges the code and saves the account without a username`() = runTest {
        coEvery { oidc.startAuthorization(any(), any(), any()) } returns
            AudiobookshelfOidc.Authorization("https://idp.example.com/auth", "a=1")
        coEvery { oidc.exchange(any(), any(), any(), any(), any()) } returns
            AudiobookshelfAuth.Tokens("acc-9", "ref-9")
        val vm = absSsoViewModel()
        vm.startSso()
        advanceUntilIdle()

        oidcCallbacks.publish("adagiostream://oauth?code=c1&state=s1")
        advanceUntilIdle()

        assertEquals(ConnectionTestState.Success, vm.connectionTestState.value)
        // The bus entry was consumed.
        assertNull(oidcCallbacks.callbackUrl.value)
        // No credentials, but the SSO tokens make the form valid and savable.
        assertTrue(vm.isValid())
        coVerify {
            oidc.exchange(
                host = eq("https://abs.example.com"),
                callbackUrl = eq("adagiostream://oauth?code=c1&state=s1"),
                expectedState = any(),
                verifier = any(),
                cookieHeader = eq("a=1"),
            )
        }

        vm.save()
        advanceUntilIdle()

        coVerify {
            accountManager.addAccount(
                match {
                    val type = it.type
                    type is AccountType.Audiobookshelf &&
                        type.username == null &&
                        type.accessToken == "acc-9" &&
                        type.refreshToken == "ref-9"
                },
                any(),
            )
        }
    }

    @Test
    fun `SSO callback with no pending flow is ignored`() = runTest {
        val vm = absSsoViewModel()

        oidcCallbacks.publish("adagiostream://oauth?code=c&state=s")
        advanceUntilIdle()

        assertEquals(ConnectionTestState.Idle, vm.connectionTestState.value)
        coVerify(exactly = 0) { oidc.exchange(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `SSO exchange failure surfaces the security-check message`() = runTest {
        coEvery { oidc.startAuthorization(any(), any(), any()) } returns
            AudiobookshelfOidc.Authorization("https://idp.example.com/auth", "")
        coEvery { oidc.exchange(any(), any(), any(), any(), any()) } throws
            AudiobookshelfApiException.OidcStateMismatch
        val vm = absSsoViewModel()
        vm.startSso()
        advanceUntilIdle()
        vm.ssoLaunchHandled()

        oidcCallbacks.publish("adagiostream://oauth?code=c&state=tampered")
        advanceUntilIdle()

        val state = vm.connectionTestState.value
        assertTrue(state is ConnectionTestState.Error)
        assertEquals(
            "SSO sign-in failed a security check. Please try again.",
            (state as ConnectionTestState.Error).message,
        )
        // The flow is resettable — a new attempt can start.
        assertTrue(vm.ssoAuthorizeUrl.value == null)
    }

    @Test
    fun `ssoLaunchFailed surfaces a no-browser error and resets the flow`() = runTest {
        coEvery { oidc.startAuthorization(any(), any(), any()) } returns
            AudiobookshelfOidc.Authorization("https://idp.example.com/auth", "")
        val vm = absSsoViewModel()
        vm.startSso()
        advanceUntilIdle()
        vm.ssoLaunchHandled()

        vm.ssoLaunchFailed()

        val state = vm.connectionTestState.value
        assertTrue(state is ConnectionTestState.Error)
        assertEquals("No browser available for SSO sign-in", (state as ConnectionTestState.Error).message)
        // Flow was reset — a late callback must not attempt an exchange.
        oidcCallbacks.publish("adagiostream://oauth?code=c&state=s")
        advanceUntilIdle()
        coVerify(exactly = 0) { oidc.exchange(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `startSso failure maps to a user-facing error`() = runTest {
        coEvery { oidc.startAuthorization(any(), any(), any()) } throws
            AudiobookshelfApiException.OidcFailed("sign-in start", 500, "IdP down")
        val vm = absSsoViewModel()

        vm.startSso()
        advanceUntilIdle()

        val state = vm.connectionTestState.value
        assertTrue(state is ConnectionTestState.Error)
        assertTrue((state as ConnectionTestState.Error).message.contains("HTTP 500"))
    }

    // --- Audiobookshelf: edit mode ---

    @Test
    fun `edit mode pre-fills ABS fields keeps type and requires re-test`() {
        val account = Account(
            id = "a1",
            name = "My ABS",
            type = AccountType.Audiobookshelf(
                host = "https://abs.example.com",
                username = "bob",
                accessToken = "acc-1",
                refreshToken = "ref-1",
            ),
        )
        every { accountManager.accounts } returns MutableStateFlow(listOf(account))
        val vm = createViewModel(mapOf("accountId" to "a1"))

        assertEquals("My ABS", vm.name.value)
        assertTrue(vm.isAudiobookshelf.value)
        assertEquals("https://abs.example.com", vm.host.value)
        assertEquals("bob", vm.username.value)
        // Password is never stored for ABS — re-entered on edit.
        assertEquals("", vm.password.value)
        // Must re-validate before saving an edit.
        assertEquals(ConnectionTestState.Idle, vm.connectionTestState.value)
    }

    // --- M3U/Xtream pre-save check (parity-t68.30) ---

    private fun m3uViewModel(savedState: Map<String, Any?> = emptyMap()): AddAccountViewModel {
        val vm = createViewModel(savedState)
        vm.setName("Mine")
        vm.setM3uUrl("https://example.com/list.m3u")
        return vm
    }

    @Test
    fun `add with a failed check saves nothing, keeps typed values and shows the message`() = runTest {
        coEvery { accountManager.validateAccount(any()) } throws
            com.adagiostream.android.service.account.AccountValidationException("Mine: playlist returned no channels")
        val vm = m3uViewModel()

        vm.save()
        advanceUntilIdle()

        coVerify(exactly = 0) { accountManager.addAccount(any(), any()) }
        assertEquals("Mine: playlist returned no channels", vm.errorMessage.value)
        assertEquals("https://example.com/list.m3u", vm.m3uUrl.value)
        assertEquals("Mine", vm.name.value)
        assertFalse(vm.isSaving.value)
        assertFalse(vm.saveComplete.value)
    }

    @Test
    fun `edit with a failed check leaves the saved account untouched`() = runTest {
        val account = Account(id = "a1", name = "Mine", type = AccountType.M3U(url = "https://old.example.com/l.m3u"))
        every { accountManager.accounts } returns MutableStateFlow(listOf(account))
        coEvery { accountManager.validateAccount(any()) } throws
            com.adagiostream.android.service.account.AccountValidationException("Mine: HTTP 404")
        val vm = createViewModel(mapOf("accountId" to "a1"))
        vm.setM3uUrl("https://new.example.com/l.m3u")

        vm.save()
        advanceUntilIdle()

        coVerify(exactly = 0) { accountManager.updateAccount(any()) }
        assertEquals("Mine: HTTP 404", vm.errorMessage.value)
        assertEquals("https://new.example.com/l.m3u", vm.m3uUrl.value)
    }

    @Test
    fun `edit keeps a disabled account disabled`() = runTest {
        val account = Account(id = "a1", name = "Mine", type = AccountType.M3U(url = "https://x.example.com/l.m3u"), isEnabled = false)
        every { accountManager.accounts } returns MutableStateFlow(listOf(account))
        val saved = slot<Account>()
        coEvery { accountManager.updateAccount(capture(saved)) } returns Unit
        val vm = createViewModel(mapOf("accountId" to "a1"))

        vm.save()
        advanceUntilIdle()

        assertFalse(saved.captured.isEnabled)
    }

    @Test
    fun `cancelling during the check saves nothing and clears the spinner`() = runTest {
        val gate = CompletableDeferred<Unit>()
        coEvery { accountManager.validateAccount(any()) } coAnswers { gate.await() }
        val vm = m3uViewModel()

        vm.save()
        advanceUntilIdle()
        assertTrue(vm.isSaving.value)
        vm.cancelSave()
        advanceUntilIdle()

        assertFalse(vm.isSaving.value)
        assertNull(vm.errorMessage.value)
        coVerify(exactly = 0) { accountManager.addAccount(any(), any()) }
        assertEquals("https://example.com/list.m3u", vm.m3uUrl.value)
    }

    @Test
    fun `a passing check saves the account`() = runTest {
        val vm = m3uViewModel()

        vm.save()
        advanceUntilIdle()

        coVerify(exactly = 1) { accountManager.validateAccount(any()) }
        coVerify(exactly = 1) { accountManager.addAccount(any(), any()) }
    }

    @Test
    fun `cancel that lands as the check passes saves nothing`() = runTest {
        val gate = CompletableDeferred<Unit>()
        lateinit var vm: AddAccountViewModel
        coEvery { accountManager.validateAccount(any()) } coAnswers { gate.await(); vm.cancelSave() }
        vm = m3uViewModel()

        vm.save()
        gate.complete(Unit)
        advanceUntilIdle()

        coVerify(exactly = 0) { accountManager.addAccount(any(), any()) }
        assertNull(vm.errorMessage.value)
        assertFalse(vm.isSaving.value)
    }

    @Test
    fun `once the check passed the save finishes despite cancel and leaving the screen`() = runTest {
        val gate = CompletableDeferred<Unit>()
        coEvery { accountManager.addAccount(any(), any()) } coAnswers {
            gate.await()
            AccountManager.AddAccountResult(1, 0)
        }
        val vm = m3uViewModel()

        vm.save()
        advanceUntilIdle()
        assertTrue(vm.isSaving.value)
        assertFalse(vm.canCancelSave.value)
        vm.cancelSave()
        vm.viewModelScope.cancel()
        gate.complete(Unit)
        advanceUntilIdle()

        assertTrue(vm.saveComplete.value)
        assertFalse(vm.isSaving.value)
    }

    @Test
    fun `cancel is offered while the check runs`() = runTest {
        val gate = CompletableDeferred<Unit>()
        coEvery { accountManager.validateAccount(any()) } coAnswers { gate.await() }
        val vm = m3uViewModel()
        assertFalse(vm.canCancelSave.value)

        vm.save()
        assertTrue(vm.canCancelSave.value)
        vm.cancelSave()
        advanceUntilIdle()

        assertFalse(vm.canCancelSave.value)
    }

    @Test
    fun `a second save while one is running is ignored`() = runTest {
        val gate = CompletableDeferred<Unit>()
        coEvery { accountManager.validateAccount(any()) } coAnswers { gate.await() }
        val vm = m3uViewModel()

        vm.save()
        vm.save()
        gate.complete(Unit)
        advanceUntilIdle()

        coVerify(exactly = 1) { accountManager.addAccount(any(), any()) }
    }

    /** beads_adagio-8c9 */
    @Test
    fun `a save that could not be stored keeps the form open with the message`() = runTest {
        coEvery { accountManager.addAccount(any(), any()) } throws AccountsUnreadableException()
        val vm = m3uViewModel()

        vm.save()
        advanceUntilIdle()

        assertFalse(vm.saveComplete.value)
        assertFalse(vm.isSaving.value)
        assertEquals(AccountsUnreadableException().message, vm.errorMessage.value)
    }
}
