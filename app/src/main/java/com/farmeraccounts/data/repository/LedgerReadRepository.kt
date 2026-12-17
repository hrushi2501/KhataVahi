package com.farmeraccounts.data.repository

import androidx.room.withTransaction
import com.farmeraccounts.data.local.db.AppDatabase
import com.farmeraccounts.data.local.db.ledgerInvalidations
import com.farmeraccounts.data.mapper.*
import com.farmeraccounts.domain.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

data class LedgerSnapshot(
    val totals: DashboardTotals,
    val customers: List<Customer>,
    val work: List<WorkEntry>,
    val payments: List<Payment>,
    val historyIncomplete: Boolean,
    val farmCostPaise: Long = 0L,
    val farmPaidPaise: Long = 0L,
    val tractorCostPaise: Long = 0L
)

/** A report is one committed ledger state, including its restore-completeness label. */
class LedgerReadRepository(private val database: AppDatabase) {
    fun observe() = database.ledgerInvalidations().map { snapshot() }.flowOn(Dispatchers.IO)

    suspend fun snapshot(): LedgerSnapshot = withContext(Dispatchers.IO) {
        database.withTransaction {
            val balances = database.ledgerReadDao().customerAggregates()
            var due = 0L
            var advance = 0L
            for (balance in balances) {
                val net = Math.subtractExact(balance.workPaise, balance.paidPaise)
                if (net > 0) due = Math.addExact(due, net)
                else if (net < 0) advance = Math.addExact(advance, Math.negateExact(net))
            }
            val work = database.workEntryDao().getTotalWorkRevenue()
            val paid = database.paymentDao().getTotalPaymentsCollected()
            val farm = database.farmDao()
            val cost = Math.subtractExact(Math.addExact(database.expenseDao().getTotalExpenses(), farm.eventTotal("BILL_DEBIT")), farm.eventTotal("BILL_CREDIT"))
            val expenseCash = Math.subtractExact(
                Math.subtractExact(Math.addExact(farm.legacyPaidTotal(), farm.eventTotal("PAYMENT")), farm.eventTotal("PAYMENT_REVERSAL")),
                farm.eventTotal("CASH_REFUND")
            )
            val activeExpenseIds = farm.activeExpenseIds().toSet()
            val farmAllocations = farm.allAllocations().filter { !it.isDeleted && !it.archived && it.expenseId in activeExpenseIds && it.purpose == "OWN_FARM" }
            val farmIds = farmAllocations.map { it.id }.toSet()
            val farmCost = farmAllocations.fold(0L) { sum, line -> Math.addExact(sum,line.amountPaise) }
            val activeEventIds = farm.allEvents().filter { !it.isDeleted && it.expenseId in activeExpenseIds }.map { it.id }.toSet()
            val farmPaid = farm.allPaymentAllocations().filter { !it.isDeleted && it.eventId in activeEventIds && it.allocationId in farmIds }
                .fold(0L) { sum, line -> Math.addExact(sum,line.amountPaise) }
            val hasPendingInbox = database.syncInboxDao().getAll().any { !it.applied }
            val historyIncomplete = hasPendingInbox || database.syncCheckpointDao().getAll().any {
                !it.ownerId.startsWith("__") && !it.ownerId.contains(":") && it.state != "COMPLETE"
            }
            val safeFarmCost: Long
            val safeFarmPaid: Long
            val safeTractorCost: Long
            if (historyIncomplete) {
                val safeTotalCost = maxOf(0L, cost)
                safeFarmCost = farmCost.coerceIn(0L, safeTotalCost)
                safeFarmPaid = farmPaid.coerceIn(0L, safeFarmCost)
                safeTractorCost = Math.subtractExact(safeTotalCost, safeFarmCost)
            } else {
                check(farmPaid in 0..farmCost && farmCost <= cost) { "Farm allocation totals need review" }
                safeFarmCost = farmCost
                safeFarmPaid = farmPaid
                safeTractorCost = Math.subtractExact(cost, farmCost)
            }
            LedgerSnapshot(DashboardTotals(due, advance, work, paid, cost, Math.subtractExact(paid,expenseCash)),
                database.customerDao().getAllActive().map { it.toDomain() },
                database.ledgerReadDao().recentWork().map { it.toDomain() },
                database.ledgerReadDao().recentPayments().map { it.toDomain() },
                historyIncomplete,
                safeFarmCost, safeFarmPaid, safeTractorCost)
        }
    }
}
