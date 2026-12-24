package at.koerb.sources

import at.koerb.model.Chain
import at.koerb.model.Offer
import at.koerb.model.PriceScope
import at.koerb.model.Product
import at.koerb.model.RegionContext
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.appendPathSegments
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.todayIn
import kotlin.time.Clock

/**
 * PENNY via www.penny.at, which runs on the same REWE "product-discovery" API as BILLA (items: [ReweProducts]).
 *
 * Verified live on 17.12.2026 (captured in ChainSourcesTest):
 *  - Search: GET /api/product-discovery/products/search/{term}?page=&pageSize=
 *  - The old /api/products endpoint from Heisse Preise answers 404.
 *  - Penny's website lists only about 450 products, mostly the current weekly offers, so many searches find
 *    nothing even though the store sells the product.
 *  - Everything on sale: GET /api/product-discovery/categories/[OFFERS_CATEGORY]/products?page=&pageSize= ("Alle
 *    Angebote": this week, the coming weeks and past ones). The category's name is from a public project (July 2026),
 *    the form of the call from BILLA's category capture. Tried on the phone on 23.12.2026: 430 offers.
 *  - price.validityStart in the future: an offer of a coming week, which can't be bought yet.
 */
class PennySource(
    private val http: HttpClient,
    private val gate: PoliteGate = PoliteGate(),
    private val clock: Clock = Clock.System,
) : ChainSource {
    override val chain = Chain.PENNY

    override suspend fun search(query: String, region: RegionContext, limit: Int): List<Offer> =
        parseProductsResponse(load(query, 0, limit), today())

    override suspend fun searchPage(query: String, region: RegionContext, page: Int): SearchPage {
        val body = load(query, page, PAGE_SIZE)
        return SearchPage.of(parseProductsResponse(body, today()), intIn(body, "total"), page, PAGE_SIZE)
    }

    override fun refreshQueries(product: Product): List<String> =
        listOf(product.name, product.name.removePrefix("${product.brand} ")).distinct()

    override val hasSalesList: Boolean get() = true

    override suspend fun salesPage(region: RegionContext, page: Int): SearchPage {
        val body = get(OFFERS_URL, page, LIST_PAGE_SIZE)
        return SearchPage(parseProductsResponse(body, today(), skipOver = true), ReweProducts.hasMore(body, page, LIST_PAGE_SIZE))
    }

    private fun today(): LocalDate = clock.todayIn(ZONE)

    private suspend fun load(query: String, page: Int, size: Int): String = get(SEARCH_URL, page, size, query.trim())

    private suspend fun get(address: String, page: Int, size: Int, vararg path: String): String = gate.pass {
        http.get(address) {
            url { appendPathSegments(*path) }
            parameter("page", page)
            parameter("pageSize", size)
            parameter("enableStatistics", false)
            parameter("enablePersonalization", false)
        }.bodyAsText()
    }

    companion object {
        /** The search term is appended as a path segment. */
        const val SEARCH_URL = "https://www.penny.at/api/product-discovery/products/search"
        const val OFFERS_CATEGORY = "alle-angebote-99000000"
        const val OFFERS_URL = "https://www.penny.at/api/product-discovery/categories/$OFFERS_CATEGORY/products"
        private const val PAGE_SIZE = 50
        private const val LIST_PAGE_SIZE = 100
        private const val WEB_BASE = "https://www.penny.at/produkte/"
        private val ZONE = TimeZone.of("Europe/Vienna")

        /** [skipOver]: leave out offers that ended before [today]. */
        fun parseProductsResponse(body: String, today: LocalDate? = null, skipOver: Boolean = false): List<Offer> =
            ReweProducts.parseResponse(body, Chain.PENNY, PriceScope.National, WEB_BASE, today, skipOver)
    }
}
