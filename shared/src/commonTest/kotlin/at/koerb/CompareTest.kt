package at.koerb

import at.koerb.compare.BasketComparison
import at.koerb.compare.ChainPrice
import at.koerb.compare.ProductComparison
import at.koerb.compare.SameProduct
import at.koerb.compare.SameProductMatch
import at.koerb.compare.SearchTerms
import at.koerb.compare.Words
import at.koerb.compare.verdict
import at.koerb.model.BaseUnit
import at.koerb.model.Cents
import at.koerb.model.Chain
import at.koerb.model.MultiBuy
import at.koerb.model.Offer
import at.koerb.model.PriceScope
import at.koerb.model.Product
import at.koerb.model.ProductKey
import at.koerb.model.Quantity
import at.koerb.sources.DmSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Search filtering and price comparison, with product names the shops returned live on 17.12.2026. */
class CompareTest {
    private var nextId = 0
    private fun offer(chain: Chain, name: String, brand: String?, ml: Double?, cents: Long, gtin: String? = null) = Offer(
        Product(ProductKey(chain, "${nextId++}"), name, brand, ml?.let { Quantity(it, BaseUnit.MILLILITER) }, gtin),
        PriceScope.National,
        Cents(cents),
    )
    private fun names(offers: List<Offer>) = offers.map { it.product.name }

    private val billaCola = listOf(
        offer(Chain.BILLA, "Coca Cola Zero", "Coca Cola", 1500.0, 249),
        offer(Chain.BILLA, "fritz-kola", "fritz-kola", 330.0, 155),
        offer(Chain.BILLA, "ORGANICS Simply Cola by Red Bull", "Red Bull", 330.0, 159),
        offer(Chain.BILLA, "Coca Cola Zero", "Coca Cola", 500.0, 165),
        offer(Chain.BILLA, "BILLA Picknickkorb Jausenzeit", null, null, 2490),
        offer(Chain.BILLA, "Coca Cola Zero Minicans 12er", "Coca Cola", 1800.0, 949),
        offer(Chain.BILLA, "Coca Cola Zero Zero", "Coca Cola", 500.0, 165),
        offer(Chain.BILLA, "Clever Cola Zero", "CLEVER", 1500.0, 69),
        offer(Chain.BILLA, "Gönrgy Energy Cola-Cherry Zero", "Gönrgy", 500.0, 149),
    )

    @Test fun searchKeepsOnlyHitsWithEveryWord() {
        val split = SearchTerms("coca cola zero").split(billaCola)
        assertEquals(
            listOf("Coca Cola Zero", "Coca Cola Zero", "Coca Cola Zero Minicans 12er", "Coca Cola Zero Zero"),
            names(split.exact),
        )
        assertTrue(split.similar.isEmpty())

        // Hofer's own search adds chocolate ("cola" sits inside "chocolate") and other Coca-Cola drinks
        val hofer = listOf(
            offer(Chain.HOFER, "COCA-COLA Limonaden, Coca-Cola Zero", "COCA-COLA", 500.0, 165),
            offer(Chain.HOFER, "COCA-COLA Limonaden, Light", "COCA-COLA", 2000.0, 199),
            offer(Chain.HOFER, "COCA-COLA Limonaden, Zero", "COCA-COLA", 2000.0, 199),
            offer(Chain.HOFER, "MATTEL Kartenspiele, UNO Zero", "MATTEL", null, 499),
            offer(Chain.HOFER, "GOURMET FINEST CUISINE Chocolate Sticks Deluxe, Orange", "GOURMET FINEST CUISINE", null, 229),
        )
        assertEquals(
            listOf("COCA-COLA Limonaden, Coca-Cola Zero", "COCA-COLA Limonaden, Zero"),
            names(SearchTerms("coca cola zero").split(hofer).exact),
        )
    }

    @Test fun similarOnlyWhenNothingMatchesEveryWord() {
        val terms = SearchTerms("monster ultra white")
        val hoferJunk = listOf(
            offer(Chain.HOFER, "Schlumberger Sekt, Ice White", null, 750.0, 789),
            offer(Chain.HOFER, "Bilderbuch zum Vorlesen, Grumm Monster", null, null, 399),
            offer(Chain.HOFER, "HAMMER Kraftstation Ultra", null, null, 47900),
        )
        val none = terms.split(hoferJunk)
        assertTrue(none.exact.isEmpty() && none.similar.isEmpty())
        assertEquals("monster ultra", terms.broader(Chain.MPREIS))
        assertEquals("monster energy", terms.broader(Chain.SPAR)) // there the white can's name says neither "ultra" nor "white"

        val mpreis = listOf(
            offer(Chain.MPREIS, "Monster Ultra Violet 0,5 Liter", "Monster", 500.0, 169),
            offer(Chain.MPREIS, "Monster Ultra Paradise 0,5 Liter", "Monster", 500.0, 169),
            offer(Chain.MPREIS, "Toffifee White Chocolate", "Storck", null, 169),
        )
        val similar = terms.split(mpreis)
        assertTrue(similar.exact.isEmpty())
        assertEquals(listOf("Monster Ultra Violet 0,5 Liter", "Monster Ultra Paradise 0,5 Liter"), names(similar.similar))

        assertNull(SearchTerms("monster white").broader(Chain.MPREIS)) // two words: no similar hits, no second request
        assertTrue(SearchTerms("monster white").split(mpreis).similar.isEmpty())
    }

    @Test fun wordMatching() {
        assertTrue(Words.matchesAny("kase", Words.all("Butterkäse")))
        assertTrue(Words.matchesAny(Words.normalize("kaese"), Words.all("Käse")))
        assertTrue(Words.matchesAny("milch", Words.all("Bergbauern H-Vollmilch")))
        assertTrue(Words.matchesAny("tomaten", Words.all("Tomate rot")))
        assertTrue(Words.matchesAny("cocacola", Words.all("Coca Cola")))
        assertFalse(Words.matchesAny("cola", Words.all("Chocolate Sticks")))
        assertFalse(Words.matchesAny("ei", Words.all("Weißwein")))
    }

    @Test fun sameProductAcrossChains() {
        val billa = offer(Chain.BILLA, "Coca Cola Zero", "Coca Cola", 500.0, 165).product
        val spar = listOf(
            offer(Chain.SPAR, "Coca Cola Zero Zucker Zero Koffein", "Coca Cola", 500.0, 165),
            offer(Chain.SPAR, "Coca-Cola zero  0,33l Dose", "Coca-Cola zero  0,33l Dose", 330.0, 139),
            offer(Chain.SPAR, "Coca-Cola Zero  0,5l Pet Fl.", "Coca-Cola Zero  0,5l Pet Fl.", 500.0, 165),
            offer(Chain.SPAR, "Coca Cola Zero Zucker  Lemon", "Coca Cola", 500.0, 165),
            offer(Chain.SPAR, "Pepsi Cola zero sugar", "Pepsi", 1500.0, 199),
        )
        val match = assertNotNull(SameProduct.find(billa, spar))
        assertEquals("Coca-Cola Zero  0,5l Pet Fl.", match.offer.product.name)
        assertTrue(match.certain)
        assertEquals(true, match.sameSize)

        val dm = listOf(offer(Chain.DM, "Coca-Cola Erfrischungsgetränk Cola Zero", "Coca-Cola", 500.0, 170))
        assertTrue(SameProduct.find(billa, dm)!!.certain)

        // Penny only has multi-product offers, MPreis the wrong size next to other drinks
        val penny = listOf(offer(Chain.PENNY, "Coca-Cola Original, Zero od. Fanta", null, 330.0, 139))
        assertNull(SameProduct.find(billa, penny))
        val mpreis = listOf(
            offer(Chain.MPREIS, "Pepsi Zero 0,5 Liter", "Pepsi", 500.0, 149),
            offer(Chain.MPREIS, "Coca-Cola Zero 1,5 Liter", "Coca-Cola", 1500.0, 124),
        )
        val otherSize = SameProduct.find(billa, mpreis)!!
        assertEquals(false, otherSize.sameSize)
        assertEquals("Coca-Cola Zero 1,5 Liter", otherSize.offer.product.name)

        // never another brand or a flavour
        assertNull(SameProduct.find(billa, listOf(offer(Chain.HOFER, "COCA-COLA Limonaden, Light", "COCA-COLA", 500.0, 165))))
        assertNull(SameProduct.find(billa, listOf(spar[3])))
        assertEquals("Coca Cola Zero", SameProduct.searchQuery(billa))
    }

    @Test fun monsterUltraWhite() {
        val billa = offer(Chain.BILLA, "Monster Energy Ultra White", "Monster", 500.0, 169).product
        val mpreis = offer(Chain.MPREIS, "Monster Energy Ultra 0,5 Liter", "Monster", 500.0, 169)
        val paradise = offer(Chain.SPAR, "Monster Energy Ultra Paradise zero sugar", "Monster Energy", 500.0, 169)
        val guess = assertNotNull(SameProduct.find(billa, listOf(mpreis)))
        assertTrue(guess.certain) // MPreis calls the white can "Monster Energy Ultra", see KnownNames
        assertNull(SameProduct.find(billa, listOf(paradise)))
        assertEquals("Monster Ultra White", SameProduct.searchQuery(billa)) // "Energy" says nothing about which drink
    }

    @Test fun sameBarcodeIsSure() {
        val dm = offer(Chain.DM, "Alpenmilch haltbar 3,5%", "dmBio", 1000.0, 155, gtin = "4066447372366").product
        val other = offer(Chain.BILLA, "Bio Milch", "Ja! Natürlich", 1000.0, 149, gtin = "04066447372366")
        assertTrue(SameProduct.find(dm, listOf(other))!!.sameGtin)
    }

    @Test fun comparisonAndBasket() {
        val cola = offer(Chain.BILLA, "Coca Cola Zero", "Coca Cola", 500.0, 165)
        val chips = offer(Chain.BILLA, "Chips Paprika", "Kelly's", null, 299)
        fun sure(o: Offer) = SameProductMatch(o, sameGtin = false, sameSize = true, certain = true)
        val colaCompared = ProductComparison.sorted(
            cola,
            listOf(
                ChainPrice(Chain.BILLA, sure(cola), null),
                ChainPrice(Chain.SPAR, sure(offer(Chain.SPAR, "Coca-Cola Zero", "Coca-Cola", 500.0, 159)), null),
                ChainPrice(Chain.HOFER, null, null),
                ChainPrice(Chain.LIDL, null, "Shop antwortet nicht"),
            ),
        )
        assertEquals(listOf(Chain.SPAR, Chain.BILLA, Chain.HOFER, Chain.LIDL), colaCompared.chains.map { it.chain })
        assertEquals(Chain.SPAR, colaCompared.cheapest?.chain)

        val chipsCompared = ProductComparison(
            chips,
            listOf(
                ChainPrice(Chain.BILLA, sure(chips), null),
                ChainPrice(Chain.SPAR, null, null),
                ChainPrice(Chain.HOFER, sure(offer(Chain.HOFER, "KELLY'S Chips Paprika", "KELLY'S", null, 279)), null),
            ),
        )
        val basket = BasketComparison.of(
            listOf(cola.product to colaCompared, chips.product to chipsCompared),
            listOf(Chain.BILLA, Chain.SPAR, Chain.HOFER),
        )
        val billa = basket.chains.first { it.chain == Chain.BILLA }
        assertEquals(Cents(464), billa.total)
        assertEquals(billa, basket.cheapestComplete) // the only chain with both items
        assertEquals(listOf(Chain.BILLA, Chain.SPAR, Chain.HOFER), basket.ranked.map { it.chain }) // Hofer € 2,79 (1/2) after Spar € 1,59 (1/2)
        assertEquals(listOf("Chips Paprika"), basket.chains.first { it.chain == Chain.SPAR }.missing.map { it.name })
    }

    @Test fun offersThatHaventStartedAreNeverTheCheapest() {
        val billa = offer(Chain.BILLA, "Coca Cola Zero", "Coca Cola", 500.0, 165)
        val upcoming = offer(Chain.LIDL, "Coca-Cola Zero", "Coca-Cola", 500.0, 99).copy(available = false, promoText = "in der Filiale von 28.12. - 30.12.")
        fun price(o: Offer) = ChainPrice(o.product.key.chain, SameProduct.find(billa.product, listOf(o)), null)
        val compared = ProductComparison.sorted(billa, listOf(price(upcoming), price(billa)))
        assertEquals(Chain.BILLA, compared.cheapest?.chain)
        assertEquals(listOf(Chain.BILLA, Chain.LIDL), compared.chains.map { it.chain }) // still listed, after the rest

        val basket = BasketComparison.of(listOf(billa.product to compared), listOf(Chain.BILLA, Chain.LIDL))
        assertEquals(Chain.BILLA, basket.cheapestComplete?.chain)
        assertEquals(1, basket.chains.first { it.chain == Chain.LIDL }.missing.size)

        // of two equal hits in one chain, the one on sale today wins even if it costs more
        val today = offer(Chain.LIDL, "Coca-Cola Zero", "Coca-Cola", 500.0, 149)
        assertEquals(today, SameProduct.find(billa.product, listOf(upcoming, today))?.offer)
    }

    @Test fun otherPackSizesAreConvertedInTheBasket() {
        val billa = offer(Chain.BILLA, "Coca Cola Zero", "Coca Cola", 500.0, 165)
        val small = offer(Chain.HOFER, "Coca-Cola Zero", "Coca-Cola", 250.0, 89)
        fun price(o: Offer) = ChainPrice(o.product.key.chain, SameProduct.find(billa.product, listOf(o)), null)
        val compared = ProductComparison.sorted(billa, listOf(price(small), price(billa)))
        val basket = BasketComparison.of(listOf(billa.product to compared), listOf(Chain.BILLA, Chain.HOFER))
        assertEquals(Cents(178), basket.chains.first { it.chain == Chain.HOFER }.total) // 2 x € 0,89 for the same amount
        assertEquals(Chain.BILLA, basket.cheapestComplete?.chain)

        // the same barcode is the same pack, even if the shops write its size differently
        val sameCode = SameProductMatch(small, sameGtin = true, sameSize = false, certain = true, referenceQuantity = billa.product.quantity)
        assertEquals(Cents(89), sameCode.comparablePrice)
    }

    private fun match(o: Offer, certain: Boolean = true) = SameProductMatch(o, sameGtin = false, sameSize = true, certain = certain)

    /** One entry per basket item: chain -> its match there (null = not found). */
    private fun basket(vararg items: Pair<Offer, Map<Chain, SameProductMatch?>>): BasketComparison {
        val chains = items.flatMap { it.second.keys }.distinct()
        return BasketComparison.of(
            items.map { (item, found) -> item.product to ProductComparison.sorted(item, chains.map { ChainPrice(it, found[it], null) }) },
            chains,
        )
    }

    /** Seen on the phone on 22.12.2026: three chains had 1 of 2 products each, and "Am meisten hat PENNY" (an unsure match). */
    @Test fun aTieIsNotAWinner() {
        val spar = offer(Chain.SPAR, "Schärdinger Vollmilch 3,5%", "Schärdinger", 1000.0, 151)
        val billa = offer(Chain.BILLA, "Clever Vollmilch", "Clever", 1000.0, 132)
        val penny = offer(Chain.PENNY, "Bergbauern-Vollmilch", "Schärdinger", 1000.0, 129)
        val result = basket(
            spar to mapOf(Chain.SPAR to match(spar), Chain.BILLA to null, Chain.PENNY to match(penny, certain = false)),
            billa to mapOf(Chain.SPAR to null, Chain.BILLA to match(billa), Chain.PENNY to null),
        )
        val verdict = result.verdict()
        assertEquals("Keine Kette hat alle 2 Produkte. Je 1 von 2 haben BILLA, SPAR und PENNY.", verdict.headline)
        assertEquals(listOf("Die Summen sind nicht vergleichbar, weil nicht überall dasselbe fehlt."), verdict.notes)
        assertEquals(1, result.ranked.last().uncertain) // the unsure one goes last, although it's the cheapest

        val butter = offer(Chain.BILLA, "Clever Butter", "Clever", 250.0, 199)
        val more = basket(
            spar to mapOf(Chain.SPAR to match(spar), Chain.BILLA to null),
            billa to mapOf(Chain.SPAR to null, Chain.BILLA to match(billa)),
            butter to mapOf(Chain.SPAR to null, Chain.BILLA to match(butter)),
        )
        assertEquals("Keine Kette hat alle 3 Produkte. Am meisten hat BILLA: 2 von 3.", more.verdict().headline)
    }

    @Test fun verdictForACompleteBasket() {
        val milk = offer(Chain.BILLA, "Milch", "NÖM", 1000.0, 150)
        val sparMilk = offer(Chain.SPAR, "Milch", "NÖM", 1000.0, 140)
        val pennyMilk = offer(Chain.PENNY, "Milch", "NÖM", 1000.0, 120)

        assertEquals("SPAR: ${Cents(140).format()} für das Produkt", basket(milk to mapOf(Chain.BILLA to match(milk), Chain.SPAR to match(sparMilk))).verdict().headline)

        // the cheapest is only an unsure match: say so, and name the cheapest sure one
        val unsure = basket(milk to mapOf(Chain.BILLA to match(milk), Chain.SPAR to match(sparMilk), Chain.PENNY to match(pennyMilk, certain = false))).verdict()
        assertTrue(unsure.headline.startsWith("PENNY"))
        assertTrue("Nur mit sicheren Treffern: SPAR ${Cents(140).format()}" in unsure.notes, unsure.notes.toString())

        val tie = basket(milk to mapOf(Chain.BILLA to match(milk), Chain.HOFER to match(offer(Chain.HOFER, "Milch", "NÖM", 1000.0, 150)))).verdict()
        assertEquals("BILLA und HOFER: ${Cents(150).format()} für das Produkt", tie.headline)

        val alone = basket(milk to mapOf(Chain.BILLA to match(milk), Chain.SPAR to null)).verdict()
        assertEquals("BILLA: ${Cents(150).format()} für das Produkt", alone.headline)
        assertEquals(listOf(true, false), listOf(tie, alone).map { it.best!!.compared }) // cheapest only next to a rival
        assertEquals(listOf("Nur dort gefunden, es gibt also keinen Vergleich."), alone.notes)
    }

    @Test fun onlyRealWinnersGetTheStar() {
        val milk = offer(Chain.BILLA, "Milch", "NÖM", 1000.0, 150)
        fun compared(vararg others: Pair<Chain, Long?>) = ProductComparison.sorted(
            milk,
            listOf(ChainPrice(Chain.BILLA, match(milk), null)) +
                others.map { (chain, cents) -> ChainPrice(chain, cents?.let { match(offer(chain, "Milch", "NÖM", 1000.0, it)) }, null) },
        )
        assertEquals(emptySet(), compared(Chain.SPAR to null).winners)
        assertEquals(setOf(Chain.SPAR), compared(Chain.SPAR to 140).winners)
        assertEquals(setOf(Chain.SPAR, Chain.HOFER), compared(Chain.SPAR to 140, Chain.HOFER to 140).winners)
        assertTrue(compared(Chain.SPAR to 150).samePriceEverywhere)
        assertFalse(compared(Chain.SPAR to 140).samePriceEverywhere)

        // the sentence above the list
        assertEquals("nur bei BILLA gefunden", compared(Chain.SPAR to null).summary)
        assertEquals("am günstigsten bei SPAR", compared(Chain.SPAR to 140).summary)
        assertEquals("bei BILLA und SPAR gleich teuer", compared(Chain.SPAR to 150).summary)
        assertEquals("am günstigsten bei SPAR und HOFER", compared(Chain.SPAR to 140, Chain.HOFER to 140).summary)
    }

    @Test fun multiBuyDeals() {
        fun deal(text: String, cents: Long) = MultiBuy.parse(text, Cents(cents))
        assertEquals(MultiBuy(2, Cents(249)), deal("ab 2 Stk je € 2,49 bis 23.12.", 379)) // PENNY
        assertEquals(MultiBuy(2, Cents(75)), deal("ab 2 Stk. je € 0,75", 89)) // MPREIS
        assertEquals(MultiBuy(2, Cents(399)), deal("Mengenvorteil ab 2 Stk. je € 3,99", 489)) // SPAR
        assertEquals(MultiBuy(2, Cents(100), setPrice = Cents(199)), deal("1+1 gratis", 199))
        assertEquals(MultiBuy(3, Cents(133), setPrice = Cents(398)), deal("2+1", 199))
        assertEquals(MultiBuy(4, Cents(100), setPrice = Cents(398)), deal("2+2 Gratis", 199))
        assertEquals(MultiBuy(2, Cents(150), setPrice = Cents(300)), deal("2 um € 3,00", 199))
        assertNull(deal("-24 % bis 23.12.", 249))
        assertNull(deal("Aktion", 249))
        assertNull(deal("Coca-Cola 0,5+1", 249)) // not a deal: no lone digits around the plus

        // the deal decides the comparison: Spar's 2 for € 3,00 beats Billa's € 1,65 single price
        val billa = offer(Chain.BILLA, "Coca Cola Zero", "Coca Cola", 500.0, 165)
        val spar = offer(Chain.SPAR, "Coca-Cola Zero", "Coca-Cola", 500.0, 199).copy(promoText = "2 um € 3,00")
        fun sure(o: Offer) = SameProductMatch(o, sameGtin = false, sameSize = true, certain = true)
        val compared = ProductComparison.sorted(billa, listOf(ChainPrice(Chain.BILLA, sure(billa), null), ChainPrice(Chain.SPAR, sure(spar), null)))
        assertEquals(Chain.SPAR, compared.cheapest?.chain)
        assertEquals(Cents(150), spar.bestItemPrice)

        // in the basket the quantity decides: one bottle is cheaper at Billa, two are at Spar
        val one = BasketComparison.of(listOf(billa.product to compared), listOf(Chain.BILLA, Chain.SPAR))
        assertEquals(Chain.BILLA, one.cheapestComplete?.chain)
        assertEquals(Chain.SPAR, one.cheapestCompleteWithDeals?.chain)
        assertEquals("BILLA: ${Cents(165).format()} für das Produkt", one.verdict().headline)
        assertEquals(
            listOf("Noch günstiger mit mehr Stück: SPAR, umgerechnet ${Cents(150).format()} für deine Menge (Coca-Cola Zero 2 Stk. je ${Cents(150).format()})"),
            one.verdict().notes,
        )
        val two = one.withCounts(mapOf("BILLA:Coca Cola Zero" to 2, billa.product.key.asString() to 2))
        assertEquals("SPAR: ${Cents(300).format()} für 2 Stück", two.verdict().headline)
        assertEquals(listOf("Mengenaktionen sind eingerechnet, ohne sie: ${Cents(398).format()}"), two.verdict().notes)
    }

    @Test fun dealTotalsForAnyQuantity() {
        fun totals(text: String, cents: Long) = (1..5).map { MultiBuy.parse(text, Cents(cents))!!.total(it, Cents(cents)).value }
        assertEquals(listOf(199L, 199, 398, 398, 597), totals("1+1 gratis", 199)) // only full pairs
        assertEquals(listOf(199L, 398, 398, 597, 796), totals("2+1", 199)) // 3 for exactly 2 × € 1,99, not 3 × the rounded € 1,33
        assertEquals(listOf(199L, 300, 499, 600, 799), totals("2 um € 3,00", 199))
        assertEquals(listOf(379L, 498, 747, 996, 1245), totals("ab 2 Stk je € 2,49", 379)) // every one from the second on
    }

    @Test fun quantitiesOfAnotherPackSize() {
        val bottle = offer(Chain.BILLA, "Coca Cola Zero", "Coca Cola", 500.0, 165)
        val can = offer(Chain.HOFER, "Coca-Cola Zero", "Coca-Cola", 250.0, 89).copy(promoText = "ab 4 Stk je € 0,69")
        val match = SameProductMatch(can, sameGtin = false, sameSize = false, certain = true, referenceQuantity = bottle.product.quantity)
        assertEquals(Cents(178), match.costFor(1)) // 2 cans: the deal needs 4
        assertEquals(Cents(276), match.costFor(2)) // 4 cans
        assertEquals(Cents(356), match.regularCostFor(2))
        assertEquals(Cents(138), match.dealCostFor(1))
        val big = offer(Chain.SPAR, "Coca-Cola Zero", "Coca-Cola", 1500.0, 240)
        val half = SameProductMatch(big, sameGtin = false, sameSize = false, certain = true, referenceQuantity = bottle.product.quantity)
        assertEquals(listOf(80L, 160, 240, 320), (1..4).map { half.costFor(it).value }) // by amount, not by whole bottles
    }

    @Test fun verdictCountsPieces() {
        val milk = offer(Chain.BILLA, "Milch", "NÖM", 1000.0, 150)
        val butter = offer(Chain.BILLA, "Butter", "NÖM", 250.0, 250)
        val result = basket(
            milk to mapOf(Chain.BILLA to match(milk), Chain.SPAR to match(offer(Chain.SPAR, "Milch", "NÖM", 1000.0, 140))),
            butter to mapOf(Chain.BILLA to match(butter), Chain.SPAR to match(offer(Chain.SPAR, "Butter", "NÖM", 250.0, 290))),
        )
        assertEquals("BILLA: ${Cents(400).format()} für alle 2 Produkte", result.verdict().headline)
        val sixMilk = result.withCounts(mapOf(milk.product.key.asString() to 6))
        assertEquals("SPAR: ${Cents(6 * 140 + 290).format()} für alle 2 Produkte (7 Stück)", sixMilk.verdict().headline)
    }

    @Test fun dmSizeBeforeExtraWords() {
        assertEquals(Quantity(500.0, BaseUnit.MILLILITER), DmSource.leadingQuantity("500 ml EINWEG mit Pfand"))
        assertEquals(Quantity(1000.0, BaseUnit.MILLILITER), DmSource.leadingQuantity("1 l"))
        assertNull(DmSource.leadingQuantity("EINWEG"))
    }
}
