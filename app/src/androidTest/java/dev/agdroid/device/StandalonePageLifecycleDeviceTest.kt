package dev.agdroid.device

import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.WebViewFeature
import dev.agdroid.R
import dev.agdroid.core.PageCatalogWatch
import dev.agdroid.core.PageLoadLatch
import dev.agdroid.core.PageSource
import dev.agdroid.core.PresentationPage
import dev.agdroid.core.UiText
import dev.agdroid.ssh.PageLink
import dev.agdroid.ssh.PageServeClient
import dev.agdroid.ssh.PageSessionLink
import dev.agdroid.ui.PageScreen
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Инструментальная проверка жизненного цикла отдельной страницы на настоящем Chromium WebView + Compose:
 * - обрыв во время загрузки ресурса + поздний `onPageFinished` -> ровно 1 перезагрузка при возврате связи;
 * - догруженная форма `<input>` и история переживают переподключение с 0 перезагрузок, страница прокручивается,
 *   а навигация и мост заблокированы до возврата связи;
 * - редиректы обновляют origin в TopAppBar без логина/пароля и пути, сохраняя `http://` и нестандартный порт;
 * - живое переименование, pending-снапшот, временная ошибка (`Retry`) и подтверждённое удаление (`Gone`) различимы.
 */
@RunWith(AndroidJUnit4::class)
class StandalonePageLifecycleDeviceTest {
    @get:Rule val rule = createComposeRule()

    private class DeterministicPageLink(
        override val session: String = "S-DEV",
        private val onFetch: (String) -> PageServeClient.Response = { PageServeClient.Response("text/html", "<p>ok</p>".toByteArray()) },
        private val onBridge: (String) -> String = { """{"ok":true}""" },
        private val onRetryRequest: (DeterministicPageLink) -> Unit = {},
    ) : PageSessionLink {
        private val _state = MutableStateFlow<PageLink.Phase>(PageLink.Phase.Opening)
        override val state: StateFlow<PageLink.Phase> = _state
        private val _liveEpoch = MutableStateFlow(0L)
        override val liveEpoch: StateFlow<Long> = _liveEpoch
        override val loadLatch = PageLoadLatch()

        val fetches = ConcurrentHashMap<String, AtomicInteger>()
        val bridgeCalls = AtomicInteger(0)
        val retries = AtomicInteger(0)
        val markedGone = AtomicBoolean(false)
        @Volatile var connected = false
        private var shown: PresentationPage? = null

        fun emitLive(page: PresentationPage) {
            shown = page
            connected = true
            _liveEpoch.value = _liveEpoch.value + 1L
            _state.value = PageLink.Phase.Live(page)
        }

        fun drop() {
            connected = false
            loadLatch.onConnectionLost()
            _state.value = PageLink.Phase.Reconnecting(shown, UiText.of(R.string.link_dropped))
        }

        fun emitFailed(reason: String) {
            connected = false
            _state.value = PageLink.Phase.Failed(UiText.raw(reason))
        }

        fun fetchCount(path: String): Int = fetches[path]?.get() ?: 0

        override fun start() {}

        override fun retry() {
            if (markedGone.get()) return
            retries.incrementAndGet()
            onRetryRequest(this)
        }

        override fun markGone() {
            connected = false
            markedGone.set(true)
            _state.value = PageLink.Phase.Gone
        }

        override fun fetch(path: String, timeoutMs: Long): PageServeClient.Response {
            fetches.computeIfAbsent(path) { AtomicInteger(0) }.incrementAndGet()
            return onFetch(path)
        }

        override fun fetchImmediate(path: String, timeoutMs: Long): PageServeClient.Response {
            if (!connected) throw PageServeClient.Failed("no channel")
            return fetch(path, timeoutMs)
        }

        override fun captureBridge(): ((String) -> String)? {
            if (!connected || _state.value !is PageLink.Phase.Live) return null
            val epoch = _liveEpoch.value
            return { req ->
                if (!connected || _liveEpoch.value != epoch) throw PageServeClient.Failed("channel closed")
                bridge(req)
            }
        }

        override fun bridge(request: String): String {
            bridgeCalls.incrementAndGet()
            return onBridge(request)
        }

        override fun close() {
            connected = false
        }
    }

    private fun findWebView(v: View): WebView? = v as? WebView
        ?: (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { findWebView(g.getChildAt(it)) } }

    private fun evalJs(webView: WebView, script: String): String {
        val latch = CountDownLatch(1)
        val out = AtomicReference("")
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            webView.evaluateJavascript(script) { raw ->
                out.set(raw ?: "null")
                latch.countDown()
            }
        }
        assertTrue("JS evaluation timed out: $script", latch.await(10, TimeUnit.SECONDS))
        val raw = out.get()
        return runCatching { (Json.parseToJsonElement(raw) as? JsonPrimitive)?.content ?: raw }.getOrDefault(raw)
    }

    private fun waitForJs(webView: WebView, script: String, expected: String, timeoutMs: Long = 10_000) {
        rule.waitUntil(timeoutMs) { evalJs(webView, script) == expected }
    }

    @Test fun dropDuringResourceLoadWithLateOnPageFinishedReloadsOnceOnRejoin() {
        val scriptStarted = CountDownLatch(1)
        val releaseScript = CountDownLatch(1)
        val failFirstScript = AtomicBoolean(true)

        val link = DeterministicPageLink(onFetch = { path ->
            when (path) {
                "/p/index.html" -> PageServeClient.Response(
                    "text/html",
                    "<!doctype html><html><head><title>App</title></head><body><p id='status'>loading</p><script src='app.js'></script></body></html>".toByteArray(),
                )
                "/p/app.js" -> {
                    if (failFirstScript.compareAndSet(true, false)) {
                        scriptStarted.countDown()
                        assertTrue(releaseScript.await(10, TimeUnit.SECONDS))
                        throw PageServeClient.Failed("channel closed")
                    }
                    PageServeClient.Response(
                        "application/javascript",
                        "document.getElementById('status').textContent = 'ready';".toByteArray(),
                    )
                }
                else -> throw PageServeClient.Failed("not found: $path")
            }
        })

        val p1 = PresentationPage("DEV-P1", "T1", "index.html", PageSource.File("/p/index.html", "/p"), javascript = true, navigation = true)
        val p2 = PresentationPage("DEV-P2", "T2", "index.html", PageSource.File("/p/index.html", "/p"), javascript = true, navigation = true)
        val p3 = PresentationPage("DEV-P3", "T3", "index.html", PageSource.File("/p/index.html", "/p"), javascript = true, navigation = true)

        var root: View? = null
        rule.setContent {
            root = LocalView.current
            MaterialTheme(colorScheme = darkColorScheme()) {
                PageScreen("Report", "mac", link, onBack = {})
            }
        }
        link.emitLive(p1)
        rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("page-web")).fetchSemanticsNodes().isNotEmpty() }

        // Ждём, пока WebView реально запросит /p/app.js, и роняем канал в полёте до onPageFinished
        assertTrue("app.js resource request never arrived", scriptStarted.await(10, TimeUnit.SECONDS))
        link.drop()
        releaseScript.countDown()
        rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("page-banner")).fetchSemanticsNodes().isNotEmpty() }

        val webView = findWebView(root!!.rootView)!!
        waitForJs(webView, "document.getElementById('status') ? document.getElementById('status').textContent : ''", "loading")
        // Ждём настоящий поздний onPageFinished от Chromium и вдобавок явно впрыскиваем его — защёлка cutShort не должна сброситься
        rule.waitUntil(10_000) { link.loadLatch.currentLoadState() == PageLoadLatch.LoadState.LOADED }
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            webView.webViewClient.onPageFinished(webView, webView.url)
        }
        assertTrue("cutShort must survive late onPageFinished", link.loadLatch.isCutShort())

        // Возврат связи перезагружает страницу ровно один раз и догружает app.js
        link.emitLive(p2)
        waitForJs(webView, "document.getElementById('status') ? document.getElementById('status').textContent : ''", "ready")
        // Ждём завершения onPageFinished до второго обрыва, иначе drop() законно поймает ещё не завершённую загрузку
        rule.waitUntil(10_000) { link.loadLatch.currentLoadState() == PageLoadLatch.LoadState.LOADED }
        assertEquals(2, link.fetchCount("/p/index.html"))
        assertEquals(2, link.fetchCount("/p/app.js"))
        assertFalse(link.loadLatch.isCutShort())

        // После чистой загрузки повторный обрыв и возврат дают 0 перезагрузок
        link.drop()
        rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("page-banner")).fetchSemanticsNodes().isNotEmpty() }
        link.emitLive(p3)
        rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("page-banner")).fetchSemanticsNodes().isEmpty() }
        rule.waitForIdle()
        assertEquals(2, link.fetchCount("/p/index.html"))
        assertEquals("ready", evalJs(webView, "document.getElementById('status').textContent"))
    }

    @Test fun completedFormAndHistorySurviveReconnectWithZeroReloadsScrollableAndGated() {
        val tallBlocks = (1..80).joinToString("") { "<p style='height:48px'>Row $it</p>" }
        val link = DeterministicPageLink(onFetch = { path ->
            when (path) {
                "/p/index.html" -> PageServeClient.Response(
                    "text/html",
                    "<!doctype html><html><body><h1>Index</h1><a id='go' href='form.html'>Go Form</a></body></html>".toByteArray(),
                )
                "/p/form.html" -> PageServeClient.Response(
                    "text/html",
                    ("<!doctype html><html><body style='margin:0;padding:12px'>" +
                        "<form id='postForm' method='post' action='other.html'><input id='note' name='note' type='text' value=''></form>" +
                        "<a id='other' href='other.html'>Other</a>" +
                        "<p id='bridgeOut'>idle</p>" +
                        tallBlocks +
                        "</body></html>").toByteArray(),
                )
                "/p/other.html" -> PageServeClient.Response(
                    "text/html",
                    "<!doctype html><html><body><h1>Other</h1></body></html>".toByteArray(),
                )
                else -> throw PageServeClient.Failed("not found: $path")
            }
        })

        val p1 = PresentationPage("DEV-F1", "T1", "index.html", PageSource.File("/p/index.html", "/p"), javascript = true, navigation = true)
        val p2 = PresentationPage("DEV-F2", "T2", "index.html", PageSource.File("/p/index.html", "/p"), javascript = true, navigation = true)

        var root: View? = null
        rule.setContent {
            root = LocalView.current
            MaterialTheme(colorScheme = darkColorScheme()) {
                PageScreen("Form", "mac", link, onBack = {})
            }
        }
        link.emitLive(p1)
        rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("page-web")).fetchSemanticsNodes().isNotEmpty() }
        val webView = findWebView(root!!.rootView)!!
        waitForJs(webView, "document.querySelector('h1') ? document.querySelector('h1').textContent : ''", "Index")

        // Переходим на form.html через WebView.loadUrl (браузерная навигация создаёт настоящую запись истории,
        // не попадая под Chromium History Manipulation Intervention для программных JS-кликов без жеста)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            webView.loadUrl(dev.agdroid.core.PageOrigin.url("DEV-F1", "/p/form.html"))
        }
        waitForJs(webView, "document.getElementById('note') ? 'form' : ''", "form")
        rule.waitUntil(10_000) {
            link.loadLatch.currentLoadState() == PageLoadLatch.LoadState.LOADED &&
                runCatching { rule.onNodeWithTag("page-nav-back").assertIsEnabled(); true }.getOrDefault(false)
        }
        evalJs(webView, "(()=>{const i=document.getElementById('note');i.value='keep-me-42';i.dispatchEvent(new Event('input',{bubbles:true}));return i.value})()")
        assertEquals("keep-me-42", evalJs(webView, "document.getElementById('note').value"))
        assertEquals(1, link.fetchCount("/p/form.html"))

        // Обрыв связи: баннер виден, страница остаётся прокручиваемой, навигация и мост заблокированы
        link.drop()
        rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("page-banner")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("page-web").assertExists()
        rule.onNodeWithTag("page-nav-back").assertIsNotEnabled()
        rule.onNodeWithTag("page-nav-forward").assertIsNotEnabled()
        rule.onNodeWithTag("page-nav-reload").assertIsNotEnabled()

        // Прокрутка работает, пока страница переподключается
        rule.waitUntil(10_000) {
            var y = 0
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                webView.scrollBy(0, 300)
                y = webView.scrollY
            }
            y > 0
        }

        // Переход по ссылке и POST-отправка формы заблокированы (204 No Content сохраняет DOM и ввод)
        evalJs(webView, "document.getElementById('other').click(); 'clicked'")
        evalJs(webView, "document.getElementById('postForm').submit(); 'submitted'")
        rule.waitForIdle()
        assertEquals(0, link.fetchCount("/p/other.html"))
        assertEquals("keep-me-42", evalJs(webView, "document.getElementById('note').value"))

        // Мутация через мост agterm.request отклоняется во время переподключения
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            evalJs(
                webView,
                "agterm.request('session.notify',{args:{text:'blocked'}}).then(()=>{document.getElementById('bridgeOut').textContent='allowed'},e=>{document.getElementById('bridgeOut').textContent='err:'+e.message});'sent'",
            )
            waitForJs(webView, "document.getElementById('bridgeOut').textContent", "err:reconnecting")
            assertEquals(0, link.bridgeCalls.get())
        }

        // Возврат связи с новым UUID страницы: 0 перезагрузок, <input> и история WebView сохранены
        link.emitLive(p2)
        rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("page-banner")).fetchSemanticsNodes().isEmpty() }
        rule.waitUntil(10_000) {
            runCatching { rule.onNodeWithTag("page-nav-back").assertIsEnabled(); true }.getOrDefault(false)
        }
        assertEquals(1, link.fetchCount("/p/form.html"))
        assertEquals("keep-me-42", evalJs(webView, "document.getElementById('note').value"))
        rule.onNodeWithTag("page-nav-back").performClick()
        waitForJs(webView, "document.querySelector('h1') ? document.querySelector('h1').textContent : ''", "Index")
    }

    @Test fun redirectsUpdateTopAppBarOriginWithoutCredentialsOrPathKeepingHttpAndPort() {
        val landingBody = "<!doctype html><html><head><title>Landing</title></head><body><p id='ok'>landed</p></body></html>"
        val landingBytes = landingBody.toByteArray(Charsets.UTF_8)
        val targetServer = startHttpServer {
            "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${landingBytes.size}\r\nConnection: close\r\n\r\n" +
                landingBody
        }
        val redirectServer = startHttpServer {
            "HTTP/1.1 302 Found\r\nLocation: http://localhost:${targetServer.localPort}/secret/landing?token=abc\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        }
        try {
            val startUrl = "http://alice:hunter2@127.0.0.1:${redirectServer.localPort}/start/path?secret=1"
            // javascript=true нужен для evaluateJavascript проверки DOM в Chromium WebView
            val p = PresentationPage("DEV-URL", "T1", startUrl, PageSource.Url(startUrl), javascript = true, navigation = true, browse = true)
            val link = DeterministicPageLink()

            var root: View? = null
            rule.setContent {
                root = LocalView.current
                MaterialTheme(colorScheme = darkColorScheme()) {
                    PageScreen("Docs", "mac", link, onBack = {})
                }
            }
            link.emitLive(p)
            rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("page-web")).fetchSemanticsNodes().isNotEmpty() }
            val webView = findWebView(root!!.rootView)!!
            waitForJs(webView, "document.getElementById('ok') ? document.getElementById('ok').textContent : ''", "landed")

            // Настоящий HTTP 302 редирект обновил TopAppBar: http:// и нестандартный порт сохранены, путь и query убраны
            val expectedOrigin = "http://localhost:${targetServer.localPort}"
            rule.waitUntil(10_000) {
                runCatching { rule.onNodeWithTag("page-identity").assertTextEquals(expectedOrigin); true }.getOrDefault(false)
            }
            rule.onNodeWithText("mac · Landing").assertExists()

            // HTTPS с логином/паролем и нестандартным портом: убирает https://, логин/пароль и путь, сохраняет :8443
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                webView.webViewClient.onPageFinished(webView, "https://bob:secret@secure.example:8443/private/doc?x=1")
            }
            rule.waitUntil(10_000) {
                runCatching { rule.onNodeWithTag("page-identity").assertTextEquals("secure.example:8443"); true }.getOrDefault(false)
            }
            // HTTPS со стандартным портом 443: порт и https:// опущены
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                webView.webViewClient.onPageFinished(webView, "https://carol:pw@clean.example:443/index")
            }
            rule.waitUntil(10_000) {
                runCatching { rule.onNodeWithTag("page-identity").assertTextEquals("clean.example"); true }.getOrDefault(false)
            }
        } finally {
            runCatching { redirectServer.close() }
            runCatching { targetServer.close() }
        }
    }

    @Test fun liveRenamePendingSnapshotFailedRetryAndConfirmedGoneAreDistinct() {
        val p = PresentationPage("DEV-CAT", "T1", "report.html", PageSource.File("/p/report.html", "/p"))
        val link = DeterministicPageLink(
            onFetch = { PageServeClient.Response("text/html", "<!doctype html><html><body><p>ok</p></body></html>".toByteArray()) },
            onRetryRequest = { it.emitLive(p) },
        )
        var catalog by mutableStateOf<PageCatalogWatch>(PageCatalogWatch.Pending)
        var backs = 0

        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val backLabel = ctx.getString(R.string.back)

        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                PageScreen("Alpha Report", "mac", link, onBack = { backs++ }, catalog = catalog)
            }
        }
        link.emitLive(p)
        rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("page-web")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("page-title").assertTextEquals("Alpha Report")

        // Живое переименование обновляет заголовок без пересоздания экрана
        catalog = PageCatalogWatch.Present("Beta Report")
        rule.waitUntil(10_000) {
            runCatching { rule.onNodeWithTag("page-title").assertTextEquals("Beta Report"); true }.getOrDefault(false)
        }

        // Pending-снапшот не сбрасывает новое имя и не закрывает страницу
        catalog = PageCatalogWatch.Pending
        rule.waitForIdle()
        rule.onNodeWithTag("page-title").assertTextEquals("Beta Report")
        rule.onNodeWithTag("page-web").assertExists()

        // Временная ошибка (Failed) показывает кнопку Retry и восстанавливается по нажатию
        link.emitFailed("temporary host error")
        rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("page-retry")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("temporary host error").assertExists()
        rule.onNodeWithTag("page-retry").performClick()
        assertEquals(1, link.retries.get())
        rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("page-web")).fetchSemanticsNodes().isNotEmpty() }

        // Подтверждённое удаление (Gone) использует актуальное имя, убирает WebView и не предлагает Retry
        catalog = PageCatalogWatch.Gone
        rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("page-message")).fetchSemanticsNodes().isNotEmpty() }
        assertTrue(link.markedGone.get())
        rule.onNodeWithTag("page-web").assertDoesNotExist()
        rule.onNodeWithTag("page-retry").assertDoesNotExist()
        rule.onNodeWithText(ctx.getString(R.string.page_gone, "Beta Report", "mac")).assertExists()
        rule.onNodeWithText(backLabel).performClick()
        assertEquals(1, backs)
    }

    private fun startHttpServer(respond: () -> String): ServerSocket {
        // Dual-stack wildcard bind so localhost resolves cleanly over both IPv4 (127.0.0.1) and IPv6 (::1)
        val server = ServerSocket(0, 8)
        thread(name = "device-test-http-${server.localPort}", isDaemon = true) {
            while (!server.isClosed) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                thread(name = "device-test-http-conn", isDaemon = true) {
                    sock.use { s ->
                        val reader = BufferedReader(InputStreamReader(s.getInputStream()))
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        s.getOutputStream().write(respond().toByteArray(Charsets.UTF_8))
                        s.getOutputStream().flush()
                    }
                }
            }
        }
        return server
    }
}
