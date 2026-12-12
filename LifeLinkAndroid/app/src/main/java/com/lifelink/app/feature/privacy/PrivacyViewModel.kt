package com.lifelink.app.feature.privacy

import android.net.Uri
import java.io.File
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.lifelink.app.core.errors.userFacingError
import com.lifelink.app.data.local.ChatOutboxEntity
import com.lifelink.app.data.local.ChatOutboxRepository
import com.lifelink.app.data.local.ChatOutboxStatus
import com.lifelink.app.data.local.toChatAttachment
import com.lifelink.app.data.repository.ChatAttachmentRepository
import com.lifelink.app.data.repository.runCatchingCancellable
import com.lifelink.app.domain.ChatAttachment
import com.lifelink.app.domain.ChatMessage
import com.lifelink.app.domain.ContactShare
import com.lifelink.app.domain.Conversation
import com.lifelink.app.domain.DiscoveredDonor
import com.lifelink.app.domain.DonorMap
import com.lifelink.app.domain.DonorMapVisibility
import com.lifelink.app.domain.MatchedDonorLocation
import com.lifelink.app.domain.MatchedDonorMapPin
import com.lifelink.app.domain.PrivacyRepository
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

private const val MAX_REQUESTER_MAP_DONORS = 100
private val REUSABLE_OUTBOX_STATUSES = setOf(
    ChatOutboxStatus.QUEUED,
    ChatOutboxStatus.SENDING,
    ChatOutboxStatus.ACKNOWLEDGED,
    ChatOutboxStatus.FAILED,
)
private const val MIN_VALID_LATITUDE = -90.0
private const val MAX_VALID_LATITUDE = 90.0
private const val MIN_VALID_LONGITUDE = -180.0
private const val MAX_VALID_LONGITUDE = 180.0

data class PrivacyUiState(
    val map: DonorMap? = null,
    val mapLoading: Boolean = false,
    val mapError: String? = null,
    val visibility: DonorMapVisibility? = null,
    val visibilityAvailable: Boolean? = null,
    val visibilityLoading: Boolean = false,
    val visibilityError: String? = null,
    val visibilitySaving: Boolean = false,
    val visibilitySaveError: String? = null,
    val matchedLocation: MatchedDonorLocation? = null,
    val matchedDonorPins: List<MatchedDonorMapPin> = emptyList(),
    val matchedDonorPinsRequestId: String? = null,
    val matchedDonorPinsLoading: Boolean = false,
    val matchedDonorPinsError: String? = null,
    val locationLoading: Boolean = false,
    val locationError: String? = null,
    val conversationId: String? = null,
    val participantName: String? = null,
    val conversations: List<Conversation> = emptyList(),
    val conversationsLoading: Boolean = false,
    val conversationsError: String? = null,
    val conversationRefreshError: String? = null,
    val messages: List<ChatMessage> = emptyList(),
    val outboxMessages: List<ChatOutboxEntity> = emptyList(),
    val otherTyping: Boolean = false,
    val uploadingAttachment: Boolean = false,
    val downloadingAttachmentId: String? = null,
    val downloadedAttachment: DownloadedChatAttachment? = null,
    val savedMessages: List<ChatMessage> = emptyList(),
    val contactShares: List<ContactShare> = emptyList(),
    val chatLoading: Boolean = false,
    val sending: Boolean = false,
    val pendingMessageIdempotencyKey: String? = null,
    val pendingMessageBody: String? = null,
    val messageSendFailed: Boolean = false,
    val lastSentMessage: ChatMessage? = null,
    val lastSharedContact: ContactShare? = null,
    val sharingContact: Boolean = false,
    val message: String? = null,
)

sealed interface PrivacyAction {
    data object LoadMap : PrivacyAction

    data object LoadMapVisibility : PrivacyAction

    data class SetMapVisibility(val mapVisible: Boolean, val exactLocationSharingEnabled: Boolean) : PrivacyAction

    data class LoadMatchedLocation(val requestId: String, val donorId: String) : PrivacyAction

    data class LoadMatchedDonorPins(val requestId: String, val donors: List<DiscoveredDonor>) : PrivacyAction

    data object ClearMatchedDonorPins : PrivacyAction

    data class ActivateLocationShare(val requestId: String, val donorId: String) : PrivacyAction

    data class RevokeLocationShare(val requestId: String, val donorId: String) : PrivacyAction

    data class OpenConversation(val requestId: String, val donorId: String) : PrivacyAction

    data object RefreshConversation : PrivacyAction

    data class MarkConversationRead(val throughMessageId: String) : PrivacyAction

    data class UpdateTyping(val conversationId: String, val isTyping: Boolean) : PrivacyAction

    data class RefreshTyping(val conversationId: String) : PrivacyAction

    data object LoadConversations : PrivacyAction

    data class SendMessage(val body: String) : PrivacyAction

    data class SendAttachment(val uri: Uri) : PrivacyAction

    data class DownloadAttachment(val attachment: ChatAttachment) : PrivacyAction

    data object ClearDownloadedAttachment : PrivacyAction

    data class RetryQueuedMessage(val localId: String) : PrivacyAction

    data class ToggleSavedMessage(val messageId: String) : PrivacyAction

    data class ShareContact(val field: String, val value: String) : PrivacyAction

    data class ReportParticipant(val conversationId: String, val reason: String) : PrivacyAction

    data class BlockParticipant(val conversationId: String) : PrivacyAction

    data object ClearMessage : PrivacyAction
}

data class DownloadedChatAttachment(val file: File, val fileName: String, val mimeType: String)

private data class ConversationRefreshReads(
    val messages: Result<List<ChatMessage>>,
    val shares: Result<List<ContactShare>>,
    val savedMessages: Result<List<ChatMessage>>,
)

private data class AttachmentSendResult(
    val queued: Boolean,
    val message: String?,
)

/**
 * Drives the donor map, matched-requester exact location, chat, and contact
 * sharing. Exact coordinates are never cached: [PrivacyAction.LoadMatchedLocation]
 * re-asks the server, which re-checks the live share.
 */
@Suppress("LargeClass", "TooManyFunctions") // This screen deliberately shares one state contract across map, chat, and privacy actions.
class PrivacyViewModel(
    private val repository: PrivacyRepository,
    private val chatOutbox: ChatOutboxRepository? = null,
    private val attachmentRepository: ChatAttachmentRepository? = null,
) : ViewModel() {
    private val _state = MutableStateFlow(PrivacyUiState())
    val state: StateFlow<PrivacyUiState> = _state.asStateFlow()

    /**
     * Monotonic token identifying the conversation the user is currently viewing.
     * Bumped whenever a conversation is opened, so results from a superseded
     * conversation's in-flight jobs are discarded instead of overwriting the
     * active conversation's id, messages, or contact shares.
     */
    private var conversationGeneration = 0
    private var conversationRefreshJob: kotlinx.coroutines.Job? = null
    private var conversationRefreshPending = false
    private var outboxObservationJob: kotlinx.coroutines.Job? = null
    private val acknowledgedRefreshes = mutableSetOf<String>()
    private val pendingReadCursors = mutableMapOf<String, String>()
    private val readCursorErrors = mutableMapOf<String, String>()
    private val readCursorJobs = mutableMapOf<String, Job>()
    private val lastReadCursorByConversation = mutableMapOf<String, String>()
    private var readCountRevision = 0L
    private val confirmedUnreadCounts = mutableMapOf<String, Pair<Long, Int>>()
    private val typingUpdateJobs = mutableMapOf<String, Job>()
    private val pendingTypingStates = mutableMapOf<String, Boolean>()
    private val typingPollJobs = mutableMapOf<String, Job>()
    private var conversationsGeneration = 0
    private var conversationsLoadJob: Job? = null
    private var mapLoadGeneration = 0
    private var visibilityLoadGeneration = 0
    private var matchedLocationGeneration = 0
    private var matchedDonorPinsGeneration = 0

    fun onAction(action: PrivacyAction) {
        when (action) {
            PrivacyAction.LoadMap -> loadMap()
            PrivacyAction.LoadMapVisibility -> loadMapVisibility()
            is PrivacyAction.SetMapVisibility -> setVisibility(action.mapVisible, action.exactLocationSharingEnabled)
            is PrivacyAction.LoadMatchedLocation -> loadMatchedLocation(action.requestId, action.donorId)
            is PrivacyAction.LoadMatchedDonorPins -> loadMatchedDonorPins(action.requestId, action.donors)
            PrivacyAction.ClearMatchedDonorPins -> clearMatchedDonorPins()
            is PrivacyAction.ActivateLocationShare -> activateShare(action.requestId, action.donorId)
            is PrivacyAction.RevokeLocationShare -> revokeShare(action.requestId, action.donorId)
            PrivacyAction.ClearMessage -> _state.value = _state.value.copy(message = null, messageSendFailed = false)
            is PrivacyAction.OpenConversation,
            PrivacyAction.RefreshConversation,
            is PrivacyAction.MarkConversationRead,
            is PrivacyAction.UpdateTyping,
            is PrivacyAction.RefreshTyping,
            PrivacyAction.LoadConversations,
            is PrivacyAction.SendMessage,
            is PrivacyAction.SendAttachment,
            is PrivacyAction.DownloadAttachment,
            PrivacyAction.ClearDownloadedAttachment,
            is PrivacyAction.RetryQueuedMessage,
            is PrivacyAction.ToggleSavedMessage,
            is PrivacyAction.ShareContact,
            is PrivacyAction.ReportParticipant,
            is PrivacyAction.BlockParticipant,
            -> handleConversationAction(action)
        }
    }

    private fun handleConversationAction(action: PrivacyAction) {
        when (action) {
            is PrivacyAction.OpenConversation,
            PrivacyAction.RefreshConversation,
            is PrivacyAction.MarkConversationRead,
            is PrivacyAction.UpdateTyping,
            is PrivacyAction.RefreshTyping,
            PrivacyAction.LoadConversations,
            -> handleConversationNavigationAction(action)

            is PrivacyAction.SendMessage,
            is PrivacyAction.SendAttachment,
            is PrivacyAction.DownloadAttachment,
            PrivacyAction.ClearDownloadedAttachment,
            is PrivacyAction.RetryQueuedMessage,
            -> handleConversationMessageAction(action)

            is PrivacyAction.ToggleSavedMessage,
            is PrivacyAction.ShareContact,
            is PrivacyAction.ReportParticipant,
            is PrivacyAction.BlockParticipant,
            -> handleConversationInteractionAction(action)

            else -> Unit
        }
    }

    private fun handleConversationNavigationAction(action: PrivacyAction) {
        when (action) {
            is PrivacyAction.OpenConversation -> openConversation(action.requestId, action.donorId)
            PrivacyAction.RefreshConversation -> refreshCurrentConversation()
            is PrivacyAction.MarkConversationRead -> markConversationRead(action.throughMessageId)
            is PrivacyAction.UpdateTyping -> updateTyping(action.conversationId, action.isTyping)
            is PrivacyAction.RefreshTyping -> refreshTyping(action.conversationId)
            PrivacyAction.LoadConversations -> loadConversations()
            else -> Unit
        }
    }

    private fun handleConversationMessageAction(action: PrivacyAction) {
        when (action) {
            is PrivacyAction.SendMessage -> sendMessage(action.body)
            is PrivacyAction.SendAttachment -> sendAttachment(action.uri)
            is PrivacyAction.DownloadAttachment -> downloadAttachment(action.attachment)
            PrivacyAction.ClearDownloadedAttachment -> _state.value = _state.value.copy(downloadedAttachment = null)
            is PrivacyAction.RetryQueuedMessage -> retryQueuedMessage(action.localId)
            else -> Unit
        }
    }

    private fun handleConversationInteractionAction(action: PrivacyAction) {
        when (action) {
            is PrivacyAction.ToggleSavedMessage -> toggleSavedMessage(action.messageId)
            is PrivacyAction.ShareContact -> shareContact(action.field, action.value)
            is PrivacyAction.ReportParticipant, is PrivacyAction.BlockParticipant -> handleModerationAction(action)
            else -> Unit
        }
    }

    private fun handleModerationAction(action: PrivacyAction) {
        when (action) {
            is PrivacyAction.ReportParticipant -> reportParticipant(action.conversationId, action.reason)
            is PrivacyAction.BlockParticipant -> blockParticipant(action.conversationId)
            else -> Unit
        }
    }

    private fun loadMap() {
        // Ignore stale responses when a refresh or visibility change starts a newer load.
        val generation = ++mapLoadGeneration
        viewModelScope.launch {
            _state.value = _state.value.copy(mapLoading = true, mapError = null)
            repository
                .donorMap()
                .onSuccess { map ->
                    if (generation != mapLoadGeneration) return@onSuccess
                    _state.value = _state.value.copy(map = map, mapLoading = false, mapError = null)
                }
                .onFailure { error ->
                    if (generation != mapLoadGeneration) return@onFailure
                    _state.value =
                        _state.value.copy(
                            // Donor visibility and freshness may change between refreshes.
                            // Do not keep old donor pins visible after a failed refresh.
                            map = null,
                            mapLoading = false,
                            mapError = userFacingError(error, "The donor map could not be loaded."),
                        )
                }
        }
    }

    private fun loadConversations() {
        // Ignore stale results when a retry or screen re-entry starts a newer load.
        val generation = ++conversationsGeneration
        // A list request started before a read acknowledgement must not restore its stale count.
        val readRevisionAtStart = readCountRevision
        conversationsLoadJob?.cancel()
        conversationsLoadJob = viewModelScope.launch {
            val current = _state.value
            _state.value = current.copy(
                conversationsLoading = true,
                conversationsError = null,
            )
            repository
                .conversations()
                .onSuccess { conversations ->
                    if (generation != conversationsGeneration) return@onSuccess
                    val reconciled = conversations.map { conversation ->
                        val confirmed = confirmedUnreadCounts[conversation.conversationId]
                        if (confirmed != null && confirmed.first > readRevisionAtStart) {
                            conversation.copy(unreadCount = confirmed.second)
                        } else {
                            conversation
                        }
                    }
                    _state.value = _state.value.copy(conversations = reconciled, conversationsLoading = false)
                }
                .onFailure { error ->
                    if (generation != conversationsGeneration) return@onFailure
                    _state.value =
                        _state.value.copy(
                            conversationsLoading = false,
                            conversationsError = userFacingError(error, "Messages could not be loaded."),
                        )
                }
        }
    }

    private fun loadMapVisibility() {
        val generation = ++visibilityLoadGeneration
        _state.value = _state.value.copy(visibilityLoading = true, visibilityError = null)
        viewModelScope.launch {
            repository
                .donorMapVisibility()
                .onSuccess { visibility ->
                    if (generation != visibilityLoadGeneration) return@onSuccess
                    _state.value = _state.value.copy(
                        visibility = visibility,
                        visibilityAvailable = visibility != null,
                        visibilityLoading = false,
                        visibilityError = null,
                    )
                }
                .onFailure { error ->
                    if (generation != visibilityLoadGeneration) return@onFailure
                    _state.value = _state.value.copy(
                        visibilityLoading = false,
                        visibilityAvailable = null,
                        visibilityError = userFacingError(error, "Your donor visibility settings could not be loaded."),
                    )
                }
        }
    }

    private fun setVisibility(mapVisible: Boolean, exactLocationSharingEnabled: Boolean) {
        // A visibility read started before this save must not overwrite the saved result.
        visibilityLoadGeneration++
        viewModelScope.launch {
            _state.value = _state.value.copy(
                visibilitySaving = true,
                visibilityLoading = false,
                visibilityError = null,
                visibilitySaveError = null,
                message = null,
            )
            repository
                .setMapVisibility(mapVisible, exactLocationSharingEnabled)
                .onSuccess {
                    _state.value =
                        _state.value.copy(
                            visibility = it,
                            visibilityAvailable = true,
                            visibilityError = null,
                            visibilitySaveError = null,
                            visibilitySaving = false,
                            message = if (mapVisible) "You are visible on the donor map." else "You are hidden from the donor map.",
                        )
                    // Clear the previous map immediately when opting out; do not display the old area while refreshing.
                    if (!mapVisible) _state.value = _state.value.copy(map = null)
                    // Both enabling and disabling visibility can change the public donor map.
                    loadMap()
                }.onFailure { error ->
                    _state.value =
                        _state.value.copy(
                            visibilitySaving = false,
                            visibilitySaveError = userFacingError(error, "Exact-location sharing preference could not be updated."),
                            message = null,
                        )
                }
        }
    }

    private fun clearMatchedDonorPins() {
        matchedDonorPinsGeneration++
        _state.value = _state.value.copy(
            matchedDonorPins = emptyList(),
            matchedDonorPinsRequestId = null,
            matchedDonorPinsLoading = false,
            matchedDonorPinsError = null,
        )
    }

    private fun loadMatchedDonorPins(requestId: String, donors: List<DiscoveredDonor>) {
        if (
            requestId.isNotBlank() &&
            _state.value.matchedDonorPinsLoading &&
            _state.value.matchedDonorPinsRequestId == requestId
        ) {
            return
        }
        val generation = ++matchedDonorPinsGeneration
        if (requestId.isBlank() || donors.isEmpty()) {
            _state.value = _state.value.copy(
                matchedDonorPins = emptyList(),
                matchedDonorPinsRequestId = requestId.takeIf { it.isNotBlank() },
                matchedDonorPinsLoading = false,
                matchedDonorPinsError = null,
            )
            return
        }
        val eligibleDonorIds = donors.mapTo(mutableSetOf()) { it.donorId }
        val sameRequest = _state.value.matchedDonorPinsRequestId == requestId
        _state.value = _state.value.copy(
            matchedDonorPins = if (sameRequest) {
                _state.value.matchedDonorPins.filter { it.donorId in eligibleDonorIds }
            } else {
                emptyList()
            },
            matchedDonorPinsRequestId = requestId,
            matchedDonorPinsLoading = true,
            matchedDonorPinsError = null,
        )
        viewModelScope.launch {
            val reads = coroutineScope {
                donors.distinctBy { it.donorId }.take(MAX_REQUESTER_MAP_DONORS).map { donor ->
                    async { donor to repository.matchedDonorLocation(requestId, donor.donorId) }
                }.awaitAll()
            }
            if (generation != matchedDonorPinsGeneration) return@launch
            val pins = reads.mapNotNull { (donor, result) ->
                result.getOrNull()?.toMatchedDonorMapPin(donor, requestId)
            }
            val failures = reads.count { it.second.isFailure }
            _state.value = _state.value.copy(
                matchedDonorPins = pins,
                matchedDonorPinsRequestId = requestId,
                matchedDonorPinsLoading = false,
                matchedDonorPinsError = if (failures > 0 && pins.isEmpty()) {
                    "Donor locations could not be verified. Refresh to try again."
                } else {
                    null
                },
            )
        }
    }

    private fun loadMatchedLocation(requestId: String, donorId: String) {
        // A later request or revocation invalidates any earlier in-flight exact-location read.
        val generation = ++matchedLocationGeneration
        _state.value = _state.value.copy(
            matchedLocation = null,
            locationLoading = true,
            locationError = null,
        )
        viewModelScope.launch {
            repository
                .matchedDonorLocation(requestId, donorId)
                .onSuccess {
                    if (generation != matchedLocationGeneration) return@onSuccess
                    _state.value = _state.value.copy(
                        matchedLocation = it,
                        locationLoading = false,
                        locationError = null,
                    )
                }
                .onFailure { error ->
                    if (generation != matchedLocationGeneration) return@onFailure
                    // Never keep a previously loaded pin on screen after a failed
                    // refresh: the share may have been revoked or expired.
                    _state.value =
                        _state.value.copy(
                            matchedLocation = null,
                            locationLoading = false,
                            locationError = userFacingError(error, "Donor location could not be loaded."),
                            message = userFacingError(error, "Donor location could not be loaded."),
                        )
                }
        }
    }

    private fun activateShare(requestId: String, donorId: String) {
        viewModelScope.launch {
            repository
                .activateLocationShare(requestId, donorId)
                .onSuccess {
                    _state.value = _state.value.copy(message = "Exact location sharing is active for this request.")
                    loadMatchedLocation(requestId, donorId)
                }.onFailure { error ->
                    _state.value = _state.value.copy(message = userFacingError(error, "Exact location sharing could not be activated."))
                }
        }
    }

    /** Revokes the location share and clears the displayed location on success, or reports an error. */
    private fun revokeShare(requestId: String, donorId: String) {
        // Invalidate an in-flight read immediately so it cannot restore a revoked pin.
        matchedLocationGeneration++
        _state.value = _state.value.copy(
            matchedLocation = null,
            matchedDonorPins = _state.value.matchedDonorPins.filterNot { it.donorId == donorId },
            locationLoading = false,
            locationError = null,
        )
        viewModelScope.launch {
            repository
                .revokeLocationShare(requestId, donorId)
                .onSuccess {
                    _state.value =
                        _state.value.copy(
                            matchedLocation = null,
                            message = "Exact location sharing was revoked.",
                        )
                }.onFailure { error ->
                    _state.value = _state.value.copy(message = userFacingError(error, "Exact location sharing could not be revoked."))
                }
        }
    }

    /**
     * Open (or create) the conversation for a matched request and donor.
     *
     * [PrivacyAction.OpenConversation] dispatches here. Launches asynchronous work
     * that clears the previous conversation ID, messages, and contact shares before
     * opening. An open failure is exposed through [PrivacyUiState.message]; success
     * loads messages and contact shares, using an empty list for each failed read.
     */
    fun openConversation(requestId: String, donorId: String) {
        // Invalidate any earlier conversation's in-flight jobs: their completions
        // must not overwrite the conversation the user is now viewing.
        val generation = ++conversationGeneration
        conversationRefreshJob?.cancel()
        conversationRefreshPending = false
        viewModelScope.launch {
            // Clear any previously opened conversation so a failed open cannot leave the
            // previous conversation's id/messages in place (sendMessage would post to it).
            _state.value =
                _state.value.copy(
                    chatLoading = true,
                    message = null,
                    conversationId = null,
                    participantName = null,
                    messages = emptyList(),
                    outboxMessages = emptyList(),
                    otherTyping = false,
                    savedMessages = emptyList(),
                    contactShares = emptyList(),
                    conversationRefreshError = null,
                    lastSentMessage = null,
                    pendingMessageIdempotencyKey = null,
                    pendingMessageBody = null,
                    messageSendFailed = false,
                    lastSharedContact = null,
                    sharingContact = false,
                    sending = false,
                    uploadingAttachment = false,
                    downloadingAttachmentId = null,
                    downloadedAttachment = null,
                )
            outboxObservationJob?.cancel()
            acknowledgedRefreshes.clear()
            repository
                .openConversation(requestId, donorId)
                .onSuccess { conversation ->
                    if (generation != conversationGeneration) return@onSuccess
                    _state.value = _state.value.copy(
                        conversationId = conversation.conversationId,
                        participantName = conversation.participantName,
                    )
                    observeOutbox(conversation.conversationId, generation)
                    refreshConversation(conversation.conversationId, generation)
                }.onFailure { error ->
                    if (generation != conversationGeneration) return@onFailure
                    _state.value =
                        _state.value.copy(
                            chatLoading = false,
                            message = userFacingError(error, "The conversation could not be opened."),
                        )
                }
        }
    }

    private fun updateTyping(conversationId: String, isTyping: Boolean) {
        if (conversationId.isBlank()) return
        pendingTypingStates[conversationId] = isTyping
        if (typingUpdateJobs[conversationId]?.isActive == true) return
        val job = viewModelScope.launch {
            while (true) {
                val nextState = pendingTypingStates.remove(conversationId) ?: break
                repository.setConversationTyping(conversationId, nextState)
            }
        }
        typingUpdateJobs[conversationId] = job
        job.invokeOnCompletion {
            if (pendingTypingStates.containsKey(conversationId)) {
                updateTyping(conversationId, pendingTypingStates[conversationId] == true)
            }
        }
    }

    private fun refreshTyping(conversationId: String) {
        if (conversationId.isBlank() || typingPollJobs[conversationId]?.isActive == true) return
        typingPollJobs[conversationId] = viewModelScope.launch {
            val result = repository.otherParticipantTyping(conversationId)
            if (_state.value.conversationId != conversationId) return@launch
            _state.value = _state.value.copy(
                otherTyping = result.getOrNull() ?: false,
            )
        }
    }

    @Suppress("LoopWithTooManyJumpStatements", "CyclomaticComplexMethod")
    private fun markConversationRead(throughMessageId: String) {
        val conversationId = _state.value.conversationId ?: return
        if (throughMessageId.isBlank()) return
        pendingReadCursors[conversationId] = throughMessageId
        if (readCursorJobs[conversationId]?.isActive == true) return
        readCursorJobs[conversationId] = viewModelScope.launch {
            while (true) {
                val targetMessageId = pendingReadCursors[conversationId] ?: break
                pendingReadCursors.remove(conversationId)
                if (lastReadCursorByConversation[conversationId] == targetMessageId) continue
                val result = repository.markConversationRead(conversationId, targetMessageId)
                if (result.isFailure) {
                    if (pendingReadCursors[conversationId] == null) {
                        pendingReadCursors[conversationId] = targetMessageId
                    }
                    // A request may finish after the user has switched conversations.
                    // Keep its cursor queued for a later retry, but never surface its error
                    // inside the conversation that is now active.
                    if (_state.value.conversationId == conversationId) {
                        val readError = result.exceptionOrNull()?.let { error ->
                            userFacingError(error, "Read status could not be synchronized.")
                        } ?: "Read status could not be synchronized."
                        readCursorErrors[conversationId] = readError
                        _state.value = _state.value.copy(message = readError)
                    }
                    break
                }
                val unreadCount = result.getOrNull() ?: 0
                lastReadCursorByConversation[conversationId] = targetMessageId
                confirmedUnreadCounts[conversationId] = (++readCountRevision) to unreadCount
                val readError = readCursorErrors.remove(conversationId)
                _state.value = _state.value.copy(
                    message = if (_state.value.conversationId == conversationId && _state.value.message == readError) {
                        null
                    } else {
                        _state.value.message
                    },
                    conversations = _state.value.conversations.map { conversation ->
                        if (conversation.conversationId == conversationId) {
                            conversation.copy(unreadCount = unreadCount)
                        } else {
                            conversation
                        }
                    },
                )
            }
        }
    }

    private fun refreshCurrentConversation() {
        val conversationId = _state.value.conversationId ?: return
        refreshConversation(conversationId, conversationGeneration)
    }

    private fun refreshConversation(conversationId: String, generation: Int) {
        if (generation != conversationGeneration || _state.value.conversationId != conversationId) return
        if (conversationRefreshJob?.isActive == true) {
            // Coalesce repeated poll/reconnect/outbox refresh triggers into one
            // follow-up read instead of cancelling a slow request every interval.
            conversationRefreshPending = true
            return
        }
        conversationRefreshJob = viewModelScope.launch {
            do {
                conversationRefreshPending = false
                refreshConversationOnce(conversationId, generation)
            } while (
                conversationRefreshPending &&
                    generation == conversationGeneration &&
                    _state.value.conversationId == conversationId
            )
        }
    }

    private suspend fun refreshConversationOnce(conversationId: String, generation: Int) = coroutineScope {
        val reads = loadConversationSections(conversationId)
        if (generation != conversationGeneration || _state.value.conversationId != conversationId) return@coroutineScope

        val current = _state.value
        val remoteMessages = reads.messages.getOrElse { current.messages }
        val confirmedOutbox = confirmAcknowledgedOutbox(current.outboxMessages, reads.messages, remoteMessages)
        val latest = _state.value
        val confirmedIds = confirmedOutbox.mapTo(mutableSetOf()) { it.localId }
        val remainingOutbox = latest.outboxMessages.filterNot { it.localId in confirmedIds }
        val failedOutbox = remainingOutbox.lastOrNull { it.status == ChatOutboxStatus.FAILED }
        publishConversationRefresh(
            reads,
            latest,
            remoteMessages,
            remainingOutbox,
            failedOutbox,
            confirmedOutbox.firstOrNull(),
        )
    }

    private suspend fun loadConversationSections(conversationId: String): ConversationRefreshReads = coroutineScope {
        // Independent participant-scoped reads run concurrently.
        val messages = async { repository.messages(conversationId) }
        val shares = async { repository.contactShares(conversationId) }
        val savedMessages = async { repository.savedMessages(conversationId) }
        ConversationRefreshReads(messages.await(), shares.await(), savedMessages.await())
    }

    private suspend fun confirmAcknowledgedOutbox(
        rows: List<ChatOutboxEntity>,
        messages: Result<List<ChatMessage>>,
        remoteMessages: List<ChatMessage>,
    ): List<ChatOutboxEntity> {
        if (messages.isFailure) return emptyList()
        val confirmed = rows.filter { row ->
            row.status == ChatOutboxStatus.ACKNOWLEDGED &&
                row.serverMessageId != null &&
                remoteMessages.any { it.messageId == row.serverMessageId }
        }
        confirmed.forEach { row ->
            row.serverMessageId?.let { serverId ->
                chatOutbox?.confirmRemoteMessage(row.localId, serverId)
            }
        }
        return confirmed
    }

    private fun publishConversationRefresh(
        reads: ConversationRefreshReads,
        latest: PrivacyUiState,
        remoteMessages: List<ChatMessage>,
        remainingOutbox: List<ChatOutboxEntity>,
        failedOutbox: ChatOutboxEntity?,
        newlyConfirmed: ChatOutboxEntity?,
    ) {
        val refreshFailed = reads.messages.isFailure || reads.shares.isFailure || reads.savedMessages.isFailure
        _state.value = latest.copy(
            lastSentMessage = newlyConfirmed?.let { row ->
                remoteMessages.firstOrNull { it.messageId == row.serverMessageId }
            } ?: latest.lastSentMessage,
            messages = remoteMessages,
            outboxMessages = remainingOutbox,
            sending = remainingOutbox.any { it.status == ChatOutboxStatus.QUEUED || it.status == ChatOutboxStatus.SENDING },
            messageSendFailed = failedOutbox != null,
            pendingMessageIdempotencyKey = failedOutbox?.idempotencyKey,
            pendingMessageBody = failedOutbox?.body,
            message = if (failedOutbox == null && latest.message?.startsWith("Message not sent:") == true) {
                null
            } else {
                latest.message
            },
            savedMessages = reads.savedMessages.getOrElse { latest.savedMessages },
            contactShares = reads.shares.getOrElse { latest.contactShares },
            chatLoading = false,
            conversationRefreshError = if (refreshFailed) {
                "Some conversation details could not be refreshed. Your existing messages are still shown."
            } else {
                null
            },
        )
        // A successful history refresh is also a connectivity recovery signal.
        // Retry a cursor retained after a transient read-acknowledgement failure.
        if (reads.messages.isSuccess) retryPendingReadCursor(latest.conversationId.orEmpty())
    }

    private fun retryPendingReadCursor(conversationId: String) {
        if (conversationId.isBlank() || _state.value.conversationId != conversationId) return
        if (readCursorJobs[conversationId]?.isActive == true) return
        pendingReadCursors[conversationId]?.let(::markConversationRead)
    }

    private fun toggleSavedMessage(messageId: String) {
        val conversationId = _state.value.conversationId ?: return
        val target = _state.value.messages.firstOrNull { it.messageId == messageId } ?: return
        val generation = conversationGeneration
        viewModelScope.launch {
            val result = if (target.isSaved) {
                repository.unsaveMessage(conversationId, messageId)
            } else {
                repository.saveMessage(conversationId, messageId)
            }
            result.onSuccess {
                if (generation != conversationGeneration) return@onSuccess
                _state.value = _state.value.copy(
                    message = if (target.isSaved) "Message removed from saved messages." else "Message saved.",
                )
                refreshConversation(conversationId, generation)
            }.onFailure { error ->
                if (generation != conversationGeneration) return@onFailure
                _state.value = _state.value.copy(
                    message = userFacingError(error, "Saved messages could not be updated."),
                )
            }
        }
    }

    private fun observeOutbox(conversationId: String, generation: Int) {
        val outbox = chatOutbox ?: return
        outboxObservationJob?.cancel()
        outboxObservationJob = viewModelScope.launch {
            outbox.observe(conversationId).collect { rows ->
                if (generation != conversationGeneration) return@collect
                val hasInFlightRows = rows.any { it.status == ChatOutboxStatus.QUEUED || it.status == ChatOutboxStatus.SENDING }
                val failedRow = rows.lastOrNull { it.status == ChatOutboxStatus.FAILED }
                _state.value = _state.value.copy(
                    outboxMessages = rows,
                    sending = hasInFlightRows,
                    messageSendFailed = failedRow != null,
                    pendingMessageIdempotencyKey = failedRow?.idempotencyKey,
                    pendingMessageBody = failedRow?.body,
                    message = failedRow?.lastError?.let { "Message not sent: $it" } ?: _state.value.message,
                )
                rows.filter { it.status == ChatOutboxStatus.ACKNOWLEDGED }.forEach { row ->
                    if (acknowledgedRefreshes.add(row.localId)) refreshConversation(conversationId, generation)
                }
            }
        }
    }

    private fun retryQueuedMessage(localId: String) {
        val outbox = chatOutbox ?: return
        val generation = conversationGeneration
        val conversationId = _state.value.conversationId
        viewModelScope.launch {
            runCatchingCancellable { outbox.retry(localId) }
                .onFailure { error ->
                    if (generation != conversationGeneration || _state.value.conversationId != conversationId) {
                        return@onFailure
                    }
                    _state.value = _state.value.copy(message = userFacingError(error, "Message could not be queued for retry."))
                }
        }
    }

    private fun sendAttachment(uri: Uri) {
        val conversationId = _state.value.conversationId ?: return
        val outbox = chatOutbox ?: run {
            _state.value = _state.value.copy(message = "Offline message storage is unavailable.")
            return
        }
        val attachments = attachmentRepository ?: run {
            _state.value = _state.value.copy(message = "Secure attachments are unavailable.")
            return
        }
        if (_state.value.uploadingAttachment || _state.value.sending) return

        val generation = conversationGeneration
        _state.value = _state.value.copy(uploadingAttachment = true, sending = true, message = null)
        viewModelScope.launch {
            val result = uploadAndQueueAttachment(conversationId, uri, outbox, attachments)
            if (generation != conversationGeneration || _state.value.conversationId != conversationId) return@launch
            _state.value = _state.value.copy(
                uploadingAttachment = false,
                sending = result.queued,
                message = result.message,
            )
        }
    }

    private suspend fun uploadAndQueueAttachment(
        conversationId: String,
        uri: Uri,
        outbox: ChatOutboxRepository,
        attachments: ChatAttachmentRepository,
    ): AttachmentSendResult {
        val uploaded = attachments.upload(conversationId, uri)
        val attachment = uploaded.getOrNull() ?: return AttachmentSendResult(
            queued = false,
            message = userFacingError(
                uploaded.exceptionOrNull() ?: IllegalStateException("The image upload returned no attachment."),
                "The image could not be uploaded.",
            ),
        )
        // Once the remote upload is registered, finish the durable outbox insert even
        // if the conversation screen is cleared or its coroutine is cancelled.
        val queued = withContext(NonCancellable) {
            runCatchingCancellable {
                outbox.enqueue(conversationId, "Image attachment", attachment)
            }
        }
        val queueFailure = queued.exceptionOrNull()
            ?: return AttachmentSendResult(queued = true, message = null)
        // A failed outbox insert must not strand a registered private upload. The
        // caller may already be cancelled (for example, after leaving the chat),
        // so attempt metadata and storage cleanup before propagating cancellation.
        val cleanupFailure = withContext(NonCancellable) {
            attachments.deleteUnsent(attachment).exceptionOrNull()
        }
        val error = userFacingError(queueFailure, "The image could not be queued for sending.")
        return AttachmentSendResult(
            queued = false,
            message = error + if (cleanupFailure != null) " The uploaded image could not be cleaned up." else "",
        )
    }

    private fun downloadAttachment(attachment: ChatAttachment) {
        val attachments = attachmentRepository ?: run {
            _state.value = _state.value.copy(message = "Secure attachments are unavailable.")
            return
        }
        if (attachment.conversationId != _state.value.conversationId) return
        if (_state.value.downloadingAttachmentId != null) return
        val generation = conversationGeneration
        val conversationId = attachment.conversationId
        _state.value = _state.value.copy(downloadingAttachmentId = attachment.attachmentId, message = null)
        viewModelScope.launch {
            val result = attachments.downloadToCache(attachment)
            if (generation != conversationGeneration || _state.value.conversationId != conversationId) {
                return@launch
            }
            val file = result.getOrNull()
            _state.value = _state.value.copy(
                downloadingAttachmentId = null,
                downloadedAttachment = file?.let {
                    DownloadedChatAttachment(it, attachment.fileName, attachment.mimeType)
                },
                message = result.exceptionOrNull()?.let {
                    userFacingError(it, "The image could not be opened.")
                },
            )
        }
    }

    @Suppress("LongMethod")
    private fun sendMessage(body: String) {
        val current = _state.value
        val conversationId = current.conversationId ?: return
        if (body.isBlank() || current.sending) return
        val generation = conversationGeneration
        val outbox = chatOutbox
        if (outbox != null) {
            val existing = current.outboxMessages.firstOrNull {
                it.conversationId == conversationId &&
                    it.body == body.trim() &&
                    it.status in REUSABLE_OUTBOX_STATUSES
            }
            if (existing != null) {
                if (existing.status == ChatOutboxStatus.FAILED) retryQueuedMessage(existing.localId)
                return
            }
            _state.value = current.copy(
                sending = true,
                message = null,
                lastSentMessage = null,
                messageSendFailed = false,
            )
            viewModelScope.launch {
                runCatchingCancellable { outbox.enqueue(conversationId, body) }
                    .onSuccess { queued ->
                        if (generation != conversationGeneration) return@onSuccess
                        _state.value = _state.value.copy(
                            sending = true,
                            pendingMessageIdempotencyKey = queued.idempotencyKey,
                            pendingMessageBody = queued.body,
                            messageSendFailed = false,
                        )
                    }
                    .onFailure { error ->
                        if (generation != conversationGeneration) return@onFailure
                        _state.value = _state.value.copy(
                            sending = false,
                            messageSendFailed = true,
                            message = userFacingError(error, "Message could not be queued."),
                        )
                    }
            }
            return
        }
        // Reuse the same key when retrying the same draft after an uncertain
        // network result. A changed draft receives a fresh key.
        val idempotencyKey = current.pendingMessageIdempotencyKey
            ?.takeIf { current.pendingMessageBody == body }
            ?: UUID.randomUUID().toString().replace("-", "")
        // Reserve the send synchronously so two actions in the same UI frame
        // cannot enqueue duplicate POST requests before the coroutine starts.
        _state.value = current.copy(
            sending = true,
            message = null,
            lastSentMessage = null,
            pendingMessageIdempotencyKey = idempotencyKey,
            pendingMessageBody = body,
            messageSendFailed = false,
        )
        viewModelScope.launch {
            repository
                .sendMessage(conversationId, body, idempotencyKey)
                .onSuccess { sentMessage ->
                    if (generation != conversationGeneration) return@onSuccess
                    _state.value = _state.value.copy(
                        sending = false,
                        lastSentMessage = sentMessage,
                        pendingMessageIdempotencyKey = null,
                        pendingMessageBody = null,
                        messageSendFailed = false,
                    )
                    refreshConversation(conversationId, generation)
                }.onFailure { error ->
                    if (generation != conversationGeneration) return@onFailure
                    _state.value = _state.value.copy(
                        sending = false,
                        lastSentMessage = null,
                        pendingMessageIdempotencyKey = idempotencyKey,
                        pendingMessageBody = body,
                        messageSendFailed = true,
                        message = userFacingError(error, "Message could not be sent."),
                    )
                }
        }
    }

    private fun shareContact(field: String, value: String) {
        val current = _state.value
        val conversationId = current.conversationId ?: return
        if (value.isBlank() || current.sharingContact) return
        val generation = conversationGeneration
        // Record the operation before launching to reject rapid duplicate shares.
        _state.value = current.copy(message = null, lastSharedContact = null, sharingContact = true)
        viewModelScope.launch {
            repository
                .shareContact(conversationId, field, value)
                .onSuccess { sharedContact ->
                    if (generation != conversationGeneration) return@onSuccess
                    _state.value = _state.value.copy(
                        message = "Your $field was shared and recorded.",
                        lastSharedContact = sharedContact,
                        sharingContact = false,
                    )
                    refreshConversation(conversationId, generation)
                }.onFailure { error ->
                    if (generation != conversationGeneration) return@onFailure
                    _state.value = _state.value.copy(
                        lastSharedContact = null,
                        sharingContact = false,
                        message = userFacingError(error, "Contact details could not be shared."),
                    )
                }
        }
    }

    private fun reportParticipant(conversationId: String, reason: String) {
        if (conversationId.isBlank()) return
        viewModelScope.launch {
            repository
                .reportParticipant(conversationId, reason)
                .onSuccess { _state.value = _state.value.copy(message = "Report submitted. Our team will review it.") }
                .onFailure { error -> _state.value = _state.value.copy(message = userFacingError(error, "Report could not be submitted.")) }
        }
    }

    private fun blockParticipant(conversationId: String) {
        if (conversationId.isBlank()) return
        viewModelScope.launch {
            repository
                .blockParticipant(conversationId)
                .onSuccess { _state.value = _state.value.copy(message = "This person is now blocked.") }
                .onFailure { error -> _state.value = _state.value.copy(message = userFacingError(error, "Block could not be submitted.")) }
        }
    }
}

class PrivacyViewModelFactory(
    private val repository: PrivacyRepository,
    private val chatOutbox: ChatOutboxRepository? = null,
    private val attachmentRepository: ChatAttachmentRepository? = null,
) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T =
        PrivacyViewModel(repository, chatOutbox, attachmentRepository) as T
}

private fun MatchedDonorLocation.toMatchedDonorMapPin(
    donor: DiscoveredDonor,
    expectedRequestId: String,
): MatchedDonorMapPin? {
    val validLatitude = latitude?.takeIf { isValidMapLatitude(it) } ?: return null
    val validLongitude = longitude?.takeIf { isValidMapLongitude(it) } ?: return null
    val authorizedForRequest = shared && requestId == expectedRequestId && donorId == donor.donorId
    return if (authorizedForRequest) {
        MatchedDonorMapPin(
            donorId = donor.donorId,
            displayName = donor.displayName,
            bloodType = donor.bloodType,
            distanceKm = donor.distanceKm,
            latitude = validLatitude,
            longitude = validLongitude,
        )
    } else {
        null
    }
}

private fun isValidMapLatitude(value: Double): Boolean =
    value.isFinite() && value in MIN_VALID_LATITUDE..MAX_VALID_LATITUDE

private fun isValidMapLongitude(value: Double): Boolean =
    value.isFinite() && value in MIN_VALID_LONGITUDE..MAX_VALID_LONGITUDE
