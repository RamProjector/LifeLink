package com.lifelink.app.data.local

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "updates", primaryKeys = ["ownerId", "id"])
data class UpdateEntity(
    val ownerId: String,
    val id: String,
    val type: String,
    val title: String,
    val body: String,
    val createdAtEpochMillis: Long,
    val requestId: String?,
    val actionKey: String?,
    val isRead: Boolean,
    @ColumnInfo(defaultValue = "1") val notificationPosted: Boolean = true
)

@Dao
interface UpdateDao {
    @Query("SELECT * FROM updates WHERE ownerId = :ownerId ORDER BY createdAtEpochMillis DESC")
    fun observeAll(ownerId: String): Flow<List<UpdateEntity>>

    @Query("SELECT * FROM updates WHERE ownerId = :ownerId AND id = :id LIMIT 1")
    suspend fun findById(ownerId: String, id: String): UpdateEntity?

    @Query(
        """
        SELECT * FROM updates
        WHERE ownerId = :ownerId
          AND notificationPosted = 0
          AND createdAtEpochMillis >= :cutoffEpochMillis
          AND (
              :cursorCreatedAt IS NULL
              OR createdAtEpochMillis > :cursorCreatedAt
              OR (createdAtEpochMillis = :cursorCreatedAt AND id > :cursorId)
          )
        ORDER BY createdAtEpochMillis ASC, id ASC
        LIMIT 50
        """,
    )
    suspend fun findPendingNotifications(
        ownerId: String,
        cutoffEpochMillis: Long,
        cursorCreatedAt: Long?,
        cursorId: String?,
    ): List<UpdateEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(update: UpdateEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(update: UpdateEntity): Long

    @Suppress("LongParameterList")
    @Query(
        """
        UPDATE updates SET
            type = :type,
            title = :title,
            body = :body,
            createdAtEpochMillis = :createdAtEpochMillis,
            requestId = :requestId,
            actionKey = :actionKey,
            isRead = :isRead
        WHERE ownerId = :ownerId AND id = :id
        """,
    )
    suspend fun updateFromServer(
        ownerId: String,
        id: String,
        type: String,
        title: String,
        body: String,
        createdAtEpochMillis: Long,
        requestId: String?,
        actionKey: String?,
        isRead: Boolean,
    )

    @Query("UPDATE updates SET notificationPosted = 1 WHERE ownerId = :ownerId AND id = :id")
    suspend fun markNotificationPosted(ownerId: String, id: String)

    @Query("UPDATE updates SET isRead = 1 WHERE ownerId = :ownerId AND id = :id")
    suspend fun markRead(ownerId: String, id: String)

    @Query("UPDATE updates SET isRead = 1 WHERE ownerId = :ownerId")
    suspend fun markAllRead(ownerId: String)

    @Query("DELETE FROM updates WHERE ownerId = :ownerId")
    suspend fun clearAll(ownerId: String)
}
