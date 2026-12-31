package at.koerb.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import at.koerb.ChainSearchResult
import at.koerb.compare.BasketComparison
import at.koerb.compare.ChainBasket
import at.koerb.compare.ChainPrice
import at.koerb.compare.ProductComparison
import at.koerb.compare.ResultOrder
import at.koerb.compare.cheapestFirst
import at.koerb.compare.namesOf
import at.koerb.compare.verdict
import at.koerb.model.Chain
import at.koerb.model.Offer
import at.koerb.model.PriceScope
import at.koerb.refresh.RefreshPolicy
import kotlin.time.Clock
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDate
import kotlinx.datetime.daysUntil
import kotlinx.datetime.todayIn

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
    data object Hint : ResultRow {
        override val key get() = "hint"
    }
    /** After everything else: some shops show less online than they sell. */
    data class Photo(val chains: List<Chain>) : ResultRow {
        override val key get() = "photo"
    }
}

private const val HINT = "Tippe auf einen Treffer, um seinen Preis überall zu vergleichen."

private fun ChainSearchResult.hits(): List<Offer> = offers.ifEmpty { similar }

/** Every chain's section. A collapsed one keeps showing what's already in the basket, so a choice stays visible. */
private fun sections(results: List<ChainSearchResult>, inBasket: Set<String>, collapsed: Set<Chain>, showAll: Set<Chain>): List<ResultRow> = buildList {
    if (results.any { it.hits().isNotEmpty() }) add(ResultRow.Hint)
    for (result in results) {
        val hits = result.hits()
        val chainCollapsed = result.chain in collapsed
        add(ResultRow.Header(result, chainCollapsed, hits.count { it.product.key.asString() in inBasket }))
        if (hits.isEmpty()) {
            continue
        }
        if (chainCollapsed) {
            hits.filter { it.product.key.asString() in inBasket }.forEach { add(ResultRow.Hit(it)) }
            continue
        }
        // said once for the shop instead of below each of its products
        if (result.chain == Chain.MPREIS) add(ResultRow.Note(result.chain, "Die Preise können je Filiale abweichen."))
        val visible = if (result.chain in showAll) hits else hits.take(FIRST_HITS) + hits.drop(FIRST_HITS).filter { it.product.key.asString() in inBasket }
        visible.forEach { add(ResultRow.Hit(it)) }
        if (visible.size < hits.size) add(ResultRow.More(result.chain, hits.size - visible.size))
    }
    addPhotoTip(results)
}

private fun MutableList<ResultRow>.addPhotoTip(results: List<ChainSearchResult>) {
    val without = results.filter { it.chain.needsPhotos && it.error == null && it.hits().isEmpty() }.map { it.chain }
    if (without.isNotEmpty()) add(ResultRow.Photo(without))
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
    addPhotoTip(results)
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
    onPhoto: () -> Unit,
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
            Quiet("Es fehlt noch: " + waiting.joinToString { it.displayName }, modifier = Modifier.padding(top = 4.dp))
        }
        LazyColumn(Modifier.fillMaxSize(), state = listState) {
            items(rows, key = { it.key }) { row ->
                when (row) {
                    is ResultRow.Header -> ChainHeader(row, onToggleCollapsed)
                    is ResultRow.Hit -> {
                        val product = row.offer.product
                        OfferRow(
                            row.offer,
                            title = product.name,
                            notes = listOfNotNull(
                                listOfNotNull(product.key.chain.displayName.takeIf { !byChain }, product.quantity?.label()).joinToString().ifEmpty { null },
                                scopeNote(product.key.chain.takeIf { !byChain }, row.offer.scope),
                            ),
                            inBasket = product.key.asString() in inBasket,
                            onToggleBasket = onToggleBasket,
                            onCompare = onCompare,
                        )
                    }
                    ResultRow.Hint -> Quiet(HINT, modifier = Modifier.padding(top = 8.dp, bottom = 10.dp))
                    is ResultRow.Note -> Quiet(row.text, modifier = Modifier.padding(bottom = 8.dp))
                    is ResultRow.Title -> Text(row.text, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 18.dp, bottom = 10.dp))
                    is ResultRow.Photo -> PhotoTip(row.chains, onPhoto)
                    is ResultRow.More -> Column {
                        Line()
                        Link("${row.hidden} weitere von ${row.chain.displayName} zeigen") { onShowAll(row.chain) }
                    }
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
        FilterChip(selected = order != ResultOrder.MATCH, onClick = { open = true }, label = { Text(label) }, leadingIcon = { Icon(Icons.Sort, contentDescription = null, modifier = Modifier.size(18.dp)) })
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            ResultOrder.entries.forEach { choice ->
                DropdownMenuItem(
                    text = { Text(choice.label) },
                    trailingIcon = if (choice == order) ({ Icon(Icons.Check, contentDescription = "ausgewählt") }) else null,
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
internal val Chain.notFoundText: String get() = if (listsOnlyOffers) "derzeit nicht im Angebot" else "online nicht gefunden"

/** Shops that show less online than they sell: a way to their prices, and on request the reason. */
@Composable
internal fun PhotoTip(without: List<Chain>, onPhoto: () -> Unit, explain: Boolean = true) {
    val chains = without.filter { it.needsPhotos }
    if (chains.isEmpty()) return
    Column(Modifier.padding(bottom = 16.dp)) {
        Line()
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.Center, itemVerticalAlignment = Alignment.CenterVertically) {
            Quiet("Im Geschäft gesehen?")
            Link("Preis vom Foto lesen", onClick = onPhoto)
        }
        if (explain) Explanation("Warum bei ${namesOf(chains)} etwas fehlt", rangeNotes(chains))
    }
}

private fun rangeNotes(chains: List<Chain>): String = chains.mapNotNull { it.rangeNote }.joinToString(" ")

/** What to know about a price that you can't simply pay today; null if you can. */
internal fun availabilityNote(chain: Chain?, scope: PriceScope?, available: Boolean, today: LocalDate = todayInVienna()): String? = when {
    scope is PriceScope.NormalPrice -> "derzeit nicht im Angebot, Normalpreis vom ${formatDay(scope.named)}" +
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
    if (hits == 0) return ShopLine(result.chain.displayName, result.error ?: result.chain.notFoundText)
    val summary = when {
        // open, each product says it itself
        !row.collapsed && result.offers.isNotEmpty() -> "$hits Treffer"
        result.offers.isEmpty() -> "${result.chain.notFoundText}, $hits ähnliche"
        result.offers.all { it.isNormalPrice } -> "${result.chain.notFoundText}, " + if (hits == 1) "Normalpreis bekannt" else "$hits Normalpreise"
        result.offers.all { it.isRemembered } -> "${result.chain.notFoundText}, " + if (hits == 1) "Preis bekannt" else "$hits Preise bekannt"
        else -> "$hits Treffer"
    }
    Column {
        Line()
        Row(
            Modifier.fillMaxWidth().clickable(onClickLabel = if (row.collapsed) "Aufklappen" else "Zuklappen") { onToggle(result.chain) }.padding(top = 18.dp, bottom = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(result.chain.displayName, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Quiet(
                listOfNotNull(result.error, summary, "${row.selected} im Korb".takeIf { row.selected > 0 }).joinToString(),
                modifier = Modifier.weight(1f).padding(top = 2.dp),
                textAlign = TextAlign.End,
            )
            Icon(if (row.collapsed) Icons.Down else Icons.Up, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(22.dp))
        }
    }
}

// ---------------------------------------------------------------- one product in every chain

internal const val BACK_TO_HITS = "Zurück zu den Treffern"

@Composable
internal fun ProductComparisonView(
    comparison: ProductComparison,
    inBasket: Set<String>,
    onToggleBasket: (Offer) -> Unit,
    onBack: () -> Unit,
    onPhoto: () -> Unit,
) {
    val reference = comparison.reference.product
    val without = comparison.chains.filter { it.match == null && it.error == null }.map { it.chain }.filter { it.needsPhotos }
    LazyColumn(Modifier.fillMaxSize().padding(top = 4.dp)) {
        item(key = "reference") {
            BackTitle(fullName(reference), onBack, backTo = BACK_TO_HITS, below = listOfNotNull(reference.quantity?.label(), comparison.summary).joinToString().ifEmpty { null })
        }
        items(comparison.chains, key = { it.chain.name }) { chainPrice ->
            val match = chainPrice.match
            val name = chainPrice.chain.displayName
            when {
                chainPrice.error != null -> ShopLine(name, chainPrice.error)
                match == null -> ShopLine(name, chainPrice.chain.notFoundText)
                else -> OfferRow(
                    match.offer,
                    title = name,
                    notes = listOfNotNull(match.offer.product.name, comparisonNote(comparison, chainPrice), scopeNote(chainPrice.chain, match.offer.scope)),
                    inBasket = match.offer.product.key.asString() in inBasket,
                    onToggleBasket = onToggleBasket,
                )
            }
        }
        item(key = "photo") { PhotoTip(without, onPhoto, explain = false) }
        item(key = "explanation") {
            Column(Modifier.padding(bottom = 16.dp)) {
                if (without.isEmpty()) Line()
                Explanation(
                    "So vergleicht Körb",
                    "Körb sucht dieselbe Marke und dasselbe Produkt in jeder Kette und stellt das günstigste nach oben. Mengenaktionen " +
                        "(1+1, ab 2 Stk.) sind eingerechnet. Ohne Barcode vergleicht Körb die Namen, unsichere Treffer sind markiert. " + rangeNotes(without),
                )
            }
        }
    }
}

private fun comparisonNote(comparison: ProductComparison, chainPrice: ChainPrice): String? {
    val match = chainPrice.match ?: return null
    return listOfNotNull(
        "gleicher Barcode".takeIf { match.sameGtin && chainPrice.chain != comparison.reference.product.key.chain },
        "unsicher, bitte prüfen".takeIf { !match.certain },
        match.sizeNote?.let { note -> listOfNotNull(note, match.offer.product.quantity?.label()).joinToString(": ") },
    ).joinToString().ifEmpty { null }
}

// ---------------------------------------------------------------- whole basket

/** The answer to "Günstigsten Markt finden": where, for how much, and what the other chains ask. */
@Composable
internal fun BasketCompareView(state: BasketCompareState, onClose: () -> Unit) {
    if (state == BasketCompareState.None) return
    Column(Modifier.fillMaxWidth().padding(bottom = 16.dp)) {
        HorizontalDivider(thickness = 2.dp, color = MaterialTheme.colorScheme.onSurface)
        Row(verticalAlignment = Alignment.CenterVertically) {
            val best = (state as? BasketCompareState.Done)?.comparison?.verdict()?.best
            Quiet(if (best?.compared == true) "Alles zusammen am günstigsten" else "Günstigster Markt für deinen Korb", modifier = Modifier.weight(1f).heightIn(min = 48.dp).wrapContentHeight())
            if (state !is BasketCompareState.Running) IconButton(onClick = onClose) { Icon(Icons.Close, contentDescription = "Vergleich schließen") }
        }
        when (state) {
            BasketCompareState.None -> Unit
            is BasketCompareState.Running -> {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text("${state.done} von ${state.total} Produkten verglichen", modifier = Modifier.padding(top = 8.dp))
                Quiet("Körb fragt jede Kette höchstens einmal pro Sekunde.")
            }
            is BasketCompareState.Failed -> Text("Fehler: ${state.message}")
            is BasketCompareState.Done -> BasketCompareResult(state.comparison)
        }
    }
}

@Composable
private fun BasketCompareResult(comparison: BasketComparison) {
    val n = comparison.items.size
    val verdict = comparison.verdict()
    val best = verdict.best
    if (best == null) {
        Text(verdict.headline, style = MaterialTheme.typography.titleMedium)
    } else {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(best.names, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
            PriceTag(best.total.format(), MaterialTheme.typography.headlineSmall, offer = best.compared)
        }
        Quiet("für ${best.items}")
    }
    verdict.notes.forEach { Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp)) }
    Column(Modifier.padding(top = 14.dp)) {
        comparison.ranked.forEach { ChainBasketRow(it, n) }
        comparison.chains.filter { it.found.isEmpty() }.forEach { chain ->
            ShopLine(chain.chain.displayName, chain.error ?: if (chain.chain.listsOnlyOffers) "nichts davon im Angebot" else "nichts davon gefunden")
        }
        Line()
        Explanation(
            "So vergleicht Körb",
            "Körb vergleicht dieselbe Marke und dasselbe Produkt. Andere Packungsgrößen sind auf deine Größe umgerechnet (→). " +
                "Tippe auf eine Kette, um ihre Produkte zu sehen.",
        )
    }
}

@Composable
private fun ChainBasketRow(chain: ChainBasket, items: Int) {
    var open by remember(chain.chain) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().clickable(onClickLabel = if (open) "Weniger zeigen" else "Produkte zeigen") { open = !open }) {
        Line()
        Row(Modifier.padding(vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f)) {
                Text(chain.chain.displayName, style = productStyle)
                Quiet("${chain.found.size} von $items Produkten" + if (chain.uncertain > 0) ", davon ${chain.uncertain} unsicher" else "")
                if (chain.missing.isNotEmpty()) Quiet("Es fehlt: " + chain.missing.joinToString { it.name })
                if (chain.atNormalPrice > 0) Quiet("${chain.atNormalPrice} nicht im Angebot, zum Normalpreis")
                if (chain.fromPhotos > 0) Quiet("${chain.fromPhotos} von deinen Fotos")
                if (chain.dealTotal < chain.total) Quiet("Mit allen Mengenaktionen ${chain.dealTotal.format()}")
            }
            Text(chain.total.format(), style = priceStyle)
            Icon(if (open) Icons.Up else Icons.Down, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 2.dp).size(22.dp))
        }
        if (open) {
            chain.found.forEach { (key, match) ->
                val offer = match.offer
                val count = chain.count(key)
                Row(Modifier.padding(start = 16.dp, bottom = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text((if (count > 1) "$count × " else "") + offer.product.name, style = MaterialTheme.typography.bodySmall)
                        val facts = listOfNotNull(
                            offer.product.quantity?.label(),
                            offer.multiBuy?.label(),
                            "nicht im Angebot".takeIf { offer.isNormalPrice },
                            (offer.scope as? PriceScope.Seen)?.source(),
                            "unsicher".takeIf { !match.certain },
                            match.sizeNote,
                        )
                        if (facts.isNotEmpty()) Quiet(facts.joinToString())
                    }
                    Text(
                        if (match.isConverted) "${offer.price.format()} → ${match.costFor(count).format()}" else match.costFor(count).format(),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}
