package com.lifelink.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lifelink.app.data.local.ChatAttachmentUploadEntity
import com.lifelink.app.data.local.ChatAttachmentUploadState
import com.lifelink.app.data.local.LifeLinkDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = android.app.Application::class)
class ChatAttachmentUploadJournalTest {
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
    fun journalIsAccountScopedAndProcessorLeasePreventsConcurrentRecovery() = runBlocking {
        val dao = database.chatAttachmentUploadJournalDao()
        dao.insert(entry(owner = "alice", attachmentId = "attachment-a"))
        dao.insert(entry(owner = "bob", attachmentId = "attachment-b"))

        assertEquals(1, dao.claim("alice", "attachment-a", "processor-one", 1_000, 100))
        assertEquals(0, dao.claim("alice", "attachment-a", "processor-two", 2_000, 500))
        assertEquals(0, dao.claim("bob", "attachment-a", "processor-two", 2_000, 500))

        assertEquals(
            1,
            dao.updateState(
                "alice",
                "attachment-a",
                "processor-one",
                ChatAttachmentUploadState.UPLOADED,
            ),
        )
        dao.release("alice", "attachment-a", "processor-one")
        assertEquals(1, dao.claim("alice", "attachment-a", "processor-two", 2_000, 500))

        assertEquals(ChatAttachmentUploadState.UPLOADED, dao.find("alice", "attachment-a")?.uploadState)
        assertNotNull(dao.find("bob", "attachment-b"))
        assertEquals(1, dao.countForOwner("alice"))
        assertEquals(1, dao.countForOwner("bob"))
    }

    @Test
    fun expiredProcessorLeaseCanBeReclaimedAfterProcessDeath() = runBlocking {
        val dao = database.chatAttachmentUploadJournalDao()
        dao.insert(entry(owner = "alice", attachmentId = "attachment-a"))

        assertEquals(1, dao.claim("alice", "attachment-a", "old-process", 1_000, 100))
        assertEquals(1, dao.claim("alice", "attachment-a", "new-process", 2_000, 1_001))
        assertEquals(
            0,
            dao.updateState(
                "alice",
                "attachment-a",
                "old-process",
                ChatAttachmentUploadState.UPLOADED,
            ),
        )
        dao.release("alice", "attachment-a", "old-process")
        assertNull(dao.find("bob", "attachment-a"))
        assertEquals("new-process", dao.find("alice", "attachment-a")?.processorId)
    }

    @Test
    fun clearingAnAccountRemovesOnlyItsStagedUploadRecords() = runBlocking {
        val dao = database.chatAttachmentUploadJournalDao()
        dao.insert(entry(owner = "alice", attachmentId = "attachment-a"))
        dao.insert(entry(owner = "bob", attachmentId = "attachment-b"))

        dao.clearAll("alice")

        assertEquals(0, dao.countForOwner("alice"))
        assertTrue(dao.pendingForOwner("alice").isEmpty())
        assertNotNull(dao.find("bob", "attachment-b"))
    }

    private fun entry(owner: String, attachmentId: String) = ChatAttachmentUploadEntity(
        ownerId = owner,
        attachmentId = attachmentId,
        conversationId = "conversation-$owner",
        storagePath = "conversation-$owner/$owner/$attachmentId.jpg",
        fileName = "image.jpg",
        mimeType = "image/jpeg",
        sizeBytes = 1_024,
        sha256 = "a".repeat(64),
        stagedFilePath = "/private/$owner/$attachmentId.jpg",
    )
}
