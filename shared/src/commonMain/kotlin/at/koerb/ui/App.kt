package at.koerb.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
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
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import at.koerb.AppContainer
import at.koerb.MissingPermission
import at.koerb.PlatformActions
import at.koerb.data.BasketHistory
import at.koerb.data.KoerbRepository
import at.koerb.data.lineTotal
import at.koerb.history.BasketStats
import at.koerb.model.Bundesland
import at.koerb.model.Cents
import at.koerb.model.Chain
import at.koerb.model.Offer
import at.koerb.model.PriceScope
import at.koerb.model.SourceStatus
import at.koerb.refresh.RefreshPolicy
import at.koerb.scan.Match
import at.koerb.scan.ScanComparison
import coil3.ImageLoader
import coil3.compose.setSingletonImageLoaderFactory
import coil3.network.ktor3.KtorNetworkFetcherFactory
import coil3.request.crossfade
import kotlin.time.Instant
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDate
import kotlinx.datetime.daysUntil
import kotlinx.datetime.number
import kotlinx.datetime.toLocalDateTime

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
        LaunchedEffect(container.requestedTab) {
            container.requestedTab?.let { tab = it }
            container.requestedTab = null
        }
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
                Column {
                    Line()
                    NavigationBar(containerColor = MaterialTheme.colorScheme.background) {
                        Tab.entries.forEach { t ->
                            NavigationBarItem(
                                selected = tab == t,
                                onClick = { tab = t },
                                icon = { Icon(t.icon, contentDescription = null) },
                                // a little smaller where large text wouldn't fit
                                label = { Text(t.label, maxLines = 1, autoSize = TextAutoSize.StepBased(minFontSize = 9.sp, maxFontSize = MaterialTheme.typography.labelMedium.fontSize, stepSize = 0.5.sp)) },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = MaterialTheme.colorScheme.primary,
                                    selectedTextColor = MaterialTheme.colorScheme.primary,
                                    indicatorColor = Color.Transparent,
                                ),
                            )
                        }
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
            message = null
            focusManager.clearFocus() // closes the keyboard, which would cover half of the results
            model.submit()
        }
    }

    val scan = { model.scan(platform::scanBarcode) }

    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Row(Modifier.padding(top = 12.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            SearchField(model.query, onChange = { model.query = it }, onSearch = submitSearch, modifier = Modifier.weight(1f))
            Spacer(Modifier.width(4.dp))
            IconButton(onClick = scan, enabled = model.state != SearchState.Loading) { Icon(Icons.Barcode, contentDescription = "Barcode scannen") }
            IconButton(onClick = photoModel::open) { Icon(Icons.Camera, contentDescription = "Preis vom Foto lesen") }
        }
        UpdateNotice(container.updates)
        (model.hint ?: message)?.let { Quiet(it, modifier = Modifier.padding(vertical = 4.dp)) }

        when (val s = model.state) {
            SearchState.Idle -> SearchStart(onScan = scan, onPhoto = photoModel::open)
            SearchState.Loading -> LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 16.dp))
            is SearchState.Failed -> Text("Fehler: ${s.message}", modifier = Modifier.padding(top = 16.dp))
            is SearchState.Results -> SearchResults(
                s.results,
                waiting = s.waiting,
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
                onPhoto = photoModel::open,
            )
            is SearchState.Comparison -> ComparisonView(s.comparison, inBasket, toggleBasket, onBack = model::back, onPhoto = photoModel::open)
            is SearchState.Compare -> ProductComparisonView(s.comparison, inBasket, toggleBasket, onBack = model::back, onPhoto = photoModel::open)
        }
    }
}

/** One line for everything there is to type. The keyboard's search key starts the search, and so does the magnifier. */
@Composable
private fun SearchField(text: String, onChange: (String) -> Unit, onSearch: () -> Unit, modifier: Modifier) {
    TextField(
        value = text,
        onValueChange = onChange,
        modifier = modifier,
        placeholder = { Text("Produkt suchen", maxLines = 1) },
        leadingIcon = { IconButton(onClick = onSearch) { Icon(Icons.Search, contentDescription = "Suchen") } },
        trailingIcon = if (text.isEmpty()) null else ({ IconButton(onClick = { onChange("") }) { Icon(Icons.Close, contentDescription = "Suchfeld leeren") } }),
        singleLine = true,
        shape = MaterialTheme.shapes.small,
        colors = TextFieldDefaults.colors(focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { onSearch() }),
    )
}

/** Before the first search: what the two icons beside the field are for. */
@Composable
private fun SearchStart(onScan: () -> Unit, onPhoto: () -> Unit) {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(top = 12.dp)) {
        Text("Körb sucht in allen Ketten deines Bundeslands. Tippe auf einen Treffer, um seinen Preis überall zu vergleichen.", modifier = Modifier.padding(bottom = 16.dp))
        StartRow(Icons.Barcode, "Barcode scannen", "Findet das Produkt ohne Tippen.", onScan)
        StartRow(Icons.Camera, "Preis vom Foto lesen", "Für alles, was HOFER, Lidl und PENNY nur im Geschäft zeigen: vom Kassenbon oder Preisschild.", onPhoto)
        Line()
    }
}

@Composable
private fun StartRow(icon: ImageVector, title: String, text: String, onClick: () -> Unit) {
    Line()
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).padding(vertical = 14.dp)) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(end = 14.dp))
        Column {
            Text(title, style = productStyle)
            Quiet(text)
        }
    }
}

@Composable
private fun ComparisonView(comparison: ScanComparison, inBasket: Set<String>, onToggleBasket: (Offer) -> Unit, onBack: () -> Unit, onPhoto: () -> Unit) {
    LazyColumn(Modifier.fillMaxSize().padding(top = 4.dp)) {
        item(key = "reference") {
            val reference = comparison.reference
            if (reference == null) {
                BackTitle("Barcode ${comparison.gtin}", onBack, backTo = BACK_TO_HITS, below = "Steht nicht in Open Food Facts, deshalb sucht Körb nur nach der Nummer.")
            } else {
                BackTitle(fullName(reference.name, reference.brand), onBack, backTo = BACK_TO_HITS, below = listOfNotNull(reference.quantity?.label(), comparison.summary).joinToString().ifEmpty { null })
            }
        }
        comparison.chains.forEach { result ->
            val best = result.best
            val name = result.chain.displayName
            item(key = result.chain.name) {
                when {
                    result.error != null -> ShopLine(name, result.error)
                    best == null -> ShopLine(name, result.chain.notFoundText)
                    else -> OfferRow(
                        best.offer,
                        title = name,
                        notes = listOfNotNull(
                            best.offer.product.name,
                            matchNote(best, sizeKnown = comparison.reference?.quantity != null, unsure = result.unsure),
                            scopeNote(result.chain, best.offer.scope),
                        ),
                        inBasket = best.offer.product.key.asString() in inBasket,
                        onToggleBasket = onToggleBasket,
                    )
                }
            }
            items(result.alternatives.filter { it.score >= 0.2 }.take(2), key = { it.offer.product.key.asString() }) {
                OfferRow(
                    it.offer,
                    title = it.offer.product.name,
                    notes = listOf(listOfNotNull("ähnlich, bei $name", it.offer.product.quantity?.label()).joinToString()),
                    inBasket = it.offer.product.key.asString() in inBasket,
                    onToggleBasket = onToggleBasket,
                )
            }
        }
        item(key = "photo") { PhotoTip(comparison.chains.filter { it.best == null }.map { it.chain }, onPhoto) }
    }
}

private fun matchNote(match: Match, sizeKnown: Boolean, unsure: Boolean): String = listOfNotNull(
    if (match.sameGtin) "gleicher Barcode" else "Übereinstimmung ${(match.score * 100).toInt()} %",
    "unsicher, bitte prüfen".takeIf { unsure },
    match.offer.product.quantity?.takeIf { sizeKnown && !match.sameSize }?.let { "andere Größe: ${it.label()}" },
).joinToString()

// ---------------------------------------------------------------- Korb

@Composable
private fun BasketScreen(container: AppContainer, platform: PlatformActions, onRemove: (productKey: String, name: String) -> Unit) {
    val scope = rememberCoroutineScope()
    val rows by remember { container.repository.observeBasket() }.collectAsState(initial = emptyList())
    val lastRefresh by remember { container.repository.observeLastSuccessfulRefresh() }.collectAsState(initial = null)
    val history by remember { container.repository.observeBasketHistory() }.collectAsState(initial = BasketHistory.EMPTY)
    val problems by remember { container.repository.observeRefreshProblems() }.collectAsState(initial = null)
    val missing by platform.missingPermissions.collectAsState()
    val checking by container.refresher.isRunning.collectAsState()
    // "Jetzt prüfen" starts at once; if it doesn't, the phone is offline and Android waits
    var asked by remember { mutableStateOf(false) }
    var noConnection by remember { mutableStateOf(false) }
    LaunchedEffect(asked, checking) {
        noConnection = false
        if (checking) asked = false
        if (!asked) return@LaunchedEffect
        delay(3_000)
        noConnection = true
    }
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
        ScreenTitle("Korb") {
            TextButton(
                onClick = {
                    asked = true
                    platform.requestRefresh()
                },
                enabled = !checking && rows.isNotEmpty(),
            ) { Text("Jetzt prüfen") }
        }
        Quiet(lastRefresh?.let { "Zuletzt geprüft ${formatChecked(it)}" } ?: "Noch nicht geprüft. Körb prüft täglich um 07:15 oder beim ersten Öffnen am Tag.")
        if (rows.isNotEmpty() && MissingPermission.NOTIFICATIONS in missing) MissingPermissionNote(MissingPermission.NOTIFICATIONS, platform)
        if (checking) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
        if (noConnection) Quiet("Körb prüft, sobald das Handy eine Internetverbindung hat.", modifier = Modifier.padding(top = 4.dp))
        if (rows.isEmpty()) Text("Dein Korb ist leer. Füge Produkte in der Suche mit dem Plus hinzu.", modifier = Modifier.padding(top = 24.dp))

        LazyColumn(Modifier.fillMaxSize().padding(top = 12.dp), state = listState, contentPadding = PaddingValues(bottom = 16.dp)) {
            if (compareState != BasketCompareState.None) {
                item(key = "basket-compare") { BasketCompareView(compareState, onClose = compareModel::close) }
            }
            val unchecked = rows.mapNotNull { row -> problems?.reasonFor(row)?.let { chainName(row.chain) to it } }.toMap()
            if (unchecked.isNotEmpty()) item(key = "refresh-problems") { RefreshProblems(unchecked) }
            if (chainCounts.size > 1) {
                item(key = "chains") {
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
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
            if (rows.isNotEmpty()) {
                item(key = "basket-summary") {
                    val withDeals = Cents(visibleRows.filter { it.available != false }.sumOf { it.lineTotal?.value ?: 0 })
                    if (filter == null) {
                        val perChain = rows.filter { it.priceCents != null && it.available != false }.groupBy { it.chain }
                            .map { (chain, items) -> "${chainName(chain)} ${Cents(items.sumOf { it.lineTotal!!.value }).format()}" }
                        BasketSummary(history.basket, withDeals, title = "Zusammen", below = perChain.takeIf { it.size > 1 }?.joinToString())
                    } else {
                        BasketSummary(history.byChain[filter] ?: BasketStats.EMPTY, withDeals, title = chainName(filter))
                    }
                }
                if (compareState == BasketCompareState.None) {
                    item(key = "find-cheapest") {
                        Button(onClick = { compareModel.start(rows.size) }, shape = MaterialTheme.shapes.small, modifier = Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 16.dp)) {
                            Text("Günstigsten Markt finden")
                        }
                    }
                }
            }
            items(visibleRows, key = { it.productKey }) { row ->
                BasketRowView(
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
private fun RefreshProblems(reasons: Map<String, String>) {
    Column {
        Line()
        Column(Modifier.padding(vertical = 14.dp)) {
            Text("Nicht alle Preise sind aktuell", style = productStyle, color = MaterialTheme.colorScheme.error)
            reasons.forEach { (chain, reason) -> Text("$chain: $reason", style = MaterialTheme.typography.bodySmall) }
            Quiet("Diese Produkte zeigen noch den letzten bekannten Preis.")
        }
    }
}

// ---------------------------------------------------------------- Einstellungen

@Composable
private fun SettingsScreen(container: AppContainer, platform: PlatformActions) {
    val scope = rememberCoroutineScope()
    val stored by remember { container.repository.observeBundesland() }.collectAsState(initial = null)
    val bundesland = stored ?: KoerbRepository.DEFAULT_BUNDESLAND
    val missing by platform.missingPermissions.collectAsState()
    var billaStore by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { billaStore = container.repository.storeId(Chain.BILLA) }
    fun choose(b: Bundesland) {
        if (b == bundesland) return
        scope.launch {
            container.repository.setBundesland(b)
            container.forgetResults()
        }
    }

    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        item { ScreenTitle("Einstellungen") }
        item { BundeslandPicker(bundesland, onChoose = ::choose) }
        item {
            val chains = Chain.entries.filter { it.isPresentIn(bundesland) }.joinToString { chain ->
                chain.displayName + when (chain.status) {
                    SourceStatus.ACTIVE -> ""
                    SourceStatus.PLANNED -> " (bald)"
                    SourceStatus.PRESENCE_ONLY -> " (keine Online-Preise)"
                }
            }
            Quiet("Körb sucht bei $chains.", modifier = Modifier.padding(top = 8.dp, bottom = 16.dp))
        }
        // Typed in with an earlier version. BILLA's shop gives no list of stores, so there is nothing to choose from,
        // and with a number it doesn't know, it finds no products at all.
        billaStore?.let { store ->
            item(key = "billa-store") {
                SettingsSection("BILLA-Filiale $store") {
                    Quiet("Findet Körb bei BILLA nichts, liegt es wahrscheinlich an dieser Nummer.")
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                container.repository.setStoreId(Chain.BILLA, null)
                                container.forgetResults()
                                billaStore = null
                            }
                        },
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.padding(top = 8.dp),
                    ) { Text("Preise vom Online-Shop nehmen") }
                }
            }
        }
        item(key = "daily") {
            SettingsSection("Tägliche Prüfung") {
                Quiet("Körb prüft deinen Korb und deine Aktionen täglich um 07:15 oder beim ersten Öffnen am Tag.")
                MissingPermission.entries.filter { it in missing }.forEach { MissingPermissionNote(it, platform) }
            }
        }
        item(key = "updates") { UpdateSettings(container.updates, container.appVersion) }
        item { HistoryImportSettings(container, platform) }
    }
}

@Composable
internal fun SettingsSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column {
        Line()
        Column(Modifier.fillMaxWidth().padding(vertical = 16.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(bottom = 2.dp))
            content()
        }
    }
}

@Composable
private fun MissingPermissionNote(permission: MissingPermission, platform: PlatformActions) {
    Text(permission.text, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
    Link(permission.button) { platform.openSettings(permission) }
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
                    text = { Text(b.displayName) },
                    trailingIcon = if (b == selected) ({ Icon(Icons.Check, contentDescription = "ausgewählt") }) else null,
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

/** What to say about where a price applies; nothing when it's the same everywhere. */
internal fun scopeNote(chain: Chain?, scope: PriceScope?): String? = when {
    scope is PriceScope.Store || scope is PriceScope.Seen -> scope.label()
    chain == Chain.MPREIS -> "kann je Filiale abweichen"
    else -> null
}

internal fun chainName(chain: String): String = runCatching { Chain.valueOf(chain).displayName }.getOrDefault(chain)

fun formatLocal(instant: Instant): String {
    val t = instant.toLocalDateTime(RefreshPolicy.ZONE)
    fun Int.two() = toString().padStart(2, '0')
    return "${t.day.two()}.${t.month.number.two()}. ${t.hour.two()}:${t.minute.two()}"
}

/** "heute um 07:15", "gestern um 07:15", "am 12.12. um 07:15" */
internal fun formatChecked(instant: Instant, today: LocalDate = todayInVienna()): String {
    val (day, time) = formatLocal(instant).split(' ')
    val date = instant.toLocalDateTime(RefreshPolicy.ZONE).date
    return when (date.daysUntil(today)) {
        0 -> "heute"
        1 -> "gestern"
        else -> "am $day"
    } + " um $time"
}
