package at.koerb

import at.koerb.model.BaseUnit
import at.koerb.model.Bundesland
import at.koerb.model.Cents
import at.koerb.model.Chain
import at.koerb.model.PriceScope
import at.koerb.model.ProductKey
import at.koerb.model.Quantity
import at.koerb.model.QuantityParser
import at.koerb.model.RegionContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MoneyTest {
    @Test fun formatsAustrianStyle() {
        assertEquals("€ 1,99", Cents(199).format())
        assertEquals("€ 0,05", Cents(5).format())
        assertEquals("€ 1.234,50", Cents(123450).format())
        assertEquals("-€ 0,20", Cents(-20).format())
    }

    @Test fun parsesEuroStrings() {
        assertEquals(Cents(199), Cents.parseEuros("1,99"))
        assertEquals(Cents(199), Cents.parseEuros("€ 1,99"))
        assertEquals(Cents(398), Cents.parseEuros("€3.98"))
        assertEquals(Cents(123456), Cents.parseEuros("1.234,56"))
        assertNull(Cents.parseEuros("gratis"))
    }
}

class QuantityTest {
    private fun q(text: String) = QuantityParser.parse(text)

    @Test fun parsesCommonSizes() {
        assertEquals(Quantity(1000.0, BaseUnit.MILLILITER), q("Vollmilch 3,5% 1 l"))
        assertEquals(Quantity(500.0, BaseUnit.GRAM), q("500 g"))
        assertEquals(Quantity(1500.0, BaseUnit.GRAM), q("1,5kg"))
        assertEquals(Quantity(750.0, BaseUnit.MILLILITER), q("0.75l"))
        assertEquals(Quantity(250.0, BaseUnit.GRAM), q("Extrawurst 25 dag"))
        assertEquals(Quantity(10.0, BaseUnit.PIECE), q("Eier 10 Stück"))
        assertEquals(Quantity(10.0, BaseUnit.PIECE), q("10 Stk."))
    }

    @Test fun parsesMultipacksAndPerUnit() {
        assertEquals(Quantity(3000.0, BaseUnit.MILLILITER), q("Mineralwasser 6 x 0,5 l"))
        assertEquals(Quantity(1000.0, BaseUnit.GRAM), q("Äpfel per kg"))
    }

    @Test fun returnsNullWithoutSize() {
        assertNull(q("Semmel"))
        assertNull(q("Milch 3,5%"))
    }

    @Test fun computesUnitPrice() {
        val unitPrice = Quantity(500.0, BaseUnit.GRAM).unitPrice(Cents(199))!!
        assertEquals(Cents(398), unitPrice.price)
        assertEquals("€ 3,98/kg", unitPrice.format())
    }

    @Test fun labels() {
        assertEquals("1 l", Quantity(1000.0, BaseUnit.MILLILITER).label())
        assertEquals("1,5 kg", Quantity(1500.0, BaseUnit.GRAM).label())
        assertEquals("500 g", Quantity(500.0, BaseUnit.GRAM).label())
    }
}

class RegionTest {
    @Test fun mpreisOnlyInTheWest() {
        assertTrue(Chain.MPREIS.isPresentIn(Bundesland.TIROL))
        assertFalse(Chain.MPREIS.isPresentIn(Bundesland.WIEN))
        assertFalse(Chain.SUTTERLUETY in RegionContext(Bundesland.WIEN).visibleChains())
        assertTrue(Chain.SUTTERLUETY in RegionContext(Bundesland.VORARLBERG).visibleChains())
    }

    @Test fun billaUsesStoreScopeOnlyWhenAStoreIsSet() {
        assertEquals(PriceScope.National, RegionContext(Bundesland.WIEN).scopeFor(Chain.BILLA))
        assertEquals(PriceScope.Store("00-10"), RegionContext(Bundesland.WIEN, mapOf(Chain.BILLA to "00-10")).scopeFor(Chain.BILLA))
        // SPAR prices nationally even if a store id is (wrongly) stored
        assertEquals(PriceScope.National, RegionContext(Bundesland.WIEN, mapOf(Chain.SPAR to "x")).scopeFor(Chain.SPAR))
    }

    @Test fun keysRoundTrip() {
        val key = ProductKey(Chain.BILLA, "00-123:4")
        assertEquals(key, ProductKey.parse(key.asString()))
        assertEquals(PriceScope.Store("00-10"), PriceScope.parse(PriceScope.Store("00-10").asString()))
        assertEquals(PriceScope.National, PriceScope.parse("national"))
    }
}
