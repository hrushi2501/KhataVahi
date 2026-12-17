package com.farmeraccounts.presentation.base

import androidx.lifecycle.SAVED_STATE_REGISTRY_OWNER_KEY
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.VIEW_MODEL_STORE_OWNER_KEY
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.CreationExtras
import com.farmeraccounts.core.di.AppContainer
import com.farmeraccounts.data.local.db.ledgerInvalidations
import com.farmeraccounts.presentation.customers.AddEditCustomerViewModel
import com.farmeraccounts.presentation.customers.CustomerDetailViewModel
import com.farmeraccounts.presentation.customers.CustomerListViewModel
import com.farmeraccounts.presentation.expense.RecordExpenseViewModel
import com.farmeraccounts.presentation.home.HomeViewModel
import com.farmeraccounts.presentation.onboarding.OnboardingAuthViewModel
import com.farmeraccounts.presentation.payment.RecordPaymentViewModel
import com.farmeraccounts.presentation.settings.SettingsViewModel
import com.farmeraccounts.presentation.work.AddWorkViewModel
import com.farmeraccounts.presentation.work.WorkListViewModel

/**
 * Factory providing ViewModels using the application's manual DI container.
 */
class ViewModelFactory(
    private val container: AppContainer
) : ViewModelProvider.Factory {

    override fun <T : ViewModel> create(modelClass: Class<T>): T =
        create(modelClass, CreationExtras.Empty)

    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T {
        return when {
            modelClass.isAssignableFrom(OnboardingAuthViewModel::class.java) -> {
                OnboardingAuthViewModel(
                    authRepository = container.authRepository,
                    syncGateway = container.syncManager,
                    ownerAuthPreferences = container.ownerAuthPreferences,
                    savedStateHandle = extras.savedStateHandleOrEmpty(),
                    isNetworkAvailable = container.isNetworkAvailable
                ) as T
            }
            modelClass.isAssignableFrom(com.farmeraccounts.presentation.history.HistoryViewModel::class.java) ->
                com.farmeraccounts.presentation.history.HistoryViewModel(container.expenseRepository,
                    com.farmeraccounts.data.repository.DeletedLogRepositoryImpl(container.database.deletedLogDao())) as T
            modelClass.isAssignableFrom(RecordDeletionViewModel::class.java) -> RecordDeletionViewModel(container.correctEntryUseCase) as T
            modelClass.isAssignableFrom(HomeViewModel::class.java) -> {
                HomeViewModel(
                    container.calculateDashboardTotalsUseCase,
                    container.customerRepository,
                    container.workRepository,
                    container.paymentRepository,
                    container.expenseRepository,
                    com.farmeraccounts.data.repository.LedgerReadRepository(container.database)
                ) as T
            }
            modelClass.isAssignableFrom(CustomerListViewModel::class.java) -> {
                CustomerListViewModel(
                    container.customerRepository,
                    container.calculateCustomerBalanceUseCase,
                    container.database.ledgerInvalidations(),
                    container.database.ledgerReadDao()
                ) as T
            }
            modelClass.isAssignableFrom(AddEditCustomerViewModel::class.java) -> {
                AddEditCustomerViewModel(
                    container.addCustomerUseCase,
                    container.customerRepository,
                    com.farmeraccounts.data.repository.LocalActionRunner(container.database)
                ) as T
            }
            modelClass.isAssignableFrom(CustomerDetailViewModel::class.java) -> {
                CustomerDetailViewModel(
                    container.getCustomerLedgerUseCase,
                    container.database.ledgerInvalidations()
                ) as T
            }
            modelClass.isAssignableFrom(WorkListViewModel::class.java) -> {
                WorkListViewModel(
                    container.workRepository,
                    container.customerRepository,
                    container.tractorRepository
                ) as T
            }
            modelClass.isAssignableFrom(AddWorkViewModel::class.java) -> {
                AddWorkViewModel(
                    container.addWorkUseCase,
                    container.customerRepository,
                    container.tractorRepository,
                    com.farmeraccounts.data.repository.LocalActionRunner(container.database)
                ) as T
            }
            modelClass.isAssignableFrom(RecordPaymentViewModel::class.java) -> {
                RecordPaymentViewModel(
                    container.recordPaymentUseCase,
                    container.customerRepository,
                    container.workRepository,
                    com.farmeraccounts.data.repository.LocalActionRunner(container.database)
                ) as T
            }
            modelClass.isAssignableFrom(RecordExpenseViewModel::class.java) -> {
                RecordExpenseViewModel(
                    container.recordExpenseUseCase,
                    container.tractorRepository,
                    com.farmeraccounts.data.repository.LocalActionRunner(container.database)
                ) as T
            }
            modelClass.isAssignableFrom(SettingsViewModel::class.java) -> {
                SettingsViewModel(
                    container.themePreferencesRepository,
                    container.authRepository,
                    container.syncManager
                ) as T
            }
            else -> throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
        }
    }

    private fun CreationExtras.savedStateHandleOrEmpty(): SavedStateHandle {
        return if (
            this[SAVED_STATE_REGISTRY_OWNER_KEY] != null &&
            this[VIEW_MODEL_STORE_OWNER_KEY] != null
        ) {
            runCatching { createSavedStateHandle() }.getOrElse { SavedStateHandle() }
        } else {
            SavedStateHandle()
        }
    }
}

