package at.koerb.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedIconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import at.koerb.alerts.AlertChoice
import at.koerb.alerts.AlertInput
import at.koerb.alerts.AlertMode
import at.koerb.data.BasketRow
import at.koerb.data.HistorySource
import at.koerb.data.isOwnPrice
import at.koerb.data.lineTotal
import at.koerb.data.multiBuy
import at.koerb.data.targetReached
import at.koerb.history.PriceStats
import at.koerb.model.BaseUnit
import at.koerb.model.Cents
import at.koerb.model.PriceScope
import at.koerb.model.Quantity
import kotlin.time.Instant

/** A product in the basket: what it costs and what's new about that; tapping it shows its history and what you can do. */
@Composable
internal fun BasketRowCard(
    row: BasketRow,
    stats: PriceStats?,
    source: HistorySource?,
    outdated: Boolean,
    open: Boolean,
    onToggle: () -> Unit,
    onCount: (delta: Int) -> Unit,
    onAlert: () -> Unit,
    onOwnPrice: () -> Unit,
    onRemove: () -> Unit,
) {
    val small = MaterialTheme.typography.bodySmall
    val colors = MaterialTheme.colorScheme
    Card(Modifier.fillMaxWidth().clip(CardDefaults.shape).clickable(onClickLabel = if (open) "Weniger zeigen" else "Mehr zeigen", onClick = onToggle)) {
        Column(Modifier.padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = if (open) 4.dp else 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ProductImage(row.imageUrl)
                Column(Modifier.weight(1f)) {
                    Text(row.name, style = MaterialTheme.typography.bodyLarge, maxLines = if (open) 4 else 2, overflow = TextOverflow.Ellipsis)
                    val packSize = row.quantityAmount?.let { amount ->
                        row.quantityUnit?.let { unit -> runCatching { Quantity(amount, BaseUnit.valueOf(unit)).label() }.getOrNull() }
                    }
                    val scope = row.scope?.takeIf { open && !row.isOwnPrice }?.let { PriceScope.parse(it).label() }
                    Text(listOfNotNull(chainName(row.chain), packSize, scope).joinToString(" · "), style = small)
                    row.promoText?.let { Text(it, style = small, color = colors.primary) }
                    if (row.available == false) Text("derzeit nicht verfügbar", style = small)
                    val seen = row.lastSeenAtEpochMs?.let { formatLocal(Instant.fromEpochMilliseconds(it)) } ?: "unbekannt"
                    if (row.isOwnPrice) Text("Eigener Preis vom $seen", style = small)
                    if (outdated) Text("Preis vom $seen", style = small, color = colors.error)
                }
                Column(Modifier.padding(start = 8.dp), horizontalAlignment = Alignment.End) {
                    Text(row.priceCents?.let { Cents(it).format() } ?: "–", style = MaterialTheme.typography.titleMedium)
                    row.regularPriceCents?.let { Text("statt ${Cents(it).format()}", style = small) }
                    if (!open && row.count > 1) row.lineTotal?.let { Text("${row.count} Stk. ${it.format()}", style = small, fontWeight = FontWeight.Bold) }
                }
            }
            if (open) {
                CountAndTotal(row, onCount)
                stats?.let { ItemHistory(it) }
                source?.let { HistorySourceNote(it) }
                // wraps on narrow phones and with large text
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    // nobody would check an own price, so there is nothing to be alarmed about
                    if (row.isOwnPrice) TextButton(onClick = onOwnPrice) { Text("Preis ändern") } else TextButton(onClick = onAlert) { Text(alertLabel(row) ?: "🔔 Preisalarm") }
                    ShopLink(row.webUrl)
                    TextButton(onClick = onRemove) { Text("Entfernen") }
                }
            } else {
                Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val news = stats?.headline
                    Text(news?.text.orEmpty(), style = small, color = if (news?.cheaper == true) cheaperColor else colors.error, modifier = Modifier.weight(1f))
                    alertLabel(row)?.let { Text(it, style = small) }
                    Text("mehr ▾", style = small, color = colors.onSurfaceVariant)
                }
            }
        }
    }
}

/** "− 6 +" and what that many cost, with the multi-buy deal they reach. */
@Composable
private fun CountAndTotal(row: BasketRow, onCount: (delta: Int) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedIconButton(onClick = { onCount(-1) }, enabled = row.count > 1, modifier = Modifier.semantics { contentDescription = "Ein Stück weniger" }) { Text("−") }
        Text("${row.count}", textAlign = TextAlign.Center, style = MaterialTheme.typography.titleMedium, modifier = Modifier.widthIn(min = 32.dp).padding(horizontal = 4.dp))
        OutlinedIconButton(onClick = { onCount(1) }, enabled = row.count < 99, modifier = Modifier.semantics { contentDescription = "Ein Stück mehr" }) { Text("+") }
        val total = row.lineTotal ?: return@Row
        if (row.count == 1) return@Row
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.End) {
            Text("= ${total.format()}", fontWeight = FontWeight.Bold)
            val regular = Cents(row.priceCents!! * row.count)
            if (total < regular) {
                Text("statt ${regular.format()}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            }
        }
    }
}

/** The price alarm in a few words; null when none is set. */
private fun alertLabel(row: BasketRow): String? {
    val target = row.targetPriceCents?.let { Cents(it).format() }
    return when {
        target != null && row.targetReached -> "🎯 $target erreicht"
        target != null -> "🔔 bis $target"
        row.alertMode == AlertMode.DROPS_ONLY.name -> "🔔 nur günstiger"
        else -> null
    }
}

/** "Sag mir, wenn es unter … kostet", and what else to report for this product. */
@Composable
internal fun PriceAlertDialog(row: BasketRow, onSave: (AlertChoice) -> Unit, onDismiss: () -> Unit) {
    var text by rememberSaveable(row.productKey) { mutableStateOf(row.targetPriceCents?.let { Cents(it).format().removePrefix("€ ") }.orEmpty()) }
    var mode by rememberSaveable(row.productKey) { mutableStateOf(AlertMode.entries.firstOrNull { it.name == row.alertMode } ?: AlertMode.ANY_CHANGE) }
    val choice = AlertInput.choice(text, mode)
    val now = row.multiBuy?.pricePerItem ?: row.priceCents?.let(::Cents)
    val hint = when {
        choice == null -> "Bitte einen Preis wie 1,49 eingeben."
        choice.target == null -> "Leer lassen für keinen Alarm."
        now != null && row.available != false && now <= choice.target ->
            "Kostet schon jetzt ${now.format()}. Körb meldet sich erst, wenn der Preis steigt und dann wieder so weit fällt."
        else -> "Körb meldet sich, sobald es höchstens so viel kostet. Mengenaktionen zählen mit ihrem Preis je Stück."
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Preisalarm") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(row.name + (row.priceCents?.let { " · jetzt ${Cents(it).format()}" } ?: ""), style = MaterialTheme.typography.bodyMedium)
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text("Höchstpreis") },
                    prefix = { Text("€ ") },
                    supportingText = { Text(hint) },
                    isError = choice == null,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                )
                Text("Außerdem melden:", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))
                listOf(
                    AlertMode.ANY_CHANGE to "jede Preisänderung",
                    AlertMode.DROPS_ONLY to "nur, wenn es günstiger wird",
                    AlertMode.BELOW_TARGET to "nichts, nur den Preisalarm",
                ).forEach { (option, label) ->
                    val enabled = option != AlertMode.BELOW_TARGET || text.isNotBlank()
                    Row(Modifier.fillMaxWidth().clickable(enabled = enabled) { mode = option }, verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = (choice?.mode ?: mode) == option, onClick = { mode = option }, enabled = enabled)
                        Text(label)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { choice?.let(onSave) }, enabled = choice != null) { Text("Speichern") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Abbrechen") } },
    )
}
