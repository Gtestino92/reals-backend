package com.reals.backend.repository

import com.reals.backend.domain.UserAuthOrigin
import com.reals.backend.domain.UserStatus
import java.sql.ResultSet
import java.time.OffsetDateTime
import java.util.UUID
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Repository

/**
 * Single-statement account admission read. Outside a transaction it runs in JDBC autocommit, so the
 * request filter pays one round trip instead of a user transaction plus a penalty transaction. Inside
 * a transaction it joins the current connection. It reads no temporal columns; `now` is only bound
 * as a comparison parameter.
 */
@Repository
class JdbcAccountAccessStateRepository(
    private val jdbcTemplate: NamedParameterJdbcTemplate
) : AccountAccessStateRepository {

    override fun findByFirebaseUid(firebaseUid: String, now: OffsetDateTime): AccountAccessState? =
        query("u.firebase_uid = :key", firebaseUid, now)

    override fun findById(userId: UUID, now: OffsetDateTime): AccountAccessState? =
        query("u.id = :key", userId, now)

    private fun query(predicate: String, key: Any, now: OffsetDateTime): AccountAccessState? =
        jdbcTemplate.query(
            """
            select u.id, u.status, u.auth_origin,
                   exists (
                       select 1
                       from penalties p
                       where p.user_id = u.id
                         and p.active = true
                         and (
                             p.type = 'PERMANENT_BAN'
                             or (
                                 p.type = 'TEMPORARY_BAN'
                                 and p.expires_at is not null
                                 and p.expires_at > :now
                             )
                         )
                   ) as has_effective_ban
            from users u
            where $predicate
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("key", key)
                .addValue("now", now),
            ::mapRow
        ).singleOrNull()

    private fun mapRow(rs: ResultSet, @Suppress("UNUSED_PARAMETER") rowNum: Int) =
        AccountAccessState(
            userId = rs.getObject("id", UUID::class.java),
            status = UserStatus.valueOf(rs.getString("status")),
            authOrigin = rs.getString("auth_origin")?.let(UserAuthOrigin::valueOf),
            hasEffectiveBan = rs.getBoolean("has_effective_ban")
        )
}
