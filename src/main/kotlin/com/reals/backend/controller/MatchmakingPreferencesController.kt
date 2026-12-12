package com.reals.backend.controller

import com.reals.backend.config.security.currentuser.CurrentUserId
import com.reals.backend.service.matching.MatchmakingPreferences
import com.reals.backend.service.exception.*
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.ObjectMapper
import java.util.UUID

@RestController
@RequestMapping("/api/me/matchmaking-preferences")
class MatchmakingPreferencesController(private val preferences: MatchmakingPreferences, mapper: ObjectMapper) {
    private val reader = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
    private fun response() = ResponseEntity.ok().cacheControl(CacheControl.noStore().cachePrivate())

    @GetMapping
    fun get(@CurrentUserId userId: UUID) = response().body(preferences.get(userId))

    @PutMapping(consumes = ["application/json"])
    fun update(@CurrentUserId userId: UUID, request: HttpServletRequest): ResponseEntity<*> {
        val bytes = request.inputStream.readNBytes(4097)
        if (bytes.size > 4096) invalid()
        val root = try {
            reader.readTree(bytes)
        } catch (_: tools.jackson.core.JacksonException) {
            invalid()
        }
        val value = root?.path("preferVerifiedPhone")
        if (root?.isObject != true || root.size() != 1 || value?.isBoolean != true) invalid()
        return response().body(preferences.update(userId, value.asBoolean()))
    }

    private fun invalid(): Nothing = throw DomainBadRequestException(
        DomainErrorCode.INVALID_MATCHMAKING_PREFERENCES, "Expected a single preferVerifiedPhone boolean"
    )
}
