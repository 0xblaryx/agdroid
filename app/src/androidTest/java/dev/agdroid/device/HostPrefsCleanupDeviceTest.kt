package dev.agdroid.device

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.agdroid.core.AlertRules
import dev.agdroid.core.CatalogPane
import dev.agdroid.core.CatalogSession
import dev.agdroid.core.CatalogSnapshot
import dev.agdroid.core.CatalogWorkspace
import dev.agdroid.core.MacFeed
import dev.agdroid.core.SessionList
import dev.agdroid.core.UiText
import dev.agdroid.core.WindowFoldState
import dev.agdroid.hosts.Folds
import dev.agdroid.hosts.Host
import dev.agdroid.hosts.HostStore
import dev.agdroid.hosts.LastSeen
import dev.agdroid.hosts.PanelPrefs
import dev.agdroid.service.WatchService
import dev.agdroid.ssh.CatalogStream
import dev.agdroid.ui.SessionsScreen
import dev.agdroid.ui.windowFold
import dev.agdroid.ui.workspaceFold
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Проверка на настоящем устройстве с реальными SharedPreferences, NotificationManager и SessionsScreen:
 * 1) миграция старых свёрток по имени, независимость дублирующихся названий, переименование, перезапуск,
 *    сохранение свёртки через неполное переподключение и дельту Undo и чистка только по целому снимку;
 * 2) удаление одного из двух хостов при выключенной WatchService снимает его активные уведомления и стирает
 *    все его настройки, сохраняя цель PendingIntent и настройки второго хоста; пересопряжение legacy -> presence
 *    и повторное добавление не оставляют сиротских ключей и не воскрешают старое состояние.
 */
@RunWith(AndroidJUnit4::class)
class HostPrefsCleanupDeviceTest {
    @get:Rule val rule = createComposeRule()

    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx: Context = inst.targetContext
    private val nm = ctx.getSystemService(NotificationManager::class.java)
    private val store = HostStore(ctx)
    private val pane = listOf(CatalogPane("P", "agterm-1"))

    private val hostA = Host(
        name = "Studio Test",
        address = "studio-w16d.example.ts.net",
        port = 22,
        user = "me",
        hostKey = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIExampleDeviceKeyA",
        kind = "mac",
        presence = true,
    )
    private val hostB = Host(
        name = "Air Test",
        address = "air-w16d.example.ts.net",
        port = 22,
        user = "me",
        hostKey = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIExampleDeviceKeyB",
        kind = "mac",
        presence = true,
    )

    private var watchWasEnabled = false
    private var grantedNotifications = false

    @Before fun setUp() {
        watchWasEnabled = WatchService.enabled(ctx)
        if (Build.VERSION.SDK_INT >= 33 &&
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            inst.uiAutomation.grantRuntimePermission(ctx.packageName, Manifest.permission.POST_NOTIFICATIONS)
            grantedNotifications = true
        }
        // Не трогаем настоящие сопряжённые хосты устройства — очищаем только синтетические тестовые.
        cleanupSyntheticHosts()
    }

    @After fun tearDown() {
        cleanupSyntheticHosts()
        if (WatchService.enabled(ctx) != watchWasEnabled) {
            WatchService.setEnabled(ctx, watchWasEnabled)
        }
        if (grantedNotifications && Build.VERSION.SDK_INT >= 33) {
            inst.uiAutomation.revokeRuntimePermission(ctx.packageName, Manifest.permission.POST_NOTIFICATIONS)
            grantedNotifications = false
        }
    }

    private fun cleanupSyntheticHosts() {
        for (h in listOf(hostA, hostA.copy(presence = false), hostA.copy(address = "Studio-W16D.Example.ts.net", presence = false), hostB)) {
            store.remove(h)
            Folds.clear(ctx, h)
            LastSeen.clear(ctx, h)
            PanelPrefs.clear(ctx, h)
            WatchService.clearNotifications(ctx, h)
        }
    }

    private fun session(id: String, name: String) = CatalogSession(id = id, name = name, panes = pane)

    private fun liveState(
        windows: List<Pair<MacFeed.Window, CatalogSnapshot>>,
        fresh: Boolean = true,
        loading: Boolean = false,
        refused: List<Pair<MacFeed.Window, UiText>> = emptyList(),
        status: CatalogStream.Status = CatalogStream.Status.Live,
        wholeGen: Long = 1L,
        foldWindows: Map<String, WindowFoldState> =
            if (status == CatalogStream.Status.Live && fresh && wholeGen > 0)
                windows.associate { (w, s) -> w.id to WindowFoldState.fromSnapshot(wholeGen, s.workspaces) }
            else emptyMap(),
    ) = CatalogStream.State(
        status = status,
        rows = SessionList.build(windows),
        fresh = fresh,
        windows = windows,
        refused = refused,
        loading = loading,
        foldWindows = foldWindows,
    )

    private fun waitUntil(timeoutMs: Long = 5_000, predicate: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (predicate()) return
            Thread.sleep(50)
        }
        assertTrue("Condition not met within ${timeoutMs}ms", predicate())
    }

    private fun activeWaitingTags(): Set<Pair<String?, String?>> =
        nm.activeNotifications
            .filter { it.notification.channelId == WatchService.CH_WAITING }
            .map { it.tag to it.notification.extras.getString(WatchService.EXTRA_SESSION) }
            .toSet()

    @Test fun duplicateTitlesLegacyUpgradeRenameRestartPartialReconnectDeltaAndWholePrune() {
        val w1 = MacFeed.Window("WIN-1", "Office")
        val w2 = MacFeed.Window("WIN-2", "Home")
        fun snap1(title1: String, includeDead: Boolean = true) = CatalogSnapshot(
            epoch = "e1",
            rev = 1,
            workspaces = buildList {
                add(CatalogWorkspace("WS-1", title1, sessions = listOf(session("S1", "alpha"))))
                add(CatalogWorkspace("WS-2", "Work", sessions = listOf(session("S2", "beta"))))
                if (includeDead) add(CatalogWorkspace("WS-DEAD", "Legacy", sessions = listOf(session("S0", "old"))))
            },
        )
        val snap2 = CatalogSnapshot(
            epoch = "e2",
            rev = 1,
            workspaces = listOf(CatalogWorkspace("WS-3", "Work", sessions = listOf(session("S3", "gamma")))),
        )

        store.save(hostA)
        store.save(hostB)

        // У hostB есть те же названия и UUID папок — он не должен задеваться операциями на hostA.
        val hostBFolds = setOf(workspaceFold("WIN-1", "WS-1"))
        Folds.set(ctx, hostB, hostBFolds)

        // Засеваем старую свёртку по имени папки «Legacy» в реальных SharedPreferences.
        ctx.getSharedPreferences("folds", Context.MODE_PRIVATE).edit()
            .putStringSet(hostA.streamKey, setOf("Legacy")).commit()
        Folds.resetMemory(ctx)

        // Сначала неполный каталог: старая запись по имени сохраняется, но папка уже свёрнута.
        var state by mutableStateOf(liveState(listOf(w1 to snap1("Work")), fresh = true, loading = true, wholeGen = 1))
        var generation by mutableIntStateOf(0)

        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                key(generation) {
                    SessionsScreen(
                        title = hostA.name,
                        state = state,
                        onOpen = {},
                        onRetry = {},
                        onForget = {},
                        initialFolded = Folds.get(ctx, hostA),
                        onFolded = { Folds.set(ctx, hostA, it) },
                    )
                }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("session:S0").assertDoesNotExist()
        val partialSaved = ctx.getSharedPreferences("folds", Context.MODE_PRIVATE).getStringSet(hostA.streamKey, null)!!
        assertTrue("Legacy" in partialSaved && workspaceFold("WIN-1", "WS-DEAD") in partialSaved)

        // Полный авторитетный снимок переносит «Legacy» на WIN-1/WS-DEAD.
        state = liveState(listOf(w1 to snap1("Work"), w2 to snap2), fresh = true, loading = false, wholeGen = 2)
        rule.waitForIdle()
        assertEquals(setOf(workspaceFold("WIN-1", "WS-DEAD")), Folds.get(ctx, hostA))

        // Сворачиваем первую папку «Work» (WIN-1/WS-1); остальные «Work» остаются раскрытыми.
        rule.onNodeWithTag("sessions").performScrollToNode(hasTestTag("workspace:WIN-1:WS-1"))
        rule.onNodeWithTag("workspace:WIN-1:WS-1").performClick()
        rule.onNodeWithTag("session:S1").assertDoesNotExist()
        rule.onNodeWithTag("session:S0").assertDoesNotExist()
        rule.onNodeWithTag("sessions").performScrollToNode(hasTestTag("session:S2"))
        rule.onNodeWithTag("session:S2").assertExists()
        rule.onNodeWithTag("sessions").performScrollToNode(hasTestTag("session:S3"))
        rule.onNodeWithTag("session:S3").assertExists()

        // Переименование WS-1 не сбрасывает свёртку.
        state = liveState(listOf(w1 to snap1("Backend"), w2 to snap2), wholeGen = 2)
        rule.waitForIdle()
        rule.onNodeWithText("Backend").assertExists()
        rule.onNodeWithTag("session:S1").assertDoesNotExist()
        rule.onNodeWithTag("session:S2").assertExists()

        // Дельта удаления WS-DEAD (без нового целого снимка: wholeGen прежний) НЕ удаляет свёртку.
        val foldWindowsBeforeDelta = state.foldWindows
        state = liveState(
            listOf(w1 to snap1("Backend", includeDead = false), w2 to snap2),
            foldWindows = foldWindowsBeforeDelta,
        )
        rule.waitForIdle()
        assertEquals(setOf(workspaceFold("WIN-1", "WS-1"), workspaceFold("WIN-1", "WS-DEAD")), Folds.get(ctx, hostA))

        // Имитация перезапуска: сброс памяти и пересоздание экрана из реальных SharedPreferences.
        Folds.resetMemory(ctx)
        generation++
        rule.waitForIdle()
        rule.onNodeWithText("Backend").assertExists()
        rule.onNodeWithTag("session:S1").assertDoesNotExist()
        rule.onNodeWithTag("session:S2").assertExists()

        // Неполное переподключение (Retrying, затем loading=true без WIN-1, затем WIN-1 в refused): свёртки живы.
        state = liveState(emptyList(), fresh = false, status = CatalogStream.Status.Retrying(UiText.raw("offline")), wholeGen = 0)
        rule.waitForIdle()
        assertEquals(setOf(workspaceFold("WIN-1", "WS-1"), workspaceFold("WIN-1", "WS-DEAD")), Folds.get(ctx, hostA))

        state = liveState(listOf(w2 to snap2), fresh = true, loading = true, wholeGen = 3)
        rule.waitForIdle()
        assertEquals(setOf(workspaceFold("WIN-1", "WS-1"), workspaceFold("WIN-1", "WS-DEAD")), Folds.get(ctx, hostA))

        state = liveState(listOf(w2 to snap2), fresh = true, loading = false, refused = listOf(w1 to UiText.raw("busy")), wholeGen = 3)
        rule.waitForIdle()
        assertEquals(setOf(workspaceFold("WIN-1", "WS-1"), workspaceFold("WIN-1", "WS-DEAD")), Folds.get(ctx, hostA))

        // Новый целый снимок без WS-DEAD (wholeGen вырос до 4): WS-DEAD удаляется, а WS-1 остаётся свёрнутой.
        state = liveState(listOf(w1 to snap1("Backend", includeDead = false), w2 to snap2), fresh = true, loading = false, wholeGen = 4)
        rule.waitForIdle()
        rule.onNodeWithTag("session:S1").assertDoesNotExist()
        rule.onNodeWithTag("session:S2").assertExists()
        assertEquals(setOf(workspaceFold("WIN-1", "WS-1")), Folds.get(ctx, hostA))
        Folds.resetMemory(ctx)
        assertEquals(setOf(workspaceFold("WIN-1", "WS-1")), Folds.get(ctx, hostA))
        assertEquals(hostBFolds, Folds.get(ctx, hostB))
    }

    @Test fun removeHostWithWatchServiceOffClearsRealPrefsAndNotificationWithoutDisturbingOtherHostOrRevivingOnReAdd() {
        val w1 = MacFeed.Window("WIN-1", "Office")
        val snap = CatalogSnapshot(
            epoch = "e1",
            rev = 1,
            workspaces = listOf(CatalogWorkspace("WS-1", "Work", sessions = listOf(session("S1", "alpha")))),
        )

        // Служба наблюдения выключена: удаление всё равно должно снять реальные активные уведомления хоста.
        WatchService.setEnabled(ctx, false)
        assertFalse(WatchService.enabled(ctx))
        WatchService.channels(ctx)

        // Сначала legacy-хост со смешанным регистром DNS, затем пересопряжение в presence — старый streamKey не должен остаться сиротой.
        val legacyA = hostA.copy(address = "Studio-W16D.Example.ts.net", presence = false)
        store.save(legacyA)
        store.save(hostB)

        val sharedFolds = setOf(workspaceFold("WIN-1", "WS-1"), windowFold("WIN-1"))
        Folds.set(ctx, legacyA, sharedFolds)
        Folds.set(ctx, hostB, sharedFolds)
        LastSeen.mark(ctx, legacyA, 1_700_000_000_000L)
        LastSeen.mark(ctx, hostB, 1_700_000_456_000L)
        PanelPrefs.setFolded(ctx, legacyA, false)
        PanelPrefs.setTab(ctx, legacyA, "WIN-1")
        PanelPrefs.setFolded(ctx, hostB, false)
        PanelPrefs.setTab(ctx, hostB, "WIN-1")

        store.save(hostA)
        assertFalse(ctx.getSharedPreferences("folds", Context.MODE_PRIVATE).contains(legacyA.streamKey))
        assertEquals(sharedFolds, Folds.get(ctx, hostA))

        // Публикуем hostB ПЕРВЫМ, а hostA ВТОРЫМ с тем же sessionId: PendingIntent hostA не перетирает hostB.
        val sharedAlert = AlertRules.Alert("SHARED-SESSION", "deploy", "WIN-1", "Q-1", "Approve?")
        WatchService.postAlert(ctx, hostB, sharedAlert)
        WatchService.postAlert(ctx, hostA, sharedAlert)

        val tagA = WatchService.hostTag(hostA)
        val tagB = WatchService.hostTag(hostB)
        waitUntil {
            val active = activeWaitingTags()
            (tagA to "SHARED-SESSION") in active && (tagB to "SHARED-SESSION") in active
        }
        val piB = nm.activeNotifications.single { it.tag == tagB }.notification.contentIntent
        val piA = nm.activeNotifications.single { it.tag == tagA }.notification.contentIntent
        assertNotEquals(piB, piA)

        // Удаляем hostA при выключенной WatchService.
        store.remove(hostA)

        // Уведомление hostA исчезает, а уведомление hostB с тем же sessionId и прежним PendingIntent остаётся.
        waitUntil { (tagA to "SHARED-SESSION") !in activeWaitingTags() }
        val survivingB = nm.activeNotifications.single { it.tag == tagB }
        assertEquals(piB, survivingB.notification.contentIntent)

        // Настройки hostA (и старого legacyA) полностью очищены в памяти и в реальных SharedPreferences.
        assertEquals(emptySet<String>(), Folds.get(ctx, hostA))
        assertFalse(ctx.getSharedPreferences("folds", Context.MODE_PRIVATE).contains(hostA.streamKey))
        assertFalse(ctx.getSharedPreferences("folds", Context.MODE_PRIVATE).contains(legacyA.streamKey))
        assertNull(LastSeen.get(ctx, hostA))
        assertFalse(ctx.getSharedPreferences("last_seen", Context.MODE_PRIVATE).contains(hostA.streamKey))
        assertFalse(ctx.getSharedPreferences("last_seen", Context.MODE_PRIVATE).contains(legacyA.streamKey))
        assertTrue(PanelPrefs.folded(ctx, hostA))
        assertNull(PanelPrefs.tab(ctx, hostA))
        val panelPrefs = ctx.getSharedPreferences("panels", Context.MODE_PRIVATE)
        assertFalse(panelPrefs.contains("folded.${hostA.streamKey}"))
        assertFalse(panelPrefs.contains("tab.${hostA.streamKey}"))
        assertFalse(panelPrefs.contains("folded.${legacyA.streamKey}"))
        assertFalse(panelPrefs.contains("tab.${legacyA.streamKey}"))

        // Все настройки hostB остались на месте.
        assertEquals(sharedFolds, Folds.get(ctx, hostB))
        assertEquals(1_700_000_456_000L, LastSeen.get(ctx, hostB))
        assertFalse(PanelPrefs.folded(ctx, hostB))
        assertEquals("WIN-1", PanelPrefs.tab(ctx, hostB))

        // Повторное добавление hostA: никакого воскресшего состояния в prefs или UI SessionsScreen.
        store.save(hostA)
        Folds.resetMemory(ctx)
        assertEquals(emptySet<String>(), Folds.get(ctx, hostA))
        assertNull(LastSeen.get(ctx, hostA))
        assertTrue(PanelPrefs.folded(ctx, hostA))
        assertNull(PanelPrefs.tab(ctx, hostA))

        val state = liveState(listOf(w1 to snap))
        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                SessionsScreen(
                    title = hostA.name,
                    state = state,
                    onOpen = {},
                    onRetry = {},
                    onForget = {},
                    initialFolded = Folds.get(ctx, hostA),
                    onFolded = { Folds.set(ctx, hostA, it) },
                    initialPanelFolded = PanelPrefs.folded(ctx, hostA),
                    initialPanelTab = PanelPrefs.tab(ctx, hostA),
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("session:S1").assertExists()
    }
}
