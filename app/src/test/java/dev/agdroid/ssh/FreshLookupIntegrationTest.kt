package dev.agdroid.ssh

import dev.agdroid.core.ActiveTarget
import dev.agdroid.core.AlertRules
import dev.agdroid.core.CatalogLookup
import dev.agdroid.core.NotificationRoute
import dev.agdroid.core.QuestionSource
import dev.agdroid.core.SessionRow
import dev.agdroid.core.UiText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Свежий поиск целого снапшота на живом [CatalogStream] против [FakeMac] (iOS `HostSessions.swift:561-605`)
 * и подавление уведомлений [HostWatch] строго по `(host, window, session)`.
 */
class FreshLookupIntegrationTest {
    private val mac = FakeMac()
    private val phone = ecKeyPair()
    private val streams = mutableListOf<CatalogStream>()
    private val win = "WIN-1"
    private val win2 = "WIN-2"
    private val epoch = "E1"

    @After fun tearDown() { streams.forEach { it.stop() }; mac.close() }

    private fun openConn(): HostConnection {
        mac.allowed += ecOpenSsh(phone)
        return HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
    }

    private fun stream(
        lookupTimeoutMs: Long = 1_500L,
        tapTimeoutMs: Long = 4_000L,
        lookupRetryMs: Long = 50L,
    ): CatalogStream = CatalogStream(
        connect = { openConn() },
        backoffMs = { 50 },
        lookupTimeoutMs = lookupTimeoutMs,
        tapTimeoutMs = tapTimeoutMs,
        lookupRetryMs = lookupRetryMs,
    ).also { streams += it; it.start() }

    private fun wrap(window: String, inner: String) = """{"frame":$inner,"kind":"catalog.window","window":"$window"}"""
    private fun winHello(window: String, ep: String = epoch) = wrap(window, """{"hello":{"epoch":"$ep","version":1},"kind":"hello"}""")
    private fun winSnapshot(window: String, sessionsJson: String, ep: String = epoch, rev: Long = 0) =
        wrap(window, """{"kind":"snapshot","snapshot":{"catalogID":"$window","epoch":"$ep","rev":$rev,"workspaces":[{"id":"WS","name":"work","sessions":[$sessionsJson]}]}}""")
    private fun sessionJson(id: String, name: String, extra: String = "") =
        """{"id":"$id","lifecycle":"live","name":"$name","primary":"P1"$extra,"panes":[{"identity":"P1","daemon":"agterm-1","endpoint":{"executable":"/zmx","socketDirectory":"/tmp"}}]}"""

    private suspend fun CatalogStream.await(pred: (CatalogStream.State) -> Boolean): CatalogStream.State =
        withTimeout(10_000) { state.first(pred) }

    // При уже живом потоке lookupFresh требует свежий ЦЕЛЫЙ снапшот: дельта его не удовлетворяет.
    @Test fun freshLookupWhileLiveIgnoresDeltaAndWaitsForWholeSnapshot() = runBlocking {
        mac.windowsReply = """{"kind":"catalog.windows","windows":[{"id":"$win","name":"Main"}]}"""
        val hellos = AtomicInteger()
        val refreshRequested = CountDownLatch(1)
        val allowFreshSnapshot = CountDownLatch(1)
        mac.onWindowHello = { w, write ->
            val n = hellos.incrementAndGet()
            if (n == 1) {
                write(winHello(w, "E1"))
                write(winSnapshot(w, sessionJson("S1", "old-name"), ep = "E1", rev = 0))
            } else {
                // сначала прилетит дельта из старой подписки, затем — новый hello и свежий целый снимок
                write(wrap(w, """{"epoch":"E1","kind":"session.changed","rev":1,"session":{"id":"S1","lifecycle":"live","name":"delta-only","primary":"P1"}}"""))
                refreshRequested.countDown()
                allowFreshSnapshot.await(5, TimeUnit.SECONDS)
                write(winHello(w, "E2"))
                write(winSnapshot(w, sessionJson("S1", "fresh-whole"), ep = "E2", rev = 0))
            }
        }

        val s = stream()
        s.await { it.status == CatalogStream.Status.Live && it.rows.any { r -> r is SessionRow.Item && r.session.id == "S1" } }

        val deferred = async(Dispatchers.Default) { s.lookupFresh("S1", win, timeoutMs = 4_000) }
        assertTrue("refresh hello was not sent while Live", refreshRequested.await(5, TimeUnit.SECONDS))
        // пока целый снимок не пришёл, окно отмечено несвежим (questionSource == Reconnecting) и дельта не завершает lookupFresh
        assertEquals(QuestionSource.Reconnecting, s.state.value.questionSource(win, "S1"))
        assertTrue(!deferred.isCompleted)
        allowFreshSnapshot.countDown()

        val result = deferred.await()
        assertTrue("expected Found, got $result", result is CatalogLookup.Found)
        assertEquals("fresh-whole", (result as CatalogLookup.Found).row.session.name)
        assertEquals(2, hellos.get())
    }

    // Персональный таймаут (lookupTimeoutMs) даёт Unknown -> target повторяет в пределах общего бюджета (tapTimeoutMs) и успевает со 2-й попытки.
    @Test fun targetRetriesUnknownLookupInsideOverallBudgetAndFallsBackToListOnBudgetExpiry() = runBlocking {
        mac.windowsReply = """{"kind":"catalog.windows","windows":[{"id":"$win","name":"Main"}]}"""
        val hellos = AtomicInteger()
        val releaseSlow = CountDownLatch(1)
        val slowWritten = CountDownLatch(1)
        mac.onWindowHello = { w, write ->
            when (hellos.incrementAndGet()) {
                1 -> { write(winHello(w, "E1")); write(winSnapshot(w, sessionJson("S1", "api"), ep = "E1")) }
                2 -> {
                    // первая свежая попытка задерживается дольше lookupTimeoutMs (200 мс) -> Unknown; затем её запоздалый ответ приходит до 3-го
                    kotlin.concurrent.thread(isDaemon = true) {
                        releaseSlow.await(5, TimeUnit.SECONDS)
                        write(winHello(w, "E2"))
                        write(winSnapshot(w, sessionJson("S1", "stale-slow"), ep = "E2"))
                        slowWritten.countDown()
                    }
                }
                3 -> {
                    releaseSlow.countDown()
                    // детерминированно пишем 3-й ответ строго после того, как 2-й ушёл в канал (без sleep)
                    kotlin.concurrent.thread(isDaemon = true) {
                        slowWritten.await(5, TimeUnit.SECONDS)
                        write(winHello(w, "E3"))
                        write(winSnapshot(w, sessionJson("S1", "api-retried"), ep = "E3"))
                    }
                }
                else -> {}
            }
        }

        val s = stream(lookupTimeoutMs = 200L, tapTimeoutMs = 3_000L, lookupRetryMs = 30L)
        s.await { it.status == CatalogStream.Status.Live && it.rows.any { r -> r is SessionRow.Item } }

        val route = NotificationRoute("me@mac:22", "S1", window = win, pane = "P1", questionId = null, eventId = 1)
        val ok = s.target(route)
        assertTrue("expected retry to resolve to Session, got $ok", ok is NotificationRoute.Target.Session)
        assertEquals("api-retried", (ok as NotificationRoute.Target.Session).row.session.name)
        assertTrue("expected >= 3 hellos, got ${hellos.get()}", hellos.get() >= 3)

        // теперь все попытки молчат -> по истечении tapTimeoutMs возвращаемся на список (missing = false)
        val quietMac = FakeMac()
        try {
            quietMac.allowed += ecOpenSsh(phone)
            quietMac.windowsReply = """{"kind":"catalog.windows","windows":[{"id":"$win","name":"Main"}]}"""
            val qHellos = AtomicInteger()
            quietMac.onWindowHello = { w, write ->
                if (qHellos.incrementAndGet() == 1) {
                    write(winHello(w, "E1"))
                    write(winSnapshot(w, sessionJson("S1", "api"), ep = "E1"))
                }
            }
            val qs = CatalogStream(
                connect = { HostConnection.open("127.0.0.1", quietMac.port, "me", HostCheck.Pinned(quietMac.hostKeyLine), HostConnection.Auth.Key(phone)) },
                backoffMs = { 50 },
                lookupTimeoutMs = 150L,
                tapTimeoutMs = 450L,
                lookupRetryMs = 20L,
            ).also { streams += it; it.start() }
            qs.await { it.status == CatalogStream.Status.Live && it.rows.any { r -> r is SessionRow.Item } }
            val fallback = qs.target(route)
            assertEquals(NotificationRoute.Target.List(missing = false), fallback)
            assertTrue("expected retry after lookupTimeoutMs, hellos=${qHellos.get()}", qHellos.get() >= 3)
        } finally {
            quietMac.close()
        }
    }

    // Удаление окна из catalog.windows сразу завершает поиск как Missing -> List(missing = true), и отличает закрытое окно от отказа.
    @Test fun windowRemovalResolvesMissingImmediatelyAndDiffersFromRefusedWindow() = runBlocking {
        mac.windowsReply = """{"kind":"catalog.windows","windows":[{"id":"$win","name":"Main"},{"id":"$win2","name":"Side"}]}"""
        val hellos = AtomicInteger()
        mac.onWindowHello = { w, write ->
            if (w == win) {
                val n = hellos.incrementAndGet()
                if (n == 1) {
                    write(winHello(w, "E1"))
                    write(winSnapshot(w, sessionJson("S1", "api"), ep = "E1"))
                } else {
                    // во время refresh мак закрыл окно WIN-1 и прислал новый список окон без него
                    write("""{"kind":"catalog.windows","windows":[{"id":"$win2","name":"Side"}]}""")
                }
            } else {
                write(wrap(w, """{"kind":"refused","reason":"window busy"}"""))
            }
        }

        val s = stream(lookupTimeoutMs = 5_000L, tapTimeoutMs = 10_000L)
        s.await { it.status == CatalogStream.Status.Live && it.listed && it.refused.any { (w, _) -> w.id == win2 } }

        // WIN-2 отказано, но числится в списке окон -> Unavailable(reason)
        assertEquals(QuestionSource.Unavailable(UiText.raw("window busy")), s.state.value.questionSource(win2, "S2"))

        // свежий поиск по WIN-1 получает удаление окна -> сразу List(missing = true) без ожидания 5 с
        val t0 = System.nanoTime()
        val res = s.target(NotificationRoute("me@mac:22", "S1", window = win))
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
        assertEquals(NotificationRoute.Target.List(missing = true), res)
        assertTrue("expected immediate missing resolution, took ${elapsedMs}ms", elapsedMs < 2_500L)
        assertEquals(QuestionSource.WindowClosed, s.state.value.questionSource(win, "S1"))
    }

    // Подавление в HostWatch строго по (host, window, session): другой хост или другое окно всё равно уведомляют.
    @Test fun hostWatchSuppressesOnlyExactHostWindowAndSession() {
        mac.windowsReply = """{"kind":"catalog.windows","windows":[{"id":"$win","name":"Main"},{"id":"$win2","name":"Side"}]}"""
        mac.onWindowHello = { w, write ->
            write(winHello(w, "E-$w"))
            val sid = if (w == win) "S-SHARED" else "S-WIN2"
            write(winSnapshot(w, sessionJson(sid, "work", ""","status":{"state":"blocked"}"""), ep = "E-$w"))
        }

        val active = ActiveTarget("me@studio:22", win, "S-SHARED")
        val studioAlerts = LinkedBlockingQueue<AlertRules.Alert>()
        val airAlerts = LinkedBlockingQueue<AlertRules.Alert>()
        val wStudio = HostWatch(
            connect = { openConn() },
            onAlert = { studioAlerts += it },
            isWatching = { window, sessionId -> active.matches("me@studio:22", window, sessionId) },
            assumeAway = true,
            awayEveryMs = 100,
        )
        val wAir = HostWatch(
            connect = { openConn() },
            onAlert = { airAlerts += it },
            isWatching = { window, sessionId -> active.matches("me@air:22", window, sessionId) },
            assumeAway = true,
            awayEveryMs = 100,
        )
        wStudio.start()
        wAir.start()
        try {
            // Studio: S-SHARED в WIN-1 подавлен, а S-WIN2 в WIN-2 приходит
            val a1 = studioAlerts.poll(5, TimeUnit.SECONDS)
            assertEquals("S-WIN2", a1?.sessionId)
            assertEquals(null, studioAlerts.poll(300, TimeUnit.MILLISECONDS))

            // Air: тот же (WIN-1, S-SHARED) НЕ подавлен, потому что другой хост
            val airSeen = mutableSetOf<String>()
            repeat(2) { airAlerts.poll(5, TimeUnit.SECONDS)?.let { airSeen += it.sessionId } }
            assertEquals(setOf("S-SHARED", "S-WIN2"), airSeen)
        } finally {
            wStudio.stop()
            wAir.stop()
        }
    }

    // Разрыв ревизий (gap) сразу помечает окно несвежим (Reconnecting), пока идёт повторная подписка.
    @Test fun catalogGapMarksQuestionSourceReconnectingUntilReplacementSnapshot() = runBlocking {
        mac.windowsReply = """{"kind":"catalog.windows","windows":[{"id":"$win","name":"Main"}]}"""
        val hellos = AtomicInteger()
        val gapHelloArrived = CountDownLatch(1)
        val allowReplacement = CountDownLatch(1)
        mac.onWindowHello = { w, write ->
            if (hellos.incrementAndGet() == 1) {
                write(winHello(w, "E1"))
                write(winSnapshot(w, sessionJson("S1", "api"), ep = "E1", rev = 0))
            } else {
                gapHelloArrived.countDown()
                allowReplacement.await(5, TimeUnit.SECONDS)
                write(winHello(w, "E2"))
                write(winSnapshot(w, sessionJson("S1", "recovered"), ep = "E2", rev = 0))
            }
        }

        val s = stream()
        s.await { it.status == CatalogStream.Status.Live && it.questionSource(win, "S1") is QuestionSource.Current }

        // шлём пропуск ревизии (rev=9 после rev=0) -> MacFeed просит новый снимок и сбрасывает freshWindows
        mac.catalogOut!!(wrap(win, """{"epoch":"E1","kind":"catalog.skip","rev":9}"""))
        assertTrue(gapHelloArrived.await(5, TimeUnit.SECONDS))
        s.await { it.questionSource(win, "S1") == QuestionSource.Reconnecting }

        allowReplacement.countDown()
        val recovered = s.await { it.rows.any { r -> r is SessionRow.Item && r.session.name == "recovered" } }
        assertTrue(recovered.questionSource(win, "S1") is QuestionSource.Current)
    }
}
