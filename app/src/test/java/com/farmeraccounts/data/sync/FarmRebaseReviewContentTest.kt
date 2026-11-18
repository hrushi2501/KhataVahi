package com.farmeraccounts.data.sync

import com.farmeraccounts.data.local.db.entity.ImmutableOperationEntity
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FarmRebaseReviewContentTest {
    @Test fun cloudComparisonIncludesTotalsAndEveryAllocationLine() {
        val snapshot = Json.parseToJsonElement("""
            {
              "expense":{"id":"bill-1","amount_paise":10000},
              "events":[
                {"id":"pay-1","event_type":"PAYMENT","amount_paise":5000,"is_deleted":false},
                {"id":"refund-1","event_type":"CASH_REFUND","amount_paise":1000,"is_deleted":false}
              ],
              "allocations":[
                {"id":"allocation-a","purpose":"OWN_FARM","amount_paise":6000,"field_id":"field-a","season_id":"season-a","archived":false,"is_deleted":false},
                {"id":"allocation-b","purpose":"TRACTOR_BUSINESS","amount_paise":4000,"tractor_id":"tractor-a","archived":false,"is_deleted":false}
              ]
            }
        """.trimIndent()).jsonObject

        val summary = FarmRebaseReviewContent.cloud(snapshot)

        assertEquals(10000L,summary.costPaise)
        assertEquals(4000L,summary.paidPaise)
        assertEquals(6000L,summary.payablePaise)
        assertEquals(listOf("allocation-a","allocation-b"),summary.allocations.map { it.id })
        assertEquals(6000L,summary.allocations.first().amountPaise)
        assertEquals("OWN_FARM",summary.allocations.first().purpose)
        assertEquals("field-a",summary.allocations.first().fieldId)
        assertEquals("season-a",summary.allocations.first().seasonId)
    }

    @Test fun pendingReviewShowsTableActionIdentityAmountFieldsAndReason() {
        val operation = ImmutableOperationEntity(
            id="op-1",groupId="group-1",entityType="EXPENSE_EVENT",entityId="payment-1",
            operation="CREATE",payloadJson="""{"record":{"id":"payment-1","expense_id":"bill-1","event_type":"PAYMENT","amount_paise":500,"event_date":"2026-11-18T00:00:00Z","payment_method":"CASH","reason":"cash received"},"outbox_sequence_id":7}""",
            reason="phone correction",predecessorId=null,createdAt=1L
        )

        val row = FarmRebaseReviewContent.operations(listOf(operation)).single()

        assertEquals("EXPENSE_EVENT",row.entityType)
        assertEquals("CREATE",row.action)
        assertEquals("payment-1",row.recordId)
        assertEquals(500L,row.amountPaise)
        assertEquals("phone correction",row.reason)
        assertTrue(row.fields.any { it.name == "event_type" && it.value == "PAYMENT" })
        assertTrue(row.fields.any { it.name == "payment_method" && it.value == "CASH" })
    }

    @Test fun contentDigestChangesWhenReviewedFinancialFactsChange() {
        val summary = FarmRebaseBillSummary(1000,400,600,emptyList())
        val content = FarmRebaseDisplayContent(summary,summary,emptyList())
        val changed = content.copy(phone=summary.copy(paidPaise=500,payablePaise=500))

        assertNotEquals(FarmRebaseReviewContent.digest(content),FarmRebaseReviewContent.digest(changed))
    }
}
