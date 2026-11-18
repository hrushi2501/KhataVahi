package com.farmeraccounts.data.local.db

import androidx.sqlite.db.SupportSQLiteDatabase

/** Storage rules apply equally to local callers and hydrated rows. Command rules live above this layer. */
object LedgerConstraints {
    // q*r/1000, decomposed so no intermediate overflows when the result fits Long.
    // SQLite promotes overflowing integer arithmetic to REAL; reject that explicitly.
    private fun roundedTotal(q: String, r: String): String =
        "(($q / 1000) * $r + ($q % 1000) * ($r / 1000) + ((($q % 1000) * ($r % 1000) + 500) / 1000))"

    fun preflightWork(db: SupportSQLiteDatabase) {
        val expected = roundedTotal("quantity_scaled", "rate_per_unit_paise")
        db.query("""SELECT id FROM work_entries WHERE typeof(quantity_scaled) != 'integer' OR typeof(rate_per_unit_paise) != 'integer' OR typeof(total_paise) != 'integer' OR quantity_scaled <= 0 OR rate_per_unit_paise < 0
            OR total_paise < 0 OR typeof($expected) != 'integer' OR total_paise != $expected LIMIT 1""").use {
            check(!it.moveToFirst()) { "Ledger work amounts are inconsistent or out of range; migration was rolled back and requires review" }
        }
    }

    fun install(db: SupportSQLiteDatabase) {
        val expectedWork = roundedTotal("NEW.quantity_scaled", "NEW.rate_per_unit_paise")
        val conditions = mapOf(
            "customers" to "length(trim(NEW.name)) = 0 OR NEW.version < 1",
            "tractors" to "length(trim(NEW.display_name)) = 0 OR NEW.version < 1",
            "work_entries" to "typeof(NEW.quantity_scaled) != 'integer' OR typeof(NEW.rate_per_unit_paise) != 'integer' OR typeof(NEW.total_paise) != 'integer' OR NEW.version < 1 OR NEW.quantity_scaled <= 0 OR NEW.rate_per_unit_paise < 0 OR NEW.total_paise < 0 OR NEW.quantity_unit NOT IN ('BIGHA','ACRE','HOUR','TRIP') OR typeof($expectedWork) != 'integer' OR NEW.total_paise != $expectedWork",
            "payments" to "NEW.version < 1 OR NEW.amount_paise <= 0 OR NEW.payment_method NOT IN ('CASH','ONLINE_UPI','BANK_TRANSFER','CROP_EXCHANGE','OTHER')",
            "expenses" to "NEW.version < 1 OR NEW.amount_paise <= 0"
        )
        for ((table, condition) in conditions) {
            for (operation in listOf("INSERT", "UPDATE")) {
                db.execSQL("DROP TRIGGER IF EXISTS validate_${table}_${operation.lowercase()}")
                db.execSQL("""CREATE TRIGGER validate_${table}_${operation.lowercase()}
                    BEFORE $operation ON $table WHEN $condition
                    BEGIN SELECT RAISE(ABORT, 'INVALID_LEDGER_RECORD'); END""".trimIndent())
            }
        }
    }
}
