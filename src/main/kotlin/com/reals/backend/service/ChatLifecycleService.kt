package com.reals.backend.service

import com.reals.backend.domain.AuditAggregateType
import com.reals.backend.domain.AuditEventType
import com.reals.backend.domain.Chat
import com.reals.backend.domain.ChatEndReason
import com.reals.backend.domain.ChatExitRequestStatus
import com.reals.backend.domain.ChatExitRequestType
import com.reals.backend.domain.ChatStatus
import com.reals.backend.domain.ChatType
import com.reals.backend.domain.ConnectionState
import com.reals.backend.domain.UserReliabilityEventType
import com.reals.backend.repository.ChatDecisionRepository
import com.reals.backend.repository.ChatExitRequestRepository
import com.reals.backend.repository.ChatRepository
import com.reals.backend.service.exception.DomainConflictException
import com.reals.backend.service.exception.DomainErrorCode
import com.reals.backend.service.exception.DomainNotFoundException
import com.reals.backend.service.reliability.UserReliabilityScoreService
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.ApplicationEventPublisher
import org.springframework.data.domain.PageRequest
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.OffsetDateTime
import java.util.UUID

@Service
@Transactional
class ChatLifecycleService(
    private val chatRepository: ChatRepository,
    private val chatDecisionRepository: ChatDecisionRepository,
    private val chatExitRequestRepository: ChatExitRequestRepository,
    private val matchService: MatchService,
    private val connectionService: ConnectionService,
    private val firstChatDecisionPolicyService: FirstChatDecisionPolicyService,
    private val auditEventService: AuditEventService,
    private val userReliabilityScoreService: UserReliabilityScoreService,
    private val eventPublisher: ApplicationEventPublisher,
    private val lifecycleTransitionMetrics: LifecycleTransitionMetrics,

    @param:Value("\${chat.second-chat.duration-minutes:2880}")
    private val secondChatDurationMinutes: Long,

    @param:Value("\${chat.first-chat.inactivity-threshold-minutes:5}")
    private val firstChatInactivityThresholdMinutes: Long
) {

    fun inactivityExpiresAt(chat: Chat): OffsetDateTime? {
        if (chat.chatType != ChatType.FIRST_CHAT) {
            return null
        }

        if (firstChatDecisionPolicyService.isDecisionOnly(chat)) {
            return null
        }

        return (chat.lastMessageAt ?: chat.startedAt)
            .plusMinutes(firstChatInactivityThresholdMinutes)
    }

    /** Result of the locked First Chat write-admission check used by text and audio messages. */
    sealed interface WriteWindowResult {
        data object Open : WriteWindowResult

        /** A due terminal outcome was applied in the current transaction; reject after commit. */
        data class RejectedAfterResolution(
            val code: DomainErrorCode,
            val message: String
        ) : WriteWindowResult
    }

    /**
     * Unconditional terminal transition without deadline revalidation. Lifecycle entry points do
     * not use it: schedulers call [processFirstChatDeadline] and message writes call
     * [resolveWriteWindow], which both revalidate the canonical due outcome under the Chat lock.
     * It is kept for explicit tooling/fixture use and stays a no-op for a non-ACTIVE chat.
     */
    fun endChat(
        chatId: UUID,
        finalStatus: ChatStatus,
        endedReason: ChatEndReason
    ): Boolean {
        require(finalStatus == ChatStatus.EXPIRED || finalStatus == ChatStatus.ABANDONED) {
            "endChat only accepts EXPIRED or ABANDONED, got $finalStatus"
        }
        require(
            (finalStatus == ChatStatus.EXPIRED && endedReason == ChatEndReason.ABSOLUTE_TIMEOUT) ||
                (finalStatus == ChatStatus.ABANDONED && endedReason == ChatEndReason.INACTIVITY_TIMEOUT)
        ) {
            "Invalid endedReason $endedReason for finalStatus $finalStatus"
        }

        val chat = findByIdForUpdateOrThrow(chatId)

        if (chat.status != ChatStatus.ACTIVE) return false

        if (
            finalStatus == ChatStatus.ABANDONED &&
            endedReason == ChatEndReason.INACTIVITY_TIMEOUT &&
            firstChatDecisionPolicyService.isDecisionOnly(chat)
        ) {
            return false
        }

        applyTerminal(
            chat = chat,
            finalStatus = finalStatus,
            endedReason = endedReason,
            endedAt = OffsetDateTime.now(),
            deadlineTransition = null
        )
        return true
    }

    /**
     * Scheduler entry point for First Chat deadline candidates (absolute timeout and inactivity).
     * The candidate query is advisory: the Chat row is locked, re-read and the canonical due
     * outcome is recomputed from current state at [now]. A message committed after candidate
     * selection extends the inactivity deadline, so the candidate is skipped without side effects.
     * Either job applies the earliest due outcome, so job order cannot pick the terminal reason.
     */
    fun processFirstChatDeadline(
        chatId: UUID,
        now: OffsetDateTime = OffsetDateTime.now(),
        trigger: LifecycleTransitionTrigger = LifecycleTransitionTrigger.SCHEDULER
    ): Boolean {
        val chat = chatRepository.findByIdForUpdate(chatId) ?: return false
        val due = dueFirstChatOutcome(chat, now) ?: return false
        applyDueOutcome(chat, due, now, trigger)
        return true
    }

    /**
     * Write admission for a new text or audio message on an already locked [chat]. A non-ACTIVE
     * chat is rejected before any mutation. For an ACTIVE First Chat whose absolute timeout or
     * inactivity deadline is due at [now], the canonical outcome is applied in the current
     * transaction and a typed rejection is returned so the caller can commit and map it to an
     * HTTP conflict afterwards. Second Chat deadlines are owned by
     * [SecondChatConversationLifecycleService], so an ACTIVE Second Chat is [WriteWindowResult.Open] here.
     */
    fun resolveWriteWindow(
        chat: Chat,
        now: OffsetDateTime
    ): WriteWindowResult {
        requireActiveStatus(chat)
        if (chat.chatType != ChatType.FIRST_CHAT) {
            return WriteWindowResult.Open
        }
        val due = dueFirstChatOutcome(chat, now) ?: return WriteWindowResult.Open
        applyDueOutcome(chat, due, now, LifecycleTransitionTrigger.REQUEST)
        val rejection = when (due.type) {
            FirstChatDueOutcomeType.ABSOLUTE_TIMEOUT -> chatExpired()
            FirstChatDueOutcomeType.INACTIVITY -> chatAbandoned()
        }
        return WriteWindowResult.RejectedAfterResolution(code = rejection.code, message = rejection.message ?: rejection.code.name)
    }

    /**
     * Canonical First Chat terminal precedence for an ACTIVE chat at [now]. Each deadline is due
     * when `now >= deadline`: absolute timeout (`timeoutAt`) and inactivity
     * (`coalesce(lastMessageAt, startedAt) + threshold`, not applicable while decision-only).
     * The earliest due deadline wins; at equal instants the absolute timeout wins, matching the
     * long-standing request-path order.
     */
    private fun dueFirstChatOutcome(
        chat: Chat,
        now: OffsetDateTime
    ): FirstChatDueOutcome? {
        if (chat.status != ChatStatus.ACTIVE || chat.chatType != ChatType.FIRST_CHAT) {
            return null
        }
        val timeout = chat.timeoutAt.takeUnless { it.isAfter(now) }
        val inactivity = inactivityExpiresAt(chat)?.takeUnless { it.isAfter(now) }
        return when {
            timeout != null && (inactivity == null || !inactivity.isBefore(timeout)) ->
                FirstChatDueOutcome(FirstChatDueOutcomeType.ABSOLUTE_TIMEOUT, timeout)
            inactivity != null ->
                FirstChatDueOutcome(FirstChatDueOutcomeType.INACTIVITY, inactivity)
            else -> null
        }
    }

    private fun applyDueOutcome(
        chat: Chat,
        due: FirstChatDueOutcome,
        now: OffsetDateTime,
        trigger: LifecycleTransitionTrigger
    ) {
        when (due.type) {
            FirstChatDueOutcomeType.ABSOLUTE_TIMEOUT -> applyTerminal(
                chat = chat,
                finalStatus = ChatStatus.EXPIRED,
                endedReason = ChatEndReason.ABSOLUTE_TIMEOUT,
                endedAt = now,
                deadlineTransition = LifecycleDeadlineTransition.FIRST_CHAT_ABSOLUTE_TIMEOUT to due.deadline,
                trigger = trigger
            )
            FirstChatDueOutcomeType.INACTIVITY -> applyTerminal(
                chat = chat,
                finalStatus = ChatStatus.ABANDONED,
                endedReason = ChatEndReason.INACTIVITY_TIMEOUT,
                endedAt = now,
                deadlineTransition = LifecycleDeadlineTransition.FIRST_CHAT_INACTIVITY to due.deadline,
                trigger = trigger
            )
        }
    }

    private fun applyTerminal(
        chat: Chat,
        finalStatus: ChatStatus,
        endedReason: ChatEndReason,
        endedAt: OffsetDateTime,
        deadlineTransition: Pair<LifecycleDeadlineTransition, OffsetDateTime>?,
        trigger: LifecycleTransitionTrigger = LifecycleTransitionTrigger.REQUEST
    ) {
        chat.status = finalStatus
        chat.endedAt = endedAt
        chat.endedReason = endedReason
        chatRepository.save(chat)
        recordChatEnded(chat)

        when (chat.chatType) {
            ChatType.FIRST_CHAT -> {
                deadlineTransition?.let { (transition, deadline) ->
                    lifecycleTransitionMetrics.recordDeadlineTransition(
                        transition = transition,
                        trigger = trigger,
                        deadline = deadline
                    )
                }
                recordFirstChatExpirationReliability(chat)
                publishFirstChatTerminated(chat)
                matchService.expireMatch(chat.matchId)
            }

            ChatType.SECOND_CHAT -> {
                chat.connectionId?.let {
                    connectionService.closeConnection(connectionId = it)
                }
            }
        }
    }

    fun findInactiveChats(inactivityMinutes: Long): List<Chat> {
        val threshold = OffsetDateTime.now().minusMinutes(inactivityMinutes)
        return chatRepository.findInactiveActiveChats(threshold)
    }

    fun findInactiveChatIds(
        threshold: OffsetDateTime,
        limit: Int
    ): List<UUID> {
        require(limit > 0) { "Inactive chat candidate limit must be positive" }
        return chatRepository.findInactiveActiveChatIds(
            threshold = threshold,
            pageable = PageRequest.of(0, limit)
        )
    }

    fun findTimedOutChats(): List<Chat> {
        return chatRepository.findExpiredActiveFirstChats(
            now = OffsetDateTime.now()
        )
    }

    fun findTimedOutChatIds(
        now: OffsetDateTime,
        limit: Int
    ): List<UUID> {
        require(limit > 0) { "Timed-out chat candidate limit must be positive" }
        return chatRepository.findExpiredActiveFirstChatIds(
            now = now,
            pageable = PageRequest.of(0, limit)
        )
    }

    fun findTimedOutActiveSecondChats(): List<Chat> {
        return chatRepository.findTimedOutActiveSecondChats(
            now = OffsetDateTime.now()
        )
    }

    fun findTimedOutActiveSecondChatIds(
        now: OffsetDateTime,
        limit: Int
    ): List<UUID> {
        require(limit > 0) { "Timed-out active second-chat candidate limit must be positive" }
        return chatRepository.findTimedOutActiveSecondChatIds(
            now = now,
            pageable = PageRequest.of(0, limit)
        )
    }

    fun findTimedOutAvailableSecondChats(): List<Chat> {
        return chatRepository.findTimedOutAvailableSecondChats(
            now = OffsetDateTime.now()
        )
    }

    fun findTimedOutAvailableSecondChatIds(
        now: OffsetDateTime,
        limit: Int
    ): List<UUID> {
        require(limit > 0) { "Timed-out available second-chat candidate limit must be positive" }
        return chatRepository.findTimedOutAvailableSecondChatIds(
            now = now,
            pageable = PageRequest.of(0, limit)
        )
    }

    fun findExpiredReadOnlySecondChats(): List<Chat> {
        return chatRepository.findExpiredReadOnlySecondChats(
            now = OffsetDateTime.now()
        )
    }

    fun findExpiredReadOnlySecondChatIds(
        now: OffsetDateTime,
        limit: Int
    ): List<UUID> {
        require(limit > 0) { "Expired read-only second-chat candidate limit must be positive" }
        return chatRepository.findExpiredReadOnlySecondChatIds(
            now = now,
            pageable = PageRequest.of(0, limit)
        )
    }

    fun closeExpiredScheduledSecondChatWindow(
        connectionId: UUID,
        confirmedDateTime: OffsetDateTime
    ): Boolean {
        val connection = connectionService.findByIdOrThrow(connectionId)

        if (connection.state != ConnectionState.SECOND_CHAT_SCHEDULED) {
            return false
        }

        if (!isSecondChatWindowExpired(confirmedDateTime, OffsetDateTime.now())) {
            return false
        }

        val existingSecondChat =
            chatRepository.findByConnectionIdAndChatType(
                connectionId = connectionId,
                chatType = ChatType.SECOND_CHAT
            )

        if (existingSecondChat != null) {
            return false
        }

        connectionService.closeConnection(connectionId)
        return true
    }

    fun closeExpiredUnactivatedSecondChat(chatId: UUID): Boolean {
        val chat = findByIdOrThrow(chatId)

        if (chat.chatType != ChatType.SECOND_CHAT || chat.status != ChatStatus.AVAILABLE) {
            return false
        }

        if (chat.timeoutAt.isAfter(OffsetDateTime.now())) {
            return false
        }

        chat.status = ChatStatus.CLOSED
        chat.endedAt = OffsetDateTime.now()
        chat.endedReason = ChatEndReason.ABSOLUTE_TIMEOUT
        chatRepository.save(chat)
        recordChatEnded(chat)

        chat.connectionId?.let { connectionService.closeConnection(it) }

        return true
    }

    fun closeExpiredReadOnlySecondChat(chatId: UUID): Boolean {
        val connectionId = chatRepository.findConnectionIdForReadOnlyCleanup(chatId, OffsetDateTime.now()) ?: return false
        connectionService.lockByIdOrThrow(connectionId)
        val chat = findByIdForUpdateOrThrow(chatId)

        if (
            chat.chatType != ChatType.SECOND_CHAT ||
            chat.status !in setOf(ChatStatus.FINISHED, ChatStatus.EXPIRED, ChatStatus.ABANDONED)
        ) {
            return false
        }

        val readOnlyUntil = chat.readOnlyUntil ?: return false
        if (readOnlyUntil.isAfter(OffsetDateTime.now())) {
            return false
        }

        chat.status = ChatStatus.CLOSED
        if (
            chat.endedReason !in setOf(
                ChatEndReason.SECOND_CHAT_NO_SHOW,
                ChatEndReason.SECOND_CHAT_MUTUAL_COMPLETION,
                ChatEndReason.SECOND_CHAT_PARTNER_INACTIVITY,
                ChatEndReason.SECOND_CHAT_NO_CONVERSATION_STARTED
            )
        ) {
            chat.endedReason = ChatEndReason.SECOND_CHAT_READ_ONLY_EXPIRED
        }
        chatRepository.save(chat)
        recordChatEnded(chat)

        chat.connectionId?.let { connectionService.closeConnection(it) }

        return true
    }

    fun recordChatEnded(
        chat: Chat,
        actorUserId: UUID? = null
    ) {
        auditEventService.record(
            eventType = AuditEventType.CHAT_ENDED,
            aggregateType = AuditAggregateType.CHAT,
            aggregateId = chat.id,
            actorUserId = actorUserId,
            metadata = mapOf(
                "chatType" to chat.chatType.name,
                "status" to chat.status.name,
                "endedReason" to chat.endedReason?.name,
                "matchId" to chat.matchId,
                "connectionId" to chat.connectionId
            )
        )
    }

    fun publishFirstChatTerminated(chat: Chat) {
        val endedReason = chat.endedReason ?: return
        eventPublisher.publishEvent(
            FirstChatTerminatedEvent(
                matchId = chat.matchId,
                chatId = chat.id,
                finalStatus = chat.status,
                endedReason = endedReason
            )
        )
    }

    fun findActiveFirstChatOrThrow(matchId: UUID): Chat {
        return findActiveFirstChatOrThrow(
            matchId = matchId,
            unavailableCode = DomainErrorCode.CHAT_NOT_AVAILABLE
        )
    }

    fun findActiveFirstChatOrThrow(
        matchId: UUID,
        unavailableCode: DomainErrorCode
    ): Chat {
        val chat =
            chatRepository.findByMatchIdAndChatType(matchId, ChatType.FIRST_CHAT)
                ?: throw chatNotFound()

        if (chat.status != ChatStatus.ACTIVE) {
            throw chatUnavailableForStatus(chat.status, unavailableCode)
        }

        validateActiveChatWindow(chat)

        return chat
    }

    fun findActiveFirstChatForUpdateOrThrow(matchId: UUID): Chat {
        val chat =
            chatRepository.findByMatchIdAndChatType(matchId, ChatType.FIRST_CHAT)
                ?: throw chatNotFound()

        val lockedChat = findByIdForUpdateOrThrow(chat.id)

        if (lockedChat.status != ChatStatus.ACTIVE) {
            throw chatUnavailableForStatus(
                status = lockedChat.status,
                fallbackCode = DomainErrorCode.CHAT_DECISION_NOT_AVAILABLE
            )
        }

        validateActiveChatWindow(lockedChat)

        return lockedChat
    }

    /** Side-effect-free: whether a `MUTUAL_CANCEL` exit request is currently `PENDING` for [chatId]. */
    fun hasPendingMutualCancellation(chatId: UUID): Boolean =
        chatExitRequestRepository.findByChatIdAndStatusAndType(
            chatId = chatId,
            status = ChatExitRequestStatus.PENDING,
            type = ChatExitRequestType.MUTUAL_CANCEL
        ) != null

    fun requireNoPendingMutualCancellation(chatId: UUID) {
        if (hasPendingMutualCancellation(chatId)) {
            throw DomainConflictException(
                code = DomainErrorCode.CHAT_MUTUAL_CANCELLATION_PENDING,
                message = "A mutual cancellation request is pending"
            )
        }
    }

    fun isSecondChatWindowExpired(
        availableAt: OffsetDateTime,
        now: OffsetDateTime = OffsetDateTime.now()
    ): Boolean =
        !availableAt.plusMinutes(secondChatDurationMinutes).isAfter(now)

    fun validateSecondChatEntryWindow(
        connectionId: UUID,
        availableAt: OffsetDateTime,
        expiresAt: OffsetDateTime,
        now: OffsetDateTime,
        joinRequiredWhenOpen: Boolean = false
    ) {
        if (now.isBefore(availableAt)) {
            throw DomainConflictException(
                code = DomainErrorCode.SECOND_CHAT_NOT_AVAILABLE_YET,
                message = "Second chat for connection $connectionId is available at $availableAt"
            )
        }

        if (!expiresAt.isAfter(now)) {
            throw DomainConflictException(
                code = DomainErrorCode.SECOND_CHAT_EXPIRED,
                message = "Second chat for connection $connectionId expired at $expiresAt"
            )
        }

        if (joinRequiredWhenOpen) {
            throw DomainConflictException(
                code = DomainErrorCode.SECOND_CHAT_JOIN_REQUIRED,
                message = "Second chat for connection $connectionId requires explicit join"
            )
        }
    }

    /**
     * Side-effect-free read predicate: [chat] is a persisted `ACTIVE` First Chat with no canonical
     * terminal outcome due at [now] (absolute timeout or inactivity, each due when
     * `now >= deadline`). It never persists a due outcome.
     */
    fun isFirstChatOpenAt(
        chat: Chat,
        now: OffsetDateTime
    ): Boolean =
        chat.chatType == ChatType.FIRST_CHAT &&
            chat.status == ChatStatus.ACTIVE &&
            dueFirstChatOutcome(chat, now) == null

    /**
     * Side-effect-free active-window validation at the current backend time. It never applies a
     * lifecycle transition: a due First Chat outcome is reported with the conflict its canonical
     * outcome would produce and is persisted by the scheduler (or by a later message write).
     */
    fun validateActiveChatWindow(chat: Chat) =
        validateActiveChatWindowSideEffectFree(chat, OffsetDateTime.now())

    fun validateActiveChatWindowSideEffectFree(
        chat: Chat,
        now: OffsetDateTime
    ) {
        requireActiveStatus(chat)

        if (chat.chatType != ChatType.FIRST_CHAT) {
            if (!now.isBefore(chat.timeoutAt)) {
                throw chatExpired()
            }
            return
        }

        when (dueFirstChatOutcome(chat, now)?.type) {
            FirstChatDueOutcomeType.ABSOLUTE_TIMEOUT -> throw chatExpired()
            FirstChatDueOutcomeType.INACTIVITY -> throw chatAbandoned()
            null -> Unit
        }
    }

    private fun requireActiveStatus(chat: Chat) {
        if (chat.status == ChatStatus.ABANDONED) {
            throw chatAbandoned()
        }

        if (chat.status == ChatStatus.EXPIRED) {
            throw chatExpired()
        }

        if (chat.status != ChatStatus.ACTIVE) {
            throw chatNotAvailable()
        }
    }

    fun validateChatReadable(chat: Chat) =
        validateChatReadable(chat.chatType, chat.status, chat.readOnlyUntil)

    fun validateChatReadable(
        type: ChatType, status: ChatStatus, deadline: OffsetDateTime?, now: OffsetDateTime = OffsetDateTime.now()
    ): OffsetDateTime? {
        if (type == ChatType.SECOND_CHAT && status in setOf(ChatStatus.FINISHED, ChatStatus.EXPIRED, ChatStatus.ABANDONED)) {
            return deadline?.takeIf { now.isBefore(it) } ?: throw chatNotAvailable()
        }
        if (status == ChatStatus.CLOSED) {
            throw chatNotAvailable()
        }
        return null
    }

    fun secondChatNotAvailable(
        message: String
    ): DomainConflictException =
        DomainConflictException(
            code = DomainErrorCode.SECOND_CHAT_NOT_AVAILABLE,
            message = message
        )

    fun chatNotFound(): DomainNotFoundException =
        DomainNotFoundException(
            code = DomainErrorCode.CHAT_NOT_FOUND,
            message = "Chat was not found"
        )

    fun chatNotAvailable(): DomainConflictException =
        DomainConflictException(
            code = DomainErrorCode.CHAT_NOT_AVAILABLE,
            message = "Chat is not available"
        )

    fun chatExpired(): DomainConflictException =
        DomainConflictException(
            code = DomainErrorCode.CHAT_EXPIRED,
            message = "Chat has expired"
        )

    fun chatAbandoned(): DomainConflictException =
        DomainConflictException(
            code = DomainErrorCode.CHAT_ABANDONED,
            message = "Chat was closed due to inactivity"
        )

    fun chatUnavailableForStatus(
        status: ChatStatus,
        fallbackCode: DomainErrorCode
    ): DomainConflictException =
        when (status) {
            ChatStatus.ABANDONED -> chatAbandoned()
            ChatStatus.EXPIRED -> chatExpired()
            else -> DomainConflictException(
                code = fallbackCode,
                message = "Chat is not available"
            )
        }

    private fun findByIdOrThrow(chatId: UUID): Chat {
        return chatRepository.findById(chatId)
            .orElseThrow {
                chatNotFound()
            }
    }

    private fun findByIdForUpdateOrThrow(chatId: UUID): Chat =
        chatRepository.findByIdForUpdate(chatId)
            ?: throw chatNotFound()

    private fun recordFirstChatExpirationReliability(chat: Chat) {
        val match = matchService.findByIdOrThrow(chat.matchId)
        val decision = chatDecisionRepository.findByChatId(chat.id)
        val unresolvedUserIds =
            buildList {
                if (decision?.userADecision == null) {
                    add(match.userAId)
                }
                if (decision?.userBDecision == null) {
                    add(match.userBId)
                }
            }

        unresolvedUserIds.forEach { userId ->
            userReliabilityScoreService.recordEvent(
                userId = userId,
                eventType = UserReliabilityEventType.FIRST_CHAT_EXPIRED_NO_DECISION,
                relatedMatchId = match.id,
                relatedChatId = chat.id
            )
        }
    }

    private enum class FirstChatDueOutcomeType {
        ABSOLUTE_TIMEOUT,
        INACTIVITY
    }

    private data class FirstChatDueOutcome(
        val type: FirstChatDueOutcomeType,
        val deadline: OffsetDateTime
    )
}
