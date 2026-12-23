package at.koerb.compare

import at.koerb.ChainSearchResult
import at.koerb.model.Chain
import at.koerb.model.Offer
import at.koerb.model.Product
import at.koerb.model.ProductKey

/**
 * Prices the user read off the shelf or the receipt, for products that a chain sells but doesn't list online (HOFER and
 * Lidl with Monster Ultra White). They are products of that chain with an id of their own, so the price history, the
 * basket and every comparison work with them, but no shop is ever asked for them.
 */
object OwnPrice {
    const val ID_PREFIX = "own-"

    fun isOwn(key: ProductKey): Boolean = key.chainProductId.startsWith(ID_PREFIX)

    /** The same for a stored key, "HOFER:own-BILLA:00-769798". */
    fun isOwn(productKey: String): Boolean = productKey.substringAfter(':').startsWith(ID_PREFIX)

    /** [like] as [chain]'s product. The id comes from [like], so a second price for it replaces the first. */
    fun product(chain: Chain, like: Product): Product {
        val id = if (isOwn(like.key)) like.key.chainProductId else ID_PREFIX + like.key.asString()
        return like.copy(key = ProductKey(chain, id), webUrl = null)
    }

    /** What counts for the comparison: a sure hit of the shop, else the user's price, unless an unsure hit is cheaper (an offer?). */
    internal fun choose(shop: SameProductMatch?, own: SameProductMatch?): SameProductMatch? = when {
        own == null -> shop
        shop == null || !shop.offer.available -> own
        shop.sameSize == false && own.sameSize != false -> own
        shop.certain || !own.certain -> shop
        else -> if (own.comparablePrice < shop.comparableItemPrice) own else shop
    }
}

/** This chain's answer with those of the user's own prices ([own], of any chain) that fit the search. */
fun ChainSearchResult.withOwn(own: List<Offer>, terms: SearchTerms): ChainSearchResult {
    val fitting = terms.split(own.filter { it.product.key.chain == chain }).exact
    return copy(offers = fitting + offers.filterNot { OwnPrice.isOwn(it.product.key) })
}
