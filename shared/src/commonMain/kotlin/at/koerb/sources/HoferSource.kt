package at.koerb.sources

import at.koerb.compare.SearchTerms
import at.koerb.model.BaseUnit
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
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.todayIn
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlin.time.Clock

/**
 * HOFER via the product search behind hofer.at (asl.api.hofer.at, the same "commerce v3" API as ALDI SÜD).
 * Plain HTTP with Körb's honest User-Agent works; no browser or WebView needed. hofer.at's own pages sit behind
 * Akamai, which Körb doesn't touch.
 *
 * Verified live on 17.12.2026 (captured in ChainSourcesTest):
 *  - GET /commerce/v3/product-search?currency=EUR&serviceType=walk-in&q=&limit=&offset=0&sort=relevance
 *  - `limit` must be one of [PAGE_SIZES], anything else is HTTP 400.
 *  - `{"meta":{"pagination":{"totalCount"}},"data":[item]}`
 *  - item: sku (18 digits), name, brandName (capitals), urlSlugText, sellingSize ("400 g per Stück",
 *    "per Packung", or missing), price.amountRelevant (cents), price.wasPriceDisplay ("€ 3,29" during a promotion),
 *    price.comparisonDisplay ("€ 7,48/1 kg"), onSaleDate ("2026-12-18" for upcoming Aktionsartikel), categories[].name
 *    ("HOFER PREISWOCHEN"), assets[].url with {width} and {slug} placeholders.
 *  - notForSale is true for every product (groceries can't be ordered), so it is ignored. No GTINs.
 *
 * Seen in a public copy of the whole range (1233 products, 10.11.2026):
 *  - Meat and fish by weight: weightType "2" or "3", price.amount per kg, price.perUnitDisplay "0.5 kg" or "1 kg" and
 *    price.amountRelevant for that much; sellingSize missing or "ungefähr 1 kg/Stück".
 *  - sellingSize "87 pro Stück" is 87 pieces, "130 WL per Stück" 130 wash loads, "0,36 KG/ATG per Stück" a drained weight.
 *  - badges[].items[].displayText "Tiefpreisaktion"; category "HOFER Preis - Dauerhaft Günstiger" for lasting price cuts.
 *  - isDropship: saunas and furniture that only HOFER's online shop sells.
 */
class HoferSource(
    private val http: HttpClient,
    private val gate: PoliteGate = PoliteGate(),
    private val clock: Clock = Clock.System,
) : ChainSource {
    override val chain = Chain.HOFER

    /** Reads on, for at most [MORE_PAGES] pages, while the end of a page still has what was searched for. */
    override suspend fun search(query: String, region: RegionContext, limit: Int): List<Offer> {
        val size = pageSize(maxOf(limit, SEARCH_SIZE))
        val terms = SearchTerms(query)
        val found = mutableListOf<Offer>()
        for (page in 0..MORE_PAGES) {
            val body = load(query, page * size, size)
            val offers = parseSearchResponse(body, clock.todayIn(ZONE))
            found += offers
            val total = intIn(body, "meta", "pagination", "totalCount") ?: 0
            if (total <= (page + 1) * size || terms.split(offers.takeLast(PAGE_END)).exact.isEmpty()) break
        }
        return found.distinctBy { it.product.key }
    }

    override suspend fun searchPage(query: String, region: RegionContext, page: Int): SearchPage {
        val size = PAGE_SIZES.last()
        val body = load(query, page * size, size)
        return SearchPage.of(parseSearchResponse(body, clock.todayIn(ZONE)), intIn(body, "meta", "pagination", "totalCount"), page, size)
    }

    private suspend fun load(query: String, offset: Int, size: Int): String = gate.pass {
        http.get(SEARCH_URL) {
            parameter("currency", "EUR")
            parameter("serviceType", "walk-in")
            parameter("q", query.trim())
            parameter("limit", size)
            parameter("offset", offset)
            parameter("sort", "relevance")
        }.bodyAsText()
    }

    companion object {
        const val SEARCH_URL = "https://asl.api.hofer.at/commerce/v3/product-search"
        private const val WEB_BASE = "https://www.hofer.at/produkt/"
        private val ZONE = TimeZone.of("Europe/Vienna")

        /**
         * Hofer's search adds products that share only a few letters (of 30 hits for "milch" 15 were milk, on 23.12.2026),
         * so one request asks for as many as it can. The search screen drops the rest.
         */
        private const val SEARCH_SIZE = 60
        private const val MORE_PAGES = 2
        private const val PAGE_END = 20

        private val PIECES = Regex("""^(\d+) pro Stück\b""", RegexOption.IGNORE_CASE)

        /**
         * What the products of a department are, where their names don't say it: "MILSANI Gouda" for "käse". Departments
         * that mix things ("Milchprodukte") or are only a season or a price ("Weihnachten") say nothing.
         */
        private val DEPARTMENT_WORDS = mapOf(
            "käse und aufstriche" to "Käse", "geflügel" to "Geflügel", "schwein" to "Schweinefleisch", "rind" to "Rindfleisch",
            "faschiertes" to "Faschiertes", "fisch und meeresfrüchte" to "Fisch", "wurst und wurstwaren" to "Wurst",
            "dauerwurst und speck" to "Dauerwurst", "streichwurst und pasteten" to "Streichwurst", "würstel" to "Würstel",
            "brot und gebäck" to "Gebäck",
        )

        /** The only page sizes the API accepts. */
        val PAGE_SIZES = listOf(12, 16, 24, 30, 32, 48, 60)

        /** The smallest allowed page size that holds [limit] results, at most 60. */
        fun pageSize(limit: Int): Int = PAGE_SIZES.firstOrNull { it >= limit } ?: PAGE_SIZES.last()

        fun parseSearchResponse(body: String, today: LocalDate): List<Offer> {
            val root = lenientJson.parseToJsonElement(body).obj() ?: return emptyList()
            return root["data"].arr().orEmpty().mapNotNull { parseItem(it, today) }
        }

        fun parseItem(element: JsonElement, today: LocalDate): Offer? {
            val item = element.obj() ?: return null
            val sku = item.string("sku") ?: return null
            if (item.bool("isDropship") == true) return null // not in the stores
            val title = item.string("name")?.trim() ?: return null
            val brand = item.string("brandName")?.trim()
            val name = if (brand == null || title.startsWith(brand, ignoreCase = true)) title else "$brand $title"

            val perKilo = item.double("price", "amount")?.takeIf { isWeighed(item) }
            val price = (perKilo ?: item.double("price", "amountRelevant") ?: item.double("price", "amount"))
                ?.let { Cents(it.toLong()) }?.takeIf { it.value > 0 } ?: return null
            val regular = item.string("price", "wasPriceDisplay")?.let(Cents::parseEuros)?.takeIf { it > price }

            val quantity = if (perKilo != null) Quantity(1000.0, BaseUnit.GRAM) else item.string("sellingSize")?.let(::parseSize)

            val onSale = item.string("onSaleDate")?.let { runCatching { LocalDate.parse(it.take(10)) }.getOrNull() }
            val upcoming = onSale != null && onSale > today
            val categories = item["categories"].arr().orEmpty().mapNotNull { it.obj()?.string("name") }
            val badges = item["badges"].arr().orEmpty().flatMap { badge -> badge.obj()?.get("items").arr().orEmpty().mapNotNull { it.obj()?.string("displayText") } }
            val promoText = when {
                upcoming -> "ab ${ReweProducts.dayMonth(onSale.toString())}"
                regular != null && categories.any { it.contains("dauerhaft günstiger", ignoreCase = true) } -> "Dauerhaft günstiger"
                badges.any { it.equals("Tiefpreisaktion", ignoreCase = true) } -> "Tiefpreisaktion"
                categories.any { it.equals("HOFER PREISWOCHEN", ignoreCase = true) } -> "Preiswoche"
                regular != null -> "Aktion"
                else -> null
            }

            val slug = item.string("urlSlugText")
            val image = item["assets"].arr()?.firstOrNull()?.obj()?.string("url")
                ?.replace("{width}", "500")?.replace("{slug}", slug ?: sku)
            return Offer(
                product = Product(
                    key = ProductKey(Chain.HOFER, sku),
                    name = name,
                    brand = brand,
                    quantity = quantity,
                    gtin = null,
                    imageUrl = image,
                    webUrl = slug?.let { "$WEB_BASE$it-$sku" },
                    keywords = categories.mapNotNull { DEPARTMENT_WORDS[it.lowercase()] }.joinToString(" ").ifEmpty { null },
                ),
                scope = PriceScope.National,
                price = price,
                regularPrice = regular,
                promoText = promoText,
                // an Aktionsartikel that isn't in the stores yet can't be bought today
                available = !upcoming && item.bool("discontinued") != true,
            )
        }

        /** Sold by weight, so that price.amount is for one kilo. */
        private fun isWeighed(item: JsonObject): Boolean = item.string("weightType").let { it != null && it != "0" } &&
            item.string("price", "perUnitDisplay")?.let(QuantityParser::parse)?.unit == BaseUnit.GRAM

        /** "400 g per Stück" -> 400 g, "87 pro Stück" -> 87 pieces; "per Packung" says nothing about the size. */
        private fun parseSize(text: String): Quantity? {
            PIECES.find(text.trim())?.let { return Quantity(it.groupValues[1].toDouble(), BaseUnit.PIECE) }
            return text.substringBefore(" per ").trim().takeUnless { it.startsWith("per") }?.let(QuantityParser::parse)
        }
    }
}
