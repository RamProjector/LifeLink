package com.lifelink.app.data.repository

import com.lifelink.app.data.local.ChatAttachmentUploadEntity
import java.io.File
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatAttachmentStagingPathTest {
    @Test
    fun stagedFileMustResolveToTheExpectedOwnerAndAttachmentPath() {
        val directory = temporaryDirectory()
        try {
            val attachment = entry(directory)
            val resolved = resolveChatAttachmentStagedFile(directory, "alice", attachment)
            assertEquals(File(directory, "$ATTACHMENT_ID.jpg").canonicalFile, resolved)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun stagedFileRejectsOtherOwnersAndPathsOutsideTheStagingDirectory() {
        val directory = temporaryDirectory()
        try {
            val valid = entry(directory)
            assertInvalid { resolveChatAttachmentStagedFile(directory, "bob", valid) }
            assertInvalid {
                resolveChatAttachmentStagedFile(
                    directory,
                    "alice",
                    valid.copy(stagedFilePath = File(directory.parentFile, "outside.jpg").absolutePath),
                )
            }
            assertInvalid {
                resolveChatAttachmentStagedFile(
                    directory,
                    "alice",
                    valid.copy(storagePath = "conversation-1/bob/$ATTACHMENT_ID.jpg"),
                )
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun entry(directory: File) = ChatAttachmentUploadEntity(
        ownerId = "alice",
        attachmentId = ATTACHMENT_ID,
        conversationId = "conversation-1",
        storagePath = "conversation-1/alice/$ATTACHMENT_ID.jpg",
        fileName = "image.jpg",
        mimeType = "image/jpeg",
        sizeBytes = 1_024,
        sha256 = "a".repeat(64),
        stagedFilePath = File(directory, "$ATTACHMENT_ID.jpg").absolutePath,
    )

    private fun temporaryDirectory(): File =
        File.createTempFile("lifelink-chat-staging", "").apply {
            check(delete() && mkdirs())
        }

    private fun assertInvalid(block: () -> Unit) {
        assertTrue(runCatching(block).exceptionOrNull() is IllegalArgumentException)
    }

    companion object {
        private val ATTACHMENT_ID = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa").toString()
    }
}
