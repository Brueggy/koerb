package at.koerb.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import at.koerb.ChainSearchResult
import at.koerb.compare.BasketComparison
import at.koerb.compare.ChainBasket
import at.koerb.compare.ChainPrice
import at.koerb.compare.ProductComparison
import at.koerb.model.Chain
import at.koerb.model.Offer
import kotlinx.coroutines.launch

// ---------------------------------------------------------------- search results, one collapsible section per chain

private const val FIRST_HITS = 5

private sealed interface ResultRow {
    val key: String

    data class Header(val result: ChainSearchResult, val collapsed: Boolean, val selected: Int) : ResultRow {
        override val key get() = "h-${result.chain.name}"
    }
    data class Hit(val offer: Offer) : ResultRow {
        override val key get() = "o-${offer.product.key.asString()}"
    }
    data class Note(val chain: Chain, val text: String) : ResultRow {
        override val key get() = "n-${chain.name}"
    }
    data class More(val chain: Chain, val hidden: Int) : ResultRow {
        override val key get() = "m-${chain.name}"
    }
}

private fun ChainSearchResult.hits(): List<Offer> = offers.ifEmpty { similar }

/**
 * Chips to jump to a chain, then the chains' hits. A collapsed chain keeps showing what's already in the basket,
 * so a choice stays visible while you look at the next chain.
 */
@Composable
internal fun SearchResults(
    results: List<ChainSearchResult>,
    inBasket: Set<String>,
    collapsed: Set<Chain>,
    onToggleCollapsed: (Chain) -> Unit,
    showAll: Set<Chain>,
    onShowAll: (Chain) -> Unit,
    listState: LazyListState,
    onToggleBasket: (Offer) -> Unit,
    onCompare: (Offer) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val rows = buildList {
        for (result in results) {
            val hits = result.hits()
            val chainCollapsed = result.chain in collapsed
            add(ResultRow.Header(result, chainCollapsed, hits.count { it.product.key.asString() in inBasket }))
            if (hits.isEmpty()) continue
            if (chainCollapsed) {
                hits.filter { it.product.key.asString() in inBasket }.forEach { add(ResultRow.Hit(it)) }
                continue
            }
            if (result.offers.isEmpty()) add(ResultRow.Note(result.chain, "Kein genauer Treffer. Ähnlich:"))
            val visible = if (result.chain in showAll) hits else hits.take(FIRST_HITS) + hits.drop(FIRST_HITS).filter { it.product.key.asString() in inBasket }
            visible.forEach { add(ResultRow.Hit(it)) }
            if (visible.size < hits.size) add(ResultRow.More(result.chain, hits.size - visible.size))
        }
    }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            results.filter { it.hits().isNotEmpty() }.forEach { result ->
                FilterChip(
                    selected = result.chain !in collapsed,
                    onClick = {
                        if (result.chain in collapsed) onToggleCollapsed(result.chain)
                        val index = rows.indexOfFirst { it is ResultRow.Header && it.result.chain == result.chain }
                        if (index >= 0) scope.launch { listState.animateScrollToItem(index) }
                    },
                    label = { Text("${result.chain.displayName} ${result.hits().size}") },
                )
            }
        }
        LazyColumn(Modifier.fillMaxSize(), state = listState) {
            items(rows, key = { it.key }) { row ->
                when (row) {
                    is ResultRow.Header -> ChainHeader(row, onToggleCollapsed)
                    is ResultRow.Hit -> OfferCard(
                        row.offer,
                        note = null,
                        inBasket = row.offer.product.key.asString() in inBasket,
                        onToggleBasket = onToggleBasket,
                        onCompare = onCompare,
                    )
                    is ResultRow.Note -> Text(row.text, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 2.dp))
                    is ResultRow.More -> TextButton(onClick = { onShowAll(row.chain) }) { Text("${row.hidden} weitere anzeigen") }
                }
            }
        }
    }
}

@Composable
private fun ChainHeader(row: ResultRow.Header, onToggle: (Chain) -> Unit) {
    val result = row.result
    val hits = result.hits().size
    val summary = when {
        result.error != null -> "– ${result.error}"
        hits == 0 -> "· nichts gefunden"
        result.offers.isEmpty() -> "· kein genauer Treffer, $hits ähnliche"
        else -> "· $hits Treffer"
    }
    val selected = if (row.selected > 0) " · ${row.selected} im Korb" else ""
    val arrow = when {
        hits == 0 -> ""
        row.collapsed -> "▸ "
        else -> "▾ "
    }
    Text(
        "$arrow${result.chain.displayName} $summary$selected",
        style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.fillMaxWidth()
            .let { if (hits > 0) it.clickable { onToggle(result.chain) } else it }
            .padding(top = 14.dp, bottom = 4.dp),
    )
}

// ---------------------------------------------------------------- one product in every chain

@Composable
internal fun ProductComparisonView(
    comparison: ProductComparison,
    inBasket: Set<String>,
    onToggleBasket: (Offer) -> Unit,
    onBack: () -> Unit,
) {
    val reference = comparison.reference.product
    val cheapest = comparison.cheapest
    LazyColumn(Modifier.fillMaxSize().padding(top = 4.dp)) {
        item(key = "back") { TextButton(onClick = onBack) { Text("‹ Zurück zu den Treffern") } }
        item(key = "reference") {
            Column {
                Text(reference.name, style = MaterialTheme.typography.titleMedium)
                Text(
                    listOfNotNull(reference.brand, reference.quantity?.label()).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    "Dieselbe Marke und dasselbe Produkt in jeder Kette, günstigste zuerst. Mengenaktionen (1+1, ab 2 Stk.) " +
                        "sind eingerechnet. Ohne Barcode vergleicht Körb die Namen: unsichere Treffer sind markiert.",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
        items(comparison.chains, key = { it.chain.name }) { chainPrice ->
            Column(Modifier.padding(top = 10.dp)) {
                Text(chainPrice.chain.displayName, style = MaterialTheme.typography.titleSmall)
                val match = chainPrice.match
                when {
                    chainPrice.error != null -> Text(chainPrice.error, style = MaterialTheme.typography.bodySmall)
                    match == null -> Text("Nicht gefunden", style = MaterialTheme.typography.bodySmall)
                    else -> OfferCard(
                        match.offer,
                        note = comparisonNote(chainPrice, chainPrice === cheapest),
                        inBasket = match.offer.product.key.asString() in inBasket,
                        onToggleBasket = onToggleBasket,
                        onCompare = null,
                    )
                }
            }
        }
    }
}

private fun comparisonNote(chainPrice: ChainPrice, cheapest: Boolean): String? {
    val match = chainPrice.match ?: return null
    return listOfNotNull(
        "★ am günstigsten".takeIf { cheapest },
        "gleicher Barcode".takeIf { match.sameGtin },
        "unsicher, bitte prüfen".takeIf { !match.certain },
        "andere Größe".takeIf { match.sameSize == false },
    ).joinToString(" · ").ifEmpty { null }
}

// ---------------------------------------------------------------- whole basket

internal sealed interface BasketCompareState {
    data object None : BasketCompareState
    data class Running(val done: Int, val total: Int) : BasketCompareState
    data class Done(val comparison: BasketComparison) : BasketCompareState
    data class Failed(val message: String) : BasketCompareState
}

@Composable
internal fun BasketCompareCard(state: BasketCompareState, onClose: () -> Unit) {
    if (state == BasketCompareState.None) return
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Text("Günstigster Markt für deinen Korb", style = MaterialTheme.typography.titleMedium)
            when (state) {
                BasketCompareState.None -> Unit
                is BasketCompareState.Running -> Text(
                    "Vergleiche… ${state.done} von ${state.total} Produkten (jede Kette höchstens 1 Anfrage pro Sekunde)",
                    style = MaterialTheme.typography.bodySmall,
                )
                is BasketCompareState.Failed -> Text("Fehler: ${state.message}", style = MaterialTheme.typography.bodySmall)
                is BasketCompareState.Done -> BasketCompareResult(state.comparison)
            }
            if (state !is BasketCompareState.Running) TextButton(onClick = onClose) { Text("Schließen") }
        }
    }
}

@Composable
private fun BasketCompareResult(comparison: BasketComparison) {
    val n = comparison.items.size
    val best = comparison.cheapestComplete
    val single = comparison.cheapestCompleteSingle
    when {
        best != null -> {
            Text(
                "🏆 ${best.chain.displayName}: ${best.dealTotal.format()} für alle $n Produkte",
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(top = 4.dp),
            )
            if (best.deals > 0) {
                Text(
                    "mit ${best.deals} Mengenaktion(en) je Stück gerechnet; je 1 Stück: ${best.total.format()}",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (single != null && single.chain != best.chain) {
                Text(
                    "Kaufst du von allem nur 1 Stück, ist ${single.chain.displayName} günstiger: ${single.total.format()}",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        comparison.ranked.isNotEmpty() -> Text(
            "Keine Kette hat alle $n Produkte. Am meisten hat ${comparison.ranked.first().chain.displayName}.",
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.padding(top = 4.dp),
        )
        else -> Text("Kein Produkt in einer anderen Kette gefunden.", modifier = Modifier.padding(top = 4.dp))
    }
    Text(
        "Verglichen wird dieselbe Marke und dasselbe Produkt. Andere Packungsgrößen sind auf deine Größe umgerechnet (→). " +
            "Antippen zeigt die Produkte.",
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.padding(top = 4.dp, bottom = 4.dp),
    )
    comparison.ranked.forEach { ChainBasketRow(it, n) }
    comparison.chains.filter { it.found.isEmpty() }.forEach { chain ->
        Text(
            "${chain.chain.displayName}: " + (chain.error ?: "nichts davon gefunden"),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

@Composable
private fun ChainBasketRow(chain: ChainBasket, items: Int) {
    var open by remember(chain) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().clickable { open = !open }.padding(vertical = 4.dp)) {
        Row {
            Text((if (open) "▾ " else "▸ ") + chain.chain.displayName, modifier = Modifier.weight(1f))
            Text(chain.dealTotal.format(), fontWeight = FontWeight.Bold)
        }
        Text(
            buildString {
                append("${chain.found.size} von $items Produkten")
                if (chain.dealTotal != chain.total) append(" · je 1 Stück ${chain.total.format()}")
                if (chain.missing.isNotEmpty()) append(" · fehlt: " + chain.missing.joinToString { it.name })
            },
            style = MaterialTheme.typography.bodySmall,
        )
        if (open) {
            chain.found.values.forEach { match ->
                val offer = match.offer
                Row(Modifier.padding(start = 12.dp, top = 2.dp)) {
                    Text(
                        listOfNotNull(
                            offer.product.name,
                            offer.product.quantity?.label(),
                            "unsicher".takeIf { !match.certain },
                            "andere Größe".takeIf { match.sameSize == false },
                        ).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.padding(start = 8.dp))
                    Text(
                        (offer.multiBuy?.let { "${it.pricePerItem.format()} (${it.label()})" } ?: offer.price.format()) +
                            if (match.isConverted) " → ${match.comparableItemPrice.format()}" else "",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}
