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
import androidx.work.ListenableWorker.Result as WorkResult
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.lifelink.app.LifeLinkApplication
import java.util.concurrent.TimeUnit

private const val CHAT_ATTACHMENT_RECOVERY_BACKOFF_SECONDS = 30L

internal object ChatAttachmentUploadState {
    const val STAGED = "STAGED"
    const val UPLOADED = "UPLOADED"
    const val REGISTERED = "REGISTERED"
}

@Entity(
    tableName = "chat_attachment_upload_journal",
    primaryKeys = ["ownerId", "attachmentId"],
    indices = [Index(value = ["ownerId", "createdAtEpochMillis"])],
)
data class ChatAttachmentUploadEntity(
    val ownerId: String,
    val attachmentId: String,
    val conversationId: String,
    val storagePath: String,
    val fileName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val sha256: String,
    val stagedFilePath: String,
    val uploadState: String = ChatAttachmentUploadState.STAGED,
    val processorId: String? = null,
    val leaseUntilEpochMillis: Long = 0,
    val createdAtEpochMillis: Long = System.currentTimeMillis(),
)

@Dao
interface ChatAttachmentUploadJournalDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(entry: ChatAttachmentUploadEntity)

    @Query(
        "SELECT * FROM chat_attachment_upload_journal WHERE ownerId = :ownerId " +
            "ORDER BY createdAtEpochMillis ASC, attachmentId ASC",
    )
    suspend fun pendingForOwner(ownerId: String): List<ChatAttachmentUploadEntity>

    @Query(
        "SELECT * FROM chat_attachment_upload_journal " +
            "WHERE ownerId = :ownerId AND attachmentId = :attachmentId LIMIT 1",
    )
    suspend fun find(ownerId: String, attachmentId: String): ChatAttachmentUploadEntity?

    @Query(
        "UPDATE chat_attachment_upload_journal SET processorId = :processorId, " +
            "leaseUntilEpochMillis = :leaseUntilEpochMillis " +
            "WHERE ownerId = :ownerId AND attachmentId = :attachmentId " +
            "AND (processorId IS NULL OR leaseUntilEpochMillis <= :nowEpochMillis)",
    )
    suspend fun claim(
        ownerId: String,
        attachmentId: String,
        processorId: String,
        leaseUntilEpochMillis: Long,
        nowEpochMillis: Long,
    ): Int

    @Query(
        "UPDATE chat_attachment_upload_journal SET uploadState = :uploadState " +
            "WHERE ownerId = :ownerId AND attachmentId = :attachmentId AND processorId = :processorId",
    )
    suspend fun updateState(
        ownerId: String,
        attachmentId: String,
        processorId: String,
        uploadState: String,
    ): Int

    @Query(
        "UPDATE chat_attachment_upload_journal SET processorId = NULL, leaseUntilEpochMillis = 0 " +
            "WHERE ownerId = :ownerId AND attachmentId = :attachmentId AND processorId = :processorId",
    )
    suspend fun release(ownerId: String, attachmentId: String, processorId: String)

    @Query(
        "DELETE FROM chat_attachment_upload_journal WHERE ownerId = :ownerId " +
            "AND attachmentId = :attachmentId AND processorId = :processorId",
    )
    suspend fun delete(ownerId: String, attachmentId: String, processorId: String)

    @Query("SELECT COUNT(*) FROM chat_attachment_upload_journal WHERE ownerId = :ownerId")
    suspend fun countForOwner(ownerId: String): Int

    @Query("DELETE FROM chat_attachment_upload_journal WHERE ownerId = :ownerId")
    suspend fun clearAll(ownerId: String)
}

internal fun enqueueChatAttachmentRecovery(context: Context, ownerId: String) {
    if (ownerId.isBlank()) return
    val request = OneTimeWorkRequestBuilder<ChatAttachmentUploadWorker>()
        .setInputData(workDataOf(ChatAttachmentUploadWorker.OWNER_ID to ownerId))
        .setConstraints(
            Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build(),
        )
        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, CHAT_ATTACHMENT_RECOVERY_BACKOFF_SECONDS, TimeUnit.SECONDS)
        .addTag("lifelink-account-$ownerId")
        .build()
    WorkManager.getInstance(context).enqueueUniqueWork(
        "lifelink-chat-attachment-recovery-$ownerId",
        ExistingWorkPolicy.APPEND_OR_REPLACE,
        request,
    )
}

class ChatAttachmentUploadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): WorkResult {
        val application = applicationContext as? LifeLinkApplication ?: return WorkResult.failure()
        val ownerId = inputData.getString(OWNER_ID)?.takeIf { it.isNotBlank() } ?: return WorkResult.failure()
        if (application.authRepository.session.value?.userId != ownerId) return WorkResult.failure()
        val recovery = application.accountContainer(ownerId).chatAttachmentRepository.recoverPendingUploads()
        return if (recovery.isSuccess) WorkResult.success() else WorkResult.retry()
    }

    companion object {
        const val OWNER_ID = "owner_id"
    }
}
