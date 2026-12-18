package com.reals.backend.service.music

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.*
import java.util.UUID

@Component
@ConditionalOnProperty(name=["scheduler.enabled"], havingValue="true", matchIfMissing=true)
class MusicMaintenance(private val db: JdbcTemplate, private val provider: MusicProvider,
    private val budget: MusicBudget, private val clock: Clock) {
    private data class Candidate(val profileId: UUID, val revision: UUID, val videoId: String)

    @Scheduled(fixedDelayString="\${music.maintenance-delay-ms:300000}")
    @SchedulerLock(name="musicMetadata",lockAtMostFor="PT3M")
    fun maintain() {
        val now = clock.instant().atOffset(ZoneOffset.UTC)
        db.update("delete from music_budget where budget_day < ?",budgetDay(now.toInstant()).date.minusDays(1))
        db.update("""delete from favorite_song where validated_at <= ? and profile_id in
            (select profile_id from favorite_song where validated_at <= ? order by validated_at,profile_id limit 500)""",
            now.minusDays(29),now.minusDays(29))
        if (!provider.enabled) return
        val rows = db.query("""select profile_id,revision,video_id from favorite_song where validated_at <= ? and validated_at > ?
            order by validated_at,profile_id limit 50""", { rs,_ ->
                Candidate(rs.getObject(1,UUID::class.java), rs.getObject(2,UUID::class.java), rs.getString(3))
            },
            now.minusDays(7),now.minusDays(29))
        if (rows.isEmpty()) return
        val songs = budget.call(false,null) { provider.videos(rows.map { it.videoId }.distinct()) }
        for ((profileId,revision,id) in rows) {
            val song = songs[id]
            if (song == null) db.update("delete from favorite_song where profile_id=? and revision=?",profileId,revision)
            else db.update("update favorite_song set title=?,channel_title=?,embeddable=?,validated_at=?,revision=? where profile_id=? and revision=?",
                song.title,song.channelTitle,song.embeddable,now,UUID.randomUUID(),profileId,revision)
        }
    }
}
