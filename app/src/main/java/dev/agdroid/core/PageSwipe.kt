package dev.agdroid.core

import kotlin.math.abs

/**
 * Боковой свайп поверх покрывающей страницы панели (iOS `ios/App/Pages/PageLayer.swift` `PageSwipe` и
 * `ios/App/Terminal/TerminalView.swift` `PaneSwipe`): внутренний жест вправо/влево (вне системных краевых зон Back
 * Android) сначала переключает соседнюю половину разделения, а если её нет — листает историю WebView.
 * Размеры в dp, скорости в dp/s.
 */
object PageSwipe {
    /** Минимальный отступ от краёв экрана, чтобы не перехватывать системный жест «Назад» (iOS `PageSwipe.edge = 20`). */
    const val MIN_EDGE_DP = 20f
    const val MIN_PULL_DP = 60f
    const val MIN_FLICK_DP = 800f

    enum class Action { SWITCH_PREV, SWITCH_NEXT, HISTORY_BACK, HISTORY_FORWARD }

    data class Capabilities(
        val canSwitchPrev: Boolean = false,
        val canSwitchNext: Boolean = false,
        val canGoBack: Boolean = false,
        val canGoForward: Boolean = false,
    ) {
        val any: Boolean get() = canSwitchPrev || canSwitchNext || canGoBack || canGoForward
    }

    /** Точка начала жеста вне краевых зон системного «Назад» слева и справа. */
    fun isInterior(downX: Float, width: Float, leftEdge: Float = MIN_EDGE_DP, rightEdge: Float = MIN_EDGE_DP): Boolean {
        val left = maxOf(MIN_EDGE_DP, leftEdge)
        val right = maxOf(MIN_EDGE_DP, rightEdge)
        return width > left + right && downX >= left && downX <= width - right
    }

    /** Явно горизонтальный старт жеста, как `PaneSwipe.starts`: |dx| > 2 * |dy|. */
    fun starts(dx: Float, dy: Float): Boolean = abs(dx) > 2f * abs(dy)

    /**
     * Выбор действия для внутреннего горизонтального свайпа (`dx > 0` — вправо, `dx < 0` — влево).
     * Уступает, если касание попало в краевую зону, жест не горизонтальный или элемент страницы прокручивается в эту сторону.
     */
    fun actionFor(
        dx: Float,
        dy: Float,
        downX: Float,
        width: Float,
        capabilities: Capabilities,
        canScrollInDirection: Boolean = false,
        leftEdge: Float = MIN_EDGE_DP,
        rightEdge: Float = MIN_EDGE_DP,
    ): Action? {
        if (dx == 0f) return null
        if (!isInterior(downX, width, leftEdge, rightEdge)) return null
        if (!starts(dx, dy)) return null
        if (canScrollInDirection) return null
        return if (dx > 0f) {
            when {
                capabilities.canSwitchPrev -> Action.SWITCH_PREV
                capabilities.canGoBack -> Action.HISTORY_BACK
                else -> null
            }
        } else {
            when {
                capabilities.canSwitchNext -> Action.SWITCH_NEXT
                capabilities.canGoForward -> Action.HISTORY_FORWARD
                else -> null
            }
        }
    }

    /** Ограничивает сдвиг направлением выбранного действия (откат пальца назад обнуляет сдвиг). */
    fun clampPull(moved: Float, action: Action): Float = when (action) {
        Action.SWITCH_PREV, Action.HISTORY_BACK -> maxOf(0f, moved)
        Action.SWITCH_NEXT, Action.HISTORY_FORWARD -> minOf(0f, moved)
    }

    /** Достаточен ли сдвиг или быстрый смах в ту же сторону для срабатывания при отпускании. */
    fun commits(pullDp: Float, flickDp: Float, widthDp: Float): Boolean {
        if (pullDp == 0f || widthDp <= 0f) return false
        val far = abs(pullDp) * 2f >= widthDp
        val flung = abs(pullDp) >= MIN_PULL_DP && flickDp * pullDp > 0f && abs(flickDp) >= MIN_FLICK_DP
        return far || flung
    }

    /** Итоговое действие при отпускании пальца; null, если жест не дошёл до порога. */
    fun resolve(action: Action, movedDp: Float, flickDp: Float, widthDp: Float): Action? {
        val pulled = clampPull(movedDp, action)
        return action.takeIf { commits(pulled, flickDp, widthDp) }
    }
}
