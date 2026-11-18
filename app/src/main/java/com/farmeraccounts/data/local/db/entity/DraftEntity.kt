package com.farmeraccounts.data.local.db.entity

import androidx.room.*
import kotlinx.serialization.Serializable

@Serializable
@Entity(tableName = "drafts")
data class DraftEntity(
    @PrimaryKey
    @ColumnInfo(name = "id") val id: String,
    @ColumnInfo(name = "form_kind") val formKind: String,
    @ColumnInfo(name = "entity_id") val entityId: String?,
    @ColumnInfo(name = "payload_json") val payloadJson: String,
    @ColumnInfo(name = "action_id") val actionId: String,
    @ColumnInfo(name = "updated_at") val updatedAt: Long
)
