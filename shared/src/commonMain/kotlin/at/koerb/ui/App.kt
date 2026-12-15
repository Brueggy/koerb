package at.koerb.ui

import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import at.koerb.AppContainer
import at.koerb.ChainSearchResult
import at.koerb.PlatformActions
import at.koerb.data.BasketHistory
import at.koerb.data.BasketRow
import at.koerb.data.HistorySource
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
    data class Failed(val message: String) : SearchState
}

@Composable
private fun SearchScreen(container: AppContainer, platform: PlatformActions) {
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var state by remember { mutableStateOf<SearchState>(SearchState.Idle) }
    var message by remember { mutableStateOf<String?>(null) }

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
    val addToBasket: (Offer) -> Unit = { offer ->
        scope.launch {
            container.repository.addToBasket(offer)
            message = "Im Korb: ${offer.product.name}"
            platform.requestHistoryImport()
        }
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Row(Modifier.padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.weight(1f),
                label = { Text("Produkt suchen") },
                singleLine = true,
            )
            Spacer(Modifier.width(8.dp))
            Button(
                onClick = { run { SearchState.Results(container.search.search(query.trim())) } },
                enabled = query.isNotBlank() && state != SearchState.Loading,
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
                "Suche ein Produkt oder scanne einen Barcode. Gesucht wird in allen Ketten deines Bundeslands.",
                modifier = Modifier.padding(top = 16.dp),
            )
            SearchState.Loading -> LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 16.dp))
            is SearchState.Failed -> Text("Fehler: ${s.message}", modifier = Modifier.padding(top = 16.dp))
            is SearchState.Results -> SearchResults(s.results, addToBasket)
            is SearchState.Comparison -> ComparisonView(s.comparison, addToBasket)
        }
    }
}

@Composable
private fun SearchResults(results: List<ChainSearchResult>, onAdd: (Offer) -> Unit) {
    LazyColumn(Modifier.fillMaxSize().padding(top = 8.dp)) {
        results.forEach { result ->
            item(key = "header-${result.chain.name}") {
                val suffix = result.error?.let { " – $it" } ?: " (${result.offers.size})"
                Text(result.chain.displayName + suffix, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 12.dp))
            }
            items(result.offers, key = { it.product.key.asString() }) { offer -> OfferCard(offer, note = null, onAdd = onAdd) }
        }
    }
}

@Composable
private fun ComparisonView(comparison: ScanComparison, onAdd: (Offer) -> Unit) {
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
                        onAdd = onAdd,
                    )
                }
                chainResult.alternatives.filter { it.score >= 0.2 }.take(2).forEach { OfferCard(it.offer, note = "ähnlich", onAdd = onAdd) }
            }
        }
    }
}

private fun matchNote(match: Match, cheapest: Boolean, sizeKnown: Boolean): String = buildString {
    if (cheapest) append("★ am günstigsten · ")
    append(if (match.sameGtin) "gleicher Barcode" else "Übereinstimmung ${(match.score * 100).toInt()} %")
    if (sizeKnown && !match.sameSize && match.offer.product.quantity != null) append(" · andere Größe")
}

@Composable
private fun OfferCard(offer: Offer, note: String?, onAdd: ((Offer) -> Unit)?) {
    Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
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
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(offer.price.format(), style = MaterialTheme.typography.titleMedium)
                offer.unitPrice?.let { Text(it.format(), style = MaterialTheme.typography.bodySmall) }
                if (onAdd != null) TextButton(onClick = { onAdd(offer) }) { Text("+ Korb") }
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
        }
        LazyColumn(Modifier.fillMaxSize().padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (rows.isNotEmpty()) item(key = "basket-summary") { BasketSummaryCard(history.basket) }
            items(rows, key = { it.productKey }) { row ->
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
