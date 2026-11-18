package com.farmeraccounts.data.farm

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import com.farmeraccounts.data.local.db.entity.ExpenseEntity
import com.farmeraccounts.data.local.db.entity.TractorEntity
import kotlinx.serialization.Serializable

@Serializable
@Entity(tableName = "farm_fields")
data class FarmFieldEntity(
    @PrimaryKey val id: String, val name: String,
    @ColumnInfo(name = "area_scaled") val areaScaled: Long? = null,
    @ColumnInfo(name = "area_unit") val areaUnit: String? = null,
    val archived: Boolean = false,
    @ColumnInfo(name = "created_at") val createdAt: Long = System.currentTimeMillis(),
    @ColumnInfo(name = "updated_at") val updatedAt: Long = createdAt,
    val version: Long = 1,
    @ColumnInfo(name = "is_deleted") val isDeleted: Boolean = false
)

@Serializable
@Entity(tableName = "crop_seasons", foreignKeys = [ForeignKey(entity = FarmFieldEntity::class, parentColumns = ["id"], childColumns = ["field_id"], onDelete = ForeignKey.RESTRICT)], indices = [Index("field_id")])
data class CropSeasonEntity(
    @PrimaryKey val id: String, val name: String, val crop: String,
    @ColumnInfo(name = "start_date") val startDate: Long,
    @ColumnInfo(name = "end_date") val endDate: Long? = null,
    @ColumnInfo(name = "field_id") val fieldId: String? = null,
    val archived: Boolean = false,
    @ColumnInfo(name = "created_at") val createdAt: Long = System.currentTimeMillis(),
    @ColumnInfo(name = "updated_at") val updatedAt: Long = createdAt,
    val version: Long = 1,
    @ColumnInfo(name = "is_deleted") val isDeleted: Boolean = false
)

@Serializable
@Entity(tableName = "expense_details", foreignKeys = [ForeignKey(entity = ExpenseEntity::class, parentColumns = ["id"], childColumns = ["id"], onDelete = ForeignKey.RESTRICT)])
data class ExpenseDetailsEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "cost_class") val costClass: String = "ROUTINE",
    val supplier: String? = null,
    @ColumnInfo(name = "bill_reference") val billReference: String? = null,
    @ColumnInfo(name = "review_legacy_purpose") val reviewLegacyPurpose: Boolean = false,
    @ColumnInfo(name = "created_at") val createdAt: Long = System.currentTimeMillis(),
    @ColumnInfo(name = "updated_at") val updatedAt: Long = createdAt,
    val version: Long = 1,
    @ColumnInfo(name = "is_deleted") val isDeleted: Boolean = false
)

@Serializable
@Entity(tableName = "expense_allocations", foreignKeys = [
    ForeignKey(entity = ExpenseEntity::class, parentColumns = ["id"], childColumns = ["expense_id"], onDelete = ForeignKey.RESTRICT),
    ForeignKey(entity = TractorEntity::class, parentColumns = ["id"], childColumns = ["tractor_id"], onDelete = ForeignKey.RESTRICT),
    ForeignKey(entity = FarmFieldEntity::class, parentColumns = ["id"], childColumns = ["field_id"], onDelete = ForeignKey.RESTRICT),
    ForeignKey(entity = CropSeasonEntity::class, parentColumns = ["id"], childColumns = ["season_id"], onDelete = ForeignKey.RESTRICT)
], indices = [Index("expense_id"), Index("tractor_id"), Index("field_id"), Index("season_id")])
data class ExpenseAllocationEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "expense_id") val expenseId: String,
    val purpose: String,
    @ColumnInfo(name = "amount_paise") val amountPaise: Long,
    @ColumnInfo(name = "tractor_id") val tractorId: String? = null,
    @ColumnInfo(name = "field_id") val fieldId: String? = null,
    @ColumnInfo(name = "season_id") val seasonId: String? = null,
    val archived: Boolean = false,
    @ColumnInfo(name = "created_at") val createdAt: Long = System.currentTimeMillis(),
    @ColumnInfo(name = "updated_at") val updatedAt: Long = createdAt,
    val version: Long = 1,
    @ColumnInfo(name = "is_deleted") val isDeleted: Boolean = false
)

@Serializable
@Entity(tableName = "expense_events", foreignKeys = [
    ForeignKey(entity = ExpenseEntity::class, parentColumns = ["id"], childColumns = ["expense_id"], onDelete = ForeignKey.RESTRICT),
    ForeignKey(entity = ExpenseEventEntity::class, parentColumns = ["id"], childColumns = ["referenced_event_id"], onDelete = ForeignKey.RESTRICT)
], indices = [Index("expense_id"), Index("referenced_event_id")])
data class ExpenseEventEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "expense_id") val expenseId: String,
    @ColumnInfo(name = "event_type") val eventType: String,
    @ColumnInfo(name = "amount_paise") val amountPaise: Long,
    @ColumnInfo(name = "event_date") val eventDate: Long,
    @ColumnInfo(name = "payment_method") val paymentMethod: String? = null,
    @ColumnInfo(name = "referenced_event_id") val referencedEventId: String? = null,
    val reason: String? = null,
    val provenance: String? = null,
    @ColumnInfo(name = "created_at") val createdAt: Long = System.currentTimeMillis(),
    @ColumnInfo(name = "updated_at") val updatedAt: Long = createdAt,
    val version: Long = 1,
    @ColumnInfo(name = "is_deleted") val isDeleted: Boolean = false
)

@Serializable
@Entity(tableName = "expense_payment_allocations", foreignKeys = [
    ForeignKey(entity = ExpenseEventEntity::class, parentColumns = ["id"], childColumns = ["event_id"], onDelete = ForeignKey.RESTRICT),
    ForeignKey(entity = ExpenseAllocationEntity::class, parentColumns = ["id"], childColumns = ["allocation_id"], onDelete = ForeignKey.RESTRICT)
], indices = [Index("event_id"), Index("allocation_id")])
data class ExpensePaymentAllocationEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "event_id") val eventId: String,
    @ColumnInfo(name = "allocation_id") val allocationId: String,
    @ColumnInfo(name = "amount_paise") val amountPaise: Long,
    @ColumnInfo(name = "created_at") val createdAt: Long = System.currentTimeMillis(),
    @ColumnInfo(name = "updated_at") val updatedAt: Long = createdAt,
    val version: Long = 1,
    @ColumnInfo(name = "is_deleted") val isDeleted: Boolean = false
)
