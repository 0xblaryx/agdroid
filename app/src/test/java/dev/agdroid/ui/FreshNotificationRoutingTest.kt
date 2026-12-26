package dev.agdroid.ui

import android.content.Context
import android.content.Intent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.agdroid.R
import dev.agdroid.core.ActiveTarget
import dev.agdroid.core.AlertRules
import dev.agdroid.core.SessionRow
import dev.agdroid.hosts.Host
import dev.agdroid.hosts.HostStore
import dev.agdroid.service.WatchService
import dev.agdroid.service.Watching
import dev.agdroid.ssh.CatalogHub
import dev.agdroid.ssh.FakeMac
import dev.agdroid.ssh.HostConnection
import dev.agdroid.ssh.HostLogin
import dev.agdroid.ssh.ecKeyPair
import dev.agdroid.ssh.ecOpenSsh
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Сквозные сценарии W16b на настоящем [MainActivity] + [FakeMac]:
 * - повторные нажатия на уведомление одной и той же сессии и отсутствие повтора после recreate();
 * - одинаковый sessionId на двух разных хостах;
 * - устаревший вопрос Q1 -> Q2 (маршрутизация и поздний ответ Q1 при видимом Q2);
 * - blocked-only уведомление, открывающее текущий вопрос;
 * - подавление уведомлений и для Terminal, и для Page;
 * - пробуждение усыплённой сессии перед открытием второй половины (`question.pane`);
 * - отказ окна vs закрытие окна, сохранение черновика и `endedAfterLostReply` vs явный отказ без автоповтора.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class FreshNotificationRoutingTest {
    @get:Rule val rule = createEmptyComposeRule()
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val win = "WIN-1"

    private fun wrap(window: String, inner: String) = """{"frame":$inner,"kind":"catalog.window","window":"$window"}"""
    private fun winHello(window: String, epoch: String) = wrap(window, """{"hello":{"epoch":"$epoch","version":1},"kind":"hello"}""")
    private fun winSnapshot(window: String, sessionsJson: String, epoch: String, rev: Long = 0) =
        wrap(window, """{"kind":"snapshot","snapshot":{"catalogID":"$window","epoch":"$epoch","rev":$rev,"workspaces":[{"id":"WS-1","name":"work","sessions":[$sessionsJson]}]}}""")

    private fun questionJson(id: String, title: String, pane: String = "P1", owner: Int = 1, offer: Int = 1, withInput: Boolean = false): String {
        val form = if (withInput) ""","input":{"mode":"line","value":"","placeholder":"note"}"""
        else ""","choices":{"checked":[],"choices":[{"id":"0","label":"Yes"},{"id":"1","label":"No"}],"multiple":false,"other":"Other"}"""
        return """"question":{"pane":"$pane","ask":{"id":"$id","title":"$title","owner":$owner,"offer":$offer,"buttons":[{"id":"agent","label":"In Claude"},{"id":"send","label":"Send"}],"cancelID":"agent","defaultID":"send"$form}}"""
    }

    private fun sessionJson(
        id: String,
        name: String,
        panes: String = """[{"identity":"P1","daemon":"agterm-11111111111111111111111111111111","endpoint":{"executable":"/zmx","socketDirectory":"/tmp"}}]""",
        extra: String = "",
    ) = """{"id":"$id","lifecycle":"live","name":"$name","primary":"P1"$extra,"panes":$panes}"""

    private fun waitForTag(tag: String, timeoutMs: Long = 10_000) =
        rule.waitUntil(timeoutMs) { rule.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty() }

    private fun waitForText(text: String, timeoutMs: Long = 10_000) =
        rule.waitUntil(timeoutMs) { rule.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty() }

    private fun withCustomMac(
        snapshotProvider: (window: String, call: Int) -> String,
        block: (FakeMac, Host, AtomicInteger) -> Unit,
    ) {
        Welcome.done(ctx)
        HostStore(ctx).all().forEach { HostStore(ctx).remove(it) }
        FakeMac().use { mac ->
            val calls = AtomicInteger()
            mac.windowsReply = """{"kind":"catalog.windows","windows":[{"id":"$win","name":"Main"}]}"""
            mac.onWindowHello = { w, write ->
                val n = calls.incrementAndGet()
                val ep = "E$n"
                write(winHello(w, ep))
                write(winSnapshot(w, snapshotProvider(w, n), ep))
            }
            loggedInTo(mac) {
                val host = Host("Mac Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true)
                HostStore(ctx).save(host)
                val stream = CatalogHub.shared.acquire(host.streamKey) { HostLogin.open(host) }
                try {
                    rule.waitUntil(10_000) { stream.state.value.fresh && stream.state.value.listed }
                    block(mac, host, calls)
                } finally {
                    CatalogHub.shared.release(host.streamKey, stream)
                }
            }
        }
    }

    private fun notifyIntent(host: Host, session: String, window: String = win, pane: String? = "P1", questionId: String? = null): Intent =
        Intent(ctx, MainActivity::class.java)
            .putExtra(WatchService.EXTRA_HOST, WatchService.hostKey(host))
            .putExtra(WatchService.EXTRA_WINDOW, window)
            .putExtra(WatchService.EXTRA_SESSION, session)
            .apply {
                pane?.let { putExtra(WatchService.EXTRA_PANE, it) }
                questionId?.let { putExtra(WatchService.EXTRA_QUESTION, it) }
            }

    private fun waitForQuestionTitle(title: String, timeoutMs: Long = 10_000) =
        rule.waitUntil(timeoutMs) {
            rule.onAllNodes(hasText(title) and hasAnyAncestor(hasTestTag("question"))).fetchSemanticsNodes().isNotEmpty()
        }

    private fun dismissQuestionSheet() {
        rule.onNodeWithTag("question").performTouchInput { swipeDown() }
        rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("question")).fetchSemanticsNodes().isEmpty() }
    }

    // Повторное нажатие на уведомление той же сессии срабатывает каждый раз; после recreate() не повторяется.
    @Test fun repeatedSameSessionTapRoutesEveryTimeAndRecreateDoesNotReplay() {
        val currentSession = AtomicReference(sessionJson("S1", "api", extra = "," + questionJson("Q1", "Approve deploy?")))
        withCustomMac({ _, _ -> currentSession.get() }) { _, host, calls ->
            val tap1 = notifyIntent(host, "S1", questionId = "Q1")
            ActivityScenario.launch<MainActivity>(tap1).use { scenario ->
                waitForQuestionTitle("Approve deploy?")
                val afterFirstTap = calls.get()
                assertTrue("expected fresh whole snapshot lookup on first tap", afterFirstTap >= 2)

                // закрываем карточку и снова жмём уведомление по той же сессии S1
                dismissQuestionSheet()

                scenario.onActivity {
                    InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(it, notifyIntent(host, "S1", questionId = "Q1"))
                }
                waitForQuestionTitle("Approve deploy?")
                val afterSecondTap = calls.get()
                assertTrue("repeated tap on same session must request fresh lookup", afterSecondTap > afterFirstTap)

                // закрываем карточку и пересоздаём Activity (поворот / смена темы): уведомление НЕ должно повториться
                dismissQuestionSheet()
                val beforeRecreate = calls.get()

                scenario.recreate()
                waitForTag("session:S1")
                rule.waitForIdle()
                assertEquals("recreate must not replay consumed notification", beforeRecreate, calls.get())
                rule.onNodeWithTag("question").assertDoesNotExist()
            }
        }
    }

    // Одинаковый sessionId на двух разных хостах: нажатия открывают именно свой хост и свой вопрос.
    @Test fun crossHostIdenticalSessionIdsRouteToTheirOwnHosts() {
        Welcome.done(ctx)
        HostStore(ctx).all().forEach { HostStore(ctx).remove(it) }
        val phone = ecKeyPair()
        val pub = ecOpenSsh(phone)
        FakeMac().use { macA ->
            FakeMac().use { macB ->
                macA.allowed += pub; macB.allowed += pub
                macA.windowsReply = """{"kind":"catalog.windows","windows":[{"id":"$win","name":"Main"}]}"""
                macB.windowsReply = """{"kind":"catalog.windows","windows":[{"id":"$win","name":"Main"}]}"""
                macA.onWindowHello = { w, write ->
                    write(winHello(w, "EA"))
                    write(winSnapshot(w, sessionJson("SAME", "studio-app", extra = "," + questionJson("QA", "Studio question?")), "EA"))
                }
                macB.onWindowHello = { w, write ->
                    write(winHello(w, "EB"))
                    write(winSnapshot(w, sessionJson("SAME", "air-app", extra = "," + questionJson("QB", "Air question?")), "EB"))
                }
                HostLogin.auth = { HostConnection.Auth.Key(phone) }
                try {
                    val hostA = Host("Mac Studio", "127.0.0.1", macA.port, "me", macA.hostKeyLine, "mac", presence = true)
                    val hostB = Host("MacBook Air", "127.0.0.1", macB.port, "me", macB.hostKeyLine, "mac", presence = true)
                    HostStore(ctx).save(hostA)
                    HostStore(ctx).save(hostB)

                    val piA = WatchService.contentIntent(ctx, hostA, AlertRules.Alert("SAME", "studio-app", win, "QA", "Studio question?", "P1"))
                    val piB = WatchService.contentIntent(ctx, hostB, AlertRules.Alert("SAME", "air-app", win, "QB", "Air question?", "P1"))
                    val intentA = org.robolectric.Shadows.shadowOf(piA).savedIntent
                    val intentB = org.robolectric.Shadows.shadowOf(piB).savedIntent

                    ActivityScenario.launch<MainActivity>(intentA).use { scenario ->
                        waitForQuestionTitle("Studio question?")
                        scenario.onActivity { InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(it, intentB) }
                        waitForQuestionTitle("Air question?")
                        rule.onNode(hasText("Studio question?") and hasAnyAncestor(hasTestTag("question"))).assertDoesNotExist()
                    }
                } finally {
                    HostLogin.auth = { dev.agdroid.ssh.DeviceKey.auth(it) }
                }
            }
        }
    }

    // Устаревший вопрос Q1 -> Q2: уведомление по Q1 оставляет на списке (не открывает Q2),
    // а blocked-only уведомление (questionId == null) доходит до текущего вопроса Q2.
    @Test fun staleQuestionNotificationStaysOnListWhileBlockedAlertReachesCurrentQuestion() {
        val currentSession = AtomicReference(sessionJson("S1", "api", extra = "," + questionJson("Q2", "New question Q2?")))
        withCustomMac({ _, _ -> currentSession.get() }) { _, host, calls ->
            val staleTap = notifyIntent(host, "S1", questionId = "Q1")
            ActivityScenario.launch<MainActivity>(staleTap).use { scenario ->
                rule.waitUntil(10_000) { calls.get() >= 2 }
                waitForTag("session:S1")
                rule.waitForIdle()
                // не открыли чужой Q2 и не показали ложную ошибку «нет в списке»
                rule.onNodeWithTag("question").assertDoesNotExist()
                rule.onNodeWithTag("outcome-ok").assertDoesNotExist()

                // blocked-only уведомление (questionId == null) открывает текущий вопрос Q2
                val blockedTap = notifyIntent(host, "S1", questionId = null)
                scenario.onActivity { InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(it, blockedTap) }
                waitForQuestionTitle("New question Q2?")
            }
        }
    }

    // Поздний ответ по Q1, пришедший уже когда открыта карточка Q2, не закрывает и не портит Q2.
    @Test fun lateQ1ResponseDoesNotDismissOrMutateVisibleQ2() {
        val q1Session = sessionJson("S1", "api", extra = "," + questionJson("Q1", "First question?", offer = 1))
        val q2Session = sessionJson("S2", "web", extra = "," + questionJson("Q2", "Second question?", offer = 2))
        withCustomMac({ _, _ -> "$q1Session,$q2Session" }) { mac, _, _ ->
            val q1Started = CountDownLatch(1)
            val releaseQ1 = CountDownLatch(1)
            val q1AppliedOnUi = java.util.concurrent.atomic.AtomicBoolean(false)
            MainActivity.onQuestionReplyApplied = { askId -> if (askId == "Q1") q1AppliedOnUi.set(true) }
            mac.answerHandler = { _, body ->
                if (body.contains("\"Q1\"")) {
                    q1Started.countDown()
                    releaseQ1.await(5, TimeUnit.SECONDS)
                    0 to """{"ok":true}"""
                } else {
                    0 to """{"ok":true}"""
                }
            }
            try {
                ActivityScenario.launch(MainActivity::class.java).use {
                    waitForTag("session:S1")
                    rule.onAllNodesWithTag("session:S1")[0].performClick()
                    waitForQuestionTitle("First question?")
                    rule.onNodeWithTag("choice:0").performClick()
                    rule.onNodeWithTag("ask-button:send").performClick()
                    assertTrue(q1Started.await(5, TimeUnit.SECONDS))

                    // закрываем Q1 и открываем Q2, пока ответ Q1 ещё в полёте
                    dismissQuestionSheet()
                    rule.onAllNodesWithTag("session:S2")[0].performClick()
                    waitForQuestionTitle("Second question?")

                    // ждём строго ПОСЛЕ того, как главный поток обработал (и отбросил) ответ Q1
                    releaseQ1.countDown()
                    rule.waitUntil(5_000) { org.robolectric.shadows.ShadowLooper.idleMainLooper(); q1AppliedOnUi.get() }
                    rule.waitForIdle()
                    // Q2 остаётся открытой, без notice/ended, и принимает собственный ответ Q2
                    rule.onNode(hasText("Second question?") and hasAnyAncestor(hasTestTag("question"))).assertIsDisplayed()
                    rule.onNodeWithTag("question-ended").assertDoesNotExist()
                    rule.onNodeWithTag("choice:0").performClick()
                    rule.onNodeWithTag("ask-button:send").performClick()
                    rule.waitUntil(5_000) { mac.answers.any { it.contains("\"Q2\"") } }
                    rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("question")).fetchSemanticsNodes().isEmpty() }
                }
            } finally {
                MainActivity.onQuestionReplyApplied = null
            }
        }
    }

    // Усыплённая разделённая сессия: во время unsnooze вопрос переезжает на вторую половину (P2),
    // и свежий снимок после unsnooze открывает именно P2 (не старый P1).
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun unsnoozeBeforeOpeningQuestionAndTargetingSecondSplitPane() {
        val until = System.currentTimeMillis() / 1000 + 3600
        val splitPanes = """[{"identity":"P1","daemon":"agterm-11111111111111111111111111111111","endpoint":{"executable":"/zmx","socketDirectory":"/tmp"}},{"identity":"P2","daemon":"agterm-22222222222222222222222222222222","endpoint":{"executable":"/zmx","socketDirectory":"/tmp"}}]"""
        val currentSplit = AtomicReference(sessionJson(
            "S-SPLIT", "split-work", panes = splitPanes,
            extra = ""","axis":"vertical","snooze":{"until":$until,"mode":"never","showing":false},""" + questionJson("Q-P1", "Old pane question?", pane = "P1"),
        ))
        withCustomMac({ _, _ -> currentSplit.get() }) { mac, _, _ ->
            mac.sessionReply = {
                // во время unsnooze вопрос переходит на вторую половину P2
                currentSplit.set(sessionJson(
                    "S-SPLIT", "split-work", panes = splitPanes,
                    extra = ""","axis":"vertical",""" + questionJson("Q-P2", "Check right pane?", pane = "P2"),
                ))
                """{"ok":true}"""
            }
            ActivityScenario.launch(MainActivity::class.java).use {
                waitForTag("sessions-snoozed")
                rule.onNodeWithTag("sessions-snoozed").performClick()
                waitForTag("session:S-SPLIT")
                rule.onNodeWithTag("session:S-SPLIT").performClick()

                // сначала unsnooze, потом свежий снимок показывает новый вопрос с P2
                waitForQuestionTitle("Check right pane?")
                assertEquals(listOf("session unsnooze --target S-SPLIT --window $win --json"), mac.sessionCommands.toList())

                // "Открыть сессию" из карточки вопроса ведёт прямо на вторую половину P2 (daemon agterm-2222...)
                rule.onNodeWithTag("question-open-session").performClick()
                waitForTag("terminal")
                rule.waitUntil(10_000) { mac.attaches.isNotEmpty() }
                assertTrue("expected attach to second split P2, got ${mac.attaches}", mac.attaches.last().contains("agterm-22222222222222222222222222222222"))
            }
        }
    }

    // Подавление уведомлений на переднем плане работает для ОБОИХ экранов — Terminal и Page — и очищается при уходе.
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun foregroundSuppressionCoversBothTerminalAndPage() {
        val termSession = sessionJson("S-TERM", "term")
        val pageSession = sessionJson("S-PAGE", "docs", extra = ""","page":{"kind":"markdown","title":"Docs"}""")
        withCustomMac({ _, _ -> "$termSession,$pageSession" }) { mac, host, _ ->
            val hk = WatchService.hostKey(host)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                waitForTag("session:S-TERM")
                assertNull(Watching.active)

                // Terminal
                rule.onNodeWithTag("session:S-TERM").performClick()
                waitForTag("terminal")
                assertEquals(ActiveTarget(hk, win, "S-TERM"), Watching.active)

                // назад на список -> очищено
                scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                waitForTag("session:S-PAGE")
                assertNull(Watching.active)

                // Page
                mac.pageAttachReply = """{"ok":false,"error":"page closed"}"""
                rule.onNodeWithTag("session:S-PAGE").performClick()
                rule.waitUntil(10_000) { Watching.active == ActiveTarget(hk, win, "S-PAGE") }
                assertEquals(ActiveTarget(hk, win, "S-PAGE"), Watching.active)

                scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                waitForTag("session:S-TERM")
                assertNull(Watching.active)
            }
        }
    }

    // Черновик сохраняется при отказе окна / переподключении; отказ окна отличается от закрытого окна.
    @Test fun questionCardPreservesDraftAndDistinguishesRefusedFromClosedWindow() {
        val qSession = sessionJson("S1", "api", extra = "," + questionJson("Q1", "Release note?", withInput = true))
        val mode = AtomicReference("live")
        withCustomMac({ _, _ -> qSession }) { mac, _, _ ->
            mac.onWindowHello = { w, write ->
                when (mode.get()) {
                    "refused" -> write(wrap(w, """{"kind":"refused","reason":"window is locked"}"""))
                    else -> { write(winHello(w, "E-${System.nanoTime()}")); write(winSnapshot(w, qSession, "E-${System.nanoTime()}")) }
                }
            }
            ActivityScenario.launch(MainActivity::class.java).use {
                waitForTag("session:S1")
                rule.onAllNodesWithTag("session:S1")[0].performClick()
                waitForTag("input-field")
                rule.onNodeWithTag("input-field").performTextInput("keep-this-draft")
                rule.onNodeWithText("keep-this-draft").assertExists()

                // мак отказывает в выдаче окна: показываем причину, кнопка "Открыть сессию" выключена, черновик на месте
                mac.catalogOut!!(wrap(win, """{"kind":"refused","reason":"window is locked"}"""))
                waitForTag("question-waiting")
                rule.onNodeWithTag("question-waiting").assertTextEquals("window is locked")
                rule.onNodeWithTag("question-open-session").assertIsNotEnabled()
                rule.onNodeWithText("keep-this-draft").assertExists()
                rule.onNodeWithTag("question-ended").assertDoesNotExist()

                // окно закрылось на маке (исчезло из catalog.windows): показываем WindowClosed, не "window is locked"
                mac.catalogOut!!("""{"kind":"catalog.windows","windows":[]}""")
                waitForTag("question-ended")
                rule.onNodeWithText(ctx.getString(R.string.question_window_closed)).assertIsDisplayed()
                rule.onNodeWithTag("question-open-session").assertIsNotEnabled()
            }
        }
    }

    // Потерянный ответ транспорта -> ручной повтор -> Ended даёт endedAfterLostReply;
    // явный отказ -> ручной повтор -> Ended даёт обычный endedElsewhere; автоповтора нет, черновик цел.
    @Test fun endedAfterLostReplyVsExplicitFailureWithPreservedDraftAndNoAutoReplay() {
        val q1 = sessionJson("S1", "api", extra = "," + questionJson("Q1", "Tag name?", withInput = true))
        val q2 = sessionJson("S2", "web", extra = "," + questionJson("Q2", "Branch name?", withInput = true))
        withCustomMac({ _, _ -> "$q1,$q2" }) { mac, _, _ ->
            val attempt = AtomicInteger()
            mac.answerHandler = { _, body ->
                when {
                    body.contains("\"Q1\"") -> if (attempt.incrementAndGet() == 1) (null to "") else (1 to """{"ok":false,"error":"question ended"}""")
                    body.contains("\"Q2\"") -> if (attempt.incrementAndGet() == 3) (1 to """{"ok":false,"error":"temporary refusal"}""") else (1 to """{"ok":false,"error":"question ended"}""")
                    else -> 0 to """{"ok":true}"""
                }
            }
            ActivityScenario.launch(MainActivity::class.java).use {
                // 1) Потерянный ответ транспорта (Q1)
                waitForTag("session:S1")
                rule.onAllNodesWithTag("session:S1")[0].performClick()
                waitForTag("input-field")
                rule.onNodeWithTag("input-field").performTextInput("v1.2.3")
                rule.onNodeWithTag("ask-button:send").performClick()
                waitForText(ctx.getString(R.string.answer_unanswered))
                // ровно 1 отправка — никакого автоповтора; черновик сохранён
                assertEquals(1, mac.answers.size)
                rule.onNodeWithText("v1.2.3").assertExists()

                // ручной повтор -> question ended -> endedAfterLostReply
                rule.onNodeWithTag("ask-button:send").performClick()
                waitForText(ctx.getString(R.string.answer_ended_after_lost))
                assertEquals(2, mac.answers.size)
                rule.onNodeWithTag("question-open-session").assertIsEnabled()

                // закрываем Q1, открываем Q2: явный отказ (status=1) -> ручной повтор -> question ended -> обычный answer_ended
                dismissQuestionSheet()
                rule.onAllNodesWithTag("session:S2")[0].performClick()
                waitForTag("input-field")
                rule.onNodeWithTag("input-field").performTextInput("release-2")
                rule.onNodeWithTag("ask-button:send").performClick()
                waitForText("temporary refusal")
                assertEquals(3, mac.answers.size)
                rule.onNodeWithText("release-2").assertExists()

                rule.onNodeWithTag("ask-button:send").performClick()
                waitForText(ctx.getString(R.string.answer_ended))
                assertFalse(rule.onAllNodes(hasText(ctx.getString(R.string.answer_ended_after_lost))).fetchSemanticsNodes().isNotEmpty())
                assertEquals(4, mac.answers.size)
            }
        }
    }

    // Ошибка подключения до отправки ответа (HostLogin.open) НЕ помечает ответ как unconfirmed -> при Ended на повторе обычный answer_ended.
    @Test fun failedLoginBeforeSendDoesNotYieldEndedAfterLostReply() {
        val q1 = sessionJson("S1", "api", extra = "," + questionJson("Q1", "Deploy tag?", withInput = true))
        withCustomMac({ _, _ -> q1 }) { mac, _, _ ->
            mac.answerHandler = { _, _ -> 1 to """{"ok":false,"error":"question ended"}""" }
            ActivityScenario.launch(MainActivity::class.java).use {
                waitForTag("session:S1")
                rule.onAllNodesWithTag("session:S1")[0].performClick()
                waitForTag("input-field")
                rule.onNodeWithTag("input-field").performTextInput("v3.0")

                // ломаем подключение до отправки ответа
                val savedOpener = HostLogin.opener
                HostLogin.opener = { throw java.io.IOException("offline before send") }
                try {
                    rule.onNodeWithTag("ask-button:send").performClick()
                    waitForText("offline before send")
                } finally {
                    HostLogin.opener = savedOpener
                }
                assertEquals(0, mac.answers.size)
                rule.onNodeWithText("v3.0").assertExists()

                // ручной повтор с работающим соединением получает Ended -> обычный answer_ended, НЕ answer_ended_after_lost
                rule.onNodeWithTag("ask-button:send").performClick()
                waitForText(ctx.getString(R.string.answer_ended))
                assertFalse(rule.onAllNodes(hasText(ctx.getString(R.string.answer_ended_after_lost))).fetchSemanticsNodes().isNotEmpty())
                assertEquals(1, mac.answers.size)
            }
        }
    }

    // Отмена во время post-wake lookup («Отмена» / Back) немедленно прерывает reach и не открывает сессию после прихода снимка.
    @Test fun cancellingDuringPostWakeLookupStopsNavigation() {
        val until = System.currentTimeMillis() / 1000 + 3600
        val snoozed = sessionJson("S-WAKE", "sleeper", extra = ""","snooze":{"until":$until,"mode":"never","showing":false}""")
        val postWakeHello = CountDownLatch(1)
        val releaseSnapshot = CountDownLatch(1)
        val calls = AtomicInteger()
        Welcome.done(ctx)
        HostStore(ctx).all().forEach { HostStore(ctx).remove(it) }
        FakeMac().use { mac ->
            mac.windowsReply = """{"kind":"catalog.windows","windows":[{"id":"$win","name":"Main"}]}"""
            mac.onWindowHello = { w, write ->
                val n = calls.incrementAndGet()
                if (n == 1) {
                    write(winHello(w, "E1"))
                    write(winSnapshot(w, snoozed, "E1"))
                } else {
                    postWakeHello.countDown()
                    releaseSnapshot.await(5, TimeUnit.SECONDS)
                    write(winHello(w, "E$n"))
                    write(winSnapshot(w, sessionJson("S-WAKE", "sleeper"), "E$n"))
                }
            }
            loggedInTo(mac) {
                val host = Host("Mac Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true)
                HostStore(ctx).save(host)
                ActivityScenario.launch(MainActivity::class.java).use {
                    waitForTag("sessions-snoozed")
                    rule.onNodeWithTag("sessions-snoozed").performClick()
                    waitForTag("session:S-WAKE")
                    rule.onNodeWithTag("session:S-WAKE").performClick()

                    rule.waitUntil(5_000) { org.robolectric.shadows.ShadowLooper.idleMainLooper(); postWakeHello.count == 0L }
                    waitForTag("working-cancel")
                    rule.onNodeWithTag("working-cancel").performClick()
                    rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("working")).fetchSemanticsNodes().isEmpty() }

                    // снимок всё-таки доходит, но отменённый reach терминал уже не открывает
                    releaseSnapshot.countDown()
                    rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("sessions-snoozed")).fetchSemanticsNodes().isEmpty() }
                    rule.waitForIdle()
                    rule.onNodeWithTag("terminal").assertDoesNotExist()
                }
            }
        }
    }

    // Пересоздание Activity без внешнего держателя CatalogHub переподключает поток 1 раз, но не повторяет уведомление.
    @Test fun recreateWithoutHeldHubDoesNotReplayConsumedTap() {
        Welcome.done(ctx)
        HostStore(ctx).all().forEach { HostStore(ctx).remove(it) }
        val qSession = sessionJson("S1", "api", extra = "," + questionJson("Q1", "Approve once?"))
        val hellos = AtomicInteger()
        FakeMac().use { mac ->
            mac.windowsReply = """{"kind":"catalog.windows","windows":[{"id":"$win","name":"Main"}]}"""
            mac.onWindowHello = { w, write ->
                val n = hellos.incrementAndGet()
                write(winHello(w, "E$n"))
                write(winSnapshot(w, qSession, "E$n"))
            }
            loggedInTo(mac) {
                val host = Host("Mac Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true)
                HostStore(ctx).save(host)
                ActivityScenario.launch<MainActivity>(notifyIntent(host, "S1", questionId = "Q1")).use { scenario ->
                    waitForQuestionTitle("Approve once?")
                    dismissQuestionSheet()
                    val routesBefore = MainActivity.notificationRoutesStarted.get()
                    val refreshesBefore = hellos.get() - mac.subscribes.get()
                    assertTrue("expected initial refresh lookup", refreshesBefore >= 1)

                    scenario.recreate()
                    waitForTag("session:S1")
                    rule.waitForIdle()
                    assertEquals("recreate must not start another notification route", routesBefore, MainActivity.notificationRoutesStarted.get())
                    assertEquals("recreate must not issue another refresh lookup", refreshesBefore, hellos.get() - mac.subscribes.get())
                    rule.onNodeWithTag("question").assertDoesNotExist()
                }
            }
        }
    }
}
