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
import io.ktor.client.request.accept
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Lidl Österreich via the website's search API.
 *
 * Verified live on 17.12.2026 (captured in ChainSourcesTest):
 *  - GET /q/api/search?q=&assortment=AT&locale=de_AT&version=v2.0.0&fetchsize=&offset=
 *    (the old full-catalogue endpoint /p/api/gridboxes/AT/de/ stopped working on 27.03.2025).
 *  - `{"numFound","items":[{"gridbox":{"data":{…},"meta":{"ean"}}}]}`, or `{"resultType":"empty"}` without hits.
 *  - data: productId, fullTitle (brand included), keyfacts.title, brand.name, price.price, price.oldPrice,
 *    price.packaging.text ("Je 1 l"), canonicalUrl, storeStartDate / storeEndDate (epoch seconds),
 *    stockAvailability.badgeInfo.badges[].text ("in der Filiale von 21.12. - 22.12.").
 *  - meta.ean is the GTIN.
 *  - The answer has Lidl's own type, application/mindshift.search+json;version=2. A request that accepts only
 *    application/json gets HTTP 401 with an empty body (found 22.12.2026), so this adapter accepts any type.
 *  - Everything on sale: the same call without `q`, with category.id=[FOOD_CATEGORY] ("Essen & Trinken", the value
 *    in the capture's category facet; maxfetchsize is 1000). Körb hasn't sent this one yet; two public projects do.
 *  - Lidl's website lists only its weekly offers, not the regular range: "milch" finds 2 items, both an offer
 *    that starts in a few days. Such items count as not available until their start date.
 */
class LidlSource(
    private val http: HttpClient,
    private val gate: PoliteGate = PoliteGate(),
    private val clock: Clock = Clock.System,
) : ChainSource {
    override val chain = Chain.LIDL

    override suspend fun search(query: String, region: RegionContext, limit: Int): List<Offer> =
        parseSearchResponse(load(query, 0, limit), clock.now())

    override suspend fun searchPage(query: String, region: RegionContext, page: Int): SearchPage {
        val body = load(query, page * PAGE_SIZE, PAGE_SIZE)
        return SearchPage.of(parseSearchResponse(body, clock.now()), intIn(body, "numFound"), page, PAGE_SIZE)
    }

    override val hasSalesList: Boolean get() = true

    override suspend fun salesPage(region: RegionContext, page: Int): SearchPage {
        val body = load(null, page * LIST_PAGE_SIZE, LIST_PAGE_SIZE)
        return SearchPage.of(parseSearchResponse(body, clock.now()), intIn(body, "numFound"), page, LIST_PAGE_SIZE)
    }

    /** Without a [query]: all food. */
    private suspend fun load(query: String?, offset: Int, size: Int): String = gate.pass {
        http.get(SEARCH_URL) {
            accept(ContentType.Any)
            if (query != null) parameter("q", query.trim()) else parameter("category.id", FOOD_CATEGORY)
            parameter("assortment", "AT")
            parameter("locale", "de_AT")
            parameter("version", "v2.0.0")
            parameter("fetchsize", size)
            parameter("offset", offset)
        }.bodyAsText()
    }

    companion object {
        const val SEARCH_URL = "https://www.lidl.at/q/api/search"
        private const val PAGE_SIZE = 50
        private const val LIST_PAGE_SIZE = 100

        /** "Essen & Trinken" */
        const val FOOD_CATEGORY = "10068374"
        private const val WEB_BASE = "https://www.lidl.at"

        fun parseSearchResponse(body: String, now: Instant = Clock.System.now()): List<Offer> {
            val root = lenientJson.parseToJsonElement(body)
            // old gridboxes API: a plain array of products; current API: items[].gridbox.{data, meta}
            root.arr()?.let { products -> return products.mapNotNull { parseItem(it, null, now) } }
            return root.obj()?.get("items").arr().orEmpty().mapNotNull { element ->
                val gridbox = element.obj()?.get("gridbox").obj()
                parseItem(gridbox?.get("data") ?: element, gridbox?.get("meta").obj(), now)
            }
        }

        fun parseItem(element: JsonElement, meta: JsonObject? = null, now: Instant = Clock.System.now()): Offer? {
            val item = element.obj() ?: return null
            val id = item.firstString("productId", "erpNumber", "itemId") ?: return null
            val title = item.firstString("fullTitle", "title") ?: item.string("keyfacts", "title") ?: return null
            val supplemental = item.string("keyfacts", "supplementalDescription")
            val brand = item.string("brand", "name") ?: supplemental
            val prefix = supplemental ?: brand
            val name = if (prefix == null || title.contains(prefix, ignoreCase = true)) title else "$prefix $title"

            val price = item.double("price", "price")?.let(Cents::ofEuros) ?: return null
            if (price.value <= 0) return null
            val old = item.double("price", "oldPrice")?.let(Cents::ofEuros)
            val discount = item.string("price", "discount", "discountText")
                ?: item.string("price", "discount", "percentageDiscount")?.let { "-$it %" }
            val badge = item.at("stockAvailability", "badgeInfo", "badges").arr()?.firstOrNull()?.obj()?.string("text")

            // a weekly offer that starts later can't be bought yet
            val startsAt = item.double("storeStartDate")?.let { Instant.fromEpochSeconds(it.toLong()) }
            val upcoming = startsAt != null && startsAt > now

            val image = item.string("image") ?: item.string("image_V1", "image") ?: item["imageList"].arr()?.firstOrNull()?.let {
                (it as? JsonPrimitive)?.content ?: it.obj()?.string("image")
            }
            val sizeText = item.string("price", "basePrice", "text") ?: item.string("price", "packaging", "text")
            return Offer(
                product = Product(
                    key = ProductKey(Chain.LIDL, id),
                    name = name,
                    brand = brand,
                    quantity = sizeText?.let(::parseBasePriceText),
                    gtin = meta?.string("ean"),
                    imageUrl = image,
                    webUrl = item.string("canonicalUrl")?.let { if (it.startsWith("http")) it else WEB_BASE + it },
                ),
                scope = PriceScope.National,
                price = price,
                regularPrice = old?.takeIf { it > price },
                promoText = if (upcoming) badge ?: discount else discount ?: badge,
                available = !upcoming,
            )
        }

        /** "500 g (1 kg = 3,98)", "je 0,5 l", "Je 1 l", "per kg", "1 kg = 3,98" -> package size. */
        internal fun parseBasePriceText(text: String): Quantity? {
            val head = text.substringBefore("(").substringBefore("=").trim().lowercase()
            if (head == "per kg" || head == "je kg") return QuantityParser.of(1.0, "kg")
            return QuantityParser.parse(head)
        }
    }
}
