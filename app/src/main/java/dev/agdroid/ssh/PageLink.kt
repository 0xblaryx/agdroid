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
open class PageLink(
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
        data class Failed(val reason: UiText) : Phase
        /** Строки на маке больше нет (закрыли там). */
        data object Gone : Phase
    }

    private val _state = MutableStateFlow<Phase>(Phase.Opening)
    open val state: StateFlow<Phase> get() = _state
    private val lock = Object()
    private val wake = Object()
    @Volatile private var closing = false
    private var conn: HostConnection? = null
    @Volatile private var client: PageServeClient? = null
    private var shown: PresentationPage? = null

    open fun start() { thread(name = "page-link", isDaemon = true) { open(0) } }

    private fun open(failures: Int) {
        if (closing) return
        val result = try {
            val c = synchronized(lock) { if (closing) return; conn } ?: run {
                val fresh = connect()
                val discard = synchronized(lock) { if (closing) true else { conn = fresh; false } }
                if (discard) { runCatching { fresh.close() }; return }
                fresh
            }
            PageAttach.expect(c.pageClaim(claim), expectPage)
        } catch (e: Exception) {
            dropConnection()
            PageAttach.Result.NoAnswer
        }
        when (result) {
            is PageAttach.Result.Ok -> {
                val page = result.page
                shown = page
                if (page.source.usesChannel) {
                    val c = synchronized(lock) { if (closing) return; conn } ?: return retry(failures + 1, UiText.of(R.string.link_dropped))
                    val ref = arrayOfNulls<PageServeClient>(1)
                    val opened = try {
                        c.pageServe(page.token) {
                            val me = synchronized(lock) { ref[0] }
                            if (me != null) onChannelLost(me)
                        }
                    } catch (e: Exception) {
                        synchronized(lock) { client = null }
                        dropConnection(); return retry(failures + 1, UiText.from(e))
                    }
                    // замок не держится на сетевом pageServe (close() с UI-потока не подвиснет), но публикация Live атомарна
                    val outcome = synchronized(lock) {
                        ref[0] = opened
                        when {
                            closing -> -1
                            opened.closed -> {
                                client = null
                                _state.value = Phase.Reconnecting(shown, UiText.of(R.string.link_dropped))
                                0
                            }
                            else -> {
                                client = opened
                                _state.value = Phase.Live(page)
                                1
                            }
                        }
                    }
                    if (outcome < 0) { runCatching { opened.close() }; return }
                    if (outcome == 0) {
                        dropConnection()
                        return retry(failures + 1, UiText.of(R.string.link_dropped))
                    }
                } else {
                    synchronized(lock) { if (!closing) _state.value = Phase.Live(page) }
                }
            }
            PageAttach.Result.NoAnswer -> { synchronized(lock) { client = null }; dropConnection(); retry(failures + 1, UiText.of(R.string.mac_no_answer)) }
            is PageAttach.Result.Refused -> {
                synchronized(lock) { client = null }
                dropConnection()
                _state.value = if (result.reason.startsWith("no such session")) Phase.Gone else Phase.Failed(
                    if (result.loopback) UiText.of(R.string.page_loopback) else UiText.raw(result.reason))
            }
        }
    }

    private fun retry(failures: Int, reason: UiText) {
        if (closing) return
        _state.value = Phase.Reconnecting(shown, reason)
        val delay = (retryBaseMs shl (failures - 1).coerceIn(0, 5)).coerceAtMost(30 * retryBaseMs)
        pause(delay)
        open(failures)
    }

    private fun onChannelLost(lost: PageServeClient) {
        val mine = synchronized(lock) {
            if (closing || client !== lost) false
            else {
                client = null
                _state.value = Phase.Reconnecting(shown, UiText.of(R.string.link_dropped))
                true
            }
        }
        if (!mine) return
        dropConnection()
        thread(name = "page-link", isDaemon = true) {
            pause(retryBaseMs)
            open(0)
        }
    }

    private fun pause(ms: Long) = synchronized(wake) { if (!closing && ms > 0) runCatching { wake.wait(ms) } }

    private fun dropConnection() {
        val old = synchronized(lock) { conn.also { conn = null } }
        runCatching { old?.close() }
    }

    /** Файл страницы по абсолютному пути на маке; во время переподключения ждёт новый канал до [timeoutMs]. */
    open fun fetch(path: String, timeoutMs: Long = 30_000): PageServeClient.Response {
        val until = System.currentTimeMillis() + timeoutMs
        while (true) {
            val c = client
            if (c != null && !c.closed) return c.fetch(path, (until - System.currentTimeMillis()).coerceAtLeast(1000))
            if (closing || System.currentTimeMillis() > until) throw PageServeClient.Failed("no channel")
            Thread.sleep(100)
        }
    }

    /** Жива ли именно страница [token] прямо сейчас: проверяет и фазу, и флаг закрытия канала без задержки onClosed. */
    open fun isLive(token: String): Boolean {
        val (live, c) = synchronized(lock) { (_state.value as? Phase.Live) to client }
        if (closing || live == null || live.page.token != token) return false
        return !live.page.source.usesChannel || (c != null && !c.closed)
    }

    /**
     * Запрос страницы к маку ([PageServeClient.bridge]). Пока связь не жива, отказывает сразу, не дожидаясь нового
     * канала: действие, вызванное во время переподключения, не должно сработать позже на новом канале.
     */
    open fun bridge(request: String): String = bridge(request, expectedToken = null)

    /**
     * Запрос моста строго через канал страницы с токеном [expectedToken] (если задан): рабочий поток старого WebView,
     * проснувшийся уже после переподключения, не выполнит команду на новом канале.
     */
    open fun bridge(request: String, expectedToken: String?): String {
        val (live, c) = synchronized(lock) { (_state.value as? Phase.Live) to client }
        if (closing || live == null || (expectedToken != null && live.page.token != expectedToken) || c == null || c.closed) {
            throw PageServeClient.Failed("channel closed")
        }
        return c.bridge(request)
    }

    /** Уход с экрана: снимаем каналы, страница на маке остаётся. */
    override fun close() {
        val (oldClient, oldConn) = synchronized(lock) {
            closing = true
            val c = client.also { client = null }
            val h = conn.also { conn = null }
            c to h
        }
        synchronized(wake) { wake.notifyAll() }
        if (oldClient != null || oldConn != null) {
            thread(name = "page-link-close", isDaemon = true) {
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
