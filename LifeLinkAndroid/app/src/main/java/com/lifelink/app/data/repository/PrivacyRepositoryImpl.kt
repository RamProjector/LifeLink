package com.lifelink.app.data.repository

import com.lifelink.app.data.remote.ContactShareRequest
import com.lifelink.app.data.remote.ConversationModerationRequest
import com.lifelink.app.data.remote.ConversationReadRequest
import com.lifelink.app.data.remote.ConversationTypingRequest
import com.lifelink.app.data.remote.DonorMapVisibilityRequest
import com.lifelink.app.data.remote.LifeLinkApi
import com.lifelink.app.data.remote.MessageRequest
import com.lifelink.app.domain.ChatAttachment
import com.lifelink.app.domain.ChatMessage
import com.lifelink.app.domain.ContactShare
import com.lifelink.app.domain.Conversation
import com.lifelink.app.domain.DonorMap
import com.lifelink.app.domain.DonorMapArea
import com.lifelink.app.domain.DonorMapVisibility
import com.lifelink.app.domain.MatchedDonorLocation
import com.lifelink.app.domain.PrivacyRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val HTTP_NOT_FOUND = 404

private fun com.lifelink.app.data.remote.AttachmentResponse.toDomain() = ChatAttachment(
    attachmentId, conversationId, uploaderId, storagePath, fileName, mimeType, sizeBytes, sha256,
)

internal class ChatSendHttpException(val statusCode: Int) : IllegalStateException("Message could not be sent (HTTP $statusCode).")

/**
 * Converts ordinary repository failures into [Result] without swallowing coroutine cancellation.
 * Cancellation must propagate so navigation and lifecycle changes can stop obsolete network work.
 */
@Suppress("TooGenericExceptionCaught")
internal suspend inline fun <T> runCatchingCancellable(crossinline block: suspend () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (failure: Exception) {
        Result.failure(failure)
    }

/**
 * Remote-only repository for the privacy features. Nothing here caches exact
 * coordinates: every read re-asks the server, which re-checks the live share.
 */
@Suppress("TooManyFunctions")
class PrivacyRepositoryImpl(private val api: LifeLinkApi, private val donorIdProvider: () -> String? = { null }) : PrivacyRepository {
    private fun donorId(): String =
        donorIdProvider()?.takeIf { it.isNotBlank() } ?: error("Sign in before using donor mode.")

    override suspend fun donorMap(): Result<DonorMap> =
        withContext(Dispatchers.IO) {
            runCatchingCancellable {
                val response = api.donorMap()
                check(response.isSuccessful) { "Donor map could not be loaded (${response.code()})." }
                val body = checkNotNull(response.body()) { "The server returned an empty donor map." }
                DonorMap(
                    generatedAt = body.generatedAt,
                    approximateOnly = body.approximateOnly,
                    areas =
                    body.entries.map {
                        DonorMapArea(
                            areaLabel = it.areaLabel,
                            latitude = it.latitude,
                            longitude = it.longitude,
                            radiusMeters = it.radiusMeters,
                            bloodType = it.bloodType,
                            availability = it.availability,
                            freshnessAt = it.freshnessAt,
                            freshnessAgeMinutes = it.freshnessAgeMinutes,
                            isStale = it.isStale,
                        )
                    },
                )
            }
        }

    override suspend fun donorMapVisibility(): Result<DonorMapVisibility?> =
        withContext(Dispatchers.IO) {
            runCatchingCancellable {
                val response = api.getDonorMapVisibility(donorId())
                if (response.code() == HTTP_NOT_FOUND) return@runCatchingCancellable null
                check(response.isSuccessful) { "Map visibility could not be loaded (${response.code()})." }
                val body = checkNotNull(response.body()) { "The server returned an empty visibility response." }
                DonorMapVisibility(
                    mapVisible = body.mapVisible,
                    exactLocationSharingEnabled = body.exactLocationSharingEnabled,
                    updatedAt = body.mapVisibilityUpdatedAt,
                    freshnessAt = body.freshnessAt,
                )
            }
        }

    override suspend fun setMapVisibility(
        mapVisible: Boolean,
        exactLocationSharingEnabled: Boolean,
    ): Result<DonorMapVisibility> =
        withContext(Dispatchers.IO) {
            runCatchingCancellable {
                val response =
                    api.setDonorMapVisibility(
                        donorId(),
                        DonorMapVisibilityRequest(mapVisible, exactLocationSharingEnabled),
                    )
                check(response.isSuccessful) { "Map visibility could not be updated (${response.code()})." }
                val body = checkNotNull(response.body()) { "The server returned an empty visibility response." }
                DonorMapVisibility(
                    mapVisible = body.mapVisible,
                    exactLocationSharingEnabled = body.exactLocationSharingEnabled,
                    updatedAt = body.mapVisibilityUpdatedAt,
                    freshnessAt = body.freshnessAt,
                )
            }
        }

    override suspend fun activateLocationShare(requestId: String, donorId: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatchingCancellable {
                val response = api.activateLocationShare(requestId, donorId)
                check(response.isSuccessful) { "Exact location sharing could not be activated (${response.code()})." }
            }
        }

    override suspend fun revokeLocationShare(requestId: String, donorId: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatchingCancellable {
                val response = api.revokeLocationShare(requestId, donorId)
                check(response.isSuccessful) { "Exact location sharing could not be revoked (${response.code()})." }
            }
        }

    override suspend fun matchedDonorLocation(requestId: String, donorId: String): Result<MatchedDonorLocation> =
        withContext(Dispatchers.IO) {
            runCatchingCancellable {
                val response = api.matchedDonorLocation(requestId, donorId)
                check(response.isSuccessful) { "Donor location could not be loaded (${response.code()})." }
                val body = checkNotNull(response.body()) { "The server returned an empty location response." }
                MatchedDonorLocation(
                    requestId = body.requestId,
                    donorId = body.donorId,
                    shared = body.shared,
                    canRequest = body.canRequest,
                    latitude = body.latitude,
                    longitude = body.longitude,
                    precisionMeters = body.precisionMeters,
                    freshnessAt = body.freshnessAt,
                    expiresAt = body.expiresAt,
                    reason = body.reason,
                )
            }
        }

    override suspend fun openConversation(requestId: String, donorId: String): Result<Conversation> =
        withContext(Dispatchers.IO) {
            runCatchingCancellable {
                val response = api.openConversation(requestId, donorId)
                check(response.isSuccessful) { "Conversation could not be opened (${response.code()})." }
                val body = checkNotNull(response.body()) { "The server returned an empty conversation." }
                Conversation(
                    conversationId = body.conversationId,
                    requestId = body.requestId,
                    donorId = body.donorId,
                    requesterId = body.requesterId,
                    participantName = body.participantName,
                    lastMessageAt = body.lastMessageAt,
                    createdAt = body.createdAt,
                    lastMessagePreview = body.lastMessagePreview,
                )
            }
        }

    override suspend fun conversations(): Result<List<Conversation>> =
        withContext(Dispatchers.IO) {
            runCatchingCancellable {
                val response = api.listConversations()
                check(response.isSuccessful) { "Conversations could not be loaded (${response.code()})." }
                checkNotNull(response.body()).map {
                    Conversation(
                        conversationId = it.conversationId,
                        requestId = it.requestId,
                        donorId = it.donorId,
                        requesterId = it.requesterId,
                        participantName = it.participantName,
                        lastMessageAt = it.lastMessageAt,
                        createdAt = it.createdAt,
                        lastMessagePreview = it.lastMessagePreview,
                        unreadCount = it.unreadCount,
                    )
                }
            }
        }

    override suspend fun messages(conversationId: String): Result<List<ChatMessage>> =
        withContext(Dispatchers.IO) {
            runCatchingCancellable {
                val response = api.listMessages(conversationId)
                check(response.isSuccessful) { "Messages could not be loaded (${response.code()})." }
                checkNotNull(response.body()).map {
                    ChatMessage(
                        messageId = it.messageId,
                        conversationId = it.conversationId,
                        senderId = it.senderId,
                        body = it.body,
                        createdAt = it.createdAt,
                        isSaved = it.savedByMe,
                        isReadByRecipient = it.readByRecipient,
                        attachment = it.attachment?.toDomain(),
                    )
                }
            }
        }

    override suspend fun markConversationRead(
        conversationId: String,
        throughMessageId: String,
    ): Result<Int> = withContext(Dispatchers.IO) {
        runCatchingCancellable {
            val response = api.markConversationRead(
                conversationId,
                ConversationReadRequest(throughMessageId),
            )
            check(response.isSuccessful) { "Read status could not be synchronized (${response.code()})." }
            checkNotNull(response.body()).unreadCount
        }
    }

    override suspend fun setConversationTyping(
        conversationId: String,
        isTyping: Boolean,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatchingCancellable {
            val response = api.setConversationTyping(
                conversationId,
                ConversationTypingRequest(isTyping),
            )
            check(response.isSuccessful) { "Typing status could not be synchronized (${response.code()})." }
        }
    }

    override suspend fun otherParticipantTyping(conversationId: String): Result<Boolean> =
        withContext(Dispatchers.IO) {
            runCatchingCancellable {
                val response = api.getConversationTyping(conversationId)
                check(response.isSuccessful) { "Typing status could not be loaded (${response.code()})." }
                checkNotNull(response.body()).otherTyping
            }
        }

    override suspend fun sendMessage(
        conversationId: String,
        body: String,
        idempotencyKey: String,
        attachmentId: String?,
    ): Result<ChatMessage> =
        withContext(Dispatchers.IO) {
            runCatchingCancellable {
                val response = api.sendMessage(conversationId, MessageRequest(body.trim(), idempotencyKey, attachmentId))
                if (!response.isSuccessful) throw ChatSendHttpException(response.code())
                val sent = checkNotNull(response.body()) { "The server returned an empty message." }
                ChatMessage(
                    messageId = sent.messageId,
                    conversationId = sent.conversationId,
                    senderId = sent.senderId,
                    body = sent.body,
                    createdAt = sent.createdAt,
                    attachment = sent.attachment?.toDomain(),
                )
            }
        }

    override suspend fun savedMessages(conversationId: String): Result<List<ChatMessage>> =
        withContext(Dispatchers.IO) {
            runCatchingCancellable {
                val response = api.listSavedMessages(conversationId)
                check(response.isSuccessful) { "Saved messages could not be loaded (${response.code()})." }
                checkNotNull(response.body()).map {
                    ChatMessage(
                        messageId = it.messageId,
                        conversationId = it.conversationId,
                        senderId = it.senderId,
                        body = it.body,
                        createdAt = it.createdAt,
                        isSaved = true,
                        attachment = it.attachment?.toDomain(),
                    )
                }
            }
        }

    override suspend fun saveMessage(conversationId: String, messageId: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatchingCancellable {
                val response = api.saveMessage(conversationId, messageId)
                check(response.isSuccessful) { "Message could not be saved (${response.code()})." }
            }
        }

    override suspend fun unsaveMessage(conversationId: String, messageId: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatchingCancellable {
                val response = api.unsaveMessage(conversationId, messageId)
                check(response.isSuccessful) { "Message could not be removed from saved messages (${response.code()})." }
            }
        }

    override suspend fun contactShares(conversationId: String): Result<List<ContactShare>> =
        withContext(Dispatchers.IO) {
            runCatchingCancellable {
                val response = api.listContactShares(conversationId)
                check(response.isSuccessful) { "Contact shares could not be loaded (${response.code()})." }
                checkNotNull(response.body()).map {
                    ContactShare(it.shareId, it.conversationId, it.sharedBy, it.field, it.value, it.createdAt)
                }
            }
        }

    override suspend fun shareContact(conversationId: String, field: String, value: String): Result<ContactShare> =
        withContext(Dispatchers.IO) {
            runCatchingCancellable {
                val response = api.shareContactDetails(conversationId, ContactShareRequest(field, value.trim()))
                check(response.isSuccessful) { "Contact details could not be shared (${response.code()})." }
                val share = checkNotNull(response.body()) { "The server returned an empty contact share." }
                ContactShare(share.shareId, share.conversationId, share.sharedBy, share.field, share.value, share.createdAt)
            }
        }

    // Report and Block are conversation-scoped so either participant (requester
    // or matched donor) can use them; the requester-only contact endpoints would
    // return 403 for a donor.
    override suspend fun reportParticipant(conversationId: String, reason: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatchingCancellable {
                val response = api.reportConversation(conversationId, ConversationModerationRequest(reason.trim()))
                check(response.isSuccessful) { "Report could not be submitted (${response.code()})." }
            }
        }

    override suspend fun blockParticipant(conversationId: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatchingCancellable {
                val response = api.blockConversation(conversationId, ConversationModerationRequest())
                check(response.isSuccessful) { "Block could not be submitted (${response.code()})." }
            }
        }
}
