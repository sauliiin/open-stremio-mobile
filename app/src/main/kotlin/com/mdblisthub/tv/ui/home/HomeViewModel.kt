package com.mdblisthub.tv.ui.home

import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mdblisthub.tv.core.data.DataGraph
import com.mdblisthub.tv.core.data.repository.ListsRepository.PageResult
import com.mdblisthub.tv.core.model.MediaItem
import com.mdblisthub.tv.core.model.AddonCatalog
import com.mdblisthub.tv.core.model.AddonCatalogItem
import com.mdblisthub.tv.core.model.LibraryBucket
import com.mdblisthub.tv.core.model.MediaList
import com.mdblisthub.tv.core.model.MediaType
import com.mdblisthub.tv.core.model.MdblistHomeFeed
import com.mdblisthub.tv.core.model.RecommendationRow
import com.mdblisthub.tv.core.model.ResumePoint
import com.mdblisthub.tv.core.model.ScrobbleTarget
import com.mdblisthub.tv.core.network.AccountWrites
import com.mdblisthub.tv.player.OfflineDownloads
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull

internal sealed interface HomeMediaRow {
    val position: Int

    data class Mdblist(val list: MediaList, override val position: Int) : HomeMediaRow
    data class Feed(val feed: MdblistHomeFeed, override val position: Int) : HomeMediaRow
    data class Stremio(val catalog: AddonCatalog, override val position: Int) : HomeMediaRow
}

/**
 * A request to keep a just-moved row in view, at the index it moved to.
 *
 * The index is the row's position within `homeRows`; the screen adds whatever
 * fixed items sit above the row list before scrolling.
 *
 * [id] exists only so that moving the *same* row twice in a row still counts
 * as a new request: a `StateFlow` drops a value equal to the one it already
 * holds, and without the counter the second press of "move down" would be
 * published, deduplicated, and never acted on.
 */
internal data class HomeRowReveal(val rowIndex: Int, val id: Long)

@OptIn(ExperimentalCoroutinesApi::class)
class HomeViewModel(private val graph: DataGraph) : ViewModel() {

    /**
     * Rows are lazy and routinely leave composition while the user scrolls.
     * Keeping one StateFlow per list preserves its last Room emission, so a
     * row returning from above is full-sized immediately instead of briefly
     * reappearing as an empty, zero-height item during focus search.
     */
    private val itemFlows = mutableMapOf<Long, StateFlow<List<MediaItem>>>()
    private val catalogItemFlows = mutableMapOf<String, MutableStateFlow<List<AddonCatalogItem>>>()
    private val catalogLoadJobs = mutableMapOf<String, Job>()
    private val loadedCatalogs = mutableSetOf<String>()
    private val loadingMoreLists = mutableSetOf<Long>()
    private val exhaustedLists = mutableSetOf<Long>()
    private val nextPageRetryAt = mutableMapOf<Long, Long>()
    private val moveMutex = Mutex()
    private var dynamicRefreshJob: Job? = null
    private var spotlightLoadJob: Job? = null

    /**
     * The row a reorder just moved, for the screen to scroll back into view.
     *
     * Reordering writes through Room/DataStore and comes back as a new
     * `homeRows`, and a `LazyColumn` keeps its scroll anchored to whatever was
     * at the top rather than to the item that moved — so with rows this tall
     * the moved one routinely lands outside the viewport and the reorder looks
     * like it did nothing. Naming it here is what lets the screen follow it.
     */
    private val _rowToReveal = MutableStateFlow<HomeRowReveal?>(null)
    internal val rowToReveal: StateFlow<HomeRowReveal?> = _rowToReveal.asStateFlow()
    private var rowRevealCounter = 0L

    /** Called by the screen once it has scrolled to [rowToReveal]. */
    internal fun onRowRevealed() {
        _rowToReveal.value = null
    }

    private val _initialSyncComplete = MutableStateFlow(false)
    val initialSyncComplete: StateFlow<Boolean> = _initialSyncComplete.asStateFlow()

    val allAddonCatalogs: StateFlow<List<AddonCatalog>> = graph.addons.observeCatalogs()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _isEditMode = MutableStateFlow(false)
    val isEditMode: StateFlow<Boolean> = _isEditMode.asStateFlow()

    /**
     * Straight out of Room. The home paints on the first frame from whatever
     * the last sync left behind; the refresh below writes over it whenever it
     * finishes, and nothing on screen ever waits for the network.
     */
    val allLists: StateFlow<List<MediaList>> = graph.lists.observeLists()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val allFeeds: StateFlow<List<MdblistHomeFeed>> = graph.homeFeeds.observeFeeds()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val lists: StateFlow<List<MediaList>> = kotlinx.coroutines.flow.combine(allLists, _isEditMode) { lists, editMode ->
        if (editMode) lists else lists.filter { !it.hidden }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val addonCatalogs: StateFlow<List<AddonCatalog>> =
        kotlinx.coroutines.flow.combine(allAddonCatalogs, _isEditMode) { catalogs, editMode ->
            if (editMode) catalogs else catalogs.filter { !it.hidden }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val feeds: StateFlow<List<MdblistHomeFeed>> =
        kotlinx.coroutines.flow.combine(allFeeds, _isEditMode) { feeds, editMode ->
            if (editMode) feeds else feeds.filter { !it.hidden }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val resumePoints: StateFlow<List<ResumePoint>> = graph.playback.resumePoints
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Whether there is anything behind the downloads button. */
    val hasOffline: StateFlow<Boolean> = OfflineDownloads.observeCompleted()
        .map { it.isNotEmpty() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /** What the local stores hold, read whole rather than row by row. See [emptyHomeState]. */
    internal val localRows: StateFlow<LocalRows?> = combine(
        graph.auth.mdblistLinked,
        graph.lists.observeLists(),
        graph.homeFeeds.observeFeeds(),
        graph.addons.observeCatalogs(),
    ) { linked, lists, feeds, catalogs ->
        LocalRows(
            linked = linked,
            any = lists.isNotEmpty() || feeds.isNotEmpty() || catalogs.isNotEmpty(),
            visible = lists.any { !it.hidden } || feeds.any { !it.hidden } || catalogs.any { !it.hidden },
        )
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val watchedIds: StateFlow<Set<Int>> = graph.library.observeBucket(com.mdblisthub.tv.core.model.LibraryBucket.WATCHED)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    val watchedEpisodes: StateFlow<Set<String>> = graph.library.observeWatchedEpisodes()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    fun toggleEditMode() {
        _isEditMode.value = !_isEditMode.value
    }

    fun setEditMode(enabled: Boolean) {
        _isEditMode.value = enabled
    }

    fun toggleListVisibility(list: MediaList) {
        viewModelScope.launch {
            graph.lists.toggleVisibility(list.id, !list.hidden)
        }
    }

    fun moveList(list: MediaList, direction: Int) {
        viewModelScope.launch { graph.lists.move(list.id, direction) }
    }

    fun renameList(list: MediaList, name: String) {
        viewModelScope.launch { graph.lists.rename(list.id, name) }
    }

    fun deleteList(list: MediaList) {
        itemFlows.remove(list.id)
        loadingMoreLists.remove(list.id)
        exhaustedLists.remove(list.id)
        nextPageRetryAt.remove(list.id)
        viewModelScope.launch { graph.lists.delete(list.id) }
    }

    fun toggleCatalogVisibility(catalog: AddonCatalog) {
        viewModelScope.launch {
            graph.addons.toggleCatalogVisibility(catalog, !catalog.hidden)
        }
    }

    fun renameCatalog(catalog: AddonCatalog, name: String) {
        viewModelScope.launch { graph.addons.renameCatalog(catalog, name) }
    }

    fun deleteCatalog(catalog: AddonCatalog) {
        val cacheKey = catalogCacheKey(catalog)
        catalogLoadJobs.remove(cacheKey)?.cancel()
        catalogItemFlows.remove(cacheKey)
        loadedCatalogs.remove(cacheKey)
        viewModelScope.launch { graph.addons.deleteCatalog(catalog) }
    }

    fun toggleFeedVisibility(feed: MdblistHomeFeed) {
        viewModelScope.launch { graph.homeFeeds.toggleVisibility(feed, !feed.hidden) }
    }

    fun renameFeed(feed: MdblistHomeFeed, name: String) {
        viewModelScope.launch { graph.homeFeeds.rename(feed, name) }
    }

    fun deleteFeed(feed: MdblistHomeFeed) {
        viewModelScope.launch { graph.homeFeeds.delete(feed) }
    }

    /** Reorders the combined MDBList + Stremio rows, including across their boundary. */
    internal fun moveRow(rows: List<HomeMediaRow>, index: Int, direction: Int) {
        val target = index + direction
        if (target !in rows.indices) return
        val reordered = rows.toMutableList().apply {
            val row = removeAt(index)
            add(target, row)
        }
        viewModelScope.launch {
            // A held lock means the UI has not observed the previous order yet.
            // Dropping key-repeat events here is safer than queueing snapshots
            // built from stale positions and applying them after the first move.
            if (!moveMutex.tryLock()) return@launch

            // Announced here — after the lock, so a dropped repeat never moves
            // the viewport for a reorder that did not happen, but *before* the
            // write, deliberately. The new order has to travel through
            // DataStore/Room and come back as a fresh `homeRows`, and waiting
            // for that would race the emission: the screen would run its scroll
            // against the old order and follow the row to where it used to be.
            // The destination index is already known, and scrolling a
            // `LazyColumn` to an index does not require the item to be there
            // yet — the viewport moves at once and the rows settle into it.
            rowRevealCounter++
            _rowToReveal.value = HomeRowReveal(target, rowRevealCounter)

            try {
                runCatching {
                    graph.lists.setPositions(
                        reordered.mapIndexedNotNull { position, row ->
                            (row as? HomeMediaRow.Mdblist)?.list?.id?.let { it to position }
                        }.toMap(),
                    ).getOrThrow()
                    graph.addons.setCatalogPositions(
                        reordered.mapIndexedNotNull { position, row ->
                            when (row) {
                                is HomeMediaRow.Stremio -> row.catalog.key to position
                                is HomeMediaRow.Feed -> row.feed.key to position
                                is HomeMediaRow.Mdblist -> null
                            }
                        }.toMap(),
                    ).getOrThrow()
                }
            } finally {
                moveMutex.unlock()
            }
        }
    }

    fun itemsFor(listId: Long): StateFlow<List<MediaItem>> =
        itemFlows.getOrPut(listId) {
            graph.lists.observeItems(listId)
                .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
        }

    /** Drives the panel above the rows. */
    private val _focused = MutableStateFlow<MediaItem?>(null)
    val focused: StateFlow<MediaItem?> = _focused.asStateFlow()

    /** The "Continuar assistindo" card behind [focused], when that is where it came from. */
    private val _focusedResume = MutableStateFlow<ResumePoint?>(null)

    /** The episode that card resumes, for the hero panel's date and number. */
    val focusedEpisode: StateFlow<com.mdblisthub.tv.core.model.Episode?> = _focusedResume
        .flatMapLatest { point ->
            val showId = point?.tmdbId
            val season = point?.season
            val number = point?.episode
            if (showId == null || showId <= 0 || season == null || number == null) {
                flowOf(null)
            } else {
                graph.media.observeEpisodes(showId, season)
                    .map { episodes -> episodes.firstOrNull { it.episodeNumber == number } }
            }
        }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /**
     * Drives the fanart specifically — separate from [focused] because a
     * list card only ever carries a poster, never a backdrop (mdblist's list
     * endpoint doesn't return one), so the raw item's own `backdropUrl` is
     * always null off every row except "Continuar assistindo". Falling back
     * to the poster there means a portrait image stretched to cover a
     * full-bleed landscape panel — soft to the point of looking broken.
     *
     * This instead watches the hero's own data, which the card's artwork
     * lookup has already answered for anything on screen. So a tap changes
     * the whole panel at once, with no wait and no request of its own.
     */
    val focusedBackdropUrl: StateFlow<String?> = _focused
        .flatMapLatest { item ->
            if (item == null) {
                flowOf(null)
            } else {
                graph.media.observeHero(item).map { hero ->
                    hero?.backdropUrl ?: item.backdropUrl
                        ?: item.tmdbId.takeIf { it > 0 }
                            ?.let { graph.media.getFanartBackdropUrl(item.type, it) }
                }
            }
        }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val focusedDetail: StateFlow<com.mdblisthub.tv.core.model.MediaDetail?> = _focused
        .flatMapLatest { item -> if (item == null) flowOf(null) else graph.media.observeHero(item) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private val trailerCloses = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** The title whose trailer the viewer closed: it stays closed until another takes focus. */
    private var closedTrailerOf: String? = null

    fun closeTrailer() {
        trailerCloses.tryEmit(Unit)
    }

    /**
     * Trailer MP4 for the focused title, resolved only after a dwell on it.
     *
     * The dwell counts time looking at Home and nothing else. Leaving stops it
     * at once and forgets the trailer, or it would run out behind an open
     * title and the trailer would start by itself on the way back.
     */
    val focusedTrailerUrl: StateFlow<String?> = combine(
        graph.uiPreferences.autotrailer,
        // Resolving an addon card's TMDB id republishes the same title; that
        // must not restart its dwell.
        _focused.distinctUntilChanged { old, new ->
            old?.imdbId != null && old.imdbId == new?.imdbId
        },
    ) { enabled, item -> enabled to item }
        .flatMapLatest { (enabled, item) ->
            if (!enabled || item == null) {
                flowOf<String?>(null)
            } else {
                kotlinx.coroutines.flow.flow<String?> {
                    // Clear the previous title immediately; resolving the next
                    // one happens only if focus remains still through the dwell.
                    emit(null)
                    val title = item.imdbId ?: item.key
                    if (closedTrailerOf == title) return@flow
                    closedTrailerOf = null
                    delay(TRAILER_DWELL_MS)
                    val imdbId = item.imdbId?.takeIf(String::isNotBlank)
                        ?: graph.media.observeDetail(item.type, item.tmdbId).first()?.imdbId
                    val url = imdbId?.let { runCatching { graph.trailers.mp4For(it) }.getOrNull() }
                        ?: return@flow
                    emit(url)
                    trailerCloses.first()
                    closedTrailerOf = title
                    emit(null)
                }
            }
        }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(stopTimeoutMillis = 0, replayExpirationMillis = 0), null)

    /**
     * "Porque você assistiu" — built once per visit, not persisted: unlike
     * the mdblist rows above, TMDB's recommendations have nothing worth
     * caching in Room for, and the five seeds are cheap to re-derive from
     * whatever "Last Watched" looks like right now.
     */
    private val _becauseYouWatched = MutableStateFlow<List<RecommendationRow>>(emptyList())
    val becauseYouWatched: StateFlow<List<RecommendationRow>> = _becauseYouWatched.asStateFlow()

    /** Personalised, artwork-safe recommendations used by the Nuvio-style hero. */
    private val _spotlight = MutableStateFlow<List<MediaItem>>(emptyList())
    val spotlight: StateFlow<List<MediaItem>> = _spotlight.asStateFlow()

    private val _spotlightLoaded = MutableStateFlow(false)
    val spotlightLoaded: StateFlow<Boolean> = _spotlightLoaded.asStateFlow()

    private val _spotlightIndex = MutableStateFlow(0)

    val spotlightItem: StateFlow<MediaItem?> =
        kotlinx.coroutines.flow.combine(_spotlight, _spotlightIndex) { items, index ->
            items.getOrNull(index)
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Detail is hydrated only for the visible slide, not for the whole pool. */
    val spotlightDetail: StateFlow<com.mdblisthub.tv.core.model.MediaDetail?> = spotlightItem
        .flatMapLatest { item ->
            if (item == null || item.tmdbId <= 0) {
                flowOf(null)
            } else {
                kotlinx.coroutines.flow.flow<com.mdblisthub.tv.core.model.MediaDetail?> {
                    emit(null)
                    kotlinx.coroutines.coroutineScope {
                        launch {
                            graph.media.ensureDetail(item.type, item.tmdbId)
                            graph.media.refreshSpotlightRating(item)
                        }
                        emitAll(graph.media.observeDetail(item.type, item.tmdbId))
                    }
                }
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private var spotlightWarmJob: Job? = null

    fun selectSpotlight(index: Int) {
        if (index !in _spotlight.value.indices) return
        _spotlightIndex.value = index
        spotlightWarmJob?.cancel()
        spotlightWarmJob = viewModelScope.launch {
            // A quick run of swipes warms nothing on the way past.
            delay(SPOTLIGHT_SETTLE_MS)
            vetNextSpotlight(index)
        }
    }

    /**
     * Warms the slide after the one on screen, and drops it from the pool when
     * its IMDb rating turns out to be below the bar — so neither the timer nor
     * a swipe lands on it.
     *
     * The bar cannot be applied where the pool is built: it comes from TMDB's
     * neighbour endpoints, which carry no IMDb figure, and asking for one per
     * title would be a request for every title in a pool of dozens. Here it
     * costs nothing extra, since the next slide's detail is fetched anyway.
     */
    private suspend fun vetNextSpotlight(index: Int) {
        repeat(SPOTLIGHT_CANDIDATES) {
            val next = _spotlight.value.getOrNull(index + 1)?.takeIf { it.tmdbId > 0 } ?: return
            graph.media.ensureDetail(next.type, next.tmdbId)
            if (meetsRatingBar(next)) return
            _spotlight.update { items -> items - next }
        }
    }

    /**
     * Whether a title clears the IMDb bar for its own kind — 6 for a film, 7
     * for a show — reading only what is already cached.
     *
     * Answers `true` for a title with no rating yet and for one that has no
     * IMDb entry at all: this filters titles that are known bad, it does not
     * demand proof of quality before anything may be shown.
     */
    private suspend fun meetsRatingBar(item: MediaItem): Boolean {
        val imdb = graph.media.observeDetail(item.type, item.tmdbId).first()
            ?.ratings?.firstOrNull { it.key == IMDB_RATING_KEY }?.score
            ?: return true
        return imdb >= if (item.type == MediaType.SHOW) SHOW_IMDB_BAR else MOVIE_IMDB_BAR
    }

    /** Loads the hero lazily, because Netflixy and Primefly do not render it. */
    fun ensureSpotlight() {
        if (_spotlightLoaded.value || spotlightLoadJob?.isActive == true) return
        spotlightLoadJob = viewModelScope.launch {
            try {
                val pool = graph.recommendations.spotlight()
                _spotlight.value = pool.drop(openingIndex(pool))
                _spotlightIndex.value = 0
            } finally {
                _spotlightLoaded.value = true
            }
        }
    }

    /**
     * Which title the hero opens on: the first of the leading few that clears
     * the bar. Nothing in a pool this fresh has a rating yet, so this one slot
     * — the most seen in the app — is resolved rather than guessed. Bounded in
     * both titles and time, so a slow connection opens on the first one.
     */
    private suspend fun openingIndex(pool: List<MediaItem>): Int =
        withTimeoutOrNull(SPOTLIGHT_OPENING_TIMEOUT_MS) {
            pool.take(SPOTLIGHT_CANDIDATES).withIndex().firstOrNull { (_, item) ->
                graph.media.ensureDetail(item.type, item.tmdbId)
                meetsRatingBar(item)
            }?.index
        } ?: 0

    private var lastDynamicRefreshNanos: Long? = null
    private var refreshedAccountRevision = -1L
    private var refreshedTrip = 0

    init {
        refreshDynamicRows()
    }

    /**
     * Refreshes account activity when Home becomes visible again.
     *
     * Not on *every* return: opening a title and coming straight back used to
     * re-read the list index, every feed, the resume points and the cloud
     * addon list, and to download every visited addon catalog again — on
     * mobile data, for an account nothing had happened to. A return within
     * [DYNAMIC_REFRESH_MIN_INTERVAL_NANOS] of the last refresh is skipped,
     * unless something says the rows may really have changed:
     *
     * - [trip] moved on, which the navigation host counts whenever the app
     *   went to the background or the viewer went anywhere other than a title,
     *   the search or another tab of this same screen — the player, Settings,
     *   Addons, sign-in. A count rather than a flag because Home and Lists are
     *   two of these view models, and each has its own refresh to catch up on;
     * - this device wrote to the account since ([AccountWrites]);
     * - the last refresh failed.
     */
    fun refreshDynamicRows(trip: Int = 0) {
        val force = trip != refreshedTrip
        refreshedTrip = trip
        val accountRevision = AccountWrites.revision
        val refreshedRecently = lastDynamicRefreshNanos
            ?.let { System.nanoTime() - it < DYNAMIC_REFRESH_MIN_INTERVAL_NANOS } == true
        if (!force && refreshedRecently && accountRevision == refreshedAccountRevision) return

        // A previously exhausted page may have gained items while Home was in
        // the background. It is allowed one new end-of-row probe on return.
        exhaustedLists.clear()
        refreshLoadedCatalogs(allAddonCatalogs.value)
        if (dynamicRefreshJob?.isActive == true) return
        lastDynamicRefreshNanos = System.nanoTime()
        refreshedAccountRevision = accountRevision
        dynamicRefreshJob = viewModelScope.launch {
            try {
                kotlinx.coroutines.coroutineScope {
                    // The index is a small no-store request. Keeping it in the
                    // same single-flight refresh as the activity feeds makes a
                    // list created on MDBList appear as soon as Home resumes,
                    // without racing an identical startup request.
                    launch {
                        // The index stands in for "the network answered". A
                        // phone that woke before its connection must not then
                        // sit out the window with nothing loaded.
                        if (graph.lists.refreshLists(force = true).isFailure) {
                            lastDynamicRefreshNanos = null
                        }
                    }
                    launch { graph.homeFeeds.refresh() }
                    launch { _becauseYouWatched.value = graph.recommendations.becauseYouWatched() }
                    launch { graph.playback.refreshResumePoints() }
                    launch { graph.library.refresh(com.mdblisthub.tv.core.model.LibraryBucket.WATCHED) }
                    // Addons installed on another device land here too, not
                    // only on a cold start: this is the same "account activity
                    // changed elsewhere" case as the rows above, and without
                    // it a phone left open never sees what the television just
                    // installed.
                    launch { graph.firebaseSync.restore() }
                }
                graph.scheduler.hydrateSoon()
            } finally {
                _initialSyncComplete.value = true
            }
        }
    }

    fun onFocused(item: MediaItem) = onFocused(item, resumePoint = null)

    fun onFocused(item: MediaItem, resumePoint: ResumePoint?) {
        _focusedResume.value = resumePoint
        // The season is fetched once and cached; `ensureEpisodes` is a no-op
        // afterwards, the same way `prefetch` below is for the detail row.
        val showId = resumePoint?.tmdbId
        val season = resumePoint?.season
        if (showId != null && showId > 0 && season != null) {
            viewModelScope.launch { graph.media.ensureEpisodes(showId, season) }
        }
        _focused.value = item
        // Warming the detail on focus is what makes opening a title feel
        // instant: by the time the user opens it, it is already in Room.
        if (item.tmdbId > 0) {
            graph.prefetcher.prefetch(item.type, item.tmdbId)
        } else {
            // Stremio add-on catalogues identify titles by IMDb ID, whereas
            // the hero's clearlogo and synopsis cache is TMDB-keyed. Without
            // this lookup the panel never got either piece of metadata.
            val imdbId = item.imdbId ?: return
            viewModelScope.launch {
                graph.media.resolveImdb(item.type, imdbId).onSuccess { tmdbId ->
                    // Another card may have been tapped while the lookup was
                    // in flight; never replace it with a late result.
                    if (_focused.value?.key != item.key) return@onSuccess
                    _focused.value = item.copy(tmdbId = tmdbId)
                    graph.prefetcher.prefetch(item.type, tmdbId)
                }
            }
        }
    }

    fun itemsForCatalog(catalog: AddonCatalog): StateFlow<List<AddonCatalogItem>> =
        catalogItemFlows.getOrPut(catalogCacheKey(catalog)) {
            MutableStateFlow(emptyList())
        }.asStateFlow()

    fun ensureCatalog(catalog: AddonCatalog, force: Boolean = false) {
        val cacheKey = catalogCacheKey(catalog)
        val target = catalogItemFlows.getOrPut(cacheKey) { MutableStateFlow(emptyList()) }
        if (!force && cacheKey in loadedCatalogs) return
        if (catalogLoadJobs[cacheKey]?.isActive == true) return

        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                graph.addons.catalogItems(catalog).onSuccess { items ->
                    // The flow itself is identity-scoped, so a response from an
                    // old configured base can never overwrite the new one.
                    target.value = items
                    loadedCatalogs += cacheKey
                }
            } finally {
                if (catalogLoadJobs[cacheKey] === coroutineContext[Job]) {
                    catalogLoadJobs.remove(cacheKey)
                }
            }
        }
        catalogLoadJobs[cacheKey] = job
        job.start()
    }

    /** Revalidates only catalogs that have actually been visited on this Home. */
    private fun refreshLoadedCatalogs(catalogs: List<AddonCatalog>) {
        val currentByKey = catalogs.associateBy(::catalogCacheKey)
        val activeKeys = currentByKey.keys

        catalogLoadJobs.keys.filterNot { it in activeKeys }.forEach { staleKey ->
            catalogLoadJobs.remove(staleKey)?.cancel()
        }
        catalogItemFlows.keys.retainAll(activeKeys)
        loadedCatalogs.retainAll(activeKeys)

        currentByKey.forEach { (cacheKey, catalog) ->
            if (cacheKey in catalogItemFlows) ensureCatalog(catalog, force = true)
        }
    }

    fun ensureItems(listId: Long) {
        viewModelScope.launch { graph.lists.refreshItems(listId) }
    }

    fun loadMore(listId: Long, loadedCount: Int) {
        if (listId in loadingMoreLists || listId in exhaustedLists) return
        if (SystemClock.elapsedRealtime() < (nextPageRetryAt[listId] ?: 0L)) return
        loadingMoreLists += listId
        viewModelScope.launch {
            try {
                graph.lists.loadMore(listId, loadedCount).onSuccess { result ->
                    if (result == PageResult.EXHAUSTED) exhaustedLists += listId
                    nextPageRetryAt.remove(listId)
                }.onFailure {
                    nextPageRetryAt[listId] = SystemClock.elapsedRealtime() + LIST_PAGE_RETRY_DELAY_MS
                }
            } finally {
                loadingMoreLists -= listId
            }
        }
    }

    /**
     * Drops a title from "Continuar assistindo", here and on the account.
     *
     * `PlaybackRepository.clear` has existed since the row did — it posts
     * `scrobble/clear` and deletes the Room row — but nothing ever called it,
     * so a half-watched title someone had abandoned stayed on the home screen
     * with no way to remove it short of finishing it.
     */
    fun removeResumePoint(point: ResumePoint) {
        viewModelScope.launch { graph.playback.clear(point.toTarget()) }
    }

    fun setWatched(
        item: MediaItem,
        season: Int? = null,
        episode: Int? = null,
        watched: Boolean,
    ) {
        viewModelScope.launch {
            val target = ScrobbleTarget(
                item.type,
                item.tmdbId.takeIf { it > 0 },
                item.imdbId,
                season,
                episode,
            )
            val result = if (item.type == MediaType.SHOW && season != null && episode != null) {
                graph.library.setEpisodeWatched(
                    item.tmdbId,
                    item.imdbId,
                    season,
                    episode,
                    watched,
                )
            } else if (item.tmdbId > 0 || item.imdbId != null) {
                graph.library.toggle(
                    LibraryBucket.WATCHED,
                    item.type,
                    item.tmdbId,
                    item.imdbId,
                    add = watched,
                )
            } else {
                return@launch
            }
            if (result.isSuccess && watched) graph.playback.clear(target)
        }
    }

    fun signOut(onDone: () -> Unit) {
        viewModelScope.launch {
            graph.scheduler.onSignedOut()
            graph.auth.signOut()
            onDone()
        }
    }

    private companion object {
        const val SPOTLIGHT_SETTLE_MS = 350L
        /** Long enough that a tap on the way to something else never starts one. */
        const val TRAILER_DWELL_MS = 6_000L
    }

    private fun catalogCacheKey(catalog: AddonCatalog): String =
        "${catalog.addonBase.trimEnd('/')}\u0000${catalog.key}"
}

/** The key `RatingsMapper` files mdblist's IMDb figure under. */
private const val IMDB_RATING_KEY = "imdb"

/**
 * The IMDb floor a hero title has to clear, on `RatingBadge.score`'s 0–100
 * scale. Two numbers because the scales are not comparable: a show is graded
 * on its whole run, so 6.5 is a middling show and a perfectly good film.
 */
private const val MOVIE_IMDB_BAR = 60
private const val SHOW_IMDB_BAR = 70

/** How many titles in a row the hero may reject before showing one anyway. */
private const val SPOTLIGHT_CANDIDATES = 3
private const val SPOTLIGHT_OPENING_TIMEOUT_MS = 4_000L

/**
 * How long a Home refresh stands for a plain return — from a title or the
 * search. Short on purpose: it exists to absorb browsing (open, back, open,
 * back), not to make the rows any less live than they were.
 */
private val DYNAMIC_REFRESH_MIN_INTERVAL_NANOS = java.util.concurrent.TimeUnit.SECONDS.toNanos(60)

private const val LIST_PAGE_RETRY_DELAY_MS = 1_000L
