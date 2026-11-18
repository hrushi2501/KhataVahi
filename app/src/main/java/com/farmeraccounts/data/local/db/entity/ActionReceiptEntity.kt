package com.farmeraccounts.data.local.db.entity

import androidx.room.*
import kotlinx.serialization.Serializable

@Serializable
@Entity(tableName = "action_receipts")
data class ActionReceiptEntity(
    @PrimaryKey
    @ColumnInfo(name = "action_id") val actionId: String,
    @ColumnInfo(name = "fingerprint") val fingerprint: String,
    @ColumnInfo(name = "result_json") val resultJson: String,
    @ColumnInfo(name = "created_at") val createdAt: Long
)
