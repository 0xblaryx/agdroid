package dev.agdroid.device

import android.os.Handler
import android.os.Looper
import android.graphics.Typeface
import android.util.TypedValue
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.webkit.WebView
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import com.termux.terminal.RemotePty
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import dev.agdroid.R
import dev.agdroid.core.ActionReply
import dev.agdroid.core.HasUiText
import dev.agdroid.ssh.HostConnection
import dev.agdroid.ssh.PaneController
import dev.agdroid.ui.CustomCommandsMenu
import dev.agdroid.ui.TerminalChrome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * On-device instrumentation check for bounded one-shot actions alongside a live sibling [TerminalView] PTY:
 * exercises the production [CustomCommandsMenu] / [TerminalChrome] / [OutcomeDialog] and Termux
 * [TerminalView]/[TerminalSession] backed by production [HostConnection.runBounded] over a deterministic
 * in-process piped [HostConnection.RunChannel] (real SSH shared-connection isolation is verified by JVM
 * `HostConnectionBoundsTest`).
 */
@RunWith(AndroidJUnit4::class)
class BoundedCommandDeviceTest {
    @get:Rule val rule = createComposeRule()

    private val targetContext get() = InstrumentationRegistry.getInstrumentation().targetContext

    /** Deterministic sibling PTY backing a real [TerminalSession] + [TerminalView] on screen. */
    private class SiblingPty : RemotePty {
        val started = CountDownLatch(1)
        val received = CopyOnWriteArrayList<Byte>()
        @Volatile private var sink: RemotePty.Sink? = null

        override fun start(columns: Int, rows: Int, sink: RemotePty.Sink) {
            this.sink = sink
            started.countDown()
        }

        override fun write(data: ByteArray, offset: Int, count: Int) {
            for (i in offset until offset + count) received += data[i]
        }

        override fun resize(columns: Int, rows: Int) {}
        override fun close() {}

        fun emit(text: String) {
            val bytes = text.toByteArray(Charsets.UTF_8)
            sink?.onBytes(bytes, bytes.size)
        }

        fun typedString(): String = String(received.toByteArray(), Charsets.UTF_8)
    }

    /** Controllable in-process piped [HostConnection.RunChannel] exercised through production [HostConnection.runBounded]. */
    private class ScriptedChannel(
        private val onExec: (command: String, stdout: OutputStream, stderr: OutputStream, setExit: (Int) -> Unit, closed: AtomicBoolean) -> Unit,
        private val onClosed: () -> Unit,
    ) : HostConnection.RunChannel {
        private val outPipeOut = PipedOutputStream()
        private val outPipeIn = PipedInputStream(outPipeOut, 64 * 1024)
        private val errPipeOut = PipedOutputStream()
        private val errPipeIn = PipedInputStream(errPipeOut, 64 * 1024)
        private val inPipeOut = PipedOutputStream()
        private val inPipeIn = PipedInputStream(inPipeOut, 64 * 1024)
        private val closed = AtomicBoolean(false)
        private val exitLatch = CountDownLatch(1)
        @Volatile private var status: Int? = null

        override fun exec(command: String) {
            thread(name = "device-scripted-cmd", isDaemon = true) {
                try {
                    onExec(command, outPipeOut, errPipeOut, { code ->
                        status = code
                        exitLatch.countDown()
                    }, closed)
                } catch (_: Throwable) {
                } finally {
                    runCatching { outPipeOut.close() }
                    runCatching { errPipeOut.close() }
                }
            }
        }

        override val stdin: OutputStream get() = inPipeOut
        override val stdout: InputStream get() = outPipeIn
        override val stderr: InputStream get() = errPipeIn

        override fun waitForExit(timeoutMs: Long): Boolean {
            if (status != null || closed.get()) return false
            val done = exitLatch.await(timeoutMs.coerceAtLeast(1), TimeUnit.MILLISECONDS)
            return !done && !closed.get() && status == null
        }

        override val exitStatus: Int? get() = status

        override fun close() {
            if (closed.compareAndSet(false, true)) {
                onClosed()
                exitLatch.countDown()
                runCatching { outPipeOut.close() }
                runCatching { outPipeIn.close() }
                runCatching { errPipeOut.close() }
                runCatching { errPipeIn.close() }
                runCatching { inPipeOut.close() }
                runCatching { inPipeIn.close() }
            }
        }
    }

    private fun waitUntil(timeoutMs: Long = 5_000, what: String, cond: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < end) {
            if (cond()) return
            Thread.sleep(25)
        }
        throw AssertionError("timed out waiting for: $what")
    }

    private fun transcriptOf(session: TerminalSession): String =
        session.emulator?.screen?.transcriptText.orEmpty()

    /** Runs [CustomCommandsMenu]'s real action contract through production [HostConnection.runBounded]. */
    private fun boundedAction(
        timeoutMs: Long,
        openChannel: (arguments: List<String>, operands: List<String>) -> HostConnection.RunChannel,
    ): (List<String>, List<String>) -> ActionReply = { arguments, operands ->
        try {
            val r = HostConnection.runBounded(
                openChannel = { openChannel(arguments, operands) },
                command = (arguments + operands).joinToString(" "),
                timeoutMs = timeoutMs,
            )
            ActionReply.parse(r.status, r.stdout)
        } catch (e: Exception) {
            if (e is HasUiText) ActionReply.Failed(e.text) else ActionReply.Unanswered
        }
    }

    @Composable
    private fun ProductionTerminalWithCustomCommands(
        pty: SiblingPty,
        sessionOut: AtomicReference<TerminalSession?>,
        runAction: (List<String>, List<String>) -> ActionReply,
    ) {
        val viewRef = remember { arrayOfNulls<TerminalView>(1) }
        val session = remember(pty) {
            TerminalSession(pty, 5000, object : TerminalSessionClient {
                override fun onTextChanged(changedSession: TerminalSession) { viewRef[0]?.onScreenUpdated() }
                override fun onTitleChanged(changedSession: TerminalSession) {}
                override fun onSessionFinished(finishedSession: TerminalSession) { viewRef[0]?.onScreenUpdated() }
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
            }).also { sessionOut.set(it) }
        }

        MaterialTheme {
            TerminalChrome(
                title = "work-session",
                phase = PaneController.Phase.Live,
                ctrl = false,
                onTakeBack = {},
                onKey = { key -> key.bytes?.let { session.write(it.toByteArray(), 0, it.length) } },
                onCtrl = {},
                subtitle = "mac",
                actions = {
                    CustomCommandsMenu(
                        hostName = "mac",
                        session = "SESSION-1",
                        window = "WIN-1",
                        pane = null,
                        enabled = true,
                        runAction = runAction,
                    )
                },
            ) { modifier ->
                AndroidView(
                    modifier = modifier.testTag("terminal"),
                    factory = { ctx ->
                        TerminalView(ctx, null).apply {
                            viewRef[0] = this
                            setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 14f, ctx.resources.displayMetrics).toInt())
                            setTypeface(Typeface.MONOSPACE)
                            setTerminalViewClient(object : TerminalViewClient {
                                override fun onScale(scale: Float) = 1f
                                override fun onSingleTapUp(e: MotionEvent) {}
                                override fun shouldBackButtonBeMappedToEscape() = false
                                override fun shouldEnforceCharBasedInput() = true
                                override fun shouldUseCtrlSpaceWorkaround() = false
                                override fun isTerminalViewSelected() = true
                                override fun copyModeChanged(copyMode: Boolean) {}
                                override fun onKeyDown(keyCode: Int, e: KeyEvent, session: TerminalSession) = false
                                override fun onKeyUp(keyCode: Int, e: KeyEvent) = false
                                override fun onLongPress(event: MotionEvent) = false
                                override fun readControlKey() = false
                                override fun readAltKey() = false
                                override fun readShiftKey() = false
                                override fun readFnKey() = false
                                override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession) = false
                                override fun onEmulatorSet() {}
                                override fun logError(tag: String, message: String) {}
                                override fun logWarn(tag: String, message: String) {}
                                override fun logInfo(tag: String, message: String) {}
                                override fun logDebug(tag: String, message: String) {}
                                override fun logVerbose(tag: String, message: String) {}
                                override fun logStackTraceWithMessage(tag: String, message: String, e: Exception) {}
                                override fun logStackTrace(tag: String, e: Exception) {}
                            })
                            attachSession(session)
                        }
                    },
                )
            }
        }
    }

    @Test fun stalledCustomCommandsFailsPromptlyAndRetriesWhileSiblingPtyStaysAlive() {
        val pty = SiblingPty()
        val sessionRef = AtomicReference<TerminalSession?>()
        val stallList = AtomicBoolean(true)
        val listAttempts = AtomicInteger()
        val runAttempts = AtomicInteger()
        val mutatingStarted = CountDownLatch(1)
        val firstChannelClosed = CountDownLatch(1)
        val closedChannels = AtomicInteger()

        rule.setContent {
            ProductionTerminalWithCustomCommands(
                pty = pty,
                sessionOut = sessionRef,
                runAction = boundedAction(timeoutMs = 350) { arguments, _ ->
                    val isList = arguments.take(2) == listOf("keymap", "list")
                    if (isList) listAttempts.incrementAndGet() else runAttempts.incrementAndGet()
                    ScriptedChannel(
                        onExec = { _, stdout, _, setExit, closed ->
                            if (isList) {
                                if (stallList.get()) {
                                    while (!closed.get()) Thread.sleep(20)
                                } else {
                                    stdout.write("""{"ok":true,"result":{"keymap":{"commands":[{"name":"Deploy"},{"name":"Test"}]}}}""".toByteArray())
                                    stdout.write('\n'.code)
                                    stdout.flush()
                                    setExit(0)
                                }
                            } else {
                                // Mutating `keymap run` stalls past the deadline: must preserve uncertainty warning.
                                mutatingStarted.countDown()
                                while (!closed.get()) Thread.sleep(20)
                            }
                        },
                        onClosed = {
                            if (closedChannels.incrementAndGet() == 1) firstChannelClosed.countDown()
                        },
                    )
                },
            )
        }

        assertTrue("sibling PTY started", pty.started.await(5, TimeUnit.SECONDS))
        pty.emit("pty-before\r\n")
        waitUntil(what = "sibling PTY output before action") { "pty-before" in transcriptOf(sessionRef.get()!!) }

        // 1) Read (`keymap list`) stalls -> fails promptly with typed localized timeout error & Retry button.
        val startedNanos = System.nanoTime()
        rule.onNodeWithTag("terminal-more").performClick()
        rule.onNodeWithTag("custom-commands-open").performClick()

        pty.emit("pty-during-stall\r\n")
        waitUntil(what = "sibling PTY output during stall") { "pty-during-stall" in transcriptOf(sessionRef.get()!!) }

        rule.waitUntil(timeoutMillis = 3_000) {
            rule.onAllNodesWithTag("custom-commands-retry").fetchSemanticsNodes().isNotEmpty()
        }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos)
        assertTrue("expected prompt timeout, elapsed=${elapsedMs}ms", elapsedMs < 2_500)
        rule.onNodeWithText(targetContext.getString(R.string.command_timed_out)).assertIsDisplayed()
        assertTrue("stalled channel closed", firstChannelClosed.await(2, TimeUnit.SECONDS))

        // Unstalling must NOT auto-replay; wait for Compose idle and verify attempts stay at 1.
        stallList.set(false)
        rule.waitForIdle()
        assertEquals(1, listAttempts.get())

        // 2) Explicit Retry loads commands cleanly.
        rule.onNodeWithTag("custom-commands-retry").performClick()
        rule.waitUntil(timeoutMillis = 3_000) {
            rule.onAllNodesWithTag("custom-command:Deploy").fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(2, listAttempts.get())

        // 3) Mutating `keymap run` ("Deploy") stalls: UI stays responsive (KeyBar hits sibling PTY while in flight),
        // then fails with the uncertainty warning (never auto-replayed).
        rule.onNodeWithTag("custom-command:Deploy").performClick()
        assertTrue("mutating action started", mutatingStarted.await(3, TimeUnit.SECONDS))

        rule.onNodeWithText("Tab").performClick()
        rule.onNodeWithText("^C").performClick()
        waitUntil(what = "sibling PTY input while mutating action stalled") { pty.typedString() == "\t\u0003" }
        pty.emit("pty-while-mutating-stalled\r\n")
        waitUntil(what = "sibling PTY output while mutating action stalled") { "pty-while-mutating-stalled" in transcriptOf(sessionRef.get()!!) }

        rule.waitUntil(timeoutMillis = 3_000) {
            rule.onAllNodesWithTag("outcome-ok").fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText(targetContext.getString(R.string.custom_command_unanswered, "mac", "Deploy")).assertIsDisplayed()
        assertEquals("mutating command must never auto-replay", 1, runAttempts.get())
        rule.onNodeWithTag("outcome-ok").performClick()

        // Sibling PTY still accepts input and displays output after dismissing outcome.
        rule.onNodeWithText("Esc").performClick()
        waitUntil(what = "sibling PTY input after dismiss") { pty.typedString() == "\t\u0003\u001b" }
        pty.emit("pty-after-retry\r\n")
        waitUntil(what = "sibling PTY output after retry") { "pty-after-retry" in transcriptOf(sessionRef.get()!!) }
    }

    @Test fun oversizedCommandOutputFailsPromptlyAndRetriesWithoutDisruptingSiblingPty() {
        val pty = SiblingPty()
        val sessionRef = AtomicReference<TerminalSession?>()
        val overflowFirst = AtomicBoolean(true)
        val overflowClosed = CountDownLatch(1)

        rule.setContent {
            ProductionTerminalWithCustomCommands(
                pty = pty,
                sessionOut = sessionRef,
                runAction = boundedAction(timeoutMs = 5_000) { _, _ ->
                    ScriptedChannel(
                        onExec = { _, stdout, _, setExit, closed ->
                            if (overflowFirst.get()) {
                                val chunk = ByteArray(16 * 1024) { 'a'.code.toByte() }
                                var left = HostConnection.MAX_STDOUT_BYTES + 1
                                while (left > 0 && !closed.get()) {
                                    val n = minOf(left, chunk.size)
                                    stdout.write(chunk, 0, n)
                                    left -= n
                                }
                                stdout.flush()
                                if (!closed.get()) setExit(0)
                            } else {
                                stdout.write("""{"ok":true,"result":{"keymap":{"commands":[{"name":"Build"}]}}}""".toByteArray())
                                stdout.write('\n'.code)
                                stdout.flush()
                                setExit(0)
                            }
                        },
                        onClosed = { overflowClosed.countDown() },
                    )
                },
            )
        }

        assertTrue("sibling PTY started", pty.started.await(5, TimeUnit.SECONDS))
        pty.emit("sibling-live-1\r\n")
        waitUntil(what = "initial sibling output") { "sibling-live-1" in transcriptOf(sessionRef.get()!!) }

        rule.onNodeWithTag("terminal-more").performClick()
        rule.onNodeWithTag("custom-commands-open").performClick()

        rule.waitUntil(timeoutMillis = 5_000) {
            rule.onAllNodesWithTag("custom-commands-retry").fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText(targetContext.getString(R.string.command_output_too_long)).assertIsDisplayed()
        assertTrue("overflowed channel closed", overflowClosed.await(2, TimeUnit.SECONDS))

        overflowFirst.set(false)
        rule.onNodeWithTag("custom-commands-retry").performClick()
        rule.waitUntil(timeoutMillis = 3_000) {
            rule.onAllNodesWithTag("custom-command:Build").fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithTag("custom-command:Build").performClick()

        rule.onNodeWithText("Tab").performClick()
        waitUntil(what = "sibling PTY input after overflow recovery") { pty.typedString() == "\t" }
        pty.emit("sibling-live-2\r\n")
        waitUntil(what = "sibling PTY output after overflow recovery") { "sibling-live-2" in transcriptOf(sessionRef.get()!!) }
    }

    @Test fun staleCustomCommandsCallbackAcrossRetryIsIgnored() {
        val pty = SiblingPty()
        val sessionRef = AtomicReference<TerminalSession?>()
        val attempts = AtomicInteger()
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val firstGateReleased = AtomicBoolean(false)
        val firstThread = AtomicReference<Thread?>(null)

        try {
            rule.setContent {
                ProductionTerminalWithCustomCommands(
                    pty = pty,
                    sessionOut = sessionRef,
                    runAction = { _, _ ->
                        val n = attempts.incrementAndGet()
                        if (n == 1) {
                            firstThread.set(Thread.currentThread())
                            firstStarted.countDown()
                            firstGateReleased.set(releaseFirst.await(5, TimeUnit.SECONDS))
                            ActionReply.parse(0, """{"ok":true,"result":{"keymap":{"commands":[{"name":"StaleCmd"}]}}}""")
                        } else {
                            ActionReply.parse(0, """{"ok":true,"result":{"keymap":{"commands":[{"name":"FreshCmd"}]}}}""")
                        }
                    },
                )
            }

            assertTrue("sibling PTY started", pty.started.await(5, TimeUnit.SECONDS))

            // Open attempt 1 (held on releaseFirst) and wait until the sheet window is mounted.
            rule.onNodeWithTag("terminal-more").performClick()
            rule.onNodeWithTag("custom-commands-open").performClick()
            assertTrue("attempt 1 started", firstStarted.await(3, TimeUnit.SECONDS))
            rule.waitUntil(timeoutMillis = 3_000) {
                rule.onAllNodesWithTag("custom-commands").fetchSemanticsNodes().isNotEmpty()
            }
            rule.waitForIdle()

            // Dismiss via real system Back (UiDevice delivers to ModalBottomSheet's predictive-back window on API 37).
            UiDevice.getInstance(InstrumentationRegistry.getInstrumentation()).pressBack()
            rule.waitUntil(timeoutMillis = 3_000) {
                rule.onAllNodesWithTag("custom-commands").fetchSemanticsNodes().isEmpty()
            }
            rule.onNodeWithTag("terminal-more").performClick()
            rule.onNodeWithTag("custom-commands-open").performClick()
            rule.waitUntil(timeoutMillis = 3_000) {
                rule.onAllNodesWithTag("custom-command:FreshCmd").fetchSemanticsNodes().isNotEmpty()
            }

            // Release attempt 1, join its worker thread (guaranteeing mainHandler.post already enqueued the stale callback),
            // then drain the Main Looper before asserting FreshCmd remains untouched.
            releaseFirst.countDown()
            firstThread.get()!!.join(3_000)
            assertFalse("attempt 1 worker exited after posting callback", firstThread.get()!!.isAlive)
            assertTrue("attempt 1 gate released before timeout", firstGateReleased.get())
            val mainDrained = CountDownLatch(1)
            Handler(Looper.getMainLooper()).post { mainDrained.countDown() }
            assertTrue("main looper drained stale callback", mainDrained.await(3, TimeUnit.SECONDS))
            rule.waitForIdle()
            rule.onNodeWithTag("custom-command:FreshCmd").assertIsDisplayed()
            assertTrue(rule.onAllNodesWithTag("custom-command:StaleCmd").fetchSemanticsNodes().isEmpty())
        } finally {
            releaseFirst.countDown()
        }
    }

    @Test fun runningSecondMutationDoesNotDropFirstMutationsUncertainOutcome() {
        val pty = SiblingPty()
        val sessionRef = AtomicReference<TerminalSession?>()
        val cmdAStarted = CountDownLatch(1)
        val releaseCmdA = CountDownLatch(1)
        val cmdAGateReleased = AtomicBoolean(false)
        val cmdBThread = AtomicReference<Thread?>(null)
        val cmdBStarted = CountDownLatch(1)
        val cmdAAttempts = AtomicInteger()

        try {
            rule.setContent {
                ProductionTerminalWithCustomCommands(
                    pty = pty,
                    sessionOut = sessionRef,
                    runAction = { arguments, operands ->
                        when {
                            arguments.take(2) == listOf("keymap", "list") ->
                                ActionReply.parse(0, """{"ok":true,"result":{"keymap":{"commands":[{"name":"CmdA"},{"name":"CmdB"}]}}}""")
                            operands.firstOrNull() == "CmdA" -> {
                                cmdAAttempts.incrementAndGet()
                                cmdAStarted.countDown()
                                cmdAGateReleased.set(releaseCmdA.await(5, TimeUnit.SECONDS))
                                ActionReply.Unanswered
                            }
                            operands.firstOrNull() == "CmdB" -> {
                                cmdBThread.set(Thread.currentThread())
                                cmdBStarted.countDown()
                                ActionReply.parse(0, """{"ok":true}""")
                            }
                            else -> ActionReply.Unanswered
                        }
                    },
                )
            }

            assertTrue("sibling PTY started", pty.started.await(5, TimeUnit.SECONDS))

            // 1) Start mutating CmdA (held in flight).
            rule.onNodeWithTag("terminal-more").performClick()
            rule.onNodeWithTag("custom-commands-open").performClick()
            rule.waitUntil(timeoutMillis = 3_000) {
                rule.onAllNodesWithTag("custom-command:CmdA").fetchSemanticsNodes().isNotEmpty()
            }
            rule.onNodeWithTag("custom-command:CmdA").performClick()
            assertTrue("CmdA started", cmdAStarted.await(3, TimeUnit.SECONDS))

            // 2) While CmdA is still in flight, reopen menu and run CmdB; wait for CmdB worker exit + Main Looper drain!
            rule.onNodeWithTag("terminal-more").performClick()
            rule.onNodeWithTag("custom-commands-open").performClick()
            rule.waitUntil(timeoutMillis = 3_000) {
                rule.onAllNodesWithTag("custom-command:CmdB").fetchSemanticsNodes().isNotEmpty()
            }
            rule.onNodeWithTag("custom-command:CmdB").performClick()
            assertTrue("CmdB started", cmdBStarted.await(3, TimeUnit.SECONDS))
            cmdBThread.get()!!.join(3_000)
            assertFalse("CmdB worker exited after posting callback", cmdBThread.get()!!.isAlive)
            val mainDrained = CountDownLatch(1)
            Handler(Looper.getMainLooper()).post { mainDrained.countDown() }
            assertTrue("main looper processed CmdB completion", mainDrained.await(3, TimeUnit.SECONDS))
            rule.waitForIdle()

            // 3) Now fail CmdA: CmdB must NOT have discarded CmdA's uncertainty warning, and CmdA must not auto-replay.
            releaseCmdA.countDown()
            rule.waitUntil(timeoutMillis = 3_000) {
                rule.onAllNodesWithTag("outcome-ok").fetchSemanticsNodes().isNotEmpty()
            }
            assertTrue("CmdA gate released before timeout", cmdAGateReleased.get())
            rule.onNodeWithText(targetContext.getString(R.string.custom_command_unanswered, "mac", "CmdA")).assertIsDisplayed()
            assertEquals("CmdA must not auto-replay", 1, cmdAAttempts.get())
            rule.onNodeWithTag("outcome-ok").performClick()
            rule.waitForIdle()
            assertTrue("outcome shown exactly once", rule.onAllNodesWithTag("outcome-ok").fetchSemanticsNodes().isEmpty())
        } finally {
            releaseCmdA.countDown()
        }
    }

    @Test fun physicalHideFromFocusedEditableWebViewClosesImeAndRestoresRealTerminalKeys() {
        val pty = SiblingPty()
        val termRef = AtomicReference<TerminalView?>()
        val webLoaded = CountDownLatch(1)
        val pageHtml = """<!doctype html><html><body style="margin:0;padding:16px">
            <input id="box" type="text" style="width:100%;height:120px;font-size:28px" />
        </body></html>""".toByteArray(Charsets.UTF_8)
        val page = dev.agdroid.core.PresentationPage(
            page = "8BC1F12D-6865-4A48-9E7D-51A055FFBBC3",
            token = "DEV-PT",
            identity = "editable",
            source = dev.agdroid.core.PageSource.File("/tmp/edit.html", grantRoot = "/tmp"),
            javascript = true,
            navigation = false,
            browse = false,
            persistent = false,
        )
        var pageVisible by mutableStateOf(true)

        rule.setContent {
            val ctx = LocalContext.current
            MaterialTheme {
                val session = remember {
                    TerminalSession(
                        pty,
                        2000,
                        object : TerminalSessionClient {
                            override fun onTextChanged(changedSession: TerminalSession) { termRef.get()?.onScreenUpdated() }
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
                        },
                    )
                }
                LaunchedEffect(pageVisible) {
                    val tv = termRef.get() ?: return@LaunchedEffect
                    if (pageVisible) {
                        if (tv.hasFocus()) {
                            ctx.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(tv.windowToken, 0)
                            tv.clearFocus()
                        }
                    } else {
                        tv.requestFocus()
                    }
                }
                TerminalChrome(
                    title = "mac",
                    phase = PaneController.Phase.Live,
                    ctrl = false,
                    covered = pageVisible,
                    overlay = {
                        val slotModifier = if (!pageVisible) {
                            Modifier.size(0.dp).alpha(0f).clearAndSetSemantics {}
                        } else {
                            Modifier.fillMaxSize().testTag("pane-page")
                        }
                        Column(slotModifier) {
                            if (pageVisible) {
                                IconButton(
                                    onClick = { pageVisible = false },
                                    modifier = Modifier.testTag("device-page-hide"),
                                ) {
                                    Icon(Icons.Outlined.Terminal, null)
                                }
                            }
                            dev.agdroid.ui.PageWeb(
                                page = page,
                                fetch = { dev.agdroid.ssh.PageServeClient.Response("text/html; charset=utf-8", pageHtml) },
                                modifier = Modifier.weight(1f),
                                showNavigation = false,
                                onLoad = { l, _ -> if (l.load == "loaded") webLoaded.countDown() },
                                visible = pageVisible,
                            )
                        }
                    },
                    onTakeBack = {},
                    onCtrl = {},
                    onKey = { key ->
                        key.bytes?.let { b -> session.write(b.toByteArray(), 0, b.length) }
                    },
                ) { modifier ->
                    AndroidView(
                        modifier = modifier.testTag("terminal"),
                        factory = { c ->
                            TerminalView(c, null).apply {
                                termRef.set(this)
                                setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 14f, c.resources.displayMetrics).toInt())
                                setTypeface(Typeface.MONOSPACE)
                                setTerminalViewClient(object : TerminalViewClient {
                                    override fun onScale(scale: Float) = 1f
                                    override fun onSingleTapUp(e: MotionEvent) { requestFocus() }
                                    override fun shouldBackButtonBeMappedToEscape() = false
                                    override fun shouldEnforceCharBasedInput() = false
                                    override fun shouldUseCtrlSpaceWorkaround() = false
                                    override fun isTerminalViewSelected() = true
                                    override fun copyModeChanged(copyMode: Boolean) {}
                                    override fun onKeyDown(keyCode: Int, e: KeyEvent, session: TerminalSession) = false
                                    override fun onKeyUp(keyCode: Int, e: KeyEvent) = false
                                    override fun onLongPress(event: MotionEvent) = false
                                    override fun readControlKey() = false
                                    override fun readAltKey() = false
                                    override fun readShiftKey() = false
                                    override fun readFnKey() = false
                                    override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession) = false
                                    override fun onEmulatorSet() {}
                                    override fun logError(tag: String, message: String) {}
                                    override fun logWarn(tag: String, message: String) {}
                                    override fun logInfo(tag: String, message: String) {}
                                    override fun logDebug(tag: String, message: String) {}
                                    override fun logVerbose(tag: String, message: String) {}
                                    override fun logStackTraceWithMessage(tag: String, message: String, e: Exception) {}
                                    override fun logStackTrace(tag: String, e: Exception) {}
                                })
                                isFocusable = true
                                isFocusableInTouchMode = true
                                attachSession(session)
                            }
                        },
                    )
                }
            }
        }

        assertTrue("sibling PTY started", pty.started.await(5, TimeUnit.SECONDS))
        assertTrue("editable HTML page loaded in real WebView", webLoaded.await(10, TimeUnit.SECONDS))
        rule.waitForIdle()

        // Find the real Chromium WebView in the activity hierarchy, focus its DOM <input>, and show real IME.
        val webRef = AtomicReference<WebView?>()
        fun findWebView(v: View): WebView? {
            if (v is WebView) return v
            if (v is ViewGroup) for (i in 0 until v.childCount) findWebView(v.getChildAt(i))?.let { return it }
            return null
        }
        rule.runOnUiThread {
            val root = termRef.get()!!.rootView
            webRef.set(findWebView(root))
        }
        val webView = webRef.get()!!
        val domFocused = CountDownLatch(1)
        rule.runOnUiThread {
            webView.requestFocus()
            webView.evaluateJavascript("document.getElementById('box').focus(); document.activeElement.id;") {
                domFocused.countDown()
            }
            webView.context.getSystemService(InputMethodManager::class.java)
                ?.showSoftInput(webView, InputMethodManager.SHOW_FORCED)
        }
        assertTrue("DOM input focused", domFocused.await(5, TimeUnit.SECONDS))
        rule.waitUntil(timeoutMillis = 5_000) {
            var focused = false
            rule.runOnUiThread { focused = webView.hasFocus() }
            focused
        }
        rule.waitUntil(timeoutMillis = 5_000) {
            var imeOpen = false
            rule.runOnUiThread {
                imeOpen = ViewCompat.getRootWindowInsets(webView)?.isVisible(WindowInsetsCompat.Type.ime()) == true
            }
            imeOpen
        }

        // Physical Hide button click -> real WebView becomes GONE & unfocused, IME closes, TerminalView regains focus!
        rule.onNodeWithTag("device-page-hide").performClick()
        rule.waitForIdle()
        rule.waitUntil(timeoutMillis = 5_000) {
            var done = false
            rule.runOnUiThread {
                val imeVisible = ViewCompat.getRootWindowInsets(termRef.get()!!)?.isVisible(WindowInsetsCompat.Type.ime()) == true
                done = webView.visibility == View.GONE && !webView.hasFocus() && !imeVisible && termRef.get()!!.hasFocus()
            }
            done
        }
        // Dispatch a real Android key event through UiDevice -> MUST reach TerminalView's PTY!
        UiDevice.getInstance(InstrumentationRegistry.getInstrumentation()).pressKeyCode(KeyEvent.KEYCODE_K)
        rule.waitUntil(timeoutMillis = 5_000) { pty.typedString().contains("k") }
        assertTrue("real key dispatch reached TerminalView PTY after Hide", pty.typedString().contains("k"))
    }
}
