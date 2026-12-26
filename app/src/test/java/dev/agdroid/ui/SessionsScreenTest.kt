package dev.agdroid.ui

import org.robolectric.annotation.Config
import dev.agdroid.core.UiText
import dev.agdroid.R
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.longClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.agdroid.core.CatalogPane
import dev.agdroid.core.CatalogSession
import dev.agdroid.core.CatalogStatus
import dev.agdroid.core.SessionRow
import dev.agdroid.ssh.CatalogStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "ru") // тексты проверяем по-русски; английский — в LocalizationTest
class SessionsScreenTest {
    @get:Rule val rule = createComposeRule()

    private val pane = listOf(CatalogPane("P", "agterm-1"))
    private val blocked = CatalogSession("A", "Задачи", status = CatalogStatus("blocked"), panes = pane, context = "ждёт ответа")
    private val done = CatalogSession("B", "Релизы", status = CatalogStatus("completed"), panes = pane)
    private val held = CatalogSession("C", "Спит", panes = listOf(CatalogPane("Q", "agterm-2", held = true)))

    private fun show(state: CatalogStream.State, opened: MutableList<String> = mutableListOf(), retries: IntArray = IntArray(1)) {
        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                SessionsScreen("mac", state, onOpen = { opened += it.session.id }, onRetry = { retries[0]++ }, onForget = {})
            }
        }
    }

    // системный розовый от красного на строке не отличить: по каждому каналу они расходились не больше чем на 37
    @Test fun aPinkWorkspaceIsNotMistakenForARedOne() {
        val pink = tintColor("pink")!!; val red = tintColor("red")!!
        assertTrue(maxOf(kotlin.math.abs(pink.green - red.green), kotlin.math.abs(pink.blue - red.blue)) > 0.3f)
    }

    @Test fun showsSectionsStatusesAndOpens() {
        val opened = mutableListOf<String>()
        show(CatalogStream.State(CatalogStream.Status.Live, listOf(
            SessionRow.Header("", SessionRow.Kind.NEEDS_YOU), SessionRow.Item(blocked, "QA", "W", 0),
            SessionRow.Header("Релизы"), SessionRow.Item(done, "Релизы", "W", 0), SessionRow.Item(held, "Релизы", "W", 0),
        ), fresh = true), opened)
        rule.onNodeWithText("ЖДУТ ВАС").assertExists()
        rule.onNodeWithText("ждёт").assertExists()
        rule.onNodeWithText("готово").assertExists()
        rule.onNodeWithText("ждёт ответа").assertExists()
        rule.onNodeWithTag("session:A").performClick()
        assertEquals(listOf("A"), opened)
        // без запущенной панели строка бледная, но нажимается: экран хоста скажет, почему она не открылась
        rule.onNodeWithTag("session:C").performClick()
        assertEquals(listOf("A", "C"), opened)
    }

    @Test fun theOtherSizeOpensFromTheRowMenuOnlyForALiveTerminalInAFreshList() {
        val other = mutableListOf<String>()
        val rows = listOf(SessionRow.Header("Релизы"), SessionRow.Item(done, "Релизы", "W", 0))
        var fresh by androidx.compose.runtime.mutableStateOf(true)
        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                SessionsScreen("mac", CatalogStream.State(CatalogStream.Status.Live, rows, fresh = fresh), onOpen = {}, onRetry = {}, onForget = {},
                    otherSize = R.string.open_host_size_once, onOpenOtherSize = { other += it.session.id })
            }
        }
        rule.onNodeWithTag("session:B").performTouchInput { longClick() }
        rule.onNodeWithText("Открыть в текущем размере").performClick()
        assertEquals(listOf("B"), other)
        // каталог переподключается: строку видно, но действовать по ней нельзя (iOS `stale`)
        fresh = false
        rule.waitForIdle()
        rule.onNodeWithTag("session:B").performTouchInput { longClick() }
        rule.onNodeWithTag("row-other-size").assertDoesNotExist()
    }

    // истёкшую строку info мак очищает сам, а из устаревшего каталога очистка не дойдёт: тогда строку не показываем
    @Test fun theInfoLineHidesWhileTheListIsOutOfDate() {
        val info = done.copy(info = dev.agdroid.core.CatalogInfo("деплой идёт"))
        val rows = listOf(SessionRow.Header("Релизы"), SessionRow.Item(info, "Релизы", "W", 0))
        var fresh by androidx.compose.runtime.mutableStateOf(true)
        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                SessionsScreen("mac", CatalogStream.State(CatalogStream.Status.Live, rows, fresh = fresh), onOpen = {}, onRetry = {}, onForget = {})
            }
        }
        rule.onNodeWithTag("info:B", useUnmergedTree = true).assertExists()
        fresh = false
        rule.onNodeWithTag("info:B", useUnmergedTree = true).assertDoesNotExist()
    }

    // свёрнутый док панелей не захватывает страницу; развёрнутый — страницу показанной вкладки, а меню заголовка
    // закрывает на маке именно ту панель, что показана (`--page`), а не ту, что мак мог поставить взамен
    @Test fun aFoldedPanelDockClaimsNothingAndItsMenuActsOnTheShownPanel() {
        fun snap(page: String) = dev.agdroid.core.CatalogSnapshot("e", 1, panel = dev.agdroid.core.CatalogPanel(page, "Деплои", 200))
        val windows = listOf(dev.agdroid.core.MacFeed.Window("WIN-1", "Работа") to snap("P-1"), dev.agdroid.core.MacFeed.Window("WIN-2", "Дом") to snap("P-2"))
        val claimed = mutableListOf<String>()
        val commands = mutableListOf<Pair<String, String>>()
        SessionsShown.setSidebarPanels(androidx.test.core.app.ApplicationProvider.getApplicationContext(), true)
        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                SessionsScreen("mac", CatalogStream.State(CatalogStream.Status.Live, listOf(SessionRow.Header("Релизы"), SessionRow.Item(done, "Релизы", "WIN-1", 0)),
                    fresh = true, windows = windows), onOpen = {}, onRetry = {}, onForget = {},
                    panelLink = { tab -> claimed += tab.panel.page; dev.agdroid.ssh.PageLink({ error("offline") }, tab.window) },
                    onPanelCommand = { verb, tab -> commands += verb to "${tab.window}/${tab.panel.page}" })
            }
        }
        rule.onNodeWithTag("panel-dock").assertExists()
        rule.waitForIdle()
        assertEquals(emptyList<String>(), claimed)
        rule.onNodeWithTag("panel-fold").performClick()
        rule.waitForIdle()
        assertEquals(listOf("P-1"), claimed)
        rule.onNodeWithText("Дом").performClick()
        rule.waitForIdle()
        assertEquals(listOf("P-1", "P-2"), claimed)
        rule.onNodeWithTag("panel-menu").performClick()
        rule.onNodeWithTag("panel-close").performClick()
        assertEquals(listOf("close" to "WIN-2/P-2"), commands)
    }

    // пока панели не включены в Настройках, под списком их нет и страницу с мака никто не просит (iOS 78c157cf)
    @Test fun panelsStayAwayUntilTurnedOnInSettings() {
        val snap = dev.agdroid.core.CatalogSnapshot("e", 1, panel = dev.agdroid.core.CatalogPanel("P-1", "Деплои", 200))
        val claimed = mutableListOf<String>()
        var settings by androidx.compose.runtime.mutableStateOf(false)
        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                if (settings) SettingsScreen(onBack = {})
                else SessionsScreen("mac", CatalogStream.State(CatalogStream.Status.Live, listOf(SessionRow.Header("Релизы"), SessionRow.Item(done, "Релизы", "WIN-1", 0)),
                    fresh = true, windows = listOf(dev.agdroid.core.MacFeed.Window("WIN-1", "Работа") to snap)), onOpen = {}, onRetry = {}, onForget = {},
                    panelLink = { tab -> claimed += tab.panel.page; dev.agdroid.ssh.PageLink({ error("offline") }, tab.window) },
                    initialPanelFolded = false)
            }
        }
        rule.onNodeWithTag("panel-dock").assertDoesNotExist()
        assertEquals(emptyList<String>(), claimed)
        settings = true
        rule.onNodeWithTag("sidebar-panels").performScrollTo().performClick()
        settings = false
        rule.onNodeWithTag("panel-dock").assertExists()
        rule.waitForIdle()
        assertEquals(listOf("P-1"), claimed)
    }

    @Test fun retryingShowsReasonAndButton() {
        val retries = IntArray(1)
        show(CatalogStream.State(CatalogStream.Status.Retrying(UiText.raw("timeout"))), retries = retries)
        rule.onNodeWithText("Нет связи: timeout. Сессии на маке работают, повторю сам.").assertExists()
        rule.onNodeWithText("Повторить").performClick()
        assertEquals(1, retries[0])
    }

    @Test fun refusedShowsReason() {
        show(CatalogStream.State(CatalogStream.Status.Refused(UiText.of(R.string.agterm_update))))
        rule.onNodeWithText("Обновите agterm на маке, чтобы видеть сессии").assertExists()
    }

    @Test fun emptyMac() {
        show(CatalogStream.State(CatalogStream.Status.Live, emptyList(), fresh = true))
        rule.onNodeWithText("На маке нет открытых сессий").assertExists()
    }

    @Test fun connectingHasNoRetryButton() {
        show(CatalogStream.State())
        rule.onNodeWithText("Подключаюсь…").assertExists()
        rule.onNodeWithText("Повторить").assertDoesNotExist()
    }

    @Test fun searchAndFold() {
        val rows = listOf(
            SessionRow.Header("Релизы"), SessionRow.Item(done, "Релизы", "W", 0),
            SessionRow.Header("QA"), SessionRow.Item(blocked, "QA", "W", 0),
        )
        // поиск по контексту: «ждёт ответа» есть только у «Задачи»
        assertEquals(listOf<SessionRow>(SessionRow.Header("QA"), rows[3]), visibleRows(rows, "ответа", emptySet()))
        // свёрнутая папка остаётся заголовком без сессий
        assertEquals(listOf(rows[0], rows[2], rows[3]), visibleRows(rows, "", setOf("Релизы")))
        // при поиске папки не сворачиваются
        assertEquals(listOf(rows[0], rows[1]), visibleRows(rows, "Рел", setOf("Релизы")))
    }

    // свёрнутое окно прячет свои папки, но не свою сессию в «Ждут вас»
    @Test fun foldedWindowKeepsNeedsYou() {
        val waiting = SessionRow.Item(blocked, "QA", "W2", 0)
        val rows = listOf(
            SessionRow.Header("", SessionRow.Kind.NEEDS_YOU), waiting,
            SessionRow.Header("one", SessionRow.Kind.WINDOW, key = "W1"), SessionRow.Header("Релизы"), SessionRow.Item(done, "Релизы", "W1", 0),
            SessionRow.Header("two", SessionRow.Kind.WINDOW, key = "W2"), SessionRow.Header("QA"), waiting,
        )
        assertEquals(listOf(rows[0], rows[1], rows[2], rows[3], rows[4], rows[5]), visibleRows(rows, "", setOf(windowFold("W2"))))
    }

    @Test fun homeFolderIsNotShown() {
        assertEquals(null, folderOf("/Users/me"))
        assertEquals("agterm-android", folderOf("/Users/me/Documents/Projects/agterm-android"))
        assertEquals("tmp", folderOf("/tmp"))
    }

    @Test fun foldingHidesSessions() {
        show(CatalogStream.State(CatalogStream.Status.Live, listOf(SessionRow.Header("Релизы"), SessionRow.Item(done, "Релизы", "W", 0)), fresh = true))
        rule.onNodeWithTag("session:B").assertExists()
        rule.onNodeWithTag("workspace:Релизы").performClick()
        rule.onNodeWithTag("session:B").assertDoesNotExist()
    }

    @Test fun recentFilterKeepsBusyAndRecentlyChanged() {
        val now = 1_000_000.0
        val idleOld = SessionRow.Item(CatalogSession("D", "Старая", status = CatalogStatus("idle"), statusSince = now - 3600, panes = pane), "QA", "W", 0)
        val idleNew = SessionRow.Item(CatalogSession("E", "Свежая", status = CatalogStatus("idle"), statusSince = now - 60, panes = pane), "QA", "W", 0)
        val busy = SessionRow.Item(CatalogSession("F", "Работает", status = CatalogStatus("active"), statusSince = now - 7200, panes = pane), "QA", "W", 0)
        val plain = SessionRow.Item(CatalogSession("G", "Шелл", panes = pane), "QA", "W", 0)
        val rows = listOf(SessionRow.Header("QA"), idleOld, idleNew, busy, plain)
        // за 5 минут: свежая и занятая; старая и шелл без статуса уходят
        assertEquals(listOf(rows[0], idleNew, busy), visibleRows(rows, "", emptySet(), cutoff = now - 300))
        // фильтр раскрывает свёрнутую папку, как поиск
        assertEquals(listOf(rows[0], idleNew, busy), visibleRows(rows, "", setOf("QA"), cutoff = now - 300))
        assertEquals(rows, visibleRows(rows, "", emptySet(), cutoff = null))
    }

    @Test fun flaggedKeepsNeedsYouWholeAndListsFlaggedCompanionsApart() {
        val parent = CatalogSession("P1", "Сервер", panes = pane)
        val companion = CatalogSession("C1", "логи", parent = "P1", flagged = true, panes = pane)
        val rows = listOf(
            SessionRow.Header("", SessionRow.Kind.NEEDS_YOU), SessionRow.Item(blocked, "QA", "W", 0),
            SessionRow.Header("QA"), SessionRow.Item(parent, "QA", "W", 0), SessionRow.Item(companion, "QA", "W", 1, companionOf = "Сервер"),
            SessionRow.Item(blocked, "QA", "W", 0),
        )
        // вопрос в «Ждут вас» не прячется фильтром; в папке — только отмеченный компаньон, отдельно и с именем родителя
        assertEquals(listOf(rows[0], rows[1], rows[2], SessionRow.Item(companion, "QA", "W", 0, parentName = "Сервер", companionOf = "Сервер")),
            visibleRows(rows, "", emptySet(), flagged = true))
    }

    // с настройкой «Ждут вас» сужается до отмеченных, но ждущая сессия не пропадает молча: фильтр считает скрытые
    @Test fun onlyFlaggedInNeedsYouHidesTheOthersAndCountsThem() {
        val flaggedBlocked = blocked.copy(id = "B2", name = "релиз", flagged = true)
        val rows = listOf(
            SessionRow.Header("", SessionRow.Kind.NEEDS_YOU), SessionRow.Item(blocked, "QA", "W", 0), SessionRow.Item(flaggedBlocked, "QA", "W", 0),
            SessionRow.Header("QA"), SessionRow.Item(blocked, "QA", "W", 0), SessionRow.Item(flaggedBlocked, "QA", "W", 0),
        )
        assertEquals(listOf(rows[0], rows[2], rows[3], rows[5]), visibleRows(rows, "", emptySet(), flagged = true, flaggedNeedsYou = true))
        assertEquals(1, hiddenFromNeedsYou(rows))
        // без фильтра по флагу настройка ничего не прячет
        assertEquals(rows, visibleRows(rows, "", emptySet(), flagged = false, flaggedNeedsYou = true))
    }

    @Test fun groupsAreRunsOfSessions() {
        val rows = listOf(SessionRow.Header("A"), SessionRow.Item(done, "A", "W", 0), SessionRow.Item(held, "A", "W", 0),
            SessionRow.Header("B"), SessionRow.Item(blocked, "B", "W", 0))
        assertEquals(listOf(0 to 1, 0 to 2, 1 to 2, 0 to 1, 0 to 1), groupPositions(rows))
    }

    @Test fun filterMenuNarrowsList() {
        show(CatalogStream.State(CatalogStream.Status.Live, listOf(
            SessionRow.Header("Релизы"), SessionRow.Item(done, "Релизы", "W", 0),
            SessionRow.Item(CatalogSession("H", "Тихая", status = CatalogStatus("idle"), statusSince = 1.0, panes = pane), "Релизы", "W", 0),
        ), fresh = true))
        rule.onNodeWithTag("session:H").assertExists()
        rule.onNodeWithTag("filter").performClick()
        rule.onNodeWithText("Заняты или менялись за 15 минут").performClick()
        rule.onNodeWithTag("session:B").assertExists()
        rule.onNodeWithTag("session:H").assertDoesNotExist()
    }

    @Test fun pendingWindowIsInertWhileFreshWindowWorksAndPanelTabStaysOnPendingB() {
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        SessionsShown.setSidebarPanels(ctx, true)
        val winA = dev.agdroid.core.MacFeed.Window("WIN-A", "Работа")
        val winB = dev.agdroid.core.MacFeed.Window("WIN-B", "Дом")
        val snapA = dev.agdroid.core.CatalogSnapshot("ea", 1, panel = dev.agdroid.core.CatalogPanel("P-A", "Панель A", 200),
            workspaces = listOf(dev.agdroid.core.CatalogWorkspace("WA", "api", sessions = listOf(done.copy(id = "SA", name = "Alpha")))))
        val snapB = dev.agdroid.core.CatalogSnapshot("eb", 1, panel = dev.agdroid.core.CatalogPanel("P-B", "Панель B", 200),
            workspaces = listOf(dev.agdroid.core.CatalogWorkspace("WB", "web", sessions = listOf(blocked.copy(id = "SB", name = "Beta")))))

        val catalogs = listOf(
            dev.agdroid.core.MacFeed.WindowCatalog(winA, snapA, fresh = true),
            dev.agdroid.core.MacFeed.WindowCatalog(winB, snapB, fresh = false),
        )
        val state = CatalogStream.State(
            status = CatalogStream.Status.Live,
            rows = dev.agdroid.core.SessionList.buildCatalogs(catalogs),
            fresh = false,
            windows = listOf(winA to snapA),
            loading = true,
            listed = true,
            listedWindows = listOf(winA, winB),
            catalogs = catalogs,
            pendingWindows = setOf("WIN-B"),
        )
        val opened = mutableListOf<String>()
        val claimed = mutableListOf<String>()
        val tabChanges = mutableListOf<String?>()
        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                SessionsScreen("mac", state, onOpen = { opened += it.session.id }, onRetry = {}, onForget = {},
                    panelLink = { tab -> claimed += "${tab.window}/${tab.panel.page}"; dev.agdroid.ssh.PageLink({ error("offline") }, tab.window) },
                    initialPanelFolded = false,
                    initialPanelTab = "WIN-B",
                    onPanelTab = { tabChanges += it })
            }
        }
        rule.waitForIdle()
        // A свежее — открывается; B кэшированное — неактивно, а заголовок окна B не сворачивается
        rule.onNodeWithTag("sessions").performScrollToNode(hasTestTag("window:WIN-A"))
        rule.onNodeWithTag("window:WIN-A").assertIsEnabled()
        rule.onNodeWithTag("sessions").performScrollToNode(hasTestTag("session:SA"))
        rule.onNodeWithTag("session:SA").assertIsEnabled()
        rule.onNodeWithTag("session:SA").performClick()
        assertEquals(listOf("SA"), opened)
        rule.onNodeWithTag("sessions").performScrollToNode(hasTestTag("window:WIN-B"))
        rule.onNodeWithTag("window:WIN-B").assertIsNotEnabled()
        rule.onNodeWithTag("sessions").performScrollToNode(hasTestTag("session:SB"))
        val bNode = rule.onAllNodesWithTag("session:SB")[0]
        bNode.assertIsNotEnabled()
        bNode.performClick()
        assertEquals(listOf("SA"), opened)
        // Вкладка B остаётся выбранной в доке, панель A не захватывается, предпочтение не сбрасывается
        rule.onNode(hasText("Дом") and isSelected() and hasAnyAncestor(hasTestTag("panel-tabs"))).assertExists()
        assertTrue(tabChanges.isEmpty())
        assertTrue(claimed.isEmpty())
    }

    // Окно B без кэша в списке окон мака видно в порядке окон со строкой загрузки, а после кэширования его заголовок не сворачивается
    @Test fun listedPendingWindowWithoutCacheShowsLoadingInOrderAndCachedWindowHeaderIsDisabled() {
        val winA = dev.agdroid.core.MacFeed.Window("WIN-A", "Работа")
        val winB = dev.agdroid.core.MacFeed.Window("WIN-B", "Дом")
        val snapA = dev.agdroid.core.CatalogSnapshot("ea", 1,
            workspaces = listOf(dev.agdroid.core.CatalogWorkspace("WA", "api", sessions = listOf(done.copy(id = "SA", name = "Alpha")))))
        val snapB = dev.agdroid.core.CatalogSnapshot("eb", 1,
            workspaces = listOf(dev.agdroid.core.CatalogWorkspace("WB", "web", sessions = listOf(blocked.copy(id = "SB", name = "Beta")))))

        val initialCatalogs = listOf(
            dev.agdroid.core.MacFeed.WindowCatalog(winA, snapA, fresh = true),
            dev.agdroid.core.MacFeed.WindowCatalog(winB, null, fresh = false),
        )
        var state by androidx.compose.runtime.mutableStateOf(
            CatalogStream.State(
                status = CatalogStream.Status.Live,
                rows = dev.agdroid.core.SessionList.buildCatalogs(initialCatalogs),
                fresh = false,
                windows = listOf(winA to snapA),
                loading = true,
                listed = true,
                listedWindows = listOf(winA, winB),
                catalogs = initialCatalogs,
                pendingWindows = setOf("WIN-B"),
            ),
        )
        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                SessionsScreen("mac", state, onOpen = {}, onRetry = {}, onForget = {})
            }
        }
        rule.onNodeWithTag("window:WIN-A").assertIsEnabled()
        rule.onNodeWithTag("session:SA").assertIsEnabled()
        rule.onNodeWithTag("sessions").performScrollToNode(hasTestTag("window:WIN-B"))
        rule.onNodeWithTag("window:WIN-B").assertIsNotEnabled()
        rule.onNodeWithTag("sessions").performScrollToNode(hasTestTag("window-loading:WIN-B"))
        rule.onNodeWithTag("window-loading:WIN-B").assertExists()

        // Переподключение с кэшированным B: loading уходит, кэшированные строки B и заголовок окна B приглушены и неактивны
        val cachedCatalogs = listOf(
            dev.agdroid.core.MacFeed.WindowCatalog(winA, snapA, fresh = true),
            dev.agdroid.core.MacFeed.WindowCatalog(winB, snapB, fresh = false),
        )
        state = state.copy(
            rows = dev.agdroid.core.SessionList.buildCatalogs(cachedCatalogs),
            catalogs = cachedCatalogs,
        )
        rule.waitForIdle()
        rule.onNodeWithTag("window-loading:WIN-B").assertDoesNotExist()
        rule.onNodeWithTag("sessions").performScrollToNode(hasTestTag("window:WIN-B"))
        rule.onNodeWithTag("window:WIN-B").assertIsNotEnabled()
        rule.onNodeWithTag("sessions").performScrollToNode(hasTestTag("session:SB"))
        rule.onAllNodesWithTag("session:SB")[0].assertIsNotEnabled()
    }

    @Test fun listedEmptyDisablesNewSessionAndDistinguishesFromAllPendingSummary() {
        var created = 0
        var state by androidx.compose.runtime.mutableStateOf(
            CatalogStream.State(
                status = CatalogStream.Status.Live,
                rows = emptyList(),
                fresh = true,
                windows = emptyList(),
                loading = false,
                listed = true,
                listedWindows = emptyList(),
                catalogs = emptyList(),
                pendingWindows = emptySet(),
            ),
        )
        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                androidx.compose.foundation.layout.Column {
                    HostSummaryRow(dev.agdroid.core.HostSummary.of(isMac = true, listed = state.listed, catalogs = state.catalogs))
                    SessionsScreen("mac", state, onOpen = {}, onRetry = {}, onForget = {}, onNewSession = { created++ })
                }
            }
        }
        rule.onNodeWithText("0 окон").assertExists()
        rule.onNodeWithTag("sessions-no-windows").assertExists()
        rule.onNodeWithTag("sessions-new").assertIsNotEnabled()
        rule.onNodeWithTag("sessions-new").performClick()
        assertEquals(0, created)

        val winA = dev.agdroid.core.MacFeed.Window("WIN-A", "Работа")
        val winB = dev.agdroid.core.MacFeed.Window("WIN-B", "Дом")
        val pendingCatalogs = listOf(
            dev.agdroid.core.MacFeed.WindowCatalog(winA, null, fresh = false),
            dev.agdroid.core.MacFeed.WindowCatalog(winB, null, fresh = false),
        )
        state = CatalogStream.State(
            status = CatalogStream.Status.Live,
            rows = dev.agdroid.core.SessionList.buildCatalogs(pendingCatalogs),
            fresh = false,
            windows = emptyList(),
            loading = true,
            listed = true,
            listedWindows = listOf(winA, winB),
            catalogs = pendingCatalogs,
            pendingWindows = setOf("WIN-A", "WIN-B"),
        )
        rule.waitForIdle()
        rule.onNodeWithText("2 окна · неполный").assertExists()
        rule.onNodeWithTag("window-loading:WIN-A").assertExists()
        rule.onNodeWithTag("window-loading:WIN-B").assertExists()
        rule.onNodeWithTag("sessions-no-windows").assertDoesNotExist()
    }

    // Открытое меню PanelDock закрывается при потере авторитативности, а QuestionCard показывает недоступность рядом со старой заметкой
    @Test fun openPanelMenuClosesAndQuestionCardShowsUnavailableAlongsidePriorNote() {
        var canCmd by androidx.compose.runtime.mutableStateOf(true)
        val tab = dev.agdroid.core.Panels.Tab("WIN-1", "Работа", dev.agdroid.core.CatalogPanel("P-1", "Деплои", 200))
        val cmds = mutableListOf<String>()
        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                PanelDock(
                    tabs = listOf(tab),
                    shown = tab,
                    named = false,
                    folded = true,
                    live = canCmd,
                    hidden = false,
                    onToggle = {},
                    onChoose = {},
                    onCommand = if (canCmd) ({ cmds += it }) else null,
                    link = { dev.agdroid.ssh.PageLink({ error("offline") }, it.window) },
                )
            }
        }
        rule.onNodeWithTag("panel-menu").performClick()
        rule.onNodeWithTag("panel-reload").assertExists()
        canCmd = false
        rule.waitForIdle()
        rule.onNodeWithTag("panel-reload").assertDoesNotExist()
        assertTrue(cmds.isEmpty())
    }

    @Test fun questionCardShowsUnavailableAlongsidePriorNote() {
        val q = dev.agdroid.core.CatalogQuestion(
            dev.agdroid.core.catalogJson.parseToJsonElement(
                """{"id":"q1","title":"Ship it?","buttons":[{"id":"y","label":"Send"}]}"""
            ) as kotlinx.serialization.json.JsonObject,
            "P1",
        )
        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                QuestionCard(
                    session = "api",
                    question = q,
                    busy = false,
                    note = "Прошлый ответ не подошёл",
                    onAnswer = { _, _ -> },
                    onOpenSession = {},
                    onDismiss = {},
                    live = false,
                    unavailable = "Список догоняет Mac Studio.",
                )
            }
        }
        rule.onNodeWithTag("question-note").assertExists()
        rule.onNodeWithTag("question-unavailable").assertExists()
        rule.onNodeWithTag("question-open-session").assertIsNotEnabled()
        rule.onNodeWithText("Отправить").assertIsNotEnabled()
    }

    // Если окно быстро переподписалось с тем же panel.page до того, как Compose отрендерил pending-кадр,
    // PanelDock по новому admissionId создаёт новый PageLink вместо застрявшего в Opening старого.
    @Test fun panelDockRecreatesPageLinkOnNewWindowAdmissionEvenWithoutIntermediatePendingFrame() {
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        SessionsShown.setSidebarPanels(ctx, true)
        val winB = dev.agdroid.core.MacFeed.Window("WIN-B", "Дом")
        val snapB = dev.agdroid.core.CatalogSnapshot("eb", 1, panel = dev.agdroid.core.CatalogPanel("P-B", "Панель B", 200),
            workspaces = listOf(dev.agdroid.core.CatalogWorkspace("WB", "web", sessions = listOf(done.copy(id = "SB", name = "Beta")))))
        fun stateFor(admissionId: Long): CatalogStream.State {
            val cat = dev.agdroid.core.MacFeed.WindowCatalog(winB, snapB, fresh = true, admissionId = admissionId)
            return CatalogStream.State(
                status = CatalogStream.Status.Live,
                rows = dev.agdroid.core.SessionList.buildCatalogs(listOf(cat)),
                fresh = true,
                windows = listOf(winB to snapB),
                listed = true,
                listedWindows = listOf(winB),
                catalogs = listOf(cat),
            )
        }

        val st = androidx.compose.runtime.mutableStateOf(stateFor(admissionId = 1L))
        val createdAdmissions = mutableListOf<Long>()
        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                SessionsScreen(
                    "mac", st.value, onOpen = {}, onRetry = {}, onForget = {},
                    panelLink = { tab ->
                        createdAdmissions += tab.admissionId
                        dev.agdroid.ssh.PageLink({ error("offline") }, tab.window, admitBridge = { "denied" })
                    },
                    initialPanelFolded = false,
                    initialPanelTab = "WIN-B",
                )
            }
        }
        rule.waitForIdle()
        assertEquals(listOf(1L), createdAdmissions)

        // Переходим сразу к свежему admissionId = 2L с тем же panel.page = "P-B" без промежуточного pending-кадра!
        st.value = stateFor(admissionId = 2L)
        rule.waitForIdle()
        assertEquals("новый admissionId обязан пересоздать PageLink даже без pending-кадра", listOf(1L, 2L), createdAdmissions)
    }
}
