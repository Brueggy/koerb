package at.koerb.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import at.koerb.AppContainer
import at.koerb.PlatformActions
import at.koerb.data.KoerbRepository
import at.koerb.model.Bundesland
import at.koerb.model.Chain
import at.koerb.model.Offer
import at.koerb.model.SourceStatus
import at.koerb.sales.FollowedLine
import at.koerb.sales.SaleLine
import at.koerb.sales.discountPercent
import kotlinx.coroutines.launch

/** "Aktionen": everything the followed brands (BILLA Bio, SPAR Natur*pur, …) and stores have on sale. */
@Composable
internal fun SalesScreen(container: AppContainer, platform: PlatformActions, onRemove: (productKey: String, name: String) -> Unit) {
    val scope = rememberCoroutineScope()
    val model = container.salesModel
    val repository = container.repository
    val followed by remember { repository.observeFollowedLines() }.collectAsState(initial = null)
    val stored by remember { repository.observeBundesland() }.collectAsState(initial = null)
    val basket by remember { repository.observeBasket() }.collectAsState(initial = emptyList())
    val inBasket = remember(basket) { basket.mapTo(HashSet()) { it.productKey } }
    val bundesland = stored ?: KoerbRepository.DEFAULT_BUNDESLAND
    val lines = followed?.filter { it.line.chain.isPresentIn(bundesland) } ?: return
    val listed = remember(bundesland) { Chain.entries.filter { it.isPresentIn(bundesland) && container.sources[it]?.hasSalesList == true } }
    platform.BackHandler(enabled = model.choosing, onBack = model::chosen)

    if (model.choosing) {
        LineChooser(
            bundesland,
            listed,
            followed = lines.map { it.line },
            onFollow = { line, follow -> scope.launch { if (follow) repository.followLine(line) else repository.unfollowLine(line) } },
            onDone = model::chosen,
        )
        return
    }

    val filter = model.filter?.takeIf { key -> lines.size > 1 && lines.any { it.line.key == key } }
    val toggleBasket: (Offer) -> Unit = { offer ->
        val key = offer.product.key.asString()
        if (key in inBasket) {
            onRemove(key, offer.product.name)
        } else {
            scope.launch {
                repository.addToBasket(offer)
                platform.requestHistoryImport()
            }
        }
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        FlowRow(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = model::choose, enabled = model.progress == null) { Text("Auswählen") }
            if (lines.isNotEmpty()) Button(onClick = model::checkNow, enabled = model.progress == null) { Text("Jetzt prüfen") }
        }
        if (lines.isEmpty()) {
            Text(
                "Folge Marken wie BILLA Bio oder SPAR Natur*pur, oder allen Aktionen von ${namesOf(listed)}. Körb sieht einmal am Tag " +
                    "nach, zeigt hier alles, was in Aktion ist, und meldet Neues.",
                modifier = Modifier.padding(top = 16.dp),
            )
            return@Column
        }
        model.progress?.let { (done, total) ->
            LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
            Text(if (total > 0) "${minOf(done + 1, total)} von $total wird geprüft …" else "Wird geprüft …", style = MaterialTheme.typography.bodySmall)
        }
        model.message?.let { Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp)) }
        if (lines.size > 1) {
            // a product can belong to a followed brand and to a followed store
            val total = remember(lines) { lines.flatMapTo(HashSet()) { line -> line.current.map { it.offer.product.key } }.size }
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(selected = filter == null, onClick = { model.show(null) }, label = { Text("Alle $total") })
                lines.forEach { line ->
                    val key = line.line.key
                    FilterChip(
                        selected = filter == key,
                        onClick = { model.show(if (filter == key) null else key) },
                        label = { Text("${line.line.label} ${line.current.size}") },
                    )
                }
            }
        }
        LazyColumn(Modifier.fillMaxSize().padding(top = 8.dp), state = model.listState) {
            lines.filter { filter == null || it.line.key == filter }.forEach { followedLine ->
                val key = followedLine.line.key
                item(key = key) { LineHeader(followedLine) }
                // a product can belong to two followed brands, so its key alone isn't unique
                items(followedLine.current + followedLine.upcoming, key = { "$key/${it.offer.product.key.asString()}" }) { sale ->
                    val percent = sale.offer.discountPercent?.takeIf { '%' !in sale.offer.promoText.orEmpty() }
                    OfferCard(
                        sale.offer,
                        note = listOfNotNull("neu".takeIf { followedLine.isNew(sale) }, percent?.let { "−$it\u00A0%" }).joinToString(" · ").ifEmpty { null },
                        inBasket = sale.offer.product.key.asString() in inBasket,
                        onToggleBasket = toggleBasket,
                    )
                }
            }
        }
    }
}

@Composable
private fun LineHeader(followed: FollowedLine) {
    val small = MaterialTheme.typography.bodySmall
    Column(Modifier.padding(top = 12.dp, bottom = 4.dp)) {
        Text(followed.line.title, style = MaterialTheme.typography.titleMedium)
        if (followed.lastCheckedAt != null || followed.error == null) Text(followed.summary(), style = MaterialTheme.typography.bodyMedium)
        followed.error?.let { Text("${followed.line.chain.displayName}: $it", style = small, color = MaterialTheme.colorScheme.error) }
        followed.lastCheckedAt?.let { Text("Stand ${formatLocal(it)}", style = small) }
        if (!followed.complete) {
            val more = if (followed.line.wholeStore) "Es gibt noch mehr Aktionen" else "Die Marke hat noch mehr Produkte"
            Text("$more. Körb sieht nur die ersten Seiten durch, um den Shop zu schonen.", style = small)
        }
    }
}

/** "Lidl und PENNY" */
private fun namesOf(chains: List<Chain>): String =
    chains.map { it.displayName }.let { names -> if (names.size < 2) names.joinToString() else names.dropLast(1).joinToString(", ") + " und " + names.last() }

/** What to follow: the known own brands of each chain, any other name, or the whole store if its shop lists all sales ([listed]). */
@Composable
private fun LineChooser(
    bundesland: Bundesland,
    listed: List<Chain>,
    followed: List<SaleLine>,
    onFollow: (SaleLine, Boolean) -> Unit,
    onDone: () -> Unit,
) {
    var addTo by rememberSaveable { mutableStateOf<Chain?>(null) }
    addTo?.let { chain ->
        OtherBrandDialog(
            chain,
            onAdd = { line ->
                onFollow(line, true)
                addTo = null
            },
            onDismiss = { addTo = null },
        )
    }
    val followedKeys = followed.mapTo(HashSet()) { it.key }
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        item(key = "intro") {
            Column(Modifier.padding(top = 12.dp)) {
                Button(onClick = onDone) { Text("Fertig") }
                Text(
                    "Wem willst du folgen? Alle Aktionen eines Geschäfts gibt es derzeit bei ${namesOf(listed)} (bei Lidl nur Essen und " +
                        "Trinken), sonst einzelne Marken. Höchstens ${SaleLine.MAX_PER_CHAIN} je Kette, damit die Shops nicht zu viele " +
                        "Anfragen bekommen.",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        }
        items(Chain.entries.filter { it.isPresentIn(bundesland) && it.status == SourceStatus.ACTIVE }, key = { it.name }) { chain ->
            val suggested = listOfNotNull(SaleLine.wholeStore(chain).takeIf { chain in listed }) + SaleLine.suggestions[chain].orEmpty()
            val suggestedKeys = suggested.map { it.key }
            val full = followed.count { it.chain == chain } >= SaleLine.MAX_PER_CHAIN
            Column(Modifier.padding(top = 12.dp)) {
                Text(chain.displayName, style = MaterialTheme.typography.titleMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    (suggested + followed.filter { it.chain == chain && it.key !in suggestedKeys }).forEach { line ->
                        val selected = line.key in followedKeys
                        FilterChip(
                            selected = selected,
                            onClick = { onFollow(line, !selected) },
                            enabled = selected || !full,
                            label = { Text(if (selected) "✓ ${line.name}" else line.name) },
                        )
                    }
                    AssistChip(onClick = { addTo = chain }, enabled = !full, label = { Text("+ andere Marke") })
                }
            }
        }
    }
}

@Composable
private fun OtherBrandDialog(chain: Chain, onAdd: (SaleLine) -> Unit, onDismiss: () -> Unit) {
    var text by rememberSaveable(chain) { mutableStateOf("") }
    val line = SaleLine.of(chain, text)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Marke bei ${chain.displayName}") },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it.take(40) },
                label = { Text("Name der Marke") },
                supportingText = { Text("So schreiben, wie es auf der Packung steht, zum Beispiel Milka.") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = { TextButton(onClick = { line?.let(onAdd) }, enabled = line != null) { Text("Folgen") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Abbrechen") } },
    )
}
