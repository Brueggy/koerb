package at.koerb.sources

import at.koerb.model.Chain
import at.koerb.model.Offer
import at.koerb.model.Product
import at.koerb.model.ProductKey
import at.koerb.model.RegionContext
import kotlin.time.Duration

/** One supermarket chain's online shop. Implementations must be stateless apart from the HTTP client. */
interface ChainSource {
    val chain: Chain

    /** Free-text search in the chain's shop, priced for [region]. */
    suspend fun search(query: String, region: RegionContext, limit: Int = 30): List<Offer>

    /**
     * Current offers for products that are already known (the basket).
     * Default: search by the product's name and pick the hit with the same id. Override when a chain
     * has a direct lookup by id. Once the shop refuses a request, the remaining products aren't asked for.
     */
    suspend fun refresh(products: List<Product>, region: RegionContext): Map<ProductKey, RefreshResult> {
        var refused: RefreshResult.Failed? = null
        return products.associate { product ->
            product.key to (refused ?: try {
                val hit = search(product.name, region, limit = 50).firstOrNull { it.product.key == product.key }
                if (hit != null) RefreshResult.Found(hit) else RefreshResult.NotFound
            } catch (e: Exception) {
                if (e is kotlin.coroutines.cancellation.CancellationException) throw e
                RefreshResult.Failed(shopErrorText(e), shopPause(e)).also { if (it.pause != null) refused = it }
            })
        }
    }
}

sealed interface RefreshResult {
    data class Found(val offer: Offer) : RefreshResult

    /** The shop answered but the product wasn't in it (delisted, renamed, or a search miss). */
    data object NotFound : RefreshResult

    /** Network or parsing problem: says nothing about the product. [pause]: the shop refused, leave it alone this long. */
    data class Failed(val reason: String, val pause: Duration? = null) : RefreshResult
}

class SourceException(chain: Chain, message: String, cause: Throwable? = null) :
    Exception("${chain.displayName}: $message", cause)
