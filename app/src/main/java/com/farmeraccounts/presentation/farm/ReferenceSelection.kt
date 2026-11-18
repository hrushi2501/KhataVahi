package com.farmeraccounts.presentation.farm

/** The final adapter row represents a selected ID that no longer exists. */
internal object ReferenceSelection {
    fun position(selectedId: String?, availableIds: List<String>): Int = when {
        selectedId == null -> 0
        selectedId in availableIds -> availableIds.indexOf(selectedId) + 1
        else -> availableIds.size + 1
    }

    fun idAt(position: Int, availableIds: List<String>, previousId: String?): String? =
        if (position == 0) null else availableIds.getOrNull(position - 1) ?: previousId
}
