package dev.agdroid.ssh

import dev.agdroid.core.Backoff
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
    private val backoffMs: (Int) -> Long = Backoff::delayMs,
    private val sleep: ((Long) -> Unit)? = null,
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
     * [checkedClose] — мак умеет закрывать с проверкой компаньонов, только тогда телефон предлагает «Закрыть».
     */
    data class State(
        val status: Status = Status.Connecting, val rows: List<SessionRow> = emptyList(), val fresh: Boolean = false,
        val windows: List<Pair<MacFeed.Window, CatalogSnapshot>> = emptyList(), val checkedClose: Boolean = false,
        val refused: List<Pair<MacFeed.Window, UiText>> = emptyList(), val loading: Boolean = false,
        /** Monotonic live-session epoch published atomically with Live/fresh state so watchers never reuse an old away result. */
        val liveEpoch: Long = 0L,
        /** Authoritative per-session waiting-episode IDs tracked on every applied frame (never lost to StateFlow conflation). */
        val waitingEpochs: Map<String, Long> = emptyMap(),
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    /**
     * Linearizes state transitions with downstream watcher/notification ownership checks (never held over I/O).
     */
    internal val stateLock = Any()

    @Volatile private var running = false
    @Volatile private var conn: HostConnection? = null
    @Volatile private var pendingLogin: HostConnection.CancelHandle? = null
    private var worker: Thread? = null
    private val wake = Object()
    private val backoff = Backoff(backoffMs)
    private var retryEpoch = 0L
    /** Monotonic live-period counter bumped whenever a session ends or stops, so watchers detect disconnect/recovery synchronously. */
    private val liveGen = AtomicLong(0L)
    internal fun liveGeneration(): Long = liveGen.get()
    /** Test hook called between publishing Retrying/Refused state and entering the wait monitor. */
    @Volatile internal var beforeWait: (() -> Unit)? = null

    private var waitingEpisodeSeq = 0L
    private val activeWaitingEpisodes = mutableMapOf<String, Long>()

    private fun publishState(transform: (State) -> State) {
        synchronized(stateLock) {
            val next = transform(_state.value)
            // Track waiting-episode boundaries on every applied frame under stateLock so StateFlow conflation
            // of a brief clear frame never lets Q2 inherit Q1's episode ID, while preserving episode IDs across
            // stale/reconnecting periods and partial snapshots (loading or refused windows) so reconnects never
            // re-alert an already-notified unanswered episode.
            val waitingEpochs = if (next.status == Status.Live && next.fresh && next.liveEpoch > 0L) {
                val presentIds = HashSet<String>()
                for (row in next.rows) {
                    if (row is SessionRow.Item) {
                        val id = row.session.id
                        presentIds += id
                        if (row.session.needsYou && row.snooze?.held != true) {
                            if (id !in activeWaitingEpisodes) {
                                activeWaitingEpisodes[id] = ++waitingEpisodeSeq
                            }
                        } else {
                            // Mac explicitly reported this session is no longer waiting.
                            activeWaitingEpisodes.remove(id)
                        }
                    }
                }
                if (!next.loading && next.refused.isEmpty()) {
                    activeWaitingEpisodes.keys.retainAll(presentIds)
                }
                activeWaitingEpisodes.toMap()
            } else {
                emptyMap()
            }
            _state.value = next.copy(waitingEpochs = waitingEpochs)
        }
    }

    fun start() {
        if (running) return
        running = true
        worker = thread(name = "catalog") { loop() }
    }

    fun stop() {
        running = false
        liveGen.incrementAndGet()
        publishState { it.copy(fresh = false) }
        pendingLogin?.cancel()
        runCatching { conn?.close() }
        synchronized(wake) { wake.notifyAll() }
        worker?.interrupt()
    }

    /** Повтор сразу (кнопка «Обновить», возврат в приложение). */
    fun retryNow() {
        if (!running) { start(); return }
        synchronized(wake) {
            retryEpoch++
            backoff.reset()
            wake.notifyAll()
        }
    }

    private fun loop() {
        synchronized(wake) { backoff.reset() }
        while (running) {
            val epoch = synchronized(wake) { retryEpoch }
            publishState { it.copy(status = if (it.rows.isEmpty()) Status.Connecting else it.status) }
            // чужой ключ хоста повтором не исправить: ждём человека, как iOS `waitsForUser`
            val outcome = try { session { synchronized(wake) { backoff.reset() } } } catch (e: HostKeyMismatch) { Outcome.Refused(e.text, e.presented) }
                catch (e: Exception) { Outcome.Retry(UiText.from(e)) }
            runCatching { conn?.close() }; conn = null
            liveGen.incrementAndGet()
            if (!running) break
            when (outcome) {
                is Outcome.Retry -> {
                    val delay = synchronized(wake) { backoff.nextDelayMs() }
                    publishState { it.copy(status = Status.Retrying(outcome.reason), fresh = false) }
                    beforeWait?.invoke()
                    waitBackoff(epoch, delay)
                }
                is Outcome.Silent -> { publishState { it.copy(fresh = false) } } // переоткрыть сразу
                is Outcome.Refused -> {
                    publishState { it.copy(status = Status.Refused(outcome.reason, outcome.keyChanged), fresh = false) }
                    beforeWait?.invoke()
                    pause(epoch, Long.MAX_VALUE)
                }
            }
        }
    }

    private fun waitBackoff(epoch: Long, ms: Long) {
        if (synchronized(wake) { !running || retryEpoch != epoch }) return
        if (sleep != null) sleep.invoke(ms) else pause(epoch, ms)
    }

    private fun pause(epoch: Long, ms: Long) {
        synchronized(wake) {
            if (!running || retryEpoch != epoch) return
            runCatching { if (ms == Long.MAX_VALUE) wake.wait() else wake.wait(ms) }
        }
    }

    private sealed interface Outcome {
        data class Retry(val reason: UiText) : Outcome
        data object Silent : Outcome
        data class Refused(val reason: UiText, val keyChanged: String? = null) : Outcome
    }

    private fun session(onSnapshot: () -> Unit): Outcome {
        val handle = HostConnection.CancelHandle()
        pendingLogin = handle
        if (!running) {
            handle.cancel()
            return Outcome.Retry(UiText.of(R.string.link_dropped))
        }
        val c = try {
            HostConnection.withCancel(handle) { connect() }
        } finally {
            if (pendingLogin === handle) pendingLogin = null
        }
        if (!running) {
            runCatching { c.close() }
            return Outcome.Retry(UiText.of(R.string.link_dropped))
        }
        conn = c
        versionProblem(c.run(Remote.agtermctl("version --json")).stdout)?.let { return Outcome.Refused(it) }
        val sessionEpoch = liveGen.incrementAndGet()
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
            while (running) {
                val line = reader.readLine() ?: break
                lastLine.set(System.currentTimeMillis())
                val r = feed.onLine(line)
                send(out, r.send)
                r.hostRefused?.let { return Outcome.Refused(it) }
                if (r.restart) return Outcome.Retry(UiText.of(R.string.mac_bad_frame))
                if (r.changed) {
                    val ready = feed.windows.mapNotNull { w -> feed.snapshot(w.id)?.let { w to it } }
                    val loading = feed.windows.any { feed.snapshot(it.id) == null && it.id !in feed.refusals }
                    // Reset backoff on any authoritative live list, including an authoritative zero-window list.
                    if (ready.isNotEmpty() || (!loading && feed.windows.isEmpty())) onSnapshot()
                    publishState {
                        State(Status.Live, SessionList.build(ready), fresh = true, windows = ready,
                            checkedClose = feed.versions?.checkedClose == true,
                            refused = feed.windows.mapNotNull { w -> feed.refusals[w.id]?.let { w to it } },
                            loading = loading, liveEpoch = sessionEpoch)
                    }
                }
            }
        } finally {
            // Invalidate the live snapshot BEFORE closing channel or reading stderr so watchers cannot evaluate
            // stale rows or reuse an old away result during channel cleanup.
            liveGen.incrementAndGet()
            publishState { it.copy(fresh = false) }
            watchdog.interrupt()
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
