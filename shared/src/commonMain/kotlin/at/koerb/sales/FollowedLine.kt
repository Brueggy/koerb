package at.koerb.sales

import at.koerb.model.Offer
import at.koerb.refresh.RefreshPolicy
import kotlin.time.Instant

data class SaleOffer(val offer: Offer, val firstSeenAt: Instant)

/** A followed brand or store with what its last successful check found. */
data class FollowedLine(
    val line: SaleLine,
    val firstCheckedAt: Instant? = null,
    val lastCheckedAt: Instant? = null,
    /** How many products of the brand the last check saw, on sale or not; for a whole store, those in its list. */
    val products: Int = 0,
    /** False if there are more products than Körb goes through. */
    val complete: Boolean = true,
    /** Why the newest check failed; the sales are then those of [lastCheckedAt]. */
    val error: String? = null,
    val sales: List<SaleOffer> = emptyList(),
) {
    /** Biggest reduction first, those without a known one last. */
    val current: List<SaleOffer> = sales.filter { it.offer.available }
        .sortedWith(compareByDescending<SaleOffer> { it.offer.discountPercent ?: 0 }.thenBy { it.offer.product.name })

    /** Announced, but not in the shops yet. */
    val upcoming: List<SaleOffer> = sales.filter { !it.offer.available }.sortedBy { it.offer.product.name }

    /** Appeared on the day of the last check. Nothing is new on the first check, when everything would be. */
    fun isNew(sale: SaleOffer): Boolean {
        val first = firstCheckedAt ?: return false
        val last = lastCheckedAt ?: return false
        return sale.offer.available && sale.firstSeenAt > first && sale.firstSeenAt >= RefreshPolicy.refreshDayStart(last)
    }

    /** "12 von 87 Produkten in Aktion, im Schnitt −23 %, bis −40 %"; for a whole store "312 Aktionen, im Schnitt …" */
    fun summary(): String {
        if (lastCheckedAt == null) return "Noch nicht geprüft"
        if (products == 0 && !line.wholeStore) return "Keine Produkte dieser Marke gefunden"
        val percents = current.mapNotNull { it.offer.discountPercent }
        val reduced = when (percents.size) {
            0 -> ""
            1 -> ", −${percents.single()} %"
            else -> ", im Schnitt −${(percents.sum() + percents.size / 2) / percents.size} %, bis −${percents.max()} %"
        }
        val soon = if (upcoming.isEmpty()) "" else ", ${upcoming.size} ${if (upcoming.size == 1) "startet" else "starten"} bald"
        if (line.wholeStore) {
            val count = when (current.size) {
                0 -> "Derzeit keine Aktionen"
                1 -> "1 Aktion"
                else -> "${current.size} Aktionen"
            }
            return count + reduced + soon
        }
        val seen = "$products ${if (products == 1) "Produkt" else "Produkten"}"
        return (if (current.isEmpty()) "Derzeit nichts von $seen in Aktion" else "${current.size} von $seen in Aktion") + reduced + soon
    }
}
