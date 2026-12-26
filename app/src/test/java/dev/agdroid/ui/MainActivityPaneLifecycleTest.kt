package dev.agdroid.ui

import android.app.KeyguardManager
import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.agdroid.core.LockRule
import dev.agdroid.hosts.Host
import dev.agdroid.hosts.HostStore
import dev.agdroid.service.Watching
import dev.agdroid.ssh.CatalogHub
import dev.agdroid.ssh.CatalogStream
import dev.agdroid.ssh.FakeMac
import dev.agdroid.ssh.HostLogin
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Настоящий [MainActivity] против [FakeMac]: порядок `onStart`/`onResume`/`onStop` с [AppLock],
 * задержка ухода (leave before reclaim), снятие `Watching.session` и сохранность ссылки `WatchService` в [CatalogHub].
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "en")
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
class MainActivityPaneLifecycleTest {
    @get:Rule val rule = createEmptyComposeRule()
    private val ctx = ApplicationProvider.getApplicationContext<Context>()

    @Before fun prepare() {
        shadowOf(ctx.getSystemService(KeyguardManager::class.java)).setIsDeviceSecure(true)
        AppLock.setEnabled(ctx, true)
        Welcome.done(ctx)
    }

    @After fun tearDown() {
        AppLock.locked.value = false
        AppLock.clock = { android.os.SystemClock.elapsedRealtime() }
        AppLock.setEnabled(ctx, false)
        Watching.session = null
    }

    @Test fun mainActivitySerializesLeaveLockThresholdAndKeepsWatchServiceCatalogRef() {
        var now = 5_000L
        AppLock.clock = { now }
        FakeMac().use { mac ->
            val closeEntered = CountDownLatch(1)
            val allowClose = CountDownLatch(1)
            val holdFirstClose = java.util.concurrent.atomic.AtomicBoolean(true)
            mac.onPresence = { cmd ->
                if (cmd.contains("--close") && holdFirstClose.compareAndSet(true, false)) {
                    closeEntered.countDown()
                    allowClose.await(5, TimeUnit.SECONDS)
                }
            }
            loggedInTo(mac) {
                val host = Host("Mac Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true)
                HostStore(ctx).save(host)
                // имитируем независимую ссылку WatchService в CatalogHub
                val serviceStream = CatalogHub.shared.acquire(host.streamKey) { HostLogin.open(host) }
                try {
                    rule.waitUntil(10_000) { serviceStream.state.value.fresh }
                    ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                        // холодный запуск с включённым замком: экран заблокирован
                        rule.onNodeWithTag("app-lock").assertIsDisplayed()
                        AppLock.locked.value = false
                        // список сессий открылся (единственный хост), открываем сессию из фикстуры
                        rule.waitUntil(10_000) { rule.onAllNodes(hasText("Refactor release scripts", substring = true)).fetchSemanticsNodes().isNotEmpty() }
                        rule.onNodeWithText("Refactor release scripts", substring = true).performClick()

                        // терминал открылся и захватил панель
                        rule.waitUntil(10_000) { mac.attaches.size == 1 && Watching.session != null }
                        val watchedId = Watching.session!!
                        val v1 = Regex("--viewer '\\\\''([^']+)'").find(mac.presences.last())!!.groupValues[1]

                        // 1. Home (ON_STOP) с задержанным --close → немедленный возврат (< 60 с) ждёт завершения ухода
                        scenario.moveToState(Lifecycle.State.CREATED)
                        assertNull("Watching должен сброситься на ON_STOP", Watching.session)
                        assertTrue(closeEntered.await(5, TimeUnit.SECONDS))

                        now += 15_000L // меньше 60 с
                        scenario.moveToState(Lifecycle.State.RESUMED)
                        assertFalse(AppLock.locked.value)
                        assertEquals("пока --close не завершился, второго attach нет", 1, mac.attaches.size)

                        // отпускаем --close → reclaim стартует со свежим viewer и reclaim nonce
                        allowClose.countDown()
                        rule.waitUntil(10_000) { mac.attaches.size == 2 }
                        assertTrue(mac.attaches[1].contains("ZMX_MANAGED_RECLAIM="))
                        assertFalse(mac.attaches[1].contains("ZMX_MANAGED_CLAIM"))
                        val v2 = Regex("--viewer '\\\\''([^']+)'").find(mac.presences.last { !it.contains("--close") })!!.groupValues[1]
                        assertTrue("свежий viewer после возврата: $v1 != $v2", v1 != v2)
                        assertEquals(watchedId, Watching.session)

                        // 2. Уход и возврат после >= 60 с → замок встаёт ДО ON_START, за замком нет claim/attach
                        scenario.moveToState(Lifecycle.State.CREATED)
                        assertNull(Watching.session)
                        now += LockRule.AWAY_MS
                        scenario.moveToState(Lifecycle.State.RESUMED)
                        assertTrue(AppLock.locked.value)
                        assertNull(Watching.session)
                        rule.onNodeWithTag("app-lock").assertIsDisplayed()
                        assertEquals("под замком не должно быть attach", 2, mac.attaches.size)

                        // ссылка WatchService в CatalogHub не пострадала от ON_STOP и замка
                        assertEquals(CatalogStream.Status.Live, serviceStream.state.value.status)

                        // 3. Разблокировка → панель возвращается с третьим attach (reclaim) и Watching
                        AppLock.locked.value = false
                        rule.waitUntil(10_000) { mac.attaches.size == 3 && Watching.session == watchedId }
                        assertTrue(mac.attaches[2].contains("ZMX_MANAGED_RECLAIM="))
                    }
                } finally {
                    CatalogHub.shared.release(host.streamKey, serviceStream)
                }
            }
        }
    }
}
