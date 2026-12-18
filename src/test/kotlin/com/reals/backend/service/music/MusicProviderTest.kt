package com.reals.backend.service.music

import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import kotlin.test.*

class MusicProviderTest {
    val id = "abcdefgh123"

    class Transport(var status: Int = 200, var body: String = "") : YouTubeTransport() {
        var calls = 0
        override fun get(path: String, params: String, key: String): Pair<Int, ByteArray> {
            calls++
            return status to body.toByteArray()
        }
    }

    private val http = Transport()
    private val provider = MusicProvider(JsonMapper.builder().build(), http, true, "fixture")

    @Test
    fun links() {
        for (url in listOf(
            "http://youtu.be/$id?t=1", "https://music.youtube.com/watch?v=$id&list=m",
            "https://m.youtube.com/shorts/$id", "https://www.youtube.com/watch?v=$id"
        ))
            assertEquals(id, videoFromUrl(url))
        for (url in listOf(
            "https://user@youtube.com/watch?v=$id", "https://youtu.be:443/$id",
            "https://youtube.com.evil.test/watch?v=$id", "https://youtube.com/watch?v=$id&v=$id",
            "https://youtube.com/watch?list=$id", "https://youtu.be/$id?v=$id", "ftp://youtu.be/$id",
            "https://youtube.com/watch?v=$id&%76=$id", "https://youtu.be/short"
        ))
            assertFailsWith<MusicError> { videoFromUrl(url) }
    }

    @Test
    fun eligibility() {
        val valid =
            """{"items":[{"id":"$id","snippet":{"title":"Original","channelTitle":"Channel","categoryId":"10","liveBroadcastContent":"none"},"status":{"privacyStatus":"public","uploadStatus":"processed","embeddable":false},"contentDetails":{"contentRating":{}}}]}"""
        http.body = valid
        assertEquals(Song(id, "Original", "Channel", false), provider.videos(listOf(id))[id])
        for ((a, b) in listOf(
            "public" to "private", "public" to "unlisted", "10" to "20", "none" to "live",
            "none" to "upcoming", "processed" to "deleted", "{}" to """{"ytRating":"ytAgeRestricted"}"""
        )) {
            http.body = valid.replace(a, b)
            assertTrue(provider.videos(listOf(id)).isEmpty())
        }
    }

    @Test
    fun failures() {
        for ((status, code) in mapOf(
            403 to "MUSIC_PROVIDER_QUOTA",
            429 to "MUSIC_PROVIDER_RATE_LIMIT",
            500 to "MUSIC_PROVIDER_UNAVAILABLE"
        )) {
            http.status = status
            http.body = """{"error":{"errors":[{"reason":"quotaExceeded"}]}}"""
            assertEquals(code, assertFailsWith<MusicError> { provider.search("example") }.code)
        }
        assertFailsWith<IllegalArgumentException> { MusicProvider(JsonMapper.builder().build(), http, true, "") }
        val disabled = MusicProvider(JsonMapper.builder().build(), http, false, "")
        assertEquals("MUSIC_DISABLED", assertFailsWith<MusicError> { disabled.search("example") }.code)
        assertEquals(3, http.calls)
    }

    @Test
    fun searchAndSanitizedTimeout() {
        http.body = """{"items":[{"id":{"videoId":"$id"}},{"id":{"videoId":"short"}},{"id":{"videoId":"$id"}}]}"""
        assertEquals(listOf(id), provider.search("two words"))
        val timeout = object : YouTubeTransport() {
            override fun get(path: String, params: String, key: String): Pair<Int, ByteArray> {
                throw java.net.SocketTimeoutException("private $key $params")
            }
        }
        val failing = MusicProvider(JsonMapper.builder().build(), timeout, true, "secret-fixture")
        val error = assertFailsWith<MusicError> { failing.search("private input") }
        assertEquals("MUSIC_PROVIDER_TIMEOUT", error.message)
        assertNull(error.cause)
    }

    @Test
    fun pacificRollover() {
        for ((before, after) in listOf(
            "2026-03-08T08:00:00Z" to "2026-03-09T07:00:00Z",
            "2026-11-01T07:00:00Z" to "2026-11-02T08:00:00Z"
        )) {
            val start = Instant.parse(before)
            assertEquals(start, budgetDay(start.minusNanos(1)).reset)
            assertEquals(Instant.parse(after), budgetDay(start).reset)
            assertEquals(budgetDay(start), budgetDay(start.plusNanos(1)))
        }
    }
}
