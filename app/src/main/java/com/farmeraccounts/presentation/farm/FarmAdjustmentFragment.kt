package com.farmeraccounts.presentation.farm

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import androidx.lifecycle.lifecycleScope
import com.farmeraccounts.FarmerAccountsApp
import com.farmeraccounts.R
import com.farmeraccounts.core.util.DisplayLanguage.text
import com.farmeraccounts.core.util.FinancialFormatters.formatPaiseToRupees
import com.farmeraccounts.core.util.NumericInputNormalizer
import com.farmeraccounts.data.farm.ExpenseEventEntity
import com.farmeraccounts.data.farm.FarmRepository
import com.farmeraccounts.databinding.FragmentFarmAdjustmentBinding
import com.farmeraccounts.domain.farm.*
import com.farmeraccounts.domain.model.MutationContext
import com.farmeraccounts.navigation.Navigator
import com.farmeraccounts.presentation.base.DurableFormFragment
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import java.time.LocalDate
import java.time.ZoneId

class FarmAdjustmentFragment : DurableFormFragment() {
    override val draftKind="farm_adjustment"
    override val draftEntityId get()=requireArguments().getString("bill")!!
    private var action:String?=null; private var bill:BillSummary?=null
    private var payments:List<ExpenseEventEntity> = emptyList(); private var savedPayment:String?=null
    private val allocationInputs=linkedMapOf<String,android.widget.EditText>()
    private var savedAllocations:Map<String,String> = emptyMap()
    private val allocationPurposes=linkedMapOf<String,android.widget.Spinner>()
    private var savedPurposes:Map<String,String> = emptyMap()
    private var binding:FragmentFarmAdjustmentBinding?=null
    private val db get()=(requireActivity().application as FarmerAccountsApp).container.database
    private val repo get()=FarmRepository(db)
    override fun bindDraftAction(actionId:String) { action=actionId }
    override fun onCreateView(inflater:LayoutInflater, container:ViewGroup?, state:Bundle?):View=FragmentFarmAdjustmentBinding.inflate(inflater,container,false).also { binding=it }.root
    override fun onViewCreated(view:View,state:Bundle?) {
        val b=requireNotNull(binding); (activity as? Navigator)?.setToolbarTitle(getString(R.string.farm_adjust_bill))
        b.tvAdjustmentType.text=text("સુધારાનો પ્રકાર", "Correction type")
        b.tvAdjustmentPayment.text=text("પરત માટે મૂળ ચૂકવણી", "Original payment for refund or reversal")
        b.spAdjustmentType.adapter=ArrayAdapter(requireContext(),android.R.layout.simple_spinner_dropdown_item,listOf(text("બિલની રકમ ઘટાડો", "Reduce bill"),text("બિલની રકમ વધારો", "Increase bill"),text("રોકડ પરત મળ્યું", "Cash refund"),text("ચૂકવણી સુધારો", "Reverse payment"),text("ફાળવણી બદલો", "Reclassify allocation")))
        b.etAdjustmentDate.setText(LocalDate.now(ZoneId.of("Asia/Kolkata")).toString()); b.btnSaveAdjustment.isEnabled=false
        super.onViewCreated(view,state)
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                bill=repo.getBill(draftEntityId); payments=db.farmDao().events(draftEntityId).filter { it.eventType=="PAYMENT" && !it.isDeleted }
                b.tvAdjustmentBalance.text=text("બિલ", "Bill")+": ${formatPaiseToRupees(bill!!.effectiveCostPaise)}  "+text("ચૂકવેલ", "Paid")+": ${formatPaiseToRupees(bill!!.paidPaise)}"
                b.spAdjustmentPayment.adapter=ArrayAdapter(requireContext(),android.R.layout.simple_spinner_dropdown_item,listOf(text("ચૂકવણી પસંદ કરો", "Select payment"))+payments.map { "${java.time.Instant.ofEpochMilli(it.eventDate).atZone(ZoneId.of("Asia/Kolkata")).toLocalDate()} · ${formatPaiseToRupees(it.amountPaise)}" })
                b.spAdjustmentPayment.setSelection((payments.indexOfFirst { it.id==savedPayment }+1).coerceAtLeast(0))
                allocationInputs.clear(); allocationPurposes.clear(); b.allocationEditor.removeAllViews()
                if (bill!!.allocations.isNotEmpty()) {
                    val heading=android.widget.TextView(requireContext()).apply { textSize=18f; text=text("દરેક ફાળવણીની નવી રકમ દાખલ કરો", "Enter each updated allocation") }
                    b.allocationEditor.addView(heading)
                    bill!!.allocations.forEachIndexed { index, line ->
                        val field=android.widget.EditText(requireContext()).apply {
                            this.id=resources.getIdentifier("farm_adjust_alloc_$index", "id", requireContext().packageName)
                            check(this.id != 0); minHeight=(56*resources.displayMetrics.density).toInt(); textSize=18f
                            inputType=android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
                            hint=if(line.purpose==ExpensePurpose.OWN_FARM.name) text("ખેતર હિસ્સો", "Farm share") else text("ટ્રેક્ટર હિસ્સો", "Tractor share")
                            setText(savedAllocations[line.id] ?: "${line.amountPaise / 100}.${(line.amountPaise % 100).toString().padStart(2,'0')}")
                        }
                        val purpose=android.widget.Spinner(requireContext()).apply {
                            minimumHeight=(56*resources.displayMetrics.density).toInt()
                            adapter=ArrayAdapter(requireContext(),android.R.layout.simple_spinner_dropdown_item,
                                listOf(text("ટ્રેક્ટર કામ", "Tractor work"), text("મારું ખેતર", "My farm")))
                            setSelection(if ((savedPurposes[line.id] ?: line.purpose)==ExpensePurpose.OWN_FARM.name) 1 else 0)
                            isEnabled=b.spAdjustmentType.selectedItemPosition==4
                            contentDescription=text("ફાળવણીનો હેતુ", "Allocation purpose")
                        }
                        allocationPurposes[line.id]=purpose; b.allocationEditor.addView(purpose)
                        allocationInputs[line.id]=field; b.allocationEditor.addView(field)
                    }
                }
                b.spAdjustmentType.onItemSelectedListener=object : android.widget.AdapterView.OnItemSelectedListener {
                    override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
                    override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                        allocationPurposes.values.forEach { it.isEnabled=position==4 }
                    }
                }
                b.btnSaveAdjustment.isEnabled=true
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled } catch (_:Exception) { b.tvAdjustmentError.text=text("બિલ ખોલી શકાયું નથી", "Could not load bill"); b.tvAdjustmentError.visibility=View.VISIBLE }
        }
        b.btnSaveAdjustment.setOnClickListener { afterDraftSaved { save() } }
    }
    override fun draftExtras():JsonObject=buildJsonObject {
        put("type",binding?.spAdjustmentType?.selectedItemPosition ?: 0)
        put("payment",payments.getOrNull((binding?.spAdjustmentPayment?.selectedItemPosition ?: 0)-1)?.id ?: savedPayment)
        put("purposes",buildJsonObject { (if(allocationPurposes.isEmpty()) savedPurposes else allocationPurposes.mapValues { if(it.value.selectedItemPosition==1) ExpensePurpose.OWN_FARM.name else ExpensePurpose.TRACTOR_BUSINESS.name }).forEach { (id,value)->put(id,value) } })
        put("allocations",buildJsonObject { (if(allocationInputs.isEmpty()) savedAllocations else allocationInputs.mapValues { it.value.text.toString() }).forEach { (id,value)->put(id,value) } })
    }
    override fun restoreDraftExtras(extras:JsonObject) { binding?.spAdjustmentType?.setSelection(extras["type"]?.jsonPrimitive?.intOrNull ?: 0); savedPayment=extras["payment"]?.jsonPrimitive?.contentOrNull; savedPurposes=(extras["purposes"] as? JsonObject)?.mapValues { it.value.jsonPrimitive.content } ?: emptyMap(); allocationPurposes.forEach { (id,view)-> savedPurposes[id]?.let { view.setSelection(if(it==ExpensePurpose.OWN_FARM.name) 1 else 0) } }; savedAllocations=(extras["allocations"] as? JsonObject)?.mapValues { it.value.jsonPrimitive.content } ?: emptyMap(); allocationInputs.forEach { (id,field)->savedAllocations[id]?.let(field::setText) }; if(payments.isNotEmpty()) binding?.spAdjustmentPayment?.setSelection((payments.indexOfFirst { it.id==savedPayment }+1).coerceAtLeast(0)) }
    private fun save() {
        val b=binding ?: return; val id=action ?: return; val current=bill ?: return
        b.btnSaveAdjustment.isEnabled=false; b.tvAdjustmentError.visibility=View.GONE
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val type=listOf(ExpenseEventType.BILL_CREDIT,ExpenseEventType.BILL_DEBIT,ExpenseEventType.CASH_REFUND,ExpenseEventType.PAYMENT_REVERSAL,ExpenseEventType.ALLOCATION_RECLASSIFICATION)[b.spAdjustmentType.selectedItemPosition]
                val enteredAmount=(NumericInputNormalizer.parseMoney(b.etAdjustmentAmount.text?.toString()) as? NumericInputNormalizer.ParseResult.Valid)?.value
                val date=LocalDate.parse(b.etAdjustmentDate.text.toString()).atStartOfDay(ZoneId.of("Asia/Kolkata")).toInstant().toEpochMilli()
                val reference=if(type==ExpenseEventType.CASH_REFUND || type==ExpenseEventType.PAYMENT_REVERSAL) payments.getOrNull(b.spAdjustmentPayment.selectedItemPosition-1)?.id ?: error("payment") else null
                val needsAllocation=type in listOf(ExpenseEventType.BILL_CREDIT,ExpenseEventType.BILL_DEBIT,ExpenseEventType.ALLOCATION_RECLASSIFICATION)
                val allocations=if(needsAllocation) {
                    if(current.allocations.size==1 && type!=ExpenseEventType.ALLOCATION_RECLASSIFICATION) {
                        val amount=enteredAmount ?: error("amount")
                        val adjusted=if(type==ExpenseEventType.BILL_CREDIT) Math.subtractExact(current.effectiveCostPaise,amount) else Math.addExact(current.effectiveCostPaise,amount)
                        require(adjusted>=0L); if(adjusted==0L) emptyList() else listOf(current.allocations.single().copy(amountPaise=adjusted))
                    } else current.allocations.mapNotNull { line ->
                        val input=allocationInputs[line.id]?.text?.toString() ?: error("allocation")
                        val value=(NumericInputNormalizer.parseMoney(input) as? NumericInputNormalizer.ParseResult.Valid)?.value ?: error("allocation")
                        require(value>=0L)
                        val purpose=if(type==ExpenseEventType.ALLOCATION_RECLASSIFICATION && allocationPurposes[line.id]?.selectedItemPosition==1) ExpensePurpose.OWN_FARM.name
                            else if(type==ExpenseEventType.ALLOCATION_RECLASSIFICATION) ExpensePurpose.TRACTOR_BUSINESS.name else line.purpose
                        val changed=purpose!=line.purpose
                        val newId=if(changed) java.util.UUID.nameUUIDFromBytes("farm-reclassification:$id:${line.id}:$purpose".toByteArray(Charsets.UTF_8)).toString() else line.id
                        if(value==0L) null else line.copy(id=newId,amountPaise=value,purpose=purpose,
                            fieldId=if(purpose==ExpensePurpose.TRACTOR_BUSINESS.name) null else line.fieldId,
                            seasonId=if(purpose==ExpensePurpose.TRACTOR_BUSINESS.name) null else line.seasonId)
                    }
                } else null
                val amount=if(type==ExpenseEventType.ALLOCATION_RECLASSIFICATION) {
                    // Different purpose is a new allocation ID. The old line remains
                    // archived so prior payment attribution is retained for audit.
                    val previous=current.allocations.associateBy { it.id }
                    allocations.orEmpty().fold(0L) { sum,line ->
                        Math.addExact(sum,maxOf(0L,Math.subtractExact(line.amountPaise,previous[line.id]?.amountPaise ?: 0L)))
                    }
                } else enteredAmount ?: error("amount")
                require(amount>0L)
                repo.adjustBill(MutationContext(id),AdjustBillCommand(current.id,current.version,type,amount,date,b.etAdjustmentReason.text.toString(),reference,allocations))
                finishSavedDraft()
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled } catch (e:Exception) {
                b.tvAdjustmentError.text=text("રકમ, કારણ અને પસંદગી તપાસો. ચૂકવેલ બિલ ઘટાડતાં પહેલાં પરત નોંધો.", "Check amount, reason and payment. Record a refund before reducing a paid bill.")
                b.tvAdjustmentError.visibility=View.VISIBLE; b.btnSaveAdjustment.isEnabled=true
            }
        }
    }
    override fun onDestroyView() { binding=null; super.onDestroyView() }
    companion object { fun newInstance(id:String)=FarmAdjustmentFragment().apply { arguments=Bundle().apply { putString("bill",id) } } }
}
