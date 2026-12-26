package dev.agdroid.ssh

import com.termux.terminal.RemotePty
import com.trilead.ssh2.ChannelCondition
import com.trilead.ssh2.Session
import dev.agdroid.R
import dev.agdroid.core.Backoff
import dev.agdroid.core.CatalogPane
import dev.agdroid.core.LeadTracker
import dev.agdroid.core.Remote
import dev.agdroid.core.UiText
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
    private val backoffMs: (Int) -> Long = Backoff::delayMs,
    /** «Сохранять размер мака» (iOS `keepsHostSize`): читается перед каждым attach. */
    private val keepHostSize: () -> Boolean = { false },
    private val sleep: ((Long) -> Unit)? = null,
    private val preAttachTimeoutMs: Long = 5_000,
) : RemotePty {

    sealed interface Phase {
        data object Opening : Phase
        /** Телефон ведёт: ввод и размер наши. */
        data object Live : Phase
        /** Ведёт мак (или другой клиент): смотрим, ввод не уходит. */
        data object TakenBack : Phase
        data class Reconnecting(val reason: UiText) : Phase
        data class Gone(val reason: UiText) : Phase
        data class Failed(val reason: UiText) : Phase
        /** Размер панели на хосте не прочитался: ждём «Повторить» или «Открыть по размеру телефона»; захват не сделан. */
        data object SizeUnread : Phase
    }

    private val _state = MutableStateFlow<Phase>(Phase.Opening)
    val state: StateFlow<Phase> = _state

    private val lock = Object()
    private val wake = Object()
    @Volatile private var conn: HostConnection? = null
    @Volatile private var pendingLogin: HostConnection.CancelHandle? = null
    @Volatile private var session: Session? = null
    @Volatile private var tracker: LeadTracker? = null
    @Volatile private var closing = false
    @Volatile private var cols = 80
    @Volatile private var rows = 24
    private var sink: RemotePty.Sink? = null
    private data class RedrawTarget(val attempt: Long, val leadGen: Long, val session: Session, val conn: HostConnection?)

    private var attachSerial = 0
    private var attemptSeq = 0L
    private var activeAttempt = 0L
    /** Monotonic generation invalidated on attach/EOF/close/takeBack/role-transition/presence-change. */
    private var inputGen = 0L
    /** Monotonic generation invalidated on every accepted leadership transition and retirement. */
    private var leadGen = 0L
    private val viewer = java.util.UUID.randomUUID().toString()
    @Volatile var presenceOk = false
        private set
    /** Сетка хоста, которую держит терминал; null — терминал по размеру телефона. */
    @Volatile private var fixed: Pair<Int, Int>? = null
    @Volatile private var phoneSize = false
    @Volatile private var pending: Pair<Boolean, String?>? = null
    /** Test hooks for deterministic concurrency barriers (null in production). */
    @Volatile internal var onPresenceTick: (() -> Unit)? = null
    @Volatile internal var onOpenWatchdogChecked: (() -> Unit)? = null
    @Volatile internal var agentProbe: ((HostConnection?) -> Boolean)? = null
    @Volatile internal var onRedrawTaskDone: ((attempt: Long, leadGen: Long) -> Unit)? = null
    @Volatile internal var beforeWriterDequeue: (() -> Unit)? = null
    @Volatile internal var onWriterTaskDone: (() -> Unit)? = null

    override fun start(columns: Int, rows: Int, sink: RemotePty.Sink) {
        cols = columns; this.rows = rows; this.sink = sink
        thread(name = "pane-presence", isDaemon = true) {
            while (!closing) {
                val interval = if (presenceOk) presenceEveryMs else minOf(2000, presenceEveryMs)
                synchronized(wake) { if (!closing) runCatching { wake.wait(interval.coerceAtLeast(1)) } }
                if (closing) break
                onPresenceTick?.invoke()
                // Only renew on the attach loop's current live link; never dial or replace conn from here.
                val target = synchronized(lock) {
                    val c = conn
                    val attempt = activeAttempt
                    if (c != null && session != null && attempt > 0L) c to attempt else null
                } ?: continue
                renewPresenceOn(target.first, target.second)
            }
        }
        thread(name = "pane-open") {
            attachLoop(initialClaim = true, initialReclaim = null)
        }
    }

    /** Отчёт о роли из эмулятора (OSC 2 `zmx-role;…` без префикса). */
    fun onRoleReport(text: String) {
        val report = ZmxLead.parse(text) ?: return
        // Publish accepted role state inside the same lock as ownership validation so EOF/watchdog cannot race it.
        val redrawTarget = synchronized(lock) {
            val s = session
            if (closing || s == null || activeAttempt <= 0L) return
            val t = tracker ?: return
            val role = t.accept(report) ?: return
            ++inputGen
            when (role) {
                ZmxLead.Role.LEADER -> {
                    val lg = ++leadGen
                    _state.value = Phase.Live
                    RedrawTarget(activeAttempt, lg, s, conn)
                }
                else -> {
                    ++leadGen
                    _state.value = Phase.TakenBack
                    null
                }
            }
        }
        if (redrawTarget != null) {
            thread(isDaemon = true) {
                try {
                    Thread.sleep(redrawDelayMs)
                    val eligible: () -> Boolean = {
                        synchronized(lock) {
                            !closing && activeAttempt == redrawTarget.attempt && leadGen == redrawTarget.leadGen &&
                                session === redrawTarget.session && _state.value == Phase.Live
                        }
                    }
                    if (!eligible() || !agentNow(redrawTarget.conn)) return@thread
                    // Revalidate captured session, attempt, and accepted leadership generation AFTER the slow
                    // agentNow probe AND carry the eligibility predicate to Main so a posted hold.reprint() cannot
                    // run after retirement or a later leadership regain.
                    if (!eligible()) return@thread
                    onRedraw?.invoke(eligible)
                    writeRaw(
                        redrawTarget.session,
                        byteArrayOf(0x0c),
                        expectedAttempt = redrawTarget.attempt,
                        expectedLeadGen = redrawTarget.leadGen,
                        fireTyped = false,
                    )
                } finally {
                    onRedrawTaskDone?.invoke(redrawTarget.attempt, redrawTarget.leadGen)
                }
            }
        }
    }

    /** «Забрать»: новый attach с захватом. */
    fun takeBack() {
        val old = synchronized(lock) {
            attachSerial++
            activeAttempt = 0L
            ++inputGen
            ++leadGen
            tracker = null
            session.also { session = null }
        }
        synchronized(wake) { wake.notifyAll() }
        thread(name = "pane-take") {
            runCatching { old?.close() }
            attachLoop(initialClaim = true, initialReclaim = null)
        }
    }

    /** Ввод, ушедший маку: поток презентации говорит маку, что метку, может быть, пора снять. */
    @Volatile var onTyped: ((ByteArray) -> Unit)? = null

    sealed interface WriteOutcome {
        /** All bytes were written and flushed on [inputGen] while live and uncovered at [coverEpoch]. */
        data class Delivered(val inputGen: Long, val coverEpoch: Long) : WriteOutcome
        /** Rejected before writing any bytes (not live, retired, covered, invalidated, or empty after sanitization). */
        data object Discarded : WriteOutcome
        /** Failed during stdin write/flush: partial bytes may have reached the host (never auto-retry). */
        data object Uncertain : WriteOutcome
    }

    /** Перед Ctrl+L агенту: он может напечатать весь разговор заново. Не из главного потока; [eligible] проверяется на Main. */
    @Volatile var onRedraw: ((eligible: () -> Boolean) -> Unit)? = null

    /** Atomic cover snapshot supplier (ask or any visible non-hidden page + monotonic epoch). */
    @Volatile var coverage: () -> PresentStream.Coverage = { PresentStream.Coverage() }

    /** Test hook to inject a failing stdin stream (e.g. partial write followed by IOException). */
    @Volatile internal var stdinOverride: ((Session) -> java.io.OutputStream)? = null
    @Volatile internal var beforeWriteFinalLock: (() -> Unit)? = null
    @Volatile internal var beforeCoverInvalidateLock: (() -> Unit)? = null
    internal fun <T> withLockForTest(block: () -> T): T = synchronized(lock) { block() }

    /** Bumps [inputGen] so any queued user write or delayed Return admitted before cover/dismissal is discarded. */
    fun invalidateInput() {
        synchronized(lock) { ++inputGen }
    }

    /**
     * Epoch-scoped cover invalidation: samples [coverage] INSIDE [lock] so a delayed callback waiting on [lock]
     * sees uncover/replacement atomically and never invalidates a fresh Send admitted after the cover closed.
     */
    fun invalidateInputForCover(enteredEpoch: Long) {
        beforeCoverInvalidateLock?.invoke()
        synchronized(lock) {
            val cur = coverage()
            if (cur.covered && cur.epoch == enteredEpoch) {
                ++inputGen
            }
        }
    }

    /**
     * Enqueues user bytes bound to the current live leader attempt, monotonic [inputGen], and coherent [coverage]
     * snapshot sampled atomically under [lock]. Distinguishes [WriteOutcome.Delivered], [WriteOutcome.Discarded]
     * (0 bytes sent, safe to retry), and [WriteOutcome.Uncertain] (I/O failure mid-write, never auto-retry).
     * Fires [onTyped] only on [Delivered].
     */
    fun writeTracked(
        bytes: ByteArray,
        expectedInputGen: Long? = null,
        expectedCoverEpoch: Long? = null,
        onSettled: ((WriteOutcome) -> Unit)? = null,
    ): Boolean {
        val admitted = synchronized(lock) {
            val cov = coverage()
            val s = session
            if (cov.covered || (expectedCoverEpoch != null && cov.epoch != expectedCoverEpoch)) null
            else if (closing || _state.value != Phase.Live || !presenceOk || activeAttempt <= 0L || s == null) null
            else if (expectedInputGen != null && inputGen != expectedInputGen) null
            else AdmittedWrite(activeAttempt, inputGen, cov.epoch, s)
        }
        if (admitted == null) {
            onSettled?.invoke(WriteOutcome.Discarded)
            return false
        }
        writeRaw(
            admitted.session,
            bytes,
            expectedAttempt = admitted.attempt,
            expectedInputGen = admitted.inputGen,
            expectedCoverEpoch = admitted.coverEpoch,
            fireTyped = true,
            onSettled = onSettled,
        )
        return true
    }

    private class AdmittedWrite(val attempt: Long, val inputGen: Long, val coverEpoch: Long, val session: Session)

    /**
     * Encodes a Compose paste (matching Termux `TerminalEmulator.paste`) and writes it atomically on the live
     * input generation and cover epoch. Rejects text that becomes empty after ESC/C1 sanitization so no empty
     * bracketed frame or bare follow-up Return can be sent.
     */
    fun pasteTracked(text: String, bracketedPaste: Boolean, onSettled: (WriteOutcome) -> Unit): Boolean {
        val clean = text.replace(Regex("(\u001B|[\u0080-\u009F])"), "").replace(Regex("\r?\n"), "\r")
        if (clean.isEmpty()) {
            onSettled(WriteOutcome.Discarded)
            return false
        }
        val payload = if (bracketedPaste) "\u001B[200~$clean\u001B[201~" else clean
        return writeTracked(payload.toByteArray(Charsets.UTF_8), onSettled = onSettled)
    }

    override fun write(data: ByteArray, offset: Int, count: Int) {
        writeTracked(data.copyOfRange(offset, offset + count))
    }

    /** Attempt-bound emulator VT query replies (DSR/CPR/DA/OSC): allowed under cover, never fire [onTyped]. */
    override fun writeReply(data: ByteArray, offset: Int, count: Int) {
        val target = synchronized(lock) {
            val s = session
            if (closing || _state.value != Phase.Live || activeAttempt <= 0L || s == null) null
            else activeAttempt to s
        } ?: return
        writeRaw(target.second, data.copyOfRange(offset, offset + count), expectedAttempt = target.first, fireTyped = false)
    }

    /** Сеть только не из главного потока (Android запрещает): ввод идёт через свою очередь. */
    private val writer = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "pane-writer").apply { isDaemon = true } }

    private fun writeRaw(
        s: Session,
        bytes: ByteArray,
        expectedAttempt: Long,
        expectedInputGen: Long? = null,
        expectedCoverEpoch: Long? = null,
        expectedLeadGen: Long? = null,
        fireTyped: Boolean = false,
        onSettled: ((WriteOutcome) -> Unit)? = null,
    ) {
        writer.execute {
            try {
                beforeWriterDequeue?.invoke()
                fun isValidNow(): Boolean = synchronized(lock) {
                    val cov = if (expectedCoverEpoch != null) coverage() else null
                    !closing && activeAttempt == expectedAttempt && session === s && _state.value == Phase.Live &&
                        (expectedInputGen == null || (presenceOk && inputGen == expectedInputGen)) &&
                        (expectedCoverEpoch == null || (cov != null && !cov.covered && cov.epoch == expectedCoverEpoch)) &&
                        (expectedLeadGen == null || leadGen == expectedLeadGen)
                }
                if (!isValidNow()) {
                    onSettled?.invoke(WriteOutcome.Discarded)
                    return@execute
                }
                var discardedBeforeWrite = false
                val ok = runCatching {
                    synchronized(s) {
                        val out = stdinOverride?.invoke(s) ?: s.stdin
                        beforeWriteFinalLock?.invoke()
                        // Revalidate ownership, inputGen, and live coverage atomically inside [lock] immediately
                        // before writing the first byte (never sampling coverage before acquiring [lock]).
                        if (!isValidNow()) {
                            discardedBeforeWrite = true
                            return@runCatching false
                        }
                        out.write(bytes)
                        out.flush()
                        true
                    }
                }.onFailure {
                    System.err.println("agdroid: ввод не ушёл: $it") // без android.util.Log: класс гоняется в JVM-тестах
                }.getOrDefault(false)
                when {
                    discardedBeforeWrite -> onSettled?.invoke(WriteOutcome.Discarded)
                    ok -> {
                        if (fireTyped) onTyped?.invoke(bytes)
                        onSettled?.invoke(WriteOutcome.Delivered(expectedInputGen ?: 0L, expectedCoverEpoch ?: 0L))
                    }
                    else -> onSettled?.invoke(WriteOutcome.Uncertain)
                }
            } finally {
                onWriterTaskDone?.invoke()
            }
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
        if (closing) return
        closing = true
        pendingLogin?.cancel()
        val (s, c) = synchronized(lock) {
            attachSerial++
            activeAttempt = 0L
            ++inputGen
            ++leadGen
            tracker = null
            val oldS = session; session = null
            val oldC = conn; conn = null
            oldS to oldC
        }
        synchronized(wake) { wake.notifyAll() }
        thread(name = "pane-close") {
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

    /** Live renewal on an active PTY: preserves the PTY on renewal failure, only gating user input. */
    private fun renewPresenceOn(c: HostConnection, expectedAttempt: Long) {
        val ok = c.questionPresence(pane.identity, viewer, timeoutMs = preAttachTimeoutMs)
        synchronized(lock) {
            if (closing || conn !== c || activeAttempt != expectedAttempt) return
            if (presenceOk != ok) {
                ++inputGen
                presenceOk = ok
            }
        }
    }

    /** Агент в панели сейчас: подсказка из каталога или первая программа переднего плана на маке. */
    private fun agentNow(c: HostConnection?): Boolean {
        agentProbe?.let { return it(c) }
        if (agent) return true
        c ?: return false
        val tree = runCatching { c.run(Remote.agtermctl("zmx tree --json"), timeoutMs = 5000).stdout }.getOrNull() ?: return false
        return ZmxLead.agentInForeground(tree, pane.daemon)
    }

    private fun retireConn(c: HostConnection?) {
        val toClose = synchronized(lock) {
            if (c == null || conn === c) {
                val old = conn
                conn = null
                if (presenceOk) ++inputGen
                presenceOk = false
                old
            } else {
                c
            }
        }
        runCatching { toClose?.close() }
    }

    private fun attachLoop(initialClaim: Boolean, initialReclaim: String?) {
        val backoff = Backoff(backoffMs)
        var claim = initialClaim
        var reclaim = initialReclaim
        val serial = synchronized(lock) { ++attachSerial }
        while (!closing && synchronized(lock) { attachSerial == serial }) {
            val nonce = ZmxLead.newNonce()
            val t = LeadTracker(nonce)
            if (_state.value !is Phase.Reconnecting) _state.value = Phase.Opening

            // Attach loop is the sole owner of dialing and retiring the connection.
            val c = try {
                synchronized(lock) { conn } ?: run {
                    val handle = HostConnection.CancelHandle()
                    pendingLogin = handle
                    if (closing || synchronized(lock) { attachSerial != serial }) {
                        handle.cancel()
                        return
                    }
                    try {
                        HostConnection.withCancel(handle) { connect() }.also { fresh ->
                            synchronized(lock) {
                                if (closing || attachSerial != serial) {
                                    runCatching { fresh.close() }
                                    return
                                }
                                conn = fresh
                            }
                        }
                    } finally {
                        if (pendingLogin === handle) pendingLogin = null
                    }
                }
            } catch (e: Exception) {
                if (closing || synchronized(lock) { attachSerial != serial }) return
                presenceOk = false
                _state.value = Phase.Reconnecting(UiText.from(e))
                waitBackoff(backoff.nextDelayMs())
                continue
            }

            // Acquire presence lease before attach (docs/protocol/02 §4 п.1). Distinguish transport/deadline failure
            // (retire failed link and retry with backoff) from a responsive negative reply (keep link, gate input).
            val prePresenceOk = try {
                c.requestQuestionPresence(pane.identity, viewer, timeoutMs = preAttachTimeoutMs)
            } catch (e: Exception) {
                retireConn(c)
                if (closing || synchronized(lock) { attachSerial != serial }) return
                _state.value = Phase.Reconnecting(UiText.from(e))
                waitBackoff(backoff.nextDelayMs())
                continue
            }
            synchronized(lock) {
                if (closing || attachSerial != serial || conn !== c) return
                if (presenceOk != prePresenceOk) ++inputGen
                presenceOk = prePresenceOk
            }
            if (!grid(c, claim, reclaim)) return

            val attempt = synchronized(lock) {
                if (closing || attachSerial != serial) return
                ++attemptSeq
            }
            val s = try {
                c.open(ZmxLead.attachCommand(pane, nonce, claim, reclaim), HostConnection.Pty(cols, rows), timeoutMs = preAttachTimeoutMs)
            } catch (e: Exception) {
                // attach даже не открылся: повторяем с теми же параметрами
                retireConn(c)
                if (closing || synchronized(lock) { attachSerial != serial }) return
                _state.value = Phase.Reconnecting(UiText.from(e))
                waitBackoff(backoff.nextDelayMs())
                continue
            }

            synchronized(lock) {
                if (closing || attachSerial != serial) {
                    runCatching { s.close() }
                    return
                }
                activeAttempt = attempt
                ++inputGen
                ++leadGen
                session = s
                tracker = t
            }

            // дедлайн открытия: без отчёта о роли за 10 с считаем, что не открылось
            thread(isDaemon = true) {
                Thread.sleep(openDeadlineMs)
                val timedOut = synchronized(lock) {
                    if (activeAttempt == attempt && t.role == null && !closing) {
                        activeAttempt = 0L
                        ++inputGen
                        ++leadGen
                        session = null
                        tracker = null
                        _state.value = Phase.Failed(UiText.of(R.string.open_timeout))
                        true
                    } else false
                }
                onOpenWatchdogChecked?.invoke()
                if (timedOut) runCatching { s.close() }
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

            // Retire the matching attempt IMMEDIATELY on read-loop exit, BEFORE waiting for EXIT_STATUS or closing s:
            // clear presenceOk and leave Phase.Live in the same critical section so UI disables input/Send immediately
            // and neither the open-deadline watchdog nor a delayed role report can race while exit status is pending.
            val retiredCurrent = synchronized(lock) {
                if (activeAttempt == attempt) {
                    activeAttempt = 0L
                    ++inputGen
                    ++leadGen
                    session = null
                    tracker = null
                    presenceOk = false
                    if (!closing && _state.value == Phase.Live) {
                        _state.value = Phase.Reconnecting(UiText.of(R.string.link_dropped))
                    }
                    true
                } else false
            }

            s.waitForCondition(ChannelCondition.EXIT_STATUS, 1000)
            val exit = s.exitStatus
            runCatching { s.close() }

            if (closing) { sink?.onExit(0); return }
            if (!retiredCurrent || serial != synchronized(lock) { attachSerial }) return
            if (_state.value is Phase.Failed) return
            when {
                tail.contains("agterm: remote session is gone") -> { finish(Phase.Gone(UiText.of(R.string.session_gone))); return }
                exit != null -> { finish(Phase.Gone(if (exit == 0) UiText.of(R.string.session_ended) else UiText.of(R.string.session_ended_code, exit))); return }
                // переподключение не делает claim, только reclaim (docs §3.4); сброс backoff — только после лидерства (iOS PaneSession.swift:704-712)
                else -> {
                    if (t.wasLeader) backoff.reset()
                    reclaim = t.reclaimAfterDrop(claim, reclaim)
                    claim = false
                    retireConn(c)
                    _state.value = Phase.Reconnecting(UiText.of(R.string.link_dropped))
                    waitBackoff(backoff.nextDelayMs())
                }
            }
        }
    }

    /**
     * Сетка этого attach (iOS PaneSession.startAttach): с «Сохранять размер мака» — размер панели на хосте, иначе
     * телефона. Не прочитался — [Phase.SizeUnread] с отложенным захватом, false.
     * На сбое транспорта снимаем мёртвое соединение, чтобы «Повторить» подключилось заново; на битом ответе
     * здорового соединения сохраняем его.
     */
    private fun grid(c: HostConnection, claim: Boolean, reclaim: String?): Boolean {
        if (!keepHostSize() || phoneSize || pane.endpoint == null) {
            if (fixed != null) { fixed = null; sink?.onGrid(0, 0) }
            return true
        }
        val reply = try {
            c.run(ZmxLead.screenCommand(pane), timeoutMs = preAttachTimeoutMs)
        } catch (_: Exception) {
            retireConn(c)
            pending = claim to reclaim
            _state.value = Phase.SizeUnread
            return false
        }
        if (reply.status == null && reply.stdout.isBlank()) {
            retireConn(c)
            pending = claim to reclaim
            _state.value = Phase.SizeUnread
            return false
        }
        val host = ZmxLead.screenGrid(reply.stdout)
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
        if (_state.value != Phase.SizeUnread) return
        val (claim, reclaim) = pending ?: (true to null)
        pending = null
        _state.value = Phase.Opening
        thread(name = "pane-open") { attachLoop(initialClaim = claim, initialReclaim = reclaim) }
    }

    /** «Открыть по размеру телефона» до конца этого открытия. */
    fun openAtPhoneSize() {
        phoneSize = true
        retrySize()
    }

    private fun waitBackoff(ms: Long) {
        if (sleep != null) sleep.invoke(ms)
        else synchronized(wake) { if (!closing) runCatching { wake.wait(ms) } }
    }

    private fun finish(phase: Phase) {
        _state.value = phase
        sink?.onExit(0)
    }
}

fun HostConnection.isAlive(): Boolean = runCatching { run(Remote.agtermctl("version --json"), timeoutMs = 3000); true }.getOrDefault(false)
