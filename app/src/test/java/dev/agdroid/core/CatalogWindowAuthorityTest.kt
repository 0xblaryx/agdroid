package dev.agdroid.core

import dev.agdroid.R
import dev.agdroid.ssh.CatalogStream
import dev.agdroid.ssh.FakeMac
import dev.agdroid.ssh.HostCheck
import dev.agdroid.ssh.HostConnection
import dev.agdroid.ssh.HostWatch
import dev.agdroid.ssh.answerQuestion
import dev.agdroid.ssh.ecKeyPair
import dev.agdroid.ssh.ecOpenSsh
import dev.agdroid.ssh.sessionAction
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Поокновая авторитативность каталога (W16a): разделение перечисленных, ожидающих, кэшированных, свежих и
 * отказных окон; отсечение старых `hello`/`refused`; повтор нефинальных отказов; сводка хоста; поокновое снятие
 * уведомлений.
 */
class CatalogWindowAuthorityTest {
    private val winA = "11111111-1111-1111-1111-111111111111"
    private val winB = "22222222-2222-2222-2222-222222222222"
    private val winC = "33333333-3333-3333-3333-333333333333"

    private val macs = mutableListOf<FakeMac>()
    private val streams = mutableListOf<CatalogStream>()

    @After
    fun tearDown() {
        streams.forEach { it.stop() }
        macs.forEach { it.close() }
    }

    private fun outerHello() =
        """{"hello":{"versions":{"catalog":1,"checkedClose":true,"live":true,"protocol":1,"server":"0.50.0","statusSince":true,"windows":true}},"kind":"hello"}"""

    private fun windowsFrame(vararg pairs: Pair<String, String>): String {
        val entries = pairs.joinToString(",") { (id, name) -> """{"id":"$id","name":"$name"}""" }
        return """{"kind":"catalog.windows","windows":[$entries]}"""
    }

    private fun wrap(win: String, inner: String) =
        """{"frame":$inner,"kind":"catalog.window","window":"$win"}"""

    private fun winHello(win: String, epoch: String) =
        wrap(win, """{"hello":{"epoch":"$epoch","version":1},"kind":"hello"}""")

    private fun winSnapshot(
        win: String,
        epoch: String,
        sessionId: String,
        sessionName: String,
        status: String? = "blocked",
        panelPage: String? = null,
        rev: Long = 1,
    ): String {
        val statusField = status?.let { ""","status":{"state":"$it"}""" } ?: ""
        val panelField = panelPage?.let { ""","panel":{"height":200,"page":"$it","reload":0,"title":"Panel $sessionName"}""" } ?: ""
        return wrap(
            win,
            """{"kind":"snapshot","snapshot":{"catalogID":"$win","epoch":"$epoch","rev":$rev$panelField,"workspaces":[{"id":"WS-$sessionId","name":"Work $sessionName","sessions":[{"cwd":"/tmp/work","id":"$sessionId","lifecycle":"live","name":"$sessionName","panes":[{"daemon":"agterm-1","identity":"P-$sessionId"}],"primary":"P-$sessionId"$statusField}]}]}}""",
        )
    }

    private fun winRefused(win: String, reason: String, final: Boolean) =
        wrap(win, """{"final":$final,"kind":"refused","reason":"$reason"}""")

    private fun newMac(): Pair<FakeMac, () -> HostConnection> {
        val mac = FakeMac().also { macs += it }
        val phone = ecKeyPair()
        mac.allowed += ecOpenSsh(phone)
        val connect = {
            HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
        }
        return mac to connect
    }

    private fun CatalogStream.await(seconds: Long = 10, pred: (CatalogStream.State) -> Boolean): CatalogStream.State {
        val deadline = System.currentTimeMillis() + seconds * 1000
        while (System.currentTimeMillis() < deadline) {
            state.value.let { if (pred(it)) return it }
            Thread.sleep(25)
        }
        throw AssertionError("timeout waiting for state, current: ${state.value}")
    }

    @Test
    fun fencesStaleHelloAndRefusedAndMarksStaleOnResubscribe() {
        val feed = MacFeed()
        feed.onLine(outerHello())
        val first = feed.onLine(windowsFrame(winA to "Win A"))
        assertEquals(1, first.send.size)

        // Вторая подписка поверх первой до ответа: unanswered == 2
        val second = feed.refresh(winA)
        assertEquals(1, second.send.size)

        // Старый отказ от первого запроса только списывает unanswered и НЕ ставит отказ на окно
        val staleRefusal = feed.onLine(winRefused(winA, "stale closed", final = true))
        assertFalse(staleRefusal.changed)
        assertNull(staleRefusal.retryWindow)
        assertTrue(feed.refusals.isEmpty())

        // Хвостовая дельта до нового hello отбрасывается
        assertFalse(feed.onLine(wrap(winA, """{"epoch":"E1","kind":"catalog.skip","rev":2}""")).changed)

        // Ответ на актуальный запрос: hello + целый снапшот
        feed.onLine(winHello(winA, "E2"))
        val snapRes = feed.onLine(winSnapshot(winA, "E2", "SA", "Alpha"))
        assertTrue(snapRes.changed)
        assertEquals(winA, snapRes.updatedWindow)
        assertTrue(snapRes.wholeSnapshot)
        assertTrue(feed.isFresh(winA))
        assertNotNull(feed.snapshot(winA))

        // Пропуск ревизии → resubscribe: окно помечается несвежим, но кэш сохранён для приглушённого показа,
        // а старый курсор выброшен (дельты старой эпохи не применяются)
        val gap = feed.onLine(wrap(winA, """{"epoch":"E2","kind":"catalog.skip","rev":9}"""))
        assertTrue(gap.changed)
        assertEquals(1, gap.send.size)
        assertFalse(feed.isFresh(winA))
        assertNull(feed.snapshot(winA))
        assertNotNull(feed.cachedSnapshot(winA))
        assertTrue(winA in feed.pendingWindows)

        // Дельта старого курсора игнорируется до нового hello
        assertFalse(feed.onLine(wrap(winA, """{"epoch":"E2","kind":"session.removed","id":"SA","rev":10}""")).changed)
        assertEquals("Alpha", feed.cachedSnapshot(winA)!!.workspaces.single().sessions.single().name)
    }

    @Test
    fun nonFinalWindowRefusalRetryIsFencedByWindowGenerationAndAttemptAndFinalStaysVisible() {
        val feed = MacFeed()
        feed.onLine(outerHello())
        feed.onLine(windowsFrame(winA to "Win A", winB to "Win B"))

        // A получает снапшот, очередь переходит к B
        feed.onLine(winHello(winA, "EA"))
        val afterA = feed.onLine(winSnapshot(winA, "EA", "SA", "Alpha"))
        assertEquals(1, afterA.send.size)
        assertTrue(afterA.send.single().contains(winB))

        // B отказывает нефинально → запланирован retry(winB, gen=0, attempt=1, token=1)
        val ref1 = feed.onLine(winRefused(winB, "window B closed", final = false))
        assertTrue(ref1.changed)
        val retry1 = ref1.retryWindow!!
        assertEquals(MacFeed.WindowRetry(winB, generation = 0, attempt = 1, token = 1L), retry1)
        assertEquals(UiText.raw("window B closed"), feed.refusals[winB])

        // Устаревшее поколение или чужой токен — no-op
        assertTrue(feed.retryWindow(retry1.copy(generation = 99)).send.isEmpty())
        assertTrue(feed.retryWindow(retry1.copy(token = 99L)).send.isEmpty())

        // Актуальный retry снова запрашивает B и расходует токен (повторный вызов того же retry1 — no-op)
        val askedAgain = feed.retryWindow(retry1)
        assertEquals(1, askedAgain.send.size)
        assertTrue(askedAgain.send.single().contains(winB))
        assertTrue("расходованный токен не должен срабатывать дважды", feed.retryWindow(retry1).send.isEmpty())

        // Второй отказ B — уже финальный: retry не планируется, отказ виден и не запрашивается на новом catalog.windows
        val refFinal = feed.onLine(winRefused(winB, "window B disabled", final = true))
        assertNull(refFinal.retryWindow)
        assertEquals(UiText.raw("window B disabled"), feed.refusals[winB])
        val listAgain = feed.onLine(windowsFrame(winA to "Win A", winB to "Win B"))
        assertTrue("финально отказное окно не запрашивается повторно в том же стриме", listAgain.send.isEmpty())
        assertEquals(UiText.raw("window B disabled"), feed.refusals[winB])

        // Если окно ушло из списка или стрим сменил поколение — старый retry1 тоже no-op
        feed.onLine(windowsFrame(winA to "Win A"))
        assertTrue(feed.retryWindow(retry1).send.isEmpty())
        assertNull(feed.refusals[winB])
    }

    @Test
    fun hostSummaryCountsAllListedWindowsAndComputesWorstFromFreshOnly() {
        val blockedSnap = CatalogSnapshot("e", 1, workspaces = listOf(
            CatalogWorkspace("W", "w", sessions = listOf(CatalogSession("S1", "s1", status = CatalogStatus("blocked")))),
        ))
        val activeSnap = CatalogSnapshot("e", 1, workspaces = listOf(
            CatalogWorkspace("W", "w", sessions = listOf(CatalogSession("S2", "s2", status = CatalogStatus("active")))),
        ))
        val doneSnap = CatalogSnapshot("e", 1, workspaces = listOf(
            CatalogWorkspace("W", "w", sessions = listOf(CatalogSession("S3", "s3", status = CatalogStatus("completed")))),
        ))

        // До первого catalog.windows: windows = null, incomplete = true
        assertEquals(HostSummary(windows = null, worst = null, incomplete = true), HostSummary.of(isMac = true, listed = false, catalogs = emptyList()))

        // Пустой список окон: «0 windows», полная сводка (не incomplete)
        assertEquals(HostSummary(windows = 0, worst = null, incomplete = false), HostSummary.of(isMac = true, listed = true, catalogs = emptyList()))

        // Все окна в ожидании (даже с кэшированным blocked): 2 windows · incomplete, worst = null
        val allPending = listOf(
            MacFeed.WindowCatalog(MacFeed.Window(winA, "A"), snapshot = blockedSnap, fresh = false),
            MacFeed.WindowCatalog(MacFeed.Window(winB, "B"), snapshot = null, fresh = false),
        )
        assertEquals(HostSummary(windows = 2, worst = null, incomplete = true), HostSummary.of(isMac = true, listed = true, catalogs = allPending))

        // A свежее (active), B кэшированное/ожидающее (blocked): worst берётся только из свежего A!
        val mixedPending = listOf(
            MacFeed.WindowCatalog(MacFeed.Window(winA, "A"), snapshot = activeSnap, fresh = true),
            MacFeed.WindowCatalog(MacFeed.Window(winB, "B"), snapshot = blockedSnap, fresh = false),
        )
        val sumMixed = HostSummary.of(isMac = true, listed = true, catalogs = mixedPending)
        assertEquals(2, sumMixed.windows)
        assertEquals("active", sumMixed.worst?.state)
        assertTrue(sumMixed.incomplete)

        // A свежее (completed), B в отказе (кэшированный blocked): 2 windows · incomplete, worst = completed
        val mixedRefused = listOf(
            MacFeed.WindowCatalog(MacFeed.Window(winA, "A"), snapshot = doneSnap, fresh = true),
            MacFeed.WindowCatalog(MacFeed.Window(winB, "B"), snapshot = blockedSnap, fresh = false, refusal = MacFeed.Refusal(UiText.raw("closed"), final = true)),
        )
        val sumRefused = HostSummary.of(isMac = true, listed = true, catalogs = mixedRefused)
        assertEquals(2, sumRefused.windows)
        assertEquals("completed", sumRefused.worst?.state)
        assertTrue(sumRefused.incomplete)

        // Оба окна свежие: incomplete = false, worst = blocked
        val allFresh = listOf(
            MacFeed.WindowCatalog(MacFeed.Window(winA, "A"), snapshot = activeSnap, fresh = true),
            MacFeed.WindowCatalog(MacFeed.Window(winB, "B"), snapshot = blockedSnap, fresh = true),
        )
        val sumFresh = HostSummary.of(isMac = true, listed = true, catalogs = allFresh)
        assertEquals(2, sumFresh.windows)
        assertEquals("blocked", sumFresh.worst?.state)
        assertFalse(sumFresh.incomplete)
    }

    @Test
    fun alertRulesPreservesPendingWindowEpisodesAndClearsUnlistedImmediately() {
        val rules = AlertRules()
        val pane = listOf(CatalogPane("P", "agterm-1"))
        val rowA = SessionRow.Item(CatalogSession("SA", "Alpha", status = CatalogStatus("blocked"), panes = pane), "W", winA, 0)
        val rowB = SessionRow.Item(CatalogSession("SB", "Beta", status = CatalogStatus("blocked"), panes = pane), "W", winB, 0)
        val rowC = SessionRow.Item(CatalogSession("SC", "Gamma", status = CatalogStatus("blocked"), panes = pane), "W", winC, 0)

        // Все 3 окна свежие → 3 уведомления
        val first = rules.update(listOf(rowA, rowB, rowC), setOf(winA, winB, winC), setOf(winA, winB, winC), away = true, nowMs = 0)
        assertEquals(setOf("SA", "SB", "SC"), first.map { it.sessionId }.toSet())

        // Переподключение: A свежее (SA ответили), B ожидает (кэшированная строка B не даёт нового алерта и эпизод B жив),
        // C ушло из списка мака (эпизод C снят)
        val rowAIdle = SessionRow.Item(CatalogSession("SA", "Alpha", panes = pane), "W", winA, 0)
        val rowBStale = rowB.copy(stale = true)
        val during = rules.update(listOf(rowAIdle, rowBStale), freshWindows = setOf(winA), listedWindows = setOf(winA, winB), away = true, nowMs = 1_000)
        assertTrue("кэшированные и повторные строки не рождают уведомлений", during.isEmpty())

        // B дошло свежим с тем же ждущим SB → эпизод сохранён, дубликата нет!
        val afterB = rules.update(listOf(rowAIdle, rowB), freshWindows = setOf(winA, winB), listedWindows = setOf(winA, winB), away = true, nowMs = 2_000)
        assertTrue("после прихода свежего B дубликата быть не должно", afterB.isEmpty())

        // Если SA снова заблокировалась после тишины — новый эпизод A срабатывает
        val afterQuiet = rules.update(listOf(rowA, rowB), freshWindows = setOf(winA, winB), listedWindows = setOf(winA, winB), away = true, nowMs = 700_000)
        assertEquals(listOf("SA"), afterQuiet.map { it.sessionId })
    }

    @Test
    fun fakeMacReconnectKeepsBCachedDimmedAndPreservesTabAndAlertsWhileRemovingC() {
        val (mac, connect) = newMac()
        val allowBOnReconnect = CountDownLatch(1)
        val observedStates = CopyOnWriteArrayList<CatalogStream.State>()

        mac.onCatalogLine = { line, write, subIdx ->
            when {
                line.startsWith("""{"hello"""") -> {
                    write(outerHello())
                    if (subIdx == 1) write(windowsFrame(winA to "Win A", winB to "Win B", winC to "Win C"))
                    else write(windowsFrame(winA to "Win A", winB to "Win B")) // C удалено на маке!
                    true
                }
                line.contains(winA) && line.contains("\"hello\"") -> {
                    write(winHello(winA, "EA-$subIdx"))
                    write(winSnapshot(winA, "EA-$subIdx", "SA", "Alpha", status = if (subIdx == 1) "blocked" else "active", panelPage = "PA"))
                    true
                }
                line.contains(winB) && line.contains("\"hello\"") -> {
                    if (subIdx == 1) {
                        write(winHello(winB, "EB-1"))
                        write(winSnapshot(winB, "EB-1", "SB", "Beta", status = "blocked", panelPage = "PB"))
                    } else {
                        // Задерживаем снапшот B на переподключении
                        Thread {
                            if (allowBOnReconnect.await(10, TimeUnit.SECONDS)) {
                                write(winHello(winB, "EB-2"))
                                write(winSnapshot(winB, "EB-2", "SB", "Beta", status = "blocked", panelPage = "PB"))
                            }
                        }.start()
                    }
                    true
                }
                line.contains(winC) && line.contains("\"hello\"") -> {
                    write(winHello(winC, "EC-1"))
                    write(winSnapshot(winC, "EC-1", "SC", "Gamma", status = "blocked", panelPage = "PC"))
                    true
                }
                else -> false
            }
        }

        val alerts = CopyOnWriteArrayList<AlertRules.Alert>()
        val settledByWindow = CopyOnWriteArrayList<Pair<String, Set<String>>>()
        val listedEvents = CopyOnWriteArrayList<Set<String>>()

        val stream = CatalogStream(connect, backoffMs = { 50 }).also { streams += it }
        val watch = HostWatch(
            connect = connect,
            onAlert = { alerts += it },
            assumeAway = true,
            awayEveryMs = 100,
            acquire = { stream.also { it.start() } },
            release = { it.stop() },
            onWindowSettled = { w, ids -> settledByWindow += w to ids },
            onWindowsListed = { ids -> listedEvents += ids },
        )
        watch.start()
        try {
            // 1. Начальная загрузка A, B, C
            val initial = stream.await { it.status == CatalogStream.Status.Live && it.fresh && it.windows.size == 3 }
            assertEquals(listOf(winA, winB, winC), initial.listedWindows.map { it.id })
            val deadlineAlerts = System.currentTimeMillis() + 5_000
            while (alerts.size < 3 && System.currentTimeMillis() < deadlineAlerts) Thread.sleep(25)
            assertEquals(setOf("SA", "SB", "SC"), alerts.map { it.sessionId }.toSet())

            // Начинаем писать все переходы состояний после первичной загрузки
            val watcher = Thread {
                var last = stream.state.value
                while (!Thread.currentThread().isInterrupted) {
                    val cur = stream.state.value
                    if (cur !== last) { observedStates += cur; last = cur }
                    try { Thread.sleep(10) } catch (_: InterruptedException) { break }
                }
            }.apply { isDaemon = true; start() }

            try {
                // 2. Обрыв канала и переподключение: A свежее (active), B задержано (pending/cached), C удалено
                mac.closeCatalog!!()
                val partial = stream.await {
                    mac.subscribes.get() >= 2 &&
                        it.status == CatalogStream.Status.Live &&
                        it.listed &&
                        it.isFresh(winA) &&
                        winB in it.pendingWindows
                }

                // Никакого мигания пустым списком и никакого преждевременного fresh=true
                assertTrue(
                    "не должно быть пустого списка или fresh=true до прихода B",
                    observedStates.none { it.rows.isEmpty() || (it.status == CatalogStream.Status.Live && it.fresh) },
                )

                // A свежее и активное; B кэшированное и приглушённое (stale=true); C исчезло
                assertEquals(listOf(winA, winB), partial.listedWindows.map { it.id })
                val items = partial.rows.filterIsInstance<SessionRow.Item>()
                assertTrue(items.any { it.session.id == "SA" && !it.stale })
                assertTrue(items.any { it.session.id == "SB" && it.stale })
                assertTrue(items.none { it.session.id == "SC" })

                // PanelDock: выбранная вкладка B сохраняется, не переключаясь на A
                val tabs = Panels.tabs(partial.catalogs)
                assertEquals(winB, Panels.shown(tabs, chosen = winB, pending = partial.pendingWindows)?.window)
                // Даже если бы кэша B не было (холодный старт), pending не даёт переключиться на A
                assertNull(Panels.shown(tabs.filter { it.window == winA }, chosen = winB, pending = partial.pendingWindows))

                // HostSummary: 2 окна · incomplete, worst = active (из свежего A, игнорируя кэшированный blocked из B)
                val summary = HostSummary.of(isMac = true, listed = partial.listed, catalogs = partial.catalogs)
                assertEquals(HostSummary(windows = 2, worst = CatalogStatus("active"), incomplete = true), summary)

                // Поокновое снятие уведомлений: C ушло из listedWindows, A снято с пустым waiting, B не трогали и дубликатов 0
                val waitSettle = System.currentTimeMillis() + 5_000
                while ((listedEvents.none { it == setOf(winA, winB) } || settledByWindow.none { it.first == winA && it.second.isEmpty() }) &&
                    System.currentTimeMillis() < waitSettle) Thread.sleep(25)
                assertTrue(listedEvents.any { it == setOf(winA, winB) })
                assertTrue(settledByWindow.any { it.first == winA && it.second.isEmpty() })
                assertEquals("кэшированное B не должно рождать повторных уведомлений", 3, alerts.size)

                // 3. Отпускаем снапшот B → B становится свежим, дубликата уведомления по SB нет!
                val bSettledAfterRecover = CountDownLatch(1)
                allowBOnReconnect.countDown()
                val recovered = stream.await { it.status == CatalogStream.Status.Live && it.fresh && it.isFresh(winB) }
                assertTrue(recovered.pendingWindows.isEmpty())
                val settleDeadline = System.currentTimeMillis() + 5_000
                while (settledByWindow.none { it.first == winB && "SB" in it.second } && System.currentTimeMillis() < settleDeadline) {
                    Thread.sleep(10)
                }
                bSettledAfterRecover.countDown()
                assertEquals("после прихода свежего B дубликата по SB быть не должно", 3, alerts.size)
            } finally {
                watcher.interrupt()
            }
        } finally {
            watch.stop()
        }
    }

    @Test
    fun fakeMacRetriesNonFinalWindowRefusalAndKeepsFinalRefusalVisibleWithoutRetry() {
        val (mac, connect) = newMac()
        val asksB = AtomicInteger(0)
        val asksC = AtomicInteger(0)

        mac.onCatalogLine = { line, write, _ ->
            when {
                line.startsWith("""{"hello"""") -> {
                    write(outerHello())
                    write(windowsFrame(winB to "Win B", winC to "Win C"))
                    true
                }
                line.contains(winB) && line.contains("\"hello\"") -> {
                    if (asksB.incrementAndGet() == 1) {
                        write(winRefused(winB, "window B temporarily closed", final = false))
                    } else {
                        write(winHello(winB, "EB"))
                        write(winSnapshot(winB, "EB", "SB", "Beta", status = "completed"))
                    }
                    true
                }
                line.contains(winC) && line.contains("\"hello\"") -> {
                    asksC.incrementAndGet()
                    write(winRefused(winC, "window C permanently disabled", final = true))
                    true
                }
                else -> false
            }
        }

        val stream = CatalogStream(connect, backoffMs = { 50 }, windowRetryMs = { 60 }).also { streams += it; it.start() }

        // B восстановится после нефинального отказа, C останется в финальном отказе
        val st = stream.await {
            it.status == CatalogStream.Status.Live &&
                it.isFresh(winB) &&
                it.refused.any { (w, r) -> w.id == winC && r == UiText.raw("window C permanently disabled") }
        }
        assertEquals(2, asksB.get())
        assertEquals(1, asksC.get())
        // Ждём несколько интервалов backoff: финально отказное C не должно повторяться
        Thread.sleep(250)
        assertEquals(1, asksC.get())
        assertTrue(st.refused.none { it.first.id == winB })
        val summary = HostSummary.of(isMac = true, listed = st.listed, catalogs = st.catalogs)
        assertEquals(HostSummary(windows = 2, worst = CatalogStatus("completed"), incomplete = true), summary)
    }

    @Test
    fun heldRetryFromPriorListingDoesNotMatchRelistedSameUuid() {
        val feed = MacFeed()
        feed.onLine(outerHello())
        feed.onLine(windowsFrame(winA to "Win A", winB to "Win B"))
        feed.onLine(winHello(winA, "EA"))
        feed.onLine(winSnapshot(winA, "EA", "SA", "Alpha"))

        // Первое добавление B получает нефинальный отказ attempt=1 → токен 1 (таймер удерживаем)
        val oldRetry = feed.onLine(winRefused(winB, "closed 1", final = false)).retryWindow!!
        assertEquals(1, oldRetry.attempt)

        // Мак убирает B из списка, затем снова добавляет тот же UUID winB и снова отвечает нефинальным отказом attempt=1
        feed.onLine(windowsFrame(winA to "Win A"))
        val relisted = feed.onLine(windowsFrame(winA to "Win A", winB to "Win B"))
        assertEquals(1, relisted.send.size)
        assertTrue(relisted.send.single().contains(winB))
        val newRetry = feed.onLine(winRefused(winB, "closed 2", final = false)).retryWindow!!
        assertEquals(1, newRetry.attempt)
        assertTrue("новый отказ обязан иметь новый монотонный токен", newRetry.token > oldRetry.token)

        // Старый удержанный таймер отпускается: обязан быть отвергнут!
        assertTrue("старый таймер не должен подписывать повторно добавленный UUID", feed.retryWindow(oldRetry).send.isEmpty())

        // Только новый таймер выдает ровно одну подписку и расходует свой токен
        val valid = feed.retryWindow(newRetry)
        assertEquals(1, valid.send.size)
        assertTrue(valid.send.single().contains(winB))
        assertTrue(feed.retryWindow(newRetry).send.isEmpty())
    }

    @Test
    fun eofRevokesAuthorityImmediatelyBeforeSshCleanupFinishes() {
        val (mac, connect) = newMac()
        val releaseExit = CountDownLatch(1)
        val eofSent = CountDownLatch(1)
        val writeRef = java.util.concurrent.atomic.AtomicReference<((String) -> Unit)?>(null)
        mac.onCatalogLine = { line, write, subIdx ->
            writeRef.set(write)
            when {
                line.startsWith("""{"hello"""") -> {
                    write(outerHello())
                    write(windowsFrame(winA to "Win A"))
                    true
                }
                line.contains(winA) && line.contains("\"hello\"") -> {
                    write(winHello(winA, "EA-$subIdx"))
                    write(winSnapshot(winA, "EA-$subIdx", "SA", "Alpha", status = "blocked"))
                    if (subIdx == 1) {
                        // После первого снапшота дождёмся сигнала eofSent, затем удержим exit-код канала (блокируя cleanup)
                        Thread {
                            if (eofSent.await(5, TimeUnit.SECONDS)) {
                                mac.eofCatalog?.invoke()
                                releaseExit.await(5, TimeUnit.SECONDS)
                                mac.closeCatalog?.invoke()
                            }
                        }.start()
                    }
                    true
                }
                else -> false
            }
        }

        val settlementsAfterEof = AtomicInteger(0)
        val afterEof = java.util.concurrent.atomic.AtomicBoolean(false)
        val stream = CatalogStream(connect, backoffMs = { 50 }).also { streams += it }
        val watch = HostWatch(
            connect = connect,
            onAlert = {},
            assumeAway = true,
            awayEveryMs = 100,
            acquire = { stream.also { it.start() } },
            release = { it.stop() },
            onWindowSettled = { _, _ -> if (afterEof.get()) settlementsAfterEof.incrementAndGet() },
            onWindowsListed = { _ -> if (afterEof.get()) settlementsAfterEof.incrementAndGet() },
        )
        watch.start()
        try {
            stream.await { it.status == CatalogStream.Status.Live && it.fresh && it.isFresh(winA) }
            afterEof.set(true)
            eofSent.countDown()

            // Пока exit канала ещё удерживается (cleanup не завершён!), состояние обязано уже снять авторитативность
            val revoked = stream.await { it.status is CatalogStream.Status.Retrying && !it.fresh && it.windows.isEmpty() }
            assertFalse(revoked.listed)
            assertTrue("кэшированная строка должна остаться приглушённой (stale)", revoked.rows.filterIsInstance<SessionRow.Item>().all { it.stale })
            assertEquals("во время cleanup не должно быть снятий уведомлений по старому каталогу", 0, settlementsAfterEof.get())
        } finally {
            releaseExit.countDown()
            watch.stop()
        }
    }

    @Test
    fun heldAwayProbeFromOldCatalogDoesNotAlertOnReplacementCatalog() {
        val (mac, connect) = newMac()
        val probe1Started = CountDownLatch(1)
        val releaseProbe1 = CountDownLatch(1)
        val probeCalls = AtomicInteger(0)
        val macFreeForB = java.util.concurrent.atomic.AtomicBoolean(false)

        mac.onAwayProbe = {
            val n = probeCalls.incrementAndGet()
            if (n == 1) {
                probe1Started.countDown()
                releaseProbe1.await(10, TimeUnit.SECONDS)
                "agdroid-away 1 0 none" // старый ответ: мак был свободен во время каталога A
            } else {
                if (macFreeForB.get()) "agdroid-away 1 0 none" else "agdroid-away 0 3 none"
            }
        }

        mac.onCatalogLine = { line, write, subIdx ->
            when {
                line.startsWith("""{"hello"""") -> {
                    write(outerHello())
                    if (subIdx == 1) write(windowsFrame(winA to "Win A"))
                    else write(windowsFrame(winB to "Win B"))
                    true
                }
                line.contains(winA) && line.contains("\"hello\"") -> {
                    write(winHello(winA, "EA-1"))
                    write(winSnapshot(winA, "EA-1", "SA", "Alpha", status = "blocked"))
                    true
                }
                line.contains(winB) && line.contains("\"hello\"") -> {
                    write(winHello(winB, "EB-2"))
                    write(winSnapshot(winB, "EB-2", "SB", "Beta", status = "blocked"))
                    true
                }
                else -> false
            }
        }

        val alerts = CopyOnWriteArrayList<AlertRules.Alert>()
        val probeEvaluations = java.util.concurrent.LinkedBlockingQueue<Boolean>()
        val stream = CatalogStream(connect, backoffMs = { 50 }).also { streams += it }
        val watch = HostWatch(
            connect = connect,
            onAlert = { alerts += it },
            assumeAway = false,
            awayEveryMs = 50,
            acquire = { stream.also { it.start() } },
            release = { it.stop() },
            onProbeEvaluated = { probeEvaluations += it },
        )
        watch.start()
        try {
            // 1. Каталог A загружен, первая проверка «мак свободен» запущена и удерживается
            stream.await { it.status == CatalogStream.Status.Live && it.isFresh(winA) }
            assertTrue("первая проверка away должна стартовать", probe1Started.await(5, TimeUnit.SECONDS))

            // 2. Переподключаемся к новому каталогу B со свежей blocked-сессией SB, пока мак занят
            mac.closeCatalog!!()
            stream.await { mac.subscribes.get() >= 2 && it.status == CatalogStream.Status.Live && it.isFresh(winB) }

            // 3. Отпускаем старый away=true ответ от каталога A и ждём барьер его обработки + пробу B (busy=false)
            releaseProbe1.countDown()
            assertEquals(true, probeEvaluations.poll(5, TimeUnit.SECONDS))
            assertEquals(false, probeEvaluations.poll(5, TimeUnit.SECONDS))
            assertTrue("старый away=true ответ от A не должен будить B: $alerts", alerts.isEmpty())

            // 4. Теперь мак действительно становится свободен для B → ровно одно уведомление по SB
            macFreeForB.set(true)
            val alertDeadline = System.currentTimeMillis() + 5_000
            while (alerts.isEmpty() && System.currentTimeMillis() < alertDeadline) {
                probeEvaluations.poll(100, TimeUnit.MILLISECONDS)
            }
            assertEquals(listOf("SB"), alerts.map { it.sessionId })
        } finally {
            releaseProbe1.countDown()
            watch.stop()
        }
    }

    @Test
    fun heldResubscribeHelloPublishesRevocationBeforeWrite() {
        val (mac, connect) = newMac()
        val resubWriteStarted = CountDownLatch(1)
        val releaseResubWrite = CountDownLatch(1)
        val asksB = AtomicInteger(0)

        mac.onCatalogLine = { line, write, _ ->
            when {
                line.startsWith("""{"hello"""") -> {
                    write(outerHello())
                    write(windowsFrame(winA to "Win A", winB to "Win B"))
                    true
                }
                line.contains(winA) && line.contains("\"hello\"") -> {
                    write(winHello(winA, "EA")); write(winSnapshot(winA, "EA", "SA", "Alpha", status = "active")); true
                }
                line.contains(winB) && line.contains("\"hello\"") -> {
                    val n = asksB.incrementAndGet()
                    write(winHello(winB, "EB-$n")); write(winSnapshot(winB, "EB-$n", "SB", "Beta", status = "blocked")); true
                }
                else -> false
            }
        }

        val writeCallsB = AtomicInteger(0)
        val stream = CatalogStream(
            connect = connect,
            backoffMs = { 50 },
            writeLine = { out, line ->
                if (line.contains(winB) && line.contains("\"hello\"") && writeCallsB.incrementAndGet() == 2) {
                    resubWriteStarted.countDown()
                    releaseResubWrite.await(10, TimeUnit.SECONDS)
                }
                out.write((line + "\n").toByteArray()); out.flush()
            },
        ).also { streams += it; it.start() }

        try {
            stream.await { it.status == CatalogStream.Status.Live && it.fresh && it.isFresh(winB) }
            // Разрыв rev на B → resubscribe hello блокируется на записи в сеть
            mac.catalogOut!!(wrap(winB, """{"epoch":"EB-1","kind":"catalog.skip","rev":99}"""))
            assertTrue("resubscribe hello должен дойти до writeLine", resubWriteStarted.await(5, TimeUnit.SECONDS))

            // ПОКА запись resubscribe hello ещё заблокирована, публичное состояние УЖЕ сняло свежесть B!
            val duringWrite = stream.state.value
            assertFalse("B уже должно быть несвежим до завершения сетевой записи", duringWrite.isFresh(winB))
            assertTrue(winB in duringWrite.pendingWindows)
            assertTrue(duringWrite.isFresh(winA))
            assertTrue(duringWrite.rows.filterIsInstance<SessionRow.Item>().any { it.session.id == "SB" && it.stale })

            releaseResubWrite.countDown()
            stream.await { it.status == CatalogStream.Status.Live && it.fresh && it.isFresh(winB) }
        } finally {
            releaseResubWrite.countDown()
        }
    }

    @Test
    fun eofDuringHeldRetryWritePublishesRevocationImmediately() {
        val (mac, connect) = newMac()
        val retryWriteStarted = CountDownLatch(1)
        val releaseRetryWrite = CountDownLatch(1)
        val asksB = AtomicInteger(0)

        mac.onCatalogLine = { line, write, _ ->
            when {
                line.startsWith("""{"hello"""") -> {
                    write(outerHello())
                    write(windowsFrame(winA to "Win A", winB to "Win B"))
                    true
                }
                line.contains(winA) && line.contains("\"hello\"") -> {
                    write(winHello(winA, "EA")); write(winSnapshot(winA, "EA", "SA", "Alpha", status = "active")); true
                }
                line.contains(winB) && line.contains("\"hello\"") -> {
                    if (asksB.incrementAndGet() == 1) write(winRefused(winB, "closed temporarily", final = false))
                    true
                }
                else -> false
            }
        }

        val writeCallsB = AtomicInteger(0)
        val stream = CatalogStream(
            connect = connect,
            backoffMs = { 50 },
            windowRetryMs = { 40 },
            writeLine = { out, line ->
                if (line.contains(winB) && line.contains("\"hello\"") && writeCallsB.incrementAndGet() == 2) {
                    retryWriteStarted.countDown()
                    releaseRetryWrite.await(10, TimeUnit.SECONDS)
                }
                out.write((line + "\n").toByteArray()); out.flush()
            },
        ).also { streams += it; it.start() }

        try {
            stream.await { it.status == CatalogStream.Status.Live && it.isFresh(winA) }
            assertTrue("запланированный retry должен дойти до writeLine", retryWriteStarted.await(5, TimeUnit.SECONDS))

            // Шлём EOF, пока retry-поток заблокирован внутри writeLine (не держит feedLock!)
            mac.eofCatalog!!()
            val revoked = stream.await(5) { it.status is CatalogStream.Status.Retrying && !it.fresh && it.windows.isEmpty() }
            assertFalse(revoked.listed)
            assertTrue(revoked.rows.filterIsInstance<SessionRow.Item>().all { it.stale })
        } finally {
            releaseRetryWrite.countDown()
            mac.closeCatalog?.invoke()
        }
    }

    @Test
    fun heldCollectorSettlementDoesNotAllowStaleProbeOrSettlementAfterRevocation() {
        val snapA = CatalogSnapshot("EA", 1, workspaces = listOf(
            CatalogWorkspace("WA", "api", sessions = listOf(CatalogSession("SA", "Alpha", status = CatalogStatus("blocked"), panes = listOf(CatalogPane("PA", "d"))))),
        ))
        val winAObj = MacFeed.Window(winA, "Win A")
        val catAFresh = MacFeed.WindowCatalog(winAObj, snapA, fresh = true, admissionId = 1L)
        val liveState = CatalogStream.State(
            status = CatalogStream.Status.Live,
            rows = SessionList.buildCatalogs(listOf(catAFresh)),
            fresh = true,
            windows = listOf(winAObj to snapA),
            listed = true,
            listedWindows = listOf(winAObj),
            catalogs = listOf(catAFresh),
            streamGeneration = 1,
        )
        val revokedState = liveState.copy(
            status = CatalogStream.Status.Retrying(UiText.raw("eof")),
            fresh = false,
            windows = emptyList(),
            listed = false,
            catalogs = listOf(catAFresh.copy(fresh = false)),
            rows = SessionList.buildCatalogs(listOf(catAFresh.copy(fresh = false))),
            streamGeneration = 2,
        )

        val flow = kotlinx.coroutines.flow.MutableStateFlow(liveState)
        val settleEntered = CountDownLatch(1)
        val releaseSettle = CountDownLatch(1)
        val probeStarted = CountDownLatch(1)
        val releaseProbe = CountDownLatch(1)
        val probeDone = CountDownLatch(1)
        val alerts = CopyOnWriteArrayList<AlertRules.Alert>()
        val legacySettled = AtomicInteger(0)
        val processedRevoked = CountDownLatch(1)

        val watch = HostWatch(
            connect = { error("unused") },
            onAlert = { alerts += it },
            assumeAway = false,
            awayEveryMs = 30,
            onWindowSettled = { _, _ ->
                settleEntered.countDown()
                releaseSettle.await(10, TimeUnit.SECONDS)
            },
            onSettled = { legacySettled.incrementAndGet() },
            externalStates = flow,
            probeAway = {
                probeStarted.countDown()
                releaseProbe.await(10, TimeUnit.SECONDS)
                true
            },
            onProbeEvaluated = { probeDone.countDown() },
            onStateProcessed = { st -> if (st === revokedState) processedRevoked.countDown() },
        )
        watch.start()
        try {
            assertTrue(settleEntered.await(5, TimeUnit.SECONDS))
            assertTrue(probeStarted.await(5, TimeUnit.SECONDS))

            // Пока коллектор застрял в onWindowSettled, публикуем отозванное состояние!
            flow.value = revokedState

            // Отпускаем старый away=true ответ пробы → проверка против live flow.value отклоняет его!
            releaseProbe.countDown()
            assertTrue(probeDone.await(5, TimeUnit.SECONDS))
            assertTrue("устаревшая проба не должна сработать после отзыва авторитативности", alerts.isEmpty())

            // Отпускаем коллектор и дренируем его до завершения обработки revokedState, затем проверяем legacySettled
            releaseSettle.countDown()
            assertTrue("коллектор должен дойти до revokedState", processedRevoked.await(5, TimeUnit.SECONDS))
            assertEquals("устаревшее onSettled не должно выполняться после отзыва", 0, legacySettled.get())
        } finally {
            releaseProbe.countDown()
            releaseSettle.countDown()
            watch.stop()
        }
    }

    @Test
    fun sameEpochReplacementRejectsStaleProbeFromPriorAdmission() {
        val snapB = CatalogSnapshot("EB-SAME", 1, workspaces = listOf(
            CatalogWorkspace("WB", "web", sessions = listOf(CatalogSession("SB", "Beta", status = CatalogStatus("blocked"), panes = listOf(CatalogPane("PB", "d"))))),
        ))
        val winBObj = MacFeed.Window(winB, "Win B")
        fun stateFor(admissionId: Long) = CatalogStream.State(
            status = CatalogStream.Status.Live,
            rows = SessionList.buildCatalogs(listOf(MacFeed.WindowCatalog(winBObj, snapB, fresh = true, admissionId = admissionId))),
            fresh = true,
            windows = listOf(winBObj to snapB),
            listed = true,
            listedWindows = listOf(winBObj),
            catalogs = listOf(MacFeed.WindowCatalog(winBObj, snapB, fresh = true, admissionId = admissionId)),
            streamGeneration = 1,
        )

        val flow = kotlinx.coroutines.flow.MutableStateFlow(stateFor(admissionId = 1L))
        val probe1Started = CountDownLatch(1)
        val releaseProbe1 = CountDownLatch(1)
        val probe2Allow = java.util.concurrent.atomic.AtomicBoolean(false)
        val probeCalls = AtomicInteger(0)
        val probeEvalQueue = java.util.concurrent.LinkedBlockingQueue<Boolean>()
        val alertLatch = CountDownLatch(1)
        val alerts = CopyOnWriteArrayList<AlertRules.Alert>()

        val watch = HostWatch(
            connect = { error("unused") },
            onAlert = { alerts += it; alertLatch.countDown() },
            assumeAway = false,
            awayEveryMs = 30,
            externalStates = flow,
            probeAway = {
                if (probeCalls.incrementAndGet() == 1) {
                    probe1Started.countDown()
                    releaseProbe1.await(10, TimeUnit.SECONDS)
                    true // старый ответ для admissionId=1
                } else {
                    probe2Allow.get()
                }
            },
            onProbeEvaluated = { probeEvalQueue += it },
        )
        watch.start()
        try {
            assertTrue(probe1Started.await(5, TimeUnit.SECONDS))

            // Переподписка того же окна B с тем же epoch="EB-SAME" и тем же sessionId="SB", но новым admissionId=2!
            flow.value = stateFor(admissionId = 2L)

            // Старая проба (admissionId=1) отпускается → должна быть отклонена, а затем проба 2 с busy=false тоже молчит
            releaseProbe1.countDown()
            assertEquals(true, probeEvalQueue.poll(5, TimeUnit.SECONDS))
            assertEquals(false, probeEvalQueue.poll(5, TimeUnit.SECONDS))
            assertTrue("проба прошлого admissionId не должна будить новую замену с тем же epoch", alerts.isEmpty())

            // Теперь реальная проба для admissionId=2 возвращает true → ровно одно уведомление
            probe2Allow.set(true)
            assertTrue(alertLatch.await(5, TimeUnit.SECONDS))
            assertEquals(listOf("SB"), alerts.map { it.sessionId })
        } finally {
            releaseProbe1.countDown()
            watch.stop()
        }
    }

    @Test
    fun cooldownAndForegroundSuppressionAreScopedByHostWindowAndSession() {
        val snapA = CatalogSnapshot("EA", 1, workspaces = listOf(
            CatalogWorkspace("WA", "api", sessions = listOf(CatalogSession("DUP", "SameA", status = CatalogStatus("blocked"), panes = listOf(CatalogPane("PA", "d"))))),
        ))
        val snapB = CatalogSnapshot("EB", 1, workspaces = listOf(
            CatalogWorkspace("WB", "web", sessions = listOf(CatalogSession("DUP", "SameB", status = CatalogStatus("blocked"), panes = listOf(CatalogPane("PB", "d"))))),
        ))
        val winAObj = MacFeed.Window(winA, "Win A")
        val winBObj = MacFeed.Window(winB, "Win B")
        val cats = listOf(
            MacFeed.WindowCatalog(winAObj, snapA, fresh = true, admissionId = 1L),
            MacFeed.WindowCatalog(winBObj, snapB, fresh = true, admissionId = 2L),
        )
        val state = CatalogStream.State(
            status = CatalogStream.Status.Live,
            rows = SessionList.buildCatalogs(cats),
            fresh = true,
            windows = listOf(winAObj to snapA, winBObj to snapB),
            listed = true,
            listedWindows = listOf(winAObj, winBObj),
            catalogs = cats,
            streamGeneration = 1,
        )

        // 1. Одновременно blocked A и B с общим id "DUP": cooldown окна A не глушит B!
        val bothAlerts = CopyOnWriteArrayList<AlertRules.Alert>()
        val bothLatch = CountDownLatch(2)
        val w1 = HostWatch(
            connect = { error("unused") },
            onAlert = { bothAlerts += it; bothLatch.countDown() },
            assumeAway = true,
            externalStates = kotlinx.coroutines.flow.MutableStateFlow(state),
        )
        w1.start()
        try {
            assertTrue("должны сработать оба окна A и B с одинаковым sessionId", bothLatch.await(5, TimeUnit.SECONDS))
            assertEquals(setOf(winA to "DUP", winB to "DUP"), bothAlerts.map { it.window to it.sessionId }.toSet())
        } finally { w1.stop() }

        // 2. Открыта (host1, winA, DUP) на переднем плане → глушит только (host1, winA, DUP),
        // а (host1, winB, DUP) и (host2, winA, DUP) получают уведомления!
        val prevTarget = dev.agdroid.service.Watching.target
        dev.agdroid.service.Watching.target = dev.agdroid.service.Watching.Target("me@host1:22", winA, "DUP")
        val host1Alerts = CopyOnWriteArrayList<AlertRules.Alert>()
        val host2Alerts = CopyOnWriteArrayList<AlertRules.Alert>()
        val host1Latch = CountDownLatch(1)
        val host2Latch = CountDownLatch(2)
        val wh1 = HostWatch(
            connect = { error("unused") },
            onAlert = { host1Alerts += it; host1Latch.countDown() },
            isWatching = { win, sid -> dev.agdroid.service.Watching.isWatching("me@host1:22", win, sid) },
            assumeAway = true,
            externalStates = kotlinx.coroutines.flow.MutableStateFlow(state),
        )
        val wh2 = HostWatch(
            connect = { error("unused") },
            onAlert = { host2Alerts += it; host2Latch.countDown() },
            isWatching = { win, sid -> dev.agdroid.service.Watching.isWatching("me@host2:22", win, sid) },
            assumeAway = true,
            externalStates = kotlinx.coroutines.flow.MutableStateFlow(state),
        )
        wh1.start(); wh2.start()
        try {
            assertTrue(host1Latch.await(5, TimeUnit.SECONDS))
            assertTrue(host2Latch.await(5, TimeUnit.SECONDS))
            assertEquals(listOf(winB to "DUP"), host1Alerts.map { it.window to it.sessionId })
            assertEquals(setOf(winA to "DUP", winB to "DUP"), host2Alerts.map { it.window to it.sessionId }.toSet())
        } finally {
            wh1.stop(); wh2.stop()
            dev.agdroid.service.Watching.target = prevTarget
        }
    }

    @Test
    fun refreshRecoversFinalWindowRefusalWhileSiblingWindowIsLive() {
        val (mac, connect) = newMac()
        mac.onCatalogLine = { line, write, subIdx ->
            when {
                line.startsWith("""{"hello"""") -> {
                    write(outerHello())
                    write(windowsFrame(winA to "Win A", winB to "Win B"))
                    true
                }
                line.contains(winA) && line.contains("\"hello\"") -> {
                    write(winHello(winA, "EA-$subIdx"))
                    write(winSnapshot(winA, "EA-$subIdx", "SA", "Alpha", status = "active"))
                    true
                }
                line.contains(winB) && line.contains("\"hello\"") -> {
                    if (subIdx == 1) {
                        write(winRefused(winB, "window B disabled", final = true))
                    } else {
                        write(winHello(winB, "EB-$subIdx"))
                        write(winSnapshot(winB, "EB-$subIdx", "SB", "Beta", status = "completed"))
                    }
                    true
                }
                else -> false
            }
        }

        val stream = CatalogStream(connect, backoffMs = { 60_000 }).also { streams += it; it.start() }
        // На первом стриме A живое, а B в финальном отказе
        val initial = stream.await {
            it.status == CatalogStream.Status.Live &&
                it.isFresh(winA) &&
                it.refused.any { (w, _) -> w.id == winB }
        }
        assertFalse(initial.isFresh(winB))

        // Пользователь жмёт Refresh (retryNow) при живом стриме → стрим сразу переоткрывается и B успешно подписывается!
        stream.retryNow()
        val recovered = stream.await {
            mac.subscribes.get() >= 2 &&
                it.status == CatalogStream.Status.Live &&
                it.fresh &&
                it.isFresh(winA) &&
                it.isFresh(winB)
        }
        assertTrue(recovered.refused.isEmpty())
    }

    @Test
    fun heldChannelOpenDropsStaleMutationAndHeldAnswerExecDropsStalePayloadWhileFreshAWorks() {
        val (mac, connect) = newMac()
        val openEntered = CountDownLatch(1)
        val releaseOpen = CountDownLatch(1)
        val holdNextOpen = java.util.concurrent.atomic.AtomicBoolean(false)
        mac.onChannelOpen = {
            if (holdNextOpen.compareAndSet(true, false)) {
                openEntered.countDown()
                releaseOpen.await(10, TimeUnit.SECONDS)
            }
        }

        val bFresh = java.util.concurrent.atomic.AtomicBoolean(true)
        val conn = connect()
        try {
            // 1. Удерживаем реальный SSH CHANNEL_OPEN для команды B; пока OPEN висит, отзываем B → CommandDenied, 0 exec для B!
            holdNextOpen.set(true)
            val deniedRef = java.util.concurrent.atomic.AtomicReference<Throwable?>()
            val workerDone = CountDownLatch(1)
            Thread {
                try {
                    conn.sessionAction(
                        SessionAction.renameArguments("SB", winB),
                        listOf("NewB"),
                        beforeExec = { if (bFresh.get()) null else "window B catching up" },
                    )
                } catch (t: Throwable) {
                    deniedRef.set(t)
                } finally {
                    workerDone.countDown()
                }
            }.start()

            assertTrue("SSH CHANNEL_OPEN должен дойти до сервера", openEntered.await(5, TimeUnit.SECONDS))
            bFresh.set(false)
            releaseOpen.countDown()
            assertTrue(workerDone.await(5, TimeUnit.SECONDS))
            assertTrue("ожидали CommandDenied, получили: ${deniedRef.get()}", deniedRef.get() is dev.agdroid.ssh.CommandDenied)
            assertTrue("EXEC для устаревшего B не должен дойти до мака: ${mac.sessionCommands}", mac.sessionCommands.isEmpty())

            // Контроль: свежее окно A в этот же момент успешно отправляет команду!
            val okA = conn.sessionAction(
                SessionAction.renameArguments("SA", winA),
                listOf("NewA"),
                beforeExec = { null },
            )
            assertTrue("свежая команда A должна пройти: $okA", okA is ActionReply.Ok)
            assertEquals(1, mac.sessionCommands.size)
            assertTrue(mac.sessionCommands.single().contains("--target SA --window $winA"))

            // 2. Удерживаем реальный SSH EXEC для question answer; пока EXEC висит, вопрос B меняется → CommandDenied, 0 байт payload!
            val execEntered = CountDownLatch(1)
            val releaseExec = CountDownLatch(1)
            val qValid = java.util.concurrent.atomic.AtomicBoolean(true)
            mac.onAnswerExecStart = {
                execEntered.countDown()
                releaseExec.await(10, TimeUnit.SECONDS)
            }
            val ansDenied = java.util.concurrent.atomic.AtomicReference<Throwable?>()
            val ansDone = CountDownLatch(1)
            val payload = catalogJson.parseToJsonElement("""{"id":"qB","button":"y"}""") as kotlinx.serialization.json.JsonObject
            Thread {
                try {
                    conn.answerQuestion(
                        "PB",
                        payload,
                        beforeExec = { null },
                        beforeStdin = { if (qValid.get()) null else "question changed" },
                    )
                } catch (t: Throwable) {
                    ansDenied.set(t)
                } finally {
                    ansDone.countDown()
                }
            }.start()

            assertTrue("EXEC ответа должен дойти до сервера", execEntered.await(5, TimeUnit.SECONDS))
            qValid.set(false)
            releaseExec.countDown()
            assertTrue(ansDone.await(5, TimeUnit.SECONDS))
            assertTrue("ожидали CommandDenied (не Unknown!), получили: ${ansDenied.get()}", ansDenied.get() is dev.agdroid.ssh.CommandDenied)
            assertTrue("полезная нагрузка ответа не должна была записаться в stdin: ${mac.answers}", mac.answers.isEmpty())
        } finally {
            releaseOpen.countDown()
            conn.close()
        }
    }

    @Test
    fun dockBridgeRejectsRequestImmediatelyWhenWindowLosesAuthorityWhileMainIsHeld() {
        val (mac, connect) = newMac()
        mac.pageTokens += "TOK-B"
        mac.pageAttachReply = """{"ok":true,"result":{"companionPage":{"browse":false,"identity":"panel.html","javascript":false,"navigation":false,"page":"PB","persistent":false,"source":{"file":{"path":"/p/panel.html"}},"token":"TOK-B"}}}"""
        val bBridgeAllowed = java.util.concurrent.atomic.AtomicBoolean(true)
        val link = dev.agdroid.ssh.PageLink(
            connect = connect,
            session = winB,
            claim = PageAttach.panelArgs(winB),
            expectPage = "PB",
            admitBridge = { if (bBridgeAllowed.get()) null else "window B catching up" },
        )
        link.start()
        try {
            val deadline = System.currentTimeMillis() + 5_000
            while (link.state.value !is dev.agdroid.ssh.PageLink.Phase.Live && System.currentTimeMillis() < deadline) {
                Thread.sleep(20)
            }
            assertTrue("ожидали Live, получили: ${link.state.value}", link.state.value is dev.agdroid.ssh.PageLink.Phase.Live)

            // Пока B свежее — bridge работает (контроль)
            assertEquals("""{"ok":true}""", link.bridge("""{"cmd":"session.notify"}"""))
            assertEquals(1, mac.pageRequests.size)

            // Пока Main не пересобирал WebView, B теряет авторитативность → bridge-воркер обязан отклонить запрос без отправки на мак
            bBridgeAllowed.set(false)
            val err = runCatching { link.bridge("""{"cmd":"session.notify"}""") }.exceptionOrNull()
            assertTrue("ожидали PageServeClient.Failed, получили: $err", err is dev.agdroid.ssh.PageServeClient.Failed)
            assertEquals("после отзыва B новых bridge-запросов не должно уйти на мак", 1, mac.pageRequests.size)
        } finally {
            link.close()
        }
    }

    @Test
    fun blockedRetryWriteFollowedByPingStillAllowsReaderToObserveEofAndRevokeA() {
        val (mac, connect) = newMac()
        val retryWriteStarted = CountDownLatch(1)
        val releaseRetryWrite = CountDownLatch(1)
        val asksB = AtomicInteger(0)

        mac.onCatalogLine = { line, write, _ ->
            when {
                line.startsWith("""{"hello"""") -> {
                    write(outerHello())
                    write(windowsFrame(winA to "Win A", winB to "Win B"))
                    true
                }
                line.contains(winA) && line.contains("\"hello\"") -> {
                    write(winHello(winA, "EA")); write(winSnapshot(winA, "EA", "SA", "Alpha", status = "active")); true
                }
                line.contains(winB) && line.contains("\"hello\"") -> {
                    if (asksB.incrementAndGet() == 1) write(winRefused(winB, "closed temporarily", final = false))
                    true
                }
                else -> false
            }
        }

        val writeCallsB = AtomicInteger(0)
        val stream = CatalogStream(
            connect = connect,
            backoffMs = { 50 },
            windowRetryMs = { 40 },
            writeLine = { out, line ->
                if (line.contains(winB) && line.contains("\"hello\"") && writeCallsB.incrementAndGet() == 2) {
                    retryWriteStarted.countDown()
                    releaseRetryWrite.await(10, TimeUnit.SECONDS)
                }
                out.write((line + "\n").toByteArray()); out.flush()
            },
        ).also { streams += it; it.start() }

        try {
            stream.await { it.status == CatalogStream.Status.Live && it.isFresh(winA) }
            assertTrue("запланированный retry B должен дойти до writeLine", retryWriteStarted.await(5, TimeUnit.SECONDS))

            // Вставляем обычный ping ДО EOF: читатель НЕ должен застрять на мониторе записи при постановке ack в очередь!
            mac.catalogOut!!("""{"kind":"ping"}""")
            mac.eofCatalog!!()

            // Пока запись retry B всё ещё удерживается, A УЖЕ должно стать несвежим и неактивным!
            val revoked = stream.await(5) { it.status is CatalogStream.Status.Retrying && !it.fresh && it.windows.isEmpty() }
            assertFalse(revoked.isFresh(winA))
            assertTrue(revoked.rows.filterIsInstance<SessionRow.Item>().all { it.stale })
        } finally {
            releaseRetryWrite.countDown()
            mac.closeCatalog?.invoke()
        }
    }

    @Test
    fun refreshRevokesAuthorityOffMainWhileSessionCloseIsHeld() {
        val (mac, connect) = newMac()
        val closeEntered = CountDownLatch(1)
        val releaseClose = CountDownLatch(1)
        val holdFirstClose = java.util.concurrent.atomic.AtomicBoolean(true)

        mac.onCatalogLine = { line, write, subIdx ->
            when {
                line.startsWith("""{"hello"""") -> {
                    write(outerHello())
                    write(windowsFrame(winA to "Win A", winB to "Win B"))
                    true
                }
                line.contains(winA) && line.contains("\"hello\"") -> {
                    write(winHello(winA, "EA-$subIdx")); write(winSnapshot(winA, "EA-$subIdx", "SA", "Alpha", status = "active")); true
                }
                line.contains(winB) && line.contains("\"hello\"") -> {
                    if (subIdx == 1) write(winRefused(winB, "final refusal", final = true))
                    else { write(winHello(winB, "EB-$subIdx")); write(winSnapshot(winB, "EB-$subIdx", "SB", "Beta", status = "completed")) }
                    true
                }
                else -> false
            }
        }

        val stream = CatalogStream(
            connect = connect,
            backoffMs = { 60_000 },
            closeSession = { s ->
                if (holdFirstClose.compareAndSet(true, false)) {
                    closeEntered.countDown()
                    releaseClose.await(10, TimeUnit.SECONDS)
                }
                s.close()
            },
        ).also { streams += it; it.start() }

        try {
            stream.await { it.status == CatalogStream.Status.Live && it.isFresh(winA) && it.refused.any { (w, _) -> w.id == winB } }

            // Вызываем Refresh: возвращается СРАЗУ (не ждёт closeSession!) и уже снял авторитативность A!
            val returned = CountDownLatch(1)
            Thread { stream.retryNow(); returned.countDown() }.start()
            assertTrue("retryNow не должен блокировать вызывающий поток на session.close()", returned.await(1, TimeUnit.SECONDS))
            assertTrue("фоновое закрытие должно стартовать", closeEntered.await(5, TimeUnit.SECONDS))
            val immediatelyAfter = stream.state.value
            assertFalse("авторитативность A должна быть снята немедленно при Refresh", immediatelyAfter.isFresh(winA))
            assertTrue(immediatelyAfter.windows.isEmpty())

            releaseClose.countDown()
            stream.await { mac.subscribes.get() >= 2 && it.status == CatalogStream.Status.Live && it.fresh && it.isFresh(winB) }
        } finally {
            releaseClose.countDown()
        }
    }

    @Test
    fun sameAdmissionDeltaDropsObsoleteStagedAlertAndUncommittedReplacementStillAlerts() {
        val qA = CatalogQuestion(catalogJson.parseToJsonElement("""{"id":"qA","title":"QA","owner":0}""") as kotlinx.serialization.json.JsonObject, "PA")
        val qB1 = CatalogQuestion(catalogJson.parseToJsonElement("""{"id":"qB1","title":"QB1","owner":0}""") as kotlinx.serialization.json.JsonObject, "PB")
        val qB2 = CatalogQuestion(catalogJson.parseToJsonElement("""{"id":"qB2","title":"QB2","owner":0}""") as kotlinx.serialization.json.JsonObject, "PB")
        val winAObj = MacFeed.Window(winA, "Win A")
        val winBObj = MacFeed.Window(winB, "Win B")

        fun snap(id: String, q: CatalogQuestion?, status: String? = null) = CatalogSnapshot(
            "E-$id", 1,
            workspaces = listOf(
                CatalogWorkspace("W-$id", "w", sessions = listOf(
                    CatalogSession(id, id, status = status?.let { CatalogStatus(it) }, question = q, panes = listOf(CatalogPane("P-$id", "d"))),
                )),
            ),
        )

        fun buildSt(catA: MacFeed.WindowCatalog, catB: MacFeed.WindowCatalog): CatalogStream.State {
            val cats = listOf(catA, catB)
            return CatalogStream.State(
                status = CatalogStream.Status.Live,
                rows = SessionList.buildCatalogs(cats),
                fresh = cats.all { it.fresh },
                windows = cats.mapNotNull { c -> if (c.fresh && c.snapshot != null) c.window to c.snapshot else null },
                listed = true,
                listedWindows = cats.map { it.window },
                catalogs = cats,
                streamGeneration = 1,
            )
        }

        // Часть 1: та же admissionId, но дельта (changeSeq 1 -> 2) меняет вопрос B с qB1 на qB2, пока коллбек A удерживается
        val st1 = buildSt(
            MacFeed.WindowCatalog(winAObj, snap("SA", qA), fresh = true, admissionId = 1L, changeSeq = 1L),
            MacFeed.WindowCatalog(winBObj, snap("SB", qB1), fresh = true, admissionId = 2L, changeSeq = 1L),
        )
        val st2Delta = buildSt(
            MacFeed.WindowCatalog(winAObj, snap("SA", qA), fresh = true, admissionId = 1L, changeSeq = 1L),
            MacFeed.WindowCatalog(winBObj, snap("SB", qB2), fresh = true, admissionId = 2L, changeSeq = 2L),
        )
        val flow = kotlinx.coroutines.flow.MutableStateFlow(st1)
        val aEntered = CountDownLatch(1)
        val releaseA = CountDownLatch(1)
        val alerts = CopyOnWriteArrayList<AlertRules.Alert>()
        val gotQ2 = CountDownLatch(1)
        val w1 = HostWatch(
            connect = { error("unused") },
            onAlert = { a ->
                alerts += a
                if (a.sessionId == "SA") { aEntered.countDown(); releaseA.await(10, TimeUnit.SECONDS) }
                if (a.questionId == "qB2") gotQ2.countDown()
            },
            assumeAway = true,
            externalStates = flow,
        )
        w1.start()
        try {
            assertTrue(aEntered.await(5, TimeUnit.SECONDS))
            flow.value = st2Delta
            releaseA.countDown()
            assertTrue("после дельты должен прийти новый qB2", gotQ2.await(5, TimeUnit.SECONDS))
            assertTrue("устаревший qB1 после дельты не должен отправляться: $alerts", alerts.none { it.questionId == "qB1" })
            assertEquals(listOf("qA", "qB2"), alerts.map { it.questionId })
        } finally { releaseA.countDown(); w1.stop() }

        // Часть 2: замена целым снапшотом (admissionId 2 -> 3), где B всё ещё ждёт → незафиксированный кандидат НЕ глушит замену!
        val stWhole1 = buildSt(
            MacFeed.WindowCatalog(winAObj, snap("SA", qA), fresh = true, admissionId = 1L, changeSeq = 1L),
            MacFeed.WindowCatalog(winBObj, snap("SB", null, status = "blocked"), fresh = true, admissionId = 2L, changeSeq = 2L),
        )
        val stWhole2 = buildSt(
            MacFeed.WindowCatalog(winAObj, snap("SA", qA), fresh = true, admissionId = 1L, changeSeq = 1L),
            MacFeed.WindowCatalog(winBObj, snap("SB", null, status = "blocked"), fresh = true, admissionId = 3L, changeSeq = 3L),
        )
        val flow2 = kotlinx.coroutines.flow.MutableStateFlow(stWhole1)
        val aEntered2 = CountDownLatch(1)
        val releaseA2 = CountDownLatch(1)
        val gotB = CountDownLatch(1)
        val alerts2 = CopyOnWriteArrayList<AlertRules.Alert>()
        val w2 = HostWatch(
            connect = { error("unused") },
            onAlert = { a ->
                alerts2 += a
                if (a.sessionId == "SA") { aEntered2.countDown(); releaseA2.await(10, TimeUnit.SECONDS) }
                if (a.sessionId == "SB") gotB.countDown()
            },
            assumeAway = true,
            externalStates = flow2,
        )
        w2.start()
        try {
            assertTrue(aEntered2.await(5, TimeUnit.SECONDS))
            flow2.value = stWhole2
            releaseA2.countDown()
            assertTrue("заменивший целый снапшот B обязан отправить уведомление, а не заглохнуть", gotB.await(5, TimeUnit.SECONDS))
            assertEquals(listOf("SA", "SB"), alerts2.map { it.sessionId })
        } finally { releaseA2.countDown(); w2.stop() }

        // Часть 3: удержанное снятие (onWindowSettled на A), пока дельта на B делает SB ждущей → старое снятие B с пустым waiting пропускается!
        val stIdle = buildSt(
            MacFeed.WindowCatalog(winAObj, snap("SA", null, status = "active"), fresh = true, admissionId = 1L, changeSeq = 1L),
            MacFeed.WindowCatalog(winBObj, snap("SB", null, status = "active"), fresh = true, admissionId = 2L, changeSeq = 1L),
        )
        val stBWaiting = buildSt(
            MacFeed.WindowCatalog(winAObj, snap("SA", null, status = "active"), fresh = true, admissionId = 1L, changeSeq = 1L),
            MacFeed.WindowCatalog(winBObj, snap("SB", qB1), fresh = true, admissionId = 2L, changeSeq = 2L),
        )
        val flow3 = kotlinx.coroutines.flow.MutableStateFlow(stIdle)
        val settleAEntered = CountDownLatch(1)
        val releaseSettleA = CountDownLatch(1)
        val bSettledWithSB = CountDownLatch(1)
        val bSettlements = CopyOnWriteArrayList<Set<String>>()
        val w3 = HostWatch(
            connect = { error("unused") },
            onAlert = {},
            assumeAway = true,
            onWindowSettled = { w, waiting ->
                if (w == winA && settleAEntered.count > 0) {
                    settleAEntered.countDown()
                    releaseSettleA.await(10, TimeUnit.SECONDS)
                }
                if (w == winB) {
                    bSettlements += waiting
                    if ("SB" in waiting) bSettledWithSB.countDown()
                }
            },
            externalStates = flow3,
        )
        w3.start()
        try {
            assertTrue(settleAEntered.await(5, TimeUnit.SECONDS))
            flow3.value = stBWaiting
            releaseSettleA.countDown()
            assertTrue(bSettledWithSB.await(5, TimeUnit.SECONDS))
            assertTrue("устаревшее пустое снятие для B не должно проскочить после дельты: $bSettlements", bSettlements.none { it.isEmpty() })
        } finally { releaseSettleA.countDown(); w3.stop() }
    }

    @Test
    fun awayProbeDoesNotConsumeUnrelatedNewQuestionWhileCollectorIsHeld() {
        val winAObj = MacFeed.Window(winA, "Win A")
        val winBObj = MacFeed.Window(winB, "Win B")
        val snapABlocked = CatalogSnapshot("EA", 1, workspaces = listOf(
            CatalogWorkspace("WA", "api", sessions = listOf(CatalogSession("SA", "Alpha", status = CatalogStatus("blocked"), panes = listOf(CatalogPane("PA", "d"))))),
        ))
        val snapBIdle = CatalogSnapshot("EB", 1, workspaces = listOf(
            CatalogWorkspace("WB", "web", sessions = listOf(CatalogSession("SB", "Beta", status = CatalogStatus("active"), panes = listOf(CatalogPane("PB", "d"))))),
        ))
        val qB = CatalogQuestion(catalogJson.parseToJsonElement("""{"id":"qB-new","title":"Deploy B?","owner":0}""") as kotlinx.serialization.json.JsonObject, "PB")
        val snapBQuestion = CatalogSnapshot("EB", 2, workspaces = listOf(
            CatalogWorkspace("WB", "web", sessions = listOf(CatalogSession("SB", "Beta", question = qB, panes = listOf(CatalogPane("PB", "d"))))),
        ))

        val st1 = CatalogStream.State(
            status = CatalogStream.Status.Live,
            rows = SessionList.buildCatalogs(listOf(
                MacFeed.WindowCatalog(winAObj, snapABlocked, fresh = true, admissionId = 1L, changeSeq = 1L),
                MacFeed.WindowCatalog(winBObj, snapBIdle, fresh = true, admissionId = 2L, changeSeq = 1L),
            )),
            fresh = true,
            windows = listOf(winAObj to snapABlocked, winBObj to snapBIdle),
            listed = true,
            listedWindows = listOf(winAObj, winBObj),
            catalogs = listOf(
                MacFeed.WindowCatalog(winAObj, snapABlocked, fresh = true, admissionId = 1L, changeSeq = 1L),
                MacFeed.WindowCatalog(winBObj, snapBIdle, fresh = true, admissionId = 2L, changeSeq = 1L),
            ),
            streamGeneration = 1,
        )
        val st2 = st1.copy(
            rows = SessionList.buildCatalogs(listOf(
                MacFeed.WindowCatalog(winAObj, snapABlocked, fresh = true, admissionId = 1L, changeSeq = 1L),
                MacFeed.WindowCatalog(winBObj, snapBQuestion, fresh = true, admissionId = 2L, changeSeq = 2L),
            )),
            windows = listOf(winAObj to snapABlocked, winBObj to snapBQuestion),
            catalogs = listOf(
                MacFeed.WindowCatalog(winAObj, snapABlocked, fresh = true, admissionId = 1L, changeSeq = 1L),
                MacFeed.WindowCatalog(winBObj, snapBQuestion, fresh = true, admissionId = 2L, changeSeq = 2L),
            ),
        )

        val flow = kotlinx.coroutines.flow.MutableStateFlow(st1)
        val collectorHeld = CountDownLatch(1)
        val releaseCollector = CountDownLatch(1)
        val probeStarted = CountDownLatch(1)
        val releaseProbe = CountDownLatch(1)
        val probeDone = CountDownLatch(1)
        val gotA = CountDownLatch(1)
        val gotB = CountDownLatch(1)
        val alerts = CopyOnWriteArrayList<AlertRules.Alert>()

        val watch = HostWatch(
            connect = { error("unused") },
            onAlert = { a ->
                alerts += a
                if (a.sessionId == "SA") gotA.countDown()
                if (a.sessionId == "SB") gotB.countDown()
            },
            assumeAway = false,
            awayEveryMs = 30,
            onWindowSettled = { w, _ ->
                if (w == winA && collectorHeld.count > 0) {
                    collectorHeld.countDown()
                    releaseCollector.await(10, TimeUnit.SECONDS)
                }
            },
            externalStates = flow,
            probeAway = {
                probeStarted.countDown()
                releaseProbe.await(10, TimeUnit.SECONDS)
                true
            },
            onProbeEvaluated = { probeDone.countDown() },
        )
        watch.start()
        try {
            // 1. Коллектор удерживается в onWindowSettled, пока A ждёт away-пробу; проба A стартует
            assertTrue(collectorHeld.await(5, TimeUnit.SECONDS))
            assertTrue(probeStarted.await(5, TimeUnit.SECONDS))

            // 2. В поток приходит новый прямой вопрос B, затем проба A завершается (away=true), пока коллектор всё ещё держится!
            flow.value = st2
            releaseProbe.countDown()
            assertTrue(probeDone.await(5, TimeUnit.SECONDS))
            assertTrue("проба A должна разбудить SA", gotA.await(5, TimeUnit.SECONDS))
            assertTrue("проба A не должна трогать новый вопрос B", alerts.none { it.sessionId == "SB" })

            // 3. Отпускаем коллектор → коллектор видит свежий нетронутый вопрос B и шлёт ровно одно уведомление по SB!
            releaseCollector.countDown()
            assertTrue("после освобождения коллектора обязан прийти вопрос B", gotB.await(5, TimeUnit.SECONDS))
            assertEquals(listOf("SA", "SB"), alerts.map { it.sessionId })
            assertEquals("qB-new", alerts.single { it.sessionId == "SB" }.questionId)
        } finally {
            releaseProbe.countDown()
            releaseCollector.countDown()
            watch.stop()
        }
    }

    @Test
    fun heldOldReaderFrameCannotRestoreAuthorityAfterRefreshWhilePhysicalCloseIsHeld() {
        val (mac, connect) = newMac()
        val oldFrameHeld = CountDownLatch(1)
        val releaseOldFrame = CountDownLatch(1)
        val releasePhysicalClose = CountDownLatch(1)
        val holdFirstClose = java.util.concurrent.atomic.AtomicBoolean(true)
        val holdDeltaLine = java.util.concurrent.atomic.AtomicBoolean(false)
        val attempt1FrameDone = CountDownLatch(1)

        mac.onCatalogLine = { line, write, subIdx ->
            when {
                line.startsWith("""{"hello"""") -> {
                    write(outerHello())
                    if (subIdx == 1) write(windowsFrame(winA to "Win A"))
                    else write(windowsFrame(winB to "Win B"))
                    true
                }
                line.contains(winA) && line.contains("\"hello\"") -> {
                    write(winHello(winA, "EA-1"))
                    write(winSnapshot(winA, "EA-1", "SA", "Alpha", status = "active"))
                    true
                }
                line.contains(winB) && line.contains("\"hello\"") -> {
                    write(winHello(winB, "EB-2"))
                    write(winSnapshot(winB, "EB-2", "SB", "Beta", status = "completed"))
                    true
                }
                else -> false
            }
        }

        val stream = CatalogStream(
            connect = connect,
            backoffMs = { 60_000 },
            closeSession = { s ->
                releasePhysicalClose.await(10, TimeUnit.SECONDS)
                s.close()
            },
            closeConnection = { c ->
                if (holdFirstClose.compareAndSet(true, false)) {
                    releasePhysicalClose.await(10, TimeUnit.SECONDS)
                }
                c.abort()
            },
            beforeProcessLine = { line ->
                if (line.contains("AlphaUpdated") && holdDeltaLine.compareAndSet(true, false)) {
                    oldFrameHeld.countDown()
                    releaseOldFrame.await(10, TimeUnit.SECONDS)
                    attempt1FrameDone.countDown()
                }
            },
        ).also { streams += it; it.start() }

        try {
            stream.await { it.status == CatalogStream.Status.Live && it.isFresh(winA) }
            // Посылаем свежий кадр по старой попытке #1 и держим читателя прямо перед публикацией под feedLock
            holdDeltaLine.set(true)
            mac.catalogOut!!(winSnapshot(winA, "EA-1", "SA", "AlphaUpdated", status = "blocked", rev = 2))
            assertTrue("читатель #1 должен дойти до барьера", oldFrameHeld.await(5, TimeUnit.SECONDS))

            // Запускаем Refresh при удержанном физическом закрытии старого транспорта: возвращается сразу и отзывает A!
            val refreshReturned = CountDownLatch(1)
            Thread { stream.retryNow(); refreshReturned.countDown() }.start()
            assertTrue("Refresh не должен ждать физического закрытия", refreshReturned.await(1, TimeUnit.SECONDS))
            val revoked = stream.state.value
            assertFalse("после Refresh окно A должно быть отозвано", revoked.isFresh(winA))
            assertTrue(revoked.windows.isEmpty())

            // Отпускаем старый кадр #1, ПОКА физическое закрытие всё ещё держится → старый читатель НЕ восстанавливает A!
            releaseOldFrame.countDown()
            assertTrue(attempt1FrameDone.await(5, TimeUnit.SECONDS))
            assertFalse("ушедший читатель не смеет вернуть свежесть старого окна A", stream.state.value.isFresh(winA))
            assertTrue(stream.state.value.rows.filterIsInstance<SessionRow.Item>().none { it.session.name == "AlphaUpdated" && !it.stale })

            // Тем временем новая попытка #2 уже подключается и публикует свежее окно B, пока старое закрытие всё ещё держится!
            val fresh2 = stream.await { mac.subscribes.get() >= 2 && it.status == CatalogStream.Status.Live && it.isFresh(winB) }
            assertFalse(fresh2.isFresh(winA))
        } finally {
            releaseOldFrame.countDown()
            releasePhysicalClose.countDown()
        }
    }

    @Test
    fun refreshAndCatalogHubLastReleaseAbortHeldChannelOpenAndExitOldWorkerAndServerSession() {
        val (mac, connect) = newMac()
        val openEntered = CountDownLatch(1)
        val attempt1Exited = CountDownLatch(1)
        val serverSessionClosed = CountDownLatch(1)
        val holdSubOpen = AtomicInteger(0)
        val pendingOpens = CopyOnWriteArrayList<() -> Unit>()

        // Удерживаем CHANNEL_OPEN на 2-м канале (1-й — version --json, 2-й — catalog subscribe до присвоения activeSession!)
        mac.onChannelOpenAsync = { complete ->
            if (holdSubOpen.incrementAndGet() == 2) {
                pendingOpens += complete
                openEntered.countDown()
                true
            } else false
        }
        mac.onSessionClosed = { serverSessionClosed.countDown() }
        mac.onCatalogLine = { line, write, _ ->
            when {
                line.startsWith("""{"hello"""") -> { write(outerHello()); write(windowsFrame(winA to "Win A")); true }
                line.contains(winA) && line.contains("\"hello\"") -> {
                    write(winHello(winA, "EA")); write(winSnapshot(winA, "EA", "SA", "Alpha", status = "active")); true
                }
                else -> false
            }
        }

        // Часть 1: Refresh во время удержанного CHANNEL_OPEN (activeSession ещё null) → старая попытка #1 и серверная
        // сессия выходят ДО отпускания OPEN-барьера, а попытка #2 публикует свежее состояние!
        val stream = CatalogStream(
            connect = connect,
            backoffMs = { 60_000 },
            onAttemptExit = { id -> if (id == 1L) attempt1Exited.countDown() },
        ).also { streams += it; it.start() }

        assertTrue("CHANNEL_OPEN для catalog subscribe должен дойти до сервера", openEntered.await(5, TimeUnit.SECONDS))
        val refreshReturned = CountDownLatch(1)
        Thread { stream.retryNow(); refreshReturned.countDown() }.start()
        assertTrue("Refresh должен вернуться сразу", refreshReturned.await(1, TimeUnit.SECONDS))
        assertTrue("старый воркер #1 обязан выйти до отпускания OPEN", attempt1Exited.await(5, TimeUnit.SECONDS))
        assertTrue("серверная сессия #1 обязана закрыться до отпускания OPEN", serverSessionClosed.await(5, TimeUnit.SECONDS))
        stream.await { it.status == CatalogStream.Status.Live && it.isFresh(winA) }
        stream.stop()

        // Часть 2: CatalogHub.release последней ссылки во время удержанного CHANNEL_OPEN не вешает вызывающий поток (Main)
        // и также завершает старый воркер и серверную сессию ДО отпускания OPEN-барьера!
        val hubOpenEntered = CountDownLatch(1)
        val hubWorkerExited = CountDownLatch(1)
        val hubServerClosed = CountDownLatch(1)
        val hubChanCount = AtomicInteger(0)
        mac.onChannelOpenAsync = { complete ->
            if (hubChanCount.incrementAndGet() == 2) {
                pendingOpens += complete
                hubOpenEntered.countDown()
                true
            } else false
        }
        mac.onSessionClosed = { hubServerClosed.countDown() }

        val hub = dev.agdroid.ssh.CatalogHub { conn ->
            CatalogStream(conn, backoffMs = { 60_000 }, onAttemptExit = { id -> if (id == 1L) hubWorkerExited.countDown() })
        }
        val shared = hub.acquire("k1", connect)
        try {
            assertTrue("CHANNEL_OPEN в hub должен дойти до сервера", hubOpenEntered.await(5, TimeUnit.SECONDS))
            val releaseReturned = CountDownLatch(1)
            Thread { hub.release("k1", shared); releaseReturned.countDown() }.start()
            assertTrue("последний CatalogHub.release не должен блокировать Main на held CHANNEL_OPEN", releaseReturned.await(1, TimeUnit.SECONDS))
            assertTrue("старый воркер hub обязан выйти до отпускания OPEN", hubWorkerExited.await(5, TimeUnit.SECONDS))
            assertTrue("серверная сессия hub обязана закрыться до отпускания OPEN", hubServerClosed.await(5, TimeUnit.SECONDS))
        } finally {
            pendingOpens.forEach { it() }
        }
    }

    @Test
    fun stopRevokesPublishedStateImmediatelyForHeldActionWorker() {
        val (mac, connect) = newMac()
        mac.onCatalogLine = { line, write, _ ->
            when {
                line.startsWith("""{"hello"""") -> { write(outerHello()); write(windowsFrame(winA to "Win A")); true }
                line.contains(winA) && line.contains("\"hello\"") -> {
                    write(winHello(winA, "EA")); write(winSnapshot(winA, "EA", "SA", "Alpha", status = "active")); true
                }
                else -> false
            }
        }
        val stream = CatalogStream(connect, backoffMs = { 60_000 }).also { streams += it; it.start() }
        stream.await { it.status == CatalogStream.Status.Live && it.isFresh(winA) }

        val actionOpenEntered = CountDownLatch(1)
        val releaseActionOpen = CountDownLatch(1)
        val holdOnce = java.util.concurrent.atomic.AtomicBoolean(true)
        mac.onChannelOpen = {
            if (holdOnce.compareAndSet(true, false)) {
                actionOpenEntered.countDown()
                releaseActionOpen.await(10, TimeUnit.SECONDS)
            }
        }

        val actionConn = connect()
        val deniedRef = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val workerDone = CountDownLatch(1)
        try {
            Thread {
                try {
                    actionConn.sessionAction(
                        SessionAction.renameArguments("SA", winA),
                        listOf("AfterStop"),
                        beforeExec = {
                            val cur = stream.state.value
                            if (cur.status == CatalogStream.Status.Live && cur.isFresh(winA)) null else "stream stopped"
                        },
                    )
                } catch (t: Throwable) {
                    deniedRef.set(t)
                } finally {
                    workerDone.countDown()
                }
            }.start()

            assertTrue(actionOpenEntered.await(5, TimeUnit.SECONDS))
            // Останавливаем ранее живой поток → его state.value ОБЯЗАН сразу потерять авторитативность!
            stream.stop()
            val afterStop = stream.state.value
            assertFalse(afterStop.fresh)
            assertFalse(afterStop.isFresh(winA))
            assertTrue(afterStop.windows.isEmpty())

            releaseActionOpen.countDown()
            assertTrue(workerDone.await(5, TimeUnit.SECONDS))
            assertTrue("удержанный воркер обязан получить CommandDenied: ${deniedRef.get()}", deniedRef.get() is dev.agdroid.ssh.CommandDenied)
            assertTrue("на мак не должно уйти ни одной команды: ${mac.sessionCommands}", mac.sessionCommands.isEmpty())
        } finally {
            releaseActionOpen.countDown()
            actionConn.close()
        }
    }

    @Test
    fun dockBridgeQueuedBehindAllEightSlotsRejectsAfterRevocationAndCloseDoesNotBlockOnHeldClaim() {
        val (mac, connect) = newMac()
        mac.pageTokens += "TOK-B"
        mac.pageTokens += "TOK-A"
        mac.pageAttachReply = """{"ok":true,"result":{"companionPage":{"browse":false,"identity":"panel.html","javascript":false,"navigation":false,"page":"PB","persistent":false,"source":{"file":{"path":"/p/panel.html"}},"token":"TOK-B"}}}"""

        val eightStarted = CountDownLatch(8)
        val releaseEight = CountDownLatch(1)
        mac.pageBridge = { req ->
            if (req.contains("slot-hold")) {
                eightStarted.countDown()
                releaseEight.await(10, TimeUnit.SECONDS)
            }
            """{"ok":true}"""
        }

        val bAllowed = java.util.concurrent.atomic.AtomicBoolean(true)
        val linkB = dev.agdroid.ssh.PageLink(
            connect = connect,
            session = winB,
            claim = PageAttach.panelArgs(winB),
            expectPage = "PB",
            admitBridge = { if (bAllowed.get()) null else "window B revoked" },
        )
        linkB.start()
        try {
            val deadline = System.currentTimeMillis() + 5_000
            while (linkB.state.value !is dev.agdroid.ssh.PageLink.Phase.Live && System.currentTimeMillis() < deadline) Thread.sleep(20)
            assertTrue(linkB.state.value is dev.agdroid.ssh.PageLink.Phase.Live)

            // 1. Занимаем ВСЕ 8 слотов bridge на реальном PageServeClient
            val eightDone = CountDownLatch(8)
            repeat(8) { idx ->
                Thread {
                    runCatching { linkB.bridge("""{"cmd":"slot-hold-$idx"}""") }
                    eightDone.countDown()
                }.start()
            }
            assertTrue("все 8 слотов bridge должны войти на мак", eightStarted.await(5, TimeUnit.SECONDS))

            // 2. Ставим 9-й запрос в реальную очередь за семафором (проходит первичную проверку и ждёт освобождения слота)
            val ninthError = java.util.concurrent.atomic.AtomicReference<Throwable?>()
            val ninthDone = CountDownLatch(1)
            val ninthThread = Thread {
                try {
                    linkB.bridge("""{"cmd":"queued-9th"}""")
                } catch (t: Throwable) {
                    ninthError.set(t)
                } finally {
                    ninthDone.countDown()
                }
            }.apply { start() }

            // Ждём, пока 9-й поток реально упрётся в tryAcquire семафора (TIMED_WAITING)
            val waitDeadline = System.currentTimeMillis() + 5_000
            while (ninthThread.state != Thread.State.TIMED_WAITING && System.currentTimeMillis() < waitDeadline) Thread.sleep(10)
            assertEquals("9-й bridge-запрос должен реально ждать слот семафора", Thread.State.TIMED_WAITING, ninthThread.state)

            // Отзываем окно B ПОКА 9-й запрос стоит в очереди за слотом, затем освобождаем 8 слотов!
            bAllowed.set(false)
            releaseEight.countDown()
            assertTrue(eightDone.await(5, TimeUnit.SECONDS))
            assertTrue(ninthDone.await(5, TimeUnit.SECONDS))
            assertTrue("9-й запрос из очереди обязан быть отклонён: ${ninthError.get()}", ninthError.get() is dev.agdroid.ssh.PageServeClient.Failed)
            assertEquals("на мак должны уйти ровно 8 запросов, но не 9-й", 8, mac.pageRequests.size)
            assertTrue(mac.pageRequests.none { it.contains("queued-9th") })
        } finally {
            releaseEight.countDown()
            linkB.close()
        }

        // 3. Удержанный pageClaim (CHANNEL_OPEN): linkB2.close() не блокирует Main, обрывает claim без exec на маке,
        // а свежая панель окна A открывается и работает!
        val claimOpenEntered = CountDownLatch(1)
        val pendingClaimOpens = CopyOnWriteArrayList<() -> Unit>()
        val holdClaimOnce = java.util.concurrent.atomic.AtomicBoolean(true)
        mac.onChannelOpenAsync = { complete ->
            if (holdClaimOnce.compareAndSet(true, false)) {
                pendingClaimOpens += complete
                claimOpenEntered.countDown()
                true
            } else false
        }
        val attachesBefore = mac.pageAttaches.size
        val linkB2 = dev.agdroid.ssh.PageLink(connect, winB, claim = PageAttach.panelArgs(winB), expectPage = "PB", admitBridge = { null })
        linkB2.start()
        try {
            assertTrue("CHANNEL_OPEN захвата панели B должен дойти до сервера", claimOpenEntered.await(5, TimeUnit.SECONDS))
            val closeReturned = CountDownLatch(1)
            Thread { linkB2.close(); closeReturned.countDown() }.start()
            assertTrue("PageLink.close() не должен ждать удержанного CHANNEL_OPEN", closeReturned.await(1, TimeUnit.SECONDS))
            assertEquals("отменённый pageClaim B не должен исполнять exec на маке", attachesBefore, mac.pageAttaches.size)

            // Свежая панель A в этот же момент успешно открывается и проводит bridge!
            mac.pageAttachReply = """{"ok":true,"result":{"companionPage":{"browse":false,"identity":"panelA.html","javascript":false,"navigation":false,"page":"PA","persistent":false,"source":{"file":{"path":"/p/panelA.html"}},"token":"TOK-A"}}}"""
            val linkA = dev.agdroid.ssh.PageLink(connect, winA, claim = PageAttach.panelArgs(winA), expectPage = "PA", admitBridge = { null })
            linkA.start()
            try {
                val deadlineA = System.currentTimeMillis() + 5_000
                while (linkA.state.value !is dev.agdroid.ssh.PageLink.Phase.Live && System.currentTimeMillis() < deadlineA) Thread.sleep(20)
                assertTrue("свежая панель A должна открыться", linkA.state.value is dev.agdroid.ssh.PageLink.Phase.Live)
                assertEquals("""{"ok":true}""", linkA.bridge("""{"cmd":"fresh-a"}"""))
            } finally {
                linkA.close()
            }
        } finally {
            pendingClaimOpens.forEach { it() }
        }
    }

    @Test
    fun hostWatchSinkAdmitFencesStalePostCancelReplacementAndPreAdoptionProbe() {
        val winAObj = MacFeed.Window(winA, "Win A")
        val q1 = CatalogQuestion(catalogJson.parseToJsonElement("""{"id":"q1","title":"Q1","owner":0}""") as kotlinx.serialization.json.JsonObject, "PA")
        val q2 = CatalogQuestion(catalogJson.parseToJsonElement("""{"id":"q2","title":"Q2","owner":0}""") as kotlinx.serialization.json.JsonObject, "PA")
        fun stateWith(q: CatalogQuestion?, seq: Long): CatalogStream.State {
            val snap = CatalogSnapshot("EA", seq, workspaces = listOf(
                CatalogWorkspace("WA", "api", sessions = listOf(CatalogSession("SA", "Alpha", question = q, panes = listOf(CatalogPane("PA", "d"))))),
            ))
            val cat = MacFeed.WindowCatalog(winAObj, snap, fresh = true, admissionId = 1L, changeSeq = seq)
            return CatalogStream.State(
                status = CatalogStream.Status.Live,
                rows = SessionList.buildCatalogs(listOf(cat)),
                fresh = true,
                windows = listOf(winAObj to snap),
                listed = true,
                listedWindows = listOf(winAObj),
                catalogs = listOf(cat),
                streamGeneration = 1,
            )
        }

        // Часть 1: задерживаем deliverAlert и deliverWindowSettled ПОСЛЕ входа в sink (как при сборке Notification / замене watcher),
        // меняем live-каталог дельтой / отзываем владельца → admit() возвращает false, dedup НЕ расходуется!
        val flow = kotlinx.coroutines.flow.MutableStateFlow(stateWith(q1, seq = 1L))
        val alertSinkEntered = CountDownLatch(1)
        val releaseAlertSink = CountDownLatch(1)
        val settleSinkEntered = CountDownLatch(1)
        val releaseSettleSink = CountDownLatch(1)
        val admittedAlerts = CopyOnWriteArrayList<AlertRules.Alert>()
        val admittedCancels = CopyOnWriteArrayList<Set<String>>()
        val isCurrentOwner = java.util.concurrent.atomic.AtomicBoolean(true)
        val q1Rejected = CountDownLatch(1)
        val settleRejected = CountDownLatch(1)
        val gotQ2 = CountDownLatch(1)
        val sharedRules = AlertRules()

        val watch = HostWatch(
            connect = { error("unused") },
            onAlert = {},
            assumeAway = true,
            rules = sharedRules,
            externalStates = flow,
            deliverAlert = { alert, admit ->
                if (alert.questionId == "q1") {
                    alertSinkEntered.countDown()
                    releaseAlertSink.await(10, TimeUnit.SECONDS)
                }
                val ok = isCurrentOwner.get() && admit()
                if (ok) {
                    admittedAlerts += alert
                    if (alert.questionId == "q2") gotQ2.countDown()
                } else if (alert.questionId == "q1") {
                    q1Rejected.countDown()
                }
                ok
            },
            deliverWindowSettled = { _, waiting, admit ->
                if (settleSinkEntered.count > 0) {
                    settleSinkEntered.countDown()
                    releaseSettleSink.await(10, TimeUnit.SECONDS)
                }
                val ok = isCurrentOwner.get() && admit()
                if (ok) admittedCancels += waiting else settleRejected.countDown()
                ok
            },
        )
        watch.start()
        try {
            assertTrue(alertSinkEntered.await(5, TimeUnit.SECONDS))
            // Пока старый post q1 стоит внутри sink, приходит дельта q2 (changeSeq 1 -> 2)
            flow.value = stateWith(q2, seq = 2L)
            releaseAlertSink.countDown()
            assertTrue("устаревший q1 обязан получить admit=false прямо в sink", q1Rejected.await(5, TimeUnit.SECONDS))
            assertTrue("актуальный q2 обязан дойти после отказа q1", gotQ2.await(5, TimeUnit.SECONDS))
            assertEquals(listOf("q2"), admittedAlerts.map { it.questionId })

            // Теперь держим cancel в deliverWindowSettled и имитируем замену watcher при живом общем каталоге!
            assertTrue(settleSinkEntered.await(5, TimeUnit.SECONDS))
            isCurrentOwner.set(false)
            releaseSettleSink.countDown()
            assertTrue("отмена от заменённого watcher обязана получить admit=false", settleRejected.await(5, TimeUnit.SECONDS))
            assertTrue("не должно быть ни одной принятой отмены от заменённого watcher", admittedCancels.isEmpty())
        } finally {
            releaseAlertSink.countDown()
            releaseSettleSink.countDown()
            watch.stop()
        }

        // Часть 2: pre-adoption probeConn — если watch.stop() случился, пока connect() ещё открывал SSH для probe,
        // возвращённое соединение НЕ устанавливается и немедленно закрывается (серверная сессия закрыта)!
        val (mac, realConnect) = newMac()
        val probeConnectEntered = CountDownLatch(1)
        val releaseProbeConnect = CountDownLatch(1)
        val serverClosed = CountDownLatch(1)
        mac.onSessionClosed = { serverClosed.countDown() }

        val snapBlocked = CatalogSnapshot("EA", 1, workspaces = listOf(
            CatalogWorkspace("WA", "api", sessions = listOf(CatalogSession("SA", "Alpha", status = CatalogStatus("blocked"), panes = listOf(CatalogPane("PA", "d"))))),
        ))
        val catBlocked = MacFeed.WindowCatalog(winAObj, snapBlocked, fresh = true, admissionId = 1L, changeSeq = 1L)
        val blockedFlow = kotlinx.coroutines.flow.MutableStateFlow(
            CatalogStream.State(
                status = CatalogStream.Status.Live,
                rows = SessionList.buildCatalogs(listOf(catBlocked)),
                fresh = true,
                windows = listOf(winAObj to snapBlocked),
                listed = true,
                listedWindows = listOf(winAObj),
                catalogs = listOf(catBlocked),
                streamGeneration = 1,
            ),
        )
        val wProbe = HostWatch(
            connect = {
                probeConnectEntered.countDown()
                releaseProbeConnect.await(10, TimeUnit.SECONDS)
                realConnect()
            },
            onAlert = {},
            assumeAway = false,
            awayEveryMs = 30,
            externalStates = blockedFlow,
        )
        wProbe.start()
        try {
            assertTrue("probe connect должен стартовать", probeConnectEntered.await(5, TimeUnit.SECONDS))
            wProbe.stop()
            releaseProbeConnect.countDown()
            assertTrue("pre-adoption probeConn обязан немедленно закрыться после stop()", serverClosed.await(5, TimeUnit.SECONDS))
        } finally {
            releaseProbeConnect.countDown()
            wProbe.stop()
        }
    }

    @Test
    fun awayProbeRejectsStaleRenameDeltaAndCooldownDoesNotSilenceNewQuestion() {
        val winAObj = MacFeed.Window(winA, "Win A")
        val winBObj = MacFeed.Window(winB, "Win B")
        fun snap(id: String, name: String, status: String? = "blocked", q: CatalogQuestion? = null) = CatalogSnapshot(
            "E-$id", 1,
            workspaces = listOf(
                CatalogWorkspace("W-$id", "w", sessions = listOf(
                    CatalogSession(id, name, status = status?.let { CatalogStatus(it) }, question = q, panes = listOf(CatalogPane("P-$id", "d"))),
                )),
            ),
        )
        fun stateOf(catA: MacFeed.WindowCatalog, catB: MacFeed.WindowCatalog): CatalogStream.State {
            val cats = listOf(catA, catB)
            return CatalogStream.State(
                status = CatalogStream.Status.Live,
                rows = SessionList.buildCatalogs(cats),
                fresh = true,
                windows = cats.map { it.window to it.snapshot!! },
                listed = true,
                listedWindows = cats.map { it.window },
                catalogs = cats,
                streamGeneration = 1,
            )
        }

        // Часть 1: удержанная первая away-доставка для A + same-admission дельта переименования B (Beta -> BetaRenamed):
        // старое имя "Beta" НЕ должно уйти, а следующая проба шлёт "BetaRenamed"!
        val st1 = stateOf(
            MacFeed.WindowCatalog(winAObj, snap("SA", "Alpha"), fresh = true, admissionId = 1L, changeSeq = 1L),
            MacFeed.WindowCatalog(winBObj, snap("SB", "Beta"), fresh = true, admissionId = 2L, changeSeq = 1L),
        )
        val st2Renamed = stateOf(
            MacFeed.WindowCatalog(winAObj, snap("SA", "Alpha"), fresh = true, admissionId = 1L, changeSeq = 1L),
            MacFeed.WindowCatalog(winBObj, snap("SB", "BetaRenamed"), fresh = true, admissionId = 2L, changeSeq = 2L),
        )
        val flow1 = kotlinx.coroutines.flow.MutableStateFlow(st1)
        val aHeld = CountDownLatch(1)
        val releaseA = CountDownLatch(1)
        val gotRenamed = CountDownLatch(1)
        val delivered1 = CopyOnWriteArrayList<AlertRules.Alert>()
        val w1 = HostWatch(
            connect = { error("unused") },
            onAlert = {},
            assumeAway = false,
            awayEveryMs = 30,
            externalStates = flow1,
            probeAway = { true },
            deliverAlert = { alert, admit ->
                if (alert.sessionId == "SA") {
                    aHeld.countDown()
                    releaseA.await(10, TimeUnit.SECONDS)
                }
                val ok = admit()
                if (ok) {
                    delivered1 += alert
                    if (alert.sessionName == "BetaRenamed") gotRenamed.countDown()
                }
                ok
            },
        )
        w1.start()
        try {
            assertTrue(aHeld.await(5, TimeUnit.SECONDS))
            flow1.value = st2Renamed
            releaseA.countDown()
            assertTrue("после переименования должно прийти уведомление BetaRenamed", gotRenamed.await(5, TimeUnit.SECONDS))
            assertTrue("старое имя Beta не должно было уйти после дельты: $delivered1", delivered1.none { it.sessionName == "Beta" })
            assertEquals(listOf("Alpha", "BetaRenamed"), delivered1.map { it.sessionName })
        } finally {
            releaseA.countDown()
            w1.stop()
        }

        // Часть 2: B внутри quietMs-тишины (уведомление было -> idle -> снова blocked в пределах тишины),
        // пока коллектор держится на доставке A, B получает прямой вопрос qNew → тихий blocked-кандидат не закрывает
        // эпизод B и qNew успешно уведомляет!
        var nowMs = 1_000L
        val qNew = CatalogQuestion(catalogJson.parseToJsonElement("""{"id":"qNew","title":"Approve new?","owner":0}""") as kotlinx.serialization.json.JsonObject, "P-SB")
        val stInitB = stateOf(
            MacFeed.WindowCatalog(winAObj, snap("SA", "Alpha", status = "active"), fresh = true, admissionId = 1L, changeSeq = 1L),
            MacFeed.WindowCatalog(winBObj, snap("SB", "Beta", status = "blocked"), fresh = true, admissionId = 2L, changeSeq = 1L),
        )
        val stIdleB = stateOf(
            MacFeed.WindowCatalog(winAObj, snap("SA", "Alpha", status = "active"), fresh = true, admissionId = 1L, changeSeq = 1L),
            MacFeed.WindowCatalog(winBObj, snap("SB", "Beta", status = "active"), fresh = true, admissionId = 2L, changeSeq = 2L),
        )
        val stCooldownBoth = stateOf(
            MacFeed.WindowCatalog(winAObj, snap("SA", "Alpha", status = "blocked"), fresh = true, admissionId = 1L, changeSeq = 2L),
            MacFeed.WindowCatalog(winBObj, snap("SB", "Beta", status = "blocked"), fresh = true, admissionId = 2L, changeSeq = 3L),
        )
        val stQuestionB = stateOf(
            MacFeed.WindowCatalog(winAObj, snap("SA", "Alpha", status = "blocked"), fresh = true, admissionId = 1L, changeSeq = 2L),
            MacFeed.WindowCatalog(winBObj, snap("SB", "Beta", status = "blocked", q = qNew), fresh = true, admissionId = 2L, changeSeq = 4L),
        )

        val flow2 = kotlinx.coroutines.flow.MutableStateFlow(stInitB)
        val firstB = CountDownLatch(1)
        val processedIdle = CountDownLatch(1)
        val aHeldCooldown = CountDownLatch(1)
        val releaseACooldown = CountDownLatch(1)
        val gotQNew = CountDownLatch(1)
        val delivered2 = CopyOnWriteArrayList<AlertRules.Alert>()
        val w2 = HostWatch(
            connect = { error("unused") },
            onAlert = {},
            assumeAway = true,
            clock = { nowMs },
            externalStates = flow2,
            deliverAlert = { alert, admit ->
                if (alert.sessionId == "SA") {
                    aHeldCooldown.countDown()
                    releaseACooldown.await(10, TimeUnit.SECONDS)
                }
                val ok = admit()
                if (ok) {
                    delivered2 += alert
                    if (alert.sessionId == "SB" && alert.questionId == null) firstB.countDown()
                    if (alert.questionId == "qNew") gotQNew.countDown()
                }
                ok
            },
            onStateProcessed = { st -> if (st === stIdleB) processedIdle.countDown() },
        )
        w2.start()
        try {
            assertTrue("первый blocked B должен уведомить", firstB.await(5, TimeUnit.SECONDS))
            nowMs += 1_000L
            flow2.value = stIdleB
            assertTrue(processedIdle.await(5, TimeUnit.SECONDS))

            // Внутри quietMs (5 мин): A и B оба blocked; A удерживает доставку до обработки silenced-кандидата B
            nowMs += 1_000L
            flow2.value = stCooldownBoth
            assertTrue(aHeldCooldown.await(5, TimeUnit.SECONDS))

            // Пока A удерживается, B получает прямой вопрос qNew (changeSeq 3 -> 4)
            flow2.value = stQuestionB
            releaseACooldown.countDown()
            assertTrue("устаревший blocked в тишине не должен заглушить новый вопрос qNew", gotQNew.await(5, TimeUnit.SECONDS))
            assertEquals(listOf("qNew"), delivered2.mapNotNull { it.questionId })
        } finally {
            releaseACooldown.countDown()
            w2.stop()
        }
    }

    @Test
    fun catalogWriteFailureRevokesLiveAndRecoversAndEofRecoversWhileCloseSessionIsHeld() {
        val (mac, connect) = newMac()
        val failNextWrite = java.util.concurrent.atomic.AtomicBoolean(false)
        val holdEofCloseSession = java.util.concurrent.atomic.AtomicBoolean(false)
        val closeSessionEntered = CountDownLatch(1)
        val releaseCloseSession = CountDownLatch(1)

        mac.onCatalogLine = { line, write, subIdx ->
            when {
                line.startsWith("""{"hello"""") -> { write(outerHello()); write(windowsFrame(winA to "Win A")); true }
                line.contains(winA) && line.contains("\"hello\"") -> {
                    write(winHello(winA, "EA-$subIdx"))
                    write(winSnapshot(winA, "EA-$subIdx", "SA", "Alpha-$subIdx", status = "active"))
                    true
                }
                else -> false
            }
        }

        val stream = CatalogStream(
            connect = connect,
            backoffMs = { 30 },
            writeLine = { out, line ->
                if (line.contains("\"ack\"") && failNextWrite.compareAndSet(true, false)) {
                    throw java.io.IOException("simulated broken pipe")
                }
                out.write((line + "\n").toByteArray()); out.flush()
            },
            closeSession = { s ->
                if (holdEofCloseSession.compareAndSet(true, false)) {
                    closeSessionEntered.countDown()
                    releaseCloseSession.await(10, TimeUnit.SECONDS)
                }
                s.close()
            },
        ).also { streams += it; it.start() }

        try {
            // Часть 1: ошибка записи в writer (ack на ping) немедленно отзывает Live и запускает переподключение!
            stream.await { it.status == CatalogStream.Status.Live && it.isFresh(winA) }
            failNextWrite.set(true)
            mac.catalogOut!!("""{"kind":"ping"}""")
            val recovered1 = stream.await { mac.subscribes.get() >= 2 && it.status == CatalogStream.Status.Live && it.isFresh(winA) }
            assertTrue(recovered1.rows.filterIsInstance<SessionRow.Item>().any { it.session.name == "Alpha-2" })

            // Часть 2: обычный EOF при удержанном closeSession (имитация send lock) → отзыв и восстановление попыткой #3
            // происходят ДО освобождения closeSession!
            holdEofCloseSession.set(true)
            mac.eofCatalog!!()
            assertTrue("фоновое closeSession должно стартовать", closeSessionEntered.await(5, TimeUnit.SECONDS))
            val recovered2 = stream.await { mac.subscribes.get() >= 3 && it.status == CatalogStream.Status.Live && it.isFresh(winA) }
            assertTrue(recovered2.rows.filterIsInstance<SessionRow.Item>().any { it.session.name == "Alpha-3" })
        } finally {
            releaseCloseSession.countDown()
        }
    }

    @Test
    fun hostWatchStopDoesNotBlockOnHeldProbeIsAlive() {
        val (mac, connect) = newMac()
        val firstProbeDone = CountDownLatch(1)
        val isAliveOpenEntered = CountDownLatch(1)
        val serverSessionClosed = CountDownLatch(1)
        val pendingOpens = CopyOnWriteArrayList<() -> Unit>()
        val probeCount = AtomicInteger(0)

        mac.onAwayProbe = {
            if (probeCount.incrementAndGet() == 1) firstProbeDone.countDown()
            "agdroid-away 0 3 none"
        }
        mac.onSessionClosed = { serverSessionClosed.countDown() }

        val winAObj = MacFeed.Window(winA, "Win A")
        val snap = CatalogSnapshot("EA", 1, workspaces = listOf(
            CatalogWorkspace("WA", "api", sessions = listOf(CatalogSession("SA", "Alpha", status = CatalogStatus("blocked"), panes = listOf(CatalogPane("PA", "d"))))),
        ))
        val cat = MacFeed.WindowCatalog(winAObj, snap, fresh = true, admissionId = 1L, changeSeq = 1L)
        val flow = kotlinx.coroutines.flow.MutableStateFlow(
            CatalogStream.State(
                status = CatalogStream.Status.Live,
                rows = SessionList.buildCatalogs(listOf(cat)),
                fresh = true,
                windows = listOf(winAObj to snap),
                listed = true,
                listedWindows = listOf(winAObj),
                catalogs = listOf(cat),
                streamGeneration = 1,
            ),
        )

        val watch = HostWatch(
            connect = connect,
            onAlert = {},
            assumeAway = false,
            awayEveryMs = 30,
            externalStates = flow,
        )
        watch.start()
        try {
            // 1. Первая проба создаёт и сохраняет probeConn
            assertTrue("первая проба должна завершиться", firstProbeDone.await(5, TimeUnit.SECONDS))

            // 2. Следующий CHANNEL_OPEN на переиспользованном probeConn (isAlive() или away probe) удерживается!
            val holdOnce = java.util.concurrent.atomic.AtomicBoolean(true)
            mac.onChannelOpenAsync = { complete ->
                if (holdOnce.compareAndSet(true, false)) {
                    pendingOpens += complete
                    isAliveOpenEntered.countDown()
                    true
                } else false
            }
            assertTrue("удержанный CHANNEL_OPEN на probeConn должен дойти до сервера", isAliveOpenEntered.await(5, TimeUnit.SECONDS))

            // 3. watch.stop() (как с Main в WatchService) обязан вернуться мгновенно и закрыть серверную сессию ДО отпускания OPEN!
            val stopReturned = CountDownLatch(1)
            Thread { watch.stop(); stopReturned.countDown() }.start()
            assertTrue("HostWatch.stop() не должен блокировать Main на удержанном isAlive()/probe", stopReturned.await(1, TimeUnit.SECONDS))
            assertTrue("серверная сессия probeConn должна закрыться до отпускания OPEN", serverSessionClosed.await(5, TimeUnit.SECONDS))
        } finally {
            pendingOpens.forEach { it() }
            watch.stop()
        }
    }

    @Test
    fun pageLinkRevokedDuringPageServeChannelOpenDoesNotConsumeToken() {
        val (mac, connect) = newMac()
        mac.pageTokens += "TOK-KEEP"
        mac.pageAttachReply = """{"ok":true,"result":{"companionPage":{"browse":false,"identity":"panel.html","javascript":false,"navigation":false,"page":"PB","persistent":false,"source":{"file":{"path":"/p/panel.html"}},"token":"TOK-KEEP"}}}"""

        val serveOpenEntered = CountDownLatch(1)
        val pendingServeOpen = java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>(null)
        val channelIdx = AtomicInteger(0)
        // 1-й CHANNEL_OPEN — pageClaim (пропускаем), 2-й CHANNEL_OPEN — page-serve (удерживаем до отзыва B!)
        mac.onChannelOpenAsync = { complete ->
            if (channelIdx.incrementAndGet() == 2) {
                pendingServeOpen.set(complete)
                serveOpenEntered.countDown()
                true
            } else false
        }

        val bAllowed = java.util.concurrent.atomic.AtomicBoolean(true)
        val link = dev.agdroid.ssh.PageLink(
            connect = connect,
            session = winB,
            claim = PageAttach.panelArgs(winB),
            expectPage = "PB",
            admitBridge = { if (bAllowed.get()) null else "window B revoked" },
        )
        link.start()
        try {
            assertTrue("CHANNEL_OPEN для page-serve должен дойти до сервера", serveOpenEntered.await(5, TimeUnit.SECONDS))
            // Отзываем окно B ПОКА page-serve ждёт CHANNEL_OPEN, затем отпускаем CHANNEL_OPEN!
            bAllowed.set(false)
            pendingServeOpen.get()?.invoke()

            // Даём потоку PageLink обработать отмену; проверяем, что exec page-serve не пошёл и одноразовый токен цел!
            val deadline = System.currentTimeMillis() + 500
            while (System.currentTimeMillis() < deadline && mac.commands.none { it.contains("page-serve") }) Thread.sleep(20)
            assertTrue("exec page-serve не должен уйти после отзыва: ${mac.commands}", mac.commands.none { it.contains("page-serve") })
            assertTrue("одноразовый токен TOK-KEEP не должен быть потрачен", "TOK-KEEP" in mac.pageTokens)
            assertFalse("PageLink не должен перейти в Live", link.state.value is dev.agdroid.ssh.PageLink.Phase.Live)
        } finally {
            pendingServeOpen.get()?.invoke()
            link.close()
        }
    }

    @Test
    fun releasedCatalogStreamShutsDownBackoffSchedulerWithoutLeakingThread() {
        val hub = dev.agdroid.ssh.CatalogHub { conn -> CatalogStream(conn, backoffMs = { 60_000 }) }
        val stream = hub.acquire("offline-host") { throw java.io.IOException("offline") }
        val executor: java.util.concurrent.ScheduledExecutorService
        try {
            stream.await { it.status is CatalogStream.Status.Retrying }
            executor = stream.backoffExecutor!!
            assertFalse("до release планировщик должен работать", executor.isShutdown)
        } finally {
            hub.release("offline-host", stream)
        }
        assertTrue("после release/stop исходный ScheduledExecutorService обязан получить shutdownNow()", executor.isShutdown)
        assertTrue("воркер планировщика обязан завершиться без утечки потока", executor.awaitTermination(5, TimeUnit.SECONDS))
    }
}
