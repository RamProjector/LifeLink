package com.lifelink.app.core.notifications

import com.lifelink.app.domain.UpdateType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationPrivacyTest {
    @Test
    fun duplicate_delivery_never_posts_an_already_handled_notification() {
        assertEquals(
            NotificationDeliveryDecision.ALREADY_HANDLED,
            notificationDeliveryDecision(
                alreadyPosted = true,
                notificationsAllowed = true,
                suppressForForeground = false,
            ),
        )
    }

    @Test
    fun denied_notification_permission_keeps_the_alert_pending_for_replay() {
        assertEquals(
            NotificationDeliveryDecision.KEEP_PENDING,
            notificationDeliveryDecision(
                alreadyPosted = false,
                notificationsAllowed = false,
                suppressForForeground = false,
            ),
        )
    }

    @Test
    fun foreground_chat_suppression_marks_the_event_handled_without_posting() {
        assertEquals(
            NotificationDeliveryDecision.MARK_HANDLED,
            notificationDeliveryDecision(
                alreadyPosted = false,
                notificationsAllowed = true,
                suppressForForeground = true,
            ),
        )
    }

    @Test
    fun eligible_unhandled_event_is_posted() {
        assertEquals(
            NotificationDeliveryDecision.POST,
            notificationDeliveryDecision(
                alreadyPosted = false,
                notificationsAllowed = true,
                suppressForForeground = false,
            ),
        )
    }

    @Test
    fun notificationAccountTagsAreStableAndDoNotExposeAccountIdentifiers() {
        val ownerId = "private-auth-user-id"
        val tag = LifeLinkNotifications.notificationAccountTag(ownerId)

        assertEquals(tag, LifeLinkNotifications.notificationAccountTag(ownerId))
        assertNotEquals(ownerId, tag)
        assertTrue(tag.startsWith("lifelink-account-"))
        assertTrue(tag.removePrefix("lifelink-account-").matches(Regex("[0-9a-f]{64}")))
        assertNotEquals(tag, LifeLinkNotifications.notificationAccountTag("another-private-auth-user-id"))
    }

    @Test
    fun notificationTagsAreUniquePerEventAndRemainScopedToTheirAccount() {
        val ownerId = "private-auth-user-id"
        val first = LifeLinkNotifications.notificationEventTag(ownerId, "event-one")
        val second = LifeLinkNotifications.notificationEventTag(ownerId, "event-two")
        val otherAccount = LifeLinkNotifications.notificationEventTag("another-account", "event-one")

        assertNotEquals(first, second)
        assertNotEquals(first, otherAccount)
        assertTrue(first.startsWith("${LifeLinkNotifications.notificationAccountTag(ownerId)}-"))
        assertEquals(first, LifeLinkNotifications.notificationEventTag(ownerId, "event-one"))
        assertTrue(LifeLinkNotifications.belongsToNotificationAccount(LifeLinkNotifications.notificationAccountTag(ownerId), ownerId))
        assertTrue(LifeLinkNotifications.belongsToNotificationAccount(first, ownerId))
        assertFalse(LifeLinkNotifications.belongsToNotificationAccount(first, "another-account"))
        assertFalse(LifeLinkNotifications.belongsToNotificationAccount(null, ownerId))
    }

    @Test
    fun only_the_visible_account_conversation_suppresses_chat_alerts() {
        val ownerId = "active-account"
        val conversationId = "active-conversation"
        ForegroundConversationTracker.activate(ownerId, conversationId)
        try {
            assertTrue(ForegroundConversationTracker.isViewing(ownerId, conversationId))
            assertTrue(
                shouldSuppressForegroundChatNotification(
                    ownerId,
                    UpdateType.MESSAGE,
                    conversationId,
                ),
            )
            assertFalse(
                shouldSuppressForegroundChatNotification(
                    ownerId,
                    UpdateType.MESSAGE,
                    "another-conversation",
                ),
            )
            assertFalse(
                shouldSuppressForegroundChatNotification(
                    "another-account",
                    UpdateType.MESSAGE,
                    conversationId,
                ),
            )
            assertFalse(
                shouldSuppressForegroundChatNotification(
                    ownerId,
                    UpdateType.REQUEST_STATUS,
                    conversationId,
                ),
            )
        } finally {
            ForegroundConversationTracker.deactivate(ownerId, conversationId)
        }
    }

    @Test
    fun replayed_chat_alerts_are_suppressed_while_any_chat_for_the_account_is_visible() {
        val ownerId = "active-account"
        ForegroundConversationTracker.activate(ownerId, "visible-conversation")
        try {
            assertTrue(shouldSuppressForegroundChatReplay(ownerId, UpdateType.MESSAGE))
            assertFalse(shouldSuppressForegroundChatReplay("another-account", UpdateType.MESSAGE))
            assertFalse(shouldSuppressForegroundChatReplay(ownerId, UpdateType.REQUEST_STATUS))
        } finally {
            ForegroundConversationTracker.deactivate(ownerId, "visible-conversation")
        }
    }

    @Test
    fun disposing_an_old_conversation_cannot_clear_a_newer_active_conversation() {
        val ownerId = "active-account"
        val previous = "previous-conversation"
        val current = "current-conversation"
        ForegroundConversationTracker.activate(ownerId, previous)
        ForegroundConversationTracker.activate(ownerId, current)
        try {
            ForegroundConversationTracker.deactivate(ownerId, previous)
            assertTrue(ForegroundConversationTracker.isViewing(ownerId, current))
        } finally {
            ForegroundConversationTracker.deactivate(ownerId, current)
        }
    }

    @Test
    fun chat_messages_use_a_separate_user_controllable_notification_channel() {
        assertEquals(LifeLinkNotifications.CHAT_CHANNEL_ID, LifeLinkNotifications.notificationChannelFor(UpdateType.MESSAGE))
        assertEquals(LifeLinkNotifications.EMERGENCY_CHANNEL_ID, LifeLinkNotifications.notificationChannelFor(UpdateType.REQUEST_STATUS))
        assertEquals(LifeLinkNotifications.EMERGENCY_CHANNEL_ID, LifeLinkNotifications.notificationChannelFor(UpdateType.DONOR_RESPONSE))
        assertNotEquals(LifeLinkNotifications.CHAT_CHANNEL_ID, LifeLinkNotifications.EMERGENCY_CHANNEL_ID)
        assertTrue(LifeLinkNotifications.CHAT_CHANNEL_ID.endsWith("_v2"))
    }

    @Test
    fun privateEventTypesNeverExposePayloadTextInPreviewOrLocalUpdate() {
        val expectedTitles = mapOf(
            UpdateType.MESSAGE to "New LifeLink message",
            UpdateType.CONTACT_SHARE to "Contact details shared",
            UpdateType.LOCATION_SHARE to "Location shared",
            UpdateType.DONOR_RESPONSE to "A donor responded",
            UpdateType.CONTACT_STATUS to "Contact request updated",
        )
        expectedTitles.forEach { (type, expectedTitle) ->
            val (title, body) = privacySafeNotificationContent(type)
            assertEquals(expectedTitle, title)
            assertNotEquals("Sensitive message or contact details", title)
            assertEquals("Open LifeLink to view this update.", body)
        }
    }

    @Test
    fun requestStatusDoesNotTrustServerSuppliedPreviewText() {
        assertEquals(
            "Request status updated" to "Open LifeLink to view this update.",
            privacySafeNotificationContent(UpdateType.REQUEST_STATUS),
        )
    }

    @Test
    fun server_event_id_takes_precedence_over_firebase_message_id() {
        val data = mapOf("event_id" to "message:stable-server-key")
        assertEquals(
            "message:stable-server-key",
            resolveNotificationEventId(data, "firebase-message-id", 123456L),
        )
    }

    @Test
    fun firebase_message_id_is_used_when_server_event_id_is_missing_or_blank() {
        assertEquals(
            "firebase-message-id",
            resolveNotificationEventId(emptyMap(), "firebase-message-id", 123456L),
        )
        assertEquals(
            "firebase-message-id",
            resolveNotificationEventId(mapOf("event_id" to "  "), "firebase-message-id", 123456L),
        )
    }

    @Test
    fun deterministic_fallback_is_used_only_when_both_event_ids_are_missing() {
        val data = mapOf("type" to "message", "conversation_id" to "conversation-1")
        val expected = fallbackNotificationEventId(data, 123456L)
        assertEquals(expected, resolveNotificationEventId(data, null, 123456L))
        assertEquals(expected, resolveNotificationEventId(data, "", 123456L))
        assertEquals(expected, resolveNotificationEventId(data + ("event_id" to ""), " ", 123456L))
    }

    @Test
    fun fallbackEventIdIsStableAndDoesNotDependOnPrivateText() {
        val data = mapOf(
            "type" to "message",
            "request_id" to "request-1",
            "conversation_id" to "conversation-1",
            "title" to "First private title",
            "body" to "First private body",
        )
        val changedPrivateCopy = data + mapOf("title" to "Different title", "body" to "Different body")
        val first = fallbackNotificationEventId(data, 123456L)
        val second = fallbackNotificationEventId(changedPrivateCopy, 123456L)

        assertEquals(first, second)
        assertTrue(first.matches(Regex("[0-9a-f]{64}")))
        assertNotEquals(first, fallbackNotificationEventId(data, 123457L))
    }

    @Test
    fun unknownEventTypesFailClosedInsteadOfShowingUnreviewedPayloadText() {
        val (title, body) = privacySafeNotificationContent(UpdateType.SYSTEM)

        assertEquals("LifeLink update", title)
        assertEquals("Open LifeLink to view this update.", body)
    }
}
