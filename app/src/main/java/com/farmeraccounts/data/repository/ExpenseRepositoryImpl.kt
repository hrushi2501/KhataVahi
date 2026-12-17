package com.farmeraccounts.data.repository

import androidx.room.withTransaction
import com.farmeraccounts.domain.validation.EntryValidation
import com.farmeraccounts.data.local.db.AppDatabase
import com.farmeraccounts.data.local.db.entity.AuditLogEntity
import com.farmeraccounts.data.local.db.entity.OutboxEntity
import com.farmeraccounts.data.mapper.toDomain
import com.farmeraccounts.data.mapper.toEntity
import com.farmeraccounts.data.remote.dto.toDto
import com.farmeraccounts.domain.model.Expense
import com.farmeraccounts.domain.repository.ExpenseRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.time.Instant
import java.util.UUID

class ExpenseRepositoryImpl(
    private val database: AppDatabase
) : ExpenseRepository {

    internal val roomDatabase: AppDatabase get() = database
    private val expenseDao = database.expenseDao()
    private val outboxDao = database.outboxDao()
    private val wireJson = Json { encodeDefaults = true }

    override fun getAllActiveExpenses(): Flow<List<Expense>> {
        return expenseDao.getAllActiveFlow()
            .map { list -> list.map { it.toDomain() } }
            .flowOn(Dispatchers.IO)
    }

    override fun getExpensesForTractor(tractorId: String): Flow<List<Expense>> {
        return expenseDao.getByTractorIdFlow(tractorId)
            .map { list -> list.map { it.toDomain() } }
            .flowOn(Dispatchers.IO)
    }

    override suspend fun getExpenseById(id: String): Expense? {
        return withContext(Dispatchers.IO) {
            expenseDao.getById(id)?.toDomain()
        }
    }

    override suspend fun recordExpense(expense: Expense) {
        // Older tractor-expense form uses the same bill aggregate and cloud batch
        // as the farm form, with its established paid-now semantics.
        val context = com.farmeraccounts.domain.model.MutationContext(UUID.randomUUID().toString())
        com.farmeraccounts.data.farm.FarmRepository(database).createBill(
            context,
            com.farmeraccounts.domain.farm.CreateBillCommand(
                id = expense.id, category = expense.category, amountPaise = expense.amountPaise,
                date = expense.expenseDate,
                allocations = listOf(com.farmeraccounts.domain.farm.BillAllocation(
                    purpose = com.farmeraccounts.domain.farm.ExpensePurpose.TRACTOR_BUSINESS.name,
                    amountPaise = expense.amountPaise, tractorId = expense.tractorId)),
                paidNowPaise = expense.amountPaise, notes = expense.notes
            )
        )
    }

    override suspend fun updateExpense(expense: Expense, reason: String?) {
        withContext(Dispatchers.IO) {
            database.withTransaction {
                val existing = expenseDao.getById(expense.id)
                    ?: throw IllegalArgumentException("Expense with id ${expense.id} not found")
                val correctionReason = EntryValidation.reason(reason)
                if (database.farmDao().details(expense.id) != null) {
                    throw IllegalStateException("Tracked bill expenses must be updated through bill adjustment")
                }

                validateExpense(expense, existing.toDomain())
                val updatedEntity = expense.toEntity().copy(
                    version = Math.addExact(existing.version, 1L),
                    updatedAt = System.currentTimeMillis(),
                    createdAt = existing.createdAt,
                    isDeleted = existing.isDeleted
                )
                expenseDao.update(updatedEntity)

                database.recordAudit(
                    AuditLogEntity(
                        id = UUID.randomUUID().toString(),
                        entityType = "EXPENSE",
                        entityId = updatedEntity.id,
                        action = "UPDATE",
                        details = correctionDetails(correctionReason, existing, updatedEntity),
                        timestamp = updatedEntity.updatedAt
                    )
                )

                database.enqueueLedgerMutation(
                    OutboxEntity(
                        entityType = "EXPENSE",
                        entityId = updatedEntity.id,
                        operationType = "UPDATE",
                        createdAt = updatedEntity.updatedAt
                    )
                )
            }
        }
    }

    override suspend fun softDeleteExpense(id: String, reason: String?) {
        withContext(Dispatchers.IO) {
            database.withTransaction {
                val deletionReason = EntryValidation.reason(reason)
                val existing = expenseDao.getByIdIncludeDeleted(id)
                    ?: throw IllegalArgumentException("Expense with id $id not found")

                if (existing.isDeleted) return@withTransaction

                val farmDao = database.farmDao()
                val details = farmDao.details(id)
                val now = System.currentTimeMillis()
                if (details != null) {
                    val activeEvents = farmDao.events(id).filterNot { it.isDeleted }
                    val isRoutineWithoutExternalSettlements =
                        !details.isDeleted &&
                        details.costClass == "ROUTINE" &&
                        activeEvents.size <= 1 &&
                        activeEvents.all { it.eventType == "PAYMENT" && it.createdAt == details.createdAt }
                    if (!isRoutineWithoutExternalSettlements) {
                        throw IllegalStateException(
                            "This bill has external payments, reversals, adjustments, or non-routine cost classification and must be adjusted instead of deleted"
                        )
                    }

                    val groupId = UUID.randomUUID().toString()
                    val deletedEntity = existing.copy(
                        isDeleted = true,
                        version = Math.addExact(existing.version, 1L),
                        updatedAt = now
                    )
                    expenseDao.update(deletedEntity)
                    database.recordDeletion("EXPENSE", id, deletionSnapshot(existing), deletionReason, now)
                    database.enqueueLedgerMutation(
                        OutboxEntity(
                            entityType = "EXPENSE",
                            entityId = id,
                            operationType = "SOFT_DELETE",
                            createdAt = now
                        ),
                        groupId = groupId,
                        reason = deletionReason
                    )

                    val deletedDetails = details.copy(
                        isDeleted = true,
                        version = Math.addExact(details.version, 1L),
                        updatedAt = now
                    )
                    farmDao.upsertDetails(deletedDetails)
                    enqueueFarmTombstone("EXPENSE_DETAILS", deletedDetails.id, deletedDetails.toDto(), groupId, now, deletionReason)

                    for (allocation in farmDao.allocations(id).filterNot { it.isDeleted }) {
                        val deletedAllocation = allocation.copy(
                            isDeleted = true,
                            version = Math.addExact(allocation.version, 1L),
                            updatedAt = now
                        )
                        farmDao.upsertAllocation(deletedAllocation)
                        enqueueFarmTombstone("EXPENSE_ALLOCATION", deletedAllocation.id, deletedAllocation.toDto(), groupId, now, deletionReason)
                    }

                    for (event in activeEvents) {
                        val deletedEvent = event.copy(
                            isDeleted = true,
                            version = Math.addExact(event.version, 1L),
                            updatedAt = now
                        )
                        farmDao.upsertEvent(deletedEvent)
                        enqueueFarmTombstone("EXPENSE_EVENT", deletedEvent.id, deletedEvent.toDto(), groupId, now, deletionReason)
                    }

                    for (paymentAllocation in farmDao.paymentAllocations(id).filterNot { it.isDeleted }) {
                        val deletedPaymentAllocation = paymentAllocation.copy(
                            isDeleted = true,
                            version = Math.addExact(paymentAllocation.version, 1L),
                            updatedAt = now
                        )
                        farmDao.upsertPaymentAllocation(deletedPaymentAllocation)
                        enqueueFarmTombstone(
                            "EXPENSE_PAYMENT_ALLOCATION",
                            deletedPaymentAllocation.id,
                            deletedPaymentAllocation.toDto(),
                            groupId,
                            now,
                            deletionReason
                        )
                    }

                    database.recordAudit(
                        AuditLogEntity(
                            id = UUID.randomUUID().toString(),
                            entityType = "EXPENSE",
                            entityId = id,
                            action = "SOFT_DELETE",
                            details = deletionReason,
                            timestamp = now
                        )
                    )
                    return@withTransaction
                }

                val deletedEntity = existing.copy(
                    isDeleted = true,
                    version = Math.addExact(existing.version, 1L),
                    updatedAt = now
                )
                expenseDao.update(deletedEntity)

                database.recordDeletion("EXPENSE", id, deletionSnapshot(existing), deletionReason, deletedEntity.updatedAt)

                database.enqueueLedgerMutation(
                    OutboxEntity(
                        entityType = "EXPENSE",
                        entityId = id,
                        operationType = "SOFT_DELETE",
                        createdAt = deletedEntity.updatedAt
                    )
                )
            }
        }
    }

    private suspend fun validateExpense(expense: Expense, previous: Expense? = null) {
        require(expense.amountPaise > 0L) { "Expense must be greater than zero" }
        EntryValidation.notes(expense.notes, previous?.notes)
        EntryValidation.date(expense.expenseDate)
        expense.tractorId?.let { id ->
            if (previous == null || previous.tractorId != id) {
                require(database.tractorDao().getById(id) != null) { "Tractor is not available" }
            }
        }
    }

    private suspend inline fun <reified T> enqueueFarmTombstone(
        type: String,
        id: String,
        dto: T,
        groupId: String,
        now: Long,
        reason: String
    ) {
        val wire = wireJson.encodeToJsonElement(dto).jsonObject
        database.enqueueLedgerMutation(
            OutboxEntity(
                entityType = type,
                entityId = id,
                operationType = "SOFT_DELETE",
                createdAt = now
            ),
            groupId = groupId,
            payload = wire,
            reason = reason
        )
    }

    override fun getTotalExpensesFlow(): Flow<Long> {
        return expenseDao.getTotalExpensesFlow()
            .flowOn(Dispatchers.IO)
    }
}

