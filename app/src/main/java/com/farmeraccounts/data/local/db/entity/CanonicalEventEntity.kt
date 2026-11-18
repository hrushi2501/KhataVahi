package com.farmeraccounts.data.local.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey
import kotlinx.serialization.Serializable

/** Server-confirmed history; never replaced with a client-authored snapshot. */
@Serializable
@Entity(tableName = "canonical_events")
data class CanonicalEventEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "owner_id") val ownerId: String,
    @ColumnInfo(name = "payload_json") val payloadJson: String
)
