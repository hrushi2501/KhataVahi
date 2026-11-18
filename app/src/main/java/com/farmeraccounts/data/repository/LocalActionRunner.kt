package com.farmeraccounts.data.repository

import androidx.room.withTransaction
import com.farmeraccounts.data.local.db.AppDatabase
import com.farmeraccounts.data.local.db.entity.ActionReceiptEntity
import com.farmeraccounts.domain.model.MutationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.security.MessageDigest

/**
 * Atomically couples an intended local command with its result. Commands include their operation
 * kind and generated record IDs, persisted in the draft before calling this boundary. Do not include
 * regenerated timestamps or generate a new action ID when retrying an uncertain local save.
 * Repository transactions invoked by [execute] are nested in this same Room transaction.
 */
class LocalActionRunner(private val database: AppDatabase) {
    suspend fun execute(
        context: MutationContext,
        command: JsonElement,
        write: suspend () -> JsonElement
    ): JsonElement = withContext(Dispatchers.IO) {
        val bytes = canonical(command).toString().toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_COMMAND_BYTES) { "Action command is too large" }
        val fingerprint = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
        database.withTransaction {
            val receipt = database.actionReceiptDao().get(context.actionId)
            if (receipt != null) {
                require(receipt.fingerprint == fingerprint) { "Action identity already belongs to a different command" }
                return@withTransaction Json.parseToJsonElement(receipt.resultJson)
            }
            val result = write()
            val resultJson = result.toString()
            require(resultJson.toByteArray(Charsets.UTF_8).size <= MAX_COMMAND_BYTES) { "Action result is too large" }
            database.actionReceiptDao().insert(ActionReceiptEntity(context.actionId, fingerprint, resultJson, System.currentTimeMillis()))
            result
        }
    }

    /** A durable completion lookup; it never starts a new mutation. */
    suspend fun result(context: MutationContext): JsonElement? = withContext(Dispatchers.IO) {
        database.actionReceiptDao().get(context.actionId)?.let { Json.parseToJsonElement(it.resultJson) }
    }

    private fun canonical(value: JsonElement): JsonElement = when (value) {
        is JsonObject -> JsonObject(value.toSortedMap().mapValues { canonical(it.value) })
        is JsonArray -> JsonArray(value.map(::canonical))
        else -> value
    }

    private companion object { const val MAX_COMMAND_BYTES = 1_048_576 }
}
