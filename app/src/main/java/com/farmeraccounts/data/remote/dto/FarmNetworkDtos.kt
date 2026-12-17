package com.farmeraccounts.data.remote.dto

import com.farmeraccounts.data.farm.CropSeasonEntity
import com.farmeraccounts.data.farm.ExpenseAllocationEntity
import com.farmeraccounts.data.farm.ExpenseDetailsEntity
import com.farmeraccounts.data.farm.ExpenseEventEntity
import com.farmeraccounts.data.farm.ExpensePaymentAllocationEntity
import com.farmeraccounts.data.farm.FarmFieldEntity
import com.farmeraccounts.data.remote.mapper.TimestampIsoConverter
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class FarmFieldDto(
    @SerialName("id") val id: String,
    @SerialName("owner_id") val ownerId: String? = null,
    @SerialName("name") val name: String,
    @SerialName("area_scaled") val areaScaled: Long? = null,
    @SerialName("area_unit") val areaUnit: String? = null,
    @SerialName("archived") val archived: Boolean = false,
    @SerialName("created_at") val createdAt: String,
    @SerialName("updated_at") val updatedAt: String,
    @SerialName("version") val version: Long = 1L,
    @SerialName("is_deleted") val isDeleted: Boolean = false
)

@Serializable
data class CropSeasonDto(
    @SerialName("id") val id: String,
    @SerialName("owner_id") val ownerId: String? = null,
    @SerialName("name") val name: String,
    @SerialName("crop") val crop: String,
    @SerialName("start_date") val startDate: String,
    @SerialName("end_date") val endDate: String? = null,
    @SerialName("field_id") val fieldId: String? = null,
    @SerialName("archived") val archived: Boolean = false,
    @SerialName("created_at") val createdAt: String,
    @SerialName("updated_at") val updatedAt: String,
    @SerialName("version") val version: Long = 1L,
    @SerialName("is_deleted") val isDeleted: Boolean = false
)

@Serializable
data class ExpenseDetailsDto(
    @SerialName("id") val id: String,
    @SerialName("owner_id") val ownerId: String? = null,
    @SerialName("cost_class") val costClass: String = "ROUTINE",
    @SerialName("supplier") val supplier: String? = null,
    @SerialName("bill_reference") val billReference: String? = null,
    @SerialName("review_legacy_purpose") val reviewLegacyPurpose: Boolean = false,
    @SerialName("created_at") val createdAt: String,
    @SerialName("updated_at") val updatedAt: String,
    @SerialName("version") val version: Long = 1L,
    @SerialName("is_deleted") val isDeleted: Boolean = false
)

@Serializable
data class ExpenseAllocationDto(
    @SerialName("id") val id: String,
    @SerialName("owner_id") val ownerId: String? = null,
    @SerialName("expense_id") val expenseId: String,
    @SerialName("purpose") val purpose: String,
    @SerialName("amount_paise") val amountPaise: Long,
    @SerialName("tractor_id") val tractorId: String? = null,
    @SerialName("field_id") val fieldId: String? = null,
    @SerialName("season_id") val seasonId: String? = null,
    @SerialName("archived") val archived: Boolean = false,
    @SerialName("created_at") val createdAt: String,
    @SerialName("updated_at") val updatedAt: String,
    @SerialName("version") val version: Long = 1L,
    @SerialName("is_deleted") val isDeleted: Boolean = false
)

@Serializable
data class ExpenseEventDto(
    @SerialName("id") val id: String,
    @SerialName("owner_id") val ownerId: String? = null,
    @SerialName("expense_id") val expenseId: String,
    @SerialName("event_type") val eventType: String,
    @SerialName("amount_paise") val amountPaise: Long,
    @SerialName("event_date") val eventDate: String,
    @SerialName("payment_method") val paymentMethod: String? = null,
    @SerialName("referenced_event_id") val referencedEventId: String? = null,
    @SerialName("reason") val reason: String? = null,
    @SerialName("provenance") val provenance: String? = null,
    @SerialName("created_at") val createdAt: String,
    @SerialName("updated_at") val updatedAt: String,
    @SerialName("version") val version: Long = 1L,
    @SerialName("is_deleted") val isDeleted: Boolean = false
)

@Serializable
data class ExpensePaymentAllocationDto(
    @SerialName("id") val id: String,
    @SerialName("owner_id") val ownerId: String? = null,
    @SerialName("event_id") val eventId: String,
    @SerialName("allocation_id") val allocationId: String,
    @SerialName("amount_paise") val amountPaise: Long,
    @SerialName("created_at") val createdAt: String,
    @SerialName("updated_at") val updatedAt: String,
    @SerialName("version") val version: Long = 1L,
    @SerialName("is_deleted") val isDeleted: Boolean = false
)

fun FarmFieldEntity.toDto(ownerId: String? = null): FarmFieldDto = FarmFieldDto(
    id = id,
    ownerId = ownerId,
    name = name,
    areaScaled = areaScaled,
    areaUnit = areaUnit,
    archived = archived,
    createdAt = TimestampIsoConverter.toIsoString(createdAt),
    updatedAt = TimestampIsoConverter.toIsoString(updatedAt),
    version = version,
    isDeleted = isDeleted
)

fun FarmFieldDto.toEntity(): FarmFieldEntity = FarmFieldEntity(
    id = id,
    name = name,
    areaScaled = areaScaled,
    areaUnit = areaUnit,
    archived = archived,
    createdAt = TimestampIsoConverter.toEpochMillis(createdAt),
    updatedAt = TimestampIsoConverter.toEpochMillis(updatedAt),
    version = version,
    isDeleted = isDeleted
)

fun CropSeasonEntity.toDto(ownerId: String? = null): CropSeasonDto = CropSeasonDto(
    id = id,
    ownerId = ownerId,
    name = name,
    crop = crop,
    startDate = TimestampIsoConverter.toIsoString(startDate),
    endDate = endDate?.let(TimestampIsoConverter::toIsoString),
    fieldId = fieldId,
    archived = archived,
    createdAt = TimestampIsoConverter.toIsoString(createdAt),
    updatedAt = TimestampIsoConverter.toIsoString(updatedAt),
    version = version,
    isDeleted = isDeleted
)

fun CropSeasonDto.toEntity(): CropSeasonEntity = CropSeasonEntity(
    id = id,
    name = name,
    crop = crop,
    startDate = TimestampIsoConverter.toEpochMillis(startDate),
    endDate = endDate?.let(TimestampIsoConverter::toEpochMillis),
    fieldId = fieldId,
    archived = archived,
    createdAt = TimestampIsoConverter.toEpochMillis(createdAt),
    updatedAt = TimestampIsoConverter.toEpochMillis(updatedAt),
    version = version,
    isDeleted = isDeleted
)

fun ExpenseDetailsEntity.toDto(ownerId: String? = null): ExpenseDetailsDto = ExpenseDetailsDto(
    id = id,
    ownerId = ownerId,
    costClass = costClass,
    supplier = supplier,
    billReference = billReference,
    reviewLegacyPurpose = reviewLegacyPurpose,
    createdAt = TimestampIsoConverter.toIsoString(createdAt),
    updatedAt = TimestampIsoConverter.toIsoString(updatedAt),
    version = version,
    isDeleted = isDeleted
)

fun ExpenseDetailsDto.toEntity(): ExpenseDetailsEntity = ExpenseDetailsEntity(
    id = id,
    costClass = costClass,
    supplier = supplier,
    billReference = billReference,
    reviewLegacyPurpose = reviewLegacyPurpose,
    createdAt = TimestampIsoConverter.toEpochMillis(createdAt),
    updatedAt = TimestampIsoConverter.toEpochMillis(updatedAt),
    version = version,
    isDeleted = isDeleted
)

fun ExpenseAllocationEntity.toDto(ownerId: String? = null): ExpenseAllocationDto = ExpenseAllocationDto(
    id = id,
    ownerId = ownerId,
    expenseId = expenseId,
    purpose = purpose,
    amountPaise = amountPaise,
    tractorId = tractorId,
    fieldId = fieldId,
    seasonId = seasonId,
    archived = archived,
    createdAt = TimestampIsoConverter.toIsoString(createdAt),
    updatedAt = TimestampIsoConverter.toIsoString(updatedAt),
    version = version,
    isDeleted = isDeleted
)

fun ExpenseAllocationDto.toEntity(): ExpenseAllocationEntity = ExpenseAllocationEntity(
    id = id,
    expenseId = expenseId,
    purpose = purpose,
    amountPaise = amountPaise,
    tractorId = tractorId,
    fieldId = fieldId,
    seasonId = seasonId,
    archived = archived,
    createdAt = TimestampIsoConverter.toEpochMillis(createdAt),
    updatedAt = TimestampIsoConverter.toEpochMillis(updatedAt),
    version = version,
    isDeleted = isDeleted
)

fun ExpenseEventEntity.toDto(ownerId: String? = null): ExpenseEventDto = ExpenseEventDto(
    id = id,
    ownerId = ownerId,
    expenseId = expenseId,
    eventType = eventType,
    amountPaise = amountPaise,
    eventDate = TimestampIsoConverter.toIsoString(eventDate),
    paymentMethod = paymentMethod,
    referencedEventId = referencedEventId,
    reason = reason,
    provenance = provenance,
    createdAt = TimestampIsoConverter.toIsoString(createdAt),
    updatedAt = TimestampIsoConverter.toIsoString(updatedAt),
    version = version,
    isDeleted = isDeleted
)

fun ExpenseEventDto.toEntity(): ExpenseEventEntity = ExpenseEventEntity(
    id = id,
    expenseId = expenseId,
    eventType = eventType,
    amountPaise = amountPaise,
    eventDate = TimestampIsoConverter.toEpochMillis(eventDate),
    paymentMethod = paymentMethod,
    referencedEventId = referencedEventId,
    reason = reason,
    provenance = provenance,
    createdAt = TimestampIsoConverter.toEpochMillis(createdAt),
    updatedAt = TimestampIsoConverter.toEpochMillis(updatedAt),
    version = version,
    isDeleted = isDeleted
)

fun ExpensePaymentAllocationEntity.toDto(ownerId: String? = null): ExpensePaymentAllocationDto = ExpensePaymentAllocationDto(
    id = id,
    ownerId = ownerId,
    eventId = eventId,
    allocationId = allocationId,
    amountPaise = amountPaise,
    createdAt = TimestampIsoConverter.toIsoString(createdAt),
    updatedAt = TimestampIsoConverter.toIsoString(updatedAt),
    version = version,
    isDeleted = isDeleted
)

fun ExpensePaymentAllocationDto.toEntity(): ExpensePaymentAllocationEntity = ExpensePaymentAllocationEntity(
    id = id,
    eventId = eventId,
    allocationId = allocationId,
    amountPaise = amountPaise,
    createdAt = TimestampIsoConverter.toEpochMillis(createdAt),
    updatedAt = TimestampIsoConverter.toEpochMillis(updatedAt),
    version = version,
    isDeleted = isDeleted
)
