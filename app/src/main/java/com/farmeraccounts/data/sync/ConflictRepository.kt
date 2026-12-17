package com.farmeraccounts.data.sync

import android.content.Context
import androidx.room.withTransaction
import com.farmeraccounts.data.local.db.AppDatabase
import com.farmeraccounts.data.local.db.LedgerMaintenance
import com.farmeraccounts.data.local.db.entity.AuditLogEntity
import com.farmeraccounts.data.local.db.entity.DraftEntity
import com.farmeraccounts.data.local.db.entity.OutboxEntity
import com.farmeraccounts.data.local.db.entity.SyncVersionEntity
import com.farmeraccounts.data.local.db.entity.ImmutableOperationEntity
import com.farmeraccounts.data.farm.FarmRepository
import com.farmeraccounts.domain.farm.PaymentApportionment
import com.farmeraccounts.data.remote.dto.*
import com.farmeraccounts.data.remote.mapper.toEntity
import com.farmeraccounts.data.mapper.toDomain
import com.farmeraccounts.data.repository.*
import com.farmeraccounts.domain.validation.EntryValidation
import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.postgrest.postgrest
import com.farmeraccounts.core.network.OwnerAuthPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.math.BigInteger
import java.security.MessageDigest
import java.util.UUID

enum class ConflictDecision { ACCEPT_CLOUD, SUBMIT_CORRECTION }

/** Read-only, owner-scoped preview; never itself authorizes a rebase. */
data class FarmConflictSnapshot(val billId: String, val version: Long, val watermark: Long, val payload: JsonObject)

private const val FARM_REBASE_REVIEW = "FARM_REBASE_REVIEW"
private val FARM_MUTABLE_TYPES = setOf("EXPENSE","EXPENSE_DETAILS","EXPENSE_ALLOCATION")
private val FARM_APPEND_ONLY_TYPES = setOf("EXPENSE_EVENT","EXPENSE_PAYMENT_ALLOCATION")
private val FARM_OPERATION_TYPES = FARM_MUTABLE_TYPES + FARM_APPEND_ONLY_TYPES
private val FARM_CHANGE_ORDER = listOf("EXPENSE","EXPENSE_DETAILS","EXPENSE_ALLOCATION","EXPENSE_EVENT","EXPENSE_PAYMENT_ALLOCATION")

/** Review never drops an uncertain transmitted request, financial history, or another group member. */
class ConflictRepository(private val context: Context, private val database: AppDatabase, private val client: SupabaseClient?) {
    fun observe() = database.conflictDao().observeUnresolved()

    /** Fetch a complete server aggregate at the exact revision being reviewed.
     * Any changed session or conflict invalidates the result. Applying local intent
     * still requires a separately validated, identity-preserving rebase command.
     */
    suspend fun inspectFarmSnapshot(conflictId: String, billId: String, expectedBillVersion: Long): FarmConflictSnapshot = withContext(Dispatchers.IO) {
        val conflict = requireNotNull(database.conflictDao().get(conflictId)) { "Review item no longer exists" }
        require(!conflict.resolved && expectedBillVersion > 0L) { "Review this record again" }
        val active = requireNotNull(client) { "Cloud access is not configured" }
        val auth = OwnerAuthPreferences(context)
        check(auth.enabled() && active.auth.currentUserOrNull()?.id == conflict.ownerId) { "Sign in with this ledger's owner" }
        val params = buildJsonObject { put("p_expense_id",billId); put("p_expected_version",expectedBillVersion) }
        val raw = active.postgrest.rpc("read_farm_conflict_snapshot",params).data
        require(raw.toByteArray(Charsets.UTF_8).size <= 16 * 1024 * 1024) { "Bill review is too large" }
        val body = Json.parseToJsonElement(raw).jsonObject
        val bill = body.getValue("expense").jsonObject
        require(bill["id"]?.jsonPrimitive?.content == billId && bill["owner_id"]?.jsonPrimitive?.content == conflict.ownerId &&
            bill["version"]?.jsonPrimitive?.longOrNull == expectedBillVersion && body["version"]?.jsonPrimitive?.longOrNull == expectedBillVersion) { "Cloud bill changed; review again" }
        for (field in listOf("allocations","events","payment_allocations","fields","seasons","tractors")) {
            require(body.getValue(field).jsonArray.all { it.jsonObject["owner_id"]?.jsonPrimitive?.content == conflict.ownerId }) { "Owner mismatch" }
        }
        val detail = body["details"]
        if (detail != null && detail !is JsonNull) require(detail.jsonObject["owner_id"]?.jsonPrimitive?.content == conflict.ownerId) { "Owner mismatch" }
        val related = when (conflict.entityType) {
            "EXPENSE", "EXPENSE_DETAILS" -> conflict.entityId == billId
            "EXPENSE_ALLOCATION" -> body.getValue("allocations").jsonArray.any { it.jsonObject["id"]?.jsonPrimitive?.content == conflict.entityId }
            "EXPENSE_EVENT" -> body.getValue("events").jsonArray.any { it.jsonObject["id"]?.jsonPrimitive?.content == conflict.entityId }
            "EXPENSE_PAYMENT_ALLOCATION" -> body.getValue("payment_allocations").jsonArray.any { it.jsonObject["id"]?.jsonPrimitive?.content == conflict.entityId }
            else -> false
        }
        require(related) { "This conflict is not represented in the reviewed bill" }
        check(database.conflictDao().get(conflictId) == conflict && auth.enabled() && active.auth.currentUserOrNull()?.id == conflict.ownerId) { "Review changed; try again" }
        FarmConflictSnapshot(billId,expectedBillVersion,body.getValue("watermark").jsonPrimitive.long,body)
    }

    /**
     * Produces a digest-bound, read-only review of the cloud bill and all local operations
     * that appear to belong to it. This is deliberately never submit-ready: immutable
     * operations currently store row snapshots, not typed financial intent to replay.
     */
    suspend fun previewFarmConflict(conflictId: String, expectedBillVersion: Long? = null): FarmRebaseReview {
        val conflict = requireNotNull(database.conflictDao().get(conflictId)) { "Review item no longer exists" }
        val billId = when (conflict.entityType) {
            "EXPENSE", "EXPENSE_DETAILS" -> conflict.entityId
            "EXPENSE_ALLOCATION" -> database.farmDao().allocationExpenseId(conflict.entityId)
            "EXPENSE_EVENT" -> database.farmDao().eventExpenseId(conflict.entityId)
            "EXPENSE_PAYMENT_ALLOCATION" -> database.farmDao().paymentAllocationExpenseId(conflict.entityId)
            else -> null
        }
        require(!billId.isNullOrBlank()) { "Could not identify the bill for this conflict" }
        val parentVersion = if (conflict.entityType == "EXPENSE") expectedBillVersion ?: conflict.remoteVersion
            else parentBillVersionFromConflictFeed(conflict,billId)
        require(parentVersion != null && parentVersion > 0L) { "The parent bill revision is unavailable; review the complete cloud bill again" }
        return previewFarmRebase(conflictId,billId,parentVersion)
    }

    private suspend fun parentBillVersionFromConflictFeed(conflict: com.farmeraccounts.data.local.db.entity.ConflictEntity, billId: String): Long? {
        val table = when(conflict.entityType) {
            "EXPENSE_DETAILS" -> "expense_details"
            "EXPENSE_ALLOCATION" -> "expense_allocations"
            "EXPENSE_EVENT" -> "expense_events"
            "EXPENSE_PAYMENT_ALLOCATION" -> "expense_payment_allocations"
            else -> return null
        }
        for (inbox in database.syncInboxDao().getAll().filter { it.ownerId == conflict.ownerId && !it.applied }.sortedByDescending { it.sequenceId }) {
            val records = runCatching { Json.parseToJsonElement(inbox.payloadJson).jsonObject.getValue("records").jsonArray.map { it.jsonObject } }.getOrNull() ?: continue
            val containsConflict = records.any { record ->
                record["table_name"]?.jsonPrimitive?.content == table && record["payload"]?.jsonObject?.let { row ->
                    row["id"]?.jsonPrimitive?.content == conflict.entityId && row["version"]?.jsonPrimitive?.longOrNull == conflict.remoteVersion
                } == true
            }
            if (!containsConflict) continue
            val parent = records.firstOrNull { record ->
                record["table_name"]?.jsonPrimitive?.content == "expenses" &&
                    record["payload"]?.jsonObject?.get("id")?.jsonPrimitive?.content == billId
            }?.get("payload")?.jsonObject
            val version = parent?.get("version")?.jsonPrimitive?.longOrNull
            if (version != null && version > 0L) return version
        }
        return null
    }

    suspend fun previewFarmRebase(conflictId: String, billId: String, expectedBillVersion: Long): FarmRebaseReview = withContext(Dispatchers.IO) {
        val snapshot = inspectFarmSnapshot(conflictId,billId,expectedBillVersion)
        val expectedConflict = requireNotNull(database.conflictDao().get(conflictId)) { "Review item no longer exists" }
        // Keep the local side of the preview on one ledger revision. The cloud RPC
        // stays outside this lock; the preview is read-only and cannot authorize a write.
        val local = LedgerMaintenance.mutex.withLock {
            database.withTransaction {
                val conflict = requireNotNull(database.conflictDao().get(conflictId)) { "Review item no longer exists" }
                require(!conflict.resolved && conflict == expectedConflict) { "Review changed; try again" }
                val pending = database.outboxDao().getUnconfirmed()
                val attempts = database.uploadAttemptDao().getAll()
                val phoneBill = FarmRebaseReviewContent.phone(FarmRepository(database).getBill(billId))
                Triple(conflict,pending.map { it.sequenceId }.toSet(),Triple(database.immutableOperationDao().getAll(),attempts,phoneBill))
            }
        }
        val conflict = local.first
        val pendingSequences = local.second
        val allOperations = local.third.first
        val related = farmOperationsForBill(allOperations,pendingSequences,billId,snapshot.payload)
        val relatedGroups = related.map { it.groupId }.toSet()
        val groupMembers = allOperations.filter { it.groupId in relatedGroups }
        val groupScoped = groupMembers.isNotEmpty() && groupMembers.all { it in related && operationSequence(it) in pendingSequences }
        val relatedSequences = related.mapNotNull(::operationSequence).toSet()
        val uncertain = local.third.second.any { attempt ->
            runCatching { Json.decodeFromString<List<Long>>(attempt.sequenceIdsJson).any { it in relatedSequences } }.getOrDefault(true)
        }
        val snapshotDigest = sha256(snapshot.payload.toString())
        val localDigest = farmIntentDigest(conflict.ownerId,billId,expectedBillVersion,snapshot.watermark,related)
        val displayContent = FarmRebaseDisplayContent(
            FarmRebaseReviewContent.cloud(snapshot.payload),local.third.third,FarmRebaseReviewContent.operations(related)
        )
        val displayContentSha256 = FarmRebaseReviewContent.digest(displayContent)
        val displayContentJson = FarmRebaseReviewContent.serialized(displayContent)
        require(displayContentJson.toByteArray(Charsets.UTF_8).size <= 1_048_576) { "Bill review contains too many pending details" }
        val token = UUID.randomUUID().toString()
        val result = FarmRebaseReview(
            conflictId = conflictId,
            billId = billId,
            reviewedVersion = snapshot.version,
            reviewedWatermark = snapshot.watermark,
            cloudSnapshotSha256 = snapshotDigest,
            localIntentSha256 = localDigest,
            localOperationIds = related.map { it.id },
            blockers = FarmRebaseEligibility.blockers(FarmRebaseEligibilityFacts(related.map { it.id },groupScoped,uncertain)),
            reviewToken = token,
            displayContent = displayContent,
            displayContentSha256 = displayContentSha256
        )
        val payload = buildJsonObject {
            put("conflict_id",conflictId); put("owner_id",conflict.ownerId); put("bill_id",billId)
            put("conflict_version",conflict.remoteVersion)
            put("version",snapshot.version); put("watermark",snapshot.watermark)
            put("cloud_sha256",snapshotDigest); put("local_sha256",localDigest)
            put("display_content_sha256",displayContentSha256)
            put("display_content",Json.parseToJsonElement(displayContentJson))
            put("operation_ids",JsonArray(related.map { JsonPrimitive(it.id) }))
        }
        LedgerMaintenance.mutex.withLock {
            database.withTransaction {
                require(database.conflictDao().get(conflictId) == conflict && !conflict.resolved) { "Review changed; try again" }
                database.draftDao().set(DraftEntity(
                    id = farmRebaseDraftId(conflictId), formKind = FARM_REBASE_REVIEW,
                    entityId = billId, payloadJson = payload.toString(), actionId = token,
                    updatedAt = System.currentTimeMillis()
                ))
            }
        }
        result
    }

    private fun farmRebaseDraftId(conflictId: String) = "farm-rebase:$conflictId"

    /** Rebase only an exact, durable preview that the owner explicitly confirms. */
    suspend fun submitFarmRebase(review: FarmRebaseReview, reason: String): Int = withContext(Dispatchers.IO) {
        require(review.canSubmit) { "This bill review has blockers" }
        val reviewedReason = EntryValidation.reason(reason)
        val draftId = farmRebaseDraftId(review.conflictId)
        val saved = requireNotNull(database.draftDao().get(draftId)) { "Bill review expired; inspect it again" }
        require(saved.formKind == FARM_REBASE_REVIEW && saved.actionId == review.reviewToken && saved.entityId == review.billId) {
            "Bill review identity changed; inspect it again"
        }
        val token = Json.parseToJsonElement(saved.payloadJson).jsonObject
        require(token["owner_id"]?.jsonPrimitive?.content == database.conflictDao().get(review.conflictId)?.ownerId &&
            token["version"]?.jsonPrimitive?.longOrNull == review.reviewedVersion &&
            token["watermark"]?.jsonPrimitive?.longOrNull == review.reviewedWatermark &&
            token["cloud_sha256"]?.jsonPrimitive?.content == review.cloudSnapshotSha256 &&
            token["local_sha256"]?.jsonPrimitive?.content == review.localIntentSha256 &&
            token["display_content_sha256"]?.jsonPrimitive?.content == review.displayContentSha256 &&
            review.displayContentSha256 == FarmRebaseReviewContent.digest(review.displayContent) &&
            token["display_content"]?.toString() == FarmRebaseReviewContent.serialized(review.displayContent)) {
            "Bill review token changed; inspect it again"
        }

        // This second server read binds the owner's confirmation to the same complete bill.
        val latestCloud = inspectFarmSnapshot(review.conflictId,review.billId,review.reviewedVersion)
        require(latestCloud.watermark == review.reviewedWatermark && sha256(latestCloud.payload.toString()) == review.cloudSnapshotSha256) {
            "Cloud bill changed after review; inspect it again"
        }
        val conflictBefore = requireNotNull(database.conflictDao().get(review.conflictId))
        val auth = OwnerAuthPreferences(context)
        check(auth.enabled() && client?.auth?.currentUserOrNull()?.id == conflictBefore.ownerId) { "Sign in with this ledger's owner" }

        LedgerMaintenance.mutex.withLock {
            database.withTransaction {
                val conflict = requireNotNull(database.conflictDao().get(review.conflictId))
                require(!conflict.resolved && conflict == conflictBefore && conflict.ownerId == token["owner_id"]?.jsonPrimitive?.content &&
                    conflict.remoteVersion == token["conflict_version"]?.jsonPrimitive?.longOrNull) { "Conflict changed; inspect it again" }
                require(database.draftDao().get(draftId) == saved) { "Bill review was replaced; inspect it again" }
                check(auth.enabled() && client?.auth?.currentUserOrNull()?.id == conflict.ownerId) { "Sign in with this ledger's owner" }

                val pending = database.outboxDao().getUnconfirmed()
                val pendingSequences = pending.map { it.sequenceId }.toSet()
                val operations = database.immutableOperationDao().getAll()
                val related = farmOperationsForBill(operations,pendingSequences,review.billId,latestCloud.payload)
                require(related.isNotEmpty() && related.map { it.id }.toSet() == review.localOperationIds.toSet() &&
                    farmIntentDigest(conflict.ownerId,review.billId,review.reviewedVersion,review.reviewedWatermark,related) == review.localIntentSha256) {
                    "Phone records changed after review; inspect the bill again"
                }
                val relatedGroups = related.map { it.groupId }.toSet()
                val members = operations.filter { it.groupId in relatedGroups }
                require(members.size == related.size && members.all { it in related && operationSequence(it) in pendingSequences }) {
                    "A bill change group is incomplete; resolve earlier uploads first"
                }
                require(related.all { it.entityType in FARM_OPERATION_TYPES }) { "This bill group contains unsupported records" }
                val sequences = related.mapNotNull(::operationSequence).toSet()
                require(sequences.size == related.size) { "A bill operation has no durable queue identity" }
                val farmDao = database.farmDao()
                for (row in pending.filter { it.entityType.uppercase() in FARM_OPERATION_TYPES }) {
                    val rowBillId = when(row.entityType.uppercase()) {
                        "EXPENSE","EXPENSE_DETAILS" -> row.entityId
                        "EXPENSE_ALLOCATION" -> farmDao.allocationExpenseId(row.entityId)
                        "EXPENSE_EVENT" -> farmDao.eventExpenseId(row.entityId)
                        "EXPENSE_PAYMENT_ALLOCATION" -> farmDao.paymentAllocationExpenseId(row.entityId)
                        else -> null
                    }
                    if (rowBillId == review.billId) require(row.sequenceId in sequences) {
                        "A pending farm row has no immutable reviewed operation"
                    }
                }
                require(database.uploadAttemptDao().getAll().none { attempt ->
                    runCatching { Json.decodeFromString<List<Long>>(attempt.sequenceIdsJson).any { it in sequences } }.getOrDefault(true)
                }) { "A prior upload may have reached the server; confirm it before rebasing" }
                val cloudEvents = latestCloud.payload.getValue("events").jsonArray.mapNotNull {
                    it.jsonObject["id"]?.jsonPrimitive?.contentOrNull
                }.toSet()
                val inboxes = database.syncInboxDao().getAll().filter { it.ownerId == conflict.ownerId && !it.applied && it.sequenceId > review.reviewedWatermark }
                require(inboxes.none { inbox -> inboxAffectsBill(inbox.payloadJson,review.billId,cloudEvents) }) {
                    "Newer cloud bill records arrived after review"
                }

                val summary = FarmRepository(database).getBill(review.billId)
                require(summary.payablePaise >= 0L && summary.paidPaise in 0..summary.effectiveCostPaise) { "Phone bill totals require review" }
                validateLocalPaymentAllocations(review.billId,summary.allocations.map { it.id }.toSet(),summary.paidPaise,summary.allocations.associate { it.id to it.amountPaise })

                val remoteRows = farmRemoteRows(latestCloud.payload)
                val latestMutable = related.filter { it.entityType in FARM_MUTABLE_TYPES }
                    .groupBy { it.entityType to it.entityId }.values.map { group -> group.maxBy { operationSequence(it) ?: Long.MIN_VALUE } }
                val appendOnly = related.filter { it.entityType in FARM_APPEND_ONLY_TYPES }
                require(latestMutable.any { it.entityType == "EXPENSE" && it.entityId == review.billId }) {
                    "The bill's parent revision is not part of the reviewed change group"
                }
                val ordered = (latestMutable + appendOnly).sortedWith(compareBy<ImmutableOperationEntity>({ FARM_CHANGE_ORDER.indexOf(it.entityType) }, { operationSequence(it) ?: Long.MAX_VALUE }))
                val currentDisplay = FarmRebaseDisplayContent(
                    FarmRebaseReviewContent.cloud(latestCloud.payload),FarmRebaseReviewContent.phone(summary),
                    FarmRebaseReviewContent.operations(related)
                )
                require(FarmRebaseReviewContent.digest(currentDisplay) == review.displayContentSha256) {
                    "Bill review details changed; inspect the bill again"
                }
                validateCandidateFarmBill(review.billId,latestCloud.payload,remoteRows,ordered)
                val replacementGroup = UUID.randomUUID().toString()
                val now = System.currentTimeMillis()
                var queued = 0
                val reviewedEntityKeys = linkedSetOf<Pair<String,String>>()
                for (operation in ordered) {
                    require(operation.operation != "DELETE") { "A deleted bill row cannot be restored by rebase" }
                    val localRecord = requireNotNull(operationRecord(operation)) { "A bill row snapshot is incomplete" }
                    require(localRecord["id"]?.jsonPrimitive?.content == operation.entityId) { "Bill operation identity mismatch" }
                    require(localRecord["is_deleted"]?.jsonPrimitive?.booleanOrNull != true) { "A deleted bill row cannot be restored by rebase" }
                    localRecord["owner_id"]?.jsonPrimitive?.content?.let { require(it == conflict.ownerId) { "Owner mismatch" } }
                    val key = operation.entityType to operation.entityId
                    reviewedEntityKeys += key
                    val remote = remoteRows[key]
                    val immutable = operation.entityType in FARM_APPEND_ONLY_TYPES
                    if (immutable && remote != null) {
                        require(semanticFarmRecord(localRecord) == semanticFarmRecord(remote)) {
                            "An immutable cloud financial event has the same ID with different values"
                        }
                        val version = remote["version"]?.jsonPrimitive?.longOrNull ?: error("Cloud event revision is missing")
                        database.syncVersionDao().set(SyncVersionEntity(operation.entityType,operation.entityId,version))
                        continue
                    }
                    if (remote == null) {
                        require(operation.operation == "CREATE" && database.syncVersionDao().get(operation.entityType,operation.entityId) == null) {
                            "A missing cloud row is not a safe create; review its history"
                        }
                    } else {
                        require(remote["is_deleted"]?.jsonPrimitive?.booleanOrNull != true) { "A cloud tombstone cannot be overwritten" }
                        val version = remote["version"]?.jsonPrimitive?.longOrNull ?: error("Cloud row revision is missing")
                        require((database.syncVersionDao().get(operation.entityType,operation.entityId) ?: 0L) <= version) {
                            "A newer cloud revision is already known; inspect it again"
                        }
                        database.syncVersionDao().set(SyncVersionEntity(operation.entityType,operation.entityId,version))
                        // Every farm batch must advance the parent revision, even when the
                        // explicit financial change is carried by child rows.
                        if (operation.entityType != "EXPENSE" && semanticFarmRecord(localRecord) == semanticFarmRecord(remote)) continue
                    }
                    require(!immutable || operation.operation == "CREATE") { "Financial event history is append-only" }
                    val baseVersion = remote?.get("version")?.jsonPrimitive?.longOrNull ?: 1L
                    val wire = JsonObject(localRecord + ("version" to JsonPrimitive(baseVersion)))
                    database.enqueueLedgerMutation(
                        OutboxEntity(entityType=operation.entityType,entityId=operation.entityId,
                            operationType=if (remote == null) "INSERT" else "UPDATE",createdAt=now),
                        replacementGroup,wire,reviewedReason
                    )
                    queued++
                }
                require(auth.enabled() && client?.auth?.currentUserOrNull()?.id == conflict.ownerId) { "Sign in with this ledger's owner" }
                database.outboxDao().acknowledge(sequences.toList())
                val audit = AuditLogEntity(UUID.randomUUID().toString(),"EXPENSE",review.billId,"CONFLICT_SUBMIT_CORRECTION",
                    buildJsonObject {
                        put("reason",reviewedReason); put("cloud_sha256",review.cloudSnapshotSha256)
                        put("local_sha256",review.localIntentSha256); put("rebased_operations",queued)
                    }.toString(),now)
                database.recordAudit(audit)
                val conflictKeys = reviewedEntityKeys + setOf("EXPENSE" to review.billId,"EXPENSE_DETAILS" to review.billId)
                for (item in database.conflictDao().getAll().filter {
                    !it.resolved && it.ownerId == conflict.ownerId && (it.entityType to it.entityId) in conflictKeys
                }) database.conflictDao().set(item.copy(resolved=true))
                database.draftDao().delete(draftId)
                queued
            }
        }
    }

    private suspend fun validateLocalPaymentAllocations(
        billId: String,
        activeAllocationIds: Set<String>,
        paidPaise: Long,
        weights: Map<String,Long>
    ) {
        val dao = database.farmDao()
        val events = dao.events(billId).filterNot { it.isDeleted }
        val allocations = dao.paymentAllocations(billId).filterNot { it.isDeleted }
        for (event in events) {
            val total = allocations.filter { it.eventId == event.id }.fold(0L) { sum,row -> Math.addExact(sum,row.amountPaise) }
            when (event.eventType) {
                "PAYMENT" -> require(total == event.amountPaise) { "Payment allocation total requires review" }
                "PAYMENT_REVERSAL", "CASH_REFUND" -> require(total == -event.amountPaise) { "Refund allocation total requires review" }
                "ALLOCATION_RECLASSIFICATION" -> require(total == 0L) { "Allocation correction total requires review" }
                else -> require(total == 0L) { "Bill adjustment has unexpected payment allocations" }
            }
        }
        val current = allocations.filter { it.allocationId in activeAllocationIds }.groupBy { it.allocationId }
            .mapValues { (_, rows) -> rows.fold(0L) { sum,row -> Math.addExact(sum,row.amountPaise) } }
        val expected = if (paidPaise == 0L) emptyMap() else PaymentApportionment.cumulative(weights,paidPaise)
        require((current.keys + expected.keys).all { (current[it] ?: 0L) == (expected[it] ?: 0L) }) {
            "Paid amounts do not match the reviewed allocation weights"
        }
    }

    /** Validate the exact remote-plus-phone candidate that the v2 RPC will commit. */
    private fun validateCandidateFarmBill(
        billId: String,
        snapshot: JsonObject,
        remoteRows: Map<Pair<String,String>,JsonObject>,
        operations: List<ImmutableOperationEntity>
    ) {
        val rows = remoteRows.toMutableMap()
        for (operation in operations) {
            val local = requireNotNull(operationRecord(operation)) { "A bill row snapshot is incomplete" }
            require(local["is_deleted"]?.jsonPrimitive?.booleanOrNull != true) { "A deleted bill row cannot be restored by rebase" }
            val key = operation.entityType to operation.entityId
            val remote = rows[key]
            if (operation.entityType in FARM_APPEND_ONLY_TYPES && remote != null) {
                require(semanticFarmRecord(remote) == semanticFarmRecord(local)) { "An immutable cloud financial event has the same ID with different values" }
            } else rows[key] = local
        }
        val bill = requireNotNull(rows["EXPENSE" to billId]) { "Cloud bill is missing" }
        require(bill["is_deleted"]?.jsonPrimitive?.booleanOrNull != true) { "A cloud tombstone cannot be overwritten" }
        require(rows["EXPENSE_DETAILS" to billId]?.get("is_deleted")?.jsonPrimitive?.booleanOrNull != true) { "Bill details are deleted" }
        val knownBillAllocations = rows.filterKeys { it.first == "EXPENSE_ALLOCATION" }.values.filter {
            it["is_deleted"]?.jsonPrimitive?.booleanOrNull != true
        }
        val knownBillAllocationIds = knownBillAllocations.map { it.getValue("id").jsonPrimitive.content }.toSet()
        val activeAllocations = knownBillAllocations.filter {
            it["archived"]?.jsonPrimitive?.booleanOrNull != true
        }
        require(activeAllocations.size <= 64) { "Bill has too many active allocations" }
        val allocationWeights = activeAllocations.associate { row ->
            row.getValue("id").jsonPrimitive.content to row.getValue("amount_paise").jsonPrimitive.long
        }
        require(allocationWeights.values.all { it > 0L }) { "Bill allocation amount is invalid" }
        fun activeReference(collection: String, id: String?): Boolean {
            if (id == null) return true
            return snapshot[collection]?.jsonArray?.any { row ->
                row.jsonObject["id"]?.jsonPrimitive?.content == id &&
                    row.jsonObject["is_deleted"]?.jsonPrimitive?.booleanOrNull != true &&
                    row.jsonObject["archived"]?.jsonPrimitive?.booleanOrNull != true
            } == true
        }
        for (allocation in activeAllocations) {
            val row = allocation.jsonObject
            val purpose = row.getValue("purpose").jsonPrimitive.content
            val tractor = row["tractor_id"]?.jsonPrimitive?.contentOrNull
            val field = row["field_id"]?.jsonPrimitive?.contentOrNull
            val season = row["season_id"]?.jsonPrimitive?.contentOrNull
            require(purpose in setOf("OWN_FARM","TRACTOR_BUSINESS")) { "Bill purpose is invalid" }
            if (purpose == "OWN_FARM") {
                require(activeReference("fields",field) && activeReference("seasons",season)) { "Farm field or season is unavailable" }
                if (season != null && field != null) {
                    val seasonField = snapshot.getValue("seasons").jsonArray.firstOrNull { it.jsonObject["id"]?.jsonPrimitive?.content == season }
                        ?.jsonObject?.get("field_id")?.jsonPrimitive?.contentOrNull
                    require(seasonField == null || seasonField == field) { "Season belongs to another field" }
                }
            } else require(field == null && season == null) { "Tractor cost cannot reference a farm field or season" }
            require(activeReference("tractors",tractor)) { "Referenced tractor is unavailable" }
        }
        val base = BigInteger.valueOf(bill.getValue("amount_paise").jsonPrimitive.long)
        var cost = base
        var paid = BigInteger.ZERO
        val events = rows.filterKeys { it.first == "EXPENSE_EVENT" }.values.filter {
            it["is_deleted"]?.jsonPrimitive?.booleanOrNull != true
        }
        val eventById = events.associateBy { it.getValue("id").jsonPrimitive.content }
        val refundsByPayment = mutableMapOf<String,BigInteger>()
        val allowedEventTypes = setOf("PAYMENT","PAYMENT_REVERSAL","CASH_REFUND","BILL_CREDIT","BILL_DEBIT","ALLOCATION_RECLASSIFICATION")
        for (event in events) {
            val amount = BigInteger.valueOf(event.getValue("amount_paise").jsonPrimitive.long)
            require(amount > BigInteger.ZERO) { "Financial event amount is invalid" }
            val eventType = event.getValue("event_type").jsonPrimitive.content
            require(eventType in allowedEventTypes) { "Financial event type is invalid" }
            when (eventType) {
                "BILL_DEBIT" -> cost += amount
                "BILL_CREDIT" -> cost -= amount
                "PAYMENT" -> paid += amount
                "PAYMENT_REVERSAL", "CASH_REFUND" -> paid -= amount
            }
        }
        require(cost >= BigInteger.ZERO && cost <= BigInteger.valueOf(Long.MAX_VALUE) && paid >= BigInteger.ZERO && paid <= cost) {
            "Bill cost and settlement do not balance after rebase"
        }
        require(allocationWeights.values.fold(BigInteger.ZERO) { sum, value -> sum + BigInteger.valueOf(value) } == cost) {
            "Bill allocations do not equal its adjusted cost"
        }
        val paymentRows = rows.filterKeys { it.first == "EXPENSE_PAYMENT_ALLOCATION" }.values.filter {
            it["is_deleted"]?.jsonPrimitive?.booleanOrNull != true
        }
        val byEvent = paymentRows.groupBy { it.getValue("event_id").jsonPrimitive.content }
        val actualByAllocation = mutableMapOf<String,BigInteger>()
        for (event in events) {
            val id = event.getValue("id").jsonPrimitive.content
            val type = event.getValue("event_type").jsonPrimitive.content
            val amount = BigInteger.valueOf(event.getValue("amount_paise").jsonPrimitive.long)
            val lines = byEvent[id].orEmpty()
            val distributed = lines.fold(BigInteger.ZERO) { sum, row -> sum + BigInteger.valueOf(row.getValue("amount_paise").jsonPrimitive.long) }
            val target = when(type) {
                "PAYMENT" -> amount
                "PAYMENT_REVERSAL", "CASH_REFUND" -> amount.negate()
                "ALLOCATION_RECLASSIFICATION" -> BigInteger.ZERO
                else -> BigInteger.ZERO
            }
            require(distributed == target) { "Financial event allocation is incomplete" }
            if (type == "PAYMENT_REVERSAL" || type == "CASH_REFUND") {
                val referenceId = event["referenced_event_id"]?.jsonPrimitive?.contentOrNull
                val reference = referenceId?.let(eventById::get)
                require(reference?.get("event_type")?.jsonPrimitive?.content == "PAYMENT") { "Refund does not refer to a bill payment" }
                val refunded = (refundsByPayment[referenceId] ?: BigInteger.ZERO) + amount
                require(refunded <= BigInteger.valueOf(reference.getValue("amount_paise").jsonPrimitive.long)) {
                    "Refunds and reversals exceed the referenced payment"
                }
                refundsByPayment[referenceId] = refunded
            }
            for (row in lines) {
                val allocationId = row.getValue("allocation_id").jsonPrimitive.content
                require(allocationId in knownBillAllocationIds) { "Financial event references a retired or foreign allocation" }
                actualByAllocation[allocationId] = (actualByAllocation[allocationId] ?: BigInteger.ZERO) +
                    BigInteger.valueOf(row.getValue("amount_paise").jsonPrimitive.long)
            }
        }
        require(byEvent.keys.all { it in eventById }) { "Payment allocation refers to an unavailable event" }
        val expected = if (paid == BigInteger.ZERO) emptyMap() else PaymentApportionment.cumulative(
            allocationWeights,paid.toLong()
        )
        require((knownBillAllocationIds + actualByAllocation.keys + expected.keys).all { id ->
            (actualByAllocation[id] ?: BigInteger.ZERO) == BigInteger.valueOf(expected[id] ?: 0L)
        }) { "Payments do not match cumulative allocation targets after rebase" }
    }

    private fun farmOperationsForBill(
        operations: List<ImmutableOperationEntity>,
        pendingSequences: Set<Long>,
        billId: String,
        cloud: JsonObject
    ): List<ImmutableOperationEntity> {
        val pending = operations.filter { operationSequence(it) in pendingSequences }
        val cloudEventIds = cloud["events"]?.jsonArray?.mapNotNull { it.jsonObject["id"]?.jsonPrimitive?.contentOrNull }?.toSet().orEmpty()
        val localEventIds = pending.filter { it.entityType == "EXPENSE_EVENT" && operationRecord(it)?.get("expense_id")?.jsonPrimitive?.contentOrNull == billId }
            .map { it.entityId }.toSet()
        return pending.filter { operation ->
            val record = operationRecord(operation) ?: return@filter false
            when (operation.entityType) {
                "EXPENSE", "EXPENSE_DETAILS" -> operation.entityId == billId
                "EXPENSE_ALLOCATION", "EXPENSE_EVENT" -> record["expense_id"]?.jsonPrimitive?.contentOrNull == billId
                "EXPENSE_PAYMENT_ALLOCATION" -> record["event_id"]?.jsonPrimitive?.contentOrNull in (cloudEventIds + localEventIds)
                else -> false
            }
        }
    }

    private fun operationSequence(operation: ImmutableOperationEntity): Long? = runCatching {
        Json.parseToJsonElement(operation.payloadJson).jsonObject.getValue("outbox_sequence_id").jsonPrimitive.long
    }.getOrNull()

    private fun farmIntentDigest(ownerId: String, billId: String, version: Long, watermark: Long, operations: List<ImmutableOperationEntity>): String {
        val material = operations.sortedBy { operationSequence(it) ?: Long.MAX_VALUE }.joinToString("\n") {
            "${it.id}|${it.groupId}|${it.entityType}|${it.entityId}|${it.operation}|${it.reason.orEmpty()}|${it.payloadJson}"
        }
        return sha256("$ownerId|$billId|$version|$watermark|$material")
    }

    private fun farmRemoteRows(snapshot: JsonObject): Map<Pair<String,String>,JsonObject> {
        val result = linkedMapOf<Pair<String,String>,JsonObject>()
        fun one(type: String, row: JsonObject?) {
            if (row == null) return
            row["id"]?.jsonPrimitive?.contentOrNull?.let { result[type to it] = row }
        }
        fun many(type: String, key: String) {
            snapshot[key]?.jsonArray?.forEach { one(type,it.jsonObject) }
        }
        one("EXPENSE",snapshot["expense"]?.jsonObject)
        one("EXPENSE_DETAILS",snapshot["details"] as? JsonObject)
        many("EXPENSE_ALLOCATION","allocations")
        many("EXPENSE_EVENT","events")
        many("EXPENSE_PAYMENT_ALLOCATION","payment_allocations")
        return result
    }

    private fun semanticFarmRecord(row: JsonObject): JsonObject = JsonObject(row.filterKeys {
        it !in setOf("owner_id","version","created_at","updated_at")
    })

    private fun inboxAffectsBill(payloadJson: String, billId: String, existingEvents: Set<String>): Boolean = runCatching {
        val records = Json.parseToJsonElement(payloadJson).jsonObject.getValue("records").jsonArray.map { it.jsonObject }
        val billEvents = records.filter { it["table_name"]?.jsonPrimitive?.content == "expense_events" }.mapNotNull {
            it["payload"]?.jsonObject?.get("id")?.jsonPrimitive?.contentOrNull
        }.toSet() + existingEvents
        records.any { record ->
            val table = record["table_name"]?.jsonPrimitive?.content
            val row = record["payload"]?.jsonObject ?: return@any false
            when (table) {
                "expenses" -> row["id"]?.jsonPrimitive?.content == billId
                "expense_details" -> row["id"]?.jsonPrimitive?.content == billId
                "expense_allocations","expense_events" -> row["expense_id"]?.jsonPrimitive?.content == billId
                "expense_payment_allocations" -> row["event_id"]?.jsonPrimitive?.content in billEvents
                else -> false
            }
        }
    }.getOrDefault(true)

    private fun operationRecord(operation: com.farmeraccounts.data.local.db.entity.ImmutableOperationEntity): JsonObject? = runCatching {
        Json.parseToJsonElement(operation.payloadJson).jsonObject.getValue("record").jsonObject
    }.getOrNull()

    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    suspend fun resolveReviewed(id: String, version: Long, decision: ConflictDecision, reason: String) {
        val conflict = requireNotNull(database.conflictDao().get(id))
        if (conflict.entityType in FARM_OPERATION_TYPES) {
            if (decision == ConflictDecision.SUBMIT_CORRECTION) error("Farm corrections require the reviewed whole-bill command")
            resolveCloudGroup(id,version,decision,reason)
            return
        }
        val ops = database.immutableOperationDao().getAll()
        val groups = ops.filter { it.entityType == conflict.entityType && it.entityId == conflict.entityId }.map { it.groupId }.toSet()
        val grouped = ops.any { it.groupId in groups && (it.entityType != conflict.entityType || it.entityId != conflict.entityId) }
        if (!grouped) resolve(id,version,decision,reason)
        else resolveCloudGroup(id,version,decision,reason)
    }

    /** Retry a quarantined group only when its records can be safely applied together. */
    suspend fun retryQuarantined(id: String) = withContext(Dispatchers.IO) {
        LedgerMaintenance.mutex.withLock {
            database.withTransaction {
                val conflict = requireNotNull(database.conflictDao().get(id))
                require(conflict.entityType == "GROUP" && !conflict.resolved) { "This item is not awaiting a group retry" }
                val inbox = requireNotNull(database.syncInboxDao().get(conflict.entityId))
                require(inbox.ownerId == conflict.ownerId && !inbox.applied) { "Cloud group changed" }
                val records = Json.parseToJsonElement(inbox.payloadJson).jsonObject.getValue("records").jsonArray.map { it.jsonObject }
                require(records.isNotEmpty()) { "Cloud group is empty" }
                val pending = database.outboxDao().getUnconfirmed().map { it.entityId }.toSet()
                val applier = VersionedHydrationManager(database, client, context)
                for (record in records) {
                    val table = record.getValue("table_name").jsonPrimitive.content
                    val payload = record.getValue("payload").jsonObject
                    require(payload["owner_id"]?.jsonPrimitive?.content == conflict.ownerId) { "Owner mismatch" }
                    val entityId = payload.getValue("id").jsonPrimitive.content
                    require(entityId !in pending) { "Review local changes before retrying this group" }
                    applier.applyRecord(table, payload)
                    val type = tableType(table)
                    val version = payload["version"]?.jsonPrimitive?.longOrNull
                    if (type != null && version != null) {
                        val known = database.syncVersionDao().get(type,entityId) ?: 0L
                        require(version >= known) { "A newer cloud version has already been applied" }
                        database.syncVersionDao().set(SyncVersionEntity(type,entityId,version))
                    }
                }
                database.syncInboxDao().markApplied(inbox.id)
                database.conflictDao().set(conflict.copy(resolved = true))
            }
        }
    }

    private fun tableType(table: String): String? = when(table) {
        "customers" -> "CUSTOMER"; "tractors" -> "TRACTOR"; "work_entries" -> "WORK_ENTRY"
        "payments" -> "PAYMENT"; "expenses" -> "EXPENSE"; "farm_fields" -> "FARM_FIELD"
        "crop_seasons" -> "CROP_SEASON"; "expense_details" -> "EXPENSE_DETAILS"
        "expense_allocations" -> "EXPENSE_ALLOCATION"; "expense_events" -> "EXPENSE_EVENT"
        "expense_payment_allocations" -> "EXPENSE_PAYMENT_ALLOCATION"; else -> null
    }

    /** Accept all members of a pending local group only if the server supplies every member. */
    suspend fun acceptCloudGroup(id: String, expectedRemoteVersion: Long, reason: String) =
        resolveCloudGroup(id,expectedRemoteVersion,ConflictDecision.ACCEPT_CLOUD,reason)

    private suspend fun resolveCloudGroup(id: String, expectedRemoteVersion: Long, decision: ConflictDecision, reason: String) = withContext(Dispatchers.IO) {
        val reviewedReason = EntryValidation.reason(reason)
        LedgerMaintenance.mutex.withLock {
            database.withTransaction {
                val conflict = requireNotNull(database.conflictDao().get(id))
                require(!conflict.resolved && conflict.entityType != "GROUP" && conflict.remoteVersion == expectedRemoteVersion) { "Review this record again" }
                val allOps = database.immutableOperationDao().getAll()
                val pending = database.outboxDao().getUnconfirmed()
                val pendingBySeq = pending.associateBy { it.sequenceId }
                fun sequence(op: com.farmeraccounts.data.local.db.entity.ImmutableOperationEntity) =
                    Json.parseToJsonElement(op.payloadJson).jsonObject.getValue("outbox_sequence_id").jsonPrimitive.long
                val outstanding = allOps.filter { sequence(it) in pendingBySeq }
                val groupIds = outstanding.filter { it.entityType == conflict.entityType && it.entityId == conflict.entityId }.map { it.groupId }.toSet()
                require(groupIds.isNotEmpty()) { "No local group is waiting for review" }
                val members = outstanding.filter { it.groupId in groupIds }
                val memberKeys = members.map { it.entityType to it.entityId }.toSet()
                if (decision == ConflictDecision.SUBMIT_CORRECTION) {
                    require(members.size == memberKeys.size && members.all { it.entityType in setOf("CUSTOMER","TRACTOR","WORK_ENTRY","PAYMENT") }) {
                        "This financial group needs a whole-bill correction"
                    }
                }
                val related = database.syncInboxDao().pending(conflict.ownerId).filter { inbox ->
                    val records = Json.parseToJsonElement(inbox.payloadJson).jsonObject.getValue("records").jsonArray
                    records.any { row -> row.jsonObject.let { record ->
                        val payload = record.getValue("payload").jsonObject
                        tableType(record.getValue("table_name").jsonPrimitive.content) == conflict.entityType &&
                            payload["id"]?.jsonPrimitive?.content == conflict.entityId &&
                            payload["version"]?.jsonPrimitive?.longOrNull == expectedRemoteVersion
                    } }
                }
                require(related.size == 1) { "Cloud group changed; review it again" }
                val inbox = related.single()
                val records = Json.parseToJsonElement(inbox.payloadJson).jsonObject.getValue("records").jsonArray.map { it.jsonObject }
                val remoteKeys = records.mapNotNull { record ->
                    tableType(record.getValue("table_name").jsonPrimitive.content)?.let { it to record.getValue("payload").jsonObject.getValue("id").jsonPrimitive.content }
                }.toSet()
                val unconfirmedChildTypes = setOf("EXPENSE_ALLOCATION", "EXPENSE_EVENT", "EXPENSE_PAYMENT_ALLOCATION")
                val localOnlyChildKeys = if (decision == ConflictDecision.ACCEPT_CLOUD) {
                    memberKeys.filter { (type, entityId) ->
                        type in unconfirmedChildTypes && database.syncVersionDao().get(type, entityId) == null
                    }.toSet()
                } else emptySet()
                val requiredRemoteKeys = memberKeys - localOnlyChildKeys
                require(remoteKeys.containsAll(requiredRemoteKeys)) { "Cloud history does not contain every local group member; review each remaining record first" }
                if (decision == ConflictDecision.SUBMIT_CORRECTION) require(records.none { record ->
                    val payload = record.getValue("payload").jsonObject
                    (tableType(record.getValue("table_name").jsonPrimitive.content) to payload.getValue("id").jsonPrimitive.content) in memberKeys &&
                        payload["is_deleted"]?.jsonPrimitive?.booleanOrNull == true
                }) { "A deleted record cannot be restored implicitly" }
                val sequences = members.map(::sequence).toSet()
                require(database.uploadAttemptDao().getAll().none { attempt -> Json.decodeFromString<List<Long>>(attempt.sequenceIdsJson).any { it in sequences } }) { "Confirm previous uploads before review" }
                require(pending.none { (it.entityType to it.entityId) in remoteKeys && it.sequenceId !in sequences }) { "A newer local edit needs separate review" }
                // No later downloaded cloud version may be silently replaced by the reviewed candidate.
                val otherInbox = database.syncInboxDao().getAll().filter { it.ownerId == conflict.ownerId && it.sequenceId > inbox.sequenceId }
                require(otherInbox.none { newer -> Json.parseToJsonElement(newer.payloadJson).jsonObject.getValue("records").jsonArray.any { row ->
                    val record = row.jsonObject
                    val payload = record.getValue("payload").jsonObject
                    (tableType(record.getValue("table_name").jsonPrimitive.content) to payload.getValue("id").jsonPrimitive.content) in memberKeys
                } }) { "Newer cloud changes arrived; review again" }
                database.outboxDao().acknowledge(sequences.toList())
                if (decision == ConflictDecision.ACCEPT_CLOUD) {
                    val now = System.currentTimeMillis()
                    for ((type, entityId) in localOnlyChildKeys - remoteKeys) {
                        when (type) {
                            "EXPENSE_ALLOCATION" -> database.farmDao().allAllocations().firstOrNull { it.id == entityId && !it.isDeleted }
                                ?.let { database.farmDao().upsertAllocation(it.copy(isDeleted = true, updatedAt = now)) }
                            "EXPENSE_EVENT" -> database.farmDao().event(entityId)?.takeIf { !it.isDeleted }
                                ?.let { database.farmDao().upsertEvent(it.copy(isDeleted = true, updatedAt = now)) }
                            "EXPENSE_PAYMENT_ALLOCATION" -> database.farmDao().allPaymentAllocations().firstOrNull { it.id == entityId && !it.isDeleted }
                                ?.let { database.farmDao().upsertPaymentAllocation(it.copy(isDeleted = true, updatedAt = now)) }
                        }
                    }
                }
                val applier = VersionedHydrationManager(database,client,context)
                for (record in records) {
                    val table = record.getValue("table_name").jsonPrimitive.content
                    val payload = record.getValue("payload").jsonObject
                    require(payload["owner_id"]?.jsonPrimitive?.content == conflict.ownerId) { "Owner mismatch" }
                    val entityId = payload.getValue("id").jsonPrimitive.content
                    val type = tableType(table)
                    val version = payload["version"]?.jsonPrimitive?.longOrNull
                    val known = if (type == null) 0L else database.syncVersionDao().get(type,entityId) ?: 0L
                    if (version == null || version >= known) {
                        applier.applyRecord(table,payload)
                        if (type != null && version != null) database.syncVersionDao().set(SyncVersionEntity(type,entityId,version))
                    }
                }
                if (decision == ConflictDecision.SUBMIT_CORRECTION) {
                    val replacementGroup = UUID.randomUUID().toString()
                    for (op in members.sortedBy(::sequence)) {
                        val captured = Json.parseToJsonElement(op.payloadJson).jsonObject.getValue("record").jsonObject
                        val version = requireNotNull(database.syncVersionDao().get(op.entityType,op.entityId))
                        val corrected = JsonObject(captured + mapOf("owner_id" to JsonPrimitive(conflict.ownerId), "version" to JsonPrimitive(Math.addExact(version,1))))
                        val table = when (op.entityType) { "CUSTOMER" -> "customers"; "TRACTOR" -> "tractors"; "WORK_ENTRY" -> "work_entries"; "PAYMENT" -> "payments"; else -> error("Unsupported correction") }
                        applier.applyRecord(table,corrected)
                        database.enqueueLedgerMutation(OutboxEntity(entityType=op.entityType,entityId=op.entityId,operationType="UPDATE"),replacementGroup,corrected,reviewedReason)
                    }
                }
                database.syncInboxDao().markApplied(inbox.id)
                for (item in database.conflictDao().getAll().filter { !it.resolved && it.ownerId == conflict.ownerId && (it.entityType to it.entityId) in memberKeys })
                    database.conflictDao().set(item.copy(resolved = true))
                val audit = AuditLogEntity(UUID.randomUUID().toString(),conflict.entityType,conflict.entityId,"CONFLICT_${decision.name}_GROUP",reviewedReason)
                database.auditLogDao().insert(audit)
                database.outboxDao().insert(OutboxEntity(entityType="AUDIT_LOG",entityId=audit.id,operationType="INSERT"))
            }
        }
    }

    suspend fun resolve(id: String, expectedRemoteVersion: Long, decision: ConflictDecision, reason: String) = withContext(Dispatchers.IO) {
        val reviewedReason = EntryValidation.reason(reason)
        LedgerMaintenance.mutex.withLock {
            database.withTransaction {
                val conflict = requireNotNull(database.conflictDao().get(id)) { "Review item no longer exists" }
                if(conflict.resolved) return@withTransaction
                require(conflict.remoteVersion == expectedRemoteVersion) { "Cloud record changed. Review it again" }
                val type = conflict.entityType
                require((database.syncVersionDao().get(type,conflict.entityId) ?: 0L) <= expectedRemoteVersion) { "Cloud record changed. Review it again" }
                require(database.syncInboxDao().getAll().none { inbox ->
                    inbox.ownerId == conflict.ownerId && runCatching {
                        Json.parseToJsonElement(inbox.payloadJson).jsonObject.getValue("records").jsonArray.any { row ->
                            val record = row.jsonObject
                            val payload = record.getValue("payload").jsonObject
                            tableType(record.getValue("table_name").jsonPrimitive.content) == type &&
                                payload["id"]?.jsonPrimitive?.content == conflict.entityId &&
                                (payload["version"]?.jsonPrimitive?.longOrNull ?: 0L) > expectedRemoteVersion
                        }
                    }.getOrDefault(false)
                }) { "Newer cloud changes arrived. Review them first" }
                val table = when(type) { "CUSTOMER"->"customers"; "TRACTOR"->"tractors"; "WORK_ENTRY"->"work_entries"; "PAYMENT"->"payments"; "EXPENSE"->"expenses"; else->error("This complete financial group needs supported review before it can be applied") }
                val operations = database.immutableOperationDao().getAll()
                val affected = operations.filter { it.entityType == type && it.entityId == conflict.entityId }
                val groupIds = affected.map { it.groupId }.toSet()
                require(operations.none { it.groupId in groupIds && (it.entityId != conflict.entityId || it.entityType != type) }) { "Review this complete financial group together" }
                val pending = database.outboxDao().getUnconfirmed().filter { it.entityType.equals(type,true) && it.entityId == conflict.entityId }
                val sequences = pending.map { it.sequenceId }.toSet()
                val uncertain = database.uploadAttemptDao().getAll().any { attempt ->
                    Json.decodeFromString<List<Long>>(attempt.sequenceIdsJson).any { it in sequences }
                }
                require(!uncertain) { "Confirm the previous upload before resolving this record" }
                val remote = Json.parseToJsonElement(conflict.remoteJson).jsonObject
                require(remote["owner_id"]?.jsonPrimitive?.content == conflict.ownerId) { "Owner mismatch" }
                require(remote["id"]?.jsonPrimitive?.content == conflict.entityId && remote["version"]?.jsonPrimitive?.longOrNull == expectedRemoteVersion) { "Cloud record changed. Review it again" }
                require(decision != ConflictDecision.SUBMIT_CORRECTION || remote["is_deleted"]?.jsonPrimitive?.booleanOrNull != true) { "Deleted records cannot be restored implicitly. Create a reviewed new record" }
                // Intent stays in immutable_operations; only its delivery is explicitly declined.
                database.outboxDao().acknowledge(pending.map { it.sequenceId })
                VersionedHydrationManager(database,client,context).applyRecord(table,remote)
                database.syncVersionDao().set(SyncVersionEntity(type,conflict.entityId,expectedRemoteVersion))
                if(decision == ConflictDecision.SUBMIT_CORRECTION) {
                    val local=Json.parseToJsonElement(conflict.localJson)
                    val localDeleted = local.jsonObject["is_deleted"]?.jsonPrimitive?.booleanOrNull == true
                    when(type) {
                        "CUSTOMER" -> if (localDeleted) CustomerRepositoryImpl(database).softDeleteCustomer(conflict.entityId, reviewedReason)
                            else CustomerRepositoryImpl(database).updateCustomer(Json.decodeFromJsonElement<CustomerDto>(local).toEntity().toDomain(),reviewedReason)
                        "WORK_ENTRY" -> if (localDeleted) WorkRepositoryImpl(database).softDeleteWorkEntry(conflict.entityId, reviewedReason)
                            else WorkRepositoryImpl(database).updateWorkEntry(Json.decodeFromJsonElement<WorkEntryDto>(local).toEntity().toDomain(),reviewedReason)
                        "PAYMENT" -> if (localDeleted) PaymentRepositoryImpl(database).softDeletePayment(conflict.entityId, reviewedReason)
                            else PaymentRepositoryImpl(database).updatePayment(Json.decodeFromJsonElement<PaymentDto>(local).toEntity().toDomain(),reviewedReason)
                        "EXPENSE" -> if (localDeleted) ExpenseRepositoryImpl(database).softDeleteExpense(conflict.entityId, reviewedReason)
                            else ExpenseRepositoryImpl(database).updateExpense(Json.decodeFromJsonElement<ExpenseDto>(local).toEntity().toDomain(),reviewedReason)
                        else -> error("Create a reviewed correction for this record type")
                    }
                }
                val audit=AuditLogEntity(UUID.randomUUID().toString(),type,conflict.entityId,"CONFLICT_${decision.name}",reviewedReason)
                database.auditLogDao().insert(audit)
                database.outboxDao().insert(OutboxEntity(entityType="AUDIT_LOG",entityId=audit.id,operationType="INSERT"))
                database.conflictDao().set(conflict.copy(resolved=true))
            }
        }
    }
}
