package com.reals.backend.integration.controller

import com.reals.backend.domain.ChatContinueDecision
import com.reals.backend.domain.ChatEndReason
import com.reals.backend.domain.ChatStatus
import com.reals.backend.domain.MatchState
import com.reals.backend.domain.ProfileStatus
import com.reals.backend.domain.UserBlockSource
import com.reals.backend.domain.UserStatus
import com.reals.backend.integration.ControllerIT
import com.reals.backend.service.FirstChatFavoriteSongDisclosureService
import com.reals.backend.service.music.MusicProvider
import com.reals.backend.service.music.Song
import org.hamcrest.Matchers.equalTo
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyList
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import java.time.OffsetDateTime
import java.util.UUID

/** CHAT-MUSIC-01A: viewer-scoped partner favorite-song disclosure on `GET /api/matches/{matchId}/chat`. */
class FirstChatFavoriteSongDisclosureIntegrationTest : ControllerIT() {

    @MockitoBean
    lateinit var provider: MusicProvider

    @Autowired
    lateinit var jdbcTemplate: JdbcTemplate

    @Autowired
    lateinit var disclosureService: FirstChatFavoriteSongDisclosureService

    @Autowired
    lateinit var tx: TransactionTemplate

    private val songOfA = Song("aaaaaaaaaa1", "Song of A", "Channel A", true)
    private val songOfB = Song("bbbbbbbbbb1", "Song of B", "Channel B", false)

    @BeforeEach
    fun enableMusic() {
        doReturn(true).`when`(provider).enabled
    }

    @Test
    fun `progression discloses the partner song to each requester independently`() {
        val setup = matchWithSongs()

        firstChat(setup.matchId, setup.userAId).andExpect(jsonPath("$.favoriteSong").doesNotExist())
        firstChat(setup.matchId, setup.userBId).andExpect(jsonPath("$.favoriteSong").doesNotExist())

        participate(setup.firstChatId, setup.userAId)
        requestNext(setup.firstChatId, setup.userAId)
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.favoriteSong").doesNotExist())

        firstChat(setup.matchId, setup.userAId)
            .andExpect(header().string("Cache-Control", "private, no-store"))
            .andExpect(jsonPath("$.guidance.questionOrdinal", equalTo(1)))
            .andExpect(jsonPath("$.guidance.myNextRequested", equalTo(true)))
            .andExpect(jsonPath("$.favoriteSong.videoId", equalTo(songOfB.videoId)))
            .andExpect(jsonPath("$.favoriteSong.title", equalTo(songOfB.title)))
            .andExpect(jsonPath("$.favoriteSong.channelTitle", equalTo(songOfB.channelTitle)))
            .andExpect(jsonPath("$.favoriteSong.embeddable", equalTo(false)))
            .andExpect(jsonPath("$.favoriteSong.watchUrl", equalTo(songOfB.watchUrl)))
            .andExpect(jsonPath("$.favoriteSong.thumbnailUrl", equalTo(songOfB.thumbnailUrl)))
            .andExpect(jsonPath("$.partner").exists())
            .andExpect(jsonPath("$.myDecision").exists())
            .andExpect(jsonPath("$.audioPolicy").exists())
        firstChat(setup.matchId, setup.userBId)
            .andExpect(jsonPath("$.guidance.myNextRequested", equalTo(false)))
            .andExpect(jsonPath("$.favoriteSong").doesNotExist())

        participate(setup.firstChatId, setup.userBId)
        requestNext(setup.firstChatId, setup.userBId).andExpect(status().isOk)

        firstChat(setup.matchId, setup.userAId)
            .andExpect(jsonPath("$.guidance.questionOrdinal", equalTo(2)))
            .andExpect(jsonPath("$.guidance.myNextRequested", equalTo(false)))
            .andExpect(jsonPath("$.favoriteSong.videoId", equalTo(songOfB.videoId)))
        firstChat(setup.matchId, setup.userBId)
            .andExpect(jsonPath("$.guidance.questionOrdinal", equalTo(2)))
            .andExpect(jsonPath("$.favoriteSong.videoId", equalTo(songOfA.videoId)))
            .andExpect(jsonPath("$.favoriteSong.embeddable", equalTo(true)))

        verifyNoProviderRequests()
    }

    @Test
    fun `failed and repeated progression requests do not change eligibility`() {
        val setup = matchWithSongs()

        requestNext(setup.firstChatId, setup.userAId)
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.code", equalTo("FIRST_CHAT_GUIDANCE_PARTICIPATION_REQUIRED")))
        firstChat(setup.matchId, setup.userAId).andExpect(jsonPath("$.favoriteSong").doesNotExist())

        participate(setup.firstChatId, setup.userAId)
        requestNext(setup.firstChatId, setup.userAId).andExpect(status().isOk)
        requestNext(setup.firstChatId, setup.userAId)
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.code", equalTo("FIRST_CHAT_GUIDANCE_NEXT_ALREADY_REQUESTED")))

        firstChat(setup.matchId, setup.userAId)
            .andExpect(jsonPath("$.guidance.questionOrdinal", equalTo(1)))
            .andExpect(jsonPath("$.favoriteSong.videoId", equalTo(songOfB.videoId)))
        firstChat(setup.matchId, setup.userBId).andExpect(jsonPath("$.favoriteSong").doesNotExist())
    }

    @Test
    fun `only fresh local metadata is disclosed`() {
        val setup = createMatchWithFirstChat("song-freshness")
        progress(setup.firstChatId, setup.userAId)

        firstChat(setup.matchId, setup.userAId).andExpect(jsonPath("$.favoriteSong").doesNotExist())

        storeSong(setup.userBId, songOfB, OffsetDateTime.now().minusDays(30).minusMinutes(1))
        firstChat(setup.matchId, setup.userAId).andExpect(jsonPath("$.favoriteSong").doesNotExist())

        val replacement = Song("cccccccccc1", "Replacement", "Channel C", true)
        storeSong(setup.userBId, replacement)
        firstChat(setup.matchId, setup.userAId)
            .andExpect(jsonPath("$.favoriteSong.videoId", equalTo(replacement.videoId)))
            .andExpect(jsonPath("$.favoriteSong.title", equalTo(replacement.title)))

        doReturn(false).`when`(provider).enabled
        firstChat(setup.matchId, setup.userAId).andExpect(jsonPath("$.favoriteSong").doesNotExist())
        doReturn(true).`when`(provider).enabled

        jdbcTemplate.update("delete from favorite_song where profile_id=?", profileIdOf(setup.userBId))
        firstChat(setup.matchId, setup.userAId).andExpect(jsonPath("$.favoriteSong").doesNotExist())

        verifyNoProviderRequests()
    }

    @Test
    fun `blocked pair is not disclosed`() {
        val setup = matchWithSongs()
        progress(setup.firstChatId, setup.userAId)

        userBlockService.blockUser(setup.userBId, setup.userAId, UserBlockSource.MANUAL)

        firstChat(setup.matchId, setup.userAId).andExpect(jsonPath("$.favoriteSong").doesNotExist())
    }

    @Test
    fun `decision-only first chat is not disclosed to either participant`() {
        val setup = matchWithSongs()
        progress(setup.firstChatId, setup.userAId)
        progress(setup.firstChatId, setup.userBId)

        chatService.recordChatDecision(setup.matchId, setup.userBId, ChatContinueDecision.APPROVED)

        firstChat(setup.matchId, setup.userAId).andExpect(jsonPath("$.favoriteSong").doesNotExist())
        firstChat(setup.matchId, setup.userBId).andExpect(jsonPath("$.favoriteSong").doesNotExist())
    }

    @Test
    fun `pending mutual cancellation is not disclosed`() {
        val setup = matchWithSongs()
        progress(setup.firstChatId, setup.userAId)

        mockMvc.perform(
            post("/api/chats/${setup.firstChatId}/exit-requests")
                .with(authenticatedAs(setup.userBId))
                .contentType(jsonContentType)
                .content("""{"reason":"NO_LONGER_INTERESTED","details":"Mutual cancellation"}""")
        ).andExpect(status().isCreated)

        firstChat(setup.matchId, setup.userAId).andExpect(jsonPath("$.favoriteSong").doesNotExist())
    }

    @Test
    fun `due absolute timeout, due inactivity and terminal chats are not disclosed`() {
        val expired = matchWithSongs()
        progress(expired.firstChatId, expired.userAId)
        chatRepository.updateTimeoutAt(chatId = expired.firstChatId, timeoutAt = OffsetDateTime.now().minusSeconds(1))
        rawFirstChat(expired.matchId, expired.userAId)
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.code", equalTo("CHAT_EXPIRED")))
            .andExpect(jsonPath("$.favoriteSong").doesNotExist())

        val inactive = matchWithSongs()
        progress(inactive.firstChatId, inactive.userAId)
        val chat = chatService.findByIdOrThrow(inactive.firstChatId)
        chat.lastMessageAt = OffsetDateTime.now().minusMinutes(6)
        chatRepository.saveAndFlush(chat)
        rawFirstChat(inactive.matchId, inactive.userAId)
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.code", equalTo("CHAT_ABANDONED")))
            .andExpect(jsonPath("$.favoriteSong").doesNotExist())

        val ended = matchWithSongs()
        progress(ended.firstChatId, ended.userAId)
        chatService.endChat(ended.firstChatId, ChatStatus.EXPIRED, ChatEndReason.ABSOLUTE_TIMEOUT)
        rawFirstChat(ended.matchId, ended.userAId)
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.favoriteSong").doesNotExist())
    }

    @Test
    fun `deadline boundaries use now before deadline as the only open side`() {
        val setup = matchWithSongs()
        progress(setup.firstChatId, setup.userAId)
        val chat = chatService.findByIdOrThrow(setup.firstChatId)
        val guidance = chatService.getFirstChatGuidanceState(chat, setup.userAId)
        val partnerProfileId = profileIdOf(setup.userBId)
        fun songAt(now: OffsetDateTime) = disclosureService.partnerFavoriteSong(
            chat = chat,
            viewerId = setup.userAId,
            partnerId = setup.userBId,
            partnerProfileId = partnerProfileId,
            guidance = guidance,
            now = now
        )

        val inactivityDeadline = chatService.inactivityExpiresAt(chat)!!
        assertEquals(songOfB, songAt(inactivityDeadline.minusNanos(1_000)))
        assertNull(songAt(inactivityDeadline))
        assertNull(songAt(inactivityDeadline.plusNanos(1_000)))

        // Absolute timeout before inactivity: only the absolute deadline is reached at these instants.
        chat.timeoutAt = inactivityDeadline.minusMinutes(1)
        assertEquals(songOfB, songAt(chat.timeoutAt.minusNanos(1_000)))
        assertNull(songAt(chat.timeoutAt))
        assertNull(songAt(chat.timeoutAt.plusNanos(1_000)))
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    fun `profile demoted to draft by a photo mutation keeps disclosure in the open chat`() {
        // The photo service commits in its own transaction, so the fixture must be committed too.
        val setup = tx.execute { matchWithSongs() }!!
        progress(setup.firstChatId, setup.userAId)
        progress(setup.firstChatId, setup.userBId)
        firstChat(setup.matchId, setup.userAId).andExpect(jsonPath("$.favoriteSong.videoId", equalTo(songOfB.videoId)))

        val partnerProfileId = profileIdOf(setup.userBId)
        profilePhotoService.deletePhoto(partnerProfileId, profilePhotoService.getPhotos(partnerProfileId)[0].id)
        assertEquals(ProfileStatus.DRAFT, profileService.findByIdOrThrow(partnerProfileId).status)

        // DRAFT does not restrict an otherwise authorized chat, for either side.
        firstChat(setup.matchId, setup.userAId)
            .andExpect(jsonPath("$.status", equalTo(ChatStatus.ACTIVE.name)))
            .andExpect(jsonPath("$.favoriteSong.videoId", equalTo(songOfB.videoId)))
        firstChat(setup.matchId, setup.userBId).andExpect(jsonPath("$.favoriteSong.videoId", equalTo(songOfA.videoId)))
    }

    @Test
    fun `inactive account or non chat match state is not disclosed`() {
        val deletedPartner = matchWithSongs()
        progress(deletedPartner.firstChatId, deletedPartner.userAId)
        userRepository.findById(deletedPartner.userBId).orElseThrow().also {
            it.status = UserStatus.DELETED
            userRepository.saveAndFlush(it)
        }
        firstChat(deletedPartner.matchId, deletedPartner.userAId).andExpect(jsonPath("$.favoriteSong").doesNotExist())

        val movedMatch = matchWithSongs()
        progress(movedMatch.firstChatId, movedMatch.userAId)
        matchRepository.findById(movedMatch.matchId).orElseThrow().also {
            it.state = MatchState.VISUAL_PHASE
            matchRepository.saveAndFlush(it)
        }
        firstChat(movedMatch.matchId, movedMatch.userAId).andExpect(jsonPath("$.favoriteSong").doesNotExist())
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    fun `previously loaded active chat is not disclosed after a committed terminal transition`() {
        val setup = tx.execute { matchWithSongs() }!!
        progress(setup.firstChatId, setup.userAId)
        val staleChat = chatService.findByIdOrThrow(setup.firstChatId)
        val guidance = chatService.getFirstChatGuidanceState(staleChat, setup.userAId)
        val partnerProfileId = profileIdOf(setup.userBId)
        fun disclose() = disclosureService.partnerFavoriteSong(
            chat = staleChat,
            viewerId = setup.userAId,
            partnerId = setup.userBId,
            partnerProfileId = partnerProfileId,
            guidance = guidance,
            now = OffsetDateTime.now()
        )
        assertEquals(songOfB, disclose())

        tx.executeWithoutResult {
            chatService.endChat(setup.firstChatId, ChatStatus.EXPIRED, ChatEndReason.ABSOLUTE_TIMEOUT)
        }

        assertEquals(ChatStatus.ACTIVE, staleChat.status)
        assertNull(disclose())
    }

    @Test
    fun `participants only and unrelated projections stay unchanged`() {
        val setup = matchWithSongs()
        progress(setup.firstChatId, setup.userAId)

        val stranger = userService.createUser("music-chat-stranger-${UUID.randomUUID()}@example.invalid")
        rawFirstChat(setup.matchId, stranger.id)
            .andExpect(status().is4xxClientError)
            .andExpect(jsonPath("$.favoriteSong").doesNotExist())

        mockMvc.perform(get("/api/chats/${setup.firstChatId}").with(authenticatedAs(setup.userAId)))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.favoriteSong").doesNotExist())
        mockMvc.perform(get("/api/me/home").with(authenticatedAs(setup.userAId)))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$..favoriteSong").isEmpty)

        verifyNoProviderRequests()
    }

    private fun matchWithSongs() =
        createMatchWithFirstChat("song-chat").also {
            storeSong(it.userAId, songOfA)
            storeSong(it.userBId, songOfB)
        }

    private fun profileIdOf(userId: UUID): UUID = profileService.findByUserId(userId)!!.id

    private fun storeSong(
        userId: UUID,
        song: Song,
        validatedAt: OffsetDateTime = OffsetDateTime.now()
    ) {
        val profileId = profileIdOf(userId)
        jdbcTemplate.update("delete from favorite_song where profile_id=?", profileId)
        jdbcTemplate.update(
            "insert into favorite_song(profile_id,revision,video_id,title,channel_title,embeddable,validated_at) values(?,?,?,?,?,?,?)",
            profileId, UUID.randomUUID(), song.videoId, song.title, song.channelTitle, song.embeddable, validatedAt
        )
    }

    private fun participate(chatId: UUID, userId: UUID) {
        mockMvc.perform(
            post("/api/chats/$chatId/messages")
                .with(authenticatedAs(userId))
                .contentType(jsonContentType)
                .content(jsonBody(mapOf("content" to "a".repeat(60))))
        ).andExpect(status().isOk)
    }

    private fun requestNext(chatId: UUID, userId: UUID): ResultActions =
        mockMvc.perform(post("/api/chats/$chatId/guidance/next-request").with(authenticatedAs(userId)))

    private fun progress(chatId: UUID, userId: UUID) {
        participate(chatId, userId)
        requestNext(chatId, userId).andExpect(status().isOk)
    }

    private fun rawFirstChat(matchId: UUID, userId: UUID): ResultActions =
        mockMvc.perform(get("/api/matches/$matchId/chat").with(authenticatedAs(userId)))

    private fun firstChat(matchId: UUID, userId: UUID): ResultActions =
        rawFirstChat(matchId, userId).andExpect(status().isOk)

    private fun verifyNoProviderRequests() {
        verify(provider, never()).search(anyString())
        verify(provider, never()).videos(anyList())
    }
}
