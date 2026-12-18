package com.reals.backend.controller

import com.reals.backend.config.security.currentuser.CurrentUserId
import com.reals.backend.service.LegalComplianceService
import com.reals.backend.service.music.*
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*
import jakarta.servlet.http.HttpServletRequest
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.DeserializationFeature
import java.time.Clock
import java.time.Duration
import java.util.UUID

@RestController
@RequestMapping("/api/me/profile/favorite-song")
class FavoriteSongController(
    private val songs: FavoriteSongs, private val legal: LegalComplianceService,
    private val clock: Clock, mapper: ObjectMapper
) {
    private val reader = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)

    private fun field(owner: UUID, request: HttpServletRequest, name: String): String {
        legal.requireCurrentRequirementsSatisfied(owner)
        val bytes = request.inputStream.readNBytes(16385)
        if (bytes.size > 16384) invalid()
        val body = try {
            reader.readTree(bytes)
        } catch (_: tools.jackson.core.JacksonException) {
            invalid()
        }
        if (body == null || !body.isObject || body.size() != 1 || !body.path(name).isString) invalid()
        return body.path(name).asString()
    }

    @GetMapping
    fun status(@CurrentUserId owner: UUID) = songs.status(owner)

    @PostMapping("/search", consumes = ["application/json"])
    fun search(@CurrentUserId owner: UUID, body: HttpServletRequest) =
        mapOf("results" to songs.search(owner, field(owner, body, "query")))

    @PostMapping("/resolve", consumes = ["application/json"])
    fun resolve(@CurrentUserId owner: UUID, body: HttpServletRequest) =
        songs.resolve(owner, field(owner, body, "url"))

    @PutMapping(consumes = ["application/json"])
    fun save(@CurrentUserId owner: UUID, body: HttpServletRequest) =
        songs.save(owner, field(owner, body, "videoId"))

    @DeleteMapping
    fun clear(@CurrentUserId owner: UUID): ResponseEntity<Void> {
        songs.remove(owner)
        return ResponseEntity.noContent().build()
    }

    @ExceptionHandler(MusicError::class)
    fun error(e: MusicError): ResponseEntity<Map<String, Any?>> {
        val response = ResponseEntity.status(e.status)
        if (e.status == 429) response.header("Retry-After", e.retryAt?.let {
            Duration.between(clock.instant(), it).toSeconds().coerceAtLeast(1)
        }?.toString() ?: "60")
        return response.body(mapOf("code" to e.code, "message" to e.code, "retryAt" to e.retryAt))
    }
}
