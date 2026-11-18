package com.farmeraccounts.data.local.db.dao

import androidx.room.*
import com.farmeraccounts.data.local.db.entity.DraftEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface DraftDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(row: DraftEntity)
    @Query("SELECT * FROM drafts WHERE id = :id LIMIT 1")
    suspend fun get(id: String): DraftEntity?
    @Query("SELECT * FROM drafts ORDER BY id")
    suspend fun getAll(): List<DraftEntity>
    @Upsert
    suspend fun set(row: DraftEntity)
    @Query("DELETE FROM drafts WHERE id = :id")
    suspend fun delete(id: String)
}
