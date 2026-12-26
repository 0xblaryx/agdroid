package dev.agdroid.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Правила бокового свайпа поверх покрывающей страницы и доступности ввода/команд (iOS PageLayer.swift, PaneView.swift). */
class PageSwipeAndEligibilityTest {
    @Test fun interiorRightDragPrefersPreviousSiblingThenHistoryBack() {
        val both = PageSwipe.Capabilities(canSwitchPrev = true, canGoBack = true)
        assertEquals(PageSwipe.Action.SWITCH_PREV, PageSwipe.actionFor(dx = 40f, dy = 5f, downX = 120f, width = 400f, capabilities = both))

        val historyOnly = PageSwipe.Capabilities(canSwitchPrev = false, canGoBack = true)
        assertEquals(PageSwipe.Action.HISTORY_BACK, PageSwipe.actionFor(dx = 40f, dy = 5f, downX = 120f, width = 400f, capabilities = historyOnly))

        val neither = PageSwipe.Capabilities(canSwitchNext = true, canGoForward = true)
        assertNull(PageSwipe.actionFor(dx = 40f, dy = 5f, downX = 120f, width = 400f, capabilities = neither))
    }

    @Test fun interiorLeftDragPrefersNextSiblingThenHistoryForward() {
        val both = PageSwipe.Capabilities(canSwitchNext = true, canGoForward = true)
        assertEquals(PageSwipe.Action.SWITCH_NEXT, PageSwipe.actionFor(dx = -40f, dy = 4f, downX = 280f, width = 400f, capabilities = both))

        val historyOnly = PageSwipe.Capabilities(canSwitchNext = false, canGoForward = true)
        assertEquals(PageSwipe.Action.HISTORY_FORWARD, PageSwipe.actionFor(dx = -40f, dy = 4f, downX = 280f, width = 400f, capabilities = historyOnly))

        val neither = PageSwipe.Capabilities(canSwitchPrev = true, canGoBack = true)
        assertNull(PageSwipe.actionFor(dx = -40f, dy = 4f, downX = 280f, width = 400f, capabilities = neither))
    }

    @Test fun systemBackEdgeZonesExcludeLeftAndRightEdges() {
        val caps = PageSwipe.Capabilities(canSwitchPrev = true, canSwitchNext = true, canGoBack = true, canGoForward = true)
        // По умолчанию минимальная краевая зона 20 dp с обеих сторон
        assertFalse(PageSwipe.isInterior(downX = 19.9f, width = 400f))
        assertFalse(PageSwipe.isInterior(downX = 380.1f, width = 400f))
        assertTrue(PageSwipe.isInterior(downX = 20f, width = 400f))
        assertTrue(PageSwipe.isInterior(downX = 380f, width = 400f))

        assertNull(PageSwipe.actionFor(dx = 60f, dy = 0f, downX = 12f, width = 400f, capabilities = caps))
        assertNull(PageSwipe.actionFor(dx = -60f, dy = 0f, downX = 390f, width = 400f, capabilities = caps))

        // Системные отступы жестов Android шире 20 dp (например 32 dp)
        assertNull(PageSwipe.actionFor(dx = 60f, dy = 0f, downX = 28f, width = 400f, capabilities = caps, leftEdge = 32f, rightEdge = 32f))
        assertNull(PageSwipe.actionFor(dx = -60f, dy = 0f, downX = 372f, width = 400f, capabilities = caps, leftEdge = 32f, rightEdge = 32f))
        assertEquals(
            PageSwipe.Action.SWITCH_PREV,
            PageSwipe.actionFor(dx = 60f, dy = 0f, downX = 33f, width = 400f, capabilities = caps, leftEdge = 32f, rightEdge = 32f),
        )
    }

    @Test fun yieldsToVerticalDiagonalAndDirectionalHorizontalScroll() {
        val caps = PageSwipe.Capabilities(canSwitchPrev = true, canSwitchNext = true, canGoBack = true, canGoForward = true)
        // Вертикальный и диагональный жест (|dx| <= 2 * |dy|) не перехватываются
        assertNull(PageSwipe.actionFor(dx = 10f, dy = 40f, downX = 200f, width = 400f, capabilities = caps))
        assertNull(PageSwipe.actionFor(dx = 40f, dy = 20f, downX = 200f, width = 400f, capabilities = caps))
        assertNull(PageSwipe.actionFor(dx = -30f, dy = 20f, downX = 200f, width = 400f, capabilities = caps))

        // Затронутый элемент (WebView или вложенный <pre>/<table>) может прокрутиться в эту сторону — уступаем
        assertNull(PageSwipe.actionFor(dx = -50f, dy = 0f, downX = 200f, width = 400f, capabilities = caps, canScrollInDirection = true))
        assertNull(PageSwipe.actionFor(dx = 50f, dy = 0f, downX = 200f, width = 400f, capabilities = caps, canScrollInDirection = true))
    }

    @Test fun resolveCommitsOnHalfWidthOrFlickAndIgnoresReversal() {
        assertEquals(PageSwipe.Action.SWITCH_PREV, PageSwipe.resolve(PageSwipe.Action.SWITCH_PREV, movedDp = 200f, flickDp = 0f, widthDp = 400f))
        assertEquals(PageSwipe.Action.SWITCH_NEXT, PageSwipe.resolve(PageSwipe.Action.SWITCH_NEXT, movedDp = -200f, flickDp = 0f, widthDp = 400f))
        // Короткий медленный сдвиг остаётся, быстрый смах >= 60 dp и >= 800 dp/s срабатывает
        assertNull(PageSwipe.resolve(PageSwipe.Action.HISTORY_BACK, movedDp = 80f, flickDp = 200f, widthDp = 400f))
        assertEquals(PageSwipe.Action.HISTORY_BACK, PageSwipe.resolve(PageSwipe.Action.HISTORY_BACK, movedDp = 60f, flickDp = 800f, widthDp = 400f))
        assertEquals(PageSwipe.Action.HISTORY_FORWARD, PageSwipe.resolve(PageSwipe.Action.HISTORY_FORWARD, movedDp = -60f, flickDp = -850f, widthDp = 400f))
        // Откат назад в противоположную сторону отменяет жест
        assertNull(PageSwipe.resolve(PageSwipe.Action.SWITCH_PREV, movedDp = -250f, flickDp = -1200f, widthDp = 400f))
        assertNull(PageSwipe.resolve(PageSwipe.Action.HISTORY_BACK, movedDp = 80f, flickDp = -1200f, widthDp = 400f))
    }

    @Test fun eligibilityRulesRespectFreshnessComposeAskAndVisibleVsHiddenPages() {
        assertTrue(PaneEligibility.terminalInput(live = true, presenceOk = true, askOpen = false, visiblePageCovering = false, composeOpen = false))
        assertFalse(PaneEligibility.terminalInput(live = false))
        assertFalse(PaneEligibility.terminalInput(live = true, presenceOk = false))
        assertFalse(PaneEligibility.terminalInput(live = true, askOpen = true))
        assertFalse(PaneEligibility.terminalInput(live = true, visiblePageCovering = true))
        assertFalse(PaneEligibility.terminalInput(live = true, composeOpen = true))

        // Панель «Текст» сама открыта — composeSubmit разрешает отправку, пока нет вопроса, видимой страницы и потери лида
        assertTrue(PaneEligibility.composeSubmit(live = true, presenceOk = true, askOpen = false, visiblePageCovering = false))
        assertFalse(PaneEligibility.composeSubmit(live = true, visiblePageCovering = true))
        assertFalse(PaneEligibility.composeSubmit(live = true, askOpen = true))

        // Свои команды требуют свежий каталог целевого окна, открытый ввод и отсутствие видимой страницы / compose
        assertTrue(PaneEligibility.customCommands(live = true, presenceOk = true, windowFresh = true, askOpen = false, visiblePageCovering = false, composeOpen = false))
        assertFalse(PaneEligibility.customCommands(live = true, windowFresh = false))
        assertFalse(PaneEligibility.customCommands(live = true, visiblePageCovering = true))
        assertFalse(PaneEligibility.customCommands(live = true, composeOpen = true))
        assertFalse(PaneEligibility.customCommands(live = true, askOpen = true))
        assertFalse(PaneEligibility.customCommands(live = false, windowFresh = true))

        // Ввод страницы открыт, только пока телефон ведёт и сверху нет вопроса
        assertTrue(PaneEligibility.pageInput(live = true, askOpen = false))
        assertFalse(PaneEligibility.pageInput(live = false, askOpen = false))
        assertFalse(PaneEligibility.pageInput(live = true, askOpen = true))
    }
}
