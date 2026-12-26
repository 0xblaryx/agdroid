package dev.agdroid.device

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.SystemClock
import android.view.Choreographer
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.webkit.WebViewFeature
import dev.agdroid.R
import dev.agdroid.core.CatalogPane
import dev.agdroid.core.CatalogPanel
import dev.agdroid.core.CatalogSession
import dev.agdroid.core.CatalogSnapshot
import dev.agdroid.core.CatalogStatus
import dev.agdroid.core.MacFeed
import dev.agdroid.core.PageSource
import dev.agdroid.core.PresentationPage
import dev.agdroid.core.SessionRow
import dev.agdroid.core.UiText
import dev.agdroid.ssh.CatalogStream
import dev.agdroid.ssh.PageLink
import dev.agdroid.ssh.PageServeClient
import dev.agdroid.ui.SessionsScreen
import dev.agdroid.ui.SessionsShown
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Проверка `PanelDock` на настоящем Android WebView и Compose: три вида ошибок с точными счётчиками команд,
 * инертность WebView к касаниям/фокусу/мосту во время переподключения и восстановление без утечки старых ответов,
 * и пригодная для прокрутки высота списка сессий в альбомной ориентации.
 */
@RunWith(AndroidJUnit4::class)
class PanelDockErrorStatesDeviceTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val pane = listOf(CatalogPane("P", "agterm-1"))
    private val baseSession = CatalogSession("S0", "Build", status = CatalogStatus("active"), panes = pane)

    @Before fun enablePanels() {
        SessionsShown.setSidebarPanels(rule.activity, true)
    }

    private class FakePageLink(
        initial: Phase,
        session: String = "WIN-1",
        private val onFetch: (String) -> PageServeClient.Response = { PageServeClient.Response("text/html", "<html><body>ok</body></html>".toByteArray()) },
        private val onBridge: (String) -> String = { """{"ok":true}""" },
    ) : PageLink({ error("unused") }, session) {
        val flow = MutableStateFlow(initial)
        override val state: StateFlow<Phase> get() = flow
        override fun start() {}
        override fun fetch(path: String, timeoutMs: Long) = onFetch(path)
        override fun isLive(token: String) = (flow.value as? Phase.Live)?.page?.token == token
        override fun bridge(request: String) = onBridge(request)
        override fun bridge(request: String, expectedToken: String?): String {
            val live = flow.value as? Phase.Live
            if (live == null || (expectedToken != null && live.page.token != expectedToken)) {
                throw PageServeClient.Failed("channel closed")
            }
            return onBridge(request)
        }
        override fun close() {}
    }

    private fun findWebView(): WebView? {
        var found: WebView? = null
        rule.runOnUiThread {
            fun walk(v: View): WebView? = v as? WebView
                ?: (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { walk(g.getChildAt(it)) } }
            found = walk(rule.activity.window.decorView)
        }
        return found
    }

    private fun evalJs(webView: WebView, script: String): String {
        val latch = CountDownLatch(1)
        val out = AtomicReference("")
        rule.runOnUiThread {
            webView.evaluateJavascript(script) { value ->
                out.set(value.orEmpty())
                latch.countDown()
            }
        }
        assertTrue("JS evaluation timed out", latch.await(10, TimeUnit.SECONDS))
        return runCatching { (Json.parseToJsonElement(out.get()) as JsonPrimitive).content }.getOrElse { out.get() }
    }

    private fun waitTag(tag: String, timeoutMs: Long = 10_000) {
        rule.waitUntil(timeoutMs) { rule.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun waitGone(tag: String, timeoutMs: Long = 10_000) {
        rule.waitUntil(timeoutMs) { rule.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isEmpty() }
    }

    private fun awaitVisualFrame(webView: WebView) {
        val painted = CountDownLatch(1)
        rule.runOnUiThread {
            webView.postVisualStateCallback(1L, object : WebView.VisualStateCallback() {
                override fun onComplete(requestId: Long) { painted.countDown() }
            })
        }
        assertTrue("WebView visual frame timed out", painted.await(10, TimeUnit.SECONDS))
    }

    private fun obtainFingerEvent(downTime: Long, eventTime: Long, action: Int, x: Float, y: Float): MotionEvent {
        val props = arrayOf(MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_FINGER
        })
        val coords = arrayOf(MotionEvent.PointerCoords().apply {
            this.x = x
            this.y = y
            pressure = 1f
            size = 1f
        })
        return MotionEvent.obtain(
            downTime, eventTime, action,
            1, props, coords,
            0, 0, 1f, 1f, 0, 0,
            InputDevice.SOURCE_TOUCHSCREEN, 0,
        )
    }

    private fun awaitNextFrame() {
        val next = CountDownLatch(1)
        rule.runOnUiThread { Choreographer.getInstance().postFrameCallback { next.countDown() } }
        assertTrue("Choreographer frame timed out", next.await(10, TimeUnit.SECONDS))
    }

    private data class TapOutcome(val downHandled: Boolean, val upHandled: Boolean, val x: Float, val y: Float)

    /**
     * Настоящее пальцевое касание (SOURCE_TOUCHSCREEN + TOOL_TYPE_FINGER + реальный uptimeMillis, DOWN и UP в соседних кадрах)
     * через DecorView: проходит через Compose-слои (включая page-inert), AndroidView, GuardedWebView и Chromium WebView 145.
     */
    private fun tapWebViewThroughWindow(webView: WebView): TapOutcome {
        var cx = 0f
        var cy = 0f
        var w = 0
        var h = 0
        var downTime = 0L
        var downHandled = false
        rule.runOnUiThread {
            val loc = IntArray(2)
            webView.getLocationInWindow(loc)
            w = webView.width
            h = webView.height
            cx = loc[0] + w / 2f
            cy = loc[1] + h / 2f
            downTime = SystemClock.uptimeMillis()
            val down = obtainFingerEvent(downTime, downTime, MotionEvent.ACTION_DOWN, cx, cy)
            downHandled = rule.activity.window.decorView.dispatchTouchEvent(down)
            down.recycle()
        }
        assertTrue("WebView must have non-zero size before tap (got ${w}x${h})", w > 0 && h > 0)
        awaitNextFrame()
        var upHandled = false
        rule.runOnUiThread {
            val upTime = maxOf(SystemClock.uptimeMillis(), downTime + 16L)
            val up = obtainFingerEvent(downTime, upTime, MotionEvent.ACTION_UP, cx, cy)
            upHandled = rule.activity.window.decorView.dispatchTouchEvent(up)
            up.recycle()
        }
        return TapOutcome(downHandled, upHandled, cx, cy)
    }

    private fun awaitTapIncrement(web: WebView, before: Int, phase: String, tap: TapOutcome): Int {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < deadline) {
            val now = evalJs(web, "String(window.taps)").toIntOrNull() ?: 0
            if (now > before) return now
            rule.waitForIdle()
        }
        var viewInfo = ""
        rule.runOnUiThread {
            val locW = IntArray(2).also { web.getLocationInWindow(it) }
            val locS = IntArray(2).also { web.getLocationOnScreen(it) }
            val d = rule.activity.window.decorView
            viewInfo = "enabled=${web.isEnabled} focusable=${web.isFocusable} winFocus=${web.hasWindowFocus()} " +
                "web=${web.width}x${web.height} winLoc=(${locW[0]},${locW[1]}) scrLoc=(${locS[0]},${locS[1]}) decor=${d.width}x${d.height}"
        }
        val dom = evalJs(
            web,
            "JSON.stringify({ready:document.readyState,taps:window.taps,pointers:window.pointers," +
                "rect:document.getElementById('tap')?.getBoundingClientRect()," +
                "hit:document.elementFromPoint(window.innerWidth/2,window.innerHeight/2)?.id})",
        )
        throw AssertionError("tap did not reach #tap ($phase): before=$before tap=$tap $viewInfo dom=$dom")
    }

    // 1. Ошибка загрузки содержимого в настоящем WebView: «Обновить» шлёт ровно 1 команду reload на мак с (window, page)
    @Test fun failedPageContentReloadSendsSingleMacPanelReloadCommand() {
        var failFetch = true
        var reloadRev by mutableIntStateOf(0)
        val commands = CopyOnWriteArrayList<Triple<String, String, String>>()
        val attaches = CopyOnWriteArrayList<String>()
        val page = PresentationPage("P-1", "T-1", "panel.html", PageSource.File("/p/panel.html", "/p"), javascript = true)

        rule.setContent {
            val snap = CatalogSnapshot("e", 1, panel = CatalogPanel("P-1", "Deploys", 220, reload = reloadRev))
            val windows = listOf(MacFeed.Window("WIN-1", "Work") to snap)
            MaterialTheme(colorScheme = darkColorScheme()) {
                SessionsScreen(
                    "mac",
                    CatalogStream.State(CatalogStream.Status.Live, listOf(SessionRow.Header("QA"), SessionRow.Item(baseSession, "QA", "WIN-1", 0)),
                        fresh = true, windows = windows),
                    onOpen = {}, onRetry = {}, onForget = {},
                    panelLink = { tab ->
                        attaches += "${tab.window}/${tab.panel.page}"
                        FakePageLink(
                            PageLink.Phase.Live(page),
                            tab.window,
                            onFetch = {
                                if (failFetch) throw PageServeClient.Failed("missing panel.html")
                                PageServeClient.Response("text/html", "<html><body><p id='ok'>reloaded</p></body></html>".toByteArray())
                            },
                        )
                    },
                    onPanelCommand = { verb, tab -> commands += Triple(verb, tab.window, tab.panel.page) },
                    initialPanelFolded = false,
                )
            }
        }

        waitTag("page-error")
        waitTag("page-error-reload")
        rule.onNodeWithTag("page-error-reload").assertIsEnabled().performClick()
        rule.waitForIdle()
        assertEquals(listOf(Triple("reload", "WIN-1", "P-1")), commands.toList())
        assertEquals(listOf("WIN-1/P-1"), attaches.toList())

        // мак перезагрузил панель и увеличил reload -> страница переоткрывается и грузится чисто
        failFetch = false
        reloadRev = 1
        waitGone("page-error")
        rule.waitUntil(10_000) {
            val w = findWebView() ?: return@waitUntil false
            evalJs(w, "document.getElementById('ok')?.textContent || ''") == "reloaded"
        }
        assertEquals(1, commands.size)
        assertEquals(1, attaches.size)
    }

    // 2. Ошибка локального захвата: «Повторить» перезапускает PageLink локально, 0 команд reload на мак
    @Test fun failedAttachRetriesLocallyWithZeroMacReloadCommands() {
        val commands = CopyOnWriteArrayList<Triple<String, String, String>>()
        val attaches = CopyOnWriteArrayList<String>()
        val page = PresentationPage("P-1", "T-2", "panel.html", PageSource.File("/p/panel.html", "/p"), javascript = true)

        rule.setContent {
            val snap = CatalogSnapshot("e", 1, panel = CatalogPanel("P-1", "Deploys", 220))
            val windows = listOf(MacFeed.Window("WIN-1", "Work") to snap)
            MaterialTheme(colorScheme = darkColorScheme()) {
                SessionsScreen(
                    "mac",
                    CatalogStream.State(CatalogStream.Status.Live, listOf(SessionRow.Header("QA"), SessionRow.Item(baseSession, "QA", "WIN-1", 0)),
                        fresh = true, windows = windows),
                    onOpen = {}, onRetry = {}, onForget = {},
                    panelLink = { tab ->
                        attaches += "${tab.window}/${tab.panel.page}"
                        val phase = if (attaches.size == 1) PageLink.Phase.Failed(UiText.raw("attach refused")) else PageLink.Phase.Live(page)
                        FakePageLink(
                            phase, tab.window,
                            onFetch = { PageServeClient.Response("text/html", "<html><body><p id='ok'>attached</p></body></html>".toByteArray()) },
                        )
                    },
                    onPanelCommand = { verb, tab -> commands += Triple(verb, tab.window, tab.panel.page) },
                    initialPanelFolded = false,
                )
            }
        }

        waitTag("panel-attach-error")
        rule.onNodeWithText("attach refused").assertIsDisplayed()
        rule.onNodeWithTag("page-error").assertDoesNotExist()
        rule.onNodeWithTag("panel-catalog-error").assertDoesNotExist()
        assertEquals(1, attaches.size)
        assertEquals(0, commands.size)

        rule.onNodeWithTag("panel-retry").performClick()
        waitGone("panel-attach-error")
        rule.waitUntil(10_000) {
            val w = findWebView() ?: return@waitUntil false
            evalJs(w, "document.getElementById('ok')?.textContent || ''") == "attached"
        }
        assertEquals(2, attaches.size)
        assertEquals(0, commands.size)
    }

    // 3. Ошибка панели из каталога: пояснение без повтора захвата и без перезагрузки мака
    @Test fun catalogPanelErrorExplainsWithoutAttachOrReload() {
        val commands = CopyOnWriteArrayList<Triple<String, String, String>>()
        val attaches = CopyOnWriteArrayList<String>()

        rule.setContent {
            val snap = CatalogSnapshot("e", 1, panel = CatalogPanel("P-1", "Deploys", 220, error = "file is unreadable"))
            val windows = listOf(MacFeed.Window("WIN-1", "Work") to snap)
            MaterialTheme(colorScheme = darkColorScheme()) {
                SessionsScreen(
                    "mac",
                    CatalogStream.State(CatalogStream.Status.Live, listOf(SessionRow.Header("QA"), SessionRow.Item(baseSession, "QA", "WIN-1", 0)),
                        fresh = true, windows = windows),
                    onOpen = {}, onRetry = {}, onForget = {},
                    panelLink = { tab -> attaches += tab.panel.page; FakePageLink(PageLink.Phase.Opening, tab.window) },
                    onPanelCommand = { verb, tab -> commands += Triple(verb, tab.window, tab.panel.page) },
                    initialPanelFolded = false,
                )
            }
        }

        waitTag("panel-catalog-error")
        rule.onNodeWithText(rule.activity.getString(R.string.panel_unavailable)).assertIsDisplayed()
        rule.onNodeWithText("file is unreadable").assertIsDisplayed()
        rule.onNodeWithTag("panel-retry").assertDoesNotExist()
        rule.onNodeWithTag("page-error-reload").assertDoesNotExist()
        rule.onNodeWithTag("page-web").assertDoesNotExist()
        rule.onNodeWithTag("panel-menu").performClick()
        rule.onNodeWithTag("panel-reload").assertIsNotEnabled()
        assertEquals(0, attaches.size)
        assertEquals(0, commands.size)
    }

    // 4. Во время переподключения настоящий WebView не принимает касания, клавиши, фокус и запросы моста, не пропускает
    //    устаревший ответ в полёте и чисто восстанавливается при возврате в Live
    @Test fun reconnectingWebViewIsInertToTapsFocusAndBridgeAndRecoversCleanly() {
        assumeTrue(WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER))
        val page = PresentationPage("P-BRIDGE", "T-1", "bridge.html", PageSource.File("/p/bridge.html", "/p"), javascript = true)
        val html = """<!doctype html><html><head><style>
            html,body{margin:0;padding:0;width:100%;min-height:300px}
            #tap{display:block;width:100%;height:300px;min-height:300px;border:0;margin:0;padding:0}
            </style></head><body>
            <button id="tap" type="button">tap</button>
            <script>
            window.taps = 0;
            window.pointers = 0;
            window.keys = 0;
            window.replies = [];
            window.errors = [];
            document.getElementById('tap').addEventListener('pointerdown', () => { window.pointers++; });
            document.getElementById('tap').addEventListener('click', () => { window.taps++; });
            window.addEventListener('keydown', () => { window.keys++; });
            window.sendBridge = (tag) => agterm.request('session.notify', {args: {tag}})
                .then((r) => { window.replies.push(r.text); }, (e) => { window.errors.push(tag + ':' + e.message); });
            </script></body></html>"""

        val bridgeSeen = CopyOnWriteArrayList<String>()
        val inflightEntered = CountDownLatch(1)
        val releaseInflight = CountDownLatch(1)
        val inflightWorker = AtomicReference<Thread?>()
        lateinit var link: FakePageLink

        rule.setContent {
            val snap = CatalogSnapshot("e", 1, panel = CatalogPanel("P-BRIDGE", "Deploys", 220))
            val windows = listOf(MacFeed.Window("WIN-1", "Work") to snap)
            MaterialTheme(colorScheme = darkColorScheme()) {
                SessionsScreen(
                    "mac",
                    CatalogStream.State(CatalogStream.Status.Live, listOf(SessionRow.Header("QA"), SessionRow.Item(baseSession, "QA", "WIN-1", 0)),
                        fresh = true, windows = windows),
                    onOpen = {}, onRetry = {}, onForget = {},
                    panelLink = {
                        FakePageLink(
                            PageLink.Phase.Live(page), it.window,
                            onFetch = { PageServeClient.Response("text/html", html.toByteArray()) },
                            onBridge = { raw ->
                                val tag = (Json.parseToJsonElement(raw).jsonObject["args"]?.jsonObject?.get("tag") as? JsonPrimitive)?.content.orEmpty()
                                bridgeSeen += tag
                                if (tag == "inflight") {
                                    inflightWorker.set(Thread.currentThread())
                                    inflightEntered.countDown()
                                    releaseInflight.await(10, TimeUnit.SECONDS)
                                }
                                """{"ok":true,"result":{"text":"reply:$tag"}}"""
                            },
                        ).also { l -> link = l }
                    },
                    onPanelCommand = { _, _ -> },
                    initialPanelFolded = false,
                )
            }
        }

        rule.waitUntil(10_000) {
            val w = findWebView() ?: return@waitUntil false
            evalJs(w, "document.readyState + '|' + typeof window.sendBridge + '|' + (document.getElementById('tap')?.getBoundingClientRect().height >= 100)") == "complete|function|true"
        }
        val web = findWebView()!!
        awaitVisualFrame(web)

        // в Live настоящие касания и мост работают
        val initialTap = tapWebViewThroughWindow(web)
        val tapsBeforeReconnect = awaitTapIncrement(web, before = 0, phase = "initial-live", tap = initialTap)
        evalJs(web, "void window.sendBridge('before')")
        rule.waitUntil(10_000) { evalJs(web, "window.replies.join(',')") == "reply:before" }
        assertEquals(listOf("before"), bridgeSeen.toList())

        // запускаем запрос, который застрянет в полёте до обрыва
        evalJs(web, "void window.sendBridge('inflight')")
        assertTrue("in-flight bridge did not start", inflightEntered.await(10, TimeUnit.SECONDS))

        // обрыв: страница переходит в Reconnecting
        link.flow.value = PageLink.Phase.Reconnecting(page, UiText.of(R.string.link_dropped))
        waitTag("page-inert")
        waitTag("panel-reconnecting")

        // то же настоящее касание через окно, прямое касание в WebView, клавиши и фокус не доходят до страницы
        tapWebViewThroughWindow(web)
        var focusGranted = true
        var hasFocus = true
        var directTouchConsumed = false
        var keyDownConsumed = false
        var keyUpConsumed = false
        rule.runOnUiThread {
            val t = SystemClock.uptimeMillis()
            val down = obtainFingerEvent(t, t, MotionEvent.ACTION_DOWN, web.width / 2f, web.height / 2f)
            val up = obtainFingerEvent(t, t + 16, MotionEvent.ACTION_UP, web.width / 2f, web.height / 2f)
            directTouchConsumed = web.dispatchTouchEvent(down)
            web.dispatchTouchEvent(up)
            down.recycle(); up.recycle()
            keyDownConsumed = web.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A))
            keyUpConsumed = web.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A))
            focusGranted = web.requestFocus()
            hasFocus = web.hasFocus()
        }
        assertTrue(directTouchConsumed)
        assertTrue("инертный WebView должен гасить keydown", keyDownConsumed)
        assertTrue("инертный WebView должен гасить keyup", keyUpConsumed)
        assertFalse("инертный WebView не должен получать фокус", focusGranted)
        assertFalse("инертный WebView не должен держать фокус", hasFocus)
        assertEquals(tapsBeforeReconnect.toString(), evalJs(web, "String(window.taps)"))
        assertEquals("0", evalJs(web, "String(window.keys)"))

        // запрос моста во время переподключения блокируется на входе и не доходит до транспорта
        evalJs(web, "void window.sendBridge('during')")
        rule.waitUntil(10_000) { evalJs(web, "window.errors.join(',')").contains("during:") }
        assertEquals(listOf("before", "inflight"), bridgeSeen.toList())

        // возвращаем Live и отпускаем старый рабочий поток из прошлой эпохи; ждём полного завершения потока и очереди main looper
        link.flow.value = PageLink.Phase.Live(page)
        waitGone("page-inert")
        waitGone("panel-reconnecting")
        releaseInflight.countDown()
        val worker = inflightWorker.get()!!
        worker.join(10_000)
        assertFalse("stale bridge worker did not terminate", worker.isAlive)
        // барьер главного потока: гарантируем, что любой поставленный в Handler(mainLooper) callback уже выполнился
        rule.runOnUiThread {}

        // новый запрос после восстановления проходит чисто, а reply:inflight отсутствует
        evalJs(web, "void window.sendBridge('after')")
        rule.waitUntil(10_000) { evalJs(web, "window.replies.join(',')").contains("reply:after") }
        val replies = evalJs(web, "window.replies.join(',')")
        assertEquals("reply:before,reply:after", replies)
        assertEquals(listOf("before", "inflight", "after"), bridgeSeen.toList())

        // после восстановления то же настоящее касание через окно снова доходит до кнопки внутри WebView
        awaitVisualFrame(web)
        val recoveredTap = tapWebViewThroughWindow(web)
        awaitTapIncrement(web, before = tapsBeforeReconnect, phase = "post-recovery-live", tap = recoveredTap)
    }

    // 5. В альбомной ориентации развёрнутый док ограничен так, чтобы список сессий сверху оставался прокручиваемым
    @Test fun landscapeOrientationCapsPanelDockLeavingUsableSessionsViewport() {
        val rows = listOf(SessionRow.Header("Work")) + (0 until 15).map { i ->
            SessionRow.Item(CatalogSession("S$i", "Session $i", status = CatalogStatus("active"), panes = pane), "Work", "WIN-1", 0)
        }
        val windows = listOf(
            MacFeed.Window("WIN-1", "Work") to CatalogSnapshot("e", 1, panel = CatalogPanel("P-1", "Deploys", 600)),
            MacFeed.Window("WIN-2", "Home") to CatalogSnapshot("e", 1, panel = CatalogPanel("P-2", "Logs", 600)),
        )
        val page = PresentationPage("P-1", "T-1", "panel.html", PageSource.File("/p/panel.html", "/p"))
        try {
            rule.activityRule.scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
            rule.waitUntil(10_000) {
                var landscape = false
                rule.activityRule.scenario.onActivity {
                    landscape = it.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
                }
                landscape
            }
            SessionsShown.setSidebarPanels(rule.activity, true)
            rule.setContent {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    SessionsScreen(
                        "mac",
                        CatalogStream.State(CatalogStream.Status.Live, rows, fresh = true, windows = windows),
                        onOpen = {}, onRetry = {}, onForget = {},
                        onNewSession = {},
                        panelLink = { FakePageLink(PageLink.Phase.Live(page), it.window) },
                        onPanelCommand = { _, _ -> },
                        initialPanelFolded = false,
                    )
                }
            }
            waitTag("sessions")
            waitTag("panel-page")
            rule.waitForIdle()
            val rootBounds = rule.onRoot().getUnclippedBoundsInRoot()
            val listBounds = rule.onNodeWithTag("sessions").getUnclippedBoundsInRoot()
            val panelDockBounds = rule.onNodeWithTag("panel-dock").getUnclippedBoundsInRoot()
            val panelPageBounds = rule.onNodeWithTag("panel-page").getUnclippedBoundsInRoot()
            // совпадает с бюджетом SessionsScreen/PanelDock, включая нижний navigationBarsPadding
            val availableDp = (rootBounds.bottom - listBounds.top).value
            val chromeWithNavDp = (rootBounds.bottom - panelDockBounds.top - panelPageBounds.height).value.coerceAtLeast(0f)
            val expectedPanelDp = dev.agdroid.core.Panels.pageHeightDp(600, availableDp, chromeWithNavDp)
            assertTrue("expected landscape width > height, got $listBounds", listBounds.width > listBounds.height)
            assertTrue(
                "sessions list viewport crushed in landscape: ${listBounds.height} (available=${availableDp}dp, chrome=${chromeWithNavDp}dp)",
                listBounds.height.value >= minOf(dev.agdroid.core.Panels.LIST_FLOOR_DP, (availableDp - chromeWithNavDp).coerceAtLeast(0f)) - 2f,
            )
            assertTrue(
                "panel page (${panelPageBounds.height}) did not match cap ${expectedPanelDp}dp (available=${availableDp}dp, chrome=${chromeWithNavDp}dp)",
                kotlin.math.abs(panelPageBounds.height.value - expectedPanelDp) <= 2f,
            )
            assertTrue("panel page (${panelPageBounds.height}) exceeded share cap", panelPageBounds.height.value <= availableDp * dev.agdroid.core.Panels.MAX_SHARE + 2f)
            rule.onNodeWithTag("sessions").performScrollToNode(hasTestTag("session:S14"))
            rule.onNodeWithTag("session:S14").assertIsDisplayed()
        } finally {
            rule.activityRule.scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
        }
    }
}
