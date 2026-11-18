package com.farmeraccounts.data.sync

import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.farmeraccounts.data.local.db.AppDatabase
import com.farmeraccounts.data.local.db.entity.CustomerEntity
import com.farmeraccounts.data.local.db.entity.OutboxEntity
import com.farmeraccounts.data.local.db.entity.SyncCheckpointEntity
import com.farmeraccounts.data.repository.enqueueLedgerMutation
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
class VersionedSyncTest {
    private fun database()=Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(),AppDatabase::class.java).build()

    @Test fun `ordered immutable edits replay the original frozen batch after response loss`()=runBlocking {
        val db=database()
        try {
            db.withTransaction {
                db.customerDao().insert(CustomerEntity(id="c1",name="Original",createdAt=1,updatedAt=1))
                db.enqueueLedgerMutation(OutboxEntity(entityType="CUSTOMER",entityId="c1",operationType="INSERT"))
            }
            val submissions=mutableListOf<JsonObject>()
            val receipts=mutableMapOf<String,String>()
            val submit:suspend(JsonObject)->String={ params ->
                submissions+=params
                val request=params.getValue("p_request_id").jsonPrimitive.content
                val receipt=receipts.getOrPut(request) {
                    buildJsonObject {
                        put("request_id",request);put("protocol_version",2)
                        put("changes",buildJsonArray {
                            for(change in params.getValue("p_envelope").jsonObject.getValue("changes").jsonArray) {
                                val c=change.jsonObject
                                add(buildJsonObject {
                                    put("entity_type",c.getValue("entity_type"));put("entity_id",c.getValue("entity_id"));put("event_id",c.getValue("event_id"))
                                    put("version",(c["expected_version"]?.jsonPrimitive?.longOrNull ?: 0L)+1)
                                })
                            }
                        })
                    }.toString()
                }
                if(submissions.size==1) throw IOException("Lost committed response")
                receipt
            }
            val processor=OutboxSyncProcessor(db,submit)
            assertTrue(processor.processPending("owner").failedCount>0)
            db.withTransaction {
                db.customerDao().update(db.customerDao().getById("c1")!!.copy(name="Later",version=2,updatedAt=2))
                db.enqueueLedgerMutation(OutboxEntity(entityType="CUSTOMER",entityId="c1",operationType="UPDATE"),reason="Name corrected")
            }
            assertEquals(0,processor.processPending("owner").failedCount)
            assertEquals(submissions[0],submissions[1])
            val second=submissions[2].getValue("p_envelope").jsonObject.getValue("changes").jsonArray.single().jsonObject
            assertEquals(1L,second.getValue("expected_version").jsonPrimitive.long)
            assertEquals("Later",second.getValue("payload").jsonObject.getValue("name").jsonPrimitive.content)
            assertEquals(2,db.immutableOperationDao().getAll().size)
            assertEquals(0,db.outboxDao().getUnconfirmedCount())
            assertEquals(2L,db.syncVersionDao().get("CUSTOMER","c1"))
        }finally{db.close()}
    }

    @Test fun `new stream keeps legacy cursor and atomically commits inbox plus checkpoint`()=runBlocking {
        val db=database()
        try {
            db.syncCheckpointDao().set(SyncCheckpointEntity("owner",999,"COMPLETE",999,1))
            val fetch:suspend(JsonObject)->String={params->
                assertEquals(0L,params.getValue("p_after").jsonPrimitive.long)
                page("customers",customerPayload("c1","Cloud"))
            }
            val manager=VersionedHydrationManager(db,null,ApplicationProvider.getApplicationContext(),fetch)
            val result=manager.hydrate("owner")
            assertEquals(1,result.appliedCount)
            assertEquals("Cloud",db.customerDao().getById("c1")?.name)
            assertEquals(999L,db.syncCheckpointDao().get("owner:legacy-v1")?.cursor)
            assertEquals("COMPLETE",db.syncCheckpointDao().get("owner")?.state)
            assertTrue(db.syncInboxDao().getAll().single().applied)
        }finally{db.close()}
    }

    @Test fun `unsupported group stays in durable inbox with review state`()=runBlocking {
        val db=database()
        try {
            val fetch:suspend(JsonObject)->String={page("future_table",customerPayload("c1","Unknown"))}
            val manager=VersionedHydrationManager(db,null,ApplicationProvider.getApplicationContext(),fetch)
            val result=manager.hydrate("owner")
            assertTrue(result.skippedConflictCount>0)
            assertNull(db.customerDao().getById("c1"))
            assertFalse(db.syncInboxDao().getAll().single().applied)
            assertEquals("REQUIRES_REVIEW",db.syncCheckpointDao().get("owner")?.state)
            assertEquals(1L,db.syncCheckpointDao().get("owner")?.cursor)
        }finally{db.close()}
    }

    private fun customerPayload(id:String,name:String)=buildJsonObject {
        put("id",id);put("owner_id","owner");put("name",name)
        put("nickname",JsonNull);put("father_name",JsonNull);put("village",JsonNull);put("phone",JsonNull)
        put("created_at","2026-11-16T00:00:00Z");put("updated_at","2026-11-16T00:00:00Z");put("version",1);put("is_deleted",false)
    }
    private fun page(table:String,payload:JsonObject)=buildJsonObject {
        put("generation","ledger-v2-20261116");put("watermark",1);put("next_cursor",1);put("complete",true)
        put("groups",buildJsonArray { add(buildJsonObject {
            put("sequence_id",1);put("group_id","group-1")
            put("records",buildJsonArray { add(buildJsonObject {
                put("table_name",table);put("record_id",payload.getValue("id"));put("operation","INSERT");put("payload",payload)
            }) })
        }) })
    }.toString()
}
