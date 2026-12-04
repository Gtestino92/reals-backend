package com.reals.backend.integration.postgres

import com.reals.backend.domain.ActiveEngagementLock
import com.reals.backend.domain.ChatStatus
import com.reals.backend.domain.EngagementType
import com.reals.backend.domain.Match
import com.reals.backend.domain.MatchState
import com.reals.backend.repository.matching.MatchmakingPairExclusionPolicy
import com.reals.backend.service.exception.DomainConflictException
import com.reals.backend.service.exception.DomainErrorCode
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate

class SecondChatEngagementPostgresIT : PostgresITBase() {
    @Autowired
    private lateinit var manager: PlatformTransactionManager

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    fun `rollback and concurrent replay preserve committed capacity`() {
        val tx = TransactionTemplate(manager)
        val setup = tx.execute { createActiveSecondChat() }!!
        val match = matchService.findByIdOrThrow(setup.matchId)
        val started = chatRepository.findById(setup.secondChatId).orElseThrow().conversationStartedAt!!
        fun resolve() = secondChatConversationLifecycleService.processInitialSilence(setup.secondChatId, started.plusMinutes(10))
        tx.executeWithoutResult {
            assertTrue(resolve())
            assertNoConnectionLocks(setup.userAId, setup.userBId)
            it.setRollbackOnly()
        }
        assertEquals(ChatStatus.ACTIVE, chatRepository.findById(setup.secondChatId).orElseThrow().status)
        for (id in listOf(setup.userAId, setup.userBId)) {
            assertEquals(1, lockRepository.countByUserIdAndEngagementType(id, EngagementType.CONNECTION))
        }
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val replay = pool.submit {
                start.await()
                assertEquals(setup.connectionId, connectionService.createFromMatch(match).id)
            }
            val termination = pool.submit {
                start.await()
                assertTrue(resolve())
            }
            start.countDown()
            replay.get(20, TimeUnit.SECONDS)
            termination.get(20, TimeUnit.SECONDS)
        } finally {
            pool.shutdownNow()
        }
        connectionService.createFromMatch(match)
        assertNoConnectionLocks(setup.userAId, setup.userBId)
        assertThrows(IllegalStateException::class.java) { connectionService.activateScheduling(setup.connectionId) }
        val newerMatch = matchRepository.saveAndFlush(Match(
            userAId = setup.userAId, userBId = setup.userBId, state = MatchState.VISUAL_APPROVED
        ))
        val newer = connectionService.createFromMatch(newerMatch)
        tx.executeWithoutResult { chatRepository.updateReadOnlyUntil(setup.secondChatId, OffsetDateTime.now().minusSeconds(1)) }
        assertTrue(chatLifecycleService.closeExpiredReadOnlySecondChat(setup.secondChatId))
        connectionService.createFromMatch(match)
        for (id in listOf(setup.userAId, setup.userBId)) {
            assertEquals(1, lockRepository.countByUserIdAndEngagementType(id, EngagementType.CONNECTION))
            assertTrue(lockRepository.existsByUserIdAndEngagementIdAndEngagementType(id, newer.id, EngagementType.CONNECTION))
        }
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    fun `admission and Home see release only after the terminal transaction commits`() {
        val tx = TransactionTemplate(manager)
        val setup = tx.execute { createActiveSecondChat() }!!
        val other = userService.createUser("admission-${UUID.randomUUID()}@example.com").id
        val participants = listOf(setup.userAId, setup.userBId)
        val versions = participants.associateWith { homeStatusService.getOrCreateStatus(it).version }
        tx.executeWithoutResult {
            repeat(3) {
                lockRepository.save(ActiveEngagementLock(userId = setup.userAId,
                    engagementId = UUID.randomUUID(), engagementType = EngagementType.CONNECTION))
            }
            chatRepository.updateTimeoutAt(setup.secondChatId, OffsetDateTime.now().minusSeconds(1))
        }

        val resolved = CountDownLatch(1)
        val commit = CountDownLatch(1)
        val pool = Executors.newSingleThreadExecutor()
        try {
            val worker = pool.submit {
                tx.executeWithoutResult {
                    assertTrue(chatLifecycleService.expireSecondChatToReadOnly(setup.secondChatId))
                    resolved.countDown()
                    assertTrue(commit.await(20, TimeUnit.SECONDS))
                }
            }
            assertTrue(resolved.await(20, TimeUnit.SECONDS))
            val error = assertThrows(DomainConflictException::class.java) {
                matchService.createMatch(setup.userAId, other)
            }
            assertEquals(DomainErrorCode.ACTIVE_CONNECTION_LIMIT_REACHED, error.code)
            commit.countDown()
            worker.get(20, TimeUnit.SECONDS)
        } finally {
            commit.countDown()
            pool.shutdownNow()
        }
        participants.forEach {
            val home = homeStatusService.getOrCreateStatus(it)
            assertEquals(versions.getValue(it) + 1, home.version)
            assertTrue(home.dirty)
        }
        matchService.createMatch(setup.userAId, other)
        assertEquals(3, lockRepository.countByUserIdAndEngagementType(setup.userAId, EngagementType.CONNECTION))
    }

    @Test
    fun `discovery and admission share active and historical policies through cleanup`() {
        val s = createActiveSecondChat()
        enqueueForMatchmaking(s.userAId)
        enqueueForMatchmaking(s.userBId)
        val anchor = matchmakingQueueRepository.findByUserId(s.userAId)!!.id
        fun checkPolicies(active: Boolean, endedAt: OffsetDateTime) {
            for (excludeActive in listOf(false, true)) for (history in listOf(false, true)) {
                val policy = MatchmakingPairExclusionPolicy(excludeActive, history)
                for (delta in listOf(-1L, 0L, 1L)) {
                    val cutoff = endedAt.plusSeconds(delta).takeIf { history }
                    val expected = if (active) !excludeActive else !history || delta >= 0
                    val reason = matchmakingPairEligibilityRepository.findBlockingReason(
                        s.userAId, s.userBId, policy, cutoff, cutoff, cutoff
                    )
                    val candidates = matchmakingCandidateRepository.findEligiblePartnerCandidates(
                        anchor, 10, endedAt.toLocalDate(), endedAt, policy, cutoff, cutoff, cutoff
                    )
                    assertEquals(expected, reason == null)
                    assertEquals(expected, candidates.isNotEmpty())
                }
            }
        }
        val chat = chatRepository.findById(s.secondChatId).orElseThrow()
        val end = chat.conversationStartedAt!!.plusMinutes(10).withNano(0).plusSeconds(1)
        checkPolicies(true, end)
        assertTrue(secondChatConversationLifecycleService.processInitialSilence(chat.id, end))
        chatRepository.flush()
        checkPolicies(false, end)
        chatRepository.updateReadOnlyUntil(chat.id, OffsetDateTime.now().minusSeconds(1))
        assertTrue(chatLifecycleService.closeExpiredReadOnlySecondChat(chat.id))
        chatRepository.flush()
        checkPolicies(false, end)
    }
}
