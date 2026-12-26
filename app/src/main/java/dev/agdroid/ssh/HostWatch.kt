package dev.agdroid.ssh

import dev.agdroid.core.AlertRules
import dev.agdroid.core.MacAway
import dev.agdroid.core.SessionRow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Наблюдатель одного мака для уведомлений: поток каталога + [AlertRules] + проверка «мак свободен» каждые 5 с,
 * пока есть blocked-сессия без уведомления. Без Android: гоняется в JVM-тестах против подставного мака.
 */
class HostWatch(
    private val connect: () -> HostConnection,
    private val onAlert: (AlertRules.Alert) -> Unit,
    private val watching: () -> String? = { null },
    private val assumeAway: Boolean = false,
    private val awayEveryMs: Long = 5_000,
    private val clock: () -> Long = System::currentTimeMillis,
    rules: AlertRules = AlertRules(),
    private val acquire: () -> CatalogStream? = { CatalogStream(connect).also { it.start() } },
    private val release: (CatalogStream) -> Unit = { it.stop() },
    /**
     * Свежий каталог: id сессий, что всё ещё ждут. Уведомления остальных устарели — ответили, сессию или окно закрыли
     * (iOS `DeliveredAlerts`). Только по свежему: в неполном каталоге ждущей сессии может просто не быть.
     */
    private val onSettled: (Set<String>) -> Unit = {},
    /** Подключение для пробы «мак свободен» с ручкой отмены DNS/KEX/USERAUTH. */
    private val connectProbe: (AbortHandle) -> HostConnection = { connect() },
    /** Проверка актуального поколения хоста, чтобы проба не уходила до пересборки WatchService после Forget. */
    private val admitted: () -> Boolean = { true },
) {
    private val rules = rules
    var stream: CatalogStream? = null
        private set
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val stopped = AtomicBoolean(false)
    private val probeLock = Object()
    @Volatile private var items: List<SessionRow.Item> = emptyList()
    @Volatile private var away = false
    private var probeConn: HostConnection? = null
    private var probeAbort: AbortHandle? = null
    private var probeInFlight = 0

    fun start() {
        if (stopped.get()) return
        val stream = acquire() ?: return
        if (stopped.get()) {
            release(stream)
            return
        }
        this.stream = stream
        scope.launch {
            stream.state.collect { st ->
                if (stopped.get()) return@collect
                items = st.rows.filterIsInstance<SessionRow.Item>()
                evaluate()
                if (!stopped.get() && st.status == CatalogStream.Status.Live && st.fresh)
                    onSettled(items.filter { it.session.needsYou && it.snooze?.held != true }.map { it.session.id }.toSet())
            }
        }
        scope.launch {
            while (isActive && !stopped.get()) {
                delay(awayEveryMs)
                if (stopped.get()) break
                if (rules.needsAwayCheck) { away = probe(); evaluate() } else away = false // старое «свободен» не переносим на новый эпизод
            }
        }
    }

    /** Останавливает наблюдатель без блокировки Main: отзывает пробу (DNS/KEX/USERAUTH) и рвёт сокет в фоновом потоке. */
    fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        scope.cancel()
        val s = stream; stream = null
        s?.let(release)
        val (toClose, toAbort) = synchronized(probeLock) {
            val c = probeConn; probeConn = null
            val a = probeAbort; probeAbort = null
            c to a
        }
        toAbort?.abort()
        if (toClose != null) {
            thread(name = "watch-probe-close", isDaemon = true) { runCatching { toClose.close() } }
        }
    }

    /** Ждёт завершения текущей фоновой пробы «мак свободен» (для детерминированных тестов). */
    internal fun awaitProbeIdle(timeoutMs: Long = 5_000): Boolean {
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        synchronized(probeLock) {
            while (probeInFlight > 0) {
                val remMs = (deadline - System.nanoTime() + 999_999L) / 1_000_000L
                if (remMs <= 0L) return false
                try { probeLock.wait(remMs) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); return false }
            }
            return true
        }
    }

    private suspend fun evaluate() = mutex.withLock {
        if (stopped.get()) return@withLock
        rules.update(items, away || assumeAway, clock(), watching()).forEach {
            if (!stopped.get()) onAlert(it)
        }
    }

    private fun probe(): Boolean {
        if (stopped.get() || !admitted()) return false
        if (assumeAway) return true
        synchronized(probeLock) { probeInFlight++ }
        try {
            val existing = synchronized(probeLock) { probeConn }
            val c = if (existing != null && existing.isAlive { !stopped.get() && admitted() }) existing else {
                val attempt = AbortHandle()
                val registered = synchronized(probeLock) {
                    if (stopped.get() || !admitted()) false
                    else {
                        probeAbort = attempt
                        true
                    }
                }
                if (!registered) {
                    attempt.abort()
                    return false
                }
                val fresh = try {
                    runCatching { connectProbe(attempt) }.getOrNull()
                } finally {
                    synchronized(probeLock) { if (probeAbort === attempt) probeAbort = null }
                } ?: return false
                val adopted = synchronized(probeLock) {
                    if (stopped.get() || !admitted()) false
                    else {
                        val prev = probeConn
                        probeConn = fresh
                        if (prev != null && prev !== fresh) {
                            thread(name = "watch-probe-close", isDaemon = true) { runCatching { prev.close() } }
                        }
                        true
                    }
                }
                if (!adopted) {
                    runCatching { fresh.close() }
                    return false
                }
                fresh
            }
            if (stopped.get() || !admitted()) return false
            return runCatching {
                MacAway.parse(c.run(MacAway.probe, timeoutMs = 5000, admitted = { !stopped.get() && admitted() }).stdout) ?: false
            }.getOrElse {
                val toClose = synchronized(probeLock) { if (probeConn === c) { probeConn = null; c } else null }
                runCatching { (toClose ?: c).close() }
                false
            }
        } finally {
            synchronized(probeLock) {
                probeInFlight--
                probeLock.notifyAll()
            }
        }
    }
}
