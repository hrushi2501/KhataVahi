package com.farmeraccounts.domain.farm

import com.farmeraccounts.domain.model.ExpenseCategory
import com.farmeraccounts.domain.model.PaymentMethod
import kotlinx.serialization.Serializable
import java.util.UUID

enum class ExpensePurpose { TRACTOR_BUSINESS, OWN_FARM }
enum class CostClass { ROUTINE, IMPROVEMENT }
enum class ExpenseEventType { PAYMENT, PAYMENT_REVERSAL, CASH_REFUND, BILL_CREDIT, BILL_DEBIT, ALLOCATION_RECLASSIFICATION }
enum class LegacyExpensePurpose { OWN_FARM, TRACTOR_BUSINESS, SHARED }

@Serializable
data class BillAllocation(
    val id: String = UUID.randomUUID().toString(), val purpose: String,
    val amountPaise: Long, val tractorId: String? = null,
    val fieldId: String? = null, val seasonId: String? = null
)

data class CreateBillCommand(
    val id: String, val category: ExpenseCategory, val amountPaise: Long, val date: Long,
    val allocations: List<BillAllocation>, val paidNowPaise: Long = amountPaise,
    val paymentMethod: PaymentMethod? = null, val costClass: CostClass = CostClass.ROUTINE,
    val supplier: String? = null, val billReference: String? = null, val notes: String? = null
)

/** Explicit owner decisions needed to migrate an old expense into farm accounting. */
data class LegacyExpenseConversionCommand(
    val expenseId: String,
    val ownerId: String,
    val originalRequestId: String,
    val frozenPayloadSha256: String,
    val expectedCloudVersion: Long?,
    val purpose: LegacyExpensePurpose,
    val costClass: CostClass,
    val tractorId: String?,
    val tractorSharePaise: Long,
    val paidNowPaise: Long,
    val paymentMethod: PaymentMethod?,
    val paymentDate: Long? = null,
    val reason: String
)

/** Owner selections only; request identity and frozen payload metadata stay in the sync layer. */
data class LegacyExpenseDecision(
    val purpose: LegacyExpensePurpose,
    val costClass: CostClass,
    val tractorId: String?,
    val tractorSharePaise: Long,
    val paidNowPaise: Long,
    val paymentMethod: PaymentMethod?,
    val paymentDate: Long? = null
)

data class AdjustBillCommand(
    val billId: String, val expectedVersion: Long, val type: ExpenseEventType,
    val amountPaise: Long, val date: Long, val reason: String,
    val referencedEventId: String? = null,
    val allocations: List<BillAllocation>? = null
)

@Serializable
data class BillSummary(
    val id: String, val originalCostPaise: Long, val effectiveCostPaise: Long,
    val paidPaise: Long, val payablePaise: Long, val version: Long,
    val costClass: String, val allocations: List<BillAllocation>, val reviewLegacyPurpose: Boolean,
    val date: Long = 0L, val category: String = "OTHER", val notes: String? = null,
    val supplier: String? = null, val billReference: String? = null
)

/** Stable migration identities, shared byte-for-byte with PostgreSQL farm_legacy_id. */
object LegacyFarmIds {
    fun forRole(expenseId: String, role: String): String =
        UUID.nameUUIDFromBytes("khatavahi:legacy-v1:$expenseId:$role".toByteArray(Charsets.UTF_8)).toString()
}
