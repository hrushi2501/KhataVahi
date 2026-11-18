package com.farmeraccounts.data.local.db.entity

import androidx.room.*
import kotlinx.serialization.Serializable

@Serializable
@Entity(tableName = "conflicts")
data class ConflictEntity(
    @PrimaryKey
    @ColumnInfo(name = "id") val id: String,
    @ColumnInfo(name = "owner_id") val ownerId: String,
    @ColumnInfo(name = "entity_type") val entityType: String,
    @ColumnInfo(name = "entity_id") val entityId: String,
    @ColumnInfo(name = "local_json") val localJson: String,
    @ColumnInfo(name = "remote_json") val remoteJson: String,
    @ColumnInfo(name = "remote_version") val remoteVersion: Long,
    @ColumnInfo(name = "reason") val reason: String,
    @ColumnInfo(name = "resolved") val resolved: Boolean
)
