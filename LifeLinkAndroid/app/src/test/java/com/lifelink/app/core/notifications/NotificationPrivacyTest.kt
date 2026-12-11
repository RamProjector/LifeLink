package com.lifelink.app.core.notifications

import com.lifelink.app.domain.UpdateType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationPrivacyTest {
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
