package com.farmeraccounts.data.farm

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.farmeraccounts.data.local.db.AppDatabase
import com.farmeraccounts.data.local.db.entity.SyncCheckpointEntity
import com.farmeraccounts.data.local.db.entity.SyncInboxEntity
import com.farmeraccounts.data.local.db.entity.TractorEntity
import com.farmeraccounts.domain.farm.BillAllocation
import com.farmeraccounts.domain.farm.CostClass
import com.farmeraccounts.domain.farm.CreateBillCommand
import com.farmeraccounts.domain.farm.ExpensePurpose
import com.farmeraccounts.domain.model.ExpenseCategory
import com.farmeraccounts.domain.model.MutationContext
import com.farmeraccounts.domain.model.PaymentMethod
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class FarmSoftDeleteAndHydrationTest {
    private lateinit var db: AppDatabase
    private lateinit var repo: FarmRepository

    @Before
    fun setup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = FarmRepository(db)
    }

    @After
    fun teardown() {
        db.close()
    }

    @Test
    fun `softDeleteBill tombstones routine bill without payments or adjustments`() = runTest {
        val tractorId = UUID.randomUUID().toString()
        db.tractorDao().insert(TractorEntity(id = tractorId, displayName = "Big", type = "BIG"))

        val billId = UUID.randomUUID().toString()
        val allocId = UUID.randomUUID().toString()
        repo.createBill(
            MutationContext(UUID.randomUUID().toString()),
            CreateBillCommand(
                id = billId,
                category = ExpenseCategory.DIESEL,
                amountPaise = 10000L,
                date = 1_794_360_600_000L,
                paidNowPaise = 0L,
                paymentMethod = null,
                costClass = CostClass.ROUTINE,
                allocations = listOf(
                    BillAllocation(allocId, ExpensePurpose.TRACTOR_BUSINESS.name, 10000L, tractorId = tractorId)
                )
            )
        )

        repo.softDeleteBill(MutationContext(UUID.randomUUID().toString()), billId, "Entered by mistake")

        val deletedExpense = db.expenseDao().getByIdIncludeDeleted(billId)
        assertNotNull(deletedExpense)
        assertTrue(deletedExpense!!.isDeleted)
        assertTrue(db.farmDao().details(billId)!!.isDeleted)
        assertTrue(db.farmDao().allocations(billId).all { it.isDeleted })
        assertNotNull(db.deletedLogDao().getLatestForEntity("EXPENSE", billId))
        val ops = db.immutableOperationDao().getAll().filter { it.operation == "DELETE" }
        assertEquals(setOf("EXPENSE", "EXPENSE_DETAILS", "EXPENSE_ALLOCATION"), ops.map { it.entityType }.toSet())
    }

    @Test
    fun `softDeleteBill rejects non-routine bills and bills with payments`() = runTest {
        val tractorId = UUID.randomUUID().toString()
        db.tractorDao().insert(TractorEntity(id = tractorId, displayName = "Big", type = "BIG"))

        val capitalBillId = UUID.randomUUID().toString()
        repo.createBill(
            MutationContext(UUID.randomUUID().toString()),
            CreateBillCommand(
                id = capitalBillId,
                category = ExpenseCategory.REPAIRS,
                amountPaise = 5000L,
                date = 1_794_360_600_000L,
                paidNowPaise = 0L,
                paymentMethod = null,
                costClass = CostClass.IMPROVEMENT,
                allocations = listOf(
                    BillAllocation(UUID.randomUUID().toString(), ExpensePurpose.TRACTOR_BUSINESS.name, 5000L, tractorId = tractorId)
                )
            )
        )

        val capError = runCatching {
            repo.softDeleteBill(MutationContext(UUID.randomUUID().toString()), capitalBillId, "Wrong entry")
        }.exceptionOrNull()
        assertTrue(capError is IllegalStateException)

        val paidBillId = UUID.randomUUID().toString()
        repo.createBill(
            MutationContext(UUID.randomUUID().toString()),
            CreateBillCommand(
                id = paidBillId,
                category = ExpenseCategory.DIESEL,
                amountPaise = 5000L,
                date = 1_794_360_600_000L,
                paidNowPaise = 5000L,
                paymentMethod = PaymentMethod.CASH,
                costClass = CostClass.ROUTINE,
                allocations = listOf(
                    BillAllocation(UUID.randomUUID().toString(), ExpensePurpose.TRACTOR_BUSINESS.name, 5000L, tractorId = tractorId)
                )
            )
        )

        val paidError = runCatching {
            repo.softDeleteBill(MutationContext(UUID.randomUUID().toString()), paidBillId, "Wrong entry")
        }.exceptionOrNull()
        assertTrue(paidError is IllegalStateException)
    }

    @Test
    fun `observeBills filters incomplete bills while hydration is restoring`() = runTest {
        val expenseId = UUID.randomUUID().toString()
        db.expenseDao().insert(
            com.farmeraccounts.data.local.db.entity.ExpenseEntity(
                id = expenseId,
                tractorId = null,
                category = "FUEL",
                amountPaise = 10000L,
                expenseDate = 1_794_360_600_000L
            )
        )
        db.syncCheckpointDao().set(SyncCheckpointEntity("owner-1", 1L, "IN_PROGRESS", 2L, 0L))
        db.syncInboxDao().insert(SyncInboxEntity("g1", "owner-1", 1L, "{}", false))

        val bills = repo.observeBills().first()
        assertTrue(bills.isEmpty())
        val snapshots = repo.observeFarmSnapshots().first()
        assertTrue(snapshots.isEmpty())
        val summary = repo.getBill(expenseId)
        assertEquals(expenseId, summary.id)
    }
}
