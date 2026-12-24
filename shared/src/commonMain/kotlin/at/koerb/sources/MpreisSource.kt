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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs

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
 *  - Everything on sale (the page mpreis.at/aktionen/aktuell/alle-produkte-in-aktion, opened once in a browser on
 *    22.12.2026): the same search with q=* and a filter on the join `product_store_data`, whose `sitePrice` has the
 *    prices of one store. The kinds of deals there: "1+1 gratis" (all full sets: 1+1, 2+1, 4+2, …; 301 products), "In
 *    der Menge billiger" (540) and "Preisgesenkt" (845). The filter's text is put together from the site's code, and
 *    Körb hasn't sent it yet. A full set shows the price each in the set ("Bei 3 Stk. je 5,32", "2+1 gratis").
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

    override val hasSalesList: Boolean get() = true

    /** The prices come along, so that 1700 products don't take another 34 requests. */
    override suspend fun salesPage(region: RegionContext, page: Int): SearchPage {
        val body = post(searchBody("*", MAX_PER_PAGE, page, onSale = true))
        // the size the shop used, in case it gives fewer per page than asked for
        val size = result(body)?.double("request_params", "per_page")?.toInt()?.takeIf { it > 0 } ?: MAX_PER_PAGE
        return SearchPage.of(onlySales(chain, parseSalesResponse(body)), found(body), page, size)
    }

    private suspend fun load(query: String, page: Int, size: Int): String = post(searchBody(query, size, page))

    private suspend fun post(body: String): String = gate.pass {
        http.post(SEARCH_URL) { setBody(TextContent(body, ContentType.Application.Json)) }.bodyAsText()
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
        /** What `price.base` is for: 1 kg or 1 l. */
        val basis: Quantity? = null,
        /** The shop's second name, with other words for the same thing: "TM BB Vollmilch 3,5% ESL Pfandfl.". */
        val description: String? = null,
    ) {
        fun toOffer(price: MpreisPrice): Offer = price.toOffer(
            Product(ProductKey(Chain.MPREIS, id), name, brand, sizeFor(price), gtin, imageUrl, webUrl = null, keywords = description),
        )

        /**
         * Meat sold by weight has the size of a usual pack ("250g"), but the price of a kilo; then price and base price
         * are the same. A size that is far off is a typing error ("1000000ml"). Smaller differences are left alone: a base
         * price can be for the drained weight.
         */
        private fun sizeFor(price: MpreisPrice): Quantity? {
            val size = quantity ?: return null
            val paid = basis?.takeIf { it.unit == size.unit }?.let { it.copy(amount = it.amount * (price.basisCount ?: return size)) } ?: return size
            val factor = size.amount / paid.amount
            return if (price.basisCount == 1.0 || factor > TYPING_ERROR || factor < 1 / TYPING_ERROR) paid else size
        }
    }

    /** [basisCount]: so many kilos or litres [price] pays for, by the shop's own base price. */
    data class MpreisPrice(val price: Cents, val regularPrice: Cents?, val promoText: String?, val basisCount: Double? = null) {
        fun toOffer(product: Product) = Offer(product, PriceScope.National, price, regularPrice, promoText)
    }

    companion object {
        const val SEARCH_URL = "https://data-hub.mpreis.at/typesense-proxy/multi_search"
        const val PRICES_URL = "https://www.mpreis.at/api/products/prices"

        /** Reference store for prices. */
        const val MARKET_ID = "8450"
        private const val PRICE_BATCH = 50
        private const val MAX_PER_PAGE = 250

        private const val TYPING_ERROR = 20.0

        private const val STORE_PRICES = "product_store_data"
        private const val ON_SALE = "$$STORE_PRICES(storeId:=$MARKET_ID && sitePrice.effective:>0 && " +
            "sitePrice.promotionType:=[`1+1 gratis`,`In der Menge billiger`,`Preisgesenkt`])"

        /**
         * The Typesense request mpreis.at sends, without its facets. [onSale]: only what store [MARKET_ID] has on sale,
         * with its prices; otherwise without the join to the stores' prices.
         */
        fun searchBody(query: String, limit: Int, page: Int = 0, onSale: Boolean = false): String = buildJsonObject {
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
                    put("filter_by", "available:=true && priceMissing:=false && categoriesMissing:=false" + if (onSale) " && $ON_SALE" else "")
                    put("sort_by", "_text_match:desc,mixins.mpreisAttributes.popularity:asc,imageMissing:asc")
                    put(
                        "include_fields",
                        "id,code,name,description,image,prices,mixins.markantAttributes.data.description.brandName," +
                            "mixins.markantAttributes.data.gtin,mixins.mpreisAttributes.gtins," +
                            "mixins.productCustomAttributes.packagingUnit,mixins.productCustomAttributes.weightDependent," +
                            "mixins.markantAttributes.data.measurement.netContentStatement" +
                            if (onSale) ",$$STORE_PRICES(productId,storeId,available,sitePrice,strategy:nest_array)" else "",
                    )
                    put("page", page + 1) // Typesense counts from 1
                    put("per_page", limit.coerceIn(1, MAX_PER_PAGE))
                })
            })
        }.toString()

        private fun result(body: String): JsonObject? =
            lenientJson.parseToJsonElement(body).obj()?.get("results").arr()?.firstOrNull()?.obj()

        private fun found(body: String): Int? = result(body)?.double("found")?.toInt()

        private fun documents(body: String): List<JsonObject> {
            val result = result(body) ?: return emptyList()
            result.string("error")?.let { throw SourceException(Chain.MPREIS, it) }
            return result["hits"].arr().orEmpty().mapNotNull { it.obj()?.get("document").obj() }
        }

        fun parseSearchResponse(body: String): List<MpreisHit> = documents(body).mapNotNull(::parseDocument)

        /** Hits that carry the price of store [MARKET_ID] in `product_store_data`, one object or a list of them. */
        fun parseSalesResponse(body: String): List<Offer> = documents(body).mapNotNull { document ->
            val stores = document[STORE_PRICES].let { it.arr() ?: listOfNotNull(it) }.mapNotNull { it.obj() }
            val store = stores.firstOrNull { it.string("storeId") == MARKET_ID } ?: stores.singleOrNull()?.takeIf { it.string("storeId") == null }
            parsePrice(store?.get("sitePrice"))?.let { parseDocument(document)?.toOffer(it) }
        }

        fun parseDocument(element: JsonElement): MpreisHit? {
            val doc = element.obj() ?: return null
            val id = doc.string("id") ?: doc.string("code") ?: return null
            val title = doc.string("name")?.trim() ?: doc.string("description")?.trim() ?: return null
            val brand = doc.string("mixins", "markantAttributes", "data", "description", "brandName")?.trim()
            val name = if (brand == null || title.contains(brand, ignoreCase = true)) title else "$brand $title"
            val packaging = doc.string("mixins", "productCustomAttributes", "packagingUnit")?.let(QuantityParser::parse)
            // "Red Bull Energy Drink 8x 0,25 Liter" has the size of a single can as its packaging unit
            val titled = QuantityParser.parse(title)
            val quantity = if (packaging == null || (titled != null && titled.isPackOf(packaging))) titled else packaging
            val gtin = (doc.string("mixins", "markantAttributes", "data", "gtin")
                ?: doc.at("mixins", "mpreisAttributes", "gtins").arr()?.firstOrNull()?.obj()?.string("gtin"))
                ?.let(::gtin13)
            val basis = doc.string("prices", "base", "unit", "code")
                ?.let { QuantityParser.of(doc.double("prices", "base", "unit", "quantity") ?: 1.0, it) }?.takeIf { it.amount > 0 }
            return MpreisHit(id, name, brand, quantity, gtin, doc.string("image"), basis, doc.string("description")?.trim()?.takeIf { it != title })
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
            val base = price.double("base")?.takeIf { it > 0.0 }
            return readPrice(price)?.copy(basisCount = base?.let { b -> price.double("effective")?.takeIf { it > 0.0 }?.let { it / b } })
        }

        private fun readPrice(price: JsonObject): MpreisPrice? {
            val effective = price.double("effective")?.takeIf { it > 0.0 }?.let(Cents::ofEuros)
            val original = price.double("original")?.takeIf { it > 0.0 }?.let(Cents::ofEuros)
            val label = price.string("promotionType")?.trim()
            val minQuantity = price.double("wholesale", "minQuantity")?.toInt() ?: 0
            if (label?.contains("gratis", ignoreCase = true) == true && original != null) {
                // every full set is called "1+1 gratis"; the numbers say which one it is
                return MpreisPrice(original, null, plusDeal(minQuantity, effective, original) ?: label)
            }
            if (minQuantity >= 2 && effective != null && original != null && effective < original) {
                // "In der Menge billiger": one item costs the original price
                return MpreisPrice(original, null, "ab $minQuantity Stk. je ${effective.format()}")
            }
            val current = effective ?: original ?: return null
            val regular = original?.takeIf { it > current }
            return MpreisPrice(current, regular, label ?: if (regular != null) "Aktion" else null)
        }

        /** 3 items at € 5,32 each instead of € 7,98 -> "2+1 gratis". */
        private fun plusDeal(count: Int, each: Cents?, single: Cents): String? {
            if (count < 2 || each == null || each >= single) return null
            val pay = (count * each.value + single.value / 2) / single.value
            val exact = abs(pay * single.value - count * each.value) <= count // each is rounded
            return if (exact && pay in 1 until count) "$pay+${count - pay} gratis" else "$count um ${Cents(count * each.value).format()}"
        }

        /** "08003340804750" (GTIN-14 with a leading zero) -> "8003340804750". */
        private fun gtin13(raw: String): String? {
            val digits = raw.filter(Char::isDigit)
            if (digits.isEmpty()) return null
            return if (digits.length == 14 && digits.startsWith('0')) digits.drop(1) else digits
        }
    }
}
