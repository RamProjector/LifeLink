package com.lifelink.app.domain

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/**
 * Domain models for the confirmed LifeLink privacy behavior.
 *
 * The donor map only ever carries an approximate area and a freshness
 * timestamp. Exact coordinates are represented separately by [MatchedDonorLocation]
 * and are only populated when the server confirms a live, matched-requester share.
 */

data class DonorMapArea(
    val areaLabel: String,
    val latitude: Double,
    val longitude: Double,
    val radiusMeters: Int,
    val bloodType: String,
    val availability: String,
    val freshnessAt: String,
    val freshnessAgeMinutes: Int,
    val isStale: Boolean,
)

data class DonorMap(val generatedAt: String, val approximateOnly: Boolean, val areas: List<DonorMapArea>)

data class DonorMapVisibility(
    val mapVisible: Boolean,
    val exactLocationSharingEnabled: Boolean,
    val updatedAt: String? = null,
    val freshnessAt: String? = null,
)

data class MatchedDonorLocation(
    val requestId: String,
    val donorId: String,
    val shared: Boolean,
    val canRequest: Boolean = false,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val precisionMeters: Int? = null,
    val freshnessAt: String? = null,
    val expiresAt: String? = null,
    val reason: String? = null,
)

data class MatchedDonorMapPin(
    val donorId: String,
    val displayName: String,
    val bloodType: String,
    val distanceKm: Double,
    val latitude: Double,
    val longitude: Double,
)

data class Conversation(
    val conversationId: String,
    val requestId: String,
    val donorId: String,
    val requesterId: String,
    val participantName: String = "LifeLink participant",
    val lastMessageAt: String? = null,
    val createdAt: String,
    val lastMessagePreview: String? = null,
    val unreadCount: Int = 0,
)

data class ChatMessage(
    val messageId: String,
    val conversationId: String,
    val senderId: String,
    val body: String,
    val createdAt: String,
    val isSaved: Boolean = false,
    val isReadByRecipient: Boolean = false,
)

data class ContactShare(
    val shareId: String,
    val conversationId: String,
    val sharedBy: String,
    val field: String,
    val value: String,
    val createdAt: String,
)

sealed interface ConversationRealtimeEvent {
    data object MessageCreated : ConversationRealtimeEvent
    data object ReadStateChanged : ConversationRealtimeEvent
    data class TypingChanged(val isTyping: Boolean) : ConversationRealtimeEvent
    data object Reconnected : ConversationRealtimeEvent
    data object AccessRevoked : ConversationRealtimeEvent
}

fun interface ConversationRealtimeSource {
    fun observeConversation(conversationId: String, ownerId: String): Flow<ConversationRealtimeEvent>
}

@Suppress("TooManyFunctions")
interface PrivacyRepository {
    suspend fun donorMap(): Result<DonorMap>

    suspend fun donorMapVisibility(): Result<DonorMapVisibility?>

    suspend fun setMapVisibility(mapVisible: Boolean, exactLocationSharingEnabled: Boolean): Result<DonorMapVisibility>

    suspend fun activateLocationShare(requestId: String, donorId: String): Result<Unit>

    suspend fun revokeLocationShare(requestId: String, donorId: String): Result<Unit>

    suspend fun matchedDonorLocation(requestId: String, donorId: String): Result<MatchedDonorLocation>

    suspend fun openConversation(requestId: String, donorId: String): Result<Conversation>

    suspend fun conversations(): Result<List<Conversation>>

    suspend fun messages(conversationId: String): Result<List<ChatMessage>>

    fun observeConversationEvents(conversationId: String): Flow<ConversationRealtimeEvent> = emptyFlow()

    suspend fun markConversationRead(conversationId: String, throughMessageId: String): Result<Int> = Result.success(0)

    suspend fun setConversationTyping(conversationId: String, isTyping: Boolean): Result<Unit> = Result.success(Unit)

    suspend fun otherParticipantTyping(conversationId: String): Result<Boolean> = Result.success(false)

    suspend fun sendMessage(conversationId: String, body: String, idempotencyKey: String): Result<ChatMessage>

    suspend fun savedMessages(conversationId: String): Result<List<ChatMessage>>

    suspend fun saveMessage(conversationId: String, messageId: String): Result<Unit>

    suspend fun unsaveMessage(conversationId: String, messageId: String): Result<Unit>

    suspend fun contactShares(conversationId: String): Result<List<ContactShare>>

    suspend fun shareContact(conversationId: String, field: String, value: String): Result<ContactShare>

    suspend fun reportParticipant(conversationId: String, reason: String): Result<Unit>

    suspend fun blockParticipant(conversationId: String): Result<Unit>
}
