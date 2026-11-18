package com.farmeraccounts.data.repository

import com.farmeraccounts.data.local.db.AppDatabase
import com.farmeraccounts.data.local.db.entity.ImmutableOperationEntity
import com.farmeraccounts.data.local.db.entity.OutboxEntity
import com.farmeraccounts.data.remote.mapper.toDto
import kotlinx.serialization.json.*
import java.util.UUID

/** Call inside the business write transaction. Captures this edit before any later edit can replace it. */
internal suspend fun AppDatabase.enqueueLedgerMutation(
    item: OutboxEntity,
    groupId: String? = null,
    payload: JsonObject? = null,
    reason: String? = null
): Long {
    val sequence = outboxDao().insert(item)
    val type = item.entityType.uppercase()
    val format = Json { encodeDefaults = true }
    val record = payload ?: when (type) {
        "CUSTOMER" -> format.encodeToJsonElement(requireNotNull(customerDao().getByIdIncludeDeleted(item.entityId)).toDto("")).jsonObject
        "TRACTOR" -> format.encodeToJsonElement(requireNotNull(tractorDao().getByIdIncludeDeleted(item.entityId)).toDto("")).jsonObject
        "WORK_ENTRY" -> format.encodeToJsonElement(requireNotNull(workEntryDao().getByIdIncludeDeleted(item.entityId)).toDto("")).jsonObject
        "PAYMENT" -> format.encodeToJsonElement(requireNotNull(paymentDao().getByIdIncludeDeleted(item.entityId)).toDto("")).jsonObject
        "EXPENSE" -> format.encodeToJsonElement(requireNotNull(expenseDao().getByIdIncludeDeleted(item.entityId)).toDto("")).jsonObject
        else -> return sequence // Append-only legacy history retains its existing upload contract.
    }
    val event = UUID.randomUUID().toString()
    val operation = when (item.operationType) { "INSERT" -> "CREATE"; "SOFT_DELETE" -> "DELETE"; else -> "UPDATE" }
    val latestAudit = auditLogDao().getLatestForEntity(type, item.entityId)
    val eventReason = reason ?: if (operation == "DELETE") deletedLogDao().getLatestForEntity(type,item.entityId)?.reason
        else latestAudit?.details?.let { runCatching { Json.parseToJsonElement(it).jsonObject["reason"]?.jsonPrimitive?.content }.getOrNull() }
    val captured = buildJsonObject {
        put("record", record)
        put("outbox_sequence_id", sequence)
        if (operation == "DELETE") {
            deletedLogDao().getLatestForEntity(type,item.entityId)?.let { put("deletion_log_id", it.id) }
        }
    }
    immutableOperationDao().insert(ImmutableOperationEntity(event, groupId ?: event, type, item.entityId,
        operation, captured.toString(), eventReason, immutableOperationDao().latest(type,item.entityId)?.id, item.createdAt))
    return sequence
}
