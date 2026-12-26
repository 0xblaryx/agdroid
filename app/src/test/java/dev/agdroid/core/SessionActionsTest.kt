package dev.agdroid.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionActionsTest {
    @Test fun anOlderMacIsToldApartFromOneThatDidNotAnswer() {
        // старый agtermctl не знает флага: выход 64 без вывода
        assertEquals(ActionReply.TooOld, ActionReply.parse(64, ""))
        // старое приложение не знает команды
        assertEquals(ActionReply.TooOld, ActionReply.parse(0, """{"ok":false,"error":"invalid request: unknown command session.close.checked"}"""))
        // старый мак без отложенных сессий: «обновите agterm», а не сырая ошибка (iOS SessionAction.reply)
        assertEquals(ActionReply.TooOld, ActionReply.parse(0, """{"ok":false,"error":"invalid request: unknown command session.snooze"}"""))
        assertEquals(ActionReply.TooOld, ActionReply.parse(0, """{"ok":false,"error":"invalid request: unknown command session.unsnooze"}"""))
        // мак не ответил: сессия могла создаться, повторять нельзя
        assertEquals(ActionReply.Unanswered, ActionReply.parse(255, ""))
        assertEquals("ABC", (ActionReply.parse(0, """{"ok":true,"result":{"id":"ABC"}}""") as ActionReply.Ok).id)
    }

    @Test fun userTextNeverBecomesAnOption() {
        // имя папки с «-» — значение флага одним словом, имя сессии — операнд после --
        val create = SessionAction.command(SessionAction.NewWorkspace("-x").arguments("W"))
        assertTrue(create, create.contains("'--workspace-name=-x'"))
        val rename = SessionAction.command(SessionAction.renameArguments("S", "W"), listOf("--help"))
        assertTrue(rename, rename.endsWith("'--json' '--' '--help'"))
        // пустое имя — отдельным словом: `--cwd=` ArgumentParser счёл бы пропущенным значением
        assertEquals(listOf("--cwd", ""), SessionAction.optionArgument("--cwd", ""))
    }

    @Test fun closeExpectsExactlyTheCompanionsTheUserWasShown() {
        // мак закроет компаньонов вместе с сессией: ждём ровно тех, что под ней в каталоге, — иначе он откажет
        val snapshot = CatalogSnapshot("e", 1, "CAT", listOf(
            CatalogWorkspace("W1", "a", sessions = listOf(CatalogSession("P", "parent"), CatalogSession("C1", "one", parent = "p"))),
            CatalogWorkspace("W2", "b", sessions = listOf(CatalogSession("C2", "two", parent = "P"), CatalogSession("X", "other", parent = "Q"))),
        ))
        val companions = SessionAction.companions(snapshot, "P").map { it.id }
        assertEquals(listOf("C1", "C2"), companions)
        assertEquals(listOf("session", "close", "--target", "P", "--window", "CAT", "--expect-companions=C1,C2"),
            SessionAction.closeArguments("P", "CAT", companions))
        // без компаньонов — пустое значение отдельным словом: мак проверит, что их нет
        assertEquals(listOf("--expect-companions", ""), SessionAction.closeArguments("X", "CAT", emptyList()).takeLast(2))
    }

    @Test fun theFlagItemTurnsOffAFlagAndOnOtherwise() {
        // мак ставит и снимает флаг словами on/off (agtermctl session flag): перепутать — значит не снять флаг никогда
        assertEquals(listOf("session", "flag", "off", "--target", "S", "--window", "W"),
            SessionAction.flagArguments(CatalogSession("S", "s", flagged = true), "W"))
        assertEquals("on", SessionAction.flagArguments(CatalogSession("S", "s", flagged = false), null)[2])
    }

    @Test fun aCustomCommandAndAnOriginalGoToTheHalfOnScreen() {
        // в разделённой сессии своя команда мака и оригинал картинки — для той половины, что видна, а не для первой
        assertEquals(listOf("--pane-id", "P2"), SessionAction.runArguments("S", "W", "P2").takeLast(2))
        assertTrue(SessionAction.imageArguments("S", "W", "split", "/Users/me/a.png").containsAll(listOf("--pane", "split")))
        // имена команд — из ответа `keymap list` (result.keymap.commands[].name, iOS HostSessions.commands)
        val reply = ActionReply.parse(0, """{"ok":true,"result":{"keymap":{"path":"/Users/me/k.toml","commands":[{"name":"deploy"},{"name":"tests"}],"actions":[],"menu":[],"diagnostics":[]}}}""")
        assertEquals(listOf("deploy", "tests"), ActionReply.commandNames((reply as ActionReply.Ok).result))
    }

    @Test fun snoozeSpeaksTheMacsWords() {
        // agtermctl session snooze --help: --for 1h…1w, --wake never|while-blocked|on-blocked
        assertEquals(listOf("1h", "4h", "8h", "1d", "2d", "1w"), Snooze.PRESETS)
        assertEquals(listOf("never", "while-blocked", "on-blocked"), SnoozeWake.entries.map { it.wire })
        val args = Snooze.snoozeArguments("S", "W", "4h", SnoozeWake.ON_BLOCKED)
        assertTrue(args.toString(), args.containsAll(listOf("--for=4h", "--wake=on-blocked")))
        assertEquals(listOf("session", "unsnooze", "--target", "S", "--window", "W"), Snooze.unsnoozeArguments("S", "W"))
    }

    @Test fun checkedCloseDependsOnTargetWindowFreshnessAndVersions() {
        val session = CatalogSession("S1", "api")
        val child = CatalogSession("C1", "logs", parent = "S1")
        val supported = CatalogSnapshot("e", 1, "CAT-A", listOf(CatalogWorkspace("W1", "w", sessions = listOf(session, child))),
            versions = CatalogVersions(checkedClose = true))
        val unsupported = CatalogSnapshot("e", 1, "CAT-B", listOf(CatalogWorkspace("W2", "w", sessions = listOf(session))),
            versions = CatalogVersions(checkedClose = null))
        assertTrue(SessionAction.servesClose(supported, windowFresh = true, fallbackCheckedClose = false))
        assertTrue(!SessionAction.servesClose(supported, windowFresh = false, fallbackCheckedClose = true))
        // снимок с явным versions без checkedClose не наследует чужой флаг потока
        assertTrue(!SessionAction.servesClose(unsupported, windowFresh = true, fallbackCheckedClose = true))
        val group = SessionAction.closing(supported, "WIN-A", "s1", windowFresh = true)!!
        assertEquals("CAT-A", group.catalog)
        assertEquals(listOf("C1"), group.companions.map { it.id })
        assertTrue(SessionAction.companionsChanged(listOf(child), listOf(child, CatalogSession("C2", "db", parent = "S1"))))
        assertTrue(!SessionAction.companionsChanged(listOf(child, CatalogSession("C2", "db")), listOf(CatalogSession("c2", "db"), CatalogSession("c1", "logs"))))
    }

    @Test fun snoozeOwnerRecheckRejectsStaleOwnerOrWakesParentChange() {
        val now = 1_000.0
        val parentSnoozed = CatalogSession("P", "parent", snooze = CatalogSnooze(until = 5_000.0, mode = "never"))
        val child = CatalogSession("C", "child", parent = "P")
        val snap1 = CatalogSnapshot("e", 1, "CAT", listOf(CatalogWorkspace("W", "w", sessions = listOf(parentSnoozed, child))))
        val vis1 = SnoozeVisibility(snap1, now)
        assertEquals("P", vis1.owner("C"))
        assertTrue(Snooze.holdsDelivery(snap1, "C", now))
        val row1 = vis1.of("C")!!
        assertTrue(Snooze.ownerStillMatches(snap1, "C", row1.owner, now))
        assertTrue(Snooze.unsnoozeStillMatches(snap1, "C", row1, now))

        // родитель проснулся, а компаньон получил свой snooze: владелец сменился с P на C
        val snap2 = CatalogSnapshot("e", 2, "CAT", listOf(CatalogWorkspace("W", "w", sessions = listOf(
            parentSnoozed.copy(snooze = null), child.copy(snooze = CatalogSnooze(until = 5_000.0, mode = "never")),
        ))))
        assertTrue(!Snooze.ownerStillMatches(snap2, "C", row1.owner, now))
        assertTrue(!Snooze.unsnoozeStillMatches(snap2, "C", row1, now))

        // у компаньона был свой snooze, потом уснул родитель: владелец остался C, но wakesParent стал true
        val rowOwn = SnoozeVisibility(snap2, now).of("C")!!
        val snap3 = CatalogSnapshot("e", 3, "CAT", listOf(CatalogWorkspace("W", "w", sessions = listOf(
            parentSnoozed, child.copy(snooze = CatalogSnooze(until = 5_000.0, mode = "never")),
        ))))
        assertTrue(Snooze.ownerStillMatches(snap3, "C", rowOwn.owner, now))
        assertTrue(!Snooze.unsnoozeStillMatches(snap3, "C", rowOwn, now))

        // под открытым меню неусыплённая строка получила snooze (null -> owner): считаем изменением
        assertTrue(!Snooze.ownerStillMatches(snap1, "C", expectedOwner = null, now))
        assertTrue(!Snooze.unsnoozeStillMatches(snap1, "C", expected = null, now))
        assertTrue(!Snooze.ownerStillMatches(null, "C", expectedOwner = null, now))
    }

    @Test fun questionRowOpenSelectsTheAskingSplitPane() {
        val ep = CatalogEndpoint("/zmx", "/tmp")
        val primary = CatalogPane("P-PRIMARY", "agterm-1", ep)
        val asking = CatalogPane("P-ASK", "agterm-2", ep)
        val session = CatalogSession(
            id = "S1",
            name = "split",
            primary = "P-PRIMARY",
            axis = "vertical",
            status = CatalogStatus("active", pane = "P-PRIMARY"),
            question = CatalogQuestion(kotlinx.serialization.json.buildJsonObject { put("id", kotlinx.serialization.json.JsonPrimitive("q1")) }, "P-ASK"),
            panes = listOf(primary, asking),
        )
        assertEquals("P-ASK", session.attachPane()?.identity)
        assertEquals("P-ASK", session.attachPane(session.question?.pane)?.identity)
    }
}
