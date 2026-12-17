package com.farmeraccounts.presentation.farm

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ArrayAdapter
import android.widget.AdapterView
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.appcompat.app.AlertDialog
import com.farmeraccounts.FarmerAccountsApp
import com.farmeraccounts.R
import com.farmeraccounts.core.util.DisplayLanguage.text
import com.farmeraccounts.core.util.FinancialFormatters.formatPaiseForLanguage
import com.farmeraccounts.data.farm.*
import com.farmeraccounts.databinding.FragmentFarmBinding
import com.farmeraccounts.databinding.ItemFarmBillBinding
import com.farmeraccounts.domain.farm.BillSummary
import com.farmeraccounts.domain.model.MutationContext
import com.farmeraccounts.navigation.Navigator
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.util.UUID

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class FarmFragment : Fragment() {
    private val retry = MutableStateFlow(0)
    private val selectedSeason = MutableStateFlow<String?>(null)
    private var seasons: List<CropSeasonEntity> = emptyList()
    private var seasonAdapterInitialized = false
    private var activeDialog: AlertDialog? = null
    private var binding: FragmentFarmBinding? = null
    private val db get() = (requireActivity().application as FarmerAccountsApp).container.database
    private val repo get() = FarmRepository(db)
    private val navigator get() = activity as? Navigator
    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?): View = FragmentFarmBinding.inflate(inflater,container,false).also { binding=it }.root
    override fun onViewCreated(view: View, state: Bundle?) {
        super.onViewCreated(view,state)
        navigator?.setToolbarTitle(getString(R.string.farm_title))
        val b=requireNotNull(binding)
        selectedSeason.value = state?.getString("farm_selected_season")
        b.spFarmSeasonFilter.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (!seasonAdapterInitialized) return
                val selected = seasons.getOrNull(position - 1)?.id
                if (selectedSeason.value != selected) selectedSeason.value = selected
            }
        }
        val adapter=BillsAdapter({ navigator?.navigateToFarmPayment(it.id) }, { navigator?.navigateToFarmAdjustment(it.id) })
        b.rvFarmBills.layoutManager=LinearLayoutManager(requireContext()); b.rvFarmBills.adapter=adapter
        b.tvFarmLoadState.setOnClickListener { retry.value += 1 }
        b.btnNewFarmBill.setOnClickListener { navigator?.navigateToFarmBill() }
        b.btnAddField.setOnClickListener { addName(false) }
        b.btnAddSeason.setOnClickListener { addName(true) }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                retry.flatMapLatest {
                    combine(repo.observeFarmSnapshots(), repo.observeSeasons(), selectedSeason) { snapshots, availableSeasons, seasonId ->
                        val farmBills = snapshots.mapNotNull { snapshot ->
                            val lines = snapshot.bill.allocations.filter {
                                it.purpose == com.farmeraccounts.domain.farm.ExpensePurpose.OWN_FARM.name &&
                                    (seasonId == null || it.seasonId == seasonId)
                            }
                            if (lines.isEmpty()) null else {
                                val cost = lines.fold(0L) { sum, line -> Math.addExact(sum, line.amountPaise) }
                                val paid = lines.fold(0L) { sum, line -> Math.addExact(sum, snapshot.paidByAllocation[line.id] ?: 0L) }
                                check(paid in 0..cost) { "Farm allocation needs review" }
                                FarmBillUi(snapshot.bill, cost, paid)
                            }
                        }
                        val overhead = snapshots.flatMap { it.bill.allocations }.filter {
                            it.purpose == com.farmeraccounts.domain.farm.ExpensePurpose.OWN_FARM.name && it.seasonId == null
                        }.fold(0L) { sum, line -> Math.addExact(sum, line.amountPaise) }
                        val total = farmBills.fold(0L) { sum, row -> Math.addExact(sum, row.cost) }
                        val paid = farmBills.fold(0L) { sum, row -> Math.addExact(sum, row.paid) }
                        val routine=farmBills.filter { it.bill.costClass == "ROUTINE" }.fold(0L) { sum,row -> Math.addExact(sum,row.cost) }
                        val improvement=farmBills.filter { it.bill.costClass == "IMPROVEMENT" }.fold(0L) { sum,row -> Math.addExact(sum,row.cost) }
                        check(Math.addExact(routine,improvement)==total) { "Unknown expense class" }
                        FarmScreen(farmBills, total, paid, Math.subtractExact(total, paid), overhead, routine, improvement, availableSeasons, seasonId)
                    }.catch { showFarmError(adapter) }
                }.collect { screen ->
                    if (!seasonAdapterInitialized || seasons != screen.seasons) {
                        seasons = screen.seasons
                        b.spFarmSeasonFilter.adapter = ArrayAdapter(requireContext(), android.R.layout.simple_spinner_dropdown_item,
                            listOf(text("બધી સીઝન", "All seasons")) + seasons.map { it.name })
                        b.spFarmSeasonFilter.setSelection((seasons.indexOfFirst { it.id == screen.seasonId } + 1).coerceAtLeast(0))
                        seasonAdapterInitialized = true
                    }
                    adapter.items=screen.bills
                    val summaryText = text("ખેતર ખર્ચ", "Farm cost")+": ${formatPaiseForLanguage(screen.total)}\n"+
                        text("ચૂકવેલ", "Paid")+": ${formatPaiseForLanguage(screen.paid)}\n"+
                        text("બાકી", "Payable")+": ${formatPaiseForLanguage(screen.due)}\n"+
                        text("નિયમિત ખર્ચ", "Routine cost")+": ${formatPaiseForLanguage(screen.routine)}\n"+
                        text("સુધારણા ખરીદી", "Improvement purchases")+": ${formatPaiseForLanguage(screen.improvement)}\n"+
                        text("સીઝન વગરનો ખર્ચ", "Unassigned farm overhead")+": ${formatPaiseForLanguage(screen.overhead)}"
                    binding?.tvFarmSummary?.text = summaryText
                    binding?.tvFarmLoadState?.visibility=if(screen.bills.isEmpty()) View.VISIBLE else View.GONE
                    if(screen.bills.isEmpty()) binding?.tvFarmLoadState?.text=text("હજી કોઈ ખેતર બિલ નથી", "No farm bills yet")
                }
            }
        }
    }
    private fun showFarmError(adapter: BillsAdapter) {
        adapter.items = emptyList()
        binding?.tvFarmSummary?.text = ""
        binding?.tvFarmLoadState?.visibility = View.VISIBLE
        binding?.tvFarmLoadState?.text = text("બિલ ખોલી શકાયાં નથી. ફરી પ્રયાસ કરવા સ્પર્શ કરો", "Could not load bills. Tap to retry")
    }

    private fun addName(season: Boolean) {
        val input=EditText(requireContext()).apply { minHeight=(56*resources.displayMetrics.density).toInt(); textSize=18f; hint=if(season) text("સીઝનનું નામ", "Season name") else text("ખેતરનું નામ", "Field name") }
        val crop=EditText(requireContext()).apply { minHeight=(56*resources.displayMetrics.density).toInt(); textSize=18f; hint=text("પાક", "Crop") }
        val box=LinearLayout(requireContext()).apply { orientation=LinearLayout.VERTICAL; setPadding(24,8,24,8); addView(input); if(season)addView(crop) }
        val action=MutationContext(UUID.randomUUID().toString())
        val id=UUID.randomUUID().toString()
        activeDialog?.dismiss()
        val dialog = MaterialAlertDialogBuilder(requireContext()).setTitle(if(season) R.string.farm_add_season else R.string.farm_add_field).setView(box)
            .setNegativeButton(android.R.string.cancel,null).setPositiveButton(android.R.string.ok, null).create()
        dialog.setOnDismissListener { if (activeDialog === dialog) activeDialog = null }
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val name=input.text.toString().trim(); val cropName=crop.text.toString().trim()
                if (name.isBlank()) {
                    input.error = text("નામ દાખલ કરો", "Enter a name")
                    input.requestFocus()
                    return@setOnClickListener
                }
                dialog.dismiss()
                viewLifecycleOwner.lifecycleScope.launch {
                    try {
                        if(season) repo.createSeason(action,CropSeasonEntity(id=id,name=name,crop=cropName,startDate=System.currentTimeMillis()))
                        else repo.createField(action,FarmFieldEntity(id=id,name=name))
                    } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled } catch (_: Exception) { if (isAdded) android.widget.Toast.makeText(requireContext(),R.string.save_failed,android.widget.Toast.LENGTH_LONG).show() }
                }
            }
        }
        activeDialog = dialog
        dialog.show()
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("farm_selected_season", selectedSeason.value)
        super.onSaveInstanceState(outState)
    }
    override fun onDestroyView() {
        activeDialog?.dismiss()
        activeDialog = null
        binding=null
        super.onDestroyView()
    }

    private data class FarmScreen(val bills: List<FarmBillUi>, val total: Long, val paid: Long, val due: Long,
        val overhead: Long, val routine: Long, val improvement: Long, val seasons: List<CropSeasonEntity>, val seasonId: String?)

    private data class FarmBillUi(val bill: BillSummary,val cost: Long,val paid: Long)

    private class BillsAdapter(private val pay: (BillSummary)->Unit, private val adjust: (BillSummary)->Unit) : RecyclerView.Adapter<BillsAdapter.Holder>() {
        var items: List<FarmBillUi> = emptyList(); set(value) { field=value; notifyDataSetChanged() }
        class Holder(val b: ItemFarmBillBinding):RecyclerView.ViewHolder(b.root)
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int)=Holder(ItemFarmBillBinding.inflate(LayoutInflater.from(parent.context),parent,false))
        override fun getItemCount()=items.size
        override fun onBindViewHolder(holder: Holder, position: Int) {
            val row=items[position]; val item=row.bill; val b=holder.b
            val category=com.farmeraccounts.domain.model.ExpenseCategory.entries.firstOrNull { it.name==item.category }
            b.tvBillLabel.text=category?.bilingualTitle() ?: item.category
            val amountsText = text("ખર્ચ", "Cost")+": ${formatPaiseForLanguage(row.cost)}\n"+text("ચૂકવેલ", "Paid")+": ${formatPaiseForLanguage(row.paid)}\n"+text("બાકી", "Payable")+": ${formatPaiseForLanguage(Math.subtractExact(row.cost,row.paid))}"
            b.tvBillAmounts.text = amountsText
            b.tvBillReview.visibility=if(item.reviewLegacyPurpose) View.VISIBLE else View.GONE
            b.btnBillPayment.isEnabled=item.payablePaise>0; b.btnBillPayment.setOnClickListener { pay(item) }
            b.btnAdjustBill.visibility=View.VISIBLE
            b.btnAdjustBill.setOnClickListener { adjust(item) }
        }
    }
}
