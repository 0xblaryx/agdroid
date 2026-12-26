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
import java.io.InterruptedIOException
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Base64
import java.security.KeyPair
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Ручка отмены SSH-попытки до и после возврата [HostConnection]: проносится через DNS, Happy Eyeballs,
 * KEX и USERAUTH; вызов [abort] немедленно закрывает открытые сокеты и отзывает ожидание без блокировки Main.
 */
class AbortHandle {
    private val lock = Any()
    @Volatile private var aborted = false
    private val actions = ArrayList<() -> Unit>(2)

    val isAborted: Boolean get() = aborted

    /** Регистрирует действие отмены; если уже отменено — вызывает сразу. Возвращает функцию отписки. */
    fun onAbort(action: () -> Unit): () -> Unit {
        val runNow = synchronized(lock) {
            if (aborted) true else { actions += action; false }
        }
        if (runNow) runCatching(action)
        return { synchronized(lock) { actions.remove(action) } }
    }

    /**
     * Атомарно помечает ручку отозванной (без выполнения I/O под внешней блокировкой) и возвращает
     * зарегистрированные действия завершения для запуска вне блокировок.
     */
    internal fun markAborted(): List<() -> Unit> = synchronized(lock) {
        if (aborted) return emptyList()
        aborted = true
        actions.toList().also { actions.clear() }
    }

    fun abort() {
        markAborted().forEach { runCatching(it) }
    }
}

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
class HostConnection private constructor(
    private val conn: Connection,
    val hostKey: String,
    private val socket: Socket? = null,
) : AutoCloseable {
    private val closeHooksLock = Any()
    private val closeHooks = ArrayList<() -> Unit>(1)
    @Volatile private var closed = false

    /** Регистрирует колбэк очистки (например, отписку от [dev.agdroid.hosts.HostEpochs]), вызываемый при [close]. */
    internal fun onClose(hook: () -> Unit) {
        val runNow = synchronized(closeHooksLock) {
            if (closed) true else { closeHooks += hook; false }
        }
        if (runNow) runCatching(hook)
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 10_000
        private val authAbortLocal = ThreadLocal<AbortHandle?>()

        internal fun currentAuthAbort(): AbortHandle? = authAbortLocal.get()

        fun open(
            host: String,
            port: Int,
            user: String,
            check: HostCheck,
            auth: Auth,
            abort: AbortHandle? = null,
            connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
            authNetworkTimeoutMs: Int = CONNECT_TIMEOUT_MS,
        ): HostConnection {
            if (abort?.isAborted == true) throw InterruptedIOException("Connection aborted")
            val conn = Connection(host, port)
            var rawSocket: Socket? = null
            var unregSocket: (() -> Unit)? = null
            conn.setProxyData { h, p, timeout ->
                val s = HappyEyeballs.connect(h, p, timeout, abort = abort)
                rawSocket = s
                unregSocket = abort?.onAbort { runCatching { s.close() } }
                if (abort?.isAborted == true) {
                    runCatching { s.close() }
                    throw InterruptedIOException("Connection aborted")
                }
                s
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
                }, connectTimeoutMs, connectTimeoutMs)
            } catch (e: IOException) {
                unregSocket?.invoke()
                runCatching { rawSocket?.close() }
                runCatching { conn.close() }
                if (abort?.isAborted == true) throw InterruptedIOException("Connection aborted")
                // при сопряжении чужой ключ чаще всего значит, что по адресу ответил другой ssh-сервер (iOS #1423)
                mismatch?.let {
                    throw HostKeyMismatch(if (check is HostCheck.Fingerprints) UiText.of(R.string.pair_other_server, host, port.toString(), it)
                        else UiText.of(R.string.host_key_mismatch, it), presentedPrint)
                }
                throw e
            }
            if (abort?.isAborted == true) {
                unregSocket?.invoke()
                runCatching { rawSocket?.close() }
                runCatching { conn.close() }
                throw InterruptedIOException("Connection aborted")
            }
            // Снимаем read-timeout сокета до USERAUTH: иначе поток чтения sshlib упадёт по SocketTimeoutException,
            // пока пользователь вводит PIN/отпечаток в DeviceKey; сетевую часть USERAUTH ограничивает отдельный сторож,
            // который ставится на паузу во время локальной подписи и запускается заново после неё.
            runCatching { rawSocket?.soTimeout = 0 }
            val watchdogLock = Object()
            var authFinished = false
            var signingLocal = false
            var authTimedOut = false
            val netBudgetMs = authNetworkTimeoutMs.toLong().coerceAtLeast(1L)
            val authWatchdog = thread(name = "ssh-auth-timeout", isDaemon = true) {
                synchronized(watchdogLock) {
                    while (!authFinished && abort?.isAborted != true) {
                        if (signingLocal) {
                            runCatching { watchdogLock.wait() }
                            continue
                        }
                        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(netBudgetMs)
                        while (!authFinished && !signingLocal && abort?.isAborted != true) {
                            val remMs = (deadlineNs - System.nanoTime() + 999_999L) / 1_000_000L
                            if (remMs <= 0L) {
                                authTimedOut = true
                                runCatching { rawSocket?.close() }
                                return@thread
                            }
                            runCatching { watchdogLock.wait(remMs) }
                        }
                    }
                }
            }
            val unregWatchdog = abort?.onAbort { synchronized(watchdogLock) { watchdogLock.notifyAll() } }
            val ok = try {
                when (auth) {
                    is Auth.Signer -> {
                        val wrapped = object : SignatureProxy(auth.proxy.publicKey) {
                            override fun sign(message: ByteArray, hashAlgorithm: String): ByteArray {
                                if (abort?.isAborted == true) throw InterruptedIOException("Connection aborted")
                                synchronized(watchdogLock) { signingLocal = true; watchdogLock.notifyAll() }
                                val prevAbort = authAbortLocal.get()
                                authAbortLocal.set(abort)
                                return try {
                                    val sig = auth.proxy.sign(message, hashAlgorithm)
                                    if (abort?.isAborted == true) throw InterruptedIOException("Connection aborted")
                                    sig
                                } finally {
                                    authAbortLocal.set(prevAbort)
                                    synchronized(watchdogLock) { signingLocal = false; watchdogLock.notifyAll() }
                                }
                            }
                        }
                        conn.authenticateWithPublicKey(user, wrapped)
                    }
                    is Auth.Key -> conn.authenticateWithPublicKey(user, auth.keyPair)
                }
            } catch (e: Exception) {
                synchronized(watchdogLock) { authFinished = true; watchdogLock.notifyAll() }
                unregWatchdog?.invoke()
                unregSocket?.invoke()
                runCatching { rawSocket?.close() }
                runCatching { conn.close() }
                if (abort?.isAborted == true) throw InterruptedIOException("Connection aborted")
                if (authTimedOut) throw SocketTimeoutException("Authentication timed out")
                // sshlib заворачивает ошибку подписи: без подтверждения личности — его текст, а не «auth failed»
                generateSequence<Throwable>(e) { it.cause }.filterIsInstance<PresenceNeeded>().firstOrNull()?.let { throw it }
                throw e
            } finally {
                synchronized(watchdogLock) { authFinished = true; watchdogLock.notifyAll() }
                unregWatchdog?.invoke()
                authWatchdog.interrupt()
            }
            if (!ok || abort?.isAborted == true) {
                unregSocket?.invoke()
                runCatching { rawSocket?.close() }
                runCatching { conn.close() }
                if (abort?.isAborted == true) throw InterruptedIOException("Connection aborted")
                throw KeyRefused()
            }
            unregSocket?.invoke()
            return HostConnection(conn, presented, rawSocket)
        }
    }

    sealed interface Auth {
        /** Ключ, который нельзя достать (Keystore): подписывает сам. */
        class Signer(val proxy: SignatureProxy) : Auth
        /** Обычная пара ключей: одноразовый ключ сопряжения, ключи в тестах. */
        class Key(val keyPair: KeyPair) : Auth
    }

    class Result(val status: Int?, val stdout: String, val stderr: String)

    /**
     * Разовая команда без pty. stdin, если задан, отправляется целиком и закрывается (EOF).
     * [admitted] проверяется перед открытием канала, перед exec и перед записью stdin, чтобы
     * устаревшее действие забытого хоста не дошло до мака даже после долгой аутентификации или OPEN.
     */
    fun run(command: String, stdin: String? = null, timeoutMs: Long = 15_000, admitted: () -> Boolean = { true }): Result {
        val s = synchronized(conn) {
            if (!admitted()) throw InterruptedIOException("Host retired before channel open")
            conn.openSession()
        }
        try {
            if (!admitted()) throw InterruptedIOException("Host retired before exec")
            s.execCommand(wire(command))
            if (stdin != null) {
                if (!admitted()) throw InterruptedIOException("Host retired before stdin")
                s.stdin.use { it.write(stdin.toByteArray()) }
            } else s.stdin.close()
            val out = s.stdout.readBytes().toString(Charsets.UTF_8)
            val err = s.stderr.readBytes().toString(Charsets.UTF_8)
            s.waitForCondition(ChannelCondition.EXIT_STATUS, timeoutMs)
            return Result(s.exitStatus, out, err)
        } finally { s.close() }
    }

    /** Канал для потоков (каталог, события сессии) и для redeem с построчным ответом. */
    fun open(command: String, pty: Pty? = null, admitted: () -> Boolean = { true }): Session {
        val s = synchronized(conn) {
            if (!admitted()) throw InterruptedIOException("Host retired before channel open")
            conn.openSession()
        }
        try {
            if (!admitted()) throw InterruptedIOException("Host retired before exec")
            if (pty != null) s.requestPTY("xterm-256color", pty.cols, pty.rows, 0, 0, null)
            if (!admitted()) throw InterruptedIOException("Host retired before exec")
            s.execCommand(wire(command))
            return s
        } catch (e: Exception) {
            runCatching { s.close() }
            throw e
        }
    }

    data class Pty(val cols: Int, val rows: Int)

    /**
     * sshlib кодирует команду exec в ISO-8859-1, и кириллица в имени сессии или папки доходила до мака вопросами.
     * Отдаём ей байты UTF-8 по одному на символ: ISO-8859-1 переводит их обратно без потерь.
     */
    private fun wire(command: String) = String(command.toByteArray(Charsets.UTF_8), Charsets.ISO_8859_1)

    /** Канал `direct-tcpip` к [host]:[port] на стороне мака (проброс dev-сервера, 04 §6). */
    fun tunnel(host: String, port: Int, admitted: () -> Boolean = { true }): PhoneForward.Tunnel {
        // Проверяем допуск уже после захвата монитора Connection: если его держал другой CHANNEL_OPEN,
        // а страницу закрыли в очереди, direct-tcpip на мак не отправится.
        val f = synchronized(conn) {
            if (!admitted()) throw InterruptedIOException("Host retired before tunnel")
            conn.createLocalStreamForwarder(host, port)
        }
        if (!admitted()) {
            runCatching { f.close() }
            throw InterruptedIOException("Host retired after tunnel open")
        }
        return object : PhoneForward.Tunnel {
            override val input = f.inputStream
            override val output = f.outputStream
            override fun close() { runCatching { f.close() } }
        }
    }

    override fun close() {
        val hooks = synchronized(closeHooksLock) {
            if (closed) emptyList()
            else {
                closed = true
                closeHooks.toList().also { closeHooks.clear() }
            }
        }
        hooks.forEach { runCatching(it) }
        // Закрываем сокет напрямую до conn.close(): sshlib держит монитор Connection во время openSession(),
        // поэтому закрытие сокета сразу рвёт транспорт, освобождает openSession() и закрывает сессию на сервере.
        runCatching { socket?.close() }
        runCatching { conn.close() }
    }
}

/**
 * Dual-stack Happy Eyeballs (RFC 8305) для [HostConnection.open]: общий монотонный дедлайн включает DNS,
 * чередование семейств с приоритетом первого адреса DNS, шаг 250 мс, отмена через [AbortHandle],
 * закрытие всех проигравших/поздних сокетов и сохранение флага прерывания потока.
 */
internal object HappyEyeballs {
    const val STAGGER_MS = 250L

    fun interleaveByFamily(addresses: List<InetAddress>): List<InetAddress> {
        if (addresses.size <= 1) return addresses
        val firstV6 = addresses.first() is Inet6Address
        val primary = addresses.filter { (it is Inet6Address) == firstV6 }
        val secondary = addresses.filter { (it is Inet6Address) != firstV6 }
        val out = ArrayList<InetAddress>(addresses.size)
        val n = maxOf(primary.size, secondary.size)
        for (i in 0 until n) {
            if (i < primary.size) out += primary[i]
            if (i < secondary.size) out += secondary[i]
        }
        return out
    }

    fun connect(
        host: String,
        port: Int,
        timeoutMs: Int,
        staggerMs: Long = STAGGER_MS,
        abort: AbortHandle? = null,
        resolve: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
        socketFactory: () -> Socket = { Socket() },
        connectSocket: (Socket, InetAddress, Int, Int) -> Unit = { s, addr, p, rem ->
            s.connect(InetSocketAddress(addr, p), rem)
        },
    ): Socket {
        if (Thread.currentThread().isInterrupted || abort?.isAborted == true) {
            throw InterruptedIOException("Connection interrupted")
        }
        // Дедлайн начинается до DNS: зависшее разрешение входит в общий бюджет и проверяется до первого TCP-звонка.
        val budgetMs = if (timeoutMs > 0) timeoutMs.toLong() else 10_000L
        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMs)
        fun ceilMs(untilNs: Long): Long {
            val diff = untilNs - System.nanoTime()
            return if (diff <= 0L) 0L else (diff + 999_999L) / 1_000_000L
        }
        fun remainingMs(): Long = ceilMs(deadlineNs)

        // DNS выполняется в отдельном daemon-потоке с независимым ожиданием: даже непрерываемый libc getaddrinfo
        // не держит вызывающий поток сверх бюджета или после abort(), а запоздалый ответ отбрасывается без TCP-звонков.
        val dnsLock = Object()
        var resolved: List<InetAddress>? = null
        var dnsError: Throwable? = null
        var dnsDone = false
        val dnsThread = thread(name = "ssh-dns", isDaemon = true) {
            try {
                val addrs = resolve(host)
                synchronized(dnsLock) { resolved = addrs; dnsDone = true; dnsLock.notifyAll() }
            } catch (t: Throwable) {
                synchronized(dnsLock) { dnsError = t; dnsDone = true; dnsLock.notifyAll() }
            }
        }
        val unregDns = abort?.onAbort {
            synchronized(dnsLock) { dnsLock.notifyAll() }
            dnsThread.interrupt()
        }
        try {
            synchronized(dnsLock) {
                while (!dnsDone && abort?.isAborted != true) {
                    val rem = remainingMs()
                    if (rem <= 0L) break
                    try {
                        dnsLock.wait(rem)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        dnsThread.interrupt()
                        throw InterruptedIOException("Connection interrupted")
                    }
                }
            }
        } finally {
            unregDns?.invoke()
        }
        if (abort?.isAborted == true || Thread.currentThread().isInterrupted) {
            dnsThread.interrupt()
            throw InterruptedIOException("Connection interrupted")
        }
        if (!dnsDone) {
            dnsThread.interrupt()
            throw SocketTimeoutException("Connect timed out")
        }
        dnsError?.let { err ->
            if (err is IOException) throw err else throw IOException(err)
        }
        if (remainingMs() <= 0L) throw SocketTimeoutException("Connect timed out")
        val ordered = interleaveByFamily(resolved.orEmpty())
        if (ordered.isEmpty()) throw UnknownHostException(host)

        val lock = Object()
        var winner: Socket? = null
        var done = false
        var completed = 0
        var lastError: IOException? = null
        val openSockets = ArrayList<Socket>(ordered.size)
        val workers = ArrayList<Thread>(ordered.size)

        val unregDial = abort?.onAbort {
            val toClose: List<Socket>
            val toInterrupt: List<Thread>
            synchronized(lock) {
                done = true
                toClose = openSockets.toList()
                toInterrupt = workers.toList()
                winner = null
                lock.notifyAll()
            }
            toInterrupt.forEach { it.interrupt() }
            toClose.forEach { runCatching { it.close() } }
        }

        fun abortAllAndInterrupt(interrupted: Boolean): Nothing {
            val toClose: List<Socket>
            val toInterrupt: List<Thread>
            synchronized(lock) {
                done = true
                toClose = openSockets.toList()
                toInterrupt = workers.toList()
                winner = null
                lock.notifyAll()
            }
            unregDial?.invoke()
            if (interrupted) Thread.currentThread().interrupt()
            toInterrupt.forEach { it.interrupt() }
            toClose.forEach { runCatching { it.close() } }
            throw InterruptedIOException("Connection interrupted")
        }

        try {
            for (i in ordered.indices) {
                if (i > 0) {
                    val staggerUntilNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(staggerMs)
                    synchronized(lock) {
                        while (!done && winner == null && completed < i && abort?.isAborted != true) {
                            val rem = minOf(ceilMs(staggerUntilNs), remainingMs())
                            if (rem <= 0L) break
                            try {
                                lock.wait(rem)
                            } catch (_: InterruptedException) {
                                abortAllAndInterrupt(interrupted = true)
                            }
                        }
                        if (done || winner != null || remainingMs() <= 0L || abort?.isAborted == true) break
                    }
                }
                if (abort?.isAborted == true || Thread.currentThread().isInterrupted || remainingMs() <= 0L) break
                val addr = ordered[i]
                val t = thread(name = "ssh-dial-$i", isDaemon = true) {
                    val rem = remainingMs()
                    if (rem <= 0L || abort?.isAborted == true) {
                        synchronized(lock) {
                            lastError = if (abort?.isAborted == true) InterruptedIOException("Connection aborted") else SocketTimeoutException("Connect timed out")
                            completed++
                            lock.notifyAll()
                        }
                        return@thread
                    }
                    val s = socketFactory()
                    val registered = synchronized(lock) {
                        if (done || abort?.isAborted == true) false else { openSockets += s; true }
                    }
                    if (!registered) {
                        runCatching { s.close() }
                        return@thread
                    }
                    try {
                        connectSocket(s, addr, port, rem.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt())
                        runCatching { s.tcpNoDelay = true }
                        val elected = synchronized(lock) {
                            if (!done && winner == null && remainingMs() > 0L && abort?.isAborted != true) {
                                winner = s
                                done = true
                                lock.notifyAll()
                                true
                            } else {
                                false
                            }
                        }
                        if (!elected) runCatching { s.close() }
                    } catch (e: IOException) {
                        runCatching { s.close() }
                        synchronized(lock) {
                            lastError = e
                            completed++
                            lock.notifyAll()
                        }
                    } catch (t: Throwable) {
                        runCatching { s.close() }
                        synchronized(lock) {
                            lastError = IOException(t)
                            completed++
                            lock.notifyAll()
                        }
                    }
                }
                synchronized(lock) { workers += t }
            }

            synchronized(lock) {
                while (!done && winner == null && completed < ordered.size && abort?.isAborted != true) {
                    val rem = remainingMs()
                    if (rem <= 0L) break
                    try {
                        lock.wait(rem)
                    } catch (_: InterruptedException) {
                        abortAllAndInterrupt(interrupted = true)
                    }
                }
            }

            val chosen: Socket?
            val losers: List<Socket>
            val toInterrupt: List<Thread>
            val err: IOException?
            val interrupted = Thread.currentThread().isInterrupted || abort?.isAborted == true
            val remAfter: Long
            synchronized(lock) {
                done = true
                remAfter = remainingMs()
                chosen = if (!interrupted && remAfter > 0L) winner else null
                losers = openSockets.filter { it !== chosen }
                toInterrupt = workers.toList()
                err = lastError
                lock.notifyAll()
            }
            toInterrupt.forEach { it.interrupt() }
            losers.forEach { runCatching { it.close() } }

            if (chosen != null) {
                try {
                    chosen.soTimeout = remAfter.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
                } catch (e: IOException) {
                    runCatching { chosen.close() }
                    throw e
                }
                return chosen
            }
            if (interrupted) throw InterruptedIOException("Connection interrupted")
            if (remAfter <= 0L) throw SocketTimeoutException("Connect timed out")
            throw err ?: IOException("Unable to connect to $host:$port")
        } finally {
            unregDial?.invoke()
        }
    }
}
