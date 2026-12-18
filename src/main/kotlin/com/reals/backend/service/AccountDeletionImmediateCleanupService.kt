package com.reals.backend.service

import com.reals.backend.repository.SharedContactRepository
import com.reals.backend.repository.PhoneAttemptOutcome
import com.reals.backend.repository.PhoneVerificationRepository
import com.reals.backend.repository.ActiveEngagementLockRepository
import com.reals.backend.repository.ConnectionHomeDismissalRepository
import com.reals.backend.repository.MatchmakingAvailabilityNotificationEpisodeRepository
import com.reals.backend.repository.MatchmakingQueueRepository
import com.reals.backend.repository.PushDeviceTokenRepository
import com.reals.backend.repository.PushNotificationDeliveryRepository
import com.reals.backend.repository.UserHomeStatusRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.OffsetDateTime
import java.util.UUID

@Service
@Transactional
class AccountDeletionImmediateCleanupService(
    private val songs: com.reals.backend.service.music.FavoriteSongs,
    private val contacts: SharedContactRepository,
    private val matchmakingQueueRepository: MatchmakingQueueRepository,
    private val activeEngagementLockRepository: ActiveEngagementLockRepository,
    private val matchmakingAvailabilityNotificationEpisodeRepository: MatchmakingAvailabilityNotificationEpisodeRepository,
    private val pushDeviceTokenRepository: PushDeviceTokenRepository,
    private val pushNotificationDeliveryRepository: PushNotificationDeliveryRepository,
    private val connectionHomeDismissalRepository: ConnectionHomeDismissalRepository,
    private val userHomeStatusRepository: UserHomeStatusRepository,
    private val phoneVerifications: PhoneVerificationRepository
) {

    fun deleteEphemeralOperationalData(userId: UUID) {
        songs.clearForDeletion(userId)
        contacts.deleteAccountData(userId)
        matchmakingQueueRepository.deleteByUserId(userId)
        activeEngagementLockRepository.deleteByUserId(userId)
        matchmakingAvailabilityNotificationEpisodeRepository.deleteByUserId(userId)
        pushDeviceTokenRepository.deleteByUserId(userId)
        pushNotificationDeliveryRepository.deleteByUserId(userId)
        connectionHomeDismissalRepository.deleteByUserId(userId)
        userHomeStatusRepository.deleteByUserId(userId)
        // The verified phone association stays reserved during the recovery window; only pending
        // attempts are closed so none can complete after the deletion request.
        phoneVerifications.closeOpenAttempts(userId, PhoneAttemptOutcome.ACCOUNT_DELETED, OffsetDateTime.now())
    }

    /** Finalized deletion, under the caller's user-row lock: releases the verified phone association. */
    fun deleteFinalizedAccountData(userId: UUID) {
        phoneVerifications.deleteAccountData(userId)
    }
}
