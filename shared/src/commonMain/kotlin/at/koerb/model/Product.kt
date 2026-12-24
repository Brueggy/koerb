package at.koerb.model

import kotlinx.datetime.LocalDate

/** Identifies a product within one chain. Persisted as "BILLA:00-123456". */
data class ProductKey(val chain: Chain, val chainProductId: String) {
    fun asString(): String = "${chain.name}:$chainProductId"

    companion object {
        fun parse(value: String): ProductKey {
            val chainName = value.substringBefore(':')
            return ProductKey(Chain.valueOf(chainName), value.substringAfter(':'))
        }
    }
}

data class Product(
    val key: ProductKey,
    val name: String,
    val brand: String? = null,
    val quantity: Quantity? = null,
    /** EAN/GTIN where the chain exposes it; used to match identical products across chains (Phase 4). */
    val gtin: String? = null,
    val imageUrl: String? = null,
    val webUrl: String? = null,
    /**
     * More words to find it by in a search, never shown: HOFER's category ("Käse und Aufstriche" for "MILSANI Gouda") or
     * MPREIS's second name. Not stored.
     */
    val keywords: String? = null,
)

/** A product's price at one point in time, as a chain reports it. */
data class Offer(
    val product: Product,
    val scope: PriceScope,
    /** What one unit costs right now without conditions (no "ab 2 Stück", no loyalty card). */
    val price: Cents,
    /** The normal price while a promotion runs, otherwise null. */
    val regularPrice: Cents? = null,
    /** Promotion text as shown by the chain, including conditional offers. */
    val promoText: String? = null,
    val available: Boolean = true,
    /** The last day of the offer, where the shop says so. */
    val validUntil: LocalDate? = null,
    /** The shop itself calls [price] the normal one, next to a lower price for customers with its card or app. */
    val isUsualPrice: Boolean = false,
) {
    val isPromo: Boolean get() = regularPrice != null && regularPrice > price

    /** Not on offer now: [price] is the normal price that the shop named earlier. */
    val isNormalPrice: Boolean get() = scope is PriceScope.NormalPrice

    /** Read from the user's photo of a receipt or a shelf label. */
    val isFromPhoto: Boolean get() = scope is PriceScope.Seen

    /** Not what the shop shows now but an earlier price: [isNormalPrice] or [isFromPhoto]. */
    val isRemembered: Boolean get() = scope.rememberedFrom != null

    /** The normal price that this offer names: "statt € 1,69", or what a single one costs next to a multi-buy deal. */
    val namedNormalPrice: Cents?
        get() = regularPrice?.takeIf { it > price } ?: price.takeIf { isUsualPrice || multiBuy?.singlePriceUnknown == false }

    /** What is left of the offer when it has ended: the normal price it named, or nothing. */
    fun over(today: LocalDate): Offer? = namedNormalPrice?.let { Offer(product.copy(webUrl = null), PriceScope.NormalPrice(today), it) }
    val unitPrice: UnitPrice? get() = product.quantity?.unitPrice(price)

    /** A multi-buy deal ("1+1", "ab 2 Stk je € 2,49") found in [promoText]. */
    val multiBuy: MultiBuy? get() = MultiBuy.parse(promoText, price)

    /** What one item costs when you take the multi-buy deal; [price] without one. */
    val bestItemPrice: Cents get() = multiBuy?.pricePerItem ?: price
    val bestUnitPrice: UnitPrice? get() = product.quantity?.unitPrice(bestItemPrice)

    /** What [count] items cost, with the multi-buy deal as far as that many items reach it. */
    fun totalFor(count: Int): Cents = multiBuy?.total(count, price) ?: Cents(price.value * count)
}
