package com.reals.backend.service.music

import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import tools.jackson.databind.ObjectMapper
import java.net.URI
import java.net.URLEncoder
import java.net.HttpURLConnection
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeParseException

class MusicError(val status: Int, val code: String, val retryAt: Instant? = null) : RuntimeException(code)

internal fun invalid(): Nothing = throw MusicError(400, "INVALID_SONG_INPUT")
internal val videoIdPattern = Regex("[A-Za-z0-9_-]{11}")

internal fun videoFromUrl(input: String): String {
    if (input.length > 2048) invalid()
    val uri = try {
        URI(input)
    } catch (_: Exception) {
        invalid()
    }
    val host = uri.host?.lowercase() ?: invalid()
    if (uri.scheme?.lowercase() !in setOf("https", "http") || !host.equals(uri.rawAuthority, true)) invalid()
    val params = uri.rawQuery.orEmpty().split('&')
    if (params.any { '%' in it.substringBefore('=') }) invalid()
    val ids = params.filter { it.substringBefore('=') == "v" }
    val path = uri.rawPath
    val id = when {
        host == "youtu.be" && ids.isEmpty() -> path.removePrefix("/")
        host !in setOf("youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com") -> invalid()
        path == "/watch" -> ids.singleOrNull()?.substringAfter('=', "") ?: invalid()
        path.startsWith("/shorts/") && ids.isEmpty() -> path.removePrefix("/shorts/")
        else -> invalid()
    }
    return id.takeIf(videoIdPattern::matches) ?: invalid()
}

data class Song(val videoId: String, val title: String, val channelTitle: String, val embeddable: Boolean) {
    val watchUrl get() = "https://www.youtube.com/watch?v=" + videoId
    val thumbnailUrl get() = "https://i.ytimg.com/vi/" + videoId + "/default.jpg"
}

@Component
class MusicProvider(
    private val mapper: ObjectMapper, private val transport: YouTubeTransport,
    @Value("\${music.enabled:false}") val enabled: Boolean,
    @Value("\${YOUTUBE_API_KEY:}") private val key: String
) {
    init {
        require(!enabled || key.isNotBlank()) { "Music requires a configured provider key" }
    }

    private val eligibleDuration = Duration.ofSeconds(30)..Duration.ofMinutes(25)

    private val durationFormat = Regex("""P(?:[0-9]+D)?(?:T(?:[0-9]+H)?(?:[0-9]+M)?(?:[0-9]+(?:[.][0-9]{1,9})?S)?)?""")

    private fun durationEligible(value: String): Boolean {
        if (!durationFormat.matches(value)) throw MusicError(503, "MUSIC_PROVIDER_UNAVAILABLE")
        return try {
            Duration.parse(value) in eligibleDuration
        } catch (_: DateTimeParseException) {
            throw MusicError(503, "MUSIC_PROVIDER_UNAVAILABLE")
        }
    }

    fun search(query: String): List<String> =
        items(
            "search", "part=id&type=video&videoCategoryId=10&safeSearch=strict&maxResults=25&q=" +
                    URLEncoder.encode(query, Charsets.UTF_8)
        ).take(25).map { it.path("id").path("videoId").asString("") }
            .filter(videoIdPattern::matches).distinct()

    fun videos(ids: List<String>): Map<String, Song> {
        if (ids.isEmpty()) return emptyMap()
        require(ids.size <= 50 && ids.all(videoIdPattern::matches))
        val fields = "nextPageToken,items(id,snippet(title,channelTitle,categoryId,liveBroadcastContent)," +
                "status(privacyStatus,uploadStatus,embeddable),contentDetails(duration,contentRating/ytRating))"
        return items("videos", "part=snippet,status,contentDetails&fields=$fields&id=" + ids.joinToString(",")).mapNotNull {
            val id = it.path("id").asString("")
            val snippet = it.path("snippet")
            val status = it.path("status")
            val title = snippet.path("title").asString("")
            val channel = snippet.path("channelTitle").asString("")
            if (id !in ids || !status.isObject || !snippet.isObject || !it.path("contentDetails").isObject)
                throw MusicError(503, "MUSIC_PROVIDER_UNAVAILABLE")
            if (snippet.path("categoryId").asString("") != "10" ||
                status.path("privacyStatus").asString("") != "public" ||
                status.path("uploadStatus").asString("") != "processed" ||
                snippet.path("liveBroadcastContent").asString("") != "none" ||
                it.path("contentDetails").path("contentRating").path("ytRating").asString("") == "ytAgeRestricted" ||
                title.isBlank() || channel.isBlank() || title.length > 256 || channel.length > 256 ||
                !durationEligible(it.path("contentDetails").path("duration").asString(""))
            ) null
            else id to Song(id, title, channel, status.path("embeddable").asBoolean(false))
        }.toMap()
    }

    private fun items(path: String, params: String): List<tools.jackson.databind.JsonNode> {
        if (!enabled) throw MusicError(503, "MUSIC_DISABLED")
        try {
            val (status, bytes) = transport.get(path, params, key)
            if (status == 429) throw MusicError(429, "MUSIC_PROVIDER_RATE_LIMIT")
            val body = mapper.readTree(bytes)
            if (status == 403 && body.path("error").path("errors").any {
                    it.path("reason").asString("") in setOf("quotaExceeded", "dailyLimitExceeded")
                }) throw MusicError(429, "MUSIC_PROVIDER_QUOTA")
            if (status != 200 || !body.path("items").isArray || body.has("nextPageToken") && path == "videos")
                throw MusicError(503, "MUSIC_PROVIDER_UNAVAILABLE")
            return body.path("items").toList()
        } catch (e: MusicError) {
            throw e
        } catch (_: java.net.SocketTimeoutException) {
            throw MusicError(503, "MUSIC_PROVIDER_TIMEOUT")
        } catch (_: Exception) {
            throw MusicError(503, "MUSIC_PROVIDER_UNAVAILABLE")
        }
    }
}

@Component
class YouTubeTransport {
    private val slots = java.util.concurrent.Semaphore(16)

    fun get(path: String, params: String, key: String): Pair<Int, ByteArray> {
        require(path == "search" || path == "videos")
        val connection = URI("https://www.googleapis.com/youtube/v3/" + path + "?" + params)
            .toURL().openConnection() as HttpURLConnection
        if (!slots.tryAcquire()) throw MusicError(503, "MUSIC_PROVIDER_BUSY")
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(8)
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 3000
            connection.readTimeout = 5000
            connection.setRequestProperty("X-Goog-Api-Key", key)
            val status = connection.responseCode
            if (status == 429) throw MusicError(429, "MUSIC_PROVIDER_RATE_LIMIT")
            val bytes = (if (status == 200) connection.inputStream else connection.errorStream)
                ?.use { stream ->
                    val output = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    while (true) {
                        if (System.nanoTime() >= deadline) throw java.net.SocketTimeoutException()
                        val count = stream.read(buffer)
                        if (count < 0) break
                        if (output.size() + count > 524288) throw MusicError(503, "MUSIC_PROVIDER_UNAVAILABLE")
                        output.write(buffer, 0, count)
                    }
                    output.toByteArray()
                } ?: throw MusicError(503, "MUSIC_PROVIDER_UNAVAILABLE")
            return status to bytes
        } finally {
            connection.disconnect()
            slots.release()
        }
    }
}
