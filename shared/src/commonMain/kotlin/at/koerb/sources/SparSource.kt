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
    override fun refreshQueries(product: Product): List<String> =
        (listOf(product.name) + listOfNotNull(product.brand?.takeUnless { SaleLine.isStoreBrand(chain, it) })).distinct()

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
            val quantity = values.string("name3")?.let(QuantityParser::parse)

            val markets = values["geoInformation"].arr().orEmpty().mapNotNull { it.obj() }
            val geo = (markets.firstOrNull { it.string("market") == MARKET_ID } ?: markets.firstOrNull())
                ?.get("geoValues").obj() ?: return null

            val calculated = geo.double("calculatedPrice")
            val factor = per100gFactor(calculated, geo.double("comparisonPrice_price"), quantity)
            fun euros(key: String) = geo.double(key)?.takeIf { it > 0.0 }?.let { Cents.ofEuros(it * factor) }
            val current = euros("calculatedPrice")
            val base = euros("basePrice")
            val statt = euros("stattPrice")
            val badge = geo.string("promotionBadgeText")?.trim()?.ifBlank { null }

            val price: Cents
            val regular: Cents?
            val promoText: String?
            if (geo.bool("mengenRabatt") == true && base != null) {
                // "Mengenvorteil ab 2 Stk. je € 3,99": one item still costs the base price
                price = base
                regular = null
                promoText = listOfNotNull(badge ?: "Mengenvorteil", current?.takeIf { it < base }?.format()).joinToString(" ")
            } else {
                price = current ?: base ?: return null
                regular = (statt ?: base)?.takeIf { it > price }
                promoText = badge ?: when {
                    geo.bool("isPreisGesenkt") == true -> "Preis gesenkt"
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

        /**
         * 10 if [calculated] is the price per 100 g / 100 ml of a pack whose per-kg / per-l price is [perKg]
         * (weighed counter products listed as "1 KG"), otherwise 1.
         */
        internal fun per100gFactor(calculated: Double?, perKg: Double?, quantity: Quantity?): Double {
            if (calculated == null || calculated <= 0.0 || perKg == null || perKg <= 0.0) return 1.0
            if (quantity == null || quantity.unit == BaseUnit.PIECE) return 1.0
            val packPrice = perKg * quantity.amount / quantity.unit.basisAmount
            return if (packPrice / calculated in 9.5..10.5) 10.0 else 1.0
        }
    }
}
