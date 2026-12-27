package at.koerb.android

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.ForegroundInfo
import at.koerb.alerts.NotificationContent

object Notifications {
    private const val CHANNEL_PRICES = "price_changes"
    private const val CHANNEL_SALES = "sales"
    private const val CHANNEL_REFRESH = "refresh"
    private const val ID_PRICES = 1
    private const val ID_REFRESH = 2
    private const val ID_SALES = 3
    /** Later attempts of a check get a notification of their own, starting here. */
    private const val ID_MORE_PRICES = 10
    private const val MAX_LINES = 6

    /** Actions of [MainActivity]'s intent. */
    const val SHOW_BASKET = "at.koerb.SHOW_BASKET"
    const val SHOW_SALES = "at.koerb.SHOW_SALES"

    fun createChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_PRICES, "Preisänderungen", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Preise von Produkten in deinem Korb haben sich geändert"
            },
        )
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_SALES, "Neue Aktionen", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Produkte der Marken, denen du folgst, sind neu in Aktion"
            },
        )
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_REFRESH, "Aktualisierung", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Wird kurz angezeigt, während Preise im Hintergrund geprüft werden"
            },
        )
    }

    /** Switched off for the app, or for the price changes alone. */
    fun areAllowed(context: Context): Boolean = NotificationManagerCompat.from(context).let { manager ->
        manager.areNotificationsEnabled() && manager.getNotificationChannel(CHANNEL_PRICES)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    /** [attempt]: a later attempt reports other shops than the first, so it doesn't replace that notification. */
    fun showPriceChanges(context: Context, content: NotificationContent, attempt: Int) =
        show(context, content, CHANNEL_PRICES, if (attempt == 0) ID_PRICES else ID_MORE_PRICES + attempt, SHOW_BASKET)

    /** [attempt]: a second attempt reports other brands than the first, so it gets a notification of its own. */
    fun showNewSales(context: Context, content: NotificationContent, attempt: Int) = show(context, content, CHANNEL_SALES, ID_SALES + attempt, SHOW_SALES)

    @SuppressLint("MissingPermission") // checked below
    private fun show(context: Context, content: NotificationContent, channel: String, id: Int, action: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val open = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).setAction(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val style = NotificationCompat.InboxStyle()
        content.lines.take(MAX_LINES).forEach(style::addLine)
        if (content.lines.size > MAX_LINES) style.setSummaryText("+${content.lines.size - MAX_LINES} weitere")

        val notification = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_stat_koerb)
            .setContentTitle(content.title)
            .setContentText(content.summary)
            .setStyle(style)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        NotificationManagerCompat.from(context).notify(id, notification)
    }

    fun refreshForegroundInfo(context: Context): ForegroundInfo {
        val notification = NotificationCompat.Builder(context, CHANNEL_REFRESH)
            .setSmallIcon(R.drawable.ic_stat_koerb)
            .setContentTitle("Preise werden geprüft …")
            .setOngoing(true)
            .setSilent(true)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(ID_REFRESH, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(ID_REFRESH, notification)
        }
    }
}
