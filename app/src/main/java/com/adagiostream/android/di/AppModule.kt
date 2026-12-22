package com.adagiostream.android.di

import android.content.Context
import com.adagiostream.android.service.metadata.ESPNScoreService
import com.adagiostream.android.service.metadata.ITunesSearchApi
import com.adagiostream.android.service.metadata.SXMMetadataService
import com.adagiostream.android.service.metadata.StellarTunerLogApi
import com.adagiostream.android.service.metadata.XMPlaylistApi
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.service.player.CastManager
import com.adagiostream.android.service.player.LibraryTrackPlayer
import com.adagiostream.android.service.account.AccountManager
import com.adagiostream.android.service.player.VLCPlayerWrapper
import android.graphics.BitmapFactory
import coil3.ImageLoader
import coil3.annotation.ExperimentalCoilApi
import coil3.network.CacheStrategy
import coil3.network.HttpException
import coil3.network.NetworkRequest
import coil3.network.NetworkResponse
import coil3.intercept.Interceptor
import coil3.request.ErrorResult
import coil3.request.SuccessResult
import coil3.request.Options
import coil3.disk.DiskCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.CachePolicy
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfCoverArtFetcher
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfCoverArtKeyer
import com.adagiostream.android.service.navidrome.NavidromeCoverArtFetcher
import com.adagiostream.android.service.navidrome.NavidromeCoverArtKeyer
import com.adagiostream.android.service.navidrome.NavidromeCoverArtRequest
import dagger.Module
import okio.Buffer
import okio.IOException
import okio.Path.Companion.toOkioPath
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Response
import java.util.concurrent.TimeUnit
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object AppModule {

    @Provides
    @Singleton
    fun provideJson(): Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    @Provides
    @Singleton
    fun providePersistenceService(
        @ApplicationContext context: Context,
        json: Json,
    ): PersistenceService = PersistenceService(context, json)

    @Provides
    @Singleton
    fun provideCastManager(
        @ApplicationContext context: Context,
    ): CastManager = CastManager(context)

    @Provides
    @Singleton
    fun provideVLCPlayerWrapper(
        @ApplicationContext context: Context,
        persistenceService: PersistenceService,
        castManager: CastManager,
        accountManager: AccountManager,
    ): VLCPlayerWrapper {
        val settings = persistenceService.loadSettingsSync()
        return VLCPlayerWrapper(context, settings.bufferDurationSeconds.coerceIn(5, 15), castManager)
            .apply {
                saveAudioWhenPaused = settings.saveAudioWhenPaused
                accountManager.onChannelsGone = ::forgetChannels
            }
    }

    /**
     * Binds the [VLCPlayerWrapper] singleton as the [LibraryTrackPlayer] port the
     * [com.adagiostream.android.service.player.MusicPlaybackCoordinator] drives —
     * the coordinator depends on the interface (not the concrete wrapper) so it is
     * unit-testable on the JVM without native libVLC.
     */
    @Provides
    @Singleton
    fun provideLibraryTrackPlayer(wrapper: VLCPlayerWrapper): LibraryTrackPlayer = wrapper

    @Provides
    @Singleton
    fun provideXMPlaylistApi(client: OkHttpClient): XMPlaylistApi = XMPlaylistApi(client)

    @Provides
    @Singleton
    fun provideStellarTunerLogApi(client: OkHttpClient): StellarTunerLogApi = StellarTunerLogApi(client)

    @Provides
    @Singleton
    fun provideSXMMetadataService(
        xmPlaylistApi: XMPlaylistApi,
        stellarTunerLogApi: StellarTunerLogApi,
        persistenceService: PersistenceService,
    ): SXMMetadataService = SXMMetadataService(
        xmPlaylistApi = xmPlaylistApi,
        stellarTunerLogApi = stellarTunerLogApi,
        initialSource = persistenceService.loadSettingsSync().sxmMetadataSource,
    )

    @Provides
    @Singleton
    fun provideESPNScoreService(client: OkHttpClient): ESPNScoreService = ESPNScoreService(client)

    @Provides
    @Singleton
    fun provideITunesSearchApi(client: OkHttpClient): ITunesSearchApi = ITunesSearchApi(client)

    @Provides
    @Singleton
    fun provideImageLoader(
        @ApplicationContext context: Context,
        client: OkHttpClient,
    ): ImageLoader =
        ImageLoader.Builder(context)
            .components {
                // Standard OkHttp fetcher for regular https:// URLs.
                add(OkHttpNetworkFetcherFactory(callFactory = { client }, cacheStrategy = { PictureCacheStrategy }))
                add(KeptPictureOnFailure)
                // Navidrome cover art: stable cache key + authenticated URL fetch.
                // The keyer MUST be registered before the fetcher factory so Coil
                // uses it during cache-key resolution for NavidromeCoverArtRequest.
                add(NavidromeCoverArtKeyer())
                add(NavidromeCoverArtFetcher.Factory(client))
                // Audiobookshelf covers: same pattern — stable key (host+item+width),
                // tokened URL resolved at fetch time (beads_adagio-59p.1.4).
                add(AudiobookshelfCoverArtKeyer())
                add(AudiobookshelfCoverArtFetcher.Factory(client))
            }
            .memoryCachePolicy(CachePolicy.ENABLED)
            .diskCache {
                // Older versions kept failed answers here for good (beads_adagio-jely). Runs once per process, on
                // first use; after the first time there's nothing to delete.
                context.cacheDir.resolve("image_cache").deleteRecursively()
                DiskCache.Builder()
                    .directory(context.cacheDir.resolve("pictures").toOkioPath())
                    .maxSizeBytes(50L * 1024 * 1024) // 50MB
                    .build()
            }
            .diskCachePolicy(CachePolicy.ENABLED)
            .build()
}

/**
 * When a picture at a server address fails to load (the server is down, answers an error or not a picture), shows the
 * one kept from before, if any (beads_adagio-jely). Covers from the libraries' own fetchers aren't asked twice.
 */
object KeptPictureOnFailure : Interceptor {
    override suspend fun intercept(chain: Interceptor.Chain): coil3.request.ImageResult {
        val result = chain.proceed()
        val failed = result as? ErrorResult ?: return result
        if (failed.throwable !is IOException && failed.throwable !is HttpException) return result
        if (!chain.request.networkCachePolicy.readEnabled || !chain.request.data.toString().startsWith("http")) return result
        val kept = chain.withRequest(chain.request.newBuilder().networkCachePolicy(CachePolicy.DISABLED).build()).proceed()
        return if (kept is SuccessResult) kept else result
    }
}

/**
 * What the image loader keeps (beads_adagio-jely). Coil keeps some failed answers (404, 410, ...) and anything sent
 * with status 200 for good, under an address that never changes. This keeps only pictures, and asks again after a day
 * so a cover replaced on the server shows, but not without a network.
 */
@OptIn(ExperimentalCoilApi::class)
object PictureCacheStrategy : CacheStrategy {
    private val dayMs = TimeUnit.DAYS.toMillis(1)

    /** The most of an answer looked at to tell a picture: its size is near the start. */
    private const val CHECKED_BYTES = 1024L * 1024

    /** Only tests change it. */
    internal var now: () -> Long = System::currentTimeMillis

    override suspend fun read(cacheResponse: NetworkResponse, networkRequest: NetworkRequest, options: Options): CacheStrategy.ReadResult {
        // Coil asks only what is kept when it finds no network.
        val offline = networkRequest.headers["Cache-Control"]?.contains("only-if-cached") == true
        // A time ahead of the clock (the clock was put back) counts as old.
        return if (offline || now() - cacheResponse.responseMillis in 0 until dayMs) {
            CacheStrategy.ReadResult(cacheResponse)
        } else {
            CacheStrategy.ReadResult(networkRequest)
        }
    }

    /** Throws for what isn't kept: Coil then hands nothing out, and a picture kept before stays. */
    override suspend fun write(
        cacheResponse: NetworkResponse?,
        networkRequest: NetworkRequest,
        networkResponse: NetworkResponse,
        options: Options,
    ): CacheStrategy.WriteResult {
        if (networkResponse.code !in 200 until 300) throw HttpException(networkResponse)
        // Looked at, not taken: Coil still streams the whole answer to disk, or reads it itself when it can't keep it.
        val peek = (networkResponse.delegate as? Response)?.body?.source()?.peek() ?: throw IOException("Not a picture")
        val start = Buffer()
        while (start.size < CHECKED_BYTES && peek.read(start, CHECKED_BYTES - start.size) != -1L) Unit
        // Only the size is read: the phone's own judgement of what is a picture.
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeStream(start.inputStream(), null, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IOException("Not a picture")
        return CacheStrategy.WriteResult(networkResponse.copy(responseMillis = now()))
    }
}
