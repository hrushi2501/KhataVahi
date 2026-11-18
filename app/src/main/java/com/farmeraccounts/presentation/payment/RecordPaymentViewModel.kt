package com.farmeraccounts.presentation.payment

import com.farmeraccounts.data.repository.LocalActionRunner
import com.farmeraccounts.presentation.base.FormAction
import kotlinx.serialization.json.*
import com.farmeraccounts.core.util.DisplayLanguage
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.farmeraccounts.core.util.NumericInputNormalizer
import com.farmeraccounts.domain.model.Customer
import com.farmeraccounts.domain.model.PaymentMethod
import com.farmeraccounts.domain.model.WorkEntry
import com.farmeraccounts.domain.repository.CustomerRepository
import com.farmeraccounts.domain.repository.WorkRepository
import com.farmeraccounts.domain.usecase.RecordPaymentUseCase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class RecordPaymentViewModel(
    private val recordPaymentUseCase: RecordPaymentUseCase,
    private val customerRepository: CustomerRepository,
    private val workRepository: WorkRepository,
    actionRunner: LocalActionRunner? = null
) : ViewModel() {
    private val action = FormAction(actionRunner)
    fun bindAction(actionId: String) = action.bind(actionId)


    private val referenceRetry = MutableStateFlow(0)
    private val _referenceError = MutableStateFlow(false)
    val referenceError = _referenceError.asStateFlow()
    private val _referencesLoading = MutableStateFlow(true)
    val referencesLoading = _referencesLoading.asStateFlow()
    fun retryReferences() { referenceRetry.value += 1; selectedCustomerId?.let(::loadWorkForCustomer) }
    private var selectedCustomerId: String? = null
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val customers: StateFlow<List<Customer>> = referenceRetry.flatMapLatest { customerRepository.getAllActiveCustomers()
        .onStart { _referenceError.value = false; _referencesLoading.value = true }
        .onEach { _referencesLoading.value = false }
        .catch { _referenceError.value = true; _referencesLoading.value = false }
    }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    private val _customerWorkEntries = MutableStateFlow<List<WorkEntry>>(emptyList())
    val customerWorkEntries: StateFlow<List<WorkEntry>> = _customerWorkEntries.asStateFlow()

    private val _saveError = MutableStateFlow<String?>(null)
    val saveError: StateFlow<String?> = _saveError.asStateFlow()

    private val _isSaving = MutableStateFlow(false)
    val isSaving: StateFlow<Boolean> = _isSaving.asStateFlow()
    private val _saveCompleted = MutableStateFlow(false)
    val saveCompleted: StateFlow<Boolean> = _saveCompleted.asStateFlow()

    private var workLoadJob: kotlinx.coroutines.Job? = null

    fun loadWorkForCustomer(customerId: String) {
        selectedCustomerId = customerId.takeIf { it.isNotBlank() }
        workLoadJob?.cancel()
        _customerWorkEntries.value = emptyList()
        if (customerId.isBlank()) return
        workLoadJob = viewModelScope.launch {
            workRepository.getWorkEntriesForCustomer(customerId)
                .catch { _referenceError.value = true }
                .collect { entries -> _customerWorkEntries.value = entries }
        }
    }

    fun savePayment(
        customerId: String,
        workEntryId: String?,
        amountStr: String,
        paymentDate: Long,
        paymentMethod: PaymentMethod,
        notes: String?,
        onSuccess: () -> Unit
    ) {
        if (_isSaving.value || _saveCompleted.value) return
        if (customerId.isBlank()) {
            _saveError.value = DisplayLanguage.text("ગ્રાહક પસંદ કરો", "Please select a customer")
            return
        }

        val amountPaise = NumericInputNormalizer.parseRupeesToPaise(amountStr)
        if (amountPaise <= 0L) {
            _saveError.value = DisplayLanguage.text("યોગ્ય રકમ દાખલ કરો", "Please enter a valid payment amount")
            return
        }

        _isSaving.value = true
        viewModelScope.launch {
            try {
                action.execute(buildJsonObject {
                    put("kind", "PAYMENT"); put("customer", customerId); put("work", workEntryId)
                    put("amount", amountPaise); put("date", paymentDate); put("method", paymentMethod.name); put("notes", notes)
                }) {
                val saved = recordPaymentUseCase(
                    customerId = customerId,
                    amountPaise = amountPaise,
                    paymentDate = paymentDate,
                    paymentMethod = paymentMethod,
                    workEntryId = workEntryId?.ifBlank { null },
                    notes = notes
                )
                buildJsonObject { put("id", saved.id) }
                }
                _saveCompleted.value = true
                onSuccess()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                _saveError.value = DisplayLanguage.text("સાચવી શકાયું નથી. તમારી વિગતો અહીં જ છે. ફરી પ્રયત્ન કરો.", "Could not save. Your entries are still here. Please try again.")
            } finally {
                _isSaving.value = false
            }
        }
    }

    fun clearError() {
        _saveError.value = null
    }
}

