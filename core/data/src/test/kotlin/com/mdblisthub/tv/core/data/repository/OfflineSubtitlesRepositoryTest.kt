package com.mdblisthub.tv.core.data.repository

import com.mdblisthub.tv.core.data.mapper.OPENSUBTITLES_FILE_SCHEME
import com.mdblisthub.tv.core.model.MediaType
import com.mdblisthub.tv.core.model.SubtitleOption
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.URI

class OfflineSubtitlesRepositoryTest {

    @get:Rule val folder = TemporaryFolder()

    private var results = emptyList<SubtitleOption>()
    private var searches = 0
    private val downloaded = mutableListOf<String>()
    private var serve: (SubtitleOption) -> ByteArray? = { srt(it.url) }

    private val repository by lazy {
        OfflineSubtitlesRepository(
            root = folder.root,
            search = { _, _ -> searches++; results },
            download = { downloaded += it.url; serve(it) },
        )
    }

    private fun srt(text: String) = "1\n00:00:01,000 --> 00:00:03,000\n$text\n".toByteArray()

    private fun option(url: String, lang: String, release: String? = null) =
        SubtitleOption(key = url, addon = "Addon", label = lang, lang = lang, url = url, releaseHint = release)

    private fun ensure(language: String = "pt", release: String = "Show S01E02 1080p WEB-DL") = runBlocking {
        repository.ensure(ID, MediaType.SHOW, "tt1:1:2", release, language)
    }

    private fun saved() = runBlocking { repository.saved(ID) }

    @Test
    fun `keeps the preferred language, best match first, readable from disk`() {
        results = listOf(option("en", "eng"), option("cam", "por", "CAM"), option("web", "pob", "1080p WEB-DL"))
        ensure()

        assertEquals(listOf("offline#web", "offline#cam"), saved().map { it.key })
        assertArrayEquals(srt("web"), File(URI(saved().first().url)).readBytes())
    }

    @Test
    fun `does not ask again for what is already kept`() {
        results = listOf(option("a", "por"))
        ensure()
        ensure()
        assertEquals(1, searches)
    }

    @Test
    fun `tries again after a search with no answer or a file that will not load`() {
        ensure()
        results = listOf(option("a", "por"))
        serve = { null }
        ensure()
        serve = { "<html>error</html>".toByteArray() }
        ensure()
        assertTrue(saved().isEmpty())

        serve = { srt(it.url) }
        ensure()
        assertEquals(listOf("offline#a"), saved().map { it.key })
    }

    @Test
    fun `keeps another language until the preferred one turns up`() {
        results = listOf(option("en", "eng"))
        ensure()
        ensure()
        assertEquals(listOf("offline#en"), saved().map { it.key })
        assertEquals("the fallback is fetched once", 1, downloaded.size)

        results = results + option("pt", "por")
        ensure()
        assertEquals(listOf("offline#pt"), saved().map { it.key })
    }

    @Test
    fun `follows a change of language and of release`() {
        results = listOf(option("pt", "por"), option("es", "spa"))
        ensure()
        ensure(language = "es")
        assertEquals(listOf("offline#es"), saved().map { it.key })
        ensure(language = "es", release = "another file")
        assertEquals(3, searches)
    }

    @Test
    fun `spends one download of the daily quota at most`() {
        results = List(4) { option("$OPENSUBTITLES_FILE_SCHEME$it", "por") } + option("free", "por")
        ensure()
        assertEquals(listOf("${OPENSUBTITLES_FILE_SCHEME}0", "free"), downloaded)
    }

    @Test
    fun `removing a download takes only its own subtitles`() = runBlocking {
        results = listOf(option("a", "por"))
        ensure()
        repository.ensure("offline:show:1:1:3", MediaType.SHOW, "tt1:1:3", "", "pt")
        repository.remove(ID)
        assertTrue(saved().isEmpty())
        assertEquals(1, repository.saved("offline:show:1:1:3").size)
    }

    private companion object {
        const val ID = "offline:show:1:1:2"
    }
}
