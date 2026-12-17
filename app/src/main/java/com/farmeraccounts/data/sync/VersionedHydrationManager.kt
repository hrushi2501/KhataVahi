package com.farmeraccounts.data.sync

import android.content.Context
import androidx.room.withTransaction
import com.farmeraccounts.core.network.OwnerAuthPreferences
import com.farmeraccounts.data.farm.*
import com.farmeraccounts.data.local.db.AppDatabase
import com.farmeraccounts.data.local.db.entity.*
import com.farmeraccounts.data.remote.dto.*
import com.farmeraccounts.data.remote.mapper.toEntity
import com.farmeraccounts.data.remote.mapper.toDto
import com.farmeraccounts.domain.model.*
import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.postgrest.postgrest
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*

/** Immutable server versions, durable inbox, and separate ingestion/application checkpoints. */
internal class VersionedHydrationManager(
    private val database: AppDatabase,
    private val client: SupabaseClient?,
    context: Context,
    private val fetchOverride: (suspend (JsonObject) -> String)? = null
) {
    private val authorization = OwnerAuthPreferences(context)
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    private val generation = "ledger-v2-20261116"

    suspend fun hydrate(ownerId: String): HydrationResult {
        if (fetchOverride == null) {
            check(requireNotNull(client).auth.currentUserOrNull()?.id == ownerId && authorization.enabled()) { "Cloud authorization is disabled" }
        }
        val generationKey = "$ownerId:$generation"
        database.withTransaction {
            if (database.syncCheckpointDao().get(generationKey) == null) {
                database.syncCheckpointDao().get(ownerId)?.let {
                    database.syncCheckpointDao().set(it.copy(ownerId = "$ownerId:legacy-v1", state = "COMPLETE"))
                }
                database.syncCheckpointDao().set(SyncCheckpointEntity(generationKey,0,"COMPLETE",0,0))
                database.syncCheckpointDao().set(SyncCheckpointEntity(ownerId,0,"IN_PROGRESS",0,0))
            }
        }
        val checkpoint = requireNotNull(database.syncCheckpointDao().get(ownerId))
        val params = buildJsonObject {
            put("p_after",checkpoint.cursor)
            put("p_watermark",if (checkpoint.state != "COMPLETE" && checkpoint.highWatermark > checkpoint.cursor) JsonPrimitive(checkpoint.highWatermark) else JsonNull)
            put("p_limit",100)
        }
        val text = fetchOverride?.invoke(params) ?: requireNotNull(client).postgrest.rpc("read_ledger_changes_v2",params).data
        require(text.toByteArray(Charsets.UTF_8).size <= 17 * 1024 * 1024) { "Cloud page exceeds supported size" }
        val page = json.parseToJsonElement(text).jsonObject
        check(page["generation"]?.jsonPrimitive?.content == generation) { "Unsupported cloud feed generation" }
        val watermark = page.getValue("watermark").jsonPrimitive.long
        val next = page.getValue("next_cursor").jsonPrimitive.long
        val complete = page.getValue("complete").jsonPrimitive.boolean
        val groups = page.getValue("groups").jsonArray.map { it.jsonObject }
        check(next >= checkpoint.cursor && watermark >= next && groups.size <= 100) { "Invalid cloud checkpoint" }
        var previous = checkpoint.cursor
        for (group in groups) {
            val sequence = group.getValue("sequence_id").jsonPrimitive.long
            check(sequence > previous && sequence <= watermark) { "Cloud groups are out of order" }
            previous = sequence
            check(group.getValue("records").jsonArray.all {
                it.jsonObject.getValue("payload").jsonObject["owner_id"]?.jsonPrimitive?.content == ownerId
            }) { "Cloud record owner mismatch" }
        }
        check(groups.isEmpty() || previous == next) { "Cloud cursor skipped an unreceived group" }
        database.withTransaction {
            for (group in groups) {
                val id = group.getValue("group_id").jsonPrimitive.content
                val old = database.syncInboxDao().get(id)
                check(old == null || old.ownerId == ownerId && old.payloadJson == group.toString()) { "Cloud group identity reused" }
                if (old == null) database.syncInboxDao().insert(SyncInboxEntity(id,ownerId,group.getValue("sequence_id").jsonPrimitive.long,group.toString(),false))
            }
            database.syncCheckpointDao().set(checkpoint.copy(cursor=next,highWatermark=watermark,state="IN_PROGRESS"))
        }
        var applied = 0
        // Do not let earlier quarantined groups starve unrelated groups in later pages.
        // Quarantined groups are retried explicitly after an update or repair.
        val blockedIds = database.conflictDao().getAll().filter { it.ownerId == ownerId && !it.resolved }
        val pendingGroups = database.syncInboxDao().pending(ownerId)
        val eligibleGroups = pendingGroups.filter { inbox ->
            blockedIds.none { it.entityType == "GROUP" && it.entityId == inbox.id } &&
                runCatching {
                    val records = json.parseToJsonElement(inbox.payloadJson).jsonObject.getValue("records").jsonArray
                    val ids = records.flatMap { record ->
                        val payload = record.jsonObject.getValue("payload").jsonObject
                        buildList {
                            payload["id"]?.jsonPrimitive?.contentOrNull?.let(::add)
                            for (fk in parentFkColumns) {
                                payload[fk]?.jsonPrimitive?.contentOrNull?.let(::add)
                            }
                        }
                    }.toSet()
                    blockedIds.none { it.entityType != "GROUP" && it.entityId in ids }
                }.getOrDefault(true)
        }
        val runtimeBlockedIds = blockedIds.filter { it.entityType != "GROUP" }.map { it.entityId }.toMutableSet()
        for (inbox in eligibleGroups.take(100)) {
            val inboxEntityIds = runCatching {
                json.parseToJsonElement(inbox.payloadJson).jsonObject.getValue("records").jsonArray.flatMap { record ->
                    val payload = record.jsonObject.getValue("payload").jsonObject
                    buildList {
                        payload["id"]?.jsonPrimitive?.contentOrNull?.let(::add)
                        for (fk in parentFkColumns) {
                            payload[fk]?.jsonPrimitive?.contentOrNull?.let(::add)
                        }
                    }
                }.toSet()
            }.getOrDefault(emptySet())
            if (inboxEntityIds.any { it in runtimeBlockedIds }) continue
            try {
                database.withTransaction {
                    val records = json.parseToJsonElement(inbox.payloadJson).jsonObject.getValue("records").jsonArray.map { it.jsonObject }
                    reconcileSeeds(records)
                    val pendingIds = database.outboxDao().getUnconfirmed().map { it.entityId }.toSet()
                    var blocked = false
                    for (record in records) {
                        val payload = record.getValue("payload").jsonObject
                        val table = record.getValue("table_name").jsonPrimitive.content
                        val type = typeFor(table)
                        val id = payload.getValue("id").jsonPrimitive.content
                        val version = payload["version"]?.jsonPrimitive?.longOrNull ?: 1L
                        val acknowledged = database.syncVersionDao().get(type,id) ?: 0L
                        val deleted = payload["is_deleted"]?.jsonPrimitive?.booleanOrNull == true
                        if (id in pendingIds && version > acknowledged && table !in historyTables) {
                            val local = localPayload(table,id,ownerId)
                            val conflictId = "$ownerId:$type:$id"
                            database.conflictDao().set(ConflictEntity(conflictId,ownerId,type,id,local.toString(),payload.toString(),version,
                                if (deleted) "REMOTE_DELETED_CONFLICT" else "CONCURRENT_CHANGE",false))
                            if (deleted) database.outboxDao().failForEntity(type,id,"REMOTE_DELETED_CONFLICT")
                            blocked = true
                            runtimeBlockedIds += id
                        }
                    }
                    // A tombstone invalidates only its own projection, even when another
                    // record in this group awaits review. Never let one deleted row
                    // authorize overwriting unrelated pending financial intent.
                    if (blocked) {
                        for (record in records) {
                            val payload = record.getValue("payload").jsonObject
                            if (payload["is_deleted"]?.jsonPrimitive?.booleanOrNull == true) {
                                val table=record.getValue("table_name").jsonPrimitive.content
                                applyRecord(table,payload)
                                database.syncVersionDao().set(SyncVersionEntity(typeFor(table),payload.getValue("id").jsonPrimitive.content,payload.getValue("version").jsonPrimitive.long))
                            }
                        }
                    }
                    if (!blocked) {
                        for (record in records) {
                            val table = record.getValue("table_name").jsonPrimitive.content
                            val payload = record.getValue("payload").jsonObject
                            val id = payload.getValue("id").jsonPrimitive.content
                            val type = typeFor(table)
                            val version = payload["version"]?.jsonPrimitive?.longOrNull ?: 1L
                            val acknowledged = database.syncVersionDao().get(type,id) ?: 0L
                            val hasPending = id in pendingIds
                            // A replayed own confirmation must not replace a newer local edit.
                            if (table in historyTables || payload["is_deleted"]?.jsonPrimitive?.booleanOrNull == true || !hasPending && version >= acknowledged) {
                                applyRecord(table,payload)
                                if (table !in historyTables) database.syncVersionDao().set(SyncVersionEntity(type,id,maxOf(version,acknowledged)))
                                applied++
                            }
                        }
                        database.syncInboxDao().markApplied(inbox.id)
                        database.conflictDao().get("$ownerId:GROUP:${inbox.id}")?.let {
                            database.conflictDao().set(it.copy(resolved = true))
                        }
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                // Keep the entire immutable group for a supported repair; no partial projection.
                database.withTransaction {
                    database.conflictDao().set(ConflictEntity("$ownerId:GROUP:${inbox.id}",ownerId,"GROUP",inbox.id,"null",inbox.payloadJson,0,"UNSUPPORTED_OR_INVALID_CLOUD_GROUP",false))
                }
            }
        }
        val unresolved = database.conflictDao().getAll().filter { it.ownerId == ownerId && !it.resolved }
        val remaining = database.syncInboxDao().pendingCount(ownerId)
        val hasMorePages = !complete || eligibleGroups.size > 100
        val pendingConflictCount = unresolved.size
        val state = when {
            unresolved.isNotEmpty() -> "REQUIRES_REVIEW"
            hasMorePages -> "IN_PROGRESS"
            else -> "COMPLETE"
        }
        database.withTransaction {
            val all = database.syncInboxDao().getAll().filter { it.ownerId == ownerId }
            val firstPending = all.filter { !it.applied }.minOfOrNull { it.sequenceId } ?: Long.MAX_VALUE
            val appliedPrefix = all.filter { it.applied && it.sequenceId < firstPending }.maxOfOrNull { it.sequenceId } ?: 0L
            database.syncCheckpointDao().set(SyncCheckpointEntity("$ownerId:ledger-v2-applied",appliedPrefix,"COMPLETE",watermark,0))
            database.syncCheckpointDao().set(checkpoint.copy(cursor=next,highWatermark=watermark,state=state,
                completedAt=if(state=="COMPLETE") System.currentTimeMillis() else checkpoint.completedAt))
        }
        return HydrationResult(groups.sumOf { it.getValue("records").jsonArray.size },applied,
            pendingConflictCount,next,hasMorePages,unresolved.map { it.entityId })
    }

    private suspend fun reconcileSeeds(records: List<JsonObject>) {
        for (record in records.filter { it["table_name"]?.jsonPrimitive?.content == "tractors" }) {
            val payload=record.getValue("payload").jsonObject
            val remote=json.decodeFromJsonElement<TractorDto>(payload).toEntity()
            val local=database.tractorDao().getByIdIncludeDeleted(remote.id) ?: continue
            val untouched=local.version==1L && !local.isDeleted && when(local.id) {
                AppDatabase.SEED_TRACTOR_BIG_ID -> local.displayName=="મોટો ટ્રેક્ટર (Big Tractor)" && local.model=="Mahindra Sarpanch" && local.type=="BIG"
                AppDatabase.SEED_TRACTOR_MINI_ID -> local.displayName=="નાનો ટ્રેક્ટર (Mini Tractor)" && local.model==null && local.type=="MINI"
                else->false
            }
            val pending=database.outboxDao().getUnconfirmed().filter { it.entityType=="TRACTOR" && it.entityId==local.id }
            val pendingIds = pending.map { it.sequenceId }.toSet()
            val uncertain = database.uploadAttemptDao().getAll().any { attempt ->
                Json.decodeFromString<List<Long>>(attempt.sequenceIdsJson).any { it in pendingIds }
            }
            if(untouched && pending.isNotEmpty() && pending.all { it.operationType=="INSERT" && it.syncStatus=="PENDING" } && !uncertain) {
                database.tractorDao().upsert(remote)
                database.syncVersionDao().set(SyncVersionEntity("TRACTOR",remote.id,remote.version))
                database.outboxDao().acknowledge(pending.map { it.sequenceId })
            }
        }
    }

    internal suspend fun applyRecord(table: String,payload: JsonObject) {
        when(table) {
            "customers" -> database.customerDao().upsert(json.decodeFromJsonElement<CustomerDto>(payload).toEntity())
            "tractors" -> {
                check(payload["type"]?.jsonPrimitive?.content in TractorType.entries.map { it.name }) { "Unknown tractor type" }
                database.tractorDao().upsert(json.decodeFromJsonElement<TractorDto>(payload).toEntity())
            }
            "work_entries" -> {
                val workType = payload["work_type"]?.jsonPrimitive?.contentOrNull
                check(!workType.isNullOrBlank() && workType.length <= 120) { "Invalid work type" }
                check(payload["quantity_unit"]?.jsonPrimitive?.content in QuantityUnit.entries.map { it.name }) { "Unknown quantity unit" }
                database.workEntryDao().upsert(json.decodeFromJsonElement<WorkEntryDto>(payload).toEntity())
            }
            "payments" -> {
                check(payload["payment_method"]?.jsonPrimitive?.content in PaymentMethod.entries.map { it.name }) { "Unknown payment method" }
                database.paymentDao().upsert(json.decodeFromJsonElement<PaymentDto>(payload).toEntity())
            }
            "expenses" -> database.expenseDao().upsert(json.decodeFromJsonElement<ExpenseDto>(payload).toEntity())
            "audit_logs" -> {
                val row=json.decodeFromJsonElement<AuditLogDto>(payload).toEntity()
                val old=database.auditLogDao().getById(row.id)
                check(old == null || old == row) { "Audit history changed" }
                if(old==null) database.auditLogDao().insert(row)
            }
            "deleted_logs" -> {
                val row=json.decodeFromJsonElement<DeletedLogDto>(payload).toEntity()
                database.deletedLogDao().upsertConfirmed(row)
                database.outboxDao().acknowledgeDeletedLog(row.id)
            }
            "mutation_events" -> {
                val row=CanonicalEventEntity(payload.getValue("id").jsonPrimitive.content,payload.getValue("owner_id").jsonPrimitive.content,payload.toString())
                val old=database.canonicalEventDao().get(row.id)
                check(old == null || old == row) { "Canonical history changed" }
                if(old==null) database.canonicalEventDao().insert(row)
            }
            "farm_fields" -> database.farmDao().upsertField(json.decodeFromJsonElement<FarmFieldDto>(payload).toEntity())
            "crop_seasons" -> database.farmDao().upsertSeason(json.decodeFromJsonElement<CropSeasonDto>(payload).toEntity())
            "expense_details" -> database.farmDao().upsertDetails(json.decodeFromJsonElement<ExpenseDetailsDto>(payload).toEntity())
            "expense_allocations" -> database.farmDao().upsertAllocation(json.decodeFromJsonElement<ExpenseAllocationDto>(payload).toEntity())
            "expense_events" -> database.farmDao().upsertEvent(json.decodeFromJsonElement<ExpenseEventDto>(payload).toEntity())
            "expense_payment_allocations" -> database.farmDao().upsertPaymentAllocation(json.decodeFromJsonElement<ExpensePaymentAllocationDto>(payload).toEntity())
            else -> error("Unsupported remote table")
        }
    }

    private suspend fun localPayload(table: String,id: String,owner: String): JsonElement = when(table) {
        "customers" -> database.customerDao().getByIdIncludeDeleted(id)?.let { json.encodeToJsonElement(it.toDto(owner)) }
        "tractors" -> database.tractorDao().getByIdIncludeDeleted(id)?.let { json.encodeToJsonElement(it.toDto(owner)) }
        "work_entries" -> database.workEntryDao().getByIdIncludeDeleted(id)?.let { json.encodeToJsonElement(it.toDto(owner)) }
        "payments" -> database.paymentDao().getByIdIncludeDeleted(id)?.let { json.encodeToJsonElement(it.toDto(owner)) }
        "expenses" -> database.expenseDao().getByIdIncludeDeleted(id)?.let { json.encodeToJsonElement(it.toDto(owner)) }
        else -> database.immutableOperationDao().latest(typeFor(table),id)?.let { json.parseToJsonElement(it.payloadJson) }
    } ?: JsonNull

    private fun typeFor(table: String): String = when(table) {
        "customers"->"CUSTOMER"; "tractors"->"TRACTOR"; "work_entries"->"WORK_ENTRY"; "payments"->"PAYMENT"; "expenses"->"EXPENSE"
        "farm_fields"->"FARM_FIELD"; "crop_seasons"->"CROP_SEASON"; "expense_details"->"EXPENSE_DETAILS"; "expense_allocations"->"EXPENSE_ALLOCATION"
        "expense_events"->"EXPENSE_EVENT"; "expense_payment_allocations"->"EXPENSE_PAYMENT_ALLOCATION"
        "audit_logs"->"AUDIT_LOG"; "deleted_logs"->"DELETED_LOG"; "mutation_events"->"MUTATION_EVENT"
        else->error("Unsupported remote table")
    }
    private val historyTables=setOf("audit_logs","deleted_logs","mutation_events")
    private val parentFkColumns=listOf("customer_id","tractor_id","work_entry_id","field_id","season_id","expense_id","event_id","allocation_id","referenced_event_id")
}
