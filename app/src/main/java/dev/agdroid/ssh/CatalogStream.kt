package dev.agdroid.ssh

import dev.agdroid.R
import dev.agdroid.core.CatalogLookup
import dev.agdroid.core.CatalogSnapshot
import dev.agdroid.core.MacFeed
import dev.agdroid.core.NotificationRoute
import dev.agdroid.core.QuestionSource
import dev.agdroid.core.Remote
import dev.agdroid.core.SessionList
import dev.agdroid.core.SessionRow
import dev.agdroid.core.UiText
import dev.agdroid.core.lookupSessionRow
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.io.OutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * Живой список сессий мака: `agtermctl catalog subscribe` по ssh, переподключение с паузой,
 * сторож тишины 35 с (docs/protocol/01 §2.1, §2.10), свежий поиск целого снапшота (iOS `HostSessions.swift:561-605`).
 */
class CatalogStream(
    private val connect: () -> HostConnection,
    private val silenceMs: Long = 35_000,
    private val backoffMs: (Int) -> Long = { n -> (1000L shl (n - 1).coerceIn(0, 5)).coerceAtMost(30_000) },
    /** Дедлайн одного свежего запроса снапшота (iOS `HostSessions.lookupDeadline` = 5 с). */
    private val lookupTimeoutMs: Long = 5_000L,
    /** Общий бюджет маршрутизации нажатия на уведомление (iOS `HostSessions.tapWait` = 15 с). */
    private val tapTimeoutMs: Long = 15_000L,
    /** Пауза перед повтором, если свежий поиск вернул Unknown (iOS `HostSessions.search`: 0.2 с). */
    private val lookupRetryMs: Long = 200L,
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
     * [listed]/[listedWindows]/[freshWindows] — для различения переподключения, отказа окна и закрытого окна.
     */
    data class State(
        val status: Status = Status.Connecting, val rows: List<SessionRow> = emptyList(), val fresh: Boolean = false,
        val windows: List<Pair<MacFeed.Window, CatalogSnapshot>> = emptyList(), val checkedClose: Boolean = false,
        val refused: List<Pair<MacFeed.Window, UiText>> = emptyList(), val loading: Boolean = false,
        val listed: Boolean = false,
        val listedWindows: Set<String> = emptySet(),
        /** null — не отслеживалось (ручные тестовые State); non-null — точный набор свежих окон, включая пустой во время refresh. */
        val freshWindows: Set<String>? = null,
    ) {
        /** Состояние источника удержанного вопроса (iOS `HostSessions.question(for:window:)`). */
        fun questionSource(window: String, sessionId: String): QuestionSource {
            val effFresh = freshWindows ?: if (fresh) windows.map { it.first.id.uppercase() }.toSet() else emptySet()
            val effListed = listed || (status == Status.Live && fresh && (windows.isNotEmpty() || refused.isNotEmpty()))
            val effListedWindows = if (listedWindows.isNotEmpty()) listedWindows
            else (windows.map { it.first.id.uppercase() } + refused.map { it.first.id.uppercase() }).toSet()
            return dev.agdroid.core.questionSource(
                live = status == Status.Live,
                listed = effListed,
                listedWindows = effListedWindows,
                freshWindows = effFresh,
                windows = windows,
                refused = refused,
                window = window,
                sessionId = sessionId,
            )
        }
    }

    private class ActiveSession(val feed: MacFeed, val outbound: LinkedBlockingQueue<String>) {
        fun enqueue(lines: List<String>) {
            lines.forEach { outbound.offer(it) }
        }
    }
    private class LookupWaiter(
        val sessionId: String,
        val pendingWindows: MutableSet<String>,
        val result: CompletableDeferred<CatalogLookup>,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    @Volatile private var running = false
    @Volatile private var conn: HostConnection? = null
    private var worker: Thread? = null
    private val wake = Object()
    private val feedLock = Object()
    private var active: ActiveSession? = null
    private val waiters = mutableListOf<LookupWaiter>()

    fun start() {
        if (running) return
        running = true
        worker = thread(name = "catalog") { loop() }
    }

    fun stop() {
        running = false
        runCatching { conn?.close() }
        synchronized(wake) { wake.notifyAll() }
        synchronized(feedLock) {
            active = null
            waiters.forEach { it.result.complete(CatalogLookup.Unknown) }
            waiters.clear()
        }
        worker?.interrupt()
    }

    /** Повтор сразу (кнопка «Обновить», возврат в приложение). */
    fun retryNow() {
        if (!running) { start(); return }
        synchronized(wake) { wake.notifyAll() }
    }

    /**
     * Свежий поиск сессии по целому снапшоту окна (iOS `HostSessions.lookup(_:window:fresh:true)`):
     * работает даже при живом `Live` потоке и не удовлетворяется дельтой — ждёт именно целый `snapshot`
     * или удаления окна из списка `catalog.windows`.
     */
    suspend fun lookupFresh(sessionId: String, window: String?, timeoutMs: Long = lookupTimeoutMs): CatalogLookup {
        val waiter: LookupWaiter
        synchronized(feedLock) {
            val a = active
            if (a == null || !a.feed.listed) {
                if (_state.value.status is Status.Retrying) retryNow()
                return CatalogLookup.Unknown
            }
            val targets: MutableSet<String> = if (window != null) {
                val id = window.uppercase()
                if (a.feed.windows.none { it.id == id }) return CatalogLookup.Missing
                mutableSetOf(id)
            } else {
                if (a.feed.windows.isEmpty()) return CatalogLookup.Missing
                a.feed.windows.map { it.id }.toMutableSet()
            }
            waiter = LookupWaiter(sessionId, targets, CompletableDeferred())
            waiters += waiter
            val sendLines = targets.flatMap { a.feed.refresh(it) }
            // неблокирующая постановка в очередь записи: зависший сокет не может заморозить UI или сорвать таймауты 5с/15с
            a.enqueue(sendLines)
            // сразу публикуем сброс freshWindows, чтобы открытая карточка вопроса не оставалась кликабельной во время refresh
            publishLiveState(a.feed)
        }
        try {
            return withTimeoutOrNull(timeoutMs) { waiter.result.await() } ?: CatalogLookup.Unknown
        } finally {
            synchronized(feedLock) { waiters.remove(waiter) }
        }
    }

    private fun publishLiveState(feed: MacFeed, onFreshSnapshot: (() -> Unit)? = null) {
        val ready = feed.windows.mapNotNull { w -> feed.displaySnapshot(w.id)?.let { w to it } }
        val freshWins = feed.windows.filter { feed.isFresh(it.id) }.map { it.id }.toSet()
        val listedWins = feed.windows.map { it.id }.toSet()
        if (freshWins.isNotEmpty()) onFreshSnapshot?.invoke()
        _state.value = State(
            status = Status.Live,
            rows = SessionList.build(ready),
            fresh = true,
            windows = ready,
            checkedClose = feed.versions?.checkedClose == true,
            refused = feed.windows.mapNotNull { w -> feed.refusals[w.id]?.let { w to it } },
            loading = feed.windows.any { feed.displaySnapshot(it.id) == null && it.id !in feed.refusals },
            listed = feed.listed,
            listedWindows = listedWins,
            freshWindows = freshWins,
        )
    }

    /**
     * Дождаться свежего целого снапшота цели уведомления в бюджете [tapTimeoutMs] (15 с) с шагом [lookupTimeoutMs] (5 с),
     * повторяя `Unknown` и сразу отдавая `List` при `Missing` (iOS `HostSessions.target(of:)`).
     */
    suspend fun target(route: NotificationRoute): NotificationRoute.Target {
        if (!running) start()
        return withTimeoutOrNull(tapTimeoutMs) {
            while (isActive) {
                if (_state.value.status is Status.Refused) return@withTimeoutOrNull NotificationRoute.Target.List(missing = false)
                when (val found = lookupFresh(route.sessionId, route.window)) {
                    is CatalogLookup.Found -> return@withTimeoutOrNull route.target(found.row)
                    CatalogLookup.Missing -> return@withTimeoutOrNull NotificationRoute.Target.List(missing = true)
                    CatalogLookup.Unknown -> delay(lookupRetryMs)
                }
            }
            NotificationRoute.Target.List(missing = false)
        } ?: NotificationRoute.Target.List(missing = false)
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
                    _state.value = _state.value.copy(
                        status = Status.Retrying(outcome.reason),
                        fresh = false,
                        listed = false,
                        listedWindows = emptySet(),
                        freshWindows = emptySet(),
                    )
                    pause(backoffMs(failures))
                }
                is Outcome.Silent -> {
                    _state.value = _state.value.copy(
                        fresh = false,
                        listed = false,
                        listedWindows = emptySet(),
                        freshWindows = emptySet(),
                    )
                } // переоткрыть сразу
                is Outcome.Refused -> {
                    _state.value = _state.value.copy(
                        status = Status.Refused(outcome.reason, outcome.keyChanged),
                        fresh = false,
                        listed = false,
                        listedWindows = emptySet(),
                        freshWindows = emptySet(),
                    )
                    synchronized(feedLock) {
                        waiters.forEach { it.result.complete(CatalogLookup.Unknown) }
                        waiters.clear()
                    }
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
        val s = c.openChannel(Remote.agtermctl("catalog subscribe"))
        val feed = MacFeed()
        val out = s.stdin
        val outbound = LinkedBlockingQueue<String>()
        val sessionHandle = ActiveSession(feed, outbound)
        val writerStop = AtomicBoolean(false)
        val writer = thread(name = "catalog-writer", isDaemon = true) {
            try {
                while (!writerStop.get() && running) {
                    val line = outbound.take()
                    out.write((line + "\n").toByteArray())
                    while (true) {
                        val next = outbound.poll() ?: break
                        out.write((next + "\n").toByteArray())
                    }
                    out.flush()
                }
            } catch (_: InterruptedException) {
            } catch (_: Exception) {
                runCatching { s.close() }
            }
        }
        synchronized(feedLock) { active = sessionHandle }
        sessionHandle.enqueue(listOf(feed.hello()))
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
                val sendLines: List<String>
                val hostRefused: UiText?
                val restart: Boolean
                synchronized(feedLock) {
                    val r = feed.onLine(line)
                    sendLines = r.send
                    hostRefused = r.hostRefused
                    restart = r.restart
                    // Обновляем state ДО пробуждения waiter, чтобы вызывающий после target()/lookupFresh() сразу видел свежий снимок.
                    if (r.changed) {
                        publishLiveState(feed, onSnapshot)
                    }
                    if (r.wholeWindows.isNotEmpty()) {
                        for (w in r.wholeWindows) {
                            val snap = feed.snapshot(w)
                            val it = waiters.iterator()
                            while (it.hasNext()) {
                                val waiter = it.next()
                                if (w !in waiter.pendingWindows) continue
                                val found = snap?.let { snapshot -> lookupSessionRow(w, snapshot, waiter.sessionId) }
                                if (found != null) {
                                    waiter.result.complete(CatalogLookup.Found(found))
                                    it.remove()
                                } else {
                                    waiter.pendingWindows.remove(w)
                                    if (waiter.pendingWindows.isEmpty()) {
                                        waiter.result.complete(CatalogLookup.Missing)
                                        it.remove()
                                    }
                                }
                            }
                        }
                    }
                    if (feed.listed) {
                        val listedIds = feed.windows.map { it.id }.toSet()
                        val it = waiters.iterator()
                        while (it.hasNext()) {
                            val waiter = it.next()
                            val gone = waiter.pendingWindows.filter { it !in listedIds || it in r.removedWindows }
                            if (gone.isNotEmpty()) {
                                waiter.pendingWindows.removeAll(gone.toSet())
                                if (waiter.pendingWindows.isEmpty()) {
                                    waiter.result.complete(CatalogLookup.Missing)
                                    it.remove()
                                }
                            }
                        }
                    }
                }
                sessionHandle.enqueue(sendLines)
                hostRefused?.let { return Outcome.Refused(it) }
                if (restart) return Outcome.Retry(UiText.of(R.string.mac_bad_frame))
            }
        } finally {
            synchronized(feedLock) { if (active === sessionHandle) active = null }
            writerStop.set(true)
            writer.interrupt()
            watchdog.interrupt()
            runCatching { s.close() }
        }
        if (silent.get()) return Outcome.Silent
        val err = runCatching { s.stderr.readBytes().toString(Charsets.UTF_8).trim() }.getOrDefault("")
        return Outcome.Retry(if (err.isEmpty()) UiText.of(R.string.mac_closed_stream) else UiText.raw(err))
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
