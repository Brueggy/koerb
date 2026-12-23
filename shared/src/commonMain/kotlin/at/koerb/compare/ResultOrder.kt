package at.koerb.compare

import at.koerb.ChainSearchResult
import at.koerb.model.Chain
import at.koerb.model.Offer

/** How the search screen orders its hits. */
enum class ResultOrder(val label: String) {
    /** Chain by chain, closest hits first. */
    MATCH("Passendste zuerst"),
    PRICE("Günstigster Preis"),
    UNIT_PRICE("Günstigster Grundpreis"),
}

/** Part of an [OrderedResults] list: [title] says what its offers have in common, null if that needs no words. */
data class OrderedGroup(val title: String?, val offers: List<Offer>)

/** The hits of all chains in one list, cheapest first, and the chains that are missing from it. */
data class OrderedResults(val groups: List<OrderedGroup>, val failed: Map<Chain, String>)

/**
 * One list across all chains except [hidden], cheapest first. Multi-buy deals count with their price per item, as in
 * the comparison. Only exact hits compete: the similar ones of chains without an exact hit come after them, or the
 * cheapest entry could be another product.
 */
fun List<ChainSearchResult>.cheapestFirst(order: ResultOrder, hidden: Set<Chain> = emptySet()): OrderedResults {
    val shown = filter { it.chain !in hidden }
    val exact = shown.flatMap { it.offers }
    val similar = shown.filter { it.offers.isEmpty() }.flatMap { it.similar }
    val groups = when (order) {
        ResultOrder.UNIT_PRICE -> byUnitPrice(exact)
        else -> listOf(OrderedGroup(null, byPrice(exact)))
    } + OrderedGroup("Kein genauer Treffer, aber ähnlich", if (order == ResultOrder.UNIT_PRICE) byUnitPrice(similar).flatMap { it.offers } else byPrice(similar))
    return OrderedResults(
        groups = groups.filter { it.offers.isNotEmpty() },
        failed = mapNotNull { result -> result.error?.let { result.chain to it } }.toMap(),
    )
}

/**
 * Chains to show closed at first: they only have similar products while another chain has the one that was searched for.
 * Three other Monster cans at SPAR look like wrong answers next to the right one at BILLA.
 */
fun List<ChainSearchResult>.closedAtFirst(): Set<Chain> =
    if (none { it.offers.isNotEmpty() }) {
        emptySet()
    } else {
        filter { it.offers.isEmpty() && it.similar.isNotEmpty() }.map { it.chain }.toSet()
    }

private fun byPrice(offers: List<Offer>): List<Offer> =
    offers.map { it to it.bestItemPrice.value }.sortedWith(compareBy({ !it.first.available }, { it.second })).map { it.first }

/** A price per litre can't be compared with one per kilo: each basis is a group, the most common one first. */
private fun byUnitPrice(offers: List<Offer>): List<OrderedGroup> {
    val priced = offers.map { it to it.bestUnitPrice }
    val byBasis = priced.filter { it.second != null }.groupBy { it.second!!.basis }.entries.sortedByDescending { it.value.size }
    val unknown = priced.filter { it.second == null }.map { it.first }
    val single = byBasis.size == 1 && unknown.isEmpty()
    return byBasis.map { (basis, entries) ->
        OrderedGroup(
            "Preis je $basis".takeUnless { single },
            entries.sortedWith(compareBy({ !it.first.available }, { it.second!!.price.value }, { it.first.bestItemPrice.value })).map { it.first },
        )
    } + OrderedGroup("Ohne Grundpreis", byPrice(unknown))
}
