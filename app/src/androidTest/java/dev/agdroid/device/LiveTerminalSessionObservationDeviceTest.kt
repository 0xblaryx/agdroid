package dev.agdroid.device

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
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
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
import dev.agdroid.core.UiText
import dev.agdroid.ssh.CatalogStream
import dev.agdroid.ssh.PaneController
import dev.agdroid.ssh.PaneTransport
import dev.agdroid.ui.LivePaneScreen
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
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
 * Устройственный тест реальных Compose-экранов ([LivePaneScreen] → [dev.agdroid.ui.TerminalScreen] → [PaneController])
 * с детерминированным транспортом без живого мака и без фиксированных задержек:
 * живое переименование и split/unsplit без пересоздания PTY, мгновенная блокировка ввода при held/snooze и смене демона,
 * не-захватывающий переход на соседку, исчезновение цели во время ухода и различие Unknown vs Gone для черновиков.
 */
@RunWith(AndroidJUnit4::class)
class LiveTerminalSessionObservationDeviceTest {
    @get:Rule val rule = createComposeRule()

    private val ctx: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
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

    private fun state(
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

    private class DeterministicChannel(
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

        init {
            val banner = "ready\u001b]2;zmx-role;$nonce:$role:$generation\u001b\\"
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
            exitLatch.countDown()
            runCatching { pipeOut.close() }
            runCatching { pipeIn.close() }
        }
    }

    private class DeterministicTransport(
        private val roleFor: (String) -> String = { "leader" },
        private val onPresenceClose: ((String) -> Unit)? = null,
    ) : PaneTransport {
        val channels = CopyOnWriteArrayList<DeterministicChannel>()
        override fun openAttach(command: String, columns: Int, rows: Int): PaneTransport.Channel {
            val ch = DeterministicChannel(command, roleFor(command), channels.size + 1)
            channels += ch
            return ch
        }
        override fun questionPresence(paneId: String, viewer: String, close: Boolean): Boolean {
            if (close) onPresenceClose?.invoke(paneId)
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
        flow: MutableStateFlow<CatalogStream.State>,
        transport: DeterministicTransport,
        lookupFresh: () -> CatalogLookup = { flow.value.lookup("S1", win.id, nowSeconds = 1000.0) },
        drafts: ComposeDrafts = ComposeDrafts(),
    ) {
        rule.setContent {
            MaterialTheme {
                LivePaneScreen(
                    hostName = "Studio",
                    initialSession = initial,
                    window = win.id,
                    catalogStateFlow = flow,
                    lookupFresh = { _, _ -> lookupFresh() },
                    drafts = drafts,
                    hideSplitSwitch = false,
                    nowSeconds = { 1000.0 },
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
                            Text(if (split) "SplitCmd" else "SingleCmd")
                        }
                    },
                )
            }
        }
    }

    @Test fun liveRenameSplitAndUnsplitUpdateHeaderAndControlsWithoutReplacingPty() {
        val initial = session(name = "build", panes = listOf(p1))
        val flow = MutableStateFlow(state(initial))
        val transport = DeterministicTransport()
        mount(initial, flow, transport)

        rule.waitUntil(5_000) { transport.channels.size == 1 }
        rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("terminal-title")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("terminal-title").assertTextEquals("build")
        rule.onNodeWithTag("pane-switch").assertDoesNotExist()

        flow.value = state(session(name = "release", panes = listOf(p1, p2), axis = "vertical"))
        rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("pane-switch")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("terminal-title").assertTextEquals("release")
        rule.onNodeWithTag("pane-switch:0").assertIsDisplayed()
        rule.onNodeWithTag("pane-switch:1").assertIsDisplayed()
        assertEquals(1, transport.channels.size)

        flow.value = state(session(name = "release", panes = listOf(p1, p2.copy(held = true)), axis = "vertical"))
        rule.waitUntil(5_000) { rule.onAllNodes(hasText(ctx.getString(R.string.pane_stopped, ctx.getString(R.string.pane_right)))).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("pane-switch:1").assertIsNotEnabled()
        assertEquals(1, transport.channels.size)

        flow.value = state(session(name = "release", panes = listOf(p1)))
        rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("pane-switch")).fetchSemanticsNodes().isEmpty() }
        assertEquals(1, transport.channels.size)
        rule.onNodeWithText("Esc").performClick()
        rule.waitUntil(5_000) { transport.channels[0].written.contains("\u001b") }
    }

    @Test fun holdingOrSnoozingSelectedPaneGatesInputImmediatelyWithoutStealingSibling() {
        val initial = session(name = "work", panes = listOf(p1, p2))
        val flow = MutableStateFlow(state(initial))
        val transport = DeterministicTransport()
        mount(initial, flow, transport)

        rule.waitUntil(5_000) { transport.channels.size == 1 }
        rule.waitUntil(5_000) { rule.onAllNodes(hasText(ctx.getString(R.string.short_live), substring = true)).fetchSemanticsNodes().isNotEmpty() }

        rule.onNodeWithContentDescription(ctx.getString(R.string.key_compose)).performClick()
        rule.onNodeWithTag("compose-field").performTextInput("status")
        rule.onNodeWithTag("compose-send").assertIsEnabled()

        flow.value = state(session(name = "work", panes = listOf(p1.copy(held = true), p2)))
        rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("compose-reason")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("compose-send").assertIsNotEnabled()
        rule.onNodeWithTag("cmd-btn").assertIsNotEnabled()
        assertEquals(1, transport.channels.size)

        flow.value = state(session(name = "work", panes = listOf(p1, p2), snooze = CatalogSnooze(until = 5000.0, mode = "never", showing = false)))
        rule.waitUntil(5_000) { rule.onAllNodes(hasText(ctx.getString(R.string.pane_gate_snoozed))).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("compose-send").assertIsNotEnabled()
        rule.onNodeWithTag("cmd-btn").assertIsNotEnabled()
        assertEquals("", transport.channels[0].written)

        flow.value = state(initial)
        rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("compose-reason")).fetchSemanticsNodes().isEmpty() }
        rule.onNodeWithTag("compose-send").assertIsEnabled()
        rule.onNodeWithTag("cmd-btn").assertIsEnabled()
        assertEquals(1, transport.channels.size)
    }

    @Test fun daemonChangeGatesInputAndNeverAttachesToWrongDaemon() {
        val initial = session(name = "work", panes = listOf(p1))
        val flow = MutableStateFlow(state(initial))
        val transport = DeterministicTransport()
        mount(initial, flow, transport)

        rule.waitUntil(5_000) { transport.channels.size == 1 }
        rule.waitUntil(5_000) { rule.onAllNodes(hasText(ctx.getString(R.string.short_live), substring = true)).fetchSemanticsNodes().isNotEmpty() }

        flow.value = state(session(name = "work", panes = listOf(p1.copy(daemon = p2.daemon))))
        rule.waitUntil(5_000) { rule.onAllNodes(hasText(ctx.getString(R.string.pane_gate_daemon_changed))).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("cmd-btn").assertIsNotEnabled()
        rule.onNodeWithText("Esc").performClick()
        assertEquals("", transport.channels[0].written)
        assertEquals(1, transport.channels.size)

        transport.channels[0].drop()
        rule.waitUntil(5_000) { rule.onAllNodes(hasText(ctx.getString(R.string.session_gone))).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(1, transport.channels.size)
        assertEquals(p1.daemon, transport.channels[0].daemon)
    }

    @Test fun unsplitDisappearanceTransitionsToOriginalSiblingWithoutAutoClaiming() {
        val initial = session(name = "split", panes = listOf(p1, p2))
        val flow = MutableStateFlow(state(initial))
        val transport = DeterministicTransport(roleFor = { cmd ->
            if (cmd.contains(p1.daemon) && !cmd.contains("'ZMX_MANAGED_CLAIM=1'")) "follower" else "leader"
        })
        mount(initial, flow, transport)

        rule.waitUntil(5_000) { transport.channels.size == 1 }
        rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("pane-switch:1")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("pane-switch:1").performClick()
        rule.waitUntil(5_000) { transport.channels.size == 2 }
        assertTrue(transport.channels[1].claimed)
        assertEquals(p2.daemon, transport.channels[1].daemon)
        rule.waitUntil(5_000) { rule.onAllNodes(hasText(ctx.getString(R.string.short_live), substring = true)).fetchSemanticsNodes().isNotEmpty() }

        flow.value = state(session(name = "split", panes = listOf(p1)))
        rule.waitUntil(5_000) { rule.onAllNodes(hasText(ctx.getString(R.string.pane_gate_disappeared))).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(2, transport.channels.size)

        transport.channels[1].exit(0)
        rule.waitUntil(5_000) { transport.channels.size == 3 }
        assertEquals(p1.daemon, transport.channels[2].daemon)
        assertFalse(transport.channels[2].claimed)
        rule.waitUntil(5_000) { rule.onAllNodes(hasText(ctx.getString(R.string.take_back))).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun switchTargetRemovedDuringLeaveReattachesPreviousWithoutClaimOrEndsGone() {
        val initial = session(name = "split", panes = listOf(p1, p2))
        val flow = MutableStateFlow(state(initial))
        val leaveEntered = CountDownLatch(1)
        val allowLeaveFinish = CountDownLatch(1)
        val transport = DeterministicTransport(
            roleFor = { cmd -> if (cmd.contains("'ZMX_MANAGED_CLAIM=1'")) "leader" else "follower" },
            onPresenceClose = {
                leaveEntered.countDown()
                allowLeaveFinish.await(5, TimeUnit.SECONDS)
            },
        )
        mount(initial, flow, transport)

        rule.waitUntil(5_000) { transport.channels.size == 1 }
        rule.waitUntil(5_000) { rule.onAllNodes(hasText(ctx.getString(R.string.short_live), substring = true)).fetchSemanticsNodes().isNotEmpty() }

        rule.onNodeWithTag("pane-switch:1").performClick()
        assertTrue(leaveEntered.await(5, TimeUnit.SECONDS))
        flow.value = state(session(name = "split", panes = listOf(p1)))
        allowLeaveFinish.countDown()

        rule.waitUntil(5_000) { transport.channels.size == 2 }
        assertEquals(p1.daemon, transport.channels[1].daemon)
        assertFalse(transport.channels[1].claimed)
        rule.waitUntil(5_000) { rule.onAllNodes(hasText(ctx.getString(R.string.take_back))).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun switchTargetAndPreviousRemovedDuringLeaveEndsGoneWithoutStealingThirdPane() {
        val initial = session(name = "split", panes = listOf(p1, p2))
        val flow = MutableStateFlow(state(initial))
        val leaveEntered = CountDownLatch(1)
        val allowLeaveFinish = CountDownLatch(1)
        val transport = DeterministicTransport(
            onPresenceClose = {
                leaveEntered.countDown()
                allowLeaveFinish.await(5, TimeUnit.SECONDS)
            },
        )
        mount(initial, flow, transport)

        rule.waitUntil(5_000) { transport.channels.size == 1 }
        rule.waitUntil(5_000) { rule.onAllNodes(hasText(ctx.getString(R.string.short_live), substring = true)).fetchSemanticsNodes().isNotEmpty() }

        rule.onNodeWithTag("pane-switch:1").performClick()
        assertTrue(leaveEntered.await(5, TimeUnit.SECONDS))
        flow.value = state(session(name = "split", panes = listOf(p3)))
        allowLeaveFinish.countDown()

        rule.waitUntil(5_000) { rule.onAllNodes(hasText(ctx.getString(R.string.session_gone))).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(1, transport.channels.size)
    }

    @Test fun exitDistinguishesUnknownFromConfirmedGoneAndSurfacesStrandedDraftOnlyAfterLoss() {
        val initial = session(name = "work", panes = listOf(p1, p2))
        val flow = MutableStateFlow(state(initial))
        val drafts = ComposeDrafts()
        drafts.keep(p1.identity, "S1", "recover me")
        drafts.keep(p2.identity, "S1", "other side text")
        val freshRef = AtomicReference<CatalogLookup>(CatalogLookup.Unknown)
        val transport = DeterministicTransport()
        mount(initial, flow, transport, lookupFresh = { freshRef.get() }, drafts = drafts)

        rule.waitUntil(5_000) { transport.channels.size == 1 }
        rule.waitUntil(5_000) { rule.onAllNodes(hasText(ctx.getString(R.string.short_live), substring = true)).fetchSemanticsNodes().isNotEmpty() }

        // каталог неактуален + выход → Unknown (Retry есть, Copy draft и stranded НЕТ, черновик сохранён)
        flow.value = state(session(name = "work", panes = listOf(p1)), fresh = false, status = CatalogStream.Status.Retrying(UiText.raw("offline")))
        transport.channels[0].exit(0)
        rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("retry-unknown")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("copy-draft").assertDoesNotExist()
        rule.onNodeWithTag("stranded-copy").assertDoesNotExist()
        assertEquals("recover me", drafts.text(p1.identity))

        // подтверждённая пропажа всей сессии → Retry переводит в Gone и предлагает Copy draft
        freshRef.set(CatalogLookup.Missing)
        flow.value = state(null, fresh = true)
        rule.onNodeWithTag("retry-unknown").performClick()
        rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("copy-draft")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("copy-draft").performClick()
        val clip = ctx.getSystemService(ClipboardManager::class.java).primaryClip!!.getItemAt(0).text.toString()
        assertEquals("recover me", clip)
    }
}
