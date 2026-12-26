package dev.agdroid.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.agdroid.R
import dev.agdroid.core.Panels
import dev.agdroid.ssh.PageLink
import kotlinx.coroutines.delay

/**
 * Панели окон мака под списком сессий (iOS `SidebarPanelDock.swift`, `PageLayer.swift`, #1372), как мак держит панель
 * окна над низом боковой колонки: вкладка на окно, заголовок сворачивает док только на телефоне. Страница грузится,
 * пока док развёрнут и список на экране; поиск прячет док, не закрывая страницу. Меню заголовка — перезагрузка и
 * закрытие панели на маке.
 */
@Composable
fun PanelDock(
    tabs: List<Panels.Tab>,
    shown: Panels.Tab,
    named: Boolean,
    folded: Boolean,
    live: Boolean,
    hidden: Boolean,
    onToggle: () -> Unit,
    onChoose: (String) -> Unit,
    /** `reload` или `close` панели на маке; null — сейчас мак не принимает команд, меню неактивно. */
    onCommand: ((String) -> Unit)?,
    link: (Panels.Tab) -> PageLink,
    /** Доступная высота под шапкой списка сессий для расчёта потолка страницы (в альбоме оставляет место списку). */
    availableHeight: Dp = LocalConfiguration.current.screenHeightDp.dp,
) {
    val density = LocalDensity.current
    val navBottomDp = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding().value
    var chromeDp by remember(tabs.size > 1) { mutableStateOf(if (tabs.size > 1) 104f else 48f) }
    val pageHeight = Panels.pageHeightDp(shown.panel.height, availableHeight.value, chromeDp + navBottomDp).dp
    var title by remember(shown.window, shown.panel.page) { mutableStateOf<String?>(null) }
    Column((if (hidden) Modifier.height(0.dp).clipToBounds() else Modifier)
        .fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer).navigationBarsPadding().testTag("panel-dock")) {
        Column(Modifier.fillMaxWidth().onSizeChanged { chromeDp = with(density) { it.height.toDp().value } }) {
            HorizontalDivider()
            if (tabs.size > 1) {
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp).testTag("panel-tabs")) {
                    tabs.forEachIndexed { i, tab ->
                        SegmentedButton(selected = tab.window == shown.window, onClick = { onChoose(tab.window) },
                            shape = SegmentedButtonDefaults.itemShape(i, tabs.size)) { Text(tab.name, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    }
                }
            }
            Header(
                title = if (named) "${shown.name} · ${title ?: shown.panel.title}" else title ?: shown.panel.title,
                folded = folded,
                canReload = shown.panel.error == null,
                onToggle = onToggle,
                onCommand = onCommand,
            )
        }
        if (!folded) Box(Modifier.fillMaxWidth().height(pageHeight).clipToBounds().testTag("panel-page")) {
            val error = shown.panel.error
            when {
                error != null -> CatalogFailure(Panels.catalogErrorDetail(shown.panel))
                !live -> CircularProgressIndicator(Modifier.align(Alignment.Center).testTag("panel-reconnecting"))
                else -> PanelPage(shown, link, onCommand, onTitle = { title = it })
            }
        }
    }
}

@Composable
private fun Header(title: String, folded: Boolean, canReload: Boolean, onToggle: () -> Unit, onCommand: ((String) -> Unit)?) {
    var menu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f).clickable(onClick = onToggle).padding(vertical = 12.dp).testTag("panel-title"),
            style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        Box {
            IconButton(onClick = { menu = true }, enabled = onCommand != null, modifier = Modifier.testTag("panel-menu")) {
                Icon(Icons.Outlined.MoreVert, stringResource(R.string.panel_actions))
            }
            DropdownMenu(menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text(stringResource(R.string.page_reload)) }, leadingIcon = { Icon(Icons.Outlined.Refresh, null) },
                    enabled = canReload, onClick = { menu = false; onCommand?.invoke("reload") }, modifier = Modifier.testTag("panel-reload"))
                DropdownMenuItem(text = { Text(stringResource(R.string.panel_close)) }, leadingIcon = { Icon(Icons.Outlined.Close, null) },
                    onClick = { menu = false; onCommand?.invoke("close") }, modifier = Modifier.testTag("panel-close"))
            }
        }
        IconButton(onClick = onToggle, modifier = Modifier.testTag("panel-fold")) {
            Icon(Icons.Outlined.ExpandMore, stringResource(if (folded) R.string.expand else R.string.collapse),
                Modifier.size(20.dp).rotate(if (folded) 180f else 0f), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** Страница панели: свой захват на каждую страницу панели и каждую попытку; перезагрузка на маке грузит файл заново. */
@Composable
private fun PanelPage(tab: Panels.Tab, makeLink: (Panels.Tab) -> PageLink, onCommand: ((String) -> Unit)?, onTitle: (String?) -> Unit) {
    var attempt by remember(tab.window, tab.panel.page) { mutableIntStateOf(0) }
    val link = remember(tab.window, tab.panel.page, attempt) { makeLink(tab) }
    DisposableEffect(link) { link.start(); onDispose { link.close() } }
    val phase by link.state.collectAsState()
    val isLive = phase is PageLink.Phase.Live
    var refusal by remember(link) { mutableStateOf<String?>(null) }
    LaunchedEffect(isLive) { if (!isLive) refusal = null }
    LaunchedEffect(refusal) { if (refusal != null) { delay(Panels.REFUSAL_MS); refusal = null } }
    val ctx = LocalContext.current
    Box(Modifier.fillMaxSize()) {
        val page = when (val p = phase) {
            is PageLink.Phase.Live -> p.page
            is PageLink.Phase.Reconnecting -> p.page
            else -> null
        }
        // новый захват (обрыв канала) грузит страницу заново: мак мог перезагрузить панель, пока канала не было
        if (page != null) key(tab.panel.reload, page.token) {
            PageWeb(
                page, link::fetch,
                showNavigation = false,
                bridge = { req -> link.bridge(req, page.token) },
                interactive = isLive,
                canReload = isLive && onCommand != null,
                onReload = { onCommand?.invoke("reload") },
                isBridgeLive = { link.isLive(page.token) },
                onRefused = { if (it in Panels.phoneRefusals) refusal = it },
                refusesText = true,
                takesBack = false,
                onClose = { onCommand?.invoke("close") },
                onLoad = { load, _ -> if (load.title != null) onTitle(load.title) },
            )
        }
        // три состояния поверх страницы (iOS SidebarPanelDock.swift:115-140): загрузка/переподключение, локальный повтор захвата, закрыта
        when (val p = phase) {
            is PageLink.Phase.Failed -> Failure(
                message = p.reason.get(ctx),
                retry = { attempt++ },
                tag = "panel-attach-error",
                retryTag = "panel-retry",
            )
            PageLink.Phase.Gone -> Failure(stringResource(R.string.panel_gone), tag = "panel-gone")
            PageLink.Phase.Opening, is PageLink.Phase.Reconnecting ->
                CircularProgressIndicator(Modifier.align(Alignment.Center).testTag("panel-reconnecting"))
            is PageLink.Phase.Live -> {}
        }
        refusal?.let { why ->
            Surface(color = MaterialTheme.colorScheme.surfaceContainerHighest, modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                .clickable { refusal = null }.testTag("panel-refusal")) {
                Row(Modifier.padding(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.WarningAmber, null, Modifier.size(18.dp))
                    Text(why, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
private fun CatalogFailure(detail: String?) =
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 6.dp).testTag("panel-catalog-error"),
        verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            stringResource(R.string.panel_unavailable),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        if (detail != null) {
            Text(
                detail,
                Modifier.padding(top = 4.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }

@Composable
private fun Failure(message: String, retry: (() -> Unit)? = null, tag: String = "panel-error", retryTag: String = "panel-retry") =
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 4.dp).testTag(tag),
        verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        if (retry != null) TextButton(onClick = retry, modifier = Modifier.testTag(retryTag)) { Text(stringResource(R.string.retry)) }
    }
