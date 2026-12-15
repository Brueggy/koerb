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

/**
 * Lidl Österreich via the website's search API.
 *
 * Known: the old full-catalogue endpoint /p/api/gridboxes/AT/de/ stopped working on 27.03.2025
 * (Heisse Preise). Lidl's sites now search through /q/api/search (assortment, locale, version,
 * fetchsize, offset) and nest products as items[].gridbox.data with the same fields the old API had:
 * productId, fullTitle, price.price, price.oldPrice, price.basePrice.text, keyfacts, canonicalUrl.
 * Austria publishes no GTINs.
 *
 * PHASE 1: confirm URL, parameters and shape against a live response; replace the test fixture.
 */
class LidlSource(
    private val http: HttpClient,
    private val gate: PoliteGate = PoliteGate(),
) : ChainSource {
    override val chain = Chain.LIDL

    override suspend fun search(query: String, region: RegionContext, limit: Int): List<Offer> {
        val body = gate.pass {
            http.get(SEARCH_URL) {
                parameter("q", query)
                parameter("assortment", "AT")
                parameter("locale", "de_AT")
                parameter("version", "v2.0.0")
                parameter("fetchsize", limit)
                parameter("offset", 0)
            }.bodyAsText()
        }
        return parseSearchResponse(body)
    }

    companion object {
        const val SEARCH_URL = "https://www.lidl.at/q/api/search" // UNVERIFIED
        private const val WEB_BASE = "https://www.lidl.at"

        fun parseSearchResponse(body: String): List<Offer> {
            val root = lenientJson.parseToJsonElement(body)
            val items: List<JsonElement> =
                root.arr()?.toList() // old gridboxes API: plain array of products
                    ?: root.obj()?.get("items").arr()?.map { it.obj()?.at("gridbox", "data") ?: it }
                    ?: emptyList()
            return items.mapNotNull(::parseItem)
        }

        fun parseItem(element: JsonElement): Offer? {
            val item = element.obj() ?: return null
            val id = item.firstString("productId", "erpNumber", "itemId") ?: return null
            val title = item.firstString("fullTitle", "title") ?: return null
            val supplemental = item.string("keyfacts", "supplementalDescription")
            val name = listOfNotNull(supplemental, title).joinToString(" ")

            val price = item.double("price", "price")?.let(Cents::ofEuros) ?: return null
            if (price.value <= 0) return null
            val old = item.double("price", "oldPrice")?.let(Cents::ofEuros)
            val discount = item.string("price", "discount", "discountText")
                ?: item.string("price", "discount", "percentageDiscount")?.let { "-$it %" }

            val image = item.string("image") ?: item["imageList"].arr()?.firstOrNull()?.let {
                (it as? JsonPrimitive)?.content ?: it.obj()?.string("image")
            }
            return Offer(
                product = Product(
                    key = ProductKey(Chain.LIDL, id),
                    name = name,
                    brand = item.string("brand", "name") ?: supplemental,
                    quantity = item.string("price", "basePrice", "text")?.let(::parseBasePriceText),
                    gtin = null,
                    imageUrl = image,
                    webUrl = item.string("canonicalUrl")?.let { if (it.startsWith("http")) it else WEB_BASE + it },
                ),
                scope = PriceScope.National,
                price = price,
                regularPrice = old?.takeIf { it > price },
                promoText = discount,
            )
        }

        /** "500 g (1 kg = 3,98)", "je 0,5 l", "per kg", "1 kg = 3,98" -> package size. */
        internal fun parseBasePriceText(text: String): Quantity? {
            val head = text.substringBefore("(").substringBefore("=").trim().lowercase()
            if (head == "per kg" || head == "je kg") return QuantityParser.of(1.0, "kg")
            return QuantityParser.parse(head)
        }
    }
}
