package at.koerb.sources

import at.koerb.model.Cents
import at.koerb.model.Chain
import at.koerb.model.MultiBuy
import at.koerb.model.Offer
import at.koerb.model.PriceScope
import at.koerb.model.Product
import at.koerb.model.ProductKey
import at.koerb.model.Quantity
import at.koerb.model.QuantityParser
import at.koerb.model.RegionContext
import at.koerb.refresh.RefreshPolicy
import io.ktor.client.HttpClient
import io.ktor.client.request.accept
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import kotlinx.datetime.LocalDate
import kotlinx.datetime.format
import kotlinx.datetime.format.char
import kotlinx.datetime.toLocalDateTime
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
 *    price.packaging.text (the size: "Je 1 l", "Je 24x 0,5 l", "Z.B.: 500 g"), price.basePrice.text (the price per
 *    kg or l: "1 kg = 9.16"), canonicalUrl, storeStartDate / storeEndDate (epoch seconds),
 *    stockAvailability.badgeInfo.badges[].text ("in der Filiale von 21.12. - 22.12.").
 *  - meta.ean is the GTIN.
 *  - The answer has Lidl's own type, application/mindshift.search+json;version=2. A request that accepts only
 *    application/json gets HTTP 401 with an empty body (found 22.12.2026), so this adapter accepts any type.
 *  - "Ab 4 Stk. je 250 ml (Einzeln = 1.59)" and "Bei 6 Stk. je …" (packaging, 23.12.2026): price.price only counts from
 *    4 items on, one costs 1.59. In "Je 20x 0,5 l (Einzeln = 1.34)" the price is the crate's and 1.34 a bottle's.
 *    The single price can also stand in price.basePrice.text ("1 kg = 5.20 | Einzeln = 0.75"), or only in price.oldPrice.
 *  - price.oldPrice is Lidl's own normal price. A manufacturer's recommended price only comes as price.discount.deletedPrice
 *    with fromRecommendedPrice, and isn't used here. (This and the next points: a public project's copy of 10.11.2026.)
 *  - keyfacts.description is an HTML list of remarks; "Verschiedene Sorten" is said only there.
 *  - Offers only for Lidl Plus users have no price.price, just lidlPlus[].price in the same form ("Ab 2 Stk. je 200 g
 *    (Einzeln = 2.99)": the single price is for everyone). Its oldPrice can be the recommended price without saying so
 *    (Pepsi, Sprite), so it isn't used. What everyone pays is regionsPrices."1".currentLidlPlusPrice.price.oldPrice, unless
 *    its discount says fromRecommendedPrice or fromNormalPriceForLidlPlus: in all 9 offers of 10.11.2026 that have both
 *    prices it equals price.oldPrice.
 *  - Offers for everyone can have an even lower lidlPlus[].price.
 *  - "Je 12 Stück (Sortimentsprodukt: 10 Stk. = 2.66)", in packaging or basePrice: the price of the pack Lidl always has.
 *  - keyfacts.supplementalDescription is a note in HTML ("<p>REGIONAL ERH&Auml;LTLICH</p>"), or the brand in the old API.
 *  - Everything on sale: the same call without `q`, with category.id=[FOOD_CATEGORY] ("Essen & Trinken", the value
 *    in the capture's category facet; maxfetchsize is 1000). Tried on the phone on 23.12.2026: 92 offers.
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

    override fun refreshQueries(product: Product): List<String> = listOf(product.name.removeSuffix(SEVERAL_KINDS))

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

        /** Added to the name of an offer for all kinds of a product; Lidl's search doesn't know these words. */
        private const val SEVERAL_KINDS = " versch. Sorten"
        private val severalKinds = Regex("versch(?:iedene|\\.)\\s*sorten", RegexOption.IGNORE_CASE)
        private const val WEB_BASE = "https://www.lidl.at"
        private const val LIDL_PLUS_ONLY = MultiBuy.ONLY_WITH_APP
        private val dayMonth = LocalDate.Format { day(); char('.'); monthNumber(); char('.') }

        fun parseSearchResponse(body: String, now: Instant = Clock.System.now()): List<Offer> {
            val root = lenientJson.parseToJsonElement(body.replace('\u00a0', ' ').replace("\\u00a0", " ").replace("\\u00A0", " "))
            // old gridboxes API: a plain array of products; current API: items[].gridbox.{data, meta}
            root.arr()?.let { products -> return products.mapNotNull { parseItem(it, null, now) } }
            return root.obj()?.get("items").arr().orEmpty().flatMap { element ->
                val gridbox = element.obj()?.get("gridbox").obj()
                val item = gridbox?.get("data") ?: element
                val offer = parseItem(item, gridbox?.get("meta").obj(), now)
                val today = now.toLocalDateTime(RefreshPolicy.ZONE).date
                val over = offer?.validUntil?.let { it < today } == true
                listOfNotNull(if (over) offer.over(today) else offer, offer?.let { usualPack(it, item, now) })
            }
        }

        private val usualPackPrice = Regex("""sortimentsprodukt:\s*([^=|()]+?)\s*=\s*(\d+(?:[.,]\d+)?)""", RegexOption.IGNORE_CASE)

        /** The pack that Lidl always has, named next to the [offer] for a bigger one. */
        private fun usualPack(offer: Offer, item: JsonElement, now: Instant): Offer? {
            val price = item.obj()?.get("price").obj()
            val texts = listOfNotNull(price?.string("packaging", "text"), price?.string("basePrice", "text"))
            val (size, euros) = texts.firstNotNullOfOrNull { usualPackPrice.find(it) }?.destructured ?: return null
            val quantity = parseSize(size) ?: return null
            return Offer(
                product = offer.product.copy(
                    key = ProductKey(Chain.LIDL, "${offer.product.key.chainProductId}-${quantity.label()}"),
                    quantity = quantity, gtin = null, webUrl = null,
                ),
                scope = PriceScope.NormalPrice(now.toLocalDateTime(RefreshPolicy.ZONE).date),
                price = Cents.parseEuros(euros)?.takeIf { it.value > 0 } ?: return null,
            )
        }

        fun parseItem(element: JsonElement, meta: JsonObject? = null, now: Instant = Clock.System.now()): Offer? {
            val item = element.obj() ?: return null
            val id = item.firstString("productId", "erpNumber", "itemId") ?: return null
            // "- Eier aus Bodenhaltung" with the brand "-": it has none
            val title = (item.firstString("fullTitle", "title") ?: item.string("keyfacts", "title"))?.removePrefix("- ") ?: return null
            val note = item.string("keyfacts", "supplementalDescription")
            val supplemental = note?.takeUnless { '<' in it }
            val regional = "nur regional erhältlich".takeIf { note?.contains("regional", ignoreCase = true) == true }
            val brand = item.string("brand", "name")?.takeIf { it != "-" } ?: supplemental
            val prefix = supplemental ?: brand
            val fullName = if (prefix == null || title.contains(prefix, ignoreCase = true)) title else "$prefix $title"
            val several = item.string("keyfacts", "description")?.let(severalKinds::containsMatchIn) == true
            val name = if (several) fullName + SEVERAL_KINDS else fullName

            val forAll = item["price"].obj()?.takeIf { it.double("price") != null }
            val prices = forAll ?: item["lidlPlus"].arr()?.firstOrNull()?.obj()?.get("price").obj() ?: return null
            val shown = prices.double("price")?.let(Cents::ofEuros) ?: return null
            if (shown.value <= 0) return null
            val packaging = prices.string("packaging", "text")
            val old = forAll?.double("oldPrice")?.let(Cents::ofEuros)
            val deal = packaging?.let { quantityDeal(it, prices.string("basePrice", "text"), old, shown) }
            val forOthers = if (forAll == null && deal == null) priceForOthers(item)?.takeIf { it > shown } else null
            val price = deal?.single ?: forOthers ?: shown
            val withPlus = if (forAll == null) forOthers?.let { shown } else plusPrice(item)?.takeIf { it < shown }
            val plusOnly = LIDL_PLUS_ONLY.takeIf { forAll == null && forOthers == null }
            val plusText = plusOnly ?: withPlus?.let { "mit Lidl Plus ${it.format()}" }
            val discount = forAll?.string("discount", "discountText")
                ?: forAll?.string("discount", "percentageDiscount")?.let { "-$it %" }
            val badge = item.at("stockAvailability", "badgeInfo", "badges").arr()?.firstOrNull()?.obj()?.string("text")

            // a weekly offer that starts later can't be bought yet
            val startsAt = item.double("storeStartDate")?.let { Instant.fromEpochSeconds(it.toLong()) }
            val upcoming = startsAt != null && startsAt > now
            val endsOn = item.double("storeEndDate")?.let { Instant.fromEpochSeconds(it.toLong()).toLocalDateTime(RefreshPolicy.ZONE).date }

            val image = item.string("image") ?: item.string("image_V1", "image") ?: item["imageList"].arr()?.firstOrNull()?.let {
                (it as? JsonPrimitive)?.content ?: it.obj()?.string("image")
            }
            val offerText = deal?.text ?: discount
            return Offer(
                product = Product(
                    key = ProductKey(Chain.LIDL, id),
                    name = name,
                    brand = brand,
                    quantity = packaging?.let(::parseSize) ?: prices.string("basePrice", "text")?.let(::parseSize),
                    gtin = meta?.string("ean"),
                    imageUrl = image,
                    webUrl = item.string("canonicalUrl")?.let { if (it.startsWith("http")) it else WEB_BASE + it },
                ),
                scope = PriceScope.National,
                price = price,
                regularPrice = old?.takeIf { it > price },
                promoText = when {
                    upcoming && deal != null -> listOfNotNull(deal.text, plusText, badge, regional)
                    upcoming -> listOfNotNull(plusText, badge ?: offerText, regional)
                    else -> {
                        val until = endsOn?.let { " bis ${it.format(dayMonth)}" }.orEmpty()
                        listOfNotNull(offerText?.plus(until) ?: badge.takeIf { plusText == null }, plusText?.let { if (offerText == null) it + until else it }, regional)
                    }
                }.joinToString(" · ").ifEmpty { null },
                available = !upcoming,
                validUntil = endsOn,
                isUsualPrice = forAll == null && (deal != null || forOthers != null),
            )
        }

        /** What customers without Lidl Plus pay for something that is only on offer with it. */
        private fun priceForOthers(item: JsonObject): Cents? {
            val price = item.at("regionsPrices", "1", "currentLidlPlusPrice", "price").obj() ?: return null
            val isOther = price.bool("discount", "fromRecommendedPrice") == false && price.bool("discount", "fromNormalPriceForLidlPlus") == false
            return price.double("oldPrice")?.takeIf { isOther }?.let(Cents::ofEuros)
        }

        private fun plusPrice(item: JsonObject): Cents? =
            item["lidlPlus"].arr()?.firstOrNull()?.obj()?.double("price", "price")?.let(Cents::ofEuros)?.takeIf { it.value > 0 }

        /** What one item costs and the deal in words that MultiBuy reads. */
        private class QuantityDeal(val single: Cents, val text: String)

        private val dealText = Regex("""(ab|bei)\s+(\d+)\s*stk\.?\s*je\b""", RegexOption.IGNORE_CASE)
        private val singlePrice = Regex("""einzeln\s*=\s*(\d+(?:[.,]\d+)?)""", RegexOption.IGNORE_CASE)

        /**
         * "Ab 4 Stk. je 250 ml (Einzeln = 1.59)", where [each] is the price per item from 4 on. The single price is
         * sometimes in [basePrice] instead, or it's the [old] one.
         */
        private fun quantityDeal(packaging: String, basePrice: String?, old: Cents?, each: Cents): QuantityDeal? {
            val (word, number) = dealText.find(packaging)?.destructured ?: return null
            val count = number.toIntOrNull()?.takeIf { it >= 2 } ?: return null
            val named = listOfNotNull(packaging, basePrice).firstNotNullOfOrNull { singlePrice.find(it) }?.groupValues?.get(1)
            val single = (named?.let(Cents::parseEuros) ?: old)?.takeIf { it > each } ?: return null
            // "Bei 6 Stk.": only full sets
            val fullSets = word.equals("bei", ignoreCase = true)
            return QuantityDeal(single, if (fullSets) "$count um ${Cents(each.value * count).format()}" else "ab $count Stk je ${each.format()}")
        }

        private val severalSizes = Regex("""\d\s*/\s*\d""")

        /**
         * "Je 1 l", "Je 24x 0,5 l (Einzeln = 1.34)", "Ab 2 Stk. je 275 g (…)", "Z.B.: 500 g", "Je kg", "500 g (1 kg = 3,98)" ->
         * package size. None for "1 kg = 9.16" (that's the price per kg) and for "Je 190/200 g" (depends on the kind).
         */
        internal fun parseSize(text: String): Quantity? {
            val head = text.substringBefore("(").substringBefore("|").trim()
            return if ('=' in head || severalSizes.containsMatchIn(head)) null else QuantityParser.parse(head)
        }
    }
}
