package at.koerb.compare

import at.koerb.SearchService
import at.koerb.model.BaseUnit
import at.koerb.model.Cents
import at.koerb.model.Chain
import at.koerb.model.MultiBuy
import at.koerb.model.Offer
import at.koerb.model.Product
import at.koerb.model.Quantity
import at.koerb.sales.SaleLine
import at.koerb.scan.ProductMatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.ceil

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
    val comparablePrice: Cents get() = regularCostFor(1)

    /** Same with the multi-buy deal. */
    val comparableItemPrice: Cents get() = scaled(1) { Cents(offer.bestItemPrice.value * it) }

    /** What [count] of the reference cost here, with a multi-buy deal as far as that many items reach it. */
    fun costFor(count: Int): Cents = scaled(count, offer::totalFor)

    /** Without any multi-buy deal. */
    fun regularCostFor(count: Int): Cents = scaled(count) { Cents(offer.price.value * it) }

    /** At the deal's price per item, even if [count] items don't reach the deal. */
    fun dealCostFor(count: Int): Cents = minOf(costFor(count), scaled(count) { Cents(offer.bestItemPrice.value * it) })

    /** True when [comparablePrice] isn't what the shelf says. */
    val isConverted: Boolean get() = comparablePrice != offer.price

    /** Both pack sizes are known in the same unit (or it's the same barcode), so [comparablePrice] is for the same amount. */
    val isComparable: Boolean
        get() = sameGtin || sameSize == true || referenceQuantity == null || (sameSize == false && offer.product.quantity?.unit == referenceQuantity.unit)

    /** For the line under the offer: null when the packs are the same, or the reference has no size to compare with. */
    val sizeNote: String?
        get() = when {
            sameGtin || sameSize == true || referenceQuantity == null -> null
            sameSize == false -> "andere Größe"
            else -> "Größe unbekannt"
        }

    /** Grams on one side and quite another number of millilitres on the other. */
    val isOtherKindOfAmount: Boolean get() = !sameGtin && weightAgainstVolume(referenceQuantity, offer.product.quantity)

    /**
     * [total] for as many packs as [count] of the reference need. Another pack size counts by amount: two 250 ml cans
     * for one 500 ml bottle, and half the price of a 1 l bottle.
     */
    private fun scaled(count: Int, total: (packs: Int) -> Cents): Cents {
        val pack = offer.product.quantity
        val wanted = referenceQuantity?.let { it.copy(amount = it.amount * count) }
        // same barcode = same pack, whatever the two shops write as its size
        if (sameSize != false || sameGtin || pack == null || wanted == null || pack.unit != wanted.unit || pack.amount <= 0.0) return total(count)
        val packs = ceil(wanted.amount / pack.amount - 0.001).toInt().coerceAtLeast(1)
        return pack.copy(amount = pack.amount * packs).priceFor(wanted, total(packs)) ?: total(count)
    }
}

/** 230 g and 270 ml: ice cream instead of pralines. Condensed milk is 250 g or 236 ml, so 10 % are fine. */
private fun weightAgainstVolume(a: Quantity?, b: Quantity?): Boolean =
    a != null && b != null && setOf(a.unit, b.unit) == setOf(BaseUnit.GRAM, BaseUnit.MILLILITER) && minOf(a.amount, b.amount) < 0.9 * maxOf(a.amount, b.amount)

/**
 * Finds the same product (same brand, same variant, preferably the same size) among another chain's hits.
 * Stricter than the scan's [ProductMatcher]: "Coca Cola Zero" never matches Pepsi Zero, Coca Cola Light or plain
 * Coca Cola. A name with a word too many or too few is only an unsure guess, when nothing better exists. Pure.
 */
object SameProduct {
    fun find(reference: Product, candidates: List<Offer>, sameCodes: Set<String> = emptySet()): SameProductMatch? {
        val codes = sameCodes + setOfNotNull(reference.gtin?.let(ProductMatcher::normalizeGtin))
        return candidates.mapNotNull { judge(reference, it, codes) }.minWithOrNull(
            compareBy<Judged> { it.tier }.thenBy { it.differences }
                .thenBy { !it.match.offer.available }
                // of two earlier prices, the newer one counts
                .thenByDescending { it.match.offer.scope.rememberedFrom?.toEpochDays() ?: Long.MAX_VALUE }
                .thenBy { it.match.comparablePrice.value },
        )?.match
    }

    /**
     * One match per chain. A sure match with a barcode finds the same barcode in the other chains, even under a vague
     * name: Lidl's "BARILLA Sugo" has the barcode of MPREIS's "Barilla Arrabbiata Sauce".
     */
    fun findAll(reference: Product, candidates: Map<Chain, List<Offer>>): Map<Chain, SameProductMatch?> {
        val first = candidates.mapValues { (_, offers) -> find(reference, offers) }
        val codes = first.values.filterNotNull().filter { it.certain && it.sameSize == true }
            .mapNotNullTo(HashSet()) { it.offer.product.gtin?.let(ProductMatcher::normalizeGtin) }
        return first.mapValues { (chain, match) ->
            if (match?.certain == true || codes.isEmpty()) match else find(reference, candidates.getValue(chain), codes)
        }
    }

    private data class Judged(val match: SameProductMatch, val tier: Int, val differences: Int)

    private fun judge(reference: Product, offer: Offer, codes: Set<String>): Judged? {
        val candidate = offer.product
        val sameSize = ProductMatcher.sameSize(reference.quantity, candidate.quantity)
        if (candidate.gtin != null && ProductMatcher.normalizeGtin(candidate.gtin) in codes) {
            return Judged(SameProductMatch(offer, sameGtin = true, sameSize = sameSize, certain = true, reference.quantity), 0, 0)
        }
        val names = differences(reference, candidate) ?: (if (isAnyKind(reference, candidate)) 2 else return null)
        // nothing but the brand and no size: a "Red Bull" for € 9,99 is a drinking glass
        val differences = if (names == 0 && sameSize == null && ProductName.of(candidate).isOnlyBrand) 1 else names
        val certain = differences == 0 && !weightAgainstVolume(reference.quantity, candidate.quantity)
        val tier = when {
            certain && sameSize == true -> 1
            certain && sameSize == null -> 2
            sameSize == true -> 3
            certain || names == 0 -> 4 // same product, other pack size
            sameSize == null && differences == 1 -> 5
            else -> return null
        }
        return Judged(SameProductMatch(offer, sameGtin = false, sameSize = sameSize, certain = certain, reference.quantity), tier, differences)
    }

    /** "Monster Energy, versch. Sorten": every kind of the brand at one price. */
    private fun isAnyKind(reference: Product, candidate: Product): Boolean {
        val offered = ProductName.of(candidate)
        return offered.severalKinds && offered.isOnlyBrand && commonBrand(ProductName.of(reference), offered)?.foreign == false
    }

    /** 0 = the same name, more = a guess, null = another product. */
    internal fun differences(reference: Product, candidate: Product): Int? {
        val wanted = kindsOf(reference)
        val offered = kindsOf(candidate)
        val best = wanted.flatMap { a -> offered.mapNotNull { b -> differences(a, b) } }.minOrNull() ?: return null
        // "Coca-Cola, Fanta oder Sprite": right, but the user should see that it's a shared offer
        val shared = wanted.size > 1 || offered.size > 1 || (wanted + offered).any { it.severalKinds }
        return if (shared) best + 1 else best
    }

    /** One name, or one for each kind of a shared offer. */
    private fun kindsOf(product: Product): List<ProductName> =
        ProductName.kinds(product.name).map { kind -> ProductName.of(product, kind) }.ifEmpty { listOf(ProductName.of(product)) }

    private fun differences(a: ProductName, b: ProductName): Int? {
        if (a.contradicts(b)) return null
        val brand = commonBrand(a, b) ?: return null
        var left = a.core(brand.leftWords)
        var right = b.core(brand.rightWords)
        // "Ristorante Pizza Salami" and "Ristorante Salami"; two different kinds of thing stay two products
        if (left.none { it in ProductName.KINDS } || right.none { it in ProductName.KINDS }) {
            left = left.filter { it !in ProductName.KINDS }.ifEmpty { left }
            right = right.filter { it !in ProductName.KINDS }.ifEmpty { right }
        }
        if (left.isEmpty() && right.isEmpty() && a.brand.isEmpty() && b.brand.isEmpty()) return null

        val onlySeason = left.all { it in ProductName.SEASONAL } != right.all { it in ProductName.SEASONAL }
        if (onlySeason && a.diet == b.diet) {
            if (a.edition != null && a.edition == b.edition) return 1 // "Winter Edition" and "Winter Edition Pistachio & Berries"
            if (right == ProductName.ANY_EDITION && a.edition != null || left == ProductName.ANY_EDITION && b.edition != null) return 2
        }
        fun List<String>.aloneAgainst(others: List<String>) = filterIndexed { i, word ->
            others.none { Spelling.same(word, it) || partOf(i, this, it) } && !joined(word, others)
        }
        val alone = left.aloneAgainst(right)
        val otherAlone = right.aloneAgainst(left)
        val common = minOf(left.size - alone.size, right.size - otherAlone.size)
        val related = alone.count { word -> otherAlone.any { Spelling.related(word, it) } }
        val missing = alone.count { word -> otherAlone.none { Spelling.related(word, it) } }
        val extra = otherAlone.count { word -> alone.none { Spelling.related(word, it) } }
        if (missing > 0 && extra > 0) return null // another flavour, not a longer name

        val diet = when {
            a.diet == b.diet -> 0
            // some shops say "zero sugar" where others don't, once the rest names the product
            common >= 2 && (a.diet - b.diet) + (b.diet - a.diet) == setOf("zero") -> 1
            else -> return null
        }
        val total = missing + extra + related + diet + (if (brand.foreign) 1 else 0)
        return when {
            total == 0 -> 0
            // "White Edition" is enough to know which one
            a.edition != null && a.edition == b.edition -> 1
            common == 0 -> null // "Coca Cola" and "Coca Cola Cherry"
            total == 1 || total <= common -> total
            else -> null
        }
    }

    /** [word] is two of [others] written together: "Zitronenschnitten", "Zitronen-Schnitten". */
    private fun joined(word: String, others: List<String>): Boolean =
        others.zipWithNext().any { (first, second) -> Spelling.same(first + second, word) }

    /** The word at [index] of [words] and a neighbour, written together, are [whole]. */
    private fun partOf(index: Int, words: List<String>, whole: String): Boolean =
        listOf(index - 1, index).any { i -> i >= 0 && i + 1 < words.size && Spelling.same(words[i] + words[i + 1], whole) }

    private class CommonBrand(val leftWords: List<String>, val rightWords: List<String>, val foreign: Boolean)

    /** The brand both carry, or null for different brands. "Barilla" and "Barilla Classic" are one brand. */
    private fun commonBrand(a: ProductName, b: ProductName): CommonBrand? {
        fun List<String>.allIn(other: List<String>) = isNotEmpty() && all { word -> other.any { Spelling.same(word, it) } }
        return when {
            a.brand.isEmpty() && b.brand.isEmpty() -> CommonBrand(emptyList(), emptyList(), foreign = false)
            a.brand.isNotEmpty() && a.brand.joinToString("") == b.brand.joinToString("") -> CommonBrand(a.brand, b.brand, foreign = false)
            b.brand.isNotEmpty() && a.brand.allIn(b.brand) -> CommonBrand(a.brand, a.brand, foreign = false)
            a.brand.isNotEmpty() && b.brand.allIn(a.brand) -> CommonBrand(b.brand, b.brand, foreign = false)
            // HOFER sells "Fanta Orange" under the brand COCA-COLA
            a.brand.allIn(b.wholeName) -> CommonBrand(a.brand, a.brand + b.brand, foreign = b.brand.isNotEmpty())
            b.brand.allIn(a.wholeName) -> CommonBrand(b.brand + a.brand, b.brand, foreign = a.brand.isNotEmpty())
            else -> null
        }
    }

    /** What to search for in the other chains: brand and product words, without sizes, packaging and filler words. */
    fun searchQuery(product: Product): String {
        val raw = (listOfNotNull(product.brand) + product.name).joinToString(" ").split(Regex("""[\s,*]+"""))
        val kept = raw.filter { token ->
            val folded = Words.all(token)
            folded.isNotEmpty() && folded.none { it.any(Char::isDigit) } && folded.any { it !in Words.generic && it !in ProductName.NEUTRAL }
        }
        return kept.distinctBy { Words.normalize(it) }.take(6).joinToString(" ").ifBlank { product.name }
    }

    /**
     * Whether the brand alone could find more: after an empty answer, or one with other products of the brand. A shop
     * that sent only other brands (Hofer and dm answer to every single word) doesn't sell it.
     */
    fun worthAskingAgain(reference: Product, answer: List<Offer>): Boolean {
        if (answer.isEmpty()) return true
        val wanted = ProductName.of(reference)
        return find(reference, answer) == null && answer.any { commonBrand(wanted, ProductName.of(it.product))?.foreign == false }
    }

    /**
     * A second try in the chains that found nothing: only the brand, because "Monster Ultra Fantasy Ruby Red" is
     * just "Monster Ruby Red" elsewhere. None for store brands, which other chains don't sell.
     */
    fun brandQuery(product: Product, chain: Chain): String? {
        val brand = product.brand?.takeUnless { it.any(Char::isDigit) } ?: return null
        if (SaleLine.isStoreBrand(product.key.chain, brand)) return null
        val query = KnownNames.wholeRange(chain, Words.all(SearchTerms.searchText(product))) ?: searchQuery(product.copy(name = brand))
        return query.takeIf { it.isNotBlank() && Words.normalize(it) != Words.normalize(searchQuery(product)) }
    }
}

/** "am günstigsten bei BILLA" in words, for the line under a product's name. */
internal fun whereCheapest(winners: Set<Chain>, sellers: List<Chain>): String? = when {
    winners.isNotEmpty() && winners.size == sellers.size -> "bei ${namesOf(winners)} gleich teuer"
    winners.isNotEmpty() -> "am günstigsten bei ${namesOf(winners)}"
    sellers.size == 1 -> "nur bei ${sellers.single().displayName} gefunden"
    else -> null
}

data class ChainPrice(val chain: Chain, val match: SameProductMatch?, val error: String?)

/** One product's price in every chain, cheapest first (like a price comparison site). */
data class ProductComparison(val reference: Offer, val chains: List<ChainPrice>) {
    /** Only offers you can buy today: not one that starts next week or is sold out. */
    val cheapest: ChainPrice? get() = chains.firstOrNull { it.match?.offer?.available == true }

    /** Chains to mark as cheapest: several on a tie, none when only one chain sells it (nothing to compare with). */
    val winners: Set<Chain>
        get() {
            val believable = believable(chains)
            val today = believable.filter { it.match?.offer?.available == true }
            if (today.size < 2) return emptySet()
            val byUnit = comparableByUnit(believable)
            val best = today.minOf { cost(it.match!!, byUnit) }
            return today.filter { cost(it.match!!, byUnit) == best }.mapTo(LinkedHashSet()) { it.chain }
        }

    /** Every chain that sells it today asks the same. */
    val samePriceEverywhere: Boolean get() = winners.size == chains.count { it.match?.offer?.available == true } && winners.isNotEmpty()

    /** Where to buy it, for the line under its name; null when nobody sells it today. */
    val summary: String?
        get() {
            val sellers = chains.filter { it.match?.offer?.available == true }.map { it.chain }
            return whereCheapest(winners, sellers)
        }

    companion object {
        /**
         * Without a size on both sides, a price below two thirds of the others usually belongs to a smaller pack: HOFER's
         * "Coca-Cola Zero" for € 1,49 next to six bottles for € 7,44. Such a match is listed last and never the cheapest.
         */
        private fun believable(chains: List<ChainPrice>): List<ChainPrice> {
            val found = chains.filter { it.match != null }
            val known = found.filter { it.match!!.isComparable }.minOfOrNull { it.match!!.comparableItemPrice.value } ?: return found
            return found.filter { price ->
                val match = price.match!!
                match.isComparable || (!match.isOtherKindOfAmount && match.comparableItemPrice.value * 3 >= known * 2)
            }
        }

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
            val believable = believable(found)
            val byUnit = comparableByUnit(believable)
            val ordered = found.sortedWith(
                compareBy<ChainPrice> { !it.match!!.offer.available }
                    .thenBy { it !in believable }
                    .thenBy { cost(it.match!!, byUnit && it in believable) }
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
    /** How many the user wants, by product key; 1 where missing. */
    val counts: Map<String, Int> = emptyMap(),
) {
    fun count(productKey: String): Int = counts[productKey] ?: 1

    /** What the basket costs here: the wanted quantities, with every multi-buy deal they reach; other pack sizes converted. */
    val total: Cents get() = sum { match, count -> match.costFor(count) }

    /** Without any multi-buy deal. */
    val regularTotal: Cents get() = sum { match, count -> match.regularCostFor(count) }

    /** The same amount if you buy enough to get every multi-buy deal (1+1, ab 2 Stk). */
    val dealTotal: Cents get() = sum { match, count -> match.dealCostFor(count) }

    /** Items whose quantity gets a multi-buy deal. */
    val dealsUsed: Int get() = found.count { (key, match) -> match.costFor(count(key)) < match.regularCostFor(count(key)) }

    /** Items that would get cheaper with a bigger quantity. */
    val dealsOpen: List<Offer>
        get() = found.filter { (key, match) -> match.dealCostFor(count(key)) < match.costFor(count(key)) }.values.map { it.offer }

    private fun sum(cost: (SameProductMatch, Int) -> Cents) = Cents(found.entries.sumOf { (key, match) -> cost(match, count(key)).value })

    /** Products that aren't on offer now, at the normal price the shop named earlier. */
    val atNormalPrice: Int get() = found.values.count { it.offer.isNormalPrice }

    /** Products that the shop doesn't show, at the price in the user's photo of a receipt or label. */
    val fromPhotos: Int get() = found.values.count { it.offer.isFromPhoto }

    /** Matches the user should check, because the names differ a little. */
    val uncertain: Int get() = found.values.count { !it.certain }
}

data class BasketComparison(val items: List<Product>, val chains: List<ChainBasket>, val counts: Map<String, Int> = emptyMap()) {
    /**
     * Chains ordered by how many basket items they have, then by what the wanted quantities cost there.
     * Chains that miss something are ordered by unsure matches before the total: their totals cover different items.
     */
    val ranked: List<ChainBasket>
        get() = chains.filter { it.found.isNotEmpty() }.sortedWith(
            compareBy<ChainBasket> { it.missing.size }
                .thenBy { if (it.missing.isEmpty()) 0 else it.uncertain }
                .thenBy { it.total.value }.thenBy { it.dealTotal.value },
        )

    /** Items times their quantities. */
    val pieces: Int get() = items.sumOf { counts[it.key.asString()] ?: 1 }

    /** The same shop answers for other quantities: no new requests needed. */
    fun withCounts(counts: Map<String, Int>): BasketComparison = copy(chains = chains.map { it.copy(counts = counts) }, counts = counts)

    /** Cheapest chain that has every item, for the wanted quantities, if any. */
    val cheapestComplete: ChainBasket? get() = ranked.firstOrNull { it.missing.isEmpty() }

    /** Cheapest chain that has every item if you buy enough to get every multi-buy deal. */
    val cheapestCompleteWithDeals: ChainBasket? get() = ranked.filter { it.missing.isEmpty() }.minByOrNull { it.dealTotal.value }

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

private val offerPeriod = Regex("""\b(?:von \d\d\.\d\d\. bis|ab) \d\d\.\d\d\.""")

/**
 * This normal price, valid until [next] starts: "bald € 0,84 · in der Filiale von 28.12. - 29.12.", with what it takes to
 * get that price. In words that [at.koerb.model.MultiBuy] doesn't take for a deal that runs now.
 */
internal fun Offer.announcing(next: Offer?): Offer {
    if (next == null) return this
    val parts = next.promoText?.split(" · ").orEmpty()
    val dates = parts.firstOrNull { it.startsWith("in der Filiale") } ?: next.promoText?.let(offerPeriod::find)?.value
    val withPlus = parts.firstOrNull { it.startsWith("mit Lidl Plus") }
    val condition = next.multiBuy?.let { if (it.setPrice != null) " (${it.quantity} Stk im Set)" else " (ab ${it.quantity} Stk)" }.orEmpty()
    return copy(
        product = product.copy(webUrl = next.product.webUrl),
        promoText = listOfNotNull(
            if (withPlus != null && next.multiBuy == null) "bald ${withPlus.substringBefore(" bis")}" else "bald ${next.bestItemPrice.format()}$condition",
            parts.firstOrNull { it == MultiBuy.ONLY_WITH_APP },
            dates,
            parts.firstOrNull { it.startsWith("nur regional") },
        ).joinToString(" · "),
    )
}

/** Compares a product, or the whole basket, across every chain in the Bundesland. */
class PriceCompareService(private val search: SearchService) {
    suspend fun compare(reference: Offer): ProductComparison {
        val own = reference.product.key.chain
        val results = search.searchRaw(SameProduct.searchQuery(reference.product), skip = setOf(own))
        val hits = results.associateTo(LinkedHashMap()) { it.chain to it }
        val without = hits.values.filter { it.error == null && SameProduct.worthAskingAgain(reference.product, it.offers) }.map { it.chain }
        without.groupBy { SameProduct.brandQuery(reference.product, it) }.forEach { (query, chains) ->
            // a failed second try leaves the first answer: that chain simply has no match
            if (query != null) search.searchRaw(query, skip = hits.keys - chains.toSet() + own).filter { it.error == null }.forEach { hits[it.chain] = it }
        }
        val offered = SameProduct.findAll(reference.product, hits.values.associate { it.chain to it.offers })
        // not on offer today, but the shop has named the normal price
        val normal = hits.values.filter { it.error == null && it.rememberedPrices.isNotEmpty() && offered[it.chain]?.offer?.available != true }
        val usual = if (normal.isEmpty()) {
            emptyMap()
        } else {
            SameProduct.findAll(reference.product, hits.values.associate { it.chain to it.offers } + normal.associate { it.chain to it.rememberedPrices })
                .filterKeys { chain -> normal.any { it.chain == chain } }
        }
        val chains = offered.map { (chain, match) ->
            val normalMatch = usual[chain]?.let { it.copy(offer = it.offer.announcing(match?.offer)) }
            ChainPrice(chain, normalMatch ?: match, hits.getValue(chain).error)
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
