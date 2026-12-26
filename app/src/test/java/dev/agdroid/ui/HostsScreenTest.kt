package dev.agdroid.ui

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.agdroid.R
import dev.agdroid.core.UiText
import dev.agdroid.hosts.Host
import dev.agdroid.ssh.CatalogStream
import dev.agdroid.ssh.isAlive
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** Строки списка хостов: маршрутизация нажатий, подписи статусов, переименование и удаление из меню. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class HostsScreenTest {
    @get:Rule val rule = createComposeRule()
    private val ctx = ApplicationProvider.getApplicationContext<Context>()

    private fun host(name: String, address: String) = Host(
        name = name,
        address = address,
        port = 22,
        user = "me",
        hostKey = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIExampleKeyOnly",
        kind = "mac",
        presence = true,
    )

    @Test
    fun hostRowRoutesByStatusAndShowsDistinctCopy() {
        val hReconnecting = host("Studio", "studio.example.ts.net")
        val hUnreachable = host("Mini", "mini.example.ts.net")
        val hMismatch = host("Air", "air.example.ts.net")
        val hKeyRefused = host("Pro", "pro.example.ts.net")
        val hLocked = host("Book", "book.example.ts.net")

        val states = mapOf(
            hReconnecting.streamKey to CatalogStream.State(CatalogStream.Status.Retrying(UiText.raw("drop"), reconnecting = true)),
            hUnreachable.streamKey to CatalogStream.State(CatalogStream.Status.Retrying(UiText.raw("timeout"), reconnecting = false)),
            hMismatch.streamKey to CatalogStream.State(
                CatalogStream.Status.Refused(UiText.of(R.string.host_key_mismatch, "SHA256:bad"), "SHA256:bad", CatalogStream.StopReason.HOST_KEY_CHANGED),
            ),
            hKeyRefused.streamKey to CatalogStream.State(
                CatalogStream.Status.Refused(UiText.of(R.string.key_refused), stop = CatalogStream.StopReason.KEY_REFUSED),
            ),
            hLocked.streamKey to CatalogStream.State(
                CatalogStream.Status.Refused(UiText.of(R.string.presence_needed), stop = CatalogStream.StopReason.PRESENCE_NEEDED),
            ),
        )
        val opened = mutableListOf<String>()
        val retried = mutableListOf<String>()
        val mismatched = mutableListOf<Pair<String, String>>()

        rule.setContent {
            AgTheme {
                HostsListScreen(
                    hosts = listOf(hReconnecting, hUnreachable, hMismatch, hKeyRefused, hLocked),
                    rowState = { states.getValue(it.streamKey) },
                    lastSeenMs = { null },
                    onAdd = {},
                    onOpen = { opened += it.name },
                    onRetry = { retried += it.name },
                    onMismatch = { h, p -> mismatched += h.name to p },
                    onRename = { _, _ -> },
                    onRemove = {},
                    onSettings = {},
                )
            }
        }

        fun scrollTo(hostName: String) {
            rule.onNodeWithTag("hosts-list").performScrollToNode(hasTestTag("host:$hostName"))
        }

        scrollTo("Studio")
        rule.onNodeWithTag("host-spinner:Studio", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithTag("host:Studio").performClick()

        scrollTo("Mini")
        rule.onNodeWithTag("host-spinner:Mini", useUnmergedTree = true).assertDoesNotExist()
        rule.onNodeWithTag("host:Mini").performClick()

        scrollTo("Air")
        rule.onNodeWithText(ctx.getString(R.string.key_changed_row), useUnmergedTree = true).assertIsDisplayed()
        run {
            val node = rule.onNodeWithTag("host-status:Air", useUnmergedTree = true).fetchSemanticsNode()
            val results = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            node.config[androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult].action!!.invoke(results)
            assertEquals(StatusColors.blocked, results.single().layoutInput.style.color)
        }
        rule.onNodeWithTag("host:Air").performClick()

        scrollTo("Pro")
        rule.onNodeWithText(ctx.getString(R.string.host_key_refused_row), useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithTag("host:Pro").performClick()

        scrollTo("Book")
        rule.onNodeWithText(ctx.getString(R.string.host_locked_row), useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithTag("host:Book").performClick()

        assertEquals(listOf("Studio"), opened)
        assertEquals(listOf("Mini", "Pro", "Book"), retried)
        assertEquals(listOf("Air" to "SHA256:bad"), mismatched)
    }

    @Test
    fun hostRowMenuRenamesAndConfirmsRemoval() {
        val h1 = host("Studio", "studio.example.ts.net")
        val h2 = host("Mini", "mini.example.ts.net")

        rule.setContent {
            AgTheme {
                var hosts by remember { mutableStateOf(listOf(h1, h2)) }
                HostsListScreen(
                    hosts = hosts,
                    rowState = { CatalogStream.State(CatalogStream.Status.Live) },
                    lastSeenMs = { null },
                    onAdd = {},
                    onOpen = {},
                    onRetry = {},
                    onMismatch = { _, _ -> },
                    onRename = { target, name -> hosts = hosts.map { if (it == target) it.copy(name = name) else it } },
                    onRemove = { target -> hosts = hosts - target },
                    onSettings = {},
                )
            }
        }

        rule.onNodeWithTag("host-menu:Studio").performClick()
        rule.onNodeWithTag("host-action-rename:Studio").performClick()
        rule.onNodeWithTag("host-name-field").performTextReplacement("Desk")
        rule.onNodeWithTag("host-name-save").performClick()
        rule.onNodeWithTag("host:Desk").assertIsDisplayed()

        rule.onNodeWithTag("host-menu:Desk").performClick()
        rule.onNodeWithTag("host-action-remove:Desk").performClick()
        rule.onNodeWithTag("forget-cancel").performClick()
        rule.onNodeWithTag("host:Desk").assertIsDisplayed()

        rule.onNodeWithTag("host-menu:Desk").performClick()
        rule.onNodeWithTag("host-action-remove:Desk").performClick()
        rule.onNodeWithTag("forget-confirm").performClick()
        rule.onNodeWithTag("host:Desk").assertDoesNotExist()
        rule.onNodeWithTag("host:Mini").assertIsDisplayed()
    }

    @Test
    fun presenceLifecycleSeparatesPromptDismissalFromBackgroundReturnAndFencesDroppedLaunches() {
        val gate = dev.agdroid.ssh.PresenceGate(waitMs = 5_000)
        val presParked = java.util.concurrent.atomic.AtomicReference(java.util.concurrent.CountDownLatch(1))
        val refusedParked = java.util.concurrent.atomic.AtomicReference(java.util.concurrent.CountDownLatch(1))
        val hub = dev.agdroid.ssh.CatalogHub { c ->
            CatalogStream(c, backoffMs = { 20 }).also { s ->
                s.onParked = {
                    when ((s.state.value.status as? CatalogStream.Status.Refused)?.stop) {
                        CatalogStream.StopReason.PRESENCE_NEEDED -> presParked.get().countDown()
                        CatalogStream.StopReason.KEY_REFUSED -> refusedParked.get().countDown()
                        else -> {}
                    }
                }
            }
        }
        val lifecycle = PresenceLifecycle(gate, hub) { false }

        // 1) Отмена окна биометрии (onPause -> done(false) -> onResume, а также onStop пока isPrompting == true)
        //    НЕ должна сбрасывать отказ и пробуждать PRESENCE_NEEDED.
        val presDials = java.util.concurrent.atomic.AtomicInteger()
        val keyRefusedDials = java.util.concurrent.atomic.AtomicInteger()
        val sPres = hub.acquire("pres") { presDials.incrementAndGet(); throw dev.agdroid.ssh.PresenceNeeded() }
        val sRefused = hub.acquire("refused") { keyRefusedDials.incrementAndGet(); throw dev.agdroid.ssh.KeyRefused() }
        org.junit.Assert.assertTrue(presParked.get().await(5, java.util.concurrent.TimeUnit.SECONDS))
        org.junit.Assert.assertTrue(refusedParked.get().await(5, java.util.concurrent.TimeUnit.SECONDS))

        var resumed = true
        val posted = java.util.ArrayDeque<() -> Unit>()
        val activeCallbacks = mutableListOf<PresenceLifecycle.PromptCallback>()
        val asker: ((dev.agdroid.ssh.PresenceGate.Outcome) -> Unit) -> Boolean = { done ->
            lifecycle.dispatchPrompt(
                isResumed = { resumed },
                postToMain = { posted.addLast(it) },
                show = { finish -> activeCallbacks += finish },
                done = done,
            )
        }
        // Первичное открытие экрана (backgrounded = true) будит PRESENCE_NEEDED (dial #2), но НЕ KEY_REFUSED
        val presParked2 = java.util.concurrent.CountDownLatch(1)
        presParked.set(presParked2)
        lifecycle.onResume(asker)
        org.junit.Assert.assertTrue(presParked2.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(2, presDials.get())
        assertEquals(1, keyRefusedDials.get())

        // Запускаем окно биометрии, имитируем onPause + onStop (PIN-экран) во время показа, отмену и onResume
        val promptDone = java.util.concurrent.atomic.AtomicReference<dev.agdroid.ssh.PresenceGate.Outcome?>(null)
        org.junit.Assert.assertTrue(asker { promptDone.set(it) })
        org.junit.Assert.assertFalse("not launched until postToMain runs", lifecycle.isPrompting)
        posted.removeFirst().invoke()
        org.junit.Assert.assertTrue("launched after postToMain runs", lifecycle.isPrompting)
        lifecycle.onPause(asker)
        lifecycle.onStop() // isPrompting == true -> открыт полноэкранный PIN-экран
        lifecycle.onStart() // отмена PIN на месте: Activity возвращается в STARTED до доставки onActivityResult
        activeCallbacks.removeLast().invoke(false)
        org.junit.Assert.assertFalse(lifecycle.isPrompting)
        assertEquals(dev.agdroid.ssh.PresenceGate.Outcome.DECLINED, promptDone.get())
        lifecycle.onResume(asker)
        // Не было реального фона -> PRESENCE_NEEDED остался на 2 дозвонах
        assertEquals(2, presDials.get())

        // Реальный уход в фон (onStop при !isPrompting) и возврат (onResume): будит PRESENCE_NEEDED (#3), но НЕ KEY_REFUSED (#1)
        val presParked3 = java.util.concurrent.CountDownLatch(1)
        presParked.set(presParked3)
        lifecycle.onPause(asker)
        lifecycle.onStop()
        lifecycle.onResume(asker)
        org.junit.Assert.assertTrue(presParked3.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(3, presDials.get())
        assertEquals(1, keyRefusedDials.get())

        // 2) Home во время стоящего в очереди runnable (ДО запуска окна):
        //    reserve -> onPause -> onStop (launchedPromptId == 0 -> backgrounded = true!) -> dropped launch -> NO_FOREGROUND -> onResume (rearms!)
        val droppedDone = java.util.concurrent.atomic.AtomicReference<dev.agdroid.ssh.PresenceGate.Outcome?>(null)
        org.junit.Assert.assertTrue(asker { droppedDone.set(it) })
        org.junit.Assert.assertFalse("queued prompt is not launched yet", lifecycle.isPrompting)
        resumed = false
        lifecycle.onPause(asker)
        lifecycle.onStop() // окно ещё не запускалось -> настоящий уход в фон!
        posted.removeFirst().invoke()
        assertEquals(dev.agdroid.ssh.PresenceGate.Outcome.NO_FOREGROUND, droppedDone.get())
        org.junit.Assert.assertFalse(lifecycle.isPrompting)

        val presParked4 = java.util.concurrent.CountDownLatch(1)
        presParked.set(presParked4)
        resumed = true
        lifecycle.onResume(asker) // возврат после Home обязан разбудить PRESENCE_NEEDED (#4)!
        org.junit.Assert.assertTrue(presParked4.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(4, presDials.get())
        assertEquals(1, keyRefusedDials.get())

        // 3) Старый колбэк показа #1 не сбрасывает флаг нового показа #2
        resumed = true
        val done1 = java.util.concurrent.atomic.AtomicReference<dev.agdroid.ssh.PresenceGate.Outcome?>(null)
        val done2 = java.util.concurrent.atomic.AtomicReference<dev.agdroid.ssh.PresenceGate.Outcome?>(null)
        org.junit.Assert.assertTrue(asker { done1.set(it) })
        posted.removeFirst().invoke()
        val finish1 = activeCallbacks.removeLast()
        org.junit.Assert.assertTrue(asker { done2.set(it) })
        posted.removeFirst().invoke()
        val finish2 = activeCallbacks.removeLast()
        finish1(false)
        assertEquals(dev.agdroid.ssh.PresenceGate.Outcome.NO_FOREGROUND, done1.get())
        org.junit.Assert.assertTrue("late callback #1 must not clear active prompt #2", lifecycle.isPrompting)
        finish2(true)
        org.junit.Assert.assertFalse(lifecycle.isPrompting)
        assertEquals(dev.agdroid.ssh.PresenceGate.Outcome.GRANTED, done2.get())

        hub.release("pres", sPres)
        hub.release("refused", sRefused)
    }

    @Test
    fun terminalChromeShowsRetryForAuthStopAndHidesActionForHostKeyMismatch() {
        var retried = 0
        var phase by mutableStateOf<dev.agdroid.ssh.PaneController.Phase>(
            dev.agdroid.ssh.PaneController.Phase.Failed(
                UiText.of(R.string.key_refused),
                stop = CatalogStream.StopReason.KEY_REFUSED,
            ),
        )
        rule.setContent {
            AgTheme {
                TerminalChrome(
                    title = "build",
                    phase = phase,
                    ctrl = false,
                    onTakeBack = {},
                    onRetryAuth = { retried++ },
                    onKey = {},
                    onCtrl = {},
                ) { androidx.compose.foundation.layout.Box(it) }
            }
        }

        // При KEY_REFUSED видна кнопка «Повторить» (а не «Забрать»), нажатие вызывает onRetryAuth
        rule.onNodeWithTag("pane-retry").assertIsDisplayed().performClick()
        rule.onNodeWithText(ctx.getString(R.string.take_back)).assertDoesNotExist()
        assertEquals(1, retried)

        // При HOST_KEY_CHANGED нет ни «Забрать», ни «Повторить»
        phase = dev.agdroid.ssh.PaneController.Phase.Failed(
            UiText.of(R.string.host_key_mismatch, "SHA256:bad"),
            stop = CatalogStream.StopReason.HOST_KEY_CHANGED,
        )
        rule.waitForIdle()
        rule.onNodeWithTag("pane-retry").assertDoesNotExist()
        rule.onNodeWithText(ctx.getString(R.string.take_back)).assertDoesNotExist()
    }

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test
    fun terminalScreenRetryRecoversTerminalSessionOutputInputLeadReportAndAsk() {
        val mac = dev.agdroid.ssh.FakeMac()
        val phone = dev.agdroid.ssh.ecKeyPair() // изначально ключ НЕ добавлен в mac.allowed
        val paneId = "11111111-1111-1111-1111-111111111111"
        val pane = dev.agdroid.core.CatalogPane(
            paneId,
            "agterm-11111111111111111111111111111111",
            dev.agdroid.core.CatalogEndpoint("/Applications/agterm.app/Contents/MacOS/zmx", "/Users/me/zmx"),
        )
        val connect = {
            dev.agdroid.ssh.HostConnection.open(
                "127.0.0.1",
                mac.port,
                "me",
                dev.agdroid.ssh.HostCheck.Pinned(mac.hostKeyLine),
                dev.agdroid.ssh.HostConnection.Auth.Key(phone),
            )
        }
        val controller = dev.agdroid.ssh.PaneController(connect, pane, agent = false, presenceEveryMs = 100, backoffMs = { 20 })
        val present = dev.agdroid.ssh.PresentStream(connect, "SESSION-1", paneId, backoffMs = { 20 })
        var rootView: android.view.View? = null
        try {
            rule.setContent {
                rootView = androidx.compose.ui.platform.LocalView.current
                AgTheme {
                    TerminalScreen(
                        title = "build",
                        controller = controller,
                        subtitle = "Mac Studio",
                        onBack = {},
                        stream = present,
                    )
                }
            }
            // Оба транспорта (PaneController и PresentStream) останавливаются на KeyRefused
            rule.waitUntil(5_000) {
                val st = controller.state.value
                st is dev.agdroid.ssh.PaneController.Phase.Failed &&
                    st.stop == CatalogStream.StopReason.KEY_REFUSED &&
                    present.link.value == dev.agdroid.ssh.PresentStream.Link.ENDED
            }
            rule.onNodeWithTag("pane-retry").assertIsDisplayed()

            // Возвращаем ключ телефона на мак и нажимаем Retry на настоящем TerminalScreen
            mac.allowed += dev.agdroid.ssh.ecOpenSsh(phone)
            rule.onNodeWithTag("pane-retry").performClick()

            // Оба транспорта восстанавливаются, TerminalSession жива и принимает вывод/ввод
            rule.waitUntil(5_000) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                controller.state.value == dev.agdroid.ssh.PaneController.Phase.Live &&
                    present.link.value == dev.agdroid.ssh.PresentStream.Link.LIVE
            }
            // Видимый вывод терминала дошёл через живую TerminalSession в эмулятор
            fun android.view.View.findTerm(): com.termux.view.TerminalView? =
                this as? com.termux.view.TerminalView
                    ?: (this as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { g.getChildAt(it).findTerm() } }
            val tv = requireNotNull(rootView?.findTerm()) { "TerminalView not attached" }
            rule.waitUntil(5_000) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                tv.mTermSession?.emulator?.screen?.transcriptText?.contains("hello") == true
            }
            org.junit.Assert.assertTrue(
                "TerminalSession must display PTY output after Retry",
                tv.mTermSession!!.emulator!!.screen.transcriptText.contains("hello"),
            )
            // Дожидаемся LaunchedEffect(stream, phase) -> stream.setLeading(true) -> lead.report
            rule.waitForIdle()
            mac.awaitPresent { it.contains("\"lead.report\"") && it.contains(paneId) }
            // Реальный PTY-ввод ЧЕРЕЗ живую TerminalSession (кнопка Enter на панели терминала -> TerminalSession -> PTY -> FakeMac)
            rule.onNode(androidx.compose.ui.test.hasContentDescription(ctx.getString(R.string.key_enter))).performClick()
            assertEquals('\r'.code, mac.attachInput.poll(3, java.util.concurrent.TimeUnit.SECONDS))
            // Последующий ask от мака доходит до экрана!
            mac.presentOut!!("""{"gen":7,"kind":"ask.request","rev":2,"ask":{"id":"A1","owner":1,"offer":1,"title":"Continue?","buttons":[{"id":"ok","label":"Yes"}],"pane":"$paneId"}}""")
            rule.waitUntil(5_000) {
                rule.onAllNodes(androidx.compose.ui.test.hasTestTag("ask")).fetchSemanticsNodes().isNotEmpty()
            }
            rule.onNodeWithText("Continue?").assertIsDisplayed()
        } finally {
            present.close()
            controller.close()
            mac.close()
        }
    }

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test
    fun terminalScreenRetryCarriesAcrossInFlightPresentationRefusalAndNeverBlocksOnHealthCheck() {
        val mac = dev.agdroid.ssh.FakeMac()
        val phone = dev.agdroid.ssh.ecKeyPair() // изначально ключа нет на маке
        val paneId = "11111111-1111-1111-1111-111111111111"
        val pane = dev.agdroid.core.CatalogPane(
            paneId,
            "agterm-11111111111111111111111111111111",
            dev.agdroid.core.CatalogEndpoint("/Applications/agterm.app/Contents/MacOS/zmx", "/Users/me/zmx"),
        )
        val presentDialEntered = java.util.concurrent.CountDownLatch(1)
        val releasePresentRefusal = java.util.concurrent.CountDownLatch(1)
        val presentCalls = java.util.concurrent.atomic.AtomicInteger()

        val ptyConnect = {
            dev.agdroid.ssh.HostConnection.open(
                "127.0.0.1", mac.port, "me",
                dev.agdroid.ssh.HostCheck.Pinned(mac.hostKeyLine),
                dev.agdroid.ssh.HostConnection.Auth.Key(phone),
            )
        }
        val presentConnect = {
            if (presentCalls.incrementAndGet() == 1) {
                presentDialEntered.countDown()
                org.junit.Assert.assertTrue(releasePresentRefusal.await(5, java.util.concurrent.TimeUnit.SECONDS))
                throw dev.agdroid.ssh.KeyRefused()
            }
            dev.agdroid.ssh.HostConnection.open(
                "127.0.0.1", mac.port, "me",
                dev.agdroid.ssh.HostCheck.Pinned(mac.hostKeyLine),
                dev.agdroid.ssh.HostConnection.Auth.Key(phone),
            )
        }
        val controller = dev.agdroid.ssh.PaneController(ptyConnect, pane, agent = false, presenceEveryMs = 100, backoffMs = { 20 })
        val present = dev.agdroid.ssh.PresentStream(presentConnect, "SESSION-1", paneId, backoffMs = { 20 })
        try {
            rule.setContent {
                AgTheme {
                    TerminalScreen(
                        title = "build",
                        controller = controller,
                        subtitle = "Mac Studio",
                        onBack = {},
                        stream = present,
                    )
                }
            }
            // PTY уже остановился на KeyRefused, а отказ PresentStream ЕЩЁ в полёте (Link.CONNECTING)!
            org.junit.Assert.assertTrue(presentDialEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            rule.waitUntil(5_000) {
                val st = controller.state.value
                st is dev.agdroid.ssh.PaneController.Phase.Failed &&
                    st.stop == CatalogStream.StopReason.KEY_REFUSED &&
                    present.link.value == dev.agdroid.ssh.PresentStream.Link.CONNECTING
            }

            // Возвращаем ключ и нажимаем Retry, пока старый отказ презентации всё ещё держится
            mac.allowed += dev.agdroid.ssh.ecOpenSsh(phone)
            val t0 = System.nanoTime()
            rule.onNodeWithTag("pane-retry").performClick()
            val clickMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
            org.junit.Assert.assertTrue("Retry click must return promptly (${clickMs}ms)", clickMs < 500)

            // Восстанавливаются оба транспорта, затем отпускаем старый отказ — он НЕ должен увести поток в ENDED!
            rule.waitUntil(5_000) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                controller.state.value == dev.agdroid.ssh.PaneController.Phase.Live &&
                    present.link.value == dev.agdroid.ssh.PresentStream.Link.LIVE
            }
            releasePresentRefusal.countDown()
            rule.waitForIdle()
            assertEquals(dev.agdroid.ssh.PresentStream.Link.LIVE, present.link.value)
            mac.awaitPresent { it.contains("\"lead.report\"") && it.contains(paneId) }
            // Последующий ask от мака доходит до экрана!
            mac.presentOut!!("""{"gen":7,"kind":"ask.request","rev":2,"ask":{"id":"A2","owner":1,"offer":1,"title":"Ship it?","buttons":[{"id":"ok","label":"Yes"}],"pane":"$paneId"}}""")
            rule.waitUntil(5_000) {
                rule.onAllNodes(androidx.compose.ui.test.hasTestTag("ask")).fetchSemanticsNodes().isNotEmpty()
            }
            rule.onNodeWithText("Ship it?").assertIsDisplayed()
        } finally {
            releasePresentRefusal.countDown()
            present.close()
            controller.close()
            mac.close()
        }

        // Порядок B: PresentStream держит version --json (isAlive) на хвосте reconnect — retryAuth() не блокирует Main!
        val mac2 = dev.agdroid.ssh.FakeMac()
        val phone2 = dev.agdroid.ssh.ecKeyPair().also { mac2.allowed += dev.agdroid.ssh.ecOpenSsh(it) }
        val versionHeld = java.util.concurrent.CountDownLatch(1)
        val releaseVersion = java.util.concurrent.CountDownLatch(1)
        val holdVersionOnce = java.util.concurrent.atomic.AtomicBoolean(true)
        mac2.beforeVersion = {
            if (holdVersionOnce.compareAndSet(true, false)) {
                versionHeld.countDown()
                org.junit.Assert.assertTrue(releaseVersion.await(5, java.util.concurrent.TimeUnit.SECONDS))
            }
        }
        val present2 = dev.agdroid.ssh.PresentStream(
            connect = {
                dev.agdroid.ssh.HostConnection.open(
                    "127.0.0.1", mac2.port, "me",
                    dev.agdroid.ssh.HostCheck.Pinned(mac2.hostKeyLine),
                    dev.agdroid.ssh.HostConnection.Auth.Key(phone2),
                )
            },
            session = "SESSION-2",
            pane = paneId,
            backoffMs = { 10 },
        )
        try {
            present2.start()
            rule.waitUntil(5_000) { present2.link.value == dev.agdroid.ssh.PresentStream.Link.LIVE }
            // Обрываем поток презентации -> хвост reconnect вызывает isAlive() (version --json), который мы удерживаем
            mac2.presentDrop!!()
            org.junit.Assert.assertTrue("reconnect tail entered held isAlive()", versionHeld.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val t0 = System.nanoTime()
            present2.retryAuth()
            val retryMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
            org.junit.Assert.assertTrue("PresentStream.retryAuth() blocked on held isAlive() (${retryMs}ms)", retryMs < 500)
            rule.waitUntil(5_000) { present2.link.value == dev.agdroid.ssh.PresentStream.Link.LIVE }
        } finally {
            releaseVersion.countDown()
            present2.close()
            mac2.close()
        }
    }

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test
    fun terminalScreenPresentationOnlyRefusalOffersReachableRetryWhilePtyStaysLiveAndMismatchStaysStopped() {
        val mac = dev.agdroid.ssh.FakeMac()
        val phone = dev.agdroid.ssh.ecKeyPair().also { mac.allowed += dev.agdroid.ssh.ecOpenSsh(it) }
        val paneId = "11111111-1111-1111-1111-111111111111"
        val pane = dev.agdroid.core.CatalogPane(
            paneId,
            "agterm-11111111111111111111111111111111",
            dev.agdroid.core.CatalogEndpoint("/Applications/agterm.app/Contents/MacOS/zmx", "/Users/me/zmx"),
        )
        val presentRefuse = java.util.concurrent.atomic.AtomicBoolean(true)
        val ptyConnect = {
            dev.agdroid.ssh.HostConnection.open(
                "127.0.0.1", mac.port, "me",
                dev.agdroid.ssh.HostCheck.Pinned(mac.hostKeyLine),
                dev.agdroid.ssh.HostConnection.Auth.Key(phone),
            )
        }
        val presentConnect = {
            if (presentRefuse.get()) throw dev.agdroid.ssh.KeyRefused()
            dev.agdroid.ssh.HostConnection.open(
                "127.0.0.1", mac.port, "me",
                dev.agdroid.ssh.HostCheck.Pinned(mac.hostKeyLine),
                dev.agdroid.ssh.HostConnection.Auth.Key(phone),
            )
        }
        val controller = dev.agdroid.ssh.PaneController(ptyConnect, pane, agent = false, presenceEveryMs = 100, backoffMs = { 20 })
        val present = dev.agdroid.ssh.PresentStream(presentConnect, "SESSION-LIVE-PTY", paneId, backoffMs = { 20 })
        try {
            rule.setContent {
                AgTheme {
                    TerminalScreen(
                        title = "build",
                        controller = controller,
                        subtitle = "Mac Studio",
                        onBack = {},
                        stream = present,
                    )
                }
            }
            // PTY работает в Live, а PresentStream остановился на KeyRefused -> экран показывает достижимую кнопку Retry!
            rule.waitUntil(5_000) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                controller.state.value == dev.agdroid.ssh.PaneController.Phase.Live &&
                    present.link.value == dev.agdroid.ssh.PresentStream.Link.ENDED &&
                    present.authFailure.value?.stop == CatalogStream.StopReason.KEY_REFUSED
            }
            rule.onNodeWithTag("present-auth-error").assertIsDisplayed()
            rule.onNodeWithTag("present-retry").assertIsDisplayed()

            // Пока презентация остановлена, PTY продолжает принимать ввод!
            rule.onNode(androidx.compose.ui.test.hasContentDescription(ctx.getString(R.string.key_enter))).performClick()
            assertEquals('\r'.code, mac.attachInput.poll(3, java.util.concurrent.TimeUnit.SECONDS))
            val attachesBefore = mac.attaches.size

            // Нажимаем Retry презентации -> PTY остаётся непрерывно Live (0 переподключений), а презентация восстанавливается!
            presentRefuse.set(false)
            rule.onNodeWithTag("present-retry").performClick()
            rule.waitUntil(5_000) {
                present.link.value == dev.agdroid.ssh.PresentStream.Link.LIVE &&
                    present.authFailure.value == null
            }
            assertEquals("PTY must stay continuously Live without re-attaching", dev.agdroid.ssh.PaneController.Phase.Live, controller.state.value)
            assertEquals("PTY attach count must stay unchanged", attachesBefore, mac.attaches.size)
            mac.awaitPresent { it.contains("\"lead.report\"") && it.contains(paneId) }
            mac.presentOut!!("""{"gen":7,"kind":"ask.request","rev":2,"ask":{"id":"A3","owner":1,"offer":1,"title":"Continue live?","buttons":[{"id":"ok","label":"Yes"}],"pane":"$paneId"}}""")
            rule.waitUntil(5_000) {
                rule.onAllNodes(androidx.compose.ui.test.hasTestTag("ask")).fetchSemanticsNodes().isNotEmpty()
            }
            rule.onNodeWithText("Continue live?").assertIsDisplayed()
        } finally {
            present.close()
            controller.close()
            mac.close()
        }
    }

    @Test
    fun terminalChromePresentationOnlyMismatchHidesRetryAndDoesZeroExtraDials() {
        val paneId = "11111111-1111-1111-1111-111111111111"
        val mismatchDials = java.util.concurrent.atomic.AtomicInteger()
        val presentMismatch = dev.agdroid.ssh.PresentStream(
            connect = {
                mismatchDials.incrementAndGet()
                throw dev.agdroid.ssh.HostKeyMismatch(UiText.of(R.string.host_key_mismatch, "SHA256:bad"), "SHA256:bad")
            },
            session = "SESSION-MISMATCH",
            pane = paneId,
        )
        try {
            presentMismatch.start()
            rule.waitUntil(5_000) {
                presentMismatch.authFailure.value?.stop == CatalogStream.StopReason.HOST_KEY_CHANGED
            }
            rule.setContent {
                AgTheme {
                    TerminalChrome(
                        title = "build",
                        phase = dev.agdroid.ssh.PaneController.Phase.Live,
                        ctrl = false,
                        onTakeBack = {},
                        onKey = {},
                        onCtrl = {},
                        presentFailure = presentMismatch.authFailure.value,
                        onRetryPresent = { presentMismatch.retryAuth() },
                    ) {}
                }
            }
            rule.onNodeWithTag("present-auth-error").assertIsDisplayed()
            rule.onNodeWithTag("present-retry").assertDoesNotExist()
            presentMismatch.retryAuth()
            assertEquals(1, mismatchDials.get())
        } finally {
            presentMismatch.close()
        }
    }

    @Test
    fun mainActivityRearmsOnlyAfterResumedAndRecoversLateBackgroundRefusal() {
        Welcome.done(ctx)
        val store = dev.agdroid.hosts.HostStore(ctx)
        store.all().forEach { store.remove(it) }
        val mac = dev.agdroid.ssh.FakeMac()
        val phone = dev.agdroid.ssh.ecKeyPair().also { mac.allowed += dev.agdroid.ssh.ecOpenSsh(it) }
        val host = Host("Mac Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true)
        store.save(host)

        val oldAuth = dev.agdroid.ssh.HostLogin.auth
        val hookInstalled = java.util.concurrent.CountDownLatch(1)
        val bgBeforeOutcome = java.util.concurrent.CountDownLatch(1)
        val releaseBgOutcome = java.util.concurrent.CountDownLatch(1)
        val attempts = java.util.concurrent.atomic.AtomicInteger()

        // Предактивируем общий поток в CatalogHub так, словно фоновая служба начала попытку без свежего подтверждения
        dev.agdroid.ssh.DeviceKey.gate.forget()
        dev.agdroid.ssh.DeviceKey.gate.asker = null
        dev.agdroid.ssh.DeviceKey.gate.outcomeAsker = null
        val sharedStream = dev.agdroid.ssh.CatalogHub.shared.acquire(host.streamKey) {
            val n = attempts.incrementAndGet()
            if (n == 1) {
                org.junit.Assert.assertTrue(hookInstalled.await(5, java.util.concurrent.TimeUnit.SECONDS))
                throw dev.agdroid.ssh.PresenceNeeded(noForeground = true)
            }
            // Вторая попытка должна запускаться только когда экран уже RESUMED и asker выставлен
            org.junit.Assert.assertTrue("asker must already be installed on retry", dev.agdroid.ssh.DeviceKey.gate.hasAsker)
            dev.agdroid.ssh.HostConnection.open("127.0.0.1", mac.port, "me", dev.agdroid.ssh.HostCheck.Pinned(mac.hostKeyLine), dev.agdroid.ssh.HostConnection.Auth.Key(phone))
        }
        val once = java.util.concurrent.atomic.AtomicBoolean(true)
        sharedStream.onBeforePublishOutcome = {
            if (once.compareAndSet(true, false)) {
                bgBeforeOutcome.countDown()
                org.junit.Assert.assertTrue(releaseBgOutcome.await(5, java.util.concurrent.TimeUnit.SECONDS))
            }
        }
        hookInstalled.countDown()
        dev.agdroid.ssh.HostLogin.auth = { dev.agdroid.ssh.HostConnection.Auth.Key(phone) }

        val controller = org.robolectric.Robolectric.buildActivity(MainActivity::class.java)
        try {
            org.junit.Assert.assertTrue(bgBeforeOutcome.await(5, java.util.concurrent.TimeUnit.SECONDS))
            // 1) Удерживаем реальный интервал STARTED (до RESUMED): asker НЕ выставлен и rearm не допускает prompt
            controller.create().start()
            val activity = controller.get()
            assertEquals(androidx.lifecycle.Lifecycle.State.STARTED, activity.lifecycle.currentState)
            org.junit.Assert.assertFalse("asker must stay absent while Activity is only STARTED", dev.agdroid.ssh.DeviceKey.gate.hasAsker)
            assertEquals(1, attempts.get())

            // 2) Переходим в RESUMED: LifecycleEventObserver(ON_RESUME) срабатывает строго после перехода в RESUMED
            controller.resume()
            org.junit.Assert.assertTrue(activity.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED))
            org.junit.Assert.assertTrue("asker must be installed once RESUMED", dev.agdroid.ssh.DeviceKey.gate.hasAsker)

            // 3) Отпускаем запоздавший фоновый отказ ПОСЛЕ возврата: поток обязан восстановиться на этом же возврате!
            releaseBgOutcome.countDown()
            rule.waitUntil(5_000) {
                sharedStream.state.value.status == CatalogStream.Status.Live
            }
            assertEquals(2, attempts.get())
        } finally {
            runCatching { controller.pause().stop().destroy() }
            dev.agdroid.ssh.CatalogHub.shared.forget(host.streamKey)
            dev.agdroid.ssh.HostLogin.auth = oldAuth
            store.remove(host)
            mac.close()
        }
    }

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test
    fun terminalScreenLatePresentationMismatchDismissesAskTearsDownTunnelBlocksNewLinksAndKeepsPtyLive() {
        val mac = dev.agdroid.ssh.FakeMac()
        val phone = dev.agdroid.ssh.ecKeyPair().also { mac.allowed += dev.agdroid.ssh.ecOpenSsh(it) }
        val paneId = "11111111-1111-1111-1111-111111111111"
        val pane = dev.agdroid.core.CatalogPane(
            paneId,
            "agterm-11111111111111111111111111111111",
            dev.agdroid.core.CatalogEndpoint("/Applications/agterm.app/Contents/MacOS/zmx", "/Users/me/zmx"),
        )
        val backend = java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
        val backendThread = kotlin.concurrent.thread(isDaemon = true) {
            while (!backend.isClosed) {
                val s = runCatching { backend.accept() }.getOrNull() ?: break
                kotlin.concurrent.thread(isDaemon = true) {
                    s.use {
                        it.getInputStream().bufferedReader().readLine()
                        it.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".toByteArray())
                        it.getOutputStream().flush()
                    }
                }
            }
        }

        val aHeld = java.util.concurrent.CountDownLatch(1)
        val releaseAMismatch = java.util.concurrent.CountDownLatch(1)
        val presentDials = java.util.concurrent.atomic.AtomicInteger()
        val pageConnRef = java.util.concurrent.atomic.AtomicReference<dev.agdroid.ssh.HostConnection?>(null)
        val ptyConnect = {
            dev.agdroid.ssh.HostConnection.open("127.0.0.1", mac.port, "me", dev.agdroid.ssh.HostCheck.Pinned(mac.hostKeyLine), dev.agdroid.ssh.HostConnection.Auth.Key(phone))
        }
        val presentConnect = {
            when (presentDials.incrementAndGet()) {
                1 -> {
                    aHeld.countDown()
                    org.junit.Assert.assertTrue(releaseAMismatch.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    throw dev.agdroid.ssh.HostKeyMismatch(UiText.of(R.string.host_key_mismatch, "SHA256:bad"), "SHA256:bad")
                }
                else -> dev.agdroid.ssh.HostConnection.open("127.0.0.1", mac.port, "me", dev.agdroid.ssh.HostCheck.Pinned(mac.hostKeyLine), dev.agdroid.ssh.HostConnection.Auth.Key(phone))
                    .also { if (presentDials.get() == 3) pageConnRef.set(it) }
            }
        }
        val controller = dev.agdroid.ssh.PaneController(ptyConnect, pane, agent = false, presenceEveryMs = 100, backoffMs = { 20 })
        val present = dev.agdroid.ssh.PresentStream(presentConnect, "S-MISMATCH-LIVE", paneId, backoffMs = { 20 })
        try {
            rule.setContent {
                AgTheme {
                    TerminalScreen(title = "build", controller = controller, subtitle = "Mac Studio", onBack = {}, stream = present)
                }
            }
            org.junit.Assert.assertTrue(aHeld.await(5, java.util.concurrent.TimeUnit.SECONDS))
            // Retry запускает B (#2) -> B становится LIVE, получает Ask и рабочий проброс (#3)
            present.retryAuth()
            rule.waitUntil(5_000) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                controller.state.value == dev.agdroid.ssh.PaneController.Phase.Live &&
                    present.link.value == dev.agdroid.ssh.PresentStream.Link.LIVE
            }
            rule.waitForIdle()
            mac.awaitPresent { it.contains("\"lead.report\"") && it.contains(paneId) }
            mac.presentOut!!("""{"gen":7,"kind":"ask.request","rev":2,"ask":{"id":"A-M","owner":1,"offer":1,"title":"Approve deploy?","buttons":[{"id":"ok","label":"Yes"}],"pane":"$paneId"}}""")
            rule.waitUntil(5_000) {
                rule.onAllNodes(hasTestTag("ask")).fetchSemanticsNodes().isNotEmpty()
            }
            // Поднимаем рабочий loopback-туннель через PanePages (dial #3)
            org.junit.Assert.assertTrue(present.pages.openLink("http://127.0.0.1:${backend.localPort}/ok"))
            val fwdPort = java.net.URI(present.pages.shown.value.single().forward!!.url).port
            val reply = java.net.Socket("127.0.0.1", fwdPort).use { s ->
                s.soTimeout = 5_000
                s.getOutputStream().write("GET /ok HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
                s.getOutputStream().flush()
                s.getInputStream().readBytes().toString(Charsets.UTF_8)
            }
            org.junit.Assert.assertTrue(reply.contains("200 OK"))
            val dialsBeforeMismatch = presentDials.get()

            // Отпускаем поздний HostKeyMismatch от A:
            // Ask исчезает, туннель и дочерний SSH закрываются, новый openLink делает 0 дозвонов, PTY продолжает принимать ввод!
            releaseAMismatch.countDown()
            rule.waitUntil(5_000) {
                present.link.value == dev.agdroid.ssh.PresentStream.Link.ENDED &&
                    present.authFailure.value?.stop == CatalogStream.StopReason.HOST_KEY_CHANGED &&
                    rule.onAllNodes(hasTestTag("ask")).fetchSemanticsNodes().isEmpty()
            }
            org.junit.Assert.assertTrue("pages slots cleared on mismatch", present.pages.shown.value.isEmpty())
            rule.waitUntil(5_000) { pageConnRef.get()?.isAlive() == false }
            org.junit.Assert.assertFalse("new loopback link blocked after mismatch", present.pages.openLink("http://127.0.0.1:${backend.localPort}/after"))
            assertEquals("zero new dials after mismatch", dialsBeforeMismatch, presentDials.get())
            // PTY остаётся живым и принимает ввод!
            assertEquals(dev.agdroid.ssh.PaneController.Phase.Live, controller.state.value)
            rule.onNode(androidx.compose.ui.test.hasContentDescription(ctx.getString(R.string.key_enter))).performClick()
            assertEquals('\r'.code, mac.attachInput.poll(3, java.util.concurrent.TimeUnit.SECONDS))
        } finally {
            releaseAMismatch.countDown()
            present.close()
            controller.close()
            mac.close()
            runCatching { backend.close() }
            backendThread.join(2_000)
        }
    }

    @Test
    fun panelDockRetryResetsPresenceGateOnDeclineAndHidesRetryOnHostKeyMismatch() {
        val mac = dev.agdroid.ssh.FakeMac()
        val phone = dev.agdroid.ssh.ecKeyPair().also { mac.allowed += dev.agdroid.ssh.ecOpenSsh(it) }
        val pageJson = """{"page":"33333333-3333-3333-3333-333333333333","token":"tok-panel","source":{"file":{"path":"/index.html"}}}"""
        mac.pageAttachReply = """{"ok":true,"result":{"companionPage":$pageJson}}"""
        mac.pageTokens += "tok-panel"
        mac.pageFiles["/index.html"] = "text/html" to "<p>ok</p>".toByteArray()

        val oldAsker = dev.agdroid.ssh.DeviceKey.gate.asker
        val oldOutcomeAsker = dev.agdroid.ssh.DeviceKey.gate.outcomeAsker
        dev.agdroid.ssh.DeviceKey.gate.cancel()
        dev.agdroid.ssh.DeviceKey.gate.forget()
        dev.agdroid.ssh.DeviceKey.gate.reset()
        dev.agdroid.ssh.DeviceKey.gate.outcomeAsker = null

        val prompts = java.util.concurrent.atomic.AtomicInteger()
        val approve = java.util.concurrent.atomic.AtomicBoolean(false)
        dev.agdroid.ssh.DeviceKey.gate.asker = { done ->
            prompts.incrementAndGet()
            done(approve.get())
            true
        }

        val tab = dev.agdroid.core.Panels.Tab(
            window = "W1",
            name = "Main",
            panel = dev.agdroid.core.CatalogPanel(
                page = "33333333-3333-3333-3333-333333333333",
                title = "Panel",
                height = 200,
                reload = 0,
                error = null,
            ),
        )
        val mismatchMode = androidx.compose.runtime.mutableStateOf(false)
        val mismatchDials = java.util.concurrent.atomic.AtomicInteger()
        val latestLink = java.util.concurrent.atomic.AtomicReference<dev.agdroid.ssh.PageLink?>(null)
        try {
            rule.setContent {
                AgTheme {
                    if (!mismatchMode.value) {
                        PanelDock(
                            tabs = listOf(tab),
                            shown = tab,
                            named = false,
                            folded = false,
                            live = true,
                            hidden = false,
                            onToggle = {},
                            onChoose = {},
                            onCommand = null,
                            link = {
                                dev.agdroid.ssh.PageLink(
                                    connect = {
                                        dev.agdroid.ssh.signWithGate(
                                            gate = dev.agdroid.ssh.DeviceKey.gate,
                                            onMainThread = false,
                                            sign = {
                                                dev.agdroid.ssh.HostConnection.open(
                                                    "127.0.0.1", mac.port, "me",
                                                    dev.agdroid.ssh.HostCheck.Pinned(mac.hostKeyLine),
                                                    dev.agdroid.ssh.HostConnection.Auth.Key(phone),
                                                )
                                            },
                                            isInvalidated = { false },
                                            isAuthFailure = { true },
                                        )
                                    },
                                    session = it.window,
                                    claim = dev.agdroid.core.PageAttach.panelArgs(it.window),
                                    expectPage = it.panel.page,
                                ).also { created -> latestLink.set(created) }
                            },
                        )
                    } else {
                        val tab2 = tab.copy(window = "W2")
                        PanelDock(
                            tabs = listOf(tab2),
                            shown = tab2,
                            named = false,
                            folded = false,
                            live = true,
                            hidden = false,
                            onToggle = {},
                            onChoose = {},
                            onCommand = null,
                            link = {
                                dev.agdroid.ssh.PageLink(
                                    connect = {
                                        mismatchDials.incrementAndGet()
                                        throw dev.agdroid.ssh.HostKeyMismatch(UiText.of(R.string.host_key_mismatch, "SHA256:bad"), "SHA256:bad")
                                    },
                                    session = it.window,
                                    claim = dev.agdroid.core.PageAttach.panelArgs(it.window),
                                    expectPage = it.panel.page,
                                )
                            },
                        )
                    }
                }
            }
            // 1) После отказа PIN на экране появляется Retry; нажатие сбрасывает DeviceKey.gate и вызывает новый prompt!
            rule.waitUntil(5_000) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                rule.onAllNodes(hasTestTag("panel-retry")).fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(1, prompts.get())
            approve.set(true)
            rule.onNodeWithTag("panel-retry").performClick()
            rule.waitUntil(5_000) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                prompts.get() == 2 &&
                    latestLink.get()?.state?.value is dev.agdroid.ssh.PageLink.Phase.Live &&
                    rule.onAllNodes(hasTestTag("panel-retry")).fetchSemanticsNodes().isEmpty()
            }
            assertEquals(2, prompts.get())
            rule.onNodeWithTag("panel-retry").assertDoesNotExist()

            // 2) При HostKeyMismatch кнопка Retry скрыта, 0 лишних дозвонов
            rule.runOnIdle { mismatchMode.value = true }
            rule.waitUntil(5_000) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                mismatchDials.get() == 1 &&
                    rule.onAllNodes(androidx.compose.ui.test.hasText(ctx.getString(R.string.host_key_mismatch, "SHA256:bad"))).fetchSemanticsNodes().isNotEmpty()
            }
            rule.onNodeWithTag("panel-retry").assertDoesNotExist()
            assertEquals(1, mismatchDials.get())
        } finally {
            dev.agdroid.ssh.DeviceKey.gate.cancel()
            dev.agdroid.ssh.DeviceKey.gate.asker = oldAsker
            dev.agdroid.ssh.DeviceKey.gate.outcomeAsker = oldOutcomeAsker
            dev.agdroid.ssh.DeviceKey.gate.reset()
            mac.close()
        }
    }

    @Test
    fun watchServiceNotificationPostAndCancelRespectCatalogRevisionFence() {
        val mac = dev.agdroid.ssh.FakeMac()
        val phone = dev.agdroid.ssh.ecKeyPair().also { mac.allowed += dev.agdroid.ssh.ecOpenSsh(it) }
        val host = Host("Mac Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true)
        val service = org.robolectric.Robolectric.buildService(dev.agdroid.service.WatchService::class.java).create().get()
        dev.agdroid.service.WatchService.channels(service)
        val nm = service.getSystemService(android.app.NotificationManager::class.java)
        nm.cancelAll()

        val stream = CatalogStream(
            connect = {
                dev.agdroid.ssh.HostConnection.open(
                    "127.0.0.1", mac.port, "me",
                    dev.agdroid.ssh.HostCheck.Pinned(mac.hostKeyLine),
                    dev.agdroid.ssh.HostConnection.Auth.Key(phone),
                )
            },
            backoffMs = { 20 },
        ).also { it.start() }

        val notifyHeld = java.util.concurrent.CountDownLatch(1)
        val releaseNotify = java.util.concurrent.CountDownLatch(1)
        val holdNotifyOnce = java.util.concurrent.atomic.AtomicBoolean(true)
        val settleHeld = java.util.concurrent.CountDownLatch(1)
        val releaseSettle = java.util.concurrent.CountDownLatch(1)
        val holdSettleOnce = java.util.concurrent.atomic.AtomicBoolean(false)

        service.onBeforeAdmitNotify = {
            if (holdNotifyOnce.compareAndSet(true, false)) {
                notifyHeld.countDown()
                org.junit.Assert.assertTrue(releaseNotify.await(5, java.util.concurrent.TimeUnit.SECONDS))
            }
        }
        service.onBeforeAdmitSettle = {
            if (holdSettleOnce.compareAndSet(true, false)) {
                settleHeld.countDown()
                org.junit.Assert.assertTrue(releaseSettle.await(5, java.util.concurrent.TimeUnit.SECONDS))
            }
        }

        val watch = dev.agdroid.ssh.HostWatch(
            connect = {
                dev.agdroid.ssh.HostConnection.open(
                    "127.0.0.1", mac.port, "me",
                    dev.agdroid.ssh.HostCheck.Pinned(mac.hostKeyLine),
                    dev.agdroid.ssh.HostConnection.Auth.Key(phone),
                )
            },
            onAlert = {},
            onAlertGuarded = { a, sid, rev, admit -> service.notify(host, a, sid, rev, admit) },
            onSettledGuarded = { waiting, unloaded, sid, settledRev, admit -> service.settle(host, waiting, unloaded, sid, settledRev, admit) },
            assumeAway = true,
            awayEveryMs = 5_000,
            clock = { 10_000L },
            acquire = { stream },
            release = {},
        ).also { it.start() }

        val window = "7AD05211-9E89-434B-BA33-41F431BE096D"
        val ws = "00FFDFF6-DE4B-46C0-BCB6-61A10760CDFA"
        val ep = "D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity"
        fun snap(rev: Int, sessions: String) =
            """{"frame":{"epoch":"$ep","kind":"snapshot","rev":$rev,"snapshot":{"epoch":"$ep","rev":$rev,"workspaces":[{"id":"$ws","name":"main","tint":"","sessions":[$sessions]}]}},"kind":"catalog.window","window":"$window"}"""

        try {
            rule.waitUntil(5_000) { stream.state.value.status == CatalogStream.Status.Live && stream.state.value.fresh }

            // 1) Удерживаем реальный WatchService.notify ПОСЛЕ сборки Notification/PendingIntent и ДО admit!
            mac.catalogOut!!(snap(10, """{"id":"S1","name":"s1","primary":"P1","lifecycle":"live","status":{"state":"blocked"},"question":{"pane":"P1","ask":{"id":"q1","title":"Old"}}}"""))
            org.junit.Assert.assertTrue("WatchService.notify paused before admit", notifyHeld.await(5, java.util.concurrent.TimeUnit.SECONDS))
            // Пока notify держится, приходит ревизия 11 — вопрос уже снят!
            val rev10 = stream.state.value.revision
            mac.catalogOut!!(snap(11, """{"id":"S1","name":"s1","primary":"P1","lifecycle":"live","status":{"state":"active"}}"""))
            rule.waitUntil(5_000) { stream.state.value.revision > rev10 }
            releaseNotify.countDown()
            // Охрана ревизии отклоняет устаревшую публикацию: в NotificationManager 0 уведомлений!
            assertEquals("superseded WatchService.notify must post 0 notifications", 0, nm.activeNotifications.size)

            // 2) Публикуем свежее уведомление по S1 (q2), затем удерживаем WatchService.settle ПОСЛЕ activeNotifications и ДО admit!
            mac.catalogOut!!(snap(12, """{"id":"S1","name":"s1","primary":"P1","lifecycle":"live","status":{"state":"blocked"},"question":{"pane":"P1","ask":{"id":"q2","title":"Live"}}}"""))
            rule.waitUntil(5_000) { nm.activeNotifications.any { it.notification.extras.getString(dev.agdroid.service.WatchService.EXTRA_SESSION) == "S1" } }
            holdSettleOnce.set(true)
            mac.catalogOut!!(snap(13, """{"id":"S1","name":"s1","primary":"P1","lifecycle":"live","status":{"state":"active"}}"""))
            org.junit.Assert.assertTrue("WatchService.settle paused before admit", settleHeld.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val rev13 = stream.state.value.revision
            // Пока settle(rev13) держится, rev14 снова ждёт S1 (q3)!
            mac.catalogOut!!(snap(14, """{"id":"S1","name":"s1","primary":"P1","lifecycle":"live","status":{"state":"blocked"},"question":{"pane":"P1","ask":{"id":"q3","title":"Again"}}}"""))
            rule.waitUntil(5_000) { stream.state.value.revision > rev13 }
            releaseSettle.countDown()
            // Устаревший settle(rev13) отклонён: уведомление S1 остаётся активным в NotificationManager!
            org.junit.Assert.assertTrue(
                "superseded WatchService.settle must NOT cancel active S1 notification",
                nm.activeNotifications.any { it.notification.extras.getString(dev.agdroid.service.WatchService.EXTRA_SESSION) == "S1" },
            )
        } finally {
            releaseNotify.countDown()
            releaseSettle.countDown()
            watch.stop()
            stream.stop()
            nm.cancelAll()
            mac.close()
        }
    }

    @Test
    fun panelDockFoldUnfoldPreservesMismatchStopAndCatalogMismatchDisposesOffMain() {
        val tab = dev.agdroid.core.Panels.Tab(
            window = "W1",
            name = "Main",
            panel = dev.agdroid.core.CatalogPanel(
                page = "66666666-6666-6666-6666-666666666666",
                title = "Panel",
                height = 200,
                reload = 0,
                error = null,
            ),
        )

        // Часть A: HostKeyMismatch на панели сохраняется при сворачивании/разворачивании дока (0 лишних дозвонов)
        val folded = androidx.compose.runtime.mutableStateOf(false)
        val mismatchDials = java.util.concurrent.atomic.AtomicInteger()
        val mounted = androidx.compose.runtime.mutableStateOf(true)
        val authMode = androidx.compose.runtime.mutableStateOf(false)

        val mac = dev.agdroid.ssh.FakeMac()
        val phone = dev.agdroid.ssh.ecKeyPair().also { mac.allowed += dev.agdroid.ssh.ecOpenSsh(it) }
        val panelAuthHeld = java.util.concurrent.CountDownLatch(1)
        val releasePanelAuth = java.util.concurrent.CountDownLatch(1)
        val panelWorkerExited = java.util.concurrent.CountDownLatch(1)
        mac.beforeAuth = {
            panelAuthHeld.countDown()
            releasePanelAuth.await(15, java.util.concurrent.TimeUnit.SECONDS)
        }

        try {
            rule.setContent {
                AgTheme {
                    if (mounted.value) {
                        if (!authMode.value) {
                            PanelDock(
                                tabs = listOf(tab),
                                shown = tab,
                                named = false,
                                folded = folded.value,
                                live = true,
                                hidden = false,
                                onToggle = { folded.value = !folded.value },
                                onChoose = {},
                                onCommand = null,
                                link = {
                                    dev.agdroid.ssh.PageLink(
                                        connect = {
                                            mismatchDials.incrementAndGet()
                                            throw dev.agdroid.ssh.HostKeyMismatch(UiText.of(R.string.host_key_mismatch, "SHA256:bad"), "SHA256:bad")
                                        },
                                        session = it.window,
                                        claim = dev.agdroid.core.PageAttach.panelArgs(it.window),
                                        expectPage = it.panel.page,
                                    )
                                },
                            )
                        } else {
                            PanelDock(
                                tabs = listOf(tab),
                                shown = tab,
                                named = false,
                                folded = false,
                                live = true,
                                hidden = false,
                                onToggle = {},
                                onChoose = {},
                                onCommand = null,
                                link = {
                                    dev.agdroid.ssh.PageLink(
                                        connect = {
                                            try {
                                                dev.agdroid.ssh.HostConnection.open(
                                                    "127.0.0.1", mac.port, "me",
                                                    dev.agdroid.ssh.HostCheck.Pinned(mac.hostKeyLine),
                                                    dev.agdroid.ssh.HostConnection.Auth.Key(phone),
                                                )
                                            } finally {
                                                panelWorkerExited.countDown()
                                            }
                                        },
                                        session = it.window,
                                        claim = dev.agdroid.core.PageAttach.panelArgs(it.window),
                                        expectPage = it.panel.page,
                                    )
                                },
                            )
                        }
                    }
                }
            }
            rule.waitUntil(5_000) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                mismatchDials.get() == 1 &&
                    rule.onAllNodes(androidx.compose.ui.test.hasText(ctx.getString(R.string.host_key_mismatch, "SHA256:bad"))).fetchSemanticsNodes().isNotEmpty()
            }
            // Сворачиваем и разворачиваем панель: mismatch остаётся без Retry и с 0 дополнительных дозвонов!
            rule.runOnIdle { folded.value = true }
            rule.waitForIdle()
            rule.runOnIdle { folded.value = false }
            rule.waitForIdle()
            rule.onNodeWithText(ctx.getString(R.string.host_key_mismatch, "SHA256:bad")).assertIsDisplayed()
            rule.onNodeWithTag("panel-retry").assertDoesNotExist()
            assertEquals("fold/unfold after mismatch must do 0 extra dials", 1, mismatchDials.get())

            // Часть B: развёрнутая панель держит SSH userauth -> демонтаж PanelDock (как при mismatch каталога)
            // мгновенно возвращает Main (<500 мс), а воркер PageLink выходит пока сервер держит userauth!
            rule.runOnIdle { authMode.value = true }
            rule.waitForIdle()
            org.junit.Assert.assertTrue("panel PageLink entered held server userauth", panelAuthHeld.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val t0 = System.nanoTime()
            rule.runOnIdle { mounted.value = false }
            rule.waitForIdle()
            val disposeMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
            org.junit.Assert.assertTrue("PanelDock disposal must not block Main (${disposeMs}ms)", disposeMs < 500)
            org.junit.Assert.assertTrue("retired PageLink worker must exit while server userauth is STILL held!", panelWorkerExited.await(5, java.util.concurrent.TimeUnit.SECONDS))
        } finally {
            releasePanelAuth.countDown()
            mac.close()
        }
    }

    @Test
    fun watchServiceWatcherRebuildPreservesUnloadedWindowAlertAndClosedWindowSettlesWhileOtherRefused() {
        val w1 = "7AD05211-9E89-434B-BA33-41F431BE096D"
        val w2 = "88888888-9E89-434B-BA33-41F431BE096D"
        val w3 = "99999999-9E89-434B-BA33-41F431BE096D"
        val ws = "00FFDFF6-DE4B-46C0-BCB6-61A10760CDFA"
        val ep = "D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity"
        val activeW1 = """{"frame":{"epoch":"$ep","kind":"snapshot","rev":10,"snapshot":{"epoch":"$ep","rev":10,"workspaces":[{"id":"$ws","name":"main","tint":"","sessions":[{"id":"S1","name":"s1","primary":"P1","lifecycle":"live","status":{"state":"active"}}]}]}},"kind":"catalog.window","window":"$w1"}"""

        val mac = dev.agdroid.ssh.FakeMac().apply {
            windowsReply = """{"kind":"catalog.windows","windows":[{"id":"$w1","name":"Main"},{"id":"$w2","name":"Refused"},{"id":"$w3","name":"Closing"}]}"""
            refusedWindows += w2
            refusedWindows += w3
            windowSnapshotOverride = activeW1
        }
        val phone = dev.agdroid.ssh.ecKeyPair().also { mac.allowed += dev.agdroid.ssh.ecOpenSsh(it) }
        val host = Host("Mac Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true)
        val service = org.robolectric.Robolectric.buildService(dev.agdroid.service.WatchService::class.java).create().get()
        dev.agdroid.service.WatchService.channels(service)
        val nm = service.getSystemService(android.app.NotificationManager::class.java)
        nm.cancelAll()

        // До переименования хоста уведомления S2 (из W2) и S3 (из W3) уже были показаны в Android NotificationManager
        service.notify(host, dev.agdroid.core.AlertRules.Alert("S2", "s2", w2, "q2", "On W2"))
        service.notify(host, dev.agdroid.core.AlertRules.Alert("S3", "s3", w3, "q3", "On W3"))
        assertEquals(2, nm.activeNotifications.size)

        val stream = CatalogStream(
            connect = {
                dev.agdroid.ssh.HostConnection.open(
                    "127.0.0.1", mac.port, "me",
                    dev.agdroid.ssh.HostCheck.Pinned(mac.hostKeyLine),
                    dev.agdroid.ssh.HostConnection.Auth.Key(phone),
                )
            },
            backoffMs = { 20 },
        ).also { it.start() }

        val firstSettleRan = java.util.concurrent.CountDownLatch(1)
        // Новый HostWatch с пустой картой эпизодов (как после переименования хоста в WatchService!)
        val rebuiltWatch = dev.agdroid.ssh.HostWatch(
            connect = {
                dev.agdroid.ssh.HostConnection.open(
                    "127.0.0.1", mac.port, "me",
                    dev.agdroid.ssh.HostCheck.Pinned(mac.hostKeyLine),
                    dev.agdroid.ssh.HostConnection.Auth.Key(phone),
                )
            },
            onAlert = {},
            onAlertGuarded = { a, sid, rev, admit -> service.notify(host, a, sid, rev, admit) },
            onSettledGuarded = { waiting, unloaded, sid, settledRev, admit ->
                service.settle(host, waiting, unloaded, sid, settledRev, admit)
                if (w2 in unloaded) firstSettleRan.countDown()
            },
            assumeAway = true,
            awayEveryMs = 5_000,
            acquire = { stream },
            release = {},
        ).also { it.start() }

        try {
            // 1) W1 загружен, W2 и W3 отказали: первый settle пересобранного watcher НЕ стирает живые уведомления W2/W3!
            org.junit.Assert.assertTrue("rebuilt watcher ran first settlement pass", firstSettleRan.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val activeAfterRebuild = nm.activeNotifications.mapNotNull { it.notification.extras.getString(dev.agdroid.service.WatchService.EXTRA_SESSION) }.toSet()
            assertEquals("unloaded/refused W2 and W3 alerts must survive watcher rebuild", setOf("S2", "S3"), activeAfterRebuild)

            // 2) Окно W3 закрывается (исчезает из catalog.windows), ПОКА W2 всё ещё в отказе ->
            //    уведомление S3 из закрытого W3 снимается немедленно, а S2 из отказавшего W2 остаётся!
            mac.catalogOut!!("""{"kind":"catalog.windows","windows":[{"id":"$w1","name":"Main"},{"id":"$w2","name":"Refused"}]}""")
            rule.waitUntil(5_000) {
                val active = nm.activeNotifications.mapNotNull { it.notification.extras.getString(dev.agdroid.service.WatchService.EXTRA_SESSION) }.toSet()
                active == setOf("S2")
            }
            val activeFinal = nm.activeNotifications.mapNotNull { it.notification.extras.getString(dev.agdroid.service.WatchService.EXTRA_SESSION) }.toSet()
            assertEquals("closed W3 alert cancelled immediately while refused W2 alert stays active", setOf("S2"), activeFinal)
        } finally {
            rebuiltWatch.stop()
            stream.stop()
            nm.cancelAll()
            mac.close()
        }
    }

    @Test
    fun watchServiceRefreshCancelsConfirmedSettledAlertEvenWhenWindowBecomesRefused() {
        val w1 = "7AD05211-9E89-434B-BA33-41F431BE096D"
        val ws = "00FFDFF6-DE4B-46C0-BCB6-61A10760CDFA"
        val ep = "D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity"
        fun snapW1(rev: Int, sessions: String) =
            """{"frame":{"epoch":"$ep","kind":"snapshot","rev":$rev,"snapshot":{"epoch":"$ep","rev":$rev,"workspaces":[{"id":"$ws","name":"main","tint":"","sessions":[$sessions]}]}},"kind":"catalog.window","window":"$w1"}"""

        val mac = dev.agdroid.ssh.FakeMac().apply {
            windowSnapshotOverride = snapW1(
                10,
                """{"id":"S2","name":"s2","primary":"P2","lifecycle":"live","status":{"state":"blocked"},"question":{"pane":"P2","ask":{"id":"q2","title":"Answered soon"}}},""" +
                    """{"id":"S4","name":"s4","primary":"P4","lifecycle":"live","status":{"state":"blocked"},"question":{"pane":"P4","ask":{"id":"q4","title":"Still waiting"}}}""",
            )
        }
        val phone = dev.agdroid.ssh.ecKeyPair().also { mac.allowed += dev.agdroid.ssh.ecOpenSsh(it) }
        val host = Host("Mac Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true)
        val service = org.robolectric.Robolectric.buildService(dev.agdroid.service.WatchService::class.java).create().get()
        dev.agdroid.service.WatchService.channels(service)
        val nm = service.getSystemService(android.app.NotificationManager::class.java)
        nm.cancelAll()

        val stream = CatalogStream(
            connect = {
                dev.agdroid.ssh.HostConnection.open(
                    "127.0.0.1", mac.port, "me",
                    dev.agdroid.ssh.HostCheck.Pinned(mac.hostKeyLine),
                    dev.agdroid.ssh.HostConnection.Auth.Key(phone),
                )
            },
            backoffMs = { 20 },
        ).also { it.start() }

        val uHeld = java.util.concurrent.CountDownLatch(1)
        val releaseU = java.util.concurrent.CountDownLatch(1)
        val watch = dev.agdroid.ssh.HostWatch(
            connect = {
                dev.agdroid.ssh.HostConnection.open(
                    "127.0.0.1", mac.port, "me",
                    dev.agdroid.ssh.HostCheck.Pinned(mac.hostKeyLine),
                    dev.agdroid.ssh.HostConnection.Auth.Key(phone),
                )
            },
            onAlert = {},
            onAlertGuarded = { a, sid, rev, admit ->
                if (a.sessionId == "U") {
                    uHeld.countDown()
                    org.junit.Assert.assertTrue(releaseU.await(5, java.util.concurrent.TimeUnit.SECONDS))
                }
                service.notify(host, a, sid, rev, admit)
            },
            onSettledGuarded = { waiting, unloaded, sid, settledRev, admit ->
                service.settle(host, waiting, unloaded, sid, settledRev, admit)
            },
            assumeAway = true,
            awayEveryMs = 5_000,
            acquire = { stream },
            release = {},
        ).also { it.start() }

        try {
            // 1) Обе сессии S2 и S4 получают уведомления с EXTRA_REV ревизии публикации
            rule.waitUntil(5_000) {
                nm.activeNotifications.mapNotNull { it.notification.extras.getString(dev.agdroid.service.WatchService.EXTRA_SESSION) }.toSet() == setOf("S2", "S4")
            }
            val attempt1 = stream.state.value.attemptId

            // 2) Блокируем коллектор на U, затем S2 отвечает на вопрос (settledRev["S2"] записан!),
            //    и ДО того как watcher увидел этот снимок, Refresh выгружает W1 и W1 получает отказ (refused)!
            mac.catalogOut!!(snapW1(
                11,
                """{"id":"S2","name":"s2","primary":"P2","lifecycle":"live","status":{"state":"blocked"},"question":{"pane":"P2","ask":{"id":"q2","title":"Answered soon"}}},""" +
                    """{"id":"S4","name":"s4","primary":"P4","lifecycle":"live","status":{"state":"blocked"},"question":{"pane":"P4","ask":{"id":"q4","title":"Still waiting"}}},""" +
                    """{"id":"U","name":"u","primary":"PU","lifecycle":"live","status":{"state":"blocked"},"question":{"pane":"PU","ask":{"id":"qu","title":"Hold"}}}""",
            ))
            org.junit.Assert.assertTrue("collector held on U", uHeld.await(5, java.util.concurrent.TimeUnit.SECONDS))

            mac.catalogOut!!(snapW1(
                12,
                """{"id":"S2","name":"s2","primary":"P2","lifecycle":"live","status":{"state":"active"}},""" +
                    """{"id":"S4","name":"s4","primary":"P4","lifecycle":"live","status":{"state":"blocked"},"question":{"pane":"P4","ask":{"id":"q4","title":"Still waiting"}}}""",
            ))
            rule.waitUntil(5_000) { stream.state.value.settledRev["S2"] != null }

            mac.refusedWindows += w1
            stream.retryNow()
            rule.waitUntil(5_000) {
                stream.state.value.attemptId > attempt1 && stream.state.value.refused.any { it.first.id == w1 }
            }

            // 3) Отпускаем коллектор: подтверждённо завершённая S2 СНИМАЕТСЯ несмотря на отказ W1,
            //    а всё ещё ждущая S4 (у которой нет settledRev > postedRev) ОСТАЁТСЯ!
            releaseU.countDown()
            rule.waitUntil(5_000) {
                val active = nm.activeNotifications.mapNotNull { it.notification.extras.getString(dev.agdroid.service.WatchService.EXTRA_SESSION) }.toSet()
                active == setOf("S4")
            }
            val activeFinal = nm.activeNotifications.mapNotNull { it.notification.extras.getString(dev.agdroid.service.WatchService.EXTRA_SESSION) }.toSet()
            assertEquals("confirmed-settled S2 cancelled despite refused W1, unsettled S4 preserved", setOf("S4"), activeFinal)
        } finally {
            releaseU.countDown()
            watch.stop()
            stream.stop()
            nm.cancelAll()
            mac.close()
        }
    }

    @Test
    fun watchServiceReplacementCatalogCancelsHigherRevAlertFromPriorCatalogAfterConfirmedSettlement() {
        val w1 = "7AD05211-9E89-434B-BA33-41F431BE096D"
        val ws = "00FFDFF6-DE4B-46C0-BCB6-61A10760CDFA"
        val ep = "D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity"
        fun snapW1(rev: Int, sessions: String) =
            """{"frame":{"epoch":"$ep","kind":"snapshot","rev":$rev,"snapshot":{"epoch":"$ep","rev":$rev,"workspaces":[{"id":"$ws","name":"main","tint":"","sessions":[$sessions]}]}},"kind":"catalog.window","window":"$w1"}"""

        val mac = dev.agdroid.ssh.FakeMac().apply {
            windowSnapshotOverride = snapW1(
                10,
                """{"id":"S2","name":"s2","primary":"P2","lifecycle":"live","status":{"state":"blocked"},"question":{"pane":"P2","ask":{"id":"q2","title":"Answered"}}},""" +
                    """{"id":"S4","name":"s4","primary":"P4","lifecycle":"live","status":{"state":"blocked"},"question":{"pane":"P4","ask":{"id":"q4","title":"Still waiting"}}}""",
            )
        }
        val phone = dev.agdroid.ssh.ecKeyPair().also { mac.allowed += dev.agdroid.ssh.ecOpenSsh(it) }
        val host = Host("Mac Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true)
        val service = org.robolectric.Robolectric.buildService(dev.agdroid.service.WatchService::class.java).create().get()
        dev.agdroid.service.WatchService.channels(service)
        val nm = service.getSystemService(android.app.NotificationManager::class.java)
        nm.cancelAll()

        // Предыдущий экземпляр CatalogStream (до перезапуска службы) опубликовал S2 и S4 на высокой ревизии 100!
        service.notify(host, dev.agdroid.core.AlertRules.Alert("S2", "s2", w1, "q2", "Old high rev"), streamId = "old-stream", revision = 100L)
        service.notify(host, dev.agdroid.core.AlertRules.Alert("S4", "s4", w1, "q4", "Old high rev"), streamId = "old-stream", revision = 100L)
        assertEquals(2, nm.activeNotifications.size)

        // Запускается НОВЫЙ экземпляр CatalogStream (счётчик ревизий начинается с 1 < 100!)
        val replacement = CatalogStream(
            connect = {
                dev.agdroid.ssh.HostConnection.open(
                    "127.0.0.1", mac.port, "me",
                    dev.agdroid.ssh.HostCheck.Pinned(mac.hostKeyLine),
                    dev.agdroid.ssh.HostConnection.Auth.Key(phone),
                )
            },
            backoffMs = { 20 },
        ).also { it.start() }

        val uHeld = java.util.concurrent.CountDownLatch(1)
        val releaseU = java.util.concurrent.CountDownLatch(1)
        val watch = dev.agdroid.ssh.HostWatch(
            connect = {
                dev.agdroid.ssh.HostConnection.open(
                    "127.0.0.1", mac.port, "me",
                    dev.agdroid.ssh.HostCheck.Pinned(mac.hostKeyLine),
                    dev.agdroid.ssh.HostConnection.Auth.Key(phone),
                )
            },
            onAlert = {},
            onAlertGuarded = { a, sid, rev, admit ->
                if (a.sessionId == "U") {
                    uHeld.countDown()
                    org.junit.Assert.assertTrue(releaseU.await(5, java.util.concurrent.TimeUnit.SECONDS))
                }
                // Не перезаписываем S2/S4, чтобы оба уведомления сохранили postedRev=100 от old-stream!
                if (a.sessionId == "U") service.notify(host, a, sid, rev, admit) else admit {}
            },
            onSettledGuarded = { waiting, unloaded, sid, settledRev, admit ->
                service.settle(host, waiting, unloaded, sid, settledRev, admit)
            },
            assumeAway = true,
            awayEveryMs = 5_000,
            acquire = { replacement },
            release = {},
        ).also { it.start() }

        try {
            rule.waitUntil(5_000) { replacement.state.value.status == CatalogStream.Status.Live && !replacement.state.value.loading }
            val attempt1 = replacement.state.value.attemptId
            mac.catalogOut!!(snapW1(
                11,
                """{"id":"S2","name":"s2","primary":"P2","lifecycle":"live","status":{"state":"blocked"},"question":{"pane":"P2","ask":{"id":"q2","title":"Answered"}}},""" +
                    """{"id":"S4","name":"s4","primary":"P4","lifecycle":"live","status":{"state":"blocked"},"question":{"pane":"P4","ask":{"id":"q4","title":"Still waiting"}}},""" +
                    """{"id":"U","name":"u","primary":"PU","lifecycle":"live","status":{"state":"blocked"},"question":{"pane":"PU","ask":{"id":"qu","title":"Hold"}}}""",
            ))
            org.junit.Assert.assertTrue("collector held on U", uHeld.await(5, java.util.concurrent.TimeUnit.SECONDS))

            // Новый поток подтверждает снятие S2 на низкой ревизии (< 100), затем Refresh делает W1 refused!
            mac.catalogOut!!(snapW1(
                12,
                """{"id":"S2","name":"s2","primary":"P2","lifecycle":"live","status":{"state":"active"}},""" +
                    """{"id":"S4","name":"s4","primary":"P4","lifecycle":"live","status":{"state":"blocked"},"question":{"pane":"P4","ask":{"id":"q4","title":"Still waiting"}}}""",
            ))
            rule.waitUntil(5_000) { (replacement.state.value.settledRev["S2"] ?: 0L) in 1L..99L }

            mac.refusedWindows += w1
            replacement.retryNow()
            rule.waitUntil(5_000) {
                replacement.state.value.attemptId > attempt1 && replacement.state.value.refused.any { it.first.id == w1 }
            }

            // Отпускаем коллектор: старое уведомление S2 (old-stream, rev=100) СНИМАЕТСЯ, а S4 остаётся!
            releaseU.countDown()
            rule.waitUntil(5_000) {
                val active = nm.activeNotifications.mapNotNull { it.notification.extras.getString(dev.agdroid.service.WatchService.EXTRA_SESSION) }.toSet()
                active == setOf("S4")
            }
            val activeFinal = nm.activeNotifications.mapNotNull { it.notification.extras.getString(dev.agdroid.service.WatchService.EXTRA_SESSION) }.toSet()
            assertEquals("replacement catalog cancelled old-stream rev=100 settled alert while keeping unsettled S4", setOf("S4"), activeFinal)
        } finally {
            releaseU.countDown()
            watch.stop()
            replacement.stop()
            nm.cancelAll()
            mac.close()
        }
    }
}
