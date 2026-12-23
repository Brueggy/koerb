package at.koerb

import at.koerb.compare.ProductName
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
import at.koerb.sources.RefreshResult
import at.koerb.sources.SparSource
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun offer(chain: Chain, name: String, brand: String?, cents: Long, size: String? = "500 ml") =
    Offer(Product(ProductKey(chain, "$name $size"), name, brand, size?.let(QuantityParser::parse)), PriceScope.National, Cents(cents))

/**
 * SPAR sells the white can as "Monster Energy" + "Energy Drink zero sugar". Names and addresses as SPAR has them on
 * 23.12.2026; the frame is that of the captured answers in SourcesAndScanTest.
 */
class SparWhiteCanTest {
    private fun hit(id: String, name1: String, name2: String?, slug: String) =
        """{"id":"AT$id","masterValues":{"productId":"$id","name1":"$name1",${name2?.let { "\"name2\":\"$it\"," }.orEmpty()}"name3":"0,5 L","slug":"$slug-p$id",
           "geoInformation":[{"market":"8999","geoValues":{"calculatedPrice":1.69,"basePrice":1.69,"comparisonPrice_price":3.38}}]}}"""

    private val cans = listOf(
        hit("2020005429284", "Monster Energy", "Ultra Violet zero sugar", "monster-energy-drink-ultra-violet"),
        hit("2020005440838", "Monster Energy", "Energy Drink zero sugar", "monster-energy-drink-ultra-white"),
        hit("2020005439061", "Monster", "Energy Drink", "monster-energy-drink"),
    )
    private val asked = mutableListOf<String>()
    private val http = HttpClient(MockEngine { request ->
        val query = request.url.parameters["query"].orEmpty()
        asked += query
        val hits = when (query) {
            "monster energy", "Monster Energy" -> cans
            "monster ultra" -> cans.take(1)
            else -> emptyList()
        }
        respond("""{"hits":[${hits.joinToString(",")}],"totalHits":${hits.size}}""")
    })

    @Test fun theAddressNamesTheCan() {
        val names = SparSource.parseSearchResponse("""{"hits":[${cans.joinToString(",")}]}""").map { it.product.name }
        assertEquals(listOf("Monster Energy Ultra Violet zero sugar", "Monster Energy Ultra White Energy Drink zero sugar", "Monster Energy Drink"), names)
    }

    @Test fun onlyNamesWithoutAKindAreCompleted() {
        fun name(brand: String, title: String?, address: String) = ProductName.completed(brand, title, address)
        assertEquals("Rieder Joy Limonade Limonade", name("Rieder", "Limonade Limonade", "joy"))
        assertEquals("Zwettler Export Lager Dose 5l", name("Zwettler", "Dose 5l", "zwettler-export-lager"))
        // addresses that are out of date or only repeat the kind of product
        assertEquals("Mezzo Mix zero", name("Mezzo Mix", "zero", "mezzo-mix-orange"))
        assertEquals("Fanta crimson cherry", name("Fanta", "crimson cherry", "fanta-apple-sour-cherry"))
        assertEquals("Storck Toffifee 24 Stück", name("Storck Toffifee", "24 Stück", "storck-toffifee-24-stuecke"))
        assertEquals("SPAR Fischstäbchen", name("SPAR", "Fischstäbchen", "spar-qualitaetsmarke-fischstaebchen-15-stueck"))
        assertEquals("Red Bull zero    0,25l Dose", name("Red Bull zero    0,25l Dose", null, "red-bull-energy-drink-zero-calories"))
    }

    @Test fun searchingForItFindsIt() = runTest {
        val service = SearchService(mapOf(Chain.SPAR to SparSource(http)), KoerbRepository(FakeDao()))
        val spar = service.search("monster ultra white").first { it.chain == Chain.SPAR }
        assertEquals(listOf("Monster Energy Ultra White Energy Drink zero sugar"), spar.offers.map { it.product.name })
        assertEquals(Cents(169), spar.offers.single().price)
        assertTrue(spar.similar.isEmpty())
        assertEquals(listOf("monster ultra white", "monster energy"), asked)
    }

    @Test fun inTheBasketItIsFoundAgainByItsBrand() = runTest {
        val can = SparSource.parseSearchResponse("""{"hits":[${cans[1]}]}""").single().product
        val result = SparSource(http).refresh(listOf(can), RegionContext(Bundesland.WIEN))[can.key]
        assertEquals(Cents(169), assertIs<RefreshResult.Found>(result).offer.price)
        assertEquals(listOf("Monster Energy Ultra White Energy Drink zero sugar", "Monster Energy"), asked)
        assertEquals(listOf("SPAR Vollmilch"), SparSource(http).refreshQueries(can.copy(name = "SPAR Vollmilch", brand = "SPAR"))) // the brand would find anything
    }
}

/** "MONSTER Energy Drink" in Lidl's weekly offers usually means all kinds. */
class AnyKindOfferTest {
    private val white = offer(Chain.BILLA, "Monster Energy Ultra White", "Monster", 169)

    @Test fun anOfferForTheWholeBrandIsShownAsSimilar() {
        fun similar(chain: Chain, name: String, brand: String) = SearchTerms("monster ultra white").split(listOf(offer(chain, name, brand, 84))).similar.size
        assertEquals(1, similar(Chain.LIDL, "MONSTER Energy Drink", "MONSTER"))
        assertEquals(0, similar(Chain.LIDL, "RED BULL Energy Drink", "RED BULL"))
        assertEquals(0, similar(Chain.LIDL, "MONSTER Energy Mango Loco", "MONSTER"))
        assertEquals(0, similar(Chain.HOFER, "MONSTER Energy Drink", "MONSTER")) // lists its normal range, not offers for several kinds
    }

    @Test fun onlySeveralKindsInTheNameCountInTheComparison() {
        val sale = assertNotNull(SameProduct.find(white.product, listOf(offer(Chain.LIDL, "MONSTER Energy Drink versch. Sorten", "MONSTER", 84))))
        assertFalse(sale.certain)
        assertNull(SameProduct.find(white.product, listOf(offer(Chain.LIDL, "MONSTER Energy Drink", "MONSTER", 84)))) // the plain green one, for all Körb knows
    }
}
