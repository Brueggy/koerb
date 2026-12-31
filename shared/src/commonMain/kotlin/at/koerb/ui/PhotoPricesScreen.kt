package at.koerb.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import at.koerb.AppContainer
import at.koerb.PlatformActions
import at.koerb.data.KoerbRepository
import at.koerb.model.Chain
import at.koerb.model.Offer
import at.koerb.model.PriceScope
import at.koerb.model.Product
import at.koerb.receipt.PhotoArea
import at.koerb.receipt.PhotoKind
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus

/** "Preis vom Foto": real prices from a receipt or shelf label, for what the shops don't show online. */
@Composable
internal fun PhotoPricesScreen(container: AppContainer, platform: PlatformActions) {
    val model = container.photoModel
    val remembered by remember { container.repository.observeSeenPrices() }.collectAsState(initial = emptyList())
    val bundesland by remember { container.repository.observeBundesland() }.collectAsState(initial = null)
    val shops = Chain.entries.filter { it.needsPhotos && it.isPresentIn(bundesland ?: KoerbRepository.DEFAULT_BUNDESLAND) }
    val reading = model.reading

    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), state = model.listState) {
        item(key = "back") {
            BackTitle("Preis vom Foto", model::back, backTo = if (model.photo != null || model.isReading) "Anderes Foto" else "Zurück zur Suche")
        }
        item(key = "start") { Start(model, platform, shops, small = reading != null) }
        model.message?.let { item(key = "message") { Text(it, modifier = Modifier.padding(top = 12.dp)) } }
        if (model.isReading) item(key = "reading") { LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 16.dp)) }
        if (reading != null) {
            item(key = "summary") { Summary(model) }
            itemsIndexed(model.lines, key = { i, _ -> "line-$i" }) { i, state -> PhotoLineView(model, i, state) }
        } else if (!model.isReading && remembered.isNotEmpty()) {
            item(key = "remembered") { Text("Gemerkte Preise", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 24.dp, bottom = 10.dp)) }
            items(remembered, key = { "seen-" + it.product.key.asString() }) { offer -> RememberedPrice(offer, onDelete = { model.delete(offer.product.key) }) }
        }
        item(key = "end") { Text("", modifier = Modifier.padding(bottom = 24.dp)) }
    }
}

/** What is photographed, and the buttons for it. [small] once there is a photo: the choices stay, in case one was wrong. */
@Composable
private fun Start(model: PhotoPricesModel, platform: PlatformActions, shops: List<Chain>, small: Boolean) {
    Column {
        if (!small) {
            Text(
                "Manche Preise stehen nirgends im Internet, vor allem bei ${shops.map { it.displayName }.let { it.dropLast(1).joinToString() + " und " + it.last() }}. Fotografiere den " +
                    "Kassenbon oder das Preisschild, dann merkt sich Körb den echten Preis. Das Foto wird nur auf deinem Handy gelesen, " +
                    "nicht verschickt und nicht gespeichert. Es zählen nur Preise aus Österreich.",
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        FlowRow(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FilterChip(selected = model.kind == PhotoKind.RECEIPT, onClick = { model.choose(PhotoKind.RECEIPT) }, label = { Text("Kassenbon") }, leadingIcon = { ChipIcon(Icons.Receipt) })
            FilterChip(selected = model.kind == PhotoKind.LABEL, onClick = { model.choose(PhotoKind.LABEL) }, label = { Text("Preisschild") }, leadingIcon = { ChipIcon(Icons.Tag) })
        }
        // a receipt says which shop it is from, a label doesn't
        if (model.kind == PhotoKind.LABEL || model.reading?.let { it.chain == null || it.chain == model.shop } == true) {
            Text(if (model.chain == null) "Aus welchem Geschäft?" else "Geschäft", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                shops.forEach { shop -> FilterChip(selected = model.chain == shop, onClick = { model.choose(shop) }, label = { Text(shop.displayName) }) }
            }
        }
        if (small) return
        val noApp = "Auf diesem Handy wurde keine App dafür gefunden."
        Button(
            onClick = { if (!platform.takePhoto(fromGallery = false)) model.failed(noApp) },
            enabled = !model.isReading,
            shape = MaterialTheme.shapes.small,
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        ) {
            Icon(Icons.Camera, contentDescription = null, modifier = Modifier.padding(end = 8.dp).size(22.dp))
            Text("Foto aufnehmen")
        }
        OutlinedButton(
            onClick = { if (!platform.takePhoto(fromGallery = true)) model.failed(noApp) },
            enabled = !model.isReading,
            shape = MaterialTheme.shapes.small,
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Foto aus der Galerie") }
    }
}

@Composable
private fun Summary(model: PhotoPricesModel) {
    val reading = model.reading ?: return
    val small = MaterialTheme.typography.bodySmall
    Column(Modifier.padding(top = 8.dp)) {
        val day = model.day
        val title = listOfNotNull(
            if (reading.kind == PhotoKind.RECEIPT) "Kassenbon" else "Preisschild",
            model.chain?.displayName,
            day?.let { "vom ${formatDay(it)}" },
        )
        Text(title.joinToString(" "), style = MaterialTheme.typography.titleMedium)
        if (reading.day == null) DayChoice(model)
        when {
            model.isTooOld -> Text("Das ist über ein halbes Jahr her. So alte Preise merkt sich Körb nicht.")
            !model.isReady -> Text("Wähle zuerst ${listOfNotNull("das Geschäft".takeIf { model.chain == null }, "den Tag".takeIf { day == null }).joinToString(" und ")}.", style = small)
            reading.kind == PhotoKind.LABEL -> Unit
            reading.addsUp == true -> Text("Alle Zeilen ergeben zusammen die Summe des Bons.", style = small, color = cheaperColor)
            reading.addsUp == false -> Text("Die gelesenen Zeilen ergeben nicht die Summe des Bons. Vergleiche deshalb jeden Preis mit dem Foto.", style = small)
            else -> Text("Die Summe ist auf dem Foto nicht zu lesen. Vergleiche deshalb jeden Preis mit dem Foto.", style = small)
        }
        if (model.isReady && model.lines.size > 1) {
            Text("Ordne nur die Produkte zu, die dich interessieren. Beim nächsten Bon erkennt Körb sie wieder.", style = small, modifier = Modifier.padding(top = 4.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DayChoice(model: PhotoPricesModel) {
    var choosing by remember { mutableStateOf(false) }
    val today = todayInVienna()
    val yesterday = today.minus(DatePeriod(days = 1))
    Text("Von wann ist das Foto oder der Bon?", style = MaterialTheme.typography.bodySmall)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        FilterChip(selected = model.day == today, onClick = { model.choose(today) }, label = { Text("Heute") })
        FilterChip(selected = model.day == yesterday, onClick = { model.choose(yesterday) }, label = { Text("Gestern") })
        val other = model.day?.takeIf { it != today && it != yesterday }
        FilterChip(selected = other != null, onClick = { choosing = true }, label = { Text(other?.let(::formatDay) ?: "Anderer Tag") })
    }
    if (!choosing) return
    val state = rememberDatePickerState(
        selectableDates = object : SelectableDates {
            override fun isSelectableDate(utcTimeMillis: Long): Boolean = LocalDate.fromEpochDays(utcTimeMillis / MILLIS_PER_DAY) <= today
            override fun isSelectableYear(year: Int): Boolean = year <= today.year
        },
    )
    DatePickerDialog(
        onDismissRequest = { choosing = false },
        confirmButton = {
            TextButton(
                onClick = {
                    state.selectedDateMillis?.let { model.choose(LocalDate.fromEpochDays(it / MILLIS_PER_DAY)) }
                    choosing = false
                },
            ) { Text("OK") }
        },
        dismissButton = { TextButton(onClick = { choosing = false }) { Text("Abbrechen") } },
    ) { DatePicker(state, title = null, headline = null, showModeToggle = false) }
}

private const val MILLIS_PER_DAY = 86_400_000L

@Composable
private fun PhotoLineView(model: PhotoPricesModel, index: Int, state: PhotoLineState) {
    val line = state.line
    val small = MaterialTheme.typography.bodySmall
    val ready = model.isReady
    Column {
        Line()
        Column(Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
            model.photo?.picture?.let { picture -> line.area?.let { PhotoPart(picture, it) } }
            Row(Modifier.padding(top = 4.dp)) {
                Text(line.printedName.ifEmpty { "Ohne Namen" }, modifier = Modifier.weight(1f), style = productStyle)
                Text(line.price.format() + if (line.perKilo) "/kg" else "", style = priceStyle)
            }
            line.offerPrice?.let { Text("In Aktion um ${it.format()}. Gemerkt wird der Normalpreis.", style = small) }
            val remembered = state.remembered
            when {
                remembered != null -> {
                    Text("Gemerkt für ${title(remembered.product)}", color = cheaperColor, modifier = Modifier.padding(top = 4.dp))
                    if (remembered.price != line.price) Text("Es gilt der neuere Preis: ${remembered.price.format()}.", style = small)
                    TextButton(onClick = { model.undo(index) }) { Text("Doch nicht") }
                }
                !ready -> Unit
                state.skipped -> TextButton(onClick = { model.unskip(index) }) { Text("Übersprungen, doch merken") }
                !state.priceChecked -> {
                    Text("Steht auf dem Foto ${line.price.format()}?", fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 4.dp))
                    Row {
                        TextButton(onClick = { model.confirmPrice(index) }) { Text("Ja, stimmt") }
                        TextButton(onClick = { model.skip(index) }) { Text("Nein, falsch gelesen") }
                    }
                }
                state.choosing -> ProductChoice(model, index, state)
                state.suggestion != null -> {
                    Text("Ist das ${title(state.suggestion)}?", fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 4.dp))
                    FlowRow {
                        TextButton(onClick = { model.choose(index, state.suggestion) }) { Text("Ja, merken") }
                        TextButton(onClick = { model.chooseProduct(index) }) { Text("Anderes Produkt") }
                    }
                }
                else -> TextButton(onClick = { model.chooseProduct(index) }) { Text("Produkt zuordnen") }
            }
            if (!state.choosing) state.error?.let { Text(it, style = small, color = MaterialTheme.colorScheme.error) }
        }
    }
}

/** Shows what the shops have for the printed name. Which product it is, only the user can say. */
@Composable
private fun ProductChoice(model: PhotoPricesModel, index: Int, state: PhotoLineState) {
    val small = MaterialTheme.typography.bodySmall
    val focusManager = LocalFocusManager.current
    val search = {
        focusManager.clearFocus()
        model.search(index)
    }
    Text("Welches Produkt ist das? Gleiche Marke, gleiche Sorte, gleiche Größe.", style = small, modifier = Modifier.padding(top = 4.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = state.query,
            onValueChange = { model.setQuery(index, it) },
            label = { Text("Produktname") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { search() }),
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = search, enabled = !state.searching && state.query.isNotBlank()) { Text("Suchen") }
    }
    if (state.searching) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
    state.error?.let { Text(it, style = small, color = MaterialTheme.colorScheme.error) }
    if (state.found?.isEmpty() == true) Text("Nichts gefunden. Versuch es mit anderen Wörtern.", style = small, modifier = Modifier.padding(top = 4.dp))
    state.found?.forEach { product ->
        Row(
            Modifier.fillMaxWidth().clickable { model.choose(index, product) }.padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ProductImage(product.imageUrl)
            Column(Modifier.weight(1f)) {
                Text(title(product), style = MaterialTheme.typography.bodyMedium)
                Text("gefunden bei ${product.key.chain.displayName}", style = small)
            }
        }
    }
    FlowRow {
        if (state.line.printedName.isNotEmpty() && !state.searching) {
            TextButton(onClick = { model.choose(index, null) }) { Text("Keines davon: als „${state.line.printedName}“ merken") }
        }
        TextButton(onClick = { model.skip(index) }) { Text("Überspringen") }
    }
}

@Composable
private fun RememberedPrice(offer: Offer, onDelete: () -> Unit) {
    Column {
        Line()
        Row(Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 4.dp)) {
            ProductImage(offer.product.imageUrl)
            Column(Modifier.weight(1f)) {
                Text(fullName(offer.product), style = productStyle)
                Quiet(listOfNotNull(offer.product.key.chain.displayName, offer.product.quantity?.label()).joinToString())
                (offer.scope as? PriceScope.Seen)?.let { Quiet(it.source()) }
                Link("Löschen", color = MaterialTheme.colorScheme.error, onClick = onDelete)
            }
            Text(offer.price.format(), style = priceStyle, modifier = Modifier.padding(start = 12.dp))
        }
    }
}

@Composable
private fun ChipIcon(icon: ImageVector) = Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp))

/** Where a price from a photo comes from: "Kassenbon vom 22.12.2026". */
internal fun PriceScope.Seen.source(): String = (if (onLabel) "Preisschild" else "Kassenbon") + " vom ${formatDay(day)}"

private fun title(product: Product): String = listOfNotNull(fullName(product), product.quantity?.label()).joinToString()

/** The place in the photo that a price was read from, so that the user can compare. */
@Composable
private fun PhotoPart(picture: ImageBitmap, area: PhotoArea) {
    val part = remember(picture, area) {
        // a little more than the text itself, but not the lines above and below
        val margin = (area.bottom - area.top) * 0.1f + picture.height * 0.004f
        val left = (area.left - margin).toInt().coerceIn(0, picture.width - 1)
        val top = (area.top - margin).toInt().coerceIn(0, picture.height - 1)
        val right = (area.right + margin).toInt().coerceIn(left + 1, picture.width)
        val bottom = (area.bottom + margin).toInt().coerceIn(top + 1, picture.height)
        BitmapPainter(picture, IntOffset(left, top), IntSize(right - left, bottom - top))
    }
    Image(
        part,
        contentDescription = "Diese Stelle auf dem Foto",
        contentScale = ContentScale.Fit,
        modifier = Modifier.fillMaxWidth().heightIn(max = 180.dp).clip(RoundedCornerShape(8.dp)).background(Color.White),
    )
}
