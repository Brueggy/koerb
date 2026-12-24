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
import io.ktor.client.statement.bodyAsText
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * dm drogerie markt via dm's product search service (product-search.services.dmtech.com).
 *
 * Verified live on 17.12.2026 (captured in ChainSourcesTest):
 *  - GET /at/search/crawl?query=&pageSize=&searchType=product&type=search. dm redirects /at/search to this
 *    address for Körb's requests, so Körb asks for it directly.
 *  - `{"products":[item],"count","currentPage","pageSize","totalPages"}`
 *  - item: dan (dm's article number), gtin (a number), brandName, title ("Alpenmilch haltbar 3,5%, 1 l": the size
 *    follows the last comma, pieces are "50 St"), tileData.price.price.current.value ("1,55 €", only as text),
 *    tileData.price.tileInfos ("1 l (1,55 € je 1 l)"), tileData.images[].tileSrc, tileData.self (web path).
 *  - Every product has a GTIN, so a scanned barcode matches exactly.
 *  - dm has no weekly offers ("Dauerpreis"), and no promotion was in the capture: any other entry under price.price with a value higher than the current
 *    price is taken as the regular price (unverified).
 */
class DmSource(
    private val http: HttpClient,
    private val gate: PoliteGate = PoliteGate(),
) : ChainSource {
    override val chain = Chain.DM

    override suspend fun search(query: String, region: RegionContext, limit: Int): List<Offer> = parseSearchResponse(load(query, 0, limit))

    override suspend fun searchPage(query: String, region: RegionContext, page: Int): SearchPage {
        val body = load(query, page, PAGE_SIZE)
        return SearchPage.of(parseSearchResponse(body), intIn(body, "count"), page, PAGE_SIZE)
    }

    private suspend fun load(query: String, page: Int, size: Int): String = gate.pass {
        http.get(SEARCH_URL) {
            parameter("query", query.trim())
            parameter("pageSize", size)
            // the name the answer uses for it, and two public projects for dm in Germany; not verified live here
            if (page > 0) parameter("currentPage", page)
            parameter("searchType", "product")
            parameter("type", "search")
        }.bodyAsText()
    }

    companion object {
        const val SEARCH_URL = "https://product-search.services.dmtech.com/at/search/crawl"
        private const val PAGE_SIZE = 50
        private const val WEB_BASE = "https://www.dm.at"

        private val PIECES = Regex("""^(\d+)\s*(?:St|Btl|Bl|Paar)\b""")

        /** The longest run of leading words that reads as a size: "500 ml EINWEG mit Pfand" -> 500 ml. dm's own "50 St" and "20 Btl" (tea bags) are pieces. */
        internal fun leadingQuantity(text: String): Quantity? {
            val words = text.trim().replace(PIECES, "$1 Stk").split(Regex("""\s+"""))
            for (n in words.size downTo 1) {
                QuantityParser.parse(words.take(n).joinToString(" "))?.let { return it }
            }
            return null
        }

        fun parseSearchResponse(body: String): List<Offer> {
            val root = lenientJson.parseToJsonElement(body).obj() ?: return emptyList()
            return root["products"].arr().orEmpty().mapNotNull(::parseItem)
        }

        fun parseItem(element: JsonElement): Offer? {
            val item = element.obj() ?: return null
            val id = item.string("dan") ?: item.string("tileData", "dan") ?: return null
            val title = item.string("title") ?: item.string("tileData", "title", "tileHeadline") ?: return null
            val brand = item.string("brandName") ?: item.string("tileData", "brand", "name")

            // "Alpenmilch haltbar 3,5%, 1 l" or "Cola Zero, 500 ml EINWEG mit Pfand": the size follows the last comma
            val quantity = title.substringAfterLast(", ", "").takeIf { it.isNotBlank() }?.let(::leadingQuantity)
            val bareTitle = if (quantity != null) title.substringBeforeLast(", ") else title
            // "0,25 l (7,00 € je 1 l)"
            val counted = quantity ?: item.at("tileData", "price", "tileInfos").arr()?.firstNotNullOfOrNull { info ->
                (info as? JsonPrimitive)?.contentOrNull?.takeIf { '(' in it }?.substringBefore('(')?.let(::leadingQuantity)
            }
            val name = if (brand == null || bareTitle.startsWith(brand, ignoreCase = true)) bareTitle else "$brand $bareTitle"

            val prices = item.at("tileData", "price", "price").obj() ?: return null
            val price = prices.string("current", "value")?.let(Cents::parseEuros)?.takeIf { it.value > 0 } ?: return null
            val regular = prices.entries.asSequence()
                .filter { it.key != "current" }
                .mapNotNull { it.value.obj()?.string("value")?.let(Cents::parseEuros) }
                .filter { it > price }
                .maxOrNull()

            val self = item.string("tileData", "self")
            return Offer(
                product = Product(
                    key = ProductKey(Chain.DM, id),
                    name = name,
                    brand = brand,
                    quantity = counted,
                    gtin = item.string("gtin") ?: item.string("tileData", "gtin"),
                    imageUrl = item.at("tileData", "images").arr()?.firstOrNull()?.obj()?.string("tileSrc"),
                    webUrl = self?.let { if (it.startsWith("http")) it else WEB_BASE + it },
                ),
                scope = PriceScope.National,
                price = price,
                regularPrice = regular,
                promoText = if (regular != null) "Aktion" else null,
            )
        }
    }
}
