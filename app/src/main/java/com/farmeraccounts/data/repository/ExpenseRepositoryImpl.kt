package com.farmeraccounts.data.repository

import androidx.room.withTransaction
import com.farmeraccounts.domain.validation.EntryValidation
import com.farmeraccounts.data.local.db.AppDatabase
import com.farmeraccounts.data.local.db.entity.AuditLogEntity
import com.farmeraccounts.data.local.db.entity.OutboxEntity
import com.farmeraccounts.data.mapper.toDomain
import com.farmeraccounts.data.mapper.toEntity
import com.farmeraccounts.domain.model.Expense
import com.farmeraccounts.domain.repository.ExpenseRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.util.UUID

class ExpenseRepositoryImpl(
    private val database: AppDatabase
) : ExpenseRepository {

    private val expenseDao = database.expenseDao()
    private val outboxDao = database.outboxDao()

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
                require(database.farmDao().details(expense.id) == null) { "Use bill adjustment for expenses with settlements" }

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
                require(database.farmDao().details(id) == null) { "Use bill adjustment for expenses with settlements" }
                val existing = expenseDao.getByIdIncludeDeleted(id)
                    ?: throw IllegalArgumentException("Expense with id $id not found")

                if (existing.isDeleted) return@withTransaction

                val deletedEntity = existing.copy(
                    isDeleted = true,
                    version = Math.addExact(existing.version, 1L),
                    updatedAt = System.currentTimeMillis()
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

    override fun getTotalExpensesFlow(): Flow<Long> {
        return expenseDao.getTotalExpensesFlow()
            .flowOn(Dispatchers.IO)
    }
}

