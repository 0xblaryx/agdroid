package dev.agdroid.core

/**
 * «Отправить» панели «Текст»: вставка, затем Enter отдельной записью через [GAP_MS] (iOS `PaneSession.send`, #1291).
 * Некоторые TUI читают Enter в пределах ~120 мс после потока символов как перевод строки, а не отправку.
 * [drop] отменяет ещё не ушедший Enter: ввод закрылся (мак забрал панель, связь оборвалась) — он ушёл бы не туда.
 *
 * [later] откладывает действие и возвращает его отмену: в приложении — корутина, в тестах — ручные часы.
 */
class ComposeSend(
    /** false — вставка отклонена, ничего не ушло: Enter за ней не нужен. */
    private val paste: (String) -> Boolean,
    private val enter: () -> Unit,
    private val later: (delayMs: Long, action: () -> Unit) -> () -> Unit,
) {
    private var pending: (() -> Unit)? = null

    val sending get() = pending != null

    /** false — вставку отклонили или предыдущий Enter ещё не ушёл: второй вставки до него не будет. */
    fun send(text: String): Boolean {
        if (pending != null) return false
        if (!paste(text)) return false
        pending = later(GAP_MS) {
            pending = null
            enter()
        }
        return true
    }

    fun drop() {
        pending?.invoke()
        pending = null
    }

    companion object {
        const val GAP_MS = 300L
    }
}
