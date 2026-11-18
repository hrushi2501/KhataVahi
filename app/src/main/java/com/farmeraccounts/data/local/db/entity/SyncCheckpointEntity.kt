package com.farmeraccounts.data.local.db.entity

import androidx.room.*
import kotlinx.serialization.Serializable

@Serializable
@Entity(tableName = "sync_checkpoints")
data class SyncCheckpointEntity(
    @PrimaryKey
    @ColumnInfo(name = "owner_id") val ownerId: String,
    @ColumnInfo(name = "cursor") val cursor: Long,
    @ColumnInfo(name = "state") val state: String,
    @ColumnInfo(name = "high_watermark") val highWatermark: Long,
    @ColumnInfo(name = "completed_at") val completedAt: Long
)
