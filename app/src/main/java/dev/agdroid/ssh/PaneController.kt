package dev.agdroid.ssh

import com.termux.terminal.RemotePty
import dev.agdroid.R
import dev.agdroid.core.CatalogPane
import dev.agdroid.core.LeadTracker
import dev.agdroid.core.Remote
import dev.agdroid.core.UiText
import dev.agdroid.core.ZmxLead
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Терминал одной панели zmx по ssh (docs/protocol/01 §3; iOS `Terminal/PaneSession.swift`): согласование `asks.only`
 * до attach, attach с захватом лидерства, отчёты о роли (включая `Live -> Live` regain), переподключение после обрыва
 * с возвратом лидерства, сериализованный уход/возврат (leave before reclaim) и аренда `question presence`.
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
    /** Поток презентации той же панели: единое время жизни, согласование `asks.only` до attach и упорядоченный уход. */
    val stream: PresentStream? = null,
    /** Открыт под замком или в фоне: не подключаться и не захватывать панель до [resume]. */
    initiallyPaused: Boolean = false,
    private val leaveTimeoutMs: Long = 5_000,
    private val viewerFactory: () -> String = { java.util.UUID.randomUUID().toString() },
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
        /** На хосте старый agterm без `asks.only`: attach не делается, можно скопировать черновик. */
        data object NeedsUpdate : Phase
    }

    private val _state = MutableStateFlow<Phase>(Phase.Opening)
    val state: StateFlow<Phase> = _state

    /** Счётчик событий `Live -> Live` regain: растёт при возврате лидерства с большей generation. */
    private val _regainCount = MutableStateFlow(0)
    val regainCount: StateFlow<Int> = _regainCount

    /** Эпоха пользовательского ввода: растёт при уходе, regain и потере лидерства (отмена повторов и отложенного Enter). */
    private val _inputEpoch = MutableStateFlow(0)
    val inputEpoch: StateFlow<Int> = _inputEpoch

    private val _leaving = MutableStateFlow(false)
    val leaving: StateFlow<Boolean> = _leaving

    /** Счётчик обычных перерисовок Ctrl+L (не растёт при regain). */
    private val _redrawCount = MutableStateFlow(0)
    val redrawCount: StateFlow<Int> = _redrawCount

    private data class PendingAttach(val claim: Boolean, val reclaim: String?, val failures: Int, val intent: Int)

    private val lock = Object()
    /** Блокировка только фоновых сетевых операций с [conn]; UI-поток её никогда не берёт. */
    private val connLock = Any()
    @Volatile private var conn: HostConnection? = null
    @Volatile private var session: HostConnection.Channel? = null
    @Volatile private var tracker: LeadTracker? = null
    @Volatile private var closing = false
    @Volatile private var backgrounded = initiallyPaused
    @Volatile private var started = false
    @Volatile private var cols = 80
    @Volatile private var rows = 24
    private var sink: RemotePty.Sink? = null
    private var attachSerial = 0
    private var lifecycleIntent = 0
    private var presenceEpoch = 0
    private var openAttempt = 0
    private var answered = false
    private var lastClaim = initiallyPaused
    private var lastReclaim: String? = null
    private var resumeClaim = initiallyPaused
    private var resumeReclaim: String? = null
    private var pendingStreamAttach: PendingAttach? = null
    @Volatile private var reclaimGate: () -> Boolean = { true }
    @Volatile var currentViewer: String? = null
        private set
    @Volatile var presenceOk = false
        private set
    /** Сетка хоста, которую держит терминал; null — терминал по размеру телефона. */
    @Volatile private var fixed: Pair<Int, Int>? = null
    @Volatile private var phoneSize = false
    @Volatile private var pending: Pair<Boolean, String?>? = null

    /** Ввод, ушедший маку: поток презентации говорит маку, что метку, может быть, пора снять. */
    @Volatile var onTyped: ((ByteArray) -> Unit)? = stream?.let { it::typed }

    /** Перед Ctrl+L агенту: он может напечатать весь разговор заново. Не из главного потока. */
    @Volatile var onRedraw: (() -> Unit)? = null

    /** Событие возврата лидерства (`Live -> Live`). */
    @Volatile var onRegained: (() -> Unit)? = null

    /** Синхронный сброс ввода при уходе, regain или потере лидерства (отложенный Enter, повторы). */
    @Volatile var onInputInvalidated: (() -> Unit)? = null

    /** Эпохо-зависимый сброс ввода: событие эпохи `E` отменяет только отправку/повтор, начатые при эпохе `< E`. */
    @Volatile internal var onInputInvalidatedAt: ((Int) -> Unit)? = null

    private fun fireInputInvalidated(epoch: Int) {
        onInputInvalidated?.invoke()
        onInputInvalidatedAt?.invoke(epoch)
    }

    /** Сеть только не из главного потока (Android запрещает): ввод идёт через свою очередь. */
    private val writer = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "pane-writer").apply { isDaemon = true } }

    /** Единственная очередь жизненного цикла: сериализует открытие attach, уход (leave) и возврат (reclaim). */
    private val lifecycle = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "pane-lifecycle").apply { isDaemon = true } }

    init {
        stream?.onLinkChanged = ::onStreamLinkChanged
    }

    private fun onStreamLinkChanged(link: PresentStream.Link) {
        when (link) {
            PresentStream.Link.NEEDS_UPDATE -> {
                val oldSession: HostConnection.Channel?
                val oldViewer: String?
                val epoch: Int
                synchronized(lock) {
                    if (closing || backgrounded) return
                    epoch = _inputEpoch.value + 1
                    _inputEpoch.value = epoch
                    attachSerial++
                    presenceEpoch++
                    presenceOk = false
                    pendingStreamAttach = null
                    oldViewer = currentViewer
                    currentViewer = null
                    oldSession = session
                    session = null
                    tracker = null
                    _state.value = Phase.NeedsUpdate
                    lock.notifyAll()
                }
                fireInputInvalidated(epoch)
                thread(name = "pane-needs-update-clean", isDaemon = true) {
                    runCatching { oldSession?.close() }
                    if (oldViewer != null) {
                        val c = synchronized(lock) { conn }
                        clearViewerBounded(c, oldViewer)
                    }
                }
            }
            PresentStream.Link.ENDED -> {
                val oldSession: HostConnection.Channel?
                val epoch: Int
                synchronized(lock) {
                    if (closing || backgrounded) return
                    epoch = _inputEpoch.value + 1
                    _inputEpoch.value = epoch
                    attachSerial++
                    presenceEpoch++
                    presenceOk = false
                    pendingStreamAttach = null
                    oldSession = session
                    session = null
                    tracker = null
                    _state.value = Phase.Gone(UiText.of(R.string.session_gone))
                    lock.notifyAll()
                }
                fireInputInvalidated(epoch)
                if (oldSession != null) thread(name = "pane-ended-close", isDaemon = true) { runCatching { oldSession.close() } }
                sink?.onExit(0)
            }
            PresentStream.Link.LIVE -> {
                val resumeAttach = synchronized(lock) {
                    lock.notifyAll()
                    val p = pendingStreamAttach
                    if (p != null && !closing && !backgrounded && session == null &&
                        p.intent == lifecycleIntent && (_state.value == Phase.Opening || _state.value is Phase.Reconnecting)
                    ) {
                        pendingStreamAttach = null
                        p
                    } else null
                }
                if (resumeAttach != null) {
                    runCatching {
                        lifecycle.execute {
                            openAttachOnLifecycle(resumeAttach.claim, resumeAttach.reclaim, resumeAttach.failures, resumeAttach.intent)
                        }
                    }
                }
            }
            PresentStream.Link.CONNECTING -> synchronized(lock) { lock.notifyAll() }
        }
    }

    override fun start(columns: Int, rows: Int, sink: RemotePty.Sink) {
        val mine: Int
        synchronized(lock) {
            cols = columns
            this.rows = rows
            this.sink = sink
            started = true
            if (closing) return
            if (backgrounded) {
                resumeClaim = true
                resumeReclaim = null
                return
            }
            lastClaim = true
            lastReclaim = null
            mine = lifecycleIntent
        }
        runCatching { lifecycle.execute { openAttempt(claim = true, reclaim = null, myIntent = mine, isResume = false) } }
    }

    private fun openAttempt(claim: Boolean, reclaim: String?, myIntent: Int, isResume: Boolean) {
        val epoch: Int
        val viewer: String
        val attempt: Int
        synchronized(lock) {
            if (closing || backgrounded || myIntent != lifecycleIntent) return
            if (_state.value is Phase.Gone || _state.value == Phase.NeedsUpdate) return
            // один активный viewer на панель; при каждом открытии/возврате — свежий токен (iOS QuestionPresence.show)
            epoch = ++presenceEpoch
            viewer = viewerFactory()
            currentViewer = viewer
            presenceOk = false
            pendingStreamAttach = null
            attempt = ++openAttempt
            answered = false
        }
        stream?.let { s ->
            onTyped = s::typed
            if (isResume) s.restart() else s.start()
        }
        // сначала аренда, затем attach (и при наличии потока — строго после согласия asks.only)
        renewPresence(epoch, viewer)
        thread(name = "pane-presence", isDaemon = true) {
            while (synchronized(lock) { !closing && !backgrounded && presenceEpoch == epoch && currentViewer == viewer }) {
                val delayMs = if (presenceOk) presenceEveryMs else minOf(2000L, presenceEveryMs)
                waitLocked(delayMs) { closing || backgrounded || presenceEpoch != epoch || currentViewer != viewer }
                if (synchronized(lock) { closing || backgrounded || presenceEpoch != epoch || currentViewer != viewer }) break
                renewPresence(epoch, viewer)
            }
        }
        if (stream != null) {
            val agreed = stream.awaitAgreement(openDeadlineMs) {
                synchronized(lock) { closing || backgrounded || myIntent != lifecycleIntent }
            }
            if (synchronized(lock) { closing || backgrounded || myIntent != lifecycleIntent }) return
            when (agreed) {
                PresentStream.Link.LIVE -> {}
                PresentStream.Link.NEEDS_UPDATE -> {
                    onStreamLinkChanged(PresentStream.Link.NEEDS_UPDATE)
                    return
                }
                PresentStream.Link.ENDED -> {
                    onStreamLinkChanged(PresentStream.Link.ENDED)
                    return
                }
                else -> {
                    // не дождались hello за дедлайн открытия
                    if (synchronized(lock) { !closing && !backgrounded && myIntent == lifecycleIntent && openAttempt == attempt }) {
                        _state.value = Phase.Failed(UiText.of(R.string.open_timeout))
                    }
                    return
                }
            }
        }
        var pausedViewer: String? = null
        var pausedConn: HostConnection? = null
        val shouldAttach = synchronized(lock) {
            if (closing || backgrounded || myIntent != lifecycleIntent) false
            // если экран успел уйти в ON_PAUSE или под замок во время renewPresence/hello — снимаем аренду и ждём следующего resume
            else if (!reclaimGate()) {
                backgrounded = true
                resumeClaim = claim
                resumeReclaim = reclaim
                presenceEpoch++
                presenceOk = false
                pausedViewer = currentViewer
                currentViewer = null
                pausedConn = conn
                false
            }
            // TakenBack сохраняется до явного «Забрать» (iOS PaneSession.resume)
            else _state.value == Phase.Opening || _state.value is Phase.Reconnecting
        }
        if (pausedViewer != null) clearViewerBounded(pausedConn, pausedViewer)
        if (!shouldAttach) return
        openAttachOnLifecycle(claim = claim, reclaim = reclaim, failures = 0, myIntent = myIntent)
    }

    /** Отчёт о роли из эмулятора (OSC 2 `zmx-role;…` без префикса). */
    fun onRoleReport(text: String) {
        val report = ZmxLead.parse(text) ?: return
        val change: LeadTracker.Change
        val serial: Int
        synchronized(lock) {
            if (closing || backgrounded) return
            val t = tracker ?: return
            change = t.apply(report)
            serial = attachSerial
            if (change is LeadTracker.Change.Role) answered = true
        }
        when (change) {
            LeadTracker.Change.None -> return
            LeadTracker.Change.Regained -> {
                // Live -> Live с большей generation (iOS PaneSession `.regained`): без Ctrl+L, страницы не трогаем
                val epoch = synchronized(lock) { (_inputEpoch.value + 1).also { _inputEpoch.value = it } }
                fireInputInvalidated(epoch)
                _regainCount.value = _regainCount.value + 1
                onRegained?.invoke()
                stream?.regained(token = serial)
            }
            is LeadTracker.Change.Role -> when (change.role) {
                ZmxLead.Role.LEADER -> {
                    _state.value = Phase.Live
                    stream?.setLeading(true, token = serial)
                    thread(isDaemon = true) {
                        waitLocked(redrawDelayMs) { closing || backgrounded || attachSerial != serial || _state.value != Phase.Live }
                        val stillThis = synchronized(lock) { !closing && !backgrounded && attachSerial == serial && _state.value == Phase.Live }
                        if (stillThis && agentNow(conn)) {
                            _redrawCount.value = _redrawCount.value + 1
                            onRedraw?.invoke()
                            val s = synchronized(lock) { session }
                            if (s != null) writeRaw(byteArrayOf(0x0c), s, checkEpoch = null)
                        }
                    }
                }
                ZmxLead.Role.FOLLOWER, ZmxLead.Role.UNOWNED -> {
                    val epoch = synchronized(lock) { (_inputEpoch.value + 1).also { _inputEpoch.value = it } }
                    fireInputInvalidated(epoch)
                    _state.value = Phase.TakenBack
                    stream?.setLeading(false, token = serial)
                }
            }
        }
    }

    /** «Забрать»: новый attach с захватом. */
    fun takeBack() {
        val old: HostConnection.Channel?
        val mine: Int
        val epoch: Int
        synchronized(lock) {
            if (closing || backgrounded) return
            if (stream?.link?.value == PresentStream.Link.NEEDS_UPDATE || _state.value == Phase.NeedsUpdate) return
            epoch = _inputEpoch.value + 1
            _inputEpoch.value = epoch
            attachSerial++
            pendingStreamAttach = null
            old = session
            session = null
            tracker = null
            lastClaim = true
            lastReclaim = null
            answered = false
            openAttempt++
            mine = lifecycleIntent
            _state.value = Phase.Opening
            lock.notifyAll()
        }
        fireInputInvalidated(epoch)
        runCatching {
            lifecycle.execute {
                val c = synchronized(lock) { conn }
                closeChannelsBounded(listOfNotNull(old), c)
                if (synchronized(lock) { closing || backgrounded || mine != lifecycleIntent }) return@execute
                if (stream != null && stream.link.value != PresentStream.Link.LIVE) {
                    openAttempt(claim = true, reclaim = null, myIntent = mine, isResume = true)
                } else {
                    openAttachOnLifecycle(claim = true, reclaim = null, failures = 0, myIntent = mine)
                }
            }
        }
    }

    /**
     * Фоновый уход (ON_STOP / блокировка, iOS `PaneSession.leaveForBackground`): мгновенно закрывает ввод
     * (без сетевых блокировок на UI-потоке), сохраняет reclaim-nonce и `TakenBack`, отзывает лид раньше отказа
     * от неотвеченного вопроса, снимает attach и старый viewer в пределах [leaveTimeoutMs] до закрытия соединения.
     */
    fun leaveForBackground() {
        val oldSession: HostConnection.Channel?
        val oldViewer: String?
        val mine: Int
        val epoch: Int
        synchronized(lock) {
            if (closing) return
            val wasBackgrounded = backgrounded
            mine = ++lifecycleIntent
            backgrounded = true
            _leaving.value = true
            pendingStreamAttach = null
            if (!wasBackgrounded) {
                val t = tracker
                resumeClaim = if (t != null) false else lastClaim
                resumeReclaim = t?.reclaimAfterDrop(lastClaim, lastReclaim) ?: lastReclaim
            }
            epoch = _inputEpoch.value + 1
            _inputEpoch.value = epoch
            presenceEpoch++
            presenceOk = false
            oldViewer = currentViewer
            currentViewer = null
            oldSession = session
            session = null
            tracker = null
            attachSerial++
            lock.notifyAll()
        }
        fireInputInvalidated(epoch)
        stream?.wakeWaiters()
        runCatching {
            lifecycle.execute {
                runLeaveCleanup(oldSession, oldViewer, closePermanently = false, leaveIntent = mine)
            }
        }
    }

    /**
     * Возврат на экран (ON_RESUME / разблокировка, iOS `PaneSession.resume`): ждёт завершения ухода в очереди
     * `lifecycle`, проверяет [canReclaim], открывает поток с новым viewer и возвращает лидерство по сохранённому nonce
     * (никогда не забирая `TakenBack`).
     */
    fun resume(canReclaim: () -> Boolean = { true }) {
        reclaimGate = canReclaim
        val myIntent = synchronized(lock) {
            if (closing) return
            lifecycleIntent
        }
        runCatching {
            lifecycle.execute {
                val params: Pair<Boolean, String?>? = synchronized(lock) {
                    if (closing || !backgrounded || myIntent != lifecycleIntent || !canReclaim()) return@synchronized null
                    if (!started) {
                        backgrounded = false
                        return@synchronized null
                    }
                    if (_state.value is Phase.Gone || _state.value == Phase.NeedsUpdate) {
                        backgrounded = false
                        return@synchronized null
                    }
                    backgrounded = false
                    if (_state.value == Phase.Live) {
                        _state.value = Phase.Reconnecting(UiText.of(R.string.link_dropped))
                    }
                    answered = false
                    lastClaim = resumeClaim
                    lastReclaim = resumeReclaim
                    resumeClaim to resumeReclaim
                }
                if (params != null) {
                    openAttempt(claim = params.first, reclaim = params.second, myIntent = myIntent, isResume = true)
                }
            }
        }
    }

    override fun write(data: ByteArray, offset: Int, count: Int) {
        val s: HostConnection.Channel?
        val epoch: Int
        synchronized(lock) {
            if (closing || backgrounded || _leaving.value || _state.value != Phase.Live || !presenceOk) return
            s = session
            epoch = _inputEpoch.value
        }
        if (s == null) return
        val bytes = data.copyOfRange(offset, offset + count)
        writeRaw(bytes, s, checkEpoch = epoch)
        onTyped?.invoke(bytes)
    }

    private fun writeRaw(bytes: ByteArray, expectedSession: HostConnection.Channel, checkEpoch: Int?) {
        runCatching {
            writer.execute {
                val ok = synchronized(lock) {
                    !closing && !backgrounded && !_leaving.value && session === expectedSession && _state.value == Phase.Live &&
                        (checkEpoch == null || _inputEpoch.value == checkEpoch)
                }
                if (!ok) return@execute
                runCatching { synchronized(expectedSession) { expectedSession.stdin.write(bytes); expectedSession.stdin.flush() } }
                    .onFailure { System.err.println("agdroid: ввод не ушёл: $it") } // без android.util.Log: класс гоняется в JVM-тестах
            }
        }
    }

    override fun resize(columns: Int, rows: Int) {
        // у панели в размере хоста размер вида на хост не уходит
        if (fixed != null) return
        cols = columns; this.rows = rows
        val s = synchronized(lock) {
            if (closing || backgrounded || _leaving.value || _state.value != Phase.Live) return
            session
        } ?: return
        runCatching { writer.execute { runCatching { s.resizePTY(columns, rows) } } }
    }

    /** Отпустить сессию навсегда: отзыв лида, отказ от неотвеченного вопроса, Ctrl+L агенту, снятие viewer и закрытие. */
    override fun close() {
        val oldSession: HostConnection.Channel?
        val oldViewer: String?
        val mine: Int
        val epoch: Int
        synchronized(lock) {
            if (closing) return
            closing = true
            mine = ++lifecycleIntent
            _leaving.value = true
            pendingStreamAttach = null
            epoch = _inputEpoch.value + 1
            _inputEpoch.value = epoch
            presenceEpoch++
            presenceOk = false
            oldViewer = currentViewer
            currentViewer = null
            oldSession = session
            session = null
            tracker = null
            attachSerial++
            lock.notifyAll()
        }
        fireInputInvalidated(epoch)
        stream?.wakeWaiters()
        runCatching {
            lifecycle.execute {
                runLeaveCleanup(oldSession, oldViewer, closePermanently = true, leaveIntent = mine)
            }
        }
    }

    /**
     * Закрывает SSH-каналы с жёстким стеночным таймаутом: если `session.close()` завис на отправке в sshlib,
     * рвёт сырой TCP-сокет соединения `owner` через `abort()`, чтобы очередь `lifecycle` не зависла.
     * Возвращает true, если все каналы закрылись штатно в пределах лимита.
     */
    private fun closeChannelsBounded(channels: List<HostConnection.Channel>, owner: HostConnection?): Boolean {
        if (channels.isEmpty()) return true
        val boundMs = minOf(leaveTimeoutMs, 1_000L).coerceAtLeast(100L)
        val done = java.util.concurrent.CountDownLatch(1)
        thread(name = "pane-attach-close", isDaemon = true) {
            try {
                channels.forEach { runCatching { it.close() } }
            } finally {
                done.countDown()
            }
        }
        val finished = try {
            done.await(boundMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            false
        }
        if (!finished) {
            owner?.abort()
            return false
        }
        return true
    }

    /** Закрывает соединение в пределах короткого таймаута, при подвисании или прерывании — рвёт сокет через `abort()`. */
    private fun closeConnectionBounded(c: HostConnection) {
        val boundMs = minOf(leaveTimeoutMs, 500L).coerceAtLeast(100L)
        val done = java.util.concurrent.CountDownLatch(1)
        thread(name = "pane-conn-close", isDaemon = true) {
            try {
                runCatching { c.close() }
            } finally {
                done.countDown()
            }
        }
        val finished = try {
            done.await(boundMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            false
        }
        if (!finished) c.abort()
    }

    /**
     * true — `--close` успел завершиться в пределах [leaveTimeoutMs]; false — соединение подвисло и закрывается через `abort()`.
     * При [fallbackConnect] = true (когда старое соединение уже было разорвано из-за зависания) открывает краткоживущее
     * соединение в пределах того же таймаута, чтобы аренда viewer не утекла на маке.
     */
    private fun clearViewerBounded(c: HostConnection?, viewer: String?, fallbackConnect: Boolean = false): Boolean {
        if (viewer == null) return true
        if (c == null && !fallbackConnect) return true
        val boundMs = minOf(leaveTimeoutMs, 5_000L).coerceAtLeast(100L)
        val done = java.util.concurrent.CountDownLatch(1)
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val tempConn = java.util.concurrent.atomic.AtomicReference<HostConnection?>()
        val worker = thread(name = "pane-presence-close", isDaemon = true) {
            try {
                val target = c ?: runCatching { connect() }.getOrNull()?.also {
                    if (cancelled.get()) { it.abort(); return@thread }
                    tempConn.set(it)
                    if (cancelled.get()) { tempConn.getAndSet(null)?.abort(); return@thread }
                } ?: return@thread
                runCatching { target.questionPresence(pane.identity, viewer, close = true, timeoutMs = boundMs) }
            } finally {
                // не очищаем tempConn до завершения закрытия, чтобы внешний таймаут всегда мог вызвать abort()
                tempConn.get()?.let { tc ->
                    if (cancelled.get()) tc.abort() else closeConnectionBounded(tc)
                }
                tempConn.set(null)
                done.countDown()
            }
        }
        if (!done.await(boundMs, TimeUnit.MILLISECONDS)) {
            cancelled.set(true)
            tempConn.getAndSet(null)?.abort()
            worker.interrupt()
            return false
        }
        return true
    }

    private fun runLeaveCleanup(oldSession: HostConnection.Channel?, oldViewer: String?, closePermanently: Boolean, leaveIntent: Int) {
        try {
            // 1. Поток презентации: отзыв лида → отказ только от неотвеченного вопроса → закрытие канала
            stream?.leave(permanent = closePermanently, timeoutMs = leaveTimeoutMs)
            // 2. Снятие attach (включая канал, если он успел установиться на этой же очереди) в пределах таймаута
            val latestSession = synchronized(lock) { session.also { session = null } }
            val c = synchronized(lock) { conn }
            val sessionsToClose = buildList {
                if (oldSession != null) add(oldSession)
                if (latestSession != null && latestSession !== oldSession) add(latestSession)
            }
            val closedAttachInTime = closeChannelsBounded(sessionsToClose, c)
            val usableConn = if (closedAttachInTime) c else null
            // 3. При окончательном закрытии сессии агенту на маке — Ctrl+L, чтобы перерисовался
            if (closePermanently && usableConn != null && pane.endpoint != null && agentNow(usableConn)) {
                Thread.sleep(1500)
                runCatching { usableConn.run(ZmxLead.typeCommand(pane), stdin = "\u000c", timeoutMs = 5000) }
            }
            // 4. Снять старый viewer в пределах жёсткого стеночного таймаута до закрытия соединения (02 §4 п.4);
            // fallbackConnect=true нужен, если старое соединение уже разорвал abort() (например, при уходе во время зависшего attach)
            val clearedInTime = clearViewerBounded(usableConn, oldViewer, fallbackConnect = true)
            // 5. Закрыть соединение в пределах таймаута; при подвисании abort() рвёт сырой TCP-сокет мгновенно
            val toClose = synchronized(lock) {
                if (conn === c) { conn = null; c } else null
            }
            if (toClose != null) {
                if (closedAttachInTime && clearedInTime) closeConnectionBounded(toClose)
                else toClose.abort()
            }
        } finally {
            synchronized(lock) {
                if (lifecycleIntent == leaveIntent || closing) _leaving.value = false
            }
            if (closePermanently) {
                writer.shutdown()
                lifecycle.shutdown()
            }
        }
    }

    /** Дождаться завершения текущих шагов в очереди жизненного цикла (для тестов без sleep). */
    @androidx.annotation.VisibleForTesting
    fun awaitLifecycleIdle(timeoutMs: Long = 5_000): Boolean =
        runCatching { lifecycle.submit {}.get(timeoutMs, TimeUnit.MILLISECONDS); true }.getOrDefault(false)

    private fun renewPresence(epoch: Int, viewer: String) {
        // как iOS (QuestionPresence/PaneSession.acknowledged): ввод открыт, пока последний ответ мака держит метку
        val ok = runCatching {
            val c = ensureConnection { synchronized(lock) { !closing && !backgrounded && presenceEpoch == epoch && currentViewer == viewer } } ?: return
            c.questionPresence(pane.identity, viewer)
        }.getOrDefault(false)
        synchronized(lock) {
            if (closing || backgrounded || presenceEpoch != epoch || currentViewer != viewer) return
            presenceOk = ok
        }
    }

    /** Соединение без удержания [lock] на сетевом вводе-выводе: UI-поток в `leaveForBackground()` никогда не ждёт сеть. */
    private fun ensureConnection(stillValid: () -> Boolean): HostConnection? = synchronized(connLock) {
        if (!stillValid()) return null
        val existing = synchronized(lock) { conn }
        if (existing != null && existing.isAlive()) {
            return if (stillValid()) existing else null
        }
        if (!stillValid()) return null
        val fresh = connect()
        val old: HostConnection?
        val keep = synchronized(lock) {
            if (!stillValid()) {
                old = null
                false
            } else {
                old = conn
                conn = fresh
                true
            }
        }
        if (!keep) {
            fresh.abort()
            return null
        }
        if (old != null && old !== fresh) old.abort()
        fresh
    }

    /** Агент в панели сейчас: подсказка из каталога или первая программа переднего плана на маке. */
    private fun agentNow(c: HostConnection?): Boolean {
        if (agent) return true
        c ?: return false
        val tree = runCatching { c.run(Remote.agtermctl("zmx tree --json"), timeoutMs = 5000).stdout }.getOrNull() ?: return false
        return ZmxLead.agentInForeground(tree, pane.daemon)
    }

    /**
     * Открытие attach строго на потоке `lifecycle`: оно сериализовано с [runLeaveCleanup], поэтому устаревший attach
     * не может уйти на мак после завершения ухода. Чтение stdout переносится в отдельный поток после `open()`.
     */
    private fun openAttachOnLifecycle(claim: Boolean, reclaim: String?, failures: Int, myIntent: Int) {
        val serial: Int
        val nonce = ZmxLead.newNonce()
        val t = LeadTracker(nonce)
        synchronized(lock) {
            if (closing || backgrounded || myIntent != lifecycleIntent) return
            if (stream != null) {
                when (stream.link.value) {
                    PresentStream.Link.LIVE -> {}
                    PresentStream.Link.CONNECTING -> {
                        // поток ещё договаривается об asks.only: не теряем переподключение, дождёмся LIVE
                        pendingStreamAttach = PendingAttach(claim, reclaim, failures, myIntent)
                        return
                    }
                    PresentStream.Link.NEEDS_UPDATE, PresentStream.Link.ENDED -> return
                }
            }
            pendingStreamAttach = null
            serial = ++attachSerial
            tracker = t
            lastClaim = claim
            lastReclaim = reclaim
            if (_state.value !is Phase.Reconnecting) _state.value = Phase.Opening
        }
        if (!grid(claim, reclaim, myIntent, serial)) return
        // повторная проверка прав и согласия asks.only строго перед отправкой attach (могли измениться за время grid/screen)
        var pausedViewer: String? = null
        var pausedConn: HostConnection? = null
        val pauseDeferred = synchronized(lock) {
            if (closing || backgrounded || myIntent != lifecycleIntent || serial != attachSerial) return
            if (!reclaimGate()) {
                backgrounded = true
                resumeClaim = claim
                resumeReclaim = reclaim
                presenceEpoch++
                presenceOk = false
                pausedViewer = currentViewer
                currentViewer = null
                pausedConn = conn
                tracker = null
                true
            } else if (stream != null) {
                when (stream.link.value) {
                    PresentStream.Link.LIVE -> false
                    PresentStream.Link.CONNECTING -> {
                        pendingStreamAttach = PendingAttach(claim, reclaim, failures, myIntent)
                        tracker = null
                        true
                    }
                    PresentStream.Link.NEEDS_UPDATE, PresentStream.Link.ENDED -> {
                        tracker = null
                        true
                    }
                }
            } else false
        }
        if (pausedViewer != null) clearViewerBounded(pausedConn, pausedViewer)
        if (pauseDeferred) return
        val stillValid = {
            synchronized(lock) {
                !closing && !backgrounded && myIntent == lifecycleIntent && serial == attachSerial &&
                    (stream == null || stream.link.value == PresentStream.Link.LIVE)
            } && reclaimGate()
        }
        if (!stillValid()) {
            deferIfPausedOrConnecting(claim, reclaim, failures, myIntent)
            return
        }
        val s = try {
            val c = ensureConnection(stillValid) ?: run {
                deferIfPausedOrConnecting(claim, reclaim, failures, myIntent)
                return
            }
            if (!stillValid()) {
                deferIfPausedOrConnecting(claim, reclaim, failures, myIntent)
                return
            }
            openChannelBounded(c, ZmxLead.attachCommand(pane, nonce, claim, reclaim), HostConnection.Pty(cols, rows), stillValid) ?: run {
                deferIfPausedOrConnecting(claim, reclaim, failures, myIntent)
                return
            }
        } catch (e: Exception) {
            // attach даже не открылся: повторяем с теми же параметрами вне очереди lifecycle
            return scheduleRetry(UiText.from(e), claim, reclaim, failures, myIntent, serial)
        }
        val kept = synchronized(lock) {
            if (closing || backgrounded || myIntent != lifecycleIntent || serial != attachSerial ||
                (stream != null && stream.link.value != PresentStream.Link.LIVE)
            ) false
            else {
                session = s
                true
            }
        }
        if (!kept) {
            closeChannelsBounded(listOf(s), synchronized(lock) { conn })
            deferIfPausedOrConnecting(claim, reclaim, failures, myIntent)
            return
        }
        // дедлайн открытия: без отчёта о роли за 10 с считаем, что не открылось
        thread(isDaemon = true) {
            waitLocked(openDeadlineMs) { closing || backgrounded || session !== s || t.role != null }
            val timedOutEpoch = synchronized(lock) {
                if (t.role == null && session === s && !closing && !backgrounded && myIntent == lifecycleIntent) {
                    val e = _inputEpoch.value + 1
                    _inputEpoch.value = e
                    _state.value = Phase.Failed(UiText.of(R.string.open_timeout))
                    e
                } else null
            }
            if (timedOutEpoch != null) {
                fireInputInvalidated(timedOutEpoch)
                stream?.setLeading(false, token = serial)
                runCatching { s.close() }
            }
        }
        thread(name = "pane-read", isDaemon = true) {
            readAttach(s, t, claim, reclaim, failures, myIntent, serial)
        }
    }

    /**
     * Открывает attach-канал с ограничением по [openDeadlineMs] и мгновенным выходом при уходе:
     * при отмене или таймауте `abort()` немедленно рвёт сырой TCP-сокет до того, как зависший `execCommand`
     * (например, в ожидании rekey) успеет отправить `attach`/`claim` на мак.
     */
    private fun openChannelBounded(
        c: HostConnection,
        command: String,
        pty: HostConnection.Pty,
        stillValid: () -> Boolean,
    ): HostConnection.Channel? {
        val opened = java.util.concurrent.atomic.AtomicReference<HostConnection.Channel?>()
        val error = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val finished = java.util.concurrent.atomic.AtomicBoolean(false)
        val abandoned = java.util.concurrent.atomic.AtomicBoolean(false)
        val cancelled = { abandoned.get() || !stillValid() }
        thread(name = "pane-channel-open", isDaemon = true) {
            try {
                if (cancelled()) return@thread
                val ch = c.open(command, pty, cancelled = cancelled)
                if (abandoned.get()) runCatching { ch.close() } else opened.set(ch)
            } catch (t: Throwable) {
                error.set(t)
            } finally {
                finished.set(true)
                synchronized(lock) { lock.notifyAll() }
            }
        }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(openDeadlineMs.coerceAtLeast(100L))
        synchronized(lock) {
            while (!finished.get() && stillValid()) {
                val left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                if (left <= 0) break
                runCatching { lock.wait(minOf(left, 100L)) }
            }
        }
        if (!finished.get()) {
            abandoned.set(true)
            val toClose = synchronized(lock) { if (conn === c) { conn = null; c } else null }
            // синхронный разрыв TCP-сокета до возврата: устаревший execCommand не сможет уйти по сети после ухода
            (toClose ?: c).abort()
            if (!stillValid()) return null
            throw java.net.SocketTimeoutException("attach open timed out")
        }
        if (abandoned.get() || !stillValid()) {
            opened.get()?.let { ch -> closeChannelsBounded(listOf(ch), c) }
            return null
        }
        error.get()?.let { throw it }
        return opened.get()
    }

    /**
     * Откат при ON_PAUSE (со снятием аренды, даже если зависшее соединение пришлось разорвать) или при падении
     * потока презентации в CONNECTING во время `ensureConnection()`/`openChannelBounded()`, чтобы переподключение не застряло.
     */
    private fun deferIfPausedOrConnecting(claim: Boolean, reclaim: String?, failures: Int, myIntent: Int) {
        var pausedViewer: String? = null
        var pausedConn: HostConnection? = null
        val retryNow = synchronized(lock) {
            if (closing || backgrounded || myIntent != lifecycleIntent) return
            tracker = null
            when {
                !reclaimGate() -> {
                    backgrounded = true
                    resumeClaim = claim
                    resumeReclaim = reclaim
                    presenceEpoch++
                    presenceOk = false
                    pausedViewer = currentViewer
                    currentViewer = null
                    pausedConn = conn
                    false
                }
                stream != null && stream.link.value == PresentStream.Link.CONNECTING -> {
                    pendingStreamAttach = PendingAttach(claim, reclaim, failures, myIntent)
                    false
                }
                stream != null && stream.link.value == PresentStream.Link.LIVE -> true
                else -> false
            }
        }
        if (pausedViewer != null) clearViewerBounded(pausedConn, pausedViewer, fallbackConnect = true)
        if (retryNow) {
            runCatching { lifecycle.execute { openAttachOnLifecycle(claim, reclaim, failures, myIntent) } }
        }
    }

    private fun readAttach(
        s: HostConnection.Channel,
        t: LeadTracker,
        claim: Boolean,
        reclaim: String?,
        failures: Int,
        myIntent: Int,
        serial: Int,
    ) {
        val tail = StringBuilder()
        try {
            val buf = ByteArray(16 * 1024)
            val input = s.stdout
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (synchronized(lock) { closing || backgrounded || serial != attachSerial }) break
                sink?.onBytes(buf.copyOf(n), n)
                tail.append(String(buf, maxOf(0, n - 256), minOf(n, 256), Charsets.UTF_8))
                if (tail.length > 512) tail.delete(0, tail.length - 256)
            }
        } catch (_: Exception) {}
        val exit = runCatching { s.waitForExitStatus(1000) }.getOrNull()
        runCatching { s.close() }
        val invalidatedEpoch = synchronized(lock) {
            if (session === s) session = null
            if (closing) { sink?.onExit(0); return }
            if (backgrounded || myIntent != lifecycleIntent || serial != attachSerial) return // ушли в фон или заменили attach
            if (_state.value is Phase.Failed || _state.value == Phase.NeedsUpdate) return
            (_inputEpoch.value + 1).also { _inputEpoch.value = it }
        }
        // attach оборвался или завершился: сбрасываем ввод только до invalidatedEpoch и отзываем лид по token
        fireInputInvalidated(invalidatedEpoch)
        stream?.setLeading(false, token = serial)
        when {
            tail.contains("agterm: remote session is gone") ->
                finishIfCurrent(Phase.Gone(UiText.of(R.string.session_gone)), myIntent, serial)
            exit != null ->
                finishIfCurrent(
                    Phase.Gone(if (exit == 0) UiText.of(R.string.session_ended) else UiText.of(R.string.session_ended_code, exit)),
                    myIntent,
                    serial,
                )
            // переподключение не делает claim, только reclaim (docs §3.4)
            else -> scheduleRetry(UiText.of(R.string.link_dropped), claim = false, reclaim = t.reclaimAfterDrop(claim, reclaim), failures = failures, myIntent = myIntent, expectedSerial = serial)
        }
    }

    /**
     * Сетка этого attach (iOS PaneSession.startAttach): с «Сохранять размер мака» — размер панели на хосте, иначе
     * телефона. Не прочитался — [Phase.SizeUnread] с отложенным захватом, false.
     */
    private fun grid(claim: Boolean, reclaim: String?, myIntent: Int, serial: Int): Boolean {
        if (!keepHostSize() || phoneSize || pane.endpoint == null) {
            if (fixed != null) { fixed = null; sink?.onGrid(0, 0) }
            return true
        }
        val stillValid = { synchronized(lock) { !closing && !backgrounded && myIntent == lifecycleIntent && serial == attachSerial } }
        val host = runCatching {
            val c = ensureConnection(stillValid) ?: return false
            ZmxLead.screenGrid(c.run(ZmxLead.screenCommand(pane), timeoutMs = 5000).stdout)
        }.getOrNull()
        if (!stillValid()) return false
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
        val mine: Int
        val (claim, reclaim) = synchronized(lock) {
            if (closing || backgrounded || _state.value != Phase.SizeUnread) return
            mine = lifecycleIntent
            (pending ?: (true to null)).also {
                pending = null
                _state.value = Phase.Opening
            }
        }
        runCatching { lifecycle.execute { openAttachOnLifecycle(claim = claim, reclaim = reclaim, failures = 0, myIntent = mine) } }
    }

    /** «Открыть по размеру телефона» до конца этого открытия. */
    fun openAtPhoneSize() {
        phoneSize = true
        retrySize()
    }

    /** Отложенный повтор вне потока `lifecycle`, чтобы `leaveForBackground()` не ждал backoff. */
    private fun scheduleRetry(reason: UiText, claim: Boolean, reclaim: String?, failures: Int, myIntent: Int, expectedSerial: Int) {
        val oldConn: HostConnection? = synchronized(lock) {
            if (closing || backgrounded || myIntent != lifecycleIntent || expectedSerial != attachSerial) return
            _state.value = Phase.Reconnecting(reason)
            lastClaim = claim
            lastReclaim = reclaim
            tracker = null
            conn.also { conn = null }
        }
        oldConn?.abort()
        thread(name = "pane-retry", isDaemon = true) {
            waitLocked(backoffMs(failures + 1)) { closing || backgrounded || myIntent != lifecycleIntent || expectedSerial != attachSerial }
            if (synchronized(lock) { closing || backgrounded || myIntent != lifecycleIntent || expectedSerial != attachSerial }) return@thread
            runCatching {
                lifecycle.execute {
                    if (synchronized(lock) { closing || backgrounded || myIntent != lifecycleIntent || expectedSerial != attachSerial }) return@execute
                    openAttachOnLifecycle(claim = claim, reclaim = reclaim, failures = failures + 1, myIntent = myIntent)
                }
            }
        }
    }

    private fun waitLocked(ms: Long, stop: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms.coerceAtLeast(1))
        synchronized(lock) {
            while (!stop()) {
                val left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                if (left <= 0) break
                runCatching { lock.wait(left) }
            }
        }
    }

    private fun finishIfCurrent(phase: Phase, expectedIntent: Int, expectedSerial: Int) {
        val current = synchronized(lock) {
            if (closing || backgrounded || expectedIntent != lifecycleIntent || expectedSerial != attachSerial) false
            else {
                _state.value = phase
                true
            }
        }
        if (current) sink?.onExit(0)
    }
}

fun HostConnection.isAlive(): Boolean = runCatching { run(Remote.agtermctl("version --json"), timeoutMs = 3000); true }.getOrDefault(false)
