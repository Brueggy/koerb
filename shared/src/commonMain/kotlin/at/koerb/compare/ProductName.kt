package at.koerb.compare

import at.koerb.model.Chain
import at.koerb.model.Product
import kotlin.math.abs

/**
 * A product's name in words that can be compared across chains. The same product is called "Monster Energy Ultra White"
 * at BILLA and "Monster Energy Ultra" at MPREIS, "Barilla Fusilli" and "Barilla Classic Fusilli N°98", "Coca Cola Zero"
 * and "COCA-COLA Limonaden, Zero". Names collected on the phone on 23.12.2026. Pure.
 */
internal class ProductName private constructor(
    /** The brand's words; empty when the shop doesn't say (SPAR sometimes repeats the whole name there). */
    val brand: List<String>,
    /** All telling words of brand and name, each once. */
    val words: List<String>,
    /** [words] of the whole name, for one kind of a shared offer: the brand may stand only at the first one. */
    val wholeName: List<String>,
    /** Kinds that make it another product: zero, light, glutenfrei … */
    val diet: Set<String>,
    /** Barilla's "N°5". */
    val number: Int?,
    /** "3,5 %" fat, when the name has exactly one such value. */
    val percent: Double?,
    /** "white" of "White Edition". */
    val edition: String?,
    /** Several kinds at one price ("versch. Sorten"). */
    val severalKinds: Boolean,
    /** "7+" or "+1" of cat food. */
    val age: Int? = null,
) {
    val isOnlyBrand: Boolean get() = brand.isNotEmpty() && core(brand).isEmpty() && diet.isEmpty()

    /** What tells it from the brand's other products. Season and "Edition" only count when there is nothing else. */
    fun core(without: Collection<String>): List<String> {
        val rest = words.filter { word -> without.none { Spelling.same(it, word) } }
        return rest.filter { it !in SEASONAL }.ifEmpty { rest }
    }

    companion object {
        /** "RED BULL Edition" at Lidl: any of them. */
        val ANY_EDITION = listOf("edition")

        /** Say little on their own, so they only count when a name has nothing else. */
        val SEASONAL = setOf(
            "edition", "limited", "winter", "summer", "spring", "autumn", "sommer", "herbst", "fruhling",
        )

        /** Zero, light and the like: "Coca Cola" is never "Coca Cola Zero". */
        private val DIET = setOf(
            "zero", "sugarfree", "light", "koffeinfrei", "glutenfrei", "laktosefrei", "alkoholfrei", "vegan",
            "balance", "leicht", "fettarm", "fettreduziert", "halbfett", "mager", "vollkorn",
        )

        /** Words some shops add and others leave out, which say nothing about the kind. */
        val NEUTRAL = setOf(
            "original", "originale", "regular", "classic", "classico", "klassisch", "klassik", "normal", "plain", "coke", "limo",
            "nr", "calories", "kalorien", "family", "familypack", "familienpackung", "vorteilspackung", "vorratspackung",
            "becher", "sackchen", "mw", "supermix", "frischkase", "frischkasezubereitung", "frisckasezubereitung", "doppelrahmstufe",
            "by", "al", "alla", "alle", "con", "la", "le", "di", "da", "del", "della", "il",
            "sorten", "sorte", "versch", "verschiedene", "div", "diverse",
        )

        /** What kind of thing it is, which some shops add and others leave out: "Vöslauer Mineralwasser mild", "Vöslauer Mild". */
        val KINDS = setOf(
            "mineralwasser", "katzennahrung", "hundenahrung", "katzentrockennahrung", "katzensnack", "hundesnack", "sekt", "pizza", "loskaffee",
            "cerealien", "fruchtaufstrich", "konfiture", "fruchtsirup", "likor", "vermouth", "aperitif", "erntefrisch", "spezialitaten",
            "portionen", "minuten", "backrohr", "scheiben", "msc", "kartoffelchips", "dessertjoghurt", "lufterfrischer", "zahncreme", "zahnpasta",
        )

        private val SEVERAL = setOf("sorten", "versch", "verschiedene", "div", "diverse")

        /** The same thing in other words, all already normalised. */
        private val SYNONYMS = mapOf(
            "cocos" to "kokos", "schokolade" to "schoko", "aprikose" to "marille", "apricot" to "marille", "peach" to "pfirsich",
            "strawberry" to "erdbeere", "lemonade" to "lemon", "basilico" to "basilikum", "sugo" to "sauce", "integrale" to "vollkorn",
        )

        /** Two words that mean one thing. Order matters: "Zero Zucker Zero Koffein" and "Zero Zero" are the caffeine-free cola. */
        private val PHRASES = listOf(
            Regex("""\b(?:zero|ohne|no) (?:koffein|caffeine?)\b|\b(?:koffein|caffeine?) ?(?:freie?[rs]?|free)\b""") to "koffeinfrei",
            Regex("""\bzero (?:zucker|sugar|calories|kalorien)\b""") to "zero",
            Regex("""\b(?:sugar|zucker) ?(?:freie?[rs]?|free)\b|\b(?:ohne|no) (?:zucker|sugar)\b""") to "sugarfree",
            Regex("""\bzero zero\b""") to "zero koffeinfrei",
            Regex("""\bgluten ?(?:freie?[rs]?|free)\b""") to "glutenfrei",
            Regex("""\bla[ck]tose ?(?:freie?[rs]?|free)\b""") to "laktosefrei",
            Regex("""\bal[ck]ohol ?(?:freie?[rs]?|free)\b""") to "alkoholfrei",
            Regex("""\bpflanzliche?[rs]?\b|\bplant based\b""") to "vegan",
        )

        /**
         * [brand] and [title] as one name. When the title only says what kind of thing it is ("Energy Drink zero sugar"),
         * the telling words come from [address], the product's web address ("monster-energy-drink-ultra-white"). Not for
         * other names: addresses keep old names, the one of "Mezzo Mix zero" says "orange".
         */
        fun completed(brand: String?, title: String?, address: String): String {
            if (brand != null && title == null) return spelledOut(brand, address)
            val said = Words.meaningful(title.orEmpty())
            val onlyKind = said.any { it in Words.generic } && said.all { it in Words.generic || it in DIET }
            val known = Words.all("${brand.orEmpty()} ${title.orEmpty()}").joinToString("")
            val telling = if (!onlyKind) emptyList() else address.split('-').filter { word ->
                val folded = Words.meaningful(word)
                folded.isNotEmpty() && folded.all { w -> w !in DIET && w !in NEUTRAL && w !in known && Words.generic.none { Spelling.same(it, w) } }
            }
            return (listOfNotNull(brand) + telling.map { it.replaceFirstChar(Char::uppercase) } + listOfNotNull(title)).joinToString(" ")
        }

        private val NAME_PART = Regex("""\p{Lu}?\p{Ll}+|\p{Lu}+(?!\p{Ll})""")

        /**
         * SPAR's till names: "Niem.  Schwedenbomben 6 Stk" with the address "niemetz-schwedenbomben-6er-6-stueck" -> "Niemetz
         * Schwedenbomben 6 Stk", and just "Schärdinger" with "schaerdinger-bergbaron-in-scheiben" gets the rest of it.
         */
        private fun spelledOut(name: String, address: String): String {
            val words = address.split('-').filter { it.length >= 3 && it.none(Char::isDigit) }.distinct()
                .filter { word -> Words.meaningful(word).let { it.isNotEmpty() && it.none { w -> w in Words.generic || w in NEUTRAL || w in SIZES } } }
            var result = name
            val missing = words.filter { word ->
                val folded = Words.normalize(word)
                if (folded in Words.all(result).joinToString("")) return@filter false
                val short = NAME_PART.findAll(result).firstOrNull { part ->
                    val said = Words.normalize(part.value)
                    said.length >= 3 && said.length < folded.length && folded.startsWith(said)
                } ?: return@filter true
                val after = result.drop(short.range.last + 1).removePrefix(".")
                val space = if (after.isEmpty() || after.first().isWhitespace()) "" else " "
                result = result.take(short.range.first) + withUmlauts(word) + space + after
                false
            }
            return (listOf(result) + missing.take(MAX_ADDED_WORDS).map(::withUmlauts)).joinToString(" ")
        }

        private val SIZES = setOf("stuck", "stk", "gramm", "gross", "klein", "verp", "lose", "gelegt", "spar", "per")
        private const val MAX_ADDED_WORDS = 3

        private fun withUmlauts(word: String): String = word.replace("ae", "ä").replace("oe", "ö").replace(Regex("(?<![aeq])ue"), "ü")
            .replaceFirstChar(Char::uppercase)

        private val NUMBER = Regex("""(?:\bn[ro]?\s*[.°º]*\s*|#\s*)(\d{1,3})\b""")
        private val PERCENT = Regex("""(\d{1,2}(?:[.,]\d)?)\s*%""")
        private val AGE = Regex("""(?<![\d,.+])(?:(\d{1,2})\+|\+(\d{1,2}))(?![\d+])""")
        private val EDITION = Regex("""\b(\p{L}+) edition\b""")
        private val SPACES = Regex("""\s+""")

        fun of(product: Product): ProductName = of(product, SearchTerms.searchText(product))

        /** [text] instead of the product's own name, for one of the kinds of a shared offer. */
        fun of(product: Product, text: String): ProductName {
            val flat = flatten(text)
            val all = split(flat)
            val said = product.brand?.takeUnless { brand -> brand.any(Char::isDigit) && Words.normalize(brand) == Words.normalize(product.name) }
            val brand = said?.let { split(flatten(it)) }.orEmpty()
            val known = KnownNames.adjust(brand.ifEmpty { all }, all)
            val lower = text.lowercase()
            return ProductName(
                brand = brand.filter { it !in NEUTRAL },
                words = known.filter { it !in NEUTRAL && it !in DIET },
                wholeName = split(flatten(SearchTerms.searchText(product))),
                diet = known.filterTo(LinkedHashSet()) { it in DIET },
                number = NUMBER.find(lower)?.groupValues?.get(1)?.toIntOrNull(),
                percent = PERCENT.findAll(text).toList().singleOrNull()?.groupValues?.get(1)?.replace(',', '.')?.toDoubleOrNull(),
                edition = EDITION.find(flat)?.groupValues?.get(1),
                severalKinds = all.any { it in SEVERAL },
                age = AGE.find(lower)?.let { m -> m.groupValues[1].ifEmpty { m.groupValues[2] }.toInt() },
            )
        }

        private fun flatten(text: String): String =
            PHRASES.fold(Words.normalize(text).replace(SPACES, " ").trim()) { current, (pattern, word) -> current.replace(pattern, word) }

        private fun split(flat: String): List<String> =
            Words.meaningful(flat).filter { it !in Words.generic }.map { SYNONYMS[it] ?: it }.distinct()

        private val OR = Regex("""\s(?:oder|od\.?|bzw\.?)\s""", RegexOption.IGNORE_CASE)

        /** "Coca-Cola, Fanta oder Sprite" -> its three kinds; empty for a normal product. */
        fun kinds(text: String): List<String> =
            if (!OR.containsMatchIn(text)) emptyList() else text.replace(OR, ",").split(',').map { it.trim() }.filter { it.isNotEmpty() }
    }

    /** "N°5" is not "N°3", and milk with 3,5 % fat not the one with 0,5 %. */
    fun contradicts(other: ProductName): Boolean =
        (number != null && other.number != null && number != other.number) ||
            (age != null && other.age != null && age != other.age) ||
            (percent != null && other.percent != null && abs(percent - other.percent) > MAX_PERCENT_DIFFERENCE)
}

private const val MAX_PERCENT_DIFFERENCE = 0.5

/** What the shops leave out because everybody knows the can. Only facts about a brand's own names belong here. */
internal object KnownNames {
    /**
     * The search that has every can of the brand, in shops where searching for one kind can miss it. SPAR calls the white
     * can "Monster Energy, Energy Drink zero sugar", and Lidl's offers are just "Monster Energy Drink".
     */
    fun wholeRange(chain: Chain, words: Collection<String>): String? =
        "monster energy".takeIf { (chain == Chain.SPAR || chain == Chain.LIDL) && "monster" in words && words.any { it in setOf("energy", "ultra", "white") } }

    /** Words of [all] (already without packaging words) as other shops would put them. */
    fun adjust(brand: List<String>, all: List<String>): List<String> {
        if ("monster" !in brand) return all
        // the green can is simply "Monster Energy", and "Juiced" is the line that Mango Loco belongs to
        val words = all.filter { it !in setOf("green", "juiced", "juice", "jucie") }
        if ("ultra" !in words) return words
        // every Ultra is without sugar; the plain one ("Ultra", "Zero Ultra") is the white can
        val ultra = words.filter { it != "zero" && it != "sugarfree" }
        return if (ultra.all { it == "monster" || it == "ultra" }) ultra + "white" else ultra
    }

    /** Search words that fit a product although its name lacks them: "monster ultra white" for "Monster Energy Ultra". */
    fun implied(product: Product): List<String> {
        val words = Words.meaningful(SearchTerms.searchText(product)).filter { it !in Words.generic }
        if ("monster" !in words || "ultra" !in words) return emptyList()
        return listOf("zero") + (adjust(listOf("monster"), words) - words.toSet())
    }
}

/** When two words are the same one. */
internal object Spelling {
    private val ENDINGS = setOf("n", "e", "s", "en", "er", "es")

    /** Equal, another ending ("Orange", "Orangen"), or a letter too few in a long word ("Merrettich"). */
    fun same(a: String, b: String): Boolean {
        if (a == b) return true
        val (short, long) = if (a.length <= b.length) a to b else b to a
        if (short.length >= 4 && long.startsWith(short) && long.substring(short.length) in ENDINGS) return true
        return short.length >= 6 && oneLetterMissing(short, long)
    }

    /** Part of a compound: "Milch" and "Vollmilch", "Lemon" and "Lemongras". */
    fun related(a: String, b: String): Boolean {
        val (short, long) = if (a.length <= b.length) a to b else b to a
        return short.length >= 4 && (long.startsWith(short) || long.endsWith(short))
    }

    /** Not one letter instead of another: "Spaghettini" and "Spaghettoni" are two products. */
    private fun oneLetterMissing(short: String, long: String): Boolean {
        val start = short.commonPrefixWith(long).length
        return long.length == short.length + 1 && short.substring(start) == long.substring(start + 1)
    }
}
