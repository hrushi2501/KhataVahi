package com.farmeraccounts.data.farm

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.farmeraccounts.data.local.db.AppDatabase
import com.farmeraccounts.data.local.db.entity.ExpenseEntity
import com.farmeraccounts.data.local.db.entity.OutboxEntity
import com.farmeraccounts.data.local.db.entity.TractorEntity
import com.farmeraccounts.domain.farm.*
import com.farmeraccounts.domain.model.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FarmAccountingIntegrationTest {
    private fun action() = MutationContext(UUID.randomUUID().toString())
    private fun uuid() = UUID.randomUUID().toString()
    private fun db() = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).allowMainThreadQueries().build()

    @Test fun `partial bill payments are atomic and preserve expense outbox group`() = runBlocking {
        val db = db()
        try {
            val repo = FarmRepository(db)
            val id = uuid(); val allocation = BillAllocation(uuid(),"OWN_FARM",300_000)
            val command = CreateBillCommand(id,ExpenseCategory.OTHER,300_000,1_700_000_000_000,listOf(allocation),100_000)
            val firstAction = action()
            val first = repo.createBill(firstAction, command)
            assertEquals(300_000L, first.effectiveCostPaise)
            assertEquals(100_000L, first.paidPaise)
            assertEquals(200_000L, first.payablePaise)
            assertEquals(first, repo.createBill(firstAction, command))
            val operations = db.immutableOperationDao().getAll().filter { it.groupId == firstAction.actionId }
            assertEquals(setOf("EXPENSE","EXPENSE_DETAILS","EXPENSE_ALLOCATION","EXPENSE_EVENT","EXPENSE_PAYMENT_ALLOCATION"),operations.map { it.entityType }.toSet())
            val paymentAction = action()
            val paid = repo.recordPayment(paymentAction,id,200_000,1_700_100_000_000,PaymentMethod.CASH,first.version)
            assertEquals(300_000L,paid.effectiveCostPaise)
            assertEquals(300_000L,paid.paidPaise)
            assertEquals(0L,paid.payablePaise)
            assertEquals(paid,repo.recordPayment(paymentAction,id,200_000,1_700_100_000_000,PaymentMethod.CASH,first.version))
            val eventsBefore = db.farmDao().events(id).size
            try { repo.recordPayment(action(),id,1,1_700_100_000_000,null,paid.version); fail("overpayment accepted") } catch (_: IllegalArgumentException) { }
            assertEquals(eventsBefore,db.farmDao().events(id).size)
        } finally { db.close() }
    }

    @Test fun `shared bill partial payment and reversal preserve exact allocation`() = runBlocking {
        val db=db()
        try {
            val repo=FarmRepository(db); val id=uuid(); val tractor=uuid(); val farm=uuid()
            val lines=listOf(BillAllocation(tractor,"TRACTOR_BUSINESS",120_000), BillAllocation(farm,"OWN_FARM",80_000))
            val initial=repo.createBill(action(),CreateBillCommand(id,ExpenseCategory.DIESEL,200_000,1_700_000_000_000,lines,50_000))
            val payment=db.farmDao().events(id).single()
            val distribution=db.farmDao().eventAllocations(payment.id).associate { it.allocationId to it.amountPaise }
            assertEquals(30_000L,distribution[tractor]); assertEquals(20_000L,distribution[farm])
            val initialSnapshot=repo.observeFarmSnapshots().first().single()
            assertEquals(80_000L,initialSnapshot.farmCostPaise)
            assertEquals(20_000L,initialSnapshot.farmPaidPaise)
            assertEquals(30_000L,initialSnapshot.paidByAllocation[tractor])
            assertEquals(20_000L,initialSnapshot.paidByAllocation[farm])
            val refunded=repo.adjustBill(action(),AdjustBillCommand(id,initial.version,ExpenseEventType.CASH_REFUND,20_000,1_700_100_000_000,"Returned",payment.id))
            assertEquals(30_000L,refunded.paidPaise); assertEquals(170_000L,refunded.payablePaise)
            val final=repo.recordPayment(action(),id,170_000,1_700_200_000_000,PaymentMethod.CASH,refunded.version)
            assertEquals(200_000L,final.paidPaise)
            val all=db.farmDao().paymentAllocations(id).groupBy { it.allocationId }.mapValues { (_,rows)->rows.sumOf { it.amountPaise } }
            assertEquals(120_000L,all[tractor]); assertEquals(80_000L,all[farm])
            val snapshot=repo.observeFarmSnapshots().first().single()
            assertEquals(80_000L,snapshot.farmCostPaise)
            assertEquals(80_000L,snapshot.farmPaidPaise)
            db.farmDao().insertPaymentAllocation(ExpensePaymentAllocationEntity(uuid(), payment.id, farm, 1L))
            try {
                repo.observeFarmSnapshots().first()
                fail("Invalid farm attribution should be rejected")
            } catch (_: IllegalStateException) { }
        } finally { db.close() }
    }

    @Test fun `cumulative refunds cannot exceed the referenced payment after later payments`() = runBlocking {
        val db=db()
        try {
            val repo=FarmRepository(db); val id=uuid(); val allocation=uuid(); val paidDate=1_700_000_000_000L
            val initial=repo.createBill(action(),CreateBillCommand(
                id,ExpenseCategory.OTHER,100_000,paidDate,
                listOf(BillAllocation(allocation,"OWN_FARM",100_000)),50_000
            ))
            val originalPayment=db.farmDao().events(id).single()
            val firstRefund=repo.adjustBill(action(),AdjustBillCommand(
                id,initial.version,ExpenseEventType.CASH_REFUND,20_000,paidDate+1,"Partial refund",originalPayment.id
            ))
            val laterPayment=repo.recordPayment(action(),id,50_000,paidDate+2,PaymentMethod.CASH,firstRefund.version)
            assertEquals(80_000L,laterPayment.paidPaise)
            val eventCount=db.farmDao().events(id).size
            try {
                repo.adjustBill(action(),AdjustBillCommand(
                    id,laterPayment.version,ExpenseEventType.CASH_REFUND,30_001,paidDate+3,"Excess cumulative refund",originalPayment.id
                ))
                fail("Cumulative refund exceeded the original payment")
            } catch (_: IllegalArgumentException) { }
            assertEquals(laterPayment,repo.getBill(id))
            assertEquals(eventCount,db.farmDao().events(id).size)
        } finally { db.close() }
    }
    @Test fun `purpose correction archives old allocation and retains payment evidence`() = runBlocking {
        val db=db()
        try {
            val repo=FarmRepository(db); val id=uuid(); val oldId=uuid(); val newId=uuid()
            val initial=repo.createBill(action(),CreateBillCommand(id,ExpenseCategory.DIESEL,200_000,1_700_000_000_000,
                listOf(BillAllocation(oldId,"TRACTOR_BUSINESS",200_000)),50_000))
            val payment=db.farmDao().events(id).single()
            val corrected=repo.adjustBill(action(),AdjustBillCommand(id,initial.version,
                ExpenseEventType.ALLOCATION_RECLASSIFICATION,200_000,1_700_100_000_000,"Correct purpose",null,
                listOf(BillAllocation(newId,"OWN_FARM",200_000))))
            assertEquals(50_000L,corrected.paidPaise)
            assertTrue(db.farmDao().allocations(id).single { it.id == oldId }.archived)
            assertEquals(50_000L,db.farmDao().eventAllocations(payment.id).single().amountPaise)
            assertEquals(oldId,db.farmDao().eventAllocations(payment.id).single().allocationId)
            val snapshot=repo.observeFarmSnapshots().first().single()
            assertEquals(200_000L,snapshot.farmCostPaise)
            assertEquals(50_000L,snapshot.farmPaidPaise)
        } finally { db.close() }
    }

    @Test fun `legacy farm expense conversion preserves parent identity and never infers payment`() = runBlocking {
        val db=db()
        try {
            val repo=FarmRepository(db); val id=uuid(); val now=1_700_000_000_000L
            val legacy=ExpenseEntity(id,null,ExpenseCategory.DIESEL.name,12_345,now,"Old receipt",now,now,1,false)
            db.expenseDao().insert(legacy)
            val oldSequence=db.outboxDao().insert(OutboxEntity(entityType="EXPENSE",entityId=id,operationType="INSERT",createdAt=now,syncStatus="FAILED",lastError="PROTOCOL_UPGRADE_REQUIRED"))
            val context=MutationContext(uuid())
            val command=LegacyExpenseConversionCommand(
                expenseId=id,ownerId=uuid(),originalRequestId=uuid(),frozenPayloadSha256="a".repeat(64),
                expectedCloudVersion=null,purpose=LegacyExpensePurpose.OWN_FARM,costClass=CostClass.IMPROVEMENT,
                tractorId=null,tractorSharePaise=0L,paidNowPaise=0L,paymentMethod=null,reason="Verified against backup and cloud"
            )
            var validations=0
            val converted=repo.convertLegacyExpense(context,command) { row ->
                validations++; assertEquals(legacy,row)
            }
            assertEquals(id,converted.id); assertEquals(12_345L,converted.originalCostPaise)
            assertEquals(12_345L,converted.effectiveCostPaise); assertEquals(0L,converted.paidPaise)
            assertEquals(12_345L,converted.payablePaise); assertEquals("IMPROVEMENT",converted.costClass)
            assertEquals(1,converted.allocations.size); assertEquals("OWN_FARM",converted.allocations.single().purpose)
            assertTrue(db.farmDao().events(id).isEmpty())
            assertEquals(5L,db.outboxDao().getUnconfirmedCount().toLong()) // old v1 row, conversion group, and audit row
            assertEquals("FAILED",db.outboxDao().getUnconfirmed().single { it.sequenceId == oldSequence }.syncStatus)
            val operations=db.immutableOperationDao().getAll().filter { it.groupId==context.actionId }
            assertEquals(setOf("EXPENSE","EXPENSE_DETAILS","EXPENSE_ALLOCATION"),operations.map { it.entityType }.toSet())
            assertEquals(converted,repo.convertLegacyExpense(context,command) { error("Idempotent retry must use its receipt") })
            assertEquals(1,validations)
            assertEquals(1,db.farmDao().allocations(id).size)
            assertTrue(db.farmDao().events(id).isEmpty())
        } finally { db.close() }
    }

    @Test fun `legacy shared expense conversion records only explicitly reviewed cash`() = runBlocking {
        val db=db()
        try {
            val repo=FarmRepository(db); val id=uuid(); val tractorId=uuid(); val now=1_700_000_000_000L
            db.tractorDao().insert(TractorEntity(tractorId,"Test tractor",type="LARGE"))
            val legacy=ExpenseEntity(id,tractorId,ExpenseCategory.REPAIRS.name,12_345,now,null,now,now,4,false)
            db.expenseDao().insert(legacy)
            val context=MutationContext(uuid())
            val command=LegacyExpenseConversionCommand(
                expenseId=id,ownerId=uuid(),originalRequestId=uuid(),frozenPayloadSha256="b".repeat(64),
                expectedCloudVersion=3L,purpose=LegacyExpensePurpose.SHARED,costClass=CostClass.ROUTINE,
                tractorId=tractorId,tractorSharePaise=5_000L,paidNowPaise=2_345L,paymentMethod=PaymentMethod.ONLINE_UPI,
                paymentDate=1_700_300_000_000L,
                reason="Owner confirmed the shared split and UPI receipt"
            )
            val converted=repo.convertLegacyExpense(context,command) { assertEquals(legacy,it) }
            assertEquals(4L,converted.version)
            assertEquals(2_345L,converted.paidPaise)
            assertEquals(10_000L,converted.payablePaise)
            assertEquals(mapOf("TRACTOR_BUSINESS" to 5_000L,"OWN_FARM" to 7_345L),converted.allocations.associate { it.purpose to it.amountPaise })
            val payment=db.farmDao().events(id).single()
            assertEquals("PAYMENT",payment.eventType); assertEquals(2_345L,payment.amountPaise)
            assertEquals(1_700_300_000_000L,payment.eventDate)
            assertEquals("ONLINE_UPI",payment.paymentMethod); assertEquals("LEGACY_OWNER_REVIEW_V1",payment.provenance)
            val distributed=db.farmDao().eventAllocations(payment.id).associate { it.allocationId to it.amountPaise }
            assertEquals(2_345L,distributed.values.sum())
            assertEquals(4L,db.expenseDao().getById(id)?.version)
            assertEquals("LEGACY_PROTOCOL_CONVERSION",db.auditLogDao().getLatestForEntity("EXPENSE",id)?.action)
            val conversionAudit = requireNotNull(db.auditLogDao().getLatestForEntity("EXPENSE",id))
            assertEquals(1_700_300_000_000L,Json.parseToJsonElement(requireNotNull(conversionAudit.details)).jsonObject
                .getValue("payment_date").jsonPrimitive.long)
        } finally { db.close() }
    }

    @Test fun `legacy expense conversion rejects missing settlement date and leaves no partial rows`() = runBlocking {
        val db=db()
        try {
            val id=uuid(); val now=1_700_000_000_000L
            val legacy=ExpenseEntity(id,null,ExpenseCategory.OTHER.name,1_000,now,null,now,now,1,false)
            db.expenseDao().insert(legacy)
            val command=LegacyExpenseConversionCommand(
                expenseId=id,ownerId=uuid(),originalRequestId=uuid(),frozenPayloadSha256="c".repeat(64),
                expectedCloudVersion=null,purpose=LegacyExpensePurpose.OWN_FARM,costClass=CostClass.ROUTINE,
                tractorId=null,tractorSharePaise=0L,paidNowPaise=300L,paymentMethod=PaymentMethod.CASH,reason="Checked"
            )
            try { FarmRepository(db).convertLegacyExpense(action(),command) {}; fail("Missing payment date accepted") }
            catch (_: IllegalArgumentException) { }
            assertEquals(legacy,db.expenseDao().getByIdIncludeDeleted(id))
            assertNull(db.farmDao().details(id)); assertTrue(db.farmDao().allocations(id).isEmpty())
            assertTrue(db.farmDao().events(id).isEmpty()); assertTrue(db.immutableOperationDao().getAll().isEmpty())
        } finally { db.close() }
    }

}
