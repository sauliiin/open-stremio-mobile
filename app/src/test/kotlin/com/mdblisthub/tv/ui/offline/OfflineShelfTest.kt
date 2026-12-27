package com.mdblisthub.tv.ui.offline

import com.mdblisthub.tv.core.model.MediaType
import com.mdblisthub.tv.core.model.PlayableStream
import com.mdblisthub.tv.player.OfflineMetadata
import org.junit.Assert.assertEquals
import org.junit.Test

class OfflineShelfTest {

    private fun download(title: String, id: Int, season: Int? = null, episode: Int? = null) = OfflineMetadata(
        type = if (season == null) MediaType.MOVIE else MediaType.SHOW,
        tmdbId = id,
        season = season,
        episode = episode,
        title = title,
        backdropUrl = null,
        stream = PlayableStream(key = title, addon = "", title = title),
    )

    @Test
    fun `episodes of a show stay together and in order`() {
        val shelf = inShelfOrder(
            listOf(
                download("Show", 1, 2, 1),
                download("Film", 1),
                download("Show", 1, 1, 10),
                download("Show", 1, 1, 9),
            ),
        )
        assertEquals(
            listOf("T1E9 • Show", "T1E10 • Show", "T2E1 • Show", "Film"),
            shelf.map { it.label("pt-BR") },
        )
    }
}
