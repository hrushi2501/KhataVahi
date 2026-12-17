package com.farmeraccounts.core.util

import java.math.BigInteger

/**
 * Normalizes user numeric input supporting both English, Gujarati, and Devanagari numerals.
 * Strictly maintains integer/paise precision without converting through Float or Double.
 */
object NumericInputNormalizer {

    /**
     * Translates Gujarati (૦-૯) and Devanagari (०-९) digits into ASCII 0-9.
     * Strips commas, currency symbols, and extra spaces.
     */
    fun normalizeDigits(input: String?): String {
        if (input.isNullOrBlank() || input.length > MAX_INPUT_LENGTH) return ""
        val sb = StringBuilder()
        for (ch in input.trim()) {
            when (ch) {
                // Gujarati numerals (U+0AE6 to U+0AEF)
                in '\u0AE6'..'\u0AEF' -> sb.append(ch - '\u0AE6')
                // Devanagari numerals (U+0966 to U+096F)
                in '\u0966'..'\u096F' -> sb.append(ch - '\u0966')
                // Standard ASCII numerals and decimal separator
                in '0'..'9', '.' -> sb.append(ch)
                // Ignore commas, spaces, currency symbols
                ',', ' ', '\u00A0', '₹', '-' -> {
                    if (ch == '-' && sb.isEmpty()) sb.append(ch)
                }
            }
        }
        return sb.toString()
    }

    const val MAX_INPUT_LENGTH = 64

    enum class ParseError { EMPTY, TOO_LONG, MALFORMED, PRECISION, OUT_OF_RANGE }

    sealed interface ParseResult {
        data class Valid(val value: Long) : ParseResult
        data class Invalid(val reason: ParseError) : ParseResult
    }

    fun parseMoney(input: String?): ParseResult = parseScaled(input, 2)
    fun parseNonNegativeMoney(input: String?): ParseResult {
        val result = parseMoney(input)
        return if (result is ParseResult.Valid && result.value < 0L) {
            ParseResult.Invalid(ParseError.MALFORMED)
        } else {
            result
        }
    }
    fun parseQuantity(input: String?): ParseResult = parseScaled(input, 3)

    /** Compatibility for existing positive-field callers; new UI uses typed parsing. */
    fun parseRupeesToPaise(input: String?): Long = (parseNonNegativeMoney(input) as? ParseResult.Valid)?.value ?: 0L
    fun parseQuantityToScaled(input: String?): Long = (parseQuantity(input) as? ParseResult.Valid)?.value?.takeIf { it >= 0L } ?: 0L

    private fun parseScaled(input: String?, decimals: Int): ParseResult {
        if (input != null && input.length > MAX_INPUT_LENGTH) return ParseResult.Invalid(ParseError.TOO_LONG)
        val normalized = normalizeNumericInput(input) ?: return ParseResult.Invalid(ParseError.MALFORMED)
        if (normalized.isEmpty()) return ParseResult.Invalid(ParseError.EMPTY)
        val negative = normalized.startsWith('-')
        val number = if (negative) normalized.drop(1) else normalized
        val parts = number.split('.')
        if (parts.size > 2 || parts.any { part -> part.any { it !in '0'..'9' } } ||
            parts.sumOf { it.length } == 0) return ParseResult.Invalid(ParseError.MALFORMED)
        if (parts.size == 2 && parts[1].length > decimals) return ParseResult.Invalid(ParseError.PRECISION)
        val whole = BigInteger(parts[0].ifEmpty { "0" })
        val fraction = BigInteger(parts.getOrElse(1) { "" }.padEnd(decimals, '0'))
        val value = whole.multiply(BigInteger.TEN.pow(decimals)).add(fraction)
            .let { if (negative) it.negate() else it }
        return if (value in LONG_MIN..LONG_MAX) ParseResult.Valid(value.toLong())
            else ParseResult.Invalid(ParseError.OUT_OF_RANGE)
    }

    /** Return only supported display characters and digits; unknown characters invalidate input. */
    private fun normalizeNumericInput(input: String?): String? {
        if (input.isNullOrBlank()) return ""
        val result = StringBuilder()
        for (ch in input.trim()) {
            when (ch) {
                in '\u0AE6'..'\u0AEF' -> result.append(ch - '\u0AE6')
                in '\u0966'..'\u096F' -> result.append(ch - '\u0966')
                in '0'..'9', '.' -> result.append(ch)
                ',', ' ', '\u00A0', '₹' -> Unit
                '-' -> if (result.isEmpty()) result.append(ch) else return null
                else -> return null
            }
        }
        return result.toString()
    }

    private val LONG_MIN = BigInteger.valueOf(Long.MIN_VALUE)
    private val LONG_MAX = BigInteger.valueOf(Long.MAX_VALUE)
}

