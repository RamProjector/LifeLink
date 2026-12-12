package com.lifelink.app.core.notifications

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ForegroundConversationTrackerTest {
    @Test
    fun only_the_visible_conversation_for_the_current_account_is_suppressed() {
        ForegroundConversationTracker.activate("tracker-test-user-1", "tracker-test-conversation-1")

        assertTrue(ForegroundConversationTracker.isViewing("tracker-test-user-1", "tracker-test-conversation-1"))
        assertFalse(ForegroundConversationTracker.isViewing("tracker-test-user-1", "tracker-test-conversation-2"))
        assertFalse(ForegroundConversationTracker.isViewing("tracker-test-user-2", "tracker-test-conversation-1"))
        assertFalse(ForegroundConversationTracker.isViewing("tracker-test-user-1", ""))

        ForegroundConversationTracker.deactivate("tracker-test-user-1", "tracker-test-conversation-1")
    }

    @Test
    fun clearing_a_stale_screen_does_not_clear_a_newer_conversation() {
        ForegroundConversationTracker.activate("tracker-test-user-1", "tracker-test-conversation-1")
        ForegroundConversationTracker.activate("tracker-test-user-1", "tracker-test-conversation-2")

        ForegroundConversationTracker.deactivate("tracker-test-user-1", "tracker-test-conversation-1")

        assertTrue(ForegroundConversationTracker.isViewing("tracker-test-user-1", "tracker-test-conversation-2"))
        ForegroundConversationTracker.deactivate("tracker-test-user-1", "tracker-test-conversation-2")
    }
}
