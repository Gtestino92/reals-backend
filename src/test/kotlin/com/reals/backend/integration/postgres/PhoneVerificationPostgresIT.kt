package com.reals.backend.integration.postgres

import com.reals.backend.config.security.authentication.FirebaseSignInProvider
import com.reals.backend.config.security.currentuser.CurrentUserAuthContext
import com.reals.backend.config.security.hasNoStore
import com.reals.backend.repository.PhoneVerificationRepository
import com.reals.backend.service.exception.DomainConflictException
import com.reals.backend.service.phone.PhoneProofVerifier
import com.reals.backend.service.phone.PhoneVerificationError
import com.reals.backend.service.phone.PhoneVerificationProvider
import com.reals.backend.service.phone.PhoneVerificationService
import com.reals.backend.service.phone.PrimaryAuthentication
import com.reals.backend.service.phone.VerifiedPhonePossession
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.MediaType
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Base64
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@AutoConfigureMockMvc
@Import(PhoneVerificationPostgresIT.ClockConfig::class)
@TestPropertySource(
    properties = [
        "phone-verification.enabled=true",
        "shared-contacts.enabled=true",
        "shared-contacts.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=",
        "shared-contacts.key-version=1",
        "phone-verification.daily-attempts=6"
    ]
)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class PhoneVerificationPostgresIT : PostgresITBase() {

    @Autowired lateinit var mvc: MockMvc
    @Autowired lateinit var service: PhoneVerificationService
    @Autowired lateinit var repository: PhoneVerificationRepository
    @Autowired lateinit var clock: MutableClock
    @Autowired lateinit var transactions: TransactionTemplate

    @MockitoBean lateinit var verifier: PhoneProofVerifier

    private val numberA = "+5491123456781"
    private val numberB = "+5491123456782"

    @BeforeEach
    fun resetPhoneState() {
        clock.set(Instant.parse("2026-12-01T12:00:00Z"))
        jdbcTemplate.execute("TRUNCATE TABLE phone_verification_proof_events, phone_verification_attempts, phone_verifications, phone_verification_key_state")
    }

    // ---- HTTP contract ------------------------------------------------------------------------------

    @Test
    fun `owner verifies a number through the HTTP contract without persisting plaintext or tokens`() {
        val user = owner()
        mvc.perform(get(BASE).with(principal(user)))
            .andExpect(status().isOk)
            .andExpect(hasNoStore())
            .andExpect(jsonPath("$.available").value(true))
            .andExpect(jsonPath("$.verified").value(false))
            .andExpect(jsonPath("$.supportedCountries[0]").value("AR"))
            .andExpect(jsonPath("$.attemptTtlSeconds").value(600))

        val started = mvc.perform(
            post("$BASE/attempts").with(principal(user)).contentType(MediaType.APPLICATION_JSON)
                .content("""{"phoneNumber":"+54 9 11 2345-6781"}""")
        )
            .andExpect(status().isCreated)
            .andExpect(hasNoStore())
            .andExpect(jsonPath("$.phoneNumber").value(numberA))
            .andExpect(jsonPath("$.countryCode").value("AR"))
            .andExpect(jsonPath("$.expiresAt").value("2026-12-01T12:10:00Z"))
            .andReturn().response.contentAsString
        val attemptId = Regex("\"attemptId\":\"([^\"]+)\"").find(started)!!.groupValues[1]

        val token = "header.payload.signature-$attemptId"
        stubProof(token, numberA, subject = "aux-a")
        mvc.perform(
            post("$BASE/attempts/$attemptId/completion").with(principal(user)).contentType(MediaType.APPLICATION_JSON)
                .content("""{"idToken":"$token"}""")
        )
            .andExpect(status().isOk)
            .andExpect(hasNoStore())
            .andExpect(jsonPath("$.verified").value(true))
            .andExpect(jsonPath("$.provider").value("FIREBASE"))
            .andExpect(jsonPath("$.countryCode").value("AR"))
            .andExpect(jsonPath("$.lastDigits").value("81"))
            .andExpect(jsonPath("$.verifiedAt").value("2026-12-01T12:00:00Z"))
            .andExpect(jsonPath("$.recentAuthenticationRequired").value(true))

        mvc.perform(get(BASE).with(principal(user))).andExpect(jsonPath("$.verified").value(true))

        // No plaintext number, token or provider subject anywhere in the phone tables.
        val dump = listOf("phone_verifications", "phone_verification_attempts", "phone_verification_proof_events")
            .flatMap { table -> jdbcTemplate.queryForList("select * from $table") }
            .flatMap { it.values }
            .joinToString("|") { value -> if (value is ByteArray) Base64.getEncoder().encodeToString(value) else value.toString() }
        assertFalse(dump.contains("23456781"))
        assertFalse(dump.contains(token))
        assertFalse(dump.contains("aux-a"))
        assertContentEquals(contactIdentifier(numberA), repository.findAssociation(user)!!.phoneDigest)
    }

    @Test
    fun `request validation rejects malformed bodies, invalid numbers and unsupported countries`() {
        val user = owner()
        fun start(body: String) = mvc.perform(
            post("$BASE/attempts").with(principal(user)).contentType(MediaType.APPLICATION_JSON).content(body)
        )
        start("""{"phoneNumber":"+5491123456781","extra":1}""").andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.code").value("PHONE_VERIFICATION_INVALID_REQUEST"))
        start("""{"phoneNumber":12}""").andExpect(jsonPath("$.code").value("PHONE_VERIFICATION_INVALID_REQUEST"))
        start("""{"phoneNumber":"1123456781"}""").andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.code").value("PHONE_NUMBER_INVALID"))
        start("""{"phoneNumber":"+12025550123"}""").andExpect(status().isUnprocessableEntity)
            .andExpect(jsonPath("$.code").value("PHONE_NUMBER_UNSUPPORTED_COUNTRY"))
        start("""{"phoneNumber":"${"9".repeat(9000)}"}""").andExpect(status().`is`(413))
        mvc.perform(
            post("$BASE/attempts/${UUID.randomUUID()}/completion").with(principal(user))
                .contentType(MediaType.APPLICATION_JSON).content("""{"idToken":"a.b.c"}""")
        ).andExpect(status().isNotFound).andExpect(jsonPath("$.code").value("PHONE_VERIFICATION_ATTEMPT_NOT_FOUND"))
        Mockito.verifyNoInteractions(verifier)
        assertEquals(0, countRows("phone_verification_attempts"))
    }

    @Test
    fun `duplicate number is rejected after proof without disclosing the owner`() {
        val first = owner()
        verify(first, numberA, subject = "aux-shared")
        val second = owner()
        val attempt = service.start(second, fresh(), numberA).attemptId
        stubProof("dup.token.sig", numberA, subject = "aux-shared")
        val body = mvc.perform(
            post("$BASE/attempts/$attempt/completion").with(principal(second)).contentType(MediaType.APPLICATION_JSON)
                .content("""{"idToken":"dup.token.sig"}""")
        ).andExpect(status().isConflict)
            .andExpect(jsonPath("$.code").value("PHONE_NUMBER_ALREADY_ASSOCIATED"))
            .andReturn().response.contentAsString
        assertFalse(body.contains(first.toString()))
        assertFalse(body.contains("@example.invalid"))
        assertEquals(first, repository.findAssociationOwner(contactIdentifier(numberA)))
        assertNull(repository.findAssociation(second))
        // The conflicting attempt remains open; starting a number does not reveal registration.
        assertTrue(repository.findAttempt(attempt)!!.open)
    }

    @Test
    fun `remove requires recent primary authentication and is idempotent`() {
        val user = owner()
        verify(user, numberA)
        mvc.perform(delete(BASE).with(principal(user, authTime = clock.instant().minus(Duration.ofMinutes(5)))))
            .andExpect(status().isForbidden)
            .andExpect(hasNoStore())
            .andExpect(jsonPath("$.code").value("PHONE_VERIFICATION_RECENT_AUTHENTICATION_REQUIRED"))
        assertNotNull(repository.findAssociation(user))
        mvc.perform(delete(BASE).with(principal(user, authTime = null)))
            .andExpect(jsonPath("$.code").value("PHONE_VERIFICATION_RECENT_AUTHENTICATION_REQUIRED"))
        mvc.perform(delete(BASE).with(principal(user, authTime = clock.instant().minus(Duration.ofMinutes(5)).plusSeconds(1))))
            .andExpect(status().isNoContent)
        assertNull(repository.findAssociation(user))
        // Replay without an association needs no reauthentication.
        mvc.perform(delete(BASE).with(principal(user, authTime = null))).andExpect(status().isNoContent)
    }

    // ---- Domain behavior ----------------------------------------------------------------------------

    @Test
    fun `replacement requires recent authentication and failures preserve the existing association`() {
        val user = owner()
        verify(user, numberA)
        val original = repository.findAssociation(user)!!

        clock.advance(Duration.ofMinutes(30))
        assertCode("PHONE_VERIFICATION_RECENT_AUTHENTICATION_REQUIRED") { service.start(user, stale(), numberB) }
        val attempt = service.start(user, fresh(), numberB).attemptId

        // Mismatched number, stale primary authentication and invalid proof all keep the old association.
        stubProof("mismatch.token.sig", numberA)
        assertCode("PHONE_NUMBER_MISMATCH") { service.complete(user, fresh(), attempt, "mismatch.token.sig") }
        stubProof("replace.token.sig", numberB)
        assertCode("PHONE_VERIFICATION_RECENT_AUTHENTICATION_REQUIRED") { service.complete(user, stale(), attempt, "replace.token.sig") }
        Mockito.`when`(verifier.verify("broken.token.sig")).thenThrow(PhoneVerificationError.proofInvalid())
        assertCode("PHONE_PROOF_INVALID") { service.complete(user, fresh(), attempt, "broken.token.sig") }
        assertContentEquals(original.phoneDigest, repository.findAssociation(user)!!.phoneDigest)

        val replaced = service.complete(user, fresh(), attempt, "replace.token.sig")
        assertEquals("82", replaced.lastDigits)
        assertContentEquals(contactIdentifier(numberB), repository.findAssociation(user)!!.phoneDigest)
        // The released number can now be verified by another account.
        verify(owner(), numberA)
    }

    @Test
    fun `stale attempts cannot restore state after a newer attempt or removal`() {
        val user = owner()
        val older = service.start(user, fresh(), numberA).attemptId
        val newer = service.start(user, fresh(), numberB).attemptId
        stubProof("older.token.sig", numberA)
        assertCode("PHONE_VERIFICATION_ATTEMPT_STALE") { service.complete(user, fresh(), older, "older.token.sig") }

        service.remove(user, fresh())
        stubProof("newer.token.sig", numberB)
        assertCode("PHONE_VERIFICATION_ATTEMPT_STALE") { service.complete(user, fresh(), newer, "newer.token.sig") }
        assertNull(repository.findAssociation(user))

        // Attempts of other owners are indistinguishable from unknown attempts.
        val foreign = service.start(owner(), fresh(), numberA).attemptId
        assertCode("PHONE_VERIFICATION_ATTEMPT_NOT_FOUND") { service.complete(user, fresh(), foreign, "older.token.sig") }
    }

    @Test
    fun `attempt expiry and proof freshness use exact boundaries`() {
        val user = owner()
        val created = clock.instant()
        val attempt = service.start(user, fresh(), numberA).attemptId

        // Expired at equality with created + 10 minutes.
        clock.set(created.plus(Duration.ofMinutes(10)))
        stubProof("late.token.sig", numberA, authenticatedAt = clock.instant())
        assertCode("PHONE_VERIFICATION_ATTEMPT_EXPIRED") { service.complete(user, fresh(), attempt, "late.token.sig") }

        val second = service.start(user, fresh(), numberA).attemptId
        val proofTime = clock.instant()
        // A refreshed token of an old sign-in: freshly issued, but auth_time is 5 minutes old (stale at equality).
        clock.set(proofTime.plus(Duration.ofMinutes(5)))
        stubProof("refreshed.old.sig", numberA, authenticatedAt = proofTime)
        assertCode("PHONE_PROOF_STALE") { service.complete(user, fresh(), second, "refreshed.old.sig") }
        // Provider time too far ahead of the backend clock.
        stubProof("future.token.sig", numberA, authenticatedAt = clock.instant().plusSeconds(61))
        assertCode("PHONE_PROOF_INVALID") { service.complete(user, fresh(), second, "future.token.sig") }
        // One nanosecond before both deadlines succeeds.
        val third = service.start(user, fresh(), numberA).attemptId
        val thirdCreated = clock.instant()
        clock.set(thirdCreated.plus(Duration.ofMinutes(10)).minusNanos(1))
        stubProof("edge.token.sig", numberA, authenticatedAt = clock.instant().minus(Duration.ofMinutes(5)).plusNanos(2))
        assertTrue(service.complete(user, fresh(), third, "edge.token.sig").verified)
    }

    @Test
    fun `consumed authentication events cannot be replayed across attempts, accounts or refreshed tokens`() {
        val event = randomEvent()
        val first = owner()
        val attempt = service.start(first, fresh(), numberA).attemptId
        stubProof("original.token.sig", numberA, subject = "aux-replay", event = event)
        service.complete(first, fresh(), attempt, "original.token.sig")

        // Same account after unlinking, with a refreshed token of the same sign-in (same event key).
        service.remove(first, fresh())
        val again = service.start(first, fresh(), numberA).attemptId
        stubProof("refreshed.token.sig", numberA, subject = "aux-replay", event = event)
        assertCode("PHONE_PROOF_ALREADY_USED") { service.complete(first, fresh(), again, "refreshed.token.sig") }

        // Another account replaying the same event.
        val other = owner()
        val foreign = service.start(other, fresh(), numberA).attemptId
        assertCode("PHONE_PROOF_ALREADY_USED") { service.complete(other, fresh(), foreign, "refreshed.token.sig") }
        assertNull(repository.findAssociation(other))

        // The replay record is kept until auth_time + proof max age + margin, then cleaned up.
        assertEquals(1, countRows("phone_verification_proof_events"))
        clock.advance(Duration.ofMinutes(16))
        service.start(other, fresh(), numberB)
        assertEquals(0, countRows("phone_verification_proof_events"))
    }

    @Test
    fun `primary Reals identities cannot be reused as auxiliary phone identities`() {
        val primary = owner()
        jdbcTemplate.update("update users set firebase_uid = ? where id = ?", "primary-uid", primary)
        val user = owner()
        val attempt = service.start(user, fresh(), numberA).attemptId
        stubProof("linked.token.sig", numberA, subject = "primary-uid")
        assertCode("PHONE_PROOF_IDENTITY_REJECTED") { service.complete(user, fresh(), attempt, "linked.token.sig") }
        assertNull(repository.findAssociation(user))
    }

    @Test
    fun `verification has no periodic expiration and the daily attempt quota is rolling`() {
        val user = owner()
        verify(user, numberA)
        clock.advance(Duration.ofDays(400))
        assertTrue(service.status(user).verified)

        val other = owner()
        val first = clock.instant()
        repeat(6) { service.start(other, fresh(), numberB) }
        val limited = assertFailsWith<PhoneVerificationError> { service.start(other, fresh(), numberB) }
        assertEquals("PHONE_VERIFICATION_RATE_LIMITED", limited.code)
        assertEquals(86_400, limited.retryAfterSeconds)
        clock.set(first.plus(Duration.ofHours(24)))
        service.start(other, fresh(), numberB)
    }

    // ---- Persistence and lifecycle ------------------------------------------------------------------

    @Test
    fun `account deletion reserves the number, invalidates attempts and finalization releases it`() {
        val user = owner()
        verify(user, numberA)
        val pending = service.start(user, fresh(), numberB).attemptId
        userService.deleteUser(user)

        assertFalse(repository.findAttempt(pending)!!.open)
        assertNotNull(repository.findAssociation(user))
        stubProof("pending.token.sig", numberB)
        assertCode("PHONE_VERIFICATION_ATTEMPT_STALE") { service.complete(user, fresh(), pending, "pending.token.sig") }
        assertFailsWith<DomainConflictException> { service.start(user, fresh(), numberB) }

        val claimant = owner()
        val claim = service.start(claimant, fresh(), numberA).attemptId
        stubProof("claim.token.sig", numberA, subject = "aux-claim")
        assertCode("PHONE_NUMBER_ALREADY_ASSOCIATED") { service.complete(claimant, fresh(), claim, "claim.token.sig") }

        userService.reactivateUser(user)
        assertTrue(service.status(user).verified)

        userService.deleteUser(user)
        userService.finalizeAccountDeletionNow(user)
        assertNull(repository.findAssociation(user))
        assertEquals(0, jdbcTemplate.queryForObject("select count(*) from phone_verification_attempts where user_id = ?", Int::class.java, user))
        stubProof("claim.token.sig", numberA, subject = "aux-claim", event = randomEvent())
        assertTrue(service.complete(claimant, fresh(), claim, "claim.token.sig").verified)
    }

    @Test
    fun `concurrent claims of one number assign it to exactly one account`() {
        repeat(5) { round ->
            val number = "+549112345679$round"
            val users = List(4) { owner() }
            val attempts = users.associateWith { service.start(it, fresh(), number).attemptId }
            users.forEachIndexed { index, user ->
                stubProof("race-$round-$index.t.s", number, subject = "aux-race-$round")
            }
            val outcomes = runConcurrently(users.mapIndexed { index, user ->
                Callable { runCatching { service.complete(user, fresh(), attempts.getValue(user), "race-$round-$index.t.s") } }
            })
            assertEquals(1, outcomes.count { it.isSuccess })
            assertTrue(outcomes.filter { it.isFailure }.all {
                (it.exceptionOrNull() as? PhoneVerificationError)?.code == "PHONE_NUMBER_ALREADY_ASSOCIATED"
            })
            assertEquals(1, jdbcTemplate.queryForObject(
                "select count(*) from phone_verifications where phone_digest = ?", Int::class.java, contactIdentifier(number)
            ))
        }
    }

    @Test
    fun `unique digest constraint is the final backstop across uncommitted concurrent writers`() {
        val a = owner()
        val b = owner()
        repository.ensureKeyState(1)
        val digest = contactIdentifier(numberA)
        val inserted = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val holder = pool.submit {
                transactions.executeWithoutResult {
                    insert(a, digest)
                    inserted.countDown()
                    release.await(10, TimeUnit.SECONDS)
                }
            }
            assertTrue(inserted.await(10, TimeUnit.SECONDS))
            val contender = pool.submit(Callable { runCatching { transactions.executeWithoutResult { insert(b, digest) } } })
            Thread.sleep(200) // let the contender block on the uncommitted unique index entry
            release.countDown()
            holder.get(10, TimeUnit.SECONDS)
            assertTrue(contender.get(10, TimeUnit.SECONDS).exceptionOrNull() is DataIntegrityViolationException)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `concurrent completion and removal never leave a removed association behind`() {
        repeat(5) { round ->
            val user = owner()
            val attempt = service.start(user, fresh(), numberA).attemptId
            stubProof("rm-$round.t.s", numberA, subject = "aux-rm-$round")
            runConcurrently(listOf(
                Callable { runCatching { service.complete(user, fresh(), attempt, "rm-$round.t.s") } },
                Callable { runCatching { service.remove(user, fresh()) } }
            ))
            // Either removal ran last (deleting the association) or first (closing the attempt).
            assertNull(repository.findAssociation(user), "association survived a concurrent removal in round $round")
            assertFalse(repository.findAttempt(attempt)!!.open)
        }
    }

    @Test
    fun `incompatible key versions fail closed and cannot bypass uniqueness`() {
        val user = owner()
        verify(user, numberA)
        // Associations exist under key version 1; simulate a deployment configured for another version.
        assertFailsWith<DataIntegrityViolationException> {
            jdbcTemplate.update("update phone_verification_key_state set key_version = 2 where id = 1")
        }
        jdbcTemplate.update("delete from phone_verifications")
        jdbcTemplate.update("update phone_verification_key_state set key_version = 2 where id = 1")
        // Configured version 1 now differs from the stored version 2.
        assertFalse(service.status(user).available)
        assertCode("PHONE_VERIFICATION_UNAVAILABLE") { service.start(user, fresh(), numberA) }
        // The foreign key rejects associations under any other key version even if application checks are bypassed.
        assertFailsWith<DataIntegrityViolationException> { insert(owner(), contactIdentifier(numberB)) }
    }

    // ---- helpers ------------------------------------------------------------------------------------

    private fun owner(): UUID = userService.createUser("phone-${UUID.randomUUID()}@example.invalid").id

    private fun fresh() = PrimaryAuthentication(clock.instant())
    private fun stale() = PrimaryAuthentication(clock.instant().minus(Duration.ofMinutes(5)))

    private fun verify(user: UUID, number: String, subject: String = "aux-${UUID.randomUUID()}") {
        val attempt = service.start(user, fresh(), number).attemptId
        val token = "verify.${UUID.randomUUID()}.sig"
        stubProof(token, number, subject = subject)
        assertTrue(service.complete(user, fresh(), attempt, token).verified)
    }

    private fun stubProof(
        token: String,
        number: String,
        subject: String = "aux-${UUID.randomUUID()}",
        authenticatedAt: Instant = clock.instant(),
        event: ByteArray = randomEvent()
    ) {
        Mockito.doReturn(VerifiedPhonePossession(PhoneVerificationProvider.FIREBASE, number, authenticatedAt, event, subject))
            .`when`(verifier).verify(token)
    }

    private fun randomEvent(): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(UUID.randomUUID().toString().toByteArray())

    private fun insert(user: UUID, digest: ByteArray) =
        repository.insertAssociation(user, digest, 1, "FIREBASE", "AR", "00", clock.instant().atOffset(ZoneOffset.UTC))

    private fun contactIdentifier(number: String): ByteArray {
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(javax.crypto.spec.SecretKeySpec(Base64.getDecoder().decode("MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="), "HmacSHA256"))
        return mac.doFinal("1:$number".toByteArray(Charsets.US_ASCII))
    }

    private fun countRows(table: String): Int = jdbcTemplate.queryForObject("select count(*) from $table", Int::class.java)!!

    private fun assertCode(code: String, block: () -> Unit) {
        assertEquals(code, assertFailsWith<PhoneVerificationError> { block() }.code)
    }

    private fun <T> runConcurrently(tasks: List<Callable<T>>): List<T> {
        val pool = Executors.newFixedThreadPool(tasks.size)
        val ready = CountDownLatch(tasks.size)
        val go = CountDownLatch(1)
        try {
            val futures = tasks.map { task ->
                pool.submit(Callable {
                    ready.countDown()
                    go.await()
                    task.call()
                })
            }
            ready.await()
            go.countDown()
            return futures.map { it.get(30, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun principal(user: UUID, authTime: Instant? = clock.instant()) = authentication(
        UsernamePasswordAuthenticationToken(
            CurrentUserAuthContext(user, "primary-$user", null, true, FirebaseSignInProvider.PASSWORD, authTime),
            null,
            listOf(SimpleGrantedAuthority("ROLE_USER"))
        )
    )

    class MutableClock(@Volatile private var instant: Instant) : Clock() {
        fun set(value: Instant) { instant = value }
        fun advance(duration: Duration) { instant = instant.plus(duration) }
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
        override fun instant(): Instant = instant
    }

    @TestConfiguration
    class ClockConfig {
        @Bean
        @Primary
        fun phoneVerificationTestClock() = MutableClock(Instant.parse("2026-12-01T12:00:00Z"))
    }

    private companion object {
        const val BASE = "/api/me/phone-verification"
    }
}
