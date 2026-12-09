package com.lifelink.app

import com.lifelink.app.data.remote.EmergencyRequestRequest
import com.lifelink.app.domain.ActiveRequestSnapshot
import com.lifelink.app.domain.DiscoveredDonor
import com.lifelink.app.domain.EmergencyRequestDraft
import com.lifelink.app.domain.Facility
import com.lifelink.app.domain.NearbyFacility
import com.lifelink.app.domain.RequestHistoryItem
import com.lifelink.app.domain.RequestLocationSource
import com.lifelink.app.domain.SubmitResult
import com.lifelink.app.feature.emergencyrequest.EmergencyRequestAction
import com.lifelink.app.feature.emergencyrequest.EmergencyRequestViewModel
import com.lifelink.app.feature.emergencyrequest.SubmissionState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

// Covers request history, validation, location metadata, and request lifecycle state.
@OptIn(ExperimentalCoroutinesApi::class)
class EmergencyRequestViewModelTest {
    private val facility = Facility("facility-1", "St. Luke’s Medical Center", "Quezon City")

    @Before
    fun setUpMainDispatcher() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDownMainDispatcher() {
        Dispatchers.resetMain()
    }

    @Test
    fun failed_history_load_is_visible_and_retry_restores_requests() = runTest {
        val repository = FakeRepository()
        repository.historyFailure = java.io.IOException("offline")
        val viewModel = EmergencyRequestViewModel(repository, enablePolling = false)
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.historyError != null)
        assertTrue(viewModel.uiState.value.historyLoaded)
        assertTrue(!viewModel.uiState.value.historyRefreshing)
        repository.historyFailure = null
        repository.history = listOf(
            RequestHistoryItem(
                "saved-request",
                com.lifelink.app.domain.ActiveRequestStatus.AWAITING_RESPONSES,
            ),
        )
        viewModel.onAction(EmergencyRequestAction.RefreshHistory)
        advanceUntilIdle()
        assertEquals(
            "saved-request",
            viewModel.uiState.value.requestHistory
                .single()
                .requestId,
        )
        assertEquals(null, viewModel.uiState.value.historyError)
        assertTrue(viewModel.uiState.value.historyLoaded)
        repository.historyFailure = java.io.IOException("offline again")
        viewModel.onAction(EmergencyRequestAction.RefreshHistory)
        advanceUntilIdle()
        assertEquals(
            "saved-request",
            viewModel.uiState.value.requestHistory
                .single()
                .requestId,
        )
        assertTrue(viewModel.uiState.value.historyError != null)
    }

    @Test
    fun latest_saved_draft_is_restored_when_no_active_request_exists() = runTest {
        val savedDraft = EmergencyRequestDraft(bloodType = com.lifelink.app.domain.BloodType.O_NEG, note = "saved note")
        val repository = FakeRepository().apply { latestDraft = savedDraft }
        val viewModel = EmergencyRequestViewModel(repository, enablePolling = false)
        advanceUntilIdle()

        assertEquals(savedDraft.id, viewModel.uiState.value.draft.id)
        assertEquals(com.lifelink.app.domain.BloodType.O_NEG, viewModel.uiState.value.draft.bloodType)
        assertEquals("saved note", viewModel.uiState.value.draft.note)
        assertTrue(viewModel.uiState.value.draftSaved)
    }

    @Test
    fun terminal_request_does_not_block_restoring_a_saved_draft() = runTest {
        val savedDraft = EmergencyRequestDraft(note = "unfinished after cancellation")
        val repository = FakeRepository().apply {
            latestDraft = savedDraft
            activeRequest = ActiveRequestSnapshot("old-request", com.lifelink.app.domain.ActiveRequestStatus.CANCELLED)
        }
        val viewModel = EmergencyRequestViewModel(repository, enablePolling = false)
        advanceUntilIdle()

        assertEquals(savedDraft.id, viewModel.uiState.value.draft.id)
        assertEquals("unfinished after cancellation", viewModel.uiState.value.draft.note)
    }

    @Test
    fun continue_without_blood_type_exposes_validation_error() = runTest {
        val viewModel = EmergencyRequestViewModel(FakeRepository(), enablePolling = false)
        viewModel.onAction(EmergencyRequestAction.Continue)
        assertTrue(viewModel.uiState.value.submission is SubmissionState.Error)
    }

    @Test
    fun requester_location_source_is_included_in_api_payload() {
        val request = EmergencyRequestRequest.from(
            EmergencyRequestDraft(
                requesterLatitude = 14.6466,
                requesterLongitude = 121.0437,
                locationSource = RequestLocationSource.MANUAL_PIN,
            ),
            requesterId = "user-1",
        )

        assertEquals("manual_pin", request.location.source)
    }

    @Test
    fun set_gps_location_keeps_the_reported_provider_category() = runTest {
        val viewModel = EmergencyRequestViewModel(FakeRepository(), enablePolling = false)
        viewModel.onAction(
            EmergencyRequestAction.SetGpsLocation(
                14.6466,
                121.0437,
                35,
                source = RequestLocationSource.FUSED,
            ),
        )
        advanceUntilIdle()

        assertEquals(RequestLocationSource.FUSED, viewModel.uiState.value.draft.locationSource)
    }

    @Test
    fun negative_blood_type_uses_api_ascii_hyphen() {
        val request =
            EmergencyRequestRequest.from(
                EmergencyRequestDraft(
                    bloodType = com.lifelink.app.domain.BloodType.O_NEG,
                    requesterLatitude = 14.6466,
                    requesterLongitude = 121.0437,
                ),
                requesterId = "user-1",
            )
        assertEquals("O-", request.bloodType)
    }

    @Test
    fun restored_active_history_blocks_submission_when_snapshot_is_missing() = runTest {
        val repository = FakeRepository().apply {
            history = listOf(
                RequestHistoryItem(
                    "restored-active",
                    com.lifelink.app.domain.ActiveRequestStatus.AWAITING_RESPONSES,
                ),
            )
        }
        val viewModel = EmergencyRequestViewModel(repository, enablePolling = false)
        advanceUntilIdle()

        assertTrue(viewModel.uiState.value.hasActiveRequest)
        viewModel.onAction(EmergencyRequestAction.Submit)
        advanceUntilIdle()

        assertEquals(0, repository.submitCalls)
    }

    @Test
    fun terminal_active_snapshot_overrides_stale_active_history() = runTest {
        val repository = FakeRepository().apply {
            activeRequest = ActiveRequestSnapshot(
                "cancelled-request",
                com.lifelink.app.domain.ActiveRequestStatus.CANCELLED,
            )
            history = listOf(
                RequestHistoryItem(
                    "cancelled-request",
                    com.lifelink.app.domain.ActiveRequestStatus.AWAITING_RESPONSES,
                ),
            )
        }
        val viewModel = EmergencyRequestViewModel(repository, enablePolling = false)
        advanceUntilIdle()

        assertTrue(!viewModel.uiState.value.hasActiveRequest)
    }

    @Test
    fun active_request_blocks_a_second_submission_before_network_call() = runTest {
        val repository = FakeRepository().apply {
            activeRequest = ActiveRequestSnapshot(
                "already-active",
                com.lifelink.app.domain.ActiveRequestStatus.AWAITING_RESPONSES,
            )
        }
        val viewModel = EmergencyRequestViewModel(repository, enablePolling = false)
        viewModel.onAction(
            EmergencyRequestAction.UpdateDraft {
                it.copy(
                    bloodType = com.lifelink.app.domain.BloodType.O_NEG,
                    facility = facility,
                    requesterLatitude = 14.6466,
                    requesterLongitude = 121.0437,
                    genuineRequestConfirmed = true,
                    sharingConsentConfirmed = true,
                )
            },
        )
        advanceUntilIdle()

        viewModel.onAction(EmergencyRequestAction.Submit)
        advanceUntilIdle()

        assertEquals(0, repository.submitCalls)
        val error = viewModel.uiState.value.submission as SubmissionState.Error
        assertTrue(error.message.contains("already have an active request"))
    }

    @Test
    fun repeated_contact_submit_actions_start_only_one_contact_request() = runTest {
        val repository = FakeRepository(SubmitResult.MatchingStarted("contact-request"))
        val contactGate = CompletableDeferred<SubmitResult>()
        repository.contactGate = contactGate
        val viewModel = EmergencyRequestViewModel(repository, enablePolling = false)
        viewModel.onAction(
            EmergencyRequestAction.UpdateDraft {
                it.copy(
                    bloodType = com.lifelink.app.domain.BloodType.O_NEG,
                    facility = facility,
                    requesterLatitude = 14.6466,
                    requesterLongitude = 121.0437,
                    genuineRequestConfirmed = true,
                    sharingConsentConfirmed = true,
                )
            },
        )
        viewModel.onAction(EmergencyRequestAction.Submit)
        advanceUntilIdle()
        viewModel.onAction(EmergencyRequestAction.ToggleDonorSelection("donor-1"))

        viewModel.onAction(EmergencyRequestAction.ContactSelectedDonors)
        viewModel.onAction(EmergencyRequestAction.ContactSelectedDonors)

        assertEquals(1, repository.contactCalls)
        assertTrue(viewModel.uiState.value.contactSubmissionInFlight)
        contactGate.complete(SubmitResult.ContactRequested("contact-request", listOf("donor-1")))
        advanceUntilIdle()
        assertTrue(!viewModel.uiState.value.contactSubmissionInFlight)
    }

    @Test
    fun contact_submission_error_does_not_turn_into_emergency_request_retry() = runTest {
        val repository = FakeRepository(SubmitResult.MatchingStarted("contact-error-request"))
        repository.contactResult = SubmitResult.Error("Could not send contact request")
        val viewModel = EmergencyRequestViewModel(repository, enablePolling = false)
        viewModel.onAction(
            EmergencyRequestAction.UpdateDraft {
                it.copy(
                    bloodType = com.lifelink.app.domain.BloodType.O_NEG,
                    facility = facility,
                    requesterLatitude = 14.6466,
                    requesterLongitude = 121.0437,
                    genuineRequestConfirmed = true,
                    sharingConsentConfirmed = true,
                )
            },
        )
        viewModel.onAction(EmergencyRequestAction.Submit)
        advanceUntilIdle()
        viewModel.onAction(EmergencyRequestAction.ToggleDonorSelection("donor-1"))

        viewModel.onAction(EmergencyRequestAction.ContactSelectedDonors)
        advanceUntilIdle()

        assertEquals(SubmissionState.Matching("contact-error-request"), viewModel.uiState.value.submission)
        assertEquals("Could not send contact request", viewModel.uiState.value.contactsError)
        assertTrue("failed contact selection remains available for retry", "donor-1" in viewModel.uiState.value.selectedDonorIds)
        assertEquals(1, repository.submitCalls)
    }

    @Test
    fun save_draft_calls_repository() = runTest {
        val repository = FakeRepository()
        val viewModel = EmergencyRequestViewModel(repository, enablePolling = false)
        viewModel.onAction(EmergencyRequestAction.SaveDraft)
        advanceUntilIdle()
        assertEquals(1, repository.savedDrafts)
        assertTrue(viewModel.uiState.value.draftSaved)
    }

    @Test
    fun requester_can_contact_an_additional_batch_without_resending_prior_donors() = runTest {
        val repository = FakeRepository(SubmitResult.MatchingStarted("req-2"))
        repository.contactResult = SubmitResult.ContactRequested("req-2", listOf("donor-1"))
        val viewModel = EmergencyRequestViewModel(repository, enablePolling = false)
        viewModel.onAction(
            EmergencyRequestAction.UpdateDraft {
                it.copy(
                    bloodType = com.lifelink.app.domain.BloodType.O_NEG,
                    facility = facility,
                    requesterLatitude = 14.6466,
                    requesterLongitude = 121.0437,
                    genuineRequestConfirmed = true,
                    sharingConsentConfirmed = true,
                )
            },
        )
        viewModel.onAction(EmergencyRequestAction.Submit)
        advanceUntilIdle()
        viewModel.onAction(EmergencyRequestAction.ToggleDonorSelection("donor-1"))
        viewModel.onAction(EmergencyRequestAction.ContactSelectedDonors)
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.contactRequestSent)
        assertEquals(listOf("donor-1"), repository.lastContactedDonors)
        assertTrue(
            viewModel.uiState.value.selectedDonorIds
                .isEmpty(),
        )

        viewModel.onAction(EmergencyRequestAction.ToggleDonorSelection("donor-1"))
        viewModel.onAction(EmergencyRequestAction.ToggleDonorSelection("donor-2"))
        viewModel.onAction(EmergencyRequestAction.ContactSelectedDonors)
        advanceUntilIdle()
        assertEquals(listOf("donor-2"), repository.lastContactedDonors)
        assertEquals(
            setOf("donor-1", "donor-2"),
            viewModel.uiState.value.contacts
                .map { it.donorId }
                .toSet(),
        )
    }

    @Test
    fun reopening_results_loads_matches_for_the_requested_request_id() = runTest {
        val repository = FakeRepository()
        repository.matches = listOf(DiscoveredDonor("donor-1", "Donor One", "O-", 2.0, 8, 0.9))
        val viewModel = EmergencyRequestViewModel(repository, enablePolling = false)

        viewModel.onAction(EmergencyRequestAction.ShowContactResults("saved-request"))
        advanceUntilIdle()

        assertEquals("saved-request", repository.lastMatchesRequestId)
        assertEquals(
            "donor-1",
            viewModel.uiState.value.discoveredDonors
                .single()
                .donorId,
        )
        assertEquals("saved-request", viewModel.uiState.value.resultsRequestId)
        assertEquals(null, viewModel.uiState.value.matchesError)
    }

    @Test
    fun acknowledged_contact_is_preserved_and_retry_clears_selection_after_refresh() = runTest {
        val repository = FakeRepository(SubmitResult.MatchingStarted("req-3"))
        repository.contactResult = SubmitResult.ContactRequested("req-3", listOf("donor-1"))
        val viewModel = EmergencyRequestViewModel(repository, enablePolling = false)
        viewModel.onAction(
            EmergencyRequestAction.UpdateDraft {
                it.copy(
                    bloodType = com.lifelink.app.domain.BloodType.O_NEG,
                    facility = facility,
                    requesterLatitude = 14.6466,
                    requesterLongitude = 121.0437,
                    genuineRequestConfirmed = true,
                    sharingConsentConfirmed = true,
                )
            },
        )
        viewModel.onAction(EmergencyRequestAction.Submit)
        advanceUntilIdle()
        repository.contactsFailure = java.io.IOException("temporary status failure")

        viewModel.onAction(EmergencyRequestAction.ToggleDonorSelection("donor-1"))
        viewModel.onAction(EmergencyRequestAction.ContactSelectedDonors)
        advanceUntilIdle()

        assertEquals(listOf("donor-1"), repository.lastContactedDonors)
        assertTrue(viewModel.uiState.value.contactRequestSent)
        assertEquals(
            "donor-1",
            viewModel.uiState.value.contacts
                .single()
                .donorId,
        )
        assertTrue(
            "confirmed selection remains available until refresh succeeds",
            "donor-1" in viewModel.uiState.value.selectedDonorIds,
        )
        assertTrue(viewModel.uiState.value.contactsError != null)

        repository.contactsFailure = null
        viewModel.onAction(EmergencyRequestAction.RefreshContacts("req-3"))
        advanceUntilIdle()

        assertTrue(
            viewModel.uiState.value.selectedDonorIds
                .isEmpty(),
        )
        assertEquals(
            "donor-1",
            viewModel.uiState.value.contacts
                .single()
                .donorId,
        )
        assertEquals(null, viewModel.uiState.value.contactsError)
    }

    @Test
    fun empty_contact_acknowledgment_checks_status_without_request_submission_error() = runTest {
        val repository = FakeRepository(SubmitResult.MatchingStarted("req-4"))
        repository.contactResult = SubmitResult.ContactRequestUncertain("req-4", listOf("donor-1"))
        val viewModel = EmergencyRequestViewModel(repository, enablePolling = false)
        viewModel.onAction(
            EmergencyRequestAction.UpdateDraft {
                it.copy(
                    bloodType = com.lifelink.app.domain.BloodType.O_NEG,
                    facility = facility,
                    requesterLatitude = 14.6466,
                    requesterLongitude = 121.0437,
                    genuineRequestConfirmed = true,
                    sharingConsentConfirmed = true,
                )
            },
        )
        viewModel.onAction(EmergencyRequestAction.Submit)
        advanceUntilIdle()

        viewModel.onAction(EmergencyRequestAction.ToggleDonorSelection("donor-1"))
        viewModel.onAction(EmergencyRequestAction.ContactSelectedDonors)
        advanceUntilIdle()

        assertEquals(SubmissionState.Matching("req-4"), viewModel.uiState.value.submission)
        assertTrue(!viewModel.uiState.value.contactRequestSent)
        assertTrue(
            viewModel.uiState.value.contactsError
                ?.contains("empty") == true,
        )
        assertTrue(
            "uncertain contacts stay selected until status confirms them",
            "donor-1" in viewModel.uiState.value.selectedDonorIds,
        )
    }

    @Test
    fun active_request_refresh_does_not_replace_another_open_results_request() = runTest {
        val repository =
            FakeRepository().apply {
                activeRequest = ActiveRequestSnapshot(
                    "active-request",
                    com.lifelink.app.domain.ActiveRequestStatus.MATCHING,
                )
            }
        val viewModel = EmergencyRequestViewModel(repository, enablePolling = false)
        advanceUntilIdle()
        viewModel.onAction(EmergencyRequestAction.ShowContactResults("open-results-request"))
        advanceUntilIdle()

        viewModel.onAction(EmergencyRequestAction.RefreshStatus)
        advanceUntilIdle()

        assertEquals("active-request", repository.lastRefreshedActiveRequestId)
        assertEquals("open-results-request", viewModel.uiState.value.resultsRequestId)
        assertEquals(SubmissionState.Matching("open-results-request"), viewModel.uiState.value.submission)
    }

    @Test
    fun cancelling_a_request_resets_the_flow_and_starts_a_fresh_draft() = runTest {
        val repository =
            FakeRepository().apply {
                activeRequest = ActiveRequestSnapshot(
                    "active-request",
                    com.lifelink.app.domain.ActiveRequestStatus.AWAITING_RESPONSES,
                )
            }
        val viewModel = EmergencyRequestViewModel(repository, enablePolling = false)
        advanceUntilIdle()
        viewModel.onAction(
            EmergencyRequestAction.UpdateDraft {
                it.copy(
                    bloodType = com.lifelink.app.domain.BloodType.O_NEG,
                    facility = facility,
                    requesterLatitude = 14.6466,
                    requesterLongitude = 121.0437,
                    genuineRequestConfirmed = true,
                    sharingConsentConfirmed = true,
                )
            },
        )
        val draftBeforeCancel = viewModel.uiState.value.draft.id

        viewModel.onAction(EmergencyRequestAction.CancelRequest)
        advanceUntilIdle()

        assertEquals(SubmissionState.Idle, viewModel.uiState.value.submission)
        assertEquals(com.lifelink.app.domain.RequestStep.BLOOD_NEED, viewModel.uiState.value.step)
        assertTrue(viewModel.uiState.value.cancelCompleted)
        assertEquals(null, viewModel.uiState.value.resultsRequestId)
        assertTrue(
            viewModel.uiState.value.discoveredDonors
                .isEmpty(),
        )
        assertTrue(
            viewModel.uiState.value.contacts
                .isEmpty(),
        )
        assertTrue(
            "a fresh draft id is generated so a new request is not the cancelled one",
            viewModel.uiState.value.draft.id != draftBeforeCancel,
        )
    }

    @Test
    fun nearby_facilities_are_sorted_and_selected_facility_is_marked_as_map_data() = runTest {
        val repository = FakeRepository().apply {
            nearbyFacilities = listOf(
                NearbyFacility("far", "Far Hospital", "hospital", 14.62, 121.04, 8.2),
                NearbyFacility("near", "Near Clinic", "clinic", 14.61, 121.04, 1.4),
            )
        }
        val viewModel = EmergencyRequestViewModel(repository, enablePolling = false)
        viewModel.onAction(EmergencyRequestAction.LoadNearbyFacilities(14.60, 121.04))
        advanceUntilIdle()

        assertEquals(listOf("near", "far"), viewModel.uiState.value.nearbyFacilities.map { it.id })
        viewModel.onAction(
            EmergencyRequestAction.SelectNearbyFacility(
                viewModel.uiState.value.nearbyFacilities.first(),
            ),
        )
        assertEquals("near", viewModel.uiState.value.draft.facility?.id)
        assertEquals(14.61, viewModel.uiState.value.draft.requesterLatitude!!, 0.000001)
        assertEquals(121.04, viewModel.uiState.value.draft.requesterLongitude!!, 0.000001)
        assertEquals(RequestLocationSource.FACILITY, viewModel.uiState.value.draft.locationSource)
        assertTrue(viewModel.uiState.value.draft.facility?.verified == false)
    }

    @Test
    fun requester_can_load_and_save_an_editable_pending_request() = runTest {
        val editable = EmergencyRequestDraft(
            bloodType = com.lifelink.app.domain.BloodType.O_NEG,
            units = 2,
            facility = facility,
            requesterLatitude = 14.6466,
            requesterLongitude = 121.0437,
            genuineRequestConfirmed = true,
            sharingConsentConfirmed = true,
        )
        val repository = FakeRepository().apply {
            activeRequest = ActiveRequestSnapshot(
                "editable-request",
                com.lifelink.app.domain.ActiveRequestStatus.AWAITING_RESPONSES,
            )
            editableDraft = editable
            editResult = SubmitResult.MatchingStarted("editable-request")
        }
        val viewModel = EmergencyRequestViewModel(repository, enablePolling = false)
        advanceUntilIdle()

        viewModel.onAction(EmergencyRequestAction.PrepareEditRequest)
        advanceUntilIdle()
        assertEquals(editable.units, viewModel.uiState.value.editDraft?.units)

        viewModel.onAction(EmergencyRequestAction.UpdateEditDraft { it.copy(units = 3) })
        viewModel.onAction(EmergencyRequestAction.SaveEditRequest)
        advanceUntilIdle()

        assertEquals(1, repository.editCalls)
        assertEquals("editable-request", repository.lastEditedRequestId)
        assertEquals(null, viewModel.uiState.value.editDraft)
        assertEquals(SubmissionState.Matching("editable-request"), viewModel.uiState.value.submission)
    }

    @Test
    fun active_request_change_clears_stale_edit_loading_state() = runTest {
        val repository = FakeRepository().apply {
            activeRequest = ActiveRequestSnapshot(
                "request-a",
                com.lifelink.app.domain.ActiveRequestStatus.AWAITING_RESPONSES,
            )
            editableRequestGate = CompletableDeferred()
        }
        val viewModel = EmergencyRequestViewModel(repository, enablePolling = false)
        advanceUntilIdle()

        viewModel.onAction(EmergencyRequestAction.PrepareEditRequest)
        assertTrue(viewModel.uiState.value.editLoading)

        repository.activeRequest = ActiveRequestSnapshot(
            "request-b",
            com.lifelink.app.domain.ActiveRequestStatus.AWAITING_RESPONSES,
        )
        advanceUntilIdle()
        assertTrue(!viewModel.uiState.value.editLoading)
        assertEquals(null, viewModel.uiState.value.editTargetRequestId)

        repository.editableRequestGate?.complete(
            EmergencyRequestDraft(bloodType = com.lifelink.app.domain.BloodType.O_NEG),
        )
        advanceUntilIdle()
        assertTrue(!viewModel.uiState.value.editLoading)
        assertEquals(null, viewModel.uiState.value.editDraft)
    }

    @Test
    fun stale_edit_completion_does_not_replace_new_active_request() = runTest {
        val repository = FakeRepository().apply {
            activeRequest = ActiveRequestSnapshot(
                "request-a",
                com.lifelink.app.domain.ActiveRequestStatus.AWAITING_RESPONSES,
            )
            editableDraft = EmergencyRequestDraft(
                bloodType = com.lifelink.app.domain.BloodType.O_NEG,
                units = 2,
            )
            editGate = CompletableDeferred()
        }
        val viewModel = EmergencyRequestViewModel(repository, enablePolling = false)
        advanceUntilIdle()

        viewModel.onAction(EmergencyRequestAction.PrepareEditRequest)
        advanceUntilIdle()
        viewModel.onAction(EmergencyRequestAction.SaveEditRequest)
        assertTrue(viewModel.uiState.value.editSaving)

        repository.activeRequest = ActiveRequestSnapshot(
            "request-b",
            com.lifelink.app.domain.ActiveRequestStatus.AWAITING_RESPONSES,
        )
        advanceUntilIdle()
        repository.editGate?.complete(SubmitResult.MatchingStarted("request-a"))
        advanceUntilIdle()

        assertEquals("request-b", viewModel.uiState.value.activeRequest?.requestId)
        assertEquals(null, repository.lastRefreshedActiveRequestId)
        assertEquals(null, viewModel.uiState.value.editTargetRequestId)
        assertEquals(null, viewModel.uiState.value.editDraft)
    }

    @Test
    fun cancelled_history_request_can_be_reposted_with_a_fresh_request_id() = runTest {
        val repository = FakeRepository().apply {
            history = listOf(
                RequestHistoryItem(
                    "cancelled-request",
                    com.lifelink.app.domain.ActiveRequestStatus.CANCELLED,
                ),
            )
            repostResult = SubmitResult.MatchingStarted("reposted-request")
        }
        val viewModel = EmergencyRequestViewModel(repository, enablePolling = false)
        advanceUntilIdle()

        viewModel.onAction(EmergencyRequestAction.RepostRequest("cancelled-request"))
        advanceUntilIdle()

        assertEquals(1, repository.repostCalls)
        assertEquals("cancelled-request", repository.lastRepostedRequestId)
        assertEquals(SubmissionState.Matching("reposted-request"), viewModel.uiState.value.submission)
        assertTrue(!viewModel.uiState.value.repostInFlight)
    }

    @Test
    fun editable_request_payload_preserves_location_and_normalizes_negative_blood_type() {
        val payload = com.lifelink.app.data.remote.EmergencyRequestUpdateRequest.from(
            EmergencyRequestDraft(
                bloodType = com.lifelink.app.domain.BloodType.O_NEG,
                units = 4,
                responseDeadline = "2026-11-30T12:00:00Z",
                facility = facility,
                requesterLatitude = 14.6466,
                requesterLongitude = 121.0437,
                locationPrecisionMeters = 35,
                locationSource = RequestLocationSource.GPS,
                genuineRequestConfirmed = true,
                sharingConsentConfirmed = true,
            ),
        )

        assertEquals("O-", payload.bloodType)
        assertEquals(4, payload.units)
        assertEquals(14.6466, payload.location.latitude, 0.000001)
        assertEquals(121.0437, payload.location.longitude, 0.000001)
        assertEquals(35, payload.location.precisionMeters)
        assertEquals("gps", payload.location.source)
        assertEquals("2026-11-30T12:00:00Z", payload.responseDeadline)
    }
}
