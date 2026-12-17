package com.farmeraccounts.presentation.farm

import android.app.DatePickerDialog
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import androidx.lifecycle.lifecycleScope
import com.farmeraccounts.FarmerAccountsApp
import com.farmeraccounts.R
import com.farmeraccounts.core.util.DisplayLanguage.text
import com.farmeraccounts.core.util.NumericInputNormalizer
import com.farmeraccounts.data.farm.FarmRepository
import com.farmeraccounts.data.farm.FarmFieldEntity
import com.farmeraccounts.data.farm.CropSeasonEntity
import com.farmeraccounts.data.local.db.entity.TractorEntity
import com.farmeraccounts.databinding.FragmentFarmBillBinding
import com.farmeraccounts.domain.farm.*
import com.farmeraccounts.domain.model.*
import com.farmeraccounts.navigation.Navigator
import com.farmeraccounts.presentation.base.DurableFormFragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class FarmBillFragment : DurableFormFragment() {
    private val referenceRetry = MutableStateFlow(0)
    private var referenceFailed = false
    private var referencesLoading = true
    private var updatingChoices = false
    private var isSaving = false
    private var activeDatePicker: DatePickerDialog? = null
    override val draftKind="farm_bill"
    private var action: String?=null
    override fun bindDraftAction(actionId: String) { action=actionId }
    private var binding: FragmentFarmBillBinding?=null
    private var fields: List<FarmFieldEntity> = emptyList()
    private var seasons: List<CropSeasonEntity> = emptyList()
    private var tractors: List<TractorEntity> = emptyList()
    private var savedField: String?=null; private var savedSeason: String?=null; private var savedTractor: String?=null
    private val db get()=(requireActivity().application as FarmerAccountsApp).container.database
    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?): View = FragmentFarmBillBinding.inflate(inflater,container,false).also { binding=it }.root
    override fun onViewCreated(view: View, state: Bundle?) {
        val b=requireNotNull(binding)
        (activity as? Navigator)?.setToolbarTitle(getString(R.string.farm_new_bill))
        fun choices(spinner: android.widget.Spinner, labels: List<String>) { spinner.adapter=ArrayAdapter(requireContext(),android.R.layout.simple_spinner_dropdown_item,labels) }
        choices(b.spPurpose,listOf(text("મારું ખેતર", "My farm"), text("ટ્રેક્ટર કામ", "Tractor work"),text("સાંઝો ખર્ચ", "Shared")))
        choices(b.spCategory,ExpenseCategory.entries.map { it.bilingualTitle() })
        choices(b.spCostClass,listOf(text("સામાન્ય ખર્ચ", "Routine cost"),text("સુધારણા", "Improvement")))
        choices(b.spPaidStatus,listOf(text("હમણાં ચૂકવેલ", "Paid now"),text("થોડું ચૂકવેલ", "Partly paid"),text("પછી ચૂકવવું", "Pay later")))
        choices(b.spPaymentMethod,PaymentMethod.entries.map { it.bilingualTitle() })
        if(b.etBillDate.text.isNullOrEmpty()) b.etBillDate.setText(LocalDate.now(ZoneId.of("Asia/Kolkata")).toString())
        b.etBillDate.isFocusable = false
        b.etBillDate.isClickable = true
        b.etBillDate.setOnClickListener {
            val current = runCatching { LocalDate.parse(NumericInputNormalizer.normalizeDigits(b.etBillDate.text?.toString()).trim()) }
                .getOrElse { LocalDate.now(ZoneId.of("Asia/Kolkata")) }
            activeDatePicker?.dismiss()
            activeDatePicker = DatePickerDialog(
                requireContext(),
                { _, year, month, dayOfMonth ->
                    b.etBillDate.setText(LocalDate.of(year, month + 1, dayOfMonth).toString())
                },
                current.year, current.monthValue - 1, current.dayOfMonth
            ).apply {
                setOnDismissListener { if (activeDatePicker === this) activeDatePicker = null }
                show()
            }
        }
        b.tvFarmSaveError.visibility=View.GONE
        b.btnSaveBill.isEnabled=false
        super.onViewCreated(view,state)
        fun labels(names: List<String>, id: String?, ids: List<String>): List<String> =
            listOf(text("કોઈ નહીં", "None")) + names + if (id != null && id !in ids)
                listOf(text("પસંદગી ઉપલબ્ધ નથી — ફરી પસંદ કરો", "Choice unavailable — select again")) else emptyList()
        fun updateSave() {
            val missing = savedField != null && fields.none { it.id == savedField } ||
                savedSeason != null && seasons.none { it.id == savedSeason } ||
                savedTractor != null && tractors.none { it.id == savedTractor }
            b.btnSaveBill.isEnabled = !referencesLoading && !referenceFailed && !missing
            if (missing && !referenceFailed) {
                b.tvFarmSaveError.text = text("પસંદગી ઉપલબ્ધ નથી. ફરી પસંદ કરો", "A choice is unavailable. Select it again")
                b.tvFarmSaveError.visibility = View.VISIBLE
            } else if (!referenceFailed) b.tvFarmSaveError.visibility = View.GONE
        }
        fun <T> listen(spinner: android.widget.Spinner, rows: () -> List<T>, getId: (T) -> String, current: () -> String?, change: (String?) -> Unit) {
            spinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
                override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                    if (updatingChoices) return
                    // The extra final row represents an unavailable prior choice.
                    val list = rows()
                    val next = ReferenceSelection.idAt(position, list.map(getId), current())
                    change(next); updateSave()
                }
            }
        }
        listen(b.spField, { fields }, { it.id }, { savedField }) { savedField = it }
        listen(b.spSeason, { seasons }, { it.id }, { savedSeason }) { savedSeason = it }
        listen(b.spTractor, { tractors }, { it.id }, { savedTractor }) { savedTractor = it }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                referenceRetry.flatMapLatest {
                    combine(db.farmDao().observeFields(), db.farmDao().observeSeasons(), db.tractorDao().getAllActiveFlow()) { f, s, t -> Triple(f, s, t) }
                        .onStart {
                            referencesLoading = true; referenceFailed = false
                            showReferenceStatus(true, false) { referenceRetry.value++ }; updateSave()
                        }
                        .catch { error ->
                            if (error is kotlinx.coroutines.CancellationException) throw error
                            referencesLoading = false; referenceFailed = true
                            showReferenceStatus(false, true) { referenceRetry.value++ }; updateSave()
                        }
                }.collect { (newFields, newSeasons, newTractors) ->
                    fields = newFields; seasons = newSeasons; tractors = newTractors
                    updatingChoices = true
                    try {
                        choices(b.spField, labels(fields.map { it.name }, savedField, fields.map { it.id }))
                        choices(b.spSeason, labels(seasons.map { it.name }, savedSeason, seasons.map { it.id }))
                        choices(b.spTractor, labels(tractors.map { localizedTractorName(it.displayName) }, savedTractor, tractors.map { it.id }))
                        b.spField.setSelection(ReferenceSelection.position(savedField, fields.map { it.id }))
                        b.spSeason.setSelection(ReferenceSelection.position(savedSeason, seasons.map { it.id }))
                        b.spTractor.setSelection(ReferenceSelection.position(savedTractor, tractors.map { it.id }))
                    } finally { updatingChoices = false }
                    referencesLoading = false; referenceFailed = false
                    showReferenceStatus(false, false) { referenceRetry.value++ }; updateSave()
                }
            }
        }
        b.btnSaveBill.setOnClickListener {
            if (isSaving) return@setOnClickListener
            afterDraftSaved { save() }
        }
    }
    override fun draftExtras(): JsonObject = binding?.let { b -> buildJsonObject {
        put("purpose",b.spPurpose.selectedItemPosition); put("category",b.spCategory.selectedItemPosition); put("class",b.spCostClass.selectedItemPosition)
        put("status",b.spPaidStatus.selectedItemPosition); put("method",b.spPaymentMethod.selectedItemPosition)
        put("field", savedField); put("season", savedSeason); put("tractor", savedTractor)
    }} ?: buildJsonObject { }
    override fun restoreDraftExtras(extras: JsonObject) { binding?.let { b ->
        fun n(key:String)=extras[key]?.jsonPrimitive?.intOrNull ?: 0
        b.spPurpose.setSelection(n("purpose")); b.spCategory.setSelection(n("category")); b.spCostClass.setSelection(n("class")); b.spPaidStatus.setSelection(n("status")); b.spPaymentMethod.setSelection(n("method"))
        savedField=extras["field"]?.jsonPrimitive?.contentOrNull; savedSeason=extras["season"]?.jsonPrimitive?.contentOrNull; savedTractor=extras["tractor"]?.jsonPrimitive?.contentOrNull
        // Rebuild after restoring IDs, including missing selections, even when sources
        // emitted before the durable draft finished loading.
        referenceRetry.value++
    }}
    private fun localizedTractorName(displayName: String): String = when (displayName) {
        "મોટો ટ્રેક્ટર (Big Tractor)" -> text("મોટો ટ્રેક્ટર", "Big Tractor")
        "નાનો ટ્રેક્ટર (Mini Tractor)" -> text("નાનો ટ્રેક્ટર", "Mini Tractor")
        else -> displayName
    }

    private fun save() {
        val b=binding ?: return; val id=action ?: return
        if (isSaving) return
        if (referencesLoading || referenceFailed ||
            savedField?.let { id -> fields.none { it.id == id } } == true ||
            savedSeason?.let { id -> seasons.none { it.id == id } } == true ||
            savedTractor?.let { id -> tractors.none { it.id == id } } == true) return
        isSaving = true
        b.btnSaveBill.isEnabled=false; b.tvFarmSaveError.visibility=View.GONE
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                fun money(value: CharSequence?): Long = (NumericInputNormalizer.parseMoney(value?.toString()) as? NumericInputNormalizer.ParseResult.Valid)?.value ?: error("amount")
                fun stable(role:String)=UUID.nameUUIDFromBytes("farm:$id:$role".toByteArray(Charsets.UTF_8)).toString()
                val amount=money(b.etBillAmount.text); require(amount>0)
                val tractorShare=if(b.spPurpose.selectedItemPosition==2) money(b.etTractorShare.text) else if(b.spPurpose.selectedItemPosition==1) amount else 0L
                require(tractorShare in 0..amount && (b.spPurpose.selectedItemPosition!=2 || tractorShare>0 && tractorShare<amount))
                val paid=when(b.spPaidStatus.selectedItemPosition) { 0->amount; 1->money(b.etPaidAmount.text); else->0L }; require(paid in 0..amount)
                val date=LocalDate.parse(NumericInputNormalizer.normalizeDigits(b.etBillDate.text?.toString()).trim()).atStartOfDay(ZoneId.of("Asia/Kolkata")).toInstant().toEpochMilli()
                val field=savedField; val season=savedSeason
                val tractor=savedTractor
                require(savedField==null || fields.any { it.id==savedField }); require(savedSeason==null || seasons.any { it.id==savedSeason }); require(savedTractor==null || tractors.any { it.id==savedTractor })
                val allocations=buildList {
                    if(tractorShare>0) add(BillAllocation(stable("tractor"),ExpensePurpose.TRACTOR_BUSINESS.name,tractorShare,tractorId=tractor))
                    if(amount>tractorShare) add(BillAllocation(stable("farm"),ExpensePurpose.OWN_FARM.name,amount-tractorShare,fieldId=field,seasonId=season))
                }
                FarmRepository(db).createBill(MutationContext(id),CreateBillCommand(id=stable("bill"),category=ExpenseCategory.entries[b.spCategory.selectedItemPosition],amountPaise=amount,date=date,allocations=allocations,paidNowPaise=paid,paymentMethod=PaymentMethod.entries[b.spPaymentMethod.selectedItemPosition],costClass=CostClass.entries[b.spCostClass.selectedItemPosition],supplier=b.etSupplier.text?.toString()?.trim()?.ifEmpty { null },billReference=b.etBillReference.text?.toString()?.trim()?.ifEmpty { null },notes=b.etBillNotes.text?.toString()?.trim()?.ifEmpty { null }))
                finishSavedDraft()
            } catch (cancelled: kotlinx.coroutines.CancellationException) { isSaving = false; throw cancelled } catch (_: Exception) { isSaving = false; b.tvFarmSaveError.text=text("રકમ, તારીખ અને પસંદગી તપાસો", "Check amounts, date and choices"); b.tvFarmSaveError.visibility=View.VISIBLE
                b.btnSaveBill.isEnabled = !referencesLoading && !referenceFailed &&
                    (savedField == null || fields.any { it.id == savedField }) &&
                    (savedSeason == null || seasons.any { it.id == savedSeason }) &&
                    (savedTractor == null || tractors.any { it.id == savedTractor }) }
        }
    }
    override fun onDestroyView() { activeDatePicker?.dismiss(); activeDatePicker = null; binding=null; super.onDestroyView() }
}
