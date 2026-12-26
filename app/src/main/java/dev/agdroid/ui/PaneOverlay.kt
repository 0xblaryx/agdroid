package dev.agdroid.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.Web
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.agdroid.R
import dev.agdroid.core.Presentation
import dev.agdroid.core.FormDraft
import dev.agdroid.core.answer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.setValue
import dev.agdroid.core.PageSource
import dev.agdroid.ssh.PanePages
import dev.agdroid.ssh.PresentStream
import kotlinx.coroutines.delay

/**
 * Страницы панели поверх терминала (04 §3.5): последняя сверху, у каждой полоска «× · терминал · ← → ⟳».
 * Скрытая страница живёт дальше (WebView не пересоздаётся), а поверх терминала остаётся кнопка «показать».
 */
@Composable
fun BoxScope.PaneOverlay(pages: PanePages, bars: PageBars = remember { PageBars() }) {
    val shown by pages.shown.collectAsState()
    val hidden = remember { mutableStateMapOf<Long, Boolean>() }
    val controls = remember { mutableMapOf<Long, PageControl>() }

    val texts = remember { mutableMapOf<Long, TextController>() }
    val reloads = remember { mutableStateMapOf<Long, Int>() }

    // Управляющие команды (hide/show/reload/back/forward) применяются напрямую, как в iOS PanePages.swift:375-399:
    // протокольный reloadOriginal немедленно меняет WebView и освобождает зависшую текстовую JS-оценку.
    LaunchedEffect(pages) {
        for (bound in pages.controlCommands) {
            val id = bound.instanceId
            val cur = pages.shown.value.firstOrNull { it.instanceId == id }
            if (cur == null || !pages.isCurrentAdmission(id, bound.gen)) continue
            val c = bound.command
            val ctl = controls[id]
            val pinned = cur.pinnedError != null
            when (c.action) {
                "hide" -> hidden[id] = true
                "show" -> hidden[id] = false
                "reloadOriginal" -> if (!pinned) {
                    if (cur.page.source is PageSource.Text) reloads[id] = (reloads[id] ?: 0) + 1
                    else ctl?.reloadOriginal()
                }
                "reloadCurrent" -> if (!pinned) {
                    if (cur.page.source is PageSource.Text) reloads[id] = (reloads[id] ?: 0) + 1
                    else ctl?.reload()
                }
                "back" -> if (!pinned) ctl?.back()
                "forward" -> if (!pinned) ctl?.forward()
                else -> {} // resize — у телефона всё во весь экран; browser — только по кнопке человека
            }
            if (!pages.isCurrentAdmission(id, bound.gen)) continue
            pages.report(id) { it.copy(hidden = hidden[id] == true) }
            pages.applied(id, c.seq)
        }
    }

    // Панели возвращаются только при смене верхнего видимого открытия (instanceId) или закреплении отказа на нём
    val visiblePages = shown.filter { hidden[it.instanceId] != true }
    val topVisible = visiblePages.lastOrNull()
    val topVisibleId = topVisible?.instanceId
    LaunchedEffect(topVisibleId, topVisible?.pinnedError != null) { bars.hidden = false }
    shown.forEach { s ->
        key(s.instanceId) {
            val id = s.instanceId
            if (!s.page.persistent) {
                // Очистка временного профиля привязана к снятию открытия в PanePages, а не к жизни PaneOverlay:
                // при выходе с экрана терминала композиция снимается раньше асинхронного PresentStream.close().
                val profileKey = PageProfiles.key(s.page.page, id)
                remember(id) {
                    pages.registerCleanup(id) {
                        val main = android.os.Looper.getMainLooper()
                        if (android.os.Looper.myLooper() == main) PageProfiles.drop(profileKey)
                        else android.os.Handler(main).post { PageProfiles.drop(profileKey) }
                    }
                    true
                }
            }
            val textQueue = remember(id) { pages.textQueueFor(id) }
            LaunchedEffect(id, textQueue) {
                for (bound in textQueue) {
                    val c = bound.command
                    val cur = pages.shown.value.firstOrNull { it.instanceId == id }
                    if (cur == null || !pages.isCurrentAdmission(id, bound.gen)) continue
                    val t = texts[id]
                    try {
                        val (ok, text, error) = t.run(c, cur.page.source is PageSource.Text)
                        pages.result(bound, ok, text, error, t?.state?.value)
                    } catch (_: TextViewReplaced) {
                        // WebView сменился по Reload: завершаем старую команду без срыва очереди открытия
                        pages.result(bound, ok = false, error = "reloaded", state = t?.state?.value)
                    }
                }
            }
            DisposableEffect(id) {
                onDispose {
                    controls.remove(id)
                    texts.remove(id)?.dispose()
                    hidden.remove(id)
                    reloads.remove(id)
                }
            }
            val isHidden = hidden[id] == true
            val isTopVisible = !isHidden && id == topVisibleId
            val ctl = controls.getOrPut(id) { PageControl() }
            // Скрытый слот сжат в 0×0 и обрезан (без предшествующего fillMaxSize), чтобы его полоса и экран отказа
            // вообще не участвовали в hit-testing над нижней страницей или терминалом, сохраняя композицию WebView
            Column(
                (if (isHidden) Modifier.requiredSize(0.dp).clipToBounds().alpha(0f) else Modifier.fillMaxSize())
                    .then(if (!isTopVisible) Modifier.clearAndSetSemantics {} else Modifier)
                    .testTag("pane-page")
            ) {
                if (!isHidden && !bars.hidden) {
                    PageBar(s, ctl,
                        onClose = { pages.closeByUser(id) },
                        onHide = { hidden[id] = true; pages.report(id) { it.copy(hidden = true) } })
                }
                val fw = s.forward
                val onLoad = { l: WebLoad, raw: String? ->
                    // маку — адрес его dev-сервера, а не порт телефона
                    val address = if (fw != null && raw != null) fw.page.origin(raw, fw.port) else raw
                    pages.report(id) {
                        it.copy(load = l.load, title = l.title ?: it.title, error = l.error, address = address ?: it.address,
                            canGoBack = l.canGoBack, canGoForward = l.canGoForward)
                    }
                }
                if (s.page.source is PageSource.Text) {
                    val t = texts.getOrPut(id) {
                        TextController(s.page.textLog != null, s.page.textLog?.follow == true, s.page.textSeed, (s.page.source as PageSource.Text).path).also { t ->
                            t.onChange = { st -> pages.report(id) { it.copy(text = st) } }
                            pages.report(id) { it.copy(text = t.state.value) }
                        }
                    }
                    ctl.reloadOriginal = { reloads[id] = (reloads[id] ?: 0) + 1 }
                    key(reloads[id]) { TextPageView(s.page, { path -> pages.fetch(id, path) },
                        s.page.textLog?.let { { stamp -> pages.tail(id, stamp) } }, t, Modifier.weight(1f), active = isTopVisible, onLoad = onLoad) }
                } else {
                    // проброс: WebView видит ту же ссылку с портом телефона
                    val shownPage = if (fw != null) s.page.copy(source = PageSource.Url(fw.url)) else s.page
                    PageWeb(shownPage, { path -> pages.fetch(id, path) }, Modifier.weight(1f), showNavigation = false, control = ctl, onLoad = onLoad,
                        bridge = { request -> pages.bridge(id, request) },
                        stillOpen = { pages.shown.value.any { it.instanceId == id } },
                        onBars = { hiddenBars -> if (isTopVisible) bars.hidden = hiddenBars },
                        takesBack = isTopVisible,
                        reloadTrigger = s.forwardReload,
                        pinnedError = s.pinnedError?.get(LocalContext.current),
                        profileKey = PageProfiles.key(s.page.page, id))
                }
            }
        }
    }
    // все страницы скрыты — кнопка вернуть верхнюю; две скрытые — меню, иначе нижняя осталась бы недоступна (iOS PageLayer `pageButton`)
    val top = shown.lastOrNull()?.takeIf { shown.all { s -> hidden[s.instanceId] == true } }
    if (top != null) {
        var pick by remember { mutableStateOf(false) }
        fun show(s: PanePages.Shown) { hidden[s.instanceId] = false; pages.report(s.instanceId) { it.copy(hidden = false) } }
        Box(Modifier.align(Alignment.TopEnd).padding(8.dp)) {
        Surface(Modifier.testTag("page-show").clickable { if (shown.size > 1) pick = true else show(top) },
            shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.secondaryContainer) {
            Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Web, null, Modifier.size(18.dp))
                Text(top.page.identity, Modifier.padding(start = 8.dp).width(160.dp), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.labelLarge)
            }
        }
        androidx.compose.material3.DropdownMenu(pick, { pick = false }) {
            shown.reversed().forEach { s ->
                // у двух страниц может быть одно имя: каждая говорит, какое место занимает
                androidx.compose.material3.DropdownMenuItem(
                    text = { Text(stringResource(when (s.slot) { "session" -> R.string.page_slot_session; dev.agdroid.ssh.PanePages.LINK -> R.string.page_slot_link; else -> R.string.page_slot_pane }, s.page.identity),
                        maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    onClick = { pick = false; show(s) }, modifier = Modifier.testTag("page-show:${s.slot}"))
            }
        }
        }
    }
}

@Composable
private fun PageBar(s: PanePages.Shown, ctl: PageControl, onClose: () -> Unit, onHide: () -> Unit) {
    Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer).padding(horizontal = 4.dp).testTag("page-bar"),
        verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onClose, Modifier.testTag("page-close")) { Icon(Icons.Filled.Close, stringResource(R.string.page_close)) }
        IconButton(onClick = onHide) { Icon(Icons.Outlined.Terminal, stringResource(R.string.page_hide)) }
        Text(s.state.title?.takeIf { it.isNotBlank() } ?: s.page.identity, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.titleSmall)
        val pinned = s.pinnedError != null
        val web = s.page.source is PageSource.Url || s.page.source is PageSource.File || s.page.source is PageSource.Forwarded || s.page.markdownLinks != null
        if (web && s.page.navigation) {
            IconButton(onClick = { ctl.back() }, enabled = !pinned && s.state.canGoBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.page_back)) }
            IconButton(onClick = { ctl.forward() }, enabled = !pinned && s.state.canGoForward) { Icon(Icons.AutoMirrored.Filled.ArrowForward, stringResource(R.string.page_forward)) }
        }
        IconButton(onClick = { ctl.reload() }, enabled = !pinned) { Icon(Icons.Filled.Refresh, stringResource(R.string.page_reload)) }
    }
}

/**
 * Вопрос `agtermctl ask` (02 §2.7), как карточка iOS: заголовок, текст, поле ввода или список со строкой «Другое»,
 * кнопки вопроса. Кнопка неактивна, пока мак такой ответ не примет. После ответа — «Ответ отправлен» до ask.dismiss.
 * Закрыть мимо кнопок нельзя: отвечает только кнопка.
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun AskDialog(stream: PresentStream) {
    val ask by stream.ask.collectAsState()
    val sent by stream.sent.collectAsState()
    val a = ask ?: return
    var draft by androidx.compose.runtime.remember(a) { androidx.compose.runtime.mutableStateOf(FormDraft.of(a.input, a.choices)) }
    val deadline = androidx.compose.runtime.remember(a) { a.remaining?.let { System.currentTimeMillis() + (it * 1000).toLong() } }
    var now by androidx.compose.runtime.remember(a) { androidx.compose.runtime.mutableLongStateOf(System.currentTimeMillis()) }
    if (deadline != null) LaunchedEffect(a) {
        while (true) {
            now = System.currentTimeMillis()
            if (now >= deadline) { stream.expire(a); break }
            delay(minOf(1000, deadline - now))
        }
    }
    androidx.compose.ui.window.Dialog(onDismissRequest = {}, properties = androidx.compose.ui.window.DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false)) {
        Surface(shape = RoundedCornerShape(28.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.testTag("ask")) {
            Column(Modifier.padding(24.dp)) {
                Column(Modifier.weight(1f, fill = false).verticalScroll(androidx.compose.foundation.rememberScrollState())) {
                    Text(a.title, style = MaterialTheme.typography.headlineSmall)
                    a.message?.takeIf { it.isNotBlank() }?.let {
                        Text(it, Modifier.padding(top = 12.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    AskFormFields(a, draft, enabled = !sent) { draft = it }
                }
                if (sent) {
                    Text(stringResource(R.string.ask_sent), Modifier.padding(top = 20.dp).testTag("ask-sent"),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    if (deadline != null) {
                        val left = ((deadline - now + 999) / 1000).coerceAtLeast(0)
                        Text(stringResource(R.string.ask_closes_in, "%d:%02d".format(left / 60, left % 60)), Modifier.padding(top = 16.dp),
                            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    androidx.compose.foundation.layout.FlowRow(Modifier.fillMaxWidth().padding(top = 16.dp),
                        horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp, Alignment.End),
                        verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)) {
                        a.buttons.forEach { b ->
                            val answer = a.answer(b.id, draft)
                            val destructive = b.id == a.destructiveId
                            val m = Modifier.testTag("ask:${b.id}")
                            val onClick = { answer?.let { stream.answer(a, it) }; Unit }
                            if (b.id == a.defaultId) {
                                androidx.compose.material3.Button(onClick, m, enabled = answer != null,
                                    colors = if (destructive) androidx.compose.material3.ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error) else androidx.compose.material3.ButtonDefaults.buttonColors()) { Text(b.label) }
                            } else {
                                TextButton(onClick, m, enabled = answer != null) {
                                    Text(b.label, color = if (destructive && answer != null) MaterialTheme.colorScheme.error else Color.Unspecified)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AskFormFields(a: Presentation.Ask, draft: FormDraft, enabled: Boolean, onChange: (FormDraft) -> Unit) {
    a.input?.let { f ->
        androidx.compose.material3.OutlinedTextField(
            value = draft.text, onValueChange = { onChange(draft.withText(it)) }, enabled = enabled,
            singleLine = !f.multiline, minLines = if (f.multiline) 3 else 1, maxLines = if (f.multiline) 8 else 1,
            placeholder = f.placeholder?.let { p -> { Text(p) } },
            modifier = Modifier.fillMaxWidth().padding(top = 16.dp).testTag("ask-input"),
        )
    }
    a.choices?.let { list ->
        Column(Modifier.padding(top = 8.dp)) {
            list.items.forEachIndexed { i, c ->
                Row(Modifier.fillMaxWidth().clickable(enabled = enabled) { onChange(draft.toggle(i)) }.padding(vertical = 4.dp).testTag("ask-choice:${c.id}"),
                    verticalAlignment = Alignment.CenterVertically) {
                    Mark(c.id in draft.checked, list.multiple, enabled) { onChange(draft.toggle(i)) }
                    Column(Modifier.padding(start = 8.dp)) {
                        Text(c.label, style = MaterialTheme.typography.bodyLarge)
                        c.subtitle?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    }
                }
            }
            list.other?.let { hint ->
                // отмечает только сам кружок: касание поля ставит курсор и не снимает набранный ответ
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 4.dp)) {
                    Box(Modifier.testTag("ask-other-mark")) { Mark(draft.otherSelected, list.multiple, enabled && draft.otherEnabled) { onChange(draft.toggle(list.items.size)) } }
                    androidx.compose.material3.OutlinedTextField(draft.text, { onChange(draft.withText(it)) }, Modifier.padding(start = 8.dp).fillMaxWidth().testTag("ask-other"),
                        enabled = enabled, singleLine = true, placeholder = { Text(hint) })
                }
            }
        }
    }
}

@Composable
private fun Mark(checked: Boolean, multiple: Boolean, enabled: Boolean, onClick: () -> Unit) =
    if (multiple) androidx.compose.material3.Checkbox(checked, { onClick() }, enabled = enabled)
    else androidx.compose.material3.RadioButton(checked, onClick, enabled = enabled)

/** Спрятаны ли панели вокруг страницы панели: её полоса, а заодно и панели терминала под ней. */
class PageBars {
    var hidden by mutableStateOf(false)
}
