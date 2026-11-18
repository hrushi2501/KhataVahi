package com.farmeraccounts.data.repository

import com.farmeraccounts.data.local.db.AppDatabase
import com.farmeraccounts.data.local.db.entity.AuditLogEntity
import com.farmeraccounts.data.local.db.entity.OutboxEntity
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Caller owns the Room transaction containing the business mutation. */
internal suspend fun AppDatabase.recordAudit(audit: AuditLogEntity) {
    auditLogDao().insert(audit)
    outboxDao().insert(OutboxEntity(
        entityType = "AUDIT_LOG", entityId = audit.id,
        operationType = "INSERT", createdAt = audit.timestamp
    ))
}

/** Local evidence; server-confirmed canonical history is a separate trust boundary. */
internal inline fun <reified T> correctionDetails(reason: String, before: T, after: T): String =
    buildJsonObject {
        put("reason", reason)
        put("before", Json.parseToJsonElement(deletionSnapshot(before)))
        put("after", Json.parseToJsonElement(deletionSnapshot(after)))
    }.toString()
