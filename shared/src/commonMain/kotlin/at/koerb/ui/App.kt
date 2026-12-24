package at.koerb.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import at.koerb.AppContainer
import at.koerb.PlatformActions
import at.koerb.data.BasketHistory
import at.koerb.data.lineTotal
import at.koerb.history.BasketStats
import at.koerb.data.KoerbRepository
import at.koerb.model.Bundesland
import at.koerb.model.Cents
import at.koerb.model.Chain
import at.koerb.model.Offer
import at.koerb.model.SourceStatus
import at.koerb.refresh.RefreshPolicy
import at.koerb.scan.Match
import at.koerb.scan.ScanComparison
import coil3.ImageLoader
import coil3.compose.setSingletonImageLoaderFactory
import coil3.network.ktor3.KtorNetworkFetcherFactory
import coil3.request.crossfade
import kotlinx.coroutines.launch
import kotlinx.datetime.number
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

// Phase 0 skeleton UI: functional but plain. Phase 2 (Sonnet) turns this into the real app — see PLAN.md §8.

private enum class Tab(val label: String, val icon: String) {
    SEARCH("Suche", "🔍"),
    BASKET("Korb", "🧺"),
    SALES("Aktionen", "🏷️"),
    SETTINGS("Einstellungen", "⚙️"),
}

@Composable
fun App(container: AppContainer, platform: PlatformActions) {
    setSingletonImageLoaderFactory { context ->
        ImageLoader.Builder(context)
            .components { add(KtorNetworkFetcherFactory(httpClient = { container.imageClient })) }
            .crossfade(true)
            .build()
    }
    KoerbTheme {
        var tab by rememberSaveable { mutableStateOf(Tab.SEARCH) }
        platform.BackHandler(enabled = tab != Tab.SEARCH) { tab = Tab.SEARCH }
        val scope = rememberCoroutineScope()
        val snackbar = remember { SnackbarHostState() }
        // up here, so that "Rückgängig" stays while the user switches tabs
        val remove: (String, String) -> Unit = { productKey, name ->
            scope.launch {
                val removed = container.repository.removeFromBasket(productKey) ?: return@launch
                snackbar.currentSnackbarData?.dismiss()
                val answer = snackbar.showSnackbar("Aus dem Korb: $name", actionLabel = "Rückgängig", duration = SnackbarDuration.Long)
                if (answer == SnackbarResult.ActionPerformed) container.repository.restoreToBasket(removed)
            }
        }
        Scaffold(
            snackbarHost = { SnackbarHost(snackbar) },
            bottomBar = {
                NavigationBar {
                    Tab.entries.forEach { t ->
                        NavigationBarItem(
                            selected = tab == t,
                            onClick = { tab = t },
                            icon = { Text(t.icon) },
                            label = { Text(t.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        )
                    }
                }
            },
        ) { padding ->
            Box(Modifier.padding(padding).fillMaxSize()) {
                when (tab) {
                    Tab.SEARCH -> SearchScreen(container, platform, remove)
                    Tab.BASKET -> BasketScreen(container, platform, remove)
                    Tab.SALES -> SalesScreen(container, platform, remove)
                    Tab.SETTINGS -> SettingsScreen(container, platform)
                }
            }
        }
    }
}

// ---------------------------------------------------------------- Suche + Scan

@Composable
private fun SearchScreen(container: AppContainer, platform: PlatformActions, onRemove: (productKey: String, name: String) -> Unit) {
    val photoModel = container.photoModel
    platform.BackHandler(enabled = photoModel.isOpen, onBack = photoModel::back)
    if (photoModel.isOpen) return PhotoPricesScreen(container, platform)

    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    val model = container.searchModel
    var message by remember { mutableStateOf<String?>(null) }
    val basket by remember { container.repository.observeBasket() }.collectAsState(initial = emptyList())
    val inBasket = remember(basket) { basket.mapTo(HashSet()) { it.productKey } }
    platform.BackHandler(enabled = model.canGoBack, onBack = model::back)

    val toggleBasket: (Offer) -> Unit = { offer ->
        val key = offer.product.key.asString()
        if (key in inBasket) {
            message = null
            onRemove(key, offer.product.name)
        } else {
            scope.launch {
                container.repository.addToBasket(offer)
                message = "Im Korb: ${offer.product.name}"
                platform.requestHistoryImport()
            }
        }
    }
    val submitSearch: () -> Unit = {
        if (model.canSearch) {
            focusManager.clearFocus() // closes the keyboard, which would cover half of the results
            model.submit()
        }
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Row(Modifier.padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = model.query,
                onValueChange = { model.query = it },
                modifier = Modifier.weight(1f),
                label = { Text("Produkt suchen") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { submitSearch() }),
            )
            Spacer(Modifier.width(8.dp))
            Button(
                onClick = submitSearch,
                enabled = model.canSearch,
            ) { Text("Suchen") }
        }
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = {
                    scope.launch {
                        val code = platform.scanBarcode() ?: return@launch
                        model.scanned(code)
                    }
                },
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(horizontal = 8.dp),
                enabled = model.state != SearchState.Loading,
            ) { Text("📷 Barcode scannen", textAlign = TextAlign.Center) }
            OutlinedButton(
                onClick = photoModel::open,
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(horizontal = 8.dp),
            ) { Text("🧾 Preis vom Foto", textAlign = TextAlign.Center) }
        }
        message?.let { Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp)) }

        when (val s = model.state) {
            SearchState.Idle -> Text(
                "Suche ein Produkt oder scanne einen Barcode. Gesucht wird in allen Ketten deines Bundeslands. " +
                    "Tippe auf ein Produkt, um seinen Preis in allen Ketten zu vergleichen.\n\n" +
                    "Was HOFER, Lidl und PENNY nur im Geschäft zeigen, kann Körb vom Foto eines Kassenbons oder Preisschilds lesen.",
                modifier = Modifier.padding(top = 16.dp),
            )
            SearchState.Loading -> LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 16.dp))
            is SearchState.Failed -> Text("Fehler: ${s.message}", modifier = Modifier.padding(top = 16.dp))
            is SearchState.Results -> SearchResults(
                s.results,
                inBasket = inBasket,
                collapsed = model.collapsed,
                onToggleCollapsed = model::toggleCollapsed,
                showAll = model.showAll,
                onShowAll = model::showAll,
                order = model.order,
                onSortBy = model::sortBy,
                listState = model.listState,
                onToggleBasket = toggleBasket,
                onCompare = { model.compare(it) },
            )
            is SearchState.Comparison -> ComparisonView(s.comparison, inBasket, toggleBasket)
            is SearchState.Compare -> ProductComparisonView(s.comparison, inBasket, toggleBasket, onBack = model::back)
        }
    }
}

@Composable
private fun ComparisonView(comparison: ScanComparison, inBasket: Set<String>, onToggleBasket: (Offer) -> Unit) {
    val winner = comparison.winner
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
                    best == null -> Text(notFoundSentence(chainResult.chain), style = MaterialTheme.typography.bodySmall)
                    else -> OfferCard(
                        best.offer,
                        note = matchNote(best, chainResult === winner, sizeKnown = comparison.reference?.quantity != null, unsure = chainResult.unsure),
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

private fun matchNote(match: Match, cheapest: Boolean, sizeKnown: Boolean, unsure: Boolean): String = buildString {
    if (cheapest) append("★ am günstigsten · ")
    append(if (match.sameGtin) "gleicher Barcode" else "Übereinstimmung ${(match.score * 100).toInt()} %")
    if (unsure) append(" · unsicher, bitte prüfen")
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
            ProductImage(offer.product.imageUrl)
            Column(Modifier.weight(1f)) {
                Text(offer.product.name, style = MaterialTheme.typography.bodyLarge, maxLines = 3, overflow = TextOverflow.Ellipsis)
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
                availabilityNote(offer.product.key.chain, offer.scope, offer.available)?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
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
                    offer.bestUnitPrice?.let { Text(it.format(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary) }
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (onCompare != null) TextButton(onClick = { onCompare(offer) }) { Text("Preise vergleichen") } else ShopLink(offer.product.webUrl)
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
private fun BasketScreen(container: AppContainer, platform: PlatformActions, onRemove: (productKey: String, name: String) -> Unit) {
    val scope = rememberCoroutineScope()
    val rows by remember { container.repository.observeBasket() }.collectAsState(initial = emptyList())
    val lastRefresh by remember { container.repository.observeLastSuccessfulRefresh() }.collectAsState(initial = null)
    val history by remember { container.repository.observeBasketHistory() }.collectAsState(initial = BasketHistory.EMPTY)
    val problems by remember { container.repository.observeRefreshProblems() }.collectAsState(initial = null)
    val compareModel = container.basketCompareModel
    val compareState = compareModel.stateFor(rows)
    val listState = rememberLazyListState()
    // the result is the first card: show its beginning, not wherever the list was
    LaunchedEffect(compareState is BasketCompareState.Done) { if (compareState is BasketCompareState.Done) listState.scrollToItem(0) }
    var alertFor by rememberSaveable { mutableStateOf<String?>(null) }
    rows.firstOrNull { it.productKey == alertFor }?.let { row ->
        PriceAlertDialog(
            row,
            onSave = { choice ->
                scope.launch { container.repository.setAlert(row.productKey, choice) }
                alertFor = null
            },
            onDismiss = { alertFor = null },
        )
    }
    val model = container.basketModel
    val chainCounts = remember(rows) { rows.groupingBy { it.chain }.eachCount() }
    // back to the whole basket when the chosen chain's last item is gone
    val filter = model.chain?.takeIf { it in chainCounts && chainCounts.size > 1 }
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
                .map { (chain, items) -> "${chainName(chain)} ${Cents(items.sumOf { it.lineTotal!!.value }).format()} (${items.size})" }
            Text("Summe je Kette: " + totals.joinToString(" · "), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
            OutlinedButton(
                onClick = { compareModel.start(rows.size) },
                enabled = compareState !is BasketCompareState.Running,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            ) { Text("🏆 Günstigsten Markt für den Korb finden") }
            if (compareState is BasketCompareState.Running) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 4.dp))
            if (chainCounts.size > 1) {
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(selected = filter == null, onClick = { model.chain = null }, label = { Text("Alle ${rows.size}") })
                    chainCounts.forEach { (chain, count) ->
                        FilterChip(
                            selected = filter == chain,
                            onClick = { model.chain = if (filter == chain) null else chain },
                            label = { Text("${chainName(chain)} $count") },
                        )
                    }
                }
            }
        }
        LazyColumn(Modifier.fillMaxSize().padding(top = 8.dp), state = listState, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (compareState != BasketCompareState.None) {
                item(key = "basket-compare") { BasketCompareCard(compareState, onClose = compareModel::close) }
            }
            val unchecked = rows.mapNotNull { row -> problems?.reasonFor(row)?.let { chainName(row.chain) to it } }.toMap()
            if (unchecked.isNotEmpty()) item(key = "refresh-problems") { RefreshProblemsCard(unchecked) }
            if (rows.isNotEmpty()) {
                item(key = "basket-summary") {
                    val withDeals = Cents(visibleRows.filter { it.available != false }.sumOf { it.lineTotal?.value ?: 0 })
                    if (filter == null) {
                        BasketSummaryCard(history.basket, withDeals)
                    } else {
                        BasketSummaryCard(history.byChain[filter] ?: BasketStats.EMPTY, withDeals, title = chainName(filter))
                    }
                }
            }
            items(visibleRows, key = { it.productKey }) { row ->
                BasketRowCard(
                    row,
                    stats = history.items[row.productKey],
                    source = history.sources[row.productKey],
                    outdated = problems?.reasonFor(row) != null,
                    open = row.productKey in model.open,
                    onToggle = { model.toggle(row.productKey) },
                    onCount = { delta -> scope.launch { container.repository.changeCount(row.productKey, delta) } },
                    onAlert = { alertFor = row.productKey },
                    onRemove = { onRemove(row.productKey, row.name) },
                )
            }
        }
    }
}

/** Shops that didn't answer the last check, so their prices below may be old. */
@Composable
private fun RefreshProblemsCard(reasons: Map<String, String>) {
    val colors = MaterialTheme.colorScheme
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = colors.errorContainer, contentColor = colors.onErrorContainer)) {
        Column(Modifier.padding(12.dp)) {
            Text("⚠ Nicht alle Preise sind aktuell", style = MaterialTheme.typography.titleSmall)
            reasons.forEach { (chain, reason) -> Text("$chain: $reason", style = MaterialTheme.typography.bodySmall) }
            Text("Diese Produkte zeigen noch den letzten bekannten Preis.", style = MaterialTheme.typography.bodySmall)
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
    fun choose(b: Bundesland) {
        if (b == bundesland) return
        scope.launch {
            container.repository.setBundesland(b)
            container.forgetResults()
        }
    }

    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        item { BundeslandPicker(bundesland, onChoose = ::choose) }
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
                    onClick = { scope.launch { container.repository.setStoreId(Chain.BILLA, billaStore); container.forgetResults(); saved = true } },
                    modifier = Modifier.padding(top = 8.dp),
                ) { Text(if (saved) "Gespeichert" else "Speichern") }
                Text("Filialauswahl nach Bundesland kommt in Phase 2.", style = MaterialTheme.typography.bodySmall)
            }
        }
        item { HistoryImportSettings(container, platform) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BundeslandPicker(selected: Bundesland, onChoose: (Bundesland) -> Unit) {
    var open by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(expanded = open, onExpandedChange = { open = it }, modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
        OutlinedTextField(
            value = selected.displayName,
            onValueChange = {},
            readOnly = true,
            singleLine = true,
            label = { Text("Bundesland") },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = open) },
            modifier = Modifier.menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable).fillMaxWidth(),
        )
        DropdownMenu(expanded = open, onDismissRequest = { open = false }, modifier = Modifier.exposedDropdownSize()) {
            Bundesland.entries.forEach { b ->
                DropdownMenuItem(
                    text = { Text((if (b == selected) "✓ " else "") + b.displayName) },
                    onClick = {
                        open = false
                        onChoose(b)
                    },
                )
            }
        }
    }
}

// ---------------------------------------------------------------- helpers

internal fun chainName(chain: String): String = runCatching { Chain.valueOf(chain).displayName }.getOrDefault(chain)

fun formatLocal(instant: Instant): String {
    val t = instant.toLocalDateTime(RefreshPolicy.ZONE)
    fun Int.two() = toString().padStart(2, '0')
    return "${t.day.two()}.${t.month.number.two()}. ${t.hour.two()}:${t.minute.two()}"
}
