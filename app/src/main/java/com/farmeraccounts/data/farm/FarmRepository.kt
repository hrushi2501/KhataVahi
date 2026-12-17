package com.farmeraccounts.data.farm

import androidx.room.withTransaction
import com.farmeraccounts.data.local.db.AppDatabase
import com.farmeraccounts.data.local.db.entity.AuditLogEntity
import com.farmeraccounts.data.local.db.entity.ExpenseEntity
import com.farmeraccounts.data.local.db.entity.OutboxEntity
import com.farmeraccounts.data.remote.dto.toDto
import com.farmeraccounts.data.repository.LocalActionRunner
import com.farmeraccounts.data.repository.deletionSnapshot
import com.farmeraccounts.data.repository.enqueueLedgerMutation
import com.farmeraccounts.data.repository.recordAudit
import com.farmeraccounts.data.repository.recordDeletion
import com.farmeraccounts.domain.farm.*
import com.farmeraccounts.domain.model.MutationContext
import com.farmeraccounts.domain.model.PaymentMethod
import com.farmeraccounts.domain.validation.EntryValidation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.serialization.json.*
import java.util.UUID

data class FarmBillSnapshot(val bill: BillSummary, val farmCostPaise: Long, val farmPaidPaise: Long, val paidByAllocation: Map<String, Long>)

/** One bill is the concurrency boundary; all commands also have a durable local action identity. */
class FarmRepository(private val database: AppDatabase) {
    private val dao = database.farmDao()
    private val runner = LocalActionRunner(database)
    private val format = Json { encodeDefaults = true }

    fun observeFields(): Flow<List<FarmFieldEntity>> = dao.observeFields()
    fun observeSeasons(): Flow<List<CropSeasonEntity>> = dao.observeSeasons()
    fun observeBills(): Flow<List<BillSummary>> = combine(
        database.expenseDao().getAllActiveFlow(), dao.observeDetails(), dao.observeEvents(), dao.observeAllocations()
    ) { expenses, _, _, _ ->
        database.withTransaction {
            val restoring = isHydrationRestoring()
            expenses.mapNotNull { expense ->
                if (restoring && !isBillReadyForUi(expense.id)) null
                else summary(expense.id)
            }
        }
    }

    /** Cost, cash attribution and the bill are read from one committed Room snapshot. */
    fun observeFarmSnapshots(): Flow<List<FarmBillSnapshot>> = combine(
        database.expenseDao().getAllActiveFlow(), dao.observeDetails(), dao.observeEvents(),
        dao.observeAllocations(), dao.observePaymentAllocations()
    ) { _, _, _, _, _ ->
        database.withTransaction {
            val restoring = isHydrationRestoring()
            dao.activeExpenseIds().mapNotNull { id ->
                if (restoring && !isBillReadyForUi(id)) return@mapNotNull null
                val bill = summary(id)
                val farmIds = bill.allocations.filter { it.purpose == ExpensePurpose.OWN_FARM.name }.map { it.id }.toSet()
                val cost = bill.allocations.filter { it.id in farmIds }.fold(0L) { sum, line -> Math.addExact(sum,line.amountPaise) }
                val activeIds = bill.allocations.map { it.id }.toSet()
                val paidByAllocation = mutableMapOf<String, Long>()
                for (line in dao.paymentAllocations(id).filter { !it.isDeleted && it.allocationId in activeIds }) {
                    paidByAllocation[line.allocationId] = Math.addExact(paidByAllocation[line.allocationId] ?: 0L, line.amountPaise)
                }
                for (allocation in bill.allocations) {
                    check((paidByAllocation[allocation.id] ?: 0L) in 0..allocation.amountPaise) {
                        "Paid allocation is outside its cost; review this bill"
                    }
                }
                val paid = farmIds.fold(0L) { sum, id -> Math.addExact(sum, paidByAllocation[id] ?: 0L) }
                check(paid in 0..cost) { "Farm paid allocation is outside its cost; review this bill" }
                FarmBillSnapshot(bill,cost,paid,paidByAllocation.toMap())
            }
        }
    }

    suspend fun getBill(id: String): BillSummary = database.withTransaction { summary(id) }

    suspend fun createBill(context: MutationContext, command: CreateBillCommand): BillSummary {
        val identity = buildJsonObject {
            put("command", "CREATE_BILL"); put("id", command.id); put("category", command.category.name)
            put("amount", command.amountPaise); put("date", command.date); put("paid", command.paidNowPaise)
            put("method", command.paymentMethod?.name); put("cost_class", command.costClass.name)
            put("supplier", command.supplier); put("bill_reference", command.billReference); put("notes", command.notes)
            put("allocations", format.encodeToJsonElement(command.allocations))
        }
        return result(runner.execute(context, identity) {
            require(command.amountPaise > 0 && command.paidNowPaise in 0..command.amountPaise) { "Invalid bill or initial payment" }
            EntryValidation.date(command.date)
            EntryValidation.notes(command.notes)
            EntryValidation.text(command.supplier, "Supplier", EntryValidation.SHORT_TEXT_LIMIT)
            EntryValidation.text(command.billReference, "Bill reference", EntryValidation.SHORT_TEXT_LIMIT)
            validateAllocations(command.allocations, command.amountPaise)
            val now = System.currentTimeMillis()
            val tractor = command.allocations.singleOrNull()?.takeIf { it.purpose == ExpensePurpose.TRACTOR_BUSINESS.name }?.tractorId
            database.expenseDao().insert(ExpenseEntity(command.id, tractor, command.category.name, command.amountPaise, command.date, command.notes, now, now))
            database.enqueueLedgerMutation(OutboxEntity(entityType = "EXPENSE", entityId = command.id, operationType = "INSERT", createdAt = now), context.actionId)
            val details = ExpenseDetailsEntity(command.id, command.costClass.name, command.supplier, command.billReference, createdAt = now)
            dao.insertDetails(details); enqueue("EXPENSE_DETAILS", details.id, details, context, now)
            for (allocation in command.allocations) {
                val row = allocation.entity(command.id, now)
                dao.insertAllocation(row); enqueue("EXPENSE_ALLOCATION", row.id, row, context, now)
            }
            if (command.paidNowPaise > 0) {
                val event = ExpenseEventEntity(eventId(context, "initial-payment"), command.id, "PAYMENT", command.paidNowPaise, command.date, command.paymentMethod?.name, createdAt = now)
                insertEvent(event, context)
                writeAllocations(event, PaymentApportionment.cumulative(command.allocations.associate { it.id to it.amountPaise }, command.paidNowPaise), context)
            }
            audit(command.id, "INSERT", "Created bill with explicit allocation and settlement", now)
            format.encodeToJsonElement(summary(command.id))
        })
    }

    /**
     * Enriches a legacy expense in place after a definitive v1 rejection. The caller's
     * frozen-request/owner/version checks run inside this same Room action transaction.
     * No payment amount or farm purpose is inferred from the old expense row.
     */
    suspend fun convertLegacyExpense(
        context: MutationContext,
        command: LegacyExpenseConversionCommand,
        validateOriginal: suspend (ExpenseEntity) -> Unit
    ): BillSummary {
        val identity = buildJsonObject {
            put("command", "REVIEWED_LEGACY_EXPENSE_CONVERSION")
            put("expense_id", command.expenseId); put("owner_id", command.ownerId)
            put("original_request_id", command.originalRequestId); put("frozen_payload_sha256", command.frozenPayloadSha256)
            put("expected_cloud_version", command.expectedCloudVersion?.let(::JsonPrimitive) ?: JsonNull)
            put("purpose", command.purpose.name); put("cost_class", command.costClass.name)
            put("tractor_id", command.tractorId?.let(::JsonPrimitive) ?: JsonNull)
            put("tractor_share_paise", command.tractorSharePaise); put("paid_now_paise", command.paidNowPaise)
            put("payment_method", command.paymentMethod?.name?.let(::JsonPrimitive) ?: JsonNull)
            put("payment_date", command.paymentDate?.let(::JsonPrimitive) ?: JsonNull)
            put("reason", command.reason)
        }
        return result(runner.execute(context, identity) {
            require(command.expenseId.isNotBlank() && command.ownerId.isNotBlank()) { "Legacy expense identity is invalid" }
            require(runCatching { UUID.fromString(command.originalRequestId) }.isSuccess) { "Legacy request identity is invalid" }
            require(command.frozenPayloadSha256.matches(Regex("[0-9a-f]{64}"))) { "Frozen request fingerprint is invalid" }
            require(command.expectedCloudVersion == null || command.expectedCloudVersion > 0L) { "Cloud expense revision is invalid" }
            val reviewedReason = EntryValidation.reason(command.reason)
            val original = requireNotNull(database.expenseDao().getByIdIncludeDeleted(command.expenseId)) { "Legacy expense is unavailable" }
            require(!original.isDeleted && original.amountPaise > 0L) { "Deleted or zero-value expenses cannot be converted" }
            validateOriginal(original)
            require(dao.details(command.expenseId) == null && dao.allocations(command.expenseId).isEmpty() &&
                dao.events(command.expenseId).isEmpty() && dao.paymentAllocations(command.expenseId).isEmpty()) {
                "This expense already has farm accounting records; review the complete bill instead"
            }
            require(command.paidNowPaise in 0L..original.amountPaise) { "Paid amount must be between zero and the expense amount" }
            if (command.paidNowPaise > 0L) {
                require(command.paymentMethod != null) { "Choose how the payment was made" }
                require(command.paymentDate != null) { "Choose when the payment was made" }
                EntryValidation.date(command.paymentDate)
            } else require(command.paymentDate == null) { "A payment date requires a payment amount" }
            val tractorShare = when (command.purpose) {
                LegacyExpensePurpose.OWN_FARM -> {
                    require(command.tractorSharePaise == 0L && command.tractorId == null) { "Farm-only expense cannot have a tractor share" }
                    0L
                }
                LegacyExpensePurpose.TRACTOR_BUSINESS -> {
                    require(command.tractorSharePaise == original.amountPaise) { "Tractor-purpose amount must match the full expense" }
                    original.amountPaise
                }
                LegacyExpensePurpose.SHARED -> {
                    require(command.tractorSharePaise in 1L until original.amountPaise) { "Shared expense needs a tractor share and a farm remainder" }
                    command.tractorSharePaise
                }
            }
            require((tractorShare == 0L) == (command.tractorId == null)) { "Select a tractor for the tractor share" }
            EntryValidation.date(original.expenseDate)
            EntryValidation.notes(original.notes)

            val allocations = buildList {
                if (tractorShare > 0L) add(BillAllocation(
                    LegacyFarmIds.forRole(command.expenseId, "reviewed-legacy-tractor"),
                    ExpensePurpose.TRACTOR_BUSINESS.name, tractorShare, tractorId = command.tractorId
                ))
                if (original.amountPaise > tractorShare) add(BillAllocation(
                    LegacyFarmIds.forRole(command.expenseId, "reviewed-legacy-farm"),
                    ExpensePurpose.OWN_FARM.name, Math.subtractExact(original.amountPaise, tractorShare)
                ))
            }
            validateAllocations(allocations, original.amountPaise)

            val now = System.currentTimeMillis()
            // The rejected v1 payload already carries the phone's next version. Align it
            // with the exact server revision that the reviewed v2 operation will produce.
            val confirmedVersion = command.expectedCloudVersion?.let { Math.addExact(it, 1L) } ?: 1L
            val converted = original.copy(version = confirmedVersion, updatedAt = now)
            database.expenseDao().update(converted)
            val expenseOperation = if (command.expectedCloudVersion == null) "INSERT" else "UPDATE"
            database.enqueueLedgerMutation(
                OutboxEntity(entityType = "EXPENSE", entityId = converted.id, operationType = expenseOperation, createdAt = now),
                context.actionId, reason = reviewedReason
            )

            val details = ExpenseDetailsEntity(
                id = command.expenseId, costClass = command.costClass.name,
                createdAt = now, updatedAt = now
            )
            dao.insertDetails(details); enqueue("EXPENSE_DETAILS", details.id, details, context, now, reason = reviewedReason)
            for (allocation in allocations) {
                val row = allocation.entity(command.expenseId, now)
                dao.insertAllocation(row); enqueue("EXPENSE_ALLOCATION", row.id, row, context, now, reason = reviewedReason)
            }
            if (command.paidNowPaise > 0L) {
                val event = ExpenseEventEntity(
                    id = eventId(context, "reviewed-legacy-payment"), expenseId = command.expenseId,
                    eventType = ExpenseEventType.PAYMENT.name, amountPaise = command.paidNowPaise,
                    eventDate = requireNotNull(command.paymentDate), paymentMethod = command.paymentMethod?.name,
                    reason = reviewedReason, provenance = "LEGACY_OWNER_REVIEW_V1", createdAt = now, updatedAt = now
                )
                insertEvent(event, context)
                writeAllocations(event, PaymentApportionment.cumulative(allocations.associate { it.id to it.amountPaise }, command.paidNowPaise), context)
            }
            audit(command.expenseId, "LEGACY_PROTOCOL_CONVERSION", buildJsonObject {
                put("reason", reviewedReason); put("owner_id", command.ownerId)
                put("old_request_id", command.originalRequestId); put("frozen_payload_sha256", command.frozenPayloadSha256)
                put("before", format.encodeToJsonElement(original)); put("after", format.encodeToJsonElement(converted))
                put("purpose", command.purpose.name); put("cost_class", command.costClass.name)
                put("tractor_id", command.tractorId?.let(::JsonPrimitive) ?: JsonNull)
                put("tractor_share_paise", tractorShare); put("paid_now_paise", command.paidNowPaise)
                put("payment_method", command.paymentMethod?.name?.let(::JsonPrimitive) ?: JsonNull)
                put("payment_date", command.paymentDate?.let(::JsonPrimitive) ?: JsonNull)
            }.toString(), now)
            format.encodeToJsonElement(summary(command.expenseId))
        })
    }

    suspend fun recordPayment(context: MutationContext, billId: String, amountPaise: Long, date: Long, paymentMethod: PaymentMethod?, expectedVersion: Long): BillSummary {
        val command = buildJsonObject {
            put("command", "BILL_PAYMENT"); put("bill_id", billId); put("amount", amountPaise)
            put("date", date); put("method", paymentMethod?.name); put("version", expectedVersion)
        }
        return result(runner.execute(context, command) {
            val before = summary(billId)
            require(before.version == expectedVersion) { "Bill changed; review it before saving" }
            require(amountPaise > 0 && amountPaise <= before.payablePaise) { "Payment exceeds the outstanding bill amount" }
            EntryValidation.date(date)
            val event = ExpenseEventEntity(eventId(context, "payment"), billId, "PAYMENT", amountPaise, date, paymentMethod?.name)
            val target = PaymentApportionment.cumulative(before.allocations.associate { it.id to it.amountPaise }, Math.addExact(before.paidPaise, amountPaise))
            val current = paidVector(billId)
            val delta = target.mapValues { (id, value) -> Math.subtractExact(value, current[id] ?: 0) }
            check(delta.values.all { it >= 0L }) { "Paid allocations require review" }
            insertEvent(event, context); writeAllocations(event, delta, context)
            bumpBill(billId, context, "Recorded bill payment")
            audit(billId, "PAYMENT", "Recorded bill payment", event.createdAt)
            format.encodeToJsonElement(summary(billId))
        })
    }

    suspend fun adjustBill(context: MutationContext, command: AdjustBillCommand): BillSummary {
        val identity = buildJsonObject {
            put("command", "ADJUST_BILL"); put("bill_id", command.billId); put("version", command.expectedVersion)
            put("type", command.type.name); put("amount", command.amountPaise); put("date", command.date)
            put("reason", command.reason); put("reference", command.referencedEventId)
            put("allocations", command.allocations?.let { format.encodeToJsonElement<List<BillAllocation>>(it) } ?: JsonNull)
        }
        return result(runner.execute(context, identity) {
            val before = summary(command.billId)
            require(before.version == command.expectedVersion) { "Bill changed; review it before saving" }
            require(command.amountPaise > 0L) { "Adjustment amount must be positive" }
            val reason = EntryValidation.reason(command.reason)
            EntryValidation.date(command.date)
            require(command.type != ExpenseEventType.PAYMENT) { "Use the bill payment command" }
            val event = ExpenseEventEntity(eventId(context, "adjustment"), command.billId, command.type.name, command.amountPaise, command.date, referencedEventId = command.referencedEventId, reason = reason)
            when (command.type) {
                ExpenseEventType.PAYMENT_REVERSAL, ExpenseEventType.CASH_REFUND -> {
                    val reference = command.referencedEventId?.let { dao.event(it) }
                    require(reference != null && reference.expenseId == command.billId && reference.eventType == "PAYMENT") { "A payment from this bill is required" }
                    val reversed = dao.events(command.billId).filter { it.referencedEventId == reference.id && it.eventType in listOf("PAYMENT_REVERSAL", "CASH_REFUND") }.fold(0L) { sum, row -> Math.addExact(sum, row.amountPaise) }
                    require(command.amountPaise <= Math.subtractExact(reference.amountPaise, reversed) && command.amountPaise <= before.paidPaise) { "Refund or reversal exceeds the remaining payment" }
                    val original = dao.eventAllocations(reference.id).associate { it.allocationId to it.amountPaise }.filterValues { it > 0L }
                    val prior = PaymentApportionment.cumulative(original, reversed)
                    val after = PaymentApportionment.cumulative(original, Math.addExact(reversed, command.amountPaise))
                    insertEvent(event, context)
                    writeAllocations(event, after.mapValues { (id, value) -> Math.negateExact(Math.subtractExact(value, prior.getValue(id))) }, context)
                }
                ExpenseEventType.BILL_CREDIT, ExpenseEventType.BILL_DEBIT -> {
                    val cost = if (command.type == ExpenseEventType.BILL_CREDIT) Math.subtractExact(before.effectiveCostPaise, command.amountPaise) else Math.addExact(before.effectiveCostPaise, command.amountPaise)
                    require(cost >= before.paidPaise) { "Record the linked refund or payment reversal before reducing this bill" }
                    val allocations = requireNotNull(command.allocations) { "Updated exact cost allocations are required" }
                    validateAllocations(allocations, cost)
                    replaceAllocations(command.billId, allocations, context, reason)
                    insertEvent(event, context)
                }
                ExpenseEventType.ALLOCATION_RECLASSIFICATION -> {
                    val allocations = requireNotNull(command.allocations) { "Updated allocations are required" }
                    validateAllocations(allocations, before.effectiveCostPaise)
                    replaceAllocations(command.billId, allocations, context, reason)
                    insertEvent(event, context)
                }
                else -> error("Unsupported bill adjustment")
            }
            rebalance(command.billId, context, command.date, reason)
            bumpBill(command.billId, context, reason)
            val after = summary(command.billId)
            audit(command.billId, "UPDATE", buildJsonObject {
                put("reason", reason); put("before", format.encodeToJsonElement(before)); put("after", format.encodeToJsonElement(after))
            }.toString(), System.currentTimeMillis())
            format.encodeToJsonElement(after)
        })
    }

    suspend fun softDeleteBill(context: MutationContext, billId: String, reason: String) {
        val deletionReason = EntryValidation.reason(reason)
        val identity = buildJsonObject {
            put("command", "SOFT_DELETE_BILL")
            put("bill_id", billId)
            put("reason", deletionReason)
        }
        runner.execute(context, identity) {
            val expense = database.expenseDao().getById(billId)
                ?: throw IllegalStateException("Bill is unavailable or already deleted")
            val details = dao.details(billId)
                ?: throw IllegalStateException("Bill details are unavailable")
            if (details.costClass != CostClass.ROUTINE.name) {
                throw IllegalStateException("Only routine bills can be deleted")
            }
            val activeEvents = dao.events(billId).filterNot { it.isDeleted }
            if (activeEvents.isNotEmpty()) {
                throw IllegalStateException("Bills with payments, reversals, or adjustments cannot be deleted")
            }
            val activePaymentAllocations = dao.paymentAllocations(billId).filterNot { it.isDeleted }
            if (activePaymentAllocations.isNotEmpty()) {
                throw IllegalStateException("Bills with payment allocations cannot be deleted")
            }
            val now = System.currentTimeMillis()
            val snapshot = deletionSnapshot(expense)
            val deletedExpense = expense.copy(
                isDeleted = true,
                updatedAt = now,
                version = Math.addExact(expense.version, 1L)
            )
            database.expenseDao().update(deletedExpense)
            database.recordDeletion("EXPENSE", billId, snapshot, deletionReason, now)
            database.enqueueLedgerMutation(
                OutboxEntity(entityType = "EXPENSE", entityId = billId, operationType = "SOFT_DELETE", createdAt = now),
                context.actionId,
                reason = deletionReason
            )
            val deletedDetails = details.copy(
                isDeleted = true,
                updatedAt = now,
                version = Math.addExact(details.version, 1L)
            )
            dao.upsertDetails(deletedDetails)
            enqueue("EXPENSE_DETAILS", deletedDetails.id, deletedDetails, context, now, "SOFT_DELETE", deletionReason)
            for (allocation in dao.allocations(billId).filterNot { it.isDeleted }) {
                val deletedAllocation = allocation.copy(
                    isDeleted = true,
                    updatedAt = now,
                    version = Math.addExact(allocation.version, 1L)
                )
                dao.upsertAllocation(deletedAllocation)
                enqueue("EXPENSE_ALLOCATION", deletedAllocation.id, deletedAllocation, context, now, "SOFT_DELETE", deletionReason)
            }
            JsonPrimitive(billId)
        }
    }

    suspend fun createField(context: MutationContext, field: FarmFieldEntity): String {
        val identity = buildJsonObject { put("command", "CREATE_FIELD"); put("row", format.encodeToJsonElement(field.toDto())) }
        return runner.execute(context, identity) {
            require(field.name.isNotBlank() && field.version == 1L && !field.isDeleted && !field.archived)
            EntryValidation.text(field.name, "Field name", EntryValidation.SHORT_TEXT_LIMIT)
            require((field.areaScaled == null) == (field.areaUnit == null)) { "Area and explicit unit are required together" }
            field.areaScaled?.let { require(it > 0L && field.areaUnit in listOf("BIGHA", "ACRE")) }
            dao.insertField(field); enqueue("FARM_FIELD", field.id, field, context, field.createdAt)
            JsonPrimitive(field.id)
        }.jsonPrimitive.content
    }

    suspend fun createSeason(context: MutationContext, season: CropSeasonEntity): String {
        val identity = buildJsonObject { put("command", "CREATE_SEASON"); put("row", format.encodeToJsonElement(season.toDto())) }
        return runner.execute(context, identity) {
            require(season.name.isNotBlank() && season.crop.isNotBlank() && season.version == 1L && !season.isDeleted && !season.archived)
            EntryValidation.text(season.name, "Season name", EntryValidation.SHORT_TEXT_LIMIT)
            EntryValidation.text(season.crop, "Crop name", EntryValidation.SHORT_TEXT_LIMIT)
            EntryValidation.date(season.startDate); season.endDate?.let { EntryValidation.date(it); require(it >= season.startDate) }
            season.fieldId?.let { require(dao.field(it)?.let { row -> !row.archived && !row.isDeleted } == true) { "Field is unavailable" } }
            dao.insertSeason(season); enqueue("CROP_SEASON", season.id, season, context, season.createdAt)
            JsonPrimitive(season.id)
        }.jsonPrimitive.content
    }

    private suspend fun summary(id: String): BillSummary {
        val expense = requireNotNull(database.expenseDao().getById(id)) { "Bill is unavailable" }
        val details = dao.details(id)
        if (details == null) {
            // Legacy expense entry remains a paid tractor expense. Do not invent farm
            // child rows for an incomplete cloud restore: only recognize a pending
            // local legacy insertion that predates the farm flow.
            val legacyPending = database.outboxDao().getUnconfirmed().any {
                it.entityType == "EXPENSE" && it.entityId == id && it.operationType == "INSERT"
            }
            if (!legacyPending && isHydrationRestoring()) {
                return BillSummary(
                    id, expense.amountPaise, expense.amountPaise, 0L, expense.amountPaise,
                    expense.version, CostClass.ROUTINE.name, emptyList(), false,
                    expense.expenseDate, expense.category, expense.notes
                )
            }
            require(legacyPending) { "Bill details are still restoring" }
            val allocation = BillAllocation(LegacyFarmIds.forRole(id, "allocation"),
                ExpensePurpose.TRACTOR_BUSINESS.name, expense.amountPaise, expense.tractorId)
            return BillSummary(id,expense.amountPaise,expense.amountPaise,expense.amountPaise,0L,
                expense.version,"ROUTINE",listOf(allocation),expense.tractorId == null,
                expense.expenseDate,expense.category,expense.notes)
        }
        val events = dao.events(id).filterNot { it.isDeleted }
        var cost = expense.amountPaise
        var paid = 0L
        for (event in events) when (ExpenseEventType.valueOf(event.eventType)) {
            ExpenseEventType.PAYMENT -> paid = Math.addExact(paid, event.amountPaise)
            ExpenseEventType.PAYMENT_REVERSAL, ExpenseEventType.CASH_REFUND -> paid = Math.subtractExact(paid, event.amountPaise)
            ExpenseEventType.BILL_CREDIT -> cost = Math.subtractExact(cost, event.amountPaise)
            ExpenseEventType.BILL_DEBIT -> cost = Math.addExact(cost, event.amountPaise)
            else -> Unit
        }
        check(paid >= 0 && cost >= paid) { "Bill settlement integrity requires review" }
        val allocations = dao.allocations(id).filterNot { it.isDeleted || it.archived }.map { BillAllocation(it.id, it.purpose, it.amountPaise, it.tractorId, it.fieldId, it.seasonId) }
        check(allocations.fold(0L) { sum, line -> Math.addExact(sum, line.amountPaise) } == cost) { "Bill allocation integrity requires review" }
        return BillSummary(id, expense.amountPaise, cost, paid, Math.subtractExact(cost, paid), expense.version, details.costClass, allocations, details.reviewLegacyPurpose, expense.expenseDate, expense.category, expense.notes, details.supplier, details.billReference)
    }

    private suspend fun validateAllocations(allocations: List<BillAllocation>, cost: Long) {
        require(allocations.size <= 64 && allocations.map { it.id }.distinct().size == allocations.size) { "Invalid allocation count or duplicate identity" }
        require(allocations.fold(0L) { sum, row -> require(row.amountPaise > 0); Math.addExact(sum, row.amountPaise) } == cost) { "Allocations must equal the bill exactly" }
        require(cost == 0L || allocations.isNotEmpty())
        for (row in allocations) {
            val purpose = ExpensePurpose.valueOf(row.purpose)
            require(purpose == ExpensePurpose.OWN_FARM || (row.fieldId == null && row.seasonId == null)) { "Field and season require farm purpose" }
            row.tractorId?.let { require(database.tractorDao().getById(it) != null) { "Tractor is unavailable" } }
            row.fieldId?.let { require(dao.field(it)?.let { field -> !field.isDeleted && !field.archived } == true) { "Field is unavailable" } }
            row.seasonId?.let {
                val season = dao.season(it)
                require(season != null && !season.isDeleted && !season.archived) { "Season is unavailable" }
                require(row.fieldId == null || season.fieldId == null || row.fieldId == season.fieldId) { "Season belongs to another field" }
            }
        }
    }

    private suspend fun replaceAllocations(id: String, allocations: List<BillAllocation>, context: MutationContext, reason: String) {
        val old = dao.allocations(id).associateBy { it.id }
        val now = System.currentTimeMillis()
        for (row in allocations) {
            val previous = old[row.id]
            require(previous == null || previous.expenseId == id)
            val entity = row.entity(id, now).let { if (previous != null) it.copy(createdAt = previous.createdAt, version = Math.addExact(previous.version, 1)) else it }
            if (previous == null) dao.insertAllocation(entity) else dao.updateAllocation(entity)
            enqueue("EXPENSE_ALLOCATION", row.id, entity, context, now, if (previous == null) "INSERT" else "UPDATE", reason)
        }
        for (previous in old.values.filter { !it.isDeleted && !it.archived && allocations.none { row -> row.id == it.id } }) {
            val tombstone = previous.copy(archived = true, updatedAt = now, version = Math.addExact(previous.version, 1))
            dao.updateAllocation(tombstone)
            enqueue("EXPENSE_ALLOCATION", previous.id, tombstone, context, now, "UPDATE", reason)
        }
    }

    private suspend fun isHydrationRestoring(): Boolean =
        database.syncInboxDao().getAll().any { !it.applied } ||
            database.syncCheckpointDao().getAll().any { it.state == "IN_PROGRESS" }

    private suspend fun isBillReadyForUi(id: String): Boolean {
        val expense = database.expenseDao().getById(id) ?: return false
        val details = dao.details(id)
        if (details == null) {
            return database.outboxDao().getUnconfirmed().any {
                it.entityType == "EXPENSE" && it.entityId == id && it.operationType == "INSERT"
            }
        }
        val events = dao.events(id).filterNot { it.isDeleted }
        var cost = expense.amountPaise
        var paid = 0L
        for (event in events) when (ExpenseEventType.valueOf(event.eventType)) {
            ExpenseEventType.PAYMENT -> paid = Math.addExact(paid, event.amountPaise)
            ExpenseEventType.PAYMENT_REVERSAL, ExpenseEventType.CASH_REFUND -> paid = Math.subtractExact(paid, event.amountPaise)
            ExpenseEventType.BILL_CREDIT -> cost = Math.subtractExact(cost, event.amountPaise)
            ExpenseEventType.BILL_DEBIT -> cost = Math.addExact(cost, event.amountPaise)
            else -> Unit
        }
        if (paid < 0 || cost < paid) return false
        val allocations = dao.allocations(id).filterNot { it.isDeleted || it.archived }
        if (allocations.fold(0L) { sum, line -> Math.addExact(sum, line.amountPaise) } != cost) return false
        val activeIds = allocations.map { it.id }.toSet()
        val paidByAllocation = mutableMapOf<String, Long>()
        for (line in dao.paymentAllocations(id).filter { !it.isDeleted && it.allocationId in activeIds }) {
            paidByAllocation[line.allocationId] = Math.addExact(paidByAllocation[line.allocationId] ?: 0L, line.amountPaise)
        }
        return allocations.all { (paidByAllocation[it.id] ?: 0L) in 0..it.amountPaise }
    }

    private suspend fun paidVector(id: String): Map<String, Long> {
        val totals = mutableMapOf<String, Long>()
        for (row in dao.paymentAllocations(id).filterNot { it.isDeleted }) totals[row.allocationId] = Math.addExact(totals[row.allocationId] ?: 0L, row.amountPaise)
        return totals
    }

    private suspend fun rebalance(id: String, context: MutationContext, date: Long, reason: String) {
        val state = summary(id)
        val target = if (state.effectiveCostPaise == 0L) emptyMap() else PaymentApportionment.cumulative(state.allocations.associate { it.id to it.amountPaise }, state.paidPaise)
        val current = paidVector(id)
        val delta = (target.keys + current.keys).associateWith { Math.subtractExact(target[it] ?: 0L, current[it] ?: 0L) }.filterValues { it != 0L }
        if (delta.isNotEmpty()) {
            check(delta.values.fold(0L, Math::addExact) == 0L)
            val magnitude = delta.values.filter { it > 0 }.fold(0L, Math::addExact)
            val event = ExpenseEventEntity(eventId(context, "allocation-rebalance"), id, "ALLOCATION_RECLASSIFICATION", magnitude, date, reason = reason, provenance = "PAID_ALLOCATION_REBALANCE_V1")
            insertEvent(event, context); writeAllocations(event, delta, context)
        }
    }

    private suspend fun insertEvent(event: ExpenseEventEntity, context: MutationContext) {
        dao.insertEvent(event); enqueue("EXPENSE_EVENT", event.id, event, context, event.createdAt)
    }
    private suspend fun writeAllocations(event: ExpenseEventEntity, deltas: Map<String, Long>, context: MutationContext) {
        for ((allocation, amount) in deltas.filterValues { it != 0L }) {
            val row = ExpensePaymentAllocationEntity(eventId(context, "${event.id}:$allocation"), event.id, allocation, amount, createdAt = event.createdAt)
            dao.insertPaymentAllocation(row); enqueue("EXPENSE_PAYMENT_ALLOCATION", row.id, row, context, event.createdAt)
        }
    }
    private suspend fun bumpBill(id: String, context: MutationContext, reason: String) {
        val old = requireNotNull(database.expenseDao().getById(id))
        val updated = old.copy(version = Math.addExact(old.version, 1), updatedAt = System.currentTimeMillis())
        database.expenseDao().update(updated)
        database.enqueueLedgerMutation(OutboxEntity(entityType = "EXPENSE", entityId = id, operationType = "UPDATE", createdAt = updated.updatedAt), context.actionId, reason = reason)
    }
    private suspend fun audit(id: String, action: String, details: String, now: Long) = database.recordAudit(AuditLogEntity(UUID.randomUUID().toString(), "EXPENSE", id, action, details, now))
    private suspend fun enqueue(type: String, id: String, entity: Any, context: MutationContext, now: Long, operation: String = "INSERT", reason: String? = null) {
        val wire = when (entity) {
            is FarmFieldEntity -> format.encodeToJsonElement(entity.toDto()).jsonObject
            is CropSeasonEntity -> format.encodeToJsonElement(entity.toDto()).jsonObject
            is ExpenseDetailsEntity -> format.encodeToJsonElement(entity.toDto()).jsonObject
            is ExpenseAllocationEntity -> format.encodeToJsonElement(entity.toDto()).jsonObject
            is ExpenseEventEntity -> format.encodeToJsonElement(entity.toDto()).jsonObject
            is ExpensePaymentAllocationEntity -> format.encodeToJsonElement(entity.toDto()).jsonObject
            else -> error("Unsupported farm entity: $type")
        }
        database.enqueueLedgerMutation(OutboxEntity(entityType = type, entityId = id, operationType = operation, createdAt = now), context.actionId, wire, reason)
    }
    private fun BillAllocation.entity(expenseId: String, now: Long) = ExpenseAllocationEntity(id, expenseId, purpose, amountPaise, tractorId, fieldId, seasonId, createdAt = now)
    private fun eventId(context: MutationContext, role: String) = UUID.nameUUIDFromBytes("khatavahi:action-v1:${context.actionId}:$role".toByteArray(Charsets.UTF_8)).toString()
    private fun result(value: JsonElement): BillSummary = format.decodeFromJsonElement(value)
}
