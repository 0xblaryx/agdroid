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
            MaterialTheme(colorScheme = darkColorScheme()) { PageWeb(page, { error("no fetch") }, onBars = { bars += it }) }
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
            MaterialTheme(colorScheme = darkColorScheme()) { PageWeb(page, { error("no fetch") }, takesBack = true) }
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
            MaterialTheme(colorScheme = darkColorScheme()) { PageWeb(page, { error("no fetch") }, takesBack = false) }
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

    @Test fun liveHostLookChangeUpdatesWithoutReloadingAndPreservesJsOffPolicy() {
        var root: android.view.View? = null
        val look = androidx.compose.runtime.mutableStateOf<dev.agdroid.core.HostLook?>(
            dev.agdroid.core.HostLook(foreground = "#cdd6f4", background = "#1e1e2e", palette = listOf("#45475a", "#f38ba8")),
        )
        val urlPage = dev.agdroid.core.PresentationPage("P1", "T", "example.com", dev.agdroid.core.PageSource.Url("https://example.com/"), javascript = false)
        val filePage = dev.agdroid.core.PresentationPage("P2", "T", "index.html", dev.agdroid.core.PageSource.File("/p/index.html", null), javascript = false)
        val docPage = dev.agdroid.core.PresentationPage("P3", "T", "doc.html", dev.agdroid.core.PageSource.Document("/p/doc.html"), javascript = false)
        val activePage = androidx.compose.runtime.mutableStateOf(urlPage)
        rule.setContent {
            root = androidx.compose.ui.platform.LocalView.current
            MaterialTheme(colorScheme = Palettes.light) {
                androidx.compose.runtime.key(activePage.value.page) {
                    PageWeb(
                        activePage.value,
                        fetch = { dev.agdroid.ssh.PageServeClient.Response("text/html", "<html><head></head><body>hi</body></html>".toByteArray()) },
                        hostLook = look.value,
                    )
                }
            }
        }
        fun find(v: android.view.View): android.webkit.WebView? = v as? android.webkit.WebView
            ?: (v as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { find(g.getChildAt(it)) } }
        rule.waitForIdle()
        val urlWeb = find(root!!.rootView)!!
        val urlShadow = org.robolectric.Shadows.shadowOf(urlWeb)
        assertEquals(false, urlWeb.settings.javaScriptEnabled)
        assertEquals("https://example.com/", urlShadow.lastLoadedUrl)
        // Live appearance change must NOT reload back to initial URL or enable JS on a JS-off URL page
        rule.runOnIdle { urlWeb.loadUrl("https://example.com/step2") }
        assertEquals("https://example.com/step2", urlShadow.lastLoadedUrl)
        look.value = dev.agdroid.core.HostLook(foreground = "#24292f", background = "#fafafa", palette = listOf("#111111", "#cf222e"))
        rule.waitForIdle()
        assertEquals("https://example.com/step2", urlShadow.lastLoadedUrl)
        assertEquals(false, urlWeb.settings.javaScriptEnabled)
        assertEquals(android.graphics.Color.parseColor("#fafafa"), urlShadow.backgroundColor)

        // JS-off file page without bridge keeps javaScriptEnabled false, injects script-src 'none' CSP, and reads updated hostLook on next request
        activePage.value = filePage
        rule.waitForIdle()
        val fileWeb = find(root.rootView)!!
        val fileShadow = org.robolectric.Shadows.shadowOf(fileWeb)
        assertEquals(false, fileWeb.settings.javaScriptEnabled)
        val req = object : android.webkit.WebResourceRequest {
            override fun getUrl() = android.net.Uri.parse(dev.agdroid.core.PageOrigin.url(filePage.page, "/p/next.html"))
            override fun isForMainFrame() = true
            override fun isRedirect() = false
            override fun hasGesture() = false
            override fun getMethod() = "GET"
            override fun getRequestHeaders() = emptyMap<String, String>()
        }
        val resp1 = fileShadow.webViewClient.shouldInterceptRequest(fileWeb, req)!!
        val html1 = resp1.data.readBytes().toString(Charsets.UTF_8)
        assertTrue("CSP header required for JS-off file page", resp1.responseHeaders["Content-Security-Policy"]?.contains("script-src 'none'") == true)
        assertTrue("CSP meta required for JS-off file page", html1.contains("http-equiv=\"Content-Security-Policy\""))
        assertTrue("No script tag injected on non-bridged JS-off file page", !html1.contains("<script"))
        assertTrue("Light host background injected", html1.contains("--agterm-background: #fafafa;"))

        look.value = dev.agdroid.core.HostLook(foreground = "#cdd6f4", background = "#1e1e2e", palette = listOf("#45475a", "#f38ba8"))
        rule.waitForIdle()
        val resp2 = fileShadow.webViewClient.shouldInterceptRequest(fileWeb, req)!!
        val html2 = resp2.data.readBytes().toString(Charsets.UTF_8)
        assertTrue("Next navigation uses updated hostLook", html2.contains("--agterm-background: #1e1e2e;"))
        assertTrue("Next navigation uses updated palette", html2.contains("--agterm-color-1: #f38ba8;"))

        // JS-off file page blocks cross-origin main-frame POST requests in shouldInterceptRequest (403)
        val foreignPost = object : android.webkit.WebResourceRequest {
            override fun getUrl() = android.net.Uri.parse("https://evil.example/post")
            override fun isForMainFrame() = true
            override fun isRedirect() = false
            override fun hasGesture() = false
            override fun getMethod() = "POST"
            override fun getRequestHeaders() = emptyMap<String, String>()
        }
        val blocked = fileShadow.webViewClient.shouldInterceptRequest(fileWeb, foreignPost)!!
        assertEquals(403, blocked.statusCode)

        // Adversarial head-less / <header> / abrupt-comment <!--> / <!---> / --!> / vertical tab / quoted-> / leading comment before doctype
        val headerOnly = injectTheme("<!doctype html><body><header><h1>Hi</h1></header><script>evil()</script></body>", ":where(html){}", nonce = "N1", noScript = true)
        assertTrue(headerOnly.startsWith("<!doctype html><meta http-equiv=\"Content-Security-Policy\""))
        assertTrue(headerOnly.indexOf("Content-Security-Policy") < headerOnly.indexOf("<body>"))
        val bareHeader = injectTheme("<header>top</header><script>evil()</script>", ":where(html){}", nonce = "N1", noScript = true)
        assertTrue(bareHeader.startsWith("<meta http-equiv=\"Content-Security-Policy\""))
        val commentedHead = injectTheme("<!-- <head> --><body><script>evil()</script></body>", ":where(html){}", nonce = "N1", noScript = true)
        assertTrue(commentedHead.startsWith("<!-- <head> --><meta http-equiv=\"Content-Security-Policy\""))
        val commentBeforeDoctype = injectTheme("<!-- banner -->\n<!doctype html><html><head><title>x</title></head><body></body></html>", ":where(html){}", nonce = "N1", noScript = true)
        assertTrue(commentBeforeDoctype.startsWith("<!-- banner -->\n<!doctype html><html><head><meta http-equiv=\"Content-Security-Policy\""))
        val abruptComment = injectTheme("<!doctype html><!--><script>evil()</script><head></head>-->", ":where(html){}", nonce = "N1", noScript = true)
        assertTrue(abruptComment.startsWith("<!doctype html><!--><meta http-equiv=\"Content-Security-Policy\""))
        assertTrue(abruptComment.indexOf("Content-Security-Policy") < abruptComment.indexOf("<script>evil()"))
        val abruptDash = injectTheme("<!doctype html><!---><script>evil()</script>-->", ":where(html){}", nonce = "N1", noScript = true)
        assertTrue(abruptDash.startsWith("<!doctype html><!---><meta http-equiv=\"Content-Security-Policy\""))
        val bangComment = injectTheme("<!-- c --!><script>evil()</script>-->", ":where(html){}", nonce = "N1", noScript = true)
        assertTrue(bangComment.startsWith("<!-- c --!><meta http-equiv=\"Content-Security-Policy\""))
        val verticalTab = injectTheme("\u000B<head></head><script>evil()</script>", ":where(html){}", nonce = "N1", noScript = true)
        assertTrue(verticalTab.startsWith("<meta http-equiv=\"Content-Security-Policy\""))
        assertTrue(verticalTab.indexOf("Content-Security-Policy") < verticalTab.indexOf('\u000B'))
        val strayQuoteAttr = injectTheme("<head a=b\" c=\">\"><script>evil()</script>", ":where(html){}", nonce = "N1", noScript = true)
        assertTrue(strayQuoteAttr.startsWith("<meta http-equiv=\"Content-Security-Policy\""))
        val quotedGt = injectTheme("<html x=a\"b><script>evil()</script>\"><head></head>", ":where(html){}", nonce = "N1", noScript = true)
        assertTrue(quotedGt.startsWith("<meta http-equiv=\"Content-Security-Policy\""))
        val adversarial = injectTheme("<script>evil()</script><head></head><body></body>", ":where(html){}", nonce = "N1", noScript = true)
        assertTrue(adversarial.indexOf("Content-Security-Policy") in 0 until adversarial.indexOf("<script>evil()"))

        // Document page keeps javaScriptEnabled false, enforces script-src 'none' HTTP CSP via shouldInterceptRequest, blocks all other requests (403), and does not reload on live theme change
        activePage.value = docPage
        rule.waitForIdle()
        val docWeb = find(root.rootView)!!
        val docShadow = org.robolectric.Shadows.shadowOf(docWeb)
        assertEquals(false, docWeb.settings.javaScriptEnabled)
        assertEquals(dev.agdroid.core.PageOrigin.url(docPage.page, "/p/doc.html"), docShadow.lastLoadedUrl)
        val docReq = object : android.webkit.WebResourceRequest {
            override fun getUrl() = android.net.Uri.parse(dev.agdroid.core.PageOrigin.url(docPage.page, "/p/doc.html"))
            override fun isForMainFrame() = true
            override fun isRedirect() = false
            override fun hasGesture() = false
            override fun getMethod() = "GET"
            override fun getRequestHeaders() = emptyMap<String, String>()
        }
        val docResp = docShadow.webViewClient.shouldInterceptRequest(docWeb, docReq)!!
        assertEquals(200, docResp.statusCode)
        val docCsp = docResp.responseHeaders["Content-Security-Policy"].orEmpty()
        assertTrue(docCsp.contains("default-src 'none'"))
        assertTrue(docCsp.contains("script-src 'none'"))
        assertTrue(docCsp.contains("frame-src 'none'"))
        assertTrue(docCsp.contains("form-action 'none'"))
        val docBody = docResp.data.readBytes().toString(Charsets.UTF_8)
        assertTrue("Document injects no script tags", !docBody.contains("<script"))
        assertTrue("Document includes @media (scripting: none) recalc hook", docBody.contains("@media (scripting: none)"))
        val docSub = object : android.webkit.WebResourceRequest {
            override fun getUrl() = android.net.Uri.parse("https://evil.example/a.js")
            override fun isForMainFrame() = false
            override fun isRedirect() = false
            override fun hasGesture() = false
            override fun getMethod() = "GET"
            override fun getRequestHeaders() = emptyMap<String, String>()
        }
        assertEquals(403, docShadow.webViewClient.shouldInterceptRequest(docWeb, docSub)!!.statusCode)
        rule.runOnIdle { docWeb.loadUrl("https://example.com/sentinel") }
        look.value = dev.agdroid.core.HostLook(foreground = "#24292f", background = "#fafafa")
        rule.waitForIdle()
        assertEquals("document must not reload on live theme change", "https://example.com/sentinel", docShadow.lastLoadedUrl)
        assertEquals(android.graphics.Color.parseColor("#fafafa"), docShadow.backgroundColor)
        assertEquals("JS stays off while loading", false, docWeb.settings.javaScriptEnabled)
    }

    @Test fun subframeAndNoHistoryControlsDoNotStickLoadingAndCanceledLoadDoesNotReenableJs() {
        var root: android.view.View? = null
        val look = androidx.compose.runtime.mutableStateOf<dev.agdroid.core.HostLook?>(
            dev.agdroid.core.HostLook(foreground = "#cdd6f4", background = "#1e1e2e"),
        )
        val control = PageControl()
        val filePage = dev.agdroid.core.PresentationPage("P4", "T", "a.html", dev.agdroid.core.PageSource.File("/p/a.html", "/p"), javascript = false)
        rule.setContent {
            root = androidx.compose.ui.platform.LocalView.current
            MaterialTheme(colorScheme = Palettes.light) {
                PageWeb(
                    filePage,
                    fetch = { dev.agdroid.ssh.PageServeClient.Response("text/html", "<html><head></head><body>hi</body></html>".toByteArray()) },
                    control = control,
                    hostLook = look.value,
                )
            }
        }
        fun find(v: android.view.View): android.webkit.WebView? = v as? android.webkit.WebView
            ?: (v as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { find(g.getChildAt(it)) } }
        fun req(url: String, mainFrame: Boolean) = object : android.webkit.WebResourceRequest {
            override fun getUrl() = android.net.Uri.parse(url)
            override fun isForMainFrame() = mainFrame
            override fun isRedirect() = false
            override fun hasGesture() = false
            override fun getMethod() = "GET"
            override fun getRequestHeaders() = emptyMap<String, String>()
        }
        rule.waitForIdle()
        val w = find(root!!.rootView)!!
        val shadow = org.robolectric.Shadows.shadowOf(w)
        val urlA = dev.agdroid.core.PageOrigin.url(filePage.page, "/p/a.html")
        val urlB = dev.agdroid.core.PageOrigin.url(filePage.page, "/p/b.html")
        val iframeUrl = dev.agdroid.core.PageOrigin.url(filePage.page, "/p/frame.html")

        // Finish initial load of a.html
        rule.runOnIdle {
            shadow.webViewClient.shouldInterceptRequest(w, req(urlA, mainFrame = true))
            shadow.webViewClient.onPageStarted(w, urlA, null)
            shadow.webChromeClient.onProgressChanged(w, 100)
            shadow.webViewClient.onPageFinished(w, urlA)
        }
        rule.waitForIdle()
        rule.onNodeWithTag("page-loading").assertDoesNotExist()
        assertEquals(false, w.settings.javaScriptEnabled)

        // Same-origin iframe navigation and no-history back/forward must NOT stick loading = true
        rule.runOnIdle {
            assertEquals(false, shadow.webViewClient.shouldOverrideUrlLoading(w, req(iframeUrl, mainFrame = false)))
            control.back()
            control.forward()
        }
        rule.waitForIdle()
        rule.onNodeWithTag("page-loading").assertDoesNotExist()

        // Start load B and queue a live theme change; canceled load A's onPageFinished (progress < 100 or stale URL)
        // must neither clear loading nor re-enable JS before load B actually finishes.
        rule.runOnIdle {
            shadow.webViewClient.onPageStarted(w, urlB, null)
            shadow.webChromeClient.onProgressChanged(w, 10)
        }
        look.value = dev.agdroid.core.HostLook(foreground = "#24292f", background = "#fafafa")
        rule.waitForIdle()
        rule.onNodeWithTag("page-loading").assertExists()
        assertEquals(false, w.settings.javaScriptEnabled)

        rule.runOnIdle {
            shadow.webViewClient.onPageFinished(w, urlA) // canceled A while progress == 10
        }
        rule.waitForIdle()
        rule.onNodeWithTag("page-loading").assertExists()
        assertEquals("canceled load must not enable JS while replacement loads", false, w.settings.javaScriptEnabled)

        rule.runOnIdle {
            shadow.webChromeClient.onProgressChanged(w, 100)
            shadow.webViewClient.onPageFinished(w, urlA) // stale URL even at progress 100
        }
        rule.waitForIdle()
        rule.onNodeWithTag("page-loading").assertExists()
        assertEquals("stale URL must not enable JS", false, w.settings.javaScriptEnabled)

        // Once load B actually finishes at progress 100, loading clears, pending theme update runs, and JS returns to false
        rule.runOnIdle {
            shadow.webViewClient.onPageFinished(w, urlB)
        }
        rule.waitForIdle()
        rule.onNodeWithTag("page-loading").assertDoesNotExist()
        assertTrue(shadow.lastEvaluatedJavascript?.contains("#fafafa") == true)
        rule.runOnIdle { shadow.lastEvaluatedJavascriptCallback?.onReceiveValue("null") }
        assertEquals("JS returns to false after transient update callback", false, w.settings.javaScriptEnabled)

        // history.replaceState() during startup updates visited URL without another onPageStarted;
        // onPageFinished with the replaced URL must clear loading (not be rejected as stale).
        val urlReplaced = dev.agdroid.core.PageOrigin.url(filePage.page, "/p/replaced?step=2")
        rule.runOnIdle {
            shadow.webViewClient.onPageStarted(w, urlB, null)
            shadow.webChromeClient.onProgressChanged(w, 50)
            shadow.webViewClient.doUpdateVisitedHistory(w, urlReplaced, false)
            shadow.webChromeClient.onProgressChanged(w, 100)
            shadow.webViewClient.onPageFinished(w, urlReplaced)
        }
        rule.waitForIdle()
        rule.onNodeWithTag("page-loading").assertDoesNotExist()
    }
}
