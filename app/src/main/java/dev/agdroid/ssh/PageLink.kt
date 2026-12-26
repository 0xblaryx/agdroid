package dev.agdroid.ssh

import dev.agdroid.R
import dev.agdroid.core.PageAttach
import dev.agdroid.core.PageSource
import dev.agdroid.core.PresentationPage
import dev.agdroid.core.UiText
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.concurrent.thread

/**
 * Page-строка каталога на телефоне (04 §2): `page-attach` даёт страницу и токен, по токену — канал файлов.
 * Обрыв канала страницу не убирает: открываем заново через секунду (новый токен), WebView остаётся.
 * Мак недоступен — повтор 1, 2, 4 … 30 с; отказ мака — конец, с его причиной.
 */
class PageLink(
    private val connect: () -> HostConnection,
    val session: String,
    private val retryBaseMs: Long = 1000,
    /** Команда захвата: `page-attach` строки или `sidebar panel attach` окна ([PageAttach.panelArgs]). */
    private val claim: String = PageAttach.args(session),
    /** Страница панели из каталога: мак отдал другую — отказ, новая придёт своим кадром. */
    private val expectPage: String? = null,
) : AutoCloseable {
    sealed interface Phase {
        data object Opening : Phase
        data class Live(val page: PresentationPage) : Phase
        /** [page] — что уже на экране (null, если ещё ничего не открывали). */
        data class Reconnecting(val page: PresentationPage?, val reason: UiText) : Phase
        data class Failed(val reason: UiText, val stop: CatalogStream.StopReason? = null) : Phase
        /** Строки на маке больше нет (закрыли там). */
        data object Gone : Phase
    }

    private val _state = MutableStateFlow<Phase>(Phase.Opening)
    val state: StateFlow<Phase> = _state
    private val lock = Object()
    @Volatile private var closing = false
    private var conn: HostConnection? = null
    private var activeAbort: HostConnection.DialAbort? = null
    @Volatile private var client: PageServeClient? = null
    private var shown: PresentationPage? = null

    fun start() { thread(name = "page-link", isDaemon = true) { open(0) } }

    private fun getConnection(): HostConnection {
        synchronized(lock) {
            if (closing) throw java.io.IOException("page link closed")
            conn?.let { return it }
        }
        val abort = HostConnection.DialAbort()
        synchronized(lock) {
            if (closing) throw java.io.IOException("page link closed")
            conn?.let { return it }
            activeAbort = abort
        }
        val fresh = try {
            HostConnection.withAbort(abort) { connect() }
        } finally {
            synchronized(lock) { if (activeAbort === abort) activeAbort = null }
        }
        val adopted = synchronized(lock) {
            if (closing || abort.isAborted) null
            else conn ?: fresh.also { conn = it }
        }
        if (adopted !== fresh) runCatching { fresh.close() }
        return adopted ?: throw java.io.IOException("page link closed")
    }

    private fun open(failures: Int) {
        if (closing) return
        val result = try {
            val c = getConnection()
            if (closing) return
            PageAttach.expect(c.pageClaim(claim), expectPage)
        } catch (e: Exception) {
            dropConnection()
            if (closing) return
            if (e.waitsForUser()) {
                _state.value = Phase.Failed(UiText.from(e), stop = stopReasonOf(e))
                return
            }
            PageAttach.Result.NoAnswer
        }
        if (closing) return
        when (result) {
            is PageAttach.Result.Ok -> {
                val page = result.page
                shown = page
                if (page.source.usesChannel) {
                    try {
                        val c = getConnection()
                        if (closing) return
                        val cl = c.pageServe(page.token, { onChannelLost() }, guard = { !closing })
                        val kept = synchronized(lock) {
                            if (closing) false else { client = cl; true }
                        }
                        if (!kept) {
                            runCatching { cl.close() }
                            return
                        }
                    } catch (e: Exception) {
                        dropConnection()
                        if (closing) return
                        if (e.waitsForUser()) {
                            _state.value = Phase.Failed(UiText.from(e), stop = stopReasonOf(e))
                            return
                        }
                        return retry(failures + 1, UiText.from(e))
                    }
                }
                if (!closing) _state.value = Phase.Live(page)
            }
            PageAttach.Result.NoAnswer -> { dropConnection(); retry(failures + 1, UiText.of(R.string.mac_no_answer)) }
            is PageAttach.Result.Refused -> _state.value = if (result.reason.startsWith("no such session")) Phase.Gone else Phase.Failed(
                if (result.loopback) UiText.of(R.string.page_loopback) else UiText.raw(result.reason))
        }
    }

    private fun waitDelay(ms: Long): Boolean = synchronized(lock) {
        val deadline = System.nanoTime() + ms * 1_000_000L
        while (!closing) {
            val left = (deadline - System.nanoTime()) / 1_000_000L
            if (left <= 0) break
            try { lock.wait(left) } catch (_: InterruptedException) { return false }
        }
        !closing
    }

    private fun retry(failures: Int, reason: UiText) {
        if (closing) return
        _state.value = Phase.Reconnecting(shown, reason)
        val delay = (retryBaseMs shl (failures - 1).coerceIn(0, 5)).coerceAtMost(30 * retryBaseMs)
        if (waitDelay(delay)) open(failures)
    }

    private fun onChannelLost() {
        if (closing) return
        thread(name = "page-link", isDaemon = true) {
            if (closing) return@thread
            _state.value = Phase.Reconnecting(shown, UiText.of(R.string.link_dropped))
            if (waitDelay(retryBaseMs)) open(0)
        }
    }

    private fun stopReasonOf(e: Throwable): CatalogStream.StopReason = when (e) {
        is HostKeyMismatch -> CatalogStream.StopReason.HOST_KEY_CHANGED
        is KeyRefused -> CatalogStream.StopReason.KEY_REFUSED
        is PresenceNeeded -> e.stopReason()
        else -> CatalogStream.StopReason.OTHER
    }

    private fun dropConnection() {
        val old = synchronized(lock) { conn.also { conn = null } }
        runCatching { old?.close() }
    }

    /** Файл страницы по абсолютному пути на маке; во время переподключения ждёт новый канал до [timeoutMs]. */
    fun fetch(path: String, timeoutMs: Long = 30_000): PageServeClient.Response {
        val until = System.currentTimeMillis() + timeoutMs
        while (true) {
            val c = client
            if (c != null && !c.closed) return c.fetch(path, (until - System.currentTimeMillis()).coerceAtLeast(1000))
            if (closing || System.currentTimeMillis() > until) throw PageServeClient.Failed("no channel")
            Thread.sleep(100)
        }
    }

    /** Запрос страницы к маку ([PageServeClient.bridge]); во время переподключения ждёт новый канал. */
    fun bridge(request: String): String {
        val until = System.currentTimeMillis() + 30_000
        while (true) {
            val c = client
            if (c != null && !c.closed) return c.bridge(request)
            if (closing || System.currentTimeMillis() > until) throw PageServeClient.Failed("no channel")
            Thread.sleep(100)
        }
    }

    /** Уход с экрана: мгновенно отцепляем и закрываем каналы и pre-adoption вход в фоне (не блокируя Main). */
    override fun close() {
        val oldAbort: HostConnection.DialAbort?
        val oldClient: PageServeClient?
        val oldConn: HostConnection?
        synchronized(lock) {
            if (closing) return
            closing = true
            oldAbort = activeAbort.also { activeAbort = null }
            oldClient = client.also { client = null }
            oldConn = conn.also { conn = null }
            lock.notifyAll()
        }
        if (oldAbort != null || oldClient != null || oldConn != null) {
            thread(name = "page-link-close", isDaemon = true) {
                runCatching { oldAbort?.abort() }
                runCatching { oldClient?.close() }
                runCatching { oldConn?.close() }
            }
        }
    }

    companion object {
        /** Что телефон умеет показать. */
        fun supported(source: PageSource) = source !is PageSource.Other
    }
}
