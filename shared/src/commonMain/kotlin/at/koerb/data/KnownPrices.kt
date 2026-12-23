package at.koerb.data

import at.koerb.model.Cents
import at.koerb.model.Chain
import at.koerb.model.Offer
import at.koerb.model.PriceScope
import at.koerb.model.Product
import at.koerb.model.ProductKey
import at.koerb.model.QuantityParser
import kotlinx.datetime.LocalDate

/**
 * Normal prices that Lidl and PENNY named in offers before Körb started to collect them, so that a new installation
 * doesn't begin with nothing. A price that Körb reads itself replaces the one here, and like all others these are forgotten
 * [KoerbRepository.FORGET_NORMAL_PRICES] after their date.
 *
 * Only what the shop itself has named goes in here, with the date of the source. Nothing estimated and no other shop's price.
 */
object KnownPrices {
    /** Lidl's page for the offer "Monster Energy Drink": € 0,84 instead of € 1,69. Flyer sites list Lidl's Monster offers with "versch. Sorten". */
    private val october = LocalDate(2026, 10, 6)

    /** Lidl's offers as saved by a public project that day. Without fresh fruit and vegetables and regional products. */
    private val november = LocalDate(2026, 11, 10)

    /**
     * PENNY's offer for Monster Energy until 02.12.2026, € 0,85 instead of the normal € 1,69, as the deals site Sparhamster
     * quoted it that day (sparhamster.at/monster-energy-dose-penny).
     */
    private val pennyOffer = LocalDate(2026, 11, 24)

    val all: List<Offer> = listOf(
        named("monster-energy-500", "Monster Energy Drink versch. Sorten", "Monster", "500 ml", null, 169, pennyOffer, Chain.PENNY),
        named("10056356", "MONSTER Energy Drink versch. Sorten", "MONSTER", "500 ml", null, 169, october),
        named("11000588", "Dulano Selection Schwarzwälder Schinken", "Dulano Selection", "200 g", "20083847", 299, november),
        named("11000838", "CHEF SELECT Fleischlaibchen versch. Sorten", "CHEF SELECT", null, "20013066", 399, november),
        named("11001026", "Ciabatta", null, "300 g", "20351403", 94, november),
        named("11001427", "Milbona Mozzarella light", "Milbona", "125 g", "20799656", 75, november),
        named("11002017", "MILBONA Joghurt nach griechischer Art versch. Sorten", "MILBONA", "1 kg", "20917920", 323, november),
        named("11006907", "POWERADE Powerade versch. Sorten", "POWERADE", "500 ml", "42117469", 189, november),
        named("11007013", "LISTERINE Mundspülung", "LISTERINE", "500 ml", "3574661730936", 425, november),
        named("11008516", "CHRISTKINDL Glühwein rot", "CHRISTKINDL", "1 l", "4304493261709", 239, november),
        named("11039014", "MILBONA Kaffeegetränk versch. Sorten", "MILBONA", "250 ml", "20036911", 99, november),
        named("11209876", "PEPSI Cola, Zero, Lemon oder Mirinda", "PEPSI", "500 ml", "4060800123459", 149, november),
        named("11210422", "AXE Duschgel versch. Sorten", "AXE", "400 ml", "54024892", 365, november),
        named("11255085", "RAMA Margarine versch. Sorten", "RAMA", "400 g", "8719200058194", 289, november),
        named("11265710", "WIESENTALER Hausgeselchtes oder Schwarzwälder", "WIESENTALER", "150 g", "20396770", 199, november),
        named("11316798", "JOHNNIE WALKER Red Label 40% Vol.", "JOHNNIE WALKER", "700 ml", "5000267014203", 1999, november),
        named("11339593", "Wiesentaler Landjäger", "Wiesentaler", "200 g", "40875613", 299, november),
        named("11352425", "CHRISTKINDL Glühwein weiß", "CHRISTKINDL", "1 l", "4046944084450", 239, november),
        named("11354087", "Böreklik Combi Weichkäse", null, "800 g", "4002566002470", 499, november),
        named("11371614", "JULIUS MEINL Präsident", "JULIUS MEINL", "500 g", "9000403987350", 1199, november),
        named("11371919", "Wiesentaler Frische Rindschnitzel", "Wiesentaler", "500 g", null, 999, november),
        named("11372957", "Wiesentaler Saunaschinken", "Wiesentaler", "150 g", "20752644", 269, november),
        named("11373159", "Käsescheiben", null, "150 g", "9066000306604", 279, november),
        named("11374464", "Wiesentaler Frische Rindsschnitzel", "Wiesentaler", "500 g", null, 999, november),
        named("11375675", "Alpengut Schlagobers", "Alpengut", "500 ml", "4335619038103", 259, november),
        named("11375922", "ÖLZ Schulmaus", "ÖLZ", "160 g", "9005300006517", 229, november),
        named("11376000", "IGLO Hühner Nuggets", "IGLO", "250 g", "9008695921823", 579, november),
        named("11376616", "IGLO Crispy Chicken", "IGLO", "220 g", "9008695999716", 579, november),
        named("11569658", "Milbona Käsestäbchen", "Milbona", "80 g", "4056489412861", 129, november),
        named("11671560", "Bio Kartoffeln vorgegart", null, "500 g", "9120045781359", 229, november),
        named("11682110", "MÜLLER Milchreis versch. Sorten", "MÜLLER", "200 g", "4025500283216", 109, november),
        named("11692032", "WIESENTALER Frische Salami", "WIESENTALER", "100 g", "20542320", 149, november),
        named("11692436", "Käsescheiben versch. Sorten", null, "150 g", "9066000285503", 279, november),
        named("11709234", "IGLO Gemüse versch. Sorten", "IGLO", null, "8000920602812", 456, november),
        named("11710821", "Frische Cevapcici versch. Sorten", null, "500 g", "20541798", 399, november),
        named("11716020", "ALMA Schmelzkäseecken versch. Sorten", "ALMA", "150 g", "90024115", 269, november),
        named("11716453", "EMMI Raclette Käsescheiben", "EMMI", "150 g", "7610900087259", 319, november),
        named("11003872", "ALESTO Nüsse versch. Sorten", "ALESTO", "200 g", "20005733", 299, november),
        named("11006676", "COCA COLA Coca-Cola,Fanta oder Sprite", "COCA COLA", "330 ml", "5000112673463", 139, november),
        named("11151395", "Kürbiskernweckerl", null, null, "20477080", 69, november),
        named("11369797", "Alpengut Sauerrahm", "Alpengut", "250 g", "20028060", 99, november),
        named("11370630-10 Stk", "Eier aus Bodenhaltung", null, "10 Stk", null, 266, november),
        named("11371882", "Butter Topfengolatsche", null, null, "4056489247777", 109, november),
        named("11677237", "CHEF SELECT Frische Tortelloni versch. Sorten", "CHEF SELECT", "400 g", "4335619257443", 199, november),
        named("11677983", "DR. OETKER Bistro Baguette versch. Sorten", "DR. OETKER", "250 g", "4001724041573", 299, november),
        named("66000450", "Deluxe Grana Padano Riserva", "Deluxe", "200 g", "20443931", 479, november),
    )

    private fun named(id: String, name: String, brand: String?, size: String?, gtin: String?, cents: Long, on: LocalDate, chain: Chain = Chain.LIDL) = Offer(
        Product(ProductKey(chain, id), name, brand, size?.let(QuantityParser::parse), gtin),
        PriceScope.NormalPrice(on),
        Cents(cents),
    )
}
