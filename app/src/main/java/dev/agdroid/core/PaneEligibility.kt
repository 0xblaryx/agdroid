package dev.agdroid.core

/**
 * Правила доступности ввода в терминал, панели «Текст», страниц и команд мака
 * (iOS `ios/App/Terminal/PaneSession.swift` `typable`/`pageInput`, `ios/App/Views/PaneView.swift` `commandsUsable`).
 * Скрытые страницы не считаются перекрывающими терминал (`visiblePageCovering` — только видимые).
 */
object PaneEligibility {
    fun terminalInput(
        live: Boolean,
        presenceOk: Boolean = true,
        askOpen: Boolean = false,
        visiblePageCovering: Boolean = false,
        composeOpen: Boolean = false,
    ): Boolean = live && presenceOk && !askOpen && !visiblePageCovering && !composeOpen

    fun composeSubmit(
        live: Boolean,
        presenceOk: Boolean = true,
        askOpen: Boolean = false,
        visiblePageCovering: Boolean = false,
    ): Boolean = live && presenceOk && !askOpen && !visiblePageCovering

    fun customCommands(
        live: Boolean,
        presenceOk: Boolean = true,
        windowFresh: Boolean = true,
        askOpen: Boolean = false,
        visiblePageCovering: Boolean = false,
        composeOpen: Boolean = false,
    ): Boolean = terminalInput(live, presenceOk, askOpen, visiblePageCovering, composeOpen) && windowFresh

    fun pageInput(live: Boolean, askOpen: Boolean): Boolean = live && !askOpen
}
