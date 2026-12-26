package dev.agdroid.ui

import android.app.KeyguardManager
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.agdroid.core.CatalogEndpoint
import dev.agdroid.core.CatalogPane
import dev.agdroid.core.ComposeDrafts
import dev.agdroid.core.LockRule
import dev.agdroid.hosts.Host
import dev.agdroid.hosts.HostStore
import dev.agdroid.service.Watching
import dev.agdroid.ssh.FakeMac
import dev.agdroid.ssh.HostCheck
import dev.agdroid.ssh.HostConnection
import dev.agdroid.ssh.PaneController
import dev.agdroid.ssh.PresentStream
import dev.agdroid.ssh.ecKeyPair
import dev.agdroid.ssh.ecOpenSsh
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * UI-тесты (Robolectric): порог замка 60 с, отмена и разблокировка, `Watching.session`, отмена отложенного Enter
 * и автоповтора на `Live -> Live` regain, инертные страницы на `TakenBack` и `NEEDS_UPDATE` с копированием черновика.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "en")
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
class PaneLifecycleUiTest {
    @get:Rule val rule = createComposeRule()
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val paneId = "11111111-1111-1111-1111-111111111111"
    private val pageId = "6AC1F12D-6865-4A48-9E7D-51A055FFBBC1"
    private val pane = CatalogPane(
        paneId, "agterm-11111111111111111111111111111111",
        CatalogEndpoint("/Applications/agterm.app/Contents/MacOS/zmx", "/Users/me/zmx"),
    )

    @After fun resetGlobals() {
        AppLock.locked.value = false
        AppLock.clock = { android.os.SystemClock.elapsedRealtime() }
        AppLock.setEnabled(ctx, false)
        Watching.session = null
    }

    private class TestOwner : LifecycleOwner {
        val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
    }

    private fun openStreamAndController(
        mac: FakeMac,
        phone: java.security.KeyPair,
        initiallyPaused: Boolean = false,
        viewerSeq: AtomicInteger = AtomicInteger(0),
    ): Pair<PaneController, PresentStream> {
        val connect = {
            HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
        }
        val stream = PresentStream(connect, "SESSION-1", paneId, backoffMs = { 50 })
        val controller = PaneController(
            connect = connect,
            pane = pane,
            agent = false,
            openDeadlineMs = 5_000,
            redrawDelayMs = 80,
            backoffMs = { 50 },
            stream = stream,
            initiallyPaused = initiallyPaused,
            viewerFactory = { "v-${viewerSeq.incrementAndGet()}" },
        )
        return controller to stream
    }

    private fun waitIdle(timeoutMs: Long = 5_000, cond: () -> Boolean) {
        rule.waitUntil(timeoutMs) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            cond()
        }
    }

    @Test fun lockThresholdBeforeAfter60sCancelThenUnlockAndWatchingSuppression() {
        shadowOf(ctx.getSystemService(KeyguardManager::class.java)).setIsDeviceSecure(true)
        AppLock.setEnabled(ctx, true)
        var now = 10_000L
        AppLock.clock = { now }
        AppLock.stopped() // имитируем уже разблокированное приложение

        FakeMac().use { mac ->
            val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
            val (controller, stream) = openStreamAndController(mac, phone)
            val owner = TestOwner()
            rule.runOnUiThread { owner.registry.currentState = Lifecycle.State.RESUMED }

            rule.setContent {
                CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                    MaterialTheme(colorScheme = darkColorScheme()) {
                        TerminalScreen("work", controller, subtitle = "Mac", stream = stream, draftSession = "SESSION-1")
                    }
                }
            }
            waitIdle { controller.state.value == PaneController.Phase.Live }
            assertEquals("SESSION-1", Watching.session)
            assertEquals("v-1", controller.currentViewer)

            // 1. Уход в фон (ON_STOP): Watching сразу снят, панель отпущена
            AppLock.stopped()
            rule.runOnUiThread { owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE); owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_STOP) }
            assertNull(Watching.session)
            assertTrue(controller.awaitLifecycleIdle(5_000))
            assertNull(controller.currentViewer)

            // 2. Возврат через 30 с (< 60 с): замок не встаёт, панель возвращается с новым viewer и Watching
            now += 30_000L
            assertFalse(AppLock.started(ctx))
            rule.runOnUiThread { owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_START); owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME) }
            waitIdle { controller.state.value == PaneController.Phase.Live && controller.currentViewer == "v-2" }
            assertEquals("SESSION-1", Watching.session)
            assertEquals(2, mac.attaches.size)
            assertTrue(mac.attaches[1].contains("ZMX_MANAGED_RECLAIM="))
            assertFalse(mac.attaches[1].contains("ZMX_MANAGED_CLAIM"))

            // 3. Уход и возврат через 60 с (>= 60 с): замок встаёт ДО ON_START, нет claim/attach за замком
            AppLock.stopped()
            rule.runOnUiThread { owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE); owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_STOP) }
            assertNull(Watching.session)
            assertTrue(controller.awaitLifecycleIdle(5_000))

            now += LockRule.AWAY_MS
            assertTrue(AppLock.started(ctx))
            assertTrue(AppLock.locked.value)
            rule.runOnUiThread { owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_START); owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME) }
            rule.waitForIdle()
            assertTrue(controller.awaitLifecycleIdle(5_000))
            assertNull(Watching.session)
            assertEquals("под замком не должно быть attach", 2, mac.attaches.size)
            assertNull(controller.currentViewer)

            // 4. Отмена биометрии (pause -> resume, замок остался true): всё ещё нет attach
            rule.runOnUiThread { owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE); owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME) }
            rule.waitForIdle()
            assertTrue(controller.awaitLifecycleIdle(5_000))
            assertEquals(2, mac.attaches.size)
            assertNull(Watching.session)

            // 5. Разблокировали: панель возвращается со свежим viewer-3 и восстанавливает Watching
            AppLock.locked.value = false
            waitIdle { controller.state.value == PaneController.Phase.Live && controller.currentViewer == "v-3" }
            assertEquals("SESSION-1", Watching.session)
            assertEquals(3, mac.attaches.size)
            assertTrue(mac.attaches[2].contains("ZMX_MANAGED_RECLAIM="))
        }
    }

    @Test fun liveToLiveRegainDropsDelayedComposeReturnAndStopsKeyRepeat() {
        FakeMac().use { mac ->
            val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
            val (controller, stream) = openStreamAndController(mac, phone)
            val owner = TestOwner()
            rule.runOnUiThread { owner.registry.currentState = Lifecycle.State.RESUMED }

            rule.setContent {
                CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                    MaterialTheme(colorScheme = darkColorScheme()) {
                        TerminalScreen("work", controller, subtitle = "Mac", stream = stream, draftSession = "SESSION-1")
                    }
                }
            }
            waitIdle { controller.state.value == PaneController.Phase.Live }
            mac.awaitPresent { it.contains("lead.report") && it.contains(paneId) }

            // отправляем текст из Compose: вставка ушла сразу, Enter отложен на 300 мс
            rule.onNodeWithContentDescription("Text").performClick()
            rule.onNodeWithTag("compose-field").performTextInput("hi")
            rule.mainClock.autoAdvance = false
            rule.onNodeWithTag("compose-send").performClick()
            rule.mainClock.advanceTimeByFrame()
            // дожидаемся байтов вставки ("hi") на маке
            val pasted = StringBuilder()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!pasted.contains("hi") && System.nanoTime() < deadline) {
                mac.attachInput.poll(50, TimeUnit.MILLISECONDS)?.let { pasted.append(it.toChar()) }
            }
            assertTrue("вставка дошла: $pasted", pasted.contains("hi"))

            // до срабатывания 300 мс приходит Live -> Live regain с большей generation
            mac.attachSendRole!!("leader", 7)
            val regainEnd = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (controller.regainCount.value < 1 && System.nanoTime() < regainEnd) {
                rule.runOnUiThread { org.robolectric.shadows.ShadowLooper.idleMainLooper() }
                Thread.sleep(10)
            }
            assertEquals(1, controller.regainCount.value)

            // прокручиваем часы Compose past 300 ms — отложенный Return НЕ уходит
            rule.mainClock.advanceTimeBy(600)
            assertEquals(null, mac.attachInput.poll(150, TimeUnit.MILLISECONDS))

            // удерживаем стрелку вверх и проверяем, что regain останавливает повтор
            rule.mainClock.autoAdvance = false
            rule.onNodeWithContentDescription("Up").performTouchInput { down(center) }
            rule.mainClock.advanceTimeBy(50)
            // первый тик пришёл
            assertTrue("первый тик стрелки", mac.attachInput.poll(2, TimeUnit.SECONDS) != null)
            while (mac.attachInput.poll() != null) {}
            // regain до повтора 400 мс
            mac.attachSendRole!!("leader", 12)
            val regain2End = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (controller.regainCount.value < 2 && System.nanoTime() < regain2End) {
                rule.runOnUiThread { org.robolectric.shadows.ShadowLooper.idleMainLooper() }
                Thread.sleep(10)
            }
            rule.mainClock.advanceTimeByFrame()
            rule.mainClock.advanceTimeBy(1000)
            assertEquals(null, mac.attachInput.poll(150, TimeUnit.MILLISECONDS))
            rule.onNodeWithContentDescription("Up").performTouchInput { up() }
        }
    }

    @Test fun takenBackKeepsPageInertWithoutDestroyingIt() {
        FakeMac().use { mac ->
            val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
            val (controller, stream) = openStreamAndController(mac, phone)
            val owner = TestOwner()
            rule.runOnUiThread { owner.registry.currentState = Lifecycle.State.RESUMED }

            rule.setContent {
                CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                    MaterialTheme(colorScheme = darkColorScheme()) {
                        TerminalScreen("work", controller, subtitle = "Mac", stream = stream, draftSession = "SESSION-1")
                    }
                }
            }
            waitIdle { controller.state.value == PaneController.Phase.Live }
            mac.awaitPresent { it.contains("lead.report") && it.contains(paneId) }

            mac.presentOut!!("""{"gen":7,"kind":"page.request","rev":11,"page":{"page":"$pageId","offer":9,"token":"T","identity":"example.com","javascript":false,"navigation":false,"pane":"$paneId","source":{"url":{"_0":"https://example.com/"}}}}""")
            waitIdle { rule.onAllNodes(hasTestTag("pane-page")).fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithTag("page-inert").assertDoesNotExist()

            // мак перехватывает панель: страница остаётся, но инертна и кнопки выключены
            mac.attachSendRole!!("follower", 3)
            waitIdle { controller.state.value == PaneController.Phase.TakenBack }
            rule.onNodeWithTag("pane-page").assertExists()
            rule.onNodeWithTag("page-inert").assertExists()
            rule.onNodeWithTag("page-close").assertIsNotEnabled()
            rule.onNodeWithText("Take back").assertIsDisplayed()
        }
    }

    @Test fun needsUpdateShowsMessageClosesComposeAndCopiesDraft() {
        FakeMac().use { mac ->
            mac.presentHello = """{"gen":7,"hello":{"kinds":["lead.report"],"mode":"mirror","version":1},"kind":"hello","rev":0}"""
            val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
            val (controller, stream) = openStreamAndController(mac, phone)
            val drafts = ComposeDrafts()
            drafts.keep(paneId, "SESSION-1", "unsent command")
            val owner = TestOwner()
            rule.runOnUiThread { owner.registry.currentState = Lifecycle.State.RESUMED }

            rule.setContent {
                CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                    MaterialTheme(colorScheme = darkColorScheme()) {
                        TerminalScreen("work", controller, subtitle = "Mac", stream = stream,
                            drafts = drafts, draftPane = paneId, draftSession = "SESSION-1")
                    }
                }
            }
            rule.waitUntil(5_000) { controller.state.value == PaneController.Phase.NeedsUpdate }
            assertTrue("без attach до согласия asks.only", mac.attaches.isEmpty())
            rule.onNodeWithTag("phase").assertIsDisplayed()
            rule.onNodeWithText("Update agterm on the host to use this session from the phone").assertIsDisplayed()
            rule.onNodeWithTag("copy-draft").performClick()
            rule.onNodeWithText("Copied").assertIsDisplayed()
            val clip = ctx.getSystemService(ClipboardManager::class.java).primaryClip!!.getItemAt(0).text.toString()
            assertEquals("unsent command", clip)
        }
    }

    @Test fun keyRepeatStopsWhenInputEpochChangesInChrome() {
        var epoch by mutableStateOf(0)
        val keys = mutableListOf<TerminalKey>()
        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                TerminalChrome("t", PaneController.Phase.Live, ctrl = false, onTakeBack = {}, onKey = { keys += it },
                    onCtrl = {}, inputEpoch = epoch) { Box(it.testTag("term")) }
            }
        }
        rule.mainClock.autoAdvance = false
        rule.onNodeWithContentDescription("Up").performTouchInput { down(center) }
        rule.mainClock.advanceTimeBy(500)
        val before = keys.size
        assertTrue("ожидали автоповтор: $before", before >= 2)
        rule.runOnUiThread { epoch++ }
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeByFrame()
        val afterEpoch = keys.size
        rule.mainClock.advanceTimeBy(500)
        assertEquals("после смены inputEpoch автоповтор должен остановиться", afterEpoch, keys.size)
        rule.onNodeWithContentDescription("Up").performTouchInput { up() }
    }
}
