package dev.agdroid.core

/**
 * «Отправить» панели «Текст»: вставка, затем Enter отдельной записью через [GAP_MS] (iOS `PaneSession.send`, #1291).
 * Некоторые TUI читают Enter в пределах ~120 мс после потока символов как перевод строки, а не отправку.
 * [drop] отменяет ещё не ушедший Enter: ввод закрылся (мак забрал панель, связь оборвалась) — он ушёл бы не туда.
 *
 * [later] откладывает действие и возвращает его отмену: в приложении — корутина, в тестах — ручные часы.
 */
class ComposeSend(
    private val paste: (String) -> Unit,
    private val enter: () -> Unit,
    private val later: (delayMs: Long, action: () -> Unit) -> () -> Unit,
) {
    private var pending: (() -> Unit)? = null
    private var inFlight = false
    private var sendEpoch = 0L

    val sending get() = pending != null || inFlight

    /** false — предыдущий Enter ещё не ушёл: второй вставки до него не будет. */
    fun send(text: String): Boolean {
        if (pending != null || inFlight) return false
        paste(text)
        pending = later(GAP_MS) {
            pending = null
            enter()
        }
        return true
    }

    /**
     * Completion-driven send: separates confirmed paste delivery from follow-up Return eligibility.
     * - [done] receives `true` whenever [pasteAsync] confirms the paste was flushed to the host (even if [drop]
     *   occurred before Main ran, so already-delivered text is cleared once and not accidentally duplicated).
     * - Delayed [enterAction] is armed ONLY if [pasteAsync] succeeded AND [drop] did not advance [sendEpoch].
     */
    fun sendDelivered(
        pasteAsync: (onSettled: (Boolean) -> Unit) -> Unit,
        enterAction: () -> Unit = enter,
        done: (Boolean) -> Unit = {},
    ) {
        if (pending != null || inFlight) {
            done(false)
            return
        }
        inFlight = true
        val epoch = sendEpoch
        pasteAsync { delivered ->
            if (epoch == sendEpoch) inFlight = false
            if (delivered && epoch == sendEpoch) {
                pending = later(GAP_MS) {
                    pending = null
                    enterAction()
                }
            }
            done(delivered)
        }
    }

    fun drop() {
        sendEpoch++
        inFlight = false
        pending?.invoke()
        pending = null
    }

    companion object {
        const val GAP_MS = 300L
    }
}
