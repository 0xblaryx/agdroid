package dev.agdroid.ssh

import com.trilead.ssh2.Session
import dev.agdroid.R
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
import java.io.IOException
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicLong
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
    private val upgradeTimeoutMs: Long = 15_000,
    private val gracefulCloseMs: Long = 500,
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
    /** Статус агента сессии, как его шлёт мак (iOS `PaneSession.status`). */
    /** Тема терминала мака; переживает переподключение, как в iOS (`appearance` хранится между attach). */
    private val _look = MutableStateFlow<dev.agdroid.core.HostLook?>(null)
    val look: StateFlow<dev.agdroid.core.HostLook?> = _look
    private val _status = MutableStateFlow<Presentation.Status?>(null)
    val status: StateFlow<Presentation.Status?> = _status
    /** Причины `status.clear`, уже отправленные за это открытие; новый статус снова разрешает все, кроме select. */
    private val cleared = mutableSetOf<String>()
    /** Страницы панели: слоты, состояние для мака, команды мака. */
    val pages = PanePages(connect, ::send, SshForwardTransport(connect, upgradeTimeoutMs))

    private val lock = Object()
    @Volatile private var closing = false
    @Volatile private var out: OutputStream? = null
    @Volatile private var channel: Session? = null
    @Volatile private var conn: HostConnection? = null
    @Volatile private var dialScope: HostConnection.DialScope? = null
    @Volatile private var workerThread: Thread? = null
    @Volatile var gen: Int? = null
        private set
    @Volatile private var leading = false
    private var reported: List<String>? = null
    @Volatile private var lastFrame = System.currentTimeMillis()
    @Volatile internal var onWorkerExit: (() -> Unit)? = null

    fun start() {
        thread(name = "present", isDaemon = true) {
            workerThread = Thread.currentThread()
            try { run(0) } finally { workerThread = null; onWorkerExit?.invoke() }
        }
    }

    private fun run(failures: Int) {
        var fails = failures
        while (!closing) {
            val gate = Presentation.Gate()
            var watchdog: Thread? = null
            val scope = HostConnection.DialScope()
            try {
                val existing = synchronized(lock) {
                    if (closing) return
                    dialScope = scope
                    conn?.takeIf { it.isOpen }
                }
                val c = existing ?: HostConnection.withDialScope(scope) { connect() }
                val adopted = synchronized(lock) {
                    if (closing || scope.isCancelled) false
                    else { conn = c; true }
                }
                if (!adopted) {
                    thread(name = "present-conn-abort", isDaemon = true) { runCatching { c.close() } }
                    return
                }
                val s = c.open(
                    Remote.agtermctl(Presentation.cmd(session)),
                    beforeExec = { !closing && !scope.isCancelled },
                )
                val installed = synchronized(lock) {
                    if (closing || scope.isCancelled) false
                    else {
                        channel = s
                        out = s.stdin
                        reported = null
                        gen = null
                        if (dialScope === scope) dialScope = null
                        true
                    }
                }
                if (!installed) {
                    thread(name = "present-ch-abort", isDaemon = true) { runCatching { s.close() } }
                    return
                }
                write(Presentation.hello())
                lastFrame = System.currentTimeMillis()
                // сторож тишины; его будят (interrupt) на выходе из потока — это не ошибка
                watchdog = thread(name = "present-silence", isDaemon = true) {
                    try {
                        while (channel === s && !closing) {
                            Thread.sleep(minOf(1000, silenceMs))
                            if (System.currentTimeMillis() - lastFrame > silenceMs) { runCatching { s.close() }; break }
                        }
                    } catch (_: InterruptedException) {
                    }
                }
                s.stdout.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        lastFrame = System.currentTimeMillis()
                        val f = Presentation.parse(line) ?: continue
                        if (!gate.accept(f)) continue
                        if (handle(f)) return // ended
                    }
                }
            } catch (_: Exception) {
            } finally {
                synchronized(lock) { if (dialScope === scope) dialScope = null }
                watchdog?.interrupt() // при любом выходе, и после ended тоже
            }
            channel = null; out = null; gen = null
            pages.takeDown() // мак сам разберётся по уходу зрителя
            dropAsk(refuse = false)
            _hud.value = null
            _status.value = null
            if (closing || _link.value == Link.NEEDS_UPDATE || _link.value == Link.ENDED) return
            if (_link.value == Link.LIVE) fails = 0
            _link.value = Link.CONNECTING
            fails++
            try { Thread.sleep(backoffMs(fails)) } catch (_: InterruptedException) { return }
            synchronized(lock) { conn?.takeIf { !it.isOpen }?.let { runCatching { it.close() }; conn = null } }
        }
    }

    /** true — поток окончен навсегда. */
    private val batch = Presentation.PendingBatch()

    private fun handle(f: Frame): Boolean {
        when (f) {
            is Frame.Hello -> {
                gen = f.gen
                if ("asks.only" !in f.kinds) {
                    // старый мак маршрутизировал бы телефону overlay и pick, которые мы обязаны отклонять (02 §1.6)
                    _link.value = Link.NEEDS_UPDATE
                    runCatching { channel?.close() }
                    return true
                }
                pages.enabled = Presentation.PAGE_KINDS.all { it in f.kinds }
                pages.gen = f.gen
                _link.value = Link.LIVE
                report()
            }
            is Frame.Ping -> write(Presentation.ack(f.gen))
            is Frame.Ended -> { _link.value = Link.ENDED; pages.takeDown(); dropAsk(refuse = false); _hud.value = null; return true }
            // remaining 0 — время мака уже вышло; свой таймер на остаток держит экран
            is Frame.HudShown -> _hud.value = f.hud?.takeIf { it.over(pane) && it.remaining != 0.0 }
            is Frame.Snapshot -> { _hud.value = f.hud?.takeIf { it.over(pane) && it.remaining != 0.0 }; status(f.status); _look.value = f.look }
            is Frame.LookChanged -> _look.value = f.look
            is Frame.StatusShown -> status(f.status)
            is Frame.AskRequest -> {
                val a = f.ask
                if (!leading || (a.pane != null && !a.pane.equals(pane, true)) || a.buttons.isEmpty()) {
                    gen?.let { write(Presentation.askRejected(it, a)) }
                } else { _sent.value = false; _ask.value = a } // новый вопрос заменяет показанный
            }
            is Frame.AskDismiss -> _ask.value?.let { a ->
                if (a.id == f.id && a.owner == f.owner && (f.offer == null || f.offer == a.offer)) { _ask.value = null; _sent.value = false }
            }
            is Frame.PageRequest -> pages.request(f, leading, pane)
            is Frame.PageClose -> pages.closeFromOrigin(f.page, f.reason)
            is Frame.Command -> pages.command(f.command)
            is Frame.PendingChunk -> batch.add(f)
            is Frame.PendingCommit -> batch.commit()?.forEach { if (handle(it)) return true }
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

    /** Тестовый хук перед записью graceful-кадров в `close()` (проверка выхода при зависшем выводе SSH). */
    @Volatile internal var onBeforeCloseWrite: (() -> Unit)? = null
    /** Тестовый хук внутри `writer` (проверка реальной блокировки монитора вывода `out`). */
    @Volatile internal var onWriteEnter: (() -> Unit)? = null

    private fun write(line: String) {
        val o = out ?: return
        runCatching {
            writer.execute {
                runCatching {
                    synchronized(o) {
                        onWriteEnter?.invoke()
                        o.write((line + "\n").toByteArray())
                        o.flush()
                    }
                }
            }
        }
    }

    override fun close() {
        val scopeToCancel: HostConnection.DialScope?
        val g: Int?
        val o: OutputStream?
        val askToRefuse: Presentation.Ask?
        synchronized(lock) {
            if (closing) return
            closing = true
            leading = false
            scopeToCancel = dialScope
            g = gen
            o = out
            askToRefuse = _ask.value?.takeIf { !_sent.value }
            _ask.value = null
        }
        // Ставим завершающие кадры в тот же однопоточный writer ПОСЛЕ уже принятых (answer/lead.report),
        // чтобы graceful-выход никогда не обгонял поставленный ранее ответ и не терял его.
        if (g != null && o != null) {
            runCatching {
                writer.execute {
                    runCatching { onBeforeCloseWrite?.invoke() }
                    runCatching {
                        synchronized(o) {
                            o.write((Presentation.leadReport(g, emptyList()) + "\n").toByteArray())
                            askToRefuse?.let { o.write((Presentation.askRejected(g, it) + "\n").toByteArray()) }
                            o.flush()
                        }
                    }
                }
            }
        }
        writer.shutdown() // уже поставленные кадры и финальные кадры уйдут строго по очереди, новые — нет
        // Сразу отменяем незавершённый вход презентации и отзываем страницы/профили/ждущие пробросы
        scopeToCancel?.cancel()
        pages.close()
        thread(name = "present-close", isDaemon = true) {
            if (g != null && o != null) {
                runCatching { writer.awaitTermination(gracefulCloseMs.coerceAtLeast(1), java.util.concurrent.TimeUnit.MILLISECONDS) }
            }
            writer.shutdownNow()
            // Сначала рвём транспорт (сокет мимо монитора), чтобы разблокировать застрявший вывод и закрыть сессию мака
            runCatching { conn?.close() }
            runCatching { channel?.close() }
            workerThread?.interrupt()
        }
    }

    companion object {
        fun isUuid(s: String) = runCatching { UUID.fromString(s) }.isSuccess && s.length == 36
    }
}

/**
 * Транспорт проброса и обновления ключа хоста для forwarded-страниц.
 * По умолчанию — поверх SSH-соединения [HostConnection]; тесты на устройстве подставляют сценарный транспорт без sshd.
 */
interface ForwardTransport {
    interface Link {
        val isOpen: Boolean
        fun tunnel(host: String, port: Int): PhoneForward.Tunnel
        fun tunnel(
            host: String,
            port: Int,
            isAlive: () -> Boolean,
            registerWake: ((() -> Unit) -> (() -> Unit))? = null,
        ): PhoneForward.Tunnel = tunnel(host, port)
        fun upgradeKey(): Remote.KeyUpgrade
        /** Закрыть отцеплённый линк, как только завершится последний его полезный туннель (по умолчанию сразу). */
        fun retireWhenIdle() = close()
        fun close()
    }

    fun open(): Link
}

private class SshForwardTransport(
    private val connect: () -> HostConnection,
    private val upgradeTimeoutMs: Long = 15_000,
) : ForwardTransport {
    override fun open(): ForwardTransport.Link = SshLink(connect(), upgradeTimeoutMs)

    private class SshLink(private val conn: HostConnection, private val upgradeTimeoutMs: Long) : ForwardTransport.Link {
        override val isOpen: Boolean get() = conn.isOpen
        override fun tunnel(host: String, port: Int): PhoneForward.Tunnel = conn.tunnel(host, port)
        override fun tunnel(
            host: String,
            port: Int,
            isAlive: () -> Boolean,
            registerWake: ((() -> Unit) -> (() -> Unit))?,
        ): PhoneForward.Tunnel = conn.tunnel(host, port, isAlive, registerWake)
        override fun upgradeKey(): Remote.KeyUpgrade = conn.upgradeKey(upgradeTimeoutMs)
        override fun retireWhenIdle() = conn.retireWhenIdle()
        override fun close() { runCatching { conn.close() } }
    }
}

private class LinkForwardProhibited(val link: ForwardTransport.Link, cause: ForwardProhibited) : ForwardProhibited(cause)

/**
 * Страницы поверх панели (04 §3.4–3.5): слот «вся сессия» и слот панели, по одной странице. Принятие —
 * сразу `page.state` и канал `page-serve` по токену; закрытие — `page.closed`; команды мака применяет экран и
 * подтверждает [applied]. Уход с панели снимает страницы молча.
 */
class PanePages(
    private val connect: () -> HostConnection,
    private val send: (String) -> Unit,
    private val forwards: ForwardTransport = SshForwardTransport(connect),
) {
    data class Shown(
        val page: PresentationPage, val offer: Int?, val slot: String, val client: PageServeClient?,
        val state: Presentation.PageState,
        /** Проброс dev-сервера: WebView грузит [PhoneForward.url], маку уходит адрес с его портом. */
        val forward: PhoneForward? = null,
        /** Счётчик повторной загрузки после `phone upgrade` → `changed` и переподключения. */
        val forwardReload: Int = 0,
        /** Закреплённый отказ страницы (iOS `pinFailure`): перезагрузка и поздние события WebView его не снимают. */
        val pinnedError: UiText? = null,
        /** Уникальный номер открытия: отличает повторный offer того же UUID после закрытия от рекомпозиции той же страницы. */
        val instanceId: Long = nextInstanceId.incrementAndGet(),
    )

    /** Команда страницы, привязанная при получении к конкретному открытию (instanceId, offer, gen). */
    data class BoundCommand(val command: Presentation.PageCommand, val instanceId: Long, val offer: Int?, val gen: Int)

    private data class PageRef(val pageId: String, val forward: PhoneForward)

    private enum class LinkUpgradeOutcome { CHANGED_REDIAL_OK, FAILED }

    private class PendingOpen {
        val lock = Object()
        val dialScope = HostConnection.DialScope()
        @Volatile var completed = false
        @Volatile var link: ForwardTransport.Link? = null
        @Volatile var error: Throwable? = null
        /** Живые владельцы пробросов (токены страниц), ожидающие этого логина; пусто + 0 unscoped → логин отменяем. */
        val waiters = java.util.IdentityHashMap<Any, Int>()
        var unscopedWaiters = 0
        fun addWaiter(owner: Any?) {
            if (owner != null) waiters[owner] = (waiters[owner] ?: 0) + 1 else unscopedWaiters++
        }
        fun removeOneWaiter(owner: Any?) {
            if (owner != null) {
                val left = (waiters[owner] ?: 0) - 1
                if (left <= 0) waiters.remove(owner) else waiters[owner] = left
            } else {
                unscopedWaiters = (unscopedWaiters - 1).coerceAtLeast(0)
            }
        }
        fun hasWaiters(): Boolean = waiters.isNotEmpty() || unscopedWaiters > 0
    }

    private class PendingUpgrade {
        val affected = linkedSetOf<PageRef>()
        /** Активный `PendingOpen` ремонтного переподключения: поздние цели сразу добавляют сюда своего владельца. */
        var redialOpen: PendingOpen? = null
        val redialLateOwners = mutableListOf<Any>()
    }

    @Volatile var enabled = false
    @Volatile var gen: Int = 0
    @Volatile private var closed = false
    /** Сигнал завершения обработки `forward-upgrade` (для детерминированных барьеров в тестах без sleep). */
    @Volatile internal var onForwardUpgradeSettled: (() -> Unit)? = null
    /** Сигнал попадания страницы в активное обновление линка (для точных барьеров параллельного отказа). */
    @Volatile internal var onForwardRefusalJoined: ((String) -> Unit)? = null
    private class ForwardOwnerCancelledException : IOException("forward cancelled")

    /** Сигнал присоединения waiter-а к активному `PendingOpen` (детерминированный барьер тестов). */
    @Volatile internal var onForwardWaiterJoined: (() -> Unit)? = null
    /** Сигнал выхода отдельного `forward-dial` потока (проверка отмены общего логина/переподключения). */
    @Volatile internal var onForwardDialExit: (() -> Unit)? = null
    /** Тестовый хук между завершением redial и записью исхода в `runForwardUpgrade` (проверка гонки позднего B). */
    @Volatile internal var onBeforeUpgradeSettle: (() -> Unit)? = null
    /** Тестовый хук перед закрытием page-serve транспорта (позволяет проверить fence до EXEC при задержанном abort). */
    @Volatile internal var onBeforePageServeConnClose: (() -> Unit)? = null
    /** Тестовый хук выхода page-serve worker-потока. */
    @Volatile internal var onPageServeWorkerExit: ((Long) -> Unit)? = null
    /** Вместимость очереди текстовых команд на одно открытие (переопределяется в тестах переполнения). */
    @Volatile internal var textQueueCapacity: Int = TEXT_QUEUE_CAPACITY
    private val _shown = MutableStateFlow<List<Shown>>(emptyList())
    /** Открытые страницы, последняя — сверху. */
    val shown: StateFlow<List<Shown>> = _shown
    private val _commands = MutableSharedFlow<Presentation.PageCommand>(extraBufferCapacity = 16)
    val commands: SharedFlow<Presentation.PageCommand> = _commands
    /** Упорядоченный поток управляющих команд (`hide`/`show`/`reload*`/`back`/`forward`): не блокируется текстовым JS и не теряет кадры. */
    internal val controlCommands = kotlinx.coroutines.channels.Channel<BoundCommand>(kotlinx.coroutines.channels.Channel.UNLIMITED)
    /** Ограниченные очереди текстовых команд на каждое открытие (очищаются синхронно в `releasePages`). */
    private val textQueues = java.util.concurrent.ConcurrentHashMap<Long, kotlinx.coroutines.channels.Channel<BoundCommand>>()
    private val lock = Object()
    private val forwardLock = Object()
    private val pageServeConnLock = Object()
    // Каждый page-serve транспорт принадлежит конкретным открытиям (instanceId): отмена зависшего OPEN
    // одного слота не рвёт живого соседа, а при снятии последнего владельца транспорт сразу закрывается.
    private val pageServeOwners = java.util.IdentityHashMap<HostConnection, MutableSet<Long>>()
    private val admissionPageServeConn = mutableMapOf<Long, HostConnection>()
    private val admissionDialScopes = mutableMapOf<Long, HostConnection.DialScope>()
    private val pageCleanups = java.util.concurrent.ConcurrentHashMap<Long, java.util.concurrent.CopyOnWriteArrayList<() -> Unit>>()
    private var forwardLink: ForwardTransport.Link? = null
    /** Списанные из-за зависшего OPEN линки: их живые туннели соседей продолжают работать и закрываются при `close()`. */
    private val drainingForwardLinks = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<ForwardTransport.Link, Boolean>())
    private var pendingOpen: PendingOpen? = null
    private val liveForwardOwners = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>())
    private val forwardToOwner = java.util.IdentityHashMap<PhoneForward, Any>()
    private val ownerWakes = java.util.IdentityHashMap<Any, MutableSet<() -> Unit>>()
    private val activeUpgrades = java.util.IdentityHashMap<ForwardTransport.Link, PendingUpgrade>()
    private val settledLinkOutcomes = java.util.WeakHashMap<ForwardTransport.Link, LinkUpgradeOutcome>()
    private val upgradedForwards = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<PhoneForward, Boolean>())

    fun request(f: Frame.PageRequest, leading: Boolean, pane: String) {
        fun reject(reason: String) = send(Presentation.pageRejected(gen, f.pageId, f.offer, reason))
        val page = f.page
        val slot = f.pane ?: "session"
        when {
            closed || !leading -> return reject("the phone left this pane")
            f.pane != null && !f.pane.equals(pane, true) -> return reject("the pane is not shown on the phone")
            !PresentStream.isUuid(f.pageId) -> return reject("invalid page id")
            page == null -> return reject("malformed page")
            page.source is PageSource.Other -> return reject("the phone cannot show a ${(page.source as PageSource.Other).kind} page")
            (page.source as? PageSource.Url)?.url?.let { runCatching { java.net.URI(it).host }.getOrNull()?.lowercase()?.endsWith(".localhost") } == true ->
                return reject("a localhost name needs a forward")
            synchronized(lock) { _shown.value.any { it.slot == slot } } -> return reject("a page is already open there")
        }
        page!!
        val forward = (page.source as? PageSource.Forwarded)?.let { src ->
            startForward(page.page, src.url)
                ?: return reject(if (dev.agdroid.core.ForwardedPage.of(src.url) == null) "invalid url" else "no free local port for the page's forward")
        }
        val first = Presentation.PageState(page.page, f.offer)
        var rejectReason: String? = null
        var admitted: Shown? = null
        synchronized(lock) {
            when {
                closed -> rejectReason = "the phone left this pane"
                _shown.value.any { it.slot == slot } -> rejectReason = "a page is already open there"
                else -> {
                    val s = Shown(page, f.offer, slot, null, first, forward)
                    admitted = s
                    _shown.value = _shown.value + s
                }
            }
        }
        if (rejectReason != null) {
            if (forward != null) retireForwardOwner(forward)
            forward?.stop()
            return reject(rejectReason!!)
        }
        val instanceId = admitted!!.instanceId
        send(Presentation.pageState(gen, first)) // первый page.state — сразу, ещё до загрузки (04 §3.3.3)
        if (page.source.usesChannel) thread(name = "page-serve", isDaemon = true) {
            openPageServeForAdmission(instanceId, page.token)
        }
    }

    private fun isAdmissionActive(instanceId: Long): Boolean = synchronized(lock) {
        !closed && _shown.value.any { it.instanceId == instanceId }
    }

    internal fun isCurrentAdmission(instanceId: Long, expectedGen: Int): Boolean = synchronized(lock) {
        !closed && gen == expectedGen && _shown.value.any { it.instanceId == instanceId }
    }

    /** Привязывает финальную очистку (профиль, очередь команд) к снятию конкретного открытия, независимо от UI. */
    fun registerCleanup(instanceId: Long, cleanup: () -> Unit) {
        val runNow = synchronized(lock) {
            if (closed || _shown.value.none { it.instanceId == instanceId }) true
            else {
                pageCleanups.computeIfAbsent(instanceId) { java.util.concurrent.CopyOnWriteArrayList() } += cleanup
                false
            }
        }
        if (runNow) runCatching { cleanup() }
    }

    private fun closeConnAsync(c: HostConnection?) {
        if (c == null) return
        thread(name = "page-serve-conn-close", isDaemon = true) {
            runCatching { onBeforePageServeConnClose?.invoke() }
            runCatching { c.close() }
        }
    }

    private fun closeClientAsync(client: PageServeClient?) {
        if (client == null) return
        thread(name = "page-client-close", isDaemon = true) { runCatching { client.close() } }
    }

    /** Отвязывает открытие от его page-serve транспорта и закрывает транспорт, если владельцев больше нет. */
    private fun detachPageServeOwner(instanceId: Long) {
        val dialScope: HostConnection.DialScope?
        var toClose: HostConnection? = null
        synchronized(pageServeConnLock) {
            dialScope = admissionDialScopes.remove(instanceId)
            val c = admissionPageServeConn.remove(instanceId)
            if (c != null) {
                val owners = pageServeOwners[c]
                owners?.remove(instanceId)
                if (owners == null || owners.isEmpty()) {
                    pageServeOwners.remove(c)
                    toClose = c
                }
            }
        }
        dialScope?.cancel()
        closeConnAsync(toClose)
    }

    /**
     * Поднимает `page-serve` для конкретного [instanceId] на изолированном транспорте без сетевых ожиданий
     * под замками. Ограждает открытие до connect, после userauth, после SSH OPEN (до EXEC!) и при приёме клиента.
     */
    private fun openPageServeForAdmission(instanceId: Long, token: String) {
        val dialScope = HostConnection.DialScope()
        try {
            val registered = synchronized(pageServeConnLock) {
                if (!isAdmissionActive(instanceId)) false
                else {
                    admissionDialScopes[instanceId] = dialScope
                    true
                }
            }
            if (!registered) return

            val dialed = try {
                HostConnection.withDialScope(dialScope) { connect() }
            } catch (_: Exception) {
                null
            }
            if (dialed == null) {
                detachPageServeOwner(instanceId)
                lost(instanceId)
                return
            }

            val adopted = synchronized(pageServeConnLock) {
                if (dialScope.isCancelled || !isAdmissionActive(instanceId)) {
                    admissionDialScopes.remove(instanceId)
                    false
                } else {
                    admissionDialScopes.remove(instanceId)
                    admissionPageServeConn[instanceId] = dialed
                    pageServeOwners.getOrPut(dialed) { mutableSetOf() } += instanceId
                    true
                }
            }
            if (!adopted) {
                closeConnAsync(dialed)
                return
            }

            val opened = try {
                dialed.pageServe(
                    token = token,
                    beforeExec = {
                        // Ограждаем EXEC после возврата SSH OPEN, даже если асинхронный abort сокета ещё не успел
                        !closed && dialed.isOpen && isAdmissionActive(instanceId) &&
                            synchronized(pageServeConnLock) { admissionPageServeConn[instanceId] === dialed }
                    },
                    onClosed = { lost(instanceId) },
                )
            } catch (_: Exception) {
                null
            }
            if (opened == null) {
                detachPageServeOwner(instanceId)
                lost(instanceId)
                return
            }

            val kept = synchronized(lock) {
                if (closed || _shown.value.none { it.instanceId == instanceId }) false
                else {
                    _shown.value = _shown.value.map { if (it.instanceId == instanceId) it.copy(client = opened) else it }
                    true
                }
            }
            if (!kept) {
                closeClientAsync(opened)
                detachPageServeOwner(instanceId)
            }
        } finally {
            synchronized(pageServeConnLock) {
                if (admissionDialScopes[instanceId] === dialScope) admissionDialScopes.remove(instanceId)
            }
            onPageServeWorkerExit?.invoke(instanceId)
        }
    }

    /**
     * Ссылка на loopback мака из терминала (iOS `PanePages.open`, #1327): страница поверх панели через проброс, как мак
     * открывает такую ссылку у себя. Браузер телефона искал бы адрес на самом телефоне. Мак о ней не знает: ни
     * `page.state`, ни `page.closed`. Новая ссылка сменяет прошлую. false — адрес не на loopback или порт не открылся.
     */
    fun openLink(url: String): Boolean {
        if (closed) return false
        val id = java.util.UUID.randomUUID().toString()
        val forward = startForward(id, url) ?: return false
        val page = PresentationPage(id, "", url, PageSource.Forwarded(url), javascript = true, navigation = true, browse = true, persistent = true)
        var admitted = false
        val old = synchronized(lock) {
            if (closed) {
                emptyList()
            } else {
                admitted = true
                val last = _shown.value.filter { it.slot == LINK }
                _shown.value = _shown.value - last.toSet() + Shown(page, null, LINK, null, Presentation.PageState(id, null), forward)
                last
            }
        }
        if (!admitted) {
            retireForwardOwner(forward)
            forward.stop()
            return false
        }
        releasePages(old)
        return true
    }

    /** Тестовый доступ к single-flight ожиданию проброса для прямого наблюдения выхода waiter-потоков. */
    internal fun acquireForwardLinkForTest(): ForwardTransport.Link = currentForwardLink(owners = emptySet(), allowUnscoped = true)

    private fun anyOwnerAliveLocked(owners: Set<Any>, allowUnscoped: Boolean): Boolean =
        if (owners.isEmpty()) allowUnscoped else owners.any { it in liveForwardOwners }

    private fun registerOwnerWake(owner: Any, wake: () -> Unit): () -> Unit {
        val runNow = synchronized(forwardLock) {
            if (closed || owner !in liveForwardOwners) true
            else {
                ownerWakes.getOrPut(owner) { java.util.Collections.newSetFromMap(java.util.IdentityHashMap()) } += wake
                false
            }
        }
        if (runNow) runCatching { wake() }
        return {
            synchronized(forwardLock) {
                ownerWakes[owner]?.let { set ->
                    set.remove(wake)
                    if (set.isEmpty()) ownerWakes.remove(owner)
                }
            }
        }
    }

    /** Отзывает владельца проброса, будит его ожидания (логин и очередь tunnel) и отменяет общий логин, если живых желающих не осталось. */
    private fun retireForwardOwner(forward: PhoneForward) {
        var cancelScope: HostConnection.DialScope? = null
        var wakePending: PendingOpen? = null
        var wakesToRun: List<() -> Unit> = emptyList()
        synchronized(forwardLock) {
            val owner = forwardToOwner.remove(forward)
            if (owner != null) {
                liveForwardOwners.remove(owner)
                wakesToRun = ownerWakes.remove(owner)?.toList().orEmpty()
                val p = pendingOpen
                if (p != null) {
                    p.waiters.remove(owner)
                    wakePending = p
                    if (!p.hasWaiters()) {
                        pendingOpen = null
                        p.error = p.error ?: ForwardOwnerCancelledException()
                        p.completed = true
                        cancelScope = p.dialScope
                    }
                }
            }
        }
        wakesToRun.forEach { runCatching { it() } }
        wakePending?.let { synchronized(it.lock) { it.lock.notifyAll() } }
        cancelScope?.cancel()
    }

    /**
     * Single-flight получение или переподключение кешированного SSH-линка на выделенном `forward-dial` потоке:
     * все ожидающие страницы (включая инициатора и ремонтное переподключение) независимо отменяемы по [owners].
     * Как только последний живой владелец уходит, общий логин немедленно отменяется.
     */
    private fun currentForwardLink(
        owners: Set<Any>,
        allowUnscoped: Boolean = false,
        bindUpgrade: PendingUpgrade? = null,
    ): ForwardTransport.Link {
        while (true) {
            val wait: PendingOpen
            val registeredOwners: List<Any>
            var startDial: PendingOpen? = null
            var joinedExisting = false
            synchronized(forwardLock) {
                fun hasDemandLocked(): Boolean =
                    anyOwnerAliveLocked(owners, allowUnscoped) ||
                        bindUpgrade?.affected?.any { forwardToOwner[it.forward] in liveForwardOwners } == true
                if (closed || !hasDemandLocked()) throw ForwardOwnerCancelledException()
                val existing = forwardLink
                if (existing != null && existing.isOpen) return existing
                forwardLink = null
                val combined = linkedSetOf<Any>()
                owners.forEach { if (it in liveForwardOwners) combined += it }
                bindUpgrade?.affected?.forEach { ref -> forwardToOwner[ref.forward]?.takeIf { it in liveForwardOwners }?.let { combined += it } }
                registeredOwners = combined.toList()
                if (!allowUnscoped && registeredOwners.isEmpty()) throw ForwardOwnerCancelledException()
                val inflight = pendingOpen
                if (inflight != null) {
                    if (registeredOwners.isEmpty()) inflight.addWaiter(null)
                    else registeredOwners.forEach { inflight.addWaiter(it) }
                    wait = inflight
                    joinedExisting = true
                } else {
                    val created = PendingOpen()
                    if (registeredOwners.isEmpty()) created.addWaiter(null)
                    else registeredOwners.forEach { created.addWaiter(it) }
                    pendingOpen = created
                    wait = created
                    startDial = created
                }
                if (bindUpgrade != null) {
                    bindUpgrade.redialOpen = wait
                    bindUpgrade.redialLateOwners.clear()
                }
            }
            if (startDial != null) {
                val p = startDial!!
                thread(name = "forward-dial", isDaemon = true) {
                    try {
                        val opened = try {
                            HostConnection.withDialScope(p.dialScope) { forwards.open() }
                        } catch (e: Throwable) {
                            synchronized(forwardLock) {
                                if (pendingOpen === p) pendingOpen = null
                            }
                            p.error = p.error ?: e
                            p.completed = true
                            synchronized(p.lock) { p.lock.notifyAll() }
                            return@thread
                        }
                        val adopted = synchronized(forwardLock) {
                            val anyInterested = p.hasWaiters()
                            if (pendingOpen === p) pendingOpen = null
                            if (closed || p.error != null || p.dialScope.isCancelled || !anyInterested) false
                            else { forwardLink = opened; true }
                        }
                        if (!adopted) {
                            closeLinkAsync(opened)
                            p.error = p.error ?: IOException("pages closed")
                            p.completed = true
                            synchronized(p.lock) { p.lock.notifyAll() }
                            return@thread
                        }
                        p.link = opened
                        p.completed = true
                        synchronized(p.lock) { p.lock.notifyAll() }
                    } finally {
                        onForwardDialExit?.invoke()
                    }
                }
            }
            if (joinedExisting) onForwardWaiterJoined?.invoke()
            try {
                synchronized(wait.lock) {
                    while (!wait.completed) {
                        val keepWaiting = synchronized(forwardLock) {
                            !closed && (anyOwnerAliveLocked(owners, allowUnscoped) ||
                                bindUpgrade?.affected?.any { forwardToOwner[it.forward] in liveForwardOwners } == true)
                        }
                        if (!keepWaiting) break
                        wait.lock.wait(250)
                    }
                }
            } finally {
                var cancelScope: HostConnection.DialScope? = null
                synchronized(forwardLock) {
                    if (registeredOwners.isEmpty()) wait.removeOneWaiter(null)
                    else registeredOwners.forEach { wait.removeOneWaiter(it) }
                    if (bindUpgrade != null && bindUpgrade.redialOpen === wait) {
                        bindUpgrade.redialLateOwners.forEach { wait.removeOneWaiter(it) }
                        bindUpgrade.redialLateOwners.clear()
                        bindUpgrade.redialOpen = null
                    }
                    if (pendingOpen === wait && !wait.hasWaiters()) {
                        pendingOpen = null
                        wait.error = wait.error ?: ForwardOwnerCancelledException()
                        wait.completed = true
                        cancelScope = wait.dialScope
                    }
                }
                if (cancelScope != null) {
                    synchronized(wait.lock) { wait.lock.notifyAll() }
                    cancelScope!!.cancel()
                }
            }
            val live = synchronized(forwardLock) {
                val demand = anyOwnerAliveLocked(owners, allowUnscoped) ||
                    bindUpgrade?.affected?.any { forwardToOwner[it.forward] in liveForwardOwners } == true
                if (closed || !demand) throw ForwardOwnerCancelledException()
                wait.link?.takeIf { it === forwardLink && it.isOpen }
            }
            if (live != null) return live
            wait.error?.let { throw it }
        }
    }

    private fun ownersForPages(targets: List<PageRef>): Set<Any> = synchronized(forwardLock) {
        targets.mapNotNull { ref -> forwardToOwner[ref.forward]?.takeIf { it in liveForwardOwners } }.toSet()
    }

    private fun isCurrentForward(pageId: String, forward: PhoneForward): Boolean = synchronized(lock) {
        _shown.value.any { it.page.page == pageId && it.forward === forward }
    }

    /**
     * Слушатель проброса с обновлением ключа при `SSH_OPEN_ADMINISTRATIVELY_PROHIBITED` (iOS `PanePages.refused`).
     * Каждый отказ несёт отвергнувший линк: параллельные сокеты и страницы на одном линке склеиваются в одну команду,
     * а отказ уже нового линка сразу закрепляет ошибку на странице без повторного `phone upgrade`.
     */
    private fun startForward(pageId: String, url: String): PhoneForward? {
        val owner = Any()
        synchronized(forwardLock) { liveForwardOwners += owner }
        val isAlive = { synchronized(forwardLock) { !closed && owner in liveForwardOwners } }
        val created = PhoneForward.start(url, onRefused = { fw, err ->
            val rejected = (err as? LinkForwardProhibited)?.link ?: return@start
            onForwardProhibited(pageId, fw, rejected)
        }) { host, port ->
            while (true) {
                val link = currentForwardLink(setOf(owner))
                if (!isAlive()) throw IOException("page closed")
                try {
                    return@start link.tunnel(host, port, isAlive = isAlive, registerWake = { wake -> registerOwnerWake(owner, wake) })
                } catch (e: ForwardProhibited) {
                    throw LinkForwardProhibited(link, e)
                } catch (_: HostConnection.RetiredOpenBlockingLink) {
                    // Ушедшая страница держит безответный OPEN на этом линке: отцепляем его для новых запросов,
                    // ставим на авто-освобождение после последнего живого туннеля соседей и сразу поднимаем свежий линк.
                    var detached = false
                    synchronized(forwardLock) {
                        drainingForwardLinks.removeAll { !it.isOpen }
                        if (forwardLink === link) {
                            forwardLink = null
                            drainingForwardLinks += link
                            detached = true
                        }
                    }
                    if (detached) link.retireWhenIdle()
                }
            }
            error("unreachable")
        }
        if (created == null) {
            synchronized(forwardLock) { liveForwardOwners.remove(owner) }
            return null
        }
        synchronized(forwardLock) { forwardToOwner[created] = owner }
        return created
    }

    private fun closeLinkAsync(link: ForwardTransport.Link?) {
        if (link == null) return
        thread(name = "forward-link-close", isDaemon = true) { runCatching { link.close() } }
    }

    private fun onForwardProhibited(pageId: String, forward: PhoneForward, rejectedLink: ForwardTransport.Link) {
        val ref = PageRef(pageId, forward)
        var pinImmediately = false
        var lateOutcome: LinkUpgradeOutcome? = null
        var joined = false
        var startWorker: PendingUpgrade? = null
        synchronized(forwardLock) {
            if (closed || !isCurrentForward(pageId, forward)) return
            val inflight = activeUpgrades[rejectedLink]
            if (inflight != null) {
                // Игнорируем только дубликаты уже участвующей страницы; потратившую попытку страницу закрепляем сразу
                if (ref in inflight.affected) return
                if (upgradedForwards.add(forward)) {
                    inflight.affected += ref
                    // Если ремонтное переподключение уже идёт — регистрируем нового владельца, чтобы закрытие прежнего не оборвало логин
                    val lateOwner = forwardToOwner[forward]
                    val redial = inflight.redialOpen
                    if (lateOwner != null && lateOwner in liveForwardOwners && redial != null && !redial.completed) {
                        redial.addWaiter(lateOwner)
                        inflight.redialLateOwners += lateOwner
                    }
                    joined = true
                } else {
                    pinImmediately = true
                }
            } else {
                val settled = settledLinkOutcomes[rejectedLink]
                if (settled != null) {
                    // Поздний отказ от уже завершённого/списанного линка: сходим страницу на замену или ошибку без второго upgrade
                    if (upgradedForwards.add(forward)) {
                        lateOutcome = settled
                    } else if (forwardLink === rejectedLink) {
                        pinImmediately = true
                    }
                } else if (forwardLink !== rejectedLink) {
                    return
                } else if (!upgradedForwards.add(forward)) {
                    pinImmediately = true
                } else {
                    val pending = PendingUpgrade()
                    pending.affected += ref
                    activeUpgrades[rejectedLink] = pending
                    startWorker = pending
                    joined = true
                }
            }
        }
        if (joined) onForwardRefusalJoined?.invoke(pageId)
        if (pinImmediately) {
            pinForwardRefusal(pageId, forward)
            return
        }
        when (lateOutcome) {
            LinkUpgradeOutcome.CHANGED_REDIAL_OK -> {
                val owners = ownersForPages(listOf(ref))
                if (owners.isEmpty()) return
                val res = runCatching { currentForwardLink(owners) }
                if (!closed && isCurrentForward(pageId, forward)) {
                    if (res.isSuccess) triggerForwardReload(pageId, forward)
                    else if (res.exceptionOrNull() !is ForwardOwnerCancelledException) pinForwardRefusal(pageId, forward)
                }
                return
            }
            LinkUpgradeOutcome.FAILED -> {
                pinForwardRefusal(pageId, forward)
                return
            }
            null -> {}
        }
        val pending = startWorker ?: return
        thread(name = "forward-upgrade", isDaemon = true) {
            runForwardUpgrade(rejectedLink, pending)
        }
    }

    private fun runForwardUpgrade(rejectedLink: ForwardTransport.Link, pending: PendingUpgrade) {
        try {
            val upgrade = runCatching { rejectedLink.upgradeKey() }.getOrDefault(Remote.KeyUpgrade.INDETERMINATE)
            if (upgrade != Remote.KeyUpgrade.CHANGED) {
                var retired = false
                val targets = synchronized(forwardLock) {
                    activeUpgrades.remove(rejectedLink)
                    settledLinkOutcomes[rejectedLink] = LinkUpgradeOutcome.FAILED
                    // При неопределённом исходе (таймаут/обрыв) хост мог успеть обновить ключ или монитор линка
                    // мог зависнуть: списываем этот линк лениво, не перезапуская мутацию и не переподключая A
                    if (upgrade == Remote.KeyUpgrade.INDETERMINATE && forwardLink === rejectedLink) {
                        forwardLink = null
                        retired = true
                    }
                    pending.affected.toList()
                }
                if (retired) closeLinkAsync(rejectedLink)
                targets.forEach { (pageId, fw) ->
                    if (!closed && isCurrentForward(pageId, fw)) pinForwardRefusal(pageId, fw)
                }
                return
            }
            // Подтверждённый `changed`: списываем старый кешированный линк логически до асинхронного close(),
            // независимо от того, жива ли страница (HostLink.swift:227–233). Даже если другой запрос уже успел
            // заменить оборвавшийся L1 на L2 (`!retired`), всё равно сходим активные цели из `pending.affected`
            // на уже установленную замену без лишнего upgrade или логина.
            var retired = false
            val initialTargets: List<PageRef>
            synchronized(forwardLock) {
                if (forwardLink === rejectedLink) {
                    forwardLink = null
                    retired = true
                }
                initialTargets = pending.affected.toList()
            }
            if (retired) closeLinkAsync(rejectedLink)

            val initialOwners = ownersForPages(initialTargets)
            val needImmediateLink = !closed && initialOwners.isNotEmpty()
            val redialResult = if (needImmediateLink) runCatching { currentForwardLink(initialOwners, bindUpgrade = pending) } else null
            // Несём явную причину отмены владельцем из redialResult: даже если поздний B успел зайти в pending.affected
            // до записи исхода, отмена из-за закрытия прежнего владельца не превратится в ложный FAILED для B.
            val cancelledByOwnerClose = redialResult?.exceptionOrNull() is ForwardOwnerCancelledException
            val linkReady = redialResult == null || redialResult.isSuccess
            onBeforeUpgradeSettle?.invoke()
            val finalTargets = synchronized(forwardLock) {
                val outcome = if (linkReady || cancelledByOwnerClose) LinkUpgradeOutcome.CHANGED_REDIAL_OK else LinkUpgradeOutcome.FAILED
                activeUpgrades.remove(rejectedLink)
                settledLinkOutcomes[rejectedLink] = outcome
                pending.affected.toList()
            }
            if (closed) return
            val activeTargets = finalTargets.filter { isCurrentForward(it.pageId, it.forward) }
            if (activeTargets.isEmpty()) return
            // Если поздняя страница присоединилась до записи исхода (когда прежние владельцы закрылись) — поднимем линк под её владельцев
            val finalOwners = ownersForPages(activeTargets)
            if (finalOwners.isEmpty()) return
            val finalRedial = if (!needImmediateLink || cancelledByOwnerClose) runCatching { currentForwardLink(finalOwners) } else null
            val finalCancelledByOwner = finalRedial?.exceptionOrNull() is ForwardOwnerCancelledException
            val finalLinkReady = finalRedial?.isSuccess ?: linkReady
            if (!finalLinkReady && !finalCancelledByOwner) {
                synchronized(forwardLock) { settledLinkOutcomes[rejectedLink] = LinkUpgradeOutcome.FAILED }
            }
            if (finalCancelledByOwner) return
            activeTargets.forEach { (pageId, fw) ->
                if (!closed && isCurrentForward(pageId, fw)) {
                    if (finalLinkReady) triggerForwardReload(pageId, fw) else pinForwardRefusal(pageId, fw)
                }
            }
        } finally {
            onForwardUpgradeSettled?.invoke()
        }
    }

    private fun triggerForwardReload(pageId: String, forward: PhoneForward) = synchronized(lock) {
        _shown.value = _shown.value.map { s ->
            if (s.page.page == pageId && s.forward === forward && s.pinnedError == null) {
                s.copy(forwardReload = s.forwardReload + 1)
            } else s
        }
    }

    private fun pinForwardRefusal(pageId: String, forward: PhoneForward) {
        var out: Presentation.PageState? = null
        var isLink = false
        synchronized(lock) {
            _shown.value = _shown.value.map { s ->
                if (s.page.page == pageId && s.forward === forward) {
                    isLink = s.slot == LINK
                    val next = s.state.copy(load = "failed", error = FORWARD_REFUSED_WIRE)
                    if (next != s.state) out = next
                    s.copy(state = next, pinnedError = UiText.of(R.string.page_forward_refused))
                } else s
            }
        }
        if (!isLink) out?.let { send(Presentation.pageState(gen, it)) }
    }

    private fun releasePages(removed: List<Shown>, asyncForwards: Boolean = false) {
        if (removed.isEmpty()) return
        synchronized(forwardLock) {
            removed.forEach { it.forward?.let(upgradedForwards::remove) }
        }
        // Сначала логически отзываем клиентов и владельцев пробросов, закрываем очереди текстовых команд,
        // запускаем очистку профилей и отцепляем page-serve транспорты, чтобы зависший physical close не держал соседей.
        removed.forEach { s ->
            s.client?.retire()
            s.forward?.let(::retireForwardOwner)
            textQueues.remove(s.instanceId)?.close()
            pageCleanups.remove(s.instanceId)?.forEach { runCatching { it() } }
            detachPageServeOwner(s.instanceId)
        }
        removed.forEach { s ->
            closeClientAsync(s.client)
            val fw = s.forward
            if (fw != null) {
                if (asyncForwards) thread(name = "forward-stop", isDaemon = true) { runCatching { fw.stop() } }
                else fw.stop()
            }
        }
    }

    private fun update(instanceId: Long, f: (Shown) -> Shown) = synchronized(lock) {
        _shown.value = _shown.value.map { if (it.instanceId == instanceId) f(it) else it }
    }

    private fun removeByInstance(instanceId: Long): Shown? {
        val removed = synchronized(lock) {
            val s = _shown.value.firstOrNull { it.instanceId == instanceId } ?: return null
            _shown.value = _shown.value - s
            s
        }
        releasePages(listOf(removed))
        return removed
    }

    private fun remove(page: String): Shown? {
        val removed = synchronized(lock) {
            val s = _shown.value.firstOrNull { it.page.page == page } ?: return null
            _shown.value = _shown.value - s
            s
        }
        releasePages(listOf(removed))
        return removed
    }

    /** Файл страницы с мака; ждёт канал конкретного открытия, пока он поднимается. */
    fun fetch(instanceId: Long, path: String, timeoutMs: Long = 30_000): PageServeClient.Response =
        withClient(instanceId, timeoutMs) { c, left -> c.fetch(path, left) }

    fun fetch(page: String, path: String, timeoutMs: Long = 30_000): PageServeClient.Response {
        val id = _shown.value.firstOrNull { it.page.page == page }?.instanceId ?: throw PageServeClient.Failed("page closed")
        return fetch(id, path, timeoutMs)
    }

    /** Запрос страницы к маку ([PageServeClient.bridge]). */
    fun bridge(instanceId: Long, request: String): String =
        withClient(instanceId, 30_000) { c, _ -> c.bridge(request) }

    fun bridge(page: String, request: String): String {
        val id = _shown.value.firstOrNull { it.page.page == page }?.instanceId ?: throw PageServeClient.Failed("page closed")
        return bridge(id, request)
    }

    /** Хвост лога страницы; null — файл не менялся. */
    fun tail(instanceId: Long, stamp: kotlinx.serialization.json.JsonObject?, timeoutMs: Long = 30_000): PageServeClient.LogRead? =
        withClient(instanceId, timeoutMs) { c, left -> c.tail(stamp, left) }

    fun tail(page: String, stamp: kotlinx.serialization.json.JsonObject?, timeoutMs: Long = 30_000): PageServeClient.LogRead? {
        val id = _shown.value.firstOrNull { it.page.page == page }?.instanceId ?: throw PageServeClient.Failed("page closed")
        return tail(id, stamp, timeoutMs)
    }

    private fun <T> withClient(instanceId: Long, timeoutMs: Long, call: (PageServeClient, Long) -> T): T {
        val until = System.currentTimeMillis() + timeoutMs
        while (true) {
            val s = _shown.value.firstOrNull { it.instanceId == instanceId } ?: throw PageServeClient.Failed("page closed")
            val c = s.client
            if (c != null && !c.closed) return call(c, (until - System.currentTimeMillis()).coerceAtLeast(1000))
            if (System.currentTimeMillis() > until) throw PageServeClient.Failed("no channel")
            Thread.sleep(100)
        }
    }

    /** Ответ на текстовую команду, привязанный к конкретному открытию и поколению презентации. */
    fun result(cmd: BoundCommand, ok: Boolean, text: String? = null, error: String? = null, state: dev.agdroid.core.TextState? = null) {
        val current = synchronized(lock) {
            !closed && gen == cmd.gen && _shown.value.any { it.instanceId == cmd.instanceId }
        }
        if (!current) return
        send(Presentation.pageResult(cmd.gen, cmd.command.page, cmd.offer, cmd.command.seq, ok, text, error, state))
    }

    /** Ответ на текстовую команду: итог и состояние текста после неё. */
    fun result(page: String, seq: Int, ok: Boolean, text: String? = null, error: String? = null, state: dev.agdroid.core.TextState? = null) {
        val s = _shown.value.firstOrNull { it.page.page == page }
        send(Presentation.pageResult(gen, page, s?.offer, seq, ok, text, error, state))
    }

    /** Экран сообщает изменения (загрузка, заголовок, навигация, скрытие): маку уходит последнее состояние. */
    fun report(instanceId: Long, change: (Presentation.PageState) -> Presentation.PageState) {
        var out: Presentation.PageState? = null
        var link = false
        update(instanceId) { s ->
            val proposed = change(s.state)
            val n = if (s.pinnedError != null) s.state.copy(hidden = proposed.hidden, appliedSeq = proposed.appliedSeq) else proposed
            if (n != s.state) out = n
            link = s.slot == LINK
            s.copy(state = n)
        }
        if (!link) out?.let { send(Presentation.pageState(gen, it)) }
    }

    fun report(page: String, change: (Presentation.PageState) -> Presentation.PageState) {
        val id = _shown.value.firstOrNull { it.page.page == page }?.instanceId ?: return
        report(id, change)
    }

    internal fun textQueueFor(instanceId: Long): kotlinx.coroutines.channels.Channel<BoundCommand> = synchronized(lock) {
        if (closed || _shown.value.none { it.instanceId == instanceId }) {
            kotlinx.coroutines.channels.Channel<BoundCommand>(0).also { it.close() }
        } else {
            textQueues.computeIfAbsent(instanceId) { kotlinx.coroutines.channels.Channel(textQueueCapacity.coerceAtLeast(1)) }
        }
    }

    internal fun activeTextQueueCount(): Int = textQueues.size

    fun command(c: Presentation.PageCommand) {
        var textQueue: kotlinx.coroutines.channels.Channel<BoundCommand>? = null
        val bound = synchronized(lock) {
            val s = _shown.value.firstOrNull { it.page.page == c.page }
            if (s == null || closed) null else BoundCommand(c, s.instanceId, s.offer, gen).also { b ->
                if (c.isText) {
                    textQueue = textQueues.computeIfAbsent(b.instanceId) {
                        kotlinx.coroutines.channels.Channel(textQueueCapacity.coerceAtLeast(1))
                    }
                }
            }
        }
        if (bound == null) {
            // текстовую команду мак ждёт 5 с: без страницы отвечаем сразу (04 §3.3.6)
            if (c.isText) send(Presentation.pageResult(gen, c.page, null, c.seq, false, error = "page not shown"))
            return
        }
        if (c.isText) {
            val sent = textQueue?.trySend(bound)?.isSuccess == true
            if (!sent) {
                // Явный отказ вместо молчаливой потери текстовой команды при переполнении очереди
                result(bound, ok = false, error = "command queue full")
            }
        } else {
            controlCommands.trySend(bound)
        }
        _commands.tryEmit(c)
    }

    /** Команда применена экраном (или проигнорирована, как resize): эхо seq в `appliedSeq`. */
    fun applied(instanceId: Long, seq: Int) = report(instanceId) { it.copy(appliedSeq = maxOf(it.appliedSeq, seq)) }

    fun applied(page: String, seq: Int) = report(page) { it.copy(appliedSeq = maxOf(it.appliedSeq, seq)) }

    /** Пользователь закрыл страницу «×». */
    fun closeByUser(instanceId: Long) {
        removeByInstance(instanceId)?.takeIf { it.slot != LINK }?.let { send(Presentation.pageClosed(gen, it.page.page, it.offer)) }
    }

    fun closeByUser(page: String) { remove(page)?.takeIf { it.slot != LINK }?.let { send(Presentation.pageClosed(gen, page, it.offer)) } }

    fun closeFromOrigin(page: String, reason: String?) {
        remove(page)?.let { send(Presentation.pageClosed(gen, page, it.offer, reason)) }
    }

    /** Канал оборвался: мак один раз переоткроет страницу новым запросом. */
    private fun lost(instanceId: Long) {
        removeByInstance(instanceId)?.let { send(Presentation.pageClosed(gen, it.page.page, it.offer, "channel-lost")) }
    }

    /** Уход с панели или конец потока: снять всё молча. */
    fun takeDown() {
        val all = synchronized(lock) { _shown.value.also { _shown.value = emptyList() } }
        releasePages(all)
    }

    fun close() {
        val all = synchronized(lock) {
            closed = true
            _shown.value.also { _shown.value = emptyList() }
        }
        // Сначала отпускаем всех ждущих проброса и рвём in-flight логин — ДО любых child close/stop
        val oldForward: ForwardTransport.Link?
        val drainingToClose: List<ForwardTransport.Link>
        val inflightOpen: PendingOpen?
        val allWakes: List<() -> Unit>
        synchronized(forwardLock) {
            upgradedForwards.clear()
            liveForwardOwners.clear()
            forwardToOwner.clear()
            allWakes = ownerWakes.values.flatten()
            ownerWakes.clear()
            oldForward = forwardLink.also { forwardLink = null }
            drainingToClose = drainingForwardLinks.toList().also { drainingForwardLinks.clear() }
            inflightOpen = pendingOpen.also { pendingOpen = null }
        }
        allWakes.forEach { runCatching { it() } }
        controlCommands.close()
        textQueues.keys.toList().forEach { textQueues.remove(it)?.close() }
        inflightOpen?.let { p ->
            p.error = IOException("pages closed")
            p.completed = true
            p.dialScope.cancel()
            synchronized(p.lock) { p.lock.notifyAll() }
        }
        closeLinkAsync(oldForward)
        drainingToClose.forEach { closeLinkAsync(it) }
        val dialScopesToCancel: List<HostConnection.DialScope>
        val connsToClose: List<HostConnection>
        synchronized(pageServeConnLock) {
            dialScopesToCancel = admissionDialScopes.values.toList()
            admissionDialScopes.clear()
            connsToClose = pageServeOwners.keys.toList()
            pageServeOwners.clear()
            admissionPageServeConn.clear()
        }
        dialScopesToCancel.forEach { it.cancel() }
        connsToClose.forEach { closeConnAsync(it) }
        releasePages(all, asyncForwards = true)
    }

    companion object {
        private val nextInstanceId = AtomicLong(0)
        private const val TEXT_QUEUE_CAPACITY = 64
        /** Слот страницы, открытой ссылкой на телефоне. */
        const val LINK = "link"
        /** Текст отказа в `page.state.error` для мака (iOS `PanePages.swift:317`). */
        const val FORWARD_REFUSED_WIRE = "the host does not let this phone forward to the page"
    }
}
