package com.reals.backend.integration.postgres

import com.reals.backend.domain.Gender
import com.reals.backend.domain.ActiveEngagementLock
import com.reals.backend.domain.EngagementType
import com.reals.backend.service.engagement.EngagementCapacityPolicy
import com.reals.backend.config.security.authentication.FirebaseSignInProvider
import com.reals.backend.config.security.currentuser.CurrentUserAuthContext
import com.reals.backend.config.security.hasNoStore
import com.reals.backend.repository.PhoneVerificationRepository
import com.reals.backend.service.exception.DomainConflictException
import com.reals.backend.service.phone.PhoneVerificationBenefits
import com.reals.backend.service.phone.PhoneProofVerifier
import com.reals.backend.service.phone.PhoneVerificationError
import com.reals.backend.service.phone.PhoneVerificationProvider
import com.reals.backend.service.phone.PhoneVerificationService
import com.reals.backend.service.phone.TelegramPhoneVerifier
import com.reals.backend.config.security.appcheck.FirebaseAppCheckFilter
import com.reals.backend.service.phone.PhoneEvidenceTime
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
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch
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
@Import(PhoneVerificationPostgresIT.ClockConfig::class, JdbcStatementRecorder.Config::class)
@TestPropertySource(
    properties = [
        "matchmaking.ranking.mode=PROBABILISTIC_WEIGHTED",
        "matchmaking.ranking.verified-phone.mode=ACTIVE",
        "phone-verification.enabled=true",
        "phone-verification.public-badge-enabled=true",
        "phone-verification.telegram-enabled=true",
        "security.app-check.mode=MONITOR",
        "phone-verification.telegram-client-id=123",
        "phone-verification.telegram-client-secret=fixture",
        "phone-verification.telegram-redirect-uri=https://example.invalid/callback",
        "phone-verification.telegram-binding-secret=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
        "phone-verification.active-match-bonus-max=1",
        "shared-contacts.enabled=true",
        "shared-contacts.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=",
        "shared-contacts.key-version=1",
        "phone-verification.daily-attempts=6"
    ]
)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class PhoneVerificationPostgresIT : PostgresITBase() {

    @Autowired lateinit var capacityPolicy: EngagementCapacityPolicy
    @Autowired lateinit var benefits: PhoneVerificationBenefits
    @Autowired lateinit var mvc: MockMvc
    @Autowired lateinit var service: PhoneVerificationService
    @Autowired lateinit var repository: PhoneVerificationRepository
    @Autowired lateinit var clock: MutableClock
    @Autowired lateinit var transactions: TransactionTemplate

    @MockitoBean lateinit var telegram: TelegramPhoneVerifier
    @MockitoBean lateinit var verifier: PhoneProofVerifier

    @Autowired lateinit var phoneRanking: com.reals.backend.service.matching.VerifiedPhoneRanking
    @Autowired lateinit var preferences: com.reals.backend.service.matching.MatchmakingPreferences

    @Test
    fun `phone ranking reads one bounded window and observes current ownership and preferences`() {
        val anchor = owner()
        val partner = owner()
        val window = listOf(partner) + List(99) { UUID.randomUUID() }
        fun weight(statements: Int): Double {
            val (weights, sql) = JdbcStatementRecorder.record { phoneRanking.weights(anchor, window) }
            assertEquals(statements, sql.statementCount)
            return weights.getValue(partner)
        }
        assertEquals(0.0, weight(1))
        assertFalse(preferences.get(anchor).preferVerifiedPhone)
        val path = "/api/me/matchmaking-preferences"
        mvc.perform(get(path).with(principal(anchor))).andExpect(status().isOk)
            .andExpect(jsonPath("$.verifiedPhonePreferenceAvailable").value(true))
            .andExpect(jsonPath("$.ownerPhoneVerified").value(false))
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(path)
            .with(principal(anchor)).contentType(MediaType.APPLICATION_JSON).content("""{"preferVerifiedPhone":true}"""))
            .andExpect(status().isConflict).andExpect(jsonPath("$.code").value("PHONE_VERIFICATION_REQUIRED"))
        assertTrue(service.status(anchor).verifiedPhoneRankingBenefitAvailable)
        verify(anchor, numberB)
        repeat(2) {
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(path)
                .with(principal(anchor)).contentType(MediaType.APPLICATION_JSON).content("""{"preferVerifiedPhone":true}"""))
                .andExpect(status().isOk).andExpect(hasNoStore())
                .andExpect(jsonPath("$.verifiedPhonePreferenceAvailable").value(true))
                .andExpect(jsonPath("$.ownerPhoneVerified").value(true))
                .andExpect(jsonPath("$.preferVerifiedPhone").value(true))
        }
        assertEquals(0.0, weight(2))
        verify(partner, numberA)
        assertEquals(kotlin.math.ln1p(0.5), weight(2))
        preferences.update(partner, true)
        assertEquals(2 * kotlin.math.ln1p(0.5), weight(2))
        service.remove(partner, fresh())
        assertEquals(0.0, weight(2))
        assertTrue(preferences.get(partner).preferVerifiedPhone)
        assertFalse(preferences.get(partner).ownerPhoneVerified)
        assertFailsWith<DomainConflictException> { preferences.update(partner, true) }
        verify(partner, numberA)
        assertEquals(2 * kotlin.math.ln1p(0.5), weight(2))
        preferences.update(partner, false)
        assertEquals(kotlin.math.ln1p(0.5), weight(2))
        preferences.update(partner, true)
        service.remove(partner, fresh())
        assertFalse(preferences.update(partner, false).preferVerifiedPhone)
        assertEquals(0.0, weight(2))
        userService.deleteUser(anchor)
        assertFailsWith<DomainConflictException> { preferences.update(anchor, false) }
        userService.reactivateUser(anchor)
        assertTrue(preferences.get(anchor).preferVerifiedPhone)
        userService.deleteUser(anchor)
        userService.finalizeAccountDeletionNow(anchor)
        assertFalse(preferences.get(anchor).preferVerifiedPhone)
    }

    @Test
    fun `verified incompatible blocked and penalized candidates leave ordinary unverified partners eligible`() {
        fun participant(label: String, gender: Gender, target: Gender) =
            createActiveProfile("$label@example.invalid", label, gender, setOf(target))
        val anchor = participant("Anchor", Gender.FEMALE, Gender.MALE)
        val incompatible = participant("Incompatible", Gender.FEMALE, Gender.MALE)
        val blocked = participant("Blocked", Gender.MALE, Gender.FEMALE)
        val penalized = participant("Penalized", Gender.MALE, Gender.FEMALE)
        val eligible = listOf(participant("First", Gender.MALE, Gender.FEMALE),
            participant("Second", Gender.MALE, Gender.FEMALE))
        verify(anchor, "+5491123456784")
        preferences.update(anchor, true)
        verify(incompatible, numberA)
        verify(blocked, numberB)
        verify(penalized, "+5491123456783")
        (listOf(anchor, incompatible, blocked, penalized) + eligible).forEach { enqueueForMatchmaking(it) }
        jdbcTemplate.update("""
            insert into user_blocks (id, blocker_user_id, blocked_user_id, source, created_at)
            values (?, ?, ?, 'MANUAL', now())
        """.trimIndent(), UUID.randomUUID(), blocked, anchor)
        jdbcTemplate.update("""
            insert into penalties (id, user_id, reason, type, expires_at, active, created_at)
            values (?, ?, 'fixture', 'TEMPORARY_BAN', now() + interval '1 year', true, now())
        """.trimIndent(), UUID.randomUUID(), penalized)
        assertEquals(1, matchmakingProcessorService.process(maxPairsPerRun = 1).matchesCreated)
        val match = matchRepository.findAll().single()
        assertTrue(anchor in setOf(match.userAId, match.userBId))
        assertEquals(1, eligible.count { it == match.userAId || it == match.userBId })
    }

    @Test
    fun phoneRankingUsesCurrentKeyIndependentlyOfBadgeAndCapacity(
        @Autowired keys: com.reals.backend.config.SharedContactsProperties,
        @Autowired verifierProvider: com.reals.backend.service.phone.PhoneProofProviders,
        @Autowired jdbc: org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate,
        @Autowired saved: com.reals.backend.repository.MatchmakingPreferenceRepository,
        @Autowired rankingConfig: com.reals.backend.config.MatchmakingRankingProperties
    ) {
        val anchor = owner()
        val partner = owner()
        verify(anchor, "+5491123456784")
        preferences.update(anchor, true)
        verify(partner, numberA)
        for (badge in listOf(false, true)) for (capacity in 0..1) {
            val settings = com.reals.backend.config.PhoneVerificationProperties(
                enabled = true, publicBadgeEnabled = badge, activeMatchBonusMax = capacity
            )
            val reader = PhoneVerificationBenefits(settings, keys, verifierProvider, jdbc)
            val ranking = com.reals.backend.service.matching.VerifiedPhoneRanking(rankingConfig, saved, reader,
                io.micrometer.core.instrument.simple.SimpleMeterRegistry())
            assertEquals(kotlin.math.ln1p(0.5), ranking.weights(anchor, listOf(partner, UUID.randomUUID()))[partner])
        }
        service.remove(partner, fresh())
        service.remove(anchor, fresh())
        jdbcTemplate.update("update phone_verification_key_state set key_version = 2")
        assertFalse(preferences.get(anchor).verifiedPhonePreferenceAvailable)
        assertTrue(preferences.get(anchor).preferVerifiedPhone)
        assertFailsWith<DomainConflictException> { preferences.update(anchor, true) }
        assertFalse(preferences.update(anchor, false).preferVerifiedPhone)
    }

    @Test
    fun `removal and preference enablement serialize on the owner`() {
        val user = owner()
        verify(user, numberA)
        val results = runConcurrently(listOf(
            Callable { service.remove(user, fresh()); false },
            Callable {
                try {
                    preferences.update(user, true).preferVerifiedPhone
                } catch (e: DomainConflictException) {
                    assertEquals("PHONE_VERIFICATION_REQUIRED", e.code.name)
                    false
                }
            }
        ))
        val settings = preferences.get(user)
        assertFalse(settings.ownerPhoneVerified)
        assertEquals(results.last(), settings.preferVerifiedPhone)
    }

    private val numberA = "+5491123456781"
    private val numberB = "+5491123456782"

    @BeforeEach
    fun resetPhoneState() {
        clock.set(Instant.parse("2026-12-01T12:00:00Z"))
        jdbcTemplate.execute("TRUNCATE TABLE phone_verification_proof_events, phone_verification_attempts, phone_verifications, phone_verification_key_state")
    }

    @Test
    fun `partner badges track current possession without revealing first chat details`() {
        val pair = createMatchWithFirstChat()
        val path = "/api/matches/${pair.matchId}/chat"
        verify(pair.userBId, numberA)
        val (badges, recording) = JdbcStatementRecorder.record {
            benefits.badges(listOf(pair.userAId, pair.userBId, pair.userBId))
        }
        assertEquals(setOf(pair.userBId), badges)
        assertEquals(1, recording.statementCount)
        mvc.perform(get(path).with(principal(pair.userAId)))
            .andExpect(status().isOk)
            .andExpect(hasNoStore())
            .andExpect(jsonPath("$.partner.phoneVerified").value(true))
            .andExpect(jsonPath("$.partner.length()").value(4))
        mvc.perform(get(path).with(principal(pair.userBId)))
            .andExpect(jsonPath("$.partner.phoneVerified").value(false))
        verify(pair.userBId, numberB)
        mvc.perform(get("/api/me/profile").with(principal(pair.userBId)))
            .andExpect(jsonPath("$.phoneVerified").value(true))
        mvc.perform(get("/api/me/bootstrap").with(principal(pair.userBId)))
            .andExpect(jsonPath("$.profile.phoneVerified").value(true))
        mvc.perform(patch("/api/me/profile")
            .with(principal(pair.userBId)).contentType(MediaType.APPLICATION_JSON).content("""{"bio":"Updated bio"}"""))
            .andExpect(jsonPath("$.phoneVerified").value(true))
        service.remove(pair.userBId, fresh())
        mvc.perform(get(path).with(principal(pair.userAId)))
            .andExpect(jsonPath("$.partner.phoneVerified").value(false))
    }

    @Test
    fun `one bonus slot serializes competing admissions and survives removal as an existing match`() {
        val user = createMatchWithFirstChat().userAId
        val now = clock.instant().atOffset(ZoneOffset.UTC)
        val baseline = capacityPolicy.capacityFor(user, now)
        val matchType = EngagementType.MATCH
        repeat(baseline.matchCap - 1) {
            lockRepository.save(ActiveEngagementLock(userId = user, engagementId = UUID.randomUUID(), engagementType = matchType))
        }
        assertFailsWith<DomainConflictException> { enqueueForMatchmaking(user) }
        verify(user, numberA)
        assertEquals(baseline.copy(matchCap = baseline.matchCap + 1), capacityPolicy.capacityFor(user, now))
        enqueueForMatchmaking(user)
        service.remove(user, fresh())
        matchmakingService.removeAdmissionCappedQueueEntries(user, owner())
        assertFalse(matchmakingQueueRepository.existsByUserId(user))
        verify(user, numberB)
        enqueueForMatchmaking(user)
        val partners = listOf(owner(), owner())
        val results = runConcurrently(partners.map { partner ->
            Callable { runCatching { matchService.createMatch(user, partner) } }
        })
        assertEquals(1, results.count { it.isSuccess })
        assertEquals("ACTIVE_MATCH_LIMIT_REACHED", (results.single { it.isFailure }.exceptionOrNull() as DomainConflictException).code.name)
        val match = results.single { it.isSuccess }.getOrThrow()
        service.remove(user, fresh())
        assertEquals(baseline, capacityPolicy.capacityFor(user, now))
        assertTrue(matchRepository.existsById(match.id))
        assertEquals(baseline.matchCap + 1, lockRepository.countByUserIdAndEngagementType(user, matchType))
        assertFailsWith<DomainConflictException> { enqueueForMatchmaking(user) }
    }

    @Test
    fun `visual badge uses partner identity and honors visual access controls`() {
        val pair = createMatchInVisualPhase()
        val path = "/api/matches/${pair.matchId}/visual-profile"
        verify(pair.userBId, numberA)
        mvc.perform(get(path).with(principal(pair.userAId)))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.phoneVerified").value(true))
            .andExpect(jsonPath("$.verifiedAt").doesNotExist())
            .andExpect(jsonPath("$.lastDigits").doesNotExist())
        mvc.perform(get(path).with(principal(owner())))
            .andExpect(status().isForbidden)
            .andExpect(jsonPath("$.phoneVerified").doesNotExist())
        mvc.perform(post("/api/matches/${pair.matchId}/block").with(principal(pair.userAId)))
            .andExpect(status().isCreated)
        mvc.perform(get(path).with(principal(pair.userBId)))
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.phoneVerified").doesNotExist())
    }

    @Test
    fun `an effective ban prevents a verified account from entering a match`() {
        val user = createMatchWithFirstChat().userAId
        verify(user, numberA)
        penaltyService.createTemporaryPenalty(user, "fixture", Duration.ofHours(1))
        assertEquals("ACTIVE_PENALTY", assertFailsWith<DomainConflictException> { enqueueForMatchmaking(user) }.code.name)
        assertEquals("ACTIVE_PENALTY", assertFailsWith<DomainConflictException> { matchService.createMatch(user, owner()) }.code.name)
    }

    @Test
    fun `approved connection keeps guarded partner badge access`() {
        val pair = createConnectionInSchedulingPhase()
        verify(pair.userBId, numberA)
        mvc.perform(get("/api/matches/${pair.matchId}/visual-profile").with(principal(pair.userAId)))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.phoneVerified").value(true))
    }

    // ---- HTTP contract ------------------------------------------------------------------------------

    @Test
    fun `owner verifies a number through the HTTP contract without persisting plaintext or tokens`() {
        val user = owner()
        mvc.perform(get(BASE).with(principal(user)))
            .andExpect(status().isOk)
            .andExpect(hasNoStore())
            .andExpect(jsonPath("$.available").value(true))
            .andExpect(jsonPath("$.publicBadgeEnabled").value(true))
            .andExpect(jsonPath("$.activeMatchBonusMax").value(1))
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
    fun `redundant starts preserve the verified association and pending replacement`() {
        val user = owner()
        verify(user, numberA)
        val original = repository.findAssociation(user)!!
        clock.advance(Duration.ofMinutes(1))
        val pending = service.start(user, fresh(), numberB).attemptId
        Mockito.clearInvocations(verifier)

        assertCode("PHONE_VERIFICATION_RECENT_AUTHENTICATION_REQUIRED") { service.start(user, stale(), numberA) }
        for (number in listOf(numberA, "+54 9 11 2345-6781")) {
            mvc.perform(
                post("$BASE/attempts").with(principal(user)).contentType(MediaType.APPLICATION_JSON)
                    .content("""{"phoneNumber":"$number"}""")
            ).andExpect(status().isConflict)
                .andExpect(hasNoStore())
                .andExpect(jsonPath("$.code").value("PHONE_NUMBER_ALREADY_VERIFIED"))
                .andExpect(jsonPath("$.message").value("This phone number is already verified for this account"))
        }

        val current = repository.findAssociation(user)!!
        assertContentEquals(original.phoneDigest, current.phoneDigest)
        assertEquals(original.verifiedAt, current.verifiedAt)
        assertTrue(repository.findAttempt(pending)!!.open)
        assertEquals(2, countRows("phone_verification_attempts"))
        Mockito.verifyNoInteractions(verifier)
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
        val saved = preferences.update(user, true)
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

        assertEquals(saved, preferences.get(user))
        val replaced = service.complete(user, fresh(), attempt, "replace.token.sig")
        assertEquals(saved, preferences.get(user))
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
        verify(b, numberB)
        val attempt = telegramStart(b, null)
        Mockito.doReturn(issuance(numberA)).`when`(telegram).exchange(b, attempt, "code")
        val eventsBefore = countRows("phone_verification_proof_events")
        val digest = contactIdentifier(numberA)
        val inserted = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val holder = pool.submit {
                transactions.executeWithoutResult {
                    insert(a, digest)
                    inserted.countDown()
                    check(release.await(30, TimeUnit.SECONDS))
                }
            }
            assertTrue(inserted.await(30, TimeUnit.SECONDS))
            val contender = pool.submit(Callable { runCatching { service.completeTelegram(b, fresh(), attempt, "code", "state") } })
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            while (blockedOnLock() == 0) {
                check(!contender.isDone && System.nanoTime() < deadline) { "Expected competing number claim to wait on uniqueness" }
                Thread.onSpinWait()
            }
            release.countDown()
            holder.get(30, TimeUnit.SECONDS)
            assertEquals("PHONE_NUMBER_ALREADY_ASSOCIATED",
                (contender.get(30, TimeUnit.SECONDS).exceptionOrNull() as? PhoneVerificationError)?.code)
            assertContentEquals(contactIdentifier(numberB), repository.findAssociation(b)!!.phoneDigest)
            assertEquals(eventsBefore, countRows("phone_verification_proof_events"))
            assertCode("PHONE_VERIFICATION_ATTEMPT_STALE") { service.completeTelegram(b, fresh(), attempt, "code", "state") }
        } finally {
            release.countDown()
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
        assertFalse(service.status(user).publicBadgeEnabled)
        assertEquals(0, service.status(user).activeMatchBonusMax)
        assertCode("PHONE_VERIFICATION_UNAVAILABLE") { service.start(user, fresh(), numberA) }
        // The foreign key rejects associations under any other key version even if application checks are bypassed.
        assertFailsWith<DataIntegrityViolationException> { insert(owner(), contactIdentifier(numberB)) }
    }

    // ---- R1: authoritative time is read after the locks are held --------------------------------------

    @Test
    fun `completion waiting for the user lock is judged expired when the clock crosses the attempt deadline`() {
        val user = owner()
        val created = clock.instant()
        val attempt = service.start(user, fresh(), numberA).attemptId
        stubProof("wait-expiry.t.s", numberA, authenticatedAt = created)
        clock.set(created.plus(Duration.ofMinutes(4)))
        val primary = fresh()

        val outcome = whileUserLockHeld(user, cross = { clock.set(created.plus(Duration.ofMinutes(10))) }) {
            service.complete(user, primary, attempt, "wait-expiry.t.s")
        }

        assertEquals("PHONE_VERIFICATION_ATTEMPT_EXPIRED", (outcome.exceptionOrNull() as PhoneVerificationError).code)
        assertNull(repository.findAssociation(user))
    }

    @Test
    fun `completion waiting for the user lock is judged stale when the clock crosses the proof freshness deadline`() {
        val user = owner()
        val created = clock.instant()
        val attempt = service.start(user, fresh(), numberA).attemptId
        stubProof("wait-fresh.t.s", numberA, authenticatedAt = created)
        clock.set(created.plus(Duration.ofMinutes(4)))
        val primary = fresh()

        val outcome = whileUserLockHeld(user, cross = { clock.set(created.plus(Duration.ofMinutes(5))) }) {
            service.complete(user, primary, attempt, "wait-fresh.t.s")
        }

        assertEquals("PHONE_PROOF_STALE", (outcome.exceptionOrNull() as PhoneVerificationError).code)
        assertTrue(repository.findAttempt(attempt)!!.open)
    }

    @Test
    fun `removal waiting for the user lock requires reauthentication once the primary sign-in ages out`() {
        val user = owner()
        verify(user, numberA)
        val signedInAt = clock.instant()
        clock.set(signedInAt.plus(Duration.ofMinutes(4)))

        val outcome = whileUserLockHeld(user, cross = { clock.set(signedInAt.plus(Duration.ofMinutes(5))) }) {
            service.remove(user, PrimaryAuthentication(signedInAt))
        }

        assertEquals("PHONE_VERIFICATION_RECENT_AUTHENTICATION_REQUIRED", (outcome.exceptionOrNull() as PhoneVerificationError).code)
        assertNotNull(repository.findAssociation(user))
    }

    @Test
    fun `start waiting for the user lock sees the rolling quota reopen and stamps the post-lock time`() {
        val user = owner()
        val first = clock.instant()
        repeat(6) { service.start(user, fresh(), numberB) }
        clock.set(first.plus(Duration.ofHours(24)).minusSeconds(1))
        assertCode("PHONE_VERIFICATION_RATE_LIMITED") { service.start(user, fresh(), numberB) }
        val reopened = first.plus(Duration.ofHours(24))

        val outcome = whileUserLockHeld(user, cross = { clock.set(reopened) }) {
            service.start(user, PrimaryAuthentication(reopened), numberB)
        }

        val started = outcome.getOrThrow()
        assertEquals(reopened.atOffset(ZoneOffset.UTC), started.serverTime)
        assertEquals(reopened.plus(Duration.ofMinutes(10)).atOffset(ZoneOffset.UTC), started.expiresAt)
        assertEquals(reopened, repository.findAttempt(started.attemptId)!!.createdAt.toInstant())
    }

    @Test
    fun `start waiting for the user lock evaluates the effective ban at the post-lock time`() {
        val user = owner()
        val banned = clock.instant()
        penaltyService.createTemporaryPenalty(user, "phone verification lock test", Duration.ofMinutes(2), now = banned.atOffset(ZoneOffset.UTC))
        clock.set(banned.plus(Duration.ofMinutes(1)))
        assertFailsWith<DomainConflictException> { service.start(user, fresh(), numberA) }

        val outcome = whileUserLockHeld(user, cross = { clock.set(banned.plus(Duration.ofMinutes(3))) }) {
            service.start(user, fresh(), numberA)
        }

        assertTrue(outcome.isSuccess, outcome.exceptionOrNull()?.toString())
    }

    @Test
    fun `verification timestamp is the time after acquiring the locks`() {
        val user = owner()
        val created = clock.instant()
        val attempt = service.start(user, fresh(), numberA).attemptId
        stubProof("wait-stamp.t.s", numberA, authenticatedAt = created)
        clock.set(created.plus(Duration.ofMinutes(1)))
        val decided = created.plus(Duration.ofMinutes(2))

        val outcome = whileUserLockHeld(user, cross = { clock.set(decided) }) {
            service.complete(user, PrimaryAuthentication(decided), attempt, "wait-stamp.t.s")
        }

        assertEquals(decided.atOffset(ZoneOffset.UTC), outcome.getOrThrow().verifiedAt)
        assertEquals(decided, repository.findAssociation(user)!!.verifiedAt.toInstant())
    }

    // ---- R2: provider authentication must not predate the attempt -------------------------------------

    @Test
    fun `phone authentication predating the attempt beyond precision and skew tolerance is stale`() {
        // Attempt created at a fractional second; tolerance is floorToSecond(created_at) - 60 s.
        val created = Instant.parse("2026-12-01T12:00:00.700Z")
        clock.set(created)
        val floor = Instant.parse("2026-12-01T12:00:00Z")

        fun outcome(number: String, authenticatedAt: Instant): Result<*> {
            val user = owner()
            clock.set(created)
            val attempt = service.start(user, fresh(), number).attemptId
            val token = "predate.${UUID.randomUUID()}.sig"
            stubProof(token, number, authenticatedAt = authenticatedAt)
            clock.set(created.plusSeconds(30))
            return runCatching { service.complete(user, fresh(), attempt, token) }
        }

        // 61 s before the floored creation second: fresh by age, but earlier than the attempt allows.
        assertEquals("PHONE_PROOF_STALE",
            (outcome("+5491123456701", floor.minusSeconds(61)).exceptionOrNull() as PhoneVerificationError).code)
        // Exactly at the tolerance boundary: accepted.
        assertTrue(outcome("+5491123456702", floor.minusSeconds(60)).isSuccess)
        // Seconds precision: auth_time truncated below the fractional creation time is accepted.
        assertTrue(outcome("+5491123456703", floor).isSuccess)
        // After the attempt started.
        assertTrue(outcome("+5491123456704", created.plusSeconds(20).truncatedTo(java.time.temporal.ChronoUnit.SECONDS)).isSuccess)
    }

    @Test
    fun `predating rejection preserves the attempt and does not consume the event`() {
        val user = owner()
        val created = clock.instant()
        val old = randomEvent()
        val attempt = service.start(user, fresh(), numberA).attemptId
        stubProof("old.sign.in", numberA, authenticatedAt = created.minusSeconds(120), event = old)
        assertCode("PHONE_PROOF_STALE") { service.complete(user, fresh(), attempt, "old.sign.in") }
        assertTrue(repository.findAttempt(attempt)!!.open)
        assertEquals(0, countRows("phone_verification_proof_events"))
        stubProof("new.sign.in", numberA, authenticatedAt = created)
        assertTrue(service.complete(user, fresh(), attempt, "new.sign.in").verified)
    }

    @Test
    fun telegramMigrationUpgradesExistingAttempts() {
        transactions.executeWithoutResult { tx ->
            jdbcTemplate.execute("create schema upgrade_fixture")
            jdbcTemplate.execute("set local search_path to upgrade_fixture")
            jdbcTemplate.execute("create table users(id uuid primary key)")
            fun migrate(name: String) {
                val sql = requireNotNull(javaClass.getResource("/db/migration/$name")).readText()
                jdbcTemplate.execute(sql)
            }
            migrate("V53__phone_verification.sql")
            val owner = UUID.randomUUID()
            jdbcTemplate.update("insert into users values (?)", owner)
            jdbcTemplate.update("""insert into phone_verification_attempts
                (id,user_id,open_owner_id,phone_digest,key_version,created_at,expires_at)
                values (?,?,?,?,1,now(),now()+interval '10 minutes')""", UUID.randomUUID(), owner, owner, ByteArray(32))
            migrate("V55__telegram_phone_verification.sql")
            migrate("V56__numberless_telegram_attempts.sql")
            assertEquals("FIREBASE", jdbcTemplate.queryForObject("select provider from phone_verification_attempts", String::class.java))
            assertFailsWith<DataIntegrityViolationException> { jdbcTemplate.update("update phone_verification_attempts set phone_digest = null") }
            tx.setRollbackOnly()
        }
    }

    private fun telegramStart(user: UUID, number: String?): UUID {
        Mockito.doReturn("https://oauth.telegram.org/auth?fixture").`when`(telegram)
            .authorizationUrl(Mockito.eq(user) ?: user, Mockito.any(UUID::class.java) ?: user)
        return service.startTelegram(user, fresh(), number).attemptId
    }

    private fun issuance(number: String, issuedAt: Instant = clock.instant()) = VerifiedPhonePossession(
        PhoneEvidenceTime.TelegramIssuance(issuedAt, issuedAt.plusSeconds(600)), number, randomEvent(), "fixture"
    )

    @Test
    fun signedArgentineMobileCanonicalizesOnlyForTelegramAndPreservesSameAssociation() {
        val user = owner()
        val missingNine = numberA.replaceFirst("+549", "+54")
        verify(user, numberA)
        val original = service.status(user)
        clock.advance(Duration.ofSeconds(10))
        val attempt = telegramStart(user, null)
        assertNull(repository.findAttempt(attempt)!!.phoneDigest)
        Mockito.doReturn(issuance(missingNine)).`when`(telegram).exchange(user, attempt, "code")
        val completed = service.completeTelegram(user, fresh(), attempt, "code", "state")
        assertEquals(original.verifiedAt, completed.verifiedAt)
        assertEquals(PhoneVerificationProvider.FIREBASE, completed.provider)
        assertCode("PHONE_VERIFICATION_ATTEMPT_STALE") { service.completeTelegram(user, fresh(), attempt, "code", "state") }

        val other = owner()
        val bound = telegramStart(other, numberA)
        Mockito.doReturn(issuance(missingNine)).`when`(telegram).exchange(other, bound, "code")
        assertCode("PHONE_NUMBER_ALREADY_ASSOCIATED") { service.completeTelegram(other, fresh(), bound, "code", "state") }
        service.remove(user, fresh())
        // A Firebase fixed-line spelling is a distinct association, even when the national digits coincide.
        verify(user, missingNine)
        val retry = telegramStart(other, numberA)
        Mockito.doReturn(issuance(missingNine)).`when`(telegram).exchange(other, retry, "code")
        service.completeTelegram(other, fresh(), retry, "code", "state")
        assertContentEquals(contactIdentifier(numberA), repository.findAssociation(other)!!.phoneDigest)
    }

    @Test
    fun preexistingTelegramDigestRemainsReservedWithoutRewritingTheAssociation() {
        val user = owner()
        val other = owner()
        val old = numberA.replaceFirst("+549", "+54")
        repository.ensureKeyState(1)
        repository.insertAssociation(user, contactIdentifier(old), 1, "TELEGRAM", "AR", old.takeLast(2), clock.instant().atOffset(ZoneOffset.UTC))
        val bound = service.start(other, fresh(), numberA)
        stubProof("legacy.t.s", numberA)
        assertCode("PHONE_NUMBER_ALREADY_ASSOCIATED") { service.complete(other, fresh(), bound.attemptId, "legacy.t.s") }
        val pending = telegramStart(user, null)
        Mockito.doReturn(issuance(old)).`when`(telegram).exchange(user, pending, "code")
        service.completeTelegram(user, fresh(), pending, "code", "state")
        assertContentEquals(contactIdentifier(old), repository.findAssociation(user)!!.phoneDigest)
    }

    @Test
    fun telegramAcceptsInternationalGeographicNumbersAndRejectsInvalidClaims() {
        val user = owner()
        val international = "+12025550123"
        assertCode("PHONE_NUMBER_UNSUPPORTED_COUNTRY") { service.start(user, fresh(), international) }
        val bound = telegramStart(user, international)
        Mockito.doReturn(issuance(international)).`when`(telegram).exchange(user, bound, "code")
        assertEquals("US", service.completeTelegram(user, fresh(), bound, "code", "state").countryCode)
        for ((claim, error) in listOf("+80012345678" to "PHONE_NUMBER_UNSUPPORTED_COUNTRY", "+5411" to "PHONE_PROOF_INVALID",
            "+54091123456781" to "PHONE_PROOF_INVALID")) {
            val attempt = telegramStart(user, null)
            Mockito.doReturn(issuance(claim)).`when`(telegram).exchange(user, attempt, "code")
            assertCode(error) { service.completeTelegram(user, fresh(), attempt, "code", "state") }
        }
        assertContentEquals(contactIdentifier(international), repository.findAssociation(user)!!.phoneDigest)
    }

    @Test
    fun telegramReplacesFirebaseWithSameBenefitsAndSharedUniqueness() {
        val user = owner()
        val other = owner()
        verify(user, numberA)
        val attempt = telegramStart(user, null)
        assertCode("PHONE_VERIFICATION_ATTEMPT_NOT_FOUND") { service.complete(user, fresh(), attempt, "wrong.route") }
        assertCode("PHONE_VERIFICATION_ATTEMPT_NOT_FOUND") { service.completeTelegram(other, fresh(), attempt, "code", "state") }
        Mockito.doReturn(issuance(numberB)).`when`(telegram).exchange(user, attempt, "code")
        val results = runConcurrently(List(2) { Callable {
            runCatching { service.completeTelegram(user, fresh(), attempt, "code", "state") }
        } })
        assertEquals(1, results.count { it.isSuccess })
        Mockito.verify(telegram).exchange(user, attempt, "code")
        assertEquals(PhoneVerificationProvider.TELEGRAM, service.status(user).provider)
        assertTrue(benefits.badge(user))
        assertEquals(setOf(user), benefits.bonusRecipients(listOf(user)))
        verify(other, numberA)
        preferences.update(other, true)
        assertEquals(kotlin.math.ln1p(0.5), phoneRanking.weights(other, listOf(user, UUID.randomUUID()))[user])
        val duplicate = service.start(other, fresh(), numberB)
        stubProof("duplicate.t.s", numberB)
        assertCode("PHONE_NUMBER_ALREADY_ASSOCIATED") { service.complete(other, fresh(), duplicate.attemptId, "duplicate.t.s") }
        assertContentEquals(contactIdentifier(numberA), repository.findAssociation(other)!!.phoneDigest)
        service.remove(user, fresh())
        assertFalse(benefits.isVerified(user))
    }

    @Test
    fun failedOrInvalidatedExchangePreservesAssociation() {
        val user = owner()
        verify(user, numberA)
        val attempt = telegramStart(user, numberB)
        Mockito.doThrow(PhoneVerificationError.providerUnavailable()).`when`(telegram).exchange(user, attempt, "code")
        assertCode("PHONE_VERIFICATION_PROVIDER_UNAVAILABLE") { service.completeTelegram(user, fresh(), attempt, "code", "state") }
        assertCode("PHONE_VERIFICATION_ATTEMPT_STALE") { service.completeTelegram(user, fresh(), attempt, "code", "state") }
        assertContentEquals(contactIdentifier(numberA), repository.findAssociation(user)!!.phoneDigest)
        val newer = telegramStart(user, numberB)
        Mockito.doAnswer {
            assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())
            service.remove(user, fresh())
            issuance(numberB)
        }.`when`(telegram).exchange(user, newer, "code")
        assertCode("PHONE_VERIFICATION_ATTEMPT_STALE") { service.completeTelegram(user, fresh(), newer, "code", "state") }
        assertNull(repository.findAssociation(user))
    }

    @Test
    fun telegramRechecksExpiryAndPrimaryAuthenticationAfterExchange() {
        val user = owner()
        verify(user, numberA)
        val primary = fresh()
        val attempt = telegramStart(user, numberB)
        Mockito.doAnswer {
            clock.advance(Duration.ofMinutes(5))
            issuance(numberB)
        }.`when`(telegram).exchange(user, attempt, "code")
        assertCode("PHONE_VERIFICATION_RECENT_AUTHENTICATION_REQUIRED") {
            service.completeTelegram(user, primary, attempt, "code", "state")
        }
        val next = telegramStart(user, numberB)
        Mockito.doAnswer {
            clock.advance(Duration.ofMinutes(10))
            issuance(numberB)
        }.`when`(telegram).exchange(user, next, "code")
        assertCode("PHONE_VERIFICATION_ATTEMPT_EXPIRED") { service.completeTelegram(user, fresh(), next, "code", "state") }
        assertContentEquals(contactIdentifier(numberA), repository.findAssociation(user)!!.phoneDigest)
    }

    @Test
    fun telegramFloorAndSkewBoundariesAndSignedNumberMismatch() {
        val user = owner()
        clock.advance(Duration.ofMillis(400))
        val floor = clock.instant().truncatedTo(java.time.temporal.ChronoUnit.SECONDS)
        fun complete(offset: Long, phone: String): Boolean {
            val attempt = telegramStart(user, numberA)
            Mockito.doReturn(issuance(phone, floor.plusSeconds(offset))).`when`(telegram).exchange(user, attempt, "code")
            return service.completeTelegram(user, fresh(), attempt, "code", "state").verified
        }
        assertCode("PHONE_PROOF_STALE") { complete(-31, numberA) }
        assertCode("PHONE_PROOF_INVALID") { complete(31, numberA) }
        assertCode("PHONE_NUMBER_MISMATCH") { complete(-29, numberB) }
        assertTrue(complete(-30, numberA))
        service.remove(user, fresh())
        assertTrue(complete(30, numberA))
    }

    @Test
    fun telegramHttpRequiresAppCheckAndExactBody() {
        val user = owner()
        val path = "$BASE/telegram/attempts"
        fun request(url: String, body: String) = post(url).with(principal(user)).contentType(MediaType.APPLICATION_JSON).content(body)
        mvc.perform(request(path, """{"phoneNumber":"$numberA"}""")).andExpect(status().isUnauthorized)
        Mockito.doReturn("https://oauth.telegram.org/auth?fixture").`when`(telegram)
            .authorizationUrl(Mockito.eq(user) ?: user, Mockito.any(UUID::class.java) ?: user)
        for (bad in listOf("null", "[]", """{"phoneNumber":null}""", """{"phoneNumber":""}""", """{"other":1}""", "{} {}")) {
            mvc.perform(request(path, bad).requestAttr(FirebaseAppCheckFilter.VALID_APP_ID_ATTRIBUTE, "fixture"))
                .andExpect(status().isBadRequest)
        }
        mvc.perform(request(path, """{"phoneNumber":"$numberA"}""").requestAttr(FirebaseAppCheckFilter.VALID_APP_ID_ATTRIBUTE, "fixture"))
            .andExpect(status().isCreated)
        val result = mvc.perform(request(path, "{}")
            .requestAttr(FirebaseAppCheckFilter.VALID_APP_ID_ATTRIBUTE, "fixture"))
            .andExpect(status().isCreated).andExpect(hasNoStore())
            .andExpect(jsonPath("$.authorizationUrl").value("https://oauth.telegram.org/auth?fixture"))
            .andExpect(jsonPath("$.serverTime").isString).andExpect(jsonPath("$.expiresAt").isString).andReturn()
        val id = UUID.fromString(tools.jackson.databind.ObjectMapper().readTree(result.response.contentAsByteArray)
            .get("attemptId").asString())
        Mockito.doReturn(issuance(numberA)).`when`(telegram).exchange(user, id, "code")
        mvc.perform(request("$path/$id/completion", """{"state":"${"x".repeat(43)}","code":"code"}""")
            .requestAttr(FirebaseAppCheckFilter.VALID_APP_ID_ATTRIBUTE, "fixture"))
            .andExpect(status().isOk).andExpect(hasNoStore()).andExpect(jsonPath("$.verified").value(true))
            .andExpect(jsonPath("$.provider").value("TELEGRAM")).andExpect(jsonPath("$.availableProviders[1]").value("TELEGRAM"))
        val complete = "$path/${UUID.randomUUID()}/completion"
        val state = "x".repeat(43)
        for (body in listOf("""{"code":"x","state":"$state","extra":1}""", """{"code":"x","code":"y","state":"$state"}""",
            """{"state":"$state","code":true}""", """{"code":"x","state":"$state"} {}""", """{"code":"x"}""")) {
            mvc.perform(request(complete, body).requestAttr(FirebaseAppCheckFilter.VALID_APP_ID_ATTRIBUTE, "fixture"))
                .andExpect(status().isBadRequest)
        }
        mvc.perform(request(complete, "x".repeat(8193)).requestAttr(FirebaseAppCheckFilter.VALID_APP_ID_ATTRIBUTE, "fixture"))
            .andExpect(status().isPayloadTooLarge)
        mvc.perform(get(BASE).with(principal(user))).andExpect(jsonPath("$.availableProviders[0]").value("FIREBASE"))
            .andExpect(jsonPath("$.availableProviders[1]").value("TELEGRAM"))
    }

    // ---- helpers ------------------------------------------------------------------------------------

    /**
     * Holds the user's row lock in another transaction, starts [call], waits deterministically until PostgreSQL
     * reports the call blocked on a lock, applies [cross] (moving the injected clock) and releases the lock.
     */
    private fun <T> whileUserLockHeld(user: UUID, cross: () -> Unit, call: () -> T): Result<T> {
        val pool = Executors.newFixedThreadPool(2)
        val locked = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            val holder = pool.submit {
                transactions.executeWithoutResult {
                    jdbcTemplate.queryForList("select id from users where id = ? for update", user)
                    locked.countDown()
                    check(release.await(30, TimeUnit.SECONDS))
                }
            }
            assertTrue(locked.await(30, TimeUnit.SECONDS))
            val contender = pool.submit(Callable { runCatching(call) })
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            while (blockedOnLock() == 0) {
                check(!contender.isDone) { "Contender finished without waiting: ${contender.get()}" }
                check(System.nanoTime() < deadline) { "Contender never waited for the user lock" }
                Thread.onSpinWait()
            }
            cross()
            release.countDown()
            holder.get(30, TimeUnit.SECONDS)
            return contender.get(30, TimeUnit.SECONDS)
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    private fun blockedOnLock(): Int = jdbcTemplate.queryForObject(
        "select count(*) from pg_stat_activity where datname = current_database() and wait_event_type = 'Lock' and pid <> pg_backend_pid()",
        Int::class.java
    )!!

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
        Mockito.doReturn(VerifiedPhonePossession(PhoneEvidenceTime.FirebaseAuthentication(authenticatedAt), number, event, subject))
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
