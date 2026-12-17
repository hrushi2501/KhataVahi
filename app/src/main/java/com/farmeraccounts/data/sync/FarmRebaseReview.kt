package com.farmeraccounts.data.sync

import com.farmeraccounts.data.local.db.entity.ImmutableOperationEntity
import com.farmeraccounts.domain.farm.BillSummary
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.math.BigInteger
import java.security.MessageDigest

/** Review facts bound to a persisted token; this object alone never performs a write. */
@Serializable
data class FarmRebaseReview(
    val conflictId: String,
    val billId: String,
    val reviewedVersion: Long,
    val reviewedWatermark: Long,
    val cloudSnapshotSha256: String,
    val localIntentSha256: String,
    val localOperationIds: List<String>,
    val blockers: List<String>,
    val reviewToken: String,
    val displayContent: FarmRebaseDisplayContent,
    val displayContentSha256: String
) {
    val canSubmit: Boolean get() = blockers.isEmpty() && reviewToken.isNotBlank()
    val state: String get() = if (canSubmit) "READY_FOR_CONFIRMATION" else "BLOCKED"
}

@Serializable
data class FarmRebaseBillSummary(
    val costPaise: Long,
    val paidPaise: Long,
    val payablePaise: Long,
    val allocations: List<FarmRebaseAllocationLine>
)

@Serializable
data class FarmRebaseAllocationLine(
    val id: String,
    val purpose: String,
    val amountPaise: Long,
    val tractorId: String?,
    val fieldId: String?,
    val seasonId: String?,
    val archived: Boolean,
    val isDeleted: Boolean
)

@Serializable
data class FarmRebaseFieldValue(val name: String, val value: String)

@Serializable
data class FarmRebaseOperationLine(
    val operationId: String,
    val entityType: String,
    val action: String,
    val recordId: String,
    val sequence: Long,
    val amountPaise: Long?,
    val reason: String?,
    val fields: List<FarmRebaseFieldValue>
)

@Serializable
data class FarmRebaseDisplayContent(
    val cloud: FarmRebaseBillSummary,
    val phone: FarmRebaseBillSummary,
    val pendingOperations: List<FarmRebaseOperationLine>
)

/** Deterministic, non-localized review facts; presentation supplies translated labels. */
internal object FarmRebaseReviewContent {
    private val json = Json { encodeDefaults = true; explicitNulls = true }
    private val fieldAllowlist = setOf(
        "amount_paise","expense_date","category","notes","cost_class","supplier","bill_reference",
        "purpose","tractor_id","field_id","season_id","archived","event_type","event_date",
        "payment_method","referenced_event_id","provenance","event_id","allocation_id"
    )

    fun cloud(snapshot: JsonObject): FarmRebaseBillSummary {
        val expense = snapshot.getValue("expense").jsonObject
        val details = snapshot["details"] as? JsonObject
        val isBillDeleted = expense.bool("is_deleted") || details?.bool("is_deleted") == true
        val events = snapshot.getValue("events").jsonArray.map { it.jsonObject }.filterNot { it.bool("is_deleted") }
        var cost = BigInteger.valueOf(expense.getValue("amount_paise").jsonPrimitive.long)
        var paid = BigInteger.ZERO
        for (event in events) {
            val amount = BigInteger.valueOf(event.getValue("amount_paise").jsonPrimitive.long)
            when (event.getValue("event_type").jsonPrimitive.content) {
                "BILL_DEBIT" -> cost += amount
                "BILL_CREDIT" -> cost -= amount
                "PAYMENT" -> paid += amount
                "PAYMENT_REVERSAL","CASH_REFUND" -> paid -= amount
            }
        }
        require(cost >= BigInteger.ZERO && cost <= BigInteger.valueOf(Long.MAX_VALUE) && paid >= BigInteger.ZERO && paid <= cost) {
            "Cloud bill totals need review"
        }
        val allocations = snapshot.getValue("allocations").jsonArray.map { it.jsonObject }.map { row ->
            FarmRebaseAllocationLine(
                row.getValue("id").jsonPrimitive.content,row.getValue("purpose").jsonPrimitive.content,
                row.getValue("amount_paise").jsonPrimitive.long,row["tractor_id"]?.jsonPrimitive?.contentOrNull,
                row["field_id"]?.jsonPrimitive?.contentOrNull,row["season_id"]?.jsonPrimitive?.contentOrNull,
                row.bool("archived"),row.bool("is_deleted")
            )
        }.sortedBy { it.id }
        if (!isBillDeleted) {
            val activeSum = allocations.filter { !it.archived && !it.isDeleted }.fold(BigInteger.ZERO) { sum,row ->
                sum + BigInteger.valueOf(row.amountPaise)
            }
            require(activeSum == cost) { "Cloud bill allocations need review" }
        }
        return FarmRebaseBillSummary(cost.toLong(),paid.toLong(),(cost-paid).toLong(),allocations)
    }

    fun phone(summary: BillSummary): FarmRebaseBillSummary = FarmRebaseBillSummary(
        summary.effectiveCostPaise,summary.paidPaise,summary.payablePaise,
        summary.allocations.map { row -> FarmRebaseAllocationLine(
            row.id,row.purpose,row.amountPaise,row.tractorId,row.fieldId,row.seasonId,false,false
        ) }.sortedBy { it.id }
    )

    fun operations(operations: List<ImmutableOperationEntity>): List<FarmRebaseOperationLine> =
        operations.sortedBy { sequence(it) }.map { operation ->
            val captured = Json.parseToJsonElement(operation.payloadJson).jsonObject
            val row = captured.getValue("record").jsonObject
            val sequence = captured.getValue("outbox_sequence_id").jsonPrimitive.long
            val amount = row["amount_paise"]?.jsonPrimitive?.longOrNull
            val fields = row.entries.filter { it.key in fieldAllowlist && it.value !is JsonNull }.map { (name,value) ->
                FarmRebaseFieldValue(name,value.jsonPrimitive.content.take(200))
            }
            FarmRebaseOperationLine(
                operation.id,operation.entityType,operation.operation,operation.entityId,sequence,amount,
                operation.reason ?: row["reason"]?.jsonPrimitive?.contentOrNull,fields
            )
        }

    fun digest(content: FarmRebaseDisplayContent): String = MessageDigest.getInstance("SHA-256")
        .digest(json.encodeToString(content).toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    fun serialized(content: FarmRebaseDisplayContent): String = json.encodeToString(content)

    private fun sequence(operation: ImmutableOperationEntity): Long =
        Json.parseToJsonElement(operation.payloadJson).jsonObject.getValue("outbox_sequence_id").jsonPrimitive.long

    private fun JsonObject.bool(name: String): Boolean = this[name]?.jsonPrimitive?.booleanOrNull ?: false
}

internal data class FarmRebaseEligibilityFacts(
    val operationIds: List<String>,
    val groupIsBillScoped: Boolean,
    val hasUncertainUpload: Boolean
)

internal object FarmRebaseEligibility {
    fun blockers(facts: FarmRebaseEligibilityFacts): List<String> = buildList {
        if (facts.operationIds.isEmpty()) add("No pending local bill operations were found.")
        if (!facts.groupIsBillScoped) add("A pending operation group also changes records outside this bill.")
        if (facts.hasUncertainUpload) add("A previous upload may have reached the server; confirm its receipt first.")
    }
}
