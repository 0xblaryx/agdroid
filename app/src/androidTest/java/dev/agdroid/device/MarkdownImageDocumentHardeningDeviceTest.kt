package dev.agdroid.device

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.agdroid.core.DocumentPage
import dev.agdroid.core.MarkdownLinks
import dev.agdroid.core.PageSource
import dev.agdroid.core.PresentationPage
import dev.agdroid.ssh.PageServeClient
import dev.agdroid.ui.PageWeb
import dev.agdroid.ui.WebLoad
import dev.agdroid.ui.imageHtml
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Проверка на настоящем Android WebView (без мака, детерминированный транспорт за реальным [PageWeb]):
 * лимиты и дедупликация картинок Markdown, отказ на битом UTF-8/NUL, поддельном MIME и огромных размерах,
 * `contain`-масштабирование отдельной картинки, подготовка ссылок Markdown до коммита, и строгая изоляция
 * Document-страниц в standards mode.
 */
@RunWith(AndroidJUnit4::class)
class MarkdownImageDocumentHardeningDeviceTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun findWebView(): WebView? {
        var found: WebView? = null
        rule.activity.runOnUiThread {
            fun walk(v: View): WebView? = v as? WebView
                ?: (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { walk(g.getChildAt(it)) } }
            found = walk(rule.activity.window.decorView)
        }
        rule.waitForIdle()
        return found
    }

    private fun evalJs(view: WebView, expr: String): String {
        val latch = CountDownLatch(1)
        val out = AtomicReference("")
        rule.activity.runOnUiThread {
            view.evaluateJavascript(expr) { value ->
                out.set(value ?: "null")
                latch.countDown()
            }
        }
        assertTrue("JS evaluation timed out for: $expr", latch.await(10, TimeUnit.SECONDS))
        val raw = out.get()
        return runCatching { (Json.parseToJsonElement(raw) as? JsonPrimitive)?.content ?: raw }.getOrDefault(raw)
    }

    private fun makePng(width: Int, height: Int, color: Int = Color.RED): ByteArray {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        Canvas(bmp).drawColor(color)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        bmp.recycle()
        return out.toByteArray()
    }

    private fun pngHeaderBomb(width: Int, height: Int): ByteArray =
        ByteBuffer.allocate(24).order(ByteOrder.BIG_ENDIAN).apply {
            put(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
            putInt(13)
            put("IHDR".toByteArray(Charsets.US_ASCII))
            putInt(width)
            putInt(height)
        }.array()

    @Test fun markdownFetchCountsAliasesFailedProbesAndTraversal() {
        val png = makePng(40, 20)
        val bomb = pngHeaderBomb(65536, 65536)
        val md = """
            ---
            cover: ![fm](fm.png)
            ---
            # Doc

            ```
            ![fenced](fenced.png)
            ```

            ~~~
            ![tilde](tilde.png)
            ~~~

            Inline `![inline](inline.png)`

            ![a1](pic.png) ![a2](./pic.png) ![a3](sub/../pic.png)
            ![m1](missing.png) ![m2](./missing.png)
            ![fake](fake.png) ![bomb](bomb.png) ![esc](../secret.png)
        """.trimIndent()

        val counts = ConcurrentHashMap<String, AtomicInteger>()
        val loaded = AtomicBoolean(false)
        val page = PresentationPage("md-hardening-1", "T", "doc.md", PageSource.Markdown("/proj/doc.md"))

        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                PageWeb(
                    page = page,
                    fetch = { path, _ ->
                        counts.computeIfAbsent(path) { AtomicInteger(0) }.incrementAndGet()
                        when (path) {
                            "/proj/doc.md" -> PageServeClient.Response("text/markdown", md.toByteArray())
                            "/proj/pic.png" -> PageServeClient.Response("application/octet-stream", png)
                            "/proj/fake.png" -> PageServeClient.Response("image/png", "<html>not png</html>".toByteArray())
                            "/proj/bomb.png" -> PageServeClient.Response("image/png", bomb)
                            else -> throw PageServeClient.Failed("not found")
                        }
                    },
                    onLoad = { load, _ -> if (load.load == "loaded") loaded.set(true) },
                )
            }
        }

        rule.waitUntil(15_000) { loaded.get() }
        val web = findWebView()!!
        rule.waitUntil(10_000) { evalJs(web, "document.querySelector('h1')?.textContent || ''") == "Doc" }
        rule.waitUntil(10_000) {
            evalJs(web, "Array.from(document.images).every(i => i.complete && i.naturalWidth === 40 && i.naturalHeight === 20) ? String(document.images.length) : '0'") == "3"
        }

        // Exact fetch counts: aliases & failed probes fetched once; frontmatter/code/traversal never fetched
        assertEquals("doc.md fetch count", 1, counts["/proj/doc.md"]?.get() ?: 0)
        assertEquals("pic.png fetch count", 1, counts["/proj/pic.png"]?.get() ?: 0)
        assertEquals("missing.png fetch count", 1, counts["/proj/missing.png"]?.get() ?: 0)
        assertEquals("fake.png fetch count", 1, counts["/proj/fake.png"]?.get() ?: 0)
        assertEquals("bomb.png fetch count", 1, counts["/proj/bomb.png"]?.get() ?: 0)
        assertEquals(0, counts.keys.count { it.contains("fm.png") || it.contains("fenced.png") || it.contains("tilde.png") || it.contains("inline.png") || it.contains("secret.png") })

        // All 3 aliases share the exact same data URI; rejected & missing images fell back to alt spans
        val sameUri = evalJs(web, "new Set(Array.from(document.images).map(i => i.src)).size + '|' + document.images[0].src.startsWith('data:image/png;base64,')")
        assertEquals("1|true", sameUri)
        val alts = evalJs(web, "Array.from(document.querySelectorAll('.agterm-alt')).map(e => e.textContent).join(',')")
        assertEquals("m1,m2,fake,bomb,esc", alts)
    }

    @Test fun markdownAndDocumentRejectInvalidUtf8AndNul() {
        data class Case(val id: String, val source: PageSource, val bytes: ByteArray)
        val cases = listOf(
            Case("bad-md-utf8", PageSource.Markdown("/p/a.md"), byteArrayOf(0xC3.toByte(), 0x28)),
            Case("bad-md-nul", PageSource.Markdown("/p/b.md"), "# hi\u0000".toByteArray()),
            Case("bad-doc-utf8", PageSource.Document("/p/c.html"), byteArrayOf(0x80.toByte())),
            Case("bad-doc-nul", PageSource.Document("/p/d.html"), "<!doctype html><p>\u0000</p>".toByteArray()),
        )
        var step by mutableIntStateOf(0)
        val lastError = AtomicReference<String?>(null)

        rule.setContent {
            val c = cases[step]
            MaterialTheme(colorScheme = darkColorScheme()) {
                key(c.id) {
                    PageWeb(
                        page = PresentationPage(c.id, "T", c.id, c.source),
                        fetch = { _, _ -> PageServeClient.Response("text/plain", c.bytes) },
                        onLoad = { load, _ ->
                            if (load.load == "failed") lastError.set(load.error ?: "failed")
                        },
                    )
                }
            }
        }

        for (i in cases.indices) {
            if (i > 0) {
                rule.runOnIdle {
                    lastError.set(null)
                    step = i
                }
            }
            rule.waitUntil(10_000) { lastError.get() != null }
            rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("page-error")).fetchSemanticsNodes().isNotEmpty() }
            assertTrue("expected UTF-8 error for ${cases[i].id}, got ${lastError.get()}",
                lastError.get().orEmpty().contains("UTF-8"))
        }
    }

    @Test fun standaloneImageRejectsFalseMimeAndOversizedDimensionsAndRendersContain() {
        val widePng = makePng(400, 100, Color.BLUE)
        val bombPng = pngHeaderBomb(65536, 65536)
        data class Case(val id: String, val mime: String, val bytes: ByteArray, val expectOk: Boolean)
        val cases = listOf(
            Case("img-false-mime", "image/png", "<html><script>alert(1)</script></html>".toByteArray(), expectOk = false),
            Case("img-bomb", "image/png", bombPng, expectOk = false),
            Case("img-ok", "application/octet-stream", widePng, expectOk = true),
        )
        var step by mutableIntStateOf(0)
        val lastLoad = AtomicReference<WebLoad?>(null)

        rule.setContent {
            val c = cases[step]
            MaterialTheme(colorScheme = darkColorScheme()) {
                key(c.id) {
                    PageWeb(
                        page = PresentationPage(c.id, "T", "pic.png", PageSource.Image("/p/pic.png", null, null)),
                        fetch = { _, _ -> PageServeClient.Response(c.mime, c.bytes) },
                        onLoad = { load, _ ->
                            if (load.load == "loaded" || load.load == "failed") lastLoad.set(load)
                        },
                    )
                }
            }
        }

        for (i in cases.indices) {
            if (i > 0) {
                rule.runOnIdle {
                    lastLoad.set(null)
                    step = i
                }
            }
            rule.waitUntil(15_000) { lastLoad.get() != null }
            if (!cases[i].expectOk) {
                assertEquals("failed", lastLoad.get()?.load)
                rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("page-error")).fetchSemanticsNodes().isNotEmpty() }
            } else {
                assertEquals("loaded", lastLoad.get()?.load)
                assertTrue(rule.onAllNodes(hasTestTag("page-error")).fetchSemanticsNodes().isEmpty())
                val web = findWebView()!!
                var jsDisabled = false
                rule.activity.runOnUiThread { jsDisabled = !web.settings.javaScriptEnabled }
                rule.waitForIdle()
                assertTrue("standalone image WebView must keep JS disabled", jsDisabled)
            }
        }

        // Verify contain CSS layout and standards mode on the real WebView engine
        val uri = "data:image/png;base64," + Base64.getEncoder().encodeToString(widePng)
        val probeHtml = imageHtml(uri, "")
        val probeDone = CountDownLatch(1)
        val probeRef = AtomicReference<WebView?>(null)
        try {
            rule.activity.runOnUiThread {
                val w = WebView(rule.activity).apply {
                    settings.javaScriptEnabled = true
                    webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView, url: String?) { probeDone.countDown() }
                    }
                }
                rule.activity.setContentView(w)
                probeRef.set(w)
                w.loadDataWithBaseURL("https://img-probe.agterm-page.invalid/", probeHtml, "text/html", "utf-8", null)
            }
            assertTrue("image probe page timed out", probeDone.await(10, TimeUnit.SECONDS))
            val probe = probeRef.get()!!
            rule.waitUntil(10_000) { evalJs(probe, "document.images[0]?.complete && document.images[0]?.naturalWidth === 400 ? 'ok' : ''") == "ok" }
            val metrics = evalJs(
                probe,
                """(() => {
                    const img = document.images[0];
                    const r = img.getBoundingClientRect();
                    return [document.compatMode, getComputedStyle(img).objectFit, img.naturalWidth, img.naturalHeight,
                        r.width <= window.innerWidth + 1 && r.height <= window.innerHeight + 1 && r.width > 0 && r.height > 0].join('|');
                })()""",
            )
            assertEquals("CSS1Compat|contain|400|100|true", metrics)
        } finally {
            rule.activity.runOnUiThread { probeRef.get()?.destroy() }
        }
    }

    @Test fun brokenMarkdownLinkPreservesDomScrollAndHistory() {
        val longBody = (1..80).joinToString("\n\n") { "Paragraph $it with enough lines to guarantee scrolling on Page B." }
        val files = mapOf(
            "/proj/a.md" to "# Page A\n\n[Go B](b.md)",
            "/proj/b.md" to "# Page B\n\n[Broken](missing.md) [Escape](../escape.md)\n\n$longBody",
        )
        val fetches = CopyOnWriteArrayList<String>()
        val missingAttempted = CountDownLatch(1)
        val page = PresentationPage(
            "md-links-1", "T", "a.md",
            PageSource.Markdown("/proj/a.md"),
            navigation = true,
            markdownLinks = MarkdownLinks("/proj/a.md", "/proj"),
        )

        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                PageWeb(
                    page = page,
                    fetch = { path, _ ->
                        fetches += path
                        val text = files[path]
                        if (text == null) {
                            if (path == "/proj/missing.md") missingAttempted.countDown()
                            throw PageServeClient.Failed("not found")
                        }
                        PageServeClient.Response("text/markdown", text.toByteArray())
                    },
                )
            }
        }

        rule.waitUntil(10_000) { findWebView() != null }
        val web = findWebView()!!
        rule.waitUntil(15_000) { evalJs(web, "document.querySelector('h1')?.textContent || ''") == "Page A" }

        // Navigate to Page B
        evalJs(web, "document.querySelector('a[href=\"b.md\"]')?.click(); 'clicked'")
        rule.waitUntil(15_000) { evalJs(web, "document.querySelector('h1')?.textContent || ''") == "Page B" }

        // Scroll Page B down and snapshot state
        evalJs(web, "window.scrollTo(0, 350); 'scrolled'")
        rule.waitUntil(5_000) { (evalJs(web, "String(Math.round(window.scrollY))").toIntOrNull() ?: 0) >= 100 }
        val savedScrollY = evalJs(web, "String(Math.round(window.scrollY))").toInt()
        var savedHistorySize = 0
        var savedCanGoBack = false
        var savedUrl = ""
        rule.activity.runOnUiThread {
            savedHistorySize = web.copyBackForwardList().size
            savedCanGoBack = web.canGoBack()
            savedUrl = web.url.orEmpty()
        }
        rule.waitForIdle()
        assertTrue("expected history back item after navigating A -> B", savedCanGoBack)
        assertTrue("expected at least 2 history entries", savedHistorySize >= 2)

        // 1. Click traversal link (../escape.md): blocked with 0 fetches
        evalJs(web, "document.querySelector('a[href=\"../escape.md\"]')?.click(); 'clicked'")
        rule.waitForIdle()
        assertTrue("traversal link must not be fetched", fetches.none { it.contains("escape") })

        // 2. Click broken 404 link (missing.md): prepare fails before commit; DOM, scroll & history stay intact!
        evalJs(web, "document.querySelector('a[href=\"missing.md\"]')?.click(); 'clicked'")
        assertTrue("missing.md fetch was not attempted", missingAttempted.await(10, TimeUnit.SECONDS))
        rule.waitForIdle()

        // Verify DOM, scroll position, history, URL, and absence of error screen
        assertEquals("Page B", evalJs(web, "document.querySelector('h1')?.textContent || ''"))
        assertEquals(savedScrollY, evalJs(web, "String(Math.round(window.scrollY))").toInt())
        var afterHistorySize = 0
        var afterCanGoBack = false
        var afterUrl = ""
        rule.activity.runOnUiThread {
            afterHistorySize = web.copyBackForwardList().size
            afterCanGoBack = web.canGoBack()
            afterUrl = web.url.orEmpty()
        }
        rule.waitForIdle()
        assertEquals(savedHistorySize, afterHistorySize)
        assertEquals(savedCanGoBack, afterCanGoBack)
        assertEquals(savedUrl, afterUrl)
        assertTrue(rule.onAllNodes(hasTestTag("page-error")).fetchSemanticsNodes().isEmpty())
    }

    @Test fun documentEnforcesStandardsModeAndZeroScriptBridgeNetworkOrFileAccess() {
        val networkHits = AtomicInteger(0)
        val bridgeCalls = AtomicInteger(0)
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        val serverThread = thread(name = "doc-net-trap", isDaemon = true) {
            while (!server.isClosed) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                networkHits.incrementAndGet()
                runCatching { sock.close() }
            }
        }
        try {
            val docHtml = """<!-- generated -->
                <!doctype html>
                <html><head><title>SafeDoc</title>
                <link rel="stylesheet" href="http://127.0.0.1:$port/style.css">
                </head><body>
                <p id="mark">safe-doc</p>
                <script>document.title='SCRIPT_RAN';document.getElementById('mark').textContent='SCRIPT_RAN';window.agterm?.request('x');fetch('http://127.0.0.1:$port/fetch');</script>
                <img id="netimg" src="http://127.0.0.1:$port/img.png" onerror="document.title='ONERROR_RAN';document.getElementById('mark').textContent='ONERROR_RAN'">
                <img id="fileimg" src="file:///etc/hosts">
                </body></html>""".trimIndent()

            // Part 1: Real PageWeb with PageSource.Document
            val loaded = AtomicBoolean(false)
            val page = PresentationPage("doc-hardening-1", "T", "doc.html", PageSource.Document("/proj/doc.html"), javascript = true)
            rule.setContent {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    PageWeb(
                        page = page,
                        fetch = { _, _ -> PageServeClient.Response("text/html", docHtml.toByteArray()) },
                        bridge = { bridgeCalls.incrementAndGet(); """{"ok":true}""" },
                        onLoad = { load, _ -> if (load.load == "loaded") loaded.set(true) },
                    )
                }
            }
            rule.waitUntil(15_000) { loaded.get() }
            val web = findWebView()!!
            var settingsOk = false
            var title = ""
            rule.activity.runOnUiThread {
                settingsOk = !web.settings.javaScriptEnabled &&
                    web.settings.blockNetworkLoads &&
                    !web.settings.domStorageEnabled &&
                    !web.settings.allowFileAccess &&
                    !web.settings.allowContentAccess
                title = web.title.orEmpty()
            }
            rule.waitForIdle()
            assertTrue("Document WebView sandbox settings must be strictly locked down", settingsOk)
            assertEquals("SafeDoc", title)
            assertEquals(0, bridgeCalls.get())
            assertEquals(0, networkHits.get())
            assertTrue(rule.onAllNodes(hasTestTag("page-error")).fetchSemanticsNodes().isEmpty())

            // Part 2: Verify DocumentPage.render output in a real WebView (with JS enabled solely for probing):
            // proves CSS1Compat standards mode AND that CSP alone still blocks author script, inline handler, bridge, network & file access
            val rendered = DocumentPage.render(docHtml.toByteArray(), "")!!
            val probeDone = CountDownLatch(1)
            val probeRef = AtomicReference<WebView?>(null)
            val interceptedNet = AtomicInteger(0)
            val allowProbeMainData = AtomicBoolean(true)
            try {
                rule.activity.runOnUiThread {
                    val w = WebView(rule.activity).apply {
                        settings.javaScriptEnabled = true
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        webViewClient = object : WebViewClient() {
                            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                                if (request.url.scheme == "data" && (!request.isForMainFrame || allowProbeMainData.compareAndSet(true, false))) return null
                                if (request.url.host == "127.0.0.1" || request.url.scheme == "file") interceptedNet.incrementAndGet()
                                return WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                            }
                            override fun onPageFinished(view: WebView, url: String?) { probeDone.countDown() }
                        }
                    }
                    rule.activity.setContentView(w)
                    probeRef.set(w)
                    w.loadDataWithBaseURL("https://doc-probe.agterm-page.invalid/", rendered, "text/html", "utf-8", null)
                }
                assertTrue("document probe timed out", probeDone.await(10, TimeUnit.SECONDS))
                val probe = probeRef.get()!!
                val verdict = evalJs(
                    probe,
                    """[
                        document.compatMode,
                        document.getElementById('mark')?.textContent,
                        document.title,
                        typeof window.agterm,
                        typeof window.agtermBridge,
                        document.getElementById('fileimg')?.naturalWidth ?? -1,
                        document.getElementById('netimg')?.naturalWidth ?? -1
                    ].join('|')""",
                )
                assertEquals("CSS1Compat|safe-doc|SafeDoc|undefined|undefined|0|0", verdict)
                assertEquals(0, networkHits.get())
                assertEquals(0, interceptedNet.get())
            } finally {
                rule.activity.runOnUiThread { probeRef.get()?.destroy() }
            }
        } finally {
            runCatching { server.close() }
            serverThread.join(2000)
        }
    }
}
