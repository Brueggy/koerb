package at.koerb.sales

import at.koerb.compare.Words
import at.koerb.model.Chain
import at.koerb.model.Offer
import at.koerb.model.Product

/** A brand in one chain whose sales the user follows: a store's own line ("BILLA Bio", "SPAR Natur*pur") or any other brand. */
data class SaleLine(val chain: Chain, val name: String) {
    private val words: List<String> get() = Words.all(name)
    private val chainWord: String get() = Words.all(chain.displayName).first()

    /** "SPAR:spar natur pur": the same for every spelling of the name. */
    val key: String get() = "${chain.name}:${words.joinToString(" ")}"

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
    }
}

/** On sale: reduced, with a multi-buy deal, or announced as a promotion. Lidl's website lists nothing but its weekly offers. */
val Offer.isSale: Boolean get() = isPromo || promoText != null || product.key.chain == Chain.LIDL

/** How much one item is reduced, in percent, multi-buy deals included; null if the shop doesn't say. */
val Offer.discountPercent: Int?
    get() {
        val before = (regularPrice ?: price).value
        val saved = before - bestItemPrice.value
        return if (before <= 0 || saved <= 0) null else ((saved * 100 + before / 2) / before).toInt().takeIf { it > 0 }
    }
