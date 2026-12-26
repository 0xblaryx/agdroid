package dev.agdroid.ssh

import com.termux.terminal.RemotePty
import dev.agdroid.core.CatalogEndpoint
import dev.agdroid.core.CatalogLookup
import dev.agdroid.core.CatalogPane
import dev.agdroid.core.CatalogSession
import dev.agdroid.core.InputGate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Интеграция живого наблюдения терминала против настоящего sshd ([FakeMac]):
 * свежий [CatalogStream.lookupFresh], блокировка ввода, защита от attach к чужому демону,
 * [PaneController.Phase.Unknown] vs [PaneController.Phase.Gone] и не-захватывающий переход к соседке.
 */
class PaneLiveObservationTest {
    private val mac = FakeMac()
    private val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
    private val ep = CatalogEndpoint("/Applications/agterm.app/Contents/MacOS/zmx", "/Users/me/zmx")
    private val epMoved = CatalogEndpoint("/opt/moved/zmx", "/Users/me/zmx")
    private val p1 = CatalogPane("11111111-1111-1111-1111-111111111111", "agterm-11111111111111111111111111111111", ep)
    private val p2 = CatalogPane("22222222-2222-2222-2222-222222222222", "agterm-22222222222222222222222222222222", ep)
    private val p3 = CatalogPane("33333333-3333-3333-3333-333333333333", "agterm-33333333333333333333333333333333", ep)
    private val controllers = mutableListOf<PaneController>()
    private val streams = mutableListOf<CatalogStream>()

    @After fun tearDown() {
        controllers.forEach { it.close() }
        streams.forEach { it.stop() }
        Thread.sleep(150)
        mac.close()
    }

    private fun connect() = HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))

    private fun waitFor(seconds: Long = 5, what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + seconds * 1000
        while (System.currentTimeMillis() < end) { if (cond()) return; Thread.sleep(25) }
        throw AssertionError("не дождались: $what")
    }

    private class Sink(val c: PaneController) : RemotePty.Sink {
        val exits = CopyOnWriteArrayList<Int>()
        private val osc = Regex("\u001b]2;zmx-role;([^\u001b]*)\u001b\\\\")
        override fun onBytes(data: ByteArray, count: Int) {
            osc.findAll(String(data, 0, count, Charsets.UTF_8)).forEach { c.onRoleReport(it.groupValues[1]) }
        }
        override fun onExit(code: Int) { exits += code }
    }

    private fun open(
        pane: CatalogPane = p1,
        initialClaim: Boolean = true,
        siblings: Set<String> = emptySet(),
        lookupFresh: (() -> CatalogLookup)? = null,
        onFallbackSibling: ((CatalogPane) -> Unit)? = null,
    ): Pair<PaneController, Sink> {
        val c = PaneController(
            connect = ::connect,
            pane = pane,
            agent = false,
            redrawDelayMs = 50,
            backoffMs = { 80 },
            initialClaim = initialClaim,
            initialSiblings = siblings,
            lookupFresh = lookupFresh,
            onFallbackSibling = onFallbackSibling,
            closeRedrawDelayMs = 0,
        )
        controllers += c
        val sink = Sink(c)
        c.start(60, 24, sink)
        return c to sink
    }

    @Test fun heldAndSnoozedGateInputImmediatelyAndReopenWhenCleared() {
        val (c, _) = open()
        waitFor(what = "Live") { c.state.value == PaneController.Phase.Live }
        val base = CatalogSession("S1", "work", primary = p1.identity, panes = listOf(p1, p2))

        c.observeCatalog(CatalogLookup.Found(base.copy(panes = listOf(p1.copy(held = true), p2))))
        assertEquals(InputGate.HELD, c.inputGate.value)
        c.write("a".toByteArray(), 0, 1)
        assertNull(mac.attachInput.poll(250, TimeUnit.MILLISECONDS))

        c.observeCatalog(CatalogLookup.Found(base, snoozeHeld = true))
        assertEquals(InputGate.SNOOZED, c.inputGate.value)
        c.write("b".toByteArray(), 0, 1)
        assertNull(mac.attachInput.poll(250, TimeUnit.MILLISECONDS))

        c.observeCatalog(CatalogLookup.Found(base, snoozeHeld = false))
        assertEquals(InputGate.OPEN, c.inputGate.value)
        c.write("c".toByteArray(), 0, 1)
        assertEquals('c'.code, mac.attachInput.poll(3, TimeUnit.SECONDS))
        assertEquals(1, mac.attaches.size)
    }

    @Test fun daemonChangeGatesInputAndNeverAttachesToWrongDaemon() {
        val nextLookup = AtomicReference<CatalogLookup>(CatalogLookup.Found(CatalogSession("S1", "work", primary = p1.identity, panes = listOf(p1.copy(daemon = p2.daemon)))))
        val (c, _) = open(lookupFresh = { nextLookup.get() })
        waitFor(what = "Live") { c.state.value == PaneController.Phase.Live }

        c.observeCatalog(nextLookup.get())
        assertEquals(InputGate.DAEMON_CHANGED, c.inputGate.value)
        c.write("x".toByteArray(), 0, 1)
        assertNull(mac.attachInput.poll(250, TimeUnit.MILLISECONDS))

        // даже при обрыве связи (без exit) не переподключается ни к старому, ни к новому демону
        mac.attachDrop!!()
        waitFor(what = "Gone") { c.state.value is PaneController.Phase.Gone }
        assertEquals(1, mac.attaches.size)
        // и takeBack тоже не открывает чужой демон
        c.takeBack()
        Thread.sleep(150)
        assertEquals(1, mac.attaches.size)
    }

    @Test fun endpointMoveOnSameDaemonKeepsPtyAndUsesNewPathOnReattach() {
        val moved = p1.copy(endpoint = epMoved)
        val lookup = AtomicReference<CatalogLookup>(CatalogLookup.Found(CatalogSession("S1", "work", primary = p1.identity, panes = listOf(moved))))
        val (c, _) = open(lookupFresh = { lookup.get() })
        waitFor(what = "Live") { c.state.value == PaneController.Phase.Live }

        c.observeCatalog(lookup.get())
        assertEquals(InputGate.OPEN, c.inputGate.value)
        assertEquals(1, mac.attaches.size)

        mac.attachExit!!(0)
        waitFor(what = "второй attach по новому пути") { mac.attaches.size == 2 }
        assertTrue(mac.attaches[1].contains("/opt/moved/zmx"))
        assertFalse(mac.attaches[1].contains("ZMX_MANAGED_CLAIM"))
    }

    @Test fun exitWithUnknownCatalogWaitsForRetryAndResolvesToLiveOrGone() {
        val lookup = AtomicReference<CatalogLookup>(CatalogLookup.Unknown)
        val (c, sink) = open(lookupFresh = { lookup.get() })
        waitFor(what = "Live") { c.state.value == PaneController.Phase.Live }

        mac.attachExit!!(0)
        waitFor(what = "Unknown") { c.state.value == PaneController.Phase.Unknown }
        assertTrue("не объявляем Gone пока Unknown", sink.exits.isEmpty())

        // повтор при подтверждённой живой панели переподключается без claim
        lookup.set(CatalogLookup.Found(CatalogSession("S1", "work", primary = p1.identity, panes = listOf(p1))))
        c.retry()
        waitFor(what = "второй attach") { mac.attaches.size == 2 }
        waitFor(what = "Live снова") { c.state.value == PaneController.Phase.Live }
        assertFalse(mac.attaches[1].contains("ZMX_MANAGED_CLAIM"))

        // повторный выход при подтверждённом Missing → Gone
        lookup.set(CatalogLookup.Missing)
        mac.attachExit!!(0)
        waitFor(what = "Gone") { c.state.value is PaneController.Phase.Gone }
        assertTrue(sink.exits.isNotEmpty())
    }

    @Test fun unsplitFallsBackToOriginalSiblingWithoutAutoClaimAndRejectsNonSibling() {
        val fallback = AtomicReference<CatalogPane?>(null)
        val lookup = AtomicReference<CatalogLookup>(CatalogLookup.Found(CatalogSession("S1", "work", primary = p1.identity, panes = listOf(p1))))
        val (c, _) = open(pane = p2, siblings = setOf(p1.identity), lookupFresh = { lookup.get() }, onFallbackSibling = { fallback.set(it) })
        waitFor(what = "Live на P2") { c.state.value == PaneController.Phase.Live }

        mac.attachExit!!(0)
        waitFor(what = "переход к P1") { fallback.get() == p1 }

        // подключаем P1 без захвата лидерства: мак остаётся лидером (TakenBack)
        mac.attachRole = "follower"
        val (sibController, _) = open(pane = p1, initialClaim = false)
        waitFor(what = "TakenBack на P1") { sibController.state.value == PaneController.Phase.TakenBack }
        assertFalse(mac.attaches.last().contains("ZMX_MANAGED_CLAIM"))

        // если вместо P2 появилась панель P3, не бывшая соседкой — Gone, без перехода
        val fallback2 = AtomicReference<CatalogPane?>(null)
        mac.attachRole = "leader"
        val (c2, _) = open(
            pane = p2,
            siblings = setOf(p1.identity),
            lookupFresh = { CatalogLookup.Found(CatalogSession("S1", "work", primary = p3.identity, panes = listOf(p3))) },
            onFallbackSibling = { fallback2.set(it) },
        )
        waitFor(what = "Live на втором P2") { c2.state.value == PaneController.Phase.Live }
        mac.attachExit!!(0)
        waitFor(what = "Gone при замене не-соседкой") { c2.state.value is PaneController.Phase.Gone }
        assertNull(fallback2.get())
    }

    @Test fun catalogStreamLookupFreshDistinguishesFoundMissingAndOfflineUnknown() {
        val win = "7AD05211-9E89-434B-BA33-41F431BE096D"
        val sessionId = "38B510D1-2C4F-4686-8AA0-72052852E8B9"
        val stream = CatalogStream(::connect, backoffMs = { 500 })
        streams += stream
        stream.start()
        waitFor(what = "Live catalog") { stream.state.value.status == CatalogStream.Status.Live && stream.state.value.fresh }

        val found = stream.lookupFresh(sessionId, win, timeoutMs = 3_000)
        assertTrue("ожидали Found, получили $found", found is CatalogLookup.Found && found.session.id == sessionId)

        // следующий refresh возвращает пустой снимок окна → Missing
        mac.catalogWindowReply = {
            listOf(
                """{"frame":{"hello":{"epoch":"e-empty","version":1},"kind":"hello"},"kind":"catalog.window","window":"$win"}""",
                """{"frame":{"kind":"snapshot","snapshot":{"epoch":"e-empty","rev":1,"catalogID":"$win","workspaces":[]}},"kind":"catalog.window","window":"$win"}""",
            )
        }
        assertEquals(CatalogLookup.Missing, stream.lookupFresh(sessionId, win, timeoutMs = 3_000))

        // отказ окна (временный, без final:true) → Unknown, а когда окно снова доступно — Retry восстанавливается на том же потоке
        mac.windowRefusal = "window is busy"
        assertEquals(CatalogLookup.Unknown, stream.lookupFresh(sessionId, win, timeoutMs = 3_000))
        mac.windowRefusal = null
        mac.catalogWindowReply = null
        val recovered = stream.lookupFresh(sessionId, win, timeoutMs = 3_000)
        assertTrue("временный отказ должен восстанавливаться по Retry: $recovered", recovered is CatalogLookup.Found && recovered.session.id == sessionId)

        // пропуск ревизии сразу сбрасывает свежесть окна в State, не дожидаясь нового снапшота
        mac.catalogWindowReply = { emptyList() } // не отвечать на refresh после пропуска
        mac.catalogOut!!("""{"frame":{"epoch":"D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity","kind":"recent.changed","rev":99},"kind":"catalog.window","window":"$win"}""")
        waitFor(what = "окно помечено несвежим") { win !in stream.state.value.freshWindows }
        assertEquals(CatalogLookup.Unknown, stream.state.value.lookup(sessionId, win))

        // остановленный поток → Unknown
        stream.stop()
        assertEquals(CatalogLookup.Unknown, stream.lookupFresh(sessionId, win, timeoutMs = 500))
    }

    @Test fun replacementSiblingAddedAfterAttachStartIsNeverUsedForFallback() {
        val fallback = AtomicReference<CatalogPane?>(null)
        // при старте attach на P1 исходная соседка — только P2
        val (c, _) = open(
            pane = p1,
            siblings = setOf(p2.identity),
            lookupFresh = { CatalogLookup.Found(CatalogSession("S1", "work", primary = p3.identity, panes = listOf(p3))) },
            onFallbackSibling = { fallback.set(it) },
        )
        waitFor(what = "Live на P1") { c.state.value == PaneController.Phase.Live }
        // пока P1 подключена, мак заменяет P2 на P3 — attachSiblings текущего attach НЕ переписываются
        c.observeCatalog(CatalogLookup.Found(CatalogSession("S1", "work", primary = p1.identity, panes = listOf(p1, p3))))
        // теперь P1 завершается и остаётся только P3 → Gone (P3 не была соседкой при старте attach)
        mac.attachExit!!(0)
        waitFor(what = "Gone вместо перехода к P3") { c.state.value is PaneController.Phase.Gone }
        assertNull(fallback.get())
    }

    @Test fun pendingReconnectBackoffCannotUndoConfirmedGone() {
        val c = PaneController(
            connect = ::connect,
            pane = p1,
            agent = false,
            redrawDelayMs = 50,
            backoffMs = { 400 },
            closeRedrawDelayMs = 0,
        )
        controllers += c
        val sink = Sink(c)
        c.start(60, 24, sink)
        waitFor(what = "Live") { c.state.value == PaneController.Phase.Live }

        // обрыв переводит в backoff-сон retryAfterDrop
        mac.attachDrop!!()
        waitFor(what = "Reconnecting") { c.state.value is PaneController.Phase.Reconnecting }
        // пока спит backoff, приходит подтверждённый ended
        c.onSessionEnded()
        assertTrue(c.state.value is PaneController.Phase.Gone)
        // ждём больше backoffMs: спящий поток просыпается, но не переоткрывает attach и не сбрасывает Gone
        Thread.sleep(600)
        assertTrue("backoff не должен откатывать Gone: ${c.state.value}", c.state.value is PaneController.Phase.Gone)
        assertEquals(1, mac.attaches.size)
    }

    @Test fun queuedWriterRechecksGateBeforeFlushingToMac() {
        val blockFirstWrite = java.util.concurrent.CountDownLatch(1)
        val firstWriteStarted = java.util.concurrent.CountDownLatch(1)
        val flushed = java.io.ByteArrayOutputStream()
        val pipeIn = java.io.PipedInputStream(4096)
        val pipeOut = java.io.PipedOutputStream(pipeIn)
        val ch = object : PaneTransport.Channel {
            override val stdout = pipeIn
            override val stdin = object : java.io.OutputStream() {
                override fun write(b: Int) { write(byteArrayOf(b.toByte()), 0, 1) }
                override fun write(b: ByteArray, off: Int, len: Int) {
                    if (b[off] == '1'.code.toByte()) {
                        firstWriteStarted.countDown()
                        blockFirstWrite.await(5, TimeUnit.SECONDS)
                    }
                    synchronized(flushed) { flushed.write(b, off, len) }
                }
            }
            override fun resize(columns: Int, rows: Int) {}
            override fun awaitExit(timeoutMs: Long): Int? = 0
            override fun close() { runCatching { pipeOut.close() }; runCatching { pipeIn.close() } }
        }
        val transport = object : PaneTransport {
            override fun openAttach(command: String, columns: Int, rows: Int): PaneTransport.Channel {
                val nonce = Regex("'ZMX_MANAGED=([0-9a-f]+)'").find(command)!!.groupValues[1]
                pipeOut.write("\u001b]2;zmx-role;$nonce:leader:1\u001b\\".toByteArray())
                pipeOut.flush()
                return ch
            }
            override fun questionPresence(paneId: String, viewer: String, close: Boolean) = true
            override fun screenGrid(pane: CatalogPane): Pair<Int, Int>? = null
            override fun agentInForeground(daemon: String) = false
            override fun typeRedraw(pane: CatalogPane) {}
            override fun dropConnection() {}
            override fun close() { ch.close() }
        }
        val c = PaneController(transport = transport, pane = p1, agent = false, redrawDelayMs = 50, closeRedrawDelayMs = 0)
        controllers += c
        c.start(60, 24, Sink(c))
        waitFor(what = "Live") { c.state.value == PaneController.Phase.Live }

        // первая запись занимает поток writer; вторая встаёт в очередь, затем ворота закрываются до её отправки
        c.write("1".toByteArray(), 0, 1)
        assertTrue(firstWriteStarted.await(5, TimeUnit.SECONDS))
        c.write("2".toByteArray(), 0, 1)
        c.observeCatalog(CatalogLookup.Found(CatalogSession("S1", "work", primary = p1.identity, panes = listOf(p1.copy(held = true)))))
        blockFirstWrite.countDown()
        waitFor(what = "первый байт ушёл") { synchronized(flushed) { flushed.toString() }.contains("1") }
        Thread.sleep(150)
        assertEquals("байт после закрытия ворот не должен дойти до хоста", "1", synchronized(flushed) { flushed.toString() })
    }

    @Test fun submitPasteReportsFalseWhenGateClosesWhileWriterIsBusy() {
        val blockFirstWrite = java.util.concurrent.CountDownLatch(1)
        val firstWriteStarted = java.util.concurrent.CountDownLatch(1)
        val flushed = java.io.ByteArrayOutputStream()
        val pipeIn = java.io.PipedInputStream(4096)
        val pipeOut = java.io.PipedOutputStream(pipeIn)
        val ch = object : PaneTransport.Channel {
            override val stdout = pipeIn
            override val stdin = object : java.io.OutputStream() {
                override fun write(b: Int) { write(byteArrayOf(b.toByte()), 0, 1) }
                override fun write(b: ByteArray, off: Int, len: Int) {
                    if (b[off] == '1'.code.toByte()) {
                        firstWriteStarted.countDown()
                        blockFirstWrite.await(5, TimeUnit.SECONDS)
                    }
                    synchronized(flushed) { flushed.write(b, off, len) }
                }
            }
            override fun resize(columns: Int, rows: Int) {}
            override fun awaitExit(timeoutMs: Long): Int? = 0
            override fun close() { runCatching { pipeOut.close() }; runCatching { pipeIn.close() } }
        }
        val transport = object : PaneTransport {
            override fun openAttach(command: String, columns: Int, rows: Int): PaneTransport.Channel {
                val nonce = Regex("'ZMX_MANAGED=([0-9a-f]+)'").find(command)!!.groupValues[1]
                pipeOut.write("\u001b]2;zmx-role;$nonce:leader:1\u001b\\".toByteArray())
                pipeOut.flush()
                return ch
            }
            override fun questionPresence(paneId: String, viewer: String, close: Boolean) = true
            override fun screenGrid(pane: CatalogPane): Pair<Int, Int>? = null
            override fun agentInForeground(daemon: String) = false
            override fun typeRedraw(pane: CatalogPane) {}
            override fun dropConnection() {}
            override fun close() { ch.close() }
        }
        val c = PaneController(transport = transport, pane = p1, agent = false, redrawDelayMs = 50, closeRedrawDelayMs = 0)
        controllers += c
        c.start(60, 24, Sink(c))
        waitFor(what = "Live") { c.state.value == PaneController.Phase.Live }

        c.write("1".toByteArray(), 0, 1)
        assertTrue(firstWriteStarted.await(5, TimeUnit.SECONDS))
        val pasteResult = AtomicReference<Boolean?>(null)
        c.submitPaste({ c.write("draft".toByteArray(), 0, 5) }) { pasteResult.set(it) }
        c.observeCatalog(CatalogLookup.Found(CatalogSession("S1", "work", primary = p1.identity, panes = listOf(p1.copy(held = true)))))
        blockFirstWrite.countDown()
        waitFor(what = "итог submitPaste") { pasteResult.get() != null }
        assertEquals(false, pasteResult.get())
        assertEquals("1", synchronized(flushed) { flushed.toString() })
    }

    @Test fun initialUnknownStartupNeverOverwritesConfirmedGone() {
        val presenceStarted = java.util.concurrent.CountDownLatch(1)
        val allowPresenceFinish = java.util.concurrent.CountDownLatch(1)
        val transport = object : PaneTransport {
            override fun openAttach(command: String, columns: Int, rows: Int): PaneTransport.Channel = error("no attach expected")
            override fun questionPresence(paneId: String, viewer: String, close: Boolean): Boolean {
                if (!close) {
                    presenceStarted.countDown()
                    allowPresenceFinish.await(5, TimeUnit.SECONDS)
                }
                return true
            }
            override fun screenGrid(pane: CatalogPane): Pair<Int, Int>? = null
            override fun agentInForeground(daemon: String) = false
            override fun typeRedraw(pane: CatalogPane) {}
            override fun dropConnection() {}
            override fun close() {}
        }
        val c = PaneController(transport = transport, pane = p1, agent = false, initialClaim = false, initialUnknown = true, closeRedrawDelayMs = 0)
        controllers += c
        c.start(60, 24, Sink(c))
        assertTrue(presenceStarted.await(5, TimeUnit.SECONDS))
        c.onSessionEnded()
        assertTrue(c.state.value is PaneController.Phase.Gone)
        allowPresenceFinish.countDown()
        Thread.sleep(150)
        assertTrue("старт не должен перезаписывать Gone фазой Unknown: ${c.state.value}", c.state.value is PaneController.Phase.Gone)
    }

    @Test fun channelExitingBeforeRoleReportKeepsStartupFallbackSetAndNeverOpensReplacement() {
        val fallback = AtomicReference<CatalogPane?>(null)
        val transport = object : PaneTransport {
            override fun openAttach(command: String, columns: Int, rows: Int): PaneTransport.Channel {
                val msg = "agterm: remote session is gone\n".toByteArray()
                return object : PaneTransport.Channel {
                    override val stdout = java.io.ByteArrayInputStream(msg)
                    override val stdin = java.io.ByteArrayOutputStream()
                    override fun resize(columns: Int, rows: Int) {}
                    override fun awaitExit(timeoutMs: Long): Int = 1
                    override fun close() {}
                }
            }
            override fun questionPresence(paneId: String, viewer: String, close: Boolean) = true
            override fun screenGrid(pane: CatalogPane): Pair<Int, Int>? = null
            override fun agentInForeground(daemon: String) = false
            override fun typeRedraw(pane: CatalogPane) {}
            override fun dropConnection() {}
            override fun close() {}
        }
        // имитируем восстановление P1 после Retry с initialSiblings = emptySet(): в живом каталоге рядом с P1 уже есть P3
        val c = PaneController(
            transport = transport,
            pane = p1,
            agent = false,
            initialClaim = false,
            initialSiblings = emptySet(),
            lookupFresh = { CatalogLookup.Found(CatalogSession("S1", "work", primary = p3.identity, panes = listOf(p3))) },
            onFallbackSibling = { fallback.set(it) },
            closeRedrawDelayMs = 0,
        )
        controllers += c
        c.observeCatalog(CatalogLookup.Found(CatalogSession("S1", "work", primary = p1.identity, panes = listOf(p1, p3))))
        c.start(60, 24, Sink(c))
        waitFor(what = "Gone при выходе канала до отчёта о роли") { c.state.value is PaneController.Phase.Gone }
        assertNull("заменяющая панель P3 не должна открываться, если P1 так и не прислала роль", fallback.get())
    }
}
