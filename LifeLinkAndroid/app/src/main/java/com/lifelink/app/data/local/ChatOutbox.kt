package com.lifelink.app.data.local

import android.content.Context
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.lifelink.app.LifeLinkApplication
import com.lifelink.app.data.repository.ChatSendHttpException
import com.lifelink.app.domain.ChatAttachment
import com.lifelink.app.domain.ChatMessage
import kotlinx.coroutines.flow.Flow
import java.util.UUID
import java.util.concurrent.TimeUnit
import androidx.work.ListenableWorker.Result as WorkResult

private const val MAX_CHAT_MESSAGE_LENGTH = 2_000
private const val CHAT_OUTBOX_INITIAL_BACKOFF_SECONDS = 30L
private const val ATTACHMENT_IDEMPOTENCY_KEY_LENGTH = 32

private val PERMANENT_CHAT_SEND_HTTP_ERRORS = setOf(400, 401, 403, 404, 409, 410, 413, 415, 422)

internal fun isPermanentChatSendFailure(failure: Throwable?): Boolean {
    val statusCode = (failure as? ChatSendHttpException)?.statusCode ?: return false
    return statusCode in PERMANENT_CHAT_SEND_HTTP_ERRORS
}

internal fun matchesQueuedChatAcknowledgement(
    queued: ChatOutboxEntity,
    ownerId: String,
    sent: ChatMessage,
): Boolean =
    sent.messageId.isNotBlank() &&
        sent.senderId == ownerId &&
        sent.conversationId == queued.conversationId &&
        sent.body == queued.body &&
        when {
            queued.attachmentId == null -> sent.attachment == null
            else -> queued.toChatAttachment()?.let { expected -> sent.attachment == expected } == true
        }

internal object ChatOutboxStatus {
    const val QUEUED = "QUEUED"
    const val SENDING = "SENDING"
    const val FAILED = "FAILED"
    const val ACKNOWLEDGED = "ACKNOWLEDGED"
}

@Entity(
    tableName = "chat_outbox",
    primaryKeys = ["ownerId", "localId"],
    indices = [
        Index(value = ["ownerId", "conversationId", "status", "createdAtEpochMillis"]),
        Index(value = ["ownerId", "idempotencyKey"], unique = true),
    ],
)
data class ChatOutboxEntity(
    val ownerId: String,
    val localId: String,
    val conversationId: String,
    val body: String,
    val idempotencyKey: String,
    val status: String = ChatOutboxStatus.QUEUED,
    val createdAtEpochMillis: Long = System.currentTimeMillis(),
    val attemptCount: Int = 0,
    val lastError: String? = null,
    val serverMessageId: String? = null,
    val serverCreatedAt: String? = null,
    val attachmentId: String? = null,
    val attachmentStoragePath: String? = null,
    val attachmentFileName: String? = null,
    val attachmentMimeType: String? = null,
    val attachmentSizeBytes: Long? = null,
    val attachmentSha256: String? = null,
)

@Dao
interface ChatOutboxDao {
    @Query(
        "SELECT * FROM chat_outbox WHERE ownerId = :ownerId AND conversationId = :conversationId " +
            "ORDER BY createdAtEpochMillis ASC, localId ASC",
    )
    fun observeConversation(ownerId: String, conversationId: String): Flow<List<ChatOutboxEntity>>

    @Query(
        "SELECT * FROM chat_outbox WHERE ownerId = :ownerId AND status = 'QUEUED' " +
            "ORDER BY createdAtEpochMillis ASC, localId ASC LIMIT 1",
    )
    suspend fun nextQueued(ownerId: String): ChatOutboxEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(entity: ChatOutboxEntity): Long

    @Query("SELECT * FROM chat_outbox WHERE ownerId = :ownerId AND idempotencyKey = :idempotencyKey LIMIT 1")
    suspend fun findByIdempotencyKey(ownerId: String, idempotencyKey: String): ChatOutboxEntity?

    @Query(
        "SELECT * FROM chat_outbox WHERE ownerId = :ownerId " +
            "AND status IN ('QUEUED', 'SENDING', 'FAILED') AND attachmentId IS NOT NULL " +
            "ORDER BY createdAtEpochMillis ASC, localId ASC",
    )
    suspend fun pendingAttachmentsForOwner(ownerId: String): List<ChatOutboxEntity>

    @Query("UPDATE chat_outbox SET status = 'QUEUED' WHERE ownerId = :ownerId AND status = 'SENDING'")
    suspend fun recoverInterrupted(ownerId: String)

    @Query(
        "UPDATE chat_outbox SET status = 'SENDING', attemptCount = attemptCount + 1, lastError = NULL " +
            "WHERE ownerId = :ownerId AND localId = :localId AND status = 'QUEUED'",
    )
    suspend fun markSending(ownerId: String, localId: String)

    @Query(
        "UPDATE chat_outbox SET status = 'QUEUED', lastError = :error " +
            "WHERE ownerId = :ownerId AND localId = :localId",
    )
    suspend fun returnToQueue(ownerId: String, localId: String, error: String?)

    @Query(
        "UPDATE chat_outbox SET status = 'FAILED', lastError = :error " +
            "WHERE ownerId = :ownerId AND localId = :localId",
    )
    suspend fun markFailed(ownerId: String, localId: String, error: String)

    @Query(
        "UPDATE chat_outbox SET status = 'ACKNOWLEDGED', serverMessageId = :serverMessageId, " +
            "serverCreatedAt = :serverCreatedAt, lastError = NULL " +
            "WHERE ownerId = :ownerId AND localId = :localId",
    )
    suspend fun markAcknowledged(
        ownerId: String,
        localId: String,
        serverMessageId: String,
        serverCreatedAt: String,
    )

    @Query(
        "DELETE FROM chat_outbox WHERE ownerId = :ownerId AND localId = :localId " +
            "AND status = 'ACKNOWLEDGED' AND serverMessageId = :serverMessageId",
    )
    suspend fun deleteAfterServerConfirmation(ownerId: String, localId: String, serverMessageId: String)

    @Query(
        "UPDATE chat_outbox SET status = 'QUEUED', lastError = NULL " +
            "WHERE ownerId = :ownerId AND localId = :localId AND status = 'FAILED'",
    )
    suspend fun retryFailed(ownerId: String, localId: String): Int

    @Query("SELECT COUNT(*) FROM chat_outbox WHERE ownerId = :ownerId")
    suspend fun countForOwner(ownerId: String): Int

    @Query(
        "SELECT EXISTS(SELECT 1 FROM chat_outbox WHERE ownerId = :ownerId " +
            "AND status IN ('QUEUED', 'SENDING'))",
    )
    suspend fun hasPendingForOwner(ownerId: String): Boolean

    @Query("DELETE FROM chat_outbox WHERE ownerId = :ownerId")
    suspend fun clearAll(ownerId: String)
}

class ChatOutboxRepository(private val ownerId: String, private val dao: ChatOutboxDao, private val workManager: WorkManager) {
    init {
        require(ownerId.isNotBlank())
    }

    fun observe(conversationId: String): Flow<List<ChatOutboxEntity>> =
        dao.observeConversation(ownerId, conversationId)

    suspend fun enqueue(conversationId: String, body: String, attachment: ChatAttachment? = null): ChatOutboxEntity {
        require(conversationId.isNotBlank() && body.isNotBlank() && body.trim().length <= MAX_CHAT_MESSAGE_LENGTH)
        val entity = ChatOutboxEntity(
            ownerId = ownerId,
            localId = UUID.randomUUID().toString(),
            conversationId = conversationId,
            body = body.trim(),
            idempotencyKey = UUID.randomUUID().toString().replace("-", ""),
            attachmentId = attachment?.attachmentId,
            attachmentStoragePath = attachment?.storagePath,
            attachmentFileName = attachment?.fileName,
            attachmentMimeType = attachment?.mimeType,
            attachmentSizeBytes = attachment?.sizeBytes,
            attachmentSha256 = attachment?.sha256,
        )
        check(dao.insert(entity) != -1L) { "This message could not be queued. Please try again." }
        schedule()
        return entity
    }

    suspend fun retry(localId: String): Boolean {
        val changed = dao.retryFailed(ownerId, localId) == 1
        if (changed) schedule()
        return changed
    }

    /**
     * Inserts an attachment message with an idempotency key derived from its stable attachment ID.
     * Re-running upload recovery therefore reuses the same local outbox row instead of sending a duplicate.
     */
    suspend fun enqueueAttachmentOnce(conversationId: String, attachment: ChatAttachment): ChatOutboxEntity {
        require(attachment.uploaderId == ownerId && attachment.conversationId == conversationId)
        val idempotencyKey = attachment.attachmentId.replace("-", "").lowercase()
        require(
            idempotencyKey.length == ATTACHMENT_IDEMPOTENCY_KEY_LENGTH &&
                idempotencyKey.all { it in "0123456789abcdef" },
        )
        val existing = dao.findByIdempotencyKey(ownerId, idempotencyKey)
        if (existing != null) {
            check(existing.conversationId == conversationId &&
                existing.body == "Image attachment" &&
                existing.toChatAttachment() == attachment
            ) { "This attachment is already queued with different message details." }
            if (existing.status == ChatOutboxStatus.QUEUED) schedule()
            return existing
        }
        val entity = ChatOutboxEntity(
            ownerId = ownerId,
            localId = attachment.attachmentId,
            conversationId = conversationId,
            body = "Image attachment",
            idempotencyKey = idempotencyKey,
            attachmentId = attachment.attachmentId,
            attachmentStoragePath = attachment.storagePath,
            attachmentFileName = attachment.fileName,
            attachmentMimeType = attachment.mimeType,
            attachmentSizeBytes = attachment.sizeBytes,
            attachmentSha256 = attachment.sha256,
        )
        val inserted = dao.insert(entity)
        val saved = if (inserted != -1L) entity else dao.findByIdempotencyKey(ownerId, idempotencyKey)
        check(saved != null &&
            saved.conversationId == conversationId &&
            saved.body == entity.body &&
            saved.toChatAttachment() == attachment
        ) { "This attachment message could not be queued safely." }
        if (saved.status == ChatOutboxStatus.QUEUED) schedule()
        return saved
    }

    suspend fun findAttachmentOnce(attachmentId: String): ChatAttachment? {
        val idempotencyKey = attachmentId.replace("-", "").lowercase()
        if (
            idempotencyKey.length != ATTACHMENT_IDEMPOTENCY_KEY_LENGTH ||
            idempotencyKey.any { it !in "0123456789abcdef" }
        ) return null
        return dao.findByIdempotencyKey(ownerId, idempotencyKey)
            ?.toChatAttachment()
            ?.takeIf { it.attachmentId == attachmentId }
    }

    suspend fun pendingAttachmentsForCleanup(): List<ChatAttachment> =
        dao.pendingAttachmentsForOwner(ownerId).mapNotNull { it.toChatAttachment() }

    suspend fun confirmRemoteMessage(localId: String, serverMessageId: String) {
        dao.deleteAfterServerConfirmation(ownerId, localId, serverMessageId)
    }

    /**
     * Re-enqueue durable work when this account becomes active again (including
     * after process recreation or a worker stopped by an account switch).
     * The worker recovers interrupted SENDING rows before draining the queue.
     */
    suspend fun resumePending() {
        if (dao.hasPendingForOwner(ownerId)) schedule()
    }

    private fun schedule() {
        val request = OneTimeWorkRequestBuilder<ChatOutboxWorker>()
            .setInputData(workDataOf(ChatOutboxWorker.OWNER_ID to ownerId))
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build(),
            )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, CHAT_OUTBOX_INITIAL_BACKOFF_SECONDS, TimeUnit.SECONDS)
            .addTag("lifelink-account-$ownerId")
            .build()
        workManager.enqueueUniqueWork(
            "lifelink-chat-outbox-$ownerId",
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            request,
        )
    }
}

fun ChatOutboxEntity.toChatAttachment(): ChatAttachment? {
    if (
        listOf(
            attachmentId,
            attachmentStoragePath,
            attachmentFileName,
            attachmentMimeType,
            attachmentSizeBytes,
            attachmentSha256,
        ).any { it == null }
    ) {
        return null
    }
    return ChatAttachment(
        checkNotNull(attachmentId),
        conversationId,
        ownerId,
        checkNotNull(attachmentStoragePath),
        checkNotNull(attachmentFileName),
        checkNotNull(attachmentMimeType),
        checkNotNull(attachmentSizeBytes),
        checkNotNull(attachmentSha256),
    )
}

private fun Throwable?.toUserFacingSendFailure(): String =
    if (this is ChatSendHttpException) {
        "The server rejected this message (HTTP $statusCode)."
    } else {
        "Connection issue. LifeLink will retry this message automatically."
    }

private enum class ChatOutboxProcessResult {
    CONTINUE,
    RETRY,
    SESSION_CHANGED,
}

class ChatOutboxWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): WorkResult {
        val application = applicationContext as? LifeLinkApplication ?: return WorkResult.failure()
        val ownerId = inputData.getString(OWNER_ID)?.takeIf { it.isNotBlank() }
            ?: return WorkResult.failure()
        val dao = LifeLinkDatabase.getInstance(applicationContext).chatOutboxDao()
        if (!isCurrentOwner(application, ownerId)) return WorkResult.failure()

        dao.recoverInterrupted(ownerId)
        return drainQueue(application, dao, ownerId)
    }

    private suspend fun drainQueue(
        application: LifeLinkApplication,
        dao: ChatOutboxDao,
        ownerId: String,
    ): WorkResult {
        while (true) {
            if (!isCurrentOwner(application, ownerId)) return WorkResult.failure()
            val queued = dao.nextQueued(ownerId) ?: return WorkResult.success()
            dao.markSending(ownerId, queued.localId)
            when (processQueuedMessage(application, dao, ownerId, queued)) {
                ChatOutboxProcessResult.CONTINUE -> continue
                ChatOutboxProcessResult.RETRY -> return WorkResult.retry()
                ChatOutboxProcessResult.SESSION_CHANGED -> return WorkResult.failure()
            }
        }
    }

    private suspend fun processQueuedMessage(
        application: LifeLinkApplication,
        dao: ChatOutboxDao,
        ownerId: String,
        queued: ChatOutboxEntity,
    ): ChatOutboxProcessResult {
        if (!isCurrentOwner(application, ownerId)) return ChatOutboxProcessResult.SESSION_CHANGED
        val result = sendQueuedMessage(application, ownerId, queued)
        val sent = result.getOrNull()
        return if (sent != null) {
            acknowledgeOrFail(dao, ownerId, queued, sent)
            ChatOutboxProcessResult.CONTINUE
        } else {
            handleSendFailure(dao, ownerId, queued, result.exceptionOrNull())
        }
    }

    private suspend fun sendQueuedMessage(
        application: LifeLinkApplication,
        ownerId: String,
        queued: ChatOutboxEntity,
    ): kotlin.Result<ChatMessage> = application.accountContainer(ownerId).privacyRepository.sendMessage(
        queued.conversationId,
        queued.body,
        queued.idempotencyKey,
        queued.attachmentId,
    )

    private suspend fun handleSendFailure(
        dao: ChatOutboxDao,
        ownerId: String,
        queued: ChatOutboxEntity,
        failure: Throwable?,
    ): ChatOutboxProcessResult {
        val message = failure.toUserFacingSendFailure()
        return if (isPermanentChatSendFailure(failure)) {
            dao.markFailed(ownerId, queued.localId, message)
            ChatOutboxProcessResult.CONTINUE
        } else {
            dao.returnToQueue(ownerId, queued.localId, message)
            ChatOutboxProcessResult.RETRY
        }
    }

    private suspend fun acknowledgeOrFail(
        dao: ChatOutboxDao,
        ownerId: String,
        queued: ChatOutboxEntity,
        sent: ChatMessage,
    ) {
        if (matchesQueuedChatAcknowledgement(queued, ownerId, sent)) {
            dao.markAcknowledged(ownerId, queued.localId, sent.messageId, sent.createdAt)
        } else {
            dao.markFailed(
                ownerId,
                queued.localId,
                "The server confirmation did not match this queued message.",
            )
        }
    }

    private fun isCurrentOwner(application: LifeLinkApplication, ownerId: String): Boolean =
        application.authRepository.session.value?.userId == ownerId

    companion object {
        const val OWNER_ID = "owner_id"
    }
}
