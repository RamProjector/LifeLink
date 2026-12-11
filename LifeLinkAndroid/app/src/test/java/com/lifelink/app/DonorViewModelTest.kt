package com.lifelink.app

import androidx.lifecycle.ViewModelStore
import com.lifelink.app.core.ui.LifeLinkFeedbackLevel
import com.lifelink.app.domain.BloodType
import com.lifelink.app.domain.DonorAvailability
import com.lifelink.app.domain.DonorProfile
import com.lifelink.app.domain.DonorRepository
import com.lifelink.app.domain.DonorRequest
import com.lifelink.app.domain.DonorRequestLocation
import com.lifelink.app.domain.DonorResponse
import com.lifelink.app.feature.donor.DonorAction
import com.lifelink.app.feature.donor.DonorViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DonorViewModelTest {
    private val dispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun saving_a_blood_type_change_refreshes_the_inbox_immediately() = runTest {
        val persisted = MutableStateFlow(
            DonorProfile(
                displayName = "Alex Donor",
                area = "Quezon City",
                bloodType = BloodType.A_POS,
                serviceRadiusKm = 25,
                availability = DonorAvailability.AVAILABLE,
            ),
        )
        val repository = CountingRefreshDonorRepository(persisted)
        val viewModel = DonorViewModel(repository, enablePolling = false)

        viewModel.onAction(DonorAction.UpdateDraft { it.copy(bloodType = BloodType.O_POS) })
        viewModel.onAction(DonorAction.SaveProfile)

        // A blood-type change must re-evaluate matching at once, not on the next poll.
        assertEquals(1, repository.refreshCount)
    }

    @Test
    fun gps_update_does_not_replace_unsaved_profile_fields_with_stale_row() = runTest {
        val persisted = MutableStateFlow(
            DonorProfile(
                displayName = "Alex Donor",
                area = "Quezon City",
                bloodType = BloodType.O_NEG,
                serviceRadiusKm = 25,
                availability = DonorAvailability.AVAILABLE,
            ),
        )
        val repository = FakeDonorRepository(persisted)
        val viewModel = DonorViewModel(repository, enablePolling = false)

        viewModel.onAction(
            DonorAction.UpdateDraft {
                it.copy(displayName = "Edited donor", area = "Makati", bloodType = BloodType.A_POS, serviceRadiusKm = 15)
            },
        )
        viewModel.onAction(DonorAction.SetLocation(14.6466, 121.0437, 12))
        persisted.value = DonorProfile()

        val profile = viewModel.state.value.profile
        assertEquals("Edited donor", profile.displayName)
        assertEquals("Makati", profile.area)
        assertEquals(BloodType.A_POS, profile.bloodType)
        assertEquals(15, profile.serviceRadiusKm)
        assertEquals(14.6466, profile.latitude!!, 0.000001)
        assertTrue(viewModel.state.value.profileDirty)
    }

    @Test
    fun manual_pin_is_not_reported_as_a_gps_capture() = runTest {
        val repository = FakeDonorRepository(
            persisted = MutableStateFlow(readyDonorProfile()),
        )
        val viewModel = DonorViewModel(repository, enablePolling = false)

        viewModel.onAction(DonorAction.SetLocation(14.6466, 121.0437, 10_000, source = "manual_pin"))

        assertEquals(14.6466, viewModel.state.value.profile.latitude!!, 0.000001)
        assertEquals(121.0437, viewModel.state.value.profile.longitude!!, 0.000001)
        assertTrue(viewModel.state.value.message!!.contains("Manual location selected"))
        assertTrue(viewModel.state.value.profileDirty)
    }

    @Test
    fun show_request_location_updates_state_only_after_repository_success() = runTest {
        val expected = DonorRequestLocation(
            requestId = "req-1",
            latitude = 11.2433,
            longitude = 125.0,
            precisionMeters = 100,
            source = "gps",
        )
        val repository = FakeDonorRepository(
            persisted = MutableStateFlow(readyDonorProfile()),
            requestLocation = expected,
            initialRequests = listOf(donorRequest("req-1")),
        )
        val viewModel = DonorViewModel(repository, enablePolling = false)

        viewModel.onAction(DonorAction.ShowRequestLocation("req-1"))

        assertEquals(expected, viewModel.state.value.requestLocation)
        assertEquals(null, viewModel.state.value.requestLocationLoadingId)
    }

    @Test
    fun inbox_removal_clears_an_already_loaded_exact_request_location() = runTest {
        val location = DonorRequestLocation("req-1", 11.2433, 125.0, 100, "gps")
        val repository = FakeDonorRepository(
            persisted = MutableStateFlow(readyDonorProfile()),
            requestLocation = location,
            initialRequests = listOf(donorRequest("req-1")),
        )
        val viewModel = DonorViewModel(repository, enablePolling = false)

        viewModel.onAction(DonorAction.ShowRequestLocation("req-1"))
        assertEquals(location, viewModel.state.value.requestLocation)

        repository.requests.value = emptyList()

        assertEquals(null, viewModel.state.value.requestLocation)
        assertEquals(null, viewModel.state.value.requestLocationLoadingId)
    }

    @Test
    fun declining_a_request_clears_its_exact_location_immediately() = runTest {
        val location = DonorRequestLocation("req-1", 11.2433, 125.0, 100, "gps")
        val repository = FakeDonorRepository(
            persisted = MutableStateFlow(readyDonorProfile()),
            requestLocation = location,
            initialRequests = listOf(donorRequest("req-1")),
        )
        val viewModel = DonorViewModel(repository, enablePolling = false)

        viewModel.onAction(DonorAction.ShowRequestLocation("req-1"))
        assertEquals(location, viewModel.state.value.requestLocation)

        viewModel.onAction(DonorAction.Respond("req-1", DonorResponse.DECLINED))

        assertEquals(null, viewModel.state.value.requestLocation)
        assertEquals(null, viewModel.state.value.requestLocationLoadingId)
    }

    @Test
    fun availability_pause_and_resume_messages_follow_saved_state() = runTest {
        val persisted = MutableStateFlow(
            DonorProfile(
                displayName = "Alex Donor",
                bloodType = BloodType.O_POS,
                availability = DonorAvailability.AVAILABLE,
                verified = true,
            ),
        )
        val viewModel = DonorViewModel(FakeDonorRepository(persisted), enablePolling = false)

        viewModel.onAction(DonorAction.SetAvailability(DonorAvailability.PAUSED))

        assertEquals(DonorAvailability.PAUSED, viewModel.state.value.profile.availability)
        assertEquals(LifeLinkFeedbackLevel.Success, viewModel.state.value.messageLevel)
        assertTrue(viewModel.state.value.message!!.contains("will not receive new matching requests until you resume"))

        viewModel.onAction(DonorAction.SetAvailability(DonorAvailability.AVAILABLE))

        assertEquals(DonorAvailability.AVAILABLE, viewModel.state.value.profile.availability)
        assertTrue(viewModel.state.value.message!!.contains("Matching also requires a recent location"))
    }

    @Test
    fun availability_failure_uses_safe_copy_and_error_severity() = runTest {
        val repository = FakeDonorRepository(
            persisted = MutableStateFlow(DonorProfile()),
            availabilityFailure = IllegalStateException("private backend SQL and access token"),
        )
        val viewModel = DonorViewModel(repository, enablePolling = false)

        viewModel.onAction(DonorAction.SetAvailability(DonorAvailability.PAUSED))

        assertEquals(LifeLinkFeedbackLevel.Error, viewModel.state.value.messageLevel)
        assertEquals(
            "Availability could not be updated. Check your connection and try again.",
            viewModel.state.value.message,
        )
        assertFalse(viewModel.state.value.message!!.contains("access token"))
    }

    @Test
    fun availability_feedback_does_not_claim_unsaved_visibility_is_server_confirmed() = runTest {
        val persisted = MutableStateFlow(
            DonorProfile(
                availability = DonorAvailability.PAUSED,
                verified = true,
                profileVisible = true,
            ),
        )
        val viewModel = DonorViewModel(FakeDonorRepository(persisted), enablePolling = false)

        viewModel.onAction(DonorAction.UpdateDraft { it.copy(profileVisible = false) })
        viewModel.onAction(DonorAction.SetAvailability(DonorAvailability.AVAILABLE))

        assertEquals(DonorAvailability.AVAILABLE, viewModel.state.value.profile.availability)
        assertEquals(LifeLinkFeedbackLevel.Warning, viewModel.state.value.messageLevel)
        assertTrue(viewModel.state.value.message!!.contains("Save your profile edits"))
        assertFalse(viewModel.state.value.message!!.contains("your profile is hidden from matching"))
    }

    @Test
    fun thrown_donor_response_error_restores_action_state_with_safe_feedback() = runTest {
        val repository = FakeDonorRepository(
            persisted = MutableStateFlow(DonorProfile()),
            responseFailure = IllegalStateException("private backend SQL and access token"),
        )
        val viewModel = DonorViewModel(repository, enablePolling = false)

        viewModel.onAction(DonorAction.Respond("req-1", DonorResponse.ACCEPTED))

        assertFalse(viewModel.state.value.saving)
        assertEquals(LifeLinkFeedbackLevel.Error, viewModel.state.value.messageLevel)
        assertEquals(
            "Response could not be sent. Check your connection and try again.",
            viewModel.state.value.message,
        )
        assertFalse(viewModel.state.value.message!!.contains("access token"))
    }

    @Test
    fun accept_response_survives_view_model_store_being_cleared_mid_write() = runTest {
        val started = CompletableDeferred<Unit>()
        val releaseWrite = CompletableDeferred<Unit>()
        var wroteResponse = false
        val repository = SlowRespondDonorRepository(started, releaseWrite) { wroteResponse = true }
        // Stands in for MainActivity's applicationScope-backed launchAccountWrite: a scope
        // with no relationship to the ViewModel's own viewModelScope.
        val durableScope = CoroutineScope(Job())
        lateinit var durableJob: Job
        val viewModel = DonorViewModel(
            repository = repository,
            enablePolling = false,
            launchDurableWrite = { block ->
                durableJob = durableScope.launch(start = CoroutineStart.UNDISPATCHED) { block() }
            },
        )
        // A real ViewModelStore, so .clear() below exercises the exact teardown path
        // MainActivity's DisposableEffect triggers on sign-out (accountModels.viewModelStore.clear()).
        val store = ViewModelStore().apply { put("donor", viewModel) }

        viewModel.onAction(DonorAction.Respond("req-1", DonorResponse.ACCEPTED))
        started.await()

        // Simulate a sign-out landing a split second after the tap.
        store.clear()

        releaseWrite.complete(Unit)
        durableJob.join()

        assertTrue("the response should still reach the repository after the store is cleared", wroteResponse)
    }
}

private fun readyDonorProfile() =
    DonorProfile(
        displayName = "Alex Donor",
        bloodType = BloodType.O_POS,
        latitude = 11.2433,
        longitude = 125.0,
    )

private fun donorRequest(requestId: String): DonorRequest =
    DonorRequest(
        requestId = requestId,
        bloodType = "O+",
        units = 1,
        urgency = "normal",
        facilityName = "Test facility",
        area = "Test area",
        distanceKm = 2.0,
    )

private class SlowRespondDonorRepository(
    private val started: CompletableDeferred<Unit>,
    private val release: CompletableDeferred<Unit>,
    private val onRespond: () -> Unit,
) : DonorRepository {
    override fun observeProfile(): Flow<DonorProfile> = flowOf(DonorProfile())
    override fun observeRequests(): Flow<List<DonorRequest>> = flowOf(emptyList())
    override suspend fun saveProfile(profile: DonorProfile) = Unit
    override suspend fun setAvailability(availability: DonorAvailability) = Unit
    override suspend fun refresh() = Unit
    override suspend fun respond(requestId: String, response: DonorResponse): Result<Unit> {
        started.complete(Unit)
        release.await()
        onRespond()
        return Result.success(Unit)
    }
}

private class FakeDonorRepository(
    private val persisted: MutableStateFlow<DonorProfile>,
    private val availabilityFailure: Throwable? = null,
    private val responseFailure: Throwable? = null,
    private val requestLocation: DonorRequestLocation? = null,
    initialRequests: List<DonorRequest> = emptyList(),
) : DonorRepository {
    val requests = MutableStateFlow(initialRequests)

    override fun observeProfile(): Flow<DonorProfile> = persisted
    override fun observeRequests(): Flow<List<DonorRequest>> = requests
    override suspend fun saveProfile(profile: DonorProfile) = Unit
    override suspend fun setAvailability(availability: DonorAvailability) {
        availabilityFailure?.let { throw it }
        persisted.value = persisted.value.copy(availability = availability)
    }
    override suspend fun refresh() = Unit
    override suspend fun respond(requestId: String, response: DonorResponse): Result<Unit> {
        responseFailure?.let { throw it }
        return Result.success(Unit)
    }
    override suspend fun getRequestLocation(requestId: String): Result<DonorRequestLocation> =
        requestLocation?.let { Result.success(it) }
            ?: Result.failure(IllegalStateException("No request location configured"))
}

private class CountingRefreshDonorRepository(private val persisted: MutableStateFlow<DonorProfile>) : DonorRepository {
    var refreshCount = 0

    override fun observeProfile(): Flow<DonorProfile> = persisted
    override fun observeRequests(): Flow<List<DonorRequest>> = flowOf(emptyList())
    override suspend fun saveProfile(profile: DonorProfile) = Unit
    override suspend fun setAvailability(availability: DonorAvailability) = Unit
    override suspend fun refresh() {
        refreshCount++
    }
    override suspend fun respond(requestId: String, response: DonorResponse): Result<Unit> = Result.success(Unit)
}
