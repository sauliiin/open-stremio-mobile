package com.mdblisthub.tv.navigation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.automirrored.filled.LibraryBooks
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.mdblisthub.tv.R
import com.mdblisthub.tv.core.data.DataGraph
import com.mdblisthub.tv.core.model.CardArtwork
import com.mdblisthub.tv.core.model.MediaItem
import com.mdblisthub.tv.core.model.MediaType
import com.mdblisthub.tv.core.model.ResumePoint
import com.mdblisthub.tv.core.ui.component.CardArtworkLoader
import com.mdblisthub.tv.core.ui.component.LoadingScreen
import com.mdblisthub.tv.core.ui.component.LocalCardArtworkLoader
import com.mdblisthub.tv.core.ui.component.BottomNavBar
import com.mdblisthub.tv.core.ui.component.PosterActionOverlay
import com.mdblisthub.tv.core.ui.component.RailItem
import com.mdblisthub.tv.core.ui.component.rememberHubNavBarScrollState
import com.mdblisthub.tv.ui.addons.AddonsScreen
import com.mdblisthub.tv.ui.detail.DetailScreen
import com.mdblisthub.tv.ui.home.HomeScreen
import com.mdblisthub.tv.ui.login.LoginScreen
import com.mdblisthub.tv.ui.offline.OfflineScreen
import com.mdblisthub.tv.ui.player.PlayerScreen
import com.mdblisthub.tv.ui.search.SearchScreen
import com.mdblisthub.tv.ui.settings.SettingsScreen
import com.mdblisthub.tv.ui.welcome.WelcomeScreen
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import java.util.concurrent.atomic.AtomicInteger

object Routes {
    const val LOGIN = "login"
    const val WELCOME = "welcome"
    const val HOME = "home"
    const val SEARCH = "search"
    const val LISTS = "lists"
    const val ADDONS = "addons"
    const val OFFLINE = "offline"
    const val SETTINGS = "settings"
    const val DETAIL = "detail/{type}/{tmdbId}"
    const val PLAYER = "player/{type}/{tmdbId}?season={season}&episode={episode}&select={select}&offline={offline}&restart={restart}"

    fun detail(type: MediaType, tmdbId: Int) = "detail/${type.mdblist}/$tmdbId"

    fun player(
        type: MediaType,
        tmdbId: Int,
        season: Int? = null,
        episode: Int? = null,
        select: Boolean = false,
        offline: Boolean = false,
        restart: Boolean = false,
    ) = "player/${type.mdblist}/$tmdbId?season=${season ?: -1}&episode=${episode ?: -1}" +
        "&select=$select&offline=$offline&restart=$restart"

    /** Resume the exact movie or episode and let the viewer choose its source first. */
    fun resume(point: ResumePoint) = player(
        type = point.type,
        tmdbId = point.tmdbId ?: 0,
        season = point.season,
        episode = point.episode,
        select = true,
    )
}

@Composable
fun HubNavHost(graph: DataGraph) {
    val navController = rememberNavController()
    var detailSeed by remember { mutableStateOf<MediaItem?>(null) }

    /**
     * Where the graph starts — decided **once**, from a snapshot, and never
     * recomputed.
     *
     * This used to read `graph.auth.signedIn` as live Compose state and derive
     * the start destination from it, which looks reasonable and is in fact the
     * bug that made a first sign-in end on a black screen with no menu.
     *
     * `NavHost` keys its `NavGraph` on `startDestination` via `remember`, and
     * hands each rebuilt graph to `NavController.setGraph`, which drops the
     * entire back stack and re-seeds it from the new start. So the instant a
     * login landed, one state change fired two things at once: `LoginScreen`'s
     * `onSignedIn` running `navigate(HOME) { popUpTo(LOGIN) }`, and a graph
     * swap caused by that same `signedIn` flipping. The swap tore down the
     * entry the navigate had just pushed, and nothing was left to draw. Sign-out
     * raced identically in reverse.
     *
     * Read once here, after `restore()` has settled, the value the graph is
     * built from can no longer change underneath it. Every later transition is
     * an explicit `navigate` — which is the only thing that should ever move
     * the back stack.
     */
    var startDestination by remember { mutableStateOf<String?>(null) }

    // A stored key is re-checked before anything routes, so every screen
    // downstream can assume the session is real.
    LaunchedEffect(Unit) {
        graph.auth.restore()
        graph.listPreferencesSync.restore()
        graph.firebaseSync.restore()
        graph.scheduler.syncNow()
        startDestination = if (graph.auth.signedIn.first()) {
            if (graph.uiPreferences.setupCompleted.first()) Routes.HOME else Routes.WELCOME
        } else Routes.LOGIN
    }

    val start = startDestination
    if (start == null) {
        LoadingScreen(message = stringResource(R.string.loading_opening))
        return
    }

    val artworkScope = rememberCoroutineScope()
    val localeGeneration by graph.media.localeGeneration.collectAsStateWithLifecycle()
    val artworkStates = remember(localeGeneration) { mutableMapOf<String, MutableState<CardArtwork?>>() }
    val artworkStateFor: (String) -> MutableState<CardArtwork?> = remember(localeGeneration) {
        { key -> artworkStates.getOrPut(key) { mutableStateOf(null) } }
    }
    val artworkPermits = remember { Semaphore(8) }
    val artworkLocks = remember(localeGeneration) { Array(128) { Mutex() } }
    val artworkLoader = remember(graph, artworkStateFor, artworkLocks) {
        CardArtworkLoader(
            artworkFor = { item -> artworkStateFor(item.key).value },
            request = { item ->
                val state = artworkStateFor(item.key)
                val lock = artworkLocks[item.key.hashCode().and(Int.MAX_VALUE) % artworkLocks.size]
                lock.withLock {
                    if (state.value == null) {
                        state.value = artworkPermits.withPermit { graph.media.resolveCardArtwork(item) }
                    }
                }
            },
        )
    }

    /**
     * Counts the trips after which Home's rows may really have changed.
     *
     * A title, the search, the downloads and the tabs of Home itself are
     * browsing: coming back from them reuses the last refresh. Anywhere else can change the
     * account — the player, Settings, Addons, sign-in — and so can the app
     * having been in the background, where anything at all may have happened
     * on another device. See `HomeViewModel.refreshDynamicRows`.
     */
    val tripsAway = remember { AtomicInteger(0) }
    LaunchedEffect(navController) {
        navController.currentBackStackEntryFlow.collect { entry ->
            when (entry.destination.route) {
                Routes.HOME, Routes.LISTS, Routes.DETAIL, Routes.SEARCH, Routes.OFFLINE -> Unit
                else -> tripsAway.incrementAndGet()
            }
        }
    }
    val activityLifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(activityLifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) tripsAway.incrementAndGet()
        }
        activityLifecycle.addObserver(observer)
        onDispose { activityLifecycle.removeObserver(observer) }
    }

    CompositionLocalProvider(LocalCardArtworkLoader provides artworkLoader) {
        val openTitle: (MediaItem) -> Unit = { item ->
            // Retaining the clicked card lets the destination paint its
            // backdrop immediately, while the heavier detail record catches
            // up from Room/network.
            detailSeed = item.copy(
                backdropUrl = item.backdropUrl ?: artworkStateFor(item.key).value?.backdropUrl,
            )
            navController.navigate(Routes.detail(item.type, item.tmdbId))
        }
        val playItem: (MediaItem, Int?, Int?) -> Unit = { item, season, episode ->
            if (item.type == MediaType.SHOW && season == null) {
                openTitle(item)
            } else {
                navController.navigate(Routes.player(item.type, item.tmdbId, season, episode))
            }
        }
        val chooseItemSource: (MediaItem, Int?, Int?) -> Unit = { item, season, episode ->
            if (item.type == MediaType.SHOW && (season == null || episode == null)) {
                openTitle(item)
            } else {
                navController.navigate(
                    Routes.player(item.type, item.tmdbId, season, episode, select = true),
                )
            }
        }
        val currentEntry by navController.currentBackStackEntryAsState()
        val currentRoute = currentEntry?.destination?.route
        val rootRoutes = remember {
            setOf(Routes.HOME, Routes.SEARCH, Routes.LISTS, Routes.SETTINGS)
        }
        val showRootNavigation = currentRoute in rootRoutes
        val navBarState = rememberHubNavBarScrollState()
        val navBarHazeState = rememberHazeState()
        val rootItems = listOf(
            RailItem(Routes.HOME, stringResource(R.string.menu_home), Icons.Default.Home),
            RailItem(Routes.SEARCH, stringResource(R.string.menu_search), Icons.Default.Search),
            RailItem(Routes.LISTS, stringResource(R.string.menu_lists), Icons.AutoMirrored.Filled.LibraryBooks),
            RailItem(Routes.SETTINGS, stringResource(R.string.menu_settings), Icons.Default.Settings),
        )

        LaunchedEffect(currentRoute) {
            if (showRootNavigation) navBarState.expand()
        }

        fun navigateRoot(route: String) {
            if (currentRoute == route) return
            navController.navigate(route) {
                popUpTo(Routes.HOME) { saveState = true }
                launchSingleTop = true
                restoreState = true
            }
        }

        Box(Modifier.fillMaxSize()) {
        NavHost(
            navController = navController,
            startDestination = start,
            modifier = Modifier
                .fillMaxSize()
                .then(if (showRootNavigation) Modifier.hazeSource(navBarHazeState) else Modifier)
                .then(if (showRootNavigation) Modifier.nestedScroll(navBarState.nestedScrollConnection) else Modifier),
        ) {
        composable(Routes.LOGIN) {
            LoginScreen(
                graph = graph,
                onSignedIn = {
                    artworkScope.launch {
                        val target = if (graph.uiPreferences.setupCompleted.first()) Routes.HOME else Routes.WELCOME
                        navController.navigate(target) {
                            popUpTo(Routes.LOGIN) { inclusive = true }
                        }
                    }
                },
            )
        }

        composable(Routes.WELCOME) {
            WelcomeScreen(graph = graph) {
                navController.navigate(Routes.HOME) {
                    popUpTo(Routes.WELCOME) { inclusive = true }
                }
            }
        }

        composable(Routes.HOME) {
            HomeScreen(
                graph = graph,
                onOpenTitle = openTitle,
                onOpenAddons = { navController.navigate(Routes.ADDONS) },
                onOpenOffline = { navController.navigate(Routes.OFFLINE) { launchSingleTop = true } },
                onResume = { point ->
                    navController.navigate(Routes.resume(point))
                },
                onPlay = playItem,
                onChooseSource = chooseItemSource,
                tripsAway = tripsAway::get,
            )
        }

        composable(Routes.LISTS) {
            HomeScreen(
                graph = graph,
                onOpenTitle = openTitle,
                onOpenAddons = { navController.navigate(Routes.ADDONS) },
                onOpenOffline = { navController.navigate(Routes.OFFLINE) { launchSingleTop = true } },
                onResume = { point -> navController.navigate(Routes.resume(point)) },
                onPlay = playItem,
                onChooseSource = chooseItemSource,
                initialEditMode = true,
                tripsAway = tripsAway::get,
            )
        }

        composable(Routes.ADDONS) {
            AddonsScreen(graph = graph, onBack = { navController.popBackStack() })
        }

        composable(Routes.OFFLINE) {
            OfflineScreen(
                graph = graph,
                onBack = { navController.popBackStack() },
                onPlay = { playItem(it, null, null) },
                onOpenTitle = openTitle,
            )
        }

        composable(Routes.SETTINGS) {
            SettingsScreen(
                graph = graph,
                onBack = { navController.popBackStack() },
                onSignOut = {
                    navController.navigate(Routes.LOGIN) {
                        popUpTo(Routes.HOME) { inclusive = true }
                    }
                },
            )
        }

        composable(Routes.SEARCH) {
            SearchScreen(
                graph = graph,
                onOpenTitle = openTitle,
                onPlay = { item ->
                    if (item.type == MediaType.SHOW) openTitle(item)
                    else navController.navigate(Routes.player(item.type, item.tmdbId))
                },
                onChooseSource = { item ->
                    if (item.type == MediaType.SHOW) openTitle(item)
                    else navController.navigate(Routes.player(item.type, item.tmdbId, select = true))
                },
            )
        }

        composable(
            route = Routes.DETAIL,
            arguments = listOf(
                navArgument("type") { type = NavType.StringType },
                navArgument("tmdbId") { type = NavType.IntType },
            ),
        ) { entry ->
            val type = MediaType.parse(entry.arguments?.getString("type"))
            val tmdbId = entry.arguments?.getInt("tmdbId") ?: 0

            DetailScreen(
                graph = graph,
                type = type,
                tmdbId = tmdbId,
                initialBackdropUrl = detailSeed
                    ?.takeIf { it.type == type && it.tmdbId == tmdbId }
                    ?.backdropUrl,
                onBack = { navController.popBackStack() },
                onPlay = { season, episode ->
                    navController.navigate(Routes.player(type, tmdbId, season, episode))
                },
                onSelectSource = { season, episode ->
                    navController.navigate(Routes.player(type, tmdbId, season, episode, select = true))
                },
                onPlayFromBeginning = { season, episode ->
                    navController.navigate(
                        Routes.player(type, tmdbId, season, episode, restart = true),
                    )
                },
                onOffline = { season, episode ->
                    navController.navigate(
                        Routes.player(type, tmdbId, season, episode, offline = true),
                    )
                },
                onOpenTitle = openTitle,
                onPlayItem = { item ->
                    if (item.type == MediaType.SHOW) openTitle(item)
                    else navController.navigate(Routes.player(item.type, item.tmdbId))
                },
                onChooseSourceForItem = { item ->
                    if (item.type == MediaType.SHOW) openTitle(item)
                    else navController.navigate(Routes.player(item.type, item.tmdbId, select = true))
                },
            )
        }

        composable(
            route = Routes.PLAYER,
            arguments = listOf(
                navArgument("type") { type = NavType.StringType },
                navArgument("tmdbId") { type = NavType.IntType },
                navArgument("season") { type = NavType.IntType; defaultValue = -1 },
                navArgument("episode") { type = NavType.IntType; defaultValue = -1 },
                navArgument("select") { type = NavType.BoolType; defaultValue = false },
                navArgument("offline") { type = NavType.BoolType; defaultValue = false },
                navArgument("restart") { type = NavType.BoolType; defaultValue = false },
            ),
        ) { entry ->
            val args = entry.arguments
            val playerType = MediaType.parse(args?.getString("type"))
            val playerTmdbId = args?.getInt("tmdbId") ?: 0
            PlayerScreen(
                graph = graph,
                type = playerType,
                tmdbId = playerTmdbId,
                season = args?.getInt("season")?.takeIf { it > 0 },
                episode = args?.getInt("episode")?.takeIf { it > 0 },
                manualSelect = args?.getBoolean("select") ?: false,
                downloadOffline = args?.getBoolean("offline") ?: false,
                startFromBeginning = args?.getBoolean("restart") ?: false,
                onBack = { navController.popBackStack() },
                onOpenAddons = { navController.navigate(Routes.ADDONS) },
                onPlayNextEpisode = { nextSeason, nextEpisode ->
                    navController.navigate(
                        Routes.player(playerType, playerTmdbId, nextSeason, nextEpisode),
                    ) {
                        // Replace this playback rather than stacking it. The
                        // old entry is destroyed immediately, which releases
                        // its controller before the next source starts.
                        popUpTo(entry.destination.id) { inclusive = true }
                        launchSingleTop = true
                    }
                },
            )
        }
        }
        if (showRootNavigation) {
            BottomNavBar(
                items = rootItems,
                selectedKey = currentRoute.orEmpty(),
                onSelect = { navigateRoot(it.key) },
                scrollState = navBarState,
                hazeState = navBarHazeState,
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }
        PosterActionOverlay()
        }
    }
}
