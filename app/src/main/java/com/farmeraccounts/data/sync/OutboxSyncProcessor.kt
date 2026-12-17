package com.farmeraccounts.data.sync

import androidx.room.withTransaction
import com.farmeraccounts.data.local.db.AppDatabase
import com.farmeraccounts.data.local.db.LedgerMaintenance
import com.farmeraccounts.data.local.db.entity.AuditLogEntity
import com.farmeraccounts.data.local.db.entity.OutboxEntity
import com.farmeraccounts.data.local.db.entity.UploadAttemptEntity
import com.farmeraccounts.data.local.db.entity.SyncVersionEntity
import com.farmeraccounts.data.remote.mapper.TimestampIsoConverter
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.util.UUID
import com.farmeraccounts.data.remote.mapper.toDto
import com.farmeraccounts.data.repository.enqueueLedgerMutation
import com.farmeraccounts.data.repository.recordAudit
import com.farmeraccounts.data.local.db.entity.ConflictEntity
import com.farmeraccounts.data.farm.FarmRepository
import com.farmeraccounts.domain.farm.LegacyExpenseConversionCommand
import com.farmeraccounts.domain.farm.LegacyExpenseDecision
import com.farmeraccounts.domain.validation.EntryValidation
import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.exceptions.RestException
import io.github.jan.supabase.postgrest.exception.PostgrestRestException
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.postgrest.postgrest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock

data class OutboxSyncResult(
    val processedCount: Int,
    val failedCount: Int,
    val errors: List<String>,
    val hasRetryableWork: Boolean = false
)

class OutboxSyncProcessor private constructor(
    private val database: AppDatabase,
    private val supabaseClient: SupabaseClient?,
    private val uploadOverride: (suspend (OutboxEntity, String) -> Unit)?,
    private val receiptOverride: (suspend (JsonObject) -> String)?,
    private val authorized: (suspend (String) -> Boolean)? = null
) {
    constructor(database: AppDatabase, supabaseClient: SupabaseClient) : this(database, supabaseClient, null, null)

    constructor(database: AppDatabase, supabaseClient: SupabaseClient, authorized: suspend (String) -> Boolean) :
        this(database, supabaseClient, null, null, authorized)

    internal constructor(database: AppDatabase, upload: suspend (OutboxEntity, String) -> Unit) :
        this(database, null, upload, null)
    internal constructor(database: AppDatabase, submit: suspend (JsonObject) -> String) :
        this(database, null, null, submit)
    private val outboxDao = database.outboxDao()
    private val customerDao = database.customerDao()
    private val tractorDao = database.tractorDao()
    private val workEntryDao = database.workEntryDao()
    private val paymentDao = database.paymentDao()
    private val expenseDao = database.expenseDao()
    private val auditDao = database.auditLogDao()

    /**
     * Queue a v2 replacement only after an owner explicitly reviews a definitive v1
     * protocol rejection. The old request and conflict stay durable until the v2 receipt
     * confirms. Farm expenses require a separate farm-aware decision and are rejected here.
     */
    suspend fun queueReviewedLegacyReplacement(conflictId: String, ownerId: String, reason: String): String = withContext(Dispatchers.IO) {
        check(uploadOverride == null && supabaseClient != null) { "Reviewed recovery requires the authenticated sync processor" }
        check(authorized?.invoke(ownerId) ?: (supabaseClient.auth.currentUserOrNull()?.id == ownerId)) { "Sign in with this ledger's owner" }
        val reviewedReason = EntryValidation.reason(reason)
        LedgerMaintenance.mutex.withLock {
            database.withTransaction {
                val conflict = requireNotNull(database.conflictDao().get(conflictId)) { "Review item no longer exists" }
                require(!conflict.resolved && conflict.entityType == "LEGACY_PROTOCOL" && conflict.ownerId == ownerId) { "This request is not awaiting legacy review" }
                val attempt = requireNotNull(database.uploadAttemptDao().getAll().firstOrNull { it.requestId == conflict.entityId }) { "Frozen request is unavailable" }
                val checkpoint = requireNotNull(database.syncCheckpointDao().get(ownerId)) { "Complete cloud review before converting this request" }
                require(checkpoint.completedAt > 0 && checkpoint.cursor >= checkpoint.highWatermark) { "Complete cloud review before converting this request" }
                val currentVersion = database.syncVersionDao().get(attempt.entityType, attempt.entityId)
                val plan = LegacyProtocolReplacementPolicy.plan(conflict,attempt,ownerId,currentVersion,reviewedReason)
                if (plan.operationType == "SOFT_DELETE") {
                    val deletion = database.deletedLogDao().getLatestForEntity(plan.entityType,plan.entityId)
                    require(deletion != null && deletion.entityType == plan.entityType && deletion.entityId == plan.entityId) {
                        "Deletion history is missing; this request cannot be safely converted"
                    }
                }
                val currentConflicts = database.conflictDao().getAll()
                require(currentConflicts.none { !it.resolved && it.id != conflict.id && it.ownerId == ownerId && it.entityType == plan.entityType && it.entityId == plan.entityId }) {
                    "Review the current cloud record conflict first"
                }
                val recoveryGroup = legacyRecoveryGroup(conflict.id)
                val existingOperations = database.immutableOperationDao().getAll()
                val existingGroup = existingOperations.filter { it.groupId == recoveryGroup }
                if (existingGroup.isNotEmpty()) {
                    val sequences = existingGroup.mapNotNull { operationSequence(it) }.toSet()
                    val queued = database.outboxDao().getUnconfirmed().filter { it.sequenceId in sequences }
                    val frozenReplacement = database.uploadAttemptDao().getAll().any {
                        it.entityType == "LEDGER_BATCH" && it.entityId == recoveryGroup
                    }
                    require(frozenReplacement || queued.size == sequences.size && queued.all { it.syncStatus in setOf("PENDING","IN_PROGRESS") }) {
                        "The reviewed replacement was rejected; review the latest cloud record before trying again"
                    }
                    val reviewAudit = auditDao.getLatestForEntity(plan.entityType,plan.entityId)
                    val reviewReason = reviewAudit?.takeIf { it.action == "LEGACY_PROTOCOL_REPLACEMENT_REVIEWED" }
                        ?.details?.let { details -> runCatching { Json.parseToJsonElement(details).jsonObject["reason"]?.jsonPrimitive?.content }.getOrNull() }
                    if (reviewReason != reviewedReason) throw LegacyReviewAlreadyQueuedException(
                        "A reviewed replacement already has saved choices. Sync that replacement before reviewing again."
                    )
                    return@withTransaction recoveryGroup
                }
                val frozenSequences = plan.originalSequences.toSet()
                val unconfirmed = database.outboxDao().getUnconfirmed()
                val oldRows = unconfirmed.filter { it.sequenceId in frozenSequences }
                require(oldRows.size == frozenSequences.size && oldRows.all {
                    it.entityType.equals(plan.entityType,ignoreCase = true) && it.entityId == plan.entityId && it.syncStatus == "FAILED"
                }) { "The frozen request no longer matches pending local changes" }
                require(unconfirmed.none { it.entityType.equals(plan.entityType,ignoreCase = true) && it.entityId == plan.entityId && it.sequenceId !in frozenSequences }) {
                    "Newer local edits need their own review before converting this request"
                }
                require(database.uploadAttemptDao().getAll().none { other -> other.requestId != attempt.requestId &&
                    runCatching { Json.decodeFromString<List<Long>>(other.sequenceIdsJson).any { it in frozenSequences } }.getOrDefault(true) }) {
                    "Another upload for this record is still uncertain"
                }
                val now = System.currentTimeMillis()
                database.enqueueLedgerMutation(
                    OutboxEntity(entityType=plan.entityType,entityId=plan.entityId,operationType=plan.operationType,createdAt=now),
                    recoveryGroup,plan.payload,reviewedReason
                )
                val audit = AuditLogEntity(UUID.randomUUID().toString(),plan.entityType,plan.entityId,
                    "LEGACY_PROTOCOL_REPLACEMENT_REVIEWED",buildJsonObject {
                        put("reason",reviewedReason); put("old_request_id",attempt.requestId)
                        put("old_sequences",JsonArray(plan.originalSequences.map(::JsonPrimitive)))
                        put("frozen_payload_sha256",sha256(attempt.payloadJson))
                    }.toString(),now)
                database.recordAudit(audit)
                recoveryGroup
            }
        }
    }

    /**
     * Farm-aware expense conversion. The user's purpose, cost class, exact share,
     * paid amount and method are explicit; the old frozen v1 request remains until
     * the v2 batch receipt is confirmed.
     */
    suspend fun queueReviewedLegacyExpense(
        conflictId: String,
        ownerId: String,
        reason: String,
        decision: LegacyExpenseDecision
    ): String = withContext(Dispatchers.IO) {
        check(uploadOverride == null && supabaseClient != null) { "Reviewed recovery requires the authenticated sync processor" }
        check(authorized?.invoke(ownerId) ?: (supabaseClient.auth.currentUserOrNull()?.id == ownerId)) { "Sign in with this ledger's owner" }
        val reviewedReason = EntryValidation.reason(reason)
        val recoveryGroup = legacyRecoveryGroup(conflictId) // UUID required by MutationContext
        LedgerMaintenance.mutex.withLock {
            val initialConflict = requireNotNull(database.conflictDao().get(conflictId)) { "Review item no longer exists" }
        val original = requireNotNull(database.uploadAttemptDao().getAll().firstOrNull { it.requestId == initialConflict.entityId }) {
            "Frozen request is unavailable"
        }
        require(LegacyProtocolReplacementPolicy.isDefinitivelyRejected(initialConflict,original,ownerId)) {
            "Only the exact confirmed protocol rejection can be converted"
        }
        val initialParams = json.parseToJsonElement(original.payloadJson).jsonObject
        require(initialParams.getValue("p_entity_type").jsonPrimitive.content == "EXPENSE" &&
            initialParams.getValue("p_entity_id").jsonPrimitive.content == original.entityId) {
            "This is not a legacy expense request"
        }
        val expenseId = original.entityId
        val existingGroup = database.immutableOperationDao().getAll().filter { it.groupId == recoveryGroup }
        if (existingGroup.isNotEmpty()) {
            val sequences = existingGroup.mapNotNull(::operationSequence).toSet()
            val queued = database.outboxDao().getUnconfirmed().filter { it.sequenceId in sequences }
            val frozenReplacement = database.uploadAttemptDao().getAll().any {
                it.entityType == "LEDGER_BATCH" && it.entityId == recoveryGroup
            }
            require(frozenReplacement || queued.size == sequences.size && queued.all { it.syncStatus in setOf("PENDING","IN_PROGRESS") }) {
                "The reviewed farm conversion was rejected; review the latest cloud state before changing decisions"
            }
            val reviewAudit = auditDao.getLatestForEntity("EXPENSE",expenseId)
            val saved = reviewAudit?.takeIf { it.action == "LEGACY_PROTOCOL_CONVERSION" }
                ?.details?.let { details -> runCatching { Json.parseToJsonElement(details).jsonObject }.getOrNull() }
            val matches = saved != null && saved["old_request_id"]?.jsonPrimitive?.content == original.requestId &&
                saved["owner_id"]?.jsonPrimitive?.content == ownerId && saved["reason"]?.jsonPrimitive?.content == reviewedReason &&
                saved["purpose"]?.jsonPrimitive?.content == decision.purpose.name &&
                saved["cost_class"]?.jsonPrimitive?.content == decision.costClass.name &&
                saved["tractor_id"]?.jsonPrimitive?.contentOrNull == decision.tractorId &&
                saved["tractor_share_paise"]?.jsonPrimitive?.longOrNull == decision.tractorSharePaise &&
                saved["paid_now_paise"]?.jsonPrimitive?.longOrNull == decision.paidNowPaise &&
                saved["payment_method"]?.jsonPrimitive?.contentOrNull == decision.paymentMethod?.name &&
                saved["payment_date"]?.jsonPrimitive?.longOrNull == decision.paymentDate
            if (!matches) throw LegacyReviewAlreadyQueuedException(
                "A farm conversion already has saved choices. Sync that conversion before reviewing again."
            )
            return@withLock recoveryGroup
        }
        val expectedVersion = database.syncVersionDao().get("EXPENSE",expenseId)
        val command = LegacyExpenseConversionCommand(
            expenseId=expenseId, ownerId=ownerId, originalRequestId=original.requestId,
            frozenPayloadSha256=sha256(original.payloadJson), expectedCloudVersion=expectedVersion,
            purpose=decision.purpose, costClass=decision.costClass, tractorId=decision.tractorId,
            tractorSharePaise=decision.tractorSharePaise, paidNowPaise=decision.paidNowPaise,
            paymentMethod=decision.paymentMethod, paymentDate=decision.paymentDate, reason=reviewedReason
        )
        FarmRepository(database).convertLegacyExpense(com.farmeraccounts.domain.model.MutationContext(recoveryGroup),command) { current ->
                val conflict = requireNotNull(database.conflictDao().get(conflictId)) { "Review item no longer exists" }
                require(!conflict.resolved && conflict.entityType == "LEGACY_PROTOCOL" && conflict.ownerId == ownerId &&
                    conflict == initialConflict && conflict.entityId == original.requestId) { "This request is not awaiting this owner's review" }
                val attempt = requireNotNull(database.uploadAttemptDao().getAll().firstOrNull { it.requestId == conflict.entityId }) {
                    "Frozen request is unavailable"
                }
                require(LegacyProtocolReplacementPolicy.isDefinitivelyRejected(conflict,attempt,ownerId)) {
                    "Only the exact confirmed protocol rejection can be converted"
                }
                require(sha256(attempt.payloadJson) == command.frozenPayloadSha256) { "Frozen request changed; inspect it again" }
                val params = json.parseToJsonElement(attempt.payloadJson).jsonObject
                val payload = params.getValue("p_payload").jsonObject
                require(params.getValue("p_request_id").jsonPrimitive.content == command.originalRequestId &&
                    params.getValue("p_entity_type").jsonPrimitive.content == "EXPENSE" &&
                    params.getValue("p_entity_id").jsonPrimitive.content == command.expenseId &&
                    payload.getValue("id").jsonPrimitive.content == command.expenseId &&
                    payload.getValue("owner_id").jsonPrimitive.content == ownerId &&
                    params["p_expected_version"]?.jsonPrimitive?.longOrNull == command.expectedCloudVersion) {
                    "Frozen expense identity does not match this review"
                }
                require(database.syncCheckpointDao().get("__ledger_owner__")?.state == ownerId) { "Sign in with this ledger's owner" }
                val checkpoint = requireNotNull(database.syncCheckpointDao().get(ownerId)) { "Complete cloud review before converting this expense" }
                require(checkpoint.completedAt > 0 && checkpoint.cursor >= checkpoint.highWatermark) {
                    "Complete cloud review before converting this expense"
                }
                require(database.syncVersionDao().get("EXPENSE",command.expenseId) == command.expectedCloudVersion) {
                    "Cloud expense changed; review it again"
                }
                val otherConflicts = database.conflictDao().getAll().filter {
                    !it.resolved && it.ownerId == ownerId && it.entityType == "EXPENSE" && it.entityId == command.expenseId && it.id != conflictId
                }
                require(otherConflicts.isEmpty()) { "Review the current cloud expense conflict first" }
                val originalSequences = Json.decodeFromString<List<Long>>(attempt.sequenceIdsJson).toSet()
                val unconfirmed = database.outboxDao().getUnconfirmed()
                val oldRows = unconfirmed.filter { it.sequenceId in originalSequences }
                require(originalSequences.isNotEmpty() && oldRows.size == originalSequences.size && oldRows.all {
                    it.entityType.equals("EXPENSE",true) && it.entityId == command.expenseId && it.syncStatus == "FAILED"
                }) { "The frozen expense no longer matches pending local changes" }
                require(unconfirmed.none { it.entityType.equals("EXPENSE",true) && it.entityId == command.expenseId && it.sequenceId !in originalSequences }) {
                    "Newer expense edits need separate review"
                }
                require(database.uploadAttemptDao().getAll().none { other -> other.requestId != attempt.requestId &&
                    runCatching { Json.decodeFromString<List<Long>>(other.sequenceIdsJson).any { it in originalSequences } }.getOrDefault(true)
                }) { "Another upload for this expense is still uncertain" }
                val currentPayload = json.encodeToJsonElement(current.toDto(ownerId)).jsonObject
                require(currentPayload == payload) { "Phone expense changed after the frozen request; inspect it again" }
                require(authenticatedOwnerMatches(ownerId)) { "Sign in with this ledger's owner" }
            }
            recoveryGroup
        }
    }

    private suspend fun authenticatedOwnerMatches(ownerId: String): Boolean =
        authorized?.invoke(ownerId) ?: (supabaseClient?.auth?.currentUserOrNull()?.id == ownerId)

    /** Resolve only previously frozen requests before restoring cloud history.
     * Never constructs or submits a new mutation. Even a retained FAILED envelope may
     * have received a malformed/lost response after commit; retry the identical bytes.
     */
    suspend fun replayFrozenOnly(ownerId: String): OutboxSyncResult = withContext(Dispatchers.IO) {
        var confirmed = 0
        for (attempt in database.uploadAttemptDao().getAll()) {
            val legacyConflict = database.conflictDao().get("$ownerId:LEGACY_PROTOCOL:${attempt.requestId}")
            if (legacyConflict?.resolved == false) {
                // KV001 is recorded only for a typed server rejection issued before
                // the v1 writer runs. That exact envelope is safe to hold while cloud
                // hydration gathers the current row for a user-reviewed replacement.
                if (LegacyProtocolReplacementPolicy.isDefinitivelyRejected(legacyConflict,attempt,ownerId)) continue
                return@withContext OutboxSyncResult(confirmed, 1, listOf("An earlier upload needs review"))
            }
            try {
                confirmAttempt(attempt, ownerId)
                confirmed++
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val failed = failAttempt(attempt, error)
                return@withContext failed.copy(processedCount = confirmed)
            }
        }
        OutboxSyncResult(confirmed, 0, emptyList())
    }

    suspend fun processPending(ownerId: String): OutboxSyncResult = withContext(Dispatchers.IO) {
        // The caller serializes complete sync runs. Recover claims left by cancellation/process death.
        database.withTransaction {
            outboxDao.recoverInProgress()
            val reviewedLegacySequences = legacyReplacementOriginalSequences()
            // FAILED alone does not prove that a request failed before commit.
            // Only failAttempt may discard an envelope after a definite server rejection.
            val protectedIds = database.uploadAttemptDao().getAll().flatMap {
                json.decodeFromString<List<Long>>(it.sequenceIdsJson)
            }.toSet()
            val queued = outboxDao.getUnconfirmed()
            for (failed in queued.filter { it.syncStatus == "FAILED" && it.sequenceId !in protectedIds && it.sequenceId !in reviewedLegacySequences &&
                it.lastError?.contains("foreign key constraint", ignoreCase = true) == true }) {
                val parents = when (failed.entityType.uppercase()) {
                    "WORK_ENTRY" -> workEntryDao.getByIdIncludeDeleted(failed.entityId)?.let { setOf(it.customerId, it.tractorId) }.orEmpty()
                    "PAYMENT" -> paymentDao.getByIdIncludeDeleted(failed.entityId)?.let { setOfNotNull(it.customerId, it.workEntryId) }.orEmpty()
                    else -> emptySet()
                }
                if (queued.any { it.entityId in parents && it.syncStatus == "PENDING" })
                    outboxDao.updateStatusAndError(failed.sequenceId, "PENDING", failed.retryCount, null)
            }
            for (failed in queued.filter { it.syncStatus == "FAILED" && it.sequenceId !in protectedIds && it.sequenceId !in reviewedLegacySequences &&
                it.entityType.equals("DELETED_LOG", ignoreCase = true) &&
                (it.lastError?.contains("Deletion is not confirmed", ignoreCase = true) == true ||
                    it.lastError?.contains("23503", ignoreCase = true) == true ||
                    it.lastError?.contains("foreign key constraint", ignoreCase = true) == true) }) {
                if (database.deletedLogDao().getById(failed.entityId) != null) {
                    outboxDao.updateStatusAndError(failed.sequenceId, "PENDING", failed.retryCount, null)
                }
            }
            // A v2 operation is immutable: a later edit is not permission to rewrite
            // or retry a rejected predecessor. Legacy rows keep the old repair path.
            val immutableSequences = database.immutableOperationDao().getAll().mapNotNull {
                runCatching { json.parseToJsonElement(it.payloadJson).jsonObject["outbox_sequence_id"]?.jsonPrimitive?.longOrNull }.getOrNull()
            }.toSet()
            for (failed in outboxDao.getFailed().filter { it.sequenceId !in immutableSequences && it.sequenceId !in protectedIds && it.sequenceId !in reviewedLegacySequences }) {
                if (outboxDao.getPending().any { it.entityType == failed.entityType && it.entityId == failed.entityId && it.sequenceId > failed.sequenceId }) {
                    outboxDao.updateStatusAndError(failed.sequenceId, "PENDING", 0, null)
                }
            }
        }
        var blockedCount = outboxDao.getFailedCount()
        val failureMessages = mutableListOf<String>()
        if (blockedCount > 0) failureMessages += "Unconfirmed mutations need repair"

        if (uploadOverride == null) {
            // Replay the exact persisted payload/request before capturing newer edits.
            for (attempt in database.uploadAttemptDao().getAll()) {
                if (database.conflictDao().get("$ownerId:LEGACY_PROTOCOL:${attempt.requestId}")?.resolved == false) continue
                try { confirmAttempt(attempt, ownerId) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) {
                    val failure = failAttempt(attempt, error)
                    if (failure.hasRetryableWork) return@withContext failure
                    blockedCount += failure.failedCount
                    failureMessages += failure.errors
                }
            }
        }
        // A successful frozen replay may have removed formerly failed rows.
        blockedCount = outboxDao.getFailedCount()
        if (blockedCount == 0) failureMessages.clear()
        val immutableSequences = database.immutableOperationDao().getAll().mapNotNull {
            runCatching { json.parseToJsonElement(it.payloadJson).jsonObject["outbox_sequence_id"]?.jsonPrimitive?.longOrNull }.getOrNull()
        }.toSet()
        val captured = outboxDao.getPendingBatch(MAX_MUTATIONS_PER_PASS).filter { it.sequenceId !in immutableSequences }
        val (deletedLogItems, otherItems) = captured.partition { it.entityType.equals("DELETED_LOG", ignoreCase = true) }
        var processed = 0
        suspend fun processNonImmutableGroups(groups: Collection<List<OutboxEntity>>): OutboxSyncResult? {
            for (items in groups) {
                val latest = items.maxBy { it.sequenceId }
                val heldLegacySequences = legacyReplacementOriginalSequences()
                val failed = outboxDao.getFailed().filter { it.sequenceId !in heldLegacySequences }.map { it.entityId }.toSet()
                val unconfirmedSoftDeletes = if (latest.entityType.equals("DELETED_LOG", ignoreCase = true)) {
                    val log = database.deletedLogDao().getById(latest.entityId)
                    log != null && outboxDao.getUnconfirmed().any {
                        it.entityType.equals(log.entityType, ignoreCase = true) && it.entityId == log.entityId && it.operationType == "SOFT_DELETE"
                    }
                } else false
                if (unconfirmedSoftDeletes || latest.entityId in failed || dependencyIds(latest).any { it in failed }) {
                    blockedCount += items.size
                    continue
                }
                database.withTransaction {
                    items.forEach { outboxDao.updateStatus(it.sequenceId, "IN_PROGRESS", it.retryCount) }
                }
                try {
                    if (uploadOverride != null) uploadOverride.invoke(latest, ownerId)
                    else {
                        val attempt = freezeAttempt(latest, items, ownerId)
                        database.uploadAttemptDao().insert(attempt)
                        confirmAttempt(attempt, ownerId)
                    }
                    // Only the captured IDs are acknowledged. Edits created during the request stay pending.
                    database.withTransaction { outboxDao.acknowledge(items.map { it.sequenceId }) }
                    processed += items.size
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    val retryable = isRetryable(error)
                    // RestException.message includes request headers; never persist it (authentication data).
                    val detail = if (error is RestException) error.error else error.message
                    val message = (detail ?: "Unknown sync error").take(500)
                    var hitRetryCap = false
                    database.withTransaction {
                        if (isConclusiveRejection(error)) {
                            val ids=items.map { it.sequenceId }.toSet()
                            for (attempt in database.uploadAttemptDao().getAll()) {
                                if (json.decodeFromString<List<Long>>(attempt.sequenceIdsJson).any { it in ids }) database.uploadAttemptDao().delete(attempt.requestId)
                            }
                        }
                        items.forEach {
                            val nextRetry = (it.retryCount.toLong() + 1).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                            val exhausted = nextRetry >= MAX_RETRY_COUNT
                            if (exhausted) hitRetryCap = true
                            outboxDao.updateStatusAndError(
                                it.sequenceId, if (retryable && !exhausted) "PENDING" else "FAILED",
                                nextRetry, message
                            )
                        }
                    }
                    if (!retryable || hitRetryCap) {
                        blockedCount += items.size
                        failureMessages += "${latest.entityType} needs review"
                        continue
                    }
                    return OutboxSyncResult(
                        processed, items.size,
                        listOf("Entity ${latest.entityType}:${latest.entityId} failed: $message"),
                        retryable && (error !is RestException || error.statusCode != 401)
                    )
                }
            }
            return null
        }
        processNonImmutableGroups(otherItems.groupBy { it.entityType.uppercase() to it.entityId }.values)?.let { return@withContext it }
        val immutableResult = processImmutableOperations(ownerId)
        if (immutableResult.hasRetryableWork && immutableResult.errors.isNotEmpty()) {
            return@withContext immutableResult.copy(processedCount = processed + immutableResult.processedCount)
        }
        processNonImmutableGroups(deletedLogItems.groupBy { it.entityType.uppercase() to it.entityId }.values)?.let {
            return@withContext it.copy(processedCount = it.processedCount + immutableResult.processedCount)
        }
        val finalBlockedCount = maxOf(outboxDao.getFailedCount(),immutableResult.failedCount)
        val finalErrors = if (finalBlockedCount == 0) emptyList() else (failureMessages + immutableResult.errors).distinct()
        OutboxSyncResult(processed + immutableResult.processedCount, finalBlockedCount,
            finalErrors, immutableResult.hasRetryableWork ||
                (finalBlockedCount == 0 && outboxDao.getPendingCount() > 0))
    }

    /** Freeze complete operation groups; do not collapse repeated edits into the latest row. */
    private suspend fun processImmutableOperations(ownerId: String): OutboxSyncResult {
        val operations = database.immutableOperationDao().getAll()
        val byId = operations.associateBy { it.id }
        fun sequence(op: com.farmeraccounts.data.local.db.entity.ImmutableOperationEntity): Long =
            json.parseToJsonElement(op.payloadJson).jsonObject.getValue("outbox_sequence_id").jsonPrimitive.long
        var processed = 0
        var blocked = 0
        val errors = mutableListOf<String>()
        val candidateGroups = operations.groupBy { it.groupId }.values
        var passes = 0
        for (group in candidateGroups) {
            val outstanding = outboxDao.getUnconfirmed().associateBy { it.sequenceId }
            val pending = group.filter { sequence(it) in outstanding }
            if (pending.isEmpty()) continue
            if (++passes > 100) break
            // A group must be wholly pending. Partial confirmation would violate its boundary.
            if (pending.size != group.size || pending.any { outstanding.getValue(sequence(it)).syncStatus != "PENDING" }) {
                blocked += pending.size; continue
            }
            val ids = group.map { it.entityId }.toSet()
            val conflicts = database.conflictDao().getAll().filter { !it.resolved }.map { it.entityId }.toSet()
            val predecessorPending = group.any { op -> op.predecessorId?.let(byId::get)?.let { sequence(it) in outstanding && it.groupId != op.groupId } == true }
            val parentPending = group.any { op ->
                val row = outstanding.getValue(sequence(op))
                dependencyIds(row).any { parent -> parent !in ids && outstanding.values.any { it.entityId == parent } }
            }
            if (predecessorPending || parentPending || group.any { it.entityId in conflicts }) {
                blocked += group.size; continue
            }
            if (uploadOverride != null) {
                try {
                    for (op in group) uploadOverride.invoke(outstanding.getValue(sequence(op)),ownerId)
                    database.withTransaction { outboxDao.acknowledge(group.map(::sequence)) }
                    processed += group.size
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { return OutboxSyncResult(processed,group.size,listOf("Upload interrupted"),true) }
                continue
            }
            val attempt = try {
                freezeBatch(group, ownerId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val message = (error.message ?: "Failed to prepare mutation group").take(500)
                database.withTransaction {
                    group.forEach { op ->
                        val seq = sequence(op)
                        val row = outstanding.getValue(seq)
                        outboxDao.updateStatusAndError(
                            seq, "FAILED",
                            (row.retryCount.toLong() + 1).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), message
                        )
                    }
                }
                blocked += group.size
                errors += message
                continue
            }
            database.withTransaction {
                database.uploadAttemptDao().insert(attempt)
                group.forEach { outboxDao.updateStatus(sequence(it), "IN_PROGRESS", outstanding.getValue(sequence(it)).retryCount) }
            }
            try {
                confirmAttempt(attempt, ownerId)
                processed += group.size
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                val result = failAttempt(attempt,error)
                blocked += group.size; errors += result.errors
                if (isRetryable(error)) return OutboxSyncResult(processed,blocked,errors,result.hasRetryableWork)
            }
        }
        return OutboxSyncResult(processed,blocked,errors,
            blocked == 0 && outboxDao.getPendingCount() > 0)
    }

    private suspend fun freezeBatch(group: List<com.farmeraccounts.data.local.db.entity.ImmutableOperationEntity>, ownerId: String): UploadAttemptEntity {
        require(group.size <= 256) { "Mutation group is too large" }
        val requestId = UUID.randomUUID().toString()
        val sequenceIds = mutableListOf<Long>()
        val changes = buildJsonArray {
            for (op in group) {
                val captured = json.parseToJsonElement(op.payloadJson).jsonObject
                sequenceIds += captured.getValue("outbox_sequence_id").jsonPrimitive.long
                val record = JsonObject(captured.getValue("record").jsonObject + ("owner_id" to JsonPrimitive(ownerId)))
                val expected = database.syncVersionDao().get(op.entityType, op.entityId)
                add(buildJsonObject {
                    put("entity_type",op.entityType); put("entity_id",op.entityId); put("event_id",op.id)
                    put("operation",op.operation); put("expected_version",expected?.let(::JsonPrimitive) ?: JsonNull)
                    put("reason",op.reason?.let(::JsonPrimitive) ?: JsonNull); put("payload",record)
                    captured["deletion_log_id"]?.let { put("deletion_log_id",it) }
                })
            }
        }
        val params = buildJsonObject {
            put("p_request_id",requestId)
            put("p_envelope",buildJsonObject { put("protocol_version",2); put("changes",changes) })
        }
        require(params.toString().toByteArray(Charsets.UTF_8).size <= 1048576) { "Mutation group is too large" }
        return UploadAttemptEntity(requestId,"LEDGER_BATCH",group.first().groupId,params.toString(),null,0L,json.encodeToString(sequenceIds))
    }

    private suspend fun dependencyIds(item: OutboxEntity): Set<String> = when (item.entityType.uppercase()) {
        "WORK_ENTRY" -> workEntryDao.getByIdIncludeDeleted(item.entityId)?.let { setOf(it.customerId, it.tractorId) }.orEmpty()
        "PAYMENT" -> paymentDao.getByIdIncludeDeleted(item.entityId)?.let { setOfNotNull(it.customerId, it.workEntryId) }.orEmpty()
        "EXPENSE" -> buildSet {
            expenseDao.getByIdIncludeDeleted(item.entityId)?.tractorId?.let(::add)
            for (alloc in database.farmDao().allocations(item.entityId)) {
                alloc.tractorId?.let(::add)
                alloc.fieldId?.let(::add)
                alloc.seasonId?.let(::add)
            }
        }
        "CROP_SEASON" -> database.farmDao().season(item.entityId)?.fieldId?.let(::setOf).orEmpty()
        "EXPENSE_DETAILS" -> setOf(item.entityId)
        "EXPENSE_ALLOCATION" -> database.farmDao().allAllocations().firstOrNull { it.id == item.entityId }
            ?.let { setOfNotNull(it.expenseId, it.tractorId, it.fieldId, it.seasonId) }.orEmpty()
        "EXPENSE_EVENT" -> database.farmDao().event(item.entityId)
            ?.let { setOfNotNull(it.expenseId, it.referencedEventId) }.orEmpty()
        "EXPENSE_PAYMENT_ALLOCATION" -> database.farmDao().allPaymentAllocations().firstOrNull { it.id == item.entityId }
            ?.let { setOf(it.eventId, it.allocationId) }.orEmpty()
        else -> emptySet()
    }

    private fun isConclusiveRejection(error: Exception): Boolean = error is RestException &&
        error.statusCode in setOf(400,403,404,409,422)

    private fun legacyRecoveryGroup(conflictId: String): String =
        UUID.nameUUIDFromBytes("khatavahi:legacy-v2-recovery:$conflictId".toByteArray(Charsets.UTF_8)).toString()

    private fun operationSequence(operation: com.farmeraccounts.data.local.db.entity.ImmutableOperationEntity): Long? = runCatching {
        json.parseToJsonElement(operation.payloadJson).jsonObject.getValue("outbox_sequence_id").jsonPrimitive.long
    }.getOrNull()

    private suspend fun legacyReplacementOriginalSequences(): Set<Long> {
        val operations = database.immutableOperationDao().getAll()
        val result = mutableSetOf<Long>()
        for (conflict in database.conflictDao().getAll().filter { !it.resolved && it.entityType == "LEGACY_PROTOCOL" }) {
            val attempt = database.uploadAttemptDao().getAll().firstOrNull { it.requestId == conflict.entityId } ?: continue
            if (!LegacyProtocolReplacementPolicy.isDefinitivelyRejected(conflict,attempt,conflict.ownerId)) continue
            if (operations.any { it.groupId == legacyRecoveryGroup(conflict.id) }) {
                result += Json.decodeFromString<List<Long>>(attempt.sequenceIdsJson)
            }
        }
        return result
    }

    private fun sha256(value: String): String = java.security.MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun isRetryable(error: Exception): Boolean = when (error) {
        is RestException -> error.statusCode == 401 || error.statusCode == 408 || error.statusCode == 429 || error.statusCode >= 500
        is IllegalStateException, is IllegalArgumentException -> false
        else -> true
    }

    private val json = Json { encodeDefaults = true }

    @Serializable
    private data class MutationReceipt(val request_id: String, val version: Long)

    private suspend fun freezeAttempt(item: OutboxEntity, items: List<OutboxEntity>, ownerId: String): UploadAttemptEntity {
        val type = item.entityType.uppercase()
        val payload = when (type) {
            "CUSTOMER" -> json.encodeToJsonElement(customerDao.getByIdIncludeDeleted(item.entityId)?.toDto(ownerId) ?: error("Customer missing"))
            "TRACTOR" -> json.encodeToJsonElement(tractorDao.getByIdIncludeDeleted(item.entityId)?.toDto(ownerId) ?: error("Tractor missing"))
            "WORK_ENTRY" -> json.encodeToJsonElement(workEntryDao.getByIdIncludeDeleted(item.entityId)?.toDto(ownerId) ?: error("Work missing"))
            "PAYMENT" -> json.encodeToJsonElement(paymentDao.getByIdIncludeDeleted(item.entityId)?.toDto(ownerId) ?: error("Payment missing"))
            "EXPENSE" -> json.encodeToJsonElement(expenseDao.getByIdIncludeDeleted(item.entityId)?.toDto(ownerId) ?: error("Expense missing"))
            "AUDIT_LOG" -> json.encodeToJsonElement(auditDao.getById(item.entityId)?.toDto(ownerId) ?: error("Audit missing"))
            "DELETED_LOG" -> {
                val log = database.deletedLogDao().getById(item.entityId) ?: error("Deleted history missing")
                buildJsonObject {
                    put("id",log.id); put("owner_id",ownerId); put("entity_type",log.entityType)
                    put("entity_id",log.entityId); put("snapshot_json",log.snapshotJson)
                    put("reason",log.reason); put("timestamp",TimestampIsoConverter.toIsoString(log.timestamp))
                }
            }
            else -> error("Unsupported mutation type")
        }.jsonObject
        val requestId = UUID.randomUUID().toString()
        val expected = database.syncVersionDao().get(type,item.entityId)
        val log = if (payload["is_deleted"]?.jsonPrimitive?.booleanOrNull == true)
            database.deletedLogDao().getLatestForEntity(type,item.entityId) else null
        val params = buildJsonObject {
            put("p_request_id",requestId); put("p_entity_type",type); put("p_entity_id",item.entityId)
            put("p_expected_version", expected?.let(::JsonPrimitive) ?: JsonNull)
            put("p_payload",payload)
            put("p_deletion_log_id",log?.id?.let(::JsonPrimitive) ?: JsonNull)
            put("p_deletion_reason",log?.reason?.let(::JsonPrimitive) ?: JsonNull)
            put("p_deletion_snapshot",log?.snapshotJson?.let(::JsonPrimitive) ?: JsonNull)
        }
        return UploadAttemptEntity(requestId,type,item.entityId,params.toString(),expected,
            payload["version"]?.jsonPrimitive?.longOrNull ?: 1L,json.encodeToString(items.map { it.sequenceId }))
    }

    private suspend fun confirmAttempt(attempt: UploadAttemptEntity, ownerId: String) {
        val params = json.parseToJsonElement(attempt.payloadJson).jsonObject
        if (params.containsKey("p_envelope")) {
            confirmBatch(attempt,params,ownerId)
            return
        }
        check(params.getValue("p_payload").jsonObject["owner_id"]?.jsonPrimitive?.content == ownerId) {
            "This offline ledger belongs to a different owner"
        }
        check(authorized?.invoke(ownerId) != false) { "Cloud authorization is disabled" }
        val data = receiptOverride?.invoke(params)
            ?: requireNotNull(supabaseClient).postgrest.rpc("apply_ledger_mutation",params).data
        val receipt = json.decodeFromString<MutationReceipt>(data)
        check(receipt.request_id == attempt.requestId) { "Server confirmation mismatch" }
        database.withTransaction {
            database.syncVersionDao().set(SyncVersionEntity(attempt.entityType,attempt.entityId,receipt.version))
            outboxDao.acknowledge(json.decodeFromString<List<Long>>(attempt.sequenceIdsJson))
            database.uploadAttemptDao().delete(attempt.requestId)
        }
    }

    private suspend fun confirmBatch(attempt: UploadAttemptEntity, params: JsonObject, ownerId: String) {
        val submitted = params.getValue("p_envelope").jsonObject.getValue("changes").jsonArray.map { it.jsonObject }
        check(submitted.all { it.getValue("payload").jsonObject["owner_id"]?.jsonPrimitive?.content == ownerId }) { "Offline ledger owner mismatch" }
        check(authorized?.invoke(ownerId) != false) { "Cloud authorization is disabled" }
        val data = receiptOverride?.invoke(params)
            ?: requireNotNull(supabaseClient).postgrest.rpc("apply_ledger_batch_v2",params).data
        val receipt = json.parseToJsonElement(data).jsonObject
        check(receipt["request_id"]?.jsonPrimitive?.content == attempt.requestId && receipt["protocol_version"]?.jsonPrimitive?.intOrNull == 2) { "Server confirmation mismatch" }
        val confirmed = receipt.getValue("changes").jsonArray.map { it.jsonObject }
        check(confirmed.size == submitted.size && confirmed.map { it["event_id"] }.toSet().size == confirmed.size) { "Incomplete group confirmation" }
        for (change in submitted) {
            val row = confirmed.single { it["event_id"] == change["event_id"] }
            check(row["entity_type"] == change["entity_type"] && row["entity_id"] == change["entity_id"] && (row["version"]?.jsonPrimitive?.longOrNull ?: 0L) > 0L) { "Mismatched group confirmation" }
        }
        LedgerMaintenance.mutex.withLock {
            database.withTransaction {
                for (row in confirmed) {
                    val type = row.getValue("entity_type").jsonPrimitive.content
                    val id = row.getValue("entity_id").jsonPrimitive.content
                    val version = row.getValue("version").jsonPrimitive.long
                    database.syncVersionDao().set(SyncVersionEntity(type,id,maxOf(version,database.syncVersionDao().get(type,id) ?: 0L)))
                }
                outboxDao.acknowledge(json.decodeFromString<List<Long>>(attempt.sequenceIdsJson))
                database.uploadAttemptDao().delete(attempt.requestId)
                completeLegacyReplacement(attempt)
            }
        }
    }

    /** Retire the old v1 envelope only in the same local transaction as a confirmed v2 receipt. */
    private suspend fun completeLegacyReplacement(confirmedAttempt: UploadAttemptEntity) {
        val conflict = database.conflictDao().getAll().firstOrNull {
            !it.resolved && it.entityType == "LEGACY_PROTOCOL" && legacyRecoveryGroup(it.id) == confirmedAttempt.entityId
        } ?: return
        val ownerId = conflict.ownerId
        val original = requireNotNull(database.uploadAttemptDao().getAll().firstOrNull { it.requestId == conflict.entityId }) { "Original v1 request evidence is missing" }
        require(LegacyProtocolReplacementPolicy.isDefinitivelyRejected(conflict,original,ownerId))
        val oldSequences = Json.decodeFromString<List<Long>>(original.sequenceIdsJson)
        require(oldSequences.none { it in Json.decodeFromString<List<Long>>(confirmedAttempt.sequenceIdsJson) })
        outboxDao.acknowledge(oldSequences)
        database.uploadAttemptDao().delete(original.requestId)
        database.conflictDao().set(conflict.copy(resolved = true))
        val oldParams = Json.parseToJsonElement(original.payloadJson).jsonObject
        val oldPayload = oldParams.getValue("p_payload").jsonObject
        val changes = Json.parseToJsonElement(confirmedAttempt.payloadJson).jsonObject
            .getValue("p_envelope").jsonObject.getValue("changes").jsonArray
        val audit = AuditLogEntity(
            UUID.randomUUID().toString(),oldParams.getValue("p_entity_type").jsonPrimitive.content,
            oldParams.getValue("p_entity_id").jsonPrimitive.content,"LEGACY_PROTOCOL_REPLACED_V2",
            buildJsonObject {
                put("old_request_id",original.requestId); put("new_request_id",confirmedAttempt.requestId)
                put("old_sequences",JsonArray(oldSequences.map(::JsonPrimitive)))
                put("reason",changes.firstOrNull()?.jsonObject?.get("reason")?.jsonPrimitive?.content ?: "Reviewed conversion")
                put("old_payload_sha256",sha256(original.payloadJson))
                put("new_event_ids",JsonArray(changes.mapNotNull { it.jsonObject["event_id"]?.jsonPrimitive?.content?.let(::JsonPrimitive) }))
                put("owner_id",ownerId); put("record_id",oldPayload.getValue("id").jsonPrimitive.content)
            }.toString(),System.currentTimeMillis()
        )
        database.recordAudit(audit)
    }

    private suspend fun failAttempt(attempt: UploadAttemptEntity, error: Exception): OutboxSyncResult {
        val legacyRejection = error is PostgrestRestException && error.code == "KV001" &&
            error.error == "PROTOCOL_UPGRADE_REQUIRED" && attempt.entityType in LEGACY_BUSINESS_TYPES
        val retryable = !legacyRejection && isRetryable(error)
        val message = if (legacyRejection) "An earlier upload needs review" else if (error is RestException) error.error.take(500) else "Backup needs review"
        database.withTransaction {
            if (legacyRejection) {
                val params = Json.parseToJsonElement(attempt.payloadJson).jsonObject
                val payload = params.getValue("p_payload").jsonObject
                val owner = payload.getValue("owner_id").jsonPrimitive.content
                require(params.getValue("p_request_id").jsonPrimitive.content == attempt.requestId &&
                    params.getValue("p_entity_type").jsonPrimitive.content == attempt.entityType &&
                    params.getValue("p_entity_id").jsonPrimitive.content == attempt.entityId &&
                    payload.getValue("id").jsonPrimitive.content == attempt.entityId) { "Frozen request identity mismatch" }
                database.conflictDao().set(ConflictEntity("$owner:LEGACY_PROTOCOL:${attempt.requestId}",owner,
                    "LEGACY_PROTOCOL",attempt.requestId,attempt.payloadJson,"null",0L,"PROTOCOL_UPGRADE_REQUIRED",false))
            } else if (isConclusiveRejection(error)) database.uploadAttemptDao().delete(attempt.requestId)
            val outboxBySeq = outboxDao.getUnconfirmed().associateBy { it.sequenceId }
            var anyPending = false
            for (id in json.decodeFromString<List<Long>>(attempt.sequenceIdsJson)) {
                val nextRetry = ((outboxBySeq[id]?.retryCount ?: 0).toLong() + 1).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                val canRetry = retryable && nextRetry < MAX_RETRY_COUNT
                if (canRetry) anyPending = true
                outboxDao.updateStatusAndError(id, if (canRetry) "PENDING" else "FAILED", nextRetry, message)
            }
            anyPending
        }.let { anyPending ->
            return OutboxSyncResult(0,1,listOf(message),anyPending && (error !is RestException || error.statusCode != 401))
        }
    }

    companion object {
        internal const val MAX_MUTATIONS_PER_PASS = 200
        internal const val MAX_RETRY_COUNT = 10
        private val LEGACY_BUSINESS_TYPES = setOf("CUSTOMER", "TRACTOR", "WORK_ENTRY", "PAYMENT", "EXPENSE")
    }
}
