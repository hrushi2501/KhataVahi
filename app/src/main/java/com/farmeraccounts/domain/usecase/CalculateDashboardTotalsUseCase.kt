package com.farmeraccounts.domain.usecase

import androidx.room.withTransaction
import com.farmeraccounts.data.local.db.AppDatabase
import com.farmeraccounts.data.repository.ExpenseRepositoryImpl
import com.farmeraccounts.domain.model.DashboardTotals
import com.farmeraccounts.domain.repository.CustomerRepository
import com.farmeraccounts.domain.repository.ExpenseRepository
import com.farmeraccounts.domain.repository.PaymentRepository
import com.farmeraccounts.domain.repository.WorkRepository
import kotlinx.coroutines.flow.first

class CalculateDashboardTotalsUseCase(
    private val customerRepository: CustomerRepository,
    private val workRepository: WorkRepository,
    private val paymentRepository: PaymentRepository,
    private val expenseRepository: ExpenseRepository,
    private val database: AppDatabase? = (expenseRepository as? ExpenseRepositoryImpl)?.roomDatabase
) {
    suspend operator fun invoke(): DashboardTotals {
        if (database != null) {
            return database.withTransaction {
                val balances = database.ledgerReadDao().customerAggregates()
                var totalReceivables = 0L
                var totalAdvances = 0L
                for (balance in balances) {
                    val net = Math.subtractExact(balance.workPaise, balance.paidPaise)
                    if (net > 0L) {
                        totalReceivables = Math.addExact(totalReceivables, net)
                    } else if (net < 0L) {
                        totalAdvances = Math.addExact(totalAdvances, Math.negateExact(net))
                    }
                }
                val totalWorkRevenue = database.workEntryDao().getTotalWorkRevenue()
                val totalPaymentsCollected = database.paymentDao().getTotalPaymentsCollected()
                val farm = database.farmDao()
                val totalExpenses = Math.subtractExact(
                    Math.addExact(database.expenseDao().getTotalExpenses(), farm.eventTotal("BILL_DEBIT")),
                    farm.eventTotal("BILL_CREDIT")
                )
                val expenseCashOutflow = Math.subtractExact(
                    Math.subtractExact(
                        Math.addExact(farm.legacyPaidTotal(), farm.eventTotal("PAYMENT")),
                        farm.eventTotal("PAYMENT_REVERSAL")
                    ),
                    farm.eventTotal("CASH_REFUND")
                )
                val netCashFlow = Math.subtractExact(totalPaymentsCollected, expenseCashOutflow)

                DashboardTotals(
                    totalReceivablesPaise = totalReceivables,
                    totalAdvancesPaise = totalAdvances,
                    totalWorkRevenuePaise = totalWorkRevenue,
                    totalPaymentsCollectedPaise = totalPaymentsCollected,
                    totalExpensesPaise = totalExpenses,
                    netCashFlowPaise = netCashFlow
                )
            }
        }

        val customers = customerRepository.getAllActiveCustomers().first()
        var totalReceivables = 0L
        var totalAdvances = 0L

        for (customer in customers) {
            val workPaise = workRepository.getTotalWorkPaiseForCustomer(customer.id)
            val paidPaise = paymentRepository.getTotalPaidPaiseForCustomer(customer.id)
            val balance = Math.subtractExact(workPaise, paidPaise)

            if (balance > 0L) {
                totalReceivables = Math.addExact(totalReceivables, balance)
            } else if (balance < 0L) {
                totalAdvances = Math.addExact(totalAdvances, Math.negateExact(balance))
            }
        }

        val totalWorkRevenue = workRepository.getTotalWorkRevenueFlow().first()
        val totalPaymentsCollected = paymentRepository.getTotalPaymentsCollectedFlow().first()
        val totalExpenses = expenseRepository.getTotalExpensesFlow().first()
        val netCashFlow = Math.subtractExact(totalPaymentsCollected, totalExpenses)

        return DashboardTotals(
            totalReceivablesPaise = totalReceivables,
            totalAdvancesPaise = totalAdvances,
            totalWorkRevenuePaise = totalWorkRevenue,
            totalPaymentsCollectedPaise = totalPaymentsCollected,
            totalExpensesPaise = totalExpenses,
            netCashFlowPaise = netCashFlow
        )
    }
}

