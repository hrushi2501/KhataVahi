package com.farmeraccounts.presentation.main

import android.os.Bundle
import android.view.View
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.FragmentManager
import androidx.fragment.app.commit
import androidx.fragment.app.commitNow
import com.farmeraccounts.FarmerAccountsApp
import com.farmeraccounts.R
import com.farmeraccounts.databinding.ActivityMainBinding
import com.farmeraccounts.navigation.Navigator
import com.farmeraccounts.presentation.customers.AddEditCustomerFragment
import com.farmeraccounts.presentation.customers.CustomerDetailFragment
import com.farmeraccounts.presentation.customers.CustomerListFragment
import com.farmeraccounts.presentation.expense.RecordExpenseFragment
import com.farmeraccounts.presentation.home.HomeFragment
import com.farmeraccounts.presentation.farm.FarmFragment
import com.farmeraccounts.presentation.farm.FarmBillFragment
import com.farmeraccounts.presentation.farm.FarmPaymentFragment
import com.farmeraccounts.presentation.farm.FarmAdjustmentFragment
import com.farmeraccounts.presentation.history.HistoryFragment
import com.farmeraccounts.presentation.onboarding.OnboardingAuthFragment
import com.farmeraccounts.presentation.payment.RecordPaymentFragment
import com.farmeraccounts.presentation.settings.SettingsFragment
import com.farmeraccounts.presentation.work.AddWorkFragment
import com.farmeraccounts.presentation.work.WorkListFragment

class MainActivity : AppCompatActivity(), Navigator {

    private lateinit var binding: ActivityMainBinding
    private var isSyncingBottomNav = false

    override fun onCreate(savedInstanceState: Bundle?) {
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val keyboard = insets.getInsets(WindowInsetsCompat.Type.ime())
            val bottomInset = if (binding.bottomNav.visibility == View.GONE) {
                maxOf(bars.bottom, keyboard.bottom)
            } else {
                keyboard.bottom
            }
            view.setPadding(bars.left, bars.top, bars.right, bottomInset)
            insets
        }
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(binding.bottomNav) { view, insets ->
            val bars = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars() or androidx.core.view.WindowInsetsCompat.Type.displayCutout())
            val keyboard = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime())
            val bottomInset = if (keyboard.bottom > 0) 0 else bars.bottom
            view.setPadding(view.paddingLeft, view.paddingTop, view.paddingRight, bottomInset)
            androidx.core.view.WindowInsetsCompat.CONSUMED
        }
        val light = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK != android.content.res.Configuration.UI_MODE_NIGHT_YES
        androidx.core.view.WindowInsetsControllerCompat(window,binding.root).apply {
            isAppearanceLightStatusBars = light
            isAppearanceLightNavigationBars = light
        }

        setupToolbar()
        setupBottomNav()
        handleBackPress()

        if (savedInstanceState == null) {
            if (shouldShowOnboarding()) {
                navigateToOnboarding()
            } else {
                navigateToHome()
            }
        } else {
            updateToolbarForCurrentFragment()
        }
    }

    override fun onResume() {
        super.onResume()
        if (!shouldShowOnboarding()) {
            val app = application as? FarmerAccountsApp
            app?.container?.syncManager?.triggerOneTimeSync(refreshCloud = true)
        }
    }

    private fun shouldShowOnboarding(): Boolean {
        val app = application as FarmerAccountsApp
        return !app.container.ownerAuthPreferences.isOnboardingCompleted()
    }

    private fun setupToolbar() {
        setSupportActionBar(binding.topAppBar)
        supportFragmentManager.addOnBackStackChangedListener {
            updateToolbarForCurrentFragment()
        }
    }

    private fun setupBottomNav() {
        binding.bottomNav.setOnItemSelectedListener { item ->
            if (isSyncingBottomNav) return@setOnItemSelectedListener true
            when (item.itemId) {
                R.id.nav_home -> {
                    navigateToHome()
                    true
                }
                R.id.nav_work -> {
                    navigateToWorkList()
                    true
                }
                R.id.nav_customers -> {
                    navigateToCustomers()
                    true
                }
                R.id.nav_settings -> {
                    navigateToSettings()
                    true
                }
                else -> false
            }
        }
    }

    private fun updateToolbarForCurrentFragment() {
        val currentFragment = supportFragmentManager.findFragmentById(R.id.fragmentContainer)
        if (currentFragment is OnboardingAuthFragment) {
            binding.topAppBar.visibility = View.GONE
            binding.topDivider.visibility = View.GONE
            binding.bottomDivider.visibility = View.GONE
            binding.bottomNav.visibility = View.GONE
            binding.topAppBar.navigationIcon = null
            supportActionBar?.setDisplayHomeAsUpEnabled(false)
            ViewCompat.requestApplyInsets(binding.root)
            return
        }

        binding.topAppBar.visibility = View.VISIBLE
        binding.topDivider.visibility = View.VISIBLE
        binding.bottomDivider.visibility = View.VISIBLE
        binding.bottomNav.visibility = View.VISIBLE
        ViewCompat.requestApplyInsets(binding.root)

        val isRoot = supportFragmentManager.backStackEntryCount == 0
        supportActionBar?.setDisplayHomeAsUpEnabled(!isRoot)
        if (!isRoot) {
            binding.topAppBar.setNavigationOnClickListener {
                navigateBack()
            }
        } else {
            binding.topAppBar.navigationIcon = null
        }

        val navId = when (currentFragment) {
            is HomeFragment -> R.id.nav_home
            is WorkListFragment, is AddWorkFragment -> R.id.nav_work
            is CustomerListFragment, is CustomerDetailFragment, is AddEditCustomerFragment -> R.id.nav_customers
            is SettingsFragment -> R.id.nav_settings
            else -> null
        }
        navId?.let { updateBottomNavSelection(it) }
    }

    private fun updateBottomNavSelection(itemId: Int) {
        if (binding.bottomNav.selectedItemId != itemId) {
            isSyncingBottomNav = true
            binding.bottomNav.selectedItemId = itemId
            isSyncingBottomNav = false
        }
    }

    private fun clearBackStack() {
        if (supportFragmentManager.backStackEntryCount > 0) {
            supportFragmentManager.popBackStackImmediate(null, FragmentManager.POP_BACK_STACK_INCLUSIVE)
        }
    }

    private fun handleBackPress() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!navigateBack()) {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    override fun navigateToFarm() {
        if (supportFragmentManager.isStateSaved) return
        if (supportFragmentManager.findFragmentById(R.id.fragmentContainer) is FarmFragment) return
        supportFragmentManager.commit { setReorderingAllowed(true); replace(R.id.fragmentContainer, FarmFragment()); addToBackStack("farm") }
    }
    override fun navigateToFarmBill() {
        if (supportFragmentManager.isStateSaved) return
        if (supportFragmentManager.findFragmentById(R.id.fragmentContainer) is FarmBillFragment) return
        supportFragmentManager.commit { setReorderingAllowed(true); replace(R.id.fragmentContainer, FarmBillFragment()); addToBackStack("farm_bill") }
    }
    override fun navigateToFarmAdjustment(billId: String) {
        if (supportFragmentManager.isStateSaved) return
        val current = supportFragmentManager.findFragmentById(R.id.fragmentContainer)
        if (current is FarmAdjustmentFragment && current.arguments?.getString("bill") == billId) return
        supportFragmentManager.commit { setReorderingAllowed(true); replace(R.id.fragmentContainer, FarmAdjustmentFragment.newInstance(billId)); addToBackStack("farm_adjustment") }
    }
    override fun navigateToFarmPayment(billId: String) {
        if (supportFragmentManager.isStateSaved) return
        val current = supportFragmentManager.findFragmentById(R.id.fragmentContainer)
        if (current is FarmPaymentFragment && current.arguments?.getString("bill") == billId) return
        supportFragmentManager.commit { setReorderingAllowed(true); replace(R.id.fragmentContainer, FarmPaymentFragment.newInstance(billId)); addToBackStack("farm_payment") }
    }

    private fun navigateToOnboarding() {
        if (supportFragmentManager.isStateSaved) return
        clearBackStack()
        supportFragmentManager.commitNow {
            setReorderingAllowed(true)
            replace(R.id.fragmentContainer, OnboardingAuthFragment.newInstance())
        }
        updateToolbarForCurrentFragment()
    }

    override fun navigateToHomeAfterOnboarding() {
        if (supportFragmentManager.isStateSaved) return
        clearBackStack()
        supportFragmentManager.commitNow {
            setReorderingAllowed(true)
            replace(R.id.fragmentContainer, HomeFragment.newInstance())
        }
        binding.topAppBar.visibility = View.VISIBLE
        binding.topDivider.visibility = View.VISIBLE
        binding.bottomDivider.visibility = View.VISIBLE
        binding.bottomNav.visibility = View.VISIBLE
        updateBottomNavSelection(R.id.nav_home)
        updateToolbarForCurrentFragment()
        ViewCompat.requestApplyInsets(binding.root)
    }

    override fun navigateToHome() {
        if (supportFragmentManager.isStateSaved) return
        if (supportFragmentManager.backStackEntryCount == 0 &&
            supportFragmentManager.findFragmentById(R.id.fragmentContainer) is HomeFragment) {
            updateBottomNavSelection(R.id.nav_home)
            return
        }
        clearBackStack()
        supportFragmentManager.commit {
            setReorderingAllowed(true)
            replace(R.id.fragmentContainer, HomeFragment.newInstance())
        }
        updateBottomNavSelection(R.id.nav_home)
    }

    override fun navigateToWorkList() {
        if (supportFragmentManager.isStateSaved) return
        if (supportFragmentManager.backStackEntryCount == 0 &&
            supportFragmentManager.findFragmentById(R.id.fragmentContainer) is WorkListFragment) {
            updateBottomNavSelection(R.id.nav_work)
            return
        }
        clearBackStack()
        supportFragmentManager.commit {
            setReorderingAllowed(true)
            replace(R.id.fragmentContainer, WorkListFragment.newInstance())
        }
        updateBottomNavSelection(R.id.nav_work)
    }

    override fun navigateToAddWork(preselectedCustomerId: String?) {
        if (supportFragmentManager.isStateSaved) return
        if (supportFragmentManager.findFragmentById(R.id.fragmentContainer) is AddWorkFragment) return
        supportFragmentManager.commit {
            setReorderingAllowed(true)
            replace(R.id.fragmentContainer, AddWorkFragment.newInstance(preselectedCustomerId))
            addToBackStack("add_work")
        }
    }

    override fun navigateToCustomers() {
        if (supportFragmentManager.isStateSaved) return
        if (supportFragmentManager.backStackEntryCount == 0 &&
            supportFragmentManager.findFragmentById(R.id.fragmentContainer) is CustomerListFragment) {
            updateBottomNavSelection(R.id.nav_customers)
            return
        }
        clearBackStack()
        supportFragmentManager.commit {
            setReorderingAllowed(true)
            replace(R.id.fragmentContainer, CustomerListFragment.newInstance())
        }
        updateBottomNavSelection(R.id.nav_customers)
    }

    override fun navigateToCustomerDetail(customerId: String) {
        if (supportFragmentManager.isStateSaved) return
        if (supportFragmentManager.findFragmentById(R.id.fragmentContainer) is CustomerDetailFragment) return
        supportFragmentManager.commit {
            setReorderingAllowed(true)
            replace(R.id.fragmentContainer, CustomerDetailFragment.newInstance(customerId))
            addToBackStack("customer_detail")
        }
    }

    override fun navigateToAddCustomer() {
        if (supportFragmentManager.isStateSaved) return
        if (supportFragmentManager.findFragmentById(R.id.fragmentContainer) is AddEditCustomerFragment) return
        supportFragmentManager.commit {
            setReorderingAllowed(true)
            replace(R.id.fragmentContainer, AddEditCustomerFragment.newInstance())
            addToBackStack("add_customer")
        }
    }

    override fun navigateToEditCustomer(customerId: String) {
        if (supportFragmentManager.isStateSaved) return
        if (supportFragmentManager.findFragmentById(R.id.fragmentContainer) is AddEditCustomerFragment) return
        supportFragmentManager.commit {
            setReorderingAllowed(true)
            replace(R.id.fragmentContainer, AddEditCustomerFragment.newInstance(customerId))
            addToBackStack("edit_customer")
        }
    }

    override fun navigateToRecordPayment(preselectedCustomerId: String?, preselectedWorkEntryId: String?) {
        if (supportFragmentManager.isStateSaved) return
        if (supportFragmentManager.findFragmentById(R.id.fragmentContainer) is RecordPaymentFragment) return
        supportFragmentManager.commit {
            setReorderingAllowed(true)
            replace(R.id.fragmentContainer, RecordPaymentFragment.newInstance(preselectedCustomerId, preselectedWorkEntryId))
            addToBackStack("record_payment")
        }
    }

    override fun navigateToRecordExpense() {
        if (supportFragmentManager.isStateSaved) return
        if (supportFragmentManager.findFragmentById(R.id.fragmentContainer) is RecordExpenseFragment) return
        supportFragmentManager.commit {
            setReorderingAllowed(true)
            replace(R.id.fragmentContainer, RecordExpenseFragment.newInstance())
            addToBackStack("record_expense")
        }
    }

    override fun navigateToHistory(deleted: Boolean) {
        if (supportFragmentManager.isStateSaved) return
        val current = supportFragmentManager.findFragmentById(R.id.fragmentContainer)
        if (current is HistoryFragment && current.arguments?.getBoolean("deleted") == deleted) return
        supportFragmentManager.commit {
            setReorderingAllowed(true)
            replace(R.id.fragmentContainer, HistoryFragment.newInstance(deleted))
            addToBackStack(if (deleted) "deleted_history" else "expense_history")
        }
    }

    override fun navigateToSettings() {
        if (supportFragmentManager.isStateSaved) return
        if (supportFragmentManager.backStackEntryCount == 0 &&
            supportFragmentManager.findFragmentById(R.id.fragmentContainer) is SettingsFragment) {
            updateBottomNavSelection(R.id.nav_settings)
            return
        }
        clearBackStack()
        supportFragmentManager.commit {
            setReorderingAllowed(true)
            replace(R.id.fragmentContainer, SettingsFragment.newInstance())
        }
        updateBottomNavSelection(R.id.nav_settings)
    }

    override fun navigateBack(): Boolean {
        return if (supportFragmentManager.backStackEntryCount > 0) {
            supportFragmentManager.popBackStack()
            true
        } else {
            false
        }
    }

    override fun setToolbarTitle(title: String) {
        binding.topAppBar.title = title
    }
}

