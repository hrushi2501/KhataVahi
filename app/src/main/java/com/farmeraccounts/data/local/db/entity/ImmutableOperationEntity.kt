package com.farmeraccounts.data.local.db.entity

import androidx.room.*
import kotlinx.serialization.Serializable

@Serializable
@Entity(tableName = "immutable_operations")
data class ImmutableOperationEntity(
    @PrimaryKey
    @ColumnInfo(name = "id") val id: String,
    @ColumnInfo(name = "group_id") val groupId: String,
    @ColumnInfo(name = "entity_type") val entityType: String,
    @ColumnInfo(name = "entity_id") val entityId: String,
    @ColumnInfo(name = "operation") val operation: String,
    @ColumnInfo(name = "payload_json") val payloadJson: String,
    @ColumnInfo(name = "reason") val reason: String?,
    @ColumnInfo(name = "predecessor_id") val predecessorId: String?,
    @ColumnInfo(name = "created_at") val createdAt: Long
)
