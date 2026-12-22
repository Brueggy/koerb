package at.koerb.compare

/** The basket comparison's result in words, for the card in Korb. */
data class BasketVerdict(val headline: String, val notes: List<String> = emptyList())

/** Names a winner only when there is one: ties, unsure matches and incomplete baskets are said as such. */
fun BasketComparison.verdict(): BasketVerdict {
    val n = items.size
    val complete = ranked.filter { it.missing.isEmpty() }
    val best = complete.firstOrNull() ?: return incompleteVerdict(n)

    val tied = complete.filter { it.dealTotal == best.dealTotal }
    val compared = complete.size > 1
    val allItems = if (n == 1) "das Produkt" else "alle $n Produkte"
    val notes = buildList {
        if (!compared) {
            add(if (n == 1) "Nur dort gefunden, es gibt also keinen Vergleich." else "Nur ${best.chain.displayName} hat alle $n Produkte.")
        }
        if (best.deals > 0) add("mit ${best.deals} Mengenaktion(en) je Stück gerechnet; je 1 Stück: ${best.total.format()}")
        val single = cheapestCompleteSingle
        if (single != null && single.total < best.total) {
            add("Kaufst du von allem nur 1 Stück, ist ${single.chain.displayName} günstiger: ${single.total.format()}")
        }
        if (best.uncertain > 0) {
            add("${best.uncertain} von $n Treffern bei ${best.chain.displayName} unsicher: bitte antippen und prüfen.")
            complete.firstOrNull { it.uncertain == 0 }?.let { add("Nur mit sicheren Treffern: ${it.chain.displayName} ${it.dealTotal.format()}") }
        }
    }
    return BasketVerdict("${if (compared) "🏆 " else ""}${names(tied)}: ${best.dealTotal.format()} für $allItems", notes)
}

private fun BasketComparison.incompleteVerdict(n: Int): BasketVerdict {
    val first = ranked.firstOrNull() ?: return BasketVerdict("Kein Produkt in einer anderen Kette gefunden.")
    val most = ranked.filter { it.missing.size == first.missing.size }
    val has = n - first.missing.size
    if (most.size == 1) return BasketVerdict("Keine Kette hat alle $n Produkte. Am meisten hat ${first.chain.displayName}: $has von $n.")
    val sameItems = most.map { chain -> chain.missing.mapTo(HashSet()) { it.key } }.distinct().size == 1
    return BasketVerdict(
        "Keine Kette hat alle $n Produkte. Je $has von $n haben ${names(most)}.",
        if (sameItems) emptyList() else listOf("Die Summen sind nicht vergleichbar, weil nicht überall dasselbe fehlt."),
    )
}

/** "BILLA, SPAR und PENNY" */
private fun names(chains: List<ChainBasket>): String {
    val names = chains.map { it.chain.displayName }
    return if (names.size < 2) names.joinToString() else names.dropLast(1).joinToString() + " und " + names.last()
}
