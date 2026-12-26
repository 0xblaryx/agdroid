package dev.agdroid.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.Density
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.agdroid.core.CatalogSnapshot
import dev.agdroid.core.CatalogWorkspace
import dev.agdroid.core.MacFeed
import dev.agdroid.core.SessionAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** С несколькими окнами мака новая сессия и новая папка появляются в том окне, которое выбрал пользователь. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "ru")
class NewSessionSheetTest {
    @get:Rule val rule = createComposeRule()

    @Test fun aNewSessionAndANewFolderLandInTheChosenWindow() {
        val windows = listOf(
            MacFeed.Window("WIN-1", "Работа") to CatalogSnapshot("e", 1, "C1", listOf(CatalogWorkspace("WS-1", "api"))),
            MacFeed.Window("WIN-2", "Дом") to CatalogSnapshot("e", 1, "C2", listOf(CatalogWorkspace("WS-2", "notes"))),
        )
        val picked = mutableListOf<Pair<SessionAction, String>>()
        rule.setContent { MaterialTheme { NewSessionSheet(windows, emptyList(), loading = false, onPick = { a, w -> picked += a to w }, onDismiss = {}) } }

        rule.onNodeWithTag("new-session-workspace:notes").performClick()
        assertEquals(SessionAction.New("WS-2") to "WIN-2", picked.single())

        rule.onNode(hasText("Дом") and hasClickAction()).performScrollTo().performClick()
        rule.onNodeWithTag("new-session-workspace-name").performScrollTo().performTextInput("  docs  ")
        rule.onNodeWithTag("new-session").performScrollToNode(hasTestTag("new-session-create"))
        rule.onNodeWithTag("new-session-create").performClick()
        assertEquals(SessionAction.NewWorkspace("docs") to "WIN-2", picked.last())
    }

    // если выбранное окно B закрылось, пока A осталось: не перенаправляем в A молча ни кнопкой, ни клавишей Done
    @Test fun closingChosenWindowBlocksCreateAndImeDoneUntilAnotherWindowIsPicked() {
        val winA = MacFeed.Window("WIN-A", "Окно А") to CatalogSnapshot("e", 1, "CA", listOf(CatalogWorkspace("WS-A", "api")))
        val winB = MacFeed.Window("WIN-B", "Окно Б") to CatalogSnapshot("e", 1, "CB", listOf(CatalogWorkspace("WS-B", "notes")))
        var windows by mutableStateOf(listOf(winA, winB))
        val picked = mutableListOf<Pair<SessionAction, String>>()
        rule.setContent {
            MaterialTheme { NewSessionSheet(windows, emptyList(), loading = false, onPick = { a, w -> picked += a to w }, onDismiss = {}) }
        }

        rule.onNodeWithTag("new-session-window:WIN-B").performScrollTo().performClick()
        rule.onNodeWithTag("new-session-workspace-name").performScrollTo().performTextInput("release")
        // окно B закрылось, осталось только окно A
        windows = listOf(winA)
        rule.waitForIdle()

        rule.onNodeWithTag("new-session-window-gone").assertIsDisplayed()
        rule.onNodeWithTag("new-session").performScrollToNode(hasTestTag("new-session-create"))
        rule.onNodeWithTag("new-session-create").assertIsNotEnabled()
        // клавиша Done на клавиатуре тоже заблокирована и не отправляет сессию в A
        rule.onNodeWithTag("new-session-workspace-name").performScrollTo().performImeAction()
        assertTrue(picked.isEmpty())

        // явный выбор окна A снимает блокировку
        rule.onNodeWithTag("new-session-window:WIN-A").performScrollTo().performClick()
        rule.onNodeWithTag("new-session-window-gone").assertDoesNotExist()
        rule.onNodeWithTag("new-session").performScrollToNode(hasTestTag("new-session-create"))
        rule.onNodeWithTag("new-session-create").assertIsEnabled().performClick()
        assertEquals(listOf(SessionAction.NewWorkspace("release") to "WIN-A"), picked)
    }

    @Test fun lastWindowAndCreateActionStayReachableAtLargeFontScale() {
        val windows = (1..6).map { i ->
            MacFeed.Window("WIN-$i", "Длинное окно $i") to CatalogSnapshot("e", 1, "C$i",
                listOf(CatalogWorkspace("WS-$i", "папка-$i")))
        }
        val picked = mutableListOf<Pair<SessionAction, String>>()
        rule.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 2f)) {
                MaterialTheme { NewSessionSheet(windows, emptyList(), loading = false, onPick = { a, w -> picked += a to w }, onDismiss = {}) }
            }
        }
        rule.onNodeWithTag("new-session").performScrollToNode(hasTestTag("new-session-workspace-name"))
        rule.onNodeWithTag("new-session-window:WIN-6").performScrollTo().performClick()
        rule.onNodeWithTag("new-session-workspace-name").performTextInput("ops")
        rule.onNodeWithTag("new-session").performScrollToNode(hasTestTag("new-session-create"))
        rule.onNodeWithTag("new-session-create").performClick()
        assertEquals(listOf(SessionAction.NewWorkspace("ops") to "WIN-6"), picked)
    }

    // на переподключении, пока каталог окна B ещё грузится, но мак по-прежнему перечисляет B: не считаем его закрытым
    @Test fun reconnectingWindowIsNotReportedAsClosedAndStaleWorkspacesAreHidden() {
        val wA = MacFeed.Window("WIN-A", "Окно А")
        val wB = MacFeed.Window("WIN-B", "Окно Б")
        val snapA = CatalogSnapshot("e", 1, "CA", listOf(CatalogWorkspace("WS-A", "api")))
        val snapB = CatalogSnapshot("e", 1, "CB", listOf(CatalogWorkspace("WS-B", "notes")))
        var freshWindows by mutableStateOf(setOf("WIN-A"))
        val picked = mutableListOf<Pair<SessionAction, String>>()

        rule.setContent {
            MaterialTheme {
                NewSessionSheet(
                    windows = listOf(wA to snapA, wB to snapB),
                    refused = emptyList(),
                    loading = true,
                    onPick = { a, w -> picked += a to w },
                    onDismiss = {},
                    freshWindows = freshWindows,
                    knownWindows = listOf(wA, wB),
                )
            }
        }

        // папки устаревшего окна B не показываются и не нажимаются
        rule.onNodeWithTag("new-session-workspace:api").assertExists()
        rule.onNodeWithTag("new-session-workspace:notes").assertDoesNotExist()
        rule.onNodeWithTag("new-session-window:WIN-B").performScrollTo().performClick()
        rule.onNodeWithTag("new-session-workspace-name").performScrollTo().performTextInput("docs")
        // окно B ещё в списке мака — предупреждения о закрытии нет, но создание отключено до прихода свежего каталога
        rule.onNodeWithTag("new-session-window-gone").assertDoesNotExist()
        rule.onNodeWithTag("new-session").performScrollToNode(hasTestTag("new-session-create"))
        rule.onNodeWithTag("new-session-create").assertIsNotEnabled()
        rule.onNodeWithTag("new-session-workspace-name").performScrollTo().performImeAction()
        assertTrue(picked.isEmpty())

        // каталог окна B стал свежим — теперь и папки видны, и создание доступно
        freshWindows = setOf("WIN-A", "WIN-B")
        rule.waitForIdle()
        rule.onNodeWithTag("new-session-workspace:notes").assertExists()
        rule.onNodeWithTag("new-session").performScrollToNode(hasTestTag("new-session-create"))
        rule.onNodeWithTag("new-session-create").assertIsEnabled().performClick()
        assertEquals(listOf(SessionAction.NewWorkspace("docs") to "WIN-B"), picked)
    }

    // если окно пропало до следующего кадра композиции, live-проверка не даёт отправить команду и закрыть лист
    @Test fun staleDestinationBeforeNextFrameDoesNotSubmit() {
        val wA = MacFeed.Window("WIN-A", "Окно А")
        val wB = MacFeed.Window("WIN-B", "Окно Б")
        val windows = listOf(
            wA to CatalogSnapshot("e", 1, "CA", listOf(CatalogWorkspace("WS-A", "api"))),
            wB to CatalogSnapshot("e", 1, "CB", listOf(CatalogWorkspace("WS-B", "notes"))),
        )
        var liveB = true
        val picked = mutableListOf<Pair<SessionAction, String>>()
        rule.setContent {
            MaterialTheme {
                NewSessionSheet(windows, emptyList(), loading = false, isWindowLive = { it != "WIN-B" || liveB },
                    onPick = { a, w -> picked += a to w }, onDismiss = {})
            }
        }
        rule.onNodeWithTag("new-session-window:WIN-B").performScrollTo().performClick()
        rule.onNodeWithTag("new-session-workspace-name").performScrollTo().performTextInput("draft")
        // окно B исчезло в потоке, но Compose ещё не успел перерисовать лист
        liveB = false
        rule.onNodeWithTag("new-session").performScrollToNode(hasTestTag("new-session-create"))
        rule.onNodeWithTag("new-session-create").performClick()
        rule.onNodeWithTag("new-session-workspace-name").performScrollTo().performImeAction()
        assertTrue(picked.isEmpty())
    }
}
