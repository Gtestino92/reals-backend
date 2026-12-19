package com.reals.backend.service

import com.reals.backend.service.FirstChatFavoriteSongDisclosureService.Companion.hasSharedGuidanceProgression
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class FirstChatFavoriteSongDisclosureServiceTest {

    private fun state(
        ordinal: Int,
        maxQuestions: Int = 3,
        myNextRequested: Boolean = false,
        completed: Boolean = false
    ) = FirstChatGuidanceState(
        questionId = "q$ordinal",
        questionInstanceId = null,
        questionText = "Question $ordinal",
        questionOrdinal = ordinal,
        maxQuestions = maxQuestions,
        requiredCharacters = 60,
        requiredParticipationScore = 60,
        directQuestionReplyMultiplier = 2,
        progressionAction = null,
        canRequestNext = false,
        myNextRequested = myNextRequested,
        completed = completed
    )

    @Test
    fun `first question without any request is not eligible`() {
        assertFalse(hasSharedGuidanceProgression(state(ordinal = 1)))
    }

    @Test
    fun `first question with only a unilateral pending request is not eligible`() {
        assertFalse(hasSharedGuidanceProgression(state(ordinal = 1, myNextRequested = true)))
        assertFalse(hasSharedGuidanceProgression(state(ordinal = 1, maxQuestions = 1, myNextRequested = true)))
    }

    @Test
    fun `later question after the shared transition is eligible`() {
        assertTrue(hasSharedGuidanceProgression(state(ordinal = 2)))
        assertTrue(hasSharedGuidanceProgression(state(ordinal = 3, myNextRequested = true)))
    }

    @Test
    fun `shared completion is eligible including a single question configuration`() {
        assertTrue(hasSharedGuidanceProgression(state(ordinal = 3, completed = true)))
        assertTrue(hasSharedGuidanceProgression(state(ordinal = 1, maxQuestions = 1, completed = true)))
    }
}
