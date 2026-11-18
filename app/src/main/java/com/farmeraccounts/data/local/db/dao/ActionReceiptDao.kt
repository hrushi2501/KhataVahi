package com.farmeraccounts.data.local.db.dao

import androidx.room.*
import com.farmeraccounts.data.local.db.entity.ActionReceiptEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface ActionReceiptDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(row: ActionReceiptEntity)
    @Query("SELECT * FROM action_receipts WHERE action_id = :id LIMIT 1")
    suspend fun get(id: String): ActionReceiptEntity?
    @Query("SELECT * FROM action_receipts ORDER BY action_id")
    suspend fun getAll(): List<ActionReceiptEntity>
}
