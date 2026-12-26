package dev.agdroid.ui

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextRange
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.termux.terminal.RemotePty
import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import dev.agdroid.R
import dev.agdroid.core.CatalogEndpoint
import dev.agdroid.core.CatalogPane
import dev.agdroid.core.ComposeDrafts
import dev.agdroid.ssh.FakeMac
import dev.agdroid.ssh.HostCheck
import dev.agdroid.ssh.HostConnection
import dev.agdroid.ssh.PaneController
import dev.agdroid.ssh.PresentStream
import dev.agdroid.ssh.ecKeyPair
import dev.agdroid.ssh.ecOpenSsh
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Production TerminalScreen integration tests (real TerminalView, PaneController, PresentStream, ComposeDrafts,
 * and Apache MINA FakeMac) exercising Insert/Send under held writer, EOF, draft edits, selection-only moves,
 * pane recreation, leadership loss, page/ask/Back cancellation, and atomic clipboard bracketed paste.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "ru")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TerminalComposeProductionTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val pane = CatalogPane(
        "11111111-1111-1111-1111-111111111111",
        "agterm-11111111111111111111111111111111",
        CatalogEndpoint("/Applications/agterm.app/Contents/MacOS/zmx", "/Users/me/zmx"),
    )
    private val pageId = "6AC1F12D-6865-4A48-9E7D-51A055FFBBC1"
    private val revCounter = AtomicInteger(10)

    private fun composeDesc(): String =
        ApplicationProvider.getApplicationContext<Context>().getString(R.string.key_compose)

    private fun <T> awaitState(flow: StateFlow<T>, timeoutMs: Long = 8_000, predicate: (T) -> Boolean): T {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!predicate(flow.value) && System.currentTimeMillis() < deadline) {
            rule.waitForIdle()
            runCatching {
                runBlocking { withTimeout(50) { flow.first(predicate) } }
            }
        }
        rule.waitForIdle()
        val v = flow.value
        assertTrue("state did not satisfy predicate within ${timeoutMs}ms (actual=$v)", predicate(v))
        return v
    }

    private fun awaitPresentFrame(mac: FakeMac, timeoutMs: Long = 5_000, predicate: (String) -> Boolean): List<String> {
        val seen = mutableListOf<String>()
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            rule.waitForIdle()
            val frame = mac.presentReceived.poll(40, TimeUnit.MILLISECONDS) ?: continue
            seen += frame
            if (predicate(frame)) return seen
        }
        throw AssertionError("expected presentation frame not received within ${timeoutMs}ms; seen=$seen")
    }

    /** Sends a Ping over PresentStream and awaits its Ack to deterministically drain PresentStream's FIFO writer. */
    private fun drainPresentStream(mac: FakeMac): List<String> {
        mac.presentOut!!("""{"gen":7,"kind":"ping","rev":${revCounter.incrementAndGet()},"ping":{}}""")
        return awaitPresentFrame(mac) { it.contains("\"kind\":\"ack\"") }
    }

    private fun drainPtyBytes(mac: FakeMac): String {
        val sb = StringBuilder()
        while (true) {
            val b = mac.attachInput.poll() ?: break
            sb.append(b.toChar())
        }
        return sb.toString()
    }

    private fun awaitPtyString(mac: FakeMac, expected: String, timeoutMs: Long = 5_000) {
        val sb = StringBuilder()
        val deadline = System.currentTimeMillis() + timeoutMs
        while (sb.length < expected.length && System.currentTimeMillis() < deadline) {
            rule.waitForIdle()
            val b = mac.attachInput.poll(50, TimeUnit.MILLISECONDS) ?: continue
            sb.append(b.toChar())
        }
        assertEquals(expected, sb.toString())
    }

    @Test fun terminalEmulatorClipboardPasteIsSingleAtomicWriteAndSkipsEmpty() {
        val writes = CopyOnWriteArrayList<String>()
        val pty = object : RemotePty {
            override fun start(columns: Int, rows: Int, sink: RemotePty.Sink) {}
            override fun write(data: ByteArray, offset: Int, count: Int) {
                writes += String(data, offset, count, Charsets.UTF_8)
            }
            override fun resize(columns: Int, rows: Int) {}
            override fun close() {}
        }
        val noopClient = object : TerminalSessionClient {
            override fun onTextChanged(changedSession: TerminalSession) {}
            override fun onTitleChanged(changedSession: TerminalSession) {}
            override fun onSessionFinished(finishedSession: TerminalSession) {}
            override fun onCopyTextToClipboard(session: TerminalSession, text: String) {}
            override fun onPasteTextFromClipboard(session: TerminalSession) {}
            override fun onBell(session: TerminalSession) {}
            override fun onColorsChanged(session: TerminalSession) {}
            override fun onTerminalCursorStateChange(state: Boolean) {}
            override fun getTerminalCursorStyle(): Int? = null
            override fun logError(tag: String, message: String) {}
            override fun logWarn(tag: String, message: String) {}
            override fun logInfo(tag: String, message: String) {}
            override fun logDebug(tag: String, message: String) {}
            override fun logVerbose(tag: String, message: String) {}
            override fun logStackTraceWithMessage(tag: String, message: String, e: Exception) {}
            override fun logStackTrace(tag: String, e: Exception) {}
        }
        val session = TerminalSession(pty, 100, noopClient)
        val emu = TerminalEmulator(session, 80, 24, 10, 20, 100, noopClient)
        val dec2004 = "\u001b[?2004h".toByteArray()
        emu.append(dec2004, dec2004.size)
        assertTrue(emu.isBracketedPasteMode())

        emu.paste("\u001b\u0080\u009f")
        assertTrue("empty-after-sanitization clipboard paste must write nothing: $writes", writes.isEmpty())

        emu.paste("line1\nline2")
        assertEquals(listOf("\u001b[200~line1\rline2\u001b[201~"), writes.toList())
    }

    @Test fun productionTerminalScreenInsertHeldThroughEofKeepsDraftAndSendsNoStatusClear() =
        runHeldEofTest(sends = false)

    @Test fun productionTerminalScreenSendHeldThroughEofKeepsDraftAndSendsNoStatusClear() =
        runHeldEofTest(sends = true)

    private fun runHeldEofTest(sends: Boolean) {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ComposePrefs.setSends(ctx, sends)
        val mac = FakeMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val connect = {
            HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
        }
        val controller = PaneController(connect, pane, agent = false, redrawDelayMs = 60_000, presenceEveryMs = 60_000)
        val stream = PresentStream(connect, session = "sess-1", pane = pane.identity)
        val drafts = ComposeDrafts()
        val writerEntered = CountDownLatch(1)
        val releaseWriter = CountDownLatch(1)
        val writerCompleted = CountDownLatch(1)
        val holdWriter = AtomicBoolean(false)
        controller.beforeWriterDequeue = {
            if (holdWriter.get()) {
                writerEntered.countDown()
                releaseWriter.await(5, TimeUnit.SECONDS)
            }
        }
        controller.onWriterTaskDone = {
            if (holdWriter.get()) writerCompleted.countDown()
        }
        var showScreen by mutableStateOf(true)
        try {
            rule.setContent {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    if (showScreen) {
                        TerminalScreen(
                            title = "agdroid-test",
                            controller = controller,
                            stream = stream,
                            drafts = drafts,
                            draftPane = pane.identity,
                            draftSession = "sess-1",
                        )
                    }
                }
            }
            awaitState(controller.state) { it == PaneController.Phase.Live }
            awaitState(stream.link) { it == PresentStream.Link.LIVE }
            awaitPresentFrame(mac) { it.contains("\"lead.report\"") && it.contains(pane.identity) }
            drainPresentStream(mac) // drains initial select status.clear cleanly

            rule.onNodeWithContentDescription(composeDesc()).performClick()
            rule.onNodeWithTag("compose-field").performTextInput("keep-on-eof-$sends")
            rule.waitForIdle()
            assertEquals("keep-on-eof-$sends", drafts.text(pane.identity))

            holdWriter.set(true)
            rule.onNodeWithTag("compose-send").performClick()
            assertTrue("writer entered before EOF (sends=$sends)", writerEntered.await(5, TimeUnit.SECONDS))

            // Real wire EOF while writer is parked; await retirement before releasing writer.
            mac.attachEof!!()
            awaitState(controller.state) { it != PaneController.Phase.Live }
            releaseWriter.countDown()
            assertTrue("writer task completed after EOF", writerCompleted.await(5, TimeUnit.SECONDS))
            rule.waitForIdle()
            rule.mainClock.advanceTimeBy(500)
            rule.waitForIdle()

            assertEquals("draft kept in ComposeDrafts (sends=$sends)", "keep-on-eof-$sends", drafts.text(pane.identity))
            rule.onNodeWithTag("compose-field").assertTextEquals("keep-on-eof-$sends")
            assertEquals("zero bytes on PTY wire (sends=$sends)", "", drainPtyBytes(mac))

            // Drain PresentStream AFTER writer completes (through lead revocation + ping/ack) and verify 0 key/submit status.clear!
            val revokedFrames = awaitPresentFrame(mac) { it.contains("\"lead.report\"") && it.contains("\"leaders\":[]") }
            val ackFrames = drainPresentStream(mac)
            val allPostEof = revokedFrames + ackFrames
            assertTrue(
                "zero key/submit status.clear after discarded paste (sends=$sends): $allPostEof",
                allPostEof.none { it.contains("\"status.clear\"") && (it.contains("\"key\"") || it.contains("\"submit\"")) },
            )
        } finally {
            releaseWriter.countDown()
            showScreen = false
            rule.waitForIdle()
            controller.close()
            stream.close()
            mac.close()
        }
    }

    @Test fun productionTerminalScreenInsertPreservesNewerDraftEditWhilePasteHeld() =
        runEditWhileHeldTest(sends = false)

    @Test fun productionTerminalScreenSendPreservesNewerDraftEditWhilePasteHeld() =
        runEditWhileHeldTest(sends = true)

    private fun runEditWhileHeldTest(sends: Boolean) {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ComposePrefs.setSends(ctx, sends)
        val mac = FakeMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val connect = {
            HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
        }
        val controller = PaneController(connect, pane, agent = false, redrawDelayMs = 60_000, presenceEveryMs = 60_000)
        val drafts = ComposeDrafts()
        val writerEntered = CountDownLatch(1)
        val releaseWriter = CountDownLatch(1)
        val writerCompleted = CountDownLatch(1)
        val holdWriter = AtomicBoolean(false)
        controller.beforeWriterDequeue = {
            if (holdWriter.compareAndSet(true, false)) {
                writerEntered.countDown()
                releaseWriter.await(5, TimeUnit.SECONDS)
            }
        }
        controller.onWriterTaskDone = { writerCompleted.countDown() }
        var showScreen by mutableStateOf(true)
        try {
            rule.setContent {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    if (showScreen) {
                        TerminalScreen(
                            title = "agdroid-test",
                            controller = controller,
                            drafts = drafts,
                            draftPane = pane.identity,
                            draftSession = "sess-1",
                        )
                    }
                }
            }
            awaitState(controller.state) { it == PaneController.Phase.Live }

            rule.onNodeWithContentDescription(composeDesc()).performClick()
            rule.onNodeWithTag("compose-field").performTextInput("A")
            rule.waitForIdle()

            holdWriter.set(true)
            rule.onNodeWithTag("compose-send").performClick()
            assertTrue("writer parked for A (sends=$sends)", writerEntered.await(5, TimeUnit.SECONDS))

            // User edits draft while A is still in flight -> newer revision "AB".
            rule.onNodeWithTag("compose-field").performTextInput("B")
            rule.waitForIdle()
            assertEquals("AB", drafts.text(pane.identity))

            releaseWriter.countDown()
            assertTrue("writer completed A", writerCompleted.await(5, TimeUnit.SECONDS))
            awaitPtyString(mac, "A")
            rule.waitForIdle()
            assertEquals("newer draft AB survived in ComposeDrafts (sends=$sends)", "AB", drafts.text(pane.identity))
            rule.onNodeWithTag("compose-field").assertTextEquals("AB")
        } finally {
            releaseWriter.countDown()
            showScreen = false
            rule.waitForIdle()
            controller.close()
            mac.close()
        }
    }

    @Test fun productionTerminalScreenInsertBlocksResubmitAcrossRecreationAndPreservesSelectionRevision() =
        runRecreationAndSelectionTest(sends = false)

    @Test fun productionTerminalScreenSendBlocksResubmitAcrossRecreationAndPreservesSelectionRevision() =
        runRecreationAndSelectionTest(sends = true)

    @OptIn(ExperimentalTestApi::class)
    private fun runRecreationAndSelectionTest(sends: Boolean) {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ComposePrefs.setSends(ctx, sends)
        val mac = FakeMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val connect = {
            HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
        }
        val controller1 = PaneController(connect, pane, agent = false, redrawDelayMs = 60_000, presenceEveryMs = 60_000)
        val controller2 = PaneController(connect, pane, agent = false, redrawDelayMs = 60_000, presenceEveryMs = 60_000)
        val drafts = ComposeDrafts()
        val flushedAndHeld = CountDownLatch(1)
        val releaseSettlement = CountDownLatch(1)
        val settlementDone = CountDownLatch(1)
        // Hold controller1 between wire flush and settlement!
        controller1.onTyped = {
            flushedAndHeld.countDown()
            releaseSettlement.await(5, TimeUnit.SECONDS)
        }
        controller1.onWriterTaskDone = { settlementDone.countDown() }
        var screen by mutableIntStateOf(1)
        var showScreen by mutableStateOf(true)
        try {
            rule.setContent {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    if (showScreen) {
                        key(screen) {
                            TerminalScreen(
                                title = "agdroid-test",
                                controller = if (screen == 1) controller1 else controller2,
                                drafts = drafts,
                                draftPane = pane.identity,
                                draftSession = "sess-1",
                            )
                        }
                    }
                }
            }
            awaitState(controller1.state) { it == PaneController.Phase.Live }

            rule.onNodeWithContentDescription(composeDesc()).performClick()
            rule.onNodeWithTag("compose-field").performTextInput("A1")
            rule.waitForIdle()
            val revBeforeMove = drafts.draft(pane.identity)!!.revision

            // Submit A1: flushes on PTY wire and parks before settlement.
            rule.onNodeWithTag("compose-send").performClick()
            assertTrue("A1 flushed on wire (sends=$sends)", flushedAndHeld.await(5, TimeUnit.SECONDS))
            awaitPtyString(mac, "A1")

            // Caret / selection-only move on unchanged text must NOT create a new revision or drop the claim!
            rule.onNodeWithTag("compose-field").performTextInputSelection(TextRange(0, 1))
            rule.waitForIdle()
            val afterSelect = drafts.draft(pane.identity)!!
            assertEquals("selection-only move preserved revision (sends=$sends)", revBeforeMove, afterSelect.revision)
            assertTrue("selection-only move preserved claim (sends=$sends)", afterSelect.claiming)
            rule.onNodeWithTag("compose-send").assertIsNotEnabled()

            // Leave and reopen the same pane while A1 is STILL between flush and settlement!
            screen = 2
            awaitState(controller2.state) { it == PaneController.Phase.Live }
            rule.onNodeWithContentDescription(composeDesc()).performClick()
            rule.waitForIdle()
            // Recreated editor restores A1 atomically with claiming=true -> CANNOT resubmit A1!
            rule.onNodeWithTag("compose-field").assertTextEquals("A1")
            rule.onNodeWithTag("compose-send").assertIsNotEnabled()
            assertEquals("duplicate claim rejected across recreation", null, drafts.claim(pane.identity, revBeforeMove))

            // Release settlement -> A1 clears ONCE from both ComposeDrafts and recreated Screen 2!
            releaseSettlement.countDown()
            assertTrue("settlement completed", settlementDone.await(5, TimeUnit.SECONDS))
            awaitState(drafts.drafts) { it[pane.identity] == null }
            rule.waitForIdle()
            assertEquals("delivered A1 cleared from ComposeDrafts (sends=$sends)", null, drafts.text(pane.identity))
            rule.onNodeWithTag("compose-field").assertDoesNotExist()
            assertEquals("no duplicate paste bytes on PTY (sends=$sends)", "", drainPtyBytes(mac))
        } finally {
            releaseSettlement.countDown()
            showScreen = false
            rule.waitForIdle()
            controller1.close()
            controller2.close()
            mac.close()
        }
    }

    @Test fun productionTerminalScreenSendFlushedAcrossLeadershipLossClearsOnceAndSuppressesReturn() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ComposePrefs.setSends(ctx, true)
        val mac = FakeMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val connect = {
            HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
        }
        val controller = PaneController(connect, pane, agent = false, redrawDelayMs = 60_000, presenceEveryMs = 60_000)
        val drafts = ComposeDrafts()
        val flushedAndWaitingForTakenBack = CountDownLatch(1)
        val takenBackProcessedOnMain = CountDownLatch(1)
        val writerDone = CountDownLatch(1)
        controller.onTyped = {
            flushedAndWaitingForTakenBack.countDown()
            takenBackProcessedOnMain.await(5, TimeUnit.SECONDS)
        }
        controller.onWriterTaskDone = { writerDone.countDown() }
        var showScreen by mutableStateOf(true)
        try {
            rule.setContent {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    if (showScreen) {
                        TerminalScreen(
                            title = "agdroid-test",
                            controller = controller,
                            drafts = drafts,
                            draftPane = pane.identity,
                            draftSession = "sess-1",
                        )
                    }
                }
            }
            awaitState(controller.state) { it == PaneController.Phase.Live }

            rule.onNodeWithContentDescription(composeDesc()).performClick()
            rule.onNodeWithTag("compose-field").performTextInput("once")
            rule.waitForIdle()
            assertEquals("once", drafts.text(pane.identity))

            rule.onNodeWithTag("compose-send").performClick()
            assertTrue("paste flushed on wire", flushedAndWaitingForTakenBack.await(5, TimeUnit.SECONDS))
            awaitPtyString(mac, "once")

            // Deliver TakenBack BEFORE paste settlement reaches Main so ComposeSend.drop() advances sendEpoch.
            mac.attachOut!!("\u001b]2;zmx-role;${mac.lastAttachNonce}:follower:2\u001b\\")
            awaitState(controller.state) { it == PaneController.Phase.TakenBack }

            takenBackProcessedOnMain.countDown()
            assertTrue("writer task completed", writerDone.await(5, TimeUnit.SECONDS))
            awaitState(drafts.drafts) { it[pane.identity] == null }
            rule.mainClock.advanceTimeBy(600)
            rule.waitForIdle()

            assertEquals("delivered draft cleared once even after TakenBack", null, drafts.text(pane.identity))
            rule.onNodeWithTag("compose-field").assertDoesNotExist()
            assertEquals("follow-up Return must be suppressed after TakenBack", "", drainPtyBytes(mac))
        } finally {
            takenBackProcessedOnMain.countDown()
            showScreen = false
            rule.waitForIdle()
            controller.close()
            mac.close()
        }
    }

    @Test fun productionTerminalScreenSendCoveredByAskEnterAndLeaveNeverSendsCrOrSubmitStatusClear() =
        runCoverCancellationTest(coverMode = "ask-enter-and-leave")

    @Test fun productionTerminalScreenSendCoveredByPageNeverSendsCrOrSubmitStatusClear() =
        runCoverCancellationTest(coverMode = "page")

    private fun runCoverCancellationTest(coverMode: String) {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ComposePrefs.setSends(ctx, true)
        val mac = FakeMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val connect = {
            HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
        }
        val controller = PaneController(connect, pane, agent = false, redrawDelayMs = 60_000, presenceEveryMs = 60_000)
        val stream = PresentStream(connect, session = "sess-1", pane = pane.identity)
        val drafts = ComposeDrafts()
        val writerCalls = AtomicInteger()
        val returnEnteredWriter = CountDownLatch(1)
        val releaseReturn = CountDownLatch(1)
        val returnFinishedWriter = CountDownLatch(1)
        val holdSecondWrite = AtomicBoolean(false)
        controller.beforeWriterDequeue = {
            if (holdSecondWrite.get() && writerCalls.incrementAndGet() == 2) {
                returnEnteredWriter.countDown()
                releaseReturn.await(5, TimeUnit.SECONDS)
            }
        }
        controller.onWriterTaskDone = {
            if (writerCalls.get() == 2) returnFinishedWriter.countDown()
        }
        var showScreen by mutableStateOf(true)
        try {
            rule.setContent {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    if (showScreen) {
                        TerminalScreen(
                            title = "agdroid-test",
                            controller = controller,
                            stream = stream,
                            drafts = drafts,
                            draftPane = pane.identity,
                            draftSession = "sess-1",
                        )
                    }
                }
            }
            awaitState(controller.state) { it == PaneController.Phase.Live }
            awaitState(stream.link) { it == PresentStream.Link.LIVE }
            awaitPresentFrame(mac) { it.contains("\"lead.report\"") && it.contains(pane.identity) }
            drainPresentStream(mac)

            rule.onNodeWithContentDescription(composeDesc()).performClick()
            rule.onNodeWithTag("compose-field").performTextInput("go")
            rule.waitForIdle()

            // Let paste ("go") flush normally, then park its delayed Return at writer dequeue!
            holdSecondWrite.set(true)
            rule.onNodeWithTag("compose-send").performClick()
            awaitPtyString(mac, "go")
            awaitState(drafts.drafts) { it[pane.identity] == null }
            drainPresentStream(mac) // drains "key" status.clear from paste

            // Advance past 300ms GAP_MS so delayed Return enters PaneController.writer and parks at dequeue.
            rule.mainClock.advanceTimeBy(400)
            rule.waitForIdle()
            assertTrue("delayed Return queued at writer dequeue ($coverMode)", returnEnteredWriter.await(5, TimeUnit.SECONDS))

            // Cover the terminal BEFORE releasing the queued Return!
            val beforeEpoch = stream.coverEpoch
            if (coverMode == "ask-enter-and-leave") {
                // Ask enters AND is dismissed before Main hears about it: coverEpoch + invalidateInput must still block CR!
                mac.presentOut!!("""{"gen":7,"kind":"ask.request","rev":${revCounter.incrementAndGet()},"ask":{"id":"ASK1","owner":7,"title":"Confirm?","buttons":[{"id":"y","label":"Yes"}],"pane":"${pane.identity}"}}""")
                runBlocking { withTimeout(5_000) { stream.ask.first { it != null } } }
                assertTrue("coverEpoch advanced on ask", stream.coverEpoch > beforeEpoch)
                mac.presentOut!!("""{"gen":7,"kind":"ask.dismiss","rev":${revCounter.incrementAndGet()},"ask":{"id":"ASK1","owner":7}}""")
                runBlocking { withTimeout(5_000) { stream.ask.first { it == null } } }
            } else {
                mac.presentOut!!("""{"gen":7,"kind":"page.request","rev":${revCounter.incrementAndGet()},"page":{"page":"$pageId","offer":9,"token":"PT","identity":"doc","javascript":false,"navigation":false,"browse":false,"persistent":false,"pane":"${pane.identity}","source":{"url":{"_0":"https://example.com/"}}}}""")
                runBlocking { withTimeout(5_000) { stream.pages.shown.first { it.isNotEmpty() } } }
                assertTrue("coverEpoch advanced on page", stream.coverEpoch > beforeEpoch)
            }

            // Release queued Return and wait for writer task completion + PresentStream drain!
            releaseReturn.countDown()
            assertTrue("queued Return writer task finished ($coverMode)", returnFinishedWriter.await(5, TimeUnit.SECONDS))
            val postFrames = drainPresentStream(mac)

            // Verify ZERO CR arrived on PTY and ZERO "submit" status.clear reached PresentStream!
            assertEquals("no CR may reach PTY after $coverMode", "", drainPtyBytes(mac))
            assertTrue(
                "no submit status.clear after $coverMode: $postFrames",
                postFrames.none { it.contains("\"status.clear\"") && it.contains("\"submit\"") },
            )
        } finally {
            releaseReturn.countDown()
            showScreen = false
            rule.waitForIdle()
            controller.close()
            stream.close()
            mac.close()
        }
    }

    @Test fun productionTerminalScreenSendDismissedByBackNeverSendsCrOrSubmitStatusClear() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ComposePrefs.setSends(ctx, true)
        val mac = FakeMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val connect = {
            HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
        }
        val controller = PaneController(connect, pane, agent = false, redrawDelayMs = 60_000, presenceEveryMs = 60_000)
        val stream = PresentStream(connect, session = "sess-1", pane = pane.identity)
        val drafts = ComposeDrafts()
        val writerEntered = CountDownLatch(1)
        val releaseWriter = CountDownLatch(1)
        val writerFinished = CountDownLatch(1)
        val holdWriter = AtomicBoolean(false)
        controller.beforeWriterDequeue = {
            if (holdWriter.get()) {
                writerEntered.countDown()
                releaseWriter.await(5, TimeUnit.SECONDS)
            }
        }
        controller.onWriterTaskDone = {
            if (holdWriter.get()) writerFinished.countDown()
        }
        var showScreen by mutableStateOf(true)
        try {
            rule.setContent {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    if (showScreen) {
                        TerminalScreen(
                            title = "agdroid-test",
                            controller = controller,
                            stream = stream,
                            drafts = drafts,
                            draftPane = pane.identity,
                            draftSession = "sess-1",
                        )
                    }
                }
            }
            awaitState(controller.state) { it == PaneController.Phase.Live }
            awaitState(stream.link) { it == PresentStream.Link.LIVE }
            awaitPresentFrame(mac) { it.contains("\"lead.report\"") && it.contains(pane.identity) }
            drainPresentStream(mac)

            rule.onNodeWithContentDescription(composeDesc()).performClick()
            rule.onNodeWithTag("compose-field").performTextInput("abort-on-back")
            rule.waitForIdle()

            // Hold paste in writer, then press Back to hide Text!
            holdWriter.set(true)
            rule.onNodeWithTag("compose-send").performClick()
            assertTrue("paste entered writer", writerEntered.await(5, TimeUnit.SECONDS))

            rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
            rule.waitForIdle()
            rule.onNodeWithTag("compose-field").assertDoesNotExist()

            // Release writer, await completion, advance past GAP_MS, and drain PresentStream!
            releaseWriter.countDown()
            assertTrue("writer task finished after Back", writerFinished.await(5, TimeUnit.SECONDS))
            rule.mainClock.advanceTimeBy(500)
            rule.waitForIdle()
            val postFrames = drainPresentStream(mac)

            assertEquals("no bytes or CR may reach PTY after Back dismissal", "", drainPtyBytes(mac))
            assertEquals("draft kept after Back cancelled stalled paste", "abort-on-back", drafts.text(pane.identity))
            assertTrue(
                "no submit status.clear after Back dismissal: $postFrames",
                postFrames.none { it.contains("\"status.clear\"") && it.contains("\"submit\"") },
            )
        } finally {
            releaseWriter.countDown()
            showScreen = false
            rule.waitForIdle()
            controller.close()
            stream.close()
            mac.close()
        }
    }

    @Test fun productionTerminalScreenNormalUncoveredSendDeliversPasteCrAndSubmitStatusClear() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ComposePrefs.setSends(ctx, true)
        val mac = FakeMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val connect = {
            HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
        }
        val controller = PaneController(connect, pane, agent = false, redrawDelayMs = 60_000, presenceEveryMs = 60_000)
        val stream = PresentStream(connect, session = "sess-1", pane = pane.identity)
        val drafts = ComposeDrafts()
        var showScreen by mutableStateOf(true)
        try {
            rule.setContent {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    if (showScreen) {
                        TerminalScreen(
                            title = "agdroid-test",
                            controller = controller,
                            stream = stream,
                            drafts = drafts,
                            draftPane = pane.identity,
                            draftSession = "sess-1",
                        )
                    }
                }
            }
            awaitState(controller.state) { it == PaneController.Phase.Live }
            awaitState(stream.link) { it == PresentStream.Link.LIVE }
            awaitPresentFrame(mac) { it.contains("\"lead.report\"") && it.contains(pane.identity) }
            drainPresentStream(mac)

            rule.onNodeWithContentDescription(composeDesc()).performClick()
            rule.onNodeWithTag("compose-field").performTextInput("run")
            rule.waitForIdle()
            rule.onNodeWithTag("compose-send").performClick()

            awaitPtyString(mac, "run")
            awaitState(drafts.drafts) { it[pane.identity] == null }
            rule.mainClock.advanceTimeBy(400)
            rule.waitForIdle()
            awaitPtyString(mac, "\r")
            val frames = awaitPresentFrame(mac) { it.contains("\"status.clear\"") && it.contains("\"submit\"") }
            assertTrue("submit status.clear delivered on uncovered Send: $frames", frames.any { it.contains("\"submit\"") })
            rule.onNodeWithTag("compose-field").assertDoesNotExist()
        } finally {
            showScreen = false
            rule.waitForIdle()
            controller.close()
            stream.close()
            mac.close()
        }
    }

    @Test fun productionTerminalScreenHiddenPageStackAllowsInputReopenBlocksUserKeysWhileVtReplyStillWorks() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ComposePrefs.setSends(ctx, false)
        val mac = FakeMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val connect = {
            HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
        }
        val controller = PaneController(connect, pane, agent = false, redrawDelayMs = 60_000, presenceEveryMs = 60_000)
        val stream = PresentStream(connect, session = "sess-1", pane = pane.identity)
        val drafts = ComposeDrafts()
        val page1 = "6AC1F12D-6865-4A48-9E7D-51A055FFBBC1"
        val page2 = "7BD2F23E-7976-5B59-8F8E-62B166AACCD2"
        var showScreen by mutableStateOf(true)
        try {
            rule.setContent {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    if (showScreen) {
                        TerminalScreen(
                            title = "agdroid-test",
                            controller = controller,
                            stream = stream,
                            drafts = drafts,
                            draftPane = pane.identity,
                            draftSession = "sess-1",
                        )
                    }
                }
            }
            awaitState(controller.state) { it == PaneController.Phase.Live }
            awaitState(stream.link) { it == PresentStream.Link.LIVE }
            awaitPresentFrame(mac) { it.contains("\"lead.report\"") && it.contains(pane.identity) }
            drainPresentStream(mac)

            // Open a stack of 2 pages (session slot + pane slot).
            mac.presentOut!!("""{"gen":7,"kind":"page.request","rev":${revCounter.incrementAndGet()},"page":{"page":"$page1","offer":1,"token":"P1","identity":"session-doc","javascript":false,"navigation":false,"browse":false,"persistent":false,"source":{"url":{"_0":"https://example.com/1"}}}}""")
            mac.presentOut!!("""{"gen":7,"kind":"page.request","rev":${revCounter.incrementAndGet()},"page":{"page":"$page2","offer":2,"token":"P2","identity":"pane-doc","javascript":false,"navigation":false,"browse":false,"persistent":false,"pane":"${pane.identity}","source":{"url":{"_0":"https://example.com/2"}}}}""")
            awaitState(stream.pages.shown) { it.size == 2 }
            assertTrue("visible page stack covers terminal", stream.coverageSnapshot().covered)

            // Hide BOTH pages (matching Terminal button): mounted hidden pages must NOT block PTY input or Compose!
            stream.pages.setHidden(page2, true)
            assertTrue("one visible page still covers terminal", stream.coverageSnapshot().covered)
            stream.pages.setHidden(page1, true)
            awaitState(stream.coverage) { !it.covered }

            // Physical key + Compose Insert both deliver real PTY bytes while pages stay mounted & hidden!
            controller.write("x".toByteArray(), 0, 1)
            awaitPtyString(mac, "x")
            rule.onNodeWithContentDescription(composeDesc()).performClick()
            rule.onNodeWithTag("compose-field").performTextInput("ok")
            rule.waitForIdle()
            rule.onNodeWithTag("compose-send").performClick()
            awaitPtyString(mac, "ok")
            awaitState(drafts.drafts) { it[pane.identity] == null }
            drainPresentStream(mac)

            // Reopen ONE hidden page -> advances cover epoch and blocks user keys!
            val epochBeforeReopen = stream.coverageSnapshot().epoch
            stream.pages.setHidden(page1, false)
            awaitState(stream.coverage) { it.covered && it.epoch > epochBeforeReopen }

            // User key MUST send nothing while reopened page covers terminal.
            assertFalse(controller.writeTracked("y".toByteArray()))

            // VT DSR query (\u001b[5n) from Mac MUST still receive emulator reply (\u001b[0n) under cover, with 0 onTyped/status.clear!
            mac.attachOut!!("\u001b[5n")
            awaitPtyString(mac, "\u001b[0n")
            val postFrames = drainPresentStream(mac)
            assertTrue(
                "VT reply must not emit user status.clear: $postFrames",
                postFrames.none { it.contains("\"status.clear\"") && (it.contains("\"key\"") || it.contains("\"submit\"")) },
            )
            assertEquals("no user bytes leaked alongside VT reply", "", drainPtyBytes(mac))
        } finally {
            showScreen = false
            rule.waitForIdle()
            controller.close()
            stream.close()
            mac.close()
        }
    }

    @Test fun productionTerminalScreenBriefCoverClosedBeforeOnShownStillCancelsQueuedReturn() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ComposePrefs.setSends(ctx, true)
        val mac = FakeMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val connect = {
            HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
        }
        val controller = PaneController(connect, pane, agent = false, redrawDelayMs = 60_000, presenceEveryMs = 60_000)
        val stream = PresentStream(connect, session = "sess-1", pane = pane.identity)
        val drafts = ComposeDrafts()
        val writerCalls = AtomicInteger()
        val returnEnteredWriter = CountDownLatch(1)
        val releaseReturn = CountDownLatch(1)
        val returnFinishedWriter = CountDownLatch(1)
        val holdSecondWrite = AtomicBoolean(false)
        val holdBeforeNotify = AtomicBoolean(false)
        val coverPublishedHeld = CountDownLatch(1)
        val releaseNotify = CountDownLatch(1)
        controller.beforeWriterDequeue = {
            if (holdSecondWrite.get() && writerCalls.incrementAndGet() == 2) {
                returnEnteredWriter.countDown()
                releaseReturn.await(5, TimeUnit.SECONDS)
            }
        }
        controller.onWriterTaskDone = {
            if (writerCalls.get() == 2) returnFinishedWriter.countDown()
        }
        stream.afterCoverPublishedBeforeNotify = {
            if (holdBeforeNotify.compareAndSet(true, false)) {
                coverPublishedHeld.countDown()
                releaseNotify.await(5, TimeUnit.SECONDS)
            }
        }
        var showScreen by mutableStateOf(true)
        try {
            rule.setContent {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    if (showScreen) {
                        TerminalScreen(
                            title = "agdroid-test",
                            controller = controller,
                            stream = stream,
                            drafts = drafts,
                            draftPane = pane.identity,
                            draftSession = "sess-1",
                        )
                    }
                }
            }
            awaitState(controller.state) { it == PaneController.Phase.Live }
            awaitState(stream.link) { it == PresentStream.Link.LIVE }
            awaitPresentFrame(mac) { it.contains("\"lead.report\"") && it.contains(pane.identity) }
            drainPresentStream(mac)

            rule.onNodeWithContentDescription(composeDesc()).performClick()
            rule.onNodeWithTag("compose-field").performTextInput("go")
            rule.waitForIdle()

            holdSecondWrite.set(true)
            rule.onNodeWithTag("compose-send").performClick()
            awaitPtyString(mac, "go")
            awaitState(drafts.drafts) { it[pane.identity] == null }
            drainPresentStream(mac)

            rule.mainClock.advanceTimeBy(400)
            rule.waitForIdle()
            assertTrue("delayed Return queued at writer dequeue", returnEnteredWriter.await(5, TimeUnit.SECONDS))

            // Open page and HOLD producer BEFORE onCoverChanged runs, then close page from Main!
            holdBeforeNotify.set(true)
            mac.presentOut!!("""{"gen":7,"kind":"page.request","rev":${revCounter.incrementAndGet()},"page":{"page":"$pageId","offer":9,"token":"PT","identity":"brief","javascript":false,"navigation":false,"browse":false,"persistent":false,"pane":"${pane.identity}","source":{"url":{"_0":"https://example.com/"}}}}""")
            assertTrue("page producer held before onCoverChanged", coverPublishedHeld.await(5, TimeUnit.SECONDS))
            rule.runOnUiThread { stream.pages.closeByUser(pageId) }
            assertFalse("page already closed before onCoverChanged ran", stream.coverageSnapshot().covered)

            // Drain queued Return WHILE producer is STILL held before onCoverChanged -> coherent epoch MUST cancel CR!
            releaseReturn.countDown()
            assertTrue("queued Return finished writer", returnFinishedWriter.await(5, TimeUnit.SECONDS))
            releaseNotify.countDown()
            val postFrames = drainPresentStream(mac)
            assertEquals("zero CR after brief cover closed before onCoverChanged", "", drainPtyBytes(mac))
            assertTrue(
                "zero submit status.clear after brief cover: $postFrames",
                postFrames.none { it.contains("\"status.clear\"") && it.contains("\"submit\"") },
            )
        } finally {
            releaseNotify.countDown()
            releaseReturn.countDown()
            showScreen = false
            rule.waitForIdle()
            controller.close()
            stream.close()
            mac.close()
        }
    }

    @Test fun productionTerminalScreenPageToAskHandoffMaintainsCoherentCoverAndCancelsQueuedReturn() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ComposePrefs.setSends(ctx, true)
        val mac = FakeMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val connect = {
            HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
        }
        val controller = PaneController(connect, pane, agent = false, redrawDelayMs = 60_000, presenceEveryMs = 60_000)
        val stream = PresentStream(connect, session = "sess-1", pane = pane.identity)
        val drafts = ComposeDrafts()
        val writerCalls = AtomicInteger()
        val returnEnteredWriter = CountDownLatch(1)
        val releaseReturn = CountDownLatch(1)
        val returnFinishedWriter = CountDownLatch(1)
        val holdSecondWrite = AtomicBoolean(false)
        controller.beforeWriterDequeue = {
            if (holdSecondWrite.get() && writerCalls.incrementAndGet() == 2) {
                returnEnteredWriter.countDown()
                releaseReturn.await(5, TimeUnit.SECONDS)
            }
        }
        controller.onWriterTaskDone = {
            if (writerCalls.get() == 2) returnFinishedWriter.countDown()
        }
        var showScreen by mutableStateOf(true)
        try {
            rule.setContent {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    if (showScreen) {
                        TerminalScreen(
                            title = "agdroid-test",
                            controller = controller,
                            stream = stream,
                            drafts = drafts,
                            draftPane = pane.identity,
                            draftSession = "sess-1",
                        )
                    }
                }
            }
            awaitState(controller.state) { it == PaneController.Phase.Live }
            awaitState(stream.link) { it == PresentStream.Link.LIVE }
            awaitPresentFrame(mac) { it.contains("\"lead.report\"") && it.contains(pane.identity) }
            drainPresentStream(mac)

            rule.onNodeWithContentDescription(composeDesc()).performClick()
            rule.onNodeWithTag("compose-field").performTextInput("go")
            rule.waitForIdle()

            holdSecondWrite.set(true)
            rule.onNodeWithTag("compose-send").performClick()
            awaitPtyString(mac, "go")
            awaitState(drafts.drafts) { it[pane.identity] == null }
            drainPresentStream(mac)

            rule.mainClock.advanceTimeBy(400)
            rule.waitForIdle()
            assertTrue("delayed Return queued at writer dequeue", returnEnteredWriter.await(5, TimeUnit.SECONDS))

            // Open page, then hand off from page to Ask while closing page on Main: coherent snapshot never shows a false uncovered gap!
            mac.presentOut!!("""{"gen":7,"kind":"page.request","rev":${revCounter.incrementAndGet()},"page":{"page":"$pageId","offer":9,"token":"PT","identity":"handoff","javascript":false,"navigation":false,"browse":false,"persistent":false,"pane":"${pane.identity}","source":{"url":{"_0":"https://example.com/"}}}}""")
            runBlocking { withTimeout(5_000) { stream.pages.shown.first { it.isNotEmpty() } } }
            val epochWithPage = stream.coverageSnapshot().epoch
            mac.presentOut!!("""{"gen":7,"kind":"ask.request","rev":${revCounter.incrementAndGet()},"ask":{"id":"HANDOFF","owner":7,"title":"Confirm?","buttons":[{"id":"y","label":"Yes"}],"pane":"${pane.identity}"}}""")
            runBlocking { withTimeout(5_000) { stream.ask.first { it != null } } }
            rule.runOnUiThread { stream.pages.closeByUser(pageId) }
            val snapAfterHandoff = stream.coverageSnapshot()
            assertTrue("page-to-ask handoff remains coherently covered", snapAfterHandoff.covered)
            assertTrue("handoff advanced cover epoch", snapAfterHandoff.epoch > epochWithPage)

            releaseReturn.countDown()
            assertTrue("queued Return finished writer", returnFinishedWriter.await(5, TimeUnit.SECONDS))
            val postFrames = drainPresentStream(mac)
            assertEquals("zero CR during page-to-ask handoff", "", drainPtyBytes(mac))
            assertTrue(
                "zero submit status.clear during page-to-ask handoff: $postFrames",
                postFrames.none { it.contains("\"status.clear\"") && it.contains("\"submit\"") },
            )
        } finally {
            releaseReturn.countDown()
            showScreen = false
            rule.waitForIdle()
            controller.close()
            stream.close()
            mac.close()
        }
    }

    @Test fun productionTerminalScreenPartialPasteWriteFailureMarksUncertainSuppressesReturnAndNeverAutoRetries() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ComposePrefs.setSends(ctx, true)
        val mac = FakeMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val connect = {
            HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
        }
        val controller = PaneController(connect, pane, agent = false, redrawDelayMs = 60_000, presenceEveryMs = 60_000)
        val stream = PresentStream(connect, session = "sess-1", pane = pane.identity)
        val drafts = ComposeDrafts()
        val writeAttempts = AtomicInteger()
        val writerDone = CountDownLatch(1)
        // Simulate partial SSH stdin write followed by IOException mid-paste!
        controller.stdinOverride = { s ->
            object : java.io.OutputStream() {
                override fun write(b: Int) { throw java.io.IOException("broken pipe") }
                override fun write(b: ByteArray, off: Int, len: Int) {
                    writeAttempts.incrementAndGet()
                    val partial = minOf(2, len)
                    s.stdin.write(b, off, partial)
                    s.stdin.flush()
                    throw java.io.IOException("broken pipe mid-paste")
                }
            }
        }
        controller.onWriterTaskDone = { writerDone.countDown() }
        var showScreen by mutableStateOf(true)
        try {
            rule.setContent {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    if (showScreen) {
                        TerminalScreen(
                            title = "agdroid-test",
                            controller = controller,
                            stream = stream,
                            drafts = drafts,
                            draftPane = pane.identity,
                            draftSession = "sess-1",
                        )
                    }
                }
            }
            awaitState(controller.state) { it == PaneController.Phase.Live }
            awaitState(stream.link) { it == PresentStream.Link.LIVE }
            awaitPresentFrame(mac) { it.contains("\"lead.report\"") && it.contains(pane.identity) }
            drainPresentStream(mac)

            rule.onNodeWithContentDescription(composeDesc()).performClick()
            rule.onNodeWithTag("compose-field").performTextInput("partial-send")
            rule.waitForIdle()
            rule.onNodeWithTag("compose-send").performClick()

            assertTrue("failing write completed", writerDone.await(5, TimeUnit.SECONDS))
            awaitPtyString(mac, "pa")
            rule.mainClock.advanceTimeBy(500)
            rule.waitForIdle()
            val postFrames = drainPresentStream(mac)

            // Verify: draft kept with uncertain=true, warning shown, NO auto-retry, NO CR, NO status.clear!
            val kept = drafts.draft(pane.identity)!!
            assertEquals("partial-send", kept.text)
            assertTrue("draft marked uncertain after partial I/O failure", kept.uncertain)
            assertFalse("claim released without auto-retry", kept.claiming)
            assertEquals("no automatic retry after uncertain failure", 1, writeAttempts.get())
            rule.onNodeWithTag("compose-reason").assertTextEquals(ctx.getString(R.string.compose_uncertain))
            assertEquals("no CR or extra bytes sent after partial write failure", "", drainPtyBytes(mac))
            assertTrue(
                "no key/submit status.clear after partial write failure: $postFrames",
                postFrames.none { it.contains("\"status.clear\"") && (it.contains("\"key\"") || it.contains("\"submit\"")) },
            )
        } finally {
            showScreen = false
            rule.waitForIdle()
            controller.close()
            stream.close()
            mac.close()
        }
    }

    @Test fun productionTerminalScreenBusySendDuringReturnGapReleasesClaimAndAllowsSubmitOnceAfterSettled() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ComposePrefs.setSends(ctx, true)
        val mac = FakeMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val connect = {
            HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
        }
        val controller = PaneController(connect, pane, agent = false, redrawDelayMs = 60_000, presenceEveryMs = 60_000)
        val drafts = ComposeDrafts()
        var showScreen by mutableStateOf(true)
        try {
            rule.setContent {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    if (showScreen) {
                        TerminalScreen(
                            title = "agdroid-test",
                            controller = controller,
                            drafts = drafts,
                            draftPane = pane.identity,
                            draftSession = "sess-1",
                        )
                    }
                }
            }
            awaitState(controller.state) { it == PaneController.Phase.Live }

            // Submit A: Compose test clock keeps A's 300ms Return gap open until advanceTimeBy(400).
            rule.onNodeWithContentDescription(composeDesc()).performClick()
            rule.onNodeWithTag("compose-field").performTextInput("A")
            rule.waitForIdle()
            rule.onNodeWithTag("compose-send").performClick()
            awaitPtyString(mac, "A")
            awaitState(drafts.drafts) { it[pane.identity] == null }
            rule.waitForIdle()
            assertEquals("A's Return has not fired yet during 300ms gap", "", drainPtyBytes(mac))

            // Reopen Text during A's Return gap, type B, and tap Send -> busy Send MUST release B's claim cleanly!
            rule.onNodeWithContentDescription(composeDesc()).performClick()
            rule.waitForIdle()
            rule.onNodeWithTag("compose-field").performTextInput("B")
            rule.waitForIdle()
            assertEquals("B", drafts.text(pane.identity))
            rule.onNodeWithTag("compose-send").performClick()
            rule.waitForIdle()

            // B must NOT remain stranded as claimed, and zero B/CR bytes went to PTY!
            assertFalse("busy Send must release B's claim immediately", drafts.draft(pane.identity)!!.claiming)
            assertEquals("B", drafts.text(pane.identity))
            assertEquals("busy Send wrote nothing during A's Return gap", "", drainPtyBytes(mac))

            // Let A's delayed Return finish, then submit B once -> B delivers "B\r" and clears!
            rule.mainClock.advanceTimeBy(400)
            rule.waitForIdle()
            awaitPtyString(mac, "\r")

            rule.onNodeWithTag("compose-send").performClick()
            awaitPtyString(mac, "B")
            awaitState(drafts.drafts) { it[pane.identity] == null }
            rule.mainClock.advanceTimeBy(400)
            rule.waitForIdle()
            awaitPtyString(mac, "\r")
            assertEquals("no duplicate B bytes on PTY", "", drainPtyBytes(mac))
        } finally {
            showScreen = false
            rule.waitForIdle()
            controller.close()
            mac.close()
        }
    }

    @Test fun productionTerminalScreenCoverEnteringAfterDequeueCheckBeforeFirstByteBlocksCrAndSubmitClear() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ComposePrefs.setSends(ctx, true)
        val mac = FakeMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val connect = {
            HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
        }
        val controller = PaneController(connect, pane, agent = false, redrawDelayMs = 60_000, presenceEveryMs = 60_000)
        val stream = PresentStream(connect, session = "sess-1", pane = pane.identity)
        val drafts = ComposeDrafts()
        val stdinCalls = AtomicInteger()
        val returnAtStdin = CountDownLatch(1)
        val releaseReturnStdin = CountDownLatch(1)
        val returnTaskDone = CountDownLatch(1)
        // Hold Return inside stdinOverride — AFTER PaneController's initial dequeue check and BEFORE writing any byte!
        controller.stdinOverride = { s ->
            if (stdinCalls.incrementAndGet() == 2) {
                returnAtStdin.countDown()
                releaseReturnStdin.await(5, TimeUnit.SECONDS)
            }
            s.stdin
        }
        controller.onWriterTaskDone = {
            if (stdinCalls.get() == 2) returnTaskDone.countDown()
        }
        var showScreen by mutableStateOf(true)
        try {
            rule.setContent {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    if (showScreen) {
                        TerminalScreen(
                            title = "agdroid-test",
                            controller = controller,
                            stream = stream,
                            drafts = drafts,
                            draftPane = pane.identity,
                            draftSession = "sess-1",
                        )
                    }
                }
            }
            awaitState(controller.state) { it == PaneController.Phase.Live }
            awaitState(stream.link) { it == PresentStream.Link.LIVE }
            awaitPresentFrame(mac) { it.contains("\"lead.report\"") && it.contains(pane.identity) }
            drainPresentStream(mac)

            rule.onNodeWithContentDescription(composeDesc()).performClick()
            rule.onNodeWithTag("compose-field").performTextInput("go")
            rule.waitForIdle()
            rule.onNodeWithTag("compose-send").performClick()
            awaitPtyString(mac, "go")
            awaitState(drafts.drafts) { it[pane.identity] == null }
            drainPresentStream(mac)

            // Advance past GAP_MS so Return passes initial dequeue check and parks inside stdinOverride!
            rule.mainClock.advanceTimeBy(400)
            rule.waitForIdle()
            assertTrue("Return paused after initial dequeue check before first byte", returnAtStdin.await(5, TimeUnit.SECONDS))

            // Enter AND exit an Ask while Return is parked inside synchronized(s) before first byte!
            mac.presentOut!!("""{"gen":7,"kind":"ask.request","rev":${revCounter.incrementAndGet()},"ask":{"id":"RACE","owner":7,"title":"Race?","buttons":[{"id":"y","label":"Yes"}],"pane":"${pane.identity}"}}""")
            runBlocking { withTimeout(5_000) { stream.ask.first { it != null } } }
            mac.presentOut!!("""{"gen":7,"kind":"ask.dismiss","rev":${revCounter.incrementAndGet()},"ask":{"id":"RACE","owner":7}}""")
            runBlocking { withTimeout(5_000) { stream.ask.first { it == null } } }

            // Release Return -> final revalidation immediately before out.write MUST discard it!
            releaseReturnStdin.countDown()
            assertTrue("Return task finished", returnTaskDone.await(5, TimeUnit.SECONDS))
            val postFrames = drainPresentStream(mac)
            assertEquals("zero CR written after late cover enter/exit", "", drainPtyBytes(mac))
            assertTrue(
                "zero submit status.clear after late cover enter/exit: $postFrames",
                postFrames.none { it.contains("\"status.clear\"") && it.contains("\"submit\"") },
            )
        } finally {
            releaseReturnStdin.countDown()
            showScreen = false
            rule.waitForIdle()
            controller.close()
            stream.close()
            mac.close()
        }
    }

    private fun <T : android.view.View> findViewOfType(root: android.view.View, cls: Class<T>): T? {
        if (cls.isInstance(root)) return cls.cast(root)
        if (root is android.view.ViewGroup) {
            for (i in 0 until root.childCount) {
                findViewOfType(root.getChildAt(i), cls)?.let { return it }
            }
        }
        return null
    }

    @Test fun productionTerminalScreenRealHideTransfersFocusAndRestoresNativeTerminalInputAndBodyTap() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ComposePrefs.setSends(ctx, false)
        val mac = FakeMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val connect = {
            HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
        }
        val controller = PaneController(connect, pane, agent = false, redrawDelayMs = 60_000, presenceEveryMs = 60_000)
        val stream = PresentStream(connect, session = "sess-1", pane = pane.identity)
        val drafts = ComposeDrafts()
        var showScreen by mutableStateOf(true)
        try {
            rule.setContent {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    if (showScreen) {
                        TerminalScreen(
                            title = "agdroid-test",
                            controller = controller,
                            stream = stream,
                            drafts = drafts,
                            draftPane = pane.identity,
                            draftSession = "sess-1",
                        )
                    }
                }
            }
            awaitState(controller.state) { it == PaneController.Phase.Live }
            awaitState(stream.link) { it == PresentStream.Link.LIVE }
            awaitPresentFrame(mac) { it.contains("\"lead.report\"") && it.contains(pane.identity) }
            drainPresentStream(mac)

            // Open a real URL page over the terminal and focus its native WebView.
            mac.presentOut!!("""{"gen":7,"kind":"page.request","rev":${revCounter.incrementAndGet()},"page":{"page":"$pageId","offer":9,"token":"PT","identity":"editable","javascript":false,"navigation":false,"browse":false,"persistent":false,"pane":"${pane.identity}","source":{"url":{"_0":"https://example.com/"}}}}""")
            awaitState(stream.pages.shown) { it.isNotEmpty() }
            rule.waitForIdle()

            val webView = findViewOfType(rule.activity.window.decorView, android.webkit.WebView::class.java)!!
            val terminalView = findViewOfType(rule.activity.window.decorView, com.termux.view.TerminalView::class.java)!!
            assertEquals("visible WebView is VISIBLE", android.view.View.VISIBLE, webView.visibility)
            assertTrue("visible WebView is focusable", webView.isFocusable && webView.isFocusableInTouchMode && webView.isClickable)
            assertFalse("TerminalView cleared focus while covered by visible page", terminalView.hasFocus())

            // Covered Text cap MUST NOT open the Compose editor while the page is visible!
            rule.onNodeWithContentDescription(composeDesc()).performClick()
            rule.waitForIdle()
            rule.onNodeWithTag("compose-field").assertDoesNotExist()

            // Use the real Hide ("Показать терминал") button in PageBar!
            rule.onNodeWithContentDescription(ctx.getString(R.string.page_hide)).performClick()
            awaitState(stream.coverage) { !it.covered }
            rule.waitForIdle()

            // Hidden page stays mounted, loses focus & hit testing (View.GONE), PageBar is unmounted, and TerminalView regains focus!
            assertEquals("hidden page remains mounted", 1, stream.pages.shown.value.size)
            assertEquals("hidden WebView is GONE (no hit testing)", android.view.View.GONE, webView.visibility)
            assertFalse("hidden WebView is not focusable/clickable", webView.isFocusable || webView.isFocusableInTouchMode || webView.isClickable)
            assertFalse("hidden WebView has no focus", webView.hasFocus())
            rule.onNodeWithTag("page-bar").assertDoesNotExist()
            rule.onNodeWithTag("page-show").assertExists()
            assertTrue("TerminalView regained focus after Hide", terminalView.hasFocus())

            // Tapping the terminal body hits TerminalView (NOT the hidden page), and native TerminalView key input delivers real PTY bytes!
            rule.onNodeWithTag("terminal").performClick()
            rule.waitForIdle()
            assertTrue("TerminalView stays focused after body tap", terminalView.hasFocus())
            rule.runOnUiThread {
                val ic = terminalView.onCreateInputConnection(android.view.inputmethod.EditorInfo())
                ic.commitText("k", 1)
            }
            awaitPtyString(mac, "k")

            // Re-showing the page restores WebView visibility/focusability, clears terminal focus, and blocks Text cap again!
            rule.onNodeWithTag("page-show").performClick()
            awaitState(stream.coverage) { it.covered }
            rule.waitForIdle()
            assertEquals("re-shown WebView is VISIBLE", android.view.View.VISIBLE, webView.visibility)
            assertTrue("re-shown WebView is focusable", webView.isFocusable && webView.isFocusableInTouchMode && webView.isClickable)
            assertFalse("TerminalView cleared focus again on Show", terminalView.hasFocus())
            rule.onNodeWithContentDescription(composeDesc()).performClick()
            rule.waitForIdle()
            rule.onNodeWithTag("compose-field").assertDoesNotExist()
        } finally {
            showScreen = false
            rule.waitForIdle()
            controller.close()
            stream.close()
            mac.close()
        }
    }

    @Test fun productionTerminalScreenDiscardedRetryAfterPartialWritePreservesUncertaintyAcrossRecreation() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ComposePrefs.setSends(ctx, true)
        val mac = FakeMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val connect = {
            HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
        }
        val controller1 = PaneController(connect, pane, agent = false, redrawDelayMs = 60_000, presenceEveryMs = 60_000)
        val controller2 = PaneController(connect, pane, agent = false, redrawDelayMs = 60_000, presenceEveryMs = 60_000)
        val stream = PresentStream(connect, session = "sess-1", pane = pane.identity)
        val drafts = ComposeDrafts()
        val failNext = AtomicBoolean(true)
        val writerDone1 = CountDownLatch(1)
        val writeAttempts = AtomicInteger()
        controller1.stdinOverride = { s ->
            object : java.io.OutputStream() {
                override fun write(b: Int) { throw java.io.IOException("broken") }
                override fun write(b: ByteArray, off: Int, len: Int) {
                    writeAttempts.incrementAndGet()
                    if (failNext.compareAndSet(true, false)) {
                        s.stdin.write(b, off, minOf(2, len))
                        s.stdin.flush()
                        throw java.io.IOException("broken pipe")
                    }
                    s.stdin.write(b, off, len)
                    s.stdin.flush()
                }
            }
        }
        controller1.onWriterTaskDone = { writerDone1.countDown() }
        var screen by mutableIntStateOf(1)
        var showScreen by mutableStateOf(true)
        try {
            rule.setContent {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    if (showScreen) {
                        key(screen) {
                            TerminalScreen(
                                title = "agdroid-test",
                                controller = if (screen == 1) controller1 else controller2,
                                stream = if (screen == 1) stream else null,
                                drafts = drafts,
                                draftPane = pane.identity,
                                draftSession = "sess-1",
                            )
                        }
                    }
                }
            }
            awaitState(controller1.state) { it == PaneController.Phase.Live }
            awaitState(stream.link) { it == PresentStream.Link.LIVE }
            awaitPresentFrame(mac) { it.contains("\"lead.report\"") && it.contains(pane.identity) }

            // 1) Partial write A fails -> marks draft uncertain.
            rule.onNodeWithContentDescription(composeDesc()).performClick()
            rule.onNodeWithTag("compose-field").performTextInput("partial-keep")
            rule.waitForIdle()
            rule.onNodeWithTag("compose-send").performClick()
            assertTrue(writerDone1.await(5, TimeUnit.SECONDS))
            awaitPtyString(mac, "pa")
            rule.waitForIdle()
            assertTrue(drafts.draft(pane.identity)!!.uncertain)

            // 2) Cover terminal (ask arrives) so retry B is discarded with ZERO bytes!
            mac.presentOut!!("""{"gen":7,"kind":"ask.request","rev":${revCounter.incrementAndGet()},"ask":{"id":"BLK","owner":7,"title":"Wait","buttons":[{"id":"y","label":"Yes"}],"pane":"${pane.identity}"}}""")
            awaitState(stream.coverage) { it.covered }
            val rev = drafts.draft(pane.identity)!!.revision
            val claimB = drafts.claim(pane.identity, rev)!!
            assertFalse(controller1.pasteTracked("partial-keep", bracketedPaste = false) { o ->
                assertEquals(PaneController.WriteOutcome.Discarded, o)
                drafts.settleClaim(pane.identity, rev, claimB, ComposeDrafts.ClaimOutcome.DISCARDED)
            })
            assertEquals("zero extra writes on discarded B", 1, writeAttempts.get())

            // 3) Recreate editor -> uncertainty warning MUST STILL remain!
            screen = 2
            awaitState(controller2.state) { it == PaneController.Phase.Live }
            rule.onNodeWithContentDescription(composeDesc()).performClick()
            rule.waitForIdle()
            assertTrue("uncertainty survives discarded retry and recreation", drafts.draft(pane.identity)!!.uncertain)
            rule.onNodeWithTag("compose-reason").assertTextEquals(ctx.getString(R.string.compose_uncertain))
        } finally {
            showScreen = false
            rule.waitForIdle()
            controller1.close()
            controller2.close()
            stream.close()
            mac.close()
        }
    }

    @Test fun productionTerminalScreenDelayedCoverCallbackNeverInvalidatesFreshSendAdmittedAfterCoverClosed() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ComposePrefs.setSends(ctx, true)
        val mac = FakeMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val connect = {
            HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
        }
        val controller = PaneController(connect, pane, agent = false, redrawDelayMs = 60_000, presenceEveryMs = 60_000)
        val stream = PresentStream(connect, session = "sess-1", pane = pane.identity)
        val drafts = ComposeDrafts()
        val writerCalls = AtomicInteger()
        val oldReturnHeld = CountDownLatch(1)
        val releaseOldReturn = CountDownLatch(1)
        val holdSecondWrite = AtomicBoolean(false)
        val holdCoverCallback = AtomicBoolean(false)
        val coverCallbackHeld = CountDownLatch(1)
        val releaseCoverCallback = CountDownLatch(1)
        val freshPasteQueued = CountDownLatch(1)
        controller.beforeWriterDequeue = {
            val n = writerCalls.incrementAndGet()
            if (holdSecondWrite.get() && n == 2) {
                oldReturnHeld.countDown()
                releaseOldReturn.await(5, TimeUnit.SECONDS)
            } else if (n == 3) {
                freshPasteQueued.countDown()
            }
        }
        controller.beforeCoverInvalidateLock = {
            if (holdCoverCallback.compareAndSet(true, false)) {
                coverCallbackHeld.countDown()
                releaseCoverCallback.await(5, TimeUnit.SECONDS)
            }
        }
        var showScreen by mutableStateOf(true)
        try {
            rule.setContent {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    if (showScreen) {
                        TerminalScreen(
                            title = "agdroid-test",
                            controller = controller,
                            stream = stream,
                            drafts = drafts,
                            draftPane = pane.identity,
                            draftSession = "sess-1",
                        )
                    }
                }
            }
            awaitState(controller.state) { it == PaneController.Phase.Live }
            awaitState(stream.link) { it == PresentStream.Link.LIVE }
            awaitPresentFrame(mac) { it.contains("\"lead.report\"") && it.contains(pane.identity) }
            drainPresentStream(mac)

            // 1) Send old paste "old", let it flush, park its Return at writer dequeue.
            rule.onNodeWithContentDescription(composeDesc()).performClick()
            rule.onNodeWithTag("compose-field").performTextInput("old")
            rule.waitForIdle()
            holdSecondWrite.set(true)
            rule.onNodeWithTag("compose-send").performClick()
            awaitPtyString(mac, "old")
            awaitState(drafts.drafts) { it[pane.identity] == null }
            rule.mainClock.advanceTimeBy(400)
            rule.waitForIdle()
            assertTrue("old Return parked", oldReturnHeld.await(5, TimeUnit.SECONDS))

            // 2) Open page and HOLD cover callback, then close page from Main so terminal is uncovered again!
            holdCoverCallback.set(true)
            mac.presentOut!!("""{"gen":7,"kind":"page.request","rev":${revCounter.incrementAndGet()},"page":{"page":"$pageId","offer":9,"token":"PT","identity":"brief","javascript":false,"navigation":false,"browse":false,"persistent":false,"pane":"${pane.identity}","source":{"url":{"_0":"https://example.com/"}}}}""")
            assertTrue("cover callback held", coverCallbackHeld.await(5, TimeUnit.SECONDS))
            rule.runOnUiThread { stream.pages.closeByUser(pageId) }
            awaitState(stream.coverage) { !it.covered }
            rule.waitForIdle()

            // 3) Admit a FRESH Send ("fresh") AFTER cover closed while delayed cover callback is STILL held!
            rule.onNodeWithContentDescription(composeDesc()).performClick()
            rule.onNodeWithTag("compose-field").performTextInput("fresh")
            rule.waitForIdle()
            rule.onNodeWithTag("compose-send").performClick()
            rule.waitForIdle()

            // 4) Release delayed cover callback BEFORE releasing old Return -> old Return MUST stay cancelled, while fresh Send completes with "fresh\r"!
            releaseCoverCallback.countDown()
            releaseOldReturn.countDown()
            assertTrue("fresh paste reached writer", freshPasteQueued.await(5, TimeUnit.SECONDS))
            awaitPtyString(mac, "fresh")
            awaitState(drafts.drafts) { it[pane.identity] == null }
            rule.mainClock.advanceTimeBy(400)
            rule.waitForIdle()
            awaitPtyString(mac, "\r")
            assertEquals("only fresh\\r arrived (old Return stayed cancelled)", "", drainPtyBytes(mac))
        } finally {
            releaseCoverCallback.countDown()
            releaseOldReturn.countDown()
            showScreen = false
            rule.waitForIdle()
            controller.close()
            stream.close()
            mac.close()
        }
    }

    @Test fun productionTerminalScreenCoverEnteringWhileWriterWaitsForControllerLockBlocksCrAndSubmitClear() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ComposePrefs.setSends(ctx, true)
        val mac = FakeMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val connect = {
            HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
        }
        val controller = PaneController(connect, pane, agent = false, redrawDelayMs = 60_000, presenceEveryMs = 60_000)
        val stream = PresentStream(connect, session = "sess-1", pane = pane.identity)
        val drafts = ComposeDrafts()
        val finalChecks = AtomicInteger()
        val writerAtFinalLock = CountDownLatch(1)
        val releaseLockHolder = CountDownLatch(1)
        val lockHolderAcquired = CountDownLatch(1)
        val returnDone = CountDownLatch(1)
        val lockHolderThread = kotlin.concurrent.thread(start = false, name = "hold-controller-lock", isDaemon = true) {
            controller.withLockForTest {
                lockHolderAcquired.countDown()
                releaseLockHolder.await(5, TimeUnit.SECONDS)
            }
        }
        controller.beforeWriteFinalLock = {
            if (finalChecks.incrementAndGet() == 2) {
                // Start holding controller.lock RIGHT BEFORE isValidNow() acquires it!
                lockHolderThread.start()
                lockHolderAcquired.await(3, TimeUnit.SECONDS)
                writerAtFinalLock.countDown()
            }
        }
        controller.onWriterTaskDone = {
            if (finalChecks.get() >= 2) returnDone.countDown()
        }
        var showScreen by mutableStateOf(true)
        try {
            rule.setContent {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    if (showScreen) {
                        TerminalScreen(
                            title = "agdroid-test",
                            controller = controller,
                            stream = stream,
                            drafts = drafts,
                            draftPane = pane.identity,
                            draftSession = "sess-1",
                        )
                    }
                }
            }
            awaitState(controller.state) { it == PaneController.Phase.Live }
            awaitState(stream.link) { it == PresentStream.Link.LIVE }
            awaitPresentFrame(mac) { it.contains("\"lead.report\"") && it.contains(pane.identity) }
            drainPresentStream(mac)

            rule.onNodeWithContentDescription(composeDesc()).performClick()
            rule.onNodeWithTag("compose-field").performTextInput("go")
            rule.waitForIdle()
            rule.onNodeWithTag("compose-send").performClick()
            awaitPtyString(mac, "go")
            awaitState(drafts.drafts) { it[pane.identity] == null }
            drainPresentStream(mac)

            // Trigger delayed Return -> parks waiting to acquire controller.lock inside final isValidNow()!
            rule.mainClock.advanceTimeBy(400)
            rule.waitForIdle()
            assertTrue("writer parked before controller.lock acquisition", writerAtFinalLock.await(5, TimeUnit.SECONDS))

            // Publish cover while controller.lock is held (callback is blocked on controller.lock too!).
            val beforeEpoch = stream.coverEpoch
            mac.presentOut!!("""{"gen":7,"kind":"ask.request","rev":${revCounter.incrementAndGet()},"ask":{"id":"LOCK","owner":7,"title":"Lock?","buttons":[{"id":"y","label":"Yes"}],"pane":"${pane.identity}"}}""")
            awaitState(stream.coverage) { it.covered && it.epoch > beforeEpoch }

            // Release controller.lock -> writer acquires lock and samples live coverage INSIDE lock -> MUST discard CR!
            releaseLockHolder.countDown()
            assertTrue("Return writer task completed", returnDone.await(5, TimeUnit.SECONDS))
            val postFrames = drainPresentStream(mac)
            assertEquals("zero CR written after cover entered during lock wait", "", drainPtyBytes(mac))
            assertTrue(
                "zero submit status.clear after cover entered during lock wait: $postFrames",
                postFrames.none { it.contains("\"status.clear\"") && it.contains("\"submit\"") },
            )
        } finally {
            releaseLockHolder.countDown()
            showScreen = false
            rule.waitForIdle()
            controller.close()
            stream.close()
            mac.close()
        }
    }

    @Test fun productionTerminalScreenHeldArrowStopsRepeatingWhenCoveredAndDoesNotResumeOnUncover() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val mac = FakeMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val connect = {
            HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
        }
        val controller = PaneController(connect, pane, agent = false, redrawDelayMs = 60_000, presenceEveryMs = 60_000)
        val stream = PresentStream(connect, session = "sess-1", pane = pane.identity)
        var showScreen by mutableStateOf(true)
        try {
            rule.setContent {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    if (showScreen) {
                        TerminalScreen(
                            title = "agdroid-test",
                            controller = controller,
                            stream = stream,
                        )
                    }
                }
            }
            awaitState(controller.state) { it == PaneController.Phase.Live }
            awaitState(stream.link) { it == PresentStream.Link.LIVE }
            awaitPresentFrame(mac) { it.contains("\"lead.report\"") && it.contains(pane.identity) }

            val upDesc = ctx.getString(R.string.key_up)
            // Press and HOLD the Up arrow key DOWN (NEVER releasing!) -> initial Up escape sequence arrives.
            rule.onNodeWithContentDescription(upDesc).performTouchInput { down(center) }
            rule.waitForIdle()
            awaitPtyString(mac, "\u001b[A")

            // Freeze Compose so a brief Ask open+close happens BEFORE Compose applies a covered frame (pointerInput stays alive!).
            rule.mainClock.autoAdvance = false
            val epochBefore = stream.coverEpoch
            mac.presentOut!!("""{"gen":7,"kind":"ask.request","rev":${revCounter.incrementAndGet()},"ask":{"id":"ARROW","owner":7,"title":"Cover","buttons":[{"id":"y","label":"Yes"}],"pane":"${pane.identity}"}}""")
            runBlocking { withTimeout(5_000) { stream.coverage.first { it.covered && it.epoch > epochBefore } } }
            mac.presentOut!!("""{"gen":7,"kind":"ask.dismiss","rev":${revCounter.incrementAndGet()},"ask":{"id":"ARROW","owner":7}}""")
            runBlocking { withTimeout(5_000) { stream.coverage.first { !it.covered && it.epoch > epochBefore } } }

            // Unfreeze Compose and advance past 400ms initial + multiple 70ms repeat ticks while arrow is STILL held DOWN!
            rule.mainClock.autoAdvance = true
            rule.waitForIdle()
            drainPtyBytes(mac)
            rule.mainClock.advanceTimeBy(800)
            rule.waitForIdle()
            assertEquals("held arrow repeat bound to starting coverEpoch must NOT resume after brief cover", "", drainPtyBytes(mac))

            // Clean up held pointer.
            rule.onNodeWithContentDescription(upDesc).performTouchInput { up() }
        } finally {
            rule.mainClock.autoAdvance = true
            showScreen = false
            rule.waitForIdle()
            controller.close()
            stream.close()
            mac.close()
        }
    }

    @Test fun productionTerminalScreenHiddenPagesDismissPopupsIgnoreHiddenSearchFocusAndHideIme() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val mac = FakeMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val diffText = """
            diff --git a/one.kt b/one.kt
            --- a/one.kt
            +++ b/one.kt
            @@ -1 +1 @@
            -old
            +new
            diff --git a/two.kt b/two.kt
            --- a/two.kt
            +++ b/two.kt
            @@ -1 +1 @@
            -foo
            +bar
        """.trimIndent()
        mac.pageTokens += "PT1"
        mac.pageFiles["/tmp/change.diff"] = "text/plain" to diffText.toByteArray(Charsets.UTF_8)
        val connect = {
            HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
        }
        val controller = PaneController(connect, pane, agent = false, redrawDelayMs = 60_000, presenceEveryMs = 60_000)
        val stream = PresentStream(connect, session = "sess-1", pane = pane.identity)
        val prevEvalJs = TextController.evalJs
        TextController.evalJs = { _, _, cb -> cb("[1,1]") }
        var showScreen by mutableStateOf(true)
        try {
            rule.setContent {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    if (showScreen) {
                        TerminalScreen(
                            title = "agdroid-test",
                            controller = controller,
                            stream = stream,
                        )
                    }
                }
            }
            awaitState(controller.state) { it == PaneController.Phase.Live }
            awaitState(stream.link) { it == PresentStream.Link.LIVE }
            awaitPresentFrame(mac) { it.contains("\"lead.report\"") && it.contains(pane.identity) }

            val textPageId = "7BC1F12D-6865-4A48-9E7D-51A055FFBBC2"
            // 1) Open a multi-file diff text page and open its DropdownMenu!
            mac.presentOut!!("""{"gen":7,"kind":"page.request","rev":${revCounter.incrementAndGet()},"page":{"page":"$textPageId","offer":9,"token":"PT1","identity":"diff","javascript":false,"navigation":false,"browse":false,"persistent":false,"pane":"${pane.identity}","source":{"text":{"path":"/tmp/change.diff"}}}}""")
            awaitState(stream.pages.shown) { it.isNotEmpty() }
            rule.waitForIdle()
            // Robolectric's ShadowWebView does not auto-fire onPageFinished; notify the real WebViewClient once so TextController.ready completes.
            val textWebView = findViewOfType(rule.activity.window.decorView, android.webkit.WebView::class.java)!!
            rule.runOnUiThread {
                org.robolectric.Shadows.shadowOf(textWebView).webViewClient
                    .onPageFinished(textWebView, "https://text.agterm-page.invalid/")
            }
            rule.waitUntil(timeoutMillis = 5_000) {
                rule.onAllNodesWithTag("text-files").fetchSemanticsNodes().isNotEmpty()
            }
            rule.onNodeWithTag("text-files").performClick()
            rule.waitForIdle()
            rule.onNodeWithText("2. two.kt").assertExists()

            // Protocol hide MUST dismiss the diff DropdownMenu, unmount TextTools, hide the text WebView, and restore terminal focus!
            mac.presentOut!!("""{"gen":7,"kind":"page.command","rev":${revCounter.incrementAndGet()},"page":{"page":"$textPageId","seq":1,"action":"hide"}}""")
            awaitState(stream.coverage) { !it.covered }
            rule.waitForIdle()
            rule.onNodeWithText("2. two.kt").assertDoesNotExist()
            rule.onNodeWithTag("text-files").assertDoesNotExist()
            val terminalView = findViewOfType(rule.activity.window.decorView, com.termux.view.TerminalView::class.java)!!
            assertTrue("TerminalView holds focus after protocol hide of diff page", terminalView.hasFocus())

            // 2) Mac sends page.command search WHILE text page is hidden -> must NOT mount text-query or steal TerminalView focus!
            mac.presentOut!!("""{"gen":7,"kind":"page.command","rev":${revCounter.incrementAndGet()},"page":{"page":"$textPageId","seq":2,"action":"search","query":"foo"}}""")
            awaitPresentFrame(mac) { it.contains("\"page.result\"") && it.contains("\"seq\":2") }
            rule.waitForIdle()
            rule.onNodeWithTag("text-query").assertDoesNotExist()
            assertTrue("TerminalView keeps focus when hidden page receives search command", terminalView.hasFocus())

            // 3) Close the diff page, open an ordinary URL WebView page, mark IME visible, trigger external-browser dialog, then protocol hide!
            rule.runOnUiThread { stream.pages.closeByUser(textPageId) }
            awaitState(stream.pages.shown) { it.isEmpty() }
            rule.waitForIdle()
            val imm = ctx.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
            val shadowImm = org.robolectric.Shadows.shadowOf(imm)
            mac.presentOut!!("""{"gen":7,"kind":"page.request","rev":${revCounter.incrementAndGet()},"page":{"page":"$pageId","offer":10,"token":"PT2","identity":"web","javascript":false,"navigation":false,"browse":false,"persistent":false,"pane":"${pane.identity}","source":{"url":{"_0":"https://example.com/"}}}}""")
            awaitState(stream.coverage) { it.covered }
            rule.waitForIdle()
            val webViews = mutableListOf<android.webkit.WebView>()
            fun collectWebViews(v: android.view.View) {
                if (v is android.webkit.WebView) webViews += v
                if (v is android.view.ViewGroup) for (i in 0 until v.childCount) collectWebViews(v.getChildAt(i))
            }
            collectWebViews(rule.activity.window.decorView)
            val pageWebView = webViews.last()
            rule.runOnUiThread { imm.showSoftInput(pageWebView, 0) }
            assertTrue("IME marked visible before Hide", shadowImm.isSoftInputVisible)
            // Trigger external-browser AlertDialog via WebViewClient.shouldOverrideUrlLoading for an outside URL.
            rule.runOnUiThread {
                val client = org.robolectric.Shadows.shadowOf(pageWebView).webViewClient
                val req = object : android.webkit.WebResourceRequest {
                    override fun getUrl() = android.net.Uri.parse("https://other.example.org/out")
                    override fun isForMainFrame() = true
                    override fun isRedirect() = false
                    override fun hasGesture() = true
                    override fun getMethod() = "GET"
                    override fun getRequestHeaders() = emptyMap<String, String>()
                }
                client.shouldOverrideUrlLoading(pageWebView, req)
            }
            rule.waitForIdle()
            rule.onNodeWithText("https://other.example.org/out").assertExists()

            // Protocol hide MUST close the external-browser dialog, hide IME BEFORE setting GONE, and restore terminal focus!
            mac.presentOut!!("""{"gen":7,"kind":"page.command","rev":${revCounter.incrementAndGet()},"page":{"page":"$pageId","seq":3,"action":"hide"}}""")
            awaitState(stream.coverage) { !it.covered }
            rule.waitForIdle()
            rule.onNodeWithText("https://other.example.org/out").assertDoesNotExist()
            assertFalse("IME hidden when visible WebView transitions to hidden", shadowImm.isSoftInputVisible)
            assertEquals("WebView set to GONE", android.view.View.GONE, pageWebView.visibility)
            assertTrue("TerminalView regained focus", terminalView.hasFocus())
        } finally {
            TextController.evalJs = prevEvalJs
            showScreen = false
            rule.waitForIdle()
            controller.close()
            stream.close()
            mac.close()
        }
    }

    @Test fun productionTerminalScreenFrozenComposeFreshSendAcrossCoverCloseDeliversExactlyOneCr() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ComposePrefs.setSends(ctx, true)
        val mac = FakeMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val connect = {
            HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
        }
        val controller = PaneController(connect, pane, agent = false, redrawDelayMs = 60_000, presenceEveryMs = 60_000)
        val stream = PresentStream(connect, session = "sess-1", pane = pane.identity)
        val drafts = ComposeDrafts()
        var showScreen by mutableStateOf(true)
        try {
            rule.setContent {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    if (showScreen) {
                        TerminalScreen(
                            title = "agdroid-test",
                            controller = controller,
                            stream = stream,
                            drafts = drafts,
                            draftPane = pane.identity,
                            draftSession = "sess-1",
                        )
                    }
                }
            }
            awaitState(controller.state) { it == PaneController.Phase.Live }
            awaitState(stream.link) { it == PresentStream.Link.LIVE }
            awaitPresentFrame(mac) { it.contains("\"lead.report\"") && it.contains(pane.identity) }

            // Open Compose and type draft while cover epoch is 0.
            rule.onNodeWithContentDescription(composeDesc()).performClick()
            rule.onNodeWithTag("compose-field").performTextInput("fresh-frozen")
            rule.waitForIdle()

            // Freeze Compose clock so LaunchedEffect(phase, cov) does NOT recompose yet!
            rule.mainClock.autoAdvance = false
            val epochBefore = stream.coverEpoch
            mac.presentOut!!("""{"gen":7,"kind":"ask.request","rev":${revCounter.incrementAndGet()},"ask":{"id":"FRZ","owner":7,"title":"Brief","buttons":[{"id":"y","label":"Yes"}],"pane":"${pane.identity}"}}""")
            runBlocking { withTimeout(5_000) { stream.coverage.first { it.covered && it.epoch > epochBefore } } }
            mac.presentOut!!("""{"gen":7,"kind":"ask.dismiss","rev":${revCounter.incrementAndGet()},"ask":{"id":"FRZ","owner":7}}""")
            runBlocking { withTimeout(5_000) { stream.coverage.first { !it.covered && it.epoch > epochBefore } } }

            // Admit fresh Send in the new uncovered epoch while Compose STILL has the old frame!
            rule.onNodeWithTag("compose-send").performClick()
            awaitPtyString(mac, "fresh-frozen")
            awaitState(drafts.drafts) { it[pane.identity] == null }

            // Now unfreeze Compose so LaunchedEffect(phase, cov) observes the new epoch -> must NOT drop our valid Send!
            rule.mainClock.autoAdvance = true
            rule.waitForIdle()
            rule.mainClock.advanceTimeBy(400)
            rule.waitForIdle()
            awaitPtyString(mac, "\r")
            assertEquals("exactly one CR delivered for fresh Send admitted across frozen cover/uncover", "", drainPtyBytes(mac))
        } finally {
            rule.mainClock.autoAdvance = true
            showScreen = false
            rule.waitForIdle()
            controller.close()
            stream.close()
            mac.close()
        }
    }
}
