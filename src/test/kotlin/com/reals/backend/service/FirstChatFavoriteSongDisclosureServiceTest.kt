package com.reals.backend.service

import com.reals.backend.service.FirstChatFavoriteSongDisclosureService.Companion.hasRequestedGuidanceProgression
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
    fun `first question without own request is not eligible`() {
        assertFalse(hasRequestedGuidanceProgression(state(ordinal = 1)))
    }

    @Test
    fun `first question with own pending request is eligible`() {
        assertTrue(hasRequestedGuidanceProgression(state(ordinal = 1, myNextRequested = true)))
    }

    @Test
    fun `later question is eligible regardless of the current own request`() {
        assertTrue(hasRequestedGuidanceProgression(state(ordinal = 2)))
        assertTrue(hasRequestedGuidanceProgression(state(ordinal = 3, myNextRequested = true)))
    }

    @Test
    fun `completed guidance is eligible including a single question configuration`() {
        assertTrue(hasRequestedGuidanceProgression(state(ordinal = 3, completed = true)))
        assertTrue(hasRequestedGuidanceProgression(state(ordinal = 1, maxQuestions = 1, completed = true)))
    }
}
