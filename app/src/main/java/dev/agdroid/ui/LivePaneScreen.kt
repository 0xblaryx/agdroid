package dev.agdroid.ui

import androidx.compose.foundation.layout.RowScope
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import dev.agdroid.R
import dev.agdroid.core.CatalogLookup
import dev.agdroid.core.CatalogPane
import dev.agdroid.core.CatalogSession
import dev.agdroid.core.ComposeDrafts
import dev.agdroid.core.InputGate
import dev.agdroid.core.LiveTerminal
import dev.agdroid.core.PaneSides
import dev.agdroid.core.SwitchOutcome
import dev.agdroid.ssh.CatalogStream
import dev.agdroid.ssh.PaneController
import dev.agdroid.ssh.PresentStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger

private data class ActivePane(
    val pane: CatalogPane,
    val claim: Boolean,
    val token: Int,
    val startUnknown: Boolean = false,
    /** Цель прерванного переключения, сохраняемая через `Unknown`, чтобы Retry снова проверил именно (previous, target). */
    val pendingSwitchTarget: String? = null,
    /** Соседки, подтверждённые снимком, разрешившим открытие этой панели (никогда не подхватывает более поздние замены). */
    val initialSiblings: Set<String> = emptySet(),
)

/**
 * Экран терминала, подписанный на живой поток каталога (iOS `PaneSession.swift` / `PaneView.swift`):
 * обновляет заголовок, разделение, статус остановки/snooze и метаданные панели на месте без пересоздания PTY,
 * держит выбор панели по identity, никогда не захватывает соседку автоматически и проверяет уход при переключении.
 */
@Composable
fun LivePaneScreen(
    hostName: String,
    initialSession: CatalogSession,
    window: String?,
    catalogStateFlow: StateFlow<CatalogStream.State>,
    lookupFresh: (sessionId: String, window: String?) -> CatalogLookup,
    drafts: ComposeDrafts,
    hideSplitSwitch: Boolean,
    createController: (
        pane: CatalogPane,
        agent: Boolean,
        initialClaim: Boolean,
        initialUnknown: Boolean,
        siblings: Set<String>,
        lookupFresh: () -> CatalogLookup,
        onFallbackSibling: (CatalogPane) -> Unit,
    ) -> PaneController,
    onBack: () -> Unit,
    createStream: ((pane: CatalogPane) -> PresentStream)? = null,
    openOriginal: ((side: String?, path: String, done: (Boolean) -> Unit) -> Unit)? = null,
    nowSeconds: () -> Double = { System.currentTimeMillis() / 1000.0 },
    actions: @Composable RowScope.(pane: CatalogPane, split: Boolean, enabled: Boolean, resolveCommand: () -> LiveTerminal.CommandTarget?) -> Unit = { _, _, _, _ -> },
) {
    val initialPane = remember(initialSession.id) { initialSession.attachPane() }
    if (initialPane == null) {
        LaunchedEffect(Unit) { onBack() }
        return
    }
    val catalogState by catalogStateFlow.collectAsState()
    val lookup = catalogState.lookup(initialSession.id, window, nowSeconds())
    var lastKnownSession by remember(initialSession.id) { mutableStateOf(initialSession) }
    val liveSession = (lookup as? CatalogLookup.Found)?.session ?: lastKnownSession
    if (lookup is CatalogLookup.Found && lastKnownSession != lookup.session) {
        lastKnownSession = lookup.session
    }

    var active by remember(initialSession.id) {
        mutableStateOf(
            ActivePane(
                pane = initialPane,
                claim = true,
                token = 0,
                initialSiblings = LiveTerminal.siblingsOf(initialSession, initialPane.identity),
            ),
        )
    }
    var isLeaving by remember(initialSession.id) { mutableStateOf(false) }
    val switchIntent = remember(initialSession.id) { AtomicInteger(0) }
    val scope = rememberCoroutineScope()
    val latestSessionRef = rememberUpdatedState(liveSession)
    DisposableEffect(initialSession.id) {
        onDispose { switchIntent.incrementAndGet() }
    }

    key(active.token) {
        val myToken = active.token
        val paneNow = active.pane
        val startUnknown = active.startUnknown
        val pendingSwitchTarget = active.pendingSwitchTarget
        val startSiblings = active.initialSiblings
        val controller = remember(myToken) {
            createController(
                paneNow,
                liveSession.hasAgent,
                active.claim,
                startUnknown,
                startSiblings,
                { lookupFresh(initialSession.id, window) },
                { sibling ->
                    scope.launch {
                        if (isLeaving || active.token != myToken) return@launch
                        val freshLookup = catalogStateFlow.value.lookup(initialSession.id, window, nowSeconds())
                        val sibSet = (freshLookup as? CatalogLookup.Found)?.let { LiveTerminal.siblingsOf(it.session, sibling.identity) } ?: emptySet()
                        active = ActivePane(pane = sibling, claim = false, token = myToken + 1, initialSiblings = sibSet)
                    }
                },
            ).also { it.observeCatalog(lookup) }
        }
        val stream = remember(myToken) { createStream?.invoke(paneNow) }
        SideEffect { controller.observeCatalog(lookup) }

        val phase by controller.state.collectAsState()
        val gate by controller.inputGate.collectAsState()
        val kept by drafts.drafts.collectAsState()
        val settled = phase == PaneController.Phase.Live || phase == PaneController.Phase.TakenBack
        val stranded = if (kept.isEmpty()) null else LiveTerminal.strandedDraft(
            drafts = drafts,
            lookup = lookup,
            settled = settled,
            leaving = isLeaving,
            sessionId = initialSession.id,
            shownIdentity = paneNow.identity,
        )
        if (stranded != null) {
            val clipboard = LocalClipboardManager.current
            AlertDialog(
                onDismissRequest = {},
                title = { Text(stringResource(R.string.split_other_ended)) },
                text = { Text(stringResource(R.string.split_other_ended_draft)) },
                dismissButton = {
                    TextButton(onClick = { drafts.drop(stranded) }, modifier = Modifier.testTag("stranded-discard")) {
                        Text(stringResource(R.string.discard))
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            clipboard.setText(AnnotatedString(drafts.text(stranded).orEmpty()))
                            drafts.drop(stranded)
                        },
                        modifier = Modifier.testTag("stranded-copy"),
                    ) { Text(stringResource(R.string.copy_draft)) }
                },
            )
        }

        fun requestSwitch(targetId: String) {
            if (isLeaving || LiveTerminal.sameId(targetId, paneNow.identity)) return
            if (LiveTerminal.runningPane(latestSessionRef.value, targetId) == null) return
            val mine = switchIntent.incrementAndGet()
            isLeaving = true
            scope.launch {
                withContext(Dispatchers.IO) {
                    stream?.close()
                    controller.leaveAndWait()
                }
                if (switchIntent.get() != mine) return@launch
                val freshLookup = catalogStateFlow.value.lookup(initialSession.id, window, nowSeconds())
                val outcome = LiveTerminal.resolveSwitchAfterLeave(
                    lookup = freshLookup,
                    targetIdentity = targetId,
                    previousPane = paneNow,
                )
                isLeaving = false
                when (outcome) {
                    is SwitchOutcome.Open -> {
                        val sibSet = (freshLookup as? CatalogLookup.Found)?.let { LiveTerminal.siblingsOf(it.session, outcome.pane.identity) } ?: emptySet()
                        active = ActivePane(pane = outcome.pane, claim = outcome.claim, token = myToken + 1, initialSiblings = sibSet)
                    }
                    SwitchOutcome.Unknown -> {
                        // не захватываем цель по устаревшему кэшу: сохраняем (paneNow, targetId) через Unknown для Retry
                        active = ActivePane(
                            pane = paneNow,
                            claim = false,
                            token = myToken + 1,
                            startUnknown = true,
                            pendingSwitchTarget = targetId,
                            initialSiblings = emptySet(),
                        )
                    }
                    SwitchOutcome.Gone -> {
                        controller.markGone()
                    }
                }
            }
        }

        var retryingSwitch by remember(myToken) { mutableStateOf(false) }
        val retrySwitch: (() -> Unit)? = pendingSwitchTarget?.let { target ->
            {
                if (!retryingSwitch && controller.state.value == PaneController.Phase.Unknown) {
                    retryingSwitch = true
                    val mine = switchIntent.incrementAndGet()
                    scope.launch {
                        val freshLookup = withContext(Dispatchers.IO) { lookupFresh(initialSession.id, window) }
                        if (switchIntent.get() != mine) return@launch
                        retryingSwitch = false
                        if (controller.state.value != PaneController.Phase.Unknown) return@launch
                        // если живой поток уже прислал более свежий авторитативный снимок, решаем пару (paneNow, target) по нему
                        // для всех исходов (и Open для прежней панели без claim, и Gone)
                        val currentLive = catalogStateFlow.value.lookup(initialSession.id, window, nowSeconds())
                        val authoritative = if (currentLive !is CatalogLookup.Unknown) currentLive else freshLookup
                        when (val outcome = LiveTerminal.resolveSwitchAfterLeave(authoritative, target, paneNow)) {
                            is SwitchOutcome.Open -> {
                                // до реального подключения выбранной панели резерв ограничиваем исходной парой (paneNow, target),
                                // чтобы случайная третья панель из того же снимка не открылась при обрыве на старте
                                val pair = setOf(paneNow.identity.uppercase(), target.uppercase())
                                val sibSet = (authoritative as? CatalogLookup.Found)
                                    ?.let { LiveTerminal.siblingsOf(it.session, outcome.pane.identity).intersect(pair) }
                                    ?: emptySet()
                                active = ActivePane(pane = outcome.pane, claim = outcome.claim, token = myToken + 1, initialSiblings = sibSet)
                            }
                            SwitchOutcome.Unknown -> { /* остаёмся в Unknown, цель и черновик сохраняются */ }
                            SwitchOutcome.Gone -> {
                                controller.markGone()
                            }
                        }
                    }
                }
            }
        }

        val split = liveSession.panes.size > 1
        val swipe: ((Int) -> Unit)? = if (split && !isLeaving) { step ->
            PaneSides.beside(liveSession, paneNow.identity, step)?.let(::requestSwitch)
        } else null
        val shownSide = if (hideSplitSwitch && split) shownSideLabel(liveSession, paneNow.identity) else null
        val side = if (split) (if (liveSession.panes.indexOfFirst { LiveTerminal.sameId(it.identity, paneNow.identity) } == 0) "primary" else "split") else null
        val commandTarget = LiveTerminal.resolveCommandTarget(lookup, paneNow)
        val commandsEnabled = phase == PaneController.Phase.Live && gate == InputGate.OPEN && commandTarget != null && !isLeaving
        val resolveCommand: () -> LiveTerminal.CommandTarget? = {
            if (isLeaving || !controller.canAcceptInput()) null
            else LiveTerminal.resolveCommandTarget(
                lookup = catalogStateFlow.value.lookup(initialSession.id, window, nowSeconds()),
                activePane = paneNow,
            )
        }

        TerminalScreen(
            title = liveSession.name,
            controller = controller,
            subtitle = hostName,
            side = shownSide,
            onBack = onBack,
            stream = stream,
            header = {
                if (split && !hideSplitSwitch) {
                    PaneSwitcher(liveSession, paneNow.identity, drafted = kept.keys, drafts = drafts, enabled = !isLeaving, onSwitch = ::requestSwitch)
                }
            },
            switchPane = swipe,
            drafts = drafts,
            draftPane = paneNow.identity,
            draftSession = initialSession.id,
            openOriginal = openOriginal?.let { handler -> { path, done -> handler(side, path, done) } },
            isLeaving = isLeaving,
            onRetryOverride = retrySwitch,
            actions = { actions(paneNow, split, commandsEnabled, resolveCommand) },
        )
    }
}
