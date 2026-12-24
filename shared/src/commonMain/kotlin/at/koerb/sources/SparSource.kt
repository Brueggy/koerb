package at.koerb.sources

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
import at.koerb.compare.ProductName
import at.koerb.sales.SaleLine
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * SPAR / EUROSPAR / INTERSPAR via the product search behind the SPAR app and spar.at's "Produktwelt"
 * (api-scp.spar-ics.com). Verified 17.12.2026 against captured live JSON (see SourcesAndScanTest).
 *
 * The old FACT-Finder channel (search-spar.spar-ics.com/…/products_lmos_at) died in September 2026.
 * spar.at's own pages sit behind a Cloudflare browser check; this API host has none, and Körb never tries
 * to get past such a check.
 *
 * Response: `{"hits":[{"id":"AT2020000711179","masterValues":{productId, name1 (brand), name2 (name),
 * name3 (size, e.g. "400 G"), slug, productImage_assetUrl, geoInformation:[{market, geoValues:{calculatedPrice,
 * basePrice, stattPrice, comparisonPrice_price/_unit (per kg / l), mengenRabatt, promotionBadgeText,
 * inAngebot, hasAktionsPrice, isPreisGesenkt, …}}]}}], "totalHits", "paging", "facets"}`.
 * - `productId` is the same number as the old `product-number`, so the Heisse Preise history still matches.
 * - Multi-buy deals ("Mengenvorteil ab 2 Stk. je"): `calculatedPrice` only applies from 2 items on; one item
 *   costs `basePrice`, so that is the price and the deal goes into the promo text.
 * - Weighed counter products ("1 KG") sometimes carry their price per 100 g; the per-kg comparison price
 *   tells which, and such prices are scaled to per kg.
 * - Everything on sale: the button "Im Angebot" of the Produktwelt (22.12.2026, opened once in a browser) sends
 *   GET …/search/v1/navigation?query=*&sort=Relevancy:asc&page=1&marketId=8999&filter=inAngebot:true
 *   &filter=pwCategoryIds:lebensmittel&hitsPerPage=32. "getraenke" is the name of that department's page. Tried on the
 *   phone on 23.12.2026: 950 offers in food (30 pages) and 552 in drinks (18 pages).
 * - The shop never sends more than 32 hits per page, whatever `hitsPerPage` says (search and navigation, 23.12.2026);
 *   `paging.pageCount` is the number of pages at the size it really used.
 * - Some names leave out the kind: the white Monster can is "Monster Energy" + "Energy Drink zero sugar", and only its
 *   `slug` says "monster-energy-drink-ultra-white" (product 2020005440838, 23.12.2026), see [ProductName.completed].
 *   The search only looks at the names, so it finds that can for "monster energy", not for "monster ultra white".
 * - `geoValues.available` is false for every product (online ordering, which Spar doesn't offer), so it is ignored.
 */
class SparSource(
    private val http: HttpClient,
    private val gate: PoliteGate = PoliteGate(),
) : ChainSource {
    override val chain = Chain.SPAR

    override suspend fun search(query: String, region: RegionContext, limit: Int): List<Offer> = parseSearchResponse(load(query, 0, limit))

    override suspend fun searchPage(query: String, region: RegionContext, page: Int): SearchPage {
        val body = load(query, page, PAGE_SIZE)
        return SearchPage(parseSearchResponse(body), hasMore(body, page))
    }

    /** A name completed from the slug isn't one that Spar's search finds; the brand's products include it. */
    override fun refreshQueries(product: Product): List<String> {
        // "Niem.  Schwedenbomben 6 Stk" is the whole name as the shop knows it
        val tillName = product.brand?.takeIf { brand -> brand.any(Char::isDigit) || brand.split(' ').count { it.isNotEmpty() } > 3 }
        return listOfNotNull(tillName, product.name, product.brand?.takeUnless { SaleLine.isStoreBrand(chain, it) }).distinct()
    }

    override val hasSalesList: Boolean get() = true

    override suspend fun salesPage(region: RegionContext, page: Int): SearchPage {
        val (department, number) = DEPARTMENTS.at(page)
        val body = gate.pass {
            http.get(LIST_URL) {
                parameter("query", "*")
                parameter("sort", "Relevancy:asc")
                parameter("page", number + 1)
                parameter("marketId", MARKET_ID)
                parameter("filter", "inAngebot:true")
                parameter("showPermutedSearchParams", false)
                parameter("filter", "pwCategoryIds:$department")
                parameter("hitsPerPage", PAGE_SIZE)
            }.bodyAsText()
        }
        return DEPARTMENTS.answer(onlySales(chain, parseSearchResponse(body)), hasMore(body, number), page)
    }

    /** By the shop's own count of pages, in case it gives fewer hits per page than asked for. */
    private fun hasMore(body: String, page: Int): Boolean {
        val pages = intIn(body, "paging", "pageCount")
        return if (pages != null) page + 1 < pages else (page + 1) * PAGE_SIZE < (intIn(body, "totalHits") ?: 0)
    }

    private suspend fun load(query: String, page: Int, size: Int): String = gate.pass {
        http.get(SEARCH_URL) {
            parameter("query", query)
            parameter("page", page + 1) // Spar counts from 1
            parameter("marketId", MARKET_ID)
            parameter("showPermutedSearchParams", false)
            parameter("hitsPerPage", size)
        }.bodyAsText()
    }

    companion object {
        const val SEARCH_URL = "https://api-scp.spar-ics.com/ecom/pw/v1/search/v1/search"

        /** The price list spar.at's Produktwelt uses when no store is chosen. */
        const val MARKET_ID = "8999"
        const val LIST_URL = "https://api-scp.spar-ics.com/ecom/pw/v1/search/v1/navigation"
        private const val PAGE_SIZE = 32
        private val DEPARTMENTS = Departments("lebensmittel", "getraenke")
        private const val WEB_BASE = "https://www.spar.at/produktwelt/"
        private val SLUG_ID = Regex("-p\\d+$")

        fun parseSearchResponse(body: String): List<Offer> {
            val root = lenientJson.parseToJsonElement(body).obj() ?: return emptyList()
            return root["hits"].arr().orEmpty().mapNotNull(::parseHit)
        }

        fun parseHit(hit: JsonElement): Offer? {
            val values: JsonObject = hit.obj()?.get("masterValues").obj() ?: return null
            val id = values.string("productId") ?: hit.obj()?.string("id")?.removePrefix("AT") ?: return null
            val brand = values.string("name1")?.trim()?.ifBlank { null }
            val title = values.string("name2")?.trim()?.ifBlank { null }
            val slug = values.string("slug")
            val name = ProductName.completed(brand, title, slug.orEmpty().replace(SLUG_ID, "")).ifBlank { return null }
            val markets = values["geoInformation"].arr().orEmpty().mapNotNull { it.obj() }
            val geo = (markets.firstOrNull { it.string("market") == MARKET_ID } ?: markets.firstOrNull())
                ?.get("geoValues").obj() ?: return null
            val stated = values.string("name3")?.let { parseSize(it, geo, title.orEmpty()) } ?: sizeInName(title ?: brand.orEmpty())

            // "displayQuantity": 100, "displayUnit": "g": every price is for that much, whatever pack `name3` names
            val basis = geo.double("displayQuantity")?.let { amount -> geo.string("displayUnit")?.let { QuantityParser.of(amount, it) } }
            val weighed = basis != null && basis != stated && basis.unit != BaseUnit.PIECE && basis.amount == 100.0
            val factor = if (weighed) 10 else per100gFactor(geo.double("calculatedPrice"), geo.double("comparisonPrice_price"), stated)
            val bottles = if (weighed) 1 else bottlesInCrate(title ?: brand.orEmpty(), stated, geo)
            val quantity = if (weighed) Quantity(1000.0, basis!!.unit) else stated?.let { it.copy(amount = it.amount * bottles) }
            fun euros(key: String) = geo.double(key)?.takeIf { it > 0.0 }?.let { Cents(Cents.ofEuros(it).value * factor) }
            val current = euros("calculatedPrice")
            val base = euros("basePrice")
            val statt = euros("stattPrice")
            val badge = geo.string("promotionBadgeText")?.trim()?.ifBlank { null }?.let { inCrates(it, bottles) }
            val reduced = listOf("inAngebot", "hasAktionsPrice", "prozentRabatt", "isPreisGesenkt").any { geo.bool(it) == true }

            val price: Cents
            val regular: Cents?
            val promoText: String?
            if (geo.bool("mengenRabatt") == true && base != null) {
                // "Mengenvorteil ab 2 Stk. je € 3,99": one item still costs the base price
                price = base
                regular = null
                val each = current?.takeIf { it < base }?.format()
                // some badges name the price themselves: "Mengenvorteil - ab 2 Stk. je 1,99"
                promoText = listOfNotNull((badge ?: "Mengenvorteil").replace(BADGE_PRICE, "je"), each).joinToString(" ")
            } else {
                price = current ?: base ?: return null
                // without a reduction basePrice can be for another amount: 180 g next to a price per 100 g
                regular = (statt ?: base.takeIf { reduced })?.takeIf { it > price }
                promoText = badge ?: when {
                    geo.bool("isPreisGesenkt") == true -> "Preis gesenkt"
                    geo.bool("hasAppVoucher") == true && regular == null && geo.bool("hasAktionsPrice") != true && geo.bool("prozentRabatt") != true ->
                        "Gutschein in der SPAR-App"
                    geo.bool("hasAktionsPrice") == true || geo.bool("inAngebot") == true || regular != null -> "Aktion"
                    else -> null
                }
            }
            if (price.value <= 0) return null

            return Offer(
                product = Product(
                    key = ProductKey(Chain.SPAR, id),
                    name = name,
                    brand = brand,
                    quantity = quantity,
                    gtin = null, // the search doesn't return barcodes
                    imageUrl = values.string("productImage_assetUrl")?.replace("{size}", "500")?.replace("{ext}", "png"),
                    webUrl = slug?.let { WEB_BASE + it },
                ),
                scope = PriceScope.National,
                price = price,
                regularPrice = regular,
                promoText = promoText,
            )
        }

        private val BADGE_PRICE = Regex("""je\s+(?:€\s*)?\d+[.,]\d{2}\s*€?$""")
        private val THOUSANDS = Regex("""^[1-9]\d{0,2}\.\d{3}\s*(?:ML|G)$""", RegexOption.IGNORE_CASE)

        /**
         * SPAR writes "3.000 ML" for 3 l, but "1.200 KG", "4.700 G" and "5.500 ML" (lip balm) with a decimal point. Its own
         * price per litre or kilo tells which; without one, the size in the name does, or else "ML" and full thousands are the big size.
         */
        private fun parseSize(text: String, geo: JsonObject, name: String): Quantity? {
            val size = QuantityParser.parse(text)
            // "0.730 ML" is 0,73 l
            if (size != null && size.unit == BaseUnit.MILLILITER && size.amount < 1.0) return size.copy(amount = size.amount * 1000)
            if (size == null || !THOUSANDS.matches(text.trim())) return size
            val counted = pricedAmount(geo, size.unit)
            if (counted == null && QuantityParser.parse(name) == size) return size
            val isBig = if (counted != null) counted > size.amount * 30 else size.unit == BaseUnit.MILLILITER || size.amount % 1.0 == 0.0
            return if (isBig) size.copy(amount = size.amount * 1000) else size
        }

        /** How much one gets for the price, by SPAR's own "€ 0,74 per 500 ml". */
        private fun pricedAmount(geo: JsonObject, unit: BaseUnit): Double? {
            val per = geo.double("comparisonPrice_quantity")?.let { amount -> geo.string("comparisonPrice_unit")?.let { QuantityParser.of(amount, it) } }
            val each = geo.double("comparisonPrice_price")?.takeIf { it > 0.0 }
            val price = geo.double("calculatedPrice")
            return if (per == null || per.unit != unit || each == null || price == null) null else price / each * per.amount
        }

        /** Some have their size only in the name: "Spicy Pasta 45g". Not litres (a bin bag holds 20 of them) or "per Packung". */
        private fun sizeInName(name: String): Quantity? =
            QuantityParser.parse(name)?.takeIf { it.unit == BaseUnit.GRAM || it.unit == BaseUnit.PIECE && it.amount > 1.0 }

        private val CRATE = Regex("""\b(\d{1,2})\s*[x×]\s*\d""", RegexOption.IGNORE_CASE)

        /**
         * A crate has the size of one bottle in `name3`: "Märzen 20x0,5l", 500 ML. SPAR's own price per bottle proves it
         * (€ 0,74 for 500 ml of a crate for € 14,80); "Alma 10x150g" at the price of one piece stays one piece.
         */
        private fun bottlesInCrate(name: String, bottle: Quantity?, geo: JsonObject): Int {
            if (bottle == null || bottle.unit != BaseUnit.MILLILITER || bottle.amount <= 0.0) return 1
            val price = geo.double("calculatedPrice") ?: return 1
            val named = CRATE.find(name)?.groupValues?.get(1)?.toIntOrNull()
                // "Tegernseer Hell 20x0,5l" for € 1,29 is one bottle after all
                ?.takeIf { it > 1 && QuantityParser.parse(name) == bottle.copy(amount = bottle.amount * it) && price / it > CHEAPEST_BOTTLE }
            val counted = pricedAmount(geo, bottle.unit)?.let { it / bottle.amount }
            return named ?: CRATE_SIZES.firstOrNull { counted != null && counted in it * 0.98..it * 1.02 } ?: 1
        }

        private const val CHEAPEST_BOTTLE = 0.15

        private val CRATE_SIZES = listOf(20, 24)
        private val FROM_PIECES = Regex("""ab\s*(\d+)\s*Stk""", RegexOption.IGNORE_CASE)

        /** "ab 40 Stk. je" on a crate of 20 means 40 bottles: 2 crates. */
        private fun inCrates(badge: String, bottles: Int): String = badge.replace(FROM_PIECES) { m ->
            val pieces = m.groupValues[1].toInt()
            if (bottles > 1 && pieces > bottles && pieces % bottles == 0) "ab ${pieces / bottles} Stk" else m.value
        }

        /**
         * 10 if [calculated] is the price per 100 g / 100 ml of a pack whose per-kg / per-l price is [perKg]
         * (weighed counter products listed as "1 KG"), otherwise 1.
         */
        internal fun per100gFactor(calculated: Double?, perKg: Double?, quantity: Quantity?): Int {
            if (calculated == null || calculated <= 0.0 || perKg == null || perKg <= 0.0) return 1
            if (quantity == null || quantity.unit == BaseUnit.PIECE) return 1
            val packPrice = perKg * quantity.amount / quantity.unit.basisAmount
            return if (packPrice / calculated in 9.5..10.5) 10 else 1
        }
    }
}
