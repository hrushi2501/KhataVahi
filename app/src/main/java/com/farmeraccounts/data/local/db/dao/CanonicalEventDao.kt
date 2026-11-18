package com.farmeraccounts.data.local.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.farmeraccounts.data.local.db.entity.CanonicalEventEntity

@Dao
interface CanonicalEventDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(row: CanonicalEventEntity)
    @Query("SELECT * FROM canonical_events WHERE id = :id LIMIT 1")
    suspend fun get(id: String): CanonicalEventEntity?
    @Query("SELECT * FROM canonical_events ORDER BY id")
    suspend fun getAll(): List<CanonicalEventEntity>
}
