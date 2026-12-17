package com.farmeraccounts.presentation.customers

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.farmeraccounts.R
import com.farmeraccounts.core.util.FinancialFormatters
import com.farmeraccounts.databinding.ItemLedgerEntryBinding
import com.farmeraccounts.domain.model.LedgerEntry
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class CustomerLedgerAdapter(private val onEntryActions: (LedgerEntry, View) -> Unit) :
    ListAdapter<LedgerEntry, CustomerLedgerAdapter.ViewHolder>(DiffCallback) {

    private val dateFormat = SimpleDateFormat("dd/MM/yyyy", Locale.US)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemLedgerEntryBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class ViewHolder(private val binding: ItemLedgerEntryBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(item: LedgerEntry) {
            binding.btnRecordActions.contentDescription = binding.root.context.getString(com.farmeraccounts.R.string.record_actions_for_format, item.description)
            binding.btnRecordActions.setOnClickListener { onEntryActions(item, it) }
            val context = binding.root.context
            val dateStr = dateFormat.format(Date(item.date))

            binding.tvEntryDate.text = dateStr
            binding.tvEntryDescription.text = item.description

            if (!item.notes.isNullOrBlank()) {
                binding.tvEntryNotes.text = context.getString(R.string.note_prefix_format, item.notes)
                binding.tvEntryNotes.visibility = View.VISIBLE
            } else {
                binding.tvEntryNotes.visibility = View.GONE
            }

            when (item) {
                is LedgerEntry.Work -> {
                    val amountStr = FinancialFormatters.formatPaiseForLanguage(item.amountPaise)
                    binding.tvEntryAmount.text = context.getString(R.string.ledger_work_amount_format, amountStr)
                    binding.tvEntryAmount.setTextColor(
                        ContextCompat.getColor(context, R.color.text_primary)
                    )
                }
                is LedgerEntry.PaymentReceived -> {
                    val amountStr = FinancialFormatters.formatPaiseForLanguage(item.amountPaise)
                    binding.tvEntryAmount.text = context.getString(R.string.ledger_paid_amount_format, amountStr)
                    binding.tvEntryAmount.setTextColor(
                        ContextCompat.getColor(context, R.color.primary)
                    )
                }
            }

            val runningBal = item.runningBalancePaise
            val formattedBalance = FinancialFormatters.formatPaiseForLanguage(
                if (runningBal >= 0) runningBal else -runningBal
            )
            val statusLabel = context.getString(
                if (runningBal >= 0) R.string.status_due else R.string.status_advance
            )
            binding.tvRunningBalance.text = context.getString(
                R.string.running_balance_format,
                formattedBalance,
                statusLabel
            )
        }
    }

    private object DiffCallback : DiffUtil.ItemCallback<LedgerEntry>() {
        override fun areItemsTheSame(oldItem: LedgerEntry, newItem: LedgerEntry): Boolean =
            oldItem.id == newItem.id

        override fun areContentsTheSame(oldItem: LedgerEntry, newItem: LedgerEntry): Boolean =
            oldItem == newItem
    }
}

