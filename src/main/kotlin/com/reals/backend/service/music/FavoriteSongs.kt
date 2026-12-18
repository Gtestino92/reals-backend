package com.reals.backend.service.music

import com.github.benmanes.caffeine.cache.Caffeine
import com.reals.backend.domain.ProfileStatus
import com.reals.backend.domain.UserStatus
import com.reals.backend.repository.ProfileRepository
import com.reals.backend.repository.UserRepository
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.time.*
import java.util.UUID

data class SongStatus(
    val enabled: Boolean, val searchAvailable: Boolean, val searchUnavailableReason: String?,
    val retryAt: Instant?, val favoriteSong: Song?
)

@Service
class FavoriteSongs(
    private val db: JdbcTemplate, private val users: UserRepository, private val profiles: ProfileRepository,
    private val provider: MusicProvider, private val budget: MusicBudget, private val tx: TransactionTemplate,
    private val clock: Clock
) {
    private val cache = Caffeine.newBuilder().maximumSize(500).expireAfterWrite(Duration.ofHours(24))
        .scheduler(com.github.benmanes.caffeine.cache.Scheduler.systemScheduler()).build<String, List<Song>>()

    private fun now() = clock.instant().atOffset(ZoneOffset.UTC)
    private fun requireEnabled() {
        if (!provider.enabled) throw MusicError(503, "MUSIC_DISABLED")
    }

    private fun profile(owner: UUID, lock: Boolean = false): UUID {
        val user =
            if (lock) users.findAllByIdForUpdate(listOf(owner)).singleOrNull() else users.findById(owner).orElse(null)
        if (user?.status != UserStatus.ACTIVE) throw MusicError(403, "MUSIC_ACCOUNT_INACTIVE")
        val profile = (if (lock) profiles.findByUserIdForUpdate(owner) else profiles.findByUserId(owner))
            ?: throw MusicError(404, "PROFILE_NOT_FOUND")
        if (profile.status !in setOf(ProfileStatus.DRAFT, ProfileStatus.ACTIVE)) throw MusicError(
            409,
            "MUSIC_PROFILE_INACTIVE"
        )
        return profile.id
    }

    fun visible(id: UUID): Song? = if (provider.enabled) freshSelection(id) else null

    private fun freshSelection(id: UUID): Song? {
        return db.query("select * from favorite_song where profile_id=? and validated_at>?", { rs, _ ->
            Song(
                rs.getString("video_id"),
                rs.getString("title"),
                rs.getString("channel_title"),
                rs.getBoolean("embeddable")
            )
        }, id, now().minusDays(30)).singleOrNull()
    }

    fun status(owner: UUID): SongStatus {
        val id = profile(owner)
        val reason = if (provider.enabled) budget.unavailable(owner) else MusicError(503, "MUSIC_DISABLED")
        val searchAvailable = provider.enabled && (reason == null || cache.asMap().keys.iterator().hasNext())
        return SongStatus(provider.enabled, searchAvailable, reason?.code, reason?.retryAt, freshSelection(id))
    }

    fun search(owner: UUID, input: String): List<Song> {
        profile(owner)
        requireEnabled()
        val query = input.trim().replace(Regex("\\s+"), " ")
        if (query.length !in 2..100 || input.length > 100) invalid()
        return cache.getIfPresent(query) ?: budget.call(true, owner) {
            val ids = provider.search(query)
            val songs = if (ids.isEmpty()) emptyMap() else budget.call(false, null) { provider.videos(ids) }
            ids.mapNotNull(songs::get).take(10).also { cache.put(query, it) }
        }
    }

    private fun lookup(owner: UUID, id: String): Song {
        requireEnabled()
        if (!videoIdPattern.matches(id)) invalid()
        return budget.call(false, owner) { provider.videos(listOf(id))[id] } ?: throw MusicError(
            422,
            "SONG_UNAVAILABLE"
        )
    }

    fun resolve(owner: UUID, url: String): Song {
        profile(owner)
        return lookup(owner, videoFromUrl(url))
    }

    private fun revision(id: UUID) =
        db.queryForObject("select song_revision from profiles where id=?", Long::class.java, id)!!

    fun save(owner: UUID, videoId: String): Song {
        val expected = tx.execute { revision(profile(owner, true)) }
        val song = lookup(owner, videoId)
        tx.executeWithoutResult {
            val id = profile(owner, true)
            if (revision(id) != expected) throw MusicError(409, "SONG_SELECTION_CHANGED")
            // Even a re-selection invalidates an older refresh of the same video.
            clear(id)
            db.update(
                "insert into favorite_song(profile_id,revision,video_id,title,channel_title,embeddable,validated_at) values(?,?,?,?,?,?,?)",
                id, UUID.randomUUID(), videoId, song.title, song.channelTitle, song.embeddable, now()
            )
        }
        return song
    }

    fun remove(owner: UUID) = tx.executeWithoutResult { clear(profile(owner, true)) }

    fun clearForDeletion(owner: UUID) {
        profiles.findByUserIdForUpdate(owner)?.let { clear(it.id) }
    }

    private fun clear(id: UUID) {
        db.update("update profiles set song_revision=song_revision+1 where id=?", id)
        db.update("delete from favorite_song where profile_id=?", id)
    }
}
