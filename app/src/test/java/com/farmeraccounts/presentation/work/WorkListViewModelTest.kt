package com.farmeraccounts.presentation.work

import com.farmeraccounts.domain.model.Customer
import com.farmeraccounts.domain.model.Payment
import com.farmeraccounts.domain.model.QuantityUnit
import com.farmeraccounts.domain.model.Tractor
import com.farmeraccounts.domain.model.TractorType
import com.farmeraccounts.domain.model.WorkEntry
import com.farmeraccounts.domain.repository.CustomerRepository
import com.farmeraccounts.domain.repository.TractorRepository
import com.farmeraccounts.domain.repository.WorkRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.util.Locale

@OptIn(ExperimentalCoroutinesApi::class)
class WorkListViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private lateinit var oldLocale: Locale

    @Before
    fun setup() {
        oldLocale = Locale.getDefault()
        Locale.setDefault(Locale.ENGLISH)
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun cleanup() {
        Dispatchers.resetMain()
        Locale.setDefault(oldLocale)
    }

    @Test
    fun `tractorName updates when locale changes and collector resubscribes`() = runTest(dispatcher) {
        val work = WorkEntry(
            id = "w1",
            customerId = "c1",
            tractorId = "t1",
            workType = "PLOWING",
            date = 1L,
            quantityScaled = 1000L,
            quantityUnit = QuantityUnit.BIGHA,
            ratePerUnitPaise = 10000L,
            totalPaise = 10000L
        )
        val customer = Customer(id = "c1", name = "Ramesh")
        val tractor = Tractor(id = "t1", displayName = "મોટો ટ્રેક્ટર (Big Tractor)", type = TractorType.BIG)

        val vm = WorkListViewModel(
            workRepository = FakeWorkRepo(listOf(work)),
            customerRepository = FakeCustomerRepo(listOf(customer)),
            tractorRepository = FakeTractorRepo(listOf(tractor))
        )

        val job1 = launch { vm.uiState.collect {} }
        runCurrent()
        val englishState = vm.uiState.first { !it.isLoading }
        assertEquals("Big Tractor", englishState.workEntries.single().tractorName)
        job1.cancel()
        runCurrent()

        Locale.setDefault(Locale.forLanguageTag("gu"))
        val job2 = launch { vm.uiState.collect {} }
        runCurrent()
        val gujaratiState = vm.uiState.first { !it.isLoading && it.workEntries.single().tractorName == "મોટો ટ્રેક્ટર" }
        assertEquals("મોટો ટ્રેક્ટર", gujaratiState.workEntries.single().tractorName)
        job2.cancel()
    }

    private class FakeWorkRepo(private val items: List<WorkEntry>) : WorkRepository {
        override fun getAllActiveWorkEntries(): Flow<List<WorkEntry>> = flowOf(items)
        override fun getWorkEntriesForCustomer(customerId: String): Flow<List<WorkEntry>> = flowOf(items)
        override suspend fun getWorkEntryById(id: String): WorkEntry? = items.find { it.id == id }
        override suspend fun addWorkEntry(workEntry: WorkEntry) {}
        override suspend fun addWorkEntryWithInitialPayment(workEntry: WorkEntry, initialPayment: Payment) {}
        override suspend fun updateWorkEntry(workEntry: WorkEntry, reason: String?) {}
        override suspend fun softDeleteWorkEntry(id: String, reason: String?) {}
        override fun getTotalWorkRevenueFlow(): Flow<Long> = flowOf(0L)
        override suspend fun getTotalWorkPaiseForCustomer(customerId: String): Long = 0L
    }

    private class FakeCustomerRepo(private val items: List<Customer>) : CustomerRepository {
        override fun getAllActiveCustomers(): Flow<List<Customer>> = flowOf(items)
        override fun searchActiveCustomers(query: String): Flow<List<Customer>> = flowOf(items)
        override suspend fun getCustomerById(id: String): Customer? = items.find { it.id == id }
        override fun getCustomerByIdFlow(id: String): Flow<Customer?> = flowOf(items.find { it.id == id })
        override suspend fun addCustomer(customer: Customer) {}
        override suspend fun updateCustomer(customer: Customer, reason: String?) {}
        override suspend fun softDeleteCustomer(id: String, reason: String?) {}
    }

    private class FakeTractorRepo(private val items: List<Tractor>) : TractorRepository {
        override fun getAllActiveTractors(): Flow<List<Tractor>> = flowOf(items)
        override suspend fun getTractorById(id: String): Tractor? = items.find { it.id == id }
        override suspend fun getTractorByType(type: TractorType): Tractor? = items.find { it.type == type }
        override suspend fun addTractor(tractor: Tractor) {}
        override suspend fun updateTractor(tractor: Tractor, reason: String?) {}
        override suspend fun softDeleteTractor(id: String, reason: String?) {}
    }
}
