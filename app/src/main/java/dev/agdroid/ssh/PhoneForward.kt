package dev.agdroid.ssh

import dev.agdroid.core.ForwardedPage
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import kotlin.concurrent.thread

/** Хост запретил `direct-tcpip` политикой (`SSH_OPEN_ADMINISTRATIVELY_PROHIBITED`, код 1): старые опции ключа. */
open class ForwardProhibited(cause: Throwable? = null) : IOException("forward administratively prohibited", cause)

/**
 * Проброс dev-сервера мака на телефон (04 §6, `iOS/Pages/PhoneForward.swift`): слушатель на свободном порту loopback
 * телефона, на каждое соединение — свой ssh-канал `direct-tcpip` к адресу страницы на маке. Закрытие страницы — [stop].
 */
class PhoneForward private constructor(
    val page: ForwardedPage,
    private val listeners: List<ServerSocket>,
    private val onRefused: (PhoneForward, ForwardProhibited) -> Unit,
    private val tunnel: (String, Int) -> Tunnel,
) : Closeable {
    /** Канал до мака: поток в обе стороны. */
    interface Tunnel : Closeable { val input: InputStream; val output: OutputStream }

    val port: Int get() = listeners.first().localPort
    /** URL для WebView. */
    val url: String get() = page.local(port)
    private val stateLock = Any()
    private val sockets = mutableSetOf<Socket>()
    private val tunnels = mutableSetOf<Tunnel>()
    @Volatile private var stopped = false
    private val acceptors = mutableListOf<Thread>()
    /** Тестовый хук выхода серверного worker-потока соединения `forward-conn`. */
    @Volatile internal var onWorkerExit: (() -> Unit)? = null

    private fun accept(server: ServerSocket) = thread(name = "forward-accept", isDaemon = true) {
        while (!stopped) {
            val socket = try { server.accept() } catch (_: Exception) { break }
            thread(name = "forward-conn", isDaemon = true) {
                try { serve(socket) } finally { onWorkerExit?.invoke() }
            }
        }
    }

    private fun serve(socket: Socket) {
        val admittedSocket = synchronized(stateLock) {
            if (stopped) false else { sockets += socket; true }
        }
        if (!admittedSocket) { runCatching { socket.close() }; return }
        val t = try {
            tunnel(page.host, page.port)
        } catch (e: ForwardProhibited) {
            synchronized(stateLock) { sockets -= socket }
            runCatching { socket.close() }
            if (!stopped) onRefused(this, e)
            return
        } catch (_: Exception) {
            synchronized(stateLock) { sockets -= socket }
            runCatching { socket.close() }
            return
        }
        // Атомарная регистрация туннеля с проверкой stop(): исключает гонку между возвратом tunnel() и stop()
        val admittedTunnel = synchronized(stateLock) {
            if (stopped) {
                sockets -= socket
                false
            } else {
                tunnels += t
                true
            }
        }
        if (!admittedTunnel) {
            runCatching { socket.close() }
            runCatching { t.close() }
            return
        }
        // закрытие одной стороны сначала закрывает запись на другой, чтобы хвост ответа дошёл (04 §6 п.4)
        val up = thread(name = "forward-up", isDaemon = true) {
            runCatching { socket.getInputStream().copyTo(t.output, 16 * 1024) }
            runCatching { t.output.close() }
        }
        runCatching { t.input.copyTo(socket.getOutputStream(), 16 * 1024); socket.getOutputStream().flush() }
        runCatching { socket.shutdownOutput() }
        up.join(30_000)
        synchronized(stateLock) { tunnels -= t; sockets -= socket }
        runCatching { t.close() }; runCatching { socket.close() }
    }

    override fun close() = stop()

    fun stop() {
        val initialSockets: List<Socket>
        val initialTunnels: List<Tunnel>
        synchronized(stateLock) {
            stopped = true
            initialSockets = sockets.toList().also { sockets.clear() }
            initialTunnels = tunnels.toList().also { tunnels.clear() }
        }
        // Локальные слушатели и loopback-сокеты закрываем сразу (мгновенно), а SSH-туннели — вне UI-потока:
        // в sshlib 2.2.53 закрытие канала шлёт CHANNEL_CLOSE и может ждать застрявшую запись или rekey.
        listeners.forEach { runCatching { it.close() } }
        initialSockets.forEach { runCatching { it.close() } }
        // на Linux порт перестаёт принимать, только когда поток в accept() выйдет, а не на close()
        acceptors.forEach { it.join(1_000) }
        val remainingSockets: List<Socket>
        val remainingTunnels: List<Tunnel>
        synchronized(stateLock) {
            remainingSockets = sockets.toList().also { sockets.clear() }
            remainingTunnels = tunnels.toList().also { tunnels.clear() }
        }
        remainingSockets.forEach { runCatching { it.close() } }
        val allTunnels = initialTunnels + remainingTunnels
        if (allTunnels.isNotEmpty()) {
            thread(name = "forward-tunnel-close", isDaemon = true) {
                allTunnels.forEach { runCatching { it.close() } }
            }
        }
    }

    companion object {
        /** null — не loopback-адрес или порт телефона не открылся. Слушатель только на loopback телефона. */
        fun start(url: String, onRefused: (PhoneForward, ForwardProhibited) -> Unit = { _, _ -> }, tunnel: (String, Int) -> Tunnel): PhoneForward? {
            val page = ForwardedPage.of(url) ?: return null
            val v4 = runCatching { ServerSocket().apply { reuseAddress = false; bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 50) } }.getOrNull() ?: return null
            // «localhost» WebView может искать и по ::1 — тот же порт там, если свободен
            val v6 = if (page.host == "127.0.0.1") null else runCatching {
                ServerSocket().apply { bind(InetSocketAddress(InetAddress.getByName("::1"), v4.localPort), 50) }
            }.getOrNull()
            return PhoneForward(page, listOfNotNull(v4, v6), onRefused, tunnel).also { f -> f.listeners.forEach { f.acceptors += f.accept(it) } }
        }
    }
}
