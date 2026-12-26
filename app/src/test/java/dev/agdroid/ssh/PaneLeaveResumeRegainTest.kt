package dev.agdroid.ssh

import com.termux.terminal.RemotePty
import dev.agdroid.core.AskForm
import dev.agdroid.core.CatalogEndpoint
import dev.agdroid.core.CatalogPane
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Единое время жизни панели против FakeMac: сериализация leave before reclaim, один активный viewer,
 * запрет stale clear, `Live -> Live` regain, `TakenBack`, согласование `asks.only` до attach и независимость
 * [CatalogHub] фоновой службы.
 */
class PaneLeaveResumeRegainTest {
    private val mac = FakeMac()
    private val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
    private val paneId = "11111111-1111-1111-1111-111111111111"
    private val pageId = "6AC1F12D-6865-4A48-9E7D-51A055FFBBC1"
    private val pane = CatalogPane(
        paneId, "agterm-11111111111111111111111111111111",
        CatalogEndpoint("/Applications/agterm.app/Contents/MacOS/zmx", "/Users/me/zmx"),
    )
    private var controller: PaneController? = null
    private var rev = 10

    @After fun tearDown() {
        controller?.close()
        controller?.awaitLifecycleIdle(3_000)
        mac.close()
    }

    private fun connect() = HostConnection.open(
        "127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone),
    )

    private inner class Screen(val c: PaneController) : RemotePty.Sink {
        private val osc = Regex("\u001b]2;zmx-role;([^\u001b]*)\u001b\\\\")
        override fun onBytes(data: ByteArray, count: Int) {
            val chunk = String(data, 0, count, Charsets.UTF_8)
            osc.findAll(chunk).forEach { c.onRoleReport(it.groupValues[1]) }
        }
        override fun onExit(code: Int) {}
    }

    private fun openUnified(
        agent: Boolean = false,
        initiallyPaused: Boolean = false,
        viewerSeq: AtomicInteger = AtomicInteger(0),
        presenceEveryMs: Long = 10_000,
        leaveTimeoutMs: Long = 5_000,
        presentBackoffMs: (Int) -> Long = { 50 },
    ): Pair<PaneController, PresentStream> {
        val stream = PresentStream(::connect, "SESSION-1", paneId, backoffMs = presentBackoffMs)
        val c = PaneController(
            connect = ::connect,
            pane = pane,
            agent = agent,
            openDeadlineMs = 5_000,
            redrawDelayMs = 80,
            presenceEveryMs = presenceEveryMs,
            backoffMs = { 50 },
            stream = stream,
            initiallyPaused = initiallyPaused,
            leaveTimeoutMs = leaveTimeoutMs,
            viewerFactory = { "viewer-${viewerSeq.incrementAndGet()}" },
        )
        controller = c
        c.start(50, 26, Screen(c))
        return c to stream
    }

    private fun sendPresent(kind: String, body: String) {
        mac.presentOut!!("""{"gen":7,"kind":"$kind","rev":${rev++},$body}""")
    }

    private fun waitFor(seconds: Long = 5, what: String, cond: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
        while (System.nanoTime() < end) {
            if (cond()) return
            Thread.sleep(20)
        }
        throw AssertionError("не дождались: $what")
    }

    private fun viewerOf(cmd: String): String =
        Regex("--viewer '\\\\''([^']+)'").find(cmd)!!.groupValues[1]

    @Test fun rapidHomeAndReturnSerializesLeaveBeforeReclaimWithFreshViewer() {
        val closeEntered = CountDownLatch(1)
        val allowCloseFinish = CountDownLatch(1)
        mac.onPresence = { cmd ->
            if (cmd.contains("--close")) {
                closeEntered.countDown()
                allowCloseFinish.await(5, TimeUnit.SECONDS)
            }
        }
        val (c, s) = openUnified()
        waitFor(what = "Live") { c.state.value == PaneController.Phase.Live }
        mac.awaitPresent { it.contains("lead.report") && it.contains(paneId) }
        mac.awaitPresent { it.contains("status.clear") }
        val firstNonce = Regex("'ZMX_MANAGED=([0-9a-f]+)'").find(mac.attaches[0])!!.groupValues[1]
        val firstViewer = c.currentViewer!!
        assertEquals("viewer-1", firstViewer)

        // неотвеченный вопрос: при уходе отзыв лида строго раньше отказа от вопроса
        sendPresent("ask.request", """"ask":{"id":"Q1","owner":7,"offer":2,"title":"Deploy?","buttons":[{"id":"y","label":"Yes"}],"pane":"$paneId"}""")
        runBlocking { withTimeout(5000) { s.ask.first { it?.id == "Q1" } } }

        val invalidated = AtomicInteger()
        c.onInputInvalidated = { invalidated.incrementAndGet() }

        // быстрый Home и немедленный возврат, пока --close старого viewer ещё держится
        c.leaveForBackground()
        assertEquals(1, invalidated.get())
        assertNull(c.currentViewer)
        // ввод немедленно заблокирован
        c.write("z".toByteArray(), 0, 1)
        assertTrue("ожидали вход в --close", closeEntered.await(5, TimeUnit.SECONDS))

        // порядок кадров ухода: lead.report([]) раньше ask.rejected
        val firstFrame = mac.awaitPresent { true }
        val secondFrame = mac.awaitPresent { true }
        assertEquals("""{"gen":7,"kind":"lead.report","rev":0,"lead":{"leaders":[]}}""", firstFrame)
        assertEquals("""{"gen":7,"kind":"ask.rejected","rev":0,"ask":{"id":"Q1","owner":7,"offer":2}}""", secondFrame)

        // запускаем возврат, пока уход ещё не завершился
        c.resume { true }
        // пока уход не закончен, ни нового viewer, ни нового attach не открывается
        assertEquals(1, mac.attaches.size)
        assertEquals(listOf("viewer-1", "viewer-1"), mac.presences.map(::viewerOf))

        // завершаем уход — теперь resume выполняется со свежим viewer и reclaim старого nonce
        allowCloseFinish.countDown()
        waitFor(what = "второй attach") { mac.attaches.size == 2 }
        waitFor(what = "Live снова") { c.state.value == PaneController.Phase.Live }
        assertEquals("viewer-2", c.currentViewer)
        assertNotEquals(firstViewer, c.currentViewer)
        assertFalse("reclaim не делает claim", mac.attaches[1].contains("ZMX_MANAGED_CLAIM"))
        assertTrue("reclaim несёт прошлый nonce", mac.attaches[1].contains("'ZMX_MANAGED_RECLAIM=$firstNonce'"))
        // порядок: --close viewer-1 завершился строго раньше первого presence для viewer-2
        val closeIdx = mac.presences.indexOfFirst { it.contains("--close") && it.contains("viewer-1") }
        val v2Idx = mac.presences.indexOfFirst { it.contains("viewer-2") }
        assertTrue("closeIdx=$closeIdx v2Idx=$v2Idx", closeIdx in 0 until v2Idx)
        assertEquals(null, mac.attachInput.poll(150, TimeUnit.MILLISECONDS))
    }

    @Test fun stalePresenceReplyCannotReenableInputAndOnlyOldViewerIsCleared() {
        val renewalInFlight = CountDownLatch(1)
        val allowRenewalReply = CountDownLatch(1)
        val calls = AtomicInteger()
        mac.onPresence = { cmd ->
            if (!cmd.contains("--close") && calls.incrementAndGet() == 2) {
                renewalInFlight.countDown()
                allowRenewalReply.await(5, TimeUnit.SECONDS)
            }
        }
        val (c, _) = openUnified(presenceEveryMs = 80)
        waitFor(what = "Live") { c.state.value == PaneController.Phase.Live }
        assertTrue(renewalInFlight.await(5, TimeUnit.SECONDS))

        // уходим, пока продление viewer-1 ещё в полёте
        c.leaveForBackground()
        assertFalse(c.presenceOk)
        assertTrue(c.awaitLifecycleIdle(5_000))

        // теперь приходит запоздалый ответ продления viewer-1 — presenceOk не должен стать true
        allowRenewalReply.countDown()
        waitFor(what = "viewer-1 снят") { mac.presences.any { it.contains("--close") && it.contains("viewer-1") } }
        assertFalse(c.presenceOk)
        assertNull(c.currentViewer)

        // возвращаемся: viewer-2 открывается и никогда не снимается старым --close
        c.resume { true }
        waitFor(what = "Live с viewer-2") { c.state.value == PaneController.Phase.Live && c.currentViewer == "viewer-2" }
        assertTrue(mac.presences.none { it.contains("--close") && it.contains("viewer-2") })
    }

    @Test fun takenBackPreservedAcrossBackgroundAndNeverStealsBack() {
        val (c, s) = openUnified()
        waitFor(what = "Live") { c.state.value == PaneController.Phase.Live }
        mac.awaitPresent { it.contains("lead.report") && it.contains(paneId) }
        // открываем страницу поверх панели
        sendPresent("page.request", """"page":{"page":"$pageId","offer":9,"token":"T","identity":"doc.html","javascript":false,"navigation":false,"pane":"$paneId","source":{"url":{"_0":"https://example.com/"}}}""")
        mac.awaitPresent { it.contains("page.state") }
        assertEquals(1, s.pages.shown.value.size)

        // мак забирает панель (TakenBack): страница остаётся на месте, но лидерство отозвано
        mac.attachSendRole!!("follower", 2)
        waitFor(what = "TakenBack") { c.state.value == PaneController.Phase.TakenBack }
        mac.awaitPresent { it.contains("lead.report") && it.contains("\"leaders\":[]") }
        assertEquals(1, s.pages.shown.value.size)

        // уход и возврат на TakenBack не запускают attach и не крадут панель у мака
        c.leaveForBackground()
        assertTrue(c.awaitLifecycleIdle(5_000))
        c.resume { true }
        assertTrue(c.awaitLifecycleIdle(5_000))
        assertEquals(PaneController.Phase.TakenBack, c.state.value)
        assertEquals("не было нового attach на TakenBack", 1, mac.attaches.size)
    }

    @Test fun paneUsedOnMacWhileAwayReclaimsAsFollowerNeverStealingBack() {
        val (c, _) = openUnified()
        waitFor(what = "Live") { c.state.value == PaneController.Phase.Live }
        c.leaveForBackground()
        assertTrue(c.awaitLifecycleIdle(5_000))

        // пока телефон был в фоне, пользователь печатал на маке → zmx отвечает follower на reclaim
        mac.attachRole = "follower"
        c.resume { true }
        waitFor(what = "второй attach") { mac.attaches.size == 2 }
        assertFalse(mac.attaches[1].contains("ZMX_MANAGED_CLAIM"))
        assertTrue(mac.attaches[1].contains("ZMX_MANAGED_RECLAIM="))
        waitFor(what = "TakenBack") { c.state.value == PaneController.Phase.TakenBack }
    }

    @Test fun liveToLiveHigherGenRegainResyncsAsksKeepsPagesAndSkipsCtrlL() {
        val redraws = AtomicInteger()
        val invalidated = AtomicInteger()
        val (c, s) = openUnified(agent = true)
        c.onRedraw = { redraws.incrementAndGet() }
        c.onInputInvalidated = { invalidated.incrementAndGet() }

        waitFor(what = "Live") { c.state.value == PaneController.Phase.Live }
        mac.awaitPresent { it.contains("lead.report") && it.contains(paneId) }
        mac.awaitPresent { it.contains("status.clear") }
        // первый Ctrl+L агенту при входе
        assertEquals(0x0c, mac.attachInput.poll(3, TimeUnit.SECONDS))
        assertEquals(1, redraws.get())

        // страница и неотвеченный вопрос
        sendPresent("page.request", """"page":{"page":"$pageId","offer":9,"token":"T","identity":"app.html","javascript":false,"navigation":false,"pane":"$paneId","source":{"url":{"_0":"https://example.com/"}}}""")
        mac.awaitPresent { it.contains("page.state") }
        sendPresent("ask.request", """"ask":{"id":"A1","owner":7,"offer":3,"title":"Approve?","buttons":[{"id":"ok","label":"OK"}],"pane":"$paneId"}""")
        runBlocking { withTimeout(5000) { s.ask.first { it?.id == "A1" } } }

        // Live -> Live regain с большей generation
        mac.attachSendRole!!("leader", 5)
        waitFor(what = "regainCount=1") { c.regainCount.value == 1 }
        assertEquals(PaneController.Phase.Live, c.state.value)
        assertEquals(1, invalidated.get())
        assertEquals("""{"gen":7,"kind":"lead.report","rev":0,"lead":{"leaders":[]}}""", mac.awaitPresent { true })
        assertEquals("""{"gen":7,"kind":"ask.rejected","rev":0,"ask":{"id":"A1","owner":7,"offer":3}}""", mac.awaitPresent { true })
        assertEquals("""{"gen":7,"kind":"lead.report","rev":0,"lead":{"leaders":["$paneId"]}}""", mac.awaitPresent { true })
        assertEquals("страница пережила regain", 1, s.pages.shown.value.size)

        // второй Ctrl+L не отправляется
        assertEquals(null, mac.attachInput.poll(250, TimeUnit.MILLISECONDS))
        assertEquals(1, redraws.get())

        // уже отвеченный вопрос при повторном regain не отклоняется
        sendPresent("ask.request", """"ask":{"id":"A2","owner":7,"offer":4,"title":"Done?","buttons":[{"id":"ok","label":"OK"}],"pane":"$paneId"}""")
        val a2 = runBlocking { withTimeout(5000) { s.ask.first { it?.id == "A2" }!! } }
        s.answer(a2, AskForm.Answer("ok"))
        mac.awaitPresent { it.contains("ask.resolve") }
        mac.attachSendRole!!("leader", 9)
        waitFor(what = "regainCount=2") { c.regainCount.value == 2 }
        assertEquals("""{"gen":7,"kind":"lead.report","rev":0,"lead":{"leaders":[]}}""", mac.awaitPresent { true })
        assertEquals("""{"gen":7,"kind":"lead.report","rev":0,"lead":{"leaders":["$paneId"]}}""", mac.awaitPresent { true })
        assertEquals(1, s.pages.shown.value.size)
        assertEquals(1, redraws.get())
    }

    @Test fun asksOnlyAgreementBlocksAttachAndSurfacesNeedsUpdate() {
        mac.presentHello = """{"gen":7,"hello":{"kinds":["lead.report"],"mode":"mirror","version":1},"kind":"hello","rev":0}"""
        val (c, s) = openUnified()
        waitFor(what = "NeedsUpdate") { c.state.value == PaneController.Phase.NeedsUpdate }
        assertEquals(PresentStream.Link.NEEDS_UPDATE, s.link.value)
        assertTrue("старый мак без asks.only не должен получать attach", mac.attaches.isEmpty())
    }

    @Test fun initiallyPausedNeverClaimsBehindLockUntilResumed() {
        val (c, _) = openUnified(initiallyPaused = true)
        assertTrue(c.awaitLifecycleIdle(3_000))
        assertTrue(mac.attaches.isEmpty())
        assertTrue(mac.presences.isEmpty())
        assertEquals(0, mac.presents.get())

        // resume при canReclaim == false не захватывает панель
        c.resume { false }
        assertTrue(c.awaitLifecycleIdle(3_000))
        assertTrue(mac.attaches.isEmpty())

        // разблокировали — панель открылась с захватом и свежим viewer
        c.resume { true }
        waitFor(what = "Live") { c.state.value == PaneController.Phase.Live }
        assertEquals(1, mac.attaches.size)
        assertTrue(mac.attaches[0].contains("'ZMX_MANAGED_CLAIM=1'"))
        assertEquals("viewer-1", c.currentViewer)
    }

    @Test fun watchServiceCatalogHubRefStaysLiveAcrossUiReleaseAndPaneLeave() {
        val hub = CatalogHub()
        val key = "me@127.0.0.1:${mac.port}|${mac.hostKeyLine}"
        val watch = HostWatch(
            connect = ::connect,
            acquire = { hub.acquire(key, ::connect) },
            release = { hub.release(key, it) },
            onAlert = {},
            awayEveryMs = 60_000,
        )
        watch.start()
        try {
            val uiStream = hub.acquire(key, ::connect)
            waitFor(what = "каталог Live") { watch.stream?.state?.value?.status == CatalogStream.Status.Live }
            val (c, _) = openUnified()
            waitFor(what = "панель Live") { c.state.value == PaneController.Phase.Live }
            // UI ушёл в фон и отпустил свою ссылку на CatalogHub
            c.leaveForBackground()
            assertTrue(c.awaitLifecycleIdle(5_000))
            hub.release(key, uiStream)
            // ссылка WatchService осталась живой и поток каталога не закрыт
            assertEquals(CatalogStream.Status.Live, watch.stream?.state?.value?.status)
            assertEquals(1, mac.subscribes.get())
        } finally {
            watch.stop()
        }
    }

    @Test fun hungViewerCloseTimesOutBoundedlyAndDoesNotBlockReclaim() {
        val releaseHungClose = CountDownLatch(1)
        mac.onPresence = { cmd ->
            // зависший --close без EOF не должен вечно держать очередь lifecycle и блокировать resume
            if (cmd.contains("--close")) releaseHungClose.await(30, TimeUnit.SECONDS)
        }
        try {
            val (c, _) = openUnified(leaveTimeoutMs = 250)
            waitFor(what = "Live") { c.state.value == PaneController.Phase.Live }
            c.leaveForBackground()
            c.resume { true }
            waitFor(seconds = 5, what = "Live снова после bounded таймаута --close") {
                c.state.value == PaneController.Phase.Live && c.currentViewer == "viewer-2"
            }
            assertEquals(2, mac.attaches.size)
        } finally {
            releaseHungClose.countDown()
        }
    }

    @Test fun attachDropWhilePresentationReconnectingDoesNotStrandTerminal() {
        val (c, s) = openUnified(presentBackoffMs = { 300 })
        waitFor(what = "Live") { c.state.value == PaneController.Phase.Live }
        // рвём сначала презентацию (она уходит в CONNECTING на 300 мс), затем сразу attach (backoff 50 мс)
        mac.presentDrop!!()
        waitFor(what = "PresentStream CONNECTING") { s.link.value == PresentStream.Link.CONNECTING }
        mac.attachDrop!!()
        // attach-retry просыпается раньше, чем PresentStream снова стал LIVE, и не должен застрять в Reconnecting
        waitFor(seconds = 5, what = "второй attach после возврата PresentStream в LIVE") {
            mac.attaches.size == 2 && c.state.value == PaneController.Phase.Live
        }
        assertTrue(mac.attaches[1].contains("ZMX_MANAGED_RECLAIM="))
    }

    @Test fun leaveForBackgroundDoesNotBlockOnStalledConnectionSetup() {
        val stalled = CountDownLatch(1)
        val allowConnect = CountDownLatch(1)
        val calls = AtomicInteger()
        val stream = PresentStream(::connect, "SESSION-1", paneId, backoffMs = { 50 })
        val c = PaneController(
            connect = {
                if (calls.incrementAndGet() == 1) {
                    stalled.countDown()
                    allowConnect.await(5, TimeUnit.SECONDS)
                }
                connect()
            },
            pane = pane,
            agent = false,
            openDeadlineMs = 5_000,
            stream = stream,
        )
        controller = c
        c.start(50, 26, Screen(c))
        assertTrue(stalled.await(5, TimeUnit.SECONDS))
        try {
            val t0 = System.nanoTime()
            c.leaveForBackground()
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
            assertTrue("leaveForBackground не должен ждать сетевой connect(): ${elapsedMs}ms", elapsedMs < 200)
        } finally {
            allowConnect.countDown()
        }
    }

    @Test fun attachDropWithdrawsLeadAndRefusesUnansweredAskOnLivePresentationStream() {
        val (c, s) = openUnified()
        waitFor(what = "Live") { c.state.value == PaneController.Phase.Live }
        mac.awaitPresent { it.contains("lead.report") && it.contains(paneId) }
        mac.awaitPresent { it.contains("status.clear") }
        sendPresent("ask.request", """"ask":{"id":"D1","owner":7,"offer":4,"title":"Drop?","buttons":[{"id":"y","label":"Yes"}],"pane":"$paneId"}""")
        runBlocking { withTimeout(5000) { s.ask.first { it?.id == "D1" } } }

        // рвём ТОЛЬКО attach (поток презентации остаётся живым): лидерство отзывается, неотвеченный вопрос отклоняется
        mac.attachDrop!!()
        assertEquals("""{"gen":7,"kind":"lead.report","rev":0,"lead":{"leaders":[]}}""", mac.awaitPresent { true })
        assertEquals("""{"gen":7,"kind":"ask.rejected","rev":0,"ask":{"id":"D1","owner":7,"offer":4}}""", mac.awaitPresent { true })
        // после reclaim и получения leader лидерство сообщается снова
        waitFor(what = "второй attach Live") { mac.attaches.size == 2 && c.state.value == PaneController.Phase.Live }
        assertEquals("""{"gen":7,"kind":"lead.report","rev":0,"lead":{"leaders":["$paneId"]}}""", mac.awaitPresent { true })
    }

    @Test fun pauseDuringPresenceRenewalDefersAttachUntilNextResume() {
        val inPresence = CountDownLatch(1)
        val allowPresence = CountDownLatch(1)
        val calls = AtomicInteger()
        mac.onPresence = { cmd ->
            if (!cmd.contains("--close") && calls.incrementAndGet() == 2) {
                inPresence.countDown()
                allowPresence.await(5, TimeUnit.SECONDS)
            }
        }
        val (c, _) = openUnified()
        waitFor(what = "Live") { c.state.value == PaneController.Phase.Live }
        c.leaveForBackground()
        assertTrue(c.awaitLifecycleIdle(5_000))

        val allowed = java.util.concurrent.atomic.AtomicBoolean(true)
        c.resume { allowed.get() }
        assertTrue(inPresence.await(5, TimeUnit.SECONDS))
        // имитируем ON_PAUSE во время renewPresence
        allowed.set(false)
        allowPresence.countDown()
        assertTrue(c.awaitLifecycleIdle(5_000))
        assertEquals("не должно быть attach после ON_PAUSE", 1, mac.attaches.size)
        // аренда viewer-2, взятая до ON_PAUSE, снята немедленно и не утекла
        assertNull(c.currentViewer)
        assertTrue("viewer-2 должен быть снят при паузе", mac.presences.any { it.contains("--close") && it.contains("viewer-2") })

        // следующий ON_RESUME: панель нормально возвращается с reclaim и свежим viewer-3
        allowed.set(true)
        c.resume { allowed.get() }
        waitFor(what = "второй attach после следующего resume") { mac.attaches.size == 2 && c.state.value == PaneController.Phase.Live }
        assertEquals("viewer-3", c.currentViewer)
        assertTrue(mac.attaches[1].contains("ZMX_MANAGED_RECLAIM="))
    }

    @Test fun staleAttachTokenCannotWithdrawNewerAttachLead() {
        val s = PresentStream(::connect, "SESSION-1", paneId, backoffMs = { 50 })
        s.start()
        try {
            runBlocking { withTimeout(5000) { s.link.first { it == PresentStream.Link.LIVE } } }
            mac.awaitPresent { it.contains("lead.report") && it.contains("\"leaders\":[]") }
            // новый attach (token=3) получил лидерство
            s.setLeading(true, token = 3)
            mac.awaitPresent { it.contains("lead.report") && it.contains(paneId) }
            mac.awaitPresent { it.contains("status.clear") }
            sendPresent("ask.request", """"ask":{"id":"N1","owner":7,"offer":1,"title":"Keep?","buttons":[{"id":"y"}]}""")
            runBlocking { withTimeout(5000) { s.ask.first { it?.id == "N1" } } }
            // запоздалый старый читатель (token=1) пытается отозвать лидерство — игнорируется
            s.setLeading(false, token = 1)
            assertEquals(null, mac.presentReceived.poll(200, TimeUnit.MILLISECONDS))
            assertEquals("N1", s.ask.value?.id)
        } finally {
            s.leave(permanent = true)
        }
    }

    @Test fun wedgedChannelOpenAbortsTransportAndPauseStillClearsViewerLease() {
        val inOpen = CountDownLatch(1)
        val aborted = CountDownLatch(1)
        val openCalls = AtomicInteger()
        fun wrappingConnect(): HostConnection {
            val real = connect()
            val connNum = openCalls.incrementAndGet()
            return HostConnection.withTransport(object : HostConnection.Transport {
                override fun run(command: String, stdin: String?, timeoutMs: Long) = real.run(command, stdin, timeoutMs)
                override fun open(command: String, pty: HostConnection.Pty?, cancelled: () -> Boolean): HostConnection.Channel {
                    if (connNum == 2 && command.contains("attach")) {
                        inOpen.countDown()
                        aborted.await(5, TimeUnit.SECONDS)
                        throw java.io.IOException("aborted")
                    }
                    return real.open(command, pty, cancelled)
                }
                override fun tunnel(host: String, port: Int) = real.tunnel(host, port)
                override fun abort() {
                    aborted.countDown()
                    real.close()
                }
                override fun close() = real.close()
            })
        }
        val viewers = AtomicInteger()
        val s = PresentStream(::connect, "SESSION-1", paneId, backoffMs = { 50 })
        val c = PaneController(
            connect = ::wrappingConnect,
            pane = pane,
            agent = false,
            openDeadlineMs = 400,
            leaveTimeoutMs = 400,
            stream = s,
            viewerFactory = { "viewer-${viewers.incrementAndGet()}" },
        )
        controller = c
        c.start(50, 26, Screen(c))
        waitFor(what = "первый attach Live") { c.state.value == PaneController.Phase.Live }
        c.leaveForBackground()
        assertTrue(c.awaitLifecycleIdle(5_000))

        // при возврате open() зависает (например, на rekey), и тут приходит ON_PAUSE (canReclaim=false)
        val allowed = java.util.concurrent.atomic.AtomicBoolean(true)
        c.resume { allowed.get() }
        assertTrue("второй attach open должен начаться", inOpen.await(5, TimeUnit.SECONDS))
        allowed.set(false)
        assertTrue("зависший attach должен оборваться через abort()", aborted.await(5, TimeUnit.SECONDS))
        assertTrue(c.awaitLifecycleIdle(5_000))
        // даже после обрыва зависшего соединения аренда viewer-2 снята запасным соединением
        assertNull(c.currentViewer)
        assertTrue("viewer-2 должен быть снят --close", mac.presences.any { it.contains("--close") && it.contains("viewer-2") })
    }

    @Test fun wedgedPageServeDoesNotBlockLeaveAndAbortsPagesConnection() {
        val inPageOpen = CountDownLatch(1)
        val pageAborted = CountDownLatch(1)
        val streamConns = AtomicInteger()
        fun pageBlockingConnect(): HostConnection {
            val real = connect()
            val n = streamConns.incrementAndGet()
            return HostConnection.withTransport(object : HostConnection.Transport {
                override fun run(command: String, stdin: String?, timeoutMs: Long) = real.run(command, stdin, timeoutMs)
                override fun open(command: String, pty: HostConnection.Pty?, cancelled: () -> Boolean): HostConnection.Channel {
                    if (n >= 2 && command.contains("page-serve")) {
                        inPageOpen.countDown()
                        pageAborted.await(5, TimeUnit.SECONDS)
                        throw java.io.IOException("page conn aborted")
                    }
                    return real.open(command, pty, cancelled)
                }
                override fun tunnel(host: String, port: Int) = real.tunnel(host, port)
                override fun abort() {
                    if (n >= 2) pageAborted.countDown()
                    real.close()
                }
                override fun close() {
                    if (n >= 2) pageAborted.await(5, TimeUnit.SECONDS) // имитируем зависший монитор sshlib
                    real.close()
                }
            })
        }
        val s = PresentStream(::pageBlockingConnect, "SESSION-1", paneId, backoffMs = { 50 })
        s.start()
        try {
            runBlocking { withTimeout(5000) { s.link.first { it == PresentStream.Link.LIVE } } }
            mac.awaitPresent { it.contains("lead.report") }
            s.setLeading(true, token = 1)
            mac.awaitPresent { it.contains("lead.report") && it.contains(paneId) }
            sendPresent(
                "page.request",
                """"page":{"page":"$pageId","offer":1,"token":"tok1","identity":"doc.html","javascript":false,"navigation":false,"pane":"$paneId","source":{"file":{"path":"/tmp/doc.html"}}}""",
            )
            assertTrue("page-serve должен начаться", inPageOpen.await(5, TimeUnit.SECONDS))
            val t0 = System.nanoTime()
            s.leave(permanent = false, timeoutMs = 250)
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
            assertTrue("leave() не должен зависать на page-serve: ${elapsedMs}ms", elapsedMs < 1_500)
            assertTrue("страницы должны быть сняты сразу", s.pages.shown.value.isEmpty())
            assertTrue("зависшее соединение страниц должно быть разорвано abort()", pageAborted.await(5, TimeUnit.SECONDS))
        } finally {
            s.leave(permanent = true, timeoutMs = 250)
        }
    }

    @Test fun stalledAttachCloseAbortsAndStillClearsViewerViaFallback() {
        val closeStarted = CountDownLatch(1)
        val aborted = CountDownLatch(1)
        val connSeq = AtomicInteger()
        fun stallCloseConnect(): HostConnection {
            val real = connect()
            val n = connSeq.incrementAndGet()
            return HostConnection.withTransport(object : HostConnection.Transport {
                override fun run(command: String, stdin: String?, timeoutMs: Long) = real.run(command, stdin, timeoutMs)
                override fun open(command: String, pty: HostConnection.Pty?, cancelled: () -> Boolean): HostConnection.Channel {
                    val ch = real.open(command, pty, cancelled)
                    if (n == 1 && command.contains("attach")) {
                        return object : HostConnection.Channel by ch {
                            override fun close() {
                                closeStarted.countDown()
                                aborted.await(5, TimeUnit.SECONDS)
                                ch.close()
                            }
                        }
                    }
                    return ch
                }
                override fun tunnel(host: String, port: Int) = real.tunnel(host, port)
                override fun abort() {
                    if (n == 1) aborted.countDown()
                    real.close()
                }
                override fun close() = real.close()
            })
        }
        val viewers = AtomicInteger()
        val s = PresentStream(::connect, "SESSION-1", paneId, backoffMs = { 50 })
        val c = PaneController(
            connect = ::stallCloseConnect,
            pane = pane,
            agent = false,
            openDeadlineMs = 5_000,
            leaveTimeoutMs = 250,
            stream = s,
            viewerFactory = { "viewer-${viewers.incrementAndGet()}" },
        )
        controller = c
        c.start(50, 26, Screen(c))
        waitFor(what = "Live") { c.state.value == PaneController.Phase.Live }

        c.leaveForBackground()
        assertTrue("attach close должен начаться", closeStarted.await(5, TimeUnit.SECONDS))
        assertTrue("зависший attach close должен вызвать abort()", aborted.await(5, TimeUnit.SECONDS))
        assertTrue("очередь lifecycle не должна зависнуть", c.awaitLifecycleIdle(5_000))
        // даже после обрыва первого соединения viewer-1 снят через запасное соединение
        assertTrue("viewer-1 должен быть снят --close", mac.presences.any { it.contains("--close") && it.contains("viewer-1") })
    }
}
