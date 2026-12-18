package com.reals.backend.integration.controller

import com.reals.backend.integration.ControllerIT
import com.reals.backend.service.music.*
import org.junit.jupiter.api.Test
import org.mockito.Mockito.*
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.*
import org.springframework.http.MediaType

@org.springframework.test.context.TestPropertySource(
    properties = [
        "legal.documents[0].type=TERMS_OF_USE",
        "legal.documents[0].version=2026-07-01-test",
        "legal.documents[0].url=https://example.invalid/terms",
        "legal.documents[0].content-sha256=ff9fe114707d5bc600e3e7be9f48060f6507215784d6b6357f89317c0b965405",
        "legal.documents[0].required-action=ACCEPTED"
    ]
)
@org.springframework.transaction.annotation.Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
class FavoriteSongControllerIntegrationTest : ControllerIT() {
    @Autowired
    lateinit var tx: org.springframework.transaction.support.TransactionTemplate

    @Autowired
    lateinit var legal: com.reals.backend.service.LegalDocumentService
    private val path = "/api/me/profile/favorite-song"

    @MockitoBean
    lateinit var provider: MusicProvider
    private val song = Song("abcdefgh123", "Public title", "Channel", false)

    @Test
    fun visibility() {
        val setup = tx.execute { createMatchInVisualPhase() }
        doReturn(true).`when`(provider).enabled
        doReturn(mapOf(song.videoId to song)).`when`(provider).videos(listOf(song.videoId))
        legal.recordAction(
            setup.userBId, com.reals.backend.domain.LegalDocumentType.TERMS_OF_USE, "2026-07-01-test",
            com.reals.backend.domain.LegalDocumentAction.ACCEPTED
        )
        mockMvc.perform(
            put(path).contentType(MediaType.APPLICATION_JSON)
                .content("""{"videoId":"abcdefgh123"}""").with(authenticatedAs(setup.userBId))
        )
            .andExpect(status().isOk).andExpect(jsonPath("$.watchUrl").value(song.watchUrl))
        mockMvc.perform(get(path).with(authenticatedAs(setup.userBId))).andExpect(status().isOk)
            .andExpect(jsonPath("$.favoriteSong.watchUrl").value(song.watchUrl))
        val visual = "/api/matches/${setup.matchId}/visual-profile"
        mockMvc.perform(get(visual).with(authenticatedAs(setup.userAId))).andExpect(status().isOk)
            .andExpect(jsonPath("$.favoriteSong.title").value(song.title))
        val stranger = userService.createUser("music-stranger@example.invalid")
        mockMvc.perform(get(visual).with(authenticatedAs(stranger.id))).andExpect(status().isForbidden)
        mockMvc.perform(get("/api/me/home").with(authenticatedAs(setup.userBId))).andExpect(status().isOk)
            .andExpect(jsonPath("$..favoriteSong").isEmpty)
        verify(provider, times(1)).videos(listOf(song.videoId))
    }

    @Test
    fun firstChatAndOwnerAccess() {
        val setup = tx.execute { createMatchWithFirstChat() }
        mockMvc.perform(get(path)).andExpect(status().isUnauthorized)
        mockMvc.perform(get(path).with(authenticatedAs(setup.userAId))).andExpect(status().isOk)
            .andExpect(jsonPath("$.enabled").value(false))
        mockMvc.perform(get("/api/matches/${setup.matchId}/chat").with(authenticatedAs(setup.userAId)))
            .andExpect(status().isOk).andExpect(jsonPath("$..favoriteSong").isEmpty)
        for (request in listOf(put(path), post("$path/search"), post("$path/resolve"))) {
            mockMvc.perform(
                request.contentType(MediaType.APPLICATION_JSON).content("{}").with(authenticatedAs(setup.userAId))
            )
                .andExpect(status().isConflict).andExpect(jsonPath("$.code").value("LEGAL_ACTION_REQUIRED"))
        }
        mockMvc.perform(delete(path).with(authenticatedAs(setup.userAId))).andExpect(status().isNoContent)
        legal.recordAction(
            setup.userAId, com.reals.backend.domain.LegalDocumentType.TERMS_OF_USE, "2026-07-01-test",
            com.reals.backend.domain.LegalDocumentAction.ACCEPTED
        )
        mockMvc.perform(
            put(path).contentType(MediaType.APPLICATION_JSON)
                .content("""{"videoId":"abcdefgh123","title":"client title"}""").with(authenticatedAs(setup.userAId))
        )
            .andExpect(status().isBadRequest)
        mockMvc.perform(delete(path).with(authenticatedAs(setup.userAId))).andExpect(status().isNoContent)
    }
}
