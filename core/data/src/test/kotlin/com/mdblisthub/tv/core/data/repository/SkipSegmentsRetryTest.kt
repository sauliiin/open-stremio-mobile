package com.mdblisthub.tv.core.data.repository

import com.mdblisthub.tv.core.network.IntroDbApi
import com.mdblisthub.tv.core.network.dto.IntroDbSegmentDto
import com.mdblisthub.tv.core.network.dto.IntroDbSegmentsDto
import java.io.IOException
import kotlinx.coroutines.runBlocking
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response

class SkipSegmentsRetryTest {

    private class FakeApi(private val answer: (call: Int) -> IntroDbSegmentsDto) : IntroDbApi {
        var calls = 0
        override suspend fun segments(imdbId: String, season: Int, episode: Int): IntroDbSegmentsDto =
            answer(++calls)
    }

    private val found = IntroDbSegmentsDto(intro = IntroDbSegmentDto(startMs = 10_000, endMs = 40_000))

    private fun ask(repository: SkipSegmentsRepository) =
        runBlocking { repository.segmentsFor("tt1", 1, 2) }

    @Test
    fun `a dropped request is asked again, and the answer is kept`() {
        val api = FakeApi { call -> if (call == 1) throw IOException("dropped") else found }
        val repository = SkipSegmentsRepository(api, retryDelayMs = 0)

        assertEquals(1, ask(repository).size)
        assertEquals(1, ask(repository).size)
        assertEquals(2, api.calls)
    }

    @Test
    fun `a dead connection gives up after the second try`() {
        val api = FakeApi { throw IOException("offline") }

        assertTrue(ask(SkipSegmentsRepository(api, retryDelayMs = 0)).isEmpty())
        assertEquals(2, api.calls)
    }

    @Test
    fun `a refusal from the server is not repeated`() {
        val api = FakeApi {
            throw HttpException(Response.error<IntroDbSegmentsDto>(404, "".toResponseBody(null)))
        }

        assertTrue(ask(SkipSegmentsRepository(api, retryDelayMs = 0)).isEmpty())
        assertEquals(1, api.calls)
    }
}
