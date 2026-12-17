package com.farmeraccounts.presentation.settings

import android.app.DatePickerDialog
import android.app.Dialog
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.farmeraccounts.FarmerAccountsApp
import com.farmeraccounts.R
import com.farmeraccounts.core.util.DisplayLanguage
import com.farmeraccounts.core.util.FinancialFormatters
import com.farmeraccounts.core.util.NumericInputNormalizer
import com.farmeraccounts.data.local.db.entity.ConflictEntity
import com.farmeraccounts.data.sync.ConflictDecision
import com.farmeraccounts.data.sync.ConflictRepository
import com.farmeraccounts.data.sync.FarmRebaseReview
import com.farmeraccounts.data.sync.LegacyReviewAlreadyQueuedException
import com.farmeraccounts.domain.farm.CostClass
import com.farmeraccounts.domain.farm.LegacyExpensePurpose
import com.farmeraccounts.domain.model.ExpenseCategory
import com.farmeraccounts.domain.model.PaymentMethod
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import java.math.BigDecimal
import java.util.WeakHashMap

/** Entry point for Settings; all choices preserve pending financial evidence. */
object ConflictReviewDialog {
    private val trackedDialogs = WeakHashMap<LifecycleOwner, MutableList<Dialog>>()

    private fun <T : Dialog> showTracked(fragment: Fragment, dialog: T): T {
        if (!fragment.isAdded) return dialog
        val owner = fragment.viewLifecycleOwner
        val list = trackedDialogs.getOrPut(owner) {
            owner.lifecycle.addObserver(object : DefaultLifecycleObserver {
                override fun onDestroy(owner: LifecycleOwner) {
                    trackedDialogs.remove(owner)?.forEach { runCatching { it.dismiss() } }
                }
            })
            mutableListOf()
        }
        list.add(dialog)
        dialog.setOnDismissListener { trackedDialogs[owner]?.remove(dialog) }
        dialog.show()
        return dialog
    }

    private fun localizedSeedTractorName(displayName: String): String = when (displayName) {
        "મોટો ટ્રેક્ટર (Big Tractor)" -> DisplayLanguage.text("મોટો ટ્રેક્ટર", "Big Tractor")
        "નાનો ટ્રેક્ટર (Mini Tractor)" -> DisplayLanguage.text("નાનો ટ્રેક્ટર", "Mini Tractor")
        else -> displayName
    }

    fun show(fragment: Fragment) {
        val container = (fragment.requireActivity().application as FarmerAccountsApp).container
        val repository = ConflictRepository(fragment.requireContext().applicationContext,container.database,container.supabaseClient)
        fragment.viewLifecycleOwner.lifecycleScope.launch {
            try {
                val owner = container.authRepository.getOwnerId()
                val items = repository.observe().first().filter { it.ownerId == owner }
                if (!fragment.isAdded) return@launch
                if (items.isEmpty()) {
                    showTracked(fragment, MaterialAlertDialogBuilder(fragment.requireContext()).setTitle(R.string.conflict_title)
                        .setMessage(R.string.conflict_none).setPositiveButton(android.R.string.ok,null).create())
                    return@launch
                }
                val names = items.map { item ->
                    val label = if(item.entityType == "GROUP") fragment.getString(R.string.conflict_group) else fragment.getString(R.string.conflict_record)
                    "$label · ${item.entityId.takeLast(8)}"
                }.toTypedArray()
                showTracked(fragment, MaterialAlertDialogBuilder(fragment.requireContext()).setTitle(R.string.conflict_title)
                    .setItems(names) { _, index -> review(fragment,repository,items[index]) }
                    .setNegativeButton(android.R.string.cancel,null).create())
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { message(fragment,R.string.conflict_load_error) }
        }
    }

    private fun review(fragment: Fragment, repository: ConflictRepository, item: ConflictEntity) {
        if (item.entityType == "LEGACY_PROTOCOL") {
            val frozen = runCatching { Json.parseToJsonElement(item.localJson).jsonObject }.getOrNull()
            val payload = frozen?.get("p_payload") as? JsonObject
            val originalType = frozen?.get("p_entity_type")?.jsonPrimitive?.contentOrNull ?: "UNKNOWN"
            val originalId = frozen?.get("p_entity_id")?.jsonPrimitive?.contentOrNull ?: item.entityId
            val requestId = frozen?.get("p_request_id")?.jsonPrimitive?.contentOrNull ?: item.entityId
            val nextStep = when (originalType.uppercase()) {
                "EXPENSE" -> R.string.legacy_review_expense
                "PAYMENT" -> R.string.legacy_review_payment
                "WORK_ENTRY" -> R.string.legacy_review_work
                "CUSTOMER", "TRACTOR" -> R.string.legacy_review_master
                else -> R.string.legacy_review_other
            }
            val convertible = originalType.uppercase() in setOf("CUSTOMER","TRACTOR","WORK_ENTRY","PAYMENT")
            val farmExpense = originalType.equals("EXPENSE",ignoreCase = true)
            val detail = listOfNotNull(
                fragment.getString(R.string.legacy_review_manual),
                fragment.getString(R.string.legacy_review_request, requestId.takeLast(8)),
                fragment.getString(R.string.legacy_review_type, originalType),
                fragment.getString(R.string.legacy_review_record, originalId.takeLast(8)),
                payload?.let { describe(fragment, JsonObject(mapOf("record" to it)).toString()) }
                    ?.takeIf { it.isNotBlank() && it != fragment.getString(R.string.conflict_unavailable) },
                fragment.getString(nextStep),
                when { convertible -> fragment.getString(R.string.legacy_review_supported); farmExpense -> fragment.getString(R.string.legacy_review_farm_supported); else -> null },
                fragment.getString(R.string.legacy_review_preserved)
            ).joinToString("\n\n")
            val reviewDialog = MaterialAlertDialogBuilder(fragment.requireContext()).setTitle(R.string.legacy_review_title)
                .setMessage(detail)
            if (convertible) {
                reviewDialog.setPositiveButton(R.string.legacy_review_convert) { _, _ -> legacyReason(fragment,item) }
                    .setNegativeButton(R.string.legacy_review_keep,null)
            } else if (farmExpense) {
                reviewDialog.setPositiveButton(R.string.legacy_review_convert_farm) { _, _ -> legacyFarmExpense(fragment,item,originalId) }
                    .setNegativeButton(R.string.legacy_review_keep,null)
            } else reviewDialog.setPositiveButton(R.string.legacy_review_keep,null)
            showTracked(fragment, reviewDialog.create())
            return
        }
        if (item.entityType == "GROUP") {
            showTracked(fragment, MaterialAlertDialogBuilder(fragment.requireContext()).setTitle(R.string.conflict_group)
                .setMessage(R.string.conflict_group_help)
                .setPositiveButton(R.string.conflict_retry) { _, _ ->
                    fragment.viewLifecycleOwner.lifecycleScope.launch {
                        try {
                            repository.retryQuarantined(item.id)
                            (fragment.requireActivity().application as FarmerAccountsApp).container.syncManager.triggerOneTimeSync(true)
                            message(fragment,R.string.conflict_retry_done)
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { message(fragment,R.string.conflict_retry_blocked) }
                    }
                }.setNegativeButton(android.R.string.cancel,null).create())
            return
        }
        if (item.entityType == "EXPENSE" || item.entityType.startsWith("EXPENSE_")) {
            showTracked(fragment, MaterialAlertDialogBuilder(fragment.requireContext()).setTitle(R.string.conflict_title)
                .setMessage(R.string.conflict_farm_preview_prompt)
                .setPositiveButton(R.string.conflict_farm_preview) { _, _ ->
                    fragment.viewLifecycleOwner.lifecycleScope.launch {
                        try {
                            val preview = repository.previewFarmConflict(item.id,item.remoteVersion)
                            if (fragment.isAdded) showFarmPreview(fragment,repository,item,preview)
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { message(fragment,R.string.conflict_review_blocked) }
                    }
                }.setNegativeButton(android.R.string.cancel,null).create())
            return
        }
        val detail = fragment.getString(R.string.conflict_compare,
            describe(fragment,item.localJson),describe(fragment,item.remoteJson))
        showTracked(fragment, MaterialAlertDialogBuilder(fragment.requireContext()).setTitle(R.string.conflict_title)
            .setMessage(detail)
            .setPositiveButton(R.string.conflict_keep_cloud) { _, _ -> reason(fragment,repository,item,ConflictDecision.ACCEPT_CLOUD) }
            .setNeutralButton(R.string.conflict_send_correction) { _, _ -> reason(fragment,repository,item,ConflictDecision.SUBMIT_CORRECTION) }
            .setNegativeButton(android.R.string.cancel,null).create())
    }

    private fun reason(fragment: Fragment, repository: ConflictRepository, item: ConflictEntity, decision: ConflictDecision) {
        val input = EditText(fragment.requireContext()).apply {
            hint = fragment.getString(R.string.conflict_reason_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            filters = arrayOf(android.text.InputFilter.LengthFilter(500))
            textSize = 18f
            minHeight = (56 * resources.displayMetrics.density).toInt()
        }
        val dialog = MaterialAlertDialogBuilder(fragment.requireContext()).setTitle(R.string.conflict_reason_hint)
            .setView(input).setPositiveButton(R.string.conflict_confirm,null).setNegativeButton(android.R.string.cancel,null).create()
        dialog.setOnShowListener {
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val reason = input.text.toString()
                if (reason.isBlank()) { input.error = fragment.getString(R.string.conflict_reason_required); return@setOnClickListener }
                dialog.dismiss()
                fragment.viewLifecycleOwner.lifecycleScope.launch {
                    try {
                        repository.resolveReviewed(item.id,item.remoteVersion,decision,reason)
                        (fragment.requireActivity().application as FarmerAccountsApp).container.syncManager.triggerOneTimeSync(true)
                        message(fragment,R.string.conflict_done)
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { message(fragment,R.string.conflict_review_blocked) }
                }
            }
        }
        showTracked(fragment, dialog)
    }

    private fun showFarmPreview(fragment: Fragment, repository: ConflictRepository, item: ConflictEntity, review: FarmRebaseReview) {
        val builder = MaterialAlertDialogBuilder(fragment.requireContext())
            .setTitle(R.string.farm_rebase_preview_title)
            .setMessage(describeFarmReview(fragment,review))
            .setNeutralButton(R.string.farm_rebase_keep_cloud) { _, _ ->
                farmRebaseReason(fragment,repository,item,review,ConflictDecision.ACCEPT_CLOUD)
            }
            .setNegativeButton(android.R.string.cancel,null)
        if (review.canSubmit) builder.setPositiveButton(R.string.farm_rebase_submit) { _, _ ->
            farmRebaseReason(fragment,repository,item,review,ConflictDecision.SUBMIT_CORRECTION)
        }
        showTracked(fragment, builder.create())
    }

    private fun farmRebaseReason(fragment: Fragment, repository: ConflictRepository, item: ConflictEntity, review: FarmRebaseReview, decision: ConflictDecision) {
        val input = EditText(fragment.requireContext()).apply {
            hint = fragment.getString(R.string.farm_rebase_reason)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            filters = arrayOf(android.text.InputFilter.LengthFilter(500))
            textSize = 18f
            minHeight = (56 * resources.displayMetrics.density).toInt()
        }
        val dialog = MaterialAlertDialogBuilder(fragment.requireContext()).setTitle(R.string.farm_rebase_reason)
            .setView(input).setPositiveButton(R.string.farm_rebase_confirm,null)
            .setNegativeButton(android.R.string.cancel,null).create()
        dialog.setOnShowListener {
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val reason = input.text.toString()
                if (reason.isBlank()) { input.error = fragment.getString(R.string.farm_rebase_reason_required); return@setOnClickListener }
                dialog.dismiss()
                fragment.viewLifecycleOwner.lifecycleScope.launch {
                    try {
                        if (decision == ConflictDecision.SUBMIT_CORRECTION) repository.submitFarmRebase(review,reason)
                        else repository.resolveReviewed(item.id,item.remoteVersion,ConflictDecision.ACCEPT_CLOUD,reason)
                        (fragment.requireActivity().application as FarmerAccountsApp).container.syncManager.triggerOneTimeSync(true)
                        message(fragment,R.string.farm_rebase_queued)
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { message(fragment,R.string.conflict_review_blocked) }
                }
            }
        }
        showTracked(fragment, dialog)
    }

    private fun describeFarmReview(fragment: Fragment, review: FarmRebaseReview): String = buildString {
        append(fragment.getString(R.string.farm_rebase_review_instruction)); append("\n\n")
        append(fragment.getString(R.string.farm_rebase_revision,review.reviewedVersion,review.reviewedWatermark)); append("\n\n")
        append(farmBillSummary(fragment,R.string.farm_rebase_cloud,review.displayContent.cloud)); append("\n\n")
        append(farmBillSummary(fragment,R.string.farm_rebase_phone,review.displayContent.phone)); append("\n\n")
        append(fragment.getString(R.string.farm_rebase_allocations)); append("\n")
        review.displayContent.phone.allocations.filterNot { it.archived || it.isDeleted }.forEach { line ->
            append(fragment.getString(R.string.farm_rebase_allocation_line,purposeName(fragment,line.purpose),FinancialFormatters.formatPaiseForLanguage(line.amountPaise),line.id.takeLast(8)))
            append("\n")
        }
        append("\n"); append(fragment.getString(R.string.farm_rebase_operations,review.displayContent.pendingOperations.size))
        review.displayContent.pendingOperations.forEach { operation ->
            append("\n\n")
            append(fragment.getString(R.string.farm_rebase_operation_line,operationTypeName(fragment,operation.entityType),operationActionName(fragment,operation.action),operation.recordId.takeLast(8)))
            operation.amountPaise?.let { append("\n"); append(fragment.getString(R.string.farm_rebase_amount,FinancialFormatters.formatPaiseForLanguage(it))) }
            operation.reason?.takeIf { it.isNotBlank() }?.let { append("\n"); append(fragment.getString(R.string.farm_rebase_operation_reason,it)) }
            operation.fields.forEach { field ->
                val label = farmFieldName(fragment,field.name)
                val value = if(field.name == "amount_paise") field.value.toLongOrNull()?.let(FinancialFormatters::formatPaiseForLanguage) ?: field.value
                    else if(field.name.endsWith("_id")) field.value.takeLast(8) else field.value
                append("\n"); append(fragment.getString(R.string.farm_rebase_field_value,label,value))
            }
        }
        append("\n\n"); append(fragment.getString(R.string.farm_rebase_digest,review.displayContentSha256.take(16)))
        review.blockers.forEach { blocker ->
            val resource = when(blocker) {
                "No pending local bill operations were found." -> R.string.farm_rebase_blocker_no_ops
                "A pending operation group also changes records outside this bill." -> R.string.farm_rebase_blocker_cross_group
                "A previous upload may have reached the server; confirm its receipt first." -> R.string.farm_rebase_blocker_uncertain
                else -> R.string.conflict_review_blocked
            }
            append("\n\n• "); append(fragment.getString(resource))
        }
        if(review.canSubmit) { append("\n\n"); append(fragment.getString(R.string.farm_rebase_ready)) }
    }

    private fun farmBillSummary(fragment: Fragment, title: Int, summary: com.farmeraccounts.data.sync.FarmRebaseBillSummary): String =
        fragment.getString(R.string.farm_rebase_bill_summary,fragment.getString(title),
            FinancialFormatters.formatPaiseForLanguage(summary.costPaise),
            FinancialFormatters.formatPaiseForLanguage(summary.paidPaise),
            FinancialFormatters.formatPaiseForLanguage(summary.payablePaise))

    private fun purposeName(fragment: Fragment, value: String): String = when(value) {
        "OWN_FARM" -> fragment.getString(R.string.farm_rebase_purpose_own)
        "TRACTOR_BUSINESS" -> fragment.getString(R.string.farm_rebase_purpose_tractor)
        else -> fragment.getString(R.string.farm_rebase_unknown)
    }

    private fun operationTypeName(fragment: Fragment, value: String): String = when(value) {
        "EXPENSE" -> fragment.getString(R.string.farm_rebase_type_bill)
        "EXPENSE_DETAILS" -> fragment.getString(R.string.farm_rebase_type_details)
        "EXPENSE_ALLOCATION" -> fragment.getString(R.string.farm_rebase_type_allocation)
        "EXPENSE_EVENT" -> fragment.getString(R.string.farm_rebase_type_event)
        "EXPENSE_PAYMENT_ALLOCATION" -> fragment.getString(R.string.farm_rebase_type_payment_allocation)
        else -> fragment.getString(R.string.farm_rebase_unknown)
    }

    private fun operationActionName(fragment: Fragment, value: String): String = when(value) {
        "CREATE" -> fragment.getString(R.string.farm_rebase_action_create)
        "UPDATE" -> fragment.getString(R.string.farm_rebase_action_update)
        "DELETE" -> fragment.getString(R.string.farm_rebase_action_delete)
        else -> fragment.getString(R.string.farm_rebase_unknown)
    }

    private fun farmFieldName(fragment: Fragment, value: String): String = when(value) {
        "amount_paise" -> fragment.getString(R.string.farm_rebase_field_amount)
        "expense_date","event_date" -> fragment.getString(R.string.farm_rebase_field_date)
        "category" -> fragment.getString(R.string.farm_rebase_field_category)
        "notes" -> fragment.getString(R.string.farm_rebase_field_notes)
        "cost_class" -> fragment.getString(R.string.farm_rebase_field_cost_class)
        "supplier" -> fragment.getString(R.string.farm_rebase_field_supplier)
        "bill_reference" -> fragment.getString(R.string.farm_rebase_field_reference)
        "purpose" -> fragment.getString(R.string.farm_rebase_field_purpose)
        "tractor_id" -> fragment.getString(R.string.farm_rebase_field_tractor)
        "field_id" -> fragment.getString(R.string.farm_rebase_field_field)
        "season_id" -> fragment.getString(R.string.farm_rebase_field_season)
        "archived","is_deleted" -> fragment.getString(R.string.farm_rebase_field_archived)
        "event_type" -> fragment.getString(R.string.farm_rebase_field_event_type)
        "payment_method" -> fragment.getString(R.string.farm_rebase_field_method)
        "referenced_event_id","event_id" -> fragment.getString(R.string.farm_rebase_field_event_id)
        "provenance" -> fragment.getString(R.string.farm_rebase_field_provenance)
        "allocation_id" -> fragment.getString(R.string.farm_rebase_field_allocation_id)
        else -> fragment.getString(R.string.farm_rebase_unknown)
    }

    private fun legacyReason(fragment: Fragment, item: ConflictEntity) {
        val input = EditText(fragment.requireContext()).apply {
            hint = fragment.getString(R.string.legacy_review_reason)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            filters = arrayOf(android.text.InputFilter.LengthFilter(500))
            textSize = 18f
            minHeight = (56 * resources.displayMetrics.density).toInt()
        }
        val dialog = MaterialAlertDialogBuilder(fragment.requireContext())
            .setTitle(R.string.legacy_review_reason)
            .setView(input)
            .setPositiveButton(R.string.legacy_review_convert,null)
            .setNegativeButton(R.string.legacy_review_keep,null).create()
        dialog.setOnShowListener {
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val reviewedReason = input.text.toString()
                if (reviewedReason.isBlank()) {
                    input.error = fragment.getString(R.string.legacy_review_reason_required)
                    return@setOnClickListener
                }
                dialog.dismiss()
                fragment.viewLifecycleOwner.lifecycleScope.launch {
                    try {
                        val container = (fragment.requireActivity().application as FarmerAccountsApp).container
                        container.syncManager.queueReviewedLegacyReplacement(item.id,item.ownerId,reviewedReason)
                        container.syncManager.triggerOneTimeSync(true)
                        message(fragment,R.string.legacy_review_queued)
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: LegacyReviewAlreadyQueuedException) { message(fragment,R.string.legacy_review_existing_queued) }
                    catch (_: Exception) { message(fragment,R.string.legacy_review_blocked) }
                }
            }
        }
        showTracked(fragment, dialog)
    }

    private fun legacyFarmExpense(fragment: Fragment, item: ConflictEntity, expenseId: String) {
        fragment.viewLifecycleOwner.lifecycleScope.launch {
            try {
                val container = (fragment.requireActivity().application as FarmerAccountsApp).container
                val expense = requireNotNull(container.database.expenseDao().getByIdIncludeDeleted(expenseId))
                val tractors = container.database.tractorDao().getAllActive()
                val context = fragment.requireContext()
                val form = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    val inset = (16 * resources.displayMetrics.density).toInt()
                    setPadding(inset,0,inset,0)
                }
                val summary = TextView(context).apply {
                    text = fragment.getString(R.string.legacy_review_original_bill,
                        FinancialFormatters.formatPaiseForLanguage(expense.amountPaise),
                        ExpenseCategory.fromString(expense.category).bilingualTitle(),
                        java.time.Instant.ofEpochMilli(expense.expenseDate).atZone(java.time.ZoneId.of("Asia/Kolkata")).toLocalDate().toString())
                    textSize = 18f
                    setPadding(0,0,0,(12 * resources.displayMetrics.density).toInt())
                }
                form.addView(summary)
                fun label(resource: Int) = TextView(context).apply {
                    setText(resource); textSize=18f
                    setPadding(0,(8 * resources.displayMetrics.density).toInt(),0,0)
                }.also { form.addView(it) }
                fun spinner(values: List<String>) = Spinner(context).apply {
                    adapter = ArrayAdapter(context,android.R.layout.simple_spinner_dropdown_item,values)
                    minimumHeight = (56 * resources.displayMetrics.density).toInt()
                }.also { form.addView(it) }
                fun amountField(hint: Int) = EditText(context).apply {
                    setHint(hint); inputType=InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                    textSize=18f; minHeight=(56 * resources.displayMetrics.density).toInt()
                    filters=arrayOf(android.text.InputFilter.LengthFilter(64))
                }.also { form.addView(it) }

                label(R.string.legacy_review_cost_class)
                val classes = spinner(listOf(fragment.getString(R.string.legacy_review_choose),
                    fragment.getString(R.string.legacy_review_routine),fragment.getString(R.string.legacy_review_improvement)))
                label(R.string.legacy_review_purpose)
                val purpose = spinner(listOf(fragment.getString(R.string.legacy_review_choose),
                    fragment.getString(R.string.legacy_review_own_farm),fragment.getString(R.string.legacy_review_tractor_business),
                    fragment.getString(R.string.legacy_review_shared)))
                label(R.string.legacy_review_tractor)
                val tractorLabels = listOf(fragment.getString(R.string.legacy_review_choose_tractor)) + tractors.map { localizedSeedTractorName(it.displayName) }
                val tractor = spinner(tractorLabels)
                val tractorLabel = form.getChildAt(form.childCount - 1 - 1) as TextView
                label(R.string.legacy_review_tractor_share)
                val share = amountField(R.string.legacy_review_tractor_share)
                tractor.visibility=View.GONE; tractorLabel.visibility=View.GONE
                share.visibility=View.GONE
                purpose.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                    override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
                    override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                        val needsTractor = position == 2 || position == 3
                        tractor.visibility = if (needsTractor) View.VISIBLE else View.GONE
                        tractorLabel.visibility = if (needsTractor) View.VISIBLE else View.GONE
                        share.visibility = if (position == 3) View.VISIBLE else View.GONE
                    }
                }
                label(R.string.legacy_review_paid_now)
                val paid = amountField(R.string.legacy_review_paid_now)
                label(R.string.legacy_review_payment_method)
                val methods = spinner(listOf(fragment.getString(R.string.legacy_review_choose)) + PaymentMethod.entries.map { it.bilingualTitle() })
                label(R.string.legacy_review_payment_date)
                var selectedPaymentDate: Long? = null
                val paymentDate = EditText(context).apply {
                    setHint(R.string.legacy_review_payment_date); isFocusable = false; isClickable = true
                    textSize=18f; minHeight=(56 * resources.displayMetrics.density).toInt()
                    setOnClickListener {
                        val today = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Kolkata"))
                        showTracked(fragment, DatePickerDialog(context,{ _, year, month, day ->
                            selectedPaymentDate = java.time.LocalDate.of(year,month + 1,day)
                                .atStartOfDay(java.time.ZoneId.of("Asia/Kolkata")).toInstant().toEpochMilli()
                            setText(java.time.LocalDate.of(year,month + 1,day).toString())
                        },today.year,today.monthValue - 1,today.dayOfMonth))
                    }
                }.also { form.addView(it) }
                label(R.string.legacy_review_reason)
                val reason = EditText(context).apply {
                    setHint(R.string.legacy_review_reason); inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                    textSize=18f; minHeight=(56 * resources.displayMetrics.density).toInt()
                    filters=arrayOf(android.text.InputFilter.LengthFilter(500))
                }.also { form.addView(it) }
                val status = TextView(context).apply { setText(R.string.legacy_review_expense_decisions_required); textSize=18f; visibility=View.GONE }.also { form.addView(it) }
                val scroll = android.widget.ScrollView(context).apply { addView(form) }
                val dialog = MaterialAlertDialogBuilder(context).setTitle(R.string.legacy_review_convert_farm)
                    .setView(scroll).setPositiveButton(R.string.legacy_review_convert_farm,null)
                    .setNegativeButton(R.string.legacy_review_keep,null).create()
                dialog.setOnShowListener {
                    dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                        fun fail(message: Int) { status.setText(message); status.visibility=View.VISIBLE }
                        val selectedCost = CostClass.entries.getOrNull(classes.selectedItemPosition - 1)
                        val selectedPurpose = when(purpose.selectedItemPosition) {
                            1 -> LegacyExpensePurpose.OWN_FARM
                            2 -> LegacyExpensePurpose.TRACTOR_BUSINESS
                            3 -> LegacyExpensePurpose.SHARED
                            else -> null
                        }
                        if (selectedCost == null || selectedPurpose == null) { fail(R.string.legacy_review_choose_decisions); return@setOnClickListener }
                        val paidValue = (NumericInputNormalizer.parseMoney(paid.text?.toString()) as? NumericInputNormalizer.ParseResult.Valid)?.value
                        if (paidValue == null || paidValue !in 0L..expense.amountPaise) { fail(R.string.legacy_review_paid_invalid); return@setOnClickListener }
                        val tractorId = if (selectedPurpose == LegacyExpensePurpose.OWN_FARM) null else tractors.getOrNull(tractor.selectedItemPosition - 1)?.id
                        if (selectedPurpose != LegacyExpensePurpose.OWN_FARM && tractorId == null) { fail(R.string.legacy_review_choose_tractor_error); return@setOnClickListener }
                        val shareValue = when(selectedPurpose) {
                            LegacyExpensePurpose.OWN_FARM -> 0L
                            LegacyExpensePurpose.TRACTOR_BUSINESS -> expense.amountPaise
                            LegacyExpensePurpose.SHARED -> (NumericInputNormalizer.parseMoney(share.text?.toString()) as? NumericInputNormalizer.ParseResult.Valid)?.value
                        }
                        if (shareValue == null || (selectedPurpose == LegacyExpensePurpose.SHARED && shareValue !in 1L until expense.amountPaise)) {
                            fail(R.string.legacy_review_share_invalid); return@setOnClickListener
                        }
                        val method = PaymentMethod.entries.getOrNull(methods.selectedItemPosition - 1)
                        if (paidValue > 0L && method == null) { fail(R.string.legacy_review_choose_method); return@setOnClickListener }
                        if (paidValue > 0L && selectedPaymentDate == null) { fail(R.string.legacy_review_choose_payment_date); return@setOnClickListener }
                        val reviewedReason = reason.text?.toString().orEmpty()
                        if (reviewedReason.isBlank()) { reason.error=fragment.getString(R.string.legacy_review_reason_required); return@setOnClickListener }
                        val decision = com.farmeraccounts.domain.farm.LegacyExpenseDecision(
                            selectedPurpose,selectedCost,tractorId,shareValue,paidValue,method,
                            if (paidValue > 0L) selectedPaymentDate else null
                        )
                        dialog.dismiss()
                        fragment.viewLifecycleOwner.lifecycleScope.launch {
                            try {
                                container.syncManager.queueReviewedLegacyExpense(item.id,item.ownerId,reviewedReason,decision)
                                container.syncManager.triggerOneTimeSync(true)
                                message(fragment,R.string.legacy_review_queued)
                            } catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: LegacyReviewAlreadyQueuedException) { message(fragment,R.string.legacy_review_existing_queued) }
                            catch (_: Exception) { message(fragment,R.string.legacy_review_blocked) }
                        }
                    }
                }
                showTracked(fragment, dialog)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { message(fragment,R.string.legacy_review_blocked) }
        }
    }

    private fun describe(fragment: Fragment, text: String): String {
        val json = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return fragment.getString(R.string.conflict_unavailable)
        val row = (json["record"] as? JsonObject) ?: json
        val labels = linkedMapOf(
            "name" to R.string.conflict_field_name, "display_name" to R.string.conflict_field_name,
            "amount_paise" to R.string.conflict_field_amount, "total_paise" to R.string.conflict_field_amount,
            "quantity_scaled" to R.string.conflict_field_quantity, "quantity_unit" to R.string.conflict_field_unit,
            "rate_per_unit_paise" to R.string.conflict_field_rate, "payment_method" to R.string.conflict_field_method,
            "category" to R.string.conflict_field_category, "notes" to R.string.conflict_field_notes,
            "is_deleted" to R.string.conflict_field_deleted
        )
        val lines = labels.mapNotNull { (key,label) ->
            val value = row[key] as? JsonPrimitive ?: return@mapNotNull null
            val displayed = if(key.endsWith("_paise")) value.longOrNull?.let { "₹" + BigDecimal.valueOf(it,2).toPlainString() }
                else if(key == "quantity_scaled") value.longOrNull?.let { BigDecimal.valueOf(it,3).stripTrailingZeros().toPlainString() }
                else if(key == "is_deleted") fragment.getString(if(value.booleanOrNull == true) R.string.conflict_yes else R.string.conflict_no)
                else value.contentOrNull
            displayed?.let { "${fragment.getString(label)}: $it" }
        }
        return lines.joinToString("\n").ifEmpty { fragment.getString(R.string.conflict_unavailable) }
    }

    private fun message(fragment: Fragment, resource: Int) {
        if(fragment.isAdded) Toast.makeText(fragment.requireContext(),resource,Toast.LENGTH_LONG).show()
    }
}
