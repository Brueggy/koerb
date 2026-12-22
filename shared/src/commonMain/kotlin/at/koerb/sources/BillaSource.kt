package at.koerb.sources

import at.koerb.model.Chain
import at.koerb.model.Offer
import at.koerb.model.PriceScope
import at.koerb.model.RegionContext
import io.ktor.client.HttpClient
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

    private suspend fun load(query: String, region: RegionContext, page: Int, size: Int): String {
        val scope = region.scopeFor(chain)
        return gate.pass {
            http.get(SEARCH_URL) {
                url { appendPathSegments(query.trim()) }
                parameter("page", page)
                parameter("pageSize", size)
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
        private const val PAGE_SIZE = 50
        private const val WEB_BASE = "https://shop.billa.at/produkte/"

        fun parseProductsResponse(body: String, scope: PriceScope): List<Offer> =
            ReweProducts.parseResponse(body, Chain.BILLA, scope, WEB_BASE)
    }
}
