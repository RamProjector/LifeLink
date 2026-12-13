package com.lifelink.app.data.repository

import com.lifelink.app.data.local.UpdateDao
import com.lifelink.app.data.local.UpdateEntity
import com.lifelink.app.domain.UpdateType
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdatesRepositoryPrivacyTest {
    @Test
    fun recordAlwaysStoresGenericCopyAndPreservesReadState() = runBlocking {
        val dao = FakeUpdateDao()
        val repository = UpdatesRepository(dao, "account-a")
        dao.upsert(
            UpdateEntity(
                ownerId = "account-a",
                id = "event-1",
                type = UpdateType.MESSAGE.name,
                title = "Old private title",
                body = "Old private body",
                createdAtEpochMillis = 10,
                requestId = "request-1",
                actionKey = "request",
                isRead = true,
                notificationPosted = false,
            ),
        )

        repository.record(
            id = "event-1",
            type = UpdateType.REQUEST_STATUS,
            requestId = "request-1",
            actionKey = "request",
            createdAtEpochMillis = 20,
        )

        val stored = dao.findById("account-a", "event-1")!!
        assertEquals("Request status updated", stored.title)
        assertEquals("Open LifeLink to view this update.", stored.body)
        assertEquals(20L, stored.createdAtEpochMillis)
        assertEquals("request-1", stored.requestId)
        assertEquals("request", stored.actionKey)
        assertTrue(stored.isRead)
        assertFalse(stored.notificationPosted)
        assertFalse(stored.title.contains("Facility"))
        assertFalse(stored.body.contains("medical"))
    }

    @Test
    fun pendingNotificationBatchesUseStableAccountScopedCursor() = runBlocking {
        val dao = FakeUpdateDao()
        repeat(51) { index ->
            dao.upsert(
                UpdateEntity(
                    ownerId = "account-a",
                    id = "event-${index.toString().padStart(2, '0')}",
                    type = UpdateType.SYSTEM.name,
                    title = "LifeLink update",
                    body = "Open LifeLink to view this update.",
                    createdAtEpochMillis = 100,
                    requestId = null,
                    actionKey = null,
                    isRead = false,
                    notificationPosted = false,
                ),
            )
        }
        dao.upsert(
            UpdateEntity(
                ownerId = "account-b",
                id = "other-account",
                type = UpdateType.SYSTEM.name,
                title = "LifeLink update",
                body = "Open LifeLink to view this update.",
                createdAtEpochMillis = 100,
                requestId = null,
                actionKey = null,
                isRead = false,
                notificationPosted = false,
            ),
        )

        val firstBatch = dao.findPendingNotifications("account-a", 0, null, null)
        assertEquals(50, firstBatch.size)
        val last = firstBatch.last()
        val secondBatch = dao.findPendingNotifications(
            "account-a",
            0,
            last.createdAtEpochMillis,
            last.id,
        )

        assertEquals(listOf("event-50"), secondBatch.map { it.id })
    }
    @Test
    fun serverEventTypesRetainTheirSpecificUpdateCategories() {
        assertEquals(UpdateType.REQUEST_STATUS, updateTypeForEventType("request_status"))
        assertEquals(UpdateType.ACCOUNT, updateTypeForEventType("account"))
        assertEquals(UpdateType.CONTACT_STATUS, updateTypeForEventType("contact_request"))
        assertEquals(UpdateType.SYSTEM, updateTypeForEventType("unknown_event"))
    }

    @Test
    fun repositoryOnlyObservesRowsForItsOwner() = runBlocking {
        val dao = FakeUpdateDao()
        dao.upsert(
            UpdateEntity(
                ownerId = "account-a",
                id = "a",
                type = "SYSTEM",
                title = "LifeLink update",
                body = "Open LifeLink to view this update.",
                createdAtEpochMillis = 1,
                requestId = null,
                actionKey = null,
                isRead = false,
            ),
        )
        dao.upsert(
            UpdateEntity(
                ownerId = "account-b",
                id = "b",
                type = "SYSTEM",
                title = "LifeLink update",
                body = "Open LifeLink to view this update.",
                createdAtEpochMillis = 2,
                requestId = null,
                actionKey = null,
                isRead = false,
            ),
        )

        val items = UpdatesRepository(dao, "account-a").observe().first()
        assertEquals(1, items.size)
        assertEquals("a", items.single().id)
    }

    private class FakeUpdateDao : UpdateDao {
        private val rows = linkedMapOf<Pair<String, String>, UpdateEntity>()
        private val state = MutableStateFlow<List<UpdateEntity>>(emptyList())

        override fun observeAll(ownerId: String): Flow<List<UpdateEntity>> =
            state.map { values -> values.filter { it.ownerId == ownerId } }

        override suspend fun findById(ownerId: String, id: String): UpdateEntity? =
            rows[ownerId to id]

        override suspend fun findPendingNotifications(
            ownerId: String,
            cutoffEpochMillis: Long,
            cursorCreatedAt: Long?,
            cursorId: String?,
        ): List<UpdateEntity> = rows.values
            .filter {
                it.ownerId == ownerId && !it.notificationPosted &&
                    it.createdAtEpochMillis >= cutoffEpochMillis &&
                    (
                        cursorCreatedAt == null ||
                            it.createdAtEpochMillis > cursorCreatedAt ||
                            (it.createdAtEpochMillis == cursorCreatedAt && it.id > cursorId.orEmpty())
                    )
            }
            .sortedWith(compareBy<UpdateEntity> { it.createdAtEpochMillis }.thenBy { it.id })
            .take(50)

        override suspend fun upsert(update: UpdateEntity) {
            rows[update.ownerId to update.id] = update
            state.value = rows.values.toList()
        }

        override suspend fun insertIfAbsent(update: UpdateEntity): Long {
            val key = update.ownerId to update.id
            if (rows.containsKey(key)) return -1L
            rows[key] = update
            state.value = rows.values.toList()
            return 1L
        }

        override suspend fun updateFromServer(
            ownerId: String,
            id: String,
            type: String,
            title: String,
            body: String,
            createdAtEpochMillis: Long,
            requestId: String?,
            actionKey: String?,
            isRead: Boolean,
        ) {
            rows[ownerId to id]?.let { existing ->
                rows[ownerId to id] = existing.copy(
                    type = type,
                    title = title,
                    body = body,
                    createdAtEpochMillis = createdAtEpochMillis,
                    requestId = requestId,
                    actionKey = actionKey,
                    isRead = isRead,
                )
            }
            state.value = rows.values.toList()
        }

        override suspend fun markNotificationPosted(ownerId: String, id: String) {
            rows[ownerId to id]?.let { rows[ownerId to id] = it.copy(notificationPosted = true) }
            state.value = rows.values.toList()
        }

        override suspend fun markRead(ownerId: String, id: String) {
            rows[ownerId to id]?.let { rows[ownerId to id] = it.copy(isRead = true) }
            state.value = rows.values.toList()
        }

        override suspend fun markAllRead(ownerId: String) {
            rows.entries.toList().forEach { entry ->
                if (entry.key.first == ownerId) {
                    rows[entry.key] = entry.value.copy(isRead = true)
                }
            }
            state.value = rows.values.toList()
        }

        override suspend fun clearAll(ownerId: String) {
            rows.keys.removeAll { it.first == ownerId }
            state.value = rows.values.toList()
        }
    }
}
