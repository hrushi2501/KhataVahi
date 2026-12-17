package com.farmeraccounts.presentation.history

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.PopupMenu
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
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
import com.farmeraccounts.data.farm.FarmRepository
import com.farmeraccounts.data.repository.ExpenseRepositoryImpl
import com.farmeraccounts.databinding.DialogDeleteRecordBinding
import com.farmeraccounts.databinding.FragmentHistoryBinding
import com.farmeraccounts.navigation.Navigator
import com.farmeraccounts.presentation.base.ViewModelFactory
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class HistoryFragment : Fragment() {
    private var _binding: FragmentHistoryBinding? = null
    private val binding get() = _binding!!
    private val factory get() = ViewModelFactory((requireActivity().application as FarmerAccountsApp).container)
    private val model: HistoryViewModel by viewModels { factory }
    private val deleted get() = arguments?.getBoolean("deleted") == true
    private lateinit var adapter: HistoryAdapter
    private var activeDialog: AlertDialog? = null
    private val dateFormat = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.US)

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentHistoryBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        (activity as? Navigator)?.setToolbarTitle(getString(if (deleted) R.string.deleted_history else R.string.title_expenses))
        binding.tvHistoryNote.visibility = if (deleted) View.VISIBLE else View.GONE
        binding.btnAddExpense.visibility = if (deleted) View.GONE else View.VISIBLE
        binding.btnAddExpense.setOnClickListener { (activity as? Navigator)?.navigateToRecordExpense() }
        binding.btnRetry.setOnClickListener { model.load(deleted) }
        adapter = HistoryAdapter { item, anchor -> showExpenseActions(anchor, item) }
        binding.rvHistory.layoutManager = LinearLayoutManager(requireContext())
        binding.rvHistory.adapter = adapter
        model.load(deleted)
        val db = (requireActivity().application as FarmerAccountsApp).container.database
        val farmRepo = FarmRepository(db)
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    model.state.collect { state ->
                        binding.skeletonLoading.root.visibility = if (state.isLoading) View.VISIBLE else View.GONE
                        binding.btnRetry.visibility = if (state.hasError) View.VISIBLE else View.GONE
                        val items = if (!deleted) {
                            withContext(Dispatchers.IO) {
                                state.expenses.map { expense ->
                                    val displayAmount = runCatching { farmRepo.getBill(expense.id).effectiveCostPaise }
                                        .getOrDefault(expense.amountPaise)
                                    HistoryItem(
                                        expense.id,
                                        "${expense.category.bilingualTitle()} · ${FinancialFormatters.formatPaiseForLanguage(displayAmount)}",
                                        listOfNotNull(dateFormat.format(Date(expense.expenseDate)), expense.notes).joinToString("\n"),
                                        true
                                    )
                                }
                            }
                        } else state.deletedLogs.map { log ->
                            val snapshot = runCatching { JSONObject(log.snapshotJson) }.getOrNull()
                            val type = when (log.entityType.lowercase(Locale.ROOT)) {
                                "customer", "customers" -> getString(R.string.record_customer)
                                "work_entry", "work_entries", "work" -> getString(R.string.record_work)
                                "payment", "payments" -> getString(R.string.record_payment)
                                "tractor", "tractors" -> getString(R.string.record_tractor)
                                else -> getString(R.string.record_expense)
                            }
                            val rawName = snapshot?.optString("name").orEmpty().ifBlank {
                                snapshot?.optString("displayName").orEmpty().ifBlank { snapshot?.optString("display_name").orEmpty() }
                            }
                            val name = when (rawName) {
                                "મોટો ટ્રેક્ટર (Big Tractor)" -> com.farmeraccounts.domain.model.TractorType.BIG.bilingualTitle()
                                "નાનો ટ્રેક્ટર (Mini Tractor)" -> com.farmeraccounts.domain.model.TractorType.MINI.bilingualTitle()
                                else -> rawName
                            }.takeIf { it.isNotBlank() }
                            val work = (snapshot?.optString("workType").orEmpty().ifBlank { snapshot?.optString("work_type").orEmpty() })
                                .takeIf { it.isNotBlank() }
                                ?.let { raw -> runCatching { DisplayLanguage.workType(raw) }.getOrDefault(raw) }
                            val category = snapshot?.optString("category").orEmpty()
                                .takeIf { it.isNotBlank() }
                                ?.let { raw ->
                                    runCatching { com.farmeraccounts.domain.model.ExpenseCategory.fromString(raw).bilingualTitle() }
                                        .getOrDefault(raw)
                                }
                            val amount = snapshot?.let { json ->
                                runCatching {
                                    when {
                                        json.has("amountPaise") -> json.optLong("amountPaise")
                                        json.has("totalPaise") -> json.optLong("totalPaise")
                                        json.has("amount_paise") -> json.optLong("amount_paise")
                                        json.has("total_paise") -> json.optLong("total_paise")
                                        else -> null
                                    }
                                }.getOrNull()
                            }?.let(FinancialFormatters::formatPaiseForLanguage)
                            HistoryItem(log.id, listOfNotNull(type, name ?: work ?: category, amount).joinToString(" · "),
                                getString(R.string.deleted_detail_format, dateFormat.format(Date(log.timestamp)), log.reason), false)
                        }
                        adapter.submitList(items)
                        binding.tvStatus.visibility = if (!state.isLoading && (state.hasError || items.isEmpty())) View.VISIBLE else View.GONE
                        binding.tvStatus.setText(if (state.hasError) R.string.history_load_failed else if (deleted) R.string.empty_deleted_history else R.string.empty_expenses)
                    }
                }
            }
        }
    }

    private fun showExpenseActions(anchor: View, item: HistoryItem) {
        val menu = PopupMenu(requireContext(), anchor)
        menu.menu.add(0, 1, 0, R.string.btn_delete_record)
        menu.setOnMenuItemClickListener {
            confirmDeleteExpense(item)
            true
        }
        menu.show()
    }

    private fun confirmDeleteExpense(item: HistoryItem) {
        val dialogBinding = DialogDeleteRecordBinding.inflate(layoutInflater)
        dialogBinding.tvDeleteWarning.text = getString(R.string.delete_record_warning, item.title)
        dialogBinding.tvDeleteError.setText(R.string.delete_failed)
        activeDialog?.dismiss()
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.delete_record_title)
            .setView(dialogBinding.root)
            .setNegativeButton(R.string.btn_cancel, null)
            .setPositiveButton(R.string.btn_delete_record, null)
            .create()
        dialog.setOnDismissListener { if (activeDialog === dialog) activeDialog = null }
        dialog.setOnShowListener {
            val confirm = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            val cancel = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
            confirm.minHeight = resources.getDimensionPixelSize(R.dimen.min_touch_target)
            cancel.minHeight = confirm.minHeight
            confirm.setOnClickListener {
                val reason = dialogBinding.etReason.text?.toString().orEmpty()
                if (reason.isBlank()) {
                    dialogBinding.tilReason.error = getString(R.string.delete_reason_required)
                    dialogBinding.etReason.requestFocus()
                    return@setOnClickListener
                }
                dialogBinding.tilReason.error = null
                confirm.isEnabled = false
                cancel.isEnabled = false
                dialogBinding.etReason.isEnabled = false
                dialogBinding.tvDeleteError.visibility = View.GONE
                val db = (requireActivity().application as FarmerAccountsApp).container.database
                viewLifecycleOwner.lifecycleScope.launch {
                    try {
                        ExpenseRepositoryImpl(db).softDeleteExpense(item.id, reason.trim())
                        if (!isAdded) return@launch
                        dialog.dismiss()
                        Toast.makeText(requireContext(), R.string.record_removed, Toast.LENGTH_SHORT).show()
                        model.load(deleted)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: IllegalStateException) {
                        if (!isAdded) return@launch
                        dialog.dismiss()
                        showAdjustBillDialog(item.id)
                    } catch (_: Exception) {
                        if (!isAdded) return@launch
                        confirm.isEnabled = true
                        cancel.isEnabled = true
                        dialogBinding.etReason.isEnabled = true
                        dialogBinding.tvDeleteError.visibility = View.VISIBLE
                    }
                }
            }
        }
        activeDialog = dialog
        dialog.show()
    }

    private fun showAdjustBillDialog(billId: String) {
        activeDialog?.dismiss()
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.farm_adjust_bill)
            .setMessage(
                DisplayLanguage.text(
                    "આ બિલમાં ચૂકવણી અથવા સુધારા નોંધાયેલા છે. કાઢી નાખવાને બદલે બિલ સુધારો.",
                    "This bill has payments or adjustments and cannot be deleted directly. Adjust the bill instead."
                )
            )
            .setPositiveButton(R.string.farm_adjust_bill) { _, _ ->
                (activity as? Navigator)?.navigateToFarmAdjustment(billId)
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .create()
        dialog.setOnDismissListener { if (activeDialog === dialog) activeDialog = null }
        activeDialog = dialog
        dialog.show()
    }

    override fun onDestroyView() {
        activeDialog?.dismiss()
        activeDialog = null
        _binding = null
        super.onDestroyView()
    }

    companion object {
        fun newInstance(deleted: Boolean) = HistoryFragment().apply { arguments = Bundle().apply { putBoolean("deleted", deleted) } }
    }
}
