package com.farmeraccounts.domain.validation

import com.farmeraccounts.domain.model.Customer

/** Rules enforced again inside repository transactions, independent of the caller. */
object EntryValidation {
    const val SHORT_TEXT_LIMIT = 120
    const val NOTE_LIMIT = 2_000
    const val REASON_LIMIT = 500

    fun text(value: String?, label: String, limit: Int, previous: String? = null, multiline: Boolean = false) {
        if (value == null || value == previous) return
        require(value.codePointCount(0, value.length) <= limit) { "$label is too long" }
        require(value.none { Character.isISOControl(it) && !(multiline && (it == '\n' || it == '\t')) }) {
            "$label contains unsupported control characters"
        }
    }

    fun customer(customer: Customer, previous: Customer? = null) {
        require(customer.name.isNotBlank()) { "Customer name is required" }
        text(customer.name, "Customer name", SHORT_TEXT_LIMIT, previous?.name)
        text(customer.nickname, "Nickname", SHORT_TEXT_LIMIT, previous?.nickname)
        text(customer.fatherName, "Father name", SHORT_TEXT_LIMIT, previous?.fatherName)
        text(customer.village, "Village", SHORT_TEXT_LIMIT, previous?.village)
        if (!customer.phone.isNullOrBlank() && customer.phone != previous?.phone) {
            val phone = customer.phone.trim()
            require(phone.length <= 64 && phone.withIndex().all { (index, c) ->
                Character.digit(c, 10) in 0..9 || c in " -()" || (c == '+' && index == 0)
            }) { "Phone format is invalid" }
            require(phone.count { Character.digit(it, 10) in 0..9 } in 7..15) { "Phone must contain 7 to 15 digits" }
        }
    }

    fun notes(value: String?, previous: String? = null) = text(value, "Notes", NOTE_LIMIT, previous, multiline = true)

    fun reason(value: String?): String {
        val reason = value?.trim()
        require(!reason.isNullOrBlank()) { "A correction or deletion reason is required" }
        text(reason, "Reason", REASON_LIMIT)
        return reason
    }

    fun date(epochMillis: Long) {
        require(epochMillis in -62_135_596_800_000L..253_402_300_799_999L) { "Date is outside the supported range" }
    }
}
