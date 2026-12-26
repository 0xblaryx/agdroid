package dev.agdroid.ui

import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.agdroid.core.ActionReply
import dev.agdroid.core.CatalogEndpoint
import dev.agdroid.core.CatalogPane
import dev.agdroid.core.CatalogSession
import dev.agdroid.core.CatalogSnapshot
import dev.agdroid.core.MacFeed
import dev.agdroid.core.PageSource
import dev.agdroid.core.PresentationPage
import dev.agdroid.ssh.CatalogStream
import dev.agdroid.ssh.FakeMac
import dev.agdroid.ssh.HostCheck
import dev.agdroid.ssh.HostConnection
import dev.agdroid.ssh.PageServeClient
import dev.agdroid.ssh.PresentStream
import dev.agdroid.ssh.ecKeyPair
import dev.agdroid.ssh.ecOpenSsh
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Боковой свайп по покрывающей странице, переключатель половин и подпись стороны в AskDialog,
 * повторная проверка доступности команд/ввода и исключение скрытых страниц из перекрытия.
 */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "ru-w400dp-h800dp-mdpi")
class PageSwipeAndSplitFallbackTest {
    @get:Rule val rule = createComposeRule()

    private val mac = FakeMac()
    private val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
    private val paneA = "11111111-1111-1111-1111-111111111111"
    private val paneB = "22222222-2222-2222-2222-222222222222"
    private val page1 = "6AC1F12D-6865-4A48-9E7D-51A055FFBBC1"
    private val page2 = "7BD2E23E-7976-4B59-AF8E-62B16600CCD2"
    private var stream: PresentStream? = null
    private var rev = 10

    @After fun tearDown() {
        stream?.close()
        mac.close()
    }

    private fun openStream(pane: String = paneA): PresentStream {
        val s = PresentStream(
            { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
            "S",
            pane,
            backoffMs = { 50 },
        ).also { stream = it }
        s.start()
        runBlocking { withTimeout(5000) { s.link.first { it == PresentStream.Link.LIVE } } }
        s.setLeading(true)
        mac.awaitPresent { it.contains("lead.report") && it.contains(pane) }
        return s
    }

    private fun drainPresentUntil(timeoutMs: Long = 5000, predicate: (String) -> Boolean): List<String> {
        val seen = mutableListOf<String>()
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val line = mac.presentReceived.poll(50, java.util.concurrent.TimeUnit.MILLISECONDS) ?: continue
            seen += line
            if (predicate(line)) return seen
        }
        throw AssertionError("Timed out waiting for present frame; saw: $seen")
    }

    private fun send(kind: String, body: String) {
        mac.presentOut!!("""{"gen":7,"kind":"$kind","rev":${rev++},$body}""")
    }

    private fun findWebView(v: View): WebView? = v as? WebView
        ?: (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { findWebView(g.getChildAt(it)) } }

    private fun drag(view: View, x0: Float, y0: Float, x1: Float, y1: Float, ms: Long = 200, cancelAtEnd: Boolean = false, pinchMid: Boolean = false) {
        val t0 = SystemClock.uptimeMillis()
        view.dispatchTouchEvent(MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, x0, y0, 0))
        for (i in 1..10) {
            val t = t0 + ms * i / 10
            val x = x0 + (x1 - x0) * i / 10
            val y = y0 + (y1 - y0) * i / 10
            if (pinchMid && i == 5) {
                val props = arrayOf(MotionEvent.PointerProperties().apply { id = 0 }, MotionEvent.PointerProperties().apply { id = 1 })
                val coords = arrayOf(
                    MotionEvent.PointerCoords().apply { this.x = x; this.y = y },
                    MotionEvent.PointerCoords().apply { this.x = x + 30f; this.y = y + 30f },
                )
                view.dispatchTouchEvent(MotionEvent.obtain(t0, t, MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2, props, coords, 0, 0, 1f, 1f, 0, 0, 0, 0))
            } else {
                view.dispatchTouchEvent(MotionEvent.obtain(t0, t, MotionEvent.ACTION_MOVE, x, y, 0))
            }
        }
        view.dispatchTouchEvent(MotionEvent.obtain(t0, t0 + ms, if (cancelAtEnd) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP, x1, y1, 0))
        shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(300))
    }

    private fun fakeProbe(mask: () -> Int = { 0 }) = object : HorizontalScrollProbe {
        override fun probe(x: Float, y: Float, onResult: (Int) -> Unit): Boolean {
            onResult(mask())
            return true
        }
    }

    @Test fun pageWebSwipePrefersSiblingOverHistoryAndFallsBackToHistory() {
        var root: View? = null
        val switches = mutableListOf<Int>()
        var canPrev by mutableStateOf(true)
        var canNext by mutableStateOf(false)
        val page = PresentationPage("P", "T", "doc.html", PageSource.Url("https://example.com/"), javascript = true)
        rule.setContent {
            root = LocalView.current
            MaterialTheme(colorScheme = darkColorScheme()) {
                PageWeb(
                    page,
                    { error("no fetch") },
                    takesBack = true,
                    interactive = true,
                    swipeEnabled = true,
                    canSwitchPrev = canPrev,
                    canSwitchNext = canNext,
                    onSwitchPane = { switches += it },
                    scrollProbe = fakeProbe(),
                )
            }
        }
        rule.waitForIdle()
        val w = findWebView(root!!.rootView)!!
        val shadow = shadowOf(w)
        rule.runOnIdle { shadow.setCanGoBack(true) }

        // Есть левый сосед -> свайп вправо предпочитает переключение панели (-1), а не goBack
        rule.runOnIdle { drag(w, 80f, 300f, 320f, 305f) }
        assertEquals(listOf(-1), switches)
        assertEquals(0, shadow.goBackInvocations)

        // Теперь есть правый сосед и нет левого -> вправо goBack, влево switch(+1)
        canPrev = false
        canNext = true
        rule.waitForIdle()
        rule.runOnIdle { drag(w, 80f, 300f, 320f, 300f) }
        assertEquals(1, shadow.goBackInvocations)
        rule.runOnIdle { drag(w, 320f, 300f, 80f, 300f) }
        assertEquals(listOf(-1, 1), switches)

        // Проверка fallback в историю вперёд (HISTORY_FORWARD), когда правого соседа нет
        val actions = mutableListOf<dev.agdroid.core.PageSwipe.Action>()
        val handler = PageSwipeTouchHandler(
            isInteractive = { true },
            capabilities = { dev.agdroid.core.PageSwipe.Capabilities(canSwitchPrev = true, canSwitchNext = false, canGoBack = true, canGoForward = true) },
            scrollProbe = fakeProbe(),
            onCancelUnderlying = {},
            onAction = { actions += it },
        )
        val probeView = View(w.context).apply {
            measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY))
            layout(0, 0, 400, 800)
            setOnTouchListener { v, e -> handler.onTouch(v, e) }
        }
        drag(probeView, 320f, 300f, 80f, 300f)
        assertEquals(listOf(dev.agdroid.core.PageSwipe.Action.HISTORY_FORWARD), actions)
    }

    @Test fun pageWebSwipeRespectsEdgeExclusionNestedScrollVerticalPinchCancelAndJsOff() {
        var root: View? = null
        val switches = mutableListOf<Int>()
        var scrollMask = HorizontalScrollProbe.SCROLL_LEFT or HorizontalScrollProbe.SCROLL_RIGHT
        val docPage = PresentationPage("P-doc", "T", "doc.html", PageSource.Document("/doc.html"), javascript = false)
        rule.setContent {
            root = LocalView.current
            MaterialTheme(colorScheme = darkColorScheme()) {
                PageWeb(
                    docPage,
                    { PageServeClient.Response("text/html", "<html><body>hi</body></html>".toByteArray()) },
                    takesBack = true,
                    interactive = true,
                    swipeEnabled = true,
                    canSwitchPrev = true,
                    canSwitchNext = true,
                    onSwitchPane = { switches += it },
                    scrollProbe = fakeProbe(mask = { scrollMask }),
                )
            }
        }
        rule.waitForIdle()
        val w = findWebView(root!!.rootView)!!
        // Политика JS-off не нарушена
        assertFalse("Document page must keep JavaScript disabled", w.settings.javaScriptEnabled)

        // Вложенный scroller может листать в обе стороны -> оба свайпа уступают
        rule.runOnIdle { drag(w, 100f, 300f, 340f, 300f) }
        rule.runOnIdle { drag(w, 300f, 300f, 60f, 300f) }
        assertEquals(emptyList<Int>(), switches)

        // На левой границе scroller (scrollLeft == 0 -> SCROLL_RIGHT only): влево уступает, вправо срабатывает
        scrollMask = HorizontalScrollProbe.SCROLL_RIGHT
        rule.runOnIdle { drag(w, 300f, 300f, 60f, 300f) }
        assertEquals(emptyList<Int>(), switches)
        rule.runOnIdle { drag(w, 100f, 300f, 340f, 300f) }
        assertEquals(listOf(-1), switches)

        // Краевые зоны системного Back (< 20dp и > width - 20dp) игнорируются
        scrollMask = 0
        rule.runOnIdle { drag(w, 5f, 300f, 300f, 300f) }
        rule.runOnIdle { drag(w, 395f, 300f, 100f, 300f) }
        // Вертикальный свайп, щипок (ACTION_POINTER_DOWN) и отмена (ACTION_CANCEL) игнорируются
        rule.runOnIdle { drag(w, 200f, 100f, 220f, 450f) }
        rule.runOnIdle { drag(w, 100f, 300f, 340f, 300f, pinchMid = true) }
        rule.runOnIdle { drag(w, 100f, 300f, 340f, 300f, cancelAtEnd = true) }
        assertEquals(listOf(-1), switches)
        assertEquals(0f, w.translationX)
    }

    @Test fun topLayerOnlyHandlesErrorAndLoadingSwipesAndBlocksClickThrough() {
        val switches = mutableListOf<Int>()
        var underlyingClicks = 0
        val failingPage = PresentationPage("P-err", "T", "broken.html", PageSource.Document("/missing.html"), javascript = false)
        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxSize().clickable { underlyingClicks++ }.testTag("underneath"))
                    PageWeb(
                        failingPage,
                        { throw IllegalStateException("fetch boom") },
                        takesBack = true,
                        interactive = true,
                        swipeEnabled = true,
                        canSwitchPrev = true,
                        canSwitchNext = true,
                        onSwitchPane = { switches += it },
                    )
                }
            }
        }
        rule.waitUntil(5000) { rule.onAllNodes(hasTestTag("page-error")).fetchSemanticsNodes().isNotEmpty() }
        // Нажатие мимо кнопки на экране ошибки не проваливается в нижний слой
        rule.onNodeWithTag("page-error").performTouchInput {
            down(Offset(200f, 50f))
            up()
        }
        assertEquals(0, underlyingClicks)

        // Свайп по экрану ошибки переключает половины
        rule.onNodeWithTag("page-error").performTouchInput { swipeRight(startX = 80f, endX = 340f) }
        rule.onNodeWithTag("page-error").performTouchInput { swipeLeft(startX = 340f, endX = 80f) }
        assertEquals(listOf(-1, 1), switches)
        assertEquals(0, underlyingClicks)
    }

    @Test fun stackedPagesKeepOnlyTopInteractiveAndLoadingSurfaceHandlesSwipe() {
        val s = openStream()
        val switches = mutableListOf<Int>()
        var underlyingClicks = 0
        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxSize().clickable { underlyingClicks++ }.testTag("underneath"))
                    PaneOverlay(s.pages, interactive = true, canSwitchPrev = true, canSwitchNext = true, onSwitchPane = { switches += it })
                }
            }
        }
        send("page.request", """"page":{"page":"$page1","offer":1,"token":"T1","identity":"first.example","javascript":false,"navigation":true,"source":{"url":{"_0":"https://first.example/"}}}""")
        send("page.request", """"page":{"page":"$page2","offer":2,"token":"T2","identity":"second.example","javascript":false,"navigation":true,"pane":"$paneA","source":{"url":{"_0":"https://second.example/"}}}""")
        rule.waitUntil(5000) { rule.onAllNodes(hasTestTag("page-loading")).fetchSemanticsNodes().size == 1 }
        // Только верхняя страница видна в дереве семантики и обрабатывает жесты загрузки
        rule.onNodeWithText("second.example").assertExists()
        rule.onNodeWithText("first.example").assertDoesNotExist()
        rule.onNodeWithTag("page-loading").performTouchInput { swipeLeft(startX = 340f, endX = 80f) }
        assertEquals(listOf(1), switches)
        assertEquals(0, underlyingClicks)
    }

    @Test fun askDialogShowsSideLabelAndHiddenSplitSwitchAndHandlesUnansweredVsSentAsk() {
        val s = openStream(paneA)
        val end = CatalogEndpoint("/zmx", "/tmp")
        val split = CatalogSession(
            id = "S",
            name = "split",
            axis = "vertical",
            panes = listOf(CatalogPane(paneA, "a", end), CatalogPane(paneB, "b", end)),
        )
        val switchedTo = mutableListOf<String>()
        var hideHeader by mutableStateOf(true)
        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                val side = askSideLabel(split, paneA)
                AskDialog(
                    stream = s,
                    side = side,
                    splitSwitch = { prepare ->
                        PaneSwitcher(split, paneA) { target ->
                            prepare()
                            switchedTo += target
                        }
                    },
                )
            }
        }

        // 1. Неотвеченный вопрос: есть подпись стороны и скрытый переключатель прямо в модальном окне
        send("ask.request", """"ask":{"id":"A1","owner":7,"offer":1,"title":"Запустить тест?","buttons":[{"id":"yes","label":"Да"}],"defaultID":"yes","pane":"$paneA"}""")
        rule.waitUntil(5000) { rule.onAllNodes(hasTestTag("ask")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("ask-side").assertExists()
        rule.onNodeWithText("Левая панель").assertExists()
        rule.onNodeWithTag("ask-split-switch").assertExists()

        // Переключение половины на неотвеченном вопросе сначала отзывает лид, затем шлёт ask.rejected
        rule.onNodeWithTag("pane-switch:1").performClick()
        assertEquals(listOf(paneB), switchedTo)
        val unansweredFrames = drainPresentUntil { it.contains("ask.rejected") && it.contains("\"id\":\"A1\"") }
        val leadIdx = unansweredFrames.indexOfFirst { it.contains("lead.report") && it.contains("\"leaders\":[]") }
        val rejIdx = unansweredFrames.indexOfFirst { it.contains("ask.rejected") && it.contains("\"id\":\"A1\"") }
        assertTrue("lead.report([]) must precede ask.rejected: $unansweredFrames", leadIdx in 0 until rejIdx)

        // 2. Уже отвеченный вопрос: при переключении половины ask.resolve уходит, а ask.rejected НЕ отправляется
        s.setLeading(true)
        mac.awaitPresent { it.contains("lead.report") && it.contains(paneA) }
        send("ask.request", """"ask":{"id":"A2","owner":7,"offer":2,"title":"Деплоить?","buttons":[{"id":"go","label":"Да"}],"defaultID":"go","pane":"$paneA"}""")
        rule.waitUntil(5000) { rule.onAllNodes(hasTestTag("ask:go")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("ask:go").performClick()
        rule.waitUntil(5000) { rule.onAllNodes(hasTestTag("ask-sent")).fetchSemanticsNodes().isNotEmpty() }
        // Переключаем половину до прихода ask.dismiss
        rule.onNodeWithTag("pane-switch:1").performClick()
        assertEquals(listOf(paneB, paneB), switchedTo)
        val sentFrames = drainPresentUntil { it.contains("lead.report") && it.contains("\"leaders\":[]") }
        val resolveIdx = sentFrames.indexOfFirst { it.contains("ask.resolve") && it.contains("\"id\":\"A2\"") }
        val sentLeadIdx = sentFrames.indexOfFirst { it.contains("lead.report") && it.contains("\"leaders\":[]") }
        assertTrue("ask.resolve must precede lead.report([]): $sentFrames", resolveIdx in 0 until sentLeadIdx)
        val trailing = mutableListOf<String>()
        mac.presentReceived.drainTo(trailing)
        assertTrue(
            "Already-sent ask A2 must never be rejected on split switch: ${sentFrames + trailing}",
            (sentFrames + trailing).none { it.contains("ask.rejected") && it.contains("\"id\":\"A2\"") },
        )

        // 3. Когда шапка видима (hideHeader = false), подпись стороны и переключатель всё равно доступны в AskDialog,
        // потому что модальный Dialog на Android перекрывает шапку окна
        hideHeader = false
        s.setLeading(true)
        mac.awaitPresent { it.contains("lead.report") && it.contains(paneA) }
        send("ask.request", """"ask":{"id":"A3","owner":7,"offer":3,"title":"Продолжить?","buttons":[{"id":"ok","label":"OK"}],"pane":"$paneA"}""")
        rule.waitUntil(5000) { rule.onAllNodes(hasTestTag("ask:ok")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Левая панель").assertExists()
        rule.onNodeWithTag("ask-split-switch").assertExists()
        rule.onNodeWithTag("pane-switch:1").performClick()
        assertEquals(listOf(paneB, paneB, paneB), switchedTo)
    }

    @Test fun blockedComposeSendPreservesDraft() {
        val compose = ComposeState()
        val sent = mutableListOf<Pair<String, Boolean>>()
        var liveEligible = true
        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                TerminalChrome(
                    title = "term",
                    phase = dev.agdroid.ssh.PaneController.Phase.Live,
                    ctrl = false,
                    onTakeBack = {},
                    onKey = {},
                    onCtrl = {},
                    compose = compose,
                    composeEnabled = true,
                    submitCompose = { t, s ->
                        if (!liveEligible) false
                        else { sent += t to s; true }
                    },
                ) { Box(it) }
            }
        }
        rule.onNodeWithContentDescription("Текст").performClick()
        rule.onNodeWithTag("compose-field").performTextInput("важный черновик")
        // Покрытие/состояние изменилось до рекомпозиции: отправка должна быть отклонена без стирания черновика
        liveEligible = false
        rule.onNodeWithTag("compose-send").performClick()
        rule.waitForIdle()
        assertEquals(emptyList<Pair<String, Boolean>>(), sent)
        assertEquals("важный черновик", compose.text)
        assertTrue(compose.open)
    }

    @Test fun pendingJsProbeAndJsOffWithoutOverscrollNeverStealNestedScrollAndCanceledOverlaySwipeDoesNotCommit() {
        // 1. JS-on: пока асинхронная проба не ответила, свайп не перехватывается
        val actions = mutableListOf<dev.agdroid.core.PageSwipe.Action>()
        val pendingProbe = object : HorizontalScrollProbe {
            override fun probe(x: Float, y: Float, onResult: (Int) -> Unit): Boolean = true // ответ ещё в пути
        }
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val pendingHandler = PageSwipeTouchHandler(
            isInteractive = { true },
            capabilities = { dev.agdroid.core.PageSwipe.Capabilities(canSwitchPrev = true, canSwitchNext = true) },
            scrollProbe = pendingProbe,
            onCancelUnderlying = {},
            onAction = { actions += it },
        )
        val view = View(ctx).apply {
            measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY))
            layout(0, 0, 400, 800)
            setOnTouchListener { v, e -> pendingHandler.onTouch(v, e) }
        }
        drag(view, 80f, 300f, 340f, 300f, ms = 120)
        assertEquals("Pending DOM scroll probe must never be bypassed", emptyList<dev.agdroid.core.PageSwipe.Action>(), actions)

        // 2. JS-off (probe == false):
        // - без overscroll уступает вложенному scroller;
        // - на чистой странице даже большой первый move получает overscroll с полным post-slop и переключает панель;
        // - при вложенной прокрутке, которая упёрлась в край (даже < 3*slop!), deltaX меньше post-slop -> жест отклоняется!
        val jsOffProbe = object : HorizontalScrollProbe {
            override fun probe(x: Float, y: Float, onResult: (Int) -> Unit): Boolean = false
        }
        val jsOffHandler = PageSwipeTouchHandler(
            isInteractive = { true },
            capabilities = { dev.agdroid.core.PageSwipe.Capabilities(canSwitchPrev = true, canSwitchNext = true) },
            scrollProbe = jsOffProbe,
            onCancelUnderlying = {},
            onAction = { actions += it },
        )
        view.setOnTouchListener { v, e -> jsOffHandler.onTouch(v, e) }
        val slop = android.view.ViewConfiguration.get(ctx).scaledTouchSlop
        // 2a. Нет overscroll -> уступает
        drag(view, 80f, 300f, 340f, 300f, ms = 180)
        assertEquals(emptyList<dev.agdroid.core.PageSwipe.Action>(), actions)

        // 2b. Чистая страница с ОДНИМ большим шагом (MOVE -> overscroll -> сразу UP без второго MOVE): коммитится!
        val tBig = SystemClock.uptimeMillis()
        view.dispatchTouchEvent(MotionEvent.obtain(tBig, tBig, MotionEvent.ACTION_DOWN, 80f, 300f, 0))
        view.dispatchTouchEvent(MotionEvent.obtain(tBig, tBig + 20L, MotionEvent.ACTION_MOVE, 340f, 300f, 0))
        jsOffHandler.onHorizontalOverscroll(-(260 - slop)) // 0 px вложенной прокрутки
        view.dispatchTouchEvent(MotionEvent.obtain(tBig, tBig + 40L, MotionEvent.ACTION_UP, 340f, 300f, 0))
        assertEquals(listOf(dev.agdroid.core.PageSwipe.Action.SWITCH_PREV), actions)

        // 2c. Вложенный scroller съел даже 2 px (14 px post-slop -> 12 px overscroll) -> строго отклоняется!
        val tNested = SystemClock.uptimeMillis()
        view.dispatchTouchEvent(MotionEvent.obtain(tNested, tNested, MotionEvent.ACTION_DOWN, 80f, 300f, 0))
        view.dispatchTouchEvent(MotionEvent.obtain(tNested, tNested + 20L, MotionEvent.ACTION_MOVE, 80f + slop + 14f, 300f, 0))
        jsOffHandler.onHorizontalOverscroll(-12) // 2 px ушло во вложенный scroller, 12 px в overscroll
        view.dispatchTouchEvent(MotionEvent.obtain(tNested, tNested + 40L, MotionEvent.ACTION_MOVE, 340f, 300f, 0))
        view.dispatchTouchEvent(MotionEvent.obtain(tNested, tNested + 60L, MotionEvent.ACTION_UP, 340f, 300f, 0))
        assertEquals(listOf(dev.agdroid.core.PageSwipe.Action.SWITCH_PREV), actions)

        // 2d. Правый край широкой страницы (JS-on: только SCROLL_LEFT; JS-off: нулевой overScrollBy(+postSlop))
        // коммитит SWITCH_NEXT, не опираясь на WebView.canScrollHorizontally(+1) с дробным DPR-округлением Chromium.
        val rightEdgeJsOnActions = mutableListOf<dev.agdroid.core.PageSwipe.Action>()
        val rightEdgeJsOnHandler = PageSwipeTouchHandler(
            isInteractive = { true },
            capabilities = { dev.agdroid.core.PageSwipe.Capabilities(canSwitchNext = true) },
            scrollProbe = fakeProbe(mask = { HorizontalScrollProbe.SCROLL_LEFT }),
            onCancelUnderlying = {},
            onAction = { rightEdgeJsOnActions += it },
        )
        val rightEdgeJsOnView = View(ctx).apply {
            measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY))
            layout(0, 0, 400, 800)
            setOnTouchListener { v, e -> rightEdgeJsOnHandler.onTouch(v, e) }
        }
        drag(rightEdgeJsOnView, 320f, 300f, 60f, 300f)
        assertEquals(listOf(dev.agdroid.core.PageSwipe.Action.SWITCH_NEXT), rightEdgeJsOnActions)

        val rightEdgeJsOffActions = mutableListOf<dev.agdroid.core.PageSwipe.Action>()
        val rightEdgeJsOffHandler = PageSwipeTouchHandler(
            isInteractive = { true },
            capabilities = { dev.agdroid.core.PageSwipe.Capabilities(canSwitchNext = true) },
            scrollProbe = jsOffProbe,
            onCancelUnderlying = {},
            onAction = { rightEdgeJsOffActions += it },
        )
        val rightEdgeJsOffView = View(ctx).apply {
            measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY))
            layout(0, 0, 400, 800)
            setOnTouchListener { v, e -> rightEdgeJsOffHandler.onTouch(v, e) }
        }
        val tRight = SystemClock.uptimeMillis()
        rightEdgeJsOffView.dispatchTouchEvent(MotionEvent.obtain(tRight, tRight, MotionEvent.ACTION_DOWN, 320f, 300f, 0))
        rightEdgeJsOffView.dispatchTouchEvent(MotionEvent.obtain(tRight, tRight + 20L, MotionEvent.ACTION_MOVE, 60f, 300f, 0))
        rightEdgeJsOffHandler.onHorizontalOverscroll(260 - slop)
        rightEdgeJsOffView.dispatchTouchEvent(MotionEvent.obtain(tRight, tRight + 40L, MotionEvent.ACTION_UP, 60f, 300f, 0))
        assertEquals(listOf(dev.agdroid.core.PageSwipe.Action.SWITCH_NEXT), rightEdgeJsOffActions)

        // 3. Отменённый свайп (ACTION_CANCEL) на Compose-поверхности page-error не коммитится
        val overlaySwitches = mutableListOf<Int>()
        val failingPage = PresentationPage("P-cancel", "T", "broken.html", PageSource.Document("/missing.html"), javascript = false)
        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                PageWeb(
                    failingPage,
                    { throw IllegalStateException("boom") },
                    takesBack = true,
                    interactive = true,
                    swipeEnabled = true,
                    canSwitchPrev = true,
                    canSwitchNext = true,
                    onSwitchPane = { overlaySwitches += it },
                )
            }
        }
        rule.waitUntil(5000) { rule.onAllNodes(hasTestTag("page-error")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("page-error").performTouchInput {
            down(Offset(80f, 300f))
            moveTo(Offset(340f, 300f))
            cancel()
        }
        assertEquals("Canceled overlay swipe must never commit", emptyList<Int>(), overlaySwitches)
    }

    @Test fun hiddenPageDoesNotCountAsCoveringAndCommandsRecheckAtDispatch() {
        val s = openStream(paneA)
        val requests = mutableListOf<Pair<List<String>, List<String>>>()
        var windowFresh by mutableStateOf(true)
        var live by mutableStateOf(true)
        var composeOpen by mutableStateOf(false)
        var dispatchAllowed = true

        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                val pages by s.pages.shown.collectAsState()
                val covering = pages.any { !it.state.hidden }
                val enabled = dev.agdroid.core.PaneEligibility.customCommands(
                    live = live,
                    presenceOk = true,
                    windowFresh = windowFresh,
                    askOpen = false,
                    visiblePageCovering = covering,
                    composeOpen = composeOpen,
                )
                Box(Modifier.fillMaxSize()) {
                    CustomCommandsMenuControl(
                        hostName = "mac",
                        runArguments = { listOf("keymap", "run", "--window", "W1", "--target", "S") },
                        enabled = enabled,
                        canDispatch = {
                            dispatchAllowed && dev.agdroid.core.PaneEligibility.customCommands(
                                live = live,
                                presenceOk = true,
                                windowFresh = windowFresh,
                                askOpen = s.askState.value != null,
                                visiblePageCovering = s.pages.hasCovering,
                                composeOpen = composeOpen,
                            )
                        },
                        onRequest = { args, ops, done ->
                            requests += args to ops
                            if (args == listOf("keymap", "list")) {
                                done(ActionReply.Ok(kotlinx.serialization.json.buildJsonObject {
                                    put("keymap", kotlinx.serialization.json.buildJsonObject {
                                        put("commands", kotlinx.serialization.json.buildJsonArray {
                                            add(kotlinx.serialization.json.buildJsonObject {
                                                put("name", kotlinx.serialization.json.JsonPrimitive("deploy"))
                                            })
                                        })
                                    })
                                }))
                            } else {
                                done(ActionReply.Ok(null))
                            }
                        },
                    )
                    PaneOverlay(s.pages)
                }
            }
        }

        // Открыта видимая страница -> hasCovering == true -> команды выключены
        send("page.request", """"page":{"page":"$page1","offer":1,"token":"T1","identity":"report.html","javascript":false,"navigation":false,"pane":"$paneA","source":{"url":{"_0":"https://example.com/"}}}""")
        rule.waitUntil(5000) { s.pages.hasCovering }
        rule.onNodeWithTag("terminal-more").assertIsNotEnabled()

        // Скрываем страницу -> она всё ещё в shown, но hasCovering == false -> команды снова включены!
        rule.onNodeWithContentDescription("Показать терминал").performClick()
        rule.waitUntil(5000) { !s.pages.hasCovering }
        assertEquals(1, s.pages.shown.value.size)
        rule.onNodeWithTag("terminal-more").assertIsEnabled()

        // Устаревший каталог окна выключает команды
        windowFresh = false
        rule.waitForIdle()
        rule.onNodeWithTag("terminal-more").assertIsNotEnabled()
        windowFresh = true
        rule.waitForIdle()
        rule.onNodeWithTag("terminal-more").assertIsEnabled()

        // Повторная проверка в момент отправки: открыли список команд, затем canDispatch стал false -> запуск не уйдёт
        rule.onNodeWithTag("terminal-more").performClick()
        rule.onNodeWithTag("custom-commands-open").performClick()
        rule.waitUntil(5000) { rule.onAllNodes(hasTestTag("custom-command:deploy")).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(1, requests.size)
        dispatchAllowed = false
        rule.onNodeWithTag("custom-command:deploy").performClick()
        rule.waitForIdle()
        assertEquals("Dispatch-time recheck must block stale command run", 1, requests.size)

        // Со свежим состоянием команда уходит
        dispatchAllowed = true
        rule.onNodeWithTag("terminal-more").performClick()
        rule.onNodeWithTag("custom-commands-open").performClick()
        rule.waitUntil(5000) { rule.onAllNodes(hasTestTag("custom-command:deploy")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("custom-command:deploy").performClick()
        rule.waitForIdle()
        assertEquals(3, requests.size)
        assertEquals(listOf("deploy"), requests.last().second)

        // Проверка CatalogStream.State.isWindowFresh и liveSession (если одиночную сессию разделили на маке после входа)
        val end = CatalogEndpoint("/zmx", "/tmp")
        val splitNow = CatalogSession("S", "split", axis = "vertical", panes = listOf(CatalogPane(paneA, "a", end), CatalogPane(paneB, "b", end)))
        val snap = CatalogSnapshot(
            epoch = "e1",
            rev = 1,
            catalogID = "c1",
            workspaces = listOf(dev.agdroid.core.CatalogWorkspace(id = "ws1", name = "Main", sessions = listOf(splitNow))),
        )
        val freshState = CatalogStream.State(CatalogStream.Status.Live, fresh = true, windows = listOf(MacFeed.Window("W1", "Main") to snap))
        assertTrue(freshState.isWindowFresh("W1"))
        assertTrue(freshState.isWindowFresh("w1"))
        assertFalse(freshState.isWindowFresh("W2"))
        assertFalse(freshState.copy(fresh = false).isWindowFresh("W1"))
        assertFalse(freshState.copy(status = CatalogStream.Status.Connecting).isWindowFresh("W1"))
        val targetA = freshState.commandPaneTarget("W1", "S", paneA)
        assertEquals(paneA, targetA?.paneArg)
        assertTrue(dev.agdroid.core.SessionAction.runArguments("S", "W1", targetA?.paneArg).contains("--pane-id"))
        assertTrue(freshState.hasLivePane("W1", "S", paneA))
        assertTrue(freshState.hasLivePane("W1", "S", paneB))
        // Если панель A закрылась на маке и в каталоге осталась только B, commandPaneTarget для A == null (не перенаправляет в B)
        val onlyB = CatalogSession("S", "split", panes = listOf(CatalogPane(paneB, "b", end)))
        val afterCloseState = freshState.copy(windows = listOf(MacFeed.Window("W1", "Main") to snap.copy(
            workspaces = listOf(dev.agdroid.core.CatalogWorkspace(id = "ws1", name = "Main", sessions = listOf(onlyB))),
        )))
        assertEquals(null, afterCloseState.commandPaneTarget("W1", "S", paneA))
        assertEquals(CatalogStream.CommandTarget(paneArg = null), afterCloseState.commandPaneTarget("W1", "S", paneB))
    }
}
