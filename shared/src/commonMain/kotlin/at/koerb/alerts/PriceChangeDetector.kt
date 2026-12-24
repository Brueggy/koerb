package at.koerb.alerts

import at.koerb.history.Period
import at.koerb.model.Cents
import at.koerb.model.Chain
import at.koerb.model.MultiBuy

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
) {
    val multiBuy: MultiBuy? get() = MultiBuy.parse(promoText, price)

    /** Per item with the multi-buy deal, if there is one. Only the price alarm counts deals; drops and rises don't. */
    val bestItemPrice: Cents get() = multiBuy?.pricePerItem ?: price
}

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
    data class Rose(
        override val item: WatchedItem,
        val old: Cents,
        val new: Cents,
        /** Set by the refresher when an offer has ended and [new] is the normal price. */
        val offerOver: Boolean = false,
    ) : PriceEvent
    data class TargetReached(
        override val item: WatchedItem,
        /** Per item. */
        val new: Cents,
        val target: Cents,
        /** Set when only this multi-buy deal reaches the target, not the single price. */
        val deal: MultiBuy? = null,
    ) : PriceEvent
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
        val target = item.targetPrice
        fun reached(snapshot: PriceSnapshot) = target != null && snapshot.bestItemPrice <= target
        val targetEvent = if (target != null && reached(current)) {
            PriceEvent.TargetReached(item, current.bestItemPrice, target, current.multiBuy?.takeIf { current.price > target || it.singlePriceUnknown })
        } else {
            null
        }

        if (!previous.available) {
            if (targetEvent != null) return listOf(targetEvent) // back, and cheap enough
            return if (wantsAvailability) listOf(PriceEvent.BackAvailable(item, current.price)) else emptyList()
        }

        val old = previous.price
        val new = current.price

        return when {
            targetEvent != null && !reached(previous) -> listOf(targetEvent)
            item.mode == AlertMode.BELOW_TARGET -> emptyList()
            new < old -> listOf(PriceEvent.Dropped(item, old, new, current.promoText))
            new > old && item.mode == AlertMode.ANY_CHANGE -> listOf(PriceEvent.Rose(item, old, new))
            else -> emptyList()
        }
    }
}
