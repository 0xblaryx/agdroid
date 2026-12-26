package dev.agdroid.device

import android.app.KeyguardManager
import android.content.ClipboardManager
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.agdroid.core.CatalogEndpoint
import dev.agdroid.core.CatalogPane
import dev.agdroid.core.ComposeDrafts
import dev.agdroid.core.LockRule
import dev.agdroid.hosts.Host
import dev.agdroid.hosts.HostStore
import dev.agdroid.service.Watching
import dev.agdroid.ssh.HostConnection
import dev.agdroid.ssh.HostLogin
import dev.agdroid.ssh.PaneController
import dev.agdroid.ssh.PhoneForward
import dev.agdroid.ssh.PresentStream
import dev.agdroid.ui.AppLock
import dev.agdroid.ui.MainActivity
import dev.agdroid.ui.TerminalScreen
import dev.agdroid.ui.Welcome
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Инструментальные проверки на реальном Android/WebView без внешнего мака и без фиксированных пауз:
 * выживание DOM настоящего `WebView` через `Live -> Live` regain и `TakenBack`, сериализованный уход/возврат
 * и замок на реальном [MainActivity], а также `NEEDS_UPDATE` с копированием черновика в буфер Android.
 */
@RunWith(AndroidJUnit4::class)
class PaneLeaveResumeRegainDeviceTest {
    @get:Rule val composeRule = createEmptyComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context get() = instrumentation.targetContext

    private val paneId = "11111111-1111-1111-1111-111111111111"
    private val sessionId = "22222222-2222-2222-2222-222222222222"
    private val windowId = "33333333-3333-3333-3333-333333333333"
    private val pageId = "6AC1F12D-6865-4A48-9E7D-51A055FFBBC1"
    private val pane = CatalogPane(
        paneId, "agterm-11111111111111111111111111111111",
        CatalogEndpoint("/Applications/agterm.app/Contents/MacOS/zmx", "/Users/me/zmx"),
    )

    @After fun cleanup() {
        MainActivity.promptLock = true
        HostLogin.connector = null
        AppLock.locked.value = false
        AppLock.clock = { android.os.SystemClock.elapsedRealtime() }
        AppLock.setEnabled(context, false)
        Watching.session = null
    }

    private fun waitUntil(timeoutMs: Long = 15_000, what: String, cond: () -> Boolean) {
        try {
            composeRule.waitUntil(timeoutMs) { cond() }
        } catch (e: Throwable) {
            throw AssertionError("timeout waiting for: $what", e)
        }
    }

    private fun findWebView(root: View): WebView? {
        if (root is WebView) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findWebView(root.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    private fun evalJs(webView: WebView, script: String): String {
        val latch = CountDownLatch(1)
        val result = AtomicReference<String>("")
        instrumentation.runOnMainSync {
            webView.evaluateJavascript(script) { value ->
                result.set(value ?: "")
                latch.countDown()
            }
        }
        assertTrue("evaluateJavascript timed out", latch.await(5, TimeUnit.SECONDS))
        return result.get()
    }

    /** Поток байтов без PipedInputStream: безопасен для записи из любых потоков и сразу разблокируется на close. */
    private class QueueInputStream : InputStream() {
        private val queue = LinkedBlockingQueue<ByteArray>()
        private var current: ByteArray? = null
        private var pos = 0
        private val closed = AtomicBoolean(false)

        fun push(bytes: ByteArray) {
            if (bytes.isNotEmpty() && !closed.get()) queue.put(bytes)
        }

        fun pushText(text: String) = push(text.toByteArray(Charsets.UTF_8))

        override fun close() {
            if (closed.compareAndSet(false, true)) queue.offer(ByteArray(0))
        }

        private fun nextChunk(): ByteArray? {
            var cur = current
            if (cur != null && pos < cur.size) return cur
            val next = try { queue.take() } catch (_: InterruptedException) { return null }
            if (next.isEmpty()) {
                current = null
                return null
            }
            current = next
            pos = 0
            return next
        }

        override fun read(): Int {
            val c = nextChunk() ?: return -1
            return c[pos++].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val c = nextChunk() ?: return -1
            val n = minOf(len, c.size - pos)
            System.arraycopy(c, pos, b, off, n)
            pos += n
            return n
        }
    }

    /** Детерминированный локальный транспорт вместо SSH для реальных экранов и WebView на устройстве. */
    private inner class DeterministicTransport(
        var presentHello: String = """{"gen":7,"hello":{"kinds":["lead.report","offer.id","ended","asks.only","page.request","page.rejected","page.close","page.closed","page.command","page.state","page.content","page.pdf","page.document"],"mode":"mirror","version":1},"kind":"hello","rev":0}""",
    ) : HostConnection.Transport {
        val attaches = CopyOnWriteArrayList<String>()
        val presences = CopyOnWriteArrayList<String>()
        val attachInput = LinkedBlockingQueue<Int>()
        val presentReceived = LinkedBlockingQueue<String>()
        val pageFiles = java.util.concurrent.ConcurrentHashMap<String, Pair<String, ByteArray>>()
        @Volatile var attachRole = "leader"
        @Volatile var onPresence: ((String) -> Unit)? = null
        @Volatile var sendRole: ((role: String, gen: Int) -> Unit)? = null
        @Volatile var sendPresent: ((String) -> Unit)? = null

        fun awaitPresent(timeoutMs: Long = 15_000, pred: (String) -> Boolean): String {
            val seen = CopyOnWriteArrayList<String>()
            val matched = AtomicReference<String?>(null)
            try {
                composeRule.waitUntil(timeoutMs) {
                    while (true) {
                        val line = presentReceived.poll() ?: break
                        seen += line
                        if (pred(line)) {
                            matched.set(line)
                            return@waitUntil true
                        }
                    }
                    false
                }
            } catch (e: Throwable) {
                throw AssertionError("missing expected presentation frame (seen=${seen.size}: $seen)", e)
            }
            return matched.get()!!
        }

        override fun run(command: String, stdin: String?, timeoutMs: Long): HostConnection.Result = when {
            command.contains("version --json") -> HostConnection.Result(
                0,
                """{"ok":true,"result":{"app":{"version":"0.48.0"},"macCatalog":{"server":"0.48.0","protocol":1,"catalog":1,"live":true,"statusSince":true,"windows":true}}}""",
                "",
            )
            command.contains("zmx tree --json") -> HostConnection.Result(
                0,
                """{"ok":true,"result":{"remote":{"sessions":[{"panes":[{"daemon":"${pane.daemon}","foreground":["zsh"]}]}]}}}""",
                "",
            )
            command.contains("question presence") -> {
                presences += command
                onPresence?.invoke(command)
                HostConnection.Result(0, """{"ok":true}""", "")
            }
            command.contains("' 'screen' '") -> HostConnection.Result(0, "1 80 24 0 0 0\n", "")
            else -> HostConnection.Result(0, """{"ok":true}""", "")
        }

        override fun open(command: String, pty: HostConnection.Pty?, cancelled: () -> Boolean): HostConnection.Channel {
            if (cancelled()) throw java.io.IOException("channel open cancelled")
            return when {
                command.contains("catalog subscribe") -> openCatalogChannel()
                command.contains("zmx present") -> openPresentChannel()
                command.contains("page-serve") -> openPageServeChannel()
                command.contains("' 'attach' '") -> openAttachChannel(command)
                else -> throw IllegalArgumentException("unexpected command: $command")
            }
        }

        private fun openCatalogChannel(): HostConnection.Channel {
            val out = QueueInputStream()
            val closed = AtomicBoolean(false)
            val lineBuf = ByteArrayOutputStream()
            val stdin = object : OutputStream() {
                override fun write(b: Int) {
                    if (b == '\n'.code) {
                        val line = lineBuf.toString(Charsets.UTF_8.name())
                        lineBuf.reset()
                        when {
                            line.startsWith("""{"hello"""") -> {
                                out.pushText("""{"hello":{"catalog":1,"live":true,"protocol":1,"server":"0.48.0","statusSince":true,"windows":true}}""" + "\n")
                                out.pushText("""{"kind":"catalog.windows","windows":[{"id":"$windowId","name":"Main"}]}""" + "\n")
                            }
                            line.contains("catalog.window") && line.contains("\"hello\"") -> {
                                val hello = """{"frame":{"hello":{"epoch":"E1","version":1,"versions":{"catalog":1,"live":true,"protocol":1,"server":"0.48.0","statusSince":true,"windows":true}},"kind":"hello"},"kind":"catalog.window","window":"$windowId"}"""
                                val snap = """{"frame":{"kind":"snapshot","snapshot":{"catalogID":"$windowId","epoch":"E1","rev":1,"versions":{"catalog":1,"live":true,"protocol":1,"server":"0.48.0","statusSince":true,"windows":true},"workspaces":[{"id":"44444444-4444-4444-4444-444444444444","name":"Work","sessions":[{"id":"$sessionId","lifecycle":"live","name":"dev-pane","panes":[{"daemon":"${pane.daemon}","endpoint":{"executable":"${pane.endpoint!!.executable}","socketDirectory":"${pane.endpoint!!.socketDirectory}"},"identity":"$paneId"}],"primary":"$paneId"}]}]}},"kind":"catalog.window","window":"$windowId"}"""
                                out.pushText(hello + "\n")
                                out.pushText(snap + "\n")
                            }
                        }
                    } else lineBuf.write(b)
                }
            }
            return SimpleChannel(stdin, out, closed)
        }

        private fun openPresentChannel(): HostConnection.Channel {
            val out = QueueInputStream()
            val closed = AtomicBoolean(false)
            sendPresent = { line -> out.pushText(line + "\n") }
            val lineBuf = ByteArrayOutputStream()
            val stdin = object : OutputStream() {
                override fun write(b: Int) {
                    if (b == '\n'.code) {
                        val line = lineBuf.toString(Charsets.UTF_8.name())
                        lineBuf.reset()
                        presentReceived.offer(line)
                        if (line.contains("\"kind\":\"hello\"")) {
                            out.pushText(presentHello + "\n")
                            if (presentHello.contains("asks.only")) {
                                out.pushText("""{"gen":7,"kind":"snapshot","rev":1,"snapshot":{}}""" + "\n")
                            }
                        }
                    } else lineBuf.write(b)
                }
            }
            return SimpleChannel(stdin, out, closed)
        }

        private fun openPageServeChannel(): HostConnection.Channel {
            val out = QueueInputStream()
            val closed = AtomicBoolean(false)
            val lineBuf = ByteArrayOutputStream()
            val stdin = object : OutputStream() {
                override fun write(b: Int) {
                    if (b == '\n'.code) {
                        val line = lineBuf.toString(Charsets.UTF_8.name())
                        lineBuf.reset()
                        val o = Json.parseToJsonElement(line).jsonObject
                        val id = (o["id"] as JsonPrimitive).content
                        val path = (o["path"] as? JsonPrimitive)?.content ?: return
                        val file = pageFiles[path]
                        if (file == null) {
                            out.pushText("""{"error":"missing","id":$id,"kind":"failure"}""" + "\n")
                        } else {
                            out.pushText("""{"id":$id,"kind":"head","mimeType":"${file.first}"}""" + "\n")
                            out.pushText("""{"data":"${Base64.getEncoder().encodeToString(file.second)}","id":$id,"kind":"chunk"}""" + "\n")
                            out.pushText("""{"id":$id,"kind":"end"}""" + "\n")
                        }
                    } else lineBuf.write(b)
                }
            }
            return SimpleChannel(stdin, out, closed)
        }

        private fun openAttachChannel(command: String): HostConnection.Channel {
            attaches += command
            val nonce = Regex("'ZMX_MANAGED=([0-9a-f]+)'").find(command)!!.groupValues[1]
            val out = QueueInputStream()
            val closed = AtomicBoolean(false)
            sendRole = { role, gen -> out.pushText("\u001b]2;zmx-role;$nonce:$role:$gen\u001b\\") }
            out.pushText("ready\u001b]2;zmx-role;$nonce:$attachRole:${attaches.size}\u001b\\")
            val stdin = object : OutputStream() {
                override fun write(b: Int) { attachInput.offer(b and 0xFF) }
                override fun write(b: ByteArray, off: Int, len: Int) {
                    for (i in off until off + len) attachInput.offer(b[i].toInt() and 0xFF)
                }
            }
            return SimpleChannel(stdin, out, closed)
        }

        override fun tunnel(host: String, port: Int): PhoneForward.Tunnel =
            throw UnsupportedOperationException("tunnel unused in device lifecycle test")

        override fun close() {}
    }

    private class SimpleChannel(
        override val stdin: OutputStream,
        private val out: QueueInputStream,
        private val closed: AtomicBoolean,
    ) : HostConnection.Channel {
        override val stdout: InputStream get() = out
        override val stderr: InputStream = ByteArrayInputStream(ByteArray(0))
        override fun resizePTY(cols: Int, rows: Int) {}
        override fun waitForExitStatus(timeoutMs: Long): Int? = null
        override fun close() {
            if (closed.compareAndSet(false, true)) out.close()
        }
    }

    @Test fun webViewDomSurvivesLiveToLiveRegainAndDelayedReturnIsDropped() {
        val prevSends = dev.agdroid.ui.ComposePrefs.sends(context)
        val prevGap = dev.agdroid.core.ComposeSend.gapMs
        dev.agdroid.ui.ComposePrefs.setSends(context, true)
        dev.agdroid.core.ComposeSend.gapMs = 800L
        try {
        val testPageId = java.util.UUID.randomUUID().toString().uppercase()
        val transport = DeterministicTransport()
        transport.pageFiles["/p/index.html"] = "text/html" to
            """<!doctype html><html><body><div id="box">initial</div></body></html>""".toByteArray()
        val connect = { HostConnection.withTransport(transport) }
        val stream = PresentStream(connect, sessionId, paneId, backoffMs = { 50 })
        val controller = PaneController(
            connect = connect, pane = pane, agent = true, openDeadlineMs = 5_000, redrawDelayMs = 80,
            backoffMs = { 50 }, stream = stream,
        )

        ActivityScenario.launch(androidx.activity.ComponentActivity::class.java).use { scenario ->
            var webView: WebView? = null
            scenario.onActivity { activity ->
                activity.setContent {
                    MaterialTheme(colorScheme = darkColorScheme()) {
                        TerminalScreen("dev-pane", controller, subtitle = "Mac", stream = stream, draftSession = sessionId)
                    }
                }
            }
            waitUntil(what = "pane Live") { controller.state.value == PaneController.Phase.Live }
            transport.awaitPresent { it.contains("lead.report") && it.contains(paneId) }
            transport.awaitPresent { it.contains("status.clear") }
            // первый Ctrl+L агенту (проверяем и по байту на проводе, и по счётчику контроллера)
            assertEquals(0x0c, transport.attachInput.poll(5, TimeUnit.SECONDS))
            assertEquals(1, controller.redrawCount.value)

            // открываем HTML-страницу в реальном WebView и мутируем DOM/JS-состояние
            transport.sendPresent!!("""{"gen":7,"kind":"page.request","rev":10,"page":{"page":"$testPageId","offer":9,"token":"T1","identity":"index.html","javascript":true,"navigation":false,"pane":"$paneId","source":{"file":{"path":"/p/index.html"}}}}""")
            composeRule.waitUntil(15_000) { composeRule.onAllNodes(hasTestTag("pane-page")).fetchSemanticsNodes().isNotEmpty() }
            transport.awaitPresent(15_000) { it.contains("page.state") && it.contains("\"load\":\"loaded\"") }
            scenario.onActivity { webView = findWebView(it.window.decorView) }
            val wv = requireNotNull(webView) { "real WebView must be mounted" }
            evalJs(wv, "window.__marker='survived'; document.getElementById('box').textContent='mutated'; 'ok'")
            assertEquals("\"survived|mutated\"", evalJs(wv, "window.__marker + '|' + document.getElementById('box').textContent"))

            // 1. Прячем страницу (WebView остаётся в композиции), отправляем текст через Compose Send (отложенный Return)
            composeRule.onNodeWithContentDescription(context.getString(dev.agdroid.R.string.page_hide)).performClick()
            composeRule.waitUntil(5_000) { composeRule.onAllNodes(hasTestTag("page-show")).fetchSemanticsNodes().isNotEmpty() }
            transport.awaitPresent { it.contains("page.state") && it.contains("\"hidden\":true") }
            composeRule.onNodeWithContentDescription(context.getString(dev.agdroid.R.string.key_compose)).performClick()
            composeRule.onNodeWithTag("compose-field").performTextInput("hi")
            // убеждаемся, что включён именно режим Send (а не Insert), т.е. Return действительно взводится
            composeRule.onNodeWithText(context.getString(dev.agdroid.R.string.btn_send)).assertIsDisplayed()
            // замораживаем виртуальные часы Compose на момент нажатия Send, чтобы performClick не прокрутил delay(gapMs) до regain
            composeRule.mainClock.autoAdvance = false
            try {
                composeRule.onNodeWithTag("compose-send").performClick()
                composeRule.mainClock.advanceTimeByFrame()
                val pasted = StringBuilder()
                val pasteDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (!pasted.contains("hi") && System.nanoTime() < pasteDeadline) {
                    transport.attachInput.poll(20, TimeUnit.MILLISECONDS)?.let { pasted.append(it.toChar()) }
                }
                assertTrue("вставка Compose должна дойти до regain: $pasted", pasted.contains("hi"))
                assertFalse("Return не должен уйти до regain: $pasted", pasted.contains('\r'))
                // немедленный Live -> Live regain строго ДО истечения окна Return
                transport.sendRole!!("leader", 5)
                val regainDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (controller.regainCount.value < 1 && System.nanoTime() < regainDeadline) {
                    Thread.sleep(20)
                }
                assertEquals(1, controller.regainCount.value)
                // прокручиваем виртуальные часы за пределы gapMs: отменённый Return не должен сработать
                composeRule.mainClock.advanceTimeBy(1_000L)
            } finally {
                composeRule.mainClock.autoAdvance = true
            }
            composeRule.waitForIdle()
            assertEquals(PaneController.Phase.Live, controller.state.value)
            transport.awaitPresent { it.contains("status.clear") && it.contains("\"key\"") }
            assertEquals("""{"gen":7,"kind":"lead.report","rev":0,"lead":{"leaders":[]}}""", transport.awaitPresent { true })
            assertEquals("""{"gen":7,"kind":"lead.report","rev":0,"lead":{"leaders":["$paneId"]}}""", transport.awaitPresent { true })
            // ни отложенного Return (0x0d), ни второго Ctrl+L (0x0c) не приходит
            assertEquals(null, transport.attachInput.poll(400, TimeUnit.MILLISECONDS))
            assertEquals(1, controller.redrawCount.value)

            // 2. Показываем страницу обратно и проверяем Live -> Live regain с видимой страницей и неотвеченным вопросом
            composeRule.onNodeWithTag("page-show").performClick()
            composeRule.waitUntil(5_000) { composeRule.onAllNodes(hasTestTag("page-show")).fetchSemanticsNodes().isEmpty() }
            transport.awaitPresent { it.contains("page.state") && it.contains("\"hidden\":false") }
            transport.sendPresent!!("""{"gen":7,"kind":"ask.request","rev":11,"ask":{"id":"A1","owner":7,"offer":2,"title":"Run?","buttons":[{"id":"ok","label":"OK"}],"pane":"$paneId"}}""")
            composeRule.waitUntil(5_000) { composeRule.onAllNodes(hasTestTag("ask")).fetchSemanticsNodes().isNotEmpty() }

            transport.sendRole!!("leader", 9)
            waitUntil(what = "regainCount=2") { controller.regainCount.value == 2 }
            assertEquals(PaneController.Phase.Live, controller.state.value)
            assertEquals("""{"gen":7,"kind":"lead.report","rev":0,"lead":{"leaders":[]}}""", transport.awaitPresent { true })
            assertEquals("""{"gen":7,"kind":"ask.rejected","rev":0,"ask":{"id":"A1","owner":7,"offer":2}}""", transport.awaitPresent { true })
            assertEquals("""{"gen":7,"kind":"lead.report","rev":0,"lead":{"leaders":["$paneId"]}}""", transport.awaitPresent { true })
            assertEquals("второй Ctrl+L не должен уйти", 1, controller.redrawCount.value)
            assertEquals(null, transport.attachInput.poll(250, TimeUnit.MILLISECONDS))

            // реальный WebView остался тем же экземпляром, DOM и JS-маркер сохранились через оба regain
            var afterView: WebView? = null
            scenario.onActivity { afterView = findWebView(it.window.decorView) }
            assertTrue("WebView не должен пересоздаваться при regain", wv === afterView)
            assertEquals("\"survived|mutated\"", evalJs(wv, "window.__marker + '|' + document.getElementById('box').textContent"))
        }
        } finally {
            dev.agdroid.core.ComposeSend.gapMs = prevGap
            dev.agdroid.ui.ComposePrefs.setSends(context, prevSends)
        }
    }

    @Test fun takenBackKeepsWebViewDomIntactAndDisablesInteractionUntilTakeBack() {
        val testPageId = java.util.UUID.randomUUID().toString().uppercase()
        val transport = DeterministicTransport()
        transport.pageFiles["/p/index.html"] = "text/html" to
            """<!doctype html><html><body><div id="box">live-dom</div></body></html>""".toByteArray()
        val connect = { HostConnection.withTransport(transport) }
        val stream = PresentStream(connect, sessionId, paneId, backoffMs = { 50 })
        val controller = PaneController(
            connect = connect, pane = pane, agent = false, openDeadlineMs = 5_000, backoffMs = { 50 }, stream = stream,
        )

        ActivityScenario.launch(androidx.activity.ComponentActivity::class.java).use { scenario ->
            var webView: WebView? = null
            scenario.onActivity { activity ->
                activity.setContent {
                    MaterialTheme(colorScheme = darkColorScheme()) {
                        TerminalScreen("dev-pane", controller, subtitle = "Mac", stream = stream, draftSession = sessionId)
                    }
                }
            }
            waitUntil(what = "pane Live") { controller.state.value == PaneController.Phase.Live }
            transport.awaitPresent { it.contains("lead.report") && it.contains(paneId) }

            transport.sendPresent!!("""{"gen":7,"kind":"page.request","rev":10,"page":{"page":"$testPageId","offer":9,"token":"T2","identity":"index.html","javascript":true,"navigation":false,"pane":"$paneId","source":{"file":{"path":"/p/index.html"}}}}""")
            composeRule.waitUntil(15_000) { composeRule.onAllNodes(hasTestTag("pane-page")).fetchSemanticsNodes().isNotEmpty() }
            transport.awaitPresent(15_000) { it.contains("page.state") && it.contains("\"load\":\"loaded\"") }
            scenario.onActivity { webView = findWebView(it.window.decorView) }
            val wv = requireNotNull(webView)
            evalJs(wv, "window.__stay='yes'; 'ok'")

            // мак забирает панель (TakenBack)
            transport.sendRole!!("follower", 3)
            waitUntil(what = "TakenBack") { controller.state.value == PaneController.Phase.TakenBack }
            composeRule.onNodeWithTag("pane-page").assertExists()
            composeRule.onNodeWithTag("page-inert").assertExists()
            composeRule.onNodeWithTag("page-close").assertIsNotEnabled()
            var enabledWhileTakenBack = true
            scenario.onActivity { enabledWhileTakenBack = wv.isEnabled }
            assertFalse("WebView должен быть отключён на TakenBack", enabledWhileTakenBack)
            assertEquals("\"yes\"", evalJs(wv, "window.__stay"))

            // «Забрать» возвращает лидерство и интерактивность, сохраняя тот же WebView DOM
            composeRule.onNodeWithText(context.getString(dev.agdroid.R.string.take_back)).performClick()
            waitUntil(what = "Live снова") { controller.state.value == PaneController.Phase.Live }
            composeRule.onNodeWithTag("page-inert").assertDoesNotExist()
            var enabledAfterTakeBack = false
            scenario.onActivity { enabledAfterTakeBack = wv.isEnabled }
            assertTrue(enabledAfterTakeBack)
            assertEquals("\"yes\"", evalJs(wv, "window.__stay"))
        }
    }

    @Test fun mainActivityHomeReturnWithDelayedLeaveAndLockThreshold() {
        val prevKeepHostSize = dev.agdroid.ui.ComposePrefs.keepHostSize(context)
        dev.agdroid.ui.ComposePrefs.setKeepHostSize(context, false)
        val secure = context.getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true
        val transport = DeterministicTransport()
        val closeEntered = CountDownLatch(1)
        val allowClose = CountDownLatch(1)
        val holdFirstClose = AtomicBoolean(true)
        transport.onPresence = { cmd ->
            if (cmd.contains("--close") && holdFirstClose.compareAndSet(true, false)) {
                closeEntered.countDown()
                allowClose.await(5, TimeUnit.SECONDS)
            }
        }
        var now = 20_000L
        MainActivity.promptLock = false
        AppLock.clock = { now }
        AppLock.locked.value = false
        AppLock.setEnabled(context, secure)
        Welcome.done(context)
        val store = HostStore(context)
        val existingHosts = store.all()
        val host = Host("Test Mac", "mac.example.ts.net", 22, "me", "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIExampleKeyOnly", "mac", presence = true)
        existingHosts.forEach { store.remove(it) }
        store.save(host)
        HostLogin.connector = { HostConnection.withTransport(transport, host.hostKey) }

        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                if (AppLock.locked.value) {
                    composeRule.onNodeWithTag("app-lock").assertIsDisplayed()
                    instrumentation.runOnMainSync { AppLock.locked.value = false }
                    composeRule.waitForIdle()
                }
                composeRule.waitUntil(15_000) { composeRule.onAllNodes(hasText("dev-pane")).fetchSemanticsNodes().isNotEmpty() }
                composeRule.onNodeWithText("dev-pane").performClick()
                waitUntil(what = "first attach") { transport.attaches.size == 1 && Watching.session == sessionId }
                val firstViewer = Regex("--viewer '\\\\''([^']+)'").find(transport.presences.last())!!.groupValues[1]

                // Home (ON_STOP) с задержанным --close → Watching сразу снят
                scenario.moveToState(Lifecycle.State.CREATED)
                assertNull(Watching.session)
                assertTrue("ожидали --close", closeEntered.await(5, TimeUnit.SECONDS))

                // возврат до 60 с, пока --close ещё идёт: новый attach не стартует до завершения ухода
                now += 10_000L
                scenario.moveToState(Lifecycle.State.RESUMED)
                composeRule.waitForIdle()
                assertEquals(1, transport.attaches.size)

                // отпускаем --close → reclaim стартует со свежим viewer и ZMX_MANAGED_RECLAIM
                allowClose.countDown()
                waitUntil(what = "second attach after leave") { transport.attaches.size == 2 && Watching.session == sessionId }
                assertTrue(transport.attaches[1].contains("ZMX_MANAGED_RECLAIM="))
                assertFalse(transport.attaches[1].contains("ZMX_MANAGED_CLAIM"))
                val secondViewer = Regex("--viewer '\\\\''([^']+)'").find(transport.presences.last { !it.contains("--close") })!!.groupValues[1]
                assertNotEquals(firstViewer, secondViewer)

                // если на устройстве включён screen lock — проверяем порог >= 60 с и отсутствие claim за замком
                if (secure) {
                    scenario.moveToState(Lifecycle.State.CREATED)
                    assertNull(Watching.session)
                    now += LockRule.AWAY_MS
                    scenario.moveToState(Lifecycle.State.RESUMED)
                    composeRule.waitForIdle()
                    assertTrue(AppLock.locked.value)
                    assertNull(Watching.session)
                    composeRule.onNodeWithTag("app-lock").assertIsDisplayed()
                    assertEquals(2, transport.attaches.size)
                    instrumentation.runOnMainSync { AppLock.locked.value = false }
                    waitUntil(what = "third attach after unlock") { transport.attaches.size == 3 && Watching.session == sessionId }
                    assertTrue(transport.attaches[2].contains("ZMX_MANAGED_RECLAIM="))
                }
            }
        } finally {
            dev.agdroid.ui.ComposePrefs.setKeepHostSize(context, prevKeepHostSize)
            store.remove(host)
            existingHosts.forEach { store.save(it) }
        }
    }

    @Test fun needsUpdateBlocksAttachAndCopiesDraftToRealClipboard() {
        val transport = DeterministicTransport(
            presentHello = """{"gen":7,"hello":{"kinds":["lead.report"],"mode":"mirror","version":1},"kind":"hello","rev":0}""",
        )
        val connect = { HostConnection.withTransport(transport) }
        val stream = PresentStream(connect, sessionId, paneId, backoffMs = { 50 })
        val controller = PaneController(
            connect = connect, pane = pane, agent = false, openDeadlineMs = 5_000, backoffMs = { 50 }, stream = stream,
        )
        val drafts = ComposeDrafts()
        drafts.keep(paneId, sessionId, "deploy --dry-run")

        ActivityScenario.launch(androidx.activity.ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    MaterialTheme(colorScheme = darkColorScheme()) {
                        TerminalScreen("dev-pane", controller, subtitle = "Mac", stream = stream,
                            drafts = drafts, draftPane = paneId, draftSession = sessionId)
                    }
                }
            }
            waitUntil(what = "NeedsUpdate") { controller.state.value == PaneController.Phase.NeedsUpdate }
            assertTrue("без attach до согласия asks.only", transport.attaches.isEmpty())
            composeRule.onNodeWithTag("phase").assertIsDisplayed()
            composeRule.onNodeWithTag("copy-draft").performClick()
            var copiedText = ""
            instrumentation.runOnMainSync {
                val cm = context.getSystemService(ClipboardManager::class.java)
                copiedText = cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
            }
            assertEquals("deploy --dry-run", copiedText)
        }
    }
}
