package com.farmeraccounts.presentation.customers

import com.farmeraccounts.data.local.db.dao.CustomerAggregate
import com.farmeraccounts.data.local.db.dao.LedgerReadDao
import com.farmeraccounts.data.local.db.entity.PaymentEntity
import com.farmeraccounts.data.local.db.entity.WorkEntryEntity
import com.farmeraccounts.domain.model.Customer
import com.farmeraccounts.domain.model.Payment
import com.farmeraccounts.domain.model.PaymentMethod
import com.farmeraccounts.domain.model.WorkEntry
import com.farmeraccounts.domain.repository.CustomerRepository
import com.farmeraccounts.domain.repository.PaymentRepository
import com.farmeraccounts.domain.repository.WorkRepository
import com.farmeraccounts.domain.usecase.CalculateCustomerBalanceUseCase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CustomerListViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setup() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun cleanup() {
        Dispatchers.resetMain()
    }

    @Test
    fun `uses customerAggregates instead of per-customer balance queries`() = runTest(dispatcher) {
        val c1 = Customer(id = "c1", name = "Ramesh")
        val c2 = Customer(id = "c2", name = "Suresh")
        val workRepo = CountingWorkRepository()
        val paymentRepo = CountingPaymentRepository()
        val ledgerDao = FakeLedgerReadDao(
            listOf(
                CustomerAggregate("c1", workPaise = 50000L, paidPaise = 20000L),
                CustomerAggregate("c2", workPaise = 10000L, paidPaise = 15000L)
            )
        )
        val vm = CustomerListViewModel(
            customerRepository = FakeCustomerRepository(listOf(c1, c2)),
            calculateCustomerBalanceUseCase = CalculateCustomerBalanceUseCase(workRepo, paymentRepo),
            ledgerChanges = flowOf(Unit),
            ledgerReadDao = ledgerDao
        )

        advanceTimeBy(250)
        val state = vm.uiState.first { !it.isLoading }

        assertFalse(state.hasError)
        assertEquals(1, ledgerDao.aggregateCalls)
        assertEquals(0, workRepo.perCustomerCalls)
        assertEquals(0, paymentRepo.perCustomerCalls)
        assertEquals(2, state.customers.size)
        assertEquals(30000L, state.customers[0].balance.outstandingPaise)
        assertEquals(-5000L, state.customers[1].balance.outstandingPaise)
    }

    private class FakeCustomerRepository(private val items: List<Customer>) : CustomerRepository {
        override fun getAllActiveCustomers(): Flow<List<Customer>> = flowOf(items)
        override fun searchActiveCustomers(query: String): Flow<List<Customer>> = flowOf(items)
        override suspend fun getCustomerById(id: String): Customer? = items.find { it.id == id }
        override fun getCustomerByIdFlow(id: String): Flow<Customer?> = flowOf(items.find { it.id == id })
        override suspend fun addCustomer(customer: Customer) {}
        override suspend fun updateCustomer(customer: Customer, reason: String?) {}
        override suspend fun softDeleteCustomer(id: String, reason: String?) {}
    }

    private class CountingWorkRepository : WorkRepository {
        var perCustomerCalls = 0
        override fun getAllActiveWorkEntries(): Flow<List<WorkEntry>> = flowOf(emptyList())
        override fun getWorkEntriesForCustomer(customerId: String): Flow<List<WorkEntry>> = flowOf(emptyList())
        override suspend fun getWorkEntryById(id: String): WorkEntry? = null
        override suspend fun addWorkEntry(workEntry: WorkEntry) {}
        override suspend fun addWorkEntryWithInitialPayment(workEntry: WorkEntry, initialPayment: Payment) {}
        override suspend fun updateWorkEntry(workEntry: WorkEntry, reason: String?) {}
        override suspend fun softDeleteWorkEntry(id: String, reason: String?) {}
        override fun getTotalWorkRevenueFlow(): Flow<Long> = flowOf(0L)
        override suspend fun getTotalWorkPaiseForCustomer(customerId: String): Long {
            perCustomerCalls++
            return 0L
        }
    }

    private class CountingPaymentRepository : PaymentRepository {
        var perCustomerCalls = 0
        override fun getAllActivePayments(): Flow<List<Payment>> = flowOf(emptyList())
        override fun getPaymentsForCustomer(customerId: String): Flow<List<Payment>> = flowOf(emptyList())
        override suspend fun getPaymentById(id: String): Payment? = null
        override suspend fun recordPayment(payment: Payment) {}
        override suspend fun updatePayment(payment: Payment, reason: String?) {}
        override suspend fun softDeletePayment(id: String, reason: String?) {}
        override fun getTotalPaymentsCollectedFlow(): Flow<Long> = flowOf(0L)
        override suspend fun getTotalPaidPaiseForCustomer(customerId: String): Long {
            perCustomerCalls++
            return 0L
        }
    }

    private class FakeLedgerReadDao(private val aggregates: List<CustomerAggregate>) : LedgerReadDao {
        var aggregateCalls = 0
        override suspend fun customerAggregates(): List<CustomerAggregate> {
            aggregateCalls++
            return aggregates
        }
        override suspend fun recentWork(): List<WorkEntryEntity> = emptyList()
        override suspend fun recentPayments(): List<PaymentEntity> = emptyList()
    }
}
