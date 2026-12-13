package com.lifelink.app.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lifelink.app.data.local.LifeLinkDatabase
import com.lifelink.app.data.local.UpdateEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = android.app.Application::class)
class DatabaseMigrationTest {
    @Test
    fun version8PreservesOwnedRequestsAndQuarantinesUnownedRows() = verifyMigration(8)

    @Test
    fun version7PreservesLegacyRowsWithEmptyOwner() = verifyMigration(7)

    @Test
    fun version6MigratesWithoutDestructiveReset() = verifyMigration(6)

    @Test
    fun version8AlreadyOwnedRowsRetainTheirOwner() = verifyMigration(8, ownedLegacyRows = true)

    private fun verifyMigration(version: Int, ownedLegacyRows: Boolean = false) = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "migration-$version.db"
        context.deleteDatabase(name)
        createLegacyDatabase(context, name, version, ownedLegacyRows)
        val migrated = openMigratedDatabase(context, name)
        try {
            assertMigrationResults(migrated, version, ownedLegacyRows)
        } finally {
            migrated.close()
            context.deleteDatabase(name)
        }
    }

    private fun createLegacyDatabase(
        context: Context,
        name: String,
        version: Int,
        ownedLegacyRows: Boolean,
    ) {
        var schema = javaClass.getResource("/database-v8.sql")!!.readText()
        if (version < 7) schema = schema.replace("  ownerId TEXT NOT NULL,\n", "")
        if (version < 8) {
            schema = schema.replace("  donorId TEXT NOT NULL,\n  requestId", "  requestId")
                .replace("PRIMARY KEY(donorId, requestId)", "PRIMARY KEY(requestId)")
        }
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { old ->
            schema.split(';').filter { it.isNotBlank() }.forEach(old::execSQL)
            insertLegacyRows(old, version, ownedLegacyRows)
            old.version = version
        }
    }

    private fun insertLegacyRequestDraft(database: SQLiteDatabase) {
        database.execSQL(
            """
            INSERT INTO emergency_request_drafts (
                id, bloodType, units, typeUnknown, urgency, responseDeadline, note,
                facilityId, facilityName, facilityArea, facilityVerified,
                requesterLatitude, requesterLongitude, locationPrecisionMeters,
                contactMethod, genuineRequestConfirmed, sharingConsentConfirmed,
                aiMatchingEnabled, updatedAtEpochMillis
            ) VALUES (
                'legacy-request-draft', 'O_NEG', 1, 0, 'URGENT', 'Today',
                'Saved before source migration', NULL, NULL, NULL, 0,
                11.2433, 125.0, 100, 'IN_APP', 1, 1, 1, 1
            )
            """.trimIndent(),
        )
    }

    private fun insertLegacyRows(old: SQLiteDatabase, version: Int, ownedLegacyRows: Boolean) {
        insertLegacyRequestDraft(old)
        insertLegacySubmissionAndUpdates(old)
        insertLegacyRequestRows(old, version)
        if (ownedLegacyRows) assignLegacyOwnership(old)
    }

    private fun insertLegacySubmissionAndUpdates(old: SQLiteDatabase) {
        old.execSQL(
            """
            INSERT INTO pending_submissions
            VALUES ('legacy-draft', '{}', 2, 'offline', 1)
            """.trimIndent(),
        )
        old.execSQL(
            """
            INSERT INTO updates
            VALUES ('legacy-event', 'SYSTEM', 'Private title', 'Private body', 1, NULL, NULL, 0)
            """.trimIndent(),
        )
        old.execSQL(
            """
            INSERT INTO updates
            VALUES ('legacy-private-event', 'MESSAGE', 'Private sender', 'Sensitive chat content', 2, 'request-1', 'request', 1)
            """.trimIndent(),
        )
        old.execSQL(
            """
            INSERT INTO updates
            VALUES ('legacy-request-status', 'REQUEST_STATUS', 'Private facility details', 'Patient and location details', 7, 'request-status-1', 'request', 1)
            """.trimIndent(),
        )
        listOf(
            "CONTACT_SHARE" to "Contact details shared",
            "LOCATION_SHARE" to "Location shared",
            "DONOR_RESPONSE" to "A donor responded",
            "CONTACT_STATUS" to "Contact request updated",
        ).forEachIndexed { index, (type, _) ->
            old.execSQL(
                "INSERT INTO updates VALUES (?, ?, ?, ?, ?, NULL, NULL, 0)",
                arrayOf("legacy-private-$index", type, "Private title", "Sensitive payload", index + 3),
            )
        }
    }

    private fun insertLegacyRequestRows(old: SQLiteDatabase, version: Int) {
        val ownerColumn = if (version >= 7) "ownerId," else ""
        val ownerValue =
            when (version) {
                8 -> "'alice',"
                7 -> "'',"
                else -> ""
            }
        old.execSQL(
            """
            INSERT INTO active_requests (
                requestId, ${ownerColumn}status, notificationsCreated, matchesResponded,
                reason, lastUpdatedEpochMillis
            ) VALUES (
                'request', $ownerValue'MATCHING', 0, 0, NULL, 1
            )
            """.trimIndent(),
        )
        val donorColumn = if (version == 8) "donorId," else ""
        val donorValue = if (version == 8) "'alice'," else ""
        old.execSQL(
            """
            INSERT INTO donor_requests (
                ${donorColumn}requestId, bloodType, units, urgency, facilityName,
                area, distanceKm, response
            ) VALUES (
                $donorValue'donor-request', 'O-', 1, 'urgent', 'Hospital', 'Area', 1.0, NULL
            )
            """.trimIndent(),
        )
    }

    private fun assignLegacyOwnership(old: SQLiteDatabase) {
        val ownedTables = listOf("emergency_request_drafts", "pending_submissions", "updates")
        for (table in ownedTables) {
            old.execSQL("ALTER TABLE `$table` ADD COLUMN ownerId TEXT")
            old.execSQL("UPDATE `$table` SET ownerId = 'alice'")
        }
        old.execSQL(
            """
            INSERT INTO pending_submissions (
                id, payloadJson, attempts, createdAtEpochMillis
            ) VALUES ('legacy-null-owner', '{}', 0, 1)
            """.trimIndent(),
        )
    }

    private fun openMigratedDatabase(context: Context, name: String): LifeLinkDatabase =
        Room.databaseBuilder(context, LifeLinkDatabase::class.java, name)
            .addMigrations(
                LifeLinkDatabase.migration6To7,
                LifeLinkDatabase.migration7To8,
                LifeLinkDatabase.migration8To9,
                LifeLinkDatabase.migration9To10,
                LifeLinkDatabase.migration10To11,
                LifeLinkDatabase.migration11To12,
                LifeLinkDatabase.migration12To13,
                LifeLinkDatabase.migration13To14,
                LifeLinkDatabase.migration14To15,
                LifeLinkDatabase.migration15To16,
            )
            .allowMainThreadQueries()
            .build()

    @Test
    fun migrationCreatesAnEmptyAccountScopedChatAttachmentUploadJournal() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "migration-chat-attachment-journal.db"
        context.deleteDatabase(name)
        createLegacyDatabase(context, name, 8, ownedLegacyRows = true)
        val migrated = openMigratedDatabase(context, name)
        try {
            assertEquals(0, migrated.chatAttachmentUploadJournalDao().countForOwner("alice"))
            assertEquals(0, migrated.chatAttachmentUploadJournalDao().countForOwner("bob"))
        } finally {
            migrated.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun notificationDeliveryStateSurvivesInsertAndLegacyRowsDefaultToHandled() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "migration-notification-delivery-state.db"
        context.deleteDatabase(name)
        createLegacyDatabase(context, name, 8, ownedLegacyRows = true)
        val migrated = openMigratedDatabase(context, name)
        try {
            val dao = migrated.updateDao()
            assertEquals(true, dao.findById("alice", "legacy-event")?.notificationPosted)
            val pending = UpdateEntity(
                ownerId = "alice",
                id = "new-fcm-event",
                type = "MESSAGE",
                title = "New LifeLink message",
                body = "Open LifeLink to view this update.",
                createdAtEpochMillis = 10L,
                requestId = null,
                actionKey = "updates",
                isRead = false,
                notificationPosted = false,
            )
            dao.insertIfAbsent(pending)
            assertEquals(false, dao.findById("alice", "new-fcm-event")?.notificationPosted)
            dao.updateFromServer(
                ownerId = "alice",
                id = "new-fcm-event",
                type = "MESSAGE",
                title = "New LifeLink message",
                body = "Open LifeLink to view this update.",
                createdAtEpochMillis = 11L,
                requestId = null,
                actionKey = "updates",
                isRead = false,
            )
            // A concurrent inbox refresh must not erase the pending alert marker.
            assertEquals(false, dao.findById("alice", "new-fcm-event")?.notificationPosted)
            dao.markNotificationPosted("alice", "new-fcm-event")
            assertEquals(true, dao.findById("alice", "new-fcm-event")?.notificationPosted)
        } finally {
            migrated.close()
            context.deleteDatabase(name)
        }
    }

    @Suppress("LongMethod") // Exercises Room's generated SQL across paging and ownership boundaries.
    @Test
    fun pendingNotificationCursorUsesRealRoomSqlAndKeepsAccountBoundaries() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = Room.inMemoryDatabaseBuilder(context, LifeLinkDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val dao = database.updateDao()
            repeat(52) { index ->
                dao.upsert(
                    UpdateEntity(
                        ownerId = "account-a",
                        id = "event-${index.toString().padStart(2, '0')}",
                        type = "SYSTEM",
                        title = "LifeLink update",
                        body = "Open LifeLink to view this update.",
                        createdAtEpochMillis = 100L,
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
                    type = "SYSTEM",
                    title = "LifeLink update",
                    body = "Open LifeLink to view this update.",
                    createdAtEpochMillis = 100L,
                    requestId = null,
                    actionKey = null,
                    isRead = false,
                    notificationPosted = false,
                ),
            )

            // A previously delivered row must not re-enter the replay cursor.
            dao.markNotificationPosted("account-a", "event-00")

            val firstBatch = dao.findPendingNotifications("account-a", 0L, null, null)
            assertEquals(50, firstBatch.size)
            assertEquals("event-50", firstBatch.last().id)

            val secondBatch = dao.findPendingNotifications(
                "account-a",
                0L,
                firstBatch.last().createdAtEpochMillis,
                firstBatch.last().id,
            )
            assertEquals(listOf("event-51"), secondBatch.map { it.id })
            assertTrue(secondBatch.all { it.ownerId == "account-a" })
            assertTrue(
                dao.findPendingNotifications(
                    "account-a",
                    101L,
                    null,
                    null,
                ).isEmpty(),
            )
        } finally {
            database.close()
        }
    }

    @Test
    fun version12MigrationCreatesAnEmptyAccountScopedChatOutbox() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "migration-12-chat-outbox.db"
        context.deleteDatabase(name)
        createLegacyDatabase(context, name, 8, ownedLegacyRows = true)
        val migrated = openMigratedDatabase(context, name)
        try {
            assertEquals(0, migrated.chatOutboxDao().countForOwner("alice"))
            assertEquals(0, migrated.chatOutboxDao().countForOwner("bob"))
        } finally {
            migrated.close()
            context.deleteDatabase(name)
        }
    }

    private suspend fun assertMigrationResults(
        migrated: LifeLinkDatabase,
        version: Int,
        ownedLegacyRows: Boolean,
    ) {
        // Opening through Room validates the entire migrated schema.
        val legacyOwner = if (ownedLegacyRows) "alice" else ""
        if (!ownedLegacyRows) {
            assertNull(migrated.pendingSubmissionDao().findById("alice", "legacy-draft"))
            assertTrue(migrated.updateDao().observeAll("alice").first().isEmpty())
        } else {
            assertNotNull(migrated.pendingSubmissionDao().findById("", "legacy-null-owner"))
            assertNull(migrated.pendingSubmissionDao().findById("alice", "legacy-null-owner"))
        }
        val legacyDraft = migrated.emergencyRequestDraftDao().findById(legacyOwner, "legacy-request-draft")
        assertNotNull(legacyDraft)
        assertEquals("Saved before source migration", legacyDraft?.note)
        assertEquals("unknown", legacyDraft?.locationSource)
        assertEquals(11.2433, legacyDraft?.requesterLatitude ?: 0.0, 0.000001)
        assertEquals(
            2,
            migrated.pendingSubmissionDao().findById(legacyOwner, "legacy-draft")?.attempts,
        )
        val legacySystemUpdate = migrated.updateDao().findById(legacyOwner, "legacy-event")
        assertEquals("LifeLink update", legacySystemUpdate?.title)
        assertEquals("Open LifeLink to view this update.", legacySystemUpdate?.body)
        assertEquals(1L, legacySystemUpdate?.createdAtEpochMillis)
        assertEquals(false, legacySystemUpdate?.isRead)
        assertEquals(true, legacySystemUpdate?.notificationPosted)
        val redactedPrivateUpdate = migrated.updateDao().findById(legacyOwner, "legacy-private-event")
        assertNotNull(redactedPrivateUpdate)
        assertEquals("New LifeLink message", redactedPrivateUpdate?.title)
        assertEquals("Open LifeLink to view this update.", redactedPrivateUpdate?.body)
        assertEquals(2L, redactedPrivateUpdate?.createdAtEpochMillis)
        assertEquals("request-1", redactedPrivateUpdate?.requestId)
        assertEquals("request", redactedPrivateUpdate?.actionKey)
        assertEquals(true, redactedPrivateUpdate?.isRead)
        val requestStatusUpdate = migrated.updateDao().findById(legacyOwner, "legacy-request-status")
        assertEquals("Request status updated", requestStatusUpdate?.title)
        assertEquals("Open LifeLink to view this update.", requestStatusUpdate?.body)
        assertEquals(7L, requestStatusUpdate?.createdAtEpochMillis)
        assertEquals("request-status-1", requestStatusUpdate?.requestId)
        assertEquals("request", requestStatusUpdate?.actionKey)
        assertEquals(true, requestStatusUpdate?.isRead)
        val expectedRedactedTitles = mapOf(
            "legacy-private-0" to "Contact details shared",
            "legacy-private-1" to "Location shared",
            "legacy-private-2" to "A donor responded",
            "legacy-private-3" to "Contact request updated",
        )
        expectedRedactedTitles.forEach { (id, title) ->
            val update = migrated.updateDao().findById(legacyOwner, id)
            assertEquals(title, update?.title)
            assertEquals("Open LifeLink to view this update.", update?.body)
        }
        assertNull(migrated.activeRequestDao().observeLatest("bob").first())
        assertTrue(migrated.donorDao().observeRequests("bob").first().isEmpty())
        val expectedOwner = if (version == 8) "alice" else ""
        assertNotNull(migrated.activeRequestDao().observeLatest(expectedOwner).first())
        assertEquals(1, migrated.donorDao().observeRequests(expectedOwner).first().size)
    }
}
