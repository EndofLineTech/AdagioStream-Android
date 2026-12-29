package com.adagiostream.android.di

import android.content.Context
import android.media.AudioManager
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.service.account.AccountManager
import com.adagiostream.android.service.audiobookshelf.ABSProgressSyncQueue
import com.adagiostream.android.service.audiobookshelf.AudiobookPlaybackCoordinator
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfApi
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfApiFactory
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfAuth
import com.adagiostream.android.service.audiobookshelf.OfflineAudiobookSource
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.service.player.AudiobookPlaybackLauncher
import com.adagiostream.android.service.player.PodcastPlaybackLauncher
import com.adagiostream.android.service.player.VLCPlayerWrapper
import dagger.Lazy
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.io.File
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object AudiobookshelfModule {

    /**
     * Provides an [AudiobookshelfApiFactory] backed by the app's shared
     * [OkHttpClient] (from [NetworkModule]) — which carries no logging
     * interceptor in release, so Bearer/JWT auth material is never logged.
     */
    @Provides
    @Singleton
    fun provideAudiobookshelfApiFactory(client: OkHttpClient): AudiobookshelfApiFactory =
        AudiobookshelfApiFactory { host, username, password, tokens, onTokensChanged ->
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

    /** Disk-persisted offline progress queue (beads_adagio-59p.1.5). */
    @Provides
    @Singleton
    fun provideAbsProgressSyncQueue(
        @ApplicationContext context: Context,
        accountManager: Lazy<AccountManager>,
    ): ABSProgressSyncQueue = ABSProgressSyncQueue(
        File(context.filesDir, "abs_progress_queue.json"),
        asideDir = context.noBackupFilesDir,
        accounts = { accountManager.get().accounts.value },
    )

    /**
     * The audiobook playback engine (beads_adagio-59p.1.5). Driven through the
     * [VLCPlayerWrapper]'s AudiobookFilePlayer port; rotated JWTs are written
     * straight back to the encrypted account store via [AccountManager]
     * (Lazy — the manager pulls in the whole account graph, only needed on an
     * actual rotation).
     */
    @Provides
    @Singleton
    fun provideAudiobookPlaybackCoordinator(
        wrapper: VLCPlayerWrapper,
        queue: ABSProgressSyncQueue,
        apiFactory: AudiobookshelfApiFactory,
        persistenceService: PersistenceService,
        accountManager: Lazy<AccountManager>,
        offlineBooks: OfflineAudiobookSource,
        @ApplicationContext context: Context,
    ): AudiobookPlaybackCoordinator {
        val tokenPersistScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        return AudiobookPlaybackCoordinator(
            player = wrapper,
            queue = queue,
            apiFactory = apiFactory,
            persistenceService = persistenceService,
            playerState = wrapper.playbackState,
            playbackSource = wrapper.playbackSource,
            listenerChoices = { wrapper.listenerChoices },
            listenerPause = { wrapper.listenerPause },
            currentAccount = { chosen -> accountManager.get().accounts.value.find { it.id == chosen.id } ?: chosen },
            accounts = { accountManager.get().accounts.value },
            onTokensRotated = { account, tokens ->
                val abs = account.type as? AccountType.Audiobookshelf
                if (abs != null) {
                    tokenPersistScope.launch {
                        // Persist-only: a token rotation must not re-fetch every
                        // channel list (review M2).
                        accountManager.get().updateAccountTokens(account.id, abs, tokens)
                    }
                }
            },
            offlineBooks = offlineBooks,
            isInCall = { context.getSystemService(AudioManager::class.java).mode != AudioManager.MODE_NORMAL },
        ).also {
            wrapper.isOpeningBook = { it.isOpening }
            wrapper.onListenerPlay = it::onListenerPlay
            wrapper.freshAudiobookUrl = it::freshFileUrl
            wrapper.isChoiceOpening = it::isChoiceOpening
        }
    }

    /**
     * Bridges the browsing UI's Resume/Play affordance (beads_adagio-59p.1.4)
     * to the playback engine (59p.1.5). Pure delegation — the coordinator
     * owns session open/close, resume position, and token rotation.
     *
     * The open runs in the coordinator's scope, not the caller's: leaving the
     * screen must not cancel it (beads_adagio-5bmp). Undispatched: called on
     * the main thread, the coordinator (Main.immediate) registers the choice
     * before this returns, so a later one still wins. From another thread
     * that order is not kept.
     */
    @Provides
    @Singleton
    fun provideAudiobookPlaybackLauncher(
        coordinator: AudiobookPlaybackCoordinator,
    ): AudiobookPlaybackLauncher =
        AudiobookPlaybackLauncher { account, libraryItemId, resumeOverride, listPlace ->
            coordinator.scope.launch(start = CoroutineStart.UNDISPATCHED) {
                coordinator.playAudiobook(account, libraryItemId, resumeOverride, listPlace)
            }
        }

    /**
     * Bridges episode taps (beads_adagio-59p.2.2) to the playback engine —
     * pure delegation, same shape as [provideAudiobookPlaybackLauncher].
     */
    @Provides
    @Singleton
    fun providePodcastPlaybackLauncher(
        coordinator: AudiobookPlaybackCoordinator,
    ): PodcastPlaybackLauncher =
        PodcastPlaybackLauncher { account, showLibraryItemId, episodeId, context, listPlace ->
            coordinator.scope.launch(start = CoroutineStart.UNDISPATCHED) {
                coordinator.playPodcastEpisode(account, showLibraryItemId, episodeId, context, listPlace = listPlace)
            }
        }
}
