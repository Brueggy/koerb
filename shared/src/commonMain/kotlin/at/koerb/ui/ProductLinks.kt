package at.koerb.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage

// Addresses come from the shops' answers, so only https ones are used.
private fun String?.httpsOnly(): String? = this?.takeIf { it.startsWith("https://") }

/** The shop's picture of a product; takes no space when there is none or it can't be loaded. */
@Composable
internal fun ProductImage(url: String?) {
    val address = url.httpsOnly() ?: return
    var failed by remember(address) { mutableStateOf(false) }
    if (failed) return
    AsyncImage(
        model = address,
        contentDescription = null, // the name is right beside it
        onError = { failed = true },
        // the shops' pictures have a white background: keep it in dark mode too
        modifier = Modifier.padding(end = 12.dp).size(56.dp).clip(RoundedCornerShape(8.dp)).background(Color.White).padding(2.dp),
    )
}

/** Opens the product's page at the shop in the browser (or the shop's app). */
@Composable
internal fun ShopLink(webUrl: String?) {
    val address = webUrl.httpsOnly() ?: return
    val uriHandler = LocalUriHandler.current
    // openUri throws when the phone has no app for web pages
    TextButton(onClick = { runCatching { uriHandler.openUri(address) } }) { Text("Zum Shop ↗") }
}
