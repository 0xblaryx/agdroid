package dev.agdroid.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.agdroid.core.CatalogSession
import dev.agdroid.ssh.CatalogStream
import dev.agdroid.core.SessionRow
import dev.agdroid.ssh.FakeMac
import dev.agdroid.ssh.HostCheck
import dev.agdroid.ssh.HostConnection
import dev.agdroid.ssh.PageLink
import dev.agdroid.ssh.ecKeyPair
import dev.agdroid.ssh.ecOpenSsh
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** Экран страницы против FakeMac (WebView в Robolectric ничего не рисует: проверяем обвязку). */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "ru")
class PageScreenTest {
    @get:Rule val rule = createComposeRule()
    private val mac = FakeMac()
    private val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
    private var backs = 0

    @After fun tearDown() { mac.close() }

    private fun show() {
        val link = PageLink({ HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) }, "S", retryBaseMs = 50)
        rule.setContent { MaterialTheme(colorScheme = darkColorScheme()) { PageScreen("Отчёт", "mac", link, onBack = { backs++ }) } }
    }

    private fun page(source: String, nav: Boolean = true) =
        """{"ok":true,"result":{"companionPage":{"identity":"report.html","javascript":false,"navigation":$nav,"page":"P","source":$source,"token":"T"}}}"""

    private fun waitTag(tag: String) = rule.waitUntil(5000) { rule.onAllNodes(androidx.compose.ui.test.hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty() }

    @Test fun urlPageShowsWebWithNavigationAndIdentity() {
        mac.pageAttachReply = page("""{"url":{"_0":"https://example.com/"}}""")
        show()
        waitTag("page-web")
        rule.onNodeWithTag("page-nav").assertExists()
        rule.onNodeWithText("mac · report.html").assertExists()
        rule.onNodeWithText("Отчёт").assertExists()
    }

    @Test fun noNavigationBarWhenPageHasNone() {
        mac.pageAttachReply = page("""{"url":{"_0":"https://example.com/"}}""", nav = false)
        show()
        waitTag("page-web")
        rule.onNodeWithTag("page-nav").assertDoesNotExist()
    }

    @Test fun refusalShowsReasonAndBack() {
        mac.pageAttachReply = """{"ok":false,"error":"a page on this Mac's loopback cannot be shown on another Mac"}"""
        show()
        waitTag("page-message")
        rule.onNodeWithText("Эта страница на localhost мака: открывается только там").assertExists()
        rule.onNodeWithText("Назад").performClick()
        assertEquals(1, backs)
    }

    @Test fun closedOnMacSaysSo() {
        mac.pageAttachReply = """{"ok":false,"error":"no such session: S"}"""
        show()
        waitTag("page-message")
        rule.onNodeWithText("«Отчёт» закрыта на mac").assertExists()
    }

    @Test fun unsupportedKindSaysOpenOnMac() {
        mac.pageAttachReply = page("""{"forwarded":{"port":5173}}""")
        show()
        waitTag("page-message")
        rule.onNodeWithText("Такую страницу телефон пока показать не может (forwarded). Откройте её на маке.").assertExists()
    }

    @Test fun silentMacShowsReconnectingBanner() {
        mac.pageAttachReply = ""
        show()
        waitTag("page-banner")
        rule.onNodeWithText("Переподключаюсь: мак не ответил", substring = true).assertExists()
    }

    @Test fun pageRowInListOpens() {
        val pageRow = CatalogSession("PG", "Отчёт", page = Json.parseToJsonElement("""{"kind":"file","identity":"report.html"}""").jsonObject)
        val opened = mutableListOf<String>()
        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                SessionsScreen("mac", CatalogStream.State(CatalogStream.Status.Live, listOf(SessionRow.Header("W"), SessionRow.Item(pageRow, "W", "W", 0)), fresh = true),
                    onOpen = { opened += it.session.id }, onRetry = {}, onForget = {})
            }
        }
        rule.onNodeWithTag("session:PG").assertIsEnabled().performClick()
        assertEquals(listOf("PG"), opened)
        assertTrue(pageRow.isPage && !pageRow.openable)
    }

    @Test fun themeIsInjectedFirstAndViewportAdded() {
        val out = injectTheme("<html><head><title>x</title></head><body/></html>", ":where(html){}")
        assertTrue(out.startsWith("<html><head><meta name=\"viewport\" content=\"width=device-width, initial-scale=1\"><style id=\"agterm-theme\">:where(html){}</style><script>$FILE_GUARD</script><title>"))
        val withViewport = injectTheme("<meta name=viewport content=x><p>hi", "c")
        assertEquals("<style id=\"agterm-theme\">c</style><script>$FILE_GUARD</script><meta name=viewport content=x><p>hi", withViewport)
        // page.accept: страница не получает файлы ни кликом по input, ни броском, ни вставкой
        listOf("type==='file'", "'drop'", "'paste'").forEach { assertTrue(it, it in FILE_GUARD) }
    }

    // страница двигается и сама — загрузкой, якорем, сменой своего размера, когда панели уходят; панели слушают только палец,
    // иначе картинка открывалась без панелей, а длинная страница дёргала их туда-сюда
    @Test fun onlyAScrollByTheFingerHidesTheBarsAndOnlyOnceItIsLifted() {
        val bars = mutableListOf<Boolean>()
        var root: android.view.View? = null
        val page = dev.agdroid.core.PresentationPage("P", "T", "report.html", dev.agdroid.core.PageSource.Url("https://example.com/"))
        rule.setContent {
            root = androidx.compose.ui.platform.LocalView.current
            MaterialTheme(colorScheme = darkColorScheme()) { PageWeb(page, { _, _ -> error("no fetch") }, onBars = { bars += it }) }
        }
        fun find(v: android.view.View): android.webkit.WebView? = v as? android.webkit.WebView
            ?: (v as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { find(g.getChildAt(it)) } }
        rule.waitForIdle()
        val w: android.webkit.WebView = find(root!!.rootView)!!
        rule.runOnIdle { w.scrollTo(0, 400) }
        assertEquals(emptyList<Boolean>(), bars)
        rule.runOnIdle {
            val t = android.os.SystemClock.uptimeMillis()
            w.dispatchTouchEvent(android.view.MotionEvent.obtain(t, t, android.view.MotionEvent.ACTION_DOWN, 10f, 300f, 0))
            w.scrollTo(0, 800)
        }
        // под пальцем страница размер не меняет: WebView сбросил бы прокрутку, и панели прыгали бы туда-сюда
        assertEquals(emptyList<Boolean>(), bars)
        rule.runOnIdle {
            val t = android.os.SystemClock.uptimeMillis()
            w.dispatchTouchEvent(android.view.MotionEvent.obtain(t, t, android.view.MotionEvent.ACTION_UP, 10f, 100f, 0))
        }
        assertEquals(listOf(true), bars)
    }

    // системное «назад» над страницей с историей листает её, а не уходит к списку (iOS #1399); пустая история
    // и страница панели «назад» не берут: у панели оно ушло бы невидимой странице под списком
    @Test fun backGoesBackInAPageWithHistory() {
        var left = 0
        var root: android.view.View? = null
        var dispatcher: androidx.activity.OnBackPressedDispatcher? = null
        val page = dev.agdroid.core.PresentationPage("P", "T", "report.html", dev.agdroid.core.PageSource.Url("https://example.com/"))
        rule.setContent {
            root = androidx.compose.ui.platform.LocalView.current
            dispatcher = androidx.activity.compose.LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
            androidx.activity.compose.BackHandler { left++ }
            MaterialTheme(colorScheme = darkColorScheme()) { PageWeb(page, { _, _ -> error("no fetch") }, takesBack = true) }
        }
        fun find(v: android.view.View): android.webkit.WebView? = v as? android.webkit.WebView
            ?: (v as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { find(g.getChildAt(it)) } }
        rule.waitForIdle()
        val w = find(root!!.rootView)!!
        val shadow = org.robolectric.Shadows.shadowOf(w)
        rule.runOnIdle { dispatcher!!.onBackPressed() }
        assertEquals("без истории «назад» уходит со страницы", 1, left)
        rule.runOnIdle { shadow.setCanGoBack(true); shadow.webViewClient.doUpdateVisitedHistory(w, "https://example.com/#card", false) }
        rule.runOnIdle { dispatcher!!.onBackPressed() }
        assertEquals("с историей — листает её", 1 to 1, left to shadow.goBackInvocations)
    }

    @Test fun aPanelPageLeavesBackToTheList() {
        var left = 0
        var root: android.view.View? = null
        var dispatcher: androidx.activity.OnBackPressedDispatcher? = null
        val page = dev.agdroid.core.PresentationPage("P", "T", "report.html", dev.agdroid.core.PageSource.Url("https://example.com/"))
        rule.setContent {
            root = androidx.compose.ui.platform.LocalView.current
            dispatcher = androidx.activity.compose.LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
            androidx.activity.compose.BackHandler { left++ }
            MaterialTheme(colorScheme = darkColorScheme()) { PageWeb(page, { _, _ -> error("no fetch") }, takesBack = false) }
        }
        fun find(v: android.view.View): android.webkit.WebView? = v as? android.webkit.WebView
            ?: (v as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { find(g.getChildAt(it)) } }
        rule.waitForIdle()
        val w = find(root!!.rootView)!!
        val shadow = org.robolectric.Shadows.shadowOf(w)
        rule.runOnIdle { shadow.setCanGoBack(true); shadow.webViewClient.doUpdateVisitedHistory(w, "https://example.com/#card", false) }
        rule.runOnIdle { dispatcher!!.onBackPressed() }
        assertEquals(1 to 0, left to shadow.goBackInvocations)
    }

    // подготовка связанного markdown до коммита: при 404 или выходе за корень текущая страница и история не трогаются
    @Test fun brokenLinkedMarkdownPreservesCurrentPageBeforeCommit() {
        val fetched = java.util.concurrent.CopyOnWriteArrayList<String>()
        val files = mapOf(
            "/proj/a.md" to "# Page A\n\n[broken](missing.md) [ok](b.md) [esc](../secret.md)",
            "/proj/b.md" to "# Page B",
        )
        val page = dev.agdroid.core.PresentationPage(
            "P1", "T", "a.md",
            dev.agdroid.core.PageSource.Markdown("/proj/a.md"),
            navigation = true,
            markdownLinks = dev.agdroid.core.MarkdownLinks("/proj/a.md", "/proj"),
        )
        var root: android.view.View? = null
        rule.setContent {
            root = androidx.compose.ui.platform.LocalView.current
            MaterialTheme(colorScheme = darkColorScheme()) {
                PageWeb(page, { path, _ ->
                    fetched += path
                    val text = files[path] ?: throw dev.agdroid.ssh.PageServeClient.Failed("not found")
                    dev.agdroid.ssh.PageServeClient.Response("text/markdown", text.toByteArray())
                })
            }
        }
        fun find(v: android.view.View): android.webkit.WebView? = v as? android.webkit.WebView
            ?: (v as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { find(g.getChildAt(it)) } }
        rule.waitUntil(5000) { fetched.contains("/proj/a.md") }
        rule.waitForIdle()
        val w = find(root!!.rootView)!!
        val shadow = org.robolectric.Shadows.shadowOf(w)
        val origin = dev.agdroid.core.PageOrigin.host("P1")
        rule.waitUntil(5000) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            shadow.lastLoadedUrl == "https://$origin/proj/a.md"
        }
        assertEquals(1, fetched.count { it == "/proj/a.md" })
        rule.runOnIdle { shadow.webViewClient.onPageFinished(w, shadow.lastLoadedUrl) }

        fun req(url: String) = object : android.webkit.WebResourceRequest {
            override fun getUrl() = android.net.Uri.parse(url)
            override fun isForMainFrame() = true
            override fun isRedirect() = false
            override fun hasGesture() = true
            override fun getMethod() = "GET"
            override fun getRequestHeaders() = emptyMap<String, String>()
        }

        // 1. Traversal link: blocked synchronously with 0 fetches and no navigation
        var overridden = false
        rule.runOnIdle { overridden = shadow.webViewClient.shouldOverrideUrlLoading(w, req("https://$origin/secret.md")) }
        assertTrue(overridden)
        assertTrue("/secret.md must not be fetched", fetched.none { it.contains("secret") })
        assertEquals("https://$origin/proj/a.md", shadow.lastLoadedUrl)

        // 2. Broken 404 link: returns true (prepare-before-commit), fetches once, fails, never commits or shows page-error
        rule.runOnIdle { overridden = shadow.webViewClient.shouldOverrideUrlLoading(w, req("https://$origin/proj/missing.md")) }
        assertTrue(overridden)
        rule.waitUntil(5000) { fetched.contains("/proj/missing.md") }
        rule.waitForIdle()
        assertEquals("https://$origin/proj/a.md", shadow.lastLoadedUrl)
        assertTrue(rule.onAllNodes(androidx.compose.ui.test.hasTestTag("page-error")).fetchSemanticsNodes().isEmpty())

        // 3. Valid link: prepares b.md, then commits via loadUrl with staged HTML (1 fetch total for b.md)
        rule.runOnIdle { overridden = shadow.webViewClient.shouldOverrideUrlLoading(w, req("https://$origin/proj/b.md")) }
        assertTrue(overridden)
        rule.waitUntil(5000) { fetched.contains("/proj/b.md") }
        rule.waitUntil(5000) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            shadow.lastLoadedUrl == "https://$origin/proj/b.md"
        }
        val resp = shadow.webViewClient.shouldInterceptRequest(w, req("https://$origin/proj/b.md"))
        assertEquals(200, resp?.statusCode)
        assertEquals(1, fetched.count { it == "/proj/b.md" })
    }

    @Test fun buildMarkdownBoundsFetchesRejectsBadInputAndDeduplicatesAliases() = kotlinx.coroutines.runBlocking {
        // Minimal valid 1x1 PNG (67 bytes)
        val png1x1 = java.util.Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="
        )
        // PNG IHDR claiming 65536x65536 pixels (32-bit int overflow bomb)
        val bombPng = java.nio.ByteBuffer.allocate(24).order(java.nio.ByteOrder.BIG_ENDIAN).apply {
            put(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
            putInt(13); put("IHDR".toByteArray(Charsets.US_ASCII)); putInt(65536); putInt(65536)
        }.array()
        val md = """
            ---
            cover: ![fm](fm.png)
            ---
            ```
            ![code](code.png)
            ```
            `![inline](inline.png)`
            ![a](a.png) ![a2](./a.png) ![fake](fake.png) ![bomb](bomb.png) ![esc](../secret.png)
        """.trimIndent()
        val calls = mutableListOf<Pair<String, Int?>>()
        val html = buildMarkdown(
            fetch = { path, maxBytes ->
                calls += path to maxBytes
                when (path) {
                    "/p/doc.md" -> dev.agdroid.ssh.PageServeClient.Response("text/markdown", md.toByteArray())
                    "/p/a.png" -> dev.agdroid.ssh.PageServeClient.Response("application/octet-stream", png1x1)
                    "/p/fake.png" -> dev.agdroid.ssh.PageServeClient.Response("image/png", "<html>not png</html>".toByteArray())
                    "/p/bomb.png" -> dev.agdroid.ssh.PageServeClient.Response("image/png", bombPng)
                    else -> throw dev.agdroid.ssh.PageServeClient.Failed("404")
                }
            },
            path = "/p/doc.md",
            assets = { "" },
            css = "",
        )
        // Exact paths fetched & exact byte caps passed
        assertEquals(
            listOf(
                "/p/doc.md" to dev.agdroid.core.MarkdownPage.MAX_BYTES,
                "/p/a.png" to dev.agdroid.core.MarkdownPage.MAX_IMAGE_BYTES,
                "/p/fake.png" to (dev.agdroid.core.MarkdownPage.MAX_IMAGE_BYTES - png1x1.size),
                "/p/bomb.png" to (dev.agdroid.core.MarkdownPage.MAX_IMAGE_BYTES - png1x1.size),
            ),
            calls,
        )
        // Only the one real PNG is embedded in data-images, and both aliases point to index 0
        val dataImages = Regex("""data-images="([^"]*)"""").find(html)!!.groupValues[1]
        assertTrue(dataImages.contains("data:image/png;base64,"))
        assertTrue(dataImages.contains("&quot;a.png&quot;:0"))
        assertTrue(dataImages.contains("&quot;./a.png&quot;:0"))
        assertTrue(!dataImages.contains("fake.png"))
        assertTrue(!dataImages.contains("bomb.png"))

        // Invalid UTF-8 and NUL rejected
        var rejectedUtf8 = false
        try {
            buildMarkdown({ _, _ -> dev.agdroid.ssh.PageServeClient.Response("text/markdown", byteArrayOf(0xC3.toByte(), 0x28)) }, "/p/bad.md", { "" }, "")
        } catch (_: IllegalArgumentException) { rejectedUtf8 = true }
        assertTrue(rejectedUtf8)

        var rejectedNul = false
        try {
            buildMarkdown({ _, _ -> dev.agdroid.ssh.PageServeClient.Response("text/markdown", "# hi\u0000".toByteArray()) }, "/p/nul.md", { "" }, "")
        } catch (_: IllegalArgumentException) { rejectedNul = true }
        assertTrue(rejectedNul)
    }

    // Back/Forward между якорями одного документа не ходит в канал, не зависает и отменяет незавершённую подготовку ссылки
    @Test fun sameDocumentAnchorHistoryBackForwardDoesNotRefetchOrStall() {
        val fetched = java.util.concurrent.CopyOnWriteArrayList<String>()
        var failAll = false
        val slowStarted = java.util.concurrent.CountDownLatch(1)
        val releaseSlow = java.util.concurrent.CountDownLatch(1)
        val control = PageControl()
        val page = dev.agdroid.core.PresentationPage(
            "P2", "T", "a.md",
            dev.agdroid.core.PageSource.Markdown("/proj/a.md"),
            navigation = true,
            markdownLinks = dev.agdroid.core.MarkdownLinks("/proj/a.md", "/proj"),
        )
        var root: android.view.View? = null
        rule.setContent {
            root = androidx.compose.ui.platform.LocalView.current
            MaterialTheme(colorScheme = darkColorScheme()) {
                PageWeb(page, { path, _ ->
                    fetched += path
                    if (path == "/proj/slow.md") {
                        slowStarted.countDown()
                        releaseSlow.await(5, java.util.concurrent.TimeUnit.SECONDS)
                        return@PageWeb dev.agdroid.ssh.PageServeClient.Response("text/markdown", "# Slow".toByteArray())
                    }
                    if (failAll) throw dev.agdroid.ssh.PageServeClient.Failed("disconnected")
                    dev.agdroid.ssh.PageServeClient.Response("text/markdown", "# A\n\n## Sec".toByteArray())
                }, control = control)
            }
        }
        fun find(v: android.view.View): android.webkit.WebView? = v as? android.webkit.WebView
            ?: (v as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { find(g.getChildAt(it)) } }
        rule.waitUntil(5000) { fetched.contains("/proj/a.md") }
        rule.waitForIdle()
        val w = find(root!!.rootView)!!
        val shadow = org.robolectric.Shadows.shadowOf(w)
        val origin = dev.agdroid.core.PageOrigin.host("P2")
        rule.waitUntil(5000) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            shadow.lastLoadedUrl == "https://$origin/proj/a.md"
        }
        assertEquals(1, fetched.count { it == "/proj/a.md" })

        // Start a slow cross-document link prepare from a.md#sec, then press Back to a.md before slow.md finishes
        rule.runOnIdle {
            shadow.pushEntryToHistory("https://$origin/proj/a.md")
            shadow.pushEntryToHistory("https://$origin/proj/a.md#sec")
        }
        fun req(url: String) = object : android.webkit.WebResourceRequest {
            override fun getUrl() = android.net.Uri.parse(url)
            override fun isForMainFrame() = true
            override fun isRedirect() = false
            override fun hasGesture() = true
            override fun getMethod() = "GET"
            override fun getRequestHeaders() = emptyMap<String, String>()
        }
        rule.runOnIdle { shadow.webViewClient.shouldOverrideUrlLoading(w, req("https://$origin/proj/slow.md")) }
        assertTrue(slowStarted.await(5, java.util.concurrent.TimeUnit.SECONDS))

        failAll = true
        val fetchesBefore = fetched.size
        val backBefore = shadow.goBackInvocations
        val fwdBefore = shadow.goForwardInvocations

        // Back to /proj/a.md cancels pending slow.md and succeeds without refetching
        rule.runOnIdle { control.back() }
        assertEquals(fetchesBefore, fetched.size)
        assertEquals(backBefore + 1, shadow.goBackInvocations)

        // Release slow.md: it must NOT override the page once it returns!
        releaseSlow.countDown()
        rule.waitForIdle()
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals("https://$origin/proj/a.md", shadow.lastLoadedUrl)

        // Forward back to /proj/a.md#sec (same document) succeeds without refetching
        rule.runOnIdle { control.forward() }
        assertEquals(fetchesBefore, fetched.size)
        assertEquals(fwdBefore + 1, shadow.goForwardInvocations)

        // Cross-document Back while disconnected prepares /proj/a.md, fails, and keeps /proj/b.md intact
        rule.runOnIdle { shadow.pushEntryToHistory("https://$origin/proj/b.md") }
        val backBeforeCross = shadow.goBackInvocations
        rule.runOnIdle { control.back() }
        rule.waitUntil(5000) { fetched.size > fetchesBefore }
        rule.waitForIdle()
        assertEquals(backBeforeCross, shadow.goBackInvocations)
    }

    // Document-страница пропускает ровно один main-frame data:-запрос (loadDataWithBaseURL на Chromium 145+)
    // и data:-подресурсы (ограниченные CSP), но режет 403 любые повторные data:-навигации, сеть и file://
    @Test fun documentAllowsSingleMainFrameDataLoadAndBlocksNetworkFileAndSecondDataNavigation() {
        val page = dev.agdroid.core.PresentationPage("DOC-1", "T", "doc.html", dev.agdroid.core.PageSource.Document("/proj/doc.html"))
        val control = PageControl()
        var root: android.view.View? = null
        val fetches = java.util.concurrent.atomic.AtomicInteger(0)
        rule.setContent {
            root = androidx.compose.ui.platform.LocalView.current
            MaterialTheme(colorScheme = darkColorScheme()) {
                PageWeb(page, { _, _ ->
                    val n = fetches.incrementAndGet()
                    dev.agdroid.ssh.PageServeClient.Response("text/html", "<!doctype html><p>v$n</p>".toByteArray())
                }, control = control)
            }
        }
        fun find(v: android.view.View): android.webkit.WebView? = v as? android.webkit.WebView
            ?: (v as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { find(g.getChildAt(it)) } }
        rule.waitUntil(5000) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            val w = root?.rootView?.let(::find)
            w != null && org.robolectric.Shadows.shadowOf(w).lastLoadDataWithBaseURL?.data?.contains("v1") == true
        }
        rule.waitForIdle()
        assertEquals(1, fetches.get())
        val w = find(root!!.rootView)!!
        val client = org.robolectric.Shadows.shadowOf(w).webViewClient
        fun req(url: String, mainFrame: Boolean) = object : android.webkit.WebResourceRequest {
            override fun getUrl() = android.net.Uri.parse(url)
            override fun isForMainFrame() = mainFrame
            override fun isRedirect() = false
            override fun hasGesture() = false
            override fun getMethod() = "GET"
            override fun getRequestHeaders() = emptyMap<String, String>()
        }

        // 1. First main-frame data: load (from loadDataWithBaseURL) is permitted (returns null)
        assertEquals(null, client.shouldInterceptRequest(w, req("data:text/html;charset=utf-8;base64,AA==", mainFrame = true)))
        // 2. Second main-frame data: navigation (e.g. meta refresh) is blocked with 403
        assertEquals(403, client.shouldInterceptRequest(w, req("data:text/html,<script>alert(1)</script>", mainFrame = true))?.statusCode)
        // 3. Inline data: subresource is permitted (governed by CSP)
        assertEquals(null, client.shouldInterceptRequest(w, req("data:image/png;base64,AA==", mainFrame = false)))
        // 4. External network and file:// requests are blocked with 403
        assertEquals(403, client.shouldInterceptRequest(w, req("http://127.0.0.1/leak", mainFrame = false))?.statusCode)
        assertEquals(403, client.shouldInterceptRequest(w, req("https://example.com/a.js", mainFrame = false))?.statusCode)
        assertEquals(403, client.shouldInterceptRequest(w, req("file:///etc/hosts", mainFrame = false))?.statusCode)

        // 5. Refresh (control.reload()) re-fetches from the Mac and rearms the single main-frame data: permit
        rule.runOnIdle { control.reload() }
        rule.waitUntil(5000) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            org.robolectric.Shadows.shadowOf(w).lastLoadDataWithBaseURL?.data?.contains("v2") == true
        }
        rule.waitForIdle()
        assertEquals(2, fetches.get())
        assertEquals(null, client.shouldInterceptRequest(w, req("data:text/html;charset=utf-8;base64,AA==", mainFrame = true)))
        assertEquals(403, client.shouldInterceptRequest(w, req("data:text/html,<script>alert(1)</script>", mainFrame = true))?.statusCode)
    }

    // Начальная загрузка PageWeb (Markdown) читает документ и каждую картинку ровно один раз,
    // а shouldInterceptRequest не пересылает подресурсы Markdown в fetch (бюджет и дедупликация не обходятся).
    @Test fun markdownPageWebFetchesOnceOnMountAndBlocksSubresourceIntercept() {
        val counts = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()
        val page = dev.agdroid.core.PresentationPage("MD-ONCE", "T", "doc.md", dev.agdroid.core.PageSource.Markdown("/proj/doc.md"))
        val png1x1 = java.util.Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="
        )
        var root: android.view.View? = null
        rule.setContent {
            root = androidx.compose.ui.platform.LocalView.current
            MaterialTheme(colorScheme = darkColorScheme()) {
                PageWeb(page, { path, _ ->
                    counts.computeIfAbsent(path) { java.util.concurrent.atomic.AtomicInteger(0) }.incrementAndGet()
                    when (path) {
                        "/proj/doc.md" -> dev.agdroid.ssh.PageServeClient.Response("text/markdown", "![ok](ok.png) ![m1](missing.png) ![m2](./missing.png)".toByteArray())
                        "/proj/ok.png" -> dev.agdroid.ssh.PageServeClient.Response("image/png", png1x1)
                        else -> throw dev.agdroid.ssh.PageServeClient.Failed("not found")
                    }
                })
            }
        }
        fun find(v: android.view.View): android.webkit.WebView? = v as? android.webkit.WebView
            ?: (v as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { find(g.getChildAt(it)) } }
        rule.waitUntil(5000) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            val w = root?.rootView?.let(::find)
            w != null && org.robolectric.Shadows.shadowOf(w).lastLoadDataWithBaseURL != null
        }
        rule.waitForIdle()
        val w = find(root!!.rootView)!!
        val client = org.robolectric.Shadows.shadowOf(w).webViewClient
        val origin = dev.agdroid.core.PageOrigin.host("MD-ONCE")
        fun req(url: String, mainFrame: Boolean) = object : android.webkit.WebResourceRequest {
            override fun getUrl() = android.net.Uri.parse(url)
            override fun isForMainFrame() = mainFrame
            override fun isRedirect() = false
            override fun hasGesture() = false
            override fun getMethod() = "GET"
            override fun getRequestHeaders() = emptyMap<String, String>()
        }

        // Subresource request to origin (e.g. an unembedded image) must return 404 without calling fetch
        assertEquals(404, client.shouldInterceptRequest(w, req("https://$origin/proj/missing.png", mainFrame = false))?.statusCode)
        assertEquals(404, client.shouldInterceptRequest(w, req("https://$origin/proj/doc.md", mainFrame = true))?.statusCode)

        // Exact fetch counts on initial mount: doc.md, ok.png, and missing.png fetched exactly once
        assertEquals(1, counts["/proj/doc.md"]?.get() ?: 0)
        assertEquals(1, counts["/proj/ok.png"]?.get() ?: 0)
        assertEquals(1, counts["/proj/missing.png"]?.get() ?: 0)
    }
}
