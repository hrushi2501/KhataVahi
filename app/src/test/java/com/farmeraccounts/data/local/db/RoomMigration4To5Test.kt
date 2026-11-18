package com.farmeraccounts.data.local.db

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class RoomMigration4To5Test {
    @Test fun `v4 upgrade preserves money pending requests and relationships`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "upgrade_4_5.db"
        context.deleteDatabase(name)
        val schema = listOf(File("../schemas/com.farmeraccounts.data.local.db.AppDatabase/4.json"), File("schemas/com.farmeraccounts.data.local.db.AppDatabase/4.json"))
            .first { it.exists() }.readText().let { Json.parseToJsonElement(it).jsonObject.getValue("database").jsonObject }
        val helper = FrameworkSQLiteOpenHelperFactory().create(SupportSQLiteOpenHelper.Configuration.builder(context).name(name)
            .callback(object : SupportSQLiteOpenHelper.Callback(4) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    schema.getValue("entities").jsonArray.forEach { item ->
                        val entity = item.jsonObject
                        val table = entity.getValue("tableName").jsonPrimitive.content
                        db.execSQL(entity.getValue("createSql").jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                        entity.getValue("indices").jsonArray.forEach { db.execSQL(it.jsonObject.getValue("createSql").jsonPrimitive.content.replace("\${TABLE_NAME}", table)) }
                    }
                    db.execSQL("INSERT INTO customers VALUES ('c','Farmer',NULL,NULL,NULL,NULL,1,1,1,0)")
                    db.execSQL("INSERT INTO tractors VALUES ('t','Tractor',NULL,'BIG',1,1,1,0)")
                    db.execSQL("INSERT INTO work_entries VALUES ('w','c','t','PLOWING',1,1000,'ACRE',0,0,NULL,1,1,1,0)")
                    db.execSQL("INSERT INTO payments VALUES ('p','c','w',123,1,'CASH',NULL,1,1,1,0)")
                    db.execSQL("INSERT INTO outbox(entity_type,entity_id,operation_type,created_at,retry_count,sync_status) VALUES('PAYMENT','p','INSERT',1,0,'PENDING')")
                    db.execSQL("INSERT INTO upload_attempts VALUES('request','PAYMENT','p','frozen',NULL,1,'[1]')")
                }
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            }).build())
        helper.writableDatabase
        helper.close()
        val database = Room.databaseBuilder(context, AppDatabase::class.java, name).addMigrations(AppDatabase.MIGRATION_4_5, AppDatabase.MIGRATION_5_6, AppDatabase.MIGRATION_6_7).allowMainThreadQueries().build()
        try {
            assertEquals(123L, database.paymentDao().getById("p")!!.amountPaise)
            assertEquals(0L, database.workEntryDao().getById("w")!!.totalPaise)
            assertEquals("frozen", database.uploadAttemptDao().getAll().single().payloadJson)
            assertEquals(1, database.outboxDao().getPendingCount())
            val sql = database.openHelper.writableDatabase
            sql.execSQL("INSERT INTO customers VALUES ('other','Other',NULL,NULL,NULL,NULL,1,1,1,0)")
            try {
                sql.execSQL("INSERT INTO payments VALUES ('bad','other','w',123,1,'CASH',NULL,1,1,1,0)")
                fail("Cross-customer payment must fail")
            } catch (_: android.database.sqlite.SQLiteConstraintException) { }
            try {
                sql.execSQL("UPDATE payments SET amount_paise = 0 WHERE id = 'p'")
                fail("Invalid amount must fail")
            } catch (_: android.database.sqlite.SQLiteConstraintException) { }
            assertEquals(123L, database.paymentDao().getById("p")!!.amountPaise)
            sql.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
        } finally {
            database.close(); context.deleteDatabase(name)
        }
    }
}
