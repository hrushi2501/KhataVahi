package com.farmeraccounts.data.repository

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.farmeraccounts.data.local.db.AppDatabase
import com.farmeraccounts.data.local.db.entity.CustomerEntity
import com.farmeraccounts.data.local.db.entity.TractorEntity
import com.farmeraccounts.data.local.db.entity.WorkEntryEntity
import com.farmeraccounts.domain.model.Customer
import com.farmeraccounts.domain.model.Expense
import com.farmeraccounts.domain.model.ExpenseCategory
import com.farmeraccounts.domain.model.QuantityUnit
import com.farmeraccounts.domain.model.WorkEntry
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RepositoryValidationTest {
    @Test fun invalidDirectWritesDoNotChangeLedgerAuditOrOutbox() = runBlocking {
        val db = database()
        try {
            assertRejected { CustomerRepositoryImpl(db).addCustomer(Customer("c", "  ")) }
            assertRejected { ExpenseRepositoryImpl(db).recordExpense(expense(-1)) }
            assertRejected { ExpenseRepositoryImpl(db).recordExpense(expense(100).copy(tractorId = "missing")) }
            assertEquals(0, db.customerDao().getActiveCount())
            assertEquals(0, db.outboxDao().getPendingCount())
            assertEquals(0L, count(db, "audit_logs"))
        } finally { db.close() }
    }

    @Test fun correctionsRequireReasonAndKeepBeforeAfterAndQueuedAudit() = runBlocking {
        val db = database()
        try {
            val repository = ExpenseRepositoryImpl(db)
            // A pre-farm legacy row has no settlement aggregate yet.
            db.expenseDao().insert(com.farmeraccounts.data.local.db.entity.ExpenseEntity(id="e", category="DIESEL", amountPaise=100, expenseDate=1))
            val beforeCount = db.outboxDao().getPendingCount()
            assertRejected { repository.updateExpense(expense(200), " ") }
            assertEquals(100L, db.expenseDao().getById("e")!!.amountPaise)
            assertEquals(beforeCount, db.outboxDao().getPendingCount())
            repository.updateExpense(expense(200), "Corrected bill")
            db.openHelper.readableDatabase.query("SELECT details FROM audit_logs WHERE action = 'UPDATE'").use {
                assertTrue(it.moveToFirst())
                val event = Json.parseToJsonElement(it.getString(0)).jsonObject
                assertEquals("Corrected bill", event.getValue("reason").jsonPrimitive.content)
                assertEquals("100", event.getValue("before").jsonObject.getValue("amountPaise").jsonPrimitive.content)
                assertEquals("200", event.getValue("after").jsonObject.getValue("amountPaise").jsonPrimitive.content)
            }
            assertEquals(1L, count(db, "outbox", "entity_type = 'AUDIT_LOG'"))
        } finally { db.close() }
    }

    @Test fun routineBillAllowsAtomicTombstoneWhileAdjustedOrNonRoutineBillRejectsLegacyMutation() = runBlocking {
        val db = database()
        try {
            val repository = ExpenseRepositoryImpl(db)
            repository.recordExpense(expense(100))
            val before = db.outboxDao().getUnconfirmedCount()
            val auditBefore = count(db, "audit_logs")
            val eventsBefore = db.farmDao().events("e")
            assertRejectedState { repository.updateExpense(expense(200), "Corrected bill") }
            assertEquals(100L, db.expenseDao().getById("e")!!.amountPaise)
            assertEquals(before, db.outboxDao().getUnconfirmedCount())
            assertEquals(auditBefore, count(db, "audit_logs"))
            assertEquals(eventsBefore, db.farmDao().events("e"))

            // Routine bill with no external payments/reversals/adjustments can be tombstoned atomically.
            repository.softDeleteExpense("e", "Cancelled routine bill")
            assertTrue(db.expenseDao().getByIdIncludeDeleted("e")!!.isDeleted)
            assertTrue(db.farmDao().details("e")!!.isDeleted)
            assertTrue(db.farmDao().allocations("e").all { it.isDeleted })
            assertTrue(db.farmDao().events("e").all { it.isDeleted })
            assertTrue(db.farmDao().paymentAllocations("e").all { it.isDeleted })
            assertTrue(count(db, "deleted_logs", "entity_type = 'EXPENSE' AND entity_id = 'e'") == 1L)
            assertTrue(count(db, "immutable_operations", "operation = 'DELETE'") >= 5L)

            // Bill with an external payment or non-routine cost class throws IllegalStateException.
            val farmRepo = com.farmeraccounts.data.farm.FarmRepository(db)
            farmRepo.createBill(
                com.farmeraccounts.domain.model.MutationContext(java.util.UUID.randomUUID().toString()),
                com.farmeraccounts.domain.farm.CreateBillCommand(
                    id = "e2",
                    category = ExpenseCategory.DIESEL,
                    amountPaise = 500L,
                    date = 1L,
                    allocations = listOf(
                        com.farmeraccounts.domain.farm.BillAllocation(
                            purpose = com.farmeraccounts.domain.farm.ExpensePurpose.OWN_FARM.name,
                            amountPaise = 500L
                        )
                    ),
                    paidNowPaise = 0L,
                    costClass = com.farmeraccounts.domain.farm.CostClass.IMPROVEMENT
                )
            )
            assertRejectedState { repository.softDeleteExpense("e2", "Cannot delete asset bill") }
            assertFalse(db.expenseDao().getByIdIncludeDeleted("e2")!!.isDeleted)
        } finally { db.close() }
    }

    @Test fun tractorRepositoryAuditsUpdatesAndBlocksDeletionWhenReferenced() = runBlocking {
        val db = database()
        try {
            val repo = TractorRepositoryImpl(db)
            val tractor = com.farmeraccounts.domain.model.Tractor(
                id = "t1",
                displayName = "Swaraj 744",
                type = com.farmeraccounts.domain.model.TractorType.BIG
            )
            repo.addTractor(tractor)
            assertEquals(1L, count(db, "outbox", "entity_type = 'AUDIT_LOG'"))

            assertRejected { repo.updateTractor(tractor.copy(displayName = "Updated"), " ") }
            repo.updateTractor(tractor.copy(displayName = "Swaraj 855"), "Model correction")
            assertEquals(2L, db.tractorDao().getById("t1")!!.version)
            assertEquals(2L, count(db, "outbox", "entity_type = 'AUDIT_LOG'"))
            db.openHelper.readableDatabase.query("SELECT reason FROM immutable_operations WHERE entity_type = 'TRACTOR' AND operation = 'UPDATE'").use {
                assertTrue(it.moveToFirst())
                assertEquals("Model correction", it.getString(0))
            }

            // Reference in expense_allocations blocks softDeleteTractor.
            db.expenseDao().insert(com.farmeraccounts.data.local.db.entity.ExpenseEntity(id = "e-ref", category = "DIESEL", amountPaise = 100L, expenseDate = 1L))
            db.farmDao().insertAllocation(com.farmeraccounts.data.farm.ExpenseAllocationEntity(id = "alloc-ref", expenseId = "e-ref", purpose = "TRACTOR_BUSINESS", amountPaise = 100L, tractorId = "t1"))
            assertRejected { repo.softDeleteTractor("t1", "No longer owned") }
            assertFalse(db.tractorDao().getByIdIncludeDeleted("t1")!!.isDeleted)
        } finally { db.close() }
    }

    @Test fun newZeroChargeIsRejectedWhileLegacyMetadataCorrectionSurvives() = runBlocking {
        val db = database()
        try {
            db.customerDao().insert(CustomerEntity("c", "Customer"))
            db.tractorDao().insert(TractorEntity("t", "Tractor", type = "BIG"))
            val work = WorkEntry("w", "c", "t", "Work", 1L, 1_000, QuantityUnit.BIGHA, 0, 0)
            val repository = WorkRepositoryImpl(db)
            assertRejected { repository.addWorkEntry(work) }
            db.workEntryDao().insert(WorkEntryEntity("w", "c", "t", "Work", 1L, 1_000, "BIGHA", 0, 0))
            repository.updateWorkEntry(work.copy(notes = "Historical record"), "Added note")
            assertEquals(0L, db.workEntryDao().getById("w")!!.totalPaise)
        } finally { db.close() }
    }

    private fun database() = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
    private fun expense(amount: Long) = Expense("e", category = ExpenseCategory.DIESEL, amountPaise = amount, expenseDate = 1L)
    private suspend fun assertRejected(action: suspend () -> Unit) {
        try { action(); fail("Invalid write must be rejected") } catch (_: IllegalArgumentException) { }
    }
    private suspend fun assertRejectedState(action: suspend () -> Unit) {
        try { action(); fail("Invalid state write must be rejected") } catch (_: IllegalStateException) { }
    }
    private fun count(db: AppDatabase, table: String, where: String = "1 = 1"): Long =
        db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM $table WHERE $where").use { it.moveToFirst(); it.getLong(0) }
}
