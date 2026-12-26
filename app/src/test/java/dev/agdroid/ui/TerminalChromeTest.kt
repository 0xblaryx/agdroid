package dev.agdroid.ui

import androidx.compose.ui.Modifier

import androidx.compose.foundation.layout.fillMaxSize

import androidx.compose.ui.test.getBoundsInRoot

import org.robolectric.annotation.Config
import dev.agdroid.core.UiText
import dev.agdroid.R
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assert
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.agdroid.ssh.PaneController
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "ru") // тексты проверяем по-русски; английский — в LocalizationTest
class TerminalChromeTest {
    @get:Rule val rule = createComposeRule()

    private val keys = mutableListOf<TerminalKey>()
    private var takes = 0
    private var ctrlTaps = 0
    private val composed = mutableListOf<Pair<String, Boolean>>()

    private fun show(phase: PaneController.Phase, ctrl: Boolean = false) {
        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                TerminalChrome("agdroid-test", phase, ctrl, onTakeBack = { takes++ }, onKey = { keys += it }, onCtrl = { ctrlTaps++ },
                    onCompose = { t, send -> composed += t to send }) { Box(it.testTag("term")) }
            }
        }
    }

    @Test fun liveHasNoBannerAndKeysWork() {
        show(PaneController.Phase.Live)
        rule.onNodeWithText("Забрать").assertDoesNotExist()
        rule.onNodeWithText("Esc").performClick()
        rule.onNodeWithText("Tab").performClick()
        rule.onNodeWithText("Ctrl").performClick()
        assertEquals(listOf(TerminalKey.ESC, TerminalKey.TAB), keys)
        assertEquals(1, ctrlTaps)
    }

    // сменился размер — agy и подобные печатают весь разговор заново
    @Test fun theOpeningProgressLeavesTheTerminalItsSize() {
        var phase by mutableStateOf<PaneController.Phase>(PaneController.Phase.Opening)
        val heights = mutableSetOf<Int>()
        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                TerminalChrome("agdroid-test", phase, false, onTakeBack = {}, onKey = {}, onCtrl = {}) {
                    Box(it.onSizeChanged { size -> heights += size.height })
                }
            }
        }
        rule.onNodeWithTag("phase-progress").assertExists()
        phase = PaneController.Phase.Live
        rule.onNodeWithTag("phase-progress").assertDoesNotExist()
        assertEquals(1, heights.size)
    }

    @Test fun takenBackOffersTakeBack() {
        show(PaneController.Phase.TakenBack)
        rule.onNodeWithText("Сессию ведёт мак: смотрите, печатать нельзя").assertExists()
        rule.onNodeWithText("Забрать").performClick()
        assertEquals(1, takes)
    }

    @Test fun phasesHaveReadableText() {
        assertEquals(UiText.of(R.string.phase_opening), phaseLabel(PaneController.Phase.Opening))
        assertEquals(UiText.of(R.string.phase_reconnecting, UiText.of(R.string.link_dropped)), phaseLabel(PaneController.Phase.Reconnecting(UiText.of(R.string.link_dropped))))
        assertEquals(UiText.of(R.string.session_gone), phaseLabel(PaneController.Phase.Gone(UiText.of(R.string.session_gone))))
        assertEquals(null, phaseLabel(PaneController.Phase.Live))
    }

    @Test fun failedOffersRetry() {
        show(PaneController.Phase.Failed(UiText.of(R.string.open_timeout)))
        rule.onNodeWithText("Не получилось: Сессия не открылась вовремя").assertExists()
        rule.onNodeWithText("Забрать").performClick()
        assertEquals(1, takes)
    }

    @Test fun composeSendsOrInsertsAndKeysWaitWhileOpen() {
        var sends by mutableStateOf(true)
        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                TerminalChrome("agdroid-test", PaneController.Phase.Live, false, onTakeBack = {}, onKey = { keys += it }, onCtrl = {},
                    onCompose = { t, send -> composed += t to send }, composeSends = sends) { Box(it.testTag("term")) }
            }
        }
        rule.onNodeWithContentDescription("Текст").performClick()
        rule.onNodeWithText("Отправить").assertIsNotEnabled() // пустой текст не уходит
        // пока панель открыта, клавиши под ней спрятаны и не печатают
        rule.onNodeWithText("Esc").assertDoesNotExist()
        rule.onNodeWithTag("compose-field").performTextInput("да")
        rule.onNodeWithText("Отправить").performClick()
        sends = false
        rule.onNodeWithContentDescription("Текст").performClick()
        rule.onNodeWithTag("compose-field").performTextInput("привет, Claude")
        rule.onNodeWithText("Вставить").performClick()
        assertEquals(listOf("да" to true, "привет, Claude" to false), composed)
        assertEquals(emptyList<TerminalKey>(), keys)
    }

    // набранное для Claude не теряется: ни системным «Назад», ни страницей поверх, ни концом сессии — тогда его можно скопировать
    @Test fun aDraftOutlivesBackAPageAndTheSessionEnding() {
        val compose = ComposeState()
        var phase by mutableStateOf<PaneController.Phase>(PaneController.Phase.Live)
        var covered by mutableStateOf(false)
        var back: androidx.activity.OnBackPressedDispatcher? = null
        rule.setContent {
            back = androidx.activity.compose.LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
            MaterialTheme(colorScheme = darkColorScheme()) {
                TerminalChrome("agdroid-test", phase, false, onTakeBack = {}, onKey = { keys += it }, onCtrl = {},
                    onCompose = { t, send -> composed += t to send }, compose = compose, covered = covered) { Box(it.testTag("term")) }
            }
        }
        rule.onNodeWithContentDescription("Текст").performClick()
        rule.onNodeWithTag("compose-field").performTextInput("миграцию не катим")
        rule.runOnUiThread { back!!.onBackPressed() }
        rule.onNodeWithTag("compose-field").assertDoesNotExist()
        rule.onNodeWithContentDescription("Текст").performClick()
        rule.onNodeWithTag("compose-field").assertTextEquals("миграцию не катим")
        covered = true
        rule.onNodeWithTag("compose-field").assertDoesNotExist()
        covered = false
        phase = PaneController.Phase.Gone(UiText.of(R.string.session_gone))
        rule.onNodeWithTag("copy-draft").performClick()
        val clip = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
            .getSystemService(android.content.ClipboardManager::class.java).primaryClip!!.getItemAt(0).text.toString()
        assertEquals("миграцию не катим", clip)
        assertEquals(emptyList<Pair<String, Boolean>>(), composed)
        assertEquals(emptyList<TerminalKey>(), keys)
    }

    // ушли из сессии и вернулись — набранное на месте, а «Отмена» с текстом не стирает его без вопроса (iOS #1332)
    @Test fun aDraftOutlivesLeavingTheSessionAndCancelAsksBeforeErasingIt() {
        val drafts = dev.agdroid.core.ComposeDrafts()
        var screen by mutableStateOf(1)
        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                // новый экран той же панели: состояние «Текста» создаётся заново, как после возврата из списка
                androidx.compose.runtime.key(screen) {
                    val compose = androidx.compose.runtime.remember { ComposeState(drafts = drafts, pane = "P", session = "S") }
                    TerminalChrome("agdroid-test", PaneController.Phase.Live, false, onTakeBack = {}, onKey = { keys += it }, onCtrl = {},
                        onCompose = { t, send -> composed += t to send }, compose = compose) { Box(it.testTag("term")) }
                }
            }
        }
        rule.onNodeWithContentDescription("Текст").performClick()
        rule.onNodeWithTag("compose-field").performTextInput("миграцию не катим")
        rule.onNodeWithText("Отмена").performClick()
        rule.onNodeWithTag("draft-keep").performClick()
        rule.onNodeWithTag("compose-field").assertDoesNotExist()
        screen = 2
        rule.onNodeWithTag("draft-dot", useUnmergedTree = true).assertExists()
        rule.onNodeWithContentDescription("Текст").performClick()
        rule.onNodeWithTag("compose-field").assertTextEquals("миграцию не катим")
        rule.onNodeWithText("Отмена").performClick()
        rule.onNodeWithTag("draft-delete").performClick()
        screen = 3
        rule.onNodeWithTag("draft-dot", useUnmergedTree = true).assertDoesNotExist()
        rule.onNodeWithContentDescription("Текст").performClick()
        rule.onNodeWithTag("compose-field").assert(androidx.compose.ui.test.SemanticsMatcher.expectValue(
            androidx.compose.ui.semantics.SemanticsProperties.EditableText, androidx.compose.ui.text.AnnotatedString("")))
        assertEquals(emptyList<Pair<String, Boolean>>(), composed)
        assertEquals(emptyList<TerminalKey>(), keys)
    }

    // прокрутили страницу вниз: она занимает экран поверх панелей, а терминал под ней не меняет размер — иначе мак
    // перестроил бы свою панель под чужой размер
    @Test fun anExpandedPageCoversTheBarsWithoutResizingTheTerminal() {
        var expand by mutableStateOf(false)
        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                TerminalChrome("agdroid-test", PaneController.Phase.Live, false, onTakeBack = {}, onKey = {}, onCtrl = {}, onBack = {},
                    covered = true, expandOverlay = expand, overlay = { Box(Modifier.fillMaxSize().testTag("page")) }) { Box(it.testTag("term")) }
            }
        }
        val term = rule.onNodeWithTag("term").getBoundsInRoot()
        val page = rule.onNodeWithTag("page").getBoundsInRoot()
        assertEquals(term, page)
        expand = true
        rule.waitForIdle()
        assertEquals(term, rule.onNodeWithTag("term").getBoundsInRoot())
        val open = rule.onNodeWithTag("page").getBoundsInRoot()
        val back = rule.onNodeWithContentDescription("Назад").getBoundsInRoot()
        assertTrue("$open covers $back", open.top <= back.top && open.bottom > term.bottom)
        expand = false
        rule.waitForIdle()
        assertEquals(term, rule.onNodeWithTag("page").getBoundsInRoot())
    }

    // Яндекс Клавиатура досылает подчёркнутое слово уже после «Отправить»: отправленное не возвращается черновиком
    @Test fun aWordTheKeyboardCommitsAfterSendDoesNotComeBackAsADraft() {
        val compose = ComposeState()
        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                TerminalChrome("agdroid-test", PaneController.Phase.Live, false, onTakeBack = {}, onKey = { keys += it }, onCtrl = {},
                    onCompose = { t, send -> composed += t to send }, compose = compose) { Box(it.testTag("term")) }
            }
        }
        rule.onNodeWithContentDescription("Текст").performClick()
        rule.onNodeWithTag("compose-field").performTextInput("миграцию не")
        rule.mainClock.autoAdvance = false
        rule.onNodeWithTag("compose-send").performClick()
        // поле ещё не ушло с экрана, а клавиатура уже дописывает слово
        rule.onNodeWithTag("compose-field").performTextInput(" катим")
        rule.mainClock.autoAdvance = true
        rule.onNodeWithTag("compose-field").assertDoesNotExist()
        assertEquals(listOf("миграцию не" to true), composed)
        assertEquals("", compose.text)
        rule.onNodeWithContentDescription("Текст").performClick()
        rule.onNodeWithTag("compose-field").assert(androidx.compose.ui.test.SemanticsMatcher.expectValue(
            androidx.compose.ui.semantics.SemanticsProperties.EditableText, androidx.compose.ui.text.AnnotatedString("")))
    }

    @Test fun staleFrameComposeInsertAndSendKeepDraftWhenDeliveryFails() {
        var deliver = false
        var sends by mutableStateOf(false)
        val compose = ComposeState()
        val attempts = mutableListOf<Pair<String, Boolean>>()
        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                TerminalChrome(
                    "agdroid-test", PaneController.Phase.Live, false,
                    onTakeBack = {}, onKey = {}, onCtrl = {},
                    compose = compose, composeSends = sends,
                    onComposeDelivered = { text, send, _, _, done ->
                        attempts += text to send
                        done(if (deliver) dev.agdroid.core.ComposeDrafts.ClaimOutcome.DELIVERED else dev.agdroid.core.ComposeDrafts.ClaimOutcome.DISCARDED)
                    },
                ) { Box(it.testTag("term")) }
            }
        }
        rule.onNodeWithContentDescription("Текст").performClick()
        rule.onNodeWithTag("compose-field").performTextInput("keep this draft")

        // Stale frame Insert (send = false) when EOF retired the session: draft must be kept and panel stays open.
        rule.onNodeWithTag("compose-send").performClick()
        rule.waitForIdle()
        assertEquals("keep this draft", compose.text)
        assertTrue(compose.open)
        rule.onNodeWithTag("compose-field").assertExists()

        // Stale frame Send (send = true) when EOF retired the session: draft must STILL be kept!
        sends = true
        rule.waitForIdle()
        rule.onNodeWithTag("compose-send").performClick()
        rule.waitForIdle()
        assertEquals("keep this draft", compose.text)
        assertTrue(compose.open)
        assertEquals(listOf("keep this draft" to false, "keep this draft" to true), attempts)

        // Once delivery succeeds, draft clears and panel closes cleanly.
        deliver = true
        rule.onNodeWithTag("compose-send").performClick()
        rule.waitForIdle()
        assertEquals("", compose.text)
        assertTrue(!compose.open)
    }

    @Test fun arrowsAreTappable() {
        show(PaneController.Phase.Live)
        rule.onNodeWithContentDescription("Вверх").performClick()
        rule.waitForIdle()
        assertEquals(TerminalKey.UP, keys.firstOrNull())
    }

    @Test fun keyRowSendsKeys() {
        show(PaneController.Phase.Live)
        rule.onNodeWithText("^C").performClick()
        rule.onNodeWithText("⇧Tab").performClick()
        rule.onNodeWithContentDescription("Enter").performClick()
        assertEquals(listOf(TerminalKey.CTRL_C, TerminalKey.SHIFT_TAB, TerminalKey.ENTER), keys)
    }

    @Test fun subtitleShowsHostAndPhase() {
        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                TerminalChrome("agdroid-test", PaneController.Phase.TakenBack, false, onTakeBack = {}, onKey = {}, onCtrl = {}, subtitle = "mac") { Box(it) }
            }
        }
        rule.onNodeWithText("ведёт мак").assertExists()
    }

    @Test fun arrowsFormInvertedT() {
        show(PaneController.Phase.Live)
        val up = rule.onNodeWithContentDescription("Вверх").fetchSemanticsNode().boundsInRoot
        val down = rule.onNodeWithContentDescription("Вниз").fetchSemanticsNode().boundsInRoot
        val left = rule.onNodeWithContentDescription("Влево").fetchSemanticsNode().boundsInRoot
        val right = rule.onNodeWithContentDescription("Вправо").fetchSemanticsNode().boundsInRoot
        // ↑ ровно над ↓, ← и → в одной строке с ↓ по бокам
        assertEquals(up.center.x, down.center.x, 1f)
        assertTrue(up.bottom <= down.top)
        assertEquals(left.center.y, down.center.y, 1f)
        assertEquals(right.center.y, down.center.y, 1f)
        assertTrue(left.right <= down.left && down.right <= right.left)
    }

    @Test fun staleCompletionAcrossPaneRecreationPreservesNewerDraftAndClearsMatchingOnce() {
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val composeDesc = ctx.getString(R.string.key_compose)
        val drafts = dev.agdroid.core.ComposeDrafts()
        var screen by mutableStateOf(1)
        val pending = mutableListOf<Triple<Long, Long, (dev.agdroid.core.ComposeDrafts.ClaimOutcome) -> Unit>>()
        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                androidx.compose.runtime.key(screen) {
                    val compose = androidx.compose.runtime.remember { ComposeState(drafts = drafts, pane = "P", session = "S") }
                    val shared by drafts.drafts.collectAsState()
                    androidx.compose.runtime.LaunchedEffect(shared["P"]) { compose.syncFromDrafts(shared["P"]) }
                    TerminalChrome(
                        "agdroid-test", PaneController.Phase.Live, false,
                        onTakeBack = {}, onKey = {}, onCtrl = {},
                        compose = compose, composeSends = true,
                        onComposeDelivered = { _, _, rev, claimId, done -> pending += Triple(rev, claimId, done) },
                    ) { Box(it.testTag("term")) }
                }
            }
        }
        // 1) Screen 1 submits draft A (rev 1) while callback is held, then Screen 1 disposes and Screen 2 mounts.
        rule.onNodeWithContentDescription(composeDesc).performClick()
        rule.onNodeWithTag("compose-field").performTextInput("draft A")
        rule.onNodeWithTag("compose-send").performClick()
        rule.waitForIdle()
        assertEquals(1, pending.size)
        val (revA, claimA, doneA) = pending.removeAt(0)

        screen = 2
        rule.waitForIdle()
        rule.onNodeWithContentDescription(composeDesc).performClick()
        // In-flight A is claimed across recreation: cannot resubmit A while in flight!
        rule.onNodeWithTag("compose-send").assertIsNotEnabled()
        rule.onNodeWithTag("compose-field").performTextInput(" + B")
        rule.waitForIdle()
        assertEquals("draft A + B", drafts.text("P"))

        // Late completion of A must NOT erase newer draft B!
        rule.runOnUiThread {
            drafts.settleClaim("P", revA, claimA, dev.agdroid.core.ComposeDrafts.ClaimOutcome.DELIVERED)
            doneA(dev.agdroid.core.ComposeDrafts.ClaimOutcome.DELIVERED)
        }
        rule.waitForIdle()
        assertEquals("draft A + B", drafts.text("P"))
        rule.onNodeWithTag("compose-field").assertTextEquals("draft A + B")

        // 2) Now Screen 2 submits "draft A + B", disposes to Screen 3 WITHOUT edits on Screen 3 -> settlement clears it ONCE!
        rule.onNodeWithTag("compose-send").performClick()
        rule.waitForIdle()
        assertEquals(1, pending.size)
        val (revB, claimB, doneB) = pending.removeAt(0)
        screen = 3
        rule.waitForIdle()
        assertEquals("draft A + B", drafts.text("P"))
        rule.runOnUiThread {
            drafts.settleClaim("P", revB, claimB, dev.agdroid.core.ComposeDrafts.ClaimOutcome.DELIVERED)
            doneB(dev.agdroid.core.ComposeDrafts.ClaimOutcome.DELIVERED)
        }
        rule.waitForIdle()
        assertEquals(null, drafts.text("P"))
        rule.onNodeWithTag("draft-dot", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test fun delayedCallbackFromDiscardedSubmitNeverUnlocksRetryClaimOnSameRevision() {
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val composeDesc = ctx.getString(R.string.key_compose)
        val drafts = dev.agdroid.core.ComposeDrafts()
        var screen by mutableStateOf(1)
        val pending = mutableListOf<Triple<Long, Long, (dev.agdroid.core.ComposeDrafts.ClaimOutcome) -> Unit>>()
        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                androidx.compose.runtime.key(screen) {
                    val compose = androidx.compose.runtime.remember { ComposeState(drafts = drafts, pane = "P", session = "S") }
                    val shared by drafts.drafts.collectAsState()
                    androidx.compose.runtime.LaunchedEffect(shared["P"]) { compose.syncFromDrafts(shared["P"]) }
                    TerminalChrome(
                        "agdroid-test", PaneController.Phase.Live, false,
                        onTakeBack = {}, onKey = {}, onCtrl = {},
                        compose = compose, composeSends = true,
                        onComposeDelivered = { _, _, rev, claimId, done -> pending += Triple(rev, claimId, done) },
                    ) { Box(it.testTag("term")) }
                }
            }
        }
        // 1) Screen 1 submits unchanged draft (claimA), writer settles DISCARDED in drafts, Main callback is HELD.
        rule.onNodeWithContentDescription(composeDesc).performClick()
        rule.onNodeWithTag("compose-field").performTextInput("unchanged")
        rule.onNodeWithTag("compose-send").performClick()
        rule.waitForIdle()
        val (rev, claimA, doneA) = pending.removeAt(0)
        assertTrue(drafts.settleClaim("P", rev, claimA, dev.agdroid.core.ComposeDrafts.ClaimOutcome.DISCARDED))

        // 2) Recreate editor and retry unchanged draft -> acquires claimB on the EXACT SAME revision!
        screen = 2
        rule.waitForIdle()
        rule.onNodeWithContentDescription(composeDesc).performClick()
        rule.onNodeWithTag("compose-send").performClick()
        rule.waitForIdle()
        assertEquals(1, pending.size)
        val (revB, claimB, _) = pending.removeAt(0)
        assertEquals(rev, revB)
        assertTrue(claimB > claimA)
        rule.onNodeWithTag("compose-send").assertIsNotEnabled()

        // 3) Deliver A's delayed Main callback -> MUST NOT unlock B's claim or allow a 3rd submit!
        rule.runOnUiThread { doneA(dev.agdroid.core.ComposeDrafts.ClaimOutcome.DISCARDED) }
        rule.waitForIdle()
        assertEquals(claimB, drafts.draft("P")!!.claimId)
        rule.onNodeWithTag("compose-send").assertIsNotEnabled()
        assertEquals(null, drafts.claim("P", rev))
        assertEquals(0, pending.size)
    }
}
