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
import androidx.compose.ui.graphics.Color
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Страницы панели поверх терминала (04 §3.5): последняя сверху, у каждой полоска «× · терминал · ← → ⟳».
 * Скрытая страница живёт дальше (WebView не пересоздаётся), а поверх терминала остаётся кнопка «показать».
 */
@Composable
fun BoxScope.PaneOverlay(pages: PanePages, bars: PageBars = remember { PageBars() }) {
    val shown by pages.shown.collectAsState()
    // контроллеры и счётчики перезагрузок привязаны к номеру выдачи (admission), а не только к UUID:
    // повторная выдача того же UUID между кадрами Compose начинает с чистого состояния
    val controls = remember { mutableMapOf<Long, PageControl>() }
    val texts = remember { mutableMapOf<Long, TextController>() }
    val textLocks = remember { mutableMapOf<Long, Mutex>() }
    val reloads = remember { mutableStateMapOf<Long, Int>() }

    LaunchedEffect(shown) {
        val activeIds = shown.map { it.admission }.toSet()
        controls.keys.retainAll(activeIds)
        texts.keys.retainAll(activeIds)
        textLocks.keys.retainAll(activeIds)
        reloads.keys.retainAll(activeIds)
    }

    LaunchedEffect(pages) {
        pages.admittedCommands.collect { (c, adm) ->
            // команда привязана к выдаче adm: если страницу закрыли и переоткрыли под тем же UUID, старую команду отбрасываем
            val s = pages.shown.value.firstOrNull { it.admission == adm }
            if (s == null) {
                if (c.isText && pages.shown.value.none { it.page.page == c.page }) {
                    pages.result(c.page, c.seq, false, error = "page not shown")
                }
                return@collect
            }
            if (c.isText) {
                val t = texts[adm]
                val isText = s.page.source is PageSource.Text
                val lock = textLocks.getOrPut(adm) { Mutex() }
                // по одной команде на выдачу (без гонки toggle), но не блокируя hide/show и другие выдачи
                launch {
                    lock.withLock {
                        val (ok, text, error) = t.run(c, isText)
                        pages.result(c.page, c.seq, ok, text, error, t?.state?.value, admission = adm)
                    }
                }
                return@collect
            }
            val ctl = controls[adm]
            when (c.action) {
                "hide" -> pages.setHidden(c.page, true, adm)
                "show" -> pages.setHidden(c.page, false, adm)
                "reloadOriginal" -> ctl?.reloadOriginal()
                "reloadCurrent" -> ctl?.reload()
                "back" -> ctl?.back()
                "forward" -> ctl?.forward()
                else -> {} // resize — у телефона всё во весь экран; browser — только по кнопке человека
            }
            pages.applied(c.page, c.seq, adm)
        }
    }

    // видимость берётся из единого состояния презентации (s.state.hidden);
    // только верхняя видимая страница владеет касаниями, фокусом, клавиатурой, полосой, «Назад» и семантикой
    val visible = shown.filter { !it.state.hidden }.map { it.admission }
    val topVisibleAdmission = visible.lastOrNull()
    LaunchedEffect(visible) { bars.hidden = false }
    shown.forEach { s ->
        key(s.admission) {
            val isHidden = s.state.hidden
            val isTopVisible = s.admission == topVisibleAdmission
            val ctl = controls.getOrPut(s.admission) { PageControl() }
            // скрытая страница остаётся в композиции ради состояния WebView, но с нулевым размером (не ловит касания)
            Column(
                (if (isHidden) Modifier.size(0.dp) else Modifier.fillMaxSize())
                    .alpha(if (isHidden) 0f else 1f)
                    .then(if (!isTopVisible) Modifier.clearAndSetSemantics {} else Modifier)
                    .testTag("pane-page")
            ) {
                if (isTopVisible && !bars.hidden) {
                    PageBar(s, ctl,
                        onClose = { pages.closeByUser(s.page.page, s.admission); controls.remove(s.admission); texts.remove(s.admission); textLocks.remove(s.admission); reloads.remove(s.admission) },
                        onHide = { pages.setHidden(s.page.page, true, s.admission) })
                }
                val fw = s.forward
                val onLoad = { l: WebLoad, raw: String? ->
                    // маку — адрес его dev-сервера, а не порт телефона
                    val address = if (fw != null && raw != null) fw.page.origin(raw, fw.port) else raw
                    pages.report(s.page.page, s.admission) {
                        it.copy(load = l.load, title = l.title ?: it.title, error = l.error, address = address ?: it.address,
                            canGoBack = l.canGoBack, canGoForward = l.canGoForward)
                    }
                }
                if (s.page.source is PageSource.Text) {
                    val t = texts.getOrPut(s.admission) {
                        TextController(s.page.textLog != null, s.page.textLog?.follow == true, s.page.textSeed, (s.page.source as PageSource.Text).path).also { t ->
                            t.onChange = { st -> pages.report(s.page.page, s.admission) { it.copy(text = st) } }
                            pages.report(s.page.page, s.admission) { it.copy(text = t.state.value) }
                        }
                    }
                    ctl.reloadOriginal = { reloads[s.admission] = (reloads[s.admission] ?: 0) + 1 }
                    key(reloads[s.admission]) { TextPageView(s.page, { path -> pages.fetch(s.page.page, path) },
                        s.page.textLog?.let { { stamp -> pages.tail(s.page.page, stamp) } }, t, Modifier.weight(1f), active = isTopVisible, onLoad = onLoad) }
                } else {
                    // проброс: WebView видит ту же ссылку с портом телефона
                    val shownPage = if (fw != null) s.page.copy(source = PageSource.Url(fw.url)) else s.page
                    PageWeb(shownPage, { path -> pages.fetch(s.page.page, path) }, Modifier.weight(1f), showNavigation = false, control = ctl, onLoad = onLoad,
                        bridge = { request -> pages.bridge(s.page.page, request) },
                        stillOpen = { pages.shown.value.any { it.page.page == s.page.page } },
                        onBars = { hideBars -> if (pages.isTopVisible(s.admission)) bars.hidden = hideBars },
                        takesBack = isTopVisible, active = isTopVisible)
                }
            }
        }
    }
    // все страницы скрыты — кнопка вернуть верхнюю; две скрытые — меню, иначе нижняя осталась бы недоступна (iOS PageLayer `pageButton`)
    val top = shown.lastOrNull()?.takeIf { shown.all { s -> s.state.hidden } }
    if (top != null) {
        var pick by remember { mutableStateOf(false) }
        fun show(s: PanePages.Shown) { pages.setHidden(s.page.page, false, s.admission) }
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
        val web = s.page.source is PageSource.Url || s.page.source is PageSource.File || s.page.source is PageSource.Forwarded || s.page.markdownLinks != null
        if (web && s.page.navigation) {
            IconButton(onClick = { ctl.back() }, enabled = s.state.canGoBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.page_back)) }
            IconButton(onClick = { ctl.forward() }, enabled = s.state.canGoForward) { Icon(Icons.AutoMirrored.Filled.ArrowForward, stringResource(R.string.page_forward)) }
        }
        IconButton(onClick = { ctl.reload() }) { Icon(Icons.Filled.Refresh, stringResource(R.string.page_reload)) }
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
