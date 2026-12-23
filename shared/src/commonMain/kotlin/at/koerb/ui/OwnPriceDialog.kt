package at.koerb.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import at.koerb.alerts.AlertInput
import at.koerb.model.Cents

/** What [product] costs at a chain that doesn't list it online. [onDelete] only when there is a price to delete; [inBasket]: it goes from there too. */
@Composable
internal fun OwnPriceDialog(
    chain: String,
    product: String,
    current: Cents?,
    onSave: (Cents) -> Unit,
    onDismiss: () -> Unit,
    onDelete: (() -> Unit)? = null,
    inBasket: Boolean = false,
) {
    var text by rememberSaveable { mutableStateOf(current?.format()?.removePrefix("€ ").orEmpty()) }
    val price = AlertInput.parsePrice(text)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Preis bei $chain") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(product, style = MaterialTheme.typography.bodyMedium)
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text("Preis im Geschäft") },
                    prefix = { Text("€ ") },
                    supportingText = { Text(if (text.isNotBlank() && price == null) "Bitte einen Preis wie 1,49 eingeben." else "Für eine Packung, vom Regal oder vom Kassenbon.") },
                    isError = text.isNotBlank() && price == null,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                )
                Text(
                    "Der Preis zählt bei Suche und Vergleich mit, bis du ihn änderst. Körb kann ihn nicht selbst prüfen.",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 8.dp),
                )
                onDelete?.let { TextButton(onClick = it) { Text(if (inBasket) "Preis löschen, auch aus dem Korb" else "Preis löschen") } }
            }
        },
        confirmButton = { TextButton(onClick = { price?.let(onSave) }, enabled = price != null) { Text("Speichern") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Abbrechen") } },
    )
}
