package at.koerb.sources

import at.koerb.model.Cents
import at.koerb.model.Chain
import at.koerb.model.Offer
import at.koerb.model.PriceScope
import at.koerb.model.Product
import at.koerb.model.ProductKey
import at.koerb.model.QuantityParser
import at.koerb.model.RegionContext
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.appendPathSegments
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/**
 * BILLA / BILLA PLUS via shop.billa.at "product-discovery" API.
 *
 * Verified live (captured in SourceParsingTest):
 *  - Search, 17.12.2026: GET /api/product-discovery/products/search/{term}?page=&pageSize=&storeId=
 *    (the call shop.billa.at's own search box makes). Plain /products ignores any search parameter and
 *    returns the whole range sorted by SKU, which is what made the search show unrelated products.
 *  - Category, 15.12.2026: GET /api/product-discovery/categories/{slug}/products?pageSize=&page=
 *  - Both -> {"count","offset","total","results":[item]}
 *  - item: sku ("00-10722"), name, brand.name (missing for some items), amount ("150") + volumeLabelShort ("g"),
 *    weightArticle, inPromotion, images (URL strings), slug, badges (strings),
 *    price.regular.value (cents, for `amount`), price.regular.perStandardizedQuantity (cents per 100 g/ml),
 *    price.lowestPrice (cents; lowest price of the last 30 days, EU Omnibus rule — NOT a struck-through price).
 *  - Weighed items (weightArticle=true): amount "1000" g and value = price per kg.
 *  - No GTIN in the list view.
 *  - storeId=00-10 returned 0 products, so either that ID doesn't exist or prices are geo-restricted.
 *
 *  - volumeLabelShort can be a word ("liter").
 *
 * PHASE 1 TODO:
 *  - The promotion fields are a guess (no promoted item in either capture).
 *  - Find the store-list endpoint so the Bundesland can pick a reference store.
 */
class BillaSource(
    private val http: HttpClient,
    private val gate: PoliteGate = PoliteGate(),
) : ChainSource {
    override val chain = Chain.BILLA

    override suspend fun search(query: String, region: RegionContext, limit: Int): List<Offer> {
        val scope = region.scopeFor(chain)
        val body = gate.pass {
            http.get(SEARCH_URL) {
                url { appendPathSegments(query.trim()) }
                parameter("page", 0)
                parameter("pageSize", limit)
                // no search statistics or personalisation for Körb's requests
                parameter("enableStatistics", false)
                parameter("enablePersonalization", false)
                if (scope is PriceScope.Store) parameter("storeId", scope.storeId)
            }.bodyAsText()
        }
        return parseProductsResponse(body, scope)
    }

    companion object {
        const val API_BASE = "https://shop.billa.at/api/product-discovery"
        /** The search term is appended as a path segment. */
        const val SEARCH_URL = "$API_BASE/products/search"
        private const val WEB_BASE = "https://shop.billa.at/produkte/"

        fun parseProductsResponse(body: String, scope: PriceScope): List<Offer> {
            val root = lenientJson.parseToJsonElement(body)
            val results = root.obj()?.get("results").arr() ?: root.arr() ?: return emptyList()
            return results.mapNotNull { parseItem(it, scope) }
        }

        fun parseItem(element: JsonElement, scope: PriceScope): Offer? {
            val item = element.obj() ?: return null
            val sku = item.string("sku") ?: return null
            val name = item.string("name") ?: return null
            val priceCents = item.double("price", "regular", "value") ?: return null
            if (priceCents <= 0) return null
            val price = Cents(priceCents.toLong())

            // `value` is the price of `amount` units; for weighed items that is 1000 g, i.e. the price per kg.
            val unit = item.string("volumeLabelShort") ?: item.string("price", "baseUnitShort") ?: "Stk"
            val amount = item.double("amount") ?: 1.0
            val quantity = QuantityParser.of(amount, unit)

            // UNVERIFIED: struck-through price and promo label. Billa also has jö-Bonus-Club prices,
            // which are conditional and therefore only shown as text.
            val regular = item.double("price", "crossed", "value")?.let { Cents(it.toLong()) }
            val promoText = item.string("price", "discountText") ?: item.string("price", "loyalty", "text")
            val badges = item["badges"].arr()?.mapNotNull { (it as? JsonPrimitive)?.content }.orEmpty()

            val slug = item.string("slug")
            val image = item["images"].arr()?.firstOrNull()?.let { (it as? JsonPrimitive)?.content ?: it.obj()?.string("url") }
            return Offer(
                product = Product(
                    key = ProductKey(Chain.BILLA, sku),
                    name = name,
                    brand = item.string("brand", "name") ?: item.string("brand"),
                    quantity = quantity,
                    gtin = item.string("gtin") ?: item.string("ean"),
                    imageUrl = image,
                    webUrl = slug?.let { WEB_BASE + it },
                ),
                scope = scope,
                price = price,
                regularPrice = regular?.takeIf { it > price },
                promoText = promoText
                    ?: badges.firstOrNull { it.contains("aktion", ignoreCase = true) }
                    ?: if (item.bool("inPromotion") == true) "Aktion" else null,
                available = item.bool("available") ?: true,
            )
        }
    }
}
