package dev.agdroid.ssh

import dev.agdroid.R
import dev.agdroid.core.HasUiText
import dev.agdroid.core.UiText
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Запрос подтверждения личности для ключа телефона (iOS Keys/PresenceGate.swift). Один запрос на все подключения,
 * что ждут его одновременно, и тишина после отказа, пока пользователь не вернётся в приложение ([reset]): иначе
 * каждый повтор потока снова открывал бы окно.
 *
 * Пять минут ответа держит и Keystore, но ему засчитывается любая разблокировка экрана. iPhone всегда спрашивает
 * своим окном, поэтому подключение из приложения смотрит на [fresh] — ответ, данный здесь, а не разблокировку.
 */
class PresenceGate(private val waitMs: Long = 180_000, private val now: () -> Long = { System.nanoTime() / 1_000_000 }) {
    /** Ручка отмены нативного окна подтверждения (отменяет отложенный запуск или активный BiometricPrompt). */
    fun interface CancelHandle { fun cancel() }

    /** Показывает запрос и отвечает через done один раз; false — показать негде (приложение не на экране). */
    @Volatile var asker: ((done: (Boolean) -> Unit) -> Boolean)? = null
    /** Расширенный владелец окна с проверкой актуальности попытки и ручкой отмены нативного окна. */
    @Volatile private var cancellableAsker: ((isLive: () -> Boolean, done: (Boolean) -> Unit) -> CancelHandle?)? = null
    private var askerOwner: Any? = null

    /** Регистрирует нативного владельца окна подтверждения, сохраняя непустой [asker] для `DeviceKey`. */
    @Synchronized
    fun bindAsker(owner: Any, show: (isLive: () -> Boolean, done: (Boolean) -> Unit) -> CancelHandle?) {
        askerOwner = owner
        cancellableAsker = show
        asker = { done -> show({ true }, done) != null }
    }

    /** Снимает зарегистрированного владельца окна подтверждения, если это всё ещё [owner]. */
    @Synchronized
    fun unbindAsker(owner: Any) {
        if (askerOwner !== owner) return
        askerOwner = null
        cancellableAsker = null
        asker = null
    }

    private class Attempt {
        val latch = CountDownLatch(1)
        @Volatile var ok = false
        @Volatile var retired = false
        @Volatile var cancelHandle: CancelHandle? = null
        val scopes = mutableListOf<HostConnection.DialScope>()
        var unscopedWaiters = 0
        private val waiters = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()
        fun addWaiter(w: () -> Unit) { waiters += w; if (latch.count == 0L || retired) w() }
        fun removeWaiter(w: () -> Unit) { waiters -= w }
        fun wakeAll() { waiters.forEach { runCatching { it() } } }
        fun addOwner(scope: HostConnection.DialScope?) {
            if (scope != null) scopes += scope else unscopedWaiters++
        }
        fun removeOwner(scope: HostConnection.DialScope?) {
            if (scope != null) {
                val i = scopes.indexOfFirst { it === scope }
                if (i >= 0) scopes.removeAt(i)
            } else {
                unscopedWaiters = (unscopedWaiters - 1).coerceAtLeast(0)
            }
        }
        fun hasLiveWaiter(): Boolean = unscopedWaiters > 0 || scopes.any { !it.isCancelled }
    }

    private var pending: Attempt? = null
    private var declined = false
    @Volatile private var grantedAt: Long? = null

    /** Подтверждали в приложении меньше [LIFETIME_MS] назад (iOS PresenceGate.lifetime). */
    fun fresh(): Boolean = grantedAt?.let { now() - it < LIFETIME_MS } == true

    private fun acquireAttempt(
        scope: HostConnection.DialScope?,
        onCancelReady: (Attempt) -> Unit,
    ): Attempt? {
        var created: Attempt? = null
        var useCancellable: ((() -> Boolean, (Boolean) -> Unit) -> CancelHandle?)? = null
        var useSimple: (((Boolean) -> Unit) -> Boolean)? = null
        val joined: Attempt? = synchronized(this) {
            if (scope?.isCancelled == true) return null
            pending?.takeIf { !it.retired && it.hasLiveWaiter() }?.let {
                it.addOwner(scope)
                return@synchronized it
            }
            if (declined) return null
            useCancellable = cancellableAsker
            useSimple = if (useCancellable == null) asker else null
            if (useCancellable == null && useSimple == null) return null
            val a = Attempt()
            a.addOwner(scope)
            pending = a
            created = a
            null
        }
        if (joined != null) {
            onCancelReady(joined)
            return joined
        }
        val a = created!!
        // Регистрируем немедленную отмену в DialScope ДО вызова asker: даже отмена во время launch сразу пометит a.retired
        onCancelReady(a)
        if (a.retired) return null
        if (useCancellable != null) {
            val handle = runCatching {
                useCancellable!!(
                    { synchronized(this) { !a.retired && a.hasLiveWaiter() } },
                    { ok -> finish(a, ok) },
                )
            }.getOrNull()
            if (handle == null) {
                var shouldClear = false
                synchronized(this) {
                    if (!a.retired) {
                        a.retired = true
                        if (pending === a) { pending = null; shouldClear = true }
                    }
                }
                if (shouldClear) { a.latch.countDown(); a.wakeAll() }
                return null
            }
            val cancelImmediately = synchronized(this) {
                if (a.retired) true else { a.cancelHandle = handle; false }
            }
            if (cancelImmediately) runCatching { handle.cancel() }
        } else {
            val shown = runCatching { useSimple!! { ok -> finish(a, ok) } }.getOrDefault(false)
            if (!shown) {
                synchronized(this) {
                    if (!a.retired) {
                        a.retired = true
                        if (pending === a) pending = null
                    }
                }
                a.latch.countDown()
                a.wakeAll()
                return null
            }
        }
        return a
    }

    private fun finish(a: Attempt, ok: Boolean) {
        val orphanCancel: CancelHandle?
        synchronized(this) {
            // Ограждение по попытке и живым ожидающим: даже если DialScope уже помечен cancelled
            // (пока выполняется его более ранний abort-колбэк), поздний успех не обновляет grantedAt и не ставит declined.
            if (a.retired) return
            if (!a.hasLiveWaiter()) {
                a.retired = true
                orphanCancel = a.cancelHandle
                a.cancelHandle = null
                if (pending === a) pending = null
                a.latch.countDown()
                a.wakeAll()
            } else {
                a.retired = true
                a.cancelHandle = null
                if (pending === a) {
                    pending = null
                    if (!ok) declined = true
                }
                if (ok) grantedAt = now()
                a.ok = ok
                a.latch.countDown()
                a.wakeAll()
                return
            }
        }
        orphanCancel?.let { runCatching { it.cancel() } }
    }

    private fun releaseWaiter(a: Attempt, scope: HostConnection.DialScope?) {
        val handleToCancel = synchronized(this) {
            a.removeOwner(scope)
            if (!a.retired && !a.hasLiveWaiter()) {
                // Последний живой ожидающий отменился: снимаем попытку и нативное окно, не трогая declined
                a.retired = true
                if (pending === a) pending = null
                val h = a.cancelHandle
                a.cancelHandle = null
                h
            } else null
        }
        if (handleToCancel != null) {
            a.latch.countDown()
            a.wakeAll()
            runCatching { handleToCancel.cancel() }
        }
    }

    /**
     * Ждёт ответа; false — отказались, спросить негде, ответа нет за [waitMs] или отменён текущий [HostConnection.DialScope].
     * Отмена одного [HostConnection.DialScope] будит только этот вызов и сохраняет окно для других живых подключений;
     * если отменился последний ожидающий — попытка и нативное окно снимаются целиком.
     */
    fun await(): Boolean {
        val scope = HostConnection.activeDialScope()
        if (scope?.isCancelled == true) return false
        val callerDone = CountDownLatch(1)
        val released = java.util.concurrent.atomic.AtomicBoolean(false)
        var attemptRef: Attempt? = null
        fun releaseOnce() {
            val cur = attemptRef ?: return
            if (released.compareAndSet(false, true)) releaseWaiter(cur, scope)
        }
        val a = acquireAttempt(scope) { acquired ->
            attemptRef = acquired
            // Немедленно отзываем последнего ожидающего прямо в момент scope.cancel(), не дожидаясь finally:
            // это закрывает гонку, в которой поставленный в очередь успех успевал обновить grantedAt.
            scope?.register {
                releaseOnce()
                callerDone.countDown()
            }
        } ?: run {
            releaseOnce()
            return false
        }
        if (scope == null) {
            try {
                if (!a.latch.await(waitMs, TimeUnit.MILLISECONDS)) finish(a, false)
                return a.ok
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            } finally {
                releaseOnce()
            }
        }
        val wake = { callerDone.countDown() }
        a.addWaiter(wake)
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMs)
        try {
            while (!scope.isCancelled && !a.retired && a.latch.count > 0) {
                val leftMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
                if (leftMs <= 0) {
                    finish(a, false)
                    break
                }
                callerDone.await(leftMs, TimeUnit.MILLISECONDS)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        } finally {
            a.removeWaiter(wake)
            releaseOnce()
        }
        return !scope.isCancelled && a.ok
    }

    /** Не спрашивать, пока пользователь не вернётся в приложение: ответ уже был, а ключ не подписал. */
    @Synchronized
    fun quiet() { declined = true }

    /** Пользователь снова в приложении: после отказа можно спросить ещё раз. */
    @Synchronized
    fun reset() { declined = false }

    /**
     * Сериализует владение общим нативным `BiometricPrompt` (AndroidX Biometric 1.4.0 хранит один общий
     * BiometricFragment/ViewModel на Activity): следующая попытка не запускается и не перезаписывает колбэк,
     * пока отменённое предыдущее окно не доставит свой терминальный колбэк (или владелец не снимется в `reset`).
     */
    internal class NativePromptOwner(
        private val canShowNow: () -> Boolean,
        private val postMain: (() -> Unit) -> Unit,
        private val showNative: (onSuccess: () -> Unit, onError: () -> Unit) -> CancelHandle,
    ) {
        private class Request(
            val isLive: () -> Boolean,
            val done: (Boolean) -> Unit,
        ) {
            @Volatile var cancelled = false
            var nativeHandle: CancelHandle? = null
            var launched = false
        }

        private val lock = Any()
        private var active: Request? = null
        private var queuedNext: Request? = null
        private var drainPosted = false

        fun launch(isLive: () -> Boolean, done: (Boolean) -> Unit): CancelHandle? {
            if (!canShowNow() || !isLive()) return null
            val req = Request(isLive, done)
            synchronized(lock) {
                if (active == null) {
                    active = req
                    scheduleDrainLocked()
                } else {
                    // Заменяем устаревший/отменённый queuedNext; новая попытка стартует строго после терминального колбэка active
                    val prevQueued = queuedNext
                    queuedNext = req
                    prevQueued?.let { it.cancelled = true }
                }
            }
            return CancelHandle { cancelRequest(req) }
        }

        /** Сбрасывает состояние при уничтожении Activity (`onDestroy`), отменяя окно и завершая ожидающих без зависания. */
        fun abandon() {
            val cur: Request?
            val next: Request?
            val toCancel: CancelHandle?
            synchronized(lock) {
                cur = active
                next = queuedNext
                toCancel = cur?.nativeHandle
                cur?.nativeHandle = null
                active = null
                queuedNext = null
            }
            if (toCancel != null) postMain { runCatching { toCancel.cancel() } }
            if (cur != null && !cur.cancelled) {
                cur.cancelled = true
                runCatching { cur.done(false) }
            }
            if (next != null && !next.cancelled) {
                next.cancelled = true
                runCatching { next.done(false) }
            }
        }

        private fun cancelRequest(req: Request) {
            val shouldPostCancel: Boolean
            synchronized(lock) {
                req.cancelled = true
                if (queuedNext === req) {
                    queuedNext = null
                    return
                }
                if (active !== req) return
                if (!req.launched) {
                    // Ещё не успели показать нативное окно — снимаем сразу и продвигаем queuedNext (если есть)
                    active = queuedNext
                    queuedNext = null
                    if (active != null) scheduleDrainLocked()
                    return
                }
                // Нативное окно уже показано: держим `active = req` до его терминального колбэка, а `cancel()`
                // проверяем повторно уже на Main, чтобы запоздавший cancel никогда не отменил замену req2.
                shouldPostCancel = req.nativeHandle != null
            }
            if (shouldPostCancel) {
                postMain {
                    val handle = synchronized(lock) {
                        if (active === req) req.nativeHandle.also { req.nativeHandle = null } else null
                    }
                    if (handle != null) runCatching { handle.cancel() }
                }
            }
        }

        private fun scheduleDrainLocked() {
            if (drainPosted) return
            drainPosted = true
            postMain { drainOnMain() }
        }

        private fun drainOnMain() {
            while (true) {
                val req = synchronized(lock) {
                    drainPosted = false
                    val cur = active ?: return
                    if (cur.launched) return
                    if (cur.cancelled || !cur.isLive() || !canShowNow()) {
                        active = queuedNext
                        queuedNext = null
                        cur to false
                    } else {
                        cur.launched = true
                        cur to true
                    }
                }
                val (cur, shouldLaunch) = req
                if (!shouldLaunch) {
                    if (!cur.cancelled) runCatching { cur.done(false) }
                    continue
                }
                val handle = runCatching {
                    showNative(
                        { onTerminal(cur, ok = true) },
                        { onTerminal(cur, ok = false) },
                    )
                }.getOrNull()
                if (handle == null) {
                    onTerminal(cur, ok = false)
                    return
                }
                val cancelNow = synchronized(lock) {
                    if (active !== cur) {
                        false
                    } else if (cur.cancelled || !cur.isLive()) {
                        cur.cancelled = true
                        true
                    } else {
                        cur.nativeHandle = handle
                        false
                    }
                }
                if (cancelNow) runCatching { handle.cancel() }
                return
            }
        }

        private fun onTerminal(req: Request, ok: Boolean) {
            val deliver: Boolean
            synchronized(lock) {
                req.nativeHandle = null
                deliver = !req.cancelled && req.isLive()
                if (active === req) {
                    active = queuedNext
                    queuedNext = null
                    if (active != null) scheduleDrainLocked()
                }
            }
            if (deliver) runCatching { req.done(ok) }
        }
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
