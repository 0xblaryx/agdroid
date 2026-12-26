package dev.agdroid.ssh

import dev.agdroid.ssh.sessionAction
import dev.agdroid.core.UiText
import dev.agdroid.core.catalogJson
import dev.agdroid.R
import dev.agdroid.core.Remote
import com.google.crypto.tink.subtle.Ed25519Sign
import dev.agdroid.core.PairingCode
import dev.agdroid.core.SessionRow
import dev.agdroid.hosts.Host
import dev.agdroid.hosts.HostRegistry
import dev.agdroid.hosts.Pairer
import dev.agdroid.hosts.PhoneKey
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.URLEncoder
import java.security.KeyPair
import java.util.Base64

/** SSH-слой против настоящего sshd с подставным agtermctl (docs/protocol/01, 03). */
class HostIntegrationTest {
    private val mac = FakeMac()
    private val phone = ecKeyPair()
    private val streams = mutableListOf<CatalogStream>()

    @After fun tearDown() { streams.forEach { it.stop() }; mac.close() }

    private class MemoryHosts : HostRegistry {
        val list = mutableListOf<Host>()
        override fun all() = list.toList()
        override fun save(host: Host) { list.removeAll { it.address == host.address && it.port == host.port }; list += host }
        override fun remove(host: Host) { list -= host }
    }

    private inner class TestPhoneKey(val kp: KeyPair) : PhoneKey {
        val prepared = mutableListOf<Boolean>()
        var locked = false
        override fun prepare(fresh: Boolean) { prepared += fresh }
        override fun unlock() { if (locked) throw PresenceNeeded() }
        override fun publicLine(comment: String) = ecOpenSsh(kp) + " " + comment
        override fun auth() = HostConnection.Auth.Key(kp)
    }

    private fun inviteCode(fingerprint: String = mac.hostFingerprint): PairingCode {
        val seed = ByteArray(32) { (it * 7).toByte() }
        val pub = Ed25519Sign.KeyPair.newKeyPairFromSeed(seed).publicKey
        // blob ssh-ed25519: string("ssh-ed25519") ‖ string(pub)
        val blob = java.io.ByteArrayOutputStream().apply {
            fun str(b: ByteArray) { write(java.nio.ByteBuffer.allocate(4).putInt(b.size).array()); write(b) }
            str("ssh-ed25519".toByteArray()); str(pub)
        }.toByteArray()
        mac.allowed += "ssh-ed25519 " + Base64.getEncoder().encodeToString(blob)
        fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
        return PairingCode.parse("agterm://host?h=127.0.0.1&p=${mac.port}&u=me&fp=${enc(fingerprint)}&k=${enc(Base64.getEncoder().encodeToString(seed))}&c=1")
    }

    @Test fun pairingRegistersPhoneKeyAndPinsHost() {
        val hosts = MemoryHosts()
        val steps = mutableListOf<Pairer.Step>()
        val host = Pairer(hosts, "Test Phone", TestPhoneKey(phone)).pair(inviteCode()) { steps += it }
        assertEquals("127.0.0.1", host.name) // адрес целиком, а не «127»
        assertTrue(steps.contains(Pairer.Step.Confirm("123456")))
        assertEquals(mac.hostKeyLine, host.hostKey)
        assertEquals("mac", host.kind)
        assertEquals("abc", host.phoneId)
        assertTrue(ecOpenSsh(phone) in mac.allowed)
        assertEquals(listOf(host), hosts.all())
        assertTrue(host.presence)
        // повторное сопряжение того же мака не начинается
        try { Pairer(hosts, "Test Phone", TestPhoneKey(phone)).pair(inviteCode()) {}; fail() } catch (e: Pairer.Failed) {}
    }

    // хост, сопряжённый прежним ключом без подтверждения личности, иначе на новый ключ не перевести
    @Test fun hostPairedWithTheOldKeyPairsAgainInItsPlace() {
        val hosts = MemoryHosts()
        hosts.save(Host("MacBook Pro 14", "127.0.0.1", mac.port, "me", mac.hostKeyLine, "mac"))
        val key = TestPhoneKey(phone)
        val host = Pairer(hosts, "Test Phone", key).pair(inviteCode()) {}
        assertEquals(listOf(host), hosts.all())
        assertTrue(host.presence)
        assertEquals(listOf(true), key.prepared) // ключом не сопряжён ни один хост: он новый
        assertEquals("MacBook Pro 14", host.name) // своё имя хоста не теряется
    }

    @Test fun secondHostPairsWithTheKeyTheFirstUses() {
        val hosts = MemoryHosts()
        hosts.save(Host("other", "10.0.0.9", 22, "me", mac.hostKeyLine, "mac", presence = true))
        val key = TestPhoneKey(phone)
        Pairer(hosts, "Test Phone", key).pair(inviteCode()) {}
        assertEquals(listOf(false), key.prepared) // новый ключ отрезал бы первый хост
    }

    @Test fun pairingStopsWhenHostKeyNotInCode() {
        val wrong = "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(ByteArray(32))
        try {
            Pairer(MemoryHosts(), "Test Phone", TestPhoneKey(phone)).pair(inviteCode(wrong)) {}
            fail("ожидали остановку")
        } catch (e: HostKeyMismatch) { assertEquals(dev.agdroid.R.string.pair_other_server, e.text.id) } // не «ключ мака сменился»
        assertEquals(0, mac.redeemCalls)
        assertEquals(0, mac.authAttempts.get()) // до ключа телефона дело не дошло
    }

    // код одноразовый: отказ от отпечатка тратил его, и на маке приходилось делать новый
    @Test fun aDeclinedFingerprintLeavesTheCodeUnspent() {
        val key = TestPhoneKey(phone).apply { locked = true }
        val last = Pairer.Last()
        try { Pairer(MemoryHosts(), "Test Phone", key, last).pair(inviteCode()) {}; fail() } catch (e: PresenceNeeded) {}
        assertEquals(0, mac.authAttempts.get())
        key.locked = false
        Pairer(MemoryHosts(), "Test Phone", key, last).pair(inviteCode()) {}
        assertEquals(listOf(true, false), key.prepared)
    }

    // мак принял ключ, а ответ потерялся: код потрачен, и сопряжение с новым ключом не удалось бы уже никогда
    @Test fun aLostAnswerIsSettledByThePhonesOwnKey() {
        mac.redeemDrop = true
        mac.mute = { "version" in it } // и вид хоста узнать не вышло: хост всё равно сопряжён
        val hosts = MemoryHosts()
        val host = Pairer(hosts, "Test Phone", TestPhoneKey(phone), answerMs = 500).pair(inviteCode()) {}
        assertEquals(listOf(host), hosts.all())
        assertEquals("unknown", host.kind)
    }

    @Test fun aSpentCodePairsAgainWithTheKeyTheMacAlreadyTook() {
        val code = inviteCode()
        val invite = mac.allowed.single()
        val key = TestPhoneKey(phone)
        val last = Pairer.Last()
        val left = MemoryHosts()
        val first = Pairer(left, "Test Phone", key, last)
        // ушли с экрана, пока на маке подтверждали: хост не появляется
        try { first.pair(code) { if (it is Pairer.Step.Confirm) first.cancel() }; fail() } catch (e: java.util.concurrent.CancellationException) {}
        assertTrue(left.all().isEmpty())
        mac.allowed -= invite
        val hosts = MemoryHosts()
        Pairer(hosts, "Test Phone", key, last).pair(code) {}
        assertEquals(1, hosts.all().size)
        assertEquals(listOf(true, false), key.prepared)
    }

    // мак замолчал: экран крутил ожидание без конца
    @Test(timeout = 15_000) fun aSilentMacEndsThePairing() {
        mac.mute = { "redeem" in it }
        try { Pairer(MemoryHosts(), "Test Phone", TestPhoneKey(phone), answerMs = 300).pair(inviteCode()) {}; fail() }
        catch (e: Pairer.Failed) { assertEquals(UiText.of(R.string.pair_no_answer), e.text) }
    }

    @Test fun declinedPairingIsReported() {
        mac.redeemReplies = listOf("""{"confirm":"654321","expires":1}""", """{"added":false,"confirmed":false}""")
        try { Pairer(MemoryHosts(), "Test Phone", TestPhoneKey(phone)).pair(inviteCode()) {}; fail() }
        catch (e: Pairer.Failed) { assertEquals(UiText.of(R.string.pair_declined), e.text) }
    }

    @Test fun pinnedKeyMismatchStops() {
        mac.allowed += ecOpenSsh(phone)
        try {
            HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(ecOpenSsh(ecKeyPair())), HostConnection.Auth.Key(phone))
            fail()
        } catch (e: HostKeyMismatch) {}
    }

    @Test fun unknownKeyIsOfferedOnce() {
        try {
            HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
            fail()
        } catch (e: KeyRefused) {}
        assertTrue("попыток входа: ${mac.authAttempts.get()}", mac.authAttempts.get() <= 1)
    }

    private fun stream(silenceMs: Long = 35_000): CatalogStream {
        mac.allowed += ecOpenSsh(phone)
        return CatalogStream(
            { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
            silenceMs = silenceMs, backoffMs = { 100 },
        ).also { streams += it; it.start() }
    }

    private fun CatalogStream.await(seconds: Long = 10, pred: (CatalogStream.State) -> Boolean): CatalogStream.State {
        val deadline = System.currentTimeMillis() + seconds * 1000
        while (System.currentTimeMillis() < deadline) { state.value.let { if (pred(it)) return it }; Thread.sleep(50) }
        throw AssertionError("не дождались состояния, сейчас: ${state.value}")
    }

    private val items = { s: CatalogStream.State -> s.rows.filterIsInstance<SessionRow.Item>() }

    @Test fun streamShowsSessionsAndAnswersPings() {
        val s = stream()
        val st = s.await { it.status == CatalogStream.Status.Live && items(it).size == 2 }
        assertTrue(items(st).any { it.session.name.contains("Android client") })
        mac.catalogOut!!("""{"kind":"ping"}""")
        mac.awaitReceived({ it == """{"kind":"ack"}""" })
    }

    @Test fun blockedSessionMovesToTop() {
        val s = stream()
        val st = s.await { items(it).size == 2 }
        val target = items(st).first().session
        val epoch = "D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity"
        mac.catalogOut!!("""{"frame":{"epoch":"$epoch","kind":"session.changed","rev":3,"session":{"id":"${target.id}","name":"${target.name}","primary":"${target.primary}","lifecycle":"live","status":{"state":"blocked"}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")
        val after = s.await { it.rows.firstOrNull() == SessionRow.Header("", SessionRow.Kind.NEEDS_YOU) }
        assertEquals(target.id, (after.rows[1] as SessionRow.Item).session.id)
    }

    // чужой ключ повтором не исправить: поток встаёт на «ключ изменился» с отпечатком, а не дозванивается по кругу
    @Test fun changedHostKeyStopsTheStreamWithThePresentedKey() {
        mac.allowed += ecOpenSsh(phone)
        // повтор поставил бы Retrying: до Refused поток доходит, только если не дозванивается снова
        val s = CatalogStream({
            HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(ecOpenSsh(ecKeyPair())), HostConnection.Auth.Key(phone))
        }, backoffMs = { 50 }).also { streams += it; it.start() }
        val st = s.await { it.status is CatalogStream.Status.Refused }
        assertEquals(Remote.fingerprint(Base64.getDecoder().decode(mac.hostKeyLine.split(' ')[1])),
            (st.status as CatalogStream.Status.Refused).keyChanged)
    }

    // мак проснулся или вернулась сеть: в фоне пауза до 5 минут, и уведомления ждали бы её конца
    @Test(timeout = 15_000) fun aReturnedNetworkEndsThePauseButNotARefusal() {
        mac.allowed += ecOpenSsh(phone)
        val up = java.util.concurrent.atomic.AtomicBoolean(false)
        val pauses = java.util.concurrent.CopyOnWriteArrayList<Int>()
        val hub = CatalogHub { connect -> CatalogStream(connect, backoffMs = { pauses += it; if (it < 3) 1 else 600_000 }) }
        val s = hub.acquire("k") {
            if (!up.get()) throw java.io.IOException("no route")
            HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
        }.also { streams += it }
        val end = System.currentTimeMillis() + 5000
        while (3 !in pauses && System.currentTimeMillis() < end) Thread.sleep(10)
        up.set(true)
        hub.wakeAll()
        s.await { it.status == CatalogStream.Status.Live }

        val tries = java.util.concurrent.atomic.AtomicInteger()
        val refused = hub.acquire("r") { tries.incrementAndGet(); throw KeyRefused() }.also { streams += it }
        refused.await { it.status is CatalogStream.Status.Refused }
        hub.wakeAll()
        Thread.sleep(200) // отказ не будим: повторы OpenSSH наказывает
        assertEquals(1, tries.get())
    }

    // отказ ключу повтором не исправить, а каждая попытка приближает блокировку у OpenSSH
    @Test fun aRefusedPhoneKeyStopsTheStream() {
        val s = CatalogStream({
            HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
        }, backoffMs = { 50 }).also { streams += it; it.start() }
        val st = s.await { it.status is CatalogStream.Status.Refused }
        assertEquals(UiText.of(R.string.key_refused), (st.status as CatalogStream.Status.Refused).reason)
    }

    // сеть пропала, а сокет не порвался: команда ждала вечно, и с ней список, терминал и вопросы
    @Test(timeout = 10_000) fun aSilentMacEndsTheCommandAndTheConnectionSurvives() {
        val c = device()
        mac.mute = { "version" in it }
        try { c.run(Remote.agtermctl("version --json"), timeoutMs = 300); fail() } catch (e: NoAnswer) {}
        mac.mute = { false }
        assertTrue(c.run(Remote.agtermctl("version --json")).stdout.contains("macCatalog"))
        c.close()
    }

    // молчит уже само соединение, а не команда: открытие канала держало замок sshlib, и закрыть соединение было нельзя
    @Test(timeout = 15_000) fun aConnectionThatWentSilentCanStillBeClosed() {
        mac.allowed += ecOpenSsh(phone)
        val frozen = java.util.concurrent.atomic.AtomicBoolean()
        java.net.ServerSocket(0, 5, java.net.InetAddress.getLoopbackAddress()).use { relay ->
            fun pipe(from: java.net.Socket, to: java.net.Socket) = kotlin.concurrent.thread(isDaemon = true) {
                runCatching {
                    val buf = ByteArray(8192)
                    while (true) { val n = from.getInputStream().read(buf); if (n < 0) break; if (!frozen.get()) to.getOutputStream().write(buf, 0, n) }
                }
            }
            kotlin.concurrent.thread(isDaemon = true) {
                runCatching { val a = relay.accept(); val b = java.net.Socket("127.0.0.1", mac.port); pipe(a, b); pipe(b, a) }
            }
            val c = HostConnection.open("127.0.0.1", relay.localPort, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
            assertTrue(c.isAlive())
            frozen.set(true)
            try { c.run(Remote.agtermctl("version --json"), timeoutMs = 300); fail() } catch (e: NoAnswer) {}
            c.close()
        }
    }

    // после обрыва мак шлёт сначала список окон, потом сессии: ждущая сессия на миг пропадала, уведомление снималось, а
    // тот же вопрос молчал 10 минут
    @Test fun aReconnectDoesNotDropTheWaitingSession() {
        val alerts = mutableListOf<dev.agdroid.core.AlertRules.Alert>()
        val settled = mutableListOf<Set<String>>()
        val w = HostWatch({ device() }, onAlert = { alerts += it }, assumeAway = true, onSettled = { settled += it })
        val session = catalogJson.decodeFromString<dev.agdroid.core.CatalogSession>(
            """{"id":"S1","name":"s","primary":"P1","lifecycle":"live","status":{"state":"blocked"}}""")
        val live = CatalogStream.State(CatalogStream.Status.Live, listOf(SessionRow.Item(session, "", "W", 0)), fresh = true,
            windows = listOf(dev.agdroid.core.MacFeed.Window("W", "") to dev.agdroid.core.CatalogSnapshot("E", 1, "C")))
        kotlinx.coroutines.runBlocking {
            w.take(live)
            w.take(CatalogStream.State(CatalogStream.Status.Live, fresh = true, loading = true))
            w.take(live)
            assertEquals(listOf(setOf("S1"), setOf("S1")), settled)
            assertEquals(1, alerts.size)
            // а закрытая на маке сессия из списка ждущих уходит
            w.take(live.copy(rows = emptyList()))
            assertEquals(emptySet<String>(), settled.last())
        }
    }

    @Test fun reconnectsAfterChannelClosed() {
        val s = stream()
        s.await { items(it).size == 2 }
        mac.closeCatalog!!()
        s.await { mac.subscribes.get() >= 2 && it.status == CatalogStream.Status.Live && it.fresh }
    }

    @Test fun silenceReopensStream() {
        mac.silentCatalog = true
        stream(silenceMs = 500)
        val deadline = System.currentTimeMillis() + 5000
        while (mac.subscribes.get() < 2 && System.currentTimeMillis() < deadline) Thread.sleep(50)
        assertTrue("подписок: ${mac.subscribes.get()}", mac.subscribes.get() >= 2)
    }

    @Test fun oldAgtermIsRefused() {
        mac.version = """{"ok":true,"result":{"macCatalog":{"server":"0.40","protocol":1,"catalog":1}}}"""
        val st = stream().await { it.status is CatalogStream.Status.Refused }
        assertEquals(UiText.of(R.string.agterm_update), (st.status as CatalogStream.Status.Refused).reason)
        assertEquals(0, mac.subscribes.get())
    }

    private fun configureServer(): String {
        val epoch = "AAAAAAAA-1111-2222-3333-444444444444.activity"
        mac.version = """{"ok":true,"result":{"app":{"version":"0.49.0"},"headless":true,"versions":{"catalog":1,"checkedClose":true,"protocol":1,"server":"0.49.0","statusSince":true}}}"""
        mac.serverCatalog = listOf(
            """{"hello":{"epoch":"$epoch","version":1,"versions":{"catalog":1,"checkedClose":true,"protocol":1,"server":"0.49.0","statusSince":true}},"kind":"hello"}""",
            """{"kind":"snapshot","snapshot":{"catalogID":"BBBBBBBB-1111-2222-3333-444444444444","epoch":"$epoch","rev":0,"versions":{"catalog":1,"checkedClose":true,"protocol":1,"server":"0.49.0","statusSince":true},"workspaces":[{"id":"W1","name":"Work","sessions":[{"id":"S1","name":"server-task","primary":"P1","lifecycle":"live","panes":[{"identity":"P1","daemon":"agterm-11111111111111111111111111111111","endpoint":{"executable":"/zmx","socketDirectory":"/tmp"}}]}]}]}}""",
        )
        return epoch
    }

    @Test fun agtermServerServesSessionsAndDeltas() {
        val epoch = configureServer()
        val s = stream()
        val st = s.await { it.status == CatalogStream.Status.Live && items(it).size == 1 }
        assertTrue(st.server)
        assertTrue(st.checkedClose)
        assertEquals("server-task", items(st).single().session.name)
        assertEquals("BBBBBBBB-1111-2222-3333-444444444444", st.windows.single().second.catalogID)
        mac.catalogOut!!("""{"kind":"ping"}""")
        mac.awaitReceived({ it == """{"kind":"ack"}""" })
        mac.catalogOut!!("""{"epoch":"$epoch","kind":"session.changed","rev":1,"session":{"id":"S1","name":"server-task","primary":"P1","lifecycle":"live","status":{"state":"blocked"}}}""")
        val after = s.await { it.rows.firstOrNull() == SessionRow.Header("", SessionRow.Kind.NEEDS_YOU) }
        assertEquals("S1", (after.rows[1] as SessionRow.Item).session.id)
    }

    @Test fun agtermServerWatchAlertsWithoutMacAwayProbe() {
        val epoch = configureServer()
        val alerts = java.util.concurrent.LinkedBlockingQueue<dev.agdroid.core.AlertRules.Alert>()
        val settled = java.util.concurrent.LinkedBlockingQueue<Set<String>>()
        val w = HostWatch({ device() }, onAlert = { alerts += it }, awayEveryMs = 150, onSettled = { settled += it })
        w.start()
        try {
            w.stream!!.await { items(it).size == 1 }
            mac.catalogOut!!("""{"epoch":"$epoch","kind":"session.changed","rev":1,"session":{"id":"S1","name":"server-task","primary":"P1","lifecycle":"live","status":{"state":"blocked"}}}""")
            val a = alerts.poll(5, java.util.concurrent.TimeUnit.SECONDS)
            assertEquals("S1", a?.sessionId)
            val deadline = System.currentTimeMillis() + 5_000
            var sawWaiting = false
            while (System.currentTimeMillis() < deadline) {
                val s = settled.poll(100, java.util.concurrent.TimeUnit.MILLISECONDS) ?: continue
                if ("S1" in s) { sawWaiting = true; break }
            }
            assertTrue("ожидали S1 в списке ждущих", sawWaiting)
            assertEquals(0, mac.awayProbes.get())
            mac.catalogOut!!("""{"epoch":"$epoch","kind":"session.changed","rev":2,"session":{"id":"S1","name":"server-task","primary":"P1","lifecycle":"live"}}""")
            var cleared = false
            val clearDeadline = System.currentTimeMillis() + 5_000
            while (System.currentTimeMillis() < clearDeadline) {
                val s = settled.poll(100, java.util.concurrent.TimeUnit.MILLISECONDS) ?: continue
                if ("S1" !in s) { cleared = true; break }
            }
            assertTrue("ожидали снятие S1 из списка ждущих", cleared)
        } finally { w.stop() }
    }

    private fun device(): HostConnection {
        mac.allowed += ecOpenSsh(phone)
        return HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
    }

    @Test fun aNonLatinNameReachesTheMacIntact() {
        // sshlib пишет команду exec в ISO-8859-1: без перекодировки кириллица доходила до мака вопросами
        val c = device()
        c.sessionAction(dev.agdroid.core.SessionAction.renameArguments("S1", null), listOf("Проект №1 ✳"))
        assertTrue(mac.commands.last(), mac.commands.last().contains("Проект №1 ✳"))
        c.close()
    }

    @Test fun questionAnswerReachesMac() {
        val c = device()
        val answer = kotlinx.serialization.json.buildJsonObject { put("id", kotlinx.serialization.json.JsonPrimitive("q1")); put("button", kotlinx.serialization.json.JsonPrimitive("send")) }
        assertEquals(dev.agdroid.core.AnswerOutcome.Accepted, c.answerQuestion("PANE-1", answer))
        assertEquals("""{"id":"q1","button":"send"}""", mac.answers.single())
        assertTrue(mac.commands.last().contains("question answer --pane-id '\\''PANE-1'\\'' --json"))
        mac.answerReply = """{"ok":false,"error":"question ended"}"""
        assertEquals(dev.agdroid.core.AnswerOutcome.Ended, c.answerQuestion("PANE-1", answer))
        c.close()
    }

    @Test fun watchAlertsOnlyWhenMacIsFree() {
        val alerts = java.util.concurrent.LinkedBlockingQueue<dev.agdroid.core.AlertRules.Alert>()
        val settled = java.util.concurrent.LinkedBlockingQueue<Set<String>>()
        val w = HostWatch({ device() }, onAlert = { alerts += it }, awayEveryMs = 200, onSettled = { settled += it })
        w.start()
        try {
            val st = w.stream!!.await { items(it).size == 2 }
            val target = items(st).first().session
            val epoch = "D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity"
            mac.catalogOut!!("""{"frame":{"epoch":"$epoch","kind":"session.changed","rev":3,"session":{"id":"${target.id}","name":"${target.name}","primary":"${target.primary}","lifecycle":"live","status":{"state":"blocked"}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")
            // мак занят: проверяем, но молчим
            val end = System.currentTimeMillis() + 3000
            while (mac.awayProbes.get() < 2 && System.currentTimeMillis() < end) Thread.sleep(50)
            assertTrue("мак опрашивали", mac.awayProbes.get() >= 2)
            assertEquals(null, alerts.poll(300, java.util.concurrent.TimeUnit.MILLISECONDS))
            // экран заблокировали — уведомление одно
            mac.awayReply = "agdroid-away 1 0 none"
            val a = alerts.poll(5, java.util.concurrent.TimeUnit.SECONDS)
            assertEquals(target.id, a?.sessionId)
            assertEquals(null, alerts.poll(800, java.util.concurrent.TimeUnit.MILLISECONDS))
            // пока ждёт — она в списке ждущих; на маке ответили — уведомление устарело и снимается
            assertTrue(target.id in generateSequence { settled.poll() }.last())
            mac.catalogOut!!("""{"frame":{"epoch":"$epoch","kind":"session.changed","rev":4,"session":{"id":"${target.id}","name":"${target.name}","primary":"${target.primary}","lifecycle":"live"}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")
            val next = settled.poll(5, java.util.concurrent.TimeUnit.SECONDS)
            assertTrue("ждущие: $next", next != null && target.id !in next)
        } finally { w.stop() }
    }

    // после обрыва список окон приходит раньше каталогов: список мигал пустым, и карточка вопроса закрывалась с начатым ответом
    @Test fun sessionsStayListedWhileAReconnectLoadsThem() {
        val s = stream()
        s.await { it.fresh && items(it).size == 2 }
        mac.windowHeld = true
        mac.closeCatalog!!()
        val st = s.await { it.status == CatalogStream.Status.Live && it.loading }
        assertEquals(2, items(st).size)
        assertTrue("старый каталог не выдаём за свежий", !st.fresh)
        mac.windowHeld = false
        mac.closeCatalog!!()
        assertEquals(2, items(s.await { it.fresh }).size)
    }
}
