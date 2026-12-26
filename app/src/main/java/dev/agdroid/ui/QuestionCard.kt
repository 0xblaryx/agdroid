package dev.agdroid.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.agdroid.R
import dev.agdroid.core.AskDraft
import dev.agdroid.core.CatalogQuestion
import dev.agdroid.core.PresentationAsk
import dev.agdroid.core.QuestionSource
import dev.agdroid.core.askId
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject

/** Ресурс подписи известной кнопки хоста; незнакомая (null) показывается как есть. */
fun buttonLabelRes(label: String): Int? = when (label) {
    "In Claude" -> R.string.btn_in_claude
    "Send" -> R.string.btn_send
    "Next" -> R.string.btn_next
    "Other" -> R.string.btn_other
    "OK" -> R.string.btn_ok
    "Cancel" -> R.string.btn_cancel
    else -> null
}

/** Подпись кнопки хоста на языке приложения. */
@Composable
fun buttonLabel(label: String): String = buttonLabelRes(label)?.let { stringResource(it) } ?: label

/** «Claude Code · 1 of 2» → по шаблону языка ([of] — «%1$s из %2$s»). */
fun stepLabel(message: String, of: String): String =
    message.replace(Regex("(\\d+) of (\\d+)")) { m -> of.format(m.groupValues[1], m.groupValues[2]) }

/** Остаток до срока вопроса: «59:58», «1:02:03»; null — срока нет. */
fun countdown(expires: Double?, nowMs: Long): String? {
    expires ?: return null
    val left = ((expires * 1000 - nowMs) / 1000).toLong().coerceAtLeast(0)
    val h = left / 3600; val m = left % 3600 / 60; val s = left % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

/**
 * Карточка удержанного вопроса Claude (docs/protocol/02 §3.3, iOS `QuestionSheet.swift:78-123`).
 * Привязана к конкретному предложению `(pane, askId, owner, offer)`: хранит черновик при обрыве связи или
 * недоступном окне, различает закрытое окно, отказ окна и ответ хоста, и никогда не переотправляет ответ сама.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QuestionCard(
    session: String,
    question: CatalogQuestion,
    busy: Boolean,
    note: String?,
    onAnswer: (button: String, answer: JsonObject) -> Unit,
    onOpenSession: () -> Unit,
    onDismiss: () -> Unit,
    source: QuestionSource = QuestionSource.Current(question),
    endedNote: String? = null,
) {
    val context = LocalContext.current
    val ask = PresentationAsk.of(question.ask)
    if (ask == null) {
        AlertDialog(onDismissRequest = onDismiss, title = { Text(stringResource(R.string.question_in, dev.agdroid.core.TextSymbols.plain(session))) },
            text = { Text(stringResource(R.string.question_cannot_show)) },
            confirmButton = { TextButton(onClick = onOpenSession) { Text(stringResource(R.string.open_session)) } },
            dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) } })
        return
    }
    // черновик привязан к конкретному предложению: переживает Reconnecting/Unavailable/ошибки, но не чужой offer
    val draft = remember(question.pane, ask.id, ask.owner, ask.offer) { AskDraft(ask) }
    var tick by remember(question.pane, ask.id, ask.owner, ask.offer) { mutableIntStateOf(0) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(question.expires) { while (question.expires != null) { now = System.currentTimeMillis(); delay(1000) } }

    val waiting: String? = when (source) {
        QuestionSource.Reconnecting -> stringResource(R.string.question_reconnecting)
        is QuestionSource.Unavailable -> source.reason.get(context)
        QuestionSource.WindowClosed, is QuestionSource.Current -> null
    }
    val liveMatches = source is QuestionSource.Current && source.question != null &&
        source.question.pane.equals(question.pane, ignoreCase = true) &&
        source.question.askId() == ask.id &&
        (PresentationAsk.of(source.question.ask)?.let { it.owner == ask.owner && it.offer == ask.offer } ?: true)
    val ended: String? = when {
        endedNote != null -> endedNote
        source is QuestionSource.WindowClosed -> stringResource(R.string.question_window_closed)
        !busy && source is QuestionSource.Current && !liveMatches -> stringResource(R.string.answer_ended)
        else -> null
    }
    val interactive = !busy && waiting == null

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        modifier = Modifier.testTag("question")) {
        tick.let { _ ->
            Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 16.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val of = stringResource(R.string.step_of)
                    val left = countdown(question.expires, now)?.let { stringResource(R.string.time_left, it) }
                    val head = listOfNotNull(dev.agdroid.core.TextSymbols.plain(session), ask.message?.let { stepLabel(it, of) }, left)
                    Text(head.joinToString(" · "), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f))
                    TextButton(
                        onClick = onOpenSession,
                        enabled = waiting == null && source !is QuestionSource.WindowClosed,
                        modifier = Modifier.testTag("question-open-session"),
                    ) { Text(stringResource(R.string.open_session)) }
                }
                Text(ask.title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(bottom = 8.dp))
                question.context?.takeIf { it.isNotBlank() }?.let { QuestionExcerpt(it) }
                if (ended != null) {
                    Text(ended, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 6.dp, bottom = 8.dp).testTag("question-ended"))
                } else {
                    waiting?.let {
                        Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 2.dp, bottom = 4.dp).testTag("question-waiting"))
                        if (source is QuestionSource.Reconnecting) LinearProgressIndicator(Modifier.fillMaxWidth().padding(bottom = 6.dp))
                    }
                    val c = ask.choices
                    c?.choices?.forEach { o ->
                        ChoiceRow(o.label, o.subtitle, c.multiple, o.id in draft.selected, interactive, "choice:${o.id}") { draft.toggle(o.id); tick++ }
                    }
                    if (c?.other != null) {
                        ChoiceRow(buttonLabel(c.other), null, c.multiple, draft.otherOn, interactive, "choice:other") { draft.toggleOther(); tick++ }
                        if (draft.otherOn) OutlinedTextField(draft.text, { draft.text = it; tick++ }, enabled = interactive,
                            modifier = Modifier.fillMaxWidth().testTag("other-field"),
                            placeholder = { Text(stringResource(R.string.own_option)) })
                    }
                    if (ask.input != null) OutlinedTextField(draft.text, { draft.text = it; tick++ }, enabled = interactive,
                        modifier = Modifier.fillMaxWidth().testTag("input-field"),
                        singleLine = ask.input.mode == "line", placeholder = { ask.input.placeholder?.let { Text(it) } })
                    val main = ask.buttons.firstOrNull { it.id != ask.cancelID }?.id
                    val why = main?.let(draft::problem)?.get(context)
                    val status = note ?: if (busy) stringResource(R.string.sending) else why
                    status?.let { Text(it, style = MaterialTheme.typography.bodyMedium,
                        color = if (note != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.tertiary,
                        modifier = Modifier.padding(top = 6.dp).testTag("question-note")) }
                    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 4.dp))
                    Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                        ask.buttons.forEach { b ->
                            val enabled = interactive && draft.problem(b.id) == null
                            val send = { draft.answer(b.id)?.let { onAnswer(b.id, it) }; Unit }
                            if (b.id == ask.cancelID) OutlinedButton(onClick = send, enabled = enabled, modifier = Modifier.testTag("ask-button:${b.id}")) { Text(buttonLabel(b.label)) }
                            else Button(onClick = send, enabled = enabled, modifier = Modifier.testTag("ask-button:${b.id}")) { Text(buttonLabel(b.label)) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ChoiceRow(label: String, subtitle: String?, multiple: Boolean, on: Boolean, enabled: Boolean, tag: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onClick).testTag(tag), verticalAlignment = Alignment.CenterVertically) {
        if (multiple) Checkbox(on, { onClick() }, enabled = enabled) else RadioButton(on, onClick, enabled = enabled)
        Column {
            Text(label)
            subtitle?.takeIf { it.isNotBlank() }?.let { Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
}
