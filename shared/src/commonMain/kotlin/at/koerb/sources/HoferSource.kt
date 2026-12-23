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
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.todayIn
import kotlinx.serialization.json.JsonElement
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
 *  - notForSale is true for every product (Hofer has no online shop), so it is ignored. No GTINs.
 */
class HoferSource(
    private val http: HttpClient,
    private val gate: PoliteGate = PoliteGate(),
    private val clock: Clock = Clock.System,
) : ChainSource {
    override val chain = Chain.HOFER

    override suspend fun search(query: String, region: RegionContext, limit: Int): List<Offer> =
        parseSearchResponse(load(query, 0, pageSize(maxOf(limit, SEARCH_SIZE))), clock.todayIn(ZONE))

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
            val title = item.string("name")?.trim() ?: return null
            val brand = item.string("brandName")?.trim()
            val name = if (brand == null || title.startsWith(brand, ignoreCase = true)) title else "$brand $title"

            val price = (item.double("price", "amountRelevant") ?: item.double("price", "amount"))
                ?.let { Cents(it.toLong()) }?.takeIf { it.value > 0 } ?: return null
            val regular = item.string("price", "wasPriceDisplay")?.let(Cents::parseEuros)?.takeIf { it > price }

            // "400 g per Stück" -> 400 g; "per Packung" says nothing about the size
            val quantity = item.string("sellingSize")?.substringBefore(" per ")?.trim()
                ?.takeUnless { it.startsWith("per") }?.let(QuantityParser::parse)

            val onSale = item.string("onSaleDate")?.let { runCatching { LocalDate.parse(it.take(10)) }.getOrNull() }
            val upcoming = onSale != null && onSale > today
            val categories = item["categories"].arr().orEmpty().mapNotNull { it.obj()?.string("name") }
            val promoText = when {
                upcoming -> "ab ${ReweProducts.dayMonth(onSale.toString())}"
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
                ),
                scope = PriceScope.National,
                price = price,
                regularPrice = regular,
                promoText = promoText,
                // an Aktionsartikel that isn't in the stores yet can't be bought today
                available = !upcoming && item.bool("discontinued") != true,
            )
        }
    }
}
