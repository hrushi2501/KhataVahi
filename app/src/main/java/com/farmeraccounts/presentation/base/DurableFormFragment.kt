package com.farmeraccounts.presentation.base

import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.AutoCompleteTextView
import android.widget.EditText
import android.widget.Toast
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.room.withTransaction
import com.farmeraccounts.FarmerAccountsApp
import com.farmeraccounts.R
import com.farmeraccounts.data.local.db.entity.DraftEntity
import com.farmeraccounts.domain.model.MutationContext
import com.farmeraccounts.navigation.Navigator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import java.util.UUID

/** One durable draft and local action identity for each accounting form, without storing credentials. */
abstract class DurableFormFragment : Fragment() {
    protected abstract val draftKind: String
    protected open val draftEntityId: String? get() = null
    protected open fun draftExtras(): JsonObject = buildJsonObject { }
    protected open fun restoreDraftExtras(extras: JsonObject) {}
    protected abstract fun bindDraftAction(actionId: String)
    protected var draftReady: Boolean = false
        private set
    private var actionId: String? = null
    private var restoredActionId: String? = null
    private var completing = false
    private var pendingFinish = false
    private var draftRevision = 0L
    private val database get() = (requireActivity().application as FarmerAccountsApp).container.database
    private val draftKey get() = "$draftKind:${draftEntityId.orEmpty()}"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        restoredActionId = savedInstanceState?.getString(ACTION_KEY)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        draftReady = false
        completing = false
        pendingFinish = false
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val db = database
                val saved = db.withTransaction {
                    val previous = db.draftDao().get(draftKey)
                    val resumed = restoredActionId
                    val receipt = resumed?.let { db.actionReceiptDao().get(it) }
                    if (receipt != null) return@withTransaction previous to resumed
                    val row = previous ?: DraftEntity(draftKey, draftKind, draftEntityId, "{}", UUID.randomUUID().toString(), System.currentTimeMillis()).also {
                        db.draftDao().set(it)
                    }
                    row to row.actionId
                }
                actionId = saved.second
                bindDraftAction(requireNotNull(actionId))
                if (pendingFinish || db.actionReceiptDao().get(requireNotNull(actionId)) != null) {
                    finishSavedDraft()
                    return@launch
                }
                val fields = saved.first?.payloadJson?.let { Json.parseToJsonElement(it).jsonObject }
                if (fields != null) {
                    draftRevision = fields["revision"]?.jsonPrimitive?.longOrNull ?: 0L
                    val values = fields["fields"] as? JsonObject
                    editableFields(view).forEach { field ->
                        values?.get(fieldKey(field))?.jsonPrimitive?.contentOrNull?.let { field.setText(it) }
                    }
                    restoreDraftExtras(fields["extra"] as? JsonObject ?: buildJsonObject { })
                }
                draftReady = true
                editableFields(view).forEach { field -> field.doAfterTextChanged { persistDraft() } }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) {
                Toast.makeText(requireContext(), R.string.draft_load_failed, Toast.LENGTH_LONG).show()
                // No Save until a durable identity exists. Returning to the form retries loading.
                draftReady = false
            }
        }
    }

    protected fun showReferenceStatus(loading: Boolean, failed: Boolean, retry: () -> Unit) {
        val root = view as? ViewGroup ?: return
        val parent = (root.getChildAt(0) as? android.widget.LinearLayout) ?: return
        val panel = (parent.findViewWithTag<View>("reference_status") as? android.widget.LinearLayout)
            ?: android.widget.LinearLayout(requireContext()).also { panel ->
                panel.tag = "reference_status"; panel.orientation = android.widget.LinearLayout.VERTICAL
                val label = android.widget.TextView(requireContext()).apply {
                    tag = "reference_label"; textSize = 18f; accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                }
                val button = com.google.android.material.button.MaterialButton(requireContext()).apply {
                    tag = "reference_retry"; setText(R.string.retry_choices); minHeight = (56 * resources.displayMetrics.density).toInt()
                }
                panel.addView(label); panel.addView(button); parent.addView(panel, 0)
            }
        panel.visibility = if (loading || failed) View.VISIBLE else View.GONE
        panel.findViewWithTag<android.widget.TextView>("reference_label").setText(if (failed) R.string.references_failed else R.string.references_loading)
        panel.findViewWithTag<android.widget.Button>("reference_retry").apply {
            visibility = if (failed) View.VISIBLE else View.GONE
            setOnClickListener { retry() }
        }
    }

    protected fun afterDraftSaved(save: () -> Unit) {
        if (!draftReady || completing) return
        val payload = snapshot()
        val db = database
        val id = actionId ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                writeDraft(db, id, payload, required = true)
                save()
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { Toast.makeText(requireContext(), R.string.draft_load_failed, Toast.LENGTH_LONG).show() }
        }
    }

    protected fun finishSavedDraft() {
        if (completing) return
        val id = actionId
        if (id == null) {
            pendingFinish = true
            return
        }
        completing = true
        pendingFinish = false
        draftReady = false
        val db = database
        viewLifecycleOwner.lifecycleScope.launch {
            db.withTransaction {
                if (db.draftDao().get(draftKey)?.actionId == id) db.draftDao().delete(draftKey)
            }
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                if (isAdded && !isStateSaved) {
                    Toast.makeText(requireContext(), R.string.saved_on_phone, Toast.LENGTH_SHORT).show()
                    (activity as? Navigator)?.navigateBack()
                }
                this@launch.cancel()
            }
        }
    }

    private fun persistDraft() {
        if (!draftReady || completing) return
        val payload = snapshot()
        val id = actionId ?: return
        val db = database
        // Application-owned writes survive view destruction/tab navigation. Transactions reject stale actions.
        persistenceScope.launch { try { writeDraft(db, id, payload) } catch (_: Exception) { /* Save performs an awaited flush and reports failure. */ } }
    }

    private suspend fun writeDraft(db: com.farmeraccounts.data.local.db.AppDatabase, id: String, payload: String, required: Boolean = false) {
        db.withTransaction {
            val current = db.draftDao().get(draftKey)
            if (required) check(current?.actionId == id) { "Draft changed; reopen the form" }
            if (current == null) return@withTransaction
            val incoming = Json.parseToJsonElement(payload).jsonObject["revision"]?.jsonPrimitive?.longOrNull ?: 0L
            val existing = Json.parseToJsonElement(current.payloadJson).jsonObject["revision"]?.jsonPrimitive?.longOrNull ?: 0L
            if (current.actionId == id && incoming >= existing && db.actionReceiptDao().get(id) == null) {
                db.draftDao().set(current.copy(payloadJson = payload, updatedAt = System.currentTimeMillis()))
            }
        }
    }

    private fun snapshot(): String = buildJsonObject {
        draftRevision = Math.addExact(draftRevision, 1L)
        put("revision", draftRevision)
        put("fields", buildJsonObject {
            view?.let { root -> editableFields(root).forEach { put(fieldKey(it), it.text.toString()) } }
        })
        put("extra", draftExtras())
    }.toString()

    private fun editableFields(root: View): List<EditText> = when (root) {
        is AutoCompleteTextView -> emptyList() // Stable selected IDs live in extras, never translated labels.
        is EditText -> listOf(root)
        is ViewGroup -> (0 until root.childCount).flatMap { editableFields(root.getChildAt(it)) }
        else -> emptyList()
    }

    private fun fieldKey(view: View): String = resources.getResourceEntryName(view.id)

    override fun onPause() { persistDraft(); super.onPause() }
    override fun onSaveInstanceState(outState: Bundle) {
        actionId?.let { outState.putString(ACTION_KEY, it) }
        persistDraft()
        super.onSaveInstanceState(outState)
    }

    private companion object {
        const val ACTION_KEY = "durable_form_action"
        val persistenceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
