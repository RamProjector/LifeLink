package com.lifelink.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lifelink.app.data.local.ChatOutboxEntity
import com.lifelink.app.data.local.ChatOutboxStatus
import com.lifelink.app.data.local.LifeLinkDatabase
import com.lifelink.app.data.local.isPermanentChatSendFailure
import com.lifelink.app.data.local.matchesQueuedChatAcknowledgement
import com.lifelink.app.data.local.toChatAttachment
import com.lifelink.app.data.repository.ChatSendHttpException
import com.lifelink.app.domain.ChatAttachment
import com.lifelink.app.domain.ChatMessage
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = android.app.Application::class)
class ChatOutboxDaoTest {
    private lateinit var database: LifeLinkDatabase

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            LifeLinkDatabase::class.java,
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun messages_are_account_scoped_and_processed_in_creation_order() = runBlocking {
        val dao = database.chatOutboxDao()
        dao.insert(message(owner = "alice", id = "later", createdAt = 20))
        dao.insert(message(owner = "alice", id = "earlier", createdAt = 10))
        dao.insert(message(owner = "bob", id = "other-account", createdAt = 1))

        assertEquals("earlier", dao.nextQueued("alice")?.localId)
        assertEquals("other-account", dao.nextQueued("bob")?.localId)
        assertEquals(2, dao.countForOwner("alice"))
        assertEquals(1, dao.countForOwner("bob"))
    }

    @Test
    fun account_resume_detects_only_queued_or_interrupted_messages() = runBlocking {
        val dao = database.chatOutboxDao()
        dao.insert(message(owner = "alice", id = "queued"))
        dao.insert(message(owner = "alice", id = "sending").copy(status = ChatOutboxStatus.SENDING))
        dao.insert(message(owner = "alice", id = "failed").copy(status = ChatOutboxStatus.FAILED))
        dao.insert(message(owner = "bob", id = "other-account"))

        assertTrue(dao.hasPendingForOwner("alice"))
        assertTrue(dao.hasPendingForOwner("bob"))
        dao.clearAll("alice")
        assertFalse(dao.hasPendingForOwner("alice"))
    }

    @Test
    fun attachment_idempotency_key_lookup_is_account_scoped() = runBlocking {
        val dao = database.chatOutboxDao()
        val key = "aaaaaaaaaaaa4aaa8aaaaaaaaaaaaaaa"
        val attachmentMessage = message(owner = "alice", id = "attachment-row").copy(
            idempotencyKey = key,
            attachmentId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
            attachmentStoragePath = "conversation-1/alice/aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa.jpg",
            attachmentFileName = "image.jpg",
            attachmentMimeType = "image/jpeg",
            attachmentSizeBytes = 1_024,
            attachmentSha256 = "a".repeat(64),
        )
        dao.insert(attachmentMessage)

        assertEquals(attachmentMessage, dao.findByIdempotencyKey("alice", key))
        assertEquals(null, dao.findByIdempotencyKey("bob", key))
    }

    @Test
    fun queued_message_is_retained_until_acknowledged_and_confirmed_in_history() = runBlocking {
        val dao = database.chatOutboxDao()
        dao.insert(message(owner = "alice", id = "local-1"))
        dao.markSending("alice", "local-1")
        dao.markAcknowledged("alice", "local-1", "server-1", "2026-12-11T00:00:00Z")

        val acknowledged = dao.observeConversation("alice", "conversation-1").first().single()
        assertEquals(ChatOutboxStatus.ACKNOWLEDGED, acknowledged.status)
        assertEquals("server-1", acknowledged.serverMessageId)
        assertEquals(1, dao.countForOwner("alice"))

        // A different account or server message must never clear this local delivery record.
        dao.deleteAfterServerConfirmation("bob", "local-1", "server-1")
        dao.deleteAfterServerConfirmation("alice", "local-1", "different-server-message")
        assertEquals(1, dao.countForOwner("alice"))

        dao.deleteAfterServerConfirmation("alice", "local-1", "server-1")
        assertEquals(0, dao.countForOwner("alice"))
    }

    @Test
    fun interrupted_sends_recover_and_failed_messages_keep_their_idempotency_key() = runBlocking {
        val dao = database.chatOutboxDao()
        val original = message(owner = "alice", id = "local-1")
        dao.insert(original)
        dao.markSending("alice", "local-1")
        dao.recoverInterrupted("alice")
        assertEquals(ChatOutboxStatus.QUEUED, dao.nextQueued("alice")?.status)

        dao.markFailed("alice", "local-1", "Forbidden")
        assertEquals(1, dao.retryFailed("alice", "local-1"))
        val retried = dao.nextQueued("alice")
        assertEquals(original.idempotencyKey, retried?.idempotencyKey)
        assertEquals(ChatOutboxStatus.QUEUED, retried?.status)
    }

    @Test
    fun attachment_metadata_survives_local_outbox_persistence_for_safe_retry() = runBlocking {
        val attachment = ChatAttachment(
            attachmentId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
            conversationId = "conversation-1",
            uploaderId = "alice",
            storagePath = "conversation-1/alice/aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa.jpg",
            fileName = "donor-photo.jpg",
            mimeType = "image/jpeg",
            sizeBytes = 2048,
            sha256 = "c".repeat(64),
        )
        val entity = message(owner = "alice", id = "image-message").copy(
            body = "Image attachment",
            attachmentId = attachment.attachmentId,
            attachmentStoragePath = attachment.storagePath,
            attachmentFileName = attachment.fileName,
            attachmentMimeType = attachment.mimeType,
            attachmentSizeBytes = attachment.sizeBytes,
            attachmentSha256 = attachment.sha256,
        )
        database.chatOutboxDao().insert(entity)

        val persisted = database.chatOutboxDao()
            .observeConversation("alice", "conversation-1").first().single()

        assertEquals(attachment, persisted.toChatAttachment())
        assertEquals(entity.idempotencyKey, persisted.idempotencyKey)
    }

    @Test
    fun server_acknowledgement_must_match_owner_conversation_and_rejects_unexpected_attachment() {
        val queued = message(owner = "alice", id = "local-1")
        val valid = ChatMessage(
            messageId = "server-1",
            conversationId = queued.conversationId,
            senderId = "alice",
            body = queued.body,
            createdAt = "2026-12-12T00:00:00Z",
        )

        assertTrue(matchesQueuedChatAcknowledgement(queued, "alice", valid))
        assertFalse(matchesQueuedChatAcknowledgement(queued, "alice", valid.copy(senderId = "bob")))
        assertFalse(matchesQueuedChatAcknowledgement(queued, "alice", valid.copy(body = "Different message")))
        assertFalse(matchesQueuedChatAcknowledgement(queued, "alice", valid.copy(conversationId = "other-conversation")))
        assertFalse(matchesQueuedChatAcknowledgement(queued, "bob", valid))

        val unexpectedAttachment = ChatAttachment(
            attachmentId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
            conversationId = queued.conversationId,
            uploaderId = "alice",
            storagePath = "conversation-1/alice/image.jpg",
            fileName = "image.jpg",
            mimeType = "image/jpeg",
            sizeBytes = 128,
            sha256 = "a".repeat(64),
        )
        assertFalse(
            matchesQueuedChatAcknowledgement(
                queued,
                "alice",
                valid.copy(attachment = unexpectedAttachment),
            ),
        )
    }

    @Test
    fun attachment_acknowledgement_rejects_path_and_filename_changes() {
        val fixture = attachmentAcknowledgementFixture()
        assertTrue(matchesQueuedChatAcknowledgement(fixture.queued, "alice", fixture.message))
        assertFalse(
            matchesQueuedChatAcknowledgement(
                fixture.queued,
                "alice",
                fixture.message.copy(
                    attachment = fixture.attachment.copy(storagePath = "conversation-1/alice/tampered.jpg"),
                ),
            ),
        )
        assertFalse(
            matchesQueuedChatAcknowledgement(
                fixture.queued,
                "alice",
                fixture.message.copy(attachment = fixture.attachment.copy(fileName = "different.jpg")),
            ),
        )
    }

    @Test
    fun attachment_acknowledgement_rejects_type_size_digest_and_incomplete_metadata() {
        val fixture = attachmentAcknowledgementFixture()
        assertFalse(
            matchesQueuedChatAcknowledgement(
                fixture.queued,
                "alice",
                fixture.message.copy(attachment = fixture.attachment.copy(mimeType = "image/png")),
            ),
        )
        assertFalse(
            matchesQueuedChatAcknowledgement(
                fixture.queued,
                "alice",
                fixture.message.copy(
                    attachment = fixture.attachment.copy(sizeBytes = fixture.attachment.sizeBytes + 1),
                ),
            ),
        )
        assertFalse(
            matchesQueuedChatAcknowledgement(
                fixture.queued,
                "alice",
                fixture.message.copy(attachment = fixture.attachment.copy(sha256 = "c".repeat(64))),
            ),
        )
        assertFalse(
            matchesQueuedChatAcknowledgement(
                fixture.queued.copy(attachmentSha256 = null),
                "alice",
                fixture.message,
            ),
        )
    }

    @Test
    fun retry_policy_retries_transient_server_errors_but_stops_on_permanent_rejections() {
        assertTrue(isPermanentChatSendFailure(ChatSendHttpException(403)))
        assertTrue(isPermanentChatSendFailure(ChatSendHttpException(422)))
        assertFalse(isPermanentChatSendFailure(ChatSendHttpException(429)))
        assertFalse(isPermanentChatSendFailure(ChatSendHttpException(503)))
        assertFalse(isPermanentChatSendFailure(IllegalStateException("network unavailable")))
    }

    @Test
    fun incomplete_attachment_metadata_is_never_reconstructed_for_display_or_retry() {
        val complete = message(owner = "alice", id = "image-message").copy(
            attachmentId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
            attachmentStoragePath = "conversation-1/alice/aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa.jpg",
            attachmentFileName = "donor-photo.jpg",
            attachmentMimeType = "image/jpeg",
            attachmentSizeBytes = 2048,
            attachmentSha256 = "c".repeat(64),
        )

        assertTrue(complete.toChatAttachment() != null)
        assertEquals(null, complete.copy(attachmentId = null).toChatAttachment())
        assertEquals(null, complete.copy(attachmentStoragePath = null).toChatAttachment())
        assertEquals(null, complete.copy(attachmentFileName = null).toChatAttachment())
        assertEquals(null, complete.copy(attachmentMimeType = null).toChatAttachment())
        assertEquals(null, complete.copy(attachmentSizeBytes = null).toChatAttachment())
        assertEquals(null, complete.copy(attachmentSha256 = null).toChatAttachment())
    }

    private data class AttachmentAcknowledgementFixture(
        val queued: ChatOutboxEntity,
        val attachment: ChatAttachment,
        val message: ChatMessage,
    )

    private fun attachmentAcknowledgementFixture(): AttachmentAcknowledgementFixture {
        val queued = message(owner = "alice", id = "image-message")
        val attachment = ChatAttachment(
            attachmentId = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
            conversationId = queued.conversationId,
            uploaderId = "alice",
            storagePath = "conversation-1/alice/other.jpg",
            fileName = "other.jpg",
            mimeType = "image/jpeg",
            sizeBytes = 128,
            sha256 = "b".repeat(64),
        )
        val attachmentQueued = queued.copy(
            attachmentId = attachment.attachmentId,
            attachmentStoragePath = attachment.storagePath,
            attachmentFileName = attachment.fileName,
            attachmentMimeType = attachment.mimeType,
            attachmentSizeBytes = attachment.sizeBytes,
            attachmentSha256 = attachment.sha256,
        )
        val sent = ChatMessage(
            messageId = "server-image-1",
            conversationId = queued.conversationId,
            senderId = "alice",
            body = queued.body,
            createdAt = "2026-12-12T00:00:00Z",
            attachment = attachment,
        )
        return AttachmentAcknowledgementFixture(attachmentQueued, attachment, sent)
    }

    @Test
    fun pendingAttachmentCleanupIncludesOnlyUnacknowledgedAttachmentsForTheOwner() = runBlocking {
        val dao = database.chatOutboxDao()
        fun attachmentMessage(owner: String, id: String, status: String) = message(owner, id).copy(
            status = status,
            attachmentId = id,
            attachmentStoragePath = "conversation-1/$owner/$id.jpg",
            attachmentFileName = "image.jpg",
            attachmentMimeType = "image/jpeg",
            attachmentSizeBytes = 128,
            attachmentSha256 = "a".repeat(64),
        )
        dao.insert(attachmentMessage("alice", "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", ChatOutboxStatus.QUEUED))
        dao.insert(attachmentMessage("alice", "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb", ChatOutboxStatus.SENDING))
        dao.insert(attachmentMessage("alice", "cccccccc-cccc-4ccc-8ccc-cccccccccccc", ChatOutboxStatus.FAILED))
        dao.insert(attachmentMessage("alice", "dddddddd-dddd-4ddd-8ddd-dddddddddddd", ChatOutboxStatus.ACKNOWLEDGED))
        dao.insert(attachmentMessage("bob", "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee", ChatOutboxStatus.QUEUED))

        val pending = dao.pendingAttachmentsForOwner("alice")

        assertEquals(
            setOf(
                "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
                "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
                "cccccccc-cccc-4ccc-8ccc-cccccccccccc",
            ),
            pending.mapNotNull { it.attachmentId }.toSet(),
        )
    }

    private fun message(owner: String, id: String, createdAt: Long = 1) = ChatOutboxEntity(
        ownerId = owner,
        localId = id,
        conversationId = "conversation-1",
        body = "A message",
        idempotencyKey = id.padEnd(32, 'a').take(32),
        createdAtEpochMillis = createdAt,
    )
}
