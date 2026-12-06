package com.reals.backend.service

import com.reals.backend.domain.AuditAggregateType
import com.reals.backend.domain.AuditEventType
import com.reals.backend.domain.Chat
import com.reals.backend.domain.ChatEndReason
import com.reals.backend.domain.ChatMessage
import com.reals.backend.domain.ChatStatus
import com.reals.backend.domain.ChatType
import com.reals.backend.domain.Connection
import com.reals.backend.domain.SecondChatAttendanceStatus
import com.reals.backend.domain.SecondChatResolutionRequest
import com.reals.backend.domain.SecondChatResolutionRequestStatus
import com.reals.backend.domain.SecondChatResolutionRequestType
import com.reals.backend.domain.UserReliabilityEventType
import com.reals.backend.repository.ChatMessageRepository
import com.reals.backend.repository.ChatRepository
import com.reals.backend.repository.ConnectionRepository
import com.reals.backend.repository.SecondChatParticipationRepository
import com.reals.backend.repository.SecondChatResolutionRequestRepository
import com.reals.backend.service.exception.DomainConflictException
import com.reals.backend.service.exception.DomainErrorCode
import com.reals.backend.service.exception.DomainNotFoundException
import com.reals.backend.service.reliability.UserReliabilityScoreService
import org.springframework.beans.factory.annotation.Value
import org.springframework.data.domain.PageRequest
import org.springframework.security.access.AccessDeniedException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.OffsetDateTime
import java.util.UUID

@Service
@Transactional
class SecondChatConversationLifecycleService(
    private val chatRepository: ChatRepository,
    private val chatMessageRepository: ChatMessageRepository,
    private val connectionRepository: ConnectionRepository,
    private val connectionService: ConnectionService,
    private val participationRepository: SecondChatParticipationRepository,
    private val resolutionRequestRepository: SecondChatResolutionRequestRepository,
    private val userBlockService: UserBlockService,
    private val userReliabilityScoreService: UserReliabilityScoreService,
    private val auditEventService: AuditEventService,
    private val homeStateInvalidationService: HomeStateInvalidationService,
    private val lifecycleTransitionMetrics: LifecycleTransitionMetrics,

    @param:Value("\${chat.second-chat.read-only-retention-minutes:1440}")
    private val readOnlyRetentionMinutes: Long,

    @param:Value("\${chat.second-chat.mutual-completion.minimum-conversation-minutes:10}")
    private val mutualCompletionMinimumConversationMinutes: Long,

    @param:Value("\${chat.second-chat.mutual-completion.request-countdown-seconds:60}")
    private val mutualCompletionRequestCountdownSeconds: Long,

    @param:Value("\${chat.second-chat.mutual-completion.requester-cooldown-seconds:60}")
    private val mutualCompletionRequesterCooldownSeconds: Long,

    @param:Value("\${chat.second-chat.inactivity.claimable-after-minutes:5}")
    private val inactivityClaimableAfterMinutes: Long,

    @param:Value("\${chat.second-chat.inactivity.automatic-close-after-minutes:10}")
    private val inactivityAutomaticCloseAfterMinutes: Long,

    @param:Value("\${chat.second-chat.inactivity.claim-countdown-seconds:60}")
    private val inactivityClaimCountdownSeconds: Long,

    @param:Value("\${chat.second-chat.initial-silence.automatic-close-after-minutes:10}")
    private val initialSilenceAutomaticCloseAfterMinutes: Long
) {

    enum class CompletionDecision {
        ACCEPTED,
        REJECTED
    }

    data class RequestResult(
        val request: SecondChatResolutionRequest?,
        val status: SecondChatConversationStatus,
        val created: Boolean
    )

    sealed interface CompletionDecisionResult {
        data class Applied(
            val request: SecondChatResolutionRequest,
            val status: SecondChatConversationStatus
        ) : CompletionDecisionResult

        data class Rejected(
            val code: DomainErrorCode,
            val message: String,
            val status: SecondChatConversationStatus
        ) : CompletionDecisionResult
    }

    sealed interface SecondChatMessageResult {
        data class Continue(
            val chat: Chat
        ) : SecondChatMessageResult

        data class RejectedAfterResolution(
            val code: DomainErrorCode,
            val message: String
        ) : SecondChatMessageResult
    }

    data class SecondChatConversationStatus(
        val activeResolutionRequest: SecondChatResolutionRequest?,
        val chatStatus: ChatStatus?,
        val endedReason: ChatEndReason?,
        val endedAt: OffsetDateTime?,
        val readOnlyUntil: OffsetDateTime?,
        val mutualCompletionEligibleAt: OffsetDateTime?,
        val canRequestMutualCompletion: Boolean,
        val mutualCompletionCooldownUntil: OffsetDateTime?,
        val inactivityClaimableAt: OffsetDateTime?,
        val inactivityClosesAt: OffsetDateTime?,
        val canClaimPartnerInactivity: Boolean,
        val mustRespondToPartner: Boolean,
        val lastMessageAt: OffsetDateTime?,
        val lastMessageSenderId: UUID?
    )

    fun createMutualCompletionRequest(
        connectionId: UUID,
        requesterUserId: UUID,
        now: OffsetDateTime = OffsetDateTime.now()
    ): RequestResult {
        val context = lockedActiveConversationContext(connectionId, requesterUserId)
        val chat = context.chat
        resolveDueNonTerminalCompletionRequest(chat, now)
        if (resolveDueTerminalOutcome(chat, now, LifecycleTransitionTrigger.REQUEST)) {
            return RequestResult(
                request = null,
                status = buildStatus(context.connection, chat, requesterUserId, now),
                created = false
            )
        }

        validateMutualCompletionEligible(context, requesterUserId, now)

        findPendingRequestForUpdate(connectionId)?.let { pending ->
            if (
                pending.type == SecondChatResolutionRequestType.MUTUAL_COMPLETION &&
                pending.requesterUserId == requesterUserId
            ) {
                return RequestResult(
                    request = pending,
                    status = buildStatus(context.connection, chat, requesterUserId, now),
                    created = false
                )
            }
            throw DomainConflictException(
                code = DomainErrorCode.SECOND_CHAT_COMPLETION_REQUEST_ALREADY_PENDING,
                message = "A second-chat resolution request is already pending for connection $connectionId"
            )
        }

        val request =
            resolutionRequestRepository.saveAndFlush(
                SecondChatResolutionRequest(
                    connectionId = connectionId,
                    chatId = chat.id,
                    requesterUserId = requesterUserId,
                    responderUserId = context.connection.partnerUserId(requesterUserId),
                    type = SecondChatResolutionRequestType.MUTUAL_COMPLETION,
                    status = SecondChatResolutionRequestStatus.PENDING,
                    createdAt = now,
                    expiresAt = minOf(now.plusSeconds(mutualCompletionRequestCountdownSeconds), chat.timeoutAt)
                )
            )
        bumpBoth(context.connection, "second_chat_completion_request_created")
        return RequestResult(
            request = request,
            status = buildStatus(context.connection, chat, requesterUserId, now),
            created = true
        )
    }

    fun decideMutualCompletion(
        connectionId: UUID,
        requestId: UUID,
        responderUserId: UUID,
        decision: CompletionDecision,
        now: OffsetDateTime = OffsetDateTime.now()
    ): CompletionDecisionResult {
        val context = lockedActiveConversationContext(connectionId, responderUserId)
        val chat = context.chat
        if (resolveDueTerminalOutcome(chat, now, LifecycleTransitionTrigger.REQUEST)) {
            return CompletionDecisionResult.Rejected(
                code = DomainErrorCode.SECOND_CHAT_CONVERSATION_ALREADY_RESOLVED,
                message = "Second chat for connection $connectionId is already resolved",
                status = buildStatus(context.connection, chat, responderUserId, now)
            )
        }
        val request =
            resolutionRequestRepository.findByIdForUpdate(requestId)
                ?: throw DomainNotFoundException(
                    code = DomainErrorCode.SECOND_CHAT_COMPLETION_REQUEST_NOT_FOUND,
                    message = "Second-chat completion request was not found"
                )

        if (
            request.connectionId != connectionId ||
            request.chatId != chat.id ||
            request.type != SecondChatResolutionRequestType.MUTUAL_COMPLETION ||
            request.status != SecondChatResolutionRequestStatus.PENDING ||
            request.responderUserId != responderUserId
        ) {
            throw DomainConflictException(
                code = DomainErrorCode.SECOND_CHAT_COMPLETION_REQUEST_NOT_ACTIONABLE,
                message = "Second-chat completion request is not actionable"
            )
        }

        if (!request.expiresAt.isAfter(now)) {
            timeOutCompletionRequest(request, now, LifecycleTransitionTrigger.REQUEST)
            bumpBoth(context.connection, "second_chat_completion_request_timed_out")
            return CompletionDecisionResult.Rejected(
                code = DomainErrorCode.SECOND_CHAT_COMPLETION_REQUEST_NOT_ACTIONABLE,
                message = "Second-chat completion request expired at ${request.expiresAt}",
                status = buildStatus(context.connection, chat, responderUserId, now)
            )
        }

        request.resolvedAt = now
        if (decision == CompletionDecision.REJECTED) {
            request.status = SecondChatResolutionRequestStatus.REJECTED
            resolutionRequestRepository.save(request)
            bumpBoth(context.connection, "second_chat_completion_request_rejected")
            return CompletionDecisionResult.Applied(
                request = request,
                status = buildStatus(context.connection, chat, responderUserId, now)
            )
        }

        request.status = SecondChatResolutionRequestStatus.ACCEPTED
        resolutionRequestRepository.save(request)
        finishSecondChat(
            connection = context.connection,
            chat = chat,
            status = ChatStatus.FINISHED,
            endedReason = ChatEndReason.SECOND_CHAT_MUTUAL_COMPLETION,
            now = now,
            reliabilityRecorder = {
                listOf(context.connection.userAId, context.connection.userBId).forEach { userId ->
                    userReliabilityScoreService.recordEvent(
                        userId = userId,
                        eventType = UserReliabilityEventType.SECOND_CHAT_MUTUAL_COMPLETION,
                        relatedMatchId = chat.matchId,
                        relatedConnectionId = connectionId,
                        relatedChatId = chat.id,
                        occurredAt = now
                    )
                }
            }
        )
        return CompletionDecisionResult.Applied(
            request = request,
            status = buildStatus(context.connection, chat, responderUserId, now)
        )
    }

    fun createPartnerInactivityClaim(
        connectionId: UUID,
        requesterUserId: UUID,
        now: OffsetDateTime = OffsetDateTime.now()
    ): RequestResult {
        val context = lockedActiveConversationContext(connectionId, requesterUserId)
        val chat = context.chat
        resolveDueNonTerminalCompletionRequest(chat, now)
        if (resolveDueTerminalOutcome(chat, now, LifecycleTransitionTrigger.REQUEST)) {
            return RequestResult(
                request = null,
                status = buildStatus(context.connection, chat, requesterUserId, now),
                created = false
            )
        }
        validateInactivityClaimEligible(context, requesterUserId, now)

        findPendingRequestForUpdate(connectionId)?.let { pending ->
            if (
                pending.type == SecondChatResolutionRequestType.PARTNER_INACTIVITY &&
                pending.requesterUserId == requesterUserId
            ) {
                return RequestResult(
                    request = pending,
                    status = buildStatus(context.connection, chat, requesterUserId, now),
                    created = false
                )
            }
            throw DomainConflictException(
                code = DomainErrorCode.SECOND_CHAT_INACTIVITY_CLAIM_ALREADY_PENDING,
                message = "A second-chat resolution request is already pending for connection $connectionId"
            )
        }

        val latestMessage = latestMessage(chat)
            ?: throw inactivityClaimNotAvailable(connectionId)
        val responseClockStartedAt = responseClockStartedAt(chat)
            ?: throw inactivityClaimNotAvailable(connectionId)
        val request =
            resolutionRequestRepository.saveAndFlush(
                SecondChatResolutionRequest(
                    connectionId = connectionId,
                    chatId = chat.id,
                    referenceMessageId = latestMessage.id,
                    requesterUserId = requesterUserId,
                    responderUserId = context.connection.partnerUserId(requesterUserId),
                    type = SecondChatResolutionRequestType.PARTNER_INACTIVITY,
                    status = SecondChatResolutionRequestStatus.PENDING,
                    createdAt = now,
                    expiresAt = minOf(
                        now.plusSeconds(inactivityClaimCountdownSeconds),
                        responseClockStartedAt.plusMinutes(inactivityAutomaticCloseAfterMinutes),
                        chat.timeoutAt
                    )
                )
            )
        bumpBoth(context.connection, "second_chat_inactivity_claim_created")
        return RequestResult(
            request = request,
            status = buildStatus(context.connection, chat, requesterUserId, now),
            created = true
        )
    }

    fun beforeSecondChatMessage(
        chat: Chat,
        senderId: UUID,
        now: OffsetDateTime
    ): SecondChatMessageResult {
        if (chat.chatType != ChatType.SECOND_CHAT) {
            return SecondChatMessageResult.Continue(chat)
        }
        val connectionId = chat.connectionId ?: return rejectedConversationResolved(chat.id)
        connectionRepository.findById(connectionId).orElse(null)
            ?: return rejectedConversationResolved(chat.id)
        val pending = findPendingRequestForUpdate(connectionId)

        // An expired no-show claim is resolved by the attendance processor, which owns the
        // Connection-first lock order; the Chat-locked message path only refuses the message.
        if (
            pending?.type == SecondChatResolutionRequestType.PARTNER_NO_SHOW &&
            !pending.expiresAt.isAfter(now)
        ) {
            return SecondChatMessageResult.RejectedAfterResolution(
                code = DomainErrorCode.SECOND_CHAT_ALREADY_RESOLVED,
                message = "Second chat for connection $connectionId is already resolved by no-show"
            )
        }

        // Earlier-due terminal outcomes (expired inactivity claim, initial silence, automatic
        // inactivity, absolute timeout) win over the new message and commit before rejection.
        if (resolveDueTerminalOutcome(chat, now, LifecycleTransitionTrigger.REQUEST)) {
            return rejectedConversationResolved(chat.id)
        }

        // The conversation is still writable: the new message cancels a live inactivity claim
        // and settles a mutual-completion request (timed out at or after expiry, otherwise cancelled).
        // `pending` is the locked managed row, so a cancellation applied by the resolver is visible here.
        pending?.takeIf { it.status == SecondChatResolutionRequestStatus.PENDING }?.let { stillPending ->
            when (stillPending.type) {
                SecondChatResolutionRequestType.PARTNER_INACTIVITY -> cancelRequest(stillPending, now)
                SecondChatResolutionRequestType.MUTUAL_COMPLETION ->
                    if (!stillPending.expiresAt.isAfter(now)) {
                        timeOutCompletionRequest(stillPending, now, LifecycleTransitionTrigger.REQUEST)
                    } else {
                        cancelRequest(stillPending, now)
                    }
                SecondChatResolutionRequestType.PARTNER_NO_SHOW -> Unit
            }
        }

        return SecondChatMessageResult.Continue(chat)
    }

    fun requireSecondChatMetadataMutationAllowed(
        chat: Chat,
        now: OffsetDateTime
    ) {
        if (chat.chatType != ChatType.SECOND_CHAT) {
            return
        }
        val connectionId = chat.connectionId ?: throw conversationResolvedException(chat.id)
        connectionRepository.findById(connectionId).orElse(null)
            ?: throw conversationResolvedException(chat.id)
        val pending = findPendingRequestForUpdate(connectionId)

        if (
            pending?.type == SecondChatResolutionRequestType.PARTNER_NO_SHOW &&
            !pending.expiresAt.isAfter(now)
        ) {
            throw DomainConflictException(
                code = DomainErrorCode.SECOND_CHAT_ALREADY_RESOLVED,
                message = "Second chat for connection $connectionId is already resolved by no-show"
            )
        }

        if (
            pending?.type == SecondChatResolutionRequestType.PARTNER_INACTIVITY &&
            !pending.expiresAt.isAfter(now)
        ) {
            throw conversationResolvedException(chat.id)
        }

        if (isInitialSilenceDue(chat, now) || isPartnerInactivityDue(chat, now)) {
            throw conversationResolvedException(chat.id)
        }
    }

    fun findExpiredMutualCompletionRequestIds(now: OffsetDateTime, limit: Int): List<UUID> =
        resolutionRequestRepository.findExpiredPendingRequestIdsByType(
            now = now,
            type = SecondChatResolutionRequestType.MUTUAL_COMPLETION,
            pageable = PageRequest.of(0, limit)
        )

    fun processExpiredMutualCompletionRequest(requestId: UUID, now: OffsetDateTime = OffsetDateTime.now()): Boolean {
        // Only the routing key is read before the Chat lock; the request row is first loaded locked.
        val chat = resolutionRequestRepository.findChatIdById(requestId)?.let { chatRepository.findByIdForUpdate(it) } ?: return false
        val request = resolutionRequestRepository.findByIdForUpdate(requestId) ?: return false
        if (
            request.type != SecondChatResolutionRequestType.MUTUAL_COMPLETION ||
            request.status != SecondChatResolutionRequestStatus.PENDING ||
            request.expiresAt.isAfter(now)
        ) {
            return false
        }
        timeOutCompletionRequest(request, now, LifecycleTransitionTrigger.SCHEDULER)
        chat.connectionId?.let { connectionId ->
            connectionRepository.findById(connectionId).orElse(null)?.let {
                bumpBoth(it, "second_chat_completion_request_timed_out")
            }
        }
        return true
    }

    fun findExpiredPartnerInactivityClaimIds(now: OffsetDateTime, limit: Int): List<UUID> =
        resolutionRequestRepository.findExpiredPendingRequestIdsByType(
            now = now,
            type = SecondChatResolutionRequestType.PARTNER_INACTIVITY,
            pageable = PageRequest.of(0, limit)
        )

    fun processExpiredPartnerInactivityClaim(requestId: UUID, now: OffsetDateTime = OffsetDateTime.now()): Boolean {
        val chat = resolutionRequestRepository.findChatIdById(requestId)?.let { chatRepository.findByIdForUpdate(it) } ?: return false
        val request = resolutionRequestRepository.findByIdForUpdate(requestId) ?: return false
        val connection = chat.connectionId?.let { connectionRepository.findById(it).orElse(null) } ?: return false
        if (
            request.type != SecondChatResolutionRequestType.PARTNER_INACTIVITY ||
            request.status != SecondChatResolutionRequestStatus.PENDING ||
            request.expiresAt.isAfter(now)
        ) {
            return false
        }
        return resolvePartnerInactivityClaimLocked(connection, chat, request, now, LifecycleTransitionTrigger.SCHEDULER)
    }

    fun findInitialSilenceDueChatIds(now: OffsetDateTime, limit: Int): List<UUID> =
        chatRepository.findInitialSilenceDueSecondChatIds(
            dueBefore = now.minusMinutes(initialSilenceAutomaticCloseAfterMinutes),
            pageable = PageRequest.of(0, limit)
        )

    /**
     * Scheduler entry point for initial-silence candidates. The candidate is revalidated
     * under the Chat lock and then resolved through the canonical earliest-due precedence,
     * so an absolute timeout that was due first still wins as a neutral outcome.
     */
    fun processInitialSilence(chatId: UUID, now: OffsetDateTime = OffsetDateTime.now()): Boolean {
        val chat = chatRepository.findByIdForUpdate(chatId) ?: return false
        if (chat.status != ChatStatus.ACTIVE || chat.chatType != ChatType.SECOND_CHAT || chat.lastMessageAt != null) {
            return false
        }
        val deadline = initialSilenceDeadline(chat) ?: return false
        if (deadline.isAfter(now)) {
            return false
        }
        return resolveDueTerminalOutcome(chat, now, LifecycleTransitionTrigger.SCHEDULER)
    }

    fun findAutomaticInactivityDueChatIds(now: OffsetDateTime, limit: Int): List<UUID> =
        chatRepository.findAutomaticInactivityDueSecondChatIds(
            dueBefore = now.minusMinutes(inactivityAutomaticCloseAfterMinutes),
            pageable = PageRequest.of(0, limit)
        )

    /**
     * Scheduler entry point for automatic partner-inactivity candidates, revalidated under
     * the Chat lock and resolved through the canonical earliest-due precedence.
     */
    fun processAutomaticInactivity(chatId: UUID, now: OffsetDateTime = OffsetDateTime.now()): Boolean {
        val chat = chatRepository.findByIdForUpdate(chatId) ?: return false
        if (
            chat.status != ChatStatus.ACTIVE ||
            chat.chatType != ChatType.SECOND_CHAT ||
            chat.lastMessageAt == null ||
            chat.lastMessageSenderId == null
        ) {
            return false
        }
        val deadline = automaticInactivityDeadline(chat) ?: return false
        if (deadline.isAfter(now)) {
            return false
        }
        return resolveDueTerminalOutcome(chat, now, LifecycleTransitionTrigger.SCHEDULER)
    }

    fun findTimedOutActiveChatIds(now: OffsetDateTime, limit: Int): List<UUID> {
        require(limit > 0) { "Timed-out active second-chat candidate limit must be positive" }
        return chatRepository.findTimedOutActiveSecondChatIds(
            now = now,
            pageable = PageRequest.of(0, limit)
        )
    }

    /**
     * Applies the active second-chat absolute timeout (`now >= timeoutAt`). The Chat row is
     * locked and revalidated first; an earlier-or-equal-due conversation outcome (expired
     * inactivity claim, initial silence or automatic inactivity) keeps precedence so a delayed
     * or backlogged scheduler cannot replace it with the neutral timeout. The timeout itself
     * settles a pending mutual-completion request, records `CHAT_ENDED`, releases the
     * Connection's engagement locks and invalidates both Home projections in this transaction.
     */
    fun processAbsoluteTimeout(
        chatId: UUID,
        now: OffsetDateTime = OffsetDateTime.now(),
        trigger: LifecycleTransitionTrigger = LifecycleTransitionTrigger.SCHEDULER
    ): Boolean {
        val chat = chatRepository.findByIdForUpdate(chatId) ?: return false
        if (
            chat.status != ChatStatus.ACTIVE ||
            chat.chatType != ChatType.SECOND_CHAT ||
            chat.timeoutAt.isAfter(now)
        ) {
            return false
        }
        return resolveDueTerminalOutcome(chat, now, trigger)
    }

    @Transactional(readOnly = true)
    fun buildStatus(
        connection: Connection,
        chat: Chat?,
        userId: UUID,
        now: OffsetDateTime
    ): SecondChatConversationStatus {
        if (chat == null || chat.chatType != ChatType.SECOND_CHAT) {
            return emptyStatus()
        }
        val activeRequest =
            resolutionRequestRepository.findByConnectionIdAndStatusOrderByCreatedAtDesc(
                connectionId = connection.id,
                status = SecondChatResolutionRequestStatus.PENDING
            ).firstOrNull()
        val conversationStartedAt = chat.conversationStartedAt
        val mutualEligibleAt = conversationStartedAt?.plusMinutes(mutualCompletionMinimumConversationMinutes)
        val latest = latestMessage(chat)
        val responseClockStartedAt = responseClockStartedAt(chat)
        val inactivityClaimableAt = responseClockStartedAt?.plusMinutes(inactivityClaimableAfterMinutes)
        val inactivityClosesAt = responseClockStartedAt?.plusMinutes(inactivityAutomaticCloseAfterMinutes)
        val myMustRespond = chat.lastMessageSenderId != null && chat.lastMessageSenderId != userId
        // A mutual-completion request at or after expiresAt is non-terminal: every mutation path
        // times it out before validating, so it neither blocks other actions nor ends the chat.
        // Its requester cooldown starts at expiresAt, identical before and after persistence.
        val expiredCompletionRequest =
            activeRequest?.takeIf {
                it.type == SecondChatResolutionRequestType.MUTUAL_COMPLETION && !it.expiresAt.isAfter(now)
            }
        val blockingRequest = activeRequest?.takeIf { expiredCompletionRequest == null }
        val cooldownUntil =
            expiredCompletionRequest
                ?.takeIf { it.requesterUserId == userId }
                ?.let { it.expiresAt.plusSeconds(mutualCompletionRequesterCooldownSeconds) }
                ?: mutualCompletionCooldownUntil(connection.id, userId)
        val terminal = chat.status != ChatStatus.ACTIVE || !chat.timeoutAt.isAfter(now)
        val conversationLifecycleDue = isInitialSilenceDue(chat, now) || isPartnerInactivityDue(chat, now)
        val pendingExpired = blockingRequest != null && !blockingRequest.expiresAt.isAfter(now)
        val bothMessaged = listOf(connection.userAId, connection.userBId).all {
            chatMessageRepository.existsByChatSessionIdAndSenderId(chat.id, it)
        }

        return SecondChatConversationStatus(
            activeResolutionRequest = activeRequest,
            chatStatus = chat.status,
            endedReason = chat.endedReason,
            endedAt = chat.endedAt,
            readOnlyUntil = chat.readOnlyUntil,
            mutualCompletionEligibleAt = mutualEligibleAt,
            canRequestMutualCompletion = !terminal &&
                !conversationLifecycleDue &&
                !pendingExpired &&
                blockingRequest == null &&
                mutualEligibleAt != null &&
                !now.isBefore(mutualEligibleAt) &&
                bothMessaged &&
                (cooldownUntil == null || !now.isBefore(cooldownUntil)),
            mutualCompletionCooldownUntil = cooldownUntil?.takeIf { it.isAfter(now) },
            inactivityClaimableAt = inactivityClaimableAt,
            inactivityClosesAt = inactivityClosesAt,
            canClaimPartnerInactivity = !terminal &&
                !conversationLifecycleDue &&
                !pendingExpired &&
                blockingRequest == null &&
                latest != null &&
                latest.senderId == userId &&
                inactivityClaimableAt != null &&
                !now.isBefore(inactivityClaimableAt) &&
                inactivityClosesAt != null &&
                now.isBefore(inactivityClosesAt),
            mustRespondToPartner = !terminal && !conversationLifecycleDue && !pendingExpired && myMustRespond,
            lastMessageAt = chat.lastMessageAt,
            lastMessageSenderId = chat.lastMessageSenderId
        )
    }

    private fun validateMutualCompletionEligible(
        context: SecondChatConversationContext,
        requesterUserId: UUID,
        now: OffsetDateTime
    ) {
        val chat = context.chat
        val conversationStartedAt = chat.conversationStartedAt
            ?: throw completionNotAvailable(context.connection.id)
        if (now.isBefore(conversationStartedAt.plusMinutes(mutualCompletionMinimumConversationMinutes))) {
            throw completionNotAvailable(context.connection.id)
        }
        if (!chat.timeoutAt.isAfter(now)) {
            throw DomainConflictException(
                code = DomainErrorCode.SECOND_CHAT_EXPIRED,
                message = "Second chat for connection ${context.connection.id} expired at ${chat.timeoutAt}"
            )
        }
        val bothJoined = participationRepository.findByConnectionId(context.connection.id)
            .count { it.attendanceStatus == SecondChatAttendanceStatus.ON_TIME || it.attendanceStatus == SecondChatAttendanceStatus.LATE } == 2
        if (!bothJoined) {
            throw completionNotAvailable(context.connection.id)
        }
        if (
            !chatMessageRepository.existsByChatSessionIdAndSenderId(chat.id, context.connection.userAId) ||
            !chatMessageRepository.existsByChatSessionIdAndSenderId(chat.id, context.connection.userBId)
        ) {
            throw completionNotAvailable(context.connection.id)
        }
        mutualCompletionCooldownUntil(context.connection.id, requesterUserId)?.let { cooldownUntil ->
            if (now.isBefore(cooldownUntil)) {
                throw DomainConflictException(
                    code = DomainErrorCode.SECOND_CHAT_COMPLETION_REQUEST_COOLDOWN,
                    message = "Second-chat completion request cooldown is active until $cooldownUntil"
                )
            }
        }
        userBlockService.requirePairNotBlocked(context.connection.userAId, context.connection.userBId)
    }

    private fun validateInactivityClaimEligible(
        context: SecondChatConversationContext,
        requesterUserId: UUID,
        now: OffsetDateTime
    ) {
        val chat = context.chat
        if (chat.conversationStartedAt == null || chat.lastMessageAt == null || chat.lastMessageSenderId == null) {
            throw inactivityClaimNotAvailable(context.connection.id)
        }
        val responseClockStartedAt = responseClockStartedAt(chat)
            ?: throw inactivityClaimNotAvailable(context.connection.id)
        val latestMessage = latestMessage(chat) ?: throw inactivityClaimNotAvailable(context.connection.id)
        if (latestMessage.senderId != requesterUserId || chat.lastMessageSenderId != requesterUserId) {
            throw inactivityClaimNotAvailable(context.connection.id)
        }
        val claimableAt = responseClockStartedAt.plusMinutes(inactivityClaimableAfterMinutes)
        val closesAt = responseClockStartedAt.plusMinutes(inactivityAutomaticCloseAfterMinutes)
        if (now.isBefore(claimableAt) || !now.isBefore(closesAt) || !chat.timeoutAt.isAfter(now)) {
            throw inactivityClaimNotAvailable(context.connection.id)
        }
    }

    private fun lockedActiveConversationContext(
        connectionId: UUID,
        userId: UUID
    ): SecondChatConversationContext {
        val chat = chatRepository.findByConnectionIdAndChatTypeForUpdate(connectionId, ChatType.SECOND_CHAT)
            ?: throw completionNotAvailable(connectionId)
        if (chat.status != ChatStatus.ACTIVE || chat.chatType != ChatType.SECOND_CHAT) {
            throw DomainConflictException(
                code = DomainErrorCode.SECOND_CHAT_CONVERSATION_ALREADY_RESOLVED,
                message = "Second chat for connection $connectionId is already resolved"
            )
        }
        val connection = connectionService.findByIdForUserOrThrow(connectionId, userId)
        if (chat.connectionId != connection.id) {
            throw completionNotAvailable(connectionId)
        }
        userBlockService.requirePairNotBlocked(connection.userAId, connection.userBId)
        return SecondChatConversationContext(connection, chat)
    }

    /**
     * Canonical terminal precedence for an ACTIVE second chat, evaluated under the Chat lock.
     *
     * Candidate outcomes are due when `now >= deadline`:
     * - an expired pending partner-inactivity claim (`expiresAt`);
     * - initial silence (`conversationStartedAt + initial-silence minutes`, no message yet);
     * - automatic partner inactivity (`max(lastMessageAt, conversationStartedAt) + automatic-close minutes`);
     * - absolute timeout (`timeoutAt`).
     *
     * The earliest due deadline wins. At equal instants conversation outcomes precede the neutral
     * absolute timeout, matching the scheduler processing order. Returns true when a terminal
     * outcome was committed to the chat in this transaction.
     */
    private fun resolveDueTerminalOutcome(
        chat: Chat,
        now: OffsetDateTime,
        trigger: LifecycleTransitionTrigger
    ): Boolean {
        if (chat.status != ChatStatus.ACTIVE || chat.chatType != ChatType.SECOND_CHAT) {
            return false
        }
        val connection = chat.connectionId?.let { connectionRepository.findById(it).orElse(null) } ?: return false
        val expiredInactivityClaim =
            findPendingRequestForUpdate(connection.id)?.takeIf {
                it.type == SecondChatResolutionRequestType.PARTNER_INACTIVITY &&
                    it.chatId == chat.id &&
                    !it.expiresAt.isAfter(now)
            }

        val dueOutcomes =
            listOfNotNull(
                expiredInactivityClaim?.let { DueTerminalOutcome(DueTerminalOutcomeType.PARTNER_INACTIVITY_CLAIM, it.expiresAt) },
                initialSilenceDeadline(chat)?.let { DueTerminalOutcome(DueTerminalOutcomeType.INITIAL_SILENCE, it) },
                automaticInactivityDeadline(chat)?.let { DueTerminalOutcome(DueTerminalOutcomeType.AUTOMATIC_INACTIVITY, it) },
                DueTerminalOutcome(DueTerminalOutcomeType.ABSOLUTE_TIMEOUT, chat.timeoutAt)
            )
                .filter { !it.deadline.isAfter(now) }
                // Stable sort: equal instants keep the declaration order above.
                .sortedBy { it.deadline.toInstant() }

        for (outcome in dueOutcomes) {
            when (outcome.type) {
                DueTerminalOutcomeType.PARTNER_INACTIVITY_CLAIM -> {
                    // An invalid claim is cancelled and the next due outcome is evaluated.
                    if (resolvePartnerInactivityClaimLocked(connection, chat, expiredInactivityClaim!!, now, trigger)) {
                        return true
                    }
                }

                DueTerminalOutcomeType.INITIAL_SILENCE -> {
                    finishInitialSilence(connection, chat, now, outcome.deadline, trigger)
                    return true
                }

                DueTerminalOutcomeType.AUTOMATIC_INACTIVITY -> {
                    resolveDueCompletionBeforeTerminal(connection.id, now, trigger)
                    findPendingRequestForUpdate(connection.id)
                        ?.takeIf { it.type == SecondChatResolutionRequestType.PARTNER_INACTIVITY }
                        ?.let { cancelRequest(it, now) }
                    finishPartnerInactivity(
                        connection = connection,
                        chat = chat,
                        abandonedUserId = connection.partnerUserId(chat.lastMessageSenderId!!),
                        now = now,
                        deadlineTransition = DeadlineTransition(
                            transition = LifecycleDeadlineTransition.SECOND_CHAT_AUTOMATIC_INACTIVITY,
                            deadline = outcome.deadline,
                            trigger = trigger
                        )
                    )
                    return true
                }

                DueTerminalOutcomeType.ABSOLUTE_TIMEOUT -> {
                    resolveDueCompletionBeforeTerminal(connection.id, now, trigger)
                    findPendingRequestForUpdate(connection.id)
                        ?.takeIf { it.type == SecondChatResolutionRequestType.PARTNER_INACTIVITY }
                        ?.let { cancelRequest(it, now) }
                    finishSecondChat(
                        connection = connection,
                        chat = chat,
                        status = ChatStatus.EXPIRED,
                        endedReason = ChatEndReason.ABSOLUTE_TIMEOUT,
                        now = now,
                        reliabilityRecorder = {},
                        deadlineTransition = DeadlineTransition(
                            transition = LifecycleDeadlineTransition.SECOND_CHAT_ABSOLUTE_TIMEOUT,
                            deadline = outcome.deadline,
                            trigger = trigger
                        )
                    )
                    return true
                }
            }
        }
        return false
    }

    private fun responseClockStartedAt(chat: Chat): OffsetDateTime? {
        val lastMessageAt = chat.lastMessageAt ?: return null
        val conversationStartedAt = chat.conversationStartedAt ?: return null
        return maxOf(lastMessageAt, conversationStartedAt)
    }

    private fun initialSilenceDeadline(chat: Chat): OffsetDateTime? {
        if (chat.lastMessageAt != null) {
            return null
        }
        return chat.conversationStartedAt?.plusMinutes(initialSilenceAutomaticCloseAfterMinutes)
    }

    private fun automaticInactivityDeadline(chat: Chat): OffsetDateTime? {
        if (chat.lastMessageSenderId == null) {
            return null
        }
        return responseClockStartedAt(chat)?.plusMinutes(inactivityAutomaticCloseAfterMinutes)
    }

    private fun isInitialSilenceDue(chat: Chat, now: OffsetDateTime): Boolean {
        if (chat.status != ChatStatus.ACTIVE || chat.chatType != ChatType.SECOND_CHAT) {
            return false
        }
        return initialSilenceDeadline(chat)?.isAfter(now) == false
    }

    private fun isPartnerInactivityDue(chat: Chat, now: OffsetDateTime): Boolean {
        if (chat.status != ChatStatus.ACTIVE || chat.chatType != ChatType.SECOND_CHAT) {
            return false
        }
        return automaticInactivityDeadline(chat)?.isAfter(now) == false
    }

    private fun resolveDueCompletionBeforeTerminal(
        connectionId: UUID,
        now: OffsetDateTime,
        trigger: LifecycleTransitionTrigger
    ) {
        val pending = findPendingRequestForUpdate(connectionId) ?: return
        if (pending.type != SecondChatResolutionRequestType.MUTUAL_COMPLETION) {
            return
        }
        if (!pending.expiresAt.isAfter(now)) {
            timeOutCompletionRequest(pending, now, trigger)
        } else {
            cancelRequest(pending, now)
        }
    }

    private fun resolveDueNonTerminalCompletionRequest(chat: Chat, now: OffsetDateTime) {
        val connectionId = chat.connectionId ?: return
        val pending = findPendingRequestForUpdate(connectionId) ?: return
        if (
            pending.type == SecondChatResolutionRequestType.MUTUAL_COMPLETION &&
            !pending.expiresAt.isAfter(now)
        ) {
            timeOutCompletionRequest(pending, now, LifecycleTransitionTrigger.REQUEST)
        }
    }

    /**
     * Marks a pending mutual-completion request TIMED_OUT (`now >= expiresAt`). This outcome is
     * non-terminal: the chat stays ACTIVE and the requester cooldown is measured from `expiresAt`.
     */
    private fun timeOutCompletionRequest(
        request: SecondChatResolutionRequest,
        now: OffsetDateTime,
        trigger: LifecycleTransitionTrigger
    ) {
        request.status = SecondChatResolutionRequestStatus.TIMED_OUT
        request.resolvedAt = now
        resolutionRequestRepository.save(request)
        lifecycleTransitionMetrics.recordDeadlineTransition(
            transition = LifecycleDeadlineTransition.SECOND_CHAT_MUTUAL_COMPLETION_TIMEOUT,
            trigger = trigger,
            deadline = request.expiresAt,
            decidedAt = now
        )
    }

    private fun resolvePartnerInactivityClaimLocked(
        connection: Connection,
        chat: Chat,
        request: SecondChatResolutionRequest,
        now: OffsetDateTime,
        trigger: LifecycleTransitionTrigger
    ): Boolean {
        if (
            request.status != SecondChatResolutionRequestStatus.PENDING ||
            request.type != SecondChatResolutionRequestType.PARTNER_INACTIVITY ||
            request.chatId != chat.id ||
            request.referenceMessageId == null
        ) {
            return false
        }
        val referenceMessage = chatMessageRepository.findById(request.referenceMessageId!!).orElse(null) ?: return false
        if (
            referenceMessage.chatSessionId != chat.id ||
            referenceMessage.senderId != request.requesterUserId ||
            request.responderUserId != connection.partnerUserId(request.requesterUserId)
        ) {
            cancelRequest(request, now)
            return false
        }
        val latestMessage = latestMessage(chat)
        if (
            latestMessage?.id != referenceMessage.id ||
            chat.lastMessageSenderId != request.requesterUserId
        ) {
            cancelRequest(request, now)
            return false
        }
        request.status = SecondChatResolutionRequestStatus.COMPLETED
        request.resolvedAt = now
        resolutionRequestRepository.save(request)
        finishPartnerInactivity(
            connection = connection,
            chat = chat,
            abandonedUserId = request.responderUserId,
            now = now,
            deadlineTransition = DeadlineTransition(
                transition = LifecycleDeadlineTransition.SECOND_CHAT_PARTNER_INACTIVITY_CLAIM,
                deadline = request.expiresAt,
                trigger = trigger
            )
        )
        return true
    }

    private fun finishInitialSilence(
        connection: Connection,
        chat: Chat,
        now: OffsetDateTime,
        deadline: OffsetDateTime,
        trigger: LifecycleTransitionTrigger
    ) {
        finishSecondChat(
            connection = connection,
            chat = chat,
            status = ChatStatus.ABANDONED,
            endedReason = ChatEndReason.SECOND_CHAT_NO_CONVERSATION_STARTED,
            now = now,
            reliabilityRecorder = {
                listOf(connection.userAId, connection.userBId).forEach { userId ->
                    userReliabilityScoreService.recordEvent(
                        userId = userId,
                        eventType = UserReliabilityEventType.SECOND_CHAT_NO_CONVERSATION_STARTED,
                        relatedMatchId = chat.matchId,
                        relatedConnectionId = connection.id,
                        relatedChatId = chat.id,
                        occurredAt = now
                    )
                }
            },
            deadlineTransition = DeadlineTransition(
                transition = LifecycleDeadlineTransition.SECOND_CHAT_INITIAL_SILENCE,
                deadline = deadline,
                trigger = trigger
            )
        )
    }

    private fun finishPartnerInactivity(
        connection: Connection,
        chat: Chat,
        abandonedUserId: UUID,
        now: OffsetDateTime,
        deadlineTransition: DeadlineTransition
    ) {
        finishSecondChat(
            connection = connection,
            chat = chat,
            status = ChatStatus.ABANDONED,
            endedReason = ChatEndReason.SECOND_CHAT_PARTNER_INACTIVITY,
            now = now,
            reliabilityRecorder = {
                userReliabilityScoreService.recordEvent(
                    userId = abandonedUserId,
                    eventType = UserReliabilityEventType.SECOND_CHAT_ABANDONED_AFTER_JOIN,
                    relatedMatchId = chat.matchId,
                    relatedConnectionId = connection.id,
                    relatedChatId = chat.id,
                    occurredAt = now
                )
            },
            deadlineTransition = deadlineTransition
        )
    }

    private fun finishSecondChat(
        connection: Connection,
        chat: Chat,
        status: ChatStatus,
        endedReason: ChatEndReason,
        now: OffsetDateTime,
        reliabilityRecorder: () -> Unit,
        deadlineTransition: DeadlineTransition? = null
    ) {
        if (chat.status != ChatStatus.ACTIVE) {
            return
        }
        reliabilityRecorder()
        chat.status = status
        chat.endedReason = endedReason
        chat.endedAt = now
        chat.readOnlyUntil = now.plusMinutes(readOnlyRetentionMinutes)
        chatRepository.save(chat)
        auditEventService.record(
            eventType = AuditEventType.CHAT_ENDED,
            aggregateType = AuditAggregateType.CHAT,
            aggregateId = chat.id,
            metadata = mapOf(
                "chatType" to chat.chatType.name,
                "status" to chat.status.name,
                "endedReason" to endedReason.name,
                "matchId" to chat.matchId,
                "connectionId" to chat.connectionId
            )
        )
        connectionService.releaseEngagement(connection.id)
        bumpBoth(connection, "second_chat_conversation_read_only")
        deadlineTransition?.let {
            lifecycleTransitionMetrics.recordDeadlineTransition(
                transition = it.transition,
                trigger = it.trigger,
                deadline = it.deadline,
                decidedAt = now
            )
        }
    }

    private fun cancelRequest(request: SecondChatResolutionRequest, now: OffsetDateTime) {
        request.status = SecondChatResolutionRequestStatus.CANCELLED
        request.resolvedAt = now
        resolutionRequestRepository.save(request)
    }

    /**
     * Requester cooldown after the latest rejected, timed-out or cancelled mutual-completion
     * request. A timeout starts the cooldown at the authoritative `expiresAt`, not at the
     * (possibly later) instant a scheduler or request persisted it.
     */
    private fun mutualCompletionCooldownUntil(connectionId: UUID, requesterUserId: UUID): OffsetDateTime? =
        resolutionRequestRepository.findLatestResolvedByRequesterAndType(
            connectionId = connectionId,
            requesterUserId = requesterUserId,
            type = SecondChatResolutionRequestType.MUTUAL_COMPLETION,
            statuses = listOf(
                SecondChatResolutionRequestStatus.REJECTED,
                SecondChatResolutionRequestStatus.TIMED_OUT,
                SecondChatResolutionRequestStatus.CANCELLED
            ),
            pageable = PageRequest.of(0, 1)
        ).firstOrNull()?.let { latest ->
            val cooldownStartedAt =
                if (latest.status == SecondChatResolutionRequestStatus.TIMED_OUT) {
                    latest.expiresAt
                } else {
                    latest.resolvedAt
                }
            cooldownStartedAt?.plusSeconds(mutualCompletionRequesterCooldownSeconds)
        }

    private fun findPendingRequestForUpdate(connectionId: UUID): SecondChatResolutionRequest? =
        resolutionRequestRepository.findByConnectionIdAndStatusForUpdate(
            connectionId = connectionId,
            status = SecondChatResolutionRequestStatus.PENDING
        )

    private fun latestMessage(chat: Chat): ChatMessage? =
        chatMessageRepository.findTopByChatSessionIdOrderBySentAtDescIdDesc(chat.id)

    private fun rejectedConversationResolved(chatId: UUID): SecondChatMessageResult.RejectedAfterResolution =
        SecondChatMessageResult.RejectedAfterResolution(
            code = DomainErrorCode.SECOND_CHAT_CONVERSATION_ALREADY_RESOLVED,
            message = "Second chat $chatId is already resolved"
        )

    private fun conversationResolvedException(chatId: UUID): DomainConflictException =
        DomainConflictException(
            code = DomainErrorCode.SECOND_CHAT_CONVERSATION_ALREADY_RESOLVED,
            message = "Second chat $chatId is already resolved"
        )

    private fun completionNotAvailable(connectionId: UUID): DomainConflictException =
        DomainConflictException(
            code = DomainErrorCode.SECOND_CHAT_COMPLETION_NOT_AVAILABLE,
            message = "Second-chat completion is not available for connection $connectionId"
        )

    private fun inactivityClaimNotAvailable(connectionId: UUID): DomainConflictException =
        DomainConflictException(
            code = DomainErrorCode.SECOND_CHAT_INACTIVITY_CLAIM_NOT_AVAILABLE,
            message = "Second-chat inactivity claim is not available for connection $connectionId"
        )

    private fun emptyStatus(): SecondChatConversationStatus =
        SecondChatConversationStatus(
            activeResolutionRequest = null,
            chatStatus = null,
            endedReason = null,
            endedAt = null,
            readOnlyUntil = null,
            mutualCompletionEligibleAt = null,
            canRequestMutualCompletion = false,
            mutualCompletionCooldownUntil = null,
            inactivityClaimableAt = null,
            inactivityClosesAt = null,
            canClaimPartnerInactivity = false,
            mustRespondToPartner = false,
            lastMessageAt = null,
            lastMessageSenderId = null
        )

    private fun bumpBoth(connection: Connection, reason: String) {
        homeStateInvalidationService.bumpBoth(
            userAId = connection.userAId,
            userBId = connection.userBId,
            reason = reason
        )
    }

    private fun Connection.partnerUserId(userId: UUID): UUID =
        when (userId) {
            userAId -> userBId
            userBId -> userAId
            else -> throw AccessDeniedException("User $userId does not belong to connection $id")
        }

    private data class SecondChatConversationContext(
        val connection: Connection,
        val chat: Chat
    )

    private enum class DueTerminalOutcomeType {
        PARTNER_INACTIVITY_CLAIM,
        INITIAL_SILENCE,
        AUTOMATIC_INACTIVITY,
        ABSOLUTE_TIMEOUT
    }

    private data class DueTerminalOutcome(
        val type: DueTerminalOutcomeType,
        val deadline: OffsetDateTime
    )

    private data class DeadlineTransition(
        val transition: LifecycleDeadlineTransition,
        val deadline: OffsetDateTime,
        val trigger: LifecycleTransitionTrigger
    )
}
