package dev.agdroid.ui

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.agdroid.R
import dev.agdroid.core.CatalogPane
import dev.agdroid.core.CatalogPanel
import dev.agdroid.core.CatalogSession
import dev.agdroid.core.CatalogSnapshot
import dev.agdroid.core.CatalogStatus
import dev.agdroid.core.MacFeed
import dev.agdroid.core.PageOrigin
import dev.agdroid.core.PageSource
import dev.agdroid.core.PresentationPage
import dev.agdroid.core.SessionRow
import dev.agdroid.core.UiText
import dev.agdroid.ssh.CatalogStream
import dev.agdroid.ssh.PageLink
import dev.agdroid.ssh.PageServeClient
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream

/**
 * Три вида ошибок дока панели (iOS `SidebarPanelDock.swift:115-140`, `PageLayer.swift:185`),
 * неактивность содержимого во время переподключения и потолок высоты в альбомной ориентации.
 */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "ru")
class PanelDockTest {
    @get:Rule val rule = createComposeRule()
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val pane = listOf(CatalogPane("P", "agterm-1"))
    private val session = CatalogSession("S0", "Релизы", status = CatalogStatus("completed"), panes = pane)

    @Before fun enablePanels() {
        SessionsShown.setSidebarPanels(ctx, true)
    }

    private class StubPageLink(
        initial: Phase,
        session: String = "WIN-1",
        private val onFetch: (String) -> PageServeClient.Response = { PageServeClient.Response("text/html", "<p>ok</p>".toByteArray()) },
        private val onBridge: (String) -> String = { """{"ok":true}""" },
    ) : PageLink({ error("stub") }, session) {
        val flow = MutableStateFlow(initial)
        override val state: StateFlow<Phase> get() = flow
        var started = 0
        var closed = 0
        override fun start() { started++ }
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
        override fun close() { closed++ }
    }

    private fun findWebView(v: View): WebView? = v as? WebView
        ?: (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { findWebView(g.getChildAt(it)) } }

    private fun mainFrameRequest(pageId: String, path: String = "/p/panel.html"): WebResourceRequest = object : WebResourceRequest {
        override fun getUrl(): Uri = Uri.parse(PageOrigin.url(pageId, path))
        override fun isForMainFrame() = true
        override fun isRedirect() = false
        override fun hasGesture() = false
        override fun getMethod() = "GET"
        override fun getRequestHeaders(): MutableMap<String, String> = mutableMapOf()
    }

    // 1. Ошибка содержимого внутри страницы: «Обновить» шлёт маку `reload` с `(window, page)` ровно 1 раз, а не локальный attach
    @Test fun failedPageContentReloadSendsMacPanelReloadOnceNotLocalAttach() {
        val page = PresentationPage("P-1", "T-1", "panel.html", PageSource.File("/p/panel.html", "/p"), javascript = true)
        val snap = CatalogSnapshot("e", 1, panel = CatalogPanel("P-1", "Деплои", 220))
        val windows = listOf(MacFeed.Window("WIN-1", "Работа") to snap)
        val links = mutableListOf<StubPageLink>()
        val commands = mutableListOf<Triple<String, String, String>>()
        var acting by mutableStateOf(true)
        var root: View? = null

        rule.setContent {
            root = LocalView.current
            MaterialTheme(colorScheme = darkColorScheme()) {
                SessionsScreen(
                    "mac",
                    CatalogStream.State(CatalogStream.Status.Live, listOf(SessionRow.Header("QA"), SessionRow.Item(session, "QA", "WIN-1", 0)),
                        fresh = true, windows = windows),
                    onOpen = {}, onRetry = {}, onForget = {},
                    panelLink = { StubPageLink(PageLink.Phase.Live(page), it.window).also { l -> links += l } },
                    onPanelCommand = if (acting) ({ verb, tab -> commands += Triple(verb, tab.window, tab.panel.page) }) else null,
                    initialPanelFolded = false,
                )
            }
        }
        rule.waitForIdle()
        assertEquals(1, links.size)
        val w = findWebView(root!!.rootView)!!
        rule.runOnIdle {
            val req = mainFrameRequest("P-1")
            val client = Shadows.shadowOf(w).webViewClient
            // Chromium WebView 145: onReceivedHttpError может прийти раньше onPageStarted/onPageFinished при 404 — ошибка не должна затираться
            client.onReceivedHttpError(
                w, req,
                WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0))),
            )
            client.onPageStarted(w, req.url.toString(), null)
            client.onPageFinished(w, req.url.toString())
        }
        rule.onNodeWithTag("page-error").assertIsDisplayed()
        rule.onNodeWithTag("page-error-reload").assertIsEnabled().performClick()
        assertEquals(listOf(Triple("reload", "WIN-1", "P-1")), commands)
        assertEquals("не должен переподключать локальный PageLink", 1, links.size)
        // пока команды маку недоступны (acting = false), кнопка «Обновить» неактивна
        acting = false
        rule.onNodeWithTag("page-error-reload").assertIsNotEnabled()
    }

    // 2. Ошибка локального захвата (`PageLink.Phase.Failed`): «Повторить» пробует захват локально, 0 команд маку
    @Test fun failedAttachRetriesLocallyWithoutMacPanelReload() {
        val page = PresentationPage("P-1", "T-2", "panel.html", PageSource.File("/p/panel.html", "/p"))
        val snap = CatalogSnapshot("e", 1, panel = CatalogPanel("P-1", "Деплои", 220))
        val windows = listOf(MacFeed.Window("WIN-1", "Работа") to snap)
        val links = mutableListOf<StubPageLink>()
        val commands = mutableListOf<Triple<String, String, String>>()

        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                SessionsScreen(
                    "mac",
                    CatalogStream.State(CatalogStream.Status.Live, listOf(SessionRow.Header("QA"), SessionRow.Item(session, "QA", "WIN-1", 0)),
                        fresh = true, windows = windows),
                    onOpen = {}, onRetry = {}, onForget = {},
                    panelLink = {
                        val phase = if (links.isEmpty()) PageLink.Phase.Failed(UiText.raw("attach refused")) else PageLink.Phase.Live(page)
                        StubPageLink(phase, it.window).also { l -> links += l }
                    },
                    onPanelCommand = { verb, tab -> commands += Triple(verb, tab.window, tab.panel.page) },
                    initialPanelFolded = false,
                )
            }
        }
        rule.onNodeWithTag("panel-attach-error").assertIsDisplayed()
        rule.onNodeWithText("attach refused").assertExists()
        rule.onNodeWithTag("page-error").assertDoesNotExist()
        rule.onNodeWithTag("panel-catalog-error").assertDoesNotExist()
        assertEquals(1, links.size)
        assertEquals(emptyList<Triple<String, String, String>>(), commands)

        rule.onNodeWithTag("panel-retry").performClick()
        rule.waitForIdle()
        assertEquals(2, links.size)
        assertEquals(1, links[0].closed)
        assertEquals(emptyList<Triple<String, String, String>>(), commands)
        rule.onNodeWithTag("panel-attach-error").assertDoesNotExist()
        rule.onNodeWithTag("page-web").assertExists()
    }

    // 3. Ошибка панели из каталога: понятное пояснение (RU и EN) без локального повтора и без reload маку
    @Test fun catalogPanelErrorShowsExplanationWithoutRetryOrReload() {
        var panelError by mutableStateOf("file is unreadable")
        val links = mutableListOf<StubPageLink>()
        val commands = mutableListOf<Triple<String, String, String>>()

        rule.setContent {
            val snap = CatalogSnapshot("e", 1, panel = CatalogPanel("P-1", "Деплои", 220, error = panelError))
            MaterialTheme(colorScheme = darkColorScheme()) {
                SessionsScreen(
                    "mac",
                    CatalogStream.State(CatalogStream.Status.Live, listOf(SessionRow.Header("QA"), SessionRow.Item(session, "QA", "WIN-1", 0)),
                        fresh = true, windows = listOf(MacFeed.Window("WIN-1", "Работа") to snap)),
                    onOpen = {}, onRetry = {}, onForget = {},
                    panelLink = { StubPageLink(PageLink.Phase.Opening, it.window).also { l -> links += l } },
                    onPanelCommand = { verb, tab -> commands += Triple(verb, tab.window, tab.panel.page) },
                    initialPanelFolded = false,
                )
            }
        }
        rule.onNodeWithTag("panel-catalog-error").assertIsDisplayed()
        rule.onNodeWithText(ctx.getString(R.string.panel_unavailable)).assertExists()
        rule.onNodeWithText("file is unreadable").assertExists()
        rule.onNodeWithTag("panel-retry").assertDoesNotExist()
        rule.onNodeWithTag("page-error-reload").assertDoesNotExist()
        rule.onNodeWithTag("page-web").assertDoesNotExist()
        assertEquals(0, links.size)
        // в меню заголовка reload недоступен для сломанной панели каталога, close остаётся
        rule.onNodeWithTag("panel-menu").performClick()
        rule.onNodeWithTag("panel-reload").assertIsNotEnabled()
        assertEquals(emptyList<Triple<String, String, String>>(), commands)
        // даже пустая строка ошибки в каталоге показывает общее пояснение
        panelError = "   "
        rule.onNodeWithText(ctx.getString(R.string.panel_unavailable)).assertExists()
        assertEquals(0, links.size)
    }

    @Test @Config(qualifiers = "en")
    fun catalogPanelErrorExplainsInEnglish() {
        val enCtx = ApplicationProvider.getApplicationContext<Context>()
        val snap = CatalogSnapshot("e", 1, panel = CatalogPanel("P-1", "Deploys", 220, error = "cannot read file"))
        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                SessionsScreen(
                    "mac",
                    CatalogStream.State(CatalogStream.Status.Live, listOf(SessionRow.Header("QA"), SessionRow.Item(session, "QA", "WIN-1", 0)),
                        fresh = true, windows = listOf(MacFeed.Window("WIN-1", "Work") to snap)),
                    onOpen = {}, onRetry = {}, onForget = {},
                    panelLink = { StubPageLink(PageLink.Phase.Opening, it.window) },
                    onPanelCommand = { _, _ -> },
                    initialPanelFolded = false,
                )
            }
        }
        rule.onNodeWithText(enCtx.getString(R.string.panel_unavailable)).assertExists()
        rule.onNodeWithText("cannot read file").assertExists()
        rule.onNodeWithTag("panel-retry").assertDoesNotExist()
    }

    // 4. На переподключении WebView и док инертны, а после возврата связи восстанавливаются без потери вкладки
    @Test fun reconnectingMakesWebViewInertAndRecoversWithoutLosingDockState() {
        val page1 = PresentationPage("P-2", "T-1", "panel.html", PageSource.File("/p/panel.html", "/p"), javascript = true)
        val page2 = page1.copy(token = "T-2")
        val windows = listOf(
            MacFeed.Window("WIN-1", "Работа") to CatalogSnapshot("e", 1, panel = CatalogPanel("P-1", "Логи", 220)),
            MacFeed.Window("WIN-2", "Дом") to CatalogSnapshot("e", 1, panel = CatalogPanel("P-2", "Деплои", 220)),
        )
        val links = mutableListOf<StubPageLink>()
        val persistedTabs = mutableListOf<String?>()
        var streamState by mutableStateOf(
            CatalogStream.State(CatalogStream.Status.Live, listOf(SessionRow.Header("QA"), SessionRow.Item(session, "QA", "WIN-1", 0)),
                fresh = true, windows = windows),
        )
        var root: View? = null

        rule.setContent {
            root = LocalView.current
            MaterialTheme(colorScheme = darkColorScheme()) {
                SessionsScreen(
                    "mac", streamState,
                    onOpen = {}, onRetry = {}, onForget = {},
                    panelLink = { StubPageLink(PageLink.Phase.Live(page1), it.window).also { l -> links += l } },
                    onPanelCommand = { _, _ -> },
                    initialPanelFolded = false,
                    initialPanelTab = "WIN-2",
                    onPanelTab = { persistedTabs += it },
                )
            }
        }
        rule.waitForIdle()
        val firstLink = links.single()
        val w1 = findWebView(root!!.rootView)!!
        assertTrue(w1.isEnabled && w1.isFocusable)
        rule.onNodeWithTag("page-inert").assertDoesNotExist()

        // обрыв PageLink: страница остаётся, но WebView инертен к касаниям/фокусу и поверх крутится спиннер
        firstLink.flow.value = PageLink.Phase.Reconnecting(page1, UiText.of(R.string.link_dropped))
        rule.waitForIdle()
        rule.onNodeWithTag("page-inert").assertExists()
        rule.onNodeWithTag("panel-reconnecting").assertExists()
        assertFalse(w1.isEnabled)
        assertFalse(w1.isFocusable)
        assertFalse(w1.isFocusableInTouchMode)
        rule.runOnIdle {
            val t = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 10f, 10f, 0)
            assertTrue("инертный WebView должен гасить касание", w1.dispatchTouchEvent(down))
            down.recycle()
            assertFalse("инертный WebView не должен брать фокус", w1.requestFocus())
        }

        // возврат PageLink в Live с новым токеном восстанавливает активность
        firstLink.flow.value = PageLink.Phase.Live(page2)
        rule.waitForIdle()
        rule.onNodeWithTag("page-inert").assertDoesNotExist()
        rule.onNodeWithTag("panel-reconnecting").assertDoesNotExist()
        val w2 = findWebView(root.rootView)!!
        assertTrue(w2.isEnabled && w2.isFocusable)

        // переподключение каталога: док не пропадает и не теряет выбранную вкладку WIN-2, но меню выключено и старый link закрыт
        streamState = streamState.copy(status = CatalogStream.Status.Retrying(UiText.raw("timeout")), fresh = false)
        rule.waitForIdle()
        rule.onNodeWithTag("panel-dock").assertExists()
        rule.onNodeWithTag("panel-reconnecting").assertExists()
        rule.onNodeWithTag("panel-menu").assertIsNotEnabled()
        assertEquals(1, firstLink.closed)

        // при возврате каталоги окон приходят по одному: пока WIN-2 ещё в pendingWindows, вкладка WIN-2 не сбрасывается и WIN-1 не захватывается
        streamState = streamState.copy(
            status = CatalogStream.Status.Live,
            fresh = true,
            windows = listOf(windows[0]),
            loading = true,
            pendingWindows = setOf("WIN-2"),
        )
        rule.waitForIdle()
        assertEquals("WIN-1 не должен захватываться, пока выбранное WIN-2 грузится", 1, links.size)

        // временный отказ каталога окна WIN-2 (в state.refused) не стирает выбранную вкладку WIN-2: после возврата она снова активна
        streamState = streamState.copy(
            status = CatalogStream.Status.Live,
            fresh = true,
            windows = listOf(windows[0]),
            refused = listOf(windows[1].first to UiText.raw("window busy")),
            loading = false,
            pendingWindows = emptySet(),
        )
        rule.waitForIdle()
        assertTrue("отказ каталога WIN-2 не должен сбрасывать выбранную вкладку", persistedTabs.isEmpty())

        // WIN-2 пришло: док по-прежнему открыт на вкладке WIN-2 и подключает её заново
        streamState = streamState.copy(
            status = CatalogStream.Status.Live,
            fresh = true,
            windows = windows,
            refused = emptyList(),
            loading = false,
            pendingWindows = emptySet(),
        )
        rule.waitForIdle()
        assertEquals("WIN-2", links.last().session)
        rule.onNodeWithTag("panel-menu").assertIsEnabled()
        assertTrue(persistedTabs.isEmpty())
    }

    // 5. В альбомной ориентации высота развёрнутой панели ограничена так, чтобы и список сверху, и тело панели (ошибки/Retry) были доступны
    @Test @Config(qualifiers = "ru-w640dp-h360dp-land")
    fun landscapeViewportCapsExpandedPanelDockSoSessionsListRemainsUsable() {
        val rows = listOf(SessionRow.Header("Релизы")) + (0 until 12).map { i ->
            SessionRow.Item(CatalogSession("S$i", "Сессия $i", status = CatalogStatus("active"), panes = pane), "Релизы", "WIN-1", 0)
        }
        val windows = listOf(
            MacFeed.Window("WIN-1", "Работа") to CatalogSnapshot("e", 1, panel = CatalogPanel("P-1", "Деплои", 400)),
            MacFeed.Window("WIN-2", "Дом") to CatalogSnapshot("e", 1, panel = CatalogPanel("P-2", "Логи", 400)),
        )
        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                SessionsScreen(
                    "mac",
                    CatalogStream.State(CatalogStream.Status.Live, rows, fresh = true, windows = windows),
                    onOpen = {}, onRetry = {}, onForget = {},
                    onNewSession = {},
                    panelLink = { StubPageLink(PageLink.Phase.Failed(UiText.raw("attach refused")), it.window) },
                    onPanelCommand = { _, _ -> },
                    initialPanelFolded = false,
                )
            }
        }
        rule.waitForIdle()
        val listHeight = rule.onNodeWithTag("sessions").getUnclippedBoundsInRoot().height
        val panelPageHeight = rule.onNodeWithTag("panel-page").getUnclippedBoundsInRoot().height
        assertTrue("список сессий в альбоме не должен сжиматься ниже минимума (сейчас $listHeight)", listHeight >= dev.agdroid.core.Panels.LIST_FLOOR_DP.dp)
        assertTrue("тело панели должно оставаться видимым для ошибок/Retry (сейчас $panelPageHeight)", panelPageHeight >= dev.agdroid.core.Panels.MIN_PAGE_HEIGHT_DP.dp)
        assertTrue("страница панели должна быть урезана ниже запрошенных 400dp (сейчас $panelPageHeight)", panelPageHeight < 150.dp)
        rule.onNodeWithTag("panel-retry").assertIsDisplayed()
        rule.onNodeWithTag("sessions").performScrollToNode(hasTestTag("session:S11"))
        rule.onNodeWithTag("session:S11").assertIsDisplayed()
    }
}
