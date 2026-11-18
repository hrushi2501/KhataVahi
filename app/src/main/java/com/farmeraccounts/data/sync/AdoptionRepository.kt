package com.farmeraccounts.data.sync

import android.content.Context
import androidx.room.withTransaction
import com.farmeraccounts.data.local.db.AppDatabase
import com.farmeraccounts.data.local.db.LedgerMaintenance
import com.farmeraccounts.data.local.db.entity.SyncCheckpointEntity
import com.farmeraccounts.domain.repository.AuthRepository
import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.postgrest.postgrest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.security.MessageDigest

/** Adoption must be reviewed against an unchanged ledger and server feed watermark. */
class AdoptionRepository(private val context: Context, private val database: AppDatabase, private val client: SupabaseClient?, private val auth: AuthRepository,
    private val cloudOverride: (suspend (String,Map<String,List<String>>) -> CloudPreview)? = null) {
    data class CloudPreview(val watermark: Long, val hasRecords: Boolean, val collisions: Int)
    data class Preview(
        val ownerId: String, val localRecords: Int, val cloudHasRecords: Boolean,
        val requiresApproval: Boolean, val localFingerprint: String, val cloudWatermark: Long,
        val collisionCount: Int
    )
    private data class LocalSnapshot(val records: Int, val fingerprint: String, val ids: Map<String,List<String>>)
    private val tables = listOf("customers", "tractors", "work_entries", "payments", "expenses", "farm_fields", "crop_seasons", "expense_details", "expense_allocations", "expense_events", "expense_payment_allocations", "audit_logs", "deleted_logs", "outbox", "upload_attempts", "sync_versions", "immutable_operations")
    private val cloudTables = listOf("customers", "tractors", "work_entries", "payments", "expenses", "farm_fields", "crop_seasons", "expense_details", "expense_allocations", "expense_events", "expense_payment_allocations")

    private suspend fun watermark(): Long {
        val params = buildJsonObject { put("p_after",0); put("p_limit",1) }
        val response = Json.parseToJsonElement(requireNotNull(client).postgrest.rpc("read_ledger_changes_v2",params).data).jsonObject
        require(response.getValue("generation").jsonPrimitive.content == "ledger-v2-20261116") { "Unsupported cloud feed" }
        return response.getValue("watermark").jsonPrimitive.long
    }

    private fun snapshot(): LocalSnapshot {
        val db = database.openHelper.readableDatabase
        val digest = MessageDigest.getInstance("SHA-256")
        val ids = mutableMapOf<String,List<String>>()
        var recordCount = 0
        fun feed(value: String) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            digest.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.size).array()); digest.update(bytes)
        }
        for (table in tables) {
            feed(table)
            val tableIds = mutableListOf<String>()
            db.query("SELECT * FROM \"$table\" ORDER BY rowid").use { cursor ->
                val idColumn = cursor.getColumnIndex("id")
                while(cursor.moveToNext()) {
                    for (i in 0 until cursor.columnCount) {
                        feed(cursor.columnNames[i]); feed(cursor.getType(i).toString())
                        when(cursor.getType(i)) {
                            android.database.Cursor.FIELD_TYPE_NULL -> feed("")
                            android.database.Cursor.FIELD_TYPE_INTEGER -> feed(cursor.getLong(i).toString())
                            android.database.Cursor.FIELD_TYPE_STRING -> feed(cursor.getString(i))
                            else -> error("Unsupported local ledger value")
                        }
                    }
                    val id = if (idColumn >= 0) cursor.getString(idColumn) else null
                    val seed = table == "tractors" && id in setOf(AppDatabase.SEED_TRACTOR_BIG_ID,AppDatabase.SEED_TRACTOR_MINI_ID) && cursor.getLong(cursor.getColumnIndexOrThrow("version")) == 1L && cursor.getInt(cursor.getColumnIndexOrThrow("is_deleted")) == 0 &&
                        ((id == AppDatabase.SEED_TRACTOR_BIG_ID && cursor.getString(cursor.getColumnIndexOrThrow("display_name")) == "મોટો ટ્રેક્ટર (Big Tractor)" && cursor.getString(cursor.getColumnIndexOrThrow("model")) == "Mahindra Sarpanch" && cursor.getString(cursor.getColumnIndexOrThrow("type")) == "BIG") ||
                         (id == AppDatabase.SEED_TRACTOR_MINI_ID && cursor.getString(cursor.getColumnIndexOrThrow("display_name")) == "નાનો ટ્રેક્ટર (Mini Tractor)" && cursor.isNull(cursor.getColumnIndexOrThrow("model")) && cursor.getString(cursor.getColumnIndexOrThrow("type")) == "MINI"))
                    if(table in cloudTables && !seed) {
                        recordCount = Math.addExact(recordCount,1)
                        if(id != null) tableIds += id
                    }
                }
            }
            if(table in cloudTables) ids[table] = tableIds
        }
        return LocalSnapshot(recordCount,digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) },ids)
    }

    suspend fun preview(ownerId: String): Preview = withContext(Dispatchers.IO) {
        check(auth.isCloudAuthorized(ownerId)) { "Sign in before reviewing cloud adoption" }
        val bound = SyncRunPreferences(context,database).boundOwner()
        require(bound == null || bound == ownerId) { "Sign in with this ledger's owner" }
        val local = database.withTransaction { snapshot() }
        val remote = cloudOverride?.invoke(ownerId,local.ids) ?: fetchCloud(ownerId,local.ids)
        require(database.withTransaction { snapshot().fingerprint } == local.fingerprint) { "Ledger changed. Review adoption again" }
        check(auth.isCloudAuthorized(ownerId)) { "Sign in before reviewing cloud adoption" }
        val approval = database.syncCheckpointDao().get("__adoption_$ownerId")
        val reviewed = approval?.state == "APPROVED:${local.fingerprint}" && approval.highWatermark == remote.watermark
        Preview(ownerId,local.records,remote.hasRecords,bound == null && local.records > 0 && !reviewed,local.fingerprint,remote.watermark,remote.collisions)
    }

    private suspend fun fetchCloud(ownerId: String, ids: Map<String,List<String>>): CloudPreview {
        val start = watermark()
        var cloud = false
        var collisions = 0
        for(table in cloudTables) {
            if (!cloud) {
                val remote = requireNotNull(client).postgrest[table].select { filter { eq("owner_id",ownerId) }; limit(if (table == "tractors") 3 else 1) }.decodeList<JsonObject>()
                cloud = if (table != "tractors") remote.isNotEmpty() else remote.any { row ->
                    val id = row["id"]?.jsonPrimitive?.content
                    val name = row["display_name"]?.jsonPrimitive?.content
                    val model = row["model"]?.jsonPrimitive?.contentOrNull
                    val type = row["type"]?.jsonPrimitive?.content
                    val version = row["version"]?.jsonPrimitive?.longOrNull
                    val deleted = row["is_deleted"]?.jsonPrimitive?.booleanOrNull
                    !((id == AppDatabase.SEED_TRACTOR_BIG_ID && name == "મોટો ટ્રેક્ટર (Big Tractor)" && model == "Mahindra Sarpanch" && type == "BIG" ||
                       id == AppDatabase.SEED_TRACTOR_MINI_ID && name == "નાનો ટ્રેક્ટર (Mini Tractor)" && model == null && type == "MINI") && version == 1L && deleted == false)
                }
            }
            for (chunk in ids[table].orEmpty().chunked(100)) {
                collisions += requireNotNull(client).postgrest[table].select { filter { eq("owner_id",ownerId); isIn("id",chunk) } }.decodeList<JsonObject>().size
            }
        }
        val end = watermark()
        require(start == end) { "Cloud ledger changed. Review adoption again" }
        return CloudPreview(end,cloud,collisions)
    }

    suspend fun approve(preview: Preview) = LedgerMaintenance.mutex.withLock {
        val current = preview(preview.ownerId)
        require(current.localFingerprint == preview.localFingerprint && current.cloudWatermark == preview.cloudWatermark && current.collisionCount == preview.collisionCount && current.cloudHasRecords == preview.cloudHasRecords) { "Ledger changed. Review adoption again" }
        database.withTransaction {
            require(snapshot().fingerprint == preview.localFingerprint) { "Ledger changed. Review adoption again" }
            database.syncCheckpointDao().set(SyncCheckpointEntity("__adoption_${preview.ownerId}",0,"APPROVED:${preview.localFingerprint}",preview.cloudWatermark,0))
        }
    }

    /** Called inside the sync mutex immediately after preview. Binding and local check are atomic. */
    internal suspend fun bindReviewed(preview: Preview): Boolean = database.withTransaction {
        val existing = database.syncCheckpointDao().get("__ledger_owner__")?.state
        if (existing != null) return@withTransaction existing == preview.ownerId
        require(snapshot().fingerprint == preview.localFingerprint) { "Ledger changed. Review adoption again" }
        val approval = database.syncCheckpointDao().get("__adoption_${preview.ownerId}")
        require(preview.localRecords == 0 || approval?.state == "APPROVED:${preview.localFingerprint}" && approval.highWatermark == preview.cloudWatermark) { "Cloud adoption requires review" }
        database.syncCheckpointDao().set(SyncCheckpointEntity("__ledger_owner__",0,preview.ownerId,0,0))
        database.syncCheckpointDao().set(SyncCheckpointEntity("__initial_hydration_${preview.ownerId}",0,"IN_PROGRESS",0,0))
        true
    }
}
