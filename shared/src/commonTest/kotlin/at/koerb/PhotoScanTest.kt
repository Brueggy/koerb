package at.koerb

import at.koerb.data.KoerbRepository
import at.koerb.model.BaseUnit
import at.koerb.model.Cents
import at.koerb.model.Chain
import at.koerb.model.Offer
import at.koerb.model.PriceScope
import at.koerb.model.Product
import at.koerb.model.ProductKey
import at.koerb.model.Quantity
import at.koerb.model.RegionContext
import at.koerb.scan.OpenFoodFactsClient
import at.koerb.scan.PhotoQuery
import at.koerb.scan.ProductMatcher
import at.koerb.scan.ScanCompareService
import at.koerb.scan.TextLine
import at.koerb.sources.ChainSource
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Text as ML Kit reads it from the front of a Monster Energy Ultra can, with line heights in pixels. */
private val monsterCan = listOf(
    TextLine("MONSTER", 180f),
    TextLine("ENERGY", 90f),
    TextLine("ULTRA", 70f),
    TextLine("ZERO SUGAR", 40f),
    TextLine("500 ml ℮", 25f),
    TextLine("Zutaten: Kohlensäurehaltiges Wasser, Säuerungsmittel Citronensäure, Taurin (0,4%)", 10f),
    TextLine("Energie 7 kJ / 2 kcal pro 100 ml", 10f),
    TextLine("www.monsterenergy.com", 8f),
)

class PhotoQueryTest {
    @Test fun prominentWordsAndPackageSize() {
        val reference = assertNotNull(PhotoQuery.reference(monsterCan))
        // "ZERO SUGAR" is small print next to the logo; ingredients, nutrition and the web address are left out
        assertEquals("Monster Energy Ultra", reference.name)
        assertEquals(Quantity(500.0, BaseUnit.MILLILITER), reference.quantity)
        assertNull(reference.gtin)
        assertEquals("Monster Energy Ultra", reference.searchQuery())
        assertEquals("Monster Energy", PhotoQuery.shorterQuery(reference))
    }

    @Test fun atMostFourWordsAndNoDuplicates() {
        val lines = listOf(
            TextLine("Ja! Natürlich", 120f),
            TextLine("BIO-Vollmilch", 110f),
            TextLine("Vollmilch länger frisch", 80f),
            TextLine("3,5% Fett", 60f),
            TextLine("1 Liter", 60f),
        )
        val reference = assertNotNull(PhotoQuery.reference(lines))
        assertEquals("Ja Natürlich BIO-Vollmilch Vollmilch", reference.name)
        assertEquals(Quantity(1000.0, BaseUnit.MILLILITER), reference.quantity)
    }

    @Test fun oneBigWordFallsBackToEveryLine() {
        val lines = listOf(TextLine("VOLLMILCH", 80f), TextLine("Zutaten: Milch", 20f), TextLine("Hergestellt in Österreich", 12f), TextLine("Clever", 9f), TextLine("haltbar", 9f))
        assertEquals("Vollmilch Clever haltbar", PhotoQuery.reference(lines)?.name)
    }

    @Test fun nothingUsable() {
        assertNull(PhotoQuery.reference(emptyList()))
        assertNull(PhotoQuery.reference(listOf(TextLine("1,69 €", 50f), TextLine("4 006381 333931", 30f))))
    }

    @Test fun packageSizes() {
        assertEquals(Quantity(9000.0, BaseUnit.MILLILITER), PhotoQuery.quantityIn("6 x 1,5 l"))
        assertEquals(Quantity(500.0, BaseUnit.MILLILITER), PhotoQuery.quantityIn("0,5L"))
        assertEquals(Quantity(500.0, BaseUnit.MILLILITER), PhotoQuery.quantityIn("500mle"))
        assertEquals(Quantity(400.0, BaseUnit.GRAM), PhotoQuery.quantityIn("Inhalt: 400g"))
        assertEquals(Quantity(1000.0, BaseUnit.GRAM), PhotoQuery.quantityIn("1 kg"))
        assertNull(PhotoQuery.quantityIn("pro 100 g"))
        assertNull(PhotoQuery.quantityIn("1 lemon"))
        assertNull(PhotoQuery.quantityIn("Monster"))
    }

    @Test fun misreadLettersStillMatch() {
        assertTrue(ProductMatcher.similarWords("monster", "monstep"))
        assertTrue(ProductMatcher.similarWords("vollmilch", "volmilch"))
        assertFalse(ProductMatcher.similarWords("milch", "mehl"))
        assertFalse(ProductMatcher.similarWords("ultra", "extra"))
    }
}

class PhotoCompareTest {
    private fun offer(chain: Chain, id: String, name: String, brand: String) =
        Offer(Product(ProductKey(chain, id), name, brand, Quantity(500.0, BaseUnit.MILLILITER)), PriceScope.National, Cents(169))

    /** Answers from a fixed list per query and records what was asked. */
    private class FakeSource(override val chain: Chain, val answers: Map<String, List<Offer>>) : ChainSource {
        val queries = mutableListOf<String>()
        override suspend fun search(query: String, region: RegionContext, limit: Int): List<Offer> {
            queries += query
            return answers[query].orEmpty()
        }
    }

    @Test fun closeMatchesWithFewerWordsWhereTheFullSearchFindsNothing() = runTest {
        val billa = FakeSource(
            Chain.BILLA,
            mapOf("Monster Energy Ultra" to listOf(offer(Chain.BILLA, "00-769798", "Monster Energy Ultra White", "Monster"))),
        )
        val spar = FakeSource(
            Chain.SPAR,
            mapOf(
                "Monster Energy" to listOf(
                    offer(Chain.SPAR, "1", "Monster Energy Drink", "Monster"),
                    offer(Chain.SPAR, "2", "Monster Energy Ultra Violet zero sugar", "Monster Energy"),
                ),
            ),
        )
        val search = SearchService(mapOf(Chain.BILLA to billa, Chain.SPAR to spar), KoerbRepository(FakeDao()))
        val service = ScanCompareService(search, OpenFoodFactsClient(HttpClient(MockEngine { respondError(HttpStatusCode.NotFound) })))

        val comparison = assertNotNull(service.compareByPhoto(monsterCan))
        assertNull(comparison.gtin)
        assertEquals("Monster Energy Ultra", comparison.query)

        assertEquals(listOf("Monster Energy Ultra"), billa.queries)
        assertEquals("00-769798", comparison.chains.first { it.chain == Chain.BILLA }.best?.offer?.product?.key?.chainProductId)

        // Spar has no "Ultra" in the first search, so it was asked again with two words
        assertEquals(listOf("Monster Energy Ultra", "Monster Energy"), spar.queries)
        val sparResult = comparison.chains.first { it.chain == Chain.SPAR }
        assertEquals("Monster Energy Ultra Violet zero sugar", sparResult.best?.offer?.product?.name)
        assertEquals(listOf("Monster Energy Drink"), sparResult.alternatives.map { it.offer.product.name })

        // chains without an adapter still say so instead of being searched
        assertTrue(comparison.chains.filter { it.chain != Chain.BILLA && it.chain != Chain.SPAR }.all { it.error != null })
    }

    @Test fun photoWithoutTextGivesNothing() = runTest {
        val search = SearchService(emptyMap(), KoerbRepository(FakeDao()))
        val service = ScanCompareService(search, OpenFoodFactsClient(HttpClient(MockEngine { respondError(HttpStatusCode.NotFound) })))
        assertNull(service.compareByPhoto(listOf(TextLine("1,69 €", 40f))))
    }
}
