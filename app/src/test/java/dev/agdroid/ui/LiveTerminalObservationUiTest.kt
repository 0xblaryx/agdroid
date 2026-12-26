package dev.agdroid.ui

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.agdroid.R
import dev.agdroid.core.CatalogEndpoint
import dev.agdroid.core.CatalogLookup
import dev.agdroid.core.CatalogPane
import dev.agdroid.core.CatalogSession
import dev.agdroid.core.CatalogSnapshot
import dev.agdroid.core.CatalogSnooze
import dev.agdroid.core.CatalogWorkspace
import dev.agdroid.core.ComposeDrafts
import dev.agdroid.core.MacFeed
import dev.agdroid.ssh.CatalogStream
import dev.agdroid.ssh.FakeMac
import dev.agdroid.ssh.PaneController
import dev.agdroid.ssh.PaneTransport
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * UI-тесты живого наблюдения терминала за каталогом в Robolectric:
 * - реальный MainActivity против FakeMac (rename/split/unsplit без выхода и пересоздания PTY);
 * - реальный LivePaneScreen + TerminalScreen + PaneController против детерминированного транспорта
 *   (held/snooze gate, смена демона, не-захватывающий переход к соседке, исчезновение цели при уходе, Unknown vs Gone).
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "en")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LiveTerminalObservationUiTest {
    @get:Rule val rule = createComposeRule()

    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val win = MacFeed.Window("WIN-1", "Main")
    private val ep = CatalogEndpoint("/opt/zmx", "/tmp/zmx")
    private val p1 = CatalogPane("P1", "agterm-11111111111111111111111111111111", ep)
    private val p2 = CatalogPane("P2", "agterm-22222222222222222222222222222222", ep)
    private val p3 = CatalogPane("P3", "agterm-33333333333333333333333333333333", ep)

    private fun session(
        name: String = "work",
        panes: List<CatalogPane> = listOf(p1),
        axis: String? = if (panes.size > 1) "vertical" else null,
        lifecycle: String = "live",
        snooze: CatalogSnooze? = null,
    ) = CatalogSession(
        id = "S1",
        name = name,
        primary = panes.firstOrNull()?.identity.orEmpty(),
        axis = axis,
        lifecycle = lifecycle,
        panes = panes,
        snooze = snooze,
    )

    private fun catalogState(
        session: CatalogSession?,
        fresh: Boolean = true,
        status: CatalogStream.Status = CatalogStream.Status.Live,
    ): CatalogStream.State {
        val snap = CatalogSnapshot(
            epoch = "e1",
            rev = 1,
            catalogID = win.id,
            workspaces = listOf(CatalogWorkspace("WS-1", "root", root = true, sessions = listOfNotNull(session))),
        )
        return CatalogStream.State(
            status = status,
            fresh = fresh,
            windows = listOf(win to snap),
            listed = listOf(win),
            listedKnown = fresh && status == CatalogStream.Status.Live,
        )
    }

    private class FakeChannel(
        val command: String,
        role: String,
        generation: Int,
    ) : PaneTransport.Channel {
        val nonce: String = Regex("'ZMX_MANAGED=([0-9a-f]+)'").find(command)!!.groupValues[1]
        val claimed: Boolean = command.contains("'ZMX_MANAGED_CLAIM=1'")
        val daemon: String = Regex("'agterm-[0-9a-f]{32}'").find(command)!!.value.trim('\'')
        private val pipeIn = PipedInputStream(16 * 1024)
        private val pipeOut = PipedOutputStream(pipeIn)
        private val writtenBuf = ByteArrayOutputStream()
        private val exitLatch = CountDownLatch(1)
        @Volatile private var exitCode: Int? = null
        @Volatile var closed = false
            private set

        init {
            val banner = "hello\u001b]2;zmx-role;$nonce:$role:$generation\u001b\\"
            pipeOut.write(banner.toByteArray())
            pipeOut.flush()
        }

        val written: String get() = synchronized(writtenBuf) { writtenBuf.toString(Charsets.UTF_8.name()) }

        override val stdout: InputStream get() = pipeIn
        override val stdin: OutputStream = object : OutputStream() {
            override fun write(b: Int) { synchronized(writtenBuf) { writtenBuf.write(b) } }
            override fun write(b: ByteArray, off: Int, len: Int) { synchronized(writtenBuf) { writtenBuf.write(b, off, len) } }
        }

        override fun resize(columns: Int, rows: Int) {}

        fun exit(code: Int) {
            exitCode = code
            exitLatch.countDown()
            runCatching { pipeOut.close() }
        }

        fun drop() {
            exitCode = null
            exitLatch.countDown()
            runCatching { pipeOut.close() }
        }

        override fun awaitExit(timeoutMs: Long): Int? {
            exitLatch.await(timeoutMs, TimeUnit.MILLISECONDS)
            return exitCode
        }

        override fun close() {
            closed = true
            exitLatch.countDown()
            runCatching { pipeOut.close() }
            runCatching { pipeIn.close() }
        }
    }

    private class FakeTransport(
        private val roleFor: (String) -> String = { "leader" },
        private val onPresenceOpen: ((String) -> Unit)? = null,
        private val onPresenceClose: ((String) -> Unit)? = null,
    ) : PaneTransport {
        val channels = CopyOnWriteArrayList<FakeChannel>()
        override fun openAttach(command: String, columns: Int, rows: Int): PaneTransport.Channel {
            val ch = FakeChannel(command, roleFor(command), channels.size + 1)
            channels += ch
            return ch
        }
        override fun questionPresence(paneId: String, viewer: String, close: Boolean): Boolean {
            if (close) onPresenceClose?.invoke(paneId) else onPresenceOpen?.invoke(paneId)
            return true
        }
        override fun screenGrid(pane: CatalogPane): Pair<Int, Int>? = null
        override fun agentInForeground(daemon: String): Boolean = false
        override fun typeRedraw(pane: CatalogPane) {}
        override fun dropConnection() {}
        override fun close() {}
    }

    private fun mount(
        initial: CatalogSession,
        stateFlow: MutableStateFlow<CatalogStream.State>,
        transport: FakeTransport,
        lookupFresh: () -> CatalogLookup = { stateFlow.value.lookup("S1", win.id, nowSeconds = 1000.0) },
        drafts: ComposeDrafts = ComposeDrafts(),
        nowSeconds: () -> Double = { 1000.0 },
    ) {
        rule.setContent {
            MaterialTheme {
                LivePaneScreen(
                    hostName = "Studio",
                    initialSession = initial,
                    window = win.id,
                    catalogStateFlow = stateFlow,
                    lookupFresh = { _, _ -> lookupFresh() },
                    drafts = drafts,
                    hideSplitSwitch = false,
                    nowSeconds = nowSeconds,
                    createController = { pane, agent, initialClaim, initialUnknown, siblings, fresh, onFallback ->
                        PaneController(
                            transport = transport,
                            pane = pane,
                            agent = agent,
                            redrawDelayMs = 20,
                            backoffMs = { 50 },
                            initialClaim = initialClaim,
                            initialUnknown = initialUnknown,
                            initialSiblings = siblings,
                            lookupFresh = fresh,
                            onFallbackSibling = onFallback,
                            closeRedrawDelayMs = 0,
                        )
                    },
                    onBack = {},
                    actions = { _, split, enabled, _ ->
                        Button(onClick = {}, enabled = enabled, modifier = Modifier.testTag("cmd-btn")) {
                            Text(if (split) "CmdSplit" else "CmdSingle")
                        }
                    },
                )
            }
        }
    }

    @Test fun liveRenameSplitStoppedSideAndUnsplitUpdateUiWithoutReplacingPty() {
        val initial = session(name = "alpha", panes = listOf(p1))
        val flow = MutableStateFlow(catalogState(initial))
        val transport = FakeTransport()
        mount(initial, flow, transport)

        rule.waitUntil(5_000) { transport.channels.size == 1 }
        rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("terminal-title")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("terminal-title").assertTextEquals("alpha")
        rule.onNodeWithTag("pane-switch").assertDoesNotExist()
        rule.onNodeWithTag("cmd-btn").assertIsEnabled()

        // 1. Live rename + split → заголовок и переключатель обновляются на месте, PTY не пересоздаётся
        flow.value = catalogState(session(name = "beta", panes = listOf(p1, p2), axis = "vertical"))
        rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("pane-switch")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("terminal-title").assertTextEquals("beta")
        rule.onNodeWithTag("pane-switch:0").assertIsDisplayed()
        rule.onNodeWithTag("pane-switch:1").assertIsDisplayed()
        assertEquals(1, transport.channels.size)

        // 2. Live stopped-side на соседней половине обновляет кнопку без пересоздания PTY
        flow.value = catalogState(session(name = "beta", panes = listOf(p1, p2.copy(held = true)), axis = "vertical"))
        rule.waitUntil(5_000) { rule.onAllNodes(hasText("Right · stopped")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("pane-switch:1").assertIsNotEnabled()
        assertEquals(1, transport.channels.size)

        // 3. Live unsplit убирает переключатель, активный PTY P1 продолжает работать и принимает ввод
        flow.value = catalogState(session(name = "beta", panes = listOf(p1)))
        rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("pane-switch")).fetchSemanticsNodes().isEmpty() }
        assertEquals(1, transport.channels.size)
        rule.onNodeWithText("Esc").performClick()
        rule.waitUntil(5_000) { transport.channels[0].written.contains("\u001b") }
    }

    @Test fun heldAndSnoozedGateComposeKeysAndCommandsImmediatelyWithoutSwitchingToSibling() {
        val initial = session(name = "work", panes = listOf(p1, p2))
        val flow = MutableStateFlow(catalogState(initial))
        val transport = FakeTransport()
        mount(initial, flow, transport)

        rule.waitUntil(5_000) { transport.channels.size == 1 }
        rule.waitUntil(5_000) { rule.onAllNodes(hasText("live", substring = true)).fetchSemanticsNodes().isNotEmpty() }

        // открыть Compose и ввести текст
        rule.onNodeWithContentDescription("Text").performClick()
        rule.onNodeWithTag("compose-field").performTextInput("echo hi")
        rule.onNodeWithTag("compose-send").assertIsEnabled()

        // выбранная панель P1 стала held → ввод, Compose и команды заблокированы, P2 не захвачена
        flow.value = catalogState(session(name = "work", panes = listOf(p1.copy(held = true), p2)))
        rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("compose-reason")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("compose-send").assertIsNotEnabled()
        rule.onNodeWithTag("cmd-btn").assertIsNotEnabled()
        assertEquals(1, transport.channels.size)
        assertEquals(p1.daemon, transport.channels[0].daemon)

        // сессия усыплена (snoozeHeld) → ввод и команды по-прежнему заблокированы
        flow.value = catalogState(session(name = "work", panes = listOf(p1, p2), snooze = CatalogSnooze(until = 5000.0, mode = "never", showing = false)))
        rule.waitUntil(5_000) { rule.onAllNodes(hasText("snoozed", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("compose-send").assertIsNotEnabled()
        rule.onNodeWithTag("cmd-btn").assertIsNotEnabled()
        assertEquals("", transport.channels[0].written)

        // сняли snooze → ввод открылся, текст отправляется в ту же панель P1
        flow.value = catalogState(initial)
        rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("compose-reason")).fetchSemanticsNodes().isEmpty() }
        rule.onNodeWithTag("compose-send").assertIsEnabled()
        rule.onNodeWithTag("cmd-btn").assertIsEnabled()
        assertEquals(1, transport.channels.size)
    }

    @Test fun daemonChangeGatesInputAndNeverAttachesToWrongDaemon() {
        val initial = session(name = "work", panes = listOf(p1))
        val flow = MutableStateFlow(catalogState(initial))
        val transport = FakeTransport()
        mount(initial, flow, transport)

        rule.waitUntil(5_000) { transport.channels.size == 1 }
        rule.waitUntil(5_000) { rule.onAllNodes(hasText("live", substring = true)).fetchSemanticsNodes().isNotEmpty() }

        // демон у P1 сменился на другой → немедленная блокировка ввода, без нового attach
        flow.value = catalogState(session(name = "work", panes = listOf(p1.copy(daemon = p2.daemon))))
        rule.waitUntil(5_000) { rule.onAllNodes(hasText("another daemon", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("cmd-btn").assertIsNotEnabled()
        rule.onNodeWithText("Esc").performClick()
        assertEquals("", transport.channels[0].written)
        assertEquals(1, transport.channels.size)

        // обрыв старого attach → Gone, никакого attach ни к старому, ни к новому демону
        transport.channels[0].drop()
        rule.waitUntil(5_000) { rule.onAllNodes(hasText(ctx.getString(R.string.session_gone))).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(1, transport.channels.size)
        assertEquals(p1.daemon, transport.channels[0].daemon)
    }

    @Test fun unsplitOfShownPaneFallsBackToOriginalSiblingWithoutAutoClaiming() {
        val initial = session(name = "split", panes = listOf(p1, p2))
        val flow = MutableStateFlow(catalogState(initial))
        // P1 ведёт мак (follower при claim=false), P2 открыта пользователем с claim=true
        val transport = FakeTransport(roleFor = { cmd ->
            if (cmd.contains(p1.daemon) && !cmd.contains("'ZMX_MANAGED_CLAIM=1'")) "follower" else "leader"
        })
        // открываем сессию, переходим на P2 (explicit claim)
        mount(initial, flow, transport)
        rule.waitUntil(5_000) { transport.channels.size == 1 }
        rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("pane-switch:1")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("pane-switch:1").performClick()
        rule.waitUntil(5_000) { transport.channels.size == 2 }
        assertTrue(transport.channels[1].claimed)
        assertEquals(p2.daemon, transport.channels[1].daemon)
        rule.waitUntil(5_000) { rule.onAllNodes(hasText("live", substring = true)).fetchSemanticsNodes().isNotEmpty() }

        // каталог убирает P2, но attach ещё не вышел: P1 НЕ захватывается, ввод на P2 сразу закрыт
        flow.value = catalogState(session(name = "split", panes = listOf(p1)))
        rule.waitUntil(5_000) { rule.onAllNodes(hasText("no longer in the session", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(2, transport.channels.size)

        // attach P2 выходит → автоматический переход на исходную соседку P1 БЕЗ claim → TakenBack (мак сохраняет лидерство!)
        transport.channels[1].exit(0)
        rule.waitUntil(5_000) { transport.channels.size == 3 }
        assertEquals(p1.daemon, transport.channels[2].daemon)
        assertFalse("нельзя автоматически захватывать соседку", transport.channels[2].claimed)
        rule.waitUntil(5_000) { rule.onAllNodes(hasText(ctx.getString(R.string.take_back))).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun removingSwitchTargetDuringLeaveReattachesPreviousWithoutClaimAndDoesNotStealThirdPane() {
        val initial = session(name = "split", panes = listOf(p1, p2))
        val flow = MutableStateFlow(catalogState(initial))
        val leaveEntered = CountDownLatch(1)
        val allowLeaveFinish = CountDownLatch(1)
        val transport = FakeTransport(
            roleFor = { cmd -> if (cmd.contains("'ZMX_MANAGED_CLAIM=1'")) "leader" else "follower" },
            onPresenceClose = {
                leaveEntered.countDown()
                allowLeaveFinish.await(5, TimeUnit.SECONDS)
            },
        )
        mount(initial, flow, transport)
        rule.waitUntil(5_000) { transport.channels.size == 1 }
        rule.waitUntil(5_000) { rule.onAllNodes(hasText("live", substring = true)).fetchSemanticsNodes().isNotEmpty() }

        // пользователь явно переключается на P2; пока P1 уходит, P2 пропадает из каталога
        rule.onNodeWithTag("pane-switch:1").performClick()
        assertTrue(leaveEntered.await(5, TimeUnit.SECONDS))
        flow.value = catalogState(session(name = "split", panes = listOf(p1)))
        allowLeaveFinish.countDown()

        // остаёмся на P1, переподключаемся БЕЗ claim (мак остаётся лидером → TakenBack)
        rule.waitUntil(5_000) { transport.channels.size == 2 }
        assertEquals(p1.daemon, transport.channels[1].daemon)
        assertFalse(transport.channels[1].claimed)
        rule.waitUntil(5_000) { rule.onAllNodes(hasText(ctx.getString(R.string.take_back))).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun removingBothTargetAndPreviousDuringLeaveEndsGoneWithoutStealingThirdPane() {
        val initial = session(name = "split", panes = listOf(p1, p2))
        val flow = MutableStateFlow(catalogState(initial))
        val leaveEntered = CountDownLatch(1)
        val allowLeaveFinish = CountDownLatch(1)
        val transport = FakeTransport(
            onPresenceClose = {
                leaveEntered.countDown()
                allowLeaveFinish.await(5, TimeUnit.SECONDS)
            },
        )
        mount(initial, flow, transport)
        rule.waitUntil(5_000) { transport.channels.size == 1 }
        rule.waitUntil(5_000) { rule.onAllNodes(hasText("live", substring = true)).fetchSemanticsNodes().isNotEmpty() }

        rule.onNodeWithTag("pane-switch:1").performClick()
        assertTrue(leaveEntered.await(5, TimeUnit.SECONDS))
        flow.value = catalogState(session(name = "split", panes = listOf(p3)))
        allowLeaveFinish.countDown()

        rule.waitUntil(5_000) { rule.onAllNodes(hasText(ctx.getString(R.string.session_gone))).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(1, transport.channels.size)
    }

    @Test fun catalogBecomingUnknownDuringSwitchLeaveDoesNotClaimStaleTargetAndRecoversOnRetry() {
        val initial = session(name = "split", panes = listOf(p1, p2))
        val flow = MutableStateFlow(catalogState(initial))
        val drafts = ComposeDrafts()
        drafts.keep(p1.identity, "S1", "keep draft across unknown switch")
        val freshRef = AtomicReference<CatalogLookup>(CatalogLookup.Unknown)
        val leaveEntered = CountDownLatch(1)
        val allowLeaveFinish = CountDownLatch(1)
        val transport = FakeTransport(
            roleFor = { cmd -> if (cmd.contains("'ZMX_MANAGED_CLAIM=1'")) "leader" else "follower" },
            onPresenceClose = {
                leaveEntered.countDown()
                allowLeaveFinish.await(5, TimeUnit.SECONDS)
            },
        )
        mount(initial, flow, transport, lookupFresh = { freshRef.get() }, drafts = drafts)
        rule.waitUntil(5_000) { transport.channels.size == 1 }
        rule.waitUntil(5_000) { rule.onAllNodes(hasText("live", substring = true)).fetchSemanticsNodes().isNotEmpty() }

        // каталог стал Unknown во время ухода при переключении на P2
        rule.onNodeWithTag("pane-switch:1").performClick()
        assertTrue(leaveEntered.await(5, TimeUnit.SECONDS))
        flow.value = catalogState(initial, fresh = false, status = CatalogStream.Status.Retrying(dev.agdroid.core.UiText.raw("offline")))
        allowLeaveFinish.countDown()

        // цель P2 НЕ захватывается, экран входит в Unknown с Retry и сохраняет черновик
        rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("retry-unknown")).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(1, transport.channels.size)
        rule.onNodeWithTag("copy-draft").assertDoesNotExist()
        assertEquals("keep draft across unknown switch", drafts.text(p1.identity))

        // каталог вернулся с P1 → Retry переподключает P1 без claim (TakenBack)
        freshRef.set(CatalogLookup.Found(session(name = "split", panes = listOf(p1))))
        flow.value = catalogState(session(name = "split", panes = listOf(p1)), fresh = true)
        rule.onNodeWithTag("retry-unknown").performClick()
        rule.waitUntil(5_000) { transport.channels.size == 2 }
        assertEquals(p1.daemon, transport.channels[1].daemon)
        assertFalse(transport.channels[1].claimed)
        rule.waitUntil(5_000) { rule.onAllNodes(hasText(ctx.getString(R.string.take_back))).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun retryAfterInterruptedSwitchNeverOpensThirdReplacementPane() {
        val initial = session(name = "split", panes = listOf(p1, p2))
        val flow = MutableStateFlow(catalogState(initial))
        val freshRef = AtomicReference<CatalogLookup>(CatalogLookup.Unknown)
        val leaveEntered = CountDownLatch(1)
        val allowLeaveFinish = CountDownLatch(1)
        val transport = FakeTransport(
            onPresenceClose = {
                leaveEntered.countDown()
                allowLeaveFinish.await(5, TimeUnit.SECONDS)
            },
        )
        mount(initial, flow, transport, lookupFresh = { freshRef.get() })
        rule.waitUntil(5_000) { transport.channels.size == 1 }
        rule.waitUntil(5_000) { rule.onAllNodes(hasText("live", substring = true)).fetchSemanticsNodes().isNotEmpty() }

        // во время ухода из P1 в сторону P2: сначала P2 заменяется на P3, затем каталог уходит в offline (Unknown)
        rule.onNodeWithTag("pane-switch:1").performClick()
        assertTrue(leaveEntered.await(5, TimeUnit.SECONDS))
        flow.value = catalogState(session(name = "split", panes = listOf(p1, p3)), fresh = true)
        flow.value = catalogState(session(name = "split", panes = listOf(p1, p3)), fresh = false, status = CatalogStream.Status.Retrying(dev.agdroid.core.UiText.raw("offline")))
        allowLeaveFinish.countDown()

        rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("retry-unknown")).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(1, transport.channels.size)

        // Retry находит только P3 (ни P1, ни P2 нет) → Gone, третья панель P3 НЕ открывается
        freshRef.set(CatalogLookup.Found(session(name = "split", panes = listOf(p3))))
        flow.value = catalogState(session(name = "split", panes = listOf(p3)), fresh = true)
        rule.onNodeWithTag("retry-unknown").performClick()
        rule.waitUntil(5_000) { rule.onAllNodes(hasText(ctx.getString(R.string.session_gone))).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(1, transport.channels.size)
    }

    @Test fun retryApprovingTargetWhileLiveCatalogAdvancesToThirdPaneNeverOpensThirdPane() {
        val initial = session(name = "split", panes = listOf(p1, p2))
        val flow = MutableStateFlow(catalogState(initial))
        val leaveEntered = CountDownLatch(1)
        val allowLeaveFinish = CountDownLatch(1)
        val transport = FakeTransport(
            onPresenceClose = {
                leaveEntered.countDown()
                allowLeaveFinish.await(5, TimeUnit.SECONDS)
            },
        )
        // имитируем: lookupFresh при Retry возвращает [P1, P2], но параллельно живой каталог уже сменился на [P3]
        mount(
            initial,
            flow,
            transport,
            lookupFresh = {
                flow.value = catalogState(session(name = "split", panes = listOf(p3)), fresh = true)
                CatalogLookup.Found(session(name = "split", panes = listOf(p1, p2)))
            },
        )
        rule.waitUntil(5_000) { transport.channels.size == 1 }
        rule.waitUntil(5_000) { rule.onAllNodes(hasText("live", substring = true)).fetchSemanticsNodes().isNotEmpty() }

        rule.onNodeWithTag("pane-switch:1").performClick()
        assertTrue(leaveEntered.await(5, TimeUnit.SECONDS))
        flow.value = catalogState(initial, fresh = false, status = CatalogStream.Status.Retrying(dev.agdroid.core.UiText.raw("offline")))
        allowLeaveFinish.countDown()

        rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("retry-unknown")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("retry-unknown").performClick()
        rule.waitUntil(5_000) { rule.onAllNodes(hasText(ctx.getString(R.string.session_gone))).fetchSemanticsNodes().isNotEmpty() }
        assertEquals("третья панель P3 не должна подключаться", 1, transport.channels.size)
    }

    @Test fun retryApprovingTargetWhileLiveCatalogRemovesTargetRestoresPreviousWithoutClaim() {
        val initial = session(name = "split", panes = listOf(p1, p2))
        val flow = MutableStateFlow(catalogState(initial))
        val leaveEntered = CountDownLatch(1)
        val allowLeaveFinish = CountDownLatch(1)
        val transport = FakeTransport(
            roleFor = { cmd -> if (cmd.contains("'ZMX_MANAGED_CLAIM=1'")) "leader" else "follower" },
            onPresenceClose = {
                leaveEntered.countDown()
                allowLeaveFinish.await(5, TimeUnit.SECONDS)
            },
        )
        // имитируем: lookupFresh при Retry возвращает [P1, P2], но живой каталог уже убрал P2 и оставил P1
        mount(
            initial,
            flow,
            transport,
            lookupFresh = {
                flow.value = catalogState(session(name = "split", panes = listOf(p1)), fresh = true)
                CatalogLookup.Found(session(name = "split", panes = listOf(p1, p2)))
            },
        )
        rule.waitUntil(5_000) { transport.channels.size == 1 }
        rule.waitUntil(5_000) { rule.onAllNodes(hasText("live", substring = true)).fetchSemanticsNodes().isNotEmpty() }

        rule.onNodeWithTag("pane-switch:1").performClick()
        assertTrue(leaveEntered.await(5, TimeUnit.SECONDS))
        flow.value = catalogState(initial, fresh = false, status = CatalogStream.Status.Retrying(dev.agdroid.core.UiText.raw("offline")))
        allowLeaveFinish.countDown()

        rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("retry-unknown")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("retry-unknown").performClick()
        // восстанавливается P1 без захвата (TakenBack), а не ложный Gone
        rule.waitUntil(5_000) { transport.channels.size == 2 }
        assertEquals(p1.daemon, transport.channels[1].daemon)
        assertFalse(transport.channels[1].claimed)
        rule.waitUntil(5_000) { rule.onAllNodes(hasText(ctx.getString(R.string.take_back))).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun retryRestoringPreviousWithReplacementPaneNeverOpensReplacementIfPreviousDisappearsBeforeAttach() {
        val initial = session(name = "split", panes = listOf(p1, p2))
        val flow = MutableStateFlow(catalogState(initial))
        val leaveEntered = CountDownLatch(1)
        val allowLeaveFinish = CountDownLatch(1)
        val retryPresenceStarted = CountDownLatch(1)
        val allowRetryPresence = CountDownLatch(1)
        val presenceCount = java.util.concurrent.atomic.AtomicInteger(0)
        val freshRef = AtomicReference<CatalogLookup>(CatalogLookup.Found(session(name = "split", panes = listOf(p1, p3))))
        val transport = FakeTransport(
            onPresenceOpen = {
                // 1 — старт P1, 2 — Unknown-контроллер, 3 — восстановление P1 после Retry
                if (presenceCount.incrementAndGet() == 3) {
                    retryPresenceStarted.countDown()
                    allowRetryPresence.await(5, TimeUnit.SECONDS)
                }
            },
            onPresenceClose = {
                leaveEntered.countDown()
                allowLeaveFinish.await(5, TimeUnit.SECONDS)
            },
        )
        mount(initial, flow, transport, lookupFresh = { freshRef.get() })
        rule.waitUntil(5_000) { transport.channels.size == 1 }
        rule.waitUntil(5_000) { rule.onAllNodes(hasText("live", substring = true)).fetchSemanticsNodes().isNotEmpty() }

        // во время ухода в сторону P2 каталог уходит в offline → Unknown
        rule.onNodeWithTag("pane-switch:1").performClick()
        assertTrue(leaveEntered.await(5, TimeUnit.SECONDS))
        flow.value = catalogState(initial, fresh = false, status = CatalogStream.Status.Retrying(dev.agdroid.core.UiText.raw("offline")))
        allowLeaveFinish.countDown()

        rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("retry-unknown")).fetchSemanticsNodes().isNotEmpty() }
        // Retry видит [P1, P3] (P2 заменена на P3) и восстанавливает P1
        flow.value = catalogState(session(name = "split", panes = listOf(p1, p3)), fresh = true)
        rule.onNodeWithTag("retry-unknown").performClick()
        rule.waitUntil(5_000) { retryPresenceStarted.count == 0L }
        // пока старт P1 ждёт presence, P1 пропадает и остаётся только P3 → Gone, P3 НЕ открывается
        freshRef.set(CatalogLookup.Found(session(name = "split", panes = listOf(p3))))
        flow.value = catalogState(session(name = "split", panes = listOf(p3)), fresh = true)
        rule.waitForIdle()
        allowRetryPresence.countDown()

        rule.waitUntil(5_000) { rule.onAllNodes(hasText(ctx.getString(R.string.session_gone))).fetchSemanticsNodes().isNotEmpty() }
        assertEquals("заменяющая панель P3 не должна подключаться при срыве старта P1", 1, transport.channels.size)
    }

    @Test fun unknownExitKeepsDraftRecoverableAndSurfacesStrandedDraftOnlyAfterConfirmedGone() {
        val initial = session(name = "work", panes = listOf(p1, p2))
        val flow = MutableStateFlow(catalogState(initial))
        val drafts = ComposeDrafts()
        drafts.keep(p1.identity, "S1", "keep this draft")
        drafts.keep(p2.identity, "S1", "sibling unsent")
        val freshRef = AtomicReference<CatalogLookup>(CatalogLookup.Unknown)
        val transport = FakeTransport()
        mount(initial, flow, transport, lookupFresh = { freshRef.get() }, drafts = drafts)

        rule.waitUntil(5_000) { transport.channels.size == 1 }
        rule.waitUntil(5_000) { rule.onAllNodes(hasText("live", substring = true)).fetchSemanticsNodes().isNotEmpty() }

        // каталог стал недоступен (Unknown) + attach завершился → фаза Unknown, Retry есть, Copy draft и stranded НЕТ
        flow.value = catalogState(session(name = "work", panes = listOf(p1)), fresh = false, status = CatalogStream.Status.Retrying(dev.agdroid.core.UiText.raw("offline")))
        transport.channels[0].exit(0)
        rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("retry-unknown")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("copy-draft").assertDoesNotExist()
        rule.onNodeWithTag("stranded-copy").assertDoesNotExist()
        assertEquals("keep this draft", drafts.text(p1.identity))

        // подтверждена потеря всей сессии → Retry приводит к Gone, и только теперь показывается Copy draft
        freshRef.set(CatalogLookup.Missing)
        flow.value = catalogState(null, fresh = true)
        rule.onNodeWithTag("retry-unknown").performClick()
        rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("copy-draft")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("copy-draft").performClick()
        val clip = ctx.getSystemService(ClipboardManager::class.java).primaryClip!!.getItemAt(0).text.toString()
        assertEquals("keep this draft", clip)
    }

    @Test fun strandedSiblingDraftDialogWaitsForConfirmedFreshCatalog() {
        val initial = session(name = "work", panes = listOf(p1, p2))
        val flow = MutableStateFlow(catalogState(initial))
        val drafts = ComposeDrafts()
        drafts.keep(p2.identity, "S1", "right side draft")
        val transport = FakeTransport()
        mount(initial, flow, transport, drafts = drafts)

        rule.waitUntil(5_000) { transport.channels.size == 1 }
        rule.waitUntil(5_000) { rule.onAllNodes(hasText("live", substring = true)).fetchSemanticsNodes().isNotEmpty() }

        // несвежий каталог без P2 не показывает stranded-диалог
        flow.value = catalogState(session(name = "work", panes = listOf(p1)), fresh = false, status = CatalogStream.Status.Retrying(dev.agdroid.core.UiText.raw("offline")))
        rule.waitForIdle()
        rule.onNodeWithTag("stranded-copy").assertDoesNotExist()

        // свежий подтверждённый каталог без P2 открывает stranded-диалог и копирует черновик
        flow.value = catalogState(session(name = "work", panes = listOf(p1)), fresh = true)
        rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("stranded-copy")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("stranded-copy").performClick()
        val clip = ctx.getSystemService(ClipboardManager::class.java).primaryClip!!.getItemAt(0).text.toString()
        assertEquals("right side draft", clip)
    }
}

/**
 * Сквозной тест MainActivity против настоящего sshd ([FakeMac]):
 * открытый терминал вживую обновляет заголовок и разделение без выхода назад и без пересоздания PTY.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "en")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LiveMainActivityTerminalTest {
    @get:Rule val rule = createEmptyComposeRule()
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val window = "7AD05211-9E89-434B-BA33-41F431BE096D"
    private val sessionId = "38B510D1-2C4F-4686-8AA0-72052852E8B9"
    private var rev = 2

    private fun FakeMac.delta(kind: String, fields: String) =
        catalogOut!!("""{"frame":{"epoch":"D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity","kind":"$kind","rev":${++rev},$fields},"kind":"catalog.window","window":"$window"}""")

    @Test fun openTerminalUpdatesTitleAndSplitLiveThroughCatalogHubWithoutReattaching() = withMac(rule, ctx, { mac, _ ->
        ActivityScenario.launch(MainActivity::class.java).use {
            rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("session:$sessionId")).fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithTag("session:$sessionId").performClick()
            rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("terminal-title")).fetchSemanticsNodes().isNotEmpty() }
            rule.waitUntil(10_000) { mac.attaches.size == 1 }
            rule.onNodeWithTag("pane-switch").assertDoesNotExist()

            // живое переименование + добавление второй половины по живому CatalogHub
            mac.delta(
                "session.changed",
                """"session":{"id":"$sessionId","name":"renamed-live","axis":"vertical","lifecycle":"live","primary":"88479586-995F-4251-8244-AE24D3A9D5EB"}""",
            )
            mac.delta(
                "pane.added",
                """"session":"$sessionId","pane":{"identity":"99999999-9999-9999-9999-999999999999","daemon":"agterm-99999999999999999999999999999999","endpoint":{"executable":"/Applications/agterm.app/Contents/MacOS/zmx","socketDirectory":"/tmp/zmx"}}""",
            )

            rule.waitUntil(10_000) { rule.onAllNodes(hasText("renamed-live")).fetchSemanticsNodes().isNotEmpty() }
            rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("pane-switch")).fetchSemanticsNodes().isNotEmpty() }
            assertEquals("активный PTY не должен пересоздаваться", 1, mac.attaches.size)
        }
    })

    @Test fun singlePaneAndSplitCustomCommandsDispatchWithLivePaneId() = withMac(rule, ctx, { mac, _ ->
        mac.sessionReply = { cmd ->
            if (cmd.startsWith("keymap list")) """{"ok":true,"result":{"keymap":{"commands":[{"name":"deploy"}]}}}"""
            else """{"ok":true}"""
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("session:$sessionId")).fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithTag("session:$sessionId").performClick()
            rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("terminal-more")).fetchSemanticsNodes().isNotEmpty() }
            rule.waitUntil(10_000) { mac.attaches.size == 1 }
            rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("terminal-more") and androidx.compose.ui.test.isEnabled()).fetchSemanticsNodes().isNotEmpty() }

            // одиночная сессия: keymap run уходит без --pane-id (CommandTarget(null) — валидный запуск!)
            rule.onNodeWithTag("terminal-more").performClick()
            rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("custom-commands-open")).fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithTag("custom-commands-open").performClick()
            rule.waitUntil(10_000) { rule.onAllNodes(hasText("deploy")).fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithText("deploy").performClick()
            rule.waitUntil(10_000) { mac.sessionCommands.any { it.startsWith("keymap run") } }
            val singleRun = mac.sessionCommands.last { it.startsWith("keymap run") }
            assertFalse("у одиночной сессии --pane-id не передаётся: $singleRun", singleRun.contains("--pane-id"))
            assertTrue(singleRun.contains("--window $window"))

            // после живого split та же команда уходит уже с --pane-id показанной половины
            mac.delta(
                "pane.added",
                """"session":"$sessionId","pane":{"identity":"99999999-9999-9999-9999-999999999999","daemon":"agterm-99999999999999999999999999999999","endpoint":{"executable":"/Applications/agterm.app/Contents/MacOS/zmx","socketDirectory":"/tmp/zmx"}}""",
            )
            rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("pane-switch")).fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithTag("terminal-more").performClick()
            rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("custom-commands-open")).fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithTag("custom-commands-open").performClick()
            rule.waitUntil(10_000) { rule.onAllNodes(hasText("deploy")).fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithText("deploy").performClick()
            rule.waitUntil(10_000) { mac.sessionCommands.count { it.startsWith("keymap run") } == 2 }
            val splitRun = mac.sessionCommands.last { it.startsWith("keymap run") }
            assertTrue("у разделённой сессии --pane-id обязателен: $splitRun", splitRun.contains("--pane-id BF44F208-1985-4404-AA8A-9D8021957B19"))
        }
    })
}
