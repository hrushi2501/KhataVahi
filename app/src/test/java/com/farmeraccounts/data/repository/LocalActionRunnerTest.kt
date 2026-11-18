package com.farmeraccounts.data.repository

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.farmeraccounts.data.local.db.AppDatabase
import com.farmeraccounts.data.local.db.entity.CustomerEntity
import com.farmeraccounts.domain.model.MutationContext
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LocalActionRunnerTest {
    @Test fun replayReturnsTheOriginalResultAndDifferentCommandsCannotReuseTheIdentity() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val runner = LocalActionRunner(db)
            val context = MutationContext(UUID.randomUUID().toString())
            var writes = 0
            val first = runner.execute(context, Json.parseToJsonElement("{\"kind\":\"customer\",\"name\":\"A\"}")) {
                writes++
                db.customerDao().insert(CustomerEntity("c", "A"))
                JsonPrimitive("c")
            }
            val replay = runner.execute(context, Json.parseToJsonElement("{\"name\":\"A\",\"kind\":\"customer\"}")) {
                writes++; JsonPrimitive("wrong")
            }
            assertEquals(first, replay)
            assertEquals(first, runner.result(context))
            assertEquals(1, writes)
            try {
                runner.execute(context, JsonPrimitive("changed")) { JsonPrimitive("wrong") }
                fail("Changed command must not reuse an identity")
            } catch (_: IllegalArgumentException) { }
            assertEquals(1, db.customerDao().getActiveCount())
        } finally { db.close() }
    }

    @Test fun failureRollsBackBothBusinessWriteAndActionReceipt() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val context = MutationContext(UUID.randomUUID().toString())
            val runner = LocalActionRunner(db)
            try {
                runner.execute(context, JsonPrimitive("command")) {
                    db.customerDao().insert(CustomerEntity("c", "A"))
                    throw IllegalStateException("Injected failure")
                }
                fail("Expected failure")
            } catch (_: IllegalStateException) { }
            assertNull(runner.result(context))
            assertEquals(0, db.customerDao().getActiveCount())
        } finally { db.close() }
    }
}
