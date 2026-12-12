package com.lifelink.app.data.realtime

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatRealtimeClientTest {
    @Test
    fun reconnectDelayUsesBoundedExponentialBackoff() {
        assertEquals(2_000L, chatRealtimeRetryDelayMillis(0))
        assertEquals(4_000L, chatRealtimeRetryDelayMillis(1))
        assertEquals(8_000L, chatRealtimeRetryDelayMillis(2))
        assertEquals(16_000L, chatRealtimeRetryDelayMillis(3))
        assertEquals(30_000L, chatRealtimeRetryDelayMillis(4))
        assertEquals(30_000L, chatRealtimeRetryDelayMillis(20))
        assertEquals(2_000L, chatRealtimeRetryDelayMillis(-1))
    }

    @Test
    fun conversationChannelTopicIsScopedAndRejectsBlankIds() {
        assertEquals("conversation:conversation-123", conversationRealtimeTopic("conversation-123"))
        assertTrue(runCatching { conversationRealtimeTopic(" ") }.isFailure)
    }

    @Test
    fun messageBroadcastRequiresTheActiveConversationAndANonBlankMessageId() {
        val matching = buildJsonObject {
            put("conversation_id", "conversation-123")
            put("message_id", "message-456")
        }
        assertTrue(matchesConversationMessageBroadcast("conversation-123", matching))
        assertFalse(matchesConversationMessageBroadcast("conversation-999", matching))

        val blankMessage = buildJsonObject {
            put("conversation_id", "conversation-123")
            put("message_id", " ")
        }
        assertFalse(matchesConversationMessageBroadcast("conversation-123", blankMessage))

        val missingMessage = buildJsonObject {
            put("conversation_id", "conversation-123")
        }
        assertFalse(matchesConversationMessageBroadcast("conversation-123", missingMessage))
    }

    @Test
    fun messageBroadcastDoesNotNeedOrTrustMessageBodyFields() {
        val hint = buildJsonObject {
            put("conversation_id", "conversation-123")
            put("message_id", "message-456")
            put("body", "untrusted content is never rendered from realtime")
            put("attachment_storage_path", "should-not-be-published")
        }

        assertTrue(matchesConversationMessageBroadcast("conversation-123", hint))
    }
}
