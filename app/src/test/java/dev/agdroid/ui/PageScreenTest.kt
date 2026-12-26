package dev.agdroid.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.agdroid.R
import dev.agdroid.core.CatalogSession
import dev.agdroid.core.PageCatalogWatch
import dev.agdroid.core.PageLoadLatch
import dev.agdroid.core.PageSource
import dev.agdroid.core.PresentationPage
import dev.agdroid.core.SessionRow
import dev.agdroid.core.UiText
import dev.agdroid.ssh.CatalogStream
import dev.agdroid.ssh.FakeMac
import dev.agdroid.ssh.HostCheck
import dev.agdroid.ssh.HostConnection
import dev.agdroid.ssh.PageLink
import dev.agdroid.ssh.PageServeClient
import dev.agdroid.ssh.PageSessionLink
import dev.agdroid.ssh.ecKeyPair
import dev.agdroid.ssh.ecOpenSsh
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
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

    @Test fun urlPageShowsWebWithNavigationAndOrigin() {
        mac.pageAttachReply = page("""{"url":{"_0":"https://example.com/"}}""")
        show()
        waitTag("page-web")
        rule.onNodeWithTag("page-nav").assertExists()
        rule.onNodeWithText("example.com").assertExists()
        rule.onNodeWithText("mac").assertExists()
    }

    @Test fun filePageShowsSessionTitleAndFileIdentity() {
        mac.pageTokens += "T"
        mac.pageAttachReply = page("""{"file":{"path":"/p/report.html"}}""")
        mac.pageFiles["/p/report.html"] = "text/html" to "<p>hi</p>".toByteArray()
        show()
        waitTag("page-web")
        rule.onNodeWithText("Отчёт").assertExists()
        rule.onNodeWithText("mac · report.html").assertExists()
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

    /** Управляемый транспорт для проверки поведения `PageScreen` без SSH. */
    private class StubPageLink(override val session: String = "S") : PageSessionLink {
        private val _state = MutableStateFlow<PageLink.Phase>(PageLink.Phase.Opening)
        override val state: StateFlow<PageLink.Phase> = _state
        private val _liveEpoch = MutableStateFlow(0L)
        override val liveEpoch: StateFlow<Long> = _liveEpoch
        override val loadLatch = PageLoadLatch()
        var retries = 0
        var markedGone = false
        var closed = false

        var fetches = 0
        var fetchOverride: ((String) -> PageServeClient.Response)? = null

        fun emitLive(page: PresentationPage) {
            _liveEpoch.value = _liveEpoch.value + 1L
            _state.value = PageLink.Phase.Live(page)
        }

        fun emitReconnecting(page: PresentationPage?) {
            loadLatch.onConnectionLost()
            _state.value = PageLink.Phase.Reconnecting(page, UiText.of(R.string.link_dropped))
        }

        fun emitFailed(reason: String) {
            _state.value = PageLink.Phase.Failed(UiText.raw(reason))
        }

        override fun start() {}
        override fun retry() { retries++ }
        override fun markGone() { markedGone = true; _state.value = PageLink.Phase.Gone }
        override fun fetch(path: String, timeoutMs: Long): PageServeClient.Response {
            fetches++
            return fetchOverride?.invoke(path) ?: PageServeClient.Response("text/html", "<p>ok</p>".toByteArray())
        }
        override fun bridge(request: String) = """{"ok":true}"""
        override fun close() { closed = true }
    }

    private fun findWebView(v: android.view.View): android.webkit.WebView? = v as? android.webkit.WebView
        ?: (v as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { findWebView(g.getChildAt(it)) } }

    @Test fun redirectsUpdateTopAppBarOriginWithoutCredentialsOrPath() {
        val link = StubPageLink()
        val p = PresentationPage("P", "T", "https://example.com/", PageSource.Url("https://user:secret@example.com:443/start?a=1"), navigation = true, browse = true)
        var root: android.view.View? = null
        rule.setContent {
            root = androidx.compose.ui.platform.LocalView.current
            MaterialTheme(colorScheme = darkColorScheme()) { PageScreen("Документация", "mac", link, onBack = {}) }
        }
        link.emitLive(p)
        waitTag("page-web")
        rule.onNodeWithText("example.com").assertExists()

        val w = findWebView(root!!.rootView)!!
        val client = org.robolectric.Shadows.shadowOf(w).webViewClient
        rule.runOnIdle { client.onPageFinished(w, "https://alice:pw@docs.example:8443/private/page?token=1") }
        rule.onNodeWithText("docs.example:8443").assertExists()

        rule.runOnIdle { client.onPageStarted(w, "http://bob:hunter2@staging.example:8080/login", null) }
        rule.onNodeWithText("http://staging.example:8080").assertExists()

        rule.runOnIdle { client.doUpdateVisitedHistory(w, "http://plain.example:80/home", false) }
        rule.onNodeWithText("http://plain.example").assertExists()

        // Некорректный URL с логином/паролем и портом 0 никогда не светит учётные данные в заголовке
        rule.runOnIdle { client.onPageStarted(w, "https://user:secret@example.com:0/private?token=123", null) }
        rule.onNodeWithText("Некорректный адрес").assertExists()
    }

    @Test fun interruptedLoadReloadsOnceOnRejoinWhileCompletedPagePreservesState() {
        val link = StubPageLink()
        val p1 = PresentationPage("P1", "T1", "index.html", PageSource.File("/docs/index.html", "/docs"), navigation = true)
        val p2 = PresentationPage("P2", "T2", "index.html", PageSource.File("/docs/index.html", "/docs"), navigation = true)
        val p3 = PresentationPage("P3", "T3", "index.html", PageSource.File("/docs/index.html", "/docs"), navigation = true)
        var root: android.view.View? = null
        rule.setContent {
            root = androidx.compose.ui.platform.LocalView.current
            MaterialTheme(colorScheme = darkColorScheme()) { PageScreen("Отчёт", "mac", link, onBack = {}) }
        }
        link.emitLive(p1)
        waitTag("page-web")
        val w = findWebView(root!!.rootView)!!
        val shadow = org.robolectric.Shadows.shadowOf(w)
        val url = dev.agdroid.core.PageOrigin.url("P1", "/docs/index.html")
        rule.runOnIdle { shadow.webViewClient.onPageStarted(w, url, null) }

        // Обрыв во время загрузки + поздний onPageFinished -> один reload при возврате
        link.emitReconnecting(p1)
        rule.runOnIdle { shadow.webViewClient.onPageFinished(w, url) }
        val reloadsBefore = shadow.reloadInvocations
        link.emitLive(p2)
        rule.waitUntil(3000) { shadow.reloadInvocations == reloadsBefore + 1 }

        // Чистое завершение загрузки -> следующий обрыв и возврат дают 0 перезагрузок
        rule.runOnIdle { shadow.webViewClient.onPageStarted(w, url, null); shadow.webViewClient.onPageFinished(w, url) }
        link.emitReconnecting(p2)
        link.emitLive(p3)
        rule.waitForIdle()
        assertEquals(reloadsBefore + 1, shadow.reloadInvocations)
    }

    @Test fun reconnectingKeepsWebViewMountedAndGatesNavigationAndSystemBack() {
        val link = StubPageLink()
        val p = PresentationPage("P1", "T1", "index.html", PageSource.File("/docs/index.html", "/docs"), navigation = true)
        var left = 0
        var root: android.view.View? = null
        var dispatcher: androidx.activity.OnBackPressedDispatcher? = null
        rule.setContent {
            root = androidx.compose.ui.platform.LocalView.current
            dispatcher = androidx.activity.compose.LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
            androidx.activity.compose.BackHandler { left++ }
            MaterialTheme(colorScheme = darkColorScheme()) { PageScreen("Отчёт", "mac", link, onBack = { left++ }) }
        }
        link.emitLive(p)
        waitTag("page-web")
        val w = findWebView(root!!.rootView)!!
        val shadow = org.robolectric.Shadows.shadowOf(w)
        val url = dev.agdroid.core.PageOrigin.url("P1", "/docs/second.html")
        rule.runOnIdle {
            shadow.setCanGoBack(true)
            shadow.webViewClient.onPageFinished(w, url)
        }
        rule.onNodeWithTag("page-nav-back").assertIsEnabled()
        rule.onNodeWithTag("page-nav-reload").assertIsEnabled()

        // При переподключении WebView остаётся на экране, но навигация и системное «назад» закрыты
        link.emitReconnecting(p)
        waitTag("page-banner")
        rule.onNodeWithTag("page-web").assertExists()
        rule.onNodeWithTag("page-nav-back").assertIsNotEnabled()
        rule.onNodeWithTag("page-nav-forward").assertIsNotEnabled()
        rule.onNodeWithTag("page-nav-reload").assertIsNotEnabled()

        // shouldOverrideUrlLoading блокирует переходы, пока !live
        val req = object : android.webkit.WebResourceRequest {
            override fun getUrl() = android.net.Uri.parse(url)
            override fun isForMainFrame() = true
            override fun isRedirect() = false
            override fun hasGesture() = true
            override fun getMethod() = "GET"
            override fun getRequestHeaders() = emptyMap<String, String>()
        }
        assertTrue(shadow.webViewClient.shouldOverrideUrlLoading(w, req))
        // POST-отправка формы обходит shouldOverrideUrlLoading: interceptor отвечает 204 и не трогает DOM/fetch/latch
        val postReq = object : android.webkit.WebResourceRequest {
            override fun getUrl() = android.net.Uri.parse(url)
            override fun isForMainFrame() = true
            override fun isRedirect() = false
            override fun hasGesture() = true
            override fun getMethod() = "POST"
            override fun getRequestHeaders() = emptyMap<String, String>()
        }
        val fetchesBefore = link.fetches
        val postResp = shadow.webViewClient.shouldInterceptRequest(w, postReq)
        assertEquals(204, postResp?.statusCode)
        assertEquals(fetchesBefore, link.fetches)
        assertEquals(PageLoadLatch.LoadState.LOADED, link.loadLatch.currentLoadState())

        // Даже если транспорт оборвался до рекомпозиции Compose (live=true в UI, но liveNow=false на ссылке),
        // POST всё равно получает 204, а не 404
        link.emitLive(p)
        rule.waitForIdle()
        link.emitReconnecting(p) // без waitForIdle: проверяем синхронное чтение liveNow до кадра Compose
        val racingPostResp = shadow.webViewClient.shouldInterceptRequest(w, postReq)
        assertEquals(204, racingPostResp?.statusCode)
        assertEquals(fetchesBefore, link.fetches)
        assertEquals(PageLoadLatch.LoadState.LOADED, link.loadLatch.currentLoadState())

        // И если сам запрос POST упал с TransportLost, пока liveNow ещё true (SSH write error до EOF или после rejoin),
        // ответ всё равно 204, а не 404
        link.emitLive(p)
        rule.waitForIdle()
        link.fetchOverride = { throw PageServeClient.TransportLost("channel closed") }
        val writeLostPostResp = shadow.webViewClient.shouldInterceptRequest(w, postReq)
        assertEquals(204, writeLostPostResp?.statusCode)
        assertEquals(PageLoadLatch.LoadState.LOADED, link.loadLatch.currentLoadState())
        link.fetchOverride = null

        // Обычный отказ мака на живом канале (не TransportLost) остаётся 404
        link.fetchOverride = { throw PageServeClient.Failed("file is outside the page's folder") }
        val serverRefusedPostResp = shadow.webViewClient.shouldInterceptRequest(w, postReq)
        assertEquals(404, serverRefusedPostResp?.statusCode)
        link.fetchOverride = null
        link.emitReconnecting(p)
        rule.waitForIdle()

        rule.runOnIdle { dispatcher!!.onBackPressed() }
        assertEquals("во время переподключения системное «назад» не листает WebView", 0, shadow.goBackInvocations)
        assertTrue("системное «назад» уходит с экрана", left >= 1)
    }

    @Test fun liveRenamePendingSnapshotFailedRetryAndConfirmedGoneAreDistinct() {
        val link = StubPageLink()
        val p = PresentationPage("P1", "T1", "index.html", PageSource.File("/docs/index.html", "/docs"))
        var catalog by mutableStateOf<PageCatalogWatch>(PageCatalogWatch.Pending)
        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                PageScreen("Старое имя", "mac", link, onBack = { backs++ }, catalog = catalog)
            }
        }
        link.emitLive(p)
        waitTag("page-web")
        rule.onNodeWithText("Старое имя").assertExists()

        // Живое переименование из каталога
        catalog = PageCatalogWatch.Present("Новое имя")
        rule.onNodeWithText("Новое имя").assertExists()

        // Временный Pending каталога не сбрасывает имя и не помечает Gone
        catalog = PageCatalogWatch.Pending
        rule.onNodeWithText("Новое имя").assertExists()
        rule.onNodeWithTag("page-web").assertExists()

        // Временная ошибка (Failed) предлагает «Повторить»
        link.emitFailed("temporary refusal")
        waitTag("page-message")
        rule.onNodeWithText("temporary refusal").assertExists()
        rule.onNodeWithTag("page-retry").assertExists().performClick()
        assertEquals(1, link.retries)

        // Восстановление после Retry
        link.emitLive(p)
        waitTag("page-web")

        // Подтверждённое удаление из каталога (Gone) — без бесполезной кнопки «Повторить»
        catalog = PageCatalogWatch.Gone
        waitTag("page-message")
        assertTrue(link.markedGone)
        rule.onNodeWithText("«Новое имя» закрыта на mac").assertExists()
        rule.onNodeWithTag("page-retry").assertDoesNotExist()
        rule.onNodeWithText("Назад").performClick()
        assertEquals(1, backs)
    }
}
