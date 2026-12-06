package com.reals.backend.scheduler

import org.slf4j.Logger

internal data class SchedulerBatch<T>(
    val items: List<T>,
    val fetched: Int,
    val backlogRemaining: Boolean
)

internal fun <T> boundedSchedulerBatch(
    fetchedCandidates: List<T>,
    batchSize: Int
): SchedulerBatch<T> {
    require(batchSize > 0) { "scheduler job batch-size must be positive" }
    return SchedulerBatch(
        items = fetchedCandidates.take(batchSize),
        fetched = fetchedCandidates.size,
        backlogRemaining = fetchedCandidates.size > batchSize
    )
}

internal fun Logger.logBatchComplete(
    jobName: String,
    batchSize: Int,
    fetched: Int,
    backlogRemaining: Boolean
) {
    val message = "{} - batch complete batchSize={} fetched={} backlogRemaining={}"
    // Idle runs log at DEBUG, matching logJobSummary, so short cadences do not flood INFO logs.
    if (fetched == 0 && !backlogRemaining) {
        debug(message, jobName, batchSize, fetched, backlogRemaining)
    } else {
        info(message, jobName, batchSize, fetched, backlogRemaining)
    }
}
