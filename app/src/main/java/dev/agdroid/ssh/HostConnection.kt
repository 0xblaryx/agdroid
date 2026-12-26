package dev.agdroid.ssh

import dev.agdroid.core.HasUiText
import dev.agdroid.core.UiText
import dev.agdroid.R
import com.trilead.ssh2.ChannelCondition
import com.trilead.ssh2.Connection
import com.trilead.ssh2.ServerHostKeyVerifier
import com.trilead.ssh2.Session
import com.trilead.ssh2.auth.SignatureProxy
import com.trilead.ssh2.signature.ECDSASHA2Verify.ECDSASHA2NISTP256Verify
import dev.agdroid.core.Remote
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Base64
import java.security.KeyPair
import java.security.PublicKey
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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

/**
 * Одно ssh-соединение с маком; на каждую команду свой канал (docs/protocol/01 §1).
 * Ключ предлагается ровно один раз и только publickey: повторные отказы OpenSSH наказывает блокировкой.
 */
class HostConnection private constructor(
    private val conn: Connection,
    val hostKey: String,
    /** Открытый ключ, которым вошло это соединение (`ecdsa-sha2-nistp256 <base64>`), если это P-256. */
    val publicKeyLine: String?,
    private val transportSocket: Socket? = null,
) : AutoCloseable {
    @Volatile private var closed = false

    init {
        conn.addConnectionMonitor { closed = true }
    }

    val isOpen: Boolean get() = !closed

    companion object {
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val HAPPY_EYEBALLS_DELAY_MS = 250L
        private const val MAX_UPGRADE_STDOUT_BYTES = 4096
        // ConnectBot sshlib ChannelManager.msgChannelOpenFailure + waitUntilChannelOpen (reasonCode == 1)
        private const val PROHIBITED_PREFIX =
            "Could not open channel (The server refused to open the channel (SSH_OPEN_ADMINISTRATIVELY_PROHIBITED, '"
        @Volatile internal var onUpgradeWorkerExit: (() -> Unit)? = null
        private val currentDialScope = ThreadLocal<DialScope?>()

        internal fun activeDialScope(): DialScope? = currentDialScope.get()

        internal fun <T> withDialScope(scope: DialScope, block: () -> T): T {
            val prev = currentDialScope.get()
            currentDialScope.set(scope)
            return try {
                block()
            } finally {
                if (prev == null) currentDialScope.remove() else currentDialScope.set(prev)
            }
        }

        /** Только SSH_MSG_CHANNEL_OPEN_FAILURE с кодом 1 (SSH_OPEN_ADMINISTRATIVELY_PROHIBITED). */
        internal fun isForwardProhibited(e: Throwable): Boolean =
            e.message?.startsWith(PROHIBITED_PREFIX) == true

        /** Чередует семейства адресов (RFC 8305), сохраняя приоритет семейства первого адреса из DNS. */
        internal fun interleaveByFamily(addresses: List<InetAddress>): List<InetAddress> {
            if (addresses.size <= 1) return addresses
            val v6 = addresses.filterIsInstance<Inet6Address>()
            val v4 = addresses.filterIsInstance<Inet4Address>()
            val other = addresses.filter { it !is Inet6Address && it !is Inet4Address }
            val (first, second) = if (addresses.first() is Inet6Address) v6 to v4 else v4 to v6
            return buildList(addresses.size) {
                val max = maxOf(first.size, second.size)
                for (i in 0 until max) {
                    if (i < first.size) add(first[i])
                    if (i < second.size) add(second[i])
                }
                addAll(other)
            }
        }

        /**
         * Happy Eyeballs (250 мс stagger) под одним общим дедлайном: сохраняет порядок семейств DNS, оставляет только
         * победивший сокет для `HostConnection.close()` и закрывает все проигравшие/поздние/отменённые сокеты.
         * Отмена и решение о передаче сокета принадлежат вызывающему; прерывание потока не проглатывается.
         */
        internal fun openTransportSocket(
            host: String,
            port: Int,
            timeoutMs: Int,
            resolve: (String) -> Array<InetAddress> = InetAddress::getAllByName,
            socketFactory: () -> Socket = ::Socket,
            connectSocket: (Socket, InetSocketAddress, Int) -> Unit = { s, ep, t -> s.connect(ep, t) },
            staggerMs: Long = HAPPY_EYEBALLS_DELAY_MS,
            clockNanos: () -> Long = System::nanoTime,
            deadlineNanosOverride: Long? = null,
            dialScope: DialScope? = null,
            onWinnerElected: (() -> Unit)? = null,
        ): Socket {
            val budgetMs = timeoutMs.coerceAtLeast(1).toLong()
            val deadlineNanos = deadlineNanosOverride ?: (clockNanos() + TimeUnit.MILLISECONDS.toNanos(budgetMs))
            fun remainingMs(): Long = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - clockNanos())
            fun isAborted(): Boolean = Thread.currentThread().isInterrupted || dialScope?.isCancelled == true
            fun throwIfAborted() {
                if (isAborted()) throw java.io.InterruptedIOException("connect interrupted: $host:$port")
            }
            fun finishHandOff(sock: Socket): Socket {
                if (isAborted()) {
                    runCatching { sock.close() }
                    throw java.io.InterruptedIOException("connect interrupted: $host:$port")
                }
                val rem = remainingMs()
                if (rem <= 0) {
                    runCatching { sock.close() }
                    throw java.net.SocketTimeoutException("connect timed out: $host:$port")
                }
                runCatching { sock.soTimeout = rem.coerceAtMost(Int.MAX_VALUE.toLong()).toInt() }
                return sock
            }

            throwIfAborted()
            // Запускаем DNS в отдельном daemon-потоке с независимым ожиданием: даже если системный resolver
            // игнорирует interrupt, отмена DialScope или истечение дедлайна сразу освобождают вызывающий поток.
            val dnsLock = Object()
            var dnsDone = false
            var dnsAddrs: List<InetAddress>? = null
            var dnsErr: Throwable? = null
            val dnsThread = thread(name = "ssh-dns", isDaemon = true) {
                try {
                    val res = resolve(host).toList()
                    synchronized(dnsLock) {
                        dnsAddrs = res
                        dnsDone = true
                        dnsLock.notifyAll()
                    }
                } catch (t: Throwable) {
                    synchronized(dnsLock) {
                        dnsErr = t
                        dnsDone = true
                        dnsLock.notifyAll()
                    }
                }
            }
            dialScope?.register {
                dnsThread.interrupt()
                synchronized(dnsLock) { dnsLock.notifyAll() }
            }
            var dnsInterrupted = false
            synchronized(dnsLock) {
                while (!dnsDone) {
                    if (isAborted()) {
                        dnsInterrupted = true
                        break
                    }
                    val rem = remainingMs()
                    if (rem <= 0) break
                    try {
                        dnsLock.wait(rem.coerceAtMost(250))
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        dnsInterrupted = true
                        break
                    }
                }
            }
            if (dnsInterrupted || isAborted()) {
                dnsThread.interrupt()
                throw java.io.InterruptedIOException("connect interrupted during dns: $host:$port")
            }
            if (!dnsDone) {
                dnsThread.interrupt()
                throw java.net.SocketTimeoutException("connect timed out during dns: $host:$port")
            }
            dnsErr?.let { err ->
                when (err) {
                    is IOException -> throw err
                    is RuntimeException -> throw err
                    else -> throw IOException("could not resolve $host", err)
                }
            }
            val ordered = interleaveByFamily(dnsAddrs.orEmpty())
            // Повторная проверка сразу после DNS: прерванный/отменённый caller не должен начинать ни одного connect()
            throwIfAborted()
            if (ordered.isEmpty()) throw IOException("could not resolve $host")
            if (ordered.size == 1) {
                val rem = remainingMs()
                if (rem <= 0) throw java.net.SocketTimeoutException("connect timed out: $host:$port")
                val sock = socketFactory()
                dialScope?.register { runCatching { sock.close() } }
                if (isAborted()) {
                    runCatching { sock.close() }
                    throw java.io.InterruptedIOException("connect interrupted: $host:$port")
                }
                try {
                    connectSocket(sock, InetSocketAddress(ordered[0], port), rem.toInt())
                } catch (e: IOException) {
                    runCatching { sock.close() }
                    throw e
                } catch (t: Throwable) {
                    runCatching { sock.close() }
                    throw t
                }
                return finishHandOff(sock)
            }

            val lock = Object()
            var winner: Socket? = null
            var aborted = false
            var lastError: IOException? = null
            val active = mutableListOf<Socket>()
            var started = 0
            var finished = 0

            dialScope?.register {
                val toClose = synchronized(lock) {
                    aborted = true
                    val list = active.toList()
                    active.clear()
                    lock.notifyAll()
                    list
                }
                toClose.forEach { runCatching { it.close() } }
            }

            fun startAttempt(index: Int, addr: InetAddress) {
                thread(name = "ssh-dial-$index", isDaemon = true) {
                    val rem = remainingMs()
                    if (rem <= 0 || dialScope?.isCancelled == true) {
                        synchronized(lock) {
                            if (lastError == null) lastError = java.net.SocketTimeoutException("connect timed out: $host:$port")
                            finished++
                            lock.notifyAll()
                        }
                        return@thread
                    }
                    val sock = try {
                        socketFactory()
                    } catch (e: IOException) {
                        synchronized(lock) {
                            lastError = e
                            finished++
                            lock.notifyAll()
                        }
                        return@thread
                    }
                    val skipBeforeConnect = synchronized(lock) {
                        if (aborted || winner != null || dialScope?.isCancelled == true) {
                            finished++
                            lock.notifyAll()
                            true
                        } else {
                            active += sock
                            false
                        }
                    }
                    if (skipBeforeConnect) {
                        runCatching { sock.close() }
                        return@thread
                    }
                    try {
                        connectSocket(sock, InetSocketAddress(addr, port), rem.toInt())
                        var elected = false
                        var toClose: List<Socket> = emptyList()
                        synchronized(lock) {
                            active.remove(sock)
                            if (!aborted && winner == null && dialScope?.isCancelled != true && remainingMs() > 0) {
                                winner = sock
                                elected = true
                                toClose = active.toList()
                                active.clear()
                            }
                            finished++
                            if (!elected) lock.notifyAll()
                        }
                        if (elected) {
                            toClose.forEach { runCatching { it.close() } }
                            onWinnerElected?.invoke()
                            synchronized(lock) { lock.notifyAll() }
                        } else {
                            runCatching { sock.close() }
                        }
                    } catch (e: IOException) {
                        runCatching { sock.close() }
                        synchronized(lock) {
                            active.remove(sock)
                            lastError = e
                            finished++
                            lock.notifyAll()
                        }
                    } catch (t: Throwable) {
                        runCatching { sock.close() }
                        synchronized(lock) {
                            active.remove(sock)
                            if (lastError == null) lastError = IOException(t)
                            finished++
                            lock.notifyAll()
                        }
                    }
                }
            }

            var interrupted = false
            started = 1
            startAttempt(0, ordered[0])

            while (started < ordered.size && !interrupted) {
                val staggerEnd = clockNanos() + TimeUnit.MILLISECONDS.toNanos(staggerMs.coerceAtLeast(1))
                val nextIndex = synchronized(lock) {
                    while (!aborted && winner == null && finished < started) {
                        if (isAborted()) {
                            interrupted = true
                            aborted = true
                            break
                        }
                        val remDeadline = remainingMs()
                        val remStagger = TimeUnit.NANOSECONDS.toMillis(staggerEnd - clockNanos())
                        val waitMs = minOf(remDeadline, remStagger)
                        if (waitMs <= 0) break
                        try {
                            lock.wait(waitMs)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            interrupted = true
                            aborted = true
                            break
                        }
                    }
                    // Свежая проверка отмены перед запуском fallback даже после быстрого падения предыдущей попытки
                    if (isAborted()) {
                        interrupted = true
                        aborted = true
                    }
                    if (interrupted || aborted || winner != null || remainingMs() <= 0) -1 else started++
                }
                if (nextIndex < 0) break
                startAttempt(nextIndex, ordered[nextIndex])
            }

            val won: Socket?
            val toClose: List<Socket>
            val err: IOException?
            synchronized(lock) {
                while (!interrupted && !aborted && winner == null && finished < started) {
                    if (isAborted()) {
                        interrupted = true
                        aborted = true
                        break
                    }
                    val rem = remainingMs()
                    if (rem <= 0) break
                    try {
                        lock.wait(rem)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        interrupted = true
                        aborted = true
                        break
                    }
                }
                if (isAborted()) interrupted = true
                val expiredNow = remainingMs() <= 0
                aborted = true
                val closing = mutableListOf<Socket>()
                closing += active
                active.clear()
                if (interrupted || expiredNow) {
                    winner?.let { closing += it }
                    winner = null
                    won = null
                } else {
                    won = winner
                }
                toClose = closing
                err = lastError
            }
            toClose.forEach { runCatching { it.close() } }
            if (interrupted) {
                throw java.io.InterruptedIOException("connect interrupted: $host:$port")
            }
            if (won != null) return finishHandOff(won)
            if (remainingMs() <= 0) throw java.net.SocketTimeoutException("connect timed out: $host:$port")
            throw err ?: java.net.SocketTimeoutException("connect timed out: $host:$port")
        }

        /**
         * Одноразовая команда с единым монотонным дедлайном [timeoutMs] на open, exec, параллельный дренаж stdout/stderr и exit.
         * Решает исход один раз и отпускает вызывающего до асинхронного `close()`, чтобы зависший `Session.close()` не
         * срывал таймаут; проверяет дедлайн на переходе `open -> exec` и при приёме ответа; переполнение stdout отклоняется полностью.
         */
        internal fun runBoundedUpgrade(
            open: () -> UpgradeChannel,
            wireCommand: String,
            timeoutMs: Long,
            maxStdoutBytes: Int = MAX_UPGRADE_STDOUT_BYTES,
            clockNanos: () -> Long = System::nanoTime,
        ): Remote.KeyUpgrade {
            val budgetMs = timeoutMs.coerceAtLeast(1)
            val deadlineNanos = clockNanos() + TimeUnit.MILLISECONDS.toNanos(budgetMs)
            val lock = Any()
            var settled = false
            var outcome: Remote.KeyUpgrade? = null
            var channel: UpgradeChannel? = null
            var closeScheduled = false
            val done = CountDownLatch(1)

            fun expired(): Boolean = clockNanos() >= deadlineNanos
            fun remainingMs(): Long = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - clockNanos())

            fun scheduleCloseAsync(ch: UpgradeChannel?) {
                if (ch == null) return
                val mine = synchronized(lock) {
                    if (closeScheduled) false else { closeScheduled = true; true }
                }
                if (mine) thread(name = "ssh-upgrade-close", isDaemon = true) { runCatching { ch.close() } }
            }

            fun settle(value: Remote.KeyUpgrade, checkDeadline: Boolean = false): Boolean {
                val chToClose: UpgradeChannel?
                synchronized(lock) {
                    if (settled) return false
                    settled = true
                    outcome = if (checkDeadline && expired()) Remote.KeyUpgrade.INDETERMINATE else value
                    chToClose = channel
                }
                done.countDown()
                scheduleCloseAsync(chToClose)
                return true
            }

            val worker = thread(name = "ssh-upgrade-cmd", isDaemon = true) {
                var opened: UpgradeChannel? = null
                try {
                    if (expired()) {
                        settle(Remote.KeyUpgrade.INDETERMINATE)
                        return@thread
                    }
                    val ch = open()
                    opened = ch
                    // Ограждаем переход open -> exec от просрочки и таймаута: после дедлайна exec не отправляется
                    val abandoned = synchronized(lock) {
                        channel = ch
                        settled || expired()
                    }
                    if (abandoned) {
                        settle(Remote.KeyUpgrade.INDETERMINATE)
                        scheduleCloseAsync(ch)
                        return@thread
                    }
                    ch.execCommand(wireCommand)
                    ch.stdin.close()
                    // stderr читаем параллельно: заполненный буфер stderr иначе запрёт окно SSH-канала и подвесит stdout
                    val stderrDrainer = thread(name = "ssh-upgrade-err", isDaemon = true) {
                        runCatching {
                            val errBuf = ByteArray(1024)
                            while (!synchronized(lock) { settled } && ch.stderr.read(errBuf) >= 0) { /* discard */ }
                        }
                    }
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(1024)
                    var overflow = false
                    while (!synchronized(lock) { settled } && !expired()) {
                        val n = ch.stdout.read(buf)
                        if (n < 0) break
                        if (out.size() + n > maxStdoutBytes) {
                            overflow = true
                            break
                        }
                        out.write(buf, 0, n)
                    }
                    if (synchronized(lock) { settled }) return@thread
                    if (expired()) {
                        settle(Remote.KeyUpgrade.INDETERMINATE)
                        return@thread
                    }
                    if (overflow) {
                        settle(Remote.KeyUpgrade.FAILED, checkDeadline = true)
                        return@thread
                    }
                    val leftForErr = remainingMs()
                    if (leftForErr > 0) stderrDrainer.join(leftForErr.coerceAtMost(250))
                    val waitMs = remainingMs()
                    if (waitMs <= 0) {
                        settle(Remote.KeyUpgrade.INDETERMINATE)
                        return@thread
                    }
                    ch.waitForExit(waitMs)
                    if (synchronized(lock) { settled }) return@thread
                    val status = ch.exitStatus
                    val result = if (status == null) Remote.KeyUpgrade.INDETERMINATE
                        else Remote.parseKeyUpgrade(status, out.toString(Charsets.UTF_8.name()))
                    // Дедлайн проверяем атомарно под settlement-замком уже после чтения exitStatus и разбора stdout
                    settle(result, checkDeadline = true)
                } catch (_: Exception) {
                    settle(Remote.KeyUpgrade.INDETERMINATE)
                } finally {
                    scheduleCloseAsync(opened ?: synchronized(lock) { channel })
                    onUpgradeWorkerExit?.invoke()
                }
            }

            val callerWaitMs = remainingMs()
            if (callerWaitMs <= 0 || !done.await(callerWaitMs, TimeUnit.MILLISECONDS)) {
                settle(Remote.KeyUpgrade.INDETERMINATE)
                worker.interrupt()
            }
            return synchronized(lock) { outcome } ?: Remote.KeyUpgrade.INDETERMINATE
        }

        internal fun openSshPublicKeyLine(key: PublicKey): String? = runCatching {
            val blob = ECDSASHA2NISTP256Verify.get().encodePublicKey(key)
            "ecdsa-sha2-nistp256 " + Base64.getEncoder().encodeToString(blob)
        }.getOrNull()

        fun open(host: String, port: Int, user: String, check: HostCheck, auth: Auth): HostConnection =
            open(host, port, user, check, auth, CONNECT_TIMEOUT_MS)

        internal fun open(
            host: String,
            port: Int,
            user: String,
            check: HostCheck,
            auth: Auth,
            connectTimeoutMs: Int,
            clockNanos: () -> Long = System::nanoTime,
        ): HostConnection {
            val scope = currentDialScope.get()
            if (scope?.isCancelled == true) throw java.io.InterruptedIOException("connect cancelled: $host:$port")
            val conn = Connection(host, port)
            var transportSocket: Socket? = null
            // Общий монотонный дедлайн на TCP + чтение SSH-баннера + KEX: таймер sshlib стартует до ProxyData,
            // поэтому ограничиваем сокет (soTimeout) остатком этого же дедлайна, проверяем его после KEX до userauth
            // и регистрируем аварийный сброс в DialScope ещё до userauth (sshlib authenticateWithPublicKey игнорирует interrupt).
            val deadlineNanos = clockNanos() + TimeUnit.MILLISECONDS.toNanos(connectTimeoutMs.coerceAtLeast(1).toLong())
            conn.setProxyData { h, p, timeout ->
                openTransportSocket(h, p, timeout, clockNanos = clockNanos, deadlineNanosOverride = deadlineNanos, dialScope = scope).also { sock ->
                    transportSocket = sock
                    scope?.register {
                        thread(name = "ssh-dial-abort", isDaemon = true) {
                            runCatching { sock.close() }
                            runCatching { conn.close() }
                        }
                    }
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
                }, connectTimeoutMs, connectTimeoutMs)
            } catch (e: IOException) {
                runCatching { transportSocket?.close() }
                conn.close()
                // при сопряжении чужой ключ чаще всего значит, что по адресу ответил другой ssh-сервер (iOS #1423)
                mismatch?.let {
                    throw HostKeyMismatch(if (check is HostCheck.Fingerprints) UiText.of(R.string.pair_other_server, host, port.toString(), it)
                        else UiText.of(R.string.host_key_mismatch, it), presentedPrint)
                }
                throw e
            }
            // После завершения KEX проверяем общий монотонный дедлайн до старта userauth
            if (clockNanos() >= deadlineNanos) {
                runCatching { transportSocket?.close() }
                conn.close()
                throw java.net.SocketTimeoutException("connect timed out after kex: $host:$port")
            }
            // Снимаем connect soTimeout, чтобы простаящая SSH-сессия и ожидание PIN не рвались
            runCatching { transportSocket?.soTimeout = 0 }
            if (scope?.isCancelled == true) {
                runCatching { transportSocket?.close() }
                conn.close()
                throw java.io.InterruptedIOException("connect cancelled before userauth: $host:$port")
            }
            val scopedAuth = if (scope != null && auth is Auth.Signer) {
                // Ограждаем локальное подписание (PIN/биометрия или тестовый signer): отмена DialScope будит
                // локальное ожидание этого входа и не отдаёт позднюю подпись в sshlib.
                val delegate = auth.proxy
                Auth.Signer(object : SignatureProxy(delegate.publicKey) {
                    override fun sign(message: ByteArray, hashAlgorithm: String): ByteArray {
                        if (scope.isCancelled) throw java.io.InterruptedIOException("connect cancelled before sign")
                        val signingThread = Thread.currentThread()
                        val done = java.util.concurrent.atomic.AtomicBoolean(false)
                        scope.register { if (!done.get()) signingThread.interrupt() }
                        val sig = try {
                            delegate.sign(message, hashAlgorithm)
                        } finally {
                            done.set(true)
                            if (scope.isCancelled) Thread.interrupted() // сбрасываем локальный interrupt перед выходом
                        }
                        if (scope.isCancelled) throw java.io.InterruptedIOException("connect cancelled after sign")
                        return sig
                    }
                })
            } else auth
            val ok = try {
                when (scopedAuth) {
                    is Auth.Signer -> conn.authenticateWithPublicKey(user, scopedAuth.proxy)
                    is Auth.Key -> conn.authenticateWithPublicKey(user, scopedAuth.keyPair)
                }
            } catch (e: Exception) {
                runCatching { transportSocket?.close() }
                conn.close()
                if (scope?.isCancelled == true) throw java.io.InterruptedIOException("connect cancelled during userauth: $host:$port")
                // sshlib заворачивает ошибку подписи: без подтверждения личности — его текст, а не «auth failed»
                generateSequence<Throwable>(e) { it.cause }.filterIsInstance<PresenceNeeded>().firstOrNull()?.let { throw it }
                throw e
            }
            if (scope?.isCancelled == true) {
                runCatching { transportSocket?.close() }
                conn.close()
                throw java.io.InterruptedIOException("connect cancelled after userauth: $host:$port")
            }
            if (!ok) { runCatching { transportSocket?.close() }; conn.close(); throw KeyRefused() }
            val keyLine = openSshPublicKeyLine(when (auth) {
                is Auth.Signer -> auth.proxy.publicKey
                is Auth.Key -> auth.keyPair.public
            })
            return HostConnection(conn, presented, keyLine, transportSocket)
        }
    }

    /**
     * Область отмены для одного входа SSH (DNS → TCP → KEX → userauth): позволяет владельцу страницы
     * прервать зависший вход до возврата [HostConnection], закрыв сокет мимо монитора sshlib.
     */
    internal class DialScope {
        private val lock = Any()
        @Volatile private var cancelled = false
        private val aborts = mutableListOf<() -> Unit>()

        val isCancelled: Boolean get() = cancelled

        fun register(abort: () -> Unit) {
            val runNow = synchronized(lock) {
                if (cancelled) true else { aborts += abort; false }
            }
            if (runNow) runCatching { abort() }
        }

        fun cancel() {
            val toRun = synchronized(lock) {
                if (cancelled) emptyList() else {
                    cancelled = true
                    aborts.toList().also { aborts.clear() }
                }
            }
            toRun.forEach { runCatching { it() } }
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
    fun open(command: String, pty: Pty? = null, beforeExec: () -> Boolean = { true }): Session {
        val s = conn.openSession()
        if (!beforeExec()) {
            // Закрываем устаревший канал вне замка вызывающего, не отправляя EXEC на мак
            thread(name = "ssh-abandoned-session-close", isDaemon = true) { runCatching { s.close() } }
            throw IOException("channel open retired before exec")
        }
        try {
            if (pty != null) s.requestPTY("xterm-256color", pty.cols, pty.rows, 0, 0, null)
            s.execCommand(wire(command))
            return s
        } catch (e: Throwable) {
            thread(name = "ssh-failed-session-close", isDaemon = true) { runCatching { s.close() } }
            throw e
        }
    }

    data class Pty(val cols: Int, val rows: Int)

    /**
     * sshlib кодирует команду exec в ISO-8859-1, и кириллица в имени сессии или папки доходила до мака вопросами.
     * Отдаём ей байты UTF-8 по одному на символ: ISO-8859-1 переводит их обратно без потерь.
     */
    private fun wire(command: String) = String(command.toByteArray(Charsets.UTF_8), Charsets.ISO_8859_1)

    internal interface UpgradeChannel {
        fun execCommand(wireCommand: String)
        val stdin: java.io.OutputStream
        val stdout: java.io.InputStream
        val stderr: java.io.InputStream
        fun waitForExit(timeoutMs: Long)
        val exitStatus: Int?
        fun close()
    }

    /** Просит хост обновить опции ключа этого соединения (`agtermctl phone upgrade --key …`, HostLink.swift `upgradeKey`). */
    fun upgradeKey(timeoutMs: Long = 15_000): Remote.KeyUpgrade {
        val keyLine = publicKeyLine ?: return Remote.KeyUpgrade.FAILED
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(1))
        return runBoundedUpgrade(
            open = {
                val s = withOpenGate(isAlive = { true }, registerWake = null, deadlineNanos = deadlineNanos) {
                    conn.openSession()
                }
                object : UpgradeChannel {
                    override fun execCommand(wireCommand: String) = s.execCommand(wireCommand)
                    override val stdin = s.stdin
                    override val stdout = s.stdout
                    override val stderr = s.stderr
                    override fun waitForExit(timeoutMs: Long) { s.waitForCondition(ChannelCondition.EXIT_STATUS, timeoutMs) }
                    override val exitStatus: Int? get() = s.exitStatus
                    override fun close() = s.close()
                }
            },
            wireCommand = wire(Remote.phoneUpgrade(keyLine)),
            timeoutMs = timeoutMs,
        )
    }

    /** Внутренний сигнал: прежний владелец `openGate` уже закрыт, но его SSH OPEN не ответил — новый запрос должен взять свежий линк. */
    internal class RetiredOpenBlockingLink : IOException("retired page open still wedged")

    private val openGate = Object()
    private var openBusy = false
    private var openHolderAlive: (() -> Boolean)? = null
    private var activeTunnels = 0
    private var drainWhenIdle = false
    /** Тестовый хук перед `f.close()` туннеля (проверка, что зависший CHANNEL_CLOSE не мешает утилизации линка). */
    @Volatile internal var onBeforeTunnelClose: (() -> Unit)? = null

    /** Уведомляет ожидающих на `openGate` (например, когда отозван держатель или ожидающий OPEN). */
    private fun notifyOpenGate() = synchronized(openGate) { openGate.notifyAll() }

    /** Помечает отцеплённый линк на закрытие сразу после завершения последнего полезного туннеля. */
    fun retireWhenIdle() {
        val closeNow = synchronized(openGate) {
            drainWhenIdle = true
            activeTunnels == 0
        }
        if (closeNow) thread(name = "ssh-link-reclaim", isDaemon = true) { runCatching { close() } }
    }

    private inline fun <T> withOpenGate(
        noinline isAlive: () -> Boolean,
        noinline registerWake: ((() -> Unit) -> (() -> Unit))?,
        deadlineNanos: Long? = null,
        block: () -> T,
    ): T {
        // Единый шлюз для `openSession` (upgradeKey) и `createLocalStreamForwarder` (tunnel): оба держат один и тот же
        // монитор Connection в sshlib 2.2.53. Здесь ожидающая страница будится при закрытии, проверяет isAlive()
        // уже после ожидания чужого OPEN и не зависает навечно за уже отозванным безответным OPEN.
        val wake = { notifyOpenGate() }
        val unregisterWaiter = registerWake?.invoke(wake)
        try {
            synchronized(openGate) {
                while (openBusy && !closed && isAlive()) {
                    if (openHolderAlive?.invoke() == false) throw RetiredOpenBlockingLink()
                    val waitMs = if (deadlineNanos != null) {
                        val rem = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
                        if (rem <= 0) throw java.net.SocketTimeoutException("open gate timeout")
                        rem.coerceAtMost(250)
                    } else 250L
                    try {
                        openGate.wait(waitMs)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw IOException("open gate interrupted")
                    }
                }
                if (closed || !isAlive()) throw IOException("page closed")
                openBusy = true
                openHolderAlive = isAlive
            }
        } finally {
            unregisterWaiter?.invoke()
        }
        // Пока мы держим openBusy в sshlib, наша собственная отмена должна сразу разбудить других ожидающих
        val unregisterHolder = registerWake?.invoke(wake)
        return try {
            block()
        } finally {
            unregisterHolder?.invoke()
            synchronized(openGate) {
                openBusy = false
                openHolderAlive = null
                openGate.notifyAll()
            }
        }
    }

    /** Канал `direct-tcpip` к [host]:[port] на стороне мака (проброс dev-сервера, 04 §6). */
    fun tunnel(
        host: String,
        port: Int,
        isAlive: () -> Boolean = { true },
        registerWake: ((() -> Unit) -> (() -> Unit))? = null,
    ): PhoneForward.Tunnel = withOpenGate(isAlive = isAlive, registerWake = registerWake) {
        val f = try {
            conn.createLocalStreamForwarder(host, port)
        } catch (e: IOException) {
            if (isForwardProhibited(e)) throw ForwardProhibited(e)
            throw e
        }
        synchronized(openGate) { activeTunnels++ }
        val closedOnce = java.util.concurrent.atomic.AtomicBoolean(false)
        object : PhoneForward.Tunnel {
            override val input = f.inputStream
            override val output = f.outputStream
            override fun close() {
                if (!closedOnce.compareAndSet(false, true)) return
                // Сначала логически освобождаем туннель, затем закрываем канал/транспорт: зависший CHANNEL_CLOSE
                // не может удержать отцеплённый линк и его безответный OPEN-поток.
                val closeLink = synchronized(openGate) {
                    activeTunnels = (activeTunnels - 1).coerceAtLeast(0)
                    drainWhenIdle && activeTunnels == 0
                }
                if (closeLink) {
                    thread(name = "ssh-link-reclaim", isDaemon = true) { runCatching { this@HostConnection.close() } }
                }
                runCatching { onBeforeTunnelClose?.invoke() }
                runCatching { f.close() }
            }
        }
    }

    override fun close() {
        closed = true
        notifyOpenGate()
        // Обрываем транспортный сокет до `conn.close()`, чтобы разбудить `waitUntilChannelOpen` мимо монитора `Connection`
        runCatching { transportSocket?.close() }
        runCatching { conn.close() }
    }
}
