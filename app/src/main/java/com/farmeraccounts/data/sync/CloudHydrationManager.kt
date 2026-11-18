package com.farmeraccounts.data.sync

import android.content.Context
import com.farmeraccounts.data.local.db.AppDatabase
import io.github.jan.supabase.SupabaseClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Result of one bounded immutable pull; conflicts remain durably buffered for review. */
data class HydrationResult(
    val downloadedCount: Int,
    val appliedCount: Int,
    val skippedConflictCount: Int,
    val nextCursor: Long,
    val hasMore: Boolean,
    val unresolvedConflictIds: List<String> = emptyList()
)

/** Stable public facade for versioned, owner-scoped hydration. */
class CloudHydrationManager(
    private val database: AppDatabase,
    private val supabaseClient: SupabaseClient,
    context: Context,
    private val cursorPreferences: SyncCursorPreferences = SyncCursorPreferences(context.applicationContext)
) {
    private val versioned = VersionedHydrationManager(database, supabaseClient, context.applicationContext)

    suspend fun hydrateFromCloud(ownerId: String): HydrationResult = withContext(Dispatchers.IO) {
        require(ownerId.isNotBlank()) { "Authenticated owner is required for hydration" }
        versioned.hydrate(ownerId)
    }
}
