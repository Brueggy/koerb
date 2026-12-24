package at.koerb.compare

/** The basket comparison's result in words, for the card in Korb. */
data class BasketVerdict(val headline: String, val notes: List<String> = emptyList())

/** Names a winner only when there is one: ties, unsure matches and incomplete baskets are said as such. */
fun BasketComparison.verdict(): BasketVerdict {
    val n = items.size
    val complete = ranked.filter { it.missing.isEmpty() }
    val best = complete.firstOrNull() ?: return incompleteVerdict(n)

    val tied = complete.filter { it.total == best.total }
    val compared = complete.size > 1
    val allItems = when {
        n == 1 -> if (pieces == 1) "das Produkt" else "$pieces Stück"
        pieces > n -> "alle $n Produkte ($pieces Stück)"
        else -> "alle $n Produkte"
    }
    val notes = buildList {
        if (!compared) {
            add(if (n == 1) "Nur dort gefunden, es gibt also keinen Vergleich." else "Nur ${best.chain.displayName} hat alle $n Produkte.")
        }
        if (best.dealsUsed > 0) add("Mengenaktionen sind eingerechnet, ohne sie: ${best.regularTotal.format()}")
        val withDeals = cheapestCompleteWithDeals
        if (withDeals != null && withDeals.dealTotal < best.total) {
            val deals = withDeals.dealsOpen
            val which = deals.take(2).joinToString { "${it.product.name} ${it.multiBuy!!.label()}" } + if (deals.size > 2) " …" else ""
            add("Noch günstiger mit mehr Stück: ${withDeals.chain.displayName}, umgerechnet ${withDeals.dealTotal.format()} für deine Menge ($which)")
        }
        if (best.atNormalPrice > 0) {
            add("${best.atNormalPrice} von $n Preisen bei ${best.chain.displayName} sind Normalpreise aus früheren Aktionen: derzeit nicht im Angebot.")
        }
        if (best.fromPhotos > 0) add("${best.fromPhotos} von $n Preisen bei ${best.chain.displayName} ${if (best.fromPhotos == 1) "stammt" else "stammen"} von deinen Fotos.")
        if (best.uncertain > 0) {
            add("${best.uncertain} von $n Treffern bei ${best.chain.displayName} unsicher: bitte antippen und prüfen.")
            complete.firstOrNull { it.uncertain == 0 }?.let { add("Nur mit sicheren Treffern: ${it.chain.displayName} ${it.total.format()}") }
        }
    }
    return BasketVerdict("${if (compared) "🏆 " else ""}${names(tied)}: ${best.total.format()} für $allItems", notes)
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
