package dev.agdroid.ssh

import dev.agdroid.core.UiText
import dev.agdroid.R
import dev.agdroid.core.CatalogSnapshot
import dev.agdroid.core.MacFeed
import dev.agdroid.core.Remote
import dev.agdroid.core.SessionList
import dev.agdroid.core.SessionRow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * Живой список сессий мака: `agtermctl catalog subscribe` по ssh, переподключение с паузой,
 * сторож тишины 35 с (docs/protocol/01 §2.1, §2.10). Работает в своём потоке.
 */
class CatalogStream(
    private val connect: () -> HostConnection,
    private val silenceMs: Long = 35_000,
    private val backoffMs: (Int) -> Long = { n -> (1000L shl (n - 1).coerceIn(0, 5)).coerceAtMost(30_000) },
) {
    enum class StopReason {
        /** Хост показал другой ключ: повтор не поможет, только детали и удаление. */
        HOST_KEY_CHANGED,
        /** Хост не принял ключ телефона: ждём явного повтора пользователя. */
        KEY_REFUSED,
        /** Нужен отпечаток или PIN: ждём пользователя или возврата в приложение. */
        PRESENCE_NEEDED,
        /** Ключ телефона больше не подписывает (сброшен или отклонён Keystore). */
        PRESENCE_BROKEN,
        /** Отказ мака (старый agterm, agterm-server, неизвестный формат). */
        OTHER,
    }

    sealed interface Status {
        data object Connecting : Status
        data object Live : Status
        /** Связь потеряна ([reconnecting] — уже подключались, иначе хост не отвечал); повтор через паузу. */
        data class Retrying(val reason: UiText, val reconnecting: Boolean = false) : Status
        /** Поток остановлен и сам не дозванивается; [keyChanged] — отпечаток чужого ключа хоста. */
        data class Refused(
            val reason: UiText,
            val keyChanged: String? = null,
            val stop: StopReason = if (keyChanged != null) StopReason.HOST_KEY_CHANGED else StopReason.OTHER,
        ) : Status
    }

    /**
     * [windows] — каталоги окон, из которых собраны строки (папки для новой сессии, группы для закрытия);
     * [refused] — окна, которые мак не отдаёт, и почему; [loading] — каталог какого-то окна ещё в пути;
     * [checkedClose] — мак умеет закрывать с проверкой компаньонов, только тогда телефон предлагает «Закрыть».
     */
    data class State(
        val status: Status = Status.Connecting, val rows: List<SessionRow> = emptyList(), val fresh: Boolean = false,
        val windows: List<Pair<MacFeed.Window, CatalogSnapshot>> = emptyList(), val checkedClose: Boolean = false,
        val refused: List<Pair<MacFeed.Window, UiText>> = emptyList(), val loading: Boolean = false,
        /** Монотонный номер попытки подключения, которой принадлежат эти строки (0 — до подключения). */
        val attemptId: Long = 0L,
        /** Монотонный номер опубликованного снимка каталога (растёт на каждом кадре, 0 — не свежий). */
        val revision: Long = 0L,
        /** Ревизия последнего завершения ожидания по id сессии (сохраняется при схлопывании StateFlow). */
        val settledRev: Map<String, Long> = emptyMap(),
        /** Множество всех открытых окон мака из последнего `catalog.windows` (включая грузящиеся и отказавшие). */
        val knownWindows: Set<String> = emptySet(),
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state
    /** Уникальный идентификатор экземпляра потока: отличает ревизии старого потока после перезапуска службы/процесса. */
    internal val streamId: String = java.util.UUID.randomUUID().toString()

    @Volatile private var running = false
    @Volatile private var conn: HostConnection? = null
    @Volatile private var everConnected = false
    private var worker: Thread? = null
    private val wake = Object()
    /** Сигнал прерывания активного pre-adoption входа (KEX / userauth / connect) для текущего воркера. */
    private var activeAbort: HostConnection.DialAbort? = null
    /**
     * Известная остановка текущей попытки, зафиксированная сразу при классификации ошибки (до очистки и публикации),
     * чтобы последний `CatalogHub.release()` не потерял её.
     */
    private var knownStop: Status.Refused? = null
    /** Владелец активного воркера: смена отцепляет старый поток (например, зависший на held channel OPEN). */
    private var workerGen = 0L
    /** Монотонный счётчик попыток подключения (отдельный от workerGen: никогда не повторяется). */
    private var nextAttemptId = 0L
    /** Текущая активная попытка подключения (0 — логически завершена / на паузе / остановлена). */
    private var activeAttemptId = 0L
    /** Попытка, чей свежий Live-снапшот ещё действителен; обнуляется сразу при EOF до очистки канала и stderr. */
    private var publishedAttemptId = 0L
    /** Монотонный счётчик опубликованных кадров каталога и актуальная свежая ревизия (0 — не свежая). */
    private var nextRevision = 0L
    private var publishedRevision = 0L
    /** Ждущие сессии по каждому загруженному окну (переживают Refresh) и последняя ревизия выхода из ожидания. */
    private val prevWaitingByWindow = mutableMapOf<String, Set<String>>()
    private val settledRev = mutableMapOf<String, Long>()
    /** Версия текущего припаркованного состояния (остановки или backoff): захватывается атомарно при публикации. */
    private var parkVersion = 0L
    /** Счётчик реальных возвратов в приложение: фоновый отказ PRESENCE_NEEDED, пересекший возврат, сразу повторяется. */
    private var rearmEpoch = 0L
    private var isParked = false
    private var manualRetry = false
    /** (expectedAttemptId или -1 для любого, Refused): атомарно проверяется при потреблении в loop(). */
    private var externalStop: Pair<Long, Status.Refused>? = null

    /** Тестовые барьеры для проверки гонок без фиксированных sleep. */
    @Volatile internal var onBeforePark: (() -> Unit)? = null
    @Volatile internal var onParked: (() -> Unit)? = null
    @Volatile internal var onBeforePublishLive: (() -> Unit)? = null
    @Volatile internal var onBeforePublishOutcome: (() -> Unit)? = null
    @Volatile internal var onBeforeChannelCleanup: (() -> Unit)? = null
    @Volatile internal var onWorkerExit: ((Long) -> Unit)? = null

    /** Неизменяемый снимок текущей свежей попытки и ревизии для чтения без захвата [wake] (исключает ABBA). */
    internal data class LiveToken(val attemptId: Long = 0L, val revision: Long = 0L)

    @Volatile internal var liveToken: LiveToken = LiveToken()
        private set

    /** Активные действия сессий/вопросов, которые нужно оборвать при смене ключа хоста. */
    private val actionAborts = mutableListOf<HostConnection.DialAbort>()

    /** Номер свежей живой попытки каталога (чтение без блокировки [wake]). */
    internal fun currentAttemptId(): Long = liveToken.attemptId

    /** Номер актуального свежего снимка каталога (чтение без блокировки [wake]). */
    internal fun currentRevision(): Long = liveToken.revision

    /** Регистрирует [abort] действия для немедленного обрыва при HOST_KEY_CHANGED; false — уже mismatch. */
    internal fun attachActionAbort(abort: HostConnection.DialAbort): Boolean = synchronized(wake) {
        val isMismatch = (_state.value.status as? Status.Refused)?.stop == StopReason.HOST_KEY_CHANGED ||
            knownStop?.stop == StopReason.HOST_KEY_CHANGED
        if (isMismatch) false else { actionAborts += abort; true }
    }

    internal fun detachActionAbort(abort: HostConnection.DialAbort) = synchronized(wake) {
        actionAborts.remove(abort)
    }

    private fun abortActionsLocked(): List<HostConnection.DialAbort> =
        if (actionAborts.isEmpty()) emptyList() else actionAborts.toList().also { actionAborts.clear() }

    private fun abortAllAsync(aborts: List<HostConnection.DialAbort>) {
        if (aborts.isNotEmpty()) {
            thread(name = "catalog-action-abort", isDaemon = true) {
                aborts.forEach { runCatching { it.abort() } }
            }
        }
    }

    /**
     * Выполняет [action] под замком публикации ревизии [wake], только если [expectedAttemptId]/[expectedRevision]
     * всё ещё актуальны и свежи; возвращает null, если ревизия сменилась или отозвана.
     * Внимание: [action] не должен захватывать внешние замки, которые могут пересекаться с [wake].
     */
    internal fun <T> ifCurrentRevision(expectedAttemptId: Long, expectedRevision: Long, action: () -> T): T? =
        synchronized(wake) {
            val st = _state.value
            val live = activeAttemptId != 0L && activeAttemptId == publishedAttemptId &&
                activeAttemptId == expectedAttemptId && publishedRevision == expectedRevision &&
                st.status == Status.Live && st.fresh &&
                st.attemptId == expectedAttemptId && st.revision == expectedRevision
            if (live) action() else null
        }

    /** Известная остановка входа для сохранения в [CatalogHub] при освобождении последней ссылки. */
    internal fun stopToCache(): Status.Refused? = synchronized(wake) {
        (_state.value.status as? Status.Refused) ?: knownStop
    }

    /** Текущая эпоха реальных возвратов в приложение (RESUMED). */
    internal fun currentRearmEpoch(): Long = synchronized(wake) { rearmEpoch }

    private fun closeAsync(c: HostConnection?, abort: HostConnection.DialAbort? = null) {
        if (c != null || abort != null) {
            thread(name = "catalog-close", isDaemon = true) {
                runCatching { abort?.abort() }
                runCatching { c?.close() }
            }
        }
    }

    fun start() {
        synchronized(wake) {
            if (running) return
            val st = _state.value.status
            if (st is Status.Refused && st.stop == StopReason.HOST_KEY_CHANGED) return
            startLocked()
        }
    }

    private fun startLocked() {
        running = true
        val gen = ++workerGen
        activeAttemptId = 0L
        publishedAttemptId = 0L
        publishedRevision = 0L
        liveToken = LiveToken()
        knownStop = null
        activeAbort = null
        isParked = false
        worker = thread(name = "catalog-$gen") {
            try {
                loop(gen)
            } finally {
                onWorkerExit?.invoke(gen)
            }
        }
    }

    /** Восстанавливает остановленный хост при повторном захвате в [CatalogHub] без нового дозвона. */
    internal fun restoreStopped(refused: Status.Refused) {
        synchronized(wake) {
            externalStop = null
            activeAttemptId = 0L
            publishedAttemptId = 0L
            publishedRevision = 0L
            liveToken = LiveToken()
            knownStop = refused
            _state.value = _state.value.copy(status = refused, fresh = false, attemptId = 0L, revision = 0L)
        }
    }

    fun stop() {
        val w: Thread?
        val toClose: HostConnection?
        val toAbort: HostConnection.DialAbort?
        synchronized(wake) {
            running = false
            workerGen++
            activeAttemptId = 0L
            publishedAttemptId = 0L
            publishedRevision = 0L
            liveToken = LiveToken()
            parkVersion++
            isParked = false
            externalStop = null
            w = worker.also { worker = null }
            toClose = conn.also { conn = null }
            toAbort = activeAbort.also { activeAbort = null }
            wake.notifyAll()
        }
        closeAsync(toClose, toAbort)
        w?.interrupt()
    }

    /** Внутренний запуск повтора под замком [wake]; возвращает старое соединение, abort и воркер для закрытия в фоне. */
    private fun retryLocked(): Triple<HostConnection?, HostConnection.DialAbort?, Thread?>? {
        val current = _state.value.status
        if ((current is Status.Refused && current.stop == StopReason.HOST_KEY_CHANGED) ||
            knownStop?.stop == StopReason.HOST_KEY_CHANGED) return null
        externalStop = null
        knownStop = null
        manualRetry = true
        activeAttemptId = 0L
        publishedAttemptId = 0L
        publishedRevision = 0L
        liveToken = LiveToken()
        parkVersion++
        when {
            current is Status.Refused || (current is Status.Retrying && !current.reconnecting) ->
                _state.value = _state.value.copy(status = Status.Connecting, attemptId = 0L, revision = 0L)
            current == Status.Live ->
                _state.value = _state.value.copy(fresh = false, attemptId = 0L, revision = 0L)
        }
        return if (!running) {
            startLocked()
            Triple(null, null, null)
        } else if (isParked) {
            val c = conn.also { conn = null }
            val a = activeAbort.also { activeAbort = null }
            wake.notifyAll()
            Triple(c, a, null)
        } else {
            // Текущий воркер может висеть в openSession() или pre-adoption userauth: отцепляем его,
            // обрываем транспорт/сокет в фоне и сразу запускаем независимую замену.
            val oldW = worker
            val c = conn.also { conn = null }
            val a = activeAbort.also { activeAbort = null }
            startLocked()
            wake.notifyAll()
            Triple(c, a, oldW)
        }
    }

    /** Повтор сразу (кнопка «Повторить» / «Обновить», нажатие на остановленную или недоступную строку). */
    fun retryNow() {
        val detached = synchronized(wake) { retryLocked() } ?: return
        closeAsync(detached.first, detached.second)
        detached.third?.interrupt()
    }

    /**
     * Реальный возврат в приложение (уже в состоянии RESUMED):
     * - увеличивает [rearmEpoch], чтобы фоновый отказ PRESENCE_NEEDED (от каталога или пробы away),
     *   завершившийся после возврата, повторился сам;
     * - будит поток, если он уже стоит в [StopReason.PRESENCE_NEEDED].
     */
    fun onForegroundReturn() {
        val detached = synchronized(wake) {
            rearmEpoch++
            if (knownStop?.stop == StopReason.PRESENCE_NEEDED) knownStop = null
            val current = _state.value.status
            if (current is Status.Refused && current.stop == StopReason.PRESENCE_NEEDED) retryLocked() else null
        } ?: return
        closeAsync(detached.first, detached.second)
        detached.third?.interrupt()
    }

    /** Возврат в приложение: разбудить поток, остановленный только из-за подтверждения личности (iOS `HostLink.start`). */
    fun retryIfPresenceStopped() = onForegroundReturn()

    /**
     * Остановка потока по ошибке стороннего подключения к тому же хосту (например, проба away).
     * - При заданном [expectedAttemptId] устаревшая проба от заменённого или завершающегося каталога игнорируется атомарно.
     * - При [StopReason.PRESENCE_NEEDED], [rearmableAcrossReturn] == true (отсутствие экрана в фоне, а не отказ PIN)
     *   и устаревшем [probeRearmEpoch] поток не паркуется, а сразу инициирует повтор в уже активном приложении.
     */
    fun stopWith(
        refused: Status.Refused,
        expectedAttemptId: Long? = null,
        probeRearmEpoch: Long? = null,
        rearmableAcrossReturn: Boolean = false,
    ) {
        var actionsToAbort: List<HostConnection.DialAbort> = emptyList()
        val detached: Triple<HostConnection?, HostConnection.DialAbort?, Thread?>? = synchronized(wake) {
            if (expectedAttemptId != null && (expectedAttemptId == 0L || expectedAttemptId != activeAttemptId || expectedAttemptId != publishedAttemptId)) return
            val current = _state.value.status
            if (current is Status.Refused && current.stop == StopReason.HOST_KEY_CHANGED) return
            if (refused.stop == StopReason.PRESENCE_NEEDED && rearmableAcrossReturn && probeRearmEpoch != null && probeRearmEpoch != rearmEpoch) {
                return@synchronized retryLocked()
            }
            if (current == refused && externalStop == null && !running) return
            activeAttemptId = 0L
            publishedAttemptId = 0L
            publishedRevision = 0L
            liveToken = LiveToken()
            knownStop = refused
            if (refused.stop == StopReason.HOST_KEY_CHANGED) actionsToAbort = abortActionsLocked()
            _state.value = _state.value.copy(status = refused, fresh = false, attemptId = 0L, revision = 0L)
            if (running) {
                externalStop = (expectedAttemptId ?: -1L) to refused
                wake.notifyAll()
                Triple(conn.also { conn = null }, activeAbort.also { activeAbort = null }, null)
            } else null
        }
        abortAllAsync(actionsToAbort)
        closeAsync(detached?.first, detached?.second)
        detached?.third?.interrupt()
    }

    private fun publishStoppedLocked(refused: Status.Refused): Long {
        activeAttemptId = 0L
        publishedAttemptId = 0L
        publishedRevision = 0L
        liveToken = LiveToken()
        knownStop = refused
        if (refused.stop == StopReason.HOST_KEY_CHANGED) abortAllAsync(abortActionsLocked())
        _state.value = _state.value.copy(status = refused, fresh = false, attemptId = 0L, revision = 0L)
        isParked = true
        return parkVersion
    }

    private fun loop(myWorkerGen: Long) {
        var failures = 0
        while (true) {
            var myAttemptId = 0L
            var startRearmEpoch = 0L
            var extStop: StopReason? = null
            var extWaitVersion: Long? = null
            var resetFailures = false
            // Единая критическая секция: потребление externalStop, выдача нового уникального attemptId,
            // публикация остановки/Connecting и захват parkVersion происходят атомарно.
            synchronized(wake) {
                if (!running || myWorkerGen != workerGen) return
                isParked = false
                val pendingExt = externalStop.also { externalStop = null }
                resetFailures = manualRetry.also { manualRetry = false }
                if (pendingExt != null && (pendingExt.first < 0L || pendingExt.first == activeAttemptId)) {
                    extStop = pendingExt.second.stop
                    extWaitVersion = publishStoppedLocked(pendingExt.second)
                } else {
                    myAttemptId = ++nextAttemptId
                    activeAttemptId = myAttemptId
                    startRearmEpoch = rearmEpoch
                    if (_state.value.status is Status.Refused) {
                        _state.value = _state.value.copy(status = Status.Connecting, attemptId = 0L)
                    }
                }
            }
            if (resetFailures) failures = 0
            if (extWaitVersion != null) {
                onBeforePark?.invoke()
                pauseStopped(myWorkerGen, extStop!!, extWaitVersion)
                continue
            }
            // чужой ключ хоста, отказ в ключе телефона и отсутствие подтверждения личности повтором не исправить (iOS `waitsForUser`)
            val outcome = try {
                session(myWorkerGen, myAttemptId) { failures = 0 }
            } catch (e: HostKeyMismatch) {
                Outcome.Refused(e.text, e.presented, StopReason.HOST_KEY_CHANGED)
            } catch (e: KeyRefused) {
                Outcome.Refused(e.text, stop = StopReason.KEY_REFUSED)
            } catch (e: PresenceNeeded) {
                Outcome.Refused(
                    e.text,
                    stop = e.stopReason(),
                    rearmableAcrossReturn = e.noForeground && !e.invalidated && !e.refused,
                )
            } catch (e: Exception) {
                Outcome.Retry(UiText.from(e))
            }
            // Фиксируем известную остановку входа ДО очистки соединения и onBeforePublishOutcome,
            // чтобы последний CatalogHub.release() сохранил отказ и повторный вход не делал лишний дозвон.
            if (outcome is Outcome.Refused) {
                val toAbortActions = synchronized(wake) {
                    val isCurrent = running && myWorkerGen == workerGen && myAttemptId == activeAttemptId
                    val willRearm = outcome.stop == StopReason.PRESENCE_NEEDED &&
                        outcome.rearmableAcrossReturn && rearmEpoch != startRearmEpoch
                    if (outcome.stop == StopReason.HOST_KEY_CHANGED || (isCurrent && !willRearm)) {
                        knownStop = Status.Refused(outcome.reason, outcome.keyChanged, outcome.stop)
                        if (outcome.stop == StopReason.HOST_KEY_CHANGED) abortActionsLocked() else emptyList()
                    } else emptyList()
                }
                abortAllAsync(toAbortActions)
            }
            val oldConn = synchronized(wake) {
                if (myWorkerGen == workerGen) {
                    activeAbort = null
                    conn.also { conn = null }
                } else null
            }
            runCatching { oldConn?.close() }
            onBeforePublishOutcome?.invoke()

            var waitMs = 0L
            var waitStop: StopReason? = null
            var waitVersion: Long? = null
            var detachedMismatchToStop: Status.Refused? = null
            synchronized(wake) {
                if (!running || myWorkerGen != workerGen) {
                    if (outcome is Outcome.Refused && outcome.stop == StopReason.HOST_KEY_CHANGED) {
                        detachedMismatchToStop = Status.Refused(outcome.reason, outcome.keyChanged, outcome.stop)
                    }
                    return@synchronized
                }
                val lateExt = externalStop.also { externalStop = null }
                val attemptCurrent = myAttemptId == activeAttemptId
                if (lateExt != null && (lateExt.first < 0L || lateExt.first == myAttemptId || activeAttemptId == 0L)) {
                    waitStop = lateExt.second.stop
                    waitVersion = publishStoppedLocked(lateExt.second)
                } else if (!attemptCurrent) {
                    if (outcome is Outcome.Refused && outcome.stop == StopReason.HOST_KEY_CHANGED) {
                        val refused = Status.Refused(outcome.reason, outcome.keyChanged, outcome.stop)
                        waitStop = refused.stop
                        waitVersion = publishStoppedLocked(refused)
                    }
                } else when (outcome) {
                    is Outcome.Retry -> {
                        activeAttemptId = 0L
                        publishedAttemptId = 0L
                        publishedRevision = 0L
                        liveToken = LiveToken()
                        failures++
                        _state.value = _state.value.copy(
                            status = Status.Retrying(outcome.reason, reconnecting = everConnected),
                            fresh = false,
                            attemptId = 0L,
                            revision = 0L,
                        )
                        waitMs = backoffMs(failures)
                        isParked = true
                        waitVersion = parkVersion
                    }
                    is Outcome.Silent -> {
                        activeAttemptId = 0L
                        publishedAttemptId = 0L
                        publishedRevision = 0L
                        liveToken = LiveToken()
                        _state.value = _state.value.copy(fresh = false, attemptId = 0L, revision = 0L)
                    }
                    is Outcome.Refused -> {
                        if (outcome.stop == StopReason.PRESENCE_NEEDED && outcome.rearmableAcrossReturn && rearmEpoch != startRearmEpoch) {
                            // Отказ случился именно из-за отсутствия экрана (фон), а к моменту публикации экран уже RESUMED:
                            // не паркуемся, сразу повторяем в активном приложении. Осознанный отказ PIN на экране паркуется.
                            activeAttemptId = 0L
                            publishedAttemptId = 0L
                            publishedRevision = 0L
                            liveToken = LiveToken()
                            _state.value = _state.value.copy(status = Status.Connecting, fresh = false, attemptId = 0L, revision = 0L)
                        } else {
                            val refused = Status.Refused(outcome.reason, outcome.keyChanged, outcome.stop)
                            waitStop = refused.stop
                            waitVersion = publishStoppedLocked(refused)
                        }
                    }
                }
            }
            detachedMismatchToStop?.let { stopWith(it); return }
            if (synchronized(wake) { !running || myWorkerGen != workerGen }) return
            val v = waitVersion
            if (v != null) {
                val stop = waitStop
                if (stop != null) {
                    onBeforePark?.invoke()
                    pauseStopped(myWorkerGen, stop, v)
                } else {
                    pause(myWorkerGen, waitMs, v)
                }
            }
        }
    }

    private fun pauseStopped(myWorkerGen: Long, stop: StopReason, sinceVersion: Long) {
        synchronized(wake) {
            if (stop == StopReason.HOST_KEY_CHANGED) {
                if (running && myWorkerGen == workerGen) onParked?.invoke()
                while (running && myWorkerGen == workerGen) {
                    try { wake.wait() } catch (_: InterruptedException) { return }
                }
            } else {
                if (running && myWorkerGen == workerGen && parkVersion == sinceVersion && externalStop == null) onParked?.invoke()
                while (running && myWorkerGen == workerGen && parkVersion == sinceVersion && externalStop == null) {
                    try { wake.wait() } catch (_: InterruptedException) { return }
                }
            }
        }
    }

    private fun pause(myWorkerGen: Long, ms: Long, sinceVersion: Long) {
        synchronized(wake) {
            val deadline = System.nanoTime() + ms * 1_000_000L
            while (running && myWorkerGen == workerGen && parkVersion == sinceVersion && externalStop == null) {
                val leftMs = (deadline - System.nanoTime()) / 1_000_000L
                if (leftMs <= 0) break
                try { wake.wait(leftMs) } catch (_: InterruptedException) { return }
            }
        }
    }

    private sealed interface Outcome {
        data class Retry(val reason: UiText) : Outcome
        data object Silent : Outcome
        data class Refused(
            val reason: UiText,
            val keyChanged: String? = null,
            val stop: StopReason = StopReason.OTHER,
            val rearmableAcrossReturn: Boolean = false,
        ) : Outcome
    }

    private fun session(myWorkerGen: Long, myAttemptId: Long, onLive: () -> Unit): Outcome {
        val dialAbort = HostConnection.DialAbort()
        val registered = synchronized(wake) {
            if (!running || myWorkerGen != workerGen || myAttemptId != activeAttemptId || externalStop != null) false
            else {
                activeAbort = dialAbort
                true
            }
        }
        if (!registered) return Outcome.Silent
        val c = try {
            HostConnection.withAbort(dialAbort) { connect() }
        } finally {
            synchronized(wake) { if (activeAbort === dialAbort) activeAbort = null }
        }
        val adopted = synchronized(wake) {
            if (!running || myWorkerGen != workerGen || myAttemptId != activeAttemptId || externalStop != null || dialAbort.isAborted) false
            else { conn = c; true }
        }
        if (!adopted) {
            runCatching { c.close() }
            return Outcome.Silent
        }
        // Как iOS HostLink.adopt: после успешной проверки ключа хоста и входа по SSH хост считается достигнутым.
        everConnected = true
        try {
            versionProblem(c.run(Remote.agtermctl("version --json")).stdout)?.let { return Outcome.Refused(it) }
            if (synchronized(wake) { !running || myWorkerGen != workerGen || myAttemptId != activeAttemptId }) return Outcome.Silent
            val s = c.open(Remote.agtermctl("catalog subscribe"))
            val feed = MacFeed()
            val out = s.stdin
            send(out, listOf(feed.hello()))
            val lastLine = AtomicLong(System.currentTimeMillis())
            val silent = AtomicBoolean(false)
            val watchdog = thread(name = "catalog-watchdog", isDaemon = true) {
                try {
                    while (true) {
                        Thread.sleep(minOf(1000, silenceMs))
                        if (System.currentTimeMillis() - lastLine.get() > silenceMs) { silent.set(true); s.close(); break }
                    }
                } catch (_: InterruptedException) {}
            }
            try {
                val reader = s.stdout.bufferedReader()
                while (running && myWorkerGen == workerGen) {
                    val line = reader.readLine() ?: break
                    lastLine.set(System.currentTimeMillis())
                    val r = feed.onLine(line)
                    send(out, r.send)
                    r.hostRefused?.let { return Outcome.Refused(it) }
                    if (r.restart) return Outcome.Retry(UiText.of(R.string.mac_bad_frame))
                    if (r.changed) {
                        val ready = feed.windows.mapNotNull { w -> feed.snapshot(w.id)?.let { w to it } }
                        val advertisedWindowIds = feed.windows.map { it.id }.toSet()
                        val nextState = State(
                            Status.Live, SessionList.build(ready), fresh = true, windows = ready,
                            checkedClose = feed.versions?.checkedClose == true,
                            refused = feed.windows.mapNotNull { w -> feed.refusals[w.id]?.let { w to it } },
                            loading = feed.windows.any { feed.snapshot(it.id) == null && it.id !in feed.refusals },
                            attemptId = myAttemptId,
                            knownWindows = advertisedWindowIds,
                        )
                        onBeforePublishLive?.invoke()
                        val published = synchronized(wake) {
                            if (!running || myWorkerGen != workerGen || myAttemptId != activeAttemptId || externalStop != null) false
                            else {
                                val cur = _state.value.status
                                if (cur is Status.Refused && cur.stop == StopReason.HOST_KEY_CHANGED) false
                                else {
                                    val rev = ++nextRevision
                                    // Сравниваем ждущие сессии по каждому загруженному окну (включая первый полный снимок
                                    // после Refresh), а закрытые окна (исчезнувшие из catalog.windows) снимаем сразу,
                                    // независимо от того, отказало ли или ещё грузится какое-то другое окно.
                                    val loadedWindowIds = nextState.windows.map { it.first.id }.toSet()
                                    val waitingByWindow = nextState.rows.asSequence()
                                        .filterIsInstance<SessionRow.Item>()
                                        .filter { it.session.needsYou && it.snooze?.held != true }
                                        .groupBy({ it.window }, { it.session.id })
                                        .mapValues { (_, v) -> v.toSet() }
                                    for (winId in loadedWindowIds) {
                                        val nowWaiting = waitingByWindow[winId].orEmpty()
                                        prevWaitingByWindow[winId]?.forEach { id ->
                                            if (id !in nowWaiting) settledRev[id] = rev
                                        }
                                        prevWaitingByWindow[winId] = nowWaiting
                                    }
                                    val closedWindows = prevWaitingByWindow.keys.filter { it !in advertisedWindowIds }
                                    for (winId in closedWindows) {
                                        prevWaitingByWindow.remove(winId)?.forEach { id -> settledRev[id] = rev }
                                    }
                                    publishedAttemptId = myAttemptId
                                    publishedRevision = rev
                                    liveToken = LiveToken(myAttemptId, rev)
                                    _state.value = nextState.copy(revision = rev, settledRev = HashMap(settledRev))
                                    true
                                }
                            }
                        }
                        if (!published) return Outcome.Silent
                        onLive()
                    }
                }
            } finally {
                // Сразу снимаем свежесть при завершении цикла чтения, ДО закрытия канала и чтения stderr,
                // чтобы HostWatch не мог выдать уведомления или onSettled для уходящей попытки.
                synchronized(wake) {
                    if (publishedAttemptId == myAttemptId) {
                        publishedAttemptId = 0L
                        publishedRevision = 0L
                        liveToken = LiveToken()
                        if (_state.value.attemptId == myAttemptId) {
                            _state.value = _state.value.copy(fresh = false, attemptId = 0L, revision = 0L)
                        }
                    }
                }
                onBeforeChannelCleanup?.invoke()
                watchdog.interrupt()
                runCatching { s.close() }
            }
            if (silent.get()) return Outcome.Silent
            val err = runCatching { s.stderr.readBytes().toString(Charsets.UTF_8).trim() }.getOrDefault("")
            return Outcome.Retry(if (err.isEmpty()) UiText.of(R.string.mac_closed_stream) else UiText.raw(err))
        } finally {
            if (synchronized(wake) { myWorkerGen != workerGen || myAttemptId != activeAttemptId }) runCatching { c.close() }
        }
    }

    private fun send(out: OutputStream, lines: List<String>) {
        if (lines.isEmpty()) return
        synchronized(out) { lines.forEach { out.write((it + "\n").toByteArray()) }; out.flush() }
    }

    companion object {
        /** null — мак подходит; иначе текст для экрана (docs/protocol/01 §2.1). */
        fun versionProblem(out: String): UiText? {
            val obj = runCatching { Json.parseToJsonElement(out).jsonObject }.getOrNull() ?: return UiText.of(R.string.agterm_no_answer)
            val result = obj["result"] as? JsonObject ?: return UiText.of(R.string.agterm_no_answer)
            val mac = result["macCatalog"] as? JsonObject
            return when {
                mac != null && mac["windows"]?.toString() == "true" -> null
                mac != null -> UiText.of(R.string.agterm_update)
                result["versions"] != null -> UiText.of(R.string.agterm_server)
                else -> UiText.of(R.string.agterm_cannot)
            }
        }
    }
}
