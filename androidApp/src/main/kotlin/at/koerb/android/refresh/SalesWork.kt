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
import at.koerb.android.Notifications
import at.koerb.android.koerb
import at.koerb.sales.SalesNotification
import java.util.concurrent.TimeUnit

/** Once a day after the price check (which goes first, as it's what the user waits for): what the followed brands and stores have on sale, and the normal prices in Lidl's and PENNY's offers. */
object SalesWork {
    private const val UNIQUE_NAME = "sales-check"

    suspend fun enqueueIfDue(context: Context) {
        if (!context.koerb.salesChecker.isDue() && !context.koerb.normalPriceReader.isDue()) return
        val request = OneTimeWorkRequestBuilder<SalesWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(UNIQUE_NAME, ExistingWorkPolicy.KEEP, request)
    }
}

class SalesWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val report = applicationContext.koerb.salesChecker.check()
        applicationContext.koerb.normalPriceReader.readIfDue()
        SalesNotification.compose(report.news)?.let { Notifications.showNewSales(applicationContext, it, runAttemptCount) }
        // a second attempt only asks for the brands that failed; after that, the next day or app start tries again
        return if (report.failed.isNotEmpty() && runAttemptCount == 0) Result.retry() else Result.success()
    }
}
