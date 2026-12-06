package com.reals.backend.service

import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.Clock
import java.time.Duration
import java.time.OffsetDateTime

/**
 * Deadline-driven lifecycle transitions. The tag values are a closed, bounded set;
 * no user, chat, connection or request identifier is ever used as a tag.
 */
enum class LifecycleDeadlineTransition(val tagValue: String) {
    FIRST_CHAT_ABSOLUTE_TIMEOUT("first_chat_absolute_timeout"),
    FIRST_CHAT_INACTIVITY("first_chat_inactivity"),
    SECOND_CHAT_NO_SHOW_CLAIM("second_chat_no_show_claim"),
    SECOND_CHAT_HARD_CUTOFF_NO_SHOW("second_chat_hard_cutoff_no_show"),
    SECOND_CHAT_MUTUAL_COMPLETION_TIMEOUT("second_chat_mutual_completion_timeout"),
    SECOND_CHAT_PARTNER_INACTIVITY_CLAIM("second_chat_partner_inactivity_claim"),
    SECOND_CHAT_AUTOMATIC_INACTIVITY("second_chat_automatic_inactivity"),
    SECOND_CHAT_INITIAL_SILENCE("second_chat_initial_silence"),
    SECOND_CHAT_ABSOLUTE_TIMEOUT("second_chat_absolute_timeout")
}

/** Which kind of entry point applied the transition. */
enum class LifecycleTransitionTrigger(val tagValue: String) {
    SCHEDULER("scheduler"),
    REQUEST("request")
}

interface LifecycleTransitionMetrics {

    /**
     * Records one applied deadline transition as deadline-to-commit latency.
     *
     * [deadline] is the business deadline of the logical transition. The elapsed time is read
     * from the application clock when the surrounding transaction has committed successfully
     * (`commitObservedAt - deadline`), not from the clock the transition used for its own
     * eligibility decision. Rolled-back attempts are never observed. Without an active
     * transaction synchronization the observation is taken immediately.
     */
    fun recordDeadlineTransition(
        transition: LifecycleDeadlineTransition,
        trigger: LifecycleTransitionTrigger,
        deadline: OffsetDateTime
    )

    companion object {
        fun noop(): LifecycleTransitionMetrics = NoopLifecycleTransitionMetrics
    }
}

private object NoopLifecycleTransitionMetrics : LifecycleTransitionMetrics {
    override fun recordDeadlineTransition(
        transition: LifecycleDeadlineTransition,
        trigger: LifecycleTransitionTrigger,
        deadline: OffsetDateTime
    ) = Unit
}

@Component
class MicrometerLifecycleTransitionMetrics internal constructor(
    private val meterRegistry: MeterRegistry,
    private val clock: Clock
) : LifecycleTransitionMetrics {

    @Autowired
    constructor(meterRegistry: MeterRegistry) : this(meterRegistry, Clock.systemUTC())

    override fun recordDeadlineTransition(
        transition: LifecycleDeadlineTransition,
        trigger: LifecycleTransitionTrigger,
        deadline: OffsetDateTime
    ) {
        val deadlineInstant = deadline.toInstant()
        val record = {
            // Read the clock only once the commit succeeded, so the duration covers scheduler
            // cadence, candidate backlog, lock waits and the commit itself. A deadline later than
            // the commit clock (an explicit request/test clock ahead of wall time, or clock skew
            // between instances) cannot be a real latency and is clamped to zero.
            val lag = Duration.between(deadlineInstant, clock.instant()).takeUnless { it.isNegative } ?: Duration.ZERO
            Timer.builder(DEADLINE_LAG)
                .description("Delay between an authoritative lifecycle deadline and the successful commit of its transition")
                .tag(TRANSITION, transition.tagValue)
                .tag(TRIGGER, trigger.tagValue)
                .register(meterRegistry)
                .record(lag)
        }

        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(
                object : TransactionSynchronization {
                    override fun afterCommit() = record()
                }
            )
        } else {
            record()
        }
    }

    companion object {
        const val DEADLINE_LAG = "reals.lifecycle.deadline.lag"

        private const val TRANSITION = "transition"
        private const val TRIGGER = "trigger"
    }
}
