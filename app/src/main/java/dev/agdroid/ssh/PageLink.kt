package dev.agdroid.ssh

import dev.agdroid.R
import dev.agdroid.core.Backoff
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
 * Мак недоступен — общий backoff 1, 2, 4, 8, 16, 30, 30, 30, 256, 300 с; отказ мака — конец, с его причиной.
 */
class PageLink(
    private val connect: () -> HostConnection,
    val session: String,
    private val retryBaseMs: Long = 1000,
    /** Команда захвата: `page-attach` строки или `sidebar panel attach` окна ([PageAttach.panelArgs]). */
    private val claim: String = PageAttach.args(session),
    /** Страница панели из каталога: мак отдал другую — отказ, новая придёт своим кадром. */
    private val expectPage: String? = null,
    private val backoffMs: (Int) -> Long = defaultBackoff(retryBaseMs),
    private val sleep: ((Long) -> Unit)? = null,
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
    private val wake = Object()
    @Volatile private var closing = false
    private var conn: HostConnection? = null
    private var pendingLogin: HostConnection.CancelHandle? = null
    @Volatile private var client: PageServeClient? = null
    private var shown: PresentationPage? = null

    fun start() { thread(name = "page-link", isDaemon = true) { openLoop() } }

    private fun acquireConnection(): HostConnection? {
        val existing = synchronized(lock) { if (closing) return null else conn }
        if (existing != null) return existing
        val handle = HostConnection.CancelHandle()
        synchronized(lock) {
            if (closing) {
                handle.cancel()
                return null
            }
            pendingLogin = handle
        }
        val fresh = try {
            HostConnection.withCancel(handle) { connect() }
        } finally {
            synchronized(lock) {
                if (pendingLogin === handle) pendingLogin = null
            }
        }
        val adopted = synchronized(lock) {
            if (closing) {
                false
            } else {
                conn = fresh
                true
            }
        }
        if (!adopted) {
            runCatching { fresh.close() }
            return null
        }
        return fresh
    }

    private fun openLoop(backoff: Backoff = Backoff(backoffMs), initialDelayMs: Long = 0L) {
        if (initialDelayMs > 0L) waitBackoff(initialDelayMs)
        while (!closing) {
            var connectFailure: UiText? = null
            val result = try {
                val c = acquireConnection() ?: return
                PageAttach.expect(c.pageClaim(claim), expectPage)
            } catch (e: Exception) {
                dropConnection()
                connectFailure = UiText.from(e)
                PageAttach.Result.NoAnswer
            }
            if (closing) { dropConnection(); return }
            when (result) {
                is PageAttach.Result.Ok -> {
                    val page = result.page
                    shown = page
                    if (page.source.usesChannel) {
                        try {
                            val c = synchronized(lock) { conn } ?: throw ConnectionFailedException(UiText.of(R.string.link_dropped))
                            client = c.pageServe(page.token) { onChannelLost() }
                        } catch (e: Exception) {
                            dropConnection()
                            if (closing) return
                            _state.value = Phase.Reconnecting(shown, UiText.from(e))
                            waitBackoff(backoff.nextDelayMs())
                            continue
                        }
                    }
                    if (closing) { runCatching { client?.close() }; dropConnection(); return }
                    backoff.reset()
                    _state.value = Phase.Live(page)
                    return
                }
                PageAttach.Result.NoAnswer -> {
                    dropConnection()
                    if (closing) return
                    _state.value = Phase.Reconnecting(shown, connectFailure ?: UiText.of(R.string.mac_no_answer))
                    waitBackoff(backoff.nextDelayMs())
                }
                is PageAttach.Result.Refused -> {
                    _state.value = if (result.reason.startsWith("no such session")) Phase.Gone else Phase.Failed(
                        if (result.loopback) UiText.of(R.string.page_loopback) else UiText.raw(result.reason))
                    return
                }
            }
        }
    }

    private fun waitBackoff(ms: Long) {
        if (sleep != null) sleep.invoke(ms)
        else synchronized(wake) { if (!closing) runCatching { wake.wait(ms) } }
    }

    private fun onChannelLost() {
        if (closing) return
        thread(name = "page-link", isDaemon = true) {
            if (closing) return@thread
            dropConnection()
            _state.value = Phase.Reconnecting(shown, UiText.of(R.string.link_dropped))
            // Match iOS PageSession (PageSession.swift:82-87,151-165,261-263): initial 1s pause before a fresh
            // failed-claim counter, yielding 1, 1, 2, 4, 8, 16, 30, 30, 30, 256, 300… s on repeated failure.
            openLoop(backoff = Backoff(backoffMs), initialDelayMs = backoffMs(1))
        }
    }

    private fun dropConnection() {
        val c = synchronized(lock) { conn.also { conn = null } }
        runCatching { c?.close() }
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

    /** Уход с экрана: снимаем каналы, страница на маке остаётся. Никогда не ждёт блокирующий connect(). */
    override fun close() {
        val (pending, c, cl) = synchronized(lock) {
            closing = true
            Triple(
                pendingLogin.also { pendingLogin = null },
                conn.also { conn = null },
                client.also { client = null },
            )
        }
        synchronized(wake) { wake.notifyAll() }
        pending?.cancel()
        runCatching { cl?.close() }
        runCatching { c?.close() }
    }

    companion object {
        /** Что телефон умеет показать. */
        fun supported(source: PageSource) = source !is PageSource.Other

        private fun defaultBackoff(baseMs: Long): (Int) -> Long =
            if (baseMs == 1000L) Backoff::delayMs
            else { n -> (Backoff.delayMs(n) * baseMs / 1000L).coerceAtLeast(1L) }
    }
}
