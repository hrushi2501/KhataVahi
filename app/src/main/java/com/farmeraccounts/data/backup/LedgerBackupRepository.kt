package com.farmeraccounts.data.backup

import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
import com.farmeraccounts.data.local.db.AppDatabase
import com.farmeraccounts.data.local.db.LedgerMaintenance
import com.farmeraccounts.data.local.db.entity.SyncCheckpointEntity
import com.farmeraccounts.data.sync.SyncRunPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import kotlinx.serialization.decodeFromString
import java.io.*
import java.security.MessageDigest
import java.math.BigInteger
import com.farmeraccounts.data.farm.FarmRepository
import com.farmeraccounts.domain.farm.PaymentApportionment
import kotlinx.coroutines.flow.first
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Independent recovery; SQL table/column names come exclusively from the current Room schema. */
class LedgerBackupRepository(private val context: Context, private val database: AppDatabase) {
    data class Result(val rows: Long, val hasUnsavedDrafts: Boolean)
    private val json = Json { encodeDefaults = true }

    suspend fun export(uri: Uri, password: CharArray): Result = withContext(Dispatchers.IO) {
        val encrypted = File.createTempFile("ledger_export_", ".kvbackup", context.cacheDir)
        val staging = File.createTempFile("ledger_verify_", ".zip", context.cacheDir)
        try {
            val legacyBinding = SyncRunPreferences(context,database).boundOwner()
            var count = 0L
            val drafts = database.draftDao().getAll().isNotEmpty()
            database.withTransaction {
                val sql = database.openHelper.readableDatabase
                val binding = database.syncCheckpointDao().get("__ledger_owner__")?.state ?: legacyBinding
                require(legacyBinding == null || binding == legacyBinding) { "Ledger owner changed during export" }
                val members = mutableListOf<JsonObject>()
                encrypted.outputStream().use { output -> EncryptedBackupCodec.encrypt(output,password) { cipher ->
                    ZipOutputStream(cipher).use { zip ->
                        for (table in tables()) {
                            zip.putNextEntry(ZipEntry("$table.jsonl"))
                            val digest = MessageDigest.getInstance("SHA-256")
                            var rows = 0L
                            sql.query("SELECT * FROM ${quote(table)} ORDER BY rowid").use { cursor ->
                                while (cursor.moveToNext()) {
                                    val row = buildJsonObject {
                                        cursor.columnNames.forEachIndexed { index, name -> put(name, when (cursor.getType(index)) {
                                            android.database.Cursor.FIELD_TYPE_NULL -> JsonNull
                                            android.database.Cursor.FIELD_TYPE_INTEGER -> JsonPrimitive(cursor.getLong(index))
                                            android.database.Cursor.FIELD_TYPE_STRING -> JsonPrimitive(cursor.getString(index))
                                            else -> error("Unsupported ledger field type")
                                        }) }
                                    }.toString().toByteArray(Charsets.UTF_8) + byteArrayOf(10)
                                    require(row.size <= MAX_RECORD) { "A ledger record is too large" }
                                    zip.write(row); digest.update(row); rows++; count++
                                    require(count <= MAX_ROWS) { "Ledger exceeds the recovery record limit" }
                                }
                            }
                            zip.closeEntry()
                            members += buildJsonObject { put("table",table); put("rows",rows); put("sha256",hex(digest.digest())) }
                        }
                        val sequences = buildJsonObject {
                            sql.query("SELECT name,seq FROM sqlite_sequence").use { while(it.moveToNext()) put(it.getString(0),it.getLong(1)) }
                        }
                        val manifest = buildJsonObject {
                            put("format",1); put("schema",sql.version); put("created_at",System.currentTimeMillis())
                            put("owner",binding?.let(::JsonPrimitive) ?: JsonNull)
                            put("members",JsonArray(members)); put("sequences",sequences)
                        }
                        zip.putNextEntry(ZipEntry("manifest.json")); zip.write(manifest.toString().toByteArray(Charsets.UTF_8)); zip.closeEntry()
                    }
                }}
            }
            require(encrypted.length() <= EncryptedBackupCodec.MAX_ENCRYPTED_BYTES) { "Backup is too large" }
            requireNotNull(context.contentResolver.openOutputStream(uri,"wt")) { "Cannot open backup destination" }.use { out -> encrypted.inputStream().use { it.copyTo(out) } }
            requireNotNull(context.contentResolver.openInputStream(uri)).use { input -> staging.outputStream().use { EncryptedBackupCodec.decrypt(input,it,password) } }
            validate(staging)
            Result(count,drafts)
        } finally { password.fill('\u0000'); encrypted.delete(); staging.delete() }
    }

    suspend fun restore(uri: Uri, password: CharArray): Result = withContext(Dispatchers.IO) {
        val encrypted = File.createTempFile("ledger_import_", ".kvbackup",context.cacheDir)
        val staging = File.createTempFile("ledger_stage_", ".zip",context.cacheDir)
        try {
            requireNotNull(context.contentResolver.openInputStream(uri)).use { input -> encrypted.outputStream().use { out ->
                val buffer = ByteArray(8192); var bytes = 0L
                while (true) { val n=input.read(buffer); if(n<0) break; bytes+=n
                    require(bytes <= EncryptedBackupCodec.MAX_ENCRYPTED_BYTES) { "Backup is too large" }; out.write(buffer,0,n) }
            }}
            encrypted.inputStream().use { input -> staging.outputStream().use { EncryptedBackupCodec.decrypt(input,it,password) } }
            val manifest = validate(staging)
            val owner = manifest["owner"]?.jsonPrimitive?.contentOrNull
            val currentOwner = SyncRunPreferences(context,database).boundOwner()
            require(currentOwner == null || owner == currentOwner) { "This backup belongs to another ledger owner" }
            val rows = manifest.getValue("members").jsonArray.sumOf { it.jsonObject.getValue("rows").jsonPrimitive.long }
            LedgerMaintenance.mutex.withLock {
                val latestOwner = SyncRunPreferences(context,database).boundOwner()
                require(latestOwner == null || owner == latestOwner) { "This backup belongs to another ledger owner" }
                database.withTransaction {
                    val transactionOwner = database.syncCheckpointDao().get("__ledger_owner__")?.state ?: latestOwner
                    require(transactionOwner == null || owner == transactionOwner) { "This backup belongs to another ledger owner" }
                    requireEmptyLedger()
                    val sql = database.openHelper.writableDatabase
                    // Only pristine system seeds and their enrollment may be reconciled in an empty ledger.
                    sql.execSQL("DELETE FROM outbox")
                    sql.execSQL("DELETE FROM tractors")
                    sql.execSQL("DELETE FROM sync_checkpoints")
                    ZipFile(staging).use { zip ->
                        for (table in dependencyOrder()) {
                            val entry = requireNotNull(zip.getEntry("$table.jsonl"))
                            zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).use { reader ->
                                while(true) {
                                    val line = readLine(reader) ?: break
                                    val row = json.parseToJsonElement(line).jsonObject
                                    val columns = row.keys.toList()
                                    val args = columns.map { column -> row.getValue(column).let { value ->
                                        if(value is JsonNull) null else value.jsonPrimitive.let { if(it.isString) it.content else it.long }
                                    }}.toTypedArray()
                                    sql.execSQL("INSERT INTO ${quote(table)} (${columns.joinToString(",") { quote(it) }}) VALUES (${columns.joinToString(",") { "?" }})",args)
                                }
                            }
                        }
                    }
                    manifest.getValue("sequences").jsonObject.forEach { (table,value) ->
                        require(table in tables()) { "Invalid sequence table" }
                        sql.execSQL("DELETE FROM sqlite_sequence WHERE name = ?",arrayOf(table))
                        sql.execSQL("INSERT INTO sqlite_sequence(name,seq) VALUES(?,?)", arrayOf(table,value.jsonPrimitive.long))
                    }
                    sql.query("PRAGMA foreign_key_check").use { require(!it.moveToFirst()) { "Backup relationships are invalid" } }
                    validateRestoredLedger(owner)
                    // Interrupted attempts keep exact request identities. In-flight claims are safe to retry.
                    sql.execSQL("UPDATE outbox SET sync_status = 'PENDING' WHERE sync_status = 'IN_PROGRESS'")
                    val checkpoints = database.syncCheckpointDao().getAll()
                    for (checkpoint in checkpoints.filter { !it.ownerId.startsWith("__") })
                        database.syncCheckpointDao().set(checkpoint.copy(state="REQUIRES_REVIEW",completedAt=0))
                    if(owner != null) {
                        database.syncCheckpointDao().set(SyncCheckpointEntity("__ledger_owner__",0,owner,0,0))
                        // A restored ledger must revalidate cloud state before ordinary uploads.
                        database.syncCheckpointDao().set(SyncCheckpointEntity("__initial_hydration_$owner",0,"IN_PROGRESS",0,0))
                    }
                }
            }
            Result(rows,false)
        } finally { password.fill('\u0000'); encrypted.delete(); staging.delete() }
    }

    /** Validate staged rows inside the same transaction as restore; any failure rolls back every insert. */
    private suspend fun validateRestoredLedger(owner: String?) {
        val storedOwner = database.syncCheckpointDao().get("__ledger_owner__")?.state
        require(storedOwner == null || storedOwner == owner) { "Backup owner binding is inconsistent" }
        val inbox = database.syncInboxDao().getAll()
        val conflicts = database.conflictDao().getAll()
        val history = database.canonicalEventDao().getAll()
        require(inbox.all { it.ownerId == owner } && conflicts.all { it.ownerId == owner } && history.all { it.ownerId == owner }) {
            "Backup contains another owner's sync records"
        }
        val outbox = database.outboxDao().getUnconfirmed().associateBy { it.sequenceId }
        val claimed = mutableSetOf<Long>()
        for (attempt in database.uploadAttemptDao().getAll()) {
            val sequences = Json.decodeFromString<List<Long>>(attempt.sequenceIdsJson)
            require(sequences.isNotEmpty() && sequences.distinct().size == sequences.size && sequences.all { it in outbox && claimed.add(it) }) {
                "Invalid pending request references"
            }
            val request = Json.parseToJsonElement(attempt.payloadJson).jsonObject
            require(request["p_request_id"]?.jsonPrimitive?.content == attempt.requestId) { "Invalid pending request identity" }
            val payloads = request["p_envelope"]?.jsonObject?.get("changes")?.jsonArray?.map { it.jsonObject.getValue("payload").jsonObject }
                ?: listOf(request.getValue("p_payload").jsonObject)
            require(owner != null && payloads.isNotEmpty() && payloads.all { it["owner_id"]?.jsonPrimitive?.content == owner }) {
                "Pending request owner mismatch"
            }
        }
        val farm = database.farmDao()
        val allocations = farm.allAllocations().associateBy { it.id }
        val events = farm.allEvents().associateBy { it.id }
        val paymentLines = farm.allPaymentAllocations().filterNot { it.isDeleted }
        for (line in paymentLines) {
            val event = requireNotNull(events[line.eventId]) { "Missing bill event" }
            val allocation = requireNotNull(allocations[line.allocationId]) { "Missing bill allocation" }
            require(!event.isDeleted && event.expenseId == allocation.expenseId && line.amountPaise != 0L) { "Invalid bill allocation relationship" }
        }
        for (event in events.values.filterNot { it.isDeleted }) {
            require(event.amountPaise > 0 && event.version > 0) { "Invalid bill event" }
            val sum = paymentLines.filter { it.eventId == event.id }.fold(BigInteger.ZERO) { acc, row -> acc + BigInteger.valueOf(row.amountPaise) }
            val expected = when(event.eventType) {
                "PAYMENT" -> BigInteger.valueOf(event.amountPaise)
                "PAYMENT_REVERSAL", "CASH_REFUND" -> BigInteger.valueOf(event.amountPaise).negate()
                "BILL_CREDIT", "BILL_DEBIT", "ALLOCATION_RECLASSIFICATION" -> BigInteger.ZERO
                else -> error("Unsupported bill event")
            }
            require(sum == expected) { "Bill event allocations do not balance" }
            if (event.eventType == "PAYMENT_REVERSAL" || event.eventType == "CASH_REFUND") {
                val original = events[event.referencedEventId]
                require(original != null && !original.isDeleted && original.expenseId == event.expenseId && original.eventType == "PAYMENT") { "Invalid payment reversal" }
            }
        }
        for (payment in events.values.filter { !it.isDeleted && it.eventType == "PAYMENT" }) {
            val reversed = events.values.filter { !it.isDeleted && it.referencedEventId == payment.id && it.eventType in listOf("PAYMENT_REVERSAL", "CASH_REFUND") }
                .fold(BigInteger.ZERO) { sum, row -> sum + BigInteger.valueOf(row.amountPaise) }
            require(reversed <= BigInteger.valueOf(payment.amountPaise)) { "Payment reversal exceeds the original" }
        }
        val repository = FarmRepository(database)
        for (expense in database.expenseDao().getAllActiveFlow().first()) {
            if (farm.details(expense.id) == null) {
                require(events.values.none { it.expenseId == expense.id } && allocations.values.none { it.expenseId == expense.id }) {
                    "Incomplete legacy expense data"
                }
                continue
            }
            val summary = repository.getBill(expense.id)
            val expected = if (summary.effectiveCostPaise == 0L) emptyMap() else
                PaymentApportionment.cumulative(summary.allocations.associate { it.id to it.amountPaise }, summary.paidPaise)
            val actual = paymentLines.filter { allocations[it.allocationId]?.expenseId == expense.id }
                .groupBy { it.allocationId }.mapValues { (_, lines) -> lines.fold(BigInteger.ZERO) { sum, row -> sum + BigInteger.valueOf(row.amountPaise) } }
            require(actual.all { (id, amount) -> amount == BigInteger.valueOf(expected[id] ?: 0L) } &&
                expected.all { (id, amount) -> (actual[id] ?: BigInteger.ZERO) == BigInteger.valueOf(amount) }) {
                "Bill settlement allocation is inconsistent"
            }
        }
    }

    private fun tables(): List<String> {
        val result=mutableListOf<String>()
        database.openHelper.readableDatabase.query("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' AND name NOT IN ('room_master_table','android_metadata','drafts') ORDER BY name").use {
            while(it.moveToNext()) result += it.getString(0)
        }
        return result
    }

    private fun dependencyOrder(): List<String> {
        val remaining=tables().toMutableSet(); val ordered=mutableListOf<String>()
        while(remaining.isNotEmpty()) {
            val next=remaining.firstOrNull { table ->
                val parents=mutableSetOf<String>()
                database.openHelper.readableDatabase.query("PRAGMA foreign_key_list(${quote(table)})").use { cursor ->
                    while(cursor.moveToNext()) parents += cursor.getString(cursor.getColumnIndexOrThrow("table"))
                }
                parents.none { it in remaining && it != table }
            } ?: error("Unsupported cyclic recovery schema")
            ordered+=next; remaining-=next
        }
        return ordered
    }

    private fun validate(file: File): JsonObject {
        ZipFile(file).use { zip ->
            val entries=zip.entries().asSequence().toList()
            val allowed=tables().map { "$it.jsonl" }.toSet()+"manifest.json"
            require(entries.map { it.name }.toSet() == allowed && entries.size==allowed.size) { "Backup members do not match this app" }
            val manifestEntry=requireNotNull(zip.getEntry("manifest.json"))
            require(manifestEntry.size in 1..MAX_RECORD.toLong()) { "Invalid backup manifest" }
            val manifest=zip.getInputStream(manifestEntry).use { input ->
                val bytes = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                var count = 0
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    count += n
                    require(count <= MAX_RECORD) { "Invalid backup manifest" }
                    bytes.write(buffer, 0, n)
                }
                json.parseToJsonElement(bytes.toString(Charsets.UTF_8.name())).jsonObject
            }
            require(manifest.getValue("format").jsonPrimitive.int==1 && manifest.getValue("schema").jsonPrimitive.int==database.openHelper.readableDatabase.version) { "Unsupported backup schema" }
            val members=manifest.getValue("members").jsonArray
            require(members.map { it.jsonObject.getValue("table").jsonPrimitive.content }.toSet()==tables().toSet() && members.size==tables().size) { "Invalid recovery inventory" }
            var totalBytes=0L; var totalRows=0L
            for(item in members) {
                val member=item.jsonObject; val table=member.getValue("table").jsonPrimitive.content
                val entry=requireNotNull(zip.getEntry("$table.jsonl")); val digest=MessageDigest.getInstance("SHA-256")
                val columns=mutableSetOf<String>()
                database.openHelper.readableDatabase.query("PRAGMA table_info(${quote(table)})").use { cursor -> while(cursor.moveToNext()) columns+=cursor.getString(cursor.getColumnIndexOrThrow("name")) }
                var count=0L
                zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).use { reader ->
                    while(true) {
                        val line=readLine(reader) ?: break; val bytes=(line+"\n").toByteArray(Charsets.UTF_8)
                        totalBytes+=bytes.size; totalRows++; count++
                        require(totalBytes<=MAX_EXPANDED && totalRows<=MAX_ROWS) { "Backup exceeds recovery limits" }
                        digest.update(bytes)
                        val row=json.parseToJsonElement(line).jsonObject
                        require(row.keys==columns) { "Backup columns do not match this app" }
                        row.values.forEach { value -> require(value is JsonNull || value is JsonPrimitive && (value.isString || value.longOrNull!=null)) { "Invalid ledger value" } }
                    }
                }
                require(count==member.getValue("rows").jsonPrimitive.long && hex(digest.digest())==member.getValue("sha256").jsonPrimitive.content) { "Backup checksum or count mismatch" }
            }
            return manifest
        }
    }

    private fun requireEmptyLedger() {
        val sql=database.openHelper.readableDatabase
        for(table in tables().filter { it !in setOf("tractors","outbox","sync_checkpoints") })
            sql.query("SELECT COUNT(*) FROM ${quote(table)}").use { it.moveToFirst(); require(it.getLong(0)==0L) { "Restore requires an empty ledger" } }
        sql.query("SELECT id,display_name,version,is_deleted FROM tractors").use { while(it.moveToNext()) {
            require(it.getString(0) in setOf(AppDatabase.SEED_TRACTOR_BIG_ID,AppDatabase.SEED_TRACTOR_MINI_ID) && it.getLong(2)==1L && it.getInt(3)==0 &&
                it.getString(1) in setOf("મોટો ટ્રેક્ટર (Big Tractor)","નાનો ટ્રેક્ટર (Mini Tractor)")) { "Restore requires an empty ledger" }
        }}
        sql.query("SELECT COUNT(*) FROM outbox WHERE entity_type != 'TRACTOR' OR entity_id NOT IN (?,?) OR operation_type != 'INSERT'",arrayOf(AppDatabase.SEED_TRACTOR_BIG_ID,AppDatabase.SEED_TRACTOR_MINI_ID)).use { it.moveToFirst(); require(it.getLong(0)==0L) { "Restore requires an empty ledger" } }
    }

    private fun readLine(reader: BufferedReader): String? {
        val line=StringBuilder()
        while(true) {
            val c=reader.read(); if(c<0) { require(line.isEmpty()) { "Incomplete recovery record" }; return null }
            if(c==10) return line.toString().also { require(it.toByteArray(Charsets.UTF_8).size<=MAX_RECORD) { "Recovery record too large" } }
            require(line.length<MAX_RECORD) { "Recovery record too large" }; line.append(c.toChar())
        }
    }

    private fun quote(value: String): String { require(value.matches(Regex("[A-Za-z_][A-Za-z0-9_]*"))); return "\"$value\"" }
    private fun hex(bytes: ByteArray)=bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
    private companion object { const val MAX_RECORD=1_048_576; const val MAX_ROWS=1_000_000L; const val MAX_EXPANDED=512L*1024*1024 }
}
