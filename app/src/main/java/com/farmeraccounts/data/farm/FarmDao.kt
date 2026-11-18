package com.farmeraccounts.data.farm

import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Dao
interface FarmDao {
    @Insert(onConflict = OnConflictStrategy.ABORT) suspend fun insertField(row: FarmFieldEntity)
    @Insert(onConflict = OnConflictStrategy.ABORT) suspend fun insertSeason(row: CropSeasonEntity)
    @Insert(onConflict = OnConflictStrategy.ABORT) suspend fun insertDetails(row: ExpenseDetailsEntity)
    @Insert(onConflict = OnConflictStrategy.ABORT) suspend fun insertAllocation(row: ExpenseAllocationEntity)
    @Insert(onConflict = OnConflictStrategy.ABORT) suspend fun insertEvent(row: ExpenseEventEntity)
    @Insert(onConflict = OnConflictStrategy.ABORT) suspend fun insertPaymentAllocation(row: ExpensePaymentAllocationEntity)
    @Update suspend fun updateAllocation(row: ExpenseAllocationEntity)
    @Query("SELECT * FROM farm_fields WHERE id=:id") suspend fun field(id: String): FarmFieldEntity?
    @Query("SELECT * FROM crop_seasons WHERE id=:id") suspend fun season(id: String): CropSeasonEntity?
    @Query("SELECT * FROM farm_fields WHERE is_deleted=0 AND archived=0 ORDER BY name,id") fun observeFields(): Flow<List<FarmFieldEntity>>
    @Query("SELECT * FROM crop_seasons WHERE is_deleted=0 AND archived=0 ORDER BY start_date DESC,id") fun observeSeasons(): Flow<List<CropSeasonEntity>>
    @Query("SELECT * FROM expense_details WHERE id=:id") suspend fun details(id: String): ExpenseDetailsEntity?
    @Query("SELECT * FROM expense_allocations WHERE expense_id=:id ORDER BY id") suspend fun allocations(id: String): List<ExpenseAllocationEntity>
    @Query("SELECT * FROM expense_events WHERE expense_id=:id ORDER BY event_date,created_at,id") suspend fun events(id: String): List<ExpenseEventEntity>
    @Query("SELECT * FROM expense_events WHERE id=:id") suspend fun event(id: String): ExpenseEventEntity?
    @Query("SELECT expense_id FROM expense_allocations WHERE id=:id") suspend fun allocationExpenseId(id: String): String?
    @Query("SELECT expense_id FROM expense_events WHERE id=:id") suspend fun eventExpenseId(id: String): String?
    @Query("SELECT e.expense_id FROM expense_payment_allocations a JOIN expense_events e ON e.id=a.event_id WHERE a.id=:id") suspend fun paymentAllocationExpenseId(id: String): String?
    @Query("SELECT a.* FROM expense_payment_allocations a INNER JOIN expense_events e ON e.id=a.event_id WHERE e.expense_id=:id ORDER BY a.id") suspend fun paymentAllocations(id: String): List<ExpensePaymentAllocationEntity>
    @Query("SELECT * FROM expense_payment_allocations WHERE event_id=:id ORDER BY id") suspend fun eventAllocations(id: String): List<ExpensePaymentAllocationEntity>
    @Query("SELECT * FROM expense_payment_allocations ORDER BY id") fun observePaymentAllocations(): Flow<List<ExpensePaymentAllocationEntity>>
    @Query("SELECT id FROM expenses WHERE is_deleted=0 ORDER BY expense_date DESC,created_at DESC,id DESC") suspend fun activeExpenseIds(): List<String>
    @Query("SELECT * FROM expense_details ORDER BY id") fun observeDetails(): Flow<List<ExpenseDetailsEntity>>
    @Query("SELECT * FROM expense_events ORDER BY id") fun observeEvents(): Flow<List<ExpenseEventEntity>>
    @Query("SELECT * FROM expense_allocations ORDER BY id") fun observeAllocations(): Flow<List<ExpenseAllocationEntity>>
    @Query("""SELECT COALESCE(SUM(ev.amount_paise),0) FROM expense_events ev
        JOIN expenses e ON e.id=ev.expense_id
        WHERE e.is_deleted=0 AND ev.is_deleted=0 AND ev.event_type=:type""")
    suspend fun eventTotal(type: String): Long
    @Query("""SELECT COALESCE(SUM(e.amount_paise),0) FROM expenses e
        LEFT JOIN expense_details d ON d.id=e.id WHERE e.is_deleted=0 AND d.id IS NULL""")
    suspend fun legacyPaidTotal(): Long
    @Query("SELECT * FROM farm_fields ORDER BY id") suspend fun allFields(): List<FarmFieldEntity>
    @Query("SELECT * FROM crop_seasons ORDER BY id") suspend fun allSeasons(): List<CropSeasonEntity>
    @Query("SELECT * FROM expense_details ORDER BY id") suspend fun allDetails(): List<ExpenseDetailsEntity>
    @Query("SELECT * FROM expense_allocations ORDER BY id") suspend fun allAllocations(): List<ExpenseAllocationEntity>
    @Query("SELECT * FROM expense_events ORDER BY id") suspend fun allEvents(): List<ExpenseEventEntity>
    @Query("SELECT * FROM expense_payment_allocations ORDER BY id") suspend fun allPaymentAllocations(): List<ExpensePaymentAllocationEntity>
    @Upsert suspend fun upsertField(row: FarmFieldEntity)
    @Upsert suspend fun upsertSeason(row: CropSeasonEntity)
    @Upsert suspend fun upsertDetails(row: ExpenseDetailsEntity)
    @Upsert suspend fun upsertAllocation(row: ExpenseAllocationEntity)
    @Upsert suspend fun upsertEvent(row: ExpenseEventEntity)
    @Upsert suspend fun upsertPaymentAllocation(row: ExpensePaymentAllocationEntity)
}
