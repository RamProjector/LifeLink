package com.lifelink.app.data.local

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase

@Dao
interface EmergencyRequestDraftDao {
    @Query("SELECT * FROM emergency_request_drafts WHERE ownerId = :ownerId AND id = :id LIMIT 1")
    suspend fun findById(ownerId: String, id: String): EmergencyRequestDraftEntity?

    @Query(
        """
        SELECT draft.*
        FROM emergency_request_drafts AS draft
        WHERE draft.ownerId = :ownerId
          AND NOT EXISTS (
              SELECT 1
              FROM pending_submissions AS pending
              WHERE pending.ownerId = draft.ownerId
                AND pending.id = draft.id
          )
        ORDER BY draft.updatedAtEpochMillis DESC
        LIMIT 1
        """,
    )
    suspend fun findLatestUnqueued(ownerId: String): EmergencyRequestDraftEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(draft: EmergencyRequestDraftEntity)

    @Query("DELETE FROM emergency_request_drafts WHERE ownerId = :ownerId AND id = :id")
    suspend fun deleteById(ownerId: String, id: String)

    @Query("DELETE FROM emergency_request_drafts WHERE ownerId = :ownerId")
    suspend fun clearAll(ownerId: String)
}

@Database(
    entities = [
        EmergencyRequestDraftEntity::class,
        PendingSubmissionEntity::class,
        ActiveRequestEntity::class,
        DonorProfileEntity::class,
        DonorRequestEntity::class,
        UpdateEntity::class,
    ],
    version = 12,
    exportSchema = false,
)
abstract class LifeLinkDatabase : RoomDatabase() {
    abstract fun emergencyRequestDraftDao(): EmergencyRequestDraftDao
    abstract fun pendingSubmissionDao(): PendingSubmissionDao
    abstract fun activeRequestDao(): ActiveRequestDao
    abstract fun donorDao(): DonorDao
    abstract fun updateDao(): UpdateDao

    suspend fun clearLocalAccountData(ownerId: String) = withTransaction {
        emergencyRequestDraftDao().clearAll(ownerId)
        pendingSubmissionDao().clearAll(ownerId)
        activeRequestDao().clearAll(ownerId)
        donorDao().clearAll(ownerId)
        updateDao().clearAll(ownerId)
    }

    companion object {
        @Volatile private var instance: LifeLinkDatabase? = null

        fun getInstance(context: Context): LifeLinkDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    LifeLinkDatabase::class.java,
                    "lifelink.db",
                ).addMigrations(
                    migration6To7,
                    migration7To8,
                    migration8To9,
                    migration9To10,
                    migration10To11,
                    migration11To12,
                    migration10To11,
                    migration11To12,
                ).fallbackToDestructiveMigrationFrom(1, 2, 3, 4, 5).build().also {
                    instance =
                        it
                }
            }

        internal val migration6To7 = object : Migration(6, 7) {
            override fun migrate(database: SupportSQLiteDatabase) {
                // Preserve legacy rows, but never assign unowned data to a signed-in user.
                addOwnerIfMissing(database, "active_requests")
            }
        }

        internal val migration7To8 = object : Migration(7, 8) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE donor_requests RENAME TO donor_requests_legacy")
                database.execSQL(
                    """
                    CREATE TABLE donor_requests (
                        donorId TEXT NOT NULL,
                        requestId TEXT NOT NULL,
                        bloodType TEXT NOT NULL,
                        units INTEGER NOT NULL,
                        urgency TEXT NOT NULL,
                        facilityName TEXT NOT NULL,
                        area TEXT NOT NULL,
                        distanceKm REAL NOT NULL,
                        response TEXT,
                        PRIMARY KEY(donorId, requestId)
                    )
                    """.trimIndent(),
                )
                database.execSQL(
                    """
                    INSERT INTO donor_requests
                    SELECT '', requestId, bloodType, units, urgency, facilityName, area, distanceKm, response
                    FROM donor_requests_legacy
                    """.trimIndent(),
                )
                database.execSQL("DROP TABLE donor_requests_legacy")
            }
        }

        internal val migration8To9 = object : Migration(8, 9) {
            override fun migrate(database: SupportSQLiteDatabase) {
                // Some v7/v8 installs predate ownerId on active_requests.
                addOwnerIfMissing(database, "active_requests")
                for (table in listOf("emergency_request_drafts", "pending_submissions", "updates")) {
                    migrateOwnedTable(database, table)
                }
            }
        }

        internal val migration9To10 = object : Migration(9, 10) {
            override fun migrate(database: SupportSQLiteDatabase) {
                // Existing drafts predate source attribution; never infer it from coordinates.
                database.execSQL(
                    "ALTER TABLE emergency_request_drafts " +
                        "ADD COLUMN locationSource TEXT NOT NULL DEFAULT 'unknown'",
                )
            }
        }

        // Version 11 reserves a safe upgrade boundary for installs already on v10.
        internal val migration10To11 = object : Migration(10, 11) {
            override fun migrate(database: SupportSQLiteDatabase) = Unit
        }

        // Historical notification previews may contain patient, facility, contact, or location data.
        // Preserve ownership, event identity, timestamps, read state, and navigation metadata.
        internal val migration11To12 = object : Migration(11, 12) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    """
                    UPDATE updates
                    SET title = CASE type
                        WHEN 'MESSAGE' THEN 'New LifeLink message'
                        WHEN 'CONTACT_SHARE' THEN 'Contact details shared'
                        WHEN 'LOCATION_SHARE' THEN 'Location shared'
                        WHEN 'DONOR_RESPONSE' THEN 'A donor responded'
                        WHEN 'CONTACT_STATUS' THEN 'Contact request updated'
                        WHEN 'REQUEST_STATUS' THEN 'Request status updated'
                        ELSE 'LifeLink update'
                    END,
                    body = 'Open LifeLink to view this update.'
                    WHERE type IN (
                        'MESSAGE', 'CONTACT_SHARE', 'LOCATION_SHARE',
                        'DONOR_RESPONSE', 'CONTACT_STATUS', 'REQUEST_STATUS'
                    )
                    """.trimIndent(),
                )
            }
        }

        internal val migration10To11 = object : Migration(10, 11) {
            override fun migrate(database: SupportSQLiteDatabase) {
                // Existing notification previews may contain private payload text.
                // Redact historical local Updates rows without changing ownership,
                // read state, timestamps, request links, or event identity.
                database.execSQL(
                    """
                    UPDATE updates
                    SET title = CASE UPPER(type)
                        WHEN 'MESSAGE' THEN 'New LifeLink message'
                        WHEN 'CONTACT_SHARE' THEN 'Contact details shared'
                        WHEN 'LOCATION_SHARE' THEN 'Location shared'
                        WHEN 'DONOR_RESPONSE' THEN 'A donor responded'
                        WHEN 'CONTACT_STATUS' THEN 'Contact request updated'
                        ELSE 'LifeLink update'
                    END,
                    body = 'Open LifeLink to view this update.'
                    WHERE UPPER(type) IN (
                        'MESSAGE', 'CONTACT_SHARE', 'LOCATION_SHARE',
                        'DONOR_RESPONSE', 'CONTACT_STATUS'
                    )
                    """.trimIndent(),
                )
            }
        }

        internal val migration11To12 = object : Migration(11, 12) {
            override fun migrate(database: SupportSQLiteDatabase) {
                // Request-status previews can contain facility, patient, or location details.
                // Redact historical rows while preserving identity, ownership, read state,
                // timestamps, and request navigation metadata.
                database.execSQL(
                    """
                    UPDATE updates
                    SET title = 'Request status updated',
                        body = 'Open LifeLink to view this update.'
                    WHERE UPPER(type) = 'REQUEST_STATUS'
                    """.trimIndent(),
                )
            }
        }

        private fun addOwnerIfMissing(database: SupportSQLiteDatabase, table: String) {
            val hasOwner = database.query("PRAGMA table_info(`$table`)").use { cursor ->
                val name = cursor.getColumnIndexOrThrow("name")
                var found = false
                while (cursor.moveToNext()) if (cursor.getString(name) == "ownerId") found = true
                found
            }
            if (!hasOwner) database.execSQL("ALTER TABLE `$table` ADD COLUMN ownerId TEXT NOT NULL DEFAULT ''")
        }

        private fun migrateOwnedTable(database: SupportSQLiteDatabase, table: String) {
            val columns = mutableListOf<String>()
            val definitions = mutableListOf<String>()
            var ownerExpression = "''"
            database.query("PRAGMA table_info(`$table`)").use { cursor ->
                while (cursor.moveToNext()) {
                    val name = cursor.getString(cursor.getColumnIndexOrThrow("name"))
                    if (name == "ownerId") {
                        ownerExpression = "COALESCE(`ownerId`, '')"
                        continue
                    }
                    val type = cursor.getString(cursor.getColumnIndexOrThrow("type"))
                    val required = cursor.getInt(cursor.getColumnIndexOrThrow("notnull")) == 1
                    columns += "`$name`"
                    definitions += "`$name` $type" +
                        if (required) " NOT NULL" else ""
                }
            }
            database.execSQL(
                "CREATE TABLE `${table}_owned` (ownerId TEXT NOT NULL, ${definitions.joinToString()}, PRIMARY KEY(ownerId, id))",
            )
            database.execSQL("INSERT INTO `${table}_owned` SELECT $ownerExpression, ${columns.joinToString()} FROM `$table`")
            database.execSQL("DROP TABLE `$table`")
            database.execSQL("ALTER TABLE `${table}_owned` RENAME TO `$table`")
        }
    }
}
