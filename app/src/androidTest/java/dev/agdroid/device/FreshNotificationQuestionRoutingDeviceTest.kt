package dev.agdroid.device

import android.content.Context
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
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.agdroid.R
import dev.agdroid.core.AlertRules
import dev.agdroid.hosts.Host
import dev.agdroid.hosts.HostStore
import dev.agdroid.service.WatchService
import dev.agdroid.ssh.HostConnection
import dev.agdroid.ssh.HostLogin
import dev.agdroid.ui.MainActivity
import dev.agdroid.ui.Welcome
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Инструментальные device-тесты W16b без живого мака и без фиксированных пауз:
 * настоящие Android `PendingIntent`, `MainActivity`, `CatalogHub`/`CatalogStream`, `QuestionCard` и `PaneScreen`
 * поверх детерминированного in-process [HostConnection.Transport].
 */
@RunWith(AndroidJUnit4::class)
class FreshNotificationQuestionRoutingDeviceTest {
    @get:Rule val rule = createEmptyComposeRule()

    private val ctx: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val win = "WIN-1"
    private lateinit var savedHosts: List<Host>
    private val servers = mutableMapOf<String, FakeDeviceHost>()

    @Before fun setUp() {
        val store = HostStore(ctx)
        savedHosts = store.all()
        savedHosts.forEach { store.remove(it) }
        Welcome.done(ctx)
        servers.clear()
        HostLogin.opener = { host ->
            val key = WatchService.hostKey(host)
            val server = servers[key] ?: error("no fake device host for $key")
            HostConnection(host.hostKey, server.newTransport())
        }
    }

    @After fun tearDown() {
        MainActivity.onQuestionReplyApplied = null
        HostLogin.opener = null
        servers.values.forEach { it.closeAll() }
        servers.clear()
        val store = HostStore(ctx)
        store.all().forEach { store.remove(it) }
        savedHosts.forEach { store.save(it) }
    }

    private fun host(name: String, address: String, keySuffix: String) =
        Host(name, address, 22, "me", "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIDeviceTest$keySuffix", "mac", presence = true)

    private fun waitForTag(tag: String, timeoutMs: Long = 10_000) =
        rule.waitUntil(timeoutMs) { rule.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty() }

    private fun waitForText(text: String, timeoutMs: Long = 10_000) =
        rule.waitUntil(timeoutMs) { rule.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty() }

    private fun waitForQuestionTitle(title: String, timeoutMs: Long = 10_000) =
        rule.waitUntil(timeoutMs) {
            rule.onAllNodes(hasText(title) and hasAnyAncestor(hasTestTag("question"))).fetchSemanticsNodes().isNotEmpty()
        }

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

    @Test fun realPendingIntentsSeparateCrossHostIdenticalSessionIds() {
        val studio = host("Mac Studio", "studio.example.ts.net", "Studio")
        val air = host("MacBook Air", "air.example.ts.net", "Air")
        val sStudio = FakeDeviceHost(win) { sessionJson("S-SHARED", "studio-app", extra = "," + questionJson("Q-STUDIO", "Approve Studio?")) }
        val sAir = FakeDeviceHost(win) { sessionJson("S-SHARED", "air-app", extra = "," + questionJson("Q-AIR", "Approve Air?")) }
        servers[WatchService.hostKey(studio)] = sStudio
        servers[WatchService.hostKey(air)] = sAir
        HostStore(ctx).apply { save(studio); save(air) }

        val piStudio = WatchService.contentIntent(ctx, studio, AlertRules.Alert("S-SHARED", "studio-app", win, "Q-STUDIO", "Approve Studio?", "P1"))
        val piAir = WatchService.contentIntent(ctx, air, AlertRules.Alert("S-SHARED", "air-app", win, "Q-AIR", "Approve Air?", "P1"))
        assertNotEquals(piStudio, piAir)

        // Запускаем MainActivity и шлём настоящие Android PendingIntent по очереди для обоих хостов
        ActivityScenario.launch(MainActivity::class.java).use {
            waitForTag("host:${studio.name}")
            piStudio.send()
            waitForQuestionTitle("Approve Studio?")

            piAir.send()
            waitForQuestionTitle("Approve Air?")
            rule.onNode(hasText("Approve Studio?") and hasAnyAncestor(hasTestTag("question"))).assertDoesNotExist()
        }
    }

    @Test fun repeatedWarmAndColdTapsOnSameSessionRouteEveryTimeWithoutRecreationReplay() {
        val studio = host("Mac Studio", "studio.example.ts.net", "Repeat")
        val current = AtomicReference(sessionJson("S-SAME", "api", extra = "," + questionJson("Q1", "Tap me again?")))
        val server = FakeDeviceHost(win) { current.get() }
        servers[WatchService.hostKey(studio)] = server
        HostStore(ctx).save(studio)

        val pi = WatchService.contentIntent(ctx, studio, AlertRules.Alert("S-SAME", "api", win, "Q1", "Tap me again?", "P1"))
        // Cold tap через PendingIntent -> MainActivity
        val coldIntent = android.content.Intent(ctx, MainActivity::class.java)
            .putExtra(WatchService.EXTRA_HOST, WatchService.hostKey(studio))
            .putExtra(WatchService.EXTRA_WINDOW, win)
            .putExtra(WatchService.EXTRA_SESSION, "S-SAME")
            .putExtra(WatchService.EXTRA_PANE, "P1")
            .putExtra(WatchService.EXTRA_QUESTION, "Q1")

        ActivityScenario.launch<MainActivity>(coldIntent).use { scenario ->
            waitForQuestionTitle("Tap me again?")
            val afterCold = server.windowHellos.get()
            assertTrue("expected fresh whole snapshot on cold tap", afterCold >= 2)

            // Закрываем карточку и делаем повторный warm tap по ТОЙ ЖЕ сессии через настоящий PendingIntent
            InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("question")).fetchSemanticsNodes().isEmpty() }

            pi.send()
            waitForQuestionTitle("Tap me again?")
            val afterWarm = server.windowHellos.get()
            assertTrue("repeated warm tap must request fresh whole snapshot", afterWarm > afterCold)

            // Закрываем и пересоздаём Activity: без внешнего держателя CatalogHub поток переподпишется 1 раз,
            // но ни нового маршрута уведомления, ни дополнительного refresh, ни повторной карточки быть не должно.
            InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("question")).fetchSemanticsNodes().isEmpty() }
            val routesBeforeRecreate = MainActivity.notificationRoutesStarted.get()
            val refreshesBeforeRecreate = server.windowHellos.get() - server.subscribes.get()

            scenario.recreate()
            waitForTag("session:S-SAME")
            rule.waitForIdle()
            assertEquals("recreate must not start another notification route", routesBeforeRecreate, MainActivity.notificationRoutesStarted.get())
            assertEquals("recreate must not replay consumed tap", refreshesBeforeRecreate, server.windowHellos.get() - server.subscribes.get())
            rule.onNodeWithTag("question").assertDoesNotExist()
        }
    }

    @Test fun staleQuestionNotificationStaysOnListAndLateReplyDoesNotCorruptNextQuestion() {
        val studio = host("Mac Studio", "studio.example.ts.net", "Stale")
        val q1 = sessionJson("S1", "api", extra = "," + questionJson("Q1", "Old question Q1?", offer = 1))
        val q2 = sessionJson("S2", "web", extra = "," + questionJson("Q2", "Fresh question Q2?", offer = 2))
        val server = FakeDeviceHost(win) { "$q1,$q2" }
        val q1Started = CountDownLatch(1)
        val releaseQ1 = CountDownLatch(1)
        val q1AppliedOnUi = java.util.concurrent.atomic.AtomicBoolean(false)
        MainActivity.onQuestionReplyApplied = { askId -> if (askId == "Q1") q1AppliedOnUi.set(true) }
        server.answerHandler = { _, body ->
            if (body.contains("\"Q1\"")) {
                q1Started.countDown()
                releaseQ1.await(5, TimeUnit.SECONDS)
            }
            0 to """{"ok":true}"""
        }
        servers[WatchService.hostKey(studio)] = server
        HostStore(ctx).save(studio)

        // Уведомление про Q-OLD для S2, где сейчас висит Q2 -> остаёмся на списке
        val stalePi = WatchService.contentIntent(ctx, studio, AlertRules.Alert("S2", "web", win, "Q-OLD", "Stale", "P1"))
        ActivityScenario.launch(MainActivity::class.java).use {
            waitForTag("session:S1")
            val before = server.windowHellos.get()
            stalePi.send()
            rule.waitUntil(10_000) { server.windowHellos.get() > before }
            rule.waitForIdle()
            rule.onNodeWithTag("question").assertDoesNotExist()

            // Открываем Q1, отправляем ответ, закрываем и открываем Q2, пока ответ Q1 ещё в полёте
            rule.onAllNodesWithTag("session:S1")[0].performClick()
            waitForQuestionTitle("Old question Q1?")
            rule.onNodeWithTag("choice:0").performClick()
            rule.onNodeWithTag("ask-button:send").performClick()
            assertTrue(q1Started.await(5, TimeUnit.SECONDS))

            InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("question")).fetchSemanticsNodes().isEmpty() }
            rule.onAllNodesWithTag("session:S2")[0].performClick()
            waitForQuestionTitle("Fresh question Q2?")

            // ждём строго ПОСЛЕ того, как главный поток обработал и отбросил поздний ответ Q1
            releaseQ1.countDown()
            rule.waitUntil(5_000) { q1AppliedOnUi.get() }
            rule.waitForIdle()
            rule.onNode(hasText("Fresh question Q2?") and hasAnyAncestor(hasTestTag("question"))).assertIsDisplayed()
            rule.onNodeWithTag("question-ended").assertDoesNotExist()
            rule.onNodeWithTag("choice:0").performClick()
            rule.onNodeWithTag("ask-button:send").performClick()
            rule.waitUntil(5_000) { server.answers.any { it.contains("\"Q2\"") } }
            rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("question")).fetchSemanticsNodes().isEmpty() }
        }
    }

    @Test fun unsnoozeWakesHeldSessionAndTargetsSecondSplitPane() {
        val studio = host("Mac Studio", "studio.example.ts.net", "Split")
        val until = System.currentTimeMillis() / 1000 + 3600
        val splitPanes = """[{"identity":"P1","daemon":"agterm-11111111111111111111111111111111","endpoint":{"executable":"/zmx","socketDirectory":"/tmp"}},{"identity":"P2","daemon":"agterm-22222222222222222222222222222222","endpoint":{"executable":"/zmx","socketDirectory":"/tmp"}}]"""
        val snoozedSplit = sessionJson(
            "S-SPLIT", "split-work", panes = splitPanes,
            extra = ""","axis":"vertical","snooze":{"until":$until,"mode":"never","showing":false},""" + questionJson("Q-SPLIT", "Right pane asks?", pane = "P2"),
        )
        val server = FakeDeviceHost(win) { snoozedSplit }
        servers[WatchService.hostKey(studio)] = server
        HostStore(ctx).save(studio)

        ActivityScenario.launch(MainActivity::class.java).use {
            waitForTag("sessions-snoozed")
            rule.onNodeWithTag("sessions-snoozed").performClick()
            waitForTag("session:S-SPLIT")
            rule.onNodeWithTag("session:S-SPLIT").performClick()

            waitForQuestionTitle("Right pane asks?")
            assertTrue(server.sessionCommands.any { it.contains("unsnooze") && it.contains("S-SPLIT") })

            rule.onNodeWithTag("question-open-session").performClick()
            waitForTag("terminal")
            rule.waitUntil(10_000) { server.attaches.isNotEmpty() }
            assertTrue("expected attach to second split P2, got ${server.attaches}", server.attaches.last().contains("agterm-22222222222222222222222222222222"))
        }
    }

    @Test fun questionCardPreservesDraftAndRequiresManualRetryForEndedAfterLostReply() {
        val studio = host("Mac Studio", "studio.example.ts.net", "Draft")
        val q1 = sessionJson("S1", "api", extra = "," + questionJson("Q1", "Release version?", withInput = true))
        val q2 = sessionJson("S2", "web", extra = "," + questionJson("Q2", "Deploy target?", withInput = true))
        val server = FakeDeviceHost(win) { "$q1,$q2" }
        val attempt = AtomicInteger()
        server.answerHandler = { _, body ->
            when {
                body.contains("\"Q1\"") -> if (attempt.incrementAndGet() == 1) (null to "") else (1 to """{"ok":false,"error":"question ended"}""")
                else -> if (attempt.incrementAndGet() == 3) (1 to """{"ok":false,"error":"refused now"}""") else (1 to """{"ok":false,"error":"question ended"}""")
            }
        }
        servers[WatchService.hostKey(studio)] = server
        HostStore(ctx).save(studio)

        ActivityScenario.launch(MainActivity::class.java).use {
            waitForTag("session:S1")
            rule.onAllNodesWithTag("session:S1")[0].performClick()
            waitForTag("input-field")
            rule.onNodeWithTag("input-field").performTextInput("v2.0.0")

            // отказ окна сохраняет черновик и отключает кнопки
            server.pushCatalog("""{"frame":{"kind":"refused","reason":"window busy"},"kind":"catalog.window","window":"$win"}""")
            waitForTag("question-waiting")
            rule.onNodeWithTag("question-waiting").assertTextEquals("window busy")
            rule.onNodeWithTag("question-open-session").assertIsNotEnabled()
            rule.onNodeWithText("v2.0.0").assertExists()

            // обрыв потока -> переподключение -> свежий снимок: черновик сохраняется на всём пути
            server.dropCatalog()
            rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("question-waiting")).fetchSemanticsNodes().isEmpty() }
            rule.onNodeWithText("v2.0.0").assertExists()

            // потерянный ответ транспорта -> notice, черновик цел, автоповтора нет (ровно 1 отправка)
            rule.onNodeWithTag("ask-button:send").performClick()
            waitForText(ctx.getString(R.string.answer_unanswered))
            assertEquals(1, server.answers.size)
            rule.onNodeWithText("v2.0.0").assertExists()

            // явный ручной повтор -> Ended -> endedAfterLostReply
            rule.onNodeWithTag("ask-button:send").performClick()
            waitForText(ctx.getString(R.string.answer_ended_after_lost))
            assertEquals(2, server.answers.size)

            // Q2: явный отказ -> ручной повтор -> Ended -> обычный answer_ended (НЕ endedAfterLostReply)
            InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("question")).fetchSemanticsNodes().isEmpty() }
            rule.onAllNodesWithTag("session:S2")[0].performClick()
            waitForTag("input-field")
            rule.onNodeWithTag("input-field").performTextInput("staging")
            rule.onNodeWithTag("ask-button:send").performClick()
            waitForText("refused now")
            assertEquals(3, server.answers.size)
            rule.onNodeWithText("staging").assertExists()

            rule.onNodeWithTag("ask-button:send").performClick()
            waitForText(ctx.getString(R.string.answer_ended))
            assertFalse(rule.onAllNodes(hasText(ctx.getString(R.string.answer_ended_after_lost))).fetchSemanticsNodes().isNotEmpty())
            assertEquals(4, server.answers.size)
        }
    }

    /** Детерминированный локальный сервер поверх [HostConnection.Transport] (без sshd и без sleep). */
    private class FakeDeviceHost(
        private val win: String,
        private val sessionsProvider: () -> String,
    ) {
        val subscribes = AtomicInteger()
        val windowHellos = AtomicInteger()
        val answers = CopyOnWriteArrayList<String>()
        val sessionCommands = CopyOnWriteArrayList<String>()
        val attaches = CopyOnWriteArrayList<String>()
        @Volatile var answerHandler: (pane: String, body: String) -> Pair<Int?, String> = { _, _ -> 0 to """{"ok":true}""" }
        @Volatile var onAnswerClosed: ((body: String) -> Unit)? = null
        @Volatile private var catalogWriter: ((String) -> Unit)? = null
        @Volatile private var catalogCloser: (() -> Unit)? = null
        private val channels = CopyOnWriteArrayList<AutoCloseable>()

        fun pushCatalog(line: String) {
            catalogWriter?.invoke(line)
        }

        fun dropCatalog() {
            catalogCloser?.invoke()
        }

        fun closeAll() {
            channels.forEach { runCatching { it.close() } }
            channels.clear()
        }

        fun newTransport(): HostConnection.Transport = object : HostConnection.Transport {
            @Volatile private var lastAnswerBody: String? = null

            override fun run(command: String, stdin: String?, timeoutMs: Long): HostConnection.Result = when {
                command.contains("version --json") -> HostConnection.Result(
                    0,
                    """{"ok":true,"result":{"app":{"version":"0.48.0"},"macCatalog":{"server":"0.48.0","protocol":1,"catalog":1,"live":true,"statusSince":true,"windows":true}}}""",
                    "",
                )
                command.contains("question presence") -> HostConnection.Result(0, """{"ok":true}""", "")
                command.contains("zmx tree --json") -> HostConnection.Result(0, """{"ok":true,"result":{"remote":{"sessions":[]}}}""", "")
                command.contains("question answer") -> {
                    val body = stdin?.trim().orEmpty()
                    lastAnswerBody = body
                    answers += body
                    val pane = Regex("""--pane-id '\\''([^']+)'""").find(command)?.groupValues?.get(1) ?: ""
                    val (status, out) = answerHandler(pane, body)
                    HostConnection.Result(status, out, "")
                }
                command.contains("session") && command.contains("unsnooze") -> {
                    sessionCommands += command
                    HostConnection.Result(0, """{"ok":true}""", "")
                }
                else -> HostConnection.Result(0, """{"ok":true}""", "")
            }

            override fun openChannel(command: String, pty: HostConnection.Pty?): HostConnection.Channel = when {
                command.contains("catalog subscribe") -> openCatalogChannel()
                command.contains("zmx present") -> openPresentChannel()
                command.contains("attach") -> openAttachChannel(command)
                else -> openEmptyChannel()
            }

            override fun close() {
                lastAnswerBody?.let { body -> lastAnswerBody = null; onAnswerClosed?.invoke(body) }
            }
        }

        private fun openCatalogChannel(): HostConnection.Channel {
            subscribes.incrementAndGet()
            val c2sIn = PipedInputStream(64 * 1024)
            val c2sOut = PipedOutputStream(c2sIn)
            val s2cIn = PipedInputStream(64 * 1024)
            val s2cOut = PipedOutputStream(s2cIn)
            val writeLock = Any()
            val sendLine: (String) -> Unit = { line ->
                synchronized(writeLock) {
                    runCatching { s2cOut.write((line + "\n").toByteArray()); s2cOut.flush() }
                }
            }
            catalogWriter = sendLine
            val ch = PipeChannel(c2sOut, s2cIn) {
                runCatching { c2sIn.close() }
                runCatching { s2cOut.close() }
            }
            catalogCloser = { ch.close() }
            channels += ch
            thread(name = "fake-device-catalog", isDaemon = true) {
                try {
                    c2sIn.bufferedReader().useLines { lines ->
                        for (line in lines) {
                            when {
                                line.startsWith("""{"hello"""") -> {
                                    sendLine("""{"hello":{"epoch":"ROOT","version":1,"versions":{"catalog":1,"live":true,"protocol":1,"server":"0.48.0","statusSince":true,"windows":true}},"kind":"hello"}""")
                                    sendLine("""{"kind":"catalog.windows","windows":[{"id":"$win","name":"Main"}]}""")
                                }
                                line.contains("\"catalog.window\"") && line.contains("\"hello\"") -> {
                                    val n = windowHellos.incrementAndGet()
                                    val ep = "E$n"
                                    sendLine("""{"frame":{"hello":{"epoch":"$ep","version":1},"kind":"hello"},"kind":"catalog.window","window":"$win"}""")
                                    sendLine("""{"frame":{"kind":"snapshot","snapshot":{"catalogID":"$win","epoch":"$ep","rev":0,"workspaces":[{"id":"WS","name":"work","sessions":[${sessionsProvider()}]}]}},"kind":"catalog.window","window":"$win"}""")
                                }
                            }
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    runCatching { s2cOut.close() }
                }
            }
            return ch
        }

        private fun openPresentChannel(): HostConnection.Channel {
            val c2sIn = PipedInputStream(16 * 1024)
            val c2sOut = PipedOutputStream(c2sIn)
            val s2cIn = PipedInputStream(16 * 1024)
            val s2cOut = PipedOutputStream(s2cIn)
            val ch = PipeChannel(c2sOut, s2cIn) {
                runCatching { c2sIn.close() }
                runCatching { s2cOut.close() }
            }
            channels += ch
            thread(name = "fake-device-present", isDaemon = true) {
                try {
                    c2sIn.bufferedReader().useLines { lines ->
                        for (line in lines) {
                            if (line.contains("\"kind\":\"hello\"")) {
                                s2cOut.write("""{"gen":1,"hello":{"kinds":["lead.report","offer.id","ended","asks.only"],"mode":"mirror","version":1},"kind":"hello","rev":0}""".toByteArray() + '\n'.code.toByte())
                                s2cOut.write("""{"gen":1,"kind":"snapshot","rev":1,"snapshot":{}}""".toByteArray() + '\n'.code.toByte())
                                s2cOut.flush()
                            }
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    runCatching { s2cOut.close() }
                }
            }
            return ch
        }

        private fun openAttachChannel(command: String): HostConnection.Channel {
            attaches += command
            val nonce = Regex("'ZMX_MANAGED=([0-9a-f]+)'").find(command)?.groupValues?.get(1) ?: "0"
            val c2sIn = PipedInputStream(16 * 1024)
            val c2sOut = PipedOutputStream(c2sIn)
            val s2cIn = PipedInputStream(16 * 1024)
            val s2cOut = PipedOutputStream(s2cIn)
            val ch = PipeChannel(c2sOut, s2cIn) {
                runCatching { c2sIn.close() }
                runCatching { s2cOut.close() }
            }
            channels += ch
            thread(name = "fake-device-attach", isDaemon = true) {
                try {
                    s2cOut.write("ready\u001b]2;zmx-role;$nonce:leader:1\u001b\\".toByteArray())
                    s2cOut.flush()
                    while (c2sIn.read() >= 0) { }
                } catch (_: Exception) {
                } finally {
                    runCatching { s2cOut.close() }
                }
            }
            return ch
        }

        private fun openEmptyChannel(): HostConnection.Channel =
            PipeChannel(ByteArrayOutputStream(), ByteArrayInputStream(ByteArray(0))) {}
    }

    private class PipeChannel(
        override val stdin: OutputStream,
        override val stdout: InputStream,
        private val onClose: () -> Unit,
    ) : HostConnection.Channel {
        override val stderr: InputStream = ByteArrayInputStream(ByteArray(0))
        override fun close() {
            runCatching { stdin.close() }
            runCatching { stdout.close() }
            onClose()
        }
    }
}
