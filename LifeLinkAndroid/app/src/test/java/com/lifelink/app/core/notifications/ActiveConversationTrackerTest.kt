package com.lifelink.app.core.notifications

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ActiveConversationTrackerTest {
    @Test
    fun only_the_visible_conversation_for_the_current_account_is_suppressed() {
        val tracker = ActiveConversationTracker()
        tracker.set("user-1", "conversation-1")

        assertTrue(tracker.isVisible("user-1", "conversation-1"))
        assertFalse(tracker.isVisible("user-1", "conversation-2"))
        assertFalse(tracker.isVisible("user-2", "conversation-1"))
        assertFalse(tracker.isVisible("user-1", null))
    }

    @Test
    fun clearing_a_stale_screen_does_not_clear_a_newer_conversation() {
        val tracker = ActiveConversationTracker()
        tracker.set("user-1", "conversation-1")
        tracker.set("user-1", "conversation-2")

        tracker.clear("user-1", "conversation-1")

        assertTrue(tracker.isVisible("user-1", "conversation-2"))
    }

    @Test
    fun logout_clears_the_active_conversation() {
        val tracker = ActiveConversationTracker()
        tracker.set("user-1", "conversation-1")

        tracker.clearAll()

        assertFalse(tracker.isVisible("user-1", "conversation-1"))
    }
}
