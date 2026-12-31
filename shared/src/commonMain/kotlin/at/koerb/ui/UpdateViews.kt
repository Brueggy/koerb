package at.koerb.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import at.koerb.update.UpdateChecker
import kotlinx.coroutines.launch

/** Below the search field while there is a newer version, until "Später". */
@Composable
internal fun UpdateNotice(updates: UpdateChecker) {
    val scope = rememberCoroutineScope()
    val state by updates.state.collectAsState(initial = null)
    val update = state?.takeIf { it.notice }?.update ?: return
    Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Line()
        Text("Körb ${update.version} ist da", style = productStyle, modifier = Modifier.padding(top = 12.dp))
        update.news.forEach { Quiet(it) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
            DownloadLink()
            Link("Später", color = MaterialTheme.colorScheme.onSurfaceVariant) { scope.launch { updates.later(update) } }
        }
        Line()
    }
}

@Composable
private fun DownloadLink() {
    val uriHandler = LocalUriHandler.current
    // openUri throws when the phone has no browser
    Link("Herunterladen") { runCatching { uriHandler.openUri(UpdateChecker.DOWNLOAD_PAGE) } }
}

@Composable
internal fun UpdateSettings(updates: UpdateChecker, installed: String?) {
    installed ?: return
    val scope = rememberCoroutineScope()
    val state = updates.state.collectAsState(initial = null).value ?: return
    SettingsSection("Neue Versionen") {
        Row(
            Modifier.fillMaxWidth().toggleable(state.enabled, role = Role.Switch) { scope.launch { updates.setEnabled(it) } }.heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text("Täglich nachsehen", modifier = Modifier.weight(1f))
            Switch(checked = state.enabled, onCheckedChange = null)
        }
        Quiet("Beim Öffnen der App fragt Körb höchstens einmal am Tag bei GitHub nach. GitHub sieht dabei wie jede Website deine IP-Adresse, sonst erfährt es nichts über dich.")
        val update = state.update
        Text(
            if (update == null) "Installiert ist $installed." else "Installiert ist $installed, neu ist ${update.version}.",
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(top = 4.dp),
        )
        if (update != null) DownloadLink()
    }
}
