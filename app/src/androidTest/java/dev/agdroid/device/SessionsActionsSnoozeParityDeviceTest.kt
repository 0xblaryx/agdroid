package dev.agdroid.device

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.graphics.Rect
import android.view.accessibility.AccessibilityWindowInfo
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import dev.agdroid.R
import dev.agdroid.core.ActionReply
import dev.agdroid.core.AnswerOutcome
import dev.agdroid.core.CatalogEndpoint
import dev.agdroid.core.CatalogPane
import dev.agdroid.core.CatalogQuestion
import dev.agdroid.core.CatalogSession
import dev.agdroid.core.CatalogSnapshot
import dev.agdroid.core.CatalogSnooze
import dev.agdroid.core.CatalogStatus
import dev.agdroid.core.CatalogVersions
import dev.agdroid.core.CatalogWorkspace
import dev.agdroid.core.MacFeed
import dev.agdroid.core.SessionAction
import dev.agdroid.core.SessionList
import dev.agdroid.core.UiText
import dev.agdroid.ssh.CatalogStream
import dev.agdroid.ui.CustomCommandsSheet
import dev.agdroid.ui.HostSessionsFlow
import dev.agdroid.ui.NewSessionSheet
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Реальные экраны действий над сессиями и snooze на устройстве: детерминированное состояние без фиксированных
 * задержек, проверка жестов, меню, диалогов, переподтверждения закрытия, отмены на выходе и крупного шрифта с IME.
 */
@RunWith(AndroidJUnit4::class)
class SessionsActionsSnoozeParityDeviceTest {
    @get:Rule val rule = createComposeRule()
    private val ctx: Context = ApplicationProvider.getApplicationContext()

    private val winA = MacFeed.Window("WIN-A", "Work")
    private val winB = MacFeed.Window("WIN-B", "Home")
    private val endpoint = CatalogEndpoint("/zmx", "/tmp")
    private val now = 10_000.0
    private val until = 20_000.0

    private fun pane(id: String = "P1") = listOf(CatalogPane(id, "agterm-1", endpoint))

    private fun liveState(
        windows: List<Pair<MacFeed.Window, CatalogSnapshot>>,
        checkedClose: Boolean = true,
        freshWindows: Set<String> = windows.map { it.first.id.uppercase() }.toSet(),
    ): CatalogStream.State = CatalogStream.State(
        status = CatalogStream.Status.Live,
        rows = SessionList.build(windows, now = now),
        fresh = true,
        windows = windows,
        checkedClose = checkedClose,
        freshWindows = freshWindows,
        knownWindows = windows.map { it.first },
    )

    private fun snap(
        window: MacFeed.Window,
        sessions: List<CatalogSession>,
        checkedClose: Boolean = true,
        rev: Long = 1,
    ): CatalogSnapshot = CatalogSnapshot(
        epoch = "e1",
        rev = rev,
        catalogID = window.id,
        workspaces = listOf(CatalogWorkspace("WS-${window.id}", "Main", sessions = sessions)),
        versions = CatalogVersions(server = "0.50.0", protocol = 1, catalog = 1, live = true, statusSince = true, windows = true, checkedClose = checkedClose),
    )

    @Test fun tapAnswersQuestionWhileSwipeOpensAskingSplitPaneAndSnoozedMenuKeepsBoth() {
        val question = CatalogQuestion(buildJsonObject {
            put("id", "ask-1")
            put("title", "Deploy release?")
            put("buttons", buildJsonArray {
                add(buildJsonObject { put("id", "yes"); put("label", "Ship") })
            })
        }, "P-ASK")
        val qSession = CatalogSession(
            id = "Q1",
            name = "deploy",
            primary = "P-PRIMARY",
            axis = "vertical",
            status = CatalogStatus("active", pane = "P-PRIMARY"),
            panes = listOf(CatalogPane("P-PRIMARY", "agterm-1", endpoint), CatalogPane("P-ASK", "agterm-2", endpoint)),
            question = question,
            flagged = false,
        )
        val snoozedQ = CatalogSession(
            id = "SQ1",
            name = "nightly",
            primary = "P-SQ-MAIN",
            axis = "vertical",
            status = CatalogStatus("active", pane = "P-SQ-MAIN"),
            panes = listOf(CatalogPane("P-SQ-MAIN", "agterm-3", endpoint), CatalogPane("P-SQ-ASK", "agterm-4", endpoint)),
            question = question.copy(pane = "P-SQ-ASK"),
            flagged = false,
            snooze = CatalogSnooze(until = until, mode = "never", showing = false),
        )
        val flow = MutableStateFlow(liveState(listOf(winA to snap(winA, listOf(qSession, snoozedQ)))))
        val opened = mutableListOf<Pair<String, String?>>()

        rule.setContent {
            MaterialTheme {
                HostSessionsFlow(
                    hostName = "Mac Studio",
                    hostKey = "k",
                    stateFlow = flow,
                    onBack = {},
                    onOpen = { row, _, pane -> opened += row.session.id to row.session.attachPane(pane)?.identity },
                    onRetry = {},
                    onForget = {},
                    runAction = { args, _ ->
                        // при пробуждении усыплённой сессии вопрос может исчезнуть, пока её панель жива: панель вопроса сохраняется
                        if (args.contains("unsnooze")) {
                            val woke = snoozedQ.copy(snooze = null, question = null)
                            flow.value = liveState(listOf(winA to snap(winA, listOf(qSession, woke), rev = 2)))
                        }
                        ActionReply.Ok(null)
                    },
                    refreshWindow = { null },
                    answerQuestion = { _, _ -> AnswerOutcome.Accepted },
                    nowSeconds = { now },
                )
            }
        }

        // нажатие по строке с вопросом открывает карточку ответа, не терминал
        rule.onAllNodesWithTag("session:Q1")[0].performClick()
        rule.onNodeWithText("Ship").assertIsDisplayed()
        assertTrue(opened.isEmpty())
        UiDevice.getInstance(InstrumentationRegistry.getInstrumentation()).pressBack()
        rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("question")).fetchSemanticsNodes().isEmpty() }

        // свайп влево по строке с вопросом открывает именно панель вопроса, а не primary/status
        rule.onAllNodesWithTag("session:Q1")[0].performTouchInput { swipeLeft() }
        rule.waitUntil(5_000) { opened == listOf("Q1" to "P-ASK") }

        // в разделе «Усыплённые» сохранены вопрос и размер, но нет rename/duplicate/companion/flag/close
        rule.onNodeWithTag("sessions-snoozed").performClick()
        rule.onNodeWithTag("session:SQ1").performSemanticsAction(SemanticsActions.OnLongClick)
        rule.onNodeWithTag("row-question-answer").assertExists()
        rule.onNodeWithTag("row-question-open").assertExists()
        rule.onNodeWithTag("row-other-size").assertExists()
        rule.onNodeWithTag("row-action:UNSNOOZE").assertExists()
        rule.onNodeWithTag("row-action:SNOOZE").assertExists()
        rule.onNodeWithTag("row-action:WAKE_MODE").assertExists()
        rule.onNodeWithTag("row-action:RENAME").assertDoesNotExist()
        rule.onNodeWithTag("row-action:DUPLICATE").assertDoesNotExist()
        rule.onNodeWithTag("row-action:COMPANION").assertDoesNotExist()
        rule.onNodeWithTag("row-action:FLAG").assertDoesNotExist()
        rule.onNodeWithTag("row-action:CLOSE").assertDoesNotExist()

        // «Открыть сессию» у усыплённой строки с вопросом сначала будит её и открывает исходную панель вопроса
        rule.onNodeWithTag("row-question-open").performClick()
        rule.waitUntil(5_000) { opened == listOf("Q1" to "P-ASK", "SQ1" to "P-SQ-ASK") }
    }

    @Test fun alteringSnoozeOwnerUnderOpenMenuRejectsCleanly() {
        val parent = CatalogSession("P1", "parent", panes = pane("PP"), snooze = CatalogSnooze(until = until, mode = "never", showing = false))
        val child = CatalogSession("C1", "child", parent = "P1", panes = pane("PC"))
        val flow = MutableStateFlow(liveState(listOf(winA to snap(winA, listOf(parent, child)))))
        val actions = mutableListOf<List<String>>()

        rule.setContent {
            MaterialTheme {
                HostSessionsFlow(
                    hostName = "Mac Studio",
                    hostKey = "k",
                    stateFlow = flow,
                    onBack = {},
                    onOpen = { _, _, _ -> },
                    onRetry = {},
                    onForget = {},
                    runAction = { args, _ -> actions += args; ActionReply.Ok(null) },
                    refreshWindow = { null },
                    answerQuestion = { _, _ -> AnswerOutcome.Accepted },
                    nowSeconds = { now },
                )
            }
        }

        rule.onNodeWithTag("sessions-snoozed").performClick()
        rule.onNodeWithTag("session:C1").performSemanticsAction(SemanticsActions.OnLongClick)
        rule.onNodeWithTag("row-action:SNOOZE").assertExists()

        // под открытым меню родитель проснулся, а компаньон получил собственный snooze
        val ownChild = child.copy(snooze = CatalogSnooze(until = until, mode = "never", showing = false))
        flow.value = liveState(listOf(winA to snap(winA, listOf(parent.copy(snooze = null), ownChild), rev = 2)))
        rule.waitForIdle()

        rule.onNodeWithTag("row-action:SNOOZE").performClick()
        rule.onNodeWithTag("snooze:4h").performClick()
        rule.onNode(hasText(ctx.getString(R.string.snooze_changed), substring = true)).assertIsDisplayed()
        assertTrue(actions.isEmpty())
        rule.onNodeWithTag("outcome-ok").performClick()

        // повторно открываем меню уже со своим владельцем C1, затем усыпляем родителя (меняется wakesParent)
        rule.onNodeWithTag("session:C1").performSemanticsAction(SemanticsActions.OnLongClick)
        flow.value = liveState(listOf(winA to snap(winA, listOf(parent, ownChild), rev = 3)))
        rule.waitForIdle()
        rule.onNodeWithTag("row-action:UNSNOOZE").performClick()
        rule.onNode(hasText(ctx.getString(R.string.snooze_changed), substring = true)).assertIsDisplayed()
        assertTrue(actions.isEmpty())
    }

    @Test fun companionOfSnoozedParentShowsNoticeWithoutOpeningOrWaking() {
        val parent = CatalogSession("P1", "parent", panes = pane("PP"), snooze = CatalogSnooze(until = until, mode = "while-blocked", showing = true))
        val flow = MutableStateFlow(liveState(listOf(winA to snap(winA, listOf(parent)))))
        val actions = mutableListOf<List<String>>()
        val opened = mutableListOf<String>()

        rule.setContent {
            MaterialTheme {
                HostSessionsFlow(
                    hostName = "Mac Studio",
                    hostKey = "k",
                    stateFlow = flow,
                    onBack = {},
                    onOpen = { row, _, _ -> opened += row.session.id },
                    onRetry = {},
                    onForget = {},
                    runAction = { args, _ ->
                        actions += args
                        ActionReply.Ok(buildJsonObject { put("id", "C1") })
                    },
                    refreshWindow = { null },
                    answerQuestion = { _, _ -> AnswerOutcome.Accepted },
                    nowSeconds = { now },
                )
            }
        }

        rule.onNodeWithTag("session:P1").performSemanticsAction(SemanticsActions.OnLongClick)
        rule.onNodeWithTag("row-action:COMPANION").performClick()
        rule.waitUntil(5_000) { actions.size == 1 }

        // новый компаньон приходит живым в каталог, но удерживается snooze родителя
        val child = CatalogSession("C1", "child", parent = "P1", panes = pane("PC"))
        flow.value = liveState(listOf(winA to snap(winA, listOf(parent, child), rev = 2)))
        rule.waitUntil(5_000) { rule.onAllNodes(hasText(ctx.getString(R.string.action_created_snoozed), substring = true)).fetchSemanticsNodes().isNotEmpty() }
        assertTrue(opened.isEmpty())
        assertTrue(actions.none { it.contains("unsnooze") })
    }

    @Test fun closingChosenWindowBWhileARemainsBlocksSubmitAndImeDone() {
        var windows by mutableStateOf(listOf(winA to snap(winA, emptyList()), winB to snap(winB, emptyList())))
        val picked = mutableListOf<Pair<SessionAction, String>>()

        rule.setContent {
            MaterialTheme {
                NewSessionSheet(windows, emptyList(), loading = false, onPick = { a, w -> picked += a to w }, onDismiss = {})
            }
        }
        rule.waitForIdle()

        rule.onNodeWithTag("new-session-window:WIN-B").performScrollTo().performClick()
        rule.onNodeWithTag("new-session-workspace-name").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("new-session-workspace-name").performTextReplacement("deploy")
        rule.onNodeWithTag("new-session-workspace-name").assertTextContains("deploy")
        rule.onNodeWithTag("new-session").performScrollToNode(hasTestTag("new-session-create"))
        rule.onNodeWithTag("new-session-create").assertIsEnabled()

        // окно B закрылось, осталось только окно A
        windows = listOf(winA to snap(winA, emptyList()))
        rule.waitForIdle()

        rule.onNodeWithTag("new-session-window-gone").assertIsDisplayed()
        rule.onNodeWithTag("new-session").performScrollToNode(hasTestTag("new-session-create"))
        rule.onNodeWithTag("new-session-create").assertIsNotEnabled()
        rule.onNodeWithTag("new-session-workspace-name").performScrollTo().performImeAction()
        rule.waitForIdle()
        assertTrue(picked.isEmpty())

        // только явный выбор окна A разрешает создание
        rule.onNodeWithTag("new-session-window:WIN-A").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("new-session-window-gone").assertDoesNotExist()
        rule.onNodeWithTag("new-session-workspace-name").assertTextContains("deploy")
        rule.onNodeWithTag("new-session").performScrollToNode(hasTestTag("new-session-create"))
        rule.onNodeWithTag("new-session-create").assertIsEnabled().performClick()
        assertEquals(listOf(SessionAction.NewWorkspace("deploy") to "WIN-A"), picked)
    }

    @Test fun changedCompanionsDuringCloseRefusalReconfirmsAfterFreshSnapshotWithoutAutoResend() {
        val parent = CatalogSession("P1", "api", panes = pane("PP"))
        val child = CatalogSession("C1", "tests", parent = "P1", panes = pane("PC"))
        val flow = MutableStateFlow(liveState(listOf(winA to snap(winA, listOf(parent)))))
        val actions = mutableListOf<List<String>>()
        var refreshed = 0

        rule.setContent {
            MaterialTheme {
                HostSessionsFlow(
                    hostName = "Mac Studio",
                    hostKey = "k",
                    stateFlow = flow,
                    onBack = {},
                    onOpen = { _, _, _ -> },
                    onRetry = {},
                    onForget = {},
                    runAction = { args, _ ->
                        actions += args
                        if (args.any { it.contains("C1") }) ActionReply.Ok(null)
                        else ActionReply.Refused(UiText.raw("companions changed"))
                    },
                    refreshWindow = {
                        refreshed++
                        val fresh = snap(winA, listOf(parent, child), rev = 2)
                        flow.value = liveState(listOf(winA to fresh))
                        fresh
                    },
                    answerQuestion = { _, _ -> AnswerOutcome.Accepted },
                    nowSeconds = { now },
                )
            }
        }

        rule.onNodeWithTag("session:P1").performSemanticsAction(SemanticsActions.OnLongClick)
        rule.onNodeWithTag("row-action:CLOSE").performClick()
        rule.onNodeWithTag("close-do").performClick()

        rule.waitUntil(5_000) {
            rule.onAllNodes(hasText(ctx.getString(R.string.session_close_companions, "tests"), substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(1, refreshed)
        assertEquals(1, actions.size)

        rule.onNodeWithTag("close-do").performClick()
        rule.waitUntil(5_000) { actions.size == 2 }
        assertTrue(actions.last().any { it.contains("C1") })
        rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("working")).fetchSemanticsNodes().isEmpty() }
    }

    @Test fun backBeforeLateCompletionCancelsInFlightUiAction() {
        val parent = CatalogSession("P1", "api", panes = pane("PP"))
        val flow = MutableStateFlow(liveState(listOf(winA to snap(winA, listOf(parent)))))
        val started = CompletableDeferred<Unit>()
        val replyGate = CompletableDeferred<ActionReply>()
        val opened = mutableListOf<String>()
        var onDetail by mutableStateOf(true)

        rule.setContent {
            MaterialTheme {
                if (onDetail) {
                    HostSessionsFlow(
                        hostName = "Mac Studio",
                        hostKey = "k",
                        stateFlow = flow,
                        onBack = { onDetail = false },
                        onOpen = { row, _, _ -> opened += row.session.id },
                        onRetry = {},
                        onForget = {},
                        runAction = { _, _ ->
                            started.complete(Unit)
                            replyGate.await()
                        },
                        refreshWindow = { null },
                        answerQuestion = { _, _ -> AnswerOutcome.Accepted },
                        nowSeconds = { now },
                    )
                } else {
                    Text("Hosts", modifier = Modifier.testTag("hosts-screen"))
                }
            }
        }

        rule.onNodeWithTag("session:P1").performSemanticsAction(SemanticsActions.OnLongClick)
        rule.onNodeWithTag("row-action:COMPANION").performClick()
        rule.waitUntil(5_000) { started.isCompleted && rule.onAllNodes(hasTestTag("working")).fetchSemanticsNodes().isNotEmpty() }

        // уходим назад системной кнопкой Back, пока открыт WorkingDialog и ответ не пришёл
        UiDevice.getInstance(InstrumentationRegistry.getInstrumentation()).pressBack()
        rule.waitUntil(5_000) { !onDetail }
        rule.onNodeWithTag("hosts-screen").assertIsDisplayed()

        // поздний ответ и появление сессии не должны открыть её или показать диалоги
        replyGate.complete(ActionReply.Ok(buildJsonObject { put("id", "LATE") }))
        flow.value = liveState(listOf(winA to snap(winA, listOf(parent, CatalogSession("LATE", "late", parent = "P1", panes = pane("PL"))), rev = 2)))
        rule.waitForIdle()
        assertFalse(onDetail)
        assertTrue(opened.isEmpty())
        rule.onNodeWithTag("hosts-screen").assertIsDisplayed()
        rule.onNodeWithTag("outcome-ok").assertDoesNotExist()
    }

    private fun imeScreenBounds(): Rect? {
        val windows = InstrumentationRegistry.getInstrumentation().uiAutomation.windows
        val ime = windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } ?: return null
        val rect = Rect()
        ime.getBoundsInScreen(rect)
        return rect.takeIf { it.height() > 0 }
    }

    @Test fun lastActionsRemainReachableUnderLargeFontScaleAndOpenIme() {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val prevInfo = automation.serviceInfo
        val prevFlags = prevInfo?.flags ?: 0
        if (prevInfo != null && (prevFlags and AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS) == 0) {
            prevInfo.flags = prevFlags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            automation.serviceInfo = prevInfo
        }
        try {
            val windows = (1..8).map { i ->
                val w = MacFeed.Window("WIN-$i", "Long Window $i")
                w to CatalogSnapshot("e", 1, w.id, listOf(CatalogWorkspace("WS-$i", "workspace-$i")))
            }
            val picked = mutableListOf<Pair<SessionAction, String>>()
            val ranCommands = mutableListOf<String>()
            var showCommands by mutableStateOf(false)
            var keyboard: SoftwareKeyboardController? = null

            rule.setContent {
                val base = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 2.0f)) {
                    keyboard = LocalSoftwareKeyboardController.current
                    MaterialTheme {
                        if (!showCommands) {
                            NewSessionSheet(windows, emptyList(), loading = false, onPick = { a, w -> picked += a to w }, onDismiss = {})
                        } else {
                            CustomCommandsSheet("Mac Studio", (1..30).map { "cmd-$it" }, failure = null, onRun = { ranCommands += it }, onDismiss = {})
                        }
                    }
                }
            }

            rule.waitForIdle()
            rule.onNodeWithTag("new-session").performScrollToNode(hasTestTag("new-session-workspace-name"))
            rule.onNodeWithTag("new-session-window:WIN-8").performScrollTo().performClick()
            rule.onNodeWithTag("new-session-workspace-name").performClick()
            rule.runOnIdle { keyboard?.show() }

            // проверяем, что настоящая клавиатура IME открыта на экране (с FLAG_RETRIEVE_INTERACTIVE_WINDOWS)
            rule.waitUntil(5_000) { imeScreenBounds() != null }
            val imeRect = imeScreenBounds()
            assertNotNull("IME must be visible on screen", imeRect)
            rule.onNodeWithTag("new-session-workspace-name").performTextReplacement("ops")
            rule.onNodeWithTag("new-session-workspace-name").assertTextContains("ops")

            // при открытой клавиатуре и fontScale=2.0 последняя кнопка прокручивается выше IME в экранных координатах
            rule.onNodeWithTag("new-session").performScrollToNode(hasTestTag("new-session-create"))
            val createNode = rule.onNodeWithTag("new-session-create")
            createNode.assertIsDisplayed().assertIsEnabled()
            val sem = createNode.fetchSemanticsNode()
            val createBottomOnScreen = sem.positionOnScreen.y + sem.size.height
            assertTrue("Create button screen bottom ($createBottomOnScreen) must sit above IME top (${imeRect!!.top})",
                createBottomOnScreen <= imeRect.top + 4f)
            createNode.performClick()
            assertEquals(listOf(SessionAction.NewWorkspace("ops") to "WIN-8"), picked)

            showCommands = true
            rule.waitForIdle()
            rule.onNodeWithTag("custom-command:cmd-30").performScrollTo().assertIsDisplayed().performClick()
            assertEquals(listOf("cmd-30"), ranCommands)
        } finally {
            if (prevInfo != null && (prevFlags and AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS) == 0) {
                prevInfo.flags = prevFlags
                automation.serviceInfo = prevInfo
            }
        }
    }
}
