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
import kotlinx.serialization.json.JsonObject

/**
 * SPAR / EUROSPAR / INTERSPAR via the FACT-Finder search behind interspar.at.
 * Endpoint and field names taken from Heisse Preise (stores/spar.js, working Feb 2026).
 *
 * BROKEN as of 15.12.2026: the live test got HTTP 400 "Channel 'products_lmos_at' does not exist".
 * The FACT-Finder host still answers, so Spar most likely only renamed the channel.
 * PHASE 1: find the new channel (watch interspar.at's search requests in the browser), then confirm the
 * field names against a live response; the promo field names are guesses (see [parseHit]).
 */
class SparSource(
    private val http: HttpClient,
    private val gate: PoliteGate = PoliteGate(),
) : ChainSource {
    override val chain = Chain.SPAR

    override suspend fun search(query: String, region: RegionContext, limit: Int): List<Offer> {
        val body = gate.pass {
            http.get(SEARCH_URL) {
                parameter("query", query)
                parameter("q", query)
                parameter("page", 1)
                parameter("hitsPerPage", limit)
            }.bodyAsText()
        }
        return parseSearchResponse(body)
    }

    companion object {
        const val SEARCH_URL = "https://search-spar.spar-ics.com/fact-finder/rest/v4/search/products_lmos_at" // channel gone, see above
        private const val WEB_BASE = "https://www.interspar.at"

        fun parseSearchResponse(body: String): List<Offer> {
            val root = lenientJson.parseToJsonElement(body).obj() ?: return emptyList()
            // Heisse Preise handles both shapes: {"hits":[...]} and {"hits":{"hits":[...]}}.
            val hits = root["hits"].arr() ?: root["hits"].obj()?.get("hits").arr() ?: return emptyList()
            return hits.mapNotNull { parseHit(it) }
        }

        fun parseHit(hit: JsonElement): Offer? {
            val values: JsonObject = hit.obj()?.get("masterValues").obj() ?: return null
            val id = values.firstString("product-number", "code") ?: return null
            val title = values.string("title")
            val shortDescription = values.firstString("short-description", "name")
            val name = listOfNotNull(title, shortDescription).joinToString(" ").ifBlank { return null }

            val isWeighted = values.string("item-type") == "WeightProduct"
            val pricePerUnit = values.string("price-per-unit") // e.g. "€3.98/KG"
            val listedPrice = values.double("price")?.let(Cents::ofEuros) ?: values.string("price")?.let(Cents::parseEuros)
            val price = if (isWeighted) pricePerUnit?.substringBefore('/')?.let(Cents::parseEuros) ?: listedPrice else listedPrice
            if (price == null || price.value <= 0) return null

            val quantity: Quantity? = when {
                isWeighted -> QuantityParser.of(1.0, pricePerUnit?.substringAfter('/', "kg") ?: "kg")
                else -> values.firstString("short-description-3", "short-description-2")
                    ?.replace(" EINWEG", "")?.replace(" MEHRWEG", "")
                    ?.let(QuantityParser::parse)
                    ?: shortDescription?.let(QuantityParser::parse)
            }

            // UNVERIFIED keys: whichever the live API uses for the struck-through price and promo label.
            val regular = values.firstDouble("regular-price", "strike-price", "old-price", "original-price")?.let(Cents::ofEuros)
            val promoText = values.firstString("promotion-text", "promotionText", "badge-text", "sales-message")

            val url = values.string("url")?.let { if (it.startsWith("http")) it else WEB_BASE + it }
            return Offer(
                product = Product(
                    key = ProductKey(Chain.SPAR, id),
                    name = name,
                    brand = title,
                    quantity = quantity,
                    gtin = values.firstString("ean", "gtin"),
                    imageUrl = values.firstString("image-url", "imageURL"),
                    webUrl = url,
                ),
                scope = PriceScope.National,
                price = price,
                regularPrice = regular?.takeIf { it > price },
                promoText = promoText,
            )
        }
    }
}
