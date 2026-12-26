package dev.agdroid.device

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.agdroid.R
import dev.agdroid.core.AlertRules
import dev.agdroid.core.HostSummary
import dev.agdroid.core.MacFeed
import dev.agdroid.core.SessionList
import dev.agdroid.hosts.Host
import dev.agdroid.service.WatchNotifications
import dev.agdroid.service.WatchService
import dev.agdroid.ssh.CatalogStream
import dev.agdroid.ssh.HostWatch
import dev.agdroid.ssh.PageLink
import dev.agdroid.ui.HostSummaryRow
import dev.agdroid.ui.SessionsScreen
import dev.agdroid.ui.SessionsShown
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Устройственный тест поокновой авторитативности (W16a): настоящие `SessionsScreen`, `PanelDock`, `HostSummaryRow`,
 * настоящий production `HostWatch` и системный `NotificationManager` на реальном устройстве/эмуляторе без внешнего мака.
 */
@RunWith(AndroidJUnit4::class)
@Suppress("DEPRECATION")
class CatalogWindowAuthorityDeviceTest {
    @get:Rule val rule = createComposeRule()

    private val instr = InstrumentationRegistry.getInstrumentation()
    private val ctx: Context = instr.targetContext
    private val nm: NotificationManager = ctx.getSystemService(NotificationManager::class.java)
    private val testHost = Host("Mac Studio", "mac.example.ts.net", 22, "me", "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIExampleKeyOnly", "mac", presence = true)

    private val winA = "11111111-1111-1111-1111-111111111111"
    private val winB = "22222222-2222-2222-2222-222222222222"
    private val winC = "33333333-3333-3333-3333-333333333333"

    private var savedPanelsPref = false
    private var grantedPostNotifications = false

    @Before
    fun setUp() {
        savedPanelsPref = SessionsShown.sidebarPanels(ctx)
        SessionsShown.setSidebarPanels(ctx, true)
        if (Build.VERSION.SDK_INT >= 33 &&
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            instr.uiAutomation.grantRuntimePermission(ctx.packageName, Manifest.permission.POST_NOTIFICATIONS)
            grantedPostNotifications = true
        }
        WatchService.channels(ctx)
        clearHostNotifications()
    }

    @After
    fun tearDown() {
        clearHostNotifications()
        SessionsShown.setSidebarPanels(ctx, savedPanelsPref)
        if (grantedPostNotifications && Build.VERSION.SDK_INT >= 33) {
            runCatching { instr.uiAutomation.revokeRuntimePermission(ctx.packageName, Manifest.permission.POST_NOTIFICATIONS) }
        }
    }

    private fun clearHostNotifications() {
        val tag = WatchNotifications.hostTag(testHost)
        nm.activeNotifications.filter { it.tag == tag }.forEach { nm.cancel(it.tag, it.id) }
    }

    private fun activeSessions(): Set<Pair<String?, String>> {
        val tag = WatchNotifications.hostTag(testHost)
        return nm.activeNotifications
            .filter { it.tag == tag && it.notification.channelId == WatchService.CH_WAITING }
            .mapNotNull { n ->
                val w = n.notification.extras.getString(WatchService.EXTRA_WINDOW)
                val s = n.notification.extras.getString(WatchService.EXTRA_SESSION)
                if (s != null) w to s else null
            }
            .toSet()
    }

    private fun waitForNotifications(expected: Set<Pair<String?, String>>) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (activeSessions() != expected && System.nanoTime() < deadline) Thread.sleep(25)
        assertEquals(expected, activeSessions())
    }

    private fun seedLegacyNotification(sessionId: String) {
        val tag = WatchNotifications.hostTag(testHost)
        val n = Notification.Builder(ctx, WatchService.CH_WAITING)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle("${testHost.name}: $sessionId")
            .setContentText(ctx.getString(R.string.alert_waiting))
            .setExtras(android.os.Bundle().apply { putString(WatchService.EXTRA_SESSION, sessionId) })
            .build()
        nm.notify(tag, sessionId.hashCode(), n)
    }

    private fun outerHello() =
        """{"hello":{"versions":{"catalog":1,"checkedClose":true,"live":true,"protocol":1,"server":"0.50.0","statusSince":true,"windows":true}},"kind":"hello"}"""

    private fun windowsFrame(vararg pairs: Pair<String, String>): String {
        val entries = pairs.joinToString(",") { (id, name) -> """{"id":"$id","name":"$name"}""" }
        return """{"kind":"catalog.windows","windows":[$entries]}"""
    }

    private fun wrap(win: String, inner: String) =
        """{"frame":$inner,"kind":"catalog.window","window":"$win"}"""

    private fun winHello(win: String, epoch: String) =
        wrap(win, """{"hello":{"epoch":"$epoch","version":1},"kind":"hello"}""")

    private fun winSnapshot(
        win: String,
        epoch: String,
        sessionId: String,
        sessionName: String,
        status: String = "blocked",
        panelPage: String? = null,
    ): String {
        val panelField = panelPage?.let { ""","panel":{"height":180,"page":"$it","reload":0,"title":"Panel $sessionName"}""" } ?: ""
        return wrap(
            win,
            """{"kind":"snapshot","snapshot":{"catalogID":"$win","epoch":"$epoch","rev":1$panelField,"workspaces":[{"id":"WS-$sessionId","name":"Work $sessionName","sessions":[{"cwd":"/tmp/work","id":"$sessionId","lifecycle":"live","name":"$sessionName","panes":[{"daemon":"agterm-1","identity":"P-$sessionId"}],"primary":"P-$sessionId","status":{"state":"$status"}}]}]}}""",
        )
    }

    private fun winRefused(win: String, reason: String, final: Boolean) =
        wrap(win, """{"final":$final,"kind":"refused","reason":"$reason"}""")

    private fun stateOf(feed: MacFeed, status: CatalogStream.Status = CatalogStream.Status.Live): CatalogStream.State {
        val cats = feed.catalogs
        val live = status == CatalogStream.Status.Live
        val pending = feed.pendingWindows
        return CatalogStream.State(
            status = status,
            rows = SessionList.buildCatalogs(cats),
            fresh = live && feed.listed && cats.all { it.fresh },
            windows = if (live) cats.mapNotNull { c -> if (c.fresh && c.snapshot != null) c.window to c.snapshot else null } else emptyList(),
            checkedClose = feed.versions?.checkedClose == true,
            refused = cats.mapNotNull { c -> c.refusal?.let { c.window to it.reason } },
            loading = live && (!feed.listed || pending.isNotEmpty()),
            listed = live && feed.listed,
            listedWindows = feed.windows,
            catalogs = cats,
            pendingWindows = pending,
            streamGeneration = feed.generation,
        )
    }

    @Test
    fun reconnectKeepsFreshAInteractiveDimsPendingBWithTabAndAlertIntactAndClearsUnlistedC() {
        val feed = MacFeed()
        val postedAlerts = CopyOnWriteArrayList<AlertRules.Alert>()
        val opened = CopyOnWriteArrayList<String>()
        val claimedPanels = CopyOnWriteArrayList<String>()
        val savedTabHistory = CopyOnWriteArrayList<String?>()
        val observedRowsEmpty = CopyOnWriteArrayList<Boolean>()

        // Сеем legacy-уведомление (без EXTRA_WINDOW), как из main, чтобы проверить сохранность при ожидании и снятие при завершении
        seedLegacyNotification("LEGACY-OLD")

        // Настоящий production HostWatch поверх StateFlow — те же правила, что и в WatchService
        val flow = MutableStateFlow(CatalogStream.State())
        val watch = HostWatch(
            connect = { error("offline-test") },
            onAlert = { a -> postedAlerts += a; WatchNotifications.notify(ctx, testHost, a) },
            assumeAway = false,
            awayEveryMs = 50,
            onAllSettled = { waitingByWindow -> WatchNotifications.settleLegacy(ctx, testHost, waitingByWindow) },
            onWindowSettled = { w, waiting -> WatchNotifications.settleWindow(ctx, testHost, w, waiting) },
            onWindowsListed = { listed -> WatchNotifications.settleUnlisted(ctx, testHost, listed) },
            externalStates = flow,
            probeAway = { true },
        )
        watch.start()
        try {
            // 1. Начальное состояние: A, B, C свежие с панелями и ждущими сессиями
            feed.onLine(outerHello())
            feed.onLine(windowsFrame(winA to "Win A", winB to "Win B", winC to "Win C"))
            feed.onLine(winHello(winA, "EA1")); feed.onLine(winSnapshot(winA, "EA1", "SA", "Alpha", status = "blocked", panelPage = "PA"))
            feed.onLine(winHello(winB, "EB1")); feed.onLine(winSnapshot(winB, "EB1", "SB", "Beta", status = "blocked", panelPage = "PB"))
            feed.onLine(winHello(winC, "EC1")); feed.onLine(winSnapshot(winC, "EC1", "SC", "Gamma", status = "blocked", panelPage = "PC"))

            var uiState by mutableStateOf(stateOf(feed))
            flow.value = uiState
            // Полная свежая загрузка сняла LEGACY-OLD и показала A, B, C через production HostWatch
            waitForNotifications(setOf(winA to "SA", winB to "SB", winC to "SC"))
            assertEquals(3, postedAlerts.size)

            // Сеем ещё одно legacy-уведомление перед переподключением: пока B ожидает, оно должно сохраниться
            seedLegacyNotification("LEGACY-KEEP")
            waitForNotifications(setOf(winA to "SA", winB to "SB", winC to "SC", null to "LEGACY-KEEP"))

            rule.setContent {
                MaterialTheme {
                    SessionsScreen(
                        title = testHost.name,
                        state = uiState,
                        onOpen = { opened += it.session.id },
                        onRetry = {},
                        onForget = {},
                        panelLink = { tab ->
                            claimedPanels += "${tab.window}/${tab.panel.page}"
                            PageLink({ error("offline-test") }, tab.window)
                        },
                        initialPanelFolded = true,
                        onPanelTab = { savedTabHistory += it },
                    )
                }
            }

            // Выбираем вкладку B в доке панелей
            rule.onNodeWithTag("panel-dock").assertIsDisplayed()
            rule.onNode(hasText("Win B") and hasAnyAncestor(hasTestTag("panel-tabs"))).performClick()
            rule.waitForIdle()
            rule.onNode(hasText("Win B") and isSelected() and hasAnyAncestor(hasTestTag("panel-tabs"))).assertExists()
            assertEquals(winB, savedTabHistory.lastOrNull())

            // Разворачиваем док: загружается только B
            rule.onNodeWithTag("panel-fold").performClick()
            rule.waitForIdle()
            assertEquals(listOf("$winB/PB"), claimedPanels.toList())

            // 2. Обрыв и переподключение: A свежее (active), B задержано (pending/cached), C удалено маком
            feed.resetStream()
            uiState = stateOf(feed, CatalogStream.Status.Retrying(dev.agdroid.core.UiText.raw("dropped")))
            observedRowsEmpty += uiState.rows.isEmpty()
            flow.value = uiState
            rule.waitForIdle()

            // Новый стрим: catalog.windows([A, B]) — C ушло, A/B в ожидании
            feed.onLine(outerHello())
            feed.onLine(windowsFrame(winA to "Win A", winB to "Win B"))
            uiState = stateOf(feed)
            observedRowsEmpty += uiState.rows.isEmpty()
            flow.value = uiState
            rule.waitForIdle()

            // Приходит свежий снапшот A (SA теперь active); B всё ещё задержано
            feed.onLine(winHello(winA, "EA2"))
            feed.onLine(winSnapshot(winA, "EA2", "SA", "Alpha", status = "active", panelPage = "PA"))
            uiState = stateOf(feed)
            observedRowsEmpty += uiState.rows.isEmpty()
            flow.value = uiState
            rule.waitForIdle()

            // Проверяем:
            // - Не было пустого мигания ни на одном шаге переподключения
            assertTrue("не должно быть пустого списка при переподключении", observedRowsEmpty.none { it })
            // - A интерактивно (заголовок и строка) и открывается по нажатию
            rule.onNodeWithTag("sessions").performScrollToNode(hasTestTag("window:$winA"))
            rule.onNodeWithTag("window:$winA").assertIsEnabled()
            rule.onNodeWithTag("sessions").performScrollToNode(hasTestTag("session:SA"))
            rule.onAllNodesWithTag("session:SA")[0].assertIsEnabled()
            rule.onAllNodesWithTag("session:SA")[0].performClick()
            assertEquals(listOf("SA"), opened.toList())
            // - B видно (приглушённо), но заголовок окна и строка неактивны: нажатие ничего не открывает
            rule.onNodeWithTag("sessions").performScrollToNode(hasTestTag("window:$winB"))
            rule.onNodeWithTag("window:$winB").assertIsNotEnabled()
            rule.onNodeWithTag("sessions").performScrollToNode(hasTestTag("session:SB"))
            val bNodes = rule.onAllNodesWithTag("session:SB")
            assertTrue(bNodes.fetchSemanticsNodes().isNotEmpty())
            bNodes[0].assertIsNotEnabled()
            bNodes[0].performClick()
            assertEquals(listOf("SA"), opened.toList())
            // - C удалено с экрана
            assertTrue(rule.onAllNodesWithTag("session:SC").fetchSemanticsNodes().isEmpty())
            // - Выбранная вкладка B сохранилась в PanelDock, автоматического переключения/захвата A не было!
            rule.onNode(hasText("Win B") and isSelected() and hasAnyAncestor(hasTestTag("panel-tabs"))).assertExists()
            assertFalse("onPanelTab не должен был сбросить B", savedTabHistory.contains(null))
            assertTrue("панель A не должна была захватываться автоматически", claimedPanels.none { it.startsWith("$winA/") })
            // - Реальные системные уведомления: C снято, A снято (стала active), B и LEGACY-KEEP остались, дубликатов 0
            waitForNotifications(setOf(winB to "SB", null to "LEGACY-KEEP"))
            assertEquals(3, postedAlerts.size)

            // 3. Наконец приходит свежий снапшот B (SB всё ещё blocked): B снова активно, LEGACY-KEEP снято при завершении, дубликата по SB нет
            feed.onLine(winHello(winB, "EB2"))
            feed.onLine(winSnapshot(winB, "EB2", "SB", "Beta", status = "blocked", panelPage = "PB"))
            uiState = stateOf(feed)
            flow.value = uiState
            rule.waitForIdle()

            rule.onNodeWithTag("sessions").performScrollToNode(hasTestTag("window:$winB"))
            rule.onNodeWithTag("window:$winB").assertIsEnabled()
            rule.onNodeWithTag("sessions").performScrollToNode(hasTestTag("session:SB"))
            rule.onAllNodesWithTag("session:SB")[0].assertIsEnabled()
            waitForNotifications(setOf(winB to "SB"))
            assertEquals("после прихода свежего B дубликата быть не должно", 3, postedAlerts.size)
        } finally {
            watch.stop()
        }
    }

    @Test
    fun nonFinalWindowRefusalRetriesAndRecoversWhileFinalRefusalStaysVisible() {
        val feed = MacFeed()
        feed.onLine(outerHello())
        feed.onLine(windowsFrame(winB to "Win B"))

        // Нефинальный отказ B
        val nonFinal = feed.onLine(winRefused(winB, "window B temporarily closed", final = false))
        val retry = nonFinal.retryWindow
        assertNotNull(retry)

        var uiState by mutableStateOf(stateOf(feed))
        rule.setContent {
            MaterialTheme {
                SessionsScreen(title = testHost.name, state = uiState, onOpen = {}, onRetry = {}, onForget = {})
            }
        }
        rule.onNodeWithTag("window-refused").assertIsDisplayed()
        rule.onNodeWithText("window B temporarily closed").assertIsDisplayed()

        // Повтор, пока окно/поколение/токен актуальны → B восстанавливается
        val retrySend = feed.retryWindow(retry!!)
        assertEquals(1, retrySend.send.size)
        feed.onLine(winHello(winB, "EB-retry"))
        feed.onLine(winSnapshot(winB, "EB-retry", "SB", "Beta", status = "completed"))
        uiState = stateOf(feed)
        rule.waitForIdle()

        rule.onNodeWithTag("window-refused").assertDoesNotExist()
        rule.onNodeWithTag("session:SB").assertIsDisplayed()
        rule.onNodeWithTag("session:SB").assertIsEnabled()

        // Финальный отказ B: остаётся видимым и не планирует повтор
        val finalRef = feed.onLine(winRefused(winB, "window B disabled by Mac", final = true))
        assertNull(finalRef.retryWindow)
        uiState = stateOf(feed)
        rule.waitForIdle()

        rule.onNodeWithTag("window-refused").assertIsDisplayed()
        rule.onNodeWithText("window B disabled by Mac").assertIsDisplayed()
    }

    @Test
    fun listedEmptyDisablesCreateAndDistinguishesFromAllPendingSummary() {
        val feed = MacFeed()
        feed.onLine(outerHello())
        feed.onLine(windowsFrame()) // [] — авторитативно 0 открытых окон

        var uiState by mutableStateOf(stateOf(feed))
        var createdCount = 0

        rule.setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize()) {
                    HostSummaryRow(HostSummary.of(isMac = true, listed = uiState.listed, catalogs = uiState.catalogs))
                    SessionsScreen(
                        title = testHost.name,
                        state = uiState,
                        onOpen = {},
                        onRetry = {},
                        onForget = {},
                        onNewSession = { createdCount++ },
                    )
                }
            }
        }

        // 1. Известно пустой список окон: «0 windows» (без incomplete), «No open windows», кнопка «+» выключена
        val zeroWindows = ctx.resources.getQuantityString(R.plurals.host_windows, 0, 0)
        rule.onNodeWithTag("host-summary").assertIsDisplayed()
        rule.onNodeWithText(zeroWindows).assertIsDisplayed()
        rule.onNodeWithTag("sessions-no-windows").assertIsDisplayed()
        rule.onNodeWithTag("sessions-none").assertDoesNotExist()
        rule.onNodeWithTag("sessions-new").assertIsNotEnabled()
        rule.onNodeWithTag("sessions-new").performClick()
        assertEquals(0, createdCount)

        // 2. Все окна в ожидании (2 окна без снапшотов): «2 windows · incomplete», оба окна видны со строкой загрузки
        feed.onLine(windowsFrame(winA to "Win A", winB to "Win B"))
        uiState = stateOf(feed)
        rule.waitForIdle()

        val twoIncomplete = ctx.resources.getQuantityString(R.plurals.host_windows, 2, 2) + " · " + ctx.getString(R.string.host_incomplete)
        rule.onNodeWithText(twoIncomplete).assertIsDisplayed()
        rule.onNodeWithTag("window-loading:$winA").assertIsDisplayed()
        rule.onNodeWithTag("window-loading:$winB").assertIsDisplayed()
        rule.onNodeWithTag("sessions-no-windows").assertDoesNotExist()
        rule.onNodeWithTag("sessions-none").assertDoesNotExist()

        // 3. Одно окно свежее с 0 сессий, второе ещё в ожидании без кэша: сводка «2 windows · incomplete», B по-прежнему видно с загрузкой, «+» активна
        feed.onLine(winHello(winA, "EA"))
        feed.onLine(wrap(winA, """{"kind":"snapshot","snapshot":{"catalogID":"$winA","epoch":"EA","rev":1,"workspaces":[]}}"""))
        uiState = stateOf(feed)
        rule.waitForIdle()

        rule.onNodeWithText(twoIncomplete).assertIsDisplayed()
        rule.onNodeWithTag("window-loading:$winB").assertIsDisplayed()
        rule.onNodeWithTag("sessions-new").assertIsEnabled()
        rule.onNodeWithTag("sessions-new").performClick()
        assertEquals(1, createdCount)
    }
}
