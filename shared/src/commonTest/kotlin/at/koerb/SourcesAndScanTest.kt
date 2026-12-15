package at.koerb

import at.koerb.model.BaseUnit
import at.koerb.model.Cents
import at.koerb.model.Chain
import at.koerb.model.Offer
import at.koerb.model.PriceScope
import at.koerb.model.Product
import at.koerb.model.ProductKey
import at.koerb.model.Quantity
import at.koerb.scan.ChainComparison
import at.koerb.scan.Match
import at.koerb.scan.OpenFoodFactsClient
import at.koerb.scan.ProductMatcher
import at.koerb.scan.ReferenceProduct
import at.koerb.scan.ScanComparison
import at.koerb.sources.BillaSource
import at.koerb.sources.LidlSource
import at.koerb.sources.SparSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/*
 * Fixtures follow the field names in Heisse Preise's adapters, NOT captured live responses.
 * Phase 1 replaces them with real captures (see PLAN.md §9).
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

    @Test fun billaSkipsItemsWithoutPrice() {
        assertTrue(BillaSource.parseProductsResponse("""{"results":[{"sku":"00-1","name":"Ohne Preis","price":{}}]}""", PriceScope.National).isEmpty())
    }

    @Test fun sparBothResponseShapesAndWeightedItems() {
        val hit = """{"masterValues":{"product-number":"7230","title":"SPAR Natur*pur","short-description":"Bio-Vollmilch",
            "short-description-3":"1 l EINWEG","price":1.69,"price-per-unit":"€1.69/L"}}"""
        val weighted = """{"masterValues":{"product-number":"999","title":"Paradeiser","short-description":"lose",
            "item-type":"WeightProduct","price":0.5,"price-per-unit":"€3.98/KG"}}"""
        val flat = SparSource.parseSearchResponse("""{"hits":[$hit,$weighted]}""")
        val nested = SparSource.parseSearchResponse("""{"hits":{"hits":[$hit]}}""")
        assertEquals(nested.single(), flat.first())

        val milk = flat.first()
        assertEquals("SPAR Natur*pur Bio-Vollmilch", milk.product.name)
        assertEquals(Cents(169), milk.price)
        assertEquals(Quantity(1000.0, BaseUnit.MILLILITER), milk.product.quantity)

        val tomatoes = flat[1]
        assertEquals(Cents(398), tomatoes.price) // per kg
        assertEquals(Quantity(1000.0, BaseUnit.GRAM), tomatoes.product.quantity)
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

    @Test fun lidlBasePriceTexts() {
        assertEquals(Quantity(500.0, BaseUnit.GRAM), LidlSource.parseBasePriceText("500 g (1 kg = 3,98)"))
        assertEquals(Quantity(1000.0, BaseUnit.GRAM), LidlSource.parseBasePriceText("per kg"))
        assertEquals(Quantity(1000.0, BaseUnit.GRAM), LidlSource.parseBasePriceText("1 kg = 3,98"))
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
