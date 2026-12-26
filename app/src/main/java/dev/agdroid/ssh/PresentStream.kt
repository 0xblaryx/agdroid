package dev.agdroid.ssh

import dev.agdroid.core.AskForm
import dev.agdroid.core.PageSource
import dev.agdroid.core.Presentation
import dev.agdroid.core.Presentation.Frame
import dev.agdroid.core.PresentationPage
import dev.agdroid.core.Remote
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Поток презентации одной сессии (docs/protocol/02, 04 §3; iOS `Terminal/PaneSession.swift`): телефон — активное
 * зеркало. Сообщает маку, какую панель ведёт (`lead.report`), получает вопросы с кнопками и страницы поверх панели.
 * Порядок при уходе (02 §4 п.3): отзыв лида → отказ только от неотвеченного вопроса → закрыть поток.
 */
class PresentStream(
    private val connect: () -> HostConnection,
    private val session: String,
    private val pane: String,
    private val silenceMs: Long = 30_000,
    private val backoffMs: (Int) -> Long = { n -> (1000L shl (n - 1).coerceIn(0, 5)).coerceAtMost(30_000) },
) : AutoCloseable {
    enum class Link { CONNECTING, LIVE, NEEDS_UPDATE, ENDED }

    private val _link = MutableStateFlow(Link.CONNECTING)
    val link: StateFlow<Link> = _link
    /** Вопрос на экране (только пока ведём панель). */
    private val _ask = MutableStateFlow<Presentation.Ask?>(null)
    val ask: StateFlow<Presentation.Ask?> = _ask
    /** Ответ отправлен: карточка пишет «Ответ отправлен» и ждёт, пока мак её снимет (ask.dismiss). */
    private val _sent = MutableStateFlow(false)
    val sent: StateFlow<Boolean> = _sent
    /** Панель HUD мака над этой панелью (как iPhone, `PaneSession.hud`): пока поток жив, ведёт телефон или нет. */
    private val _hud = MutableStateFlow<dev.agdroid.core.Hud?>(null)
    val hud: StateFlow<dev.agdroid.core.Hud?> = _hud
    /** Тема терминала мака; переживает переподключение, как в iOS (`appearance` хранится между attach). */
    private val _look = MutableStateFlow<dev.agdroid.core.HostLook?>(null)
    val look: StateFlow<dev.agdroid.core.HostLook?> = _look
    /** Статус агента сессии, как его шлёт мак (iOS `PaneSession.status`). */
    private val _status = MutableStateFlow<Presentation.Status?>(null)
    val status: StateFlow<Presentation.Status?> = _status
    /** Причины `status.clear`, уже отправленные за это открытие; новый статус снова разрешает все, кроме select. */
    private val cleared = mutableSetOf<String>()
    /** Страницы панели: слоты, состояние для мака, команды мака. */
    val pages = PanePages(connect, ::send) { !closing && !paused }

    /** Уведомление об изменении состояния потока (для согласования `asks.only` и конца сессии). */
    @Volatile var onLinkChanged: ((Link) -> Unit)? = null

    private val lock = Object()
    @Volatile private var closing = false
    @Volatile private var paused = false
    @Volatile private var runSerial = 0
    @Volatile private var out: OutputStream? = null
    @Volatile private var channel: HostConnection.Channel? = null
    /** Канал, закрытие которого забрал на себя `leave()`/`close()`: читатель не должен закрывать его до flush writer. */
    @Volatile private var leavingChannel: HostConnection.Channel? = null
    @Volatile private var conn: HostConnection? = null
    @Volatile private var watchdog: Thread? = null
    @Volatile var gen: Int? = null
        private set
    @Volatile private var leading = false
    /** Монотонный номер attach, владеющего лидерством: старый читатель не может снять лидерство нового attach. */
    private var leadToken = -1
    private var reported: List<String>? = null
    @Volatile private var lastFrame = System.currentTimeMillis()

    fun start() {
        val serial = synchronized(lock) {
            if (closing || runSerial > 0 && !paused) return
            paused = false
            ++runSerial
        }
        thread(name = "present", isDaemon = true) { run(0, serial) }
    }

    /** Повторный запуск потока после фонового ухода ([leave] с `permanent = false`). */
    fun restart() {
        var notifyLink: Link? = null
        val serial = synchronized(lock) {
            if (closing) return
            if (_link.value == Link.NEEDS_UPDATE || _link.value == Link.ENDED) return
            paused = false
            leading = false
            reported = null
            gen = null
            synchronized(cleared) { cleared.clear() }
            if (setLinkLocked(Link.CONNECTING)) notifyLink = Link.CONNECTING
            ++runSerial
        }
        notifyLink?.let { onLinkChanged?.invoke(it) }
        thread(name = "present", isDaemon = true) { run(0, serial) }
    }

    /** Ждёт первого hello (`LIVE` / `NEEDS_UPDATE` / `ENDED`) в пределах [timeoutMs] или до отмены. */
    fun awaitAgreement(timeoutMs: Long, isCancelled: () -> Boolean = { false }): Link? {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(1))
        synchronized(lock) {
            while (true) {
                val cur = _link.value
                if (cur != Link.CONNECTING) return cur
                if (closing || paused || isCancelled()) return null
                val leftMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                if (leftMs <= 0) return null
                runCatching { lock.wait(minOf(leftMs, 100L)) }
            }
        }
    }

    /** Разбудить ожидающих согласия (например, при уходе или отмене). */
    fun wakeWaiters() = synchronized(lock) { lock.notifyAll() }

    private fun run(failures: Int, serial: Int) {
        var fails = failures
        while (synchronized(lock) { !closing && !paused && runSerial == serial }) {
            val gate = Presentation.Gate()
            val batch = Presentation.PendingBatch()
            var wd: Thread? = null
            var localChannel: HostConnection.Channel? = null
            try {
                // не держим lock на сетевом isAlive()/connect(): иначе leave() с UI или lifecycle повис бы на мониторе
                val existing = synchronized(lock) {
                    if (closing || paused || runSerial != serial) return
                    conn
                }
                val c = if (existing != null && existing.isAlive()) existing else {
                    if (synchronized(lock) { closing || paused || runSerial != serial }) return
                    val fresh = connect()
                    var oldToClose: HostConnection? = null
                    val adopted = synchronized(lock) {
                        if (closing || paused || runSerial != serial) false
                        else {
                            val old = conn
                            conn = fresh
                            if (old != null && old !== fresh) oldToClose = old
                            true
                        }
                    }
                    // закрываем старое соединение вне lock, чтобы ON_STOP/wakeWaiters никогда не ждали монитор sshlib
                    oldToClose?.abort()
                    if (!adopted) { fresh.abort(); return }
                    fresh
                }
                val s = c.open(Remote.agtermctl(Presentation.cmd(session)), cancelled = {
                    synchronized(lock) { closing || paused || runSerial != serial }
                })
                localChannel = s
                val accepted = synchronized(lock) {
                    if (closing || paused || runSerial != serial) false
                    else {
                        channel = s
                        out = s.stdin
                        reported = null
                        gen = null
                        writeLocked(Presentation.hello())
                        true
                    }
                }
                if (!accepted) {
                    runCatching { s.close() }
                    return
                }
                lastFrame = System.currentTimeMillis()
                // сторож тишины; его будят (interrupt) на выходе из потока — это не ошибка
                wd = thread(name = "present-silence", isDaemon = true) {
                    try {
                        while (synchronized(lock) { channel === s && !closing && !paused && leavingChannel !== s }) {
                            Thread.sleep(minOf(1000, silenceMs))
                            // забираем владение каналом ПОД lock до разрыва соединения, чтобы leave() не пересекся со сторожем
                            val expiredConn = synchronized(lock) {
                                if (channel === s && !closing && !paused && leavingChannel !== s &&
                                    System.currentTimeMillis() - lastFrame > silenceMs
                                ) {
                                    channel = null; out = null; gen = null; reported = null
                                    if (conn === c) conn = null
                                    c
                                } else null
                            }
                            if (expiredConn != null) { expiredConn.abort(); break }
                        }
                    } catch (_: InterruptedException) {
                    }
                }
                watchdog = wd
                s.stdout.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        if (synchronized(lock) { closing || paused || runSerial != serial }) return
                        lastFrame = System.currentTimeMillis()
                        val f = Presentation.parse(line) ?: continue
                        if (!gate.accept(f)) continue
                        if (handle(f, batch, serial)) return // ended / needs_update
                    }
                }
            } catch (_: Exception) {
            } finally {
                wd?.interrupt() // при любом выходе, и после ended тоже
                val closeHere = synchronized(lock) {
                    if (watchdog === wd) watchdog = null
                    if (channel === localChannel) {
                        channel = null; out = null; gen = null; reported = null
                    }
                    localChannel != null && localChannel !== leavingChannel
                }
                if (closeHere) {
                    val ch = localChannel
                    thread(name = "present-chan-close", isDaemon = true) { runCatching { ch?.close() } }
                }
            }
            var notifyConnecting = false
            var waitMs = 0L
            val stop = synchronized(lock) {
                if (runSerial != serial) return
                dropAskLocked(refuse = false)
                _hud.value = null
                _status.value = null
                val done = closing || paused || _link.value == Link.NEEDS_UPDATE || _link.value == Link.ENDED
                if (!done) {
                    if (_link.value == Link.LIVE) fails = 0
                    notifyConnecting = setLinkLocked(Link.CONNECTING)
                    fails++
                    waitMs = backoffMs(fails)
                }
                done
            }
            // снимаем страницы из UI сразу и закрываем их каналы в фоне, чтобы подвисший page-serve не тормозил reconnect
            pages.takeDownAsync { runSerial == serial }
            if (notifyConnecting) onLinkChanged?.invoke(Link.CONNECTING)
            if (stop) return
            val until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMs.coerceAtLeast(1))
            val staleConn = synchronized(lock) {
                while (!closing && !paused && runSerial == serial) {
                    val left = TimeUnit.NANOSECONDS.toMillis(until - System.nanoTime())
                    if (left <= 0) break
                    runCatching { lock.wait(left) }
                }
                if (closing || paused || runSerial != serial) return
                conn
            }
            if (staleConn != null && !staleConn.isAlive()) {
                val drop = synchronized(lock) { if (conn === staleConn) { conn = null; staleConn } else null }
                drop?.abort()
            }
        }
    }

    private fun setLinkLocked(next: Link): Boolean {
        if (_link.value == next) return false
        _link.value = next
        lock.notifyAll()
        return true
    }

    /** true — поток окончен навсегда. */
    private fun handle(f: Frame, batch: Presentation.PendingBatch, serial: Int): Boolean {
        when (f) {
            is Frame.Hello -> {
                var notifyLink: Link? = null
                var closeOnUnsupported: HostConnection.Channel? = null
                val unsupported = synchronized(lock) {
                    if (closing || paused || runSerial != serial) return true
                    gen = f.gen
                    if ("asks.only" !in f.kinds) {
                        // старый мак маршрутизировал бы телефону overlay и pick, которые мы обязаны отклонять (02 §1.6)
                        dropAskLocked(refuse = false)
                        _hud.value = null
                        if (setLinkLocked(Link.NEEDS_UPDATE)) notifyLink = Link.NEEDS_UPDATE
                        closeOnUnsupported = channel
                        true
                    } else {
                        pages.enabled = Presentation.PAGE_KINDS.all { it in f.kinds }
                        pages.gen = f.gen
                        if (setLinkLocked(Link.LIVE)) notifyLink = Link.LIVE
                        reportLocked()
                        false
                    }
                }
                if (unsupported) {
                    if (closeOnUnsupported != null) {
                        thread(name = "present-unsup-close", isDaemon = true) { runCatching { closeOnUnsupported.close() } }
                    }
                    pages.takeDownAsync { runSerial == serial }
                    notifyLink?.let { onLinkChanged?.invoke(it) }
                    return true
                }
                notifyLink?.let { onLinkChanged?.invoke(it) }
            }
            is Frame.Ping -> synchronized(lock) { if (!closing && !paused && runSerial == serial) writeLocked(Presentation.ack(f.gen)) }
            is Frame.Ended -> {
                var notifyLink: Link? = null
                synchronized(lock) {
                    if (runSerial != serial) return true
                    dropAskLocked(refuse = false)
                    _hud.value = null
                    if (setLinkLocked(Link.ENDED)) notifyLink = Link.ENDED
                }
                pages.takeDownAsync { runSerial == serial }
                notifyLink?.let { onLinkChanged?.invoke(it) }
                return true
            }
            // remaining 0 — время мака уже вышло; свой таймер на остаток держит экран
            is Frame.HudShown -> _hud.value = f.hud?.takeIf { it.over(pane) && it.remaining != 0.0 }
            is Frame.Snapshot -> { _hud.value = f.hud?.takeIf { it.over(pane) && it.remaining != 0.0 }; status(f.status); _look.value = f.look }
            is Frame.LookChanged -> _look.value = f.look
            is Frame.StatusShown -> status(f.status)
            is Frame.AskRequest -> synchronized(lock) {
                if (closing || paused || runSerial != serial) return false
                val a = f.ask
                if (!leading || (a.pane != null && !a.pane.equals(pane, true)) || a.buttons.isEmpty()) {
                    gen?.let { writeLocked(Presentation.askRejected(it, a)) }
                } else { _sent.value = false; _ask.value = a } // новый вопрос заменяет показанный
            }
            is Frame.AskDismiss -> synchronized(lock) {
                _ask.value?.let { a ->
                    if (a.id == f.id && a.owner == f.owner && (f.offer == null || f.offer == a.offer)) { _ask.value = null; _sent.value = false }
                }
            }
            is Frame.PageRequest -> {
                val active = { !closing && !paused && runSerial == serial }
                if (active()) pages.request(f, leading, pane, active)
            }
            is Frame.PageClose -> pages.closeFromOrigin(f.page, f.reason)
            is Frame.Command -> pages.command(f.command)
            is Frame.PendingChunk -> batch.add(f)
            is Frame.PendingCommit -> batch.commit()?.forEach { if (handle(it, batch, serial)) return true }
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
        synchronized(lock) {
            if (!leading || paused || closing) return
            val g = gen ?: return
            if (reason != "interrupt" && !synchronized(cleared) { cleared.add(reason) }) return
            // select — про всю сессию, остальное — про эту панель
            writeLocked(Presentation.statusClear(g, reason, pane.takeIf { reason != "select" }))
        }
    }

    /**
     * Телефон стал (или перестал быть) ведущим панели: отчёт маку; потеря лида отзывает лидерство и отказывает
     * только в неотвеченном вопросе, но оставляет страницы на месте (без ввода), как iOS `PaneSession.lostLead`.
     * [token] ограждает новый attach от запоздалого снятия лидерства старым потоком чтения.
     */
    fun setLeading(value: Boolean, token: Int? = null) {
        synchronized(lock) {
            if (token != null) {
                if (value) {
                    if (token < leadToken) return
                    leadToken = token
                } else {
                    if (leadToken != -1 && token != leadToken) return
                }
            }
            if (leading == value) return
            leading = value
            if (paused || closing) return
            if (!value) {
                reportLocked() // сначала отзыв, потом отказ: иначе мак отдал бы вопрос обратно нам же
                dropAskLocked(refuse = true)
            } else {
                reportLocked()
            }
        }
    }

    /**
     * Возврат лидерства с большей generation при Live -> Live (iOS `PaneSession` `.regained`):
     * отзыв лидерства → отказ от устаревшего неотвеченного вопроса → повторный отчёт о лидерстве; страницы не трогаем.
     */
    fun regained(token: Int? = null) {
        synchronized(lock) {
            if (token != null && leadToken != -1 && token != leadToken) return
            if (!leading || paused || closing) return
            val g = gen ?: return
            if (reported != emptyList<String>()) {
                reported = emptyList()
                writeLocked(Presentation.leadReport(g, emptyList()))
            }
            dropAskLocked(refuse = true)
            val leaders = listOf(pane)
            reported = leaders
            writeLocked(Presentation.leadReport(g, leaders))
        }
    }

    private fun reportLocked() {
        val g = gen ?: return
        val leaders = if (leading) listOf(pane) else emptyList()
        if (reported == leaders) return
        reported = leaders
        writeLocked(Presentation.leadReport(g, leaders))
        // панель готова к вводу с телефона: как iPhone на becameReady
        if (leading) {
            if (synchronized(cleared) { cleared.add("select") }) {
                writeLocked(Presentation.statusClear(g, "select", null))
            }
        }
    }

    /** Ответ (кнопка и форма, уже проверенные по правилам хоста); после него карточка ждёт ask.dismiss. */
    fun answer(ask: Presentation.Ask, answer: AskForm.Answer) {
        synchronized(lock) {
            if (_ask.value != ask || _sent.value || !leading || paused || closing) return
            val g = gen ?: return
            _sent.value = true
            writeLocked(Presentation.askResolve(g, ask, answer))
        }
    }

    /** HUD истёк по `remaining`: мак снимает его у себя сам и кадра может не прислать. */
    fun expireHud(hud: dev.agdroid.core.Hud) { _hud.compareAndSet(hud, null) }

    /** Вопрос истёк по `remaining`: снимаем без отказа (02 §2.7). */
    fun expire(ask: Presentation.Ask) = synchronized(lock) {
        if (_ask.value == ask) { _ask.value = null; _sent.value = false }
    }

    private fun dropAskLocked(refuse: Boolean) {
        val a = _ask.value ?: return
        val answered = _sent.value
        _ask.value = null; _sent.value = false
        // отвеченный вопрос не отдаём обратно: мак уже получил ответ
        if (refuse && !answered) gen?.let { writeLocked(Presentation.askRejected(it, a)) }
    }

    private fun send(line: String) = synchronized(lock) {
        if (!closing && !paused) writeLocked(line)
    }

    // один поток на все кадры: мак принимает status.clear только после lead.report, ask.rejected — после отзыва лида
    private val writer = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "present-write").apply { isDaemon = true } }

    private fun writeLocked(line: String) {
        val o = out ?: return
        runCatching { writer.execute { runCatching { synchronized(o) { o.write((line + "\n").toByteArray()); o.flush() } } } }
    }

    private class LeaveHandles(
        val flushed: java.util.concurrent.Future<*>?,
        val channel: HostConnection.Channel?,
        val conn: HostConnection?,
        val watchdog: Thread?,
        val notifyConnecting: Boolean,
    )

    private fun beginLeave(permanent: Boolean): LeaveHandles? = synchronized(lock) {
        if (closing) return null
        if (permanent) closing = true else paused = true
        runSerial++
        leading = false
        val g = gen
        if (g != null && out != null) {
            if (reported != emptyList<String>()) {
                reported = emptyList()
                writeLocked(Presentation.leadReport(g, emptyList()))
            }
            dropAskLocked(refuse = true)
        } else {
            _ask.value = null
            _sent.value = false
        }
        val flushed = runCatching { writer.submit {} }.getOrNull()
        val ch = channel
        val c = conn
        val wd = watchdog
        leavingChannel = ch
        channel = null; out = null; gen = null; reported = null; conn = null; watchdog = null
        // сразу будим сторож тишины до ожидания flush: иначе он мог бы закрыть канал поверх уходящих кадров
        wd?.interrupt()
        _hud.value = null
        _status.value = null
        val notifyConnecting = !permanent && _link.value != Link.NEEDS_UPDATE && _link.value != Link.ENDED && setLinkLocked(Link.CONNECTING)
        lock.notifyAll()
        LeaveHandles(flushed, ch, c, wd, notifyConnecting)
    }

    /**
     * Упорядоченный уход с панели (iOS `PaneSession.runLeave`): отзыв лидерства → отказ только от неотвеченного
     * вопроса → ожидание отправки в пределах [timeoutMs] → немедленное снятие страниц из UI и ограниченное закрытие
     * каналов/соединений (включая соединение `PanePages` с `abort()` при таймауте).
     */
    fun leave(permanent: Boolean = false, timeoutMs: Long = 3_000) {
        val h = beginLeave(permanent) ?: return
        if (h.notifyConnecting) onLinkChanged?.invoke(Link.CONNECTING)
        runCatching { h.flushed?.get(timeoutMs, TimeUnit.MILLISECONDS) }
        val detachedPages = pages.detachForClose()
        h.watchdog?.interrupt()
        val closeDone = java.util.concurrent.CountDownLatch(2)
        val pagesClosed = java.util.concurrent.atomic.AtomicBoolean(false)
        val linkClosed = java.util.concurrent.atomic.AtomicBoolean(false)
        thread(name = "present-close-pages", isDaemon = true) {
            try {
                detachedPages.first.forEach { s -> runCatching { s.client?.close() }; s.forward?.stop() }
                runCatching { detachedPages.second?.close() }
                pagesClosed.set(true)
            } finally {
                closeDone.countDown()
            }
        }
        thread(name = "present-close-io", isDaemon = true) {
            try {
                runCatching { h.channel?.close() }
                synchronized(lock) { if (leavingChannel === h.channel) leavingChannel = null }
                runCatching { h.conn?.close() }
                linkClosed.set(true)
            } finally {
                closeDone.countDown()
            }
        }
        if (!runCatching { closeDone.await(minOf(timeoutMs, 1_000L).coerceAtLeast(100L), TimeUnit.MILLISECONDS) }.getOrDefault(false)) {
            if (!pagesClosed.get()) detachedPages.second?.abort()
            if (!linkClosed.get()) h.conn?.abort()
        }
        if (permanent) writer.shutdown()
    }

    override fun close() {
        val h = beginLeave(permanent = true) ?: return
        if (h.notifyConnecting) onLinkChanged?.invoke(Link.CONNECTING)
        val detachedPages = pages.detachForClose()
        thread(name = "present-close", isDaemon = true) {
            runCatching { h.flushed?.get(3_000, TimeUnit.MILLISECONDS) }
            thread(name = "present-close-pages", isDaemon = true) {
                detachedPages.first.forEach { s -> runCatching { s.client?.close() }; s.forward?.stop() }
                detachedPages.second?.abort()
            }
            h.watchdog?.interrupt()
            runCatching { h.channel?.close() }
            synchronized(lock) { if (leavingChannel === h.channel) leavingChannel = null }
            runCatching { h.conn?.close() }
            writer.shutdown()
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
class PanePages(
    private val connect: () -> HostConnection,
    private val send: (String) -> Unit,
    private val canOpen: () -> Boolean = { true },
) {
    data class Shown(
        val page: PresentationPage, val offer: Int?, val slot: String, val client: PageServeClient?,
        val state: Presentation.PageState,
        /** Проброс dev-сервера: WebView грузит [PhoneForward.url], маку уходит адрес с его портом. */
        val forward: PhoneForward? = null,
    )

    @Volatile var enabled = false
    @Volatile var gen: Int = 0
    private val _shown = MutableStateFlow<List<Shown>>(emptyList())
    /** Открытые страницы, последняя — сверху. */
    val shown: StateFlow<List<Shown>> = _shown
    private val _commands = MutableSharedFlow<Presentation.PageCommand>(extraBufferCapacity = 16)
    val commands: SharedFlow<Presentation.PageCommand> = _commands
    private val lock = Object()
    private val connLock = Any()
    @Volatile private var conn: HostConnection? = null
    private var closeEpoch = 0

    private fun ensureConn(expectedEpoch: Int? = null, isActive: () -> Boolean = canOpen): HostConnection = synchronized(connLock) {
        val (existing, epoch) = synchronized(lock) {
            if (!isActive() || (expectedEpoch != null && closeEpoch != expectedEpoch)) return@synchronized (null to -1)
            conn to closeEpoch
        }
        if (epoch < 0) throw java.io.IOException("pages closed")
        if (existing != null && existing.isAlive()) {
            if (synchronized(lock) { !isActive() || closeEpoch != epoch }) throw java.io.IOException("pages closed")
            return existing
        }
        if (synchronized(lock) { !isActive() || closeEpoch != epoch }) throw java.io.IOException("pages closed")
        val fresh = connect()
        var stale = false
        val old = synchronized(lock) {
            if (!isActive() || closeEpoch != epoch) {
                stale = true
                null
            } else {
                conn.also { conn = fresh }
            }
        }
        if (stale) {
            fresh.abort()
            throw java.io.IOException("pages closed")
        }
        if (old != null && old !== fresh) old.abort()
        fresh
    }

    fun request(f: Frame.PageRequest, leading: Boolean, pane: String, isActive: () -> Boolean = canOpen) {
        fun reject(reason: String) { if (isActive()) send(Presentation.pageRejected(gen, f.pageId, f.offer, reason)) }
        val page = f.page
        val slot = f.pane ?: "session"
        when {
            !isActive() -> return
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
        val startEpoch = synchronized(lock) {
            if (!isActive()) return
            closeEpoch
        }
        val forward = (page.source as? PageSource.Forwarded)?.let { src ->
            PhoneForward.start(src.url) { host, port ->
                ensureConn(expectedEpoch = startEpoch, isActive = isActive).tunnel(host, port)
            } ?: return reject(if (dev.agdroid.core.ForwardedPage.of(src.url) == null) "invalid url" else "no free local port for the page's forward")
        }
        val first = Presentation.PageState(page.page, f.offer)
        val accepted = synchronized(lock) {
            if (!isActive() || closeEpoch != startEpoch) false
            else {
                _shown.value = _shown.value + Shown(page, f.offer, slot, null, first, forward)
                true
            }
        }
        if (!accepted) {
            forward?.stop()
            return
        }
        send(Presentation.pageState(gen, first)) // первый page.state — сразу, ещё до загрузки (04 §3.3.3)
        if (page.source.usesChannel) thread(name = "page-serve", isDaemon = true) {
            val client = try {
                ensureConn(expectedEpoch = startEpoch, isActive = isActive).pageServe(page.token) {
                    lost(page.page, expectedEpoch = startEpoch, expectedOffer = f.offer)
                }
            } catch (_: Exception) { null }
            if (client == null) return@thread lost(page.page, expectedEpoch = startEpoch, expectedOffer = f.offer)
            val attached = synchronized(lock) {
                val present = isActive() && closeEpoch == startEpoch && _shown.value.any { it.page.page == page.page && it.offer == f.offer }
                if (present) _shown.value = _shown.value.map { if (it.page.page == page.page && it.offer == f.offer) it.copy(client = client) else it }
                present
            }
            if (!attached) runCatching { client.close() }
        }
    }

    /**
     * Ссылка на loopback мака из терминала (iOS `PanePages.open`, #1327): страница поверх панели через проброс, как мак
     * открывает такую ссылку у себя. Браузер телефона искал бы адрес на самом телефоне. Мак о ней не знает: ни
     * `page.state`, ни `page.closed`. Новая ссылка сменяет прошлую. false — адрес не на loopback или порт не открылся.
     */
    fun openLink(url: String): Boolean {
        val linkEpoch = synchronized(lock) {
            if (!canOpen()) return false
            closeEpoch
        }
        val forward = PhoneForward.start(url) { host, port ->
            ensureConn(expectedEpoch = linkEpoch).tunnel(host, port)
        } ?: return false
        val id = java.util.UUID.randomUUID().toString()
        val page = PresentationPage(id, "", url, PageSource.Forwarded(url), javascript = true, navigation = true, browse = true, persistent = true)
        val old = synchronized(lock) {
            if (!canOpen() || closeEpoch != linkEpoch) return@synchronized null
            val last = _shown.value.filter { it.slot == LINK }
            _shown.value = _shown.value - last.toSet() + Shown(page, null, LINK, null, Presentation.PageState(id, null), forward)
            last
        }
        if (old == null) {
            forward.stop()
            return false
        }
        old.forEach { it.forward?.stop() }
        return true
    }

    private fun update(page: String, f: (Shown) -> Shown) = synchronized(lock) {
        _shown.value = _shown.value.map { if (it.page.page == page) f(it) else it }
    }

    private fun remove(page: String): Shown? {
        val s = synchronized(lock) {
            val found = _shown.value.firstOrNull { it.page.page == page } ?: return null
            _shown.value = _shown.value - found
            found
        }
        runCatching { s.client?.close() }
        s.forward?.stop()
        return s
    }

    /** Файл страницы с мака; ждёт канал, пока он поднимается. */
    fun fetch(page: String, path: String, timeoutMs: Long = 30_000): PageServeClient.Response =
        withClient(page, timeoutMs) { c, left -> c.fetch(path, left) }

    /** Запрос страницы к маку ([PageServeClient.bridge]). */
    fun bridge(page: String, request: String): String =
        withClient(page, 30_000) { c, _ -> c.bridge(request) }

    /** Хвост лога страницы; null — файл не менялся. */
    fun tail(page: String, stamp: kotlinx.serialization.json.JsonObject?, timeoutMs: Long = 30_000): PageServeClient.LogRead? =
        withClient(page, timeoutMs) { c, left -> c.tail(stamp, left) }

    private fun <T> withClient(page: String, timeoutMs: Long, call: (PageServeClient, Long) -> T): T {
        val until = System.currentTimeMillis() + timeoutMs
        while (true) {
            val s = _shown.value.firstOrNull { it.page.page == page } ?: throw PageServeClient.Failed("page closed")
            val c = s.client
            if (c != null && !c.closed) return call(c, (until - System.currentTimeMillis()).coerceAtLeast(1000))
            if (System.currentTimeMillis() > until) throw PageServeClient.Failed("no channel")
            Thread.sleep(100)
        }
    }

    /** Ответ на текстовую команду: итог и состояние текста после неё. */
    fun result(page: String, seq: Int, ok: Boolean, text: String? = null, error: String? = null, state: dev.agdroid.core.TextState? = null) {
        val s = _shown.value.firstOrNull { it.page.page == page }
        send(Presentation.pageResult(gen, page, s?.offer, seq, ok, text, error, state))
    }

    /** Экран сообщает изменения (загрузка, заголовок, навигация, скрытие): маку уходит последнее состояние. */
    fun report(page: String, change: (Presentation.PageState) -> Presentation.PageState) {
        var out: Presentation.PageState? = null
        var link = false
        update(page) { s -> val n = change(s.state); if (n != s.state) out = n; link = s.slot == LINK; s.copy(state = n) }
        if (!link) out?.let { send(Presentation.pageState(gen, it)) }
    }

    fun command(c: Presentation.PageCommand) {
        if (_shown.value.none { it.page.page == c.page }) {
            // текстовую команду мак ждёт 5 с: без страницы отвечаем сразу (04 §3.3.6)
            if (c.isText) send(Presentation.pageResult(gen, c.page, null, c.seq, false, error = "page not shown"))
            return
        }
        _commands.tryEmit(c)
    }

    /** Команда применена экраном (или проигнорирована, как resize): эхо seq в `appliedSeq`. */
    fun applied(page: String, seq: Int) = report(page) { it.copy(appliedSeq = maxOf(it.appliedSeq, seq)) }

    /** Пользователь закрыл страницу «×». */
    fun closeByUser(page: String) { remove(page)?.takeIf { it.slot != LINK }?.let { send(Presentation.pageClosed(gen, page, it.offer)) } }

    fun closeFromOrigin(page: String, reason: String?) {
        remove(page)?.let { send(Presentation.pageClosed(gen, page, it.offer, reason)) }
    }

    /** Канал оборвался: мак один раз переоткроет страницу новым запросом (старый воркер не трогает новый offer/epoch). */
    private fun lost(page: String, expectedEpoch: Int? = null, expectedOffer: Int? = null) {
        val removed = synchronized(lock) {
            if (expectedEpoch != null && closeEpoch != expectedEpoch) return
            val found = _shown.value.firstOrNull {
                it.page.page == page && (expectedOffer == null || it.offer == expectedOffer)
            } ?: return
            _shown.value = _shown.value - found
            found
        }
        runCatching { removed.client?.close() }
        removed.forward?.stop()
        send(Presentation.pageClosed(gen, page, removed.offer, "channel-lost"))
    }

    /** Уход с панели или конец потока: снять всё молча. */
    fun takeDown() {
        val all = synchronized(lock) {
            closeEpoch++
            _shown.value.also { _shown.value = emptyList() }
        }
        all.forEach { s -> runCatching { s.client?.close() }; s.forward?.stop() }
    }

    /** Снять все страницы из UI сразу, закрыв их каналы и пробросы в фоновом потоке (не блокируя поток презентации). */
    fun takeDownAsync(isCurrent: () -> Boolean = { true }) {
        val all = synchronized(lock) {
            if (!isCurrent()) return
            closeEpoch++
            _shown.value.also { _shown.value = emptyList() }
        }
        if (all.isNotEmpty()) {
            thread(name = "pages-takedown", isDaemon = true) {
                all.forEach { s -> runCatching { s.client?.close() }; s.forward?.stop() }
            }
        }
    }

    /** Забирает список открытых страниц и ssh-соединение для ограниченного закрытия вне `lock`. */
    internal fun detachForClose(): Pair<List<Shown>, HostConnection?> = synchronized(lock) {
        closeEpoch++
        val all = _shown.value.also { _shown.value = emptyList() }
        val c = conn.also { conn = null }
        all to c
    }

    fun close() {
        val (all, c) = detachForClose()
        all.forEach { s -> runCatching { s.client?.close() }; s.forward?.stop() }
        runCatching { c?.close() }
    }

    companion object {
        /** Слот страницы, открытой ссылкой на телефоне. */
        const val LINK = "link"
    }
}
