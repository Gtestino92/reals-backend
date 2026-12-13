package com.reals.backend.service.phone

import com.google.firebase.ErrorCode
import com.google.firebase.auth.AuthErrorCode
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthException
import com.google.firebase.auth.FirebaseToken
import com.google.firebase.auth.UserInfo
import com.google.firebase.auth.UserRecord
import com.reals.backend.config.PhoneVerificationProperties
import com.reals.backend.config.environment.EnvironmentExposurePolicy
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.mockito.Mockito.mock
import org.springframework.mock.env.MockEnvironment
import java.time.Instant
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class FirebasePhoneProofVerifierTest {

    private val firebaseAuth = mock(FirebaseAuth::class.java)
    private val environment = MockEnvironment()
    private val verifier = FirebasePhoneProofVerifier(
        firebaseAuth, PhoneVerificationProperties(), environment, EnvironmentExposurePolicy.forActiveProfiles("dev")
    )

    @Test
    fun `valid phone-only proof yields a possession result keyed by the sign-in event`() {
        stubToken(TOKEN, claims())
        stubAccount()

        val result = verifier.verify(TOKEN)

        assertEquals(PhoneVerificationProvider.FIREBASE, result.provider)
        assertEquals(PHONE, result.phoneNumber)
        assertEquals(Instant.ofEpochSecond(AUTH_TIME), (result.evidence as PhoneEvidenceTime.FirebaseAuthentication).instant)
        assertEquals(UID, result.providerSubject)
        assertFalse(result.toString().contains(PHONE))
        Mockito.verify(firebaseAuth).verifyIdToken(TOKEN, true)

        // A refreshed token of the same sign-in shares auth_time and therefore the replay key.
        stubToken(REFRESHED, claims(iat = AUTH_TIME + 1800))
        assertContentEquals(result.eventKey, verifier.verify(REFRESHED).eventKey)
        // A new sign-in produces a new key.
        stubToken(NEW_SIGN_IN, claims(authTime = AUTH_TIME + 1))
        assertFalse(result.eventKey.contentEquals(verifier.verify(NEW_SIGN_IN).eventKey))
    }

    @Test
    fun `malformed, unsigned and oversized proofs are rejected before any provider call`() {
        listOf("not-a-jwt", "a.b.", "e30.e30.", "a.b.c.d", "a b.c.d", "x".repeat(4000) + "." + "y".repeat(200) + ".z").forEach {
            assertCode("PHONE_PROOF_INVALID") { verifier.verify(it) }
        }
        Mockito.verifyNoInteractions(firebaseAuth)
    }

    @Test
    fun `signature, project, issuer or audience failures are invalid proofs`() {
        Mockito.doThrow(FirebaseAuthException(ErrorCode.INVALID_ARGUMENT, "bad", null, null, AuthErrorCode.INVALID_ID_TOKEN)).`when`(firebaseAuth).verifyIdToken(TOKEN, true)
        assertCode("PHONE_PROOF_INVALID") { verifier.verify(TOKEN) }
    }

    @Test
    fun `expired and revoked tokens are stale proofs`() {
        listOf(AuthErrorCode.EXPIRED_ID_TOKEN, AuthErrorCode.REVOKED_ID_TOKEN).forEach { code ->
            Mockito.doThrow(FirebaseAuthException(ErrorCode.INVALID_ARGUMENT, "x", null, null, code)).`when`(firebaseAuth).verifyIdToken(TOKEN, true)
            assertCode("PHONE_PROOF_STALE") { verifier.verify(TOKEN) }
        }
        Mockito.doThrow(FirebaseAuthException(ErrorCode.INVALID_ARGUMENT, "x", null, null, AuthErrorCode.USER_DISABLED)).`when`(firebaseAuth).verifyIdToken(TOKEN, true)
        assertCode("PHONE_PROOF_INVALID") { verifier.verify(TOKEN) }
    }

    @Test
    fun `transient provider failures are reported as temporarily unavailable`() {
        Mockito.doThrow(FirebaseAuthException(ErrorCode.UNKNOWN, "x", null, null, AuthErrorCode.CERTIFICATE_FETCH_FAILED)).`when`(firebaseAuth).verifyIdToken(TOKEN, true)
        assertCode("PHONE_VERIFICATION_PROVIDER_UNAVAILABLE") { verifier.verify(TOKEN) }

        Mockito.reset(firebaseAuth)
        Mockito.doThrow(FirebaseAuthException(ErrorCode.UNAVAILABLE, "x", null, null, null)).`when`(firebaseAuth).verifyIdToken(TOKEN, true)
        assertCode("PHONE_VERIFICATION_PROVIDER_UNAVAILABLE") { verifier.verify(TOKEN) }

        Mockito.reset(firebaseAuth)
        stubToken(TOKEN, claims())
        Mockito.`when`(firebaseAuth.getUser(UID)).thenThrow(IllegalStateException("network"))
        assertCode("PHONE_VERIFICATION_PROVIDER_UNAVAILABLE") { verifier.verify(TOKEN) }
    }

    @Test
    fun `non-phone sign-in providers, tenants and invalid claims are rejected`() {
        listOf(
            claims(provider = "password"),
            claims(provider = "google.com"),
            claims(provider = "anonymous"),
            claims(tenant = "tenant-a"),
            claims(phone = null),
            claims(phone = "1123456781"),
            claims(authTime = null),
            mapOf("phone_number" to PHONE, "auth_time" to AUTH_TIME)
        ).forEachIndexed { index, claims ->
            stubToken("t$index.p.s", claims)
            assertCode("PHONE_PROOF_INVALID") { verifier.verify("t$index.p.s") }
        }
    }

    @Test
    fun `mixed-provider or email-bearing identities are rejected fail-closed`() {
        stubToken("mixed.p.s", claims(identities = mapOf("phone" to listOf(PHONE), "email" to listOf("x@example.invalid"))))
        assertCode("PHONE_PROOF_IDENTITY_REJECTED") { verifier.verify("mixed.p.s") }
        stubToken("google.p.s", claims(identities = mapOf("phone" to listOf(PHONE), "google.com" to listOf("1"))))
        assertCode("PHONE_PROOF_IDENTITY_REJECTED") { verifier.verify("google.p.s") }
        stubToken("email.p.s", claims(), email = "x@example.invalid")
        assertCode("PHONE_PROOF_IDENTITY_REJECTED") { verifier.verify("email.p.s") }
    }

    @Test
    fun `credentials linked to the auxiliary account after token issuance are rejected`() {
        stubToken(TOKEN, claims())
        stubAccount(providers = listOf("phone", "password"))
        assertCode("PHONE_PROOF_IDENTITY_REJECTED") { verifier.verify(TOKEN) }
        stubAccount(email = "late@example.invalid")
        assertCode("PHONE_PROOF_IDENTITY_REJECTED") { verifier.verify(TOKEN) }
        stubAccount(phone = "+5491100000000")
        assertCode("PHONE_PROOF_IDENTITY_REJECTED") { verifier.verify(TOKEN) }
        stubAccount(disabled = true)
        assertCode("PHONE_PROOF_IDENTITY_REJECTED") { verifier.verify(TOKEN) }
    }

    @Test
    fun `hosted environments refuse to verify against the Auth emulator`() {
        environment.setProperty(FirebasePhoneProofVerifier.EMULATOR_VARIABLE, "localhost:9099")
        assertCode("PHONE_VERIFICATION_UNAVAILABLE") { verifier.verify(TOKEN) }
        Mockito.verifyNoInteractions(firebaseAuth)
    }

    private fun stubToken(token: String, claims: Map<String, Any?>, email: String? = null) {
        val decoded = mock(FirebaseToken::class.java)
        Mockito.`when`(decoded.uid).thenReturn(UID)
        Mockito.`when`(decoded.email).thenReturn(email)
        Mockito.`when`(decoded.claims).thenReturn(claims.filterValues { it != null }.mapValues { it.value!! })
        Mockito.`when`(firebaseAuth.verifyIdToken(token, true)).thenReturn(decoded)
    }

    private fun stubAccount(
        providers: List<String> = listOf("phone"),
        email: String? = null,
        phone: String = PHONE,
        disabled: Boolean = false
    ) {
        val record = mock(UserRecord::class.java)
        Mockito.`when`(record.isDisabled).thenReturn(disabled)
        Mockito.`when`(record.email).thenReturn(email)
        Mockito.`when`(record.phoneNumber).thenReturn(phone)
        Mockito.`when`(record.tenantId).thenReturn(null)
        val infos = providers.map { id -> mock(UserInfo::class.java).also { Mockito.`when`(it.providerId).thenReturn(id) } }
        Mockito.`when`(record.providerData).thenReturn(infos.toTypedArray())
        Mockito.`when`(firebaseAuth.getUser(UID)).thenReturn(record)
    }

    private fun claims(
        provider: String = "phone",
        identities: Map<String, Any> = mapOf("phone" to listOf(PHONE)),
        tenant: String? = null,
        phone: String? = PHONE,
        authTime: Long? = AUTH_TIME,
        iat: Long = AUTH_TIME
    ): Map<String, Any?> = mapOf(
        "firebase" to buildMap {
            put("sign_in_provider", provider)
            put("identities", identities)
            if (tenant != null) put("tenant", tenant)
        },
        "phone_number" to phone,
        "auth_time" to authTime,
        "iat" to iat
    )

    private fun assertCode(code: String, block: () -> Unit) {
        assertEquals(code, assertFailsWith<PhoneVerificationError> { block() }.code)
    }

    private companion object {
        const val TOKEN = "header.payload.signature"
        const val REFRESHED = "header.refreshed.signature"
        const val NEW_SIGN_IN = "header.new.signature"
        const val UID = "aux-phone-uid"
        const val PHONE = "+5491123456781"
        const val AUTH_TIME = 1_796_000_000L
    }
}
