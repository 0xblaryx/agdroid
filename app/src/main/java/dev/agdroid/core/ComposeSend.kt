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
    private var token = 0
    private var armedEpoch = -1

    val sending @Synchronized get() = pending != null

    /** false — предыдущий Enter ещё не ушёл: второй вставки до него не будет. */
    @Synchronized
    fun send(text: String, epoch: Int = 0): Boolean {
        if (pending != null) return false
        val mine = ++token
        armedEpoch = epoch
        paste(text)
        pending = later(gapMs) {
            val fire = synchronized(this) {
                if (token != mine || pending == null) false else { pending = null; armedEpoch = -1; true }
            }
            if (fire) enter()
        }
        return true
    }

    /** Атомарно сбрасывает отложенный Enter только если он поставлен при эпохе `< invalidatedEpoch`. */
    @Synchronized
    fun dropBefore(invalidatedEpoch: Int) {
        if (pending != null && armedEpoch < invalidatedEpoch) {
            drop()
        }
    }

    @Synchronized
    fun drop() {
        token++
        armedEpoch = -1
        val cancel = pending
        pending = null
        cancel?.invoke()
    }

    companion object {
        const val GAP_MS = 300L
        /** Интервал задержки Enter; тесты на медленных эмуляторах могут расширить окно, чтобы гарантированно успеть до срабатывания. */
        @Volatile var gapMs: Long = GAP_MS
    }
}
