package com.farmeraccounts.data.sync

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.farmeraccounts.data.farm.ExpenseDetailsEntity
import com.farmeraccounts.data.farm.ExpenseEventEntity
import com.farmeraccounts.data.farm.ExpensePaymentAllocationEntity
import com.farmeraccounts.data.farm.FarmRepository
import com.farmeraccounts.data.local.db.AppDatabase
import com.farmeraccounts.data.local.db.entity.ConflictEntity
import com.farmeraccounts.data.local.db.entity.DeletedLogEntity
import com.farmeraccounts.data.local.db.entity.ExpenseEntity
import com.farmeraccounts.data.local.db.entity.OutboxEntity
import com.farmeraccounts.data.local.db.entity.SyncInboxEntity
import com.farmeraccounts.data.local.db.entity.SyncVersionEntity
import com.farmeraccounts.data.local.db.entity.TractorEntity
import com.farmeraccounts.data.remote.dto.CustomerDto
import com.farmeraccounts.data.remote.dto.ExpenseDto
import com.farmeraccounts.data.remote.mapper.toDto
import com.farmeraccounts.data.repository.enqueueLedgerMutation
import com.farmeraccounts.domain.farm.BillAllocation
import com.farmeraccounts.domain.farm.CostClass
import com.farmeraccounts.domain.farm.CreateBillCommand
import com.farmeraccounts.domain.farm.ExpensePurpose
import com.farmeraccounts.domain.model.ExpenseCategory
import com.farmeraccounts.domain.model.MutationContext
import com.farmeraccounts.domain.model.PaymentMethod
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
class SyncArchitectureFixesTest {
    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private val json = Json { encodeDefaults = true }

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun teardown() {
        db.close()
    }

    @Test
    fun `FarmRebaseReviewContent cloud skips allocation sum check for deleted bills`() {
        val snapshot = buildJsonObject {
            put("expense", buildJsonObject {
                put("id", "b1")
                put("amount_paise", 5000L)
                put("is_deleted", true)
            })
            put("details", buildJsonObject {
                put("id", "b1")
                put("is_deleted", true)
            })
            put("events", buildJsonArray {})
            put("allocations", buildJsonArray {
                add(buildJsonObject {
                    put("id", "a1")
                    put("purpose", "TRACTOR_BUSINESS")
                    put("amount_paise", 5000L)
                    put("archived", false)
                    put("is_deleted", true)
                })
            })
        }
        val summary = FarmRebaseReviewContent.cloud(snapshot)
        assertEquals(5000L, summary.costPaise)
        assertEquals(1, summary.allocations.size)
    }

    @Test
    fun `VersionedHydrationManager defers child groups whose parent FK is in blockedIds and keeps REMOTE_DELETED_CONFLICT inbox unapplied`() = runTest {
        val ownerId = "owner-1"
        val billId = UUID.randomUUID().toString()
        val eventId = UUID.randomUUID().toString()

        db.expenseDao().insert(ExpenseEntity(id = billId, tractorId = null, category = "FUEL", amountPaise = 1000L, expenseDate = 1_794_360_600_000L, version = 1L))
        db.syncVersionDao().set(SyncVersionEntity("EXPENSE", billId, 1L))
        db.enqueueLedgerMutation(OutboxEntity(entityType = "EXPENSE", entityId = billId, operationType = "UPDATE"), UUID.randomUUID().toString())

        val expenseDto = ExpenseDto(
            id = billId, ownerId = ownerId, tractorId = null, category = "FUEL",
            amountPaise = 1000L, expenseDate = "2026-11-11T04:30:00+00:00",
            notes = null, createdAt = "2026-11-11T04:30:00+00:00", updatedAt = "2026-11-11T05:00:00+00:00",
            version = 2L, isDeleted = true
        )
        val group1 = buildJsonObject {
            put("group_id", "g1")
            put("sequence_id", 1L)
            put("records", buildJsonArray {
                add(buildJsonObject {
                    put("table_name", "expenses")
                    put("payload", json.encodeToJsonElement(expenseDto))
                })
            })
        }
        val group2 = buildJsonObject {
            put("group_id", "g2")
            put("sequence_id", 2L)
            put("records", buildJsonArray {
                add(buildJsonObject {
                    put("table_name", "expense_events")
                    put("payload", buildJsonObject {
                        put("id", eventId)
                        put("owner_id", ownerId)
                        put("expense_id", billId)
                        put("event_type", "PAYMENT")
                        put("amount_paise", 1000L)
                        put("event_date", "2026-11-11T04:30:00+00:00")
                        put("created_at", "2026-11-11T04:30:00+00:00")
                        put("updated_at", "2026-11-11T04:30:00+00:00")
                        put("version", 1L)
                        put("is_deleted", false)
                    })
                })
            })
        }
        val page = buildJsonObject {
            put("generation", "ledger-v2-20261116")
            put("watermark", 2L)
            put("next_cursor", 2L)
            put("complete", true)
            put("groups", buildJsonArray { add(group1); add(group2) })
        }

        val hydration = VersionedHydrationManager(db, null, context) { page.toString() }
        val result = hydration.hydrate(ownerId)

        assertTrue(result.skippedConflictCount > 0)
        assertFalse(db.syncInboxDao().get("g1")!!.applied)
        assertFalse(db.syncInboxDao().get("g2")!!.applied)
        assertEquals(null, db.conflictDao().get("$ownerId:GROUP:g2"))
    }

    @Test
    fun `VersionedHydrationManager accepts custom non-blank work_type up to 120 chars`() = runTest {
        val ownerId = "owner-1"
        val customerId = UUID.randomUUID().toString()
        val tractorId = UUID.randomUUID().toString()
        val workId = UUID.randomUUID().toString()
        val hydration = VersionedHydrationManager(db, null, context)

        hydration.applyRecord("customers", json.encodeToJsonElement(
            CustomerDto(customerId, ownerId, "Farmer", createdAt = "2026-11-11T04:30:00+00:00", updatedAt = "2026-11-11T04:30:00+00:00")
        ).jsonObject)
        hydration.applyRecord("tractors", json.encodeToJsonElement(
            TractorEntity(tractorId, "Big", type = "BIG").toDto(ownerId)
        ).jsonObject)
        hydration.applyRecord("work_entries", buildJsonObject {
            put("id", workId)
            put("owner_id", ownerId)
            put("customer_id", customerId)
            put("tractor_id", tractorId)
            put("work_type", "CUSTOM_ROTAVATOR_DEEP_TILL")
            put("date", "2026-11-11T04:30:00+00:00")
            put("quantity_scaled", 100L)
            put("quantity_unit", "HOUR")
            put("rate_per_unit_paise", 50000L)
            put("total_paise", 50000L)
            put("created_at", "2026-11-11T04:30:00+00:00")
            put("updated_at", "2026-11-11T04:30:00+00:00")
            put("version", 1L)
            put("is_deleted", false)
        })

        assertEquals("CUSTOM_ROTAVATOR_DEEP_TILL", db.workEntryDao().getById(workId)!!.workType)
    }

    @Test
    fun `ConflictRepository acceptCloudGroup succeeds when local group has unconfirmed child rows`() = runTest {
        val ownerId = "owner-1"
        val tractorId = UUID.randomUUID().toString()
        db.tractorDao().insert(TractorEntity(id = tractorId, displayName = "Big", type = "BIG"))

        val billId = UUID.randomUUID().toString()
        val allocId = UUID.randomUUID().toString()
        val farmRepo = FarmRepository(db)
        farmRepo.createBill(
            MutationContext(UUID.randomUUID().toString()),
            CreateBillCommand(
                id = billId,
                category = ExpenseCategory.DIESEL,
                amountPaise = 10000L,
                date = 1_794_360_600_000L,
                paidNowPaise = 0L,
                paymentMethod = null,
                costClass = CostClass.ROUTINE,
                allocations = listOf(BillAllocation(allocId, ExpensePurpose.TRACTOR_BUSINESS.name, 10000L, tractorId = tractorId))
            )
        )
        // Simulate bill creation already confirmed on cloud at version 1
        db.outboxDao().acknowledge(db.outboxDao().getUnconfirmed().map { it.sequenceId })
        db.syncVersionDao().set(SyncVersionEntity("EXPENSE", billId, 1L))
        db.syncVersionDao().set(SyncVersionEntity("EXPENSE_DETAILS", billId, 1L))
        db.syncVersionDao().set(SyncVersionEntity("EXPENSE_ALLOCATION", allocId, 1L))

        // Local phone records a payment (creates unconfirmed EXPENSE_EVENT + EXPENSE_PAYMENT_ALLOCATION + EXPENSE v2)
        farmRepo.recordPayment(MutationContext(UUID.randomUUID().toString()), billId, 4000L, 1_794_360_600_000L, PaymentMethod.CASH, 1L)
        val localEvents = db.farmDao().events(billId)
        assertEquals(1, localEvents.size)

        // Cloud meanwhile updates EXPENSE to version 2 (no local payment event on cloud)
        val cloudExpense = ExpenseDto(
            id = billId, ownerId = ownerId, tractorId = tractorId, category = "FUEL",
            amountPaise = 10000L, expenseDate = "2026-11-11T04:30:00+00:00",
            notes = "Cloud edit", createdAt = "2026-11-11T04:30:00+00:00", updatedAt = "2026-11-11T05:00:00+00:00",
            version = 2L, isDeleted = false
        )
        val inboxPayload = buildJsonObject {
            put("group_id", "cloud-g1")
            put("sequence_id", 10L)
            put("records", buildJsonArray {
                add(buildJsonObject {
                    put("table_name", "expenses")
                    put("payload", json.encodeToJsonElement(cloudExpense))
                })
            })
        }
        db.syncInboxDao().insert(SyncInboxEntity("cloud-g1", ownerId, 10L, inboxPayload.toString(), false))
        val conflictId = "$ownerId:EXPENSE:$billId"
        db.conflictDao().set(ConflictEntity(conflictId, ownerId, "EXPENSE", billId, "{}", cloudExpense.toString(), 2L, "CONCURRENT_CHANGE", false))

        ConflictRepository(context, db, null).acceptCloudGroup(conflictId, 2L, "Accept cloud version")

        assertTrue(db.conflictDao().get(conflictId)!!.resolved)
        assertTrue(db.syncInboxDao().get("cloud-g1")!!.applied)
        assertTrue(db.farmDao().events(billId).all { it.isDeleted })
        assertTrue(db.farmDao().paymentAllocations(billId).all { it.isDeleted })
        assertEquals("Cloud edit", db.expenseDao().getById(billId)!!.notes)
    }

    @Test
    fun `OutboxSyncProcessor runs immutable SOFT_DELETE before DELETED_LOG and requeues prior 23503 DELETED_LOG`() = runTest {
        val ownerId = "owner-1"
        val tractorId = UUID.randomUUID().toString()
        val logId = UUID.randomUUID().toString()
        db.tractorDao().insert(TractorEntity(id = tractorId, displayName = "Big", type = "BIG", isDeleted = true, version = 2L))
        db.deletedLogDao().insert(DeletedLogEntity(logId, "TRACTOR", tractorId, "{}", "Unused", 1_794_360_600_000L))
        db.enqueueLedgerMutation(OutboxEntity(entityType = "TRACTOR", entityId = tractorId, operationType = "SOFT_DELETE"), UUID.randomUUID().toString())
        val failedSeq = db.outboxDao().insert(
            OutboxEntity(
                entityType = "DELETED_LOG",
                entityId = logId,
                operationType = "INSERT",
                syncStatus = "FAILED",
                lastError = "ERROR: 23503 Deletion is not confirmed"
            )
        )

        val uploadedOrder = mutableListOf<String>()
        val processor = OutboxSyncProcessor(db) { item, _ ->
            uploadedOrder += "${item.entityType}:${item.operationType}"
        }
        val result = processor.processPending(ownerId)

        assertEquals(0, result.failedCount)
        assertEquals(listOf("TRACTOR:SOFT_DELETE", "DELETED_LOG:INSERT"), uploadedOrder)
        assertEquals(0, db.outboxDao().getUnconfirmedCount())
        assertTrue(db.outboxDao().getFailed().none { it.sequenceId == failedSeq })
    }

    @Test
    fun `SyncRunPreferences enrollLegacySeeds creates immutable_operations and skips confirmed tractors`() = runTest {
        val prefs = SyncRunPreferences(context, db)
        db.tractorDao().insert(TractorEntity(id = AppDatabase.SEED_TRACTOR_BIG_ID, displayName = "Big", type = "BIG", version = 1L))
        db.tractorDao().insert(TractorEntity(id = AppDatabase.SEED_TRACTOR_MINI_ID, displayName = "Mini", type = "MINI", version = 2L))

        prefs.enrollLegacySeeds(db)

        val unconfirmed = db.outboxDao().getUnconfirmed()
        assertEquals(listOf(AppDatabase.SEED_TRACTOR_BIG_ID), unconfirmed.map { it.entityId })
        val imm = db.immutableOperationDao().getAll()
        assertEquals(1, imm.size)
        assertEquals(AppDatabase.SEED_TRACTOR_BIG_ID, imm.single().entityId)
    }
}
