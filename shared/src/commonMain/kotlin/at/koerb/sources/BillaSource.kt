package at.koerb.sources

import at.koerb.model.Chain
import at.koerb.model.Offer
import at.koerb.model.PriceScope
import at.koerb.model.RegionContext
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.appendPathSegments

/**
 * BILLA / BILLA PLUS via shop.billa.at "product-discovery" API.
 *
 * Verified live (captured in SourceParsingTest):
 *  - Search, 17.12.2026: GET /api/product-discovery/products/search/{term}?page=&pageSize=&storeId=
 *    (the call shop.billa.at's own search box makes). Plain /products ignores any search parameter and
 *    returns the whole range sorted by SKU, which is what made the search show unrelated products.
 *  - Category, 15.12.2026: GET /api/product-discovery/categories/{slug}/products?pageSize=&page=
 *  - Everything on sale, 22.12.2026: the page shop.billa.at/aktionen (opened once in a browser) shows the sales of 13
 *    departments, each asked for as category {slug} with inPromotion=true&sortBy=relevance; 907 offers that day. Körb
 *    itself hasn't sent this one yet.
 *  - Items and prices: see [ReweProducts], shared with PENNY (whose capture showed the promotion fields).
 *  - storeId=00-10 returned 0 products, so either that ID doesn't exist or prices are geo-restricted.
 *
 * PHASE 1 TODO:
 *  - Find the store-list endpoint so the Bundesland can pick a reference store.
 */
class BillaSource(
    private val http: HttpClient,
    private val gate: PoliteGate = PoliteGate(),
) : ChainSource {
    override val chain = Chain.BILLA

    override suspend fun search(query: String, region: RegionContext, limit: Int): List<Offer> =
        parseProductsResponse(load(query, region, 0, limit), region.scopeFor(chain))

    override suspend fun searchPage(query: String, region: RegionContext, page: Int): SearchPage {
        val body = load(query, region, page, PAGE_SIZE)
        return SearchPage.of(parseProductsResponse(body, region.scopeFor(chain)), intIn(body, "total"), page, PAGE_SIZE)
    }

    override val hasSalesList: Boolean get() = true

    override suspend fun salesPage(region: RegionContext, page: Int): SearchPage {
        val (slug, number) = DEPARTMENTS.at(page)
        val body = get(CATEGORIES_URL, region, number, LIST_PAGE_SIZE, slug, "products") {
            parameter("inPromotion", true)
            parameter("sortBy", "relevance")
        }
        val offers = onlySales(chain, parseProductsResponse(body, region.scopeFor(chain)))
        return DEPARTMENTS.answer(offers, ReweProducts.hasMore(body, number, LIST_PAGE_SIZE), page)
    }

    private suspend fun load(query: String, region: RegionContext, page: Int, size: Int): String =
        get(SEARCH_URL, region, page, size, query.trim())

    private suspend fun get(
        address: String,
        region: RegionContext,
        page: Int,
        size: Int,
        vararg path: String,
        more: HttpRequestBuilder.() -> Unit = {},
    ): String {
        val scope = region.scopeFor(chain)
        return gate.pass {
            http.get(address) {
                url { appendPathSegments(*path) }
                parameter("page", page)
                parameter("pageSize", size)
                more()
                // no search statistics or personalisation for Körb's requests
                parameter("enableStatistics", false)
                parameter("enablePersonalization", false)
                if (scope is PriceScope.Store) parameter("storeId", scope.storeId)
            }.bodyAsText()
        }
    }

    companion object {
        const val API_BASE = "https://shop.billa.at/api/product-discovery"
        /** The search term is appended as a path segment. */
        const val SEARCH_URL = "$API_BASE/products/search"
        const val CATEGORIES_URL = "$API_BASE/categories"
        private const val PAGE_SIZE = 50
        private const val LIST_PAGE_SIZE = 100
        private const val WEB_BASE = "https://shop.billa.at/produkte/"

        /** The departments on shop.billa.at/aktionen. "Rein Pflanzlich" repeats products of the others. */
        private val DEPARTMENTS = Departments(
            "obst-und-gemuese-13751", "brot-und-gebaeck-15520", "fleisch-wurst-und-fisch-15388", "kuehlwaren-15416",
            "schnelle-kueche-15389", "getraenke-13784", "vorratsschrank-15012", "tiefkuehl-15415", "rein-pflanzlich-15207",
            "drogerie-und-kosmetik-15274", "kueche-haushalt-und-garten-15320", "baby-und-kleinkind-15671", "haustier-15672",
        )

        fun parseProductsResponse(body: String, scope: PriceScope): List<Offer> =
            ReweProducts.parseResponse(body, Chain.BILLA, scope, WEB_BASE)
    }
}
