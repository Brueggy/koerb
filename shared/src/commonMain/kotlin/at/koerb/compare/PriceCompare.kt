package at.koerb.compare

import at.koerb.SearchService
import at.koerb.model.Cents
import at.koerb.model.Chain
import at.koerb.model.Offer
import at.koerb.model.Product
import at.koerb.model.Quantity
import at.koerb.scan.ProductMatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Another chain's offer for the same product. */
data class SameProductMatch(
    val offer: Offer,
    val sameGtin: Boolean,
    /** null = a size is unknown on one side. */
    val sameSize: Boolean?,
    /** Same brand and every product word, nothing else: as sure as Körb can be without a barcode. */
    val certain: Boolean,
    /** The reference's pack size, to compare another size fairly. */
    val referenceQuantity: Quantity? = null,
) {
    /** The single price, converted to the reference's amount when the pack size differs. */
    val comparablePrice: Cents get() = convert(offer.price)

    /** Same with the multi-buy deal. */
    val comparableItemPrice: Cents get() = convert(offer.bestItemPrice)

    /** True when [comparablePrice] isn't what the shelf says. */
    val isConverted: Boolean get() = comparablePrice != offer.price

    private fun convert(price: Cents): Cents {
        // same barcode = same pack, whatever the two shops write as its size
        if (sameSize != false || sameGtin) return price
        return referenceQuantity?.let { offer.product.quantity?.priceFor(it, price) } ?: price
    }
}

/**
 * Finds the same product (same brand, same variant, preferably the same size) among another chain's hits.
 * Stricter than the scan's [ProductMatcher]: "Coca Cola Zero" never matches Pepsi Zero, Coca Cola Light or
 * Coca Cola Zero Lemon (that one only as an unsure guess when nothing better exists). Pure.
 */
object SameProduct {
    private val generic get() = Words.generic

    private fun words(text: String) = Words.meaningful(text).filter { it !in generic }

    fun find(reference: Product, candidates: List<Offer>): SameProductMatch? =
        candidates.mapNotNull { judge(reference, it) }.minWithOrNull(
            compareBy<Judged> { it.tier }.thenBy { it.extra }.thenBy { it.missing }
                .thenBy { !it.match.offer.available }.thenBy { it.match.comparablePrice.value },
        )?.match

    private data class Judged(val match: SameProductMatch, val tier: Int, val extra: Int, val missing: Int)

    private fun judge(reference: Product, offer: Offer): Judged? {
        val candidate = offer.product
        val sameSize = ProductMatcher.sameSize(reference.quantity, candidate.quantity)
        val refGtin = reference.gtin
        if (refGtin != null && candidate.gtin != null &&
            ProductMatcher.normalizeGtin(refGtin) == ProductMatcher.normalizeGtin(candidate.gtin)
        ) {
            return Judged(SameProductMatch(offer, sameGtin = true, sameSize = sameSize, certain = true, reference.quantity), 0, 0, 0)
        }

        val refWords = words(SearchTerms.searchText(reference))
        val candWords = words(SearchTerms.searchText(candidate))
        val brandWords = reference.brand?.let(::words).orEmpty().distinct()
        // same brand: every brand word turns up in the candidate
        if (brandWords.isNotEmpty() && !brandWords.all { Words.matchesAny(it, candWords) }) return null
        val core = refWords.filter { it !in brandWords }.distinct()
        if (refWords.isEmpty() || (brandWords.isEmpty() && core.isEmpty())) return null

        val missing = core.count { !Words.matchesAny(it, candWords) }
        // words the candidate has on top, counting repeats ("Zero Zero" is the caffeine-free one)
        val extra = candWords.groupingBy { it }.eachCount().entries.sumOf { (word, count) ->
            if (brandWords.any { Words.matches(it, word) }) return@sumOf 0 // "Coca-Cola … Cola Zero" (dm)
            val inReference = refWords.count { Words.matches(it, word) || Words.matches(word, it) }
            (count - inReference).coerceAtLeast(0)
        }

        val certain = missing == 0 && extra == 0
        val unsure = (missing == 0 && extra == 1) || (missing == 1 && core.size >= 2 && extra == 0)
        val tier = when {
            certain && sameSize != false -> 1
            unsure && sameSize == true -> 2
            certain -> 3 // same product, other pack size
            else -> return null
        }
        return Judged(SameProductMatch(offer, sameGtin = false, sameSize = sameSize, certain = certain, reference.quantity), tier, extra, missing)
    }

    /** What to search for in the other chains: brand and product words, without sizes and packaging. */
    fun searchQuery(product: Product): String {
        val raw = (listOfNotNull(product.brand) + product.name).joinToString(" ").split(Regex("""[\s,]+"""))
        val kept = raw.filter { token ->
            val folded = Words.all(token)
            folded.isNotEmpty() && folded.none { it.any(Char::isDigit) || it in generic }
        }
        return kept.distinctBy { Words.normalize(it) }.take(6).joinToString(" ").ifBlank { product.name }
    }
}

data class ChainPrice(val chain: Chain, val match: SameProductMatch?, val error: String?)

/** One product's price in every chain, cheapest first (like a price comparison site). */
data class ProductComparison(val reference: Offer, val chains: List<ChainPrice>) {
    /** Only offers you can buy today: not one that starts next week or is sold out. */
    val cheapest: ChainPrice? get() = chains.firstOrNull { it.match?.offer?.available == true }

    /** Chains to mark as cheapest: several on a tie, none when only one chain sells it (nothing to compare with). */
    val winners: Set<Chain>
        get() {
            val today = chains.filter { it.match?.offer?.available == true }
            if (today.size < 2) return emptySet()
            val byUnit = comparableByUnit(chains.filter { it.match != null })
            val best = today.minOf { cost(it.match!!, byUnit) }
            return today.filter { cost(it.match!!, byUnit) == best }.mapTo(LinkedHashSet()) { it.chain }
        }

    /** Every chain that sells it today asks the same. */
    val samePriceEverywhere: Boolean get() = winners.size == chains.count { it.match?.offer?.available == true } && winners.isNotEmpty()

    companion object {
        /** Every match has a Grundpreis on the same basis. */
        private fun comparableByUnit(found: List<ChainPrice>): Boolean {
            val units = found.map { it.match!!.offer.bestUnitPrice }
            return units.isNotEmpty() && units.all { it != null } && units.mapTo(HashSet()) { it!!.basis }.size == 1
        }

        private fun cost(match: SameProductMatch, byUnit: Boolean): Long =
            if (byUnit) match.offer.bestUnitPrice!!.price.value else match.comparableItemPrice.value

        /**
         * Orders found chains by what one item costs with any multi-buy deal (1+1, ab 2 Stk), per Grundpreis when
         * every match has one on the same basis (so a bigger pack isn't penalised), otherwise per item (another
         * pack size converted to the reference's). Offers that can't be bought today come after the others, and
         * chains without a match go last.
         */
        fun sorted(reference: Offer, chains: List<ChainPrice>): ProductComparison {
            val found = chains.filter { it.match != null }
            val byUnit = comparableByUnit(found)
            val ordered = found.sortedWith(
                compareBy<ChainPrice> { !it.match!!.offer.available }
                    .thenBy { cost(it.match!!, byUnit) }
                    .thenBy { it.match!!.offer.price.value },
            )
            return ProductComparison(reference, ordered + chains.filter { it.match == null })
        }
    }
}

/** The whole basket at one chain. */
data class ChainBasket(
    val chain: Chain,
    /** Basket item (by product key) -> what it costs at this chain. */
    val found: Map<String, SameProductMatch>,
    /** Not found here, or not on sale today. */
    val missing: List<Product>,
    val error: String?,
) {
    /** One of each item at the normal single price; other pack sizes converted to the basket's. */
    val total: Cents get() = Cents(found.values.sumOf { it.comparablePrice.value })

    /** Per item when you take every multi-buy deal (1+1, ab 2 Stk). */
    val dealTotal: Cents get() = Cents(found.values.sumOf { it.comparableItemPrice.value })
    val deals: Int get() = found.values.count { it.offer.multiBuy != null }

    /** Matches the user should check, because the names differ a little. */
    val uncertain: Int get() = found.values.count { !it.certain }
}

data class BasketComparison(val items: List<Product>, val chains: List<ChainBasket>) {
    /**
     * Chains ordered by how many basket items they have, then by total with multi-buy deals, then without.
     * Chains that miss something are ordered by unsure matches before the total: their totals cover different items.
     */
    val ranked: List<ChainBasket>
        get() = chains.filter { it.found.isNotEmpty() }.sortedWith(
            compareBy<ChainBasket> { it.missing.size }
                .thenBy { if (it.missing.isEmpty()) 0 else it.uncertain }
                .thenBy { it.dealTotal.value }.thenBy { it.total.value },
        )

    /** Cheapest chain that has every item, counting multi-buy deals, if any. */
    val cheapestComplete: ChainBasket? get() = ranked.firstOrNull { it.missing.isEmpty() }

    /** Cheapest chain that has every item when you buy one of each (no multi-buy deals). */
    val cheapestCompleteSingle: ChainBasket?
        get() = chains.filter { it.found.isNotEmpty() && it.missing.isEmpty() }.minByOrNull { it.total.value }

    companion object {
        fun of(items: List<Pair<Product, ProductComparison>>, chains: List<Chain>): BasketComparison =
            BasketComparison(
                items = items.map { it.first },
                chains = chains.map { chain ->
                    val found = LinkedHashMap<String, SameProductMatch>()
                    val missing = mutableListOf<Product>()
                    var error: String? = null
                    for ((product, comparison) in items) {
                        val price = comparison.chains.firstOrNull { it.chain == chain }
                        val match = price?.match
                        if (match != null && match.offer.available) found[product.key.asString()] = match else missing += product
                        if (price?.error != null) error = price.error
                    }
                    ChainBasket(chain, found, missing, error)
                },
            )
    }
}

/** Compares a product, or the whole basket, across every chain in the Bundesland. */
class PriceCompareService(private val search: SearchService) {
    suspend fun compare(reference: Offer): ProductComparison {
        val own = reference.product.key.chain
        val results = search.searchRaw(SameProduct.searchQuery(reference.product), skip = setOf(own))
        val chains = results.map { result ->
            ChainPrice(result.chain, SameProduct.find(reference.product, result.offers), result.error)
        }
        val ownPrice = ChainPrice(own, SameProductMatch(reference, sameGtin = true, sameSize = true, certain = true), null)
        return ProductComparison.sorted(reference, listOf(ownPrice) + chains)
    }

    /** [onProgress] gets (items done, items total). Requests to one chain still wait for each other (PoliteGate). */
    suspend fun compareBasket(items: List<Offer>, onProgress: (Int, Int) -> Unit = { _, _ -> }): BasketComparison = coroutineScope {
        val lock = Mutex()
        var done = 0
        onProgress(0, items.size)
        val compared = items.map { offer ->
            async {
                val comparison = compare(offer)
                lock.withLock { done++; onProgress(done, items.size) }
                offer.product to comparison
            }
        }.awaitAll()
        val chains = compared.flatMap { (_, c) -> c.chains.map { it.chain } }.distinct().sortedBy { it.ordinal }
        BasketComparison.of(compared, chains)
    }
}
