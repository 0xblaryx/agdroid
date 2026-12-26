package dev.agdroid.ssh

import dev.agdroid.core.UiText
import dev.agdroid.R
import dev.agdroid.core.CatalogSnapshot
import dev.agdroid.core.MacFeed
import dev.agdroid.core.Remote
import dev.agdroid.core.SessionList
import dev.agdroid.core.SessionRow
import dev.agdroid.core.WindowFoldState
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
    /** Проверка, что этот экземпляр потока всё ещё допущен пулом [CatalogHub] (не отвязан). */
    private val admitted: () -> Boolean = { true },
    /**
     * Вызывается сразу при приёме целого снимка окна (`snapshot`/`snapshot.commit`, iOS `HostSessions.updated(whole: true)`),
     * до отправки следующего исходящего кадра, и при завершении загрузки всех окон без отказов.
     */
    private val onWholeSnapshot: (windowId: String?, state: WindowFoldState?, completeCatalog: Boolean) -> Unit = { _, _, _ -> },
    /** Вызывается при дельте `workspace.added`, чтобы новый UUID сразу считался живой папкой окна. */
    private val onWorkspaceAdded: (windowId: String, workspaceId: String) -> Unit = { _, _ -> },
    /** Вызывается при дельте `workspace.removed` (мягкое закрытие без удаления сохранённой свёртки). */
    private val onWorkspaceRemoved: (windowId: String, workspaceId: String) -> Unit = { _, _ -> },
    /** Фабрика подключения с ручкой отмены (DNS/dial/KEX/USERAUTH); по умолчанию вызывает [connect]. */
    private val connectAttempt: (AbortHandle) -> HostConnection = { connect() },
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
     * [windows] — каталоги окон, из которых собраны строки (папки для новой сессии, группы для закрытия);
     * [refused] — окна, которые мак не отдаёт, и почему; [loading] — каталог какого-то окна ещё в пути;
     * [checkedClose] — мак умеет закрывать с проверкой компаньонов, только тогда телефон предлагает «Закрыть»;
     * [foldWindows] — лёгкое состояние папок по последним целым снимкам окон (без сессий/панелей).
     */
    data class State(
        val status: Status = Status.Connecting, val rows: List<SessionRow> = emptyList(), val fresh: Boolean = false,
        val windows: List<Pair<MacFeed.Window, CatalogSnapshot>> = emptyList(), val checkedClose: Boolean = false,
        val refused: List<Pair<MacFeed.Window, UiText>> = emptyList(), val loading: Boolean = false,
        val foldWindows: Map<String, WindowFoldState> = emptyMap(),
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    @Volatile private var running = false
    private val retired = AtomicBoolean(false)
    private val stateLock = Any()
    private val connLock = Any()
    private var conn: HostConnection? = null
    private var currentAbort: AbortHandle? = null
    @Volatile internal var worker: Thread? = null
        private set
    private val wake = Object()
    private val wholeGen = AtomicLong(0)

    internal val isRetired: Boolean get() = retired.get()

    private fun active(): Boolean = running && !retired.get() && admitted()

    fun start() {
        if (retired.get() || running || !admitted()) return
        running = true
        worker = thread(name = "catalog") { loop() }
    }

    /** Останавливает поток без блокировки вызывающего потока: отзывает попытку входа и рвёт SSH-сокет в фоне. */
    fun stop() {
        running = false
        val (toClose, toAbort) = synchronized(connLock) {
            val c = conn; conn = null
            val a = currentAbort; currentAbort = null
            c to a
        }
        toAbort?.abort()
        synchronized(wake) { wake.notifyAll() }
        worker?.interrupt()
        if (toClose != null) thread(name = "catalog-close", isDaemon = true) { runCatching { toClose.close() } }
    }

    /**
     * Необратимо выводит поток из работы (при отвязке/Forget/замене хоста): сразу сбрасывает статус Live/fresh,
     * запрещает повторный запуск, отзывает идущий DNS/KEX/USERAUTH и рвёт транспорт в фоновом потоке.
     */
    fun retire() {
        synchronized(stateLock) {
            retired.set(true)
            running = false
            _state.value = _state.value.copy(status = Status.Connecting, fresh = false, foldWindows = emptyMap())
        }
        val (toClose, toAbort) = synchronized(connLock) {
            val c = conn; conn = null
            val a = currentAbort; currentAbort = null
            c to a
        }
        toAbort?.abort()
        synchronized(wake) { wake.notifyAll() }
        worker?.interrupt()
        if (toClose != null) thread(name = "catalog-close", isDaemon = true) { runCatching { toClose.close() } }
    }

    /** Повтор сразу (кнопка «Обновить», возврат в приложение). */
    fun retryNow() {
        if (retired.get() || !admitted()) return
        if (!running) { start(); return }
        synchronized(wake) { wake.notifyAll() }
    }

    private fun loop() {
        var failures = 0
        while (active()) {
            synchronized(stateLock) {
                if (active()) {
                    _state.value = _state.value.copy(status = if (_state.value.rows.isEmpty()) Status.Connecting else _state.value.status)
                }
            }
            // чужой ключ хоста повтором не исправить: ждём человека, как iOS `waitsForUser`
            val outcome = try { session { failures = 0 } } catch (e: HostKeyMismatch) { Outcome.Refused(e.text, e.presented) }
                catch (e: Exception) { Outcome.Retry(UiText.from(e)) }
            val toClose = synchronized(connLock) { val c = conn; conn = null; c }
            runCatching { toClose?.close() }
            if (!active()) break
            when (outcome) {
                is Outcome.Retry -> {
                    failures++
                    synchronized(stateLock) {
                        if (active()) _state.value = _state.value.copy(status = Status.Retrying(outcome.reason), fresh = false, foldWindows = emptyMap())
                    }
                    pause(backoffMs(failures))
                }
                is Outcome.Silent -> {
                    synchronized(stateLock) {
                        if (active()) _state.value = _state.value.copy(fresh = false, foldWindows = emptyMap())
                    }
                }
                is Outcome.Refused -> {
                    synchronized(stateLock) {
                        if (active()) _state.value = _state.value.copy(status = Status.Refused(outcome.reason, outcome.keyChanged), fresh = false, foldWindows = emptyMap())
                    }
                    pause(Long.MAX_VALUE)
                }
            }
        }
    }

    private fun pause(ms: Long) {
        synchronized(wake) {
            if (!active()) return
            runCatching { if (ms == Long.MAX_VALUE) wake.wait() else wake.wait(ms) }
        }
    }

    private sealed interface Outcome {
        data class Retry(val reason: UiText) : Outcome
        data object Silent : Outcome
        data class Refused(val reason: UiText, val keyChanged: String? = null) : Outcome
    }

    private fun session(onSnapshot: () -> Unit): Outcome {
        val attempt = AbortHandle()
        val registered = synchronized(connLock) {
            if (!active()) false
            else {
                currentAbort = attempt
                true
            }
        }
        if (!registered) {
            attempt.abort()
            return Outcome.Silent
        }
        val c = try {
            connectAttempt(attempt)
        } finally {
            synchronized(connLock) { if (currentAbort === attempt) currentAbort = null }
        }
        val adopted = synchronized(connLock) {
            if (!active()) false else { conn = c; true }
        }
        if (!adopted) {
            runCatching { c.close() }
            return Outcome.Silent
        }
        versionProblem(c.run(Remote.agtermctl("version --json"), admitted = ::active).stdout)?.let { return Outcome.Refused(it) }
        if (!active()) return Outcome.Silent
        val s = c.open(Remote.agtermctl("catalog subscribe"), admitted = ::active)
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
        var foldWindows: Map<String, WindowFoldState> = emptyMap()
        try {
            val reader = s.stdout.bufferedReader()
            while (active()) {
                val line = reader.readLine() ?: break
                if (!active()) return Outcome.Silent
                lastLine.set(System.currentTimeMillis())
                val r = feed.onLine(line)
                r.hostRefused?.let { send(out, r.send); return Outcome.Refused(it) }
                if (r.restart) return Outcome.Retry(UiText.of(R.string.mac_bad_frame))
                if (r.changed) {
                    val loading = feed.windows.any { feed.snapshot(it.id) == null && it.id !in feed.refusals }
                    val complete = !loading && feed.refusals.isEmpty() && feed.windows.isNotEmpty()
                    var acceptedWhole: Pair<String, WindowFoldState>? = null
                    if (foldWindows.isNotEmpty()) {
                        val drop = foldWindows.keys.filter { feed.snapshot(it) == null || it in feed.refusals }
                        if (drop.isNotEmpty()) foldWindows = foldWindows - drop.toSet()
                    }
                    r.wholeWindow?.let { w ->
                        feed.snapshot(w)?.let { snap ->
                            val ws = WindowFoldState.fromSnapshot(wholeGen.incrementAndGet(), snap.workspaces)
                            foldWindows = foldWindows + (w to ws)
                            acceptedWhole = w to ws
                        }
                    }
                    // Сначала фиксируем принятый целый снимок или добавление папки (до исходящей записи hello следующего окна),
                    // проверяя актуальный допуск потока.
                    if (!active()) return Outcome.Silent
                    if (acceptedWhole != null) {
                        onWholeSnapshot(acceptedWhole!!.first, acceptedWhole!!.second, complete)
                    } else if (complete && r.wholeWindow == null) {
                        onWholeSnapshot(null, null, true)
                    }
                    r.addedWorkspace?.let { (winId, wsId) ->
                        if (active()) onWorkspaceAdded(winId, wsId)
                    }
                    r.removedWorkspace?.let { (winId, wsId) ->
                        if (active()) onWorkspaceRemoved(winId, wsId)
                    }
                    val ready = feed.windows.mapNotNull { w -> feed.snapshot(w.id)?.let { w to it } }
                    if (ready.isNotEmpty()) onSnapshot()
                    synchronized(stateLock) {
                        if (!active()) return Outcome.Silent
                        _state.value = State(Status.Live, SessionList.build(ready), fresh = true, windows = ready,
                            checkedClose = feed.versions?.checkedClose == true,
                            refused = feed.windows.mapNotNull { w -> feed.refusals[w.id]?.let { w to it } },
                            loading = loading,
                            foldWindows = foldWindows)
                    }
                }
                if (!active()) return Outcome.Silent
                send(out, r.send)
            }
        } finally {
            watchdog.interrupt()
            runCatching { s.close() }
        }
        if (!active() || silent.get()) return Outcome.Silent
        val err = runCatching { s.stderr.readBytes().toString(Charsets.UTF_8).trim() }.getOrDefault("")
        return Outcome.Retry(if (err.isEmpty()) UiText.of(R.string.mac_closed_stream) else UiText.raw(err))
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
