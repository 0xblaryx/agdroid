package dev.agdroid.ui

import android.content.Context
import android.content.Intent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.agdroid.R
import dev.agdroid.core.AlertRules
import dev.agdroid.hosts.Host
import dev.agdroid.hosts.HostStore
import dev.agdroid.service.WatchNotifications
import dev.agdroid.service.WatchService
import dev.agdroid.ssh.FakeMac
import dev.agdroid.ssh.HostConnection
import dev.agdroid.ssh.HostLogin
import dev.agdroid.ssh.ecKeyPair
import dev.agdroid.ssh.ecOpenSsh
import org.robolectric.Shadows
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Действия над сессиями мака от нажатия до команды: касаются той сессии, на которую нажали, уходят один раз,
 * а отказ и молчание мака видны.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class HostActionsTest {
    @get:Rule val rule = createEmptyComposeRule()
    private val ctx = ApplicationProvider.getApplicationContext<Context>()

    private val window = "7AD05211-9E89-434B-BA33-41F431BE096D"
    private val workspace = "00FFDFF6-DE4B-46C0-BCB6-61A10760CDFA"
    private val id = "38B510D1-2C4F-4686-8AA0-72052852E8B9"
    private var rev = 2

    private fun FakeMac.delta(kind: String, fields: String) =
        catalogOut!!("""{"frame":{"epoch":"D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity","kind":"$kind","rev":${++rev},$fields},"kind":"catalog.window","window":"$window"}""")
    private fun FakeMac.add(session: String, name: String, extra: String = "") = delta("session.added",
        """"workspace":"$workspace","index":9,"session":{"id":"$session","name":"$name","lifecycle":"live","primary":"P-$session"$extra,"panes":[{"identity":"P-$session","daemon":"agterm-22222222222222222222222222222222","endpoint":{"executable":"/zmx","socketDirectory":"/tmp"}}]}""")

    private fun onMac(prepare: (FakeMac) -> Unit = {}, block: (FakeMac, Host) -> Unit) = withMac(rule, ctx, { mac, host ->
        ActivityScenario.launch(MainActivity::class.java).use { waitForTag("session:$id"); block(mac, host) }
    }, prepare)

    private fun waitForTag(tag: String) = rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty() }
    private fun waitFor(text: String) = rule.waitUntil(10_000) { rule.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty() }
    private fun menu(session: String, action: RowAction) {
        waitForTag("session:$session")
        rule.onNodeWithTag("session:$session").performSemanticsAction(SemanticsActions.OnLongClick)
        waitForTag("row-action:$action")
        rule.onNodeWithTag("row-action:$action").performClick()
    }

    // пока окно спрашивало, на маке появился компаньон: мак отказывает, и второе «да» — уже про обе сессии
    @Test fun aCloseAsksAgainWhenAnotherSessionWouldGoToo() = onMac({ it.checkedClose = true }) { mac, _ ->
        mac.sessionReply = { if (it.endsWith("--expect-companions=T --json")) """{"ok":true}""" else """{"ok":false,"error":"companions changed"}""" }
        menu(id, RowAction.CLOSE)
        mac.add("T", "tests", ""","parent":"$id"""")
        waitForTag("session:T")
        rule.onNodeWithTag("close-do").performClick()
        waitFor(ctx.getString(R.string.session_close_companions, "tests"))
        assertEquals(listOf("session close --target $id --window $window --expect-companions  --json"), mac.sessionCommands.toList())
        rule.onNodeWithTag("close-do").performClick()
        rule.waitUntil(10_000) { mac.sessionCommands.size == 2 }
        assertEquals("session close --target $id --window $window --expect-companions=T --json", mac.sessionCommands.last())
        rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("working")).fetchSemanticsNodes().isEmpty() }
        rule.onNodeWithTag("close-do").assertDoesNotExist()
        rule.onNodeWithTag("outcome-ok").assertDoesNotExist()
    }

    // связь пропала после отправки: мак мог успеть, поэтому телефон не повторяет, а говорит об этом
    @Test fun anActionWithoutAnAnswerIsNotSentAgain() = onMac { mac, _ ->
        mac.sessionReply = { null }
        menu(id, RowAction.RENAME)
        rule.onNodeWithTag("rename-field").performTextReplacement("--release")
        rule.onNodeWithTag("rename-do").performClick()
        waitForTag("outcome-ok")
        assertEquals(listOf("session rename --target $id --window $window --json -- --release"), mac.sessionCommands.toList())
        rule.onNodeWithTag("outcome-ok").performClick()
        rule.onNodeWithTag("session:$id").assertIsDisplayed()
    }

    // шрифт терминала имеет ширину только с настоящей графикой
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun theNewSessionOpensWhenTheMacListsIt() = onMac { mac, _ ->
        mac.sessionReply = { """{"ok":true,"result":{"id":"n1"}}""" }
        menu(id, RowAction.COMPANION)
        rule.waitUntil(10_000) { mac.sessionCommands.size == 1 }
        assertEquals("session new --parent $id --window $window --no-select --json", mac.sessionCommands.single())
        mac.add("OTHER", "other") // чужая сессия, созданная тогда же, не открывается вместо своей
        mac.add("N1", "new one", ""","parent":"$id"""")
        waitForTag("terminal")
        rule.onNodeWithText("new one", substring = true).assertIsDisplayed()
    }

    // усыплённую сначала будим; пока будили, она закончилась — говорим это, а не открываем пустой терминал
    @Test fun aSnoozedSessionIsWokenBeforeItOpens() = onMac { mac, host ->
        val until = System.currentTimeMillis() / 1000 + 3600
        mac.add("S", "sleeper", ""","snooze":{"until":$until,"mode":"never","showing":false}""")
        waitForTag("sessions-snoozed")
        rule.onNodeWithTag("sessions-snoozed").performClick()
        waitForTag("session:S")
        mac.sessionReply = {
            mac.delta("session.changed", """"session":{"id":"S","name":"sleeper","lifecycle":"ended","primary":""}""")
            """{"ok":true}"""
        }
        rule.onNodeWithTag("session:S").performClick()
        waitFor(ctx.getString(R.string.session_ended_on, "sleeper", host.name))
        assertEquals(listOf("session unsnooze --target S --window $window --json"), mac.sessionCommands.toList())
        rule.onNodeWithTag("terminal").assertDoesNotExist()
    }

    @Test fun anAnswerGoesOnceToThePaneThatAsked() = onMac { mac, _ ->
        mac.add("Q", "asker", ""","question":{"pane":"P-Q","ask":{"id":"a1","title":"Deploy now?","buttons":[{"id":"y","label":"Ship it"},{"id":"n","label":"Wait"}]}}""")
        mac.answerReply = "garbage" // ответ не разобрать: принят ли, неизвестно
        waitForTag("session:Q")
        rule.onAllNodesWithTag("session:Q")[0].performClick() // сессия с вопросом стоит ещё и в «Ждут вас»
        waitFor("Ship it")
        rule.onNodeWithText("Ship it").performClick()
        waitFor(ctx.getString(R.string.answer_unknown, ctx.getString(R.string.mac_bad_answer)))
        assertEquals(1, mac.answers.size)
        assertTrue(mac.answers.single(), mac.answers.single().contains("\"a1\"") && mac.answers.single().contains("\"y\""))
        assertTrue(mac.commands.last { it.contains("question answer") }.contains("P-Q"))
    }

    private fun withoutSessions(prepare: (FakeMac) -> Unit, block: () -> Unit) {
        Welcome.done(ctx)
        FakeMac().use { mac -> loggedInTo(mac) {
            prepare(mac)
            HostStore(ctx).save(Host("Mac Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true))
            ActivityScenario.launch(MainActivity::class.java).use {
                waitForTag("sessions-new")
                block()
            }
        } }
    }

    // мак не отдал окно: его сессии живы, список не говорит «сессий нет», а «Новая сессия» не грузится без конца
    @Test fun aWindowTheMacRefusesSaysWhy() = withoutSessions({ it.windowRefusal = "window is busy" }) {
        waitForTag("window-refused")
        rule.onNodeWithTag("window-refused").assertTextEquals("window is busy")
        rule.onNodeWithText(ctx.getString(R.string.sessions_none)).assertDoesNotExist()
        rule.onNodeWithTag("sessions-new").performClick()
        waitForTag("new-session-unavailable")
        rule.onNode(hasText("window is busy") and hasAnyAncestor(hasTestTag("new-session"))).assertExists()
        rule.onNodeWithText(ctx.getString(R.string.new_session_loading)).assertDoesNotExist()
    }

    @Test fun aMacWithoutWindowsDoesNotLoadForever() = withoutSessions({ it.windowsReply = """{"kind":"catalog.windows","windows":[]}""" }) {
        waitForTag("sessions-no-windows")
        rule.onNodeWithText(ctx.getString(R.string.sessions_no_windows)).assertIsDisplayed()
        rule.onNodeWithTag("sessions-new").assertIsNotEnabled()
        rule.onNodeWithTag("sessions-loading").assertDoesNotExist()
    }

    // по адресу ответил сервер с другим ключом: ключ телефона ему не предъявляем, обойти нельзя, удаление спрашивает
    @Test fun aHostWithAnotherKeyCanOnlyBeRemoved() {
        Welcome.done(ctx)
        val store = HostStore(ctx)
        FakeMac().use { mac -> loggedInTo(mac) {
            store.save(Host("Mac Studio", "127.0.0.1", mac.port, "me", ecOpenSsh(ecKeyPair()), "mac", presence = true))
            ActivityScenario.launch(MainActivity::class.java).use {
                waitForTag("key-mismatch")
                rule.onNodeWithTag("mismatch-presented").assertIsDisplayed()
                waitFor(mac.hostFingerprint)
                rule.onNodeWithTag("sessions").assertDoesNotExist()
                assertEquals(0, mac.authAttempts.get())
                rule.onNodeWithTag("mismatch-remove").performClick()
                rule.onNodeWithText(ctx.getString(R.string.cancel)).performClick()
                assertEquals(1, store.all().size)
                rule.onNodeWithTag("mismatch-remove").performClick()
                rule.onAllNodes(hasText(ctx.getString(R.string.forget)))[1].performClick()
                rule.waitForIdle()
                assertTrue(store.all().isEmpty())
            }
        } }
    }

    // Если окно B теряет свежесть, пока открыт диалог переименования/закрытия, подменю Snooze или QuestionCard,
    // команды для B не доходят до мака, а свежее окно A остаётся рабочим.
    @Test fun openMenusDialogsAndQuestionCardRejectCommandsWhenWindowBecomesPendingWhileFreshAWorks() {
        val winA = "11111111-1111-1111-1111-111111111111"
        val winB = "22222222-2222-2222-2222-222222222222"
        val asksB = AtomicInteger(0)
        val allowBResub = CountDownLatch(1)

        fun outerHello() =
            """{"hello":{"versions":{"catalog":1,"checkedClose":true,"live":true,"protocol":1,"server":"0.50.0","statusSince":true,"windows":true}},"kind":"hello"}"""
        fun winHello(w: String, epoch: String) =
            """{"frame":{"hello":{"epoch":"$epoch","version":1},"kind":"hello"},"kind":"catalog.window","window":"$w"}"""
        fun snapA() =
            """{"frame":{"kind":"snapshot","snapshot":{"catalogID":"$winA","epoch":"EA","rev":1,"workspaces":[{"id":"WA","name":"api","sessions":[{"cwd":"/tmp/a","id":"SA","lifecycle":"live","name":"Alpha","panes":[{"daemon":"agterm-1","identity":"PA","endpoint":{"executable":"/zmx","socketDirectory":"/tmp"}}],"primary":"PA"}]}]}},"kind":"catalog.window","window":"$winA"}"""
        fun snapB(epoch: String) =
            """{"frame":{"kind":"snapshot","snapshot":{"catalogID":"$winB","epoch":"$epoch","rev":1,"workspaces":[{"id":"WB","name":"web","sessions":[{"cwd":"/tmp/b","id":"SB","lifecycle":"live","name":"Beta","panes":[{"daemon":"agterm-2","identity":"PB","endpoint":{"executable":"/zmx","socketDirectory":"/tmp"}}],"primary":"PB","question":{"pane":"PB","ask":{"id":"qB","title":"Approve B?","buttons":[{"id":"y","label":"Ship B"}]}}}]}]}},"kind":"catalog.window","window":"$winB"}"""

        Welcome.done(ctx)
        FakeMac().use { mac -> loggedInTo(mac) {
            mac.onCatalogLine = { line, write, _ ->
                when {
                    line.startsWith("""{"hello"""") -> {
                        write(outerHello())
                        write("""{"kind":"catalog.windows","windows":[{"id":"$winA","name":"Win A"},{"id":"$winB","name":"Win B"}]}""")
                        true
                    }
                    line.contains(winA) && line.contains("\"hello\"") -> {
                        write(winHello(winA, "EA")); write(snapA()); true
                    }
                    line.contains(winB) && line.contains("\"hello\"") -> {
                        if (asksB.incrementAndGet() == 1) {
                            write(winHello(winB, "EB1")); write(snapB("EB1"))
                        } else {
                            // Удерживаем повторную подписку B, чтобы B оставалось pending, пока A свежее
                            Thread {
                                if (allowBResub.await(10, TimeUnit.SECONDS)) {
                                    write(winHello(winB, "EB2")); write(snapB("EB2"))
                                }
                            }.start()
                        }
                        true
                    }
                    else -> false
                }
            }
            HostStore(ctx).save(Host("Mac Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true))
            try {
                ActivityScenario.launch(MainActivity::class.java).use {
                    waitForTag("session:SA")
                    waitForTag("session:SB")

                    // 1. Открываем подменю Snooze для B и диалог «Переименовать» для B, затем срываем ревизию B → B уходит в pending (resubscribe)
                    rule.onNodeWithTag("sessions").performScrollToNode(hasTestTag("session:SB"))
                    rule.onAllNodesWithTag("session:SB")[0].performSemanticsAction(SemanticsActions.OnLongClick)
                    waitForTag("row-action:SNOOZE")
                    rule.onNodeWithTag("row-action:SNOOZE").performClick()
                    waitForTag("snooze:1h")
                    // Разрыв rev на B → B становится pending/stale, открытое подменю Snooze сразу закрывается и не шлёт команду
                    mac.catalogOut!!("""{"frame":{"epoch":"EB1","kind":"catalog.skip","rev":99},"kind":"catalog.window","window":"$winB"}""")
                    rule.waitUntil(5_000) {
                        rule.onAllNodes(hasTestTag("snooze:1h")).fetchSemanticsNodes().isEmpty()
                    }
                    assertTrue("команда Snooze для ожидающего B не должна уйти: ${mac.sessionCommands}", mac.sessionCommands.isEmpty())

                    // 2. В это же время свежее окно A принимает команды нормально
                    rule.onNodeWithTag("sessions").performScrollToNode(hasTestTag("session:SA"))
                    rule.onNodeWithTag("session:SA").performSemanticsAction(SemanticsActions.OnLongClick)
                    waitForTag("row-action:RENAME")
                    rule.onNodeWithTag("row-action:RENAME").performClick()
                    waitForTag("rename-do")
                    rule.onNodeWithTag("rename-field").performTextReplacement("Alpha2")
                    rule.onNodeWithTag("rename-do").assertIsEnabled()
                    rule.onNodeWithTag("rename-do").performClick()
                    rule.waitUntil(5_000) { mac.sessionCommands.size == 1 }
                    assertTrue(mac.sessionCommands.single().contains("--target SA --window $winA"))

                    // 3. Возвращаем B в свежее состояние, открываем диалог «Переименовать» для B и снова срываем B в pending
                    allowBResub.countDown()
                    rule.waitUntil(5_000) {
                        runCatching { rule.onAllNodesWithTag("session:SB")[0].assertIsEnabled(); true }.getOrDefault(false)
                    }
                    val holdB3 = CountDownLatch(1)
                    val prevHandler = mac.onCatalogLine
                    mac.onCatalogLine = { line, write, idx ->
                        if (line.contains(winB) && line.contains("\"hello\"")) {
                            Thread {
                                if (holdB3.await(10, TimeUnit.SECONDS)) {
                                    write(winHello(winB, "EB3")); write(snapB("EB3"))
                                }
                            }.start(); true
                        } else prevHandler?.invoke(line, write, idx) == true
                    }
                    rule.onNodeWithTag("sessions").performScrollToNode(hasTestTag("session:SB"))
                    rule.onAllNodesWithTag("session:SB")[0].performSemanticsAction(SemanticsActions.OnLongClick)
                    waitForTag("row-action:RENAME")
                    rule.onNodeWithTag("row-action:RENAME").performClick()
                    waitForTag("rename-do")
                    mac.catalogOut!!("""{"frame":{"epoch":"EB2","kind":"catalog.skip","rev":99},"kind":"catalog.window","window":"$winB"}""")
                    rule.waitUntil(5_000) {
                        runCatching { rule.onNodeWithTag("rename-do").assertIsNotEnabled(); true }.getOrDefault(false)
                    }
                    rule.onNodeWithTag("rename-do").performClick()
                    rule.waitForIdle()
                    assertEquals("команда переименования для ожидающего B не должна уйти", 1, mac.sessionCommands.size)
                    rule.onNodeWithText(ctx.getString(R.string.cancel)).performClick()

                    // 4. Возвращаем B в свежее состояние, открываем QuestionCard по B, снова срываем B в pending:
                    // кнопки ответа и «Открыть сессию» выключаются и не шлют ответ на мак
                    holdB3.countDown()
                    rule.waitUntil(5_000) {
                        runCatching { rule.onAllNodesWithTag("session:SB")[0].assertIsEnabled(); true }.getOrDefault(false)
                    }
                    rule.onAllNodesWithTag("session:SB")[0].performClick()
                    waitFor("Ship B")
                    val holdB4 = CountDownLatch(1)
                    mac.onCatalogLine = { line, write, idx ->
                        if (line.contains(winB) && line.contains("\"hello\"")) {
                            Thread { holdB4.await(5, TimeUnit.SECONDS) }.start(); true
                        } else prevHandler?.invoke(line, write, idx) == true
                    }
                    mac.catalogOut!!("""{"frame":{"epoch":"EB3","kind":"catalog.skip","rev":99},"kind":"catalog.window","window":"$winB"}""")
                    rule.waitUntil(5_000) {
                        runCatching { rule.onNodeWithText("Ship B").assertIsNotEnabled(); true }.getOrDefault(false)
                    }
                    rule.onNodeWithTag("question-open-session").assertIsNotEnabled()
                    rule.onNodeWithText("Ship B").performClick()
                    rule.waitForIdle()
                    assertTrue("ответ по устаревшему окну B не должен уйти: ${mac.answers}", mac.answers.isEmpty())
                    holdB4.countDown()
                }
            } finally {
                allowBResub.countDown()
            }
        } }
    }

    // Уведомление для окна B (из настоящего production PendingIntent) не открывает тёзку из свежего окна A,
    // пока не придёт свежий снапшот B; а legacy-уведомление без окна не угадывает A при ожидающем или дублирующем B.
    @Test fun notificationTapForPendingWindowBWaitsForFreshBAndDoesNotOpenDuplicateInA() {
        val winA = "11111111-1111-1111-1111-111111111111"
        val winB = "22222222-2222-2222-2222-222222222222"
        val releaseB = CountDownLatch(1)
        val bAskSeen = CountDownLatch(1)

        fun outerHello() =
            """{"hello":{"versions":{"catalog":1,"checkedClose":true,"live":true,"protocol":1,"server":"0.50.0","statusSince":true,"windows":true}},"kind":"hello"}"""
        fun winHello(w: String, epoch: String) =
            """{"frame":{"hello":{"epoch":"$epoch","version":1},"kind":"hello"},"kind":"catalog.window","window":"$w"}"""
        fun snap(w: String, epoch: String, title: String, qTitle: String) =
            """{"frame":{"kind":"snapshot","snapshot":{"catalogID":"$w","epoch":"$epoch","rev":1,"workspaces":[{"id":"W-$w","name":"work","sessions":[{"cwd":"/tmp","id":"DUP-1","lifecycle":"live","name":"$title","panes":[{"daemon":"agterm-1","identity":"P-$w","endpoint":{"executable":"/zmx","socketDirectory":"/tmp"}}],"primary":"P-$w","question":{"pane":"P-$w","ask":{"id":"q-$w","title":"$qTitle","buttons":[{"id":"y","label":"Yes $title"}]}}}]}]}},"kind":"catalog.window","window":"$w"}"""

        Welcome.done(ctx)
        WatchService.channels(ctx)
        FakeMac().use { mac -> loggedInTo(mac) {
            mac.onCatalogLine = { line, write, _ ->
                when {
                    line.startsWith("""{"hello"""") -> {
                        write(outerHello())
                        write("""{"kind":"catalog.windows","windows":[{"id":"$winA","name":"Win A"},{"id":"$winB","name":"Win B"}]}""")
                        true
                    }
                    line.contains(winA) && line.contains("\"hello\"") -> {
                        write(winHello(winA, "EA")); write(snap(winA, "EA", "FromA", "Question in A")); true
                    }
                    line.contains(winB) && line.contains("\"hello\"") -> {
                        bAskSeen.countDown()
                        Thread {
                            if (releaseB.await(10, TimeUnit.SECONDS)) {
                                write(winHello(winB, "EB")); write(snap(winB, "EB", "FromB", "Question in B"))
                            }
                        }.start()
                        true
                    }
                    else -> false
                }
            }
            val host = Host("Mac Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true)
            HostStore(ctx).save(host)

            // Создаём настоящие production PendingIntent для окон A и B с одинаковым sessionId "DUP-1"
            val nm = ctx.getSystemService(android.app.NotificationManager::class.java)
            WatchNotifications.notify(ctx, host, AlertRules.Alert("DUP-1", "FromA", winA, "q-$winA", "Question in A"))
            WatchNotifications.notify(ctx, host, AlertRules.Alert("DUP-1", "FromB", winB, "q-$winB", "Question in B"))
            val notes = nm.activeNotifications.filter { it.tag == WatchNotifications.hostTag(host) }
            val intentA = Shadows.shadowOf(notes.single { it.notification.extras.getString(WatchService.EXTRA_WINDOW) == winA }.notification.contentIntent).savedIntent
            val intentB = Shadows.shadowOf(notes.single { it.notification.extras.getString(WatchService.EXTRA_WINDOW) == winB }.notification.contentIntent).savedIntent
            assertEquals(winA, intentA.getStringExtra(WatchService.EXTRA_WINDOW))
            assertEquals(winB, intentB.getStringExtra(WatchService.EXTRA_WINDOW))
            assertTrue("PendingIntent для A и B должны иметь разные data URI", intentA.data != intentB.data)

            try {
                // 1. Тап по production PendingIntent окна B: A уже свежее (с тем же DUP-1), B в ожидании (ждём барьер bAskSeen)
                ActivityScenario.launch<MainActivity>(intentB).use {
                    waitFor("FromA")
                    assertTrue(bAskSeen.await(5, TimeUnit.SECONDS))
                    rule.waitForIdle()
                    rule.onNodeWithTag("question").assertDoesNotExist()
                    rule.onNodeWithText("Yes FromA").assertDoesNotExist()

                    // Отпускаем свежий снапшот B → открывается именно вопрос из окна B
                    releaseB.countDown()
                    waitForTag("question")
                    rule.onNode(hasText("Yes FromB") and hasAnyAncestor(hasTestTag("question"))).assertIsDisplayed()
                    rule.onNode(hasText("Question in B") and hasAnyAncestor(hasTestTag("question"))).assertIsDisplayed()
                    rule.onNode(hasText("Yes FromA") and hasAnyAncestor(hasTestTag("question"))).assertDoesNotExist()
                }
            } finally {
                releaseB.countDown()
            }

            // 2. Legacy-уведомление без EXTRA_WINDOW при дубликате DUP-1 в A и B: не открывает A, пока B в ожидании,
            // и при полном списке с обоими дубликатами остаётся на списке (не угадывает чужое окно)
            val releaseB2 = CountDownLatch(1)
            val bAsk2 = CountDownLatch(1)
            mac.onCatalogLine = { line, write, _ ->
                when {
                    line.startsWith("""{"hello"""") -> {
                        write(outerHello())
                        write("""{"kind":"catalog.windows","windows":[{"id":"$winA","name":"Win A"},{"id":"$winB","name":"Win B"}]}""")
                        true
                    }
                    line.contains(winA) && line.contains("\"hello\"") -> {
                        write(winHello(winA, "EA2")); write(snap(winA, "EA2", "FromA", "Question in A")); true
                    }
                    line.contains(winB) && line.contains("\"hello\"") -> {
                        bAsk2.countDown()
                        Thread {
                            if (releaseB2.await(10, TimeUnit.SECONDS)) {
                                write(winHello(winB, "EB2")); write(snap(winB, "EB2", "FromB", "Question in B"))
                            }
                        }.start()
                        true
                    }
                    else -> false
                }
            }
            val legacyTap = Intent(ctx, MainActivity::class.java)
                .putExtra(WatchService.EXTRA_HOST, WatchNotifications.hostTag(host))
                .putExtra(WatchService.EXTRA_SESSION, "DUP-1")
            try {
                ActivityScenario.launch<MainActivity>(legacyTap).use {
                    waitFor("FromA")
                    assertTrue(bAsk2.await(5, TimeUnit.SECONDS))
                    rule.waitForIdle()
                    rule.onNodeWithTag("question").assertDoesNotExist()

                    releaseB2.countDown()
                    waitFor("FromB")
                    rule.waitForIdle()
                    rule.onNodeWithTag("question").assertDoesNotExist()
                }
            } finally {
                releaseB2.countDown()
            }
        } }
    }

    // Если окно B теряет свежесть ПОСЛЕ проверки на Main, пока воркер ждёт SSH-вход, ни мутация (Rename),
    // ни ответ на вопрос (QuestionCard) не доходят до мака, а свежее окно A работает нормально.
    @Test fun heldActionLoginRevalidatesAuthorityAfterLoginAndDropsStaleBMutationAndAnswer() {
        val winA = "11111111-1111-1111-1111-111111111111"
        val winB = "22222222-2222-2222-2222-222222222222"
        val holdBResub1 = CountDownLatch(1)
        val holdBResub2 = CountDownLatch(1)
        val asksB = AtomicInteger(0)

        fun outerHello() =
            """{"hello":{"versions":{"catalog":1,"checkedClose":true,"live":true,"protocol":1,"server":"0.50.0","statusSince":true,"windows":true}},"kind":"hello"}"""
        fun winHello(w: String, epoch: String) =
            """{"frame":{"hello":{"epoch":"$epoch","version":1},"kind":"hello"},"kind":"catalog.window","window":"$w"}"""
        fun snapA() =
            """{"frame":{"kind":"snapshot","snapshot":{"catalogID":"$winA","epoch":"EA","rev":1,"workspaces":[{"id":"WA","name":"api","sessions":[{"cwd":"/tmp/a","id":"SA","lifecycle":"live","name":"Alpha","panes":[{"daemon":"agterm-1","identity":"PA","endpoint":{"executable":"/zmx","socketDirectory":"/tmp"}}],"primary":"PA"}]}]}},"kind":"catalog.window","window":"$winA"}"""
        fun snapB(epoch: String) =
            """{"frame":{"kind":"snapshot","snapshot":{"catalogID":"$winB","epoch":"$epoch","rev":1,"workspaces":[{"id":"WB","name":"web","sessions":[{"cwd":"/tmp/b","id":"SB","lifecycle":"live","name":"Beta","panes":[{"daemon":"agterm-2","identity":"PB","endpoint":{"executable":"/zmx","socketDirectory":"/tmp"}}],"primary":"PB","question":{"pane":"PB","ask":{"id":"qB","title":"Approve B?","buttons":[{"id":"y","label":"Ship B"}]}}}]}]}},"kind":"catalog.window","window":"$winB"}"""

        Welcome.done(ctx)
        FakeMac().use { mac ->
            val phone = ecKeyPair()
            mac.allowed += ecOpenSsh(phone)
            val loginGate = java.util.concurrent.atomic.AtomicReference<Pair<CountDownLatch, CountDownLatch>?>(null)
            val origAuth = HostLogin.auth
            HostLogin.auth = {
                loginGate.getAndSet(null)?.let { (entered, release) ->
                    entered.countDown()
                    release.await(10, TimeUnit.SECONDS)
                }
                HostConnection.Auth.Key(phone)
            }
            mac.onCatalogLine = { line, write, _ ->
                when {
                    line.startsWith("""{"hello"""") -> {
                        write(outerHello())
                        write("""{"kind":"catalog.windows","windows":[{"id":"$winA","name":"Win A"},{"id":"$winB","name":"Win B"}]}""")
                        true
                    }
                    line.contains(winA) && line.contains("\"hello\"") -> {
                        write(winHello(winA, "EA")); write(snapA()); true
                    }
                    line.contains(winB) && line.contains("\"hello\"") -> {
                        when (asksB.incrementAndGet()) {
                            1 -> { write(winHello(winB, "EB1")); write(snapB("EB1")) }
                            2 -> Thread {
                                if (holdBResub1.await(10, TimeUnit.SECONDS)) {
                                    write(winHello(winB, "EB2")); write(snapB("EB2"))
                                }
                            }.start()
                            else -> Thread { holdBResub2.await(10, TimeUnit.SECONDS) }.start()
                        }
                        true
                    }
                    else -> false
                }
            }
            HostStore(ctx).save(Host("Mac Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true))
            try {
                ActivityScenario.launch(MainActivity::class.java).use {
                    waitForTag("session:SA")
                    waitForTag("session:SB")

                    // 1. Удерживаем SSH-вход для переименования B: Main пропустил свежую B, затем B теряет свежесть, отпускаем вход
                    val renameEntered = CountDownLatch(1)
                    val renameRelease = CountDownLatch(1)
                    loginGate.set(renameEntered to renameRelease)

                    rule.onNodeWithTag("sessions").performScrollToNode(hasTestTag("session:SB"))
                    rule.onAllNodesWithTag("session:SB")[0].performSemanticsAction(SemanticsActions.OnLongClick)
                    waitForTag("row-action:RENAME")
                    rule.onNodeWithTag("row-action:RENAME").performClick()
                    waitForTag("rename-do")
                    rule.onNodeWithTag("rename-field").performTextReplacement("BetaStale")
                    rule.onNodeWithTag("rename-do").performClick()

                    assertTrue("воркер переименования должен дойти до SSH-входа", renameEntered.await(5, TimeUnit.SECONDS))
                    // Отзываем свежесть B, пока вход удерживается
                    mac.catalogOut!!("""{"frame":{"epoch":"EB1","kind":"catalog.skip","rev":99},"kind":"catalog.window","window":"$winB"}""")
                    rule.waitUntil(5_000) {
                        runCatching { rule.onAllNodesWithTag("session:SB")[0].assertIsNotEnabled(); true }.getOrDefault(false)
                    }
                    renameRelease.countDown()
                    waitForTag("outcome-ok")
                    assertTrue("команда переименования B не должна уйти после потери свежести: ${mac.sessionCommands}", mac.sessionCommands.isEmpty())
                    rule.onNodeWithTag("outcome-ok").performClick()

                    // 2. Свежее окно A в этот же момент успешно отправляет команду
                    rule.onNodeWithTag("sessions").performScrollToNode(hasTestTag("session:SA"))
                    rule.onNodeWithTag("session:SA").performSemanticsAction(SemanticsActions.OnLongClick)
                    waitForTag("row-action:RENAME")
                    rule.onNodeWithTag("row-action:RENAME").performClick()
                    waitForTag("rename-do")
                    rule.onNodeWithTag("rename-field").performTextReplacement("AlphaFresh")
                    rule.onNodeWithTag("rename-do").performClick()
                    rule.waitUntil(5_000) { mac.sessionCommands.size == 1 }
                    assertTrue(mac.sessionCommands.single().contains("--target SA --window $winA"))

                    // 3. Восстанавливаем B, открываем QuestionCard, удерживаем SSH-вход ответа, отзываем B, отпускаем вход → 0 ответов на маке
                    holdBResub1.countDown()
                    rule.waitUntil(5_000) {
                        runCatching { rule.onAllNodesWithTag("session:SB")[0].assertIsEnabled(); true }.getOrDefault(false)
                    }
                    rule.onAllNodesWithTag("session:SB")[0].performClick()
                    waitFor("Ship B")
                    val ansEntered = CountDownLatch(1)
                    val ansRelease = CountDownLatch(1)
                    loginGate.set(ansEntered to ansRelease)
                    rule.onNodeWithText("Ship B").performClick()
                    assertTrue("воркер ответа должен дойти до SSH-входа", ansEntered.await(5, TimeUnit.SECONDS))
                    // Пока воркер удерживается, показывается «Sending…» (busy=true)
                    waitFor(ctx.getString(R.string.sending))
                    mac.catalogOut!!("""{"frame":{"epoch":"EB2","kind":"catalog.skip","rev":99},"kind":"catalog.window","window":"$winB"}""")
                    rule.waitUntil(5_000) {
                        runCatching { rule.onNodeWithTag("question-unavailable").assertExists(); true }.getOrDefault(false)
                    }
                    ansRelease.countDown()
                    // Ждём ФАКТИЧЕСКОГО завершения воркера (индикатор «Sending…» исчез и отказ записан в question-note/unavailable)
                    rule.waitUntil(5_000) {
                        rule.onAllNodes(hasText(ctx.getString(R.string.sending))).fetchSemanticsNodes().isEmpty()
                    }
                    assertTrue("ответ на вопрос B не должен уйти после потери свежести: ${mac.answers}", mac.answers.isEmpty())
                }
            } finally {
                holdBResub1.countDown()
                holdBResub2.countDown()
                HostLogin.auth = origAuth
            }
        }
    }

    // Если навигационный эффект (созданной сессии ИЛИ production PendingIntent уведомления) уже запланирован из свежей
    // композиции, а окно B теряет свежесть до чтения stream.state.value, эффект НЕ открывает устаревшую строку и
    // открывает её только после восстановления свежего B.
    @Test fun heldMainRevocationPreventsCreatedSessionAndQueuedNotificationFromOpening() {
        val winA = "11111111-1111-1111-1111-111111111111"
        val winB = "22222222-2222-2222-2222-222222222222"
        val holdBResub1 = CountDownLatch(1)
        val asksB = AtomicInteger(0)

        fun outerHello() =
            """{"hello":{"versions":{"catalog":1,"checkedClose":true,"live":true,"protocol":1,"server":"0.50.0","statusSince":true,"windows":true}},"kind":"hello"}"""
        fun winHello(w: String, epoch: String) =
            """{"frame":{"hello":{"epoch":"$epoch","version":1},"kind":"hello"},"kind":"catalog.window","window":"$w"}"""
        fun snapA() =
            """{"frame":{"kind":"snapshot","snapshot":{"catalogID":"$winA","epoch":"EA","rev":1,"workspaces":[{"id":"WA","name":"api","sessions":[{"cwd":"/tmp/a","id":"SA","lifecycle":"live","name":"Alpha","panes":[{"daemon":"agterm-1","identity":"PA","endpoint":{"executable":"/zmx","socketDirectory":"/tmp"}}],"primary":"PA"}]}]}},"kind":"catalog.window","window":"$winA"}"""
        fun snapB(epoch: String, withNew: Boolean, withQuestion: Boolean = false): String {
            val qField = if (withQuestion) ""","question":{"pane":"PB","ask":{"id":"qB","title":"Approve B?","buttons":[{"id":"y","label":"Ship B"}]}}""" else ""
            val newItem = if (withNew) """{"cwd":"/tmp/b","id":"N-B","lifecycle":"live","name":"CreatedB","panes":[{"daemon":"agterm-3","identity":"PN","endpoint":{"executable":"/zmx","socketDirectory":"/tmp"}}],"primary":"PN"},""" else ""
            return """{"frame":{"kind":"snapshot","snapshot":{"catalogID":"$winB","epoch":"$epoch","rev":1,"workspaces":[{"id":"WB","name":"web","sessions":[$newItem{"cwd":"/tmp/b","id":"SB","lifecycle":"live","name":"Beta","panes":[{"daemon":"agterm-2","identity":"PB","endpoint":{"executable":"/zmx","socketDirectory":"/tmp"}}],"primary":"PB"$qField}]}]}},"kind":"catalog.window","window":"$winB"}"""
        }

        Welcome.done(ctx)
        WatchService.channels(ctx)
        FakeMac().use { mac -> loggedInTo(mac) {
            // Часть 1: эффект открытия свежесозданной сессии (created)
            mac.sessionReply = { """{"ok":true,"result":{"id":"N-B"}}""" }
            mac.onCatalogLine = { line, write, _ ->
                when {
                    line.startsWith("""{"hello"""") -> {
                        write(outerHello())
                        write("""{"kind":"catalog.windows","windows":[{"id":"$winA","name":"Win A"},{"id":"$winB","name":"Win B"}]}""")
                        true
                    }
                    line.contains(winA) && line.contains("\"hello\"") -> {
                        write(winHello(winA, "EA")); write(snapA()); true
                    }
                    line.contains(winB) && line.contains("\"hello\"") -> {
                        if (asksB.incrementAndGet() == 1) {
                            write(winHello(winB, "EB1")); write(snapB("EB1", withNew = false))
                        } else {
                            Thread {
                                if (holdBResub1.await(10, TimeUnit.SECONDS)) {
                                    write(winHello(winB, "EB2")); write(snapB("EB2", withNew = true))
                                }
                            }.start()
                        }
                        true
                    }
                    else -> false
                }
            }
            val host = Host("Mac Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true)
            HostStore(ctx).save(host)
            val createdIntercepted = java.util.concurrent.atomic.AtomicBoolean(false)
            try {
                MainActivity.beforeNavigationEffect = { kind, capturedFresh ->
                    if (kind == "created" && capturedFresh && createdIntercepted.compareAndSet(false, true)) {
                        // Эффект реально запланирован из свежей композиции с N-B! Срываем B ДО чтения stream.state.value!
                        mac.catalogOut!!("""{"frame":{"epoch":"EB1","kind":"catalog.skip","rev":99},"kind":"catalog.window","window":"$winB"}""")
                        val deadline = System.currentTimeMillis() + 5_000
                        while (asksB.get() < 2 && System.currentTimeMillis() < deadline) Thread.sleep(10)
                    }
                }
                ActivityScenario.launch(MainActivity::class.java).use {
                    waitForTag("session:SB")
                    rule.onNodeWithTag("sessions").performScrollToNode(hasTestTag("session:SB"))
                    rule.onNodeWithTag("session:SB").performSemanticsAction(SemanticsActions.OnLongClick)
                    waitForTag("row-action:COMPANION")
                    rule.onNodeWithTag("row-action:COMPANION").performClick()
                    waitForTag("working")

                    // Доставляем свежую N-B → Compose планирует LaunchedEffect(created) со свежим state,
                    // а хук срывает B прямо перед чтением stream.state.value!
                    mac.catalogOut!!("""{"frame":{"epoch":"EB1","kind":"session.added","rev":2,"workspace":"WB","index":0,"session":{"id":"N-B","name":"CreatedB","lifecycle":"live","primary":"PN","panes":[{"identity":"PN","daemon":"agterm-3","endpoint":{"executable":"/zmx","socketDirectory":"/tmp"}}]}},"kind":"catalog.window","window":"$winB"}""")
                    rule.waitUntil(5_000) { createdIntercepted.get() }
                    rule.waitForIdle()

                    assertTrue("эффект created обязан был запуститься из свежей композиции", createdIntercepted.get())
                    rule.onNodeWithTag("terminal").assertDoesNotExist()
                    rule.onNodeWithTag("working").assertExists()
                }
            } finally {
                MainActivity.beforeNavigationEffect = null
                holdBResub1.countDown()
            }

            // Часть 2: эффект навигации из НАСТОЯЩЕГО production PendingIntent уведомления
            val holdBResub2 = CountDownLatch(1)
            val asksB2 = AtomicInteger(0)
            mac.onCatalogLine = { line, write, _ ->
                when {
                    line.startsWith("""{"hello"""") -> {
                        write(outerHello())
                        write("""{"kind":"catalog.windows","windows":[{"id":"$winA","name":"Win A"},{"id":"$winB","name":"Win B"}]}""")
                        true
                    }
                    line.contains(winA) && line.contains("\"hello\"") -> {
                        write(winHello(winA, "EA2")); write(snapA()); true
                    }
                    line.contains(winB) && line.contains("\"hello\"") -> {
                        if (asksB2.incrementAndGet() == 1) {
                            write(winHello(winB, "EB3")); write(snapB("EB3", withNew = false, withQuestion = true))
                        } else {
                            Thread {
                                if (holdBResub2.await(10, TimeUnit.SECONDS)) {
                                    write(winHello(winB, "EB4")); write(snapB("EB4", withNew = false, withQuestion = true))
                                }
                            }.start()
                        }
                        true
                    }
                    else -> false
                }
            }
            val nm = ctx.getSystemService(android.app.NotificationManager::class.java)
            WatchNotifications.notify(ctx, host, AlertRules.Alert("SB", "Beta", winB, "qB", "Approve B?"))
            val noteB = nm.activeNotifications.single {
                it.tag == WatchNotifications.hostTag(host) && it.notification.extras.getString(WatchService.EXTRA_WINDOW) == winB
            }
            val intentB = Shadows.shadowOf(noteB.notification.contentIntent).savedIntent
            val notifIntercepted = java.util.concurrent.atomic.AtomicBoolean(false)
            try {
                MainActivity.beforeNavigationEffect = { kind, capturedFresh ->
                    if (kind == "notification" && capturedFresh && notifIntercepted.compareAndSet(false, true)) {
                        // Эффект уведомления запланирован из свежей композиции B → срываем B до чтения stream.state.value!
                        mac.catalogOut!!("""{"frame":{"epoch":"EB3","kind":"catalog.skip","rev":99},"kind":"catalog.window","window":"$winB"}""")
                        val deadline = System.currentTimeMillis() + 5_000
                        while (asksB2.get() < 2 && System.currentTimeMillis() < deadline) Thread.sleep(10)
                    }
                }
                ActivityScenario.launch<MainActivity>(intentB).use {
                    rule.waitUntil(5_000) { notifIntercepted.get() }
                    rule.waitForIdle()
                    assertTrue("эффект уведомления обязан был запуститься из свежей композиции", notifIntercepted.get())
                    rule.onNodeWithTag("question").assertDoesNotExist()

                    // Отпускаем свежий EB4 → теперь вопрос B открывается корректно!
                    holdBResub2.countDown()
                    waitForTag("question")
                    rule.onNode(hasText("Ship B") and hasAnyAncestor(hasTestTag("question"))).assertIsDisplayed()
                }
            } finally {
                MainActivity.beforeNavigationEffect = null
                holdBResub2.countDown()
            }
        } }
    }

    // Точные проверки целей мутаций на проводе (P2): если окно остаётся свежим, но родитель Duplicate/Companion исчез
    // или у сессии сменился владелец snooze, команда отклоняется без отправки на мак.
    @Test fun exactMutationTargetGuardsRejectRemovedAnchorAndChangedSnoozeOwnerWhileWindowStaysFresh() {
        val winB = "22222222-2222-2222-2222-222222222222"
        val until = System.currentTimeMillis() / 1000 + 3600

        fun outerHello() =
            """{"hello":{"versions":{"catalog":1,"checkedClose":true,"live":true,"protocol":1,"server":"0.50.0","statusSince":true,"windows":true}},"kind":"hello"}"""
        fun winHello() =
            """{"frame":{"hello":{"epoch":"EB","version":1},"kind":"hello"},"kind":"catalog.window","window":"$winB"}"""
        fun snapB() =
            """{"frame":{"kind":"snapshot","snapshot":{"catalogID":"$winB","epoch":"EB","rev":1,"workspaces":[{"id":"WB","name":"web","sessions":[{"cwd":"/tmp/b","id":"OWNER1","lifecycle":"live","name":"OwnerOne","snooze":{"until":$until,"mode":"never","showing":true},"panes":[{"daemon":"agterm-1","identity":"P1","endpoint":{"executable":"/zmx","socketDirectory":"/tmp"}}],"primary":"P1"},{"cwd":"/tmp/b","id":"SB","parent":"OWNER1","lifecycle":"live","name":"Beta","panes":[{"daemon":"agterm-2","identity":"PB","endpoint":{"executable":"/zmx","socketDirectory":"/tmp"}}],"primary":"PB"}]}]}},"kind":"catalog.window","window":"$winB"}"""

        Welcome.done(ctx)
        FakeMac().use { mac ->
            val phone = ecKeyPair()
            mac.allowed += ecOpenSsh(phone)
            val loginGate = java.util.concurrent.atomic.AtomicReference<Pair<CountDownLatch, CountDownLatch>?>(null)
            val origAuth = HostLogin.auth
            HostLogin.auth = {
                loginGate.getAndSet(null)?.let { (entered, release) ->
                    entered.countDown()
                    release.await(10, TimeUnit.SECONDS)
                }
                HostConnection.Auth.Key(phone)
            }
            mac.onCatalogLine = { line, write, _ ->
                when {
                    line.startsWith("""{"hello"""") -> {
                        write(outerHello())
                        write("""{"kind":"catalog.windows","windows":[{"id":"$winB","name":"Win B"}]}""")
                        true
                    }
                    line.contains(winB) && line.contains("\"hello\"") -> { write(winHello()); write(snapB()); true }
                    else -> false
                }
            }
            HostStore(ctx).save(Host("Mac Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true))
            try {
                ActivityScenario.launch(MainActivity::class.java).use {
                    waitForTag("session:SB")

                    // 1a. Открытое подменю «Snooze Parent for» на компаньоне SB (owner=OWNER1): пока подменю открыто,
                    // дельта на свежем окне B будит OWNER1 (owner меняется OWNER1 -> null) → подменю немедленно закрывается,
                    // чтобы тап не перенацелился на компаньона SB после перекомпозиции!
                    rule.onNodeWithTag("session:SB").performSemanticsAction(SemanticsActions.OnLongClick)
                    waitForTag("row-action:SNOOZE")
                    rule.onNodeWithTag("row-action:SNOOZE").performClick()
                    waitForTag("snooze:1h")
                    mac.catalogOut!!("""{"frame":{"epoch":"EB","kind":"session.changed","rev":2,"session":{"cwd":"/tmp/b","id":"OWNER1","lifecycle":"live","name":"OwnerAwakeWhileSubmenuOpen","panes":[{"daemon":"agterm-1","identity":"P1","endpoint":{"executable":"/zmx","socketDirectory":"/tmp"}}],"primary":"P1"}},"kind":"catalog.window","window":"$winB"}""")
                    waitFor("OwnerAwakeWhileSubmenuOpen")
                    rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("snooze:1h")).fetchSemanticsNodes().isEmpty() }
                    assertTrue("открытое подменю не должно отправлять команд при смене владельца: ${mac.sessionCommands}", mac.sessionCommands.isEmpty())

                    // Возвращаем snooze на OWNER1 (rev 3) для проверки отказа до чтения live-state и на проводе
                    mac.catalogOut!!("""{"frame":{"epoch":"EB","kind":"session.changed","rev":3,"session":{"cwd":"/tmp/b","id":"OWNER1","lifecycle":"live","name":"OwnerSnoozedForPreTap","snooze":{"until":$until,"mode":"never","showing":true},"panes":[{"daemon":"agterm-1","identity":"P1","endpoint":{"executable":"/zmx","socketDirectory":"/tmp"}}],"primary":"P1"}},"kind":"catalog.window","window":"$winB"}""")
                    waitFor("OwnerSnoozedForPreTap")

                    // 1a-bis. Гонка перед обработкой тапа (до чтения stream.state.value): дельта снимает snooze с OWNER1 →
                    // обработчик привязан к показанной строке (OWNER1) и НЕ перенацеливает команду на потомка SB!
                    val preTapIntercepted = java.util.concurrent.atomic.AtomicBoolean(false)
                    MainActivity.beforeSnooze = { displayedRow ->
                        if (preTapIntercepted.compareAndSet(false, true)) {
                            assertEquals("OWNER1", displayedRow.snooze?.owner)
                            mac.catalogOut!!("""{"frame":{"epoch":"EB","kind":"session.changed","rev":4,"session":{"cwd":"/tmp/b","id":"OWNER1","lifecycle":"live","name":"OwnerAwakeEarly","panes":[{"daemon":"agterm-1","identity":"P1","endpoint":{"executable":"/zmx","socketDirectory":"/tmp"}}],"primary":"P1"}},"kind":"catalog.window","window":"$winB"}""")
                            mac.catalogOut!!("""{"kind":"ping"}""")
                            val ackDeadline = System.currentTimeMillis() + 5_000
                            while (System.currentTimeMillis() < ackDeadline) {
                                val line = mac.catalogReceived.poll(50, TimeUnit.MILLISECONDS)
                                if (line?.contains("\"ack\"") == true) break
                            }
                        }
                    }
                    try {
                        rule.onNodeWithTag("session:SB").performSemanticsAction(SemanticsActions.OnLongClick)
                        waitForTag("row-action:SNOOZE")
                        rule.onNodeWithTag("row-action:SNOOZE").performClick()
                        waitForTag("snooze:1h")
                        rule.onNodeWithTag("snooze:1h").performClick()
                        assertTrue(preTapIntercepted.get())
                        waitForTag("outcome-ok")
                        assertTrue("ранняя смена владельца snooze не должна перенацеливать команду на SB: ${mac.sessionCommands}", mac.sessionCommands.isEmpty())
                        rule.onNodeWithTag("outcome-ok").performClick()
                    } finally {
                        MainActivity.beforeSnooze = null
                    }

                    // Возвращаем snooze на OWNER1 (rev 5) для проверки отказа на проводе при удержанном SSH-входе
                    mac.catalogOut!!("""{"frame":{"epoch":"EB","kind":"session.changed","rev":5,"session":{"cwd":"/tmp/b","id":"OWNER1","lifecycle":"live","name":"OwnerSnoozedAgain","snooze":{"until":$until,"mode":"never","showing":true},"panes":[{"daemon":"agterm-1","identity":"P1","endpoint":{"executable":"/zmx","socketDirectory":"/tmp"}}],"primary":"P1"}},"kind":"catalog.window","window":"$winB"}""")
                    waitFor("OwnerSnoozedAgain")

                    // 1b. Snooze: удерживаем SSH-вход, пока окно B СВЕЖЕЕ, но владелец snooze у SB меняется OWNER1 -> SB!
                    val snoozeEntered = CountDownLatch(1)
                    val snoozeRelease = CountDownLatch(1)
                    loginGate.set(snoozeEntered to snoozeRelease)
                    rule.onNodeWithTag("session:SB").performSemanticsAction(SemanticsActions.OnLongClick)
                    waitForTag("row-action:SNOOZE")
                    rule.onNodeWithTag("row-action:SNOOZE").performClick()
                    waitForTag("snooze:1h")
                    rule.onNodeWithTag("snooze:1h").performClick()
                    assertTrue(snoozeEntered.await(5, TimeUnit.SECONDS))

                    // Дельта снимает snooze с родителя OWNER1 (владелец snooze у SB меняется OWNER1 -> SB) при свежем окне B!
                    mac.catalogOut!!("""{"frame":{"epoch":"EB","kind":"session.changed","rev":6,"session":{"cwd":"/tmp/b","id":"OWNER1","lifecycle":"live","name":"OwnerAwake","panes":[{"daemon":"agterm-1","identity":"P1","endpoint":{"executable":"/zmx","socketDirectory":"/tmp"}}],"primary":"P1"}},"kind":"catalog.window","window":"$winB"}""")
                    waitFor("OwnerAwake")
                    snoozeRelease.countDown()
                    waitForTag("outcome-ok")
                    assertTrue("команда snooze для старого OWNER1 не должна уйти: ${mac.sessionCommands}", mac.sessionCommands.isEmpty())
                    rule.onNodeWithTag("outcome-ok").performClick()

                    // 1c. Самостоятельный snooze на SB (owner=SB): удерживаем SSH-вход на смене срока, мак будит SB
                    // (owner становится null, но id остаётся SB) → сравнение nullable-владельца НЕ даёт заново усыпить SB!
                    mac.catalogOut!!("""{"frame":{"epoch":"EB","kind":"session.changed","rev":7,"session":{"cwd":"/tmp/b","id":"SB","parent":"OWNER1","lifecycle":"live","name":"BetaSelfSnoozed","snooze":{"until":$until,"mode":"never","showing":true},"panes":[{"daemon":"agterm-2","identity":"PB","endpoint":{"executable":"/zmx","socketDirectory":"/tmp"}}],"primary":"PB"}},"kind":"catalog.window","window":"$winB"}""")
                    waitFor("BetaSelfSnoozed")
                    val selfEntered = CountDownLatch(1)
                    val selfRelease = CountDownLatch(1)
                    loginGate.set(selfEntered to selfRelease)
                    rule.onNodeWithTag("session:SB").performSemanticsAction(SemanticsActions.OnLongClick)
                    waitForTag("row-action:SNOOZE")
                    rule.onNodeWithTag("row-action:SNOOZE").performClick()
                    waitForTag("snooze:1h")
                    rule.onNodeWithTag("snooze:1h").performClick()
                    assertTrue(selfEntered.await(5, TimeUnit.SECONDS))

                    mac.catalogOut!!("""{"frame":{"epoch":"EB","kind":"session.changed","rev":8,"session":{"cwd":"/tmp/b","id":"SB","parent":"OWNER1","lifecycle":"live","name":"BetaSelfAwake","panes":[{"daemon":"agterm-2","identity":"PB","endpoint":{"executable":"/zmx","socketDirectory":"/tmp"}}],"primary":"PB"}},"kind":"catalog.window","window":"$winB"}""")
                    waitFor("BetaSelfAwake")
                    selfRelease.countDown()
                    waitForTag("outcome-ok")
                    assertTrue("снятый собственный snooze на SB не должен создаваться заново: ${mac.sessionCommands}", mac.sessionCommands.isEmpty())
                    rule.onNodeWithTag("outcome-ok").performClick()

                    // 2. CompanionOf: удерживаем SSH-вход, пока окно B СВЕЖЕЕ, но якорь SB исчезает в дельте!
                    val compEntered = CountDownLatch(1)
                    val compRelease = CountDownLatch(1)
                    loginGate.set(compEntered to compRelease)
                    rule.onNodeWithTag("session:SB").performSemanticsAction(SemanticsActions.OnLongClick)
                    waitForTag("row-action:COMPANION")
                    rule.onNodeWithTag("row-action:COMPANION").performClick()
                    assertTrue(compEntered.await(5, TimeUnit.SECONDS))

                    mac.catalogOut!!("""{"frame":{"epoch":"EB","kind":"session.removed","rev":9,"id":"SB"},"kind":"catalog.window","window":"$winB"}""")
                    rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("session:SB")).fetchSemanticsNodes().isEmpty() }
                    compRelease.countDown()
                    waitForTag("outcome-ok")
                    assertTrue("команда создания компаньона для исчезнувшей SB не должна уйти: ${mac.sessionCommands}", mac.sessionCommands.isEmpty())
                    rule.onNodeWithTag("outcome-ok").performClick()

                    // 3. SessionAction.New в существующей папке WB: удерживаем SSH-вход, папка WB исчезает в дельте при свежем окне B!
                    val newEntered = CountDownLatch(1)
                    val newRelease = CountDownLatch(1)
                    loginGate.set(newEntered to newRelease)
                    rule.onNodeWithTag("sessions-new").performClick()
                    waitForTag("new-session-workspace:web")
                    rule.onNodeWithTag("new-session-workspace:web").performClick()
                    assertTrue(newEntered.await(5, TimeUnit.SECONDS))

                    mac.catalogOut!!("""{"frame":{"epoch":"EB","kind":"workspace.removed","rev":10,"id":"WB"},"kind":"catalog.window","window":"$winB"}""")
                    rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("session:OWNER1")).fetchSemanticsNodes().isEmpty() }
                    newRelease.countDown()
                    waitForTag("outcome-ok")
                    assertTrue("команда создания сессии в исчезнувшей папке WB не должна уйти: ${mac.sessionCommands}", mac.sessionCommands.isEmpty())
                }
            } finally {
                HostLogin.auth = origAuth
            }
        }
    }
}
