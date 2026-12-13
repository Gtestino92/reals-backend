package com.reals.backend.integration.controller

import com.reals.backend.config.security.hasNoStore
import com.reals.backend.integration.ControllerIT
import com.reals.backend.repository.PhoneVerificationRepository
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertNotNull

/** Default configuration: phone verification disabled and no shared-contact key. */
class PhoneVerificationDisabledIntegrationTest : ControllerIT() {
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var phoneVerifications: PhoneVerificationRepository

    @Test
    fun `disabled feature reports unavailability and rejects start and completion`() {
        val owner = userService.createUser("phone-disabled@example.invalid").id
        userRepository.flush()
        mockMvc.perform(get(BASE).with(authenticatedAs(owner)))
            .andExpect(status().isOk)
            .andExpect(hasNoStore())
            .andExpect(jsonPath("$.available").value(false))
            .andExpect(jsonPath("$.publicBadgeEnabled").value(false))
            .andExpect(jsonPath("$.verifiedPhoneRankingBenefitAvailable").value(false))
            .andExpect(jsonPath("$.activeMatchBonusMax").value(0))
            .andExpect(jsonPath("$.verified").value(false))
        mockMvc.perform(
            post("$BASE/attempts").with(authenticatedAs(owner)).contentType(MediaType.APPLICATION_JSON)
                .content("""{"phoneNumber":"+5491123456781"}""")
        ).andExpect(status().isConflict).andExpect(jsonPath("$.code").value("PHONE_VERIFICATION_DISABLED"))
        mockMvc.perform(
            post("$BASE/attempts/${UUID.randomUUID()}/completion").with(authenticatedAs(owner))
                .contentType(MediaType.APPLICATION_JSON).content("""{"idToken":"a.b.c"}""")
        ).andExpect(status().isConflict).andExpect(jsonPath("$.code").value("PHONE_VERIFICATION_DISABLED"))
        mockMvc.perform(delete(BASE).with(authenticatedAs(owner))).andExpect(status().isNoContent)
    }

    @Test
    fun `existing associations stay visible and removable only with recent authentication while disabled`() {
        val pair = createMatchWithFirstChat()
        val owner = pair.userBId
        userRepository.flush()
        jdbc.update("insert into phone_verification_key_state(id, key_version) values (1, 1)")
        phoneVerifications.insertAssociation(owner, ByteArray(32), 1, "FIREBASE", "AR", "81", OffsetDateTime.now())

        mockMvc.perform(get(BASE).with(authenticatedAs(owner)))
            .andExpect(jsonPath("$.available").value(false))
            .andExpect(jsonPath("$.publicBadgeEnabled").value(false))
            .andExpect(jsonPath("$.verifiedPhoneRankingBenefitAvailable").value(false))
            .andExpect(jsonPath("$.activeMatchBonusMax").value(0))
            .andExpect(jsonPath("$.verified").value(true))
            .andExpect(jsonPath("$.lastDigits").value("81"))
        mockMvc.perform(get("/api/matches/${pair.matchId}/chat").with(authenticatedAs(pair.userAId)))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.partner.phoneVerified").value(false))
        // The test principal carries no primary auth_time, so it is never recent.
        mockMvc.perform(delete(BASE).with(authenticatedAs(owner)))
            .andExpect(status().isForbidden)
            .andExpect(jsonPath("$.code").value("PHONE_VERIFICATION_RECENT_AUTHENTICATION_REQUIRED"))
        assertNotNull(phoneVerifications.findAssociation(owner))
    }

    @Test
    fun `disabled ranking preserves saved state until strict owner opt out`() {
        val owner = userService.createUser("ranking-disabled@example.invalid").id
        userRepository.flush()
        jdbc.update("insert into user_matchmaking_preferences values (?, true)", owner)
        val path = "/api/me/matchmaking-preferences"
        fun update(body: String) = mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(path)
            .with(authenticatedAs(owner)).contentType(MediaType.APPLICATION_JSON).content(body))
        mockMvc.perform(get(path)).andExpect(status().isUnauthorized)
        for (body in listOf("{}", "null", "{", """{"preferVerifiedPhone":null}""", """{"preferVerifiedPhone":"false"}""",
            """{"preferVerifiedPhone":0}""", """{"preferVerifiedPhone":false,"other":true}""",
            """{"preferVerifiedPhone":true,"preferVerifiedPhone":false}""", """{"preferVerifiedPhone":false} {}""")) {
            update(body).andExpect(status().isBadRequest)
        }
        update("""{"preferVerifiedPhone":true}""").andExpect(status().isConflict)
            .andExpect(jsonPath("$.code").value("VERIFIED_PHONE_PREFERENCE_UNAVAILABLE"))
        mockMvc.perform(get(path).with(authenticatedAs(owner))).andExpect(hasNoStore())
            .andExpect(jsonPath("$.verifiedPhonePreferenceAvailable").value(false))
            .andExpect(jsonPath("$.preferVerifiedPhone").value(true))
        update("""{"preferVerifiedPhone":false}""").andExpect(status().isOk)
            .andExpect(jsonPath("$.preferVerifiedPhone").value(false))
    }

    private companion object {
        const val BASE = "/api/me/phone-verification"
    }
}
