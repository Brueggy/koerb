package at.koerb.scan

/** The barcode number that [text] is, typed from below the bars: EAN-13, EAN-8 or UPC-A with a right check digit; null for a search. */
fun barcodeIn(text: String): String? {
    val digits = text.filterNot { it == ' ' }
    if (digits.length !in setOf(8, 12, 13) || digits.any { it !in '0'..'9' }) return null
    // from the right, the digits before the check digit count three times and once in turn
    val sum = digits.dropLast(1).reversed().mapIndexed { i, digit -> digit.digitToInt() * if (i % 2 == 0) 3 else 1 }.sum()
    return digits.takeIf { (10 - sum % 10) % 10 == digits.last().digitToInt() }
}
