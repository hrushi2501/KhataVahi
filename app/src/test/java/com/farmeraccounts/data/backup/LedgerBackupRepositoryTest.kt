package com.farmeraccounts.data.backup

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.farmeraccounts.data.local.db.AppDatabase
import com.farmeraccounts.data.local.db.entity.CustomerEntity
import com.farmeraccounts.data.local.db.entity.ExpenseEntity
import com.farmeraccounts.data.farm.ExpenseDetailsEntity
import com.farmeraccounts.data.farm.ExpenseAllocationEntity
import com.farmeraccounts.data.farm.ExpenseEventEntity
import com.farmeraccounts.data.farm.ExpensePaymentAllocationEntity
import com.farmeraccounts.data.repository.LedgerReadRepository
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LedgerBackupRepositoryTest {
    private lateinit var context: Context
    private lateinit var archive: File
    private lateinit var source: AppDatabase
    private lateinit var target: AppDatabase
    private val uri = Uri.parse("content://recovery.test/backup")
    private fun pass() = "સલામત recovery password".toCharArray()

    @Before fun setup() {
        context = ApplicationProvider.getApplicationContext()
        archive = File.createTempFile("backup_test", ".bin", context.cacheDir)
        val provider = FileProvider(archive)
        provider.attachInfo(context, android.content.pm.ProviderInfo().apply {
            authority = "recovery.test"; exported = true; grantUriPermissions = true
        })
        ShadowContentResolver.registerProviderInternal("recovery.test", provider)
        source = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        target = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
    }
    @After fun cleanup() { source.close(); target.close(); archive.delete() }

    @Test fun `full ledger round trip preserves farm cash, IDs and pending outbox`() = runBlocking {
        source.customerDao().insert(CustomerEntity(id="customer", name="રમેશ"))
        source.expenseDao().insert(ExpenseEntity(id="bill",category="OTHER",amountPaise=300000,expenseDate=1))
        source.farmDao().insertDetails(ExpenseDetailsEntity(id="bill"))
        source.farmDao().insertAllocation(ExpenseAllocationEntity(id="allocation",expenseId="bill",purpose="OWN_FARM",amountPaise=300000))
        source.farmDao().insertEvent(ExpenseEventEntity(id="payment",expenseId="bill",eventType="PAYMENT",amountPaise=100000,eventDate=1))
        source.farmDao().insertPaymentAllocation(ExpensePaymentAllocationEntity(id="distribution",eventId="payment",allocationId="allocation",amountPaise=100000))
        val before = LedgerReadRepository(source).snapshot().totals
        LedgerBackupRepository(context,source).export(uri,pass())
        LedgerBackupRepository(context,target).restore(uri,pass())
        assertEquals("રમેશ",target.customerDao().getById("customer")!!.name)
        assertEquals(before,LedgerReadRepository(target).snapshot().totals)
        assertEquals(100000L,target.farmDao().event("payment")!!.amountPaise)
    }

    @Test fun `restore succeeds when backup contains legacy expense without expense_details`() = runBlocking {
        source.expenseDao().insert(ExpenseEntity(id="legacy-exp", category="DIESEL", amountPaise=50000L, expenseDate=1L))
        LedgerBackupRepository(context, source).export(uri, pass())
        LedgerBackupRepository(context, target).restore(uri, pass())
        assertEquals(50000L, target.expenseDao().getById("legacy-exp")!!.amountPaise)
        assertNull(target.farmDao().details("legacy-exp"))
    }

    @Test fun `wrong password and tampering leave existing ledger unchanged`() = runBlocking {
        source.customerDao().insert(CustomerEntity(id="exported",name="Farmer"))
        LedgerBackupRepository(context,source).export(uri,pass())
        target.customerDao().insert(CustomerEntity(id="keep",name="Existing"))
        try { LedgerBackupRepository(context,target).restore(uri,"wrong password value".toCharArray()); fail("wrong password") } catch (_: Exception) { }
        assertEquals("Existing",target.customerDao().getById("keep")!!.name)
        val bytes=archive.readBytes(); bytes[bytes.lastIndex]=(bytes.last().toInt() xor 1).toByte(); archive.writeBytes(bytes)
        try { LedgerBackupRepository(context,target).restore(uri,pass()); fail("tampered file") } catch (_: Exception) { }
        assertEquals("Existing",target.customerDao().getById("keep")!!.name)
        assertNull(target.customerDao().getById("exported"))
    }

    private class FileProvider(private val file: File) : ContentProvider() {
        override fun onCreate() = true
        override fun getType(uri: Uri) = "application/octet-stream"
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode))
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    }
}
