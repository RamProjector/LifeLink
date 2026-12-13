package com.lifelink.app.data

import com.lifelink.app.core.notifications.isMessageForSignedInAccount
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationOwnershipTest {
    @Test
    fun only_the_current_signed_in_account_can_receive_a_push() {
        assertTrue(isMessageForSignedInAccount("account-a", "account-a"))
        assertFalse(isMessageForSignedInAccount(null, "account-a"))
        assertFalse(isMessageForSignedInAccount("", "account-a"))
        assertFalse(isMessageForSignedInAccount(" ", "account-a"))
        assertFalse(isMessageForSignedInAccount("account-a", null))
        assertFalse(isMessageForSignedInAccount("account-a", ""))
        assertFalse(isMessageForSignedInAccount("account-b", "account-a"))
    }
}
