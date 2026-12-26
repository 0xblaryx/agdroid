package dev.agdroid.device

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.viewinterop.AndroidView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.termux.terminal.RemotePty
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import dev.agdroid.core.ActionReply
import dev.agdroid.core.CatalogEndpoint
import dev.agdroid.core.CatalogPane
import dev.agdroid.core.CatalogSession
import dev.agdroid.core.PageOrigin
import dev.agdroid.core.PageSource
import dev.agdroid.core.PaneEligibility
import dev.agdroid.core.PresentationPage
import dev.agdroid.ssh.PageServeClient
import dev.agdroid.ssh.PaneController
import dev.agdroid.ssh.PresentStream
import dev.agdroid.ui.AskDialog
import dev.agdroid.ui.CustomCommandsMenuControl
import dev.agdroid.ui.PageWeb
import dev.agdroid.ui.PaneOverlay
import dev.agdroid.ui.PaneSwitcher
import dev.agdroid.ui.TerminalChrome
import dev.agdroid.ui.askSideLabel
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Проверка на настоящем Android WebView + Compose без мака и фиксированных пауз:
 * - реальные свайпы в обе стороны по WebView в середине прокрутки и на границах;
 * - вложенные горизонтально прокручиваемые `<pre>` и `<table>`;
 * - приоритет переключения половин над историей WebView и обратный fallback;
 * - игнорирование краёв системы, вертикального свайпа, щипка и отмены;
 * - перехват только верхним слоем (включая экраны ошибки и загрузки) без click-through, байтов PTY и resize;
 * - модальный AskDialog с подписью стороны, скрытым переключателем половин и различением неотвеченного/отправленного вопроса;
 * - выключение и повторная проверка команд при устаревшем каталоге или видимой странице (но не скрытой).
 */
@RunWith(AndroidJUnit4::class)
class PageSwipeAndSplitFallbackDeviceTest {
    @get:Rule val rule = createComposeRule()
    private val inst = InstrumentationRegistry.getInstrumentation()

    private fun findWebView(v: View): WebView? = v as? WebView
        ?: (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { findWebView(g.getChildAt(it)) } }

    private fun evalInt(web: WebView, expr: String): Int? {
        val out = AtomicReference<String?>(null)
        val done = java.util.concurrent.CountDownLatch(1)
        inst.runOnMainSync {
            web.evaluateJavascript(expr) {
                out.set(it)
                done.countDown()
            }
        }
        assertTrue("JS evaluation timed out: $expr", done.await(5, java.util.concurrent.TimeUnit.SECONDS))
        return out.get()?.trim()?.removeSurrounding("\"")?.toDoubleOrNull()?.toInt()
    }

    private fun evalString(web: WebView, expr: String): String {
        val out = AtomicReference<String>("")
        val done = java.util.concurrent.CountDownLatch(1)
        inst.runOnMainSync {
            web.evaluateJavascript(expr) {
                out.set(it?.trim()?.removeSurrounding("\"").orEmpty())
                done.countDown()
            }
        }
        assertTrue("JS evaluation timed out: $expr", done.await(5, java.util.concurrent.TimeUnit.SECONDS))
        return out.get()
    }

    private fun waitPageReady(ready: () -> Boolean) {
        rule.waitUntil(10_000) {
            ready() && rule.onAllNodes(hasTestTag("page-loading")).fetchSemanticsNodes().isEmpty()
        }
    }

    private fun translationX(view: View): Float {
        var tx = 0f
        inst.runOnMainSync { tx = view.translationX }
        return tx
    }

    private fun touchEvent(
        downTime: Long,
        eventTime: Long,
        action: Int,
        x: Float,
        y: Float,
        secondX: Float? = null,
        secondY: Float? = null,
    ): MotionEvent {
        val count = if (secondX != null && secondY != null) 2 else 1
        val props = Array(count) { idx ->
            MotionEvent.PointerProperties().apply {
                id = idx
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }
        val coords = Array(count) { idx ->
            MotionEvent.PointerCoords().apply {
                this.x = if (idx == 0) x else secondX!!
                this.y = if (idx == 0) y else secondY!!
                pressure = 1f
                size = 1f
            }
        }
        return MotionEvent.obtain(
            downTime, eventTime, action, count, props, coords,
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
        )
    }

    /** Последовательный реальный жест через rootView с реальными TOUCHSCREEN/FINGER событиями (без фиксированных sleep). */
    private fun dispatchDrag(
        view: View,
        x0: Float,
        y0: Float,
        x1: Float,
        y1: Float,
        steps: Int = 14,
        stepMs: Long = 18L,
        cancel: Boolean = false,
        pinch: Boolean = false,
    ) {
        // Ждём завершения предыдущего 200-мс отката translationX, чтобы следующий жест начинался из состояния покоя
        rule.waitUntil(2_000) { translationX(view) == 0f }
        var root: View = view
        var offX = 0f
        var offY = 0f
        var jsEnabled = false
        inst.runOnMainSync {
            root = view.rootView ?: view
            val vLoc = IntArray(2)
            val rLoc = IntArray(2)
            view.getLocationInWindow(vLoc)
            root.getLocationInWindow(rLoc)
            offX = (vLoc[0] - rLoc[0]).toFloat()
            offY = (vLoc[1] - rLoc[1]).toFloat()
            jsEnabled = (view as? WebView)?.settings?.javaScriptEnabled == true
        }
        val sx0 = offX + x0
        val sy0 = offY + y0
        val sx1 = offX + x1
        val sy1 = offY + y1

        val t0 = SystemClock.uptimeMillis()
        inst.runOnMainSync {
            val ev = touchEvent(t0, t0, MotionEvent.ACTION_DOWN, sx0, sy0)
            root.dispatchTouchEvent(ev)
            ev.recycle()
        }
        // evaluateJavascript выполняется FIFO в рендерере Chromium: ответ гарантирует завершение DOM-пробы на ACTION_DOWN
        if (view is WebView && jsEnabled) evalInt(view, "1") else rule.waitForIdle()

        var secondDown = false
        for (i in 1..steps) {
            val t = t0 + i * stepMs
            val x = sx0 + (sx1 - sx0) * i / steps
            val y = sy0 + (sy1 - sy0) * i / steps
            inst.runOnMainSync {
                val ev = if (pinch && i == steps / 2) {
                    secondDown = true
                    touchEvent(t0, t, MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), x, y, x + 40f, y + 40f)
                } else if (secondDown) {
                    touchEvent(t0, t, MotionEvent.ACTION_MOVE, x, y, x + 40f, y + 40f)
                } else {
                    touchEvent(t0, t, MotionEvent.ACTION_MOVE, x, y)
                }
                root.dispatchTouchEvent(ev)
                ev.recycle()
            }
        }
        val endTime = t0 + (steps + 1) * stepMs
        inst.runOnMainSync {
            if (cancel) {
                val ev = if (secondDown) {
                    touchEvent(t0, endTime, MotionEvent.ACTION_CANCEL, sx1, sy1, sx1 + 40f, sy1 + 40f)
                } else {
                    touchEvent(t0, endTime, MotionEvent.ACTION_CANCEL, sx1, sy1)
                }
                root.dispatchTouchEvent(ev)
                ev.recycle()
            } else {
                if (secondDown) {
                    val up2 = touchEvent(t0, endTime, MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), sx1, sy1, sx1 + 40f, sy1 + 40f)
                    root.dispatchTouchEvent(up2)
                    up2.recycle()
                }
                val up = touchEvent(t0, endTime + 1L, MotionEvent.ACTION_UP, sx1, sy1)
                root.dispatchTouchEvent(up)
                up.recycle()
            }
        }
        rule.waitForIdle()
        // После отпускания или отмены 200-мс откат translationX должен дойти ровно до 0
        rule.waitUntil(2_000) { translationX(view) == 0f }
    }

    /** Локальный детерминированный поток презентации на пайпах: без SSH и без мака. */
    private class LocalPresentHarness(private val pane: String) : AutoCloseable {
        private val hostToPhoneOut = PipedOutputStream()
        private val hostToPhoneIn = PipedInputStream(hostToPhoneOut, 64 * 1024)
        private val phoneToHostOut = PipedOutputStream()
        private val phoneToHostIn = PipedInputStream(phoneToHostOut, 64 * 1024)
        val sent = CopyOnWriteArrayList<String>()
        private var rev = 1
        @Volatile private var closed = false
        private val reader = thread(name = "device-present-reader", isDaemon = true) {
            runCatching {
                phoneToHostIn.bufferedReader().useLines { lines ->
                    for (l in lines) {
                        if (closed) break
                        sent += l
                    }
                }
            }
        }

        val stream = PresentStream(
            connect = { error("local transport only") },
            session = "S-device",
            pane = pane,
            backoffMs = { 50 },
            openTransport = {
                object : PresentStream.Transport {
                    override val input = hostToPhoneIn
                    override val output = phoneToHostOut
                    override fun close() {
                        runCatching { hostToPhoneIn.close() }
                        runCatching { phoneToHostOut.close() }
                    }
                }
            },
        )

        fun startLive() {
            stream.start()
            sendRaw("""{"gen":7,"kind":"hello","rev":0,"hello":{"version":1,"kinds":["asks.only","status","lead.report","status.clear","page.accept","page.request","page.state","page.close","page.command","page.result"],"mode":"mirror"}}""")
            sendRaw("""{"gen":7,"kind":"snapshot","rev":${rev++}}""")
            stream.setLeading(true)
        }

        fun send(kind: String, body: String) = sendRaw("""{"gen":7,"kind":"$kind","rev":${rev++},$body}""")

        private fun sendRaw(line: String) {
            synchronized(hostToPhoneOut) {
                hostToPhoneOut.write((line + "\n").toByteArray())
                hostToPhoneOut.flush()
            }
        }

        override fun close() {
            closed = true
            stream.close()
            runCatching { hostToPhoneOut.close() }
            runCatching { phoneToHostIn.close() }
            reader.interrupt()
        }
    }

    @Test fun webViewSwipesBothDirectionsYieldMidScrollAndTriggerAtBoundaries() {
        var root: View? = null
        var loaded by mutableStateOf(false)
        val switches = CopyOnWriteArrayList<Int>()
        val wideHtml = """<!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
            <style>body{margin:0;padding:0}#wide{width:2400px;height:600px;background:linear-gradient(90deg,#223,#557)}</style>
            </head><body><div id="wide">wide content</div></body></html>"""
        val page = PresentationPage("dev-wide", "T", "wide.html", PageSource.File("/wide.html", null), javascript = true)
        rule.setContent {
            root = LocalView.current
            MaterialTheme(colorScheme = darkColorScheme()) {
                PageWeb(
                    page = page,
                    fetch = { PageServeClient.Response("text/html", wideHtml.toByteArray()) },
                    onLoad = { l, _ -> if (l.load == "loaded") loaded = true },
                    takesBack = true,
                    interactive = true,
                    swipeEnabled = true,
                    canSwitchPrev = true,
                    canSwitchNext = true,
                    onSwitchPane = { switches += it },
                )
            }
        }
        waitPageReady { loaded }
        val web = findWebView(root!!.rootView)!!
        rule.waitUntil(5_000) { (evalInt(web, "document.documentElement.scrollWidth") ?: 0) > web.width / 2 }

        // Середина прокрутки: оба направления должны уступать прокрутке страницы, не переключая панель
        inst.runOnMainSync { web.evaluateJavascript("window.scrollTo(400, 0)", null) }
        rule.waitUntil(5_000) { (evalInt(web, "Math.round(window.scrollX)") ?: 0) >= 350 }
        val w = web.width.toFloat()
        val y = web.height * 0.4f
        dispatchDrag(web, w * 0.25f, y, w * 0.85f, y)
        dispatchDrag(web, w * 0.80f, y, w * 0.20f, y)
        assertEquals("Mid-scroll drags must yield to WebView scrolling", emptyList<Int>(), switches.toList())

        // Левая граница (scrollX == 0): свайп вправо переключает на предыдущую половину (-1)
        inst.runOnMainSync { web.evaluateJavascript("window.scrollTo(0, 0)", null) }
        rule.waitUntil(5_000) { (evalInt(web, "Math.round(window.scrollX)") ?: -1) == 0 }
        dispatchDrag(web, w * 0.20f, y, w * 0.85f, y)
        rule.waitUntil(5_000) { switches.contains(-1) }
        assertEquals(listOf(-1), switches.toList())

        // Правая граница (scrollX == max): свайп влево переключает на следующую половину (+1)
        inst.runOnMainSync { web.evaluateJavascript("window.scrollTo(document.documentElement.scrollWidth, 0)", null) }
        rule.waitUntil(5_000) {
            val sx = evalInt(web, "Math.round(window.scrollX)") ?: 0
            val max = evalInt(web, "document.documentElement.scrollWidth - window.innerWidth") ?: 1000
            sx >= max - 2
        }
        dispatchDrag(web, w * 0.80f, y, w * 0.15f, y)
        rule.waitUntil(5_000) { switches.size == 2 }
        assertEquals(listOf(-1, 1), switches.toList())
    }

    @Test fun nestedPreAndTableScrollersYieldMidScrollAndTriggerAtBoundary() {
        var root: View? = null
        var loaded by mutableStateOf(false)
        val switches = CopyOnWriteArrayList<Int>()
        val nestedHtml = """<!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
            <style>
              html,body{margin:0;padding:0;width:100%;overflow-x:hidden}
              pre{margin:0;height:100px;overflow-x:auto;white-space:pre;background:#1e1e1e;color:#eee;font:16px monospace}
              .tbl{height:100px;overflow-x:auto;background:#262626}
              table{border-collapse:collapse;width:1800px}
              td{padding:12px 24px;border:1px solid #555;color:#eee}
              .fbox{height:100px;overflow:hidden}
              iframe{display:block;border:0;width:200%;height:200px;transform:scale(0.5);transform-origin:0 0}
              #shost{height:100px}
            </style></head><body>
            <pre id="code">${"0123456789ABCDEF ".repeat(40)}</pre>
            <div class="tbl" id="twrap"><table><tr>${(1..20).joinToString("") { "<td>Col $it value</td>" }}</tr></table></div>
            <div class="fbox"><iframe id="fr" srcdoc="<style>html,body{margin:0;overflow-x:hidden}.pad{height:100px}pre{margin:0;height:100px;overflow-x:auto;white-space:pre;font:16px monospace}</style><div class='pad'></div><pre id='fpre'>${"IFRAME_WIDE_CODE_".repeat(80)}</pre>"></iframe></div>
            <div id="shost"><p id="slotted" style="margin:0;width:1800px;height:100px;white-space:pre">SLOTTED_WIDE_CONTENT</p></div>
            <script>
              var s = document.getElementById('shost').attachShadow({mode:'open'});
              s.innerHTML = '<div id="sscroll" style="height:100px;overflow-x:auto"><slot></slot></div>';
            </script>
            </body></html>"""
        val page = PresentationPage("dev-nested", "T", "nested.html", PageSource.File("/nested.html", null), javascript = true)
        rule.setContent {
            root = LocalView.current
            MaterialTheme(colorScheme = darkColorScheme()) {
                PageWeb(
                    page = page,
                    fetch = { PageServeClient.Response("text/html", nestedHtml.toByteArray()) },
                    onLoad = { l, _ -> if (l.load == "loaded") loaded = true },
                    takesBack = true,
                    interactive = true,
                    swipeEnabled = true,
                    canSwitchPrev = true,
                    canSwitchNext = true,
                    onSwitchPane = { switches += it },
                )
            }
        }
        waitPageReady { loaded }
        val web = findWebView(root!!.rootView)!!
        rule.waitUntil(5_000) { (evalInt(web, "document.getElementById('code').scrollWidth") ?: 0) > 600 }

        val w = web.width.toFloat()
        val density = web.resources.displayMetrics.density
        // Координаты: <pre> (0..100), .tbl (100..200), нижняя половина scaled <iframe> (250..300), slotted shadow (300..400)
        val preY = 50f * density
        val tblY = 150f * density
        val iframeY = 275f * density
        val slotY = 350f * density

        // <pre> на левой границе (scrollLeft == 0): свайп влево уступает прокрутке <pre>, свайп вправо переключает панель (-1)
        dispatchDrag(web, w * 0.80f, preY, w * 0.15f, preY)
        assertEquals("Left drag inside <pre> at left edge must yield to <pre> scroll", emptyList<Int>(), switches.toList())

        inst.runOnMainSync { web.evaluateJavascript("document.getElementById('code').scrollLeft = 0", null) }
        rule.waitUntil(5_000) { (evalInt(web, "Math.round(document.getElementById('code').scrollLeft)") ?: -1) == 0 }
        dispatchDrag(web, w * 0.20f, preY, w * 0.85f, preY)
        rule.waitUntil(5_000) { switches.contains(-1) }
        assertEquals(listOf(-1), switches.toList())

        // Прокручиваемая обёртка <table> на правой границе: свайп вправо уступает ей, свайп влево переключает (+1)
        inst.runOnMainSync {
            web.evaluateJavascript("var t=document.getElementById('twrap'); t.scrollLeft = t.scrollWidth;", null)
        }
        rule.waitUntil(5_000) {
            val sl = evalInt(web, "Math.round(document.getElementById('twrap').scrollLeft)") ?: 0
            val max = evalInt(web, "document.getElementById('twrap').scrollWidth - document.getElementById('twrap').clientWidth") ?: 1000
            sl >= max - 2
        }
        dispatchDrag(web, w * 0.20f, tblY, w * 0.85f, tblY)
        assertEquals("Right drag inside <table> at right edge must yield to table scroll", listOf(-1), switches.toList())

        inst.runOnMainSync {
            web.evaluateJavascript("var t=document.getElementById('twrap'); t.scrollLeft = t.scrollWidth;", null)
        }
        rule.waitUntil(5_000) {
            val sl = evalInt(web, "Math.round(document.getElementById('twrap').scrollLeft)") ?: 0
            val max = evalInt(web, "document.getElementById('twrap').scrollWidth - document.getElementById('twrap').clientWidth") ?: 1000
            sl >= max - 2
        }
        dispatchDrag(web, w * 0.80f, tblY, w * 0.15f, tblY)
        rule.waitUntil(5_000) { switches.size == 2 }
        assertEquals(listOf(-1, 1), switches.toList())

        // Внутри scaled same-origin <iframe> (нижняя половина с <pre>): свайп влево уступает прокрутке внутри iframe!
        rule.waitUntil(5_000) {
            (evalInt(web, "(document.getElementById('fr').contentDocument && document.getElementById('fr').contentDocument.getElementById('fpre') && document.getElementById('fr').contentDocument.getElementById('fpre').scrollWidth) || 0") ?: 0) > 600
        }
        dispatchDrag(web, w * 0.80f, iframeY, w * 0.15f, iframeY)
        assertEquals("Left drag inside scaled iframe <pre> must yield to iframe scroll", listOf(-1, 1), switches.toList())

        // Слотированный контент внутри shadow DOM scroll-контейнера: свайп влево уступает прокрутке обёртки <slot>!
        rule.waitUntil(5_000) {
            (evalInt(web, "(document.getElementById('shost').shadowRoot && document.getElementById('shost').shadowRoot.getElementById('sscroll') && document.getElementById('shost').shadowRoot.getElementById('sscroll').scrollWidth) || 0") ?: 0) > 600
        }
        dispatchDrag(web, w * 0.80f, slotY, w * 0.15f, slotY)
        assertEquals("Left drag on slotted content must yield to shadow scroll container", listOf(-1, 1), switches.toList())
    }

    @Test fun siblingSwitchPreferredOverHistoryAndHistoryUsedWhenNoSibling() {
        var root: View? = null
        var loadedPath by mutableStateOf("")
        var canPrev by mutableStateOf(true)
        var canNext by mutableStateOf(false)
        val switches = CopyOnWriteArrayList<Int>()
        val pages = mapOf(
            "/p1.html" to "<!doctype html><html><head><meta name='viewport' content='width=device-width,initial-scale=1'></head><body><h1 id='h'>PAGE1</h1><a id='go2' href='/p2.html'>go2</a></body></html>",
            "/p2.html" to "<!doctype html><html><head><meta name='viewport' content='width=device-width,initial-scale=1'></head><body><h1 id='h'>PAGE2</h1><a id='go3' href='/p3.html'>go3</a></body></html>",
            "/p3.html" to "<!doctype html><html><head><meta name='viewport' content='width=device-width,initial-scale=1'></head><body><h1 id='h'>PAGE3</h1></body></html>",
        )
        val page = PresentationPage("dev-hist", "T", "p1.html", PageSource.File("/p1.html", null), javascript = true)
        rule.setContent {
            root = LocalView.current
            MaterialTheme(colorScheme = darkColorScheme()) {
                PageWeb(
                    page = page,
                    fetch = { path -> PageServeClient.Response("text/html", (pages[path] ?: error("404 $path")).toByteArray()) },
                    onLoad = { l, addr -> if (l.load == "loaded" && addr != null) loadedPath = addr },
                    takesBack = true,
                    interactive = true,
                    swipeEnabled = true,
                    canSwitchPrev = canPrev,
                    canSwitchNext = canNext,
                    onSwitchPane = { switches += it },
                )
            }
        }
        waitPageReady { loadedPath == "/p1.html" }
        val web = findWebView(root!!.rootView)!!
        // Навигация через loadUrl создаёт полноценные записи истории (без Chromium History Manipulation Intervention на программный click())
        inst.runOnMainSync { web.loadUrl(PageOrigin.url(page.page, "/p2.html")) }
        waitPageReady { loadedPath == "/p2.html" }
        inst.runOnMainSync { web.loadUrl(PageOrigin.url(page.page, "/p3.html")) }
        waitPageReady { loadedPath == "/p3.html" }
        inst.runOnMainSync { web.goBack() }
        waitPageReady { loadedPath == "/p2.html" }
        assertEquals("PAGE2", evalString(web, "document.getElementById('h').textContent"))

        val w = web.width.toFloat()
        val y = web.height * 0.5f

        // Есть левый сосед, нет правого: вправо переключает соседа (-1, остаёмся на p2), влево листает историю вперёд на p3
        dispatchDrag(web, w * 0.20f, y, w * 0.85f, y)
        rule.waitUntil(5_000) { switches == listOf(-1) }
        assertEquals("/p2.html", loadedPath)

        dispatchDrag(web, w * 0.80f, y, w * 0.15f, y)
        waitPageReady { loadedPath == "/p3.html" }
        assertEquals("PAGE3", evalString(web, "document.getElementById('h').textContent"))

        // Теперь нет левого соседа, есть правый: вправо листает историю назад на p2, влево переключает соседа (+1)
        rule.runOnUiThread {
            canPrev = false
            canNext = true
        }
        rule.waitForIdle()
        dispatchDrag(web, w * 0.20f, y, w * 0.85f, y)
        waitPageReady { loadedPath == "/p2.html" }
        dispatchDrag(web, w * 0.80f, y, w * 0.15f, y)
        rule.waitUntil(5_000) { switches == listOf(-1, 1) }
    }

    @Test fun edgeExclusionVerticalDragPinchAndCancelAreIgnored() {
        var root: View? = null
        var loaded by mutableStateOf(false)
        val switches = CopyOnWriteArrayList<Int>()
        val simpleHtml = "<!doctype html><html><head><meta name='viewport' content='width=device-width,initial-scale=1'></head><body style='height:1500px'>body</body></html>"
        val page = PresentationPage("dev-ignore", "T", "simple.html", PageSource.File("/simple.html", null), javascript = true)
        rule.setContent {
            root = LocalView.current
            MaterialTheme(colorScheme = darkColorScheme()) {
                PageWeb(
                    page = page,
                    fetch = { PageServeClient.Response("text/html", simpleHtml.toByteArray()) },
                    onLoad = { l, _ -> if (l.load == "loaded") loaded = true },
                    takesBack = true,
                    interactive = true,
                    swipeEnabled = true,
                    canSwitchPrev = true,
                    canSwitchNext = true,
                    onSwitchPane = { switches += it },
                )
            }
        }
        waitPageReady { loaded }
        val web = findWebView(root!!.rootView)!!
        val w = web.width.toFloat()
        val y = web.height * 0.5f

        // Краевые зоны (левый и правый края < 20dp)
        dispatchDrag(web, 4f, y, w * 0.80f, y)
        dispatchDrag(web, w - 4f, y, w * 0.20f, y)
        // Вертикальный свайп
        dispatchDrag(web, w * 0.5f, web.height * 0.2f, w * 0.55f, web.height * 0.8f)
        // Двухпальцевый щипок и отмена
        dispatchDrag(web, w * 0.20f, y, w * 0.85f, y, pinch = true)
        dispatchDrag(web, w * 0.20f, y, w * 0.85f, y, cancel = true)

        assertEquals(emptyList<Int>(), switches.toList())
        assertEquals(0f, translationX(web))
    }

    @Test fun topLayerErrorAndLoadingBlockClickThroughPtyBytesAndResize() {
        val written = CopyOnWriteArrayList<String>()
        val resizes = AtomicInteger(0)
        val switches = CopyOnWriteArrayList<Int>()
        val pty = object : RemotePty {
            override fun start(columns: Int, rows: Int, sink: RemotePty.Sink) {}
            override fun write(data: ByteArray, offset: Int, count: Int) { written += String(data, offset, count) }
            override fun resize(columns: Int, rows: Int) { resizes.incrementAndGet() }
            override fun close() {}
        }
        @Suppress("UNCHECKED_CAST")
        fun <T> stub(type: Class<T>): T = Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, m, args ->
            when (m.returnType) {
                java.lang.Boolean.TYPE -> false
                java.lang.Float.TYPE -> args!![0]
                else -> null
            }
        } as T

        val failingPage = PresentationPage("dev-err", "T", "err.html", PageSource.Document("/missing.html"), javascript = false)
        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                TerminalChrome(
                    title = "term",
                    phase = PaneController.Phase.Live,
                    ctrl = false,
                    onTakeBack = {},
                    onKey = { written += "key:${it.label}" },
                    onCtrl = {},
                    covered = true,
                    overlay = {
                        PageWeb(
                            page = failingPage,
                            fetch = { throw IllegalStateException("offline") },
                            takesBack = true,
                            interactive = true,
                            swipeEnabled = true,
                            canSwitchPrev = true,
                            canSwitchNext = true,
                            onSwitchPane = { switches += it },
                        )
                    },
                ) { mod ->
                    AndroidView(modifier = mod.testTag("terminal"), factory = { ctx ->
                        TerminalView(ctx, null).apply {
                            setTextSize(28)
                            setTerminalViewClient(stub(TerminalViewClient::class.java))
                            attachSession(TerminalSession(pty, 500, stub(TerminalSessionClient::class.java)))
                        }
                    })
                }
            }
        }
        rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("page-error")).fetchSemanticsNodes().isNotEmpty() }
        val initialResizes = resizes.get()

        // Нажатия и боковые свайпы по экрану ошибки работают на верхнем слое, не проваливаются в терминал и не меняют размер PTY
        rule.onNodeWithTag("page-error").performTouchInput {
            down(Offset(width * 0.5f, height * 0.15f))
            up()
        }
        rule.onNodeWithTag("page-error").performTouchInput {
            swipeRight(startX = width * 0.2f, endX = width * 0.85f)
        }
        rule.onNodeWithTag("page-error").performTouchInput {
            swipeLeft(startX = width * 0.85f, endX = width * 0.2f)
        }
        rule.waitUntil(5_000) { switches.size == 2 }
        assertEquals(listOf(-1, 1), switches.toList())
        assertEquals("Covering error surface must not leak bytes to PTY", emptyList<String>(), written.toList())
        assertEquals("Covering error surface must not resize PTY", initialResizes, resizes.get())
    }

    @Test fun askDialogHiddenSplitSwitchSeparatesUnansweredAndSentAsks() {
        val paneA = "11111111-1111-1111-1111-111111111111"
        val paneB = "22222222-2222-2222-2222-222222222222"
        val end = CatalogEndpoint("/zmx", "/tmp")
        val split = CatalogSession("S-device", "split", axis = "vertical", panes = listOf(CatalogPane(paneA, "a", end), CatalogPane(paneB, "b", end)))
        val switchedTo = CopyOnWriteArrayList<String>()

        LocalPresentHarness(paneA).use { h ->
            h.startLive()
            rule.waitUntil(5_000) { h.sent.any { it.contains("lead.report") && it.contains(paneA) } }
            rule.setContent {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    AskDialog(
                        stream = h.stream,
                        side = askSideLabel(split, paneA),
                        splitSwitch = { prepare ->
                            PaneSwitcher(split, paneA) { target ->
                                prepare()
                                switchedTo += target
                            }
                        },
                    )
                }
            }

            // Неотвеченный вопрос: отображаются подпись стороны и скрытый переключатель, переход шлёт lead.report([]) -> ask.rejected
            h.send("ask.request", """"ask":{"id":"DEV1","owner":7,"offer":1,"title":"Proceed?","buttons":[{"id":"yes","label":"Yes"}],"defaultID":"yes","pane":"$paneA"}""")
            rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("ask-split-switch")).fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithTag("ask-side").assertExists()
            rule.onNodeWithTag("pane-switch:1").performClick()
            rule.waitUntil(5_000) { h.sent.any { it.contains("ask.rejected") && it.contains("DEV1") } }
            assertEquals(listOf(paneB), switchedTo.toList())

            // Уже отправленный вопрос: переход шлёт ask.resolve и lead.report([]), но НЕ ask.rejected
            h.stream.setLeading(true)
            rule.waitUntil(5_000) { h.sent.count { it.contains("lead.report") && it.contains(paneA) } >= 2 }
            h.send("ask.request", """"ask":{"id":"DEV2","owner":7,"offer":2,"title":"Ship?","buttons":[{"id":"go","label":"Go"}],"defaultID":"go","pane":"$paneA"}""")
            rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("ask:go")).fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithTag("ask:go").performClick()
            rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("ask-sent")).fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithTag("pane-switch:1").performClick()
            rule.waitUntil(5_000) { h.sent.any { it.contains("ask.resolve") && it.contains("DEV2") } }
            rule.waitUntil(5_000) { h.sent.count { it.contains("lead.report") && it.contains("\"leaders\":[]") } >= 2 }
            assertTrue(h.sent.none { it.contains("ask.rejected") && it.contains("DEV2") })
        }
    }

    @Test fun commandsDisabledWhenStaleOrVisiblyCoveredEnabledWhenHiddenAndRecheckedAtDispatch() {
        val paneA = "11111111-1111-1111-1111-111111111111"
        val pageId = "6AC1F12D-6865-4A48-9E7D-51A055FFBBC1"
        var windowFresh by mutableStateOf(true)
        var dispatchFresh = true
        val requests = CopyOnWriteArrayList<Pair<List<String>, List<String>>>()

        LocalPresentHarness(paneA).use { h ->
            h.startLive()
            rule.waitUntil(5_000) { h.sent.any { it.contains("lead.report") && it.contains(paneA) } }
            rule.setContent {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    val pages by h.stream.pages.shown.collectAsState()
                    val visibleCover = pages.any { !it.state.hidden }
                    val enabled = PaneEligibility.customCommands(
                        live = true,
                        presenceOk = true,
                        windowFresh = windowFresh,
                        visiblePageCovering = visibleCover,
                    )
                    Box(Modifier.fillMaxSize()) {
                        CustomCommandsMenuControl(
                            hostName = "mac",
                            runArguments = { listOf("keymap", "run", "--window", "W1", "--target", "S-device") },
                            enabled = enabled,
                            canDispatch = {
                                dispatchFresh && PaneEligibility.customCommands(
                                    live = true,
                                    presenceOk = true,
                                    windowFresh = windowFresh,
                                    visiblePageCovering = h.stream.pages.hasCovering,
                                )
                            },
                            onRequest = { args, ops, done ->
                                requests += args to ops
                                if (args == listOf("keymap", "list")) {
                                    done(ActionReply.Ok(buildJsonObject {
                                        put("keymap", buildJsonObject {
                                            put("commands", buildJsonArray {
                                                add(buildJsonObject { put("name", JsonPrimitive("lint")) })
                                            })
                                        })
                                    }))
                                } else done(ActionReply.Ok(null))
                            },
                        )
                        PaneOverlay(h.stream.pages)
                    }
                }
            }

            // Видимая страница перекрывает экран -> команды выключены
            h.send("page.request", """"page":{"page":"$pageId","offer":1,"token":"T","identity":"doc.html","javascript":false,"navigation":false,"pane":"$paneA","source":{"url":{"_0":"about:blank"}}}""")
            rule.waitUntil(5_000) { h.stream.pages.hasCovering }
            rule.onNodeWithTag("terminal-more").assertIsNotEnabled()

            // Скрытая страница не считается перекрывающей -> команды снова активны
            h.send("page.command", """"page":{"page":"$pageId","seq":1,"action":"hide"}""")
            rule.waitUntil(5_000) { !h.stream.pages.hasCovering }
            rule.onNodeWithTag("terminal-more").assertIsEnabled()

            // Устаревший каталог окна выключает команды
            windowFresh = false
            rule.waitForIdle()
            rule.onNodeWithTag("terminal-more").assertIsNotEnabled()
            windowFresh = true
            rule.waitForIdle()

            // Повторная проверка в момент отправки блокирует запуск, если состояние устарело перед кликом
            rule.onNodeWithTag("terminal-more").performClick()
            rule.onNodeWithTag("custom-commands-open").performClick()
            rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("custom-command:lint")).fetchSemanticsNodes().isNotEmpty() }
            assertEquals(1, requests.size)
            dispatchFresh = false
            rule.onNodeWithTag("custom-command:lint").performClick()
            rule.waitForIdle()
            assertEquals("Stale dispatch-time check must not send keymap run", 1, requests.size)
        }
    }
}
