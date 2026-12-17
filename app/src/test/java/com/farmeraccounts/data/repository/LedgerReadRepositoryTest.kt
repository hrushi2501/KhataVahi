package com.farmeraccounts.data.repository

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.farmeraccounts.data.farm.ExpenseDetailsEntity
import com.farmeraccounts.data.farm.ExpenseEventEntity
import com.farmeraccounts.data.local.db.AppDatabase
import com.farmeraccounts.data.local.db.entity.ExpenseEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LedgerReadRepositoryTest {
    @Test fun `unpaid cost and subsequent payments have separate cash effect`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).allowMainThreadQueries().build()
        try {
            db.expenseDao().insert(ExpenseEntity(id="bill",category="OTHER",amountPaise=300000,expenseDate=1))
            db.farmDao().insertDetails(ExpenseDetailsEntity(id="bill"))
            val reads = LedgerReadRepository(db)
            assertEquals(300000L, reads.snapshot().totals.totalExpensesPaise)
            assertEquals(0L, reads.snapshot().totals.netCashFlowPaise)
            db.farmDao().insertEvent(ExpenseEventEntity(id="p1",expenseId="bill",eventType="PAYMENT",amountPaise=100000,eventDate=1))
            assertEquals(-100000L, reads.snapshot().totals.netCashFlowPaise)
            db.farmDao().insertEvent(ExpenseEventEntity(id="p2",expenseId="bill",eventType="PAYMENT",amountPaise=200000,eventDate=2))
            assertEquals(300000L, reads.snapshot().totals.totalExpensesPaise)
            assertEquals(-300000L, reads.snapshot().totals.netCashFlowPaise)
        } finally { db.close() }
    }
    @Test fun `shared bill home totals attribute farm and tractor cost and cash once`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).allowMainThreadQueries().build()
        try {
            db.expenseDao().insert(ExpenseEntity(id="shared", category="DIESEL", amountPaise=200000, expenseDate=1))
            db.farmDao().insertDetails(ExpenseDetailsEntity(id="shared"))
            db.farmDao().insertAllocation(com.farmeraccounts.data.farm.ExpenseAllocationEntity(id="tractor", expenseId="shared", purpose="TRACTOR_BUSINESS", amountPaise=120000))
            db.farmDao().insertAllocation(com.farmeraccounts.data.farm.ExpenseAllocationEntity(id="farm", expenseId="shared", purpose="OWN_FARM", amountPaise=80000))
            db.farmDao().insertEvent(ExpenseEventEntity(id="paid", expenseId="shared", eventType="PAYMENT", amountPaise=50000, eventDate=1))
            db.farmDao().insertPaymentAllocation(com.farmeraccounts.data.farm.ExpensePaymentAllocationEntity(id="at",eventId="paid",allocationId="tractor",amountPaise=30000))
            db.farmDao().insertPaymentAllocation(com.farmeraccounts.data.farm.ExpensePaymentAllocationEntity(id="af",eventId="paid",allocationId="farm",amountPaise=20000))
            val snapshot = LedgerReadRepository(db).snapshot()
            assertEquals(200000L,snapshot.totals.totalExpensesPaise)
            assertEquals(120000L,snapshot.tractorCostPaise)
            assertEquals(80000L,snapshot.farmCostPaise)
            assertEquals(20000L,snapshot.farmPaidPaise)
            assertEquals(-50000L,snapshot.totals.netCashFlowPaise)
        } finally { db.close() }
    }

    @Test fun `pending sync_inbox records return partial-safe snapshot without throwing`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).allowMainThreadQueries().build()
        try {
            db.expenseDao().insert(ExpenseEntity(id = "partial", category = "DIESEL", amountPaise = 10000L, expenseDate = 1L))
            db.farmDao().insertDetails(ExpenseDetailsEntity(id = "partial"))
            // Allocation arrives in an earlier page than BILL_DEBIT, temporarily exceeding cost.
            db.farmDao().insertAllocation(com.farmeraccounts.data.farm.ExpenseAllocationEntity(id = "alloc1", expenseId = "partial", purpose = "OWN_FARM", amountPaise = 20000L))
            db.syncInboxDao().insert(
                com.farmeraccounts.data.local.db.entity.SyncInboxEntity(
                    id = "inbox-1",
                    ownerId = "owner-1",
                    sequenceId = 1L,
                    payloadJson = "{}",
                    applied = false
                )
            )
            val snapshot = LedgerReadRepository(db).snapshot()
            org.junit.Assert.assertTrue(snapshot.historyIncomplete)
            assertEquals(10000L, snapshot.farmCostPaise)
            assertEquals(0L, snapshot.farmPaidPaise)
            assertEquals(0L, snapshot.tractorCostPaise)
        } finally { db.close() }
    }

    @Test fun `calculateDashboardTotalsUseCase matches LedgerReadRepository cash outflow semantics`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).allowMainThreadQueries().build()
        try {
            db.customerDao().insert(com.farmeraccounts.data.local.db.entity.CustomerEntity(id = "c1", name = "Farmer"))
            db.paymentDao().insert(com.farmeraccounts.data.local.db.entity.PaymentEntity(id = "pay1", customerId = "c1", amountPaise = 500000L, paymentDate = 1L, paymentMethod = "CASH"))
            db.expenseDao().insert(ExpenseEntity(id = "bill1", category = "DIESEL", amountPaise = 300000L, expenseDate = 1L))
            db.farmDao().insertDetails(ExpenseDetailsEntity(id = "bill1"))
            db.farmDao().insertEvent(ExpenseEventEntity(id = "ev-pay", expenseId = "bill1", eventType = "PAYMENT", amountPaise = 100000L, eventDate = 1L))
            db.farmDao().insertEvent(ExpenseEventEntity(id = "ev-credit", expenseId = "bill1", eventType = "BILL_CREDIT", amountPaise = 50000L, eventDate = 2L))
            db.farmDao().insertEvent(ExpenseEventEntity(id = "ev-refund", expenseId = "bill1", eventType = "CASH_REFUND", amountPaise = 20000L, eventDate = 3L, referencedEventId = "ev-pay"))

            val useCase = com.farmeraccounts.domain.usecase.CalculateDashboardTotalsUseCase(
                CustomerRepositoryImpl(db),
                WorkRepositoryImpl(db),
                PaymentRepositoryImpl(db),
                ExpenseRepositoryImpl(db)
            )
            val totals = useCase()
            val snapshotTotals = LedgerReadRepository(db).snapshot().totals
            assertEquals(snapshotTotals, totals)
            assertEquals(250000L, totals.totalExpensesPaise)
            // Collected 500,000 - net expense cash (100,000 - 20,000 = 80,000) = 420,000
            assertEquals(420000L, totals.netCashFlowPaise)
        } finally { db.close() }
    }

    @Test fun `getCustomerLedgerUseCase runs atomically with database transaction`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).allowMainThreadQueries().build()
        try {
            db.customerDao().insert(com.farmeraccounts.data.local.db.entity.CustomerEntity(id = "c1", name = "Farmer"))
            db.tractorDao().insert(com.farmeraccounts.data.local.db.entity.TractorEntity(id = "t1", displayName = "Tractor", type = "BIG"))
            db.workEntryDao().insert(com.farmeraccounts.data.local.db.entity.WorkEntryEntity(id = "w1", customerId = "c1", tractorId = "t1", workType = "Plowing", date = 1L, quantityScaled = 1000L, quantityUnit = "BIGHA", ratePerUnitPaise = 50000L, totalPaise = 50000L))
            db.paymentDao().insert(com.farmeraccounts.data.local.db.entity.PaymentEntity(id = "p1", customerId = "c1", workEntryId = "w1", amountPaise = 20000L, paymentDate = 2L, paymentMethod = "CASH"))

            val useCase = com.farmeraccounts.domain.usecase.GetCustomerLedgerUseCase(
                CustomerRepositoryImpl(db),
                WorkRepositoryImpl(db),
                PaymentRepositoryImpl(db),
                database = db
            )
            val ledger = useCase("c1")
            assertEquals(30000L, ledger.balance.outstandingPaise)
            assertEquals(2, ledger.entries.size)
        } finally { db.close() }
    }

}
