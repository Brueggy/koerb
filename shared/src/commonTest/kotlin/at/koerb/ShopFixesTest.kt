package at.koerb

import at.koerb.alerts.PriceEvent
import at.koerb.compare.PriceCompareService
import at.koerb.compare.SearchTerms
import at.koerb.compare.announcing
import at.koerb.data.KnownPrices
import at.koerb.data.KoerbRepository
import at.koerb.data.isSameItemAs
import at.koerb.data.lineTotal
import at.koerb.history.ArchiveItem
import at.koerb.history.ArchiveMatcher
import at.koerb.history.ArchivePoint
import at.koerb.history.HistoryMerge
import at.koerb.history.HistoryTarget
import at.koerb.model.BaseUnit
import at.koerb.model.Bundesland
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
import at.koerb.refresh.BasketRefresher
import at.koerb.sales.isSale
import at.koerb.sources.ChainSource
import at.koerb.sources.DmSource
import at.koerb.sources.HoferSource
import at.koerb.sources.LidlSource
import at.koerb.sources.MpreisSource
import at.koerb.sources.PennySource
import at.koerb.sources.RefreshResult
import at.koerb.sources.SparSource
import at.koerb.sources.lenientJson
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

/** Prices, sizes and deals that single shops write in their own way, from their saved answers. */
class ShopFixesTest {
    // --- SPAR ---

    private fun spar(master: String, geo: String) = assertNotNull(
        SparSource.parseHit(lenientJson.parseToJsonElement("""{"masterValues":{"productId":"1",$master,"geoInformation":[{"market":"8999","geoValues":{$geo}}]}}""")),
    )

    @Test fun sparsPricesPer100Grams() {
        val brie = spar(
            """"name1":"President","name2":"Brie","name3":"1 KG","slug":"president-brie-p6605476"""",
            """"basePrice":1.49,"calculatedPrice":1.49,"stattPrice":2.19,"displayQuantity":100,"displayUnit":"g","comparisonPrice_price":14.9,"comparisonPrice_quantity":1,"comparisonPrice_unit":"kg","hasAktionsPrice":true,"inAngebot":true""",
        )
        assertEquals(listOf<Any?>(Cents(1490), Cents(2190), "1 kg"), listOf(brie.price, brie.regularPrice, brie.product.quantity?.label()))
        // even when the name says how big the piece is
        val fish = spar(
            """"name1":"S-BUDGET","name2":"Lachsfilet","name3":"250 G","slug":"s-budget-lachsfilet-p1"""",
            """"basePrice":1.79,"calculatedPrice":1.79,"displayQuantity":100,"displayUnit":"g","comparisonPrice_price":17.9,"comparisonPrice_quantity":1,"comparisonPrice_unit":"kg"""",
        )
        assertEquals(Cents(1790) to "1 kg", fish.price to fish.product.quantity?.label())
    }

    @Test fun sparsCrates() {
        val beer = spar(
            """"name1":"Gösser","name2":"Märzen 20x0,5l","name3":"500 ML","slug":"goesser-maerzen-p7944925"""",
            """"basePrice":29.8,"calculatedPrice":14.8,"stattPrice":29.8,"comparisonPrice_price":0.74,"comparisonPrice_quantity":500,"comparisonPrice_unit":"ml","inAngebot":true,"mengenRabatt":true,"promotionBadgeText":"Mengenvorteil ab 40 Stk. je"""",
        )
        assertEquals(Quantity(10_000.0, BaseUnit.MILLILITER), beer.product.quantity)
        assertEquals(Cents(298), beer.unitPrice?.price)
        assertEquals(MultiBuy(2, Cents(1480)), beer.multiBuy) // 40 bottles are two crates
    }

    @Test fun sparsOddSizes() {
        val juice = spar(""""name1":"Aronia Pur     Direktsaft730ml","name3":"0.730 ML","slug":"aronia-pur-direktsaft730ml-p1"""", """"basePrice":9.9,"calculatedPrice":9.9""")
        assertEquals(Quantity(730.0, BaseUnit.MILLILITER), juice.product.quantity)
    }

    @Test fun sparsFreeItemsAndVouchers() {
        val juice = spar(
            """"name1":"Rauch Happy Day","name2":"Drachenfrucht","name3":"1 L","slug":"rauch-happy-day-drachenfrucht-p1"""",
            """"basePrice":2.99,"calculatedPrice":1.99,"stattPrice":2.99,"inAngebot":true,"mengenRabatt":true,"promotionBadgeText":"2 + 1 GRATIS - ab 3 Stk. je"""",
        )
        assertEquals(Cents(299), juice.price)
        assertEquals(3 to Cents(199), juice.multiBuy?.let { it.quantity to it.pricePerItem })
        assertEquals(Cents(598), juice.totalFor(2)) // the third one makes the deal
        val voucher = spar(""""name1":"Milka","name2":"Alpenmilch","name3":"100 G","slug":"milka-alpenmilch-p1"""", """"basePrice":1.99,"calculatedPrice":1.99,"hasAppVoucher":true""")
        assertEquals("Gutschein in der SPAR-App", voucher.promoText)
        assertNull(voucher.regularPrice)
    }

    // --- HOFER ---

    private val hoferDay = LocalDate(2026, 11, 10)

    private fun hofer(name: String, price: String, more: String = "", day: LocalDate = hoferDay) =
        HoferSource.parseItem(lenientJson.parseToJsonElement("""{"sku":"1","name":"$name","brandName":"SONNHOF","price":{$price},"notForSale":true$more}"""), day)

    @Test fun hofersMeatByWeight() {
        val pork = assertNotNull(hofer("Schweinefilet per kg", """"amount":1299,"amountRelevant":650,"perUnitDisplay":"0.5 kg","comparisonDisplay":"€ 12,99/1 kg"""", ""","weightType":"2","sellingSize":null"""))
        assertEquals(Cents(1299) to Quantity(1000.0, BaseUnit.GRAM), pork.price to pork.product.quantity)
        val chicken = assertNotNull(hofer("Maishendlfilet", """"amount":1698,"amountRelevant":1698,"perUnitDisplay":"1 kg"""", ""","weightType":"3","sellingSize":"ungefähr 1 kg/Stück""""))
        assertEquals(Cents(1698), chicken.unitPrice?.price)
        val packed = assertNotNull(hofer("Gouda", """"amount":299,"amountRelevant":299""", ""","weightType":"0","sellingSize":"400 g per Stück""""))
        assertEquals(Cents(299) to "400 g", packed.price to packed.product.quantity?.label())
    }

    @Test fun hofersPieces() {
        fun size(text: String) = assertNotNull(hofer("Tabs", """"amountRelevant":1349""", ""","weightType":"0","sellingSize":"$text"""")).product.quantity
        assertEquals(Quantity(87.0, BaseUnit.PIECE), size("87 pro Stück"))
        assertEquals(Quantity(20.0, BaseUnit.PIECE), size("20 pro Stück per Packung"))
        assertEquals(Quantity(130.0, BaseUnit.PIECE), size("130 WL per Stück"))
        assertNull(size("per Stück"))
        assertNull(size("0,36 KG/ATG per Stück")) // a drained weight isn't the size on other shops' tins
    }

    @Test fun hofersOffersAndTheOnlineShop() {
        val badge = ""","badges":[{"items":[{"displayText":"Tiefpreisaktion"}]}],"onSaleDate":"2026-11-09""""
        val now = assertNotNull(hofer("Batterien", """"amountRelevant":99""", badge))
        assertEquals("Tiefpreisaktion", now.promoText)
        assertTrue(now.isSale)
        assertEquals("ab 09.11.", hofer("Batterien", """"amountRelevant":99""", badge, LocalDate(2026, 11, 8))?.promoText)
        assertNull(hofer("Eis", """"amountRelevant":99""", ""","badges":[{"items":[{"displayText":"Kühlung"}]}]""")?.promoText)
        val lasting = ""","categories":[{"name":"HOFER Preis - Dauerhaft Günstiger"}]"""
        val cream = assertNotNull(hofer("Duo Creme", """"amountRelevant":259,"wasPriceDisplay":"€ 3,29"""", lasting))
        assertEquals("Dauerhaft günstiger" to Cents(329), cream.promoText to cream.regularPrice)
        assertNull(hofer("Duo Creme", """"amountRelevant":259""", lasting)?.promoText)
        assertNull(hofer("Außensauna", """"amountRelevant":479900""", ""","isDropship":true"""))
    }

    @Test fun hofersDepartmentsHelpTheSearch() {
        fun cheese(name: String) = assertNotNull(hofer(name, """"amountRelevant":425""", ""","categories":[{"name":"Käse und Aufstriche"}]"""))
        val gouda = cheese("Gouda")
        val butter = cheese("Butterkäse")
        assertEquals(listOf(butter, gouda), SearchTerms("käse").split(listOf(gouda, butter)).exact)
        val drink = assertNotNull(hofer("Energy Drink", """"amountRelevant":99"""))
        assertTrue(SearchTerms("käse").split(listOf(drink)).exact.isEmpty())
        // "Weihnachten" and "Milchprodukte" say nothing about one product
        assertNull(hofer("Lebkuchen", """"amountRelevant":99""", ""","categories":[{"name":"Weihnachten"},{"name":"Milchprodukte"}]""")?.product?.keywords)
        fun hits(query: String, name: String, brand: String?) =
            SearchTerms(query).split(listOf(gouda.copy(product = Product(ProductKey(Chain.HOFER, "2"), name, brand)))).exact.size
        assertEquals(1, hits("wodka", "Premium Vodka", "CRYSTAL GLACIER"))
        assertEquals(1, hits("hackfleisch", "Faschiertes gemischt", "SONNHOF"))
        assertEquals(1, hits("nudeln", "DE CECCO Teigwaren", "DE CECCO"))
        assertEquals(1, hits("kaffee", "LAVAZZA Caffè Crema, Classico", "LAVAZZA"))
        assertEquals(1, hits("nüsse", "BELLA Walnüsse gerieben", "BELLA"))
        assertEquals(0, hits("nüsse", "GENUSS 100% AUS ÖSTERREICH Beinschinken", "GENUSS 100% AUS ÖSTERREICH"))
        assertEquals(0, hits("wein", "Leichte Steaks, Schwein", "SONNHOF"))
    }

    // --- MPREIS ---

    private fun mpreis(size: String, effective: Double, base: Double?, unit: String = "kg"): Offer {
        val document = """{"id":"1","name":"Bio Rostbraten","description":"TM BB Rind Rostbraten","mixins":{"productCustomAttributes":{"packagingUnit":"$size"}},"prices":{"base":{"unit":{"code":"$unit","quantity":1}}}}"""
        val price = MpreisSource.parsePrice(lenientJson.parseToJsonElement("""{"effective":$effective,"original":$effective${base?.let { ",\"base\":$it" }.orEmpty()}}"""))
        return assertNotNull(MpreisSource.parseDocument(lenientJson.parseToJsonElement(document))).toOffer(assertNotNull(price))
    }

    @Test fun mpreisMeatByWeight() {
        assertEquals("1 kg", mpreis("250g", 37.99, 37.99).product.quantity?.label())
        assertEquals("350 g", mpreis("350g", 16.99, 48.54).product.quantity?.label())
        assertEquals("250 g", mpreis("250g", 37.99, null).product.quantity?.label())
        assertEquals("1 l", mpreis("1000000ml", 3.49, 3.49, "l").product.quantity?.label()) // a typing error at the shop
        assertEquals("800 g", mpreis("800g", 1.99, 4.15).product.quantity?.label()) // a tin, priced by its drained weight
    }

    @Test fun mpreisSecondNameHelpsTheSearch() {
        val meat = mpreis("250g", 37.99, 37.99)
        assertEquals(listOf(meat), SearchTerms("rind rostbraten").split(listOf(meat)).exact)
        assertEquals("Bio Rostbraten", meat.product.name)
    }

    // --- PENNY ---

    private fun penny(price: String, name: String = "Energydrink Ananas", brand: String = "Oxxenkracherl", day: String = "2026-12-23") = PennySource.parseProductsResponse(
        """{"results":[{"sku":"78-554611","name":"$name","brand":{"name":"$brand"},"amount":"250","volumeLabelShort":"ml","price":{$price}}]}""", LocalDate.parse(day),
    ).single()

    @Test fun pennysPriceFromSomeNumberOn() = runTest {
        val cans = penny(""""regular":{"value":24,"promotionType":"FROM","promotionQuantity":24.0},"validityStart":"2026-12-23","validityEnd":"2026-12-30"""")
        assertEquals("ab 24 Stk je € 0,24 bis 30.12.", cans.promoText)
        assertEquals(Cents(576), cans.totalFor(1)) // one can isn't sold at a known price
        assertEquals(Cents(720), cans.totalFor(30))
        assertNull(cans.namedNormalPrice)

        val repository = KoerbRepository(FakeDao(), Day())
        assertEquals(listOf(cans), repository.withSinglePrices(listOf(cans)))
        repository.rememberNormalPrices(listOf(penny(""""regular":{"value":49},"standard":{"value":59}""")))
        val known = repository.withSinglePrices(listOf(cans)).single()
        assertEquals(listOf(Cents(59), Cents(59), Cents(576)), listOf(known.price, known.totalFor(1), known.totalFor(24)))
        repository.addToBasket(known)
        assertEquals(Cents(59), repository.observeBasket().first().single().lineTotal)
    }

    @Test fun pennysAnnouncedSets() {
        val sekt = penny(""""regular":{"value":384,"promotionType":"PER_SET_OF","promotionQuantity":2.0},"validityStart":"2026-12-24","validityEnd":"2026-12-30"""", "Sekt halbtrocken", "Henkell")
        assertEquals("2 um € 7,68 von 24.12. bis 30.12.", sekt.promoText)
        assertEquals(Cents(768), sekt.totalFor(1))
        assertEquals(Cents(1536), sekt.totalFor(3))
        assertFalse(sekt.available)
    }

    @Test fun pennysCardOffersNameTheNormalPrice() {
        val oil = penny(""""regular":{"value":599},"standard":{"value":599},"loyalty":{"value":499}""")
        assertEquals(listOf<Any?>(Cents(599), "mit Kundenkarte € 4,99", Cents(599)), listOf(oil.price, oil.promoText, oil.namedNormalPrice))
        assertNull(penny(""""regular":{"value":128},"loyalty":{"value":109}""").namedNormalPrice) // the price before the card is an offer, too
    }

    @Test fun pennysBrandsKeepProductsApart() = runTest {
        assertEquals("Nescafe Classic", penny(""""regular":{"value":99}""", "Classic", "Nescafe").product.name)
        assertEquals("Enjoy Spritz Aperitivo RTD", penny(""""regular":{"value":99}""", "Enjoy Spritz Aperitivo RTD", "Enjoy Spritz").product.name)

        fun sekt(id: String, brand: String, cents: Long) =
            Offer(Product(ProductKey(Chain.PENNY, id), "Sekt rosé", brand, QuantityParser.parse("750 ml")), PriceScope.National, Cents(cents - 100), regularPrice = Cents(cents))
        val repository = KoerbRepository(FakeDao(), Day())
        repository.rememberNormalPrices(listOf(sekt("1", "Henkell", 769), sekt("2", "Hochriegl", 749)))
        assertEquals(setOf("Henkell Sekt rosé" to Cents(769), "Hochriegl Sekt rosé" to Cents(749)), repository.rememberedPrices(Chain.PENNY).map { it.product.name to it.price }.toSet())
        assertEquals(Cents(749), repository.rememberedPrice(sekt("2", "Hochriegl", 1).product)?.price)
    }

    @Test fun whatIsAnnouncedSaysWhatItTakes() {
        val normal = penny(""""regular":{"value":59}""")
        fun soon(promo: String, price: Long, single: Long = price) = normal.announcing(normal.copy(price = Cents(single), promoText = promo, available = false)).also { assertNull(it.multiBuy, promo) }.promoText
        assertEquals("bald € 0,24 (ab 24 Stk) · von 24.12. bis 30.12.", soon("ab 24 Stk je € 0,24 von 24.12. bis 30.12.", 24))
        assertEquals("bald € 1,99 (6 Stk im Set) · in der Filiale von 28.12. - 29.12.", soon("6 um € 11,94 · in der Filiale von 28.12. - 29.12.", 199, 299))
        assertEquals("bald € 2,99 · nur mit Lidl Plus · in der Filiale von 16.11. - 18.11.", soon("ab 2 Stk je € 2,19 · nur mit Lidl Plus · in der Filiale von 16.11. - 18.11.", 299))
        assertEquals("bald mit Lidl Plus € 0,49 · ab 28.12.", soon("mit Lidl Plus € 0,49 · ab 28.12.", 99))
        assertEquals("bald € 0,49 · von 24.12. bis 30.12.", soon("-17 % von 24.12. bis 30.12.", 49))
    }

    // --- Lidl ---

    private fun lidl(data: String, now: String = "2026-11-10T10:00:00Z") =
        LidlSource.parseSearchResponse("""{"items":[{"gridbox":{"data":{"productId":11711361,"fullTitle":"DANONE Dany Sahne","brand":{"name":"DANONE"},$data}}}]}""", Instant.parse(now))

    /** From 9.11. to 11.11.2026 */
    private val week = """"storeStartDate":1794178800,"storeEndDate":1794437999"""

    private fun plus(flags: String) = lidl(
        """"price":{"currencyCode":"EUR"},"lidlPlus":[{"price":{"price":0.49,"packaging":{"text":"Je 190 g"}}}],
        "regionsPrices":{"1":{"currentLidlPlusPrice":{"price":{"price":0.49,"oldPrice":0.99,"discount":{$flags}}}}},$week""",
    ).single()

    @Test fun lidlPlusPricesAreNotForEveryone() {
        val cream = plus(""""fromRecommendedPrice":false,"fromNormalPriceForLidlPlus":false""")
        assertEquals(listOf<Any?>(Cents(99), "mit Lidl Plus € 0,49 bis 11.11.", null, Cents(99)), listOf(cream.price, cream.promoText, cream.multiBuy, cream.namedNormalPrice))
        assertEquals(LocalDate(2026, 11, 11), cream.validUntil)
        for (flags in listOf(""""fromRecommendedPrice":true,"fromNormalPriceForLidlPlus":false""", """"fromRecommendedPrice":false,"fromNormalPriceForLidlPlus":true""")) {
            val other = plus(flags)
            assertEquals(listOf<Any?>(Cents(49), "nur mit Lidl Plus bis 11.11.", null), listOf(other.price, other.promoText, other.namedNormalPrice))
        }
        val nuts = lidl(""""price":{},"lidlPlus":[{"price":{"price":2.19,"packaging":{"text":"Ab 2 Stk. je 200 g (Einzeln = 2.99)"}}}],$week""").single()
        assertEquals(listOf(Cents(598), Cents(299)), listOf(nuts.totalFor(2), nuts.namedNormalPrice))
    }

    @Test fun lidlOffersSayWhenTheyEnd() {
        val coffee = """"price":{"price":8.49,"oldPrice":11.99,"packaging":{"text":"Ab 2 Stk. je 500 g"},"basePrice":{"text":"1 kg = 16.98 | Einzeln = 11.99"}},"lidlPlus":[{"price":{"price":7.19}}],$week"""
        val now = lidl(coffee).single()
        assertEquals("ab 2 Stk je € 8,49 bis 11.11. · mit Lidl Plus € 7,19", now.promoText)
        assertEquals(MultiBuy(2, Cents(849)), now.multiBuy)
        val after = lidl(coffee, "2026-11-12T10:00:00Z").single()
        assertEquals(listOf<Any?>(Cents(1199), null, true), listOf(after.price, after.promoText, after.isNormalPrice))
        assertTrue(lidl(""""price":{"price":1.99},$week""", "2026-11-12T10:00:00Z").isEmpty())
    }

    @Test fun lidlTextsWithOddSpacesAndShortWords() {
        val tomatoes = lidl(
            """"price":{"price":1.99,"packaging":{"text":"Je 750 g\u00a0|\u00a01 kg = 2.65 €"},"basePrice":{"text":"(Sortimentsprodukt:\u00a0500\u00a0g\u00a0=\u00a01.99\u00a0| 1\u00a0kg\u00a0=\u00a03.98)"}},
            "keyfacts":{"description":"<ul><li>Versch. Sorten</li></ul>"}""",
        )
        assertEquals(listOf("750 g", "500 g"), tomatoes.map { it.product.quantity?.label() })
        assertEquals("DANONE Dany Sahne versch. Sorten", tomatoes.first().product.name)
        assertNull(LidlSource.parseSize("1 kg = 9.16"))
    }

    private fun product(id: String, name: String, size: String?, gtin: String? = null) = Product(ProductKey(Chain.LIDL, id), name, null, size?.let(QuantityParser::parse), gtin)
    private fun offer(product: Product, cents: Long, before: Long? = null, until: LocalDate? = null) =
        Offer(product, PriceScope.National, Cents(cents), before?.let(::Cents), validUntil = until)

    @Test fun anotherSizeIsAnotherProduct() = runTest {
        val small = product("11006921", "Coca-Cola, Fanta oder Sprite", "1,5 l")
        assertFalse(small.isSameItemAs(small.copy(quantity = QuantityParser.parse("2 l"))))
        assertTrue(small.isSameItemAs(small.copy(quantity = null)))
        // PENNY's numbers stay with the product: here only the size was read wrong before
        val drink = Product(ProductKey(Chain.PENNY, "78-554637"), "Energydrink", "Oxxenkracherl", Quantity(0.25, BaseUnit.MILLILITER))
        assertTrue(drink.isSameItemAs(drink.copy(quantity = QuantityParser.parse("250 ml"))))
        assertFalse(product("1", "Märzenbier", "6 l", "90129025").isSameItemAs(product("2", "Märzenbier", "10 l", "90129025")))
        val repository = KoerbRepository(FakeDao(), Day())
        repository.rememberNormalPrices(listOf(offer(small.copy(quantity = QuantityParser.parse("2 l")), 149, before = 289)))
        assertNull(repository.rememberedPrice(small))
    }

    private class Shop(override val chain: Chain, var offers: List<Offer>) : ChainSource {
        override suspend fun search(query: String, region: RegionContext, limit: Int) = offers
    }

    private class Day(var now: Instant = Instant.parse("2026-12-24T06:15:00Z")) : Clock {
        override fun now() = now
    }

    @Test fun lidlGivesAProductAnotherNumber() = runTest {
        val region = RegionContext(Bundesland.WIEN)
        val ham = product("12321780", "Casa Mia Tasse Crudo", "240 g", "8027309003473")
        val again = offer(product("66000754", "CASA MIA Tasse Crudo", "240 g", "8027309003473"), 799)
        val found = assertIs<RefreshResult.Found>(Shop(Chain.LIDL, listOf(again)).refresh(listOf(ham), region).getValue(ham.key))
        assertEquals(ham.key to Cents(799), found.offer.product.key to found.offer.price)
        // two offers for it at once: the better one
        val both = Shop(Chain.LIDL, listOf(offer(ham, 999), again)).refresh(listOf(ham), region).getValue(ham.key)
        assertEquals(Cents(799), assertIs<RefreshResult.Found>(both).offer.price)
        val bigger = Shop(Chain.LIDL, listOf(offer(product("3", "Tasse Crudo", "500 g", "8027309003473"), 1299)))
        assertEquals(RefreshResult.NotFound, bigger.refresh(listOf(ham), region).getValue(ham.key))
        // elsewhere only the number counts
        val billa = ham.copy(key = ProductKey(Chain.BILLA, "1"))
        assertEquals(RefreshResult.NotFound, Shop(Chain.BILLA, listOf(offer(billa.copy(key = ProductKey(Chain.BILLA, "2")), 799))).refresh(listOf(billa), region).getValue(billa.key))
    }

    @Test fun anEndedOfferLeavesTheBasketAtOnce() = runTest {
        val clock = Day()
        val repository = KoerbRepository(FakeDao(), clock)
        val shop = Shop(Chain.LIDL, emptyList())
        val refresher = BasketRefresher(repository, mapOf(Chain.LIDL to shop), clock = clock)
        suspend fun row(key: Product) = repository.observeBasket().first().single { it.productKey == key.key.asString() }
        val salmon = product("11235434", "NAUTICA Räucherlachs", "300 g")
        val pasta = product("2", "BARILLA Nudeln", "1 kg")
        val lastDay = LocalDate(2026, 12, 24)
        for (item in listOf(offer(salmon, 539, before = 649, until = lastDay), offer(pasta, 199, until = lastDay))) {
            repository.rememberNormalPrices(listOf(item))
            repository.addToBasket(item)
        }
        refresher.refresh()
        assertEquals(539L to true, row(salmon).run { priceCents to available }) // the offer still runs today
        clock.now += 1.days
        val events = refresher.refresh().events
        assertEquals(649L to true, row(salmon).run { priceCents to available })
        assertEquals(199L to false, row(pasta).run { priceCents to available })
        assertEquals(1, events.filterIsInstance<PriceEvent.Unavailable>().size)
        assertTrue(events.filterIsInstance<PriceEvent.Rose>().single().offerOver)
        assertTrue(refresher.refresh().events.isEmpty())
    }

    @Test fun aKiloIsNoRiseFrom100Grams() = runTest {
        val clock = Day()
        val repository = KoerbRepository(FakeDao(), clock)
        val brie = Product(ProductKey(Chain.SPAR, "1"), "President Brie", "President", QuantityParser.parse("100 g"))
        repository.addToBasket(offer(brie, 149))
        val shop = Shop(Chain.SPAR, listOf(offer(brie.copy(quantity = QuantityParser.parse("1 kg")), 1490)))
        val refresher = BasketRefresher(repository, mapOf(Chain.SPAR to shop), clock = clock)
        assertTrue(refresher.refresh().events.isEmpty())
        assertEquals(listOf(1490L), repository.observeHistory(brie.key.asString()).first().map { it.priceCents }) // nothing to compare 100 g with
        shop.offers = shop.offers.map { it.copy(price = Cents(1290)) }
        assertIs<PriceEvent.Dropped>(refresher.refresh().events.single())
    }

    // --- dm ---

    @Test fun dmCountsPieces() {
        fun size(title: String, info: String = "") = DmSource.parseSearchResponse(
            """{"products":[{"dan":1,"brandName":"Jessa","title":"$title","tileData":{"price":{"price":{"current":{"value":"1,55 €"}},"tileInfos":["$info"]}}}]}""",
        ).single().run { product.name to product.quantity?.label() }
        assertEquals("Jessa Slipeinlagen Normal" to "50 Stk", size("Slipeinlagen Normal, 50 St"))
        assertEquals("Jessa Pfefferminztee" to "20 Stk", size("Pfefferminztee, 20 Btl"))
        assertEquals("Jessa Cola Zero" to "500 ml", size("Cola Zero, 500 ml EINWEG mit Pfand"))
        assertEquals("Jessa Badesalz" to "250 ml", size("Badesalz", "0,25 l (7,00 € je 1 l)"))
        assertEquals("Jessa Badesalz" to null, size("Badesalz", "Dauerpreis seit 12.03.2026"))
        assertEquals("Jessa Lidschatten 02, 0 kg" to null, size("Lidschatten 02, 0 kg"))
    }

    // --- old prices from the archive ---

    @Test fun theArchiveHasThePriceEachOfADeal() {
        fun day(text: String) = LocalDate.parse(text)
        val history = listOf(ArchivePoint(day("2026-10-22"), Cents(159)), ArchivePoint(day("2026-11-20"), Cents(106)))
        val (kept, until) = HistoryMerge.withoutRunningDeal(history, day("2026-12-17"), single = Cents(159), each = Cents(106))
        assertEquals(history.take(1) to day("2026-11-19"), kept to until)
        assertEquals(history to day("2026-12-17"), HistoryMerge.withoutRunningDeal(history, day("2026-12-17"), Cents(159), null))

        fun found(target: HistoryTarget) = ArchiveMatcher(listOf(target)).apply {
            offer(ArchiveItem(Chain.BILLA, "00-887208", "1664 Blanc", null, listOf(ArchivePoint(day("2026-12-17"), Cents(109)))))
        }.results()
        val beer = HistoryTarget("BILLA:00-887208", Chain.BILLA, "00-887208", "1664 Blanc", currentPrice = Cents(219))
        assertTrue(found(beer).isEmpty())
        assertEquals(1, found(beer.copy(dealPrice = Cents(110))).size) // 1+1 gratis
    }

    // --- the prices that come with the app ---

    @Test fun knownPricesAreUsable() {
        val all = KnownPrices.all
        assertEquals(all.size, all.map { it.product.key }.toSet().size)
        assertTrue(all.all { it.price.value > 0 && it.isNormalPrice && '*' !in it.product.name })
        assertTrue(all.all { offer -> offer.product.quantity.let { it == null || it.amount >= 1.0 } })
        assertEquals(Cents(659) to "750 g", all.single { it.product.key.chainProductId == "78-429043" }.run { price to product.quantity?.label() })
        // two entries for one product would hide one of the prices
        all.groupBy { it.product.key.chain }.values.forEach { offers ->
            offers.forEach { a -> assertEquals(1, offers.count { it.product.isSameItemAs(a.product) }, a.product.name) }
        }
    }
}
