package dev.agdroid.ssh

import com.trilead.ssh2.Session
import dev.agdroid.R
import dev.agdroid.core.CatalogSnapshot
import dev.agdroid.core.MacFeed
import dev.agdroid.core.Remote
import dev.agdroid.core.SessionList
import dev.agdroid.core.SessionRow
import dev.agdroid.core.UiText
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.io.OutputStream
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * Живой список сессий мака: `agtermctl catalog subscribe` по ssh, переподключение с паузой,
 * сторож тишины 35 с (docs/protocol/01 §2.1, §2.10). Каждая попытка владения стримом изолирована в [Attempt],
 * публикация [state] сериализована с логическим отзывом под одним коротким [feedLock], а закрытие
 * ушедшего транспорта всегда идёт вне потока вызывающего (Main).
 */
class CatalogStream(
    private val connect: () -> HostConnection,
    private val silenceMs: Long = 35_000,
    private val backoffMs: (Int) -> Long = { n -> (1000L shl (n - 1).coerceIn(0, 5)).coerceAtMost(30_000) },
    private val windowRetryMs: (Int) -> Long = backoffMs,
    internal val writeLine: (OutputStream, String) -> Unit = { out, line ->
        out.write((line + "\n").toByteArray())
        out.flush()
    },
    internal val closeSession: (Session) -> Unit = { it.close() },
    internal val closeConnection: (HostConnection) -> Unit = { it.abort() },
    internal val beforeProcessLine: ((String) -> Unit)? = null,
    internal val onAttemptExit: ((Long) -> Unit)? = null,
) {
    sealed interface Status {
        data object Connecting : Status
        data object Live : Status
        /** Связь потеряна, показываем последний список; повтор через паузу. */
        data class Retrying(val reason: UiText) : Status
        /** Мак не может отдать сессии; повтор только по кнопке. [keyChanged] — хост показал другой ключ (его отпечаток). */
        data class Refused(val reason: UiText, val keyChanged: String? = null) : Status
    }

    /**
     * [windows] — только свежие каталоги окон (папки для новой сессии, группы для закрытия);
     * [catalogs] — состояние всех перечисленных окон в порядке мака (свежие, ожидающие/кэшированные, в отказе);
     * [listed] — текущий поток уже получил `catalog.windows` (включая пустой список `[]`);
     * [listedWindows] — авторитативный список окон в порядке мака (сохраняется на переподключении);
     * [pendingWindows] — id перечисленных окон, ждущих свежего целого снапшота;
     * [refused] — окна, которые мак не отдаёт, и почему; [loading] — каталог какого-то окна ещё в пути;
     * [checkedClose] — мак умеет закрывать с проверкой компаньонов, только тогда телефон предлагает «Закрыть».
     */
    data class State(
        val status: Status = Status.Connecting,
        val rows: List<SessionRow> = emptyList(),
        val fresh: Boolean = false,
        val windows: List<Pair<MacFeed.Window, CatalogSnapshot>> = emptyList(),
        val checkedClose: Boolean = false,
        val refused: List<Pair<MacFeed.Window, UiText>> = emptyList(),
        val loading: Boolean = false,
        val listed: Boolean = false,
        val listedWindows: List<MacFeed.Window> = windows.map { it.first },
        val catalogs: List<MacFeed.WindowCatalog> = windows.map { (w, s) -> MacFeed.WindowCatalog(w, s, fresh = fresh) },
        val pendingWindows: Set<String> = emptySet(),
        val streamGeneration: Int = 0,
    ) {
        /** Мак авторитативно сообщил, что открытых окон нет. */
        val noOpenWindows: Boolean
            get() = status == Status.Live && listed && listedWindows.isEmpty() && !loading

        fun isFresh(windowId: String): Boolean =
            catalogs.any { it.window.id.equals(windowId, ignoreCase = true) && it.fresh }
    }

    private data class OutboundFrame(
        val line: String,
        val streamGen: Int,
        val window: String? = null,
        val expectedAskSeq: Long? = null,
    )

    private class Attempt(val id: Long) {
        val active = AtomicBoolean(true)
        val connClosed = AtomicBoolean(false)
        @Volatile var conn: HostConnection? = null
        @Volatile var session: Session? = null
        @Volatile var writer: Thread? = null
        @Volatile var watchdog: Thread? = null
        @Volatile var retryScheduler: ScheduledExecutorService? = null
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    private val feed = MacFeed()
    private val feedLock = Any()
    private var backoffScheduler: ScheduledExecutorService? = null

    private var running = false
    private var nextAttemptId = 0L
    private var currentAttempt: Attempt? = null
    private var failures = 0
    private var scheduledReconnect: ScheduledFuture<*>? = null

    internal val backoffExecutor: ScheduledExecutorService?
        get() = synchronized(feedLock) { backoffScheduler }

    private fun ensureBackoffSchedulerLocked(): ScheduledExecutorService =
        backoffScheduler?.takeIf { !it.isShutdown }
            ?: Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "catalog-backoff").apply { isDaemon = true }
            }.also { backoffScheduler = it }

    fun start() {
        val attempt = synchronized(feedLock) {
            if (running) return
            running = true
            failures = 0
            startNextAttemptLocked(preserveStatus = false)
        }
        launchAttempt(attempt)
    }

    /**
     * Остановка потока: немедленно отзывает публичную авторитативность (чтобы удержанные воркеры UI видели
     * несвежий каталог) и закрывает транспорт в фоне, никогда не блокируя поток вызывающего (Main).
     */
    fun stop() {
        val old: Attempt?
        val oldScheduler: ScheduledExecutorService?
        synchronized(feedLock) {
            running = false
            scheduledReconnect?.cancel(false)
            scheduledReconnect = null
            oldScheduler = backoffScheduler.also { backoffScheduler = null }
            old = currentAttempt
            currentAttempt = null
            old?.active?.set(false)
            feed.resetStream()
            _state.value = buildState(Status.Retrying(UiText.of(R.string.mac_closed_stream)))
        }
        oldScheduler?.shutdownNow()
        old?.let { retireAsync(it, "catalog-stop-close") }
    }

    /**
     * Повтор сразу (кнопка «Обновить», pull-to-refresh, возврат в приложение): немедленно отзывает текущую
     * попытку под [feedLock] и запускает новую попытку параллельно фоновому закрытию старого транспорта
     * (даже если старый транспорт застрял на CHANNEL_OPEN или на закрытии канала).
     */
    fun retryNow() {
        val old: Attempt?
        val next: Attempt
        synchronized(feedLock) {
            if (!running) {
                running = true
                failures = 0
                old = null
                next = startNextAttemptLocked(preserveStatus = false)
            } else {
                scheduledReconnect?.cancel(false)
                scheduledReconnect = null
                failures = 0
                old = currentAttempt
                old?.active?.set(false)
                feed.resetStream()
                val nextStatus = if (_state.value.rows.isEmpty() && _state.value.listedWindows.isEmpty()) Status.Connecting else _state.value.status
                _state.value = buildState(nextStatus)
                next = startNextAttemptLocked(preserveStatus = true)
            }
        }
        old?.let { retireAsync(it, "catalog-reload-close") }
        launchAttempt(next)
    }

    private fun startNextAttemptLocked(preserveStatus: Boolean): Attempt {
        val attempt = Attempt(++nextAttemptId)
        currentAttempt = attempt
        if (!preserveStatus && _state.value.rows.isEmpty() && _state.value.listedWindows.isEmpty()) {
            _state.value = _state.value.copy(status = Status.Connecting)
        }
        return attempt
    }

    private fun launchAttempt(attempt: Attempt) {
        thread(name = "catalog-${attempt.id}", isDaemon = true) { runAttempt(attempt) }
    }

    private fun closeAttemptConnection(attempt: Attempt, c: HostConnection?) {
        if (c != null && attempt.connClosed.compareAndSet(false, true)) {
            runCatching { closeConnection(c) }
        }
    }

    private fun retireAsync(attempt: Attempt, threadName: String) {
        attempt.active.set(false)
        attempt.retryScheduler?.shutdownNow()
        attempt.watchdog?.interrupt()
        attempt.writer?.interrupt()
        val s = attempt.session
        val c = attempt.conn
        if (s != null || c != null) {
            thread(name = threadName, isDaemon = true) {
                // Сначала обрываем транспорт соединения (снимает CHANNEL_OPEN и send lock), затем закрываем сессию
                closeAttemptConnection(attempt, c)
                if (s != null) runCatching { closeSession(s) }
            }
        }
    }

    private fun buildState(status: Status): State {
        val cats = feed.catalogs
        val freshWindows = cats.mapNotNull { c -> if (c.fresh && c.snapshot != null) c.window to c.snapshot else null }
        val refused = cats.mapNotNull { c -> c.refusal?.let { c.window to it.reason } }
        val pending = feed.pendingWindows
        val live = status == Status.Live
        return State(
            status = status,
            rows = SessionList.buildCatalogs(cats),
            fresh = live && feed.listed && cats.all { it.fresh },
            windows = if (live) freshWindows else emptyList(),
            checkedClose = feed.versions?.checkedClose == true,
            refused = refused,
            loading = live && (!feed.listed || pending.isNotEmpty()),
            listed = live && feed.listed,
            listedWindows = feed.windows,
            catalogs = cats,
            pendingWindows = pending,
            streamGeneration = feed.generation,
        )
    }

    private sealed interface Outcome {
        data class Retry(val reason: UiText) : Outcome
        data object Silent : Outcome
        data class Refused(val reason: UiText, val keyChanged: String? = null) : Outcome
    }

    private fun outboundFrames(lines: List<String>, sessionGen: Int): List<OutboundFrame> =
        lines.map { line ->
            val obj = runCatching { Json.parseToJsonElement(line).jsonObject }.getOrNull()
            if (obj?.get("kind")?.toString() == "\"catalog.window\"") {
                val win = (obj["window"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.uppercase()
                val innerKind = (obj["frame"] as? JsonObject)?.get("kind")?.toString()
                val askSeq = if (win != null && innerKind == "\"hello\"") feed.askSeq(win) else null
                OutboundFrame(line, sessionGen, window = win, expectedAskSeq = askSeq)
            } else {
                OutboundFrame(line, sessionGen)
            }
        }

    private fun finishAttempt(attempt: Attempt, outcome: Outcome, threadName: String) {
        var immediateNext: Attempt? = null
        synchronized(feedLock) {
            if (!running || currentAttempt !== attempt || !attempt.active.compareAndSet(true, false)) return
            currentAttempt = null
            feed.resetStream()
            when (outcome) {
                is Outcome.Retry -> {
                    failures++
                    _state.value = buildState(Status.Retrying(outcome.reason))
                    val delay = backoffMs(failures).coerceAtLeast(0L)
                    scheduledReconnect?.cancel(false)
                    scheduledReconnect = runCatching {
                        ensureBackoffSchedulerLocked().schedule({
                            val next = synchronized(feedLock) {
                                if (!running || currentAttempt != null) null
                                else startNextAttemptLocked(preserveStatus = true)
                            }
                            if (next != null) launchAttempt(next)
                        }, delay, TimeUnit.MILLISECONDS)
                    }.getOrNull()
                }
                is Outcome.Silent -> {
                    _state.value = buildState(_state.value.status)
                    immediateNext = startNextAttemptLocked(preserveStatus = true)
                }
                is Outcome.Refused -> {
                    _state.value = buildState(Status.Refused(outcome.reason, outcome.keyChanged))
                }
            }
        }
        retireAsync(attempt, threadName)
        immediateNext?.let { launchAttempt(it) }
    }

    private fun runAttempt(attempt: Attempt) {
        try {
            val outcome = try {
                session(attempt)
            } catch (e: HostKeyMismatch) {
                Outcome.Refused(e.text, e.presented)
            } catch (e: Exception) {
                Outcome.Retry(UiText.from(e))
            }
            // Отзываем и планируем восстановление ДО закрытия транспорта (если ещё не сделано в session/writer/watchdog)
            finishAttempt(attempt, outcome, "catalog-attempt-close")
            val oldConn = attempt.conn
            attempt.conn = null
            closeAttemptConnection(attempt, oldConn)
        } finally {
            onAttemptExit?.invoke(attempt.id)
        }
    }

    private fun session(attempt: Attempt): Outcome {
        if (!attempt.active.get()) return Outcome.Silent
        val c = connect()
        val adoptedConn = synchronized(feedLock) {
            if (!running || currentAttempt !== attempt || !attempt.active.get()) false
            else { attempt.conn = c; true }
        }
        if (!adoptedConn) { closeAttemptConnection(attempt, c); return Outcome.Silent }

        versionProblem(c.run(Remote.agtermctl("version --json")).stdout)?.let { return Outcome.Refused(it) }
        if (!attempt.active.get()) return Outcome.Silent

        val s = c.open(Remote.agtermctl("catalog subscribe"))
        val out = s.stdin
        val writeQueue = LinkedBlockingQueue<OutboundFrame>()
        val adopted = synchronized(feedLock) {
            if (!running || currentAttempt !== attempt || !attempt.active.get()) null
            else {
                attempt.session = s
                feed.resetStream()
                val gen = feed.generation
                OutboundFrame(feed.hello(), gen) to gen
            }
        }
        if (adopted == null) {
            runCatching { closeSession(s) }
            return Outcome.Silent
        }
        val (helloFrame, sessionGen) = adopted

        val lastLine = AtomicLong(System.currentTimeMillis())
        val silent = AtomicBoolean(false)
        val retryScheduler = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "catalog-window-retry-${attempt.id}").apply { isDaemon = true }
        }.also { attempt.retryScheduler = it }

        val writer = thread(name = "catalog-writer-${attempt.id}", isDaemon = true) {
            try {
                while (attempt.active.get()) {
                    val frame = writeQueue.take()
                    if (!attempt.active.get()) break
                    val stillValid = synchronized(feedLock) {
                        if (!running || currentAttempt !== attempt || !attempt.active.get() || feed.generation != frame.streamGen) false
                        else if (frame.window != null) {
                            feed.windows.any { it.id == frame.window } &&
                                (frame.expectedAskSeq == null || feed.askSeq(frame.window) == frame.expectedAskSeq)
                        } else true
                    }
                    if (!stillValid) continue
                    writeLine(out, frame.line)
                }
            } catch (_: InterruptedException) {
            } catch (e: Exception) {
                // Ошибка записи немедленно отзывает Live, планирует повтор и обрывает транспорт в фоне
                finishAttempt(attempt, Outcome.Retry(UiText.from(e)), "catalog-writer-err-close")
            }
        }.also { attempt.writer = it }

        val watchdog = thread(name = "catalog-watchdog-${attempt.id}", isDaemon = true) {
            try {
                while (attempt.active.get()) {
                    Thread.sleep(minOf(1000, silenceMs))
                    if (!attempt.active.get()) break
                    if (System.currentTimeMillis() - lastLine.get() > silenceMs) {
                        silent.set(true)
                        finishAttempt(attempt, Outcome.Silent, "catalog-watchdog-close")
                        break
                    }
                }
            } catch (_: InterruptedException) {}
        }.also { attempt.watchdog = it }

        var terminalOutcome: Outcome? = null
        try {
            writeQueue.offer(helloFrame)
            val reader = s.stdout.bufferedReader()
            while (attempt.active.get()) {
                val line = reader.readLine() ?: break
                lastLine.set(System.currentTimeMillis())
                beforeProcessLine?.invoke(line)
                val (r, queued) = synchronized(feedLock) {
                    // ВСЯ обработка и публикация _state.value выполняются атомарно под feedLock с проверкой владельца!
                    if (!running || currentAttempt !== attempt || !attempt.active.get() || feed.generation != sessionGen) {
                        MacFeed.Result() to emptyList()
                    } else {
                        val res = feed.onLine(line)
                        if (res.changed) {
                            val hasReady = feed.catalogs.any { it.fresh } || (feed.listed && feed.windows.isEmpty())
                            if (hasReady) failures = 0
                            _state.value = buildState(Status.Live)
                        }
                        res to outboundFrames(res.send, sessionGen)
                    }
                }
                r.hostRefused?.let { val o = Outcome.Refused(it); terminalOutcome = o; return o }
                if (r.restart) { val o = Outcome.Retry(UiText.of(R.string.mac_bad_frame)); terminalOutcome = o; return o }
                queued.forEach { writeQueue.offer(it) }
                r.retryWindow?.let { retry ->
                    val delay = windowRetryMs(retry.attempt).coerceAtLeast(0L)
                    runCatching {
                        retryScheduler.schedule({
                            if (!attempt.active.get()) return@schedule
                            val retryFrames = synchronized(feedLock) {
                                if (!running || currentAttempt !== attempt || !attempt.active.get() || feed.generation != sessionGen) emptyList()
                                else outboundFrames(feed.retryWindow(retry).send, sessionGen)
                            }
                            retryFrames.forEach { writeQueue.offer(it) }
                        }, delay, TimeUnit.MILLISECONDS)
                    }
                }
            }
            if (terminalOutcome == null) {
                terminalOutcome = if (silent.get()) Outcome.Silent else {
                    val err = runCatching {
                        if (s.stderr.available() > 0) s.stderr.readBytes().toString(Charsets.UTF_8).trim() else ""
                    }.getOrDefault("")
                    Outcome.Retry(if (err.isEmpty()) UiText.of(R.string.mac_closed_stream) else UiText.raw(err))
                }
            }
        } finally {
            retryScheduler.shutdownNow()
            watchdog.interrupt()
            writer.interrupt()
            // Снимаем авторитативность и планируем восстановление ДО закрытия транспорта (send lock не задержит recovery)
            val resolved = terminalOutcome ?: if (silent.get()) Outcome.Silent else Outcome.Retry(UiText.of(R.string.mac_closed_stream))
            finishAttempt(attempt, resolved, "catalog-eof-close")
            attempt.session = null
        }
        return terminalOutcome ?: if (silent.get()) Outcome.Silent else Outcome.Retry(UiText.of(R.string.mac_closed_stream))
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
