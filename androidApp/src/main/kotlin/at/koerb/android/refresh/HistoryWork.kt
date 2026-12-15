package at.koerb.android.refresh

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import at.koerb.android.koerb
import kotlinx.coroutines.CancellationException
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import java.util.concurrent.TimeUnit

/**
 * Older price history from the Heisse Preise archive (17.7 MB): only on Wi-Fi, battery not low, at most once a
 * day, and only when basket products of chains the archive covers are still waiting.
 */
object HistoryWork {
    private const val UNIQUE_NAME = "history-import"
    internal const val KEY_FORCE = "force"

    fun enqueue(context: Context, force: Boolean = false) {
        val request = OneTimeWorkRequestBuilder<HistoryImportWorker>()
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.UNMETERED)
                    .setRequiresBatteryNotLow(true)
                    .setRequiresStorageNotLow(true)
                    .build(),
            )
            .setInputData(workDataOf(KEY_FORCE to force))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 65, TimeUnit.MINUTES)
            .build()
        val policy = if (force) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
        WorkManager.getInstance(context).enqueueUniqueWork(UNIQUE_NAME, policy, request)
    }

    suspend fun enqueueIfDue(context: Context) {
        if (context.koerb.historyImporter.isDue()) enqueue(context)
    }
}

class HistoryImportWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val importer = applicationContext.koerb.historyImporter
        if (!importer.isDue(force = inputData.getBoolean(HistoryWork.KEY_FORCE, false))) return Result.success()
        return try {
            importer.run(FileSystem.SYSTEM, applicationContext.cacheDir.toOkioPath())
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // the error is stored for Einstellungen; try again later
            if (runAttemptCount < MAX_ATTEMPTS) Result.retry() else Result.failure()
        }
    }

    private companion object {
        const val MAX_ATTEMPTS = 2
    }
}
