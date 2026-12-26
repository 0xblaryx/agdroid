package dev.agdroid.ssh

import dev.agdroid.core.HasUiText
import dev.agdroid.core.UiText
import dev.agdroid.R
import com.trilead.ssh2.ChannelCondition
import com.trilead.ssh2.Connection
import com.trilead.ssh2.ServerHostKeyVerifier
import com.trilead.ssh2.Session
import com.trilead.ssh2.auth.SignatureProxy
import dev.agdroid.core.Remote
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Base64
import java.security.KeyPair

/** Как проверять ключ мака при подключении. */
sealed interface HostCheck {
    /** Сопряжение: отпечаток предъявленного ключа должен быть среди отпечатков из QR. */
    data class Fingerprints(val allowed: List<String>) : HostCheck
    /** Обычный вход: ключ должен совпасть байт в байт с закреплённым (`"<type> <base64>"`). */
    data class Pinned(val openSshKey: String) : HostCheck
}

/** [presented] — отпечаток ключа, что показал хост сейчас (`SHA256:…`). */
class HostKeyMismatch(override val text: UiText, val presented: String = "") : IOException(text.toString()), HasUiText
class KeyRefused : IOException("phone key refused"), HasUiText { override val text = UiText.of(R.string.key_refused) }

/**
 * Одно ssh-соединение с маком; на каждую команду свой канал (docs/protocol/01 §1).
 * Ключ предлагается ровно один раз и только publickey: повторные отказы OpenSSH наказывает блокировкой.
 */
class HostConnection private constructor(private val transport: Transport, val hostKey: String) : AutoCloseable {

    interface Channel : AutoCloseable {
        val stdin: OutputStream
        val stdout: InputStream
        val stderr: InputStream
        fun resizePTY(cols: Int, rows: Int)
        fun waitForExitStatus(timeoutMs: Long): Int?
    }

    interface Transport : AutoCloseable {
        fun run(command: String, stdin: String? = null, timeoutMs: Long = 15_000): Result
        fun open(command: String, pty: Pty? = null, cancelled: () -> Boolean = { false }): Channel
        fun tunnel(host: String, port: Int): PhoneForward.Tunnel
        /** Немедленный разрыв TCP-сокета без ожидания мониторов sshlib (при таймауте или уходе). */
        fun abort() = close()
    }

    private class SshChannel(private val session: Session) : Channel {
        override val stdin: OutputStream get() = session.stdin
        override val stdout: InputStream get() = session.stdout
        override val stderr: InputStream get() = session.stderr
        override fun resizePTY(cols: Int, rows: Int) = session.resizePTY(cols, rows, 0, 0)
        override fun waitForExitStatus(timeoutMs: Long): Int? {
            session.waitForCondition(ChannelCondition.EXIT_STATUS, timeoutMs)
            return session.exitStatus
        }
        override fun close() = session.close()
    }

    private class SshTransport(
        private val conn: Connection,
        private val socket: java.util.concurrent.atomic.AtomicReference<java.net.Socket?>,
    ) : Transport {
        override fun run(command: String, stdin: String?, timeoutMs: Long): Result {
            if (timeoutMs <= 0) return runDirect(command, stdin, timeoutMs)
            // стеночный таймаут покрывает и openSession(): в sshlib зависший channel-open держит монитор Connection
            val done = java.util.concurrent.CountDownLatch(1)
            val result = java.util.concurrent.atomic.AtomicReference<Result?>()
            val error = java.util.concurrent.atomic.AtomicReference<Throwable?>()
            val opened = java.util.concurrent.atomic.AtomicReference<Session?>()
            val timedOut = java.util.concurrent.atomic.AtomicBoolean(false)
            val worker = kotlin.concurrent.thread(name = "ssh-run", isDaemon = true) {
                try {
                    val s = conn.openSession()
                    opened.set(s)
                    if (timedOut.get()) {
                        runCatching { s.close() }
                        return@thread
                    }
                    try {
                        s.execCommand(wire(command))
                        if (stdin != null) s.stdin.use { it.write(stdin.toByteArray()) } else s.stdin.close()
                        val out = s.stdout.readBytes().toString(Charsets.UTF_8)
                        val err = s.stderr.readBytes().toString(Charsets.UTF_8)
                        s.waitForCondition(ChannelCondition.EXIT_STATUS, timeoutMs)
                        result.set(Result(s.exitStatus, out, err))
                    } finally {
                        runCatching { s.close() }
                    }
                } catch (t: Throwable) {
                    error.set(t)
                } finally {
                    done.countDown()
                }
            }
            if (!done.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                timedOut.set(true)
                opened.get()?.let { s -> kotlin.concurrent.thread(name = "ssh-run-abort", isDaemon = true) { runCatching { s.close() } } }
                worker.interrupt()
                throw java.net.SocketTimeoutException("ssh command timed out after ${timeoutMs}ms")
            }
            error.get()?.let { throw it }
            return result.get() ?: throw IOException("ssh command ended without result")
        }

        private fun runDirect(command: String, stdin: String?, timeoutMs: Long): Result {
            val s = conn.openSession()
            try {
                s.execCommand(wire(command))
                if (stdin != null) s.stdin.use { it.write(stdin.toByteArray()) } else s.stdin.close()
                val out = s.stdout.readBytes().toString(Charsets.UTF_8)
                val err = s.stderr.readBytes().toString(Charsets.UTF_8)
                s.waitForCondition(ChannelCondition.EXIT_STATUS, timeoutMs)
                return Result(s.exitStatus, out, err)
            } finally { runCatching { s.close() } }
        }

        override fun open(command: String, pty: Pty?, cancelled: () -> Boolean): Channel {
            if (cancelled()) throw IOException("channel open cancelled")
            val s = conn.openSession()
            try {
                if (cancelled()) throw IOException("channel open cancelled")
                if (pty != null) s.requestPTY("xterm-256color", pty.cols, pty.rows, 0, 0, null)
                if (cancelled()) throw IOException("channel open cancelled")
                s.execCommand(wire(command))
                return SshChannel(s)
            } catch (t: Throwable) {
                runCatching { s.close() }
                throw t
            }
        }

        /**
         * sshlib кодирует команду exec в ISO-8859-1, и кириллица в имени сессии или папки доходила до мака вопросами.
         * Отдаём ей байты UTF-8 по одному на символ: ISO-8859-1 переводит их обратно без потерь.
         */
        private fun wire(command: String) = String(command.toByteArray(Charsets.UTF_8), Charsets.ISO_8859_1)

        override fun tunnel(host: String, port: Int): PhoneForward.Tunnel {
            val f = conn.createLocalStreamForwarder(host, port)
            return object : PhoneForward.Tunnel {
                override val input = f.inputStream
                override val output = f.outputStream
                override fun close() { runCatching { f.close() } }
            }
        }

        override fun abort() {
            // закрытие сырого сокета не берёт монитор Connection и мгновенно обрывает зависший openSession/rekey/exec
            runCatching { socket.get()?.close() }
            kotlin.concurrent.thread(name = "ssh-abort-close", isDaemon = true) { runCatching { conn.close() } }
        }

        override fun close() = conn.close()
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 10_000

        /** Подмена транспорта в инструментальных тестах без sshd. */
        @androidx.annotation.VisibleForTesting
        fun withTransport(transport: Transport, hostKey: String = "test-host-key"): HostConnection =
            HostConnection(transport, hostKey)

        fun open(host: String, port: Int, user: String, check: HostCheck, auth: Auth): HostConnection {
            val conn = Connection(host, port)
            val rawSocket = java.util.concurrent.atomic.AtomicReference<java.net.Socket?>()
            conn.setProxyData { h, p, timeout ->
                val addrs = java.net.InetAddress.getAllByName(h)
                var last: java.io.IOException? = null
                for (addr in addrs) {
                    val sock = java.net.Socket()
                    rawSocket.set(sock)
                    try {
                        sock.connect(java.net.InetSocketAddress(addr, p), timeout)
                        return@setProxyData sock
                    } catch (e: java.io.IOException) {
                        runCatching { sock.close() }
                        last = e
                    }
                }
                throw last ?: java.io.IOException("no addresses for $h")
            }
            var presented = ""
            var mismatch: String? = null
            var presentedPrint = ""
            try {
                conn.connect(ServerHostKeyVerifier { _, _, algorithm, key ->
                    presented = algorithm + " " + Base64.getEncoder().encodeToString(key)
                    val ok = when (check) {
                        is HostCheck.Fingerprints -> Remote.fingerprint(key) in check.allowed
                        is HostCheck.Pinned -> presented == check.openSshKey
                    }
                    if (!ok) { mismatch = "$algorithm ${Remote.fingerprint(key)}"; presentedPrint = Remote.fingerprint(key) }
                    ok
                }, CONNECT_TIMEOUT_MS, CONNECT_TIMEOUT_MS)
            } catch (e: IOException) {
                conn.close()
                // при сопряжении чужой ключ чаще всего значит, что по адресу ответил другой ssh-сервер (iOS #1423)
                mismatch?.let {
                    throw HostKeyMismatch(if (check is HostCheck.Fingerprints) UiText.of(R.string.pair_other_server, host, port.toString(), it)
                        else UiText.of(R.string.host_key_mismatch, it), presentedPrint)
                }
                throw e
            }
            val ok = try {
                when (auth) {
                    is Auth.Signer -> conn.authenticateWithPublicKey(user, auth.proxy)
                    is Auth.Key -> conn.authenticateWithPublicKey(user, auth.keyPair)
                }
            } catch (e: Exception) {
                conn.close()
                // sshlib заворачивает ошибку подписи: без подтверждения личности — его текст, а не «auth failed»
                generateSequence<Throwable>(e) { it.cause }.filterIsInstance<PresenceNeeded>().firstOrNull()?.let { throw it }
                throw e
            }
            if (!ok) { conn.close(); throw KeyRefused() }
            return HostConnection(SshTransport(conn, rawSocket), presented)
        }
    }

    sealed interface Auth {
        /** Ключ, который нельзя достать (Keystore): подписывает сам. */
        class Signer(val proxy: SignatureProxy) : Auth
        /** Обычная пара ключей: одноразовый ключ сопряжения, ключи в тестах. */
        class Key(val keyPair: KeyPair) : Auth
    }

    class Result(val status: Int?, val stdout: String, val stderr: String)

    /** Разовая команда без pty. stdin, если задан, отправляется целиком и закрывается (EOF). */
    fun run(command: String, stdin: String? = null, timeoutMs: Long = 15_000): Result =
        transport.run(command, stdin, timeoutMs)

    /** Канал для потоков (каталог, события сессии) и для redeem с построчным ответом. */
    fun open(command: String, pty: Pty? = null, cancelled: () -> Boolean = { false }): Channel =
        transport.open(command, pty, cancelled)

    data class Pty(val cols: Int, val rows: Int)

    /** Канал `direct-tcpip` к [host]:[port] на стороне мака (проброс dev-сервера, 04 §6). */
    fun tunnel(host: String, port: Int): PhoneForward.Tunnel = transport.tunnel(host, port)

    /** Мгновенный разрыв сокета и закрытие ssh-соединения без блокировки вызывающего потока. */
    fun abort() = transport.abort()

    override fun close() = transport.close()
}
