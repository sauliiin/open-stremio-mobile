package com.mdblisthub.tv.ui.offline

import com.mdblisthub.tv.core.data.DataGraph
import com.mdblisthub.tv.core.model.ScrobbleTarget
import com.mdblisthub.tv.player.OfflineDownloads
import com.mdblisthub.tv.player.OfflineMetadata
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * Keeps a subtitle in the preferred language beside every download, for as
 * long as the download is there.
 *
 * Driven by the download list rather than by the tap that starts one, so it
 * also covers what was downloaded before subtitles were kept, a search that
 * failed last time, and a change of language in the settings.
 */
internal suspend fun keepOfflineSubtitles(graph: DataGraph) {
    var known = emptySet<String>()
    combine(OfflineDownloads.observeRequested(), graph.uiPreferences.subtitleLanguage, ::Pair)
        .distinctUntilChanged()
        .collect { (downloads, language) ->
            val ids = downloads.mapTo(mutableSetOf()) { it.id }
            (known - ids).forEach { graph.offlineSubtitles.remove(it) }
            known = ids
            downloads.forEach { download ->
                val stremioId = stremioId(graph, download) ?: return@forEach
                runCatching {
                    graph.offlineSubtitles.ensure(
                        downloadId = download.id,
                        type = download.type,
                        stremioId = stremioId,
                        release = listOfNotNull(download.stream.title, download.stream.filename).joinToString(" "),
                        language = language,
                    )
                }
            }
        }
}

private suspend fun stremioId(graph: DataGraph, download: OfflineMetadata): String? {
    suspend fun stored() = graph.media.cachedCard(download.type, download.tmdbId)?.imdbId?.takeIf { it.isNotBlank() }
        ?: graph.media.cachedDetail(download.type, download.tmdbId)?.imdbId?.takeIf { it.isNotBlank() }

    val imdbId = stored() ?: run {
        graph.media.ensureCompleteDetail(download.type, download.tmdbId)
        stored()
    }
    return ScrobbleTarget(download.type, download.tmdbId, imdbId, download.season, download.episode).stremioId()
}
