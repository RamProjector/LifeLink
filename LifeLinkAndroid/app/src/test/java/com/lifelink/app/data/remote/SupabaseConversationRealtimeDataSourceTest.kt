package com.lifelink.app.data.remote

import com.lifelink.app.core.auth.AuthSession
import com.lifelink.app.domain.ConversationRealtimeEvent
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class SupabaseConversationRealtimeDataSourceTest {
    @Test
    fun sameAccountSessionReplacementInvalidatesOldRealtimeSubscription() {
        val initial = AuthSession(
            accessToken = "access-1",
            refreshToken = "refresh-1",
            userId = "user-1",
            email = "user@example.test",
            sessionIdentity = "session-1",
        )

        assertTrue(isConversationSessionCurrent("user-1", "session-1", initial))
        assertTrue(isConversationSessionCurrent("user-1", "session-1", initial.copy(accessToken = "access-2")))
        assertFalse(isConversationSessionCurrent("user-1", "session-1", initial.copy(sessionIdentity = "session-2")))
        assertFalse(isConversationSessionCurrent("user-2", "session-1", initial))
        assertFalse(isConversationSessionCurrent("user-1", "session-1", null))
    }

    @Test
    fun messageCreatedEventIsScopedToTheSubscribedConversation() {
        val payload = buildJsonObject {
            put("conversation_id", "conversation-1")
            put("message_id", "message-1")
            put("body", "must not be part of the realtime event")
        }

        assertEquals(
            ConversationRealtimeEvent.MessageCreated,
            parseConversationRealtimeEvent(
                event = "message_created",
                payload = payload,
                conversationId = "conversation-1",
                ownerId = "user-1",
            ),
        )
        assertNull(
            parseConversationRealtimeEvent(
                event = "message_created",
                payload = payload,
                conversationId = "conversation-2",
                ownerId = "user-1",
            ),
        )
    }

    @Test
    fun readStateEventsIgnoreTheCurrentUsersOwnReadCursor() {
        val ownRead = buildJsonObject {
            put("conversation_id", "conversation-1")
            put("user_id", "user-1")
        }
        val otherRead = buildJsonObject {
            put("conversation_id", "conversation-1")
            put("user_id", "user-2")
        }

        assertNull(
            parseConversationRealtimeEvent(
                "read_state_changed",
                ownRead,
                conversationId = "conversation-1",
                ownerId = "user-1",
            ),
        )
        assertEquals(
            ConversationRealtimeEvent.ReadStateChanged,
            parseConversationRealtimeEvent(
                "read_state_changed",
                otherRead,
                conversationId = "conversation-1",
                ownerId = "user-1",
            ),
        )
    }

    @Test
    fun typingEventsIgnoreSelfAndExpiredLeases() {
        val now = Instant.parse("2026-12-11T10:00:00Z")
        val ownTyping = buildJsonObject {
            put("conversation_id", "conversation-1")
            put("user_id", "user-1")
            put("is_typing", true)
            put("expires_at", "2026-12-11T10:00:10Z")
        }
        val activeOtherTyping = buildJsonObject {
            put("conversation_id", "conversation-1")
            put("user_id", "user-2")
            put("is_typing", true)
            put("expires_at", "2026-12-11T10:00:10Z")
        }
        val expiredOtherTyping = buildJsonObject {
            put("conversation_id", "conversation-1")
            put("user_id", "user-2")
            put("is_typing", true)
            put("expires_at", "2026-12-11T09:59:59Z")
        }

        assertNull(
            parseConversationRealtimeEvent(
                "typing_changed",
                ownTyping,
                conversationId = "conversation-1",
                ownerId = "user-1",
                now = now,
            ),
        )
        assertEquals(
            ConversationRealtimeEvent.TypingChanged(isTyping = true),
            parseConversationRealtimeEvent(
                "typing_changed",
                activeOtherTyping,
                conversationId = "conversation-1",
                ownerId = "user-1",
                now = now,
            ),
        )
        assertEquals(
            ConversationRealtimeEvent.TypingChanged(isTyping = false),
            parseConversationRealtimeEvent(
                "typing_changed",
                expiredOtherTyping,
                conversationId = "conversation-1",
                ownerId = "user-1",
                now = now,
            ),
        )
    }

    @Test
    fun accessRevocationIsScopedToTheCurrentConversation() {
        val payload = buildJsonObject {
            put("conversation_id", "conversation-1")
        }

        assertEquals(
            ConversationRealtimeEvent.AccessRevoked,
            parseConversationRealtimeEvent(
                "conversation_access_revoked",
                payload,
                conversationId = "conversation-1",
                ownerId = "user-1",
            ),
        )
        assertNull(
            parseConversationRealtimeEvent(
                "conversation_access_revoked",
                payload,
                conversationId = "conversation-2",
                ownerId = "user-1",
            ),
        )
    }
}
