package com.farmeraccounts.data.local.db.dao

import androidx.room.*
import com.farmeraccounts.data.local.db.entity.ImmutableOperationEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface ImmutableOperationDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(row: ImmutableOperationEntity)
    @Query("SELECT * FROM immutable_operations WHERE id = :id LIMIT 1")
    suspend fun get(id: String): ImmutableOperationEntity?
    @Query("SELECT * FROM immutable_operations WHERE entity_type = :type AND entity_id = :id ORDER BY rowid DESC LIMIT 1")
    suspend fun latest(type: String, id: String): ImmutableOperationEntity?
    @Query("SELECT * FROM immutable_operations ORDER BY rowid")
    suspend fun getAll(): List<ImmutableOperationEntity>
    @Query("SELECT * FROM immutable_operations WHERE entity_type = :type AND entity_id = :id ORDER BY created_at, id")
    suspend fun forEntity(type: String, id: String): List<ImmutableOperationEntity>
}
