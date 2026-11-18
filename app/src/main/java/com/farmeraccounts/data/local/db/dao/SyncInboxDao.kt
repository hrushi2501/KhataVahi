package com.farmeraccounts.data.local.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.farmeraccounts.data.local.db.entity.SyncInboxEntity

@Dao
interface SyncInboxDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(row: SyncInboxEntity)
    @Query("SELECT * FROM sync_inbox WHERE id = :id LIMIT 1")
    suspend fun get(id: String): SyncInboxEntity?
    @Query("SELECT * FROM sync_inbox ORDER BY owner_id, sequence_id")
    suspend fun getAll(): List<SyncInboxEntity>
    @Query("SELECT * FROM sync_inbox WHERE owner_id = :owner AND applied = 0 ORDER BY sequence_id LIMIT 100")
    suspend fun pending(owner: String): List<SyncInboxEntity>
    @Query("UPDATE sync_inbox SET applied = 1 WHERE id = :id")
    suspend fun markApplied(id: String)
    @Query("SELECT COUNT(*) FROM sync_inbox WHERE owner_id = :owner AND applied = 0")
    suspend fun pendingCount(owner: String): Int
}
