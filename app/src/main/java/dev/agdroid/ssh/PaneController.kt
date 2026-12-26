package dev.agdroid.ssh

import com.termux.terminal.RemotePty
import com.trilead.ssh2.ChannelCondition
import dev.agdroid.R
import dev.agdroid.core.CatalogLookup
import dev.agdroid.core.CatalogPane
import dev.agdroid.core.CatalogSession
import dev.agdroid.core.ExitDecision
import dev.agdroid.core.InputGate
import dev.agdroid.core.LeadTracker
import dev.agdroid.core.LiveTerminal
import dev.agdroid.core.Remote
import dev.agdroid.core.UiText
import dev.agdroid.core.ZmxLead
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Транспорт для [PaneController]: ssh-соединение с хостом в приложении и детерминированный транспорт в тестах
 * (как iOS `PaneEnvironment` / `PaneAttach` в `PaneSession.swift:6-44`).
 */
interface PaneTransport {
    interface Channel : AutoCloseable {
        val stdout: InputStream
        val stdin: OutputStream
        fun resize(columns: Int, rows: Int)
        /** Код выхода канала после EOF stdout; null — обрыв связи без кода выхода. */
        fun awaitExit(timeoutMs: Long): Int?
    }

    fun openAttach(command: String, columns: Int, rows: Int): Channel
    fun questionPresence(paneId: String, viewer: String, close: Boolean = false): Boolean
    fun screenGrid(pane: CatalogPane): Pair<Int, Int>?
    fun agentInForeground(daemon: String): Boolean
    fun typeRedraw(pane: CatalogPane)
    fun dropConnection()
    fun close()
}

/** Продовый транспорт поверх [HostConnection]. */
class SshPaneTransport(private val connect: () -> HostConnection) : PaneTransport {
    private val lock = Object()
    @Volatile private var conn: HostConnection? = null

    private fun connection(): HostConnection = synchronized(lock) {
        conn?.takeIf { it.isAlive() } ?: connect().also { runCatching { conn?.close() }; conn = it }
    }

    override fun openAttach(command: String, columns: Int, rows: Int): PaneTransport.Channel {
        val s = connection().open(command, HostConnection.Pty(columns, rows))
        return object : PaneTransport.Channel {
            override val stdout: InputStream get() = s.stdout
            override val stdin: OutputStream get() = s.stdin
            override fun resize(columns: Int, rows: Int) { s.resizePTY(columns, rows, 0, 0) }
            override fun awaitExit(timeoutMs: Long): Int? {
                s.waitForCondition(ChannelCondition.EXIT_STATUS, timeoutMs)
                return s.exitStatus
            }
            override fun close() { s.close() }
        }
    }

    override fun questionPresence(paneId: String, viewer: String, close: Boolean): Boolean {
        val c = if (close) conn ?: return false else connection()
        return runCatching { c.questionPresence(paneId, viewer, close = close) }.getOrDefault(false)
    }

    override fun screenGrid(pane: CatalogPane): Pair<Int, Int>? =
        runCatching { ZmxLead.screenGrid(connection().run(ZmxLead.screenCommand(pane), timeoutMs = 5000).stdout) }.getOrNull()

    override fun agentInForeground(daemon: String): Boolean {
        val c = conn ?: return false
        val tree = runCatching { c.run(Remote.agtermctl("zmx tree --json"), timeoutMs = 5000).stdout }.getOrNull() ?: return false
        return ZmxLead.agentInForeground(tree, daemon)
    }

    override fun typeRedraw(pane: CatalogPane) {
        val c = conn ?: return
        runCatching { c.run(ZmxLead.typeCommand(pane), stdin = "\u000c", timeoutMs = 5000) }
    }

    override fun dropConnection() {
        synchronized(lock) { runCatching { conn?.close() }; conn = null }
    }

    override fun close() = dropConnection()
}

/**
 * Терминал одной панели zmx по ssh (docs/protocol/01 §3, iOS `PaneSession.swift`): attach с захватом или без захвата
 * лидерства, отчёты о роли, переподключение после обрыва с возвратом лидерства, оценка выхода по свежему каталогу
 * (`Unknown` vs `Gone` vs не-захватывающий переход к исходной соседке), и немедленная блокировка ввода при
 * held/snoozed/смене демона/исчезновении панели.
 * Аренда `question presence` (docs/protocol/02 §3.4, §4 п.1): до attach и каждые 10 с, снимается при уходе.
 */
class PaneController(
    private val transport: PaneTransport,
    pane: CatalogPane,
    agent: Boolean,
    private val openDeadlineMs: Long = 10_000,
    private val redrawDelayMs: Long = 800,
    private val presenceEveryMs: Long = 10_000,
    private val backoffMs: (Int) -> Long = { n -> (1000L shl (n - 1).coerceIn(0, 5)).coerceAtMost(30_000) },
    /** «Сохранять размер мака» (iOS `keepsHostSize`): читается перед каждым attach. */
    private val keepHostSize: () -> Boolean = { false },
    /** Захватывать ли лидерство при первом attach: true — явное открытие/переключение, false — возврат или соседка. */
    private val initialClaim: Boolean = true,
    /** Стартовать сразу в [Phase.Unknown] без attach (например, каталог пропал во время ухода при переключении). */
    private val initialUnknown: Boolean = false,
    /** Соседние панели, уже существовавшие при старте attach (iOS `PaneSession.attachSiblings`). */
    initialSiblings: Set<String> = emptySet(),
    /** Свежий запрос каталога при выходе attach или сбое чтения размера (iOS `PaneEnvironment.lookup(fresh: true)`). */
    private val lookupFresh: (() -> CatalogLookup)? = null,
    /** Не-захватывающий переход к исходной живой соседке (iOS `PaneSession.showSibling`). */
    private val onFallbackSibling: ((CatalogPane) -> Unit)? = null,
    private val closeRedrawDelayMs: Long = 1500,
    private val onCatalogResolved: ((CatalogSession) -> Unit)? = null,
) : RemotePty {

    constructor(
        connect: () -> HostConnection,
        pane: CatalogPane,
        agent: Boolean,
        openDeadlineMs: Long = 10_000,
        redrawDelayMs: Long = 800,
        presenceEveryMs: Long = 10_000,
        backoffMs: (Int) -> Long = { n -> (1000L shl (n - 1).coerceIn(0, 5)).coerceAtMost(30_000) },
        keepHostSize: () -> Boolean = { false },
        initialClaim: Boolean = true,
        initialUnknown: Boolean = false,
        initialSiblings: Set<String> = emptySet(),
        lookupFresh: (() -> CatalogLookup)? = null,
        onFallbackSibling: ((CatalogPane) -> Unit)? = null,
        closeRedrawDelayMs: Long = 1500,
        onCatalogResolved: ((CatalogSession) -> Unit)? = null,
    ) : this(
        transport = SshPaneTransport(connect),
        pane = pane,
        agent = agent,
        openDeadlineMs = openDeadlineMs,
        redrawDelayMs = redrawDelayMs,
        presenceEveryMs = presenceEveryMs,
        backoffMs = backoffMs,
        keepHostSize = keepHostSize,
        initialClaim = initialClaim,
        initialUnknown = initialUnknown,
        initialSiblings = initialSiblings,
        lookupFresh = lookupFresh,
        onFallbackSibling = onFallbackSibling,
        closeRedrawDelayMs = closeRedrawDelayMs,
        onCatalogResolved = onCatalogResolved,
    )

    sealed interface Phase {
        data object Opening : Phase
        /** Телефон ведёт: ввод и размер наши. */
        data object Live : Phase
        /** Ведёт мак (или другой клиент): смотрим, ввод не уходит. */
        data object TakenBack : Phase
        data class Reconnecting(val reason: UiText) : Phase
        /** Attach завершился, но каталог недоступен/неактуален: жива ли сессия, неизвестно (iOS `Phase.unknown`). */
        data object Unknown : Phase
        data class Gone(val reason: UiText) : Phase
        data class Failed(val reason: UiText) : Phase
        /** Размер панели на хосте не прочитался: ждём «Повторить» или «Открыть по размеру телефона»; захват не сделан. */
        data object SizeUnread : Phase
    }

    private data class PendingJudge(val claim: Boolean, val reclaim: String?, val sizeRead: Boolean, val goneReason: UiText)

    private val _state = MutableStateFlow<Phase>(if (initialUnknown) Phase.Unknown else Phase.Opening)
    val state: StateFlow<Phase> = _state

    private val _inputGate = MutableStateFlow(InputGate.OPEN)
    val inputGate: StateFlow<InputGate> = _inputGate

    private val lock = Object()
    @Volatile private var activePane: CatalogPane = pane
    @Volatile private var activeAgent: Boolean = agent
    /** Соседки, зафиксированные в момент старта текущего attach (iOS `PaneSession.swift:629`). */
    @Volatile private var attachSiblings: Set<String> = initialSiblings.map { it.uppercase() }.toSet()
    /** Актуальный набор панелей сессии из живого каталога — снимается в [attachSiblings] только после подтверждения attach ролью. */
    @Volatile private var latestSessionPanes: Set<String> = (initialSiblings.map { it.uppercase() } + pane.identity.uppercase()).toSet()
    @Volatile private var pendingAttachPanes: Set<String> = latestSessionPanes
    @Volatile private var hasAttached = false
    @Volatile private var channel: PaneTransport.Channel? = null
    @Volatile private var tracker: LeadTracker? = null
    @Volatile private var closing = false
    /** Подтверждённый конец сессии: спящие backoff-потоки не имеют права откатить `Gone` назад. */
    @Volatile private var terminalGone = false
    private val leaveStarted = AtomicBoolean(false)
    private val leaveDone = CountDownLatch(1)
    private val fallbackFired = AtomicBoolean(false)
    @Volatile private var cols = 80
    @Volatile private var rows = 24
    private var sink: RemotePty.Sink? = null
    private var attachSerial = 0
    private val viewer = java.util.UUID.randomUUID().toString()
    @Volatile var presenceOk = false
        private set
    /** Сетка хоста, которую держит терминал; null — терминал по размеру телефона. */
    @Volatile private var fixed: Pair<Int, Int>? = null
    @Volatile private var phoneSize = false
    @Volatile private var pending: Pair<Boolean, String?>? = null
    @Volatile private var pendingUnknown: PendingJudge? =
        if (initialUnknown) PendingJudge(claim = false, reclaim = null, sizeRead = false, goneReason = UiText.of(R.string.session_gone)) else null
    private val batchLock = Object()
    private var capturingBatch: ByteArrayOutputStream? = null

    /** Текущие метаданные панели (endpoint мог обновиться при том же демоне). */
    val currentPane: CatalogPane get() = activePane

    /** Можно ли прямо сейчас отправлять ввод (живая панель, аренда подтверждена, ворота открыты). */
    fun canAcceptInput(): Boolean = !closing && !terminalGone && _state.value == Phase.Live && presenceOk && _inputGate.value == InputGate.OPEN

    /**
     * Применяет живое обновление каталога без пересоздания PTY: сразу закрывает ввод при held/snooze/смене демона/пропаже.
     * Не переписывает [attachSiblings] текущего attach (iOS `PaneSession.swift:629`), чтобы замена соседки не подменила fallback.
     */
    fun observeCatalog(lookup: CatalogLookup) {
        val current = activePane
        _inputGate.value = LiveTerminal.inputGate(lookup, current, _inputGate.value)
        if (lookup is CatalogLookup.Found) {
            activeAgent = lookup.session.hasAgent
            activePane = LiveTerminal.updatedPane(lookup, current)
            // обновляем набор панелей только пока текущая панель ещё в снимке: снимок без неё мог уже подставить замену
            if (lookup.session.panes.any { LiveTerminal.sameId(it.identity, current.identity) }) {
                latestSessionPanes = lookup.session.panes.map { it.identity.uppercase() }.toSet()
            }
        }
    }

    override fun start(columns: Int, rows: Int, sink: RemotePty.Sink) {
        cols = columns; this.rows = rows; this.sink = sink
        thread(name = "pane-open") {
            renewPresence() // сначала аренда, потом attach
            thread(name = "pane-presence", isDaemon = true) {
                while (!closing && !terminalGone) {
                    Thread.sleep(if (presenceOk) presenceEveryMs else minOf(2000, presenceEveryMs))
                    if (!closing && !terminalGone) renewPresence()
                }
            }
            // при initialUnknown состояние и pendingUnknown уже выставлены до старта — не перезаписываем возможный Gone
            if (!initialUnknown && !closing && !terminalGone) {
                attach(claim = initialClaim, reclaim = null, failures = 0)
            }
        }
    }

    /** Отчёт о роли из эмулятора (OSC 2 `zmx-role;…` без префикса). */
    fun onRoleReport(text: String) {
        if (closing || terminalGone) return
        val report = ZmxLead.parse(text) ?: return
        val t = tracker ?: return
        val role = t.accept(report) ?: return
        // только валидный отчёт о роли подтверждает, что zmx реально подключился к этой панели
        if (!hasAttached) {
            hasAttached = true
            attachSiblings = pendingAttachPanes - activePane.identity.uppercase()
        }
        when (role) {
            ZmxLead.Role.LEADER -> {
                _state.value = Phase.Live
                val serial = synchronized(lock) { attachSerial }
                val ch = channel
                thread(isDaemon = true) {
                    Thread.sleep(redrawDelayMs)
                    if (!closing && !terminalGone && _state.value == Phase.Live && _inputGate.value == InputGate.OPEN && agentNow()) {
                        onRedraw?.invoke(); writeRaw(byteArrayOf(0x0c), ch, serial, notifyTyped = false)
                    }
                }
            }
            else -> _state.value = Phase.TakenBack
        }
    }

    /** «Забрать»: новый attach с захватом. При смене демона не подключается к чужому демону. */
    fun takeBack() {
        if (closing || terminalGone) return
        if (_inputGate.value == InputGate.DAEMON_CHANGED) {
            finish(Phase.Gone(UiText.of(R.string.session_gone)))
            return
        }
        val old = channel
        val serial = synchronized(lock) { ++attachSerial }
        thread(name = "pane-take") {
            runCatching { old?.close() }
            if (_inputGate.value == InputGate.DISAPPEARED && lookupFresh != null) {
                judgeExit(claim = true, reclaim = null, sizeRead = false, goneReason = UiText.of(R.string.session_gone), serial = serial)
            } else {
                attach(claim = true, reclaim = null, failures = 0, existingSerial = serial)
            }
        }
    }

    /** «Повторить» после [Phase.Unknown] или [Phase.Failed] (iOS `PaneSession.retry`). */
    fun retry() {
        if (closing || terminalGone) return
        when (_state.value) {
            Phase.Unknown -> {
                val p = pendingUnknown ?: PendingJudge(false, null, false, UiText.of(R.string.session_gone))
                val serial = synchronized(lock) { ++attachSerial }
                thread(name = "pane-retry") { judgeExit(p.claim, p.reclaim, p.sizeRead, p.goneReason, serial) }
            }
            is Phase.Failed -> takeBack()
            else -> {}
        }
    }

    /** Поток презентации прислал `ended` — сессия завершилась на маке (iOS `PaneSession.sessionEnded`). */
    fun onSessionEnded() {
        if (closing || terminalGone) return
        terminalGone = true
        synchronized(lock) { attachSerial++ }
        val old = channel
        channel = null
        runCatching { old?.close() }
        finish(Phase.Gone(UiText.of(R.string.session_ended)))
    }

    /** Перевести контроллер в [Phase.Gone] без нового attach (например, цель и прежняя панель ушли во время переключения). */
    fun markGone(reason: UiText = UiText.of(R.string.session_gone)) {
        terminalGone = true
        synchronized(lock) { attachSerial++ }
        finish(Phase.Gone(reason))
    }

    /** Перевести контроллер в [Phase.Unknown] после ухода, если каталог стал неактуальным до выбора следующей панели. */
    fun markUnknown() {
        if (terminalGone) return
        synchronized(lock) { attachSerial++ }
        pendingUnknown = PendingJudge(claim = false, reclaim = null, sizeRead = false, goneReason = UiText.of(R.string.session_gone))
        _state.value = Phase.Unknown
    }

    /** Ввод, ушедший маку: поток презентации говорит маку, что метку, может быть, пора снять. */
    @Volatile var onTyped: ((ByteArray) -> Unit)? = null

    /** Перед Ctrl+L агенту: он может напечатать весь разговор заново. Не из главного потока. */
    @Volatile var onRedraw: (() -> Unit)? = null

    override fun write(data: ByteArray, offset: Int, count: Int) {
        synchronized(batchLock) {
            capturingBatch?.let { it.write(data, offset, count); return }
        }
        if (!canAcceptInput()) return
        val ch = channel ?: return
        val serial = synchronized(lock) { attachSerial }
        val bytes = data.copyOfRange(offset, offset + count)
        writeRaw(bytes, ch, serial, notifyTyped = true)
    }

    /**
     * Собирает байты вставки [emit] (включая bracketed paste эмулятора) в один неделимый пакет и отправляет его через
     * очередь [writer] с повторной проверкой ворот прямо перед записью. [onResult] получает `true` только после реальной
     * записи в канал; при `false` черновик должен остаться нетронутым.
     */
    fun submitPaste(emit: () -> Unit, onResult: (Boolean) -> Unit) {
        val bytes: ByteArray
        synchronized(batchLock) {
            val buf = ByteArrayOutputStream()
            capturingBatch = buf
            try {
                emit()
            } finally {
                capturingBatch = null
            }
            bytes = buf.toByteArray()
        }
        if (bytes.isEmpty() || !canAcceptInput()) {
            onResult(false)
            return
        }
        val ch = channel
        if (ch == null) {
            onResult(false)
            return
        }
        val serial = synchronized(lock) { attachSerial }
        writeRaw(bytes, ch, serial, notifyTyped = true, onResult = onResult)
    }

    /** Сеть только не из главного потока (Android запрещает): ввод идёт через свою очередь с повторной проверкой ворот. */
    private val writer = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "pane-writer").apply { isDaemon = true } }

    private fun writeRaw(
        bytes: ByteArray,
        expectedChannel: PaneTransport.Channel?,
        expectedSerial: Int,
        notifyTyped: Boolean,
        onResult: ((Boolean) -> Unit)? = null,
    ) {
        val ch = expectedChannel ?: run { onResult?.invoke(false); return }
        writer.execute {
            val allowed = if (notifyTyped) canAcceptInput() else (!closing && !terminalGone && _state.value == Phase.Live && _inputGate.value == InputGate.OPEN)
            if (!allowed || channel !== ch || synchronized(lock) { attachSerial } != expectedSerial) {
                onResult?.invoke(false)
                return@execute
            }
            val sent = runCatching { synchronized(ch) { ch.stdin.write(bytes); ch.stdin.flush() }; true }
                .onFailure { System.err.println("agdroid: ввод не ушёл: $it") } // без android.util.Log: класс гоняется в JVM-тестах
                .getOrDefault(false)
            if (sent && notifyTyped) onTyped?.invoke(bytes)
            onResult?.invoke(sent)
        }
    }

    override fun resize(columns: Int, rows: Int) {
        // у панели в размере хоста размер вида на хост не уходит
        if (fixed != null) return
        cols = columns; this.rows = rows
        if (closing || terminalGone || _state.value != Phase.Live || _inputGate.value != InputGate.OPEN) return
        val ch = channel ?: return
        val serial = synchronized(lock) { attachSerial }
        writer.execute {
            if (closing || terminalGone || _state.value != Phase.Live || _inputGate.value != InputGate.OPEN ||
                channel !== ch || synchronized(lock) { attachSerial } != serial) return@execute
            runCatching { ch.resize(columns, rows) }
        }
    }

    /** Отпустить сессию: мак вернёт себе размер; агенту на маке — Ctrl+L, чтобы перерисовался. */
    override fun close() {
        startLeave(redrawAgent = true)
    }

    /** Отпустить текущую панель при явном переключении и дождаться снятия attach и аренды presence. */
    fun leaveAndWait(timeoutMs: Long = 5_000) {
        startLeave(redrawAgent = false)
        runCatching { leaveDone.await(timeoutMs, TimeUnit.MILLISECONDS) }
    }

    private fun startLeave(redrawAgent: Boolean) {
        closing = true
        if (!leaveStarted.compareAndSet(false, true)) return
        val ch = channel
        val paneNow = activePane
        thread(name = "pane-close") {
            try {
                runCatching { ch?.close() }
                if (redrawAgent && paneNow.endpoint != null && agentNow()) {
                    if (closeRedrawDelayMs > 0) Thread.sleep(closeRedrawDelayMs)
                    transport.typeRedraw(paneNow)
                }
                // снять аренду и дождаться ответа до закрытия соединения (§4 п.4)
                runCatching { transport.questionPresence(paneNow.identity, viewer, close = true) }
                runCatching { transport.close() }
            } finally {
                leaveDone.countDown()
            }
        }
    }

    private fun renewPresence() {
        // как iOS (QuestionPresence/PaneSession.acknowledged): ввод открыт, пока последний ответ мака держит метку
        presenceOk = runCatching { transport.questionPresence(activePane.identity, viewer) }.getOrDefault(false)
    }

    /** Агент в панели сейчас: подсказка из каталога или первая программа переднего плана на маке. */
    private fun agentNow(): Boolean {
        if (activeAgent) return true
        return transport.agentInForeground(activePane.daemon)
    }

    private fun attach(claim: Boolean, reclaim: String?, failures: Int, existingSerial: Int? = null) {
        if (closing || terminalGone) return
        val serial = existingSerial ?: synchronized(lock) { ++attachSerial }
        if (serial != synchronized(lock) { attachSerial }) return
        if (_inputGate.value == InputGate.DAEMON_CHANGED) {
            finish(Phase.Gone(UiText.of(R.string.session_gone)))
            return
        }
        if (_inputGate.value == InputGate.DISAPPEARED && lookupFresh != null) {
            judgeExit(claim, reclaim, sizeRead = false, goneReason = UiText.of(R.string.session_gone), serial = serial)
            return
        }
        val nonce = ZmxLead.newNonce()
        val t = LeadTracker(nonce)
        tracker = t
        if (_state.value !is Phase.Reconnecting) _state.value = Phase.Opening
        if (!grid(claim, reclaim, serial)) return
        if (closing || terminalGone || serial != synchronized(lock) { attachSerial }) return
        if (_inputGate.value == InputGate.DAEMON_CHANGED) {
            finish(Phase.Gone(UiText.of(R.string.session_gone)))
            return
        }
        val paneNow = activePane
        // до первого подтверждённого ролью attach держим initialSiblings (чтобы обрыв старта до роли не открыл третью панель);
        // для последующих переподключений фиксируем соседок на момент открытия (iOS `PaneSession.swift:629`)
        pendingAttachPanes = latestSessionPanes
        if (hasAttached) attachSiblings = pendingAttachPanes - paneNow.identity.uppercase()
        val ch = try {
            transport.openAttach(ZmxLead.attachCommand(paneNow, nonce, claim, reclaim), cols, rows)
        } catch (e: Exception) {
            // attach даже не открылся: повторяем с теми же параметрами и тем же serial
            return retryAfterDrop(UiText.from(e), claim, reclaim, failures, serial)
        }
        channel = ch
        // дедлайн открытия: без отчёта о роли за 10 с считаем, что не открылось
        thread(isDaemon = true) {
            Thread.sleep(openDeadlineMs)
            if (t.role == null && channel === ch && !closing && !terminalGone && serial == synchronized(lock) { attachSerial }) {
                _state.value = Phase.Failed(UiText.of(R.string.open_timeout))
                runCatching { ch.close() }
            }
        }
        val tail = StringBuilder()
        try {
            val buf = ByteArray(16 * 1024)
            val input = ch.stdout
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                sink?.onBytes(buf.copyOf(n), n)
                tail.append(String(buf, maxOf(0, n - 256), minOf(n, 256), Charsets.UTF_8))
                if (tail.length > 512) tail.delete(0, tail.length - 256)
            }
        } catch (_: Exception) {}
        val exit = runCatching { ch.awaitExit(1000) }.getOrNull()
        runCatching { ch.close() }
        if (closing) { sink?.onExit(0); return }
        if (terminalGone || serial != synchronized(lock) { attachSerial }) return // этот attach заменили или сессия уже Gone
        if (_state.value is Phase.Failed) return
        val goneHint = tail.contains("agterm: remote session is gone")
        when {
            goneHint || exit != null -> {
                val reason = when {
                    goneHint -> UiText.of(R.string.session_gone)
                    exit == 0 -> UiText.of(R.string.session_ended)
                    else -> UiText.of(R.string.session_ended_code, exit ?: 1)
                }
                if (lookupFresh == null) finish(Phase.Gone(reason))
                else judgeExit(claim = false, reclaim = t.reclaimAfterDrop(claim, reclaim), sizeRead = false, goneReason = reason, serial = serial)
            }
            // переподключение не делает claim, только reclaim (docs §3.4); при смене демона не переподключаемся
            _inputGate.value == InputGate.DAEMON_CHANGED -> finish(Phase.Gone(UiText.of(R.string.session_gone)))
            else -> retryAfterDrop(UiText.of(R.string.link_dropped), claim = false, reclaim = t.reclaimAfterDrop(claim, reclaim), failures = failures, serial = serial)
        }
    }

    /**
     * Решает судьбу завершившегося attach или непрочитанного размера по свежему каталогу (iOS `PaneSession.judgeExit`,
     * `PaneSession.swift:847-899`).
     */
    private fun judgeExit(claim: Boolean, reclaim: String?, sizeRead: Boolean, goneReason: UiText, serial: Int) {
        if (closing || terminalGone || serial != synchronized(lock) { attachSerial }) return
        _state.value = Phase.Reconnecting(UiText.of(R.string.phase_checking))
        val lookup = runCatching { lookupFresh!!.invoke() }.getOrDefault(CatalogLookup.Unknown)
        if (closing || terminalGone || serial != synchronized(lock) { attachSerial }) return
        if (lookup is CatalogLookup.Found) onCatalogResolved?.invoke(lookup.session)
        when (val decision = LiveTerminal.judgeExit(lookup, activePane, attachSiblings)) {
            ExitDecision.Unknown -> {
                if (sizeRead && !claim) {
                    retryAfterDrop(UiText.of(R.string.link_dropped), claim = false, reclaim = reclaim, failures = 0, serial = serial)
                } else {
                    pendingUnknown = PendingJudge(claim, reclaim, sizeRead, goneReason)
                    _state.value = Phase.Unknown
                }
            }
            ExitDecision.Gone -> {
                pendingUnknown = null
                finish(Phase.Gone(goneReason))
            }
            is ExitDecision.FallbackSibling -> {
                pendingUnknown = null
                if (onFallbackSibling != null && fallbackFired.compareAndSet(false, true)) {
                    startLeave(redrawAgent = false)
                    onFallbackSibling.invoke(decision.pane)
                } else {
                    finish(Phase.Gone(goneReason))
                }
            }
            is ExitDecision.Reattach -> {
                pendingUnknown = null
                activePane = decision.pane
                if (lookup is CatalogLookup.Found) latestSessionPanes = lookup.session.panes.map { it.identity.uppercase() }.toSet()
                _inputGate.value = LiveTerminal.inputGate(lookup, decision.pane, InputGate.OPEN)
                if (sizeRead) {
                    if (claim) {
                        pending = claim to reclaim
                        _state.value = Phase.SizeUnread
                    } else {
                        retryAfterDrop(UiText.of(R.string.link_dropped), claim = false, reclaim = reclaim, failures = 0, serial = serial)
                    }
                } else {
                    attach(claim = claim, reclaim = reclaim, failures = 0, existingSerial = serial)
                }
            }
        }
    }

    /**
     * Сетка этого attach (iOS PaneSession.startAttach): с «Сохранять размер мака» — размер панели на хосте, иначе
     * телефона. Не прочитался — [Phase.SizeUnread] (или [judgeExit] со свежим каталогом), false.
     */
    private fun grid(claim: Boolean, reclaim: String?, serial: Int): Boolean {
        val paneNow = activePane
        if (!keepHostSize() || phoneSize || paneNow.endpoint == null) {
            if (fixed != null) { fixed = null; sink?.onGrid(0, 0) }
            return true
        }
        val host = transport.screenGrid(paneNow)
        if (host == null) {
            if (lookupFresh != null) {
                judgeExit(claim, reclaim, sizeRead = true, goneReason = UiText.of(R.string.session_gone), serial = serial)
            } else {
                pending = claim to reclaim
                _state.value = Phase.SizeUnread
            }
            return false
        }
        fixed = host
        cols = host.first; rows = host.second
        sink?.onGrid(host.first, host.second)
        return true
    }

    /** «Повторить»: снова прочитать размер, с тем же отложенным захватом. */
    fun retrySize() {
        if (closing || terminalGone || _state.value != Phase.SizeUnread) return
        val (claim, reclaim) = pending ?: (true to null)
        pending = null
        _state.value = Phase.Opening
        thread(name = "pane-open") { attach(claim = claim, reclaim = reclaim, failures = 0) }
    }

    /** «Открыть по размеру телефона» до конца этого открытия. */
    fun openAtPhoneSize() {
        phoneSize = true
        retrySize()
    }

    private fun retryAfterDrop(reason: UiText, claim: Boolean, reclaim: String?, failures: Int, serial: Int) {
        if (closing || terminalGone || serial != synchronized(lock) { attachSerial }) return
        if (_inputGate.value == InputGate.DAEMON_CHANGED) {
            finish(Phase.Gone(UiText.of(R.string.session_gone)))
            return
        }
        _state.value = Phase.Reconnecting(reason)
        transport.dropConnection()
        Thread.sleep(backoffMs(failures + 1))
        if (closing || terminalGone || serial != synchronized(lock) { attachSerial }) return
        attach(claim = claim, reclaim = reclaim, failures = failures + 1, existingSerial = serial)
    }

    private fun finish(phase: Phase) {
        if (phase is Phase.Gone) terminalGone = true
        _state.value = phase
        sink?.onExit(0)
    }
}

fun HostConnection.isAlive(): Boolean = runCatching { run(Remote.agtermctl("version --json"), timeoutMs = 3000); true }.getOrDefault(false)
