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

    @Test fun settledBillRejectsDirectLegacyCorrectionAndDeletion() = runBlocking {
        val db = database()
        try {
            val repository = ExpenseRepositoryImpl(db)
            repository.recordExpense(expense(100))
            val before = db.outboxDao().getUnconfirmedCount()
            val auditBefore = count(db, "audit_logs")
            val eventsBefore = db.farmDao().events("e")
            assertRejected { repository.updateExpense(expense(200), "Corrected bill") }
            assertRejected { repository.softDeleteExpense("e", "Cancelled") }
            assertEquals(100L, db.expenseDao().getById("e")!!.amountPaise)
            assertEquals(before, db.outboxDao().getUnconfirmedCount())
            assertEquals(auditBefore, count(db, "audit_logs"))
            assertEquals(eventsBefore, db.farmDao().events("e"))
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
    private fun count(db: AppDatabase, table: String, where: String = "1 = 1"): Long =
        db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM $table WHERE $where").use { it.moveToFirst(); it.getLong(0) }
}
