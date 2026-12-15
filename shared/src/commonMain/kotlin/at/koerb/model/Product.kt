package at.koerb.model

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
) {
    val isPromo: Boolean get() = regularPrice != null && regularPrice > price
    val unitPrice: UnitPrice? get() = product.quantity?.unitPrice(price)
}
