package com.farmeraccounts.data.farm

import androidx.sqlite.db.SupportSQLiteDatabase
import com.farmeraccounts.domain.farm.LegacyFarmIds

/** Additive ledger upgrade. Generated settlements retain an explicit migration provenance. */
object FarmMigration {
    private const val META = "created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL, version INTEGER NOT NULL, is_deleted INTEGER NOT NULL"
    fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TABLE farm_fields (id TEXT NOT NULL PRIMARY KEY, name TEXT NOT NULL, area_scaled INTEGER, area_unit TEXT, archived INTEGER NOT NULL, $META)")
        db.execSQL("CREATE TABLE crop_seasons (id TEXT NOT NULL PRIMARY KEY, name TEXT NOT NULL, crop TEXT NOT NULL, start_date INTEGER NOT NULL, end_date INTEGER, field_id TEXT, archived INTEGER NOT NULL, $META, FOREIGN KEY(field_id) REFERENCES farm_fields(id) ON DELETE RESTRICT)")
        db.execSQL("CREATE INDEX index_crop_seasons_field_id ON crop_seasons(field_id)")
        db.execSQL("CREATE TABLE expense_details (id TEXT NOT NULL PRIMARY KEY, cost_class TEXT NOT NULL, supplier TEXT, bill_reference TEXT, review_legacy_purpose INTEGER NOT NULL, $META, FOREIGN KEY(id) REFERENCES expenses(id) ON DELETE RESTRICT)")
        db.execSQL("CREATE TABLE expense_allocations (id TEXT NOT NULL PRIMARY KEY, expense_id TEXT NOT NULL, purpose TEXT NOT NULL, amount_paise INTEGER NOT NULL, tractor_id TEXT, field_id TEXT, season_id TEXT, archived INTEGER NOT NULL, $META, FOREIGN KEY(expense_id) REFERENCES expenses(id) ON DELETE RESTRICT, FOREIGN KEY(tractor_id) REFERENCES tractors(id) ON DELETE RESTRICT, FOREIGN KEY(field_id) REFERENCES farm_fields(id) ON DELETE RESTRICT, FOREIGN KEY(season_id) REFERENCES crop_seasons(id) ON DELETE RESTRICT)")
        for (column in listOf("expense_id", "tractor_id", "field_id", "season_id")) db.execSQL("CREATE INDEX index_expense_allocations_$column ON expense_allocations($column)")
        db.execSQL("CREATE TABLE expense_events (id TEXT NOT NULL PRIMARY KEY, expense_id TEXT NOT NULL, event_type TEXT NOT NULL, amount_paise INTEGER NOT NULL, event_date INTEGER NOT NULL, payment_method TEXT, referenced_event_id TEXT, reason TEXT, provenance TEXT, $META, FOREIGN KEY(expense_id) REFERENCES expenses(id) ON DELETE RESTRICT, FOREIGN KEY(referenced_event_id) REFERENCES expense_events(id) ON DELETE RESTRICT)")
        for (column in listOf("expense_id", "referenced_event_id")) db.execSQL("CREATE INDEX index_expense_events_$column ON expense_events($column)")
        db.execSQL("CREATE TABLE expense_payment_allocations (id TEXT NOT NULL PRIMARY KEY, event_id TEXT NOT NULL, allocation_id TEXT NOT NULL, amount_paise INTEGER NOT NULL, $META, FOREIGN KEY(event_id) REFERENCES expense_events(id) ON DELETE RESTRICT, FOREIGN KEY(allocation_id) REFERENCES expense_allocations(id) ON DELETE RESTRICT)")
        for (column in listOf("event_id", "allocation_id")) db.execSQL("CREATE INDEX index_expense_payment_allocations_$column ON expense_payment_allocations($column)")
        db.query("SELECT id,tractor_id,amount_paise,expense_date,created_at,updated_at,is_deleted FROM expenses").use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getString(0)
                val tractor = if (cursor.isNull(1)) null else cursor.getString(1)
                val amount = cursor.getLong(2)
                require(amount > 0L) { "Invalid legacy expense; upgrade rolled back" }
                val allocation = LegacyFarmIds.forRole(id, "allocation")
                val payment = LegacyFarmIds.forRole(id, "payment")
                val distribution = LegacyFarmIds.forRole(id, "payment-allocation")
                val created = cursor.getLong(4)
                val updated = cursor.getLong(5)
                val deleted = cursor.getLong(6)
                db.execSQL("INSERT INTO expense_details VALUES(?, 'ROUTINE', NULL, NULL, ?, ?, ?, 1, ?)", arrayOf(id, if (tractor == null) 1 else 0, created, updated, deleted))
                db.execSQL("INSERT INTO expense_allocations VALUES(?, ?, 'TRACTOR_BUSINESS', ?, ?, NULL, NULL, 0, ?, ?, 1, ?)", arrayOf(allocation, id, amount, tractor, created, updated, deleted))
                db.execSQL("INSERT INTO expense_events VALUES(?, ?, 'PAYMENT', ?, ?, NULL, NULL, NULL, 'LEGACY_PAID_EXPENSE_V1', ?, ?, 1, 0)", arrayOf(payment, id, amount, cursor.getLong(3), created, updated))
                db.execSQL("INSERT INTO expense_payment_allocations VALUES(?, ?, ?, ?, ?, ?, 1, 0)", arrayOf(distribution, payment, allocation, amount, created, updated))
            }
        }
        db.query("PRAGMA foreign_key_check").use { check(!it.moveToFirst()) { "Farm upgrade relationships failed" } }
    }
}
