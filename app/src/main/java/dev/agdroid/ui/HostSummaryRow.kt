package dev.agdroid.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.agdroid.R
import dev.agdroid.core.HostSummary

/**
 * Сводка хоста в строке списка хостов (iOS `HostsView.HostSummary`): число всех перечисленных окон мака
 * (включая «0 windows»), отметка «неполный», пока хотя бы одно окно не свежее, и худший статус только по свежим окнам.
 */
@Composable
fun HostSummaryRow(summary: HostSummary, modifier: Modifier = Modifier) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Row(verticalAlignment = Alignment.CenterVertically, modifier = modifier.testTag("host-summary")) {
        val windows = summary.windows?.let { pluralStringResource(R.plurals.host_windows, it, it) }
        val text = listOfNotNull(windows, stringResource(R.string.host_incomplete).takeIf { summary.incomplete }).joinToString(" · ")
        if (text.isNotEmpty()) Text(text, style = MaterialTheme.typography.labelMedium, color = muted)
        summary.worst?.let { w ->
            Spacer(Modifier.width(6.dp))
            StatusMark(w)
        }
    }
}
