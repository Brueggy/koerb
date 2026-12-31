package at.koerb.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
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
import at.koerb.compare.namesOf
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
        ScreenTitle("Aktionen") {
            if (lines.isNotEmpty()) {
                TextButton(onClick = model::choose, enabled = model.progress == null) { Text("Auswählen") }
                TextButton(onClick = model::checkNow, enabled = model.progress == null) { Text("Jetzt prüfen") }
            }
        }
        if (lines.isEmpty()) {
            Text(
                "Folge Marken wie BILLA Bio oder SPAR Natur*pur, oder allen Aktionen von ${namesOf(listed)}. Körb sieht einmal am Tag " +
                    "nach, zeigt hier alles, was in Aktion ist, und meldet Neues.",
                modifier = Modifier.padding(top = 4.dp, bottom = 12.dp),
            )
            Button(onClick = model::choose, enabled = model.progress == null, shape = MaterialTheme.shapes.small) { Text("Marken und Geschäfte auswählen") }
            return@Column
        }
        model.progress?.let { (done, total) ->
            LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
            Quiet(if (total > 0) "${minOf(done + 1, total)} von $total wird geprüft …" else "Wird geprüft …", modifier = Modifier.padding(top = 4.dp))
        }
        model.message?.let { Quiet(it, modifier = Modifier.padding(top = 4.dp)) }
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
                    val product = sale.offer.product
                    OfferRow(
                        sale.offer,
                        title = product.name,
                        notes = listOfNotNull(product.quantity?.label(), scopeNote(product.key.chain, sale.offer.scope)),
                        isNew = followedLine.isNew(sale),
                        percent = percent,
                        inBasket = product.key.asString() in inBasket,
                        onToggleBasket = toggleBasket,
                    )
                }
            }
        }
    }
}

@Composable
private fun LineHeader(followed: FollowedLine) {
    val line = followed.line
    Column(Modifier.padding(top = 14.dp, bottom = 12.dp)) {
        Text(line.label, style = MaterialTheme.typography.headlineSmall)
        // "SPAR Natur*pur" says it already
        val chain = line.chain.displayName.takeIf { !line.wholeStore && !line.label.contains(it, ignoreCase = true) }
        val text = followed.summary().takeIf { followed.lastCheckedAt != null || followed.error == null }
        listOfNotNull(chain, text).takeIf { it.isNotEmpty() }?.let { Quiet(it.joinToString(": ")) }
        followed.error?.let { Text("${line.chain.displayName}: $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
        followed.lastCheckedAt?.let { Quiet("Geprüft ${formatChecked(it)}") }
        if (!followed.complete) {
            val more = if (line.wholeStore) "Es gibt noch mehr Aktionen" else "Die Marke hat noch mehr Produkte"
            Quiet("$more. Körb sieht nur die ersten Seiten durch, um den Shop zu schonen.")
        }
    }
}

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
            Column {
                BackTitle("Was willst du verfolgen?", onDone, backTo = "Fertig")
                Quiet(
                    "Folge einzelnen Marken oder allen Aktionen von ${namesOf(listed)} (bei SPAR und Lidl nur Essen und Trinken). " +
                        "Höchstens ${SaleLine.MAX_PER_CHAIN} je Kette, damit die Shops nicht zu viele Anfragen bekommen.",
                    modifier = Modifier.padding(bottom = 8.dp),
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
                            label = { Text(line.name) },
                            leadingIcon = if (selected) ({ Icon(Icons.Check, contentDescription = null, modifier = Modifier.size(18.dp)) }) else null,
                        )
                    }
                    AssistChip(onClick = { addTo = chain }, enabled = !full, label = { Text("andere Marke") }, leadingIcon = { Icon(Icons.Plus, contentDescription = null, modifier = Modifier.size(18.dp)) })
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
