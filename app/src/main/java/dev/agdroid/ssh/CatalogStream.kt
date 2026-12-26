package dev.agdroid.ssh

import dev.agdroid.core.UiText
import dev.agdroid.R
import dev.agdroid.core.CatalogSnapshot
import dev.agdroid.core.MacFeed
import dev.agdroid.core.Remote
import dev.agdroid.core.SessionAction
import dev.agdroid.core.SessionList
import dev.agdroid.core.SessionRow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
     * [checkedClose] — запасной флаг потока, если снимок не несёт свой `versions`;
     * [freshWindows] — окна, чей каталог сейчас свежий (получил целый снапшот по последнему запросу).
     */
    data class State(
        val status: Status = Status.Connecting, val rows: List<SessionRow> = emptyList(), val fresh: Boolean = false,
        val windows: List<Pair<MacFeed.Window, CatalogSnapshot>> = emptyList(), val checkedClose: Boolean = false,
        val refused: List<Pair<MacFeed.Window, UiText>> = emptyList(), val loading: Boolean = false,
        val freshWindows: Set<String> = if (fresh) windows.map { it.first.id.uppercase() }.toSet() else emptySet(),
        val knownWindows: List<MacFeed.Window> = windows.map { it.first },
    ) {
        /** Окно свежо; при пустом [windows] (синтетические состояния без окон) смотрим общий [fresh]. */
        fun isWindowFresh(window: String): Boolean =
            fresh && (windows.isEmpty() || freshWindows.any { it.equals(window, ignoreCase = true) })

        /** Целевое окно свежо и поддерживает закрытие с проверкой компаньонов (iOS `HostSessions.servesClose`). */
        fun servesClose(window: String): Boolean {
            if (status != Status.Live || !fresh) return false
            val snap = windows.firstOrNull { it.first.id.equals(window, ignoreCase = true) }?.second
            return SessionAction.servesClose(snap, isWindowFresh(window), checkedClose)
        }
    }

    private class WholeWaiter(val window: String) {
        val latch = CountDownLatch(1)
        @Volatile var snapshot: CatalogSnapshot? = null
        fun complete(snap: CatalogSnapshot?) { snapshot = snap; latch.countDown() }
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    @Volatile private var running = false
    @Volatile private var conn: HostConnection? = null
    private var worker: Thread? = null
    private val wake = Object()
    private val feedLock = Any()
    private var activeFeed: MacFeed? = null
    private var activeOut: OutputStream? = null
    private val wholeWaiters = mutableListOf<WholeWaiter>()

    fun start() {
        if (running) return
        running = true
        worker = thread(name = "catalog") { loop() }
    }

    fun stop() {
        running = false
        runCatching { conn?.close() }
        synchronized(wake) { wake.notifyAll() }
        worker?.interrupt()
    }

    /** Повтор сразу (кнопка «Обновить», возврат в приложение). */
    fun retryNow() {
        if (!running) { start(); return }
        synchronized(wake) { wake.notifyAll() }
    }

    /**
     * Запрашивает у мака свежий целый снапшот [window] и ждёт его прихода, исчезновения/отказа окна или истечения
     * [timeoutMs] (iOS `HostSessions.lookup(..., fresh: true)` + `MacFeed.refresh`).
     */
    fun refreshWindow(window: String, timeoutMs: Long = 5_000): CatalogSnapshot? {
        val winId = window.uppercase()
        val waiter = WholeWaiter(winId)
        val out: OutputStream
        val lines: List<String>
        synchronized(feedLock) {
            val feed = activeFeed ?: return null
            out = activeOut ?: return null
            lines = feed.refresh(winId)
            if (lines.isEmpty()) return null
            wholeWaiters += waiter
            _state.value = _state.value.copy(freshWindows = feed.freshWindowIds())
        }
        try {
            send(out, lines)
            waiter.latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            return null
        } finally {
            synchronized(feedLock) { wholeWaiters.remove(waiter) }
        }
        return waiter.snapshot
    }

    private fun loop() {
        var failures = 0
        while (running) {
            _state.value = _state.value.copy(status = if (_state.value.rows.isEmpty()) Status.Connecting else _state.value.status)
            // чужой ключ хоста повтором не исправить: ждём человека, как iOS `waitsForUser`
            val outcome = try { session { failures = 0 } } catch (e: HostKeyMismatch) { Outcome.Refused(e.text, e.presented) }
                catch (e: Exception) { Outcome.Retry(UiText.from(e)) }
            runCatching { conn?.close() }; conn = null
            if (!running) break
            when (outcome) {
                is Outcome.Retry -> {
                    failures++
                    _state.value = _state.value.copy(status = Status.Retrying(outcome.reason), fresh = false, freshWindows = emptySet())
                    pause(backoffMs(failures))
                }
                is Outcome.Silent -> { _state.value = _state.value.copy(fresh = false, freshWindows = emptySet()) } // переоткрыть сразу
                is Outcome.Refused -> {
                    _state.value = _state.value.copy(status = Status.Refused(outcome.reason, outcome.keyChanged), fresh = false, freshWindows = emptySet())
                    pause(Long.MAX_VALUE)
                }
            }
        }
    }

    private fun pause(ms: Long) = synchronized(wake) { runCatching { if (ms == Long.MAX_VALUE) wake.wait() else wake.wait(ms) } }

    private sealed interface Outcome {
        data class Retry(val reason: UiText) : Outcome
        data object Silent : Outcome
        data class Refused(val reason: UiText, val keyChanged: String? = null) : Outcome
    }

    private fun session(onSnapshot: () -> Unit): Outcome {
        val c = connect().also { conn = it }
        versionProblem(c.run(Remote.agtermctl("version --json")).stdout)?.let { return Outcome.Refused(it) }
        val s = c.open(Remote.agtermctl("catalog subscribe"))
        val feed = MacFeed()
        val out = s.stdin
        synchronized(feedLock) { activeFeed = feed; activeOut = out }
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
            while (running) {
                val line = reader.readLine() ?: break
                lastLine.set(System.currentTimeMillis())
                val completed = mutableListOf<Pair<WholeWaiter, CatalogSnapshot?>>()
                val r = synchronized(feedLock) {
                    val res = feed.onLine(line)
                    if (res.changed) {
                        val ready = feed.windows.mapNotNull { w -> feed.displaySnapshot(w.id)?.let { w to it } }
                        if (ready.isNotEmpty()) onSnapshot()
                        // публикация под feedLock сериализует изменения свежести с refreshWindow
                        _state.value = State(Status.Live, SessionList.build(ready), fresh = true, windows = ready,
                            checkedClose = feed.versions?.checkedClose == true,
                            refused = feed.windows.mapNotNull { w -> feed.refusals[w.id]?.let { w to it } },
                            loading = feed.windows.any { feed.displaySnapshot(it.id) == null && it.id !in feed.refusals },
                            freshWindows = feed.freshWindowIds(),
                            knownWindows = feed.windows)
                    }
                    res.whole?.let { winId ->
                        val snap = feed.snapshot(winId)
                        val iter = wholeWaiters.iterator()
                        while (iter.hasNext()) {
                            val w = iter.next()
                            if (w.window == winId) { iter.remove(); completed += w to snap }
                        }
                    }
                    if (res.removed.isNotEmpty() || res.refusedWindow != null) {
                        val failed = if (res.refusedWindow != null) res.removed + res.refusedWindow else res.removed
                        val iter = wholeWaiters.iterator()
                        while (iter.hasNext()) {
                            val w = iter.next()
                            if (w.window in failed) { iter.remove(); completed += w to null }
                        }
                    }
                    res
                }
                completed.forEach { (w, snap) -> w.complete(snap) }
                send(out, r.send)
                r.hostRefused?.let { return Outcome.Refused(it) }
                if (r.restart) return Outcome.Retry(UiText.of(R.string.mac_bad_frame))
            }
        } finally {
            watchdog.interrupt()
            val pending = synchronized(feedLock) {
                activeFeed = null
                activeOut = null
                wholeWaiters.toList().also { wholeWaiters.clear() }
            }
            pending.forEach { it.complete(null) }
            runCatching { s.close() }
        }
        if (silent.get()) return Outcome.Silent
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
