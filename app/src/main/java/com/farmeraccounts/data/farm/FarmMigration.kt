package com.farmeraccounts.data.farm

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import com.farmeraccounts.data.remote.dto.ExpenseAllocationDto
import com.farmeraccounts.data.remote.dto.ExpenseDetailsDto
import com.farmeraccounts.data.remote.dto.ExpenseDto
import com.farmeraccounts.data.remote.dto.ExpenseEventDto
import com.farmeraccounts.data.remote.dto.ExpensePaymentAllocationDto
import com.farmeraccounts.data.remote.mapper.TimestampIsoConverter
import com.farmeraccounts.domain.farm.LegacyFarmIds
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import java.util.UUID

/** Additive ledger upgrade. Generated settlements retain an explicit migration provenance. */
object FarmMigration {
    private const val META = "created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL, version INTEGER NOT NULL, is_deleted INTEGER NOT NULL"
    private val json = Json { encodeDefaults = true }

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
        db.query("SELECT id,tractor_id,amount_paise,expense_date,created_at,updated_at,is_deleted,category,notes,version FROM expenses").use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getString(0)
                val tractor = if (cursor.isNull(1)) null else cursor.getString(1)
                val amount = cursor.getLong(2)
                require(amount > 0L) { "Invalid legacy expense; upgrade rolled back" }
                val expenseDate = cursor.getLong(3)
                val allocation = LegacyFarmIds.forRole(id, "allocation")
                val payment = LegacyFarmIds.forRole(id, "payment")
                val distribution = LegacyFarmIds.forRole(id, "payment-allocation")
                val created = cursor.getLong(4)
                val updated = cursor.getLong(5)
                val deleted = cursor.getLong(6)
                val category = cursor.getString(7)
                val notes = if (cursor.isNull(8)) null else cursor.getString(8)
                val version = cursor.getLong(9)
                val reviewLegacyPurpose = tractor == null
                val isDeleted = deleted != 0L
                db.execSQL("INSERT INTO expense_details VALUES(?, 'ROUTINE', NULL, NULL, ?, ?, ?, 1, ?)", arrayOf(id, if (reviewLegacyPurpose) 1 else 0, created, updated, deleted))
                db.execSQL("INSERT INTO expense_allocations VALUES(?, ?, 'TRACTOR_BUSINESS', ?, ?, NULL, NULL, 0, ?, ?, 1, ?)", arrayOf(allocation, id, amount, tractor, created, updated, deleted))
                db.execSQL("INSERT INTO expense_events VALUES(?, ?, 'PAYMENT', ?, ?, NULL, NULL, NULL, 'LEGACY_PAID_EXPENSE_V1', ?, ?, 1, 0)", arrayOf(payment, id, amount, expenseDate, created, updated))
                db.execSQL("INSERT INTO expense_payment_allocations VALUES(?, ?, ?, ?, ?, ?, 1, 0)", arrayOf(distribution, payment, allocation, amount, created, updated))

                enqueueMigratedExpenseChildrenIfUnconfirmed(
                    db = db,
                    expenseId = id,
                    tractorId = tractor,
                    category = category,
                    amountPaise = amount,
                    expenseDate = expenseDate,
                    notes = notes,
                    createdAt = created,
                    updatedAt = updated,
                    version = version,
                    isDeleted = isDeleted,
                    reviewLegacyPurpose = reviewLegacyPurpose,
                    allocationId = allocation,
                    paymentId = payment,
                    distributionId = distribution
                )
            }
        }
        db.query("PRAGMA foreign_key_check").use { check(!it.moveToFirst()) { "Farm upgrade relationships failed" } }
    }

    private fun enqueueMigratedExpenseChildrenIfUnconfirmed(
        db: SupportSQLiteDatabase,
        expenseId: String,
        tractorId: String?,
        category: String,
        amountPaise: Long,
        expenseDate: Long,
        notes: String?,
        createdAt: Long,
        updatedAt: Long,
        version: Long,
        isDeleted: Boolean,
        reviewLegacyPurpose: Boolean,
        allocationId: String,
        paymentId: String,
        distributionId: String
    ) {
        var expenseOutboxSeq: Long? = null
        var expenseOutboxOp = "INSERT"
        var expenseOutboxCreated = createdAt
        db.query(
            "SELECT sequence_id, operation_type, created_at FROM outbox WHERE entity_type = 'EXPENSE' AND entity_id = ? AND sync_status != 'CONFIRMED' ORDER BY sequence_id ASC LIMIT 1",
            arrayOf(expenseId)
        ).use { outboxCursor ->
            if (outboxCursor.moveToFirst()) {
                expenseOutboxSeq = outboxCursor.getLong(0)
                expenseOutboxOp = outboxCursor.getString(1)
                expenseOutboxCreated = outboxCursor.getLong(2)
            }
        }
        val parentSeq = expenseOutboxSeq ?: return
        val groupId = UUID.nameUUIDFromBytes("khatavahi:migration-v5-v6:$expenseId".toByteArray(Charsets.UTF_8)).toString()

        var hasParentImmutable = false
        db.query(
            "SELECT id FROM immutable_operations WHERE entity_type = 'EXPENSE' AND entity_id = ? LIMIT 1",
            arrayOf(expenseId)
        ).use { immCursor ->
            hasParentImmutable = immCursor.moveToFirst()
        }
        if (hasParentImmutable) {
            db.execSQL(
                "UPDATE immutable_operations SET group_id = ? WHERE entity_type = 'EXPENSE' AND entity_id = ?",
                arrayOf(groupId, expenseId)
            )
        } else {
            val expenseDto = ExpenseDto(
                id = expenseId,
                ownerId = "",
                tractorId = tractorId,
                category = category,
                amountPaise = amountPaise,
                expenseDate = TimestampIsoConverter.toIsoString(expenseDate),
                notes = notes,
                createdAt = TimestampIsoConverter.toIsoString(createdAt),
                updatedAt = TimestampIsoConverter.toIsoString(updatedAt),
                version = version,
                isDeleted = isDeleted
            )
            val opName = when (expenseOutboxOp) {
                "INSERT" -> "CREATE"
                "SOFT_DELETE" -> "DELETE"
                else -> "UPDATE"
            }
            val payload = buildJsonObject {
                put("record", json.encodeToJsonElement(expenseDto).jsonObject)
                put("outbox_sequence_id", JsonPrimitive(parentSeq))
            }.toString()
            val eventId = UUID.nameUUIDFromBytes("khatavahi:migration-v5-v6:$expenseId:EXPENSE:$expenseId".toByteArray(Charsets.UTF_8)).toString()
            db.execSQL(
                "INSERT INTO immutable_operations (id, group_id, entity_type, entity_id, operation, payload_json, reason, predecessor_id, created_at) VALUES (?, ?, 'EXPENSE', ?, ?, ?, NULL, NULL, ?)",
                arrayOf(eventId, groupId, expenseId, opName, payload, expenseOutboxCreated)
            )
        }

        val createdIso = TimestampIsoConverter.toIsoString(createdAt)
        val updatedIso = TimestampIsoConverter.toIsoString(updatedAt)
        val eventDateIso = TimestampIsoConverter.toIsoString(expenseDate)

        val children = listOf(
            Triple(
                "EXPENSE_DETAILS",
                expenseId,
                json.encodeToJsonElement(
                    ExpenseDetailsDto(
                        id = expenseId,
                        costClass = "ROUTINE",
                        supplier = null,
                        billReference = null,
                        reviewLegacyPurpose = reviewLegacyPurpose,
                        createdAt = createdIso,
                        updatedAt = updatedIso,
                        version = 1L,
                        isDeleted = isDeleted
                    )
                ).jsonObject
            ),
            Triple(
                "EXPENSE_ALLOCATION",
                allocationId,
                json.encodeToJsonElement(
                    ExpenseAllocationDto(
                        id = allocationId,
                        expenseId = expenseId,
                        purpose = "TRACTOR_BUSINESS",
                        amountPaise = amountPaise,
                        tractorId = tractorId,
                        fieldId = null,
                        seasonId = null,
                        archived = false,
                        createdAt = createdIso,
                        updatedAt = updatedIso,
                        version = 1L,
                        isDeleted = isDeleted
                    )
                ).jsonObject
            ),
            Triple(
                "EXPENSE_EVENT",
                paymentId,
                json.encodeToJsonElement(
                    ExpenseEventDto(
                        id = paymentId,
                        expenseId = expenseId,
                        eventType = "PAYMENT",
                        amountPaise = amountPaise,
                        eventDate = eventDateIso,
                        paymentMethod = null,
                        referencedEventId = null,
                        reason = null,
                        provenance = "LEGACY_PAID_EXPENSE_V1",
                        createdAt = createdIso,
                        updatedAt = updatedIso,
                        version = 1L,
                        isDeleted = false
                    )
                ).jsonObject
            ),
            Triple(
                "EXPENSE_PAYMENT_ALLOCATION",
                distributionId,
                json.encodeToJsonElement(
                    ExpensePaymentAllocationDto(
                        id = distributionId,
                        eventId = paymentId,
                        allocationId = allocationId,
                        amountPaise = amountPaise,
                        createdAt = createdIso,
                        updatedAt = updatedIso,
                        version = 1L,
                        isDeleted = false
                    )
                ).jsonObject
            )
        )

        for ((entityType, entityId, recordJson) in children) {
            val outboxValues = ContentValues().apply {
                put("entity_type", entityType)
                put("entity_id", entityId)
                put("operation_type", "INSERT")
                put("created_at", createdAt)
                put("retry_count", 0)
                put("sync_status", "PENDING")
            }
            val seq = db.insert("outbox", SQLiteDatabase.CONFLICT_ABORT, outboxValues)
            val payload = buildJsonObject {
                put("record", recordJson)
                put("outbox_sequence_id", JsonPrimitive(seq))
            }.toString()
            val eventId = UUID.nameUUIDFromBytes("khatavahi:migration-v5-v6:$expenseId:$entityType:$entityId".toByteArray(Charsets.UTF_8)).toString()
            db.execSQL(
                "INSERT INTO immutable_operations (id, group_id, entity_type, entity_id, operation, payload_json, reason, predecessor_id, created_at) VALUES (?, ?, ?, ?, 'CREATE', ?, NULL, NULL, ?)",
                arrayOf(eventId, groupId, entityType, entityId, payload, createdAt)
            )
        }
    }
}
