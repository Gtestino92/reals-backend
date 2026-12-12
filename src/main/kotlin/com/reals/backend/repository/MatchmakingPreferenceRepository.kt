package com.reals.backend.repository

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Repository
import java.util.UUID

@Repository
class MatchmakingPreferenceRepository(private val jdbc: NamedParameterJdbcTemplate) {
    fun optedIn(ids: Collection<UUID>): Set<UUID> = jdbc.query(
        "select user_id from user_matchmaking_preferences where prefer_verified_phone and user_id in (:ids)",
        mapOf("ids" to ids)
    ) { rs, _ -> rs.getObject(1, UUID::class.java) }.toSet()

    fun set(userId: UUID, enabled: Boolean) {
        if (enabled) {
            jdbc.update("""
                insert into user_matchmaking_preferences (user_id, prefer_verified_phone) values (:id, true)
                on conflict (user_id) do update set prefer_verified_phone = true
                where not user_matchmaking_preferences.prefer_verified_phone
            """.trimIndent(), mapOf("id" to userId))
        } else {
            jdbc.update("update user_matchmaking_preferences set prefer_verified_phone = false where user_id = :id and prefer_verified_phone",
                mapOf("id" to userId))
        }
    }

    fun deleteByUserId(userId: UUID) {
        jdbc.update("delete from user_matchmaking_preferences where user_id = :id", mapOf("id" to userId))
    }
}
