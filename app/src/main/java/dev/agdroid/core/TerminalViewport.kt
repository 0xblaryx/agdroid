package dev.agdroid.core

/**
 * Pure geometry for the terminal screen's IME and Compose panel viewport (iOS `TerminalView.swift` / `PaneView.swift`).
 *
 * The terminal itself always measures at `containerHeight - keyBarHeight` so IME animation, show/hide, and Compose
 * docking never resize the PTY or trigger a redraw replay; only real container bounds changes (rotation, split-screen)
 * change [TerminalViewportLayout.terminalHeight].
 */
object TerminalViewport {

    /** Unconsumed IME height above any bottom system-bar inset already consumed by ancestors. */
    fun imeDelta(imeBottomPx: Int, consumedBottomPx: Int): Int =
        (imeBottomPx.coerceAtLeast(0) - consumedBottomPx.coerceAtLeast(0)).coerceAtLeast(0)

    /**
     * Computes placements and the bottom cover overlapping the terminal, in pixels within the terminal+keybar box.
     *
     * @param containerHeight height of the box holding the terminal and key bar (already excluding top bar / nav bar).
     * @param keyBarHeight measured height of the key bar.
     * @param imeBottomInset unconsumed IME height from [imeDelta].
     * @param composeOpen whether the Compose panel is open over the terminal.
     * @param composeAtBottom whether the Compose panel is docked at the bottom rather than the top.
     * @param composeHeight measured outer height of the Compose panel including its padding, or 0 before first measure.
     */
    fun layout(
        containerHeight: Int,
        keyBarHeight: Int,
        imeBottomInset: Int,
        composeOpen: Boolean,
        composeAtBottom: Boolean,
        composeHeight: Int,
    ): TerminalViewportLayout {
        val h = containerHeight.coerceAtLeast(0)
        val k = keyBarHeight.coerceIn(0, h)
        val ime = imeBottomInset.coerceAtLeast(0)
        val terminalHeight = (h - k).coerceAtLeast(0)
        val composeRoomHeight = (h - ime).coerceAtLeast(0)
        val keyBarTop = (h - ime - k).coerceAtLeast(0)
        // Non-expanded overlays (pages and bottom HUD) stay above the raised key bar / IME without shrinking the PTY.
        val overlayHeight = keyBarTop
        // Top-docked Compose clears at least keyBarHeight (iOS PaneView.swift:42) and grows with multiline composeHeight
        // up to composeRoomHeight; when the editor fills all room above the IME, bottomCover reaches terminalHeight.
        val terminalTopOffset = if (composeOpen && !composeAtBottom) {
            maxOf(k, composeHeight.coerceAtLeast(0)).coerceAtMost(maxOf(k, composeRoomHeight))
        } else 0
        val terminalBottom = terminalTopOffset + terminalHeight
        val imeTop = (h - ime).coerceAtLeast(0)

        val coverTop = when {
            !composeOpen -> minOf(imeTop, keyBarTop)
            composeAtBottom -> {
                val panelTop = if (composeHeight > 0) (composeRoomHeight - composeHeight).coerceAtLeast(0) else keyBarTop
                minOf(imeTop, panelTop)
            }
            else -> imeTop
        }
        val bottomCover = (terminalBottom - coverTop).coerceIn(0, terminalHeight)
        return TerminalViewportLayout(
            terminalHeight = terminalHeight,
            terminalTopOffset = terminalTopOffset,
            keyBarTop = keyBarTop,
            composeRoomHeight = composeRoomHeight,
            overlayHeight = overlayHeight,
            bottomCover = bottomCover,
        )
    }
}

data class TerminalViewportLayout(
    val terminalHeight: Int,
    val terminalTopOffset: Int,
    val keyBarTop: Int,
    val composeRoomHeight: Int,
    val overlayHeight: Int,
    val bottomCover: Int,
)
