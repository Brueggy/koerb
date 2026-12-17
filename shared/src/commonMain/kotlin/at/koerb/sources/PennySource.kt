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
 * PENNY via www.penny.at, which runs on the same REWE "product-discovery" API as BILLA (items: [ReweProducts]).
 *
 * Verified live on 17.12.2026 (captured in ChainSourcesTest):
 *  - Search: GET /api/product-discovery/products/search/{term}?page=&pageSize=
 *  - The old /api/products endpoint from Heisse Preise answers 404.
 *  - Penny's website lists only about 450 products, mostly the current weekly offers, so many searches find
 *    nothing even though the store sells the product.
 */
class PennySource(
    private val http: HttpClient,
    private val gate: PoliteGate = PoliteGate(),
) : ChainSource {
    override val chain = Chain.PENNY

    override suspend fun search(query: String, region: RegionContext, limit: Int): List<Offer> {
        val body = gate.pass {
            http.get(SEARCH_URL) {
                url { appendPathSegments(query.trim()) }
                parameter("page", 0)
                parameter("pageSize", limit)
                parameter("enableStatistics", false)
                parameter("enablePersonalization", false)
            }.bodyAsText()
        }
        return parseProductsResponse(body)
    }

    companion object {
        /** The search term is appended as a path segment. */
        const val SEARCH_URL = "https://www.penny.at/api/product-discovery/products/search"
        private const val WEB_BASE = "https://www.penny.at/produkte/"

        fun parseProductsResponse(body: String): List<Offer> =
            ReweProducts.parseResponse(body, Chain.PENNY, PriceScope.National, WEB_BASE)
    }
}
