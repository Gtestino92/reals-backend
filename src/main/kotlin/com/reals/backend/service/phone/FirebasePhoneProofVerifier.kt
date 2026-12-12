package com.reals.backend.service.phone

import com.google.firebase.ErrorCode
import com.google.firebase.auth.AuthErrorCode
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthException
import com.google.firebase.auth.FirebaseToken
import com.google.firebase.auth.UserRecord
import com.reals.backend.config.PhoneVerificationProperties
import com.reals.backend.config.environment.EnvironmentExposurePolicy
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Profile
import org.springframework.core.env.Environment
import org.springframework.stereotype.Component
import java.security.MessageDigest
import java.time.Instant

/**
 * Validates a Firebase phone-authenticated ID token submitted as phone possession evidence.
 *
 * This verifier is separate from ordinary request authentication: phone tokens never authenticate a
 * Reals request (FirebaseSignInProvider accepts only password and google.com). It requires:
 * - a valid signature, project, issuer and audience, expiry and non-revocation (Admin SDK, checkRevoked);
 * - `firebase.sign_in_provider = phone`, no tenant, `firebase.identities` exactly `{phone}`, no email;
 * - an E.164 `phone_number` claim and an integer `auth_time`;
 * - the current Firebase account to be enabled, phone-only and to still hold that number.
 *
 * The last check reads the shared Firebase user directory because credentials can be linked to the
 * auxiliary account after token issuance. The returned event key identifies the provider sign-in
 * (`uid` + `auth_time`), so refreshed tokens of one sign-in share it. Logs never contain tokens,
 * numbers, UIDs or provider error payloads.
 */
@Component
@Profile("local-firebase", "dev", "prod")
class FirebasePhoneProofVerifier(
    private val firebaseAuth: FirebaseAuth,
    private val properties: PhoneVerificationProperties,
    private val environment: Environment,
    private val exposure: EnvironmentExposurePolicy
) : PhoneProofVerifier {

    private val log = LoggerFactory.getLogger(javaClass)

    override fun verify(proof: String): VerifiedPhonePossession {
        if (proof.length > properties.maxProofLength || !JWT_SHAPE.matches(proof)) throw PhoneVerificationError.proofInvalid()
        if (emulatorConfigured() && !exposure.localDevEndpointsAllowed()) {
            // Admin SDK skips signature verification against the Auth emulator.
            throw PhoneVerificationError.unavailable()
        }

        val token = providerCall { firebaseAuth.verifyIdToken(proof, true) }
        val firebase = token.claims["firebase"] as? Map<*, *> ?: throw PhoneVerificationError.proofInvalid()
        if (firebase["sign_in_provider"] != PHONE_PROVIDER || firebase["tenant"] != null) throw PhoneVerificationError.proofInvalid()
        val identities = firebase["identities"] as? Map<*, *> ?: throw PhoneVerificationError.proofInvalid()
        if (identities.keys != setOf(PHONE_PROVIDER) || !token.email.isNullOrEmpty()) throw PhoneVerificationError.proofIdentityRejected()
        val phoneNumber = token.claims["phone_number"] as? String ?: throw PhoneVerificationError.proofInvalid()
        if (!E164.matches(phoneNumber)) throw PhoneVerificationError.proofInvalid()
        val authTime = authTime(token) ?: throw PhoneVerificationError.proofInvalid()

        val account = providerCall { firebaseAuth.getUser(token.uid) }
        if (!phoneOnly(account, phoneNumber)) throw PhoneVerificationError.proofIdentityRejected()

        return VerifiedPhonePossession(
            provider = PhoneVerificationProvider.FIREBASE,
            phoneNumber = phoneNumber,
            authenticatedAt = Instant.ofEpochSecond(authTime),
            eventKey = eventKey(token.uid, authTime),
            providerSubject = token.uid
        )
    }

    private fun phoneOnly(account: UserRecord, phoneNumber: String): Boolean =
        !account.isDisabled &&
            account.email.isNullOrEmpty() &&
            account.phoneNumber == phoneNumber &&
            account.providerData.map { it.providerId }.toSet() == setOf(PHONE_PROVIDER) &&
            account.tenantId == null

    private fun authTime(token: FirebaseToken): Long? =
        when (val value = token.claims["auth_time"]) {
            is Int -> value.toLong()
            is Long -> value
            is Number -> value.toDouble().takeIf { it % 1.0 == 0.0 }?.toLong()
            else -> null
        }?.takeIf { it > 0 }

    private fun <T> providerCall(call: () -> T): T =
        try {
            call()
        } catch (ex: FirebaseAuthException) {
            throw map(ex)
        } catch (ex: IllegalArgumentException) {
            throw PhoneVerificationError.proofInvalid()
        } catch (ex: RuntimeException) {
            log.warn("Phone proof verification provider failure type={}", ex.javaClass.simpleName)
            throw PhoneVerificationError.providerUnavailable()
        }

    internal fun map(ex: FirebaseAuthException): PhoneVerificationError =
        when (ex.authErrorCode) {
            AuthErrorCode.EXPIRED_ID_TOKEN, AuthErrorCode.REVOKED_ID_TOKEN -> PhoneVerificationError.proofStale()
            AuthErrorCode.CERTIFICATE_FETCH_FAILED -> unavailable(ex)
            null -> if (ex.errorCode in TRANSIENT) unavailable(ex) else PhoneVerificationError.proofInvalid()
            else -> PhoneVerificationError.proofInvalid()
        }

    private fun unavailable(ex: FirebaseAuthException): PhoneVerificationError {
        log.warn("Phone proof verification provider unavailable code={}", ex.authErrorCode?.name ?: ex.errorCode?.name)
        return PhoneVerificationError.providerUnavailable()
    }

    private fun emulatorConfigured(): Boolean =
        !environment.getProperty(EMULATOR_VARIABLE).isNullOrBlank()

    private fun eventKey(uid: String, authTime: Long): ByteArray =
        MessageDigest.getInstance("SHA-256").digest("firebase-phone|$uid|$authTime".toByteArray(Charsets.UTF_8))

    internal companion object {
        const val PHONE_PROVIDER = "phone"
        const val EMULATOR_VARIABLE = "FIREBASE_AUTH_EMULATOR_HOST"
        val JWT_SHAPE = Regex("^[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+$")
        val E164 = Regex("^\\+[1-9][0-9]{6,14}$")
        val TRANSIENT = setOf(ErrorCode.UNAVAILABLE, ErrorCode.DEADLINE_EXCEEDED, ErrorCode.INTERNAL, ErrorCode.UNKNOWN, ErrorCode.RESOURCE_EXHAUSTED)
    }
}
