package com.lifelink.app.data.repository

import com.lifelink.app.data.local.UpdateDao
import com.lifelink.app.data.local.UpdateEntity
import com.lifelink.app.data.remote.LifeLinkApi
import com.lifelink.app.domain.UpdateItem
import com.lifelink.app.domain.UpdateType
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.io.IOException

private const val SAFE_UPDATE_BODY = "Open LifeLink to view this update."
private const val RECENT_NOTIFICATION_ALERT_WINDOW_MILLIS = 24L * 60L * 60L * 1000L
private const val HTTP_NOT_FOUND = 404

internal fun updateTypeForEventType(eventType: String): UpdateType = when (eventType.lowercase()) {
    "contact_request", "contact_status" -> UpdateType.CONTACT_STATUS
    "donor_response" -> UpdateType.DONOR_RESPONSE
    "location_share" -> UpdateType.LOCATION_SHARE
    "message" -> UpdateType.MESSAGE
    "contact_share" -> UpdateType.CONTACT_SHARE
    "request_status" -> UpdateType.REQUEST_STATUS
    "account" -> UpdateType.ACCOUNT
    else -> UpdateType.SYSTEM
}

internal fun UpdateType.safeTitle(): String = when (this) {
    UpdateType.REQUEST_STATUS -> "Request status updated"
    UpdateType.DONOR_RESPONSE -> "A donor responded"
    UpdateType.CONTACT_STATUS -> "Contact request updated"
    UpdateType.MESSAGE -> "New LifeLink message"
    UpdateType.CONTACT_SHARE -> "Contact details shared"
    UpdateType.LOCATION_SHARE -> "Location shared"
    UpdateType.ACCOUNT -> "Account update"
    UpdateType.SYSTEM -> "LifeLink update"
}

class UpdatesRepository(private val dao: UpdateDao, private val ownerId: String, private val api: LifeLinkApi? = null) {
    init {
        require(ownerId.isNotBlank())
    }

    fun observe(): Flow<List<UpdateItem>> =
        dao.observeAll(ownerId).map { updates -> updates.map(UpdateEntity::toDomain) }

    suspend fun recordIfAbsent(
        id: String,
        type: UpdateType,
        requestId: String? = null,
        actionKey: String? = null,
        createdAtEpochMillis: Long = System.currentTimeMillis(),
        notificationPosted: Boolean = true,
    ): Boolean =
        dao.insertIfAbsent(
            UpdateEntity(
                ownerId = ownerId,
                id = id,
                type = type.name,
                title = type.safeTitle(),
                body = SAFE_UPDATE_BODY,
                createdAtEpochMillis = createdAtEpochMillis,
                requestId = requestId,
                actionKey = actionKey,
                isRead = false,
                notificationPosted = notificationPosted,
            ),
        ) != -1L

    suspend fun record(
        id: String,
        type: UpdateType,
        requestId: String? = null,
        actionKey: String? = null,
        createdAtEpochMillis: Long = System.currentTimeMillis(),
    ) {
        val existing = dao.findById(ownerId, id)
        dao.upsert(
            UpdateEntity(
                ownerId = ownerId,
                id = id,
                type = type.name,
                title = type.safeTitle(),
                body = SAFE_UPDATE_BODY,
                createdAtEpochMillis = createdAtEpochMillis,
                requestId = requestId,
                actionKey = actionKey,
                isRead = existing?.isRead ?: false,
                notificationPosted = existing?.notificationPosted ?: true,
            ),
        )
    }

    suspend fun sync() {
        val client = api ?: return
        val response = client.notifications()
        if (!response.isSuccessful) {
            throw IOException("Notifications could not be synchronized (${response.code()}).")
        }
        val remoteItems = response.body()
            ?: throw IOException("Notifications returned an empty response.")
        remoteItems.forEach { remote ->
            val type = updateTypeForEventType(remote.eventType)
            val title = type.safeTitle()
            val actionKey = if (remote.requestId != null) "request" else "updates"
            // New, recent server inbox rows remain eligible for their matching FCM
            // alert. Historical rows are considered handled, and updates to existing
            // rows never overwrite the worker's delivery marker.
            val notificationAlreadyStale =
                remote.createdAtEpochMillis < System.currentTimeMillis() - RECENT_NOTIFICATION_ALERT_WINDOW_MILLIS
            dao.insertIfAbsent(
                UpdateEntity(
                    ownerId = ownerId,
                    id = remote.id,
                    type = type.name,
                    title = title,
                    body = SAFE_UPDATE_BODY,
                    createdAtEpochMillis = remote.createdAtEpochMillis,
                    requestId = remote.requestId,
                    actionKey = actionKey,
                    isRead = remote.isRead,
                    notificationPosted = notificationAlreadyStale,
                ),
            )
            dao.updateFromServer(
                ownerId = ownerId,
                id = remote.id,
                type = type.name,
                title = title,
                body = SAFE_UPDATE_BODY,
                createdAtEpochMillis = remote.createdAtEpochMillis,
                requestId = remote.requestId,
                actionKey = actionKey,
                isRead = remote.isRead,
            )
        }
    }

    suspend fun markRead(id: String) {
        api?.let { client ->
            val response = client.markNotificationRead(id)
            // A 404 can be a legacy local-only FCM item created before the durable inbox existed.
            if (!response.isSuccessful && response.code() != HTTP_NOT_FOUND) {
                throw IOException("Notification read state could not be synchronized (${response.code()}).")
            }
        }
        dao.markRead(ownerId, id)
    }

    suspend fun markAllRead() {
        api?.let { client ->
            val response = client.markAllNotificationsRead()
            if (!response.isSuccessful) {
                throw IOException("Notification read state could not be synchronized (${response.code()}).")
            }
        }
        dao.markAllRead(ownerId)
    }
}

private fun UpdateEntity.toDomain() = UpdateItem(
    id = id,
    type = runCatching { UpdateType.valueOf(type) }.getOrDefault(UpdateType.SYSTEM),
    title = title,
    body = body,
    createdAtEpochMillis = createdAtEpochMillis,
    requestId = requestId,
    actionKey = actionKey,
    isRead = isRead,
)
