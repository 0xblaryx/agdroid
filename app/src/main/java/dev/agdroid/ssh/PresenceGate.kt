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
    enum class Outcome { GRANTED, NO_FOREGROUND, DECLINED }

    /** Показывает запрос и отвечает через done один раз; false — показать негде (приложение не на экране). */
    @Volatile var asker: ((done: (Boolean) -> Unit) -> Boolean)? = null

    /**
     * Типизированный колбэк (для [dev.agdroid.ui.PresenceLifecycle]): каждый [Attempt] получает собственный
     * замкнутый ответ `(Outcome) -> Unit`, так что запоздалый результат старого окна никогда не отменяет новое.
     */
    @Volatile internal var outcomeAsker: ((done: (Outcome) -> Unit) -> Boolean)? = null

    /** Есть ли активный экран для показа окна подтверждения личности. */
    internal val hasAsker: Boolean get() = outcomeAsker != null || asker != null

    private class Waiter {
        val latch = CountDownLatch(1)
        @Volatile var cancelled = false
    }

    private class Attempt {
        val waiters = mutableListOf<Waiter>()
        var settled = false
        @Volatile var outcome = Outcome.DECLINED
    }

    private var pending: Attempt? = null
    private var declined = false
    private var grantGeneration = 0L
    @Volatile private var grantedAt: Long? = null

    /** Атомарный снимок (свежее ли подтверждение, текущее поколение): исключает гонку двух раздельных чтений. */
    @Synchronized
    fun snapshot(): Pair<Boolean, Long> =
        (grantedAt?.let { now() - it < LIFETIME_MS } == true) to grantGeneration

    /** Поколение действующего подтверждения (0 — подтверждения нет или истекло). */
    @Synchronized
    fun freshGrant(): Long = if (grantedAt?.let { now() - it < LIFETIME_MS } == true) grantGeneration else 0L

    /** Подтверждали в приложении меньше [LIFETIME_MS] назад (iOS PresenceGate.lifetime). */
    fun fresh(): Boolean = freshGrant() != 0L

    @Synchronized
    private fun attempt(reuseFresh: Boolean): Triple<Outcome?, Attempt?, Waiter?> {
        if (reuseFresh && fresh()) return Triple(Outcome.GRANTED, null, null)
        // Фоновый вызов при отсутствии активного экрана завершается сразу,
        // не присоединяясь к чужому окну на паузе и не мешая его ожидающим потокам.
        val askTyped = outcomeAsker
        val askBool = if (askTyped == null) asker else null
        if (askTyped == null && askBool == null) return Triple(Outcome.NO_FOREGROUND, null, null)
        pending?.let {
            val w = Waiter()
            it.waiters += w
            return Triple(null, it, w)
        }
        if (declined) return Triple(Outcome.DECLINED, null, null)
        val w = Waiter()
        val a = Attempt().apply { waiters += w }
        pending = a
        val launched = runCatching {
            if (askTyped != null) askTyped { outcome -> finishOutcome(a, outcome) }
            else askBool!! { ok -> finishOutcome(a, if (ok) Outcome.GRANTED else Outcome.DECLINED) }
        }.getOrDefault(false)
        if (!launched) {
            a.settled = true
            a.waiters.clear()
            a.outcome = Outcome.NO_FOREGROUND
            if (pending === a) pending = null
            w.latch.countDown()
            return Triple(Outcome.NO_FOREGROUND, null, null)
        }
        return Triple(null, a, w)
    }

    @Synchronized
    private fun finishOutcome(a: Attempt, outcome: Outcome) {
        if (a.settled) return
        a.settled = true
        if (pending === a) {
            pending = null
            if (outcome == Outcome.DECLINED) declined = true
        }
        if (outcome == Outcome.GRANTED) {
            grantGeneration++
            grantedAt = now()
        }
        a.outcome = outcome
        a.waiters.forEach { it.latch.countDown() }
        a.waiters.clear()
    }

    @Synchronized
    private fun abandonWaiter(a: Attempt, w: Waiter) {
        w.cancelled = true
        a.waiters.remove(w)
        w.latch.countDown()
        if (a.waiters.isEmpty() && !a.settled) {
            a.settled = true
            if (pending === a) pending = null
            a.outcome = Outcome.DECLINED
        }
    }

    /** Ждёт ответа с различием причины отказа: нет экрана ([Outcome.NO_FOREGROUND]) или отказ пользователя ([Outcome.DECLINED]). */
    fun awaitOutcome(reuseFresh: Boolean = false): Outcome {
        val abort = HostConnection.currentAbort()
        if (abort?.isAborted == true) return Outcome.DECLINED
        val (immediate, a, w) = attempt(reuseFresh)
        if (immediate != null) return immediate
        if (a == null || w == null) return Outcome.DECLINED
        val cancelMe: () -> Unit = { abandonWaiter(a, w) }
        if (abort != null && !abort.register(cancelMe)) {
            abandonWaiter(a, w)
            return Outcome.DECLINED
        }
        return try {
            if (!w.latch.await(waitMs, TimeUnit.MILLISECONDS)) finishOutcome(a, Outcome.DECLINED)
            if (w.cancelled) Outcome.DECLINED else a.outcome
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            abandonWaiter(a, w)
            Outcome.DECLINED
        } finally {
            abort?.unregister(cancelMe)
        }
    }

    /** Ждёт ответа; false — отказались, спросить негде, отменено или ответа нет за [waitMs]. */
    fun await(reuseFresh: Boolean = false): Boolean = awaitOutcome(reuseFresh) == Outcome.GRANTED

    /** Отменяет текущий незавершённый запрос с указанным [outcome]; запоздалый ответ после этого игнорируется. */
    @Synchronized
    fun cancel(outcome: Outcome = Outcome.DECLINED) {
        val a = pending ?: return
        pending = null
        if (!a.settled) {
            a.settled = true
            a.outcome = outcome
            a.waiters.forEach { it.latch.countDown() }
            a.waiters.clear()
        }
    }

    /**
     * Сбросить сохранённый ответ, если Keystore отказался подписывать (iOS `PresenceGate.forget`).
     * Если передан [grant], сбрасывается только это поколение, чтобы запоздалый отказ не затёр более свежее подтверждение.
     */
    @Synchronized
    fun forget(grant: Long? = null) {
        if (grant == null || grant == grantGeneration) {
            grantedAt = null
        }
    }

    /** Не спрашивать до явного повтора или возврата; при указанном [grant] не трогает более свежее подтверждение. */
    @Synchronized
    fun quiet(grant: Long? = null) {
        if (grant == null || grant == grantGeneration) {
            grantedAt = null
            declined = true
        }
    }

    /** Пользователь вернулся в приложение или нажал повтор: после отказа можно спросить ещё раз. */
    @Synchronized
    fun reset() { declined = false }

    companion object {
        const val LIFETIME_MS = 300_000L
    }
}

/**
 * Подпись через [PresenceGate]: с активным окном просит [PresenceGate.fresh] (разделяя одно окно между потоками),
 * в фоне ([PresenceGate.hasAsker] == false) идёт сразу к ключу и чисто отдаёт [PresenceNeeded] с `noForeground = true`
 * без ожидания, а осознанный отказ на экране отдаёт `noForeground = false`.
 */
internal fun <T> signWithGate(
    gate: PresenceGate,
    onMainThread: Boolean,
    sign: () -> T,
    isInvalidated: (Throwable) -> Boolean,
    isAuthFailure: (Throwable) -> Boolean,
): T {
    var (isFresh, attemptGen) = gate.snapshot()
    if (gate.hasAsker && !isFresh) {
        if (onMainThread) throw PresenceNeeded(noForeground = true)
        when (gate.awaitOutcome(reuseFresh = true)) {
            PresenceGate.Outcome.GRANTED -> attemptGen = gate.snapshot().second
            PresenceGate.Outcome.NO_FOREGROUND -> throw PresenceNeeded(noForeground = true)
            PresenceGate.Outcome.DECLINED -> throw PresenceNeeded(noForeground = false)
        }
    }
    return try {
        sign()
    } catch (e: Throwable) {
        when {
            isInvalidated(e) -> {
                gate.forget(attemptGen)
                throw PresenceNeeded(invalidated = true)
            }
            isAuthFailure(e) -> {
                gate.forget(attemptGen)
                if (onMainThread) throw PresenceNeeded(noForeground = true)
                when (gate.awaitOutcome(reuseFresh = true)) {
                    PresenceGate.Outcome.GRANTED -> {}
                    PresenceGate.Outcome.NO_FOREGROUND -> throw PresenceNeeded(noForeground = true)
                    PresenceGate.Outcome.DECLINED -> throw PresenceNeeded(noForeground = false)
                }
                val retryGen = gate.snapshot().second
                try {
                    sign()
                } catch (e2: Throwable) {
                    when {
                        isInvalidated(e2) -> {
                            gate.forget(retryGen)
                            throw PresenceNeeded(invalidated = true)
                        }
                        isAuthFailure(e2) -> {
                            gate.quiet(retryGen)
                            throw PresenceNeeded(refused = true)
                        }
                        else -> throw e2
                    }
                }
            }
            else -> throw e
        }
    }
}

/**
 * Ключ не подписал без подтверждения личности; [invalidated] — Android сделал ключ недействительным насовсем;
 * [refused] — подтвердили, а Keystore всё равно не подписал; [noForeground] — запрос не мог показаться из-за
 * отсутствия активного экрана (фон), в отличие от осознанного отказа пользователя на экране.
 */
class PresenceNeeded(
    val invalidated: Boolean = false,
    val refused: Boolean = false,
    val noForeground: Boolean = false,
) : IOException("presence needed"), HasUiText {
    override val text: UiText get() = UiText.of(when {
        invalidated -> R.string.presence_key_invalidated
        refused -> R.string.presence_refused
        else -> R.string.presence_needed
    })

    internal fun stopReason(): CatalogStream.StopReason =
        if (invalidated || refused) CatalogStream.StopReason.PRESENCE_BROKEN else CatalogStream.StopReason.PRESENCE_NEEDED
}
