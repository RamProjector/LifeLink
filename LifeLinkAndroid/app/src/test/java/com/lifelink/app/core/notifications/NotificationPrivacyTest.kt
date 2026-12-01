package com.lifelink.app.core.notifications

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
    fun privateEventTypesNeverExposePayloadTextInPreviewOrLocalUpdate() {
        val expectedTitles = mapOf(
            "message" to "New LifeLink message",
            "contact_share" to "Contact details shared",
            "location_share" to "Location shared",
            "donor_response" to "A donor responded",
            "contact_status" to "Contact request updated",
        )
        expectedTitles.forEach { (type, expectedTitle) ->
            val (title, body) = privacySafeNotificationContent(
                type,
                "Private participant name",
                "Sensitive message or contact details",
            )
            assertEquals(expectedTitle, title)
            assertNotEquals("Sensitive message or contact details", title)
            assertEquals("Open LifeLink to view this update.", body)
        }
    }

    @Test
    fun requestStatusDoesNotTrustServerSuppliedPreviewText() {
        assertEquals(
            "Request status updated" to "Open LifeLink to view this update.",
            privacySafeNotificationContent(
                "request_status",
                "Private facility and patient details",
                "Sensitive request description and location",
            ),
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
        val (title, body) = privacySafeNotificationContent(
            "future_private_event",
            "Unreviewed participant detail",
            "Unreviewed sensitive payload",
        )

        assertEquals("LifeLink update", title)
        assertEquals("Open LifeLink to view this update.", body)
    }
}
