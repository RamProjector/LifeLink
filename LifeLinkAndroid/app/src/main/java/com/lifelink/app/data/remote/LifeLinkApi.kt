package com.lifelink.app.data.remote

import com.google.gson.annotations.SerializedName
import com.lifelink.app.domain.EmergencyRequestDraft
import okhttp3.ResponseBody
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.HTTP
import retrofit2.http.Header
import retrofit2.http.PATCH
import retrofit2.http.POST
import retrofit2.http.PUT
import retrofit2.http.Path
import retrofit2.http.Query
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

interface LifeLinkApi {
    @GET("health")
    suspend fun health(): Response<Map<String, String>>

    @GET("v1/health-facilities/nearby")
    suspend fun nearbyHealthFacilities(
        @retrofit2.http.Query("latitude") latitude: Double,
        @retrofit2.http.Query("longitude") longitude: Double,
        @retrofit2.http.Query("radius_km") radiusKm: Double = 10.0,
        @retrofit2.http.Query("limit") limit: Int = 20,
    ): Response<NearbyFacilitiesResponse>

    @PUT("v1/profile")
    suspend fun upsertProfile(
        @Body profile: ProfileRequest,
    ): Response<ProfileResponse>

    @GET("v1/profile")
    suspend fun getProfile(): Response<ProfileResponse>

    @PUT("v1/push-token")
    suspend fun registerPushToken(
        @Body token: PushTokenRequest,
    ): Response<Unit>

    @HTTP(method = "DELETE", path = "v1/push-token", hasBody = true)
    suspend fun unregisterPushToken(@Body token: PushTokenRequest): Response<Unit>

    @GET("v1/notifications")
    suspend fun notifications(@Query("limit") limit: Int = 100): Response<List<UserNotificationResponse>>

    @PATCH("v1/notifications/{notificationId}/read")
    suspend fun markNotificationRead(@Path("notificationId") notificationId: String): Response<Map<String, Boolean>>

    @POST("v1/notifications/read-all")
    suspend fun markAllNotificationsRead(): Response<Map<String, Int>>

    @POST("v1/emergency-requests")
    suspend fun submitEmergencyRequest(
        @Header("Idempotency-Key") idempotencyKey: String,
        @Body request: EmergencyRequestRequest,
    ): Response<EmergencyRequestResponse>

    @POST("v1/emergency-requests/{requestId}/manual-broadcast")
    suspend fun sendManualBroadcast(
        @Path("requestId") requestId: String,
    ): Response<ManualBroadcastResponse>

    @GET("v1/emergency-requests/{requestId}")
    suspend fun getEmergencyRequest(
        @Path("requestId") requestId: String,
    ): Response<EmergencyRequestStatusResponse>

    @GET("v1/emergency-requests/{requestId}/editable")
    suspend fun getEditableEmergencyRequest(
        @Path("requestId") requestId: String,
    ): Response<EmergencyRequestEditableResponse>

    @PATCH("v1/emergency-requests/{requestId}")
    suspend fun editEmergencyRequest(
        @Path("requestId") requestId: String,
        @Body request: EmergencyRequestUpdateRequest,
    ): Response<EmergencyRequestResponse>

    @POST("v1/emergency-requests/{requestId}/repost")
    suspend fun repostEmergencyRequest(
        @Path("requestId") requestId: String,
        @Body request: EmergencyRequestRepostRequest,
    ): Response<EmergencyRequestResponse>

    @POST("v1/emergency-requests/{requestId}/cancel")
    suspend fun cancelEmergencyRequest(
        @Path("requestId") requestId: String,
    ): Response<RequestActionResponse>

    @POST("v1/emergency-requests/{requestId}/fulfill")
    suspend fun fulfillEmergencyRequest(
        @Path("requestId") requestId: String,
    ): Response<RequestActionResponse>

    @POST("v1/emergency-requests/{requestId}/contact")
    suspend fun contactSelectedDonors(
        @Path("requestId") requestId: String,
        @Body request: ContactSelectedDonorsRequest,
    ): Response<ResponseBody>

    @GET("v1/emergency-requests/{requestId}/contacts")
    suspend fun requesterContacts(
        @Path("requestId") requestId: String,
    ): Response<List<RequesterContactResponse>>

    @PATCH("v1/emergency-requests/{requestId}/contacts/{donorId}")
    suspend fun updateContactStatus(
        @Path("requestId") requestId: String,
        @Path("donorId") donorId: String,
        @Body request: ContactStatusUpdateRequest,
    ): Response<RequesterContactResponse>

    @POST("v1/emergency-requests/{requestId}/contacts/{donorId}/report")
    suspend fun reportContact(
        @Path("requestId") requestId: String,
        @Path("donorId") donorId: String,
        @Body request: ContactModerationRequest,
    ): Response<ContactModerationResponse>

    @POST("v1/emergency-requests/{requestId}/contacts/{donorId}/block")
    suspend fun blockContact(
        @Path("requestId") requestId: String,
        @Path("donorId") donorId: String,
    ): Response<ContactModerationResponse>

    @GET("v1/emergency-requests")
    suspend fun requestHistory(): Response<List<RequestHistoryResponse>>

    @PUT("v1/donors/{donorId}")
    suspend fun registerDonor(
        @Path("donorId") donorId: String,
        @Body profile: DonorProfileRequest,
    ): Response<DonorProfileResponse>

    @POST("v1/donors/{donorId}/presence")
    suspend fun recordLegacyDonorPresence(
        @Path("donorId") donorId: String,
        @Body request: DonorPresenceRequest,
    ): Response<DonorProfileResponse>

    @GET("v1/donors/{donorId}")
    suspend fun getDonorProfile(
        @Path("donorId") donorId: String,
    ): Response<DonorProfileResponse>

    @PATCH("v1/donors/{donorId}/availability")
    suspend fun updateDonorAvailability(
        @Path("donorId") donorId: String,
        @Body availability: DonorAvailabilityRequest,
    ): Response<DonorProfileResponse>

    @GET("v1/donors/{donorId}/requests")
    suspend fun donorRequests(
        @Path("donorId") donorId: String,
    ): Response<List<DonorRequestResponse>>

    @GET("v1/donors/{donorId}/request-map")
    suspend fun donorRequestMap(
        @Path("donorId") donorId: String,
    ): Response<List<DonorRequestMapPinResponse>>

    @GET("v1/donors/{donorId}/requests/{requestId}/location")
    suspend fun donorRequestLocation(
        @Path("donorId") donorId: String,
        @Path("requestId") requestId: String,
    ): Response<DonorRequestLocationResponse>

    @POST("v1/donors/{donorId}/requests/{requestId}/response")
    suspend fun respondToDonorRequest(
        @Path("donorId") donorId: String,
        @Path("requestId") requestId: String,
        @Body response: DonorResponseRequest,
    ): Response<DonorResponseResponse>

    // --- Separate donor-profile flow: opt in to donating after account creation ---

    @PUT("v1/donor-profile")
    suspend fun upsertDonorProfile(
        @Body profile: DonorProfileMeRequest,
    ): Response<DonorProfileMeResponse>

    @GET("v1/donor-profile")
    suspend fun getDonorProfileMe(): Response<DonorProfileMeResponse>

    @POST("v1/donor-profile/presence")
    suspend fun recordDonorPresence(
        @Body request: DonorPresenceRequest,
    ): Response<DonorProfileMeResponse>

    @PATCH("v1/donor-profile/availability")
    suspend fun toggleDonorProfileAvailability(
        @Body request: DonorAvailabilityToggleRequest,
    ): Response<DonorProfileMeResponse>

    @DELETE("v1/donor-profile")
    suspend fun deleteDonorProfile(): Response<Unit>

    @GET("v1/donor-map")
    suspend fun donorMap(): Response<DonorMapResponse>

    @GET("v1/donors/{donorId}/map-visibility")
    suspend fun getDonorMapVisibility(
        @Path("donorId") donorId: String,
    ): Response<DonorMapVisibilityResponse>

    @PUT("v1/donors/{donorId}/map-visibility")
    suspend fun setDonorMapVisibility(
        @Path("donorId") donorId: String,
        @Body request: DonorMapVisibilityRequest,
    ): Response<DonorMapVisibilityResponse>

    @POST("v1/emergency-requests/{requestId}/donors/{donorId}/location-share")
    suspend fun activateLocationShare(
        @Path("requestId") requestId: String,
        @Path("donorId") donorId: String,
    ): Response<LocationShareResponse>

    @DELETE("v1/emergency-requests/{requestId}/donors/{donorId}/location-share")
    suspend fun revokeLocationShare(
        @Path("requestId") requestId: String,
        @Path("donorId") donorId: String,
    ): Response<LocationShareResponse>

    @GET("v1/emergency-requests/{requestId}/donors/{donorId}/location")
    suspend fun matchedDonorLocation(
        @Path("requestId") requestId: String,
        @Path("donorId") donorId: String,
    ): Response<ExactLocationResponse>

    @POST("v1/emergency-requests/{requestId}/donors/{donorId}/conversation")
    suspend fun openConversation(
        @Path("requestId") requestId: String,
        @Path("donorId") donorId: String,
    ): Response<ConversationResponse>

    @GET("v1/conversations")
    suspend fun listConversations(): Response<List<ConversationResponse>>

    @GET("v1/conversations/{conversationId}/messages")
    suspend fun listMessages(
        @Path("conversationId") conversationId: String,
    ): Response<List<MessageResponse>>

    @PUT("v1/conversations/{conversationId}/read")
    suspend fun markConversationRead(
        @Path("conversationId") conversationId: String,
        @Body request: ConversationReadRequest,
    ): Response<ConversationReadResponse>

    @PUT("v1/conversations/{conversationId}/typing")
    suspend fun setConversationTyping(
        @Path("conversationId") conversationId: String,
        @Body request: ConversationTypingRequest,
    ): Response<ConversationTypingResponse>

    @GET("v1/conversations/{conversationId}/typing")
    suspend fun getConversationTyping(
        @Path("conversationId") conversationId: String,
    ): Response<ConversationTypingResponse>

    @POST("v1/conversations/{conversationId}/messages")
    suspend fun sendMessage(
        @Path("conversationId") conversationId: String,
        @Body request: MessageRequest,
    ): Response<MessageResponse>

    @POST("v1/conversations/{conversationId}/attachments")
    suspend fun registerAttachment(
        @Path("conversationId") conversationId: String,
        @Body request: AttachmentRegistrationRequest,
    ): Response<AttachmentResponse>

    @DELETE("v1/conversations/{conversationId}/attachments/{attachmentId}")
    suspend fun deleteAttachment(
        @Path("conversationId") conversationId: String,
        @Path("attachmentId") attachmentId: String,
    ): Response<Unit>

    @GET("v1/conversations/{conversationId}/saved-messages")
    suspend fun listSavedMessages(
        @Path("conversationId") conversationId: String,
    ): Response<List<SavedMessageResponse>>

    @PUT("v1/conversations/{conversationId}/messages/{messageId}/saved")
    suspend fun saveMessage(
        @Path("conversationId") conversationId: String,
        @Path("messageId") messageId: String,
    ): Response<SavedMessageResponse>

    @DELETE("v1/conversations/{conversationId}/messages/{messageId}/saved")
    suspend fun unsaveMessage(
        @Path("conversationId") conversationId: String,
        @Path("messageId") messageId: String,
    ): Response<Unit>

    @GET("v1/conversations/{conversationId}/contact-shares")
    suspend fun listContactShares(
        @Path("conversationId") conversationId: String,
    ): Response<List<ContactShareResponse>>

    @POST("v1/conversations/{conversationId}/contact-shares")
    suspend fun shareContactDetails(
        @Path("conversationId") conversationId: String,
        @Body request: ContactShareRequest,
    ): Response<ContactShareResponse>

    @POST("v1/conversations/{conversationId}/report")
    suspend fun reportConversation(
        @Path("conversationId") conversationId: String,
        @Body request: ConversationModerationRequest,
    ): Response<ConversationModerationResponse>

    @POST("v1/conversations/{conversationId}/block")
    suspend fun blockConversation(
        @Path("conversationId") conversationId: String,
        @Body request: ConversationModerationRequest,
    ): Response<ConversationModerationResponse>
}

data class ProfileRequest(
    val role: String,
    @SerializedName("display_name") val displayName: String? = null,
    @SerializedName("can_request") val canRequest: Boolean = true,
    @SerializedName("can_donate") val canDonate: Boolean = false,
)

data class ProfileResponse(
    @SerializedName("user_id") val userId: String,
    val email: String,
    val role: String,
    @SerializedName("display_name") val displayName: String? = null,
    @SerializedName("can_request") val canRequest: Boolean = true,
    @SerializedName("can_donate") val canDonate: Boolean = false,
)

data class PushTokenRequest(val token: String, val platform: String = "android")

data class UserNotificationResponse(
    val id: String,
    @SerializedName("event_type") val eventType: String,
    @SerializedName("request_id") val requestId: String? = null,
    @SerializedName("conversation_id") val conversationId: String? = null,
    @SerializedName("created_at_epoch_millis") val createdAtEpochMillis: Long,
    @SerializedName("is_read") val isRead: Boolean,
)

data class EmergencyRequestRequest(
    @SerializedName("requester_id") val requesterId: String,
    @SerializedName("blood_type") val bloodType: String,
    val units: Int,
    val urgency: String,
    @SerializedName("response_deadline") val responseDeadline: String,
    val location: LocationRequest,
    @SerializedName("contact_method") val contactMethod: String,
    val note: String,
    @SerializedName("genuine_request_confirmed") val genuineRequestConfirmed: Boolean,
    @SerializedName("sharing_consent_confirmed") val sharingConsentConfirmed: Boolean,
    @SerializedName("ai_matching_enabled") val aiMatchingEnabled: Boolean,
    @SerializedName("idempotency_key") val idempotencyKey: String,
) {
    companion object {
        fun from(draft: EmergencyRequestDraft, requesterId: String? = null): EmergencyRequestRequest =
            EmergencyRequestRequest(
                requesterId = requireNotNull(requesterId) { "An authenticated requester is required." },
                // UI labels use a typographic minus (\u2212); the API enum uses ASCII hyphen (-).
                bloodType = draft.bloodType?.label?.replace('\u2212', '-') ?: "UNKNOWN",
                units = draft.units,
                urgency = draft.urgency.name.lowercase(),
                responseDeadline = normalizeDeadline(draft),
                location =
                LocationRequest(
                    facilityId = draft.facility?.id,
                    facilityName = draft.facility?.name ?: draft.locationFacilityName ?: "Requester location",
                    area = draft.facility?.area ?: draft.locationArea ?: "Approximate area",
                    latitude = requireNotNull(draft.requesterLatitude) { "Requester location is required." },
                    longitude = requireNotNull(draft.requesterLongitude) { "Requester location is required." },
                    precisionMeters = draft.locationPrecisionMeters,
                    verified = draft.facility?.verified ?: draft.locationVerified,
                    source = draft.locationSource.wireValue,
                ),
                contactMethod = draft.contactMethod.name.lowercase(),
                note = draft.note,
                genuineRequestConfirmed = draft.genuineRequestConfirmed,
                sharingConsentConfirmed = draft.sharingConsentConfirmed,
                aiMatchingEnabled = draft.aiMatchingEnabled,
                idempotencyKey = draft.id,
            )
    }
}

data class EmergencyRequestUpdateRequest(
    @SerializedName("blood_type") val bloodType: String,
    val units: Int,
    val urgency: String,
    @SerializedName("response_deadline") val responseDeadline: String,
    val location: LocationRequest,
    @SerializedName("contact_method") val contactMethod: String,
    val note: String,
    @SerializedName("genuine_request_confirmed") val genuineRequestConfirmed: Boolean,
    @SerializedName("sharing_consent_confirmed") val sharingConsentConfirmed: Boolean,
    @SerializedName("ai_matching_enabled") val aiMatchingEnabled: Boolean,
) {
    companion object {
        fun from(draft: EmergencyRequestDraft): EmergencyRequestUpdateRequest =
            EmergencyRequestUpdateRequest(
                bloodType = draft.bloodType?.label?.replace('−', '-') ?: "UNKNOWN",
                units = draft.units,
                urgency = draft.urgency.name.lowercase(),
                responseDeadline = normalizeDeadline(draft),
                location = LocationRequest(
                    facilityId = draft.facility?.id,
                    facilityName = draft.facility?.name ?: draft.locationFacilityName ?: "Requester location",
                    area = draft.facility?.area ?: draft.locationArea ?: "Approximate area",
                    latitude = requireNotNull(draft.requesterLatitude) { "Request location is unavailable." },
                    longitude = requireNotNull(draft.requesterLongitude) { "Request location is unavailable." },
                    precisionMeters = draft.locationPrecisionMeters,
                    verified = draft.facility?.verified ?: draft.locationVerified,
                    source = draft.locationSource.wireValue,
                ),
                contactMethod = draft.contactMethod.name.lowercase(),
                note = draft.note,
                genuineRequestConfirmed = draft.genuineRequestConfirmed,
                sharingConsentConfirmed = draft.sharingConsentConfirmed,
                aiMatchingEnabled = draft.aiMatchingEnabled,
            )
    }
}

data class EmergencyRequestEditableResponse(
    @SerializedName("request_id") val requestId: String,
    val status: String,
    val payload: EmergencyRequestUpdateRequest,
)

data class EmergencyRequestRepostRequest(@SerializedName("response_deadline") val responseDeadline: String)

private fun normalizeDeadline(draft: EmergencyRequestDraft): String {
    val value = draft.responseDeadline.trim()
    if (value.matches(Regex("\\d{4}-\\d{2}-\\d{2}T.*"))) return value
    val calendar = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
    calendar.add(Calendar.MINUTE, if (draft.urgency.name == "CRITICAL") 90 else 24 * 60)
    return SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        .apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(calendar.time)
}

data class LocationRequest(
    @SerializedName("facility_id") val facilityId: String?,
    @SerializedName("facility_name") val facilityName: String,
    val area: String,
    val latitude: Double,
    val longitude: Double,
    @SerializedName("precision_meters") val precisionMeters: Int = 100,
    val verified: Boolean,
    val source: String = "unknown",
)

data class EmergencyRequestResponse(
    @SerializedName("request_id") val requestId: String,
    val status: String,
    @SerializedName("notifications_created") val notificationsCreated: Int = 0,
    val reason: String? = null,
    val matches: List<DonorMatchResponse> = emptyList(),
)

data class DonorMatchResponse(
    @SerializedName("donor_id") val donorId: String,
    @SerializedName("display_name") val displayName: String,
    @SerializedName("blood_type") val bloodType: String,
    @SerializedName("distance_km") val distanceKm: Double,
    @SerializedName("estimated_travel_minutes") val travelMinutes: Int,
    val score: Double,
    val explanation: MatchExplanationResponse? = null,
)

data class MatchExplanationResponse(val factors: List<String> = emptyList())

data class ContactSelectedDonorsRequest(@SerializedName("donor_ids") val donorIds: List<String>)

data class ContactSelectedDonorsResponse(
    @SerializedName("request_id") val requestId: String,
    @SerializedName("donor_ids") val donorIds: List<String>,
    val status: String,
)

data class RequesterContactResponse(
    @SerializedName("donor_id") val donorId: String,
    @SerializedName("display_name") val displayName: String,
    val status: String,
    @SerializedName("accepted_at") val acceptedAt: String? = null,
    @SerializedName("contact_shared_at") val contactSharedAt: String? = null,
    @SerializedName("updated_at") val updatedAt: String? = null,
    @SerializedName("contact_email") val contactEmail: String? = null,
)

data class ContactStatusUpdateRequest(val status: String)

data class ContactModerationRequest(val reason: String = "")

data class ContactModerationResponse(
    @SerializedName("request_id") val requestId: String,
    @SerializedName("donor_id") val donorId: String,
    val action: String,
)

data class RequestHistoryResponse(
    @SerializedName("request_id") val requestId: String,
    val status: String,
    @SerializedName("created_at") val createdAt: String,
    @SerializedName("expires_at") val expiresAt: String,
    @SerializedName("blood_type") val bloodType: String,
    val units: Int,
    val urgency: String,
    @SerializedName("facility_name") val facilityName: String,
    val area: String,
    @SerializedName("notifications_created") val notificationsCreated: Int = 0,
    @SerializedName("matches_responded") val matchesResponded: Int = 0,
    @SerializedName("contact_statuses") val contactStatuses: List<String> = emptyList(),
)

data class ManualBroadcastResponse(@SerializedName("request_id") val requestId: String, val status: String, val reason: String)

data class EmergencyRequestStatusResponse(
    @SerializedName("request_id") val requestId: String,
    val status: String,
    @SerializedName("notifications_created") val notificationsCreated: Int = 0,
    @SerializedName("matches_responded") val matchesResponded: Int = 0,
    val reason: String? = null,
    val matches: List<DonorMatchResponse> = emptyList(),
)

data class RequestActionResponse(@SerializedName("request_id") val requestId: String, val status: String, val reason: String? = null)

data class DonorProfileRequest(
    @SerializedName("donor_id") val donorId: String,
    @SerializedName("display_name") val displayName: String,
    @SerializedName("blood_type") val bloodType: String,
    val latitude: Double,
    val longitude: Double,
    @SerializedName("service_radius_km") val serviceRadiusKm: Double,
    val verified: Boolean,
    @SerializedName("donor_note") val donorNote: String = "",
    @SerializedName("preferred_contact_method") val preferredContactMethod: String = "in_app",
    @SerializedName("pause_reason") val pauseReason: String? = null,
    @SerializedName("profile_visible") val profileVisible: Boolean = true,
)

data class DonorAvailabilityRequest(val availability: String)

data class DonorProfileResponse(
    @SerializedName("donor_id") val donorId: String,
    @SerializedName("display_name") val displayName: String = "",
    @SerializedName("blood_type") val bloodType: String = "UNKNOWN",
    val latitude: Double = 0.0,
    val longitude: Double = 0.0,
    @SerializedName("service_radius_km") val serviceRadiusKm: Double = 10.0,
    val verified: Boolean = false,
    val availability: String,
    @SerializedName("availability_updated_at") val availabilityUpdatedAt: String,
    @SerializedName("donor_note") val donorNote: String = "",
    @SerializedName("preferred_contact_method") val preferredContactMethod: String = "in_app",
    @SerializedName("pause_reason") val pauseReason: String? = null,
    @SerializedName("profile_visible") val profileVisible: Boolean = true,
)

data class DonorRequestResponse(
    @SerializedName("request_id") val requestId: String,
    @SerializedName("blood_type") val bloodType: String,
    val units: Int,
    val urgency: String,
    @SerializedName("facility_name") val facilityName: String,
    val area: String,
    @SerializedName("distance_km") val distanceKm: Double,
    val status: String,
)

data class DonorRequestMapPinResponse(
    @SerializedName("request_id") val requestId: String,
    @SerializedName("blood_type") val bloodType: String,
    val units: Int,
    val urgency: String,
    @SerializedName("facility_name") val facilityName: String,
    val area: String,
    @SerializedName("distance_km") val distanceKm: Double,
    val status: String,
    val latitude: Double,
    val longitude: Double,
    val source: String,
)

data class DonorRequestLocationResponse(
    @SerializedName("request_id") val requestId: String,
    val latitude: Double,
    val longitude: Double,
    @SerializedName("precision_meters") val precisionMeters: Int,
    val source: String,
)

data class DonorResponseRequest(val response: String)

data class DonorResponseResponse(
    @SerializedName("request_id") val requestId: String,
    @SerializedName("donor_id") val donorId: String,
    val response: String,
)

// --- Separate donor-profile flow: opt in to donating after account creation ---

data class DonorProfileMeRequest(
    @SerializedName("blood_type") val bloodType: String,
    val latitude: Double,
    val longitude: Double,
    @SerializedName("location_source") val locationSource: String = "unknown",
    val area: String = "",
    @SerializedName("service_radius_km") val serviceRadiusKm: Double = 15.0,
    @SerializedName("availability_status") val availabilityStatus: String = "offline",
    @SerializedName("last_donation_date") val lastDonationDate: String? = null,
    @SerializedName("notifications_enabled") val notificationsEnabled: Boolean = true,
    @SerializedName("display_name") val displayName: String? = null,
    @SerializedName("donor_note") val donorNote: String = "",
    @SerializedName("preferred_contact_method") val preferredContactMethod: String = "in_app",
    @SerializedName("profile_visible") val profileVisible: Boolean = true,
)

data class DonorPresenceRequest(
    val latitude: Double,
    val longitude: Double,
    @SerializedName("precision_meters") val precisionMeters: Int,
    @SerializedName("provider") val provider: String? = null,
)

data class DonorAvailabilityToggleRequest(@SerializedName("availability_status") val availabilityStatus: String)

data class DonorProfileMeResponse(
    @SerializedName("user_id") val userId: String,
    @SerializedName("donor_id") val donorId: String,
    @SerializedName("blood_type") val bloodType: String,
    val latitude: Double,
    val longitude: Double,
    @SerializedName("location_source") val locationSource: String? = null,
    val area: String = "",
    @SerializedName("service_radius_km") val serviceRadiusKm: Double = 15.0,
    @SerializedName("availability_status") val availabilityStatus: String = "offline",
    @SerializedName("last_donation_date") val lastDonationDate: String? = null,
    val verified: Boolean = false,
    @SerializedName("notifications_enabled") val notificationsEnabled: Boolean = true,
    @SerializedName("display_name") val displayName: String = "",
    @SerializedName("donor_note") val donorNote: String = "",
    @SerializedName("preferred_contact_method") val preferredContactMethod: String = "in_app",
    @SerializedName("profile_visible") val profileVisible: Boolean = true,
)

// --- Donor map, matched-requester exact location, chat, and contact sharing ---

data class DonorMapResponse(
    @SerializedName("generated_at") val generatedAt: String,
    @SerializedName("approximate_only") val approximateOnly: Boolean = true,
    val entries: List<DonorMapEntryResponse> = emptyList(),
)

data class DonorMapEntryResponse(
    @SerializedName("area_label") val areaLabel: String,
    val latitude: Double,
    val longitude: Double,
    @SerializedName("radius_meters") val radiusMeters: Int,
    @SerializedName("blood_type") val bloodType: String,
    val availability: String,
    @SerializedName("freshness_at") val freshnessAt: String,
    @SerializedName("freshness_age_minutes") val freshnessAgeMinutes: Int,
    @SerializedName("is_stale") val isStale: Boolean = false,
)

data class DonorMapVisibilityRequest(
    @SerializedName("map_visible") val mapVisible: Boolean,
    @SerializedName("exact_location_sharing_enabled") val exactLocationSharingEnabled: Boolean = false,
)

data class DonorMapVisibilityResponse(
    @SerializedName("donor_id") val donorId: String,
    @SerializedName("map_visible") val mapVisible: Boolean,
    @SerializedName("exact_location_sharing_enabled") val exactLocationSharingEnabled: Boolean,
    @SerializedName("map_visibility_updated_at") val mapVisibilityUpdatedAt: String? = null,
    @SerializedName("freshness_at") val freshnessAt: String? = null,
)

data class LocationShareResponse(
    @SerializedName("request_id") val requestId: String,
    @SerializedName("donor_id") val donorId: String,
    val status: String,
    @SerializedName("shared_at") val sharedAt: String? = null,
    @SerializedName("expires_at") val expiresAt: String? = null,
    @SerializedName("revoked_at") val revokedAt: String? = null,
)

data class ExactLocationResponse(
    @SerializedName("request_id") val requestId: String,
    @SerializedName("donor_id") val donorId: String,
    val shared: Boolean,
    @SerializedName("can_request") val canRequest: Boolean = false,
    val latitude: Double? = null,
    val longitude: Double? = null,
    @SerializedName("precision_meters") val precisionMeters: Int? = null,
    @SerializedName("freshness_at") val freshnessAt: String? = null,
    @SerializedName("expires_at") val expiresAt: String? = null,
    val reason: String? = null,
)

data class ConversationResponse(
    @SerializedName("conversation_id") val conversationId: String,
    @SerializedName("request_id") val requestId: String,
    @SerializedName("donor_id") val donorId: String,
    @SerializedName("requester_id") val requesterId: String,
    @SerializedName("participant_name") val participantName: String = "LifeLink participant",
    @SerializedName("last_message_at") val lastMessageAt: String? = null,
    @SerializedName("created_at") val createdAt: String,
    @SerializedName("last_message_preview") val lastMessagePreview: String? = null,
    @SerializedName("unread_count") val unreadCount: Int = 0,
)

data class MessageRequest(
    val body: String,
    @SerializedName("idempotency_key") val idempotencyKey: String? = null,
    @SerializedName("attachment_id") val attachmentId: String? = null,
)
data class AttachmentRegistrationRequest(
    @SerializedName("attachment_id") val attachmentId: String,
    @SerializedName("storage_path") val storagePath: String,
    @SerializedName("file_name") val fileName: String,
    @SerializedName("mime_type") val mimeType: String,
    @SerializedName("size_bytes") val sizeBytes: Long,
    val sha256: String,
)
data class AttachmentResponse(
    @SerializedName("attachment_id") val attachmentId: String,
    @SerializedName("conversation_id") val conversationId: String,
    @SerializedName("uploader_id") val uploaderId: String,
    @SerializedName("storage_path") val storagePath: String,
    @SerializedName("file_name") val fileName: String,
    @SerializedName("mime_type") val mimeType: String,
    @SerializedName("size_bytes") val sizeBytes: Long,
    val sha256: String,
    @SerializedName("created_at") val createdAt: String,
)
data class ConversationReadRequest(@SerializedName("through_message_id") val throughMessageId: String)
data class ConversationReadResponse(
    @SerializedName("conversation_id") val conversationId: String,
    @SerializedName("last_read_message_id") val lastReadMessageId: String,
    @SerializedName("last_read_at") val lastReadAt: String,
    @SerializedName("unread_count") val unreadCount: Int = 0,
)
data class ConversationTypingRequest(@SerializedName("is_typing") val isTyping: Boolean)
data class ConversationTypingResponse(@SerializedName("other_typing") val otherTyping: Boolean)

data class MessageResponse(
    @SerializedName("message_id") val messageId: String,
    @SerializedName("conversation_id") val conversationId: String,
    @SerializedName("sender_id") val senderId: String,
    val body: String,
    @SerializedName("created_at") val createdAt: String,
    @SerializedName("saved_by_me") val savedByMe: Boolean = false,
    @SerializedName("read_by_recipient") val readByRecipient: Boolean = false,
    val attachment: AttachmentResponse? = null,
)

data class SavedMessageResponse(
    @SerializedName("message_id") val messageId: String,
    @SerializedName("conversation_id") val conversationId: String,
    @SerializedName("sender_id") val senderId: String,
    val body: String,
    @SerializedName("created_at") val createdAt: String,
    @SerializedName("saved_at") val savedAt: String,
    val attachment: AttachmentResponse? = null,
)

data class ContactShareRequest(val field: String, val value: String)

data class ContactShareResponse(
    @SerializedName("share_id") val shareId: String,
    @SerializedName("conversation_id") val conversationId: String,
    @SerializedName("shared_by") val sharedBy: String,
    val field: String,
    val value: String,
    @SerializedName("created_at") val createdAt: String,
)

data class ConversationModerationRequest(val reason: String = "")

data class ConversationModerationResponse(
    @SerializedName("conversation_id") val conversationId: String,
    val action: String,
    val accepted: Boolean = true,
)

data class NearbyFacilitiesResponse(
    val facilities: List<NearbyFacilityResponse>,
    val latitude: Double,
    val longitude: Double,
    @SerializedName("radius_km") val radiusKm: Double,
    val source: String,
    @SerializedName("source_attribution") val sourceAttribution: String,
    @SerializedName("retrieved_at") val retrievedAt: String,
    val stale: Boolean = false,
)

data class NearbyFacilityResponse(
    val id: String,
    val name: String,
    val category: String,
    val latitude: Double,
    val longitude: Double,
    @SerializedName("distance_km") val distanceKm: Double,
    val area: String? = null,
    val phone: String? = null,
    val website: String? = null,
    val source: String = "OpenStreetMap",
    @SerializedName("source_attribution") val sourceAttribution: String = "© OpenStreetMap contributors",
    @SerializedName("source_updated_at") val sourceUpdatedAt: String? = null,
)
