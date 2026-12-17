package com.farmeraccounts.data.sync

import android.content.Context
import android.net.ConnectivityManager
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import com.farmeraccounts.FarmerAccountsApp
import com.farmeraccounts.core.di.AppContainer
import com.farmeraccounts.core.network.OwnerAuthPreferences
import com.farmeraccounts.data.local.db.AppDatabase
import com.farmeraccounts.data.local.db.LedgerMaintenance
import com.farmeraccounts.domain.repository.AuthRepository
import com.farmeraccounts.domain.repository.AuthState
import io.github.jan.supabase.auth.Auth
import io.github.jan.supabase.auth.MemoryCodeVerifierCache
import io.github.jan.supabase.auth.MemorySessionManager
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.auth.user.UserInfo
import io.github.jan.supabase.auth.user.UserSession
import io.github.jan.supabase.createSupabaseClient
import io.github.jan.supabase.postgrest.Postgrest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SyncWorkerAndGatewayTest {

    private lateinit var app: FarmerAccountsApp
    private lateinit var originalContainer: AppContainer
    private lateinit var db: AppDatabase

    @Before
    fun setup() {
        app = ApplicationProvider.getApplicationContext()
        originalContainer = app.container
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun teardown() {
        setAppContainer(app, originalContainer)
        runCatching { WorkManager.getInstance(app).cancelAllWork() }
        runBlocking {
            clearPreferenceStore("com.farmeraccounts.data.sync.SyncRunPreferencesKt", "getSyncScheduleStore", app)
            clearPreferenceStore("com.farmeraccounts.core.network.OwnerAuthPreferencesKt", "getOwnerAuthStore", app)
        }
        db.close()
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun clearPreferenceStore(ktClassName: String, getterName: String, context: Context) {
        val clazz = Class.forName(ktClassName)
        val method = clazz.getDeclaredMethod(getterName, Context::class.java).apply { isAccessible = true }
        val store = method.invoke(null, context.applicationContext) as DataStore<Preferences>
        store.edit { it.clear() }
    }

    @Test
    fun `performSync waitForLock waits for mutex release while waitForLock false fails immediately`() = runBlocking {
        val fakeAuth = FakeAuthorizedRepo("owner-1")
        val syncManager = SyncManager(
            context = app,
            database = db,
            authRepository = fakeAuth,
            outboxSyncProcessor = null,
            cloudHydrationManager = null,
            supabaseClient = null,
            isNetworkAvailable = { true }
        )

        LedgerMaintenance.mutex.lock()
        try {
            val fastFail = syncManager.performSync(forcePull = false, waitForLock = false)
            assertFalse(fastFail.isSuccess)
            assertTrue(fastFail.shouldRetry)
            assertEquals("Sync already in progress", fastFail.summary)

            val waitingJob = async(Dispatchers.Default) {
                syncManager.performSync(forcePull = true, waitForLock = true)
            }
            delay(100L)
            assertFalse("waitForLock=true must stay suspended until mutex is released", waitingJob.isCompleted)
            LedgerMaintenance.mutex.unlock()

            val resultAfterUnlock = withTimeout(5_000L) { waitingJob.await() }
            // Reaches executeLockedSync (null client -> "Cloud sync is not configured") instead of "Sync already in progress"
            assertEquals("Cloud sync is not configured", resultAfterUnlock.summary)
        } finally {
            if (LedgerMaintenance.mutex.isLocked) {
                LedgerMaintenance.mutex.unlock()
            }
        }
    }

    @Test
    fun `SyncWorker loops across multi-page continueImmediately responses and triggerOneTimeSyncAndAwait returns terminal result`() = runBlocking {
        val ownerId = "owner-multipage"
        OwnerAuthPreferences(app).setEnabled(true)
        SyncRunPreferences(app, db).bindOwner(ownerId)

        val rpcCalls = AtomicInteger(0)
        val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val executor = Executors.newSingleThreadExecutor()
        executor.submit {
            while (!server.isClosed) {
                try {
                    val socket = server.accept()
                    socket.use { s ->
                        val reader = s.getInputStream().bufferedReader()
                        var contentLength = 0
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.startsWith("Content-Length:", ignoreCase = true)) {
                                contentLength = line.substringAfter(":").trim().toIntOrNull() ?: 0
                            }
                            if (line.isEmpty()) break
                        }
                        if (contentLength > 0) {
                            val buf = CharArray(contentLength)
                            var read = 0
                            while (read < contentLength) {
                                val count = reader.read(buf, read, contentLength - read)
                                if (count <= 0) break
                                read += count
                            }
                        }
                        val callIndex = rpcCalls.incrementAndGet()
                        val body = if (callIndex == 1) {
                            """{"generation":"ledger-v2-20261116","watermark":2,"next_cursor":1,"complete":false,"groups":[]}"""
                        } else {
                            """{"generation":"ledger-v2-20261116","watermark":2,"next_cursor":2,"complete":true,"groups":[]}"""
                        }
                        val bodyBytes = body.toByteArray(Charsets.UTF_8)
                        val response = "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: application/json\r\n" +
                            "Content-Length: ${bodyBytes.size}\r\n" +
                            "Connection: close\r\n\r\n"
                        s.getOutputStream().write(response.toByteArray(Charsets.US_ASCII))
                        s.getOutputStream().write(bodyBytes)
                        s.getOutputStream().flush()
                    }
                } catch (_: Exception) {
                    break
                }
            }
        }

        try {
            val sessionManager = MemorySessionManager()
            sessionManager.saveSession(
                UserSession(
                    accessToken = "access-token",
                    refreshToken = "refresh-token",
                    expiresIn = 3600,
                    tokenType = "bearer",
                    user = UserInfo(aud = "authenticated", id = ownerId, email = "farmer@example.com")
                )
            )
            val client = createSupabaseClient("http://127.0.0.1:${server.localPort}", "anon-key") {
                install(Auth) {
                    this.sessionManager = sessionManager
                    codeVerifierCache = MemoryCodeVerifierCache()
                }
                install(Postgrest)
            }
            client.auth.awaitInitialization()

            val fakeAuth = FakeAuthorizedRepo(ownerId)
            val processor = OutboxSyncProcessor(db, client) { it == ownerId }
            val hydration = CloudHydrationManager(db, client, app)
            val syncManager = SyncManager(
                context = app,
                database = db,
                authRepository = fakeAuth,
                outboxSyncProcessor = processor,
                cloudHydrationManager = hydration,
                supabaseClient = client,
                isNetworkAvailable = { true }
            )

            setAppContainer(
                app,
                object : AppContainer by originalContainer {
                    override val database: AppDatabase = db
                    override val authRepository: AuthRepository = fakeAuth
                    override val supabaseClient = client
                    override val outboxSyncProcessor = processor
                    override val cloudHydrationManager = hydration
                    override val syncManager: SyncManager = syncManager
                }
            )

            // Direct SyncWorker test verifies multi-page loop inside single worker execution
            val worker = TestListenableWorkerBuilder<SyncWorker>(app)
                .setInputData(androidx.work.workDataOf("refresh_cloud" to true))
                .build()
            val workerResult = worker.doWork()
            assertEquals(ListenableWorker.Result.success(), workerResult)
            assertEquals(3, rpcCalls.get()) // 2 barrier pages + 1 Stage-2 pull
            assertEquals(2L, db.syncCheckpointDao().get(ownerId)?.cursor)
            assertEquals("COMPLETE", db.syncCheckpointDao().get(ownerId)?.state)
            assertEquals("COMPLETE", db.syncCheckpointDao().get("__initial_hydration_$ownerId")?.state)

            // Now reset checkpoints & RPC counter to test end-to-end WorkManager + triggerOneTimeSyncAndAwait(refreshCloud = true)
            db.clearAllTables()
            SyncRunPreferences(app, db).bindOwner(ownerId)
            rpcCalls.set(0)
            val workerConfig = Configuration.Builder()
                .setExecutor(SynchronousExecutor())
                .setTaskExecutor(SynchronousExecutor())
                .build()
            WorkManagerTestInitHelper.initializeTestWorkManager(app, workerConfig)

            val awaited = async(Dispatchers.Default) {
                syncManager.triggerOneTimeSyncAndAwait(refreshCloud = true)
            }
            val testDriver = WorkManagerTestInitHelper.getTestDriver(app)
            val deadline = System.currentTimeMillis() + 5_000L
            while (!awaited.isCompleted && System.currentTimeMillis() < deadline) {
                val infos = WorkManager.getInstance(app)
                    .getWorkInfosForUniqueWork(SyncWorker.ONE_TIME_WORK_NAME)
                    .get()
                infos.forEach { info ->
                    if (info.state == WorkInfo.State.ENQUEUED) {
                        testDriver?.setAllConstraintsMet(info.id)
                    }
                }
                delay(20L)
            }

            val syncResult = withTimeout(5_000L) { awaited.await() }
            assertTrue(syncResult.isSuccess)
            assertTrue("Expected multi-page RPC calls >= 2, got ${rpcCalls.get()}", rpcCalls.get() >= 2)
            assertEquals(2L, db.syncCheckpointDao().get(ownerId)?.cursor)
            assertEquals("COMPLETE", db.syncCheckpointDao().get(ownerId)?.state)
        } finally {
            server.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun `triggerOneTimeSyncAndAwait returns Offline when work stays ENQUEUED without network`() = runBlocking {
        val connectivityManager = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        Shadows.shadowOf(connectivityManager).setActiveNetworkInfo(null)

        val workerConfig = Configuration.Builder()
            .setExecutor(SynchronousExecutor())
            .setTaskExecutor(SynchronousExecutor())
            .setWorkerFactory(object : WorkerFactory() {
                override fun createWorker(
                    appContext: Context,
                    workerClassName: String,
                    workerParameters: WorkerParameters
                ): ListenableWorker? = null
            })
            .build()
        WorkManagerTestInitHelper.initializeTestWorkManager(app, workerConfig)

        val syncManager = SyncManager(
            context = app,
            database = db,
            authRepository = FakeAuthorizedRepo("owner-offline"),
            outboxSyncProcessor = null,
            cloudHydrationManager = null,
            supabaseClient = null,
            isNetworkAvailable = { false }
        )

        val result = withTimeout(5_000L) {
            syncManager.triggerOneTimeSyncAndAwait(refreshCloud = true)
        }
        assertFalse(result.isSuccess)
        assertTrue(result.shouldRetry)
        assertEquals("Offline", result.summary)
    }

    private fun setAppContainer(app: FarmerAccountsApp, container: AppContainer) {
        val field = FarmerAccountsApp::class.java.getDeclaredField("container")
        field.isAccessible = true
        field.set(app, container)
    }

    private class FakeAuthorizedRepo(private val ownerId: String) : AuthRepository {
        private val _authState = MutableStateFlow<AuthState>(AuthState.Authenticated(ownerId, "farmer@example.com"))
        override val authState: StateFlow<AuthState> = _authState.asStateFlow()

        override suspend fun getOwnerId(): String = ownerId
        override suspend fun isCloudAuthorized(ownerId: String): Boolean = ownerId == this.ownerId
        override suspend fun signIn(email: String, password: String): Result<String> = Result.success(ownerId)
        override suspend fun signUpOwner(email: String, password: String): Result<String> = Result.failure(UnsupportedOperationException())
        override suspend fun signOut(): Result<Unit> = Result.success(Unit)
        override suspend fun refreshSession(): Result<Unit> = Result.success(Unit)
    }
}
