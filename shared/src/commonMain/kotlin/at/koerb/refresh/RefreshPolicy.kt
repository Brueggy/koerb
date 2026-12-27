package at.koerb.refresh

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

/**
 * When to refresh: daily at 07:15 Vienna time, or on the first app open of the day — whichever comes
 * first. A "day" starts at 05:00 so that opening the app at 01:00 doesn't use up the morning check.
 */
object RefreshPolicy {
    val ZONE: TimeZone = TimeZone.of("Europe/Vienna")
    val DAILY_AT: LocalTime = LocalTime(7, 15)
    val DAY_STARTS_AT: LocalTime = LocalTime(5, 0)

    /** Next 07:15 strictly after [now]. */
    fun nextDailyRun(now: Instant, zone: TimeZone = ZONE, at: LocalTime = DAILY_AT): Instant {
        val today = now.toLocalDateTime(zone).date
        val todayRun = LocalDateTime(today, at).toInstant(zone)
        return if (todayRun > now) todayRun else LocalDateTime(today.plus(1, DateTimeUnit.DAY), at).toInstant(zone)
    }

    /** Start of the refresh day that [now] belongs to (today 05:00, or yesterday 05:00 before 05:00). */
    fun refreshDayStart(now: Instant, zone: TimeZone = ZONE): Instant {
        val date = now.toLocalDateTime(zone).date
        val todayStart = LocalDateTime(date, DAY_STARTS_AT).toInstant(zone)
        return if (now >= todayStart) todayStart else LocalDateTime(date.minus(1, DateTimeUnit.DAY), DAY_STARTS_AT).toInstant(zone)
    }

    /** True if no successful refresh happened yet in the current refresh day. One in the future means that the phone's clock was set back. */
    fun isRefreshDue(lastSuccess: Instant?, now: Instant, zone: TimeZone = ZONE): Boolean =
        lastSuccess == null || lastSuccess > now || lastSuccess < refreshDayStart(now, zone)
}
