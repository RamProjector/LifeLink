package com.lifelink.app.data

import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lifelink.app.core.notifications.LifeLinkNotifications
import com.lifelink.app.core.notifications.notificationIntentUri
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = android.app.Application::class)
class NotificationOwnershipTest {
    @Test
    fun notificationIntentUrisEncodeEventIdsAsSinglePathSegments() {
        val first = notificationIntentUri("event/with?reserved#characters")
        val second = notificationIntentUri("event/with")

        assertEquals(listOf("event/with?reserved#characters"), first.pathSegments.drop(1))
        assertFalse("Distinct event IDs must not collapse to the same PendingIntent URI.", first == second)
        assertEquals("notification", first.authority)
    }

    @Test
    fun notificationEventsAreRejectedWhenLifeLinkAccountContextIsUnavailable() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.cancelAll()

        val accepted = LifeLinkNotifications.processRemoteEvent(
            context = context,
            ownerId = "another-account",
            eventId = "synthetic-event",
            rawType = "request_status",
            requestId = "synthetic-request",
            conversationId = null,
        )

        assertFalse("An event must not be processed without a LifeLink account context.", accepted)
        assertEquals("No notification should be posted.", 0, manager.activeNotifications.size)
    }
}
