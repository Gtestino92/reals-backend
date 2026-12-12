package com.reals.backend.config.security.ratelimit

import org.springframework.boot.context.properties.ConfigurationProperties

@ConfigurationProperties(prefix = "security.rate-limit")
data class RateLimitProperties(
    val enabled: Boolean = true,
    val preAuthCapacity: Int = 600,
    val preAuthRefillTokens: Int = 600,
    val preAuthRefillPeriodSeconds: Long = 60,
    val adminMfaCapacity: Int = 10,
    val adminMfaRefillTokens: Int = 10,
    val adminMfaRefillPeriodSeconds: Long = 600,
    val passwordResetEnabled: Boolean = false,
    val passwordResetCapacity: Int = 10,
    val passwordResetRefillTokens: Int = 10,
    val passwordResetRefillPeriodSeconds: Long = 3_600,
    val defaultCapacity: Int = 180,
    val defaultRefillTokens: Int = 180,
    val defaultRefillPeriodSeconds: Long = 60,
    val provisionCapacity: Int = 10,
    val provisionRefillTokens: Int = 10,
    val provisionRefillPeriodSeconds: Long = 60,
    val contactImportCapacity: Int = 10,
    val audioUrlRefreshCapacity: Int = 20,
    val audioUrlRefreshRefillTokens: Int = 20,
    val audioUrlRefreshRefillPeriodSeconds: Long = 60,
    val messageCapacity: Int = 60,
    val messageRefillTokens: Int = 60,
    val messageRefillPeriodSeconds: Long = 60,
    val profilePhotoCapacity: Int = 12,
    val profilePhotoRefillTokens: Int = 12,
    val profilePhotoRefillPeriodSeconds: Long = 60,
    val safetyReportCapacity: Int = 5,
    val safetyReportRefillTokens: Int = 5,
    val safetyReportRefillPeriodSeconds: Long = 86_400,
    val phoneVerificationCapacity: Int = 10,
    val phoneVerificationRefillTokens: Int = 10,
    val phoneVerificationRefillPeriodSeconds: Long = 600,
) {
    init {
        require(contactImportCapacity > 0)
        validateRule("pre-auth", preAuthCapacity, preAuthRefillTokens, preAuthRefillPeriodSeconds)
        validateRule("admin-mfa", adminMfaCapacity, adminMfaRefillTokens, adminMfaRefillPeriodSeconds)
        validateRule("password-reset", passwordResetCapacity, passwordResetRefillTokens, passwordResetRefillPeriodSeconds)
        validateRule("default", defaultCapacity, defaultRefillTokens, defaultRefillPeriodSeconds)
        validateRule("provision", provisionCapacity, provisionRefillTokens, provisionRefillPeriodSeconds)
        validateRule("audio-url-refresh", audioUrlRefreshCapacity, audioUrlRefreshRefillTokens, audioUrlRefreshRefillPeriodSeconds)
        validateRule("messages", messageCapacity, messageRefillTokens, messageRefillPeriodSeconds)
        validateRule("profile-photos", profilePhotoCapacity, profilePhotoRefillTokens, profilePhotoRefillPeriodSeconds)
        validateRule("safety-reports", safetyReportCapacity, safetyReportRefillTokens, safetyReportRefillPeriodSeconds)
        validateRule("phone-verification", phoneVerificationCapacity, phoneVerificationRefillTokens, phoneVerificationRefillPeriodSeconds)
    }

    private fun validateRule(
        name: String,
        capacity: Int,
        refillTokens: Int,
        refillPeriodSeconds: Long
    ) {
        require(capacity > 0) {
            "Rate limit capacity must be positive for $name"
        }
        require(refillTokens > 0) {
            "Rate limit refill tokens must be positive for $name"
        }
        require(refillPeriodSeconds > 0) {
            "Rate limit refill period must be positive for $name"
        }
    }
}
