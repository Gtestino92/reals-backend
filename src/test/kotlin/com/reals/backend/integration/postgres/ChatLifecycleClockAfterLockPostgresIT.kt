package com.reals.backend.integration.postgres

import com.reals.backend.domain.AuditAggregateType
import com.reals.backend.domain.AuditEventType
import com.reals.backend.domain.ChatEndReason
import com.reals.backend.domain.ChatExitRequestStatus
import com.reals.backend.domain.ChatMessageReactionType
import com.reals.backend.domain.ChatStatus
import com.reals.backend.domain.EngagementType
import com.reals.backend.domain.MatchState
import com.reals.backend.domain.SecondChatResolutionRequestStatus
import com.reals.backend.service.SecondChatConversationLifecycleService.CompletionDecision
import com.reals.backend.service.SecondChatConversationLifecycleService.CompletionDecisionResult
import com.reals.backend.service.exception.DomainConflictException
import com.reals.backend.service.exception.DomainErrorCode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport

/**
 * C01 on real PostgreSQL: HTTP-write lifecycle operations, including First Chat ordinary exits,
 * must read the authoritative clock only after the Chat row lock is granted. Each test commits a fixture, holds the Chat lock in another
 * transaction, starts the operation without an explicit clock, waits until PostgreSQL reports it
 * blocked on the lock (`pg_locks.granted = false`), then moves the controlled clock past a
 * deadline and releases the lock. Fixture deadlines are minutes ahead of wall time, so an
 * implementation that captured the time before the lock (wall clock or the controlled clock
 * before the move) would accept the stale action. No sleeps decide the outcome.
 */
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class ChatLifecycleClockAfterLockPostgresIT : PostgresITBase() {

    @MockitoBean
    private lateinit var clock: Clock

    @Autowired
    private lateinit var manager: PlatformTransactionManager

    private val controlledInstant = AtomicReference<Instant?>(null)

    @BeforeEach
    fun configureClock() {
        controlledInstant.set(null)
        Mockito.`when`(clock.zone).thenReturn(ZoneOffset.UTC)
        Mockito.`when`(clock.instant()).thenAnswer { controlledInstant.get() ?: Instant.now() }
    }

    @Test
    fun `completion request that obtains the lock after automatic inactivity is due resolves the inactivity`() {
        val fixture = inactivityFixture(latestMessageMinutesAgo = 5)
        val after = fixture.inactivityDeadline.plusSeconds(1).withNano(0)

        val result = crossDeadlineWhileWaitingForChatLock(fixture.chatId, fixture.wallNow, after) {
            secondChatConversationLifecycleService.createMutualCompletionRequest(
                connectionId = fixture.connectionId,
                requesterUserId = fixture.userAId
            )
        }.getOrThrow()

        assertNull(result.request)
        assertFalse(result.created)
        val chat = chatRepository.findById(fixture.chatId).orElseThrow()
        assertEquals(ChatStatus.ABANDONED, chat.status)
        assertEquals(ChatEndReason.SECOND_CHAT_PARTNER_INACTIVITY, chat.endedReason)
        assertEquals(after.toInstant(), chat.endedAt?.toInstant())
        assertTrue(secondChatResolutionRequestRepository.findAll().isEmpty())
    }

    @Test
    fun `completion request that obtains the lock before the deadline is stamped with the post-lock clock`() {
        val fixture = inactivityFixture(latestMessageMinutesAgo = 5)
        val after = fixture.inactivityDeadline.minusSeconds(1).withNano(0)

        val result = crossDeadlineWhileWaitingForChatLock(fixture.chatId, fixture.wallNow, after) {
            secondChatConversationLifecycleService.createMutualCompletionRequest(
                connectionId = fixture.connectionId,
                requesterUserId = fixture.userAId
            )
        }.getOrThrow()

        assertTrue(result.created)
        val request = secondChatResolutionRequestRepository.findById(result.request!!.id).orElseThrow()
        assertEquals(after.toInstant(), request.createdAt.toInstant())
        assertEquals(ChatStatus.ACTIVE, chatRepository.findById(fixture.chatId).orElseThrow().status)
    }

    @Test
    fun `heart reaction that obtains the lock after automatic inactivity is due is rejected side-effect free`() {
        val fixture = inactivityFixture(latestMessageMinutesAgo = 5)
        val after = fixture.inactivityDeadline.plusSeconds(1).withNano(0)

        val outcome = crossDeadlineWhileWaitingForChatLock(fixture.chatId, fixture.wallNow, after) {
            chatService.putMessageReaction(
                chatId = fixture.chatId,
                messageId = fixture.latestMessageId,
                userId = fixture.userAId,
                reactionType = ChatMessageReactionType.HEART
            )
        }

        val error = outcome.exceptionOrNull() as DomainConflictException
        assertEquals(DomainErrorCode.SECOND_CHAT_CONVERSATION_ALREADY_RESOLVED, error.code)
        assertNull(chatMessageRepository.findById(fixture.latestMessageId).orElseThrow().reactionType)
        // HEART is non-activity: the due outcome is left to the scheduler or the next message.
        assertEquals(ChatStatus.ACTIVE, chatRepository.findById(fixture.chatId).orElseThrow().status)
    }

    @Test
    fun `completion acceptance that obtains the lock after the request expiry times the request out`() {
        val tx = TransactionTemplate(manager)
        val wallNow = OffsetDateTime.now()
        val setup = tx.execute {
            createActiveSecondChat().also { s ->
                startConversationAt(s.secondChatId, wallNow.minusMinutes(20))
                // First message before initial silence (start + 10m); B answers before A's
                // inactivity deadline, so automatic inactivity is next due at wallNow + 8m.
                sendMessageOrThrow(s.secondChatId, s.userAId, "Hola", wallNow.minusMinutes(11))
                sendMessageOrThrow(s.secondChatId, s.userBId, "¿Terminamos?", wallNow.minusMinutes(2))
            }
        }!!
        val request = tx.execute {
            secondChatConversationLifecycleService.createMutualCompletionRequest(
                connectionId = setup.connectionId,
                requesterUserId = setup.userBId,
                now = wallNow.minusSeconds(30)
            ).request!!
        }!!
        val after = request.expiresAt.plusSeconds(1).withNano(0)

        val result = crossDeadlineWhileWaitingForChatLock(setup.secondChatId, wallNow, after) {
            secondChatConversationLifecycleService.decideMutualCompletion(
                connectionId = setup.connectionId,
                requestId = request.id,
                responderUserId = setup.userAId,
                decision = CompletionDecision.ACCEPTED
            )
        }.getOrThrow()

        assertTrue(result is CompletionDecisionResult.Rejected)
        assertEquals(DomainErrorCode.SECOND_CHAT_COMPLETION_REQUEST_NOT_ACTIONABLE, (result as CompletionDecisionResult.Rejected).code)
        val persisted = secondChatResolutionRequestRepository.findById(request.id).orElseThrow()
        assertEquals(SecondChatResolutionRequestStatus.TIMED_OUT, persisted.status)
        assertEquals(after.toInstant(), persisted.resolvedAt?.toInstant())
        assertEquals(ChatStatus.ACTIVE, chatRepository.findById(setup.secondChatId).orElseThrow().status)
    }

    @Test
    fun `inactivity claim that obtains the lock after automatic inactivity is due resolves the inactivity`() {
        val fixture = inactivityFixture(latestMessageMinutesAgo = 6)
        val after = fixture.inactivityDeadline.plusSeconds(1).withNano(0)

        val result = crossDeadlineWhileWaitingForChatLock(fixture.chatId, fixture.wallNow, after) {
            secondChatConversationLifecycleService.createPartnerInactivityClaim(
                connectionId = fixture.connectionId,
                requesterUserId = fixture.userBId
            )
        }.getOrThrow()

        assertNull(result.request)
        val chat = chatRepository.findById(fixture.chatId).orElseThrow()
        assertEquals(ChatStatus.ABANDONED, chat.status)
        assertEquals(ChatEndReason.SECOND_CHAT_PARTNER_INACTIVITY, chat.endedReason)
        assertTrue(secondChatResolutionRequestRepository.findAll().isEmpty())
    }

    @Test
    fun `first chat unilateral cancellation that obtains the lock after inactivity is due is rejected side-effect free`() {
        // Inactivity is due one minute after wall time; the absolute timeout ten minutes after.
        val fixture = firstChatFixture(startedMinutesAgo = 4)
        val after = fixture.inactivityDeadline.plusSeconds(1)

        val outcome = crossDeadlineWhileWaitingForChatLock(fixture.chatId, fixture.wallNow, after) {
            chatExitService.cancelChatUnilaterally(fixture.chatId, fixture.userAId)
        }

        val error = outcome.exceptionOrNull() as DomainConflictException
        assertEquals(DomainErrorCode.CHAT_ABANDONED, error.code)
        val chat = chatRepository.findById(fixture.chatId).orElseThrow()
        assertEquals(ChatStatus.ACTIVE, chat.status)
        assertNull(chat.endedAt)
        assertTrue(chatExitRequestRepository.findByChatIdOrderByCreatedAtDesc(fixture.chatId).isEmpty())
        assertEquals(0, chatEndedAuditCount(fixture.chatId))
        assertEquals(MatchState.CHAT_ACTIVE, matchRepository.findById(fixture.matchId).orElseThrow().state)
        assertEquals(1, lockRepository.countByUserIdAndEngagementType(fixture.userAId, EngagementType.MATCH))
        assertTrue(userReliabilityEventRepository.findAll().none { it.relatedChatId == fixture.chatId })

        // The canonical lifecycle path, not the exit, persists the due inactivity outcome.
        assertTrue(chatLifecycleService.processFirstChatDeadline(fixture.chatId, after))
        val resolved = chatRepository.findById(fixture.chatId).orElseThrow()
        assertEquals(ChatStatus.ABANDONED, resolved.status)
        assertEquals(ChatEndReason.INACTIVITY_TIMEOUT, resolved.endedReason)
        assertEquals(1, chatEndedAuditCount(fixture.chatId))
    }

    @Test
    fun `first chat mutual cancellation request that obtains the lock before inactivity is stamped with the post-lock clock`() {
        val fixture = firstChatFixture(startedMinutesAgo = 4)
        val after = fixture.inactivityDeadline.minusSeconds(1)

        val result = crossDeadlineWhileWaitingForChatLock(fixture.chatId, fixture.wallNow, after) {
            chatExitService.requestMutualCancellationWithResult(fixture.chatId, fixture.userAId)
        }.getOrThrow()

        assertTrue(result.created)
        val request = chatExitRequestRepository.findById(result.exitRequest.id).orElseThrow()
        assertEquals(ChatExitRequestStatus.PENDING, request.status)
        assertEquals(after.toInstant(), request.createdAt.toInstant())
        assertEquals(ChatStatus.ACTIVE, chatRepository.findById(fixture.chatId).orElseThrow().status)
    }

    @Test
    fun `first chat mutual timeout that obtains the lock at its request deadline is accepted at the post-lock clock`() {
        // Inactivity is due four minutes after wall time, well after the 20-second request deadline.
        val fixture = firstChatFixture(startedMinutesAgo = 1)
        controlledInstant.set(fixture.wallNow.toInstant())
        val pending = chatExitService.requestMutualCancellation(fixture.chatId, fixture.userAId)
        assertEquals(fixture.wallNow.toInstant(), pending.createdAt.toInstant())
        val requestDeadline = fixture.wallNow.plusSeconds(20)

        val outcome = crossDeadlineWhileWaitingForChatLock(fixture.chatId, requestDeadline.minusSeconds(1), requestDeadline) {
            chatExitService.timeoutMutualCancellation(fixture.chatId, pending.id, fixture.userAId)
        }.getOrThrow()

        assertEquals(ChatExitRequestStatus.TIMED_OUT, outcome.exitRequest.status)
        val request = chatExitRequestRepository.findById(pending.id).orElseThrow()
        assertEquals(ChatExitRequestStatus.TIMED_OUT, request.status)
        assertEquals(requestDeadline.toInstant(), request.resolvedAt?.toInstant())
        val chat = chatRepository.findById(fixture.chatId).orElseThrow()
        assertEquals(ChatStatus.CANCELLED, chat.status)
        assertEquals(ChatEndReason.MUTUAL_CANCEL, chat.endedReason)
        assertEquals(requestDeadline.toInstant(), chat.endedAt?.toInstant())
        assertEquals(MatchState.CHAT_REJECTED, matchRepository.findById(fixture.matchId).orElseThrow().state)
    }

    private data class FirstChatFixture(
        val matchId: UUID,
        val chatId: UUID,
        val userAId: UUID,
        val userBId: UUID,
        val wallNow: OffsetDateTime,
        val inactivityDeadline: OffsetDateTime
    )

    /**
     * Committed active First Chat without messages that started [startedMinutesAgo] minutes before
     * a whole-second wall time, so inactivity is due `5 - startedMinutesAgo` minutes after it; the
     * absolute timeout is ten minutes after wall time.
     */
    private fun firstChatFixture(startedMinutesAgo: Long): FirstChatFixture {
        val wallNow = OffsetDateTime.now().withNano(0)
        return TransactionTemplate(manager).execute {
            val s = createMatchWithFirstChat("clock-after-lock-exit")
            val chat = chatRepository.findById(s.firstChatId).orElseThrow()
            chat.startedAt = wallNow.minusMinutes(startedMinutesAgo)
            chat.timeoutAt = wallNow.plusMinutes(10)
            chat.lastMessageAt = null
            chatRepository.saveAndFlush(chat)
            FirstChatFixture(
                matchId = s.matchId,
                chatId = s.firstChatId,
                userAId = s.userAId,
                userBId = s.userBId,
                wallNow = wallNow,
                inactivityDeadline = chat.startedAt.plusMinutes(5)
            )
        }!!
    }

    private fun chatEndedAuditCount(chatId: UUID): Int =
        auditEventRepository.findAll().count {
            it.eventType == AuditEventType.CHAT_ENDED &&
                it.aggregateType == AuditAggregateType.CHAT &&
                it.aggregateId == chatId
        }

    private data class InactivityFixture(
        val connectionId: UUID,
        val chatId: UUID,
        val userAId: UUID,
        val userBId: UUID,
        val latestMessageId: UUID,
        val wallNow: OffsetDateTime,
        val inactivityDeadline: OffsetDateTime
    )

    /**
     * Committed active Second Chat whose latest message is B's, so automatic inactivity (A must
     * answer) is due `10 - latestMessageMinutesAgo` minutes after wall time.
     */
    private fun inactivityFixture(latestMessageMinutesAgo: Long): InactivityFixture {
        val wallNow = OffsetDateTime.now()
        return TransactionTemplate(manager).execute {
            val s = createActiveSecondChat()
            startConversationAt(s.secondChatId, wallNow.minusMinutes(20))
            sendMessageOrThrow(s.secondChatId, s.userAId, "Hola", wallNow.minusMinutes(12))
            val latest = sendMessageOrThrow(s.secondChatId, s.userBId, "¿Seguís ahí?", wallNow.minusMinutes(latestMessageMinutesAgo))
            InactivityFixture(
                connectionId = s.connectionId,
                chatId = s.secondChatId,
                userAId = s.userAId,
                userBId = s.userBId,
                latestMessageId = latest.id,
                wallNow = wallNow,
                inactivityDeadline = latest.sentAt.plusMinutes(10)
            )
        }!!
    }

    private fun startConversationAt(chatId: UUID, startedAt: OffsetDateTime) {
        val chat = chatRepository.findById(chatId).orElseThrow()
        chat.conversationStartedAt = startedAt
        chatRepository.saveAndFlush(chat)
    }

    /**
     * Runs [action] while another committed-mode transaction holds the Chat row lock. The
     * controlled clock reads [before] until PostgreSQL shows the action waiting for that lock,
     * then [after]; the lock is released only after the move.
     */
    private fun <T> crossDeadlineWhileWaitingForChatLock(
        chatId: UUID,
        before: OffsetDateTime,
        after: OffsetDateTime,
        action: () -> T
    ): Result<T> {
        val tx = TransactionTemplate(manager)
        controlledInstant.set(before.toInstant())
        val locked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val holder = pool.submit {
                tx.executeWithoutResult {
                    checkNotNull(chatRepository.findByIdForUpdate(chatId))
                    locked.countDown()
                    check(release.await(30, TimeUnit.SECONDS)) { "lock holder was never released" }
                }
            }
            assertTrue(locked.await(20, TimeUnit.SECONDS))
            val actor = pool.submit(Callable { runCatching(action) })
            awaitWaitingRowLock()
            controlledInstant.set(after.toInstant())
            release.countDown()
            holder.get(20, TimeUnit.SECONDS)
            return actor.get(20, TimeUnit.SECONDS)
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    private fun awaitWaitingRowLock() {
        val giveUpAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (
            jdbcTemplate.queryForObject(
                // A row-lock waiter blocks on the holder's transactionid lock (no database column).
                "select count(*) from pg_locks where not granted",
                Int::class.java
            ) == 0
        ) {
            check(System.nanoTime() < giveUpAt) { "operation never waited for the Chat lock" }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5))
        }
    }
}
