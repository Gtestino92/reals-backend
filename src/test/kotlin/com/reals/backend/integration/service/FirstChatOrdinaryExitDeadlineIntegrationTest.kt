package com.reals.backend.integration.service

import com.reals.backend.domain.AuditAggregateType
import com.reals.backend.domain.AuditEventType
import com.reals.backend.domain.ChatContinueDecision
import com.reals.backend.domain.ChatEndReason
import com.reals.backend.domain.ChatExitRequest
import com.reals.backend.domain.ChatExitRequestCreationResult
import com.reals.backend.domain.ChatExitRequestStatus
import com.reals.backend.domain.ChatExitRequestType
import com.reals.backend.domain.ChatStatus
import com.reals.backend.domain.EngagementType
import com.reals.backend.domain.MatchState
import com.reals.backend.domain.UserReliabilityEventType
import com.reals.backend.integration.BaseIT
import com.reals.backend.service.FirstChatTerminatedEvent
import com.reals.backend.service.exception.DomainConflictException
import com.reals.backend.service.exception.DomainErrorCode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.Mockito
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.context.event.ApplicationEvents
import org.springframework.test.context.event.RecordApplicationEvents
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import java.util.stream.Stream

/**
 * B1-R: First Chat ordinary exits (mutual-cancellation request and its idempotent replay,
 * acceptance, rejection, client-triggered timeout, unilateral cancellation and its already-locked
 * helper) are admitted only while the canonical earliest-due First Chat outcome is not due at the
 * service's controlled clock. Every deadline is an explicit offset from a pinned start
 * (inactivity threshold 5 minutes, mutual timeout 20 seconds in the test profile), so no assertion
 * depends on how fast the test runs. The real lock-wait ordering is covered on PostgreSQL by
 * `ChatLifecycleClockAfterLockPostgresIT`.
 */
@TestPropertySource(properties = ["user-reliability.enabled=true"])
@RecordApplicationEvents
class FirstChatOrdinaryExitDeadlineIntegrationTest : BaseIT() {

    @MockitoBean
    private lateinit var clock: Clock

    @Autowired
    private lateinit var applicationEvents: ApplicationEvents

    private val controlledInstant = AtomicReference<Instant?>(null)

    @BeforeEach
    fun configureClock() {
        controlledInstant.set(null)
        Mockito.`when`(clock.zone).thenReturn(ZoneOffset.UTC)
        Mockito.`when`(clock.instant()).thenAnswer { controlledInstant.get() ?: Instant.now() }
    }

    enum class ExitAction {
        REQUEST_NEW,
        REQUEST_REPLAY,
        ACCEPT,
        REJECT,
        TIMEOUT,
        UNILATERAL,
        UNILATERAL_LOCKED;

        val needsPendingRequest: Boolean
            get() = this in setOf(REQUEST_REPLAY, ACCEPT, REJECT, TIMEOUT)
    }

    /**
     * [timeoutAfter] and [lastMessageAfter] position `timeoutAt` and the last message (none:
     * inactivity counts from `startedAt`) relative to the pinned start; [probeAfter] is the
     * controlled clock for the exit action. [expected] is null when the window is still open.
     */
    data class DeadlineCase(
        val label: String,
        val timeoutAfter: Duration,
        val lastMessageAfter: Duration?,
        val probeAfter: Duration,
        val expected: DomainErrorCode?
    ) {
        override fun toString(): String = label
    }

    // ------------------------------------------------------------------ precedence matrix

    @ParameterizedTest(name = "{0} - {1}")
    @MethodSource("exitDeadlineCases")
    fun `ordinary exit follows the canonical first chat deadline at the service clock`(
        action: ExitAction,
        case: DeadlineCase
    ) {
        val fixture = prepare(action, case)
        val now = fixture.start.plus(case.probeAfter)
        val before = snapshot(fixture)
        controlledInstant.set(now.toInstant())
        applicationEvents.clear()

        if (case.expected == null) {
            val result = perform(action, fixture)
            assertAppliedAt(action, fixture, result, now)
            return
        }

        val error = assertThrows<DomainConflictException> { perform(action, fixture) }
        assertEquals(case.expected, error.code)
        assertUnchanged(fixture, before)

        // The canonical scheduler path then persists the due outcome exactly once.
        val (status, reason) =
            if (case.expected == DomainErrorCode.CHAT_ABANDONED) {
                ChatStatus.ABANDONED to ChatEndReason.INACTIVITY_TIMEOUT
            } else {
                ChatStatus.EXPIRED to ChatEndReason.ABSOLUTE_TIMEOUT
            }
        assertTrue(chatLifecycleService.processFirstChatDeadline(fixture.chatId, now))
        assertFalse(chatLifecycleService.processFirstChatDeadline(fixture.chatId, now.plusMinutes(1)))
        val chat = chatRepository.findById(fixture.chatId).orElseThrow()
        assertEquals(status, chat.status)
        assertEquals(reason, chat.endedReason)
        assertEquals(now.toInstant(), chat.endedAt?.toInstant())
        assertEquals(1, chatEndedAuditCount(fixture.chatId))
        assertEquals(1, terminatedEventCount(fixture.chatId))
        assertEquals(2, reliabilityEventCount(fixture.chatId, UserReliabilityEventType.FIRST_CHAT_EXPIRED_NO_DECISION))
        assertEquals(MatchState.EXPIRED, matchRepository.findById(fixture.matchId).orElseThrow().state)
        assertNoMatchLocks(fixture.userAId, fixture.userBId)
        // A pending mutual cancellation is neither a pause nor resolved by the lifecycle outcome.
        fixture.pending?.let {
            assertEquals(ChatExitRequestStatus.PENDING, chatExitRequestRepository.findById(it.id).orElseThrow().status)
        }
    }

    // ------------------------------------------------------------------ request timing

    @ParameterizedTest(name = "probe = request deadline {0} ns")
    @ValueSource(longs = [-1_000, 0, 1_000])
    fun `client mutual timeout is available from its request deadline at the service clock`(offsetNanos: Long) {
        val fixture = prepare(ExitAction.TIMEOUT, openWindow(), requestAfter = Duration.ofSeconds(10))
        val requestDeadline = fixture.start.plusSeconds(10).plusSeconds(20)
        assertEquals(fixture.start.plusSeconds(10).toInstant(), fixture.pending!!.createdAt.toInstant())
        val now = requestDeadline.plusNanos(offsetNanos)
        controlledInstant.set(now.toInstant())

        if (offsetNanos < 0) {
            val before = snapshot(fixture)
            val error = assertThrows<DomainConflictException> {
                chatExitService.timeoutMutualCancellation(fixture.chatId, fixture.pending.id, fixture.userAId)
            }
            assertEquals(DomainErrorCode.CHAT_EXIT_REQUEST_NOT_AVAILABLE, error.code)
            assertUnchanged(fixture, before)
            return
        }

        val outcome = chatExitService.timeoutMutualCancellation(fixture.chatId, fixture.pending.id, fixture.userAId)

        assertEquals(ChatExitRequestStatus.TIMED_OUT, outcome.exitRequest.status)
        assertEquals(now.toInstant(), outcome.exitRequest.resolvedAt?.toInstant())
        assertEquals(now.toInstant(), outcome.chat.endedAt?.toInstant())
        assertEquals(ChatEndReason.MUTUAL_CANCEL, outcome.chat.endedReason)
        assertFalse(outcome.penaltyApplied)
        assertEquals(
            1,
            reliabilityEventCount(fixture.chatId, UserReliabilityEventType.FIRST_CHAT_MUTUAL_CLOSE_REQUEST_IGNORED, fixture.userBId)
        )
        assertEquals(0, reliabilityEventCount(fixture.chatId, UserReliabilityEventType.FIRST_CHAT_MUTUAL_CLOSE_REQUEST_IGNORED, fixture.userAId))
        assertNoActivePenalties(fixture.userAId, fixture.userBId)
    }

    @Test
    fun `same requester replay keeps the original request id and creation time`() {
        val fixture = prepare(ExitAction.REQUEST_REPLAY, openWindow(), requestAfter = Duration.ofSeconds(10))
        val now = fixture.start.plusMinutes(2)
        controlledInstant.set(now.toInstant())

        val replay = chatExitService.requestMutualCancellationWithResult(fixture.chatId, fixture.userAId)

        assertFalse(replay.created)
        assertEquals(fixture.pending!!.id, replay.exitRequest.id)
        assertEquals(fixture.start.plusSeconds(10).toInstant(), replay.exitRequest.createdAt.toInstant())
        assertEquals(1, chatExitRequestRepository.findByChatIdOrderByCreatedAtDesc(fixture.chatId).size)
    }

    // ------------------------------------------------------------------ unilateral reliability thresholds

    @ParameterizedTest(name = "probe = participation threshold {0} ns")
    @ValueSource(longs = [-1_000, 0])
    fun `unilateral minimum participation elapsed threshold uses the cancellation timestamp`(offsetNanos: Long) {
        // Only A wrote (at +1 min, so inactivity is due at +6 min). At +5 min the elapsed
        // participation threshold is met and the silent counterpart is the one recorded.
        val fixture = prepare(ExitAction.UNILATERAL, openWindow(lastMessageAfter = Duration.ofMinutes(1)))
        val now = fixture.start.plusMinutes(5).plusNanos(offsetNanos)
        controlledInstant.set(now.toInstant())

        val outcome = chatExitService.cancelChatUnilaterally(fixture.chatId, fixture.userAId)

        assertEquals(now.toInstant(), outcome.chat.endedAt?.toInstant())
        val counterpartInactive =
            reliabilityEventCount(fixture.chatId, UserReliabilityEventType.FIRST_CHAT_CLOSED_AFTER_COUNTERPARTY_INACTIVE, fixture.userBId)
        val earlyClose =
            reliabilityEventCount(fixture.chatId, UserReliabilityEventType.FIRST_CHAT_EARLY_UNILATERAL_CLOSE, fixture.userAId)
        if (offsetNanos < 0) {
            assertEquals(0, counterpartInactive)
            assertEquals(1, earlyClose)
        } else {
            assertEquals(1, counterpartInactive)
            assertEquals(0, earlyClose)
        }
        assertNoActivePenalties(fixture.userAId, fixture.userBId)
    }

    @ParameterizedTest(name = "probe = early engagement threshold {0} ns")
    @ValueSource(longs = [-1_000, 0])
    fun `unilateral early engagement elapsed threshold uses the cancellation timestamp`(offsetNanos: Long) {
        val fixture = prepare(ExitAction.UNILATERAL, openWindow(lastMessageAfter = Duration.ofSeconds(30)))
        sendMessageOrThrow(fixture.chatId, fixture.userBId, "Hola, ¿qué tal?", fixture.start.plusMinutes(1))
        val now = fixture.start.plusMinutes(2).plusNanos(offsetNanos)
        controlledInstant.set(now.toInstant())

        chatExitService.cancelChatUnilaterally(fixture.chatId, fixture.userAId)

        val expected =
            if (offsetNanos < 0) {
                UserReliabilityEventType.FIRST_CHAT_EARLY_UNILATERAL_CLOSE
            } else {
                UserReliabilityEventType.FIRST_CHAT_PARTIAL_UNILATERAL_CLOSE
            }
        assertEquals(1, reliabilityEventCount(fixture.chatId, expected, fixture.userAId))
        assertEquals(1, userReliabilityEventRepository.findAll().count { it.relatedChatId == fixture.chatId })
    }

    @Test
    fun `pending participant rejected decision cancels through the locked helper at the service clock`() {
        val fixture = prepare(ExitAction.UNILATERAL, openWindow())
        val now = fixture.start.plusMinutes(2)
        controlledInstant.set(now.toInstant())

        chatService.recordChatDecision(fixture.matchId, fixture.userAId, ChatContinueDecision.REJECTED)

        val chat = chatRepository.findById(fixture.chatId).orElseThrow()
        assertEquals(ChatStatus.CANCELLED, chat.status)
        assertEquals(ChatEndReason.UNILATERAL_CANCEL, chat.endedReason)
        assertEquals(now.toInstant(), chat.endedAt?.toInstant())
        val request = chatExitRequestRepository.findByChatIdOrderByCreatedAtDesc(fixture.chatId).single()
        assertEquals(ChatExitRequestType.UNILATERAL_CANCEL, request.type)
        assertEquals(now.toInstant(), request.createdAt.toInstant())
        assertEquals(now.toInstant(), request.resolvedAt?.toInstant())
    }

    // ------------------------------------------------------------------ policies and status mapping

    @Test
    fun `decision only mode disables inactivity for ordinary exits but not the absolute timeout`() {
        val fixture = prepare(ExitAction.UNILATERAL, openWindow())
        chatService.recordChatDecision(fixture.matchId, fixture.userAId, ChatContinueDecision.APPROVED)

        // Inactivity would be due at +5 min; decision-only disables it, so the policy rejects.
        controlledInstant.set(fixture.start.plusMinutes(6).toInstant())
        assertThrows<DomainConflictException> {
            chatExitService.cancelChatUnilaterally(fixture.chatId, fixture.userBId)
        }.also { assertEquals(DomainErrorCode.FIRST_CHAT_DECISION_ONLY, it.code) }

        // The absolute timeout still applies and is checked before the decision-only policy.
        controlledInstant.set(fixture.start.plusMinutes(15).toInstant())
        assertThrows<DomainConflictException> {
            chatExitService.cancelChatUnilaterally(fixture.chatId, fixture.userBId)
        }.also { assertEquals(DomainErrorCode.CHAT_EXPIRED, it.code) }

        assertEquals(ChatStatus.ACTIVE, chatRepository.findById(fixture.chatId).orElseThrow().status)
        assertTrue(chatExitRequestRepository.findByChatIdOrderByCreatedAtDesc(fixture.chatId).isEmpty())
    }

    @Test
    fun `persisted first chat terminal status maps to its canonical exit conflict`() {
        val abandoned = prepare(ExitAction.UNILATERAL, openWindow())
        assertTrue(chatLifecycleService.processFirstChatDeadline(abandoned.chatId, abandoned.start.plusMinutes(5)))
        val expired = prepare(ExitAction.UNILATERAL, openWindow())
        chatRepository.updateTimeoutAt(expired.chatId, expired.start.plusMinutes(4))
        assertTrue(chatLifecycleService.processFirstChatDeadline(expired.chatId, expired.start.plusMinutes(4)))
        // Inside both windows by the clock, so only the persisted status decides.
        controlledInstant.set(abandoned.start.plusMinutes(1).toInstant())

        assertThrows<DomainConflictException> {
            chatExitService.cancelChatUnilaterally(abandoned.chatId, abandoned.userAId)
        }.also { assertEquals(DomainErrorCode.CHAT_ABANDONED, it.code) }
        assertThrows<DomainConflictException> {
            chatExitService.requestMutualCancellation(abandoned.chatId, abandoned.userAId)
        }.also { assertEquals(DomainErrorCode.CHAT_ABANDONED, it.code) }
        assertThrows<DomainConflictException> {
            chatExitService.cancelChatUnilaterally(expired.chatId, expired.userAId)
        }.also { assertEquals(DomainErrorCode.CHAT_EXPIRED, it.code) }
        assertTrue(chatExitRequestRepository.findByChatIdOrderByCreatedAtDesc(abandoned.chatId).isEmpty())
        assertTrue(chatExitRequestRepository.findByChatIdOrderByCreatedAtDesc(expired.chatId).isEmpty())
    }

    @Test
    fun `second chat ordinary exit keeps its existing status mapping and rejection`() {
        val setup = createActiveSecondChat()
        assertThrows<DomainConflictException> {
            chatExitService.cancelChatUnilaterally(setup.secondChatId, setup.userAId)
        }.also { assertEquals(DomainErrorCode.SECOND_CHAT_ORDINARY_CANCELLATION_NOT_ALLOWED, it.code) }

        chatRepository.findById(setup.secondChatId).orElseThrow().let {
            it.status = ChatStatus.ABANDONED
            it.endedReason = ChatEndReason.SECOND_CHAT_PARTNER_INACTIVITY
            chatRepository.saveAndFlush(it)
        }
        assertThrows<DomainConflictException> {
            chatExitService.requestMutualCancellation(setup.secondChatId, setup.userAId)
        }.also { assertEquals(DomainErrorCode.CHAT_EXPIRED, it.code) }
        assertTrue(chatExitRequestRepository.findByChatIdOrderByCreatedAtDesc(setup.secondChatId).isEmpty())
    }

    @Test
    fun `safety cancellation keeps the absolute timeout restriction at the service clock`() {
        val fixture = prepare(ExitAction.UNILATERAL, openWindow())
        val timeoutAt = fixture.start.plusMinutes(15)

        controlledInstant.set(timeoutAt.toInstant())
        assertThrows<DomainConflictException> {
            chatExitService.cancelChatForSafety(fixture.chatId, fixture.userAId, details = "Mensajes inapropiados")
        }.also { assertEquals(DomainErrorCode.CHAT_EXPIRED, it.code) }
        assertEquals(ChatStatus.ACTIVE, chatRepository.findById(fixture.chatId).orElseThrow().status)
        assertTrue(chatExitRequestRepository.findByChatIdOrderByCreatedAtDesc(fixture.chatId).isEmpty())
        assertEquals(0, safetyReportRepository.findAll().count { it.reporterUserId == fixture.userAId })

        // Immediately before the absolute timeout, with inactivity long due, safety is available.
        val now = timeoutAt.minusNanos(1_000)
        controlledInstant.set(now.toInstant())
        val outcome = chatExitService.cancelChatForSafety(fixture.chatId, fixture.userAId, details = "Mensajes inapropiados")

        assertEquals(ChatEndReason.SAFETY_REPORT, outcome.chat.endedReason)
        assertEquals(now.toInstant(), outcome.chat.endedAt?.toInstant())
        assertEquals(now.toInstant(), outcome.exitRequest.createdAt.toInstant())
        assertEquals(now.toInstant(), outcome.exitRequest.resolvedAt?.toInstant())
        assertNoActivePenalties(fixture.userAId, fixture.userBId)
    }

    // ------------------------------------------------------------------ fixtures

    private data class Fixture(
        val matchId: UUID,
        val chatId: UUID,
        val userAId: UUID,
        val userBId: UUID,
        val start: OffsetDateTime,
        val pending: ChatExitRequest?
    )

    private data class Snapshot(
        val requests: List<List<Any?>>,
        val matchLocks: Pair<Long, Long>,
        val homeVersions: Pair<Long, Long>
    )

    /** Absolute timeout at +15 min, inactivity due at last message (or start) + 5 min. */
    private fun openWindow(lastMessageAfter: Duration? = null): DeadlineCase =
        DeadlineCase(
            label = "open window",
            timeoutAfter = Duration.ofMinutes(15),
            lastMessageAfter = lastMessageAfter,
            probeAfter = Duration.ZERO,
            expected = null
        )

    /**
     * Active First Chat pinned to a whole-second start with the case's `timeoutAt`, an optional
     * message from A and, when the action needs it, A's pending mutual cancellation created
     * through the service at the controlled clock, [requestAfter] after the start (by default five
     * seconds after the last activity, so its 20-second request deadline has passed at every
     * matrix probe).
     */
    private fun prepare(
        action: ExitAction,
        case: DeadlineCase,
        requestAfter: Duration = (case.lastMessageAfter ?: Duration.ZERO).plusSeconds(5)
    ): Fixture {
        val setup = createMatchWithFirstChat("exit-deadline")
        val chat = chatRepository.findById(setup.firstChatId).orElseThrow()
        val start = chat.startedAt.withNano(0)
        chat.startedAt = start
        chat.timeoutAt = start.plus(case.timeoutAfter)
        chat.lastMessageAt = null
        chatRepository.saveAndFlush(chat)

        case.lastMessageAfter?.let {
            sendMessageOrThrow(setup.firstChatId, setup.userAId, "Hola", start.plus(it))
        }

        val pending =
            if (action.needsPendingRequest) {
                controlledInstant.set(start.plus(requestAfter).toInstant())
                chatExitService.requestMutualCancellation(setup.firstChatId, setup.userAId).also {
                    assertEquals(start.plus(requestAfter).toInstant(), it.createdAt.toInstant())
                }
            } else {
                null
            }
        controlledInstant.set(null)

        return Fixture(
            matchId = setup.matchId,
            chatId = setup.firstChatId,
            userAId = setup.userAId,
            userBId = setup.userBId,
            start = start,
            pending = pending
        )
    }

    private fun perform(
        action: ExitAction,
        fixture: Fixture
    ): Any =
        when (action) {
            ExitAction.REQUEST_NEW -> chatExitService.requestMutualCancellation(fixture.chatId, fixture.userAId)
            ExitAction.REQUEST_REPLAY -> chatExitService.requestMutualCancellationWithResult(fixture.chatId, fixture.userAId)
            ExitAction.ACCEPT -> chatExitService.acceptMutualCancellation(fixture.chatId, fixture.pending!!.id, fixture.userBId)
            ExitAction.REJECT -> chatExitService.rejectMutualCancellation(fixture.chatId, fixture.pending!!.id, fixture.userBId)
            ExitAction.TIMEOUT -> chatExitService.timeoutMutualCancellation(fixture.chatId, fixture.pending!!.id, fixture.userAId)
            ExitAction.UNILATERAL -> chatExitService.cancelChatUnilaterally(fixture.chatId, fixture.userAId)
            ExitAction.UNILATERAL_LOCKED ->
                chatExitService.cancelChatUnilaterallyWithLockedChat(
                    chat = checkNotNull(chatRepository.findByIdForUpdate(fixture.chatId)),
                    userId = fixture.userAId
                )
        }

    private fun assertAppliedAt(
        action: ExitAction,
        fixture: Fixture,
        result: Any,
        now: OffsetDateTime
    ) {
        val requests = chatExitRequestRepository.findByChatIdOrderByCreatedAtDesc(fixture.chatId)
        when (action) {
            ExitAction.REQUEST_NEW -> {
                val request = result as ChatExitRequest
                assertEquals(ChatExitRequestStatus.PENDING, request.status)
                assertEquals(now.toInstant(), request.createdAt.toInstant())
                assertNull(request.resolvedAt)
                assertEquals(listOf(request.id), requests.map { it.id })
                assertStillActive(fixture)
            }

            ExitAction.REQUEST_REPLAY -> {
                val replay = result as ChatExitRequestCreationResult
                assertFalse(replay.created)
                assertEquals(fixture.pending!!.id, replay.exitRequest.id)
                assertEquals(fixture.pending.createdAt.toInstant(), replay.exitRequest.createdAt.toInstant())
                assertNotEquals(now.toInstant(), replay.exitRequest.createdAt.toInstant())
                assertEquals(1, requests.size)
                assertStillActive(fixture)
            }

            ExitAction.ACCEPT, ExitAction.REJECT, ExitAction.TIMEOUT -> {
                val expectedStatus =
                    when (action) {
                        ExitAction.ACCEPT -> ChatExitRequestStatus.ACCEPTED
                        ExitAction.REJECT -> ChatExitRequestStatus.REJECTED
                        else -> ChatExitRequestStatus.TIMED_OUT
                    }
                val request = chatExitRequestRepository.findById(fixture.pending!!.id).orElseThrow()
                assertEquals(expectedStatus, request.status)
                assertEquals(now.toInstant(), request.resolvedAt?.toInstant())
                assertCancelledAt(fixture, ChatEndReason.MUTUAL_CANCEL, now)
            }

            ExitAction.UNILATERAL, ExitAction.UNILATERAL_LOCKED -> {
                val request = requests.single()
                assertEquals(ChatExitRequestType.UNILATERAL_CANCEL, request.type)
                assertEquals(ChatExitRequestStatus.ACCEPTED, request.status)
                assertEquals(now.toInstant(), request.createdAt.toInstant())
                assertEquals(now.toInstant(), request.resolvedAt?.toInstant())
                assertCancelledAt(fixture, ChatEndReason.UNILATERAL_CANCEL, now)
            }
        }
    }

    private fun assertStillActive(fixture: Fixture) {
        assertEquals(ChatStatus.ACTIVE, chatRepository.findById(fixture.chatId).orElseThrow().status)
        assertEquals(0, chatEndedAuditCount(fixture.chatId))
        assertEquals(0, terminatedEventCount(fixture.chatId))
    }

    private fun assertCancelledAt(
        fixture: Fixture,
        reason: ChatEndReason,
        now: OffsetDateTime
    ) {
        val chat = chatRepository.findById(fixture.chatId).orElseThrow()
        assertEquals(ChatStatus.CANCELLED, chat.status)
        assertEquals(reason, chat.endedReason)
        assertEquals(now.toInstant(), chat.endedAt?.toInstant())
        assertEquals(MatchState.CHAT_REJECTED, matchRepository.findById(fixture.matchId).orElseThrow().state)
        assertNoMatchLocks(fixture.userAId, fixture.userBId)
        assertEquals(1, chatEndedAuditCount(fixture.chatId))
        assertEquals(1, terminatedEventCount(fixture.chatId))
        assertNoActivePenalties(fixture.userAId, fixture.userBId)
    }

    private fun snapshot(fixture: Fixture): Snapshot =
        Snapshot(
            requests = requestValues(fixture.chatId),
            matchLocks = matchLocks(fixture.userAId) to matchLocks(fixture.userBId),
            homeVersions = homeVersion(fixture.userAId) to homeVersion(fixture.userBId)
        )

    /** A rejected exit persists nothing and triggers none of the cancellation side effects. */
    private fun assertUnchanged(
        fixture: Fixture,
        before: Snapshot
    ) {
        val chat = chatRepository.findById(fixture.chatId).orElseThrow()
        assertEquals(ChatStatus.ACTIVE, chat.status)
        assertNull(chat.endedAt)
        assertNull(chat.endedReason)
        assertEquals(before.requests, requestValues(fixture.chatId))
        assertEquals(MatchState.CHAT_ACTIVE, matchRepository.findById(fixture.matchId).orElseThrow().state)
        assertTrue(before.matchLocks.first > 0 && before.matchLocks.second > 0)
        assertEquals(before.matchLocks, matchLocks(fixture.userAId) to matchLocks(fixture.userBId))
        assertEquals(before.homeVersions, homeVersion(fixture.userAId) to homeVersion(fixture.userBId))
        assertEquals(0, chatEndedAuditCount(fixture.chatId))
        assertEquals(0, terminatedEventCount(fixture.chatId))
        assertEquals(0, userReliabilityEventRepository.findAll().count { it.relatedChatId == fixture.chatId })
        assertNoActivePenalties(fixture.userAId, fixture.userBId)
    }

    private fun requestValues(chatId: UUID): List<List<Any?>> =
        chatExitRequestRepository.findByChatIdOrderByCreatedAtDesc(chatId).map {
            listOf(it.id, it.type, it.status, it.createdAt.toInstant(), it.resolvedAt?.toInstant())
        }

    private fun matchLocks(userId: UUID): Long =
        lockRepository.countByUserIdAndEngagementType(userId, EngagementType.MATCH).toLong()

    private fun homeVersion(userId: UUID): Long =
        homeStatusRepository.findById(userId).map { it.version }.orElse(0L)

    private fun chatEndedAuditCount(chatId: UUID): Int =
        auditEventRepository.findAll().count {
            it.eventType == AuditEventType.CHAT_ENDED &&
                it.aggregateType == AuditAggregateType.CHAT &&
                it.aggregateId == chatId
        }

    private fun terminatedEventCount(chatId: UUID): Long =
        applicationEvents.stream(FirstChatTerminatedEvent::class.java).filter { it.chatId == chatId }.count()

    private fun reliabilityEventCount(
        chatId: UUID,
        type: UserReliabilityEventType,
        userId: UUID? = null
    ): Int =
        userReliabilityEventRepository.findAll().count {
            it.relatedChatId == chatId && it.eventType == type && (userId == null || it.userId == userId)
        }

    companion object {
        private val ONE_MICRO: Duration = Duration.ofNanos(1_000)

        /**
         * Inactivity is due at `(lastMessageAt ?: startedAt) + 5 min`. The earliest due deadline
         * wins and equal deadlines resolve as the absolute timeout.
         */
        private val CASES = listOf(
            DeadlineCase("inactivity due before timeout, both due", Duration.ofMinutes(7), null, Duration.ofMinutes(8), DomainErrorCode.CHAT_ABANDONED),
            DeadlineCase("timeout due before inactivity, both due", Duration.ofMinutes(4), null, Duration.ofMinutes(6), DomainErrorCode.CHAT_EXPIRED),
            DeadlineCase("equal deadlines, at both", Duration.ofMinutes(5), null, Duration.ofMinutes(5), DomainErrorCode.CHAT_EXPIRED),
            DeadlineCase("equal deadlines, after both", Duration.ofMinutes(5), null, Duration.ofMinutes(6), DomainErrorCode.CHAT_EXPIRED),
            DeadlineCase("immediately before inactivity", Duration.ofMinutes(15), null, Duration.ofMinutes(5).minus(ONE_MICRO), null),
            DeadlineCase("at inactivity, timeout in future", Duration.ofMinutes(15), null, Duration.ofMinutes(5), DomainErrorCode.CHAT_ABANDONED),
            DeadlineCase("after inactivity, timeout in future", Duration.ofMinutes(15), null, Duration.ofMinutes(5).plus(ONE_MICRO), DomainErrorCode.CHAT_ABANDONED),
            DeadlineCase("immediately before timeout", Duration.ofMinutes(4), Duration.ofMinutes(3), Duration.ofMinutes(4).minus(ONE_MICRO), null),
            DeadlineCase("at timeout, inactivity in future", Duration.ofMinutes(4), Duration.ofMinutes(3), Duration.ofMinutes(4), DomainErrorCode.CHAT_EXPIRED),
            DeadlineCase("after timeout, inactivity in future", Duration.ofMinutes(4), Duration.ofMinutes(3), Duration.ofMinutes(4).plus(ONE_MICRO), DomainErrorCode.CHAT_EXPIRED)
        )

        @JvmStatic
        fun exitDeadlineCases(): Stream<Arguments> =
            ExitAction.entries.flatMap { action -> CASES.map { Arguments.of(action, it) } }.stream()
    }
}
