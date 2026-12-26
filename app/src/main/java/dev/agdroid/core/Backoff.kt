package dev.agdroid.core

/** Пауза после [failures]-й неудачи подряд (agterm `RemoteRetryBackoff`): 1, 2, 4… до 30 с. */
object Backoff {
    /**
     * [late] — после восьми неудач до 5 минут: мак, уснувший на ночь, незачем будить каждые полминуты. Только для фона:
     * на экране человек ждёт связи, а возврат в приложение и появление сети будят поток сразу.
     */
    fun ms(failures: Int, late: Boolean = false): Long =
        (1000L shl (failures - 1).coerceIn(0, 9)).coerceAtMost(if (late && failures > 8) 300_000 else 30_000)
}
