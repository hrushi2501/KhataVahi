package com.farmeraccounts.data.local.db.dao

import androidx.room.*
import com.farmeraccounts.data.local.db.entity.ConflictEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface ConflictDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(row: ConflictEntity)
    @Query("SELECT * FROM conflicts WHERE id = :id LIMIT 1")
    suspend fun get(id: String): ConflictEntity?
    @Query("SELECT * FROM conflicts ORDER BY id")
    suspend fun getAll(): List<ConflictEntity>
    @Upsert
    suspend fun set(row: ConflictEntity)
    @Query("SELECT * FROM conflicts WHERE resolved = 0 ORDER BY id")
    fun observeUnresolved(): Flow<List<ConflictEntity>>
}
