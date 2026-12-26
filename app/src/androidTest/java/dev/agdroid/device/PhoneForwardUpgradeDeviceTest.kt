package dev.agdroid.device

import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import dev.agdroid.R
import dev.agdroid.core.PageSource
import dev.agdroid.core.Presentation
import dev.agdroid.core.PresentationPage
import dev.agdroid.core.Remote
import dev.agdroid.ssh.ForwardProhibited
import dev.agdroid.ssh.ForwardTransport
import dev.agdroid.ssh.PanePages
import dev.agdroid.ssh.PhoneForward
import dev.agdroid.ui.PageBars
import dev.agdroid.ui.PageProfiles
import dev.agdroid.ui.PaneOverlay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Реальный Android WebView (`PaneOverlay` + `PageWeb`) поверх `PhoneForward` и сценарного транспорта:
 * проверяет одно обновление и один reauth для страницы с параллельными ассетами (`<img>` + `fetch`),
 * закреплённый отказ при `current`/ошибке, снятие WebView и возврат панелей, скрытие/показ закреплённого слота
 * над нижней страницей и терминалом, кнопку Reload на обычной ошибке при 1 px MOVE, изоляцию фокуса/панелей от
 * позднего отказа нижнего слота, очистку временного профиля (включая однокадровый close+reoffer того же UUID),
 * отсутствие обновления при посторонней ошибке и игнор устаревшего ответа при замене страницы.
 * Не трогает реальный `authorized_keys`.
 */
@RunWith(AndroidJUnit4::class)
class PhoneForwardUpgradeDeviceTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val paneId = "11111111-1111-1111-1111-111111111111"
    private val servers = CopyOnWriteArrayList<ServerSocket>()
    private val cleanups = CopyOnWriteArrayList<() -> Unit>()

    @After fun tearDown() {
        cleanups.forEach { runCatching { it() } }
        servers.forEach { runCatching { it.close() } }
    }

    /** 1x1 валидный PNG для проверки реальной загрузки `<img>` в Chromium WebView. */
    private val pngBytes: ByteArray = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+X2dIAAAAASUVORK5CYII="
    )

    private fun startHttpServer(
        title: String,
        bodyText: String,
        dataText: String = "FETCH_PAYLOAD_OK",
        extraImgCount: Int = 2,
    ): Int {
        val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        servers += server
        val imgs = (1..extraImgCount).joinToString("") { i ->
            "<img id='img$i' src='/asset-$i.png?v=$i' width='8' height='8'>"
        }
        val html = """<!doctype html><html><head><title>$title</title></head><body>
            <h1 id='heading'>$bodyText</h1>$imgs<p id='fetched'>waiting</p>
            <script>
            Promise.all([fetch('/api/a').then(r=>r.text()), fetch('/api/b').then(r=>r.text())])
              .then(([a,b])=>{ document.getElementById('fetched').textContent = a + '+' + b; });
            </script></body></html>"""
        thread(name = "device-http", isDaemon = true) {
            while (!server.isClosed) {
                val s = try { server.accept() } catch (_: Exception) { break }
                thread(name = "device-http-conn", isDaemon = true) {
                    runCatching {
                        s.use { sock ->
                            sock.soTimeout = 5_000
                            val reader = sock.getInputStream().bufferedReader()
                            val reqLine = reader.readLine() ?: return@use
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                            }
                            val path = reqLine.split(' ').getOrNull(1).orEmpty()
                            val (mime, bytes) = when {
                                path.startsWith("/asset-") -> "image/png" to pngBytes
                                path.startsWith("/api/a") -> "text/plain; charset=utf-8" to dataText.toByteArray()
                                path.startsWith("/api/b") -> "text/plain; charset=utf-8" to "PART2".toByteArray()
                                else -> "text/html; charset=utf-8" to html.toByteArray()
                            }
                            val header = "HTTP/1.1 200 OK\r\nContent-Type: $mime\r\nContent-Length: ${bytes.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
                            sock.getOutputStream().write(header.toByteArray())
                            sock.getOutputStream().write(bytes)
                            sock.getOutputStream().flush()
                        }
                    }
                }
            }
        }
        return server.localPort
    }

    private fun startInteractiveHttpServer(
        onEchoCookieRequest: ((String, String) -> Unit)? = null,
        onClickRequest: () -> Unit = {},
    ): Int {
        val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        servers += server
        val step1Html = """<!doctype html><html><head><title>Step 1</title></head>
            <body><p id='page'>STEP1</p><a id='go' href='/step2'>Next</a></body></html>"""
        val step2Html = """<!doctype html><html><head><meta name='viewport' content='width=device-width, initial-scale=1'><title>Step 2</title></head>
            <body style='margin:0;padding:0'>
            <p id='page'>STEP2</p>
            <button id='trap' style='position:fixed;inset:0;width:100vw;height:100vh;font-size:32px'
              onclick="window.__clicks=(window.__clicks||0)+1; fetch('/clicked').catch(()=>{});">TRAP</button>
            </body></html>"""
        val trapWithExternalHtml = """<!doctype html><html><head><meta name='viewport' content='width=device-width, initial-scale=1'><title>Trap External</title></head>
            <body style='margin:0;padding:0'>
            <p id='page'>EXT</p>
            <button id='trap' style='position:fixed;inset:0;width:100vw;height:100vh;font-size:32px'
              onclick="window.__clicks=(window.__clicks||0)+1; fetch('/clicked').catch(()=>{}); location.href='https://example.com/';">TRAP</button>
            </body></html>"""
        val editorHtml = """<!doctype html><html><head><title>Editor</title></head>
            <body><input id='editor' type='text' value='draft'></body></html>"""
        val tallHtml = """<!doctype html><html><head><meta name='viewport' content='width=device-width, initial-scale=1'><title>Tall</title></head>
            <body style='margin:0;height:4000px'><p id='tall'>TALL</p></body></html>"""
        val cookieSetHtml = """<!doctype html><html><head><title>Cookie Set</title></head><body>
            <p id='cookie'>waiting</p>
            <script>document.cookie='secret=leaked; path=/'; document.getElementById('cookie').textContent=document.cookie;</script>
            </body></html>"""
        val cookieReadHtml = """<!doctype html><html><head><title>Cookie Read</title></head><body>
            <p id='cookie'>waiting</p>
            <script>document.getElementById('cookie').textContent='READ:' + document.cookie;</script>
            </body></html>"""
        thread(name = "device-http-interactive", isDaemon = true) {
            while (!server.isClosed) {
                val s = try { server.accept() } catch (_: Exception) { break }
                thread(name = "device-http-interactive-conn", isDaemon = true) {
                    runCatching {
                        s.use { sock ->
                            sock.soTimeout = 5_000
                            val reader = sock.getInputStream().bufferedReader()
                            val reqLine = reader.readLine() ?: return@use
                            var cookieHeader = ""
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                                if (line.startsWith("Cookie:", ignoreCase = true)) {
                                    cookieHeader = line.substringAfter(':').trim()
                                }
                            }
                            val path = reqLine.split(' ').getOrNull(1).orEmpty()
                            if (path.startsWith("/clicked")) onClickRequest()
                            val body = when {
                                path.startsWith("/step2") -> step2Html
                                path.startsWith("/ext") -> trapWithExternalHtml
                                path.startsWith("/editor") -> editorHtml
                                path.startsWith("/tall") -> tallHtml
                                path.startsWith("/clicked") -> "clicked"
                                path.startsWith("/set-cookie") -> cookieSetHtml
                                path.startsWith("/read-cookie") -> cookieReadHtml
                                path.startsWith("/echo-cookie") -> {
                                    onEchoCookieRequest?.invoke(path, cookieHeader)
                                    """<!doctype html><html><head><title>Echo</title></head><body><p id='cookie'>ECHO:$cookieHeader</p></body></html>"""
                                }
                                else -> step1Html
                            }.toByteArray()
                            val header = "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${body.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
                            sock.getOutputStream().write(header.toByteArray())
                            sock.getOutputStream().write(body)
                            sock.getOutputStream().flush()
                        }
                    }
                }
            }
        }
        return server.localPort
    }

    private fun socketTunnel(port: Int): PhoneForward.Tunnel {
        val s = Socket("127.0.0.1", port)
        return object : PhoneForward.Tunnel {
            override val input: InputStream = s.getInputStream()
            // Half-close write side like SSH ChannelOutputStream so inbound response tail drains cleanly
            override val output: OutputStream = object : FilterOutputStream(s.getOutputStream()) {
                override fun close() { runCatching { s.shutdownOutput() } }
            }
            override fun close() { runCatching { s.close() } }
        }
    }

    private fun findWebViews(v: View): List<WebView> = when (v) {
        is WebView -> listOf(v)
        is ViewGroup -> (0 until v.childCount).flatMap { findWebViews(v.getChildAt(it)) }
        else -> emptyList()
    }

    private fun webViewCount(): Int {
        var count = -1
        rule.runOnUiThread { count = findWebViews(rule.activity.window.decorView).size }
        return count
    }

    private fun evalJs(expr: String, webViewIndex: Int? = null): String? {
        var result: String? = null
        val done = CountDownLatch(1)
        rule.activity.runOnUiThread {
            val all = findWebViews(rule.activity.window.decorView)
            val wv = if (webViewIndex != null) all.getOrNull(webViewIndex) else all.lastOrNull()
            if (wv == null) {
                done.countDown()
            } else {
                wv.evaluateJavascript(expr) { raw ->
                    result = runCatching { (Json.parseToJsonElement(raw) as? JsonPrimitive)?.content }.getOrNull()
                    done.countDown()
                }
            }
        }
        done.await(5, TimeUnit.SECONDS)
        return result
    }

    private fun awaitJs(expr: String, timeoutMs: Long = 15_000, webViewIndex: Int? = null, pred: (String?) -> Boolean): String? {
        var last: String? = null
        runCatching {
            rule.waitUntil(timeoutMs) {
                last = evalJs(expr, webViewIndex)
                pred(last)
            }
        }
        return last
    }

    private fun mountPages(
        transport: ForwardTransport,
        bars: PageBars = PageBars(),
        onParentBack: (() -> Unit)? = null,
        onTerminalTap: (() -> Unit)? = null,
    ): PanePages {
        val pages = PanePages(
            connect = { error("SSH connect must not be called in scripted device test") },
            send = {},
            forwards = transport,
        )
        cleanups += { pages.close() }
        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                if (onParentBack != null) BackHandler(enabled = true) { onParentBack() }
                Box(Modifier.fillMaxSize()) {
                    if (onTerminalTap != null) {
                        Box(Modifier.fillMaxSize().clickable { onTerminalTap() }.testTag("terminal-surface"))
                    }
                    PaneOverlay(pages, bars)
                }
            }
        }
        return pages
    }

    private fun offerForwardedPage(
        pages: PanePages,
        pageId: String,
        url: String,
        pane: String? = paneId,
        persistent: Boolean = false,
        browse: Boolean = false,
        offer: Int = 1,
    ) {
        val page = PresentationPage(
            page = pageId,
            token = "FT",
            identity = "offered",
            source = PageSource.Forwarded(url),
            javascript = true,
            navigation = true,
            browse = browse,
            persistent = persistent,
        )
        pages.request(Presentation.Frame.PageRequest(gen = 1, rev = offer, pageId = pageId, offer = offer, pane = pane, page = page), leading = true, pane = paneId)
        rule.waitUntil(5_000) {
            rule.onAllNodes(hasTestTag("pane-page")).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun openLinkAndWaitMounted(pages: PanePages, url: String) {
        assertTrue(pages.openLink(url))
        rule.waitUntil(5_000) {
            rule.onAllNodes(hasTestTag("pane-page")).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun waitPinned(pages: PanePages, pageId: String, expectedWebViews: Int) {
        rule.waitUntil(10_000) {
            val pinned = pages.shown.value.firstOrNull { it.page.page == pageId }?.pinnedError != null
            pinned && webViewCount() == expectedWebViews
        }
        rule.waitForIdle()
    }

    /**
     * Real-timestamp finger touchscreen tap dispatched to the Activity's root `decorView` at `boundsInWindow.center`.
     * Exercises the full DecorView -> AndroidComposeView -> Compose hit-testing -> PointerInteropFilter ->
     * AndroidViewHolder -> Chromium WebView path without zero-timestamp synthetic events (ignored by Chromium)
     * or OS-level keyguard/system-overlay interference from `UiDevice.click`.
     */
    private fun physicalTapOn(tag: String) {
        val bounds = rule.onNodeWithTag(tag).fetchSemanticsNode().boundsInWindow
        val downTime = android.os.SystemClock.uptimeMillis()
        val props = arrayOf(android.view.MotionEvent.PointerProperties().apply {
            id = 0
            toolType = android.view.MotionEvent.TOOL_TYPE_FINGER
        })
        val coords = arrayOf(android.view.MotionEvent.PointerCoords().apply {
            x = bounds.center.x
            y = bounds.center.y
            pressure = 1f
            size = 1f
        })
        val down = android.view.MotionEvent.obtain(
            downTime, downTime, android.view.MotionEvent.ACTION_DOWN,
            1, props, coords, 0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0,
        )
        rule.runOnUiThread { rule.activity.window.decorView.dispatchTouchEvent(down) }
        android.os.SystemClock.sleep(50)
        val upTime = android.os.SystemClock.uptimeMillis()
        val up = android.view.MotionEvent.obtain(
            downTime, upTime, android.view.MotionEvent.ACTION_UP,
            1, props, coords, 0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0,
        )
        rule.runOnUiThread { rule.activity.window.decorView.dispatchTouchEvent(up) }
        down.recycle()
        up.recycle()
        rule.waitForIdle()
    }

    private fun awaitVisualFrame(webViewIndex: Int = 0) {
        val committed = CountDownLatch(1)
        rule.runOnUiThread {
            val wv = findWebViews(rule.activity.window.decorView).getOrNull(webViewIndex)
            if (wv == null) committed.countDown()
            else wv.postVisualStateCallback(1L, object : WebView.VisualStateCallback() {
                override fun onComplete(requestId: Long) { committed.countDown() }
            })
        }
        assertTrue("WebView visual state callback timed out", committed.await(5, TimeUnit.SECONDS))
    }

    @Test fun prohibitedForwardUpgradesOnceReauthsOnceAndRendersParallelAssets() {
        val httpPort = startHttpServer(title = "Upgraded", bodyText = "UPGRADED_HTML_OK")
        val opens = AtomicInteger(0)
        val upgrades = AtomicInteger(0)
        val prohibitedHits = AtomicInteger(0)

        val transport = object : ForwardTransport {
            override fun open(): ForwardTransport.Link {
                val generation = opens.incrementAndGet()
                return object : ForwardTransport.Link {
                    @Volatile override var isOpen = true
                    override fun tunnel(host: String, port: Int): PhoneForward.Tunnel {
                        if (generation == 1) {
                            prohibitedHits.incrementAndGet()
                            throw ForwardProhibited()
                        }
                        return socketTunnel(port)
                    }
                    override fun upgradeKey(): Remote.KeyUpgrade {
                        upgrades.incrementAndGet()
                        return Remote.KeyUpgrade.CHANGED
                    }
                    override fun close() { isOpen = false }
                }
            }
        }

        val pages = mountPages(transport)
        openLinkAndWaitMounted(pages, "http://localhost:$httpPort/")

        val domProbe = "(() => { const h = document.getElementById('heading')?.textContent || ''; " +
            "const f = document.getElementById('fetched')?.textContent || ''; " +
            "const i1 = document.getElementById('img1'); const i2 = document.getElementById('img2'); " +
            "const imgs = !!(i1 && i1.complete && i1.naturalWidth > 0 && i2 && i2.complete && i2.naturalWidth > 0); " +
            "return h + '|' + f + '|' + imgs; })()"
        val rendered = awaitJs(domProbe) { it == "UPGRADED_HTML_OK|FETCH_PAYLOAD_OK+PART2|true" }

        assertEquals(
            "opens=${opens.get()} upgrades=${upgrades.get()} hits=${prohibitedHits.get()} reload=${pages.shown.value.firstOrNull()?.forwardReload}",
            "UPGRADED_HTML_OK|FETCH_PAYLOAD_OK+PART2|true",
            rendered,
        )
        assertTrue(prohibitedHits.get() >= 1)
        assertEquals(1, upgrades.get())
        assertEquals(2, opens.get())
        rule.onNodeWithTag("page-error").assertDoesNotExist()
    }

    @Test fun parallelSubresourceRefusalsTriggerOnlyOneUpgradeAndRenderAfterReauth() {
        val httpPort = startHttpServer(title = "Parallel", bodyText = "PARALLEL_HTML_OK", extraImgCount = 3)
        val opens = AtomicInteger(0)
        val upgrades = AtomicInteger(0)
        val prohibitedHits = AtomicInteger(0)
        val htmlServedOnce = AtomicInteger(0)
        val twoRefusals = CountDownLatch(2)

        val transport = object : ForwardTransport {
            override fun open(): ForwardTransport.Link {
                val generation = opens.incrementAndGet()
                return object : ForwardTransport.Link {
                    @Volatile override var isOpen = true
                    override fun tunnel(host: String, port: Int): PhoneForward.Tunnel {
                        if (generation == 1) {
                            if (htmlServedOnce.incrementAndGet() == 1) return socketTunnel(port)
                            prohibitedHits.incrementAndGet()
                            twoRefusals.countDown()
                            throw ForwardProhibited()
                        }
                        return socketTunnel(port)
                    }
                    override fun upgradeKey(): Remote.KeyUpgrade {
                        upgrades.incrementAndGet()
                        assertTrue("expected a second parallel refusal before upgrade finishes", twoRefusals.await(5, TimeUnit.SECONDS))
                        return Remote.KeyUpgrade.CHANGED
                    }
                    override fun close() { isOpen = false }
                }
            }
        }

        val pages = mountPages(transport)
        openLinkAndWaitMounted(pages, "http://localhost:$httpPort/")

        val domProbe = "(() => { const h = document.getElementById('heading')?.textContent || ''; " +
            "const f = document.getElementById('fetched')?.textContent || ''; " +
            "const i1 = document.getElementById('img1'); const i3 = document.getElementById('img3'); " +
            "const imgs = !!(i1 && i1.complete && i1.naturalWidth > 0 && i3 && i3.complete && i3.naturalWidth > 0); " +
            "return h + '|' + f + '|' + imgs; })()"
        val rendered = awaitJs(domProbe) { it == "PARALLEL_HTML_OK|FETCH_PAYLOAD_OK+PART2|true" }

        assertEquals(
            "opens=${opens.get()} upgrades=${upgrades.get()} hits=${prohibitedHits.get()} reload=${pages.shown.value.firstOrNull()?.forwardReload}",
            "PARALLEL_HTML_OK|FETCH_PAYLOAD_OK+PART2|true",
            rendered,
        )
        assertTrue("expected multiple parallel subresource refusals, got ${prohibitedHits.get()}", prohibitedHits.get() >= 2)
        assertEquals(1, upgrades.get())
        assertEquals(2, opens.get())
    }

    @Test fun currentUpgradeAnswerPinsVisibleRefusalWithoutRedialOrReload() {
        val httpPort = startHttpServer(title = "Current", bodyText = "SHOULD_NOT_LOAD")
        val opens = AtomicInteger(0)
        val upgrades = AtomicInteger(0)

        val transport = object : ForwardTransport {
            override fun open(): ForwardTransport.Link {
                opens.incrementAndGet()
                return object : ForwardTransport.Link {
                    @Volatile override var isOpen = true
                    override fun tunnel(host: String, port: Int): PhoneForward.Tunnel = throw ForwardProhibited()
                    override fun upgradeKey(): Remote.KeyUpgrade {
                        upgrades.incrementAndGet()
                        return Remote.KeyUpgrade.CURRENT
                    }
                    override fun close() { isOpen = false }
                }
            }
        }

        val pages = mountPages(transport)
        openLinkAndWaitMounted(pages, "http://localhost:$httpPort/")
        val pageId = pages.shown.value.single().page.page
        waitPinned(pages, pageId, expectedWebViews = 0)

        val refusedText = rule.activity.getString(R.string.page_forward_refused)
        val reloadText = rule.activity.getString(R.string.page_reload)
        rule.onNodeWithText(refusedText).assertIsDisplayed()
        rule.onNodeWithText(reloadText).assertDoesNotExist()
        assertEquals(1, upgrades.get())
        assertEquals(1, opens.get())
    }

    @Test fun failedUpgradeAnswerPinsVisibleRefusalWithoutRedial() {
        val httpPort = startHttpServer(title = "Failed", bodyText = "SHOULD_NOT_LOAD")
        val opens = AtomicInteger(0)
        val upgrades = AtomicInteger(0)

        val transport = object : ForwardTransport {
            override fun open(): ForwardTransport.Link {
                opens.incrementAndGet()
                return object : ForwardTransport.Link {
                    @Volatile override var isOpen = true
                    override fun tunnel(host: String, port: Int): PhoneForward.Tunnel = throw ForwardProhibited()
                    override fun upgradeKey(): Remote.KeyUpgrade {
                        upgrades.incrementAndGet()
                        return Remote.KeyUpgrade.FAILED
                    }
                    override fun close() { isOpen = false }
                }
            }
        }

        val pages = mountPages(transport)
        openLinkAndWaitMounted(pages, "http://localhost:$httpPort/")
        val pageId = pages.shown.value.single().page.page
        waitPinned(pages, pageId, expectedWebViews = 0)

        val refusedText = rule.activity.getString(R.string.page_forward_refused)
        rule.onNodeWithText(refusedText).assertIsDisplayed()
        assertEquals(1, upgrades.get())
        assertEquals(1, opens.get())
    }

    @Test fun pinnedRefusalUnmountsWebViewRestoresBarsAndBlocksHiddenTapAndBack() {
        val hiddenActionTriggered = AtomicInteger(0)
        val httpPort = startInteractiveHttpServer { hiddenActionTriggered.incrementAndGet() }
        val denyOnce = AtomicBoolean(false)
        val parentBackCount = AtomicInteger(0)
        val bars = PageBars()

        val transport = object : ForwardTransport {
            override fun open(): ForwardTransport.Link = object : ForwardTransport.Link {
                @Volatile override var isOpen = true
                override fun tunnel(host: String, port: Int): PhoneForward.Tunnel {
                    if (denyOnce.compareAndSet(true, false)) throw ForwardProhibited()
                    return socketTunnel(port)
                }
                override fun upgradeKey(): Remote.KeyUpgrade = Remote.KeyUpgrade.CURRENT
                override fun close() { isOpen = false }
            }
        }

        val pages = mountPages(transport, bars = bars, onParentBack = { parentBackCount.incrementAndGet() })
        val id = UUID.randomUUID().toString()
        offerForwardedPage(pages, id, "http://localhost:$httpPort/step1", browse = false)

        assertEquals("Next", awaitJs("document.getElementById('go')?.textContent || ''") { it == "Next" })
        rule.activity.runOnUiThread {
            findWebViews(rule.activity.window.decorView).last().evaluateJavascript("location.href='/ext'", null)
        }
        assertEquals("EXT", awaitJs("document.getElementById('page')?.textContent || ''") { it == "EXT" })
        rule.runOnUiThread { bars.hidden = true }
        rule.waitForIdle()
        assertTrue(bars.hidden)

        denyOnce.set(true)
        rule.activity.runOnUiThread {
            findWebViews(rule.activity.window.decorView).last().evaluateJavascript("fetch('/late-asset').catch(()=>{})", null)
        }
        waitPinned(pages, id, expectedWebViews = 0)

        assertFalse("bars should be restored on pinned refusal", bars.hidden)
        rule.onNodeWithTag("page-bar").assertIsDisplayed()
        rule.onNodeWithTag("page-close").assertIsDisplayed()

        physicalTapOn("page-error")
        assertEquals(0, hiddenActionTriggered.get())
        rule.onNodeWithText(rule.activity.getString(R.string.page_open_browser)).assertDoesNotExist()

        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
        assertEquals(1, parentBackCount.get())
        assertEquals(0, hiddenActionTriggered.get())
    }

    @Test fun stackedPinnedRefusalIsolatesLowerPageAndHidingRestoresHitsToLowerAndTerminal() {
        val lowerClickRequests = AtomicInteger(0)
        val terminalTaps = AtomicInteger(0)
        val lowerPort = startInteractiveHttpServer { lowerClickRequests.incrementAndGet() }
        val upperPort = startHttpServer(title = "Upper", bodyText = "UPPER_SHOULD_FAIL")
        val parentBackCount = AtomicInteger(0)

        val transport = object : ForwardTransport {
            override fun open(): ForwardTransport.Link = object : ForwardTransport.Link {
                @Volatile override var isOpen = true
                override fun tunnel(host: String, port: Int): PhoneForward.Tunnel {
                    if (port == upperPort) throw ForwardProhibited()
                    return socketTunnel(port)
                }
                override fun upgradeKey(): Remote.KeyUpgrade = Remote.KeyUpgrade.CURRENT
                override fun close() { isOpen = false }
            }
        }

        val pages = mountPages(
            transport,
            onParentBack = { parentBackCount.incrementAndGet() },
            onTerminalTap = { terminalTaps.incrementAndGet() },
        )
        val lowerId = UUID.randomUUID().toString()
        val upperId = UUID.randomUUID().toString()

        // Lower page A ("session" slot): navigate /step1 -> /step2 so it has history + full-screen click trap
        offerForwardedPage(pages, lowerId, "http://localhost:$lowerPort/step1", pane = null, browse = false, offer = 1)
        assertEquals("Next", awaitJs("document.getElementById('go')?.textContent || ''") { it == "Next" })
        rule.activity.runOnUiThread {
            findWebViews(rule.activity.window.decorView).last().evaluateJavascript("document.getElementById('go').click()", null)
        }
        assertEquals("STEP2", awaitJs("document.getElementById('page')?.textContent || ''") { it == "STEP2" })

        // Upper page B ("pane" slot) opens on top and pins refusal (only lower WebView remains mounted: count == 1)
        offerForwardedPage(pages, upperId, "http://localhost:$upperPort/", pane = paneId, browse = false, offer = 2)
        waitPinned(pages, upperId, expectedWebViews = 1)

        // 1. Tap on pinned B and press Back -> A stays untouched at STEP2|0, parent Back receives Back
        physicalTapOn("page-error")
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
        assertEquals(1, parentBackCount.get())
        assertEquals("STEP2|0", evalJs("(document.getElementById('page')?.textContent || '') + '|' + (window.__clicks || 0)", webViewIndex = 0))
        assertEquals(0, lowerClickRequests.get())

        // 2. Hide pinned B -> B's shield must vanish from hit testing so a physical tap hits A's trap button (1 DOM click!)
        rule.onNodeWithContentDescription(rule.activity.getString(R.string.page_hide)).performClick()
        rule.waitUntil(5_000) {
            rule.onAllNodes(hasTestTag("page-error")).fetchSemanticsNodes().isEmpty() &&
                rule.onAllNodes(hasTestTag("page-web")).fetchSemanticsNodes().isNotEmpty()
        }
        awaitVisualFrame(webViewIndex = 0)
        var wvGeom = ""
        rule.runOnUiThread {
            val wv = findWebViews(rule.activity.window.decorView).first()
            wvGeom = "${wv.width}x${wv.height} shown=${wv.isShown}"
            assertTrue("lower WebView must be visible with non-zero size: $wvGeom", wv.isShown && wv.width > 0 && wv.height > 0)
        }
        assertEquals(
            "trap",
            awaitJs("document.elementFromPoint(Math.floor(window.innerWidth/2), Math.floor(window.innerHeight/2))?.id || ''", webViewIndex = 0) { it == "trap" },
        )
        val webBounds = rule.onNodeWithTag("page-web").fetchSemanticsNode().boundsInWindow
        physicalTapOn("page-web")
        assertEquals(
            "expected tap on lower WebView to fire DOM click (wv=$wvGeom bounds=$webBounds terminalTaps=${terminalTaps.get()})",
            "STEP2|1",
            awaitJs("(document.getElementById('page')?.textContent || '') + '|' + (window.__clicks || 0)", webViewIndex = 0) { it == "STEP2|1" },
        )

        // 3. Re-show pinned B -> B isolates A again (tapping page-error leaves A at STEP2|1)
        pages.command(Presentation.PageCommand(upperId, 1, "show"))
        rule.waitUntil(5_000) {
            rule.onAllNodes(hasTestTag("page-error")).fetchSemanticsNodes().isNotEmpty()
        }
        physicalTapOn("page-error")
        assertEquals("STEP2|1", evalJs("(document.getElementById('page')?.textContent || '') + '|' + (window.__clicks || 0)", webViewIndex = 0))

        // 4. Close A so B is the ONLY pinned page, then hide B -> physical tap reaches underlying terminal surface!
        pages.closeByUser(lowerId)
        rule.waitUntil(5_000) { webViewCount() == 0 }
        rule.onNodeWithContentDescription(rule.activity.getString(R.string.page_hide)).performClick()
        rule.waitUntil(5_000) {
            rule.onAllNodes(hasTestTag("page-show")).fetchSemanticsNodes().isNotEmpty()
        }
        physicalTapOn("terminal-surface")
        rule.waitUntil(2_000) { terminalTaps.get() == 1 }
        assertEquals(1, terminalTaps.get())
    }

    @Test fun lowerPageLateRefusalDoesNotDisruptActiveUpperPageFocusAndBars() {
        val lowerPort = startHttpServer(title = "Lower", bodyText = "LOWER")
        val upperPort = startInteractiveHttpServer {}
        val lowerUpgradeEntered = CountDownLatch(1)
        val releaseLowerUpgrade = CountDownLatch(1)
        val bars = PageBars()

        val transport = object : ForwardTransport {
            override fun open(): ForwardTransport.Link = object : ForwardTransport.Link {
                @Volatile override var isOpen = true
                override fun tunnel(host: String, port: Int): PhoneForward.Tunnel {
                    if (port == lowerPort) throw ForwardProhibited()
                    return socketTunnel(port)
                }
                override fun upgradeKey(): Remote.KeyUpgrade {
                    lowerUpgradeEntered.countDown()
                    releaseLowerUpgrade.await(10, TimeUnit.SECONDS)
                    return Remote.KeyUpgrade.CURRENT
                }
                override fun close() { isOpen = false }
            }
        }

        val pages = mountPages(transport, bars = bars)
        val lowerId = UUID.randomUUID().toString()
        offerForwardedPage(pages, lowerId, "http://localhost:$lowerPort/", pane = null, offer = 1)
        rule.waitUntil(10_000) { lowerUpgradeEntered.count == 0L }

        // Upper page B opens on top with an active text editor focused and bars hidden
        openLinkAndWaitMounted(pages, "http://localhost:$upperPort/editor")
        assertEquals("draft", awaitJs("document.getElementById('editor')?.value || ''") { it == "draft" })
        rule.activity.runOnUiThread {
            val wv = findWebViews(rule.activity.window.decorView).last()
            wv.requestFocus()
            wv.evaluateJavascript("document.getElementById('editor').focus()", null)
        }
        assertEquals("editor", awaitJs("document.activeElement?.id || ''") { it == "editor" })
        rule.runOnUiThread { bars.hidden = true }
        rule.waitForIdle()
        assertTrue(bars.hidden)

        // Now release lower page A's late refusal -> A pins underneath, B must keep its focus and hidden bars!
        releaseLowerUpgrade.countDown()
        waitPinned(pages, lowerId, expectedWebViews = 1)

        assertTrue("lower page refusal must not restore upper page's hidden bars", bars.hidden)
        assertEquals("editor", evalJs("document.activeElement?.id || ''", webViewIndex = 0))
    }

    @Test fun pinnedNonPersistentPageDropsTemporaryProfileOnClose() {
        assumeTrue(WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE))
        val httpPort = startInteractiveHttpServer {}
        val denyNext = AtomicBoolean(false)
        val sameUuid = UUID.randomUUID().toString()

        val transport = object : ForwardTransport {
            override fun open(): ForwardTransport.Link = object : ForwardTransport.Link {
                @Volatile override var isOpen = true
                override fun tunnel(host: String, port: Int): PhoneForward.Tunnel {
                    if (denyNext.get()) throw ForwardProhibited()
                    return socketTunnel(port)
                }
                override fun upgradeKey(): Remote.KeyUpgrade = Remote.KeyUpgrade.CURRENT
                override fun close() { isOpen = false }
            }
        }

        val pages = mountPages(transport)
        offerForwardedPage(pages, sameUuid, "http://localhost:$httpPort/set-cookie", persistent = false, offer = 1)
        val firstShown = pages.shown.value.single()
        val firstInstanceId = firstShown.instanceId
        val firstUrl = firstShown.forward!!.url
        assertEquals("secret=leaked", awaitJs("document.getElementById('cookie')?.textContent || ''") { it == "secret=leaked" })

        denyNext.set(true)
        rule.activity.runOnUiThread {
            findWebViews(rule.activity.window.decorView).last().evaluateJavascript("fetch('/late-deny').catch(()=>{})", null)
        }
        waitPinned(pages, sameUuid, expectedWebViews = 0)

        rule.onNodeWithTag("page-close").performClick()
        rule.waitUntil(5_000) {
            rule.onAllNodes(hasTestTag("pane-page")).fetchSemanticsNodes().isEmpty()
        }
        val firstProfileName = PageProfiles.temporaryName(PageProfiles.key(sameUuid, firstInstanceId))
        rule.waitUntil(5_000) {
            var left = "pending"
            rule.runOnUiThread {
                left = ProfileStore.getInstance().getProfile(firstProfileName)
                    ?.cookieManager?.getCookie(firstUrl).orEmpty()
            }
            !left.contains("secret")
        }

        denyNext.set(false)
        offerForwardedPage(pages, sameUuid, "http://localhost:$httpPort/read-cookie", persistent = false, offer = 2)
        val cookieRead = awaitJs("document.getElementById('cookie')?.textContent || ''") { it?.startsWith("READ:") == true }
        assertEquals("READ:", cookieRead)
    }

    @Test fun sameUuidCloseAndImmediateReofferInOneFrameDropsOldProfile() {
        assumeTrue(WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE))
        val echoCookies = java.util.concurrent.CopyOnWriteArrayList<Pair<String, String>>()
        val httpPort = startInteractiveHttpServer(onEchoCookieRequest = { path, cookie -> echoCookies += path to cookie })
        val sameUuid = UUID.randomUUID().toString()
        val heldDrops = java.util.concurrent.CopyOnWriteArrayList<Pair<String, () -> Unit>>()
        PageProfiles.dropScheduler = { key, run -> heldDrops += key to run }
        cleanups += { PageProfiles.dropScheduler = null }

        val transport = object : ForwardTransport {
            override fun open(): ForwardTransport.Link = object : ForwardTransport.Link {
                @Volatile override var isOpen = true
                override fun tunnel(host: String, port: Int): PhoneForward.Tunnel = socketTunnel(port)
                override fun upgradeKey(): Remote.KeyUpgrade = Remote.KeyUpgrade.CURRENT
                override fun close() { isOpen = false }
            }
        }

        val pages = mountPages(transport)
        offerForwardedPage(pages, sameUuid, "http://localhost:$httpPort/set-cookie", persistent = false, offer = 1)
        val firstShown = pages.shown.value.single()
        val firstInstanceId = firstShown.instanceId
        val firstUrl = firstShown.forward!!.url
        val firstKey = PageProfiles.key(sameUuid, firstInstanceId)
        val firstProfileName = PageProfiles.temporaryName(firstKey)
        assertEquals("secret=leaked", awaitJs("document.getElementById('cookie')?.textContent || ''") { it == "secret=leaked" })
        var actualFirstProfile = ""
        var firstCookieStored = ""
        rule.runOnUiThread {
            val wv1 = findWebViews(rule.activity.window.decorView).single()
            actualFirstProfile = WebViewCompat.getProfile(wv1).name
            firstCookieStored = ProfileStore.getInstance().getProfile(firstProfileName)
                ?.cookieManager?.getCookie(firstUrl).orEmpty()
        }
        assertEquals(firstProfileName, actualFirstProfile)
        assertTrue("first admission cookie must be stored in its profile: $firstCookieStored", firstCookieStored.contains("secret=leaked"))

        // Remote origin closes sameUuid and immediately re-offers sameUuid while old profile cleanup is HELD!
        pages.closeFromOrigin(sameUuid, "closed")
        val nextPage = PresentationPage(
            page = sameUuid,
            token = "FT2",
            identity = "offered",
            source = PageSource.Forwarded("http://localhost:$httpPort/echo-cookie?first=1"),
            javascript = true,
            navigation = true,
            browse = false,
            persistent = false,
        )
        pages.request(Presentation.Frame.PageRequest(gen = 1, rev = 2, pageId = sameUuid, offer = 2, pane = paneId, page = nextPage), leading = true, pane = paneId)

        // Very first HTTP request from the replacement MUST NOT carry old admission's cookie even before old cleanup runs!
        assertEquals("ECHO:", awaitJs("document.getElementById('cookie')?.textContent || ''") { it?.startsWith("ECHO:") == true })
        val secondShown = pages.shown.value.single()
        val secondKey = PageProfiles.key(sameUuid, secondShown.instanceId)
        val secondUrl = secondShown.forward!!.url
        val secondProfileName = PageProfiles.temporaryName(secondKey)
        assertTrue("replacement must get a distinct admission profile key", secondKey != firstKey)
        var actualSecondProfile = ""
        rule.runOnUiThread {
            actualSecondProfile = WebViewCompat.getProfile(findWebViews(rule.activity.window.decorView).single()).name
        }
        assertEquals(secondProfileName, actualSecondProfile)
        val firstEcho = echoCookies.firstOrNull { it.first == "/echo-cookie?first=1" }
        assertTrue("expected first replacement HTTP request recorded: $echoCookies", firstEcho != null)
        assertEquals("first replacement HTTP request must not inherit old cookie", "", firstEcho!!.second)

        // Replacement sets its OWN cookie and verifies it is sent on HTTP before old cleanup runs
        rule.activity.runOnUiThread {
            findWebViews(rule.activity.window.decorView).single().evaluateJavascript(
                "document.cookie='fresh=second; path=/'; fetch('/echo-cookie?before=1',{credentials:'same-origin'}).then(r=>r.text()).then(t=>{window.__before=t;})",
                null,
            )
        }
        assertEquals("fresh=second", awaitJs("document.cookie") { it?.contains("fresh=second") == true })
        val beforeEcho = awaitJs("window.__before || ''") { it?.contains("ECHO:") == true }
        assertTrue("replacement cookie should be sent before cleanup: before=$beforeEcho log=$echoCookies", beforeEcho?.contains("ECHO:fresh=second") == true)

        // Now release old admission's held cleanup -> old profile clears, replacement's own cookie SURVIVES!
        rule.waitUntil(5_000) { heldDrops.any { it.first == firstKey } }
        rule.runOnUiThread { heldDrops.filter { it.first == firstKey }.forEach { it.second() } }
        rule.waitUntil(5_000) {
            var left = "pending"
            rule.runOnUiThread {
                left = ProfileStore.getInstance().getProfile(firstProfileName)
                    ?.cookieManager?.getCookie(firstUrl).orEmpty()
            }
            !left.contains("secret")
        }

        // Verify replacement's cookie survived old cleanup in CookieManager, DOM, and on a fresh HTTP request
        var secondCookieStored = ""
        rule.runOnUiThread {
            secondCookieStored = ProfileStore.getInstance().getProfile(secondProfileName)
                ?.cookieManager?.getCookie(secondUrl).orEmpty()
            findWebViews(rule.activity.window.decorView).single().evaluateJavascript(
                "fetch('/echo-cookie?after=1',{credentials:'same-origin'}).then(r=>r.text()).then(t=>{window.__after=t;})",
                null,
            )
        }
        assertTrue("replacement profile CookieManager must retain fresh=second: $secondCookieStored", secondCookieStored.contains("fresh=second"))
        assertEquals("fresh=second", evalJs("document.cookie"))
        val afterEcho = awaitJs("window.__after || ''") { it?.contains("ECHO:") == true }
        val afterReq = echoCookies.lastOrNull { it.first == "/echo-cookie?after=1" }
        assertTrue(
            "replacement cookie must survive old admission cleanup: after=$afterEcho req=$afterReq log=$echoCookies",
            afterEcho?.contains("ECHO:fresh=second") == true && afterReq?.second?.contains("fresh=second") == true,
        )
    }

    @Test fun lowerPageActiveFlingDoesNotToggleUpperEditablePageBars() {
        val httpPort = startInteractiveHttpServer()
        val bars = PageBars()
        val transport = object : ForwardTransport {
            override fun open(): ForwardTransport.Link = object : ForwardTransport.Link {
                @Volatile override var isOpen = true
                override fun tunnel(host: String, port: Int): PhoneForward.Tunnel = socketTunnel(port)
                override fun upgradeKey(): Remote.KeyUpgrade = Remote.KeyUpgrade.CURRENT
                override fun close() { isOpen = false }
            }
        }

        val pages = mountPages(transport, bars = bars)
        val lowerId = UUID.randomUUID().toString()
        offerForwardedPage(pages, lowerId, "http://localhost:$httpPort/tall", pane = null, offer = 1)
        assertEquals("TALL", awaitJs("document.getElementById('tall')?.textContent || ''") { it == "TALL" })
        awaitVisualFrame(webViewIndex = 0)

        // Verify lower page A's own user fling actually hides bars while A IS the top visible slot
        lateinit var lowerWeb: WebView
        rule.runOnUiThread {
            lowerWeb = findWebViews(rule.activity.window.decorView).first()
            val t = android.os.SystemClock.uptimeMillis()
            val down = android.view.MotionEvent.obtain(t, t, android.view.MotionEvent.ACTION_DOWN, 50f, 200f, 0)
            val up = android.view.MotionEvent.obtain(t, t + 10, android.view.MotionEvent.ACTION_UP, 50f, 100f, 0)
            lowerWeb.dispatchTouchEvent(down)
            lowerWeb.dispatchTouchEvent(up)
            down.recycle()
            up.recycle()
            // First scrollTo seeds lastHeight; second scrollTo triggers ScrollBars hide while A is top!
            lowerWeb.scrollTo(0, 100)
            lowerWeb.scrollTo(0, 500)
        }
        rule.waitUntil(3_000) { bars.hidden }

        // Open upper editable page B on top of A while A's 1500ms byUser() fling window is STILL active
        openLinkAndWaitMounted(pages, "http://localhost:$httpPort/editor")
        rule.waitUntil(3_000) { !bars.hidden }
        // Immediately deliver downward fling scroll events on lower WebView A inside the 1500ms fling window
        rule.runOnUiThread {
            lowerWeb.scrollTo(0, 900)
            lowerWeb.scrollTo(0, 1400)
        }
        rule.waitForIdle()
        assertFalse("lower page fling must not hide upper editable page's bars", bars.hidden)

        assertEquals("draft", awaitJs("document.getElementById('editor')?.value || ''") { it == "draft" })
        rule.activity.runOnUiThread {
            val upperWeb = findWebViews(rule.activity.window.decorView).last()
            upperWeb.requestFocus()
            upperWeb.evaluateJavascript("document.getElementById('editor').focus()", null)
        }
        assertEquals("editor", awaitJs("document.activeElement?.id || ''") { it == "editor" })
        assertFalse("upper editable page keeps bars visible after lower fling", bars.hidden)

        // Upper B hides its own bars; touch + upward scroll on lower WebView A MUST NOT show B's bars either!
        rule.runOnUiThread {
            bars.hidden = true
            val t = android.os.SystemClock.uptimeMillis()
            val down = android.view.MotionEvent.obtain(t, t, android.view.MotionEvent.ACTION_DOWN, 50f, 100f, 0)
            val up = android.view.MotionEvent.obtain(t, t + 10, android.view.MotionEvent.ACTION_UP, 50f, 300f, 0)
            lowerWeb.dispatchTouchEvent(down)
            lowerWeb.dispatchTouchEvent(up)
            down.recycle()
            up.recycle()
            lowerWeb.scrollTo(0, 0)
        }
        rule.waitForIdle()
        assertTrue("lower page touch/scroll must not override upper editable page's hidden bars", bars.hidden)
        assertEquals("editor", evalJs("document.activeElement?.id || ''"))

        // Close upper B within the 1.5s window so A regains top ownership: residual fling scroll on A WITHOUT
        // a fresh touch MUST NOT hide restored bars until fresh user touch input arrives!
        val upperId = pages.shown.value.first { it.slot == PanePages.LINK }.page.page
        pages.closeByUser(upperId)
        rule.waitUntil(3_000) { !bars.hidden && webViewCount() == 1 }
        rule.runOnUiThread {
            lowerWeb.scrollTo(0, 400)
            lowerWeb.scrollTo(0, 1000)
        }
        rule.waitForIdle()
        assertFalse("stale gesture before ownership loss must not hide bars immediately on regain", bars.hidden)

        // Fresh user touch + scroll on A after regain DOES hide bars again
        rule.runOnUiThread {
            val t = android.os.SystemClock.uptimeMillis()
            val down = android.view.MotionEvent.obtain(t, t, android.view.MotionEvent.ACTION_DOWN, 50f, 200f, 0)
            val up = android.view.MotionEvent.obtain(t, t + 10, android.view.MotionEvent.ACTION_UP, 50f, 100f, 0)
            lowerWeb.dispatchTouchEvent(down)
            lowerWeb.dispatchTouchEvent(up)
            down.recycle()
            up.recycle()
            lowerWeb.scrollTo(0, 1400)
            lowerWeb.scrollTo(0, 2000)
        }
        rule.waitUntil(3_000) { bars.hidden }
    }

    @Test fun unmountingOverlayBeforeAsyncCloseStillClearsTemporaryProfile() {
        assumeTrue(WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE))
        val httpPort = startInteractiveHttpServer()
        val sameUuid = UUID.randomUUID().toString()
        val transport = object : ForwardTransport {
            override fun open(): ForwardTransport.Link = object : ForwardTransport.Link {
                @Volatile override var isOpen = true
                override fun tunnel(host: String, port: Int): PhoneForward.Tunnel = socketTunnel(port)
                override fun upgradeKey(): Remote.KeyUpgrade = Remote.KeyUpgrade.CURRENT
                override fun close() { isOpen = false }
            }
        }
        val pages = PanePages(
            connect = { error("SSH connect must not be called in scripted device test") },
            send = {},
            forwards = transport,
        )
        cleanups += { pages.close() }
        val showOverlay = androidx.compose.runtime.mutableStateOf(true)
        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Box(Modifier.fillMaxSize()) {
                    if (showOverlay.value) PaneOverlay(pages)
                }
            }
        }

        // 1. Open temporary page A and write both cookie and localStorage into its temporary profile
        offerForwardedPage(pages, sameUuid, "http://localhost:$httpPort/set-cookie", persistent = false, offer = 1)
        val firstShown = pages.shown.value.single()
        val firstUrl = firstShown.forward!!.url
        val firstProfileName = PageProfiles.temporaryName(PageProfiles.key(sameUuid, firstShown.instanceId))
        assertEquals("secret=leaked", awaitJs("document.getElementById('cookie')?.textContent || ''") { it == "secret=leaked" })
        rule.activity.runOnUiThread {
            findWebViews(rule.activity.window.decorView).single().evaluateJavascript("localStorage.setItem('k','leaked')", null)
        }
        assertEquals("leaked", awaitJs("localStorage.getItem('k') || ''") { it == "leaked" })

        // 2. Unmount PaneOverlay + PageWeb FIRST while A is STILL in pages.shown (leaving TerminalScreen before async close)
        rule.runOnUiThread { showOverlay.value = false }
        rule.waitUntil(5_000) {
            rule.onAllNodes(hasTestTag("pane-page")).fetchSemanticsNodes().isEmpty() && webViewCount() == 0
        }
        assertEquals("A must still be in pages.shown when overlay unmounted", 1, pages.shown.value.size)

        // 3. Now close pages asynchronously on a background thread (matching PresentStream.close())
        val closeDone = CountDownLatch(1)
        thread(isDaemon = true) {
            pages.close()
            closeDone.countDown()
        }
        assertTrue(closeDone.await(5, TimeUnit.SECONDS))

        // 4. Verify BOTH cookies AND web storage of the unmounted temporary profile are cleared!
        rule.waitUntil(5_000) {
            var left = "pending"
            rule.runOnUiThread {
                left = ProfileStore.getInstance().getProfile(firstProfileName)
                    ?.cookieManager?.getCookie(firstUrl).orEmpty()
            }
            !left.contains("secret")
        }
        val storageLeft = java.util.concurrent.atomic.AtomicReference<String?>("pending")
        val checkDone = CountDownLatch(1)
        rule.runOnUiThread {
            val probe = WebView(rule.activity).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                WebViewCompat.setProfile(this, firstProfileName)
                webViewClient = object : android.webkit.WebViewClient() {
                    override fun onPageFinished(view: WebView, url: String?) {
                        view.evaluateJavascript("localStorage.getItem('k') || ''") { raw ->
                            storageLeft.set(runCatching { (Json.parseToJsonElement(raw) as? JsonPrimitive)?.content }.getOrNull())
                            view.destroy()
                            checkDone.countDown()
                        }
                    }
                }
            }
            probe.loadDataWithBaseURL(firstUrl, "<!doctype html><html><body>ok</body></html>", "text/html", "utf-8", null)
        }
        assertTrue(checkDone.await(5, TimeUnit.SECONDS))
        assertEquals("web storage must be cleared after unmounted overlay async close", "", storageLeft.get())
    }

    @Test fun imageTapAndContinuingPointerStreamDoNotToggleBarsAfterCoverAndRegain() {
        // (a) Image page: tap starts GestureDetector double-tap confirmation (~300ms); cover + regain before it fires
        //     must cancel the pending tap so bars stay visible; a fresh tap after regain toggles bars cleanly.
        val barsHidden = androidx.compose.runtime.mutableStateOf(false)
        val isTop = androidx.compose.runtime.mutableStateOf(true)
        val showImage = androidx.compose.runtime.mutableStateOf(true)
        val imagePage = PresentationPage(
            page = UUID.randomUUID().toString(),
            token = "IMG",
            identity = "pic.png",
            source = PageSource.Image("/pic.png", width = 1, height = 1),
            javascript = false,
            navigation = false,
            browse = false,
            persistent = false,
        )
        val httpPort = startInteractiveHttpServer()
        val scrollPage = PresentationPage(
            page = UUID.randomUUID().toString(),
            token = "SCR",
            identity = "tall",
            source = PageSource.Url("http://127.0.0.1:$httpPort/tall"),
            javascript = true,
            navigation = false,
            browse = false,
            persistent = false,
        )
        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                if (showImage.value) {
                    dev.agdroid.ui.PageWeb(
                        page = imagePage,
                        fetch = { dev.agdroid.ssh.PageServeClient.Response("image/png", pngBytes) },
                        modifier = Modifier.fillMaxSize(),
                        showNavigation = false,
                        onBars = { barsHidden.value = it },
                        takesBack = isTop.value,
                    )
                } else {
                    dev.agdroid.ui.PageWeb(
                        page = scrollPage,
                        fetch = { error("unused") },
                        modifier = Modifier.fillMaxSize(),
                        showNavigation = false,
                        onBars = { barsHidden.value = it },
                        takesBack = isTop.value,
                    )
                }
            }
        }
        rule.waitUntil(5_000) { webViewCount() == 1 }
        awaitVisualFrame(webViewIndex = 0)

        // (a1) Tap image while top -> cover and regain immediately BEFORE GestureDetector's onSingleTapConfirmed fires,
        //      wait past double-tap confirmation timeout (~300ms) -> pre-cover tap MUST NOT toggle bars!
        fun tapImage() {
            val wv = findWebViews(rule.activity.window.decorView).single()
            val t = android.os.SystemClock.uptimeMillis()
            val down = android.view.MotionEvent.obtain(t, t, android.view.MotionEvent.ACTION_DOWN, 120f, 120f, 0)
            val up = android.view.MotionEvent.obtain(t, t + 20, android.view.MotionEvent.ACTION_UP, 120f, 120f, 0)
            wv.dispatchTouchEvent(down)
            wv.dispatchTouchEvent(up)
            down.recycle()
            up.recycle()
        }
        rule.runOnUiThread {
            tapImage()
            isTop.value = false
        }
        rule.waitForIdle()
        rule.runOnUiThread { isTop.value = true }
        rule.waitForIdle()
        android.os.SystemClock.sleep(500)
        rule.waitForIdle()
        assertFalse("pre-cover image tap confirmation must not hide bars after regain", barsHidden.value)

        // (a2) Fresh tap INSIDE the previous tap's double-tap window (<300ms) right after cover + regain MUST toggle bars
        //      (proves GestureDetector was reset so mPreviousUpEvent does not swallow the fresh tap as a double-tap!).
        rule.runOnUiThread {
            tapImage()
            isTop.value = false
        }
        rule.waitForIdle()
        rule.runOnUiThread { isTop.value = true }
        rule.waitForIdle()
        // Immediately tap again at the exact same coordinates WITHOUT sleeping past the double-tap timeout!
        rule.runOnUiThread { tapImage() }
        rule.waitUntil(3_000) { barsHidden.value }

        // (b) Continuing pointer stream across cover & regain: DOWN before cover -> cover -> regain -> delayed UP
        //     must NOT rearm fling window; scroll after that delayed UP must leave bars visible until a fresh DOWN!
        rule.runOnUiThread {
            barsHidden.value = false
            isTop.value = true
            showImage.value = false
        }
        assertEquals("TALL", awaitJs("document.getElementById('tall')?.textContent || ''") { it == "TALL" })
        awaitVisualFrame(webViewIndex = 0)
        lateinit var scrollWeb: WebView
        rule.runOnUiThread {
            scrollWeb = findWebViews(rule.activity.window.decorView).single()
            scrollWeb.scrollTo(0, 100) // seed lastHeight
            val t = android.os.SystemClock.uptimeMillis()
            val down = android.view.MotionEvent.obtain(t, t, android.view.MotionEvent.ACTION_DOWN, 80f, 200f, 0)
            scrollWeb.dispatchTouchEvent(down)
            down.recycle()
            isTop.value = false
        }
        rule.waitForIdle()
        rule.runOnUiThread { isTop.value = true }
        rule.waitForIdle()
        // Deliver delayed UP belonging to the pre-cover DOWN, then scroll -> bars MUST stay visible!
        rule.runOnUiThread {
            val t = android.os.SystemClock.uptimeMillis()
            val up = android.view.MotionEvent.obtain(t - 50, t, android.view.MotionEvent.ACTION_UP, 80f, 100f, 0)
            scrollWeb.dispatchTouchEvent(up)
            up.recycle()
            scrollWeb.scrollTo(0, 700)
        }
        rule.waitForIdle()
        assertFalse("delayed UP from pre-cover pointer stream must not rearm fling bar hiding", barsHidden.value)

        // Fresh DOWN -> UP -> scroll DOES hide bars
        rule.runOnUiThread {
            val t = android.os.SystemClock.uptimeMillis()
            val down = android.view.MotionEvent.obtain(t, t, android.view.MotionEvent.ACTION_DOWN, 80f, 200f, 0)
            val up = android.view.MotionEvent.obtain(t, t + 15, android.view.MotionEvent.ACTION_UP, 80f, 100f, 0)
            scrollWeb.dispatchTouchEvent(down)
            scrollWeb.dispatchTouchEvent(up)
            down.recycle()
            up.recycle()
            scrollWeb.scrollTo(0, 1400)
        }
        rule.waitUntil(3_000) { barsHidden.value }
    }

    @Test fun unrelatedTunnelErrorNeverTriggersUpgradeAndReloadSurvivesOnePixelMove() {
        val httpPort = startHttpServer(title = "Recovered", bodyText = "RECOVERED_HTML_OK")
        val opens = AtomicInteger(0)
        val upgrades = AtomicInteger(0)
        val allowNow = AtomicBoolean(false)

        val transport = object : ForwardTransport {
            override fun open(): ForwardTransport.Link {
                opens.incrementAndGet()
                return object : ForwardTransport.Link {
                    @Volatile override var isOpen = true
                    override fun tunnel(host: String, port: Int): PhoneForward.Tunnel {
                        if (!allowNow.get()) {
                            throw IOException("Could not open channel (The server refused to open the channel (SSH_OPEN_CONNECT_FAILED, 'Connection refused'))")
                        }
                        return socketTunnel(port)
                    }
                    override fun upgradeKey(): Remote.KeyUpgrade {
                        upgrades.incrementAndGet()
                        return Remote.KeyUpgrade.CHANGED
                    }
                    override fun close() { isOpen = false }
                }
            }
        }

        val pages = mountPages(transport)
        openLinkAndWaitMounted(pages, "http://localhost:$httpPort/")

        rule.waitUntil(10_000) {
            rule.onAllNodes(hasTestTag("page-error-reload")).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithTag("page-error-reload").assertIsDisplayed()
        assertEquals(0, upgrades.get())
        assertEquals(1, opens.get())

        // Switch transport to success and inject DOWN -> 1 px MOVE -> UP on Reload (must NOT cancel click!)
        allowNow.set(true)
        rule.onNodeWithTag("page-error-reload").performTouchInput {
            down(center)
            moveBy(Offset(1f, 0f))
            up()
        }

        val domProbe = "(() => (document.getElementById('heading')?.textContent || '') + '|' + (document.getElementById('fetched')?.textContent || ''))()"
        assertEquals("RECOVERED_HTML_OK|FETCH_PAYLOAD_OK+PART2", awaitJs(domProbe) { it == "RECOVERED_HTML_OK|FETCH_PAYLOAD_OK+PART2" })
        rule.onNodeWithTag("page-error").assertDoesNotExist()
        assertEquals(0, upgrades.get())
        assertEquals(1, opens.get())
    }

    @Test fun replacingPageDuringUpgradeIgnoresStaleCompletion() {
        val firstPort = startHttpServer(title = "First", bodyText = "FIRST_PAGE")
        val secondPort = startHttpServer(title = "Second", bodyText = "SECOND_PAGE_OK", dataText = "SECOND_DATA")
        val opens = AtomicInteger(0)
        val upgrades = AtomicInteger(0)
        val upgradeEntered = CountDownLatch(1)
        val releaseUpgrade = CountDownLatch(1)
        val upgradeSettled = CountDownLatch(1)

        val transport = object : ForwardTransport {
            override fun open(): ForwardTransport.Link {
                opens.incrementAndGet()
                return object : ForwardTransport.Link {
                    @Volatile override var isOpen = true
                    override fun tunnel(host: String, port: Int): PhoneForward.Tunnel {
                        if (port == firstPort) throw ForwardProhibited()
                        return socketTunnel(port)
                    }
                    override fun upgradeKey(): Remote.KeyUpgrade {
                        upgrades.incrementAndGet()
                        upgradeEntered.countDown()
                        releaseUpgrade.await(10, TimeUnit.SECONDS)
                        return Remote.KeyUpgrade.CURRENT
                    }
                    override fun close() { isOpen = false }
                }
            }
        }

        val pages = mountPages(transport)
        pages.onForwardUpgradeSettled = { upgradeSettled.countDown() }
        openLinkAndWaitMounted(pages, "http://localhost:$firstPort/")
        rule.waitUntil(10_000) { upgradeEntered.count == 0L }

        assertTrue(pages.openLink("http://localhost:$secondPort/"))
        val secondProbe = "(() => (document.getElementById('heading')?.textContent || '') + '|' + (document.getElementById('fetched')?.textContent || ''))()"
        assertEquals("SECOND_PAGE_OK|SECOND_DATA+PART2", awaitJs(secondProbe) { it == "SECOND_PAGE_OK|SECOND_DATA+PART2" })

        releaseUpgrade.countDown()
        assertTrue(upgradeSettled.await(5, TimeUnit.SECONDS))
        rule.waitForIdle()

        rule.onNodeWithTag("page-error").assertDoesNotExist()
        assertEquals("SECOND_PAGE_OK|SECOND_DATA+PART2", evalJs(secondProbe))
        assertEquals(1, upgrades.get())
        assertEquals(1, opens.get())
    }

    @Test fun closingTopImageBeforeTapDeadlineDoesNotHideLowerPageBars() {
        val httpPort = startInteractiveHttpServer()
        val bars = PageBars()
        val lowerId = UUID.randomUUID().toString()
        val imageId = UUID.randomUUID().toString()
        val imagePage = PresentationPage(
            page = imageId,
            token = "IMG-TOP",
            identity = "pic.png",
            source = PageSource.Image("/pic.png", width = 1, height = 1),
            javascript = false,
            navigation = false,
            browse = false,
            persistent = false,
        )
        val showTopImage = androidx.compose.runtime.mutableStateOf(true)
        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Box(Modifier.fillMaxSize()) {
                    dev.agdroid.ui.PageWeb(
                        page = PresentationPage(lowerId, "L", "lower", PageSource.Url("http://127.0.0.1:$httpPort/tall"), true, false, false, false),
                        fetch = { error("unused") },
                        modifier = Modifier.fillMaxSize(),
                        showNavigation = false,
                        onBars = { if (!showTopImage.value) bars.hidden = it },
                        takesBack = !showTopImage.value,
                    )
                    if (showTopImage.value) {
                        dev.agdroid.ui.PageWeb(
                            page = imagePage,
                            fetch = { dev.agdroid.ssh.PageServeClient.Response("image/png", pngBytes) },
                            modifier = Modifier.fillMaxSize(),
                            showNavigation = false,
                            onBars = { bars.hidden = it },
                            takesBack = true,
                        )
                    }
                }
            }
        }
        rule.waitUntil(5_000) { webViewCount() == 2 }
        awaitVisualFrame(webViewIndex = 1)
        assertFalse(bars.hidden)

        // Tap top image (DOWN + UP), then IMMEDIATELY close/unmount top image BEFORE ~300ms single-tap confirmation!
        rule.runOnUiThread {
            val topImageWeb = findWebViews(rule.activity.window.decorView).last()
            val t = android.os.SystemClock.uptimeMillis()
            val down = android.view.MotionEvent.obtain(t, t, android.view.MotionEvent.ACTION_DOWN, 120f, 120f, 0)
            val up = android.view.MotionEvent.obtain(t, t + 20, android.view.MotionEvent.ACTION_UP, 120f, 120f, 0)
            topImageWeb.dispatchTouchEvent(down)
            topImageWeb.dispatchTouchEvent(up)
            down.recycle()
            up.recycle()
            showTopImage.value = false
        }
        rule.waitUntil(5_000) { webViewCount() == 1 }
        // Wait past Android's double-tap confirmation deadline (~300ms) -> lower page's bars MUST stay visible!
        android.os.SystemClock.sleep(500)
        rule.waitForIdle()
        assertFalse("closing top image before tap deadline must not hide lower page's bars", bars.hidden)
    }
}
