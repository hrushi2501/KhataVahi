package com.farmeraccounts.data.local.db

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.farmeraccounts.data.remote.mapper.TimestampIsoConverter
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID
import com.farmeraccounts.data.farm.*
import com.farmeraccounts.data.local.db.entity.*
import com.farmeraccounts.data.local.db.dao.*
import com.farmeraccounts.data.local.db.entity.UploadAttemptEntity
import com.farmeraccounts.data.local.db.dao.UploadAttemptDao
import com.farmeraccounts.data.local.db.entity.DeletedLogEntity
import com.farmeraccounts.data.local.db.entity.SyncVersionEntity
import com.farmeraccounts.data.local.db.dao.DeletedLogDao
import com.farmeraccounts.data.local.db.dao.SyncVersionDao
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.farmeraccounts.data.local.db.dao.AuditLogDao
import com.farmeraccounts.data.local.db.dao.CustomerDao
import com.farmeraccounts.data.local.db.dao.ExpenseDao
import com.farmeraccounts.data.local.db.dao.OutboxDao
import com.farmeraccounts.data.local.db.dao.PaymentDao
import com.farmeraccounts.data.local.db.dao.TractorDao
import com.farmeraccounts.data.local.db.dao.WorkEntryDao
import com.farmeraccounts.data.local.db.entity.AuditLogEntity
import com.farmeraccounts.data.local.db.entity.CustomerEntity
import com.farmeraccounts.data.local.db.entity.ExpenseEntity
import com.farmeraccounts.data.local.db.entity.OutboxEntity
import com.farmeraccounts.data.local.db.entity.PaymentEntity
import com.farmeraccounts.data.local.db.entity.TractorEntity
import com.farmeraccounts.data.local.db.entity.WorkEntryEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Room ledger projection with durable offline mutations; confirmed records come from Supabase.
 * Version 2: Complete local accounting engine (Customers, Tractors, Work Entries, Payments, Expenses, Outbox).
 */
@Database(
    entities = [
        AuditLogEntity::class,
        CustomerEntity::class,
        TractorEntity::class,
        WorkEntryEntity::class,
        PaymentEntity::class,
        ExpenseEntity::class,
        OutboxEntity::class,
        DeletedLogEntity::class,
        UploadAttemptEntity::class,
        SyncVersionEntity::class,
        ActionReceiptEntity::class,
        DraftEntity::class,
        SyncCheckpointEntity::class,
        ConflictEntity::class,
        SyncInboxEntity::class, CanonicalEventEntity::class,
        FarmFieldEntity::class, CropSeasonEntity::class, ExpenseDetailsEntity::class,
        ExpenseAllocationEntity::class, ExpenseEventEntity::class, ExpensePaymentAllocationEntity::class,
        ImmutableOperationEntity::class
    ],
    version = 7,
    exportSchema = true
)
abstract class AppDatabase : RoomDatabase() {

    abstract fun auditLogDao(): AuditLogDao
    abstract fun customerDao(): CustomerDao
    abstract fun tractorDao(): TractorDao
    abstract fun workEntryDao(): WorkEntryDao
    abstract fun paymentDao(): PaymentDao
    abstract fun expenseDao(): ExpenseDao
    abstract fun uploadAttemptDao(): UploadAttemptDao
    abstract fun deletedLogDao(): DeletedLogDao
    abstract fun syncVersionDao(): SyncVersionDao
    abstract fun outboxDao(): OutboxDao

    abstract fun actionReceiptDao(): ActionReceiptDao
    abstract fun draftDao(): DraftDao
    abstract fun syncCheckpointDao(): SyncCheckpointDao
    abstract fun conflictDao(): ConflictDao
    abstract fun syncInboxDao(): SyncInboxDao
    abstract fun canonicalEventDao(): CanonicalEventDao
    abstract fun farmDao(): FarmDao
    abstract fun ledgerReadDao(): LedgerReadDao
    abstract fun immutableOperationDao(): ImmutableOperationDao

    companion object {
        const val DATABASE_NAME = "farmer_accounts.db"

        // Deterministic valid RFC 4122 UUIDs for seed tractors (UUID v5 / namespace standard)
        const val SEED_TRACTOR_BIG_ID = "097d55a2-5687-53b5-acf5-df685e2549c1"
        const val SEED_TRACTOR_MINI_ID = "a939418c-eb1e-56dd-abe7-eefd2b09e8fe"

        // Legacy non-UUID seed IDs to migrate from
        private const val LEGACY_TRACTOR_BIG_ID = "tractor_big_mahindra_sarpanch"
        private const val LEGACY_TRACTOR_MINI_ID = "tractor_mini_unknown"

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 1. Customers Table
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS `customers` (
                        `id` TEXT NOT NULL,
                        `name` TEXT NOT NULL,
                        `nickname` TEXT,
                        `father_name` TEXT,
                        `village` TEXT,
                        `phone` TEXT,
                        `created_at` INTEGER NOT NULL,
                        `updated_at` INTEGER NOT NULL,
                        `version` INTEGER NOT NULL,
                        `is_deleted` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_customers_name` ON `customers` (`name`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_customers_village` ON `customers` (`village`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_customers_phone` ON `customers` (`phone`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_customers_is_deleted` ON `customers` (`is_deleted`)")

                // 2. Tractors Table
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS `tractors` (
                        `id` TEXT NOT NULL,
                        `display_name` TEXT NOT NULL,
                        `model` TEXT,
                        `type` TEXT NOT NULL,
                        `created_at` INTEGER NOT NULL,
                        `updated_at` INTEGER NOT NULL,
                        `version` INTEGER NOT NULL,
                        `is_deleted` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_tractors_type` ON `tractors` (`type`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_tractors_is_deleted` ON `tractors` (`is_deleted`)")

                // Seed Initial Tractors
                db.execSQL("""
                    INSERT OR IGNORE INTO `tractors` (`id`, `display_name`, `model`, `type`, `created_at`, `updated_at`, `version`, `is_deleted`)
                    VALUES ('$SEED_TRACTOR_BIG_ID', 'મોટો ટ્રેક્ટર (Big Tractor)', 'Mahindra Sarpanch', 'BIG', 1700000000000, 1700000000000, 1, 0)
                """.trimIndent())
                db.execSQL("""
                    INSERT OR IGNORE INTO `tractors` (`id`, `display_name`, `model`, `type`, `created_at`, `updated_at`, `version`, `is_deleted`)
                    VALUES ('$SEED_TRACTOR_MINI_ID', 'નાનો ટ્રેક્ટર (Mini Tractor)', NULL, 'MINI', 1700000000000, 1700000000000, 1, 0)
                """.trimIndent())

                // 3. Work Entries Table
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS `work_entries` (
                        `id` TEXT NOT NULL,
                        `customer_id` TEXT NOT NULL,
                        `tractor_id` TEXT NOT NULL,
                        `work_type` TEXT NOT NULL,
                        `date` INTEGER NOT NULL,
                        `quantity_scaled` INTEGER NOT NULL,
                        `quantity_unit` TEXT NOT NULL,
                        `rate_per_unit_paise` INTEGER NOT NULL,
                        `total_paise` INTEGER NOT NULL,
                        `notes` TEXT,
                        `created_at` INTEGER NOT NULL,
                        `updated_at` INTEGER NOT NULL,
                        `version` INTEGER NOT NULL,
                        `is_deleted` INTEGER NOT NULL,
                        PRIMARY KEY(`id`),
                        FOREIGN KEY(`customer_id`) REFERENCES `customers`(`id`) ON UPDATE NO ACTION ON DELETE RESTRICT,
                        FOREIGN KEY(`tractor_id`) REFERENCES `tractors`(`id`) ON UPDATE NO ACTION ON DELETE RESTRICT
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_work_entries_customer_id` ON `work_entries` (`customer_id`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_work_entries_tractor_id` ON `work_entries` (`tractor_id`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_work_entries_date` ON `work_entries` (`date`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_work_entries_is_deleted` ON `work_entries` (`is_deleted`)")

                // 4. Payments Table
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS `payments` (
                        `id` TEXT NOT NULL,
                        `customer_id` TEXT NOT NULL,
                        `work_entry_id` TEXT,
                        `amount_paise` INTEGER NOT NULL,
                        `payment_date` INTEGER NOT NULL,
                        `payment_method` TEXT NOT NULL,
                        `notes` TEXT,
                        `created_at` INTEGER NOT NULL,
                        `updated_at` INTEGER NOT NULL,
                        `version` INTEGER NOT NULL,
                        `is_deleted` INTEGER NOT NULL,
                        PRIMARY KEY(`id`),
                        FOREIGN KEY(`customer_id`) REFERENCES `customers`(`id`) ON UPDATE NO ACTION ON DELETE RESTRICT,
                        FOREIGN KEY(`work_entry_id`) REFERENCES `work_entries`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_payments_customer_id` ON `payments` (`customer_id`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_payments_work_entry_id` ON `payments` (`work_entry_id`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_payments_payment_date` ON `payments` (`payment_date`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_payments_is_deleted` ON `payments` (`is_deleted`)")

                // 5. Expenses Table
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS `expenses` (
                        `id` TEXT NOT NULL,
                        `tractor_id` TEXT,
                        `category` TEXT NOT NULL,
                        `amount_paise` INTEGER NOT NULL,
                        `expense_date` INTEGER NOT NULL,
                        `notes` TEXT,
                        `created_at` INTEGER NOT NULL,
                        `updated_at` INTEGER NOT NULL,
                        `version` INTEGER NOT NULL,
                        `is_deleted` INTEGER NOT NULL,
                        PRIMARY KEY(`id`),
                        FOREIGN KEY(`tractor_id`) REFERENCES `tractors`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_expenses_tractor_id` ON `expenses` (`tractor_id`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_expenses_expense_date` ON `expenses` (`expense_date`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_expenses_category` ON `expenses` (`category`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_expenses_is_deleted` ON `expenses` (`is_deleted`)")

                // 6. Outbox Table
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS `outbox` (
                        `sequence_id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `entity_type` TEXT NOT NULL,
                        `entity_id` TEXT NOT NULL,
                        `operation_type` TEXT NOT NULL,
                        `created_at` INTEGER NOT NULL,
                        `retry_count` INTEGER NOT NULL,
                        `sync_status` TEXT NOT NULL
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_outbox_sync_status` ON `outbox` (`sync_status`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_outbox_created_at` ON `outbox` (`created_at`)")
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Room wraps migration in a transaction. Defer parent/child UUID
                // checks until both sides have been updated; never disable FKs.
                db.execSQL("PRAGMA defer_foreign_keys = ON")
                // 1. Add last_error column to outbox table for persistent failure inspection
                db.execSQL("ALTER TABLE `outbox` ADD COLUMN `last_error` TEXT DEFAULT NULL")

                // 2. Resolve legacy non-UUID tractor identifiers to valid RFC 4122 UUIDs
                db.execSQL("UPDATE `tractors` SET `id` = '$SEED_TRACTOR_BIG_ID' WHERE `id` = '$LEGACY_TRACTOR_BIG_ID'")
                db.execSQL("UPDATE `tractors` SET `id` = '$SEED_TRACTOR_MINI_ID' WHERE `id` = '$LEGACY_TRACTOR_MINI_ID'")

                // 3. Update referencing foreign keys in work_entries
                db.execSQL("UPDATE `work_entries` SET `tractor_id` = '$SEED_TRACTOR_BIG_ID' WHERE `tractor_id` = '$LEGACY_TRACTOR_BIG_ID'")
                db.execSQL("UPDATE `work_entries` SET `tractor_id` = '$SEED_TRACTOR_MINI_ID' WHERE `tractor_id` = '$LEGACY_TRACTOR_MINI_ID'")

                // 4. Update referencing foreign keys in expenses
                db.execSQL("UPDATE `expenses` SET `tractor_id` = '$SEED_TRACTOR_BIG_ID' WHERE `tractor_id` = '$LEGACY_TRACTOR_BIG_ID'")
                db.execSQL("UPDATE `expenses` SET `tractor_id` = '$SEED_TRACTOR_MINI_ID' WHERE `tractor_id` = '$LEGACY_TRACTOR_MINI_ID'")

                // Referential identifiers change; preserve original event details/snapshots.
                db.execSQL("UPDATE audit_logs SET entity_id = '$SEED_TRACTOR_BIG_ID' WHERE entity_type = 'TRACTOR' AND entity_id = '$LEGACY_TRACTOR_BIG_ID'")
                db.execSQL("UPDATE audit_logs SET entity_id = '$SEED_TRACTOR_MINI_ID' WHERE entity_type = 'TRACTOR' AND entity_id = '$LEGACY_TRACTOR_MINI_ID'")

                // 5. Update any outbox entries referencing old tractor IDs
                db.execSQL("UPDATE `outbox` SET `entity_id` = '$SEED_TRACTOR_BIG_ID' WHERE `entity_id` = '$LEGACY_TRACTOR_BIG_ID'")
                db.execSQL("UPDATE `outbox` SET `entity_id` = '$SEED_TRACTOR_MINI_ID' WHERE `entity_id` = '$LEGACY_TRACTOR_MINI_ID'")
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""CREATE TABLE IF NOT EXISTS `deleted_logs` (
                    `id` TEXT NOT NULL, `entity_type` TEXT NOT NULL, `entity_id` TEXT NOT NULL,
                    `snapshot_json` TEXT NOT NULL, `reason` TEXT NOT NULL, `timestamp` INTEGER NOT NULL,
                    PRIMARY KEY(`id`))""")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_deleted_logs_timestamp` ON `deleted_logs` (`timestamp`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_deleted_logs_entity_type_entity_id` ON `deleted_logs` (`entity_type`, `entity_id`)")
                db.execSQL("""CREATE TABLE IF NOT EXISTS `upload_attempts` (
                    `request_id` TEXT NOT NULL, `entity_type` TEXT NOT NULL, `entity_id` TEXT NOT NULL,
                    `payload_json` TEXT NOT NULL, `expected_server_version` INTEGER,
                    `submitted_version` INTEGER NOT NULL, `sequence_ids_json` TEXT NOT NULL,
                    PRIMARY KEY(`request_id`))""")
                db.execSQL("""CREATE TABLE IF NOT EXISTS `sync_versions` (
                    `entity_type` TEXT NOT NULL, `entity_id` TEXT NOT NULL, `server_version` INTEGER NOT NULL,
                    PRIMARY KEY(`entity_type`, `entity_id`))""")
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_work_entries_id_customer_id` ON work_entries(id, customer_id)")
                db.execSQL("""CREATE TABLE payments_v5 (
                    id TEXT NOT NULL PRIMARY KEY, customer_id TEXT NOT NULL, work_entry_id TEXT,
                    amount_paise INTEGER NOT NULL, payment_date INTEGER NOT NULL, payment_method TEXT NOT NULL,
                    notes TEXT, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL,
                    version INTEGER NOT NULL, is_deleted INTEGER NOT NULL,
                    FOREIGN KEY(customer_id) REFERENCES customers(id) ON DELETE RESTRICT,
                    FOREIGN KEY(work_entry_id, customer_id) REFERENCES work_entries(id, customer_id) ON DELETE RESTRICT)""")
                db.execSQL("INSERT INTO payments_v5 SELECT * FROM payments")
                db.execSQL("DROP TABLE payments")
                db.execSQL("ALTER TABLE payments_v5 RENAME TO payments")
                for (column in listOf("customer_id", "work_entry_id", "payment_date", "is_deleted")) {
                    db.execSQL("CREATE INDEX index_payments_$column ON payments($column)")
                }
                db.execSQL("CREATE INDEX index_payments_work_entry_id_customer_id ON payments(work_entry_id, customer_id)")
                db.query("PRAGMA foreign_key_check").use { check(!it.moveToFirst()) { "Legacy ledger has invalid relationships; migration rolled back" } }
                db.execSQL("CREATE TABLE IF NOT EXISTS `action_receipts` (`action_id` TEXT NOT NULL, `fingerprint` TEXT NOT NULL, `result_json` TEXT NOT NULL, `created_at` INTEGER NOT NULL, PRIMARY KEY(`action_id`))")
                db.execSQL("CREATE TABLE IF NOT EXISTS `drafts` (`id` TEXT NOT NULL, `form_kind` TEXT NOT NULL, `entity_id` TEXT, `payload_json` TEXT NOT NULL, `action_id` TEXT NOT NULL, `updated_at` INTEGER NOT NULL, PRIMARY KEY(`id`))")
                db.execSQL("CREATE TABLE IF NOT EXISTS `sync_checkpoints` (`owner_id` TEXT NOT NULL, `cursor` INTEGER NOT NULL, `state` TEXT NOT NULL, `high_watermark` INTEGER NOT NULL, `completed_at` INTEGER NOT NULL, PRIMARY KEY(`owner_id`))")
                db.execSQL("CREATE TABLE IF NOT EXISTS `conflicts` (`id` TEXT NOT NULL, `owner_id` TEXT NOT NULL, `entity_type` TEXT NOT NULL, `entity_id` TEXT NOT NULL, `local_json` TEXT NOT NULL, `remote_json` TEXT NOT NULL, `remote_version` INTEGER NOT NULL, `reason` TEXT NOT NULL, `resolved` INTEGER NOT NULL, PRIMARY KEY(`id`))")
                db.execSQL("CREATE TABLE IF NOT EXISTS `immutable_operations` (`id` TEXT NOT NULL, `group_id` TEXT NOT NULL, `entity_type` TEXT NOT NULL, `entity_id` TEXT NOT NULL, `operation` TEXT NOT NULL, `payload_json` TEXT NOT NULL, `reason` TEXT, `predecessor_id` TEXT, `created_at` INTEGER NOT NULL, PRIMARY KEY(`id`))")
                LedgerConstraints.install(db)
            }
        }

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                FarmMigration.migrate(db)
                db.execSQL("CREATE TABLE sync_inbox (id TEXT NOT NULL PRIMARY KEY, owner_id TEXT NOT NULL, sequence_id INTEGER NOT NULL, payload_json TEXT NOT NULL, applied INTEGER NOT NULL)")
                db.execSQL("CREATE INDEX index_sync_inbox_owner_id_sequence_id ON sync_inbox(owner_id, sequence_id)")
                db.execSQL("CREATE TABLE canonical_events (id TEXT NOT NULL PRIMARY KEY, owner_id TEXT NOT NULL, payload_json TEXT NOT NULL)")
            }
        }

        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Verify before installing constraints. Room rolls this transaction back on failure.
                LedgerConstraints.preflightWork(db)
                LedgerConstraints.install(db)
            }
        }

        @Volatile
        private var instance: AppDatabase? = null

        fun getInstance(context: Context): AppDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    DATABASE_NAME
                )
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7)
                    .addCallback(object : Callback() {
                        override fun onCreate(db: SupportSQLiteDatabase) {
                            super.onCreate(db)
                            LedgerConstraints.install(db)
                            // Room invokes onCreate inside its creation transaction. Seed parents
                            // and their outbox entries together before any form can use them.
                            for ((id, name, model, type) in listOf(
                                listOf(SEED_TRACTOR_BIG_ID, "મોટો ટ્રેક્ટર (Big Tractor)", "Mahindra Sarpanch", "BIG"),
                                listOf(SEED_TRACTOR_MINI_ID, "નાનો ટ્રેક્ટર (Mini Tractor)", null, "MINI")
                            )) {
                                val tractorId = requireNotNull(id)
                                val tractorName = requireNotNull(name)
                                val tractorType = requireNotNull(type)
                                val now = System.currentTimeMillis()
                                db.execSQL("INSERT INTO tractors (id, display_name, model, type, created_at, updated_at, version, is_deleted) VALUES (?, ?, ?, ?, ?, ?, 1, 0)", arrayOf(tractorId, tractorName, model, tractorType, now, now))
                                val outboxValues = ContentValues().apply {
                                    put("entity_type", "TRACTOR")
                                    put("entity_id", tractorId)
                                    put("operation_type", "INSERT")
                                    put("created_at", now)
                                    put("retry_count", 0)
                                    put("sync_status", "PENDING")
                                }
                                val seq = db.insert("outbox", SQLiteDatabase.CONFLICT_ABORT, outboxValues)
                                val iso = TimestampIsoConverter.toIsoString(now)
                                val record = buildJsonObject {
                                    put("id", tractorId)
                                    put("owner_id", "")
                                    put("display_name", tractorName)
                                    if (model == null) put("model", JsonNull) else put("model", model)
                                    put("type", tractorType)
                                    put("created_at", iso)
                                    put("updated_at", iso)
                                    put("version", 1L)
                                    put("is_deleted", false)
                                }
                                val payload = buildJsonObject {
                                    put("record", record)
                                    put("outbox_sequence_id", seq)
                                }.toString()
                                val eventId = UUID.randomUUID().toString()
                                db.execSQL(
                                    "INSERT INTO immutable_operations (id, group_id, entity_type, entity_id, operation, payload_json, reason, predecessor_id, created_at) VALUES (?, ?, 'TRACTOR', ?, 'CREATE', ?, NULL, NULL, ?)",
                                    arrayOf(eventId, eventId, tractorId, payload, now)
                                )
                            }
                        }
                    })
                    .build().also { instance = it }
            }
        }
    }
}
