package dev.agdroid.hosts

import com.google.crypto.tink.subtle.Ed25519Sign
import com.trilead.ssh2.ChannelCondition
import com.trilead.ssh2.crypto.keys.Ed25519PrivateKey
import com.trilead.ssh2.crypto.keys.Ed25519PublicKey
import dev.agdroid.R
import dev.agdroid.core.HasUiText
import dev.agdroid.core.PairingCode
import dev.agdroid.core.Remote
import dev.agdroid.core.UiText
import dev.agdroid.ssh.AbortHandle
import dev.agdroid.ssh.AuthClosed
import dev.agdroid.ssh.DeviceKey
import dev.agdroid.ssh.HostCheck
import dev.agdroid.ssh.HostConnection
import dev.agdroid.ssh.HostKeyMismatch
import dev.agdroid.ssh.KeyRefused
import dev.agdroid.ssh.PresenceGate
import dev.agdroid.ssh.PresenceNeeded
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.KeyPair
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** Ключ телефона для сопряжения: подготовка, проверка подписи до инвайта, публичная строка и SSH-вход. */
interface PhoneKey {
    /** [fresh] — ключом не сопряжён ни один хост: сделать новый вместо прежнего. */
    fun prepare(fresh: Boolean) {}
    /** Проверяет фактическую готовность ключа подписывать до траты одноразового кода и перед входом своим ключом. */
    fun unlock() {}
    /** Отменяемая проверка готовности, привязанная к [abort] конкретной попытки. */
    fun unlock(abort: AbortHandle) = unlock()
    /** Идентификатор общего слота/alias ключа для резервирования первого сопряжения. */
    fun reservationId(): Any = this
    /** Идёт ли сейчас системный API 29 credential handoff именно для попытки [attemptId] этого ключа. */
    fun isLiveCredentialHandoff(attemptId: Long): Boolean = false
    fun publicLine(comment: String): String
    fun auth(): HostConnection.Auth
    /** Неинтерактивная подпись для ограниченного 10-секундного входа своим ключом при сопряжении. */
    fun authForPairing(): HostConnection.Auth = auth()
}

/** Реальный ключ в Android Keystore под заданным именем; отдельное имя нужно тестам на устройстве. */
class AliasKeystorePhoneKey(
    private val alias: String,
    private val gate: PresenceGate = DeviceKey.gate,
) : PhoneKey {
    override fun prepare(fresh: Boolean) { if (fresh) DeviceKey.renew(alias) else DeviceKey.ensure(alias) }
    override fun unlock() = unlock(AbortHandle())
    override fun unlock(abort: AbortHandle) {
        gate.reset()
        DeviceKey.verifySigning(alias, gate, abort)
    }
    override fun reservationId(): Any = "keystore:$alias"
    override fun isLiveCredentialHandoff(attemptId: Long): Boolean = gate.isLiveHandoffFor(attemptId)
    override fun publicLine(comment: String) = DeviceKey.openSshLine(comment, alias)
    override fun auth() = DeviceKey.auth(alias, gate)
    override fun authForPairing() = DeviceKey.authNonInteractive(alias, gate)
}

object KeystorePhoneKey : PhoneKey {
    override fun prepare(fresh: Boolean) { if (fresh) DeviceKey.renew() else DeviceKey.ensure() }
    override fun unlock() = unlock(AbortHandle())
    override fun unlock(abort: AbortHandle) {
        DeviceKey.gate.reset()
        DeviceKey.verifySigning(abort)
    }
    override fun reservationId(): Any = "keystore:agdroid-device-presence"
    override fun isLiveCredentialHandoff(attemptId: Long): Boolean = DeviceKey.gate.isLiveHandoffFor(attemptId)
    override fun publicLine(comment: String) = DeviceKey.openSshLine(comment)
    override fun auth() = DeviceKey.auth(presence = true)
    override fun authForPairing() = DeviceKey.authNonInteractive()
}

/** Таймауты сопряжения (iOS `LinkTiming`: 10 с на вход, 15 с на команду / первые 6 цифр, 150 с на всё подтверждение). */
data class PairingTiming(
    val connectTimeoutMs: Long = 10_000L,
    val runTimeoutMs: Long = 15_000L,
    val confirmTimeoutMs: Long = 150_000L,
)

/** Часы и таймер для дедлайнов сопряжения; подменяется виртуальным временем в тестах. */
interface PairingClock {
    fun nowMs(): Long
    fun schedule(delayMs: Long, action: () -> Unit): AutoCloseable
}

object SystemPairingClock : PairingClock {
    private val scheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "pairing-timer").apply { isDaemon = true }
    }

    override fun nowMs(): Long = System.nanoTime() / 1_000_000L

    override fun schedule(delayMs: Long, action: () -> Unit): AutoCloseable {
        val future = scheduler.schedule(action, delayMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
        return AutoCloseable { future.cancel(false) }
    }
}

/** Канал одной команды поверх SSH-соединения сопряжения. */
interface PairingChannel : AutoCloseable {
    val stdin: OutputStream
    val stdout: InputStream
    val stderr: InputStream
    /** Ждёт код выхода не дольше [timeoutMs]; null — канал закрылся без статуса или вышел срок. */
    fun awaitExitStatus(timeoutMs: Long): Int?
}

/** Одно SSH-соединение сопряжения с уже проверенным ключом хоста. */
interface PairingConnection : AutoCloseable {
    val hostKey: String
    fun open(command: String): PairingChannel
}

/** Открывает SSH-соединение сопряжения; по умолчанию — настоящий [HostConnection.open]. */
fun interface PairingTransport {
    fun open(host: String, port: Int, user: String, check: HostCheck, auth: HostConnection.Auth): PairingConnection
}

/** Транспорт с поддержкой прерывания до завершения connect/auth/open/exec через [AbortHandle]. */
interface AbortablePairingTransport : PairingTransport {
    fun open(
        host: String,
        port: Int,
        user: String,
        check: HostCheck,
        auth: HostConnection.Auth,
        abort: AbortHandle,
    ): PairingConnection

    override fun open(host: String, port: Int, user: String, check: HostCheck, auth: HostConnection.Auth): PairingConnection =
        open(host, port, user, check, auth, AbortHandle())
}

object SshPairingTransport : AbortablePairingTransport {
    override fun open(
        host: String,
        port: Int,
        user: String,
        check: HostCheck,
        auth: HostConnection.Auth,
        abort: AbortHandle,
    ): PairingConnection {
        val conn = HostConnection.open(host, port, user, check, auth, abort)
        return object : PairingConnection {
            override val hostKey: String get() = conn.hostKey
            override fun open(command: String): PairingChannel {
                val s = conn.open(command, pty = null, abort = abort)
                return object : PairingChannel {
                    override val stdin: OutputStream get() = s.stdin
                    override val stdout: InputStream get() = s.stdout
                    override val stderr: InputStream get() = s.stderr
                    override fun awaitExitStatus(timeoutMs: Long): Int? {
                        if (timeoutMs <= 0) return s.exitStatus
                        // ждём EXIT_STATUS или CLOSED, но не EOF: в SSH exit-status приходит после EOF
                        s.waitForCondition(ChannelCondition.EXIT_STATUS or ChannelCondition.CLOSED, timeoutMs)
                        return s.exitStatus
                    }
                    override fun close() = s.close()
                }
            }
            override fun close() = conn.close()
        }
    }
}

/** Состояние транзакции сопряжения (по iOS `Pairing.State`, `ios/App/Hosts/Pairing.swift:17-42`). */
sealed interface PairingState {
    data object Connecting : PairingState
    data object WaitingForHost : PairingState
    data class Confirming(val digits: String) : PairingState
    data object Finishing : PairingState
    data object NotConfirmed : PairingState
    data object CodeRefused : PairingState
    data object KeyRefused : PairingState
    data class PresenceNeeded(val text: UiText) : PairingState
    data class HostKeyNotInCode(val presented: String, val text: UiText) : PairingState
    data class HostKeyChanged(val presented: String, val text: UiText) : PairingState
    data class Duplicate(val existingName: String) : PairingState
    data class Failed(val text: UiText) : PairingState
    data object Removed : PairingState
    data class Paired(val host: Host) : PairingState
}

/**
 * Разбирает строки stdout от `agtermctl phone redeem` (iOS `RedeemReplies`, `Pairing.swift:296-318`):
 * первая валидная шестёрка ASCII-цифр фиксируется, повторные и битые игнорируются; `confirmed:false` необратим.
 * Поля с неверным типом JSON (объекты, массивы, строковые `"false"`) игнорируются по отдельности без обрыва потока.
 */
class RedeemReplies {
    @get:Synchronized var digits: String? = null
        private set
    @get:Synchronized var declined: Boolean = false
        private set
    @get:Synchronized var added: Boolean? = null
        private set
    @get:Synchronized var phoneId: String? = null
        private set

    /** Возвращает 6 цифр, только когда они пришли впервые и валидны. */
    @Synchronized
    fun receive(line: String): String? {
        val obj = runCatching { Json.parseToJsonElement(line) as? JsonObject }.getOrNull() ?: return null
        if (obj.boolField("confirmed") == false) declined = true
        obj.boolField("added")?.let { added = it }
        (obj["phone"] as? JsonObject)?.stringField("id")?.let { phoneId = it }
        if (digits != null) return null
        val candidate = obj.stringField("confirm") ?: return null
        if (candidate.length != 6 || !candidate.all { it in '0'..'9' }) return null
        digits = candidate
        return candidate
    }

    private fun JsonObject.boolField(name: String): Boolean? {
        val p = this[name] as? JsonPrimitive ?: return null
        if (p.isString) return null
        return p.booleanOrNull
    }

    private fun JsonObject.stringField(name: String): String? {
        val p = this[name] as? JsonPrimitive ?: return null
        return if (p.isString) p.content else null
    }
}

/**
 * Транзакция сопряжения для одного [PairingCode] (iOS `ios/App/Hosts/Pairing.swift`):
 * - разблокирует ключ телефона до траты одноразового кода;
 * - хранит тот же ключ телефона и закреплённый ключ хоста на всех повторах и после ухода в фон;
 * - не восстанавливает вход после `confirmed:false`, смены ключа хоста или отмены пользователем;
 * - взводит дедлайны до SSH OPEN/EXEC и закрывает транспорт вне главного потока;
 * - при потраченном инвайте или оборванном redeem делает ровно один вход своим ключом;
 * - сохраняет хост сразу после входа своим ключом и до `version --json`, пробуждая фоновую службу после закрытия канала.
 */
class PairingSession(
    val code: PairingCode,
    private val store: HostRegistry,
    private val deviceName: String,
    private val key: PhoneKey = KeystorePhoneKey,
    private val transport: PairingTransport = SshPairingTransport,
    private val clock: PairingClock = SystemPairingClock,
    private val timing: PairingTiming = PairingTiming(),
    private val teardownRunner: (Runnable) -> Unit = { teardownExecutor.execute(it) },
) {
    private val _state = MutableStateFlow<PairingState>(PairingState.Connecting)
    val state: StateFlow<PairingState> = _state

    private val stateLock = Any()
    private var generation = 0
    private var running = false
    private var suspended = false
    private var cancelledExplicitly = false
    private var pendingSync = false
    private var syncSeq = 0L
    private var declinedTerminal = false
    private var keyPrepared = false
    private var holdsKeyReservation = false
    private var cachedPublicLine: String? = null
    private var verifiedHostKey: String? = null
    private var admittedCommit: Host? = null
    private var pinned: Host? = null
    private var activeAbort: AbortHandle? = null
    private var activeWake: (() -> Unit)? = null
    private var activeConn: PairingConnection? = null
    private var activeChannel: PairingChannel? = null
    private var activeThread: Thread? = null

    /** Для детерминированных тестов: подтверждённый отказ зафиксирован в памяти до выхода канала. */
    @androidx.annotation.VisibleForTesting
    internal val isDeclinedForTest: Boolean get() = synchronized(stateLock) { declinedTerminal }

    private enum class RedeemOutcome { Refused, Landed, Declined, Unconfirmed }
    private class RedeemResult(val outcome: RedeemOutcome, val phoneId: String?)
    private class CancelledException : RuntimeException()
    private class DialTimeoutException(host: String) : IOException("connect timed out"), HasUiText {
        override val text: UiText = UiText.of(R.string.pair_connect_timed_out, host)
    }

    /** Запускает попытку в фоновом потоке; повторный вызов (Retry) сохраняет ключ телефона и пин хоста. */
    fun start() {
        cancelInternal(clearSuspended = true)
        synchronized(stateLock) {
            cancelledExplicitly = false
            if (declinedTerminal) {
                _state.value = PairingState.NotConfirmed
                return
            }
            if (admittedCommit != null || pinned != null) return
        }
        val previous = store.find(code.host, code.port, code.user)
        if (previous?.presence == true) {
            synchronized(stateLock) { _state.value = PairingState.Duplicate(previous.name) }
            return
        }
        val current: Int
        synchronized(stateLock) {
            current = generation
            running = true
            _state.value = PairingState.Connecting
        }
        val worker = thread(name = "pairing-$current", isDaemon = true) {
            runAttempt(current)
        }
        synchronized(stateLock) {
            if (current == generation && running) activeThread = worker
        }
    }

    /** Синхронный прогон одной попытки для совместимости с [Pairer.pair]. */
    internal fun runSync(onState: (PairingState) -> Unit): PairingState {
        cancelInternal(clearSuspended = true)
        synchronized(stateLock) {
            cancelledExplicitly = false
            if (declinedTerminal) {
                _state.value = PairingState.NotConfirmed
                onState(PairingState.NotConfirmed)
                return PairingState.NotConfirmed
            }
            if (admittedCommit != null || pinned != null) return _state.value
        }
        val previous = store.find(code.host, code.port, code.user)
        if (previous?.presence == true) {
            val dup = PairingState.Duplicate(previous.name)
            synchronized(stateLock) { _state.value = dup }
            onState(dup)
            return dup
        }
        val current: Int
        synchronized(stateLock) {
            current = generation
            running = true
            activeThread = Thread.currentThread()
            _state.value = PairingState.Connecting
        }
        onState(PairingState.Connecting)
        runAttempt(current, onState)
        return _state.value
    }

    /** Отменяет попытку синхронно и рвёт активный транспорт и ожидающий запрос присутствия вне главного потока. */
    fun cancel() {
        synchronized(stateLock) { cancelledExplicitly = true }
        cancelInternal(clearSuspended = true, releaseReservation = true)
    }

    /** True, только когда именно ЭТА транзакция сейчас ждёт запущенный на API 29 системный экран PIN. */
    fun isAwaitingOwnCredentialHandoff(): Boolean {
        val abort = synchronized(stateLock) { if (running) activeAbort else null } ?: return false
        val attemptId = abort.presenceAttemptId
        return attemptId != 0L && !abort.isAborted && key.isLiveCredentialHandoff(attemptId)
    }

    /**
     * Уход приложения в фон (`Pairing.swift:225-232`): незакреплённая попытка ставится на паузу до [resume],
     * уже отклонённая остаётся в [PairingState.NotConfirmed], уже закреплённый хост остаётся в [PairingState.Paired]
     * с `kind = "unknown"` (если всё ещё та же запись в хранилище).
     */
    fun suspend() {
        val toAbort: AbortHandle?
        val toWake: (() -> Unit)?
        val toCloseChan: PairingChannel?
        val toCloseConn: PairingConnection?
        val toInterrupt: Thread?
        val alreadyPinned: Host?
        val suspendGen: Int
        synchronized(stateLock) {
            if (!running) return
            generation++
            suspendGen = generation
            running = false
            toAbort = activeAbort
            activeAbort = null
            toWake = activeWake
            activeWake = null
            toCloseChan = activeChannel
            activeChannel = null
            toCloseConn = activeConn
            activeConn = null
            toInterrupt = activeThread
            activeThread = null
            alreadyPinned = pinned
            val hasAdmittedCommit = admittedCommit != null
            when {
                declinedTerminal -> {
                    suspended = false
                    releaseKeyReservationLocked()
                    _state.value = PairingState.NotConfirmed
                }
                alreadyPinned != null || hasAdmittedCommit -> {
                    // запись уже допущена в commitPaired: не ставим suspended=true, чтобы быстрый возврат не перешёл в Duplicate
                    suspended = false
                    releaseKeyReservationLocked()
                }
                else -> {
                    suspended = true
                }
            }
        }
        toAbort?.markAborted()
        toWake?.invoke()
        teardownAsync(toAbort, toCloseChan, toCloseConn, toInterrupt)
        if (alreadyPinned != null) {
            // проверка живой записи в реестре идёт вне Main (никогда не держит ON_STOP на блокировке prefs)
            teardownRunner(Runnable {
                val live = store.findMatching(alreadyPinned)
                synchronized(stateLock) {
                    if (generation == suspendGen && !running && !declinedTerminal) {
                        _state.value = if (live != null) PairingState.Paired(live) else PairingState.Removed
                    }
                }
            })
        }
    }

    /** Возврат на экран (ON_RESUME): возобновляет приостановленную попытку и повторяет отложенный sync службы. */
    fun resume() {
        val retrySync: Boolean
        val shouldRestart: Boolean
        synchronized(stateLock) {
            retrySync = pendingSync
            shouldRestart = if (declinedTerminal || !suspended || pinned != null || admittedCommit != null) {
                suspended = false
                false
            } else {
                suspended = false
                true
            }
        }
        if (retrySync) {
            // повторный запуск WatchService уже в foreground, если фоновый старт был отклонён системой
            teardownRunner(Runnable { trySync() })
        }
        if (shouldRestart) start()
    }

    private fun trySync() {
        val mySeq = synchronized(stateLock) {
            pendingSync = true
            ++syncSeq
        }
        if (runCatching { store.sync() }.isSuccess) {
            synchronized(stateLock) {
                if (syncSeq == mySeq) pendingSync = false
            }
        }
    }

    private fun cancelInternal(clearSuspended: Boolean, releaseReservation: Boolean = false) {
        val toAbort: AbortHandle?
        val toWake: (() -> Unit)?
        val toCloseChan: PairingChannel?
        val toCloseConn: PairingConnection?
        val toInterrupt: Thread?
        synchronized(stateLock) {
            generation++
            running = false
            if (clearSuspended) suspended = false
            toAbort = activeAbort
            activeAbort = null
            toWake = activeWake
            activeWake = null
            toCloseChan = activeChannel
            activeChannel = null
            toCloseConn = activeConn
            activeConn = null
            toInterrupt = activeThread
            activeThread = null
            if (releaseReservation) releaseKeyReservationLocked()
        }
        toAbort?.markAborted()
        toWake?.invoke()
        teardownAsync(toAbort, toCloseChan, toCloseConn, toInterrupt)
    }

    internal fun releaseKeyReservation() {
        synchronized(stateLock) { releaseKeyReservationLocked() }
    }

    /** Вызывается только под [stateLock] (строгий порядок блокировок: aliasLock -> stateLock -> reservationLock). */
    private fun releaseKeyReservationLocked() {
        val slot = key.reservationId()
        synchronized(reservationLock) {
            if (!holdsKeyReservation) return
            holdsKeyReservation = false
            val state = reservations[slot] ?: return
            state.active = (state.active - 1).coerceAtLeast(0)
            if (state.active == 0) reservations.remove(slot)
        }
    }

    private fun isCurrent(current: Int): Boolean = synchronized(stateLock) { current == generation }

    private fun checkActive(current: Int) {
        if (!isCurrent(current) || Thread.currentThread().isInterrupted) throw CancelledException()
    }

    private fun emit(current: Int, next: PairingState, onState: ((PairingState) -> Unit)? = null) {
        val applied = synchronized(stateLock) {
            if (current != generation) false else { _state.value = next; true }
        }
        if (applied) onState?.invoke(next)
    }

    private fun showDigits(current: Int, digits: String, onState: ((PairingState) -> Unit)? = null) {
        val applied = synchronized(stateLock) {
            if (current != generation || _state.value != PairingState.WaitingForHost) false
            else {
                _state.value = PairingState.Confirming(digits)
                true
            }
        }
        if (applied) onState?.invoke(PairingState.Confirming(digits))
    }

    private fun finish(current: Int, next: PairingState, onState: ((PairingState) -> Unit)? = null) {
        val applied = synchronized(stateLock) {
            if (current != generation) false else {
                running = false
                _state.value = next
                true
            }
        }
        if (applied) {
            if (next is PairingState.Paired || next == PairingState.NotConfirmed || next == PairingState.CodeRefused ||
                next is PairingState.HostKeyNotInCode || next is PairingState.HostKeyChanged ||
                next is PairingState.Duplicate || next == PairingState.Removed
            ) {
                releaseKeyReservation()
            }
            onState?.invoke(next)
        }
    }

    private fun ensurePhoneKey(current: Int): String {
        val comment = deviceName.replace(' ', '-')
        synchronized(stateLock) {
            if (current != generation || Thread.currentThread().isInterrupted) throw CancelledException()
            cachedPublicLine?.let { return it }
        }
        // Keystore TEE/StrongBox и чтение store.all() идут ВНЕ stateLock и reservationLock: Main никогда не ждёт их.
        // Порядок блокировок: aliasLock -> stateLock -> reservationLock.
        // Первая активная бронь на слоте фиксирует поколение ключа независимо от renew/reuse, чтобы
        // забывание последнего хоста во время сопряжения A не позволило B ротировать alias, которым A уже доказал вход.
        val slot = key.reservationId()
        synchronized(aliasLockFor(slot)) {
            val (needPrepare, firstOnSlot) = synchronized(stateLock) {
                if (current != generation || Thread.currentThread().isInterrupted) throw CancelledException()
                cachedPublicLine?.let { return it }
                val need = !keyPrepared
                val first = synchronized(reservationLock) {
                    val res = reservations.getOrPut(slot) { KeyReservation() }
                    val f = res.active == 0
                    if (!holdsKeyReservation) {
                        holdsKeyReservation = true
                        res.active++
                    }
                    f
                }
                need to first
            }
            val shouldRenew = needPrepare && firstOnSlot && !store.all().any { it.presence }
            checkActive(current)
            if (needPrepare) {
                try {
                    key.prepare(fresh = shouldRenew)
                    synchronized(stateLock) { keyPrepared = true }
                } catch (e: Throwable) {
                    synchronized(stateLock) {
                        if (!keyPrepared) releaseKeyReservationLocked()
                    }
                    throw e
                }
            }
            checkActive(current)
            val line = key.publicLine(comment)
            synchronized(stateLock) {
                cachedPublicLine = line
                if (current != generation || Thread.currentThread().isInterrupted) throw CancelledException()
            }
            return line
        }
    }

    /** Запускает preflight разблокировки ключа с отменой, привязанной строго к текущей попытке [current]. */
    private fun unlockTracked(current: Int) {
        val abort = AbortHandle()
        val allowed = synchronized(stateLock) {
            if (current != generation || Thread.currentThread().isInterrupted) false
            else {
                activeAbort = abort
                true
            }
        }
        if (!allowed) throw CancelledException()
        try {
            key.unlock(abort)
        } finally {
            synchronized(stateLock) { if (activeAbort === abort) activeAbort = null }
        }
    }

    private fun openTracked(current: Int, check: HostCheck, auth: HostConnection.Auth): Pair<PairingConnection, AbortHandle> {
        val abort = AbortHandle()
        val dialTimedOut = AtomicBoolean(false)
        val dialStartMs = clock.nowMs()
        val dialDone = java.util.concurrent.CountDownLatch(1)
        val dialResult = AtomicReference<Result<PairingConnection>?>(null)
        val dialThreadRef = AtomicReference<Thread?>(null)
        fun isDialExpired(): Boolean {
            if (dialTimedOut.get()) return true
            if (clock.nowMs() - dialStartMs >= timing.connectTimeoutMs) {
                dialTimedOut.set(true)
                abort.markAborted()
                return true
            }
            return false
        }
        abort.deadlineCheck = { isDialExpired() }
        val wake: () -> Unit = { dialDone.countDown() }
        val allowed = synchronized(stateLock) {
            if (current != generation || Thread.currentThread().isInterrupted) false
            else {
                activeAbort = abort
                activeWake = wake
                true
            }
        }
        if (!allowed) throw CancelledException()
        // 10-секундный дедлайн охватывает DNS, TCP, KEX и userauth/подпись и будит попытку независимо от них
        val dialTimer = clock.schedule(timing.connectTimeoutMs) {
            dialTimedOut.set(true)
            abort.markAborted()
            dialDone.countDown()
            teardownAsync(abort, null, null, dialThreadRef.get())
        }
        val dialThread = thread(name = "pairing-connect-$current", isDaemon = true) {
            try {
                val c = if (transport is AbortablePairingTransport) {
                    transport.open(code.host, code.port, code.user, check, auth, abort)
                } else {
                    transport.open(code.host, code.port, code.user, check, auth)
                }
                val accepted = !isDialExpired() && isCurrent(current) && !abort.isAborted &&
                    dialResult.compareAndSet(null, Result.success(c))
                if (!accepted) {
                    abort.markAborted()
                    teardownAsync(abort, null, c, null)
                }
            } catch (e: Throwable) {
                dialResult.compareAndSet(null, Result.failure(e))
            } finally {
                dialDone.countDown()
            }
        }
        dialThreadRef.set(dialThread)
        try {
            try {
                dialDone.await()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        } finally {
            dialTimer.close()
            abort.deadlineCheck = null
            synchronized(stateLock) { if (activeWake === wake) activeWake = null }
        }
        if (!isCurrent(current)) {
            abort.markAborted()
            val lateConn = dialResult.getAndSet(Result.failure(CancelledException()))?.getOrNull()
            teardownAsync(abort, null, lateConn, dialThread)
            throw CancelledException()
        }
        if (isDialExpired()) {
            abort.markAborted()
            val lateConn = dialResult.getAndSet(Result.failure(DialTimeoutException(Host.nameAt(code.host))))?.getOrNull()
            synchronized(stateLock) { if (activeAbort === abort) activeAbort = null }
            teardownAsync(abort, null, lateConn, dialThread)
            throw DialTimeoutException(Host.nameAt(code.host))
        }
        val settled = dialResult.get() ?: run {
            abort.markAborted()
            synchronized(stateLock) { if (activeAbort === abort) activeAbort = null }
            teardownAsync(abort, null, null, dialThread)
            throw CancelledException()
        }
        val conn = settled.getOrElse { err ->
            synchronized(stateLock) { if (activeAbort === abort) activeAbort = null }
            throw err
        }
        val ok = synchronized(stateLock) {
            if (current != generation || abort.isAborted) false else { activeConn = conn; true }
        }
        if (!ok) {
            abort.markAborted()
            teardownAsync(abort, null, conn, null)
            throw CancelledException()
        }
        return conn to abort
    }

    private fun closeTracked(conn: PairingConnection, abort: AbortHandle) {
        synchronized(stateLock) {
            if (activeConn === conn) activeConn = null
            if (activeAbort === abort) activeAbort = null
        }
        abort.markAborted()
        // Сначала рвём физический TCP-сокет (без ожидания rekey/монитора sshlib), закрытие обёртки — в фоне
        runCatching { abort.abort() }
        teardownAsync(null, null, conn, null)
    }

    private fun openChannelTracked(current: Int, conn: PairingConnection, command: String): PairingChannel {
        checkActive(current)
        val ch = conn.open(command)
        val ok = synchronized(stateLock) {
            if (current != generation) false else { activeChannel = ch; true }
        }
        if (!ok) {
            teardownAsync(null, ch, null, null)
            throw CancelledException()
        }
        return ch
    }

    private fun closeChannelTracked(ch: PairingChannel) {
        synchronized(stateLock) { if (activeChannel === ch) activeChannel = null }
        runCatching { ch.close() }
    }

    private fun runAttempt(current: Int, onState: ((PairingState) -> Unit)? = null) {
        var needsSync = false
        try {
            val publicLine = ensurePhoneKey(current)
            checkActive(current)
            // разблокировка ключа до траты одноразового приглашения (iOS Pairing.swift:87)
            unlockTracked(current)
            checkActive(current)

            val redeem = redeem(current, publicLine, onState)
            checkActive(current)
            if (redeem.outcome == RedeemOutcome.Declined) {
                synchronized(stateLock) { if (current == generation) declinedTerminal = true }
                finish(current, PairingState.NotConfirmed, onState)
                return
            }

            emit(current, PairingState.Finishing, onState)
            val pinnedKey = synchronized(stateLock) { verifiedHostKey }
            val ownCheck = pinnedKey?.let { HostCheck.Pinned(it) } ?: HostCheck.Fingerprints(code.fingerprints)
            // интерактивное подтверждение присутствия — строго ВНЕ 10-секундного сетевого бюджета;
            // внутри 10-секундного входа используется неинтерактивный подписант; если окно истекло во время DNS/KEX,
            // возвращаемся к preflight и повторяем только вход своим ключом, не тратя новый инвайт
            var ownAuthRetries = 0
            val (ownConn, ownAbort) = run {
                while (true) {
                    unlockTracked(current)
                    checkActive(current)
                    try {
                        return@run openTracked(current, ownCheck, key.authForPairing())
                    } catch (e: PresenceNeeded) {
                        if (e.invalidated || e.refused || ++ownAuthRetries >= 2) throw e
                    } catch (_: KeyRefused) {
                        val next = when (redeem.outcome) {
                            RedeemOutcome.Refused -> PairingState.CodeRefused
                            RedeemOutcome.Unconfirmed, RedeemOutcome.Declined -> PairingState.NotConfirmed
                            RedeemOutcome.Landed -> PairingState.KeyRefused
                        }
                        finish(current, next, onState)
                        return
                    }
                }
                @Suppress("UNREACHABLE_CODE")
                error("unreachable")
            }

            try {
                checkActive(current)
                // блокировка хранилища берётся ВНЕ stateLock (строгий порядок store.lock -> stateLock),
                // а отмена перепроверяется в точке допуска записи внутри commitPaired: Back/ON_STOP никогда не ждут prefs
                val commitRes = store.commitPaired(code.host, code.port, code.user, notify = false) { liveExisting ->
                    synchronized(stateLock) {
                        if (current != generation) return@commitPaired null
                        val recordId = if (
                            liveExisting != null &&
                            !liveExisting.presence &&
                            liveExisting.hostKey == ownConn.hostKey
                        ) {
                            // in-place обновление legacy-записи с тем же пином сохраняет её recordId
                            liveExisting.recordId
                        } else {
                            UUID.randomUUID().toString()
                        }
                        val host = Host(
                            name = liveExisting?.name ?: Host.nameAt(code.host),
                            address = code.host,
                            port = code.port,
                            user = code.user,
                            hostKey = ownConn.hostKey,
                            kind = "unknown",
                            phoneId = redeem.phoneId,
                            presence = true,
                            recordId = recordId,
                        )
                        // помечаем допущенную запись до выхода из store.lock, чтобы Home+Resume не перевели её в Duplicate,
                        // при этом pinned выставляется только после освобождения store.lock
                        admittedCommit = host
                        host
                    }
                }
                val committed = when (commitRes) {
                    is CommitResult.Duplicate -> {
                        finish(current, PairingState.Duplicate(commitRes.existingName), onState)
                        return
                    }
                    CommitResult.Aborted -> {
                        releaseKeyReservation()
                        return
                    }
                    is CommitResult.Saved -> commitRes.host
                }
                // pinned выставляется только ПОСЛЕ освобождения блокировки хранилища в commitPaired
                val suspendedDuringCommit = synchronized(stateLock) {
                    pinned = committed
                    val wasSuspended = current != generation && !cancelledExplicitly
                    if (wasSuspended) suspended = false
                    wasSuspended
                }
                releaseKeyReservation()
                needsSync = true
                if (suspendedDuringCommit) {
                    // ON_STOP пришёл сразу после допуска записи: доводим состояние вне Main независимо от запуска WatchService
                    val live = store.findMatching(committed)
                    closeTracked(ownConn, ownAbort)
                    synchronized(stateLock) {
                        if (!running && !declinedTerminal && !cancelledExplicitly) {
                            _state.value = if (live != null) PairingState.Paired(live) else PairingState.Removed
                        }
                    }
                    if (needsSync) { needsSync = false; trySync() }
                    return
                }
                checkActive(current)

                val probedKind = probeKind(current, ownConn, ownAbort)
                val liveHost: Host? = if (!isCurrent(current)) {
                    null
                } else if (probedKind != null) {
                    store.updateIfPresent(
                        committed.address, committed.port, committed.user, committed.hostKey,
                        notify = false,
                        recordId = committed.recordId,
                        strictRecordId = true,
                    ) { existing ->
                        if (!isCurrent(current)) null else existing.copy(kind = probedKind)
                    }
                } else {
                    store.findMatching(committed)
                }
                closeTracked(ownConn, ownAbort)
                if (needsSync) { needsSync = false; trySync() }
                if (isCurrent(current)) {
                    if (liveHost != null) finish(current, PairingState.Paired(liveHost), onState)
                    else finish(current, PairingState.Removed, onState)
                }
            } finally {
                closeTracked(ownConn, ownAbort)
                if (needsSync) { needsSync = false; trySync() }
            }
        } catch (_: CancelledException) {
            // отмена или уход в фон — ничего не пишем и не переписываем состояние
        } catch (e: HostKeyMismatch) {
            val hadPin = synchronized(stateLock) { verifiedHostKey != null }
            val next = if (hadPin) {
                PairingState.HostKeyChanged(e.presented, UiText.of(R.string.pair_host_key_changed, e.presented))
            } else {
                PairingState.HostKeyNotInCode(e.presented, e.text)
            }
            finish(current, next, onState)
        } catch (e: PresenceNeeded) {
            finish(current, PairingState.PresenceNeeded(e.text), onState)
        } catch (_: KeyRefused) {
            finish(current, PairingState.KeyRefused, onState)
        } catch (e: Throwable) {
            if (e is InterruptedException || !isCurrent(current)) return
            finish(current, PairingState.Failed(UiText.from(e)), onState)
        } finally {
            synchronized(stateLock) {
                if (current == generation) {
                    running = false
                    if (activeThread === Thread.currentThread()) activeThread = null
                }
            }
        }
    }

    private fun redeem(current: Int, publicLine: String, onState: ((PairingState) -> Unit)?): RedeemResult {
        val check = synchronized(stateLock) { verifiedHostKey }?.let { HostCheck.Pinned(it) }
            ?: HostCheck.Fingerprints(code.fingerprints)
        val invite = KeyPair(
            Ed25519PublicKey(Ed25519Sign.KeyPair.newKeyPairFromSeed(code.inviteSeed).publicKey),
            Ed25519PrivateKey(code.inviteSeed),
        )
        val (conn, connAbort) = try {
            openTracked(current, check, HostConnection.Auth.Key(invite))
        } catch (_: KeyRefused) {
            return RedeemResult(RedeemOutcome.Refused, null)
        } catch (e: AuthClosed) {
            // хост с MaxAuthTries 1 обрывает отклонённый инвайт: свой ключ решает, с прежним пином
            if (synchronized(stateLock) { verifiedHostKey != null }) return RedeemResult(RedeemOutcome.Refused, null)
            throw e
        }

        try {
            checkActive(current)
            synchronized(stateLock) { if (verifiedHostKey == null) verifiedHostKey = conn.hostKey }
            val request = buildJsonObject {
                put("key", publicLine)
                put("name", deviceName)
            }.toString()
            if (code.confirm) emit(current, PairingState.WaitingForHost, onState)

            val replies = RedeemReplies()
            val timedOut = AtomicBoolean(false)
            val startMs = clock.nowMs()
            val overallMs = if (code.confirm) timing.confirmTimeoutMs else timing.runTimeoutMs
            val channelRef = AtomicReference<PairingChannel?>(null)
            fun hasTimedOut(): Boolean {
                if (timedOut.get()) return true
                val elapsed = clock.nowMs() - startMs
                if (elapsed >= overallMs || (code.confirm && replies.digits == null && elapsed >= timing.runTimeoutMs)) {
                    timedOut.set(true)
                    connAbort.markAborted()
                    return true
                }
                return false
            }
            fun abortRedeemOnTimeout() {
                timedOut.set(true)
                connAbort.markAborted()
                teardownAsync(connAbort, channelRef.get(), null, null)
            }
            connAbort.deadlineCheck = { !isCurrent(current) || hasTimedOut() }
            var digitsTimer: AutoCloseable? = null
            var overallTimer: AutoCloseable? = null
            try {
                // Дедлайны взводятся ДО SSH OPEN и EXEC (iOS Pairing.swift:182-200)
                overallTimer = clock.schedule(overallMs) { abortRedeemOnTimeout() }
                if (code.confirm) {
                    digitsTimer = clock.schedule(timing.runTimeoutMs) {
                        if (replies.digits == null) abortRedeemOnTimeout()
                    }
                }
                val status: Int? = try {
                    // Команду подменяет forced command приглашения; строка нужна только для протокола.
                    val channel = openChannelTracked(current, conn, Remote.agtermctl("phone redeem"))
                    channelRef.set(channel)
                    // готовим payload и drainer stderr ДО финальной проверки владения/abort/дедлайна на самой записи
                    val payload = request.toByteArray(Charsets.UTF_8)
                    val stdin = channel.stdin
                    val errStream = channel.stderr
                    val stderrThread = thread(name = "pairing-stderr-$current", isDaemon = true) {
                        runCatching { readAllBounded(errStream, MAX_STDERR_BYTES) }
                    }
                    try {
                        if (!isCurrent(current) || connAbort.isAborted || hasTimedOut()) {
                            runCatching { stdin.close() }
                            null
                        } else {
                            stdin.use { it.write(payload) }
                            readLinesBounded(channel.stdout, MAX_REDEEM_LINE_BYTES, MAX_REDEEM_TOTAL_BYTES) { line ->
                                if (!isCurrent(current) || hasTimedOut()) throw IOException("redeem deadline exceeded")
                                val firstDigits = replies.receive(line)
                                if (replies.declined) {
                                    // окончательный отказ фиксируется до EOF/exit, чтобы не потеряться при ON_STOP
                                    synchronized(stateLock) { if (current == generation) declinedTerminal = true }
                                }
                                if (firstDigits != null) {
                                    digitsTimer?.close()
                                    digitsTimer = null
                                    showDigits(current, firstDigits, onState)
                                }
                            }
                            if (hasTimedOut()) null
                            else {
                                val remaining = (overallMs - (clock.nowMs() - startMs)).coerceAtLeast(0L)
                                val exit = channel.awaitExitStatus(remaining)
                                if (hasTimedOut()) null else exit
                            }
                        }
                    } finally {
                        retireChannelAsync(channel)
                        runCatching { stderrThread.join(200) }
                    }
                } catch (_: IOException) {
                    null
                }
                checkActive(current)
                if (replies.declined) return RedeemResult(RedeemOutcome.Declined, replies.phoneId)
                if (!hasTimedOut() && status == 0) return RedeemResult(RedeemOutcome.Landed, replies.phoneId)
                if (hasTimedOut() || status == null || status == -1 || replies.digits != null) {
                    val outcome = if (code.confirm) RedeemOutcome.Unconfirmed else RedeemOutcome.Landed
                    return RedeemResult(outcome, replies.phoneId)
                }
                return RedeemResult(RedeemOutcome.Refused, replies.phoneId)
            } finally {
                connAbort.deadlineCheck = null
                digitsTimer?.close()
                overallTimer?.close()
                channelRef.get()?.let { retireChannelAsync(it) }
            }
        } finally {
            closeTracked(conn, connAbort)
        }
    }

    private fun probeKind(current: Int, conn: PairingConnection, connAbort: AbortHandle): String? {
        if (!isCurrent(current)) return null
        val timedOut = AtomicBoolean(false)
        val channelRef = AtomicReference<PairingChannel?>(null)
        val startMs = clock.nowMs()
        fun hasTimedOut(): Boolean {
            if (timedOut.get()) return true
            if (clock.nowMs() - startMs >= timing.runTimeoutMs) {
                timedOut.set(true)
                connAbort.markAborted()
                return true
            }
            return false
        }
        connAbort.deadlineCheck = { !isCurrent(current) || hasTimedOut() }
        // Дедлайн 15 с взводится ДО SSH OPEN и EXEC (iOS Pairing.swift:250-257)
        val timer = clock.schedule(timing.runTimeoutMs) {
            timedOut.set(true)
            connAbort.markAborted()
            teardownAsync(connAbort, channelRef.get(), null, null)
        }
        var stderrThread: Thread? = null
        return try {
            val channel = openChannelTracked(current, conn, Remote.agtermctl("version --json"))
            channelRef.set(channel)
            if (hasTimedOut() || !isCurrent(current)) return null
            stderrThread = thread(name = "pairing-probe-stderr-$current", isDaemon = true) {
                runCatching { readAllBounded(channel.stderr, MAX_STDERR_BYTES) }
            }
            runCatching { channel.stdin.close() }
            val outBytes = readAllBounded(channel.stdout, MAX_VERSION_BYTES)
            if (hasTimedOut() || !isCurrent(current)) return null
            val remaining = (timing.runTimeoutMs - (clock.nowMs() - startMs)).coerceAtLeast(0L)
            val status = channel.awaitExitStatus(remaining)
            if (hasTimedOut() || !isCurrent(current) || status != 0) return null
            val out = outBytes.toString(Charsets.UTF_8)
            when {
                out.contains("\"macCatalog\"") -> "mac"
                out.contains("\"versions\"") -> "server"
                else -> null
            }
        } catch (_: Throwable) {
            null
        } finally {
            connAbort.deadlineCheck = null
            timer.close()
            // закрытие канала в фоне: зависший SSH CHANNEL_CLOSE (rekey) не держит Finishing и store.sync()
            channelRef.get()?.let { retireChannelAsync(it) }
        }
    }

    private fun retireChannelAsync(ch: PairingChannel) {
        synchronized(stateLock) { if (activeChannel === ch) activeChannel = null }
        teardownAsync(null, ch, null, null)
    }

    private fun teardownAsync(
        abort: AbortHandle?,
        channel: PairingChannel?,
        conn: PairingConnection?,
        worker: Thread?,
    ) {
        if (abort == null && channel == null && conn == null && worker == null) return
        teardownRunner(Runnable {
            runCatching { abort?.abort() }
            runCatching { channel?.close() }
            runCatching { conn?.close() }
            runCatching { worker?.interrupt() }
        })
    }

    companion object {
        internal const val MAX_REDEEM_LINE_BYTES = 16 * 1024
        internal const val MAX_REDEEM_TOTAL_BYTES = 256 * 1024
        internal const val MAX_VERSION_BYTES = 256 * 1024
        internal const val MAX_STDERR_BYTES = 16 * 1024

        private class KeyReservation(var active: Int = 0)
        private val reservationLock = Any()
        private val reservations = mutableMapOf<Any, KeyReservation>()
        private val aliasLocks = java.util.concurrent.ConcurrentHashMap<Any, Any>()

        private fun aliasLockFor(slot: Any): Any = aliasLocks.computeIfAbsent(slot) { Any() }

        private val teardownExecutor = Executors.newCachedThreadPool { r ->
            Thread(r, "pairing-teardown").apply { isDaemon = true }
        }
    }
}

internal class LineTooLongException : IOException("pairing output exceeded limit")

/** Читает строки UTF-8 с жёстким лимитом длины одной строки и общего объёма, чтобы обрыв без `\n` не унёс память. */
internal fun readLinesBounded(input: InputStream, maxLineBytes: Int, maxTotalBytes: Int, onLine: (String) -> Unit) {
    val line = ByteArrayOutputStream(256)
    var total = 0
    while (true) {
        val b = input.read()
        if (b < 0) {
            if (line.size() > 0) onLine(decodeTrimCr(line))
            return
        }
        total++
        if (total > maxTotalBytes) throw LineTooLongException()
        if (b == '\n'.code) {
            onLine(decodeTrimCr(line))
            line.reset()
        } else {
            if (line.size() >= maxLineBytes) throw LineTooLongException()
            line.write(b)
        }
    }
}

private fun decodeTrimCr(buf: ByteArrayOutputStream): String {
    val bytes = buf.toByteArray()
    val len = if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) bytes.size - 1 else bytes.size
    return String(bytes, 0, len, Charsets.UTF_8)
}

internal fun readAllBounded(input: InputStream, maxBytes: Int): ByteArray {
    val out = ByteArrayOutputStream(256)
    val chunk = ByteArray(4096)
    while (true) {
        val n = input.read(chunk)
        if (n < 0) return out.toByteArray()
        if (out.size() + n > maxBytes) throw LineTooLongException()
        out.write(chunk, 0, n)
    }
}

/**
 * Сопряжение по коду agterm (docs/protocol/03 §1.6): синхронная обёртка над [PairingSession].
 */
class Pairer(
    private val store: HostRegistry,
    private val deviceName: String,
    private val key: PhoneKey = KeystorePhoneKey,
    private val transport: PairingTransport = SshPairingTransport,
    private val clock: PairingClock = SystemPairingClock,
    private val timing: PairingTiming = PairingTiming(),
) {
    sealed interface Step {
        data object Connecting : Step
        data class Confirm(val digits: String) : Step
        data object Finishing : Step
    }

    class Failed(override val text: UiText) : Exception(text.toString()), HasUiText

    fun pair(code: PairingCode, onStep: (Step) -> Unit): Host {
        val session = PairingSession(code, store, deviceName, key, transport, clock, timing)
        val result = try {
            session.runSync { st ->
                when (st) {
                    PairingState.Connecting -> onStep(Step.Connecting)
                    is PairingState.Confirming -> onStep(Step.Confirm(st.digits))
                    PairingState.Finishing -> onStep(Step.Finishing)
                    else -> Unit
                }
            }
        } finally {
            session.releaseKeyReservation()
        }
        return when (result) {
            is PairingState.Paired -> result.host
            is PairingState.HostKeyNotInCode -> throw HostKeyMismatch(result.text, result.presented)
            is PairingState.HostKeyChanged -> throw HostKeyMismatch(result.text, result.presented)
            is PairingState.PresenceNeeded -> throw PresenceNeeded(
                invalidated = result.text.id == R.string.presence_key_invalidated,
                refused = result.text.id == R.string.presence_refused,
            )
            PairingState.KeyRefused -> throw KeyRefused()
            PairingState.NotConfirmed -> throw Failed(UiText.of(R.string.pair_declined))
            PairingState.CodeRefused -> throw Failed(UiText.of(R.string.pair_code_refused, Host.nameAt(code.host)))
            is PairingState.Duplicate -> throw Failed(UiText.of(R.string.pair_already, result.existingName))
            PairingState.Removed -> throw Failed(UiText.of(R.string.pair_host_removed))
            is PairingState.Failed -> throw Failed(result.text)
            else -> throw Failed(UiText.of(R.string.pair_no_answer))
        }
    }
}

/** Имя телефона на хосте, как его чистит agterm (agtermCore `AuthorizedPhones.cleanName`): без пробелов, кавычек и управляющих, до 64 символов. */
fun cleanPhoneName(name: String): String =
    name.filter { !it.isISOControl() && !it.isWhitespace() && it !in "\"'`‘’“”" }.take(64)
