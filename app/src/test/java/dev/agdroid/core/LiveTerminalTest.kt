package dev.agdroid.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Правила живого наблюдения терминала за каталогом, не-захватывающих переходов и оценки выхода. */
class LiveTerminalTest {
    private val ep1 = CatalogEndpoint("/opt/zmx", "/tmp/zmx")
    private val ep2 = CatalogEndpoint("/opt/moved/zmx", "/tmp/zmx")
    private val p1 = CatalogPane("P1", "agterm-11111111111111111111111111111111", ep1)
    private val p2 = CatalogPane("P2", "agterm-22222222222222222222222222222222", ep1)
    private val p3 = CatalogPane("P3", "agterm-33333333333333333333333333333333", ep1)

    private fun session(
        id: String = "S1",
        name: String = "work",
        panes: List<CatalogPane> = listOf(p1, p2),
        lifecycle: String = "live",
        snooze: CatalogSnooze? = null,
    ) = CatalogSession(id = id, name = name, primary = panes.firstOrNull()?.identity.orEmpty(), lifecycle = lifecycle, panes = panes, snooze = snooze)

    private fun snap(vararg sessions: CatalogSession) = CatalogSnapshot(
        epoch = "e1",
        rev = 1,
        catalogID = "WIN-1",
        workspaces = listOf(CatalogWorkspace("WS-1", "root", root = true, sessions = sessions.toList())),
    )

    @Test fun lookupDistinguishesAuthoritativeFoundMissingAndUnauthoritativeUnknown() {
        val win = MacFeed.Window("WIN-1", "Main")
        val snoozed = session(snooze = CatalogSnooze(until = 2000.0, mode = "never", showing = false))
        val found = LiveTerminal.lookup(
            fresh = true, listed = listOf(win), listedKnown = true,
            windows = listOf(win to snap(snoozed)), refused = emptyList(), loading = false,
            sessionId = "s1", window = "win-1", nowSeconds = 1000.0,
        )
        assertEquals(CatalogLookup.Found(snoozed, snoozeHeld = true), found)

        // несвежий каталог → Unknown, никогда не Missing
        assertEquals(
            CatalogLookup.Unknown,
            LiveTerminal.lookup(
                fresh = false, listed = listOf(win), listedKnown = true,
                windows = emptyList(), refused = emptyList(), loading = false,
                sessionId = "S1", window = "WIN-1", nowSeconds = 1000.0,
            ),
        )
        // окно отказано → Unknown
        assertEquals(
            CatalogLookup.Unknown,
            LiveTerminal.lookup(
                fresh = true, listed = listOf(win), listedKnown = true,
                windows = emptyList(), refused = listOf(win to UiText.raw("busy")), loading = false,
                sessionId = "S1", window = "WIN-1", nowSeconds = 1000.0,
            ),
        )
        // окно ушло из catalog.windows → Missing
        assertEquals(
            CatalogLookup.Missing,
            LiveTerminal.lookup(
                fresh = true, listed = emptyList(), listedKnown = true,
                windows = emptyList(), refused = emptyList(), loading = false,
                sessionId = "S1", window = "WIN-1", nowSeconds = 1000.0,
            ),
        )
        // свежий снимок окна без сессии → Missing
        assertEquals(
            CatalogLookup.Missing,
            LiveTerminal.lookup(
                fresh = true, listed = listOf(win), listedKnown = true,
                windows = listOf(win to snap()), refused = emptyList(), loading = false,
                sessionId = "S1", window = "WIN-1", nowSeconds = 1000.0,
            ),
        )
        // окно не свежее (например, идёт переподписка после пропуска ревизии) → Unknown, не авторитативно
        assertEquals(
            CatalogLookup.Unknown,
            LiveTerminal.lookup(
                fresh = true, listed = listOf(win), listedKnown = true,
                windows = listOf(win to snap(session())), refused = emptyList(), loading = false,
                sessionId = "S1", window = "WIN-1", nowSeconds = 1000.0,
                freshWindows = emptySet(),
            ),
        )
    }

    @Test fun inputGateBlocksOnHeldSnoozedDaemonChangeAndDisappearance() {
        assertEquals(InputGate.OPEN, LiveTerminal.inputGate(CatalogLookup.Found(session()), p1, InputGate.OPEN))
        assertEquals(InputGate.HELD, LiveTerminal.inputGate(CatalogLookup.Found(session(panes = listOf(p1.copy(held = true), p2))), p1, InputGate.OPEN))
        assertEquals(InputGate.SNOOZED, LiveTerminal.inputGate(CatalogLookup.Found(session(), snoozeHeld = true), p1, InputGate.OPEN))
        assertEquals(
            InputGate.DAEMON_CHANGED,
            LiveTerminal.inputGate(CatalogLookup.Found(session(panes = listOf(p1.copy(daemon = p2.daemon), p2))), p1, InputGate.OPEN),
        )
        assertEquals(InputGate.DISAPPEARED, LiveTerminal.inputGate(CatalogLookup.Found(session(panes = listOf(p2))), p1, InputGate.OPEN))
        assertEquals(InputGate.DISAPPEARED, LiveTerminal.inputGate(CatalogLookup.Missing, p1, InputGate.OPEN))
        assertEquals(InputGate.DISAPPEARED, LiveTerminal.inputGate(CatalogLookup.Found(session(lifecycle = "ended")), p1, InputGate.OPEN))
        // Unknown сохраняет текущее состояние ворот (не снимает запрет и не ломает живой ввод)
        assertEquals(InputGate.HELD, LiveTerminal.inputGate(CatalogLookup.Unknown, p1, InputGate.HELD))
        assertEquals(InputGate.OPEN, LiveTerminal.inputGate(CatalogLookup.Unknown, p1, InputGate.OPEN))
        // endpoint обновляется только при том же демоне
        assertEquals(ep2, LiveTerminal.updatedPane(CatalogLookup.Found(session(panes = listOf(p1.copy(endpoint = ep2)))), p1).endpoint)
        assertEquals(p1.daemon, LiveTerminal.updatedPane(CatalogLookup.Found(session(panes = listOf(p1.copy(daemon = p2.daemon, endpoint = ep2)))), p1).daemon)
    }

    @Test fun judgeExitDistinguishesUnknownGoneFallbackSiblingAndReattach() {
        assertEquals(ExitDecision.Unknown, LiveTerminal.judgeExit(CatalogLookup.Unknown, p1, setOf("P2")))
        assertEquals(ExitDecision.Gone, LiveTerminal.judgeExit(CatalogLookup.Missing, p1, setOf("P2")))
        assertEquals(ExitDecision.Gone, LiveTerminal.judgeExit(CatalogLookup.Found(session(lifecycle = "ended")), p1, setOf("P2")))
        // исходная живая соседка — FallbackSibling
        assertEquals(
            ExitDecision.FallbackSibling(p2),
            LiveTerminal.judgeExit(CatalogLookup.Found(session(panes = listOf(p2))), p1, setOf("p2")),
        )
        // заменившая панель, не бывшая соседкой — Gone (не захватываем чужую панель!)
        assertEquals(
            ExitDecision.Gone,
            LiveTerminal.judgeExit(CatalogLookup.Found(session(panes = listOf(p3))), p1, setOf("P2")),
        )
        // смена демона или остановка самой панели → Gone
        assertEquals(
            ExitDecision.Gone,
            LiveTerminal.judgeExit(CatalogLookup.Found(session(panes = listOf(p1.copy(daemon = p2.daemon)))), p1, setOf("P2")),
        )
        assertEquals(
            ExitDecision.Gone,
            LiveTerminal.judgeExit(CatalogLookup.Found(session(panes = listOf(p1.copy(held = true), p2))), p1, setOf("P2")),
        )
        // тот же демон с новым путём zmx → Reattach с обновлённым endpoint
        val moved = p1.copy(endpoint = ep2)
        assertEquals(
            ExitDecision.Reattach(moved),
            LiveTerminal.judgeExit(CatalogLookup.Found(session(panes = listOf(moved))), p1, emptySet()),
        )
    }

    @Test fun switchAfterLeaveNeverClaimsPreviousOrStaleTargetAndNeverStealsThirdPane() {
        // цель жива в актуальном Found → открываем с claim = true
        assertEquals(
            SwitchOutcome.Open(p2, claim = true),
            LiveTerminal.resolveSwitchAfterLeave(CatalogLookup.Found(session(panes = listOf(p1, p2))), "P2", p1),
        )
        // каталог стал Unknown во время ухода → никогда не захватываем устаревшую цель
        assertEquals(
            SwitchOutcome.Unknown,
            LiveTerminal.resolveSwitchAfterLeave(CatalogLookup.Unknown, "P2", p1),
        )
        // цель исчезла во время ухода, но прежняя жива → остаёмся на прежней с claim = false
        assertEquals(
            SwitchOutcome.Open(p1, claim = false),
            LiveTerminal.resolveSwitchAfterLeave(CatalogLookup.Found(session(panes = listOf(p1))), "P2", p1),
        )
        // цель остановлена во время ухода, прежняя жива → остаёмся на прежней с claim = false
        assertEquals(
            SwitchOutcome.Open(p1, claim = false),
            LiveTerminal.resolveSwitchAfterLeave(CatalogLookup.Found(session(panes = listOf(p1, p2.copy(held = true)))), "P2", p1),
        )
        // и цель, и прежняя пропали (осталась третья панель) → Gone, третью не трогаем
        assertEquals(
            SwitchOutcome.Gone,
            LiveTerminal.resolveSwitchAfterLeave(CatalogLookup.Found(session(panes = listOf(p3))), "P2", p1),
        )
        // прежняя сменила демон → Gone
        assertEquals(
            SwitchOutcome.Gone,
            LiveTerminal.resolveSwitchAfterLeave(CatalogLookup.Found(session(panes = listOf(p1.copy(daemon = p3.daemon)))), "P2", p1),
        )
    }

    @Test fun strandedDraftRequiresConfirmedFreshCatalogAndSettledState() {
        val drafts = ComposeDrafts()
        drafts.keep("P2", "S1", "unsent")
        val unsplit = CatalogLookup.Found(session(panes = listOf(p1)))
        assertNull(LiveTerminal.strandedDraft(drafts, CatalogLookup.Unknown, settled = true, leaving = false, sessionId = "S1", shownIdentity = "P1"))
        assertNull(LiveTerminal.strandedDraft(drafts, unsplit, settled = false, leaving = false, sessionId = "S1", shownIdentity = "P1"))
        assertNull(LiveTerminal.strandedDraft(drafts, unsplit, settled = true, leaving = true, sessionId = "S1", shownIdentity = "P1"))
        assertEquals("P2", LiveTerminal.strandedDraft(drafts, unsplit, settled = true, leaving = false, sessionId = "S1", shownIdentity = "P1"))
    }

    @Test fun macFeedRefreshMarksWholeSnapshotAndKeepsLastSnapshotUntilReply() {
        val win = "7AD05211-9E89-434B-BA33-41F431BE096D"
        val feed = MacFeed()
        feed.onLine("""{"hello":{"versions":{"catalog":1,"live":true,"windows":true}},"kind":"hello"}""")
        feed.onLine("""{"kind":"catalog.windows","windows":[{"id":"$win","name":"Main"}]}""")
        assertTrue(feed.listed)
        feed.onLine("""{"frame":{"hello":{"epoch":"e1","version":1},"kind":"hello"},"kind":"catalog.window","window":"$win"}""")
        val first = feed.onLine("""{"frame":{"kind":"snapshot","snapshot":{"epoch":"e1","rev":1,"catalogID":"$win","workspaces":[]}},"kind":"catalog.window","window":"$win"}""")
        assertEquals(win, first.wholeWindow)
        assertTrue(feed.isWindowFresh(win))
        assertNotNull(feed.snapshot(win))

        val delta = feed.onLine("""{"frame":{"epoch":"e1","kind":"recent.changed","rev":2},"kind":"catalog.window","window":"$win"}""")
        assertNull(delta.wholeWindow)

        val req = feed.refresh(win)
        assertNotNull(req)
        assertFalse(feed.isWindowFresh(win))
        // старый снимок остаётся в displaySnapshot до ответа refresh, пока курсор переподписывается
        assertNotNull(feed.displaySnapshot(win))
        feed.onLine("""{"frame":{"hello":{"epoch":"e2","version":1},"kind":"hello"},"kind":"catalog.window","window":"$win"}""")
        val second = feed.onLine("""{"frame":{"kind":"snapshot","snapshot":{"epoch":"e2","rev":1,"catalogID":"$win","workspaces":[]}},"kind":"catalog.window","window":"$win"}""")
        assertEquals(win, second.wholeWindow)
        assertTrue(feed.isWindowFresh(win))

        val dropped = feed.onLine("""{"kind":"catalog.windows","windows":[]}""")
        assertEquals(setOf(win), dropped.removedWindows)
    }

    @Test fun macFeedInvalidatesFreshnessOnRevisionGapAndHonorsFinalRefusal() {
        val win = "7AD05211-9E89-434B-BA33-41F431BE096D"
        val feed = MacFeed()
        feed.onLine("""{"hello":{"versions":{"catalog":1,"live":true,"windows":true}},"kind":"hello"}""")
        feed.onLine("""{"kind":"catalog.windows","windows":[{"id":"$win","name":"Main"}]}""")
        feed.onLine("""{"frame":{"hello":{"epoch":"e1","version":1},"kind":"hello"},"kind":"catalog.window","window":"$win"}""")
        feed.onLine("""{"frame":{"kind":"snapshot","snapshot":{"epoch":"e1","rev":1,"catalogID":"$win","workspaces":[]}},"kind":"catalog.window","window":"$win"}""")
        assertTrue(feed.isWindowFresh(win))

        // пропуск ревизии публикует changed=true и сразу сбрасывает свежесть окна
        val gap = feed.onLine("""{"frame":{"epoch":"e1","kind":"recent.changed","rev":5},"kind":"catalog.window","window":"$win"}""")
        assertTrue(gap.changed)
        assertFalse(feed.isWindowFresh(win))

        // временный отказ (final != true) позволяет повторный refresh
        feed.onLine("""{"frame":{"kind":"refused","reason":"window busy","final":false},"kind":"catalog.window","window":"$win"}""")
        assertFalse(feed.isWindowFinalRefusal(win))
        assertNotNull(feed.refresh(win))

        // финальный отказ (final == true) блокирует refresh
        feed.onLine("""{"frame":{"kind":"refused","reason":"disabled","final":true},"kind":"catalog.window","window":"$win"}""")
        assertTrue(feed.isWindowFinalRefusal(win))
        assertNull(feed.refresh(win))
    }

    @Test fun resolveCommandTargetRequiresFreshMatchingPaneAndPinsSplitPaneId() {
        assertNull(LiveTerminal.resolveCommandTarget(CatalogLookup.Unknown, p1))
        assertNull(LiveTerminal.resolveCommandTarget(CatalogLookup.Missing, p1))
        assertNull(LiveTerminal.resolveCommandTarget(CatalogLookup.Found(session(panes = listOf(p1.copy(held = true)))), p1))
        assertNull(LiveTerminal.resolveCommandTarget(CatalogLookup.Found(session(panes = listOf(p1)), snoozeHeld = true), p1))
        assertNull(LiveTerminal.resolveCommandTarget(CatalogLookup.Found(session(panes = listOf(p1.copy(daemon = p2.daemon)))), p1))
        assertEquals(LiveTerminal.CommandTarget(null), LiveTerminal.resolveCommandTarget(CatalogLookup.Found(session(panes = listOf(p1))), p1))
        assertEquals(LiveTerminal.CommandTarget(p1.identity), LiveTerminal.resolveCommandTarget(CatalogLookup.Found(session(panes = listOf(p1, p2))), p1))
        // если активной панели нет в снимке, оставшиеся панели не считаются её соседками
        assertEquals(emptySet<String>(), LiveTerminal.siblingsOf(session(panes = listOf(p3)), p2.identity))
        assertEquals(setOf("P2"), LiveTerminal.siblingsOf(session(panes = listOf(p1, p2)), p1.identity))
    }
}
