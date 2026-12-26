package dev.agdroid.ssh

import dev.agdroid.core.CatalogLookup
import dev.agdroid.core.CatalogSnapshot
import dev.agdroid.core.LiveTerminal
import dev.agdroid.core.MacFeed
import dev.agdroid.core.Remote
import dev.agdroid.core.SessionList
import dev.agdroid.core.SessionRow
import dev.agdroid.core.SnoozeVisibility
import dev.agdroid.core.UiText
import dev.agdroid.R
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
     * [checkedClose] — мак умеет закрывать с проверкой компаньонов, только тогда телефон предлагает «Закрыть»;
     * [listed] — окна из последнего `catalog.windows`, [listedKnown] — приходил ли он в текущем потоке.
     */
    data class State(
        val status: Status = Status.Connecting, val rows: List<SessionRow> = emptyList(), val fresh: Boolean = false,
        val windows: List<Pair<MacFeed.Window, CatalogSnapshot>> = emptyList(), val checkedClose: Boolean = false,
        val refused: List<Pair<MacFeed.Window, UiText>> = emptyList(), val loading: Boolean = false,
        val listed: List<MacFeed.Window> = windows.map { it.first }, val listedKnown: Boolean = fresh,
        val freshWindows: Set<String> = if (fresh) windows.map { it.first.id.uppercase() }.toSet() else emptySet(),
    ) {
        fun lookup(sessionId: String, window: String?, nowSeconds: Double = System.currentTimeMillis() / 1000.0): CatalogLookup =
            LiveTerminal.lookup(
                fresh = status == Status.Live && fresh,
                listed = listed,
                listedKnown = listedKnown,
                windows = windows,
                refused = refused,
                loading = loading,
                sessionId = sessionId,
                window = window,
                nowSeconds = nowSeconds,
                freshWindows = freshWindows,
            )
    }

    private class FreshWaiter(
        val sessionId: String,
        val pendingWindows: MutableSet<String>,
        val nowSeconds: () -> Double,
    ) {
        val latch = CountDownLatch(1)
        @Volatile var result: CatalogLookup = CatalogLookup.Unknown
        @Volatile var sawUnauthoritative = false

        fun complete(lookup: CatalogLookup) {
            result = lookup
            latch.countDown()
        }
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    @Volatile private var running = false
    @Volatile private var conn: HostConnection? = null
    private var worker: Thread? = null
    private val wake = Object()
    private val feedLock = Object()
    private var activeFeed: MacFeed? = null
    private var activeOut: OutputStream? = null
    private val waiters = mutableListOf<FreshWaiter>()

    fun start() {
        if (running) return
        running = true
        worker = thread(name = "catalog") { loop() }
    }

    fun stop() {
        running = false
        failWaiters()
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
     * Запрашивает свежий полный снапшот каталога окна [window] и ждёт ответа (iOS `HostSessions.lookup(fresh: true)`).
     * При обрыве, отказе окна или таймауте возвращает [CatalogLookup.Unknown] — никогда не объявляет сессию пропавшей
     * без свежего подтверждения.
     */
    fun lookupFresh(
        sessionId: String,
        window: String?,
        timeoutMs: Long = 5_000,
        nowSeconds: () -> Double = { System.currentTimeMillis() / 1000.0 },
    ): CatalogLookup {
        val out: OutputStream
        val frames: List<String>
        val waiter: FreshWaiter
        synchronized(feedLock) {
            val feed = activeFeed ?: return CatalogLookup.Unknown
            val currentOut = activeOut ?: return CatalogLookup.Unknown
            if (_state.value.status != Status.Live || !feed.listed) return CatalogLookup.Unknown
            if (window != null) {
                val id = window.uppercase()
                if (feed.windows.none { it.id == id }) return CatalogLookup.Missing
                if (feed.isWindowFinalRefusal(id)) return CatalogLookup.Unknown
                val req = feed.refresh(id) ?: return CatalogLookup.Unknown
                out = currentOut
                frames = listOf(req)
                waiter = FreshWaiter(sessionId, mutableSetOf(id), nowSeconds)
                waiters += waiter
                // публикуем сброс свежести под feedLock, чтобы поток чтения не перезаписал его старым состоянием
                _state.value = buildStateLocked(feed)
            } else {
                if (feed.windows.isEmpty()) return CatalogLookup.Missing
                val targets = feed.windows.firstOrNull { w ->
                    feed.displaySnapshot(w.id)?.let { LiveTerminal.findSession(it, sessionId) != null } == true
                }?.let { listOf(it.id) } ?: feed.windows.map { it.id }
                val requests = targets.mapNotNull { feed.refresh(it) }
                if (requests.isEmpty()) return CatalogLookup.Unknown
                out = currentOut
                frames = requests
                waiter = FreshWaiter(sessionId, targets.toMutableSet(), nowSeconds)
                waiters += waiter
                _state.value = buildStateLocked(feed)
            }
        }
        try {
            send(out, frames)
        } catch (_: Exception) {
            synchronized(feedLock) { waiters.remove(waiter) }
            return CatalogLookup.Unknown
        }
        val arrived = runCatching { waiter.latch.await(timeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        synchronized(feedLock) { waiters.remove(waiter) }
        return if (arrived) waiter.result else CatalogLookup.Unknown
    }

    private fun failWaiters() {
        val pending = synchronized(feedLock) {
            activeFeed = null
            activeOut = null
            waiters.toList().also { waiters.clear() }
        }
        pending.forEach { it.complete(CatalogLookup.Unknown) }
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
                    _state.value = _state.value.copy(status = Status.Retrying(outcome.reason), fresh = false, listedKnown = false, freshWindows = emptySet())
                    pause(backoffMs(failures))
                }
                is Outcome.Silent -> { _state.value = _state.value.copy(fresh = false, listedKnown = false, freshWindows = emptySet()) } // переоткрыть сразу
                is Outcome.Refused -> {
                    _state.value = _state.value.copy(status = Status.Refused(outcome.reason, outcome.keyChanged), fresh = false, listedKnown = false, freshWindows = emptySet())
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
                val resolved = mutableListOf<Pair<FreshWaiter, CatalogLookup>>()
                val r: MacFeed.Result
                synchronized(feedLock) {
                    r = feed.onLine(line)
                    if (r.changed) {
                        val sNow = buildStateLocked(feed)
                        if (sNow.windows.isNotEmpty()) onSnapshot()
                        // публикация под feedLock сохраняет строгий порядок с refresh() из lookupFresh
                        _state.value = sNow
                    }
                    resolveWaitersLocked(feed, r, resolved)
                }
                send(out, r.send)
                resolved.forEach { (w, lookup) -> w.complete(lookup) }
                r.hostRefused?.let { return Outcome.Refused(it) }
                if (r.restart) return Outcome.Retry(UiText.of(R.string.mac_bad_frame))
            }
        } finally {
            watchdog.interrupt()
            failWaiters()
            runCatching { s.close() }
        }
        if (silent.get()) return Outcome.Silent
        val err = runCatching { s.stderr.readBytes().toString(Charsets.UTF_8).trim() }.getOrDefault("")
        return Outcome.Retry(if (err.isEmpty()) UiText.of(R.string.mac_closed_stream) else UiText.raw(err))
    }

    private fun buildStateLocked(feed: MacFeed): State {
        val ready = feed.windows.mapNotNull { w -> feed.displaySnapshot(w.id)?.let { w to it } }
        return State(
            status = Status.Live,
            rows = SessionList.build(ready),
            fresh = true,
            windows = ready,
            checkedClose = feed.versions?.checkedClose == true,
            refused = feed.windows.mapNotNull { w -> feed.refusals[w.id]?.let { w to it } },
            loading = feed.windows.any { feed.displaySnapshot(it.id) == null && it.id !in feed.refusals },
            listed = feed.windows,
            listedKnown = feed.listed,
            freshWindows = feed.freshWindowIds,
        )
    }

    private fun resolveWaitersLocked(
        feed: MacFeed,
        r: MacFeed.Result,
        out: MutableList<Pair<FreshWaiter, CatalogLookup>>,
    ) {
        if (waiters.isEmpty()) return
        val it = waiters.iterator()
        while (it.hasNext()) {
            val w = it.next()
            if (r.removedWindows.isNotEmpty()) {
                w.pendingWindows.removeAll(r.removedWindows)
            }
            val whole = r.wholeWindow
            if (whole != null && w.pendingWindows.remove(whole)) {
                val snap = feed.snapshot(whole)
                val found = snap?.let { LiveTerminal.findSession(it, w.sessionId) }
                if (snap != null && found != null) {
                    val snoozeHeld = SnoozeVisibility(snap, w.nowSeconds()).holdsDelivery(found.id)
                    it.remove()
                    out += w to CatalogLookup.Found(found, snoozeHeld)
                    continue
                }
            }
            val refusedNow = w.pendingWindows.filter { it in feed.refusals }
            if (refusedNow.isNotEmpty()) {
                w.pendingWindows.removeAll(refusedNow.toSet())
                w.sawUnauthoritative = true
            }
            if (w.pendingWindows.isEmpty()) {
                it.remove()
                out += w to if (w.sawUnauthoritative) CatalogLookup.Unknown else CatalogLookup.Missing
            }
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
