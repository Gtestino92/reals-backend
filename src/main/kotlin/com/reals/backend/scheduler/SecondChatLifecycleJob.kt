package com.reals.backend.scheduler

import com.reals.backend.repository.ScheduleNegotiationRepository
import com.reals.backend.service.ChatLifecycleService
import com.reals.backend.service.SecondChatConversationLifecycleService
import com.reals.backend.service.SecondChatLifecycleService
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.data.domain.PageRequest
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Owns second-chat lifecycle transitions after scheduling confirmation in two lanes:
 *
 * - Deadline lane ([runDeadlines], ShedLock `SecondChatDeadlineJob`): user-visible deadlines
 *   that end or change an interaction a participant may be looking at. In order: expired
 *   no-show claims, hard-cutoff no-shows, expired mutual-completion requests, expired partner
 *   inactivity claims, initial silence, automatic partner inactivity and ACTIVE absolute
 *   timeout. It runs on a short cadence.
 * - Retention lane ([run], ShedLock `SecondChatLifecycleJob`): backstops and cleanup measured in
 *   hours: confirmed windows that expired without a chat, AVAILABLE chat timeout and read-only
 *   retention cleanup. It keeps the slower cadence.
 *
 * Both lanes fetch bounded, deterministically ordered candidates (`batch-size + 1` to detect
 * backlog) and revalidate every candidate under its aggregate lock in its own transaction, so
 * stale candidates, repeated runs and other application instances are no-ops.
 *
 * Each lane runs its candidate queries in one read-only transaction. Under READ COMMITTED every
 * query still takes its own snapshot, exactly as with one transaction per query; only the
 * per-query BEGIN/COMMIT round trips are removed. Transitions never run inside it.
 */
@Component
class SecondChatLifecycleJob(
    private val chatLifecycleService: ChatLifecycleService,
    private val secondChatLifecycleService: SecondChatLifecycleService,
    private val secondChatConversationLifecycleService: SecondChatConversationLifecycleService,
    private val negotiationRepository: ScheduleNegotiationRepository,

    @param:Value("\${chat.second-chat.duration-minutes:120}")
    private val secondChatDurationMinutes: Long = 120,

    @param:Value("\${scheduler.second-chat-lifecycle-job.batch-size:100}")
    private val batchSize: Int = 100,
    private val schedulerMetrics: SchedulerMetrics = SchedulerMetrics.noop(),
    transactionManager: PlatformTransactionManager? = null
) {

    private val log = LoggerFactory.getLogger(javaClass)
    private val discoveryTransaction = transactionManager?.let {
        TransactionTemplate(it).apply { isReadOnly = true }
    }

    @Scheduled(fixedDelayString = "\${scheduler.second-chat-deadline-job.fixed-delay}")
    @SchedulerLock(
        name = DEADLINE_JOB_NAME,
        lockAtLeastFor = "\${scheduler.second-chat-deadline-job.lock-at-least-for:PT5S}",
        lockAtMostFor = "PT5M"
    )
    fun runDeadlines() {
        processSecondChatDeadlines()
    }

    @Scheduled(fixedDelayString = "\${scheduler.second-chat-lifecycle-job.fixed-delay}")
    @SchedulerLock(
        name = RETENTION_JOB_NAME,
        lockAtLeastFor = "PT30S",
        lockAtMostFor = "PT5M"
    )
    fun run() {
        processSecondChatRetention()
    }

    /** Local/hosted dev tooling: one deterministic pass of both lanes, deadlines first. */
    fun runNowForDev() {
        processSecondChatLifecycle()
    }

    internal fun processSecondChatLifecycle(): JobRunSummary {
        val deadlines = processSecondChatDeadlines()
        val retention = processSecondChatRetention()
        return JobRunSummary(
            processed = deadlines.processed + retention.processed,
            succeeded = deadlines.succeeded + retention.succeeded,
            skipped = deadlines.skipped + retention.skipped,
            failed = deadlines.failed + retention.failed
        )
    }

    internal fun processSecondChatDeadlines(): JobRunSummary {
        require(batchSize > 0) { "scheduler.second-chat-lifecycle-job.batch-size must be positive" }
        val startedAt = System.nanoTime()
        val now = OffsetDateTime.now()
        val lane = LaneRun(DEADLINE_JOB_NAME)

        val candidates = discoverCandidates {
            listOf(
                lane.fetch {
                    secondChatLifecycleService.findExpiredPendingNoShowClaimIds(now = now, limit = it)
                },
                lane.fetch {
                    secondChatLifecycleService.findHardCutoffNoShowConnectionIds(now = now, limit = it)
                },
                lane.fetch {
                    secondChatConversationLifecycleService.findExpiredMutualCompletionRequestIds(now = now, limit = it)
                },
                lane.fetch {
                    secondChatConversationLifecycleService.findExpiredPartnerInactivityClaimIds(now = now, limit = it)
                },
                lane.fetch {
                    secondChatConversationLifecycleService.findInitialSilenceDueChatIds(now = now, limit = it)
                },
                lane.fetch {
                    secondChatConversationLifecycleService.findAutomaticInactivityDueChatIds(now = now, limit = it)
                },
                lane.fetch {
                    secondChatConversationLifecycleService.findTimedOutActiveChatIds(now = now, limit = it)
                }
            )
        }
        val expiredNoShowClaims = candidates[0]
        val hardCutoffNoShows = candidates[1]
        val expiredMutualCompletionRequests = candidates[2]
        val expiredPartnerInactivityClaims = candidates[3]
        val initialSilenceDue = candidates[4]
        val automaticInactivityDue = candidates[5]
        val timedOutActive = candidates[6]

        lane.process(expiredNoShowClaims, "process expired no-show claim request") {
            secondChatLifecycleService.processExpiredNoShowClaim(it, now)
        }
        lane.process(hardCutoffNoShows, "resolve hard-cutoff no-show connection") {
            secondChatLifecycleService.resolveHardCutoffNoShow(connectionId = it, now = now)
        }
        lane.process(expiredMutualCompletionRequests, "process expired mutual completion request") {
            secondChatConversationLifecycleService.processExpiredMutualCompletionRequest(it, now)
        }
        lane.process(expiredPartnerInactivityClaims, "process expired partner inactivity claim") {
            secondChatConversationLifecycleService.processExpiredPartnerInactivityClaim(it, now)
        }
        lane.process(initialSilenceDue, "process initial silence second chat") {
            secondChatConversationLifecycleService.processInitialSilence(it, now)
        }
        lane.process(automaticInactivityDue, "process automatic second-chat inactivity chat") {
            secondChatConversationLifecycleService.processAutomaticInactivity(it, now)
        }
        lane.process(timedOutActive, "expire active second chat to read-only chat") {
            secondChatConversationLifecycleService.processAbsoluteTimeout(it, now)
        }

        return lane.complete(startedAt)
    }

    internal fun processSecondChatRetention(): JobRunSummary {
        require(batchSize > 0) { "scheduler.second-chat-lifecycle-job.batch-size must be positive" }
        val startedAt = System.nanoTime()
        val now = OffsetDateTime.now()
        val lane = LaneRun(RETENTION_JOB_NAME)

        val candidates = discoverCandidates {
            listOf(
                lane.fetch {
                    negotiationRepository.findExpiredConfirmedScheduledNegotiationConnectionIdsWithoutSecondChat(
                        expiresBefore = now.minusMinutes(secondChatDurationMinutes),
                        pageable = PageRequest.of(0, it)
                    )
                },
                lane.fetch {
                    chatLifecycleService.findTimedOutAvailableSecondChatIds(now = now, limit = it)
                },
                lane.fetch {
                    chatLifecycleService.findExpiredReadOnlySecondChatIds(now = now, limit = it)
                }
            )
        }
        val expiredScheduledWithoutChat = candidates[0]
        val timedOutAvailable = candidates[1]
        val expiredReadOnly = candidates[2]

        lane.process(expiredScheduledWithoutChat, "close expired scheduled second-chat window connection") { connectionId ->
            val confirmedDateTime = negotiationRepository.findByConnectionId(connectionId)?.confirmedDateTime
            confirmedDateTime != null &&
                chatLifecycleService.closeExpiredScheduledSecondChatWindow(
                    connectionId = connectionId,
                    confirmedDateTime = confirmedDateTime
                )
        }
        lane.process(timedOutAvailable, "close expired unactivated second chat") {
            chatLifecycleService.closeExpiredUnactivatedSecondChat(it)
        }
        lane.process(expiredReadOnly, "close read-only second chat") {
            chatLifecycleService.closeExpiredReadOnlySecondChat(it)
        }

        return lane.complete(startedAt)
    }

    /** Runs a lane's candidate queries in one read-only transaction when a manager is available. */
    private fun discoverCandidates(
        discovery: () -> List<SchedulerBatch<UUID>>
    ): List<SchedulerBatch<UUID>> =
        discoveryTransaction?.let { requireNotNull(it.execute { discovery() }) } ?: discovery()

    private inner class LaneRun(
        private val jobName: String
    ) {
        private var processed = 0
        private var succeeded = 0
        private var skipped = 0
        private var failed = 0
        private var fetched = 0
        private var backlogRemaining = false

        fun <T> fetch(candidates: (limit: Int) -> List<T>): SchedulerBatch<T> =
            boundedSchedulerBatch(
                fetchedCandidates = candidates(batchSize + 1),
                batchSize = batchSize
            ).also {
                fetched += it.fetched
                backlogRemaining = backlogRemaining || it.backlogRemaining
            }

        fun <T> process(
            batch: SchedulerBatch<T>,
            description: String,
            transition: (T) -> Boolean
        ) {
            batch.items.forEach { candidate ->
                processed += 1
                try {
                    if (transition(candidate)) {
                        succeeded += 1
                    } else {
                        skipped += 1
                    }
                } catch (ex: Exception) {
                    failed += 1
                    log.error("{} - failed to {}={}", jobName, description, candidate, ex)
                }
            }
        }

        fun complete(startedAt: Long): JobRunSummary {
            val summary =
                JobRunSummary(
                    processed = processed,
                    succeeded = succeeded,
                    skipped = skipped,
                    failed = failed
                )
            log.logBatchComplete(
                jobName = jobName,
                batchSize = batchSize,
                fetched = fetched,
                backlogRemaining = backlogRemaining
            )
            log.logJobSummary(
                jobName = jobName,
                summary = summary,
                startedAt = startedAt,
                schedulerMetrics = schedulerMetrics,
                backlogRemaining = backlogRemaining
            )
            return summary
        }
    }

    companion object {
        const val DEADLINE_JOB_NAME = "SecondChatDeadlineJob"
        const val RETENTION_JOB_NAME = "SecondChatLifecycleJob"
    }
}
