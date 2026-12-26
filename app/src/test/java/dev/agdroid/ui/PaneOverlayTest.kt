package dev.agdroid.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.agdroid.ssh.FakeMac
import dev.agdroid.ssh.HostCheck
import dev.agdroid.ssh.HostConnection
import dev.agdroid.ssh.PresentStream
import dev.agdroid.ssh.ecKeyPair
import dev.agdroid.ssh.ecOpenSsh
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** Страницы поверх терминала и карточка вопроса против FakeMac (WebView в Robolectric не рисует: проверяем обвязку). */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "ru")
class PaneOverlayTest {
    @get:Rule val rule = createComposeRule()
    private val mac = FakeMac()
    private val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
    private val pane = "11111111-1111-1111-1111-111111111111"
    private val pageId = "6AC1F12D-6865-4A48-9E7D-51A055FFBBC1"
    private lateinit var stream: PresentStream
    private var rev = 10

    @After fun tearDown() { stream.close(); Thread.sleep(200); mac.close() }

    private fun send(kind: String, body: String) { mac.presentOut!!("""{"gen":7,"kind":"$kind","rev":${rev++},$body}""") }

    private fun show() {
        stream = PresentStream({ HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) }, "S", pane, backoffMs = { 50 })
        stream.start()
        runBlocking { withTimeout(5000) { stream.link.first { it == PresentStream.Link.LIVE } } }
        stream.setLeading(true)
        mac.awaitPresent { it.contains("lead.report") && it.contains(pane) }
        rule.setContent { MaterialTheme(colorScheme = darkColorScheme()) { Box(Modifier.fillMaxSize()) { PaneOverlay(stream.pages) }; AskDialog(stream) } }
    }

    private fun waitTag(tag: String) = rule.waitUntil(5000) { rule.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty() }
    private fun waitGone(tag: String) = rule.waitUntil(5000) { rule.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isEmpty() }

    private fun openUrlPage(nav: Boolean = true) =
        send("page.request", """"page":{"page":"$pageId","offer":9,"token":"T","identity":"example.com","javascript":false,"navigation":$nav,"pane":"$pane","source":{"url":{"_0":"https://example.com/"}}}""")

    @Test fun pageOpensOverTerminalWithBarAndClosesByCross() {
        show()
        openUrlPage()
        waitTag("pane-page")
        rule.onNodeWithTag("page-bar").assertExists()
        rule.onNodeWithText("example.com").assertExists() // заголовка ещё нет — имя страницы
        rule.onNodeWithContentDescription("Назад").assertExists() // навигация есть у URL-страницы с navigation
        rule.onNodeWithContentDescription("Закрыть страницу").performClick()
        waitGone("pane-page")
        mac.awaitPresent { it.contains("page.closed") && !it.contains("reason") }
    }

    @Test fun noNavigationButtonsWithoutNavigation() {
        show()
        openUrlPage(nav = false)
        waitTag("pane-page")
        assertTrue(rule.onAllNodes(androidx.compose.ui.test.hasContentDescription("Назад")).fetchSemanticsNodes().isEmpty())
    }

    @Test fun hideByUserShowsChipAndChipBringsPageBack() {
        show()
        openUrlPage()
        waitTag("pane-page")
        rule.onNodeWithContentDescription("Показать терминал").performClick()
        waitTag("page-show")
        mac.awaitPresent { it.contains("page.state") && it.contains("\"hidden\":true") }
        rule.onNodeWithTag("page-show").performClick()
        waitGone("page-show")
        mac.awaitPresent { it.contains("page.state") && it.contains("\"hidden\":false") }
    }

    @Test fun macHideCommandIsAppliedAndAcknowledged() {
        show()
        openUrlPage()
        waitTag("pane-page")
        send("page.command", """"page":{"page":"$pageId","seq":5,"action":"hide"}""")
        waitTag("page-show")
        mac.awaitPresent { it.contains("page.state") && it.contains("\"appliedSeq\":5") && it.contains("\"hidden\":true") }
        send("page.command", """"page":{"page":"$pageId","seq":6,"action":"show"}""")
        waitGone("page-show")
        mac.awaitPresent { it.contains("\"appliedSeq\":6") && it.contains("\"hidden\":false") }
    }

    @Test fun macCloseRemovesPage() {
        show()
        openUrlPage()
        waitTag("pane-page")
        send("page.close", """"page":{"page":"$pageId","reason":"closed"}""")
        waitGone("pane-page")
    }

    @Test fun askCardAnswersWithButtonAndDestructiveIsShown() {
        show()
        send("ask.request", """"ask":{"id":"A","owner":7,"offer":2,"title":"Удалить ветку?","message":"Локально","buttons":[{"id":"keep","label":"Оставить"},{"id":"del","label":"Удалить"}],"defaultID":"keep","destructiveID":"del","pane":"$pane"}""")
        waitTag("ask")
        rule.onNodeWithText("Удалить ветку?").assertExists()
        rule.onNodeWithText("Локально").assertExists()
        rule.onNodeWithTag("ask:del").performClick()
        mac.awaitPresent { it == """{"gen":7,"kind":"ask.resolve","rev":0,"ask":{"button":"del","id":"A","offer":2,"owner":7}}""" }
        waitTag("ask-sent") // «Ответ отправлен», пока мак не снимет вопрос
        rule.onNodeWithText("Ответ отправлен").assertExists()
        send("ask.dismiss", """"ask":{"id":"A","owner":7}""")
        waitGone("ask")
    }

    @Test fun inputAskSendsTypedTextAndCancelIsEscape() {
        show()
        send("ask.request", """"ask":{"id":"I","owner":7,"title":"Имя ветки?","buttons":[{"id":"cancel","label":"Отмена"},{"id":"ok","label":"OK"}],"cancelID":"cancel","defaultID":"ok","input":{"mode":"line","value":"","placeholder":"feature/…"}}""")
        waitTag("ask")
        rule.onNodeWithTag("ask-input").performTextInput("feature/x")
        rule.onNodeWithTag("ask:ok").performClick()
        mac.awaitPresent { it == """{"gen":7,"kind":"ask.resolve","rev":0,"ask":{"button":"ok","id":"I","owner":7,"text":"feature/x"}}""" }
        send("ask.request", """"ask":{"id":"J","owner":7,"title":"Ещё?","buttons":[{"id":"cancel","label":"Отмена"},{"id":"ok","label":"OK"}],"cancelID":"cancel","input":{"mode":"line","value":""}}""")
        rule.waitUntil(5000) { rule.onAllNodes(androidx.compose.ui.test.hasText("Ещё?")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("ask:cancel").performClick()
        mac.awaitPresent { it == """{"gen":7,"kind":"ask.resolve","rev":0,"ask":{"id":"J","owner":7}}""" }
    }

    @Test fun choiceAskWithOtherRow() {
        show()
        send("ask.request", """"ask":{"id":"K","owner":7,"offer":4,"title":"Какую базу?","message":"Claude Code · 1 of 2","buttons":[{"id":"agent","label":"In Claude"},{"id":"next","label":"Next"}],"cancelID":"agent","defaultID":"next","choices":{"checked":[],"choices":[{"id":"0","label":"Postgres","subtitle":"Relational"},{"id":"1","label":"SQLite"}],"multiple":false,"other":"Other"}}""")
        waitTag("ask")
        rule.onNodeWithText("Relational").assertExists()
        rule.onNodeWithTag("ask-choice:1").performClick()
        rule.onNodeWithTag("ask-other").performTextInput("MySQL") // свой ответ забирает выбор у радио
        rule.onNodeWithTag("ask:next").performClick()
        mac.awaitPresent { it == """{"gen":7,"kind":"ask.resolve","rev":0,"ask":{"button":"next","id":"K","offer":4,"owner":7,"selected":[],"text":"MySQL"}}""" }
    }

    @Test fun invalidAnswerKeepsButtonDisabled() {
        show()
        send("ask.request", """"ask":{"id":"L","owner":7,"title":"Строка?","buttons":[{"id":"ok","label":"OK"}],"input":{"mode":"line","value":"a\nb"}}""")
        waitTag("ask")
        rule.onNodeWithTag("ask:ok").assertIsNotEnabled() // перевод строки в однострочном поле мак не примет
    }

    @Test fun askCardExpiresWithoutAnswer() {
        show()
        send("ask.request", """"ask":{"id":"B","owner":7,"title":"Быстро?","buttons":[{"id":"y","label":"Да"}],"remaining":0.3}""")
        waitTag("ask")
        rule.mainClock.advanceTimeBy(1000)
        waitGone("ask")
    }

    @Test fun pinnedForwardRefusalUnmountsWebViewDisablesReloadAndIgnoresReloadCommand() {
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val phoneLine = ecOpenSsh(phone)
        mac.forwardProhibitedKeys += phoneLine
        mac.phoneUpgradeReply = { 0 to "current\n" }
        show()
        send("page.request", """"page":{"page":"$pageId","offer":9,"token":"FT","identity":"dev","javascript":true,"navigation":true,"browse":true,"persistent":false,"pane":"$pane","source":{"forwarded":{"_0":"http://localhost:5173/"}}}""")
        waitTag("pane-page")
        val forward = stream.pages.shown.value.single().forward!!
        kotlin.concurrent.thread(isDaemon = true) {
            runCatching { java.net.Socket("127.0.0.1", forward.port).use { it.soTimeout = 2000; it.getInputStream().read() } }
        }
        waitTag("page-error")
        // WebView is unmounted while pinned so taps/Back cannot reach a hidden page underneath
        assertTrue(rule.onAllNodes(hasTestTag("page-web")).fetchSemanticsNodes().isEmpty())
        rule.onNodeWithText(ctx.getString(dev.agdroid.R.string.page_forward_refused)).assertExists()
        rule.onNodeWithContentDescription(ctx.getString(dev.agdroid.R.string.page_reload)).assertIsNotEnabled()
        assertTrue(rule.onAllNodes(androidx.compose.ui.test.hasText(ctx.getString(dev.agdroid.R.string.page_reload))).fetchSemanticsNodes().isEmpty())

        // Origin reload command still acknowledges appliedSeq without unpinning or remounting WebView
        send("page.command", """"page":{"page":"$pageId","seq":7,"action":"reloadCurrent"}""")
        mac.awaitPresent { it.contains("page.state") && it.contains("\"appliedSeq\":7") && it.contains("failed") }
        rule.onNodeWithTag("page-error").assertExists()
        assertTrue(rule.onAllNodes(hasTestTag("page-web")).fetchSemanticsNodes().isEmpty())
    }

    @Test fun hidingPinnedUpperPageRestoresTouchDeliveryToLowerWebViewAndTerminal() {
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val lowerId = "1AC1F12D-6865-4A48-9E7D-51A055FFBBC1"
        val upperId = "2AC1F12D-6865-4A48-9E7D-51A055FFBBC2"
        val terminalTaps = java.util.concurrent.atomic.AtomicInteger(0)
        val transport = object : dev.agdroid.ssh.ForwardTransport {
            override fun open(): dev.agdroid.ssh.ForwardTransport.Link = object : dev.agdroid.ssh.ForwardTransport.Link {
                @Volatile override var isOpen = true
                override fun tunnel(host: String, port: Int): dev.agdroid.ssh.PhoneForward.Tunnel {
                    if (port == 5174) throw dev.agdroid.ssh.ForwardProhibited()
                    throw java.io.IOException("unused")
                }
                override fun upgradeKey() = dev.agdroid.core.Remote.KeyUpgrade.CURRENT
                override fun close() { isOpen = false }
            }
        }
        val pages = dev.agdroid.ssh.PanePages(
            connect = { error("unused") },
            send = {},
            forwards = transport,
        )
        stream = PresentStream({ error("unused") }, "S", pane, backoffMs = { 50 })
        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxSize().clickable { terminalTaps.incrementAndGet() }.testTag("terminal-surface"))
                    PaneOverlay(pages)
                }
            }
        }
        val lowerPage = dev.agdroid.core.PresentationPage(lowerId, "T1", "lower", dev.agdroid.core.PageSource.Forwarded("http://localhost:5173/"), true, true, false, false)
        pages.request(dev.agdroid.core.Presentation.Frame.PageRequest(1, 1, lowerId, 1, null, lowerPage), leading = true, pane = pane)
        waitTag("page-web")
        val upperPage = dev.agdroid.core.PresentationPage(upperId, "T2", "upper", dev.agdroid.core.PageSource.Forwarded("http://localhost:5174/"), true, true, false, false)
        pages.request(dev.agdroid.core.Presentation.Frame.PageRequest(1, 2, upperId, 2, pane, upperPage), leading = true, pane = pane)
        val upperFw = pages.shown.value.first { it.page.page == upperId }.forward!!
        kotlin.concurrent.thread(isDaemon = true) {
            runCatching { java.net.Socket("127.0.0.1", upperFw.port).use { it.soTimeout = 2000; it.getInputStream().read() } }
        }
        waitTag("page-error")

        fun findWebView(v: android.view.View): android.webkit.WebView? = when (v) {
            is android.webkit.WebView -> v
            is android.view.ViewGroup -> (0 until v.childCount).firstNotNullOfOrNull { findWebView(v.getChildAt(it)) }
            else -> null
        }
        val decor = rule.onNodeWithTag("page-error").fetchSemanticsNode().let { node ->
            (node.root as android.view.View).rootView
        }
        val wv = findWebView(decor)!!
        val holder = wv.parent as android.view.ViewGroup
        val holderTouches = java.util.concurrent.atomic.AtomicInteger(0)
        holder.setOnTouchListener { _, e -> if (e.actionMasked == android.view.MotionEvent.ACTION_DOWN) holderTouches.incrementAndGet(); false }

        fun tapCenter(tag: String) {
            val b = rule.onNodeWithTag(tag).fetchSemanticsNode().boundsInWindow
            val t = android.os.SystemClock.uptimeMillis()
            val props = arrayOf(android.view.MotionEvent.PointerProperties().apply {
                id = 0; toolType = android.view.MotionEvent.TOOL_TYPE_FINGER
            })
            val coords = arrayOf(android.view.MotionEvent.PointerCoords().apply {
                x = b.center.x; y = b.center.y; pressure = 1f; size = 1f
            })
            val down = android.view.MotionEvent.obtain(t, t, android.view.MotionEvent.ACTION_DOWN, 1, props, coords, 0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0)
            val up = android.view.MotionEvent.obtain(t, t + 50, android.view.MotionEvent.ACTION_UP, 1, props, coords, 0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0)
            decor.dispatchTouchEvent(down)
            decor.dispatchTouchEvent(up)
            down.recycle(); up.recycle()
            rule.waitForIdle()
        }

        // 1. Pinned B visible -> lower WebView holder and terminal get 0 touches
        tapCenter("page-error")
        org.junit.Assert.assertEquals("pinned B must block lower WebView", 0, holderTouches.get())
        org.junit.Assert.assertEquals("pinned B must block terminal", 0, terminalTaps.get())

        // 2. Hide B -> lower WebView holder receives touch, terminal stays untouched
        rule.onNodeWithContentDescription(ctx.getString(dev.agdroid.R.string.page_hide)).performClick()
        rule.waitUntil(5000) {
            rule.onAllNodes(hasTestTag("page-error")).fetchSemanticsNodes().isEmpty() &&
                rule.onAllNodes(hasTestTag("page-web")).fetchSemanticsNodes().isNotEmpty()
        }
        tapCenter("page-web")
        org.junit.Assert.assertEquals("hiding pinned B must restore touch to lower WebView", 1, holderTouches.get())
        org.junit.Assert.assertEquals(0, terminalTaps.get())

        // 3. Re-show B -> lower WebView holder is isolated again
        pages.command(dev.agdroid.core.Presentation.PageCommand(upperId, 1, "show"))
        waitTag("page-error")
        tapCenter("page-error")
        org.junit.Assert.assertEquals("re-showing pinned B must isolate lower WebView", 1, holderTouches.get())

        // 4. Close A, then hide B -> touch reaches underlying terminal surface
        pages.closeByUser(lowerId)
        rule.onNodeWithContentDescription(ctx.getString(dev.agdroid.R.string.page_hide)).performClick()
        waitTag("page-show")
        tapCenter("terminal-surface")
        org.junit.Assert.assertEquals("hiding sole pinned B must restore touch to terminal", 1, terminalTaps.get())
        pages.close()
    }

    @Test fun serverCloseAndReofferOfHiddenPageWithHeldOldPageServeStaysVisibleAndUsesNewToken() {
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val firstConnectEntered = java.util.concurrent.CountDownLatch(1)
        val releaseFirstConnect = java.util.concurrent.CountDownLatch(1)
        val oldClosed = java.util.concurrent.CountDownLatch(1)
        val connectCalls = java.util.concurrent.atomic.AtomicInteger(0)
        mac.pageFiles["/n/r.md"] = "text/markdown" to "# Fresh".toByteArray()
        mac.pageTokens += listOf("TOK-OLD", "TOK-NEW", "TOK-3")
        mac.onPageServeClosed = { tok ->
            if (tok == "TOK-OLD") oldClosed.countDown()
        }
        stream = PresentStream({
            val n = connectCalls.incrementAndGet()
            if (n == 2) { // call 1 = present stream; call 2 = page-serve connection for TOK-OLD
                firstConnectEntered.countDown()
                releaseFirstConnect.await(5, java.util.concurrent.TimeUnit.SECONDS)
            }
            HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
        }, "S", pane, backoffMs = { 50 })
        stream.start()
        runBlocking { withTimeout(5000) { stream.link.first { it == PresentStream.Link.LIVE } } }
        stream.setLeading(true)
        mac.awaitPresent { it.contains("lead.report") && it.contains(pane) }
        rule.setContent { MaterialTheme(colorScheme = darkColorScheme()) { Box(Modifier.fillMaxSize()) { PaneOverlay(stream.pages) }; AskDialog(stream) } }

        // 1. Open page with TOK-OLD and hide it while TOK-OLD's page-serve open is HELD in flight
        send("page.request", """"page":{"page":"$pageId","offer":1,"token":"TOK-OLD","identity":"doc","javascript":false,"navigation":false,"pane":"$pane","source":{"markdown":{"path":"/n/r.md"}}}""")
        waitTag("pane-page")
        assertTrue("TOK-OLD page-serve open should be held in flight", firstConnectEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        val firstInstanceId = stream.pages.shown.value.single().instanceId
        rule.onNodeWithContentDescription(ctx.getString(dev.agdroid.R.string.page_hide)).performClick()
        waitTag("page-show")
        mac.awaitPresent { it.contains("page.state") && it.contains("\"hidden\":true") }

        // 2. Server closes hidden old admission and immediately re-offers SAME UUID with TOK-NEW
        send("page.close", """"page":{"page":"$pageId","reason":"closed"}""")
        send("page.request", """"page":{"page":"$pageId","offer":2,"token":"TOK-NEW","identity":"doc","javascript":false,"navigation":false,"pane":"$pane","source":{"markdown":{"path":"/n/r.md"}}}""")

        // Replacement MUST start visible immediately (hidden map keyed by instanceId, not UUID!)
        waitGone("page-show")
        rule.waitUntil(5000) {
            val s = stream.pages.shown.value.singleOrNull()
            s != null && s.instanceId != firstInstanceId
        }
        val secondInstanceId = stream.pages.shown.value.single().instanceId

        // 3. Release TOK-OLD login -> A was already retired BEFORE sending TOK-OLD, so TOK-OLD is never even claimed!
        releaseFirstConnect.countDown()
        rule.waitUntil(5000) {
            val s = stream.pages.shown.value.singleOrNull()
            s != null && s.instanceId == secondInstanceId && s.client != null
        }
        rule.waitForIdle()
        assertTrue("retired A must never claim TOK-OLD after close", "TOK-OLD" in mac.pageTokens)
        assertTrue(rule.onAllNodes(hasTestTag("page-show")).fetchSemanticsNodes().isEmpty())
        rule.onNodeWithTag("pane-page").assertExists()

        // 4. Fetching via admission 2 uses ONLY TOK-NEW (zero requests on TOK-OLD!)
        val resp = stream.pages.fetch(secondInstanceId, "/n/r.md")
        org.junit.Assert.assertEquals("# Fresh", resp.body.toString(Charsets.UTF_8))
        assertTrue("TOK-OLD must never serve requests for replacement", mac.pageServeRequestsByToken["TOK-OLD"].orEmpty().isEmpty())
        assertTrue("TOK-NEW must serve replacement requests", mac.pageServeRequestsByToken["TOK-NEW"].orEmpty().isNotEmpty())

        // 5. Server closes admission 2 + re-offers admission 3 (TOK-3), then TOK-NEW's close/drop callback fires late:
        //    admission 3 MUST stay mounted and serve using ONLY TOK-3!
        val dropTokNew = mac.pageServeDrops["TOK-NEW"]!!
        send("page.close", """"page":{"page":"$pageId","reason":"closed"}""")
        send("page.request", """"page":{"page":"$pageId","offer":3,"token":"TOK-3","identity":"doc","javascript":false,"navigation":false,"pane":"$pane","source":{"markdown":{"path":"/n/r.md"}}}""")
        rule.waitUntil(5000) {
            val s = stream.pages.shown.value.singleOrNull()
            s != null && s.instanceId != secondInstanceId && s.client != null
        }
        val thirdInstanceId = stream.pages.shown.value.single().instanceId
        dropTokNew()
        rule.waitForIdle()
        org.junit.Assert.assertEquals(thirdInstanceId, stream.pages.shown.value.single().instanceId)
        org.junit.Assert.assertEquals("# Fresh", stream.pages.fetch(thirdInstanceId, "/n/r.md").body.toString(Charsets.UTF_8))
        assertTrue("TOK-3 must serve admission 3 requests", mac.pageServeRequestsByToken["TOK-3"].orEmpty().isNotEmpty())
    }

    @Test fun heldPageServeSshOpenDoesNotBlockReplacementOrTerminalExit() {
        val openHeld = java.util.concurrent.CountDownLatch(1)
        val heldSessionClosed = java.util.concurrent.CountDownLatch(1)
        val heldSessions = java.util.Collections.synchronizedSet(mutableSetOf<org.apache.sshd.common.session.Session>())
        val holdNextCount = java.util.concurrent.atomic.AtomicInteger(1)
        mac.pageFiles["/n/r.md"] = "text/markdown" to "# Unblocked".toByteArray()
        mac.pageTokens += listOf("TOK-STUCK-1", "TOK-LIVE", "TOK-STUCK-2")
        show()

        // Hold real SSH_MSG_CHANNEL_OPEN for the first page-serve session (A), leaving the gate held permanently
        mac.onSessionOpenHeld = { openHeld.countDown() }
        mac.onHeldSessionClosed = { heldSessionClosed.countDown() }
        mac.holdSessionOpenWhen = { session ->
            if (session in heldSessions) true
            else if (holdNextCount.get() > 0 && holdNextCount.decrementAndGet() >= 0) {
                heldSessions += session
                true
            } else false
        }

        // 1. Open A -> stalls in real sshlib SSH_MSG_CHANNEL_OPEN
        send("page.request", """"page":{"page":"$pageId","offer":1,"token":"TOK-STUCK-1","identity":"doc","javascript":false,"navigation":false,"pane":"$pane","source":{"markdown":{"path":"/n/r.md"}}}""")
        waitTag("pane-page")
        assertTrue("A's page-serve should stall in real SSH OPEN", openHeld.await(5, java.util.concurrent.TimeUnit.SECONDS))

        // 2. Server closes A and re-offers B -> B MUST serve BEFORE A's remote OPEN gate is ever released!
        send("page.close", """"page":{"page":"$pageId","reason":"closed"}""")
        send("page.request", """"page":{"page":"$pageId","offer":2,"token":"TOK-LIVE","identity":"doc","javascript":false,"navigation":false,"pane":"$pane","source":{"markdown":{"path":"/n/r.md"}}}""")
        assertTrue("aborted transport should close A's stuck SSH session", heldSessionClosed.await(5, java.util.concurrent.TimeUnit.SECONDS))
        rule.waitUntil(5000) {
            val s = stream.pages.shown.value.singleOrNull()
            s != null && s.offer == 2 && s.client != null
        }
        val bId = stream.pages.shown.value.single().instanceId
        org.junit.Assert.assertEquals("# Unblocked", stream.pages.fetch(bId, "/n/r.md").body.toString(Charsets.UTF_8))

        // 3. Open C in a held SSH OPEN, then exit terminal (stream.close) WHILE C's remote OPEN gate remains held!
        val cHeld = java.util.concurrent.CountDownLatch(1)
        val cSessionClosed = java.util.concurrent.CountDownLatch(1)
        mac.onSessionOpenHeld = { cHeld.countDown() }
        mac.onHeldSessionClosed = { cSessionClosed.countDown() }
        holdNextCount.set(1)
        val pageId2 = "7AC1F12D-6865-4A48-9E7D-51A055FFBBC2"
        send("page.request", """"page":{"page":"$pageId2","offer":3,"token":"TOK-STUCK-2","identity":"doc2","javascript":false,"navigation":false,"source":{"markdown":{"path":"/n/r.md"}}}""")
        assertTrue("C's page-serve should stall in real SSH OPEN", cHeld.await(5, java.util.concurrent.TimeUnit.SECONDS))

        val t0 = System.nanoTime()
        stream.close()
        val closeMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
        assertTrue("terminal exit must return immediately (${closeMs}ms)", closeMs < 2_500)
        assertTrue("held server SSH session C must actually close while remote OPEN gate stays held", cSessionClosed.await(3, java.util.concurrent.TimeUnit.SECONDS))
    }

    @Test fun closingHeldSiblingPageOpenPreservesHealthySiblingAndOverlappingTransportsCloseOnRetirement() {
        val pageId2 = "7AC1F12D-6865-4A48-9E7D-51A055FFBBC2"
        val bHeld = java.util.concurrent.CountDownLatch(1)
        val bSessionClosed = java.util.concurrent.CountDownLatch(1)
        val closedSessions = java.util.concurrent.atomic.AtomicInteger(0)
        val heldSessions = java.util.Collections.synchronizedSet(mutableSetOf<org.apache.sshd.common.session.Session>())
        val holdNext = java.util.concurrent.atomic.AtomicBoolean(false)
        mac.pageFiles["/n/a.md"] = "text/markdown" to "# Healthy A".toByteArray()
        mac.pageFiles["/n/c.md"] = "text/markdown" to "# Live C".toByteArray()
        mac.pageTokens += listOf("TOK-A", "TOK-B-HELD", "TOK-C-LIVE")
        show()
        mac.onSessionClosed = { closedSessions.incrementAndGet() }

        // 1. Open healthy sibling A ("pane" slot) and confirm it can fetch
        send("page.request", """"page":{"page":"$pageId","offer":1,"token":"TOK-A","identity":"a","javascript":false,"navigation":false,"pane":"$pane","source":{"markdown":{"path":"/n/a.md"}}}""")
        rule.waitUntil(5000) { stream.pages.shown.value.any { it.page.page == pageId && it.client != null } }
        val aId = stream.pages.shown.value.first { it.page.page == pageId }.instanceId
        org.junit.Assert.assertEquals("# Healthy A", stream.pages.fetch(aId, "/n/a.md").body.toString(Charsets.UTF_8))

        // 2. Hold B's real SSH_MSG_CHANNEL_OPEN in a different slot ("session"), then close B while hold stays active!
        mac.onSessionOpenHeld = { bHeld.countDown() }
        mac.onHeldSessionClosed = { bSessionClosed.countDown() }
        mac.holdSessionOpenWhen = { session ->
            if (session in heldSessions) true
            else if (holdNext.compareAndSet(true, false)) { heldSessions += session; true }
            else false
        }
        holdNext.set(true)
        send("page.request", """"page":{"page":"$pageId2","offer":2,"token":"TOK-B-HELD","identity":"b","javascript":false,"navigation":false,"source":{"markdown":{"path":"/n/a.md"}}}""")
        assertTrue("B should stall in real SSH OPEN", bHeld.await(5, java.util.concurrent.TimeUnit.SECONDS))

        // Close B -> B's held transport aborts, while sibling A stays mounted and fetches cleanly!
        send("page.close", """"page":{"page":"$pageId2","reason":"closed"}""")
        assertTrue("B's held transport should close", bSessionClosed.await(3, java.util.concurrent.TimeUnit.SECONDS))
        rule.waitForIdle()
        assertTrue("A must remain mounted after B's held OPEN is closed", stream.pages.shown.value.any { it.instanceId == aId })
        org.junit.Assert.assertEquals("# Healthy A", stream.pages.fetch(aId, "/n/a.md").body.toString(Charsets.UTF_8))

        // 3. Overlapping opens & closes without leaving terminal: open C alongside A, close C then A -> each transport closes immediately!
        val closedBefore = closedSessions.get()
        send("page.request", """"page":{"page":"$pageId2","offer":3,"token":"TOK-C-LIVE","identity":"c","javascript":false,"navigation":false,"source":{"markdown":{"path":"/n/c.md"}}}""")
        rule.waitUntil(5000) { stream.pages.shown.value.any { it.page.page == pageId2 && it.client != null } }
        val cId = stream.pages.shown.value.first { it.page.page == pageId2 }.instanceId
        org.junit.Assert.assertEquals("# Live C", stream.pages.fetch(cId, "/n/c.md").body.toString(Charsets.UTF_8))

        send("page.close", """"page":{"page":"$pageId2","reason":"closed"}""")
        rule.waitUntil(5000) { closedSessions.get() >= closedBefore + 1 }
        // A is still healthy and fetching after C's transport closed
        org.junit.Assert.assertEquals("# Healthy A", stream.pages.fetch(aId, "/n/a.md").body.toString(Charsets.UTF_8))

        send("page.close", """"page":{"page":"$pageId","reason":"closed"}""")
        rule.waitUntil(5000) { closedSessions.get() >= closedBefore + 2 }
    }

    @Test fun retiredAdmissionNeverSendsExecAfterOpenReturnsWhileAbortHeld() {
        val openHeld = java.util.concurrent.CountDownLatch(1)
        val abortEntered = java.util.concurrent.CountDownLatch(1)
        val releaseAbort = java.util.concurrent.CountDownLatch(1)
        val aWorkerExited = java.util.concurrent.CountDownLatch(1)
        val heldOpenRelease = java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>()
        val holdFirst = java.util.concurrent.atomic.AtomicBoolean(true)

        mac.pageFiles["/n/r.md"] = "text/markdown" to "# Only B".toByteArray()
        mac.pageTokens += listOf("TOK-RETIRED-A", "TOK-LIVE-B")
        show()

        mac.onSessionOpenRelease = { _, release -> heldOpenRelease.set(release) }
        mac.onSessionOpenHeld = { openHeld.countDown() }
        mac.holdSessionOpenWhen = { holdFirst.compareAndSet(true, false) }

        try {
            // 1. Open A -> stalls inside real SSH_MSG_CHANNEL_OPEN
            send("page.request", """"page":{"page":"$pageId","offer":1,"token":"TOK-RETIRED-A","identity":"a","javascript":false,"navigation":false,"pane":"$pane","source":{"markdown":{"path":"/n/r.md"}}}""")
            waitTag("pane-page")
            val aInstanceId = stream.pages.shown.value.single().instanceId
            stream.pages.onPageServeWorkerExit = { id -> if (id == aInstanceId) aWorkerExited.countDown() }
            assertTrue("A should stall in SSH OPEN", openHeld.await(5, java.util.concurrent.TimeUnit.SECONDS))

            // 2. Hold A's async socket abort, close A, and re-offer B with TOK-LIVE-B
            stream.pages.onBeforePageServeConnClose = {
                abortEntered.countDown()
                releaseAbort.await(10, java.util.concurrent.TimeUnit.SECONDS)
            }
            send("page.close", """"page":{"page":"$pageId","reason":"closed"}""")
            send("page.request", """"page":{"page":"$pageId","offer":2,"token":"TOK-LIVE-B","identity":"b","javascript":false,"navigation":false,"pane":"$pane","source":{"markdown":{"path":"/n/r.md"}}}""")
            assertTrue("A's async socket abort should be held", abortEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))

            // 3. Release A's SSH_MSG_CHANNEL_OPEN BEFORE socket abort closes the socket -> beforeExec fence MUST block EXEC!
            heldOpenRelease.get()!!.invoke()
            assertTrue("A's worker must exit cleanly after beforeExec rejects EXEC", aWorkerExited.await(5, java.util.concurrent.TimeUnit.SECONDS))

            // 4. B serves normally, and ZERO EXEC requests for TOK-RETIRED-A ever reached FakeMac!
            rule.waitUntil(5000) { stream.pages.shown.value.singleOrNull()?.let { it.offer == 2 && it.client != null } == true }
            val bId = stream.pages.shown.value.single().instanceId
            org.junit.Assert.assertEquals("# Only B", stream.pages.fetch(bId, "/n/r.md").body.toString(Charsets.UTF_8))
            assertTrue("zero EXEC requests for retired TOK-RETIRED-A may reach Mac: ${mac.commands}", mac.commands.none { it.contains("TOK-RETIRED-A") })
            assertTrue("TOK-RETIRED-A must remain unclaimed", "TOK-RETIRED-A" in mac.pageTokens)
        } finally {
            stream.pages.onBeforePageServeConnClose = null
            stream.pages.onPageServeWorkerExit = null
            releaseAbort.countDown()
        }
    }

    @Test fun queuedCommandAndHeldTextResultDoNotCrossSameUuidAdmissions() {
        mac.pageFiles["/n/t.txt"] = "text/plain" to "line1\nline2\n".toByteArray()
        mac.pageTokens += listOf("TXT-1", "TXT-2")
        show()

        // (a) Non-text queued command: open A (offer 9), synchronously queue A's hide command, close A, and re-offer B (offer 10)
        //     before Main collects the queued command -> B must stay visible and Mac must NEVER receive appliedSeq:5 under offer 10!
        openUrlPage() // offer 9
        waitTag("pane-page")
        val firstId = stream.pages.shown.value.single().instanceId
        rule.runOnUiThread {
            stream.pages.command(dev.agdroid.core.Presentation.PageCommand(pageId, 5, "hide"))
            stream.pages.closeFromOrigin(pageId, "closed")
            val next = dev.agdroid.core.PresentationPage(pageId, "T2", "fresh.example", dev.agdroid.core.PageSource.Url("https://example.com/2"), false, true)
            stream.pages.request(dev.agdroid.core.Presentation.Frame.PageRequest(7, 99, pageId, 10, pane, next), leading = true, pane = pane)
        }
        rule.waitUntil(5000) {
            val s = stream.pages.shown.value.singleOrNull()
            s != null && s.instanceId != firstId
        }
        rule.waitForIdle()
        assertTrue("queued hide for A must not hide replacement B", rule.onAllNodes(hasTestTag("page-show")).fetchSemanticsNodes().isEmpty())
        val drained = mutableListOf<String>()
        while (true) {
            val msg = mac.presentReceived.poll() ?: break
            drained += msg
        }
        assertTrue(
            "queued hide from A must not emit hidden:true or appliedSeq:5 under B's offer 10: $drained",
            drained.none { it.contains("\"offer\":10") && (it.contains("\"hidden\":true") || it.contains("\"appliedSeq\":5")) },
        )

        // (b) Real suspended TextController JS callback on A across close + same-UUID reoffer B:
        //     B's real text command AND hide command MUST complete BEFORE A's held JS callback is released,
        //     and releasing A's callback MUST emit zero page.result under B's offer!
        stream.pages.closeFromOrigin(pageId, "closed")
        waitGone("pane-page")
        val controllers = java.util.concurrent.CopyOnWriteArrayList<TextController>()
        val aJsEntered = java.util.concurrent.CountDownLatch(1)
        val heldACallback = java.util.concurrent.atomic.AtomicReference<((String?) -> Unit)?>()
        TextController.onCreated = { tc ->
            controllers += tc
            if (controllers.size == 1) {
                tc.evalJs = { _, expr, deliver ->
                    if (expr.startsWith("agSearch(")) {
                        heldACallback.set(deliver)
                        aJsEntered.countDown()
                    } else deliver(null)
                }
            } else {
                tc.evalJs = { _, expr, deliver ->
                    deliver(if (expr.startsWith("agSearch(")) "[1,2]" else null)
                }
            }
        }
        try {
            send("page.request", """"page":{"page":"$pageId","offer":11,"token":"TXT-1","identity":"log","javascript":false,"navigation":false,"pane":"$pane","source":{"text":{"path":"/n/t.txt"}}}""")
            waitTag("pane-page")
            rule.waitUntil(5000) { controllers.size >= 1 && controllers[0].web != null }
            controllers[0].ready.complete(Unit)
            send("page.command", """"page":{"page":"$pageId","seq":42,"action":"search","query":"line"}""")
            assertTrue("A's real text command should suspend in TextController.js", aJsEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))

            // Close A and re-offer B (offer 12) while A's JS callback is STILL HELD!
            send("page.close", """"page":{"page":"$pageId","reason":"closed"}""")
            send("page.request", """"page":{"page":"$pageId","offer":12,"token":"TXT-2","identity":"log","javascript":false,"navigation":false,"pane":"$pane","source":{"text":{"path":"/n/t.txt"}}}""")
            rule.waitUntil(5000) {
                stream.pages.shown.value.singleOrNull()?.offer == 12 && controllers.size >= 2 && controllers[1].web != null
            }
            controllers[1].ready.complete(Unit)
            mac.presentReceived.clear()

            // B's real text command AND hide command MUST both complete BEFORE A's JS callback is released!
            send("page.command", """"page":{"page":"$pageId","seq":43,"action":"search","query":"fresh"}""")
            mac.awaitPresent { it.contains("page.result") && it.contains("\"seq\":43") && it.contains("\"offer\":12") && it.contains("\"ok\":true") }
            send("page.command", """"page":{"page":"$pageId","seq":44,"action":"hide"}""")
            waitTag("page-show")
            mac.awaitPresent { it.contains("page.state") && it.contains("\"offer\":12") && it.contains("\"appliedSeq\":44") && it.contains("\"hidden\":true") }

            // Now release A's held JS callback -> must NOT emit any page.result for seq 42 or overwrite B!
            rule.runOnUiThread { heldACallback.get()?.invoke("[1,1]") }
            rule.waitForIdle()
            val afterStale = mutableListOf<String>()
            while (true) {
                val msg = mac.presentReceived.poll() ?: break
                afterStale += msg
            }
            assertTrue(
                "stale suspended text result from A must not emit seq 42: $afterStale",
                afterStale.none { it.contains("\"seq\":42") },
            )
        } finally {
            TextController.onCreated = null
        }
    }

    @Test fun reloadingTextPageWithHeldSearchUnblocksSameAdmissionQueueAndIgnoresStaleCallback() {
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        mac.pageFiles["/n/t.txt"] = "text/plain" to "line1\nline2\n".toByteArray()
        mac.pageTokens += "TXT-RELOAD"
        show()

        val controllers = java.util.concurrent.CopyOnWriteArrayList<TextController>()
        val firstWebRef = java.util.concurrent.atomic.AtomicReference<android.webkit.WebView?>()
        val oldSearchEntered = java.util.concurrent.CountDownLatch(1)
        val heldOldCallback = java.util.concurrent.atomic.AtomicReference<((String?) -> Unit)?>()
        TextController.onCreated = { tc ->
            controllers += tc
            tc.evalJs = { webView, expr, deliver ->
                if (expr.startsWith("agSearch(")) {
                    if (webView === firstWebRef.get()) {
                        heldOldCallback.set(deliver)
                        oldSearchEntered.countDown()
                    } else {
                        deliver("[1,2]")
                    }
                } else {
                    deliver(null)
                }
            }
        }
        try {
            send("page.request", """"page":{"page":"$pageId","offer":21,"token":"TXT-RELOAD","identity":"log","javascript":false,"navigation":false,"pane":"$pane","source":{"text":{"path":"/n/t.txt"}}}""")
            waitTag("pane-page")
            rule.waitUntil(5000) { controllers.size == 1 && controllers[0].web != null }
            val ctl = controllers[0]
            val firstWeb = ctl.web!!
            val firstInstanceId = stream.pages.shown.value.single().instanceId
            firstWebRef.set(firstWeb)
            ctl.ready.complete(Unit)

            // Hold a real JS search callback on WebView #1
            send("page.command", """"page":{"page":"$pageId","seq":51,"action":"search","query":"old"}""")
            assertTrue("old search should suspend on WebView #1", oldSearchEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))

            // Press Reload WITHOUT closing or re-offering the page -> replaces only TextPageView/WebView!
            rule.onNodeWithContentDescription(ctx.getString(dev.agdroid.R.string.page_reload)).performClick()
            rule.waitUntil(5000) { ctl.web != null && ctl.web !== firstWeb }
            // Same admission and same TextController kept!
            org.junit.Assert.assertEquals(firstInstanceId, stream.pages.shown.value.single().instanceId)
            org.junit.Assert.assertEquals(1, controllers.size)
            // Old command must settle with reloaded error so queue advances
            mac.awaitPresent { it.contains("page.result") && it.contains("\"seq\":51") && it.contains("\"ok\":false") && it.contains("reloaded") }

            // Mark new WebView ready -> new search AND hide on the SAME admission MUST complete BEFORE old callback releases!
            ctl.ready.complete(Unit)
            mac.presentReceived.clear()
            send("page.command", """"page":{"page":"$pageId","seq":52,"action":"search","query":"fresh"}""")
            mac.awaitPresent { it.contains("page.result") && it.contains("\"seq\":52") && it.contains("\"offer\":21") && it.contains("\"ok\":true") }
            org.junit.Assert.assertEquals("fresh", ctl.state.value.query)
            org.junit.Assert.assertEquals(2, ctl.state.value.matches)

            send("page.command", """"page":{"page":"$pageId","seq":53,"action":"hide"}""")
            waitTag("page-show")
            mac.awaitPresent { it.contains("page.state") && it.contains("\"offer\":21") && it.contains("\"appliedSeq\":53") && it.contains("\"hidden\":true") }

            // Release the stale WebView #1 callback -> must NOT overwrite new search state or emit duplicate seq 51!
            rule.runOnUiThread { heldOldCallback.get()?.invoke("[1,99]") }
            rule.waitForIdle()
            org.junit.Assert.assertEquals("fresh", ctl.state.value.query)
            org.junit.Assert.assertEquals(2, ctl.state.value.matches)
            val afterStale = mutableListOf<String>()
            while (true) {
                val msg = mac.presentReceived.poll() ?: break
                afterStale += msg
            }
            assertTrue("stale WebView #1 callback must not emit seq 51: $afterStale", afterStale.none { it.contains("\"seq\":51") })
        } finally {
            TextController.onCreated = null
        }
    }

    @Test fun admissionClosedBeforeFirstCompositionCleansUpCommandQueue() {
        show()
        // Offer A, send BOTH a text command and a control command to A, and close A synchronously BEFORE PaneOverlay composes A's slot
        val closedCleanupRan = java.util.concurrent.CountDownLatch(1)
        rule.runOnUiThread {
            val pageA = dev.agdroid.core.PresentationPage(pageId, "T-UNCOMPOSED", "ephemeral", dev.agdroid.core.PageSource.Text("/n/a.txt", null), false, true)
            stream.pages.request(dev.agdroid.core.Presentation.Frame.PageRequest(7, 1, pageId, 30, pane, pageA), leading = true, pane = pane)
            val aId = stream.pages.shown.value.single().instanceId
            stream.pages.registerCleanup(aId) { closedCleanupRan.countDown() }
            stream.pages.command(dev.agdroid.core.Presentation.PageCommand(pageId, 87, "search", query = "x"))
            org.junit.Assert.assertEquals("uncomposed admission should have allocated its text queue", 1, stream.pages.activeTextQueueCount())
            stream.pages.command(dev.agdroid.core.Presentation.PageCommand(pageId, 88, "hide"))
            stream.pages.closeFromOrigin(pageId, "closed")
        }
        assertTrue("retirement cleanup must run even when admission closed before first composition",
            closedCleanupRan.await(3, java.util.concurrent.TimeUnit.SECONDS))
        org.junit.Assert.assertEquals("uncomposed closed admission must leave zero leaked text queues", 0, stream.pages.activeTextQueueCount())
        rule.waitForIdle()

        // Re-offer B with the SAME UUID -> B starts visible and unaffected by A's pre-composition queued hide!
        send("page.request", """"page":{"page":"$pageId","offer":31,"token":"T-FRESH","identity":"fresh","javascript":false,"navigation":true,"pane":"$pane","source":{"url":{"_0":"https://example.com/2"}}}""")
        waitTag("pane-page")
        rule.waitForIdle()
        assertTrue("replacement B must remain visible", rule.onAllNodes(hasTestTag("page-show")).fetchSemanticsNodes().isEmpty())
    }

    @Test fun protocolReloadAndHideProceedWhileTextEvaluationIsHeld() {
        mac.pageFiles["/n/t.txt"] = "text/plain" to "line1\nline2\n".toByteArray()
        mac.pageTokens += "TXT-PROTO-RELOAD"
        show()

        val controllers = java.util.concurrent.CopyOnWriteArrayList<TextController>()
        val firstWebRef = java.util.concurrent.atomic.AtomicReference<android.webkit.WebView?>()
        val oldSearchEntered = java.util.concurrent.CountDownLatch(1)
        val heldOldCallback = java.util.concurrent.atomic.AtomicReference<((String?) -> Unit)?>()
        TextController.onCreated = { tc ->
            controllers += tc
            tc.evalJs = { webView, expr, deliver ->
                if (expr.startsWith("agSearch(")) {
                    if (webView === firstWebRef.get()) {
                        heldOldCallback.set(deliver)
                        oldSearchEntered.countDown()
                    } else {
                        deliver("[1,2]")
                    }
                } else {
                    deliver(null)
                }
            }
        }
        try {
            send("page.request", """"page":{"page":"$pageId","offer":41,"token":"TXT-PROTO-RELOAD","identity":"log","javascript":false,"navigation":false,"pane":"$pane","source":{"text":{"path":"/n/t.txt"}}}""")
            waitTag("pane-page")
            rule.waitUntil(5000) { controllers.size == 1 && controllers[0].web != null }
            val ctl = controllers[0]
            val firstWeb = ctl.web!!
            firstWebRef.set(firstWeb)
            ctl.ready.complete(Unit)

            // Hold a real text evaluation in JS on WebView #1
            send("page.command", """"page":{"page":"$pageId","seq":61,"action":"search","query":"stuck"}""")
            assertTrue("text evaluation should suspend in JS", oldSearchEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            mac.presentReceived.clear()

            // Send ACTUAL protocol reloadOriginal AND hide frames WHILE old JS callback is STILL HELD!
            send("page.command", """"page":{"page":"$pageId","seq":62,"action":"reloadOriginal"}""")
            send("page.command", """"page":{"page":"$pageId","seq":63,"action":"hide"}""")

            // Old search failure result + WebView replacement + BOTH control updates MUST complete BEFORE old callback releases!
            rule.waitUntil(5000) { ctl.web != null && ctl.web !== firstWeb }
            waitTag("page-show")
            val got = mutableListOf<String>()
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < deadline &&
                !(got.any { it.contains("page.result") && it.contains("\"seq\":61") && it.contains("reloaded") } &&
                    got.any { it.contains("page.state") && it.contains("\"appliedSeq\":63") && it.contains("\"hidden\":true") })
            ) {
                mac.presentReceived.poll(100, java.util.concurrent.TimeUnit.MILLISECONDS)?.let { got += it }
            }
            assertTrue("old text command must fail with reloaded BEFORE callback releases: $got",
                got.any { it.contains("page.result") && it.contains("\"seq\":61") && it.contains("\"ok\":false") && it.contains("reloaded") })
            assertTrue("protocol reloadOriginal must be acknowledged: $got",
                got.any { it.contains("page.state") && (it.contains("\"appliedSeq\":62") || it.contains("\"appliedSeq\":63")) })
            assertTrue("protocol hide must be applied and acknowledged BEFORE callback releases: $got",
                got.any { it.contains("page.state") && it.contains("\"appliedSeq\":63") && it.contains("\"hidden\":true") })

            // Release old callback -> zero stale state commit or duplicate seq 61
            rule.runOnUiThread { heldOldCallback.get()?.invoke("[1,99]") }
            rule.waitForIdle()
            org.junit.Assert.assertNull("stale callback must not commit old query", ctl.state.value.query)
        } finally {
            TextController.onCreated = null
        }
    }

    @Test fun saturatedTextQueueReportsExplicitOverflowWhileControlsStayOrdered() {
        mac.pageFiles["/n/t.txt"] = "text/plain" to "line1\nline2\n".toByteArray()
        mac.pageTokens += "TXT-OVERFLOW"
        show()
        stream.pages.textQueueCapacity = 2

        val controllers = java.util.concurrent.CopyOnWriteArrayList<TextController>()
        val firstEntered = java.util.concurrent.CountDownLatch(1)
        val heldFirst = java.util.concurrent.atomic.AtomicReference<((String?) -> Unit)?>()
        TextController.onCreated = { tc ->
            controllers += tc
            tc.evalJs = { _, expr, deliver ->
                if (expr.contains("\"hold\"")) {
                    heldFirst.set(deliver)
                    firstEntered.countDown()
                } else {
                    deliver("[1,1]")
                }
            }
        }
        try {
            send("page.request", """"page":{"page":"$pageId","offer":51,"token":"TXT-OVERFLOW","identity":"log","javascript":false,"navigation":false,"pane":"$pane","source":{"text":{"path":"/n/t.txt"}}}""")
            waitTag("pane-page")
            rule.waitUntil(5000) { controllers.size == 1 && controllers[0].web != null }
            controllers[0].ready.complete(Unit)

            // 1. Occupy worker with held text command seq 71
            send("page.command", """"page":{"page":"$pageId","seq":71,"action":"search","query":"hold"}""")
            assertTrue(firstEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            mac.presentReceived.clear()

            // 2. Fill queue capacity (2 slots: seq 72, 73), then send overflow seq 74 + ordered controls hide(75), show(76)!
            send("page.command", """"page":{"page":"$pageId","seq":72,"action":"search","query":"q2"}""")
            send("page.command", """"page":{"page":"$pageId","seq":73,"action":"search","query":"q3"}""")
            send("page.command", """"page":{"page":"$pageId","seq":74,"action":"search","query":"overflow"}""")
            send("page.command", """"page":{"page":"$pageId","seq":75,"action":"hide"}""")
            send("page.command", """"page":{"page":"$pageId","seq":76,"action":"show"}""")

            // Overflow seq 74 gets explicit failure AND controls 75 -> 76 execute in order BEFORE seq 71 finishes!
            val frames = mutableListOf<String>()
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < deadline &&
                !(frames.any { it.contains("\"seq\":74") && it.contains("command queue full") } &&
                    frames.any { it.contains("\"appliedSeq\":76") && it.contains("\"hidden\":false") })
            ) {
                mac.presentReceived.poll(100, java.util.concurrent.TimeUnit.MILLISECONDS)?.let { frames += it }
            }
            assertTrue("overflow text command must receive explicit failure: $frames",
                frames.any { it.contains("page.result") && it.contains("\"seq\":74") && it.contains("\"ok\":false") && it.contains("command queue full") })
            val hideIdx = frames.indexOfFirst { it.contains("\"appliedSeq\":75") && it.contains("\"hidden\":true") }
            val showIdx = frames.indexOfFirst { it.contains("\"appliedSeq\":76") && it.contains("\"hidden\":false") }
            assertTrue("hide(75) must apply before show(76): $frames", hideIdx >= 0 && showIdx > hideIdx)
            assertTrue("final state after hide->show must be visible", rule.onAllNodes(hasTestTag("page-show")).fetchSemanticsNodes().isEmpty())

            // Release seq 71 -> queued 72 and 73 drain cleanly!
            rule.runOnUiThread { heldFirst.get()!!.invoke("[1,1]") }
            mac.awaitPresent { it.contains("page.result") && it.contains("\"seq\":73") && it.contains("\"ok\":true") }
        } finally {
            TextController.onCreated = null
        }
    }

    @Test fun retiredTextWebViewScrollAndLateResumeCannotMutateReplacementState() {
        mac.pageFiles["/n/app.log"] = "text/plain" to "a\nb\nc\n".toByteArray()
        mac.pageTokens += "LOG-GEN"
        show()

        val controllers = java.util.concurrent.CopyOnWriteArrayList<TextController>()
        TextController.onCreated = { tc ->
            controllers += tc
            tc.evalJs = { _, expr, deliver -> deliver(if (expr.startsWith("agSearch(")) "[1,2]" else null) }
        }
        try {
            send("page.request", """"page":{"page":"$pageId","offer":61,"token":"LOG-GEN","identity":"app.log","javascript":false,"navigation":false,"pane":"$pane","source":{"text":{"path":"/n/app.log"}},"textLog":{"follow":true,"tail":100}}""")
            waitTag("pane-page")
            rule.waitUntil(5000) { controllers.size == 1 && controllers[0].web != null }
            val ctl = controllers[0]
            val web1 = ctl.web!!
            val gen1 = ctl.currentWebGen()
            ctl.ready.complete(Unit)
            org.junit.Assert.assertEquals(true, ctl.state.value.following)

            // Replace WebView via protocol reloadOriginal -> new WebView #2 has gen2 > gen1
            send("page.command", """"page":{"page":"$pageId","seq":81,"action":"reloadOriginal"}""")
            rule.waitUntil(5000) { ctl.web != null && ctl.web !== web1 }
            val gen2 = ctl.currentWebGen()
            assertTrue("new WebView must advance generation ($gen1 -> $gen2)", gen2 > gen1)
            ctl.ready.complete(Unit)

            // (a) Stale scrolled(false, gen1) from retired WebView #1 MUST NOT flip WebView #2's following state!
            rule.runOnUiThread { ctl.scrolled(atBottom = false, gen = gen1) }
            rule.waitForIdle()
            org.junit.Assert.assertEquals("stale scrolled(false) from retired WebView #1 must be ignored", true, ctl.state.value.following)

            // Live scrolled(false, gen2) from WebView #2 DOES update following!
            rule.runOnUiThread { ctl.scrolled(atBottom = false, gen = gen2) }
            rule.waitForIdle()
            org.junit.Assert.assertEquals(false, ctl.state.value.following)

            // (b) Late resume gap: callback accepted on gen2, then WebView replaced (detachWeb) BEFORE the coroutine resumes
            //     to commit state -> setIfGen MUST throw TextViewReplaced and leave state untouched!
            val web2 = ctl.web!!
            val delivered = java.util.concurrent.atomic.AtomicReference<((String?) -> Unit)?>()
            ctl.evalJs = { _, expr, deliver ->
                if (expr.contains("\"race\"")) delivered.set(deliver) else deliver("[1,2]")
            }
            val dispatcher = object : kotlinx.coroutines.CoroutineDispatcher() {
                val queued = java.util.ArrayDeque<Runnable>()
                override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) { queued.addLast(block) }
                fun drainAll() { while (queued.isNotEmpty()) queued.pollFirst()?.run() }
            }
            var caughtReplaced = false
            val scope = kotlinx.coroutines.CoroutineScope(dispatcher)
            scope.launch {
                try { ctl.search("race") } catch (_: TextViewReplaced) { caughtReplaced = true }
            }
            dispatcher.drainAll() // suspends inside jsWithGen waiting on `delivered`
            org.junit.Assert.assertNotNull(delivered.get())
            // Deliver result while gen2 is STILL active -> schedules coroutine resume in `dispatcher.queued` (not yet run!)
            delivered.get()!!.invoke("[1,77]")
            // Replace WebView BEFORE the scheduled coroutine resumes!
            ctl.detachWeb(web2)
            // Now resume the coroutine -> post-resume checkGen / setIfGen MUST throw TextViewReplaced with ZERO state commit!
            dispatcher.drainAll()
            assertTrue("late resume after WebView replacement must throw TextViewReplaced", caughtReplaced)
            org.junit.Assert.assertNull("late resume must never commit stale query", ctl.state.value.query)
            org.junit.Assert.assertNull("late resume must never commit stale matches", ctl.state.value.matches)
        } finally {
            TextController.onCreated = null
        }
    }
}
