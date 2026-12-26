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
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Base64
import java.security.KeyPair
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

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
/** Соединение закрылось во время аутентификации (например, MaxAuthTries 1 при отклонённом инвайте). */
class AuthClosed(cause: Throwable) : IOException(cause.message ?: "connection closed during auth", cause)

/**
 * Прерывает открываемое или активное SSH-соединение через закрытие TCP-сокета без захвата монитора `Connection`
 * в sshlib (где `openSession`, `authenticateWithPublicKey` и `close` делят один `synchronized`-монитор).
 * Логическая отмена ([markAborted] / [deadlineCheck]) срабатывает синхронно, до асинхронного закрытия сокетов.
 */
class AbortHandle {
    private val lock = Any()
    @Volatile private var aborted = false
    @Volatile var deadlineCheck: (() -> Boolean)? = null
    /** Идентификатор активной попытки [PresenceGate], которую сейчас ждёт эта ручка (0 — не ждёт). */
    @Volatile internal var presenceAttemptId: Long = 0L
    private val actions = mutableListOf<() -> Unit>()

    val isAborted: Boolean get() = aborted || (deadlineCheck?.invoke() == true)

    /** Синхронно помечает ручку отменённой без I/O (безопасно вызывать на Main до фонового teardown). */
    fun markAborted() { aborted = true }

    fun onAbort(action: () -> Unit) {
        val runNow = synchronized(lock) {
            if (aborted) true else { actions += action; false }
        }
        if (runNow) runCatching { action() }
    }

    fun abort() {
        val toRun = synchronized(lock) {
            aborted = true
            actions.toList().also { actions.clear() }
        }
        toRun.forEach { runCatching { it() } }
    }
}

/** Чередует IPv6 и IPv4 по RFC 8305 §4, сохраняя порядок первого семейства из ответа DNS. */
internal fun interleaveAddresses(addresses: List<InetAddress>): List<InetAddress> {
    val v6 = addresses.filterIsInstance<Inet6Address>()
    val v4 = addresses.filterIsInstance<Inet4Address>()
    if (v6.isEmpty() || v4.isEmpty()) return addresses
    val primary = if (addresses.first() is Inet6Address) v6 else v4
    val secondary = if (addresses.first() is Inet6Address) v4 else v6
    val out = ArrayList<InetAddress>(addresses.size)
    val max = maxOf(primary.size, secondary.size)
    for (i in 0 until max) {
        if (i < primary.size) out += primary[i]
        if (i < secondary.size) out += secondary[i]
    }
    return out
}

/**
 * Dual-stack dial с шагом 250 мс (RFC 8305) в общем бюджете [timeoutMs]:
 * регистрирует все сокеты в [abort] для немедленной отмены и закрывает все проигравшие сокеты.
 */
internal fun dialHappyEyeballs(
    addresses: List<InetAddress>,
    port: Int,
    timeoutMs: Int,
    abort: AbortHandle,
    staggerMs: Long = 250L,
    socketFactory: () -> Socket = { Socket() },
): Socket {
    if (abort.isAborted) throw IOException("aborted")
    val ordered = interleaveAddresses(addresses)
    if (ordered.isEmpty()) throw UnknownHostException("no addresses")
    if (ordered.size == 1) {
        val sock = socketFactory()
        abort.onAbort { runCatching { sock.close() } }
        if (abort.isAborted) {
            runCatching { sock.close() }
            throw IOException("aborted")
        }
        try {
            sock.connect(InetSocketAddress(ordered[0], port), timeoutMs.coerceAtLeast(1))
        } catch (e: Throwable) {
            runCatching { sock.close() }
            throw e
        }
        if (abort.isAborted) {
            runCatching { sock.close() }
            throw IOException("aborted")
        }
        return sock
    }

    val lock = ReentrantLock()
    val changed = lock.newCondition()
    val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.toLong().coerceAtLeast(1L))
    var winner: Socket? = null
    var firstError: IOException? = null
    var failed = 0
    var done = false
    val allSockets = mutableListOf<Socket>()

    abort.onAbort {
        val toClose = lock.withLock {
            done = true
            changed.signalAll()
            allSockets.toList()
        }
        toClose.forEach { runCatching { it.close() } }
    }

    for (idx in ordered.indices) {
        val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
        if (remainingMs <= 0L || abort.isAborted) break
        val sock = socketFactory()
        val registered = lock.withLock {
            if (done || winner != null || abort.isAborted) false
            else {
                allSockets += sock
                true
            }
        }
        if (!registered) {
            runCatching { sock.close() }
            break
        }
        val addr = ordered[idx]
        val connectTimeout = remainingMs.coerceAtLeast(1L).toInt()
        thread(name = "pairing-dial-$idx", isDaemon = true) {
            try {
                sock.connect(InetSocketAddress(addr, port), connectTimeout)
                val losers = lock.withLock {
                    if (winner == null && !done && !abort.isAborted) {
                        winner = sock
                        done = true
                        changed.signalAll()
                        allSockets.filter { it !== sock }
                    } else {
                        listOf(sock)
                    }
                }
                losers.forEach { runCatching { it.close() } }
            } catch (e: Throwable) {
                runCatching { sock.close() }
                lock.withLock {
                    if (firstError == null) firstError = e as? IOException ?: IOException(e)
                    failed++
                    changed.signalAll()
                }
            }
        }

        if (idx < ordered.lastIndex) {
            val staggerDeadline = minOf(deadlineNanos, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(staggerMs.coerceAtLeast(1L)))
            val stopLoop = lock.withLock {
                while (winner == null && !done && !abort.isAborted && failed <= idx) {
                    val waitNanos = staggerDeadline - System.nanoTime()
                    if (waitNanos <= 0L) break
                    changed.awaitNanos(waitNanos)
                }
                winner != null || done || abort.isAborted
            }
            if (stopLoop) break
        }
    }

    val result = lock.withLock {
        while (winner == null && !done && !abort.isAborted && failed < ordered.size) {
            val waitNanos = deadlineNanos - System.nanoTime()
            if (waitNanos <= 0L) break
            changed.awaitNanos(waitNanos)
        }
        val w = winner
        if (w != null && !abort.isAborted) {
            done = true
            w
        } else {
            done = true
            null
        }
    }

    if (result != null) {
        abort.onAbort { runCatching { result.close() } }
        if (abort.isAborted) {
            runCatching { result.close() }
            throw IOException("aborted")
        }
        return result
    }

    val leftover = lock.withLock { allSockets.toList() }
    leftover.forEach { runCatching { it.close() } }
    if (abort.isAborted) throw IOException("aborted")
    if (System.nanoTime() >= deadlineNanos) throw SocketTimeoutException("connect timed out")
    throw firstError ?: IOException("connect failed")
}

/**
 * Одно ssh-соединение с маком; на каждую команду свой канал (docs/protocol/01 §1).
 * Ключ предлагается ровно один раз и только publickey: повторные отказы OpenSSH наказывает блокировкой.
 */
class HostConnection private constructor(private val conn: Connection, val hostKey: String) : AutoCloseable {

    companion object {
        private const val CONNECT_TIMEOUT_MS = 10_000

        /** Подменяемый DNS-резолвер для детерминированных тестов зависания DNS при сопряжении. */
        @androidx.annotation.VisibleForTesting
        internal var resolveHost: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() }

        fun open(host: String, port: Int, user: String, check: HostCheck, auth: Auth, abort: AbortHandle? = null): HostConnection {
            if (abort?.isAborted == true) throw IOException("aborted")
            val conn = Connection(host, port)
            if (abort != null) {
                conn.setProxyData { h, p, timeout ->
                    if (abort.isAborted) throw IOException("aborted")
                    val resolved = resolveHost(h)
                    // повторная проверка после синхронного DNS: просроченный dial не должен открывать ни одного сокета
                    if (abort.isAborted) throw IOException("aborted")
                    dialHappyEyeballs(resolved, p, timeout, abort)
                }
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
            if (abort?.isAborted == true) { conn.close(); throw IOException("aborted") }
            val effectiveAuth = if (abort != null && auth is Auth.Signer) {
                val delegate = auth.proxy
                Auth.Signer(object : SignatureProxy(delegate.publicKey) {
                    override fun sign(message: ByteArray, hashAlgorithm: String): ByteArray {
                        if (abort.isAborted) throw IOException("aborted")
                        val sig = delegate.sign(message, hashAlgorithm)
                        // отменённый/просроченный подписант не отдаёт подпись обратно в sshlib, чтобы не ушёл USERAUTH
                        if (abort.isAborted) throw IOException("aborted")
                        return sig
                    }
                })
            } else auth
            val ok = try {
                when (effectiveAuth) {
                    is Auth.Signer -> conn.authenticateWithPublicKey(user, effectiveAuth.proxy)
                    is Auth.Key -> conn.authenticateWithPublicKey(user, effectiveAuth.keyPair)
                }
            } catch (e: Exception) {
                conn.close()
                // sshlib заворачивает ошибку подписи: без подтверждения личности — его текст, а не «auth failed»
                generateSequence<Throwable>(e) { it.cause }.filterIsInstance<PresenceNeeded>().firstOrNull()?.let { throw it }
                if (e is IOException) throw AuthClosed(e)
                throw e
            }
            if (abort?.isAborted == true) { conn.close(); throw IOException("aborted") }
            if (!ok) { conn.close(); throw KeyRefused() }
            return HostConnection(conn, presented)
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
    fun run(command: String, stdin: String? = null, timeoutMs: Long = 15_000): Result {
        val s = conn.openSession()
        try {
            s.execCommand(wire(command))
            if (stdin != null) s.stdin.use { it.write(stdin.toByteArray()) } else s.stdin.close()
            val out = s.stdout.readBytes().toString(Charsets.UTF_8)
            val err = s.stderr.readBytes().toString(Charsets.UTF_8)
            s.waitForCondition(ChannelCondition.EXIT_STATUS, timeoutMs)
            return Result(s.exitStatus, out, err)
        } finally { s.close() }
    }

    /** Канал для потоков (каталог, события сессии) и для redeem с построчным ответом. */
    fun open(command: String, pty: Pty? = null, abort: AbortHandle? = null): Session {
        if (abort?.isAborted == true) throw IOException("aborted")
        val s = conn.openSession()
        if (abort?.isAborted == true) {
            runCatching { s.close() }
            throw IOException("aborted")
        }
        try {
            if (pty != null) s.requestPTY("xterm-256color", pty.cols, pty.rows, 0, 0, null)
            s.execCommand(wire(command))
        } catch (e: Throwable) {
            runCatching { s.close() }
            throw e
        }
        return s
    }

    data class Pty(val cols: Int, val rows: Int)

    /**
     * sshlib кодирует команду exec в ISO-8859-1, и кириллица в имени сессии или папки доходила до мака вопросами.
     * Отдаём ей байты UTF-8 по одному на символ: ISO-8859-1 переводит их обратно без потерь.
     */
    private fun wire(command: String) = String(command.toByteArray(Charsets.UTF_8), Charsets.ISO_8859_1)

    /** Канал `direct-tcpip` к [host]:[port] на стороне мака (проброс dev-сервера, 04 §6). */
    fun tunnel(host: String, port: Int): PhoneForward.Tunnel {
        val f = conn.createLocalStreamForwarder(host, port)
        return object : PhoneForward.Tunnel {
            override val input = f.inputStream
            override val output = f.outputStream
            override fun close() { runCatching { f.close() } }
        }
    }

    override fun close() = conn.close()
}
