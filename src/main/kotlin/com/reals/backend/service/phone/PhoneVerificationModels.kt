package com.reals.backend.service.phone

import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID

enum class PhoneVerificationProvider { FIREBASE }

/**
 * Provider-independent result of a validated phone possession proof. A future provider (for example
 * Telegram) produces the same value; association rules never depend on provider token handling.
 *
 * @property phoneNumber number asserted by the provider; normalized again by the domain service.
 * @property authenticatedAt provider authentication time of the possession event (seconds precision).
 * @property eventKey 32-byte digest identifying the provider authentication event, used as the replay key.
 *   Refreshed tokens of one provider sign-in share it.
 * @property providerSubject provider account identifier, used only to reject primary Reals identities.
 *   Never persisted.
 */
class VerifiedPhonePossession(
    val provider: PhoneVerificationProvider,
    val phoneNumber: String,
    val authenticatedAt: Instant,
    val eventKey: ByteArray,
    val providerSubject: String
) {
    init {
        require(eventKey.size == 32) { "Phone possession event key must be 32 bytes" }
        require(providerSubject.isNotBlank()) { "Phone possession subject is required" }
    }

    override fun toString(): String = "VerifiedPhonePossession(provider=$provider)"
}

/** Validates a provider proof outside any database transaction. */
fun interface PhoneProofVerifier {
    /** @throws PhoneVerificationError for invalid, stale or unverifiable proofs. */
    fun verify(proof: String): VerifiedPhonePossession
}

/** Primary Reals authentication facts of the current request, taken from the primary Firebase ID token. */
data class PrimaryAuthentication(val authTime: Instant?)

data class PhoneVerificationStatus(
    val available: Boolean,
    val verified: Boolean,
    val provider: PhoneVerificationProvider?,
    val verifiedAt: OffsetDateTime?,
    val countryCode: String?,
    val lastDigits: String?,
    val supportedCountries: List<String>,
    val recentAuthenticationRequired: Boolean,
    val recentAuthenticationMaxAgeSeconds: Long,
    val verifiedPhoneRankingBenefitAvailable: Boolean,
    val publicBadgeEnabled: Boolean,
    val activeMatchBonusMax: Int,
    val attemptTtlSeconds: Long
)

data class PhoneVerificationAttemptStarted(
    val attemptId: UUID,
    val phoneNumber: String,
    val countryCode: String,
    val expiresAt: OffsetDateTime,
    val serverTime: OffsetDateTime
)

/** Stable, machine-readable phone verification rejection. Messages never contain numbers or tokens. */
class PhoneVerificationError(
    val status: Int,
    val code: String,
    message: String,
    val retryAfterSeconds: Long? = null
) : RuntimeException(message, null, false, false) {
    companion object {
        fun disabled() = PhoneVerificationError(409, "PHONE_VERIFICATION_DISABLED", "Phone verification is unavailable")
        fun unavailable() = PhoneVerificationError(
            503, "PHONE_VERIFICATION_UNAVAILABLE", "Phone verification is temporarily unavailable"
        )
        fun invalidRequest() = PhoneVerificationError(400, "PHONE_VERIFICATION_INVALID_REQUEST", "Malformed phone verification request")
        fun invalidNumber() = PhoneVerificationError(400, "PHONE_NUMBER_INVALID", "Enter a valid phone number in international format")
        fun unsupportedCountry() = PhoneVerificationError(
            422, "PHONE_NUMBER_UNSUPPORTED_COUNTRY", "Phone numbers from this country are not supported yet"
        )
        fun attemptNotFound() = PhoneVerificationError(404, "PHONE_VERIFICATION_ATTEMPT_NOT_FOUND", "Verification attempt was not found")
        fun attemptExpired() = PhoneVerificationError(409, "PHONE_VERIFICATION_ATTEMPT_EXPIRED", "Verification attempt has expired")
        fun attemptStale() = PhoneVerificationError(
            409, "PHONE_VERIFICATION_ATTEMPT_STALE", "Verification attempt is no longer current"
        )
        fun proofInvalid() = PhoneVerificationError(422, "PHONE_PROOF_INVALID", "Phone verification proof is invalid")
        fun proofStale() = PhoneVerificationError(422, "PHONE_PROOF_STALE", "Phone verification proof is expired or no longer recent")
        fun proofAlreadyUsed() = PhoneVerificationError(409, "PHONE_PROOF_ALREADY_USED", "Phone verification proof was already used")
        fun proofIdentityRejected() = PhoneVerificationError(
            422, "PHONE_PROOF_IDENTITY_REJECTED", "This phone sign-in cannot be used as verification evidence"
        )
        fun numberMismatch() = PhoneVerificationError(
            422, "PHONE_NUMBER_MISMATCH", "Verified phone number does not match the verification attempt"
        )
        fun alreadyVerified() = PhoneVerificationError(
            409, "PHONE_NUMBER_ALREADY_VERIFIED", "This phone number is already verified for this account"
        )
        fun alreadyAssociated() = PhoneVerificationError(
            409, "PHONE_NUMBER_ALREADY_ASSOCIATED", "This phone number cannot be associated with this account"
        )
        fun recentAuthenticationRequired() = PhoneVerificationError(
            403, "PHONE_VERIFICATION_RECENT_AUTHENTICATION_REQUIRED", "Sign in again to change your verified phone number"
        )
        fun rateLimited(retryAfterSeconds: Long) = PhoneVerificationError(
            429, "PHONE_VERIFICATION_RATE_LIMITED", "Too many verification attempts. Try again later.", retryAfterSeconds
        )
        fun providerUnavailable() = PhoneVerificationError(
            503, "PHONE_VERIFICATION_PROVIDER_UNAVAILABLE", "Phone verification provider is temporarily unavailable"
        )
    }
}
