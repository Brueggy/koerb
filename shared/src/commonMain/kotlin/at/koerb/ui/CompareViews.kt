package at.koerb.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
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
import at.koerb.compare.ResultOrder
import at.koerb.compare.cheapestFirst
import at.koerb.compare.verdict
import at.koerb.model.Chain
import at.koerb.model.Offer
import at.koerb.model.PriceScope
import at.koerb.refresh.RefreshPolicy
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDate
import kotlinx.datetime.daysUntil
import kotlinx.datetime.todayIn
import kotlin.time.Clock

// ---------------------------------------------------------------- search results: a section per chain, or cheapest first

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
    data class Title(val text: String) : ResultRow {
        override val key get() = "t-$text"
    }
}

private fun ChainSearchResult.hits(): List<Offer> = offers.ifEmpty { similar }

/** Every chain's section. A collapsed one keeps showing what's already in the basket, so a choice stays visible. */
private fun sections(results: List<ChainSearchResult>, inBasket: Set<String>, collapsed: Set<Chain>, showAll: Set<Chain>): List<ResultRow> = buildList {
    for (result in results) {
        val hits = result.hits()
        val chainCollapsed = result.chain in collapsed
        add(ResultRow.Header(result, chainCollapsed, hits.count { it.product.key.asString() in inBasket }))
        if (hits.isEmpty()) {
            if (result.error == null) result.chain.rangeNote?.let { add(ResultRow.Note(result.chain, "$it $PHOTO_TIP")) }
            continue
        }
        if (chainCollapsed) {
            hits.filter { it.product.key.asString() in inBasket }.forEach { add(ResultRow.Hit(it)) }
            continue
        }
        val visible = if (result.chain in showAll) hits else hits.take(FIRST_HITS) + hits.drop(FIRST_HITS).filter { it.product.key.asString() in inBasket }
        visible.forEach { add(ResultRow.Hit(it)) }
        if (visible.size < hits.size) add(ResultRow.More(result.chain, hits.size - visible.size))
    }
}

/** One list for all chains. Those that didn't answer are named first: the cheapest price may be theirs. */
private fun cheapest(results: List<ChainSearchResult>, order: ResultOrder, hidden: Set<Chain>): List<ResultRow> = buildList {
    val ordered = results.cheapestFirst(order, hidden)
    ordered.failed.forEach { (chain, reason) -> add(ResultRow.Note(chain, "Ohne ${chain.displayName}: $reason")) }
    ordered.groups.forEach { group ->
        group.title?.let { add(ResultRow.Title(it)) }
        group.offers.forEach { add(ResultRow.Hit(it)) }
    }
    if (ordered.groups.isEmpty()) add(ResultRow.Title(if (hidden.isEmpty()) "Nichts gefunden" else "Nichts gefunden oder alles ausgeblendet"))
}

/** Sorting, a chip for each chain (to jump to its section, or to leave it out of the sorted list), then the hits. */
@Composable
internal fun SearchResults(
    results: List<ChainSearchResult>,
    waiting: Set<Chain>,
    inBasket: Set<String>,
    collapsed: Set<Chain>,
    onToggleCollapsed: (Chain) -> Unit,
    showAll: Set<Chain>,
    onShowAll: (Chain) -> Unit,
    order: ResultOrder,
    onSortBy: (ResultOrder) -> Unit,
    listState: LazyListState,
    onToggleBasket: (Offer) -> Unit,
    onCompare: (Offer) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val byChain = order == ResultOrder.MATCH
    val rows = remember(results, inBasket, collapsed, showAll, order) {
        if (byChain) sections(results, inBasket, collapsed, showAll) else cheapest(results, order, hidden = collapsed)
    }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            val withHits = results.filter { it.hits().isNotEmpty() }
            if (withHits.isNotEmpty()) OrderChip(order, onSortBy)
            withHits.forEach { result ->
                FilterChip(
                    selected = result.chain !in collapsed,
                    onClick = {
                        if (!byChain || result.chain in collapsed) onToggleCollapsed(result.chain)
                        if (!byChain) return@FilterChip
                        val index = rows.indexOfFirst { it is ResultRow.Header && it.result.chain == result.chain }
                        if (index >= 0) scope.launch { listState.animateScrollToItem(index) }
                    },
                    label = {
                        val exact = result.offers.size
                        Text(if (exact > 0) "${result.chain.displayName} $exact" else "${result.chain.displayName}: ${result.similar.size} ähnliche")
                    },
                )
            }
        }
        if (waiting.isNotEmpty()) {
            LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 4.dp))
            Text("Es fehlt noch: " + waiting.joinToString { it.displayName }, style = MaterialTheme.typography.bodySmall)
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
                    is ResultRow.Title -> Text(row.text, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 14.dp, bottom = 4.dp))
                    is ResultRow.More -> TextButton(onClick = { onShowAll(row.chain) }) { Text("${row.hidden} weitere anzeigen") }
                }
            }
        }
    }
}

@Composable
private fun OrderChip(order: ResultOrder, onSortBy: (ResultOrder) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        val label = when (order) {
            ResultOrder.MATCH -> "Sortieren"
            ResultOrder.PRICE -> "Preis"
            ResultOrder.UNIT_PRICE -> "Grundpreis"
        }
        FilterChip(selected = order != ResultOrder.MATCH, onClick = { open = true }, label = { Text("⇅ $label") })
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            ResultOrder.entries.forEach { choice ->
                DropdownMenuItem(
                    text = { Text((if (choice == order) "✓ " else "") + choice.label) },
                    onClick = {
                        open = false
                        onSortBy(choice)
                    },
                )
            }
        }
    }
}

/** A shop that shows nothing but offers may well sell what it doesn't show. */
private val Chain.notFoundText: String get() = if (listsOnlyOffers) "derzeit nicht im Angebot" else "online nicht gefunden"

internal fun notFoundSentence(chain: Chain): String =
    listOfNotNull(chain.notFoundText.replaceFirstChar(Char::uppercase) + ".", chain.rangeNote, PHOTO_TIP.takeIf { chain.needsPhotos }).joinToString(" ")

private const val PHOTO_TIP = "Tipp: Preis vom Foto."

/** What to know about a price that you can't simply pay today; null if you can. */
internal fun availabilityNote(chain: Chain?, scope: PriceScope?, available: Boolean, today: LocalDate = todayInVienna()): String? = when {
    scope is PriceScope.NormalPrice -> "derzeit nicht im Angebot · Normalpreis vom ${formatDay(scope.named)}" +
        mayHaveChanged(scope.named, today)
    scope is PriceScope.Seen && available -> scope.source() + mayHaveChanged(scope.day, today)
    available -> null
    chain?.listsOnlyOffers == true -> chain.notFoundText
    else -> "derzeit nicht verfügbar"
}

private fun mayHaveChanged(day: LocalDate, today: LocalDate): String =
    if (day.daysUntil(today) > NORMAL_PRICE_AGES_AFTER_DAYS) ", kann sich geändert haben" else ""

/**
 * Of HOFER's last known prices, 71 to 81 % were still right after 90 days and 57 to 71 % after 180 (its products in the
 * Heisse Preise archive). Lidl and PENNY can't be measured like this, but there's no reason to expect better.
 */
private const val NORMAL_PRICE_AGES_AFTER_DAYS = 90

internal fun todayInVienna(): LocalDate = Clock.System.todayIn(RefreshPolicy.ZONE)

@Composable
private fun ChainHeader(row: ResultRow.Header, onToggle: (Chain) -> Unit) {
    val result = row.result
    val hits = result.hits().size
    val summary = when {
        result.error != null -> "– ${result.error}"
        hits == 0 -> "· ${result.chain.notFoundText}"
        result.offers.isEmpty() -> "· ${result.chain.notFoundText}, $hits ähnliche"
        result.offers.all { it.isNormalPrice } -> "· ${result.chain.notFoundText}, " + if (hits == 1) "Normalpreis bekannt" else "$hits Normalpreise"
        result.offers.all { it.isRemembered } -> "· ${result.chain.notFoundText}, " + if (hits == 1) "Preis bekannt" else "$hits Preise bekannt"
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
                    match == null -> Text(
                        notFoundSentence(chainPrice.chain),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    else -> OfferCard(
                        match.offer,
                        note = comparisonNote(comparison, chainPrice),
                        inBasket = match.offer.product.key.asString() in inBasket,
                        onToggleBasket = onToggleBasket,
                        onCompare = null,
                    )
                }
            }
        }
    }
}

private fun comparisonNote(comparison: ProductComparison, chainPrice: ChainPrice): String? {
    val match = chainPrice.match ?: return null
    return listOfNotNull(
        when {
            comparison.chains.count { it.match != null } == 1 -> "nur hier gefunden"
            comparison.samePriceEverywhere -> "überall gleich teuer"
            chainPrice.chain in comparison.winners -> "★ am günstigsten"
            else -> null
        },
        "gleicher Barcode".takeIf { match.sameGtin && chainPrice.chain != comparison.reference.product.key.chain },
        "unsicher, bitte prüfen".takeIf { !match.certain },
        match.sizeNote,
    ).joinToString(" · ").ifEmpty { null }
}

// ---------------------------------------------------------------- whole basket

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
    val verdict = comparison.verdict()
    Text(verdict.headline, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 4.dp))
    verdict.notes.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
    Text(
        "Verglichen wird dieselbe Marke und dasselbe Produkt. Andere Packungsgrößen sind auf deine Größe umgerechnet (→). " +
            "Antippen zeigt die Produkte.",
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.padding(top = 4.dp, bottom = 4.dp),
    )
    comparison.ranked.forEach { ChainBasketRow(it, n) }
    comparison.chains.filter { it.found.isEmpty() }.forEach { chain ->
        Text(
            "${chain.chain.displayName}: " + (chain.error ?: if (chain.chain.listsOnlyOffers) "nichts davon im Angebot" else "nichts davon gefunden"),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

@Composable
private fun ChainBasketRow(chain: ChainBasket, items: Int) {
    var open by remember(chain.chain) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().clickable { open = !open }.padding(vertical = 4.dp)) {
        Row {
            Text((if (open) "▾ " else "▸ ") + chain.chain.displayName, modifier = Modifier.weight(1f))
            Text(chain.total.format(), fontWeight = FontWeight.Bold)
        }
        Text(
            buildString {
                append("${chain.found.size} von $items Produkten")
                if (chain.uncertain > 0) append(", davon ${chain.uncertain} unsicher")
                if (chain.atNormalPrice > 0) append(" · ${chain.atNormalPrice} nicht im Angebot, zum Normalpreis")
                if (chain.fromPhotos > 0) append(" · ${chain.fromPhotos} von deinen Fotos")
                if (chain.dealTotal < chain.total) append(" · mit allen Mengenaktionen ${chain.dealTotal.format()}")
                if (chain.missing.isNotEmpty()) append(" · fehlt: " + chain.missing.joinToString { it.name })
            },
            style = MaterialTheme.typography.bodySmall,
        )
        if (open) {
            chain.found.forEach { (key, match) ->
                val offer = match.offer
                val count = chain.count(key)
                Row(Modifier.padding(start = 12.dp, top = 2.dp)) {
                    Text(
                        listOfNotNull(
                            (if (count > 1) "$count × " else "") + offer.product.name,
                            offer.product.quantity?.label(),
                            offer.multiBuy?.label(),
                            "nicht im Angebot".takeIf { offer.isNormalPrice },
                            (offer.scope as? PriceScope.Seen)?.source(),
                            "unsicher".takeIf { !match.certain },
                            match.sizeNote,
                        ).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.padding(start = 8.dp))
                    Text(
                        if (match.isConverted) "${offer.price.format()} → ${match.costFor(count).format()}" else match.costFor(count).format(),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}
