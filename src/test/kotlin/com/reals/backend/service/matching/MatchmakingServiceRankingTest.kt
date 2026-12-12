package com.reals.backend.service.matching

import com.reals.backend.config.SharedContactsProperties
import com.reals.backend.config.SocialRankingMode
import com.reals.backend.config.SocialRankingProperties
import com.reals.backend.repository.ContactOverlap
import com.reals.backend.repository.SharedContactRepository
import com.reals.backend.service.contacts.MatchContactService
import com.reals.backend.config.MatchmakingAffinityRankingMode
import com.reals.backend.config.MatchmakingAffinityRankingProperties
import com.reals.backend.config.MatchmakingRankingMode
import com.reals.backend.config.MatchmakingRankingProperties
import com.reals.backend.domain.AffinityQuestionAnswer
import com.reals.backend.domain.Gender
import com.reals.backend.domain.Intention
import com.reals.backend.domain.MatchmakingAnchor
import com.reals.backend.domain.MatchmakingCandidatePair
import com.reals.backend.domain.MatchmakingPartnerCandidate
import com.reals.backend.domain.Profile
import com.reals.backend.domain.ProfileStatus
import com.reals.backend.repository.AffinityQuestionAnswerRepository
import com.reals.backend.repository.MatchmakingQueueRepository
import com.reals.backend.repository.matching.MatchmakingCandidateRepository
import com.reals.backend.repository.matching.MatchmakingPairExclusionPolicy
import com.reals.backend.service.HomeStateInvalidationService
import com.reals.backend.service.ProfileService
import com.reals.backend.service.UserService
import com.reals.backend.service.affinity.AffinityAnswerOption
import com.reals.backend.service.affinity.AffinityAnswerType
import com.reals.backend.service.affinity.AffinityConstruct
import com.reals.backend.service.affinity.AffinityQuestion
import com.reals.backend.service.affinity.AffinityQuestionCatalog
import com.reals.backend.service.affinity.AffinityQuestionCatalogProvider
import com.reals.backend.service.affinity.AffinityQuestionCategory
import com.reals.backend.service.affinity.AffinityQuestionPairEvaluator
import com.reals.backend.service.affinity.AffinityQuestionStatus
import com.reals.backend.service.affinity.AffinitySensitivity
import com.reals.backend.service.affinity.ConversationComparisonPolicyConfig
import com.reals.backend.service.affinity.ConversationComparisonPolicyType
import com.reals.backend.service.affinity.RankingComparisonPolicyConfig
import com.reals.backend.service.affinity.RankingComparisonPolicyType
import com.reals.backend.service.reliability.UserReliabilityScoreService
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.ArgumentCaptor
import com.reals.backend.config.VerifiedPhoneRankingMode
import com.reals.backend.config.VerifiedPhoneRankingProperties
import com.reals.backend.repository.MatchmakingPreferenceRepository
import com.reals.backend.service.phone.PhoneVerificationBenefits
import org.mockito.Mockito
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

class MatchmakingServiceRankingTest {

    private val anchorUserId = UUID.nameUUIDFromBytes("anchor".toByteArray())
    private val partnerAUserId = UUID.nameUUIDFromBytes("partner-a".toByteArray())
    private val partnerBUserId = UUID.nameUUIDFromBytes("partner-b".toByteArray())
    private val partnerCUserId = UUID.nameUUIDFromBytes("partner-c".toByteArray())

    @Test
    fun `probabilistic ranking loads reliability scores once and never calls pair modifier`() {
        val candidateRepository =
            FakeCandidateRepository(
                candidates = listOf(
                    candidate("a", partnerAUserId),
                    candidate("b", partnerBUserId),
                    candidate("c", partnerCUserId)
                )
            )
        candidateRepository.claimResults[candidateRepository.candidates.first().partnerQueueEntryId] =
            candidateRepository.candidates.first()
        val reliabilityService = reliabilityService(enabled = true)
        Mockito.`when`(
            reliabilityService.effectiveScores(anyUuidCollection(), anyOffsetDateTime())
        ).thenReturn(
            mapOf(
                anchorUserId to 100.0,
                partnerAUserId to 100.0,
                partnerBUserId to 95.0,
                partnerCUserId to 90.0
            )
        )

        service(
            mode = MatchmakingRankingMode.PROBABILISTIC_WEIGHTED,
            candidateRepository = candidateRepository,
            reliabilityService = reliabilityService,
            randomValues = listOf(0.5, 0.5, 0.5)
        ).claimNextCandidatePair()

        @Suppress("UNCHECKED_CAST")
        val userIdsCaptor =
            ArgumentCaptor.forClass(Collection::class.java) as ArgumentCaptor<Collection<UUID>>
        Mockito.verify(reliabilityService).effectiveScores(captureUuidCollection(userIdsCaptor), anyOffsetDateTime())
        assertEquals(setOf(anchorUserId, partnerAUserId, partnerBUserId, partnerCUserId), userIdsCaptor.value.toSet())
        Mockito.verify(reliabilityService, Mockito.never()).matchmakingModifierForPair(
            anyUuid(),
            anyUuid(),
            anyOffsetDateTime()
        )
    }

    @Test
    fun `probabilistic claim miss advances to next ordered candidate`() {
        val first = candidate("first", partnerAUserId)
        val second = candidate("second", partnerBUserId)
        val candidateRepository =
            FakeCandidateRepository(
                candidates = listOf(first, second)
            )
        candidateRepository.claimResults[first.partnerQueueEntryId] = null
        candidateRepository.claimResults[second.partnerQueueEntryId] = second
        val reliabilityService = reliabilityService(enabled = false)

        val pair =
            service(
                mode = MatchmakingRankingMode.PROBABILISTIC_WEIGHTED,
                candidateRepository = candidateRepository,
                reliabilityService = reliabilityService,
                randomValues = listOf(0.5, 0.5)
            ).claimNextCandidatePair()

        assertEquals(Pair(anchorUserId, partnerBUserId), pair)
        assertEquals(listOf(first.partnerQueueEntryId, second.partnerQueueEntryId), candidateRepository.claimAttempts)
        Mockito.verify(reliabilityService, Mockito.never()).effectiveScores(anyUuidCollection(), anyOffsetDateTime())
    }

    @Test
    fun `probabilistic raw compatibility gate discards candidate before claim`() {
        val candidate = candidate("below-minimum", partnerAUserId)
        val candidateRepository =
            FakeCandidateRepository(
                candidates = listOf(candidate)
            )
        candidateRepository.claimResults[candidate.partnerQueueEntryId] = candidate
        val reliabilityService = reliabilityService(enabled = true)
        Mockito.`when`(
            reliabilityService.effectiveScores(anyUuidCollection(), anyOffsetDateTime())
        ).thenReturn(
            mapOf(
                anchorUserId to 100.0,
                partnerAUserId to 100.0
            )
        )

        val pair =
            service(
                mode = MatchmakingRankingMode.PROBABILISTIC_WEIGHTED,
                candidateRepository = candidateRepository,
                reliabilityService = reliabilityService,
                randomValues = listOf(0.99),
                compatibilityScore = 0.19,
                minCompatibilityScore = 0.2
            ).claimNextCandidatePair()

        assertNull(pair)
        assertEquals(emptyList<UUID>(), candidateRepository.claimAttempts)
    }

    @Test
    fun `probabilistic and legacy modes apply minimum score to different scores`() {
        val candidate = candidate("minimum-semantics", partnerAUserId)
        val probabilisticRepository =
            FakeCandidateRepository(
                candidates = listOf(candidate)
            )
        probabilisticRepository.claimResults[candidate.partnerQueueEntryId] = candidate
        val probabilisticReliability = reliabilityService(enabled = true)
        Mockito.`when`(
            probabilisticReliability.effectiveScores(anyUuidCollection(), anyOffsetDateTime())
        ).thenReturn(
            mapOf(
                anchorUserId to 100.0,
                partnerAUserId to 120.0
            )
        )

        val probabilisticPair =
            service(
                mode = MatchmakingRankingMode.PROBABILISTIC_WEIGHTED,
                candidateRepository = probabilisticRepository,
                reliabilityService = probabilisticReliability,
                randomValues = listOf(0.99),
                compatibilityScore = 0.15,
                minCompatibilityScore = 0.2
            ).claimNextCandidatePair()

        assertNull(probabilisticPair)
        assertEquals(emptyList<UUID>(), probabilisticRepository.claimAttempts)

        val legacyRepository =
            FakeCandidateRepository(
                candidates = listOf(candidate)
            )
        legacyRepository.claimResults[candidate.partnerQueueEntryId] = candidate
        val legacyReliability = reliabilityService(enabled = true)
        Mockito.`when`(
            legacyReliability.effectiveScores(anyUuidCollection(), anyOffsetDateTime())
        ).thenReturn(
            mapOf(
                anchorUserId to 100.0,
                partnerAUserId to 120.0
            )
        )
        Mockito.`when`(legacyReliability.matchmakingModifierForScores(100.0, 120.0)).thenReturn(0.10)

        val legacyPair =
            service(
                mode = MatchmakingRankingMode.LEGACY_EARLY_ACCEPT,
                candidateRepository = legacyRepository,
                reliabilityService = legacyReliability,
                randomValues = emptyList(),
                compatibilityScore = 0.15,
                minCompatibilityScore = 0.2,
                earlyAcceptCompatibilityScore = 0.9
            ).claimNextCandidatePair()

        assertEquals(Pair(anchorUserId, partnerAUserId), legacyPair)
        assertEquals(listOf(candidate.partnerQueueEntryId), legacyRepository.claimAttempts)
    }

    @Test
    fun `legacy mode keeps first fifo early accepted candidate first`() {
        val first = candidate("first", partnerAUserId)
        val second = candidate("second", partnerBUserId)
        val candidateRepository =
            FakeCandidateRepository(
                candidates = listOf(first, second)
            )
        candidateRepository.claimResults[first.partnerQueueEntryId] = first
        val reliabilityService = reliabilityService(enabled = false)

        val pair =
            service(
                mode = MatchmakingRankingMode.LEGACY_EARLY_ACCEPT,
                candidateRepository = candidateRepository,
                reliabilityService = reliabilityService,
                randomValues = emptyList()
            ).claimNextCandidatePair()

        assertEquals(Pair(anchorUserId, partnerAUserId), pair)
        assertEquals(listOf(first.partnerQueueEntryId), candidateRepository.claimAttempts)
    }

    @Test
    fun `legacy mode keeps score descending fallback with fifo tie break`() {
        val lower = candidate("lower", partnerAUserId)
        val higher = candidate("higher", partnerBUserId)
        val candidateRepository =
            FakeCandidateRepository(
                candidates = listOf(lower, higher)
            )
        candidateRepository.claimResults[higher.partnerQueueEntryId] = higher
        val reliabilityService = reliabilityService(enabled = true)
        Mockito.`when`(
            reliabilityService.effectiveScores(anyUuidCollection(), anyOffsetDateTime())
        ).thenReturn(
            mapOf(
                anchorUserId to 100.0,
                partnerAUserId to 80.0,
                partnerBUserId to 120.0
            )
        )
        Mockito.`when`(reliabilityService.matchmakingModifierForScores(100.0, 80.0)).thenReturn(-0.05)
        Mockito.`when`(reliabilityService.matchmakingModifierForScores(100.0, 120.0)).thenReturn(0.05)

        val pair =
            service(
                mode = MatchmakingRankingMode.LEGACY_EARLY_ACCEPT,
                candidateRepository = candidateRepository,
                reliabilityService = reliabilityService,
                randomValues = emptyList(),
                compatibilityScore = 0.5,
                earlyAcceptCompatibilityScore = 0.9
            ).claimNextCandidatePair()

        assertEquals(Pair(anchorUserId, partnerBUserId), pair)
        assertEquals(listOf(higher.partnerQueueEntryId), candidateRepository.claimAttempts)
        Mockito.verify(reliabilityService, Mockito.never()).matchmakingModifierForPair(
            anyUuid(),
            anyUuid(),
            anyOffsetDateTime()
        )
    }

    @Test
    fun `legacy fallback keeps fifo order when combined scores tie`() {
        val first = candidate("fifo-first", partnerAUserId)
        val second = candidate("fifo-second", partnerBUserId)
        val candidateRepository =
            FakeCandidateRepository(
                candidates = listOf(first, second)
            )
        candidateRepository.claimResults[first.partnerQueueEntryId] = first
        val reliabilityService = reliabilityService(enabled = true)
        Mockito.`when`(
            reliabilityService.effectiveScores(anyUuidCollection(), anyOffsetDateTime())
        ).thenReturn(
            mapOf(
                anchorUserId to 100.0,
                partnerAUserId to 100.0,
                partnerBUserId to 100.0
            )
        )
        Mockito.`when`(reliabilityService.matchmakingModifierForScores(100.0, 100.0)).thenReturn(0.0)

        val pair =
            service(
                mode = MatchmakingRankingMode.LEGACY_EARLY_ACCEPT,
                candidateRepository = candidateRepository,
                reliabilityService = reliabilityService,
                randomValues = emptyList(),
                compatibilityScore = 0.5,
                earlyAcceptCompatibilityScore = 0.9
            ).claimNextCandidatePair()

        assertEquals(Pair(anchorUserId, partnerAUserId), pair)
        assertEquals(listOf(first.partnerQueueEntryId), candidateRepository.claimAttempts)
    }

    @Test
    fun `probabilistic mode ignores invalid legacy-only early accept value`() {
        val candidate = candidate("probabilistic-legacy-threshold", partnerAUserId)
        val candidateRepository =
            FakeCandidateRepository(
                candidates = listOf(candidate)
            )
        candidateRepository.claimResults[candidate.partnerQueueEntryId] = candidate
        val reliabilityService = reliabilityService(enabled = false)

        val pair =
            service(
                mode = MatchmakingRankingMode.PROBABILISTIC_WEIGHTED,
                candidateRepository = candidateRepository,
                reliabilityService = reliabilityService,
                randomValues = listOf(0.5),
                earlyAcceptCompatibilityScore = 0.1,
                minCompatibilityScore = 0.2
            ).claimNextCandidatePair()

        assertEquals(Pair(anchorUserId, partnerAUserId), pair)
    }

    @Test
    fun `legacy mode still rejects invalid early accept value`() {
        val candidateRepository =
            FakeCandidateRepository(
                candidates = listOf(candidate("legacy-invalid-threshold", partnerAUserId))
            )

        assertThrows<IllegalArgumentException> {
            service(
                mode = MatchmakingRankingMode.LEGACY_EARLY_ACCEPT,
                candidateRepository = candidateRepository,
                reliabilityService = reliabilityService(enabled = false),
                randomValues = emptyList(),
                earlyAcceptCompatibilityScore = 0.1,
                minCompatibilityScore = 0.2
            ).claimNextCandidatePair()
        }
    }

    @Test
    fun `probabilistic ranking uses shared ranking time for reliability and waiting calculation`() {
        val candidate = candidate("shared-time", partnerAUserId)
        val candidateRepository =
            FakeCandidateRepository(
                candidates = listOf(candidate)
            )
        candidateRepository.claimResults[candidate.partnerQueueEntryId] = candidate
        val reliabilityService = reliabilityService(enabled = true)
        Mockito.`when`(
            reliabilityService.effectiveScores(anyUuidCollection(), anyOffsetDateTime())
        ).thenReturn(
            mapOf(
                anchorUserId to 100.0,
                partnerAUserId to 100.0
            )
        )
        val rankingProperties =
            MatchmakingRankingProperties(
                mode = MatchmakingRankingMode.PROBABILISTIC_WEIGHTED,
                compatibilityTemperature = 0.20,
                reliabilitySimilarityScale = 10.0,
                waitingRelaxationPeriodHours = 72.0,
                maximumSimilarityScaleMultiplier = 3.0
            )
        val weightPolicy = Mockito.mock(ProbabilisticMatchmakingWeightPolicy::class.java)
        Mockito.`when`(weightPolicy.calculate(anyWeightInput()))
            .thenReturn(
                MatchmakingCandidateWeight(
                    compatibilityLogWeight = 0.0,
                    reliabilityLogWeight = 0.0,
                    waitingHours = 0.0,
                    waitingMultiplier = 1.0,
                    effectiveReliabilitySimilarityScale = 10.0,
                    logWeight = 0.0
                )
            )

        service(
            mode = MatchmakingRankingMode.PROBABILISTIC_WEIGHTED,
            candidateRepository = candidateRepository,
            reliabilityService = reliabilityService,
            randomValues = listOf(0.5),
            rankingProperties = rankingProperties,
            probabilisticWeightPolicy = weightPolicy
        ).claimNextCandidatePair()

        @Suppress("UNCHECKED_CAST")
        val userIdsCaptor =
            ArgumentCaptor.forClass(Collection::class.java) as ArgumentCaptor<Collection<UUID>>
        val reliabilityNowCaptor = ArgumentCaptor.forClass(OffsetDateTime::class.java)
        Mockito.verify(reliabilityService).effectiveScores(
            captureUuidCollection(userIdsCaptor),
            captureOffsetDateTime(reliabilityNowCaptor)
        )
        val weightInputCaptor = ArgumentCaptor.forClass(MatchmakingCandidateWeightInput::class.java)
        Mockito.verify(weightPolicy).calculate(captureWeightInput(weightInputCaptor))

        assertEquals(reliabilityNowCaptor.value, weightInputCaptor.value.now)
        assertEquals(candidate.partnerEnteredAt, weightInputCaptor.value.partnerEnteredAt)
    }

    @Test
    fun `large probabilistic candidate window ranks complete window and batches reliability`() {
        val candidates =
            (1..520).map { index ->
                candidate(
                    label = "large-$index",
                    partnerUserId = UUID.nameUUIDFromBytes("large-partner-$index".toByteArray())
                )
            }
        val candidateRepository =
            FakeCandidateRepository(
                candidates = candidates
            )
        val window = candidates.take(500)
        candidateRepository.claimResults[window.last().partnerQueueEntryId] = window.last()
        val reliabilityService = reliabilityService(enabled = true)
        Mockito.`when`(
            reliabilityService.effectiveScores(anyUuidCollection(), anyOffsetDateTime())
        ).thenReturn(
            (listOf(anchorUserId) + window.map { it.pair.userBId })
                .associateWith { 100.0 }
        )
        val compatibilityScorer = CountingCompatibilityScorer(1.0)

        val pair =
            service(
                mode = MatchmakingRankingMode.PROBABILISTIC_WEIGHTED,
                candidateRepository = candidateRepository,
                reliabilityService = reliabilityService,
                randomValues = List(500) { 0.5 },
                candidatePairLimit = 500,
                compatibilityScorer = compatibilityScorer
            ).claimNextCandidatePair()

        @Suppress("UNCHECKED_CAST")
        val userIdsCaptor =
            ArgumentCaptor.forClass(Collection::class.java) as ArgumentCaptor<Collection<UUID>>
        Mockito.verify(reliabilityService, Mockito.times(1))
            .effectiveScores(captureUuidCollection(userIdsCaptor), anyOffsetDateTime())
        assertEquals((listOf(anchorUserId) + window.map { it.pair.userBId }).toSet(), userIdsCaptor.value.toSet())
        Mockito.verify(reliabilityService, Mockito.never()).matchmakingModifierForPair(
            anyUuid(),
            anyUuid(),
            anyOffsetDateTime()
        )
        assertEquals(500, compatibilityScorer.calls)
        assertEquals(window.map { it.partnerQueueEntryId }, candidateRepository.claimAttempts)
        assertEquals(Pair(anchorUserId, window.last().pair.userBId), pair)
    }

    @Test
    fun `affinity off performs zero answer repository calls`() {
        val candidate = candidate("affinity-off", partnerAUserId)
        val candidateRepository = FakeCandidateRepository(listOf(candidate))
        candidateRepository.claimResults[candidate.partnerQueueEntryId] = candidate
        val answerRepository = Mockito.mock(AffinityQuestionAnswerRepository::class.java)

        service(
            mode = MatchmakingRankingMode.PROBABILISTIC_WEIGHTED,
            candidateRepository = candidateRepository,
            reliabilityService = reliabilityService(enabled = false),
            randomValues = listOf(0.5),
            affinityMode = MatchmakingAffinityRankingMode.OFF,
            affinityAnswerRepository = answerRepository
        ).claimNextCandidatePair()

        Mockito.verify(answerRepository, Mockito.never()).findByProfileIdIn(anyUuidCollection())
    }

    @Test
    fun `legacy shadow affinity remains dormant and never loads answers`() {
        val candidate = candidate("legacy-shadow", partnerAUserId)
        val candidateRepository = FakeCandidateRepository(listOf(candidate))
        candidateRepository.claimResults[candidate.partnerQueueEntryId] = candidate
        val answerRepository = Mockito.mock(AffinityQuestionAnswerRepository::class.java)

        val pair =
            service(
                mode = MatchmakingRankingMode.LEGACY_EARLY_ACCEPT,
                candidateRepository = candidateRepository,
                reliabilityService = reliabilityService(enabled = false),
                randomValues = emptyList(),
                affinityMode = MatchmakingAffinityRankingMode.SHADOW,
                affinityAnswerRepository = answerRepository
            ).claimNextCandidatePair()

        assertEquals(Pair(anchorUserId, partnerAUserId), pair)
        Mockito.verify(answerRepository, Mockito.never()).findByProfileIdIn(anyUuidCollection())
    }

    @Test
    fun `shadow affinity batch loads answers once and passes base weights to orderer`() {
        val first = candidate("shadow-first", partnerAUserId)
        val second = candidate("shadow-second", partnerBUserId)
        val candidateRepository = FakeCandidateRepository(listOf(first, second))
        candidateRepository.claimResults[first.partnerQueueEntryId] = first
        val answerRepository = Mockito.mock(AffinityQuestionAnswerRepository::class.java)
        val orderer = Mockito.mock(WeightedMatchmakingCandidateOrderer::class.java)
        Mockito.`when`(orderer.order(anyWeightedCandidateList()))
            .thenAnswer { invocation -> invocation.arguments[0] as List<WeightedMatchmakingPartnerCandidate> }

        service(
            mode = MatchmakingRankingMode.PROBABILISTIC_WEIGHTED,
            candidateRepository = candidateRepository,
            reliabilityService = reliabilityService(enabled = false),
            randomValues = emptyList(),
            affinityMode = MatchmakingAffinityRankingMode.SHADOW,
            affinityAnswerRepository = answerRepository,
            affinityAnswers = listOf(
                affinityAnswer(anchorUserId, "YES"),
                affinityAnswer(partnerAUserId, "YES"),
                affinityAnswer(partnerBUserId, "NO")
            ),
            weightedCandidateOrderer = orderer
        ).claimNextCandidatePair()

        @Suppress("UNCHECKED_CAST")
        val profileIdsCaptor =
            ArgumentCaptor.forClass(Collection::class.java) as ArgumentCaptor<Collection<UUID>>
        Mockito.verify(answerRepository, Mockito.times(1)).findByProfileIdIn(captureUuidCollection(profileIdsCaptor))
        assertEquals(
            setOf(anchorUserId, partnerAUserId, partnerBUserId).map { profileIdForUser(it) }.toSet(),
            profileIdsCaptor.value.toSet()
        )
        val weightedCaptor = weightedCandidateListCaptor()
        Mockito.verify(orderer, Mockito.times(1)).order(captureWeightedCandidateList(weightedCaptor))
        assertEquals(listOf(0.0, 0.0), weightedCaptor.value.map { it.logWeight })
    }

    @Test
    fun `active affinity adds log weight and negative affinity never removes candidate`() {
        val first = candidate("active-first", partnerAUserId)
        val second = candidate("active-second", partnerBUserId)
        val candidateRepository = FakeCandidateRepository(listOf(first, second))
        candidateRepository.claimResults[first.partnerQueueEntryId] = null
        candidateRepository.claimResults[second.partnerQueueEntryId] = second
        val orderer = Mockito.mock(WeightedMatchmakingCandidateOrderer::class.java)
        Mockito.`when`(orderer.order(anyWeightedCandidateList()))
            .thenAnswer { invocation -> invocation.arguments[0] as List<WeightedMatchmakingPartnerCandidate> }

        val pair =
            service(
                mode = MatchmakingRankingMode.PROBABILISTIC_WEIGHTED,
                candidateRepository = candidateRepository,
                reliabilityService = reliabilityService(enabled = false),
                randomValues = emptyList(),
                affinityMode = MatchmakingAffinityRankingMode.ACTIVE,
                affinityAnswers = listOf(
                    affinityAnswer(anchorUserId, "YES"),
                    affinityAnswer(partnerAUserId, "YES"),
                    affinityAnswer(partnerBUserId, "NO")
                ),
                weightedCandidateOrderer = orderer
            ).claimNextCandidatePair()

        val weightedCaptor = weightedCandidateListCaptor()
        Mockito.verify(orderer, Mockito.times(1)).order(captureWeightedCandidateList(weightedCaptor))
        assertTrue(weightedCaptor.value[0].logWeight > 0.0)
        assertTrue(weightedCaptor.value[1].logWeight < 0.0)
        assertEquals(Pair(anchorUserId, partnerBUserId), pair)
        assertEquals(listOf(first.partnerQueueEntryId, second.partnerQueueEntryId), candidateRepository.claimAttempts)
    }

    @Test
    fun `active affinity with no evidence produces exact baseline log weight`() {
        val candidate = candidate("active-no-evidence", partnerAUserId)
        val candidateRepository = FakeCandidateRepository(listOf(candidate))
        candidateRepository.claimResults[candidate.partnerQueueEntryId] = candidate
        val orderer = Mockito.mock(WeightedMatchmakingCandidateOrderer::class.java)
        Mockito.`when`(orderer.order(anyWeightedCandidateList()))
            .thenAnswer { invocation -> invocation.arguments[0] as List<WeightedMatchmakingPartnerCandidate> }

        service(
            mode = MatchmakingRankingMode.PROBABILISTIC_WEIGHTED,
            candidateRepository = candidateRepository,
            reliabilityService = reliabilityService(enabled = false),
            randomValues = emptyList(),
            affinityMode = MatchmakingAffinityRankingMode.ACTIVE,
            affinityAnswers = emptyList(),
            weightedCandidateOrderer = orderer
        ).claimNextCandidatePair()

        val weightedCaptor = weightedCandidateListCaptor()
        Mockito.verify(orderer).order(captureWeightedCandidateList(weightedCaptor))
        assertEquals(0.0, weightedCaptor.value.single().logWeight)
    }

    @Test
    fun `shadow diagnostics do not consume random values beyond one weighted ordering`() {
        val first = candidate("shadow-random-first", partnerAUserId)
        val second = candidate("shadow-random-second", partnerBUserId)
        val candidateRepository = FakeCandidateRepository(listOf(first, second))
        candidateRepository.claimResults[first.partnerQueueEntryId] = first
        val randomSource = CountingRandomSource(listOf(0.5, 0.5))

        service(
            mode = MatchmakingRankingMode.PROBABILISTIC_WEIGHTED,
            candidateRepository = candidateRepository,
            reliabilityService = reliabilityService(enabled = false),
            randomValues = emptyList(),
            affinityMode = MatchmakingAffinityRankingMode.SHADOW,
            affinityAnswers = listOf(
                affinityAnswer(anchorUserId, "YES"),
                affinityAnswer(partnerAUserId, "YES"),
                affinityAnswer(partnerBUserId, "NO")
            ),
            weightedCandidateOrderer = WeightedMatchmakingCandidateOrderer(randomSource)
        ).claimNextCandidatePair()

        assertEquals(2, randomSource.calls)
    }

    @Test
    fun `social shadow preserves complete fallback order while active weights compatible candidates`() {
        val first = candidate("social-first", partnerAUserId)
        val second = candidate("social-second", partnerBUserId)
        for (mode in SocialRankingMode.entries) {
            val candidates = FakeCandidateRepository(listOf(first,second))
            val repo = Mockito.mock(SharedContactRepository::class.java)
            val ranking = MatchmakingRankingProperties(mode = MatchmakingRankingMode.PROBABILISTIC_WEIGHTED,
                social = SocialRankingProperties(mode = mode))
            val ids = listOf(partnerAUserId, partnerBUserId)
            Mockito.`when`(repo.overlaps(anchorUserId,ids,1,1)).thenReturn(mapOf(partnerBUserId to ContactOverlap(11,UUID.randomUUID(),UUID.randomUUID())))
            val settings = SharedContactsProperties(enabled=true,secret=java.util.Base64.getEncoder().encodeToString(ByteArray(32)))
            val contacts = MatchContactService(settings, ranking, repo, Mockito.mock(jakarta.persistence.EntityManager::class.java), SimpleMeterRegistry())
            service(mode=ranking.mode, candidateRepository=candidates, reliabilityService=reliabilityService(false),
                randomValues=listOf(0.5,0.5),rankingProperties=ranking,matchContacts=contacts).claimNextCandidatePair()
            val expected = if (mode == SocialRankingMode.ACTIVE) listOf(second,first) else listOf(first,second)
            assertEquals(expected.map { it.partnerQueueEntryId },candidates.claimAttempts)
            Mockito.verify(repo,Mockito.times(if (mode == SocialRankingMode.OFF) 0 else 1)).overlaps(anchorUserId,ids,1,1)
        }
    }

    @Test
    fun `phone weighting preserves random draws and complete claim fallback`() {
        val first = candidate("phone-first", partnerAUserId)
        val second = candidate("phone-second", partnerBUserId)
        for (mode in VerifiedPhoneRankingMode.entries) {
            val config = MatchmakingRankingProperties(mode = MatchmakingRankingMode.PROBABILISTIC_WEIGHTED,
                verifiedPhone = VerifiedPhoneRankingProperties(mode))
            val preferences = Mockito.mock(MatchmakingPreferenceRepository::class.java)
            val benefits = Mockito.mock(PhoneVerificationBenefits::class.java)
            val ids = listOf(partnerAUserId, partnerBUserId, anchorUserId)
            Mockito.`when`(benefits.enabled()).thenReturn(true)
            Mockito.`when`(preferences.optedIn(ids)).thenReturn(setOf(anchorUserId))
            Mockito.`when`(benefits.verifiedUsers(ids)).thenReturn(setOf(partnerBUserId))
            val ranking = VerifiedPhoneRanking(config, preferences, benefits, SimpleMeterRegistry())
            val candidates = FakeCandidateRepository(listOf(first, second))
            val random = CountingRandomSource(listOf(0.5, 0.5))
            service(mode = config.mode, candidateRepository = candidates, reliabilityService = reliabilityService(false),
                randomValues = emptyList(), rankingProperties = config, phoneRanking = ranking,
                weightedCandidateOrderer = WeightedMatchmakingCandidateOrderer(random)).claimNextCandidatePair()
            val expected = if (mode == VerifiedPhoneRankingMode.ACTIVE) listOf(second, first) else listOf(first, second)
            assertEquals(expected.map { it.partnerQueueEntryId }, candidates.claimAttempts)
            assertEquals(2, random.calls)
            Mockito.verify(preferences, Mockito.times(if (mode == VerifiedPhoneRankingMode.OFF) 0 else 1)).optedIn(ids)
        }
    }

    @Test
    fun `direction count is symmetric for every pair state`() {
        // Bit order: A prefers, B prefers, A verified, B verified.
        val expected = listOf(0, 0, 0, 0, 0, 0, 1, 1, 0, 1, 0, 1, 0, 1, 1, 2)
        expected.forEachIndexed { mask, count ->
            fun bit(index: Int) = mask and (1 shl index) != 0
            assertEquals(count, satisfiedDirections(bit(3), bit(2), bit(1), bit(0)))
            assertEquals(count, satisfiedDirections(bit(2), bit(3), bit(0), bit(1)))
        }
    }

    @Test
    fun `verified phone configuration validates bonus and legacy mode`() {
        for (invalid in listOf(Double.NaN, Double.POSITIVE_INFINITY, -0.01, 1.01)) {
            kotlin.test.assertFailsWith<IllegalArgumentException> { VerifiedPhoneRankingProperties(relativeBonus = invalid) }
        }
        for (valid in listOf(0.0, 0.5, 1.0)) VerifiedPhoneRankingProperties(relativeBonus = valid)
        kotlin.test.assertFailsWith<IllegalArgumentException> {
            MatchmakingRankingProperties(verifiedPhone = VerifiedPhoneRankingProperties(VerifiedPhoneRankingMode.ACTIVE))
        }
        MatchmakingRankingProperties(verifiedPhone = VerifiedPhoneRankingProperties(VerifiedPhoneRankingMode.SHADOW))
    }

    @Test
    fun `active phone weights compose with reliability affinity and shared contacts at bonus boundaries`() {
        val candidates = listOf(candidate("mixed-a", partnerAUserId), candidate("mixed-b", partnerBUserId))
        val ids = listOf(partnerAUserId, partnerBUserId, anchorUserId)
        val preferences = Mockito.mock(MatchmakingPreferenceRepository::class.java)
        val benefits = Mockito.mock(PhoneVerificationBenefits::class.java)
        Mockito.`when`(preferences.optedIn(ids)).thenReturn(ids.toSet())
        Mockito.`when`(benefits.enabled()).thenReturn(true)
        Mockito.`when`(benefits.verifiedUsers(ids)).thenReturn(setOf(anchorUserId, partnerAUserId))
        val contacts = Mockito.mock(MatchContactService::class.java)
        Mockito.`when`(contacts.rankingWeights(candidates)).thenReturn(mapOf(partnerBUserId to 0.2))
        fun weights(bonus: Double): List<Double> {
            val config = MatchmakingRankingProperties(mode = MatchmakingRankingMode.PROBABILISTIC_WEIGHTED,
                verifiedPhone = VerifiedPhoneRankingProperties(VerifiedPhoneRankingMode.ACTIVE, bonus),
                social = SocialRankingProperties(mode = SocialRankingMode.ACTIVE),
                affinity = MatchmakingAffinityRankingProperties(mode = MatchmakingAffinityRankingMode.ACTIVE))
            val reliability = reliabilityService(true)
            Mockito.`when`(reliability.effectiveScores(anyUuidCollection(), anyOffsetDateTime()))
                .thenReturn(mapOf(anchorUserId to 90.0, partnerAUserId to 95.0, partnerBUserId to 100.0))
            val orderer = Mockito.mock(WeightedMatchmakingCandidateOrderer::class.java)
            service(mode = config.mode, rankingProperties = config, candidateRepository = FakeCandidateRepository(candidates),
                reliabilityService = reliability, compatibilityScore = 0.8, randomValues = emptyList(), matchContacts = contacts,
                phoneRanking = VerifiedPhoneRanking(config, preferences, benefits, SimpleMeterRegistry()),
                affinityAnswers = listOf(affinityAnswer(anchorUserId, "YES"), affinityAnswer(partnerAUserId, "YES"),
                    affinityAnswer(partnerBUserId, "NO")), weightedCandidateOrderer = orderer).claimNextCandidatePair()
            val captured = weightedCandidateListCaptor()
            Mockito.verify(orderer).order(captureWeightedCandidateList(captured))
            return captured.value.map { it.logWeight }
        }
        val baseline = weights(0.0)
        for (bonus in listOf(0.5, 1.0)) {
            val result = weights(bonus)
            assertEquals(baseline[0] + 2 * kotlin.math.ln1p(bonus), result[0], 1e-6)
            assertEquals(baseline[1] + kotlin.math.ln1p(bonus), result[1], 1e-6)
        }
    }

    private fun service(
        mode: MatchmakingRankingMode,
        candidateRepository: FakeCandidateRepository,
        reliabilityService: UserReliabilityScoreService,
        randomValues: List<Double>,
        compatibilityScore: Double = 1.0,
        earlyAcceptCompatibilityScore: Double = 0.9,
        minCompatibilityScore: Double = 0.2,
        candidatePairLimit: Int = 10,
        compatibilityScorer: CompatibilityScorer? = null,
        phoneRanking: VerifiedPhoneRanking = Mockito.mock(VerifiedPhoneRanking::class.java),
        matchContacts: MatchContactService = Mockito.mock(MatchContactService::class.java),
        rankingProperties: MatchmakingRankingProperties? = null,
        probabilisticWeightPolicy: ProbabilisticMatchmakingWeightPolicy? = null,
        affinityMode: MatchmakingAffinityRankingMode = MatchmakingAffinityRankingMode.OFF,
        affinityAnswerRepository: AffinityQuestionAnswerRepository = Mockito.mock(AffinityQuestionAnswerRepository::class.java),
        affinityAnswers: List<AffinityQuestionAnswer> = emptyList(),
        weightedCandidateOrderer: WeightedMatchmakingCandidateOrderer? = null
    ): MatchmakingService {
        val profileService = Mockito.mock(ProfileService::class.java)
        Mockito.`when`(profileService.findByUserIds(anyUuidCollection()))
            .thenReturn(
                (listOf(anchorUserId) + candidateRepository.candidates.map { it.pair.userBId })
                    .distinct()
                    .map { userId ->
                        if (userId == anchorUserId) {
                            profile(userId, Gender.FEMALE, Gender.MALE, profileIdForUser(userId))
                        } else {
                            profile(userId, Gender.MALE, Gender.FEMALE, profileIdForUser(userId))
                        }
                    }
            )
        val pairEligibilityService = Mockito.mock(MatchmakingPairEligibilityService::class.java)
        Mockito.`when`(pairEligibilityService.effectiveExclusionPolicy())
            .thenReturn(MatchmakingPairExclusionPolicy.ACTIVE_ONLY)
        val resolvedCompatibilityScorer = compatibilityScorer ?:
            object : CompatibilityScorer {
                override fun score(
                    profileA: Profile,
                    profileB: Profile
                ): Double =
                    compatibilityScore
            }
        val resolvedRankingProperties = rankingProperties ?:
            MatchmakingRankingProperties(
                mode = mode,
                compatibilityTemperature = 0.20,
                reliabilitySimilarityScale = 10.0,
                waitingRelaxationPeriodHours = 72.0,
                maximumSimilarityScaleMultiplier = 3.0,
                affinity = MatchmakingAffinityRankingProperties(mode = affinityMode)
            )
        Mockito.`when`(affinityAnswerRepository.findByProfileIdIn(anyUuidCollection()))
            .thenReturn(affinityAnswers)
        val affinityCatalogProvider = Mockito.mock(AffinityQuestionCatalogProvider::class.java)
        Mockito.`when`(affinityCatalogProvider.getCatalog()).thenReturn(testAffinityCatalog())

        return MatchmakingService(
            verifiedPhoneRanking = phoneRanking,
            matchContacts = matchContacts,
            queueRepository = Mockito.mock(MatchmakingQueueRepository::class.java),
            candidateRepository = candidateRepository,
            userService = Mockito.mock(UserService::class.java),
            profileService = profileService,
            matchmakingAvailabilityService = Mockito.mock(MatchmakingAvailabilityService::class.java),
            compatibilityScorer = resolvedCompatibilityScorer,
            searchLocationMatchFilter = SearchLocationMatchFilter(),
            homeStateInvalidationService = Mockito.mock(HomeStateInvalidationService::class.java),
            userReliabilityScoreService = reliabilityService,
            matchmakingPairEligibilityService = pairEligibilityService,
            rankingProperties = resolvedRankingProperties,
            probabilisticWeightPolicy = probabilisticWeightPolicy ?: ProbabilisticMatchmakingWeightPolicy(resolvedRankingProperties),
            weightedCandidateOrderer = weightedCandidateOrderer ?: WeightedMatchmakingCandidateOrderer(sequenceRandom(randomValues)),
            affinityAnswerRepository = affinityAnswerRepository,
            affinityCatalogProvider = affinityCatalogProvider,
            affinityQuestionPairEvaluator = AffinityQuestionPairEvaluator(),
            affinityPairAssessmentAggregator = AffinityPairAssessmentAggregator(resolvedRankingProperties),
            affinityMetrics = MatchmakingAffinityMetrics(SimpleMeterRegistry()),
            visualAdvancementCapService = Mockito.mock(VisualAdvancementCapService::class.java),
            candidatePairLimit = candidatePairLimit,
            minCompatibilityScore = minCompatibilityScore,
            earlyAcceptCompatibilityScore = earlyAcceptCompatibilityScore
        )
    }

    private fun reliabilityService(enabled: Boolean): UserReliabilityScoreService {
        val service = Mockito.mock(UserReliabilityScoreService::class.java)
        Mockito.`when`(service.enabled).thenReturn(enabled)
        return service
    }

    private fun sequenceRandom(values: List<Double>): MatchmakingRandomSource {
        val iterator = values.iterator()
        return MatchmakingRandomSource {
            if (iterator.hasNext()) {
                iterator.next()
            } else {
                0.5
            }
        }
    }

    private fun candidate(
        label: String,
        partnerUserId: UUID
    ): MatchmakingPartnerCandidate =
        MatchmakingPartnerCandidate(
            partnerQueueEntryId = UUID.nameUUIDFromBytes("queue-$label".toByteArray()),
            partnerEnteredAt = OffsetDateTime.parse("2026-07-14T11:00:00Z"),
            pair = MatchmakingCandidatePair(
                userAId = anchorUserId,
                userBId = partnerUserId,
                userALatitude = -34.6037,
                userALongitude = -58.3816,
                userBLatitude = -34.6037,
                userBLongitude = -58.3816
            )
        )

    private fun profile(
        userId: UUID,
        gender: Gender,
        lookingFor: Gender,
        profileId: UUID
    ): Profile =
        Profile(
            id = profileId,
            userId = userId,
            displayName = "Profile",
            birthDate = LocalDate.now().minusYears(30),
            gender = gender,
            lookingForGenders = mutableSetOf(lookingFor),
            intention = Intention.DATE,
            city = "Buenos Aires",
            countryCode = "AR",
            status = ProfileStatus.ACTIVE
        )

    private fun profileIdForUser(userId: UUID): UUID =
        UUID.nameUUIDFromBytes("profile-$userId".toByteArray())

    private class FakeCandidateRepository(
        val candidates: List<MatchmakingPartnerCandidate>
    ) : MatchmakingCandidateRepository {

        val claimResults = mutableMapOf<UUID, MatchmakingPartnerCandidate?>()
        val claimAttempts = mutableListOf<UUID>()

        override fun claimNextEligibleAnchorForUpdate(
            today: LocalDate,
            now: OffsetDateTime,
            exclusionPolicy: MatchmakingPairExclusionPolicy,
            previousPairingCutoff: OffsetDateTime?,
            firstChatExpirationCutoff: OffsetDateTime?,
            firstChatDecisionMismatchCutoff: OffsetDateTime?
        ): MatchmakingAnchor =
            MatchmakingAnchor(
                queueEntryId = UUID.nameUUIDFromBytes("anchor-queue".toByteArray()),
                userId = UUID.nameUUIDFromBytes("anchor".toByteArray())
            )

        override fun findEligiblePartnerCandidates(
            anchorQueueEntryId: UUID,
            limit: Int,
            today: LocalDate,
            now: OffsetDateTime,
            exclusionPolicy: MatchmakingPairExclusionPolicy,
            previousPairingCutoff: OffsetDateTime?,
            firstChatExpirationCutoff: OffsetDateTime?,
            firstChatDecisionMismatchCutoff: OffsetDateTime?
        ): List<MatchmakingPartnerCandidate> =
            candidates.take(limit)

        override fun tryClaimEligiblePartnerForUpdate(
            anchorQueueEntryId: UUID,
            partnerQueueEntryId: UUID,
            today: LocalDate,
            now: OffsetDateTime,
            exclusionPolicy: MatchmakingPairExclusionPolicy,
            previousPairingCutoff: OffsetDateTime?,
            firstChatExpirationCutoff: OffsetDateTime?,
            firstChatDecisionMismatchCutoff: OffsetDateTime?
        ): MatchmakingPartnerCandidate? {
            claimAttempts.add(partnerQueueEntryId)
            return claimResults[partnerQueueEntryId]
        }
    }

    private fun anyUuidCollection(): Collection<UUID> =
        Mockito.anyCollection<UUID>().let { emptyList() }

    private fun captureUuidCollection(captor: ArgumentCaptor<Collection<UUID>>): Collection<UUID> {
        captor.capture()
        return emptyList()
    }

    private fun captureOffsetDateTime(captor: ArgumentCaptor<OffsetDateTime>): OffsetDateTime {
        captor.capture()
        return OffsetDateTime.now()
    }

    private fun anyWeightInput(): MatchmakingCandidateWeightInput {
        Mockito.any(MatchmakingCandidateWeightInput::class.java)
        return MatchmakingCandidateWeightInput(
            compatibilityScore = 1.0,
            anchorReliabilityScore = 100.0,
            partnerReliabilityScore = 100.0,
            partnerEnteredAt = OffsetDateTime.now(),
            now = OffsetDateTime.now()
        )
    }

    private fun captureWeightInput(
        captor: ArgumentCaptor<MatchmakingCandidateWeightInput>
    ): MatchmakingCandidateWeightInput {
        captor.capture()
        return MatchmakingCandidateWeightInput(
            compatibilityScore = 1.0,
            anchorReliabilityScore = 100.0,
            partnerReliabilityScore = 100.0,
            partnerEnteredAt = OffsetDateTime.now(),
            now = OffsetDateTime.now()
        )
    }

    private fun anyUuid(): UUID =
        Mockito.any(UUID::class.java).let { UUID.randomUUID() }

    private fun anyOffsetDateTime(): OffsetDateTime =
        Mockito.any(OffsetDateTime::class.java).let { OffsetDateTime.now() }

    private fun anyWeightedCandidateList(): List<WeightedMatchmakingPartnerCandidate> {
        Mockito.anyList<WeightedMatchmakingPartnerCandidate>()
        return emptyList()
    }

    @Suppress("UNCHECKED_CAST")
    private fun weightedCandidateListCaptor(): ArgumentCaptor<List<WeightedMatchmakingPartnerCandidate>> =
        ArgumentCaptor.forClass(List::class.java) as ArgumentCaptor<List<WeightedMatchmakingPartnerCandidate>>

    private fun captureWeightedCandidateList(
        captor: ArgumentCaptor<List<WeightedMatchmakingPartnerCandidate>>
    ): List<WeightedMatchmakingPartnerCandidate> {
        captor.capture()
        return emptyList()
    }

    private fun affinityAnswer(
        userId: UUID,
        answerCode: String
    ): AffinityQuestionAnswer =
        AffinityQuestionAnswer(
            profileId = profileIdForUser(userId),
            questionId = "AFFINITY_TEST_001",
            questionSemanticVersion = 1,
            answerCode = answerCode
        )

    private fun testAffinityCatalog(): AffinityQuestionCatalog =
        AffinityQuestionCatalog(
            catalogVersion = "test",
            categories = listOf(AffinityQuestionCategory("VALUES", "Values", displayOrder = 1)),
            questions = listOf(
                AffinityQuestion(
                    id = "AFFINITY_TEST_001",
                    semanticVersion = 1,
                    contentVersion = 1,
                    status = AffinityQuestionStatus.ACTIVE,
                    categoryId = "VALUES",
                    primaryTopic = "test",
                    construct = AffinityConstruct.VALUES_ALIGNMENT,
                    answerType = AffinityAnswerType.SINGLE_CHOICE,
                    prompt = "Test question",
                    options = listOf(
                        AffinityAnswerOption("YES", "Yes", 1),
                        AffinityAnswerOption("NO", "No", 2)
                    ),
                    rankingPolicy = RankingComparisonPolicyConfig(
                        type = RankingComparisonPolicyType.CUSTOM_MATRIX,
                        matrix = mapOf(
                            "YES" to mapOf("YES" to 1.0, "NO" to -1.0),
                            "NO" to mapOf("YES" to -1.0, "NO" to 1.0)
                        )
                    ),
                    conversationPolicy = ConversationComparisonPolicyConfig(type = ConversationComparisonPolicyType.NONE),
                    sensitivity = AffinitySensitivity.STANDARD,
                    rankingEnabled = true,
                    conversationEnabled = false
                )
            )
        )

    private class CountingCompatibilityScorer(
        private val score: Double
    ) : CompatibilityScorer {
        var calls: Int = 0
            private set

        override fun score(
            profileA: Profile,
            profileB: Profile
        ): Double {
            calls += 1
            return score
        }
    }

    private class CountingRandomSource(
        values: List<Double>
    ) : MatchmakingRandomSource {
        private val iterator = values.iterator()
        var calls: Int = 0
            private set

        override fun nextUnitDouble(): Double {
            calls += 1
            return if (iterator.hasNext()) {
                iterator.next()
            } else {
                0.5
            }
        }
    }
}
