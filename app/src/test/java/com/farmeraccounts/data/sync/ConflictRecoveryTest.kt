package com.farmeraccounts.data.sync

import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.farmeraccounts.data.local.db.AppDatabase
import com.farmeraccounts.data.local.db.entity.*
import com.farmeraccounts.data.repository.enqueueLedgerMutation
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ConflictRecoveryTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private fun db() = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
    private fun customer(id: String, name: String) = buildJsonObject {
        put("id",id); put("owner_id","owner"); put("name",name)
        put("created_at","2026-11-16T00:00:00Z"); put("updated_at","2026-11-16T00:00:00Z")
        put("version",1); put("is_deleted",false)
    }
    private fun group(id: String, rows: List<Pair<String, JsonObject>>) = buildJsonObject {
        put("group_id",id); put("sequence_id",1)
        put("records",buildJsonArray { rows.forEach { (table,payload) -> add(buildJsonObject {
            put("table_name",table); put("record_id",payload.getValue("id")); put("operation","UPDATE"); put("payload",payload)
        }) } })
    }.toString()

    @Test fun `unsupported group retry keeps immutable evidence and cannot claim application`() = runBlocking {
        val db = db()
        try {
            val raw = group("g", listOf("future_table" to customer("a","Future")))
            db.syncInboxDao().insert(SyncInboxEntity("g","owner",1,raw,false))
            db.conflictDao().insert(ConflictEntity("owner:GROUP:g","owner","GROUP","g","null",raw,0,"UNSUPPORTED_OR_INVALID_CLOUD_GROUP",false))
            try { ConflictRepository(context,db,null).retryQuarantined("owner:GROUP:g"); fail("Unknown group must remain quarantined") }
            catch (_: IllegalStateException) { }
            assertEquals(raw,db.syncInboxDao().get("g")!!.payloadJson)
            assertFalse(db.syncInboxDao().get("g")!!.applied)
            assertFalse(db.conflictDao().get("owner:GROUP:g")!!.resolved)
        } finally { db.close() }
    }

    @Test fun `accepting a complete group preserves immutable local intent and applies every cloud member`() = runBlocking {
        val db = db()
        try {
            db.withTransaction {
                for (id in listOf("a","b")) {
                    db.customerDao().insert(CustomerEntity(id=id,name="Local $id"))
                    db.enqueueLedgerMutation(OutboxEntity(entityType="CUSTOMER",entityId=id,operationType="INSERT"),groupId="local-group")
                }
            }
            val remoteA = customer("a","Cloud A")
            val raw = group("g", listOf("customers" to remoteA, "customers" to customer("b","Cloud B")))
            db.syncInboxDao().insert(SyncInboxEntity("g","owner",1,raw,false))
            db.conflictDao().insert(ConflictEntity("owner:CUSTOMER:a","owner","CUSTOMER","a","null",remoteA.toString(),1,"CONCURRENT_CHANGE",false))
            ConflictRepository(context,db,null).acceptCloudGroup("owner:CUSTOMER:a",1,"Reviewed together")
            assertEquals("Cloud A",db.customerDao().getById("a")!!.name)
            assertEquals("Cloud B",db.customerDao().getById("b")!!.name)
            assertEquals(2,db.immutableOperationDao().getAll().size)
            assertTrue(db.syncInboxDao().get("g")!!.applied)
            assertTrue(db.conflictDao().get("owner:CUSTOMER:a")!!.resolved)
            assertTrue(db.outboxDao().getUnconfirmed().none { it.entityType == "CUSTOMER" })
        } finally { db.close() }
    }
}
