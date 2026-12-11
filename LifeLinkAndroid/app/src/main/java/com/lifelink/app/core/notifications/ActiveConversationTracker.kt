package com.lifelink.app.core.notifications

internal class ActiveConversationTracker {
    private var activeOwnerId: String? = null
    private var activeConversationId: String? = null

    @Synchronized
    fun set(ownerId: String, conversationId: String) {
        if (ownerId.isBlank() || conversationId.isBlank()) return
        activeOwnerId = ownerId
        activeConversationId = conversationId
    }

    @Synchronized
    fun clear(ownerId: String, conversationId: String) {
        if (activeOwnerId == ownerId && activeConversationId == conversationId) {
            clearAll()
        }
    }

    @Synchronized
    fun clearAll() {
        activeOwnerId = null
        activeConversationId = null
    }

    @Synchronized
    fun isVisible(ownerId: String, conversationId: String?): Boolean =
        !conversationId.isNullOrBlank() &&
            activeOwnerId == ownerId &&
            activeConversationId == conversationId
}
