package at.koerb

import at.koerb.alerts.AlertMode
import at.koerb.alerts.NotificationComposer
import at.koerb.alerts.PriceChangeDetector
import at.koerb.alerts.PriceEvent
import at.koerb.alerts.PriceSnapshot
import at.koerb.alerts.WatchedItem
import at.koerb.history.Period
import at.koerb.model.Cents
import at.koerb.model.Chain
import at.koerb.refresh.RefreshPolicy
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.toInstant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

private fun vienna(text: String): Instant = LocalDateTime.parse(text).toInstant(RefreshPolicy.ZONE)

class RefreshPolicyTest {
    @Test fun nextRunIsTodayBefore0715AndTomorrowAfter() {
        assertEquals(vienna("2026-12-15T07:15"), RefreshPolicy.nextDailyRun(vienna("2026-12-15T06:00")))
        assertEquals(vienna("2026-12-16T07:15"), RefreshPolicy.nextDailyRun(vienna("2026-12-15T07:15")))
        assertEquals(vienna("2026-12-16T07:15"), RefreshPolicy.nextDailyRun(vienna("2026-12-15T22:00")))
    }

    @Test fun nextRunAcrossDaylightSavingSwitch() {
        // Summer time starts 29 Mar 2026 at 02:00 -> 07:15 is still 07:15 local.
        assertEquals(vienna("2026-03-29T07:15"), RefreshPolicy.nextDailyRun(vienna("2026-03-28T23:00")))
    }

    @Test fun dayStartsAtFive() {
        assertEquals(vienna("2026-12-15T05:00"), RefreshPolicy.refreshDayStart(vienna("2026-12-15T09:00")))
        assertEquals(vienna("2026-12-14T05:00"), RefreshPolicy.refreshDayStart(vienna("2026-12-15T01:00")))
    }

    @Test fun firstOpenOfTheDayIsDue() {
        val now = vienna("2026-12-15T09:00")
        assertTrue(RefreshPolicy.isRefreshDue(null, now))
        assertTrue(RefreshPolicy.isRefreshDue(vienna("2026-12-14T21:00"), now))
        assertTrue(RefreshPolicy.isRefreshDue(vienna("2026-12-15T01:00"), now)) // night refresh doesn't count
        assertFalse(RefreshPolicy.isRefreshDue(vienna("2026-12-15T07:15"), now)) // 07:15 run already done
    }
}

class PriceChangeDetectorTest {
    private val detector = PriceChangeDetector()
    private fun item(mode: AlertMode = AlertMode.ANY_CHANGE, target: Long? = null) =
        WatchedItem("BILLA:1", "Vollmilch 1 l", Chain.BILLA, mode, target?.let(::Cents))
    private fun snap(cents: Long, available: Boolean = true) = PriceSnapshot(Cents(cents), available = available)

    @Test fun firstObservationIsSilent() {
        assertTrue(detector.detect(item(), previous = null, current = snap(179)).isEmpty())
    }

    @Test fun dropAndRise() {
        assertIs<PriceEvent.Dropped>(detector.detect(item(), snap(179), snap(159)).single())
        assertIs<PriceEvent.Rose>(detector.detect(item(), snap(159), snap(179)).single())
        assertTrue(detector.detect(item(), snap(159), snap(159)).isEmpty())
    }

    @Test fun dropsOnlyIgnoresRises() {
        assertTrue(detector.detect(item(AlertMode.DROPS_ONLY), snap(159), snap(179)).isEmpty())
        assertIs<PriceEvent.Dropped>(detector.detect(item(AlertMode.DROPS_ONLY), snap(179), snap(159)).single())
    }

    @Test fun targetReachedOnlyWhenCrossing() {
        val belowTarget = item(AlertMode.BELOW_TARGET, target = 150)
        assertTrue(detector.detect(belowTarget, snap(179), snap(159)).isEmpty())
        assertIs<PriceEvent.TargetReached>(detector.detect(belowTarget, snap(159), snap(149)).single())
        assertTrue(detector.detect(belowTarget, snap(149), snap(139)).isEmpty()) // already below
        // target also replaces "dropped" in the default mode
        assertIs<PriceEvent.TargetReached>(detector.detect(item(target = 150), snap(179), snap(150)).single())
    }

    @Test fun unavailableNeedsTwoMisses() {
        assertTrue(detector.detect(item(), snap(179), current = null, consecutiveMisses = 1).isEmpty())
        assertIs<PriceEvent.Unavailable>(detector.detect(item(), snap(179), current = null, consecutiveMisses = 2).single())
        assertTrue(detector.detect(item(), snap(179), current = null, consecutiveMisses = 3).isEmpty()) // said once
    }

    @Test fun backAvailable() {
        val event = detector.detect(item(), snap(179, available = false), snap(169)).single()
        assertIs<PriceEvent.BackAvailable>(event)
        assertTrue(detector.detect(item(AlertMode.DROPS_ONLY), snap(179, available = false), snap(169)).isEmpty())
    }
}

class NotificationComposerTest {
    private val milk = WatchedItem("BILLA:1", "Vollmilch 1 l", Chain.BILLA)
    private val butter = WatchedItem("SPAR:2", "Teebutter 250 g", Chain.SPAR)

    @Test fun nothingToSay() = assertNull(NotificationComposer.compose(emptyList()))

    @Test fun singleDrop() {
        val content = NotificationComposer.compose(listOf(PriceEvent.Dropped(milk, Cents(179), Cents(159), "-11 %")))!!
        assertEquals("Preis gesunken", content.title)
        assertEquals("↓ Vollmilch 1 l · BILLA € 1,59 (vorher € 1,79) · -11 %", content.lines.single())
    }

    @Test fun dropToANewLowSaysSo() {
        val event = PriceEvent.Dropped(milk, Cents(179), Cents(149), null, newLow = Period.YEAR)
        assertEquals("↓ Vollmilch 1 l · BILLA € 1,49 (vorher € 1,79) · Tiefstpreis seit einem Jahr", NotificationComposer.line(event))
    }

    @Test fun bundlesAndSortsDropsFirst() {
        val content = NotificationComposer.compose(
            listOf(
                PriceEvent.Rose(butter, Cents(299), Cents(329)),
                PriceEvent.Dropped(milk, Cents(179), Cents(159), null),
            ),
        )!!
        assertEquals("2 Preisänderungen in deinem Korb", content.title)
        assertTrue(content.lines[0].startsWith("↓ Vollmilch"))
        assertTrue(content.lines[1].startsWith("↑ Teebutter"))
        assertTrue(content.summary.startsWith("1× günstiger"))
    }
}
