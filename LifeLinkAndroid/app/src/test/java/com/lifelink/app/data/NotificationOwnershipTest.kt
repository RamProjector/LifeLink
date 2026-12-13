package com.lifelink.app.data

import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lifelink.app.core.notifications.LifeLinkNotifications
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
