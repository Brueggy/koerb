package at.koerb.sales

import at.koerb.compare.Words
import at.koerb.model.Chain
import at.koerb.model.Offer
import at.koerb.model.Product

/**
 * What the user follows the sales of: a brand in one chain, which is a store's own line ("BILLA Bio", "SPAR Natur*pur")
 * or any other brand, or with [wholeStore] everything the chain has on sale.
 */
data class SaleLine(val chain: Chain, val name: String, val wholeStore: Boolean = false) {
    private val words: List<String> get() = Words.all(name)
    private val chainWord: String get() = Words.all(chain.displayName).first()

    /** "SPAR:spar natur pur": the same for every spelling of the name. */
    val key: String get() = "${chain.name}:${if (wholeStore) EVERYTHING else words.joinToString(" ")}"

    /** "SPAR Natur*pur · SPAR" or "PENNY · alle Aktionen" */
    val title: String get() = if (wholeStore) "${chain.displayName} · alle Aktionen" else "$name · ${chain.displayName}"

    /** Where there is little room: "SPAR Natur*pur" or "PENNY" */
    val label: String get() = if (wholeStore) chain.displayName else name

    /** What to type into the shop's search: without signs that could mean something there, then the name as printed. */
    val queries: List<String>
        get() = listOfNotNull(SEARCH_AS[name], name.map { if (it.isLetterOrDigit() || it == '-') it else ' ' }.joinToString(""), name.replace('/', ' '))
            .map { it.trim().replace(Regex("""\s+"""), " ") }
            .distinctBy { it.lowercase() }
            .take(2)

    /** Word sequences that name this line. "SPAR Natur*pur" may be called just "Natur*pur", but "BILLA Bio" never just "Bio". */
    private val spellings: List<List<String>>
        get() = listOfNotNull(words, words.drop(1).takeIf { words.first() == chainWord && it.size >= 2 }, SEARCH_AS[name]?.let(Words::all))

    /** The shops' searches also return other brands. */
    operator fun contains(product: Product): Boolean {
        if (wholeStore) return product.key.chain == chain
        val brand = product.brand?.let(Words::all).orEmpty()
        val title = Words.all(product.name)
        return spellings.any { spelling ->
            brand.windowed(spelling.size).any { it == spelling } ||
                title.take(spelling.size) == spelling ||
                (title.firstOrNull() == chainWord && title.drop(1).take(spelling.size) == spelling)
        }
    }

    companion object {
        /** Each line costs the shop several requests a day. */
        const val MAX_PER_CHAIN = 5

        /** In a [key]; no brand's words can be this. */
        private const val EVERYTHING = "*"

        /** Everything [chain] has on sale; only for shops with a list of it ([at.koerb.sources.ChainSource.hasSalesList]). */
        fun wholeStore(chain: Chain) = SaleLine(chain, "Alle Aktionen", wholeStore = true)

        fun stored(key: String, chain: Chain, name: String) = SaleLine(chain, name, wholeStore = key.substringAfter(':') == EVERYTHING)

        private val SEARCH_AS = mapOf("Echt B!o" to "Echt Bio")

        /** A line from what the user typed, or null if that is no name. */
        fun of(chain: Chain, text: String): SaleLine? =
            SaleLine(chain, text.trim().replace(Regex("""\s+"""), " ")).takeIf { line -> line.words.sumOf { it.length } >= 2 }

        /** Well-known own brands to choose from. Not complete; the user can add any other brand. */
        val suggestions: Map<Chain, List<SaleLine>> = mapOf(
            Chain.BILLA to listOf("BILLA Bio", "Ja! Natürlich", "clever", "Vegavita", "Simply Good"),
            Chain.SPAR to listOf("SPAR Natur*pur", "S-BUDGET", "SPAR PREMIUM", "SPAR Veggie", "SPAR Vital"),
            Chain.MPREIS to listOf("Bio vom Berg"),
            Chain.HOFER to listOf("Zurück zum Ursprung", "BIO NATURA", "FairHOF", "MILSANI"),
            Chain.LIDL to listOf("Ein gutes Stück Heimat", "Milbona", "Vemondo"),
            Chain.PENNY to listOf("Ich bin Österreich", "Echt B!o"),
            Chain.DM to listOf("dmBio", "Balea", "alverde"),
        ).mapValues { (chain, names) -> names.map { SaleLine(chain, it) } }

        /** Sold only by [chain], as far as Körb knows: named after it or one of [suggestions]. */
        fun isStoreBrand(chain: Chain, brand: String): Boolean {
            val words = Words.all(brand)
            return Words.all(chain.displayName).first() in words || suggestions[chain].orEmpty().any { it.words == words }
        }
    }
}

/** On sale: reduced, with a multi-buy deal, or announced as a promotion. Lidl's website lists nothing but its weekly offers. */
val Offer.isSale: Boolean get() = !isNormalPrice && (isPromo || promoText != null || product.key.chain == Chain.LIDL)

/** How much one item is reduced, in percent, multi-buy deals included; null if the shop doesn't say. */
val Offer.discountPercent: Int?
    get() {
        val before = (regularPrice ?: price).value
        val saved = before - bestItemPrice.value
        return if (before <= 0 || saved <= 0) null else ((saved * 100 + before / 2) / before).toInt().takeIf { it > 0 }
    }
