package at.koerb

import at.koerb.compare.ChainPrice
import at.koerb.compare.ProductComparison
import at.koerb.compare.SameProduct
import at.koerb.compare.SearchTerms
import at.koerb.data.KoerbRepository
import at.koerb.model.BaseUnit
import at.koerb.model.Bundesland
import at.koerb.model.Cents
import at.koerb.model.Chain
import at.koerb.model.Offer
import at.koerb.model.PriceScope
import at.koerb.model.Product
import at.koerb.model.ProductKey
import at.koerb.model.Quantity
import at.koerb.model.QuantityParser
import at.koerb.model.RegionContext
import at.koerb.scan.OpenFoodFactsClient
import at.koerb.scan.ScanCompareService
import at.koerb.sources.ChainSource
import at.koerb.sources.ReweProducts
import at.koerb.sources.SparSource
import at.koerb.sources.lenientJson
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Search and comparison over all shops, with names and sizes as the shops write them (found in saved answers, 24.12.2026). */
class AllStoresTest {
    private fun offer(chain: Chain, name: String, brand: String?, size: String?, cents: Long = 199) =
        Offer(Product(ProductKey(chain, "$name $size"), name, brand, size?.let(QuantityParser::parse)), PriceScope.National, Cents(cents))

    private fun names(query: String, vararg offers: Offer) = SearchTerms(query).split(offers.toList()).exact.map { it.product.name }

    private fun same(a: Offer, b: Offer) = SameProduct.find(a.product, listOf(b))

    private fun spar(brand: String, title: String, size: String?, price: String, perBasis: String? = null) = assertNotNull(
        SparSource.parseHit(
            lenientJson.parseToJsonElement(
                """{"masterValues":{"productId":"1","name1":"$brand","name2":"$title",${size?.let { "\"name3\":\"$it\"," }.orEmpty()}"slug":"x-p1",
                "geoInformation":[{"market":"8999","geoValues":{"calculatedPrice":$price,"basePrice":$price${perBasis?.let { ",\"comparisonPrice_price\":$it" }.orEmpty()}}}]}}""",
            ),
        ),
    )

    @Test fun sparsDotInASize() {
        val six = spar("Gösser", "Naturgold alkoholfrei 6x0,5l", "3.000 ML", "5.94", "1.98")
        assertEquals(Quantity(3000.0, BaseUnit.MILLILITER), six.product.quantity)
        assertEquals(Cents(198), six.unitPrice?.price)
        assertEquals(Quantity(3000.0, BaseUnit.MILLILITER), spar("Paulaner", "Hefe-Weißbier naturtrüb", "3.000 ML", "8.94").product.quantity)
        assertEquals(Quantity(4.25, BaseUnit.GRAM), spar("Blistex", "Lippenpflegestick Classic 4,25g", "4.250 G", "2.99").product.quantity)
        assertEquals(Quantity(5.5, BaseUnit.MILLILITER), spar("Labello", "Pflegender Lip Gloss Rosé 5,1g / 5,5ml", "5.500 ML", "2.99").product.quantity)
        assertEquals(Quantity(1200.0, BaseUnit.GRAM), spar("Cesar", "Hundenahrung Klassik 8x150g", "1.200 KG", "9.99").product.quantity)
    }

    @Test fun aSizeInTheSearchOnlySorts() {
        val small = offer(Chain.SPAR, "Finis Feinstes Weizenmehl glatt", "Finis Feinstes", "500 g")
        val big = offer(Chain.SPAR, "Finis Feinstes Weizenmehl universal", "Finis Feinstes", "1 kg")
        assertEquals(listOf(big, small), SearchTerms("mehl 1 kg").split(listOf(small, big)).exact)
        assertEquals(listOf("mehl"), SearchTerms("mehl 1kg").required)
        assertEquals(listOf("cola"), SearchTerms("cola 500 ml").required)
        assertEquals(listOf("eier"), SearchTerms("eier 10 stück").required)
        assertEquals("Schärdinger Teebutter", names("butter 250g", offer(Chain.SPAR, "Butterspekulatius", null, "200 g"), offer(Chain.SPAR, "Schärdinger Teebutter", null, "250 g")).first())
        assertEquals("mehl", SearchTerms("mehl 1 kg").broader(Chain.SPAR))
        assertNull(SearchTerms("mehl").broader(Chain.SPAR))
        assertEquals(listOf("Rama 100 % pflanzlich"), names("rama 100", offer(Chain.SPAR, "Rama 100 % pflanzlich", null, null)))
    }

    @Test fun noStarForAnUnknownSizeFarBelowTheOthers() {
        val tray = offer(Chain.MPREIS, "Coca-Cola Zero Tray 6x 1,5 Liter", "Coca-Cola", "6x 1,5 Liter", 744)
        fun compared(vararg others: Offer) = ProductComparison.sorted(tray, (listOf(tray) + others).map { ChainPrice(it.product.key.chain, SameProduct.find(tray.product, listOf(it)), null) })
        val hofer = offer(Chain.HOFER, "Coca-Cola Zero", "Coca-Cola", null, 149)
        assertTrue(Chain.HOFER !in compared(hofer).winners)
        val withSpar = compared(hofer, offer(Chain.SPAR, "Coca-Cola Zero", "Coca-Cola", "6x 1,5 l", 699))
        assertEquals(setOf(Chain.SPAR), withSpar.winners)
        assertEquals(listOf(Chain.SPAR, Chain.MPREIS, Chain.HOFER), withSpar.chains.map { it.chain }) // still listed, last
        // another known size is converted as before
        assertEquals(setOf(Chain.BILLA), compared(offer(Chain.BILLA, "Coca Cola Zero", "Coca Cola", "1,5 l", 119)).winners)
        // a price that fits keeps its star: most unknown sizes are the same pack
        val spice = offer(Chain.BILLA, "Kotányi Kümmel Ganz", "Kotányi", "1 Stk", 349)
        val same = offer(Chain.SPAR, "Kotányi Kümmel ganz", "Kotányi", null, 299)
        assertEquals(setOf(Chain.SPAR), ProductComparison.sorted(spice, listOf(spice, same).map { ChainPrice(it.product.key.chain, SameProduct.find(spice.product, listOf(it)), null) }).winners)
    }

    @Test fun theThingItselfComesFirst() {
        fun hit(name: String, brand: String? = null) = offer(Chain.SPAR, name, brand, null)
        val powder = hit("Bio-Weinstein-Backpulver")
        val wine = hit("SPAR Weißwein Grüner Veltliner Niederösterreich", "SPAR")
        assertEquals(listOf(wine, powder), SearchTerms("wein").split(listOf(powder, wine)).exact) // nothing is hidden
        assertEquals("10 frische Eier aus Bodenhaltung", names("ei", hit("Eistee Pfirsich"), hit("10 frische Eier aus Bodenhaltung")).first())
        assertEquals("Bergbauern Vollmilch laktosefrei haltbar", names("milch", hit("Tirol Milch Teebutter", "Tirol Milch"), hit("Bergbauern Vollmilch laktosefrei haltbar")).first())
        assertEquals(listOf(powder), SearchTerms("wein").split(listOf(powder)).exact)
    }

    @Test fun spellingsOfTheSameWord() {
        assertEquals(1, names("joghurt", offer(Chain.SPAR, "S-BUDGET Naturjogurt 3,6% Fett", "S-BUDGET", "500 g")).size)
        assertEquals(1, names("jogurt", offer(Chain.BILLA, "nöm Fruchtjoghurt", "nöm", "180 g")).size)
        val fish = offer(Chain.SPAR, "Iglo MSC Zander Naturfilets", "Iglo", "250 g")
        val mm = offer(Chain.SPAR, "M&M’s Erdnuss", "M&M’s", "250 g")
        assertEquals(listOf("M&M’s Erdnuss"), names("m&ms", fish, mm))
        assertEquals(listOf("M&M’s Erdnuss"), names("m&m's", fish, mm))
    }

    @Test fun otherWordsForTheSame() {
        assertEquals(1, names("klopapier", offer(Chain.SPAR, "Cosy Toilettenpapier", "Cosy", null)).size)
        assertEquals(1, names("hafermilch", offer(Chain.SPAR, "S-BUDGET Haferdrink", "S-BUDGET", "1 l")).size)
        assertEquals(1, names("erdäpfel", offer(Chain.SPAR, "Kartoffeln festkochend", null, "2 kg")).size)
        assertEquals("toilettenpapier", SearchTerms("klopapier").broader(Chain.SPAR))
        assertEquals(0, names("toilettenpapier", offer(Chain.SPAR, "Backpapier", null, null)).size)
        assertEquals(0, names("haferdrink", offer(Chain.SPAR, "Hafer Vollmilch Schokolade", null, null)).size)
    }

    @Test fun sizeInSparsTitle() {
        assertEquals(Quantity(48.0, BaseUnit.GRAM), spar("Haas", "Backpulver 3x16g", null, "0.99").product.quantity)
        assertEquals(Quantity(20.0, BaseUnit.PIECE), spar("Willi Dungl", "Bio Kräutertee Halsfreund 20 Teebeutel", null, "3.99").product.quantity)
        assertEquals(Quantity(8.0, BaseUnit.PIECE), spar("SPAR", "Biomüllbeutel mit Zugband 15L 8 Stk.", null, "1.99").product.quantity)
        assertNull(spar("Mepal", "Vorratsdose 1000ml", null, "9.99").product.quantity)
        assertNull(spar("Toppits", "Gefrierbeutel 10 x 6 l", null, "2.99").product.quantity)
        assertEquals(Quantity(500.0, BaseUnit.GRAM), spar("Haas", "Backpulver 3x16g", "500 G", "0.99").product.quantity) // name3 counts more
    }

    @Test fun aScanGivesNoStarToAnotherKind() = runTest {
        fun shop(chain: Chain, vararg offers: Offer) = object : ChainSource {
            override val chain = chain
            override suspend fun search(query: String, region: RegionContext, limit: Int) = offers.toList()
        }
        val orange = offer(Chain.BILLA, "Schartner Bombe Orange", "Schartner Bombe", "330 ml", 79)
        val kirsche = offer(Chain.SPAR, "Schartner Bombe Kirsche", "Schartner Bombe", "330 ml", 99)
        val repository = KoerbRepository(FakeDao()).apply { setBundesland(Bundesland.TIROL) }
        val food = OpenFoodFactsClient(HttpClient(MockEngine { respond("""{"status":1,"product":{"product_name":"Schartner Bombe Kirsche","brands":"Schartner Bombe","quantity":"330 ml"}}""") }))
        val shops = listOf(shop(Chain.BILLA, orange), shop(Chain.SPAR, kirsche, orange))
        val scan = ScanCompareService(SearchService(shops.associateBy { it.chain }, repository), food).compare("9000331612345")
        assertEquals(emptySet(), scan.winners) // only SPAR has it, so there is nothing to compare
        assertEquals(kirsche, scan.chains.first { it.chain == Chain.SPAR }.best?.offer)
        val billa = scan.chains.first { it.chain == Chain.BILLA }
        assertTrue(orange in (listOfNotNull(billa.best) + billa.alternatives).map { it.offer }) // still shown
    }

    @Test fun crates() {
        assertEquals(Cents(298), spar("Gösser", "Märzen 20x0,5l", "500 ML", "29.80", "2.98").unitPrice?.price)
        assertEquals(Quantity(500.0, BaseUnit.MILLILITER), spar("Gösser", "Märzen 20x0,5l", "500 ML", "1.49", "2.98").product.quantity)
        assertEquals(Quantity(150.0, BaseUnit.GRAM), spar("Alma", "Sortiment ALMA Sortiment 55% FiT 10x150g", "150 G", "2.69", "17.93").product.quantity)
        val can = """{"sku":"78-554637","name":"Energydrink","amount":"0.25","volumeLabelShort":"ml","price":{"regular":{"value":59}}}"""
        val penny = ReweProducts.parseItem(lenientJson.parseToJsonElement(can), Chain.PENNY, PriceScope.National, "https://www.penny.at/produkte/")
        assertEquals(Quantity(250.0, BaseUnit.MILLILITER), penny?.product?.quantity)
    }

    @Test fun theKindOfThingMayBeLeftOut() {
        val pizza = same(offer(Chain.MPREIS, "Dr. Oetker Ristorante Salami", "Dr. Oetker", "320 g"), offer(Chain.SPAR, "Dr. Oetker Ristorante Pizza Salami", "Dr. Oetker", "320 g"))
        assertEquals(true to true, pizza?.certain to pizza?.sameSize)
        assertEquals(true, same(offer(Chain.BILLA, "Vöslauer Mild", "Vöslauer", "500 ml"), offer(Chain.SPAR, "Vöslauer Mineralwasser mild", "Vöslauer", "500 ml"))?.certain)
        assertFalse(same(offer(Chain.BILLA, "Whiskas mit Huhn +1", "Whiskas", "1,9 kg"), offer(Chain.SPAR, "Whiskas Katzentrockennahrung Huhn 7+", "Whiskas", "1,9 kg"))?.certain == true)
    }

    @Test fun twoKindsOfThingAreTwoProducts() {
        fun sure(a: String, b: String, brand: String) = same(offer(Chain.BILLA, "$brand $a", brand, "400 g"), offer(Chain.SPAR, "$brand $b", brand, "400 g"))?.certain == true
        assertFalse(sure("Fruchtsirup Himbeere", "Fruchtaufstrich Himbeere", "Darbo"))
        assertFalse(sure("Katzennahrung Huhn", "Katzensnack Huhn", "Whiskas"))
    }

    @Test fun shortWordsAndPlurals() {
        fun hit(query: String, name: String) = names(query, offer(Chain.SPAR, name, null, null)).isNotEmpty()
        listOf("öl" to "S-BUDGET Kürbiskernöl", "tee" to "SPAR Kräutertee", "nudel" to "Recheis Fadennudeln", "nuss" to "SPAR Walnüsse in der Schale", "gurke" to "Efko Senfgurken")
            .forEach { (query, name) -> assertTrue(hit(query, name), "$query: $name") }
        listOf("öl" to "Tirol Milch Butter", "öl" to "Aperol", "lachs" to "Villacher Märzen", "eis" to "Basmatireis", "cola" to "Chocolate Sticks")
            .forEach { (query, name) -> assertFalse(hit(query, name), "$query: $name") }
    }

    @Test fun iceCreamIsNoPraline() {
        fun sure(a: Offer, b: Offer) = SameProduct.find(a.product, listOf(b))?.certain
        assertFalse(sure(offer(Chain.PENNY, "Ferrero Raffaello", "Ferrero", "150 g"), offer(Chain.BILLA, "Ferrero Raffaello", "Ferrero", "270 ml")) == true)
        assertFalse(sure(offer(Chain.MPREIS, "Ferrero Raffaello", "Ferrero", "230 g"), offer(Chain.BILLA, "Ferrero Raffaello", "Ferrero", "270 ml")) == true)
        assertEquals(true, sure(offer(Chain.BILLA, "Maresi", "Maresi", "250 g"), offer(Chain.SPAR, "Maresi Maresi", "Maresi", "236 ml")))
        assertEquals(true, sure(offer(Chain.PENNY, "Ferrero Raffaello", "Ferrero", "150 g"), offer(Chain.BILLA, "Ferrero Raffaello", "Ferrero", "230 g")))
    }
}
