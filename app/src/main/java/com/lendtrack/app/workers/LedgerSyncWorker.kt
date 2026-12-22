package com.lendtrack.app.workers

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.*
import com.lendtrack.app.core.sync.FirebaseSyncManager
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import java.util.concurrent.TimeUnit

/** Wake the same account-aware coordinator used by the UI. No ledger data in WorkManager. */
@HiltWorker
class LedgerSyncWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val manager: FirebaseSyncManager,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val pendingOnly = inputData.getBoolean(PENDING_ONLY, false)
        return if (manager.syncInBackground(pendingOnly)) Result.success() else Result.retry()
    }

    companion object {
        private const val PENDING_ONLY = "pendingOnly"
        private val connected = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED).build()

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<LedgerSyncWorker>(15, TimeUnit.MINUTES)
                .setInitialDelay(15, TimeUnit.MINUTES)
                .setConstraints(connected)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                "ledger-refresh", ExistingPeriodicWorkPolicy.KEEP, request)
        }

        fun afterWrite(context: Context) {
            // Give the live listener a chance to finish before checking the durable outbox.
            val request = OneTimeWorkRequestBuilder<LedgerSyncWorker>()
                .setInputData(workDataOf(PENDING_ONLY to true))
                .setInitialDelay(10, TimeUnit.SECONDS)
                .setConstraints(connected)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                "ledger-pending", ExistingWorkPolicy.REPLACE, request)
        }
    }
}
