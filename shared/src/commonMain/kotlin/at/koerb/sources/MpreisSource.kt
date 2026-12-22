package at.koerb.sources

import at.koerb.model.Cents
import at.koerb.model.Chain
import at.koerb.model.Offer
import at.koerb.model.PriceScope
import at.koerb.model.Product
import at.koerb.model.ProductKey
import at.koerb.model.Quantity
import at.koerb.model.QuantityParser
import at.koerb.model.RegionContext
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.content.TextContent
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.coroutines.cancellation.CancellationException

/**
 * MPREIS via the two calls its website makes (the old Algolia index from Heisse Preise is gone).
 *
 * Verified live on 17.12.2026 (captured in ChainSourcesTest):
 *  1. Search: POST https://data-hub.mpreis.at/typesense-proxy/multi_search with a Typesense multi-search body
 *     (see [searchBody]; fields, weights and sort as on mpreis.at). Hits carry names, brand, GTIN and package size,
 *     but no prices: `{"results":[{"found","hits":[{"document":{id, name, image, prices.base.unit,
 *     mixins.markantAttributes.data.description.brandName, mixins.markantAttributes.data.gtin ("08003340804750"),
 *     mixins.productCustomAttributes.packagingUnit ("1000ml", "1l", "337g"), …}}]}]}`.
 *  2. Prices for one store: GET https://www.mpreis.at/api/products/prices?marketId=&productIds[]=…
 *     -> `[{"productId","site","price":{"effective","original","base","promotionType","wholesale":{"minQuantity"}}}]`.
 *     Multi-buy deals ("In der Menge billiger", wholesale.minQuantity 2): `effective` applies from 2 items on and
 *     `original` is what one item costs.
 *  - Prices differ per store. Körb uses store [MARKET_ID] (the store the old search index was named after) until
 *    a store picker exists.
 *  - Items sold by weight (productCustomAttributes.weightDependent) weren't in the capture; their price basis is
 *    unverified.
 *  - The web address of a product page wasn't confirmed, so products have none.
 */
class MpreisSource(
    private val http: HttpClient,
    private val gate: PoliteGate = PoliteGate(),
) : ChainSource {
    override val chain = Chain.MPREIS

    override suspend fun search(query: String, region: RegionContext, limit: Int): List<Offer> = priced(load(query, 0, limit))

    override suspend fun searchPage(query: String, region: RegionContext, page: Int): SearchPage {
        val body = load(query, page, PRICE_BATCH)
        return SearchPage.of(priced(body), found(body), page, PRICE_BATCH)
    }

    private suspend fun load(query: String, page: Int, size: Int): String = gate.pass {
        http.post(SEARCH_URL) {
            setBody(TextContent(searchBody(query, size, page), ContentType.Application.Json))
        }.bodyAsText()
    }

    private suspend fun priced(body: String): List<Offer> {
        val hits = parseSearchResponse(body)
        if (hits.isEmpty()) return emptyList()
        val prices = fetchPrices(hits.map { it.id })
        return hits.mapNotNull { hit -> prices[hit.id]?.let { hit.toOffer(it) } }
    }

    /** One prices request for the whole basket instead of a search per product. */
    override suspend fun refresh(products: List<Product>, region: RegionContext): Map<ProductKey, RefreshResult> {
        if (products.isEmpty()) return emptyMap()
        val prices = try {
            fetchPrices(products.map { it.key.chainProductId })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val failed = RefreshResult.Failed(shopErrorText(e), shopPause(e))
            return products.associate { it.key to failed }
        }
        return products.associate { product ->
            val price = prices[product.key.chainProductId]
            product.key to if (price == null) RefreshResult.NotFound else RefreshResult.Found(price.toOffer(product))
        }
    }

    private suspend fun fetchPrices(ids: List<String>): Map<String, MpreisPrice> =
        ids.distinct().chunked(PRICE_BATCH).flatMap { batch ->
            val body = gate.pass {
                http.get(PRICES_URL) {
                    parameter("marketId", MARKET_ID)
                    batch.forEach { parameter("productIds[]", it) }
                }.bodyAsText()
            }
            parsePrices(body).entries
        }.associate { it.key to it.value }

    /** A search hit before its price is known. */
    data class MpreisHit(
        val id: String,
        val name: String,
        val brand: String?,
        val quantity: Quantity?,
        val gtin: String?,
        val imageUrl: String?,
    ) {
        fun toOffer(price: MpreisPrice): Offer = price.toOffer(
            Product(ProductKey(Chain.MPREIS, id), name, brand, quantity, gtin, imageUrl, webUrl = null),
        )
    }

    data class MpreisPrice(val price: Cents, val regularPrice: Cents?, val promoText: String?) {
        fun toOffer(product: Product) = Offer(product, PriceScope.National, price, regularPrice, promoText)
    }

    companion object {
        const val SEARCH_URL = "https://data-hub.mpreis.at/typesense-proxy/multi_search"
        const val PRICES_URL = "https://www.mpreis.at/api/products/prices"

        /** Reference store for prices. */
        const val MARKET_ID = "8450"
        private const val PRICE_BATCH = 50
        private const val MAX_PER_PAGE = 250

        /** The Typesense request mpreis.at sends, without its per-store join and facets. */
        fun searchBody(query: String, limit: Int, page: Int = 0): String = buildJsonObject {
            put("searches", buildJsonArray {
                add(buildJsonObject {
                    put("collection", "products")
                    put("q", query.trim().ifBlank { "*" })
                    put(
                        "query_by",
                        "categories,mixins.mpreisAttributes.productName,mixins.markantAttributes.data.description.brandName," +
                            "mixins.markantAttributes.data.gtin,code",
                    )
                    put("query_by_weights", "5,4,3,2,1")
                    put("filter_by", "available:=true && priceMissing:=false && categoriesMissing:=false")
                    put("sort_by", "_text_match:desc,mixins.mpreisAttributes.popularity:asc,imageMissing:asc")
                    put(
                        "include_fields",
                        "id,code,name,description,image,prices,mixins.markantAttributes.data.description.brandName," +
                            "mixins.markantAttributes.data.gtin,mixins.mpreisAttributes.gtins," +
                            "mixins.productCustomAttributes.packagingUnit,mixins.productCustomAttributes.weightDependent," +
                            "mixins.markantAttributes.data.measurement.netContentStatement",
                    )
                    put("page", page + 1) // Typesense counts from 1
                    put("per_page", limit.coerceIn(1, MAX_PER_PAGE))
                })
            })
        }.toString()

        private fun found(body: String): Int? =
            lenientJson.parseToJsonElement(body).obj()?.get("results").arr()?.firstOrNull()?.obj()?.double("found")?.toInt()

        fun parseSearchResponse(body: String): List<MpreisHit> {
            val root = lenientJson.parseToJsonElement(body).obj() ?: return emptyList()
            val result = root["results"].arr()?.firstOrNull()?.obj() ?: return emptyList()
            result.string("error")?.let { throw SourceException(Chain.MPREIS, it) }
            return result["hits"].arr().orEmpty().mapNotNull { it.obj()?.get("document")?.let(::parseDocument) }
        }

        fun parseDocument(element: JsonElement): MpreisHit? {
            val doc = element.obj() ?: return null
            val id = doc.string("id") ?: doc.string("code") ?: return null
            val title = doc.string("name")?.trim() ?: doc.string("description")?.trim() ?: return null
            val brand = doc.string("mixins", "markantAttributes", "data", "description", "brandName")?.trim()
            val name = if (brand == null || title.contains(brand, ignoreCase = true)) title else "$brand $title"
            val quantity = doc.string("mixins", "productCustomAttributes", "packagingUnit")?.let(QuantityParser::parse)
                ?: QuantityParser.parse(title)
            val gtin = (doc.string("mixins", "markantAttributes", "data", "gtin")
                ?: doc.at("mixins", "mpreisAttributes", "gtins").arr()?.firstOrNull()?.obj()?.string("gtin"))
                ?.let(::gtin13)
            return MpreisHit(id, name, brand, quantity, gtin, doc.string("image"))
        }

        fun parsePrices(body: String): Map<String, MpreisPrice> {
            val entries = lenientJson.parseToJsonElement(body).arr() ?: return emptyMap()
            return entries.mapNotNull { element ->
                val entry = element.obj() ?: return@mapNotNull null
                val id = entry.string("productId") ?: entry.string("id")?.substringAfter(':') ?: return@mapNotNull null
                parsePrice(entry["price"])?.let { id to it }
            }.toMap()
        }

        fun parsePrice(element: JsonElement?): MpreisPrice? {
            val price = element.obj() ?: return null
            val effective = price.double("effective")?.takeIf { it > 0.0 }?.let(Cents::ofEuros)
            val original = price.double("original")?.takeIf { it > 0.0 }?.let(Cents::ofEuros)
            val label = price.string("promotionType")?.trim()
            val minQuantity = price.double("wholesale", "minQuantity")?.toInt() ?: 0
            if (minQuantity >= 2 && effective != null && original != null && effective < original) {
                // "In der Menge billiger": one item costs the original price
                return MpreisPrice(original, null, "ab $minQuantity Stk. je ${effective.format()}")
            }
            val current = effective ?: original ?: return null
            val regular = original?.takeIf { it > current }
            return MpreisPrice(current, regular, label ?: if (regular != null) "Aktion" else null)
        }

        /** "08003340804750" (GTIN-14 with a leading zero) -> "8003340804750". */
        private fun gtin13(raw: String): String? {
            val digits = raw.filter(Char::isDigit)
            if (digits.isEmpty()) return null
            return if (digits.length == 14 && digits.startsWith('0')) digits.drop(1) else digits
        }
    }
}
