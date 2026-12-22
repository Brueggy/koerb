package at.koerb

import at.koerb.data.PriceObservationEntity
import at.koerb.data.toPricePoints
import at.koerb.history.BasketStatistics
import at.koerb.history.Period
import at.koerb.history.PricePoint
import at.koerb.history.PriceStatistics
import at.koerb.history.PriceStats
import at.koerb.history.formatChange
import at.koerb.model.Cents
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

private val NOW = Instant.parse("2026-12-15T06:15:00Z") // 07:15 in Vienna

private fun daysAgo(days: Int) = NOW - days.days

private fun point(days: Int, cents: Long, available: Boolean = true) = PricePoint(daysAgo(days), Cents(cents), available)

class PriceStatisticsTest {

    @Test fun weekMonthYearAgainstLongHistory() {
        val stats = PriceStatistics.compute(listOf(point(400, 199), point(20, 189), point(3, 179), point(1, 169)), NOW)
        assertEquals(Cents(169), stats.current)

        val week = stats[Period.WEEK]!!
        assertEquals(Cents(189), week.priceThen) // the price that was running 7 days ago
        assertEquals(Cents(-20), week.change)
        assertEquals(-11, week.changePercent)
        assertEquals(Cents(169), week.lowest)
        assertTrue(week.fullPeriod)

        val month = stats[Period.MONTH]!!
        assertEquals(Cents(199), month.priceThen)
        assertEquals(Cents(-30), month.change)

        val year = stats[Period.YEAR]!!
        assertEquals(Cents(199), year.priceThen)
        assertTrue(year.fullPeriod)
        assertTrue(year.isNewLow)
        assertEquals(Period.YEAR, stats.newLow)
    }

    @Test fun shortHistoryAndUnavailableStretch() {
        // tracked for 10 days; unavailable 5 days ago; back at a higher price 2 days ago
        val stats = PriceStatistics.compute(listOf(point(10, 249), point(5, 249, available = false), point(2, 299)), NOW)

        val week = stats[Period.WEEK]!!
        assertEquals(Cents(50), week.change)
        assertEquals(Cents(249), week.lowest)
        assertFalse(week.isNewLow)

        val month = stats[Period.MONTH]!!
        assertNull(month.priceThen) // no history from a month ago
        assertNull(month.change)
        assertFalse(month.fullPeriod)
        assertEquals(Cents(249), month.lowest) // lowest since tracking began
        assertNull(stats.newLow)
    }

    @Test fun newLowOnlyCountsFullyCoveredPeriods() {
        // a drop after 10 days of tracking is a new low for the week, but not "seit einem Jahr"
        val stats = PriceStatistics.compute(listOf(point(10, 299), point(1, 249)), NOW)
        assertTrue(stats[Period.YEAR]!!.isNewLow)
        assertFalse(stats[Period.YEAR]!!.fullPeriod)
        assertEquals(Period.WEEK, stats.newLow)
    }

    @Test fun unavailableNowHasNoComparison() {
        val stats = PriceStatistics.compute(listOf(point(30, 199), point(1, 199, available = false)), NOW)
        assertNull(stats.current)
        assertNull(stats[Period.WEEK]!!.change)
        assertEquals(PriceStats.EMPTY, PriceStatistics.compute(emptyList(), NOW))
    }

    @Test fun formatsChanges() {
        assertEquals("−0,20 €", Cents(-20).formatChange())
        assertEquals("+12,34 €", Cents(1234).formatChange())
        assertEquals("±0", Cents(0).formatChange())
    }

    @Test fun historyOnlyUsesTheCurrentPriceScope() {
        fun row(id: Long, days: Int, cents: Long, scope: String) =
            PriceObservationEntity(id, "BILLA:1", scope, cents, null, null, true, daysAgo(days).toEpochMilliseconds(), daysAgo(days).toEpochMilliseconds())
        // the user switched from the online price to a store: the online price must not count as "a week ago"
        val points = listOf(row(1, 20, 199, "national"), row(2, 3, 179, "store:00-10")).toPricePoints()
        assertEquals(listOf(Cents(179)), points.map { it.price })
    }
}

class BasketStatisticsTest {

    @Test fun comparesOnlyItemsThatHadAPriceBackThen() {
        val histories = mapOf(
            "A" to listOf(point(30, 200), point(3, 180)),
            "B" to listOf(point(30, 100), point(1, 90)),
            "C" to listOf(point(2, 500)), // added two days ago: not part of the week comparison
        )
        val stats = BasketStatistics.compute(histories, NOW)
        assertEquals(Cents(770), stats.currentTotal)
        assertEquals(3, stats.items)

        val week = stats[Period.WEEK]!!
        assertEquals(2, week.comparableItems)
        assertFalse(week.wholeBasket)
        assertEquals(Cents(300), week.totalThen)
        assertEquals(Cents(270), week.totalNow)
        assertEquals(Cents(-30), week.change)
        assertEquals(-10, week.changePercent)
        assertEquals(Cents(270), week.lowestTotal)
        assertTrue(week.isNewLow)

        val year = stats[Period.YEAR]!!
        assertEquals(0, year.comparableItems)
        assertNull(year.change)
    }

    @Test fun quantitiesCountThenAndNow() {
        val histories = mapOf("A" to listOf(point(30, 200), point(3, 180)), "B" to listOf(point(30, 100), point(1, 90)))
        val stats = BasketStatistics.compute(histories, NOW, counts = mapOf("A" to 6))
        assertEquals(Cents(6 * 180 + 90), stats.currentTotal)
        assertEquals(2, stats.items)
        assertEquals(7, stats.pieces)
        val week = stats[Period.WEEK]!!
        assertEquals(Cents(6 * 200 + 100), week.totalThen)
        assertEquals(Cents(-130), week.change)
        assertEquals(Cents(6 * 180 + 90), week.lowestTotal)
    }

    @Test fun lowestTotalIsTheMinimumOverThePeriod() {
        // A gets cheaper, then B gets dearer: the basket was cheapest in between
        val histories = mapOf(
            "A" to listOf(point(30, 200), point(3, 180)),
            "B" to listOf(point(30, 100), point(1, 120)),
        )
        val week = BasketStatistics.compute(histories, NOW)[Period.WEEK]!!
        assertTrue(week.wholeBasket)
        assertEquals(Cents(300), week.totalThen)
        assertEquals(Cents(300), week.totalNow)
        assertEquals(Cents(0), week.change)
        assertEquals(Cents(280), week.lowestTotal)
        assertFalse(week.isNewLow)
    }

    @Test fun unavailableItemsAreLeftOut() {
        val histories = mapOf(
            "A" to listOf(point(30, 200)),
            "B" to listOf(point(30, 100), point(1, 100, available = false)),
        )
        val stats = BasketStatistics.compute(histories, NOW)
        assertEquals(Cents(200), stats.currentTotal)
        assertEquals(1, stats[Period.WEEK]!!.comparableItems)
    }
}
