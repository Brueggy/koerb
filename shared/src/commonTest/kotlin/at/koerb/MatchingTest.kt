package at.koerb

import at.koerb.compare.PriceCompareService
import at.koerb.compare.SameProduct
import at.koerb.compare.SearchTerms
import at.koerb.data.KoerbRepository
import at.koerb.model.Bundesland
import at.koerb.model.Cents
import at.koerb.model.Chain
import at.koerb.model.Offer
import at.koerb.model.PriceScope
import at.koerb.model.Product
import at.koerb.model.ProductKey
import at.koerb.model.QuantityParser
import at.koerb.model.RegionContext
import at.koerb.sources.ChainSource
import at.koerb.sources.HoferSource
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The same products under each shop's own names, all collected with the app on the phone on 23.12.2026. */
class MatchingTest {
    private fun offer(chain: Chain, name: String, brand: String?, size: String?, cents: Long = 169, gtin: String? = null) = Offer(
        Product(ProductKey(chain, "$name $size"), name, brand, size?.let(QuantityParser::parse), gtin),
        PriceScope.National,
        Cents(cents),
    )

    private fun List<Offer>.of(name: String, size: String? = null) = first { it.product.name == name && (size == null || it.product.quantity == QuantityParser.parse(size)) }.product

    /** "name" for a sure match, "? name" for an unsure one, null for none. */
    private fun match(product: Product, offers: List<Offer>): String? =
        SameProduct.find(product, offers)?.let { (if (it.certain) "" else "? ") + it.offer.product.name }

    private fun monster(chain: Chain, vararg names: String, brand: String = "Monster") = names.map { offer(chain, it, brand, "500 ml") }

    private val billaMonster = monster(
        Chain.BILLA, "Monster Energy Ultra White", "Monster Energy Green Zero", "Monster Energy Ultra Paradise", "Monster Energy Ultra Fiesta Mango",
        "Monster Energy Mango Loco", "Monster Energy Green", "Monster Energy Landon Norris Zero", "Monster Energy Jucie Aussie Lemon", "Monster Top Speed",
    )
    private val sparMonster = monster(Chain.SPAR, "Monster Energy Drink Juiced Mango Loco", "Monster Energy Drink") + monster(
        Chain.SPAR, "Monster Energy Ultra Fantasy Ruby Red zero sugar", "Monster Energy Top Speed zero sugar", "Monster Energy Ultra Violet zero sugar",
        "Monster Energy Aussie Lemonade", "Monster Energy Ultra Paradise zero sugar", "Monster Energy Rossi VR46 zero sugar",
        "Monster Energy Ultra White Energy Drink zero sugar", "Monster Energy Lando Norris zero sugar",
        brand = "Monster Energy",
    )
    private val mpreisMonster = monster(
        Chain.MPREIS, "Monster Energy Ultra 0,5 Liter", "Monster Energy 0,5 Liter", "Monster Energy Zero Sugar 0,5 Liter", "Monster Energy Top Speed 0,5 Liter",
        "Monster Mango Loco 0,5 Liter", "Monster Ruby Red 0,5 Liter", "Monster Ultra Paradise 0,5 Liter", "Monster Valentino Rossi Zero 0,5 Liter",
    )

    @Test fun monsterInThreeShops() {
        fun row(name: String) = listOf(match(billaMonster.of(name), sparMonster), match(billaMonster.of(name), mpreisMonster))
        assertEquals(listOf("Monster Energy Ultra White Energy Drink zero sugar", "Monster Energy Ultra 0,5 Liter"), row("Monster Energy Ultra White"))
        assertEquals(listOf(null, "Monster Energy Zero Sugar 0,5 Liter"), row("Monster Energy Green Zero")) // SPAR's can without a kind is the white one
        assertEquals(listOf("Monster Energy Drink", "Monster Energy 0,5 Liter"), row("Monster Energy Green"))
        assertEquals(listOf("Monster Energy Ultra Paradise zero sugar", "Monster Ultra Paradise 0,5 Liter"), row("Monster Energy Ultra Paradise"))
        assertEquals(listOf("Monster Energy Drink Juiced Mango Loco", "Monster Mango Loco 0,5 Liter"), row("Monster Energy Mango Loco"))
        assertEquals(listOf(null, null), row("Monster Energy Ultra Fiesta Mango")) // neither Mango Loco nor another Ultra
        assertEquals(listOf("Monster Energy Lando Norris zero sugar", null), row("Monster Energy Landon Norris Zero"))
        assertEquals(listOf("Monster Energy Aussie Lemonade", null), row("Monster Energy Jucie Aussie Lemon"))
        assertEquals(listOf("? Monster Energy Top Speed zero sugar", "Monster Energy Top Speed 0,5 Liter"), row("Monster Top Speed"))
        assertEquals("? Monster Ruby Red 0,5 Liter", match(sparMonster.of("Monster Energy Ultra Fantasy Ruby Red zero sugar"), mpreisMonster))
        assertEquals("? Monster Valentino Rossi Zero 0,5 Liter", match(sparMonster.of("Monster Energy Rossi VR46 zero sugar"), mpreisMonster))
        assertNull(match(sparMonster.of("Monster Energy Ultra Violet zero sugar"), mpreisMonster)) // the plain Ultra is the white one
    }

    @Test fun searchingForTheWhiteCan() {
        fun names(query: String) = SearchTerms(query).split(mpreisMonster).exact.map { it.product.name }
        assertEquals(listOf("Monster Energy Ultra 0,5 Liter"), names("monster ultra white"))
        assertEquals(listOf("Monster Energy Ultra 0,5 Liter"), names("Monster Energy Ultra White"))
        assertEquals(listOf("Monster Ultra Paradise 0,5 Liter"), names("monster ultra paradise"))
    }

    private val hofer = listOf(
        offer(Chain.HOFER, "COCA-COLA Limonaden, Coca-Cola", "COCA-COLA", "500 ml"), offer(Chain.HOFER, "COCA-COLA Limonaden, Coca-Cola Zero", "COCA-COLA", "500 ml"),
        offer(Chain.HOFER, "COCA-COLA Limonaden, Light", "COCA-COLA", "2 l"), offer(Chain.HOFER, "COCA-COLA Limonaden, Zero", "COCA-COLA", "2 l"),
        offer(Chain.HOFER, "COCA-COLA Limonaden, Fanta Orange", "COCA-COLA", "2 l"), offer(Chain.HOFER, "COCA-COLA Limonaden, Sprite", "COCA-COLA", "2 l"),
        offer(Chain.HOFER, "COCA-COLA Coke Regular", "COCA-COLA", "2 l"), offer(Chain.HOFER, "RED BULL Energy Drink, Regular", "RED BULL", "2 l", 792),
        offer(Chain.HOFER, "RED BULL Energy Drink, Sugarfree", "RED BULL", "2 l", 792), offer(Chain.HOFER, "BBURAGO Red Bull Formel 1 Spielwagen", "BBURAGO", null, 499),
        offer(Chain.HOFER, "MANNER Original Neapolitaner Geschenkpackung", "MANNER", "600 g"), offer(Chain.HOFER, "MANNER Kochschokolade", "MANNER", "200 g"),
        offer(Chain.HOFER, "PHILADELPHIA Natur 20%", "PHILADELPHIA", "265 g"),
    )

    @Test fun hoferNames() {
        fun at(name: String, brand: String, size: String) = match(offer(Chain.BILLA, name, brand, size).product, hofer)
        assertEquals("COCA-COLA Limonaden, Coca-Cola", at("Coca Cola", "Coca Cola", "500 ml"))
        assertEquals("COCA-COLA Limonaden, Coca-Cola Zero", at("Coca Cola Zero", "Coca Cola", "500 ml"))
        assertEquals("COCA-COLA Coke Regular", at("Coca Cola Original", "Coca Cola", "2 l"))
        assertEquals("COCA-COLA Limonaden, Zero", at("Coca Cola Zero Zucker 2l PET-Flasche", "Coca Cola", "2 l"))
        assertEquals("COCA-COLA Limonaden, Light", at("Coca Cola Light", "Coca Cola", "2 l"))
        assertNull(at("Coca Cola Zero Zero", "Coca Cola", "2 l")) // without caffeine
        assertNull(at("Coca Cola Vanilla", "Coca Cola", "500 ml"))
        assertEquals("? COCA-COLA Limonaden, Fanta Orange", at("Fanta Orange", "Fanta", "2 l")) // another brand name, so unsure
        assertEquals("RED BULL Energy Drink, Regular", at("Red Bull Energy Drink 8-Pack", "Red Bull", "2 l"))
        assertEquals("RED BULL Energy Drink, Sugarfree", at("Red Bull Energy Drink Sugar Free 8x0,25l", "Red Bull", "2 l"))
        assertNull(at("Red Bull Energy Drink, Zero", "Red Bull", "2 l")) // sold next to Sugarfree
        assertEquals("MANNER Original Neapolitaner Geschenkpackung", at("Manner Neapolitaner Geschenkspackung", "Manner Neapolitaner", "600 g"))
        assertEquals("PHILADELPHIA Natur 20%", at("Philadelphia Doppelrahmstufe Natur Family Pack", "Philadelphia", "265 g"))
        assertNull(at("Philadelphia Balance Natur", "Philadelphia", "265 g"))
    }

    @Test fun offersForSeveralKinds() {
        val lidl = listOf(offer(Chain.LIDL, "COCA-COLA® Coca-Cola, Fanta oder Sprite", "COCA-COLA®", "2 l", 289))
        val penny = listOf(offer(Chain.PENNY, "Coca-Cola Original, Zero od. Fanta", null, "2 l", 144), offer(Chain.PENNY, "Coca-Cola Original*, Zero* od. Fanta*", null, "1 l", 199))
        fun cola(name: String, size: String = "2 l") = offer(Chain.SPAR, name, "Coca Cola", size).product
        assertEquals("? COCA-COLA® Coca-Cola, Fanta oder Sprite", match(cola("Coca Cola Original"), lidl))
        assertNull(match(cola("Coca Cola Zero Zucker"), lidl))
        assertNull(match(cola("Coca Cola Light"), lidl))
        assertEquals("? Coca-Cola Original, Zero od. Fanta", match(cola("Coca Cola Zero Zucker"), penny))
        assertEquals("? Coca-Cola Original*, Zero* od. Fanta*", match(cola("Coca Cola Original", "1 l"), penny))
        assertNull(match(cola("Coca Cola Cherry"), penny))
    }

    @Test fun redBullEditions() {
        val mpreis = listOf("White Edition", "Green Edition", "Summer Edition White Peach", "Winter Pistachio & Berries", "Energy Drink", "Energy Zero")
            .map { offer(Chain.MPREIS, "Red Bull $it", "Red Bull", "250 ml") }
        val spar = listOf("Energy Drink Kokos Blaubeere", "Winter Edition Pistachio & Berries", "Winter Edition sugarfree Pistachio & Berries")
            .map { offer(Chain.SPAR, "Red Bull $it", "Red Bull", "250 ml") } + offer(Chain.SPAR, "Red Bull Red Bull Glas", "Red Bull", null, 999)
        val lidl = listOf(offer(Chain.LIDL, "RED BULL Edition", "RED BULL", "250 ml", 159), offer(Chain.LIDL, "RED BULL Winter Edition", "RED BULL", "250 ml", 159))
        fun can(name: String) = offer(Chain.BILLA, "Red Bull $name", "Red Bull", "250 ml").product
        assertEquals("? Red Bull White Edition", match(can("Energy Drink White Edition Kokos-Blaubeere"), mpreis))
        assertEquals("? Red Bull Energy Drink Kokos Blaubeere", match(can("Energy Drink White Edition Kokos-Blaubeere"), spar))
        assertEquals("Red Bull Winter Edition Pistachio & Berries", match(can("Pistachio & Berries"), spar))
        assertEquals("Red Bull Winter Edition sugarfree Pistachio & Berries", match(can("Pistachio & Berries sugarfree"), spar))
        assertEquals("Red Bull Summer Edition White Peach", match(can("Energy Drink White Peach"), mpreis))
        assertEquals("? RED BULL Edition", match(can("Energy Drink Green Edition Kaktusfrucht"), lidl))
        assertEquals("? RED BULL Winter Edition", match(can("Winter Edition Pistachio & Berries"), lidl))
        assertNull(match(can("Energy Drink"), lidl))
        assertEquals("? Red Bull Red Bull Glas", match(can("Energy Drink"), spar)) // no size: at best a guess (it is a drinking glass)
    }

    @Test fun pastaWithNumbers() {
        val spar = listOf("Bavette N°13", "Fusilli N°98", "Spaghetti N°5", "Spaghettoni N°7").map { offer(Chain.SPAR, "Barilla Classic $it", "Barilla Classic", "500 g") } +
            offer(Chain.SPAR, "Barilla Integrale Penne Rigate Vollkorn", "Barilla Integrale", "500 g")
        val mpreis = listOf("Fusilli Nr. 98", "Rigatoni #89", "Spaghetti Nr. 5", "Spaghettini Nr. 3", "Penne Rigate Nr. 73").map { offer(Chain.MPREIS, "Barilla $it", "Barilla", "500 g") }
        fun pasta(name: String) = offer(Chain.BILLA, "Barilla $name", "Barilla", "500 g").product
        assertEquals("Barilla Classic Fusilli N°98", match(pasta("Fusilli"), spar))
        assertEquals("Barilla Fusilli Nr. 98", match(spar.of("Barilla Classic Fusilli N°98"), mpreis))
        assertEquals("Barilla Spaghetti Nr. 5", match(pasta("Spaghetti N.5"), mpreis))
        assertEquals("Barilla Spaghettini Nr. 3", match(pasta("Spaghettini N.3"), mpreis))
        assertNull(match(pasta("Spaghettoni"), mpreis)) // neither Spaghetti nor Spaghettini
        assertEquals("Barilla Penne Rigate Nr. 73", match(pasta("Penne Rigate"), mpreis)) // not Rigatoni
        assertNull(match(pasta("Penne Rigate"), spar)) // only wholegrain there
        assertNull(match(pasta("Vollkorn Fusilli"), spar))
        assertNull(match(pasta("Spaghetti Glutenfrei"), spar))
    }

    @Test fun otherSpellings() {
        fun same(a: String, b: String, brand: String) = SameProduct.differences(offer(Chain.BILLA, a, brand, "1 kg").product, offer(Chain.SPAR, b, brand, "1 kg").product)
        assertEquals(0, same("Philadelphia Meerrettich", "Philadelphia Frischkäse Merrettich", "Philadelphia"))
        assertEquals(0, same("Philadelphia Pflanzlich", "Philadelphia vegan", "Philadelphia"))
        assertEquals(0, same("Philadelphia Kräuter", "Philadelphia KRAEUTER", "Philadelphia"))
        assertEquals(0, same("Manner Zitronenschnitten", "Manner Zitronen-Schnitten 4er-Packung", "Manner"))
        assertEquals(0, same("Manner Zitronen-Schnitten 4er-Packung", "Manner Zitronenschnitten", "Manner"))
        assertEquals(0, same("Barilla Sugo mit Basilikum", "Barilla Basilico Sauce", "Barilla"))
        assertEquals(1, same("Manner Schnitten", "Manner Neapolitaner Schnitten", "Manner"))
        assertNull(same("Schärdinger Milch 3,5%", "Schärdinger Milch 0,5%", "Schärdinger"))
        assertEquals(0, same("Schärdinger Milch 3,5%", "Schärdinger Milch 3,6 % Fett".removeSuffix(" Fett"), "Schärdinger"))
    }

    /** Lidl calls it "BARILLA Sugo", with the barcode that MPREIS has for "Barilla Arrabbiata Sauce". */
    @Test fun aBarcodeLeadsToAVagueName() {
        val billa = offer(Chain.BILLA, "Barilla Arrabbiata", "Barilla", "400 g").product
        val mpreis = listOf(offer(Chain.MPREIS, "Barilla Arrabbiata Sauce", "Barilla", "400 g", gtin = "8076809513388"))
        val lidl = listOf(offer(Chain.LIDL, "BARILLA Sugo", "BARILLA", "400 g", gtin = "8076809513678"), offer(Chain.LIDL, "BARILLA Sugo", "BARILLA", "400 g", 249, "08076809513388"))
        val spar = offer(Chain.SPAR, "Barilla Arrabbiata Sugo", "Barilla", "400 g").product
        val found = SameProduct.findAll(spar, mapOf(Chain.MPREIS to mpreis, Chain.LIDL to lidl))
        assertTrue(assertNotNull(found[Chain.MPREIS]).certain)
        assertEquals(lidl[1], assertNotNull(found[Chain.LIDL]).offer)
        assertTrue(found.getValue(Chain.LIDL)!!.sameGtin)
        // an unsure match passes no barcode on
        val unsure = SameProduct.findAll(billa, mapOf(Chain.MPREIS to mpreis, Chain.LIDL to lidl))
        assertFalse(unsure[Chain.MPREIS]!!.certain)
        assertFalse(unsure[Chain.LIDL]?.sameGtin == true)
    }

    /** SPAR finds nothing for all the words of another shop's name, so it is asked once more for the brand. */
    @Test fun aShopWithoutAHitIsAskedForTheBrand() = runTest {
        class Shop(override val chain: Chain, val answers: Map<String, List<Offer>>, val failing: Set<String> = emptySet()) : ChainSource {
            val asked = mutableListOf<String>()
            override suspend fun search(query: String, region: RegionContext, limit: Int): List<Offer> {
                asked += query
                if (query in failing) error("down")
                return answers[query].orEmpty()
            }
        }
        val spar = Shop(Chain.SPAR, mapOf("Monster" to sparMonster))
        val billa = Shop(Chain.BILLA, mapOf("Monster Mango Loco" to billaMonster))
        val hofer = Shop(Chain.HOFER, emptyMap(), failing = setOf("Monster"))
        val lidl = Shop(Chain.LIDL, emptyMap(), failing = setOf("Monster Mango Loco"))
        val dm = Shop(Chain.DM, mapOf("Monster Mango Loco" to listOf(offer(Chain.DM, "Vito & Joe Kinderkoffer Monster grau-blau", "Vito & Joe", null, 1295))))
        val mpreis = Shop(Chain.MPREIS, emptyMap())
        val shops = listOf(spar, billa, hofer, lidl, dm, mpreis)
        val repository = KoerbRepository(FakeDao()).apply { setBundesland(Bundesland.TIROL) }
        val service = PriceCompareService(SearchService(shops.associateBy { it.chain }, repository))
        val result = service.compare(mpreisMonster.first { it.product.name == "Monster Mango Loco 0,5 Liter" })
        fun at(chain: Chain) = result.chains.first { it.chain == chain }

        assertEquals("Monster Energy Drink Juiced Mango Loco", at(Chain.SPAR).match?.offer?.product?.name)
        assertEquals(listOf("Monster Mango Loco", "Monster"), spar.asked)
        assertEquals(listOf("Monster Mango Loco"), billa.asked) // found at once
        assertEquals(listOf("Monster Mango Loco"), dm.asked) // it answered, just without the product
        assertNull(at(Chain.DM).match)
        assertNull(at(Chain.HOFER).match)
        assertNull(at(Chain.HOFER).error) // its first answer counts: no such product
        assertEquals(listOf("Monster Mango Loco"), lidl.asked) // a shop that refused isn't asked again
        assertNotNull(at(Chain.LIDL).error)
        assertTrue(mpreis.asked.isEmpty())
    }

    /** MPREIS answered "Monster Ultra Fantasy Ruby Red zero" with two other cans, although it has "Monster Ruby Red". */
    @Test fun otherProductsOfTheBrandAreAHint() {
        val ruby = sparMonster.of("Monster Energy Ultra Fantasy Ruby Red zero sugar")
        assertTrue(SameProduct.worthAskingAgain(ruby, mpreisMonster.filter { "Ultra" in it.product.name }))
        assertTrue(SameProduct.worthAskingAgain(ruby, emptyList()))
        assertFalse(SameProduct.worthAskingAgain(ruby, mpreisMonster)) // found
        assertFalse(SameProduct.worthAskingAgain(ruby, hofer)) // only other brands
    }

    @Test fun aSharedOfferMeansThePlainKindFirst() {
        val lidl = offer(Chain.LIDL, "COCA-COLA® Coca-Cola, Fanta oder Sprite", "COCA-COLA®", "2 l", 289).product
        assertEquals("? COCA-COLA Coke Regular", match(lidl, hofer.filter { "Sprite" !in it.product.name }))
    }

    @Test fun whatIsAskedInTheOtherShops() {
        assertEquals("Monster Ultra White", SameProduct.searchQuery(billaMonster.of("Monster Energy Ultra White")))
        assertEquals("Barilla Fusilli", SameProduct.searchQuery(offer(Chain.SPAR, "Barilla Classic Fusilli N°98", "Barilla Classic", "500 g").product))
        assertEquals("Coca-Cola Zero", SameProduct.searchQuery(offer(Chain.PENNY, "Coca-Cola Original*, Zero*", null, "1 l").product))
        assertEquals("Monster", SameProduct.brandQuery(billaMonster.of("Monster Energy Ultra White"), Chain.MPREIS))
        assertEquals("monster energy", SameProduct.brandQuery(billaMonster.of("Monster Energy Ultra White"), Chain.SPAR))
        assertEquals("Barilla", SameProduct.brandQuery(offer(Chain.SPAR, "Barilla Classic Fusilli N°98", "Barilla Classic", "500 g").product, Chain.MPREIS))
        assertNull(SameProduct.brandQuery(offer(Chain.BILLA, "Red Bull", "Red Bull", "250 ml").product, Chain.SPAR)) // that was the first question already
        assertNull(SameProduct.brandQuery(offer(Chain.BILLA, "Clever Vollmilch", "Clever", "1 l").product, Chain.SPAR)) // only BILLA has it
        assertNull(SameProduct.brandQuery(offer(Chain.SPAR, "SPAR Natur*pur Milch", "SPAR Natur*pur", "1 l").product, Chain.BILLA))
        assertNull(SameProduct.brandQuery(offer(Chain.SPAR, "Coca-Cola zero  0,33l Dose", "Coca-Cola zero  0,33l Dose", "330 ml").product, Chain.BILLA))
        assertEquals(24, HoferSource.pageSize(20)) // HOFER only takes certain page sizes
    }
}
