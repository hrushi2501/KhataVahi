package com.farmeraccounts.data.local.db

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class RoomMigration6To7Test {
    private fun v6(name: String, inconsistent: Boolean): Context {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.deleteDatabase(name)
        val schema = listOf(File("../schemas/com.farmeraccounts.data.local.db.AppDatabase/6.json"), File("schemas/com.farmeraccounts.data.local.db.AppDatabase/6.json"))
            .first { it.exists() }.readText().let { Json.parseToJsonElement(it).jsonObject.getValue("database").jsonObject }
        val helper = FrameworkSQLiteOpenHelperFactory().create(SupportSQLiteOpenHelper.Configuration.builder(context).name(name)
            .callback(object : SupportSQLiteOpenHelper.Callback(6) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    for (item in schema.getValue("entities").jsonArray) {
                        val entity = item.jsonObject
                        val table = entity.getValue("tableName").jsonPrimitive.content
                        db.execSQL(entity.getValue("createSql").jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                        entity.getValue("indices").jsonArray.forEach { db.execSQL(it.jsonObject.getValue("createSql").jsonPrimitive.content.replace("\${TABLE_NAME}", table)) }
                    }
                    db.execSQL("INSERT INTO customers VALUES ('c','Farmer',NULL,NULL,NULL,NULL,1,1,1,0)")
                    db.execSQL("INSERT INTO tractors VALUES ('t','Tractor',NULL,'BIG',1,1,1,0)")
                    db.execSQL("INSERT INTO work_entries VALUES ('w','c','t','PLOWING',1,1000,'ACRE',0,${if (inconsistent) 1 else 0},NULL,1,1,1,0)")
                    db.execSQL("INSERT INTO outbox(entity_type,entity_id,operation_type,created_at,retry_count,sync_status) VALUES('WORK_ENTRY','w','INSERT',1,0,'PENDING')")
                }
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            }).build())
        helper.writableDatabase; helper.close(); return context
    }

    @Test fun `upgrade preserves legacy zero and enforces exact arithmetic for inserts and updates`() {
        val name = "work_contract_6_7.db"; val context = v6(name, false)
        val database = Room.databaseBuilder(context, AppDatabase::class.java, name).addMigrations(AppDatabase.MIGRATION_6_7).allowMainThreadQueries().build()
        try {
            val sql = database.openHelper.writableDatabase
            sql.execSQL("UPDATE work_entries SET notes = 'correction' WHERE id = 'w'")
            sql.execSQL("INSERT INTO work_entries VALUES ('round','c','t','PLOWING',1,1500,'ACRE',1,2,NULL,1,1,1,0)")
            // Product exceeds Long but rounded result fits; decomposed arithmetic must remain exact.
            sql.execSQL("INSERT INTO work_entries VALUES ('large','c','t','PLOWING',1,1000,'ACRE',9223372036854775807,9223372036854775807,NULL,1,1,1,0)")
            for (statement in listOf(
                "UPDATE work_entries SET total_paise = 1 WHERE id = 'round'",
                "INSERT INTO work_entries VALUES ('bad','c','t','PLOWING',1,1500,'ACRE',1,1,NULL,1,1,1,0)",
                "INSERT INTO work_entries VALUES ('overflow','c','t','PLOWING',1,1001,'ACRE',9223372036854775807,9223372036854775807,NULL,1,1,1,0)"
            )) {
                try { sql.execSQL(statement); fail("Invalid financial calculation accepted") } catch (_: android.database.sqlite.SQLiteConstraintException) { }
            }
            sql.query("SELECT COUNT(*) FROM outbox WHERE entity_id='w'").use { assertTrue(it.moveToFirst()); assertEquals(1,it.getInt(0)) }
        } finally { database.close(); context.deleteDatabase(name) }
    }

    @Test fun `invalid old work aborts migration without changing stored data`() {
        val name = "invalid_work_6_7.db"; val context = v6(name, true)
        val database = Room.databaseBuilder(context, AppDatabase::class.java, name).addMigrations(AppDatabase.MIGRATION_6_7).allowMainThreadQueries().build()
        try {
            try { database.openHelper.writableDatabase; fail("Inconsistent ledger upgraded") } catch (e: IllegalStateException) {
                assertTrue(e.message.orEmpty().contains("requires review"))
            }
        } finally { database.close() }
        val raw = android.database.sqlite.SQLiteDatabase.openDatabase(context.getDatabasePath(name).path,null,android.database.sqlite.SQLiteDatabase.OPEN_READONLY)
        try {
            assertEquals(6,raw.version)
            raw.rawQuery("SELECT total_paise FROM work_entries WHERE id='w'",null).use { assertTrue(it.moveToFirst()); assertEquals(1L,it.getLong(0)) }
        } finally { raw.close(); context.deleteDatabase(name) }
    }
}
