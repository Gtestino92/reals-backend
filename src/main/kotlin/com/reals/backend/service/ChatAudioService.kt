package com.reals.backend.service

import com.reals.backend.domain.ChatMessage
import com.reals.backend.domain.PhotoStorageProvider
import com.reals.backend.service.exception.DomainConflictException
import com.reals.backend.service.exception.DomainErrorCode
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

sealed interface ChatAudioSendResult {
    data class Created(val message: ChatMessage) : ChatAudioSendResult
    data class Replayed(val message: ChatMessage) : ChatAudioSendResult
}

@Service
class ChatAudioService(
    private val validationService: ChatAudioValidationService,
    private val storageService: S3StorageService,
    private val mediaCleanupTaskService: MediaCleanupTaskService,
    private val chatMessageService: ChatMessageService
) {
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    fun sendAudioMessage(
        chatId: UUID,
        senderId: UUID,
        clientMessageId: UUID,
        contentType: String?,
        bytes: ByteArray,
        replyTarget: ChatMessageService.ChatReplyTarget? = null,
    ): ChatAudioSendResult {
        val inspection = validationService.inspect(contentType, bytes)
        val sha256 = sha256Hex(bytes)

        chatMessageService.findAudioMessageReplayOrThrowOnConflict(
            chatId = chatId,
            senderId = senderId,
            clientMessageId = clientMessageId,
            audioSha256 = sha256,
            replyTarget = replyTarget,
        )?.let { return ChatAudioSendResult.Replayed(it) }

        try {
            chatMessageService.preflightNewAudioMessage(
                chatId = chatId,
                senderId = senderId,
                replyTarget = replyTarget,
            )
        } catch (ex: DomainConflictException) {
            // The preflight is side-effect free. When it reports a deadline conflict, commit the
            // canonical due outcome in its own locked transaction (no upload) and map the typed
            // rejection only after that transaction returned.
            if (ex.code in DEADLINE_CONFLICT_CODES) {
                val resolution = chatMessageService.resolveDueLifecycleForNewMessage(chatId = chatId, senderId = senderId)
                if (resolution is ChatMessageService.DueLifecycleResolution.RejectedAfterResolution) {
                    throw DomainConflictException(code = resolution.code, message = resolution.message)
                }
            }
            throw ex
        }

        val messageId = UUID.randomUUID()
        val objectKey = storageService.chatAudioObjectKey(chatId = chatId, messageId = messageId)
        val guardTask = mediaCleanupTaskService.createGuardTask(
            storageProvider = PhotoStorageProvider.S3,
            bucket = storageService.mediaBucket(),
            objectKey = objectKey
        )
        val storedObject =
            storageService.uploadChatAudio(
                chatId = chatId,
                messageId = messageId,
                contentType = inspection.contentType,
                bytes = bytes
            )

        return try {
            when (
                val result = chatMessageService.sendAudioMessageWithResult(
                    chatId = chatId,
                    senderId = senderId,
                    clientMessageId = clientMessageId,
                    audioContentType = inspection.contentType,
                    audioSizeBytes = inspection.sizeBytes,
                    audioDurationMillis = inspection.durationMillis,
                    audioSha256 = sha256,
                    audioBucket = storedObject.bucket,
                    audioObjectKey = storedObject.key,
                    cleanupTaskId = guardTask.id,
                    messageId = messageId,
                    replyTarget = replyTarget,
                )
            ) {
                is ChatMessageService.SendAudioMessageResult.Created ->
                    ChatAudioSendResult.Created(result.message)
                is ChatMessageService.SendAudioMessageResult.Replayed ->
                    ChatAudioSendResult.Replayed(result.message)
                is ChatMessageService.SendAudioMessageResult.RejectedAfterResolution ->
                    throw DomainConflictException(code = result.code, message = result.message)
            }
        } catch (ex: DataIntegrityViolationException) {
            val winner = chatMessageService.findAudioMessageReplayOrThrowOnConflict(
                chatId = chatId,
                senderId = senderId,
                clientMessageId = clientMessageId,
                audioSha256 = sha256,
                replyTarget = replyTarget,
            ) ?: throw DomainConflictException(
                code = DomainErrorCode.CHAT_MESSAGE_IDEMPOTENCY_CONFLICT,
                message = "Audio message idempotency race could not be resolved"
            )
            ChatAudioSendResult.Replayed(winner)
        }
    }

    private companion object {
        val DEADLINE_CONFLICT_CODES = setOf(DomainErrorCode.CHAT_EXPIRED, DomainErrorCode.CHAT_ABANDONED)
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return HexFormat.of().formatHex(digest)
    }
}
