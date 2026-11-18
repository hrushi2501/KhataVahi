package com.farmeraccounts.data.local.db.dao

import androidx.room.Dao
import androidx.room.Query
import com.farmeraccounts.data.local.db.entity.PaymentEntity
import com.farmeraccounts.data.local.db.entity.WorkEntryEntity

data class CustomerAggregate(val customerId: String, val workPaise: Long, val paidPaise: Long)

@Dao
interface LedgerReadDao {
    // Aggregate each one-to-many relation before joining. Joining raw rows multiplies money.
    @Query("""SELECT c.id AS customerId, COALESCE(w.total,0) AS workPaise, COALESCE(p.total,0) AS paidPaise
        FROM customers c
        LEFT JOIN (SELECT customer_id, SUM(total_paise) AS total FROM work_entries WHERE is_deleted = 0 GROUP BY customer_id) w ON w.customer_id = c.id
        LEFT JOIN (SELECT customer_id, SUM(amount_paise) AS total FROM payments WHERE is_deleted = 0 GROUP BY customer_id) p ON p.customer_id = c.id
        WHERE c.is_deleted = 0 ORDER BY c.name, c.id""")
    suspend fun customerAggregates(): List<CustomerAggregate>

    @Query("SELECT * FROM work_entries WHERE is_deleted = 0 ORDER BY date DESC, created_at DESC, id DESC LIMIT 6")
    suspend fun recentWork(): List<WorkEntryEntity>
    @Query("SELECT * FROM payments WHERE is_deleted = 0 ORDER BY payment_date DESC, created_at DESC, id DESC LIMIT 6")
    suspend fun recentPayments(): List<PaymentEntity>
}
