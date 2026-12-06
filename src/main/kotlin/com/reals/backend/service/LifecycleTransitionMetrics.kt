package com.reals.backend.service

import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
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
     * Records one applied deadline transition. [decidedAt] is the authoritative clock the
     * transition used for its own eligibility decision (the scheduler run clock or the
     * request clock), so the recorded lag is `decidedAt - deadline`, floored at zero.
     * Implementations must only publish the observation once the surrounding transaction
     * commits, so rolled-back attempts are never counted.
     */
    fun recordDeadlineTransition(
        transition: LifecycleDeadlineTransition,
        trigger: LifecycleTransitionTrigger,
        deadline: OffsetDateTime,
        decidedAt: OffsetDateTime
    )

    companion object {
        fun noop(): LifecycleTransitionMetrics = NoopLifecycleTransitionMetrics
    }
}

private object NoopLifecycleTransitionMetrics : LifecycleTransitionMetrics {
    override fun recordDeadlineTransition(
        transition: LifecycleDeadlineTransition,
        trigger: LifecycleTransitionTrigger,
        deadline: OffsetDateTime,
        decidedAt: OffsetDateTime
    ) = Unit
}

@Component
class MicrometerLifecycleTransitionMetrics(
    private val meterRegistry: MeterRegistry
) : LifecycleTransitionMetrics {

    override fun recordDeadlineTransition(
        transition: LifecycleDeadlineTransition,
        trigger: LifecycleTransitionTrigger,
        deadline: OffsetDateTime,
        decidedAt: OffsetDateTime
    ) {
        val lag = Duration.between(deadline, decidedAt).takeUnless { it.isNegative } ?: Duration.ZERO
        val record = {
            Timer.builder(DEADLINE_LAG)
                .description("Delay between an authoritative lifecycle deadline and the committed transition decision")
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
