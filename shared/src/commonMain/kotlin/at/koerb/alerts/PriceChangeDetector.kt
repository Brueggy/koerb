package at.koerb.alerts

import at.koerb.history.Period
import at.koerb.model.Cents
import at.koerb.model.Chain

/** Per basket item: what the user wants to hear about. */
enum class AlertMode {
    /** Drops, rises, availability. Default. */
    ANY_CHANGE,

    /** Only drops (and target reached). */
    DROPS_ONLY,

    /** Only when the price falls to or below the target price. */
    BELOW_TARGET,
}

/** The comparable part of an observation. Price is the unconditional single-unit price. */
data class PriceSnapshot(
    val price: Cents,
    val regularPrice: Cents? = null,
    val promoText: String? = null,
    val available: Boolean = true,
)

data class WatchedItem(
    val productKey: String,
    val productName: String,
    val chain: Chain,
    val mode: AlertMode = AlertMode.ANY_CHANGE,
    val targetPrice: Cents? = null,
)

sealed interface PriceEvent {
    val item: WatchedItem

    data class Dropped(
        override val item: WatchedItem,
        val old: Cents,
        val new: Cents,
        val promoText: String?,
        /** Set by the refresher when the new price is the lowest for a whole week / month / year. */
        val newLow: Period? = null,
    ) : PriceEvent
    data class Rose(override val item: WatchedItem, val old: Cents, val new: Cents) : PriceEvent
    data class TargetReached(override val item: WatchedItem, val new: Cents, val target: Cents) : PriceEvent
    data class Unavailable(override val item: WatchedItem) : PriceEvent
    data class BackAvailable(override val item: WatchedItem, val new: Cents) : PriceEvent
}

/**
 * Pure decision logic: compares the last known snapshot with the new one. No I/O, fully unit-tested.
 * See PLAN.md §6 for the rules.
 */
class PriceChangeDetector(private val missesBeforeUnavailable: Int = 2) {

    /**
     * @param previous last stored snapshot, null if the item was never priced (then nothing is reported).
     * @param current new snapshot, null if the shop didn't return the product this time.
     * @param consecutiveMisses misses in a row *including* this one (only relevant when [current] is null).
     */
    fun detect(item: WatchedItem, previous: PriceSnapshot?, current: PriceSnapshot?, consecutiveMisses: Int = 0): List<PriceEvent> {
        if (previous == null) return emptyList()
        val wantsAvailability = item.mode == AlertMode.ANY_CHANGE

        if (current == null) {
            val justBecameMissing = previous.available && consecutiveMisses == missesBeforeUnavailable
            return if (wantsAvailability && justBecameMissing) listOf(PriceEvent.Unavailable(item)) else emptyList()
        }
        if (!current.available) {
            return if (wantsAvailability && previous.available) listOf(PriceEvent.Unavailable(item)) else emptyList()
        }
        if (!previous.available) {
            return if (wantsAvailability) listOf(PriceEvent.BackAvailable(item, current.price)) else emptyList()
        }

        val old = previous.price
        val new = current.price
        val target = item.targetPrice
        val crossedTarget = target != null && new <= target && old > target

        return when {
            crossedTarget -> listOf(PriceEvent.TargetReached(item, new, target!!))
            item.mode == AlertMode.BELOW_TARGET -> emptyList()
            new < old -> listOf(PriceEvent.Dropped(item, old, new, current.promoText))
            new > old && item.mode == AlertMode.ANY_CHANGE -> listOf(PriceEvent.Rose(item, old, new))
            else -> emptyList()
        }
    }
}
