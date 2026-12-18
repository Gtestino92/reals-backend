package com.reals.backend.integration.postgres

import com.reals.backend.domain.Gender
import com.reals.backend.service.music.*
import org.junit.jupiter.api.Test
import org.mockito.Mockito.*
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID
import java.util.concurrent.*
import kotlin.test.*

@Transactional(propagation = Propagation.NOT_SUPPORTED)
class FavoriteSongsPostgresIT : PostgresITBase() {
    @Autowired
    lateinit var songs: FavoriteSongs
    @Autowired
    lateinit var budget: MusicBudget
    @Autowired
    lateinit var transactions: org.springframework.transaction.support.TransactionTemplate
    @MockitoBean
    lateinit var provider: MusicProvider
    val first = Song("abcdefgh123", "Original", "Channel", false)
    val second = Song("abcdefgh124", "Other", "Channel", true)

    @Test
    fun selectionAndCache() {
        val owner = createActiveProfile("music@example.invalid", "Music", Gender.OTHER, setOf(Gender.OTHER))
        val profile = profileService.findByUserId(owner)!!
        doReturn(true).`when`(provider).enabled
        for (song in listOf(first, second)) doReturn(mapOf(song.videoId to song)).`when`(provider)
            .videos(listOf(song.videoId))
        doReturn(listOf(first.videoId)).`when`(provider).search("test music")
        assertEquals(listOf(first), songs.search(owner, "test music"))
        assertEquals(listOf(first), songs.search(owner, "test  music"))
        verify(provider, times(1)).search("test music")
        assertEquals(first, songs.resolve(owner, first.watchUrl))
        assertNull(songs.visible(profile.id))
        songs.save(owner, first.videoId)
        songs.save(owner, first.videoId)
        assertEquals(first, songs.status(owner).favoriteSong)
        songs.save(owner, second.videoId)
        assertEquals(second, songs.visible(profile.id))
        jdbcTemplate.update("update favorite_song set validated_at=current_timestamp - interval '30 days'")
        assertNull(songs.visible(profile.id))
        songs.remove(owner)
        songs.remove(owner)
        assertNull(songs.visible(profile.id))
        songs.save(owner, first.videoId)
        userService.deleteUser(owner)
        assertNull(songs.visible(profile.id))
    }

    @Test
    fun disabledOwnerCanSeeAndRemoveFreshSelection() {
        val owner = createActiveProfile("disabled@example.invalid", "Music", Gender.OTHER, setOf(Gender.OTHER))
        val profileId = profileService.findByUserId(owner)!!.id
        doReturn(true).`when`(provider).enabled
        doReturn(mapOf(first.videoId to first)).`when`(provider).videos(listOf(first.videoId))
        songs.save(owner, first.videoId)
        doReturn(false).`when`(provider).enabled
        val status = songs.status(owner)
        assertFalse(status.searchAvailable)
        assertEquals(first, status.favoriteSong)
        assertNull(songs.visible(profileId))
        songs.remove(owner)
        assertNull(songs.status(owner).favoriteSong)
        verify(provider, times(1)).videos(listOf(first.videoId))
    }

    @Test
    fun cachedSearchSurvivesSearchQuotaExhaustion() {
        val owner = createActiveProfile("cache@example.invalid", "Music", Gender.OTHER, setOf(Gender.OTHER))
        doReturn(true).`when`(provider).enabled
        doReturn(listOf(first.videoId)).`when`(provider).search("cached song")
        doReturn(mapOf(first.videoId to first)).`when`(provider).videos(listOf(first.videoId))
        assertEquals(listOf(first), songs.search(owner, "cached song"))
        repeat(4) { budget.call(true, owner) {} }
        val status = songs.status(owner)
        assertTrue(status.searchAvailable)
        assertEquals("MUSIC_DAILY_LIMIT", status.searchUnavailableReason)
        assertNotNull(status.retryAt)
        assertEquals(listOf(first), songs.search(owner, "cached  song"))
        val miss = assertFailsWith<MusicError> { songs.search(owner, "uncached song") }
        assertEquals(429, miss.status)
        assertEquals(status.retryAt, miss.retryAt)
        verify(provider, never()).search("uncached song")
        verify(provider, times(1)).search("cached song")
        verify(provider, times(1)).videos(listOf(first.videoId))
        assertEquals(first, songs.resolve(owner, first.watchUrl))
    }

    @Test
    fun mixedSearchCachesFirstTenEligibleInSearchOrder() {
        val owner = createActiveProfile("ordered@example.invalid", "Music", Gender.OTHER, setOf(Gender.OTHER))
        val candidates = (1..25).map { first.copy(videoId = it.toString().padStart(11, '0')) }
        val ids = candidates.map { it.videoId }
        val eligible = candidates.filterIndexed { index, _ -> index % 2 == 1 }
        doReturn(true).`when`(provider).enabled
        doReturn(ids).`when`(provider).search("ordered music")
        doReturn(eligible.reversed().associateBy { it.videoId }).`when`(provider).videos(ids)
        repeat(2) { assertEquals(eligible.take(10), songs.search(owner, "ordered music")) }
        verify(provider, times(1)).search("ordered music")
        verify(provider, times(1)).videos(ids)
    }

    @Test
    fun ineligibleReplacementAndOrdinaryRefresh() {
        val owner = createActiveProfile("duration@example.invalid", "Music", Gender.OTHER, setOf(Gender.OTHER))
        doReturn(true).`when`(provider).enabled
        doReturn(mapOf(first.videoId to first)).`when`(provider).videos(listOf(first.videoId))
        songs.save(owner, first.videoId)
        doReturn(emptyMap<String, Song>()).`when`(provider).videos(listOf(second.videoId))
        val resolve = assertFailsWith<MusicError> { songs.resolve(owner, second.watchUrl) }
        val save = assertFailsWith<MusicError> { songs.save(owner, second.videoId) }
        for (error in listOf(resolve, save)) {
            assertEquals(422, error.status)
            assertEquals("SONG_UNAVAILABLE", error.code)
        }
        assertEquals(first, songs.status(owner).favoriteSong)
        val job = MusicMaintenance(jdbcTemplate, provider, budget, java.time.Clock.systemUTC())
        jdbcTemplate.update("update favorite_song set validated_at=current_timestamp - interval '8 days'")
        doThrow(MusicError(503, "MUSIC_PROVIDER_UNAVAILABLE")).`when`(provider).videos(listOf(first.videoId))
        assertFailsWith<MusicError> { job.maintain() }
        assertEquals(first, songs.status(owner).favoriteSong)
        doReturn(emptyMap<String, Song>()).`when`(provider).videos(listOf(first.videoId))
        job.maintain()
        assertNull(songs.status(owner).favoriteSong)
    }

    @Test
    fun removalWinsDuringLookup() {
        val owner = createActiveProfile("race@example.invalid", "Music", Gender.OTHER, setOf(Gender.OTHER))
        doReturn(true).`when`(provider).enabled
        doAnswer {
            songs.remove(owner)
            mapOf(first.videoId to first)
        }.`when`(provider).videos(listOf(first.videoId))
        assertEquals("SONG_SELECTION_CHANGED", assertFailsWith<MusicError> { songs.save(owner, first.videoId) }.code)
        assertNull(songs.status(owner).favoriteSong)
    }

    @Test
    fun maintenanceRechecksRevisionAndPurgesWhenDisabled() {
        val owner = createActiveProfile("refresh@example.invalid", "Music", Gender.OTHER, setOf(Gender.OTHER))
        val profile = profileService.findByUserId(owner)!!
        val clock = java.time.Clock.systemUTC()
        val job = MusicMaintenance(jdbcTemplate, provider, budget, clock)
        doReturn(true).`when`(provider).enabled
        doReturn(mapOf(first.videoId to first)).`when`(provider).videos(listOf(first.videoId))
        doReturn(mapOf(second.videoId to second)).`when`(provider).videos(listOf(second.videoId))
        songs.save(owner, first.videoId)
        jdbcTemplate.update("update favorite_song set validated_at=current_timestamp - interval '7 days'")
        doAnswer {
            songs.save(owner, second.videoId)
            emptyMap<String, Song>()
        }.`when`(provider).videos(listOf(first.videoId))
        job.maintain()
        assertEquals(second, songs.visible(profile.id))
        jdbcTemplate.update("update favorite_song set validated_at=current_timestamp - interval '8 days'")
        doThrow(MusicError(503, "MUSIC_PROVIDER_TIMEOUT")).`when`(provider).videos(listOf(second.videoId))
        assertFailsWith<MusicError> { job.maintain() }
        assertEquals(second, songs.visible(profile.id))
        doReturn(false).`when`(provider).enabled
        jdbcTemplate.update("update favorite_song set validated_at=current_timestamp - interval '29 days'")
        job.maintain()
        assertEquals(0, jdbcTemplate.queryForObject("select count(*) from favorite_song", Int::class.java))
    }

    @Test
    fun projectBudgetSurvivesNewInstancesAndResetsAtPacificMidnight() {
        fun newInstance(time: String) = MusicBudget(jdbcTemplate, transactions,
            java.time.Clock.fixed(java.time.Instant.parse(time), java.time.ZoneOffset.UTC),
            io.micrometer.core.instrument.simple.SimpleMeterRegistry(), 1, 1, 2, 2)
        val before = "2030-07-01T06:59:59Z"
        val gate = CountDownLatch(1)
        val contenders = List(2) {
            CompletableFuture.supplyAsync {
                val process = newInstance(before)
                check(gate.await(10, TimeUnit.SECONDS))
                try { process.call(true, UUID.randomUUID()) { "reserved" } } catch (e: MusicError) { e.code }
            }
        }
        gate.countDown()
        assertEquals(setOf("reserved", "MUSIC_DAILY_LIMIT"), contenders.map { it.get(15,TimeUnit.SECONDS) }.toSet())
        val restarted = newInstance(before)
        val owner = UUID.randomUUID()
        assertEquals("MUSIC_DAILY_LIMIT", restarted.unavailable(owner)?.code)
        assertEquals(1, restarted.call(false, owner) { 1 })
        assertNull(newInstance("2030-07-01T07:00:00Z").unavailable(owner))
    }

    @Test
    fun concurrentReservations() {
        val owner = UUID.randomUUID()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val worker = CompletableFuture.runAsync {
            budget.call(true, owner) { entered.countDown(); check(release.await(15, TimeUnit.SECONDS)) }
        }
        try {
            assertTrue(entered.await(15, TimeUnit.SECONDS))
            assertEquals("MUSIC_SEARCH_BUSY", assertFailsWith<MusicError> { budget.call(true, owner) {} }.code)
        } finally {
            release.countDown()
        }
        worker.get(15, TimeUnit.SECONDS)
        repeat(4) { budget.call(true, owner) {} }
        assertEquals("MUSIC_DAILY_LIMIT", assertFailsWith<MusicError> { budget.call(true, owner) {} }.code)
        assertEquals(1, budget.call(false, owner) { 1 })
    }
}
