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
    private val acquire: () -> CatalogStream = { CatalogStream(connect).also { it.start() } },
    private val release: (CatalogStream) -> Unit = { it.stop() },
    /**
     * Свежий каталог: id сессий, что всё ещё ждут. Уведомления остальных устарели — ответили, сессию или окно закрыли
     * (iOS `DeliveredAlerts`). Только по свежему: в неполном каталоге ждущей сессии может просто не быть.
     */
    private val onSettled: (Set<String>) -> Unit = {},
) {
    private val rules = rules
    var stream: CatalogStream? = null
        private set
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private var items: List<SessionRow.Item> = emptyList()
    private var server = false
    private var liveFresh = false
    private var away = false
    private var generation = 0L
    private var probeConn: HostConnection? = null
    /** Поколение каталога, в котором мак отказал ключу: до нового соединения не спрашиваем снова. */
    private var refusedIn = -1L

    fun start() {
        val stream = acquire().also { stream = it }
        scope.launch {
            stream.state.collect { take(it) }
        }
        scope.launch {
            while (isActive) {
                delay(awayEveryMs)
                val gen = mutex.withLock {
                    if (liveFresh && !server && rules.needsAwayCheck && refusedIn != generation) generation else { away = false; null }
                }
                if (gen != null) {
                    val free = probe { refusedIn = gen }
                    mutex.withLock {
                        if (gen == generation && liveFresh && !server) {
                            away = free
                            evaluateLocked()
                        }
                    }
                }
            }
        }
    }

    /**
     * После переподключения мак сначала присылает список окон, а сессии — по окну. Пока окно в пути, его сессии ждут как
     * ждали: иначе эпизод кончился бы, уведомление снялось, а тот же вопрос молчал бы 10 минут.
     */
    internal suspend fun take(st: CatalogStream.State) {
        val came = st.rows.filterIsInstance<SessionRow.Item>()
        val here = (st.windows.map { it.first.id } + st.refused.map { it.first.id }).toSet()
        val settled = mutex.withLock {
            val fresh = st.status == CatalogStream.Status.Live && st.fresh
            if (st.server != server || !fresh) {
                generation++
                away = false
            }
            server = st.server
            liveFresh = fresh
            items = if (st.loading) came + items.filter { it.window !in here } else came
            if (!server || liveFresh) evaluateLocked()
            if (fresh && !st.loading) items.filter { it.session.needsYou && it.snooze?.held != true }.map { it.session.id }.toSet() else null
        }
        if (settled != null) onSettled(settled)
    }

    fun stop() {
        scope.cancel()
        stream?.let(release); stream = null
        runCatching { probeConn?.close() }
    }

    // agterm-server без экрана: мак-проверка ioreg к нему не относится, а активность подключённого мака
    // протокол каталога не отдаёт, поэтому считаем хост свободным (открытая на телефоне сессия подавляется watching)
    private fun evaluateLocked() {
        rules.update(items, away || assumeAway || server, clock(), watching()).forEach(onAlert)
    }

    private fun probe(onRefused: () -> Unit): Boolean {
        if (assumeAway) return true
        return runCatching {
            val c = probeConn?.takeIf { it.isAlive() } ?: connect().also { probeConn = it }
            MacAway.parse(c.run(MacAway.probe, timeoutMs = 5000).stdout) ?: false
        }.getOrElse { if (it.waitsForUser) onRefused(); runCatching { probeConn?.close() }; probeConn = null; false }
    }
}
