package com.farmeraccounts.data.local.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import kotlinx.serialization.Serializable

/** Immutable received group retained until its complete transaction is applied. */
@Serializable
@Entity(tableName = "sync_inbox", indices = [Index(value = ["owner_id", "sequence_id"])])
data class SyncInboxEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "owner_id") val ownerId: String,
    @ColumnInfo(name = "sequence_id") val sequenceId: Long,
    @ColumnInfo(name = "payload_json") val payloadJson: String,
    val applied: Boolean
)
