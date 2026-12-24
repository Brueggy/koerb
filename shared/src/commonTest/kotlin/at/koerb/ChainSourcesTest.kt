package at.koerb

import at.koerb.model.BaseUnit
import at.koerb.model.Bundesland
import at.koerb.model.Cents
import at.koerb.model.Chain
import at.koerb.model.MultiBuy
import at.koerb.model.PriceScope
import at.koerb.model.Product
import at.koerb.model.ProductKey
import at.koerb.model.Quantity
import at.koerb.model.RegionContext
import at.koerb.sources.BillaSource
import at.koerb.sources.DmSource
import at.koerb.sources.HoferSource
import at.koerb.sources.LidlSource
import at.koerb.sources.MpreisSource
import at.koerb.sources.PennySource
import at.koerb.sources.PoliteGate
import at.koerb.sources.RefreshResult
import at.koerb.sources.createHttpClient
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * PENNY, HOFER, dm, MPREIS and Lidl against responses captured live on 17.12.2026 (one polite request each,
 * trimmed to the fields Körb reads), plus the requests each adapter sends.
 */
class ChainSourcesTest {
    private val region = RegionContext(Bundesland.TIROL)

    private class Recorder(private val answer: (HttpRequestData) -> String) {
        val requests = mutableListOf<HttpRequestData>()
        val client = HttpClient(MockEngine { request -> respondJson(request) })

        private fun MockRequestHandleScope.respondJson(request: HttpRequestData): HttpResponseData {
            requests += request
            return respond(answer(request), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
    }

    private fun clockAt(iso: String) = object : Clock {
        override fun now() = Instant.parse(iso)
    }

    // --- PENNY ---

    /** penny.at search "käse": a promotion with a struck-through price and a multi-buy deal (images shortened). */
    private val pennyLive = """{"count":2,"offset":0,"total":2,"results":[{"amount":"150","brand":{"name":"Ich bin Österreich","slug":"ich-bin-oesterreich"},"inPromotion":false,"images":["https://images.cdn.europe-west1.gcp.commercetools.com/787b77ab-692c-4e25-91f4-697690dc3c7c/78-397931-0204390310-yeFhvU9C.jpg"],"name":"Pausenstangerl Käse","price":{"baseUnitLong":"Gramm","baseUnitShort":"g","basePriceFactor":"100","crossed":329,"discountPercentage":-24,"regular":{"perStandardizedQuantity":166,"tags":["pt-aktion"],"value":249},"standard":{"perStandardizedQuantity":219,"value":329},"lowestPrice":0,"validityEnd":"2026-12-23","validityStart":"2026-12-17"},"sku":"78-397931","slug":"pausenstangerl-kaese-78397931","volumeLabelShort":"g","weightArticle":false},{"amount":"300","brand":{"name":"Ich bin Österreich","slug":"ich-bin-oesterreich"},"inPromotion":false,"images":["https://images.cdn.europe-west1.gcp.commercetools.com/787b77ab-692c-4e25-91f4-697690dc3c7c/78-917860-0198706612-3KlbmAbE.jpg"],"name":"Cabanossi","price":{"baseUnitLong":"Gramm","baseUnitShort":"g","basePriceFactor":"100","regular":{"perStandardizedQuantity":83,"promotionQuantity":2.0,"standardizedPromotionQuantity":2,"promotionText":"ab 2 Stk","promotionType":"FROM","tags":["pt-familie","pt-multi"],"value":249},"standard":{"perStandardizedQuantity":126,"value":379},"lowestPrice":0,"validityEnd":"2026-12-23","validityStart":"2026-12-17"},"sku":"78-917860","slug":"cabanossi-78917860","volumeLabelShort":"g","weightArticle":false}]}"""

    @Test fun pennyLiveCapture() {
        val (stangerl, cabanossi) = PennySource.parseProductsResponse(pennyLive)

        assertEquals(ProductKey(Chain.PENNY, "78-397931"), stangerl.product.key)
        assertEquals("Ich bin Österreich Pausenstangerl Käse", stangerl.product.name) // PENNY names the brand apart
        assertEquals("Ich bin Österreich", stangerl.product.brand)
        assertEquals(Quantity(150.0, BaseUnit.GRAM), stangerl.product.quantity)
        assertEquals(Cents(249), stangerl.price)
        assertEquals(Cents(329), stangerl.regularPrice) // price.crossed is a plain number
        assertEquals("-24 % bis 23.12.", stangerl.promoText)
        assertEquals("https://www.penny.at/produkte/pausenstangerl-kaese-78397931", stangerl.product.webUrl)

        // "ab 2 Stk": one Cabanossi costs the standard price, the deal goes into the text
        assertEquals(Cents(379), cabanossi.price)
        assertNull(cabanossi.regularPrice)
        assertEquals("ab 2 Stk je € 2,49 bis 23.12.", cabanossi.promoText)
    }

    /** The capture's offers run from 17.12. to 23.12. */
    @Test fun pennyOffersOfOtherWeeks() {
        fun on(day: String, skipOver: Boolean = false) = PennySource.parseProductsResponse(pennyLive, LocalDate.parse(day), skipOver)

        val (stangerl, cabanossi) = on("2026-12-16")
        assertFalse(stangerl.available)
        assertEquals("-24 % von 17.12. bis 23.12.", stangerl.promoText)
        assertEquals("ab 2 Stk je € 2,49 von 17.12. bis 23.12.", cabanossi.promoText)
        assertEquals(MultiBuy(2, Cents(249)), cabanossi.multiBuy)

        for (day in listOf("2026-12-17", "2026-12-23")) {
            assertTrue(on(day, skipOver = true).all { it.available })
            assertEquals("-24 % bis 23.12.", on(day).first().promoText)
        }
        // of an offer that has ended, a search keeps the normal price, a list of sales nothing
        val (after, afterwards) = on("2026-12-24")
        assertEquals(listOf(Cents(329), null, null, true), listOf(after.price, after.regularPrice, after.promoText, after.isNormalPrice))
        assertEquals(Cents(379) to null, afterwards.price to afterwards.multiBuy)
        assertEquals(0, on("2026-12-24", skipOver = true).size)
    }

    /** Kinds of offers without a struck-through price in "Alle Angebote", as the phone got them on 23.12.2026 (shortened). */
    @Test fun pennyOffersWithoutReduction() {
        fun item(name: String, price: String) = """{"sku":"78-$name","name":"$name","amount":"250","volumeLabelShort":"g","inPromotion":false,"price":{$price,"lowestPrice":0,"validityEnd":"2026-12-30","validityStart":"2026-12-03"}}"""
        val body = """{"results":[${item("Gouda", """"regular":{"promotionQuantity":2.0,"promotionType":"FROM","tags":["SO"],"value":199}""")},
            ${item("Olivenöl", """"loyalty":{"tags":["SO"],"value":499},"regular":{"promotionQuantity":1.0,"promotionType":"FROM","tags":["pt-aktion"],"value":599},"standard":{"value":599}""")},
            ${item("Schulter", """"regular":{"tags":["IO"],"value":549}""")}]}"""
        fun texts(offerList: Boolean) = PennySource.parseProductsResponse(body, LocalDate.parse("2026-12-23"), offerList).map { it.promoText }
        assertEquals(listOf<String?>("ab 2 Stk je € 1,99 bis 30.12.", "mit Kundenkarte € 4,99 bis 30.12.", "bis 30.12."), texts(offerList = true))
        assertNull(texts(offerList = false).last()) // in a search, a date alone doesn't make it an offer
        val gouda = PennySource.parseProductsResponse(body).first()
        assertEquals(Cents(199), gouda.price)
        assertEquals(MultiBuy(2, Cents(199), singlePriceUnknown = true), gouda.multiBuy) // what a single one costs isn't known
        assertNull(gouda.namedNormalPrice)
    }

    @Test fun pennySearchRequest() = runTest {
        val recorder = Recorder { pennyLive }
        val offers = PennySource(recorder.client).search("käse", region, 30)
        val url = recorder.requests.single().url
        assertEquals("www.penny.at", url.host)
        assertEquals("/api/product-discovery/products/search/k%C3%A4se", url.encodedPath)
        assertEquals("30", url.parameters["pageSize"])
        assertEquals("false", url.parameters["enablePersonalization"])
        assertEquals(2, offers.size)
    }

    // --- BILLA ---

    /** Four products from the page shop.billa.at/aktionen, 22.12.2026, trimmed to the fields Körb reads. */
    private val billaSalesLive = """{"count":4,"offset":0,"total":907,"results":[{"sku":"00-416106","name":"Iglo Polar-Dorsch Müllerin","brand":{"name":"Iglo"},"amount":"300","volumeLabelShort":"g","packageLabel":"Packung","weightArticle":false,"inPromotion":true,"badges":["gs-msc","tiefkuehlung"],"price":{"baseUnitShort":"kg","crossed":899,"discountPercentage":-33,"regular":{"perStandardizedQuantity":1997,"promotionQuantity":3,"standardizedPromotionQuantity":3,"promotionText":"Bei 3 Packungen je","promotionType":"PER_SET_OF","promotionBasePrice":2997,"promotionValue":899,"tags":["pt-2plus1","pt-multi"],"value":599},"standard":{"perStandardizedQuantity":2997,"value":899}}},{"sku":"00-593375","name":"Puten Extrawurst","amount":"1000","volumeLabelShort":"g","packageLabel":"Kilo","weightArticle":true,"inPromotion":true,"badges":["kuehlung"],"price":{"baseUnitShort":"g","crossed":1990,"discountPercentage":-20,"regular":{"perStandardizedQuantity":159,"promotionQuantity":0.001,"standardizedPromotionQuantity":1,"promotionType":"FROM","promotionBasePrice":199,"promotionValue":1990,"tags":["pt-aktion","pt-multi"],"value":1590},"standard":{"perStandardizedQuantity":199,"value":1990},"lowestPrice":1590}},{"sku":"00-440171","name":"Berger Backofenschinken","brand":{"name":"Berger"},"amount":"1000","volumeLabelShort":"g","packageLabel":"Kilo","weightArticle":true,"inPromotion":true,"badges":["kuehlung","homecountry"],"price":{"baseUnitShort":"g","crossed":2450,"discountPercentage":-26,"regular":{"perStandardizedQuantity":179,"promotionQuantity":0.1,"standardizedPromotionQuantity":100,"promotionText":"ab 0.100 Kilo","promotionType":"FROM","promotionBasePrice":245,"promotionValue":2450,"tags":["pt-multi"],"value":1790},"standard":{"perStandardizedQuantity":245,"value":2450},"lowestPrice":1690}},{"sku":"00-437543","name":"Gösser Märzen","brand":{"name":"Gösser"},"amount":"0.33","volumeLabelShort":"liter","packageLabel":"Flasche","weightArticle":false,"inPromotion":true,"badges":["pp-veget","pp-vegan","homecountry"],"price":{"baseUnitShort":"ml","crossed":129,"discountPercentage":-50,"regular":{"perStandardizedQuantity":97,"promotionBasePrice":196,"promotionValue":129,"tags":["pt-satterrabatt","pt-tiefpreis"],"value":64},"standard":{"perStandardizedQuantity":196,"value":129},"lowestPrice":97}}]}"""

    @Test fun billaKindsOfDeals() {
        val (fish, sausage, ham, beer) = BillaSource.parseProductsResponse(billaSalesLive, PriceScope.National)

        // "Bei 3 Packungen je": only full sets get the deal
        assertEquals(Cents(899), fish.price)
        assertNull(fish.regularPrice)
        assertEquals("2+1 gratis", fish.promoText)
        assertEquals(Cents(599), fish.multiBuy?.pricePerItem)
        assertEquals(listOf(899L, 1798, 1798, 2697), (1..4).map { fish.totalFor(it).value })

        // weighed goods "from 0.001 kg" are simply cheaper
        for ((offer, price, before) in listOf(Triple(sausage, 1590L, 1990L), Triple(ham, 1790L, 2450L))) {
            assertEquals(Cents(price), offer.price)
            assertEquals(Cents(before), offer.regularPrice)
            assertNull(offer.multiBuy)
        }
        assertEquals("-20 %" to "-26 %", sausage.promoText to ham.promoText)

        assertEquals(Cents(64) to Cents(129), beer.price to beer.regularPrice)
        assertEquals("-50 %", beer.promoText)
    }

    /** BILLA names the package: "ab 2 Flaschen", "ab 3 Packungen", … */
    @Test fun billaQuantityDealsInAnyPackage() {
        fun deal(regular: String) = BillaSource.parseProductsResponse(
            """{"results":[{"sku":"1","name":"Saft","price":{"regular":{"value":150,$regular},"standard":{"value":200}}}]}""", PriceScope.National,
        ).single()
        val bottles = deal(""""promotionType":"FROM","promotionQuantity":2,"promotionText":"ab 2 Flaschen"""")
        assertEquals("ab 2 Stk je € 1,50", bottles.promoText)
        assertEquals(MultiBuy(2, Cents(150)), bottles.multiBuy)
        assertEquals(Cents(300), bottles.totalFor(2))
        // a set without a known name, or one whose name doesn't fit the number
        val set = deal(""""promotionType":"PER_SET_OF","promotionQuantity":4,"promotionText":"Bei 4 Dosen je","tags":["pt-2plus1"]""")
        assertEquals("4 um € 6,00", set.promoText)
        assertEquals(Cents(600), set.totalFor(4))
        assertEquals(Cents(600), set.totalFor(3)) // three single ones, not the deal
    }

    // --- HOFER ---

    /** asl.api.hofer.at search "käse" (5 of 30 items; facets dropped). */
    private val hoferLive = """{"meta":{"pagination":{"offset":0,"limit":30,"totalCount":135}},"data":[{"sku":"000000000277360001","name":"Knusperfilets, Käse-Kräuter","brandName":"GOLDEN SEAFOOD","urlSlugText":"golden-seafood-knusperfilets-kaese-kraeuter","notForSale":true,"discontinued":false,"sellingSize":"400 g per Stück","onSaleDate":null,"onSaleDateDisplay":null,"weightType":"0","price":{"amount":299,"amountRelevant":299,"amountRelevantDisplay":"€ 2,99","comparisonDisplay":"€ 7,48/1 kg","wasPriceDisplay":"€ 3,29","bottleDeposit":0},"categories":[{"name":"Fisch und Meeresfrüchte"}],"assets":[{"url":"https://dm.emea.cms.aldi.cx/is/image/aldiprodeu/product/jpg/scaleWidth/{width}/3435d01d-b9c1-4688-8371-5b2db1cc558d/{slug}"}]},{"sku":"000000000678909002","name":"Bergbaron Käsekrainer, Käsekrainer lang","brandName":"WIESBAUER","urlSlugText":"wiesbauer-bergbaron-kaesekrainer-kaesekrainer-lang","notForSale":true,"discontinued":false,"sellingSize":"300 g per Packung","onSaleDate":"2026-12-18","onSaleDateDisplay":"Verfügbar ab 18.12.2026","weightType":"0","price":{"amount":399,"amountRelevant":399,"amountRelevantDisplay":"€ 3,99","comparisonDisplay":"€ 13,30/1 kg","wasPriceDisplay":null,"bottleDeposit":0},"categories":[],"assets":[{"url":"https://dm.emea.cms.aldi.cx/is/image/aldiprodeu/product/jpg/scaleWidth/{width}/18f5a8a0-c6bb-47ac-9c5e-9fde88a0fc49/{slug}"}]},{"sku":"000000000000107081","name":"Butterkäse","brandName":"MILSANI","urlSlugText":"milsani-butterkaese","notForSale":true,"discontinued":false,"sellingSize":"350 g per Stück","onSaleDate":null,"onSaleDateDisplay":null,"weightType":"0","price":{"amount":349,"amountRelevant":349,"amountRelevantDisplay":"€ 3,49","comparisonDisplay":"€ 1,00/100 g","wasPriceDisplay":null,"bottleDeposit":0},"categories":[{"name":"Milchprodukte"},{"name":"Käse und Aufstriche"}],"assets":[{"url":"https://dm.emea.cms.aldi.cx/is/image/aldiprodeu/product/jpg/scaleWidth/{width}/42c59046-f0cf-414f-ab6b-e3260e908d65/{slug}"}]},{"sku":"000000000000101793","name":"Käse-Laugenzopf","brandName":"BACKBOX","urlSlugText":"backbox-kaese-laugenzopf","notForSale":true,"discontinued":false,"sellingSize":"per Stück","onSaleDate":null,"onSaleDateDisplay":null,"weightType":"0","price":{"amount":79,"amountRelevant":79,"amountRelevantDisplay":"€ 0,79","comparisonDisplay":null,"wasPriceDisplay":null,"bottleDeposit":0},"categories":[{"name":"Brot und Backwaren"},{"name":"BACKBOX"}],"assets":[{"url":"https://dm.emea.cms.aldi.cx/is/image/aldiprodeu/product/jpg/scaleWidth/{width}/d38338f5-9cf2-49e0-b775-b20caf0f7211/{slug}"}]},{"sku":"000000000000526586","name":"Leberkäse","brandName":"SONNHOF","urlSlugText":"sonnhof-leberkaese","notForSale":true,"discontinued":false,"sellingSize":null,"onSaleDate":null,"onSaleDateDisplay":null,"weightType":"0","price":{"amount":699,"amountRelevant":699,"amountRelevantDisplay":"€ 6,99","comparisonDisplay":null,"wasPriceDisplay":null,"bottleDeposit":0},"categories":[{"name":"Fleisch und Wurstwaren"}],"assets":[{"url":"https://dm.emea.cms.aldi.cx/is/image/aldiprodeu/product/jpg/scaleWidth/{width}/a64dc126-7ba3-464d-aa02-6bf5153f7e91/{slug}"}]}]}"""

    @Test fun hoferLiveCapture() {
        val offers = HoferSource.parseSearchResponse(hoferLive, LocalDate(2026, 12, 17))
        assertEquals(5, offers.size)
        val (fish, krainer, butter, zopf, leberkaese) = offers

        assertEquals(ProductKey(Chain.HOFER, "000000000277360001"), fish.product.key)
        assertEquals("GOLDEN SEAFOOD Knusperfilets, Käse-Kräuter", fish.product.name)
        assertEquals(Quantity(400.0, BaseUnit.GRAM), fish.product.quantity)
        assertEquals(Cents(299), fish.price)
        assertEquals(Cents(329), fish.regularPrice)
        assertEquals("Aktion", fish.promoText)
        assertEquals("https://www.hofer.at/produkt/golden-seafood-knusperfilets-kaese-kraeuter-000000000277360001", fish.product.webUrl)
        assertTrue(fish.product.imageUrl!!.contains("/scaleWidth/500/"))
        assertTrue(fish.product.imageUrl!!.endsWith("/golden-seafood-knusperfilets-kaese-kraeuter"))
        assertTrue(fish.available) // notForSale is true for everything: Hofer has no online shop

        // Aktionsartikel from tomorrow
        assertTrue(!krainer.available)
        assertEquals("ab 18.12.", krainer.promoText)
        assertEquals(Cents(399), krainer.price)

        assertEquals(Cents(349), butter.price)
        assertNull(butter.regularPrice)
        assertNull(butter.promoText)
        assertEquals(Cents(997), butter.unitPrice?.price) // Hofer says € 1,00/100 g

        assertNull(zopf.product.quantity) // "per Stück" says nothing about the size
        assertNull(leberkaese.product.quantity) // no sellingSize at all
        assertEquals(Cents(699), leberkaese.price)

        // the same Aktionsartikel once it is in the stores
        val later = HoferSource.parseSearchResponse(hoferLive, LocalDate(2026, 12, 18))[1]
        assertTrue(later.available)
        assertNull(later.promoText)
    }

    @Test fun hoferOnlyAcceptsSomePageSizes() {
        assertEquals(12, HoferSource.pageSize(5))
        assertEquals(30, HoferSource.pageSize(30))
        assertEquals(60, HoferSource.pageSize(50))
        assertEquals(60, HoferSource.pageSize(500))
    }

    @Test fun hoferSearchRequest() = runTest {
        val recorder = Recorder { hoferLive }
        val offers = HoferSource(recorder.client, clock = clockAt("2026-12-17T10:00:00Z")).search("käse", region, 30)
        // 135 hits, and the end of the page still has cheese: two more pages, no more
        assertEquals(listOf<String?>("0", "60", "120"), recorder.requests.map { it.url.parameters["offset"] })
        val url = recorder.requests.first().url
        assertEquals("asl.api.hofer.at", url.host)
        assertEquals("/commerce/v3/product-search", url.encodedPath)
        assertEquals("käse", url.parameters["q"])
        assertEquals("60", url.parameters["limit"])
        assertEquals("EUR", url.parameters["currency"])
        assertEquals("walk-in", url.parameters["serviceType"])
        assertEquals(5, offers.size)
    }

    // --- dm ---

    /** product-search.services.dmtech.com search "milch" (3 of 12 products, tile data trimmed). */
    private val dmLive = """{"products":[{"gtin":4066447372366,"dan":1455033,"brandName":"dmBio","title":"Alpenmilch haltbar 3,5%, 1 l","tileData":{"self":"/p/d/1455033/dmbio-alpenmilch-haltbar-3-5-prozent","price":{"price":{"current":{"value":"1,55 €"}},"prefix":"Einzelpreis","tileInfos":["1 l (1,55 € je 1 l)"]},"images":[{"tileSrc":"https://products.dm-static.com/images/f_auto,q_auto,c_fit,h_320,w_320/v1747480606/assets/pas/images/d80e087f-fd60-4f86-b8b4-31371ec294a6/dmbio-alpenmilch-haltbar-3-5-prozent"}]}},{"gtin":4066447372380,"dan":1455021,"brandName":"dmBio","title":"Alpenmilch haltbar 1,5%, 1 l","tileData":{"self":"/p/d/1455021/dmbio-alpenmilch-haltbar-1-5-prozent","price":{"price":{"current":{"value":"1,45 €"}},"prefix":"Einzelpreis","tileInfos":["1 l (1,45 € je 1 l)"]},"images":[{"tileSrc":"https://products.dm-static.com/images/f_auto,q_auto,c_fit,h_320,w_320/v1747480604/assets/pas/images/20f9a5da-1e05-4841-b0b3-ffb7ceef057d/dmbio-alpenmilch-haltbar-1-5-prozent"}]}},{"gtin":4070765022759,"dan":1453941,"brandName":"dmBio","title":"Pflanzendrink Hafer Natur, 1 l","tileData":{"self":"/p/d/1453941/dmbio-pflanzendrink-hafer-natur","price":{"price":{"current":{"value":"1,05 €"}},"prefix":"Einzelpreis","tileInfos":["1 l (1,05 € je 1 l)"]},"images":[{"tileSrc":"https://products.dm-static.com/images/f_auto,q_auto,c_fit,h_320,w_320/v1785014529/assets/pas/images/de182206-4a09-43f8-9669-2f92a1abaa4d/dmbio-pflanzendrink-hafer-natur"}]}}],"count":621,"currentPage":0,"pageSize":12}"""

    @Test fun dmLiveCapture() {
        val (alpenmilch, _, hafer) = DmSource.parseSearchResponse(dmLive)
        assertEquals(ProductKey(Chain.DM, "1455033"), alpenmilch.product.key)
        assertEquals("dmBio Alpenmilch haltbar 3,5%", alpenmilch.product.name)
        assertEquals("dmBio", alpenmilch.product.brand)
        assertEquals("4066447372366", alpenmilch.product.gtin)
        assertEquals(Quantity(1000.0, BaseUnit.MILLILITER), alpenmilch.product.quantity)
        assertEquals(Cents(155), alpenmilch.price) // "1,55 €" with a non-breaking space
        assertNull(alpenmilch.regularPrice)
        assertEquals("https://www.dm.at/p/d/1455033/dmbio-alpenmilch-haltbar-3-5-prozent", alpenmilch.product.webUrl)
        assertTrue(alpenmilch.product.imageUrl!!.startsWith("https://products.dm-static.com/"))
        assertEquals("dmBio Pflanzendrink Hafer Natur", hafer.product.name)
    }

    @Test fun dmSearchRequest() = runTest {
        val recorder = Recorder { dmLive }
        DmSource(recorder.client).search("milch", region, 30)
        val url = recorder.requests.single().url
        assertEquals("product-search.services.dmtech.com", url.host)
        assertEquals("/at/search/crawl", url.encodedPath)
        assertEquals("milch", url.parameters["query"])
        assertEquals("30", url.parameters["pageSize"])
        assertEquals("product", url.parameters["searchType"])
    }

    // --- MPREIS ---

    /** data-hub.mpreis.at Typesense search "milch" (4 of 12 hits) and the prices for store 8450 (3 of them). */
    private val mpreisSearchLive = """{"results":[{"found":1168,"page":1,"hits":[{"document":{"code":"87559","description":"TM BB Vollmilch 3,5% ESL Pfandfl.","id":"87559","image":"https://res.cloudinary.com/dit8huoga/image/upload/v1768489803/api/87559_angle.jpg","mixins":{"markantAttributes":{"data":{"description":{"brandName":"Tirol Milch"},"gtin":"09066001120506"}},"mpreisAttributes":{"gtins":[{"gtin":"09066001120506"}]},"productCustomAttributes":{"packagingUnit":"1000ml","weightDependent":false}},"name":"Bergbauern Milch länger frisch 3,5% 1,0 Liter","prices":{"base":{"unit":{"code":"l","quantity":1}},"deposit":{"amount":0.21},"unit":{"code":"Stk","quantity":1}}}},{"document":{"code":"812693","description":"TirolMilch Tiroler Bergbauern Vollmilch 3,5%","id":"812693","image":"https://res.cloudinary.com/dit8huoga/image/upload/v1768487934/api/812693_angle.jpg","mixins":{"markantAttributes":{"data":{"description":{"brandName":"Tirol Milch"},"gtin":"09006020001066"}},"mpreisAttributes":{"gtins":[{"gtin":"09006020001066"}]},"productCustomAttributes":{"packagingUnit":"500ml","weightDependent":false}},"name":"Bergbauern Vollmilch länger frisch 3,5% 0,5 Liter","prices":{"base":{"unit":{"code":"l","quantity":1}},"deposit":{"amount":0},"unit":{"code":"Stk","quantity":1}}}},{"document":{"code":"812730","description":"TirolMilch Tiroler Bergbauern Buttermilch natur","id":"812730","image":"https://res.cloudinary.com/dit8huoga/image/upload/v1768487946/api/812730_angle.jpg","mixins":{"markantAttributes":{"data":{"description":{"brandName":"Tirol Milch"},"gtin":"09006020006146"}},"mpreisAttributes":{"gtins":[{"gtin":"09006020006146"}]},"productCustomAttributes":{"packagingUnit":"500ml","weightDependent":false}},"name":"Bergbauern Buttermilch Natur 0,5 Liter","prices":{"base":{"unit":{"code":"l","quantity":1}},"deposit":{"amount":0},"unit":{"code":"Stk","quantity":1}}}},{"document":{"code":"815685","description":"TirolMilch Kakao aus Tiroler Bergbauernmilch","id":"815685","image":"https://res.cloudinary.com/dit8huoga/image/upload/v1768488007/api/815685_angle.jpg","mixins":{"markantAttributes":{"data":{"description":{"brandName":"Tirol Milch"},"gtin":"09006020013038"}},"mpreisAttributes":{"gtins":[{"gtin":"09006020013038"}]},"productCustomAttributes":{"packagingUnit":"500ml","weightDependent":false}},"name":"Kakao 0,5 Liter","prices":{"base":{"unit":{"code":"l","quantity":1}},"deposit":{"amount":0},"unit":{"code":"Stk","quantity":1}}}}]}]}"""
    private val mpreisPricesLive = """[{"id":"8450:87559","productId":"87559","site":"8450","price":{"attributes":{"type":"REGULAR_PRICE"},"base":1.57,"effective":1.57,"original":1.57,"promotionType":"","type":"V1NO"}},{"id":"8450:812693","productId":"812693","site":"8450","price":{"attributes":{"type":"REGULAR_PRICE"},"base":2.26,"effective":1.13,"original":1.13,"promotionType":"","type":"V1NO"}},{"id":"8450:812730","productId":"812730","site":"8450","price":{"attributes":{"id":"MPR-20815223","type":"AB"},"base":1.5,"effective":0.75,"original":0.89,"promotionType":"In der Menge billiger","wholesale":{"minQuantity":2}}}]"""

    private fun mpreisRecorder() = Recorder { request ->
        if (request.method == HttpMethod.Post) mpreisSearchLive else mpreisPricesLive
    }

    @Test fun mpreisSearchThenPrices() = runTest {
        val recorder = mpreisRecorder()
        val offers = MpreisSource(recorder.client).search("milch", region, 12)

        val (search, prices) = recorder.requests
        assertEquals(HttpMethod.Post, search.method)
        assertEquals("https://data-hub.mpreis.at/typesense-proxy/multi_search", search.url.toString())
        val body = (search.body as TextContent).text
        assertTrue(body.contains("\"collection\":\"products\""), body)
        assertTrue(body.contains("\"q\":\"milch\""), body)
        assertTrue(body.contains("\"per_page\":12"), body)

        assertEquals("www.mpreis.at", prices.url.host)
        assertEquals("/api/products/prices", prices.url.encodedPath)
        assertEquals("8450", prices.url.parameters["marketId"])
        assertEquals(listOf("87559", "812693", "812730", "815685"), prices.url.parameters.getAll("productIds[]"))

        // the cocoa has no price for this store, so it is left out
        assertEquals(listOf("87559", "812693", "812730"), offers.map { it.product.key.chainProductId })
        val (milk, halfLitre, buttermilk) = offers

        assertEquals("Tirol Milch Bergbauern Milch länger frisch 3,5% 1,0 Liter", milk.product.name)
        assertEquals("Tirol Milch", milk.product.brand)
        assertEquals("9066001120506", milk.product.gtin) // GTIN-14 with a leading zero -> EAN-13
        assertEquals(Quantity(1000.0, BaseUnit.MILLILITER), milk.product.quantity)
        assertEquals(Cents(157), milk.price)
        assertNull(milk.promoText)
        assertNull(milk.product.webUrl)
        assertTrue(milk.product.imageUrl!!.startsWith("https://res.cloudinary.com/"))

        assertEquals(Quantity(500.0, BaseUnit.MILLILITER), halfLitre.product.quantity)
        assertEquals(Cents(113), halfLitre.price)

        // "In der Menge billiger": one costs € 0,89, from 2 on € 0,75 each
        assertEquals(Cents(89), buttermilk.price)
        assertNull(buttermilk.regularPrice)
        assertEquals("ab 2 Stk. je € 0,75", buttermilk.promoText)
    }

    @Test fun mpreisRefreshAsksOnlyForPrices() = runTest {
        val recorder = mpreisRecorder()
        val stored = Product(ProductKey(Chain.MPREIS, "87559"), "Tirol Milch Bergbauern Milch")
        val gone = Product(ProductKey(Chain.MPREIS, "999999"), "Ausgelistet")
        val results = MpreisSource(recorder.client).refresh(listOf(stored, gone), region)

        val request = recorder.requests.single()
        assertEquals(HttpMethod.Get, request.method)
        assertEquals(listOf("87559", "999999"), request.url.parameters.getAll("productIds[]"))
        val found = results[stored.key] as RefreshResult.Found
        assertEquals(stored, found.offer.product)
        assertEquals(Cents(157), found.offer.price)
        assertEquals(RefreshResult.NotFound, results[gone.key])
    }

    /** Every full set is called "1+1 gratis"; quantity and prices say which one it is. */
    @Test fun mpreisSets() {
        fun price(numbers: String) = MpreisSource.parsePrice(Json.parseToJsonElement("{$numbers}"))!!
        fun set(count: Int, each: String, single: String) =
            price(""""effective":$each,"original":$single,"promotionType":"1+1 gratis","wholesale":{"minQuantity":$count}""")
        // prices as shown on mpreis.at on 22.12.2026
        assertEquals(MpreisSource.MpreisPrice(Cents(798), null, "2+1 gratis"), set(3, "5.32", "7.98"))
        assertEquals("4+2 gratis", set(6, "1.12", "1.68").promoText)
        assertEquals("1+1 gratis", set(2, "1.49", "2.98").promoText)
        assertEquals("3 um € 4,50", set(3, "1.5", "1.79").promoText) // not "x+y"
        assertEquals("1+1 gratis", price(""""effective":2.98,"original":2.98,"promotionType":"1+1 gratis"""").promoText)
        assertEquals(MpreisSource.MpreisPrice(Cents(299), Cents(399), "Preisgesenkt"), price(""""effective":2.99,"original":3.99,"promotionType":"Preisgesenkt""""))
    }

    /** Not captured: put together from the search above, a price from [mpreisPricesLive] and the site's code. */
    @Test fun mpreisSalesComeWithTheirPrices() = runTest {
        fun document(id: String, stores: String) = """{"document":{"id":"$id","name":"Produkt $id","product_store_data":$stores}}"""
        fun store(id: String) = """{"productId":"1","storeId":"$id","available":true,"sitePrice":{"effective":0.75,"original":0.89,"promotionType":"In der Menge billiger","wholesale":{"minQuantity":2}}}"""
        val hits = listOf(document("1", "[${store("8450")}]"), document("2", store("8450")), document("3", "[${store("1")}]"), document("4", "[]"))
        val recorder = Recorder { """{"results":[{"found":1686,"hits":$hits,"request_params":{"per_page":250}}]}""" }
        val source = MpreisSource(recorder.client, PoliteGate(Duration.ZERO))
        val page = source.salesPage(region, 0)

        val request = recorder.requests.single() // no second request for the prices
        val search = Json.parseToJsonElement((request.body as TextContent).text).jsonObject["searches"]!!.jsonArray.single().jsonObject
        fun field(name: String) = search[name]!!.jsonPrimitive.content
        assertEquals(listOf("*", "1", "250"), listOf(field("q"), field("page"), field("per_page")))
        assertTrue(
            field("filter_by").endsWith(
                "&& \$product_store_data(storeId:=8450 && sitePrice.effective:>0 && sitePrice.promotionType:=[`1+1 gratis`,`In der Menge billiger`,`Preisgesenkt`])",
            ),
            field("filter_by"),
        )
        assertTrue(field("include_fields").endsWith(",\$product_store_data(productId,storeId,available,sitePrice,strategy:nest_array)"))
        assertEquals(listOf("1", "2"), page.offers.map { it.product.key.chainProductId }) // the others have no price for the store
        assertEquals(MultiBuy(2, Cents(75)), page.offers.first().multiBuy)
        assertTrue(page.hasMore && source.salesPage(region, 5).hasMore)
        assertFalse(source.salesPage(region, 6).hasMore)
    }

    // --- Lidl ---

    /** www.lidl.at search "milch": one of the two hits (an offer from 21.12.), trimmed to the fields Körb reads. */
    private val lidlLive = """{"type":"search","q":"milch","numFound":2,"items":[{"type":"product","code":"11372158","gridbox":{"data":{"productId":11372158,"erpNumber":"11372158","fullTitle":"SALZBURGMILCH Bergbauern H-Vollmilch","brand":{"name":"SALZBURGMILCH","url":"/q/search?q=salzburgmilch","showBrand":true},"canonicalUrl":"/p/salzburgmilch-bergbauern-h-vollmilch/p11372158","storeStartDate":1797807600,"storeEndDate":1797980399,"keyfacts":{"title":"Bergbauern H-Vollmilch"},"image_V1":{"image":"https://www.lidl.at/assets/gcpded00ea48b3a46fc811c1b6502648e80.png","accessibility":"SalzburgMilch Premium Bergbauern H-Milch 3,5% Fett."},"price":{"price":0.89,"packaging":{"text":"Je 1 l"},"currencyCode":"EUR"},"stockAvailability":{"badgeInfo":{"badges":[{"text":"in der Filiale von 21.12. - 22.12.","type":"IN_STORE_FROM_FUTURE_DATE_RANGE"}]}}},"meta":{"ean":"9004584021667"}}}]}"""

    @Test fun lidlLiveCapture() {
        val before = LidlSource.parseSearchResponse(lidlLive, Instant.parse("2026-12-17T12:00:00Z")).single()
        assertEquals(ProductKey(Chain.LIDL, "11372158"), before.product.key)
        assertEquals("SALZBURGMILCH Bergbauern H-Vollmilch", before.product.name)
        assertEquals("SALZBURGMILCH", before.product.brand)
        assertEquals("9004584021667", before.product.gtin)
        assertEquals(Quantity(1000.0, BaseUnit.MILLILITER), before.product.quantity)
        assertEquals(Cents(89), before.price)
        assertEquals("https://www.lidl.at/p/salzburgmilch-bergbauern-h-vollmilch/p11372158", before.product.webUrl)
        // the offer starts on 21.12.: not available yet
        assertTrue(!before.available)
        assertEquals("in der Filiale von 21.12. - 22.12.", before.promoText)

        val during = LidlSource.parseSearchResponse(lidlLive, Instant.parse("2026-12-21T12:00:00Z")).single()
        assertTrue(during.available)
    }

    /** Prices as Lidl sent them to the phone on 23.12.2026 (shortened). */
    @Test fun lidlDealsAndSizes() {
        fun offer(title: String, price: String, extra: String = "", start: Long = 0) = LidlSource.parseSearchResponse(
            """{"items":[{"gridbox":{"data":{"productId":1,"fullTitle":"$title","brand":{"name":"${title.substringBefore(' ')}"},$extra"storeStartDate":$start,"price":{$price},"stockAvailability":{"badgeInfo":{"badges":[{"text":"in der Filiale von 28.12. - 29.12."}]}}}}}]}""",
            Instant.parse("2026-12-23T00:00:00Z"),
        ).single()

        val brie = offer("CHEF SELECT Brie", """"basePrice":{"text":"1 kg = 9.16"},"packaging":{"text":"Je 250 g"},"price":2.29""")
        assertEquals("€ 9,16/kg", brie.unitPrice?.format())

        // the price counts from 4 cans on; one costs 1.59
        val redBull = offer("RED BULL Edition", """"basePrice":{"text":"1 l = 3.80"},"discount":{"deletedPrice":1.59,"percentageDiscount":40},"packaging":{"text":"Ab 4 Stk. je 250 ml (Einzeln = 1.59)"},"oldPrice":1.59,"price":0.95""")
        assertEquals(Cents(159) to null, redBull.price to redBull.regularPrice)
        assertEquals("ab 4 Stk je € 0,95", redBull.promoText)
        assertEquals(MultiBuy(4, Cents(95)), redBull.multiBuy)
        assertEquals("€ 3,80/l", redBull.bestUnitPrice?.format()) // what Lidl says

        val wine = offer("CIMAROSA Rosé", """"packaging":{"text":"Bei 6 Stk. je 0,75 l (Einzeln = 2.99)"},"price":1.99""")
        assertEquals("6 um € 11,94", wine.promoText)
        assertEquals(Cents(5 * 299), wine.totalFor(5))
        assertEquals(Cents(6 * 199), wine.totalFor(6))

        // a crate's price is the crate's
        val beer = offer("KAISER Märzen", """"packaging":{"text":"Je 20x 0,5 l (Einzeln = 1.22)"},"price":13.80""", """"keyfacts":{"supplementalDescription":"<p>REGIONAL ERH&Auml;LTLICH</p>"},""")
        assertEquals(Cents(1380), beer.price)
        assertEquals("KAISER Märzen", beer.product.name)
        assertEquals("in der Filiale von 28.12. - 29.12. · nur regional erhältlich", beer.promoText)

        val soon = offer("FRESHONA Ananas", """"packaging":{"text":"Ab 2 Stk. je 850 ml (Einzeln = 2.29)"},"price":1.79""", start = 1798412400)
        assertEquals("ab 2 Stk je € 1,79 · in der Filiale von 28.12. - 29.12.", soon.promoText)
        assertFalse(soon.available)
    }

    @Test fun lidlSearchRequestAndEmptyAnswer() = runTest {
        val recorder = Recorder {
            """{"type":"empty","version":"v2.0.0","engine":"ldt-searcher","q":"Monster Energy Ultra White","locale":"de_AT","assortment":"AT","resultType":"empty"}"""
        }
        val offers = LidlSource(recorder.client).search("Monster Energy Ultra White", region, 30)
        val url = recorder.requests.single().url
        assertEquals("www.lidl.at", url.host)
        assertEquals("/q/api/search", url.encodedPath)
        assertEquals("Monster Energy Ultra White", url.parameters["q"])
        assertEquals("AT", url.parameters["assortment"])
        assertEquals("30", url.parameters["fetchsize"])
        assertTrue(offers.isEmpty())
    }

    /** Lidl answers 401 when a request accepts only application/json, which is the app's default (22.12.2026). */
    @Test fun lidlAcceptsAnyType() = runTest {
        var accept = ""
        val http = createHttpClient(MockEngine { request ->
            accept = request.headers.getAll(HttpHeaders.Accept).orEmpty().joinToString()
            if ("*/*" in accept) respond(lidlLive, headers = headersOf(HttpHeaders.ContentType, "application/mindshift.search+json;version=2"))
            else respond("", HttpStatusCode.Unauthorized)
        })
        assertEquals(1, LidlSource(http, clock = clockAt("2026-12-17T10:00:00Z")).search("milch", region, 30).size, "Accept was: $accept")
    }
}
