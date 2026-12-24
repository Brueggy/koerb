package at.koerb.receipt

/**
 * Tells receipts from other countries. Lidl and PENNY print much the same there, "Lidl Plus" included, but the prices are
 * different ones: Körb keeps prices from Austria only. Pure.
 *
 * Tills abroad have to print other tax numbers, tax rates or codes. When a photo shows none of them, it can't be told.
 */
object ReceiptCountry {
    /** The tax number every Austrian receipt has, and the names of the companies here. They settle it. */
    private val austrian = Regex("""\bATU\s?\d{8}\b|\bHOFER\s+(?:KG|PREIS)\b|\bLidl\s+(?:Österreich|Osterreich)\b""", RegexOption.IGNORE_CASE)

    /** Germany, Switzerland, Slovenia, Italy, Hungary, Czechia, Slovakia, Croatia, Poland. */
    private val taxNumber = Regex("""\b(?:DE\s?\d{9}|CHE[\s-]?\d{3}[.\s]?\d{3}[.\s]?\d{3}|SI\s?\d{8}|IT\s?\d{11}|HU\s?\d{8}|CZ\s?\d{8,10}|SK\s?\d{10}|HR\s?\d{11}|PL\s?\d{10})\b""")

    /** The safety device of German tills ("TSE-Signatur"), and what other languages call the tax. */
    private val word = Regex("""(?<!\p{L})(?:TSE|DDV|DPH|PDV|ÁFA|IVA|PTU)(?!\p{L})""")

    /** "A 7,0% 5,04": 7 % is a German rate. 19 % isn't enough, because two places in Austria have it too, and 10 % can be misread as that. */
    private val germanRate = Regex("""^\W*[A-E1-2]\s*[=:]?\s*7(?:[.,]\s?0{1,2})?\s?%""")
    private val currency = Regex("""(?<!\p{L})(?:CHF|HUF|CZK|PLN)(?!\p{L})""")

    /** What the code of a German receipt starts with. */
    private const val GERMAN_CODE = "V0;"

    fun isForeign(kind: PhotoKind, photo: PhotoText): Boolean {
        val lines = photo.fragments.map { it.text }
        // the packages around a shelf label are full of numbers and languages
        if (kind == PhotoKind.LABEL) return lines.any(currency::containsMatchIn)
        if (photo.codes.any { RksvCode.parse(it) != null }) return false
        // what stands on one line may have been read in pieces
        val all = lines + ReceiptLayout.rows(photo.fragments).map { it.text }
        if (all.any(austrian::containsMatchIn)) return false
        return photo.codes.any { it.startsWith(GERMAN_CODE) } ||
            all.any { line -> listOf(taxNumber, word, germanRate, currency).any { it.containsMatchIn(line) } }
    }
}
