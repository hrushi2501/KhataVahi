package com.farmeraccounts.presentation.home

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.AdapterView
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.farmeraccounts.FarmerAccountsApp
import com.farmeraccounts.R
import com.farmeraccounts.core.util.FinancialFormatters
import com.farmeraccounts.core.util.DisplayLanguage
import com.farmeraccounts.databinding.FragmentHomeBinding
import com.farmeraccounts.navigation.Navigator
import com.farmeraccounts.presentation.base.ViewModelFactory
import kotlinx.coroutines.launch

class HomeFragment : Fragment() {

    private var _binding: FragmentHomeBinding? = null
    private val binding get() = _binding!!

    private val viewModel: HomeViewModel by viewModels {
        val app = requireActivity().application as FarmerAccountsApp
        ViewModelFactory(app.container)
    }

    private lateinit var activityAdapter: RecentActivityAdapter
    private var mode = 0
    private var hasLoadedOnce = false

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentHomeBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        (activity as? Navigator)?.setToolbarTitle(getString(R.string.title_home))

        mode = savedInstanceState?.getInt("home_mode") ?: 0
        binding.tvHomeModeLabel.text = DisplayLanguage.text("હિસાબ પસંદ કરો", "Choose accounts")
        binding.spHomeMode.adapter = ArrayAdapter(requireContext(), android.R.layout.simple_spinner_dropdown_item,
            listOf(DisplayLanguage.text("બધું", "All"), DisplayLanguage.text("ટ્રેક્ટર કામ", "Tractor work"), DisplayLanguage.text("મારું ખેતર", "My farm")))
        binding.spHomeMode.setSelection(mode)
        binding.spHomeMode.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                mode = position
                renderMode(viewModel.uiState.value)
            }
        }
        binding.btnRetryHome.text = DisplayLanguage.text("ફરી પ્રયાસ કરો", "Try again")
        binding.btnRetryHome.setOnClickListener { viewModel.refreshDashboard() }
        setupRecyclerView()
        setupButtons()
        observeUiState()
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshDashboard()
    }

    private fun setupRecyclerView() {
        activityAdapter = RecentActivityAdapter()
        binding.rvRecentActivity.apply {
            layoutManager = LinearLayoutManager(requireContext())
            adapter = activityAdapter
        }
    }

    private fun setupButtons() {
        val navigator = activity as? Navigator

        binding.btnMyFarm.setOnClickListener { navigator?.navigateToFarm() }

        binding.btnAddWork.setOnClickListener {
            navigator?.navigateToAddWork()
        }

        binding.btnAddPayment.setOnClickListener {
            navigator?.navigateToRecordPayment()
        }

        binding.btnAddExpense.setOnClickListener {
            navigator?.navigateToRecordExpense()
        }
    }

    private fun observeUiState() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect { state ->
                    if (state.isLoading && hasLoadedOnce) return@collect
                    val unavailable = state.isLoading || state.hasError
                    for (index in 0 until binding.homeContent.childCount) {
                        val child = binding.homeContent.getChildAt(index)
                        if (child !== binding.tvHomeStatus && child !== binding.btnRetryHome) {
                            child.visibility = if (unavailable) View.GONE else View.VISIBLE
                        }
                    }
                    binding.skeletonLoading.root.visibility = if (state.isLoading) View.VISIBLE else View.GONE
                    binding.tvHomeStatus.visibility = if (unavailable) View.VISIBLE else View.GONE
                    binding.btnRetryHome.visibility = if (state.hasError) View.VISIBLE else View.GONE
                    binding.tvHomeStatus.text = if (state.hasError)
                        DisplayLanguage.text("હિસાબ ખોલી શકાયો નથી. તમારી નોંધો બદલાઈ નથી.", "Could not open your accounts. Your records have not changed.")
                    else DisplayLanguage.text("હિસાબ ખોલી રહ્યા છીએ…", "Loading accounts…")
                    if (unavailable) return@collect
                    hasLoadedOnce = true
                    binding.tvHistoryIncomplete.visibility = if (state.historyIncomplete) View.VISIBLE else View.GONE
                    val totals = state.totals

                    // Real dynamic repository figures — zero hardcoded numbers
                    binding.tvTotalOutstanding.text = FinancialFormatters.formatPaiseForLanguage(totals.totalReceivablesPaise)
                    binding.tvTotalRevenue.text = FinancialFormatters.formatPaiseForLanguage(totals.totalWorkRevenuePaise)
                    binding.tvTotalPayments.text = FinancialFormatters.formatPaiseForLanguage(totals.totalPaymentsCollectedPaise)
                    binding.tvTotalAdvances.text = FinancialFormatters.formatPaiseForLanguage(totals.totalAdvancesPaise)
                    binding.tvTotalExpenses.text = FinancialFormatters.formatPaiseForLanguage(if (mode == 1) state.tractorCostPaise else totals.totalExpensesPaise)

                    // Recent activities
                    activityAdapter.submitList(state.recentActivities)
                    binding.tvEmptyActivity.visibility =
                        if (state.recentActivities.isEmpty()) View.VISIBLE else View.GONE
                    renderMode(state)
                }
            }
        }
    }

    private fun renderMode(state: HomeUiState) {
        val b = _binding ?: return
        if (state.isLoading || state.hasError) return
        val farm = mode == 2
        for (index in 0 until b.homeContent.childCount) {
            val child = b.homeContent.getChildAt(index)
            if (child === b.tvHomeModeLabel || child === b.spHomeMode || child === b.btnMyFarm) {
                child.visibility = View.VISIBLE
            } else if (child === b.tvFarmModeSummary) {
                child.visibility = if (farm) View.VISIBLE else View.GONE
            } else if (farm) child.visibility = View.GONE
        }
        if (farm) {
            b.tvHistoryIncomplete.visibility = if (state.historyIncomplete) View.VISIBLE else View.GONE
            val farmSummaryText = DisplayLanguage.text("ખેતર ખર્ચ", "Farm cost") + ": " + FinancialFormatters.formatPaiseForLanguage(state.farmCostPaise) + "\n" +
                DisplayLanguage.text("ચૂકવેલ", "Paid") + ": " + FinancialFormatters.formatPaiseForLanguage(state.farmPaidPaise) + "\n" +
                DisplayLanguage.text("બાકી", "Payable") + ": " + FinancialFormatters.formatPaiseForLanguage(Math.subtractExact(state.farmCostPaise,state.farmPaidPaise))
            b.tvFarmModeSummary.text = farmSummaryText
        } else {
            // State collector rebuilds visibility for all ordinary sections.
            for (index in 0 until b.homeContent.childCount) {
                val child=b.homeContent.getChildAt(index)
                if (child !== b.tvFarmModeSummary && child !== b.tvHomeStatus && child !== b.btnRetryHome && child !== b.skeletonLoading.root && child !== b.tvHistoryIncomplete)
                    child.visibility=View.VISIBLE
            }
            b.tvHistoryIncomplete.visibility = if (state.historyIncomplete) View.VISIBLE else View.GONE
            b.tvEmptyActivity.visibility = if (state.recentActivities.isEmpty()) View.VISIBLE else View.GONE
            b.tvTotalExpenses.text = FinancialFormatters.formatPaiseForLanguage(if (mode == 1) state.tractorCostPaise else state.totals.totalExpensesPaise)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("home_mode", mode)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    companion object {
        fun newInstance() = HomeFragment()
    }
}
