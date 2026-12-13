package com.reals.backend.controller

import com.reals.backend.config.PhoneVerificationProperties
import com.reals.backend.config.security.currentuser.CurrentUserAuth
import com.reals.backend.config.security.currentuser.CurrentUserAuthContext
import com.reals.backend.service.phone.PhoneVerificationAttemptStarted
import com.reals.backend.service.phone.PhoneVerificationError
import com.reals.backend.service.phone.PhoneVerificationService
import com.reals.backend.service.phone.PhoneVerificationStatus
import com.reals.backend.service.phone.PrimaryAuthentication
import com.reals.backend.service.phone.TelegramAttemptStarted
import com.reals.backend.config.security.appcheck.FirebaseAppCheckFilter
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.CacheControl
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.util.UUID

/**
 * Owner-only phone possession verification. The primary Reals identity authenticates through the
 * ordinary `Authorization` header; the Firebase phone ID token travels only in the completion body as
 * evidence and is never accepted as a credential.
 */
@RestController
@RequestMapping("/api/me/phone-verification")
class PhoneVerificationController(
    private val service: PhoneVerificationService,
    private val properties: PhoneVerificationProperties,
    mapper: ObjectMapper
) {
    private val reader = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)

    @GetMapping
    fun status(@CurrentUserAuth auth: CurrentUserAuthContext): ResponseEntity<PhoneVerificationStatus> =
        noStore(HttpStatus.OK).body(service.status(auth.userId))

    @PostMapping("/attempts", consumes = ["application/json"])
    fun start(
        @CurrentUserAuth auth: CurrentUserAuthContext,
        request: HttpServletRequest
    ): ResponseEntity<PhoneVerificationAttemptStarted> {
        val phoneNumber = singleStringField(request, "phoneNumber")
        return noStore(HttpStatus.CREATED).body(service.start(auth.userId, auth.primary(), phoneNumber))
    }

    @PostMapping("/attempts/{attemptId}/completion", consumes = ["application/json"])
    fun complete(
        @CurrentUserAuth auth: CurrentUserAuthContext,
        @PathVariable attemptId: UUID,
        request: HttpServletRequest
    ): ResponseEntity<PhoneVerificationStatus> {
        val idToken = singleStringField(request, "idToken")
        return noStore(HttpStatus.OK).body(service.complete(auth.userId, auth.primary(), attemptId, idToken))
    }

    @PostMapping("/telegram/attempts", consumes = ["application/json"])
    fun startTelegram(@CurrentUserAuth auth: CurrentUserAuthContext, request: HttpServletRequest): ResponseEntity<TelegramAttemptStarted> {
        requireTelegramSession(auth, request)
        val body = fields(request, setOf("phoneNumber"), allowEmpty = true)
        return noStore(HttpStatus.CREATED).body(service.startTelegram(auth.userId, auth.primary(), body.get("phoneNumber")?.asString()))
    }

    @PostMapping("/telegram/attempts/{attemptId}/completion", consumes = ["application/json"])
    fun completeTelegram(@CurrentUserAuth auth: CurrentUserAuthContext, @PathVariable attemptId: UUID,
                         request: HttpServletRequest): ResponseEntity<PhoneVerificationStatus> {
        requireTelegramSession(auth, request)
        val body = fields(request, setOf("code", "state"))
        val code = body.get("code").asString()
        val state = body.get("state").asString()
        if (code.length > 2048 || code.any { it.code !in 33..126 } || !STATE.matches(state)) throw PhoneVerificationError.invalidRequest()
        return noStore(HttpStatus.OK).body(service.completeTelegram(auth.userId, auth.primary(), attemptId, code, state))
    }

    private fun requireTelegramSession(auth: CurrentUserAuthContext, request: HttpServletRequest) {
        if (auth.firebaseUid.isNullOrBlank() || auth.signInProvider == null)
            throw PhoneVerificationError(401, "UNAUTHORIZED", "Primary Firebase authentication is required")
        if (request.getAttribute(FirebaseAppCheckFilter.VALID_APP_ID_ATTRIBUTE) !is String)
            throw PhoneVerificationError(401, "INVALID_APP_CHECK_TOKEN", "Verified App Check token is required")
    }

    private companion object {
        val STATE = Regex("[A-Za-z0-9_-]{43}")
    }

    @DeleteMapping
    fun remove(@CurrentUserAuth auth: CurrentUserAuthContext): ResponseEntity<Void> {
        service.remove(auth.userId, auth.primary())
        return noStore(HttpStatus.NO_CONTENT).build()
    }

    @ExceptionHandler(PhoneVerificationError::class)
    fun rejection(error: PhoneVerificationError): ResponseEntity<Map<String, String?>> {
        val status = HttpStatus.valueOf(error.status)
        val response = noStore(status)
        error.retryAfterSeconds?.let { response.header(HttpHeaders.RETRY_AFTER, it.toString()) }
        return response.body(mapOf("code" to error.code, "error" to status.reasonPhrase, "message" to error.message))
    }

    /** Read strict, bounded request fields before provider or database work. */
    private fun singleStringField(request: HttpServletRequest, name: String): String =
        fields(request, setOf(name)).get(name).asString()

    private fun fields(request: HttpServletRequest, names: Set<String>, allowEmpty: Boolean = false): JsonNode {
        val bytes = request.inputStream.readNBytes(properties.maxBodyBytes + 1)
        if (bytes.size > properties.maxBodyBytes) {
            throw PhoneVerificationError(413, "PHONE_VERIFICATION_BODY_TOO_LARGE", "Phone verification request is too large")
        }
        val root: JsonNode? = try {
            reader.readTree(bytes)
        } catch (_: tools.jackson.core.JacksonException) {
            throw PhoneVerificationError.invalidRequest()
        }
        if (allowEmpty && root != null && root.isObject && root.size() == 0) return root
        if (root == null || !root.isObject || root.propertyNames().toSet() != names ||
            names.any { !root.path(it).isString || root.path(it).asString().isBlank() }) throw PhoneVerificationError.invalidRequest()
        return root
    }

    private fun CurrentUserAuthContext.primary() = PrimaryAuthentication(authTime)

    private fun noStore(status: HttpStatus) = ResponseEntity.status(status).cacheControl(CacheControl.noStore())
}
