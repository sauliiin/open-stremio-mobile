package com.mdblisthub.tv

import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.FrameMetrics
import android.view.Window
import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.core.view.WindowCompat
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mdblisthub.tv.core.ui.theme.HubTheme
import com.mdblisthub.tv.player.MediaCache
import com.mdblisthub.tv.navigation.HubNavHost
import com.mdblisthub.tv.ui.intro.IntroScreen
import com.mdblisthub.tv.update.AppUpdateManager
import com.mdblisthub.tv.update.AppUpdateOverlay
import com.mdblisthub.tv.ui.player.PlaybackCompletionNotifier
import com.mdblisthub.tv.ui.player.PipHost
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

/**
 * The single activity.
 *
 * A television app has no window management to speak of and one back stack, so
 * the whole interface is one activity and a Compose graph — which also means
 * the player never has to hand state across an activity boundary.
 */
class MainActivity : ComponentActivity(), PipHost {

    private lateinit var appUpdateManager: AppUpdateManager

    private val _inPipMode = MutableStateFlow(false)
    override val inPipMode: StateFlow<Boolean> = _inPipMode.asStateFlow()

    /**
     * Only the player sets this, and only while it is on screen — see
     * [PipHost.onLeaveHint]. Leaving any other screen must keep behaving the
     * way it always has.
     */
    override var onLeaveHint: (() -> Boolean)? = null
    private val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { }

    private var sampledFrames = 0
    private var slowFrames = 0

    /** Eases off artwork warming while the screen is dropping frames. */
    private val artworkFrameListener = Window.OnFrameMetricsAvailableListener { _, frame, _ ->
        val duration = frame.getMetric(FrameMetrics.TOTAL_DURATION)
        if (duration > 0) {
            sampledFrames++
            if (duration > SLOW_FRAME_NANOS) slowFrames++
            if (sampledFrames >= FRAME_SAMPLE) {
                if (slowFrames >= SLOW_FRAMES_PER_SAMPLE) {
                    (application as HubApplication).artworkBudget.reduceWarmup()
                }
                sampledFrames = 0
                slowFrames = 0
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Every OmniStream palette is dark. The automatic edge-to-edge style
        // follows the device theme instead, which produced black status-bar
        // icons whenever a light-system device opened this dark app.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        window.addOnFrameMetricsAvailableListener(artworkFrameListener, Handler(Looper.getMainLooper()))
        hideStatusBar()
        PlaybackCompletionNotifier.createChannel(this)
        requestNotificationPermissionOnce()

        val graph = (application as HubApplication).graph
        appUpdateManager = AppUpdateManager(this, GITHUB_REPOSITORY)

        setContent {
            var introVisible by rememberSaveable {
                mutableStateOf(graph.uiPreferences.startupIntroEnabled())
            }

            LaunchedEffect(introVisible) {
                if (introVisible) return@LaunchedEffect
                // Neither belongs on the critical path: the cache touches the
                // storage quota and SQLite, and the update check reads GitHub.
                delay(STARTUP_SETTLE_MS)
                withContext(Dispatchers.IO) { MediaCache.warm(this@MainActivity) }
                appUpdateManager.checkForUpdate()
            }

            // Read the host configuration before replacing LocalConfiguration
            // with the locale-aware one below. The Activity handles rotation
            // itself, so keying the wrapped context only on language froze its
            // original portrait dimensions forever. Rebuilding it whenever
            // Android publishes a new configuration keeps landscape-specific
            // sizing and line limits in sync after the phone rotates.
            val systemConfiguration = LocalConfiguration.current
            val language by graph.uiPreferences.language
                .collectAsStateWithLifecycle(initialValue = graph.uiPreferences.startupLanguage())

            val activity = this
            val localeContext = remember(language, systemConfiguration) {
                val locale = Locale.forLanguageTag(language)
                val configuration = Configuration(systemConfiguration).apply {
                    setLocale(locale)
                }
                activity.createConfigurationContext(configuration)
            }

            // `Locale.setDefault` is a process-wide write and belongs nowhere
            // near a composable body: composition can run more than once for a
            // single state change, and can be discarded entirely. An effect
            // keyed on the language runs it exactly once per real change. The
            // configuration is a key too: on a rotation Android puts the
            // phone's own locale back as the process default.
            LaunchedEffect(language, systemConfiguration) {
                Locale.setDefault(Locale.forLanguageTag(language))
            }

            CompositionLocalProvider(
                LocalContext provides localeContext,
                LocalConfiguration provides localeContext.resources.configuration,
                // The locale-wrapped context above is a bare `ContextImpl` —
                // not an `Activity`, and not even a `ContextWrapper`, so
                // nothing downstream can walk back to the Activity through it.
                // That silently broke Google sign-in, which needs a real
                // Activity to launch the credential picker. Publishing the
                // Activity separately is what keeps both facts available:
                // strings come from the locale context, windows from here.
                LocalHostActivity provides activity,
            ) {
                HubTheme {
                    Box {
                        HubNavHost(graph = graph)
                        AppUpdateOverlay(manager = appUpdateManager)
                        if (introVisible) {
                            IntroScreen(onFinished = { introVisible = false })
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (::appUpdateManager.isInitialized) appUpdateManager.onHostResumed()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideStatusBar()
    }

    /**
     * The last moment before the home or recents gesture completes.
     *
     * Android 12 and later enter the floating window on their own from the
     * params the player keeps current, and never call this. Below that there
     * is no such consent to give, and this callback is the only notice the
     * system offers — so the mode has to be entered from inside it, while the
     * activity is still foreground enough to be allowed to.
     */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        onLeaveHint?.invoke()
    }

    /**
     * Entering or leaving the floating window.
     *
     * Not a recreation — the manifest's `configChanges` see to that — so this
     * is purely news for the composition: at a couple of hundred dp there is
     * room for the picture and nothing the app draws on top of it.
     */
    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration,
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        _inPipMode.value = isInPictureInPictureMode
    }

    override fun onDestroy() {
        window.removeOnFrameMetricsAvailableListener(artworkFrameListener)
        if (::appUpdateManager.isInitialized) appUpdateManager.close()
        super.onDestroy()
    }

    private fun hideStatusBar() {
        WindowCompat.getInsetsController(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.statusBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun requestNotificationPermissionOnce() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        ) return

        val preferences = getSharedPreferences(NOTIFICATION_PREFERENCES, MODE_PRIVATE)
        if (preferences.getBoolean(NOTIFICATION_PERMISSION_REQUESTED, false)) return
        preferences.edit().putBoolean(NOTIFICATION_PERMISSION_REQUESTED, true).apply()
        notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private companion object {
        const val SLOW_FRAME_NANOS = 50_000_000L
        const val FRAME_SAMPLE = 60
        const val SLOW_FRAMES_PER_SAMPLE = 9
        const val STARTUP_SETTLE_MS = 1_500L
        const val GITHUB_REPOSITORY = "sauliiin/open-stremio-mobile"
        const val NOTIFICATION_PREFERENCES = "playback_notifications"
        const val NOTIFICATION_PERMISSION_REQUESTED = "permission_requested"
    }
}
