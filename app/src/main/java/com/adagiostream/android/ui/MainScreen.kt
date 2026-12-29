package com.adagiostream.android.ui

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.adagiostream.android.service.player.TimeShiftEvent
import com.adagiostream.android.ui.components.AdagioSplashOverlay
import com.adagiostream.android.ui.components.MiniPlayerBar
import com.adagiostream.android.ui.components.miniPlayerSource
import com.adagiostream.android.ui.components.nowPlayingSheetShown
import com.adagiostream.android.ui.navigation.Screen
import com.adagiostream.android.ui.navigation.bottomNavItems
import com.adagiostream.android.ui.screens.accounts.AccountsScreen
import com.adagiostream.android.ui.screens.accounts.AddAccountScreen
import com.adagiostream.android.ui.screens.channels.ChannelsScreen
import com.adagiostream.android.ui.screens.favorites.FavoritesScreen
import com.adagiostream.android.ui.screens.audiobooks.AudiobookDetailScreen
import com.adagiostream.android.ui.screens.audiobooks.AudiobookListScreen
import com.adagiostream.android.ui.screens.audiobooks.AudiobooksScreen
import com.adagiostream.android.ui.screens.podcasts.PodcastEpisodeListScreen
import com.adagiostream.android.ui.screens.podcasts.PodcastLibraryScreen
import com.adagiostream.android.ui.screens.podcasts.PodcastsScreen
import com.adagiostream.android.ui.screens.guide.GuideScreen
import com.adagiostream.android.ui.screens.groups.GroupManagementScreen
import com.adagiostream.android.ui.screens.licenses.LicensesScreen
import com.adagiostream.android.ui.screens.privacy.PrivacyPolicyScreen
import com.adagiostream.android.ui.screens.loved.LovedTracksScreen
import com.adagiostream.android.ui.screens.music.AlbumBrowseScreen
import com.adagiostream.android.ui.screens.music.AlbumDetailScreen
import com.adagiostream.android.ui.screens.music.ArtistDetailScreen
import com.adagiostream.android.ui.screens.music.GenreBrowseScreen
import com.adagiostream.android.ui.screens.music.GenreDetailScreen
import com.adagiostream.android.ui.screens.music.MusicLibraryScreen
import com.adagiostream.android.ui.screens.music.NavidromePlaylistDetailScreen
import com.adagiostream.android.ui.screens.music.NavidromePlaylistListScreen
import com.adagiostream.android.ui.screens.music.SearchResultsScreen
import com.adagiostream.android.ui.screens.music.StorageManagementScreen
import com.adagiostream.android.ui.screens.m3us.MyM3UsScreen
import com.adagiostream.android.ui.screens.m3us.PlaylistDetailScreen
import com.adagiostream.android.ui.screens.nowplaying.NowPlayingSheet
import com.adagiostream.android.ui.screens.nowplaying.NowPlayingViewModel
import com.adagiostream.android.ui.screens.settings.SettingsScreen
import com.adagiostream.android.ui.screens.settings.SettingsViewModel
import com.adagiostream.android.ui.screens.settings.SxmChannelGroupsScreen
import com.adagiostream.android.ui.screens.setup.SetupScreen
import com.adagiostream.android.ui.theme.AdagioStreamTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.merge

private suspend fun Context.toastFor3s(text: String) {
    val toast = Toast.makeText(this, text, Toast.LENGTH_LONG)
    toast.show()
    try { delay(3_000L) } finally { toast.cancel() }
}

@Composable
fun MainScreen(
    settingsViewModel: SettingsViewModel = hiltViewModel(),
    nowPlayingViewModel: NowPlayingViewModel = hiltViewModel(),
) {
    val settings by settingsViewModel.settings.collectAsStateWithLifecycle()
    val playbackState by nowPlayingViewModel.playbackState.collectAsStateWithLifecycle()
    val pausedMessage by nowPlayingViewModel.pausedMessage.collectAsStateWithLifecycle()
    val currentChannel by nowPlayingViewModel.currentChannel.collectAsStateWithLifecycle()
    val playbackSource by nowPlayingViewModel.playbackSource.collectAsStateWithLifecycle()
    val libraryArtworkUrl by nowPlayingViewModel.libraryArtworkUrl.collectAsStateWithLifecycle()
    val libraryDurationMs by nowPlayingViewModel.libraryDurationMs.collectAsStateWithLifecycle()
    val listeningTimeMs by nowPlayingViewModel.listeningTimeMs.collectAsStateWithLifecycle()
    val listeningSegmentStartMs by nowPlayingViewModel.listeningSegmentStartMs.collectAsStateWithLifecycle()
    val trackMetadata by nowPlayingViewModel.currentTrackMetadata.collectAsStateWithLifecycle()
    val espnGame by nowPlayingViewModel.currentESPNGame.collectAsStateWithLifecycle()
    val streamTitle by nowPlayingViewModel.streamTitle.collectAsStateWithLifecycle()
    val timeShift by nowPlayingViewModel.timeShift.collectAsStateWithLifecycle()
    val isCasting by nowPlayingViewModel.isCasting.collectAsStateWithLifecycle()
    val castDeviceName by nowPlayingViewModel.castDeviceName.collectAsStateWithLifecycle()
    val isSleepTimerOn by nowPlayingViewModel.isSleepTimerOn.collectAsStateWithLifecycle()
    val channels by settingsViewModel.channels.collectAsStateWithLifecycle()
    val accountsRetrying by settingsViewModel.accountsRetrying.collectAsStateWithLifecycle()
    var showNowPlaying by remember { mutableStateOf(false) }
    var showSplash by remember { mutableStateOf(true) }

    LaunchedEffect(channels, accountsRetrying, settings.startupStreamID) {
        if (settings.startupStreamID != null && channels.isNotEmpty()) settingsViewModel.playStartupStream()
    }

    // Time-shift moments (beads_adagio-6ir), the sleep timer's (beads_adagio-g9y) and why a chosen book
    // didn't open (beads_adagio-hd3), only while the app is on screen. A toast, as a snackbar would be
    // hidden behind the Now Playing sheet; TalkBack reads toasts itself.
    val view = LocalView.current
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            nowPlayingViewModel.timeShiftEvents.collectLatest { event ->
                if (event == TimeShiftEvent.BackToLive) {
                    view.context.toastFor3s(event.announcement)
                } else {
                    @Suppress("DEPRECATION") // the spec asks for a one-shot announcement; nothing else does that
                    view.announceForAccessibility(event.announcement)
                }
            }
        }
    }

    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            merge(nowPlayingViewModel.sleepTimerEvents, nowPlayingViewModel.audiobookOpenFailures)
                .collectLatest { view.context.toastFor3s(it) }
        }
    }

    AdagioStreamTheme(
        appearanceMode = settings.appearanceMode,
        textSizeMode = settings.textSizeMode,
    ) {
        val navController = rememberNavController()
        val navBackStackEntry by navController.currentBackStackEntryAsState()
        val currentDestination = navBackStackEntry?.destination
        val miniPlayerSource = miniPlayerSource(currentChannel, playbackSource, playbackState)
        val isOnSetup = currentDestination?.route == Screen.Setup.route
        // Pinned at first composition (settings load synchronously): a reactive
        // startDestination would rebuild the nav graph and clear the back stack
        // the moment setupCompleted flips mid-flow (beads_adagio-2gn review F1).
        val startDestination = remember {
            if (settings.setupCompleted) Screen.Channels.route else Screen.Setup.route
        }

        Scaffold(
            bottomBar = {
                if (!isOnSetup) {
                    Column {
                        miniPlayerSource?.let { source ->
                            MiniPlayerBar(
                                source = source,
                                playbackState = playbackState,
                                pausedMessage = pausedMessage,
                                libraryArtworkUrl = libraryArtworkUrl,
                                libraryDurationMs = libraryDurationMs,
                                positionMs = nowPlayingViewModel::currentPositionMs,
                                listeningTimeMs = listeningTimeMs,
                                listeningSegmentStartMs = listeningSegmentStartMs,
                                trackMetadata = trackMetadata,
                                espnGame = espnGame,
                                streamTitle = streamTitle,
                                artworkDisplayMode = settings.artworkDisplayMode,
                                timeShift = timeShift,
                                isCasting = isCasting,
                                castDeviceName = castDeviceName,
                                isSleepTimerOn = isSleepTimerOn,
                                onPlayPause = { nowPlayingViewModel.togglePlayPause() },
                                onStop = { nowPlayingViewModel.stop() },
                                onSeekToLive = { nowPlayingViewModel.seekToLive() },
                                // NowPlayingSheet branches per source: radio, library,
                                // audiobook (beads_adagio-ir7.15.2).
                                onClick = { showNowPlaying = true },
                            )
                        }
                        NavigationBar {
                            // Live · Library · Loved · Custom M3Us · Settings (beads_adagio-15x.2/.3).
                            bottomNavItems.forEach { screen ->
                                NavigationBarItem(
                                    icon = { Icon(screen.icon, contentDescription = screen.label) },
                                    label = {
                                        // Auto-shrink so "Custom M3Us" stays on one
                                        // line with five tabs (beads_adagio-bzx).
                                        Text(
                                            text = screen.label,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            autoSize = TextAutoSize.StepBased(
                                                minFontSize = 9.sp,
                                                maxFontSize = 12.sp,
                                                stepSize = 0.5.sp,
                                            ),
                                        )
                                    },
                                    selected = currentDestination?.hierarchy?.any { it.route == screen.route } == true,
                                    onClick = {
                                        navController.navigate(screen.route) {
                                            popUpTo(Screen.Channels.route) {
                                                saveState = true
                                            }
                                            launchSingleTop = true
                                            restoreState = true
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            },
        ) { innerPadding ->
            NavHost(
                navController = navController,
                startDestination = startDestination,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
            ) {
                composable(Screen.Setup.route) {
                    SetupScreen(
                        onSetupComplete = {
                            settingsViewModel.reloadSettings()
                            navController.navigate(Screen.Channels.route) {
                                popUpTo(Screen.Setup.route) { inclusive = true }
                            }
                        },
                        // Navidrome/Audiobookshelf hand off to the full Add
                        // Account screen (its forms + ABS SSO can't live in the
                        // wizard) — setup is marked complete first, so Back
                        // lands in the main app either way. No reloadSettings()
                        // here: settings refresh on the Back-through-Setup path
                        // via onSetupComplete (beads_adagio-2gn review F2).
                        onAddServerAccount = { type ->
                            navController.navigate(Screen.AddAccount.createRoute(type = type))
                        },
                    )
                }
                composable(Screen.Channels.route) {
                    ChannelsScreen(
                        onOpenGuide = { navController.navigate(Screen.Guide.route) },
                        onManageFavorites = { navController.navigate(Screen.Favorites.route) },
                    )
                }
                composable(Screen.Guide.route) {
                    GuideScreen(
                        onBack = { navController.popBackStack() },
                        onChannelTuned = { navController.popBackStack() },
                    )
                }
                composable(Screen.Favorites.route) {
                    FavoritesScreen()
                }
                composable(Screen.Loved.route) {
                    LovedTracksScreen()
                }
                // Library tab routes (baw.2.5) — always visible (beads_adagio-15x.3).
                composable(Screen.Music.route) {
                    MusicLibraryScreen(
                        onArtistClick = { artistId ->
                            navController.navigate(Screen.ArtistDetail.createRoute(artistId))
                        },
                        onGenresClick = {
                            navController.navigate(Screen.GenreBrowse.route)
                        },
                        onAlbumsClick = {
                            navController.navigate(Screen.AlbumBrowse.route)
                        },
                        onSearchClick = {
                            navController.navigate(Screen.MusicSearch.route)
                        },
                        onPlaylistsClick = {
                            navController.navigate(Screen.NavidromePlaylistList.route)
                        },
                        onAudiobooksClick = {
                            navController.navigate(Screen.Audiobooks.route)
                        },
                        onPodcastsClick = {
                            navController.navigate(Screen.Podcasts.route)
                        },
                        onAddAccountClick = {
                            navController.navigate(Screen.AddAccount.createRoute())
                        },
                    )
                }
                // Audiobookshelf browse routes (beads_adagio-59p.1.4)
                composable(Screen.Audiobooks.route) {
                    AudiobooksScreen(
                        onOpenLibrary = { libraryId, replace ->
                            navController.navigate(Screen.AudiobookLibrary.createRoute(libraryId)) {
                                // Single-library auto-forward replaces the picker so
                                // Back returns to the Library tab, not a re-forwarding
                                // picker.
                                if (replace) {
                                    popUpTo(Screen.Audiobooks.route) { inclusive = true }
                                }
                            }
                        },
                        onBack = { navController.popBackStack() },
                    )
                }
                composable(
                    route = Screen.AudiobookLibrary.route,
                    arguments = listOf(
                        navArgument("libraryId") { type = NavType.StringType },
                    ),
                ) {
                    AudiobookListScreen(
                        onBookClick = { itemId ->
                            navController.navigate(Screen.AudiobookDetail.createRoute(itemId))
                        },
                        onBack = { navController.popBackStack() },
                    )
                }
                composable(
                    route = Screen.AudiobookDetail.route,
                    arguments = listOf(
                        navArgument("itemId") { type = NavType.StringType },
                    ),
                ) {
                    AudiobookDetailScreen(
                        onBack = { navController.popBackStack() },
                    )
                }
                // Audiobookshelf podcast browse routes (beads_adagio-59p.2.1)
                composable(Screen.Podcasts.route) {
                    PodcastsScreen(
                        onOpenLibrary = { libraryId, replace ->
                            navController.navigate(Screen.PodcastLibrary.createRoute(libraryId)) {
                                // Single-library auto-forward replaces the picker
                                // so Back returns to the Library tab.
                                if (replace) {
                                    popUpTo(Screen.Podcasts.route) { inclusive = true }
                                }
                            }
                        },
                        onBack = { navController.popBackStack() },
                    )
                }
                composable(
                    route = Screen.PodcastLibrary.route,
                    arguments = listOf(
                        navArgument("libraryId") { type = NavType.StringType },
                    ),
                ) {
                    PodcastLibraryScreen(
                        onShowClick = { itemId ->
                            navController.navigate(Screen.PodcastShowDetail.createRoute(itemId))
                        },
                        onBack = { navController.popBackStack() },
                    )
                }
                composable(
                    route = Screen.PodcastShowDetail.route,
                    arguments = listOf(
                        navArgument("itemId") { type = NavType.StringType },
                    ),
                ) {
                    PodcastEpisodeListScreen(
                        // Episode taps play through the ViewModel (59p.2.2).
                        onBack = { navController.popBackStack() },
                    )
                }
                // Search screen (baw.4.1)
                composable(Screen.MusicSearch.route) {
                    SearchResultsScreen(
                        onBack = { navController.popBackStack() },
                        onArtistClick = { artistId ->
                            navController.navigate(Screen.ArtistDetail.createRoute(artistId))
                        },
                        onAlbumClick = { albumId ->
                            navController.navigate(Screen.AlbumDetail.createRoute(albumId))
                        },
                    )
                }
                // Navidrome playlist list (baw.4.2)
                composable(Screen.NavidromePlaylistList.route) {
                    NavidromePlaylistListScreen(
                        onBack = { navController.popBackStack() },
                        onPlaylistClick = { playlistId ->
                            navController.navigate(Screen.NavidromePlaylistDetail.createRoute(playlistId))
                        },
                    )
                }
                // Navidrome playlist detail (baw.4.2 / baw.4.3)
                composable(
                    route = Screen.NavidromePlaylistDetail.route,
                    arguments = listOf(
                        navArgument("playlistId") { type = NavType.StringType },
                    ),
                ) { backStackEntry ->
                    val playlistId = backStackEntry.arguments?.getString("playlistId") ?: ""
                    NavidromePlaylistDetailScreen(
                        // Pop only while this screen is on top: a leave signal landing during the
                        // exit animation must not pop the list screen too (PR #123 review).
                        onBack = { if (navController.currentBackStackEntry == backStackEntry) navController.popBackStack() },
                        playlistId = playlistId,
                    )
                }
                composable(
                    route = Screen.ArtistDetail.route,
                    arguments = listOf(
                        navArgument("artistId") { type = NavType.StringType },
                    ),
                ) {
                    ArtistDetailScreen(
                        onAlbumClick = { albumId ->
                            navController.navigate(Screen.AlbumDetail.createRoute(albumId))
                        },
                        onBack = { navController.popBackStack() },
                        backStackEntry = it,
                    )
                }
                composable(
                    route = Screen.AlbumDetail.route,
                    arguments = listOf(
                        navArgument("albumId") { type = NavType.StringType },
                    ),
                ) {
                    AlbumDetailScreen(
                        onBack = { navController.popBackStack() },
                        backStackEntry = it,
                    )
                }
                // Album browse route (baw.9.1)
                composable(Screen.AlbumBrowse.route) {
                    AlbumBrowseScreen(
                        onAlbumClick = { albumId ->
                            navController.navigate(Screen.AlbumDetail.createRoute(albumId))
                        },
                        onBack = { navController.popBackStack() },
                    )
                }
                // Genre browse routes (baw.2.4)
                composable(Screen.GenreBrowse.route) {
                    GenreBrowseScreen(
                        onGenreClick = { genreName ->
                            navController.navigate(Screen.GenreDetail.createRoute(genreName))
                        },
                        onBack = { navController.popBackStack() },
                    )
                }
                composable(
                    route = Screen.GenreDetail.route,
                    arguments = listOf(
                        navArgument("genreName") { type = NavType.StringType },
                    ),
                ) {
                    GenreDetailScreen(
                        onBack = { navController.popBackStack() },
                        backStackEntry = it,
                    )
                }
                composable(Screen.MyM3Us.route) {
                    MyM3UsScreen(
                        onPlaylistClick = { playlistId ->
                            navController.navigate(Screen.PlaylistDetail.createRoute(playlistId))
                        },
                        onEditAccount = { accountId ->
                            navController.navigate(Screen.AddAccount.createRoute(accountId))
                        },
                    )
                }
                composable(
                    route = Screen.PlaylistDetail.route,
                    arguments = listOf(
                        navArgument("playlistId") { type = NavType.StringType },
                    ),
                ) {
                    PlaylistDetailScreen(
                        onBack = { navController.popBackStack() },
                    )
                }
                composable(Screen.Accounts.route) {
                    AccountsScreen(
                        onAddAccount = {
                            navController.navigate(Screen.AddAccount.createRoute())
                        },
                        onEditAccount = { accountId ->
                            navController.navigate(Screen.AddAccount.createRoute(accountId))
                        },
                        onBack = { navController.popBackStack() },
                    )
                }
                composable(Screen.DownloadedMusic.route) {
                    StorageManagementScreen(
                        onBack = { navController.popBackStack() },
                    )
                }
                composable(Screen.Settings.route) {
                    SettingsScreen(
                        viewModel = settingsViewModel,
                        onNavigateToAccounts = {
                            navController.navigate(Screen.Accounts.route)
                        },
                        onNavigateToDownloads = {
                            navController.navigate(Screen.DownloadedMusic.route)
                        },
                        onNavigateToSxmChannelGroups = {
                            navController.navigate(Screen.SxmChannelGroups.route)
                        },
                        onNavigateToGroups = {
                            navController.navigate(Screen.Groups.route)
                        },
                        onNavigateToLicenses = {
                            navController.navigate(Screen.Licenses.route)
                        },
                        onNavigateToPrivacyPolicy = {
                            navController.navigate(Screen.PrivacyPolicy.route)
                        },
                        onDataDeleted = {
                            settingsViewModel.reloadSettings()
                            navController.navigate(Screen.Setup.route) {
                                popUpTo(0) { inclusive = true }
                            }
                        },
                    )
                }
                composable(Screen.SxmChannelGroups.route) {
                    SxmChannelGroupsScreen(
                        onBack = { navController.popBackStack() },
                    )
                }
                composable(Screen.Groups.route) {
                    GroupManagementScreen(
                        onBack = { navController.popBackStack() },
                    )
                }
                composable(Screen.Licenses.route) {
                    LicensesScreen(
                        onBack = { navController.popBackStack() },
                    )
                }
                composable(Screen.PrivacyPolicy.route) {
                    PrivacyPolicyScreen(
                        onBack = { navController.popBackStack() },
                    )
                }
                composable(
                    route = Screen.AddAccount.route,
                    arguments = listOf(
                        navArgument("accountId") {
                            type = NavType.StringType
                            nullable = true
                            defaultValue = null
                        },
                        navArgument("type") {
                            type = NavType.StringType
                            nullable = true
                            defaultValue = null
                        },
                    ),
                ) {
                    AddAccountScreen(
                        onBack = { navController.popBackStack() },
                    )
                }
            }
        }

        // beads_adagio-b2m: drop the sheet once playback stops.
        val nowPlayingShown = nowPlayingSheetShown(showNowPlaying, miniPlayerSource)
        // Can't loop: clearing the flag keeps nowPlayingShown false, so the key doesn't change.
        LaunchedEffect(nowPlayingShown) { if (!nowPlayingShown) showNowPlaying = false }
        if (nowPlayingShown) {
            NowPlayingSheet(
                onDismiss = { showNowPlaying = false },
                artworkDisplayMode = settings.artworkDisplayMode,
            )
        }

        // One-time "We Reorganized" tip (beads_adagio-15x.4) — explains the tab
        // moves once setup is complete. Can't cheaply tell an upgrading user
        // from a fresh install, so this shows once to everyone (see AppSettings
        // .hasSeenTabReorgTip kdoc). !showSplash: AlertDialog renders in its own
        // Window above the Compose tree, so without this gate it would float
        // over the splash animation (beads_adagio-15x.5).
        if (!showSplash && !isOnSetup && settings.setupCompleted && !settings.hasSeenTabReorgTip) {
            AlertDialog(
                onDismissRequest = { settingsViewModel.markTabReorgTipSeen() },
                title = { Text("We Reorganized") },
                text = {
                    Text(
                        "Favorites now pin to the top of Live. Loved has its own tab. " +
                            "And there's a new Library tab for your music.",
                    )
                },
                confirmButton = {
                    TextButton(onClick = { settingsViewModel.markTabReorgTipSeen() }) {
                        Text("Got it")
                    }
                },
            )
        }

        AdagioSplashOverlay(
            visible = showSplash,
            onFinished = { showSplash = false },
        )
    }
}
