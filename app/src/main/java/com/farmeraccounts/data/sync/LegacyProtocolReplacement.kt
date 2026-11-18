package com.farmeraccounts.data.sync

import com.farmeraccounts.data.local.db.entity.ConflictEntity
import com.farmeraccounts.data.local.db.entity.UploadAttemptEntity
import com.farmeraccounts.domain.validation.EntryValidation
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.*

/** A verified, manually reviewed replacement for one definitively rejected v1 request. */
internal data class LegacyReplacementPlan(
    val entityType: String,
    val entityId: String,
    val operationType: String,
    val payload: JsonObject,
    val reviewedReason: String,
    val originalSequences: List<Long>
)

class LegacyReviewAlreadyQueuedException(message: String) : IllegalStateException(message)

/** Strictly parses the durable envelope; this never infers expense settlement or farm purpose. */
internal object LegacyProtocolReplacementPolicy {
    private val supportedTypes = setOf("CUSTOMER", "TRACTOR", "WORK_ENTRY", "PAYMENT")

    fun isDefinitivelyRejected(conflict: ConflictEntity?, attempt: UploadAttemptEntity, ownerId: String): Boolean = runCatching {
        require(conflict != null && conflict.entityType == "LEGACY_PROTOCOL" && !conflict.resolved && conflict.ownerId == ownerId)
        require(conflict.localJson == attempt.payloadJson && conflict.entityId == attempt.requestId)
        require(conflict.reason == "PROTOCOL_UPGRADE_REQUIRED" && attempt.entityType in setOf("CUSTOMER", "TRACTOR", "WORK_ENTRY", "PAYMENT", "EXPENSE"))
        val params = Json.parseToJsonElement(attempt.payloadJson).jsonObject
        val payload = params.getValue("p_payload").jsonObject
        require(params.getValue("p_request_id").jsonPrimitive.content == attempt.requestId)
        require(params.getValue("p_entity_type").jsonPrimitive.content == attempt.entityType)
        require(params.getValue("p_entity_id").jsonPrimitive.content == attempt.entityId)
        require(payload.getValue("id").jsonPrimitive.content == attempt.entityId)
        require(payload.getValue("owner_id").jsonPrimitive.content == ownerId)
        true
    }.getOrDefault(false)

    fun plan(
        conflict: ConflictEntity,
        attempt: UploadAttemptEntity,
        ownerId: String,
        canonicalVersion: Long?,
        reason: String
    ): LegacyReplacementPlan {
        require(isDefinitivelyRejected(conflict,attempt,ownerId))
        require(conflict.reason == "PROTOCOL_UPGRADE_REQUIRED" && attempt.entityType in supportedTypes)
        val params = Json.parseToJsonElement(attempt.payloadJson).jsonObject
        require(params.getValue("p_request_id").jsonPrimitive.content == attempt.requestId)
        val type = params.getValue("p_entity_type").jsonPrimitive.content
        val id = params.getValue("p_entity_id").jsonPrimitive.content
        require(type == attempt.entityType && id == attempt.entityId)
        val payload = params.getValue("p_payload").jsonObject
        require(payload.getValue("id").jsonPrimitive.content == id && payload.getValue("owner_id").jsonPrimitive.content == ownerId)
        val frozenVersion = params["p_expected_version"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.longOrNull
        require(frozenVersion == attempt.expectedServerVersion && frozenVersion == canonicalVersion) {
            "The cloud version changed after this request was frozen; review the conflict first"
        }
        val sequences = Json.decodeFromString<List<Long>>(attempt.sequenceIdsJson)
        require(sequences.isNotEmpty() && sequences.distinct().size == sequences.size)
        val isDeleted = payload["is_deleted"]?.jsonPrimitive?.booleanOrNull == true
        require(!isDeleted || canonicalVersion != null) { "A new record cannot be deleted before it is confirmed" }
        val operation = when {
            isDeleted -> "SOFT_DELETE"
            canonicalVersion == null -> "INSERT"
            else -> "UPDATE"
        }
        return LegacyReplacementPlan(type,id,operation,payload,EntryValidation.reason(reason),sequences)
    }
}
