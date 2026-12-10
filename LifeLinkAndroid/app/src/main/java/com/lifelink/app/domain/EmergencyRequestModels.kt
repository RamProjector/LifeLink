package com.lifelink.app.domain

import kotlinx.coroutines.flow.Flow
import java.util.UUID

enum class BloodType(val label: String) {
    A_POS("A+"),
    A_NEG("A−"),
    B_POS("B+"),
    B_NEG("B−"),
    AB_POS("AB+"),
    AB_NEG("AB−"),
    O_POS("O+"),
    O_NEG("O−"),
}

enum class Urgency(val label: String, val description: String) {
    CRITICAL("Critical", "Needed within 2 hours"),
    URGENT("Urgent", "Needed today"),
    PLANNED("Planned", "Needed within 24 hours"),
}
enum class ContactMethod(val label: String) { IN_APP("In-app message"), PHONE("Verified coordinator call") }

/** Stable, privacy-safe location provenance values shared by UI, local drafts, and API payloads. */
enum class RequestLocationSource(val wireValue: String) {
    UNKNOWN("unknown"),
    FUSED("fused"),
    GPS("gps"),
    NETWORK("network"),
    PASSIVE("passive"),
    MANUAL_PIN("manual_pin"),
    MANUAL_COORDINATES("manual_coordinates"),
    FACILITY("facility"),
    ;

    companion object {
        fun fromWire(value: String?): RequestLocationSource {
            val normalized = value?.trim()?.lowercase()
            return entries.firstOrNull {
                it.wireValue == normalized || it.name.lowercase() == normalized
            } ?: UNKNOWN
        }
    }
}
enum class RequestStep {
    BLOOD_NEED,
    URGENCY,
    LOCATION,
    REVIEW;

    val index: Int get() = ordinal
}

data class Facility(val id: String, val name: String, val area: String, val verified: Boolean = true)

data class NearbyFacility(
    val id: String,
    val name: String,
    val category: String,
    val latitude: Double,
    val longitude: Double,
    val distanceKm: Double,
    val area: String? = null,
    val phone: String? = null,
    val website: String? = null,
    val source: String = "OpenStreetMap",
    val sourceAttribution: String = "© OpenStreetMap contributors",
)

data class EmergencyRequestDraft(
    val id: String = UUID.randomUUID().toString(),
    val bloodType: BloodType? = null,
    val units: Int = 1,
    val typeUnknown: Boolean = false,
    val urgency: Urgency = Urgency.URGENT,
    val responseDeadline: String = "Today, 12:30 PM",
    val note: String = "",
    val facility: Facility? = null,
    // Preserve server-provided location labels even when a facility ID is unknown
    // or absent and therefore cannot be represented as a selectable Facility.
    val locationFacilityName: String? = null,
    val locationArea: String? = null,
    val locationVerified: Boolean = false,
    val requesterLatitude: Double? = null,
    val requesterLongitude: Double? = null,
    val locationPrecisionMeters: Int = 100,
    val locationSource: RequestLocationSource = RequestLocationSource.UNKNOWN,
    val contactMethod: ContactMethod = ContactMethod.IN_APP,
    val genuineRequestConfirmed: Boolean = false,
    val sharingConsentConfirmed: Boolean = false,
    val aiMatchingEnabled: Boolean = true,
)

data class DiscoveredDonor(
    val donorId: String,
    val displayName: String,
    val bloodType: String,
    val distanceKm: Double,
    val travelMinutes: Int,
    val score: Double,
    val explanation: List<String> = emptyList(),
)

data class RequesterContact(
    val donorId: String,
    val displayName: String,
    val status: String,
    val acceptedAt: String? = null,
    val contactSharedAt: String? = null,
    val updatedAt: String? = null,
    val contactEmail: String? = null,
)

data class RequestHistoryItem(
    val requestId: String,
    val status: ActiveRequestStatus,
    val createdAt: String? = null,
    val expiresAt: String? = null,
    val bloodType: String? = null,
    val units: Int? = null,
    val urgency: String? = null,
    val facilityName: String? = null,
    val area: String? = null,
    val notificationsCreated: Int = 0,
    val matchesResponded: Int = 0,
    val contactStatuses: List<String> = emptyList(),
)

sealed interface SubmitResult {
    data class MatchingStarted(val requestId: String, val donors: List<DiscoveredDonor> = emptyList()) : SubmitResult
    data class ContactRequested(val requestId: String, val donorIds: List<String>) : SubmitResult
    data class ContactRequestUncertain(val requestId: String, val donorIds: List<String>) : SubmitResult
    data class ManualFallback(val requestId: String, val reason: String) : SubmitResult
    data class Cancelled(val requestId: String) : SubmitResult
    data class Fulfilled(val requestId: String) : SubmitResult
    data class OfflineQueued(val draftId: String) : SubmitResult
    data class Error(val message: String, val retryable: Boolean = false, val conflict: Boolean = false) : SubmitResult
}

interface EmergencyRequestDraftRepository {
    suspend fun saveDraft(draft: EmergencyRequestDraft)
    suspend fun loadDraft(id: String): EmergencyRequestDraft?
    suspend fun loadLatestDraft(): EmergencyRequestDraft? = null
    suspend fun deleteDraft(id: String) {}
}

interface EmergencyRequestContactRepository {
    suspend fun contactSelectedDonors(requestId: String, donorIds: List<String>): SubmitResult
    suspend fun refreshMatches(requestId: String): List<DiscoveredDonor>
    suspend fun findNearbyFacilities(latitude: Double, longitude: Double): List<NearbyFacility> = emptyList()
    suspend fun refreshContacts(requestId: String): List<RequesterContact>
    suspend fun updateContactStatus(requestId: String, donorId: String, status: String): RequesterContact
    suspend fun reportContact(requestId: String, donorId: String, reason: String): String
    suspend fun blockContact(requestId: String, donorId: String): String
}

interface EmergencyRequestSubmissionRepository {
    suspend fun submit(draft: EmergencyRequestDraft): SubmitResult
    suspend fun sendManualBroadcast(requestId: String): SubmitResult
    suspend fun cancelRequest(requestId: String): SubmitResult
    suspend fun fulfillRequest(requestId: String): SubmitResult
    suspend fun loadEditableRequest(requestId: String): EmergencyRequestDraft? = null
    suspend fun editRequest(requestId: String, draft: EmergencyRequestDraft): SubmitResult =
        SubmitResult.Error("Request editing is not available in this repository.")
    suspend fun repostRequest(requestId: String): SubmitResult =
        SubmitResult.Error("Request reposting is not available in this repository.")
}

interface EmergencyRequestObservationRepository {
    fun observeActiveRequest(): Flow<ActiveRequestSnapshot?>
    fun observeRequestHistory(): Flow<List<ActiveRequestSnapshot>>
    suspend fun refreshRequestHistory(): List<RequestHistoryItem>
    suspend fun refreshActiveRequest(requestId: String): ActiveRequestSnapshot?
}

interface EmergencyRequestRepository :
    EmergencyRequestDraftRepository,
    EmergencyRequestContactRepository,
    EmergencyRequestSubmissionRepository,
    EmergencyRequestObservationRepository
