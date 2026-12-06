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
import java.time.Clock
import java.time.OffsetDateTime
import java.time.ZoneId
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
    private val clock: Clock,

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
        val created: Boolean,
        /**
         * Set when the requested action is rejected after an independently due settlement (an
         * expired mutual-completion request timed out) was applied in this transaction. The
         * settlement must commit, so the caller maps this to the HTTP conflict after the
         * transactional call returns. Rejections found before any mutation are thrown as usual.
         */
        val rejection: RequestRejection? = null
    )

    data class RequestRejection(
        val code: DomainErrorCode,
        val message: String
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
        /**
         * The conversation stays writable. [pendingRequest] is the connection's locked PENDING
         * request read during resolution, reused by [applySecondChatMessageAdmission].
         */
        data class Continue(
            val chat: Chat,
            val pendingRequest: SecondChatResolutionRequest? = null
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

    /**
     * HTTP write: [now] is resolved after the Chat lock (authoritative backend clock) unless a
     * test injects it explicitly, so a request that waited for the lock across a deadline is
     * evaluated at the time it actually obtained the lock.
     */
    fun createMutualCompletionRequest(
        connectionId: UUID,
        requesterUserId: UUID,
        now: OffsetDateTime? = null
    ): RequestResult {
        val context = lockedActiveConversationContext(connectionId, requesterUserId)
        return createMutualCompletionRequestLocked(context, requesterUserId, now ?: currentTime())
    }

    private fun createMutualCompletionRequestLocked(
        context: SecondChatConversationContext,
        requesterUserId: UUID,
        now: OffsetDateTime
    ): RequestResult {
        val connectionId = context.connection.id
        val chat = context.chat
        // A terminal outcome already due wins (and settles a pending completion request by
        // chronology); the 200 response then carries the terminal status and no new request.
        if (resolveDueTerminalOutcome(context, now, LifecycleTransitionTrigger.REQUEST)) {
            return RequestResult(
                request = null,
                status = buildStatus(context.connection, chat, requesterUserId, now),
                created = false
            )
        }
        val settledExpiredRequest = settleDueNonTerminalCompletionRequest(context, now)

        mutualCompletionRejection(context, requesterUserId, now)?.let { rejection ->
            return rejectAfterSettlement(rejection, settledExpiredRequest, context, requesterUserId, now)
        }

        context.pendingRequest()?.let { pending ->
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
            return rejectAfterSettlement(
                DomainConflictException(
                    code = DomainErrorCode.SECOND_CHAT_COMPLETION_REQUEST_ALREADY_PENDING,
                    message = "A second-chat resolution request is already pending for connection $connectionId"
                ),
                settledExpiredRequest,
                context,
                requesterUserId,
                now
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

    /** HTTP write: [now] is resolved after the Chat lock unless a test injects it explicitly. */
    fun decideMutualCompletion(
        connectionId: UUID,
        requestId: UUID,
        responderUserId: UUID,
        decision: CompletionDecision,
        now: OffsetDateTime? = null
    ): CompletionDecisionResult {
        val context = lockedActiveConversationContext(connectionId, responderUserId)
        return decideMutualCompletionLocked(context, requestId, responderUserId, decision, now ?: currentTime())
    }

    private fun decideMutualCompletionLocked(
        context: SecondChatConversationContext,
        requestId: UUID,
        responderUserId: UUID,
        decision: CompletionDecision,
        now: OffsetDateTime
    ): CompletionDecisionResult {
        val connectionId = context.connection.id
        val chat = context.chat
        if (resolveDueTerminalOutcome(context, now, LifecycleTransitionTrigger.REQUEST)) {
            return CompletionDecisionResult.Rejected(
                code = DomainErrorCode.SECOND_CHAT_CONVERSATION_ALREADY_RESOLVED,
                message = "Second chat for connection $connectionId is already resolved",
                status = buildStatus(context.connection, chat, responderUserId, now)
            )
        }
        val request =
            (context.pendingRequest()?.takeIf { it.id == requestId } ?: resolutionRequestRepository.findByIdForUpdate(requestId))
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

    /** HTTP write: [now] is resolved after the Chat lock unless a test injects it explicitly. */
    fun createPartnerInactivityClaim(
        connectionId: UUID,
        requesterUserId: UUID,
        now: OffsetDateTime? = null
    ): RequestResult {
        val context = lockedActiveConversationContext(connectionId, requesterUserId)
        return createPartnerInactivityClaimLocked(context, requesterUserId, now ?: currentTime())
    }

    private fun createPartnerInactivityClaimLocked(
        context: SecondChatConversationContext,
        requesterUserId: UUID,
        now: OffsetDateTime
    ): RequestResult {
        val connectionId = context.connection.id
        val chat = context.chat
        if (resolveDueTerminalOutcome(context, now, LifecycleTransitionTrigger.REQUEST)) {
            return RequestResult(
                request = null,
                status = buildStatus(context.connection, chat, requesterUserId, now),
                created = false
            )
        }
        val settledExpiredRequest = settleDueNonTerminalCompletionRequest(context, now)
        inactivityClaimRejection(context, requesterUserId, now)?.let { rejection ->
            return rejectAfterSettlement(rejection, settledExpiredRequest, context, requesterUserId, now)
        }

        context.pendingRequest()?.let { pending ->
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
            return rejectAfterSettlement(
                DomainConflictException(
                    code = DomainErrorCode.SECOND_CHAT_INACTIVITY_CLAIM_ALREADY_PENDING,
                    message = "A second-chat resolution request is already pending for connection $connectionId"
                ),
                settledExpiredRequest,
                context,
                requesterUserId,
                now
            )
        }

        // Both values were validated by inactivityClaimRejection under the same lock.
        val latestMessage = latestMessage(chat)
            ?: return rejectAfterSettlement(inactivityClaimNotAvailable(connectionId), settledExpiredRequest, context, requesterUserId, now)
        val responseClockStartedAt = responseClockStartedAt(chat)
            ?: return rejectAfterSettlement(inactivityClaimNotAvailable(connectionId), settledExpiredRequest, context, requesterUserId, now)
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

    /**
     * First half of second-chat message admission, run under the Chat lock before the requested
     * write is validated. Already-due terminal outcomes (expired inactivity claim, initial
     * silence, automatic inactivity, absolute timeout) are committed here and the message is
     * rejected with a typed result; an expired no-show claim (owned by the Connection-first
     * attendance processor) only rejects. Nothing is mutated when the conversation stays writable.
     */
    fun resolveBeforeSecondChatMessage(
        chat: Chat,
        now: OffsetDateTime
    ): SecondChatMessageResult {
        if (chat.chatType != ChatType.SECOND_CHAT) {
            return SecondChatMessageResult.Continue(chat)
        }
        val connectionId = chat.connectionId ?: return rejectedConversationResolved(chat.id)
        val connection = connectionRepository.findById(connectionId).orElse(null)
            ?: return rejectedConversationResolved(chat.id)
        val context = SecondChatConversationContext(connection, chat)
        val pending = context.pendingRequest()

        if (
            pending?.type == SecondChatResolutionRequestType.PARTNER_NO_SHOW &&
            !pending.expiresAt.isAfter(now)
        ) {
            return SecondChatMessageResult.RejectedAfterResolution(
                code = DomainErrorCode.SECOND_CHAT_ALREADY_RESOLVED,
                message = "Second chat for connection $connectionId is already resolved by no-show"
            )
        }

        if (resolveDueTerminalOutcome(context, now, LifecycleTransitionTrigger.REQUEST)) {
            return if (chat.endedReason == ChatEndReason.ABSOLUTE_TIMEOUT) {
                // Same code the absolute expiry always produced for message writes.
                SecondChatMessageResult.RejectedAfterResolution(
                    code = DomainErrorCode.CHAT_EXPIRED,
                    message = "Chat has expired"
                )
            } else {
                rejectedConversationResolved(chat.id)
            }
        }

        return SecondChatMessageResult.Continue(chat, context.pendingRequest())
    }

    /**
     * Second half of message admission, run after every validation passed and immediately before
     * the message is persisted: the new message cancels a live inactivity claim and settles a
     * pending mutual-completion request (timed out at or after `expiresAt`, otherwise cancelled).
     */
    fun applySecondChatMessageAdmission(
        admission: SecondChatMessageResult.Continue,
        now: OffsetDateTime
    ) {
        val pending = admission.pendingRequest?.takeIf { it.status == SecondChatResolutionRequestStatus.PENDING } ?: return
        when (pending.type) {
            SecondChatResolutionRequestType.PARTNER_INACTIVITY -> cancelRequest(pending, now)
            SecondChatResolutionRequestType.MUTUAL_COMPLETION ->
                if (!pending.expiresAt.isAfter(now)) {
                    timeOutCompletionRequest(pending, now, LifecycleTransitionTrigger.REQUEST)
                } else {
                    cancelRequest(pending, now)
                }
            SecondChatResolutionRequestType.PARTNER_NO_SHOW -> Unit
        }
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

    /**
     * Scheduler entry point for an expired mutual-completion request. The Chat is locked first and
     * the request row is then loaded locked. An ACTIVE chat goes through the canonical resolver
     * first, so a terminal deadline that was due before `expiresAt` wins and cancels the request
     * even when this lane runs before the terminal lane; otherwise the request times out.
     */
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
        if (chat.status != ChatStatus.ACTIVE || chat.chatType != ChatType.SECOND_CHAT) {
            settleRequestOfResolvedChat(chat, request, now)
            return true
        }
        val context = schedulerContext(chat, request) ?: return false
        if (resolveDueTerminalOutcome(context, now, LifecycleTransitionTrigger.SCHEDULER)) {
            return true
        }
        timeOutCompletionRequest(request, now, LifecycleTransitionTrigger.SCHEDULER)
        bumpBoth(context.connection, "second_chat_completion_request_timed_out")
        return true
    }

    fun findExpiredPartnerInactivityClaimIds(now: OffsetDateTime, limit: Int): List<UUID> =
        resolutionRequestRepository.findExpiredPendingRequestIdsByType(
            now = now,
            type = SecondChatResolutionRequestType.PARTNER_INACTIVITY,
            pageable = PageRequest.of(0, limit)
        )

    /**
     * Scheduler entry point for an expired partner-inactivity claim. The claim is only one
     * candidate outcome: it is resolved through the canonical earliest-due precedence, so an
     * earlier automatic inactivity, initial silence or absolute timeout wins and the claim is
     * cancelled. A claim on a chat that is no longer ACTIVE is cancelled without penalties.
     */
    fun processExpiredPartnerInactivityClaim(requestId: UUID, now: OffsetDateTime = OffsetDateTime.now()): Boolean {
        val chat = resolutionRequestRepository.findChatIdById(requestId)?.let { chatRepository.findByIdForUpdate(it) } ?: return false
        val request = resolutionRequestRepository.findByIdForUpdate(requestId) ?: return false
        if (
            request.type != SecondChatResolutionRequestType.PARTNER_INACTIVITY ||
            request.status != SecondChatResolutionRequestStatus.PENDING ||
            request.expiresAt.isAfter(now)
        ) {
            return false
        }
        if (chat.status != ChatStatus.ACTIVE || chat.chatType != ChatType.SECOND_CHAT) {
            settleRequestOfResolvedChat(chat, request, now)
            return true
        }
        val context = schedulerContext(chat, request) ?: return false
        val terminal = resolveDueTerminalOutcome(context, now, LifecycleTransitionTrigger.SCHEDULER)
        return terminal || request.status != SecondChatResolutionRequestStatus.PENDING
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
        val context = schedulerContext(chat) ?: return false
        return resolveDueTerminalOutcome(context, now, LifecycleTransitionTrigger.SCHEDULER)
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
        val context = schedulerContext(chat) ?: return false
        return resolveDueTerminalOutcome(context, now, LifecycleTransitionTrigger.SCHEDULER)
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
        val context = schedulerContext(chat) ?: return false
        return resolveDueTerminalOutcome(context, now, trigger)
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

    /**
     * Returns why the requester cannot create a mutual-completion request now, or null when it is
     * eligible. Returned rather than thrown so an already applied settlement can still commit.
     * The pair-block check is done under the Chat lock by [lockedActiveConversationContext]
     * before any mutation.
     */
    private fun mutualCompletionRejection(
        context: SecondChatConversationContext,
        requesterUserId: UUID,
        now: OffsetDateTime
    ): DomainConflictException? {
        val chat = context.chat
        val conversationStartedAt = chat.conversationStartedAt
            ?: return completionNotAvailable(context.connection.id)
        if (now.isBefore(conversationStartedAt.plusMinutes(mutualCompletionMinimumConversationMinutes))) {
            return completionNotAvailable(context.connection.id)
        }
        if (!chat.timeoutAt.isAfter(now)) {
            return DomainConflictException(
                code = DomainErrorCode.SECOND_CHAT_EXPIRED,
                message = "Second chat for connection ${context.connection.id} expired at ${chat.timeoutAt}"
            )
        }
        val bothJoined = participationRepository.findByConnectionId(context.connection.id)
            .count { it.attendanceStatus == SecondChatAttendanceStatus.ON_TIME || it.attendanceStatus == SecondChatAttendanceStatus.LATE } == 2
        if (!bothJoined) {
            return completionNotAvailable(context.connection.id)
        }
        if (
            !chatMessageRepository.existsByChatSessionIdAndSenderId(chat.id, context.connection.userAId) ||
            !chatMessageRepository.existsByChatSessionIdAndSenderId(chat.id, context.connection.userBId)
        ) {
            return completionNotAvailable(context.connection.id)
        }
        mutualCompletionCooldownUntil(context.connection.id, requesterUserId)?.let { cooldownUntil ->
            if (now.isBefore(cooldownUntil)) {
                return DomainConflictException(
                    code = DomainErrorCode.SECOND_CHAT_COMPLETION_REQUEST_COOLDOWN,
                    message = "Second-chat completion request cooldown is active until $cooldownUntil"
                )
            }
        }
        return null
    }

    /** Returns why the requester cannot claim partner inactivity now, or null when eligible. */
    private fun inactivityClaimRejection(
        context: SecondChatConversationContext,
        requesterUserId: UUID,
        now: OffsetDateTime
    ): DomainConflictException? {
        val chat = context.chat
        if (chat.conversationStartedAt == null || chat.lastMessageAt == null || chat.lastMessageSenderId == null) {
            return inactivityClaimNotAvailable(context.connection.id)
        }
        val responseClockStartedAt = responseClockStartedAt(chat)
            ?: return inactivityClaimNotAvailable(context.connection.id)
        val latestMessage = latestMessage(chat) ?: return inactivityClaimNotAvailable(context.connection.id)
        if (latestMessage.senderId != requesterUserId || chat.lastMessageSenderId != requesterUserId) {
            return inactivityClaimNotAvailable(context.connection.id)
        }
        val claimableAt = responseClockStartedAt.plusMinutes(inactivityClaimableAfterMinutes)
        val closesAt = responseClockStartedAt.plusMinutes(inactivityAutomaticCloseAfterMinutes)
        if (now.isBefore(claimableAt) || !now.isBefore(closesAt) || !chat.timeoutAt.isAfter(now)) {
            return inactivityClaimNotAvailable(context.connection.id)
        }
        return null
    }

    /**
     * Rejects a requested action. Before any mutation the domain exception is thrown as usual.
     * When an independently due settlement was already applied in this transaction, it must
     * commit: a typed rejection is returned and mapped to the same HTTP conflict after commit
     * (no rollback of the settlement, no `noRollbackFor`, no self-invoked `REQUIRES_NEW`).
     */
    private fun rejectAfterSettlement(
        rejection: DomainConflictException,
        settled: Boolean,
        context: SecondChatConversationContext,
        userId: UUID,
        now: OffsetDateTime
    ): RequestResult {
        if (!settled) {
            throw rejection
        }
        return RequestResult(
            request = null,
            status = buildStatus(context.connection, context.chat, userId, now),
            created = false,
            rejection = RequestRejection(code = rejection.code, message = rejection.message ?: rejection.code.name)
        )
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
     * Scheduler context for an already locked ACTIVE chat. [lockedRequest] is the request row the
     * processor already locked by id; it is reused as the connection's pending request when it is
     * PENDING (at most one PENDING request per connection, enforced by a unique index).
     */
    private fun schedulerContext(
        chat: Chat,
        lockedRequest: SecondChatResolutionRequest? = null
    ): SecondChatConversationContext? {
        val connection = chat.connectionId?.let { connectionRepository.findById(it).orElse(null) } ?: return null
        return SecondChatConversationContext(connection, chat).also { context ->
            lockedRequest
                ?.takeIf { it.connectionId == connection.id && it.status == SecondChatResolutionRequestStatus.PENDING }
                ?.let { context.adoptPendingRequest(it) }
        }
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
     * The earliest business deadline wins, independent of which entry point or scheduler lane runs
     * first or how late it runs. At equal instants conversation outcomes precede the neutral
     * absolute timeout (declaration order above). A pending non-terminal request is settled
     * against the winning deadline, not against the processing clock: see [settlePendingBeforeTerminal].
     * Returns true when a terminal outcome was committed to the chat in this transaction.
     */
    private fun resolveDueTerminalOutcome(
        context: SecondChatConversationContext,
        now: OffsetDateTime,
        trigger: LifecycleTransitionTrigger
    ): Boolean {
        val chat = context.chat
        val connection = context.connection
        if (chat.status != ChatStatus.ACTIVE || chat.chatType != ChatType.SECOND_CHAT) {
            return false
        }
        val expiredInactivityClaim =
            context.pendingRequest()?.takeIf {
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
                    settlePendingBeforeTerminal(context, outcome.deadline, now, trigger)
                    finishInitialSilence(connection, chat, now, outcome.deadline, trigger)
                    return true
                }

                DueTerminalOutcomeType.AUTOMATIC_INACTIVITY -> {
                    settlePendingBeforeTerminal(context, outcome.deadline, now, trigger)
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
                    settlePendingBeforeTerminal(context, outcome.deadline, now, trigger)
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

    /**
     * Settles the connection's pending non-terminal request before the winning terminal outcome
     * at [terminalDeadline] is applied. A mutual-completion request whose `expiresAt` is at or
     * before the terminal deadline genuinely expired first (or at the same instant, where the
     * non-terminal expiry is applied before the terminal outcome) and is marked `TIMED_OUT`; a
     * request still live at the terminal deadline is `CANCELLED`. A partner-inactivity claim
     * reaching this point did not win and is `CANCELLED`.
     */
    private fun settlePendingBeforeTerminal(
        context: SecondChatConversationContext,
        terminalDeadline: OffsetDateTime,
        now: OffsetDateTime,
        trigger: LifecycleTransitionTrigger
    ) {
        val pending = context.pendingRequest() ?: return
        when (pending.type) {
            SecondChatResolutionRequestType.MUTUAL_COMPLETION ->
                if (!pending.expiresAt.isAfter(terminalDeadline)) {
                    timeOutCompletionRequest(pending, now, trigger)
                } else {
                    cancelRequest(pending, now)
                }
            SecondChatResolutionRequestType.PARTNER_INACTIVITY -> cancelRequest(pending, now)
            SecondChatResolutionRequestType.PARTNER_NO_SHOW -> Unit
        }
    }

    /**
     * Settles a still-PENDING conversation request whose chat already reached a terminal state
     * through another path (for example a safety cancellation), so the expired-request candidate
     * is not selected again. No penalty, audit, metric or Home invalidation is produced.
     */
    private fun settleRequestOfResolvedChat(
        chat: Chat,
        request: SecondChatResolutionRequest,
        now: OffsetDateTime
    ) {
        val endedAt = chat.endedAt
        if (
            request.type == SecondChatResolutionRequestType.MUTUAL_COMPLETION &&
            endedAt != null &&
            !request.expiresAt.isAfter(endedAt)
        ) {
            request.status = SecondChatResolutionRequestStatus.TIMED_OUT
            request.resolvedAt = now
            resolutionRequestRepository.save(request)
            return
        }
        cancelRequest(request, now)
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

    /**
     * Request-path settlement of an expired pending mutual-completion request when no terminal
     * outcome won: times it out (cooldown stays anchored to `expiresAt`) and invalidates both Home
     * projections once. A live request is never touched. Returns true when it was settled.
     */
    private fun settleDueNonTerminalCompletionRequest(
        context: SecondChatConversationContext,
        now: OffsetDateTime
    ): Boolean {
        val pending = context.pendingRequest() ?: return false
        if (
            pending.type != SecondChatResolutionRequestType.MUTUAL_COMPLETION ||
            pending.expiresAt.isAfter(now)
        ) {
            return false
        }
        timeOutCompletionRequest(pending, now, LifecycleTransitionTrigger.REQUEST)
        bumpBoth(context.connection, "second_chat_completion_request_timed_out")
        return true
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
            deadline = request.expiresAt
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
            request.chatId != chat.id
        ) {
            return false
        }
        // The creation path always sets the reference and the FK forbids deleting a referenced
        // message, so a missing reference is not a business state. It is treated like any other
        // invalid claim (cancelled, no penalty) so it can never block lifecycle processing.
        val referenceMessage = request.referenceMessageId?.let { chatMessageRepository.findById(it).orElse(null) }
        if (
            referenceMessage == null ||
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
                deadline = it.deadline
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

    /** Authoritative backend clock for HTTP writes; read only after the aggregate lock. */
    private fun currentTime(): OffsetDateTime =
        OffsetDateTime.ofInstant(clock.instant(), ZoneId.systemDefault())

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

    /**
     * Locked conversation context shared by one transition. The connection's PENDING request is
     * read with `FOR UPDATE` at most once and reused: while the Chat lock is held no other
     * transaction can create or settle a request for this connection, and settlements applied in
     * this transaction mutate the same managed row, which is then no longer returned.
     */
    private inner class SecondChatConversationContext(
        val connection: Connection,
        val chat: Chat
    ) {
        private var pendingLoaded = false
        private var pending: SecondChatResolutionRequest? = null

        fun pendingRequest(): SecondChatResolutionRequest? {
            if (!pendingLoaded) {
                pending = findPendingRequestForUpdate(connection.id)
                pendingLoaded = true
            }
            return pending?.takeIf { it.status == SecondChatResolutionRequestStatus.PENDING }
        }

        fun adoptPendingRequest(request: SecondChatResolutionRequest) {
            pending = request
            pendingLoaded = true
        }
    }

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
