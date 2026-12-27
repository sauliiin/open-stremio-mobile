package com.mdblisthub.tv.core.data.repository

import com.mdblisthub.tv.core.data.mapper.Languages
import com.mdblisthub.tv.core.data.mapper.OPENSUBTITLES_FILE_SCHEME
import com.mdblisthub.tv.core.data.mapper.SubtitleFileParser
import com.mdblisthub.tv.core.data.mapper.SubtitleMatcher
import com.mdblisthub.tv.core.model.MediaType
import com.mdblisthub.tv.core.model.SubtitleOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/**
 * The addon subtitles kept beside a downloaded title.
 *
 * Only these need keeping: the ones inside the video file arrive with it. Each
 * download has a folder with the files and an index that says which language
 * and release they were picked for.
 */
class OfflineSubtitlesRepository(
    private val root: File,
    private val search: suspend (MediaType, String) -> List<SubtitleOption>,
    private val download: suspend (SubtitleOption) -> ByteArray?,
) {
    @Serializable
    private data class Index(
        val language: String,
        val release: String,
        /** Each [SubtitleOption.url] is a file name inside the download's folder. */
        val options: List<SubtitleOption>,
    )

    /** What was kept for [downloadId], best match first, ready for the player's picker. */
    suspend fun saved(downloadId: String): List<SubtitleOption> = withContext(Dispatchers.IO) {
        val folder = folder(downloadId)
        index(folder)?.options.orEmpty()
            .map { it.copy(url = File(folder, it.url).toURI().toString()) }
    }

    /**
     * Finds and keeps the subtitles for one download. Does nothing when they
     * are already here, so it is safe to call for every download at any time.
     * With no answer from the network nothing is written, and the next call
     * tries again. It also does while all that was found is another language.
     */
    suspend fun ensure(
        downloadId: String,
        type: MediaType,
        stremioId: String,
        release: String,
        language: String,
    ) = withContext(Dispatchers.IO) {
        val folder = folder(downloadId)
        val current = index(folder)?.takeIf { it.language == language && it.release == release }
        if (current?.options?.any { Languages.matches(it.lang, language) } == true) return@withContext

        val found = search(type, stremioId)
        if (found.isEmpty()) return@withContext
        // The fallback already kept is as good as fetching it again.
        if (current != null && found.none { Languages.matches(it.lang, language) }) return@withContext
        val candidates = SubtitleMatcher.bestMatches(found, release, language)

        val files = mutableListOf<Pair<SubtitleOption, ByteArray>>()
        var quotaSpent = false
        for (option in candidates.take(MAX_ATTEMPTS)) {
            if (files.size == MAX_KEPT) break
            // Each of these counts against the account's small daily quota.
            val costsQuota = option.url.startsWith(OPENSUBTITLES_FILE_SCHEME)
            if (costsQuota && quotaSpent) continue
            quotaSpent = quotaSpent || costsQuota
            val bytes = download(option) ?: continue
            val readable = runCatching { !SubtitleFileParser.parse(bytes, option.encoding).isEmpty }
            if (readable.getOrDefault(false)) files += option to bytes
        }
        if (candidates.isNotEmpty() && files.isEmpty()) return@withContext

        folder.deleteRecursively()
        folder.mkdirs()
        val kept = files.mapIndexed { position, (option, bytes) ->
            val name = "$position.sub"
            File(folder, name).writeBytes(bytes)
            option.copy(key = "$KEY_PREFIX${option.key}", url = name)
        }
        // Last, so a folder without it is one that was never finished.
        File(folder, INDEX_FILE).writeText(json.encodeToString(Index.serializer(), Index(language, release, kept)))
    }

    suspend fun remove(downloadId: String) {
        withContext(Dispatchers.IO) { folder(downloadId).deleteRecursively() }
    }

    private fun folder(downloadId: String) = File(root, downloadId.replace(':', '_'))

    private fun index(folder: File): Index? = runCatching {
        json.decodeFromString(Index.serializer(), File(folder, INDEX_FILE).readText())
    }.getOrNull()

    companion object {
        /** Marks a kept option's key, so its online twin can be told apart from it. */
        const val KEY_PREFIX = "offline#"
        private const val INDEX_FILE = "index.json"
        private const val MAX_KEPT = 5
        private const val MAX_ATTEMPTS = 10
        private val json = Json { ignoreUnknownKeys = true }
    }
}
