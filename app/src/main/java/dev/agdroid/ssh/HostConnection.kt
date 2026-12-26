package dev.agdroid.ssh

import dev.agdroid.core.HasUiText
import dev.agdroid.core.UiText
import dev.agdroid.R
import com.trilead.ssh2.ChannelCondition
import com.trilead.ssh2.Connection
import com.trilead.ssh2.ProxyData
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
import java.util.Base64
import java.security.KeyPair
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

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

/** Ошибка входа, которую повтор не исправит без участия человека (iOS `LinkError.waitsForUser`). */
fun Throwable.waitsForUser(): Boolean =
    this is HostKeyMismatch || this is KeyRefused || this is PresenceNeeded

/**
 * Одно ssh-соединение с маком; на каждую команду свой канал (docs/protocol/01 §1).
 * Ключ предлагается ровно один раз и только publickey: повторные отказы OpenSSH наказывает блокировкой.
 */
class HostConnection private constructor(
    private val conn: Connection,
    val hostKey: String,
    private val transportSocket: AtomicReference<Socket?>,
) : AutoCloseable {
    private val aborted = AtomicBoolean(false)

    /**
     * Сигнал досрочного прерывания pre-adoption входа (DNS / TCP / KEX / userauth):
     * в sshlib 2.2.53 KEX и userauth игнорируют Thread.interrupt(), поэтому обрыв сокета через [abort]
     * немедленно освобождает застрявший воркер при Refresh / Forget.
     */
    internal class DialAbort {
        private val lock = Any()
        private var aborted = false
        private val cleanups = mutableListOf<() -> Unit>()

        val isAborted: Boolean get() = synchronized(lock) { aborted }

        fun register(cleanup: () -> Unit): Boolean {
            val runNow = synchronized(lock) {
                if (aborted) true else { cleanups += cleanup; false }
            }
            if (runNow) runCatching { cleanup() }
            return !runNow
        }

        fun unregister(cleanup: () -> Unit) {
            synchronized(lock) { cleanups.remove(cleanup) }
        }

        fun abort() {
            val list = synchronized(lock) {
                if (aborted) return
                aborted = true
                // LIFO: внутренние ожидания (например, PresenceGate под монитором sshlib Connection)
                // отпускаются первыми, до закрытия сокета и транспорта.
                cleanups.asReversed().toList().also { cleanups.clear() }
            }
            list.forEach { runCatching { it() } }
        }
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val STAGGER_DELAY_MS = 250L
        private val currentAbort = ThreadLocal<DialAbort?>()

        internal fun currentAbort(): DialAbort? = currentAbort.get()

        internal fun <T> withAbort(abort: DialAbort, block: () -> T): T {
            val prev = currentAbort.get()
            currentAbort.set(abort)
            return try {
                block()
            } finally {
                if (prev == null) currentAbort.remove() else currentAbort.set(prev)
            }
        }

        /** Чередует адреса по семействам (RFC 8305), сохраняя порядок первого семейства из DNS. */
        internal fun interleaveByFamily(addresses: List<InetAddress>): List<InetAddress> {
            if (addresses.size <= 1) return addresses
            val firstIsV6 = addresses.first() is Inet6Address
            val primary = addresses.filter { (it is Inet6Address) == firstIsV6 }
            val secondary = addresses.filter { (it is Inet6Address) != firstIsV6 }
            val out = ArrayList<InetAddress>(addresses.size)
            val max = maxOf(primary.size, secondary.size)
            for (i in 0 until max) {
                if (i < primary.size) out += primary[i]
                if (i < secondary.size) out += secondary[i]
            }
            return out
        }

        /**
         * Happy Eyeballs (RFC 8305): один абсолютный дедлайн через разрешение имён, ступенчатый dual-stack connect
         * с шагом [staggerMs] (250 мс), очистку проигравших сокетов и передачу победителя в [ref].
         * Прерывание потока ([Thread.interrupt]) и [abort] сохраняются, останавливают запуск следующих семейств
         * и закрывают все сокеты (включая уже выбранного победителя).
         */
        internal fun openSocket(
            host: String,
            port: Int,
            deadlineNs: Long,
            ref: AtomicReference<Socket?>,
            staggerMs: Long = STAGGER_DELAY_MS,
            resolver: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
            socketFactory: () -> Socket = { Socket() },
            onBeforeHandoff: (() -> Unit)? = null,
            onAfterLoserCleanup: (() -> Unit)? = null,
            abort: DialAbort? = currentAbort.get(),
        ): Socket {
            if (Thread.currentThread().isInterrupted || abort?.isAborted == true) {
                throw java.io.InterruptedIOException("connect interrupted")
            }
            if (System.nanoTime() >= deadlineNs) {
                throw SocketTimeoutException("connect deadline exceeded before resolve")
            }
            val resolved = resolver(host)
            if (Thread.currentThread().isInterrupted || abort?.isAborted == true) {
                throw java.io.InterruptedIOException("connect interrupted")
            }
            if (System.nanoTime() >= deadlineNs) {
                throw SocketTimeoutException("connect deadline exceeded after resolve")
            }
            return openSocketAddresses(
                addresses = resolved,
                port = port,
                deadlineNs = deadlineNs,
                ref = ref,
                staggerMs = staggerMs,
                socketFactory = socketFactory,
                onBeforeHandoff = onBeforeHandoff,
                onAfterLoserCleanup = onAfterLoserCleanup,
                abort = abort,
            )
        }

        internal fun openSocket(
            addresses: List<InetAddress>,
            port: Int,
            connectTimeoutMs: Int,
            ref: AtomicReference<Socket?>,
            staggerMs: Long = STAGGER_DELAY_MS,
            socketFactory: () -> Socket = { Socket() },
            onBeforeHandoff: (() -> Unit)? = null,
            onAfterLoserCleanup: (() -> Unit)? = null,
            abort: DialAbort? = currentAbort.get(),
        ): Socket = openSocketAddresses(
            addresses = addresses,
            port = port,
            deadlineNs = System.nanoTime() + connectTimeoutMs.coerceAtLeast(1).toLong() * 1_000_000L,
            ref = ref,
            staggerMs = staggerMs,
            socketFactory = socketFactory,
            onBeforeHandoff = onBeforeHandoff,
            onAfterLoserCleanup = onAfterLoserCleanup,
            abort = abort,
        )

        private fun openSocketAddresses(
            addresses: List<InetAddress>,
            port: Int,
            deadlineNs: Long,
            ref: AtomicReference<Socket?>,
            staggerMs: Long = STAGGER_DELAY_MS,
            socketFactory: () -> Socket = { Socket() },
            onBeforeHandoff: (() -> Unit)? = null,
            onAfterLoserCleanup: (() -> Unit)? = null,
            abort: DialAbort? = null,
        ): Socket {
            val ordered = interleaveByFamily(addresses)
            if (ordered.isEmpty()) throw IOException("no addresses for port $port")
            if (Thread.currentThread().isInterrupted || abort?.isAborted == true) {
                throw java.io.InterruptedIOException("connect interrupted")
            }
            if (System.nanoTime() >= deadlineNs) throw SocketTimeoutException("connect timed out")

            val lock = Object()
            var winner: Socket? = null
            var lastError: IOException? = null
            var finished = false
            var interrupted = false
            var abortedBySignal = false
            var completed = 0
            var launched = 0
            var failedLatest = false
            val allSockets = mutableListOf<Socket>()

            abort?.register {
                val socketsToClose = synchronized(lock) {
                    abortedBySignal = true
                    finished = true
                    lock.notifyAll()
                    allSockets.toList()
                }
                socketsToClose.forEach { runCatching { it.close() } }
            }

            try {
                for (i in ordered.indices) {
                    if (Thread.currentThread().isInterrupted) {
                        interrupted = true
                        break
                    }
                    if (abort?.isAborted == true) {
                        abortedBySignal = true
                        break
                    }
                    val remainingMs = (deadlineNs - System.nanoTime()) / 1_000_000L
                    if (remainingMs <= 0L) break
                    val sock: Socket
                    val idx: Int
                    synchronized(lock) {
                        if (winner != null || finished || interrupted || abortedBySignal) break
                        sock = socketFactory()
                        allSockets += sock
                        idx = launched++
                        failedLatest = false
                    }
                    val addr = ordered[i]
                    val attemptTimeout = remainingMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt().coerceAtLeast(1)
                    thread(name = "ssh-dial-$idx", isDaemon = true) {
                        try {
                            sock.connect(InetSocketAddress(addr, port), attemptTimeout)
                            val won = synchronized(lock) {
                                if (winner == null && !finished && !interrupted && !abortedBySignal && System.nanoTime() < deadlineNs) {
                                    winner = sock
                                    lock.notifyAll()
                                    true
                                } else false
                            }
                            if (!won) runCatching { sock.close() }
                        } catch (e: IOException) {
                            runCatching { sock.close() }
                            synchronized(lock) {
                                lastError = e
                                completed++
                                if (idx == launched - 1) failedLatest = true
                                lock.notifyAll()
                            }
                        }
                    }

                    if (i < ordered.lastIndex) {
                        val staggerDeadlineNs = minOf(deadlineNs, System.nanoTime() + staggerMs * 1_000_000L)
                        synchronized(lock) {
                            while (winner == null && !failedLatest && !interrupted && !abortedBySignal) {
                                val leftMs = (staggerDeadlineNs - System.nanoTime()) / 1_000_000L
                                if (leftMs <= 0L) break
                                try {
                                    lock.wait(leftMs)
                                } catch (_: InterruptedException) {
                                    interrupted = true
                                    Thread.currentThread().interrupt()
                                    break
                                }
                            }
                        }
                    } else {
                        synchronized(lock) {
                            while (winner == null && completed < launched && !interrupted && !abortedBySignal) {
                                val leftMs = (deadlineNs - System.nanoTime()) / 1_000_000L
                                if (leftMs <= 0L) break
                                try {
                                    lock.wait(leftMs)
                                } catch (_: InterruptedException) {
                                    interrupted = true
                                    Thread.currentThread().interrupt()
                                    break
                                }
                            }
                        }
                    }
                    if (interrupted || Thread.currentThread().isInterrupted) {
                        interrupted = true
                        break
                    }
                    if (abortedBySignal || abort?.isAborted == true) {
                        abortedBySignal = true
                        break
                    }
                    if (synchronized(lock) { winner != null }) break
                }
                if (synchronized(lock) { winner != null } && !interrupted && !abortedBySignal && !Thread.currentThread().isInterrupted) {
                    onBeforeHandoff?.invoke()
                }
            } finally {
                val callerInterrupted = interrupted || Thread.currentThread().isInterrupted
                val callerAborted = abortedBySignal || abort?.isAborted == true
                val (win, losers) = synchronized(lock) {
                    finished = true
                    val canHandOff = winner != null && !callerInterrupted && !callerAborted && System.nanoTime() < deadlineNs
                    val w = if (canHandOff) winner else null
                    if (w != null) ref.set(w)
                    w to allSockets.filter { it !== w }
                }
                losers.forEach { runCatching { it.close() } }
                if (win != null) {
                    onAfterLoserCleanup?.invoke()
                    // Повторно проверяем дедлайн/прерывание/abort ПОСЛЕ очистки проигравших и прямо перед возвратом в sshlib:
                    // если за это время вышел дедлайн или пришло прерывание, закрываем победителя и не отдаём в чтение баннера.
                    val leftMs = (deadlineNs - System.nanoTime()) / 1_000_000L
                    val lateInterrupted = Thread.currentThread().isInterrupted
                    val lateAborted = abort?.isAborted == true
                    if (leftMs > 0L && !lateInterrupted && !lateAborted) {
                        runCatching { win.soTimeout = leftMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt().coerceAtLeast(1) }
                        return win
                    }
                    ref.compareAndSet(win, null)
                    runCatching { win.close() }
                    if (lateInterrupted) {
                        Thread.currentThread().interrupt()
                        throw java.io.InterruptedIOException("connect interrupted")
                    }
                    if (lateAborted) throw java.io.InterruptedIOException("dial aborted")
                    throw SocketTimeoutException("connect timed out before sshlib handoff")
                }
                if (callerInterrupted) {
                    Thread.currentThread().interrupt()
                    throw java.io.InterruptedIOException("connect interrupted")
                }
                if (callerAborted) {
                    throw java.io.InterruptedIOException("dial aborted")
                }
            }
            if (System.nanoTime() >= deadlineNs) {
                throw SocketTimeoutException("connect timed out")
            }
            throw synchronized(lock) { lastError } ?: SocketTimeoutException("connect timed out")
        }

        fun open(host: String, port: Int, user: String, check: HostCheck, auth: Auth): HostConnection =
            openInternal(host, port, user, check, auth)

        internal fun openInternal(
            host: String,
            port: Int,
            user: String,
            check: HostCheck,
            auth: Auth,
            connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
            staggerMs: Long = STAGGER_DELAY_MS,
            resolver: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
            socketFactory: () -> Socket = { Socket() },
            onBeforeHandoff: (() -> Unit)? = null,
            onAfterLoserCleanup: (() -> Unit)? = null,
            onAfterKex: (() -> Unit)? = null,
        ): HostConnection {
            val abort = currentAbort.get()
            if (abort?.isAborted == true) throw java.io.InterruptedIOException("dial aborted")
            val socketRef = AtomicReference<Socket?>(null)
            val deadlineNs = System.nanoTime() + connectTimeoutMs.coerceAtLeast(1).toLong() * 1_000_000L
            val conn = Connection(host, port)
            abort?.register {
                runCatching { socketRef.getAndSet(null)?.close() }
                // conn.close() берёт монитор Connection, который может держать signer на PresenceGate:
                // закрываем его в отдельном потоке, чтобы abort() не завис до пробуждения signer.
                thread(name = "dial-abort-close", isDaemon = true) { runCatching { conn.close() } }
            }
            conn.setProxyData(ProxyData { hostname, targetPort, _ ->
                openSocket(
                    host = hostname,
                    port = targetPort,
                    deadlineNs = deadlineNs,
                    ref = socketRef,
                    staggerMs = staggerMs,
                    resolver = resolver,
                    socketFactory = socketFactory,
                    onBeforeHandoff = onBeforeHandoff,
                    onAfterLoserCleanup = onAfterLoserCleanup,
                    abort = abort,
                )
            })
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
                runCatching { socketRef.getAndSet(null)?.close() }
                conn.close()
                if (abort?.isAborted == true) throw java.io.InterruptedIOException("dial aborted")
                // при сопряжении чужой ключ чаще всего значит, что по адресу ответил другой ssh-сервер (iOS #1423)
                mismatch?.let {
                    throw HostKeyMismatch(if (check is HostCheck.Fingerprints) UiText.of(R.string.pair_other_server, host, port.toString(), it)
                        else UiText.of(R.string.host_key_mismatch, it), presentedPrint)
                }
                throw e
            }
            onAfterKex?.invoke()
            // Финальная проверка абсолютного дедлайна и abort ДО начала USERAUTH (KEX мог завершиться впритык).
            if (abort?.isAborted == true) {
                runCatching { socketRef.getAndSet(null)?.close() }
                conn.close()
                throw java.io.InterruptedIOException("dial aborted")
            }
            if (System.nanoTime() >= deadlineNs) {
                runCatching { socketRef.getAndSet(null)?.close() }
                conn.close()
                throw SocketTimeoutException("connect deadline exceeded before userauth")
            }
            // Снимаем ограничение чтения баннера после успешного KEX, чтобы долгоживущие потоки не рвались по idle-таймауту.
            runCatching { socketRef.get()?.soTimeout = 0 }
            val ok = try {
                when (auth) {
                    is Auth.Signer -> {
                        val guardedProxy = object : SignatureProxy(auth.proxy.publicKey) {
                            override fun sign(message: ByteArray, hashAlgorithm: String): ByteArray {
                                if (abort?.isAborted == true || Thread.currentThread().isInterrupted) {
                                    throw java.io.InterruptedIOException("dial aborted")
                                }
                                val sig = auth.proxy.sign(message, hashAlgorithm)
                                if (abort?.isAborted == true) {
                                    throw java.io.InterruptedIOException("dial aborted")
                                }
                                return sig
                            }
                        }
                        conn.authenticateWithPublicKey(user, guardedProxy)
                    }
                    is Auth.Key -> conn.authenticateWithPublicKey(user, auth.keyPair)
                }
            } catch (e: Exception) {
                runCatching { socketRef.getAndSet(null)?.close() }
                conn.close()
                if (abort?.isAborted == true) throw java.io.InterruptedIOException("dial aborted")
                // sshlib заворачивает ошибку подписи: без подтверждения личности — его текст, а не «auth failed»
                generateSequence<Throwable>(e) { it.cause }.filterIsInstance<PresenceNeeded>().firstOrNull()?.let { throw it }
                throw e
            }
            if (!ok) {
                runCatching { socketRef.getAndSet(null)?.close() }
                conn.close()
                if (abort?.isAborted == true) throw java.io.InterruptedIOException("dial aborted")
                throw KeyRefused()
            }
            if (abort?.isAborted == true) {
                runCatching { socketRef.getAndSet(null)?.close() }
                conn.close()
                throw java.io.InterruptedIOException("dial aborted")
            }
            return HostConnection(conn, presented, socketRef)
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
    fun run(command: String, stdin: String? = null, timeoutMs: Long = 15_000, guard: (() -> Boolean)? = null): Result {
        if (aborted.get() || guard?.invoke() == false) throw IOException("connection closed")
        val s = conn.openSession()
        try {
            if (aborted.get() || guard?.invoke() == false) throw IOException("connection closed")
            s.execCommand(wire(command))
            if (stdin != null) {
                s.stdin.use { out ->
                    if (aborted.get() || guard?.invoke() == false) throw IOException("connection closed")
                    out.write(stdin.toByteArray())
                }
            } else s.stdin.close()
            val out = s.stdout.readBytes().toString(Charsets.UTF_8)
            val err = s.stderr.readBytes().toString(Charsets.UTF_8)
            s.waitForCondition(ChannelCondition.EXIT_STATUS, timeoutMs)
            return Result(s.exitStatus, out, err)
        } finally { s.close() }
    }

    /** Канал для потоков (каталог, события сессии) и для redeem с построчным ответом. */
    fun open(command: String, pty: Pty? = null, guard: (() -> Boolean)? = null): Session {
        if (aborted.get() || guard?.invoke() == false) throw IOException("connection closed")
        val s = conn.openSession()
        if (aborted.get() || guard?.invoke() == false) {
            runCatching { s.close() }
            throw IOException("connection closed")
        }
        if (pty != null) s.requestPTY("xterm-256color", pty.cols, pty.rows, 0, 0, null)
        if (aborted.get() || guard?.invoke() == false) {
            runCatching { s.close() }
            throw IOException("connection closed")
        }
        s.execCommand(wire(command))
        return s
    }

    data class Pty(val cols: Int, val rows: Int)

    /**
     * sshlib кодирует команду exec в ISO-8859-1, и кириллица в имени сессии или папки доходила до мака вопросами.
     * Отдаём ей байты UTF-8 по одному на символ: ISO-8859-1 переводит их обратно без потерь.
     */
    private fun wire(command: String) = String(command.toByteArray(Charsets.UTF_8), Charsets.ISO_8859_1)

    /** Канал `direct-tcpip` к [host]:[port] на стороне мака (проброс dev-сервера, 04 §6). */
    fun tunnel(host: String, port: Int, guard: (() -> Boolean)? = null): PhoneForward.Tunnel {
        if (aborted.get() || guard?.invoke() == false) throw IOException("connection closed")
        // createLocalStreamForwarder синхронизирован по conn: перепроверяем допуск ПОСЛЕ захвата монитора,
        // чтобы ушедшая страница не отправила direct-tcpip после ожидания чужого openSession().
        val f = synchronized(conn) {
            if (aborted.get() || guard?.invoke() == false) throw IOException("connection closed")
            conn.createLocalStreamForwarder(host, port)
        }
        return object : PhoneForward.Tunnel {
            override val input = f.inputStream
            override val output = f.outputStream
            override fun close() { runCatching { f.close() } }
        }
    }

    override fun close() {
        aborted.set(true)
        // Рвём TCP-сокет до conn.close(): в sshlib 2.2.53 openSession() держит монитор Connection,
        // а закрытие сокета сразу будит TransportManager и освобождает зависший OPEN без ожидания сервера.
        runCatching { transportSocket.getAndSet(null)?.close() }
        conn.close()
    }
}
