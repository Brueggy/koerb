package at.koerb

import at.koerb.model.BaseUnit
import at.koerb.model.Bundesland
import at.koerb.model.Cents
import at.koerb.model.Chain
import at.koerb.model.Offer
import at.koerb.model.PriceScope
import at.koerb.model.Product
import at.koerb.model.ProductKey
import at.koerb.model.Quantity
import at.koerb.model.RegionContext
import at.koerb.scan.ChainComparison
import at.koerb.scan.Match
import at.koerb.scan.OpenFoodFactsClient
import at.koerb.scan.ProductMatcher
import at.koerb.scan.ReferenceProduct
import at.koerb.scan.ScanComparison
import at.koerb.sources.BillaSource
import at.koerb.sources.LidlSource
import at.koerb.sources.SparSource
import at.koerb.sources.createHttpClient
import at.koerb.sources.shopErrorText
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.SerializationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/*
 * Billa and Spar fixtures are captured live responses. The Lidl fixture still follows the field names in
 * Heisse Preise's adapter; Phase 1 replaces it with a real capture (see PLAN.md §9).
 */
class SourceParsingTest {
    /** Captured live from shop.billa.at on 15.12.2026 (category "kuehlwaren", 3 items, marketing text removed). */
    private val billaLive = """
{"count":3,"offset":0,"total":1273,"results":[{"sku":"00-10722","name":"Bresso Knoblauch","brand":{"name":"Bresso","slug":"bresso"},"amount":"150","volumeLabelShort":"g","packageLabel":"Becher","weightArticle":false,"inPromotion":false,"price":{"baseUnitLong":"Gramm","baseUnitShort":"g","basePriceFactor":"100","regular":{"perStandardizedQuantity":173,"tags":["pt-tiefpreis"],"value":259}},"images":["https://images.cdn.europe-west1.gcp.commercetools.com/723b2575-66c7-4d92-ae49-82bf1d168d26/00-10722-0708107346-OvxH66Bu.jpg"],"slug":"bresso-knoblauch-0010722","badges":["kuehlung","gs-gentech"]},{"sku":"00-10763","name":"Cambozola orginal","amount":"1000","volumeLabelShort":"g","packageLabel":"Kilo","weightArticle":true,"inPromotion":false,"price":{"baseUnitLong":"Gramm","baseUnitShort":"g","basePriceFactor":"100","regular":{"perStandardizedQuantity":279,"tags":[],"value":2790}},"images":["https://images.cdn.europe-west1.gcp.commercetools.com/723b2575-66c7-4d92-ae49-82bf1d168d26/00-10763-605620168-oTVpi_hC.jpg"],"slug":"cambozola-orginal-0010763","badges":["kuehlung"]},{"sku":"00-117446","name":"Rougette Ofenkäse Fein-würzig","brand":{"name":"Rougette","slug":"rougette"},"amount":"320","volumeLabelShort":"g","packageLabel":"Paket","weightArticle":false,"inPromotion":false,"price":{"baseUnitLong":"Gramm","baseUnitShort":"g","basePriceFactor":"100","regular":{"perStandardizedQuantity":203,"tags":[],"value":649},"lowestPrice":439},"images":["https://images.cdn.europe-west1.gcp.commercetools.com/723b2575-66c7-4d92-ae49-82bf1d168d26/00-117446-0171147758-4w3ZHX__.jpg"],"slug":"rougette-ofenkaese-feinwuerzig-00117446","badges":["pp-veget","pp-lakto","kuehlung","pp-glutenfr","gs-gentech"]}]}
    """.trimIndent()

    @Test fun billaLiveCapture() {
        val offers = BillaSource.parseProductsResponse(billaLive, PriceScope.Store("00-10"))
        assertEquals(listOf("00-10722", "00-10763", "00-117446"), offers.map { it.product.key.chainProductId })

        val bresso = offers[0]
        assertEquals("Bresso Knoblauch", bresso.product.name)
        assertEquals("Bresso", bresso.product.brand)
        assertEquals(Cents(259), bresso.price)
        assertEquals(Quantity(150.0, BaseUnit.GRAM), bresso.product.quantity)
        assertEquals(Cents(1727), bresso.unitPrice?.price) // Billa itself says 1,73 € per 100 g
        assertEquals(PriceScope.Store("00-10"), bresso.scope)
        assertEquals("https://shop.billa.at/produkte/bresso-knoblauch-0010722", bresso.product.webUrl)
        assertTrue(bresso.product.imageUrl!!.startsWith("https://images.cdn."))
        assertNull(bresso.product.gtin)

        // weighed cheese: the price is per kg
        val cambozola = offers[1]
        assertNull(cambozola.product.brand)
        assertEquals(Quantity(1000.0, BaseUnit.GRAM), cambozola.product.quantity)
        assertEquals(Cents(2790), cambozola.unitPrice?.price)

        // lowestPrice is the 30-day minimum, not a struck-through regular price
        val rougette = offers[2]
        assertEquals(Cents(649), rougette.price)
        assertNull(rougette.regularPrice)
        assertTrue(!rougette.isPromo)
    }

    /**
     * Captured live from shop.billa.at on 17.12.2026: the search "Monster Energy Ultra White" (marketing text,
     * category path and facets removed). The old /products?searchTerm= call ignored the term and returned the
     * first 30 products of the whole range.
     */
    @Test fun billaSearchUsesTheSearchEndpoint() = runTest {
        val body = """{"count":30,"offset":0,"total":1,"results":[{"amount":"0.5","brand":{"name":"Monster","slug":"monster"},"category":"Energydrinks","conversionFactor":0.0,"depositType":"SINGLE_USE","inPromotion":false,"images":["https://images.cdn.europe-west1.gcp.commercetools.com/723b2575-66c7-4d92-ae49-82bf1d168d26/00-769798-0137769396-f-KHtFxB.jpg"],"name":"Monster Energy Ultra White","packageLabel":"Dose","packageLabelKey":"ds","price":{"baseUnitLong":"Liter","baseUnitShort":"Liter","basePriceFactor":"1","depositPrice":25,"regular":{"perStandardizedQuantity":338,"tags":["pt-tiefpreis"],"value":169}},"productId":"f5a4ea0e-78c0-435f-a0ab-8faa0b395fd2","medical":false,"sku":"00-769798","slug":"monster-energy-ultra-white-00769798","purchased":false,"volumeLabelKey":"lt","volumeLabelLong":"Liter","volumeLabelShort":"liter","weight":0.55,"weightArticle":false,"weightPieceArticle":false,"weightPerPiece":0,"countryOfOrigin":"Tschechien","badges":["pp-veget","pp-vegan","isdeposittype-singleusedeposit"],"sponsored":false,"maxQuantity":72}],"isTotalTruncated":false}"""
        var requested: Url? = null
        val http = HttpClient(MockEngine { request ->
            requested = request.url
            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        })
        val offers = BillaSource(http).search("Monster Energy Ultra White", RegionContext(Bundesland.WIEN), 30)

        val url = assertNotNull(requested)
        assertEquals("shop.billa.at", url.host)
        assertEquals("/api/product-discovery/products/search/Monster%20Energy%20Ultra%20White", url.encodedPath)
        assertEquals("30", url.parameters["pageSize"])
        assertEquals("false", url.parameters["enablePersonalization"])
        assertNull(url.parameters["searchTerm"])

        val monster = offers.single()
        assertEquals(ProductKey(Chain.BILLA, "00-769798"), monster.product.key)
        assertEquals("Monster Energy Ultra White", monster.product.name)
        assertEquals("Monster", monster.product.brand)
        assertEquals(Cents(169), monster.price)
        assertEquals(Quantity(500.0, BaseUnit.MILLILITER), monster.product.quantity)
        assertEquals(Cents(338), monster.unitPrice?.price)
        assertNull(monster.promoText)
        assertEquals("https://shop.billa.at/produkte/monster-energy-ultra-white-00769798", monster.product.webUrl)
    }

    /** Spar answers "no hits" for the same search (captured 17.12.2026, sort options trimmed). */
    @Test fun shopErrorsAreShortGermanText() = runTest {
        suspend fun errorFor(status: HttpStatusCode): String {
            val http = createHttpClient(MockEngine { respondError(status) })
            val e = assertFailsWith<Exception> { LidlSource(http).search("Milch", RegionContext(Bundesland.WIEN), 30) }
            return shopErrorText(e)
        }
        // Lidl's search answered 401 without a body on 17.12.2026; the raw Ktor message holds the whole URL
        assertEquals("lehnt die Anfrage gerade ab (Fehler 401), später nochmal versuchen", errorFor(HttpStatusCode.Unauthorized))
        assertEquals("Server-Problem beim Shop (Fehler 503)", errorFor(HttpStatusCode.ServiceUnavailable))
        assertEquals("unerwartete Antwort vom Shop", shopErrorText(SerializationException("Unexpected JSON token")))
    }

    @Test fun sparSearchRequestAndEmptyAnswer() = runTest {
        var requested: Url? = null
        val http = HttpClient(MockEngine { request ->
            requested = request.url
            respond(
                """{"facets":[],"filters":[],"hits":[],"sortItems":[{"name":"Relevancy","order":"desc","selected":true}],"totalHits":0,"paging":{"currentPage":1,"defaultHitsPerPage":10,"hitsPerPage":30,"pageCount":1},"timedOut":false}""",
                HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentType, "application/json"),
            )
        })
        val offers = SparSource(http).search("Monster Energy Ultra White", RegionContext(Bundesland.WIEN), 30)

        val url = assertNotNull(requested)
        assertEquals("api-scp.spar-ics.com", url.host)
        assertEquals("/ecom/pw/v1/search/v1/search", url.encodedPath)
        assertEquals("Monster Energy Ultra White", url.parameters["query"])
        assertEquals("8999", url.parameters["marketId"])
        assertEquals("30", url.parameters["hitsPerPage"])
        assertTrue(offers.isEmpty())
    }

    @Test fun billaSkipsItemsWithoutPrice() {
        assertTrue(BillaSource.parseProductsResponse("""{"results":[{"sku":"00-1","name":"Ohne Preis","price":{}}]}""", PriceScope.National).isEmpty())
    }

    /**
     * Captured live from api-scp.spar-ics.com on 17.12.2026 (searches "milch", "käse", "bergkäse"; internal badge
     * and image-alt fields dropped). Covers a normal price, a multi-buy deal, a weighed cheese priced per 100 g with
     * a promotion, one priced per kg, an "immer billig" product and one without a size.
     */
    @Test fun sparLiveCapture() {
        val body = """{"hits":[
            {"id":"AT2020000711179","masterValues":{"geoInformation":[{"geoValues":{"available":false,"last_imported_price":"2026-12-16T23:00:09Z","calculatedPrice":1.42,"inAngebot":false,"comparisonPrice_price":1.42,"mengenRabatt":false,"hasAppVoucher":false,"preorderability":false,"preisGesenktType":"KA","hasAktionsPrice":false,"prozentRabatt":false,"immerBillig":false,"comparisonPrice_unit":"L","comparisonPrice_quantity":1,"isPreisGesenkt":false,"basePrice":1.42},"market":"8999"}],"productId":"2020000711179","badgeAltTexts_plp":["AMA Gütesiegel"],"name3":"1 L","name2":"Kärntner Vollmilch","preorderable":false,"name1":"SPAR","productImage_assetUrl":"https://cdn1.interspar.at/cachableservlets/articleImage.dam/at/2020000711179/HB_{size}px.{ext}","slug":"spar-qualitaetsmarke-kaerntner-vollmilch-p2020000711179"}},
            {"id":"AT2020001456017","masterValues":{"geoInformation":[{"geoValues":{"available":false,"last_imported_price":"2026-12-16T23:00:09Z","calculatedPrice":3.99,"inAngebot":true,"comparisonPrice_price":9.98,"mengenRabatt":true,"hasAppVoucher":false,"preorderability":false,"preisGesenktType":"KA","promotionBadgeText":"Mengenvorteil ab 2 Stk. je","hasAktionsPrice":false,"prozentRabatt":false,"immerBillig":false,"comparisonPrice_unit":"kg","stattPrice":4.89,"comparisonPrice_quantity":1,"isPreisGesenkt":false,"basePrice":4.89},"market":"8999"}],"productId":"2020001456017","badgeAltTexts_plp":["laktosefrei","gekühlt"],"name3":"400 G","name2":"Fondue Classic","preorderable":false,"name1":"SPAR","productImage_assetUrl":"https://cdn1.interspar.at/cachableservlets/articleImage.dam/at/2020001456017/HB_{size}px.{ext}","slug":"spar-qualitaetsmarke-fondue-classic-p2020001456017"}},
            {"id":"AT2020001999323","masterValues":{"geoInformation":[{"geoValues":{"available":false,"last_imported_price":"2026-12-16T23:00:09Z","calculatedPrice":1.99,"inAngebot":true,"comparisonPrice_price":19.9,"mengenRabatt":false,"hasAppVoucher":false,"displayQuantity":100,"preorderability":false,"preisGesenktType":"KA","displayUnit":"g","hasAktionsPrice":true,"prozentRabatt":false,"immerBillig":false,"comparisonPrice_unit":"kg","stattPrice":2.39,"comparisonPrice_quantity":1,"isPreisGesenkt":false,"basePrice":1.99},"market":"8999"}],"productId":"2020001999323","badgeAltTexts_plp":["AMA Gütesiegel","gekühlt"],"name3":"1 KG","name2":"Vorarlberger Bergkäse g.U.","preorderable":false,"name1":"SPAR PREMIUM","productImage_assetUrl":"https://cdn1.interspar.at/cachableservlets/articleImage.dam/at/2020001999323/HB_{size}px.{ext}","slug":"spar-premium-vorarlberger-bergkaese-g-u-p2020001999323"}},
            {"id":"AT3788516","masterValues":{"geoInformation":[{"geoValues":{"available":false,"last_imported_price":"2026-12-16T23:00:09Z","calculatedPrice":19.55,"inAngebot":false,"comparisonPrice_price":19.55,"mengenRabatt":false,"hasAppVoucher":false,"preorderability":false,"preisGesenktType":"KA","hasAktionsPrice":false,"prozentRabatt":false,"immerBillig":false,"comparisonPrice_unit":"kg","comparisonPrice_quantity":1,"isPreisGesenkt":false,"basePrice":19.55},"market":"8999"}],"productId":"3788516","badgeAltTexts_plp":["gekühlt"],"name3":"1 KG","name2":"Bergkäse","preorderable":false,"name1":"Sennerei Schnifis","productImage_assetUrl":"https://cdn1.interspar.at/cachableservlets/articleImage.dam/at/3788516/HB_{size}px.{ext}","slug":"vlbg-bergkaese6-mon-ca-300g-p3788516"}},
            {"id":"AT2020003217210","masterValues":{"geoInformation":[{"geoValues":{"available":false,"last_imported_price":"2026-12-16T23:00:09Z","calculatedPrice":1.49,"inAngebot":false,"comparisonPrice_price":16.56,"mengenRabatt":false,"hasAppVoucher":false,"preorderability":false,"preisGesenktType":"KA","hasAktionsPrice":false,"prozentRabatt":false,"immerBillig":true,"comparisonPrice_unit":"kg","comparisonPrice_quantity":1,"isPreisGesenkt":false,"basePrice":1.49},"market":"8999"}],"productId":"2020003217210","badgeAltTexts_plp":["vegetarisch","laktosefrei","glutenfrei","AMA Gütesiegel","gekühlt"],"name3":"90 G","name2":"Bergkäse aus Heumilch","preorderable":false,"name1":"S-BUDGET","productImage_assetUrl":"https://cdn1.interspar.at/cachableservlets/articleImage.dam/at/2020003217210/HB_{size}px.{ext}","slug":"s-budget-oesterreichischer-bergkaese-aus-heumilch-p2020003217210"}},
            {"id":"AT2020004127518","masterValues":{"geoInformation":[{"geoValues":{"available":false,"last_imported_price":"2026-12-16T23:00:09Z","calculatedPrice":2.9,"inAngebot":false,"mengenRabatt":false,"hasAppVoucher":false,"preorderability":true,"preisGesenktType":"KA","hasAktionsPrice":false,"prozentRabatt":false,"immerBillig":false,"isPreisGesenkt":false,"basePrice":2.9},"market":"8999"}],"productId":"2020004127518","badgeAltTexts_plp":["gekühlt","Vorbestellzeit mind. 48 Stunden"],"name2":"\"Caprese\" per Partybrötchen","preorderable":true,"name1":"INTERSPAR Restaurant","productImage_assetUrl":"https://cdn1.interspar.at/cachableservlets/articleImage.dam/at/2020004127518/HB_{size}px.{ext}","slug":"interspar-restaurant-p2020004127518"}}
        ],"totalHits":2532}"""
        val offers = SparSource.parseSearchResponse(body)
        assertEquals(6, offers.size)

        val milk = offers[0]
        assertEquals(ProductKey(Chain.SPAR, "2020000711179"), milk.product.key)
        assertEquals("SPAR Kärntner Vollmilch", milk.product.name)
        assertEquals("SPAR", milk.product.brand)
        assertEquals(Cents(142), milk.price)
        assertEquals(Quantity(1000.0, BaseUnit.MILLILITER), milk.product.quantity)
        assertNull(milk.regularPrice)
        assertNull(milk.promoText)
        assertEquals("https://www.spar.at/produktwelt/spar-qualitaetsmarke-kaerntner-vollmilch-p2020000711179", milk.product.webUrl)
        assertEquals("https://cdn1.interspar.at/cachableservlets/articleImage.dam/at/2020000711179/HB_500px.png", milk.product.imageUrl)

        // "Mengenvorteil ab 2 Stk. je 3,99": a single Fondue still costs 4,89, so that's the price
        val fondue = offers[1]
        assertEquals(Cents(489), fondue.price)
        assertNull(fondue.regularPrice)
        assertTrue(!fondue.isPromo)
        assertEquals("Mengenvorteil ab 2 Stk. je € 3,99", fondue.promoText)

        // weighed, listed as "1 KG" but priced per 100 g (1,99 statt 2,39; 19,90/kg): scaled to per kg
        val bergkaese = offers[2]
        assertEquals(Quantity(1000.0, BaseUnit.GRAM), bergkaese.product.quantity)
        assertEquals(Cents(1990), bergkaese.price)
        assertEquals(Cents(2390), bergkaese.regularPrice)
        assertEquals("Aktion", bergkaese.promoText)
        assertEquals(Cents(1990), bergkaese.unitPrice?.price)

        // weighed and already priced per kg
        assertEquals(Cents(1955), offers[3].price)

        // "immer billig" is no promotion; 90 g for 1,49
        val budget = offers[4]
        assertEquals(Cents(149), budget.price)
        assertNull(budget.promoText)
        assertEquals(Cents(1656), budget.unitPrice?.price)

        // no size given
        assertNull(offers[5].product.quantity)
        assertEquals(Cents(290), offers[5].price)
    }

    @Test fun sparSkipsHitsWithoutPriceOrName() {
        val noPrice = """{"id":"AT1","masterValues":{"productId":"1","name2":"X","geoInformation":[{"market":"8999","geoValues":{}}]}}"""
        val noName = """{"id":"AT2","masterValues":{"productId":"2","geoInformation":[{"market":"8999","geoValues":{"calculatedPrice":1.0}}]}}"""
        assertTrue(SparSource.parseSearchResponse("""{"hits":[$noPrice,$noName,42]}""").isEmpty())
        assertTrue(SparSource.parseSearchResponse("""{"hits":{"hits":[]}}""").isEmpty())
    }

    @Test fun lidlNewAndOldShapes() {
        val data = """{"productId":"100123","fullTitle":"Vollmilch","keyfacts":{"supplementalDescription":"Milbona"},
            "price":{"price":1.19,"oldPrice":1.39,"basePrice":{"text":"1 l"},"discount":{"percentageDiscount":14}},
            "canonicalUrl":"/p/milbona-vollmilch/p100123"}"""
        val new = LidlSource.parseSearchResponse("""{"items":[{"gridbox":{"data":$data}}]}""").single()
        val old = LidlSource.parseSearchResponse("[$data]").single()
        assertEquals(new, old)
        assertEquals("Milbona Vollmilch", new.product.name)
        assertEquals(Cents(119), new.price)
        assertEquals(Cents(139), new.regularPrice)
        assertTrue(new.isPromo)
        assertEquals("-14 %", new.promoText)
        assertEquals("https://www.lidl.at/p/milbona-vollmilch/p100123", new.product.webUrl)
    }

    /** Packaging texts as Lidl sent them on 23.12.2026, and one of the old API. */
    @Test fun lidlSizes() {
        fun size(amount: Double, unit: BaseUnit, vararg texts: String) =
            texts.forEach { assertEquals(Quantity(amount, unit), LidlSource.parseSize(it), it) }
        size(250.0, BaseUnit.GRAM, "Je 250 g", "250 g (1 kg = 9,16)")
        size(1000.0, BaseUnit.GRAM, "Je 1 kg", "Je kg", "per kg")
        size(500.0, BaseUnit.GRAM, "Z.B.: 500 g")
        size(850.0, BaseUnit.MILLILITER, "Ab 2 Stk. je 850 ml (Einzeln = 2.29)")
        size(10_000.0, BaseUnit.MILLILITER, "Je 20x 0,5 l (Einzeln = 1.34)")
        size(1.0, BaseUnit.PIECE, "Je Stück")
        size(16.0, BaseUnit.PIECE, "16x 100 Blatt")
        // a price per kilo isn't a size, and two sizes are none
        listOf("1 kg = 9.16", "Ca. 1 kg = 14.99", "Je 190/200 g", "Je", "Je Strauß").forEach { assertNull(LidlSource.parseSize(it), it) }
    }
}

class ScanTest {
    private fun offer(chain: Chain, id: String, name: String, cents: Long, quantity: Quantity?, brand: String? = null, gtin: String? = null) =
        Offer(Product(ProductKey(chain, id), name, brand, quantity, gtin), PriceScope.National, Cents(cents))

    private val nutella = ReferenceProduct("3017620422003", "Nutella", "Ferrero", Quantity(450.0, BaseUnit.GRAM))

    @Test fun sameGtinWins() {
        val match = ProductMatcher.match(nutella, offer(Chain.SPAR, "1", "irgendwas", 399, null, gtin = "03017620422003"))
        assertEquals(1.0, match.score)
        assertTrue(match.sameGtin)
    }

    @Test fun prefersSameSizeAndBrand() {
        val candidates = listOf(
            offer(Chain.BILLA, "a", "Ferrero Nutella 750 g", 599, Quantity(750.0, BaseUnit.GRAM)),
            offer(Chain.BILLA, "b", "Ferrero Nutella 450 g", 399, Quantity(450.0, BaseUnit.GRAM)),
            offer(Chain.BILLA, "c", "Clever Nuss-Nougat-Creme 400 g", 149, Quantity(400.0, BaseUnit.GRAM)),
        )
        val best = ProductMatcher.best(nutella, candidates)
        assertNotNull(best)
        assertEquals("b", best.offer.product.key.chainProductId)
        assertTrue(best.sameSize)
        // the store brand is ranked but too different to count as "the same product"
        val clever = ProductMatcher.rank(nutella, candidates).first { it.offer.product.key.chainProductId == "c" }
        assertTrue(clever.score < ProductMatcher.MIN_SCORE)
    }

    @Test fun noMatchBelowThreshold() {
        assertNull(ProductMatcher.best(nutella, listOf(offer(Chain.LIDL, "x", "Vollmilch 1 l", 119, Quantity(1000.0, BaseUnit.MILLILITER)))))
    }

    @Test fun searchQueryDropsSizes() {
        assertEquals("Ferrero Nutella", nutella.searchQuery())
        assertEquals("Ja! Natürlich Vollmilch", ReferenceProduct("1", "Ja! Natürlich Vollmilch 3,5% 1l").searchQuery())
    }

    @Test fun cheapestComparesUnitPrice() {
        fun chain(c: Chain, cents: Long, grams: Double) =
            ChainComparison(c, Match(offer(c, "1", "Nutella", cents, Quantity(grams, BaseUnit.GRAM)), 0.9, false, false), emptyList(), null)
        // BILLA 450 g for € 3,99 (€ 8,87/kg) vs SPAR 750 g for € 5,99 (€ 7,99/kg): the bigger pack is cheaper per kg
        val comparison = ScanComparison("1", nutella, listOf(chain(Chain.BILLA, 399, 450.0), chain(Chain.SPAR, 599, 750.0)))
        assertEquals(Chain.SPAR, comparison.cheapest?.chain)
        // without a Grundpreis on every match, fall back to the shelf price
        val noSize = ChainComparison(Chain.LIDL, Match(offer(Chain.LIDL, "2", "Nutella", 349, null), 0.9, false, false), emptyList(), null)
        assertEquals(Chain.LIDL, ScanComparison("1", nutella, comparison.chains + noSize).cheapest?.chain)
    }

    @Test fun parsesOpenFoodFacts() {
        val body = """{"code":"3017620422003","status":1,"status_verbose":"product found",
            "product":{"product_name":"Nutella","brands":"Ferrero,Nutella","quantity":"450 g"}}"""
        assertEquals(nutella, OpenFoodFactsClient.parse("3017620422003", body))
        assertNull(OpenFoodFactsClient.parse("1", """{"code":"1","status":0,"status_verbose":"product not found"}"""))
    }
}
