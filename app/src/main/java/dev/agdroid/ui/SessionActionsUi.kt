package dev.agdroid.ui

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.GppBad
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import dev.agdroid.R
import dev.agdroid.core.ActionReply
import dev.agdroid.core.AnswerOutcome
import dev.agdroid.core.CatalogSnapshot
import dev.agdroid.core.MacFeed
import dev.agdroid.core.Panels
import dev.agdroid.core.SessionAction
import dev.agdroid.core.SessionRow
import dev.agdroid.core.Snooze
import dev.agdroid.core.SnoozeWake
import dev.agdroid.core.UiText
import dev.agdroid.ssh.CatalogStream
import dev.agdroid.ssh.PageLink
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Действия долгого нажатия (iOS SessionsView `RowAction`): у усыплённой — «Разбудить», «Усыпить на», «Режим
 * пробуждения», у живой — остальные; SNOOZE и WAKE_MODE раскрывают подменю.
 */
enum class RowAction {
    UNSNOOZE, SNOOZE, WAKE_MODE, RENAME, DUPLICATE, COMPANION, FLAG, CLOSE;

    val isSnoozeAction: Boolean get() = this == UNSNOOZE || this == SNOOZE || this == WAKE_MODE
}

typealias Closing = dev.agdroid.core.Closing

fun closing(windows: List<Pair<MacFeed.Window, CatalogSnapshot>>, id: String, window: String): Closing? {
    val snapshot = windows.firstOrNull { it.first.id.equals(window, ignoreCase = true) }?.second ?: return null
    val session = snapshot.workspaces.flatMap { it.sessions }.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: return null
    return Closing(session.id, session.name, window, snapshot.catalogID, SessionAction.companions(snapshot, session.id))
}

fun closing(state: CatalogStream.State, id: String, window: String): Closing? {
    if (!state.servesClose(window)) return null
    return closing(state.windows, id, window)
}

/**
 * Новая сессия: папка из каталога окна или новая по имени (iOS `NewSessionSheet`). Окно выбирается, когда их
 * несколько или когда выбранное окно закрылось: молча в другое окно сессия не уходит. Без окон — почему их нет
 * ([refused] — мак отказал), загрузка — только пока каталог в пути (iOS #1429).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NewSessionSheet(
    windows: List<Pair<MacFeed.Window, CatalogSnapshot>>,
    refused: List<Pair<MacFeed.Window, UiText>>,
    loading: Boolean,
    onPick: (SessionAction, String) -> Unit,
    onDismiss: () -> Unit,
    freshWindows: Set<String> = windows.map { it.first.id.uppercase() }.toSet(),
    knownWindows: List<MacFeed.Window> = windows.map { it.first },
    isWindowLive: (String) -> Boolean = { true },
) {
    var name by remember { mutableStateOf("") }
    // только свежие окна отдают папки и принимают новую папку (iOS `NewSessionSheet.shown`, `destination`)
    val shown = windows.filter { (w, _) -> freshWindows.any { it.equals(w.id, ignoreCase = true) } }
    val listed = if (knownWindows.isNotEmpty()) knownWindows else windows.map { it.first }
    var chosen by remember { mutableStateOf(shown.firstOrNull()?.first?.id ?: listed.firstOrNull()?.id) }
    LaunchedEffect(shown.firstOrNull()?.first?.id, listed.firstOrNull()?.id) {
        if (chosen == null) chosen = shown.firstOrNull()?.first?.id ?: listed.firstOrNull()?.id
    }
    // окно закрылось только когда его нет в списке окон мака (iOS `gone`), не пока оно переподключается
    val gone = chosen != null && listed.none { it.id.equals(chosen, ignoreCase = true) }
    val destination = if (gone) null else chosen?.takeIf { id -> shown.any { it.first.id.equals(id, ignoreCase = true) } }
    val allRefused = listed.isNotEmpty() && listed.all { w -> refused.any { it.first.id.equals(w.id, ignoreCase = true) } }
    val trimmed = name.trim()
    val pickIfLive = { action: SessionAction, window: String ->
        if (isWindowLive(window)) onPick(action, window)
    }
    val createNamed = {
        if (trimmed.isNotEmpty() && destination != null) pickIfLive(SessionAction.NewWorkspace(trimmed), destination)
    }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        LazyColumn(Modifier.fillMaxWidth().imePadding().testTag("new-session"), contentPadding = PaddingValues(bottom = 24.dp)) {
            item { Text(stringResource(R.string.new_session), style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(start = 24.dp, bottom = 8.dp)) }
            if ((listed.isEmpty() && !loading) || allRefused) item {
                val context = LocalContext.current
                Column(Modifier.padding(24.dp).testTag("new-session-unavailable"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (refused.isEmpty()) Text(stringResource(R.string.new_session_no_windows), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    refused.forEach { (window, reason) ->
                        val text = reason.get(context)
                        Text(if (refused.size > 1) "${window.name}: $text" else text, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            else if (shown.isEmpty()) item {
                Row(Modifier.padding(24.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    CircularProgressIndicator(Modifier.size(20.dp)); Text(stringResource(R.string.new_session_loading))
                }
            }
            for ((window, snapshot) in shown) {
                if (listed.size > 1) item { SheetTitle(window.name) }
                val ordered = snapshot.workspaces.sortedBy { if (it.root == true) 0 else 1 }
                items(ordered, key = { "${window.id}:${it.id}" }) { w ->
                    val tint = tintColor(w.tint)
                    ListItem(
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        leadingContent = { Icon(if (w.root == true) Icons.Outlined.Terminal else Icons.Outlined.GridView, null, tint = tint ?: MaterialTheme.colorScheme.onSurfaceVariant) },
                        headlineContent = { Text(if (w.root == true) stringResource(R.string.workspace_root) else w.name, color = tint ?: MaterialTheme.colorScheme.onSurface) },
                        modifier = Modifier.clickable { pickIfLive(SessionAction.New(w.id), window.id) }.testTag("new-session-workspace:${w.name}"),
                    )
                }
            }
            item { SheetTitle(stringResource(R.string.new_session_workspace)) }
            if (gone && listed.isNotEmpty()) item {
                Text(stringResource(R.string.new_session_window_gone), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp).testTag("new-session-window-gone"))
            }
            if (listed.size > 1 || (gone && listed.isNotEmpty())) item {
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listed.forEach { w ->
                        FilterChip(
                            selected = !gone && chosen?.equals(w.id, ignoreCase = true) == true,
                            onClick = { chosen = w.id },
                            label = { Text(w.name) },
                            modifier = Modifier.testTag("new-session-window:${w.id}"),
                        )
                    }
                }
            }
            item {
                OutlinedTextField(name, { name = it }, singleLine = true, label = { Text(stringResource(R.string.workspace_name)) },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { createNamed() }),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).testTag("new-session-workspace-name"))
            }
            item {
                TextButton(onClick = createNamed, enabled = trimmed.isNotEmpty() && destination != null,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp).testTag("new-session-create")) {
                    Text(stringResource(R.string.new_session_create))
                }
            }
        }
    }
}

@Composable
private fun SheetTitle(text: String) {
    Text(text, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 24.dp, top = 16.dp, bottom = 4.dp))
}

@Composable
fun RenameDialog(current: String, onRename: (String) -> Unit, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf(TextFieldValue(current, TextRange(current.length))) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.session_rename_title, current)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it }, singleLine = true, label = { Text(stringResource(R.string.session_name)) },
                    trailingIcon = { ClearButton(name.text) { name = TextFieldValue("") } },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { onRename(name.text.trim()) }),
                    modifier = Modifier.focusOnShow().testTag("rename-field"))
                Text(stringResource(R.string.session_rename_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
        confirmButton = { TextButton(onClick = { onRename(name.text.trim()) }, modifier = Modifier.testTag("rename-do")) { Text(stringResource(R.string.session_rename_do)) } },
    )
}

@Composable
fun CloseDialog(group: Closing, host: String, onClose: () -> Unit, onDismiss: () -> Unit) {
    val text = stringResource(R.string.session_close_text, host) +
        if (group.companions.isEmpty()) "" else " " + stringResource(R.string.session_close_companions, group.companions.joinToString(", ") { it.name })
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.session_close_title, group.name, host)) },
        text = { Text(text, modifier = Modifier.verticalScroll(rememberScrollState())) },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
        confirmButton = {
            TextButton(onClick = onClose, modifier = Modifier.testTag("close-do")) {
                Text(stringResource(R.string.session_terminate), color = MaterialTheme.colorScheme.error)
            }
        },
    )
}

/** Пока мак выполняет действие: список не трогаем, повторно не шлём; «Назад» выходит и отменяет продолжение на UI. */
@Composable
fun WorkingDialog(label: String, onBack: (() -> Unit)? = null) {
    AlertDialog(
        onDismissRequest = { onBack?.invoke() },
        properties = DialogProperties(dismissOnBackPress = onBack != null, dismissOnClickOutside = false),
        confirmButton = {},
        text = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp), modifier = Modifier.testTag("working")) {
                CircularProgressIndicator(Modifier.size(24.dp)); Text(label)
            }
        },
    )
}

@Composable
fun OutcomeDialog(host: String, text: String, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(host) }, text = { Text(text, modifier = Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = { TextButton(onClick = onDismiss, modifier = Modifier.testTag("outcome-ok")) { Text(stringResource(R.string.ok)) } },
    )
}

/** Свои команды мака (iOS `CustomCommandsSheet`): null — ещё загружаются. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CustomCommandsSheet(host: String, names: List<String>?, failure: String?, onRun: (String) -> Unit, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState()).padding(bottom = 24.dp).testTag("custom-commands")) {
            Text(stringResource(R.string.custom_commands), style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(start = 24.dp, bottom = 8.dp))
            when {
                failure != null -> Text(failure, Modifier.padding(horizontal = 24.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                names == null -> CircularProgressIndicator(Modifier.padding(24.dp).size(24.dp))
                names.isEmpty() -> Text(stringResource(R.string.custom_commands_none, host), Modifier.padding(horizontal = 24.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                else -> names.forEach { n ->
                    ListItem(headlineContent = { Text(n) }, colors = ListItemDefaults.colors(containerColor = Color.Transparent), modifier = Modifier.clickable { onRun(n) }.testTag("custom-command:$n"))
                }
            }
        }
    }
}

@Composable
fun HostNameDialog(current: String, onSave: (String) -> Unit, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf(TextFieldValue(current, TextRange(current.length))) }
    val trimmed = name.text.trim()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.host_rename_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it }, singleLine = true, label = { Text(stringResource(R.string.session_name)) },
                    trailingIcon = { ClearButton(name.text) { name = TextFieldValue("") } },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { onSave(trimmed) }),
                    modifier = Modifier.focusOnShow().testTag("host-name-field"))
                Text(stringResource(R.string.session_rename_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
        confirmButton = { TextButton(onClick = { onSave(trimmed) }, modifier = Modifier.testTag("host-name-save")) { Text(stringResource(R.string.save)) } },
    )
}

private data class CreatedWait(val id: String, val window: String)

/**
 * Экран сессий одного хоста с действиями над ними (iOS `SessionsView` + `HostSessions`): один запрос за раз,
 * проверка свежего `checkedClose` и свежий снимок окна при отказе закрытия, перепроверка владельца snooze,
 * уведомление о компаньоне усыплённого родителя и отмена незавершённых UI-действий при выходе с экрана.
 */
@Composable
fun HostSessionsFlow(
    hostName: String,
    hostKey: String,
    stateFlow: StateFlow<CatalogStream.State>,
    focus: String? = null,
    onBack: () -> Unit,
    onOpen: (SessionRow.Item, Boolean?, String?) -> Unit,
    onRetry: () -> Unit,
    onForget: () -> Unit,
    onRenameHost: (() -> Unit)? = null,
    runAction: suspend (arguments: List<String>, operands: List<String>) -> ActionReply,
    refreshWindow: suspend (window: String) -> CatalogSnapshot?,
    answerQuestion: suspend (paneId: String, answer: JsonObject) -> AnswerOutcome,
    initialFolded: Set<String> = emptySet(),
    onFolded: (Set<String>) -> Unit = {},
    panelLink: ((Panels.Tab) -> PageLink)? = null,
    initialPanelFolded: Boolean = true,
    onPanelFolded: (Boolean) -> Unit = {},
    initialPanelTab: String? = null,
    onPanelTab: (String?) -> Unit = {},
    nowSeconds: () -> Double = { System.currentTimeMillis() / 1000.0 },
) {
    val state by stateFlow.collectAsState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val active = remember { AtomicBoolean(true) }
    val actionSeq = remember { AtomicLong(0L) }
    var pendingJob by remember { mutableStateOf<Job?>(null) }
    var answerJob by remember { mutableStateOf<Job?>(null) }
    var asking by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) }
    var creating by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf<SessionRow.Item?>(null) }
    var closingGroup by remember { mutableStateOf<Closing?>(null) }
    var working by remember { mutableStateOf<String?>(null) }
    var outcome by remember { mutableStateOf<String?>(null) }
    var created by remember { mutableStateOf<CreatedWait?>(null) }

    fun cancelInFlight() {
        active.set(false)
        actionSeq.incrementAndGet()
        pendingJob?.cancel(); pendingJob = null
        answerJob?.cancel(); answerJob = null
        working = null
        created = null
    }
    DisposableEffect(Unit) { onDispose { cancelInFlight() } }
    val leave = { cancelInFlight(); onBack() }

    val acting = state.status == CatalogStream.Status.Live && state.fresh && working == null && created == null

    fun launchAction(label: String, block: suspend () -> Unit) {
        pendingJob?.cancel()
        val seq = actionSeq.incrementAndGet()
        working = label
        // LAZY + seq: даже если block завершится синхронно до возврата из launch, pendingJob уже задан и без lateinit
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                block()
            } finally {
                if (active.get() && actionSeq.get() == seq) {
                    working = null
                    pendingJob = null
                }
            }
        }
        pendingJob = job
        job.start()
    }

    fun perform(
        label: String,
        unanswered: String,
        arguments: List<String>,
        operands: List<String> = emptyList(),
        onOk: (ActionReply.Ok) -> Unit = {},
        onRefused: suspend (ActionReply.Refused) -> Unit = { outcome = it.reason.get(context) },
    ) = launchAction(label) {
        val reply = runAction(arguments, operands)
        if (!active.get() || !currentCoroutineContext().isActive) return@launchAction
        when (reply) {
            is ActionReply.Ok -> onOk(reply)
            is ActionReply.Refused -> onRefused(reply)
            ActionReply.TooOld -> outcome = context.getString(R.string.action_too_old, hostName)
            ActionReply.Unanswered -> outcome = unanswered
        }
    }

    fun create(action: SessionAction, window: String) = perform(
        context.getString(R.string.working_creating),
        context.getString(R.string.action_unanswered_create, hostName),
        action.arguments(window),
        onOk = { ok -> ok.id?.let { created = CreatedWait(it, window) } ?: run { outcome = context.getString(R.string.action_not_yet) } },
    )

    fun close(group: Closing) = perform(
        context.getString(R.string.working_closing, group.name),
        context.getString(R.string.action_unanswered_close, hostName, group.name),
        SessionAction.closeArguments(group.id, group.catalog, group.companions.map { it.id }),
        onRefused = { refused ->
            // мак мог отказать до прихода дельты: просим свежий целый снимок окна и перечитываем живой каталог (iOS `HostSessions.close`)
            val freshSnap = refreshWindow(group.window)
            if (!active.get() || !currentCoroutineContext().isActive) return@perform
            val now = if (freshSnap != null) closing(stateFlow.value, group.id, group.window) else null
            if (now != null && SessionAction.companionsChanged(group.companions, now.companions)) closingGroup = now
            else outcome = refused.reason.get(context)
        },
    )

    fun liveSnapshot(window: String): CatalogSnapshot? {
        val current = stateFlow.value
        if (current.status != CatalogStream.Status.Live || !current.isWindowFresh(window)) return null
        return current.windows.firstOrNull { it.first.id.equals(window, ignoreCase = true) }?.second
    }

    fun snooze(row: SessionRow.Item, preset: String?, wake: SnoozeWake?) {
        val snap = liveSnapshot(row.window)
        if (snap == null) {
            outcome = context.getString(R.string.action_catching_up, hostName)
            return
        }
        if (!Snooze.ownerStillMatches(snap, row.session.id, row.snooze?.owner, nowSeconds())) {
            outcome = context.getString(R.string.snooze_changed)
            return
        }
        perform(
            if (preset == null) context.getString(R.string.working_wake_mode) else context.getString(R.string.working_snoozing, row.session.name),
            context.getString(R.string.action_unanswered_snooze, hostName),
            Snooze.snoozeArguments(row.snooze?.owner ?: row.session.id, row.window, preset, wake),
        )
    }

    fun unsnooze(row: SessionRow.Item) {
        val snap = liveSnapshot(row.window)
        if (snap == null) {
            outcome = context.getString(R.string.action_catching_up, hostName)
            return
        }
        if (!Snooze.unsnoozeStillMatches(snap, row.session.id, row.snooze, nowSeconds())) {
            outcome = context.getString(R.string.snooze_changed)
            return
        }
        perform(
            context.getString(R.string.working_unsnoozing, row.session.name),
            context.getString(R.string.action_unanswered_unsnooze, hostName, row.session.name),
            Snooze.unsnoozeArguments(row.session.id, row.window),
        )
    }

    /** Будит сессию, только если один и тот же живой снимок подтверждает удержание и прежнего владельца (iOS `HostSessions.reach`). */
    fun reach(row: SessionRow.Item, then: (woken: Boolean) -> Unit) {
        val snap = liveSnapshot(row.window)
        if (snap == null) {
            if (row.snooze?.held == true) outcome = context.getString(R.string.action_catching_up, hostName)
            else then(false)
            return
        }
        val instant = nowSeconds()
        if (!Snooze.holdsDelivery(snap, row.session.id, instant)) {
            then(false)
            return
        }
        if (!acting) { outcome = context.getString(R.string.action_catching_up, hostName); return }
        if (!Snooze.unsnoozeStillMatches(snap, row.session.id, row.snooze, instant)) {
            outcome = context.getString(R.string.snooze_changed)
            return
        }
        perform(
            context.getString(R.string.working_unsnoozing, row.session.name),
            context.getString(R.string.action_unanswered_unsnooze, hostName, row.session.name),
            Snooze.unsnoozeArguments(row.session.id, row.window),
            onOk = { then(true) },
        )
    }

    // не открылась — говорим почему, окном поверх списка, где бы он ни был прокручен (iOS #1423)
    fun open(row: SessionRow.Item, keeping: Boolean?, preferredPane: String? = row.session.question?.pane) {
        val why = row.session.notOpening(hostName)
        if (why != null) { outcome = why.get(context); return }
        reach(row) { woken ->
            if (!woken) { onOpen(row, keeping, preferredPane); return@reach }
            val now = stateFlow.value.rows.firstOrNull { it is SessionRow.Item && it.session.id.equals(row.session.id, ignoreCase = true) } as? SessionRow.Item
            val gone = if (now == null) context.getString(R.string.session_not_listed) else now.session.notOpening(hostName)?.get(context)
            if (gone != null) outcome = gone else onOpen(now!!, keeping, preferredPane)
        }
    }

    fun ask(row: SessionRow.Item) = reach(row) { asking = row.session.id; note = null }

    val keyChanged = (state.status as? CatalogStream.Status.Refused)?.keyChanged
    if (keyChanged != null) HostKeyMismatchScreen(hostName, pairedFingerprint(hostKey), keyChanged, onBack = leave, onRemove = onForget)
    else SessionsScreen(
        title = hostName, state = state,
        onOpen = { row -> open(row, null) },
        // другой размер на одно открытие (iOS SessionsView `otherSize`): те же правила snooze, что у нажатия
        otherSize = if (ComposePrefs.keepHostSize(context)) R.string.open_phone_size_once else R.string.open_host_size_once,
        onOpenOtherSize = { row -> open(row, !ComposePrefs.keepHostSize(context)) },
        onRetry = onRetry,
        onForget = onForget,
        onRenameHost = onRenameHost,
        onQuestion = ::ask,
        onBack = leave,
        rowActions = { row ->
            if (!acting || !state.isWindowFresh(row.window)) emptyList()
            else {
                // как iOS `offered`: snooze-действия усыплённой, потом действия живой; «Усыпить» — у неусыплённой
                val snoozed = if (row.snooze != null) listOf(RowAction.UNSNOOZE, RowAction.SNOOZE, RowAction.WAKE_MODE) else emptyList()
                if (!row.session.isLive) snoozed
                // флаг — только у мака, который их присылает (iOS: `flagged` не nil); закрытие — только у свежего окна с `checkedClose`
                else snoozed + listOf(RowAction.RENAME, RowAction.DUPLICATE, RowAction.COMPANION) +
                    (if (row.session.flagged != null) listOf(RowAction.FLAG) else emptyList()) +
                    (if (row.snooze == null) listOf(RowAction.SNOOZE) else emptyList()) +
                    (if (state.servesClose(row.window)) listOf(RowAction.CLOSE) else emptyList())
            }
        },
        onSnooze = { row, preset, wake -> snooze(row, preset, wake) },
        onRowAction = { action, row ->
            when (action) {
                RowAction.RENAME -> renaming = row
                RowAction.DUPLICATE -> create(SessionAction.Duplicate(row.session.id, row.session.cwd), row.window)
                RowAction.COMPANION -> create(SessionAction.CompanionOf(row.session.id), row.window)
                RowAction.CLOSE -> closingGroup = closing(stateFlow.value, row.session.id, row.window)
                    ?: run { outcome = context.getString(R.string.action_catching_up, hostName); null }
                RowAction.UNSNOOZE -> unsnooze(row)
                RowAction.FLAG -> {
                    val on = row.session.flagged != true
                    perform(context.getString(if (on) R.string.working_flagging else R.string.working_unflagging, row.session.name),
                        context.getString(R.string.action_unanswered_flag, hostName), SessionAction.flagArguments(row.session, row.window))
                }
                RowAction.SNOOZE, RowAction.WAKE_MODE -> {} // подменю в строке
            }
        },
        onNewSession = if (acting) ({ creating = true }) else null,
        initialFolded = initialFolded,
        onFolded = onFolded,
        panelLink = panelLink,
        onPanelCommand = if (acting) ({ verb, tab ->
            perform(context.getString(if (verb == "close") R.string.working_panel_close else R.string.working_panel_reload),
                context.getString(R.string.action_unanswered_panel, hostName), SessionAction.panelArguments(verb, tab.window, tab.panel.page))
        }) else null,
        initialPanelFolded = initialPanelFolded,
        onPanelFolded = onPanelFolded,
        initialPanelTab = initialPanelTab,
        onPanelTab = onPanelTab,
    )
    if (creating) {
        val isWindowLive: (String) -> Boolean = { window ->
            val live = stateFlow.value
            live.status == CatalogStream.Status.Live && live.isWindowFresh(window) &&
                live.knownWindows.any { it.id.equals(window, ignoreCase = true) }
        }
        NewSessionSheet(
            state.windows, state.refused, state.loading, freshWindows = state.freshWindows, knownWindows = state.knownWindows,
            isWindowLive = isWindowLive,
            onPick = { action, window ->
                if (isWindowLive(window)) { creating = false; create(action, window) }
            },
            onDismiss = { creating = false },
        )
    }
    renaming?.let { row ->
        RenameDialog(row.session.name, onDismiss = { renaming = null }, onRename = { name ->
            renaming = null
            perform(context.getString(R.string.working_renaming, row.session.name),
                context.getString(R.string.action_unanswered_rename, hostName, row.session.name),
                SessionAction.renameArguments(row.session.id, row.window), listOf(name))
        })
    }
    closingGroup?.let { group -> CloseDialog(group, hostName, onClose = { closingGroup = null; close(group) }, onDismiss = { closingGroup = null }) }
    // созданная сессия открывается, как только каталог покажет её живой; компаньон усыплённого родителя остаётся спать (iOS `createdSnoozed`)
    created?.let { wait ->
        WorkingDialog(stringResource(R.string.working_creating), onBack = leave)
        val item = state.rows.firstOrNull {
            it is SessionRow.Item && it.session.id.equals(wait.id, ignoreCase = true) &&
                it.window.equals(wait.window, ignoreCase = true) && (it.session.openable || it.session.isPage)
        } as? SessionRow.Item
        LaunchedEffect(wait, item != null) {
            if (item != null && active.get()) {
                val held = Snooze.holdsDelivery(liveSnapshot(wait.window), item.session.id, nowSeconds()) || item.snooze?.held == true
                created = null
                if (held) outcome = context.getString(R.string.action_created_snoozed)
                else onOpen(item, null, null)
            }
        }
        LaunchedEffect(wait) {
            delay(10_000)
            if (active.get() && created == wait) { created = null; outcome = context.getString(R.string.action_not_yet) }
        }
    }
    working?.let { WorkingDialog(it, onBack = leave) }
    outcome?.let { OutcomeDialog(hostName, it) { outcome = null } }
    // из уведомления: как только сессия появится в списке — её вопрос или терминал
    var focusDone by remember(focus) { mutableStateOf(focus == null) }
    if (!focusDone) {
        val target = state.rows.firstOrNull { it is SessionRow.Item && it.session.id == focus } as? SessionRow.Item
        if (target != null) LaunchedEffect(target.session.id) {
            focusDone = true
            if (target.session.question != null) ask(target)
            else target.session.notOpening(hostName)?.let { outcome = it.get(context) } ?: open(target, null)
        } else if (state.fresh) LaunchedEffect(Unit) {
            // окна мака приходят по одному: сессия может быть в том, что ещё не дошло
            delay(3_000)
            focusDone = true; outcome = context.getString(R.string.session_not_listed)
        }
    }
    val row = asking?.let { id -> state.rows.firstOrNull { it is SessionRow.Item && it.session.id == id } as? SessionRow.Item }
    val question = row?.session?.question
    if (asking != null && question == null && !busy) {
        // вопрос ушёл из каталога: ответили, вернули Claude или истёк
        LaunchedEffect(asking) {
            if (note == null) Toast.makeText(context, context.getString(R.string.question_gone), Toast.LENGTH_SHORT).show()
            asking = null
        }
    }
    // следующий шаг AskUserQuestion — новый ask: старая подпись к нему не относится
    val askId = question?.ask?.get("id")?.toString()
    LaunchedEffect(askId) { if (!busy) note = null }
    if (row != null && question != null) QuestionCard(
        session = row.session.name, question = question, busy = busy, note = note,
        onAnswer = { _, answer ->
            busy = true; note = null
            answerJob?.cancel()
            answerJob = scope.launch {
                val res = answerQuestion(question.pane, answer)
                if (!active.get() || !currentCoroutineContext().isActive) return@launch
                busy = false
                when (res) {
                    AnswerOutcome.Accepted -> { note = context.getString(R.string.answer_sent); Toast.makeText(context, context.getString(R.string.answer_sent), Toast.LENGTH_SHORT).show() }
                    AnswerOutcome.Ended -> note = context.getString(R.string.answer_ended)
                    AnswerOutcome.Misfit -> note = context.getString(R.string.answer_misfit)
                    is AnswerOutcome.Unknown -> note = context.getString(R.string.answer_unknown, res.reason.get(context))
                }
            }
        },
        onOpenSession = { asking = null; open(row, null, question.pane) },
        onDismiss = { asking = null },
    )
}

/**
 * Поле окна в фокусе с первого кадра, курсор в конце имени. Выделять имя нельзя: клавиатура Яндекса не видит
 * выделение, поставленное до её подключения, и вставляет текст в начало. Стереть целиком — кнопкой ✕.
 */
@Composable
private fun Modifier.focusOnShow(): Modifier {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    return focusRequester(focus)
}

@Composable
private fun ClearButton(text: String, onClear: () -> Unit) {
    if (text.isNotEmpty()) androidx.compose.material3.IconButton(onClick = onClear, modifier = Modifier.testTag("field-clear")) {
        Icon(androidx.compose.material.icons.Icons.Filled.Clear, stringResource(R.string.clear))
    }
}

/**
 * Хост показал не тот ключ, что закреплён при сопряжении (iOS HostKeyMismatchView.swift): подключиться всё равно
 * нельзя, только удалить хост и сопрячь заново. Отпечатки можно выделить, чтобы сверить с маком.
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun HostKeyMismatchScreen(name: String, paired: String, presented: String, onBack: () -> Unit, onRemove: () -> Unit) {
    androidx.compose.material3.Scaffold(topBar = {
        androidx.compose.material3.TopAppBar(title = { Text(name) }, navigationIcon = {
            androidx.compose.material3.IconButton(onClick = onBack) {
                androidx.compose.material3.Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back))
            }
        })
    }) { inner ->
        androidx.compose.foundation.layout.Column(Modifier.padding(inner).padding(16.dp).testTag("key-mismatch"),
            verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(12.dp)) {
            androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                androidx.compose.material3.Icon(Icons.Filled.GppBad, null, tint = MaterialTheme.colorScheme.error)
                androidx.compose.foundation.layout.Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.key_changed_title), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.error)
            }
            Text(stringResource(R.string.key_changed_body, name), style = MaterialTheme.typography.bodyMedium)
            androidx.compose.foundation.text.selection.SelectionContainer {
                androidx.compose.foundation.layout.Column(verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(R.string.key_paired), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(paired, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                    androidx.compose.foundation.layout.Spacer(Modifier.height(8.dp))
                    Text(stringResource(R.string.key_presented), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(presented, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace, style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.testTag("mismatch-presented"))
                }
            }
            androidx.compose.material3.Button(onClick = onRemove, modifier = Modifier.testTag("mismatch-remove"),
                colors = androidx.compose.material3.ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError)) { Text(stringResource(R.string.forget)) }
        }
    }
}

/** Отпечаток закреплённого ключа (`"<type> <base64>"`) в том же виде, что у предъявленного. */
fun pairedFingerprint(openSshKey: String): String =
    openSshKey.split(' ').getOrNull(1)?.let { runCatching { dev.agdroid.core.Remote.fingerprint(java.util.Base64.getDecoder().decode(it)) }.getOrNull() }
        ?: openSshKey
