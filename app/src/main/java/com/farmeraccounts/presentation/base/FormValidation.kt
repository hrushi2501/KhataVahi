package com.farmeraccounts.presentation.base

import com.farmeraccounts.core.util.NumericInputNormalizer

/** Strict form validation before a local financial write. */
object FormValidation {
    fun positiveAmount(text: String?): Boolean =
        NumericInputNormalizer.parseRupeesToPaise(text) > 0L

    fun positiveQuantity(text: String?): Boolean =
        NumericInputNormalizer.parseQuantityToScaled(text) > 0L

    fun optionalPayment(text: String?): Boolean {
        if (text.isNullOrBlank()) return true
        return NumericInputNormalizer.parseNonNegativeMoney(text) is NumericInputNormalizer.ParseResult.Valid
    }
}
