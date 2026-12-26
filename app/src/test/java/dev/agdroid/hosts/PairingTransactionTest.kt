package dev.agdroid.hosts

import com.google.crypto.tink.subtle.Ed25519Sign
import com.trilead.ssh2.auth.SignatureProxy
import com.trilead.ssh2.signature.ECDSASHA2Verify.ECDSASHA2NISTP256Verify
import dev.agdroid.R
import dev.agdroid.core.PairingCode
import dev.agdroid.core.UiText
import dev.agdroid.ssh.AbortHandle
import dev.agdroid.ssh.FakeMac
import dev.agdroid.ssh.HostCheck
import dev.agdroid.ssh.HostConnection
import dev.agdroid.ssh.PresenceNeeded
import dev.agdroid.ssh.dialHappyEyeballs
import dev.agdroid.ssh.ecKeyPair
import dev.agdroid.ssh.ecOpenSsh
import dev.agdroid.ssh.interleaveAddresses
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.net.URLEncoder
import java.security.KeyPair
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Транзакция сопряжения ([PairingSession], [RedeemReplies], [readLinesBounded]) против настоящего sshd ([FakeMac]).
 */
class PairingTransactionTest {
    private val macs = mutableListOf<FakeMac>()

    private fun newMac(): FakeMac = FakeMac().also { macs += it }

    @After fun tearDown() {
        macs.forEach { runCatching { it.close() } }
        macs.clear()
    }

    private class MemoryHosts : HostRegistry {
        private val lock = Any()
        val list = mutableListOf<Host>()
        val saveEvents = CopyOnWriteArrayList<Pair<Host, Boolean>>()
        val syncCount = AtomicInteger()

        override fun all(): List<Host> = synchronized(lock) { list.toList() }

        override fun save(host: Host) = save(host, notify = true)

        override fun save(host: Host, notify: Boolean) {
            synchronized(lock) {
                val at = list.indexOfFirst { it.address.equals(host.address, true) && it.port == host.port && it.user == host.user }
                if (at < 0) list += host else list[at] = host
            }
            saveEvents += host to notify
            if (notify) sync()
        }

        override fun commitPaired(
            address: String,
            port: Int,
            user: String,
            notify: Boolean,
            build: (existing: Host?) -> Host?,
        ): CommitResult {
            val result = synchronized(lock) {
                val at = list.indexOfFirst { it.address.equals(address, true) && it.port == port && it.user == user }
                val existing = list.getOrNull(at)
                if (existing?.presence == true) return@synchronized CommitResult.Duplicate(existing.name)
                val host = build(existing) ?: return@synchronized CommitResult.Aborted
                if (at < 0) list += host else list[at] = host
                CommitResult.Saved(host)
            }
            if (result is CommitResult.Saved) {
                saveEvents += result.host to notify
                if (notify) sync()
            }
            return result
        }

        override fun updateIfPresent(
            address: String,
            port: Int,
            user: String,
            hostKey: String,
            notify: Boolean,
            recordId: String?,
            strictRecordId: Boolean,
            transform: (Host) -> Host?,
        ): Host? {
            val updated = synchronized(lock) {
                val at = list.indexOfFirst {
                    it.address.equals(address, true) && it.port == port && it.user == user &&
                        it.hostKey == hostKey &&
                        (if (strictRecordId) it.recordId == recordId else (recordId == null || it.recordId == recordId))
                }
                if (at < 0) return@synchronized null
                val next = transform(list[at]) ?: return@synchronized null
                list[at] = next
                next
            }
            if (updated != null && notify) sync()
            return updated
        }

        override fun sync() { syncCount.incrementAndGet() }

        override fun remove(host: Host) {
            synchronized(lock) { list.removeAll { it.address.equals(host.address, true) && it.port == host.port && it.user == host.user } }
            sync()
        }
    }

    /** Ключ, который действительно меняет пару при каждом `prepare(fresh = true)` (как Android Keystore `renew`). */
    private class RotatingPhoneKey(
        initial: KeyPair = ecKeyPair(),
        var unlockHandler: () -> Unit = {},
    ) : PhoneKey {
        @Volatile var current: KeyPair = initial
        val prepareCalls = CopyOnWriteArrayList<Boolean>()
        val unlockCalls = AtomicInteger()

        override fun prepare(fresh: Boolean) {
            prepareCalls += fresh
            if (fresh) current = ecKeyPair()
        }

        override fun unlock() {
            unlockCalls.incrementAndGet()
            unlockHandler()
        }

        override fun publicLine(comment: String) = ecOpenSsh(current) + " " + comment
        override fun auth() = HostConnection.Auth.Key(current)
    }

    /** Управляемые виртуальные часы для точной проверки дедлайнов 15 с и 150 с без реального ожидания. */
    private class FakePairingClock : PairingClock {
        private class Entry(val fireAtMs: Long, val action: () -> Unit, @Volatile var cancelled: Boolean = false)
        private val lock = Any()
        private var now = 0L
        private val entries = mutableListOf<Entry>()

        override fun nowMs(): Long = synchronized(lock) { now }

        override fun schedule(delayMs: Long, action: () -> Unit): AutoCloseable {
            val e = Entry(synchronized(lock) { now + delayMs.coerceAtLeast(0L) }, action)
            synchronized(lock) { entries += e }
            return AutoCloseable { e.cancelled = true }
        }

        fun advanceBy(deltaMs: Long) {
            val due = synchronized(lock) {
                now += deltaMs
                val ready = entries.filter { !it.cancelled && it.fireAtMs <= now }
                entries.removeAll(ready.toSet())
                ready
            }
            due.forEach { if (!it.cancelled) it.action() }
        }

        /** Двигает монотонные часы без запуска отложенных коллбэков (проверяет прямой guard на дедлайн). */
        fun advanceWithoutFiring(deltaMs: Long) {
            synchronized(lock) { now += deltaMs }
        }
    }

    private fun inviteCode(
        mac: FakeMac,
        fingerprint: String = mac.hostFingerprint,
        confirm: Boolean = true,
        addInviteToMac: Boolean = true,
    ): Pair<PairingCode, String> {
        val seed = ByteArray(32) { (it * 7 + 3).toByte() }
        val pub = Ed25519Sign.KeyPair.newKeyPairFromSeed(seed).publicKey
        val blob = java.io.ByteArrayOutputStream().apply {
            fun str(b: ByteArray) { write(java.nio.ByteBuffer.allocate(4).putInt(b.size).array()); write(b) }
            str("ssh-ed25519".toByteArray()); str(pub)
        }.toByteArray()
        val inviteLine = "ssh-ed25519 " + Base64.getEncoder().encodeToString(blob)
        if (addInviteToMac) mac.allowed += inviteLine
        fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
        val cFlag = if (confirm) "&c=1" else ""
        val code = PairingCode.parse(
            "agterm://host?h=127.0.0.1&p=${mac.port}&u=me&fp=${enc(fingerprint)}&k=${enc(Base64.getEncoder().encodeToString(seed))}$cFlag"
        )
        return code to inviteLine
    }

    private fun awaitState(session: PairingSession, timeoutMs: Long = 10_000, pred: (PairingState) -> Boolean): PairingState {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val s = session.state.value
            if (pred(s)) return s
            Thread.sleep(20)
        }
        throw AssertionError("timeout waiting for state, current=${session.state.value}")
    }

    @Test fun preInviteUnlockFailureLeavesInviteUntouchedAndRetrySucceeds() {
        val mac = newMac()
        val (code, inviteLine) = inviteCode(mac)
        val hosts = MemoryHosts()
        var allowUnlock = false
        val key = RotatingPhoneKey(unlockHandler = { if (!allowUnlock) throw PresenceNeeded() })
        val session = PairingSession(code, hosts, "TestPhone", key)

        session.start()
        val st1 = awaitState(session) { it is PairingState.PresenceNeeded }
        assertTrue(st1 is PairingState.PresenceNeeded)
        // инвайт не тронут: ни одного SSH-входа и ни одного redeem
        assertEquals(0, mac.authAttempts.get())
        assertEquals(0, mac.redeemCalls)
        assertTrue(inviteLine in mac.allowed)
        assertTrue(hosts.all().isEmpty())

        // повтор после разрешения биометрии использует тот же ключ и завершается успешно
        val keyBeforeRetry = ecOpenSsh(key.current)
        allowUnlock = true
        session.start()
        val st2 = awaitState(session) { it is PairingState.Paired }
        assertTrue(st2 is PairingState.Paired)
        assertEquals(listOf(true), key.prepareCalls) // prepare не пересоздавал ключ на Retry
        assertEquals(keyBeforeRetry, ecOpenSsh(key.current))
        assertEquals(1, hosts.all().size)
    }

    @Test fun samePublicKeyLineReusedAcrossRetryAndSuspendResumeWithZeroSavedHosts() {
        val mac = newMac()
        val (code, _) = inviteCode(mac)
        val hosts = MemoryHosts()
        val key = RotatingPhoneKey()
        val firstConfirmShown = CountDownLatch(1)
        val attemptCount = AtomicInteger()

        mac.redeemHandler = { ctx ->
            val n = attemptCount.incrementAndGet()
            if (n == 1) {
                // 1-я попытка: шлём цифры и ждём, пока приложение уйдёт в фон (suspend)
                ctx.writeLine("""{"confirm":"111222","expires":1}""")
                firstConfirmShown.countDown()
                Thread.sleep(5_000)
            } else {
                // 2-я попытка после resume: завершаем нормально
                ctx.installKey()
                ctx.writeLine("""{"confirm":"333444","expires":1}""")
                ctx.writeLine("""{"added":true,"phone":{"id":"p-reuse","name":"TestPhone","paired":"2026-12-26"}}""")
                ctx.exit(0)
            }
        }

        val session = PairingSession(code, hosts, "TestPhone", key)
        session.start()
        assertTrue(firstConfirmShown.await(5, TimeUnit.SECONDS))
        awaitState(session) { it == PairingState.Confirming("111222") }
        assertTrue(hosts.all().isEmpty())

        // уход в фон до пиннинга -> возврат на экран: 0 сохранённых хостов, но ключ не ротируется
        session.suspend()
        session.resume()
        val paired = awaitState(session) { it is PairingState.Paired } as PairingState.Paired
        assertEquals("p-reuse", paired.host.phoneId)
        assertEquals(listOf(true), key.prepareCalls) // prepare(fresh = true) ровно один раз
        assertEquals(2, mac.redeemKeys.size)
        assertEquals(mac.redeemKeys[0], mac.redeemKeys[1])
    }

    @Test fun declinedConfirmationPerformsZeroOwnKeyRecovery() {
        val mac = newMac()
        val (code, _) = inviteCode(mac)
        val hosts = MemoryHosts()
        val key = RotatingPhoneKey()
        // даже если сервер ошибочно установил ключ при confirmed:false, клиент не имеет права восстанавливаться
        mac.redeemInstallsKey = true
        mac.redeemReplies = listOf("""{"confirm":"654321","expires":1}""", """{"added":false,"confirmed":false}""")

        val session = PairingSession(code, hosts, "TestPhone", key)
        session.start()
        assertEquals(PairingState.NotConfirmed, awaitState(session) { it == PairingState.NotConfirmed })
        val ownKey = ecOpenSsh(key.current)
        assertEquals(0, mac.authKeys.count { it == ownKey })
        assertTrue(hosts.all().isEmpty())
    }

    @Test fun hostKeyNotInCodeAndHostKeyChangedPerformZeroOwnKeyRecovery() {
        val mac1 = newMac()
        val mac2 = newMac()
        val hosts = MemoryHosts()
        val key = RotatingPhoneKey()

        // 1. Ключ хоста не входит в отпечатки QR -> 0 redeem и 0 попыток своим ключом
        val wrongFp = "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(ByteArray(32) { 1 })
        val (badCode, _) = inviteCode(mac1, fingerprint = wrongFp)
        val s1 = PairingSession(badCode, hosts, "TestPhone", key)
        s1.start()
        val st1 = awaitState(s1) { it is PairingState.HostKeyNotInCode } as PairingState.HostKeyNotInCode
        assertEquals(mac1.hostFingerprint, st1.presented)
        assertEquals(0, mac1.redeemCalls)
        assertEquals(0, mac1.authAttempts.get())

        // 2. Ключ хоста сменился между redeem (mac1) и входом своим ключом (mac2) -> HostKeyChanged, 0 сохранений
        val (goodCode, _) = inviteCode(mac1, confirm = false)
        mac1.redeemReplies = listOf("""{"added":true,"phone":{"id":"p1","name":"TestPhone","paired":"2026-12-26"}}""")
        val dialNumber = AtomicInteger()
        val switchingTransport = PairingTransport { host, _, user, check, auth ->
            val targetPort = if (dialNumber.incrementAndGet() == 1) mac1.port else mac2.port
            SshPairingTransport.open(host, targetPort, user, check, auth)
        }
        val s2 = PairingSession(goodCode, hosts, "TestPhone", key, transport = switchingTransport)
        s2.start()
        val st2 = awaitState(s2) { it is PairingState.HostKeyChanged } as PairingState.HostKeyChanged
        assertEquals(mac2.hostFingerprint, st2.presented)
        assertTrue(hosts.all().isEmpty())
    }

    @Test fun userCancelDuringConfirmationPerformsZeroOwnKeyRecoveryAndSavesNothing() {
        val mac = newMac()
        val (code, _) = inviteCode(mac)
        val hosts = MemoryHosts()
        val key = RotatingPhoneKey()
        val digitsSent = CountDownLatch(1)
        val releaseServer = CountDownLatch(1)

        mac.redeemHandler = { ctx ->
            ctx.writeLine("""{"confirm":"246810","expires":1}""")
            digitsSent.countDown()
            releaseServer.await(5, TimeUnit.SECONDS)
            ctx.installKey()
            runCatching {
                ctx.writeLine("""{"added":true,"phone":{"id":"late","name":"TestPhone","paired":"2026-12-26"}}""")
                ctx.exit(0)
            }
        }

        val session = PairingSession(code, hosts, "TestPhone", key)
        session.start()
        assertTrue(digitsSent.await(5, TimeUnit.SECONDS))
        awaitState(session) { it == PairingState.Confirming("246810") }

        session.cancel()
        releaseServer.countDown()
        Thread.sleep(200)

        val ownKey = ecOpenSsh(key.current)
        assertEquals(0, mac.authKeys.count { it == ownKey })
        assertTrue(hosts.all().isEmpty())
    }

    @Test fun spentInviteRecoversViaOneOwnKeyLoginAndRefusalWithoutKeyIsCodeRefused() {
        val mac = newMac()
        val hosts = MemoryHosts()
        val key = RotatingPhoneKey()
        // 1. Инвайт уже потрачен (не в allowed), но ключ телефона уже установлен -> 1 вход своим ключом и успех
        val (code, _) = inviteCode(mac, confirm = false, addInviteToMac = false)
        // сначала подготавливаем ключ заранее и кладём его на мак (имитируем уже установленный ключ)
        val preKey = ecKeyPair()
        val fixedKey = object : PhoneKey {
            override fun publicLine(comment: String) = ecOpenSsh(preKey) + " " + comment
            override fun auth() = HostConnection.Auth.Key(preKey)
        }
        mac.allowed += ecOpenSsh(preKey)

        val s1 = PairingSession(code, hosts, "TestPhone", fixedKey)
        s1.start()
        val paired = awaitState(s1) { it is PairingState.Paired } as PairingState.Paired
        assertEquals(mac.hostKeyLine, paired.host.hostKey)
        assertEquals("mac", paired.host.kind)
        assertEquals(0, mac.redeemCalls)
        assertEquals(1, mac.authKeys.count { it == ecOpenSsh(preKey) })

        // 2. Инвайт потрачен и ключа телефона на маке нет -> ровно 1 вход своим ключом -> CodeRefused
        val mac2 = newMac()
        val (code2, _) = inviteCode(mac2, confirm = false, addInviteToMac = false)
        val hosts2 = MemoryHosts()
        val s2 = PairingSession(code2, hosts2, "TestPhone", key)
        s2.start()
        assertEquals(PairingState.CodeRefused, awaitState(s2) { it == PairingState.CodeRefused })
        assertEquals(1, mac2.authKeys.count { it == ecOpenSsh(key.current) })
        assertTrue(hosts2.all().isEmpty())
    }

    @Test fun droppedRedeemWithoutExitAndAddedFalseWithPhoneHandleRecoveryCleanly() {
        // A. Обрыв redeem без exit-status после установки ключа -> восстановление одним входом своим ключом
        val mac1 = newMac()
        val (code1, _) = inviteCode(mac1, confirm = true)
        mac1.redeemInstallsKey = true
        mac1.redeemDropWithoutExit = true
        mac1.redeemReplies = listOf("""{"confirm":"112233","expires":1}""")
        val hosts1 = MemoryHosts()
        val key1 = RotatingPhoneKey()

        val s1 = PairingSession(code1, hosts1, "TestPhone", key1)
        s1.start()
        val paired1 = awaitState(s1) { it is PairingState.Paired } as PairingState.Paired
        assertEquals(mac1.hostKeyLine, paired1.host.hostKey)
        assertEquals(1, mac1.authKeys.count { it == ecOpenSsh(key1.current) })

        // B. Обрыв confirm redeem без установки ключа -> 1 вход своим ключом -> NotConfirmed
        val mac2 = newMac()
        val (code2, _) = inviteCode(mac2, confirm = true)
        mac2.redeemInstallsKey = false
        mac2.redeemDropWithoutExit = true
        mac2.redeemReplies = listOf("""{"confirm":"445566","expires":1}""")
        val hosts2 = MemoryHosts()
        val key2 = RotatingPhoneKey()

        val s2 = PairingSession(code2, hosts2, "TestPhone", key2)
        s2.start()
        assertEquals(PairingState.NotConfirmed, awaitState(s2) { it == PairingState.NotConfirmed })
        assertEquals(1, mac2.authKeys.count { it == ecOpenSsh(key2.current) })
        assertTrue(hosts2.all().isEmpty())

        // C. Ключ уже был установлен ранее: added:false + phone -> нормальное завершение с phoneId
        val mac3 = newMac()
        val (code3, _) = inviteCode(mac3, confirm = false)
        mac3.redeemInstallsKey = true
        mac3.redeemReplies = listOf("""{"added":false,"phone":{"id":"already-77","name":"TestPhone","paired":"2026-12-20"}}""")
        val hosts3 = MemoryHosts()
        val key3 = RotatingPhoneKey()

        val s3 = PairingSession(code3, hosts3, "TestPhone", key3)
        s3.start()
        val paired3 = awaitState(s3) { it is PairingState.Paired } as PairingState.Paired
        assertEquals("already-77", paired3.host.phoneId)
    }

    @Test fun confirmFirstDigitsDeadlineAt15SecondsWithInjectedClock() {
        val mac = newMac()
        val (code, _) = inviteCode(mac, confirm = true)
        val clock = FakePairingClock()
        val malformedSent = CountDownLatch(1)

        mac.redeemHandler = { ctx ->
            // битые и не-ASCII цифры не засчитываются и не снимают дедлайн 15 с
            ctx.writeLine("""not-json""")
            ctx.writeLine("""{"confirm":"12345"}""")
            ctx.writeLine("""{"confirm":"1234567"}""")
            ctx.writeLine("""{"confirm":"12ab56"}""")
            ctx.writeLine("""{"confirm":123456}""")
            ctx.writeLine("""{"confirm":"١٢٣٤٥٦"}""")
            malformedSent.countDown()
            Thread.sleep(10_000)
        }

        val hosts = MemoryHosts()
        val key = RotatingPhoneKey()
        val session = PairingSession(code, hosts, "TestPhone", key, clock = clock)
        session.start()
        assertTrue(malformedSent.await(5, TimeUnit.SECONDS))
        awaitState(session) { it == PairingState.WaitingForHost }

        clock.advanceBy(14_999)
        Thread.sleep(80)
        assertEquals(PairingState.WaitingForHost, session.state.value)

        // ровно в 15_000 мс дедлайн первых 6 цифр обрывает redeem; ключ не установлен -> NotConfirmed
        clock.advanceBy(1)
        assertEquals(PairingState.NotConfirmed, awaitState(session) { it == PairingState.NotConfirmed })
        assertTrue(hosts.all().isEmpty())
    }

    @Test fun confirmOverallDeadlineAt150SecondsFromStartWithInjectedClock() {
        val mac = newMac()
        val (code, _) = inviteCode(mac, confirm = true)
        val clock = FakePairingClock()
        val sendDigits = CountDownLatch(1)
        val digitsDelivered = CountDownLatch(1)

        mac.redeemHandler = { ctx ->
            sendDigits.await(5, TimeUnit.SECONDS)
            ctx.writeLine("""{"confirm":"482910","expires":1}""")
            ctx.writeLine("""{"confirm":"999999","expires":1}""") // дубликат игнорируется
            digitsDelivered.countDown()
            Thread.sleep(10_000)
        }

        val hosts = MemoryHosts()
        val key = RotatingPhoneKey()
        val session = PairingSession(code, hosts, "TestPhone", key, clock = clock)
        session.start()
        awaitState(session) { it == PairingState.WaitingForHost }

        // цифры приходят на 10-й секунде от старта
        clock.advanceBy(10_000)
        sendDigits.countDown()
        assertTrue(digitsDelivered.await(5, TimeUnit.SECONDS))
        awaitState(session) { it == PairingState.Confirming("482910") }

        // на 15-й секунде не обрывается (цифры уже пришли), и на 149_999 мс всё ещё ждёт
        clock.advanceBy(5_000)
        Thread.sleep(50)
        assertEquals(PairingState.Confirming("482910"), session.state.value)
        clock.advanceBy(134_999)
        Thread.sleep(50)
        assertEquals(PairingState.Confirming("482910"), session.state.value)

        // ровно в 150_000 мс от старта (НЕ от прихода цифр!) общий дедлайн завершает попытку
        clock.advanceBy(1)
        assertEquals(PairingState.NotConfirmed, awaitState(session) { it == PairingState.NotConfirmed })
        assertTrue(hosts.all().isEmpty())
    }

    @Test fun boundedPartialLinesAbortOversizedUnterminatedStreamWithoutOom() {
        val oversized = ByteArray(PairingSession.MAX_REDEEM_LINE_BYTES + 1) { 'x'.code.toByte() }
        var failed = false
        try {
            readLinesBounded(
                ByteArrayInputStream(oversized),
                PairingSession.MAX_REDEEM_LINE_BYTES,
                PairingSession.MAX_REDEEM_TOTAL_BYTES,
            ) {}
        } catch (_: LineTooLongException) {
            failed = true
        }
        assertTrue("должно оборваться по лимиту длины строки", failed)

        // то же самое в реальном redeem против FakeMac: канал обрывается без зависания и без OOM
        val mac = newMac()
        val (code, _) = inviteCode(mac, confirm = false)
        mac.redeemHandler = { ctx ->
            ctx.writeRaw(ByteArray(PairingSession.MAX_REDEEM_LINE_BYTES + 256) { 'A'.code.toByte() })
            ctx.drop()
        }
        val hosts = MemoryHosts()
        val key = RotatingPhoneKey()
        val session = PairingSession(code, hosts, "TestPhone", key)
        session.start()
        val st = awaitState(session) { it is PairingState.KeyRefused || it is PairingState.CodeRefused }
        assertTrue(st is PairingState.KeyRefused || st is PairingState.CodeRefused)
    }

    @Test fun versionProbeFailureDelayRenameRemovalAndSuspendAfterPin() {
        // 1. Падение version --json после пиннинга оставляет хост сохранённым с kind="unknown", а sync зовётся после закрытия
        val mac1 = newMac()
        val (code1, _) = inviteCode(mac1, confirm = false)
        mac1.redeemReplies = listOf("""{"added":true,"phone":{"id":"p1","name":"TestPhone","paired":"2026-12-26"}}""")
        mac1.versionHandler = { it.exit(1) }
        val hosts1 = MemoryHosts()
        val s1 = PairingSession(code1, hosts1, "TestPhone", RotatingPhoneKey())
        s1.start()
        val paired1 = awaitState(s1) { it is PairingState.Paired } as PairingState.Paired
        assertEquals("unknown", paired1.host.kind)
        assertEquals(listOf(paired1.host), hosts1.all())
        // при пиннинге save был с notify=false, а sync вызван после закрытия канала
        assertEquals(false, hosts1.saveEvents.first().second)
        assertEquals(1, hosts1.syncCount.get())

        // 2. Задержка version --json + переименование пользователем: поздний ответ обновляет kind, но не затирает имя
        val mac2 = newMac()
        val (code2, _) = inviteCode(mac2, confirm = false)
        mac2.redeemReplies = listOf("""{"added":true,"phone":{"id":"p2","name":"TestPhone","paired":"2026-12-26"}}""")
        val probeEntered = CountDownLatch(1)
        val releaseProbe = CountDownLatch(1)
        mac2.versionHandler = { ctx ->
            probeEntered.countDown()
            releaseProbe.await(5, TimeUnit.SECONDS)
            ctx.writeLine(mac2.version)
            ctx.exit(0)
        }
        val hosts2 = MemoryHosts()
        val s2 = PairingSession(code2, hosts2, "TestPhone", RotatingPhoneKey())
        s2.start()
        assertTrue(probeEntered.await(5, TimeUnit.SECONDS))
        // хост уже сохранён до завершения version --json, а sync ещё не звался (нет встречного звонка WatchService)
        assertEquals(1, hosts2.all().size)
        assertEquals("unknown", hosts2.all().single().kind)
        assertEquals(0, hosts2.syncCount.get())
        // пользователь переименовывает хост во время зондирования
        val renamed = hosts2.all().single().copy(name = "Studio Mac")
        hosts2.save(renamed, notify = false)
        releaseProbe.countDown()
        val paired2 = awaitState(s2) { it is PairingState.Paired } as PairingState.Paired
        assertEquals("Studio Mac", paired2.host.name)
        assertEquals("mac", paired2.host.kind)
        assertEquals("Studio Mac", hosts2.all().single().name)
        assertEquals("mac", hosts2.all().single().kind)

        // 3. Задержка version --json + удаление хоста: поздний ответ НЕ воскрешает и НЕ публикует Paired
        val mac3 = newMac()
        val (code3, _) = inviteCode(mac3, confirm = false)
        mac3.redeemReplies = listOf("""{"added":true,"phone":{"id":"p3","name":"TestPhone","paired":"2026-12-26"}}""")
        val probe3 = CountDownLatch(1)
        val release3 = CountDownLatch(1)
        mac3.versionHandler = { ctx ->
            probe3.countDown()
            release3.await(5, TimeUnit.SECONDS)
            ctx.writeLine(mac3.version)
            ctx.exit(0)
        }
        val hosts3 = MemoryHosts()
        val s3 = PairingSession(code3, hosts3, "TestPhone", RotatingPhoneKey())
        s3.start()
        assertTrue(probe3.await(5, TimeUnit.SECONDS))
        hosts3.remove(hosts3.all().single())
        assertTrue(hosts3.all().isEmpty())
        release3.countDown()
        assertEquals(PairingState.Removed, awaitState(s3) { it == PairingState.Removed })
        assertTrue("поздний probe не должен воскрешать удалённый хост", hosts3.all().isEmpty())

        // 4. Уход в фон во время version --json после пиннинга оставляет хост Paired с kind="unknown"
        val mac4 = newMac()
        val (code4, _) = inviteCode(mac4, confirm = false)
        mac4.redeemReplies = listOf("""{"added":true,"phone":{"id":"p4","name":"TestPhone","paired":"2026-12-26"}}""")
        val probe4 = CountDownLatch(1)
        val probeInterrupted = CountDownLatch(1)
        mac4.versionHandler = { ctx ->
            probe4.countDown()
            try {
                Thread.sleep(10_000)
            } catch (_: InterruptedException) {
            } finally {
                probeInterrupted.countDown()
            }
        }
        val hosts4 = MemoryHosts()
        val s4 = PairingSession(code4, hosts4, "TestPhone", RotatingPhoneKey())
        s4.start()
        assertTrue(probe4.await(5, TimeUnit.SECONDS))
        s4.suspend()
        val st4 = awaitState(s4) { it is PairingState.Paired } as PairingState.Paired
        assertEquals("unknown", st4.host.kind)
        assertEquals("unknown", hosts4.all().single().kind)
        // возврат на экран не запускает сопряжение заново
        s4.resume()
        assertEquals(st4, s4.state.value)
        // после закрытия канала sync вызывается ровно один раз
        val deadline = System.currentTimeMillis() + 3_000
        while (hosts4.syncCount.get() < 1 && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertEquals(1, hosts4.syncCount.get())
    }

    @Test fun heldSshOpenAndExecRespectDeadlinesAndCancelWithoutBlockingCaller() {
        // 1. Зависший SSH OPEN на phone redeem: дедлайн 15 с обрывает его до EXEC и не шлёт поздний EXEC
        val mac1 = newMac()
        val (code1, _) = inviteCode(mac1, confirm = true)
        val open1 = CountDownLatch(1)
        val open1Finished = CountDownLatch(1)
        val release1 = CountDownLatch(1)
        val exec1Count = AtomicInteger()
        mac1.onExec = { exec1Count.incrementAndGet() }
        mac1.onChannelOpen = { n ->
            if (n == 1) {
                open1.countDown()
                release1.await(10, TimeUnit.SECONDS)
                open1Finished.countDown()
            }
        }
        val clock1 = FakePairingClock()
        val hosts1 = MemoryHosts()
        val s1 = PairingSession(code1, hosts1, "TestPhone", RotatingPhoneKey(), clock = clock1)
        s1.start()
        assertTrue(open1.await(5, TimeUnit.SECONDS))
        clock1.advanceBy(15_000)
        assertEquals(PairingState.NotConfirmed, awaitState(s1) { it == PairingState.NotConfirmed })
        release1.countDown()
        assertTrue(open1Finished.await(5, TimeUnit.SECONDS))
        assertEquals("просроченный redeem не должен прислать поздний EXEC", 0, exec1Count.get())

        // 2. Зависший SSH EXEC на phone redeem: дедлайн 15 с обрывает его
        val mac2 = newMac()
        val (code2, _) = inviteCode(mac2, confirm = true)
        val exec2 = CountDownLatch(1)
        val release2 = CountDownLatch(1)
        mac2.onExec = { cmd ->
            if (cmd.contains("phone redeem")) {
                exec2.countDown()
                release2.await(10, TimeUnit.SECONDS)
            }
        }
        val clock2 = FakePairingClock()
        val hosts2 = MemoryHosts()
        val s2 = PairingSession(code2, hosts2, "TestPhone", RotatingPhoneKey(), clock = clock2)
        s2.start()
        assertTrue(exec2.await(5, TimeUnit.SECONDS))
        clock2.advanceBy(15_000)
        assertEquals(PairingState.NotConfirmed, awaitState(s2) { it == PairingState.NotConfirmed })
        release2.countDown()

        // 3. Зависший SSH OPEN на version --json: дедлайн 15 с оставляет хост Paired с kind="unknown", 1 sync, 0 version EXEC
        val mac3 = newMac()
        val (code3, _) = inviteCode(mac3, confirm = false)
        mac3.redeemReplies = listOf("""{"added":true,"phone":{"id":"v-open","name":"TestPhone","paired":"2026-12-26"}}""")
        val open3 = CountDownLatch(1)
        val open3Finished = CountDownLatch(1)
        val release3 = CountDownLatch(1)
        val versionExec3 = AtomicInteger()
        mac3.onExec = { cmd -> if (cmd.contains("version --json")) versionExec3.incrementAndGet() }
        mac3.onChannelOpen = { n ->
            if (n == 2) {
                open3.countDown()
                release3.await(10, TimeUnit.SECONDS)
                open3Finished.countDown()
            }
        }
        val clock3 = FakePairingClock()
        val hosts3 = MemoryHosts()
        val s3 = PairingSession(code3, hosts3, "TestPhone", RotatingPhoneKey(), clock = clock3)
        s3.start()
        assertTrue(open3.await(5, TimeUnit.SECONDS))
        assertEquals(0, hosts3.syncCount.get())
        clock3.advanceBy(15_000)
        val paired3 = awaitState(s3) { it is PairingState.Paired } as PairingState.Paired
        assertEquals("unknown", paired3.host.kind)
        assertEquals(1, hosts3.syncCount.get())
        release3.countDown()
        assertTrue(open3Finished.await(5, TimeUnit.SECONDS))
        assertEquals("просроченный version не должен исполнить поздний EXEC", 0, versionExec3.get())

        // 4. Зависший SSH EXEC на version --json: suspend() возвращается сразу (не ждёт монитор sshlib),
        //    хост остаётся Paired("unknown") и sync зовётся ровно один раз после разрыва сокета
        val mac4 = newMac()
        val (code4, _) = inviteCode(mac4, confirm = false)
        mac4.redeemReplies = listOf("""{"added":true,"phone":{"id":"v-exec","name":"TestPhone","paired":"2026-12-26"}}""")
        val exec4 = CountDownLatch(1)
        val release4 = CountDownLatch(1)
        mac4.onExec = { cmd ->
            if (cmd.contains("version --json")) {
                exec4.countDown()
                release4.await(10, TimeUnit.SECONDS)
            }
        }
        val hosts4 = MemoryHosts()
        val s4 = PairingSession(code4, hosts4, "TestPhone", RotatingPhoneKey())
        s4.start()
        assertTrue(exec4.await(5, TimeUnit.SECONDS))
        val t0 = System.nanoTime()
        s4.suspend()
        val suspendMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
        assertTrue("suspend не должен блокировать вызывающий поток (было $suspendMs мс)", suspendMs < 500)
        val paired4 = awaitState(s4) { it is PairingState.Paired } as PairingState.Paired
        assertEquals("unknown", paired4.host.kind)
        val syncDeadline = System.currentTimeMillis() + 3_000
        while (hosts4.syncCount.get() < 1 && System.currentTimeMillis() < syncDeadline) Thread.sleep(20)
        assertEquals(1, hosts4.syncCount.get())
        release4.countDown()

        // 5. Back (cancel) во время зависшего SSH OPEN на redeem возвращается сразу и не шлёт EXEC
        val mac5 = newMac()
        val (code5, _) = inviteCode(mac5, confirm = true)
        val open5 = CountDownLatch(1)
        val open5Finished = CountDownLatch(1)
        val release5 = CountDownLatch(1)
        val exec5Count = AtomicInteger()
        mac5.onExec = { exec5Count.incrementAndGet() }
        mac5.onChannelOpen = { n ->
            if (n == 1) {
                open5.countDown()
                release5.await(10, TimeUnit.SECONDS)
                open5Finished.countDown()
            }
        }
        val hosts5 = MemoryHosts()
        val s5 = PairingSession(code5, hosts5, "TestPhone", RotatingPhoneKey())
        s5.start()
        assertTrue(open5.await(5, TimeUnit.SECONDS))
        val c0 = System.nanoTime()
        s5.cancel()
        val cancelMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - c0)
        assertTrue("cancel не должен блокировать вызывающий поток (было $cancelMs мс)", cancelMs < 500)
        release5.countDown()
        assertTrue(open5Finished.await(5, TimeUnit.SECONDS))
        assertEquals(0, exec5Count.get())
        assertTrue(hosts5.all().isEmpty())
    }

    @Test fun heldTeardownAndReleasedOpenNeverIssuesLateSshExec() {
        val mac = newMac()
        val (code, _) = inviteCode(mac, confirm = true)
        val openHeld = CountDownLatch(1)
        val releaseOpen = CountDownLatch(1)
        val openDone = CountDownLatch(1)
        val clientExitedOpenGuard = CountDownLatch(1)
        val teardownQueued = CountDownLatch(1)
        val releaseTeardown = CountDownLatch(1)
        val execCalls = AtomicInteger()

        mac.onExec = { execCalls.incrementAndGet() }
        mac.onChannelOpen = { n ->
            if (n == 1) {
                openHeld.countDown()
                releaseOpen.await(10, TimeUnit.SECONDS)
                openDone.countDown()
            }
        }

        // обёртка над SshPairingTransport сигналит барьер ровно когда клиент прошёл OPEN->EXEC guard и вышел
        val observedTransport = object : AbortablePairingTransport {
            override fun open(
                host: String,
                port: Int,
                user: String,
                check: HostCheck,
                auth: HostConnection.Auth,
                abort: AbortHandle,
            ): PairingConnection {
                val inner = SshPairingTransport.open(host, port, user, check, auth, abort)
                return object : PairingConnection by inner {
                    override fun open(command: String): PairingChannel {
                        try {
                            return inner.open(command)
                        } finally {
                            clientExitedOpenGuard.countDown()
                        }
                    }
                }
            }
        }

        val hosts = MemoryHosts()
        val session = PairingSession(
            code = code,
            store = hosts,
            deviceName = "TestPhone",
            key = RotatingPhoneKey(),
            transport = observedTransport,
            teardownRunner = { task ->
                teardownQueued.countDown()
                Thread {
                    releaseTeardown.await(10, TimeUnit.SECONDS)
                    task.run()
                }.start()
            },
        )
        session.start()
        assertTrue(openHeld.await(5, TimeUnit.SECONDS))

        // отменяем попытку и УДЕРЖИВАЕМ фоновый teardown: сокет ещё жив, но abort.markAborted() уже поднят синхронно
        session.cancel()
        assertTrue(teardownQueued.await(5, TimeUnit.SECONDS))
        // отпускаем SSH OPEN, пока сокет ещё не закрыт teardown-потоком -> клиент обязан пройти guard и выйти с 0 EXEC
        releaseOpen.countDown()
        assertTrue(openDone.await(5, TimeUnit.SECONDS))
        assertTrue("клиент должен завершиться на OPEN->EXEC guard ДО освобождения teardown", clientExitedOpenGuard.await(5, TimeUnit.SECONDS))
        releaseTeardown.countDown()

        assertEquals("даже при задержанном teardown освобождённый OPEN не смеет слать SSH EXEC", 0, execCalls.get())
        assertTrue(hosts.all().isEmpty())
    }

    @Test fun redeemStdinWriteFencedOnCancelSuspendAndWithheldDeadline() {
        fun runStdinFenceCase(mode: String) {
            val mac = newMac()
            val (code, _) = inviteCode(mac, confirm = true)
            val stdinGetterEntered = CountDownLatch(1)
            val releaseStdinGetter = CountDownLatch(1)
            val clientFinishedRedeem = CountDownLatch(1)
            val teardownQueued = CountDownLatch(1)
            val releaseTeardown = CountDownLatch(1)
            val writtenBytes = AtomicInteger()
            val ownDials = AtomicInteger()
            val dialNum = AtomicInteger()
            val clock = FakePairingClock()

            val gatedTransport = object : AbortablePairingTransport {
                override fun open(
                    host: String,
                    port: Int,
                    user: String,
                    check: HostCheck,
                    auth: HostConnection.Auth,
                    abort: AbortHandle,
                ): PairingConnection {
                    if (dialNum.incrementAndGet() > 1) ownDials.incrementAndGet()
                    val inner = SshPairingTransport.open(host, port, user, check, auth, abort)
                    return object : PairingConnection by inner {
                        override fun open(command: String): PairingChannel {
                            val ch = inner.open(command)
                            return object : PairingChannel by ch {
                                override val stdin: java.io.OutputStream
                                    get() {
                                        if (mode != "post_drainer") {
                                            stdinGetterEntered.countDown()
                                            releaseStdinGetter.await(10, TimeUnit.SECONDS)
                                        }
                                        val real = ch.stdin
                                        return object : java.io.OutputStream() {
                                            override fun write(b: Int) { writtenBytes.incrementAndGet(); real.write(b) }
                                            override fun write(b: ByteArray, off: Int, len: Int) { writtenBytes.addAndGet(len); real.write(b, off, len) }
                                            override fun close() { real.close(); clientFinishedRedeem.countDown() }
                                        }
                                    }
                                override val stderr: java.io.InputStream
                                    get() {
                                        if (mode == "post_drainer") {
                                            stdinGetterEntered.countDown()
                                            releaseStdinGetter.await(10, TimeUnit.SECONDS)
                                        }
                                        return ch.stderr
                                    }
                                override fun close() { ch.close(); clientFinishedRedeem.countDown() }
                            }
                        }
                    }
                }
            }

            val hosts = MemoryHosts()
            val session = PairingSession(
                code = code,
                store = hosts,
                deviceName = "TestPhone",
                key = RotatingPhoneKey(),
                transport = gatedTransport,
                clock = clock,
                teardownRunner = { task ->
                    teardownQueued.countDown()
                    Thread {
                        if (mode != "expiry") releaseTeardown.await(10, TimeUnit.SECONDS)
                        task.run()
                    }.start()
                },
            )
            session.start()
            assertTrue("ожидали вход в точку удержания ($mode)", stdinGetterEntered.await(5, TimeUnit.SECONDS))

            when (mode) {
                "cancel", "post_drainer" -> {
                    session.cancel()
                    assertTrue(teardownQueued.await(5, TimeUnit.SECONDS))
                }
                "suspend" -> {
                    session.suspend()
                    assertTrue(teardownQueued.await(5, TimeUnit.SECONDS))
                }
                "expiry" -> {
                    // сдвигаем часы за 15 с БЕЗ вызова таймера
                    clock.advanceWithoutFiring(15_000)
                }
            }

            // отпускаем точку удержания ПОСЛЕ cancel/suspend/expiry (при ещё не отпущенном teardown!)
            releaseStdinGetter.countDown()
            assertTrue("клиент должен закрыть stdin без записи ($mode)", clientFinishedRedeem.await(5, TimeUnit.SECONDS))
            releaseTeardown.countDown()
            if (mode == "expiry") {
                assertEquals(PairingState.NotConfirmed, awaitState(session) { it == PairingState.NotConfirmed })
            } else {
                assertEquals("при $mode не должно быть own-key входов", 0, ownDials.get())
            }
            assertEquals("при $mode в stdin redeem не должно уйти ни байта", 0, writtenBytes.get())
            assertTrue(hosts.all().isEmpty())
        }

        runStdinFenceCase("cancel")
        runStdinFenceCase("suspend")
        runStdinFenceCase("expiry")
        runStdinFenceCase("post_drainer")
    }

    @Test fun monotonicDeadlineRejectsLateExecPayloadAndResultWhenTimerCallbackWithheld() {
        // 1. Задержанный OPEN + часы ушли за 15 с БЕЗ вызова таймера -> EXEC не шлётся
        val mac1 = newMac()
        val (code1, _) = inviteCode(mac1, confirm = true)
        val open1 = CountDownLatch(1)
        val release1 = CountDownLatch(1)
        val exec1 = AtomicInteger()
        mac1.onExec = { exec1.incrementAndGet() }
        mac1.onChannelOpen = { n ->
            if (n == 1) {
                open1.countDown()
                release1.await(10, TimeUnit.SECONDS)
            }
        }
        val clock1 = FakePairingClock()
        val s1 = PairingSession(code1, MemoryHosts(), "TestPhone", RotatingPhoneKey(), clock = clock1)
        s1.start()
        assertTrue(open1.await(5, TimeUnit.SECONDS))
        clock1.advanceWithoutFiring(15_000)
        release1.countDown()
        assertEquals(PairingState.NotConfirmed, awaitState(s1) { it == PairingState.NotConfirmed })
        assertEquals("монотонный дедлайн обязан остановить EXEC без срабатывания таймера", 0, exec1.get())

        // 2. Поздняя строка + exit 0 после 15 с без срабатывания таймера -> результат отбрасывается
        val mac2 = newMac()
        val (code2, _) = inviteCode(mac2, confirm = true)
        val redeemEntered = CountDownLatch(1)
        val releaseRedeem = CountDownLatch(1)
        mac2.redeemHandler = { ctx ->
            redeemEntered.countDown()
            releaseRedeem.await(10, TimeUnit.SECONDS)
            ctx.writeLine("""{"confirm":"123456","expires":1}""")
            ctx.writeLine("""{"added":true,"phone":{"id":"late-ok","name":"TestPhone","paired":"2026-12-26"}}""")
            ctx.exit(0)
        }
        val clock2 = FakePairingClock()
        val hosts2 = MemoryHosts()
        val s2 = PairingSession(code2, hosts2, "TestPhone", RotatingPhoneKey(), clock = clock2)
        s2.start()
        assertTrue(redeemEntered.await(5, TimeUnit.SECONDS))
        clock2.advanceWithoutFiring(15_000)
        releaseRedeem.countDown()
        assertEquals(PairingState.NotConfirmed, awaitState(s2) { it == PairingState.NotConfirmed })
        assertTrue(hosts2.all().isEmpty())

        // 3. Поздний ответ version --json после 15 с без срабатывания таймера -> хост остаётся kind="unknown"
        val mac3 = newMac()
        val (code3, _) = inviteCode(mac3, confirm = false)
        mac3.redeemReplies = listOf("""{"added":true,"phone":{"id":"ver-late","name":"TestPhone","paired":"2026-12-26"}}""")
        val verEntered = CountDownLatch(1)
        val releaseVer = CountDownLatch(1)
        mac3.versionHandler = { ctx ->
            verEntered.countDown()
            releaseVer.await(10, TimeUnit.SECONDS)
            ctx.writeLine(mac3.version)
            ctx.exit(0)
        }
        val clock3 = FakePairingClock()
        val hosts3 = MemoryHosts()
        val s3 = PairingSession(code3, hosts3, "TestPhone", RotatingPhoneKey(), clock = clock3)
        s3.start()
        assertTrue(verEntered.await(5, TimeUnit.SECONDS))
        clock3.advanceWithoutFiring(15_000)
        releaseVer.countDown()
        val paired3 = awaitState(s3) { it is PairingState.Paired } as PairingState.Paired
        assertEquals("unknown", paired3.host.kind)
        assertEquals("unknown", hosts3.all().single().kind)
    }

    @Test fun dialDeadlineAbortsHeldUserauthOnInviteAndOwnKeyLoginsWithoutSavingHost() {
        // 1. Зависание USERAUTH на invite-входе -> 10 с дедлайн завершает попытку с Failed, 0 own-key, 0 хостов
        val mac1 = newMac()
        val (code1, inviteLine1) = inviteCode(mac1, confirm = false)
        val inviteAuthHeld = CountDownLatch(1)
        val releaseInviteAuth = CountDownLatch(1)
        mac1.onAuth = { keyLine ->
            if (keyLine == inviteLine1) {
                inviteAuthHeld.countDown()
                releaseInviteAuth.await(10, TimeUnit.SECONDS)
            }
        }
        val clock1 = FakePairingClock()
        val hosts1 = MemoryHosts()
        val key1 = RotatingPhoneKey()
        val s1 = PairingSession(code1, hosts1, "TestPhone", key1, clock = clock1)
        s1.start()
        assertTrue(inviteAuthHeld.await(5, TimeUnit.SECONDS))
        clock1.advanceBy(10_000)
        val st1 = awaitState(s1) { it is PairingState.Failed } as PairingState.Failed
        assertEquals(UiText.of(R.string.pair_connect_timed_out, Host.nameAt(code1.host)), st1.text)
        assertEquals(0, mac1.authKeys.count { it == ecOpenSsh(key1.current) })
        assertTrue(hosts1.all().isEmpty())
        releaseInviteAuth.countDown()

        // 2. Зависание USERAUTH на входе своим ключом -> 10 с дедлайн завершает попытку с Failed, 0 сохранённых хостов
        val mac2 = newMac()
        val (code2, inviteLine2) = inviteCode(mac2, confirm = false)
        mac2.redeemReplies = listOf("""{"added":true,"phone":{"id":"ua-own","name":"TestPhone","paired":"2026-12-26"}}""")
        val ownAuthHeld = CountDownLatch(1)
        val releaseOwnAuth = CountDownLatch(1)
        mac2.onAuth = { keyLine ->
            if (keyLine != inviteLine2) {
                ownAuthHeld.countDown()
                releaseOwnAuth.await(10, TimeUnit.SECONDS)
            }
        }
        val clock2 = FakePairingClock()
        val hosts2 = MemoryHosts()
        val s2 = PairingSession(code2, hosts2, "TestPhone", RotatingPhoneKey(), clock = clock2)
        s2.start()
        assertTrue(ownAuthHeld.await(5, TimeUnit.SECONDS))
        clock2.advanceBy(10_000)
        val st2 = awaitState(s2) { it is PairingState.Failed } as PairingState.Failed
        assertEquals(UiText.of(R.string.pair_connect_timed_out, Host.nameAt(code2.host)), st2.text)
        assertTrue("без подтверждённого входа своим ключом хост не должен сохраняться", hosts2.all().isEmpty())
        releaseOwnAuth.countDown()
    }

    @Test fun dialDeadlineSettlesAcrossHeldDnsResolverAndHeldLocalOwnKeySigner() {
        // 1. Зависание синхронного DNS-резолвера -> 10 с дедлайн завершает Connecting с локализованным таймаутом
        //    ДО освобождения резолвера; ждём выход реального child-потока после post-DNS guard -> 0 wire-подключений
        val mac1 = newMac()
        val (code1, _) = inviteCode(mac1, confirm = false)
        val dnsEntered = CountDownLatch(1)
        val releaseDns = CountDownLatch(1)
        val childDialExited1 = CountDownLatch(1)
        val prevResolver = HostConnection.resolveHost
        HostConnection.resolveHost = { host ->
            dnsEntered.countDown()
            while (releaseDns.count > 0) {
                try { releaseDns.await(10, TimeUnit.SECONDS) } catch (_: InterruptedException) {}
            }
            prevResolver(host)
        }
        val transport1 = object : AbortablePairingTransport {
            override fun open(
                host: String,
                port: Int,
                user: String,
                check: HostCheck,
                auth: HostConnection.Auth,
                abort: AbortHandle,
            ): PairingConnection {
                try {
                    return SshPairingTransport.open(host, port, user, check, auth, abort)
                } finally {
                    childDialExited1.countDown()
                }
            }
        }
        try {
            val clock1 = FakePairingClock()
            val hosts1 = MemoryHosts()
            val s1 = PairingSession(code1, hosts1, "TestPhone", RotatingPhoneKey(), transport = transport1, clock = clock1)
            s1.start()
            assertTrue(dnsEntered.await(5, TimeUnit.SECONDS))

            clock1.advanceBy(10_000)
            val failed1 = awaitState(s1) { it is PairingState.Failed } as PairingState.Failed
            assertEquals(UiText.of(R.string.pair_connect_timed_out, Host.nameAt(code1.host)), failed1.text)
            assertTrue(hosts1.all().isEmpty())

            releaseDns.countDown()
            assertTrue("child dial должен выйти после post-DNS guard", childDialExited1.await(5, TimeUnit.SECONDS))
            assertEquals("просроченный DNS не должен открывать wire SSH-вход", 0, mac1.authAttempts.get())
            assertTrue(hosts1.all().isEmpty())
        } finally {
            HostConnection.resolveHost = prevResolver
        }

        // 2. Зависание локального own-key подписанта (SignatureProxy.sign) с удержанным teardown:
        //    10 с дедлайн завершает Finishing ДО освобождения подписанта; после освобождения child-поток выходит,
        //    НЕ отправляя подписанный USERAUTH на мак (0 own-key auth на FakeMac) и не сохраняя хост
        val mac2 = newMac()
        val (code2, _) = inviteCode(mac2, confirm = false)
        mac2.redeemReplies = listOf("""{"added":true,"phone":{"id":"held-signer","name":"TestPhone","paired":"2026-12-26"}}""")
        val kp = ecKeyPair()
        val signerEntered = CountDownLatch(1)
        val releaseSigner = CountDownLatch(1)
        val ownChildDialExited = CountDownLatch(1)
        val releaseTeardown2 = CountDownLatch(1)
        val dialCount2 = AtomicInteger()
        val transport2 = object : AbortablePairingTransport {
            override fun open(
                host: String,
                port: Int,
                user: String,
                check: HostCheck,
                auth: HostConnection.Auth,
                abort: AbortHandle,
            ): PairingConnection {
                val n = dialCount2.incrementAndGet()
                try {
                    return SshPairingTransport.open(host, port, user, check, auth, abort)
                } finally {
                    if (n == 2) ownChildDialExited.countDown()
                }
            }
        }
        val heldSignerKey = object : PhoneKey {
            override fun publicLine(comment: String) = ecOpenSsh(kp) + " " + comment
            override fun auth(): HostConnection.Auth = HostConnection.Auth.Signer(
                object : SignatureProxy(kp.public) {
                    override fun sign(message: ByteArray, hashAlgorithm: String): ByteArray {
                        signerEntered.countDown()
                        while (releaseSigner.count > 0) {
                            try { releaseSigner.await(10, TimeUnit.SECONDS) } catch (_: InterruptedException) {}
                        }
                        return ECDSASHA2NISTP256Verify.get().generateSignature(message, kp.private, null)
                    }
                },
            )
        }
        val clock2 = FakePairingClock()
        val hosts2 = MemoryHosts()
        val s2 = PairingSession(
            code = code2,
            store = hosts2,
            deviceName = "TestPhone",
            key = heldSignerKey,
            transport = transport2,
            clock = clock2,
            teardownRunner = { task ->
                Thread {
                    if (dialCount2.get() >= 2) releaseTeardown2.await(10, TimeUnit.SECONDS)
                    task.run()
                }.start()
            },
        )
        s2.start()
        assertTrue(signerEntered.await(5, TimeUnit.SECONDS))

        clock2.advanceBy(10_000)
        val failed2 = awaitState(s2) { it is PairingState.Failed } as PairingState.Failed
        assertEquals(UiText.of(R.string.pair_connect_timed_out, Host.nameAt(code2.host)), failed2.text)
        assertTrue(hosts2.all().isEmpty())

        // отпускаем подписант ДО teardown -> обёртка HostConnection обязана отклонить подпись до отправки USERAUTH
        releaseSigner.countDown()
        assertTrue("own-key child dial должен выйти на post-sign guard", ownChildDialExited.await(5, TimeUnit.SECONDS))
        releaseTeardown2.countDown()
        assertEquals("отменённый/просроченный подписант не смеет отправить USERAUTH на сервер", 0, mac2.authKeys.count { it == ecOpenSsh(kp) })
        assertTrue("поздний возврат локального подписанта не должен сохранять хост", hosts2.all().isEmpty())
    }

    @Test fun expiredPresenceAfterRedeemPromptsOutsideDialBudgetAndCancelsCleanlyOnBackAndHome() {
        // 1. Окно присутствия истекает за время подтверждения на маке: интерактивный запрос идёт ВНЕ 10 с сетевого
        //    бюджета own-key входа, поэтому 30 с ожидания ввода PIN не роняют сопряжение по таймауту
        val mac1 = newMac()
        val (code1, _) = inviteCode(mac1, confirm = true)
        var gateNow = 1_000L
        val gate1 = dev.agdroid.ssh.PresenceGate(waitMs = 60_000, now = { gateNow })
        val secondPromptShown = CountDownLatch(1)
        val secondPromptAnswer = AtomicReference<(Boolean) -> Unit>()
        val promptCount1 = AtomicInteger()
        gate1.asker = { done ->
            if (promptCount1.incrementAndGet() == 1) {
                done(true)
            } else {
                secondPromptAnswer.set(done)
                secondPromptShown.countDown()
            }
            true
        }
        val kp1 = ecKeyPair()
        val gatedKey1 = object : PhoneKey {
            override fun unlock(abort: AbortHandle) {
                gate1.reset()
                if (!gate1.fresh() && !gate1.await(abort)) throw PresenceNeeded()
            }
            override fun publicLine(comment: String) = ecOpenSsh(kp1) + " " + comment
            override fun auth() = HostConnection.Auth.Key(kp1)
        }
        mac1.redeemHandler = { ctx ->
            ctx.installKey()
            ctx.writeLine("""{"confirm":"123456","expires":1}""")
            // за время подтверждения истекли 5 минут окна присутствия
            gateNow += dev.agdroid.ssh.PresenceGate.LIFETIME_MS + 1_000L
            ctx.writeLine("""{"added":true,"phone":{"id":"post-pin","name":"TestPhone","paired":"2026-12-26"}}""")
            ctx.exit(0)
        }
        val clock1 = FakePairingClock()
        val hosts1 = MemoryHosts()
        val s1 = PairingSession(code1, hosts1, "TestPhone", gatedKey1, clock = clock1)
        s1.start()
        assertTrue("после redeem с истёкшим окном должен открыться 2-й запрос присутствия", secondPromptShown.await(5, TimeUnit.SECONDS))
        // 30 с ожидания пользователя (> 10 с сетевого дедлайна) не вызывают таймаут входа
        clock1.advanceBy(30_000)
        assertEquals(PairingState.Finishing, s1.state.value)
        secondPromptAnswer.get()(true)
        val paired1 = awaitState(s1) { it is PairingState.Paired } as PairingState.Paired
        assertEquals("post-pin", paired1.host.phoneId)

        // 2. Back / Home во время ожидающего запроса присутствия: нативный диалог отменяется,
        //    запоздавший done(true) игнорируется (не отравляет gate.fresh()), а Retry получает свежий запрос
        val mac2 = newMac()
        val (code2, _) = inviteCode(mac2, confirm = false)
        var gateNow2 = 1_000L
        val gate2 = dev.agdroid.ssh.PresenceGate(waitMs = 60_000, now = { gateNow2 })
        val promptShown2 = CountDownLatch(1)
        val cancelModalCalled = CountDownLatch(1)
        val staleDone = AtomicReference<(Boolean) -> Unit>()
        val freshPromptCount = AtomicInteger()
        gate2.scopedAsker = { _, _, done ->
            if (freshPromptCount.incrementAndGet() == 1) {
                staleDone.set(done)
                promptShown2.countDown()
                ({ cancelModalCalled.countDown() })
            } else {
                done(true)
                ({})
            }
        }
        val kp2 = ecKeyPair()
        val gatedKey2 = object : PhoneKey {
            override fun unlock(abort: AbortHandle) {
                gate2.reset()
                if (!gate2.fresh() && !gate2.await(abort)) throw PresenceNeeded()
            }
            override fun publicLine(comment: String) = ecOpenSsh(kp2) + " " + comment
            override fun auth() = HostConnection.Auth.Key(kp2)
        }
        val hosts2 = MemoryHosts()
        val s2 = PairingSession(code2, hosts2, "TestPhone", gatedKey2)
        s2.start()
        assertTrue(promptShown2.await(5, TimeUnit.SECONDS))
        s2.suspend()
        assertTrue("привязанный cancelNative обязан закрыть системный диалог при ON_STOP", cancelModalCalled.await(5, TimeUnit.SECONDS))
        // запоздавшее подтверждение старого окна игнорируется и не выставляет fresh()
        staleDone.get()(true)
        assertFalse("поздний done(true) от отменённого окна не должен делать grant свежим", gate2.fresh())
        // возврат на экран (resume) открывает свежий запрос (не присоединяется к старому) и успешно завершает сопряжение
        s2.resume()
        awaitState(s2) { it is PairingState.Paired }
        assertEquals(2, freshPromptCount.get())
    }

    @Test fun stalledVersionChannelAndConnectionCloseDoNotHangFinishingOrWatcherSync() {
        val events = CopyOnWriteArrayList<String>()
        val neverReleaseClose = CountDownLatch(1)
        val hostPub = ByteArray(65) { (it + 31).toByte() }
        val hostKeyLine = "ecdsa-sha2-nistp256 " + Base64.getEncoder().encodeToString(hostPub)
        val fp = dev.agdroid.core.Remote.fingerprint(hostPub)
        val seed = ByteArray(32) { (it + 9).toByte() }
        fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
        val code = PairingCode.parse("agterm://host?h=198.51.100.9&p=2222&u=me&fp=${enc(fp)}&k=${enc(Base64.getEncoder().encodeToString(seed))}")

        val transport = object : AbortablePairingTransport {
            override fun open(
                host: String,
                port: Int,
                user: String,
                check: HostCheck,
                auth: HostConnection.Auth,
                abort: AbortHandle,
            ): PairingConnection {
                val isOwn = check is HostCheck.Pinned
                if (isOwn) abort.onAbort { events += "abort" }
                return object : PairingConnection {
                    override val hostKey = hostKeyLine
                    override fun open(command: String): PairingChannel {
                        val stdoutBytes = if (command.contains("phone redeem")) {
                            """{"added":true,"phone":{"id":"stall-close","name":"TestPhone","paired":"2026-12-26"}}""" + "\n"
                        } else {
                            """{"ok":true,"result":{"macCatalog":{"live":true}}}""" + "\n"
                        }
                        return object : PairingChannel {
                            override val stdin = java.io.ByteArrayOutputStream()
                            override val stdout = ByteArrayInputStream(stdoutBytes.toByteArray())
                            override val stderr = ByteArrayInputStream(ByteArray(0))
                            override fun awaitExitStatus(timeoutMs: Long): Int = 0
                            override fun close() {
                                if (command.contains("version --json")) {
                                    // имитируем зависший SSH CHANNEL_CLOSE во время rekey
                                    neverReleaseClose.await(30, TimeUnit.SECONDS)
                                }
                            }
                        }
                    }
                    override fun close() {
                        if (isOwn) {
                            // имитируем зависший Connection.close()
                            neverReleaseClose.await(30, TimeUnit.SECONDS)
                        }
                    }
                }
            }
        }

        val baseHosts = MemoryHosts()
        val trackedHosts = object : HostRegistry by baseHosts {
            override fun sync() {
                events += "sync"
                baseHosts.sync()
            }
        }
        val session = PairingSession(code, trackedHosts, "TestPhone", RotatingPhoneKey(), transport = transport)
        session.start()
        val paired = awaitState(session, timeoutMs = 5_000) { it is PairingState.Paired } as PairingState.Paired
        assertEquals("mac", paired.host.kind)
        assertEquals(1, baseHosts.syncCount.get())
        // физический разрыв транспорта (abort) происходит СТРОГО ДО пробуждения WatchService (sync)
        val abortIdx = events.indexOf("abort")
        val syncIdx = events.indexOf("sync")
        assertTrue("ожидали abort до sync, было $events", abortIdx >= 0 && syncIdx > abortIdx)
    }

    @Test fun overlappingFirstPairingsReserveKeyAliasUntilCommitOrCancel() {
        val macA = newMac()
        val macB = newMac()
        val (codeA, _) = inviteCode(macA, confirm = false)
        val (codeB, _) = inviteCode(macB, confirm = false)
        macA.redeemReplies = listOf("""{"added":true,"phone":{"id":"first-a","name":"TestPhone","paired":"2026-12-26"}}""")
        macB.redeemReplies = listOf("""{"added":true,"phone":{"id":"first-b","name":"TestPhone","paired":"2026-12-26"}}""")

        // общий RotatingPhoneKey имитирует один alias в Android Keystore: prepare(fresh=true) удалил бы ключ A
        val sharedKey = RotatingPhoneKey()
        val commitAEntered = CountDownLatch(1)
        val releaseCommitA = CountDownLatch(1)
        val base = MemoryHosts()
        val storeA = object : HostRegistry by base {
            override fun commitPaired(
                address: String,
                port: Int,
                user: String,
                notify: Boolean,
                build: (existing: Host?) -> Host?,
            ): CommitResult {
                commitAEntered.countDown()
                releaseCommitA.await(10, TimeUnit.SECONDS)
                return base.commitPaired(address, port, user, notify, build)
            }
        }

        val sessionA = PairingSession(codeA, storeA, "TestPhone", sharedKey)
        sessionA.start()
        // A прошёл redeem и own-key proof и стоит перед commitPaired; в хранилище всё ещё 0 presence-хостов
        assertTrue(commitAEntered.await(5, TimeUnit.SECONDS))
        val keyAfterA = ecOpenSsh(sharedKey.current)
        assertTrue(base.all().isEmpty())

        // B запускается параллельно при 0 хостов в store: резервирование не даёт B вызвать prepare(fresh=true)
        val sessionB = PairingSession(codeB, base, "TestPhone", sharedKey)
        sessionB.start()
        val pairedB = awaitState(sessionB) { it is PairingState.Paired } as PairingState.Paired
        assertEquals(keyAfterA, ecOpenSsh(sharedKey.current))
        assertEquals(listOf(true, false), sharedKey.prepareCalls)

        releaseCommitA.countDown()
        val pairedA = awaitState(sessionA) { it is PairingState.Paired } as PairingState.Paired
        assertEquals("first-a", pairedA.host.phoneId)
        assertEquals("first-b", pairedB.host.phoneId)
        assertEquals(2, base.all().size)

        // если первое сопряжение отменено до фиксации при 0 хостов, следующее снова получает prepare(fresh=true)
        val macC = newMac()
        val (codeC, _) = inviteCode(macC, confirm = true)
        val emptyHosts = MemoryHosts()
        val cancelKey = RotatingPhoneKey()
        val openC = CountDownLatch(1)
        val releaseC = CountDownLatch(1)
        macC.onChannelOpen = { n -> if (n == 1) { openC.countDown(); releaseC.await(5, TimeUnit.SECONDS) } }
        val sCancel = PairingSession(codeC, emptyHosts, "TestPhone", cancelKey)
        sCancel.start()
        assertTrue(openC.await(5, TimeUnit.SECONDS))
        sCancel.cancel()
        releaseC.countDown()

        val macD = newMac()
        val (codeD, _) = inviteCode(macD, confirm = false)
        macD.redeemReplies = listOf("""{"added":true,"phone":{"id":"fresh-d","name":"TestPhone","paired":"2026-12-26"}}""")
        val sFresh = PairingSession(codeD, emptyHosts, "TestPhone", cancelKey)
        sFresh.start()
        awaitState(sFresh) { it is PairingState.Paired }
        assertEquals(listOf(true, true), cancelKey.prepareCalls)
    }

    @Test fun happyEyeballsDualStackStaggerWorksInBothOrdersAndClosesLosingSockets() {
        val v6 = InetAddress.getByName("::1")
        val v4 = InetAddress.getByName("127.0.0.1")
        assertEquals(listOf(v6, v4), interleaveAddresses(listOf(v6, v4)))
        assertEquals(listOf(v4, v6), interleaveAddresses(listOf(v4, v6)))

        fun verifyOrder(candidates: List<InetAddress>, healthyTarget: InetAddress) {
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
                val accepted = CountDownLatch(1)
                val acceptThread = Thread {
                    runCatching { server.accept().use { accepted.countDown() } }
                }.apply { isDaemon = true; start() }

                val losingSockets = CopyOnWriteArrayList<Socket>()
                val loserClosed = CountDownLatch(1)
                val stalledEntered = CountDownLatch(1)
                val stalledTarget = AtomicReference<InetAddress>()
                val winnerTarget = AtomicReference<InetAddress>()
                val firstCalled = AtomicInteger()
                val abort = AbortHandle()

                val winner = dialHappyEyeballs(
                    addresses = candidates,
                    port = server.localPort,
                    timeoutMs = 5_000,
                    abort = abort,
                    staggerMs = 50L,
                    socketFactory = {
                        if (firstCalled.incrementAndGet() == 1) {
                            // первый кандидат (независимо от семейства) зависает до закрытия сокета
                            val closed = CountDownLatch(1)
                            object : Socket() {
                                @Volatile private var isClosedFlag = false
                                override fun connect(endpoint: SocketAddress, timeout: Int) {
                                    stalledTarget.set((endpoint as java.net.InetSocketAddress).address)
                                    stalledEntered.countDown()
                                    closed.await(5, TimeUnit.SECONDS)
                                    throw IOException("stalled socket closed")
                                }
                                override fun close() {
                                    isClosedFlag = true
                                    closed.countDown()
                                    loserClosed.countDown()
                                    super.close()
                                }
                                override fun isClosed(): Boolean = isClosedFlag
                            }.also { losingSockets += it }
                        } else {
                            // фиксируем реальный запрошенный адрес семейства (IPv6 или IPv4) перед локальным соединением
                            object : Socket() {
                                override fun connect(endpoint: SocketAddress, timeout: Int) {
                                    winnerTarget.set((endpoint as java.net.InetSocketAddress).address)
                                    super.connect(java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), server.localPort), timeout)
                                }
                            }
                        }
                    },
                )
                assertTrue(stalledEntered.await(5, TimeUnit.SECONDS))
                assertTrue(accepted.await(5, TimeUnit.SECONDS))
                assertTrue(winner.isConnected)
                assertEquals(candidates[0], stalledTarget.get())
                assertEquals(healthyTarget, winnerTarget.get())
                assertTrue("проигравший сокет должен закрыться", loserClosed.await(5, TimeUnit.SECONDS))
                assertTrue(losingSockets.single().isClosed)
                winner.close()
                acceptThread.join(1_000)
            }
        }

        verifyOrder(listOf(v6, v4), v4)
        verifyOrder(listOf(v4, v6), v6)

        // отмена через AbortHandle закрывает все зависшие сокеты сразу
        val bothStalled = CountDownLatch(2)
        val created = CopyOnWriteArrayList<Socket>()
        val abortAll = AbortHandle()
        val dialDone = CountDownLatch(1)
        val dialErr = AtomicReference<Throwable>()
        Thread {
            try {
                dialHappyEyeballs(
                    addresses = listOf(v6, v4),
                    port = 2222,
                    timeoutMs = 5_000,
                    abort = abortAll,
                    staggerMs = 30L,
                    socketFactory = {
                        val closed = CountDownLatch(1)
                        object : Socket() {
                            @Volatile private var closedFlag = false
                            override fun connect(endpoint: SocketAddress, timeout: Int) {
                                bothStalled.countDown()
                                closed.await(5, TimeUnit.SECONDS)
                                throw IOException("aborted")
                            }
                            override fun close() { closedFlag = true; closed.countDown(); super.close() }
                            override fun isClosed(): Boolean = closedFlag
                        }.also { created += it }
                    },
                )
            } catch (e: Throwable) {
                dialErr.set(e)
            } finally {
                dialDone.countDown()
            }
        }.start()
        assertTrue(bothStalled.await(5, TimeUnit.SECONDS))
        abortAll.abort()
        assertTrue(dialDone.await(5, TimeUnit.SECONDS))
        assertTrue(dialErr.get() is IOException)
        assertTrue(created.all { it.isClosed })
    }

    @Test fun slowKeyPrepareDoesNotBlockCancelOrSuspendAndCancelledWorkerPerformsZeroDials() {
        // 1. Back (cancel) во время медленного Keystore prepare() возвращается сразу до освобождения prepare -> 0 dials
        val mac1 = newMac()
        val (code1, _) = inviteCode(mac1, confirm = false)
        val prepareEntered1 = CountDownLatch(1)
        val releasePrepare1 = CountDownLatch(1)
        val kp1 = ecKeyPair()
        val slowKey1 = object : PhoneKey {
            override fun prepare(fresh: Boolean) {
                prepareEntered1.countDown()
                // Keystore Binder IPC не прерывается по Thread.interrupt()
                while (releasePrepare1.count > 0) {
                    try { releasePrepare1.await(10, TimeUnit.SECONDS) } catch (_: InterruptedException) {}
                }
            }
            override fun publicLine(comment: String) = ecOpenSsh(kp1) + " " + comment
            override fun auth() = HostConnection.Auth.Key(kp1)
        }
        val hosts1 = MemoryHosts()
        val s1 = PairingSession(code1, hosts1, "TestPhone", slowKey1)
        s1.start()
        assertTrue(prepareEntered1.await(5, TimeUnit.SECONDS))

        val c0 = System.nanoTime()
        s1.cancel()
        val cancelMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - c0)
        assertTrue("cancel() не должен ждать медленный Keystore prepare (было $cancelMs мс)", cancelMs < 200)

        releasePrepare1.countDown()
        // ждём освобождения aliasLock слота slowKey1 (показывает, что отменённый поток вышел из ensurePhoneKey)
        val probe2 = CountDownLatch(1)
        val sProbe = PairingSession(code1, hosts1, "TestPhone", object : PhoneKey {
            override fun reservationId() = slowKey1.reservationId()
            override fun prepare(fresh: Boolean) { probe2.countDown() }
            override fun unlock() { throw PresenceNeeded() }
            override fun publicLine(comment: String) = ecOpenSsh(kp1) + " " + comment
            override fun auth() = HostConnection.Auth.Key(kp1)
        })
        sProbe.start()
        assertTrue(probe2.await(5, TimeUnit.SECONDS))
        assertEquals(0, mac1.authAttempts.get())
        assertTrue(hosts1.all().isEmpty())

        // 2. ON_STOP (suspend) во время prepare() возвращается сразу, а resume() переиспользует уже подготовленный ключ
        val mac2 = newMac()
        val (code2, _) = inviteCode(mac2, confirm = false)
        mac2.redeemReplies = listOf("""{"added":true,"phone":{"id":"prep-res","name":"TestPhone","paired":"2026-12-26"}}""")
        val prepareEntered2 = CountDownLatch(1)
        val releasePrepare2 = CountDownLatch(1)
        val prepareCalls2 = AtomicInteger()
        val kp2 = ecKeyPair()
        val slowKey2 = object : PhoneKey {
            override fun prepare(fresh: Boolean) {
                prepareCalls2.incrementAndGet()
                prepareEntered2.countDown()
                // Keystore Binder IPC не прерывается по Thread.interrupt()
                while (releasePrepare2.count > 0) {
                    try { releasePrepare2.await(10, TimeUnit.SECONDS) } catch (_: InterruptedException) {}
                }
            }
            override fun publicLine(comment: String) = ecOpenSsh(kp2) + " " + comment
            override fun auth() = HostConnection.Auth.Key(kp2)
        }
        val hosts2 = MemoryHosts()
        val s2 = PairingSession(code2, hosts2, "TestPhone", slowKey2)
        s2.start()
        assertTrue(prepareEntered2.await(5, TimeUnit.SECONDS))

        val s0 = System.nanoTime()
        s2.suspend()
        val suspendMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - s0)
        assertTrue("suspend() не должен ждать медленный Keystore prepare (было $suspendMs мс)", suspendMs < 200)

        s2.resume()
        releasePrepare2.countDown()
        val paired2 = awaitState(s2) { it is PairingState.Paired } as PairingState.Paired
        assertEquals("prep-res", paired2.host.phoneId)
        assertEquals("prepare не должен запускаться повторно при resume той же транзакции", 1, prepareCalls2.get())
    }

    @Test fun declinedLineWithHeldExitSurvivesSuspendAndResumeWithZeroFurtherDials() {
        val mac = newMac()
        val (code, _) = inviteCode(mac, confirm = true)
        val declinedSent = CountDownLatch(1)
        val releaseExit = CountDownLatch(1)
        mac.redeemHandler = { ctx ->
            ctx.consumeInvite()
            ctx.writeLine("""{"confirm":"123456","expires":1}""")
            ctx.writeLine("""{"added":false,"confirmed":false}""")
            declinedSent.countDown()
            releaseExit.await(10, TimeUnit.SECONDS)
            runCatching { ctx.exit(1) }
        }
        val hosts = MemoryHosts()
        val key = RotatingPhoneKey()
        val session = PairingSession(code, hosts, "TestPhone", key)
        session.start()
        assertTrue(declinedSent.await(5, TimeUnit.SECONDS))
        // ждём по барьеру, пока клиент реально распарсит confirmed:false (exit всё ещё держится)
        val parseDeadline = System.currentTimeMillis() + 5_000
        while (!session.isDeclinedForTest && System.currentTimeMillis() < parseDeadline) Thread.sleep(10)
        assertTrue(session.isDeclinedForTest)
        val authsBeforeBackground = mac.authAttempts.get()

        session.suspend()
        assertEquals(PairingState.NotConfirmed, session.state.value)
        // возврат на экран (resume) — no-op: ни инвайт, ни свой ключ больше не набираются
        session.resume()
        releaseExit.countDown()

        assertEquals(PairingState.NotConfirmed, session.state.value)
        assertEquals(authsBeforeBackground, mac.authAttempts.get())
        assertEquals(0, mac.authKeys.count { it == ecOpenSsh(key.current) })
        assertTrue(hosts.all().isEmpty())
    }

    @Test fun atomicLegacyCommitSerializesRenameAndRemovalInsideCommitCriticalSection() {
        // проверяем, что PairingSession использует один атомарный commitPaired (без зазора find -> save):
        // переименование и удаление во время commitPaired сериализуются на блокировке хранилища
        val mac = newMac()
        val (code, _) = inviteCode(mac, confirm = false)
        mac.redeemReplies = listOf("""{"added":true,"phone":{"id":"atom-1","name":"TestPhone","paired":"2026-12-26"}}""")
        val commitEntered = CountDownLatch(1)
        val releaseCommit = CountDownLatch(1)
        val base = MemoryHosts()
        val legacy = Host("Legacy", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = false)
        base.save(legacy, notify = false)

        val lockedStore = object : HostRegistry by base {
            private val txLock = Any()
            override fun all(): List<Host> = synchronized(txLock) { base.all() }
            override fun save(host: Host) = synchronized(txLock) { base.save(host) }
            override fun save(host: Host, notify: Boolean) = synchronized(txLock) { base.save(host, notify) }
            override fun remove(host: Host) = synchronized(txLock) { base.remove(host) }
            override fun updateIfPresent(
                address: String,
                port: Int,
                user: String,
                hostKey: String,
                notify: Boolean,
                recordId: String?,
                strictRecordId: Boolean,
                transform: (Host) -> Host?,
            ): Host? = synchronized(txLock) { base.updateIfPresent(address, port, user, hostKey, notify, recordId, strictRecordId, transform) }

            override fun commitPaired(
                address: String,
                port: Int,
                user: String,
                notify: Boolean,
                build: (existing: Host?) -> Host?,
            ): CommitResult = synchronized(txLock) {
                commitEntered.countDown()
                releaseCommit.await(5, TimeUnit.SECONDS)
                base.commitPaired(address, port, user, notify, build)
            }
        }

        val session = PairingSession(code, lockedStore, "TestPhone", RotatingPhoneKey())
        session.start()
        assertTrue(commitEntered.await(5, TimeUnit.SECONDS))

        // конкурентное переименование ждёт завершения атомарного commitPaired, после чего применяется поверх него и не затирается
        val renameDone = CountDownLatch(1)
        Thread {
            lockedStore.updateIfPresent("127.0.0.1", mac.port, "me", mac.hostKeyLine, notify = false) {
                it.copy(name = "Post-Commit Rename")
            }
            renameDone.countDown()
        }.start()
        releaseCommit.countDown()
        assertTrue(renameDone.await(5, TimeUnit.SECONDS))
        awaitState(session) { it is PairingState.Paired }
        assertEquals("Post-Commit Rename", lockedStore.all().single().name)
        assertEquals("mac", lockedStore.all().single().kind)

        // и аналогично конкурентное удаление на границе commitPaired -> не воскрешается и не публикует Paired
        val mac2 = newMac()
        val (code2, _) = inviteCode(mac2, confirm = false)
        mac2.redeemReplies = listOf("""{"added":true,"phone":{"id":"atom-2","name":"TestPhone","paired":"2026-12-26"}}""")
        val commit2 = CountDownLatch(1)
        val release2 = CountDownLatch(1)
        val base2 = MemoryHosts()
        base2.save(Host("Legacy2", "127.0.0.1", mac2.port, "me", mac2.hostKeyLine, "mac", presence = false), notify = false)
        val lockedStore2 = object : HostRegistry by base2 {
            private val txLock = Any()
            override fun all(): List<Host> = synchronized(txLock) { base2.all() }
            override fun remove(host: Host) = synchronized(txLock) { base2.remove(host) }
            override fun updateIfPresent(
                address: String,
                port: Int,
                user: String,
                hostKey: String,
                notify: Boolean,
                recordId: String?,
                strictRecordId: Boolean,
                transform: (Host) -> Host?,
            ): Host? = synchronized(txLock) { base2.updateIfPresent(address, port, user, hostKey, notify, recordId, strictRecordId, transform) }
            override fun commitPaired(
                address: String,
                port: Int,
                user: String,
                notify: Boolean,
                build: (existing: Host?) -> Host?,
            ): CommitResult = synchronized(txLock) {
                commit2.countDown()
                release2.await(5, TimeUnit.SECONDS)
                base2.commitPaired(address, port, user, notify, build)
            }
        }
        val session2 = PairingSession(code2, lockedStore2, "TestPhone", RotatingPhoneKey())
        session2.start()
        assertTrue(commit2.await(5, TimeUnit.SECONDS))
        val removeDone = CountDownLatch(1)
        Thread {
            lockedStore2.all().forEach { lockedStore2.remove(it) }
            removeDone.countDown()
        }.start()
        release2.countDown()
        assertTrue(removeDone.await(5, TimeUnit.SECONDS))
        assertEquals(PairingState.Removed, awaitState(session2) { it == PairingState.Removed })
        assertTrue(lockedStore2.all().isEmpty())
    }

    @Test fun legacyUpgradeUsesLiveRenamedRecordAtCommitTime() {
        val mac = newMac()
        val (code, _) = inviteCode(mac, confirm = true)
        val hosts = MemoryHosts()
        // существующий legacy-хост без presence
        hosts.save(Host("Old Name", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac", presence = false), notify = false)
        val digitsSent = CountDownLatch(1)
        val release = CountDownLatch(1)
        mac.redeemHandler = { ctx ->
            ctx.writeLine("""{"confirm":"555666","expires":1}""")
            digitsSent.countDown()
            release.await(5, TimeUnit.SECONDS)
            ctx.installKey()
            ctx.writeLine("""{"added":true,"phone":{"id":"upg-1","name":"TestPhone","paired":"2026-12-26"}}""")
            ctx.exit(0)
        }
        val session = PairingSession(code, hosts, "TestPhone", RotatingPhoneKey())
        session.start()
        assertTrue(digitsSent.await(5, TimeUnit.SECONDS))
        // пользователь переименовывает хост во время сопряжения поверх legacy-записи
        hosts.save(hosts.all().single().copy(name = "Renamed Live"), notify = false)
        release.countDown()
        val paired = awaitState(session) { it is PairingState.Paired } as PairingState.Paired
        assertEquals("Renamed Live", paired.host.name)
        assertEquals("Renamed Live", hosts.all().single().name)
        assertTrue(paired.host.presence)
    }

    @Test fun redeemRepliesValidatesSixAsciiDigitsIgnoresWrongJsonTypesAndFirstWins() {
        val r = RedeemReplies()
        assertEquals(null, r.receive("not json"))
        assertEquals(null, r.receive("""{"confirm":"12345"}"""))
        assertEquals(null, r.receive("""{"confirm":"1234567"}"""))
        assertEquals(null, r.receive("""{"confirm":"12ab56"}"""))
        assertEquals(null, r.receive("""{"confirm":123456}"""))
        assertEquals(null, r.receive("""{"confirm":"١٢٣٤٥٦"}"""))
        // неверные типы JSON (объекты, массивы, строковые "false"/"true") не роняют разбор и не коэрсят булевы
        assertEquals(null, r.receive("""{"confirmed":{},"added":[],"confirm":{},"phone":123}"""))
        assertEquals(null, r.receive("""{"confirmed":"false","added":"true","confirm":["123456"],"phone":{"id":["x"]}}"""))
        assertEquals(null, r.digits)
        assertFalse(r.declined)
        assertEquals(null, r.added)
        assertEquals(null, r.phoneId)

        assertEquals("019283", r.receive("""{"confirm":"019283","expires":1}"""))
        assertEquals("019283", r.digits)
        assertEquals(null, r.receive("""{"confirm":"999999"}"""))
        assertEquals("019283", r.digits)
        assertFalse(r.declined)

        assertEquals(null, r.receive("""{"added":false,"confirmed":false}"""))
        assertTrue(r.declined)
        assertEquals(false, r.added)

        // и реальный поток redeem переживает строки с объектами/массивами до валидного ответа
        val mac = newMac()
        val (code, _) = inviteCode(mac, confirm = true)
        mac.redeemReplies = listOf(
            """{"confirmed":{},"confirm":[],"phone":42}""",
            """{"confirmed":"false","added":"false"}""",
            """{"confirm":"778899","expires":1}""",
            """{"added":true,"phone":{"id":"typed-ok","name":"TestPhone","paired":"2026-12-26"}}""",
        )
        val hosts = MemoryHosts()
        val session = PairingSession(code, hosts, "TestPhone", RotatingPhoneKey())
        session.start()
        val paired = awaitState(session) { it is PairingState.Paired } as PairingState.Paired
        assertEquals("typed-ok", paired.host.phoneId)
    }

    @Test fun delayedTeardownFromRetiredPairingNeverCancelsNewerPrompt() {
        val macA = newMac()
        val macB = newMac()
        val (codeA, _) = inviteCode(macA, confirm = false)
        val (codeB, _) = inviteCode(macB, confirm = false)
        macB.redeemReplies = listOf("""{"added":true,"phone":{"id":"b-ok","name":"TestPhone","paired":"2026-12-26"}}""")

        val gate = dev.agdroid.ssh.PresenceGate(waitMs = 60_000)
        val prompt1Shown = CountDownLatch(1)
        val prompt2Shown = CountDownLatch(1)
        val cancelsByAttempt = java.util.concurrent.ConcurrentHashMap<Long, AtomicInteger>()
        val donesByAttempt = java.util.concurrent.ConcurrentHashMap<Long, (Boolean) -> Unit>()
        val firstAttemptId = java.util.concurrent.atomic.AtomicLong(0L)
        val secondAttemptId = java.util.concurrent.atomic.AtomicLong(0L)
        gate.scopedAsker = { attemptId, _, done ->
            donesByAttempt[attemptId] = done
            val counter = cancelsByAttempt.computeIfAbsent(attemptId) { AtomicInteger() }
            if (firstAttemptId.compareAndSet(0L, attemptId)) {
                prompt1Shown.countDown()
            } else if (secondAttemptId.compareAndSet(0L, attemptId)) {
                prompt2Shown.countDown()
            }
            ({ counter.incrementAndGet() })
        }
        val kp = ecKeyPair()
        val unlockCount = AtomicInteger()
        val aThread = AtomicReference<Thread>()
        val bThread = AtomicReference<Thread>()
        val bEnteredUnlock = CountDownLatch(1)
        val key = object : PhoneKey {
            override fun unlock(abort: AbortHandle) {
                when (unlockCount.incrementAndGet()) {
                    1 -> aThread.set(Thread.currentThread())
                    2 -> {
                        bThread.set(Thread.currentThread())
                        bEnteredUnlock.countDown()
                    }
                }
                gate.reset()
                if (!gate.fresh() && !gate.await(abort)) throw PresenceNeeded()
            }
            override fun publicLine(comment: String) = ecOpenSsh(kp) + " " + comment
            override fun auth() = HostConnection.Auth.Key(kp)
        }

        // задерживаем teardown A, пока параллельно запускается B и получает новую попытку присутствия
        val holdTeardownA = CountDownLatch(1)
        val teardownARan = CountDownLatch(1)
        val sA = PairingSession(
            codeA, MemoryHosts(), "TestPhone", key,
            teardownRunner = { r ->
                Thread {
                    holdTeardownA.await(5, TimeUnit.SECONDS)
                    r.run()
                    teardownARan.countDown()
                }.start()
            },
        )
        sA.start()
        assertTrue(prompt1Shown.await(5, TimeUnit.SECONDS))
        val waitA = System.currentTimeMillis() + 5_000
        while (aThread.get()?.state != Thread.State.TIMED_WAITING && System.currentTimeMillis() < waitA) Thread.yield()
        assertEquals(Thread.State.TIMED_WAITING, aThread.get()?.state)

        sA.cancel()

        // B запускается до завершения задержанного teardown A: т.к. A уже логически отменён, B получает свой Attempt2
        val hostsB = MemoryHosts()
        val sB = PairingSession(codeB, hostsB, "TestPhone", key)
        sB.start()
        assertTrue("B должен войти в unlock до отпускания teardown A", bEnteredUnlock.await(5, TimeUnit.SECONDS))
        assertTrue("B должен получить собственную попытку присутствия", prompt2Shown.await(5, TimeUnit.SECONDS))
        val waitB = System.currentTimeMillis() + 5_000
        while (bThread.get()?.state != Thread.State.TIMED_WAITING && System.currentTimeMillis() < waitB) Thread.yield()
        assertEquals(Thread.State.TIMED_WAITING, bThread.get()?.state)

        // отпускаем задержанный teardown A и поздний ответ A: они НЕ отменяют и НЕ подтверждают B
        holdTeardownA.countDown()
        assertTrue(teardownARan.await(5, TimeUnit.SECONDS))
        val id1 = firstAttemptId.get()
        val id2 = secondAttemptId.get()
        assertTrue(id2 != 0L && id2 != id1)
        donesByAttempt[id1]!!(true)
        assertFalse("поздний done(true) старой попытки A не должен делать grant свежим", gate.fresh())
        assertEquals("задержанный teardown A не смеет отменить новую попытку B", 0, cancelsByAttempt[id2]!!.get())

        // пользователь подтверждает именно окно B -> B успешно завершает сопряжение
        donesByAttempt[id2]!!(true)
        val pairedB = awaitState(sB) { it is PairingState.Paired } as PairingState.Paired
        assertEquals("b-ok", pairedB.host.phoneId)
    }

    @Test fun grantExpiringBetweenPreflightAndRealSignerRetriesPreflightWithoutExtraInvite() {
        val mac = newMac()
        val (code, _) = inviteCode(mac, confirm = false)
        mac.redeemReplies = listOf("""{"added":true,"phone":{"id":"non-interactive-ok","name":"TestPhone","paired":"2026-12-26"}}""")

        var gateNow = 1_000L
        val gate = dev.agdroid.ssh.PresenceGate(waitMs = 60_000, now = { gateNow })
        val secondPromptShown = CountDownLatch(1)
        val secondPromptDone = AtomicReference<(Boolean) -> Unit>()
        val prompts = AtomicInteger()
        val signerCalls = AtomicInteger()
        val promptsDuringDial = AtomicInteger()
        val inOwnDial = java.util.concurrent.atomic.AtomicBoolean(false)

        gate.scopedAsker = { _, _, done ->
            if (inOwnDial.get()) promptsDuringDial.incrementAndGet()
            if (prompts.incrementAndGet() == 1) {
                done(true)
            } else {
                secondPromptDone.set(done)
                secondPromptShown.countDown()
            }
            {}
        }

        val kp = ecKeyPair()
        val key = object : PhoneKey {
            override fun unlock(abort: AbortHandle) {
                gate.reset()
                if (!gate.hasAsker()) throw PresenceNeeded()
                if (!gate.fresh() && !gate.await(abort)) throw PresenceNeeded()
            }
            override fun publicLine(comment: String) = ecOpenSsh(kp) + " " + comment
            override fun auth() = error("pairing must use authForPairing()")
            override fun authForPairing() = HostConnection.Auth.Signer(object : SignatureProxy(kp.public) {
                override fun sign(message: ByteArray, hashAlgorithm: String): ByteArray {
                    val call = signerCalls.incrementAndGet()
                    // моделируем истечение 5-минутного окна ПОСЛЕ успешного preflight и ДО реальной подписи в SSH USERAUTH
                    if (call == 1) {
                        gateNow += dev.agdroid.ssh.PresenceGate.LIFETIME_MS + 1_000L
                    }
                    // неинтерактивный подписант (как DeviceKey.authNonInteractive): никогда не вызывает gate.await()
                    if (!gate.hasAsker() || !gate.fresh()) throw PresenceNeeded()
                    return ECDSASHA2NISTP256Verify.get().generateSignature(message, kp.private, null)
                }
            })
        }

        val trackedTransport = object : AbortablePairingTransport {
            override fun open(
                host: String,
                port: Int,
                user: String,
                check: HostCheck,
                auth: HostConnection.Auth,
                abort: AbortHandle,
            ): PairingConnection {
                val isOwn = check is HostCheck.Pinned
                if (isOwn) inOwnDial.set(true)
                return try {
                    SshPairingTransport.open(host, port, user, check, auth, abort)
                } finally {
                    if (isOwn) inOwnDial.set(false)
                }
            }
        }

        val clock = FakePairingClock()
        val hosts = MemoryHosts()
        val session = PairingSession(code, hosts, "TestPhone", key, transport = trackedTransport, clock = clock)
        session.start()

        // после истечения окна между preflight и signer сопряжение вернулось к preflight ВНЕ 10 с бюджета
        assertTrue("должен открыться 2-й запрос присутствия вне 10 с бюджета", secondPromptShown.await(5, TimeUnit.SECONDS))
        assertEquals("внутри 10 с входа своим ключом не должно открываться окон присутствия", 0, promptsDuringDial.get())
        // 30 с ожидания пользователя не вызывают таймаут 10 с входа
        clock.advanceBy(30_000)
        assertEquals(PairingState.Finishing, session.state.value)

        secondPromptDone.get()(true)
        val paired = awaitState(session) { it is PairingState.Paired } as PairingState.Paired
        assertEquals("non-interactive-ok", paired.host.phoneId)
        assertEquals("инвайт должен тратиться ровно один раз", 1, mac.redeemCalls)
        assertEquals(2, signerCalls.get())
        assertEquals(2, prompts.get())
    }

    @Test fun forgettingLastHostWhilePairingReusesAliasPreventsSecondPairingFromRotatingKey() {
        val macA = newMac()
        val macB = newMac()
        val (codeA, _) = inviteCode(macA, confirm = false)
        val (codeB, _) = inviteCode(macB, confirm = false)
        macA.redeemReplies = listOf("""{"added":true,"phone":{"id":"reuse-a","name":"TestPhone","paired":"2026-12-26"}}""")
        macB.redeemReplies = listOf("""{"added":true,"phone":{"id":"reuse-b","name":"TestPhone","paired":"2026-12-26"}}""")

        val sharedKey = RotatingPhoneKey()
        val initialKey = ecOpenSsh(sharedKey.current)
        val existingHost = Host("Existing", "198.51.100.99", 22, "me", "ecdsa-sha2-nistp256 AAAA", "mac", presence = true)
        val base = MemoryHosts()
        base.save(existingHost, notify = false)

        val commitAEntered = CountDownLatch(1)
        val releaseCommitA = CountDownLatch(1)
        val storeA = object : HostRegistry by base {
            override fun commitPaired(
                address: String,
                port: Int,
                user: String,
                notify: Boolean,
                build: (existing: Host?) -> Host?,
            ): CommitResult {
                commitAEntered.countDown()
                releaseCommitA.await(10, TimeUnit.SECONDS)
                return base.commitPaired(address, port, user, notify, build)
            }
        }

        // 1. A запускается при наличии existingHost -> переиспользует текущий alias (prepare(fresh=false)), проходит own-key proof и ждёт перед commit
        val sA = PairingSession(codeA, storeA, "TestPhone", sharedKey)
        sA.start()
        assertTrue(commitAEntered.await(5, TimeUnit.SECONDS))

        // 2. Пользователь забывает последний existingHost (в store теперь 0 presence-хостов!)
        base.remove(existingHost)
        assertTrue(base.all().isEmpty())

        // 3. B запускается на том же слоте ключа -> НЕ смеет вызвать prepare(fresh=true), пока активна бронь A
        val sB = PairingSession(codeB, base, "TestPhone", sharedKey)
        sB.start()
        val pairedB = awaitState(sB) { it is PairingState.Paired } as PairingState.Paired

        releaseCommitA.countDown()
        val pairedA = awaitState(sA) { it is PairingState.Paired } as PairingState.Paired
        assertEquals("reuse-a", pairedA.host.phoneId)
        assertEquals("reuse-b", pairedB.host.phoneId)
        assertEquals("ключ телефона не должен ротироваться, пока A держит бронь на слоте", initialKey, ecOpenSsh(sharedKey.current))
        assertEquals(listOf(false, false), sharedKey.prepareCalls)

        // 4. Один текущий ключ реально входит по SSH на ОБА сохранённых хоста
        HostConnection.open("127.0.0.1", macA.port, "me", HostCheck.Pinned(pairedA.host.hostKey), sharedKey.auth()).close()
        HostConnection.open("127.0.0.1", macB.port, "me", HostCheck.Pinned(pairedB.host.hostKey), sharedKey.auth()).close()
    }

    @Test fun samePinReplacementRecordIsUntouchedByStaleVersionProbe() {
        val mac = newMac()
        val (codeA, _) = inviteCode(mac, confirm = false)
        val versionAEntered = CountDownLatch(1)
        val releaseVersionA = CountDownLatch(1)
        val versionCalls = AtomicInteger()
        mac.redeemReplies = listOf("""{"added":true,"phone":{"id":"rec-a","name":"TestPhone","paired":"2026-12-26"}}""")
        mac.versionHandler = { ctx ->
            if (versionCalls.incrementAndGet() == 1) {
                versionAEntered.countDown()
                releaseVersionA.await(10, TimeUnit.SECONDS)
                ctx.writeLine("""{"ok":true,"result":{"macCatalog":{"live":true}}}""")
            } else {
                ctx.writeLine("""{"ok":true,"result":{"versions":{"agterm":"0.1.0"}}}""")
            }
            ctx.exit(0)
        }

        val hosts = MemoryHosts()
        val sA = PairingSession(codeA, hosts, "TestPhone", RotatingPhoneKey())
        sA.start()
        assertTrue(versionAEntered.await(5, TimeUnit.SECONDS))
        val savedA = hosts.all().single()
        assertEquals("rec-a", savedA.phoneId)

        // удаляем A и пере-сопрягаем B на ТОТ ЖЕ адрес и ТОТ ЖЕ пин hostKey (другой recordId!)
        hosts.remove(savedA)
        val (codeB, _) = inviteCode(mac, confirm = false)
        mac.redeemReplies = listOf("""{"added":true,"phone":{"id":"rec-b","name":"TestPhone","paired":"2026-12-26"}}""")
        val sB = PairingSession(codeB, hosts, "TestPhone", RotatingPhoneKey())
        sB.start()
        val pairedB = awaitState(sB) { it is PairingState.Paired } as PairingState.Paired
        assertEquals("server", pairedB.host.kind)
        assertEquals(savedA.hostKey, pairedB.host.hostKey)
        assertTrue(savedA.recordId != pairedB.host.recordId)

        // отпускаем запоздавший version-проб A ("mac"): он НЕ должен менять kind записи B и завершает A как Removed
        releaseVersionA.countDown()
        val stateA = awaitState(sA) { it == PairingState.Removed || it is PairingState.Paired }
        assertEquals(PairingState.Removed, stateA)
        val live = hosts.all().single()
        assertEquals("rec-b", live.phoneId)
        assertEquals("server", live.kind)
        assertEquals(pairedB.host.recordId, live.recordId)
    }

    @Test fun backCancelDoesNotBlockBehindHostStoreLockAndBlocksLateReservationAdmission() {
        val macA = newMac()
        val (codeA, _) = inviteCode(macA, confirm = false)
        val inStoreAll = CountDownLatch(1)
        val releaseStoreAll = CountDownLatch(1)
        val base = MemoryHosts()
        val blockingStore = object : HostRegistry by base {
            override fun all(): List<Host> {
                inStoreAll.countDown()
                releaseStoreAll.await(10, TimeUnit.SECONDS)
                return base.all()
            }
        }

        val sharedKey = RotatingPhoneKey()
        val sA = PairingSession(codeA, blockingStore, "TestPhone", sharedKey)
        sA.start()
        assertTrue("рабочий поток A должен дойти до store.all() вне stateLock/reservationLock", inStoreAll.await(5, TimeUnit.SECONDS))

        // Back (cancel) обязан вернуть управление немедленно, пока блокировка реестра удерживается
        val cancelDone = CountDownLatch(1)
        Thread {
            sA.cancel()
            cancelDone.countDown()
        }.start()
        assertTrue("cancel() не должен ждать store.all()", cancelDone.await(1, TimeUnit.SECONDS))

        // отпускаем store.all(): отменённый поток A не вызывает prepare() и не держит бронь
        releaseStoreAll.countDown()
        val macB = newMac()
        val (codeB, _) = inviteCode(macB, confirm = false)
        macB.redeemReplies = listOf("""{"added":true,"phone":{"id":"after-cancel","name":"TestPhone","paired":"2026-12-26"}}""")
        val sB = PairingSession(codeB, base, "TestPhone", sharedKey)
        sB.start()
        val pairedB = awaitState(sB) { it is PairingState.Paired } as PairingState.Paired
        assertEquals("after-cancel", pairedB.host.phoneId)
        assertEquals("устаревшая бронь A не должна мешать B получить prepare(fresh=true)", listOf(true), sharedKey.prepareCalls)
    }

    @Test fun backDuringCommitPairedDoesNotBlockBehindStoreLockAndSavesNothing() {
        val mac = newMac()
        val (code, _) = inviteCode(mac, confirm = false)
        mac.redeemReplies = listOf("""{"added":true,"phone":{"id":"cancel-at-commit","name":"TestPhone","paired":"2026-12-26"}}""")

        val storeLock = Any()
        val waitingForStoreLock = CountDownLatch(1)
        val commitReturned = CountDownLatch(1)
        val holdStoreLock = CountDownLatch(1)
        val storeLocked = CountDownLatch(1)
        val base = MemoryHosts()

        val gatedStore = object : HostRegistry by base {
            override fun commitPaired(
                address: String,
                port: Int,
                user: String,
                notify: Boolean,
                build: (existing: Host?) -> Host?,
            ): CommitResult {
                waitingForStoreLock.countDown()
                return synchronized(storeLock) {
                    base.commitPaired(address, port, user, notify, build).also { commitReturned.countDown() }
                }
            }
        }

        // держим блокировку хранилища в другом потоке ДО того, как commitPaired до неё дойдёт
        Thread {
            synchronized(storeLock) {
                storeLocked.countDown()
                holdStoreLock.await(10, TimeUnit.SECONDS)
            }
        }.start()
        assertTrue(storeLocked.await(5, TimeUnit.SECONDS))

        val sharedKey = RotatingPhoneKey()
        val session = PairingSession(code, gatedStore, "TestPhone", sharedKey)
        session.start()
        assertTrue("сопряжение должно дойти до commitPaired (до ожидания storeLock)", waitingForStoreLock.await(5, TimeUnit.SECONDS))

        // Back (cancel) обязан вернуть управление немедленно, пока storeLock удерживается
        val cancelDone = CountDownLatch(1)
        Thread {
            session.cancel()
            cancelDone.countDown()
        }.start()
        assertTrue("cancel() не смеет ждать storeLock во время commitPaired", cancelDone.await(1, TimeUnit.SECONDS))

        // отпускаем storeLock: отменённая попытка перепроверяет поколение в точке записи и ничего не сохраняет
        holdStoreLock.countDown()
        assertTrue(commitReturned.await(5, TimeUnit.SECONDS))
        assertTrue("отменённая на границе commitPaired попытка не должна сохранять хост", base.all().isEmpty())

        // следующая попытка на том же ключе не заблокирована устаревшей бронью
        val mac2 = newMac()
        val (code2, _) = inviteCode(mac2, confirm = false)
        mac2.redeemReplies = listOf("""{"added":true,"phone":{"id":"fresh-after-commit-cancel","name":"TestPhone","paired":"2026-12-26"}}""")
        val s2 = PairingSession(code2, base, "TestPhone", sharedKey)
        s2.start()
        val paired2 = awaitState(s2) { it is PairingState.Paired } as PairingState.Paired
        assertEquals("fresh-after-commit-cancel", paired2.host.phoneId)
        assertEquals(listOf(true, true), sharedKey.prepareCalls)
    }

    @Test fun suspendDuringProbeWithStoreLockHeldReturnsImmediatelyOffMain() {
        val mac = newMac()
        val (code, _) = inviteCode(mac, confirm = false)
        mac.redeemReplies = listOf("""{"added":true,"phone":{"id":"suspend-off-main","name":"TestPhone","paired":"2026-12-26"}}""")
        val probeEntered = CountDownLatch(1)
        val releaseProbe = CountDownLatch(1)
        mac.versionHandler = { ctx ->
            probeEntered.countDown()
            releaseProbe.await(10, TimeUnit.SECONDS)
            ctx.writeLine("""{"ok":true,"result":{"macCatalog":{"live":true}}}""")
            ctx.exit(0)
        }

        val storeLock = Any()
        val base = MemoryHosts()
        val lockedStore = object : HostRegistry by base {
            override fun all(): List<Host> = synchronized(storeLock) { base.all() }
            override fun findMatching(host: Host): Host? = synchronized(storeLock) { base.findMatching(host) }
            override fun commitPaired(
                address: String,
                port: Int,
                user: String,
                notify: Boolean,
                build: (existing: Host?) -> Host?,
            ): CommitResult = synchronized(storeLock) { base.commitPaired(address, port, user, notify, build) }
        }

        val session = PairingSession(code, lockedStore, "TestPhone", RotatingPhoneKey())
        session.start()
        assertTrue(probeEntered.await(5, TimeUnit.SECONDS))

        // удерживаем storeLock в стороннем потоке, затем вызываем suspend() (ON_STOP)
        val holdStore = CountDownLatch(1)
        val storeHeld = CountDownLatch(1)
        Thread {
            synchronized(storeLock) {
                storeHeld.countDown()
                holdStore.await(10, TimeUnit.SECONDS)
            }
        }.start()
        assertTrue(storeHeld.await(5, TimeUnit.SECONDS))

        val suspendReturned = CountDownLatch(1)
        Thread {
            session.suspend()
            suspendReturned.countDown()
        }.start()
        assertTrue("suspend() не должен ждать storeLock в findMatching()", suspendReturned.await(1, TimeUnit.SECONDS))

        // отпускаем storeLock -> фоновая проверка завершает состояние Paired(unknown)
        holdStore.countDown()
        val paired = awaitState(session) { it is PairingState.Paired } as PairingState.Paired
        assertEquals("unknown", paired.host.kind)
        releaseProbe.countDown()
    }

    @Test fun homeAndQuickResumeAfterCommitAdmissionResolvesPairedInsteadOfDuplicate() {
        val mac = newMac()
        val (code, _) = inviteCode(mac, confirm = false)
        mac.redeemReplies = listOf("""{"added":true,"phone":{"id":"home-quick-resume","name":"TestPhone","paired":"2026-12-26"}}""")

        val afterBuildAdmitted = CountDownLatch(1)
        val releaseCommitReturn = CountDownLatch(1)
        val base = MemoryHosts()
        val store = object : HostRegistry by base {
            override fun commitPaired(
                address: String,
                port: Int,
                user: String,
                notify: Boolean,
                build: (existing: Host?) -> Host?,
            ): CommitResult {
                val res = base.commitPaired(address, port, user, notify, build)
                // удерживаем возврат commitPaired сразу ПОСЛЕ допуска и записи (до публикации pinned!)
                afterBuildAdmitted.countDown()
                releaseCommitReturn.await(10, TimeUnit.SECONDS)
                return res
            }
        }

        val session = PairingSession(code, store, "TestPhone", RotatingPhoneKey())
        session.start()
        assertTrue(afterBuildAdmitted.await(5, TimeUnit.SECONDS))

        // Home + немедленный возврат ДО того, как commitPaired вернул управление и опубликовал pinned:
        // suspend() не виснет, а resume() не перезапускает сессию в ложный Duplicate!
        session.suspend()
        session.resume()
        releaseCommitReturn.countDown()

        val finalState = awaitState(session) { it is PairingState.Paired || it is PairingState.Duplicate }
        assertTrue("ожидали Paired, но получили $finalState", finalState is PairingState.Paired)
        assertEquals("unknown", (finalState as PairingState.Paired).host.kind)
        assertEquals(1, base.all().size)
        assertEquals(1, base.syncCount.get())
    }

    @Test fun rejectedWatcherStartDuringBackgroundCommitStillPublishesPaired() {
        val mac = newMac()
        val (code, _) = inviteCode(mac, confirm = false)
        mac.redeemReplies = listOf("""{"added":true,"phone":{"id":"bg-fgs-rejected","name":"TestPhone","paired":"2026-12-26"}}""")

        val afterBuildAdmitted = CountDownLatch(1)
        val releaseCommitReturn = CountDownLatch(1)
        val firstSyncFailed = CountDownLatch(1)
        val secondSyncSucceeded = CountDownLatch(1)
        val syncCalls = AtomicInteger()
        val base = MemoryHosts()
        val store = object : HostRegistry by base {
            override fun commitPaired(
                address: String,
                port: Int,
                user: String,
                notify: Boolean,
                build: (existing: Host?) -> Host?,
            ): CommitResult {
                val res = base.commitPaired(address, port, user, notify, build)
                afterBuildAdmitted.countDown()
                releaseCommitReturn.await(10, TimeUnit.SECONDS)
                return res
            }
            override fun sync() {
                if (syncCalls.incrementAndGet() == 1) {
                    firstSyncFailed.countDown()
                    throw IllegalStateException("ForegroundServiceStartNotAllowedException")
                }
                base.sync()
                secondSyncSucceeded.countDown()
            }
        }

        val session = PairingSession(code, store, "TestPhone", RotatingPhoneKey())
        session.start()
        assertTrue(afterBuildAdmitted.await(5, TimeUnit.SECONDS))

        // Home во время фиксации -> фоновый sync отклонён Android, но экран всё равно получает Paired(unknown)
        session.suspend()
        releaseCommitReturn.countDown()

        val finalState = awaitState(session) { it is PairingState.Paired || it is PairingState.Duplicate || it is PairingState.Failed }
        assertTrue("отказ запуска фонового WatchService не должен вешать экран на Finishing, было $finalState", finalState is PairingState.Paired)
        assertEquals("unknown", (finalState as PairingState.Paired).host.kind)
        assertTrue(firstSyncFailed.await(5, TimeUnit.SECONDS))
        assertEquals(0, base.syncCount.get())

        // возврат в приложение (ON_RESUME -> resume()) повторяет отложенный sync уже в foreground и запускает WatchService
        session.resume()
        assertTrue("отложенный sync обязан повториться при возврате на экран", secondSyncSucceeded.await(5, TimeUnit.SECONDS))
        assertEquals(1, base.syncCount.get())
        assertEquals(2, syncCalls.get())
        assertEquals(1, base.all().size)
    }
}
