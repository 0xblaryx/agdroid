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
    private val connect: () -> HostConnection = { error("PageLink connect not provided") },
    val session: String,
    private val retryBaseMs: Long = 1000,
    /** Команда захвата: `page-attach` строки или `sidebar panel attach` окна ([PageAttach.panelArgs]). */
    private val claim: String = PageAttach.args(session),
    /** Страница панели из каталога: мак отдал другую — отказ, новая придёт своим кадром. */
    private val expectPage: String? = null,
    /** Проверка актуального допуска хоста перед захватом страницы. */
    private val admitted: () -> Boolean = { true },
    /** Подключение с ручкой отмены (DNS/dial/KEX/USERAUTH); по умолчанию вызывает [connect]. */
    private val connectAttempt: (AbortHandle) -> HostConnection = { connect() },
) : AutoCloseable {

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
    val state: StateFlow<Phase> = _state
    private val lock = Object()
    @Volatile private var closing = false
    private var conn: HostConnection? = null
    private var currentAbort: AbortHandle? = null
    @Volatile private var client: PageServeClient? = null
    private var shown: PresentationPage? = null

    private fun active(): Boolean = !closing && admitted()

    fun start() { thread(name = "page-link", isDaemon = true) { open(0) } }

    private fun open(failures: Int) {
        if (!active()) return
        val result = try {
            val c = obtainConnection() ?: return
            if (!active()) { dropConnection(); return }
            PageAttach.expect(c.pageClaim(claim, admitted = ::active), expectPage)
        } catch (e: Exception) {
            dropConnection()
            PageAttach.Result.NoAnswer
        }
        if (!active()) { dropConnection(); return }
        when (result) {
            is PageAttach.Result.Ok -> {
                val page = result.page
                shown = page
                if (page.source.usesChannel) {
                    try {
                        val c = synchronized(lock) { if (active()) conn else null } ?: return
                        val cl = c.pageServe(page.token, admitted = ::active) { onChannelLost() }
                        val kept = synchronized(lock) {
                            if (active()) { client = cl; true } else false
                        }
                        if (!kept) { runCatching { cl.close() }; return }
                    } catch (e: Exception) {
                        dropConnection(); return retry(failures + 1, UiText.from(e))
                    }
                }
                if (active()) _state.value = Phase.Live(page)
            }
            PageAttach.Result.NoAnswer -> { dropConnection(); retry(failures + 1, UiText.of(R.string.mac_no_answer)) }
            is PageAttach.Result.Refused -> if (active()) {
                _state.value = if (result.reason.startsWith("no such session")) Phase.Gone else Phase.Failed(
                    if (result.loopback) UiText.of(R.string.page_loopback) else UiText.raw(result.reason))
            }
        }
    }

    /** Получает соединение без удержания [lock] на время DNS/KEX/USERAUTH, чтобы [close] на Main никогда не ждал вход. */
    private fun obtainConnection(): HostConnection? {
        val existing = synchronized(lock) { if (active()) conn else null }
        if (existing != null) return existing
        val attempt = AbortHandle()
        val registered = synchronized(lock) {
            if (!active()) false
            else {
                currentAbort = attempt
                true
            }
        }
        if (!registered) { attempt.abort(); return null }
        val fresh = try {
            connectAttempt(attempt)
        } finally {
            synchronized(lock) { if (currentAbort === attempt) currentAbort = null }
        }
        val adopted = synchronized(lock) {
            if (!active()) false
            else {
                val prev = conn
                conn = fresh
                if (prev != null && prev !== fresh) thread(name = "page-link-close", isDaemon = true) { runCatching { prev.close() } }
                true
            }
        }
        if (!adopted) {
            thread(name = "page-link-close", isDaemon = true) { runCatching { fresh.close() } }
            return null
        }
        return fresh
    }

    private fun retry(failures: Int, reason: UiText) {
        if (!active()) return
        _state.value = Phase.Reconnecting(shown, reason)
        val delay = (retryBaseMs shl (failures - 1).coerceIn(0, 5)).coerceAtMost(30 * retryBaseMs)
        try { Thread.sleep(delay) } catch (_: InterruptedException) { return }
        open(failures)
    }

    private fun onChannelLost() {
        if (!active()) return
        thread(name = "page-link", isDaemon = true) {
            if (!active()) return@thread
            _state.value = Phase.Reconnecting(shown, UiText.of(R.string.link_dropped))
            try { Thread.sleep(retryBaseMs) } catch (_: InterruptedException) { return@thread }
            open(0)
        }
    }

    private fun dropConnection() {
        val toClose = synchronized(lock) { val c = conn; conn = null; c }
        if (toClose != null) thread(name = "page-link-close", isDaemon = true) { runCatching { toClose.close() } }
    }

    /** Файл страницы по абсолютному пути на маке; во время переподключения ждёт новый канал до [timeoutMs]. */
    fun fetch(path: String, timeoutMs: Long = 30_000): PageServeClient.Response {
        val until = System.currentTimeMillis() + timeoutMs
        while (true) {
            if (!active()) throw PageServeClient.Failed("no channel")
            val c = client
            if (c != null && !c.closed) return c.fetch(path, (until - System.currentTimeMillis()).coerceAtLeast(1000))
            if (System.currentTimeMillis() > until) throw PageServeClient.Failed("no channel")
            Thread.sleep(100)
        }
    }

    /** Запрос страницы к маку ([PageServeClient.bridge]); во время переподключения ждёт новый канал. */
    fun bridge(request: String): String {
        val until = System.currentTimeMillis() + 30_000
        while (true) {
            if (!active()) throw PageServeClient.Failed("no channel")
            val c = client
            if (c != null && !c.closed) return c.bridge(request)
            if (System.currentTimeMillis() > until) throw PageServeClient.Failed("no channel")
            Thread.sleep(100)
        }
    }

    /** Уход с экрана: отвязывает и рвёт вход/транспорт неблокирующе, не ожидая зависшего SSH или CHANNEL_CLOSE на Main. */
    override fun close() {
        closing = true
        val abort: AbortHandle?
        val toCloseConn: HostConnection?
        val toCloseClient: PageServeClient?
        synchronized(lock) {
            abort = currentAbort; currentAbort = null
            toCloseConn = conn; conn = null
            toCloseClient = client; client = null
        }
        abort?.abort()
        if (toCloseConn != null || toCloseClient != null) {
            thread(name = "page-link-close", isDaemon = true) {
                // Сначала рвём транспорт/сокет, потом канал: зависший CHANNEL_CLOSE не задержит закрытие сокета.
                runCatching { toCloseConn?.close() }
                runCatching { toCloseClient?.close() }
            }
        }
    }

    companion object {
        /** Что телефон умеет показать. */
        fun supported(source: PageSource) = source !is PageSource.Other
    }
}
