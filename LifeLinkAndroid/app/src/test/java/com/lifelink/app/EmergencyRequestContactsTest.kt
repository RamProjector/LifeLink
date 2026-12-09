package com.lifelink.app

import com.lifelink.app.domain.Facility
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

/** Covers requester contact selection, retries, acknowledgements, and duplicate prevention. */
@OptIn(ExperimentalCoroutinesApi::class)
class EmergencyRequestContactsTest {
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

        repository.contactResult = SubmitResult.ContactRequested(
            "contact-error-request",
            listOf("donor-1"),
        )
        viewModel.onAction(EmergencyRequestAction.ContactSelectedDonors)
        advanceUntilIdle()

        assertEquals(2, repository.contactCalls)
        assertEquals(1, repository.submitCalls)
        assertEquals(SubmissionState.Matching("contact-error-request"), viewModel.uiState.value.submission)
        assertEquals(null, viewModel.uiState.value.contactsError)
        assertTrue(viewModel.uiState.value.selectedDonorIds.isEmpty())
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
}
