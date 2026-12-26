package dev.agdroid.ssh

import com.trilead.ssh2.Session
import dev.agdroid.core.AskForm
import dev.agdroid.core.PageSource
import dev.agdroid.core.Presentation
import dev.agdroid.core.Presentation.Frame
import dev.agdroid.core.PresentationPage
import dev.agdroid.core.Remote
import dev.agdroid.core.UiText
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.OutputStream
import java.util.UUID
import kotlin.concurrent.thread

/**
 * Поток презентации одной сессии (docs/protocol/02, 04 §3): телефон — активное зеркало. Сообщает маку, какую
 * панель ведёт (`lead.report`), получает вопросы с кнопками и страницы поверх панели.
 * Порядок при уходе (02 §4 п.3): отзыв лида → отказ от неотвеченного вопроса → закрыть поток.
 */
class PresentStream(
    private val connect: () -> HostConnection,
    private val session: String,
    private val pane: String,
    private val silenceMs: Long = 30_000,
    private val backoffMs: (Int) -> Long = { n -> (1000L shl (n - 1).coerceIn(0, 5)).coerceAtMost(30_000) },
) : AutoCloseable {
    enum class Link { CONNECTING, LIVE, NEEDS_UPDATE, ENDED }
    data class AuthFailure(val reason: UiText, val stop: CatalogStream.StopReason)

    private val _link = MutableStateFlow(Link.CONNECTING)
    val link: StateFlow<Link> = _link
    private val _authFailure = MutableStateFlow<AuthFailure?>(null)
    /** Ошибка входа потока презентации (для показа кнопки «Повторить» даже при живом PTY). */
    val authFailure: StateFlow<AuthFailure?> = _authFailure
    /** Вопрос на экране (только пока ведём панель). */
    private val _ask = MutableStateFlow<Presentation.Ask?>(null)
    val ask: StateFlow<Presentation.Ask?> = _ask
    /** Ответ отправлен: карточка пишет «Ответ отправлен» и ждёт, пока мак её снимет (ask.dismiss). */
    private val _sent = MutableStateFlow(false)
    val sent: StateFlow<Boolean> = _sent
    /** Панель HUD мака над этой панелью (как iPhone, `PaneSession.hud`): пока поток жив, ведёт телефон или нет. */
    private val _hud = MutableStateFlow<dev.agdroid.core.Hud?>(null)
    val hud: StateFlow<dev.agdroid.core.Hud?> = _hud
    /** Статус агента сессии, как его шлёт мак (iOS `PaneSession.status`). */
    /** Тема терминала мака; переживает переподключение, как в iOS (`appearance` хранится между attach). */
    private val _look = MutableStateFlow<dev.agdroid.core.HostLook?>(null)
    val look: StateFlow<dev.agdroid.core.HostLook?> = _look
    private val _status = MutableStateFlow<Presentation.Status?>(null)
    val status: StateFlow<Presentation.Status?> = _status
    /** Причины `status.clear`, уже отправленные за это открытие; новый статус снова разрешает все, кроме select. */
    private val cleared = mutableSetOf<String>()
    /** Страницы панели: слоты, состояние для мака, команды мака. */
    val pages = PanePages(connect, ::send)

    private val lock = Object()
    @Volatile private var closing = false
    @Volatile private var authStop: CatalogStream.StopReason? = null
    private var runGen = 0L
    private var activeAbort: HostConnection.DialAbort? = null
    @Volatile private var out: OutputStream? = null
    @Volatile private var channel: Session? = null
    @Volatile private var conn: HostConnection? = null
    @Volatile var gen: Int? = null
        private set
    @Volatile private var leading = false
    private var reported: List<String>? = null
    @Volatile private var lastFrame = System.currentTimeMillis()

    /** Тестовые барьеры для проверки гонок при закрытии. */
    @Volatile internal var onBeforeCloseOnAuthFailure: (() -> Unit)? = null
    @Volatile internal var onBeforeCloseGracefulWrite: (() -> Unit)? = null
    @Volatile internal var closeGraceMs: Long = 300L

    fun start() {
        val myGen = synchronized(lock) { ++runGen }
        thread(name = "present", isDaemon = true) { run(myGen, 0) }
    }

    /**
     * Явный повтор после отказа ключа или подтверждения личности — работает и когда поток уже остановился
     * в [Link.ENDED], и когда повторяемый отказ презентации ещё в полёте ([Link.CONNECTING]): двигает [runGen],
     * чтобы запоздавший отказ старой попытки не перевёл живой терминал обратно в ENDED. При смене ключа хоста
     * не делает ничего. Не блокирует главный поток (закрытие сокета — в фоне).
     */
    fun retryAuth() {
        val toCloseConn: HostConnection?
        val toCloseCh: Session?
        val toAbort: HostConnection.DialAbort?
        val nextGen = synchronized(lock) {
            if (closing || authStop == CatalogStream.StopReason.HOST_KEY_CHANGED) return
            val curLink = _link.value
            if (curLink == Link.LIVE || curLink == Link.NEEDS_UPDATE) return
            if (curLink == Link.ENDED && authStop == null) return
            authStop = null
            _authFailure.value = null
            _link.value = Link.CONNECTING
            toAbort = activeAbort.also { activeAbort = null }
            toCloseConn = conn.also { conn = null }
            toCloseCh = channel.also { channel = null; out = null }
            gen = null
            reported = null
            (++runGen).also { lock.notifyAll() }
        }
        pages.resetAuthForRetry()
        if (toAbort != null || toCloseCh != null || toCloseConn != null) {
            thread(name = "present-retry-close", isDaemon = true) {
                runCatching { toAbort?.abort() }
                runCatching { toCloseCh?.close() }
                runCatching { toCloseConn?.close() }
            }
        }
        thread(name = "present-$nextGen", isDaemon = true) { run(nextGen, 0) }
    }

    private fun run(myGen: Long, failures: Int) {
        var fails = failures
        while (!closing && synchronized(lock) { myGen == runGen && authStop != CatalogStream.StopReason.HOST_KEY_CHANGED }) {
            val gate = Presentation.Gate()
            var watchdog: Thread? = null
            var openedChannel: Session? = null
            var myConn: HostConnection? = null
            try {
                val existing = synchronized(lock) {
                    if (myGen == runGen && authStop != CatalogStream.StopReason.HOST_KEY_CHANGED) conn else null
                }
                val c = existing?.takeIf { it.isAlive() }?.also { myConn = it } ?: run {
                    val abort = HostConnection.DialAbort()
                    val registered = synchronized(lock) {
                        if (closing || myGen != runGen || authStop == CatalogStream.StopReason.HOST_KEY_CHANGED) false
                        else { activeAbort = abort; true }
                    }
                    if (!registered) return
                    val fresh = try {
                        HostConnection.withAbort(abort) { connect() }
                    } finally {
                        synchronized(lock) { if (activeAbort === abort) activeAbort = null }
                    }
                    myConn = fresh
                    val adoptedConn = synchronized(lock) {
                        if (closing || myGen != runGen || authStop == CatalogStream.StopReason.HOST_KEY_CHANGED || abort.isAborted) {
                            null to true
                        } else {
                            conn.also { conn = fresh } to false
                        }
                    }
                    if (adoptedConn.second) {
                        runCatching { fresh.close() }
                        return
                    }
                    val prev = adoptedConn.first
                    if (prev != null && prev !== fresh) runCatching { prev.close() }
                    fresh
                }
                if (closing || synchronized(lock) { myGen != runGen || authStop == CatalogStream.StopReason.HOST_KEY_CHANGED }) return
                val s = c.open(Remote.agtermctl(Presentation.cmd(session)))
                val adopted = synchronized(lock) {
                    if (closing || myGen != runGen || authStop == CatalogStream.StopReason.HOST_KEY_CHANGED) false
                    else {
                        openedChannel = s
                        channel = s; out = s.stdin
                        reported = null; gen = null
                        true
                    }
                }
                if (!adopted) { runCatching { s.close() }; return }
                write(Presentation.hello())
                lastFrame = System.currentTimeMillis()
                // сторож тишины; его будят (interrupt) на выходе из потока — это не ошибка
                watchdog = thread(name = "present-silence", isDaemon = true) {
                    try {
                        while (channel === s && !closing && synchronized(lock) { myGen == runGen }) {
                            Thread.sleep(minOf(1000, silenceMs))
                            if (System.currentTimeMillis() - lastFrame > silenceMs) { runCatching { s.close() }; break }
                        }
                    } catch (_: InterruptedException) {
                    }
                }
                s.stdout.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        if (closing || synchronized(lock) { myGen != runGen || authStop == CatalogStream.StopReason.HOST_KEY_CHANGED }) return
                        lastFrame = System.currentTimeMillis()
                        val f = Presentation.parse(line) ?: continue
                        if (!gate.accept(f)) continue
                        if (handle(f, myGen)) return // ended
                    }
                }
            } catch (e: Exception) {
                if (e.waitsForUser()) {
                    val stop = when (e) {
                        is HostKeyMismatch -> CatalogStream.StopReason.HOST_KEY_CHANGED
                        is KeyRefused -> CatalogStream.StopReason.KEY_REFUSED
                        is PresenceNeeded -> e.stopReason()
                        else -> CatalogStream.StopReason.OTHER
                    }
                    val failure = AuthFailure(UiText.from(e), stop)
                    val toCloseConn: HostConnection?
                    val toCloseCh: Session?
                    val toAbort: HostConnection.DialAbort?
                    var mismatchToRetirePages: HostKeyMismatch? = null
                    // Атомарно публикуем остановку, _link = ENDED и отцепляем транспорт ДО освобождения lock,
                    // чтобы затянувшийся close() никогда не перезаписал более свежее состояние LIVE после Retry.
                    synchronized(lock) {
                        when {
                            closing -> {
                                toCloseConn = null; toCloseCh = null; toAbort = null
                            }
                            stop == CatalogStream.StopReason.HOST_KEY_CHANGED -> {
                                // Чужой ключ хоста атомарно останавливает всю презентацию, снимает Ask/HUD/статус
                                // и отцепляет транспорт, включая замещающее поколение и дочерние страницы.
                                authStop = stop
                                _authFailure.value = failure
                                runGen++
                                _link.value = Link.ENDED
                                _ask.value = null
                                _sent.value = false
                                _hud.value = null
                                _status.value = null
                                toAbort = activeAbort.also { activeAbort = null }
                                toCloseConn = conn.also { conn = null }
                                toCloseCh = channel.also { channel = null; out = null }
                                gen = null
                                reported = null
                                mismatchToRetirePages = e as? HostKeyMismatch
                                lock.notifyAll()
                            }
                            myGen == runGen -> {
                                authStop = stop
                                _authFailure.value = failure
                                _link.value = Link.ENDED
                                toAbort = activeAbort.also { activeAbort = null }
                                toCloseConn = if (myConn != null && conn === myConn) conn.also { conn = null }
                                    else if (myConn == null) conn.also { conn = null } else null
                                toCloseCh = if (openedChannel != null && channel === openedChannel) channel.also { channel = null; out = null } else null
                                gen = null
                                reported = null
                                lock.notifyAll()
                            }
                            else -> {
                                toCloseConn = null; toCloseCh = null; toAbort = null
                            }
                        }
                    }
                    toAbort?.let { runCatching { it.abort() } }
                    mismatchToRetirePages?.let { pages.failHostKey(it) }
                    onBeforeCloseOnAuthFailure?.invoke()
                    if (toCloseCh != null) runCatching { toCloseCh.close() }
                    if (toCloseConn != null) runCatching { toCloseConn.close() }
                    if (myConn != null && myConn !== toCloseConn) runCatching { myConn.close() }
                    return
                }
            } finally {
                watchdog?.interrupt() // при любом выходе, и после ended тоже
                if (openedChannel != null && synchronized(lock) { myGen != runGen }) {
                    runCatching { openedChannel.close() }
                }
            }
            val continueReconnect = synchronized(lock) {
                if (myGen != runGen || closing || authStop != null) {
                    false
                } else {
                    if (openedChannel == null || channel === openedChannel) {
                        channel = null; out = null
                    }
                    gen = null
                    true
                }
            }
            if (!continueReconnect) return
            pages.takeDown() // мак сам разберётся по уходу зрителя
            dropAsk(refuse = false)
            _hud.value = null
            _status.value = null
            val enterBackoff = synchronized(lock) {
                if (closing || myGen != runGen || authStop != null || _link.value == Link.NEEDS_UPDATE || _link.value == Link.ENDED) {
                    false
                } else {
                    if (_link.value == Link.LIVE) fails = 0
                    _link.value = Link.CONNECTING
                    true
                }
            }
            if (!enterBackoff) return
            fails++
            val waitMs = backoffMs(fails)
            synchronized(lock) {
                val deadline = System.nanoTime() + waitMs * 1_000_000L
                while (!closing && myGen == runGen && authStop == null) {
                    val left = (deadline - System.nanoTime()) / 1_000_000L
                    if (left <= 0) break
                    try { lock.wait(left) } catch (_: InterruptedException) { return }
                }
                if (closing || myGen != runGen || authStop != null) return
            }
            // Проверка живости соединения строго ВНЕ lock, чтобы Main-поток в retryAuth() никогда не ждал SSH I/O.
            val checkConn = synchronized(lock) { if (myGen == runGen && authStop == null) conn else null }
            if (checkConn != null && !checkConn.isAlive()) {
                val stale = synchronized(lock) { if (myGen == runGen && conn === checkConn) conn.also { conn = null } else null }
                runCatching { stale?.close() }
            }
        }
    }

    /** true — поток окончен навсегда. */
    private val batch = Presentation.PendingBatch()

    private fun handle(f: Frame, myGen: Long): Boolean {
        if (closing || synchronized(lock) { myGen != runGen || authStop == CatalogStream.StopReason.HOST_KEY_CHANGED }) return true
        when (f) {
            is Frame.Hello -> {
                if ("asks.only" !in f.kinds) {
                    val toClose = synchronized(lock) {
                        if (closing || myGen != runGen || authStop == CatalogStream.StopReason.HOST_KEY_CHANGED) return true
                        gen = f.gen
                        // старый мак маршрутизировал бы телефону overlay и pick, которые мы обязаны отклонять (02 §1.6)
                        _link.value = Link.NEEDS_UPDATE
                        channel
                    }
                    runCatching { toClose?.close() }
                    return true
                }
                val becameLive = synchronized(lock) {
                    if (closing || myGen != runGen || authStop == CatalogStream.StopReason.HOST_KEY_CHANGED) false
                    else {
                        gen = f.gen
                        pages.enabled = Presentation.PAGE_KINDS.all { it in f.kinds }
                        pages.gen = f.gen
                        _authFailure.value = null
                        _link.value = Link.LIVE
                        true
                    }
                }
                if (!becameLive) return true
                report()
            }
            is Frame.Ping -> write(Presentation.ack(f.gen))
            is Frame.Ended -> {
                val accepted = synchronized(lock) {
                    if (closing || myGen != runGen) false
                    else { _link.value = Link.ENDED; true }
                }
                if (accepted) { pages.takeDown(); dropAsk(refuse = false); _hud.value = null }
                return true
            }
            // remaining 0 — время мака уже вышло; свой таймер на остаток держит экран
            is Frame.HudShown -> synchronized(lock) {
                if (!closing && myGen == runGen && authStop != CatalogStream.StopReason.HOST_KEY_CHANGED) {
                    _hud.value = f.hud?.takeIf { it.over(pane) && it.remaining != 0.0 }
                }
            }
            is Frame.Snapshot -> synchronized(lock) {
                if (!closing && myGen == runGen && authStop != CatalogStream.StopReason.HOST_KEY_CHANGED) {
                    _hud.value = f.hud?.takeIf { it.over(pane) && it.remaining != 0.0 }
                    status(f.status)
                    _look.value = f.look
                }
            }
            is Frame.LookChanged -> synchronized(lock) {
                if (!closing && myGen == runGen && authStop != CatalogStream.StopReason.HOST_KEY_CHANGED) _look.value = f.look
            }
            is Frame.StatusShown -> synchronized(lock) {
                if (!closing && myGen == runGen && authStop != CatalogStream.StopReason.HOST_KEY_CHANGED) status(f.status)
            }
            is Frame.AskRequest -> {
                val a = f.ask
                if (!leading || (a.pane != null && !a.pane.equals(pane, true)) || a.buttons.isEmpty()) {
                    gen?.let { write(Presentation.askRejected(it, a)) }
                } else synchronized(lock) {
                    if (!closing && myGen == runGen && authStop != CatalogStream.StopReason.HOST_KEY_CHANGED) {
                        _sent.value = false; _ask.value = a // новый вопрос заменяет показанный
                    }
                }
            }
            is Frame.AskDismiss -> synchronized(lock) {
                _ask.value?.let { a ->
                    if (a.id == f.id && a.owner == f.owner && (f.offer == null || f.offer == a.offer)) { _ask.value = null; _sent.value = false }
                }
            }
            is Frame.PageRequest -> if (!closing && synchronized(lock) { myGen == runGen && authStop != CatalogStream.StopReason.HOST_KEY_CHANGED }) {
                pages.request(f, leading, pane)
            }
            is Frame.PageClose -> pages.closeFromOrigin(f.page, f.reason)
            is Frame.Command -> pages.command(f.command)
            is Frame.PendingChunk -> batch.add(f)
            is Frame.PendingCommit -> batch.commit()?.forEach { if (handle(it, myGen)) return true }
            is Frame.Other -> {}
        }
        return false
    }

    private fun status(next: Presentation.Status?) {
        if (next != _status.value) synchronized(cleared) { cleared.retainAll(setOf("select")) }
        _status.value = next
    }

    /**
     * Ввод с телефона (iOS `PaneSession.typed`): Ctrl+C — interrupt каждый раз, Enter — submit, остальное — key,
     * каждая причина один раз на открытие. Мак сам решает по своему правилу, гаснет ли метка.
     */
    fun typed(bytes: ByteArray) = clearStatus(when {
        bytes.size == 1 && bytes[0] == 0x03.toByte() -> "interrupt"
        bytes.size == 1 && bytes[0] == 0x0D.toByte() -> "submit"
        else -> "key"
    })

    private fun clearStatus(reason: String) {
        if (!leading) return
        val g = gen ?: return
        if (reason != "interrupt" && !synchronized(cleared) { cleared.add(reason) }) return
        // select — про всю сессию, остальное — про эту панель
        write(Presentation.statusClear(g, reason, pane.takeIf { reason != "select" }))
    }

    /** Телефон стал (или перестал быть) ведущим панели: отчёт маку; потеря лида — отказ от вопроса и снятие страниц. */
    fun setLeading(value: Boolean) {
        if (leading == value) return
        leading = value
        if (!value) {
            report() // сначала отзыв, потом отказ: иначе мак отдал бы вопрос обратно нам же
            dropAsk(refuse = true)
            pages.takeDown()
        } else report()
    }

    private fun report() {
        val g = gen ?: return
        val leaders = if (leading) listOf(pane) else emptyList()
        synchronized(lock) {
            if (reported == leaders) return
            reported = leaders
        }
        write(Presentation.leadReport(g, leaders))
        // панель готова к вводу с телефона: как iPhone на becameReady
        if (leading) clearStatus("select")
    }

    /** Ответ (кнопка и форма, уже проверенные по правилам хоста); после него карточка ждёт ask.dismiss. */
    fun answer(ask: Presentation.Ask, answer: AskForm.Answer) {
        if (_ask.value != ask || _sent.value) return
        val g = gen ?: return
        write(Presentation.askResolve(g, ask, answer))
        _sent.value = true
    }

    /** HUD истёк по `remaining`: мак снимает его у себя сам и кадра может не прислать. */
    fun expireHud(hud: dev.agdroid.core.Hud) { _hud.compareAndSet(hud, null) }

    /** Вопрос истёк по `remaining`: снимаем без отказа (02 §2.7). */
    fun expire(ask: Presentation.Ask) { if (_ask.value == ask) { _ask.value = null; _sent.value = false } }

    private fun dropAsk(refuse: Boolean) {
        val a = _ask.value ?: return
        val answered = _sent.value
        _ask.value = null; _sent.value = false
        // отвеченный вопрос не отдаём обратно: мак уже получил ответ
        if (refuse && !answered) gen?.let { write(Presentation.askRejected(it, a)) }
    }

    private fun send(line: String) = write(line)

    // один поток на все кадры: мак принимает status.clear только после lead.report, ask.rejected — после отзыва лида
    private val writer = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "present-write").apply { isDaemon = true } }

    private fun write(line: String) {
        val o = out ?: return
        runCatching { writer.execute { runCatching { synchronized(o) { o.write((line + "\n").toByteArray()); o.flush() } } } }
    }

    override fun close() {
        val g: Int?
        val o: OutputStream?
        val askToReject: Presentation.Ask?
        val toAbort: HostConnection.DialAbort?
        val toCloseCh: Session?
        val toCloseConn: HostConnection?
        synchronized(lock) {
            if (closing) return
            closing = true
            runGen++
            leading = false
            g = gen
            o = out
            askToReject = _ask.value?.takeIf { !_sent.value }
            toAbort = activeAbort.also { activeAbort = null }
            toCloseCh = channel.also { channel = null; out = null }
            toCloseConn = conn.also { conn = null }
            _ask.value = null
            _sent.value = false
            _hud.value = null
            _status.value = null
            lock.notifyAll()
        }
        // Сразу отзываем допуск страниц и будим ожидающих PanePages ДО любых сетевых записей/flush презентации!
        pages.close()
        writer.shutdown() // уже поставленные кадры уйдут, новые — нет
        thread(name = "present-close", isDaemon = true) {
            runCatching { toAbort?.abort() }
            if (g != null && o != null) {
                val graceful = thread(name = "present-close-graceful", isDaemon = true) {
                    runCatching {
                        onBeforeCloseGracefulWrite?.invoke()
                        synchronized(o) {
                            o.write((Presentation.leadReport(g, emptyList()) + "\n").toByteArray())
                            askToReject?.let { o.write((Presentation.askRejected(g, it) + "\n").toByteArray()) }
                            o.flush()
                        }
                    }
                }
                try {
                    graceful.join(closeGraceMs.coerceAtLeast(1L))
                } catch (_: InterruptedException) {
                }
                if (graceful.isAlive) graceful.interrupt()
            }
            // Закрываем сырой транспорт независимо от того, успела ли уйти прощальная запись.
            runCatching { toCloseConn?.close() }
            runCatching { toCloseCh?.close() }
        }
    }

    companion object {
        fun isUuid(s: String) = runCatching { UUID.fromString(s) }.isSuccess && s.length == 36
    }
}

/**
 * Страницы поверх панели (04 §3.4–3.5): слот «вся сессия» и слот панели, по одной странице. Принятие —
 * сразу `page.state` и канал `page-serve` по токену; закрытие — `page.closed`; команды мака применяет экран и
 * подтверждает [applied]. Уход с панели снимает страницы молча.
 */
class PanePages(private val connect: () -> HostConnection, private val send: (String) -> Unit) {
    data class Shown(
        val page: PresentationPage, val offer: Int?, val slot: String, val client: PageServeClient?,
        val state: Presentation.PageState,
        /** Проброс dev-сервера: WebView грузит [PhoneForward.url], маку уходит адрес с его портом. */
        val forward: PhoneForward? = null,
        /** Уникальный номер допуска слота, чтобы повторная выдача того же UUID не страдала от старого page-serve. */
        internal val admissionId: Long = 0L,
    )

    data class AdmittedCommand(val command: Presentation.PageCommand, val admissionId: Long)

    @Volatile var enabled = false
    @Volatile var gen: Int = 0
    private val _shown = MutableStateFlow<List<Shown>>(emptyList())
    /** Открытые страницы, последняя — сверху. */
    val shown: StateFlow<List<Shown>> = _shown
    private val _commands = MutableSharedFlow<Presentation.PageCommand>(extraBufferCapacity = 16)
    val commands: SharedFlow<Presentation.PageCommand> = _commands
    private val _admittedCommands = MutableSharedFlow<AdmittedCommand>(extraBufferCapacity = 16)
    internal val admittedCommands: SharedFlow<AdmittedCommand> = _admittedCommands
    private class PendingDial(val epoch: Long) {
        val done = java.util.concurrent.CountDownLatch(1)
        val abort = HostConnection.DialAbort()
        private val settled = java.util.concurrent.atomic.AtomicBoolean(false)
        @Volatile var conn: HostConnection? = null
        @Volatile var error: Throwable? = null

        fun settle(c: HostConnection?, e: Throwable?) {
            if (settled.compareAndSet(false, true)) {
                conn = c
                error = e
                done.countDown()
            }
        }
    }

    private val lock = Object()
    private var conn: HostConnection? = null
    private var pendingDial: PendingDial? = null
    /** Защёлка ошибки входа на общем транспорте страниц: WebView не перезапускает SSH на каждый сокет. */
    private var authError: Throwable? = null
    private var authEpoch = 0L
    private var nextAdmissionId = 0L
    private var closed = false

    /** Тестовые барьеры для проверки гонок без фиксированных sleep. */
    @Volatile internal var onDialJoined: (() -> Unit)? = null
    @Volatile internal var onPageServeDone: ((Long) -> Unit)? = null

    fun isAdmitted(page: String, admissionId: Long): Boolean = synchronized(lock) {
        !closed && authError !is HostKeyMismatch &&
            _shown.value.any { it.page.page == page && it.admissionId == admissionId }
    }

    /**
     * Смена ключа хоста в родительской презентации: атомарно защёлкивает [HostKeyMismatch], снимает страницы,
     * будит ожидающих и разрывает сырой SSH-транспорт и pre-adoption вход независимо от дочерних клиентов и пробросов.
     */
    fun failHostKey(e: HostKeyMismatch) {
        val (all, old, pending) = synchronized(lock) {
            authError = e
            authEpoch++
            val p = pendingDial.also { pendingDial = null }
            val c = conn.also { conn = null }
            val s = _shown.value.also { _shown.value = emptyList() }
            Triple(s, c, p)
        }
        pending?.settle(null, e)
        if (pending != null || old != null) {
            thread(name = "pages-mismatch-transport", isDaemon = true) {
                runCatching { pending?.abort?.abort() }
                runCatching { old?.close() }
            }
        }
        // Дочерние клиенты и пробросы закрываем независимо от транспорта и друг от друга: зависший writer не задержит соседей.
        all.forEach { s ->
            s.forward?.let { fw -> thread(name = "pages-mismatch-fwd", isDaemon = true) { runCatching { fw.stop() } } }
            s.client?.let { cl -> thread(name = "pages-mismatch-client", isDaemon = true) { runCatching { cl.close() } } }
        }
    }

    /**
     * Явное действие пользователя (Reload или новая ссылка): короткий замок без сетевого I/O, не блокирует Main.
     * Сразу отцепляет, будит ожидающих и прерывает сокет старого [PendingDial], чтобы старый userauth завершился.
     */
    fun resetAuthForRetry() {
        val superseded: PendingDial? = synchronized(lock) {
            if (authError is HostKeyMismatch) return
            authError = null
            authEpoch++
            pendingDial.also { pendingDial = null }
        }
        superseded?.settle(null, java.io.IOException("pages dial superseded"))
        if (superseded != null) {
            thread(name = "pages-retry-abort", isDaemon = true) { runCatching { superseded.abort.abort() } }
        }
    }

    /**
     * Общий SSH-транспорт страниц с single-flight дозвоном на эпоху [authEpoch]:
     * параллельные сокеты подресурсов ждут один активный вход вне [lock], а принятие соединения и защёлка
     * отказа привязаны строго к той эпохе, для которой начался дозвон.
     */
    private fun sharedConn(): HostConnection {
        while (true) {
            val existing: HostConnection?
            val waitFor: PendingDial?
            val myDial: PendingDial?
            synchronized(lock) {
                if (closed) throw java.io.IOException("pages closed")
                authError?.let { throw it }
                when {
                    conn != null -> {
                        existing = conn
                        waitFor = null
                        myDial = null
                    }
                    pendingDial != null && pendingDial!!.epoch == authEpoch -> {
                        existing = null
                        waitFor = pendingDial
                        myDial = null
                    }
                    else -> {
                        existing = null
                        waitFor = null
                        myDial = PendingDial(authEpoch).also { pendingDial = it }
                    }
                }
            }
            if (existing != null) {
                if (existing.isAlive()) {
                    val reusable = synchronized(lock) {
                        if (closed) throw java.io.IOException("pages closed")
                        authError?.let { throw it }
                        conn === existing
                    }
                    if (reusable) return existing
                    continue
                }
                val stale = synchronized(lock) { if (conn === existing) conn.also { conn = null } else null }
                runCatching { stale?.close() }
                continue
            }
            if (waitFor != null) {
                onDialJoined?.invoke()
                waitFor.done.await()
                waitFor.conn?.let { c ->
                    val usable = synchronized(lock) { !closed && authError == null && conn === c }
                    if (usable) return c
                }
                waitFor.error?.let { throw it }
                val stateErr = synchronized(lock) {
                    if (closed) java.io.IOException("pages closed") else authError
                }
                if (stateErr != null) throw stateErr
                continue
            }
            val dial = myDial!!
            try {
                val fresh = HostConnection.withAbort(dial.abort) { connect() }
                val adopted: Pair<HostConnection?, Throwable?> = synchronized(lock) {
                    if (pendingDial === dial) pendingDial = null
                    when {
                        closed -> null to java.io.IOException("pages closed")
                        authError is HostKeyMismatch -> null to authError
                        authEpoch != dial.epoch || dial.abort.isAborted -> null to java.io.IOException("pages dial superseded")
                        authError != null -> null to authError
                        conn != null -> conn to null
                        else -> {
                            conn = fresh
                            fresh to null
                        }
                    }
                }
                if (adopted.first !== fresh) runCatching { fresh.close() }
                dial.settle(adopted.first, adopted.second)
                return adopted.first ?: throw adopted.second!!
            } catch (e: Throwable) {
                synchronized(lock) {
                    if (pendingDial === dial) pendingDial = null
                    if (e.waitsForUser()) {
                        if (e is HostKeyMismatch || (authEpoch == dial.epoch && authError !is HostKeyMismatch)) {
                            authError = e
                        }
                    }
                }
                dial.settle(null, e)
                throw e
            }
        }
    }

    fun request(f: Frame.PageRequest, leading: Boolean, pane: String) {
        fun reject(reason: String) = send(Presentation.pageRejected(gen, f.pageId, f.offer, reason))
        val page = f.page
        val slot = f.pane ?: "session"
        val preBlocked = synchronized(lock) {
            when {
                closed -> "the phone left this pane"
                authError is HostKeyMismatch -> "host key mismatch"
                else -> null
            }
        }
        if (preBlocked != null) return reject(preBlocked)
        when {
            !leading -> return reject("the phone left this pane")
            f.pane != null && !f.pane.equals(pane, true) -> return reject("the pane is not shown on the phone")
            !PresentStream.isUuid(f.pageId) -> return reject("invalid page id")
            page == null -> return reject("malformed page")
            page.source is PageSource.Other -> return reject("the phone cannot show a ${(page.source as PageSource.Other).kind} page")
            (page.source as? PageSource.Url)?.url?.let { runCatching { java.net.URI(it).host }.getOrNull()?.lowercase()?.endsWith(".localhost") } == true ->
                return reject("a localhost name needs a forward")
            _shown.value.any { it.slot == slot } -> return reject("a page is already open there")
        }
        page!!
        val preAdmissionId = synchronized(lock) { ++nextAdmissionId }
        val forward = (page.source as? PageSource.Forwarded)?.let { src ->
            PhoneForward.start(src.url) { host, port ->
                val stillAdmitted = { isAdmitted(page.page, preAdmissionId) }
                if (!stillAdmitted()) throw java.io.IOException("page closed")
                val c = sharedConn()
                if (!stillAdmitted()) throw java.io.IOException("page closed")
                val t = c.tunnel(host, port, guard = stillAdmitted)
                if (!stillAdmitted()) {
                    runCatching { t.close() }
                    throw java.io.IOException("page closed")
                }
                t
            } ?: return reject(if (dev.agdroid.core.ForwardedPage.of(src.url) == null) "invalid url" else "no free local port for the page's forward")
        }
        val first = Presentation.PageState(page.page, f.offer)
        val admissionId = synchronized(lock) {
            if (closed || authError is HostKeyMismatch || _shown.value.any { it.slot == slot }) {
                0L
            } else {
                _shown.value = _shown.value + Shown(page, f.offer, slot, null, first, forward, admissionId = preAdmissionId)
                preAdmissionId
            }
        }
        if (admissionId == 0L) {
            forward?.stop()
            return reject("page not admitted")
        }
        send(Presentation.pageState(gen, first)) // первый page.state — сразу, ещё до загрузки (04 §3.3.3)
        if (page.source.usesChannel) thread(name = "page-serve", isDaemon = true) {
            try {
                val stillValid = { isAdmitted(page.page, admissionId) }
                val client = try {
                    if (!stillValid()) null
                    else sharedConn().pageServe(page.token, { lost(page.page, admissionId) }, guard = stillValid)
                } catch (_: Exception) { null }
                if (client == null) {
                    lost(page.page, admissionId)
                    return@thread
                }
                val attached = synchronized(lock) {
                    if (closed || authError is HostKeyMismatch) false
                    else if (_shown.value.none { it.page.page == page.page && it.admissionId == admissionId }) false
                    else {
                        _shown.value = _shown.value.map {
                            if (it.page.page == page.page && it.admissionId == admissionId) it.copy(client = client) else it
                        }
                        true
                    }
                }
                if (!attached) runCatching { client.close() }
            } finally {
                onPageServeDone?.invoke(admissionId)
            }
        }
    }

    /**
     * Ссылка на loopback мака из терминала (iOS `PanePages.open`, #1327): страница поверх панели через проброс, как мак
     * открывает такую ссылку у себя. Браузер телефона искал бы адрес на самом телефоне. Мак о ней не знает: ни
     * `page.state`, ни `page.closed`. Новая ссылка сменяет прошлую. false — адрес не на loopback, закрыт или mismatch.
     */
    fun openLink(url: String): Boolean {
        val allowed = synchronized(lock) {
            if (closed || authError is HostKeyMismatch) false else true
        }
        if (!allowed) return false
        resetAuthForRetry()
        if (synchronized(lock) { closed || authError is HostKeyMismatch }) return false
        val id = java.util.UUID.randomUUID().toString()
        val preAdmissionId = synchronized(lock) { ++nextAdmissionId }
        val forward = PhoneForward.start(url) { host, port ->
            val stillAdmitted = { isAdmitted(id, preAdmissionId) }
            if (!stillAdmitted()) throw java.io.IOException("page closed")
            val c = sharedConn()
            if (!stillAdmitted()) throw java.io.IOException("page closed")
            val t = c.tunnel(host, port, guard = stillAdmitted)
            if (!stillAdmitted()) {
                runCatching { t.close() }
                throw java.io.IOException("page closed")
            }
            t
        } ?: return false
        val page = PresentationPage(id, "", url, PageSource.Forwarded(url), javascript = true, navigation = true, browse = true, persistent = true)
        val (admitted, old) = synchronized(lock) {
            if (closed || authError is HostKeyMismatch) {
                false to emptyList()
            } else {
                val last = _shown.value.filter { it.slot == LINK }
                _shown.value = _shown.value - last.toSet() + Shown(page, null, LINK, null, Presentation.PageState(id, null), forward, admissionId = preAdmissionId)
                true to last
            }
        }
        if (!admitted) {
            forward.stop()
            return false
        }
        old.forEach { it.forward?.stop() }
        return true
    }

    private fun update(page: String, admissionId: Long? = null, f: (Shown) -> Shown) = synchronized(lock) {
        _shown.value = _shown.value.map {
            if (it.page.page == page && (admissionId == null || it.admissionId == admissionId)) f(it) else it
        }
    }

    private fun remove(page: String, expectedAdmissionId: Long? = null): Shown? {
        val s = synchronized(lock) {
            val found = _shown.value.firstOrNull {
                it.page.page == page && (expectedAdmissionId == null || it.admissionId == expectedAdmissionId)
            } ?: return null
            _shown.value = _shown.value - found
            found
        }
        runCatching { s.client?.close() }
        s.forward?.stop()
        return s
    }

    /** Файл страницы с мака; ждёт канал, пока он поднимается. */
    fun fetch(page: String, path: String, timeoutMs: Long = 30_000, admissionId: Long? = null): PageServeClient.Response =
        withClient(page, timeoutMs, admissionId) { c, left -> c.fetch(path, left) }

    /** Запрос страницы к маку ([PageServeClient.bridge]). */
    fun bridge(page: String, request: String, admissionId: Long? = null): String =
        withClient(page, 30_000, admissionId) { c, _ -> c.bridge(request) }

    /** Хвост лога страницы; null — файл не менялся. */
    fun tail(page: String, stamp: kotlinx.serialization.json.JsonObject?, timeoutMs: Long = 30_000, admissionId: Long? = null): PageServeClient.LogRead? =
        withClient(page, timeoutMs, admissionId) { c, left -> c.tail(stamp, left) }

    private fun <T> withClient(page: String, timeoutMs: Long, admissionId: Long? = null, call: (PageServeClient, Long) -> T): T {
        val until = System.currentTimeMillis() + timeoutMs
        while (true) {
            val s = _shown.value.firstOrNull {
                it.page.page == page && (admissionId == null || it.admissionId == admissionId)
            } ?: throw PageServeClient.Failed("page closed")
            val c = s.client
            if (c != null && !c.closed) return call(c, (until - System.currentTimeMillis()).coerceAtLeast(1000))
            if (System.currentTimeMillis() > until) throw PageServeClient.Failed("no channel")
            Thread.sleep(100)
        }
    }

    /** Ответ на текстовую команду: итог и состояние текста после неё. */
    fun result(page: String, seq: Int, ok: Boolean, text: String? = null, error: String? = null, state: dev.agdroid.core.TextState? = null, admissionId: Long? = null) {
        val s = _shown.value.firstOrNull { it.page.page == page && (admissionId == null || it.admissionId == admissionId) }
        if (admissionId != null && s == null) return
        send(Presentation.pageResult(gen, page, s?.offer, seq, ok, text, error, state))
    }

    /** Экран сообщает изменения (загрузка, заголовок, навигация, скрытие): маку уходит последнее состояние. */
    fun report(page: String, admissionId: Long? = null, change: (Presentation.PageState) -> Presentation.PageState) {
        var out: Presentation.PageState? = null
        var link = false
        update(page, admissionId) { s -> val n = change(s.state); if (n != s.state) out = n; link = s.slot == LINK; s.copy(state = n) }
        if (!link) out?.let { send(Presentation.pageState(gen, it)) }
    }

    fun command(c: Presentation.PageCommand) {
        val s = _shown.value.firstOrNull { it.page.page == c.page }
        if (s == null) {
            // текстовую команду мак ждёт 5 с: без страницы отвечаем сразу (04 §3.3.6)
            if (c.isText) send(Presentation.pageResult(gen, c.page, null, c.seq, false, error = "page not shown"))
            return
        }
        _commands.tryEmit(c)
        _admittedCommands.tryEmit(AdmittedCommand(c, s.admissionId))
    }

    /** Команда применена экраном (или проигнорирована, как resize): эхо seq в `appliedSeq`. */
    fun applied(page: String, seq: Int, admissionId: Long? = null) = report(page, admissionId) { it.copy(appliedSeq = maxOf(it.appliedSeq, seq)) }

    /** Пользователь закрыл страницу «×». */
    fun closeByUser(page: String, admissionId: Long? = null) {
        remove(page, admissionId)?.takeIf { it.slot != LINK }?.let { send(Presentation.pageClosed(gen, page, it.offer)) }
    }

    fun closeFromOrigin(page: String, reason: String?) {
        remove(page)?.let { send(Presentation.pageClosed(gen, page, it.offer, reason)) }
    }

    /** Канал оборвался: мак один раз переоткроет страницу новым запросом (только для своего admissionId). */
    private fun lost(page: String, expectedAdmissionId: Long) {
        remove(page, expectedAdmissionId)?.let { send(Presentation.pageClosed(gen, page, it.offer, "channel-lost")) }
    }

    /** Уход с панели или конец потока: снять всё молча. */
    fun takeDown() {
        val all = synchronized(lock) { _shown.value.also { _shown.value = emptyList() } }
        all.forEach { s -> runCatching { s.client?.close() }; s.forward?.stop() }
    }

    /** Финальное закрытие транспорта страниц: сразу ставит [closed], будит ожидающих и рвёт сырой транспорт независимо от детей. */
    fun close() {
        val (all, old, pending) = synchronized(lock) {
            closed = true
            authEpoch++
            val p = pendingDial.also { pendingDial = null }
            val c = conn.also { conn = null }
            val s = _shown.value.also { _shown.value = emptyList() }
            Triple(s, c, p)
        }
        pending?.settle(null, java.io.IOException("pages closed"))
        if (pending != null || old != null) {
            thread(name = "pages-close-transport", isDaemon = true) {
                runCatching { pending?.abort?.abort() }
                runCatching { old?.close() }
            }
        }
        all.forEach { s ->
            s.forward?.let { fw -> thread(name = "pages-close-fwd", isDaemon = true) { runCatching { fw.stop() } } }
            s.client?.let { cl -> thread(name = "pages-close-client", isDaemon = true) { runCatching { cl.close() } } }
        }
    }

    companion object {
        /** Слот страницы, открытой ссылкой на телефоне. */
        const val LINK = "link"
    }
}
