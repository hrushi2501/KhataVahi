package com.farmeraccounts.data.sync

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.farmeraccounts.data.local.db.AppDatabase
import com.farmeraccounts.data.local.db.entity.CustomerEntity
import com.farmeraccounts.domain.repository.AuthRepository
import com.farmeraccounts.domain.repository.AuthState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
class AdoptionRepositoryTest {
    private class Auth : AuthRepository {
        override val authState: StateFlow<AuthState> = MutableStateFlow(AuthState.Authenticated("owner","owner@example.test"))
        override suspend fun getOwnerId() = "owner"
        override suspend fun signIn(email:String,password:String) = Result.success("owner")
        override suspend fun signUpOwner(email:String,password:String) = Result.failure<String>(UnsupportedOperationException())
        override suspend fun signOut() = Result.success(Unit)
        override suspend fun refreshSession() = Result.success(Unit)
    }
    @Test fun `approval becomes stale after same count local edit and cloud watermark change`() = runBlocking {
        val context=ApplicationProvider.getApplicationContext<android.content.Context>()
        val db=Room.inMemoryDatabaseBuilder(context,AppDatabase::class.java).build()
        try {
            db.customerDao().insert(CustomerEntity(id="c",name="Original"))
            var watermark=1L
            val repo=AdoptionRepository(context,db,null,Auth()) { _, _ -> AdoptionRepository.CloudPreview(watermark,true,0) }
            val first=repo.preview("owner")
            assertTrue(first.requiresApproval)
            repo.approve(first)
            assertFalse(repo.preview("owner").requiresApproval)
            db.customerDao().update(db.customerDao().getById("c")!!.copy(name="Edited"))
            assertTrue(repo.preview("owner").requiresApproval)
            try { repo.bindReviewed(first); fail("Stale local preview must not bind") } catch (_: IllegalArgumentException) { }
            val updated=repo.preview("owner")
            repo.approve(updated)
            watermark++
            assertTrue(repo.preview("owner").requiresApproval)
            try { repo.approve(updated); fail("Stale cloud preview must not bind") } catch (_: IllegalArgumentException) { }
            val current=repo.preview("owner"); repo.approve(current)
            assertTrue(repo.bindReviewed(repo.preview("owner")))
            assertEquals("owner",db.syncCheckpointDao().get("__ledger_owner__")?.state)
            assertEquals("IN_PROGRESS",db.syncCheckpointDao().get("__initial_hydration_owner")?.state)
        } finally { db.close() }
    }
}
