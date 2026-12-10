package com.lifelink.app

import com.lifelink.app.domain.ActiveRequestSnapshot
import com.lifelink.app.domain.DiscoveredDonor
import com.lifelink.app.domain.EmergencyRequestDraft
import com.lifelink.app.domain.EmergencyRequestRepository
import com.lifelink.app.domain.NearbyFacility
import com.lifelink.app.domain.RequestHistoryItem
import com.lifelink.app.domain.RequesterContact
import com.lifelink.app.domain.SubmitResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf

internal class FakeRepository(private val submitResult: SubmitResult = SubmitResult.OfflineQueued("draft-1")) :
    EmergencyRequestRepository {
    var savedDrafts = 0
    var latestDraft: EmergencyRequestDraft? = null
    val deletedDraftIds = mutableListOf<String>()
    var draftSaveFailure: Exception? = null
    val submissionEvents = mutableListOf<String>()
    var submitCalls = 0
    var submitGate: CompletableDeferred<SubmitResult>? = null
    var contactCalls = 0
    var contactGate: CompletableDeferred<SubmitResult>? = null
    var historyFailure: Exception? = null
    var historyRefreshCalls = 0
    var history: List<RequestHistoryItem> = emptyList()
    var matches: List<DiscoveredDonor> = emptyList()
    var lastMatchesRequestId: String? = null
    var contactsFailure: Exception? = null
    var contactResult: SubmitResult = SubmitResult.Error("not configured")
    var lastContactedDonors: List<String> = emptyList()
    private val activeRequestFlow = MutableStateFlow<ActiveRequestSnapshot?>(null)
    var activeRequest: ActiveRequestSnapshot? = null
        set(value) {
            field = value
            activeRequestFlow.value = value
        }
    var lastRefreshedActiveRequestId: String? = null
    var activeRequestFailure: Exception? = null
    var contacts: List<RequesterContact> = emptyList()
    var nearbyFacilities: List<NearbyFacility> = emptyList()
    var editableDraft: EmergencyRequestDraft? = null
    var editableRequestGate: CompletableDeferred<EmergencyRequestDraft?>? = null
    var editGate: CompletableDeferred<SubmitResult>? = null
    var editResult: SubmitResult = SubmitResult.Error("edit not configured")
    var repostResult: SubmitResult = SubmitResult.Error("repost not configured")
    var editCalls = 0
    var repostCalls = 0
    var lastEditedRequestId: String? = null
    var lastRepostedRequestId: String? = null

    override suspend fun saveDraft(draft: EmergencyRequestDraft) {
        savedDrafts++
        submissionEvents += "save"
        draftSaveFailure?.let { throw it }
    }

    override suspend fun loadDraft(id: String): EmergencyRequestDraft? = latestDraft?.takeIf { it.id == id }

    override suspend fun loadLatestDraft(): EmergencyRequestDraft? = latestDraft

    override suspend fun deleteDraft(id: String) {
        deletedDraftIds += id
        if (latestDraft?.id == id) latestDraft = null
    }

    override suspend fun submit(draft: EmergencyRequestDraft): SubmitResult {
        submitCalls++
        submissionEvents += "submit"
        return submitGate?.await() ?: submitResult
    }

    override suspend fun contactSelectedDonors(requestId: String, donorIds: List<String>): SubmitResult {
        contactCalls++
        lastContactedDonors = donorIds
        val result = contactGate?.await() ?: contactResult
        return when (result) {
            is SubmitResult.ContactRequested -> {
                contacts =
                    (contacts.map { it.donorId to it } + donorIds.map { it to RequesterContact(it, it, "pending") })
                        .associate { it.first to it.second }
                        .values
                        .toList()
                SubmitResult.ContactRequested(requestId, donorIds)
            }
            else -> result
        }
    }

    override suspend fun loadEditableRequest(requestId: String): EmergencyRequestDraft? = editableRequestGate?.await() ?: editableDraft

    override suspend fun editRequest(requestId: String, draft: EmergencyRequestDraft): SubmitResult {
        editCalls++
        lastEditedRequestId = requestId
        return editGate?.await() ?: editResult
    }

    override suspend fun repostRequest(requestId: String): SubmitResult {
        repostCalls++
        lastRepostedRequestId = requestId
        return repostResult
    }

    override suspend fun sendManualBroadcast(requestId: String): SubmitResult = SubmitResult.MatchingStarted(requestId)

    override suspend fun cancelRequest(requestId: String): SubmitResult = SubmitResult.Cancelled(requestId)

    override suspend fun fulfillRequest(requestId: String): SubmitResult = SubmitResult.Fulfilled(requestId)

    override suspend fun refreshContacts(requestId: String): List<RequesterContact> {
        contactsFailure?.let { throw it }
        return contacts
    }

    override suspend fun refreshMatches(requestId: String): List<DiscoveredDonor> {
        lastMatchesRequestId = requestId
        return matches
    }

    override suspend fun findNearbyFacilities(
        latitude: Double,
        longitude: Double,
    ): List<NearbyFacility> = nearbyFacilities

    override suspend fun updateContactStatus(
        requestId: String,
        donorId: String,
        status: String,
    ): RequesterContact = RequesterContact(
        donorId,
        "Donor",
        status,
    )

    override suspend fun reportContact(requestId: String, donorId: String, reason: String): String = "reported"

    override suspend fun blockContact(requestId: String, donorId: String): String = "blocked"

    override fun observeActiveRequest(): Flow<ActiveRequestSnapshot?> = activeRequestFlow

    override fun observeRequestHistory(): Flow<List<ActiveRequestSnapshot>> = flowOf(emptyList())

    override suspend fun refreshRequestHistory(): List<RequestHistoryItem> {
        historyRefreshCalls++
        historyFailure?.let { throw it }
        return history
    }

    override suspend fun refreshActiveRequest(requestId: String): ActiveRequestSnapshot? {
        lastRefreshedActiveRequestId = requestId
        activeRequestFailure?.let { throw it }
        return activeRequest
    }
}
