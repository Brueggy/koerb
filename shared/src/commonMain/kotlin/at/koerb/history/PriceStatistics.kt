package at.koerb.history

import at.koerb.model.Cents
import at.koerb.refresh.RefreshPolicy
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.TimeZone
import kotlinx.datetime.minus
import kotlin.time.Instant

/**
 * From [at] on, the product cost [price] (until the next point). [available] = false: not purchasable.
 * [known] = false starts a stretch without data, e.g. between the end of an imported archive and Körb's own
 * first price; such a point is never purchasable and is never used as a price.
 */
data class PricePoint(val at: Instant, val price: Cents, val available: Boolean = true, val known: Boolean = true)

/** Comparison periods, counted back from now in calendar terms (Vienna time). */
enum class Period(val label: String, val sinceText: String, private val amount: Int, private val unit: DateTimeUnit) {
    WEEK("Woche", "seit einer Woche", 7, DateTimeUnit.DAY),
    MONTH("Monat", "seit einem Monat", 1, DateTimeUnit.MONTH),
    YEAR("Jahr", "seit einem Jahr", 1, DateTimeUnit.YEAR),
    ;

    fun startBefore(now: Instant, zone: TimeZone = RefreshPolicy.ZONE): Instant = now.minus(amount, unit, zone)
}

data class PeriodStats(
    val period: Period,
    /** Price in effect one period ago; null if the history doesn't reach back that far. */
    val priceThen: Cents?,
    /** Current price minus [priceThen]; negative = cheaper now. */
    val change: Cents?,
    /** Lowest purchasable price within the period, now included. */
    val lowest: Cents?,
    /** The history covers the whole period without gaps; if false, [lowest] only covers the known part. */
    val fullPeriod: Boolean,
    /** The current price is below every earlier price in the period (needs at least one earlier price). */
    val isNewLow: Boolean,
    /** Part of the period has no data (see [PriceStats.gap]). */
    val hasGap: Boolean = false,
) {
    /** Change in percent of [priceThen], rounded; null without a comparison. */
    val changePercent: Int?
        get() {
            val then = priceThen?.value ?: return null
            val diff = change?.value ?: return null
            if (then == 0L) return null
            return kotlin.math.round(diff * 100.0 / then).toInt()
        }
}

data class PriceHeadline(val text: String, val cheaper: Boolean)

data class PriceStats(
    /** Current purchasable price; null if unavailable or never seen. */
    val current: Cents?,
    val trackedSince: Instant?,
    val periods: List<PeriodStats>,
    /** The newest stretch without data (start, end), if any. */
    val gap: Pair<Instant, Instant>? = null,
) {
    operator fun get(period: Period): PeriodStats? = periods.firstOrNull { it.period == period }

    /** Longest *fully covered* period in which today's price is a new low, e.g. "seit einem Jahr". */
    val newLow: Period?
        get() = periods.filter { it.fullPeriod && it.isNewLow }.maxByOrNull { it.period.ordinal }?.period

    /** The most telling thing in one line: a new low, else the change over the shortest period that has one. */
    val headline: PriceHeadline?
        get() {
            newLow?.let { return PriceHeadline("⬇ Tiefstpreis ${it.sinceText}", cheaper = true) }
            val changed = periods.filter { it.change != null && it.change.value != 0L }.minByOrNull { it.period.ordinal } ?: return null
            return PriceHeadline("${changed.change!!.formatChange()} ${changed.period.sinceText}", cheaper = changed.change.value < 0)
        }

    companion object {
        val EMPTY = PriceStats(current = null, trackedSince = null, periods = emptyList())
    }
}

/**
 * Week / month / year comparison and lowest price, from the app's own price history.
 * Pure: the history is a list of change points (the database only stores a row when something changes).
 */
object PriceStatistics {

    fun compute(
        points: List<PricePoint>,
        now: Instant,
        periods: List<Period> = Period.entries,
        zone: TimeZone = RefreshPolicy.ZONE,
    ): PriceStats {
        val history = points.filter { it.at <= now }.sortedBy { it.at }
        if (history.isEmpty()) return PriceStats.EMPTY
        val latest = history.last()
        val current = latest.price.takeIf { latest.available && latest.known }

        val stats = periods.map { period ->
            val start = period.startBefore(now, zone)
            // the stretch that was running at `start` counts towards the period, as do all later ones
            val inEffectAtStart = history.lastOrNull { it.at <= start }
            val window = listOfNotNull(inEffectAtStart) + history.filter { it.at > start }
            val hasGap = window.any { !it.known }
            val fullPeriod = history.first().at <= start && !hasGap
            val purchasable = window.filter { it.available && it.known }
            // unavailable at `start`: the last price before counts, unless the history has a gap there
            val priceThen = history.lastOrNull { it.at <= start && (it.available || !it.known) }?.takeIf { it.known }?.price
            val earlier = purchasable.filter { it !== latest }

            PeriodStats(
                period = period,
                priceThen = priceThen,
                change = if (current != null && priceThen != null) current - priceThen else null,
                lowest = purchasable.minOfOrNull { it.price },
                fullPeriod = fullPeriod,
                isNewLow = current != null && earlier.isNotEmpty() && current < earlier.minOf { it.price },
                hasGap = hasGap,
            )
        }
        val gap = history.indices.lastOrNull { !history[it].known }?.let { i ->
            history[i].at to (history.getOrNull(i + 1)?.at ?: now)
        }
        return PriceStats(current = current, trackedSince = history.first().at, periods = stats, gap = gap)
    }
}

data class BasketPeriodStats(
    val period: Period,
    /** Items that had a purchasable price one period ago *and* have one now; only these are compared. */
    val comparableItems: Int,
    /** Sum of the comparable items' prices one period ago. */
    val totalThen: Cents?,
    /** Sum of the same items' prices now. */
    val totalNow: Cents?,
    /** Lowest sum of the same items at any point in the period, now included. */
    val lowestTotal: Cents?,
    /** Every basket item is comparable, i.e. the totals describe the whole basket. */
    val wholeBasket: Boolean,
    /** The current sum is below every earlier sum of the same items in the period. */
    val isNewLow: Boolean,
) {
    val change: Cents? get() = if (totalNow != null && totalThen != null) totalNow - totalThen else null

    val changePercent: Int?
        get() {
            val then = totalThen?.value ?: return null
            val diff = change?.value ?: return null
            if (then == 0L) return null
            return kotlin.math.round(diff * 100.0 / then).toInt()
        }
}

data class BasketStats(
    /** Sum of all purchasable basket items now. */
    val currentTotal: Cents?,
    val items: Int,
    val periods: List<BasketPeriodStats>,
    /** Items times their quantities. */
    val pieces: Int = items,
) {
    operator fun get(period: Period): BasketPeriodStats? = periods.firstOrNull { it.period == period }

    companion object {
        val EMPTY = BasketStats(currentTotal = null, items = 0, periods = emptyList())
    }
}

/**
 * The same comparison for a basket of goods, like a small price index: for each period the basket is
 * compared only over the items that already had a price back then, so adding a product doesn't look like
 * a price rise. The basket's lowest total is the minimum of that fixed set's sum over the period.
 * Every sum uses today's quantities, then and now, so changing a quantity doesn't look like a price change either.
 */
object BasketStatistics {

    fun compute(
        histories: Map<String, List<PricePoint>>,
        now: Instant,
        /** By product key; 1 where missing. */
        counts: Map<String, Int> = emptyMap(),
        periods: List<Period> = Period.entries,
        zone: TimeZone = RefreshPolicy.ZONE,
    ): BasketStats {
        fun count(key: String) = counts[key] ?: 1
        val sorted = histories.mapValues { (_, points) -> points.filter { it.at <= now }.sortedBy { it.at } }
            .filterValues { it.isNotEmpty() }
        if (sorted.isEmpty()) return BasketStats.EMPTY

        val purchasableNow = sorted.filterValues { it.last().available && it.last().known }
        val currentTotal = purchasableNow.takeIf { it.isNotEmpty() }?.let { items -> Cents(items.entries.sumOf { (key, points) -> points.last().price.value * count(key) }) }

        val stats = periods.map { period ->
            val start = period.startBefore(now, zone)
            val comparable = purchasableNow.filterValues { points ->
                val atStart = points.lastOrNull { it.at <= start }
                atStart != null && atStart.available && atStart.known && points.none { !it.known && it.at > start }
            }
            if (comparable.isEmpty()) {
                return@map BasketPeriodStats(period, 0, null, null, null, wholeBasket = false, isNewLow = false)
            }
            // evaluate the fixed set's total at the start and after every change inside the period;
            // an item that was briefly unavailable keeps its last price (unavailable rows carry it)
            val times = (listOf(start) + comparable.values.flatten().map { it.at }.filter { it > start }).distinct().sorted()
            val totals = times.map { t -> comparable.entries.sumOf { (key, points) -> points.last { it.at <= t }.price.value * count(key) } }
            val totalNow = totals.last()
            BasketPeriodStats(
                period = period,
                comparableItems = comparable.size,
                totalThen = Cents(totals.first()),
                totalNow = Cents(totalNow),
                lowestTotal = Cents(totals.min()),
                wholeBasket = comparable.size == sorted.size,
                isNewLow = totals.size > 1 && totalNow < totals.dropLast(1).min(),
            )
        }
        return BasketStats(currentTotal = currentTotal, items = sorted.size, periods = stats, pieces = sorted.keys.sumOf(::count))
    }
}

/** "-€ 0,20" style is hard to read; this gives "−0,20 €" / "+0,10 €" / "±0". */
fun Cents.formatChange(): String {
    if (value == 0L) return "±0"
    val sign = if (value < 0) "−" else "+"
    val absolute = kotlin.math.abs(value)
    return "$sign${absolute / 100},${(absolute % 100).toString().padStart(2, '0')} €"
}
