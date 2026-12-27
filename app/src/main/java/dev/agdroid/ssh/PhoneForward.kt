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
class PhoneForward private constructor(val page: ForwardedPage, private val listeners: List<ServerSocket>, private val tunnel: (String, Int) -> Tunnel) : Closeable {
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
        open += socket
        val t = try { tunnel(page.host, page.port) } catch (_: Exception) { runCatching { socket.close() }; open -= socket; return }
        open += t
        // закрытие одной стороны сначала закрывает запись на другой, чтобы хвост ответа дошёл (04 §6 п.4)
        val up = thread(name = "forward-up", isDaemon = true) {
            runCatching { socket.getInputStream().copyTo(t.output, 16 * 1024) }
            runCatching { t.output.close() }
        }
        runCatching { t.input.copyTo(socket.getOutputStream(), 16 * 1024); socket.getOutputStream().flush() }
        runCatching { socket.shutdownOutput() }
        up.join(30_000)
        runCatching { t.close() }; runCatching { socket.close() }
        open -= t; open -= socket
    }

    override fun close() = stop()

    fun stop() {
        stopped = true
        listeners.forEach { runCatching { it.close() } }
        // на Linux порт перестаёт принимать, только когда поток в accept() выйдет, а не на close()
        acceptors.forEach { it.join(1_000) }
        synchronized(open) { open.toList() }.forEach { runCatching { it.close() } }
        open.clear()
    }

    companion object {
        /** null — не loopback-адрес или порт телефона не открылся. Слушатель только на loopback телефона; [port] пробуем первым. */
        fun start(url: String, port: Int = 0, tunnel: (String, Int) -> Tunnel): PhoneForward? {
            val page = ForwardedPage.of(url) ?: return null
            // слушаем там, где WebView будет искать хост страницы (iOS `PhoneForward.binds`)
            val hosts = when (page.host) { "::1" -> listOf("::1"); "127.0.0.1" -> listOf("127.0.0.1"); else -> listOf("127.0.0.1", "::1") }
            repeat(5) { attempt ->
                val open = mutableListOf<ServerSocket>()
                try {
                    for (host in hosts) open += bind(host, open.firstOrNull()?.localPort ?: if (attempt == 0) port else 0) ?: continue
                    return PhoneForward(page, open, tunnel).also { f -> f.listeners.forEach { f.acceptors += f.accept(it) } }
                } catch (_: java.io.IOException) {
                    // порт на ::1 занят другим приложением: страница попала бы к нему — берём другой порт
                    open.forEach { runCatching { it.close() } }
                }
            }
            return null
        }

        /** null — на телефоне нет IPv6: до localhost дойдут и по 127.0.0.1. */
        private fun bind(host: String, port: Int): ServerSocket? {
            val address = InetAddress.getByName(host)
            if (port != 0 && java.net.NetworkInterface.getByInetAddress(address) == null) return null
            val s = ServerSocket()
            try { s.reuseAddress = false; s.bind(InetSocketAddress(address, port), 50) } catch (e: java.io.IOException) { s.close(); throw e }
            return s
        }
    }
}
