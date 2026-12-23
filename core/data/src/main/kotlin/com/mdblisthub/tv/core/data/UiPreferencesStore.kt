package com.mdblisthub.tv.core.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.mdblisthub.tv.core.model.HubThemeVariant
import com.mdblisthub.tv.core.model.LibraryProvider
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking

private val Context.uiPreferencesDataStore: DataStore<Preferences> by preferencesDataStore(name = "ui-preferences")

/**
 * How the box is set up, as opposed to who is signed in on it.
 *
 * Deliberately its own DataStore rather than more keys in [SessionStore]:
 * signing out calls `SessionStore.clear()`, and nobody expects signing out to
 * reset their theme — or, since [libraryProvider] moved in here, to silently
 * put their library back on a provider they had switched away from. Keeping
 * the two files apart is what makes that guarantee structural instead of a
 * rule someone has to remember when editing `clear()`.
 */
class UiPreferencesStore(context: Context) {

    private val store = context.applicationContext.uiPreferencesDataStore

    /**
     * A one-key mirror of the theme, kept only so the cold start can read it
     * without blocking.
     *
     * The palette is global state that the very first composition reads, so it
     * has to be known before the first frame — but resolving it from DataStore
     * meant `runBlocking` on the main thread during `Application.onCreate`:
     * file I/O plus protobuf parsing at the most latency-sensitive moment of
     * the whole lifecycle. `SharedPreferences` is the one storage API on
     * Android designed to be read synchronously, and its backing file is
     * loaded on a background thread the moment it is opened.
     *
     * DataStore stays the source of truth — this is written alongside it and
     * only ever read at startup, so the two cannot meaningfully diverge.
     */
    private val startupMirror =
        context.applicationContext.getSharedPreferences(STARTUP_MIRROR, Context.MODE_PRIVATE)

    /**
     * An unreadable or unrecognised value resolves to [HubThemeVariant.NORMAL]
     * rather than throwing — a preference is never worth failing a start over,
     * and a renamed enum constant would otherwise do exactly that.
     */
    val theme: Flow<HubThemeVariant> = store.data.map { prefs ->
        prefs[KEY_THEME]
            ?.let(::parseTheme)
            ?: HubThemeVariant.NORMAL
    }

    suspend fun currentTheme(): HubThemeVariant = theme.first()

    /**
     * The persisted palette, readable synchronously — what
     * `Application.onCreate` uses so the first frame is painted in the right
     * theme without a blocking read. Same tolerance for a bad value as
     * [theme]: a preference is never worth failing a start over.
     */
    fun startupTheme(): HubThemeVariant =
        startupMirror.getString(KEY_THEME.name, null)
            ?.let(::parseTheme)
            ?: HubThemeVariant.NORMAL

    suspend fun saveTheme(variant: HubThemeVariant) {
        // `apply`, not `commit`: nothing this launch depends on it having
        // landed, and the next cold start is far away.
        startupMirror.edit().putString(KEY_THEME.name, variant.name).apply()
        store.edit { it[KEY_THEME] = variant.name }
    }

    val setupCompleted: Flow<Boolean> = store.data.map { prefs ->
        prefs[KEY_SETUP_COMPLETED] ?: (KEY_THEME in prefs)
    }

    suspend fun saveSetupCompleted(completed: Boolean) {
        store.edit { it[KEY_SETUP_COMPLETED] = completed }
    }

    val autotrailer: Flow<Boolean> = store.data.map { it[KEY_AUTOTRAILER] ?: false }

    suspend fun saveAutotrailer(enabled: Boolean) {
        store.edit { it[KEY_AUTOTRAILER] = enabled }
    }

    /**
     * Off by default, unlike the TV build's own intro: this is a feature
     * being introduced to an app people already have installed, not
     * something a fresh setup opts into. Turning it on is a choice a viewer
     * makes in Settings, not a video sprung on the next cold start.
     *
     * Mirrored to [startupMirror] for the same reason as [amoledMode]: the
     * very first frame has to know whether to show the video, and resolving
     * that from DataStore would mean either blocking on `runBlocking` or
     * letting Home flash on screen for a frame before the intro appears.
     */
    val introEnabled: Flow<Boolean> = store.data.map { it[KEY_INTRO_ENABLED] ?: false }
    fun startupIntroEnabled(): Boolean = startupMirror.getBoolean(KEY_INTRO_ENABLED.name, false)

    suspend fun saveIntroEnabled(enabled: Boolean) {
        startupMirror.edit().putBoolean(KEY_INTRO_ENABLED.name, enabled).apply()
        store.edit { it[KEY_INTRO_ENABLED] = enabled }
    }

    val amoledMode: Flow<Boolean> = store.data.map { it[KEY_AMOLED_MODE] ?: false }
    fun startupAmoledMode(): Boolean = startupMirror.getBoolean(KEY_AMOLED_MODE.name, false)
    suspend fun saveAmoledMode(enabled: Boolean) {
        startupMirror.edit().putBoolean(KEY_AMOLED_MODE.name, enabled).apply()
        store.edit { it[KEY_AMOLED_MODE] = enabled }
    }

    val alwaysDecodeDtsHd: Flow<Boolean> = store.data.map { prefs ->
        prefs[KEY_ALWAYS_DECODE_DTS_HD] ?: false
    }

    suspend fun saveAlwaysDecodeDtsHd(enabled: Boolean) {
        store.edit { it[KEY_ALWAYS_DECODE_DTS_HD] = enabled }
    }

    val skipSegmentsEnabled: Flow<Boolean> = store.data.map { prefs ->
        prefs[KEY_SKIP_SEGMENTS_ENABLED] ?: true
    }
    suspend fun saveSkipSegmentsEnabled(enabled: Boolean) {
        store.edit { it[KEY_SKIP_SEGMENTS_ENABLED] = enabled }
    }

    /**
     * The interface language before [language] has emitted.
     *
     * Versions up to 1.1.26 never mirrored it, so the first launch after an
     * update finds nothing here. Answering "en" then would open a Portuguese
     * app in English and, on every launch since nothing else fills the mirror,
     * throw the cached titles away as if the language had just been changed.
     * That one launch reads DataStore instead, and leaves the answer behind.
     */
    fun startupLanguage(): String =
        startupMirror.getString(KEY_LANGUAGE.name, null)
            ?: runBlocking { language.first() }.also { stored ->
                startupMirror.edit().putString(KEY_LANGUAGE.name, stored).apply()
            }

    val language: Flow<String> = store.data.map { prefs ->
        prefs[KEY_LANGUAGE] ?: "en" // Default language
    }
    suspend fun saveLanguage(lang: String) {
        store.edit { it[KEY_LANGUAGE] = lang }
        startupMirror.edit().putString(KEY_LANGUAGE.name, lang).apply()
    }

    val subtitleAutoDownload: Flow<Boolean> = store.data.map { prefs ->
        prefs[KEY_SUBTITLE_AUTO_DOWNLOAD] ?: true
    }
    suspend fun saveSubtitleAutoDownload(enabled: Boolean) {
        store.edit { it[KEY_SUBTITLE_AUTO_DOWNLOAD] = enabled }
    }

    val subtitleLanguage: Flow<String> = store.data.map { prefs ->
        prefs[KEY_SUBTITLE_LANGUAGE] ?: "pt"
    }
    suspend fun saveSubtitleLanguage(lang: String) {
        store.edit { it[KEY_SUBTITLE_LANGUAGE] = lang }
    }

    val subtitleColor: Flow<String> = store.data.map { prefs ->
        prefs[KEY_SUBTITLE_COLOR] ?: "white"
    }
    suspend fun saveSubtitleColor(color: String) {
        store.edit { it[KEY_SUBTITLE_COLOR] = color }
    }

    val subtitleTextOpacity: Flow<Int> = store.data.map {
        (it[KEY_SUBTITLE_TEXT_OPACITY] ?: 100).coerceIn(0, 100)
    }
    suspend fun saveSubtitleTextOpacity(opacity: Int) {
        store.edit { it[KEY_SUBTITLE_TEXT_OPACITY] = opacity.coerceIn(0, 100) }
    }

    val subtitleBackgroundEnabled: Flow<Boolean> = store.data.map {
        it[KEY_SUBTITLE_BACKGROUND_ENABLED] ?: false
    }
    suspend fun saveSubtitleBackgroundEnabled(enabled: Boolean) {
        store.edit { it[KEY_SUBTITLE_BACKGROUND_ENABLED] = enabled }
    }

    val subtitleBackgroundOpacity: Flow<Int> = store.data.map {
        (it[KEY_SUBTITLE_BACKGROUND_OPACITY] ?: 40).coerceIn(0, 100)
    }
    suspend fun saveSubtitleBackgroundOpacity(opacity: Int) {
        store.edit { it[KEY_SUBTITLE_BACKGROUND_OPACITY] = opacity.coerceIn(0, 100) }
    }

    val audioLanguage: Flow<String> = store.data.map { prefs ->
        prefs[KEY_AUDIO_LANGUAGE] ?: "en"
    }
    suspend fun saveAudioLanguage(lang: String) {
        store.edit { it[KEY_AUDIO_LANGUAGE] = lang }
    }

    /**
     * Whether an episode should hand playback to the following episode once
     * its credits are reached. Opt-in so an existing installation never
     * starts navigating away from the credits without the viewer asking for
     * it first.
     */
    val autoPlayNextEpisode: Flow<Boolean> = store.data.map { prefs ->
        prefs[KEY_AUTO_PLAY_NEXT_EPISODE] ?: false
    }
    suspend fun saveAutoPlayNextEpisode(enabled: Boolean) {
        store.edit { it[KEY_AUTO_PLAY_NEXT_EPISODE] = enabled }
    }

    /**
     * Whether an unwatched episode's still is blurred on the detail screen, so
     * what is left to watch stands apart from what is already seen. Off by
     * default: `WatchedBadge` already marks watched episodes card by card,
     * and this is an opt-in for viewers who want that told at a glance across
     * a whole season grid instead.
     *
     * On API 31+ a Gaussian blur is used; older devices fall back to reduced
     * opacity for the same visual signal at no extra cost.
     */
    val dimUnwatchedEpisodes: Flow<Boolean> = store.data.map { prefs ->
        prefs[KEY_DIM_UNWATCHED_EPISODES] ?: false
    }
    suspend fun saveDimUnwatchedEpisodes(enabled: Boolean) {
        store.edit { it[KEY_DIM_UNWATCHED_EPISODES] = enabled }
    }

    /**
     * Who answers for watchlist, collection, watched, up next and continue
     * watching. mdblist unless the user deliberately switched, and mdblist
     * again if the stored value is one this build no longer recognises — a
     * preference is never worth failing a read over, same as [theme].
     */
    val libraryProvider: Flow<LibraryProvider> = store.data.map { prefs ->
        prefs[KEY_LIBRARY_PROVIDER]
            ?.let { name -> runCatching { LibraryProvider.valueOf(name) }.getOrNull() }
            ?: LibraryProvider.MDBLIST
    }

    suspend fun currentLibraryProvider(): LibraryProvider = libraryProvider.first()

    suspend fun saveLibraryProvider(provider: LibraryProvider) {
        store.edit { it[KEY_LIBRARY_PROVIDER] = provider.name }
    }

    private companion object {
        fun parseTheme(name: String): HubThemeVariant? = when (name) {
            // Migrate preferences written by the short-lived autotrailer
            // variants back to their identical static themes.
            "CYBERFLIX" -> HubThemeVariant.NETFLIXY
            "OPTIMUS_PRIME" -> HubThemeVariant.PRIMEFLY
            else -> runCatching { HubThemeVariant.valueOf(name) }.getOrNull()
        }

        const val STARTUP_MIRROR = "ui-preferences-startup"
        val KEY_THEME = stringPreferencesKey("theme")
        val KEY_SETUP_COMPLETED = booleanPreferencesKey("setup_completed")
        val KEY_AUTOTRAILER = booleanPreferencesKey("autotrailer")
        val KEY_AMOLED_MODE = booleanPreferencesKey("amoled_mode")
        val KEY_INTRO_ENABLED = booleanPreferencesKey("intro_enabled")
        val KEY_LIBRARY_PROVIDER = stringPreferencesKey("library_provider")
        val KEY_ALWAYS_DECODE_DTS_HD = booleanPreferencesKey("always_decode_dts_hd")
        val KEY_SKIP_SEGMENTS_ENABLED = booleanPreferencesKey("skip_segments_enabled")
        val KEY_LANGUAGE = stringPreferencesKey("language")
        val KEY_SUBTITLE_AUTO_DOWNLOAD = booleanPreferencesKey("subtitle_auto_download")
        val KEY_SUBTITLE_LANGUAGE = stringPreferencesKey("subtitle_language")
        val KEY_SUBTITLE_COLOR = stringPreferencesKey("subtitle_color")
        val KEY_SUBTITLE_TEXT_OPACITY = intPreferencesKey("subtitle_text_opacity")
        val KEY_SUBTITLE_BACKGROUND_ENABLED = booleanPreferencesKey("subtitle_background_enabled")
        val KEY_SUBTITLE_BACKGROUND_OPACITY = intPreferencesKey("subtitle_background_opacity")
        val KEY_AUDIO_LANGUAGE = stringPreferencesKey("audio_language")
        val KEY_AUTO_PLAY_NEXT_EPISODE = booleanPreferencesKey("auto_play_next_episode")
        val KEY_DIM_UNWATCHED_EPISODES = booleanPreferencesKey("dim_unwatched_episodes")
    }
}
