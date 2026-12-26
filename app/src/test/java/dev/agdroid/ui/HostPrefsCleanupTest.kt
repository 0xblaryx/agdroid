package dev.agdroid.ui

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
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
import dev.agdroid.core.ActionReply
import dev.agdroid.core.AlertRules
import dev.agdroid.core.CatalogPane
import dev.agdroid.core.CatalogSession
import dev.agdroid.core.CatalogSnapshot
import dev.agdroid.core.CatalogWorkspace
import dev.agdroid.core.FoldKeys
import dev.agdroid.core.MacFeed
import dev.agdroid.core.Remote
import dev.agdroid.core.SessionAction
import dev.agdroid.core.SessionList
import dev.agdroid.core.SessionRow
import dev.agdroid.core.UiText
import dev.agdroid.core.WindowFoldState
import dev.agdroid.hosts.Folds
import dev.agdroid.hosts.Host
import dev.agdroid.hosts.HostEpochs
import dev.agdroid.hosts.HostStore
import dev.agdroid.hosts.LastSeen
import dev.agdroid.hosts.PanelPrefs
import dev.agdroid.service.WatchService
import dev.agdroid.ssh.AbortHandle
import dev.agdroid.ssh.CatalogHub
import dev.agdroid.ssh.CatalogStream
import dev.agdroid.ssh.FakeMac
import dev.agdroid.ssh.HappyEyeballs
import dev.agdroid.ssh.HostConnection
import dev.agdroid.ssh.HostLogin
import dev.agdroid.ssh.HostWatch
import dev.agdroid.ssh.PageLink
import dev.agdroid.ssh.answerQuestion
import dev.agdroid.ssh.sessionAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Свёртки папок по UUID в рамках окна, миграция старых свёрток по имени, чистка только по целым снимкам
 * (не по дельтам Undo) и полная очистка/ограждение данных и уведомлений хоста при удалении и пересопряжении.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class HostPrefsCleanupTest {
    @get:Rule val rule = createComposeRule()

    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val nm = ctx.getSystemService(NotificationManager::class.java)
    private val pane = listOf(CatalogPane("P", "agterm-1"))

    private fun host(name: String, address: String, keySuffix: String = "A", presence: Boolean = true) = Host(
        name = name,
        address = address,
        port = 22,
        user = "me",
        hostKey = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIExampleKey$keySuffix",
        kind = "mac",
        presence = presence,
    )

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

    @Test fun duplicateWorkspaceTitlesFoldIndependentlyWithinAndAcrossWindows() {
        val w1 = MacFeed.Window("WIN-1", "Office")
        val w2 = MacFeed.Window("WIN-2", "Home")
        val snap1 = CatalogSnapshot(
            epoch = "e1",
            rev = 1,
            workspaces = listOf(
                CatalogWorkspace("WS-1", "Work", sessions = listOf(session("S1", "alpha"))),
                CatalogWorkspace("WS-2", "Work", sessions = listOf(session("S2", "beta"))),
            ),
        )
        val snap2 = CatalogSnapshot(
            epoch = "e2",
            rev = 1,
            workspaces = listOf(
                CatalogWorkspace("WS-3", "Work", sessions = listOf(session("S3", "gamma"))),
                CatalogWorkspace("WS-1", "Work", sessions = listOf(session("S4", "delta"))),
            ),
        )
        val state = liveState(listOf(w1 to snap1, w2 to snap2))
        val wsHeaders = state.rows.filterIsInstance<SessionRow.Header>().filter { it.kind == SessionRow.Kind.WORKSPACE }
        assertEquals(listOf("WS-1", "WS-2", "WS-3", "WS-1"), wsHeaders.map { it.key })
        assertEquals(listOf("WIN-1", "WIN-1", "WIN-2", "WIN-2"), wsHeaders.map { it.window })

        var saved = emptySet<String>()
        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                SessionsScreen("Studio", state, onOpen = {}, onRetry = {}, onForget = {}, onFolded = { saved = it })
            }
        }

        rule.onNodeWithTag("session:S1").assertExists()
        rule.onNodeWithTag("session:S2").assertExists()
        rule.onNodeWithTag("sessions").performScrollToNode(hasTestTag("session:S3"))
        rule.onNodeWithTag("session:S3").assertExists()
        rule.onNodeWithTag("sessions").performScrollToNode(hasTestTag("session:S4"))
        rule.onNodeWithTag("session:S4").assertExists()

        // Сворачиваем только первую папку «Work» (WIN-1/WS-1): одноимённая в том же окне и в другом остаются раскрыты.
        rule.onNodeWithTag("sessions").performScrollToNode(hasTestTag("workspace:WIN-1:WS-1"))
        rule.onNodeWithTag("workspace:WIN-1:WS-1").performClick()
        rule.onNodeWithTag("session:S1").assertDoesNotExist()
        rule.onNodeWithTag("session:S2").assertExists()
        rule.onNodeWithTag("sessions").performScrollToNode(hasTestTag("session:S3"))
        rule.onNodeWithTag("session:S3").assertExists()
        rule.onNodeWithTag("sessions").performScrollToNode(hasTestTag("session:S4"))
        rule.onNodeWithTag("session:S4").assertExists()
        assertEquals(setOf(workspaceFold("WIN-1", "WS-1")), saved)
        assertEquals(
            listOf("S2", "S3", "S4"),
            visibleRows(state.rows, "", saved).filterIsInstance<SessionRow.Item>().map { it.session.id },
        )
    }

    @Test fun renamingAWorkspaceKeepsItsFoldStateAcrossUpdatesAndRestart() {
        val studio = host("Studio", "studio.example.ts.net", "Studio")
        val w1 = MacFeed.Window("WIN-1", "Office")
        fun snap(title: String) = CatalogSnapshot(
            epoch = "e1",
            rev = 1,
            workspaces = listOf(
                CatalogWorkspace("WS-1", title, sessions = listOf(session("S1", "alpha"))),
                CatalogWorkspace("WS-2", "Other", sessions = listOf(session("S2", "beta"))),
            ),
        )

        var state by mutableStateOf(liveState(listOf(w1 to snap("Work")), wholeGen = 1))
        var generation by mutableIntStateOf(0)

        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                key(generation) {
                    SessionsScreen(
                        title = studio.name,
                        state = state,
                        onOpen = {},
                        onRetry = {},
                        onForget = {},
                        initialFolded = Folds.get(ctx, studio),
                        onFolded = { Folds.set(ctx, studio, it) },
                    )
                }
            }
        }

        rule.onNodeWithTag("workspace:WIN-1:WS-1").performClick()
        rule.onNodeWithTag("session:S1").assertDoesNotExist()
        rule.onNodeWithTag("session:S2").assertExists()
        assertEquals(setOf(workspaceFold("WIN-1", "WS-1")), Folds.get(ctx, studio))

        // Переименование папки на маке: UUID прежний, состояние свёртки не теряется.
        state = liveState(listOf(w1 to snap("Backend")), wholeGen = 1)
        rule.waitForIdle()
        rule.onNodeWithText("Backend").assertExists()
        rule.onNodeWithTag("session:S1").assertDoesNotExist()
        rule.onNodeWithTag("session:S2").assertExists()

        // Перезапуск экрана с очисткой кеша в памяти: свёртка поднимается из SharedPreferences.
        Folds.resetMemory(ctx)
        generation++
        rule.waitForIdle()
        rule.onNodeWithText("Backend").assertExists()
        rule.onNodeWithTag("session:S1").assertDoesNotExist()
        rule.onNodeWithTag("session:S2").assertExists()
    }

    // Старые свёртки по имени папки из прошлой версии сохраняются при неполном каталоге, переносятся на UUID
    // при полном снимке всех окон и переживают переименование и перезапуск.
    @Test fun legacyTitleFoldsMigrateOnFullWholeSnapshotAndSurviveRenameAndRestart() {
        val studio = host("Studio", "studio.example.ts.net", "Upgrade")
        val w1 = MacFeed.Window("WIN-1", "Office")
        val w2 = MacFeed.Window("WIN-2", "Home")
        fun snap1(backendName: String) = CatalogSnapshot(
            epoch = "e1",
            rev = 1,
            workspaces = listOf(
                CatalogWorkspace("WS-1", backendName, sessions = listOf(session("S1", "alpha"))),
                CatalogWorkspace("WS-2", "Work", sessions = listOf(session("S2", "beta"))),
            ),
        )
        val snap2 = CatalogSnapshot(
            epoch = "e2",
            rev = 1,
            workspaces = listOf(
                CatalogWorkspace("WS-3", "Work", sessions = listOf(session("S3", "gamma"))),
            ),
        )

        // Засеваем настоящие SharedPreferences в формате до обновления: сырые имена папок + свёртка окна.
        val legacyPrefs = setOf("Backend", "Work", windowFold("WIN-2"))
        ctx.getSharedPreferences("folds", Context.MODE_PRIVATE).edit()
            .putStringSet(studio.streamKey, legacyPrefs).commit()
        Folds.resetMemory(ctx)

        // Сначала приходит неполный каталог (WIN-2 ещё грузится): старые ключи сохраняются, а совпадения
        // в уже загруженном WIN-1 материализуются в UUID (чтобы переименование не потеряло свёртку).
        var state by mutableStateOf(liveState(listOf(w1 to snap1("Backend")), fresh = true, loading = true, wholeGen = 1))
        var generation by mutableIntStateOf(0)

        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                key(generation) {
                    SessionsScreen(
                        title = studio.name,
                        state = state,
                        onOpen = {},
                        onRetry = {},
                        onForget = {},
                        initialFolded = Folds.get(ctx, studio),
                        onFolded = { Folds.set(ctx, studio, it) },
                    )
                }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("session:S1").assertDoesNotExist()
        rule.onNodeWithTag("session:S2").assertDoesNotExist()
        val afterPartial = ctx.getSharedPreferences("folds", Context.MODE_PRIVATE).getStringSet(studio.streamKey, null)!!
        assertTrue("Backend" in afterPartial && "Work" in afterPartial && windowFold("WIN-2") in afterPartial)
        assertTrue(workspaceFold("WIN-1", "WS-1") in afterPartial && workspaceFold("WIN-1", "WS-2") in afterPartial)

        // Приходит полный авторитетный снимок всех окон: уникальная и дублирующиеся папки переносятся на UUID,
        // сырые имена удаляются, свёртка окна остаётся.
        state = liveState(listOf(w1 to snap1("Backend"), w2 to snap2), fresh = true, loading = false, wholeGen = 2)
        rule.waitForIdle()
        val migrated = setOf(
            windowFold("WIN-2"),
            workspaceFold("WIN-1", "WS-1"),
            workspaceFold("WIN-1", "WS-2"),
            workspaceFold("WIN-2", "WS-3"),
        )
        assertEquals(migrated, Folds.get(ctx, studio))
        assertEquals(migrated, ctx.getSharedPreferences("folds", Context.MODE_PRIVATE).getStringSet(studio.streamKey, null))
        rule.onNodeWithTag("session:S1").assertDoesNotExist()
        rule.onNodeWithTag("session:S2").assertDoesNotExist()

        // После миграции дублирующиеся «Work» сворачиваются/разворачиваются независимо.
        rule.onNodeWithTag("workspace:WIN-1:WS-2").performClick()
        rule.onNodeWithTag("session:S2").assertExists()
        assertTrue(workspaceFold("WIN-2", "WS-3") in Folds.get(ctx, studio))

        // Переименование перенесённой папки и перезапуск сохраняют её свёртку.
        state = liveState(listOf(w1 to snap1("Core API"), w2 to snap2), fresh = true, loading = false, wholeGen = 2)
        rule.waitForIdle()
        rule.onNodeWithText("Core API").assertExists()
        rule.onNodeWithTag("session:S1").assertDoesNotExist()

        Folds.resetMemory(ctx)
        generation++
        rule.waitForIdle()
        rule.onNodeWithText("Core API").assertExists()
        rule.onNodeWithTag("session:S1").assertDoesNotExist()
        rule.onNodeWithTag("session:S2").assertExists()
        assertTrue(windowFold("WIN-2") in Folds.get(ctx, studio))
    }

    // Дельта `workspace.removed` (3-секундное Undo закрытия папки на маке) не стирает свёртку: после Undo
    // (`workspace.added` с тем же UUID) папка возвращается свёрнутой, а последующий целый снимок без неё — чистит.
    @Test fun workspaceRemovedDeltaAndUndoRetainFoldWhileSubsequentWholeSnapshotPrunesIt() {
        val win = "7AD05211-9E89-434B-BA33-41F431BE096D"
        val epoch = "E1.activity"
        val ws1 = "00FFDFF6-DE4B-46C0-BCB6-61A10760CDFA"
        val ws2 = "11FFDFF6-DE4B-46C0-BCB6-61A10760CDFB"
        fun wrap(inner: String) = """{"frame":$inner,"kind":"catalog.window","window":"$win"}"""
        val initialSnap = """{"epoch":"$epoch","kind":"snapshot","rev":0,"snapshot":{"catalogID":"C1","epoch":"$epoch","rev":0,"workspaces":[""" +
            """{"id":"$ws1","name":"Work","sessions":[{"id":"S1","lifecycle":"live","name":"alpha","primary":"P1","panes":[{"identity":"P1","daemon":"agterm-1"}]}]},""" +
            """{"id":"$ws2","name":"Other","sessions":[{"id":"S2","lifecycle":"live","name":"beta","primary":"P2","panes":[{"identity":"P2","daemon":"agterm-2"}]}]}]}}"""

        FakeMac().use { mac ->
            mac.windowReply = {
                listOf(
                    wrap("""{"hello":{"epoch":"$epoch","version":1},"kind":"hello"}"""),
                    wrap(initialSnap),
                )
            }
            loggedInTo(mac) {
                val studio = Host("Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true)
                val stream = CatalogStream({ HostLogin.open(studio) })
                stream.start()
                try {
                    rule.setContent {
                        MaterialTheme(colorScheme = darkColorScheme()) {
                            val st by stream.state.collectAsState()
                            SessionsScreen(
                                title = studio.name,
                                state = st,
                                onOpen = {},
                                onRetry = {},
                                onForget = {},
                                initialFolded = Folds.get(ctx, studio),
                                onFolded = { Folds.set(ctx, studio, it) },
                            )
                        }
                    }

                    rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("session:S1")).fetchSemanticsNodes().isNotEmpty() }
                    rule.onNodeWithTag("workspace:$win:$ws1").performClick()
                    rule.onNodeWithTag("session:S1").assertDoesNotExist()
                    assertEquals(setOf(workspaceFold(win, ws1)), Folds.get(ctx, studio))

                    // Дельта удаления папки (мягкое закрытие с 3-секундным Undo): свёртка НЕ должна удалиться.
                    mac.catalogOut!!(wrap("""{"epoch":"$epoch","kind":"workspace.removed","rev":1,"id":"$ws1"}"""))
                    rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("workspace:$win:$ws1")).fetchSemanticsNodes().isEmpty() }
                    assertEquals(setOf(workspaceFold(win, ws1)), Folds.get(ctx, studio))

                    // Undo на маке: папка возвращается с тем же UUID и остаётся свёрнутой.
                    mac.catalogOut!!(wrap("""{"epoch":"$epoch","kind":"workspace.added","rev":2,"index":0,"workspace":{"id":"$ws1","name":"Work"}}"""))
                    mac.catalogOut!!(wrap("""{"epoch":"$epoch","kind":"session.added","rev":3,"workspace":"$ws1","index":0,"session":{"id":"S1","lifecycle":"live","name":"alpha","primary":"P1","panes":[{"identity":"P1","daemon":"agterm-1"}]}}"""))
                    rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("workspace:$win:$ws1")).fetchSemanticsNodes().isNotEmpty() }
                    rule.onNodeWithTag("session:S1").assertDoesNotExist()
                    assertEquals(setOf(workspaceFold(win, ws1)), Folds.get(ctx, studio))

                    // Целый снимок без WS-1 (после переподписки окна на разрыве rev): теперь свёртка чистится.
                    val withoutWs1 = """{"epoch":"$epoch","kind":"snapshot","rev":10,"snapshot":{"catalogID":"C1","epoch":"$epoch","rev":10,"workspaces":[""" +
                        """{"id":"$ws2","name":"Other","sessions":[{"id":"S2","lifecycle":"live","name":"beta","primary":"P2","panes":[{"identity":"P2","daemon":"agterm-2"}]}]}]}}"""
                    mac.windowReply = {
                        listOf(
                            wrap("""{"hello":{"epoch":"$epoch","version":1},"kind":"hello"}"""),
                            wrap(withoutWs1),
                        )
                    }
                    mac.catalogOut!!(wrap("""{"epoch":"$epoch","kind":"catalog.skip","rev":9}"""))
                    rule.waitUntil(10_000) { Folds.get(ctx, studio).isEmpty() }
                    Folds.resetMemory(ctx)
                    assertEquals(emptySet<String>(), Folds.get(ctx, studio))
                } finally {
                    stream.stop()
                }
            }
        }
    }

    @Test fun partialUpdatesPreserveFoldsAndAuthoritativeWholeSnapshotPrunesRemovedWorkspaces() {
        val studio = host("Studio", "studio.example.ts.net", "Prune")
        val w1 = MacFeed.Window("WIN-1", "Office")
        val w2 = MacFeed.Window("WIN-2", "Home")
        val snap1 = CatalogSnapshot(
            epoch = "e1",
            rev = 2,
            workspaces = listOf(
                CatalogWorkspace("WS-ALIVE", "Alive", sessions = listOf(session("S1", "alpha"))),
                CatalogWorkspace("WS-EMPTY", "Empty", sessions = emptyList()),
            ),
        )
        val snap2 = CatalogSnapshot(
            epoch = "e2",
            rev = 1,
            workspaces = listOf(
                CatalogWorkspace("WS-OTHER", "Other", sessions = listOf(session("S2", "beta"))),
            ),
        )

        val initial = setOf(
            windowFold("WIN-2"),
            workspaceFold("WIN-1", "WS-ALIVE"),
            workspaceFold("WIN-1", "WS-EMPTY"),
            workspaceFold("WIN-1", "WS-DEAD"),
            workspaceFold("WIN-2", "WS-OTHER"),
        )
        Folds.set(ctx, studio, initial)

        var state by mutableStateOf(CatalogStream.State(status = CatalogStream.Status.Connecting))
        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                SessionsScreen(
                    title = studio.name,
                    state = state,
                    onOpen = {},
                    onRetry = {},
                    onForget = {},
                    initialFolded = Folds.get(ctx, studio),
                    onFolded = { Folds.set(ctx, studio, it) },
                )
            }
        }
        rule.waitForIdle()
        assertEquals(initial, Folds.get(ctx, studio))

        // Разрыв связи (stale / fresh=false) не удаляет ни одной свёртки.
        state = liveState(listOf(w1 to snap1), fresh = false, status = CatalogStream.Status.Retrying(UiText.raw("lost")))
        rule.waitForIdle()
        assertEquals(initial, Folds.get(ctx, studio))

        // Неполное переподключение (loading=true: WIN-1 ещё не прислало снимок, пришло только WIN-2):
        // свёртки WIN-1 и WIN-2 не удаляются.
        state = liveState(listOf(w2 to snap2), fresh = true, loading = true, wholeGen = 1)
        rule.waitForIdle()
        assertEquals(initial, Folds.get(ctx, studio))

        // Целый снимок WIN-1 при отказанном WIN-2: убирает только исчезнувший WS-DEAD в WIN-1,
        // сохраняет пустой WS-EMPTY и не трогает отказанный WIN-2 и его свёртки.
        state = liveState(listOf(w1 to snap1), fresh = true, loading = false, refused = listOf(w2 to UiText.raw("busy")), wholeGen = 2)
        rule.waitForIdle()
        val expected = setOf(
            windowFold("WIN-2"),
            workspaceFold("WIN-1", "WS-ALIVE"),
            workspaceFold("WIN-1", "WS-EMPTY"),
            workspaceFold("WIN-2", "WS-OTHER"),
        )
        assertEquals(expected, Folds.get(ctx, studio))
        Folds.resetMemory(ctx)
        assertEquals(expected, Folds.get(ctx, studio))

        // Прямая проверка чистой функции для неавторитетного и авторитетного обновления.
        assertEquals(initial, FoldKeys.pruneWorkspaces(initial, listOf(w1 to snap1, w2 to snap2), authoritative = false))
        assertEquals(expected, FoldKeys.pruneWorkspaces(initial, listOf(w1 to snap1, w2 to snap2), authoritative = true))
    }

    @Test fun removingAHostWithWatchServiceOffClearsAllPrefsAndPreservesOtherHostAndItsPendingIntent() {
        val store = HostStore(ctx)
        val hostA = host("Studio", "studio.example.ts.net", "HostA")
        val hostB = host("Air", "air.example.ts.net", "HostB")
        WatchService.setEnabled(ctx, false)
        assertFalse(WatchService.enabled(ctx))
        WatchService.channels(ctx)

        store.save(hostA)
        store.save(hostB)

        val sharedFolds = setOf(workspaceFold("WIN-1", "WS-1"), windowFold("WIN-1"))
        Folds.set(ctx, hostA, sharedFolds)
        Folds.set(ctx, hostB, sharedFolds)
        LastSeen.mark(ctx, hostA, 1_700_000_000_000L)
        LastSeen.mark(ctx, hostB, 1_700_000_123_000L)
        PanelPrefs.setFolded(ctx, hostA, false)
        PanelPrefs.setTab(ctx, hostA, "WIN-1")
        PanelPrefs.setFolded(ctx, hostB, false)
        PanelPrefs.setTab(ctx, hostB, "WIN-1")

        // Сначала публикуем B, потом A с тем же sessionId: PendingIntent A не должен перетирать цель уведомления B.
        val sharedAlert = AlertRules.Alert("SHARED-SESSION", "build", "WIN-1", "Q-1", "Ship?")
        WatchService.postAlert(ctx, hostB, sharedAlert)
        WatchService.postAlert(ctx, hostA, sharedAlert)

        val notifB = nm.activeNotifications.single { it.tag == WatchService.hostTag(hostB) }
        val notifA = nm.activeNotifications.single { it.tag == WatchService.hostTag(hostA) }
        assertNotEquals(notifB.notification.contentIntent, notifA.notification.contentIntent)
        assertEquals(WatchService.hostTag(hostB), shadowOf(notifB.notification.contentIntent).savedIntent.getStringExtra(WatchService.EXTRA_HOST))
        assertEquals(WatchService.hostTag(hostA), shadowOf(notifA.notification.contentIntent).savedIntent.getStringExtra(WatchService.EXTRA_HOST))

        store.remove(hostA)

        // Все следы hostA очищены: память, SharedPreferences и активные уведомления.
        assertEquals(emptySet<String>(), Folds.get(ctx, hostA))
        assertFalse(ctx.getSharedPreferences("folds", Context.MODE_PRIVATE).contains(hostA.streamKey))
        assertNull(LastSeen.get(ctx, hostA))
        assertFalse(ctx.getSharedPreferences("last_seen", Context.MODE_PRIVATE).contains(hostA.streamKey))
        assertTrue(PanelPrefs.folded(ctx, hostA))
        assertNull(PanelPrefs.tab(ctx, hostA))
        val panelPrefs = ctx.getSharedPreferences("panels", Context.MODE_PRIVATE)
        assertFalse(panelPrefs.contains("folded.${hostA.streamKey}"))
        assertFalse(panelPrefs.contains("tab.${hostA.streamKey}"))
        val remaining = nm.activeNotifications.filter { it.notification.channelId == WatchService.CH_WAITING }
        assertEquals(1, remaining.size)
        assertEquals(WatchService.hostTag(hostB), remaining.single().tag)
        // Выжившее уведомление hostB по-прежнему открывает hostB, а не забытый hostA.
        assertEquals(WatchService.hostTag(hostB), shadowOf(remaining.single().notification.contentIntent).savedIntent.getStringExtra(WatchService.EXTRA_HOST))

        // Все данные hostB остались нетронутыми.
        assertEquals(sharedFolds, Folds.get(ctx, hostB))
        assertEquals(1_700_000_123_000L, LastSeen.get(ctx, hostB))
        assertFalse(PanelPrefs.folded(ctx, hostB))
        assertEquals("WIN-1", PanelPrefs.tab(ctx, hostB))

        // Повторное добавление hostA начинается с чистого листа, без возврата старого состояния.
        store.save(hostA)
        Folds.resetMemory(ctx)
        assertEquals(emptySet<String>(), Folds.get(ctx, hostA))
        assertNull(LastSeen.get(ctx, hostA))
        assertTrue(PanelPrefs.folded(ctx, hostA))
        assertNull(PanelPrefs.tab(ctx, hostA))
    }

    // Активный наблюдатель и уходящие писатели экрана, застрявшие на моменте «Забыть» (и даже после повторного
    // добавления того же адреса), не могут показать уведомление или вернуть старые настройки.
    @Test fun liveWatcherAndTeardownWritersCannotRepostAlertsOrStalePrefsAcrossForgetAndReAdd() {
        val store = HostStore(ctx)
        WatchService.channels(ctx)
        val service = Robolectric.buildService(WatchService::class.java).create().get()

        FakeMac().use { mac ->
            val win = "7AD05211-9E89-434B-BA33-41F431BE096D"
            val epochStr = "E-WATCH.activity"
            mac.windowReply = {
                listOf(
                    """{"frame":{"hello":{"epoch":"$epochStr","version":1},"kind":"hello"},"kind":"catalog.window","window":"$win"}""",
                    """{"frame":{"epoch":"$epochStr","kind":"snapshot","rev":0,"snapshot":{"catalogID":"C1","epoch":"$epochStr","rev":0,"workspaces":[{"id":"WS-1","name":"Work","sessions":[{"id":"S-WAIT","lifecycle":"live","name":"deploy","primary":"P1","status":{"state":"blocked"},"panes":[{"identity":"P1","daemon":"agterm-1"}]}]}]}},"kind":"catalog.window","window":"$win"}""",
                )
            }
            loggedInTo(mac) {
                val hostA = Host("Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true)
                store.save(hostA)
                val oldEpoch = HostEpochs.current(ctx, hostA)!!

                Folds.set(ctx, hostA, setOf(workspaceFold(win, "WS-1")), oldEpoch)
                LastSeen.mark(ctx, hostA, 1_700_000_000_000L, oldEpoch)
                PanelPrefs.setFolded(ctx, hostA, false, oldEpoch)
                PanelPrefs.setTab(ctx, hostA, win, oldEpoch)

                val alertEntered = CountDownLatch(1)
                val releaseAlert = CountDownLatch(1)
                val alertFinished = CountDownLatch(1)
                val posted = AtomicBoolean(true)

                val watch = HostWatch(
                    connect = { HostLogin.open(hostA) },
                    onAlert = { alert ->
                        alertEntered.countDown()
                        releaseAlert.await(5, TimeUnit.SECONDS)
                        posted.set(WatchService.postAlert(ctx, hostA, alert, oldEpoch))
                        alertFinished.countDown()
                    },
                    assumeAway = true,
                )
                watch.start()
                try {
                    assertTrue("Live watcher did not reach onAlert", alertEntered.await(10, TimeUnit.SECONDS))

                    // «Забыть» и немедленное повторное добавление того же хоста, пока колбэк наблюдателя в полёте.
                    store.remove(hostA)
                    store.save(hostA)
                    val newEpoch = HostEpochs.current(ctx, hostA)!!
                    assertNotEquals(oldEpoch, newEpoch)

                    // Освобождаем задержанный колбэк наблюдателя и имитируем запоздалую запись уходящего экрана.
                    releaseAlert.countDown()
                    assertTrue(alertFinished.await(5, TimeUnit.SECONDS))
                    assertFalse(posted.get())

                    LastSeen.mark(ctx, hostA, 1_700_000_999_000L, oldEpoch)
                    Folds.set(ctx, hostA, setOf(workspaceFold(win, "WS-1")), oldEpoch)
                    PanelPrefs.setFolded(ctx, hostA, false, oldEpoch)
                    PanelPrefs.setTab(ctx, hostA, win, oldEpoch)

                    // Ни одного уведомления и ни одной старой настройки не вернулось.
                    assertTrue(nm.activeNotifications.none { it.tag == WatchService.hostTag(hostA) })
                    assertEquals(emptySet<String>(), Folds.get(ctx, hostA))
                    assertNull(LastSeen.get(ctx, hostA))
                    assertTrue(PanelPrefs.folded(ctx, hostA))
                    assertNull(PanelPrefs.tab(ctx, hostA))

                    // Новое поколение работает, а запоздалый settle старого поколения не снимает его уведомление.
                    val freshAlert = AlertRules.Alert("S-NEW", "fresh", win, null, null)
                    assertTrue(WatchService.postAlert(ctx, hostA, freshAlert, newEpoch))
                    service.settle(hostA, waiting = emptySet(), epoch = oldEpoch)
                    assertEquals(1, nm.activeNotifications.count { it.tag == WatchService.hostTag(hostA) })
                } finally {
                    releaseAlert.countDown()
                    watch.stop()
                }
            }
        }
    }

    // Пересопряжение legacy -> presence переносит настройки без сиротских ключей, а «Забыть» чистит всё;
    // замена адреса другим ключом хоста очищает прежние настройки и уведомления, не перенося их.
    @Test fun rePairingMigratesOrRetiresSupersededStreamKeyAndForgetLeavesNoOrphans() {
        val store = HostStore(ctx)
        WatchService.channels(ctx)
        val legacy = host("Studio", "studio.example.ts.net", "SameKey", presence = false)
        val presence = legacy.copy(presence = true)
        assertNotEquals(legacy.streamKey, presence.streamKey)

        store.save(legacy)
        val folds = setOf(workspaceFold("WIN-1", "WS-1"))
        Folds.set(ctx, legacy, folds)
        LastSeen.mark(ctx, legacy, 1_700_000_555_000L)
        PanelPrefs.setFolded(ctx, legacy, false)
        PanelPrefs.setTab(ctx, legacy, "WIN-1")

        // Пересопряжение того же мака с ключом presence переносит настройки и убирает старый streamKey.
        store.save(presence)
        assertEquals(folds, Folds.get(ctx, presence))
        assertEquals(1_700_000_555_000L, LastSeen.get(ctx, presence))
        assertFalse(PanelPrefs.folded(ctx, presence))
        assertEquals("WIN-1", PanelPrefs.tab(ctx, presence))
        assertFalse(ctx.getSharedPreferences("folds", Context.MODE_PRIVATE).contains(legacy.streamKey))
        assertFalse(ctx.getSharedPreferences("last_seen", Context.MODE_PRIVATE).contains(legacy.streamKey))
        assertFalse(ctx.getSharedPreferences("panels", Context.MODE_PRIVATE).contains("folded.${legacy.streamKey}"))
        assertFalse(ctx.getSharedPreferences("panels", Context.MODE_PRIVATE).contains("tab.${legacy.streamKey}"))

        // «Забыть» после пересопряжения не оставляет сиротских ключей ни для старого, ни для нового streamKey.
        store.remove(presence)
        assertFalse(ctx.getSharedPreferences("folds", Context.MODE_PRIVATE).contains(presence.streamKey))
        assertFalse(ctx.getSharedPreferences("last_seen", Context.MODE_PRIVATE).contains(presence.streamKey))
        assertFalse(ctx.getSharedPreferences("panels", Context.MODE_PRIVATE).contains("folded.${presence.streamKey}"))
        assertFalse(ctx.getSharedPreferences("panels", Context.MODE_PRIVATE).contains("tab.${presence.streamKey}"))

        // Замена того же адреса другим ключом хоста очищает прежние настройки и уведомления, не перенося их.
        store.save(presence)
        Folds.set(ctx, presence, folds)
        LastSeen.mark(ctx, presence, 1_700_000_777_000L)
        PanelPrefs.setFolded(ctx, presence, false)
        PanelPrefs.setTab(ctx, presence, "WIN-1")
        WatchService.postAlert(ctx, presence, AlertRules.Alert("S-OLD", "old", "WIN-1", null, null))

        val otherMachine = presence.copy(hostKey = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIExampleKeyDifferent")
        store.save(otherMachine)
        assertEquals(emptySet<String>(), Folds.get(ctx, otherMachine))
        assertNull(LastSeen.get(ctx, otherMachine))
        assertTrue(PanelPrefs.folded(ctx, otherMachine))
        assertNull(PanelPrefs.tab(ctx, otherMachine))
        assertTrue(nm.activeNotifications.none { it.tag == WatchService.hostTag(otherMachine) })
        assertFalse(ctx.getSharedPreferences("folds", Context.MODE_PRIVATE).contains(presence.streamKey))
    }

    @Test fun reAddingARemovedHostStartsSessionsScreenCleanWithoutStaleFolds() {
        val store = HostStore(ctx)
        val hostA = host("Studio", "studio.example.ts.net", "ReAdd")
        val w1 = MacFeed.Window("WIN-1", "Office")
        val snap = CatalogSnapshot(
            epoch = "e1",
            rev = 1,
            workspaces = listOf(CatalogWorkspace("WS-1", "Work", sessions = listOf(session("S1", "alpha")))),
        )
        val state = liveState(listOf(w1 to snap))
        store.save(hostA)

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

        rule.onNodeWithTag("workspace:WIN-1:WS-1").performClick()
        rule.onNodeWithTag("session:S1").assertDoesNotExist()

        store.remove(hostA)
        store.save(hostA)
        generation++
        rule.waitForIdle()

        // После удаления и повторного добавления папка снова раскрыта.
        rule.onNodeWithTag("session:S1").assertExists()
    }

    // W1 снимок -> дельта workspace.added X при ожидающем W2 -> сворачиваем X -> приходит W2 -> уход на терминал и возврат:
    // кэшированный старый снимок W1 не должен удалять свёртку новой папки X.
    @Test fun deltaAddedWorkspaceFoldSurvivesPendingWindowArrivalAndScreenNavigation() {
        val w1 = "11111111-1111-4111-8111-111111111111"
        val w2 = "22222222-2222-4222-8222-222222222222"
        val ws1 = "AAAAAAAA-AAAA-4AAA-8AAA-AAAAAAAAAAAA"
        val wsX = "BBBBBBBB-BBBB-4BBB-8BBB-BBBBBBBBBBBB"
        val ws2 = "CCCCCCCC-CCCC-4CCC-8CCC-CCCCCCCCCCCC"
        fun wrap(win: String, inner: String) = """{"frame":$inner,"kind":"catalog.window","window":"$win"}"""
        val w1Snap = """{"epoch":"E1","kind":"snapshot","rev":0,"snapshot":{"catalogID":"C1","epoch":"E1","rev":0,"workspaces":[""" +
            """{"id":"$ws1","name":"Main","sessions":[{"id":"S1","lifecycle":"live","name":"main-s","primary":"P1","panes":[{"identity":"P1","daemon":"agterm-1"}]}]}]}}"""
        val w2Snap = """{"epoch":"E2","kind":"snapshot","rev":0,"snapshot":{"catalogID":"C2","epoch":"E2","rev":0,"workspaces":[""" +
            """{"id":"$ws2","name":"Second","sessions":[{"id":"S2","lifecycle":"live","name":"sec-s","primary":"P2","panes":[{"identity":"P2","daemon":"agterm-2"}]}]}]}}"""

        FakeMac().use { mac ->
            mac.windowsReply = """{"kind":"catalog.windows","windows":[{"id":"$w1","name":"Win 1"},{"id":"$w2","name":"Win 2"}]}"""
            // W1 отдаёт снимок сразу, а W2 ждёт: пока W2 не ответило, loading == true.
            mac.windowReplyFor = { win ->
                if (win.equals(w1, ignoreCase = true)) {
                    listOf(wrap(w1, """{"hello":{"epoch":"E1","version":1},"kind":"hello"}"""), wrap(w1, w1Snap))
                } else {
                    emptyList()
                }
            }
            loggedInTo(mac) {
                val studio = Host("Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true)
                val stream = CatalogStream({ HostLogin.open(studio) }, onWholeSnapshot = { win, st, complete ->
                    Folds.onWholeSnapshot(ctx, studio, win, st, complete)
                })
                stream.start()
                try {
                    var onTerminal by mutableStateOf(false)
                    rule.setContent {
                        MaterialTheme(colorScheme = darkColorScheme()) {
                            val st by stream.state.collectAsState()
                            if (!onTerminal) {
                                SessionsScreen(
                                    title = studio.name,
                                    state = st,
                                    onOpen = {},
                                    onRetry = {},
                                    onForget = {},
                                    initialFolded = Folds.get(ctx, studio),
                                    foldedFlow = Folds.flow(ctx, studio),
                                    onFolded = { Folds.set(ctx, studio, it) },
                                )
                            }
                        }
                    }

                    rule.waitUntil(10_000) { stream.state.value.loading && stream.state.value.windows.size == 1 }

                    // Пока W2 ещё грузится, в W1 дельтой приходит новая папка WS-X; пользователь её сворачивает.
                    mac.catalogOut!!(wrap(w1, """{"epoch":"E1","kind":"workspace.added","rev":1,"index":1,"workspace":{"id":"$wsX","name":"Added"}}"""))
                    mac.catalogOut!!(wrap(w1, """{"epoch":"E1","kind":"session.added","rev":2,"workspace":"$wsX","index":0,"session":{"id":"SX","lifecycle":"live","name":"extra","primary":"PX","panes":[{"identity":"PX","daemon":"agterm-x"}]}}"""))
                    rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("workspace:$w1:$wsX")).fetchSemanticsNodes().isNotEmpty() }
                    rule.onNodeWithTag("workspace:$w1:$wsX").performClick()
                    rule.onNodeWithTag("session:SX").assertDoesNotExist()
                    assertEquals(setOf(workspaceFold(w1, wsX)), Folds.get(ctx, studio))

                    // Приходит полный снимок W2 (loading становится false): свёртка WS-X должна выжить.
                    mac.catalogOut!!(wrap(w2, """{"hello":{"epoch":"E2","version":1},"kind":"hello"}"""))
                    mac.catalogOut!!(wrap(w2, w2Snap))
                    rule.waitUntil(10_000) { !stream.state.value.loading && stream.state.value.windows.size == 2 }
                    rule.waitForIdle()
                    assertEquals(setOf(workspaceFold(w1, wsX)), Folds.get(ctx, studio))
                    rule.onNodeWithTag("session:SX").assertDoesNotExist()

                    // Уход на экран терминала и возврат обратно при том же живом потоке каталога: свёртка WS-X цела.
                    onTerminal = true
                    rule.waitForIdle()
                    onTerminal = false
                    rule.waitForIdle()
                    rule.onNodeWithTag("workspace:$w1:$wsX").assertExists()
                    rule.onNodeWithTag("session:SX").assertDoesNotExist()
                    assertEquals(setOf(workspaceFold(w1, wsX)), Folds.get(ctx, studio))

                    // Дельта удаления + Undo на WS-X также сохраняют свёртку.
                    mac.catalogOut!!(wrap(w1, """{"epoch":"E1","kind":"workspace.removed","rev":3,"id":"$wsX"}"""))
                    rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("workspace:$w1:$wsX")).fetchSemanticsNodes().isEmpty() }
                    assertEquals(setOf(workspaceFold(w1, wsX)), Folds.get(ctx, studio))
                    mac.catalogOut!!(wrap(w1, """{"epoch":"E1","kind":"workspace.added","rev":4,"index":1,"workspace":{"id":"$wsX","name":"Added"}}"""))
                    mac.catalogOut!!(wrap(w1, """{"epoch":"E1","kind":"session.added","rev":5,"workspace":"$wsX","index":0,"session":{"id":"SX","lifecycle":"live","name":"extra","primary":"PX","panes":[{"identity":"PX","daemon":"agterm-x"}]}}"""))
                    rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("workspace:$w1:$wsX")).fetchSemanticsNodes().isNotEmpty() }
                    rule.onNodeWithTag("session:SX").assertDoesNotExist()

                    // Последующий целый снимок W1 без WS-X чистит свёртку.
                    mac.windowReplyFor = { win ->
                        if (win.equals(w1, ignoreCase = true)) {
                            listOf(wrap(w1, """{"hello":{"epoch":"E1","version":1},"kind":"hello"}"""), wrap(w1, w1Snap))
                        } else emptyList()
                    }
                    mac.catalogOut!!(wrap(w1, """{"epoch":"E1","kind":"catalog.skip","rev":99}"""))
                    rule.waitUntil(10_000) { Folds.get(ctx, studio).isEmpty() }
                } finally {
                    stream.stop()
                }
            }
        }
    }

    // Разворачивание одного совпадения старого имени папки во время неполной загрузки не раскрывает
    // остальные совпадения (уже видимые или пришедшие позже) и переживает миграцию и перезапуск.
    @Test fun unfoldingOneLegacyTitleMatchDuringPartialLoadKeepsOtherMatchesFoldedThroughMigrationAndRestart() {
        val studio = host("Studio", "studio.example.ts.net", "LegacyPartial")
        val w1 = MacFeed.Window("WIN-1", "Office")
        val w2 = MacFeed.Window("WIN-2", "Home")
        val snap1 = CatalogSnapshot(
            epoch = "e1",
            rev = 1,
            workspaces = listOf(
                CatalogWorkspace("WS-1", "Work", sessions = listOf(session("S1", "alpha"))),
                CatalogWorkspace("WS-2", "Work", sessions = listOf(session("S2", "beta"))),
            ),
        )
        val snap2 = CatalogSnapshot(
            epoch = "e2",
            rev = 1,
            workspaces = listOf(
                CatalogWorkspace("WS-3", "Work", sessions = listOf(session("S3", "gamma"))),
            ),
        )

        ctx.getSharedPreferences("folds", Context.MODE_PRIVATE).edit()
            .putStringSet(studio.streamKey, setOf("Work")).commit()
        Folds.resetMemory(ctx)

        var state by mutableStateOf(liveState(listOf(w1 to snap1), fresh = true, loading = true, wholeGen = 1))
        var generation by mutableIntStateOf(0)

        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                key(generation) {
                    SessionsScreen(
                        title = studio.name,
                        state = state,
                        onOpen = {},
                        onRetry = {},
                        onForget = {},
                        initialFolded = Folds.get(ctx, studio),
                        onFolded = { Folds.set(ctx, studio, it) },
                    )
                }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("session:S1").assertDoesNotExist()
        rule.onNodeWithTag("session:S2").assertDoesNotExist()

        // Во время неполной загрузки раскрываем только WIN-1/WS-1: WIN-1/WS-2 остаётся свёрнутой,
        // а старый ключ «Work» сохраняется для ещё не загруженного WIN-2.
        rule.onNodeWithTag("workspace:WIN-1:WS-1").performClick()
        rule.onNodeWithTag("session:S1").assertExists()
        rule.onNodeWithTag("session:S2").assertDoesNotExist()
        assertTrue("Work" in Folds.get(ctx, studio))

        // Приходит полный снимок всех окон: WS-2 и WS-3 остаются свёрнутыми под UUID, WS-1 остаётся раскрытой,
        // а «Work» и временное исключение удаляются.
        state = liveState(listOf(w1 to snap1, w2 to snap2), fresh = true, loading = false, wholeGen = 2)
        rule.waitForIdle()
        val expected = setOf(workspaceFold("WIN-1", "WS-2"), workspaceFold("WIN-2", "WS-3"))
        assertEquals(expected, Folds.get(ctx, studio))
        rule.onNodeWithTag("session:S1").assertExists()
        rule.onNodeWithTag("session:S2").assertDoesNotExist()
        rule.onNodeWithTag("session:S3").assertDoesNotExist()

        // Перезапуск из SharedPreferences подтверждает, что WS-2 и WS-3 свёрнуты, а WS-1 раскрыта.
        Folds.resetMemory(ctx)
        generation++
        rule.waitForIdle()
        rule.onNodeWithTag("session:S1").assertExists()
        rule.onNodeWithTag("session:S2").assertDoesNotExist()
        rule.onNodeWithTag("session:S3").assertDoesNotExist()
    }

    // Настоящая WatchService после «Забыть» и повторного добавления открывает свежий поток каталога
    // и не читает старый (даже если его держит прошлый подписчик), а переименование в MainActivity не течёт ссылками.
    @Test fun actualWatchServiceUsesFreshCatalogAcrossRemoveAndReAddAndRenameDoesNotLeakRef() {
        val store = HostStore(ctx)
        WatchService.channels(ctx)
        val win = "7AD05211-9E89-434B-BA33-41F431BE096D"
        val blockedSnap = listOf(
            """{"frame":{"hello":{"epoch":"E-OLD","version":1},"kind":"hello"},"kind":"catalog.window","window":"$win"}""",
            """{"frame":{"epoch":"E-OLD","kind":"snapshot","rev":0,"snapshot":{"catalogID":"C1","epoch":"E-OLD","rev":0,"workspaces":[{"id":"WS-1","name":"Work","sessions":[{"id":"S-OLD","lifecycle":"live","name":"stale","primary":"P1","status":{"state":"blocked"},"panes":[{"identity":"P1","daemon":"agterm-1"}]}]}]}},"kind":"catalog.window","window":"$win"}""",
        )
        val idleSnap = listOf(
            """{"frame":{"hello":{"epoch":"E-NEW","version":1},"kind":"hello"},"kind":"catalog.window","window":"$win"}""",
            """{"frame":{"epoch":"E-NEW","kind":"snapshot","rev":0,"snapshot":{"catalogID":"C1","epoch":"E-NEW","rev":0,"workspaces":[{"id":"WS-1","name":"Work","sessions":[{"id":"S-CLEAN","lifecycle":"live","name":"clean","primary":"P1","panes":[{"identity":"P1","daemon":"agterm-1"}]}]}]}},"kind":"catalog.window","window":"$win"}""",
        )

        FakeMac().use { mac ->
            mac.windowReply = { blockedSnap }
            loggedInTo(mac) {
                val hostA = Host("Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true)
                store.save(hostA)
                val oldEpoch = HostEpochs.current(ctx, hostA)!!
                val oldKey = CatalogHub.keyFor(hostA.streamKey, oldEpoch)
                val heldOldStream = CatalogHub.shared.acquire(oldKey) { HostLogin.open(hostA) }
                try {
                    rule.waitUntil(10_000) { heldOldStream.state.value.rows.any { it is SessionRow.Item && it.session.id == "S-OLD" } }

                    // Меняем ответ мака на чистый каталог без blocked-сессий, забываем и снова добавляем хост,
                    // пока старый подписчик всё ещё держит heldOldStream.
                    mac.windowReply = { idleSnap }
                    store.remove(hostA)
                    store.save(hostA)
                    val newEpoch = HostEpochs.current(ctx, hostA)!!
                    assertNotEquals(oldEpoch, newEpoch)

                    val controller = Robolectric.buildService(
                        WatchService::class.java,
                        Intent(ctx, WatchService::class.java).putExtra(WatchService.EXTRA_ASSUME_AWAY, true),
                    ).create().startCommand(0, 1)
                    try {
                        rule.waitUntil(10_000) { mac.subscribes.get() >= 2 }
                        val newKey = CatalogHub.keyFor(hostA.streamKey, newEpoch)
                        val newStream = CatalogHub.shared.acquire(newKey) { HostLogin.open(hostA) }
                        try {
                            assertNotSame(heldOldStream, newStream)
                            rule.waitUntil(10_000) { newStream.state.value.rows.any { it is SessionRow.Item && it.session.id == "S-CLEAN" } }
                            assertTrue(nm.activeNotifications.none { it.notification.channelId == WatchService.CH_WAITING })
                        } finally {
                            CatalogHub.shared.release(newKey, newStream)
                        }
                    } finally {
                        controller.destroy()
                    }
                } finally {
                    CatalogHub.shared.release(oldKey, heldOldStream)
                }
            }
        }
    }

    // Удаление устаревшим значением Host (до переименования или до замены по тому же адресу) не сбрасывает
    // поколение, настройки и уведомления актуального хоста: хранилище и HostEpochs остаются согласованы.
    @Test fun removingStaleHostAfterRenameOrEndpointReplacementLeavesActiveHostAndEpochIntact() {
        val store = HostStore(ctx)
        WatchService.channels(ctx)
        val original = host("Old Name", "studio.example.ts.net", "Key1")
        store.save(original)
        val epochBeforeRename = HostEpochs.current(ctx, original)!!

        val folds = setOf(workspaceFold("WIN-1", "WS-1"))
        Folds.set(ctx, original, folds, epochBeforeRename)
        LastSeen.mark(ctx, original, 1_700_000_111_000L, epochBeforeRename)
        PanelPrefs.setFolded(ctx, original, false, epochBeforeRename)
        PanelPrefs.setTab(ctx, original, "WIN-1", epochBeforeRename)
        WatchService.postAlert(ctx, original, AlertRules.Alert("S1", "work", "WIN-1", null, null), epochBeforeRename)

        val renamed = original.copy(name = "New Name")
        store.save(renamed)
        assertEquals(epochBeforeRename, HostEpochs.current(ctx, renamed))

        // Передаём устаревшее значение до переименования: актуальный хост и его состояние не должны пострадать.
        store.remove(original)
        assertEquals(listOf(renamed), store.all())
        assertEquals(epochBeforeRename, HostEpochs.current(ctx, renamed))
        assertEquals(folds, Folds.get(ctx, renamed))
        assertEquals(1_700_000_111_000L, LastSeen.get(ctx, renamed))
        assertFalse(PanelPrefs.folded(ctx, renamed))
        assertEquals("WIN-1", PanelPrefs.tab(ctx, renamed))
        assertEquals(1, nm.activeNotifications.count { WatchService.matchesHostTag(it.tag, renamed) })

        // Заменяем хост другим ключом по тому же адресу и пробуем удалить старой записью: новый хост цел.
        val replaced = renamed.copy(hostKey = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIExampleKey2")
        store.save(replaced)
        val newEpoch = HostEpochs.current(ctx, replaced)!!
        Folds.set(ctx, replaced, setOf(workspaceFold("WIN-2", "WS-2")), newEpoch)
        LastSeen.mark(ctx, replaced, 1_700_000_222_000L, newEpoch)
        PanelPrefs.setTab(ctx, replaced, "WIN-2", newEpoch)
        WatchService.postAlert(ctx, replaced, AlertRules.Alert("S2", "fresh", "WIN-2", null, null), newEpoch)

        store.remove(renamed)
        assertEquals(listOf(replaced), store.all())
        assertEquals(newEpoch, HostEpochs.current(ctx, replaced))
        assertEquals(setOf(workspaceFold("WIN-2", "WS-2")), Folds.get(ctx, replaced))
        assertEquals(1_700_000_222_000L, LastSeen.get(ctx, replaced))
        assertEquals("WIN-2", PanelPrefs.tab(ctx, replaced))
        assertEquals(1, nm.activeNotifications.count { WatchService.matchesHostTag(it.tag, replaced) })
    }

    // При пересборке наблюдателей без смены поколения хоста (например, добавили другой хост или переименовали)
    // колбэк старого наблюдателя не может ни показать уведомление, ни снять уведомление нового наблюдателя.
    @Test fun replacedWatcherWithSameHostEpochCannotRepostOrSettleReplacementNotifications() {
        val store = HostStore(ctx)
        WatchService.channels(ctx)
        val hostA = host("Studio", "studio.example.ts.net", "WatchA")
        val hostB = host("Air", "air.example.ts.net", "WatchB")
        store.save(hostA)
        val epochA = HostEpochs.current(ctx, hostA)!!

        val captured = mutableListOf<Triple<Host, Long, Long>>()
        val controller = Robolectric.buildService(WatchService::class.java).create()
        val service = controller.get()
        service.watchFactory = { h, epoch, gen, _ ->
            captured += Triple(h, epoch, gen)
            HostWatch(connect = { error("unused") }, onAlert = {}, acquire = { CatalogStream({ error("unused") }) }, release = {})
        }
        try {
            controller.startCommand(0, 1)
            val (_, oldEpoch, oldGen) = captured.single { it.first == hostA }
            assertEquals(epochA, oldEpoch)

            // Добавляем второй хост и перезапускаем службу: наблюдатель hostA пересобран, но epochA прежний.
            store.save(hostB)
            controller.startCommand(0, 2)
            assertEquals(epochA, HostEpochs.current(ctx, hostA))
            val (_, newEpoch, newGen) = captured.last { it.first == hostA }
            assertEquals(epochA, newEpoch)
            assertNotEquals(oldGen, newGen)

            // Новый наблюдатель показывает уведомление hostA.
            assertTrue(service.postFromWatch(hostA, AlertRules.Alert("S-LIVE", "live", "WIN-1", null, null), newEpoch, newGen))

            // Задержанный колбэк старого наблюдателя с тем же epochA не может ни добавить, ни снять уведомления.
            assertFalse(service.postFromWatch(hostA, AlertRules.Alert("S-STALE", "stale", "WIN-1", null, null), oldEpoch, oldGen))
            assertFalse(service.settleFromWatch(hostA, waiting = emptySet(), epoch = oldEpoch, watchGen = oldGen))
            val active = nm.activeNotifications.filter { WatchService.matchesHostTag(it.tag, hostA) }
            assertEquals(listOf("S-LIVE"), active.map { it.notification.extras.getString(WatchService.EXTRA_SESSION) })

            // После onDestroy текущий наблюдатель тоже отозван.
            controller.destroy()
            assertFalse(service.postFromWatch(hostA, AlertRules.Alert("S-AFTER", "after", "WIN-1", null, null), newEpoch, newGen))
            assertFalse(service.settleFromWatch(hostA, waiting = emptySet(), epoch = newEpoch, watchGen = newGen))
        } finally {
            runCatching { controller.destroy() }
        }
    }

    // Пересопряжение с разным регистром DNS-имени сохраняет маршрутизацию старого уведомления,
    // а «Забыть» снимает уведомление и со старым сырым регистром тега, не трогая другой хост.
    @Test fun caseOnlyRePairRetainsRoutingAndForgetClearsOldRawCaseNotificationWithoutTouchingOtherHost() {
        val store = HostStore(ctx)
        WatchService.channels(ctx)
        val upperHost = host("Studio", "Studio.Example.ts.net", "CaseKey", presence = false)
        val lowerHost = upperHost.copy(address = "studio.example.ts.net", presence = true)
        val otherHost = host("Air", "air.example.ts.net", "OtherKey", presence = true)

        store.save(upperHost)
        store.save(otherHost)

        // Старое уведомление до обновления с сырым смешанным регистром тега + уведомление другого хоста с тем же sessionId.
        val rawUpperTag = "${upperHost.user}@${upperHost.address}:${upperHost.port}"
        val rawNotif = Notification.Builder(ctx, WatchService.CH_WAITING)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle("Studio: build")
            .setExtras(android.os.Bundle().apply { putString(WatchService.EXTRA_SESSION, "SHARED-SESSION") })
            .build()
        nm.notify(rawUpperTag, "SHARED-SESSION".hashCode(), rawNotif)
        WatchService.postAlert(ctx, otherHost, AlertRules.Alert("SHARED-SESSION", "build", "WIN-1", null, null))

        // Пересопряжение legacy -> presence с другим регистром DNS-имени.
        store.save(lowerHost)
        assertTrue(WatchService.matchesHostTag(rawUpperTag, lowerHost))
        assertFalse(WatchService.matchesHostTag(rawUpperTag, otherHost))

        // Следующее уведомление той же сессии под каноническим тегом снимает старый mixed-case дубль,
        // оставляя ровно одно уведомление для Studio и не трогая otherHost с тем же sessionId.
        WatchService.postAlert(ctx, lowerHost, AlertRules.Alert("SHARED-SESSION", "build", "WIN-1", null, null))
        val studioAfterPost = nm.activeNotifications.filter { WatchService.matchesHostTag(it.tag, lowerHost) }
        assertEquals(listOf(WatchService.hostTag(lowerHost)), studioAfterPost.map { it.tag })
        assertEquals(1, nm.activeNotifications.count { WatchService.matchesHostTag(it.tag, otherHost) })

        // Дополнительно кладём старое сырое уведомление для второй сессии и проверяем, что «Забыть» снимает оба, не трогая otherHost.
        nm.notify(rawUpperTag, "EXTRA-SESSION".hashCode(), Notification.Builder(ctx, WatchService.CH_WAITING)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle("Studio: extra")
            .setExtras(android.os.Bundle().apply { putString(WatchService.EXTRA_SESSION, "EXTRA-SESSION") })
            .build())
        store.remove(lowerHost)
        val remaining = nm.activeNotifications.filter { it.notification.channelId == WatchService.CH_WAITING }
        assertEquals(1, remaining.size)
        assertEquals(WatchService.hostTag(otherHost), remaining.single().tag)
    }

    // Forget и пересопряжение не блокируют вызывающий поток и чужие хосты, пока SSH CHANNEL_OPEN завис на маке;
    // выведенный поток больше нельзя оживить через retryNow.
    @Test fun forgetAndRePairFinishImmediatelyWhileSshChannelOpenIsHeldAndDoNotBlockOtherHost() {
        val store = HostStore(ctx)
        WatchService.channels(ctx)
        val hostB = host("Air", "air.example.ts.net", "UnblockedB")
        store.save(hostB)

        FakeMac().use { mac ->
            val openEntered = CountDownLatch(1)
            val releaseOpen = CountDownLatch(1)
            val serverClosed = CountDownLatch(1)
            mac.channelOpenEntered = openEntered
            mac.releaseChannelOpen = releaseOpen
            mac.sessionClosed = serverClosed
            loggedInTo(mac) {
                val hostA = Host("Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = false)
                store.save(hostA)
                val epochA = HostEpochs.current(ctx, hostA)!!
                Folds.set(ctx, hostA, setOf(workspaceFold("WIN-1", "WS-1")), epochA)
                LastSeen.mark(ctx, hostA, 1_700_000_000_000L, epochA)
                PanelPrefs.setTab(ctx, hostA, "WIN-1", epochA)
                WatchService.postAlert(ctx, hostA, AlertRules.Alert("S-1", "s", "WIN-1", null, null), epochA)

                val keyA = CatalogHub.keyFor(hostA.streamKey, epochA)
                val streamA = CatalogHub.shared.acquire(keyA) { HostLogin.open(hostA) }
                try {
                    assertTrue("SSH channel OPEN did not start", openEntered.await(10, TimeUnit.SECONDS))

                    // Forget должен завершиться мгновенно, пока SSH OPEN ещё удерживается на сервере.
                    val startNs = System.nanoTime()
                    assertTrue(store.remove(hostA, expectedEpoch = epochA))
                    val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
                    assertTrue("Forget blocked on held SSH OPEN (${elapsedMs}ms)", elapsedMs < 2_000)
                    assertEquals(emptySet<String>(), Folds.get(ctx, hostA))
                    assertNull(LastSeen.get(ctx, hostA))
                    assertNull(PanelPrefs.tab(ctx, hostA))
                    assertTrue(nm.activeNotifications.none { WatchService.matchesHostTag(it.tag, hostA) })

                    // Операции другого хоста не ждут зависшего SSH OPEN.
                    val epochB = HostEpochs.current(ctx, hostB)!!
                    Folds.set(ctx, hostB, setOf(workspaceFold("WIN-B", "WS-B")), epochB)
                    LastSeen.mark(ctx, hostB, 1_700_000_500_000L, epochB)
                    WatchService.postAlert(ctx, hostB, AlertRules.Alert("S-B", "b", "WIN-B", null, null), epochB)
                    assertEquals(setOf(workspaceFold("WIN-B", "WS-B")), Folds.get(ctx, hostB))
                    assertEquals(1, nm.activeNotifications.count { WatchService.matchesHostTag(it.tag, hostB) })

                    // До снятия серверной задвижки старый рабочий поток и SSH-сессия на сервере уже должны завершиться.
                    streamA.worker?.join(5_000)
                    assertFalse("Retired catalog worker stayed alive", streamA.worker?.isAlive == true)
                    assertTrue("Server SSH session did not close on transport abort", serverClosed.await(5, TimeUnit.SECONDS))

                    // Выведенный поток нельзя оживить повторным retryNow.
                    val subscribesBefore = mac.subscribes.get()
                    streamA.retryNow()
                    assertEquals(subscribesBefore, mac.subscribes.get())
                } finally {
                    releaseOpen.countDown()
                }
            }
        }

        // Пересопряжение legacy -> presence при зависшем SSH OPEN тоже завершается мгновенно и переносит настройки.
        FakeMac().use { mac ->
            val openEntered = CountDownLatch(1)
            val releaseOpen = CountDownLatch(1)
            mac.channelOpenEntered = openEntered
            mac.releaseChannelOpen = releaseOpen
            loggedInTo(mac) {
                val legacy = Host("Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = false)
                store.save(legacy)
                val legacyEpoch = HostEpochs.current(ctx, legacy)!!
                Folds.set(ctx, legacy, setOf(workspaceFold("WIN-1", "WS-1")), legacyEpoch)
                val legacyKey = CatalogHub.keyFor(legacy.streamKey, legacyEpoch)
                CatalogHub.shared.acquire(legacyKey) { HostLogin.open(legacy) }
                try {
                    assertTrue("SSH channel OPEN did not start", openEntered.await(10, TimeUnit.SECONDS))
                    val upgraded = legacy.copy(presence = true)
                    val startNs = System.nanoTime()
                    store.save(upgraded)
                    val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
                    assertTrue("Re-pair blocked on held SSH OPEN (${elapsedMs}ms)", elapsedMs < 2_000)
                    assertEquals(setOf(workspaceFold("WIN-1", "WS-1")), Folds.get(ctx, upgraded))
                    assertFalse(ctx.getSharedPreferences("folds", Context.MODE_PRIVATE).contains(legacy.streamKey))
                } finally {
                    releaseOpen.countDown()
                }
            }
        }
    }

    // Старая свёртка по имени «Build» переживает переименование папки A -> «Ops» во время ожидания W2,
    // а явно раскрытая папка B (open override) остаётся раскрытой после переименования, прихода W2 и перезапуска.
    @Test fun legacyTitleFoldSurvivesWorkspaceRenameDuringPartialLoadAndRespectsOpenOverride() {
        val w1 = "11111111-1111-4111-8111-111111111111"
        val w2 = "22222222-2222-4222-8222-222222222222"
        val wsA = "AAAAAAAA-AAAA-4AAA-8AAA-AAAAAAAAAAAA"
        val wsB = "BBBBBBBB-BBBB-4BBB-8BBB-BBBBBBBBBBBB"
        val wsC = "CCCCCCCC-CCCC-4CCC-8CCC-CCCCCCCCCCCC"
        fun wrap(win: String, inner: String) = """{"frame":$inner,"kind":"catalog.window","window":"$win"}"""
        val w1Snap = """{"epoch":"E1","kind":"snapshot","rev":0,"snapshot":{"catalogID":"C1","epoch":"E1","rev":0,"workspaces":[""" +
            """{"id":"$wsA","name":"Build","sessions":[{"id":"SA","lifecycle":"live","name":"sa","primary":"PA","panes":[{"identity":"PA","daemon":"agterm-a"}]}]},""" +
            """{"id":"$wsB","name":"Build","sessions":[{"id":"SB","lifecycle":"live","name":"sb","primary":"PB","panes":[{"identity":"PB","daemon":"agterm-b"}]}]}]}}"""
        val w2Snap = """{"epoch":"E2","kind":"snapshot","rev":0,"snapshot":{"catalogID":"C2","epoch":"E2","rev":0,"workspaces":[""" +
            """{"id":"$wsC","name":"Build","sessions":[{"id":"SC","lifecycle":"live","name":"sc","primary":"PC","panes":[{"identity":"PC","daemon":"agterm-c"}]}]}]}}"""

        FakeMac().use { mac ->
            mac.windowsReply = """{"kind":"catalog.windows","windows":[{"id":"$w1","name":"Win 1"},{"id":"$w2","name":"Win 2"}]}"""
            mac.windowReplyFor = { win ->
                if (win.equals(w1, ignoreCase = true)) {
                    listOf(wrap(w1, """{"hello":{"epoch":"E1","version":1},"kind":"hello"}"""), wrap(w1, w1Snap))
                } else emptyList()
            }
            loggedInTo(mac) {
                val studio = Host("Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true)
                ctx.getSharedPreferences("folds", Context.MODE_PRIVATE).edit()
                    .putStringSet(studio.streamKey, setOf("Build")).commit()
                Folds.resetMemory(ctx)

                val stream = CatalogStream({ HostLogin.open(studio) }, onWholeSnapshot = { win, st, complete ->
                    Folds.onWholeSnapshot(ctx, studio, win, st, complete)
                })
                stream.start()
                try {
                    var generation by mutableIntStateOf(0)
                    rule.setContent {
                        MaterialTheme(colorScheme = darkColorScheme()) {
                            val st by stream.state.collectAsState()
                            key(generation) {
                                SessionsScreen(
                                    title = studio.name,
                                    state = st,
                                    onOpen = {},
                                    onRetry = {},
                                    onForget = {},
                                    initialFolded = Folds.get(ctx, studio),
                                    foldedFlow = Folds.flow(ctx, studio),
                                    onFolded = { Folds.set(ctx, studio, it) },
                                )
                            }
                        }
                    }

                    // W1 пришло (W2 ещё ждёт): обе папки «Build» свёрнуты, UUID-свёртки уже материализованы.
                    rule.waitUntil(10_000) { stream.state.value.loading && stream.state.value.windows.size == 1 }
                    rule.waitForIdle()
                    rule.onNodeWithTag("session:SA").assertDoesNotExist()
                    rule.onNodeWithTag("session:SB").assertDoesNotExist()

                    // Раскрываем только WS-B (фиксируется open override), оставляя WS-A свёрнутой.
                    rule.onNodeWithTag("workspace:$w1:$wsB").performClick()
                    rule.onNodeWithTag("session:SB").assertExists()
                    rule.onNodeWithTag("session:SA").assertDoesNotExist()

                    // Пока W2 ещё не загрузилось, обе папки переименовываются дельтой: WS-A -> Ops, WS-B -> OpenOps.
                    mac.catalogOut!!(wrap(w1, """{"epoch":"E1","kind":"workspace.changed","rev":1,"id":"$wsA","name":"Ops"}"""))
                    mac.catalogOut!!(wrap(w1, """{"epoch":"E1","kind":"workspace.changed","rev":2,"id":"$wsB","name":"OpenOps"}"""))
                    rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("workspace:$w1:$wsA")).fetchSemanticsNodes().isNotEmpty() &&
                        stream.state.value.windows.first().second.workspaces.first().name == "Ops" }
                    rule.waitForIdle()
                    rule.onNodeWithText("Ops").assertExists()
                    rule.onNodeWithTag("session:SA").assertDoesNotExist()
                    rule.onNodeWithTag("session:SB").assertExists()

                    // Приходит W2: миграция завершается, «Build» и open override уходят, WS-A и WS-C свёрнуты, WS-B раскрыта.
                    mac.catalogOut!!(wrap(w2, """{"hello":{"epoch":"E2","version":1},"kind":"hello"}"""))
                    mac.catalogOut!!(wrap(w2, w2Snap))
                    rule.waitUntil(10_000) { !stream.state.value.loading && "Build" !in Folds.get(ctx, studio) }
                    rule.waitForIdle()
                    val expected = setOf(workspaceFold(w1, wsA), workspaceFold(w2, wsC))
                    assertEquals(expected, Folds.get(ctx, studio))
                    rule.onNodeWithTag("session:SA").assertDoesNotExist()
                    rule.onNodeWithTag("session:SB").assertExists()
                    rule.onNodeWithTag("session:SC").assertDoesNotExist()

                    // Перезапуск экрана из SharedPreferences сохраняет то же состояние.
                    Folds.resetMemory(ctx)
                    generation++
                    rule.waitForIdle()
                    assertEquals(expected, Folds.get(ctx, studio))
                    rule.onNodeWithText("Ops").assertExists()
                    rule.onNodeWithTag("session:SA").assertDoesNotExist()
                    rule.onNodeWithTag("session:SB").assertExists()
                    rule.onNodeWithTag("session:SC").assertDoesNotExist()
                } finally {
                    stream.stop()
                }
            }
        }
    }

    // Пропуск папки в целом снимке, пока список не открыт (или пока грузится W2), сразу чистит свёртку,
    // даже если до возврата на экран дельта снова добавит тот же UUID; обычные дельты сессий не трогают foldWindows.
    @Test fun wholeOmissionThenSameUuidReAddWhileAwayFromListPrunesFoldUnlikeDeltaUndo() {
        val w1 = "11111111-1111-4111-8111-111111111111"
        val w2 = "22222222-2222-4222-8222-222222222222"
        val ws1 = "AAAAAAAA-AAAA-4AAA-8AAA-AAAAAAAAAAAA"
        val wsX = "BBBBBBBB-BBBB-4BBB-8BBB-BBBBBBBBBBBB"
        fun wrap(win: String, inner: String) = """{"frame":$inner,"kind":"catalog.window","window":"$win"}"""
        val w1WithX = """{"epoch":"E1","kind":"snapshot","rev":0,"snapshot":{"catalogID":"C1","epoch":"E1","rev":0,"workspaces":[""" +
            """{"id":"$ws1","name":"Main","sessions":[{"id":"S1","lifecycle":"live","name":"s1","primary":"P1","panes":[{"identity":"P1","daemon":"agterm-1"}]}]},""" +
            """{"id":"$wsX","name":"Ephemeral","sessions":[{"id":"SX","lifecycle":"live","name":"sx","primary":"PX","panes":[{"identity":"PX","daemon":"agterm-x"}]}]}]}}"""
        val w1WithoutX = """{"epoch":"E1","kind":"snapshot","rev":10,"snapshot":{"catalogID":"C1","epoch":"E1","rev":10,"workspaces":[""" +
            """{"id":"$ws1","name":"Main","sessions":[{"id":"S1","lifecycle":"live","name":"s1","primary":"P1","panes":[{"identity":"P1","daemon":"agterm-1"}]}]}]}}"""

        FakeMac().use { mac ->
            mac.windowsReply = """{"kind":"catalog.windows","windows":[{"id":"$w1","name":"Win 1"},{"id":"$w2","name":"Win 2"}]}"""
            // W2 остаётся в ожидании (loading = true), чтобы заодно проверить немедленную чистку W1 при загрузке W2.
            mac.windowReplyFor = { win ->
                if (win.equals(w1, ignoreCase = true)) {
                    listOf(wrap(w1, """{"hello":{"epoch":"E1","version":1},"kind":"hello"}"""), wrap(w1, w1WithX))
                } else emptyList()
            }
            loggedInTo(mac) {
                val studio = Host("Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true)
                val stream = CatalogStream({ HostLogin.open(studio) }, onWholeSnapshot = { win, st, complete ->
                    Folds.onWholeSnapshot(ctx, studio, win, st, complete)
                })
                stream.start()
                try {
                    var onList by mutableStateOf(true)
                    rule.setContent {
                        MaterialTheme(colorScheme = darkColorScheme()) {
                            val st by stream.state.collectAsState()
                            if (onList) {
                                SessionsScreen(
                                    title = studio.name,
                                    state = st,
                                    onOpen = {},
                                    onRetry = {},
                                    onForget = {},
                                    initialFolded = Folds.get(ctx, studio),
                                    foldedFlow = Folds.flow(ctx, studio),
                                    onFolded = { Folds.set(ctx, studio, it) },
                                )
                            }
                        }
                    }

                    rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("workspace:$w1:$wsX")).fetchSemanticsNodes().isNotEmpty() }
                    rule.onNodeWithTag("workspace:$w1:$wsX").performClick()
                    rule.onNodeWithTag("session:SX").assertDoesNotExist()
                    assertEquals(setOf(workspaceFold(w1, wsX)), Folds.get(ctx, studio))

                    // Обычная дельта сессии не пересобирает foldWindows (O(1) без обхода истории).
                    val foldWindowsBefore = stream.state.value.foldWindows
                    mac.catalogOut!!(wrap(w1, """{"epoch":"E1","kind":"session.changed","rev":1,"session":{"id":"S1","lifecycle":"live","name":"s1-renamed","primary":"P1"}}"""))
                    rule.waitUntil(10_000) { stream.state.value.windows.first().second.workspaces.first().sessions.first().name == "s1-renamed" }
                    assertTrue(stream.state.value.foldWindows === foldWindowsBefore)

                    // Уходим со списка (например, в терминал), пока поток жив.
                    onList = false
                    rule.waitForIdle()

                    // Приходит целый снимок W1 без WS-X (через переподписку по разрыву rev), а затем дельта
                    // снова добавляет тот же UUID WS-X до возврата на экран списка.
                    mac.windowReplyFor = { win ->
                        if (win.equals(w1, ignoreCase = true)) {
                            listOf(wrap(w1, """{"hello":{"epoch":"E1","version":1},"kind":"hello"}"""), wrap(w1, w1WithoutX))
                        } else emptyList()
                    }
                    mac.catalogOut!!(wrap(w1, """{"epoch":"E1","kind":"catalog.skip","rev":9}"""))
                    rule.waitUntil(10_000) { Folds.get(ctx, studio).isEmpty() }

                    mac.catalogOut!!(wrap(w1, """{"epoch":"E1","kind":"workspace.added","rev":11,"index":1,"workspace":{"id":"$wsX","name":"Ephemeral"}}"""))
                    mac.catalogOut!!(wrap(w1, """{"epoch":"E1","kind":"session.added","rev":12,"workspace":"$wsX","index":0,"session":{"id":"SX","lifecycle":"live","name":"sx","primary":"PX","panes":[{"identity":"PX","daemon":"agterm-x"}]}}"""))
                    rule.waitUntil(10_000) { stream.state.value.rows.any { it is SessionRow.Item && it.session.id == "SX" } }

                    // Возвращаемся на экран списка: папка WS-X раскрыта, старая свёртка не вернулась.
                    onList = true
                    rule.waitForIdle()
                    rule.onNodeWithTag("session:SX").assertExists()
                    assertEquals(emptySet<String>(), Folds.get(ctx, studio))
                } finally {
                    stream.stop()
                }
            }
        }
    }

    // Старое окно подтверждения с прежним epoch не может удалить заново добавленный хост с тем же значением Host.
    @Test fun staleConfirmationCannotRemoveIdenticalReAddedHostWithNewEpoch() {
        val store = HostStore(ctx)
        WatchService.channels(ctx)
        val hostA = host("Studio", "studio.example.ts.net", "IdenticalReAdd")
        store.save(hostA)
        val oldEpoch = HostEpochs.current(ctx, hostA)!!

        assertTrue(store.remove(hostA, expectedEpoch = oldEpoch))
        store.save(hostA)
        val newEpoch = HostEpochs.current(ctx, hostA)!!
        assertNotEquals(oldEpoch, newEpoch)

        Folds.set(ctx, hostA, setOf(workspaceFold("WIN-1", "WS-1")), newEpoch)
        LastSeen.mark(ctx, hostA, 1_700_000_888_000L, newEpoch)
        PanelPrefs.setTab(ctx, hostA, "WIN-1", newEpoch)
        WatchService.postAlert(ctx, hostA, AlertRules.Alert("S-NEW", "new", "WIN-1", null, null), newEpoch)

        // Старое подтверждение несёт идентичный Host, но прежний oldEpoch — удаление должно быть отклонено.
        assertFalse(store.remove(hostA, expectedEpoch = oldEpoch))
        assertEquals(listOf(hostA), store.all())
        assertEquals(newEpoch, HostEpochs.current(ctx, hostA))
        assertEquals(setOf(workspaceFold("WIN-1", "WS-1")), Folds.get(ctx, hostA))
        assertEquals(1_700_000_888_000L, LastSeen.get(ctx, hostA))
        assertEquals("WIN-1", PanelPrefs.tab(ctx, hostA))
        assertEquals(1, nm.activeNotifications.count { WatchService.matchesHostTag(it.tag, hostA) })
    }

    // Имя пользователя SSH с `@` (например, `build@example`): settle и Forget чистят именно его уведомления,
    // включая смешанный регистр DNS, и не трогают другой хост.
    @Test fun sshUsernameContainingAtSettlesAndClearsOnForgetWithoutDisturbingOtherHost() {
        val store = HostStore(ctx)
        WatchService.channels(ctx)
        val service = Robolectric.buildService(WatchService::class.java).create().get()
        val atHost = Host("Build Box", "Studio.Example.ts.net", 22, "build@example", "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIExampleAtA", "mac", presence = true)
        val otherHost = Host("Air", "air.example.ts.net", 22, "build@example", "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIExampleAtB", "mac", presence = true)
        store.save(atHost)
        store.save(otherHost)

        WatchService.postAlert(ctx, atHost, AlertRules.Alert("S-1", "job1", "WIN-1", null, null))
        WatchService.postAlert(ctx, atHost, AlertRules.Alert("S-2", "job2", "WIN-1", null, null))
        WatchService.postAlert(ctx, otherHost, AlertRules.Alert("S-1", "job1", "WIN-1", null, null))

        // settle снимает только S-1 на atHost, сохраняя S-2 на atHost и S-1 на otherHost.
        assertTrue(service.settle(atHost, waiting = setOf("S-2")))
        assertEquals(
            setOf(WatchService.hostTag(atHost) to "S-2", WatchService.hostTag(otherHost) to "S-1"),
            nm.activeNotifications.filter { it.notification.channelId == WatchService.CH_WAITING }
                .map { it.tag to it.notification.extras.getString(WatchService.EXTRA_SESSION) }.toSet(),
        )

        // Forget снимает оставшееся уведомление atHost (и старый mixed-case тег с `@` в user), не трогая otherHost.
        val rawMixedTag = "${atHost.user}@${atHost.address}:${atHost.port}"
        nm.notify(rawMixedTag, "S-OLD".hashCode(), Notification.Builder(ctx, WatchService.CH_WAITING)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle("Build Box: old")
            .setExtras(android.os.Bundle().apply { putString(WatchService.EXTRA_SESSION, "S-OLD") })
            .build())
        store.remove(atHost)
        val remaining = nm.activeNotifications.filter { it.notification.channelId == WatchService.CH_WAITING }
        assertEquals(1, remaining.size)
        assertEquals(WatchService.hostTag(otherHost), remaining.single().tag)
    }

    // Пересборка и остановка WatchService не блокируют Main, пока отдельное SSH-соединение пробы «мак свободен»
    // зависло в CHANNEL_OPEN; именно серверная сессия пробы рвётся и воркер пробы выходит до снятия задвижки —
    // проверяем независимо и на пересборке, и на onDestroy со свежей пробой.
    @Test fun watchServiceRebuildAndDestroyDoNotBlockWhileAwayProbeChannelOpenIsHeld() {
        val store = HostStore(ctx)
        WatchService.channels(ctx)
        val win = "7AD05211-9E89-434B-BA33-41F431BE096D"
        val blockedSnap = listOf(
            """{"frame":{"hello":{"epoch":"E-PROBE","version":1},"kind":"hello"},"kind":"catalog.window","window":"$win"}""",
            """{"frame":{"epoch":"E-PROBE","kind":"snapshot","rev":0,"snapshot":{"catalogID":"C1","epoch":"E-PROBE","rev":0,"workspaces":[{"id":"WS-1","name":"Work","sessions":[{"id":"S-WAIT","lifecycle":"live","name":"deploy","primary":"P1","status":{"state":"blocked"},"panes":[{"identity":"P1","daemon":"agterm-1"}]}]}]}},"kind":"catalog.window","window":"$win"}""",
        )

        FakeMac().use { mac ->
            mac.windowReply = { blockedSnap }
            val probeOpen1 = CountDownLatch(1)
            val releaseProbe1 = CountDownLatch(1)
            val heldClosed1 = CountDownLatch(1)
            mac.channelOpenEntered = probeOpen1
            mac.releaseChannelOpen = releaseProbe1
            mac.heldSessionClosed = heldClosed1
            // Канал 1: version --json, канал 2: catalog subscribe, канал 3: первая проба agdroid-away.
            mac.holdChannelOpenWhen = { it == 3 }
            loggedInTo(mac) {
                val hostA = Host("Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true)
                val hostB = host("Air", "air.example.ts.net", "ProbeB")
                store.save(hostA)
                val createdWatches = CopyOnWriteArrayList<HostWatch>()
                val controller = Robolectric.buildService(WatchService::class.java).create()
                val service = controller.get()
                service.watchFactory = { h, epoch, gen, assumeAway ->
                    val app = service.applicationContext ?: service
                    val connectAttempt: (AbortHandle) -> HostConnection = { abort -> HostLogin.open(h, abort) }
                    val hubKey = CatalogHub.keyFor(h.streamKey, epoch)
                    HostWatch(
                        connect = { HostLogin.open(h) },
                        acquire = { CatalogHub.shared.acquireForHost(app, h, epoch, connectAttempt) },
                        release = { CatalogHub.shared.release(hubKey, it) },
                        onAlert = { service.postFromWatch(h, it, epoch, gen) },
                        onSettled = { waiting -> service.settleFromWatch(h, waiting, epoch, gen) },
                        assumeAway = assumeAway,
                        awayEveryMs = 50L,
                        connectProbe = connectAttempt,
                    ).also { if (h.streamKey == hostA.streamKey) createdWatches += it }
                }
                val releaseProbe2 = CountDownLatch(1)
                try {
                    controller.startCommand(0, 1)
                    assertTrue("First away probe SSH OPEN did not start", probeOpen1.await(10, TimeUnit.SECONDS))
                    val firstWatch = createdWatches.single()

                    // Готовим удержание для СВЕЖЕЙ пробы после пересборки (будет открываться при startCommand #2),
                    // чтобы проверить onDestroy независимо.
                    val probeOpen2 = CountDownLatch(1)
                    val heldClosed2 = CountDownLatch(1)
                    val opensBeforeRebuild = mac.channelOpens.get()

                    // Пересборка службы должна вернуться немедленно, а именно первая сессия пробы и её воркер — выйти.
                    store.save(hostB)
                    val t0 = System.nanoTime()
                    controller.startCommand(0, 2)
                    val rebuildMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
                    assertTrue("WatchService rebuild blocked on held away-probe OPEN (${rebuildMs}ms)", rebuildMs < 2_000)
                    assertTrue("Exact held away-probe session #1 did not close", heldClosed1.await(5, TimeUnit.SECONDS))
                    assertTrue("First away-probe worker did not exit", firstWatch.awaitProbeIdle(5_000))

                    // Отпускаем старую серверную задвижку и ловим свежую пробу нового наблюдателя перед onDestroy.
                    releaseProbe1.countDown()
                    mac.heldSession.set(null)
                    mac.channelOpenEntered = probeOpen2
                    mac.releaseChannelOpen = releaseProbe2
                    mac.heldSessionClosed = heldClosed2
                    // Удерживаем первую новую пробу (3-й канал новой сессии: version, catalog или сразу away-probe).
                    mac.holdChannelOpenWhen = { n -> n > opensBeforeRebuild && mac.subscribes.get() >= 2 }
                    assertTrue("Fresh away probe SSH OPEN before destroy did not start", probeOpen2.await(10, TimeUnit.SECONDS))
                    val secondWatch = createdWatches.last()

                    val t1 = System.nanoTime()
                    controller.destroy()
                    val destroyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t1)
                    assertTrue("WatchService destroy blocked on held away-probe OPEN (${destroyMs}ms)", destroyMs < 2_000)
                    assertTrue("Exact held away-probe session #2 did not close on destroy", heldClosed2.await(5, TimeUnit.SECONDS))
                    assertTrue("Second away-probe worker did not exit on destroy", secondWatch.awaitProbeIdle(5_000))
                } finally {
                    releaseProbe1.countDown()
                    releaseProbe2.countDown()
                    runCatching { controller.destroy() }
                }
            }
        }
    }

    // Нажатие на папку Y до перерисовки после того, как снимок уже удалил папку X, не воскрешает X;
    // два быстрых нажатия до перерисовки сохраняют оба переключения.
    @Test fun foldTapDuringStaleCompositionDoesNotResurrectPrunedFoldAndRapidTapsPersist() {
        val store = HostStore(ctx)
        val studio = host("Studio", "studio.example.ts.net", "AtomicToggle")
        store.save(studio)
        val epoch = HostEpochs.current(ctx, studio)!!
        val w1 = MacFeed.Window("WIN-1", "Office")
        val w2 = MacFeed.Window("WIN-2", "Home")
        val snap1 = CatalogSnapshot("e1", 1, workspaces = listOf(
            CatalogWorkspace("WS-X", "Old", sessions = listOf(session("SX", "x"))),
            CatalogWorkspace("WS-KEEP", "Keep", sessions = listOf(session("SK", "k"))),
        ))
        val snap2 = CatalogSnapshot("e2", 1, workspaces = listOf(
            CatalogWorkspace("WS-Y", "Other", sessions = listOf(session("SY", "y"))),
            CatalogWorkspace("WS-Z", "Third", sessions = listOf(session("SZ", "z"))),
        ))
        Folds.set(ctx, studio, setOf(workspaceFold("WIN-1", "WS-X"), workspaceFold("WIN-1", "WS-KEEP")), epoch)

        val state = liveState(listOf(w1 to snap1, w2 to snap2))
        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                SessionsScreen(
                    title = studio.name,
                    state = state,
                    onOpen = {},
                    onRetry = {},
                    onForget = {},
                    initialFolded = Folds.get(ctx, studio),
                    foldedFlow = Folds.flow(ctx, studio),
                    onToggleFold = { header -> Folds.toggle(ctx, studio, header, epoch) },
                )
            }
        }
        rule.waitForIdle()

        // Прокручиваем WS-Y в область видимости заранее, затем замораживаем перерисовку композиции,
        // чистим WS-X снимком в фоне и нажимаем WS-Y + WS-Z до перерисовки.
        rule.onNodeWithTag("sessions").performScrollToNode(hasTestTag("workspace:WIN-2:WS-Y"))
        rule.waitForIdle()
        rule.mainClock.autoAdvance = false
        try {
            Folds.onWholeSnapshot(
                ctx, studio, "WIN-1",
                WindowFoldState(2L, presentIds = setOf("WS-KEEP"), legacyTitles = mapOf("WS-KEEP" to "Keep")),
                completeCatalog = false, epoch = epoch,
            )
            assertFalse(workspaceFold("WIN-1", "WS-X") in Folds.get(ctx, studio))

            val headerZ = SessionRow.Header("Third", SessionRow.Kind.WORKSPACE, key = "WS-Z", window = "WIN-2")
            // Два нажатия до перерисовки: через semantics OnClick на замороженном дереве композиции и напрямую в Folds.toggle.
            rule.onNodeWithTag("workspace:WIN-2:WS-Y").performSemanticsAction(SemanticsActions.OnClick)
            Folds.toggle(ctx, studio, headerZ, epoch)
            assertEquals(
                setOf(workspaceFold("WIN-1", "WS-KEEP"), workspaceFold("WIN-2", "WS-Y"), workspaceFold("WIN-2", "WS-Z")),
                Folds.get(ctx, studio),
            )
            // Убеждаемся, что повторное чтение с диска совпадает и WS-X не воскресло.
            Folds.resetMemory(ctx)
            assertEquals(
                setOf(workspaceFold("WIN-1", "WS-KEEP"), workspaceFold("WIN-2", "WS-Y"), workspaceFold("WIN-2", "WS-Z")),
                Folds.get(ctx, studio),
            )
        } finally {
            rule.mainClock.autoAdvance = true
        }
    }

    // Отвязанный поток A (после обычного release без смены hostEpoch) не может очистить свёртку,
    // созданную после запуска замены B, и не может заново опубликовать статус Live.
    @Test fun detachedCatalogStreamCannotPruneReplacementFoldOrPublishLiveUnderSameHostEpoch() {
        val store = HostStore(ctx)
        val win = "7AD05211-9E89-434B-BA33-41F431BE096D"
        val wsKeep = "AAAAAAAA-AAAA-4AAA-8AAA-AAAAAAAAAAAA"
        val wsX = "BBBBBBBB-BBBB-4BBB-8BBB-BBBBBBBBBBBB"
        val snapWithoutX = listOf(
            """{"frame":{"hello":{"epoch":"E1","version":1},"kind":"hello"},"kind":"catalog.window","window":"$win"}""",
            """{"frame":{"epoch":"E1","kind":"snapshot","rev":0,"snapshot":{"catalogID":"C1","epoch":"E1","rev":0,"workspaces":[{"id":"$wsKeep","name":"Keep","sessions":[{"id":"S1","lifecycle":"live","name":"s1","primary":"P1","panes":[{"identity":"P1","daemon":"agterm-1"}]}]}]}},"kind":"catalog.window","window":"$win"}""",
        )
        val snapWithX = listOf(
            """{"frame":{"hello":{"epoch":"E2","version":1},"kind":"hello"},"kind":"catalog.window","window":"$win"}""",
            """{"frame":{"epoch":"E2","kind":"snapshot","rev":0,"snapshot":{"catalogID":"C1","epoch":"E2","rev":0,"workspaces":[{"id":"$wsKeep","name":"Keep","sessions":[{"id":"S1","lifecycle":"live","name":"s1","primary":"P1","panes":[{"identity":"P1","daemon":"agterm-1"}]}]},{"id":"$wsX","name":"Added","sessions":[{"id":"SX","lifecycle":"live","name":"sx","primary":"PX","panes":[{"identity":"PX","daemon":"agterm-x"}]}]}]}},"kind":"catalog.window","window":"$win"}""",
        )

        FakeMac().use { mac ->
            mac.windowReply = { snapWithoutX }
            loggedInTo(mac) {
                val hostA = Host("Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true)
                store.save(hostA)
                val sameEpoch = HostEpochs.current(ctx, hostA)!!
                val hubKey = CatalogHub.keyFor(hostA.streamKey, sameEpoch)

                val omissionHeld = CountDownLatch(1)
                val releaseA = CountDownLatch(1)
                val aFinished = CountDownLatch(1)
                val isFirst = AtomicBoolean(true)
                val hub = CatalogHub()

                // Поток A задерживается прямо на входе в сохранение пропуска WS-X (игнорируя прерывание от retire,
                // чтобы детерминированно возобновиться уже после освобождения, запуска B и сворачивания WS-X).
                val streamA = hub.acquire(hubKey, { HostLogin.open(hostA) }) { w, st, complete, admitted ->
                    if (isFirst.compareAndSet(true, false)) {
                        omissionHeld.countDown()
                        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                        while (releaseA.count > 0 && System.nanoTime() < deadline) {
                            try { releaseA.await(100, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {}
                        }
                        Folds.onWholeSnapshot(ctx, hostA, w, st, complete, sameEpoch, admitted)
                        aFinished.countDown()
                    }
                }
                assertTrue("Stream A did not reach whole omission", omissionHeld.await(10, TimeUnit.SECONDS))

                // Обычное освобождение последней ссылки (hostEpoch НЕ менялся!) + запуск замены B + сворачиваем WS-X.
                hub.release(hubKey, streamA)
                mac.windowReply = { snapWithX }
                val streamB = hub.acquireForHost(ctx, hostA, sameEpoch) { HostLogin.open(hostA, it) }!!
                try {
                    assertNotSame(streamA, streamB)
                    rule.waitUntil(10_000) { streamB.state.value.rows.any { it is SessionRow.Item && it.session.id == "SX" } }
                    Folds.set(ctx, hostA, setOf(workspaceFold(win, wsX)), sameEpoch)

                    // Отпускаем задержанный поток A: он не должен ни удалить свёртку WS-X, ни вернуться в Live.
                    releaseA.countDown()
                    assertTrue(aFinished.await(5, TimeUnit.SECONDS))
                    streamA.worker?.join(5_000)
                    assertEquals(setOf(workspaceFold(win, wsX)), Folds.get(ctx, hostA))
                    assertNotEquals(CatalogStream.Status.Live, streamA.state.value.status)
                    assertTrue(streamA.isRetired)
                } finally {
                    releaseA.countDown()
                    hub.release(hubKey, streamB)
                }
            }
        }
    }

    // Принятый целый снимок окна W1 чистит свои свёртки ДО исходящей записи hello для окна W2:
    // даже если канал рвётся при отправке hello W2, пропуск в W1 уже очистил свёртку.
    @Test fun wholeSnapshotOmissionPrunesBeforeNextWindowHelloWriteFails() {
        val store = HostStore(ctx)
        val w1 = "11111111-1111-4111-8111-111111111111"
        val w2 = "22222222-2222-4222-8222-222222222222"
        val wsAlive = "AAAAAAAA-AAAA-4AAA-8AAA-AAAAAAAAAAAA"
        val wsDead = "BBBBBBBB-BBBB-4BBB-8BBB-BBBBBBBBBBBB"
        fun wrap(win: String, inner: String) = """{"frame":$inner,"kind":"catalog.window","window":"$win"}"""
        val w1Snap = """{"epoch":"E1","kind":"snapshot","rev":0,"snapshot":{"catalogID":"C1","epoch":"E1","rev":0,"workspaces":[""" +
            """{"id":"$wsAlive","name":"Alive","sessions":[{"id":"S1","lifecycle":"live","name":"s1","primary":"P1","panes":[{"identity":"P1","daemon":"agterm-1"}]}]}]}}"""

        FakeMac().use { mac ->
            mac.windowsReply = """{"kind":"catalog.windows","windows":[{"id":"$w1","name":"Win 1"},{"id":"$w2","name":"Win 2"}]}"""
            mac.windowReplyFor = { win ->
                if (win.equals(w1, ignoreCase = true)) {
                    listOf(wrap(w1, """{"hello":{"epoch":"E1","version":1},"kind":"hello"}"""), wrap(w1, w1Snap))
                } else emptyList()
            }
            // Сервер закрывает канал сразу после снимка W1, ломая запись исходящего hello для W2.
            mac.closeAfterFirstWindowSnapshot = true
            loggedInTo(mac) {
                val hostA = Host("Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true)
                store.save(hostA)
                val epoch = HostEpochs.current(ctx, hostA)!!
                Folds.set(ctx, hostA, setOf(workspaceFold(w1, wsAlive), workspaceFold(w1, wsDead), workspaceFold(w2, "WS-W2")), epoch)

                val stream = CatalogHub.shared.acquireForHost(ctx, hostA, epoch) { HostLogin.open(hostA, it) }!!
                try {
                    rule.waitUntil(10_000) { workspaceFold(w1, wsDead) !in Folds.get(ctx, hostA) }
                    assertEquals(setOf(workspaceFold(w1, wsAlive), workspaceFold(w2, "WS-W2")), Folds.get(ctx, hostA))
                } finally {
                    CatalogHub.shared.release(CatalogHub.keyFor(hostA.streamKey, epoch), stream)
                }
            }
        }
    }

    // Общий поток в настоящем CatalogHub не удерживает переданную Activity/Service в живом замыкании onWholeSnapshot:
    // ContextWrapper собирается GC при живом потоке, а сам колбэк продолжает чистить свёртки через applicationContext.
    @Test fun catalogHubAcquireForHostRetainsOnlyApplicationContextNotOwningComponent() {
        val store = HostStore(ctx)
        val win = "7AD05211-9E89-434B-BA33-41F431BE096D"
        val wsAlive = "AAAAAAAA-AAAA-4AAA-8AAA-AAAAAAAAAAAA"
        val wsDead = "BBBBBBBB-BBBB-4BBB-8BBB-BBBBBBBBBBBB"
        val snapAlive = listOf(
            """{"frame":{"hello":{"epoch":"E-APP","version":1},"kind":"hello"},"kind":"catalog.window","window":"$win"}""",
            """{"frame":{"epoch":"E-APP","kind":"snapshot","rev":0,"snapshot":{"catalogID":"C1","epoch":"E-APP","rev":0,"workspaces":[{"id":"$wsAlive","name":"Alive","sessions":[{"id":"S1","lifecycle":"live","name":"s1","primary":"P1","panes":[{"identity":"P1","daemon":"agterm-1"}]}]}]}},"kind":"catalog.window","window":"$win"}""",
        )
        FakeMac().use { mac ->
            mac.windowReply = { snapAlive }
            loggedInTo(mac) {
                val hostA = Host("Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true)
                store.save(hostA)
                val epoch = HostEpochs.current(ctx, hostA)!!
                Folds.set(ctx, hostA, setOf(workspaceFold(win, wsAlive), workspaceFold(win, wsDead)), epoch)

                // Настоящий производственный CatalogHub() сохраняет живое замыкание onWholeSnapshot внутри CatalogStream.
                val hub = CatalogHub()
                var component: android.content.ContextWrapper? = object : android.content.ContextWrapper(ctx) {}
                val weak = java.lang.ref.WeakReference(component)

                val stream = hub.acquireForHost(component!!, hostA, epoch) { HostLogin.open(hostA, it) }!!
                try {
                    // Ждём живого снимка, который выполнил продакшен-колбэк onWholeSnapshot и очистил wsDead.
                    rule.waitUntil(10_000) { workspaceFold(win, wsDead) !in Folds.get(ctx, hostA) }
                    assertEquals(setOf(workspaceFold(win, wsAlive)), Folds.get(ctx, hostA))

                    // Отпускаем локальную ссылку на ContextWrapper, пока поток и замыкание живы: GC должен собрать его.
                    component = null
                    var collected = false
                    repeat(15) {
                        System.gc()
                        System.runFinalization()
                        if (weak.get() == null) { collected = true; return@repeat }
                        Thread.sleep(20)
                    }
                    assertTrue("Production CatalogHub retained owning ContextWrapper in live snapshot closure", collected)

                    // Повторный целый снимок после сборки ContextWrapper по-прежнему чистит свёртки через applicationContext.
                    Folds.set(ctx, hostA, setOf(workspaceFold(win, wsAlive), workspaceFold(win, wsDead)), epoch)
                    mac.catalogOut?.invoke(
                        """{"frame":{"epoch":"E-APP","kind":"snapshot","rev":1,"snapshot":{"catalogID":"C1","epoch":"E-APP","rev":1,"workspaces":[{"id":"$wsAlive","name":"Alive","sessions":[{"id":"S1","lifecycle":"live","name":"s1","primary":"P1","panes":[{"identity":"P1","daemon":"agterm-1"}]}]}]}},"kind":"catalog.window","window":"$win"}""",
                    )
                    rule.waitUntil(10_000) { workspaceFold(win, wsDead) !in Folds.get(ctx, hostA) }
                    assertEquals(setOf(workspaceFold(win, wsAlive)), Folds.get(ctx, hostA))
                } finally {
                    hub.release(CatalogHub.keyFor(hostA.streamKey, epoch), stream)
                }
            }
        }
    }

    // Happy Eyeballs (RFC 8305): чередование семейств в обоих порядках, шаг 250 мс при зависании первого адреса,
    // закрытие проигравших сокетов, установка остатка дедлайна в soTimeout и сохранение флага прерывания потока.
    @Test fun happyEyeballsDualStackStaggerClosesLosersAndPreservesInterrupt() {
        val v6a = java.net.InetAddress.getByName("2001:db8::1")
        val v6b = java.net.InetAddress.getByName("2001:db8::2")
        val v4a = java.net.InetAddress.getByName("198.51.100.1")
        val v4b = java.net.InetAddress.getByName("198.51.100.2")

        assertEquals(listOf(v6a, v4a, v6b, v4b), HappyEyeballs.interleaveByFamily(listOf(v6a, v6b, v4a, v4b)))
        assertEquals(listOf(v4a, v6a, v4b), HappyEyeballs.interleaveByFamily(listOf(v4a, v4b, v6a)))

        // Проверяем оба порядка: [v6_stalled, v4_fast] и [v4_stalled, v6_fast].
        for (pair in listOf(listOf(v6a, v4a), listOf(v4a, v6a))) {
            val stalledAddr = pair[0]
            val fastAddr = pair[1]
            val stalledStarted = CountDownLatch(1)
            val stalledClosed = CountDownLatch(1)
            val attemptTimes = java.util.concurrent.ConcurrentHashMap<java.net.InetAddress, Long>()
            val createdByAddr = java.util.concurrent.ConcurrentHashMap<java.net.InetAddress, java.net.Socket>()

            class FakeSocket : java.net.Socket() {
                @Volatile var closedFlag = false
                @Volatile var timeoutSet = 0
                @Volatile var onClose: (() -> Unit)? = null
                override fun isClosed(): Boolean = closedFlag
                override fun setSoTimeout(timeout: Int) { timeoutSet = timeout }
                override fun getSoTimeout(): Int = timeoutSet
                override fun setTcpNoDelay(on: Boolean) {}
                override fun close() {
                    closedFlag = true
                    onClose?.invoke()
                }
            }

            val t0 = System.nanoTime()
            val winner = HappyEyeballs.connect(
                host = "dual.example.ts.net",
                port = 22,
                timeoutMs = 5_000,
                staggerMs = 250L,
                resolve = { pair },
                socketFactory = { FakeSocket() },
                connectSocket = { sock, addr, _, _ ->
                    val fs = sock as FakeSocket
                    createdByAddr[addr] = fs
                    attemptTimes[addr] = System.nanoTime()
                    if (addr == stalledAddr) {
                        val unblock = CountDownLatch(1)
                        fs.onClose = { stalledClosed.countDown(); unblock.countDown() }
                        stalledStarted.countDown()
                        unblock.await(10, TimeUnit.SECONDS)
                        throw java.io.IOException("closed")
                    }
                },
            ) as FakeSocket
            val totalMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
            assertTrue("Expected fast dual-stack fallback (< 2s), took ${totalMs}ms", totalMs < 2_000)
            assertTrue("First address never attempted", stalledStarted.await(1, TimeUnit.SECONDS))
            val staggerMs = TimeUnit.NANOSECONDS.toMillis(attemptTimes[fastAddr]!! - attemptTimes[stalledAddr]!!)
            assertTrue("Expected ~250ms stagger before second family, was ${staggerMs}ms", staggerMs >= 200)
            assertEquals(createdByAddr[fastAddr], winner)
            assertFalse(winner.isClosed)
            assertTrue("Winner should carry remaining deadline in soTimeout", winner.soTimeout in 1..5_000)
            assertTrue("Stalled losing socket was not closed", stalledClosed.await(2, TimeUnit.SECONDS))
            assertTrue(createdByAddr[stalledAddr]!!.isClosed)
        }

        // Прерывание вызывающего потока закрывает открытые сокеты и сохраняет флаг interrupt.
        val dialStarted = CountDownLatch(1)
        val dialSocketClosed = CountDownLatch(1)
        val threwInterrupted = AtomicBoolean(false)
        val flagPreserved = AtomicBoolean(false)
        val caller = kotlin.concurrent.thread(name = "happy-eyeballs-interrupt") {
            try {
                HappyEyeballs.connect(
                    host = "stall.example.ts.net",
                    port = 22,
                    timeoutMs = 5_000,
                    staggerMs = 250L,
                    resolve = { listOf(v6a, v4a) },
                    socketFactory = {
                        object : java.net.Socket() {
                            override fun close() { dialSocketClosed.countDown() }
                        }
                    },
                    connectSocket = { _, _, _, _ ->
                        dialStarted.countDown()
                        Thread.sleep(10_000)
                    },
                )
            } catch (_: java.io.InterruptedIOException) {
                threwInterrupted.set(true)
                flagPreserved.set(Thread.currentThread().isInterrupted)
            }
        }
        assertTrue(dialStarted.await(5, TimeUnit.SECONDS))
        caller.interrupt()
        caller.join(5_000)
        assertTrue(threwInterrupted.get())
        assertTrue(flagPreserved.get())
        assertTrue("Socket was not closed on caller interrupt", dialSocketClosed.await(2, TimeUnit.SECONDS))
    }

    // DNS выполняется вне вызывающего потока с ограниченным ожиданием: даже если резолвер игнорирует прерывания,
    // вызывающий поток выходит сразу при AbortHandle.abort() или по истечении дедлайна, пока резолвер всё ещё заблокирован,
    // а поздний ответ резолвера отбрасывается с нулём TCP-попыток.
    @Test fun happyEyeballsHeldDnsAbortedOrExpiredStartsZeroTcpDials() {
        val v4 = java.net.InetAddress.getByName("198.51.100.9")

        fun awaitIgnoringInterrupts(latch: CountDownLatch) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (latch.count > 0 && System.nanoTime() < deadline) {
                try { latch.await(50, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {}
            }
        }

        // Случай 1: AbortHandle.abort() во время непрерываемого зависшего DNS.
        val dnsEntered1 = CountDownLatch(1)
        val releaseDns1 = CountDownLatch(1)
        val dnsFinished1 = CountDownLatch(1)
        val abortDials = AtomicInteger(0)
        val abort = AbortHandle()
        val threwAborted = AtomicBoolean(false)
        val worker = kotlin.concurrent.thread(name = "dns-abort-test") {
            try {
                HappyEyeballs.connect(
                    host = "dns-abort.example.ts.net",
                    port = 22,
                    timeoutMs = 10_000,
                    abort = abort,
                    resolve = {
                        dnsEntered1.countDown()
                        awaitIgnoringInterrupts(releaseDns1)
                        dnsFinished1.countDown()
                        listOf(v4)
                    },
                    connectSocket = { _, _, _, _ -> abortDials.incrementAndGet() },
                )
            } catch (_: java.io.InterruptedIOException) {
                threwAborted.set(true)
            }
        }
        try {
            assertTrue(dnsEntered1.await(5, TimeUnit.SECONDS))
            val t0 = System.nanoTime()
            abort.abort()
            worker.join(2_000)
            val exitMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
            assertFalse("Caller stayed stuck on non-interruptible DNS after abort (${exitMs}ms)", worker.isAlive)
            assertTrue("Expected fast exit on DNS abort, took ${exitMs}ms", exitMs < 1_000)
            assertTrue(threwAborted.get())
            assertEquals("Resolver should still be held when caller exits", 1L, releaseDns1.count)
            // Теперь отпускаем зависший резолвер: его поздний результат отбрасывается и 0 TCP-звонков.
            releaseDns1.countDown()
            assertTrue(dnsFinished1.await(5, TimeUnit.SECONDS))
            assertEquals("No TCP dial should start after aborted DNS", 0, abortDials.get())
        } finally {
            releaseDns1.countDown()
        }

        // Случай 2: дедлайн истёк, пока непрерываемый DNS всё ещё заблокирован -> SocketTimeoutException до его возврата и 0 TCP-звонков.
        val dnsEntered2 = CountDownLatch(1)
        val releaseDns2 = CountDownLatch(1)
        val dnsFinished2 = CountDownLatch(1)
        val timeoutDials = AtomicInteger(0)
        var threwTimeout = false
        try {
            val t0 = System.nanoTime()
            try {
                HappyEyeballs.connect(
                    host = "dns-timeout.example.ts.net",
                    port = 22,
                    timeoutMs = 120,
                    resolve = {
                        dnsEntered2.countDown()
                        awaitIgnoringInterrupts(releaseDns2)
                        dnsFinished2.countDown()
                        listOf(v4)
                    },
                    connectSocket = { _, _, _, _ -> timeoutDials.incrementAndGet() },
                )
            } catch (_: java.net.SocketTimeoutException) {
                threwTimeout = true
            }
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
            assertTrue("Non-interruptible DNS exceeding budget must throw SocketTimeoutException", threwTimeout)
            assertTrue("Caller waited past DNS budget (${elapsedMs}ms)", elapsedMs < 1_500)
            assertTrue("DNS thread never entered", dnsEntered2.count == 0L)
            releaseDns2.countDown()
            assertTrue(dnsFinished2.await(5, TimeUnit.SECONDS))
            assertEquals("No TCP dial should start after expired DNS budget", 0, timeoutDials.get())
        } finally {
            releaseDns2.countDown()
        }
    }

    // Отмена SSH до принятия соединения (удержание USERAUTH после KEX через AsyncAuthException):
    // как в CatalogStream (Forget), так и в пробе «мак свободен» (WatchService.destroy)
    // конкретный серверный сокет закрывается и клиентский воркер выходит ДО снятия серверной задвижки.
    @Test fun heldUserAuthInCatalogAndAwayProbeAbortAndExitBeforeServerRelease() {
        val store = HostStore(ctx)
        WatchService.channels(ctx)
        val win = "7AD05211-9E89-434B-BA33-41F431BE096D"
        val blockedSnap = listOf(
            """{"frame":{"hello":{"epoch":"E-UA","version":1},"kind":"hello"},"kind":"catalog.window","window":"$win"}""",
            """{"frame":{"epoch":"E-UA","kind":"snapshot","rev":0,"snapshot":{"catalogID":"C1","epoch":"E-UA","rev":0,"workspaces":[{"id":"WS-1","name":"Work","sessions":[{"id":"S-WAIT","lifecycle":"live","name":"deploy","primary":"P1","status":{"state":"blocked"},"panes":[{"identity":"P1","daemon":"agterm-1"}]}]}]}},"kind":"catalog.window","window":"$win"}""",
        )

        // Часть 1: CatalogStream удерживается в USERAUTH -> Forget немедленно рвёт сокет и завершает воркер.
        FakeMac().use { mac ->
            val authEntered = CountDownLatch(1)
            val releaseAuth = CountDownLatch(1)
            val heldClosed = CountDownLatch(1)
            mac.userAuthEntered = authEntered
            mac.releaseUserAuth = releaseAuth
            mac.heldSessionClosed = heldClosed
            mac.holdUserAuthWhen = { it == 1 }
            loggedInTo(mac) {
                val hostA = Host("Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true)
                store.save(hostA)
                val epoch = HostEpochs.current(ctx, hostA)!!
                val stream = CatalogHub.shared.acquireForHost(ctx, hostA, epoch) { HostLogin.open(hostA, it) }!!
                try {
                    assertTrue("Catalog USERAUTH did not start", authEntered.await(10, TimeUnit.SECONDS))
                    val t0 = System.nanoTime()
                    assertTrue(store.remove(hostA, epoch))
                    val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
                    assertTrue("Forget blocked on held USERAUTH (${elapsedMs}ms)", elapsedMs < 2_000)

                    // Конкретная серверная сессия и клиентский воркер выходят ДО снятия серверной задвижки!
                    assertTrue("Held catalog USERAUTH session did not close before gate release", heldClosed.await(5, TimeUnit.SECONDS))
                    stream.worker?.join(5_000)
                    assertFalse("Catalog worker stayed alive in USERAUTH", stream.worker?.isAlive == true)
                    assertEquals(0, mac.subscribes.get())
                } finally {
                    releaseAuth.countDown()
                    CatalogHub.shared.retire(hostA.streamKey)
                }
            }
        }

        // Часть 2: Проба «мак свободен» удерживается в USERAUTH -> WatchService.destroy рвёт сокет и воркер пробы выходит.
        FakeMac().use { mac ->
            mac.windowReply = { blockedSnap }
            val probeAuthEntered = CountDownLatch(1)
            val releaseProbeAuth = CountDownLatch(1)
            val heldProbeClosed = CountDownLatch(1)
            mac.userAuthEntered = probeAuthEntered
            mac.releaseUserAuth = releaseProbeAuth
            mac.heldSessionClosed = heldProbeClosed
            // Auth #1 — поток каталога, Auth #2 — соединение пробы agdroid-away.
            mac.holdUserAuthWhen = { it == 2 }
            loggedInTo(mac) {
                val hostA = Host("Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true)
                store.save(hostA)
                var watch: HostWatch? = null
                val controller = Robolectric.buildService(WatchService::class.java).create()
                val service = controller.get()
                service.watchFactory = { h, epoch, gen, assumeAway ->
                    val app = service.applicationContext ?: service
                    val connectAttempt: (AbortHandle) -> HostConnection = { abort -> HostLogin.open(h, abort) }
                    val hubKey = CatalogHub.keyFor(h.streamKey, epoch)
                    HostWatch(
                        connect = { HostLogin.open(h) },
                        acquire = { CatalogHub.shared.acquireForHost(app, h, epoch, connectAttempt) },
                        release = { CatalogHub.shared.release(hubKey, it) },
                        onAlert = { service.postFromWatch(h, it, epoch, gen) },
                        onSettled = { waiting -> service.settleFromWatch(h, waiting, epoch, gen) },
                        assumeAway = assumeAway,
                        awayEveryMs = 50L,
                        connectProbe = connectAttempt,
                    ).also { watch = it }
                }
                try {
                    controller.startCommand(0, 1)
                    assertTrue("Away probe USERAUTH did not start", probeAuthEntered.await(10, TimeUnit.SECONDS))
                    val t0 = System.nanoTime()
                    controller.destroy()
                    val destroyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
                    assertTrue("WatchService.destroy blocked on held probe USERAUTH (${destroyMs}ms)", destroyMs < 2_000)
                    assertTrue("Held probe USERAUTH session did not close before gate release", heldProbeClosed.await(5, TimeUnit.SECONDS))
                    assertTrue("Away probe worker did not exit before gate release", watch!!.awaitProbeIdle(5_000))
                    assertEquals(0, mac.awayProbes.get())
                } finally {
                    releaseProbeAuth.countDown()
                    runCatching { controller.destroy() }
                    CatalogHub.shared.retire(hostA.streamKey)
                }
            }
        }
    }

    // Развёрнутый PageLink (в том числе в PanelDock): close()/Forget возвращается немедленно, пока вход
    // удерживается в USERAUTH, конкретный сокет рвётся до снятия задвижки, и запоздалый pageClaim не уходит на мак.
    @Test fun pageLinkCloseDuringHeldLoginReturnsImmediatelyAndDropsLatePageClaim() {
        val store = HostStore(ctx)
        FakeMac().use { mac ->
            mac.pageAttachReply = """{"ok":true,"result":{"companionPage":{"browse":false,"identity":"x","javascript":true,"navigation":true,"page":"P1","persistent":false,"source":{"file":{"path":"/tmp/index.html"}},"token":"TOK1"}}}"""
            val authEntered = CountDownLatch(1)
            val releaseAuth = CountDownLatch(1)
            val heldClosed = CountDownLatch(1)
            mac.userAuthEntered = authEntered
            mac.releaseUserAuth = releaseAuth
            mac.heldSessionClosed = heldClosed
            mac.holdUserAuthWhen = { it == 1 }
            loggedInTo(mac) {
                val hostA = Host("Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true)
                store.save(hostA)
                val epoch = HostEpochs.current(ctx, hostA)!!
                val link = PageLink(
                    connectAttempt = { abort ->
                        val unreg = HostEpochs.registerAbort(ctx, hostA, epoch, abort)
                            ?: throw java.io.InterruptedIOException("host removed")
                        try { HostLogin.open(hostA, abort) } finally { unreg() }
                    },
                    session = "WIN-1",
                    claim = dev.agdroid.core.PageAttach.panelArgs("WIN-1"),
                    expectPage = "P1",
                    admitted = { HostEpochs.isCurrent(ctx, hostA, epoch) },
                )
                try {
                    link.start()
                    assertTrue("PageLink USERAUTH did not start", authEntered.await(10, TimeUnit.SECONDS))

                    // Forget и немедленный close() (как при утилизации PanelDock на Main) не ждут удержанный вход.
                    val t0 = System.nanoTime()
                    assertTrue(store.remove(hostA, epoch))
                    link.close()
                    val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
                    assertTrue("PageLink Forget+close blocked on held login (${elapsedMs}ms)", elapsedMs < 2_000)

                    assertTrue("Held PageLink session did not close before gate release", heldClosed.await(5, TimeUnit.SECONDS))
                    releaseAuth.countDown()
                    assertTrue("Late pageClaim escaped to Mac after close/Forget", mac.pageAttaches.isEmpty())
                    assertFalse(link.state.value is PageLink.Phase.Live)
                } finally {
                    releaseAuth.countDown()
                    link.close()
                }
            }
        }
    }

    // Запоздалый acquireForHost после Forget + re-add со старым epoch получает null и не запускает старую аутентификацию;
    // release последней ссылки сериализован с Folds.onWholeSnapshot под HostEpochs.lock.
    @Test fun delayedAcquireForHostAfterForgetAndReAddRefusesStaleEpochAndReleaseSerializesWithFoldWrite() {
        val store = HostStore(ctx)
        val win = "7AD05211-9E89-434B-BA33-41F431BE096D"
        val ws1 = "AAAAAAAA-AAAA-4AAA-8AAA-AAAAAAAAAAAA"
        val hostA = host("Studio", "studio.example.ts.net", "DelayedAcquire")
        store.save(hostA)
        val oldEpoch = HostEpochs.current(ctx, hostA)!!

        // Симулируем задержку вызывающего после чтения oldEpoch: в этот момент происходит Forget и повторное добавление.
        store.remove(hostA, oldEpoch)
        store.save(hostA)
        val newEpoch = HostEpochs.current(ctx, hostA)!!
        assertNotEquals(oldEpoch, newEpoch)

        val connectCalls = AtomicInteger(0)
        val hub = CatalogHub()
        val staleStream = hub.acquireForHost(ctx, hostA, oldEpoch) {
            connectCalls.incrementAndGet()
            error("stale epoch must never dial")
        }
        assertNull("Delayed acquireForHost must refuse stale epoch", staleStream)
        assertEquals(0, connectCalls.get())

        // HostWatch с таким же запоздалым acquire не запускает поток и не обращается к сети.
        val watch = HostWatch(
            connect = { connectCalls.incrementAndGet(); error("must not connect") },
            onAlert = { error("must not alert") },
            acquire = { hub.acquireForHost(ctx, hostA, oldEpoch) { connectCalls.incrementAndGet(); error("must not dial") } },
        )
        watch.start()
        assertNull(watch.stream)
        watch.stop()
        assertEquals(0, connectCalls.get())

        // Проверяем сериализацию release последней ссылки с Folds.onWholeSnapshot под HostEpochs.lock:
        // пока поток держит HostEpochs.lock, release не может перевести entry.active в false посреди записи.
        val hubKey = CatalogHub.keyFor(hostA.streamKey, newEpoch)
        val capturedAdmitted = java.util.concurrent.atomic.AtomicReference<(() -> Boolean)?>(null)
        val stream = hub.acquire(hubKey, { error("offline") }) { _, _, _, admitted ->
            capturedAdmitted.set(admitted)
        }
        // Вызываем release из другого потока, удерживая HostEpochs.lock: release обязан ждать освобождения HostEpochs.lock.
        val releaseStarted = CountDownLatch(1)
        val releaseFinished = CountDownLatch(1)
        val releaseThread = kotlin.concurrent.thread(name = "release-order-test") {
            releaseStarted.countDown()
            hub.release(hubKey, stream)
            releaseFinished.countDown()
        }
        synchronized(HostEpochs.lock) {
            assertTrue(releaseStarted.await(5, TimeUnit.SECONDS))
            // Пока мы внутри HostEpochs.lock, release не может завершиться и не может подменить допуск.
            assertFalse("CatalogHub.release bypassed HostEpochs.lock", releaseFinished.await(100, TimeUnit.MILLISECONDS))
            Folds.set(ctx, hostA, setOf(workspaceFold(win, ws1)), newEpoch)
        }
        assertTrue("CatalogHub.release did not complete after HostEpochs.lock released", releaseFinished.await(5, TimeUnit.SECONDS))
        releaseThread.join(5_000)
        assertTrue(stream.isRetired)
        assertEquals(setOf(workspaceFold(win, ws1)), Folds.get(ctx, hostA))
    }

    // Удержанное действие (sessionAction в CHANNEL_OPEN и answerQuestion в USERAUTH) при Forget/пересопряжении
    // рвёт сокет до снятия задвижки и никогда не доставляет команду или ответ на мак; смена admitted до exec
    // также останавливает команду до EXEC.
    @Test fun heldSessionActionAndQuestionAnswerAbortedAcrossForgetAndNeverReachMac() {
        val store = HostStore(ctx)
        val win = "7AD05211-9E89-434B-BA33-41F431BE096D"

        // Часть 1: sessionAction удерживается в CHANNEL_OPEN -> Forget рвёт сокет, sessionCommands пуст.
        FakeMac().use { mac ->
            val openEntered = CountDownLatch(1)
            val releaseOpen = CountDownLatch(1)
            val heldClosed = CountDownLatch(1)
            mac.channelOpenEntered = openEntered
            mac.releaseChannelOpen = releaseOpen
            mac.heldSessionClosed = heldClosed
            mac.holdChannelOpenWhen = { it == 1 }
            loggedInTo(mac) {
                val hostA = Host("Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true)
                store.save(hostA)
                val epoch = HostEpochs.current(ctx, hostA)!!
                val done = CountDownLatch(1)
                var reply: ActionReply? = null
                val worker = kotlin.concurrent.thread(name = "action-open-hold") {
                    val abort = AbortHandle()
                    val unreg = HostEpochs.registerAbort(ctx, hostA, epoch, abort)!!
                    try {
                        reply = runCatching {
                            val c = HostLogin.open(hostA, abort)
                            val unregConn = abort.onAbort { runCatching { c.close() } }
                            try {
                                c.sessionAction(
                                    SessionAction.renameArguments("S-1", win),
                                    listOf("StaleName"),
                                    admitted = { HostEpochs.isCurrent(ctx, hostA, epoch) && !abort.isAborted },
                                )
                            } finally { unregConn(); c.close() }
                        }.getOrElse { ActionReply.Unanswered }
                    } finally {
                        unreg()
                        done.countDown()
                    }
                }
                try {
                    assertTrue("Action CHANNEL_OPEN did not start", openEntered.await(10, TimeUnit.SECONDS))
                    assertTrue(store.remove(hostA, epoch))
                    assertTrue("Held action session did not close before gate release", heldClosed.await(5, TimeUnit.SECONDS))
                    assertTrue("Action worker did not exit before gate release", done.await(5, TimeUnit.SECONDS))
                    worker.join(5_000)
                    releaseOpen.countDown()
                    assertEquals(ActionReply.Unanswered, reply)
                    assertTrue("Retired sessionAction reached Mac: ${mac.sessionCommands}", mac.sessionCommands.isEmpty())
                } finally {
                    releaseOpen.countDown()
                }
            }
        }

        // Часть 2: answerQuestion удерживается в USERAUTH -> пересопряжение на новый ключ рвёт сокет, answers пуст.
        FakeMac().use { mac ->
            val authEntered = CountDownLatch(1)
            val releaseAuth = CountDownLatch(1)
            val heldClosed = CountDownLatch(1)
            mac.userAuthEntered = authEntered
            mac.releaseUserAuth = releaseAuth
            mac.heldSessionClosed = heldClosed
            mac.holdUserAuthWhen = { it == 1 }
            loggedInTo(mac) {
                val hostA = Host("Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = false)
                store.save(hostA)
                val oldEpoch = HostEpochs.current(ctx, hostA)!!
                val done = CountDownLatch(1)
                val worker = kotlin.concurrent.thread(name = "answer-auth-hold") {
                    val abort = AbortHandle()
                    val unreg = HostEpochs.registerAbort(ctx, hostA, oldEpoch, abort)!!
                    try {
                        runCatching {
                            val c = HostLogin.open(hostA, abort)
                            val unregConn = abort.onAbort { runCatching { c.close() } }
                            try {
                                c.answerQuestion("P1", kotlinx.serialization.json.buildJsonObject { put("button", kotlinx.serialization.json.JsonPrimitive("y")) }, admitted = { HostEpochs.isCurrent(ctx, hostA, oldEpoch) && !abort.isAborted })
                            } finally { unregConn(); c.close() }
                        }
                    } finally {
                        unreg()
                        done.countDown()
                    }
                }
                try {
                    assertTrue("Answer USERAUTH did not start", authEntered.await(10, TimeUnit.SECONDS))
                    val replacement = hostA.copy(hostKey = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIExampleActionRepl", presence = true)
                    store.save(replacement)
                    assertTrue("Held answer USERAUTH session did not close", heldClosed.await(5, TimeUnit.SECONDS))
                    assertTrue("Answer worker did not exit before gate release", done.await(5, TimeUnit.SECONDS))
                    worker.join(5_000)
                    releaseAuth.countDown()
                    assertTrue("Retired answerQuestion reached Mac: ${mac.answers}", mac.answers.isEmpty())
                } finally {
                    releaseAuth.countDown()
                    store.remove(hostA.copy(hostKey = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIExampleActionRepl", presence = true))
                }
            }
        }

        // Часть 3: проверка admitted() непосредственно между openSession() и execCommand() без закрытия сокета.
        FakeMac().use { mac ->
            val openEntered = CountDownLatch(1)
            val releaseOpen = CountDownLatch(1)
            mac.channelOpenEntered = openEntered
            mac.releaseChannelOpen = releaseOpen
            mac.holdChannelOpenWhen = { it == 1 }
            loggedInTo(mac) {
                val hostA = Host("Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true)
                val c = HostLogin.open(hostA)
                val admittedFlag = AtomicBoolean(true)
                val threw = AtomicBoolean(false)
                val worker = kotlin.concurrent.thread(name = "exec-fence-test") {
                    try {
                        c.run(Remote.agtermctl("session rename S-1"), admitted = { admittedFlag.get() })
                    } catch (_: java.io.InterruptedIOException) {
                        threw.set(true)
                    }
                }
                try {
                    assertTrue(openEntered.await(10, TimeUnit.SECONDS))
                    admittedFlag.set(false)
                    releaseOpen.countDown()
                    worker.join(5_000)
                    assertTrue("HostConnection.run must abort before execCommand when admitted flips false", threw.get())
                    assertTrue("Command must not reach Mac after admitted flipped false", mac.sessionCommands.isEmpty())
                } finally {
                    releaseOpen.countDown()
                    c.close()
                }
            }
        }
    }

    // Нажатие на сам заголовок удалённой папки X до перерисовки (Main заморожен) не возвращает её свёртку
    // ни в хранилище, ни при последующем возврате того же UUID через дельту workspace.added;
    // а повторное нажатие уже после workspace.added сворачивает её штатно.
    @Test fun tappingRemovedWorkspaceHeaderBeforeRecompositionDoesNotResurrectFoldOnDeltaReAdd() {
        val store = HostStore(ctx)
        val studio = host("Studio", "studio.example.ts.net", "TapRemovedX")
        store.save(studio)
        val epoch = HostEpochs.current(ctx, studio)!!
        val w1 = MacFeed.Window("WIN-1", "Office")
        val snapWithX = CatalogSnapshot("e1", 1, workspaces = listOf(
            CatalogWorkspace("WS-X", "Backend", sessions = listOf(session("SX", "x"))),
            CatalogWorkspace("WS-KEEP", "Keep", sessions = listOf(session("SK", "k"))),
        ))
        // Регистрируем начальный целый снимок с WS-X и сворачиваем WS-X.
        Folds.onWholeSnapshot(
            ctx, studio, "WIN-1",
            WindowFoldState(1L, presentIds = setOf("WS-X", "WS-KEEP"), legacyTitles = mapOf("WS-X" to "Backend", "WS-KEEP" to "Keep")),
            completeCatalog = true, epoch = epoch,
        )
        Folds.set(ctx, studio, setOf(workspaceFold("WIN-1", "WS-X")), epoch)

        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                SessionsScreen(
                    title = studio.name,
                    state = liveState(listOf(w1 to snapWithX)),
                    onOpen = {},
                    onRetry = {},
                    onForget = {},
                    initialFolded = Folds.get(ctx, studio),
                    foldedFlow = Folds.flow(ctx, studio),
                    onToggleFold = { header -> Folds.toggle(ctx, studio, header, epoch) },
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("workspace:WIN-1:WS-X").assertExists()

        // Замораживаем Main с видимым заголовком WS-X, принимаем реальный целый снимок без WS-X и жмём прямо на WS-X.
        rule.mainClock.autoAdvance = false
        try {
            Folds.onWholeSnapshot(
                ctx, studio, "WIN-1",
                WindowFoldState(2L, presentIds = setOf("WS-KEEP"), legacyTitles = mapOf("WS-KEEP" to "Keep")),
                completeCatalog = true, epoch = epoch,
            )
            assertTrue("Whole snapshot must prune WS-X", Folds.get(ctx, studio).isEmpty())

            rule.onNodeWithTag("workspace:WIN-1:WS-X").performSemanticsAction(SemanticsActions.OnClick)
            assertTrue("Stale tap on removed workspace X resurrected its fold", Folds.get(ctx, studio).isEmpty())
            Folds.resetMemory(ctx)
            // Восстанавливаем liveWorkspaces после resetMemory через тот же снимок и проверяем диск.
            assertTrue("Persisted folds must stay empty after stale tap on X", Folds.get(ctx, studio).isEmpty())
        } finally {
            rule.mainClock.autoAdvance = true
        }

        // Возвращаем WS-X тем же UUID через дельту workspace.added: папка остаётся развёрнутой.
        Folds.onWholeSnapshot(
            ctx, studio, "WIN-1",
            WindowFoldState(2L, presentIds = setOf("WS-KEEP"), legacyTitles = mapOf("WS-KEEP" to "Keep")),
            completeCatalog = true, epoch = epoch,
        )
        Folds.onWorkspaceAdded(ctx, studio, "WIN-1", "WS-X", epoch)
        val headerX = SessionRow.Header("Backend", SessionRow.Kind.WORKSPACE, key = "WS-X", window = "WIN-1")
        assertFalse("Delta re-added WS-X must remain unfolded", FoldKeys.isFolded(headerX, Folds.get(ctx, studio)))

        // А легитимное нажатие после workspace.added сворачивает WS-X штатно.
        Folds.toggle(ctx, studio, headerX, epoch)
        assertTrue("Legitimate tap on delta-added WS-X must fold it", workspaceFold("WIN-1", "WS-X") in Folds.get(ctx, studio))
    }

    // Неперенесённое старое имя папки (пока окно B ещё загружается) применяется к окну A ровно один раз:
    // если целый снимок A затем опустил папку X, возврат X дельтой (и даже новый целый снимок A) не сворачивает X
    // обратно, тогда как окно B при завершении загрузки успешно мигрирует свою папку Y с тем же именем.
    @Test fun retainedLegacyTitleDoesNotRefoldPrunedWorkspaceWhileOtherWindowIsPending() {
        val store = HostStore(ctx)
        val studio = host("Studio", "studio.example.ts.net", "LegacyRetain")
        store.save(studio)
        val epoch = HostEpochs.current(ctx, studio)!!

        // Исходная запись прежней версии: сырое имя "Backend" в SharedPreferences.
        ctx.getSharedPreferences("folds", Context.MODE_PRIVATE).edit()
            .putStringSet(studio.streamKey, setOf("Backend"))
            .commit()
        Folds.resetMemory(ctx)

        val headerX = SessionRow.Header("Backend", SessionRow.Kind.WORKSPACE, key = "WS-X", window = "WIN-A")
        val headerY = SessionRow.Header("Backend", SessionRow.Kind.WORKSPACE, key = "WS-Y", window = "WIN-B")

        // 1) Окно A присылает первый целый снимок с WS-X ("Backend"), окно B ещё грузится (completeCatalog = false).
        Folds.onWholeSnapshot(
            ctx, studio, "WIN-A",
            WindowFoldState(1L, presentIds = setOf("WS-X", "WS-A2"), legacyTitles = mapOf("WS-X" to "Backend", "WS-A2" to "Infra")),
            completeCatalog = false, epoch = epoch,
        )
        assertTrue(workspaceFold("WIN-A", "WS-X") in Folds.get(ctx, studio))
        assertTrue("Backend" in Folds.get(ctx, studio)) // ещё нужно для окна B

        // 2) Окно A присылает второй целый снимок, ОПУСКАЯ WS-X (окно B всё ещё не дошло).
        Folds.onWholeSnapshot(
            ctx, studio, "WIN-A",
            WindowFoldState(2L, presentIds = setOf("WS-A2"), legacyTitles = mapOf("WS-A2" to "Infra")),
            completeCatalog = false, epoch = epoch,
        )
        assertFalse("Whole omission must prune WIN-A:WS-X", workspaceFold("WIN-A", "WS-X") in Folds.get(ctx, studio))

        // 3) Дельта workspace.added возвращает WS-X ("Backend") в окно A, пока B ещё грузится:
        // сырой fallback "Backend" НЕ должен снова сворачивать WS-X в окне A!
        Folds.onWorkspaceAdded(ctx, studio, "WIN-A", "WS-X", epoch)
        assertFalse("Retained legacy title must not re-fold pruned WS-X on delta re-add", FoldKeys.isFolded(headerX, Folds.get(ctx, studio)))
        // При этом в немигрировавшем окне B сырой fallback всё ещё действует до его первого снимка.
        assertTrue("Pending window B must still see legacy fold before its first snapshot", FoldKeys.isFolded(headerY, Folds.get(ctx, studio)))

        // 4) Третий целый снимок окна A снова содержит WS-X ("Backend"), пока B всё ещё грузится:
        // WS-X НЕ должно повторно записаться в свёртки!
        Folds.onWholeSnapshot(
            ctx, studio, "WIN-A",
            WindowFoldState(3L, presentIds = setOf("WS-X", "WS-A2"), legacyTitles = mapOf("WS-X" to "Backend", "WS-A2" to "Infra")),
            completeCatalog = false, epoch = epoch,
        )
        assertFalse("Later whole snapshot of A must not re-persist legacy fold for WS-X", workspaceFold("WIN-A", "WS-X") in Folds.get(ctx, studio))

        // 5) Наконец окно B присылает свой целый снимок с WS-Y ("Backend") (completeCatalog = true):
        // B мигрирует WS-Y, сырое "Backend" и маркеры уходят, а WS-X в окне A остаётся развёрнутым.
        Folds.onWholeSnapshot(
            ctx, studio, "WIN-B",
            WindowFoldState(4L, presentIds = setOf("WS-Y"), legacyTitles = mapOf("WS-Y" to "Backend")),
            completeCatalog = true, epoch = epoch,
        )
        assertEquals(setOf(workspaceFold("WIN-B", "WS-Y")), Folds.get(ctx, studio))
        Folds.resetMemory(ctx)
        assertEquals(setOf(workspaceFold("WIN-B", "WS-Y")), Folds.get(ctx, studio))

        // 6) Для контраста: чисто дельтовый Undo (без целого снимка, опускающего WS-Y) сохраняет свёртку WS-Y.
        Folds.onWorkspaceAdded(ctx, studio, "WIN-B", "WS-Y", epoch)
        assertTrue("Delta-only Undo must retain WIN-B:WS-Y fold", FoldKeys.isFolded(headerY, Folds.get(ctx, studio)))
    }

    // Уже открытые соединения терминала (PaneController) и страницы (PageLink/PageServeClient) остаются привязаны к HostEpochs
    // после завершения входа: при Forget при замороженном Main старые сокеты закрываются сразу, а queued PTY-ввод,
    // удержанный attach OPEN и bridge-запрос за семафором не доставляют ни байта на мак.
    @Test fun adoptedTerminalAndPageConnectionsRetireOnForgetBeforeMainDisposalWithZeroLatePayloads() {
        val store = HostStore(ctx)

        // Часть 1: уже открытый терминал + уже открытая страница -> Forget БЕЗ вызова close() ->
        // 0 позднего PTY-ввода, 0 позднего bridge и немедленное закрытие обеих серверных сессий.
        FakeMac().use { mac ->
            mac.pageTokens += "TOK-LIVE"
            mac.pageAttachReply = """{"ok":true,"result":{"companionPage":{"browse":false,"identity":"x","javascript":true,"navigation":true,"page":"P1","persistent":false,"source":{"file":{"path":"/tmp/p.html"}},"token":"TOK-LIVE"}}}"""
            loggedInTo(mac) {
                val hostA = Host("Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true)
                store.save(hostA)
                val epoch = HostEpochs.current(ctx, hostA)!!
                val admitted = { HostEpochs.isCurrent(ctx, hostA, epoch) }
                val pane = CatalogPane("11111111-1111-1111-1111-111111111111", "agterm-11111111111111111111111111111111", endpoint = dev.agdroid.core.CatalogEndpoint("/zmx", "/tmp"))
                val paneCtrl = dev.agdroid.ssh.PaneController(
                    connect = { HostEpochs.openConnection(ctx, hostA, epoch) },
                    pane = pane,
                    agent = false,
                    admitted = admitted,
                )
                val link = PageLink(
                    connectAttempt = { abort -> HostEpochs.openConnection(ctx, hostA, epoch, abort) },
                    session = "S-PAGE",
                    admitted = admitted,
                )
                try {
                    paneCtrl.start(80, 24, object : com.termux.terminal.RemotePty.Sink {
                        override fun onBytes(bytes: ByteArray, length: Int) {
                            val text = String(bytes, 0, length, Charsets.UTF_8)
                            val marker = "\u001b]2;zmx-role;"
                            val i = text.indexOf(marker)
                            if (i >= 0) {
                                val end = text.indexOf("\u001b\\", i + marker.length)
                                if (end > i) paneCtrl.onRoleReport(text.substring(i + marker.length, end))
                            }
                        }
                        override fun onExit(code: Int) {}
                        override fun onGrid(columns: Int, rows: Int) {}
                    })
                    link.start()
                    rule.waitUntil(10_000) { paneCtrl.state.value == dev.agdroid.ssh.PaneController.Phase.Live && paneCtrl.presenceOk }
                    rule.waitUntil(10_000) { link.state.value is PageLink.Phase.Live }

                    // Проверяем, что до Forget и PTY-ввод, и bridge действительно работают.
                    paneCtrl.write("A".toByteArray(), 0, 1)
                    assertEquals('A'.code, mac.attachInput.poll(5, TimeUnit.SECONDS))
                    assertEquals("""{"ok":true}""", link.bridge("""{"op":"before"}"""))
                    val bridgeCountBefore = mac.pageRequests.size

                    // Ставим счётчик закрытия 2 серверных сессий (терминал + страница) и вызываем Forget БЕЗ close()!
                    val twoClosed = CountDownLatch(2)
                    mac.sessionClosed = twoClosed
                    assertTrue(store.remove(hostA, epoch))

                    // При замороженном Main (close() не вызывался!) поздние PTY-ввод и bridge отклоняются.
                    paneCtrl.write("Z".toByteArray(), 0, 1)
                    var bridgeFailed = false
                    try { link.bridge("""{"op":"after"}""") } catch (_: dev.agdroid.ssh.PageServeClient.Failed) { bridgeFailed = true }
                    assertTrue("Retired PageLink.bridge must fail immediately", bridgeFailed)
                    assertTrue("Adopted terminal and page sockets did not close promptly on Forget", twoClosed.await(5, TimeUnit.SECONDS))
                    assertNull("Late PTY bytes reached Mac after Forget", mac.attachInput.poll(150, TimeUnit.MILLISECONDS))
                    assertEquals("Late bridge payload reached Mac after Forget", bridgeCountBefore, mac.pageRequests.size)
                } finally {
                    paneCtrl.close()
                    link.close()
                }
            }
        }

        // Часть 2: удержанный CHANNEL_OPEN для attach в PaneController -> Forget рвёт сокет до снятия задвижки, 0 attach EXEC.
        FakeMac().use { mac ->
            val attachOpenEntered = CountDownLatch(1)
            val releaseAttachOpen = CountDownLatch(1)
            val heldClosed = CountDownLatch(1)
            mac.channelOpenEntered = attachOpenEntered
            mac.releaseChannelOpen = releaseAttachOpen
            mac.heldSessionClosed = heldClosed
            // Канал 1: question presence, канал 2: attach (удерживаем OPEN).
            mac.holdChannelOpenWhen = { it == 2 }
            loggedInTo(mac) {
                val hostA = Host("Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true)
                store.save(hostA)
                val epoch = HostEpochs.current(ctx, hostA)!!
                val pane = CatalogPane("11111111-1111-1111-1111-111111111111", "agterm-11111111111111111111111111111111", endpoint = dev.agdroid.core.CatalogEndpoint("/zmx", "/tmp"))
                val paneCtrl = dev.agdroid.ssh.PaneController(
                    connect = { HostEpochs.openConnection(ctx, hostA, epoch) },
                    pane = pane,
                    agent = false,
                    admitted = { HostEpochs.isCurrent(ctx, hostA, epoch) },
                )
                try {
                    paneCtrl.start(80, 24, object : com.termux.terminal.RemotePty.Sink {
                        override fun onBytes(bytes: ByteArray, length: Int) {}
                        override fun onExit(code: Int) {}
                        override fun onGrid(columns: Int, rows: Int) {}
                    })
                    assertTrue("Attach CHANNEL_OPEN did not start", attachOpenEntered.await(10, TimeUnit.SECONDS))
                    assertTrue(store.remove(hostA, epoch))
                    assertTrue("Held attach session did not close before gate release", heldClosed.await(5, TimeUnit.SECONDS))
                    releaseAttachOpen.countDown()
                    assertTrue("Retired attach EXEC reached Mac: ${mac.attaches}", mac.attaches.isEmpty())
                } finally {
                    releaseAttachOpen.countDown()
                    paneCtrl.close()
                }
            }
        }

        // Часть 3: 9-й bridge-запрос ждёт слот семафора PageServeClient за 8 удержанными -> Forget -> 9-й не уходит на мак.
        FakeMac().use { mac ->
            mac.pageTokens += "TOK-SEM"
            mac.pageAttachReply = """{"ok":true,"result":{"companionPage":{"browse":false,"identity":"x","javascript":true,"navigation":true,"page":"P1","persistent":false,"source":{"file":{"path":"/tmp/p.html"}},"token":"TOK-SEM"}}}"""
            val eightInFlight = CountDownLatch(8)
            val releaseBridges = CountDownLatch(1)
            mac.pageBridge = { req ->
                eightInFlight.countDown()
                releaseBridges.await(10, TimeUnit.SECONDS)
                """{"ok":true}"""
            }
            loggedInTo(mac) {
                val hostA = Host("Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true)
                store.save(hostA)
                val epoch = HostEpochs.current(ctx, hostA)!!
                val link = PageLink(
                    connectAttempt = { abort -> HostEpochs.openConnection(ctx, hostA, epoch, abort) },
                    session = "S-SEM",
                    admitted = { HostEpochs.isCurrent(ctx, hostA, epoch) },
                )
                try {
                    link.start()
                    rule.waitUntil(10_000) { link.state.value is PageLink.Phase.Live }
                    val holders = (1..8).map { i ->
                        kotlin.concurrent.thread(name = "bridge-hold-$i", isDaemon = true) {
                            runCatching { link.bridge("""{"n":$i}""") }
                        }
                    }
                    assertTrue("8 bridge requests did not enter server", eightInFlight.await(10, TimeUnit.SECONDS))
                    val ninthFailed = AtomicBoolean(false)
                    val ninthDone = CountDownLatch(1)
                    kotlin.concurrent.thread(name = "bridge-9th", isDaemon = true) {
                        try {
                            link.bridge("""{"n":9,"late":true}""")
                        } catch (_: dev.agdroid.ssh.PageServeClient.Failed) {
                            ninthFailed.set(true)
                        } finally {
                            ninthDone.countDown()
                        }
                    }
                    // Даём 9-му потоку встать в очередь за семафором (пока 8 слотов заняты).
                    Thread.sleep(50)
                    assertTrue(store.remove(hostA, epoch))
                    releaseBridges.countDown()
                    assertTrue("9th queued bridge did not settle after Forget", ninthDone.await(5, TimeUnit.SECONDS))
                    holders.forEach { it.join(5_000) }
                    assertTrue("9th queued bridge must fail after Forget", ninthFailed.get())
                    assertTrue("9th late bridge frame reached Mac", mac.pageRequests.none { it.contains("\"late\":true") })
                } finally {
                    releaseBridges.countDown()
                    link.close()
                }
            }
        }
    }

    // Интерактивный ввод PIN/отпечатка в SignatureProxy переживает сетевой бюджет USERAUTH (сокета),
    // при этом зависший ответ сервера после подписи всё равно падает по таймауту;
    // а отмена одного ожидающего на реальном PresenceGate немедленно завершает его без позднего USERAUTH,
    // не затрагивая слитого с ним второго ожидающего.
    @Test fun interactiveSignerSurvivesBeyondNetworkReadTimeoutAndPresenceAbortPreservesCoalescedWaiter() {
        val store = HostStore(ctx)
        val kp = dev.agdroid.ssh.ecKeyPair()
        val pubLine = dev.agdroid.ssh.ecOpenSsh(kp)

        // Часть 1: локальная подпись длится 350 мс при сетевом бюджете USERAUTH = 150 мс -> вход УСПЕШЕН!
        FakeMac().use { mac ->
            mac.allowed += pubLine
            val slowSigner = object : com.trilead.ssh2.auth.SignatureProxy(kp.public) {
                override fun sign(message: ByteArray, hashAlgorithm: String): ByteArray {
                    Thread.sleep(350)
                    return com.trilead.ssh2.signature.ECDSASHA2Verify.ECDSASHA2NISTP256Verify.get()
                        .generateSignature(message, kp.private, null)
                }
            }
            val conn = HostConnection.open(
                host = "127.0.0.1",
                port = mac.port,
                user = "me",
                check = dev.agdroid.ssh.HostCheck.Pinned(mac.hostKeyLine),
                auth = HostConnection.Auth.Signer(slowSigner),
                connectTimeoutMs = 150,
                authNetworkTimeoutMs = 150,
            )
            try {
                val res = conn.run(Remote.agtermctl("version --json"))
                assertEquals(0, res.status)
            } finally {
                conn.close()
            }

            // Для контраста: если сам сервер держит ответ после подписи дольше authNetworkTimeoutMs = 200 мс -> SocketTimeoutException.
            val authEntered = CountDownLatch(1)
            val releaseAuth = CountDownLatch(1)
            mac.userAuthEntered = authEntered
            mac.releaseUserAuth = releaseAuth
            mac.holdUserAuthWhen = { true }
            try {
                var timedOut = false
                try {
                    HostConnection.open(
                        host = "127.0.0.1",
                        port = mac.port,
                        user = "me",
                        check = dev.agdroid.ssh.HostCheck.Pinned(mac.hostKeyLine),
                        auth = HostConnection.Auth.Key(kp),
                        authNetworkTimeoutMs = 200,
                    ).close()
                } catch (_: java.net.SocketTimeoutException) {
                    timedOut = true
                }
                assertTrue("Server stall after signing must still trip authNetworkTimeoutMs", timedOut)
            } finally {
                releaseAuth.countDown()
            }
        }

        // Часть 2: реальный PresenceGate с двумя слитыми ожидающими (hostA и hostB):
        // Forget(hostA) немедленно будит и завершает вход hostA без USERAUTH, а hostB остаётся ждать и успешно входит после done(true).
        FakeMac().use { macA ->
            FakeMac().use { macB ->
                macA.allowed += pubLine
                macB.allowed += pubLine
                val gate = dev.agdroid.ssh.PresenceGate(waitMs = 10_000)
                val promptCount = AtomicInteger(0)
                val promptShown = CountDownLatch(1)
                val promptAnswer = AtomicReference<((Boolean) -> Unit)?>(null)
                gate.asker = { done ->
                    promptCount.incrementAndGet()
                    promptAnswer.set(done)
                    promptShown.countDown()
                    true
                }
                val signerEntered = CountDownLatch(2)
                fun presenceSigner(): HostConnection.Auth.Signer = HostConnection.Auth.Signer(
                    object : com.trilead.ssh2.auth.SignatureProxy(kp.public) {
                        override fun sign(message: ByteArray, hashAlgorithm: String): ByteArray {
                            val abort = HostConnection.currentAuthAbort()
                            signerEntered.countDown()
                            val ok = gate.await(abort)
                            if (abort?.isAborted == true) throw java.io.InterruptedIOException("Connection aborted")
                            if (!ok) throw dev.agdroid.ssh.PresenceNeeded()
                            return com.trilead.ssh2.signature.ECDSASHA2Verify.ECDSASHA2NISTP256Verify.get()
                                .generateSignature(message, kp.private, null)
                        }
                    },
                )
                val hostA = Host("StudioA", "127.0.0.1", macA.port, "me", macA.hostKeyLine, "mac", presence = true)
                val hostB = Host("StudioB", "127.0.0.1", macB.port, "me", macB.hostKeyLine, "mac", presence = true)
                store.save(hostA)
                store.save(hostB)
                val epochA = HostEpochs.current(ctx, hostA)!!
                val epochB = HostEpochs.current(ctx, hostB)!!

                val aAborted = AtomicBoolean(false)
                val aDone = CountDownLatch(1)
                val bSucceeded = AtomicBoolean(false)
                val bDone = CountDownLatch(1)
                val prevAuth = HostLogin.auth
                HostLogin.auth = { presenceSigner() }
                try {
                    kotlin.concurrent.thread(name = "presence-hostA", isDaemon = true) {
                        try {
                            HostEpochs.openConnection(ctx, hostA, epochA).close()
                        } catch (_: java.io.InterruptedIOException) {
                            aAborted.set(true)
                        } finally {
                            aDone.countDown()
                        }
                    }
                    kotlin.concurrent.thread(name = "presence-hostB", isDaemon = true) {
                        try {
                            val c = HostEpochs.openConnection(ctx, hostB, epochB)
                            c.close()
                            bSucceeded.set(true)
                        } catch (_: Exception) {
                        } finally {
                            bDone.countDown()
                        }
                    }
                    assertTrue("Both waiters did not enter PresenceGate", signerEntered.await(10, TimeUnit.SECONDS))
                    assertTrue("Presence prompt was not shown", promptShown.await(5, TimeUnit.SECONDS))
                    assertEquals("Both waiters must coalesce into one prompt", 1, promptCount.get())

                    // Забываем hostA, пока диалог PIN ещё ждёт ответа пользователя:
                    // hostA завершается НЕМЕДЛЕННО без отправки USERAUTH, а hostB всё ещё ждёт диалог.
                    assertTrue(store.remove(hostA, epochA))
                    assertTrue("Retired waiter A did not wake immediately on Forget", aDone.await(5, TimeUnit.SECONDS))
                    assertTrue("Retired waiter A should exit with InterruptedIOException", aAborted.get())
                    assertEquals("Retired waiter A must not send signed USERAUTH to macA", 0, macA.authAttempts.get())
                    assertFalse("Coalesced waiter B must stay waiting until user answers prompt", bDone.await(150, TimeUnit.MILLISECONDS))

                    // Пользователь подтверждает PIN -> слитый ожидающий B успешно входит на macB!
                    promptAnswer.get()!!.invoke(true)
                    assertTrue("Coalesced waiter B did not finish after prompt accepted", bDone.await(5, TimeUnit.SECONDS))
                    assertTrue("Coalesced waiter B must authenticate cleanly", bSucceeded.get())
                    assertTrue(macB.authAttempts.get() >= 1)
                    assertEquals("macA still must receive zero USERAUTH after prompt accepted", 0, macA.authAttempts.get())
                } finally {
                    HostLogin.auth = prevAuth
                    store.remove(hostB)
                }
            }
        }
    }

    // Отзыв поколения атомарно помечает зарегистрированный AbortHandle отозванным ДО выполнения физического сброса,
    // а проба «мак свободен» в HostWatch привязана к поколению хоста и прекращает попытки ещё до пересборки WatchService.
    @Test fun retiredHostMarksAbortAtomicallyBeforeCleanupAndBlocksWatchProbeBeforeServiceRebuild() {
        val store = HostStore(ctx)
        val win = "7AD05211-9E89-434B-BA33-41F431BE096D"
        val blockedSnap = listOf(
            """{"frame":{"hello":{"epoch":"E-PRE","version":1},"kind":"hello"},"kind":"catalog.window","window":"$win"}""",
            """{"frame":{"epoch":"E-PRE","kind":"snapshot","rev":0,"snapshot":{"catalogID":"C1","epoch":"E-PRE","rev":0,"workspaces":[{"id":"WS-1","name":"Work","sessions":[{"id":"S-WAIT","lifecycle":"live","name":"deploy","primary":"P1","status":{"state":"blocked"},"panes":[{"identity":"P1","daemon":"agterm-1"}]}]}]}},"kind":"catalog.window","window":"$win"}""",
        )

        // Часть 1: HostEpochs.onRemoved помечает AbortHandle отозванным ДО запуска возвращённых teardowns (физического сброса) ->
        // старый вход, дошедший до проверки pre-auth, немедленно останавливается с 0 USERAUTH.
        FakeMac().use { mac ->
            loggedInTo(mac) {
                val hostA = Host("Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true)
                store.save(hostA)
                val epoch = HostEpochs.current(ctx, hostA)!!
                val abort = AbortHandle()
                val physicalCalled = AtomicBoolean(false)
                abort.onAbort { physicalCalled.set(true) }
                val unreg = HostEpochs.registerAbort(ctx, hostA, epoch, abort)!!
                try {
                    val teardowns = HostEpochs.onRemoved(ctx, hostA)
                    // К этому моменту физический сброс ещё НЕ вызван, но ручка УЖЕ логически отозвана!
                    assertFalse("Physical teardown should stay deferred until caller runs it outside lock", physicalCalled.get())
                    assertTrue("AbortHandle must be marked aborted atomically with epoch revocation", abort.isAborted)

                    var aborted = false
                    try {
                        HostLogin.open(hostA, abort).close()
                    } catch (_: java.io.InterruptedIOException) {
                        aborted = true
                    }
                    assertTrue(aborted)
                    assertEquals("Pre-auth retired login must send zero USERAUTH", 0, mac.authAttempts.get())

                    teardowns.forEach { it() }
                    assertTrue(physicalCalled.get())
                } finally {
                    unreg()
                    store.remove(hostA)
                }
            }
        }

        // Часть 2: HostWatch (как в продакшен-WatchService) привязан к HostEpochs:
        // после Forget, даже ДО вызова watch.stop() (до пересборки WatchService), ни один тик пробы не шлёт USERAUTH/EXEC.
        FakeMac().use { mac ->
            mac.windowReply = { blockedSnap }
            loggedInTo(mac) {
                val hostA = Host("Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true)
                store.save(hostA)
                val epoch = HostEpochs.current(ctx, hostA)!!
                val hubKey = CatalogHub.keyFor(hostA.streamKey, epoch)
                val connectAttempt: (AbortHandle) -> HostConnection = { abort -> HostLogin.open(hostA, abort) }
                val watch = HostWatch(
                    connect = { HostEpochs.openConnection(ctx, hostA, epoch, opener = connectAttempt) },
                    onAlert = {},
                    acquire = { CatalogHub.shared.acquireForHost(ctx, hostA, epoch, connectAttempt) },
                    release = { CatalogHub.shared.release(hubKey, it) },
                    awayEveryMs = 30L,
                    connectProbe = { abort -> HostEpochs.openConnection(ctx, hostA, epoch, abort, connectAttempt) },
                    admitted = { HostEpochs.isCurrent(ctx, hostA, epoch) },
                )
                try {
                    watch.start()
                    rule.waitUntil(10_000) { mac.awayProbes.get() >= 1 }

                    // Забываем хост, намеренно НЕ останавливая watch (имитация окна до пересборки WatchService).
                    assertTrue(store.remove(hostA, epoch))
                    assertTrue(watch.awaitProbeIdle(5_000))
                    val probesAfterForget = mac.awayProbes.get()
                    val authsAfterForget = mac.authAttempts.get()

                    // Ждём несколько периодов awayEveryMs (30 мс): ни новых проб, ни новых входов!
                    Thread.sleep(180)
                    assertEquals("Away probe ran after Forget before WatchService rebuild", probesAfterForget, mac.awayProbes.get())
                    assertEquals("Away probe dialed USERAUTH after Forget before WatchService rebuild", authsAfterForget, mac.authAttempts.get())
                } finally {
                    watch.stop()
                }
            }
        }
    }

    // Нажатие на устаревший заголовок после реальной дельты workspace.removed по SSH (CatalogHub -> CatalogStream -> Folds)
    // не переворачивает сохранённую свёртку, которую затем восстанавливает реальный Undo (workspace.added с тем же UUID).
    @Test fun tappingStaleHeaderAfterDeltaRemovalDoesNotFlipFoldRestoredByUndo() {
        val store = HostStore(ctx)
        val w1 = "7AD05211-9E89-434B-BA33-41F431BE096D"
        val wsX = "AAAAAAAA-AAAA-4AAA-8AAA-AAAAAAAAAAAA"
        val wsKeep = "BBBBBBBB-BBBB-4BBB-8BBB-BBBBBBBBBBBB"
        val snapWithX = listOf(
            """{"frame":{"hello":{"epoch":"e1","version":1},"kind":"hello"},"kind":"catalog.window","window":"$w1"}""",
            """{"frame":{"epoch":"e1","kind":"snapshot","rev":1,"snapshot":{"catalogID":"C1","epoch":"e1","rev":1,"workspaces":[{"id":"$wsX","name":"Backend","sessions":[{"id":"SX","lifecycle":"live","name":"x","primary":"PX","panes":[{"identity":"PX","daemon":"agterm-1"}]}]},{"id":"$wsKeep","name":"Keep","sessions":[{"id":"SK","lifecycle":"live","name":"k","primary":"PK","panes":[{"identity":"PK","daemon":"agterm-1"}]}]}]}},"kind":"catalog.window","window":"$w1"}""",
        )

        FakeMac().use { mac ->
            mac.windowReply = { snapWithX }
            loggedInTo(mac) {
                val studio = Host("Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true)
                store.save(studio)
                val epoch = HostEpochs.current(ctx, studio)!!
                val hubKey = CatalogHub.keyFor(studio.streamKey, epoch)
                val stream = CatalogHub.shared.acquireForHost(ctx, studio, epoch) { HostLogin.open(studio, it) }!!
                try {
                    rule.setContent {
                        MaterialTheme(colorScheme = darkColorScheme()) {
                            val st by stream.state.collectAsState()
                            SessionsScreen(
                                title = studio.name,
                                state = st,
                                onOpen = {},
                                onRetry = {},
                                onForget = {},
                                initialFolded = Folds.get(ctx, studio),
                                foldedFlow = Folds.flow(ctx, studio),
                                onToggleFold = { header -> Folds.toggle(ctx, studio, header, epoch) },
                            )
                        }
                    }
                    rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("workspace:$w1:$wsX")).fetchSemanticsNodes().isNotEmpty() }
                    Folds.set(ctx, studio, setOf(workspaceFold(w1, wsX)), epoch)
                    rule.waitForIdle()

                    // Замораживаем Main с видимым заголовком WS-X, шлём реальную дельту workspace.removed по SSH,
                    // ждём её обработки в CatalogStream (state.rows без WS-X) и нажимаем на устаревший заголовок до перерисовки.
                    rule.mainClock.autoAdvance = false
                    try {
                        mac.catalogOut!!.invoke("""{"frame":{"epoch":"e1","kind":"workspace.removed","rev":2,"id":"$wsX"},"kind":"catalog.window","window":"$w1"}""")
                        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                        while (stream.state.value.rows.any { it is SessionRow.Header && it.key == wsX } && System.nanoTime() < deadline) {
                            Thread.sleep(10)
                        }
                        assertFalse(stream.state.value.rows.any { it is SessionRow.Header && it.key == wsX })
                        // Дельта удаления не чистит сохранённую свёртку.
                        assertEquals(setOf(workspaceFold(w1, wsX)), Folds.get(ctx, studio))

                        // Нажатие на устаревший заголовок WS-X до перерисовки не переворачивает свёртку!
                        rule.onNodeWithTag("workspace:$w1:$wsX").performSemanticsAction(SemanticsActions.OnClick)
                        assertEquals("Stale tap after removal delta flipped Undo fold", setOf(workspaceFold(w1, wsX)), Folds.get(ctx, studio))
                    } finally {
                        rule.mainClock.autoAdvance = true
                    }

                    // Реальный Undo (workspace.added с тем же UUID WS-X) по SSH: папка возвращается с исходной свёрткой!
                    mac.catalogOut!!.invoke("""{"frame":{"epoch":"e1","kind":"workspace.added","rev":3,"index":0,"workspace":{"id":"$wsX","name":"Backend","sessions":[]}},"kind":"catalog.window","window":"$w1"}""")
                    mac.catalogOut!!.invoke("""{"frame":{"epoch":"e1","kind":"session.added","rev":4,"workspace":"$wsX","index":0,"session":{"id":"SX","lifecycle":"live","name":"x","primary":"PX","panes":[{"identity":"PX","daemon":"agterm-1"}]}},"kind":"catalog.window","window":"$w1"}""")
                    rule.waitUntil(10_000) { stream.state.value.rows.any { it is SessionRow.Header && it.key == wsX } }
                    val headerX = SessionRow.Header("Backend", SessionRow.Kind.WORKSPACE, key = wsX, window = w1)
                    assertTrue("Undo must restore original folded state of WS-X", FoldKeys.isFolded(headerX, Folds.get(ctx, studio)))

                    // А последующее легитимное нажатие после Undo разворачивает WS-X штатно.
                    Folds.toggle(ctx, studio, headerX, epoch)
                    assertFalse("Legitimate tap after Undo must unfold WS-X", FoldKeys.isFolded(headerX, Folds.get(ctx, studio)))
                } finally {
                    CatalogHub.shared.release(hubKey, stream)
                }
            }
        }
    }

    // 1) Проброс loopback-ссылки (PanePages.openLink / PhoneForward) после Forget отклоняет новые подключения
    //    и прекращает пересылку байт на открытом соединении без ожидания асинхронного закрытия сокета;
    // 2) Закрытие страницы панели (PanePages.closeByUser, вызываемое с Main) не блокируется удержанным SSH-входом.
    @Test fun panePagesForwardedTrafficStopsOnForgetAndCloseByUserDoesNotBlockOnHeldLogin() {
        val store = HostStore(ctx)

        // Часть 1: проброс loopback-ссылки работает до Forget, а после Forget прекращает пересылку байт и отклоняет openLink.
        val devServer = java.net.ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
        val received = java.util.concurrent.LinkedBlockingQueue<String>()
        val serverConnAccepted = CountDownLatch(1)
        val devThread = kotlin.concurrent.thread(name = "dev-echo", isDaemon = true) {
            runCatching {
                devServer.accept().use { sock ->
                    serverConnAccepted.countDown()
                    val buf = ByteArray(1024)
                    val inp = sock.getInputStream()
                    while (true) {
                        val n = inp.read(buf)
                        if (n <= 0) break
                        received.offer(String(buf, 0, n, Charsets.UTF_8))
                    }
                }
            }
        }
        try {
            FakeMac().use { mac ->
                loggedInTo(mac) {
                    val hostA = Host("Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true)
                    store.save(hostA)
                    val epoch = HostEpochs.current(ctx, hostA)!!
                    val admitted = { HostEpochs.isCurrent(ctx, hostA, epoch) }
                    val pages = dev.agdroid.ssh.PanePages(
                        connect = { HostEpochs.openConnection(ctx, hostA, epoch) },
                        send = {},
                        admitted = admitted,
                    )
                    try {
                        assertTrue(pages.openLink("http://127.0.0.1:${devServer.localPort}/"))
                        val port = pages.shown.value.single().forward!!.port
                        java.net.Socket("127.0.0.1", port).use { clientSock ->
                            val out = clientSock.getOutputStream()
                            out.write("before".toByteArray())
                            out.flush()
                            assertTrue(serverConnAccepted.await(5, TimeUnit.SECONDS))
                            assertEquals("before", received.poll(5, TimeUnit.SECONDS))

                            // Forget без закрытия pages/forward: дальнейшие байты не должны уйти на сервер, и openLink отклонён.
                            assertTrue(store.remove(hostA, epoch))
                            runCatching {
                                out.write("after-forget".toByteArray())
                                out.flush()
                            }
                            assertNull("Forwarded payload reached Mac after Forget", received.poll(200, TimeUnit.MILLISECONDS))
                            assertFalse("Retired PanePages.openLink must refuse new forward", pages.openLink("http://127.0.0.1:${devServer.localPort}/"))
                        }
                    } finally {
                        pages.close()
                    }
                }
            }
        } finally {
            runCatching { devServer.close() }
            devThread.join(2_000)
        }

        // Часть 2: PanePages.closeByUser возвращается немедленно, пока фоновый page-serve удерживается на SSH-входе.
        val loginEntered = CountDownLatch(1)
        val releaseLogin = CountDownLatch(1)
        val pageId = "11111111-1111-4111-8111-111111111111"
        val sentFrames = CopyOnWriteArrayList<String>()
        val pages = dev.agdroid.ssh.PanePages(
            connect = {
                loginEntered.countDown()
                releaseLogin.await(10, TimeUnit.SECONDS)
                throw java.io.IOException("aborted")
            },
            send = { sentFrames += it },
            admitted = { true },
        )
        try {
            val page = dev.agdroid.core.PresentationPage(
                page = pageId,
                token = "TOK-HOLD",
                identity = "p.html",
                source = dev.agdroid.core.PageSource.File("/tmp/p.html", "/tmp"),
                javascript = false,
                navigation = false,
                browse = false,
                persistent = false,
            )
            pages.request(dev.agdroid.core.Presentation.Frame.PageRequest(gen = 1, rev = 1, pageId = pageId, offer = 1, pane = "P1", page = page), leading = true, pane = "P1")
            assertTrue("Background page-serve login did not start", loginEntered.await(5, TimeUnit.SECONDS))

            val t0 = System.nanoTime()
            pages.closeByUser(pageId)
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
            assertTrue("PanePages.closeByUser blocked on held SSH login (${elapsedMs}ms)", elapsedMs < 500)
            assertTrue(pages.shown.value.isEmpty())
            assertTrue(sentFrames.any { it.contains("page.closed") })
        } finally {
            releaseLogin.countDown()
            pages.close()
        }

        // Часть 3: закрытие forwarded-страницы во время удержанного SSH-входа не открывает direct-tcpip туннель на маке,
        // даже когда вход после этого завершается успешным соединением!
        val retiredDev = java.net.ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
        val retiredDevAccepted = CountDownLatch(1)
        val retiredDevThread = kotlin.concurrent.thread(name = "dev-retired-check", isDaemon = true) {
            runCatching { retiredDev.accept().use { retiredDevAccepted.countDown() } }
        }
        try {
            FakeMac().use { mac ->
                loggedInTo(mac) {
                    val hostA = Host("Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true)
                    store.save(hostA)
                    val epoch = HostEpochs.current(ctx, hostA)!!
                    val holdEntered = CountDownLatch(1)
                    val releaseHold = CountDownLatch(1)
                    val pagesClosed = dev.agdroid.ssh.PanePages(
                        connect = {
                            holdEntered.countDown()
                            releaseHold.await(10, TimeUnit.SECONDS)
                            HostEpochs.openConnection(ctx, hostA, epoch)
                        },
                        send = {},
                        admitted = { HostEpochs.isCurrent(ctx, hostA, epoch) },
                    )
                    try {
                        assertTrue(pagesClosed.openLink("http://127.0.0.1:${retiredDev.localPort}/"))
                        val shown = pagesClosed.shown.value.single()
                        val client = java.net.Socket("127.0.0.1", shown.forward!!.port)
                        try {
                            assertTrue("Forward login did not start", holdEntered.await(5, TimeUnit.SECONDS))
                            // Закрываем страницу, пока SSH-вход ещё удерживается, затем отпускаем вход.
                            pagesClosed.closeByUser(shown.page.page)
                            releaseHold.countDown()
                            assertFalse("Retired forward opened direct-tcpip tunnel after page close", retiredDevAccepted.await(250, TimeUnit.MILLISECONDS))
                        } finally {
                            runCatching { client.close() }
                        }
                    } finally {
                        releaseHold.countDown()
                        pagesClosed.close()
                        store.remove(hostA)
                    }
                }
            }
        } finally {
            runCatching { retiredDev.close() }
            retiredDevThread.join(2_000)
        }

        // Часть 3б: страница закрыта, пока вызов HostConnection.tunnel() стоит в очереди на мониторе Connection
        // за другим удержанным CHANNEL_OPEN -> после освобождения монитора direct-tcpip на мак не отправляется!
        val queuedDev = java.net.ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
        val queuedDevAccepted = CountDownLatch(1)
        val queuedDevThread = kotlin.concurrent.thread(name = "dev-queued-check", isDaemon = true) {
            runCatching { queuedDev.accept().use { queuedDevAccepted.countDown() } }
        }
        try {
            FakeMac().use { mac ->
                val openEntered = CountDownLatch(1)
                val releaseOpen = CountDownLatch(1)
                mac.channelOpenEntered = openEntered
                mac.releaseChannelOpen = releaseOpen
                mac.holdChannelOpenWhen = { it == 1 }
                loggedInTo(mac) {
                    val hostA = Host("Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true)
                    store.save(hostA)
                    val epoch = HostEpochs.current(ctx, hostA)!!
                    val sharedConn = HostEpochs.openConnection(ctx, hostA, epoch)
                    val tunnelEntered = CountDownLatch(1)
                    val tunnelAborted = CountDownLatch(1)
                    val pageOpen = AtomicBoolean(true)
                    val holder = kotlin.concurrent.thread(name = "conn-monitor-holder", isDaemon = true) {
                        runCatching { sharedConn.run(Remote.agtermctl("version --json")) }
                    }
                    try {
                        assertTrue("First CHANNEL_OPEN did not acquire Connection monitor", openEntered.await(10, TimeUnit.SECONDS))
                        val tunnelThread = kotlin.concurrent.thread(name = "queued-tunnel", isDaemon = true) {
                            tunnelEntered.countDown()
                            try {
                                sharedConn.tunnel("127.0.0.1", queuedDev.localPort, admitted = { pageOpen.get() })
                            } catch (_: java.io.InterruptedIOException) {
                                tunnelAborted.countDown()
                            }
                        }
                        assertTrue(tunnelEntered.await(5, TimeUnit.SECONDS))
                        // Ждём, пока tunnelThread реально встанет в BLOCKED на мониторе Connection.
                        val waitBlocked = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                        while (tunnelThread.state != Thread.State.BLOCKED && System.nanoTime() < waitBlocked) {
                            Thread.sleep(5)
                        }
                        assertEquals("Tunnel thread should be queued on Connection monitor", Thread.State.BLOCKED, tunnelThread.state)

                        // Пользователь закрывает страницу, пока tunnelThread ждёт монитор, затем освобождаем первый OPEN.
                        pageOpen.set(false)
                        releaseOpen.countDown()
                        assertTrue("Queued tunnel did not abort on monitor acquisition after page close", tunnelAborted.await(5, TimeUnit.SECONDS))
                        tunnelThread.join(2_000)
                        assertFalse("Queued tunnel opened direct-tcpip after page close", queuedDevAccepted.await(200, TimeUnit.MILLISECONDS))
                    } finally {
                        releaseOpen.countDown()
                        sharedConn.close()
                        holder.join(2_000)
                        store.remove(hostA)
                    }
                }
            }
        } finally {
            runCatching { queuedDev.close() }
            queuedDevThread.join(2_000)
        }

        // Часть 4: два параллельных запроса на PanePages сериализуются на dialLock (1 SSH-вход, второе соединение
        // не заменяет и не обрывает активный канал первого).
        val concDev = java.net.ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
        val concThread = kotlin.concurrent.thread(name = "dev-concurrent", isDaemon = true) {
            repeat(2) { idx ->
                runCatching {
                    val s = concDev.accept()
                    kotlin.concurrent.thread(name = "dev-resp-$idx", isDaemon = true) {
                        runCatching {
                            s.use {
                                it.getOutputStream().write("ok-$idx".toByteArray())
                                it.getOutputStream().flush()
                            }
                        }
                    }
                }
            }
        }
        try {
            FakeMac().use { mac ->
                loggedInTo(mac) {
                    val hostA = Host("Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true)
                    store.save(hostA)
                    val epoch = HostEpochs.current(ctx, hostA)!!
                    val connectCalls = AtomicInteger(0)
                    val firstDialing = CountDownLatch(1)
                    val releaseFirstDial = CountDownLatch(1)
                    val concPages = dev.agdroid.ssh.PanePages(
                        connect = {
                            if (connectCalls.incrementAndGet() == 1) {
                                firstDialing.countDown()
                                releaseFirstDial.await(10, TimeUnit.SECONDS)
                            }
                            HostEpochs.openConnection(ctx, hostA, epoch)
                        },
                        send = {},
                        admitted = { HostEpochs.isCurrent(ctx, hostA, epoch) },
                    )
                    try {
                        assertTrue(concPages.openLink("http://127.0.0.1:${concDev.localPort}/"))
                        val port = concPages.shown.value.single().forward!!.port
                        val bodies = CopyOnWriteArrayList<String>()
                        val done = CountDownLatch(2)
                        val t1 = kotlin.concurrent.thread(name = "conc-req-1", isDaemon = true) {
                            runCatching {
                                bodies += java.net.Socket("127.0.0.1", port).use { it.soTimeout = 5_000; it.getInputStream().readBytes().toString(Charsets.UTF_8) }
                            }
                            done.countDown()
                        }
                        assertTrue(firstDialing.await(5, TimeUnit.SECONDS))
                        val t2 = kotlin.concurrent.thread(name = "conc-req-2", isDaemon = true) {
                            runCatching {
                                bodies += java.net.Socket("127.0.0.1", port).use { it.soTimeout = 5_000; it.getInputStream().readBytes().toString(Charsets.UTF_8) }
                            }
                            done.countDown()
                        }
                        // Детерминированно ждём, пока второй запрос реально встанет в очередь на dialLock.
                        val waitContend = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                        while (concPages.dialWaiters.get() < 1 && System.nanoTime() < waitContend) {
                            Thread.sleep(5)
                        }
                        assertEquals("Second request did not contend on dialLock", 1, concPages.dialWaiters.get())
                        releaseFirstDial.countDown()
                        assertTrue("Concurrent forwarded requests did not complete", done.await(10, TimeUnit.SECONDS))
                        t1.join(2_000); t2.join(2_000)
                        assertEquals("Overlapping requests must share one serialized SSH connection", 1, connectCalls.get())
                        assertEquals(setOf("ok-0", "ok-1"), bodies.toSet())
                    } finally {
                        releaseFirstDial.countDown()
                        concPages.close()
                        store.remove(hostA)
                    }
                }
            }
        } finally {
            runCatching { concDev.close() }
            concThread.join(2_000)
        }
    }
}

/** Проверка настоящего MainActivity: переименование хоста не течёт ссылками в CatalogHub, а Forget + re-add даёт свежий поток. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class HostRenameCleanupTest {
    @get:Rule val rule = createEmptyComposeRule()
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val nm = ctx.getSystemService(NotificationManager::class.java)

    @Test fun renameInMainActivityFollowedByForgetAndReAddUsesFreshCatalogWithZeroOldAlerts() {
        val store = HostStore(ctx)
        WatchService.channels(ctx)
        val win = "7AD05211-9E89-434B-BA33-41F431BE096D"
        val blockedSnap = listOf(
            """{"frame":{"hello":{"epoch":"E-OLD","version":1},"kind":"hello"},"kind":"catalog.window","window":"$win"}""",
            """{"frame":{"epoch":"E-OLD","kind":"snapshot","rev":0,"snapshot":{"catalogID":"C1","epoch":"E-OLD","rev":0,"workspaces":[{"id":"WS-1","name":"Work","sessions":[{"id":"S-OLD","lifecycle":"live","name":"stale","primary":"P1","status":{"state":"blocked"},"panes":[{"identity":"P1","daemon":"agterm-1"}]}]}]}},"kind":"catalog.window","window":"$win"}""",
        )
        val idleSnap = listOf(
            """{"frame":{"hello":{"epoch":"E-NEW","version":1},"kind":"hello"},"kind":"catalog.window","window":"$win"}""",
            """{"frame":{"epoch":"E-NEW","kind":"snapshot","rev":0,"snapshot":{"catalogID":"C1","epoch":"E-NEW","rev":0,"workspaces":[{"id":"WS-1","name":"Work","sessions":[{"id":"S-CLEAN","lifecycle":"live","name":"clean","primary":"P1","panes":[{"identity":"P1","daemon":"agterm-1"}]}]}]}},"kind":"catalog.window","window":"$win"}""",
        )

        FakeMac().use { mac ->
            mac.windowReply = { blockedSnap }
            Welcome.done(ctx)
            loggedInTo(mac) {
                val hostA = Host("Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true)
                store.save(hostA)
                ActivityScenario.launch(MainActivity::class.java).use {
                    rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("session:S-OLD")).fetchSemanticsNodes().isNotEmpty() }
                    val subscribesBeforeRename = mac.subscribes.get()

                    // Переименование хоста в UI не открывает второй поток и не течёт счётчиком ссылок.
                    rule.onNodeWithContentDescription(ctx.getString(R.string.more)).performClick()
                    rule.onNodeWithTag("host-rename").performClick()
                    rule.onNodeWithTag("host-name-field").performTextReplacement("Studio Renamed")
                    rule.onNodeWithTag("host-name-save").performClick()
                    rule.waitUntil(10_000) { store.all().singleOrNull()?.name == "Studio Renamed" }
                    assertEquals(subscribesBeforeRename, mac.subscribes.get())

                    // Забываем переименованный хост, переводим мак на чистый каталог и снова добавляем хост.
                    mac.windowReply = { idleSnap }
                    rule.onNodeWithContentDescription(ctx.getString(R.string.more)).performClick()
                    rule.onNodeWithText(ctx.getString(R.string.forget)).performClick()
                    rule.onNodeWithText(ctx.getString(R.string.forget)).performClick()
                    rule.waitUntil(10_000) { store.all().isEmpty() }

                    store.save(hostA)
                    val controller = Robolectric.buildService(
                        WatchService::class.java,
                        Intent(ctx, WatchService::class.java).putExtra(WatchService.EXTRA_ASSUME_AWAY, true),
                    ).create().startCommand(0, 1)
                    try {
                        rule.waitUntil(10_000) { mac.subscribes.get() > subscribesBeforeRename }
                        val freshKey = CatalogHub.keyFor(hostA.streamKey, HostEpochs.current(ctx, hostA))
                        val freshStream = CatalogHub.shared.acquire(freshKey) { HostLogin.open(hostA) }
                        try {
                            rule.waitUntil(10_000) { freshStream.state.value.rows.any { it is SessionRow.Item && it.session.id == "S-CLEAN" } }
                            assertTrue(nm.activeNotifications.none { it.notification.channelId == WatchService.CH_WAITING })
                        } finally {
                            CatalogHub.shared.release(freshKey, freshStream)
                        }
                    } finally {
                        controller.destroy()
                    }
                }
            }
        }
    }

    // Реальный PendingIntent уведомления для SSH-пользователя с `@` открывает именно этот хост в MainActivity.
    @Test fun actualPendingIntentForSshUsernameWithAtOpensThatHostInMainActivity() {
        val store = HostStore(ctx)
        Welcome.done(ctx)
        WatchService.channels(ctx)
        val atHost = Host("Build Box", "studio.example.ts.net", 1, "build@example", "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIExampleAtMainA", "mac", presence = true)
        val otherHost = Host("Air Box", "air.example.ts.net", 1, "build@example", "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIExampleAtMainB", "mac", presence = true)
        store.save(atHost)
        store.save(otherHost)

        WatchService.postAlert(ctx, atHost, AlertRules.Alert("S-AT", "job", "WIN-1", null, null))
        val notif = nm.activeNotifications.single { WatchService.matchesHostTag(it.tag, atHost) }
        val tapIntent = shadowOf(notif.notification.contentIntent).savedIntent

        ActivityScenario.launch<MainActivity>(tapIntent).use {
            rule.waitUntil(10_000) { rule.onAllNodes(androidx.compose.ui.test.hasText("Build Box")).fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithText("Build Box").assertExists()
        }
    }

    // Устаревший экран HostDetail и его открытые диалоги (Переименование, Забыть, Закрытие/Вопрос)
    // после Forget, пересопряжения или идентичного повторного добавления не делают ни одного вызова
    // к старому хосту и не портят новую запись и её настройки.
    @Test fun staleHostDetailDialogsAcrossForgetRePairAndIdenticalReAddMakeZeroOldDialsAndPreserveReplacement() {
        val store = HostStore(ctx)
        Welcome.done(ctx)
        val win = "7AD05211-9E89-434B-BA33-41F431BE096D"
        val snapWithQuestion = listOf(
            """{"frame":{"hello":{"epoch":"E-STALE","version":1},"kind":"hello"},"kind":"catalog.window","window":"$win"}""",
            """{"frame":{"epoch":"E-STALE","kind":"snapshot","rev":0,"snapshot":{"catalogID":"C1","epoch":"E-STALE","rev":0,"workspaces":[{"id":"WS-1","name":"Work","sessions":[{"id":"S-1","lifecycle":"live","name":"worker","primary":"P1","question":{"pane":"P1","ask":{"id":"a1","title":"Ship?","buttons":[{"id":"y","label":"Ship it"}]}},"panes":[{"identity":"P1","daemon":"agterm-1","endpoint":{"executable":"/zmx","socketDirectory":"/tmp"}}]}]}]}},"kind":"catalog.window","window":"$win"}""",
        )

        // Случай 1: открыт диалог переименования -> хост забыт в фоне -> нажатие «Сохранить» НЕ восстанавливает забытый хост.
        FakeMac().use { mac ->
            mac.windowReply = { snapWithQuestion }
            loggedInTo(mac) {
                val hostA = Host("Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true)
                store.save(hostA)
                ActivityScenario.launch(MainActivity::class.java).use {
                    rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("session:S-1")).fetchSemanticsNodes().isNotEmpty() }
                    rule.onNodeWithContentDescription(ctx.getString(R.string.more)).performClick()
                    rule.onNodeWithTag("host-rename").performClick()
                    rule.onNodeWithTag("host-name-field").performTextReplacement("Ghost Name")

                    // Хост забыт, пока диалог переименования остаётся открыт:
                    // на замороженном Main (до реактивного закрытия диалога) старый Save отклоняется, а после перерисовки диалог исчезает.
                    rule.mainClock.autoAdvance = false
                    try {
                        store.remove(hostA)
                        assertTrue(store.all().isEmpty())
                        val authBefore = mac.authAttempts.get()

                        rule.onNodeWithTag("host-name-save").performSemanticsAction(SemanticsActions.OnClick)
                        assertTrue("Stale Rename resurrected a forgotten host", store.all().isEmpty())
                        assertEquals(authBefore, mac.authAttempts.get())
                    } finally {
                        rule.mainClock.autoAdvance = true
                    }
                    rule.waitForIdle()
                    assertTrue(store.all().isEmpty())
                }
            }
        }

        // Случай 2: открыт диалог «Забыть» -> хост забыт и заново добавлен с тем же значением Host ->
        // старое подтверждение «Забыть» (на замороженном Main) НЕ удаляет заново добавленный хост и НЕ звонит на мак.
        FakeMac().use { mac ->
            mac.windowReply = { snapWithQuestion }
            loggedInTo(mac) {
                val hostA = Host("Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true)
                store.save(hostA)
                ActivityScenario.launch(MainActivity::class.java).use {
                    rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("session:S-1")).fetchSemanticsNodes().isNotEmpty() }

                    // Открываем диалог подтверждения «Забыть».
                    rule.onNodeWithContentDescription(ctx.getString(R.string.more)).performClick()
                    rule.onNodeWithText(ctx.getString(R.string.forget)).performClick()

                    // В фоне хост забыт и добавлен заново с идентичным Host и новыми настройками.
                    rule.mainClock.autoAdvance = false
                    try {
                        store.remove(hostA)
                        store.save(hostA)
                        val newEpoch = HostEpochs.current(ctx, hostA)!!
                        Folds.set(ctx, hostA, setOf(workspaceFold(win, "WS-1")), newEpoch)
                        PanelPrefs.setTab(ctx, hostA, win, newEpoch)

                        // Нажимаем «Забыть» в старом открытом диалоге: заново добавленный хост и его настройки уцелеют.
                        rule.onNodeWithText(ctx.getString(R.string.forget)).performSemanticsAction(SemanticsActions.OnClick)
                        assertEquals(listOf(hostA), store.all())
                        assertEquals(newEpoch, HostEpochs.current(ctx, hostA))
                        assertEquals(setOf(workspaceFold(win, "WS-1")), Folds.get(ctx, hostA))
                        assertEquals(win, PanelPrefs.tab(ctx, hostA))
                        assertTrue(mac.sessionCommands.isEmpty())
                        assertTrue(mac.answers.isEmpty())
                    } finally {
                        rule.mainClock.autoAdvance = true
                    }
                    rule.waitForIdle()
                }
            }
        }

        // Случай 3: открыта карточка вопроса -> хост пересопряжён с другим ключом -> нажатие ответа (на замороженном Main)
        // отклоняется синхронно без запуска потока и звонка на старый мак, а после перерисовки карточка закрывается.
        store.all().forEach { store.remove(it) }
        FakeMac().use { mac ->
            mac.windowReply = { snapWithQuestion }
            loggedInTo(mac) {
                val hostA = Host("Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = false)
                store.save(hostA)
                val oldEpoch = HostEpochs.current(ctx, hostA)!!
                ActivityScenario.launch(MainActivity::class.java).use {
                    rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("session:S-1")).fetchSemanticsNodes().isNotEmpty() }
                    rule.onAllNodes(hasTestTag("session:S-1"))[0].performClick()
                    rule.waitUntil(10_000) { rule.onAllNodes(androidx.compose.ui.test.hasText("Ship it")).fetchSemanticsNodes().isNotEmpty() }

                    val replacement = hostA.copy(hostKey = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIExampleReplacement", presence = true)
                    val authBefore: Int
                    val answersBefore = mac.answers.size
                    rule.mainClock.autoAdvance = false
                    try {
                        store.save(replacement)
                        val replEpoch = HostEpochs.current(ctx, replacement)!!
                        Folds.set(ctx, replacement, setOf(workspaceFold(win, "WS-NEW")), replEpoch)
                        authBefore = mac.authAttempts.get()

                        rule.onNodeWithText("Ship it").performSemanticsAction(SemanticsActions.OnClick)
                    } finally {
                        rule.mainClock.autoAdvance = true
                    }
                    rule.waitForIdle()
                    assertTrue("Stale QuestionCard should dismiss on retirement",
                        rule.onAllNodes(androidx.compose.ui.test.hasText("Ship it")).fetchSemanticsNodes().isEmpty())
                    assertEquals("Stale QuestionCard dialed old host after re-pair", authBefore, mac.authAttempts.get())
                    assertEquals(answersBefore, mac.answers.size)
                    assertNull(store.rename(hostA, "Overwritten", oldEpoch))
                    assertEquals(listOf(replacement), store.all())
                    assertEquals(setOf(workspaceFold(win, "WS-NEW")), Folds.get(ctx, replacement))
                }
            }
        }
    }

    // 1) Отложенный переход из уведомления (focus) после Forget не открывает терминал устаревшего хоста;
    // 2) Внешняя перерисовка MainActivity после Forget + идентичного re-add не переносит старый HostDetail
    //    на новое поколение и не звонит на мак, пока пользователь сам не сделает новый переход.
    @Test fun queuedNotificationNavigationAndParentRecompositionAfterIdenticalReAddRefuseOldRouteUntilFreshNav() {
        val store = HostStore(ctx)
        Welcome.done(ctx)
        WatchService.channels(ctx)
        val win = "7AD05211-9E89-434B-BA33-41F431BE096D"
        val openableSnap = listOf(
            """{"frame":{"hello":{"epoch":"E-NAV","version":1},"kind":"hello"},"kind":"catalog.window","window":"$win"}""",
            """{"frame":{"epoch":"E-NAV","kind":"snapshot","rev":0,"snapshot":{"catalogID":"C1","epoch":"E-NAV","rev":0,"workspaces":[{"id":"WS-1","name":"Work","sessions":[{"id":"S-1","lifecycle":"live","name":"worker","primary":"P1","panes":[{"identity":"P1","daemon":"agterm-1","endpoint":{"executable":"/zmx","socketDirectory":"/tmp"}}]}]}]}},"kind":"catalog.window","window":"$win"}""",
        )

        // Случай 1: уведомление открывает HostDetail с focus="S-1", но до прихода снимка хост забыт и заново добавлен ->
        // отложенный focus-эффект не открывает терминал (0 attach и 0 presence).
        FakeMac().use { mac ->
            val snapGate = CountDownLatch(1)
            val windowAsked = CountDownLatch(1)
            mac.windowReply = {
                windowAsked.countDown()
                snapGate.await(10, TimeUnit.SECONDS)
                openableSnap
            }
            loggedInTo(mac) {
                val hostA = Host("Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true)
                store.save(hostA)
                WatchService.postAlert(ctx, hostA, AlertRules.Alert("S-1", "worker", win, null, null))
                val tapIntent = shadowOf(nm.activeNotifications.single { WatchService.matchesHostTag(it.tag, hostA) }.notification.contentIntent).savedIntent
                ActivityScenario.launch<MainActivity>(tapIntent).use {
                    try {
                        assertTrue("Catalog did not ask for window", windowAsked.await(10, TimeUnit.SECONDS))
                        // Хост забыт и идентично добавлен заново, пока focus="S-1" ещё ждёт каталог.
                        store.remove(hostA)
                        store.save(hostA)
                        snapGate.countDown()
                        rule.waitForIdle()
                        assertTrue("Retired focus effect opened Terminal attach", mac.attaches.isEmpty())
                        assertTrue("Retired focus effect dialed question presence", mac.presences.isEmpty())
                    } finally {
                        snapGate.countDown()
                    }
                }
            }
        }

        // Случай 2: HostDetail открыт в поколении 1 -> хост забыт и идентично добавлен заново (поколение 2) ->
        // принудительная внешняя перерисовка MainActivity НЕ пересоздаёт HostDetail под поколением 2 и НЕ звонит на мак,
        // пока пользователь не вернётся в список и не откроет хост заново.
        store.all().forEach { store.remove(it) }
        FakeMac().use { mac ->
            mac.windowReply = { openableSnap }
            loggedInTo(mac) {
                val hostA = Host("Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true)
                store.save(hostA)
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("session:S-1")).fetchSemanticsNodes().isNotEmpty() }

                    // Forget + идентичное повторное добавление в фоне.
                    store.remove(hostA)
                    store.save(hostA)
                    val authAfterReAdd = mac.authAttempts.get()
                    val subscribesAfterReAdd = mac.subscribes.get()

                    // Принудительно перерисовываем корневую композицию MainActivity (переключая состояние Appearance.keepAwake).
                    scenario.onActivity {
                        Appearance.keepAwake.value = !Appearance.keepAwake.value
                    }
                    rule.waitForIdle()
                    scenario.onActivity {
                        Appearance.keepAwake.value = !Appearance.keepAwake.value
                    }
                    rule.waitForIdle()

                    // Ни одного звонка на мак по старому маршруту после перерисовки родителя!
                    assertEquals("Parent recomposition adopted replacement epoch without fresh navigation", authAfterReAdd, mac.authAttempts.get())
                    assertEquals("Parent recomposition opened new catalog subscribe without fresh navigation", subscribesAfterReAdd, mac.subscribes.get())

                    // Свежий переход: «Назад» к списку хостов -> нажимаем строку хоста -> теперь открывается новое поколение!
                    rule.onNodeWithContentDescription(ctx.getString(R.string.back)).performClick()
                    rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("host:Studio")).fetchSemanticsNodes().isNotEmpty() }
                    rule.onNodeWithTag("host:Studio").performClick()
                    rule.waitUntil(10_000) { mac.subscribes.get() > subscribesAfterReAdd }
                    rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("session:S-1")).fetchSemanticsNodes().isNotEmpty() }
                    assertTrue(mac.authAttempts.get() > authAfterReAdd)
                }
            }
        }
    }

    // В настоящем MainActivity с развёрнутым PanelDock нажатие «Забыть», пока вход дока удерживается в USERAUTH,
    // возвращается на Main немедленно, рвёт конкретную серверную сессию дока до снятия задвижки и не шлёт pageClaim.
    @Test fun expandedPanelDockForgetInMainActivityReturnsImmediatelyWhileLoginIsHeld() {
        val store = HostStore(ctx)
        Welcome.done(ctx)
        SessionsShown.setSidebarPanels(ctx, true)
        val win = "7AD05211-9E89-434B-BA33-41F431BE096D"
        val panelSnap = listOf(
            """{"frame":{"hello":{"epoch":"E-DOCK","version":1},"kind":"hello"},"kind":"catalog.window","window":"$win"}""",
            """{"frame":{"epoch":"E-DOCK","kind":"snapshot","rev":0,"snapshot":{"catalogID":"C1","epoch":"E-DOCK","rev":0,"panel":{"page":"PANEL-1","title":"Preview","height":180,"reload":1},"workspaces":[{"id":"WS-1","name":"Work","sessions":[{"id":"S-1","lifecycle":"live","name":"worker","primary":"P1","panes":[{"identity":"P1","daemon":"agterm-1"}]}]}]}},"kind":"catalog.window","window":"$win"}""",
        )

        FakeMac().use { mac ->
            mac.windowReply = { panelSnap }
            mac.pageAttachReply = """{"ok":true,"result":{"companionPage":{"browse":false,"identity":"x","javascript":true,"navigation":true,"page":"PANEL-1","persistent":false,"source":{"file":{"path":"/tmp/p.html"}},"token":"TOK-DOCK"}}}"""
            val dockAuthEntered = CountDownLatch(1)
            val releaseDockAuth = CountDownLatch(1)
            val heldDockClosed = CountDownLatch(1)
            mac.userAuthEntered = dockAuthEntered
            mac.releaseUserAuth = releaseDockAuth
            mac.heldSessionClosed = heldDockClosed
            // Auth #1 — CatalogStream, Auth #2 — PageLink развёрнутого PanelDock.
            mac.holdUserAuthWhen = { it == 2 }
            loggedInTo(mac) {
                val hostA = Host("Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true)
                store.save(hostA)
                val epoch = HostEpochs.current(ctx, hostA)!!
                PanelPrefs.setFolded(ctx, hostA, false, epoch)
                ActivityScenario.launch(MainActivity::class.java).use {
                    try {
                        rule.waitUntil(10_000) { dockAuthEntered.count == 0L }
                        rule.onNodeWithContentDescription(ctx.getString(R.string.more)).performClick()
                        rule.onNodeWithText(ctx.getString(R.string.forget)).performClick()
                        val t0 = System.nanoTime()
                        rule.onNodeWithText(ctx.getString(R.string.forget)).performClick()
                        rule.waitUntil(5_000) { store.all().isEmpty() }
                        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
                        assertTrue("Forget on Main blocked while PanelDock login was held (${elapsedMs}ms)", elapsedMs < 2_000)
                        assertTrue("Held PanelDock server session did not close before gate release", heldDockClosed.await(5, TimeUnit.SECONDS))
                        releaseDockAuth.countDown()
                        assertTrue("Late sidebar panel attach escaped to Mac after Forget", mac.pageAttaches.isEmpty())
                    } finally {
                        releaseDockAuth.countDown()
                        SessionsShown.setSidebarPanels(ctx, false)
                    }
                }
            }
        }
    }

    // Отложенный клик по уведомлению привязан к токену сопряжения:
    // 1) после Forget + идентичного re-add ранее захваченный Intent не открывает сессию на новом хосте;
    // 2) после обычного перезапуска процесса (сброса кэша HostEpochs) тот же Intent по-прежнему работает;
    // 3) старое уведомление без EXTRA_PAIRING принимается для хоста, сопряжённого до обновления, и отклоняется после Forget + re-add.
    @Test fun queuedNotificationTapBoundToPairingLifetimeAcrossForgetReAddRestartAndLegacyUpgrade() {
        val store = HostStore(ctx)
        Welcome.done(ctx)
        WatchService.channels(ctx)
        val win = "7AD05211-9E89-434B-BA33-41F431BE096D"
        val questionSnap = listOf(
            """{"frame":{"hello":{"epoch":"E-TAP","version":1},"kind":"hello"},"kind":"catalog.window","window":"$win"}""",
            """{"frame":{"epoch":"E-TAP","kind":"snapshot","rev":0,"snapshot":{"catalogID":"C1","epoch":"E-TAP","rev":0,"workspaces":[{"id":"WS-1","name":"Work","sessions":[{"id":"S-1","lifecycle":"live","name":"worker","primary":"P1","question":{"pane":"P1","ask":{"id":"a1","title":"Ship?","buttons":[{"id":"y","label":"Approve"}]}},"panes":[{"identity":"P1","daemon":"agterm-1","endpoint":{"executable":"/zmx","socketDirectory":"/tmp"}}]}]}]}},"kind":"catalog.window","window":"$win"}""",
        )

        // Случай 1: клик захвачен до Forget -> Forget + идентичный re-add -> доставка Intent не открывает S-1.
        FakeMac().use { mac ->
            mac.windowReply = { questionSnap }
            loggedInTo(mac) {
                val hostA = Host("Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true)
                val hostB = Host("Air", "air.example.ts.net", 1, "me", "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIExampleTapB", "mac", presence = true)
                store.save(hostA)
                store.save(hostB)

                WatchService.postAlert(ctx, hostA, AlertRules.Alert("S-1", "worker", win, "Q-1", "Ship?"))
                val oldPi = nm.activeNotifications.single { WatchService.matchesHostTag(it.tag, hostA) }.notification.contentIntent
                val oldToken = shadowOf(oldPi).savedIntent.getStringExtra(WatchService.EXTRA_PAIRING)
                assertNotNull(oldToken)

                // Забываем hostA, добавляем его заново И публикуем НОВЫЙ алерт для той же сессии S-1:
                // старый PendingIntent не должен унаследовать новый токен через FLAG_UPDATE_CURRENT!
                store.remove(hostA)
                store.save(hostA)
                WatchService.postAlert(ctx, hostA, AlertRules.Alert("S-1", "worker", win, "Q-1", "Ship?"))
                val newPi = nm.activeNotifications.single { WatchService.matchesHostTag(it.tag, hostA) }.notification.contentIntent
                val staleTap = shadowOf(oldPi).savedIntent
                val freshTap = shadowOf(newPi).savedIntent
                assertNotEquals("New pairing alert must not reuse old PendingIntent handle", oldPi, newPi)
                assertEquals("Old PendingIntent handle must keep old pairing token", oldToken, staleTap.getStringExtra(WatchService.EXTRA_PAIRING))
                assertNotEquals(oldToken, freshTap.getStringExtra(WatchService.EXTRA_PAIRING))
                assertFalse("Stale tap token must not match re-added host",
                    HostEpochs.acceptsNotificationTap(ctx, hostA, staleTap.getStringExtra(WatchService.EXTRA_PAIRING)))

                ActivityScenario.launch<MainActivity>(staleTap).use {
                    rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("host:Studio")).fetchSemanticsNodes().isNotEmpty() }
                    assertTrue("Stale queued notification tap opened question on re-added host",
                        rule.onAllNodes(androidx.compose.ui.test.hasText("Approve")).fetchSemanticsNodes().isEmpty())
                }

                // Случай 2: свежее уведомление после перезапуска процесса (сброс памяти HostEpochs) по-прежнему открывает hostA и его вопрос!
                HostEpochs.resetMemory(ctx)
                assertTrue("Notification tap must survive process restart for the same pairing",
                    HostEpochs.acceptsNotificationTap(ctx, hostA, freshTap.getStringExtra(WatchService.EXTRA_PAIRING)))
                ActivityScenario.launch<MainActivity>(freshTap).use {
                    rule.waitUntil(10_000) { rule.onAllNodes(androidx.compose.ui.test.hasText("Approve")).fetchSemanticsNodes().isNotEmpty() }
                }
            }
        }

        // Случай 3: pre-upgrade уведомление без EXTRA_PAIRING допускается для уже сопряжённого хоста,
        // но отклоняется после Forget + re-add.
        store.all().forEach { store.remove(it) }
        val legacyHost = Host("LegacyBox", "legacy.example.ts.net", 22, "me", "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIExampleLegacyTap", "mac", presence = true)
        ctx.getSharedPreferences("hosts", Context.MODE_PRIVATE).edit()
            .putString("hosts", kotlinx.serialization.json.Json.encodeToString(kotlinx.serialization.builtins.ListSerializer(Host.serializer()), listOf(legacyHost)))
            .commit()
        ctx.getSharedPreferences("host_pairings", Context.MODE_PRIVATE).edit().clear().commit()
        HostEpochs.resetMemory(ctx)

        assertTrue("Pre-upgrade notification without EXTRA_PAIRING should work for pre-existing host",
            HostEpochs.acceptsNotificationTap(ctx, legacyHost, null))
        store.remove(legacyHost)
        store.save(legacyHost)
        assertFalse("Legacy null-token tap must not bind after Forget + re-add",
            HostEpochs.acceptsNotificationTap(ctx, legacyHost, null))
    }

    // Внешний Forget во время удержанного действия (WorkingDialog на экране) немедленно убирает модальное окно
    // ещё до возврата фонового потока действия и оставляет кнопку «Назад» рабочей.
    @Test fun externalForgetWhileActionIsHeldDismissesWorkingDialogAndLeavesBackUsable() {
        val store = HostStore(ctx)
        Welcome.done(ctx)
        val win = "7AD05211-9E89-434B-BA33-41F431BE096D"
        val snap = listOf(
            """{"frame":{"hello":{"epoch":"E-WORK","version":1},"kind":"hello"},"kind":"catalog.window","window":"$win"}""",
            """{"frame":{"epoch":"E-WORK","kind":"snapshot","rev":0,"snapshot":{"catalogID":"C1","epoch":"E-WORK","rev":0,"workspaces":[{"id":"WS-1","name":"Work","sessions":[{"id":"S-1","lifecycle":"live","name":"worker","primary":"P1","panes":[{"identity":"P1","daemon":"agterm-1"}]}]}]}},"kind":"catalog.window","window":"$win"}""",
        )

        FakeMac().use { mac ->
            mac.windowReply = { snap }
            val actionOpenEntered = CountDownLatch(1)
            val releaseActionOpen = CountDownLatch(1)
            mac.channelOpenEntered = actionOpenEntered
            mac.releaseChannelOpen = releaseActionOpen
            // Канал 1: version, канал 2: catalog subscribe, канал 3: действие создания сессии.
            mac.holdChannelOpenWhen = { it == 3 }
            loggedInTo(mac) {
                val hostA = Host("Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true)
                store.save(hostA)
                ActivityScenario.launch(MainActivity::class.java).use {
                    try {
                        rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("sessions-new")).fetchSemanticsNodes().isNotEmpty() }
                        // Открываем лист «Новая сессия» и запускаем создание -> на экране появляется блокирующий WorkingDialog.
                        rule.onNodeWithTag("sessions-new").performClick()
                        rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("new-session-workspace:Work")).fetchSemanticsNodes().isNotEmpty() }
                        rule.onNodeWithTag("new-session-workspace:Work").performClick()
                        rule.waitUntil(10_000) {
                            rule.onAllNodes(androidx.compose.ui.test.hasText(ctx.getString(R.string.working_creating))).fetchSemanticsNodes().isNotEmpty()
                        }
                        assertTrue("Action CHANNEL_OPEN did not start", actionOpenEntered.await(10, TimeUnit.SECONDS))

                        // Внешний Forget, пока серверная задвижка всё ещё держит OPEN:
                        // WorkingDialog исчезает немедленно, кнопка «Назад» переводит на Screen.Hosts, и на мак ничего не уходит.
                        store.remove(hostA)
                        rule.waitUntil(5_000) {
                            rule.onAllNodes(androidx.compose.ui.test.hasText(ctx.getString(R.string.working_creating))).fetchSemanticsNodes().isEmpty()
                        }
                        rule.onNodeWithContentDescription(ctx.getString(R.string.back)).performClick()
                        rule.waitUntil(5_000) {
                            rule.onAllNodes(androidx.compose.ui.test.hasText(ctx.getString(R.string.hosts_empty))).fetchSemanticsNodes().isNotEmpty()
                        }
                        assertTrue("Retired create action reached Mac: ${mac.sessionCommands}", mac.sessionCommands.isEmpty())
                    } finally {
                        releaseActionOpen.countDown()
                    }
                }
            }
        }

        // Часть 2: create-wait диалог (`created != null`, когда мак уже вернул id новой сессии, а каталог ещё не прислал её)
        // тоже исчезает мгновенно при внешнем Forget, оставляя кнопку «Назад» рабочей.
        store.all().forEach { store.remove(it) }
        FakeMac().use { mac ->
            mac.windowReply = { snap }
            mac.sessionReply = { """{"ok":true,"result":{"id":"S-NEW-WAIT"}}""" }
            loggedInTo(mac) {
                val hostA = Host("Studio", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = true)
                store.save(hostA)
                ActivityScenario.launch(MainActivity::class.java).use {
                    rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("sessions-new")).fetchSemanticsNodes().isNotEmpty() }
                    rule.onNodeWithTag("sessions-new").performClick()
                    rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("new-session-workspace:Work")).fetchSemanticsNodes().isNotEmpty() }
                    // Ждём именно тег `working-create-wait` (появляется ТОЛЬКО после завершения perform, когда working == null && created != null).
                    rule.onNodeWithTag("new-session-workspace:Work").performClick()
                    rule.waitUntil(10_000) {
                        rule.onAllNodes(hasTestTag("working-create-wait")).fetchSemanticsNodes().isNotEmpty()
                    }
                    assertTrue(mac.sessionCommands.isNotEmpty())

                    store.remove(hostA)
                    rule.waitUntil(5_000) {
                        rule.onAllNodes(hasTestTag("working-create-wait")).fetchSemanticsNodes().isEmpty()
                    }
                    rule.onNodeWithContentDescription(ctx.getString(R.string.back)).performClick()
                    rule.waitUntil(5_000) {
                        rule.onAllNodes(androidx.compose.ui.test.hasText(ctx.getString(R.string.hosts_empty))).fetchSemanticsNodes().isNotEmpty()
                    }
                }
            }
        }
    }
}
