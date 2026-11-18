package com.farmeraccounts.data.sync

import com.farmeraccounts.data.local.db.entity.ConflictEntity
import com.farmeraccounts.data.local.db.entity.UploadAttemptEntity
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class LegacyProtocolReplacementTest {
    private fun request(type: String = "CUSTOMER", version: Long? = null, deleted: Boolean = false): UploadAttemptEntity {
        val params = buildJsonObject {
            put("p_request_id","old-request"); put("p_entity_type",type); put("p_entity_id","record")
            put("p_expected_version",version?.let(::JsonPrimitive) ?: JsonNull)
            put("p_payload",buildJsonObject {
                put("id","record"); put("owner_id","owner"); put("name","Saved name")
                put("is_deleted",deleted); put("version",version?.plus(1) ?: 1)
            })
        }.toString()
        return UploadAttemptEntity("old-request",type,"record",params,version,1,"[7]")
    }
    private fun conflict(attempt: UploadAttemptEntity, copyJson: String = attempt.payloadJson) =
        ConflictEntity("owner:LEGACY_PROTOCOL:${attempt.requestId}","owner","LEGACY_PROTOCOL",attempt.requestId,
            copyJson,"null",0,"PROTOCOL_UPGRADE_REQUIRED",false)

    @Test fun `exact reviewed create becomes v2 insert and preserves payload identity`() {
        val attempt = request()
        val plan = LegacyProtocolReplacementPolicy.plan(conflict(attempt),attempt,"owner",null,"Reviewed against cloud and backup")
        assertEquals("CUSTOMER",plan.entityType)
        assertEquals("record",plan.entityId)
        assertEquals("INSERT",plan.operationType)
        assertEquals("owner",plan.payload.getValue("owner_id").jsonPrimitive.content)
        assertEquals(listOf(7L),plan.originalSequences)
        assertEquals("Reviewed against cloud and backup",plan.reviewedReason)
    }

    @Test fun `existing version becomes a reasoned update and deletion requires confirmed row`() {
        val updated = request(version=3)
        assertEquals("UPDATE",LegacyProtocolReplacementPolicy.plan(conflict(updated),updated,"owner",3,"Corrected after checking receipt").operationType)
        val deleted = request(version=3,deleted=true)
        assertEquals("SOFT_DELETE",LegacyProtocolReplacementPolicy.plan(conflict(deleted),deleted,"owner",3,"Deleted by owner after review").operationType)
        fails { LegacyProtocolReplacementPolicy.plan(conflict(request(deleted=true)),request(deleted=true),"owner",null,"Reviewed") }
    }

    @Test fun `farm expense conversion is refused because legacy payload lacks farm decisions`() {
        val attempt = request(type="EXPENSE")
        fails { LegacyProtocolReplacementPolicy.plan(conflict(attempt),attempt,"owner",null,"Reviewed") }
    }

    @Test fun `changed envelope identity owner or cloud version cannot be converted`() {
        val attempt = request(version=2)
        fails { LegacyProtocolReplacementPolicy.plan(conflict(attempt),attempt,"owner",3,"Reviewed") }
        fails { LegacyProtocolReplacementPolicy.plan(conflict(attempt,attempt.payloadJson + " "),attempt,"owner",2,"Reviewed") }
        val wrongOwner = request()
        fails { LegacyProtocolReplacementPolicy.plan(conflict(wrongOwner),wrongOwner,"another-owner",null,"Reviewed") }
    }

    @Test fun `only exact unresolved protocol rejection qualifies for safe hydration skip`() {
        val attempt = request()
        assertTrue(LegacyProtocolReplacementPolicy.isDefinitivelyRejected(conflict(attempt),attempt,"owner"))
        assertFalse(LegacyProtocolReplacementPolicy.isDefinitivelyRejected(conflict(attempt).copy(reason="TIMEOUT"),attempt,"owner"))
        assertFalse(LegacyProtocolReplacementPolicy.isDefinitivelyRejected(conflict(attempt).copy(resolved=true),attempt,"owner"))
        assertFalse(LegacyProtocolReplacementPolicy.isDefinitivelyRejected(conflict(attempt).copy(localJson="{}"),attempt,"owner"))
    }

    private fun fails(block: () -> Unit) {
        try { block(); fail("Invalid or underspecified legacy request must fail closed") }
        catch (_: IllegalArgumentException) { }
    }
}
