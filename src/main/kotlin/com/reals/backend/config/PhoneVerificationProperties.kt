package com.reals.backend.config

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration
import java.util.Locale

/**
 * Independent phone possession verification. Disabled by default; production refuses to start with it
 * enabled (see PhoneVerificationConfiguration).
 *
 * Every lifecycle boundary is allowed only while `now < start + duration` and is expired at equality.
 */
@ConfigurationProperties("phone-verification")
class PhoneVerificationProperties(
    val enabled: Boolean = false,
    val publicBadgeEnabled: Boolean = false,
    val activeMatchBonusMax: Int = 0,
    supportedRegions: List<String> = listOf("AR"),
    /** Lifetime of a server-side verification attempt, measured from its creation. */
    val attemptTtl: Duration = Duration.ofMinutes(10),
    /** Maximum age of the provider phone authentication event (Firebase `auth_time`) at submission. */
    val proofMaxAge: Duration = Duration.ofMinutes(5),
    /** Tolerated provider clock lead for a provider authentication time later than the backend clock. */
    val proofClockSkew: Duration = Duration.ofSeconds(60),
    /** Maximum age of the primary Reals authentication (`auth_time`) to change or remove an association. */
    val recentAuthenticationMaxAge: Duration = Duration.ofMinutes(5),
    /** Attempts one account may start per rolling 24 hours. A timestamp exactly 24 hours old has expired. */
    val dailyAttempts: Int = 10,
    /** Upper bound for the proof token length; longer submissions are rejected before any provider call. */
    val maxProofLength: Int = 4096,
    /** Upper bound for the JSON request body of start and completion requests. */
    val maxBodyBytes: Int = 8192,
    /** Rows removed per opportunistic cleanup statement. */
    val cleanupBatchSize: Int = 100,
    val firebaseEnabled: Boolean = true,
    val telegramEnabled: Boolean = false,
    val telegramClientId: String = "",
    val telegramClientSecret: String = "",
    val telegramRedirectUri: String = "",
    telegramBindingSecret: String = ""
) {
    val supportedRegions: Set<String> = supportedRegions.map { it.trim().uppercase(Locale.ROOT) }.filter { it.isNotEmpty() }.toSet()

    val bindingKey = if (enabled && telegramEnabled) {
        val bytes = runCatching { java.util.Base64.getDecoder().decode(telegramBindingSecret) }.getOrNull()
        require(bytes != null && bytes.size >= 32) { "Telegram requires a dedicated Base64 binding secret of at least 32 bytes" }
        require(telegramClientId.matches(Regex("[0-9]{1,32}")) && telegramClientSecret.isNotBlank() &&
            telegramClientSecret.all { it.code in 33..126 }) { "Invalid Telegram OIDC credentials" }
        val uri = runCatching { java.net.URI(telegramRedirectUri) }.getOrNull()
        require(uri != null && uri.scheme == "https" && uri.host != null && uri.userInfo == null &&
            uri.fragment == null && uri.query == null) { "Telegram requires an exact registered HTTPS redirect URI" }
        javax.crypto.spec.SecretKeySpec(bytes, "HmacSHA256")
    } else null

    init {
        require(activeMatchBonusMax in 0..1) { "phone-verification.active-match-bonus-max must be zero or one" }
        require(this.supportedRegions.isNotEmpty() && this.supportedRegions.all { it.length == 2 }) {
            "phone-verification.supported-regions must contain ISO 3166-1 alpha-2 codes"
        }
        requirePositive("attempt-ttl", attemptTtl)
        requirePositive("proof-max-age", proofMaxAge)
        requirePositive("recent-authentication-max-age", recentAuthenticationMaxAge)
        require(!proofClockSkew.isNegative && proofClockSkew <= Duration.ofMinutes(5)) {
            "phone-verification.proof-clock-skew must be between 0 and 5 minutes"
        }
        require(attemptTtl <= Duration.ofHours(1)) { "phone-verification.attempt-ttl must not exceed one hour" }
        require(proofMaxAge <= Duration.ofMinutes(30)) { "phone-verification.proof-max-age must not exceed 30 minutes" }
        require(recentAuthenticationMaxAge <= Duration.ofMinutes(30)) {
            "phone-verification.recent-authentication-max-age must not exceed 30 minutes"
        }
        require(dailyAttempts in 1..100) { "phone-verification.daily-attempts must be between 1 and 100" }
        require(maxProofLength in 512..16384) { "phone-verification.max-proof-length must be between 512 and 16384" }
        require(maxBodyBytes in maxProofLength..65536) { "phone-verification.max-body-bytes must cover max-proof-length" }
        require(cleanupBatchSize in 1..1000) { "phone-verification.cleanup-batch-size must be between 1 and 1000" }
    }

    private fun requirePositive(name: String, value: Duration) =
        require(!value.isZero && !value.isNegative) { "phone-verification.$name must be positive" }
}
