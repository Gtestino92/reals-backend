package com.reals.backend.service.music

import org.springframework.beans.factory.annotation.Value
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.time.*
import java.util.UUID

internal val pacific = ZoneId.of("America/Los_Angeles")

internal data class BudgetDay(val date: LocalDate, val reset: Instant)

internal fun budgetDay(now: Instant): BudgetDay {
    val date = now.atZone(pacific).toLocalDate()
    return BudgetDay(date, date.plusDays(1).atStartOfDay(pacific).toInstant())
}

@Service
class MusicBudget(
    private val db: JdbcTemplate, private val tx: TransactionTemplate, private val clock: Clock,
    private val metrics: io.micrometer.core.instrument.MeterRegistry,
    @Value("\${music.search-daily:90}") private val searches: Int,
    @Value("\${music.user-search-daily:5}") private val userSearches: Int,
    @Value("\${music.metadata-daily:9000}") private val metadata: Int,
    @Value("\${music.user-metadata-daily:60}") private val userMetadata: Int
) {

    private fun limits(search: Boolean, user: UUID?) = buildMap {
        val bucket = if (search) "search" else "metadata"
        put(bucket, if (search) searches else metadata)
        if (user != null) put("$bucket-$user", if (search) userSearches else userMetadata)
    }

    private fun used(day: LocalDate, bucket: String) =
        db.queryForObject(
            "select coalesce(max(used),0) from music_budget where budget_day=? and bucket=?",
            Int::class.java,
            day,
            bucket
        )!!

    fun unavailable(user: UUID): MusicError? {
        val day = budgetDay(clock.instant())
        return (limits(true, user) + limits(false, null)).entries.firstOrNull { used(day.date, it.key) >= it.value }
            ?.let { MusicError(429, "MUSIC_DAILY_LIMIT", day.reset) }
    }

    fun <T> call(search: Boolean, user: UUID?, operation: () -> T): T {
        val buckets = limits(search, user)
        val leaseBucket = if (search && user != null) "search-$user" else null
        val (day, lease) = tx.execute {
            db.queryForObject("select id from music_budget_lock where id=1 for update", Int::class.java)
            val now = clock.instant()
            val day = budgetDay(now)
            val lease = now.plusSeconds(60).atOffset(ZoneOffset.UTC).withNano(0)
            if (search && used(day.date, "metadata") >= metadata) throw MusicError(429, "MUSIC_DAILY_LIMIT", day.reset)
            buckets.forEach { (bucket, limit) ->
                val count = used(day.date, bucket)
                if (count >= limit) throw MusicError(429, "MUSIC_DAILY_LIMIT", day.reset)
                if (bucket == leaseBucket && db.queryForObject(
                        "select count(*) from music_budget where bucket=? and lease_until>?", Int::class.java,
                        bucket, clock.instant().atOffset(ZoneOffset.UTC)
                    )!! > 0
                ) throw MusicError(429, "MUSIC_SEARCH_BUSY")
                val until = if (bucket == leaseBucket) lease else null
                if (count == 0) db.update(
                    "insert into music_budget(budget_day,bucket,used,lease_until) values(?,?,1,?)",
                    day.date,
                    bucket,
                    until
                )
                else db.update(
                    "update music_budget set used=used+1, lease_until=? where budget_day=? and bucket=?",
                    until,
                    day.date,
                    bucket
                )
            }
            day to lease
        }
        metrics.counter("music.provider.reservations", "operation", if (search) "search" else "metadata").increment()
        try {
            return operation()
        } catch (e: MusicError) {
            if (e.code == "MUSIC_PROVIDER_QUOTA" && e.retryAt == null) {
                val bucket = buckets.entries.first()
                db.update(
                    "update music_budget set used=? where budget_day=? and bucket=?",
                    bucket.value,
                    day.date,
                    bucket.key
                )
                throw MusicError(429, e.code, day.reset)
            }
            throw e
        } finally {
            if (leaseBucket != null) db.update(
                "update music_budget set lease_until=null where budget_day=? and bucket=? and lease_until=?",
                day.date,
                leaseBucket,
                lease
            )
        }
    }
}
