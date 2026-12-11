package com.lifelink.app.feature.emergencyrequest

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.google.gson.JsonParseException
import com.lifelink.app.domain.ActiveRequestSnapshot
import com.lifelink.app.domain.ActiveRequestStatus
import com.lifelink.app.domain.DiscoveredDonor
import com.lifelink.app.domain.EmergencyRequestDraft
import com.lifelink.app.domain.EmergencyRequestRepository
import com.lifelink.app.domain.Facility
import com.lifelink.app.domain.NearbyFacility
import com.lifelink.app.domain.RequestHistoryItem
import com.lifelink.app.domain.RequestLocationSource
import com.lifelink.app.domain.RequestStep
import com.lifelink.app.domain.RequesterContact
import com.lifelink.app.domain.SubmitResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.IOException

sealed interface SubmissionState {
    data object Idle : SubmissionState

    data object Saving : SubmissionState

    data object Submitting : SubmissionState

    data class Matching(val requestId: String) : SubmissionState

    data class ManualFallback(val requestId: String, val reason: String) : SubmissionState

    data class QueuedOffline(val draftId: String) : SubmissionState

    data class Error(val message: String, val retryable: Boolean = false) : SubmissionState
}

data class EmergencyRequestUiState(
    val draft: EmergencyRequestDraft = EmergencyRequestDraft(),
    val step: RequestStep = RequestStep.BLOOD_NEED,
    val submission: SubmissionState = SubmissionState.Idle,
    val criticalConfirmationVisible: Boolean = false,
    val draftSaved: Boolean = false,
    val draftSavedManually: Boolean = false,
    val activeRequest: ActiveRequestSnapshot? = null,
    val statusRefreshing: Boolean = false,
    val resultsRequestId: String? = null,
    val discoveredDonors: List<DiscoveredDonor> = emptyList(),
    val matchesRefreshing: Boolean = false,
    val matchesError: String? = null,
    val selectedDonorIds: Set<String> = emptySet(),
    val contactRequestSent: Boolean = false,
    val contactSubmissionInFlight: Boolean = false,
    val contacts: List<RequesterContact> = emptyList(),
    val contactsRefreshing: Boolean = false,
    val contactsError: String? = null,
    val contactActionInFlightDonorId: String? = null,
    val requestHistory: List<RequestHistoryItem> = emptyList(),
    val historyRefreshing: Boolean = false,
    val historyLoaded: Boolean = false,
    val historyError: String? = null,
    val cancelCompleted: Boolean = false,
    val nearbyFacilities: List<NearbyFacility> = emptyList(),
    val nearbyFacilitiesLoading: Boolean = false,
    val nearbyFacilitiesError: String? = null,
    val editDraft: EmergencyRequestDraft? = null,
    val editTargetRequestId: String? = null,
    val editLoading: Boolean = false,
    val editSaving: Boolean = false,
    val editError: String? = null,
    val repostInFlight: Boolean = false,
) {
    val hasActiveRequest: Boolean
        get() = activeRequest?.let { !it.isTerminal } ?: requestHistory.any { request ->
            request.status !in setOf(
                ActiveRequestStatus.FULFILLED,
                ActiveRequestStatus.EXPIRED,
                ActiveRequestStatus.CANCELLED,
            )
        }
}

sealed interface EmergencyRequestAction {
    data class UpdateDraft(val update: (EmergencyRequestDraft) -> EmergencyRequestDraft) : EmergencyRequestAction

    data object Continue : EmergencyRequestAction

    data object Back : EmergencyRequestAction

    data class EditStep(val step: RequestStep) : EmergencyRequestAction

    data object SaveDraft : EmergencyRequestAction

    data object DraftSaveHandled : EmergencyRequestAction

    data object SubmissionHandled : EmergencyRequestAction

    data object Submit : EmergencyRequestAction

    data object ConfirmCriticalSubmit : EmergencyRequestAction

    data object DismissCriticalSubmit : EmergencyRequestAction

    data object SendManualBroadcast : EmergencyRequestAction

    data object RefreshStatus : EmergencyRequestAction

    data class OpenRequest(val requestId: String) : EmergencyRequestAction

    data class ShowContactResults(val requestId: String) : EmergencyRequestAction

    data class RefreshContacts(val requestId: String) : EmergencyRequestAction

    data object RefreshHistory : EmergencyRequestAction

    data object CancelRequest : EmergencyRequestAction

    data object CancelHandled : EmergencyRequestAction

    data object FulfillRequest : EmergencyRequestAction

    data object PrepareEditRequest : EmergencyRequestAction

    data class UpdateEditDraft(val update: (EmergencyRequestDraft) -> EmergencyRequestDraft) : EmergencyRequestAction

    data object SaveEditRequest : EmergencyRequestAction

    data object DismissEditRequest : EmergencyRequestAction

    data class RepostRequest(val requestId: String) : EmergencyRequestAction

    data object Retry : EmergencyRequestAction

    data class ToggleDonorSelection(val donorId: String) : EmergencyRequestAction

    data object ContactSelectedDonors : EmergencyRequestAction

    data class UpdateContactStatus(val donorId: String, val status: String) : EmergencyRequestAction

    data class ReportContact(val donorId: String, val reason: String = "") : EmergencyRequestAction

    data class BlockContact(val donorId: String) : EmergencyRequestAction

    data class SetGpsLocation(
        val latitude: Double,
        val longitude: Double,
        val precisionMeters: Int,
        val source: RequestLocationSource = RequestLocationSource.UNKNOWN,
    ) : EmergencyRequestAction

    data class LoadNearbyFacilities(val latitude: Double, val longitude: Double) : EmergencyRequestAction

    data class SelectNearbyFacility(val facility: NearbyFacility) : EmergencyRequestAction
}

class EmergencyRequestViewModel(
    private val repository: EmergencyRequestRepository,
    private val enablePolling: Boolean = true,
    private val durableWriteLauncher: ((suspend () -> Unit) -> Unit)? = null,
) : ViewModel() {
    private val _uiState = MutableStateFlow(EmergencyRequestUiState())
    val uiState: StateFlow<EmergencyRequestUiState> = _uiState.asStateFlow()
    private var draftSaveJob: Job? = null
    private var historyRefreshJob: Job? = null
    private var pollJob: Job? = null
    private var nearbyFacilitiesJob: Job? = null

    private fun launchDurableWrite(block: suspend () -> Unit) {
        val launcher = durableWriteLauncher
        if (launcher != null) {
            launcher(block)
        } else {
            viewModelScope.launch { block() }
        }
    }

    /**
     * Wires up the active-request/history observers and, when [enablePolling] is
     * true, starts the background status/contact poll, keeping its [Job] in
     * [pollJob] so it can be cancelled (e.g. on cancel or [onCleared]).
     */
    init {
        val initialDraft = _uiState.value.draft
        viewModelScope.launch {
            val active = repository.observeActiveRequest().first()
            if (active == null || active.isTerminal) {
                val savedDraft = repository.loadLatestDraft()
                if (savedDraft != null && _uiState.value.draft == initialDraft) {
                    _uiState.update { it.copy(draft = savedDraft, draftSaved = true) }
                }
            }
        }
        viewModelScope.launch {
            repository.observeActiveRequest().collect { active ->
                _uiState.update { state ->
                    if (state.activeRequest?.requestId == active?.requestId) {
                        state.copy(activeRequest = active)
                    } else {
                        state.copy(
                            activeRequest = active,
                            editTargetRequestId = null,
                            editDraft = null,
                            editLoading = false,
                            editSaving = false,
                            editError = null,
                        )
                    }
                }
            }
        }
        viewModelScope.launch {
            repository.observeRequestHistory().collect { history ->
                _uiState.update { state ->
                    if (state.requestHistory.isNotEmpty()) {
                        state
                    } else {
                        state.copy(
                            requestHistory =
                            history.map { snapshot ->
                                RequestHistoryItem(
                                    requestId = snapshot.requestId,
                                    status = snapshot.status,
                                    notificationsCreated = snapshot.notificationsCreated,
                                    matchesResponded = snapshot.matchesResponded,
                                )
                            },
                        )
                    }
                }
            }
        }
        refreshHistory()
        ensurePolling()
    }

    private fun ensurePolling() {
        if (!enablePolling || pollJob?.isActive == true) return
        pollJob = viewModelScope.launch {
            while (true) {
                delay(30_000)
                val current = _uiState.value.activeRequest
                if (current != null && !current.isTerminal) {
                    runCatching { repository.refreshActiveRequest(current.requestId) }
                    refreshContacts(current.requestId, adopt = false)
                }
            }
        }
    }

    @Suppress("LongMethod", "CyclomaticComplexMethod")
    fun onAction(action: EmergencyRequestAction) {
        when (action) {
            is EmergencyRequestAction.UpdateDraft -> updateDraft(action.update)
            EmergencyRequestAction.Continue -> continueStep()
            EmergencyRequestAction.Back -> back()
            is EmergencyRequestAction.EditStep -> _uiState.update { it.copy(step = action.step) }
            EmergencyRequestAction.SaveDraft -> saveDraft(manual = true)
            EmergencyRequestAction.DraftSaveHandled -> _uiState.update { it.copy(draftSavedManually = false) }
            EmergencyRequestAction.SubmissionHandled -> finishSubmission()
            EmergencyRequestAction.Submit -> requestSubmit()
            EmergencyRequestAction.ConfirmCriticalSubmit -> {
                _uiState.update { it.copy(criticalConfirmationVisible = false) }
                submit()
            }
            EmergencyRequestAction.DismissCriticalSubmit -> _uiState.update { it.copy(criticalConfirmationVisible = false) }
            EmergencyRequestAction.SendManualBroadcast -> sendManualBroadcast()
            EmergencyRequestAction.RefreshStatus -> refreshStatus()
            is EmergencyRequestAction.OpenRequest -> openRequest(action.requestId)
            is EmergencyRequestAction.ShowContactResults -> showContactResults(action.requestId)
            is EmergencyRequestAction.RefreshContacts -> refreshContacts(action.requestId, adopt = true)
            EmergencyRequestAction.RefreshHistory -> refreshHistory()
            EmergencyRequestAction.CancelRequest -> cancelRequest()
            EmergencyRequestAction.CancelHandled -> _uiState.update { it.copy(cancelCompleted = false) }
            EmergencyRequestAction.FulfillRequest -> fulfillRequest()
            EmergencyRequestAction.PrepareEditRequest -> prepareEditRequest()
            is EmergencyRequestAction.UpdateEditDraft -> updateEditDraft(action.update)
            EmergencyRequestAction.SaveEditRequest -> saveEditRequest()
            EmergencyRequestAction.DismissEditRequest -> _uiState.update { it.copy(editDraft = null, editError = null) }
            is EmergencyRequestAction.RepostRequest -> repostRequest(action.requestId)
            EmergencyRequestAction.Retry -> if ((_uiState.value.submission as? SubmissionState.Error)?.retryable == true) submit()
            is EmergencyRequestAction.ToggleDonorSelection -> toggleDonor(action.donorId)
            EmergencyRequestAction.ContactSelectedDonors -> contactSelectedDonors()
            is EmergencyRequestAction.UpdateContactStatus -> updateContactStatus(action.donorId, action.status)
            is EmergencyRequestAction.ReportContact ->
                moderateContact(
                    action.donorId,
                ) { requestId, donorId -> repository.reportContact(requestId, donorId, action.reason) }
            is EmergencyRequestAction.BlockContact ->
                moderateContact(
                    action.donorId,
                ) { requestId, donorId -> repository.blockContact(requestId, donorId) }
            is EmergencyRequestAction.SetGpsLocation -> {
                _uiState.update { it.copy(nearbyFacilities = emptyList(), nearbyFacilitiesError = null) }
                updateDraft {
                    it.copy(
                        requesterLatitude = action.latitude,
                        requesterLongitude = action.longitude,
                        locationPrecisionMeters = action.precisionMeters,
                        locationSource = action.source,
                        facility = null,
                    )
                }
            }
            is EmergencyRequestAction.LoadNearbyFacilities -> loadNearbyFacilities(action.latitude, action.longitude)
            is EmergencyRequestAction.SelectNearbyFacility ->
                updateDraft {
                    it.copy(
                        facility = Facility(
                            id = action.facility.id,
                            name = action.facility.name,
                            area = action.facility.area ?: "Nearby area",
                            verified = false,
                        ),
                    )
                }
        }
    }

    private fun prepareEditRequest() {
        val requestId = _uiState.value.activeRequest?.requestId ?: return
        if (_uiState.value.editLoading || _uiState.value.editSaving) return
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    editTargetRequestId = requestId,
                    editDraft = null,
                    editLoading = true,
                    editError = null,
                )
            }
            try {
                val draft = repository.loadEditableRequest(requestId)
                _uiState.update { state ->
                    if (state.editTargetRequestId != requestId || state.activeRequest?.requestId != requestId) {
                        state
                    } else if (draft == null) {
                        state.copy(editLoading = false, editError = "This request is no longer eligible for editing.")
                    } else {
                        state.copy(editDraft = draft, editLoading = false, editError = null)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: IOException) {
                showEditLoadError(requestId, error)
            } catch (error: JsonParseException) {
                showEditLoadError(requestId, error)
            } catch (error: IllegalArgumentException) {
                showEditLoadError(requestId, error)
            }
        }
    }

    private fun showEditLoadError(requestId: String, error: Throwable) {
        _uiState.update { state ->
            if (state.editTargetRequestId != requestId || state.activeRequest?.requestId != requestId) {
                state
            } else {
                state.copy(
                    editLoading = false,
                    editError = error.message ?: "Request details could not be loaded. Refresh and retry.",
                )
            }
        }
    }

    private fun updateEditDraft(update: (EmergencyRequestDraft) -> EmergencyRequestDraft) {
        _uiState.update { state ->
            if (state.editTargetRequestId != state.activeRequest?.requestId) {
                state
            } else {
                state.copy(editDraft = state.editDraft?.let(update), editError = null)
            }
        }
    }

    private fun saveEditRequest() {
        val state = _uiState.value
        val request = state.activeRequest ?: return
        if (state.editTargetRequestId != request.requestId) {
            _uiState.update {
                it.copy(editError = "The request changed while its edit details were loading. Reopen the editor.")
            }
            return
        }
        val draft = state.editDraft ?: return
        val validationError = when {
            draft.units !in 1..20 -> "Enter between 1 and 20 units."
            !draft.typeUnknown && draft.bloodType == null ->
                "Select a blood type or choose unknown for manual review."
            else -> null
        }
        if (validationError != null) {
            _uiState.update { it.copy(editError = validationError) }
            return
        }
        launchDurableWrite {
            _uiState.update { current ->
                if (current.editTargetRequestId == request.requestId &&
                    current.activeRequest?.requestId == request.requestId
                ) {
                    current.copy(editSaving = true, editError = null)
                } else {
                    current
                }
            }
            val result = repository.editRequest(request.requestId, draft)
            applyEditResult(request.requestId, result)
        }
    }

    private suspend fun applyEditResult(requestId: String, result: SubmitResult) {
        when (result) {
            is SubmitResult.MatchingStarted -> applyMatchingEditResult(requestId, result)
            is SubmitResult.ManualFallback -> applyManualFallbackEditResult(requestId, result)
            is SubmitResult.Error -> updateEditFailure(requestId, result.message)
            else -> updateEditFailure(requestId, "The request update could not be confirmed.")
        }
    }

    private suspend fun applyMatchingEditResult(
        requestId: String,
        result: SubmitResult.MatchingStarted,
    ) {
        _uiState.update { state ->
            if (state.editTargetRequestId != requestId || state.activeRequest?.requestId != requestId) {
                state
            } else {
                state.copy(
                    editDraft = null,
                    editTargetRequestId = null,
                    editSaving = false,
                    editError = null,
                    submission = SubmissionState.Matching(result.requestId),
                    discoveredDonors = result.donors,
                    resultsRequestId = result.requestId,
                )
            }
        }
        if (_uiState.value.activeRequest?.requestId != requestId) return
        // The edit response is authoritative. A follow-up refresh may fail transiently.
        refreshAfterSuccessfulEdit(result.requestId)
        refreshHistory()
    }

    private suspend fun applyManualFallbackEditResult(
        requestId: String,
        result: SubmitResult.ManualFallback,
    ) {
        _uiState.update { state ->
            if (state.editTargetRequestId != requestId || state.activeRequest?.requestId != requestId) {
                state
            } else {
                state.copy(
                    editDraft = null,
                    editTargetRequestId = null,
                    editSaving = false,
                    editError = null,
                    submission = SubmissionState.ManualFallback(result.requestId, result.reason),
                )
            }
        }
        if (_uiState.value.activeRequest?.requestId != requestId) return
        // The edit response is authoritative. A follow-up refresh may fail transiently.
        refreshAfterSuccessfulEdit(result.requestId)
        refreshHistory()
    }

    private suspend fun refreshAfterSuccessfulEdit(requestId: String) {
        try {
            repository.refreshActiveRequest(requestId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The mutation response is authoritative; a transient follow-up read
            // must not turn a successful edit into a reported failure.
        }
    }

    private fun updateEditFailure(requestId: String, message: String) {
        _uiState.update { state ->
            if (state.editTargetRequestId != requestId || state.activeRequest?.requestId != requestId) {
                state
            } else {
                state.copy(editSaving = false, editError = message)
            }
        }
    }

    private fun repostRequest(requestId: String) {
        val request = _uiState.value.requestHistory.firstOrNull { it.requestId == requestId }
            ?: _uiState.value.activeRequest?.takeIf { it.requestId == requestId }?.let {
                RequestHistoryItem(requestId = it.requestId, status = it.status)
            }
            ?: return
        if (request.status !in setOf(ActiveRequestStatus.CANCELLED, ActiveRequestStatus.EXPIRED)) return
        if (_uiState.value.repostInFlight) return
        launchDurableWrite {
            _uiState.update { it.copy(repostInFlight = true, editError = null) }
            when (val result = repository.repostRequest(requestId)) {
                is SubmitResult.MatchingStarted -> {
                    _uiState.update {
                        it.copy(
                            repostInFlight = false,
                            submission = SubmissionState.Matching(result.requestId),
                            resultsRequestId = result.requestId,
                            discoveredDonors = result.donors,
                            contacts = emptyList(),
                            selectedDonorIds = emptySet(),
                            contactRequestSent = false,
                            contactSubmissionInFlight = false,
                            contactsRefreshing = false,
                            contactsError = null,
                            contactActionInFlightDonorId = null,
                        )
                    }
                    refreshHistory()
                    ensurePolling()
                }
                is SubmitResult.ManualFallback -> {
                    _uiState.update {
                        it.copy(
                            repostInFlight = false,
                            submission = SubmissionState.ManualFallback(result.requestId, result.reason),
                            resultsRequestId = result.requestId,
                            contacts = emptyList(),
                            selectedDonorIds = emptySet(),
                            contactRequestSent = false,
                            contactSubmissionInFlight = false,
                            contactsRefreshing = false,
                            contactsError = null,
                            contactActionInFlightDonorId = null,
                        )
                    }
                    refreshHistory()
                    ensurePolling()
                }
                is SubmitResult.Error -> _uiState.update {
                    it.copy(repostInFlight = false, editError = result.message)
                }
                else -> _uiState.update {
                    it.copy(repostInFlight = false, editError = "The repost could not be confirmed.")
                }
            }
        }
    }

    private fun updateDraft(update: (EmergencyRequestDraft) -> EmergencyRequestDraft) {
        if (isDraftLocked()) return
        _uiState.update {
            it.copy(
                draft = update(it.draft),
                draftSaved = false,
                draftSavedManually = false,
                submission = SubmissionState.Idle,
            )
        }
        draftSaveJob?.cancel()
        draftSaveJob =
            viewModelScope.launch {
                delay(500)
                saveDraft()
            }
    }

    private fun isDraftLocked(): Boolean =
        _uiState.value.submission.let { it is SubmissionState.Submitting || it is SubmissionState.QueuedOffline }

    private fun loadNearbyFacilities(latitude: Double, longitude: Double) {
        nearbyFacilitiesJob?.cancel()
        nearbyFacilitiesJob =
            viewModelScope.launch {
                _uiState.update { it.copy(nearbyFacilitiesLoading = true, nearbyFacilitiesError = null) }
                runCatching { repository.findNearbyFacilities(latitude, longitude) }
                    .onSuccess { facilities ->
                        val nearestFirst = facilities.sortedBy { facility -> facility.distanceKm }
                        _uiState.update { current ->
                            if (
                                current.draft.requesterLatitude != latitude ||
                                current.draft.requesterLongitude != longitude
                            ) {
                                current.copy(nearbyFacilitiesLoading = false)
                            } else {
                                val suggestedFacility = current.draft.facility ?: nearestFirst.firstOrNull()?.let { nearest ->
                                    Facility(
                                        id = nearest.id,
                                        name = nearest.name,
                                        area = nearest.area ?: "Nearby area",
                                        verified = false,
                                    )
                                }
                                current.copy(
                                    nearbyFacilities = nearestFirst,
                                    nearbyFacilitiesLoading = false,
                                    draft = current.draft.copy(facility = suggestedFacility),
                                )
                            }
                        }
                    }.onFailure { error ->
                        if (error is CancellationException) throw error
                        _uiState.update {
                            it.copy(
                                nearbyFacilitiesLoading = false,
                                nearbyFacilitiesError =
                                "Nearby facilities could not be loaded. You can retry or continue without selecting one.",
                            )
                        }
                    }
            }
    }

    private fun continueStep() {
        val state = _uiState.value
        if (validateStep(state.step, state.draft) != null) {
            _uiState.update { it.copy(submission = SubmissionState.Error(validateStep(state.step, state.draft)!!)) }
            return
        }
        val next = RequestStep.entries.getOrNull(state.step.index + 1) ?: return
        _uiState.update { it.copy(step = next, submission = SubmissionState.Idle) }
    }

    private fun back() {
        val previous = RequestStep.entries.getOrNull(_uiState.value.step.index - 1)
        if (previous != null) _uiState.update { it.copy(step = previous) }
    }

    private fun requestSubmit() {
        val state = _uiState.value
        val error = validateFullDraft(state.draft)
        if (error != null) {
            _uiState.update { it.copy(submission = SubmissionState.Error(error)) }
        } else if (state.draft.urgency == com.lifelink.app.domain.Urgency.CRITICAL) {
            _uiState.update { it.copy(criticalConfirmationVisible = true) }
        } else {
            submit()
        }
    }

    private fun saveDraft(manual: Boolean = false) {
        if (isDraftLocked()) return
        val draft = _uiState.value.draft
        viewModelScope.launch {
            _uiState.update { it.copy(submission = SubmissionState.Saving) }
            runCatching { repository.saveDraft(draft) }
                .onSuccess {
                    _uiState.update { state ->
                        state.copy(
                            draftSaved = true,
                            draftSavedManually = manual,
                            submission = if (state.submission is SubmissionState.Saving) SubmissionState.Idle else state.submission,
                        )
                    }
                }.onFailure {
                    _uiState.update { state ->
                        if (state.submission is SubmissionState.Saving) {
                            state.copy(submission = SubmissionState.Error("Draft could not be saved on this device. Please try again."))
                        } else {
                            state
                        }
                    }
                }
        }
    }

    private fun submit() {
        // Atomically claim the submission before launching the coroutine. A fast
        // double tap (or repeated UI action in the same frame) must not start two
        // network requests for the same emergency draft.
        val current = _uiState.value
        if (current.submission is SubmissionState.Submitting) return
        if (!_uiState.compareAndSet(current, current.copy(submission = SubmissionState.Submitting))) return

        draftSaveJob?.cancel()
        val draft = current.draft
        viewModelScope.launch {
            val result = try {
                // Persist the exact payload before any network side effect. The
                // debounced autosave may still be pending when the user submits.
                repository.saveDraft(draft)
                repository.submit(draft)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                SubmitResult.Error("Your request could not be saved safely on this device, so it was not submitted.")
            }
            handleSubmitResult(draft, result)
        }
    }

    /** Applies the repository result to the request wizard and its contact state. */
    private suspend fun handleSubmitResult(draft: EmergencyRequestDraft, result: SubmitResult) {
        when (result) {
            is SubmitResult.MatchingStarted -> {
                runCatching { repository.deleteDraft(draft.id) }
                // Do not keep the submit button spinning while the optional contacts refresh waits on the API.
                _uiState.update {
                    it.copy(
                        step = RequestStep.REVIEW,
                        submission = SubmissionState.Matching(result.requestId),
                        resultsRequestId = result.requestId,
                        discoveredDonors = result.donors,
                        matchesRefreshing = false,
                        matchesError = null,
                        selectedDonorIds = emptySet(),
                        contactRequestSent = false,
                        contacts = emptyList(),
                        contactsRefreshing = false,
                        contactsError = null,
                    )
                }
                refreshContacts(result.requestId)
            }
            is SubmitResult.ContactRequested -> _uiState.update { it.copy(contactRequestSent = true) }
            is SubmitResult.ContactRequestUncertain ->
                _uiState.update {
                    it.copy(contactsError = "The server response was empty; contact status could not be confirmed yet.")
                }
            is SubmitResult.ManualFallback -> {
                runCatching { repository.deleteDraft(draft.id) }
                _uiState.update {
                    it.copy(
                        submission = SubmissionState.ManualFallback(result.requestId, result.reason),
                    )
                }
            }
            is SubmitResult.Cancelled -> _uiState.update { it.copy(submission = SubmissionState.Idle) }
            is SubmitResult.Fulfilled -> _uiState.update { it.copy(submission = SubmissionState.Idle) }
            is SubmitResult.OfflineQueued -> _uiState.update { it.copy(submission = SubmissionState.QueuedOffline(result.draftId)) }
            is SubmitResult.Error -> {
                if (result.conflict) {
                    // A terminal local snapshot can be stale. Let the server's
                    // refreshed history determine whether an active request exists.
                    _uiState.update { it.copy(activeRequest = null, historyError = null) }
                    refreshHistory()
                }
                _uiState.update {
                    it.copy(
                        historyError = if (result.conflict) null else it.historyError,
                        submission = SubmissionState.Error(result.message, result.retryable),
                    )
                }
            }
        }
    }

    private fun sendManualBroadcast() {
        val fallback = _uiState.value.submission as? SubmissionState.ManualFallback ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(submission = SubmissionState.Submitting) }
            when (val result = repository.sendManualBroadcast(fallback.requestId)) {
                is SubmitResult.MatchingStarted -> _uiState.update { it.copy(submission = SubmissionState.Matching(result.requestId)) }
                is SubmitResult.ContactRequested -> _uiState.update { it.copy(contactRequestSent = true) }
                is SubmitResult.ContactRequestUncertain ->
                    _uiState.update {
                        it.copy(contactsError = "The server response was empty; contact status could not be confirmed yet.")
                    }
                is SubmitResult.Error -> _uiState.update { it.copy(contactsError = result.message) }
                is SubmitResult.ManualFallback ->
                    _uiState.update {
                        it.copy(
                            submission = SubmissionState.ManualFallback(result.requestId, result.reason),
                        )
                    }
                is SubmitResult.Cancelled -> _uiState.update { it.copy(submission = SubmissionState.Idle) }
                is SubmitResult.Fulfilled -> _uiState.update { it.copy(submission = SubmissionState.Idle) }
                is SubmitResult.OfflineQueued ->
                    _uiState.update {
                        it.copy(
                            submission = SubmissionState.Error("You’re offline. No broadcast was sent."),
                        )
                    }
            }
        }
    }

    private fun toggleDonor(donorId: String) {
        if (_uiState.value.contactSubmissionInFlight) return
        _uiState.update { state ->
            val next = state.selectedDonorIds.toMutableSet().apply { if (!add(donorId)) remove(donorId) }
            state.copy(selectedDonorIds = next, contactRequestSent = false)
        }
    }

    private fun contactSelectedDonors() {
        val state = _uiState.value
        val requestId = (state.submission as? SubmissionState.Matching)?.requestId ?: return
        if (state.selectedDonorIds.isEmpty()) return
        val alreadyContacted = state.contacts.mapTo(mutableSetOf()) { it.donorId }
        val donorIds = state.selectedDonorIds.filterNot { it in alreadyContacted }
        if (donorIds.isEmpty() || state.contactSubmissionInFlight) return
        if (!_uiState.compareAndSet(state, state.copy(contactSubmissionInFlight = true, contactsError = null))) return
        viewModelScope.launch {
            try {
                when (val result = repository.contactSelectedDonors(requestId, donorIds)) {
                    is SubmitResult.ContactRequested ->
                        refreshAfterContactRequest(
                            requestId,
                            donorIds,
                            result.donorIds,
                            uncertain = false,
                        )
                    is SubmitResult.ContactRequestUncertain ->
                        refreshAfterContactRequest(
                            requestId,
                            donorIds,
                            result.donorIds,
                            uncertain = true,
                        )
                    is SubmitResult.Error -> _uiState.update { state ->
                        if (state.resultsRequestId == requestId) {
                            state.copy(contactsError = result.message)
                        } else {
                            state
                        }
                    }
                    else -> Unit
                }
            } finally {
                _uiState.update { it.copy(contactSubmissionInFlight = false) }
            }
        }
    }

    private suspend fun refreshAfterContactRequest(
        requestId: String,
        requestedDonorIds: List<String>,
        responseDonorIds: List<String>,
        uncertain: Boolean,
    ) {
        val current = _uiState.value
        if (current.resultsRequestId != requestId) return

        val donorIds = (responseDonorIds.ifEmpty { requestedDonorIds }).distinct()
        val optimisticContacts =
            if (uncertain) {
                emptyList()
            } else {
                donorIds.map { id ->
                    current.contacts.firstOrNull { it.donorId == id } ?: RequesterContact(
                        donorId = id,
                        displayName = current.discoveredDonors.firstOrNull { it.donorId == id }?.displayName ?: "Selected donor",
                        status = "pending",
                    )
                }
            }
        _uiState.update { state ->
            if (state.resultsRequestId != requestId) {
                state
            } else {
                state.copy(
                    contactRequestSent = state.contactRequestSent || (!uncertain && donorIds.isNotEmpty()),
                    contacts = mergeContacts(state.contacts, optimisticContacts),
                    contactsRefreshing = true,
                    contactsError = if (uncertain) "The server response was empty; checking contact status before you retry." else null,
                )
            }
        }

        val refreshed =
            try {
                repository.refreshContacts(requestId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        _uiState.update { state ->
            if (state.resultsRequestId != requestId) {
                state
            } else if (refreshed == null) {
                state.copy(
                    contacts = mergeContacts(state.contacts, optimisticContacts),
                    contactsRefreshing = false,
                    contactsError =
                    if (uncertain) {
                        "The server response was empty, so we could not confirm whether contact was sent. Check contact activity before retrying."
                    } else {
                        "The contact request was sent, but its latest status could not be loaded. Check again shortly."
                    },
                )
            } else {
                val contacts = mergeContacts(state.contacts, refreshed)
                val visibleDonorIds = contacts.mapTo(mutableSetOf()) { it.donorId }
                val confirmedIds = if (uncertain) donorIds.filter { it in visibleDonorIds }.toSet() else donorIds.toSet()
                state.copy(
                    contactRequestSent = state.contactRequestSent || confirmedIds.isNotEmpty(),
                    contacts = contacts,
                    selectedDonorIds = state.selectedDonorIds - confirmedIds,
                    contactsRefreshing = false,
                    contactsError =
                    if (uncertain && confirmedIds.isEmpty()) {
                        "The server response was empty and no new contact is visible yet. Check contact activity before retrying."
                    } else {
                        null
                    },
                )
            }
        }
    }

    private fun updateContactStatus(donorId: String, status: String) {
        val requestId =
            (_uiState.value.submission as? SubmissionState.Matching)?.requestId ?: _uiState.value.activeRequest?.requestId ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(contactActionInFlightDonorId = donorId) }
            runCatching { repository.updateContactStatus(requestId, donorId, status) }
                .onSuccess { updated ->
                    _uiState.update { state ->
                        state.copy(
                            contacts = state.contacts.map { if (it.donorId == donorId) updated else it },
                            contactActionInFlightDonorId = null,
                        )
                    }
                }.onFailure { error ->
                    _uiState.update {
                        it.copy(
                            contactActionInFlightDonorId = null,
                            submission = SubmissionState.Error(error.message ?: "Contact status could not be updated."),
                        )
                    }
                }
        }
    }

    private fun refreshStatus() {
        val requestId = _uiState.value.activeRequest?.requestId ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(statusRefreshing = true) }
            try {
                repository.refreshActiveRequest(requestId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _uiState.update {
                    it.copy(submission = SubmissionState.Error("Status could not be refreshed. Check your connection and retry."))
                }
            } finally {
                _uiState.update { it.copy(statusRefreshing = false) }
            }
            refreshContacts(requestId, adopt = false)
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun openRequest(requestId: String) {
        refreshContacts(requestId)
        viewModelScope.launch {
            _uiState.update { it.copy(statusRefreshing = true) }
            val result = try {
                Result.success(repository.refreshActiveRequest(requestId))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Result.failure(error)
            }
            val loaded = result.getOrNull()
            _uiState.update {
                it.copy(
                    statusRefreshing = false,
                    submission = when {
                        result.isFailure ->
                            SubmissionState.Error("This request could not be loaded. Check your connection and retry.")
                        loaded == null ->
                            SubmissionState.Error("This request is no longer available.")
                        else -> SubmissionState.Matching(requestId)
                    },
                )
            }
        }
    }

    private fun showContactResults(requestId: String) {
        val previous = _uiState.value
        val sameRequest = previous.resultsRequestId == requestId
        _uiState.update {
            it.copy(
                step = RequestStep.REVIEW,
                submission = SubmissionState.Matching(requestId),
                resultsRequestId = requestId,
                discoveredDonors = emptyList(),
                matchesRefreshing = true,
                matchesError = null,
                selectedDonorIds = emptySet(),
                contactRequestSent = sameRequest && it.contactRequestSent,
                contacts = if (sameRequest) it.contacts else emptyList(),
                contactsError = if (sameRequest) it.contactsError else null,
            )
        }
        viewModelScope.launch {
            try {
                val matches = repository.refreshMatches(requestId)
                _uiState.update { state ->
                    if (state.resultsRequestId == requestId) state.copy(discoveredDonors = matches, matchesError = null) else state
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _uiState.update { state ->
                    if (state.resultsRequestId ==
                        requestId
                    ) {
                        state.copy(matchesError = "Saved donor matches could not be loaded. Check your connection and retry.")
                    } else {
                        state
                    }
                }
            } finally {
                _uiState.update { state ->
                    if (state.resultsRequestId == requestId) state.copy(matchesRefreshing = false) else state
                }
            }
        }
        refreshContacts(requestId)
    }

    private fun refreshContacts(requestId: String, adopt: Boolean = true) {
        val currentRequestId = _uiState.value.resultsRequestId
        if (!adopt && currentRequestId != requestId) return
        val switchingRequest = currentRequestId != requestId
        _uiState.update { state ->
            state.copy(
                resultsRequestId = requestId,
                discoveredDonors = if (switchingRequest) emptyList() else state.discoveredDonors,
                selectedDonorIds = if (switchingRequest) emptySet() else state.selectedDonorIds,
                contactRequestSent = if (switchingRequest) false else state.contactRequestSent,
                contacts = if (switchingRequest) emptyList() else state.contacts,
                matchesError = if (switchingRequest) null else state.matchesError,
                contactsRefreshing = true,
                contactsError = null,
            )
        }
        viewModelScope.launch {
            try {
                val refreshed = repository.refreshContacts(requestId)
                _uiState.update { state ->
                    if (state.resultsRequestId != requestId) {
                        state
                    } else {
                        val contacts = mergeContacts(state.contacts, refreshed)
                        state.copy(
                            contacts = contacts,
                            selectedDonorIds = state.selectedDonorIds - contacts.map { it.donorId }.toSet(),
                            contactsRefreshing = false,
                            contactsError = null,
                        )
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _uiState.update { state ->
                    if (state.resultsRequestId == requestId) {
                        state.copy(
                            contactsRefreshing = false,
                            contactsError = "Contact activity could not be loaded. Check your connection and retry.",
                        )
                    } else {
                        state
                    }
                }
            }
        }
    }

    private fun mergeContacts(existing: List<RequesterContact>, latest: List<RequesterContact>): List<RequesterContact> {
        val contacts = linkedMapOf<String, RequesterContact>()
        (existing + latest).forEach { contacts[it.donorId] = it }
        return contacts.values.toList()
    }

    private fun moderateContact(donorId: String, action: suspend (String, String) -> String) {
        val requestId =
            (_uiState.value.submission as? SubmissionState.Matching)?.requestId ?: _uiState.value.activeRequest?.requestId ?: return
        viewModelScope.launch {
            runCatching { action(requestId, donorId) }
                .onSuccess { result ->
                    _uiState.update {
                        it.copy(
                            submission = SubmissionState.Error("Contact $result. Further contact is disabled until reviewed."),
                        )
                    }
                }.onFailure { error ->
                    _uiState.update {
                        it.copy(
                            submission =
                            SubmissionState.Error(
                                error.message ?: "Contact safety action could not be completed.",
                            ),
                        )
                    }
                }
        }
    }

    private fun refreshHistory() {
        if (historyRefreshJob?.isActive == true) return
        historyRefreshJob =
            viewModelScope.launch {
                _uiState.update { it.copy(historyRefreshing = true, historyError = null) }
                try {
                    val history = repository.refreshRequestHistory()
                    _uiState.update { it.copy(requestHistory = history, historyLoaded = true) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    _uiState.update {
                        it.copy(
                            historyLoaded = true,
                            historyError = "Couldn’t load your requests. Check your connection and try again.",
                        )
                    }
                } finally {
                    _uiState.update { it.copy(historyRefreshing = false) }
                }
            }
    }

    /**
     * Cancels the active request and, on success, stops the background donor
     * search poll and resets the wizard to a fresh draft so a new request can be
     * created immediately.
     */
    private fun cancelRequest() {
        val requestId = _uiState.value.activeRequest?.requestId ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(statusRefreshing = true) }
            when (val result = repository.cancelRequest(requestId)) {
                is SubmitResult.Cancelled -> {
                    runCatching { repository.deleteDraft(_uiState.value.draft.id) }
                    // Stop the background donor search: cancel the status/contact poll
                    // so the client no longer keeps looking for donors for a request
                    // that has been cancelled.
                    pollJob?.cancel()
                    // Reset the request flow to idle: drop the cancelled request's
                    // results/contacts and start a fresh draft so a new request can
                    // be created immediately. Without this the wizard kept the old
                    // draft (and its idempotency key), so a new submit returned the
                    // already-cancelled request.
                    _uiState.update {
                        it.copy(
                            statusRefreshing = false,
                            cancelCompleted = true,
                            submission = SubmissionState.Idle,
                            step = RequestStep.BLOOD_NEED,
                            draft = EmergencyRequestDraft(),
                            resultsRequestId = null,
                            discoveredDonors = emptyList(),
                            matchesRefreshing = false,
                            matchesError = null,
                            selectedDonorIds = emptySet(),
                            contactRequestSent = false,
                            contacts = emptyList(),
                            contactsRefreshing = false,
                            contactsError = null,
                        )
                    }
                    refreshHistory()
                }
                is SubmitResult.Error ->
                    _uiState.update {
                        it.copy(
                            statusRefreshing = false,
                            submission = SubmissionState.Error(result.message),
                        )
                    }
                else ->
                    _uiState.update {
                        it.copy(
                            statusRefreshing = false,
                            submission = SubmissionState.Error("Unexpected cancellation response."),
                        )
                    }
            }
        }
    }

    private fun fulfillRequest() {
        val requestId = _uiState.value.activeRequest?.requestId ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(statusRefreshing = true) }
            when (val result = repository.fulfillRequest(requestId)) {
                is SubmitResult.Fulfilled -> _uiState.update { it.copy(statusRefreshing = false) }
                is SubmitResult.Error ->
                    _uiState.update {
                        it.copy(
                            statusRefreshing = false,
                            submission = SubmissionState.Error(result.message),
                        )
                    }
                else ->
                    _uiState.update {
                        it.copy(
                            statusRefreshing = false,
                            submission = SubmissionState.Error("Unexpected fulfillment response."),
                        )
                    }
            }
        }
    }

    private fun finishSubmission() {
        _uiState.update { state ->
            state.copy(
                draft = EmergencyRequestDraft(),
                step = RequestStep.BLOOD_NEED,
                submission = SubmissionState.Idle,
                criticalConfirmationVisible = false,
                draftSaved = false,
                draftSavedManually = false,
                selectedDonorIds = emptySet(),
                contactRequestSent = false,
                contactSubmissionInFlight = false,
                contactActionInFlightDonorId = null,
            )
        }
        refreshHistory()
    }

    private fun validateStep(step: RequestStep, draft: EmergencyRequestDraft): String? = when (step) {
        RequestStep.BLOOD_NEED ->
            when {
                draft.bloodType == null -> "Select a blood type before continuing."
                draft.units !in 1..20 -> "Units must be between 1 and 20."
                else -> null
            }
        RequestStep.URGENCY -> if (draft.responseDeadline.isBlank()) "Choose a response deadline." else null
        RequestStep.LOCATION ->
            if (draft.requesterLatitude == null || draft.requesterLongitude == null) {
                "Capture your approximate location or move the map pin to the request area."
            } else {
                null
            }
        RequestStep.REVIEW ->
            when {
                !draft.genuineRequestConfirmed -> "Confirm this is a genuine blood request."
                !draft.sharingConsentConfirmed -> "Confirm that request details may be shared with eligible donors."
                else -> null
            }
    }

    private fun validateFullDraft(draft: EmergencyRequestDraft): String? = RequestStep.entries.firstNotNullOfOrNull {
        validateStep(
            it,
            draft,
        )
    }

    /** Cancels any in-flight draft-save and poll jobs when the ViewModel is destroyed. */
    override fun onCleared() {
        draftSaveJob?.cancel()
        pollJob?.cancel()
        super.onCleared()
    }
}

class EmergencyRequestViewModelFactory(
    private val repository: EmergencyRequestRepository,
    private val durableWriteLauncher: ((suspend () -> Unit) -> Unit)? = null,
) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass.isAssignableFrom(EmergencyRequestViewModel::class.java))
        return EmergencyRequestViewModel(repository, durableWriteLauncher = durableWriteLauncher) as T
    }
}
