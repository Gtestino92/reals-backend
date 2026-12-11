package com.reals.backend.integration.postgres

import com.google.firebase.auth.FirebaseToken
import com.reals.backend.config.environment.EnvironmentExposurePolicy
import com.reals.backend.config.security.authentication.FirebaseTokenAuthenticationVerifier
import com.reals.backend.config.security.authentication.FirebaseTokenFilter
import com.reals.backend.domain.PenaltyType
import com.reals.backend.domain.UserAuthOrigin
import com.reals.backend.domain.UserStatus
import com.reals.backend.repository.AccountAccessStateRepository
import com.reals.backend.service.AccountBanPolicyService
import com.reals.backend.service.LegalDocumentService
import com.reals.backend.service.PenaltyService
import com.reals.backend.service.UserService
import jakarta.servlet.Filter
import java.time.Duration
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.MediaType
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.RequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.ObjectMapper

/**
 * Reproducible JDBC statement budgets for representative authenticated hot paths on PostgreSQL 16.
 *
 * Requests cross the real FirebaseTokenFilter, UserService, PenaltyService, controllers and
 * services; only Firebase ID-token verification is mocked. A marker filter placed after the
 * security chain splits authentication statements from endpoint statements.
 */
@AutoConfigureMockMvc
@Import(JdbcStatementRecorder.Config::class, RequestStatementBudgetPostgresIT.AuthConfig::class)
@TestPropertySource(properties = [
    "legal.documents[0].type=TERMS_OF_USE",
    "legal.documents[0].version=2026-07-01-test",
    "legal.documents[0].url=https://example.test/terms",
    "legal.documents[0].content-sha256=ff9fe114707d5bc600e3e7be9f48060f6507215784d6b6357f89317c0b965405",
    "legal.documents[0].required-action=ACCEPTED",
    "legal.documents[1].type=PRIVACY_NOTICE",
    "legal.documents[1].version=2026-07-01-test",
    "legal.documents[1].url=https://example.test/privacy",
    "legal.documents[1].content-sha256=d71901f8357a8d5923eef8c174f8c0eef90cbcbbc581b20cc926a74da6c4fe0c",
    "legal.documents[1].required-action=ACKNOWLEDGED"
])
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class RequestStatementBudgetPostgresIT : PostgresITBase() {

    @TestConfiguration(proxyBeanMethods = false)
    class AuthConfig {
        @Bean
        fun tokenFilter(
            policy: EnvironmentExposurePolicy,
            users: UserService,
            penalties: PenaltyService,
            verifier: FirebaseTokenAuthenticationVerifier
        ) = FirebaseTokenFilter(policy, users, penalties, verifier)

        @Bean
        @Order(Ordered.LOWEST_PRECEDENCE)
        fun endpointPhaseMarker(): Filter = Filter { request, response, chain ->
            JdbcStatementRecorder.markEndpointPhase()
            chain.doFilter(request, response)
        }
    }

    @MockitoBean private lateinit var verifier: FirebaseTokenAuthenticationVerifier
    @Autowired private lateinit var mvc: MockMvc
    @Autowired private lateinit var mapper: ObjectMapper
    @Autowired private lateinit var manager: PlatformTransactionManager
    @Autowired private lateinit var legal: LegalDocumentService
    @Autowired private lateinit var accessStates: AccountAccessStateRepository
    @Autowired private lateinit var banPolicy: AccountBanPolicyService

    data class Measurement(
        val name: String,
        val authStatements: Int,
        val endpointStatements: Int,
        val totalStatements: Int,
        val authTransactions: Int,
        val totalTransactions: Int,
        val serverStatements: Int,
        val connections: Int,
        val medianMicros: Long,
        val p90Micros: Long,
        val sql: List<String>
    ) {
        fun line() = "B2-REQUEST | $name | auth=$authStatements endpoint=$endpointStatements total=$totalStatements " +
            "authTx=$authTransactions tx=$totalTransactions server=$serverStatements connections=$connections " +
            "medianUs=$medianMicros p90Us=$p90Micros"
    }

    private fun identity(id: UUID) {
        val user = userRepository.findById(id).orElseThrow()
        user.firebaseUid = "uid-$id"
        user.authOrigin = UserAuthOrigin.EMAIL_PASSWORD
        userRepository.save(user)
        val token = Mockito.mock(FirebaseToken::class.java)
        Mockito.`when`(token.uid).thenReturn("uid-$id")
        Mockito.`when`(token.isEmailVerified).thenReturn(true)
        Mockito.`when`(token.claims).thenReturn(mapOf("firebase" to mapOf("sign_in_provider" to "password")))
        Mockito.`when`(verifier.verify("token-$id")).thenReturn(token)
    }

    private fun acceptLegal(id: UUID) =
        legal.currentDocuments().forEach { legal.recordAction(id, it.type, it.version, it.requiredAction) }

    /**
     * Runs [warmups] unrecorded requests, then [observations] recorded ones. Statement counts must be
     * identical across observations; timings are reported as median and p90 of the observations.
     */
    private fun measure(
        name: String,
        observations: Int = 15,
        warmups: Int = 3,
        expectedStatus: Int = 200,
        request: (Int) -> RequestBuilder
    ): Measurement {
        repeat(warmups) { index -> assertStatus(name, expectedStatus, request(-1 - index)) }
        val recordings = mutableListOf<JdbcStatementRecorder.Recording>()
        val timings = mutableListOf<Long>()
        repeat(observations) { index ->
            val builder = request(index)
            val started = System.nanoTime()
            val (_, recording) = JdbcStatementRecorder.record { assertStatus(name, expectedStatus, builder) }
            timings += (System.nanoTime() - started) / 1_000
            recordings += recording
        }
        val first = recordings.first()
        recordings.forEach {
            assertEquals(first.statements.size, it.statements.size, "$name statement count must be stable: ${it.statements}")
            assertEquals(first.serverTransactions, it.serverTransactions, "$name transaction count must be stable")
        }
        val auth = checkNotNull(first.authenticationStatements) { "$name did not reach the endpoint phase" }
        val sorted = timings.sorted()
        return Measurement(
            name = name,
            authStatements = auth,
            endpointStatements = first.statementCount - auth,
            totalStatements = first.statementCount,
            authTransactions = first.authenticationTransactions!!,
            totalTransactions = first.serverTransactions,
            serverStatements = first.serverStatements,
            connections = first.connections,
            medianMicros = sorted[sorted.size / 2],
            p90Micros = sorted[(sorted.size * 9) / 10 - 1],
            sql = first.statements
        ).also { println(it.line()); it.sql.forEach { sql -> println("B2-SQL | $name | $sql") } }
    }

    private fun assertStatus(name: String, expected: Int, builder: RequestBuilder) {
        val response = mvc.perform(builder).andReturn().response
        assertEquals(expected, response.status, "$name: ${response.contentAsString}")
    }

    private fun authenticated(id: UUID, builder: org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder) =
        builder.header("Authorization", "Bearer token-$id")

    @Test
    fun representativeAuthenticatedHotPaths() {
        val chatSetup = TransactionTemplate(manager).execute { createMatchWithFirstChat("budget") }!!
        val schedulingSetup = TransactionTemplate(manager).execute { createConnectionInSchedulingPhase() }!!
        listOf(chatSetup.userAId, chatSetup.userBId, schedulingSetup.userAId).forEach { id ->
            identity(id)
            acceptLegal(id)
        }
        val userId = chatSetup.userAId
        val chatId = chatSetup.firstChatId
        val lastMessageId = (0 until 10).map { index ->
            sendMessageOrThrow(chatId, if (index % 2 == 0) chatSetup.userAId else chatSetup.userBId, "fixture message $index")
        }.last().id

        val results = listOf(
            measure("GET /api/me") { authenticated(userId, get("/api/me")) },
            measure("GET /api/me/bootstrap") { authenticated(userId, get("/api/me/bootstrap")) },
            measure("GET /api/me/home/status") { authenticated(userId, get("/api/me/home/status")) },
            measure("GET /api/me/home") { authenticated(userId, get("/api/me/home")) },
            measure("GET /api/me/home/snapshot") { authenticated(userId, get("/api/me/home/snapshot")) },
            measure("GET /api/me/home/pending") { authenticated(userId, get("/api/me/home/pending")) },
            measure("GET /api/chats/{id}") { authenticated(userId, get("/api/chats/$chatId")) },
            measure("GET /api/chats/{id}/messages initial") {
                authenticated(userId, get("/api/chats/$chatId/messages"))
            },
            measure("GET /api/chats/{id}/messages incremental") {
                authenticated(userId, get("/api/chats/$chatId/messages").param("after", lastMessageId.toString()))
            },
            measure("POST /api/chats/{id}/messages text", observations = 5, warmups = 1) { index ->
                authenticated(userId, post("/api/chats/$chatId/messages"))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(mapper.writeValueAsString(mapOf("content" to "budget message $index", "clientMessageId" to UUID.randomUUID())))
            },
            measure("GET /api/connections/{id}/scheduling-snapshot") {
                authenticated(schedulingSetup.userAId, get("/api/connections/${schedulingSetup.connectionId}/scheduling-snapshot"))
            }
        )
        println("B2-REQUEST-SUMMARY | path | auth | endpoint | total | authTx | tx | server | medianUs")
        results.forEach {
            println("B2-REQUEST-SUMMARY | ${it.name} | ${it.authStatements} | ${it.endpointStatements} | ${it.totalStatements} | " +
                "${it.authTransactions} | ${it.totalTransactions} | ${it.serverStatements} | ${it.medianMicros}")
        }

        // Authentication is one autocommit statement for an active account without an effective ban.
        results.forEach {
            assertEquals(1, it.authStatements, "${it.name} authentication statements")
            assertEquals(0, it.authTransactions, "${it.name} authentication transactions")
            assertTrue(it.sql.first().contains("has_effective_ban"), "${it.name} must use the admission projection")
        }
        // Budgets for this fixture shape (statements, server transactions). Baseline at 47fb859 in docs/testing.md.
        val budgets = mapOf(
            "GET /api/me" to (2 to 1),
            "GET /api/me/bootstrap" to (4 to 3),
            "GET /api/me/home/status" to (2 to 1),
            "GET /api/me/home" to (18 to 3),
            "GET /api/me/home/snapshot" to (18 to 3),
            "GET /api/me/home/pending" to (10 to 1),
            "GET /api/chats/{id}" to (6 to 2),
            "GET /api/chats/{id}/messages initial" to (9 to 2),
            "GET /api/chats/{id}/messages incremental" to (10 to 2),
            "POST /api/chats/{id}/messages text" to (11 to 1),
            "GET /api/connections/{id}/scheduling-snapshot" to (5 to 1)
        )
        assertEquals(budgets.keys, results.map { it.name }.toSet())
        results.forEach {
            assertEquals(budgets.getValue(it.name), it.totalStatements to it.totalTransactions, "${it.name} (statements, transactions)")
        }
        val home = results.single { it.name == "GET /api/me/home" }
        assertFalse(home.sql.any { it.contains("profile_looking_for_genders lfg1_0 where lfg1_0.profile_id") },
            "Home must not materialize the owner's profile entity")
        listOf("GET /api/chats/{id}/messages initial", "GET /api/chats/{id}/messages incremental").forEach { name ->
            val sql = results.single { it.name == name }.sql
            assertEquals(0, sql.count { it.contains("from penalties") && !it.contains("has_effective_ban") },
                "$name penalty reads are folded into account projections")
            assertEquals(2, sql.count { it.contains("has_effective_ban") }, "$name keeps the post-page account recheck")
        }
    }

    @Test
    fun admissionProjectionMatchesBanPolicyAtTemporalBoundaries() {
        val id = TransactionTemplate(manager).execute { userService.createUser("boundary@example.invalid").id }!!
        identity(id)
        val now = OffsetDateTime.now().truncatedTo(ChronoUnit.MICROS)
        assertNull(accessStates.findByFirebaseUid("uid-missing", now), "unknown Firebase identity has no account")
        assertFalse(accessStates.findByFirebaseUid("uid-$id", now)!!.hasEffectiveBan)

        val penalty = penaltyService.createTemporaryPenalty(id, "boundary fixture", Duration.ofHours(1), now = now.minusHours(1))
        for ((label, expiresAt, effective) in listOf(
            Triple("before", now.plusNanos(1_000), true),
            Triple("equal", now, false),
            Triple("after", now.minusNanos(1_000), false)
        )) {
            jdbcTemplate.update("update penalties set expires_at = ? where id = ?", expiresAt, penalty.id)
            val state = accessStates.findByFirebaseUid("uid-$id", now)!!
            assertEquals(effective, state.hasEffectiveBan, "temporary ban $label deadline")
            assertEquals(effective, banPolicy.resolveEffectiveBan(id, now) != null, "policy agrees $label deadline")
            assertEquals(state, accessStates.findById(id, now), "lookup by id matches lookup by Firebase UID")
        }
        jdbcTemplate.update("update penalties set expires_at = ?, active = false where id = ?", now.plusHours(1), penalty.id)
        assertFalse(accessStates.findById(id, now)!!.hasEffectiveBan, "inactive penalties are ignored")

        penaltyService.createPermanentPenalty(id, "permanent fixture", now = now)
        val permanent = accessStates.findById(id, now)!!
        assertTrue(permanent.hasEffectiveBan)
        assertEquals(PenaltyType.PERMANENT_BAN, banPolicy.resolveEffectiveBan(id, now)!!.type)
        assertEquals(UserStatus.ACTIVE, permanent.status)
        assertEquals(UserAuthOrigin.EMAIL_PASSWORD, permanent.authOrigin)
    }

    @Test
    fun admissionKeepsAccountStatusAndBanSemanticsAcrossRequests() {
        val id = TransactionTemplate(manager).execute { userService.createUser("admission@example.invalid").id }!!
        identity(id)
        fun me() = mvc.perform(authenticated(id, get("/api/me"))).andReturn().response

        assertEquals(200, me().status)
        val penalty = penaltyService.createTemporaryPenalty(id, "fixture", Duration.ofHours(1))
        val banned = me()
        assertEquals(403, banned.status, "a ban created after an admitted request applies to the next request")
        val body = mapper.readTree(banned.contentAsByteArray)
        assertEquals("ACCOUNT_TEMPORARILY_BANNED", body["code"].asString())
        assertEquals(banPolicy.resolveEffectiveBan(id)!!.expiresAt.toString(), body["expiresAt"].asString(),
            "the exact ban expiry still comes from the ban policy")

        jdbcTemplate.update("update penalties set active = false where id = ?", penalty.id)
        assertEquals(200, me().status, "a lifted ban is not cached")

        penaltyService.createPermanentPenalty(id, "fixture")
        assertEquals("ACCOUNT_PERMANENTLY_BANNED", mapper.readTree(me().contentAsByteArray)["code"].asString())
        assertEquals(200, mvc.perform(authenticated(id, get("/api/me/ban/appeal"))).andReturn().response.status,
            "permanent-ban appeal path stays reachable")

        val deleted = TransactionTemplate(manager).execute { userService.createUser("deleted@example.invalid").id }!!
        identity(deleted)
        userService.deleteUser(deleted)
        val deletedMe = mvc.perform(authenticated(deleted, get("/api/me"))).andReturn().response
        assertEquals(200, deletedMe.status, "deleted accounts may read /api/me")
        assertEquals(401, mvc.perform(authenticated(deleted, get("/api/me/home"))).andReturn().response.status)

        val token = Mockito.mock(FirebaseToken::class.java)
        Mockito.`when`(token.uid).thenReturn("uid-no-backend-account")
        Mockito.`when`(token.claims).thenReturn(mapOf("firebase" to mapOf("sign_in_provider" to "password")))
        Mockito.`when`(verifier.verify("token-unknown")).thenReturn(token)
        assertEquals(403, mvc.perform(get("/api/me").header("Authorization", "Bearer token-unknown")).andReturn().response.status,
            "a Firebase identity without a Backend account is not a Backend user")

        val google = TransactionTemplate(manager).execute { userService.createUser("google@example.invalid").id }!!
        identity(google)
        jdbcTemplate.update("update users set auth_origin = 'GOOGLE' where id = ?", google)
        val wrongProvider = mvc.perform(authenticated(google, get("/api/me"))).andReturn().response
        assertEquals(401, wrongProvider.status)
        assertEquals("AUTH_METHOD_NOT_ALLOWED", mapper.readTree(wrongProvider.contentAsByteArray)["code"].asString())
    }
}
