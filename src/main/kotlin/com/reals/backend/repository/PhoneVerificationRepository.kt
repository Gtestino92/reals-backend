package com.reals.backend.repository

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.time.OffsetDateTime
import java.util.UUID

class PhoneAssociationRow(
    val userId: UUID,
    val phoneDigest: ByteArray,
    val keyVersion: Int,
    val provider: String,
    val regionCode: String,
    val lastDigits: String,
    val verifiedAt: OffsetDateTime
)

class PhoneVerificationAttemptRow(
    val id: UUID,
    val userId: UUID,
    val phoneDigest: ByteArray?,
    val keyVersion: Int,
    val createdAt: OffsetDateTime,
    val expiresAt: OffsetDateTime,
    val provider: String,
    val closedAt: OffsetDateTime?
) {
    val open: Boolean get() = closedAt == null
}

data class PhoneAttemptUsage(val count: Int, val oldestCreatedAt: OffsetDateTime?)

enum class PhoneAttemptOutcome { COMPLETED, SUPERSEDED, REMOVED, ACCOUNT_DELETED }

/**
 * Phone verification persistence. Digests are bound as statement parameters and never logged; callers
 * must not log data-access exceptions from this repository because PostgreSQL constraint details can
 * contain key values.
 */
@Repository
class PhoneVerificationRepository(private val jdbc: JdbcTemplate) {

    fun keyStateVersion(): Int? =
        jdbc.query("select key_version from phone_verification_key_state where id = 1") { rs, _ -> rs.getInt(1) }
            .singleOrNull()

    /** Creates the key state on first use; returns the stored key version (possibly a different one). */
    fun ensureKeyState(version: Int): Int {
        jdbc.update("insert into phone_verification_key_state(id, key_version) values (1, ?) on conflict (id) do nothing", version)
        return requireNotNull(keyStateVersion())
    }

    fun findAssociation(userId: UUID): PhoneAssociationRow? =
        jdbc.query("select * from phone_verifications where user_id = ?", { rs, _ -> rs.toAssociation() }, userId)
            .singleOrNull()

    fun findAssociationOwner(phoneDigest: ByteArray): UUID? =
        jdbc.query("select user_id from phone_verifications where phone_digest = ?", { rs, _ ->
            rs.getObject(1, UUID::class.java)
        }, phoneDigest).singleOrNull()

    fun findTelegramOwner(phoneDigest: ByteArray): UUID? =
        jdbc.query("select user_id from phone_verifications where phone_digest = ? and provider = 'TELEGRAM'", { rs, _ ->
            rs.getObject(1, UUID::class.java)
        }, phoneDigest).singleOrNull()

    fun deleteAssociation(userId: UUID): Int =
        jdbc.update("delete from phone_verifications where user_id = ?", userId)

    fun insertAssociation(
        userId: UUID,
        phoneDigest: ByteArray,
        keyVersion: Int,
        provider: String,
        regionCode: String,
        lastDigits: String,
        verifiedAt: OffsetDateTime
    ) {
        jdbc.update(
            """
            insert into phone_verifications(user_id, phone_digest, key_version, provider, region_code, last_digits, verified_at)
            values (?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
            userId, phoneDigest, keyVersion, provider, regionCode, lastDigits, verifiedAt
        )
    }

    fun findAttempt(id: UUID): PhoneVerificationAttemptRow? =
        jdbc.query("select * from phone_verification_attempts where id = ?", { rs, _ -> rs.toAttempt() }, id)
            .singleOrNull()

    /** Locks the attempt row. Callers must already hold the owning user's row lock (users -> attempt order). */
    fun lockAttempt(id: UUID): PhoneVerificationAttemptRow? =
        jdbc.query("select * from phone_verification_attempts where id = ? for update", { rs, _ -> rs.toAttempt() }, id)
            .singleOrNull()

    fun attemptUsageSince(userId: UUID, since: OffsetDateTime): PhoneAttemptUsage =
        jdbc.query(
            "select count(*), min(created_at) from phone_verification_attempts where user_id = ? and created_at > ?",
            { rs, _ -> PhoneAttemptUsage(rs.getInt(1), rs.getObject(2, OffsetDateTime::class.java)) },
            userId, since
        ).single()

    fun insertAttempt(
        id: UUID,
        userId: UUID,
        phoneDigest: ByteArray?,
        keyVersion: Int,
        createdAt: OffsetDateTime,
        expiresAt: OffsetDateTime,
        provider: String
    ) {
        jdbc.update(
            """
            insert into phone_verification_attempts(id, user_id, open_owner_id, phone_digest, key_version, created_at, expires_at, provider)
            values (?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
            id, userId, userId, phoneDigest, keyVersion, createdAt, expiresAt, provider
        )
    }

    fun reserveExchange(id: UUID): Boolean = jdbc.update(
        "update phone_verification_attempts set exchange_reserved = true where id = ? and not exchange_reserved",
        id
    ) == 1

    fun closeAttempt(id: UUID, outcome: PhoneAttemptOutcome, now: OffsetDateTime): Int =
        jdbc.update(
            "update phone_verification_attempts set open_owner_id = null, closed_at = ?, outcome = ? where id = ? and closed_at is null",
            now, outcome.name, id
        )

    fun closeOpenAttempts(userId: UUID, outcome: PhoneAttemptOutcome, now: OffsetDateTime): Int =
        jdbc.update(
            "update phone_verification_attempts set open_owner_id = null, closed_at = ?, outcome = ? where open_owner_id = ?",
            now, outcome.name, userId
        )

    /** Inserts the replay record; false when the provider authentication event was already consumed. */
    fun recordProofEvent(eventDigest: ByteArray, retainUntil: OffsetDateTime): Boolean =
        jdbc.update(
            "insert into phone_verification_proof_events(event_digest, retain_until) values (?, ?) on conflict (event_digest) do nothing",
            eventDigest, retainUntil
        ) == 1

    /** Bounded, indexed cleanup of expired replay records and attempts outside the rolling quota window. */
    fun cleanup(now: OffsetDateTime, attemptsCreatedAtOrBefore: OffsetDateTime, batchSize: Int) {
        jdbc.update(
            """
            delete from phone_verification_proof_events where event_digest in (
                select event_digest from phone_verification_proof_events where retain_until <= ?
                order by retain_until limit ? for update skip locked
            )
            """.trimIndent(),
            now, batchSize
        )
        jdbc.update(
            """
            delete from phone_verification_attempts where id in (
                select id from phone_verification_attempts where created_at <= ?
                order by created_at limit ? for update skip locked
            )
            """.trimIndent(),
            attemptsCreatedAtOrBefore, batchSize
        )
    }

    /** Finalized account deletion: releases the association and removes attempt history. */
    fun deleteAccountData(userId: UUID) {
        jdbc.update("delete from phone_verifications where user_id = ?", userId)
        jdbc.update("delete from phone_verification_attempts where user_id = ?", userId)
    }

    private fun ResultSet.toAssociation() = PhoneAssociationRow(
        userId = getObject("user_id", UUID::class.java),
        phoneDigest = getBytes("phone_digest"),
        keyVersion = getInt("key_version"),
        provider = getString("provider"),
        regionCode = getString("region_code"),
        lastDigits = getString("last_digits"),
        verifiedAt = getObject("verified_at", OffsetDateTime::class.java)
    )

    private fun ResultSet.toAttempt() = PhoneVerificationAttemptRow(
        id = getObject("id", UUID::class.java),
        userId = getObject("user_id", UUID::class.java),
        phoneDigest = getBytes("phone_digest"),
        keyVersion = getInt("key_version"),
        createdAt = getObject("created_at", OffsetDateTime::class.java),
        expiresAt = getObject("expires_at", OffsetDateTime::class.java),
        provider = getString("provider"),
        closedAt = getObject("closed_at", OffsetDateTime::class.java)
    )
}
