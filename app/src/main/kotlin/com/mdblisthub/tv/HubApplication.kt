package com.mdblisthub.tv

import android.app.Application
import androidx.work.Configuration
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.disk.directory
import coil3.intercept.Interceptor
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.transitionFactory
import coil3.PlatformContext as CoilPlatformContext
import com.mdblisthub.tv.core.data.DataGraph
import com.mdblisthub.tv.core.data.work.HubWorkerFactory
import com.mdblisthub.tv.core.data.work.ImageMemoryTrimmer
import com.mdblisthub.tv.core.data.work.ImageWarmer
import com.mdblisthub.tv.core.model.HubThemeVariant
import com.mdblisthub.tv.core.network.ApiConfig
import com.mdblisthub.tv.core.network.ApiCredentials
import com.mdblisthub.tv.core.network.NetworkMeter
import com.mdblisthub.tv.core.ui.theme.HubColors
import com.mdblisthub.tv.core.ui.coil.AlwaysCrossfadeTransitionFactory
import com.mdblisthub.tv.player.OfflineDownloads
import com.mdblisthub.tv.ui.offline.keepOfflineSubtitles
import com.mdblisthub.tv.torrent.TorrentStreaming
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okio.Path.Companion.toOkioPath

class HubApplication : Application(), Configuration.Provider, SingletonImageLoader.Factory {

    /** Bounds bitmap decoding separately from OkHttp's socket limit. */
    private val imageWarmPermits = Semaphore(ArtworkBudget.MAX_WARMS)
    private val constrainedWarmPermits = Semaphore(ArtworkBudget.CONSTRAINED_WARMS)
    internal val artworkBudget by lazy { ArtworkBudget(this) }
    @Volatile private var artworkDiskCache: DiskCache? = null

    lateinit var graph: DataGraph
        private set

    override fun onCreate() {
        super.onCreate()
        // Before anything can build a network client: the keys are injected at
        // build time from outside the repository, not compiled into the source.
        ApiConfig.configure(
            ApiCredentials(
                tmdb = BuildConfig.TMDB_API_KEY,
                omdb = BuildConfig.OMDB_API_KEY,
                fanartTv = BuildConfig.FANART_TV_API_KEY,
                traktClientId = BuildConfig.TRAKT_CLIENT_ID,
                traktClientSecret = BuildConfig.TRAKT_CLIENT_SECRET,
                simklClientId = BuildConfig.SIMKL_CLIENT_ID,
                openSubtitles = BuildConfig.OPENSUBTITLES_API_KEY,
                wyzie = BuildConfig.WYZIE_API_KEY,
                appVersion = BuildConfig.VERSION_NAME,
            ),
        )
        NetworkMeter.install(this)
        TorrentStreaming.install(this)
        graph = DataGraph(this)
        ApiConfig.LANGUAGE = ApiConfig.metadataLanguageFor(graph.uiPreferences.startupLanguage())
        OfflineDownloads.initialize(this, graph.network.playbackClient)
        graph.scope.launch { keepOfflineSubtitles(graph) }

        // Read before the first frame rather than collected into composition.
        // The palette is global state that composition reads on its very first
        // pass, so letting it arrive asynchronously means every cold start
        // paints one frame in the default theme and then flips — a visible
        // flash on every launch, for someone who is not on Normal.
        //
        // Synchronous, but no longer blocking: this reads a one-key
        // SharedPreferences mirror instead of awaiting DataStore, so the main
        // thread is not parked on file I/O and protobuf parsing at the most
        // latency-sensitive point in the lifecycle. See `UiPreferencesStore`.
        HubColors.applyAmoledMode(graph.uiPreferences.startupAmoledMode())
        HubColors.apply(
            runCatching { graph.uiPreferences.startupTheme() }
                .getOrDefault(HubThemeVariant.NORMAL),
        )

        // Assigned after the graph exists, because the loader shares its
        // OkHttp client — one connection pool for artwork and metadata alike.
        graph.imageWarmer = ImageWarmer { urls -> warmArtwork(urls) }
        graph.warmHomeArtworkDuringIntro()

        graph.imageMemoryTrimmer = CoilMemoryTrimmer(this, artworkBudget)

        // Keeps TMDB in step with the interface language. Without it the
        // English option produced an English interface wrapped around
        // Portuguese synopses, titles and certifications — the metadata layer
        // never heard about the setting at all.
        graph.scope.launch {
            graph.uiPreferences.language.collect { tag ->
                val language = ApiConfig.metadataLanguageFor(tag)
                if (ApiConfig.LANGUAGE != language) {
                    ApiConfig.LANGUAGE = language
                    graph.media.forgetLocalizedMetadata()
                }
            }
        }
    }

    private suspend fun warmArtwork(urls: List<String>) {
        if (artworkBudget.warmConcurrency == 0) return
        val loader = SingletonImageLoader.get(this)
        coroutineScope {
            urls.map { url ->
                async {
                    val permits = if (artworkBudget.warmConcurrency <= ArtworkBudget.CONSTRAINED_WARMS) {
                        constrainedWarmPermits
                    } else {
                        imageWarmPermits
                    }
                    permits.withPermit {
                        // Asked again: a film may have started during the wait.
                        if (artworkBudget.warmConcurrency > 0) {
                            loader.execute(
                                ImageRequest.Builder(this@HubApplication)
                                    .data(url)
                                    .size(IMAGE_WARM_SIZE_PX, IMAGE_WARM_SIZE_PX)
                                    .build(),
                            )
                        }
                    }
                }
            }.awaitAll()
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_RUNNING_LOW) artworkBudget.reduceWarmup()
    }

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            // `{ graph }` and not `graph`: WorkManager reads this while it
            // initialises, which can happen before onCreate has finished.
            .setWorkerFactory(HubWorkerFactory { graph })
            .setMinimumLoggingLevel(android.util.Log.WARN)
            .build()

    /**
     * A generous disk cache is the point of the whole design: posters are
     * immutable once published, so a title browsed last week should never be
     * downloaded again. Half a gigabyte is roughly a year of casual browsing;
     * a phone short on space gets less, and stops being written to before the
     * artwork takes what is left. See [ArtworkBudget].
     */
    override fun newImageLoader(context: PlatformContext): ImageLoader =
        ImageLoader.Builder(context)
            .components {
                add(OkHttpNetworkFetcherFactory(callFactory = { graph.network.imageClient }))
                add(Interceptor { chain ->
                    val request = chain.request
                    val writesAllowed = withContext(Dispatchers.IO) {
                        artworkBudget.canWrite { artworkDiskCache?.size ?: 0L }
                    }
                    val guarded = if (!writesAllowed && request.diskCachePolicy.writeEnabled) {
                        request.newBuilder().diskCachePolicy(
                            if (request.diskCachePolicy.readEnabled) CachePolicy.READ_ONLY else CachePolicy.DISABLED,
                        ).build()
                    } else {
                        request
                    }
                    chain.withRequest(guarded).proceed()
                })
            }
            .memoryCache {
                MemoryCache.Builder().maxSizePercent(context, 0.25).build()
            }
            .diskCache {
                val directory = cacheDir.resolve("artwork")
                // A tiny positive cap lets Coil reclaim old entries even when
                // the phone starts up with the full storage reserve in use.
                DiskCache.Builder()
                    .directory(directory.toOkioPath())
                    .maxSizeBytes(artworkBudget.diskBytes(directory).coerceAtLeast(1L))
                    .build()
                    .also { artworkDiskCache = it }
            }
            .transitionFactory(AlwaysCrossfadeTransitionFactory())
            .build()

    private companion object {
        /** A phone's width: enough for a full-bleed card, less than a w1280 original. */
        const val IMAGE_WARM_SIZE_PX = 1080
    }
}

/**
 * Lends the video buffer the heap the poster cache is holding.
 *
 * The image cache is budgeted at 25% of the heap and the player's allocator at
 * a share of what is free — but a film playing and a wall of posters on screen
 * never happen at the same time, so during playback that quarter of the heap
 * is doing nothing except making the buffer smaller. Coil keeps
 * `initialMaxSize` precisely so a caller can hand the budget back afterwards.
 *
 * Nothing is lost by trimming: every entry is still on Coil's artwork disk
 * cache, so returning to the home screen re-decodes rather than re-downloads.
 */
@OptIn(coil3.annotation.ExperimentalCoilApi::class)
private class CoilMemoryTrimmer(
    private val context: CoilPlatformContext,
    private val budget: ArtworkBudget,
) : ImageMemoryTrimmer {

    override fun trimForPlayback() {
        budget.playing = true
        val cache = SingletonImageLoader.get(context).memoryCache ?: return
        cache.maxSize = (cache.initialMaxSize / PLAYBACK_DIVISOR).coerceAtLeast(MIN_BYTES)
    }

    override fun restore() {
        budget.playing = false
        val cache = SingletonImageLoader.get(context).memoryCache ?: return
        cache.maxSize = cache.initialMaxSize
    }

    private companion object {
        const val PLAYBACK_DIVISOR = 8L

        /** Enough for the artwork the player's own veil draws, and no more. */
        const val MIN_BYTES = 8L * 1024 * 1024
    }
}
