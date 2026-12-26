package dev.agdroid.ssh

import dev.agdroid.R
import dev.agdroid.core.PageAttach
import dev.agdroid.core.PageLoadLatch
import dev.agdroid.core.PageSource
import dev.agdroid.core.PresentationPage
import dev.agdroid.core.UiText
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Транспорт отдельной страницы для [dev.agdroid.ui.PageScreen]: в приложении это [PageLink] по SSH,
 * в инструментальных тестах — детерминированный тестовый транспорт за настоящим экраном и WebView.
 */
interface PageSessionLink : AutoCloseable {
    val session: String
    val state: StateFlow<PageLink.Phase>
    /** Монотонный счётчик переходов в Live: не теряется, если StateFlow схлопнет быстрый Reconnecting → Live. */
    val liveEpoch: StateFlow<Long>
    /** Текущее состояние транспорта без задержки на рекомпозицию Compose. */
    val liveNow: Boolean get() = state.value is PageLink.Phase.Live
    /** Защёлка прерванной загрузки: ставится синхронно при обрыве канала до позднего `onPageFinished`. */
    val loadLatch: PageLoadLatch

    fun start()
    fun retry()
    fun reconnectNow() {}
    fun markGone()
    fun fetch(path: String, timeoutMs: Long = 30_000): PageServeClient.Response
    /** Быстрый fetch для WebView отдельной страницы: при оборванном канале сразу падает, не вешая IO-поток WebView. */
    fun fetchImmediate(path: String, timeoutMs: Long = 30_000): PageServeClient.Response = fetch(path, timeoutMs)
    /**
     * Захватывает текущий живой канал в момент приёма запроса моста; null — страница не на связи.
     * Возвращённая функция выполняет запрос строго на этом канале и падает при его обрыве, не перетекая на переподключённый.
     */
    fun captureBridge(): ((String) -> String)? = if (state.value is PageLink.Phase.Live) ::bridge else null
    fun bridge(request: String): String
    override fun close()
}

/**
 * Page-строка каталога на телефоне (04 §2; iOS `PageSession.swift` + `PanePages.swift`): `page-attach` даёт
 * страницу и токен, по токену — канал файлов (у URL-страницы канала нет). Обрыв канала страницу не убирает:
 * переподключаемся с экспоненциальной паузой 1, 2, 4 … 30 с, а после закрытия или подтверждённого ухода сессии
 * любые запоздалые повторы и коллбэки игнорируются.
 */
class PageLink(
    private val connect: () -> HostConnection,
    override val session: String,
    private val retryBaseMs: Long = 1000,
    /** Команда захвата: `page-attach` строки или `sidebar panel attach` окна ([PageAttach.panelArgs]). */
    private val claim: String = PageAttach.args(session),
    /** Страница панели из каталога: мак отдал другую — отказ, новая придёт своим кадром. */
    private val expectPage: String? = null,
) : PageSessionLink {
    sealed interface Phase {
        data object Opening : Phase
        data class Live(val page: PresentationPage) : Phase
        /** [page] — что уже на экране (null, если ещё ничего не открывали). */
        data class Reconnecting(val page: PresentationPage?, val reason: UiText) : Phase
        data class Failed(val reason: UiText) : Phase
        /** Строки на маке больше нет (закрыли там). */
        data object Gone : Phase
    }

    private val _state = MutableStateFlow<Phase>(Phase.Opening)
    override val state: StateFlow<Phase> = _state
    private val _liveEpoch = MutableStateFlow(0L)
    override val liveEpoch: StateFlow<Long> = _liveEpoch
    override val loadLatch = PageLoadLatch()

    private val lock = Object()
    private var closed = false
    private var gone = false
    private var generation = 0L
    private var activeChannelId = 0L
    private var conn: HostConnection? = null
    @Volatile private var client: PageServeClient? = null
    private var shown: PresentationPage? = null

    override fun start() {
        val gen = synchronized(lock) {
            if (closed || gone || generation > 0L) return
            generation = 1L
            1L
        }
        launchOpen(gen, initialDelayMs = 0L)
    }

    /** Повторная попытка после [Phase.Failed] или немедленный повтор при [Phase.Reconnecting] (iOS `PageSession.open`). */
    override fun retry() {
        val oldClient: PageServeClient?
        val oldConn: HostConnection?
        val gen = synchronized(lock) {
            if (closed || gone) return
            val cur = _state.value
            if (cur is Phase.Live || cur is Phase.Opening) return
            val next = ++generation
            oldClient = client
            client = null
            oldConn = conn
            conn = null
            if (cur !is Phase.Reconnecting) {
                shown = null
                loadLatch.reset()
                _state.value = Phase.Opening
            }
            lock.notifyAll()
            next
        }
        runCatching { oldClient?.close() }
        runCatching { oldConn?.close() }
        launchOpen(gen, initialDelayMs = 0L)
    }

    /** Хост снова на связи: будим ожидание повтора или перезагружаем упавшую URL-страницу (iOS `PageSession.connected`). */
    override fun reconnectNow() {
        val oldClient: PageServeClient?
        val oldConn: HostConnection?
        val gen = synchronized(lock) {
            if (closed || gone) return
            val cur = _state.value
            if (cur is Phase.Live) {
                if (!cur.page.source.usesChannel && loadLatch.currentLoadState() == PageLoadLatch.LoadState.FAILED) {
                    _liveEpoch.value = _liveEpoch.value + 1L
                }
                return
            }
            if (cur !is Phase.Reconnecting) return
            val next = ++generation
            oldClient = client
            client = null
            oldConn = conn
            conn = null
            lock.notifyAll()
            next
        }
        runCatching { oldClient?.close() }
        runCatching { oldConn?.close() }
        launchOpen(gen, initialDelayMs = 0L)
    }

    /** Каталог подтвердил, что страница или её окно закрыты на маке (iOS `PageSession.catalog(nil)`). */
    override fun markGone() {
        val oldClient: PageServeClient?
        val oldConn: HostConnection?
        synchronized(lock) {
            if (closed || gone) return
            gone = true
            generation++
            oldClient = client
            client = null
            oldConn = conn
            conn = null
            _state.value = Phase.Gone
            lock.notifyAll()
        }
        runCatching { oldClient?.close() }
        runCatching { oldConn?.close() }
    }

    private fun launchOpen(gen: Long, initialDelayMs: Long) {
        thread(name = "page-link", isDaemon = true) { openLoop(gen, initialDelayMs) }
    }

    private fun isActive(gen: Long): Boolean = synchronized(lock) { !closed && !gone && generation == gen }

    private fun sleepWhileActive(gen: Long, delayMs: Long): Boolean {
        if (delayMs <= 0L) return isActive(gen)
        val deadline = System.nanoTime() + delayMs * 1_000_000L
        synchronized(lock) {
            while (!closed && !gone && generation == gen) {
                val remainingMs = (deadline - System.nanoTime()) / 1_000_000L
                if (remainingMs <= 0L) return true
                runCatching { lock.wait(remainingMs) }
            }
            return false
        }
    }

    private fun acquireConnection(gen: Long): HostConnection? {
        val existing = synchronized(lock) {
            if (closed || gone || generation != gen) return null
            conn
        }
        if (existing != null) return existing
        val created = connect()
        val keep = synchronized(lock) {
            if (closed || gone || generation != gen) false
            else if (conn == null) { conn = created; true }
            else false
        }
        if (!keep) {
            runCatching { created.close() }
            return synchronized(lock) { if (closed || gone || generation != gen) null else conn }
        }
        return created
    }

    private fun dropConnection(gen: Long) {
        val old = synchronized(lock) {
            if (generation != gen) null else conn.also { conn = null }
        }
        runCatching { old?.close() }
    }

    private fun dropConnectionIf(target: HostConnection) {
        val shouldClose = synchronized(lock) {
            if (conn === target) { conn = null; true } else true
        }
        if (shouldClose) runCatching { target.close() }
    }

    private fun enterReconnectingAndWait(gen: Long, failures: Int, reason: UiText): Boolean {
        synchronized(lock) {
            if (closed || gone || generation != gen) return false
            loadLatch.onConnectionLost(_liveEpoch.value)
            _state.value = Phase.Reconnecting(shown, reason)
        }
        val delay = (retryBaseMs shl (failures - 1).coerceIn(0, 5)).coerceAtMost(30 * retryBaseMs)
        return sleepWhileActive(gen, delay)
    }

    private fun openLoop(gen: Long, initialDelayMs: Long) {
        if (initialDelayMs > 0L && !sleepWhileActive(gen, initialDelayMs)) return
        var failures = 0
        while (isActive(gen)) {
            val connection = try {
                acquireConnection(gen) ?: return
            } catch (_: Exception) {
                dropConnection(gen)
                failures++
                if (!enterReconnectingAndWait(gen, failures, UiText.of(R.string.mac_no_answer))) return
                continue
            }
            val result = try {
                PageAttach.expect(connection.pageClaim(claim), expectPage)
            } catch (_: Exception) {
                dropConnection(gen)
                PageAttach.Result.NoAnswer
            }
            if (!isActive(gen)) {
                dropConnectionIf(connection)
                return
            }
            when (result) {
                is PageAttach.Result.Ok -> {
                    val page = result.page
                    var openedClient: PageServeClient? = null
                    val earlyLoss = AtomicBoolean(false)
                    val channelCommitted = AtomicBoolean(false)
                    if (page.source.usesChannel) {
                        val channelId = synchronized(lock) {
                            if (closed || gone || generation != gen) return
                            ++activeChannelId
                        }
                        try {
                            openedClient = connection.pageServe(page.token) {
                                onChannelLost(gen, channelId, earlyLoss, channelCommitted)
                            }
                        } catch (e: Exception) {
                            dropConnection(gen)
                            if (!isActive(gen)) return
                            synchronized(lock) { if (generation == gen) shown = page }
                            failures++
                            if (!enterReconnectingAndWait(gen, failures, UiText.from(e))) return
                            continue
                        }
                    }
                    val oldClient: PageServeClient?
                    var lostAlready = false
                    val committed = synchronized(lock) {
                        if (closed || gone || generation != gen) {
                            oldClient = null
                            false
                        } else if (earlyLoss.get() || openedClient?.closed == true) {
                            shown = page
                            oldClient = null
                            lostAlready = true
                            false
                        } else {
                            shown = page
                            oldClient = client
                            client = openedClient
                            channelCommitted.set(true)
                            // epoch публикуется до Phase.Live, чтобы любой наблюдатель Live сразу видел новый epoch
                            _liveEpoch.value = _liveEpoch.value + 1L
                            _state.value = Phase.Live(page)
                            lock.notifyAll()
                            true
                        }
                    }
                    if (lostAlready) {
                        runCatching { openedClient?.close() }
                        dropConnection(gen)
                        failures++
                        if (!enterReconnectingAndWait(gen, failures, UiText.of(R.string.link_dropped))) return
                        continue
                    }
                    if (!committed) {
                        runCatching { openedClient?.close() }
                        dropConnectionIf(connection)
                        return
                    }
                    if (oldClient != null && oldClient !== openedClient) runCatching { oldClient.close() }
                    return
                }
                PageAttach.Result.NoAnswer -> {
                    dropConnection(gen)
                    failures++
                    if (!enterReconnectingAndWait(gen, failures, UiText.of(R.string.mac_no_answer))) return
                }
                is PageAttach.Result.Refused -> {
                    val oldConn: HostConnection?
                    synchronized(lock) {
                        if (closed || gone || generation != gen) return
                        oldConn = conn
                        conn = null
                        if (result.reason.startsWith("no such session")) {
                            gone = true
                            _state.value = Phase.Gone
                        } else {
                            _state.value = Phase.Failed(
                                if (result.loopback) UiText.of(R.string.page_loopback) else UiText.raw(result.reason)
                            )
                        }
                        lock.notifyAll()
                    }
                    runCatching { oldConn?.close() }
                    return
                }
            }
        }
    }

    private fun onChannelLost(gen: Long, channelId: Long, earlyLoss: AtomicBoolean, channelCommitted: AtomicBoolean) {
        val nextGen = synchronized(lock) {
            if (closed || gone || generation != gen || activeChannelId != channelId) return
            if (!channelCommitted.get()) {
                // Канал успел закрыться до того, как openLoop перевёл состояние в Live
                earlyLoss.set(true)
                return
            }
            loadLatch.onConnectionLost(_liveEpoch.value)
            client = null
            val next = ++generation
            _state.value = Phase.Reconnecting(shown, UiText.of(R.string.link_dropped))
            lock.notifyAll()
            next
        }
        launchOpen(nextGen, initialDelayMs = retryBaseMs)
    }

    override val liveNow: Boolean
        get() = synchronized(lock) {
            val s = _state.value
            !closed && !gone && s is Phase.Live && (!s.page.source.usesChannel || client?.closed == false)
        }

    override fun fetchImmediate(path: String, timeoutMs: Long): PageServeClient.Response {
        val (c, cid, epoch) = synchronized(lock) {
            val cur = client
            val ep = _liveEpoch.value
            if (cur == null || cur.closed || closed || gone) {
                if (!closed && !gone) loadLatch.onConnectionLost(ep)
                Triple(null, activeChannelId, ep)
            } else {
                Triple(cur, activeChannelId, ep)
            }
        }
        if (c == null) throw PageServeClient.TransportLost("no channel")
        return try {
            c.fetch(path, timeoutMs)
        } catch (e: Exception) {
            // Любой обрыв транспорта (включая IOException при записи в SSH) защёлкивает cutShort,
            // но только для того же канала/epoch — запоздалый отказ старого не перевзводит защёлку после rejoin
            val transportError = e !is PageServeClient.Failed || e is PageServeClient.TransportLost || c.closed || e.message == "channel closed"
            if (transportError) {
                synchronized(lock) {
                    if (!closed && !gone && activeChannelId == cid) loadLatch.onConnectionLost(epoch)
                }
                if (e is PageServeClient.TransportLost) throw e
                throw PageServeClient.TransportLost(e.message ?: "channel closed")
            }
            throw e
        }
    }

    override fun captureBridge(): ((String) -> String)? {
        val bound = synchronized(lock) {
            val cur = client
            if (closed || gone || _state.value !is Phase.Live || cur == null || cur.closed) null else cur
        } ?: return null
        return { req -> bound.bridge(req) }
    }

    /** Файл страницы по абсолютному пути на маке; во время переподключения ждёт новый канал до [timeoutMs]. */
    override fun fetch(path: String, timeoutMs: Long): PageServeClient.Response {
        val until = System.currentTimeMillis() + timeoutMs
        while (true) {
            val c = client
            if (c != null && !c.closed) return c.fetch(path, (until - System.currentTimeMillis()).coerceAtLeast(1000))
            val left = until - System.currentTimeMillis()
            synchronized(lock) {
                if (closed || gone || left <= 0L) throw PageServeClient.Failed("no channel")
                runCatching { lock.wait(minOf(100L, left)) }
            }
        }
    }

    /** Запрос страницы к маку ([PageServeClient.bridge]); во время переподключения ждёт новый канал. */
    override fun bridge(request: String): String {
        val until = System.currentTimeMillis() + 30_000
        while (true) {
            val c = client
            if (c != null && !c.closed) return c.bridge(request)
            val left = until - System.currentTimeMillis()
            synchronized(lock) {
                if (closed || gone || left <= 0L) throw PageServeClient.Failed("no channel")
                runCatching { lock.wait(minOf(100L, left)) }
            }
        }
    }

    /** Уход с экрана: снимаем каналы, страница на маке остаётся; любые старые повторы игнорируются. */
    override fun close() {
        val oldClient: PageServeClient?
        val oldConn: HostConnection?
        synchronized(lock) {
            if (closed) return
            closed = true
            generation++
            oldClient = client
            client = null
            oldConn = conn
            conn = null
            lock.notifyAll()
        }
        runCatching { oldClient?.close() }
        runCatching { oldConn?.close() }
    }

    companion object {
        /** Что телефон умеет показать. */
        fun supported(source: PageSource) = source !is PageSource.Other
    }
}
