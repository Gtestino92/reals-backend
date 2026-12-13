package com.reals.backend.config.security.ratelimit

import jakarta.servlet.http.HttpServletRequest
import org.springframework.stereotype.Component

@Component
class RateLimitRuleResolver(
    private val properties: RateLimitProperties
) {

    fun resolve(request: HttpServletRequest): RateLimitRule {
        val group = resolveGroup(request)

        return when (group) {
            RateLimitGroup.PROVISION ->
                RateLimitRule(
                    id = group.id,
                    capacity = properties.provisionCapacity,
                    refillTokens = properties.provisionRefillTokens,
                    refillPeriodSeconds = properties.provisionRefillPeriodSeconds
                )

            RateLimitGroup.PASSWORD_RESET ->
                RateLimitRule(
                    id = group.id,
                    capacity = properties.defaultCapacity,
                    refillTokens = properties.defaultRefillTokens,
                    refillPeriodSeconds = properties.defaultRefillPeriodSeconds
                )

            RateLimitGroup.AUDIO_URL_REFRESH ->
                RateLimitRule(group.id, properties.audioUrlRefreshCapacity, properties.audioUrlRefreshRefillTokens,
                    properties.audioUrlRefreshRefillPeriodSeconds)

            RateLimitGroup.MESSAGES ->
                RateLimitRule(
                    id = group.id,
                    capacity = properties.messageCapacity,
                    refillTokens = properties.messageRefillTokens,
                    refillPeriodSeconds = properties.messageRefillPeriodSeconds
                )

            RateLimitGroup.PROFILE_PHOTO_UPLOADS ->
                RateLimitRule(
                    id = group.id,
                    capacity = properties.profilePhotoCapacity,
                    refillTokens = properties.profilePhotoRefillTokens,
                    refillPeriodSeconds = properties.profilePhotoRefillPeriodSeconds
                )

            RateLimitGroup.SAFETY_REPORTS ->
                RateLimitRule(
                    id = group.id,
                    capacity = properties.safetyReportCapacity,
                    refillTokens = properties.safetyReportRefillTokens,
                    refillPeriodSeconds = properties.safetyReportRefillPeriodSeconds
                )

            RateLimitGroup.PHONE_VERIFICATION ->
                RateLimitRule(group.id, properties.phoneVerificationCapacity, properties.phoneVerificationRefillTokens,
                    properties.phoneVerificationRefillPeriodSeconds)

            RateLimitGroup.CONTACT_IMPORT ->
                RateLimitRule(group.id, properties.contactImportCapacity, properties.contactImportCapacity, 60)

            RateLimitGroup.DEFAULT ->
                RateLimitRule(
                    id = group.id,
                    capacity = properties.defaultCapacity,
                    refillTokens = properties.defaultRefillTokens,
                    refillPeriodSeconds = properties.defaultRefillPeriodSeconds
                )
        }
    }

    fun resolveGroup(request: HttpServletRequest): RateLimitGroup {
        val path = request.normalizedPath()
        val method = request.method.uppercase()

        return when {
            (method == "GET" || method == "HEAD") && AUDIO_URL_PATH.matches(path) -> RateLimitGroup.AUDIO_URL_REFRESH

            method == "PUT" && path in CONTACT_IMPORT_PATHS -> RateLimitGroup.CONTACT_IMPORT

            method == "POST" && PHONE_VERIFICATION_WRITE_PATH.matches(path) -> RateLimitGroup.PHONE_VERIFICATION

            method == "POST" && path == "/api/me/provision" ->
                RateLimitGroup.PROVISION

            method == "POST" && path == "/api/auth/password-reset" ->
                RateLimitGroup.PASSWORD_RESET

            method == "POST" &&
                path.startsWith("/api/chats/") &&
                (path.endsWith("/messages") || path.endsWith("/audio-messages")) ->
                RateLimitGroup.MESSAGES

            method == "POST" && path == "/api/me/profile/photos" ->
                RateLimitGroup.PROFILE_PHOTO_UPLOADS

            method == "PUT" && PROFILE_PHOTO_REPLACEMENT_PATH.matches(path) ->
                RateLimitGroup.PROFILE_PHOTO_UPLOADS

            method == "POST" && path == "/api/safety/reports" ->
                RateLimitGroup.SAFETY_REPORTS

            else -> RateLimitGroup.DEFAULT
        }
    }
}

data class RateLimitRule(
    val id: String,
    val capacity: Int,
    val refillTokens: Int,
    val refillPeriodSeconds: Long
)

enum class RateLimitGroup(
    val id: String
) {
    DEFAULT("default"),
    CONTACT_IMPORT("contact-import"),
    PHONE_VERIFICATION("phone-verification"),
    PROVISION("provision"),
    PASSWORD_RESET("password-reset"),
    AUDIO_URL_REFRESH("audio-url-refresh"),
    MESSAGES("messages"),
    PROFILE_PHOTO_UPLOADS("profile-photo-uploads"),
    SAFETY_REPORTS("safety-reports")
}

fun HttpServletRequest.normalizedPath(): String =
    servletPath.ifBlank {
        requestURI.removePrefix(contextPath)
    }

private val AUDIO_URL_PATH = Regex("/api/chats/[^/]+/messages/[^/]+/audio-url")
private val PHONE_VERIFICATION_WRITE_PATH = Regex("^/api/me/phone-verification/(?:telegram/)?attempts(/[^/]+/completion)?$")
private val CONTACT_IMPORT_PATHS = setOf("/api/me/shared-contacts/selection", "/api/me/shared-contacts/selection/additions")
private val PROFILE_PHOTO_REPLACEMENT_PATH = Regex("^/api/me/profile/photos/[^/]+/file$")
