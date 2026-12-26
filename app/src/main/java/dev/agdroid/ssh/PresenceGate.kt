package dev.agdroid.ssh

import dev.agdroid.R
import dev.agdroid.core.HasUiText
import dev.agdroid.core.UiText
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Запрос подтверждения личности для ключа телефона (iOS Keys/PresenceGate.swift). Один запрос на все подключения,
 * что ждут его одновременно, и тишина после отказа, пока пользователь не вернётся в приложение ([reset]): иначе
 * каждый повтор потока снова открывал бы окно.
 *
 * Пять минут ответа держит и Keystore, но ему засчитывается любая разблокировка экрана. iPhone всегда спрашивает
 * своим окном, поэтому подключение из приложения смотрит на [fresh] — ответ, данный здесь, а не разблокировку.
 */
class PresenceGate(private val waitMs: Long = 180_000, private val now: () -> Long = { System.nanoTime() / 1_000_000 }) {
    /** Показывает запрос и отвечает через done один раз; false — показать негде (приложение не на экране). */
    @Volatile var asker: ((done: (Boolean) -> Unit) -> Boolean)? = null

    private class Attempt {
        private val lock = Any()
        private var finished = false
        @Volatile var ok = false
        private val waiters = ArrayList<() -> Unit>(2)

        fun addWaiter(cb: () -> Unit): () -> Unit {
            val runNow = synchronized(lock) {
                if (finished) true else { waiters += cb; false }
            }
            if (runNow) cb()
            return { synchronized(lock) { waiters.remove(cb) } }
        }

        fun complete(result: Boolean) {
            val toRun = synchronized(lock) {
                if (finished) return
                finished = true
                ok = result
                waiters.toList().also { waiters.clear() }
            }
            toRun.forEach { it() }
        }
    }

    private var pending: Attempt? = null
    private var declined = false
    @Volatile private var grantedAt: Long? = null

    /** Подтверждали в приложении меньше [LIFETIME_MS] назад (iOS PresenceGate.lifetime). */
    fun fresh(): Boolean = grantedAt?.let { now() - it < LIFETIME_MS } == true

    @Synchronized
    private fun attempt(): Attempt? {
        pending?.let { return it }
        if (declined) return null
        val ask = asker ?: return null
        val a = Attempt()
        pending = a
        if (!runCatching { ask { ok -> finish(a, ok) } }.getOrDefault(false)) {
            if (pending === a) pending = null
            return null
        }
        return a
    }

    @Synchronized
    private fun finish(a: Attempt, ok: Boolean) {
        if (pending === a) {
            pending = null
            if (!ok) declined = true
        }
        if (ok) grantedAt = now()
        a.complete(ok)
    }

    /**
     * Ждёт ответа; false — отказались, спросить негде, ответа нет за [waitMs] или отозвана ручка [abort].
     * Отзыв [abort] будит только текущего ожидающего, не отменяя общий запрос для остальных слитых ожидающих.
     */
    fun await(abort: AbortHandle? = null): Boolean {
        if (abort?.isAborted == true) return false
        val a = attempt() ?: return false
        val waiterLatch = CountDownLatch(1)
        val woke = AtomicBoolean(false)
        val wake: () -> Unit = { if (woke.compareAndSet(false, true)) waiterLatch.countDown() }
        val unregAttempt = a.addWaiter(wake)
        val unregAbort = abort?.onAbort(wake)
        try {
            val signaled = try {
                waiterLatch.await(waitMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
            if (abort?.isAborted == true) return false
            if (!signaled) {
                finish(a, false)
                return false
            }
            return a.ok
        } finally {
            unregAbort?.invoke()
            unregAttempt()
        }
    }

    /** Не спрашивать, пока пользователь не вернётся в приложение: ответ уже был, а ключ не подписал. */
    @Synchronized
    fun quiet() { declined = true }

    /** Пользователь снова в приложении: после отказа можно спросить ещё раз. */
    @Synchronized
    fun reset() { declined = false }

    companion object {
        const val LIFETIME_MS = 300_000L
    }
}

/**
 * Ключ не подписал без подтверждения личности; [invalidated] — Android сделал ключ недействительным насовсем;
 * [refused] — подтвердили, а Keystore всё равно не подписал.
 */
class PresenceNeeded(val invalidated: Boolean = false, val refused: Boolean = false) : IOException("presence needed"), HasUiText {
    override val text: UiText get() = UiText.of(when {
        invalidated -> R.string.presence_key_invalidated
        refused -> R.string.presence_refused
        else -> R.string.presence_needed
    })
}
