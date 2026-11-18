package com.farmeraccounts.data.local.db.dao

import androidx.room.*
import com.farmeraccounts.data.local.db.entity.SyncCheckpointEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface SyncCheckpointDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(row: SyncCheckpointEntity)
    @Query("SELECT * FROM sync_checkpoints WHERE owner_id = :id LIMIT 1")
    suspend fun get(id: String): SyncCheckpointEntity?
    @Query("SELECT * FROM sync_checkpoints ORDER BY owner_id")
    suspend fun getAll(): List<SyncCheckpointEntity>
    @Upsert
    suspend fun set(row: SyncCheckpointEntity)
}
