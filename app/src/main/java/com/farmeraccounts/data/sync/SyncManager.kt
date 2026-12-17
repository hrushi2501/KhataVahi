package com.farmeraccounts.data.sync

import android.content.Context
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.farmeraccounts.data.local.db.AppDatabase
import com.farmeraccounts.domain.repository.AuthRepository
import com.farmeraccounts.domain.repository.AuthState
import io.github.jan.supabase.SupabaseClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong

sealed class SyncStatus {
    data class Idle(val lastSyncTimestamp: Long, val pendingCount: Int) : SyncStatus()
    data class Syncing(val stage: String) : SyncStatus()
    data class Offline(val pendingCount: Int) : SyncStatus()
    data class Error(val message: String, val pendingCount: Int, val requiresAttention: Boolean = false) : SyncStatus()
}

data class SyncResult(
    val isSuccess: Boolean,
    val shouldRetry: Boolean,
    val summary: String,
    val continueImmediately: Boolean = false
)

interface CloudSyncGateway {
    val syncStatus: StateFlow<SyncStatus>
    fun triggerOneTimeSync(refreshCloud: Boolean = false)
    suspend fun triggerOneTimeSyncAndAwait(refreshCloud: Boolean = true): SyncResult
}

class SyncManager(
    private val context: Context,
    private val database: AppDatabase,
    private val authRepository: AuthRepository,
    private val outboxSyncProcessor: OutboxSyncProcessor?,
    private val cloudHydrationManager: CloudHydrationManager?,
    private val supabaseClient: SupabaseClient?,
    externalScope: CoroutineScope? = null,
    private val isNetworkAvailable: () -> Boolean = { true }
) : CloudSyncGateway {
    private data class SyncOutcome(
        val sequence: Long,
        val forcePull: Boolean,
        val result: SyncResult
    )

    private val _syncStatus = MutableStateFlow<SyncStatus>(SyncStatus.Idle(0L, 0))
    override val syncStatus: StateFlow<SyncStatus> = _syncStatus.asStateFlow()

    private val _syncCompletions = MutableSharedFlow<SyncOutcome>(
        replay = 0,
        extraBufferCapacity = 16
    )
    private val completionSeq = AtomicLong(0L)

    private var lastSyncTimestamp = 0L
    private val runPreferences = SyncRunPreferences(context, database)
    private val syncMutex = com.farmeraccounts.data.local.db.LedgerMaintenance.mutex
    private val syncScope = externalScope ?: CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var debouncedSyncJob: Job? = null

    init {
        startAutoSync()
    }

    private fun startAutoSync() {
        syncScope.launch {
            database.outboxDao().getUnconfirmedCountFlow().distinctUntilChanged().collect { count ->
                when (val current = _syncStatus.value) {
                    is SyncStatus.Idle -> _syncStatus.value = current.copy(pendingCount = count)
                    is SyncStatus.Offline -> _syncStatus.value = current.copy(pendingCount = count)
                    is SyncStatus.Error -> _syncStatus.value = current.copy(pendingCount = count)
                    is SyncStatus.Syncing -> Unit
                }
            }
        }
        // A count can stay unchanged when a write replaces an acknowledged row. Sequence
        // identity catches that write; status/retry invalidations cannot schedule a loop.
        syncScope.launch {
            var observed = 0L
            database.outboxDao().getLatestSequenceFlow().distinctUntilChanged().collect { sequence ->
                if (sequence > observed) {
                    observed = sequence
                    if (database.outboxDao().getPendingCount() > 0) scheduleDebouncedAutoSync()
                }
            }
        }
        syncScope.launch {
            authRepository.authState.collect { auth ->
                if (auth is AuthState.Authenticated || auth is AuthState.Offline) {
                    scheduleDebouncedAutoSync(500)
                } else {
                    lastSyncTimestamp = 0L
                    _syncStatus.value = SyncStatus.Idle(0L, database.outboxDao().getUnconfirmedCount())
                }
            }
        }
        // WorkManager observes connectivity even after this process exits. No polling,
        // persistent network listener, or duplicated reconnect scheduler is necessary.
    }

    fun scheduleDebouncedAutoSync(delayMs: Long = 1500) {
        debouncedSyncJob?.cancel()
        debouncedSyncJob = syncScope.launch {
            delay(delayMs)
            triggerOneTimeSync()
        }
    }

    suspend fun performSync(forcePull: Boolean = false, waitForLock: Boolean = false): SyncResult =
        withContext(Dispatchers.IO) {
            var lockAcquired = false
            try {
                lockAcquired = if (waitForLock) {
                    withTimeoutOrNull(15_000L) {
                        syncMutex.lock()
                        lockAcquired = true
                        true
                    } ?: false
                } else {
                    syncMutex.tryLock()
                }
                if (!lockAcquired) {
                    return@withContext SyncResult(
                        isSuccess = false,
                        shouldRetry = true,
                        summary = "Sync already in progress"
                    )
                }

                val result = executeLockedSync(forcePull)
                if (!result.continueImmediately) {
                    _syncCompletions.tryEmit(
                        SyncOutcome(
                            sequence = completionSeq.incrementAndGet(),
                            forcePull = forcePull,
                            result = result
                        )
                    )
                }
                result
            } finally {
                if (lockAcquired) {
                    syncMutex.unlock()
                }
            }
        }

    private suspend fun executeLockedSync(forcePull: Boolean): SyncResult {
        return try {
            val pendingCount = database.outboxDao().getUnconfirmedCount()
            if (supabaseClient == null || outboxSyncProcessor == null || cloudHydrationManager == null) {
                _syncStatus.value = SyncStatus.Error("Cloud sync is not configured; local data remains on this device", pendingCount)
                return SyncResult(isSuccess = false, shouldRetry = false, "Cloud sync is not configured")
            }

            val ownerId = authRepository.getOwnerId()
            if (ownerId.isNullOrBlank()) {
                _syncStatus.value = SyncStatus.Offline(pendingCount)
                return SyncResult(isSuccess = false, shouldRetry = false, "User unauthenticated")
            }

            ensureCloudAuthorized(ownerId, pendingCount)?.let { return it }
            val firstBinding = runPreferences.boundOwner() == null
            if (firstBinding) {
                val adoption = AdoptionRepository(context,database,supabaseClient,authRepository)
                val preview = adoption.preview(ownerId)
                if (preview.requiresApproval) {
                    _syncStatus.value = SyncStatus.Error(ADOPTION_REVIEW_REQUIRED,pendingCount,true)
                    return SyncResult(false,false,ADOPTION_REVIEW_REQUIRED)
                }
                adoption.bindReviewed(preview)
            }
            if (!runPreferences.bindOwner(ownerId)) {
                _syncStatus.value = SyncStatus.Error("Sign in with this ledger's owner",pendingCount,true)
                return SyncResult(false,false,"Owner mismatch")
            }
            runPreferences.enrollLegacySeeds(database)
            val savedRun = runPreferences.read(ownerId)
            lastSyncTimestamp = savedRun.confirmedAt

            // Retain a durable first-restore barrier across work continuation, failures and process death.
            val barrierKey = "__initial_hydration_$ownerId"
            var barrier = database.syncCheckpointDao().get(barrierKey)
            val previous = database.syncCheckpointDao().get(ownerId)
            val generation = database.syncCheckpointDao().get("$ownerId:ledger-v2-20261116")
            if (barrier == null && (generation == null || previous == null || previous.completedAt == 0L && previous.state != "COMPLETE")) {
                barrier = com.farmeraccounts.data.local.db.entity.SyncCheckpointEntity(barrierKey,0,"IN_PROGRESS",0,0)
                database.syncCheckpointDao().set(barrier)
            }
            if (barrier != null && barrier.state != "COMPLETE") {
                // Frozen requests can already have committed. Confirm them before
                // ingesting their own cloud changes as apparent remote conflicts.
                _syncStatus.value = SyncStatus.Syncing("upload")
                val replay = outboxSyncProcessor.replayFrozenOnly(ownerId)
                if (replay.failedCount > 0) {
                    val count = database.outboxDao().getUnconfirmedCount()
                    _syncStatus.value = SyncStatus.Error(replay.errors.firstOrNull() ?: "Previous upload needs review", count, !replay.hasRetryableWork)
                    return SyncResult(false,replay.hasRetryableWork,"Previous upload needs confirmation")
                }
                _syncStatus.value = SyncStatus.Syncing("download")
                val initial = cloudHydrationManager.hydrateFromCloud(ownerId)
                if (initial.hasMore) {
                    if (initial.skippedConflictCount > 0) _syncStatus.value = SyncStatus.Error("Cloud changes need review",database.outboxDao().getUnconfirmedCount(),true)
                    return SyncResult(false,false,"Continue cloud restore",true)
                }
                if (initial.skippedConflictCount > 0) {
                    _syncStatus.value = SyncStatus.Error("Cloud changes need review",database.outboxDao().getUnconfirmedCount(),true)
                    return SyncResult(false,false,"Cloud changes need review")
                }
                val hydrated = database.syncCheckpointDao().get(ownerId)
                check(hydrated?.state == "COMPLETE") { "Cloud history is not complete" }
                database.syncCheckpointDao().set(barrier.copy(state="COMPLETE",completedAt=System.currentTimeMillis()))
            }
            // Stage 1: Push pending local mutations to cloud
            ensureCloudAuthorized(ownerId, database.outboxDao().getUnconfirmedCount())?.let { return it }
            _syncStatus.value = SyncStatus.Syncing("upload")
            val pushResult = outboxSyncProcessor.processPending(ownerId)

            if (pushResult.failedCount > 0) {
                val errorMsg = pushResult.errors.firstOrNull() ?: "Upload error"
                val remaining = database.outboxDao().getUnconfirmedCount()
                if (!pushResult.hasRetryableWork) {
                    // A rejected stale upload must not prevent a server tombstone arriving.
                    try {
                        val recovered = cloudHydrationManager.hydrateFromCloud(ownerId)
                        val now = System.currentTimeMillis()
                        runPreferences.recordPull(ownerId,now,recovered.hasMore,recovered.skippedConflictCount>0)
                        if (recovered.hasMore) return SyncResult(false,false,"Continue cloud restore",true)
                        if (database.outboxDao().getFailedCount()==0 && recovered.skippedConflictCount==0) {
                            lastSyncTimestamp=now
                            val count=database.outboxDao().getUnconfirmedCount()
                            _syncStatus.value=SyncStatus.Idle(now,count)
                            return SyncResult(true,false,"Cloud state reconciled",count>0)
                        }
                    }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { /* Keep the original failure visible; no success claimed. */ }
                }
                _syncStatus.value = SyncStatus.Error(errorMsg, remaining, requiresAttention = !pushResult.hasRetryableWork)
                return SyncResult(isSuccess = false, shouldRetry = pushResult.hasRetryableWork, "${pushResult.processedCount} uploaded; ${pushResult.failedCount} retained for retry: $errorMsg")
            }

            // Empty polls are throttled per owner across process restarts. Uploading a
            // new local entry never forces a full ledger download.
            val now = System.currentTimeMillis()
            if (SyncPolicy.shouldPull(now, savedRun.attemptedAt, savedRun.unfinished, forcePull)) {
                _syncStatus.value = SyncStatus.Syncing("download")
                val pull = cloudHydrationManager.hydrateFromCloud(ownerId)
                val conflict = pull.skippedConflictCount > 0
                runPreferences.recordPull(ownerId, now, pull.hasMore && !conflict, conflict)
                if (pull.hasMore) {
                    if (conflict) _syncStatus.value = SyncStatus.Error("Cloud changes need review", database.outboxDao().getUnconfirmedCount(), requiresAttention = true)
                    return SyncResult(false, false, "More cloud pages remain",true)
                }
                if (conflict) {
                    _syncStatus.value = SyncStatus.Error("Cloud changes need review", database.outboxDao().getUnconfirmedCount(), requiresAttention = true)
                    return SyncResult(false, false, "Cloud changes need review")
                }
                lastSyncTimestamp = now
            } else if (savedRun.conflict) {
                _syncStatus.value = SyncStatus.Error("Cloud changes need review", database.outboxDao().getUnconfirmedCount(), requiresAttention = true)
                return SyncResult(false, false, "Cloud changes need review")
            }
            val remaining = database.outboxDao().getUnconfirmedCount()
            _syncStatus.value = SyncStatus.Idle(lastSyncTimestamp, remaining)
            SyncResult(true, false, "Automatic backup checked", database.outboxDao().getPendingCount() > 0)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val msg = e.message ?: "Network synchronization failed"
            val remaining = database.outboxDao().getUnconfirmedCount()
            _syncStatus.value = SyncStatus.Error(msg, remaining)
            SyncResult(isSuccess = false, shouldRetry = true, msg)
        }
    }

    suspend fun adoptionPreview(): AdoptionRepository.Preview {
        val owner = requireNotNull(authRepository.getOwnerId()) { "Sign in before reviewing cloud adoption" }
        return AdoptionRepository(context,database,requireNotNull(supabaseClient),authRepository).preview(owner)
    }

    suspend fun approveAdoption(preview: AdoptionRepository.Preview) {
        AdoptionRepository(context,database,requireNotNull(supabaseClient),authRepository).approve(preview)
        triggerOneTimeSync(refreshCloud = true)
    }

    /** Queue an owner-reviewed v2 replacement for a definitive legacy protocol rejection. */
    suspend fun queueReviewedLegacyReplacement(conflictId: String, ownerId: String, reason: String): String =
        withContext(Dispatchers.IO) {
            requireNotNull(outboxSyncProcessor) { "Cloud sync is not configured" }
                .queueReviewedLegacyReplacement(conflictId,ownerId,reason)
        }

    /** Convert an old expense only after the owner explicitly supplies farm and payment details. */
    suspend fun queueReviewedLegacyExpense(
        conflictId: String,
        ownerId: String,
        reason: String,
        decision: com.farmeraccounts.domain.farm.LegacyExpenseDecision
    ): String = withContext(Dispatchers.IO) {
        requireNotNull(outboxSyncProcessor) { "Cloud sync is not configured" }
            .queueReviewedLegacyExpense(conflictId,ownerId,reason,decision)
    }

    companion object { const val ADOPTION_REVIEW_REQUIRED = "ADOPTION_REVIEW_REQUIRED" }

    private suspend fun ensureCloudAuthorized(ownerId: String, pendingCount: Int): SyncResult? {
        if (authRepository.isCloudAuthorized(ownerId)) return null
        val refresh = authRepository.refreshSession()
        if (refresh.isSuccess && authRepository.isCloudAuthorized(ownerId)) return null
        return when (val state = authRepository.authState.value) {
            is AuthState.Error -> {
                _syncStatus.value = SyncStatus.Error(state.message, pendingCount, requiresAttention = true)
                SyncResult(isSuccess = false, shouldRetry = false, summary = state.message)
            }
            is AuthState.Unauthenticated -> {
                _syncStatus.value = SyncStatus.Offline(pendingCount)
                SyncResult(isSuccess = false, shouldRetry = false, summary = "User unauthenticated")
            }
            else -> {
                _syncStatus.value = SyncStatus.Offline(pendingCount)
                SyncResult(isSuccess = false, shouldRetry = true, summary = "Session refresh unavailable")
            }
        }
    }

    override fun triggerOneTimeSync(refreshCloud: Boolean) {
        if (refreshCloud) {
            debouncedSyncJob?.cancel()
        }
        try {
            SyncWorker.enqueueOneTime(context, refreshCloud)
        } catch (_: Exception) {
            // Graceful fallback for test environments or before WorkManager is initialized
        }
    }

    override suspend fun triggerOneTimeSyncAndAwait(refreshCloud: Boolean): SyncResult {
        val startSeq = completionSeq.get()
        val resultDeferred = CompletableDeferred<SyncResult>()

        return coroutineScope {
            val completionJob = launch(start = CoroutineStart.UNDISPATCHED) {
                _syncCompletions.collect { outcome ->
                    if (outcome.sequence > startSeq && (!refreshCloud || outcome.forcePull)) {
                        resultDeferred.complete(outcome.result)
                    }
                }
            }

            if (refreshCloud) {
                debouncedSyncJob?.cancel()
            }
            val workId = SyncWorker.enqueueOneTimeRequest(context, refreshCloud)
            if (workId == null) {
                completionJob.cancel()
                return@coroutineScope SyncResult(false, true, "Sync scheduler unavailable")
            }

            val workInfoJob = launch {
                val flow = runCatching {
                    WorkManager.getInstance(context).getWorkInfoByIdFlow(workId)
                }.getOrNull() ?: return@launch

                var offlineGraceJob: Job? = null
                flow.collect { workInfo ->
                    val state = workInfo?.state
                    if (state != WorkInfo.State.ENQUEUED) {
                        offlineGraceJob?.cancel()
                        offlineGraceJob = null
                    }
                    when (state) {
                        WorkInfo.State.SUCCEEDED -> {
                            delay(150L)
                            resultDeferred.complete(
                                SyncResult(
                                    isSuccess = true,
                                    shouldRetry = false,
                                    summary = "Cloud restore completed"
                                )
                            )
                        }
                        WorkInfo.State.FAILED,
                        WorkInfo.State.CANCELLED -> {
                            delay(150L)
                            resultDeferred.complete(
                                SyncResult(
                                    isSuccess = false,
                                    shouldRetry = true,
                                    summary = "Cloud restore failed"
                                )
                            )
                        }
                        WorkInfo.State.ENQUEUED -> {
                            if (!isNetworkAvailable() && offlineGraceJob == null) {
                                offlineGraceJob = launch {
                                    delay(1_000L)
                                    if (!isNetworkAvailable()) {
                                        resultDeferred.complete(
                                            SyncResult(
                                                isSuccess = false,
                                                shouldRetry = true,
                                                summary = "Offline"
                                            )
                                        )
                                    }
                                }
                            }
                        }
                        else -> Unit
                    }
                }
            }

            try {
                withTimeoutOrNull(90_000L) {
                    resultDeferred.await()
                } ?: SyncResult(false, true, "Cloud restore timed out")
            } finally {
                completionJob.cancel()
                workInfoJob.cancel()
            }
        }
    }
}
