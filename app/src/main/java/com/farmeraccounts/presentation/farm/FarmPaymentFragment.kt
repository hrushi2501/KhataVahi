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
import com.farmeraccounts.core.util.FinancialFormatters.formatPaiseForLanguage
import com.farmeraccounts.core.util.NumericInputNormalizer
import com.farmeraccounts.data.farm.FarmRepository
import com.farmeraccounts.databinding.FragmentFarmBillPaymentBinding
import com.farmeraccounts.domain.farm.BillSummary
import com.farmeraccounts.domain.model.MutationContext
import com.farmeraccounts.domain.model.PaymentMethod
import com.farmeraccounts.navigation.Navigator
import com.farmeraccounts.presentation.base.DurableFormFragment
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import java.time.LocalDate
import java.time.ZoneId

class FarmPaymentFragment : DurableFormFragment() {
    override val draftKind="farm_payment"
    override val draftEntityId: String get()=requireArguments().getString("bill")!!
    private var action: String?=null; private var bill: BillSummary?=null
    private var isSaving = false
    private var activeDatePicker: DatePickerDialog? = null
    private var binding: FragmentFarmBillPaymentBinding?=null
    override fun bindDraftAction(actionId: String) { action=actionId }
    private val repo get()=FarmRepository((requireActivity().application as FarmerAccountsApp).container.database)
    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?): View=FragmentFarmBillPaymentBinding.inflate(inflater,container,false).also { binding=it }.root
    override fun onViewCreated(view: View, state: Bundle?) {
        val b=requireNotNull(binding)
        (activity as? Navigator)?.setToolbarTitle(getString(R.string.farm_record_payment))
        b.spBillPaymentMethod.adapter=ArrayAdapter(requireContext(),android.R.layout.simple_spinner_dropdown_item,PaymentMethod.entries.map { it.bilingualTitle() })
        b.etBillPaymentDate.setText(LocalDate.now(ZoneId.of("Asia/Kolkata")).toString()); b.tvFarmPaymentError.visibility=View.GONE
        b.etBillPaymentDate.isFocusable = false
        b.etBillPaymentDate.isClickable = true
        b.etBillPaymentDate.setOnClickListener {
            val current = runCatching { LocalDate.parse(NumericInputNormalizer.normalizeDigits(b.etBillPaymentDate.text?.toString()).trim()) }
                .getOrElse { LocalDate.now(ZoneId.of("Asia/Kolkata")) }
            activeDatePicker?.dismiss()
            activeDatePicker = DatePickerDialog(
                requireContext(),
                { _, year, month, dayOfMonth ->
                    b.etBillPaymentDate.setText(LocalDate.of(year, month + 1, dayOfMonth).toString())
                },
                current.year, current.monthValue - 1, current.dayOfMonth
            ).apply {
                setOnDismissListener { if (activeDatePicker === this) activeDatePicker = null }
                show()
            }
        }
        super.onViewCreated(view,state)
        b.btnSaveBillPayment.isEnabled=false
        viewLifecycleOwner.lifecycleScope.launch {
            try { bill=repo.getBill(draftEntityId); val outstandingText = getString(R.string.farm_payable) + ": " + formatPaiseForLanguage(bill!!.payablePaise); b.tvBillOutstanding.text = outstandingText; b.btnSaveBillPayment.isEnabled=true }
            catch (_:Exception) { b.tvFarmPaymentError.text=text("બિલ ખોલી શકાયું નથી", "Could not load bill"); b.tvFarmPaymentError.visibility=View.VISIBLE }
        }
        b.btnSaveBillPayment.setOnClickListener {
            if (isSaving) return@setOnClickListener
            afterDraftSaved { save() }
        }
    }
    override fun draftExtras(): JsonObject=buildJsonObject { put("method",binding?.spBillPaymentMethod?.selectedItemPosition ?: 0) }
    override fun restoreDraftExtras(extras: JsonObject) { binding?.spBillPaymentMethod?.setSelection(extras["method"]?.jsonPrimitive?.intOrNull ?: 0) }
    private fun save() {
        val b=binding ?: return; val draft=action ?: return; val current=bill ?: return
        if (isSaving) return
        isSaving = true
        b.btnSaveBillPayment.isEnabled=false
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val amount=(NumericInputNormalizer.parseMoney(b.etBillPayment.text?.toString()) as? NumericInputNormalizer.ParseResult.Valid)?.value ?: error("amount")
                val date=LocalDate.parse(NumericInputNormalizer.normalizeDigits(b.etBillPaymentDate.text?.toString()).trim()).atStartOfDay(ZoneId.of("Asia/Kolkata")).toInstant().toEpochMilli()
                repo.recordPayment(MutationContext(draft),current.id,amount,date,PaymentMethod.entries[b.spBillPaymentMethod.selectedItemPosition],current.version)
                finishSavedDraft()
            } catch (cancelled: kotlinx.coroutines.CancellationException) { isSaving = false; throw cancelled } catch (_:Exception) { isSaving = false; b.tvFarmPaymentError.text=text("રકમ અને તારીખ તપાસો અથવા બિલ ફરી ખોલો", "Check the amount and date or reopen the bill"); b.tvFarmPaymentError.visibility=View.VISIBLE; b.btnSaveBillPayment.isEnabled=true }
        }
    }
    override fun onDestroyView() { activeDatePicker?.dismiss(); activeDatePicker = null; binding=null; super.onDestroyView() }
    companion object { fun newInstance(billId:String)=FarmPaymentFragment().apply { arguments=Bundle().apply { putString("bill",billId) } } }
}
