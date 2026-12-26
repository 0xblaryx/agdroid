package dev.agdroid.core

import org.junit.Assert.assertEquals
import org.junit.Test

class TerminalViewportTest {

    @Test fun imeDeltaSubtractsConsumedInsetsOnce() {
        assertEquals(0, TerminalViewport.imeDelta(imeBottomPx = 0, consumedBottomPx = 0))
        assertEquals(0, TerminalViewport.imeDelta(imeBottomPx = 0, consumedBottomPx = 100))
        assertEquals(0, TerminalViewport.imeDelta(imeBottomPx = 80, consumedBottomPx = 100))
        assertEquals(800, TerminalViewport.imeDelta(imeBottomPx = 900, consumedBottomPx = 100))
        assertEquals(900, TerminalViewport.imeDelta(imeBottomPx = 900, consumedBottomPx = 0))
    }

    @Test fun terminalHeightStaysConstantAcrossImeAndComposeStates() {
        val h = 2000
        val k = 300
        val expectedTerminalHeight = h - k
        for (ime in listOf(0, 120, 300, 750, 1200, 2100)) {
            for (open in listOf(false, true)) {
                for (atBottom in listOf(false, true)) {
                    for (panel in listOf(0, 180, 420)) {
                        val vp = TerminalViewport.layout(h, k, ime, open, atBottom, panel)
                        assertEquals("ime=$ime open=$open bottom=$atBottom panel=$panel", expectedTerminalHeight, vp.terminalHeight)
                    }
                }
            }
        }
    }

    @Test fun keyBarOverlayAndBottomCoverTrackImeAboveTerminal() {
        val closed = TerminalViewport.layout(
            containerHeight = 2000, keyBarHeight = 300, imeBottomInset = 0,
            composeOpen = false, composeAtBottom = false, composeHeight = 0,
        )
        assertEquals(1700, closed.terminalHeight)
        assertEquals(0, closed.terminalTopOffset)
        assertEquals(1700, closed.keyBarTop)
        assertEquals(1700, closed.overlayHeight)
        assertEquals(0, closed.bottomCover)

        val open = TerminalViewport.layout(
            containerHeight = 2000, keyBarHeight = 300, imeBottomInset = 800,
            composeOpen = false, composeAtBottom = false, composeHeight = 0,
        )
        assertEquals(1700, open.terminalHeight)
        assertEquals(0, open.terminalTopOffset)
        assertEquals(900, open.keyBarTop)
        assertEquals(900, open.overlayHeight)
        assertEquals(800, open.bottomCover)

        // IME larger than container clamps key bar and overlay to 0 and cover to terminal height.
        val huge = TerminalViewport.layout(
            containerHeight = 1000, keyBarHeight = 300, imeBottomInset = 1200,
            composeOpen = false, composeAtBottom = false, composeHeight = 0,
        )
        assertEquals(700, huge.terminalHeight)
        assertEquals(0, huge.keyBarTop)
        assertEquals(0, huge.overlayHeight)
        assertEquals(700, huge.bottomCover)
    }

    @Test fun composeAtBottomUsesLargerCoverOfImeAndPanel() {
        // IME closed, panel shorter than hidden key bar -> no overlap on terminal.
        val shortNoIme = TerminalViewport.layout(
            containerHeight = 2000, keyBarHeight = 300, imeBottomInset = 0,
            composeOpen = true, composeAtBottom = true, composeHeight = 220,
        )
        assertEquals(0, shortNoIme.bottomCover)
        assertEquals(0, shortNoIme.terminalTopOffset)

        // IME closed, panel taller than key bar -> covers only the excess above key bar slot.
        val tallNoIme = TerminalViewport.layout(
            containerHeight = 2000, keyBarHeight = 300, imeBottomInset = 0,
            composeOpen = true, composeAtBottom = true, composeHeight = 420,
        )
        assertEquals(120, tallNoIme.bottomCover)
        assertEquals(2000, tallNoIme.composeRoomHeight)

        // IME open, panel taller than key bar -> covers IME + panel excess.
        val tallWithIme = TerminalViewport.layout(
            containerHeight = 2000, keyBarHeight = 300, imeBottomInset = 800,
            composeOpen = true, composeAtBottom = true, composeHeight = 420,
        )
        assertEquals(920, tallWithIme.bottomCover)
        assertEquals(1200, tallWithIme.composeRoomHeight)

        // IME open, panel shorter than key bar -> hidden key bar space is reclaimed above panel.
        val shortWithIme = TerminalViewport.layout(
            containerHeight = 2000, keyBarHeight = 300, imeBottomInset = 800,
            composeOpen = true, composeAtBottom = true, composeHeight = 200,
        )
        assertEquals(700, shortWithIme.bottomCover)

        // Before first panel measure (composeHeight == 0), falls back safely to key bar + IME cover.
        val unmeasured = TerminalViewport.layout(
            containerHeight = 2000, keyBarHeight = 300, imeBottomInset = 800,
            composeOpen = true, composeAtBottom = true, composeHeight = 0,
        )
        assertEquals(800, unmeasured.bottomCover)
    }

    @Test fun composeAtTopKeepsPromptClearanceIndependentlyOfIme() {
        val noIme = TerminalViewport.layout(
            containerHeight = 2000, keyBarHeight = 300, imeBottomInset = 0,
            composeOpen = true, composeAtBottom = false, composeHeight = 280,
        )
        assertEquals(300, noIme.terminalTopOffset)
        assertEquals(0, noIme.bottomCover)

        val partialIme = TerminalViewport.layout(
            containerHeight = 2000, keyBarHeight = 300, imeBottomInset = 150,
            composeOpen = true, composeAtBottom = false, composeHeight = 280,
        )
        assertEquals(300, partialIme.terminalTopOffset)
        assertEquals(150, partialIme.bottomCover)

        val fullIme = TerminalViewport.layout(
            containerHeight = 2000, keyBarHeight = 300, imeBottomInset = 800,
            composeOpen = true, composeAtBottom = false, composeHeight = 280,
        )
        // Row 1 keeps full keyBarHeight top clearance while bottom prompt accounts for the full IME cover.
        assertEquals(300, fullIme.terminalTopOffset)
        assertEquals(800, fullIme.bottomCover)

        // Growing multiline top-docked Compose taller than keyBarHeight pushes row 1 further down below the panel.
        val multiline = TerminalViewport.layout(
            containerHeight = 2000, keyBarHeight = 300, imeBottomInset = 800,
            composeOpen = true, composeAtBottom = false, composeHeight = 520,
        )
        assertEquals(1700, multiline.terminalHeight)
        assertEquals(520, multiline.terminalTopOffset)
        assertEquals(1020, multiline.bottomCover)

        // When container room above IME is tiny, top offset caps safely at composeRoomHeight (or keyBarHeight).
        val cramped = TerminalViewport.layout(
            containerHeight = 1000, keyBarHeight = 300, imeBottomInset = 650,
            composeOpen = true, composeAtBottom = false, composeHeight = 520,
        )
        assertEquals(700, cramped.terminalHeight)
        assertEquals(350, cramped.terminalTopOffset)
        assertEquals(700, cramped.bottomCover)
    }

    @Test fun realContainerBoundsChangeUpdatesTerminalHeight() {
        val portrait = TerminalViewport.layout(
            containerHeight = 2000, keyBarHeight = 300, imeBottomInset = 800,
            composeOpen = false, composeAtBottom = false, composeHeight = 0,
        )
        val landscape = TerminalViewport.layout(
            containerHeight = 900, keyBarHeight = 300, imeBottomInset = 450,
            composeOpen = false, composeAtBottom = false, composeHeight = 0,
        )
        assertEquals(1700, portrait.terminalHeight)
        assertEquals(600, landscape.terminalHeight)
        assertEquals(150, landscape.overlayHeight)
        assertEquals(450, landscape.bottomCover)
    }
}
