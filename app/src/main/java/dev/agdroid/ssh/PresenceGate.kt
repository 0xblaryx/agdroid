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
 * Отмена одного ожидающего (через [AbortHandle]) учитывается логически сразу после [AbortHandle.markAborted]
 * (до фонового teardown): запуск окна и публикация результата проверяют наличие хотя бы одного живого ожидающего,
 * а нативное окно закрывается, только когда у этой попытки не остаётся живых ожидающих.
 */
class PresenceGate(private val waitMs: Long = 180_000, private val now: () -> Long = { System.nanoTime() / 1_000_000 }) {
    /** Простой коллбэк для тестов: показывает запрос и отвечает через done один раз. */
    @Volatile var asker: ((done: (Boolean) -> Unit) -> Boolean)? = null

    /**
     * Продакшн-коллбэк с привязкой к [attemptId] и проверкой актуальности [isActive] прямо на Main перед показом;
     * возвращает функцию отмены именно этого системного диалога или null, если показать нельзя.
     */
    @Volatile var scopedAsker: ((attemptId: Long, isActive: () -> Boolean, done: (Boolean) -> Unit) -> (() -> Unit)?)? = null

    /**
     * Идентификатор попытки, для которой на API 29 Main-поток УЖЕ запустил системный полноэкранный экран PIN (0 — нет).
     * Устанавливается строго на Main при реальном запуске и снимается при получении результата или очистке.
     */
    @Volatile var activeHandoffAttemptId: Long = 0L

    private class Waiter(val abort: AbortHandle?) {
        val latch = CountDownLatch(1)
        val released = AtomicBoolean(false)
        @Volatile var ok = false
        fun isAlive(): Boolean = !released.get() && abort?.isAborted != true
    }

    private class Attempt(val id: Long) {
        val waiters = mutableListOf<Waiter>()
        @Volatile var retired = false
        @Volatile var cancelNative: (() -> Unit)? = null
    }

    private var nextId = 0L
    private var pending: Attempt? = null
    private var declined = false
    @Volatile private var grantedAt: Long? = null
    @Volatile private var grantGen: Long = 0L

    /** Есть ли активный foreground-показчик окна (обычный или привязанный к попытке). */
    fun hasAsker(): Boolean = scopedAsker != null || asker != null

    /** Идёт ли сейчас запущенный системный API 29 credential handoff именно для попытки [attemptId]. */
    fun isLiveHandoffFor(attemptId: Long): Boolean = attemptId != 0L && activeHandoffAttemptId == attemptId

    /** Поколение последнего успешного подтверждения в приложении; привязывает [expireGrant] и [quiet] к своему гранту. */
    fun grantGeneration(): Long = grantGen

    /** Подтверждали в приложении меньше [LIFETIME_MS] назад (iOS PresenceGate.lifetime). */
    fun fresh(): Boolean = grantedAt?.let { now() - it < LIFETIME_MS } == true

    private fun joinOrStart(waiter: Waiter): Attempt? {
        var toLaunch: Attempt? = null
        val joined: Attempt = synchronized(this) {
            pending?.let { cur ->
                if (!cur.retired && cur.waiters.any { it.isAlive() }) {
                    cur.waiters += waiter
                    // привязываем attemptId к abort ДО возврата/запуска на Main, чтобы ON_STOP никогда не увидел 0
                    waiter.abort?.presenceAttemptId = cur.id
                    return@synchronized cur
                }
            }
            if (declined || !hasAsker() || !waiter.isAlive()) return null
            val a = Attempt(++nextId)
            a.waiters += waiter
            waiter.abort?.presenceAttemptId = a.id
            pending = a
            toLaunch = a
            a
        }
        val started = toLaunch ?: return joined
        val scoped = scopedAsker
        val launched = if (scoped != null) {
            val cancelFn = runCatching {
                scoped(started.id, { isAttemptActive(started) }) { ok -> finish(started, ok) }
            }.getOrNull()
            if (cancelFn != null) {
                val cancelNow = synchronized(this) {
                    started.cancelNative = cancelFn
                    if (started.retired || started.waiters.none { it.isAlive() }) {
                        takeCancelNativeLocked(started)
                    } else null
                }
                if (cancelNow != null) runCatching { cancelNow() }
                true
            } else {
                false
            }
        } else {
            val simple = asker
            simple != null && runCatching { simple { ok -> finish(started, ok) } }.getOrDefault(false)
        }
        if (!launched) {
            synchronized(this) {
                if (waiter.abort?.presenceAttemptId == started.id) waiter.abort.presenceAttemptId = 0L
                if (pending === started) {
                    pending = null
                    started.retired = true
                    started.waiters.forEach { w -> w.ok = false; w.latch.countDown() }
                    started.waiters.clear()
                }
            }
            return null
        }
        return started
    }

    @Synchronized
    private fun isAttemptActive(a: Attempt): Boolean =
        pending === a && !a.retired && a.waiters.any { it.isAlive() }

    private fun finish(a: Attempt, ok: Boolean) {
        val allWaiters: List<Waiter>
        synchronized(this) {
            // запоздавший ответ от уже отменённой или просроченной попытки не должен обновлять grantedAt
            if (pending !== a || a.retired) return
            pending = null
            a.retired = true
            val hasLiveWaiter = a.waiters.any { it.isAlive() }
            if (hasLiveWaiter) {
                if (ok) {
                    grantGen++
                    grantedAt = now()
                } else {
                    declined = true
                }
            }
            allWaiters = a.waiters.toList()
            a.waiters.clear()
            allWaiters.forEach { w -> w.ok = ok && w.isAlive() }
        }
        allWaiters.forEach { w -> w.latch.countDown() }
    }

    private fun takeCancelNativeLocked(a: Attempt): (() -> Unit)? {
        val fn = a.cancelNative
        a.cancelNative = null
        return fn
    }

    private fun releaseWaiter(a: Attempt, w: Waiter) {
        if (!w.released.compareAndSet(false, true)) return
        var cancelNative: (() -> Unit)? = null
        synchronized(this) {
            a.waiters.remove(w)
            // закрываем нативный диалог, только если у этой попытки не осталось живых ожидающих
            if (pending === a && a.waiters.none { it.isAlive() }) {
                pending = null
                a.retired = true
                cancelNative = takeCancelNativeLocked(a)
            }
        }
        w.ok = false
        w.latch.countDown()
        runCatching { cancelNative?.invoke() }
    }

    private fun timeoutAttempt(a: Attempt) {
        var cancelNative: (() -> Unit)? = null
        val toWake: List<Waiter> = synchronized(this) {
            if (pending !== a || a.retired) return
            pending = null
            a.retired = true
            if (a.waiters.any { it.isAlive() }) declined = true
            cancelNative = takeCancelNativeLocked(a)
            a.waiters.toList().also { a.waiters.clear() }
        }
        toWake.forEach { w ->
            w.ok = false
            w.latch.countDown()
        }
        runCatching { cancelNative?.invoke() }
    }

    /** Ждёт ответа; false — отказались, спросить негде, отменили через [abort] или ответа нет за [waitMs]. */
    fun await(abort: AbortHandle? = null): Boolean {
        if (abort?.isAborted == true || Thread.currentThread().isInterrupted) return false
        val waiter = Waiter(abort)
        val a = joinOrStart(waiter) ?: return false
        try {
            abort?.onAbort { releaseWaiter(a, waiter) }
            if (abort?.isAborted == true) {
                releaseWaiter(a, waiter)
                return false
            }
            val done = try {
                waiter.latch.await(waitMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                releaseWaiter(a, waiter)
                return false
            }
            if (!done) timeoutAttempt(a)
            return waiter.ok && abort?.isAborted != true
        } finally {
            if (abort?.presenceAttemptId == a.id) abort.presenceAttemptId = 0L
        }
    }

    /** Не спрашивать, пока пользователь не вернётся в приложение: ответ уже был, а ключ не подписал. */
    @Synchronized
    fun quiet() { declined = true }

    /** То же, но только если после [expectedGeneration] не появился более новый успешный грант. */
    @Synchronized
    fun quiet(expectedGeneration: Long) {
        if (grantGen == expectedGeneration) declined = true
    }

    /** Пользователь снова в приложении: после отказа можно спросить ещё раз. */
    @Synchronized
    fun reset() { declined = false }

    /** Сбрасывает кеш подтверждения в приложении (для тестов возврата с истёкшим окном). */
    @androidx.annotation.VisibleForTesting
    internal fun expireGrant() {
        synchronized(this) { grantedAt = null }
    }

    /** Сбрасывает кеш подтверждения, только если за время сбоя Keystore не был получен более новый грант. */
    @Synchronized
    internal fun expireGrant(expectedGeneration: Long) {
        if (grantGen == expectedGeneration) grantedAt = null
    }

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
