package dev.agdroid.ssh

import dev.agdroid.core.UiText
import dev.agdroid.R
import com.termux.terminal.RemotePty
import com.trilead.ssh2.ChannelCondition
import com.trilead.ssh2.Session
import dev.agdroid.core.CatalogPane
import dev.agdroid.core.LeadTracker
import dev.agdroid.core.Remote
import dev.agdroid.core.ZmxLead
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.concurrent.thread

/**
 * Терминал одной панели zmx по ssh (docs/protocol/01 §3): attach с захватом лидерства, отчёты о роли,
 * переподключение после обрыва с возвратом лидерства, Ctrl+L агенту после смены размера.
 * Аренда `question presence` (docs/protocol/02 §3.4, §4 п.1): до attach и каждые 10 с, снимается при уходе.
 * Пока мак её не подтвердил, ввод не уходит: иначе Esc попал бы агенту, чей вопрос мак держит для списка.
 * Для эмулятора это [RemotePty]; состояние для экрана — [state].
 */
class PaneController(
    private val connect: () -> HostConnection,
    private val pane: CatalogPane,
    private val agent: Boolean,
    private val openDeadlineMs: Long = 10_000,
    private val redrawDelayMs: Long = 800,
    private val presenceEveryMs: Long = 10_000,
    private val backoffMs: (Int) -> Long = { n -> (1000L shl (n - 1).coerceIn(0, 5)).coerceAtMost(30_000) },
    /** «Сохранять размер мака» (iOS `keepsHostSize`): читается перед каждым attach. */
    private val keepHostSize: () -> Boolean = { false },
) : RemotePty {

    sealed interface Phase {
        data object Opening : Phase
        /** Телефон ведёт: ввод и размер наши. */
        data object Live : Phase
        /** Ведёт мак (или другой клиент): смотрим, ввод не уходит. */
        data object TakenBack : Phase
        data class Reconnecting(val reason: UiText) : Phase
        data class Gone(val reason: UiText) : Phase
        /** [stop] != null — остановка по авторизации/ключу/присутствию; [CatalogStream.StopReason.HOST_KEY_CHANGED] повторить нельзя. */
        data class Failed(val reason: UiText, val stop: CatalogStream.StopReason? = null) : Phase
        /** Размер панели на хосте не прочитался: ждём «Повторить» или «Открыть по размеру телефона»; захват не сделан. */
        data object SizeUnread : Phase
    }

    private val _state = MutableStateFlow<Phase>(Phase.Opening)
    val state: StateFlow<Phase> = _state

    private val lock = Object()
    @Volatile private var conn: HostConnection? = null
    @Volatile private var session: Session? = null
    @Volatile private var tracker: LeadTracker? = null
    @Volatile private var closing = false
    @Volatile private var authStopped = false
    @Volatile private var cols = 80
    @Volatile private var rows = 24
    private var sink: RemotePty.Sink? = null
    private var attachSerial = 0
    /** Поколение цикла запуска/повтора: старые потоки продления аренды, ответы и соединения не пересекаются с новым Retry. */
    private var retryGen = 0L
    private var acceptedLeadGen = -1L
    private var currentRole: ZmxLead.Role? = null
    private val viewer = java.util.UUID.randomUUID().toString()
    @Volatile var presenceOk = false
        private set
    /** Сетка хоста, которую держит терминал; null — терминал по размеру телефона. */
    @Volatile private var fixed: Pair<Int, Int>? = null
    @Volatile private var phoneSize = false
    @Volatile private var pending: Pair<Boolean, String?>? = null

    private fun startLoop(myRetryGen: Long) {
        thread(name = "pane-open-$myRetryGen") {
            renewPresence(myRetryGen) // сначала аренда, потом attach
            if (!closing && !authStopped && synchronized(lock) { myRetryGen == retryGen }) {
                thread(name = "pane-presence-$myRetryGen", isDaemon = true) {
                    while (!closing && !authStopped && synchronized(lock) { myRetryGen == retryGen }) {
                        val waitMs = if (presenceOk) presenceEveryMs else minOf(2000, presenceEveryMs)
                        synchronized(lock) {
                            val deadline = System.nanoTime() + waitMs * 1_000_000L
                            while (!closing && !authStopped && myRetryGen == retryGen) {
                                val left = (deadline - System.nanoTime()) / 1_000_000L
                                if (left <= 0) break
                                try { lock.wait(left) } catch (_: InterruptedException) { return@thread }
                            }
                        }
                        if (!closing && !authStopped && synchronized(lock) { myRetryGen == retryGen }) renewPresence(myRetryGen)
                    }
                }
                attach(myRetryGen, claim = true, reclaim = null, failures = 0)
            }
        }
    }

    override fun start(columns: Int, rows: Int, sink: RemotePty.Sink) {
        cols = columns; this.rows = rows; this.sink = sink
        val myRetryGen = synchronized(lock) { ++retryGen }
        startLoop(myRetryGen)
    }

    private fun isCurrentLead(
        expectedRetryGen: Long,
        expectedSerial: Int,
        expectedSession: Session?,
        expectedLeadGen: Long,
    ): Boolean = synchronized(lock) {
        !closing && !authStopped &&
            retryGen == expectedRetryGen &&
            attachSerial == expectedSerial &&
            session === expectedSession &&
            currentRole == ZmxLead.Role.LEADER &&
            acceptedLeadGen == expectedLeadGen &&
            _state.value == Phase.Live
    }

    /** Отчёт о роли из эмулятора (OSC 2 `zmx-role;…` без префикса). */
    fun onRoleReport(text: String) {
        if (closing || authStopped) return
        val report = ZmxLead.parse(text) ?: return
        val (role, identity, transport) = synchronized(lock) {
            if (closing || authStopped) return
            val t = tracker ?: return
            val r = t.accept(report) ?: return
            currentRole = r
            acceptedLeadGen = report.generation
            lock.notifyAll()
            Triple(r, Triple(retryGen, attachSerial, report.generation), conn to session)
        }
        val (acceptedRetryGen, acceptedSerial, acceptedGen) = identity
        val (acceptedConn, acceptedSession) = transport
        when (role) {
            ZmxLead.Role.LEADER -> {
                val stillLeader = synchronized(lock) {
                    if (!closing && !authStopped && retryGen == acceptedRetryGen &&
                        attachSerial == acceptedSerial && session === acceptedSession &&
                        currentRole == ZmxLead.Role.LEADER && acceptedLeadGen == acceptedGen) {
                        _state.value = Phase.Live
                        true
                    } else false
                }
                if (!stillLeader) return
                thread(name = "pane-redraw-$acceptedRetryGen-$acceptedSerial-$acceptedGen", isDaemon = true) {
                    synchronized(lock) {
                        val deadline = System.nanoTime() + redrawDelayMs * 1_000_000L
                        while (!closing && !authStopped && retryGen == acceptedRetryGen &&
                            attachSerial == acceptedSerial && session === acceptedSession &&
                            currentRole == ZmxLead.Role.LEADER && acceptedLeadGen == acceptedGen &&
                            _state.value == Phase.Live) {
                            val left = (deadline - System.nanoTime()) / 1_000_000L
                            if (left <= 0) break
                            try { lock.wait(left) } catch (_: InterruptedException) { return@thread }
                        }
                    }
                    if (!isCurrentLead(acceptedRetryGen, acceptedSerial, acceptedSession, acceptedGen)) return@thread
                    if (!agentNow(acceptedConn)) return@thread
                    if (!isCurrentLead(acceptedRetryGen, acceptedSerial, acceptedSession, acceptedGen)) return@thread
                    onRedraw?.invoke { isCurrentLead(acceptedRetryGen, acceptedSerial, acceptedSession, acceptedGen) }
                    writeRaw(byteArrayOf(0x0c), acceptedRetryGen, acceptedSerial, acceptedSession, acceptedGen)
                }
            }
            else -> synchronized(lock) {
                if (!closing && !authStopped && retryGen == acceptedRetryGen &&
                    attachSerial == acceptedSerial && session === acceptedSession &&
                    acceptedLeadGen == acceptedGen) {
                    _state.value = Phase.TakenBack
                }
            }
        }
    }

    /** «Забрать»: новый attach с захватом. */
    fun takeBack() {
        if (closing || authStopped) return
        val old = session
        val myRetryGen = synchronized(lock) { retryGen }
        thread(name = "pane-take") {
            if (closing || authStopped || synchronized(lock) { myRetryGen != retryGen }) return@thread
            synchronized(lock) {
                attachSerial++
                currentRole = null
                acceptedLeadGen = -1L
                lock.notifyAll()
            }
            runCatching { old?.close() }
            attach(myRetryGen, claim = true, reclaim = null, failures = 0)
        }
    }

    /** Ввод, ушедший маку: поток презентации говорит маку, что метку, может быть, пора снять. */
    @Volatile var onTyped: ((ByteArray) -> Unit)? = null

    /**
     * Перед Ctrl+L агенту: он может напечатать весь разговор заново. Не из главного потока.
     * Предикат проверяет актуальность именно того attach, поколения лидерства и фазы Live.
     */
    @Volatile var onRedraw: ((stillCurrent: () -> Boolean) -> Unit)? = null

    override fun write(data: ByteArray, offset: Int, count: Int) {
        if (_state.value != Phase.Live) return // ввод не-лидера демон всё равно выбросит
        if (!presenceOk) return
        val bytes = data.copyOfRange(offset, offset + count)
        writeRaw(bytes)
        onTyped?.invoke(bytes)
    }

    /** Тестовый барьер прямо после захвата монитора сессии и получения stdin перед записью Ctrl+L. */
    @Volatile internal var onBeforeRedrawWrite: (() -> Unit)? = null

    /** Сеть только не из главного потока (Android запрещает): ввод идёт через свою очередь. */
    private val writer = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "pane-writer").apply { isDaemon = true } }

    private fun writeRaw(
        bytes: ByteArray,
        expectedRetryGen: Long? = null,
        expectedSerial: Int? = null,
        expectedSession: Session? = null,
        expectedLeadGen: Long? = null,
    ) {
        val s = expectedSession ?: session ?: return
        writer.execute {
            if (expectedRetryGen != null && expectedSerial != null && expectedLeadGen != null &&
                !isCurrentLead(expectedRetryGen, expectedSerial, s, expectedLeadGen)) return@execute
            runCatching {
                synchronized(s) {
                    val out = s.stdin
                    if (expectedLeadGen != null) onBeforeRedrawWrite?.invoke()
                    if (expectedRetryGen != null && expectedSerial != null && expectedLeadGen != null &&
                        !isCurrentLead(expectedRetryGen, expectedSerial, s, expectedLeadGen)) return@synchronized
                    out.write(bytes)
                    out.flush()
                }
            }.onFailure { System.err.println("agdroid: ввод не ушёл: $it") } // без android.util.Log: класс гоняется в JVM-тестах
        }
    }

    override fun resize(columns: Int, rows: Int) {
        // у панели в размере хоста размер вида на хост не уходит
        if (fixed != null) return
        cols = columns; this.rows = rows
        if (_state.value != Phase.Live) return
        val s = session ?: return
        writer.execute { runCatching { s.resizePTY(columns, rows, 0, 0) } }
    }

    /** Отпустить сессию: мак вернёт себе размер; агенту на маке — Ctrl+L, чтобы перерисовался. */
    override fun close() {
        val toAbort: List<HostConnection.DialAbort>
        val s: Session?
        val c: HostConnection?
        synchronized(lock) {
            if (closing) return
            closing = true
            toAbort = activeAborts.toList().also { activeAborts.clear() }
            s = session.also { session = null }
            c = conn.also { conn = null }
            lock.notifyAll()
        }
        thread(name = "pane-close", isDaemon = true) {
            toAbort.forEach { runCatching { it.abort() } }
            runCatching { s?.close() }
            if (c != null && pane.endpoint != null && agentNow(c)) {
                Thread.sleep(1500)
                runCatching { c.run(ZmxLead.typeCommand(pane), stdin = "\u000c", timeoutMs = 5000) }
            }
            // снять аренду и дождаться ответа до закрытия соединения (§4 п.4)
            runCatching { c?.questionPresence(pane.identity, viewer, close = true) }
            runCatching { c?.close() }
        }
    }

    /** Тестовый барьер перед фиксацией результата продления присутствия. */
    @Volatile internal var onBeforeCommitPresence: (() -> Unit)? = null

    /** Явный повтор после отказа ключа или подтверждения личности; при смене ключа хоста не делает ничего. */
    fun retryAuth() {
        val st = _state.value
        if (closing || st !is Phase.Failed || st.stop == null || st.stop == CatalogStream.StopReason.HOST_KEY_CHANGED) return
        val nextRetryGen = synchronized(lock) {
            if (closing || !authStopped) return
            authStopped = false
            presenceOk = false
            currentRole = null
            acceptedLeadGen = -1L
            attachSerial++
            (++retryGen).also { lock.notifyAll() }
        }
        _state.value = Phase.Opening
        startLoop(nextRetryGen)
    }

    /** Единая терминальная остановка по ошибке авторизации/ключа/присутствия: обрывает retry, renewal и роли. */
    private fun failAuth(myRetryGen: Long, e: Throwable) {
        val oldAborts: List<HostConnection.DialAbort>
        val oldSession: Session?
        val oldConn: HostConnection?
        synchronized(lock) {
            if (authStopped || closing || myRetryGen != retryGen) return
            authStopped = true
            presenceOk = false
            currentRole = null
            acceptedLeadGen = -1L
            attachSerial++
            tracker = null
            oldAborts = activeAborts.toList().also { activeAborts.clear() }
            oldSession = session.also { session = null }
            oldConn = conn.also { conn = null }
            lock.notifyAll()
        }
        oldAborts.forEach { runCatching { it.abort() } }
        runCatching { oldSession?.close() }
        runCatching { oldConn?.close() }
        val stop = when (e) {
            is HostKeyMismatch -> CatalogStream.StopReason.HOST_KEY_CHANGED
            is KeyRefused -> CatalogStream.StopReason.KEY_REFUSED
            is PresenceNeeded -> e.stopReason()
            else -> CatalogStream.StopReason.OTHER
        }
        val failed = Phase.Failed(UiText.from(e), stop = stop)
        // При повторяемом отказе (KEY_REFUSED / PRESENCE_NEEDED) не закрываем TerminalSession через sink.onExit,
        // иначе повторный attach по кнопке «Повторить» попадёт в уже закрытую очередь вывода.
        if (stop == CatalogStream.StopReason.HOST_KEY_CHANGED) finish(failed) else _state.value = failed
    }

    private fun renewPresence(myRetryGen: Long) {
        if (closing || authStopped || synchronized(lock) { myRetryGen != retryGen }) return
        // как iOS (QuestionPresence/PaneSession.acknowledged): ввод открыт, пока последний ответ мака держит метку
        val ok = try {
            connection(myRetryGen).questionPresence(pane.identity, viewer)
        } catch (e: Exception) {
            if (e.waitsForUser()) failAuth(myRetryGen, e)
            false
        }
        onBeforeCommitPresence?.invoke()
        synchronized(lock) {
            if (!closing && !authStopped && myRetryGen == retryGen) {
                presenceOk = ok
            }
        }
    }

    /** Агент в панели сейчас: подсказка из каталога или первая программа переднего плана на маке. */
    private fun agentNow(c: HostConnection?): Boolean {
        if (agent) return true
        c ?: return false
        val tree = runCatching { c.run(Remote.agtermctl("zmx tree --json"), timeoutMs = 5000).stdout }.getOrNull() ?: return false
        return ZmxLead.agentInForeground(tree, pane.daemon)
    }

    private val activeAborts = mutableSetOf<HostConnection.DialAbort>()

    private fun connection(myRetryGen: Long): HostConnection {
        val existing = synchronized(lock) {
            if (closing || authStopped || myRetryGen != retryGen) throw IllegalStateException("pane stopped")
            conn
        }
        if (existing != null && existing.isAlive()) return existing
        val abort = HostConnection.DialAbort()
        synchronized(lock) {
            if (closing || authStopped || myRetryGen != retryGen) throw IllegalStateException("pane stopped")
            activeAborts += abort
        }
        val fresh = try {
            HostConnection.withAbort(abort) { connect() }
        } finally {
            synchronized(lock) { activeAborts -= abort }
        }
        val (adopted, prev) = synchronized(lock) {
            if (closing || authStopped || myRetryGen != retryGen || abort.isAborted) {
                false to null
            } else {
                true to conn.also { conn = fresh }
            }
        }
        if (!adopted) {
            runCatching { fresh.close() }
            throw IllegalStateException("pane stopped")
        }
        if (prev != null && prev !== fresh) runCatching { prev.close() }
        return fresh
    }

    private fun attach(myRetryGen: Long, claim: Boolean, reclaim: String?, failures: Int) {
        if (closing || authStopped) return
        val serial = synchronized(lock) {
            if (closing || authStopped || myRetryGen != retryGen) return
            ++attachSerial
        }
        val nonce = ZmxLead.newNonce()
        val t = LeadTracker(nonce)
        synchronized(lock) {
            if (closing || authStopped || myRetryGen != retryGen || serial != attachSerial) return
            tracker = t
            currentRole = null
            acceptedLeadGen = -1L
        }
        if (_state.value !is Phase.Reconnecting) _state.value = Phase.Opening
        if (!grid(myRetryGen, claim, reclaim)) return
        if (closing || authStopped || synchronized(lock) { myRetryGen != retryGen }) return
        val s = try {
            connection(myRetryGen).open(ZmxLead.attachCommand(pane, nonce, claim, reclaim), HostConnection.Pty(cols, rows))
        } catch (e: Exception) {
            if (e.waitsForUser()) return failAuth(myRetryGen, e)
            if (closing || authStopped || synchronized(lock) { myRetryGen != retryGen }) return
            // attach даже не открылся: повторяем с теми же параметрами
            return retry(myRetryGen, UiText.from(e), claim, reclaim, failures)
        }
        val adopted = synchronized(lock) {
            if (closing || authStopped || myRetryGen != retryGen || serial != attachSerial) false
            else { session = s; true }
        }
        if (!adopted) { runCatching { s.close() }; return }
        // дедлайн открытия: без отчёта о роли за 10 с считаем, что не открылось
        thread(isDaemon = true) {
            Thread.sleep(openDeadlineMs)
            if (t.role == null && session === s && !closing && !authStopped && synchronized(lock) { myRetryGen == retryGen }) {
                _state.value = Phase.Failed(UiText.of(R.string.open_timeout))
                runCatching { s.close() }
            }
        }
        val tail = StringBuilder()
        try {
            val buf = ByteArray(16 * 1024)
            val input = s.stdout
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                sink?.onBytes(buf.copyOf(n), n)
                tail.append(String(buf, maxOf(0, n - 256), minOf(n, 256), Charsets.UTF_8))
                if (tail.length > 512) tail.delete(0, tail.length - 256)
            }
        } catch (_: Exception) {}
        s.waitForCondition(ChannelCondition.EXIT_STATUS, 1000)
        val exit = s.exitStatus
        runCatching { s.close() }
        if (closing) { sink?.onExit(0); return }
        if (authStopped || synchronized(lock) { myRetryGen != retryGen }) return
        if (serial != synchronized(lock) { attachSerial }) return // этот attach заменили («Забрать»)
        if (_state.value is Phase.Failed) return
        when {
            tail.contains("agterm: remote session is gone") -> finish(Phase.Gone(UiText.of(R.string.session_gone)))
            exit != null -> finish(Phase.Gone(if (exit == 0) UiText.of(R.string.session_ended) else UiText.of(R.string.session_ended_code, exit)))
            // переподключение не делает claim, только reclaim (docs §3.4)
            else -> retry(myRetryGen, UiText.of(R.string.link_dropped), claim = false, reclaim = t.reclaimAfterDrop(claim, reclaim), failures = failures)
        }
    }

    /**
     * Сетка этого attach (iOS PaneSession.startAttach): с «Сохранять размер мака» — размер панели на хосте, иначе
     * телефона. Не прочитался — [Phase.SizeUnread] с отложенным захватом, false.
     */
    private fun grid(myRetryGen: Long, claim: Boolean, reclaim: String?): Boolean {
        if (closing || authStopped || synchronized(lock) { myRetryGen != retryGen }) return false
        if (!keepHostSize() || phoneSize || pane.endpoint == null) {
            if (fixed != null) { fixed = null; sink?.onGrid(0, 0) }
            return true
        }
        val host = try {
            ZmxLead.screenGrid(connection(myRetryGen).run(ZmxLead.screenCommand(pane), timeoutMs = 5000).stdout)
        } catch (e: Exception) {
            if (e.waitsForUser()) {
                failAuth(myRetryGen, e)
                return false
            }
            null
        }
        if (closing || authStopped || synchronized(lock) { myRetryGen != retryGen }) return false
        if (host == null) {
            pending = claim to reclaim
            _state.value = Phase.SizeUnread
            return false
        }
        fixed = host
        cols = host.first; rows = host.second
        sink?.onGrid(host.first, host.second)
        return true
    }

    /** «Повторить»: снова прочитать размер, с тем же отложенным захватом. */
    fun retrySize() {
        if (closing || authStopped || _state.value != Phase.SizeUnread) return
        val myRetryGen = synchronized(lock) { retryGen }
        val (claim, reclaim) = pending ?: (true to null)
        pending = null
        _state.value = Phase.Opening
        thread(name = "pane-open") { attach(myRetryGen, claim = claim, reclaim = reclaim, failures = 0) }
    }

    /** «Открыть по размеру телефона» до конца этого открытия. */
    fun openAtPhoneSize() {
        if (closing || authStopped) return
        phoneSize = true
        retrySize()
    }

    private fun retry(myRetryGen: Long, reason: UiText, claim: Boolean, reclaim: String?, failures: Int) {
        if (closing || authStopped || synchronized(lock) { myRetryGen != retryGen }) return
        _state.value = Phase.Reconnecting(reason)
        val old = synchronized(lock) { if (myRetryGen == retryGen) conn.also { conn = null } else null }
        runCatching { old?.close() }
        val delayMs = backoffMs(failures + 1)
        synchronized(lock) {
            val deadline = System.nanoTime() + delayMs * 1_000_000L
            while (!closing && !authStopped && myRetryGen == retryGen) {
                val left = (deadline - System.nanoTime()) / 1_000_000L
                if (left <= 0) break
                try { lock.wait(left) } catch (_: InterruptedException) { break }
            }
        }
        if (closing || authStopped || synchronized(lock) { myRetryGen != retryGen }) return
        attach(myRetryGen, claim = claim, reclaim = reclaim, failures = failures + 1)
    }

    private fun finish(phase: Phase) {
        _state.value = phase
        sink?.onExit(0)
    }
}

fun HostConnection.isAlive(): Boolean = runCatching { run(Remote.agtermctl("version --json"), timeoutMs = 3000); true }.getOrDefault(false)
