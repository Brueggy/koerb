package at.koerb.sources

import at.koerb.data.isSameItemAs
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
     * Page [page] (from 0) of the search hits in the shop's order, for going through all products of a brand.
     * Default: the first hits only.
     */
    suspend fun searchPage(query: String, region: RegionContext, page: Int): SearchPage =
        SearchPage(if (page == 0) search(query, region, limit = 50) else emptyList(), hasMore = false)

    /** Whether the shop has a list of everything it has on sale, see [salesPage]. */
    val hasSalesList: Boolean get() = false

    /**
     * Page [page] of everything the shop has on sale, announced offers included. Only with [hasSalesList].
     * Starts at 0; after that, ask for [SearchPage.next].
     */
    suspend fun salesPage(region: RegionContext, page: Int): SearchPage = throw SourceException(chain, "hat keine Liste der Aktionen")

    /**
     * [product] among a search's [hits], under its own key. A shop with nothing but offers gives a product another number
     * from offer to offer, or two at once: the same barcode or name in the same size is the same product, and the best offer counts.
     */
    fun find(product: Product, hits: List<Offer>): Offer? {
        if (!chain.listsOnlyOffers) return hits.firstOrNull { it.product.key == product.key }
        val best = hits.filter { it.product.isSameItemAs(product) }
            .minWithOrNull(compareBy({ !it.available }, { it.price.value }, { it.product.key != product.key })) ?: return null
        return best.copy(product = best.product.copy(key = product.key))
    }

    /** What to search for to find [product] again, until one search has it. */
    fun refreshQueries(product: Product): List<String> = listOf(product.name)

    /**
     * Current offers for products that are already known (the basket).
     * Default: search by the product's name and pick the hit with the same id. Override when a chain
     * has a direct lookup by id. Once the shop refuses a request, the remaining products aren't asked for.
     */
    suspend fun refresh(products: List<Product>, region: RegionContext): Map<ProductKey, RefreshResult> {
        var refused: RefreshResult.Failed? = null
        return products.associate { product ->
            product.key to (refused ?: try {
                val hit = refreshQueries(product).firstNotNullOfOrNull { query ->
                    find(product, search(query, region, limit = 50))
                }
                if (hit != null) RefreshResult.Found(hit) else RefreshResult.NotFound
            } catch (e: Exception) {
                if (e is kotlin.coroutines.cancellation.CancellationException) throw e
                RefreshResult.Failed(shopErrorText(e), shopPause(e)).also { if (it.pause != null) refused = it }
            })
        }
    }
}

/** [next]: the page to ask for when [hasMore], where it isn't simply the following one ([Departments]). */
data class SearchPage(val offers: List<Offer>, val hasMore: Boolean, val next: Int? = null) {
    companion object {
        /** [total]: number of hits on all pages; when the shop doesn't say, there may be more until a page is empty. */
        fun of(offers: List<Offer>, total: Int?, page: Int, size: Int) =
            SearchPage(offers, hasMore = if (total != null) (page + 1) * size < total else offers.isNotEmpty())
    }
}

/** Page numbers for a list of sales that the shop only gives department by department. */
internal class Departments(vararg names: String) {
    private val names = names.toList()

    /** The department that [page] is in, and the page's number there, from 0. */
    fun at(page: Int): Pair<String, Int> = names[page / PAGES] to page % PAGES

    /** [more]: whether the department goes on after [page]. */
    fun answer(offers: List<Offer>, more: Boolean, page: Int) = SearchPage(
        offers,
        hasMore = more || page / PAGES < names.lastIndex,
        next = if (more) page + 1 else (page / PAGES + 1) * PAGES,
    )

    private companion object {
        const val PAGES = 1000
    }
}

/** What is on sale among [offers], a page of a shop's list of sales. If nothing is, the shop no longer filters the list. */
internal fun onlySales(chain: Chain, offers: List<Offer>): List<Offer> {
    val sales = offers.filter { it.isPromo || it.promoText != null }
    if (offers.isNotEmpty() && sales.isEmpty()) throw SourceException(chain, "die Liste enthält keine Aktionen mehr")
    return sales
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
