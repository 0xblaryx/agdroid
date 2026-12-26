package dev.agdroid.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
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
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.agdroid.core.CatalogSnapshot
import dev.agdroid.core.CatalogWorkspace
import dev.agdroid.core.MacFeed
import dev.agdroid.core.SessionAction
import org.junit.Assert.assertEquals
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

    // Если выбранное окно B уходит в ожидание, пока пользователь вводит имя папки, шторка НЕ подменяет его молча на A:
    // ни IME Done, ни кнопка не отправляют команду в A до явного выбора другого окна.
    @Test fun pendingDestinationDoesNotSilentlyRetargetToAnotherWindow() {
        val winA = MacFeed.Window("WIN-A", "Работа")
        val winB = MacFeed.Window("WIN-B", "Дом")
        val snapA = CatalogSnapshot("ea", 1, "CA", listOf(CatalogWorkspace("WS-A", "api")))
        val snapB = CatalogSnapshot("eb", 1, "CB", listOf(CatalogWorkspace("WS-B", "notes")))
        var freshWindows by mutableStateOf(listOf(winA to snapA, winB to snapB))
        val listed = listOf(winA, winB)
        val picked = mutableListOf<Pair<SessionAction, String>>()

        rule.setContent {
            MaterialTheme {
                NewSessionSheet(
                    windows = freshWindows,
                    refused = emptyList(),
                    loading = freshWindows.size < listed.size,
                    onPick = { a, w -> picked += a to w },
                    onDismiss = {},
                    listedWindows = listed,
                )
            }
        }

        // Выбираем окно B и вводим имя новой папки
        rule.onNodeWithTag("new-session").performScrollToNode(hasTestTag("new-session-window:WIN-B"))
        rule.onNodeWithTag("new-session-window:WIN-B").performClick()
        rule.onNodeWithTag("new-session").performScrollToNode(hasTestTag("new-session-workspace-name"))
        rule.onNodeWithTag("new-session-workspace-name").performTextInput("docs")

        // B становится ожидающим, A остаётся свежим
        freshWindows = listOf(winA to snapA)
        rule.waitForIdle()

        // Кнопка выключена, предупреждение видно, IME Done и клик по кнопке НЕ отправляют команду в A
        rule.onNodeWithTag("new-session").performScrollToNode(hasTestTag("new-session-window-unavailable"))
        rule.onNodeWithTag("new-session-window-unavailable").assertExists()
        rule.onNodeWithTag("new-session").performScrollToNode(hasTestTag("new-session-workspace-name"))
        rule.onNodeWithTag("new-session-workspace-name").performImeAction()
        rule.onNodeWithTag("new-session").performScrollToNode(hasTestTag("new-session-create"))
        rule.onNodeWithTag("new-session-create").assertIsNotEnabled()
        rule.onNodeWithTag("new-session-create").performClick()
        assertEquals(emptyList<Pair<SessionAction, String>>(), picked)

        // Явный выбор окна A возвращает возможность создать папку в A
        rule.onNodeWithTag("new-session").performScrollToNode(hasTestTag("new-session-window:WIN-A"))
        rule.onNodeWithTag("new-session-window:WIN-A").performClick()
        rule.onNodeWithTag("new-session").performScrollToNode(hasTestTag("new-session-create"))
        rule.onNodeWithTag("new-session-create").assertIsEnabled()
        rule.onNodeWithTag("new-session-create").performClick()
        assertEquals(listOf(SessionAction.NewWorkspace("docs") to "WIN-A"), picked)
    }

    // Если выбранное окно B убрано из списка и осталось единственное окно A, форма не застревает:
    // кнопка и Done выключены до явного выбора единственного оставшегося окна A, и чип A остаётся доступным.
    @Test fun unlistingChosenWindowAllowsExplicitReselectionOfSoleRemainingWindow() {
        val winA = MacFeed.Window("WIN-A", "Работа")
        val winB = MacFeed.Window("WIN-B", "Дом")
        val snapA = CatalogSnapshot("ea", 1, "CA", listOf(CatalogWorkspace("WS-A", "api")))
        val snapB = CatalogSnapshot("eb", 1, "CB", listOf(CatalogWorkspace("WS-B", "notes")))
        var freshWindows by mutableStateOf(listOf(winA to snapA, winB to snapB))
        var listed by mutableStateOf(listOf(winA, winB))
        val picked = mutableListOf<Pair<SessionAction, String>>()

        rule.setContent {
            MaterialTheme {
                NewSessionSheet(
                    windows = freshWindows,
                    refused = emptyList(),
                    loading = false,
                    onPick = { a, w -> picked += a to w },
                    onDismiss = {},
                    listedWindows = listed,
                )
            }
        }

        // Выбираем B и вводим имя новой папки
        rule.onNodeWithTag("new-session").performScrollToNode(hasTestTag("new-session-window:WIN-B"))
        rule.onNodeWithTag("new-session-window:WIN-B").performClick()
        rule.onNodeWithTag("new-session").performScrollToNode(hasTestTag("new-session-workspace-name"))
        rule.onNodeWithTag("new-session-workspace-name").performTextInput("docs")

        // Мак убирает B из списка: осталось единственное окно A
        freshWindows = listOf(winA to snapA)
        listed = listOf(winA)
        rule.waitForIdle()

        // До явного выбора A отправка заблокирована (и IME Done, и кнопка), но чип A виден для выбора
        rule.onNodeWithTag("new-session").performScrollToNode(hasTestTag("new-session-workspace-name"))
        rule.onNodeWithTag("new-session-workspace-name").performImeAction()
        rule.onNodeWithTag("new-session").performScrollToNode(hasTestTag("new-session-create"))
        rule.onNodeWithTag("new-session-create").assertIsNotEnabled()
        assertEquals(emptyList<Pair<SessionAction, String>>(), picked)

        // Явно выбираем единственное оставшееся окно A → отправляется ровно один запрос в A
        rule.onNodeWithTag("new-session").performScrollToNode(hasTestTag("new-session-window:WIN-A"))
        rule.onNodeWithTag("new-session-window:WIN-A").performClick()
        rule.onNodeWithTag("new-session").performScrollToNode(hasTestTag("new-session-create"))
        rule.onNodeWithTag("new-session-create").assertIsEnabled()
        rule.onNodeWithTag("new-session-create").performClick()
        assertEquals(listOf(SessionAction.NewWorkspace("docs") to "WIN-A"), picked)
    }
}
