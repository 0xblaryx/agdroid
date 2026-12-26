package dev.agdroid.ssh

import dev.agdroid.core.ForwardedPage
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import kotlin.concurrent.thread

/**
 * Проброс dev-сервера мака на телефон (04 §6, `iOS/Pages/PhoneForward.swift`): слушатель на свободном порту loopback
 * телефона, на каждое соединение — свой ssh-канал `direct-tcpip` к адресу страницы на маке. Закрытие страницы — [stop].
 */
class PhoneForward private constructor(
    val page: ForwardedPage,
    private val listeners: List<ServerSocket>,
    private val admitted: () -> Boolean,
    private val tunnel: (String, Int, () -> Boolean) -> Tunnel,
) : Closeable {
    /** Канал до мака: поток в обе стороны. */
    interface Tunnel : Closeable { val input: InputStream; val output: OutputStream }

    val port: Int get() = listeners.first().localPort
    /** URL для WebView. */
    val url: String get() = page.local(port)
    private val open = Collections.synchronizedSet(mutableSetOf<Closeable>())
    @Volatile private var stopped = false
    private val acceptors = mutableListOf<Thread>()

    private fun accept(server: ServerSocket) = thread(name = "forward-accept", isDaemon = true) {
        while (!stopped) {
            val socket = try { server.accept() } catch (_: Exception) { break }
            thread(name = "forward-conn", isDaemon = true) { serve(socket) }
        }
    }

    private fun serve(socket: Socket) {
        val allowed: () -> Boolean = { !stopped && admitted() }
        if (!allowed()) { runCatching { socket.close() }; return }
        open += socket
        val t = try {
            if (!allowed()) throw java.io.InterruptedIOException("host retired")
            tunnel(page.host, page.port, allowed)
        } catch (_: Exception) { runCatching { socket.close() }; open -= socket; return }
        open += t
        // закрытие одной стороны сначала закрывает запись на другой, чтобы хвост ответа дошёл (04 §6 п.4);
        // каждый кусок проверяет allowed(), чтобы после Forget/закрытия страницы данные не уходили на мак.
        val up = thread(name = "forward-up", isDaemon = true) {
            runCatching {
                val input = socket.getInputStream()
                val buf = ByteArray(16 * 1024)
                while (allowed()) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (!allowed()) break
                    t.output.write(buf, 0, n)
                    t.output.flush()
                }
            }
            runCatching { t.output.close() }
        }
        runCatching {
            val out = socket.getOutputStream()
            val buf = ByteArray(16 * 1024)
            while (allowed()) {
                val n = t.input.read(buf)
                if (n < 0) break
                if (!allowed()) break
                out.write(buf, 0, n)
                out.flush()
            }
        }
        runCatching { socket.shutdownOutput() }
        up.join(if (allowed()) 30_000 else 500)
        runCatching { t.close() }; runCatching { socket.close() }
        open -= t; open -= socket
    }

    override fun close() = stop(wait = true)

    fun stop(wait: Boolean = true) {
        stopped = true
        listeners.forEach { runCatching { it.close() } }
        val cleanup = {
            // на Linux порт перестаёт принимать, только когда поток в accept() выйдет, а не на close()
            acceptors.forEach { it.join(1_000) }
            synchronized(open) { open.toList() }.forEach { runCatching { it.close() } }
            open.clear()
        }
        if (wait) cleanup() else thread(name = "forward-stop", isDaemon = true) { cleanup() }
    }

    companion object {
        /** null — не loopback-адрес или порт телефона не открылся. Слушатель только на loopback телефона. */
        fun start(url: String, admitted: () -> Boolean = { true }, tunnel: (String, Int) -> Tunnel): PhoneForward? =
            startGated(url, admitted) { h, p, _ -> tunnel(h, p) }

        /** Вариант с передачей актуального допуска страницы+хоста вплоть до открытия `direct-tcpip`. */
        internal fun startGated(url: String, admitted: () -> Boolean = { true }, tunnel: (String, Int, () -> Boolean) -> Tunnel): PhoneForward? {
            if (!admitted()) return null
            val page = ForwardedPage.of(url) ?: return null
            val v4 = runCatching { ServerSocket().apply { reuseAddress = false; bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 50) } }.getOrNull() ?: return null
            // «localhost» WebView может искать и по ::1 — тот же порт там, если свободен
            val v6 = if (page.host == "127.0.0.1") null else runCatching {
                ServerSocket().apply { bind(InetSocketAddress(InetAddress.getByName("::1"), v4.localPort), 50) }
            }.getOrNull()
            return PhoneForward(page, listOfNotNull(v4, v6), admitted, tunnel).also { f -> f.listeners.forEach { f.acceptors += f.accept(it) } }
        }
    }
}
