package dev.agdroid.device

import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.agdroid.core.HostLook
import dev.agdroid.core.MarkdownLinks
import dev.agdroid.core.PageOrigin
import dev.agdroid.core.PageSource
import dev.agdroid.core.PageTheme
import dev.agdroid.core.Presentation
import dev.agdroid.core.PresentationPage
import dev.agdroid.ssh.PageServeClient
import dev.agdroid.ssh.PanePages
import dev.agdroid.ui.AgTheme
import dev.agdroid.ui.Appearance
import dev.agdroid.ui.PageWeb
import dev.agdroid.ui.PaneOverlay
import dev.agdroid.ui.TextController
import dev.agdroid.ui.TextPageView
import dev.agdroid.ui.ThemeMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Real Android Chromium WebView verification for host theme propagation (W18b):
 * - HostLook foreground, 16-color palette, and effective background in pane overlay WebViews
 * - Live appearance updates without reloading (preserving linked doc, form input, scroll, history)
 * - Next navigation carries updated theme
 * - JS-off pages never execute author scripts (CSP nonce on file pages; JS disabled on URL/document)
 * - Explicit page background override (valid accepted, invalid rejected) & opposing light/dark themes
 * - Standalone pages keep phone/app colors and follow app theme live
 */
@RunWith(AndroidJUnit4::class)
class PageHostThemePropagationDeviceTest {
    @get:Rule val rule = createComposeRule()

    private val instr = InstrumentationRegistry.getInstrumentation()
    private lateinit var savedTheme: ThemeMode
    private val servers = mutableListOf<LocalHttpServer>()

    private val darkPalette = listOf(
        "#45475a", "#f38ba8", "#a6e3a1", "#f9e2af",
        "#89b4fa", "#f5c2e7", "#94e2d5", "#bac2de",
        "#585b70", "#f38ba8", "#a6e3a1", "#f9e2af",
        "#89b4fa", "#f5c2e7", "#94e2d5", "#a6adc8",
    )
    private val darkLook = HostLook(
        foreground = "#cdd6f4",
        background = "#1e1e2e",
        palette = darkPalette,
    )

    private val lightPalette = listOf(
        "#111111", "#cf222e", "#116329", "#4d2d00",
        "#0969da", "#8250df", "#1b7c83", "#57606a",
        "#6e7781", "#a40e26", "#1a7f37", "#633c01",
        "#218bff", "#a475f9", "#3192aa", "#8c959f",
    )
    private val lightLook = HostLook(
        foreground = "#24292f",
        background = "#fafafa",
        palette = lightPalette,
    )

    @Before fun setUp() {
        savedTheme = Appearance.theme.value
    }

    @After fun tearDown() {
        servers.forEach { it.close() }
        servers.clear()
        instr.runOnMainSync { Appearance.theme.value = savedTheme }
    }

    private fun startServer(routes: Map<String, String>): LocalHttpServer =
        LocalHttpServer(routes).also { servers += it }

    private fun findWebView(root: View): WebView? = root as? WebView
        ?: (root as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { findWebView(g.getChildAt(it)) } }

    private fun awaitWebView(exclude: WebView? = null, rootRef: () -> View?): WebView {
        var found: WebView? = null
        rule.waitUntil(10_000) {
            instr.runOnMainSync {
                val w = rootRef()?.rootView?.let(::findWebView)
                if (w != null && w !== exclude) found = w
            }
            found != null
        }
        return found!!
    }

    private fun jsEnabled(web: WebView): Boolean {
        var enabled = false
        instr.runOnMainSync { enabled = web.settings.javaScriptEnabled }
        return enabled
    }

    private fun evalJson(web: WebView, expr: String): String {
        val q = LinkedBlockingQueue<String>()
        instr.runOnMainSync {
            val was = web.settings.javaScriptEnabled
            if (!was) web.settings.javaScriptEnabled = true
            web.evaluateJavascript(expr) {
                if (!was) web.settings.javaScriptEnabled = false
                q.offer(it ?: "null")
            }
        }
        return q.poll(5, TimeUnit.SECONDS) ?: "null"
    }

    private fun hasPaintedColor(web: WebView, r: Int, g: Int, b: Int, tol: Int = 12): Boolean {
        val loc = IntArray(2)
        var w = 0
        var h = 0
        instr.runOnMainSync {
            web.getLocationOnScreen(loc)
            w = web.width
            h = web.height
        }
        if (w <= 0 || h <= 0) return false
        val bmp = instr.uiAutomation.takeScreenshot() ?: return false
        try {
            val x0 = loc[0].coerceIn(0, bmp.width - 1)
            val y0 = loc[1].coerceIn(0, bmp.height - 1)
            val x1 = (loc[0] + w).coerceAtMost(bmp.width)
            val y1 = (loc[1] + h).coerceAtMost(bmp.height)
            var y = y0
            while (y < y1) {
                var x = x0
                while (x < x1) {
                    val px = bmp.getPixel(x, y)
                    if (kotlin.math.abs(android.graphics.Color.red(px) - r) <= tol &&
                        kotlin.math.abs(android.graphics.Color.green(px) - g) <= tol &&
                        kotlin.math.abs(android.graphics.Color.blue(px) - b) <= tol
                    ) return true
                    x += 4
                }
                y += 4
            }
            return false
        } finally {
            bmp.recycle()
        }
    }

    private fun evalString(web: WebView, expr: String): String {
        val raw = evalJson(web, expr)
        return runCatching { (Json.parseToJsonElement(raw) as JsonPrimitive).content }.getOrDefault(raw)
    }

    private fun readThemeSnapshot(web: WebView): JsonObject? {
        val raw = evalString(
            web,
            """JSON.stringify((() => {
              const s = getComputedStyle(document.documentElement);
              const p = [];
              for (let i = 0; i < 16; i++) p.push(s.getPropertyValue('--agterm-color-' + i).trim());
              return {
                bg: s.getPropertyValue('--agterm-background').trim(),
                fg: s.getPropertyValue('--agterm-foreground').trim(),
                scheme: s.colorScheme,
                prefersDark: window.matchMedia('(prefers-color-scheme: dark)').matches,
                prefersLight: window.matchMedia('(prefers-color-scheme: light)').matches,
                color: s.color,
                backgroundColor: s.backgroundColor,
                palette: p,
                path: location.pathname,
                href: location.href,
                scrollY: Math.round(window.scrollY)
              };
            })())""",
        )
        return runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull()
    }

    private fun awaitTheme(web: WebView, label: String = "theme", predicate: (JsonObject) -> Boolean): JsonObject {
        var last: JsonObject? = null
        try {
            rule.waitUntil(10_000) {
                val snap = readThemeSnapshot(web)
                if (snap != null) last = snap
                snap != null && predicate(snap)
            }
        } catch (t: Throwable) {
            throw AssertionError("awaitTheme($label) timed out; last=$last", t)
        }
        return last!!
    }

    private fun awaitCondition(
        timeoutMs: Long = 10_000,
        describe: () -> String = { "condition" },
        predicate: () -> Boolean,
    ) {
        try {
            rule.waitUntil(timeoutMs) { predicate() }
        } catch (t: Throwable) {
            throw AssertionError("awaitCondition timed out: ${describe()}", t)
        }
    }

    private fun JsonObject.str(k: String) = this[k]?.jsonPrimitive?.content.orEmpty()
    private fun JsonObject.bool(k: String) = this[k]?.jsonPrimitive?.content == "true"
    private fun JsonObject.paletteList() =
        (this["palette"] as? kotlinx.serialization.json.JsonArray)?.map { it.jsonPrimitive.content }.orEmpty()

    @Test fun paneOverlayUrlPageGetsHostLookPreservesFormAndHistoryAndUpdatesNextNavigation() {
        val spacer = "<div style='height:1800px'></div>"
        val server = startServer(
            mapOf(
                "/one" to "<!doctype html><html><head><title>One</title></head><body><h1>One</h1><a id='next' href='/two'>two</a></body></html>",
                "/two" to "<!doctype html><html><head><title>Two</title></head><body><script>window.__boot=(window.__boot||0)+1;</script><h1>Two</h1><input id='note' value=''><a id='next' href='/three'>three</a>$spacer</body></html>",
                "/three" to "<!doctype html><html><head><title>Three</title></head><body><h1>Three</h1></body></html>",
            ),
        )
        val pane = "11111111-1111-1111-1111-111111111111"
        val pageId = "22222222-2222-2222-2222-222222222222"
        val pages = PanePages(connect = { error("url page needs no ssh") }, send = {})
        val page = PresentationPage(
            page = pageId,
            token = "T",
            identity = "127.0.0.1",
            source = PageSource.Url("http://127.0.0.1:${server.port}/one"),
            javascript = true,
            navigation = true,
            browse = true,
        )
        pages.request(Presentation.Frame.PageRequest(1, 1, pageId, 1, pane, page), leading = true, pane = pane)

        // Start with opposing light phone theme + dark terminal HostLook
        Appearance.theme.value = ThemeMode.LIGHT
        var hostLook by mutableStateOf<HostLook?>(darkLook)
        var root: View? = null
        rule.setContent {
            root = LocalView.current
            AgTheme {
                Box(Modifier.fillMaxSize()) {
                    PaneOverlay(pages, hostLook = hostLook)
                }
            }
        }

        val web = awaitWebView { root }
        val snap1 = awaitTheme(web) { it.str("path") == "/one" && it.str("bg") == "#1e1e2e" && it.bool("prefersDark") }
        assertEquals("#cdd6f4", snap1.str("fg"))
        assertEquals(darkPalette, snap1.paletteList())
        assertTrue("prefers-color-scheme: dark under light phone + dark HostLook", snap1.bool("prefersDark"))

        // Browser-initiated navigation /one -> /two builds a non-skippable WebView back-history entry
        // (programmatic link.click() without user gesture triggers Chromium's history-manipulation intervention).
        instr.runOnMainSync { web.loadUrl("http://127.0.0.1:${server.port}/two") }
        awaitTheme(web, "nav /two") { it.str("path") == "/two" && it.str("bg") == "#1e1e2e" }
        awaitCondition(describe = { "canGoBack after /two" }) {
            var back = false
            instr.runOnMainSync { back = web.canGoBack() }
            back
        }

        // Fill form input and scroll down on /two
        evalJson(web, "document.getElementById('note').value='kept-form-value'; window.scrollTo(0, 420);")
        awaitCondition {
            evalString(web, "document.getElementById('note').value") == "kept-form-value" &&
                evalString(web, "String(Math.round(window.scrollY))").toInt() > 0
        }
        val twoHitsBefore = server.hits("/two")

        // Flip both phone theme (DARK) and terminal HostLook (LIGHT) LIVE — opposing dark phone + light HostLook!
        instr.runOnMainSync {
            Appearance.theme.value = ThemeMode.DARK
            hostLook = lightLook
        }

        val snap2 = awaitTheme(web) { it.str("bg") == "#fafafa" && it.bool("prefersLight") }
        assertEquals("#24292f", snap2.str("fg"))
        assertEquals(lightPalette, snap2.paletteList())
        assertTrue("prefers-color-scheme: light under dark phone + light HostLook", snap2.bool("prefersLight"))
        assertEquals("/two", snap2.str("path"))
        assertEquals("kept-form-value", evalString(web, "document.getElementById('note').value"))
        assertEquals("1", evalString(web, "String(window.__boot)"))
        assertEquals(twoHitsBefore, server.hits("/two"))
        assertTrue("scroll position preserved", evalString(web, "String(Math.round(window.scrollY))").toInt() > 0)
        var canBackAfter = false
        instr.runOnMainSync { canBackAfter = web.canGoBack() }
        assertTrue("history survived live appearance update", canBackAfter)

        // Next navigation /two -> /three must immediately carry updated Light HostLook
        instr.runOnMainSync { web.loadUrl("http://127.0.0.1:${server.port}/three") }
        val snap3 = awaitTheme(web, "nav /three") { it.str("path") == "/three" && it.str("bg") == "#fafafa" }
        assertEquals("#24292f", snap3.str("fg"))
        assertEquals(lightPalette, snap3.paletteList())

        // Going back to /two must still show updated Light HostLook
        instr.runOnMainSync { web.goBack() }
        val snapBack = awaitTheme(web, "goBack /two") { it.str("path") == "/two" && it.str("bg") == "#fafafa" }
        assertEquals("#24292f", snapBack.str("fg"))
    }

    @Test fun jsOffFilePageUpdatesLiveAndNextNavigationWhileBlockingAllAuthorScripts() {
        val evilServer = startServer(
            mapOf(
                "/evil" to "<!doctype html><html><body><p id='mark'>evil-post-ran</p><script>document.getElementById('mark').textContent='evil-script-ran'</script></body></html>",
            ),
        )
        val bridgeReceived = CopyOnWriteArrayList<String>()
        val pageHits = AtomicInteger(0)
        fun doc(name: String, nextHref: String?): String = """<!doctype html><html><head><title>$name</title>
            <style>
              #mq { color: rgb(1, 2, 3); }
              @media (prefers-color-scheme: dark) { #mq { color: rgb(10, 20, 30); } }
              @media (prefers-color-scheme: light) { #mq { color: rgb(200, 210, 220); } }
            </style></head><body>
            <p id="doc">$name</p>
            <p id="mq">mq</p>
            <p id="mark">untouched</p>
            <script>document.getElementById('mark').textContent='script-ran';</script>
            <img src="missing.png" onerror="document.getElementById('mark').textContent='onerror-ran'">
            <iframe srcdoc="<script>parent.document.getElementById('mark').textContent='iframe-ran'</script>"></iframe>
            <form id="post-evil" method="POST" action="http://127.0.0.1:${evilServer.port}/evil"><button id="post-go" type="submit">post</button></form>
            <input id="field" value="">
            <button id="act" type="button" data-agterm="session.notify" data-agterm-args='{"text":"ok"}' data-agterm-into="#out">act</button>
            <p id="out"></p>
            ${nextHref?.let { "<a id='next' href='$it'>next</a>" }.orEmpty()}
            <div style="height:1800px"></div>
            </body></html>"""

        val files = mapOf(
            "/docs/a.html" to doc("doc-a", "b.html"),
            "/docs/b.html" to doc("doc-b", "c.html"),
            "/docs/c.html" to doc("doc-c", null),
        )
        val filePage = PresentationPage(
            page = "33333333-3333-3333-3333-333333333333",
            token = "T",
            identity = "a.html",
            source = PageSource.File("/docs/a.html", "/docs"),
            javascript = false,
            navigation = true,
        )

        // Opposing light phone + dark HostLook
        Appearance.theme.value = ThemeMode.LIGHT
        var hostLook by mutableStateOf<HostLook?>(darkLook)
        var root: View? = null
        rule.setContent {
            root = LocalView.current
            AgTheme {
                PageWeb(
                    page = filePage,
                    fetch = { path ->
                        if (path == "/docs/b.html") pageHits.incrementAndGet()
                        val html = files[path] ?: error("404 $path")
                        PageServeClient.Response("text/html", html.toByteArray())
                    },
                    bridge = { req ->
                        bridgeReceived += req
                        """{"ok":true,"result":{"text":"bridge-ok"}}"""
                    },
                    hostLook = hostLook,
                )
            }
        }

        val web = awaitWebView { root }
        val snapA = awaitTheme(web) { it.str("path").endsWith("/docs/a.html") && it.str("bg") == "#1e1e2e" && it.bool("prefersDark") }
        assertEquals("dark", snapA.str("scheme"))
        assertEquals("#cdd6f4", snapA.str("fg"))
        assertEquals("rgb(205, 214, 244)", snapA.str("color"))
        assertEquals("rgb(30, 30, 46)", snapA.str("backgroundColor"))
        assertEquals("rgb(10, 20, 30)", evalString(web, "getComputedStyle(document.getElementById('mq')).color"))
        assertEquals(darkPalette, snapA.paletteList())
        assertEquals("untouched", evalString(web, "document.getElementById('mark').textContent"))

        // Cross-origin form POST must be blocked (CSP form-action + shouldInterceptRequest 403)
        evalJson(web, "document.getElementById('post-go').click()")
        rule.waitForIdle()
        assertEquals(0, evilServer.hits("/evil"))
        assertTrue(evalString(web, "location.pathname").endsWith("/docs/a.html"))
        assertEquals("untouched", evalString(web, "document.getElementById('mark').textContent"))

        // Browser-initiated navigation to linked document b.html builds a non-skippable history entry
        instr.runOnMainSync { web.loadUrl(PageOrigin.url(filePage.page, "/docs/b.html")) }
        awaitTheme(web, "nav /docs/b.html") { it.str("path").endsWith("/docs/b.html") && it.str("bg") == "#1e1e2e" }
        awaitCondition(describe = { "canGoBack after /docs/b.html" }) {
            var back = false
            instr.runOnMainSync { back = web.canGoBack() }
            back
        }
        evalJson(web, "document.getElementById('field').value='state-on-b'; window.scrollTo(0, 350);")
        awaitCondition {
            evalString(web, "document.getElementById('field').value") == "state-on-b" &&
                evalString(web, "String(Math.round(window.scrollY))").toInt() > 0
        }
        val hitsBefore = pageHits.get()

        // Switch LIVE to opposing dark phone + light HostLook
        instr.runOnMainSync {
            Appearance.theme.value = ThemeMode.DARK
            hostLook = lightLook
        }

        val snapB = awaitTheme(web) { it.str("bg") == "#fafafa" && it.str("scheme") == "light" && it.bool("prefersLight") }
        assertEquals("#24292f", snapB.str("fg"))
        assertEquals("rgb(36, 41, 47)", snapB.str("color"))
        assertEquals("rgb(250, 250, 250)", snapB.str("backgroundColor"))
        assertEquals("rgb(200, 210, 220)", evalString(web, "getComputedStyle(document.getElementById('mq')).color"))
        assertEquals(lightPalette, snapB.paletteList())
        assertTrue("linked document preserved", snapB.str("path").endsWith("/docs/b.html"))
        assertEquals("state-on-b", evalString(web, "document.getElementById('field').value"))
        assertEquals("no reload fetch on theme change", hitsBefore, pageHits.get())
        assertTrue("scroll preserved", evalString(web, "String(Math.round(window.scrollY))").toInt() > 0)
        var canBack = false
        instr.runOnMainSync { canBack = web.canGoBack() }
        assertTrue("history preserved", canBack)
        assertEquals("untouched", evalString(web, "document.getElementById('mark').textContent"))

        // Verify data-agterm bridge still works on JS-off page after live theme change
        evalJson(web, "document.getElementById('act').click()")
        awaitCondition { evalString(web, "document.getElementById('out').textContent") == "bridge-ok" }
        assertTrue(bridgeReceived.isNotEmpty())

        // Next navigation b.html -> c.html carries updated Light HostLook AND still blocks author scripts
        evalJson(web, "document.getElementById('next').click()")
        val snapC = awaitTheme(web) { it.str("path").endsWith("/docs/c.html") && it.str("bg") == "#fafafa" }
        assertEquals("light", snapC.str("scheme"))
        assertEquals("#24292f", snapC.str("fg"))
        assertEquals(lightPalette, snapC.paletteList())
        assertEquals("untouched", evalString(web, "document.getElementById('mark').textContent"))
    }

    @Test fun jsOffUrlPageNeverEnablesJavaScriptOrReloadsAndUpdatesPrefersColorScheme() {
        val server = startServer(
            mapOf(
                "/safe" to """<!doctype html><html><head><title>Safe</title>
                    <style>
                      html,body{margin:0;padding:0}
                      #swatch{position:fixed;top:8px;left:8px;width:96px;height:48px;background:rgb(128,128,128)}
                      @media (prefers-color-scheme: dark){#swatch{background:rgb(10,40,220)}}
                      @media (prefers-color-scheme: light){#swatch{background:rgb(240,180,10)}}
                      #script-flag{position:fixed;top:64px;left:8px;width:96px;height:48px;background:rgb(0,200,100)}
                    </style></head><body>
                    <div id="swatch"></div>
                    <div id="script-flag"></div>
                    <script>document.getElementById('script-flag').style.background='rgb(255,0,0)'</script>
                    </body></html>""",
            ),
        )
        val urlPage = PresentationPage(
            page = "44444444-4444-4444-4444-444444444444",
            token = "T",
            identity = "127.0.0.1",
            source = PageSource.Url("http://127.0.0.1:${server.port}/safe"),
            javascript = false,
            navigation = true,
        )
        var loadedCount by mutableStateOf(0)
        var hostLook by mutableStateOf<HostLook?>(darkLook)
        var root: View? = null
        Appearance.theme.value = ThemeMode.LIGHT
        rule.setContent {
            root = LocalView.current
            AgTheme {
                PageWeb(
                    page = urlPage,
                    fetch = { error("no fetch") },
                    onLoad = { load, _ -> if (load.load == "loaded") loadedCount++ },
                    hostLook = hostLook,
                )
            }
        }
        val web = awaitWebView { root }
        awaitCondition(describe = { "loadedCount=$loadedCount" }) { loadedCount >= 1 }
        assertFalse("JS must stay off on JS-off URL page", jsEnabled(web))
        // Verify prefers-color-scheme: dark (blue swatch) and zero author script execution (green flag, never red)
        awaitCondition(describe = { "dark swatch blue=${hasPaintedColor(web, 10, 40, 220)} green=${hasPaintedColor(web, 0, 200, 100)} red=${hasPaintedColor(web, 255, 0, 0)}" }) {
            hasPaintedColor(web, 10, 40, 220) && hasPaintedColor(web, 0, 200, 100)
        }
        assertFalse("author script must not run", hasPaintedColor(web, 255, 0, 0))
        val hitsBefore = server.hits("/safe")

        instr.runOnMainSync {
            Appearance.theme.value = ThemeMode.DARK
            hostLook = lightLook
        }
        // Verify prefers-color-scheme updates live to light (amber swatch) without reload or enabling JS
        awaitCondition(describe = { "light swatch amber=${hasPaintedColor(web, 240, 180, 10)} blue=${hasPaintedColor(web, 10, 40, 220)}" }) {
            hasPaintedColor(web, 240, 180, 10) && !hasPaintedColor(web, 10, 40, 220)
        }
        assertFalse("JS must remain strictly off after live theme update", jsEnabled(web))
        assertEquals("JS-off URL page must not reload on theme change", hitsBefore, server.hits("/safe"))
        assertFalse("author script never ran after theme change", hasPaintedColor(web, 255, 0, 0))
        assertTrue("untouched green script-flag remains painted", hasPaintedColor(web, 0, 200, 100))
    }

    @Test fun documentPageUpdatesThemeInPlacePreservesNoscriptAndBlocksScripts() {
        // Real <head> with leading comment before doctype (standards mode), active Trusted Types CSP, print-only CSS,
        // cascade order, open & closed declarative shadow roots containing <noscript>, and <noscript> containing a declarative shadow root.
        val docHtml = """<!-- leading comment -->
<!doctype html><html><head>
            <meta http-equiv="Content-Security-Policy" content="require-trusted-types-for 'script'; trusted-types 'none'">
            <style>noscript .fallback { color: rgb(200, 10, 10); }</style>
            <style>noscript .fallback { color: rgb(12, 134, 56); } :nth-child(1 of noscript) > .fallback { font-weight: 700; } [data-mode="noscript"] { background-color: rgb(33, 44, 55); } .\+noscript { color: rgb(44, 55, 66); } noscripté-widget { color: rgb(55, 66, 77); }</style>
            <style media="print">noscript .fallback { display: none; }</style>
            </head><body>
            <header><h1>Doc</h1></header>
            <p id="esc" class="+noscript">esc</p>
            <noscripté-widget id="uni">uni</noscripté-widget>
            <div id="sd"><template shadowrootmode="open"><style>noscript .s { color: rgb(11, 22, 33); }</style><noscript><p id="sd-ns" class="s">shadow-fallback</p></noscript></template></div>
            <div id="closed-sd"><template shadowrootmode="closed"><noscript><div style="position:fixed;top:8px;right:8px;width:64px;height:32px;background:rgb(255,0,128)"></div></noscript></template></div>
            <noscript><p id="ns" class="fallback" data-mode="noscript">doc-noscript-fallback</p><script>window.__nsRan=true</script><img src="missing.png" onerror="window.__nsErr=true"></noscript>
            <noscript><div id="ns-sd"><template shadowrootmode="open"><div id="ns-sd-inner" style="position:fixed;top:48px;right:8px;width:64px;height:32px;background:rgb(0,220,120)">nested-shadow</div></template></div></noscript>
            <p id="mark">untouched</p>
            <script>document.getElementById('mark').textContent='doc-script-ran'</script>
            <img src="missing.png" onerror="document.getElementById('mark').textContent='doc-onerror-ran'">
            <iframe srcdoc="<script>parent.document.getElementById('mark').textContent='doc-frame-ran'</script>"></iframe>
            <input id="doc-in" value="">
            <div style="height:1800px"></div>
            </body></html>"""
        // Second adversarial document: head-less with abrupt empty comment <!--> and stray-quote <head> attr.
        val adversarialDocHtml = """<!doctype html><!--><script>window.__earlyRan=true</script>--><head a=b" c=">"><script>window.__attrRan=true</script><body><p id="adv">ok</p></body>"""
        val docFetches = AtomicInteger(0)
        var loadedCount by mutableStateOf(0)
        var activeDoc by mutableStateOf(
            PresentationPage(
                page = "45454545-4545-4545-4545-454545454545",
                token = "T",
                identity = "doc.html",
                source = PageSource.Document("/doc.html"),
                javascript = false,
            ),
        )
        Appearance.theme.value = ThemeMode.LIGHT
        var hostLook by mutableStateOf<HostLook?>(darkLook)
        var root: View? = null
        rule.setContent {
            root = LocalView.current
            AgTheme {
                androidx.compose.runtime.key(activeDoc.page) {
                    PageWeb(
                        page = activeDoc,
                        fetch = { path ->
                            docFetches.incrementAndGet()
                            val body = if (path == "/adv.html") adversarialDocHtml else docHtml
                            PageServeClient.Response("text/html", body.toByteArray())
                        },
                        onLoad = { load, _ -> if (load.load == "loaded") loadedCount++ },
                        hostLook = hostLook,
                    )
                }
            }
        }
        val web = awaitWebView { root }
        awaitCondition(describe = { "initial loadedCount=$loadedCount" }) { loadedCount >= 1 }
        assertFalse("JS must be off at rest on Document page", jsEnabled(web))
        // Verify native <noscript> rendering in closed shadow root and <noscript>-nested declarative shadow root before any JS inspection
        awaitCondition(describe = { "initial swatches pink=${hasPaintedColor(web, 255, 0, 128)} green=${hasPaintedColor(web, 0, 220, 120)}" }) {
            hasPaintedColor(web, 255, 0, 128) && hasPaintedColor(web, 0, 220, 120)
        }

        val snap1 = awaitTheme(web, "doc dark") { it.str("bg") == "#1e1e2e" && it.bool("prefersDark") }
        assertEquals("dark", snap1.str("scheme"))
        assertEquals("#cdd6f4", snap1.str("fg"))
        assertEquals(darkPalette, snap1.paletteList())
        assertEquals("CSS1Compat", evalString(web, "document.compatMode"))
        // Verify Trusted Types is genuinely enforced by Chromium on this document
        assertEquals(
            "enforced",
            evalString(web, "(() => { try { document.createElement('div').innerHTML = 'x'; return 'bypassed'; } catch (e) { return 'enforced'; } })()"),
        )
        assertEquals("doc-noscript-fallback", evalString(web, "document.getElementById('ns')?.textContent || ''"))
        assertEquals("rgb(12, 134, 56)", evalString(web, "getComputedStyle(document.getElementById('ns')).color"))
        assertEquals("700", evalString(web, "getComputedStyle(document.getElementById('ns')).fontWeight"))
        assertEquals("rgb(33, 44, 55)", evalString(web, "getComputedStyle(document.getElementById('ns')).backgroundColor"))
        assertEquals("rgb(44, 55, 66)", evalString(web, "getComputedStyle(document.getElementById('esc')).color"))
        assertEquals("rgb(55, 66, 77)", evalString(web, "getComputedStyle(document.getElementById('uni')).color"))
        assertEquals("shadow-fallback", evalString(web, "document.getElementById('sd').shadowRoot.getElementById('sd-ns')?.textContent || ''"))
        assertEquals("rgb(11, 22, 33)", evalString(web, "getComputedStyle(document.getElementById('sd').shadowRoot.getElementById('sd-ns')).color"))
        assertEquals("nested-shadow", evalString(web, "document.getElementById('ns-sd').shadowRoot.getElementById('ns-sd-inner')?.textContent || ''"))
        assertEquals("untouched", evalString(web, "document.getElementById('mark').textContent"))
        assertEquals("false", evalString(web, "String(Boolean(window.__nsRan))"))
        assertEquals("false", evalString(web, "String(Boolean(window.__nsErr))"))

        evalJson(web, "document.getElementById('doc-in').value='kept-doc-input'; window.scrollTo(0, 360);")
        awaitCondition {
            evalString(web, "document.getElementById('doc-in').value") == "kept-doc-input" &&
                evalString(web, "String(Math.round(window.scrollY))").toInt() > 0
        }
        val fetchesBefore = docFetches.get()

        instr.runOnMainSync {
            Appearance.theme.value = ThemeMode.DARK
            hostLook = lightLook
        }
        val snap2 = awaitTheme(web, "doc light") { it.str("bg") == "#fafafa" && it.bool("prefersLight") }
        awaitCondition(describe = { "jsEnabled=${jsEnabled(web)}" }) { !jsEnabled(web) }
        assertEquals("light", snap2.str("scheme"))
        assertEquals("#24292f", snap2.str("fg"))
        assertEquals(lightPalette, snap2.paletteList())
        assertEquals("doc-noscript-fallback", evalString(web, "document.getElementById('ns')?.textContent || ''"))
        assertEquals("kept-doc-input", evalString(web, "document.getElementById('doc-in').value"))
        assertTrue("scroll preserved on document", evalString(web, "String(Math.round(window.scrollY))").toInt() > 0)
        assertEquals("no re-fetch on theme change", fetchesBefore, docFetches.get())
        assertEquals("untouched", evalString(web, "document.getElementById('mark').textContent"))
        assertFalse("JS returns to off after live theme update", jsEnabled(web))
        // Closed shadow DOM <noscript> and <noscript>-nested declarative shadow DOM remain visibly painted after live update
        awaitCondition(describe = { "post-update swatches pink=${hasPaintedColor(web, 255, 0, 128)} green=${hasPaintedColor(web, 0, 220, 120)} js=${jsEnabled(web)}" }) {
            hasPaintedColor(web, 255, 0, 128) && hasPaintedColor(web, 0, 220, 120)
        }

        // Verify adversarial malformed HTML still executes zero author scripts (HTTP CSP header independent of HTML parsing)
        instr.runOnMainSync {
            activeDoc = PresentationPage(
                page = "46464646-4646-4646-4646-464646464646",
                token = "T",
                identity = "adv.html",
                source = PageSource.Document("/adv.html"),
                javascript = false,
            )
        }
        val advWeb = awaitWebView(exclude = web) { root }
        awaitCondition { loadedCount >= 2 }
        assertFalse("JS off on adversarial document", jsEnabled(advWeb))
        awaitCondition { evalString(advWeb, "document.getElementById('adv')?.textContent || ''") == "ok" }
        assertFalse("JS stays off on adversarial document", jsEnabled(advWeb))
        assertEquals("false", evalString(advWeb, "String(Boolean(window.__earlyRan))"))
        assertEquals("false", evalString(advWeb, "String(Boolean(window.__attrRan))"))
    }

    @Test fun explicitBackgroundOverrideRejectedInvalidOverrideAndStandalonePhoneColors() {
        val html = "<!doctype html><html><head><title>Bg</title></head><body><p>hi</p></body></html>"
        var activePage by mutableStateOf(
            PresentationPage(
                page = "55555555-5555-5555-5555-555555555555",
                token = "T",
                identity = "bg.html",
                source = PageSource.File("/bg.html", null),
                javascript = false,
                backgroundColor = "#fdf6e3",
            ),
        )
        var hostLook by mutableStateOf<HostLook?>(darkLook)
        var root: View? = null
        Appearance.theme.value = ThemeMode.DARK
        rule.setContent {
            root = LocalView.current
            AgTheme {
                androidx.compose.runtime.key(activePage.page) {
                    PageWeb(
                        page = activePage,
                        fetch = { PageServeClient.Response("text/html", html.toByteArray()) },
                        hostLook = hostLook,
                    )
                }
            }
        }

        // 1. Explicit valid light page background over dark HostLook
        val web1 = awaitWebView { root }
        val snapOverride = awaitTheme(web1) { it.str("bg") == "#fdf6e3" }
        assertEquals("light", snapOverride.str("scheme"))
        assertEquals("#cdd6f4", snapOverride.str("fg"))
        assertEquals(darkPalette, snapOverride.paletteList())

        // 2. Invalid backgroundColor must be rejected and fall back to HostLook background
        instr.runOnMainSync {
            activePage = PresentationPage(
                page = "66666666-6666-6666-6666-666666666666",
                token = "T",
                identity = "bad-bg.html",
                source = PageSource.File("/bad.html", null),
                javascript = false,
                backgroundColor = "red; color: yellow",
            )
        }
        val web2 = awaitWebView(exclude = web1) { root }
        val snapRejected = awaitTheme(web2) { it.str("bg") == "#1e1e2e" }
        assertEquals("dark", snapRejected.str("scheme"))
        assertEquals("#cdd6f4", snapRejected.str("fg"))

        // 3. Standalone page (hostLook == null) uses phone/app colors and updates live when app theme toggles
        instr.runOnMainSync {
            Appearance.theme.value = ThemeMode.LIGHT
            hostLook = null
            activePage = PresentationPage(
                page = "77777777-7777-7777-7777-777777777777",
                token = "T",
                identity = "standalone.html",
                source = PageSource.File("/standalone.html", null),
                javascript = false,
            )
        }
        val web3 = awaitWebView(exclude = web2) { root }
        val snapPhoneLight = awaitTheme(web3) { it.str("bg") == "#f2f2f7" }
        assertEquals("light", snapPhoneLight.str("scheme"))
        assertEquals("#1c1c1e", snapPhoneLight.str("fg"))
        assertEquals(PageTheme.palette(dark = false), snapPhoneLight.paletteList())

        instr.runOnMainSync { Appearance.theme.value = ThemeMode.DARK }
        val snapPhoneDark = awaitTheme(web3) { it.str("bg") == "#1c1c1e" }
        assertEquals("dark", snapPhoneDark.str("scheme"))
        assertEquals("#f2f2f7", snapPhoneDark.str("fg"))
        assertEquals(PageTheme.palette(dark = true), snapPhoneDark.paletteList())
    }

    @Test fun textPageViewAndLinkedMarkdownUpdateLiveWithHostLook() {
        // Part A: TextPageView updates CSS live while keeping search highlights & content
        val textPage = PresentationPage(
            page = "88888888-8888-8888-8888-888888888888",
            token = "T",
            identity = "app.log",
            source = PageSource.Text("/app.log", null),
        )
        val controller = TextController(log = false, follow = false, path = "/app.log")
        var hostLook by mutableStateOf<HostLook?>(darkLook)
        var showMarkdown by mutableStateOf(false)
        var root: View? = null
        val mdFiles = mapOf(
            "/docs/README.md" to "# Start\n\n[Guide](guide.md)",
            "/docs/guide.md" to "# Guide\n\n[API](api.md)",
            "/docs/api.md" to "# API\n\nDone.",
        )
        val mdPage = PresentationPage(
            page = "99999999-9999-9999-9999-999999999999",
            token = "T",
            identity = "README.md",
            source = PageSource.Markdown("/docs/README.md"),
            markdownLinks = MarkdownLinks("/docs/README.md", "/docs"),
        )
        Appearance.theme.value = ThemeMode.LIGHT
        rule.setContent {
            root = LocalView.current
            AgTheme {
                if (!showMarkdown) {
                    TextPageView(
                        page = textPage,
                        fetch = { PageServeClient.Response("text/plain", "alpha\nneedle match\nomega\n".toByteArray()) },
                        tail = null,
                        controller = controller,
                        hostLook = hostLook,
                    )
                } else {
                    PageWeb(
                        page = mdPage,
                        fetch = { path -> PageServeClient.Response("text/markdown", (mdFiles[path] ?: error("404 $path")).toByteArray()) },
                        hostLook = hostLook,
                    )
                }
            }
        }

        val textWeb = awaitWebView { root }
        val textSnap1 = awaitTheme(textWeb) { it.str("bg") == "#1e1e2e" }
        assertEquals("dark", textSnap1.str("scheme"))
        assertEquals(darkPalette, textSnap1.paletteList())
        awaitCondition { evalString(textWeb, "document.getElementById('t').textContent").contains("needle match") }
        runBlocking(Dispatchers.Main) { withTimeout(10_000) { controller.search("needle") } }
        awaitCondition { evalString(textWeb, "String(document.querySelectorAll('mark').length)") == "1" }

        instr.runOnMainSync { hostLook = lightLook }
        val textSnap2 = awaitTheme(textWeb) { it.str("bg") == "#fafafa" }
        assertEquals("light", textSnap2.str("scheme"))
        assertEquals(lightPalette, textSnap2.paletteList())
        assertEquals("1", evalString(textWeb, "String(document.querySelectorAll('mark').length)"))

        // Part B: Linked Markdown preserves current linked document & history across live HostLook change and updates next link
        instr.runOnMainSync {
            hostLook = darkLook
            showMarkdown = true
        }
        val mdWeb = awaitWebView(exclude = textWeb) { root }
        awaitTheme(mdWeb, "md README") { it.str("path").endsWith("/docs/README.md") && it.str("bg") == "#1e1e2e" }
        awaitCondition(describe = { "README link href" }) { evalString(mdWeb, "document.querySelector('a')?.getAttribute('href') || ''").contains("guide.md") }
        instr.runOnMainSync { mdWeb.loadUrl(PageOrigin.url(mdPage.page, "/docs/guide.md")) }
        awaitTheme(mdWeb, "md guide") { it.str("path").endsWith("/docs/guide.md") && it.str("bg") == "#1e1e2e" }
        awaitCondition(describe = { "canGoBack after guide.md" }) {
            var back = false
            instr.runOnMainSync { back = mdWeb.canGoBack() }
            back
        }

        instr.runOnMainSync { hostLook = lightLook }
        val mdSnap2 = awaitTheme(mdWeb) { it.str("bg") == "#fafafa" && it.str("scheme") == "light" }
        assertTrue("still on linked guide.md", mdSnap2.str("path").endsWith("/docs/guide.md"))
        assertEquals(lightPalette, mdSnap2.paletteList())

        awaitCondition { evalString(mdWeb, "document.querySelector('a')?.getAttribute('href') || ''").contains("api.md") }
        evalJson(mdWeb, "document.querySelector('a').click()")
        val mdSnap3 = awaitTheme(mdWeb) { it.str("path").endsWith("/docs/api.md") && it.str("bg") == "#fafafa" }
        assertEquals("light", mdSnap3.str("scheme"))
        assertEquals(lightPalette, mdSnap3.paletteList())
    }

    /** Minimal deterministic loopback HTTP server for testing real Chromium URL page navigation without external network. */
    private class LocalHttpServer(private val routes: Map<String, String>) : AutoCloseable {
        private val socket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        private val counts = mutableMapOf<String, AtomicInteger>()
        @Volatile private var closed = false
        val port: Int = socket.localPort

        init {
            thread(name = "device-http-$port", isDaemon = true) {
                while (!closed) {
                    val client = try { socket.accept() } catch (_: Exception) { break }
                    thread(name = "device-http-conn", isDaemon = true) {
                        client.use { c ->
                            val reader = BufferedReader(InputStreamReader(c.getInputStream(), Charsets.UTF_8))
                            val reqLine = reader.readLine() ?: return@use
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                            }
                            val path = reqLine.split(' ').getOrNull(1)?.substringBefore('?') ?: "/"
                            synchronized(counts) { counts.getOrPut(path) { AtomicInteger(0) }.incrementAndGet() }
                            val body = routes[path]
                            val out = c.getOutputStream()
                            if (body != null) {
                                val bytes = body.toByteArray(Charsets.UTF_8)
                                val head = "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nCache-Control: no-store\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                                out.write(head.toByteArray(Charsets.ISO_8859_1))
                                out.write(bytes)
                            } else {
                                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                            }
                            out.flush()
                        }
                    }
                }
            }
        }

        fun hits(path: String): Int = synchronized(counts) { counts[path]?.get() ?: 0 }

        override fun close() {
            closed = true
            runCatching { socket.close() }
        }
    }
}
