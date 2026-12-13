package com.lifelink.app.core.notifications

import com.lifelink.app.domain.UpdateType

private data class ActiveConversation(
    val ownerId: String,
    val conversationId: String,
)

/**
 * Tracks the conversation currently resumed on screen so an FCM copy of a
 * Realtime-delivered message does not play a second system notification sound.
 */
internal object ForegroundConversationTracker {
    private var activeConversation: ActiveConversation? = null

    @Synchronized
    fun activate(ownerId: String, conversationId: String) {
        if (ownerId.isBlank() || conversationId.isBlank()) return
        activeConversation = ActiveConversation(ownerId, conversationId)
    }

    @Synchronized
    fun deactivate(ownerId: String, conversationId: String) {
        if (activeConversation == ActiveConversation(ownerId, conversationId)) {
            activeConversation = null
        }
    }

    @Synchronized
    fun isViewing(ownerId: String, conversationId: String): Boolean =
        ownerId.isNotBlank() &&
            conversationId.isNotBlank() &&
            activeConversation == ActiveConversation(ownerId, conversationId)

    @Synchronized
    fun isViewingAnyConversation(ownerId: String): Boolean =
        ownerId.isNotBlank() && activeConversation?.ownerId == ownerId
}

internal fun shouldSuppressForegroundChatNotification(
    ownerId: String,
    updateType: UpdateType,
    conversationId: String?,
): Boolean =
    updateType == UpdateType.MESSAGE &&
        conversationId?.let { ForegroundConversationTracker.isViewing(ownerId, it) } == true

/**
 * Replayed inbox rows do not retain a conversation ID. Suppress chat alerts
 * while any conversation for this account is visible rather than replaying
 * a sound into an already-open chat.
 */
internal fun shouldSuppressForegroundChatReplay(
    ownerId: String,
    updateType: UpdateType,
): Boolean =
    updateType == UpdateType.MESSAGE && ForegroundConversationTracker.isViewingAnyConversation(ownerId)
