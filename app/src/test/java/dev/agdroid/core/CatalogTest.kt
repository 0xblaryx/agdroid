package dev.agdroid.core

import dev.agdroid.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Base64

class CatalogTest {
    private val fixture = File("../docs/protocol/fixtures/catalog-mac-live.ndjson").readLines()
    private val win = "7AD05211-9E89-434B-BA33-41F431BE096D"

    private fun feedFixture(): Pair<MacFeed, List<String>> {
        val feed = MacFeed()
        val sent = mutableListOf<String>()
        fixture.forEach { sent += feed.onLine(it).send }
        return feed to sent
    }

    private fun frame(inner: String) = """{"frame":$inner,"kind":"catalog.window","window":"$win"}"""

    @Test fun liveFixtureGivesSessions() {
        val (feed, sent) = feedFixture()
        assertEquals(listOf(MacFeed.Window(win, "window 1")), feed.windows)
        // после catalog.windows телефон просит окно обёрнутым hello с activity и pageRows
        assertTrue(sent.first().contains("\"kind\":\"catalog.window\"") && sent.first().contains("\"pageRows\":true"))
        val snap = feed.snapshot(win)!!
        assertEquals(2L, snap.rev) // снапшот rev 0 и две дельты session.changed
        val names = snap.workspaces.flatMap { it.sessions }.map { it.name }
        assertEquals(2, names.size)
        assertTrue(names.any { it.contains("Android client") })
    }

    @Test fun listPutsNamedWorkspacesAndSkipsEmpty() {
        val (feed, _) = feedFixture()
        val rows = SessionList.build(feed.windows.map { it to feed.snapshot(it.id)!! })
        val headers = rows.filterIsInstance<SessionRow.Header>().map { it.title }
        assertEquals(listOf("Releases", "Side projects"), headers)
        assertEquals(2, rows.filterIsInstance<SessionRow.Item>().size)
    }

    @Test fun pingsAreAnswered() {
        val feed = MacFeed()
        assertEquals(listOf("""{"kind":"ack"}"""), feed.onLine("""{"kind":"ping"}""").send)
        feedFixture().first.let { f ->
            val r = f.onLine(frame("""{"kind":"ping"}"""))
            assertEquals(1, r.send.size)
            assertTrue(r.send[0].contains("\"ack\"") && r.send[0].contains(win))
        }
    }

    @Test fun blockedAndQuestionGoToNeedsYou() {
        val (feed, _) = feedFixture()
        val s = feed.snapshot(win)!!.workspaces.flatMap { it.sessions }.first()
        val ws = feed.snapshot(win)!!.workspaces.first { it.sessions.any { x -> x.id == s.id } }
        val blocked = """{"epoch":"${feed.snapshot(win)!!.epoch}","kind":"session.changed","rev":3,"session":{"id":"${s.id}","name":"${s.name}","primary":"${s.primary}","lifecycle":"live","status":{"state":"blocked"}}}"""
        assertTrue(feed.onLine(frame(blocked)).changed)
        val rows = SessionList.build(feed.windows.map { it to feed.snapshot(it.id)!! })
        assertEquals(SessionRow.Header("", SessionRow.Kind.NEEDS_YOU), rows[0])
        assertEquals(s.id, (rows[1] as SessionRow.Item).session.id)
        // session.changed не трогает панели
        assertEquals(s.panes, feed.snapshot(win)!!.workspaces.first { it.id == ws.id }.sessions.first { it.id == s.id }.panes)
        assertEquals("blocked", SessionList.worst(listOf(feed.snapshot(win)!!))?.state)
    }

    @Test fun gapAndForeignEpochResubscribe() {
        val (feed, _) = feedFixture()
        val epoch = feed.snapshot(win)!!.epoch
        // дубль ревизии — без изменений
        assertFalse(feed.onLine(frame("""{"epoch":"$epoch","kind":"catalog.skip","rev":2}""")).changed)
        // skip сдвигает rev
        feed.onLine(frame("""{"epoch":"$epoch","kind":"catalog.skip","rev":3}"""))
        assertEquals(3L, feed.snapshot(win)!!.rev)
        // пропуск ревизии → новый запрос окна
        val gap = feed.onLine(frame("""{"epoch":"$epoch","kind":"catalog.skip","rev":9}"""))
        assertEquals(1, gap.send.size)
        assertTrue(gap.send[0].contains("\"hello\""))
        assertNull(feed.snapshot(win)) // курсор начат заново
    }

    @Test fun tailOfOldSubscriptionIsDropped() {
        val (feed, _) = feedFixture()
        val epoch = feed.snapshot(win)!!.epoch
        feed.onLine(frame("""{"epoch":"$epoch","kind":"catalog.skip","rev":9}""")) // → переподписка
        // старая дельта до нового hello игнорируется
        assertFalse(feed.onLine(frame("""{"epoch":"$epoch","kind":"session.removed","rev":10,"id":"x"}""")).changed)
        // новый hello + снапшот принимаются
        fixture.drop(2).take(2).forEach { feed.onLine(it) }
        assertNotNull(feed.snapshot(win))
    }

    @Test fun thirdUnreadableSnapshotRefusesWindow() {
        val feed = MacFeed()
        fixture.take(2).forEach { feed.onLine(it) }
        repeat(3) {
            feed.onLine(fixture[2])
            feed.onLine(frame("""{"kind":"snapshot","snapshot":{"broken":true}}"""))
        }
        assertEquals(UiText.of(R.string.window_unreadable), feed.refusals[win])
    }

    @Test fun chunkedSnapshotIsAssembled() {
        val snapJson = catalogJson.parseToJsonElement(fixture[3]).let {
            (it as kotlinx.serialization.json.JsonObject)["frame"]!!.let { f -> (f as kotlinx.serialization.json.JsonObject)["snapshot"]!!.toString() }
        }
        val bytes = snapJson.toByteArray()
        val half = bytes.size / 2
        val parts = listOf(bytes.copyOfRange(0, half), bytes.copyOfRange(half, bytes.size)).map { Base64.getEncoder().encodeToString(it) }
        val feed = MacFeed()
        fixture.take(3).forEach { feed.onLine(it) }
        parts.forEachIndexed { i, p -> feed.onLine(frame("""{"data":"$p","index":$i,"kind":"snapshot.chunk"}""")) }
        val epoch = "D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity"
        assertTrue(feed.onLine(frame("""{"chunks":2,"epoch":"$epoch","kind":"snapshot.commit","rev":0}""")).changed)
        assertEquals(13, feed.snapshot(win)!!.workspaces.size)
    }

    @Test fun deltasMoveAndOrderSessions() {
        val s = CatalogSnapshot("e", 0, workspaces = listOf(
            CatalogWorkspace("W1", "a", sessions = listOf(CatalogSession("S1", "one"), CatalogSession("S2", "two"))),
            CatalogWorkspace("W2", "b"),
        ))
        fun j(t: String) = catalogJson.parseToJsonElement(t) as kotlinx.serialization.json.JsonObject
        val moved = CatalogDiff.apply(s, j("""{"kind":"session.moved","id":"s1","workspace":"W2","index":0}"""))!!
        assertEquals(listOf("S2"), moved.workspaces[0].sessions.map { it.id })
        assertEquals(listOf("S1"), moved.workspaces[1].sessions.map { it.id })
        val ordered = CatalogDiff.apply(s, j("""{"kind":"session.order","workspace":"W1","ids":["S2"]}"""))!!
        assertEquals(listOf("S2", "S1"), ordered.workspaces[0].sessions.map { it.id })
        val wsOrder = CatalogDiff.apply(s, j("""{"kind":"workspace.order","ids":["W2","W1"]}"""))!!
        assertEquals(listOf("W2", "W1"), wsOrder.workspaces.map { it.id })
        val pane = CatalogDiff.apply(s, j("""{"kind":"pane.added","session":"S1","pane":{"identity":"P1","daemon":"agterm-1"}}"""))!!
        assertTrue(pane.workspaces[0].sessions[0].openable)
        val held = CatalogDiff.apply(pane, j("""{"kind":"pane.changed","session":"S1","pane":{"identity":"P1","daemon":"agterm-1","held":true}}"""))!!
        assertFalse(held.workspaces[0].sessions[0].openable)
        // ссылка на несуществующее — без изменений
        assertEquals(s, CatalogDiff.apply(s, j("""{"kind":"session.removed","id":"nope"}""")))
    }

    @Test fun aNewSessionLandsWhereTheMacPutItAndAChangeKeepsItsHalves() {
        // session.changed несёт поля сессии без панелей (agtermCore CatalogSessionFields): потерять их —
        // разделённая сессия теряла бы половины при каждой смене статуса
        val split = CatalogSession("S1", "one", axis = "vertical", panes = listOf(CatalogPane("P1", "agterm-1"), CatalogPane("P2", "agterm-2")))
        val s = CatalogSnapshot("e", 0, workspaces = listOf(CatalogWorkspace("W1", "a", sessions = listOf(split)), CatalogWorkspace("W2", "b")))
        fun j(t: String) = catalogJson.parseToJsonElement(t) as kotlinx.serialization.json.JsonObject
        val changed = CatalogDiff.apply(s, j("""{"kind":"session.changed","session":{"id":"S1","name":"one","axis":"vertical","status":{"state":"blocked"}}}"""))!!
        val one = changed.workspaces[0].sessions.single()
        assertEquals(listOf("P1", "P2"), one.panes.map { it.identity })
        assertTrue(one.needsYou)
        val added = CatalogDiff.apply(changed, j("""{"kind":"session.added","workspace":"W2","index":0,"session":{"id":"S2","name":"two"}}"""))!!
        assertEquals(listOf("S2"), added.workspaces[1].sessions.map { it.id })
        // повтор того же session.added не даёт двух строк
        val again = CatalogDiff.apply(added, j("""{"kind":"session.added","workspace":"W2","index":0,"session":{"id":"S2","name":"two"}}"""))!!
        assertEquals(1, again.workspaces.flatMap { it.sessions }.count { it.id == "S2" })
    }

    @Test fun companionGoesUnderParent() {
        val snap = CatalogSnapshot("e", 0, workspaces = listOf(CatalogWorkspace("W", "w", sessions = listOf(
            CatalogSession("C", "child", parent = "P"), CatalogSession("X", "other"), CatalogSession("P", "parent"),
        ))))
        val items = SessionList.build(listOf(MacFeed.Window("1", "w1") to snap)).filterIsInstance<SessionRow.Item>()
        assertEquals(listOf("X" to 0, "P" to 0, "C" to 1), items.map { it.session.id to it.indent })
    }

    // панель окна приходит снапшотом и меняется `panel.changed` в виде, который шлёт мак (`CatalogPanel`, #1372)
    @Test fun theWindowPanelArrivesAndChangesAsTheMacSendsIt() {
        val snap = catalogJson.decodeFromString(CatalogSnapshot.serializer(),
            """{"epoch":"e","rev":1,"workspaces":[],"panel":{"page":"6AC1F12D-6865-4A48-9E7D-51A055FFBBC1","title":"Deploys","height":220,"reload":0}}""")
        assertEquals(CatalogPanel("6AC1F12D-6865-4A48-9E7D-51A055FFBBC1", "Deploys", 220, 0), snap.panel)
        fun d(t: String) = catalogJson.decodeFromString(kotlinx.serialization.json.JsonObject.serializer(), t)
        val reloaded = CatalogDiff.apply(snap, d("""{"epoch":"e","rev":2,"kind":"panel.changed","panel":{"page":"6AC1F12D-6865-4A48-9E7D-51A055FFBBC1","title":"Deploys","height":220,"reload":1}}"""))!!
        assertEquals(1, reloaded.panel!!.reload)
        assertNull(CatalogDiff.apply(reloaded, d("""{"epoch":"e","rev":4,"kind":"panel.changed"}"""))!!.panel)
    }

    // строка info приходит в виде, который шлёт мак (`CatalogSessionFields.info` = `PresentationInfo`)
    @Test fun theInfoLineArrivesAsTheMacSendsIt() {
        val s = catalogJson.decodeFromString(CatalogSession.serializer(),
            """{"id":"S","name":"api","info":{"source":"^[ok](color: \"green\")","markdown":true,"hideAfter":0}}""")
        assertEquals(listOf(SessionInfo.Span("ok", color = "green")), SessionInfo.spans(s.info!!))
    }

    // усыплённая с вопросом не будит телефон и не стоит в «Ждут вас»; показанный маком эпизод будит; срок вышел — snooze нет
    @Test fun snoozeHoldsWaitingSessionsOutOfAlerts() {
        fun j(t: String) = catalogJson.decodeFromString(CatalogSession.serializer(), t)
        val pane = """"panes":[{"identity":"P","daemon":"agterm-1"}],"status":{"state":"blocked"}"""
        val snap = CatalogSnapshot("e", 0, workspaces = listOf(CatalogWorkspace("W", "w", sessions = listOf(
            j("""{"id":"HELD","name":"held",$pane,"snooze":{"until":2000,"mode":"never","showing":false}}"""),
            j("""{"id":"SHOWN","name":"shown",$pane,"snooze":{"until":2000,"mode":"while-blocked","showing":true}}"""),
            j("""{"id":"KID","name":"kid","parent":"HELD",$pane}"""),
            j("""{"id":"OVER","name":"over",$pane,"snooze":{"until":500,"mode":"never","showing":false}}"""),
        ))))
        val rows = SessionList.build(listOf(MacFeed.Window("1", "w1") to snap), now = 1000.0)
        val needs = rows.dropWhile { it !is SessionRow.Header || it.kind != SessionRow.Kind.NEEDS_YOU }.drop(1).takeWhile { it is SessionRow.Item }
        assertEquals(setOf("SHOWN", "OVER"), needs.map { (it as SessionRow.Item).session.id }.toSet())
        val snoozed = rows.dropWhile { it !is SessionRow.Header || it.kind != SessionRow.Kind.SNOOZED }.drop(1).map { (it as SessionRow.Item).session.id }
        assertEquals(setOf("HELD", "SHOWN", "KID"), snoozed.toSet())
        val alerts = AlertRules().update(rows.filterIsInstance<SessionRow.Item>(), away = true, nowMs = 0)
        assertEquals(setOf("SHOWN", "OVER"), alerts.map { it.sessionId }.toSet())
        assertEquals("blocked", SessionList.worst(listOf(snap), now = 1000.0)?.state)
    }

    @Test fun waitingRootInSingleWindowGetsDistinctExplicitSectionsAndKeys() {
        val waiting = CatalogSession("ROOT-1", "deploy", status = CatalogStatus("blocked"))
        val snap = CatalogSnapshot("e", 1, workspaces = listOf(CatalogWorkspace("W-ROOT", "", root = true, sessions = listOf(waiting))))
        val rows = SessionList.build(listOf(MacFeed.Window("WIN-1", "Work") to snap), now = 1000.0)
        assertEquals(3, rows.size)
        assertEquals(SessionRow.Header("", SessionRow.Kind.NEEDS_YOU), rows[0])
        val attention = rows[1] as SessionRow.Item
        val tree = rows[2] as SessionRow.Item
        assertEquals(SessionRow.Section.NEEDS_YOU, attention.section)
        assertEquals(SessionRow.Section.WORKSPACE, tree.section)
        val keys = rows.mapIndexed { i, r -> SessionList.rowKey(rows, i, r) }
        assertEquals(keys.size, keys.toSet().size)
        assertEquals(0, SessionList.hiddenFromNeedsYou(rows.map { if (it is SessionRow.Item && it.section == SessionRow.Section.NEEDS_YOU) it.copy(session = it.session.copy(flagged = true)) else it }))
        assertEquals(1, SessionList.hiddenFromNeedsYou(rows))
    }

    @Test fun deepCompanionsFlattenIndentAndCyclesStayVisible() {
        val snap = CatalogSnapshot("e", 1, workspaces = listOf(CatalogWorkspace("W1", "Backend", sessions = listOf(
            CatalogSession("GG", "great-grand", parent = "G"),
            CatalogSession("G", "grand", parent = "C"),
            CatalogSession("C", "child", parent = "P"),
            CatalogSession("P", "parent"),
            CatalogSession("CYC-A", "cycle-a", parent = "CYC-B"),
            CatalogSession("CYC-B", "cycle-b", parent = "CYC-A"),
            CatalogSession("SELF", "self", parent = "SELF"),
            CatalogSession("ORPHAN", "orphan", parent = "MISSING"),
        ))))
        val items = SessionList.build(listOf(MacFeed.Window("WIN-1", "Work") to snap), now = 1000.0).filterIsInstance<SessionRow.Item>()
        assertEquals(
            listOf("P" to 0, "C" to 1, "G" to 1, "GG" to 1, "ORPHAN" to 0, "CYC-A" to 0, "CYC-B" to 1, "SELF" to 0),
            items.map { it.session.id to it.indent },
        )
    }

    @Test fun veryDeepCompanionChainDoesNotOverflowStack() {
        val depth = 15_000
        val chain = (0 until depth).map { i -> CatalogSession("S$i", "s$i", parent = if (i == 0) null else "S${i - 1}") }
        val snap = CatalogSnapshot("e", 1, workspaces = listOf(CatalogWorkspace("W1", "Deep", sessions = chain.reversed())))
        val items = SessionList.build(listOf(MacFeed.Window("WIN-1", "Work") to snap), now = 1000.0).filterIsInstance<SessionRow.Item>()
        assertEquals(depth, items.size)
        assertEquals("S0" to 0, items.first().session.id to items.first().indent)
        assertEquals("S1" to 1, items[1].session.id to items[1].indent)
        assertEquals("S${depth - 1}" to 1, items.last().session.id to items.last().indent)
    }

    @Test fun snapshotVersionsStatusSinceHandlesUnknownAndMixedMultiWindowCapabilities() {
        assertNull(SessionList.reportsChangeTimes(emptyList()))
        val withSince = catalogJson.decodeFromString(CatalogSnapshot.serializer(),
            """{"epoch":"e","rev":1,"versions":{"server":"0.50.0","protocol":1,"catalog":1,"statusSince":true},"workspaces":[]}""")
        val withoutSince = catalogJson.decodeFromString(CatalogSnapshot.serializer(),
            """{"epoch":"e","rev":1,"versions":{"server":"0.40.0","protocol":1,"catalog":1},"workspaces":[]}""")
        val explicitFalse = catalogJson.decodeFromString(CatalogSnapshot.serializer(),
            """{"epoch":"e","rev":1,"versions":{"server":"0.45.0","protocol":1,"catalog":1,"statusSince":false},"workspaces":[]}""")
        assertEquals(true, withSince.versions?.statusSince)
        assertEquals(true, SessionList.reportsChangeTimes(listOf(withSince)))
        assertEquals(false, SessionList.reportsChangeTimes(listOf(withSince, withoutSince)))
        assertEquals(false, SessionList.reportsChangeTimes(listOf(withSince, explicitFalse)))
    }

    @Test fun tintOnDecodesFallsBackToIconSupportsBothAndAppliesWorkspaceDeltas() {
        val snap = catalogJson.decodeFromString(CatalogSnapshot.serializer(), """{
            "epoch":"e","rev":1,"workspaces":[{
                "id":"W1","name":"Ops","tint":"pink","tintOn":["name"],
                "sessions":[
                    {"id":"S1","name":"a","tint":"blue"},
                    {"id":"S2","name":"b","tint":"pink","tintOn":["both"]},
                    {"id":"S3","name":"c","tint":"#FF7AC6","tintOn":["unknown"]}
                ]
            }]
        }""")
        val ws = snap.workspaces.single()
        assertEquals(SidebarTint("pink", setOf(TintPart.NAME)), SidebarTint.parse(ws.tint, ws.tintOn))
        assertEquals(SidebarTint("blue", setOf(TintPart.ICON)), SidebarTint.parse(ws.sessions[0].tint, ws.sessions[0].tintOn))
        assertEquals(SidebarTint("pink", setOf(TintPart.ICON, TintPart.NAME)), SidebarTint.parse(ws.sessions[1].tint, ws.sessions[1].tintOn))
        assertEquals(SidebarTint("#FF7AC6", setOf(TintPart.ICON)), SidebarTint.parse(ws.sessions[2].tint, ws.sessions[2].tintOn))
        assertNull(SidebarTint.parse("", listOf("icon", "name")))

        fun j(t: String) = catalogJson.parseToJsonElement(t) as kotlinx.serialization.json.JsonObject
        val updated = CatalogDiff.apply(snap, j("""{"kind":"workspace.changed","id":"W1","name":"Ops","tint":"pink","tintOn":["icon","name"]}"""))!!
        assertEquals(listOf("icon", "name"), updated.workspaces.single().tintOn)
        val iconFallback = CatalogDiff.apply(updated, j("""{"kind":"workspace.changed","id":"W1","name":"Ops","tint":"mint"}"""))!!
        assertEquals("mint", iconFallback.workspaces.single().tint)
        assertNull(iconFallback.workspaces.single().tintOn)
        assertEquals(SidebarTint("mint", setOf(TintPart.ICON)), SidebarTint.parse(iconFallback.workspaces.single().tint, iconFallback.workspaces.single().tintOn))
    }

    @Test fun narrowingKeepsNeedsYouWholePreservesMatchingAncestorsAndSurvivesCycles() {
        val now = 10_000.0
        val waiting = CatalogSession("WAIT", "alert", status = CatalogStatus("blocked"), statusSince = now - 7200)
        val root = CatalogSession("R", "root", status = CatalogStatus("idle"), statusSince = now - 7200)
        val sibling = CatalogSession("SIB", "sibling", parent = "R", status = CatalogStatus("idle"), statusSince = now - 7200)
        val child = CatalogSession("C", "child", parent = "R", status = CatalogStatus("idle"), statusSince = now - 7200)
        val grand = CatalogSession("G", "needle-leaf", parent = "C", status = CatalogStatus("idle"), statusSince = now - 60)
        val cycA = CatalogSession("CA", "cyc-a", parent = "CB", status = CatalogStatus("idle"), statusSince = now - 7200)
        val cycB = CatalogSession("CB", "cyc-needle", parent = "CA", status = CatalogStatus("idle"), statusSince = now - 60)
        val snap = CatalogSnapshot("e", 1, workspaces = listOf(
            CatalogWorkspace("ROOT", "", root = true, sessions = listOf(waiting)),
            CatalogWorkspace("EMPTY", "Empty"),
            CatalogWorkspace("W1", "Backend", sessions = listOf(root, sibling, child, grand, cycA, cycB)),
        ))
        val rows = SessionList.build(listOf(MacFeed.Window("WIN-1", "Work") to snap), now = now)

        val searched = SessionList.visibleRows(rows, "needle", setOf("W1"))
        val searchedAttention = searched.mapIndexedNotNull { i, r ->
            (r as? SessionRow.Item)?.takeIf { SessionList.itemSection(searched, i) == SessionRow.Section.NEEDS_YOU }?.session?.id
        }
        val searchedTree = searched.mapIndexedNotNull { i, r ->
            (r as? SessionRow.Item)?.takeIf { SessionList.itemSection(searched, i) == SessionRow.Section.WORKSPACE }?.session?.id
        }
        assertEquals(listOf("WAIT"), searchedAttention)
        assertEquals(listOf("R", "C", "G", "CA", "CB"), searchedTree)

        val timed = SessionList.visibleRows(rows, "", setOf("W1"), cutoff = now - 300)
        val timedAttention = timed.mapIndexedNotNull { i, r ->
            (r as? SessionRow.Item)?.takeIf { SessionList.itemSection(timed, i) == SessionRow.Section.NEEDS_YOU }?.session?.id
        }
        val timedTree = timed.mapIndexedNotNull { i, r ->
            (r as? SessionRow.Item)?.takeIf { SessionList.itemSection(timed, i) == SessionRow.Section.WORKSPACE }?.session?.id
        }
        assertEquals(listOf("WAIT"), timedAttention)
        assertEquals(listOf("WAIT", "R", "C", "G", "CA", "CB"), timedTree)
    }
}
