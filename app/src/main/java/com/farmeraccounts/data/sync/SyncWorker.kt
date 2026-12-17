package com.farmeraccounts.data.sync

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.farmeraccounts.FarmerAccountsApp
import java.util.UUID
import java.util.concurrent.TimeUnit

class SyncWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? FarmerAccountsApp ?: return Result.failure()
        val syncManager = app.container.syncManager
        val database = app.container.database
        val refreshCloud = inputData.getBoolean("refresh_cloud", false)

        return try {
            var iteration = 0
            while (!isStopped && iteration < MAX_CONTINUATION_PAGES) {
                val result = syncManager.performSync(
                    forcePull = refreshCloud,
                    waitForLock = refreshCloud || iteration > 0
                )
                val hasMoreWork = result.continueImmediately ||
                    (result.isSuccess && database.outboxDao().getPendingCount() > 0)
                if (!hasMoreWork) {
                    return when {
                        result.shouldRetry -> Result.retry()
                        result.isSuccess -> Result.success()
                        else -> Result.failure()
                    }
                }
                iteration++
            }
            Result.retry()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.retry()
        }
    }

    companion object {
        const val PERIODIC_WORK_NAME = "farmer_accounts_periodic_sync"
        const val ONE_TIME_WORK_NAME = "farmer_accounts_one_time_sync"
        private const val MAX_CONTINUATION_PAGES = 200

        fun schedulePeriodic(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val request = PeriodicWorkRequestBuilder<SyncWorker>(6, TimeUnit.HOURS)
                .setConstraints(constraints)
                .setBackoffCriteria(androidx.work.BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()

            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                PERIODIC_WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request
            )
        }

        fun enqueueOneTimeRequest(context: Context, refreshCloud: Boolean = false): UUID? {
            return try {
                val constraints = Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()

                val request = OneTimeWorkRequestBuilder<SyncWorker>()
                    .setInputData(androidx.work.workDataOf("refresh_cloud" to refreshCloud))
                    .setConstraints(constraints)
                    .setBackoffCriteria(androidx.work.BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                    .build()

                WorkManager.getInstance(context).enqueueUniqueWork(
                    ONE_TIME_WORK_NAME,
                    if (refreshCloud) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
                    request
                )
                request.id
            } catch (_: Exception) {
                null
            }
        }

        fun enqueueOneTime(context: Context, refreshCloud: Boolean = false) {
            enqueueOneTimeRequest(context, refreshCloud)
        }
    }
}

