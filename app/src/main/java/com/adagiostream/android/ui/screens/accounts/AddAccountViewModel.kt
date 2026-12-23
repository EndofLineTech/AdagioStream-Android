package com.adagiostream.android.ui.screens.accounts

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.service.account.AccountManager
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfApiException
import com.adagiostream.android.ui.navigation.Screen
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfApiFactory
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfAuth
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfOidc
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfOidcCallbackBus
import com.adagiostream.android.service.navidrome.NavidromeApiException
import com.adagiostream.android.service.navidrome.NavidromeApiFactory
import com.adagiostream.android.util.UrlSanitizer
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import javax.inject.Inject

/** Shown under the server URL field on http:// for Xtream, Subsonic and Audiobookshelf. Same copy as iOS (beads_adagio-2pa, beads_adagio-izx). */
internal const val CLEARTEXT_HTTP_WARNING =
    "This connection is not encrypted. Your credentials and library info could be " +
        "visible on the network. Use https if your server supports it."

internal fun isCleartextHttpUrl(url: String): Boolean =
    url.trim().startsWith("http://", ignoreCase = true)

@HiltViewModel
class AddAccountViewModel @Inject constructor(
    private val accountManager: AccountManager,
    private val navidromeApiFactory: NavidromeApiFactory,
    private val audiobookshelfApiFactory: AudiobookshelfApiFactory,
    private val oidc: AudiobookshelfOidc,
    private val oidcCallbacks: AudiobookshelfOidcCallbackBus,
    savedStateHandle: SavedStateHandle,
) : ViewModel() {

    private val editAccountId: String? = savedStateHandle.get<String>("accountId")
    val isEditing: Boolean = editAccountId != null

    /** Optional preset account type for a new account: "navidrome" or "audiobookshelf" — used by the setup wizard hand-off (beads_adagio-2gn). */
    private val presetType: String? = savedStateHandle.get<String>("type")

    private val _isXtream = MutableStateFlow(false)
    val isXtream: StateFlow<Boolean> = _isXtream.asStateFlow()

    private val _isSubsonic = MutableStateFlow(false)
    val isSubsonic: StateFlow<Boolean> = _isSubsonic.asStateFlow()

    private val _isAudiobookshelf = MutableStateFlow(false)
    val isAudiobookshelf: StateFlow<Boolean> = _isAudiobookshelf.asStateFlow()

    /** State of the Subsonic/Audiobookshelf "Test Connection" flow. */
    private val _connectionTestState = MutableStateFlow<ConnectionTestState>(ConnectionTestState.Idle)
    val connectionTestState: StateFlow<ConnectionTestState> = _connectionTestState.asStateFlow()

    /** State of the Audiobookshelf `GET /status` discovery step. */
    private val _absDiscoveryState = MutableStateFlow<AbsDiscoveryState>(AbsDiscoveryState.Idle)
    val absDiscoveryState: StateFlow<AbsDiscoveryState> = _absDiscoveryState.asStateFlow()

    /**
     * Token pair from a successful Audiobookshelf test login OR SSO exchange
     * — saved into the account on save. Kept out of any StateFlow the UI
     * could log.
     */
    private var absTokens: AudiobookshelfAuth.Tokens? = null

    /**
     * In-flight SSO flow secrets (CSRF state, PKCE verifier, session cookies).
     * Never log any field.
     */
    private data class PendingSso(
        val host: String,
        val state: String,
        val verifier: String,
        val cookieHeader: String,
    ) {
        override fun toString(): String = "PendingSso(****)"
    }

    // ponytail: SSO flow state lives in the ViewModel — it survives the Custom
    // Tab round-trip (singleTask activity) but not process death in the
    // browser; SavedStateHandle restoration if that ever shows up in the field.
    private var pendingSso: PendingSso? = null

    /**
     * IdP authorization URL for the UI to open in a Chrome Custom Tab. The
     * screen launches it and calls [ssoLaunchHandled].
     */
    private val _ssoAuthorizeUrl = MutableStateFlow<String?>(null)
    val ssoAuthorizeUrl: StateFlow<String?> = _ssoAuthorizeUrl.asStateFlow()

    private val _name = MutableStateFlow("")
    val name: StateFlow<String> = _name.asStateFlow()

    private val _m3uUrl = MutableStateFlow("")
    val m3uUrl: StateFlow<String> = _m3uUrl.asStateFlow()

    private val _host = MutableStateFlow("")
    val host: StateFlow<String> = _host.asStateFlow()

    private val _username = MutableStateFlow("")
    val username: StateFlow<String> = _username.asStateFlow()

    private val _password = MutableStateFlow("")
    val password: StateFlow<String> = _password.asStateFlow()

    private val _epgUrl = MutableStateFlow("")
    val epgUrl: StateFlow<String> = _epgUrl.asStateFlow()

    private val _stripStreamIDs = MutableStateFlow(false)
    val stripStreamIDs: StateFlow<Boolean> = _stripStreamIDs.asStateFlow()

    private val _isSaving = MutableStateFlow(false)
    val isSaving: StateFlow<Boolean> = _isSaving.asStateFlow()

    private val _canCancelSave = MutableStateFlow(false)
    /** True only while the pre-save check runs; once it passed, the save always finishes. */
    val canCancelSave: StateFlow<Boolean> = _canCancelSave.asStateFlow()

    private val _saveComplete = MutableStateFlow(false)
    val saveComplete: StateFlow<Boolean> = _saveComplete.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    private val _addAccountResult = MutableStateFlow<AccountManager.AddAccountResult?>(null)
    val addAccountResult: StateFlow<AccountManager.AddAccountResult?> = _addAccountResult.asStateFlow()

    init {
        // Route OIDC browser redirects into the in-progress SSO flow. The bus
        // holds the URL until consumed, so a callback that lands during the
        // activity round-trip is not lost.
        viewModelScope.launch {
            oidcCallbacks.callbackUrl.collect { url ->
                if (url != null) {
                    oidcCallbacks.consume()
                    completeSso(url)
                }
            }
        }

        if (editAccountId == null) {
            when (presetType) {
                Screen.AddAccount.TYPE_NAVIDROME -> _isSubsonic.value = true
                Screen.AddAccount.TYPE_AUDIOBOOKSHELF -> _isAudiobookshelf.value = true
            }
        }

        if (editAccountId != null) {
            val account = accountManager.accounts.value.find { it.id == editAccountId }
            if (account != null) {
                _name.value = account.name
                when (val type = account.type) {
                    is AccountType.XtreamCodes -> {
                        _isXtream.value = true
                        _host.value = type.host
                        _username.value = type.username
                        _password.value = type.password
                        _stripStreamIDs.value = type.stripStreamIDs
                    }
                    is AccountType.M3U -> {
                        _isXtream.value = false
                        _m3uUrl.value = type.url
                        _epgUrl.value = type.epgUrl ?: ""
                    }
                    is AccountType.Subsonic -> {
                        _isSubsonic.value = true
                        _host.value = type.host
                        _username.value = type.username
                        _password.value = type.password
                        // Edits must be re-validated before saving.
                        _connectionTestState.value = ConnectionTestState.Idle
                    }
                    is AccountType.Audiobookshelf -> {
                        _isAudiobookshelf.value = true
                        _host.value = type.host
                        _username.value = type.username ?: ""
                        // The password is never stored (only tokens are) — the
                        // user re-enters it and re-tests before saving edits.
                        _connectionTestState.value = ConnectionTestState.Idle
                    }
                }
            }
        }
    }

    fun setIsXtream(value: Boolean) {
        _isXtream.value = value
        if (value) {
            _isSubsonic.value = false
            _isAudiobookshelf.value = false
        }
        resetConnectionTest()
    }

    fun setIsSubsonic(value: Boolean) {
        _isSubsonic.value = value
        if (value) {
            _isXtream.value = false
            _isAudiobookshelf.value = false
        }
        resetConnectionTest()
    }

    fun setIsAudiobookshelf(value: Boolean) {
        _isAudiobookshelf.value = value
        if (value) {
            _isXtream.value = false
            _isSubsonic.value = false
        }
        resetConnectionTest()
    }

    fun setName(value: String) { _name.value = value }
    fun setM3uUrl(value: String) { _m3uUrl.value = value }

    fun setHost(value: String) {
        _host.value = value
        resetConnectionTest()
        // A different host may have different auth methods — re-discover.
        if (_absDiscoveryState.value != AbsDiscoveryState.Idle) {
            _absDiscoveryState.value = AbsDiscoveryState.Idle
        }
    }
    fun setUsername(value: String) { _username.value = value; resetConnectionTest() }
    fun setPassword(value: String) { _password.value = value; resetConnectionTest() }
    fun setEpgUrl(value: String) { _epgUrl.value = value }
    fun setStripStreamIDs(value: Boolean) { _stripStreamIDs.value = value }
    fun dismissResult() {
        _addAccountResult.value = null
        _saveComplete.value = true
    }

    /** Resets the connection-test state to [ConnectionTestState.Idle]. */
    private fun resetConnectionTest() {
        if (_connectionTestState.value != ConnectionTestState.Idle) {
            _connectionTestState.value = ConnectionTestState.Idle
        }
        // Tokens from a previous successful ABS login are stale once any
        // credential input changes — as is any half-finished SSO flow.
        absTokens = null
        pendingSso = null
    }

    /** True when the entered server host uses cleartext http. */
    fun isHostCleartextHttp(): Boolean = isCleartextHttpUrl(_host.value)

    /** Drives the in-UI warning: host-based types only; M3U/EPG URLs never warn (PO, beads_adagio-izx). */
    fun showsCleartextWarning(): Boolean =
        (_isXtream.value || _isSubsonic.value || _isAudiobookshelf.value) && isHostCleartextHttp()

    fun isValid(): Boolean {
        return when {
            _isAudiobookshelf.value ->
                // Display name is optional. Either local credentials or a
                // completed SSO sign-in (tokens present, no username) is fine.
                _host.value.isNotBlank() && (
                    absTokens != null ||
                        (_username.value.isNotBlank() && _password.value.isNotBlank())
                    )
            _isSubsonic.value ->
                // Display name is optional for Subsonic; credentials are required.
                _host.value.isNotBlank() && _username.value.isNotBlank() && _password.value.isNotBlank()
            _isXtream.value ->
                _name.value.isNotBlank() && _host.value.isNotBlank() &&
                    _username.value.isNotBlank() && _password.value.isNotBlank()
            else ->
                _name.value.isNotBlank() && _m3uUrl.value.isNotBlank()
        }
    }

    /**
     * Validates Subsonic server reachability + credentials via `ping.view`.
     *
     * Runs the idle→testing→success/error state machine. Distinct, user-facing
     * messages are produced per [NavidromeApiException] case.
     */
    fun testConnection() {
        val host = _host.value.trim()
        val username = _username.value.trim()
        val password = _password.value
        if (host.isBlank() || username.isBlank() || password.isBlank()) {
            _connectionTestState.value =
                ConnectionTestState.Error("Enter server URL, username, and password first")
            return
        }

        _connectionTestState.value = ConnectionTestState.Testing
        viewModelScope.launch {
            _connectionTestState.value = try {
                UrlSanitizer.requireHttpUrl(host)
                if (_isAudiobookshelf.value) {
                    val api = audiobookshelfApiFactory.create(host, username, password, null) {}
                    absTokens = api.auth.login().tokens
                } else {
                    val api = navidromeApiFactory.create(host, username, password)
                    api.ping()
                }
                ConnectionTestState.Success
            } catch (e: NavidromeApiException) {
                ConnectionTestState.Error(messageFor(e))
            } catch (e: AudiobookshelfApiException) {
                ConnectionTestState.Error(messageFor(e))
            } catch (e: IllegalArgumentException) {
                ConnectionTestState.Error("Enter a valid http or https URL")
            } catch (e: Exception) {
                ConnectionTestState.Error("Connection failed. Please try again.")
            }
        }
    }

    /**
     * Audiobookshelf discovery: unauthenticated `GET /status` on the entered
     * host, deciding whether the form shows local username/password fields
     * and/or the SSO placeholder.
     */
    fun discoverAbsServer() {
        val host = _host.value.trim()
        if (host.isBlank()) {
            _absDiscoveryState.value = AbsDiscoveryState.Error("Enter the server URL first")
            return
        }

        _absDiscoveryState.value = AbsDiscoveryState.Checking
        viewModelScope.launch {
            _absDiscoveryState.value = try {
                UrlSanitizer.requireHttpUrl(host)
                val api = audiobookshelfApiFactory.create(host, null, null, null) {}
                val status = api.getStatus()
                AbsDiscoveryState.Discovered(
                    supportsLocal = status.supportsLocal,
                    supportsOpenId = status.supportsOpenId,
                    openIdButtonText = status.openIdButtonText,
                )
            } catch (e: AudiobookshelfApiException) {
                AbsDiscoveryState.Error(messageFor(e))
            } catch (e: IllegalArgumentException) {
                AbsDiscoveryState.Error("Enter a valid http or https URL")
            } catch (e: Exception) {
                AbsDiscoveryState.Error("Couldn't reach the server. Please try again.")
            }
        }
    }

    /**
     * Starts the Audiobookshelf OIDC/SSO flow: generates PKCE + CSRF state,
     * asks the server for the IdP authorization URL (capturing the session
     * cookies), and hands the URL to the UI via [ssoAuthorizeUrl] to open in
     * a Custom Tab. The flow completes when the browser redirect arrives via
     * the callback bus ([completeSso]); if the user cancels in the browser,
     * nothing arrives and the button simply remains available.
     */
    fun startSso() {
        val host = _host.value.trim()
        if (host.isBlank()) {
            _connectionTestState.value = ConnectionTestState.Error("Enter the server URL first")
            return
        }

        _connectionTestState.value = ConnectionTestState.Testing
        viewModelScope.launch {
            try {
                UrlSanitizer.requireHttpUrl(host)
                val pkce = AudiobookshelfOidc.makePkce()
                val state = AudiobookshelfOidc.makeState()
                val authorization = oidc.startAuthorization(host, pkce.challenge, state)
                pendingSso = PendingSso(
                    host = host,
                    state = state,
                    verifier = pkce.verifier,
                    cookieHeader = authorization.cookieHeader,
                )
                // Back to Idle while the user is in the browser — a cancelled
                // sign-in must leave the form usable, not stuck on a spinner.
                _connectionTestState.value = ConnectionTestState.Idle
                _ssoAuthorizeUrl.value = authorization.authorizeUrl
            } catch (e: AudiobookshelfApiException) {
                _connectionTestState.value = ConnectionTestState.Error(messageFor(e))
            } catch (e: IllegalArgumentException) {
                _connectionTestState.value = ConnectionTestState.Error("Enter a valid http or https URL")
            } catch (e: Exception) {
                _connectionTestState.value = ConnectionTestState.Error("SSO sign-in failed. Please try again.")
            }
        }
    }

    /** The UI has launched the Custom Tab for the current [ssoAuthorizeUrl]. */
    fun ssoLaunchHandled() {
        _ssoAuthorizeUrl.value = null
    }

    /** The UI could not open a browser for the authorize URL (none installed). */
    fun ssoLaunchFailed() {
        pendingSso = null
        _connectionTestState.value = ConnectionTestState.Error("No browser available for SSO sign-in")
    }

    /**
     * Completes the SSO flow from the `adagiostream://oauth` browser redirect:
     * validates state and exchanges the code (with cookie replay) for the
     * token pair, then marks the connection verified so Save follows the same
     * path as password login. Never log [callbackUrl] — it carries the code.
     */
    private suspend fun completeSso(callbackUrl: String) {
        // A callback with no in-progress flow (e.g. the process was restarted
        // while the browser was open) has nothing to complete — ignore it.
        val pending = pendingSso ?: return
        _connectionTestState.value = ConnectionTestState.Testing
        _connectionTestState.value = try {
            val tokens = oidc.exchange(
                host = pending.host,
                callbackUrl = callbackUrl,
                expectedState = pending.state,
                verifier = pending.verifier,
                cookieHeader = pending.cookieHeader,
            )
            absTokens = tokens
            pendingSso = null
            ConnectionTestState.Success
        } catch (e: AudiobookshelfApiException) {
            ConnectionTestState.Error(messageFor(e))
        } catch (e: Exception) {
            ConnectionTestState.Error("SSO sign-in failed. Please try again.")
        }
    }

    /** Maps a [NavidromeApiException] to a distinct, user-facing message. */
    private fun messageFor(e: NavidromeApiException): String = when (e) {
        is NavidromeApiException.AuthFailed ->
            "Incorrect username or password"
        is NavidromeApiException.Unreachable,
        is NavidromeApiException.TimedOut ->
            "Can't reach server — check the URL"
        is NavidromeApiException.NotSubsonicServer ->
            "That doesn't look like a Subsonic/Navidrome server"
        is NavidromeApiException.ServerError ->
            "Server error (HTTP ${e.statusCode}). Try again later."
        is NavidromeApiException.SubsonicError ->
            "Server rejected the request (code ${e.code})."
        is NavidromeApiException.InvalidUrl ->
            "Enter a valid server URL"
        is NavidromeApiException.DecodingError ->
            "Unexpected response from the server"
    }

    /** Maps an [AudiobookshelfApiException] to a distinct, user-facing message. */
    private fun messageFor(e: AudiobookshelfApiException): String = when (e) {
        is AudiobookshelfApiException.LoginFailed ->
            "Incorrect username or password"
        is AudiobookshelfApiException.ReauthRequired ->
            "Session expired — sign in again"
        is AudiobookshelfApiException.Unreachable,
        is AudiobookshelfApiException.TimedOut ->
            "Can't reach server — check the URL"
        is AudiobookshelfApiException.ServerError ->
            "Server error (HTTP ${e.statusCode}). Try again later."
        is AudiobookshelfApiException.InvalidUrl,
        is AudiobookshelfApiException.NoStreamUrl, // playback only
        ->
            "Enter a valid server URL"
        is AudiobookshelfApiException.SessionNotFound,
        is AudiobookshelfApiException.DecodingError ->
            "That doesn't look like an Audiobookshelf server"
        // OIDC exception messages are already user-facing (and detail is
        // pre-redacted/capped by AudiobookshelfOidc.safeErrorDetail).
        is AudiobookshelfApiException.OidcFailed,
        is AudiobookshelfApiException.OidcStateMismatch,
        is AudiobookshelfApiException.OidcAuthUrlMissing ->
            e.message ?: "SSO sign-in failed. Please try again."
    }

    private var saveJob: Job? = null

    /** Cancels the pre-save check; nothing is persisted and the typed values stay. */
    fun cancelSave() {
        if (_canCancelSave.value) saveJob?.cancel()
    }

    fun save() {
        if (_isSaving.value) return
        if (!isValid()) {
            _errorMessage.value = "Please fill in all required fields"
            return
        }

        // Subsonic and Audiobookshelf accounts must pass a connection test
        // before they can be saved (for ABS, the test IS the login that
        // produces the stored token pair).
        if ((_isSubsonic.value || _isAudiobookshelf.value) &&
            _connectionTestState.value !is ConnectionTestState.Success
        ) {
            _errorMessage.value = "Test the connection before saving"
            return
        }
        if (_isAudiobookshelf.value && absTokens == null) {
            _errorMessage.value = "Test the connection before saving"
            return
        }

        _isSaving.value = true
        _errorMessage.value = null

        saveJob = viewModelScope.launch {
            try {
                when {
                    _isAudiobookshelf.value -> UrlSanitizer.requireHttpUrl(_host.value.trim())
                    _isSubsonic.value -> UrlSanitizer.requireHttpUrl(_host.value.trim())
                    _isXtream.value -> UrlSanitizer.requireHttpUrl(_host.value.trim())
                    else -> {
                        UrlSanitizer.requireHttpUrl(_m3uUrl.value.trim())
                        val epg = _epgUrl.value.trim()
                        if (epg.isNotBlank()) UrlSanitizer.requireHttpUrl(epg)
                    }
                }

                val type = when {
                    _isAudiobookshelf.value -> AccountType.Audiobookshelf(
                        host = _host.value.trim(),
                        username = _username.value.trim().ifBlank { null },
                        // Token pair from the successful test login — persisted
                        // only via the encrypted accounts store.
                        accessToken = absTokens?.accessToken,
                        refreshToken = absTokens?.refreshToken,
                    )
                    _isSubsonic.value -> AccountType.Subsonic(
                        host = _host.value.trim(),
                        username = _username.value.trim(),
                        // Password is NOT trimmed — the Subsonic token is MD5(password+salt)
                        // and must match the server's stored password byte-for-byte.
                        password = _password.value,
                    )
                    _isXtream.value -> AccountType.XtreamCodes(
                        host = _host.value.trim(),
                        username = _username.value.trim(),
                        password = _password.value.trim(),
                        stripStreamIDs = _stripStreamIDs.value,
                    )
                    else -> AccountType.M3U(
                        url = _m3uUrl.value.trim(),
                        epgUrl = _epgUrl.value.trim().ifBlank { null },
                    )
                }

                // Display name is optional for Subsonic/ABS; fall back to the host.
                val resolvedName = _name.value.trim().ifBlank {
                    when {
                        _isSubsonic.value -> hostLabel(_host.value.trim(), "Navidrome")
                        _isAudiobookshelf.value -> hostLabel(_host.value.trim(), "Audiobookshelf")
                        else -> _name.value.trim()
                    }
                }

                val account = Account(
                    id = editAccountId ?: UUID.randomUUID().toString(),
                    name = resolvedName,
                    type = type,
                    // An edit must not re-enable an account the user disabled.
                    isEnabled = editAccountId
                        ?.let { id -> accountManager.accounts.value.find { it.id == id }?.isEnabled }
                        ?: true,
                )

                // M3U/Xtream: load the channels and reject an empty list before touching the saved
                // accounts (iOS parity). A failure leaves any existing account as it was.
                _canCancelSave.value = true
                accountManager.validateAccount(account)
                // Last chance: a cancel that arrived as the check passed still saves nothing.
                ensureActive()
                _canCancelSave.value = false

                withContext(NonCancellable) {
                    if (isEditing) {
                        accountManager.updateAccount(account)
                        _saveComplete.value = true
                    } else {
                        val result = accountManager.addAccount(account)
                        if (result.newGroupCount > 0) {
                            _addAccountResult.value = result
                        } else {
                            _saveComplete.value = true
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _errorMessage.value = UrlSanitizer.redact(e.message ?: "Failed to save account")
            } finally {
                _canCancelSave.value = false
                _isSaving.value = false
            }
        }
    }

    /**
     * Extracts the host portion of a URL for use as a default display name
     * (e.g. `https://music.example.com:4533/` → `music.example.com`).
     * Falls back to [fallback] if the host can't be parsed.
     */
    private fun hostLabel(url: String, fallback: String): String {
        val host = try {
            java.net.URI(url).host
        } catch (_: Exception) {
            null
        }
        return host?.takeIf { it.isNotBlank() } ?: fallback
    }
}
