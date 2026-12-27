package at.koerb.android.refresh

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import at.koerb.alerts.NotificationComposer
import at.koerb.android.Notifications
import at.koerb.android.koerb
import at.koerb.refresh.RefreshPolicy
import java.util.concurrent.TimeUnit
import kotlin.time.Clock

/**
 * 07:15 alarm -> expedited WorkManager job -> BasketRefresher -> one bundled notification.
 * Exact alarm when allowed (survives Doze); otherwise inexact. First-open refresh is the backstop.
 */
object DailyAlarm {
    private const val REQUEST_CODE = 715

    fun schedule(context: Context) {
        val alarmManager = context.getSystemService(AlarmManager::class.java)
        val triggerAt = RefreshPolicy.nextDailyRun(Clock.System.now()).toEpochMilliseconds()
        val intent = PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            Intent(context, DailyRefreshReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        if (canScheduleExact(context)) {
            try {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, intent)
                return
            } catch (_: SecurityException) {
                // permission revoked between check and call: fall through to inexact
            }
        }
        alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, intent)
    }

    fun canScheduleExact(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S || context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()
}

object RefreshWork {
    private const val UNIQUE_NAME = "basket-refresh"

    /**
     * [byUser]: starts at once, even if a second attempt is waiting for its time. A check that is running already goes on.
     */
    fun enqueueNow(context: Context, byUser: Boolean = false) {
        val request = OneTimeWorkRequestBuilder<PriceRefreshWorker>()
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
            .build()
        val policy = if (byUser && !context.koerb.refresher.isRunning.value) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
        WorkManager.getInstance(context).enqueueUniqueWork(UNIQUE_NAME, policy, request)
    }
}

class PriceRefreshWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val report = applicationContext.koerb.refresher.refresh(onlyFailed = runAttemptCount > 0)
        NotificationComposer.compose(report.events)?.let { Notifications.showPriceChanges(applicationContext, it, runAttemptCount) }
        DailyAlarm.schedule(applicationContext)
        HistoryWork.enqueueIfDue(applicationContext)
        SalesWork.enqueueIfDue(applicationContext)
        // after 1, 2 and 4 minutes: longer in all than the pause after a refusal
        return if (report.shouldRetry && runAttemptCount < MAX_ATTEMPTS) Result.retry() else Result.success()
    }

    override suspend fun getForegroundInfo(): ForegroundInfo = Notifications.refreshForegroundInfo(applicationContext)

    private companion object {
        const val MAX_ATTEMPTS = 3
    }
}

class DailyRefreshReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        RefreshWork.enqueueNow(context)
        DailyAlarm.schedule(context)
    }
}

/** Alarms are lost on reboot and must follow time / time-zone / permission changes. */
class RescheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action in ACTIONS) DailyAlarm.schedule(context)
    }

    private companion object {
        val ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED, // "android.intent.action.TIME_SET"
            Intent.ACTION_TIMEZONE_CHANGED,
            "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED", // API 31+
        )
    }
}
