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

}
