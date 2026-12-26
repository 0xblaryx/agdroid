package dev.agdroid.ssh

import com.trilead.ssh2.ChannelCondition
import com.trilead.ssh2.Connection
import com.trilead.ssh2.ProxyData
import com.trilead.ssh2.ServerHostKeyVerifier
import com.trilead.ssh2.Session
import com.trilead.ssh2.auth.SignatureProxy
import dev.agdroid.R
import dev.agdroid.core.HasUiText
import dev.agdroid.core.Remote
import dev.agdroid.core.UiText
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.net.ConnectException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.KeyPair
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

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
class CommandTimeoutException : IOException("command timed out"), HasUiText { override val text = UiText.of(R.string.command_timed_out) }
class CommandOverflowException : IOException("command output exceeded limit"), HasUiText { override val text = UiText.of(R.string.command_output_too_long) }
class ConnectionFailedException(override val text: UiText, cause: Throwable? = null) : IOException(text.toString(), cause), HasUiText

/**
 * Одно ssh-соединение с маком; на каждую команду свой канал (docs/protocol/01 §1).
 * Ключ предлагается ровно один раз и только publickey: повторные отказы OpenSSH наказывает блокировкой.
 */
class HostConnection private constructor(
    private val conn: Connection,
    val hostKey: String,
    private val socketRef: AtomicReference<Socket?>,
) : AutoCloseable {
    // sshlib's Connection.openSession() and Connection.close() both synchronize on Connection, and
    // ChannelManager.waitUntilChannelOpen() ignores interrupts. One open permit per connection bounds
    // in-flight opens; explicit whole-link retirement aborts socketRef directly without needing Connection's
    // monitor so workers and sockets never leak across retries.
    private val retired = AtomicBoolean(false)
    private val transportLost = AtomicBoolean(false)
    private val openPermit = Semaphore(1)

    init {
        conn.addConnectionMonitor { transportLost.set(true) }
    }

    /** True once this link has been retired or its underlying SSH transport / TCP socket closed. */
    internal val isClosed: Boolean get() = retired.get() || transportLost.get() || socketRef.get()?.isClosed == true

    /**
     * Cancellable pre-adoption login handle: exposes the captured transport socket to owner retirement
     * (e.g. [CatalogStream.stop]) and fences KEX and USERAUTH so a retired worker never authenticates
     * or hangs on sshlib's interrupt-ignoring waits.
     */
    class CancelHandle {
        private val lock = Any()
        @Volatile private var cancelled = false
        private val sockets = mutableListOf<Socket>()
        private var conn: Connection? = null
        private val cancelHooks = mutableListOf<() -> Unit>()

        val isCancelled: Boolean get() = cancelled

        /** Registers a transport socket at creation so [cancel] can abort blocking single- and dual-stack dials. */
        internal fun registerSocket(s: Socket): Boolean {
            val abortNow = synchronized(lock) {
                if (cancelled) true else { sockets += s; false }
            }
            if (abortNow) runCatching { s.close() }
            return !abortNow
        }

        internal fun unregisterSocket(s: Socket) {
            synchronized(lock) { sockets.remove(s) }
        }

        /** Registers a scoped hook and returns an unregister token; never retains thread interrupts across phases. */
        internal fun addCancelHook(hook: () -> Unit): () -> Unit {
            val runNow = synchronized(lock) {
                if (cancelled) true else { cancelHooks += hook; false }
            }
            if (runNow) {
                runCatching { hook() }
                return {}
            }
            return { synchronized(lock) { cancelHooks.remove(hook) } }
        }

        internal fun bind(s: Socket? = null, c: Connection? = null): Boolean {
            val abortNow = synchronized(lock) {
                if (cancelled) {
                    true
                } else {
                    if (s != null && s !in sockets) sockets += s
                    if (c != null) conn = c
                    false
                }
            }
            if (abortNow) {
                runCatching { s?.close() }
                if (c != null) closePool.execute { runCatching { c.close() } }
            }
            return !abortNow
        }

        fun cancel() {
            val (socks, c, hooks) = synchronized(lock) {
                if (cancelled) return
                cancelled = true
                Triple(
                    sockets.toList().also { sockets.clear() },
                    conn.also { conn = null },
                    cancelHooks.toList().also { cancelHooks.clear() },
                )
            }
            hooks.forEach { runCatching { it() } }
            // Abort underlying sockets directly without waiting for Connection's monitor: immediately wakes
            // blocking connect(), KEX, or USERAUTH reads (which ignore Thread.interrupt()).
            socks.forEach { runCatching { it.close() } }
            if (c != null) closePool.execute { runCatching { c.close() } }
        }
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val STREAM_OPEN_TIMEOUT_MS = 10_000L
        /** RFC 8305 / sshlib HappyEyeballsConnector stagger delay between address-family attempts. */
        internal const val HAPPY_EYEBALLS_STAGGER_MS = 250L
        /** Exact stdout cap for one-shot commands (iOS `OneShotOutput.maxBytes`, `OneShotOutput.swift:6`). */
        const val MAX_STDOUT_BYTES = 1 shl 20
        /** Cap for buffered stderr; excess stderr is still drained so flow control never stalls. */
        const val MAX_STDERR_BYTES = 64 * 1024

        private const val RUN_OPENING = 0
        private const val RUN_EXECUTING = 1
        private const val RUN_DONE = 2
        private const val RUN_TIMED_OUT = 3
        private const val RUN_OVERFLOW = 4
        private const val RUN_FAILED = 5

        private val deadlineScheduler = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "ssh-deadline").apply { isDaemon = true }
        }
        private val ioPool = Executors.newCachedThreadPool { r ->
            Thread(r, "ssh-run-io").apply { isDaemon = true }
        } as ThreadPoolExecutor
        private val closePool = Executors.newCachedThreadPool { r ->
            Thread(r, "ssh-close").apply { isDaemon = true }
        } as ThreadPoolExecutor

        internal fun activeIoWorkers(): Int = ioPool.activeCount
        internal fun activeCloseWorkers(): Int = closePool.activeCount

        /** Interleaves IPv6 and IPv4 addresses (RFC 8305 §4), keeping the first resolved family in front. */
        internal fun interleaveAddresses(addrs: List<InetAddress>): List<InetAddress> {
            if (addrs.size <= 1) return addrs
            val v6 = addrs.filterIsInstance<Inet6Address>()
            val v4 = addrs.filterIsInstance<Inet4Address>()
            val other = addrs.filter { it !is Inet6Address && it !is Inet4Address }
            val first = if (addrs.first() is Inet4Address) v4 else v6
            val second = if (addrs.first() is Inet4Address) v6 else v4
            val out = ArrayList<InetAddress>(addrs.size)
            val max = maxOf(first.size, second.size)
            for (i in 0 until max) {
                if (i < first.size) out += first[i]
                if (i < second.size) out += second[i]
            }
            out += other
            return out
        }

        /**
         * Happy Eyeballs staggered dual-stack connect under a single overall deadline (matching sshlib's
         * HappyEyeballsConnector): interleaves address families with a 250 ms stagger, returns ONLY the single
         * winning [Socket], and closes all losing and late sockets cleanly.
         */
        internal fun connectHappyEyeballs(
            addresses: List<InetAddress>,
            port: Int,
            connectTimeoutMs: Int,
            staggerMs: Long = HAPPY_EYEBALLS_STAGGER_MS,
            socketFactory: () -> Socket = { Socket() },
            dialAddress: (Socket, InetAddress, Int, Int) -> Unit = { s, addr, p, timeout ->
                s.connect(InetSocketAddress(addr, p), timeout)
            },
            beforeHandoff: (() -> Unit)? = null,
            onAttemptFinished: ((Int) -> Unit)? = null,
            deadlineNanos: Long? = null,
            nanoClock: () -> Long = System::nanoTime,
            cancel: CancelHandle? = null,
        ): Socket {
            val ordered = interleaveAddresses(addresses)
            if (ordered.isEmpty()) throw IOException("could not connect")
            if (Thread.currentThread().isInterrupted || cancel?.isCancelled == true) throw InterruptedIOException("connect interrupted")
            val effectiveDeadlineNanos = deadlineNanos ?: (nanoClock() + TimeUnit.MILLISECONDS.toNanos(connectTimeoutMs.coerceAtLeast(1).toLong()))
            fun remainingNanos(): Long = effectiveDeadlineNanos - nanoClock()

            if (ordered.size == 1) {
                val remNanos = remainingNanos()
                if (remNanos <= 0L) throw SocketTimeoutException("connection timed out")
                val s = socketFactory()
                if (cancel != null && !cancel.registerSocket(s)) {
                    throw InterruptedIOException("connect cancelled")
                }
                try {
                    s.tcpNoDelay = true
                    dialAddress(s, ordered[0], port, TimeUnit.NANOSECONDS.toMillis(remNanos).toInt().coerceAtLeast(1))
                    beforeHandoff?.invoke()
                    if (cancel?.isCancelled == true) {
                        cancel.unregisterSocket(s)
                        runCatching { s.close() }
                        throw InterruptedIOException("connect cancelled")
                    }
                    if (Thread.currentThread().isInterrupted) {
                        cancel?.unregisterSocket(s)
                        runCatching { s.close() }
                        throw InterruptedIOException("connect interrupted")
                    }
                    if (remainingNanos() <= 0L) {
                        cancel?.unregisterSocket(s)
                        runCatching { s.close() }
                        throw SocketTimeoutException("connection timed out")
                    }
                    return s
                } catch (e: IOException) {
                    cancel?.unregisterSocket(s)
                    runCatching { s.close() }
                    throw e
                }
            }

            // Single monitor settles winner election, committed handoff, cancellation/interrupt, deadline expiry, and socket cleanup atomically.
            val lock = Object()
            var winner: Socket? = null
            var handedOff = false
            var aborted = false
            var lastError: IOException? = null
            val activeSockets = mutableListOf<Socket>()
            val attemptDone = Array(ordered.size) { CountDownLatch(1) }
            var launched = 0
            var finished = 0

            fun abortAll() {
                val toClose = synchronized(lock) {
                    aborted = true
                    val list = if (handedOff) activeSockets.filter { it !== winner } else activeSockets.toList()
                    if (!handedOff) winner = null
                    lock.notifyAll()
                    list
                }
                toClose.forEach { s ->
                    cancel?.unregisterSocket(s)
                    runCatching { s.close() }
                }
            }

            val unregisterDialHook = cancel?.addCancelHook { abortAll() }
            try {
                for (i in ordered.indices) {
                    if (Thread.currentThread().isInterrupted || cancel?.isCancelled == true) {
                        abortAll()
                        throw InterruptedIOException("connect interrupted")
                    }
                    if (i > 0) {
                        val waitEnd = minOf(
                            nanoClock() + TimeUnit.MILLISECONDS.toNanos(staggerMs.coerceAtLeast(1L)),
                            effectiveDeadlineNanos,
                        )
                        synchronized(lock) {
                            while (winner == null && !aborted && attemptDone[i - 1].count > 0L) {
                                val leftMs = TimeUnit.NANOSECONDS.toMillis(waitEnd - nanoClock())
                                if (leftMs <= 0L) break
                                lock.wait(leftMs.coerceAtLeast(1L))
                            }
                        }
                    }
                    val shouldLaunch = synchronized(lock) {
                        if (winner != null || aborted || cancel?.isCancelled == true || remainingNanos() <= 0L) false
                        else { launched++; true }
                    }
                    if (!shouldLaunch) break

                    val addr = ordered[i]
                    ioPool.execute {
                        val s = socketFactory()
                        val registered = cancel == null || cancel.registerSocket(s)
                        val allowDial = registered && synchronized(lock) {
                            if (winner != null || aborted || remainingNanos() <= 0L) {
                                false
                            } else {
                                activeSockets += s
                                true
                            }
                        }
                        if (!allowDial) {
                            cancel?.unregisterSocket(s)
                            runCatching { s.close() }
                            attemptDone[i].countDown()
                            synchronized(lock) { finished++; lock.notifyAll() }
                            onAttemptFinished?.invoke(i)
                            return@execute
                        }
                        try {
                            s.tcpNoDelay = true
                            val leftMs = TimeUnit.NANOSECONDS.toMillis(remainingNanos())
                            if (leftMs <= 0L) throw SocketTimeoutException("connection timed out")
                            dialAddress(s, addr, port, leftMs.toInt())
                            val toClose = synchronized(lock) {
                                if (winner == null && !aborted && cancel?.isCancelled != true && remainingNanos() > 0L) {
                                    winner = s
                                    lock.notifyAll()
                                    activeSockets.filter { it !== s }
                                } else {
                                    listOf(s)
                                }
                            }
                            toClose.forEach { loser ->
                                cancel?.unregisterSocket(loser)
                                runCatching { loser.close() }
                            }
                        } catch (e: IOException) {
                            cancel?.unregisterSocket(s)
                            runCatching { s.close() }
                            synchronized(lock) { lastError = e }
                        } finally {
                            attemptDone[i].countDown()
                            synchronized(lock) { finished++; lock.notifyAll() }
                            onAttemptFinished?.invoke(i)
                        }
                    }
                }

                synchronized(lock) {
                    while (winner == null && !aborted && finished < launched) {
                        val leftMs = TimeUnit.NANOSECONDS.toMillis(remainingNanos())
                        if (leftMs <= 0L) break
                        lock.wait(leftMs.coerceAtLeast(1L))
                    }
                }
            } catch (e: InterruptedException) {
                abortAll()
                Thread.currentThread().interrupt()
                throw InterruptedIOException("connect interrupted").apply { initCause(e) }
            } finally {
                unregisterDialHook?.invoke()
            }

            beforeHandoff?.invoke()
            val (elected, losers) = synchronized(lock) {
                val w = winner
                if (w != null && !aborted && cancel?.isCancelled != true && !Thread.currentThread().isInterrupted && remainingNanos() > 0L) {
                    handedOff = true
                    w to activeSockets.filter { it !== w }
                } else {
                    aborted = true
                    winner = null
                    null to activeSockets.toList()
                }
            }
            losers.forEach { loser ->
                cancel?.unregisterSocket(loser)
                runCatching { loser.close() }
            }
            if (elected != null) return elected
            if (cancel?.isCancelled == true || Thread.currentThread().isInterrupted) throw InterruptedIOException("connect interrupted")
            if (remainingNanos() <= 0L) throw SocketTimeoutException("connection timed out")
            throw synchronized(lock) { lastError } ?: SocketTimeoutException("connection timed out")
        }

        fun open(host: String, port: Int, user: String, check: HostCheck, auth: Auth): HostConnection =
            openWithDialer(host, port, user, check, auth)

        private const val HS_PENDING = 0
        private const val HS_CONNECTED = 1
        private const val HS_TIMED_OUT = 2

        private val activeCancel = ThreadLocal<CancelHandle?>()

        /** Binds [handle] to the calling thread for the duration of [block] so [HostConnection.open] obeys owner retirement. */
        fun <T> withCancel(handle: CancelHandle, block: () -> T): T {
            val prev = activeCancel.get()
            activeCancel.set(handle)
            return try {
                block()
            } finally {
                if (prev == null) activeCancel.remove() else activeCancel.set(prev)
            }
        }

        internal fun openWithDialer(
            host: String,
            port: Int,
            user: String,
            check: HostCheck,
            auth: Auth,
            connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
            staggerMs: Long = HAPPY_EYEBALLS_STAGGER_MS,
            resolve: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
            socketFactory: () -> Socket = { Socket() },
            dialAddress: (Socket, InetAddress, Int, Int) -> Unit = { s, addr, p, timeout ->
                s.connect(InetSocketAddress(addr, p), timeout)
            },
            beforeHandoff: (() -> Unit)? = null,
            onAttemptFinished: ((Int) -> Unit)? = null,
            nanoClock: () -> Long = System::nanoTime,
            scheduleHandshakeDeadline: (Long, Runnable) -> Future<*> = { ms, r ->
                deadlineScheduler.schedule(r, ms, TimeUnit.MILLISECONDS)
            },
            beforeCommitHandshake: (() -> Unit)? = null,
            cancelHandle: CancelHandle? = null,
        ): HostConnection {
            val cancel = cancelHandle ?: activeCancel.get()
            if (cancel?.isCancelled == true) throw ConnectionFailedException(UiText.of(R.string.link_dropped))
            val conn = Connection(host, port)
            val socketRef = AtomicReference<Socket?>(null)
            if (cancel != null && !cancel.bind(c = conn)) {
                throw ConnectionFailedException(UiText.of(R.string.link_dropped))
            }
            val connectBudgetMs = connectTimeoutMs.coerceAtLeast(1).toLong()
            val connectDeadlineNanos = nanoClock() + TimeUnit.MILLISECONDS.toNanos(connectBudgetMs)
            // Single atomic transition decides timely KEX completion vs timeout, eliminating any settled/expired gap.
            val handshakeState = AtomicInteger(HS_PENDING)

            // Carry one absolute deadline across DNS resolution, Happy Eyeballs dial, handoff, and SSH banner/KEX:
            // sshlib's own timer starts before ProxyData and can fire before a socket exists, so this watchdog closes
            // the captured socketRef at connectDeadlineNanos if banner/KEX stalls after handoff.
            val handshakeTimer = scheduleHandshakeDeadline(connectBudgetMs, Runnable {
                if (handshakeState.compareAndSet(HS_PENDING, HS_TIMED_OUT)) {
                    runCatching { socketRef.getAndSet(null)?.close() }
                }
            })

            conn.setProxyData(ProxyData { h, p, _ ->
                if (Thread.currentThread().isInterrupted || cancel?.isCancelled == true) {
                    throw InterruptedIOException("connect cancelled")
                }
                val remResolveNanos = connectDeadlineNanos - nanoClock()
                if (handshakeState.get() != HS_PENDING || remResolveNanos <= 0L) throw SocketTimeoutException("connection timed out")
                // Cancellable DNS settlement via a scoped monitor wake (never retains Thread.interrupt() across phases).
                val resolveLock = Object()
                var resolveDone = false
                var resolvedAddrs: List<InetAddress>? = null
                var resolveError: Throwable? = null
                val resolveFuture = ioPool.submit {
                    try {
                        val result = resolve(h)
                        synchronized(resolveLock) {
                            resolvedAddrs = result
                            resolveDone = true
                            resolveLock.notifyAll()
                        }
                    } catch (t: Throwable) {
                        synchronized(resolveLock) {
                            resolveError = t
                            resolveDone = true
                            resolveLock.notifyAll()
                        }
                    }
                }
                val unregisterResolveHook = cancel?.addCancelHook {
                    resolveFuture.cancel(true)
                    synchronized(resolveLock) { resolveLock.notifyAll() }
                }
                val addrs = try {
                    synchronized(resolveLock) {
                        while (!resolveDone && cancel?.isCancelled != true && handshakeState.get() == HS_PENDING) {
                            val leftMs = TimeUnit.NANOSECONDS.toMillis(connectDeadlineNanos - nanoClock())
                            if (leftMs <= 0L) break
                            resolveLock.wait(leftMs.coerceAtLeast(1L))
                        }
                        when {
                            cancel?.isCancelled == true -> {
                                resolveFuture.cancel(true)
                                throw InterruptedIOException("connect cancelled")
                            }
                            !resolveDone -> {
                                resolveFuture.cancel(true)
                                throw SocketTimeoutException("connection timed out")
                            }
                            resolveError != null -> throw (resolveError as? IOException) ?: IOException("resolve failed", resolveError)
                            else -> resolvedAddrs ?: emptyList()
                        }
                    }
                } catch (e: InterruptedException) {
                    resolveFuture.cancel(true)
                    Thread.currentThread().interrupt()
                    throw InterruptedIOException("connect interrupted").apply { initCause(e) }
                } finally {
                    unregisterResolveHook?.invoke()
                }
                val remDialNanos = connectDeadlineNanos - nanoClock()
                if (cancel?.isCancelled == true) throw InterruptedIOException("connect cancelled")
                if (handshakeState.get() != HS_PENDING || remDialNanos <= 0L) throw SocketTimeoutException("connection timed out")
                val s = connectHappyEyeballs(
                    addresses = addrs,
                    port = p,
                    connectTimeoutMs = TimeUnit.NANOSECONDS.toMillis(remDialNanos).toInt().coerceAtLeast(1),
                    staggerMs = staggerMs,
                    socketFactory = socketFactory,
                    dialAddress = dialAddress,
                    beforeHandoff = beforeHandoff,
                    onAttemptFinished = onAttemptFinished,
                    deadlineNanos = connectDeadlineNanos,
                    nanoClock = nanoClock,
                    cancel = cancel,
                )
                socketRef.set(s)
                if (cancel != null && !cancel.bind(s = s, c = conn)) {
                    if (socketRef.compareAndSet(s, null)) runCatching { s.close() }
                    throw InterruptedIOException("connect cancelled")
                }
                if (handshakeState.get() != HS_PENDING || connectDeadlineNanos - nanoClock() <= 0L) {
                    if (socketRef.compareAndSet(s, null)) runCatching { s.close() }
                    throw SocketTimeoutException("connection timed out")
                }
                s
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
                val expired = handshakeState.get() == HS_TIMED_OUT ||
                    (connectDeadlineNanos - nanoClock() <= 0L && handshakeState.compareAndSet(HS_PENDING, HS_TIMED_OUT))
                handshakeState.compareAndSet(HS_PENDING, HS_TIMED_OUT)
                handshakeTimer.cancel(false)
                runCatching { socketRef.getAndSet(null)?.close() }
                closePool.execute { runCatching { conn.close() } }
                if (cancel?.isCancelled == true) {
                    throw ConnectionFailedException(UiText.of(R.string.link_dropped), e)
                }
                // при сопряжении чужой ключ чаще всего значит, что по адресу ответил другой ssh-сервер (iOS #1423)
                mismatch?.let {
                    throw HostKeyMismatch(if (check is HostCheck.Fingerprints) UiText.of(R.string.pair_other_server, host, port.toString(), it)
                        else UiText.of(R.string.host_key_mismatch, it), presentedPrint)
                }
                if (expired) {
                    throw friendlyConnectionError(SocketTimeoutException("connection timed out").apply { initCause(e) }, connecting = true)
                }
                throw friendlyConnectionError(e, connecting = true)
            }
            // Commit KEX completion against the monotonic deadline AND owner retirement in one transition so a late
            // or retired KEX closes the socket and never reaches USERAUTH.
            beforeCommitHandshake?.invoke()
            if (cancel?.isCancelled == true) {
                handshakeState.compareAndSet(HS_PENDING, HS_TIMED_OUT)
                handshakeTimer.cancel(false)
                runCatching { socketRef.getAndSet(null)?.close() }
                closePool.execute { runCatching { conn.close() } }
                throw ConnectionFailedException(UiText.of(R.string.link_dropped))
            }
            val timedOutAfterConnect = if (connectDeadlineNanos - nanoClock() <= 0L) {
                handshakeState.compareAndSet(HS_PENDING, HS_TIMED_OUT)
                true
            } else {
                !handshakeState.compareAndSet(HS_PENDING, HS_CONNECTED)
            }
            handshakeTimer.cancel(false)
            if (timedOutAfterConnect) {
                runCatching { socketRef.getAndSet(null)?.close() }
                closePool.execute { runCatching { conn.close() } }
                throw friendlyConnectionError(SocketTimeoutException("connection timed out"), connecting = true)
            }
            val ok = try {
                if (cancel?.isCancelled == true) throw ConnectionFailedException(UiText.of(R.string.link_dropped))
                when (auth) {
                    is Auth.Signer -> conn.authenticateWithPublicKey(user, auth.proxy)
                    is Auth.Key -> conn.authenticateWithPublicKey(user, auth.keyPair)
                }
            } catch (e: Exception) {
                runCatching { socketRef.getAndSet(null)?.close() }
                closePool.execute { runCatching { conn.close() } }
                if (cancel?.isCancelled == true) {
                    throw ConnectionFailedException(UiText.of(R.string.link_dropped), e)
                }
                // sshlib заворачивает ошибку подписи: без подтверждения личности — его текст, а не «auth failed»
                generateSequence<Throwable>(e) { it.cause }.filterIsInstance<PresenceNeeded>().firstOrNull()?.let { throw it }
                if (e is HasUiText) throw e
                if (e is IOException) throw friendlyConnectionError(e, connecting = true)
                throw e
            }
            if (cancel?.isCancelled == true) {
                runCatching { socketRef.getAndSet(null)?.close() }
                closePool.execute { runCatching { conn.close() } }
                throw ConnectionFailedException(UiText.of(R.string.link_dropped))
            }
            if (!ok) {
                runCatching { socketRef.getAndSet(null)?.close() }
                closePool.execute { runCatching { conn.close() } }
                throw KeyRefused()
            }
            return HostConnection(conn, presented, socketRef)
        }

        /** Maps raw Java/sshlib I/O errors into user-facing localized [HasUiText] failures, preserving typed errors. */
        internal fun friendlyConnectionError(e: Throwable, connecting: Boolean = false): IOException {
            generateSequence(e) { it.cause }.forEach { cause ->
                if (cause is IOException && cause is HasUiText) return cause
            }
            val text = generateSequence(e) { it.cause }.firstNotNullOfOrNull { cause ->
                when (cause) {
                    is HasUiText -> cause.text
                    is UnknownHostException -> UiText.of(R.string.conn_unknown_host)
                    is SocketTimeoutException -> UiText.of(R.string.conn_timed_out)
                    is ConnectException -> UiText.of(R.string.conn_refused)
                    is NoRouteToHostException -> UiText.of(R.string.conn_unreachable)
                    is EOFException, is SocketException -> UiText.of(if (connecting) R.string.conn_failed else R.string.link_dropped)
                    else -> null
                }
            } ?: UiText.of(if (connecting) R.string.conn_failed else R.string.link_dropped)
            return ConnectionFailedException(text, e)
        }

        private sealed interface RunSettlement {
            data class Success(val result: Result) : RunSettlement
            data class Failure(val state: Int, val error: Throwable) : RunSettlement
        }

        /**
         * Executes one command end-to-end under a single deadline covering open, exec, stdin write, concurrent
         * bounded stdout/stderr drain, and exit-status wait. All blocking SSH work and channel cleanup stay off
         * both the caller thread and the deadline timer thread; outcome and payload settle atomically under one
         * monitor with a monotonic deadline check so neither a late result nor a split-state timeout can win.
         */
        internal fun runBounded(
            openChannel: () -> RunChannel,
            command: String,
            stdin: String? = null,
            timeoutMs: Long = 15_000,
            maxStdoutBytes: Int = MAX_STDOUT_BYTES,
            maxStderrBytes: Int = MAX_STDERR_BYTES,
            executor: ExecutorService = ioPool,
            nanoClock: () -> Long = System::nanoTime,
            scheduleDeadline: (Long, Runnable) -> Future<*> = { ms, r ->
                deadlineScheduler.schedule(r, ms, TimeUnit.MILLISECONDS)
            },
            beforeCommitSuccess: (() -> Unit)? = null,
        ): Result {
            if (timeoutMs <= 0L) throw CommandTimeoutException()
            val deadlineNanos = nanoClock() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            fun remainingNanos(): Long = deadlineNanos - nanoClock()

            val settleLock = Object()
            var state = RUN_OPENING
            var settlement: RunSettlement? = null
            val channelRef = AtomicReference<RunChannel?>(null)
            val done = CountDownLatch(1)
            val tasks = CopyOnWriteArrayList<Future<*>>()

            fun isActive(): Boolean = synchronized(settleLock) { state == RUN_OPENING || state == RUN_EXECUTING }
            fun isExecuting(): Boolean = synchronized(settleLock) { state == RUN_EXECUTING }

            fun closeAsync(ch: RunChannel?) {
                if (ch == null) return
                closePool.execute { runCatching { ch.close() } }
            }

            fun track(task: Future<*>) {
                tasks += task
                if (!isActive()) task.cancel(true)
            }

            fun settleFailure(terminalState: Int, err: Throwable) {
                val won = synchronized(settleLock) {
                    if (settlement != null) {
                        false
                    } else {
                        val expired = terminalState == RUN_FAILED && remainingNanos() <= 0L
                        val effectiveState = if (expired) RUN_TIMED_OUT else terminalState
                        val effectiveErr = if (expired) CommandTimeoutException() else err
                        state = effectiveState
                        settlement = RunSettlement.Failure(effectiveState, effectiveErr)
                        true
                    }
                }
                if (won) {
                    done.countDown()
                    closeAsync(channelRef.getAndSet(null))
                    tasks.forEach { it.cancel(true) }
                }
            }

            fun settleSuccess(result: Result) {
                var wonSuccess = false
                var wonTimeout = false
                synchronized(settleLock) {
                    if (settlement == null && state == RUN_EXECUTING) {
                        if (remainingNanos() > 0L) {
                            state = RUN_DONE
                            settlement = RunSettlement.Success(result)
                            wonSuccess = true
                        } else {
                            state = RUN_TIMED_OUT
                            settlement = RunSettlement.Failure(RUN_TIMED_OUT, CommandTimeoutException())
                            wonTimeout = true
                        }
                    }
                }
                if (wonSuccess) {
                    done.countDown()
                    closeAsync(channelRef.getAndSet(null))
                } else if (wonTimeout) {
                    done.countDown()
                    closeAsync(channelRef.getAndSet(null))
                    tasks.forEach { it.cancel(true) }
                }
            }

            // Timer never performs blocking SSH I/O or ch.close(); a stuck close on command A cannot delay command B.
            val timer = scheduleDeadline(timeoutMs, Runnable {
                settleFailure(RUN_TIMED_OUT, CommandTimeoutException())
            })

            track(executor.submit {
                try {
                    val ch = openChannel()
                    channelRef.set(ch)
                    // Fence exec against abandonment and expired deadline: a late open closes without executing.
                    val enteredExec = synchronized(settleLock) {
                        if (settlement == null && state == RUN_OPENING && remainingNanos() > 0L) {
                            state = RUN_EXECUTING
                            true
                        } else {
                            false
                        }
                    }
                    if (!enteredExec) {
                        settleFailure(RUN_TIMED_OUT, CommandTimeoutException())
                        closeAsync(channelRef.getAndSet(null) ?: ch)
                        return@submit
                    }

                    ch.exec(command)

                    // Recheck ownership and deadline immediately after exec so a late exec reply (while async
                    // close is still pending) never submits stdin or writes any input bytes.
                    if (!isExecuting() || remainingNanos() <= 0L) {
                        settleFailure(RUN_TIMED_OUT, CommandTimeoutException())
                        return@submit
                    }

                    val ioError = AtomicReference<Throwable?>(null)
                    val stdinError = AtomicReference<Throwable?>(null)
                    val stderrBuf = ByteArrayOutputStream()
                    val stderrDone = CountDownLatch(1)
                    val stdinDone = CountDownLatch(if (stdin != null) 1 else 0)

                    if (stdin != null) {
                        val bytes = stdin.toByteArray(Charsets.UTF_8)
                        track(executor.submit {
                            try {
                                if (!isExecuting() || remainingNanos() <= 0L) return@submit
                                val stream = ch.stdin
                                // Recheck ownership and deadline AFTER acquiring stdin so a descheduled worker
                                // or delayed getter while close is pending writes zero late bytes or EOF.
                                if (!isExecuting() || remainingNanos() <= 0L) return@submit
                                stream.write(bytes)
                                stream.flush()
                                // Revalidate ownership and deadline AFTER write before sending wire EOF:
                                // if write stalled past timeout, channel retirement handles cleanup without late EOF.
                                if (isExecuting() && remainingNanos() > 0L) {
                                    stream.close()
                                }
                            } catch (t: Throwable) {
                                if (isExecuting()) {
                                    stdinError.compareAndSet(null, t)
                                    // Settle timely stdin write/flush failure immediately and retire only this
                                    // channel without sending wire EOF, so blocked stdout/exit never turns it into a timeout.
                                    settleFailure(RUN_FAILED, friendlyConnectionError(t))
                                }
                            } finally {
                                stdinDone.countDown()
                            }
                        })
                    } else if (isExecuting() && remainingNanos() > 0L) {
                        val stream = runCatching { ch.stdin }.getOrNull()
                        if (stream != null && isExecuting() && remainingNanos() > 0L) {
                            runCatching { stream.close() }
                        }
                    }

                    track(executor.submit {
                        try {
                            val buf = ByteArray(8192)
                            var kept = 0
                            val errStream = ch.stderr
                            while (isExecuting()) {
                                val n = errStream.read(buf)
                                if (n < 0) break
                                if (n > 0 && kept < maxStderrBytes) {
                                    val take = minOf(n, maxStderrBytes - kept)
                                    stderrBuf.write(buf, 0, take)
                                    kept += take
                                }
                            }
                        } catch (t: Throwable) {
                            if (isExecuting()) ioError.compareAndSet(null, t)
                        } finally {
                            stderrDone.countDown()
                        }
                    })

                    val stdoutBuf = ByteArrayOutputStream()
                    try {
                        val buf = ByteArray(8192)
                        var total = 0
                        val outStream = ch.stdout
                        while (isExecuting()) {
                            val n = outStream.read(buf)
                            if (n < 0) break
                            if (n > 0) {
                                if (total + n > maxStdoutBytes) {
                                    settleFailure(RUN_OVERFLOW, CommandOverflowException())
                                    return@submit
                                }
                                stdoutBuf.write(buf, 0, n)
                                total += n
                            }
                        }
                    } catch (t: Throwable) {
                        if (isExecuting()) ioError.compareAndSet(null, t)
                    }

                    if (!isExecuting()) return@submit

                    val remStderr = remainingNanos()
                    if (remStderr <= 0L || !stderrDone.await(remStderr, TimeUnit.NANOSECONDS)) {
                        settleFailure(RUN_TIMED_OUT, CommandTimeoutException())
                        return@submit
                    }
                    if (stdin != null) {
                        val remStdin = remainingNanos()
                        if (remStdin <= 0L || !stdinDone.await(remStdin, TimeUnit.NANOSECONDS)) {
                            settleFailure(RUN_TIMED_OUT, CommandTimeoutException())
                            return@submit
                        }
                    }

                    if (!isExecuting()) return@submit

                    while (isExecuting()) {
                        if (ch.exitStatus != null) break
                        val remMs = TimeUnit.NANOSECONDS.toMillis(remainingNanos())
                        if (remMs <= 0L) {
                            settleFailure(RUN_TIMED_OUT, CommandTimeoutException())
                            return@submit
                        }
                        val waitedOut = ch.waitForExit(remMs)
                        if (!isExecuting()) return@submit
                        if (waitedOut) {
                            settleFailure(RUN_TIMED_OUT, CommandTimeoutException())
                            return@submit
                        }
                        break
                    }

                    if (!isExecuting()) return@submit
                    stdinError.get()?.let {
                        settleFailure(RUN_FAILED, friendlyConnectionError(it))
                        return@submit
                    }
                    ioError.get()?.let {
                        settleFailure(RUN_FAILED, friendlyConnectionError(it))
                        return@submit
                    }

                    val result = Result(ch.exitStatus, stdoutBuf.toString(Charsets.UTF_8.name()), stderrBuf.toString(Charsets.UTF_8.name()))
                    beforeCommitSuccess?.invoke()
                    settleSuccess(result)
                } catch (t: Throwable) {
                    if (isActive()) {
                        settleFailure(RUN_FAILED, friendlyConnectionError(t))
                    }
                } finally {
                    closeAsync(channelRef.getAndSet(null))
                }
            })

            // Caller awaits completion under the single deadline without running blocking SSH I/O or self-interrupts.
            try {
                val left = remainingNanos()
                if (left <= 0L || !done.await(left, TimeUnit.NANOSECONDS)) {
                    settleFailure(RUN_TIMED_OUT, CommandTimeoutException())
                }
            } catch (e: InterruptedException) {
                settleFailure(RUN_FAILED, friendlyConnectionError(e))
                Thread.currentThread().interrupt()
            } finally {
                timer.cancel(false)
            }

            return when (val final = synchronized(settleLock) { settlement }) {
                is RunSettlement.Success -> final.result
                is RunSettlement.Failure -> throw final.error
                null -> throw CommandTimeoutException()
            }
        }
    }

    /** Minimal channel contract used by [runBounded]: sshlib [Session] in production, piped test channel on device. */
    internal interface RunChannel : AutoCloseable {
        fun exec(command: String)
        val stdin: OutputStream
        val stdout: InputStream
        val stderr: InputStream
        /** Waits up to [timeoutMs] for exit status/signal or channel close; returns true if timed out without either. */
        fun waitForExit(timeoutMs: Long): Boolean
        val exitStatus: Int?
        override fun close()
    }

    private class SshRunChannel(private val s: Session) : RunChannel {
        override fun exec(command: String) = s.execCommand(command)
        override val stdin: OutputStream get() = s.stdin
        override val stdout: InputStream get() = s.stdout
        override val stderr: InputStream get() = s.stderr
        override fun waitForExit(timeoutMs: Long): Boolean {
            if (s.exitStatus != null || s.exitSignal != null) return false
            val cond = s.waitForCondition(
                ChannelCondition.EXIT_STATUS or ChannelCondition.EXIT_SIGNAL or ChannelCondition.CLOSED,
                timeoutMs.coerceAtLeast(1),
            )
            if ((cond and ChannelCondition.EXIT_STATUS) != 0 || (cond and ChannelCondition.EXIT_SIGNAL) != 0) return false
            if ((cond and ChannelCondition.CLOSED) != 0) return false
            return (cond and ChannelCondition.TIMEOUT) != 0
        }
        override val exitStatus: Int? get() = s.exitStatus
        override fun close() { runCatching { s.close() } }
    }

    sealed interface Auth {
        /** Ключ, который нельзя достать (Keystore): подписывает сам. */
        class Signer(val proxy: SignatureProxy) : Auth
        /** Обычная пара ключей: одноразовый ключ сопряжения, ключи в тестах. */
        class Key(val keyPair: KeyPair) : Auth
    }

    class Result(val status: Int?, val stdout: String, val stderr: String)

    private fun openBoundedSession(timeoutMs: Long): RunChannel {
        if (retired.get()) throw ConnectionFailedException(UiText.of(R.string.link_dropped))
        if (!openPermit.tryAcquire(timeoutMs, TimeUnit.MILLISECONDS)) throw CommandTimeoutException()
        try {
            if (retired.get()) throw ConnectionFailedException(UiText.of(R.string.link_dropped))
            val session = conn.openSession()
            if (retired.get()) {
                closePool.execute { runCatching { session.close() } }
                throw ConnectionFailedException(UiText.of(R.string.link_dropped))
            }
            return SshRunChannel(session)
        } finally {
            openPermit.release()
        }
    }

    /** Разовая команда без pty. stdin, если задан, отправляется целиком и закрывается (EOF). */
    fun run(command: String, stdin: String? = null, timeoutMs: Long = 15_000): Result {
        if (retired.get()) throw ConnectionFailedException(UiText.of(R.string.link_dropped))
        return runBounded(
            openChannel = { openBoundedSession(timeoutMs) },
            command = wire(command),
            stdin = stdin,
            timeoutMs = timeoutMs,
        )
    }

    /** Канал для потоков (каталог, события сессии) и для redeem с построчным ответом. */
    fun open(command: String, pty: Pty? = null, timeoutMs: Long = STREAM_OPEN_TIMEOUT_MS): Session =
        openStreamBounded(command, pty, timeoutMs)

    /**
     * Opens a streaming channel (OPEN + optional PTY + EXEC) under one deadline with a single atomic monitor
     * settling permit ownership and session handoff: abandoning before worker entry releases [openPermit]
     * immediately, and abandoning between EXEC and handoff closes the orphaned channel without touching siblings.
     */
    internal fun openStreamBounded(
        command: String,
        pty: Pty? = null,
        timeoutMs: Long = STREAM_OPEN_TIMEOUT_MS,
        executor: ExecutorService = ioPool,
        nanoClock: () -> Long = System::nanoTime,
        beforeHandoff: (() -> Unit)? = null,
    ): Session {
        if (retired.get()) throw ConnectionFailedException(UiText.of(R.string.link_dropped))
        val budgetMs = timeoutMs.coerceAtLeast(1L)
        val deadlineNanos = nanoClock() + TimeUnit.MILLISECONDS.toNanos(budgetMs)
        fun remainingNanos(): Long = deadlineNanos - nanoClock()
        if (!openPermit.tryAcquire(budgetMs, TimeUnit.MILLISECONDS)) throw CommandTimeoutException()

        val handoffLock = Object()
        var workerStarted = false
        var permitReleased = false
        var abandoned = false
        var settled = false
        var liveSession: Session? = null
        var handedSession: Session? = null
        var failure: Throwable? = null

        fun releasePermitOnce() {
            val doRelease = synchronized(handoffLock) {
                if (permitReleased) false else { permitReleased = true; true }
            }
            if (doRelease) openPermit.release()
        }

        val future = try {
            executor.submit {
                try {
                    val proceed = synchronized(handoffLock) {
                        if (abandoned || retired.get() || remainingNanos() <= 0L) {
                            settled = true
                            handoffLock.notifyAll()
                            false
                        } else {
                            workerStarted = true
                            true
                        }
                    }
                    if (!proceed) return@submit

                    val s = conn.openSession()
                    // openPermit guards only Connection.openSession() (Connection's monitor); release it now so a
                    // slow PTY/EXEC reply on this channel never blocks sibling opens or health checks on the link.
                    releasePermitOnce()
                    // Publish opened session under handoffLock BEFORE PTY/EXEC so timeout or interrupt
                    // closes it immediately and wakes sshlib's interrupt-ignoring reply waits.
                    val keepOpening = synchronized(handoffLock) {
                        if (abandoned || retired.get() || remainingNanos() <= 0L) {
                            false
                        } else {
                            liveSession = s
                            true
                        }
                    }
                    if (!keepOpening) {
                        closePool.execute { runCatching { s.close() } }
                        throw CommandTimeoutException()
                    }
                    if (pty != null) s.requestPTY("xterm-256color", pty.cols, pty.rows, 0, 0, null)
                    if (synchronized(handoffLock) { abandoned } || retired.get() || remainingNanos() <= 0L) {
                        throw CommandTimeoutException()
                    }
                    s.execCommand(wire(command))
                    beforeHandoff?.invoke()

                    synchronized(handoffLock) {
                        if (!abandoned && !retired.get() && remainingNanos() > 0L && liveSession === s) {
                            liveSession = null
                            handedSession = s
                            settled = true
                            handoffLock.notifyAll()
                        } else {
                            settled = true
                            handoffLock.notifyAll()
                        }
                    }
                } catch (e: Throwable) {
                    synchronized(handoffLock) {
                        if (!settled) {
                            failure = e
                            settled = true
                            handoffLock.notifyAll()
                        }
                    }
                } finally {
                    val leftover = synchronized(handoffLock) {
                        liveSession.also { liveSession = null }
                    }
                    if (leftover != null) closePool.execute { runCatching { leftover.close() } }
                    releasePermitOnce()
                }
            }
        } catch (e: Throwable) {
            releasePermitOnce()
            throw friendlyConnectionError(e)
        }

        var interrupted = false
        synchronized(handoffLock) {
            while (!settled) {
                val remMs = TimeUnit.NANOSECONDS.toMillis(remainingNanos())
                if (remMs <= 0L) break
                try {
                    handoffLock.wait(remMs.coerceAtLeast(1L))
                } catch (_: InterruptedException) {
                    interrupted = true
                    break
                }
            }
            val s = handedSession
            if (s != null && !interrupted && !retired.get() && remainingNanos() > 0L) {
                handedSession = null
                return s
            }
            abandoned = true
            handedSession = null
            val active = liveSession
            liveSession = null
            if (s != null) {
                closePool.execute { runCatching { s.close() } }
            }
            if (active != null && active !== s) {
                closePool.execute { runCatching { active.close() } }
            }
            if (!workerStarted) {
                future.cancel(false)
                if (!permitReleased) {
                    permitReleased = true
                    openPermit.release()
                }
            } else {
                future.cancel(true)
            }
            if (interrupted) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException("stream open interrupted")
            }
            val err = failure
            if (err != null && remainingNanos() > 0L && !retired.get()) {
                if (err is IOException) throw err
                throw friendlyConnectionError(err)
            }
            if (retired.get()) throw ConnectionFailedException(UiText.of(R.string.link_dropped))
            throw CommandTimeoutException()
        }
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

    override fun close() {
        if (!retired.compareAndSet(false, true)) return
        // Abort the underlying socket directly without waiting for Connection's monitor: wakes any blocked
        // waitUntilChannelOpen() immediately so open workers, close workers, and sockets never leak across retries.
        runCatching { socketRef.getAndSet(null)?.close() }
        val task = closePool.submit { runCatching { conn.close() } }
        if (openPermit.availablePermits() > 0) {
            runCatching { task.get(50, TimeUnit.MILLISECONDS) }
        }
    }
}
