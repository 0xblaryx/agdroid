package dev.agdroid.device

import android.content.Context
import android.graphics.Color as AndroidColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.agdroid.R
import dev.agdroid.core.CatalogPane
import dev.agdroid.core.CatalogSession
import dev.agdroid.core.CatalogSnapshot
import dev.agdroid.core.CatalogSnooze
import dev.agdroid.core.CatalogStatus
import dev.agdroid.core.CatalogVersions
import dev.agdroid.core.CatalogWorkspace
import dev.agdroid.core.MacFeed
import dev.agdroid.core.SessionList
import dev.agdroid.ssh.CatalogStream
import dev.agdroid.ui.Palettes
import dev.agdroid.ui.RowAction
import dev.agdroid.ui.SessionsScreen
import dev.agdroid.ui.SessionsShown
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

/**
 * Проверка дерева сессий, фильтров, оттенков (`tintOn`, тёмно-розовый `#ff7ac6`) и тикера snooze на реальном
 * Compose-рендере `SessionsScreen` на устройстве (без фиксированных пауз и без мака).
 */
@RunWith(AndroidJUnit4::class)
class SessionsTreeFiltersTintDeviceTest {
    @get:Rule val rule = createComposeRule()

    private val ctx get() = ApplicationProvider.getApplicationContext<Context>()
    private val pane = listOf(CatalogPane("P1", "agterm-1"))

    @Before fun resetPrefs() {
        SessionsShown.write(ctx, SessionsShown.ALL)
        SessionsShown.setFlaggedNeedsYou(ctx, false)
        SessionsShown.setSidebarPanels(ctx, false)
    }

    @Test fun singleWaitingRootRenderedTwiceInDistinctSectionsWithoutCrash() {
        val waiting = CatalogSession("ROOT-WAIT", "release-gate", status = CatalogStatus("blocked"), panes = pane)
        val snap = CatalogSnapshot("e", 1, workspaces = listOf(
            CatalogWorkspace("W-ROOT", "", root = true, sessions = listOf(waiting)),
        ), versions = CatalogVersions(statusSince = true))
        val windows = listOf(MacFeed.Window("WIN-1", "Main") to snap)
        val rows = SessionList.build(windows, now = 1_000_000.0)
        val keys = rows.mapIndexed { i, r -> SessionList.rowKey(rows, i, r) }
        assertEquals(3, keys.size)
        assertEquals(3, keys.toSet().size)

        rule.setContent {
            MaterialTheme(colorScheme = Palettes.dark) {
                SessionsScreen("mac", CatalogStream.State(CatalogStream.Status.Live, rows, fresh = true, windows = windows),
                    onOpen = {}, onRetry = {}, onForget = {})
            }
        }
        rule.onNodeWithText(ctx.getString(R.string.needs_you).uppercase()).assertIsDisplayed()
        assertEquals(2, rule.onAllNodesWithTag("session:ROOT-WAIT").fetchSemanticsNodes().size)
    }

    @Test fun searchLeavesAttentionVisibleAndResetRestoresFolds() {
        val waiting = CatalogSession("WAIT-1", "deploy-check", status = CatalogStatus("blocked"), panes = pane)
        val other = CatalogSession("REL-1", "notes", status = CatalogStatus("completed"), panes = pane)
        val snap = CatalogSnapshot("e", 1, workspaces = listOf(
            CatalogWorkspace("W-ROOT", "", root = true, sessions = listOf(waiting)),
            CatalogWorkspace("W-REL", "Releases", sessions = listOf(other)),
        ), versions = CatalogVersions(statusSince = true))
        val windows = listOf(MacFeed.Window("WIN-1", "Main") to snap)

        rule.setContent {
            MaterialTheme(colorScheme = Palettes.dark) {
                SessionsScreen("mac", CatalogStream.State(CatalogStream.Status.Live, SessionList.build(windows), fresh = true, windows = windows),
                    onOpen = {}, onRetry = {}, onForget = {})
            }
        }
        rule.onNodeWithTag("workspace:Releases").performClick()
        rule.onNodeWithTag("session:REL-1").assertDoesNotExist()

        rule.onNodeWithTag("search-toggle").performClick()
        rule.onNodeWithTag("search").performTextInput("notes")
        rule.onNodeWithText(ctx.getString(R.string.needs_you).uppercase()).assertIsDisplayed()
        rule.onNodeWithTag("session:WAIT-1").assertIsDisplayed()
        rule.onNodeWithTag("session:REL-1").assertIsDisplayed()
        rule.onNodeWithTag("workspace:Releases").assertIsNotEnabled()

        rule.onNodeWithTag("search-toggle").performClick()
        rule.onNodeWithTag("session:REL-1").assertDoesNotExist()
        rule.onNodeWithTag("workspace:Releases").performClick()
        rule.onNodeWithTag("session:REL-1").assertIsDisplayed()
    }

    @Test fun filteredGrandchildEmptyWorkspaceAndCycle() {
        val root = CatalogSession("R", "root-app", panes = pane)
        val sibling = CatalogSession("SIB", "noise", parent = "R", panes = pane)
        val child = CatalogSession("C", "worker", parent = "R", panes = pane)
        val grand = CatalogSession("G", "needle-leaf", parent = "C", panes = pane)
        val cycA = CatalogSession("CA", "loop-a", parent = "CB", panes = pane)
        val cycB = CatalogSession("CB", "loop-b", parent = "CA", panes = pane)
        val snap = CatalogSnapshot("e", 1, workspaces = listOf(
            CatalogWorkspace("W-EMPTY", "EmptySpace", sessions = emptyList()),
            CatalogWorkspace("W-TREE", "Backend", sessions = listOf(root, sibling, child, grand, cycA, cycB)),
        ), versions = CatalogVersions(statusSince = true))
        val windows = listOf(MacFeed.Window("WIN-1", "Main") to snap)

        rule.setContent {
            MaterialTheme(colorScheme = Palettes.dark) {
                SessionsScreen("mac", CatalogStream.State(CatalogStream.Status.Live, SessionList.build(windows), fresh = true, windows = windows),
                    onOpen = {}, onRetry = {}, onForget = {})
            }
        }
        rule.onNodeWithTag("workspace:EmptySpace").assertDoesNotExist()
        rule.onNodeWithTag("session:G").assertExists()
        rule.onNodeWithTag("session:CA").assertExists()
        rule.onNodeWithTag("session:CB").assertExists()

        rule.onNodeWithTag("search-toggle").performClick()
        rule.onNodeWithTag("search").performTextInput("needle-leaf")
        rule.onNodeWithTag("session:R").assertIsDisplayed()
        rule.onNodeWithTag("session:C").assertIsDisplayed()
        rule.onNodeWithTag("session:G").assertIsDisplayed()
        rule.onNodeWithTag("session:SIB").assertDoesNotExist()
        rule.onNodeWithTag("session:CA").assertDoesNotExist()
        rule.onNodeWithTag("workspace:EmptySpace").assertDoesNotExist()
    }

    @Test fun staleToFreshWorkspaceTintDarkPinkAndStatusAccessibility() {
        val waiting = CatalogSession("A", "api", status = CatalogStatus("blocked"), panes = pane)
        val done = CatalogSession("B", "web", status = CatalogStatus("completed"), panes = pane)
        val staleSnap1 = CatalogSnapshot("e", 1, workspaces = listOf(
            CatalogWorkspace("W1", "Design", tint = "blue", tintOn = listOf("icon"), sessions = listOf(waiting)),
            CatalogWorkspace("W2", "IconOnly", tint = "pink", tintOn = null, sessions = listOf(done)),
        ), versions = CatalogVersions(statusSince = true))
        val snap2 = CatalogSnapshot("e", 1, workspaces = listOf(
            CatalogWorkspace("W3", "Aux", sessions = listOf(CatalogSession("C", "aux", panes = pane))),
        ), versions = CatalogVersions(statusSince = true))
        val freshSnap1 = staleSnap1.copy(rev = 2, workspaces = listOf(
            CatalogWorkspace("W1", "Design", tint = "pink", tintOn = listOf("both"), sessions = listOf(waiting)),
            CatalogWorkspace("W2", "IconOnly", tint = "pink", tintOn = null, sessions = listOf(done)),
        ))

        var state by mutableStateOf(CatalogStream.State(
            CatalogStream.Status.Live,
            SessionList.build(listOf(MacFeed.Window("WIN-1", "Main") to staleSnap1, MacFeed.Window("WIN-2", "Side") to snap2)),
            fresh = false,
            windows = listOf(MacFeed.Window("WIN-1", "Main") to staleSnap1, MacFeed.Window("WIN-2", "Side") to snap2),
        ))

        rule.setContent {
            MaterialTheme(colorScheme = Palettes.dark) {
                SessionsScreen("mac", state, onOpen = {}, onRetry = {}, onForget = {})
            }
        }
        // пока каталог устарел, худший статус в заголовке окна не показывается, и розовый ещё не применён
        assertFalse(hasClosePixel(rule.onNodeWithTag("workspace-title:Design", useUnmergedTree = true).captureToImage().asAndroidBitmap(), 0xFF, 0x7A, 0xC6))

        state = state.copy(
            fresh = true,
            windows = listOf(MacFeed.Window("WIN-1", "Main") to freshSnap1, MacFeed.Window("WIN-2", "Side") to snap2),
            rows = SessionList.build(listOf(MacFeed.Window("WIN-1", "Main") to freshSnap1, MacFeed.Window("WIN-2", "Side") to snap2)),
        )
        rule.waitForIdle()

        // свежая папка с tint="pink" и tintOn=["both"] рисует тёмно-розовый #ff7ac6 на значке и имени
        rule.onNodeWithTag("sessions").performScrollToNode(hasTestTag("workspace:Design"))
        assertTrue(hasClosePixel(rule.onNodeWithTag("workspace-icon:Design", useUnmergedTree = true).captureToImage().asAndroidBitmap(), 0xFF, 0x7A, 0xC6))
        assertTrue(hasClosePixel(rule.onNodeWithTag("workspace-title:Design", useUnmergedTree = true).captureToImage().asAndroidBitmap(), 0xFF, 0x7A, 0xC6))
        // папка без tintOn (null) красит только значок, а имя остаётся нейтральным
        rule.onNodeWithTag("sessions").performScrollToNode(hasTestTag("workspace:IconOnly"))
        assertTrue(hasClosePixel(rule.onNodeWithTag("workspace-icon:IconOnly", useUnmergedTree = true).captureToImage().asAndroidBitmap(), 0xFF, 0x7A, 0xC6))
        assertFalse(hasClosePixel(rule.onNodeWithTag("workspace-title:IconOnly", useUnmergedTree = true).captureToImage().asAndroidBitmap(), 0xFF, 0x7A, 0xC6))

        // семантика статуса для спецвозможностей на строках и на метке заголовка окна
        val blockedLabel = ctx.getString(R.string.status_blocked)
        val doneLabel = ctx.getString(R.string.status_completed)
        rule.onNodeWithTag("sessions").performScrollToNode(hasTestTag("session:B"))
        rule.onNodeWithTag("session:B").assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, doneLabel))
        rule.onNodeWithTag("sessions").performScrollToNode(hasTestTag("window:WIN-1"))
        rule.onNode(hasTestTag("status-mark:circle") and hasAnyAncestor(hasTestTag("window:WIN-1")), useUnmergedTree = true)
            .assertContentDescriptionEquals(blockedLabel)
        rule.onAllNodesWithTag("session:A")[0].assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, blockedLabel))
    }

    @Test fun snoozeExpiryCrossingWithoutTrafficUpdatesPlaceOrderAndActions() {
        var nowMs = 1_000_000_000L
        val ticks = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val soon = CatalogSession("S-SOON", "urgent-task", status = CatalogStatus("blocked"), panes = pane,
            snooze = CatalogSnooze(until = 1_000_020.0, mode = "never", showing = false))
        val later = CatalogSession("S-LATER", "later-task", status = CatalogStatus("active"), panes = pane,
            snooze = CatalogSnooze(until = 1_003_600.0, mode = "never", showing = false))
        val snap = CatalogSnapshot("e", 1, workspaces = listOf(CatalogWorkspace("W1", "Backend", sessions = listOf(later, soon))),
            versions = CatalogVersions(statusSince = true))
        val windows = listOf(MacFeed.Window("WIN-1", "Main") to snap)
        val state = CatalogStream.State(CatalogStream.Status.Live, SessionList.build(windows, now = nowMs / 1000.0), fresh = true, windows = windows)

        rule.setContent {
            MaterialTheme(colorScheme = Palettes.dark) {
                SessionsScreen("mac", state, onOpen = {}, onRetry = {}, onForget = {},
                    rowActions = { row ->
                        if (row.snooze != null) listOf(RowAction.UNSNOOZE, RowAction.SNOOZE, RowAction.WAKE_MODE, RowAction.RENAME)
                        else listOf(RowAction.RENAME, RowAction.SNOOZE)
                    },
                    clock = { nowMs }, ticks = ticks)
            }
        }
        rule.onNodeWithText(ctx.getString(R.string.needs_you).uppercase()).assertDoesNotExist()
        rule.onNodeWithTag("sessions-snoozed").performClick()
        // в «Усыплённых» ближайшая к возврату стоит выше более поздней
        val soonTop = rule.onNodeWithTag("session:S-SOON").fetchSemanticsNode().boundsInRoot.top
        val laterTop = rule.onNodeWithTag("session:S-LATER").fetchSemanticsNode().boundsInRoot.top
        assertTrue("Expected S-SOON ($soonTop) above S-LATER ($laterTop)", soonTop < laterTop)

        rule.onNodeWithTag("session:S-SOON").performTouchInput { longClick() }
        rule.onNodeWithTag("row-action:UNSNOOZE").assertExists()
        rule.onNodeWithTag("row-action:WAKE_MODE").assertExists()
        // закрываем меню и переходим за срок snooze одним тиком без сетевого трафика
        rule.onNodeWithTag("row-action:RENAME").performClick()
        nowMs += 30_000L
        ticks.tryEmit(Unit)
        rule.waitForIdle()

        rule.onNodeWithText(ctx.getString(R.string.needs_you).uppercase()).assertIsDisplayed()
        assertEquals(2, rule.onAllNodesWithTag("session:S-SOON").fetchSemanticsNodes().size)
        rule.onNodeWithText(ctx.getString(R.string.snoozed_title, 1)).assertExists()
        rule.onAllNodesWithTag("session:S-SOON")[0].performTouchInput { longClick() }
        rule.onNodeWithTag("row-action:UNSNOOZE").assertDoesNotExist()
        rule.onNodeWithTag("row-action:WAKE_MODE").assertDoesNotExist()
        rule.onNodeWithTag("row-action:SNOOZE").assertExists()
    }

    private fun hasClosePixel(bitmap: android.graphics.Bitmap, r: Int, g: Int, b: Int, tolerance: Int = 24): Boolean {
        for (y in 0 until bitmap.height) for (x in 0 until bitmap.width) {
            val px = bitmap.getPixel(x, y)
            if (AndroidColor.alpha(px) > 128 &&
                abs(AndroidColor.red(px) - r) <= tolerance &&
                abs(AndroidColor.green(px) - g) <= tolerance &&
                abs(AndroidColor.blue(px) - b) <= tolerance) return true
        }
        return false
    }
}
