package dev.agdroid.ui

import android.text.format.DateUtils
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.LaptopMac
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.agdroid.R
import dev.agdroid.core.SessionList
import dev.agdroid.hosts.Host
import dev.agdroid.ssh.CatalogStream
import kotlinx.coroutines.delay

/**
 * Что делает нажатие на строку хоста (iOS HostsView.swift `tapped`):
 * - чужой ключ хоста — экран сравнения отпечатков без повторного дозвона;
 * - остановленный (отказ ключа, нужно подтверждение, отказ мака) или недоступный — повтор на месте;
 * - живой, подключающийся или переподключающийся — список сессий хоста.
 */
enum class HostRowTap { OPEN, RETRY, MISMATCH }

fun hostRowTap(status: CatalogStream.Status): HostRowTap = when (status) {
    CatalogStream.Status.Live, CatalogStream.Status.Connecting -> HostRowTap.OPEN
    is CatalogStream.Status.Retrying -> if (status.reconnecting) HostRowTap.OPEN else HostRowTap.RETRY
    is CatalogStream.Status.Refused ->
        if (status.stop == CatalogStream.StopReason.HOST_KEY_CHANGED) HostRowTap.MISMATCH else HostRowTap.RETRY
}

/**
 * Список сопряжённых хостов (iOS HostsView.swift): состояние связи, переименование и удаление из меню строки,
 * переход к сессиям или к экрану смены ключа хоста.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HostsListScreen(
    hosts: List<Host>,
    rowState: @Composable (Host) -> CatalogStream.State,
    lastSeenMs: @Composable (Host) -> Long?,
    onAdd: () -> Unit,
    onOpen: (Host) -> Unit,
    onRetry: (Host) -> Unit,
    onMismatch: (Host, String) -> Unit,
    onRename: (Host, String) -> Unit,
    onRemove: (Host) -> Unit,
    onSettings: () -> Unit,
    banner: (@Composable () -> Unit)? = null,
) {
    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    var renaming by remember { mutableStateOf<Host?>(null) }
    var removing by remember { mutableStateOf<Host?>(null) }

    Scaffold(
        modifier = Modifier.readableScreen(MaterialTheme.colorScheme.background).nestedScroll(scroll.nestedScrollConnection),
        topBar = {
            LargeTopAppBar(
                title = { Text(stringResource(R.string.hosts_title)) },
                scrollBehavior = scroll,
                actions = {
                    IconButton(onClick = onSettings, modifier = Modifier.testTag("settings")) {
                        Icon(Icons.Outlined.Settings, stringResource(R.string.settings))
                    }
                },
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = onAdd,
                icon = { Icon(Icons.Outlined.Add, null) },
                text = { Text(stringResource(R.string.hosts_add)) },
            )
        },
    ) { inner ->
        LazyColumn(
            Modifier.padding(inner).fillMaxSize().readable().testTag("hosts-list"),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 88.dp),
        ) {
            banner?.let { item(key = "update") { it() } }
            if (hosts.isEmpty()) item {
                Text(
                    stringResource(R.string.hosts_empty),
                    Modifier.padding(16.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            itemsIndexed(hosts, key = { _, it -> "${it.user}@${it.address}:${it.port}" }) { i, h ->
                HostRow(
                    host = h,
                    state = rowState(h),
                    lastSeenMs = lastSeenMs(h),
                    modifier = Modifier.groupedItem(i, hosts.size),
                    onOpen = { onOpen(h) },
                    onRetry = { onRetry(h) },
                    onMismatch = { presented -> onMismatch(h, presented) },
                    onRename = { renaming = h },
                    onRemove = { removing = h },
                )
            }
            if (hosts.isNotEmpty()) item {
                Text(
                    stringResource(R.string.hosts_footer),
                    Modifier.padding(horizontal = 32.dp, vertical = 8.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    renaming?.let { h ->
        HostNameDialog(
            current = h.name,
            onDismiss = { renaming = null },
            onSave = { typed ->
                renaming = null
                onRename(h, typed.ifEmpty { Host.nameAt(h.address) })
            },
        )
    }
    removing?.let { h ->
        ForgetHostDialog(
            name = h.name,
            onDismiss = { removing = null },
            onConfirm = {
                removing = null
                onRemove(h)
            },
        )
    }
}

/**
 * Строка хоста (iOS HostsView.swift `HostRow`, `HostSummary`): статус подключения, время последней связи,
 * сводка окон и контекстное/переполняющее меню («Переименовать…» / «Удалить»).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun HostRow(
    host: Host,
    state: CatalogStream.State,
    lastSeenMs: Long?,
    modifier: Modifier = Modifier,
    nowMs: Long? = null,
    onOpen: () -> Unit,
    onRetry: () -> Unit,
    onMismatch: (String) -> Unit,
    onRename: () -> Unit,
    onRemove: () -> Unit,
) {
    val context = LocalContext.current
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val unreachable = state.status is CatalogStream.Status.Retrying && !state.status.reconnecting
    var menu by remember { mutableStateOf(false) }

    ListItem(
        modifier = modifier
            .combinedClickable(
                onClick = {
                    when (hostRowTap(state.status)) {
                        HostRowTap.OPEN -> onOpen()
                        HostRowTap.RETRY -> onRetry()
                        HostRowTap.MISMATCH -> onMismatch((state.status as CatalogStream.Status.Refused).keyChanged.orEmpty())
                    }
                },
                onLongClick = { menu = true },
            )
            .alpha(if (unreachable) 0.5f else 1f)
            .testTag("host:${host.name}"),
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        leadingContent = {
            Icon(
                if (host.kind == "server") Icons.Outlined.Dns else Icons.Outlined.LaptopMac,
                null,
                Modifier.size(28.dp),
            )
        },
        headlineContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    host.name,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    stringResource(if (host.kind == "server") R.string.host_kind_server else R.string.host_kind_mac),
                    style = MaterialTheme.typography.labelSmall,
                    color = muted,
                )
            }
        },
        supportingContent = {
            Column {
                when (val s = state.status) {
                    CatalogStream.Status.Live -> Text(
                        stringResource(R.string.sessions_connected),
                        modifier = Modifier.testTag("host-status:${host.name}"),
                    )
                    CatalogStream.Status.Connecting -> Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(12.dp).testTag("host-spinner:${host.name}"), strokeWidth = 1.5.dp)
                        Spacer(Modifier.width(6.dp))
                        Text(
                            stringResource(R.string.sessions_connecting),
                            modifier = Modifier.testTag("host-status:${host.name}"),
                        )
                    }
                    is CatalogStream.Status.Retrying -> if (s.reconnecting) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(Modifier.size(12.dp).testTag("host-spinner:${host.name}"), strokeWidth = 1.5.dp)
                            Spacer(Modifier.width(6.dp))
                            val prefix = stringResource(R.string.sessions_reconnecting)
                            val reason = s.reason.get(context).takeIf { it.isNotBlank() && it != prefix }
                            val text = listOfNotNull(prefix, reason).joinToString(" · ")
                            Text(
                                text,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.testTag("host-status:${host.name}"),
                            )
                        }
                    } else {
                        val clock by produceState(nowMs ?: System.currentTimeMillis(), nowMs) {
                            if (nowMs != null) {
                                value = nowMs
                            } else {
                                while (true) {
                                    delay(30_000)
                                    value = System.currentTimeMillis()
                                }
                            }
                        }
                        val ago = lastSeenMs?.let {
                            if (clock - it < 60_000) stringResource(R.string.host_seen_now)
                            else DateUtils.getRelativeTimeSpanString(
                                it,
                                clock,
                                DateUtils.MINUTE_IN_MILLIS,
                                DateUtils.FORMAT_ABBREV_RELATIVE,
                            ).toString()
                        }
                        val reason = s.reason.get(context).takeIf { it.isNotBlank() }
                        val text = listOfNotNull(
                            stringResource(R.string.host_unreachable),
                            reason,
                            ago?.let { stringResource(R.string.host_last_seen, it) },
                        ).joinToString(" · ")
                        Text(
                            text,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.testTag("host-status:${host.name}"),
                        )
                    }
                    is CatalogStream.Status.Refused -> {
                        val text = when (s.stop) {
                            CatalogStream.StopReason.HOST_KEY_CHANGED -> stringResource(R.string.key_changed_row)
                            CatalogStream.StopReason.KEY_REFUSED -> stringResource(R.string.host_key_refused_row)
                            CatalogStream.StopReason.PRESENCE_NEEDED -> stringResource(R.string.host_locked_row)
                            CatalogStream.StopReason.PRESENCE_BROKEN -> s.reason.get(context)
                            CatalogStream.StopReason.OTHER -> s.reason.get(context).ifBlank { stringResource(R.string.host_stopped_row) }
                        }
                        Text(
                            text,
                            color = StatusColors.blocked,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.testTag("host-status:${host.name}"),
                        )
                    }
                }
                // сопряжён до ключа с подтверждением личности: входит без отпечатка, пока не сопрягут заново
                if (!host.presence) Text(
                    stringResource(R.string.presence_repair_row),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.testTag("repair-host"),
                )
            }
        },
        trailingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (state.status == CatalogStream.Status.Live) Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.testTag("host-summary"),
                ) {
                    // число окон знает только мак; пока каталог не свежий, худший статус может быть неполным
                    val windows = state.windows.size.takeIf { host.kind != "server" && it > 0 }
                        ?.let { pluralStringResource(R.plurals.host_windows, it, it) }
                    val text = listOfNotNull(windows, stringResource(R.string.host_incomplete).takeIf { !state.fresh })
                        .joinToString(" · ")
                    if (text.isNotEmpty()) Text(text, style = MaterialTheme.typography.labelMedium, color = muted)
                    SessionList.worst(state.windows.map { it.second })?.let { w ->
                        Spacer(Modifier.width(6.dp))
                        StatusMark(w)
                    }
                }
                Box {
                    IconButton(
                        onClick = { menu = true },
                        modifier = Modifier.testTag("host-menu:${host.name}"),
                    ) {
                        Icon(Icons.Outlined.MoreVert, stringResource(R.string.more))
                    }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.session_rename)) },
                            leadingIcon = { Icon(Icons.Outlined.Edit, null) },
                            onClick = { menu = false; onRename() },
                            modifier = Modifier.testTag("host-action-rename:${host.name}"),
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.host_remove), color = MaterialTheme.colorScheme.error) },
                            leadingIcon = { Icon(Icons.Outlined.Delete, null, tint = MaterialTheme.colorScheme.error) },
                            onClick = { menu = false; onRemove() },
                            modifier = Modifier.testTag("host-action-remove:${host.name}"),
                        )
                    }
                }
            }
        },
    )
}

/** Диалог подтверждения удаления хоста (Material 3: текстовая «Отмена» слева от подтверждения). */
@Composable
fun ForgetHostDialog(name: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.forget_title, name)) },
        text = { Text(stringResource(R.string.forget_text)) },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag("forget-cancel")) {
                Text(stringResource(R.string.cancel))
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm, modifier = Modifier.testTag("forget-confirm")) {
                Text(stringResource(R.string.forget), color = MaterialTheme.colorScheme.error)
            }
        },
    )
}
