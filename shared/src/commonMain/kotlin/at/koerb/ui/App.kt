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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import at.koerb.AppContainer
import at.koerb.ChainSearchResult
import at.koerb.PlatformActions
import at.koerb.compare.ProductComparison
import at.koerb.data.BasketHistory
import at.koerb.data.BasketRow
import at.koerb.data.HistorySource
import at.koerb.history.BasketStats
import at.koerb.history.PriceStats
import at.koerb.data.KoerbRepository
import at.koerb.model.BaseUnit
import at.koerb.model.Bundesland
import at.koerb.model.Cents
import at.koerb.model.Chain
import at.koerb.model.Offer
import at.koerb.model.PriceScope
import at.koerb.model.Quantity
import at.koerb.model.SourceStatus
import at.koerb.refresh.RefreshPolicy
import at.koerb.scan.Match
import at.koerb.scan.ScanComparison
import kotlinx.coroutines.launch
import kotlinx.datetime.number
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

// Phase 0 skeleton UI: functional but plain. Phase 2 (Sonnet) turns this into the real app — see PLAN.md §8.

private enum class Tab(val label: String, val icon: String) {
    SEARCH("Suche", "🔍"),
    BASKET("Korb", "🧺"),
    SETTINGS("Einstellungen", "⚙️"),
}

@Composable
fun App(container: AppContainer, platform: PlatformActions) {
    MaterialTheme {
        var tab by remember { mutableStateOf(Tab.SEARCH) }
        Scaffold(
            bottomBar = {
                NavigationBar {
                    Tab.entries.forEach { t ->
                        NavigationBarItem(
                            selected = tab == t,
                            onClick = { tab = t },
                            icon = { Text(t.icon) },
                            label = { Text(t.label) },
                        )
                    }
                }
            },
        ) { padding ->
            Box(Modifier.padding(padding).fillMaxSize()) {
                when (tab) {
                    Tab.SEARCH -> SearchScreen(container, platform)
                    Tab.BASKET -> BasketScreen(container, platform)
                    Tab.SETTINGS -> SettingsScreen(container, platform)
                }
            }
        }
    }
}

// ---------------------------------------------------------------- Suche + Scan

private sealed interface SearchState {
    data object Idle : SearchState
    data object Loading : SearchState
    data class Results(val results: List<ChainSearchResult>) : SearchState
    data class Comparison(val comparison: ScanComparison) : SearchState
    data class Compare(val comparison: ProductComparison) : SearchState
    data class Failed(val message: String) : SearchState
}

@Composable
private fun SearchScreen(container: AppContainer, platform: PlatformActions) {
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    var query by remember { mutableStateOf("") }
    var state by remember { mutableStateOf<SearchState>(SearchState.Idle) }
    var message by remember { mutableStateOf<String?>(null) }
    var lastResults by remember { mutableStateOf<SearchState.Results?>(null) }
    var collapsed by remember { mutableStateOf(emptySet<Chain>()) }
    var showAll by remember { mutableStateOf(emptySet<Chain>()) }
    // A new search gets a new list state and so starts at the top. Don't call scrollToItem while loading: it waits
    // for the list to be laid out, which only happens after loading, so the search would never finish.
    var listState by remember { mutableStateOf(LazyListState()) }
    val basket by remember { container.repository.observeBasket() }.collectAsState(initial = emptyList())
    val inBasket = remember(basket) { basket.mapTo(HashSet()) { it.productKey } }

    fun run(block: suspend () -> SearchState) {
        scope.launch {
            state = SearchState.Loading
            state = try {
                block()
            } catch (e: Exception) {
                if (e is kotlin.coroutines.cancellation.CancellationException) throw e
                SearchState.Failed(e.message ?: "Fehler")
            }
        }
    }
    val toggleBasket: (Offer) -> Unit = { offer ->
        scope.launch {
            val key = offer.product.key.asString()
            if (key in inBasket) {
                container.repository.removeFromBasket(key)
                message = "Aus dem Korb: ${offer.product.name}"
            } else {
                container.repository.addToBasket(offer)
                message = "Im Korb: ${offer.product.name}"
                platform.requestHistoryImport()
            }
        }
    }
    val canSearch = query.isNotBlank() && state != SearchState.Loading
    val submitSearch: () -> Unit = {
        if (canSearch) {
            focusManager.clearFocus() // closes the keyboard, which would cover half of the results
            collapsed = emptySet()
            showAll = emptySet()
            run {
                SearchState.Results(container.search.search(query.trim())).also {
                    lastResults = it
                    listState = LazyListState()
                }
            }
        }
    }
    val compareOffer: (Offer) -> Unit = { offer -> run { SearchState.Compare(container.compare.compare(offer)) } }

    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Row(Modifier.padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.weight(1f),
                label = { Text("Produkt suchen") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { submitSearch() }),
            )
            Spacer(Modifier.width(8.dp))
            Button(
                onClick = submitSearch,
                enabled = canSearch,
            ) { Text("Suchen") }
        }
        OutlinedButton(
            onClick = {
                scope.launch {
                    val code = platform.scanBarcode() ?: return@launch
                    run { SearchState.Comparison(container.scanCompare.compare(code)) }
                }
            },
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            enabled = state != SearchState.Loading,
        ) { Text("📷 Barcode scannen & Preise vergleichen") }
        message?.let { Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp)) }

        when (val s = state) {
            SearchState.Idle -> Text(
                "Suche ein Produkt oder scanne einen Barcode. Gesucht wird in allen Ketten deines Bundeslands. " +
                    "Tippe auf ein Produkt, um seinen Preis in allen Ketten zu vergleichen.",
                modifier = Modifier.padding(top = 16.dp),
            )
            SearchState.Loading -> LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 16.dp))
            is SearchState.Failed -> Text("Fehler: ${s.message}", modifier = Modifier.padding(top = 16.dp))
            is SearchState.Results -> SearchResults(
                s.results,
                inBasket = inBasket,
                collapsed = collapsed,
                onToggleCollapsed = { chain -> collapsed = if (chain in collapsed) collapsed - chain else collapsed + chain },
                showAll = showAll,
                onShowAll = { chain -> showAll = showAll + chain },
                listState = listState,
                onToggleBasket = toggleBasket,
                onCompare = compareOffer,
            )
            is SearchState.Comparison -> ComparisonView(s.comparison, inBasket, toggleBasket)
            is SearchState.Compare -> ProductComparisonView(s.comparison, inBasket, toggleBasket, onBack = {
                state = lastResults ?: SearchState.Idle
            })
        }
    }
}

@Composable
private fun ComparisonView(comparison: ScanComparison, inBasket: Set<String>, onToggleBasket: (Offer) -> Unit) {
    val cheapest = comparison.cheapest
    LazyColumn(Modifier.fillMaxSize().padding(top = 8.dp)) {
        item(key = "reference") {
            val ref = comparison.reference
            Text(
                ref?.let { listOfNotNull(it.brand, it.name, it.quantity?.label()).joinToString(" · ") }
                    ?: "Barcode ${comparison.gtin} – nicht in Open Food Facts, Suche nach Barcode",
                style = MaterialTheme.typography.titleMedium,
            )
        }
        items(comparison.chains, key = { it.chain.name }) { chainResult ->
            Column(Modifier.padding(top = 12.dp)) {
                Text(chainResult.chain.displayName, style = MaterialTheme.typography.titleSmall)
                val best = chainResult.best
                when {
                    chainResult.error != null -> Text(chainResult.error, style = MaterialTheme.typography.bodySmall)
                    best == null -> Text("Kein passendes Produkt gefunden", style = MaterialTheme.typography.bodySmall)
                    else -> OfferCard(
                        best.offer,
                        note = matchNote(best, chainResult === cheapest, sizeKnown = comparison.reference?.quantity != null),
                        inBasket = best.offer.product.key.asString() in inBasket,
                        onToggleBasket = onToggleBasket,
                    )
                }
                chainResult.alternatives.filter { it.score >= 0.2 }.take(2).forEach {
                    OfferCard(it.offer, note = "ähnlich", inBasket = it.offer.product.key.asString() in inBasket, onToggleBasket = onToggleBasket)
                }
            }
        }
    }
}

private fun matchNote(match: Match, cheapest: Boolean, sizeKnown: Boolean): String = buildString {
    if (cheapest) append("★ am günstigsten · ")
    append(if (match.sameGtin) "gleicher Barcode" else "Übereinstimmung ${(match.score * 100).toInt()} %")
    if (sizeKnown && !match.sameSize && match.offer.product.quantity != null) append(" · andere Größe")
}

/** A chain's offer. Tapping it compares its price in every chain when [onCompare] is given. */
@Composable
internal fun OfferCard(
    offer: Offer,
    note: String?,
    inBasket: Boolean = false,
    onToggleBasket: ((Offer) -> Unit)? = null,
    onCompare: ((Offer) -> Unit)? = null,
) {
    Card(Modifier.fillMaxWidth().padding(vertical = 4.dp).let { if (onCompare != null) it.clickable { onCompare(offer) } else it }) {
        Column(Modifier.padding(start = 12.dp, end = 12.dp, top = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(offer.product.name, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    listOfNotNull(offer.product.key.chain.displayName, offer.product.quantity?.label(), offer.scope.label(), note).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                )
                if (offer.isPromo || offer.promoText != null) {
                    Text(
                        listOfNotNull(offer.promoText, offer.regularPrice?.let { "statt ${it.format()}" }).joinToString(" "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                if (!offer.available) Text("derzeit nicht verfügbar", style = MaterialTheme.typography.bodySmall)
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(offer.price.format(), style = MaterialTheme.typography.titleMedium)
                offer.unitPrice?.let { Text(it.format(), style = MaterialTheme.typography.bodySmall) }
                offer.multiBuy?.let { deal ->
                    Text(
                        "${deal.pricePerItem.format()}/Stk. ab ${deal.quantity}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (onCompare != null) TextButton(onClick = { onCompare(offer) }) { Text("Preise vergleichen") }
            Spacer(Modifier.weight(1f))
            if (onToggleBasket != null) {
                TextButton(onClick = { onToggleBasket(offer) }) { Text(if (inBasket) "✓ Im Korb" else "+ Korb") }
            }
        }
        }
    }
}

// ---------------------------------------------------------------- Korb

@Composable
private fun BasketScreen(container: AppContainer, platform: PlatformActions) {
    val scope = rememberCoroutineScope()
    val rows by remember { container.repository.observeBasket() }.collectAsState(initial = emptyList())
    val lastRefresh by remember { container.repository.observeLastSuccessfulRefresh() }.collectAsState(initial = null)
    val history by remember { container.repository.observeBasketHistory() }.collectAsState(initial = BasketHistory.EMPTY)
    var compareState by remember { mutableStateOf<BasketCompareState>(BasketCompareState.None) }
    var chosenChain by remember { mutableStateOf<String?>(null) }
    val chainCounts = remember(rows) { rows.groupingBy { it.chain }.eachCount() }
    // back to the whole basket when the chosen chain's last item is gone
    val filter = chosenChain?.takeIf { it in chainCounts && chainCounts.size > 1 }
    val visibleRows = if (filter == null) rows else rows.filter { it.chain == filter }

    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Row(Modifier.fillMaxWidth().padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Zuletzt geprüft: " + (lastRefresh?.let(::formatLocal) ?: "noch nie"),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall,
            )
            Button(onClick = platform::requestRefresh) { Text("Jetzt prüfen") }
        }
        Text("Automatisch täglich um 07:15 oder beim ersten Öffnen am Tag.", style = MaterialTheme.typography.bodySmall)

        if (rows.isEmpty()) {
            Text("Dein Korb ist leer. Füge Produkte über Suche oder Scan hinzu.", modifier = Modifier.padding(top = 24.dp))
        } else {
            val totals = rows.filter { it.priceCents != null && it.available != false }
                .groupBy { it.chain }
                .map { (chain, items) -> "${chainName(chain)} ${Cents(items.sumOf { it.priceCents!! }).format()} (${items.size})" }
            Text("Summe je Kette: " + totals.joinToString(" · "), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
            OutlinedButton(
                onClick = {
                    scope.launch {
                        compareState = BasketCompareState.Running(0, rows.size)
                        compareState = try {
                            val offers = container.repository.basketSnapshot().mapNotNull { it.currentOffer() }
                            BasketCompareState.Done(
                                container.compare.compareBasket(offers) { done, total -> compareState = BasketCompareState.Running(done, total) },
                            )
                        } catch (e: Exception) {
                            if (e is kotlin.coroutines.cancellation.CancellationException) throw e
                            BasketCompareState.Failed(e.message ?: "Fehler")
                        }
                    }
                },
                enabled = compareState !is BasketCompareState.Running,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            ) { Text("🏆 Günstigsten Markt für den Korb finden") }
            if (compareState is BasketCompareState.Running) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 4.dp))
            if (chainCounts.size > 1) {
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(selected = filter == null, onClick = { chosenChain = null }, label = { Text("Alle ${rows.size}") })
                    chainCounts.forEach { (chain, count) ->
                        FilterChip(
                            selected = filter == chain,
                            onClick = { chosenChain = if (filter == chain) null else chain },
                            label = { Text("${chainName(chain)} $count") },
                        )
                    }
                }
            }
        }
        LazyColumn(Modifier.fillMaxSize().padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (compareState != BasketCompareState.None) {
                item(key = "basket-compare") { BasketCompareCard(compareState, onClose = { compareState = BasketCompareState.None }) }
            }
            if (rows.isNotEmpty()) {
                item(key = "basket-summary") {
                    if (filter == null) BasketSummaryCard(history.basket) else BasketSummaryCard(history.byChain[filter] ?: BasketStats.EMPTY, title = chainName(filter))
                }
            }
            items(visibleRows, key = { it.productKey }) { row ->
                BasketRowCard(
                    row,
                    stats = history.items[row.productKey],
                    source = history.sources[row.productKey],
                    onRemove = { scope.launch { container.repository.removeFromBasket(row.productKey) } },
                )
            }
        }
    }
}

@Composable
private fun BasketRowCard(row: BasketRow, stats: PriceStats?, source: HistorySource?, onRemove: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(row.name, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    val quantity = row.quantityAmount?.let { amount ->
                        row.quantityUnit?.let { unit -> runCatching { Quantity(amount, BaseUnit.valueOf(unit)).label() }.getOrNull() }
                    }
                    Text(
                        listOfNotNull(chainName(row.chain), quantity, row.scope?.let { PriceScope.parse(it).label() }).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    row.promoText?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary) }
                    if (row.available == false) Text("derzeit nicht verfügbar", style = MaterialTheme.typography.bodySmall)
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text(row.priceCents?.let { Cents(it).format() } ?: "–", style = MaterialTheme.typography.titleMedium)
                    row.regularPriceCents?.let { Text("statt ${Cents(it).format()}", style = MaterialTheme.typography.bodySmall) }
                    TextButton(onClick = onRemove) { Text("Entfernen") }
                }
            }
            stats?.let { ItemHistory(it) }
            source?.let { HistorySourceNote(it) }
        }
    }
}

// ---------------------------------------------------------------- Einstellungen

@Composable
private fun SettingsScreen(container: AppContainer, platform: PlatformActions) {
    val scope = rememberCoroutineScope()
    val stored by remember { container.repository.observeBundesland() }.collectAsState(initial = null)
    val bundesland = stored ?: KoerbRepository.DEFAULT_BUNDESLAND
    var billaStore by remember { mutableStateOf("") }
    var saved by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { billaStore = container.repository.storeId(Chain.BILLA).orEmpty() }

    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        item { Text("Bundesland", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 12.dp)) }
        items(Bundesland.entries) { b ->
            Row(
                Modifier.fillMaxWidth().clickable { scope.launch { container.repository.setBundesland(b) } },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = bundesland == b, onClick = { scope.launch { container.repository.setBundesland(b) } })
                Text(b.displayName)
            }
        }
        item {
            val chains = Chain.entries.filter { it.isPresentIn(bundesland) }.joinToString { chain ->
                chain.displayName + when (chain.status) {
                    SourceStatus.ACTIVE -> ""
                    SourceStatus.PLANNED -> " (bald)"
                    SourceStatus.PRESENCE_ONLY -> " (keine Online-Preise)"
                }
            }
            Text("Ketten in ${bundesland.displayName}: $chains", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
        }
        item {
            Column(Modifier.padding(top = 16.dp)) {
                Text("BILLA-Filiale", style = MaterialTheme.typography.titleMedium)
                OutlinedTextField(
                    value = billaStore,
                    onValueChange = { billaStore = it; saved = false },
                    label = { Text("Store-ID, leer = Online-Shop-Preis") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(
                    onClick = { scope.launch { container.repository.setStoreId(Chain.BILLA, billaStore); saved = true } },
                    modifier = Modifier.padding(top = 8.dp),
                ) { Text(if (saved) "Gespeichert" else "Speichern") }
                Text("Filialauswahl nach Bundesland kommt in Phase 2.", style = MaterialTheme.typography.bodySmall)
            }
        }
        item { HistoryImportSettings(container, platform) }
    }
}

// ---------------------------------------------------------------- helpers

private fun chainName(chain: String): String = runCatching { Chain.valueOf(chain).displayName }.getOrDefault(chain)

fun formatLocal(instant: Instant): String {
    val t = instant.toLocalDateTime(RefreshPolicy.ZONE)
    fun Int.two() = toString().padStart(2, '0')
    return "${t.day.two()}.${t.month.number.two()}. ${t.hour.two()}:${t.minute.two()}"
}
