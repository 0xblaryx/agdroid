package dev.agdroid.ui

import dev.agdroid.ssh.CatalogHub
import dev.agdroid.ssh.CatalogStream
import dev.agdroid.ssh.PresenceGate
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Связка жизненного цикла Activity с [PresenceGate] и [CatalogHub]:
 * - отличает закрытие окна биометрии (onPause -> onResume или onStop при активном окне) от реального
 *   ухода в фон и возврата, чтобы отмена отпечатка не зацикливала окно;
 * - отслеживает поколение активного показа окна, чтобы запоздалый колбэк старого показа не сбрасывал флаг нового;
 * - перепроверяет RESUMED на главном потоке перед показом и немедленно завершает отменённый запуск.
 */
internal class PresenceLifecycle(
    private val gate: PresenceGate,
    private val hub: CatalogHub,
    private val isLocked: () -> Boolean,
) {
    /** Колбэк системного окна: [systemCancel] == true при отмене системой (например, ERROR_CANCELED при Home). */
    class PromptCallback(private val deliver: (ok: Boolean, systemCancel: Boolean) -> Unit) {
        operator fun invoke(ok: Boolean, systemCancel: Boolean = false) = deliver(ok, systemCancel)
    }

    private var backgrounded = true
    private var stopped = false
    private var resumed = false
    /** Поколение показа окна, во время которого Activity реально прошла ON_STOP. */
    private var stoppedPromptId = 0L
    private var activeDone: ((PresenceGate.Outcome) -> Unit)? = null
    @Volatile private var activePromptId = 0L
    @Volatile private var launchedPromptId = 0L
    private var nextPromptId = 0L

    /** true только когда новейшее зарезервированное окно реально запущено на главном потоке. */
    val isPrompting: Boolean get() = synchronized(this) { launchedPromptId != 0L && launchedPromptId == activePromptId }

    fun onStart() {
        synchronized(this) { stopped = false }
    }

    fun onStop() {
        synchronized(this) {
            stopped = true
            resumed = false
            if (launchedPromptId == 0L || launchedPromptId != activePromptId) {
                backgrounded = true
            } else {
                stoppedPromptId = launchedPromptId
            }
        }
    }

    fun onResume(asker: ((PresenceGate.Outcome) -> Unit) -> Boolean) {
        gate.outcomeAsker = asker
        val shouldRearm = synchronized(this) {
            stopped = false
            resumed = true
            if (backgrounded) {
                backgrounded = false
                true
            } else false
        }
        if (shouldRearm) {
            gate.reset()
            if (!isLocked()) hub.rearmPresence()
        }
    }

    fun onPause(asker: ((PresenceGate.Outcome) -> Unit) -> Boolean) {
        synchronized(this) { resumed = false }
        if (gate.outcomeAsker == asker) gate.outcomeAsker = null
    }

    /** Уничтожение Activity: снимает asker и завершает её активное окно как NO_FOREGROUND (не DECLINED), чтобы замена разбудила хост. */
    fun onDestroy(asker: ((PresenceGate.Outcome) -> Unit) -> Boolean) {
        val pendingDone = synchronized(this) {
            resumed = false
            stopped = true
            activePromptId = 0L
            launchedPromptId = 0L
            stoppedPromptId = 0L
            backgrounded = true
            activeDone.also { activeDone = null }
        }
        if (gate.outcomeAsker == asker) gate.outcomeAsker = null
        if (pendingDone != null) pendingDone(PresenceGate.Outcome.NO_FOREGROUND)
    }

    fun onUnlocked() {
        hub.rearmPresence()
    }

    /** Явный Retry / Refresh / нажатие на остановленный или недоступный хост. */
    fun retryHost(stream: CatalogStream?) {
        gate.reset()
        stream?.retryNow()
    }

    /** Явный переход в «Добавить хост» или запуск сопряжения разрешает следующий запрос ключа. */
    fun onAddHost() {
        gate.reset()
    }

    /**
     * Запускает показ окна на главном потоке с перепроверкой [isResumed] прямо перед показом.
     * - Владение жизненным циклом принадлежит строго новейшей резервации ([activePromptId] == myId):
     *   запоздалый колбэк старого окна A никогда не отменяет и не перебивает новое окно B, даже пока B ещё в очереди.
     * - Если owned-запуск в очереди отклонён (Activity ушла в PAUSE без STOP до показа окна), фиксирует [backgrounded] = true
     *   и доставляет [PresenceGate.Outcome.NO_FOREGROUND], чтобы возврат в RESUME разбудил каталог.
     * - Осознанная отмена пользователем (`systemCancel == false`), даже доставленная после ON_RESUME,
     *   доставляет [PresenceGate.Outcome.DECLINED] и оставляет остановку защёлкнутой (кроме случая `stopped == true`).
     */
    fun dispatchPrompt(
        isResumed: () -> Boolean,
        postToMain: (() -> Unit) -> Unit,
        show: (finish: PromptCallback) -> Unit,
        done: (PresenceGate.Outcome) -> Unit,
    ): Boolean {
        if (!isResumed()) return false
        val settled = AtomicBoolean(false)
        val myId = synchronized(this) {
            (++nextPromptId).also {
                activePromptId = it
                activeDone = { outcome -> if (settled.compareAndSet(false, true)) done(outcome) }
                // Новая резервация (B) сразу забирает владение у предыдущего запущенного окна (A).
                launchedPromptId = 0L
            }
        }
        val finish = PromptCallback { ok, systemCancel ->
            if (settled.compareAndSet(false, true)) {
                var outcome = if (ok) PresenceGate.Outcome.GRANTED else PresenceGate.Outcome.DECLINED
                var rearmNow = false
                synchronized(this) {
                    val owned = activePromptId == myId
                    if (activePromptId == myId) {
                        activePromptId = 0L
                        activeDone = null
                    }
                    if (launchedPromptId == myId) launchedPromptId = 0L
                    val wasStoppedDuringPrompt = stoppedPromptId == myId
                    if (wasStoppedDuringPrompt) stoppedPromptId = 0L
                    if (!ok) {
                        if (!owned) {
                            outcome = PresenceGate.Outcome.NO_FOREGROUND
                        } else when {
                            stopped -> {
                                backgrounded = true
                                outcome = PresenceGate.Outcome.NO_FOREGROUND
                            }
                            systemCancel && wasStoppedDuringPrompt -> {
                                outcome = PresenceGate.Outcome.NO_FOREGROUND
                                if (resumed) rearmNow = true else backgrounded = true
                            }
                        }
                    }
                }
                done(outcome)
                if (rearmNow) {
                    gate.reset()
                    if (!isLocked()) hub.rearmPresence()
                }
            }
        }
        postToMain {
            val launchAllowed = synchronized(this) {
                if (activePromptId == myId && isResumed()) {
                    launchedPromptId = myId
                    true
                } else false
            }
            if (!launchAllowed) {
                if (settled.compareAndSet(false, true)) {
                    synchronized(this) {
                        val owned = activePromptId == myId
                        if (owned) {
                            activePromptId = 0L
                            activeDone = null
                            // Owned-окно так и не показалось (в том числе при PAUSE без STOP):
                            // возврат в RESUMED должен разбудить каталог и продвинуть rearmEpoch.
                            backgrounded = true
                        }
                        if (stoppedPromptId == myId) stoppedPromptId = 0L
                    }
                    done(PresenceGate.Outcome.NO_FOREGROUND)
                }
                return@postToMain
            }
            runCatching { show(finish) }.onFailure { finish(false, systemCancel = true) }
        }
        return true
    }
}
