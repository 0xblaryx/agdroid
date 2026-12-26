package dev.agdroid.ssh

import dev.agdroid.R
import dev.agdroid.core.CatalogEndpoint
import dev.agdroid.core.CatalogPane
import dev.agdroid.core.PageSource
import dev.agdroid.core.Presentation
import dev.agdroid.core.PresentationPage
import dev.agdroid.core.SessionRow
import dev.agdroid.core.UiText
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.Socket
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Поведение остановки при отказе авторизации/ключа/присутствия и шлюза [PresenceGate]:
 * все проверки синхронизированы ограниченными барьерами без фиксированных sleep.
 */
class AuthStopAndPresenceTest {
    private val macs = mutableListOf<FakeMac>()
    private val streams = mutableListOf<CatalogStream>()
    private val watches = mutableListOf<HostWatch>()

    @After
    fun tearDown() {
        watches.forEach { it.stop() }
        streams.forEach { it.stop() }
        macs.forEach { it.close() }
    }

    private fun newMac() = FakeMac().also { macs += it }

    private fun waitUntil(timeoutMs: Long = 5_000, msg: String = "condition", pred: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (pred()) return
            Thread.sleep(10)
        }
        throw AssertionError("Timeout waiting for: $msg")
    }

    @Test
    fun concurrentHostsAndWatcherShareOnePromptAndCancelLeavesNoLoop() {
        val mac = newMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val gate = PresenceGate(waitMs = 5_000)
        val asked = AtomicInteger()
        val pendingDone = CopyOnWriteArrayList<(Boolean) -> Unit>()
        val firstShown = CountDownLatch(1)
        val secondShown = CountDownLatch(1)
        gate.asker = { done ->
            pendingDone += done
            when (asked.incrementAndGet()) {
                1 -> firstShown.countDown()
                2 -> secondShown.countDown()
            }
            true
        }

        val connectCalls = AtomicInteger()
        val allThreeAtGate = CountDownLatch(3)
        fun guardedConnect(): HostConnection {
            connectCalls.incrementAndGet()
            allThreeAtGate.countDown()
            signWithGate(
                gate = gate,
                onMainThread = false,
                sign = { Unit },
                isInvalidated = { false },
                isAuthFailure = { false },
            )
            return HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
        }

        val parked = CountDownLatch(3)
        val hub = CatalogHub { c -> CatalogStream(c, backoffMs = { 20 }).also { it.onParked = { parked.countDown() } } }
        val s1 = hub.acquire("host-1", ::guardedConnect).also { streams += it }
        val s2 = hub.acquire("host-2", ::guardedConnect).also { streams += it }
        val watchTicksAfterCancel = AtomicReference<CountDownLatch?>(null)
        val watch = HostWatch(
            connect = ::guardedConnect,
            onAlert = {},
            awayEveryMs = 20,
            acquire = { hub.acquire("host-3", ::guardedConnect) },
            release = { hub.release("host-3", it) },
        ).also {
            it.onProbeTick = { watchTicksAfterCancel.get()?.countDown() }
            watches += it
            it.start()
        }

        assertTrue(firstShown.await(5, TimeUnit.SECONDS))
        assertTrue(allThreeAtGate.await(5, TimeUnit.SECONDS))
        assertEquals(1, asked.get())

        // отмена: все три потока паркуются в PRESENCE_NEEDED и не вызывают новых запросов через 5 тиков наблюдателя
        pendingDone[0](false)
        assertTrue("all 3 streams must park", parked.await(5, TimeUnit.SECONDS))
        listOf(s1, s2, watch.stream!!).forEach {
            val st = it.state.value.status as CatalogStream.Status.Refused
            assertEquals(CatalogStream.StopReason.PRESENCE_NEEDED, st.stop)
        }
        val callsAfterCancel = connectCalls.get()
        val ticks = CountDownLatch(5)
        watchTicksAfterCancel.set(ticks)
        assertTrue("5 probe ticks must elapse cleanly", ticks.await(5, TimeUnit.SECONDS))
        assertEquals(1, asked.get())
        assertEquals(callsAfterCancel, connectCalls.get())

        // явный Retry разблокирует gate и спрашивает ровно один раз
        gate.reset()
        s1.retryNow()
        assertTrue(secondShown.await(5, TimeUnit.SECONDS))
        assertEquals(2, asked.get())
        pendingDone[1](true)
        waitUntil(msg = "s1 becomes Live after approval") { s1.state.value.status == CatalogStream.Status.Live }
        assertTrue(gate.fresh())

        hub.release("host-1", s1)
        hub.release("host-2", s2)
    }

    @Test
    fun lateSuccessAfterTimeoutCancelOrInterruptIsIgnored() {
        val clock = 10_000L
        // 1) таймаут
        val timeoutGate = PresenceGate(waitMs = 40, now = { clock })
        val lateTimeoutDone = AtomicReference<((Boolean) -> Unit)?>(null)
        timeoutGate.asker = { done -> lateTimeoutDone.set(done); true }
        assertFalse(timeoutGate.await())
        assertFalse(timeoutGate.fresh())
        lateTimeoutDone.get()!!.invoke(true)
        assertFalse(timeoutGate.fresh())

        // 2) cancel()
        val cancelGate = PresenceGate(waitMs = 5_000, now = { clock })
        val lateCancelDone = AtomicReference<((Boolean) -> Unit)?>(null)
        val shown = CountDownLatch(1)
        cancelGate.asker = { done -> lateCancelDone.set(done); shown.countDown(); true }
        val result = AtomicBoolean(true)
        val t = thread { result.set(cancelGate.await()) }
        assertTrue(shown.await(5, TimeUnit.SECONDS))
        cancelGate.cancel()
        t.join(5_000)
        assertFalse(result.get())
        lateCancelDone.get()!!.invoke(true)
        assertFalse(cancelGate.fresh())

        // 3) прерывание единственного ждущего потока
        val interruptGate = PresenceGate(waitMs = 5_000, now = { clock })
        val lateInterruptDone = AtomicReference<((Boolean) -> Unit)?>(null)
        val shown2 = CountDownLatch(1)
        interruptGate.asker = { done -> lateInterruptDone.set(done); shown2.countDown(); true }
        val res2 = AtomicBoolean(true)
        val t2 = thread { res2.set(interruptGate.await()) }
        assertTrue(shown2.await(5, TimeUnit.SECONDS))
        t2.interrupt()
        t2.join(5_000)
        assertFalse(res2.get())
        lateInterruptDone.get()!!.invoke(true)
        assertFalse(interruptGate.fresh())

        // 4) повторный callback done(true) после done(false)
        val declineGate = PresenceGate(waitMs = 5_000, now = { clock })
        val savedDone = AtomicReference<((Boolean) -> Unit)?>(null)
        declineGate.asker = { done -> savedDone.set(done); done(false); true }
        assertFalse(declineGate.await())
        savedDone.get()!!.invoke(true)
        assertFalse(declineGate.fresh())
    }

    @Test
    fun failedSigningInvalidatesStaleGrantAndBackgroundFailsFastEvenWhileForegroundPromptPending() {
        val gate = PresenceGate(waitMs = 60_000)
        var answer = true
        val prompts = AtomicInteger()
        gate.asker = { done -> prompts.incrementAndGet(); done(answer); true }
        assertTrue(gate.await())
        assertTrue(gate.fresh())

        // Keystore отказал несмотря на fresh(), повтор отклонён -> grantedAt сброшен
        answer = false
        try {
            signWithGate(
                gate = gate,
                onMainThread = false,
                sign = { throw SecurityException("user not authenticated") },
                isInvalidated = { false },
                isAuthFailure = { it is SecurityException },
            )
            fail("expected PresenceNeeded")
        } catch (e: PresenceNeeded) {
            assertFalse(e.invalidated)
            assertFalse(e.refused)
        }
        assertFalse(gate.fresh())
        assertEquals(2, prompts.get())

        // Keystore отказал и после подтверждения -> refused=true, тишина до reset
        gate.reset()
        answer = true
        try {
            signWithGate(
                gate = gate,
                onMainThread = false,
                sign = { throw SecurityException("keystore refused") },
                isInvalidated = { false },
                isAuthFailure = { it is SecurityException },
            )
            fail("expected PresenceNeeded(refused=true)")
        } catch (e: PresenceNeeded) {
            assertTrue(e.refused)
        }
        assertFalse(gate.fresh())
        assertFalse(gate.await())

        // аннулированный ключ -> invalidated=true и fresh=false
        gate.reset()
        assertTrue(gate.await())
        assertTrue(gate.fresh())
        try {
            signWithGate(
                gate = gate,
                onMainThread = false,
                sign = { throw IllegalStateException("key permanently invalidated") },
                isInvalidated = { it is IllegalStateException },
                isAuthFailure = { false },
            )
            fail("expected PresenceNeeded(invalidated=true)")
        } catch (e: PresenceNeeded) {
            assertTrue(e.invalidated)
        }
        assertFalse(gate.fresh())

        // Фоновая подпись при открытом окне биометрии (onPause сбросил asker = null, но foreground ждёт pending):
        // фон обязан немедленно вернуть PresenceNeeded, не зависая на waitMs и не трогая foreground-ожидание!
        val sharedGate = PresenceGate(waitMs = 60_000)
        val fgPromptShown = CountDownLatch(1)
        val fgDone = AtomicReference<((Boolean) -> Unit)?>(null)
        sharedGate.asker = { done -> fgDone.set(done); fgPromptShown.countDown(); true }
        val fgResult = AtomicBoolean(false)
        val fgFinished = CountDownLatch(1)
        val fgThread = thread {
            fgResult.set(sharedGate.await(reuseFresh = true))
            fgFinished.countDown()
        }
        assertTrue(fgPromptShown.await(5, TimeUnit.SECONDS))
        sharedGate.asker = null // как MainActivity.onPause при открытом BiometricPrompt

        val bgStartNs = System.nanoTime()
        try {
            signWithGate(
                gate = sharedGate,
                onMainThread = false,
                sign = { throw SecurityException("device locked") },
                isInvalidated = { false },
                isAuthFailure = { it is SecurityException },
            )
            fail("background signing must fail fast with PresenceNeeded")
        } catch (e: PresenceNeeded) {
            assertFalse(e.invalidated)
            assertFalse(e.refused)
        }
        val bgElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - bgStartNs)
        assertTrue("background signing hung for ${bgElapsedMs}ms", bgElapsedMs < 1_000)
        assertEquals("foreground waiter must still be waiting", 1L, fgFinished.count)

        fgDone.get()!!.invoke(true)
        assertTrue(fgFinished.await(5, TimeUnit.SECONDS))
        fgThread.join(5_000)
        assertTrue(fgResult.get())
        assertTrue(sharedGate.fresh())
    }

    @Test
    fun concurrentSignerFailureOnOldGrantDoesNotInvalidateNewerGrant() {
        val gate = PresenceGate(waitMs = 5_000)
        val prompts = AtomicInteger()
        gate.asker = { done -> prompts.incrementAndGet(); done(true); true }
        assertTrue(gate.await()) // G1
        assertEquals(1, prompts.get())
        val g1 = gate.freshGrant()
        assertTrue(g1 > 0L)

        // Оба подписывающих потока А и Б начинают с G1; А обновляет G1 -> G2, затем Б поздно падает на G1
        val bEnteredSign = CountDownLatch(1)
        val allowBFail = CountDownLatch(1)
        val aSucceeded = CountDownLatch(1)
        val bResult = AtomicReference<String?>(null)
        val bError = AtomicReference<Throwable?>(null)

        val bAttempts = AtomicInteger()
        val bThread = thread {
            try {
                bResult.set(
                    signWithGate(
                        gate = gate,
                        onMainThread = false,
                        sign = {
                            if (bAttempts.incrementAndGet() == 1) {
                                bEnteredSign.countDown()
                                assertTrue(allowBFail.await(5, TimeUnit.SECONDS))
                                throw SecurityException("stale G1")
                            }
                            "signed-B-with-G2"
                        },
                        isInvalidated = { false },
                        isAuthFailure = { it is SecurityException },
                    ),
                )
            } catch (t: Throwable) {
                bError.set(t)
            }
        }
        assertTrue(bEnteredSign.await(5, TimeUnit.SECONDS))

        // Поток А падает на G1, обновляет до G2 (ровно один новый prompt -> prompts == 2) и успешно подписывает
        val aAttempts = AtomicInteger()
        val aRes = signWithGate(
            gate = gate,
            onMainThread = false,
            sign = {
                if (aAttempts.incrementAndGet() == 1) throw SecurityException("stale G1")
                "signed-A-with-G2"
            },
            isInvalidated = { false },
            isAuthFailure = { it is SecurityException },
        )
        assertEquals("signed-A-with-G2", aRes)
        assertEquals(2, prompts.get())
        val g2 = gate.freshGrant()
        assertTrue(g2 > g1)
        aSucceeded.countDown()

        // Теперь Б получает поздний отказ по G1: forget(G1) НЕ должен стирать G2 и не должен спрашивать третий раз!
        allowBFail.countDown()
        bThread.join(5_000)
        assertEquals(null, bError.get())
        assertEquals("signed-B-with-G2", bResult.get())
        assertEquals("G2 must remain fresh and prevent a second prompt", 2, prompts.get())
        assertEquals(g2, gate.freshGrant())
    }

    @Test
    fun catalogHubForgetDetachesActiveEntryAndIgnoresLateReleases() {
        val mac = newMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val wrongKey = ecOpenSsh(ecKeyPair())

        // Сценарий A: два владельца -> HostKeyMismatch -> forget() -> reacquire ДО старых release() -> старые release()
        val oldParkedA = CountDownLatch(1)
        val hubA = CatalogHub { c -> CatalogStream(c, backoffMs = { 20 }).also { it.onParked = { oldParkedA.countDown() } } }
        val oldDialsA = AtomicInteger()
        val oldConnectA = {
            oldDialsA.incrementAndGet()
            HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(wrongKey), HostConnection.Auth.Key(phone))
        }
        val ref1 = hubA.acquire("same-key", oldConnectA).also { streams += it }
        val ref2 = hubA.acquire("same-key", oldConnectA)
        assertTrue(oldParkedA.await(5, TimeUnit.SECONDS))
        assertEquals(CatalogStream.StopReason.HOST_KEY_CHANGED, (ref1.state.value.status as CatalogStream.Status.Refused).stop)

        hubA.forget("same-key")
        val freshDialsA = AtomicInteger()
        val freshA = hubA.acquire("same-key") {
            freshDialsA.incrementAndGet()
            HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
        }.also { streams += it }
        assertNotSame(ref1, freshA)

        // Поздние release() от прежних владельцев не должны закрывать freshA или возвращать отказ
        hubA.release("same-key", ref1)
        hubA.release("same-key", ref2)
        waitUntil(msg = "freshA reaches Live") { freshA.state.value.status == CatalogStream.Status.Live }
        assertEquals(1, freshDialsA.get())
        hubA.release("same-key", freshA)

        // Сценарий B: два владельца -> HostKeyMismatch -> forget() -> старые release() -> reacquire ПОСЛЕ старых release()
        val oldParkedB = CountDownLatch(1)
        val hubB = CatalogHub { c -> CatalogStream(c, backoffMs = { 20 }).also { it.onParked = { oldParkedB.countDown() } } }
        val bRef1 = hubB.acquire("same-key", oldConnectA).also { streams += it }
        val bRef2 = hubB.acquire("same-key", oldConnectA)
        assertTrue(oldParkedB.await(5, TimeUnit.SECONDS))

        hubB.forget("same-key")
        hubB.release("same-key", bRef1)
        hubB.release("same-key", bRef2)

        val freshDialsB = AtomicInteger()
        val freshB = hubB.acquire("same-key") {
            freshDialsB.incrementAndGet()
            HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
        }.also { streams += it }
        waitUntil(msg = "freshB reaches Live without restored refusal") { freshB.state.value.status == CatalogStream.Status.Live }
        assertEquals(1, freshDialsB.get())
        hubB.release("same-key", freshB)
    }

    @Test
    fun zeroAutomaticRedialsAcrossStreamWatchAndHubForKeyRefusedHostKeyMismatchAndPresenceNeeded() {
        val mac = newMac()
        val phone = ecKeyPair()
        val parkedLatch = AtomicReference<CountDownLatch?>(null)
        val hub = CatalogHub { c ->
            CatalogStream(c, backoffMs = { 20 }).also { it.onParked = { parkedLatch.get()?.countDown() } }
        }

        // 1) KeyRefused
        val refusedDials = AtomicInteger()
        val refusedConnect = {
            refusedDials.incrementAndGet()
            HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
        }
        val refusedParked = CountDownLatch(1)
        parkedLatch.set(refusedParked)
        val watchTicks = AtomicReference<CountDownLatch?>(null)
        val refusedWatch = HostWatch(
            connect = refusedConnect,
            onAlert = {},
            awayEveryMs = 20,
            acquire = { hub.acquire("k-refused", refusedConnect) },
            release = { hub.release("k-refused", it) },
        ).also {
            it.onProbeTick = { watchTicks.get()?.countDown() }
            watches += it
            it.start()
        }

        assertTrue(refusedParked.await(5, TimeUnit.SECONDS))
        assertEquals(CatalogStream.StopReason.KEY_REFUSED, (refusedWatch.stream!!.state.value.status as CatalogStream.Status.Refused).stop)
        val ticks1 = CountDownLatch(5)
        watchTicks.set(ticks1)
        assertTrue(ticks1.await(5, TimeUnit.SECONDS))
        assertEquals(1, refusedDials.get())
        assertTrue("OpenSSH auth attempts=${mac.authAttempts.get()}", mac.authAttempts.get() <= 1)

        // release последнего владельца и повторный acquire сохраняют остановку без дозвона
        refusedWatch.stop()
        val reacquiredRefused = hub.acquire("k-refused", refusedConnect).also { streams += it }
        assertEquals(CatalogStream.StopReason.KEY_REFUSED, (reacquiredRefused.state.value.status as CatalogStream.Status.Refused).stop)
        assertEquals(1, refusedDials.get())

        // возврат в приложение (rearmPresence) НЕ будит KEY_REFUSED
        hub.rearmPresence()
        assertEquals(CatalogStream.StopReason.KEY_REFUSED, (reacquiredRefused.state.value.status as CatalogStream.Status.Refused).stop)
        assertEquals(1, refusedDials.get())

        // явный Retry после добавления ключа на мак подключает хост
        mac.allowed += ecOpenSsh(phone)
        reacquiredRefused.retryNow()
        waitUntil(msg = "KEY_REFUSED recovers after explicit retry") {
            reacquiredRefused.state.value.status == CatalogStream.Status.Live
        }
        hub.release("k-refused", reacquiredRefused)

        // 2) HostKeyMismatch
        val mismatchDials = AtomicInteger()
        val wrongPinned = ecOpenSsh(ecKeyPair())
        val authBeforeMismatch = mac.authAttempts.get()
        val mismatchConnect = {
            mismatchDials.incrementAndGet()
            HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(wrongPinned), HostConnection.Auth.Key(phone))
        }
        val mismatchParked = CountDownLatch(1)
        parkedLatch.set(mismatchParked)
        val sMismatch = hub.acquire("k-mismatch", mismatchConnect).also { streams += it }
        assertTrue(mismatchParked.await(5, TimeUnit.SECONDS))
        val st1 = sMismatch.state.value.status as CatalogStream.Status.Refused
        assertEquals(CatalogStream.StopReason.HOST_KEY_CHANGED, st1.stop)
        assertEquals(mac.hostFingerprint, st1.keyChanged)
        assertEquals(1, mismatchDials.get())
        assertEquals(authBeforeMismatch, mac.authAttempts.get())

        hub.release("k-mismatch", sMismatch)
        val reacquiredMismatch = hub.acquire("k-mismatch", mismatchConnect).also { streams += it }
        assertEquals(CatalogStream.StopReason.HOST_KEY_CHANGED, (reacquiredMismatch.state.value.status as CatalogStream.Status.Refused).stop)
        reacquiredMismatch.retryNow()
        hub.rearmPresence()
        assertEquals(1, mismatchDials.get())
        hub.release("k-mismatch", reacquiredMismatch)

        // 3) PresenceNeeded
        val presenceDials = AtomicInteger()
        val failPresence = AtomicBoolean(true)
        val presenceConnect = {
            presenceDials.incrementAndGet()
            if (failPresence.get()) throw PresenceNeeded()
            HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
        }
        val presParked = CountDownLatch(1)
        parkedLatch.set(presParked)
        val sPres = hub.acquire("k-pres", presenceConnect).also { streams += it }
        assertTrue(presParked.await(5, TimeUnit.SECONDS))
        assertEquals(CatalogStream.StopReason.PRESENCE_NEEDED, (sPres.state.value.status as CatalogStream.Status.Refused).stop)
        assertEquals(1, presenceDials.get())

        hub.release("k-pres", sPres)
        val reacquiredPres = hub.acquire("k-pres", presenceConnect).also { streams += it }
        assertEquals(CatalogStream.StopReason.PRESENCE_NEEDED, (reacquiredPres.state.value.status as CatalogStream.Status.Refused).stop)
        assertEquals(1, presenceDials.get())

        failPresence.set(false)
        hub.rearmPresence()
        waitUntil(msg = "PRESENCE_NEEDED wakes on genuine return") {
            reacquiredPres.state.value.status == CatalogStream.Status.Live
        }
        assertEquals(2, presenceDials.get())
        hub.release("k-pres", reacquiredPres)
    }

    @Test
    fun liveRefreshAndInFlightRefreshNeverAuthorizeAutomaticRedialAfterLaterRefusal() {
        // A) Live Refresh -> восстанавливается Live -> затем внешний stopWith(KEY_REFUSED) от away probe ->
        //    паркуется без автоматического редиала!
        val mac = newMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val dialsA = AtomicInteger()
        val parkedA = CountDownLatch(1)
        val sA = CatalogStream(
            connect = {
                dialsA.incrementAndGet()
                HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
            },
            backoffMs = { 20 },
        ).also {
            it.onParked = { parkedA.countDown() }
            streams += it
            it.start()
        }
        waitUntil(msg = "sA live initially") { sA.state.value.status == CatalogStream.Status.Live && sA.state.value.fresh }
        assertEquals(1, dialsA.get())

        // Live Refresh заменяет попытку (dial #2)
        sA.retryNow()
        waitUntil(msg = "sA live after refresh") { dialsA.get() == 2 && sA.state.value.status == CatalogStream.Status.Live && sA.state.value.fresh }

        // Последующий отказ от пробы должен припарковать поток без третьего дозвона
        sA.stopWith(CatalogStream.Status.Refused(UiText.of(R.string.key_refused), stop = CatalogStream.StopReason.KEY_REFUSED))
        assertTrue("sA must park after probe refusal", parkedA.await(5, TimeUnit.SECONDS))
        assertEquals("live refresh must not authorize redial after later refusal", 2, dialsA.get())

        // B) Refresh во время in-flight dial -> первый dial падает KeyRefused -> явный Refresh делает 2-й dial ->
        //    2-й dial тоже падает KeyRefused -> паркуется навсегда (ровно 2 дозвона, 0 третьих!)
        val dialsB = AtomicInteger()
        val firstDialEntered = CountDownLatch(1)
        val allowFirstDialFinish = CountDownLatch(1)
        val parkedB = CountDownLatch(1)
        val sB = CatalogStream(
            connect = {
                val n = dialsB.incrementAndGet()
                if (n == 1) {
                    firstDialEntered.countDown()
                    assertTrue(allowFirstDialFinish.await(5, TimeUnit.SECONDS))
                }
                throw KeyRefused()
            },
            backoffMs = { 20 },
        ).also {
            it.onParked = { parkedB.countDown() }
            streams += it
            it.start()
        }
        assertTrue(firstDialEntered.await(5, TimeUnit.SECONDS))
        sB.retryNow() // Refresh пока первый connect() ещё в полёте
        allowFirstDialFinish.countDown()
        assertTrue("sB must park after refreshed dial also gets KeyRefused", parkedB.await(5, TimeUnit.SECONDS))
        assertEquals(CatalogStream.StopReason.KEY_REFUSED, (sB.state.value.status as CatalogStream.Status.Refused).stop)
        assertEquals("must dial initial + explicit refresh only, never a third automatic redial", 2, dialsB.get())

        // C) Принудительная гонка: Retry приходит СТРОГО ПОСЛЕ публикации Status.Refused, но ДО входа в pauseStopped()
        val dialsC = AtomicInteger()
        val atPrePark = CountDownLatch(1)
        val allowPark = CountDownLatch(1)
        val secondDialReached = CountDownLatch(1)
        val parkedC = CountDownLatch(1)
        val sC = CatalogStream(
            connect = {
                val n = dialsC.incrementAndGet()
                if (n == 2) secondDialReached.countDown()
                throw KeyRefused()
            },
            backoffMs = { 20 },
        ).also {
            it.onBeforePark = {
                if (dialsC.get() == 1) {
                    atPrePark.countDown()
                    assertTrue(allowPark.await(5, TimeUnit.SECONDS))
                }
            }
            it.onParked = { parkedC.countDown() }
            streams += it
            it.start()
        }
        assertTrue("worker reached exact pre-park window", atPrePark.await(5, TimeUnit.SECONDS))
        assertTrue(sC.state.value.status is CatalogStream.Status.Refused)
        sC.retryNow() // Retry между публикацией Refused и wake.wait()
        allowPark.countDown()
        assertTrue("pre-park Retry must not be lost", secondDialReached.await(5, TimeUnit.SECONDS))
        assertTrue("after second refusal without another retry, worker parks", parkedC.await(5, TimeUnit.SECONDS))
        assertEquals(2, dialsC.get())
    }

    @Test
    fun hostWatchAwayProbeStopsOnKeyRefusedPresenceNeededAndHostKeyMismatch() {
        fun verifyProbeStopsOn(error: () -> Exception, expectedStop: CatalogStream.StopReason) {
            val mac = newMac()
            val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
            val probeDials = AtomicInteger()
            val streamParked = CountDownLatch(1)
            val stream = CatalogStream(
                connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
                backoffMs = { 20 },
            ).also {
                it.onParked = { streamParked.countDown() }
                streams += it
                it.start()
            }

            val postStopTicks = AtomicReference<CountDownLatch?>(null)
            val watch = HostWatch(
                connect = { probeDials.incrementAndGet(); throw error() },
                onAlert = {},
                awayEveryMs = 20,
                acquire = { stream },
                release = { it.stop() },
            ).also {
                it.onProbeTick = { postStopTicks.get()?.countDown() }
                watches += it
                it.start()
            }

            waitUntil(msg = "stream live before blocked delta") {
                stream.state.value.status == CatalogStream.Status.Live && stream.state.value.rows.isNotEmpty()
            }
            val item = stream.state.value.rows.filterIsInstance<SessionRow.Item>().first().session
            val epoch = "D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity"
            mac.catalogOut!!("""{"frame":{"epoch":"$epoch","kind":"session.changed","rev":3,"session":{"id":"${item.id}","name":"${item.name}","primary":"${item.primary}","lifecycle":"live","status":{"state":"blocked"}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")

            assertTrue("stream must park on $expectedStop", streamParked.await(5, TimeUnit.SECONDS))
            val st = stream.state.value.status as CatalogStream.Status.Refused
            assertEquals(expectedStop, st.stop)
            val ticks = CountDownLatch(5)
            postStopTicks.set(ticks)
            assertTrue("5 probe ticks must pass with zero extra dials", ticks.await(5, TimeUnit.SECONDS))
            assertEquals("away probe must stop after first $expectedStop", 1, probeDials.get())
            watch.stop()
        }

        verifyProbeStopsOn({ KeyRefused() }, CatalogStream.StopReason.KEY_REFUSED)
        verifyProbeStopsOn({ PresenceNeeded() }, CatalogStream.StopReason.PRESENCE_NEEDED)
        verifyProbeStopsOn({ HostKeyMismatch(UiText.of(R.string.host_key_mismatch, "SHA256:bad"), "SHA256:bad") }, CatalogStream.StopReason.HOST_KEY_CHANGED)
    }

    @Test
    fun hostWatchStopReturnsPromptlyWhileVersionHeldAndNeverRedialsOrAlerts() {
        fun runHeldVersionScenario(stopWatch: Boolean) {
            val mac = newMac()
            val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
            val probeDials = AtomicInteger()
            val holdVersion = AtomicBoolean(false)
            val versionEntered = CountDownLatch(1)
            val releaseVersion = CountDownLatch(1)
            mac.beforeVersion = {
                if (holdVersion.get()) {
                    versionEntered.countDown()
                    releaseVersion.await(5, TimeUnit.SECONDS)
                }
            }
            val alerts = LinkedBlockingQueue<dev.agdroid.core.AlertRules.Alert>()
            val stream = CatalogStream(
                connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
                backoffMs = { 20 },
            ).also { streams += it; it.start() }

            val watch = HostWatch(
                connect = {
                    probeDials.incrementAndGet()
                    HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
                },
                onAlert = { alerts += it },
                awayEveryMs = 20,
                acquire = { stream },
                release = { it.stop() },
            ).also { watches += it; it.start() }

            waitUntil(msg = "live catalog before blocked session") {
                stream.state.value.status == CatalogStream.Status.Live && stream.state.value.rows.isNotEmpty()
            }
            val item = stream.state.value.rows.filterIsInstance<SessionRow.Item>().first().session
            val epoch = "D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity"
            mac.catalogOut!!("""{"frame":{"epoch":"$epoch","kind":"session.changed","rev":3,"session":{"id":"${item.id}","name":"${item.name}","primary":"${item.primary}","lifecycle":"live","status":{"state":"blocked"}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")

            // Ждём первый away-опрос (установит probeConn), затем на втором тике удерживаем version --json внутри isAlive()
            waitUntil(msg = "first away probe establishes probeConn") { mac.awayProbes.get() >= 1 }
            mac.awayReply = "agdroid-away 1 0 none" // если бы старый опрос продолжился, пришло бы ложное уведомление
            holdVersion.set(true)
            assertTrue("isAlive() entered version --json", versionEntered.await(5, TimeUnit.SECONDS))
            val dialsBeforeAction = probeDials.get()

            val postTicks = AtomicReference<CountDownLatch?>(null)
            watch.onProbeTick = { postTicks.get()?.countDown() }

            if (stopWatch) {
                val startNs = System.nanoTime()
                watch.stop()
                val stopMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
                assertTrue("HostWatch.stop() must return promptly without blocking behind isAlive() (took ${stopMs}ms)", stopMs < 500)
                releaseVersion.countDown()
            } else {
                val parked = CountDownLatch(1)
                stream.onParked = { parked.countDown() }
                stream.stopWith(CatalogStream.Status.Refused(UiText.of(R.string.key_refused), stop = CatalogStream.StopReason.KEY_REFUSED))
                assertTrue(parked.await(5, TimeUnit.SECONDS))
                releaseVersion.countDown()
                val ticks = CountDownLatch(4)
                postTicks.set(ticks)
                assertTrue(ticks.await(5, TimeUnit.SECONDS))
            }

            assertEquals("no new dial after stop/refusal during held isAlive", dialsBeforeAction, probeDials.get())
            assertTrue("no stale alerts emitted after stop/refusal", alerts.isEmpty())
            watch.stop()
        }

        runHeldVersionScenario(stopWatch = true)
        runHeldVersionScenario(stopWatch = false)
    }

    @Test
    fun distinguishesNeverReachedUnreachableFromLostLiveReconnecting() {
        val mac = newMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val allowConnect = AtomicBoolean(false)
        val stream = CatalogStream(
            connect = {
                if (!allowConnect.get()) throw IOException("connection refused")
                HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
            },
            backoffMs = { 40 },
        ).also { streams += it; it.start() }

        waitUntil(msg = "unreachable before first connect") {
            val st = stream.state.value.status
            st is CatalogStream.Status.Retrying && !st.reconnecting
        }

        allowConnect.set(true)
        stream.retryNow()
        waitUntil(msg = "becomes Live") { stream.state.value.status == CatalogStream.Status.Live }

        allowConnect.set(false)
        mac.closeCatalog!!()
        waitUntil(msg = "reconnecting after live drop") {
            val st = stream.state.value.status
            st is CatalogStream.Status.Retrying && st.reconnecting
        }
    }

    @Test
    fun paneControllerAuthFailureFencesSleepingRetryRoleReportAndGrid() {
        val pane = CatalogPane("P1", "agterm-1", CatalogEndpoint("/zmx", "/tmp"))

        // A) Поток attach спит в длинном backoff, пока renewPresence() получает KeyRefused ->
        //    должен сразу стать Failed, разбудить/оборвать сон retry без нового дозвона и игнорировать поздний role report
        val exits = CountDownLatch(1)
        val dialsA = AtomicInteger()
        val backoffEntered = CountDownLatch(1)
        val retryController = PaneController(
            connect = {
                val n = dialsA.incrementAndGet()
                when {
                    n <= 2 -> throw IOException("transient offline")
                    n == 3 -> {
                        assertTrue(backoffEntered.await(5, TimeUnit.SECONDS))
                        throw KeyRefused()
                    }
                    else -> throw AssertionError("unexpected dial #$n after auth stop")
                }
            },
            pane = pane,
            agent = false,
            presenceEveryMs = 20,
            backoffMs = {
                backoffEntered.countDown()
                5_000L
            },
        )
        retryController.start(80, 24, object : com.termux.terminal.RemotePty.Sink {
            override fun onBytes(data: ByteArray, count: Int) {}
            override fun onExit(code: Int) { exits.countDown() }
        })
        try {
            assertTrue("attach entered Reconnecting backoff", backoffEntered.await(5, TimeUnit.SECONDS))
            waitUntil(msg = "refused renewal transitions PaneController to Failed") {
                retryController.state.value is PaneController.Phase.Failed
            }
            assertEquals("retryable KeyRefused keeps TerminalSession open for Retry", 1L, exits.count)
            assertEquals(
                CatalogStream.StopReason.KEY_REFUSED,
                (retryController.state.value as PaneController.Phase.Failed).stop,
            )
            assertEquals(3, dialsA.get())
            // Поздний отчёт о роли не должен перезаписывать Failed
            retryController.onRoleReport("0000:leader:1")
            assertTrue(retryController.state.value is PaneController.Phase.Failed)
        } finally {
            retryController.close()
        }

        // B) Отказ авторизации во время grid() (Keep Host Size): обязан стать Failed, а не SizeUnread, без новых дозвонов
        val gridDials = AtomicInteger()
        val gridExit = CountDownLatch(1)
        val gridController = PaneController(
            connect = {
                val n = gridDials.incrementAndGet()
                if (n == 1) throw IOException("initial presence transient") // renewPresence не блокирует attach
                throw KeyRefused() // grid() получает KeyRefused!
            },
            pane = pane,
            agent = false,
            presenceEveryMs = 5_000,
            backoffMs = { 20 },
            keepHostSize = { true },
        )
        gridController.start(80, 24, object : com.termux.terminal.RemotePty.Sink {
            override fun onBytes(data: ByteArray, count: Int) {}
            override fun onExit(code: Int) { gridExit.countDown() }
        })
        try {
            waitUntil(msg = "grid auth failure transitions to Failed, not SizeUnread") {
                gridController.state.value is PaneController.Phase.Failed
            }
            assertEquals("retryable grid KeyRefused keeps TerminalSession open", 1L, gridExit.count)
            assertEquals(2, gridDials.get())
        } finally {
            gridController.close()
        }

        // C) HostKeyMismatch — терминальная остановка: закрывает TerminalSession (sink.onExit) и не допускает retryAuth
        val mismatchExit = CountDownLatch(1)
        val mismatchDials = AtomicInteger()
        val mismatchController = PaneController(
            connect = { mismatchDials.incrementAndGet(); throw HostKeyMismatch(UiText.raw("mismatch"), "SHA256:got") },
            pane = pane,
            agent = false,
            presenceEveryMs = 5_000,
            backoffMs = { 20 },
        )
        mismatchController.start(80, 24, object : com.termux.terminal.RemotePty.Sink {
            override fun onBytes(data: ByteArray, count: Int) {}
            override fun onExit(code: Int) { mismatchExit.countDown() }
        })
        try {
            waitUntil(msg = "HostKeyMismatch reaches Failed") {
                val st = mismatchController.state.value
                st is PaneController.Phase.Failed && st.stop == CatalogStream.StopReason.HOST_KEY_CHANGED
            }
            assertTrue("HostKeyMismatch closes TerminalSession via sink.onExit", mismatchExit.await(5, TimeUnit.SECONDS))
            mismatchController.retryAuth()
            assertEquals(1, mismatchDials.get())
        } finally {
            mismatchController.close()
        }
    }

    @Test
    fun pageLinkPresentStreamAndForwardedPagesLatchAuthFailure() {
        // 1) PageLink: останавливается на первом KeyRefused, не зовёт retry
        val pageDials = AtomicInteger()
        val page = PageLink({ pageDials.incrementAndGet(); throw KeyRefused() }, "S1", retryBaseMs = 20)
        page.start()
        try {
            waitUntil(msg = "PageLink failed on KeyRefused") { page.state.value is PageLink.Phase.Failed }
            assertEquals(1, pageDials.get())
        } finally {
            page.close()
        }

        // 2) PresentStream: останавливается на HostKeyMismatch без повторов
        val presentDials = AtomicInteger()
        val presentBackoffCalled = AtomicBoolean(false)
        val present = PresentStream(
            connect = { presentDials.incrementAndGet(); throw HostKeyMismatch(UiText.raw("changed"), "SHA256:x") },
            session = "S1",
            pane = "P1",
            backoffMs = { presentBackoffCalled.set(true); 20 },
        )
        present.start()
        try {
            waitUntil(msg = "PresentStream ended on HostKeyMismatch") { present.link.value == PresentStream.Link.ENDED }
            assertEquals(1, presentDials.get())
            assertFalse(presentBackoffCalled.get())
        } finally {
            present.close()
        }

        // 3) PanePages: проброшенные страницы (предложенная и открытая ссылкой) защёлкивают waitsForUser на общем транспорте:
        //    два сокета подряд -> ровно 1 попытка connect()!
        fun verifyTwoSocketsDialOnce(useLink: Boolean, error: () -> Exception) {
            val dials = AtomicInteger()
            val pages = PanePages(connect = { dials.incrementAndGet(); throw error() }, send = {})
            try {
                if (useLink) {
                    assertTrue(pages.openLink("http://127.0.0.1:18080/app"))
                } else {
                    val pageId = "6AC1F12D-6865-4A48-9E7D-51A055FFBBC1"
                    val pg = PresentationPage(
                        page = pageId,
                        token = "",
                        identity = "dev",
                        source = PageSource.Forwarded("http://127.0.0.1:18080/app"),
                        javascript = true,
                        navigation = true,
                        browse = false,
                        persistent = false,
                    )
                    pages.request(Presentation.Frame.PageRequest(0, 0, pageId, 1, null, pg), leading = true, pane = "P1")
                }
                val forward = pages.shown.value.single().forward!!
                val port = URI(forward.url).port
                repeat(2) {
                    Socket("127.0.0.1", port).use { s ->
                        s.soTimeout = 3_000
                        // PhoneForward закрывает сокет сразу после отказа входа
                        runCatching { s.getInputStream().read() }
                    }
                }
                assertEquals("two forwarded sockets must dial only once after auth refusal", 1, dials.get())
            } finally {
                pages.close()
            }
        }

        verifyTwoSocketsDialOnce(useLink = false) { KeyRefused() }
        verifyTwoSocketsDialOnce(useLink = true) { PresenceNeeded() }

        // 4) PanePages: явный resetAuthForRetry() (Reload) и openLink снимают защёлку KeyRefused/PresenceNeeded,
        //    но HostKeyMismatch остаётся защёлкнутым навсегда!
        run {
            val dials = AtomicInteger()
            val pages = PanePages(connect = { dials.incrementAndGet(); throw KeyRefused() }, send = {})
            try {
                assertTrue(pages.openLink("http://127.0.0.1:18080/a"))
                val port1 = URI(pages.shown.value.single().forward!!.url).port
                repeat(2) { Socket("127.0.0.1", port1).use { s -> s.soTimeout = 3_000; runCatching { s.getInputStream().read() } } }
                assertEquals(1, dials.get())
                // Явный Reload разрешает следующую попытку
                pages.resetAuthForRetry()
                Socket("127.0.0.1", port1).use { s -> s.soTimeout = 3_000; runCatching { s.getInputStream().read() } }
                assertEquals(2, dials.get())
                // Открытие новой ссылки тоже разрешает попытку
                assertTrue(pages.openLink("http://127.0.0.1:18080/b"))
                val port2 = URI(pages.shown.value.single().forward!!.url).port
                Socket("127.0.0.1", port2).use { s -> s.soTimeout = 3_000; runCatching { s.getInputStream().read() } }
                assertEquals(3, dials.get())
            } finally {
                pages.close()
            }
        }
        run {
            val dials = AtomicInteger()
            val pages = PanePages(connect = { dials.incrementAndGet(); throw HostKeyMismatch(UiText.raw("changed"), "SHA256:bad") }, send = {})
            try {
                assertTrue(pages.openLink("http://127.0.0.1:18080/a"))
                val port1 = URI(pages.shown.value.single().forward!!.url).port
                Socket("127.0.0.1", port1).use { s -> s.soTimeout = 3_000; runCatching { s.getInputStream().read() } }
                assertEquals(1, dials.get())
                pages.resetAuthForRetry()
                assertFalse("openLink must reject and bind nothing after HostKeyMismatch", pages.openLink("http://127.0.0.1:18080/b"))
                assertEquals("HostKeyMismatch must stay latched even across reload/openLink", 1, dials.get())
            } finally {
                pages.close()
            }
        }
    }

    @Test
    fun heldCatalogOpenDoesNotBlockRefreshReleaseOrForget() {
        // A) Удерживаем реальный SSH channel OPEN для `catalog subscribe` (2-й openSession после `version --json`):
        //    Refresh обязан вернуться немедленно (< 500мс), старый воркер обязан завершиться через разрыв сокета
        //    ДО отпускания OPEN сервером, поздний EXEC на старом соединении не запускается, а замена становится Live!
        val mac = newMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val openCount = AtomicInteger()
        val heldEntered = CountDownLatch(1)
        val releaseHeld = CountDownLatch(1)
        mac.beforeSessionOpen = {
            if (openCount.incrementAndGet() == 2) {
                heldEntered.countDown()
                releaseHeld.await(10, TimeUnit.SECONDS)
            }
        }
        val dials = AtomicInteger()
        val worker1Exited = CountDownLatch(1)
        val stream = CatalogStream(
            connect = {
                dials.incrementAndGet()
                HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
            },
            backoffMs = { 20 },
        ).also {
            it.onWorkerExit = { gen -> if (gen == 1L) worker1Exited.countDown() }
            streams += it
            it.start()
        }

        try {
            assertTrue("catalog subscribe entered held SSH OPEN", heldEntered.await(5, TimeUnit.SECONDS))
            val t0 = System.nanoTime()
            stream.retryNow()
            val refreshMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
            assertTrue("retryNow() blocked on held OPEN (${refreshMs}ms)", refreshMs < 500)

            // Старый воркер обязан завершиться БЕЗ отпускания held OPEN со стороны сервера!
            assertTrue("old worker must retire via socket abort without server releasing OPEN", worker1Exited.await(5, TimeUnit.SECONDS))
            // Замена обязана стать Live, ПОКА старый OPEN ещё удерживается!
            waitUntil(msg = "replacement stream becomes Live while first OPEN is still held") {
                stream.state.value.status == CatalogStream.Status.Live && stream.state.value.fresh
            }
            assertEquals(2, dials.get())
            assertEquals("held OPEN must not execute a stale catalog subscribe", 1, mac.subscribes.get())
        } finally {
            releaseHeld.countDown()
        }

        // B) Удерживаем OPEN на потоке в CatalogHub -> forget() и last-ref release() возвращаются немедленно и завершают воркер без отпускания OPEN
        for (useForget in listOf(true, false)) {
            val mac2 = newMac()
            val phone2 = ecKeyPair().also { mac2.allowed += ecOpenSsh(it) }
            val count2 = AtomicInteger()
            val held2 = CountDownLatch(1)
            val release2 = CountDownLatch(1)
            mac2.beforeSessionOpen = {
                if (count2.incrementAndGet() == 2) {
                    held2.countDown()
                    release2.await(10, TimeUnit.SECONDS)
                }
            }
            val exited2 = CountDownLatch(1)
            val hub = CatalogHub { c -> CatalogStream(c, backoffMs = { 20 }).also { it.onWorkerExit = { _ -> exited2.countDown() } } }
            val s = hub.acquire("held-key") {
                HostConnection.open("127.0.0.1", mac2.port, "me", HostCheck.Pinned(mac2.hostKeyLine), HostConnection.Auth.Key(phone2))
            }.also { streams += it }
            try {
                assertTrue(held2.await(5, TimeUnit.SECONDS))
                val startNs = System.nanoTime()
                if (useForget) hub.forget("held-key") else hub.release("held-key", s)
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
                assertTrue("hub ${if (useForget) "forget" else "release"} blocked on held OPEN (${elapsedMs}ms)", elapsedMs < 500)
                assertTrue("retired worker must exit without server releasing OPEN", exited2.await(5, TimeUnit.SECONDS))
                assertEquals(0, mac2.subscribes.get())
            } finally {
                release2.countDown()
            }
        }
    }

    @Test
    fun externalRefusalNeverConsumesNewerRetryAndLateLiveFrameCannotOverwriteMismatch() {
        // A) Retry приходит прямо на границе между публикацией externalStop и парковкой:
        //    старый отказ не должен «съесть» новый Retry, поток немедленно переподключается в Live!
        val mac = newMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val dials = AtomicInteger()
        val atPrePark = CountDownLatch(1)
        val allowPark = CountDownLatch(1)
        val s = CatalogStream(
            connect = {
                dials.incrementAndGet()
                HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
            },
            backoffMs = { 20 },
        ).also {
            it.onBeforePark = {
                atPrePark.countDown()
                assertTrue(allowPark.await(5, TimeUnit.SECONDS))
            }
            streams += it
            it.start()
        }
        waitUntil(msg = "live before external refusal") { s.state.value.status == CatalogStream.Status.Live }
        s.stopWith(CatalogStream.Status.Refused(UiText.of(R.string.key_refused), stop = CatalogStream.StopReason.KEY_REFUSED))
        assertTrue(atPrePark.await(5, TimeUnit.SECONDS))
        s.retryNow() // новый Retry поверх публикации externalStop
        allowPark.countDown()
        waitUntil(msg = "recovers to Live after Retry crosses externalStop") {
            dials.get() >= 2 && s.state.value.status == CatalogStream.Status.Live
        }

        // B) Поздний Live-кадр, собранный ДО прихода HOST_KEY_CHANGED, не может перезаписать mismatch!
        val mac2 = newMac()
        val phone2 = ecKeyPair().also { mac2.allowed += ecOpenSsh(it) }
        val beforePublish = CountDownLatch(1)
        val releasePublish = CountDownLatch(1)
        val parked = CountDownLatch(1)
        val s2 = CatalogStream(
            connect = { HostConnection.open("127.0.0.1", mac2.port, "me", HostCheck.Pinned(mac2.hostKeyLine), HostConnection.Auth.Key(phone2)) },
            backoffMs = { 20 },
        ).also {
            val armed = AtomicBoolean(true)
            it.onBeforePublishLive = {
                if (armed.compareAndSet(true, false)) {
                    beforePublish.countDown()
                    assertTrue(releasePublish.await(5, TimeUnit.SECONDS))
                }
            }
            it.onParked = { parked.countDown() }
            streams += it
            it.start()
        }
        assertTrue("worker built Live snapshot and paused before atomic publish", beforePublish.await(5, TimeUnit.SECONDS))
        s2.stopWith(
            CatalogStream.Status.Refused(
                UiText.of(R.string.host_key_mismatch, "SHA256:evil"),
                keyChanged = "SHA256:evil",
                stop = CatalogStream.StopReason.HOST_KEY_CHANGED,
            ),
        )
        releasePublish.countDown()
        assertTrue(parked.await(5, TimeUnit.SECONDS))
        val st = s2.state.value.status as CatalogStream.Status.Refused
        assertEquals(CatalogStream.StopReason.HOST_KEY_CHANGED, st.stop)
        assertEquals("SHA256:evil", st.keyChanged)
    }

    @Test
    fun staleAwayProbeAfterCatalogRefreshNeverStopsHealthyReplacementOrPublishesStaleAlert() {
        // A) Удержанный логин пробы на каталоге A -> Refresh поднимает здоровый каталог B ->
        //    проба A завершается KeyRefused / PresenceNeeded -> каталог B остаётся Live!
        for (staleError in listOf<() -> Exception>({ KeyRefused() }, { PresenceNeeded() })) {
            val mac = newMac()
            val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
            val probeEntered = CountDownLatch(1)
            val releaseProbe = CountDownLatch(1)
            val probeCalls = AtomicInteger()
            val stream = CatalogStream(
                connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
                backoffMs = { 20 },
            ).also { streams += it; it.start() }

            val watch = HostWatch(
                connect = {
                    val n = probeCalls.incrementAndGet()
                    if (n == 1) {
                        probeEntered.countDown()
                        assertTrue(releaseProbe.await(5, TimeUnit.SECONDS))
                        throw staleError()
                    }
                    HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
                },
                onAlert = {},
                awayEveryMs = 20,
                acquire = { stream },
                release = { it.stop() },
            ).also { watches += it; it.start() }

            waitUntil(msg = "catalog A live") { stream.state.value.status == CatalogStream.Status.Live && stream.state.value.rows.isNotEmpty() }
            val item = stream.state.value.rows.filterIsInstance<SessionRow.Item>().first().session
            val epoch = "D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity"
            mac.catalogOut!!("""{"frame":{"epoch":"$epoch","kind":"session.changed","rev":3,"session":{"id":"${item.id}","name":"${item.name}","primary":"${item.primary}","lifecycle":"live","status":{"state":"blocked"}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")

            assertTrue("away probe on catalog A started", probeEntered.await(5, TimeUnit.SECONDS))
            val idA = stream.state.value.attemptId
            assertTrue(idA > 0L)

            // Refresh поднимает здоровый каталог B (уникальный attemptId > idA)
            stream.retryNow()
            waitUntil(msg = "catalog B live with new attemptId") {
                stream.state.value.attemptId > idA && stream.state.value.status == CatalogStream.Status.Live && stream.state.value.fresh
            }

            // Теперь проба от A падает отказом авторизации: каталог B НЕ должен остановиться!
            val bTicks = CountDownLatch(3)
            watch.onProbeTick = { bTicks.countDown() }
            releaseProbe.countDown()
            assertTrue(bTicks.await(5, TimeUnit.SECONDS))
            assertEquals("healthy replacement catalog B must stay Live", CatalogStream.Status.Live, stream.state.value.status)
            watch.stop()
        }

        // B) Реальный away=1 от пробы каталога A после замены на здоровый каталог B (с собственной blocked-сессией и away=0):
        //    старый away=1 от A НЕ вызывает уведомление на B, а собственный away=1 от B — вызывает!
        val mac = newMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val awayAEntered = CountDownLatch(1)
        val releaseAwayA = CountDownLatch(1)
        val bFalseProbeSeen = CountDownLatch(1)
        val allowBTrueProbe = AtomicBoolean(false)
        val awayCall = AtomicInteger()
        mac.awayHandler = {
            when (awayCall.incrementAndGet()) {
                1 -> {
                    // Проба каталога A фиксирует away=1 ДО удержания и возвращает именно away=1 после отпускания!
                    awayAEntered.countDown()
                    assertTrue(releaseAwayA.await(5, TimeUnit.SECONDS))
                    "agdroid-away 1 0 none"
                }
                else -> {
                    if (allowBTrueProbe.get()) {
                        "agdroid-away 1 0 none"
                    } else {
                        bFalseProbeSeen.countDown()
                        "agdroid-away 0 3 none"
                    }
                }
            }
        }
        val alerts = LinkedBlockingQueue<dev.agdroid.core.AlertRules.Alert>()
        val stream = CatalogStream(
            connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
            backoffMs = { 20 },
        ).also { streams += it; it.start() }

        val watch = HostWatch(
            connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
            onAlert = { alerts += it },
            awayEveryMs = 20,
            acquire = { stream },
            release = { it.stop() },
        ).also { watches += it; it.start() }

        waitUntil(msg = "catalog A live") { stream.state.value.status == CatalogStream.Status.Live && stream.state.value.rows.isNotEmpty() }
        val item = stream.state.value.rows.filterIsInstance<SessionRow.Item>().first().session
        val epoch = "D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity"
        val blockedDelta = """{"frame":{"epoch":"$epoch","kind":"session.changed","rev":3,"session":{"id":"${item.id}","name":"${item.name}","primary":"${item.primary}","lifecycle":"live","status":{"state":"blocked"}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}"""
        mac.catalogOut!!(blockedDelta)

        assertTrue("away command on catalog A started", awayAEntered.await(5, TimeUnit.SECONDS))
        val idA = stream.state.value.attemptId
        stream.retryNow()
        waitUntil(msg = "catalog B live") {
            stream.state.value.attemptId > idA && stream.state.value.status == CatalogStream.Status.Live && stream.state.value.fresh
        }
        // На каталоге B тоже есть blocked-сессия, но его собственный опрос возвращает away=0
        mac.catalogOut!!(blockedDelta)
        assertTrue("catalog B ran its own false probe", bFalseProbeSeen.await(5, TimeUnit.SECONDS))

        // Отпускаем старый away=1 от каталога A: уведомлений быть не должно!
        val ticksOnB = CountDownLatch(3)
        watch.onProbeTick = { ticksOnB.countDown() }
        releaseAwayA.countDown()
        assertTrue(ticksOnB.await(5, TimeUnit.SECONDS))
        assertTrue("late away=1 from catalog A must not emit alert on catalog B", alerts.isEmpty())

        // Теперь собственный опрос каталога B возвращает away=1 -> уведомление приходит!
        allowBTrueProbe.set(true)
        val alert = alerts.poll(5, TimeUnit.SECONDS)
        assertEquals("current catalog B's own away=1 must still alert", item.id, alert?.sessionId)
        watch.stop()
    }

    @Test
    fun attemptIdsStayMonotonicAcrossParkedRetryLiveRefreshAndOrdinaryReconnect() {
        val mac = newMac()
        val phone = ecKeyPair()
        val failFirst = AtomicBoolean(true)
        val parked = CountDownLatch(1)
        val stream = CatalogStream(
            connect = {
                if (failFirst.get()) throw KeyRefused()
                HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
            },
            backoffMs = { 20 },
        ).also {
            it.onParked = { parked.countDown() }
            streams += it
            it.start()
        }

        // 1) Parked Retry (attempt 1 refused -> attempt 2 Live)
        assertTrue(parked.await(5, TimeUnit.SECONDS))
        failFirst.set(false)
        mac.allowed += ecOpenSsh(phone)
        stream.retryNow()
        waitUntil(msg = "live after parked retry") {
            stream.state.value.status == CatalogStream.Status.Live && stream.state.value.fresh && !stream.state.value.loading
        }
        val idAfterParkedRetry = stream.state.value.attemptId

        // 2) Live Refresh (attempt 3 Live — строго больше idAfterParkedRetry, никогда не повторяет 2!)
        val probeHold = CountDownLatch(1)
        val probeStarted = CountDownLatch(1)
        val probeCalls = AtomicInteger()
        val settledCount = AtomicInteger()
        val watch = HostWatch(
            connect = {
                if (probeCalls.incrementAndGet() == 1) {
                    probeStarted.countDown()
                    assertTrue(probeHold.await(5, TimeUnit.SECONDS))
                    throw KeyRefused()
                }
                HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
            },
            onAlert = {},
            awayEveryMs = 20,
            acquire = { stream },
            release = {},
            onSettled = { settledCount.incrementAndGet() },
        ).also { watches += it; it.start() }

        val item = stream.state.value.rows.filterIsInstance<SessionRow.Item>().first().session
        val epoch = "D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity"
        val blockedDelta = """{"frame":{"epoch":"$epoch","kind":"session.changed","rev":3,"session":{"id":"${item.id}","name":"${item.name}","primary":"${item.primary}","lifecycle":"live","status":{"state":"blocked"}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}"""
        mac.catalogOut!!(blockedDelta)
        assertTrue(probeStarted.await(5, TimeUnit.SECONDS))

        stream.retryNow()
        waitUntil(msg = "live after live refresh") {
            stream.state.value.status == CatalogStream.Status.Live &&
                stream.state.value.fresh &&
                !stream.state.value.loading &&
                stream.state.value.attemptId > idAfterParkedRetry
        }
        val idAfterLiveRefresh = stream.state.value.attemptId
        assertTrue("Live Refresh after parked Retry must produce a strictly larger attemptId ($idAfterParkedRetry -> $idAfterLiveRefresh)",
            idAfterLiveRefresh > idAfterParkedRetry)
        probeHold.countDown()
        val ticks1 = CountDownLatch(3)
        watch.onProbeTick = { ticks1.countDown() }
        assertTrue(ticks1.await(5, TimeUnit.SECONDS))
        assertEquals(CatalogStream.Status.Live, stream.state.value.status)

        // 3) Обычный переподключённый каталог в том же воркере (closeCatalog) тоже получает строго новый attemptId!
        val probe2Started = CountDownLatch(1)
        val probe2Hold = CountDownLatch(1)
        watch.stop()
        val probe2Calls = AtomicInteger()
        val watch2 = HostWatch(
            connect = {
                if (probe2Calls.incrementAndGet() == 1) {
                    probe2Started.countDown()
                    assertTrue(probe2Hold.await(5, TimeUnit.SECONDS))
                    throw KeyRefused()
                }
                HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
            },
            onAlert = {},
            awayEveryMs = 20,
            acquire = { stream },
            release = {},
        ).also { watches += it; it.start() }

        mac.catalogOut!!(blockedDelta)
        assertTrue(probe2Started.await(5, TimeUnit.SECONDS))
        mac.closeCatalog!!()
        waitUntil(msg = "ordinary reconnect gets strictly higher attemptId") {
            stream.state.value.status == CatalogStream.Status.Live && stream.state.value.fresh && stream.state.value.attemptId > idAfterLiveRefresh
        }
        val idAfterReconnect = stream.state.value.attemptId
        assertTrue(idAfterReconnect > idAfterLiveRefresh)
        probe2Hold.countDown()
        val ticks2 = CountDownLatch(3)
        watch2.onProbeTick = { ticks2.countDown() }
        assertTrue(ticks2.await(5, TimeUnit.SECONDS))
        assertEquals("stale probe from pre-reconnect catalog must not stop reconnected catalog",
            CatalogStream.Status.Live, stream.state.value.status)
        watch2.stop()
    }

    @Test
    fun panePagesReloadAndOpenLinkNeverBlockOnHeldDial() {
        val dialEntered = CountDownLatch(1)
        val releaseDial = CountDownLatch(1)
        val pages = PanePages(
            connect = {
                dialEntered.countDown()
                assertTrue(releaseDial.await(5, TimeUnit.SECONDS))
                throw KeyRefused()
            },
            send = {},
        )
        try {
            assertTrue(pages.openLink("http://127.0.0.1:18080/a"))
            val port = URI(pages.shown.value.single().forward!!.url).port
            val clientThread = thread {
                Socket("127.0.0.1", port).use { s -> s.soTimeout = 3_000; runCatching { s.getInputStream().read() } }
            }
            assertTrue("forwarded socket entered held connect()", dialEntered.await(5, TimeUnit.SECONDS))

            // Reload (resetAuthForRetry) и openLink на главном потоке не должны ждать удерживаемый connect()
            val t0 = System.nanoTime()
            pages.resetAuthForRetry()
            assertTrue(pages.openLink("http://127.0.0.1:18080/b"))
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
            assertTrue("resetAuthForRetry/openLink blocked on held dial (${elapsedMs}ms)", elapsedMs < 500)

            releaseDial.countDown()
            clientThread.join(5_000)
        } finally {
            pages.close()
        }
    }

    @Test
    fun backgroundRefusalCrossingForegroundReturnRearmsOnSameReturn() {
        val mac = newMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val inBackground = AtomicBoolean(true)
        val beforeOutcome = CountDownLatch(1)
        val releaseOutcome = CountDownLatch(1)
        val dials = AtomicInteger()
        val once = AtomicBoolean(true)
        val hub = CatalogHub { c ->
            CatalogStream(c, backoffMs = { 20 }).also { s ->
                s.onBeforePublishOutcome = {
                    if (once.compareAndSet(true, false)) {
                        beforeOutcome.countDown()
                        assertTrue(releaseOutcome.await(5, TimeUnit.SECONDS))
                    }
                }
            }
        }
        val stream = hub.acquire("bg-cross") {
            dials.incrementAndGet()
            if (inBackground.get()) throw PresenceNeeded(noForeground = true)
            HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
        }.also { s ->
            streams += s
        }

        // Фоновая попытка получила PresenceNeeded и замерла перед публикацией
        assertTrue(beforeOutcome.await(5, TimeUnit.SECONDS))
        // Пользователь возвращается в приложение (RESUMED) ДО публикации отказа
        inBackground.set(false)
        hub.rearmPresence()
        // Теперь старая фоновая попытка публикует исход: не должна припарковаться, обязана сразу подняться в Live!
        releaseOutcome.countDown()
        waitUntil(msg = "background refusal crossing foreground return must recover to Live") {
            stream.state.value.status == CatalogStream.Status.Live && dials.get() == 2
        }
        hub.release("bg-cross", stream)
    }

    @Test
    fun backgroundSignerStartedWithoutGrantDoesNotClearNewerForegroundGrant() {
        val gate = PresenceGate(waitMs = 5_000)
        val bgEnteredSign = CountDownLatch(1)
        val allowBgFail = CountDownLatch(1)
        val bgAttempts = AtomicInteger()
        val bgResult = AtomicReference<String?>(null)
        val bgError = AtomicReference<Throwable?>(null)

        // Фон (asker == null) начинает подпись при отсутствии подтверждения (grantGeneration == 0)
        val bgThread = thread {
            try {
                bgResult.set(
                    signWithGate(
                        gate = gate,
                        onMainThread = false,
                        sign = {
                            if (bgAttempts.incrementAndGet() == 1) {
                                bgEnteredSign.countDown()
                                assertTrue(allowBgFail.await(5, TimeUnit.SECONDS))
                                throw SecurityException("device locked before foreground unlock")
                            }
                            "signed-after-G1"
                        },
                        isInvalidated = { false },
                        isAuthFailure = { it is SecurityException },
                    ),
                )
            } catch (t: Throwable) {
                bgError.set(t)
            }
        }
        assertTrue(bgEnteredSign.await(5, TimeUnit.SECONDS))

        // Пока фоновая подпись висит, пользователь в приложении подтверждает G1 (ровно 1 prompt)
        val prompts = AtomicInteger()
        gate.asker = { done -> prompts.incrementAndGet(); done(true); true }
        assertTrue(gate.await())
        val g1 = gate.freshGrant()
        assertTrue(g1 > 0L)
        assertTrue(gate.fresh())

        // Старая фоновая попытка падает: forget(0) НЕ должен стирать новый G1, повтор сразу использует G1 без второго prompt!
        allowBgFail.countDown()
        bgThread.join(5_000)
        assertEquals(null, bgError.get())
        assertEquals("signed-after-G1", bgResult.get())
        assertEquals("must not prompt a second time when G1 was approved concurrently", 1, prompts.get())
        assertTrue("G1 approved concurrently must remain fresh", gate.fresh())
        assertEquals(g1, gate.freshGrant())
    }

    @Test
    fun paneControllerRetryAuthRecoversKeyRefusedAndNeverRetriesHostKeyMismatch() {
        val mac = newMac()
        val phone = ecKeyPair()
        val pane = CatalogPane(
            "11111111-1111-1111-1111-111111111111",
            "agterm-11111111111111111111111111111111",
            CatalogEndpoint("/zmx", "/tmp"),
        )

        // 1) KeyRefused -> Phase.Failed(stop = KEY_REFUSED) -> явный retryAuth() после добавления ключа восстанавливает Live
        val c1 = PaneController(
            connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
            pane = pane,
            agent = false,
            presenceEveryMs = 50,
            backoffMs = { 20 },
        )
        c1.start(80, 24, object : com.termux.terminal.RemotePty.Sink {
            override fun onBytes(data: ByteArray, count: Int) {
                val chunk = String(data, 0, count, Charsets.UTF_8)
                Regex("\u001b]2;zmx-role;([^\u001b]*)\u001b\\\\").find(chunk)?.let { c1.onRoleReport(it.groupValues[1]) }
            }
            override fun onExit(code: Int) {}
        })
        try {
            waitUntil(msg = "c1 stops with KEY_REFUSED") {
                val st = c1.state.value
                st is PaneController.Phase.Failed && st.stop == CatalogStream.StopReason.KEY_REFUSED
            }
            mac.allowed += ecOpenSsh(phone)
            c1.retryAuth()
            waitUntil(msg = "c1 recovers to Live on retryAuth") { c1.state.value == PaneController.Phase.Live }
        } finally {
            c1.close()
        }

        // 2) HostKeyMismatch -> Phase.Failed(stop = HOST_KEY_CHANGED) -> retryAuth() ничего не делает (0 новых дозвонов)
        val mismatchDials = AtomicInteger()
        val c2 = PaneController(
            connect = { mismatchDials.incrementAndGet(); throw HostKeyMismatch(UiText.raw("changed"), "SHA256:bad") },
            pane = pane,
            agent = false,
            presenceEveryMs = 50,
            backoffMs = { 20 },
        )
        c2.start(80, 24, object : com.termux.terminal.RemotePty.Sink {
            override fun onBytes(data: ByteArray, count: Int) {}
            override fun onExit(code: Int) {}
        })
        try {
            waitUntil(msg = "c2 stops with HOST_KEY_CHANGED") {
                val st = c2.state.value
                st is PaneController.Phase.Failed && st.stop == CatalogStream.StopReason.HOST_KEY_CHANGED
            }
            c2.retryAuth()
            assertEquals("retryAuth must never redial HOST_KEY_CHANGED", 1, mismatchDials.get())
        } finally {
            c2.close()
        }

        // 3) Старый спящий renewal-воркер после сбоя attach и retryAuth() завершается, а не работает параллельно с новым
        val mac3 = newMac()
        val phone3 = ecKeyPair().also { mac3.allowed += ecOpenSsh(it) }
        val failAttachOnce = AtomicBoolean(true)
        val c3 = PaneController(
            connect = {
                HostConnection.open("127.0.0.1", mac3.port, "me", HostCheck.Pinned(mac3.hostKeyLine), HostConnection.Auth.Key(phone3))
            },
            pane = pane,
            agent = false,
            presenceEveryMs = 5_000, // старый pane-presence-1 уходит в длинный сон
            backoffMs = { 20 },
        )
        // Первое продление аренды проходит и запускает pane-presence-1; затем обрываем attach и убираем ключ, чтобы
        // attach упал KeyRefused, а после retryAuth() убеждаемся, что поток pane-presence-1 завершился!
        val seenThreadsBefore = Thread.getAllStackTraces().keys.filter { it.name.startsWith("pane-presence-") }.toSet()
        c3.start(80, 24, object : com.termux.terminal.RemotePty.Sink {
            override fun onBytes(data: ByteArray, count: Int) {
                val chunk = String(data, 0, count, Charsets.UTF_8)
                Regex("\u001b]2;zmx-role;([^\u001b]*)\u001b\\\\").find(chunk)?.let { c3.onRoleReport(it.groupValues[1]) }
            }
            override fun onExit(code: Int) {}
        })
        try {
            waitUntil(msg = "c3 initially live with pane-presence-1") { c3.state.value == PaneController.Phase.Live }
            val gen1Thread = Thread.getAllStackTraces().keys.firstOrNull { it.name == "pane-presence-1" && it !in seenThreadsBefore }
            // Убираем ключ и роняем attach -> reconnect получает KeyRefused -> failAuth будит pane-presence-1 -> он завершается
            mac3.allowed.clear()
            mac3.attachDrop!!()
            waitUntil(msg = "c3 stops with KEY_REFUSED after drop") {
                val st = c3.state.value
                st is PaneController.Phase.Failed && st.stop == CatalogStream.StopReason.KEY_REFUSED
            }
            gen1Thread?.join(3_000)
            assertFalse("old renewal worker must exit after auth stop", gen1Thread?.isAlive == true)

            mac3.allowed += ecOpenSsh(phone3)
            c3.retryAuth()
            waitUntil(msg = "c3 recovers to Live with a single new renewal worker") { c3.state.value == PaneController.Phase.Live }
            assertFalse("old renewal worker must remain exited after retryAuth", gen1Thread?.isAlive == true)
        } finally {
            c3.close()
        }
    }

    @Test
    fun hostWatchHoldsProbeBeforePublicationAndRetiresFreshnessBeforeCleanup() {
        val mac = newMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val stream = CatalogStream(
            connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
            backoffMs = { 20 },
        ).also { streams += it; it.start() }
        waitUntil(msg = "catalog A live") { stream.state.value.status == CatalogStream.Status.Live && stream.state.value.fresh }
        val attemptA = stream.state.value.attemptId

        val probePublishReached = CountDownLatch(1)
        val releaseProbePublish = CountDownLatch(1)
        val publishHoldOnce = AtomicBoolean(true)
        val bProbeFalseCount = CountDownLatch(2)
        val bAway = AtomicBoolean(false)
        val alerts = CopyOnWriteArrayList<dev.agdroid.core.AlertRules.Alert>()
        val settled = CopyOnWriteArrayList<Set<String>>()

        mac.awayHandler = {
            if (stream.currentAttemptId() == attemptA) "agdroid-away 1 0 none"
            else {
                val res = bAway.get()
                if (!res) bProbeFalseCount.countDown()
                if (res) "agdroid-away 1 0 none" else "agdroid-away 0 3 none"
            }
        }
        val watch = HostWatch(
            connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
            onAlert = { alerts += it },
            awayEveryMs = 20,
            acquire = { stream },
            release = {},
            onSettled = { settled += it },
        ).also {
            it.onBeforePublishProbe = {
                if (publishHoldOnce.compareAndSet(true, false)) {
                    probePublishReached.countDown()
                    assertTrue(releaseProbePublish.await(5, TimeUnit.SECONDS))
                }
            }
            watches += it
            it.start()
        }

        val item = stream.state.value.rows.filterIsInstance<SessionRow.Item>().first().session
        val epoch = "D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity"
        val blockedDelta = """{"frame":{"epoch":"$epoch","kind":"session.changed","rev":3,"session":{"id":"${item.id}","name":"${item.name}","primary":"${item.primary}","lifecycle":"live","status":{"state":"blocked"}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}"""
        mac.catalogOut!!(blockedDelta)
        assertTrue("probe A reached pre-publish barrier", probePublishReached.await(5, TimeUnit.SECONDS))

        // Заменяем каталог A на B, пока проба A застряла между финальной проверкой и публикацией away=true
        stream.retryNow()
        waitUntil(msg = "catalog B live") {
            stream.state.value.status == CatalogStream.Status.Live &&
                stream.state.value.fresh &&
                !stream.state.value.loading &&
                stream.state.value.attemptId > attemptA
        }
        val attemptB = stream.state.value.attemptId
        mac.catalogOut!!(blockedDelta)
        // Отпускаем запоздавшую публикацию A(away=true): она НЕ должна записать away=true в B или поднять уведомление!
        releaseProbePublish.countDown()
        assertTrue("B runs its own away=false probes", bProbeFalseCount.await(5, TimeUnit.SECONDS))
        assertTrue("B must keep away=false and emit zero alerts from A's stale away=true: $alerts", alerts.isEmpty())

        // Как только сам B возвращает away=true, уведомление приходит
        bAway.set(true)
        waitUntil(msg = "B's own away=true emits alert") { alerts.size == 1 }

        // Часть 2: удерживаем очистку канала после EOF — свежесть снимается ДО onBeforeChannelCleanup, 0 новых alerts/onSettled
        val cleanupEntered = CountDownLatch(1)
        val releaseCleanup = CountDownLatch(1)
        val cleanupOnce = AtomicBoolean(true)
        stream.onBeforeChannelCleanup = {
            if (cleanupOnce.compareAndSet(true, false)) {
                cleanupEntered.countDown()
                assertTrue(releaseCleanup.await(5, TimeUnit.SECONDS))
            }
        }
        val alertsBeforeEof = alerts.size
        val settledBeforeEof = settled.size
        mac.closeCatalog!!()
        assertTrue("catalog entered held post-EOF cleanup", cleanupEntered.await(5, TimeUnit.SECONDS))
        assertFalse("fresh must be retired BEFORE channel cleanup/stderr", stream.state.value.fresh)
        assertEquals("attemptId must be retired BEFORE channel cleanup/stderr", 0L, stream.state.value.attemptId)
        assertEquals("currentAttemptId must be 0 during cleanup", 0L, stream.currentAttemptId())
        val tickLatch = CountDownLatch(2)
        watch.onProbeTick = { tickLatch.countDown() }
        assertTrue(tickLatch.await(5, TimeUnit.SECONDS))
        assertEquals("no alerts during retired cleanup", alertsBeforeEof, alerts.size)
        assertEquals("no settlements during retired cleanup", settledBeforeEof, settled.size)
        assertTrue(attemptB > attemptA)
        releaseCleanup.countDown()
        watch.stop()
    }

    @Test
    fun backgroundAwayProbePresenceNeededCrossingForegroundReturnRearmsOnSameReturn() {
        val mac = newMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val inBackground = AtomicBoolean(true)
        val stopProbeHeld = CountDownLatch(1)
        val releaseStopProbe = CountDownLatch(1)
        val holdOnce = AtomicBoolean(true)
        val hub = CatalogHub { c -> CatalogStream(c, backoffMs = { 20 }) }
        val stream = hub.acquire("away-bg-cross") {
            HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
        }.also { streams += it }
        waitUntil(msg = "initial catalog live") { stream.state.value.status == CatalogStream.Status.Live && stream.state.value.fresh }
        val firstAttemptId = stream.state.value.attemptId

        val watch = HostWatch(
            connect = {
                if (inBackground.get()) throw PresenceNeeded(noForeground = true)
                HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
            },
            onAlert = {},
            awayEveryMs = 20,
            acquire = { stream },
            release = {},
        ).also {
            it.onBeforeStopProbe = {
                if (holdOnce.compareAndSet(true, false)) {
                    stopProbeHeld.countDown()
                    assertTrue(releaseStopProbe.await(5, TimeUnit.SECONDS))
                }
            }
            watches += it
            it.start()
        }

        val item = stream.state.value.rows.filterIsInstance<SessionRow.Item>().first().session
        val epoch = "D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity"
        val blockedDelta = """{"frame":{"epoch":"$epoch","kind":"session.changed","rev":3,"session":{"id":"${item.id}","name":"${item.name}","primary":"${item.primary}","lifecycle":"live","status":{"state":"blocked"}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}"""
        mac.catalogOut!!(blockedDelta)
        assertTrue("background away probe caught PresenceNeeded and paused before stopWith", stopProbeHeld.await(5, TimeUnit.SECONDS))

        // Пользователь возвращается в приложение (один RESUMED -> hub.rearmPresence()), пока каталог ещё Live
        inBackground.set(false)
        hub.rearmPresence()
        // Отпускаем запоздалый фоновый PRESENCE_NEEDED от пробы away: каталог обязан восстановиться на этом же возврате!
        releaseStopProbe.countDown()
        waitUntil(msg = "background away probe PRESENCE_NEEDED crossing return must rearm to Live") {
            stream.state.value.status == CatalogStream.Status.Live && stream.state.value.fresh && stream.state.value.attemptId > firstAttemptId
        }
        watch.stop()
        hub.release("away-bg-cross", stream)

        // KeyRefused и HostKeyMismatch от пробы away остаются стабильно остановленными даже после rearmPresence()
        for (mode in listOf(CatalogStream.StopReason.KEY_REFUSED, CatalogStream.StopReason.HOST_KEY_CHANGED)) {
            val mac2 = newMac()
            val phone2 = ecKeyPair().also { mac2.allowed += ecOpenSsh(it) }
            val hub2 = CatalogHub { c -> CatalogStream(c, backoffMs = { 20 }) }
            val s2 = hub2.acquire("away-stable-$mode") {
                HostConnection.open("127.0.0.1", mac2.port, "me", HostCheck.Pinned(mac2.hostKeyLine), HostConnection.Auth.Key(phone2))
            }.also { streams += it }
            waitUntil(msg = "s2 live") { s2.state.value.status == CatalogStream.Status.Live && s2.state.value.fresh }
            val stopHeld = CountDownLatch(1)
            val releaseStop = CountDownLatch(1)
            val w2 = HostWatch(
                connect = {
                    if (mode == CatalogStream.StopReason.KEY_REFUSED) throw KeyRefused()
                    else throw HostKeyMismatch(UiText.raw("changed"), "SHA256:bad")
                },
                onAlert = {},
                awayEveryMs = 20,
                acquire = { s2 },
                release = {},
            ).also {
                val once2 = AtomicBoolean(true)
                it.onBeforeStopProbe = {
                    if (once2.compareAndSet(true, false)) {
                        stopHeld.countDown()
                        assertTrue(releaseStop.await(5, TimeUnit.SECONDS))
                    }
                }
                watches += it
                it.start()
            }
            val item2 = s2.state.value.rows.filterIsInstance<SessionRow.Item>().first().session
            val delta2 = """{"frame":{"epoch":"$epoch","kind":"session.changed","rev":3,"session":{"id":"${item2.id}","name":"${item2.name}","primary":"${item2.primary}","lifecycle":"live","status":{"state":"blocked"}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}"""
            mac2.catalogOut!!(delta2)
            assertTrue(stopHeld.await(5, TimeUnit.SECONDS))
            hub2.rearmPresence()
            releaseStop.countDown()
            waitUntil(msg = "s2 stops with $mode") {
                val st = s2.state.value.status
                st is CatalogStream.Status.Refused && st.stop == mode
            }
            w2.stop()
            hub2.release("away-stable-$mode", s2)
        }
    }

    @Test
    fun panePagesSingleFlightCoalescesConcurrentRequestsAndFencesReload() {
        val mac = newMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val backend = java.net.ServerSocket(0, 16, java.net.InetAddress.getByName("127.0.0.1"))
        val backendThread = thread(isDaemon = true) {
            while (!backend.isClosed) {
                val sock = runCatching { backend.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    sock.use {
                        val req = it.getInputStream().bufferedReader().readLine() ?: return@use
                        val body = "ok:$req"
                        it.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body".toByteArray())
                        it.getOutputStream().flush()
                    }
                }
            }
        }
        val firstDialEntered = CountDownLatch(1)
        val releaseFirstDial = CountDownLatch(1)
        val dials = AtomicInteger()
        val pages = PanePages(
            connect = {
                val n = dials.incrementAndGet()
                if (n == 1) {
                    firstDialEntered.countDown()
                    assertTrue(releaseFirstDial.await(5, TimeUnit.SECONDS))
                    throw KeyRefused()
                }
                HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
            },
            send = {},
        )
        try {
            assertTrue(pages.openLink("http://127.0.0.1:${backend.localPort}/index"))
            val fwdPort = URI(pages.shown.value.single().forward!!.url).port
            // Шлём 4 одновременных реальных loopback-запроса, пока первый вход удерживается
            val burstDone = CountDownLatch(4)
            val burstThreads = (1..4).map { idx ->
                thread {
                    try {
                        Socket("127.0.0.1", fwdPort).use { s ->
                            s.soTimeout = 3_000
                            s.getOutputStream().write("GET /sub$idx HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
                            s.getOutputStream().flush()
                            runCatching { s.getInputStream().readBytes() }
                        }
                    } finally {
                        burstDone.countDown()
                    }
                }
            }
            assertTrue("first dial entered", firstDialEntered.await(5, TimeUnit.SECONDS))
            // Отпускаем первый отказ: все 4 параллельных запроса делят ровно ОДИН отклонённый дозвон!
            releaseFirstDial.countDown()
            assertTrue(burstDone.await(5, TimeUnit.SECONDS))
            burstThreads.forEach { it.join(3_000) }
            assertEquals("concurrent subresources must coalesce to 1 refused dial", 1, dials.get())

            // Пятый запрос сразу натыкается на защёлку отказа (0 новых дозвонов)
            Socket("127.0.0.1", fwdPort).use { s ->
                s.soTimeout = 2_000
                s.getOutputStream().write("GET /after HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
                s.getOutputStream().flush()
                runCatching { s.getInputStream().readBytes() }
            }
            assertEquals("latched refusal blocks further dials until Reload", 1, dials.get())

            // Reload (resetAuthForRetry) мгновенно открывает новую эпоху, и 3 одновременных запроса делят 1 новый дозвон!
            val t0 = System.nanoTime()
            pages.resetAuthForRetry()
            assertTrue("resetAuthForRetry must return immediately", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0) < 500)
            val replies = CopyOnWriteArrayList<String>()
            val retryThreads = (1..3).map { idx ->
                thread {
                    Socket("127.0.0.1", fwdPort).use { s ->
                        s.soTimeout = 5_000
                        s.getOutputStream().write("GET /ok$idx HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
                        s.getOutputStream().flush()
                        replies += s.getInputStream().readBytes().toString(Charsets.UTF_8)
                    }
                }
            }
            retryThreads.forEach { it.join(5_000) }
            assertEquals("replacement burst must share exactly 1 replacement dial", 2, dials.get())
            assertEquals(3, replies.size)
            assertTrue("all replacement requests succeeded: $replies", replies.all { it.contains("200 OK") })
        } finally {
            pages.close()
            runCatching { backend.close() }
            backendThread.join(2_000)
        }
    }

    @Test
    fun hostConnectionHappyEyeballsStaggersBothFamilyOrdersAndClosesLosingSockets() {
        val v6A = java.net.InetAddress.getByName("2001:db8::1")
        val v6B = java.net.InetAddress.getByName("2001:db8::2")
        val v4A = java.net.InetAddress.getByName("192.0.2.1")
        assertEquals(listOf(v6A, v4A, v6B), HostConnection.interleaveByFamily(listOf(v6A, v6B, v4A)))
        assertEquals(listOf(v4A, v6A, v6B), HostConnection.interleaveByFamily(listOf(v4A, v6A, v6B)))

        // Проверяем оба порядка семейств: [v6 stalled, v4 fast] и [v4 stalled, v6 fast]
        for (v6First in listOf(true, false)) {
            val server = java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
            val accepted = AtomicReference<Socket?>(null)
            val acceptor = thread(isDaemon = true) { accepted.set(runCatching { server.accept() }.getOrNull()) }
            val stalledAddr = if (v6First) v6A else v4A
            val fastAddr = if (v6First) v4A else v6A
            val stalledClosed = CountDownLatch(1)
            val created = CopyOnWriteArrayList<Socket>()

            class FakeStallOrFastSocket : Socket() {
                private val stallLatch = CountDownLatch(1)
                private val closedFlag = AtomicBoolean(false)
                private var delegate: Socket? = null
                override fun connect(endpoint: java.net.SocketAddress, timeout: Int) {
                    val isa = endpoint as java.net.InetSocketAddress
                    if (isa.address == stalledAddr) {
                        stallLatch.await(timeout.toLong(), TimeUnit.MILLISECONDS)
                        throw java.net.SocketTimeoutException("stalled")
                    } else {
                        val real = Socket()
                        delegate = real
                        real.connect(java.net.InetSocketAddress("127.0.0.1", server.localPort), timeout)
                    }
                }
                override fun close() {
                    if (closedFlag.compareAndSet(false, true)) {
                        stallLatch.countDown()
                        runCatching { delegate?.close() }
                        if (delegate == null) stalledClosed.countDown()
                    }
                }
                override fun isClosed(): Boolean = closedFlag.get()
            }

            val ref = AtomicReference<Socket?>(null)
            val t0 = System.nanoTime()
            val winner = try {
                HostConnection.openSocket(
                    addresses = listOf(stalledAddr, fastAddr),
                    port = server.localPort,
                    connectTimeoutMs = 5_000,
                    ref = ref,
                    staggerMs = 100L,
                    socketFactory = { FakeStallOrFastSocket().also { created += it } },
                )
            } finally {
                acceptor.join(2_000)
            }
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
            try {
                org.junit.Assert.assertSame("ref must capture only the winning socket", winner, ref.get())
                assertTrue("staggered dual-stack must win well before full timeout (${elapsedMs}ms)", elapsedMs < 1_500)
                assertTrue("losing stalled socket must be closed immediately", stalledClosed.await(3, TimeUnit.SECONDS))
                val losers = created.filter { it !== winner }
                assertEquals(1, losers.size)
                assertTrue("losing socket isClosed()", losers.single().isClosed)
            } finally {
                runCatching { winner.close() }
                runCatching { accepted.get()?.close() }
                runCatching { server.close() }
            }
        }
    }

    @Test
    fun paneControllerPresenceCommitIsAtomicAgainstAuthStopAndNewerRetryGen() {
        val mac = newMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val pane = CatalogPane(
            "11111111-1111-1111-1111-111111111111",
            "agterm-11111111111111111111111111111111",
            CatalogEndpoint("/Applications/agterm.app/Contents/MacOS/zmx", "/Users/me/zmx"),
        )
        val beforeCommit = CountDownLatch(1)
        val releaseCommit = CountDownLatch(1)
        val holdOnce = AtomicBoolean(true)
        val failNextAttach = AtomicBoolean(false)

        val controller = PaneController(
            connect = {
                if (failNextAttach.get()) throw KeyRefused()
                HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
            },
            pane = pane,
            agent = false,
            presenceEveryMs = 30,
            backoffMs = { 20 },
        )
        // Первое renewPresence проходит (чтобы перейти к attach), второе замирает прямо перед фиксацией presenceOk = true
        val commitCalls = AtomicInteger()
        controller.onBeforeCommitPresence = {
            if (commitCalls.incrementAndGet() == 2 && holdOnce.compareAndSet(true, false)) {
                beforeCommit.countDown()
                assertTrue(releaseCommit.await(5, TimeUnit.SECONDS))
            }
        }
        controller.start(80, 24, object : com.termux.terminal.RemotePty.Sink {
            override fun onBytes(data: ByteArray, count: Int) {
                val chunk = String(data, 0, count, Charsets.UTF_8)
                Regex("\u001b]2;zmx-role;([^\u001b]*)\u001b\\\\").find(chunk)?.let { controller.onRoleReport(it.groupValues[1]) }
            }
            override fun onExit(code: Int) {}
        })
        try {
            waitUntil(msg = "controller live") { controller.state.value == PaneController.Phase.Live }
            assertTrue("old renewal paused right before commit", beforeCommit.await(5, TimeUnit.SECONDS))

            // Пока старый ack=true держится перед коммитом, attach падает с KeyRefused -> authStopped=true, presenceOk=false
            failNextAttach.set(true)
            mac.attachDrop!!()
            waitUntil(msg = "controller stopped by KeyRefused") {
                val st = controller.state.value
                st is PaneController.Phase.Failed && st.stop == CatalogStream.StopReason.KEY_REFUSED
            }
            // Восстанавливаем ключ и запускаем gen=2, но на сервере presence отвечает ok:false -> gen=2 должен держать presenceOk=false
            failNextAttach.set(false)
            mac.presenceReply = """{"ok":false}"""
            controller.retryAuth()
            waitUntil(msg = "gen=2 live with presenceOk=false") { controller.state.value == PaneController.Phase.Live }
            // Отпускаем старый ack=true от gen=1: он НЕ должен перезаписать presenceOk=true для gen=2!
            releaseCommit.countDown()
            waitUntil(msg = "old commit thread finished") { commitCalls.get() >= 3 }
            controller.write("x".toByteArray(), 0, 1)
            assertEquals("stale gen=1 ack=true must not open input when gen=2 has presenceOk=false", null, mac.attachInput.poll(150, TimeUnit.MILLISECONDS))
        } finally {
            controller.close()
        }
    }

    @Test
    fun presenceLifecycleHomeWhilePromptVisibleRearmsWhileInPlaceDismissStaysLatched() {
        val gate = PresenceGate(waitMs = 5_000)
        val dials = AtomicInteger()
        val parked = AtomicReference(CountDownLatch(1))
        val hub = CatalogHub { c -> CatalogStream(c, backoffMs = { 20 }).also { it.onParked = { parked.get().countDown() } } }
        val lifecycle = dev.agdroid.ui.PresenceLifecycle(gate, hub) { false }

        val prompts = AtomicInteger()
        val pendingFinish = AtomicReference<dev.agdroid.ui.PresenceLifecycle.PromptCallback?>(null)
        val promptShown = AtomicReference(CountDownLatch(1))
        val resumed = AtomicBoolean(true)
        val asker: ((PresenceGate.Outcome) -> Unit) -> Boolean = { done ->
            lifecycle.dispatchPrompt(
                isResumed = { resumed.get() },
                postToMain = { it() },
                show = { finish ->
                    prompts.incrementAndGet()
                    pendingFinish.set(finish)
                    promptShown.get().countDown()
                },
                done = done,
            )
        }
        lifecycle.onResume(asker)

        val stream = hub.acquire("home-prompt") {
            dials.incrementAndGet()
            when (gate.awaitOutcome(reuseFresh = true)) {
                PresenceGate.Outcome.GRANTED -> throw KeyRefused()
                PresenceGate.Outcome.NO_FOREGROUND -> throw PresenceNeeded(noForeground = true)
                PresenceGate.Outcome.DECLINED -> throw PresenceNeeded(noForeground = false)
            }
        }.also { streams += it }

        // 1) Отмена полноэкранного PIN на месте (onPause -> onStop -> onStart -> finish(false) -> onResume): не перезапускает!
        assertTrue(promptShown.get().await(5, TimeUnit.SECONDS))
        resumed.set(false)
        lifecycle.onPause(asker)
        lifecycle.onStop()
        lifecycle.onStart()
        pendingFinish.getAndSet(null)!!.invoke(false)
        assertTrue(parked.get().await(5, TimeUnit.SECONDS))
        resumed.set(true)
        lifecycle.onResume(asker)
        assertEquals("in-place PIN dismiss must keep stop latched", 1, prompts.get())

        // 2) Явный Retry -> окно открыто -> пользователь жмёт Home (onStop ДО finish(false)!) -> возврат ДОЛЖЕН разбудить!
        val p2 = CountDownLatch(1); parked.set(p2)
        val s2 = CountDownLatch(1); promptShown.set(s2)
        lifecycle.retryHost(stream)
        assertTrue(s2.await(5, TimeUnit.SECONDS))
        resumed.set(false)
        lifecycle.onPause(asker)
        lifecycle.onStop() // Home пока окно ещё запущено (launchedPromptId != 0)
        pendingFinish.getAndSet(null)!!.invoke(false) // система отменяет окно уже в STOPPED состоянии
        assertTrue(p2.await(5, TimeUnit.SECONDS))

        val s3 = CountDownLatch(1); promptShown.set(s3)
        lifecycle.onStart()
        resumed.set(true)
        lifecycle.onResume(asker)
        assertTrue("returning after Home while prompt was visible must rearm presence", s3.await(5, TimeUnit.SECONDS))
        assertEquals(3, prompts.get())

        // 3) Home при открытом окне (#3) с системной отменой (ERROR_CANCELED, systemCancel=true), доставленной ПОСЛЕ onResume:
        //    возврат обязан разбудить #4 на этом же возврате!
        val s4 = CountDownLatch(1); promptShown.set(s4)
        resumed.set(false)
        lifecycle.onPause(asker)
        lifecycle.onStop()
        lifecycle.onStart()
        resumed.set(true)
        lifecycle.onResume(asker)
        assertEquals("old prompt #3 still in flight before its late callback arrives", 3, prompts.get())
        pendingFinish.getAndSet(null)!!.invoke(false, systemCancel = true)
        assertTrue("Home systemCancel delivered after RESUME must rearm presence (#4)", s4.await(5, TimeUnit.SECONDS))

        // 4) Осознанный Back из полноэкранного PIN (#4, systemCancel=false), доставленный ПОСЛЕ onResume:
        //    НЕ должен трактоваться как Home — обязан оставить остановку защёлкнутой!
        val p4 = CountDownLatch(1); parked.set(p4)
        resumed.set(false)
        lifecycle.onPause(asker)
        lifecycle.onStop()
        lifecycle.onStart()
        resumed.set(true)
        lifecycle.onResume(asker)
        pendingFinish.getAndSet(null)!!.invoke(false, systemCancel = false)
        assertTrue("deliberate Back delivered after RESUME must park without rearm", p4.await(5, TimeUnit.SECONDS))
        assertEquals("deliberate Back after RESUME must NOT reopen prompt", 4, prompts.get())
        hub.release("home-prompt", stream)
    }

    @Test
    fun hostWatchStagedRulesPreventRetiredEvaluationFromConsumingReplacementAlertAndSameAttemptResolution() {
        // Часть A: A -> B с тем же ждущим эпизодом, пока clock() держится во время оценки A.
        // A не должна мутировать AlertRules: B обязана доставить уведомление!
        val macA = newMac()
        val phoneA = ecKeyPair().also { macA.allowed += ecOpenSsh(it) }
        val streamA = CatalogStream(
            connect = { HostConnection.open("127.0.0.1", macA.port, "me", HostCheck.Pinned(macA.hostKeyLine), HostConnection.Auth.Key(phoneA)) },
            backoffMs = { 20 },
        ).also { streams += it; it.start() }
        waitUntil(msg = "streamA live") { streamA.state.value.status == CatalogStream.Status.Live && streamA.state.value.fresh }
        val attemptA = streamA.state.value.attemptId

        val clockHeldOnA = CountDownLatch(1)
        val releaseClockA = CountDownLatch(1)
        val holdClockOnce = AtomicBoolean(true)
        val alertsA = CopyOnWriteArrayList<dev.agdroid.core.AlertRules.Alert>()
        val watchA = HostWatch(
            connect = { HostConnection.open("127.0.0.1", macA.port, "me", HostCheck.Pinned(macA.hostKeyLine), HostConnection.Auth.Key(phoneA)) },
            onAlert = { alertsA += it },
            assumeAway = true,
            awayEveryMs = 5_000,
            clock = {
                val st = streamA.state.value
                val hasWaiting = st.rows.filterIsInstance<SessionRow.Item>().any { it.session.needsYou }
                if (hasWaiting && st.attemptId == attemptA && holdClockOnce.compareAndSet(true, false)) {
                    clockHeldOnA.countDown()
                    assertTrue(releaseClockA.await(5, TimeUnit.SECONDS))
                }
                1000L
            },
            acquire = { streamA },
            release = {},
        ).also { watches += it; it.start() }

        val item = streamA.state.value.rows.filterIsInstance<SessionRow.Item>().first().session
        val epoch = "D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity"
        val blockedDelta = """{"frame":{"epoch":"$epoch","kind":"session.changed","rev":3,"session":{"id":"${item.id}","name":"${item.name}","primary":"${item.primary}","lifecycle":"live","status":{"state":"blocked"}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}"""
        macA.catalogOut!!(blockedDelta)
        assertTrue("A's evaluate entered clock() with waiting episode", clockHeldOnA.await(5, TimeUnit.SECONDS))

        // Заменяем каталог A на B и шлём в B тот же ждущий эпизод
        streamA.retryNow()
        waitUntil(msg = "streamA replaced with attempt B") {
            streamA.state.value.status == CatalogStream.Status.Live && streamA.state.value.fresh && streamA.state.value.attemptId > attemptA
        }
        macA.catalogOut!!(blockedDelta)
        waitUntil(msg = "B published blocked episode") {
            streamA.state.value.rows.filterIsInstance<SessionRow.Item>().any { it.session.id == item.id && it.session.needsYou }
        }
        // Отпускаем clock() попытки A: A обязана отбросить черновик без мутации AlertRules, а B — доставить уведомление!
        releaseClockA.countDown()
        waitUntil(msg = "replacement B must deliver alert unconsumed by retired A") { alertsA.size == 1 }
        assertEquals(item.id, alertsA.single().sessionId)
        watchA.stop()

        // Часть B: кадр 2 в той же попытке снимает вопрос, пока кадр 1 держится в clock() -> 0 уведомлений и 0 устаревших onSettled!
        val macB = newMac()
        val phoneB = ecKeyPair().also { macB.allowed += ecOpenSsh(it) }
        val streamB = CatalogStream(
            connect = { HostConnection.open("127.0.0.1", macB.port, "me", HostCheck.Pinned(macB.hostKeyLine), HostConnection.Auth.Key(phoneB)) },
            backoffMs = { 20 },
        ).also { streams += it; it.start() }
        waitUntil(msg = "streamB live") { streamB.state.value.status == CatalogStream.Status.Live && streamB.state.value.fresh }

        val frame1Held = CountDownLatch(1)
        val releaseFrame1 = CountDownLatch(1)
        val holdFrame1Once = AtomicBoolean(true)
        val alertsB = CopyOnWriteArrayList<dev.agdroid.core.AlertRules.Alert>()
        val settledB = CopyOnWriteArrayList<Set<String>>()
        val settledEmpty = CountDownLatch(1)
        val watchB = HostWatch(
            connect = { HostConnection.open("127.0.0.1", macB.port, "me", HostCheck.Pinned(macB.hostKeyLine), HostConnection.Auth.Key(phoneB)) },
            onAlert = { alertsB += it },
            assumeAway = true,
            awayEveryMs = 5_000,
            clock = {
                val hasWaiting = streamB.state.value.rows.filterIsInstance<SessionRow.Item>().any { it.session.needsYou }
                if (hasWaiting && holdFrame1Once.compareAndSet(true, false)) {
                    frame1Held.countDown()
                    assertTrue(releaseFrame1.await(5, TimeUnit.SECONDS))
                }
                2000L
            },
            acquire = { streamB },
            release = {},
            onSettled = { s ->
                settledB += s
                if (s.isEmpty() && !holdFrame1Once.get()) settledEmpty.countDown()
            },
        ).also { watches += it; it.start() }

        val itemB = streamB.state.value.rows.filterIsInstance<SessionRow.Item>().first().session
        val blockedB = """{"frame":{"epoch":"$epoch","kind":"session.changed","rev":3,"session":{"id":"${itemB.id}","name":"${itemB.name}","primary":"${itemB.primary}","lifecycle":"live","status":{"state":"blocked"}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}"""
        val resolvedB = """{"frame":{"epoch":"$epoch","kind":"session.changed","rev":4,"session":{"id":"${itemB.id}","name":"${itemB.name}","primary":"${itemB.primary}","lifecycle":"live","status":{"state":"active"}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}"""
        val revBeforeFrame1 = streamB.state.value.revision
        macB.catalogOut!!(blockedB)
        assertTrue("frame 1 entered clock()", frame1Held.await(5, TimeUnit.SECONDS))
        val revFrame1 = streamB.state.value.revision
        assertTrue(revFrame1 > revBeforeFrame1)
        // Кадр 2 на ТОЙ ЖЕ попытке снимает blocked -> revision растёт
        macB.catalogOut!!(resolvedB)
        waitUntil(msg = "frame 2 resolved question on same attempt") { streamB.state.value.revision > revFrame1 }
        // Отпускаем кадр 1: он обязан пропустить и alert, и onSettled для старой ревизии!
        releaseFrame1.countDown()
        assertTrue("frame 2 settled empty waiting set", settledEmpty.await(5, TimeUnit.SECONDS))
        assertTrue("resolved same-attempt question must emit 0 alerts: $alertsB", alertsB.isEmpty())
        assertTrue("stale frame 1 must not settle waiting session id: $settledB", settledB.none { itemB.id in it })
        watchB.stop()
    }

    @Test
    fun presentStreamAtomicRefusalPreventsHeldCloseOverwriteAndRetiresReplacementOnLateMismatch() {
        val paneId = "11111111-1111-1111-1111-111111111111"

        // A) Удерживаемый close() на попытке A НЕ перезаписывает LIVE попытки B после Retry
        val macA = newMac()
        val phoneA = ecKeyPair().also { macA.allowed += ecOpenSsh(it) }
        val closeEntered = CountDownLatch(1)
        val releaseClose = CountDownLatch(1)
        val closeOnce = AtomicBoolean(true)
        val callsA = AtomicInteger()
        val pA = PresentStream(
            connect = {
                if (callsA.incrementAndGet() == 1) throw KeyRefused()
                HostConnection.open("127.0.0.1", macA.port, "me", HostCheck.Pinned(macA.hostKeyLine), HostConnection.Auth.Key(phoneA))
            },
            session = "S1",
            pane = paneId,
            backoffMs = { 20 },
        )
        pA.onBeforeCloseOnAuthFailure = {
            if (closeOnce.compareAndSet(true, false)) {
                closeEntered.countDown()
                assertTrue(releaseClose.await(5, TimeUnit.SECONDS))
            }
        }
        try {
            pA.start()
            assertTrue("A published ENDED and paused before close", closeEntered.await(5, TimeUnit.SECONDS))
            assertEquals(PresentStream.Link.ENDED, pA.link.value)
            pA.retryAuth()
            waitUntil(msg = "B reached LIVE while A's close was still held") { pA.link.value == PresentStream.Link.LIVE }
            releaseClose.countDown()
            pA.setLeading(true)
            macA.awaitPresent { it.contains("\"lead.report\"") && it.contains(paneId) }
            assertEquals("releasing A's close must never overwrite B's LIVE", PresentStream.Link.LIVE, pA.link.value)
        } finally {
            releaseClose.countDown()
            pA.close()
        }

        // B) Поздний HostKeyMismatch из A ДО принятия соединения B -> атомарно останавливает B и закрывает его соединение
        val macB = newMac()
        val phoneB = ecKeyPair().also { macB.allowed += ecOpenSsh(it) }
        val aHeldBeforeMismatch = CountDownLatch(1)
        val releaseAMismatch = CountDownLatch(1)
        val bHeldBeforeReturn = CountDownLatch(1)
        val releaseBReturn = CountDownLatch(1)
        val callsB = AtomicInteger()
        val bConnRef = AtomicReference<HostConnection?>(null)
        val pB = PresentStream(
            connect = {
                when (callsB.incrementAndGet()) {
                    1 -> {
                        aHeldBeforeMismatch.countDown()
                        assertTrue(releaseAMismatch.await(5, TimeUnit.SECONDS))
                        throw HostKeyMismatch(UiText.raw("mismatch"), "SHA256:bad")
                    }
                    else -> {
                        val c = HostConnection.open("127.0.0.1", macB.port, "me", HostCheck.Pinned(macB.hostKeyLine), HostConnection.Auth.Key(phoneB))
                        bConnRef.set(c)
                        bHeldBeforeReturn.countDown()
                        assertTrue(releaseBReturn.await(5, TimeUnit.SECONDS))
                        c
                    }
                }
            },
            session = "S2",
            pane = paneId,
            backoffMs = { 20 },
        )
        try {
            pB.start()
            assertTrue(aHeldBeforeMismatch.await(5, TimeUnit.SECONDS))
            pB.retryAuth()
            assertTrue(bHeldBeforeReturn.await(5, TimeUnit.SECONDS))
            // A публикует mismatch ДО того, как B вернул connect() и принял соединение
            releaseAMismatch.countDown()
            waitUntil(msg = "late mismatch from A latched ENDED") {
                pB.link.value == PresentStream.Link.ENDED && pB.authFailure.value?.stop == CatalogStream.StopReason.HOST_KEY_CHANGED
            }
            releaseBReturn.countDown()
            waitUntil(msg = "B's unadopted connection closed") { !bConnRef.get()!!.isAlive() }
            assertEquals(PresentStream.Link.ENDED, pB.link.value)
            pB.retryAuth()
            assertEquals("zero extra dials after mismatch", 2, callsB.get())
        } finally {
            releaseAMismatch.countDown()
            releaseBReturn.countDown()
            pB.close()
        }

        // C) Поздний HostKeyMismatch из A ПОСЛЕ того, как B уже стал LIVE -> атомарно закрывает B и фиксирует ENDED
        val macC = newMac()
        val phoneC = ecKeyPair().also { macC.allowed += ecOpenSsh(it) }
        val aHeldC = CountDownLatch(1)
        val releaseAC = CountDownLatch(1)
        val callsC = AtomicInteger()
        val bConnC = AtomicReference<HostConnection?>(null)
        val pC = PresentStream(
            connect = {
                if (callsC.incrementAndGet() == 1) {
                    aHeldC.countDown()
                    assertTrue(releaseAC.await(5, TimeUnit.SECONDS))
                    throw HostKeyMismatch(UiText.raw("mismatch"), "SHA256:bad")
                }
                HostConnection.open("127.0.0.1", macC.port, "me", HostCheck.Pinned(macC.hostKeyLine), HostConnection.Auth.Key(phoneC))
                    .also { bConnC.set(it) }
            },
            session = "S3",
            pane = paneId,
            backoffMs = { 20 },
        )
        try {
            pC.start()
            assertTrue(aHeldC.await(5, TimeUnit.SECONDS))
            pC.retryAuth()
            waitUntil(msg = "B live before A's late mismatch") { pC.link.value == PresentStream.Link.LIVE }
            releaseAC.countDown()
            waitUntil(msg = "late mismatch retires live B to ENDED") {
                pC.link.value == PresentStream.Link.ENDED && pC.authFailure.value?.stop == CatalogStream.StopReason.HOST_KEY_CHANGED
            }
            waitUntil(msg = "live B's transport closed on late mismatch") { !bConnC.get()!!.isAlive() }
            pC.retryAuth()
            assertEquals("zero extra dials after mismatch", 2, callsC.get())
        } finally {
            releaseAC.countDown()
            pC.close()
        }
    }

    @Test
    fun hostConnectionRespectsSingleDeadlinePreservesInterruptionAndRejectsLateSilentBannerHandoff() {
        val v6 = java.net.InetAddress.getByName("2001:db8::1")
        val v4 = java.net.InetAddress.getByName("192.0.2.1")

        // 1) Прерывание во время stagger: сохраняет флаг interrupt, не запускает второе семейство, закрывает первый сокет
        run {
            val firstStarted = CountDownLatch(1)
            val firstClosed = CountDownLatch(1)
            val launchedCount = AtomicInteger()
            val ref = AtomicReference<Socket?>(null)
            val err = AtomicReference<Throwable?>(null)
            val flagPreserved = AtomicBoolean(false)
            val t = thread {
                try {
                    HostConnection.openSocket(
                        addresses = listOf(v6, v4),
                        port = 22,
                        connectTimeoutMs = 5_000,
                        ref = ref,
                        staggerMs = 5_000L,
                        socketFactory = {
                            val idx = launchedCount.incrementAndGet()
                            object : Socket() {
                                val hold = CountDownLatch(1)
                                override fun connect(endpoint: java.net.SocketAddress, timeout: Int) {
                                    if (idx == 1) firstStarted.countDown()
                                    hold.await(timeout.toLong(), TimeUnit.MILLISECONDS)
                                    throw java.net.SocketTimeoutException("stalled")
                                }
                                override fun close() {
                                    hold.countDown()
                                    if (idx == 1) firstClosed.countDown()
                                }
                            }
                        },
                    )
                } catch (e: Throwable) {
                    err.set(e)
                    flagPreserved.set(Thread.currentThread().isInterrupted)
                }
            }
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS))
            t.interrupt()
            t.join(5_000)
            assertTrue("interruption during stagger must throw InterruptedIOException: ${err.get()}", err.get() is java.io.InterruptedIOException)
            assertTrue("interrupt flag must be preserved", flagPreserved.get())
            assertEquals("second family must NOT launch after interruption", 1, launchedCount.get())
            assertTrue("first socket must be closed", firstClosed.await(3, TimeUnit.SECONDS))
            assertEquals(null, ref.get())
        }

        // 2) Прерывание между выбором победителя и handoff: закрывает победивший сокет, сохраняет interrupt, ref == null
        run {
            val server = java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
            val accepted = AtomicReference<Socket?>(null)
            val acceptor = thread(isDaemon = true) { accepted.set(runCatching { server.accept() }.getOrNull()) }
            val winnerClosed = CountDownLatch(1)
            val ref = AtomicReference<Socket?>(null)
            val err = AtomicReference<Throwable?>(null)
            val flagPreserved = AtomicBoolean(false)
            val t = thread {
                try {
                    HostConnection.openSocket(
                        addresses = listOf(java.net.InetAddress.getByName("127.0.0.1")),
                        port = server.localPort,
                        connectTimeoutMs = 5_000,
                        ref = ref,
                        socketFactory = {
                            object : Socket() {
                                private val real = Socket()
                                override fun connect(endpoint: java.net.SocketAddress, timeout: Int) = real.connect(endpoint, timeout)
                                override fun close() { runCatching { real.close() }; winnerClosed.countDown() }
                            }
                        },
                        onBeforeHandoff = { Thread.currentThread().interrupt() },
                    )
                } catch (e: Throwable) {
                    err.set(e)
                    flagPreserved.set(Thread.currentThread().isInterrupted)
                }
            }
            try {
                t.join(5_000)
                acceptor.join(2_000)
                assertTrue("interruption before handoff must throw InterruptedIOException: ${err.get()}", err.get() is java.io.InterruptedIOException)
                assertTrue("interrupt flag must be preserved", flagPreserved.get())
                assertTrue("elected winner socket must be closed on abort", winnerClosed.await(3, TimeUnit.SECONDS))
                assertEquals(null, ref.get())
            } finally {
                runCatching { accepted.get()?.close() }
                runCatching { server.close() }
            }
        }

        // 3) Одноадресный путь при прерывании: немедленно просыпается, закрывает сокет, сохраняет interrupt
        run {
            val started = CountDownLatch(1)
            val closed = CountDownLatch(1)
            val ref = AtomicReference<Socket?>(null)
            val err = AtomicReference<Throwable?>(null)
            val flagPreserved = AtomicBoolean(false)
            val t = thread {
                try {
                    HostConnection.openSocket(
                        addresses = listOf(v4),
                        port = 22,
                        connectTimeoutMs = 5_000,
                        ref = ref,
                        socketFactory = {
                            object : Socket() {
                                val hold = CountDownLatch(1)
                                override fun connect(endpoint: java.net.SocketAddress, timeout: Int) {
                                    started.countDown()
                                    hold.await(timeout.toLong(), TimeUnit.MILLISECONDS)
                                    throw java.net.SocketTimeoutException("stalled")
                                }
                                override fun close() { hold.countDown(); closed.countDown() }
                            }
                        },
                    )
                } catch (e: Throwable) {
                    err.set(e)
                    flagPreserved.set(Thread.currentThread().isInterrupted)
                }
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            t.interrupt()
            t.join(5_000)
            assertTrue("single-address interruption must throw InterruptedIOException: ${err.get()}", err.get() is java.io.InterruptedIOException)
            assertTrue(flagPreserved.get())
            assertTrue("single-address socket closed", closed.await(3, TimeUnit.SECONDS))
            assertEquals(null, ref.get())
        }

        // 4) Разрешение/дозвон, исчерпавшие дедлайн перед молчаливым SSH-пиром, НЕ отдают сокет в чтение баннера sshlib
        run {
            val silentPeer = java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
            val accepted = CopyOnWriteArrayList<Socket>()
            val acceptor = thread(isDaemon = true) {
                while (!silentPeer.isClosed) {
                    val s = runCatching { silentPeer.accept() }.getOrNull() ?: break
                    accepted += s
                }
            }
            val phone = ecKeyPair()
            try {
                // 4a) Медленный resolver исчерпал дедлайн -> SocketTimeoutException без подключения к молчаливому пиру
                val t0 = System.nanoTime()
                try {
                    HostConnection.openInternal(
                        host = "silent.example",
                        port = silentPeer.localPort,
                        user = "me",
                        check = HostCheck.Fingerprints(listOf("SHA256:any")),
                        auth = HostConnection.Auth.Key(phone),
                        connectTimeoutMs = 80,
                        resolver = {
                            CountDownLatch(1).await(130, TimeUnit.MILLISECONDS)
                            listOf(java.net.InetAddress.getByName("127.0.0.1"))
                        },
                    )
                    fail("expected SocketTimeoutException after slow resolve")
                } catch (_: java.net.SocketTimeoutException) {
                    // ожидаемо
                }
                assertTrue("must not enter silent SSH banner read", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0) < 1_000)
                assertEquals("zero sockets opened after resolve consumed deadline", 0, accepted.size)

                // 4b) Дедлайн исчерпан между выбором победителя и handoff -> сокет закрыт до возврата из ProxyData!
                val t1 = System.nanoTime()
                try {
                    HostConnection.openInternal(
                        host = "silent.example",
                        port = silentPeer.localPort,
                        user = "me",
                        check = HostCheck.Fingerprints(listOf("SHA256:any")),
                        auth = HostConnection.Auth.Key(phone),
                        connectTimeoutMs = 80,
                        resolver = { listOf(java.net.InetAddress.getByName("127.0.0.1")) },
                        onBeforeHandoff = { CountDownLatch(1).await(130, TimeUnit.MILLISECONDS) },
                    )
                    fail("expected SocketTimeoutException when deadline expired before handoff")
                } catch (_: java.net.SocketTimeoutException) {
                    // ожидаемо
                }
                assertTrue("late handoff rejected promptly before SSH banner read", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t1) < 1_000)
            } finally {
                accepted.forEach { runCatching { it.close() } }
                runCatching { silentPeer.close() }
                acceptor.join(2_000)
            }
        }
    }

    @Test
    fun panePagesReloadWakesJoinedWaitersImmediatelyAndTerminalCloseRetiresTransport() {
        val mac = newMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val backend = java.net.ServerSocket(0, 16, java.net.InetAddress.getByName("127.0.0.1"))
        val backendThread = thread(isDaemon = true) {
            while (!backend.isClosed) {
                val sock = runCatching { backend.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    sock.use {
                        val req = it.getInputStream().bufferedReader().readLine() ?: return@use
                        val body = "ok:$req"
                        it.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body".toByteArray())
                        it.getOutputStream().flush()
                    }
                }
            }
        }

        // Часть A: 3 сокета встают за удерживаемым A -> Reload МГНОВЕННО будит ожидающих #2 и #3, B обслуживает HTTP 200,
        // пока A всё ещё висит, затем A возвращает позднее соединение и оно закрывается (не принимается).
        val aEntered = CountDownLatch(1)
        val releaseA = CountDownLatch(1)
        val lateAConn = AtomicReference<HostConnection?>(null)
        val dials = AtomicInteger()
        val pages = PanePages(
            connect = {
                if (dials.incrementAndGet() == 1) {
                    aEntered.countDown()
                    assertTrue(releaseA.await(5, TimeUnit.SECONDS))
                    HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
                        .also { lateAConn.set(it) }
                } else {
                    HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
                }
            },
            send = {},
        )
        try {
            assertTrue(pages.openLink("http://127.0.0.1:${backend.localPort}/a"))
            val fwdPort = URI(pages.shown.value.single().forward!!.url).port
            val twoJoined = CountDownLatch(2)
            pages.onDialJoined = { twoJoined.countDown() }
            val joinedDone = CountDownLatch(2)
            val leaderDone = CountDownLatch(1)
            val leaderThread = thread {
                try {
                    Socket("127.0.0.1", fwdPort).use { s ->
                        s.soTimeout = 5_000
                        s.getOutputStream().write("GET /leader HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
                        s.getOutputStream().flush()
                        runCatching { s.getInputStream().readBytes() }
                    }
                } finally {
                    leaderDone.countDown()
                }
            }
            assertTrue("dial A entered", aEntered.await(5, TimeUnit.SECONDS))
            val joinedThreads = (1..2).map { idx ->
                thread {
                    try {
                        Socket("127.0.0.1", fwdPort).use { s ->
                            s.soTimeout = 5_000
                            s.getOutputStream().write("GET /j$idx HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
                            s.getOutputStream().flush()
                            runCatching { s.getInputStream().readBytes() }
                        }
                    } finally {
                        joinedDone.countDown()
                    }
                }
            }
            assertTrue("both concurrent sockets joined held PendingDial A", twoJoined.await(5, TimeUnit.SECONDS))
            assertEquals(1, dials.get())
            pages.resetAuthForRetry()
            assertTrue("joined waiters must wake immediately on Reload BEFORE A finishes!", joinedDone.await(3, TimeUnit.SECONDS))

            // Новый запрос B успешно обслуживается, пока A всё ещё удерживается!
            val bReply = Socket("127.0.0.1", fwdPort).use { s ->
                s.soTimeout = 5_000
                s.getOutputStream().write("GET /b HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
                s.getOutputStream().flush()
                s.getInputStream().readBytes().toString(Charsets.UTF_8)
            }
            assertTrue("B must serve 200 OK while A is still held: $bReply", bReply.contains("200 OK"))

            // Отпускаем A: его поздний вход либо прерван DialAbort до открытия сокета, либо закрыт при отказе принятия!
            releaseA.countDown()
            assertTrue(leaderDone.await(5, TimeUnit.SECONDS))
            leaderThread.join(3_000)
            joinedThreads.forEach { it.join(3_000) }
            waitUntil(msg = "late superseded connection from A aborted or closed") {
                val c = lateAConn.get()
                c == null || !c.isAlive()
            }
        } finally {
            releaseA.countDown()
            pages.close()
        }

        // Часть B: PresentStream.close() вызывает финальный pages.close(), закрывая принятый транспорт и отвергая поздний вход!
        val adoptedConn = AtomicReference<HostConnection?>(null)
        val ps = PresentStream(
            connect = {
                HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
                    .also { adoptedConn.compareAndSet(null, it) }
            },
            session = "S-CLOSE",
            pane = "11111111-1111-1111-1111-111111111111",
        )
        try {
            assertTrue(ps.pages.openLink("http://127.0.0.1:${backend.localPort}/live"))
            val pPort = URI(ps.pages.shown.value.single().forward!!.url).port
            val ok = Socket("127.0.0.1", pPort).use { s ->
                s.soTimeout = 5_000
                s.getOutputStream().write("GET /live HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
                s.getOutputStream().flush()
                s.getInputStream().readBytes().toString(Charsets.UTF_8)
            }
            assertTrue(ok.contains("200 OK"))
            assertTrue("adopted page connection initially alive", adoptedConn.get()!!.isAlive())

            ps.close()
            waitUntil(msg = "PresentStream.close() must close adopted PanePages transport") { !adoptedConn.get()!!.isAlive() }
        } finally {
            ps.close()
        }

        // И позднее принятие соединения после PresentStream.close() отклоняется с немедленным закрытием сокета
        val heldEnter = CountDownLatch(1)
        val releaseLate = CountDownLatch(1)
        val lateConn = AtomicReference<HostConnection?>(null)
        val psLate = PresentStream(
            connect = {
                heldEnter.countDown()
                assertTrue(releaseLate.await(5, TimeUnit.SECONDS))
                HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
                    .also { lateConn.set(it) }
            },
            session = "S-LATE",
            pane = "11111111-1111-1111-1111-111111111111",
        )
        try {
            assertTrue(psLate.pages.openLink("http://127.0.0.1:${backend.localPort}/late"))
            val lPort = URI(psLate.pages.shown.value.single().forward!!.url).port
            val reqThread = thread {
                Socket("127.0.0.1", lPort).use { s ->
                    s.soTimeout = 5_000
                    s.getOutputStream().write("GET /late HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
                    s.getOutputStream().flush()
                    runCatching { s.getInputStream().readBytes() }
                }
            }
            assertTrue(heldEnter.await(5, TimeUnit.SECONDS))
            psLate.close()
            releaseLate.countDown()
            reqThread.join(5_000)
            waitUntil(msg = "late page connection aborted or closed after PresentStream.close()") {
                val c = lateConn.get()
                c == null || !c.isAlive()
            }
        } finally {
            releaseLate.countDown()
            psLate.close()
            runCatching { backend.close() }
            backendThread.join(2_000)
        }
    }

    @Test
    fun foregroundPinDeclineAcrossResumeParksBothCatalogAndAwayProbeWithoutRedial() {
        // Часть A: фоновый дозвон каталога задержан ДО signWithGate -> приложение возвращается (RESUMED) ->
        // пользователь осознанно отклоняет PIN на экране -> каталог паркуется БЕЗ второго дозвона!
        val gateA = PresenceGate(waitMs = 5_000)
        gateA.asker = null
        val beforeSignA = CountDownLatch(1)
        val releaseSignA = CountDownLatch(1)
        val parkedA = CountDownLatch(1)
        val dialsA = AtomicInteger()
        val promptsA = AtomicInteger()
        val hubA = CatalogHub { c -> CatalogStream(c, backoffMs = { 20 }).also { it.onParked = { parkedA.countDown() } } }
        val streamA = hubA.acquire("fg-decline-catalog") {
            dialsA.incrementAndGet()
            beforeSignA.countDown()
            assertTrue(releaseSignA.await(5, TimeUnit.SECONDS))
            signWithGate(
                gate = gateA,
                onMainThread = false,
                sign = { throw IOException("should not reach sign after foreground decline") },
                isInvalidated = { false },
                isAuthFailure = { true },
            )
        }.also { streams += it }

        assertTrue("background-started dial held before signing", beforeSignA.await(5, TimeUnit.SECONDS))
        // Возврат в приложение (RESUMED): rearmEpoch растёт и ставится foreground asker, отклоняющий PIN
        gateA.asker = { done -> promptsA.incrementAndGet(); done(false); true }
        hubA.rearmPresence()
        // Отпускаем дозвон: он показывает PIN, пользователь его отклоняет -> обязан припарковаться БЕЗ нового дозвона!
        releaseSignA.countDown()
        assertTrue("catalog must park after deliberate foreground PIN decline", parkedA.await(5, TimeUnit.SECONDS))
        val stA = streamA.state.value.status
        assertTrue("expected Refused(PRESENCE_NEEDED), got $stA", stA is CatalogStream.Status.Refused && stA.stop == CatalogStream.StopReason.PRESENCE_NEEDED)
        assertEquals("foreground decline across RESUME must NOT authorize a second SSH dial", 1, dialsA.get())
        assertEquals(1, promptsA.get())
        hubA.release("fg-decline-catalog", streamA)

        // Часть B: фоновая away-проба задержана ДО signWithGate -> возврат в RESUMED -> осознанный отказ PIN ->
        // каталог паркуется БЕЗ автоматического перезапуска!
        val mac = newMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val gateB = PresenceGate(waitMs = 5_000)
        gateB.asker = null
        val probeBeforeSign = CountDownLatch(1)
        val releaseProbeSign = CountDownLatch(1)
        val parkedB = CountDownLatch(1)
        val catalogDialsB = AtomicInteger()
        val probeDialsB = AtomicInteger()
        val hubB = CatalogHub { c -> CatalogStream(c, backoffMs = { 20 }).also { it.onParked = { parkedB.countDown() } } }
        val streamB = hubB.acquire("fg-decline-away") {
            catalogDialsB.incrementAndGet()
            HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
        }.also { streams += it }
        waitUntil(msg = "streamB live") { streamB.state.value.status == CatalogStream.Status.Live && streamB.state.value.fresh }

        val watchB = HostWatch(
            connect = {
                probeDialsB.incrementAndGet()
                probeBeforeSign.countDown()
                assertTrue(releaseProbeSign.await(5, TimeUnit.SECONDS))
                signWithGate(
                    gate = gateB,
                    onMainThread = false,
                    sign = { throw IOException("should not reach sign") },
                    isInvalidated = { false },
                    isAuthFailure = { true },
                )
            },
            onAlert = {},
            awayEveryMs = 20,
            acquire = { streamB },
            release = {},
        ).also { watches += it; it.start() }

        val item = streamB.state.value.rows.filterIsInstance<SessionRow.Item>().first().session
        val epoch = "D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity"
        val blockedDelta = """{"frame":{"epoch":"$epoch","kind":"session.changed","rev":3,"session":{"id":"${item.id}","name":"${item.name}","primary":"${item.primary}","lifecycle":"live","status":{"state":"blocked"}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}"""
        mac.catalogOut!!(blockedDelta)
        assertTrue("away probe held before signing", probeBeforeSign.await(5, TimeUnit.SECONDS))

        // Пользователь возвращается в RESUMED, затем осознанно отклоняет PIN в away-пробе
        gateB.asker = { done -> done(false); true }
        hubB.rearmPresence()
        releaseProbeSign.countDown()
        assertTrue("away probe foreground PIN decline must park catalog without redial", parkedB.await(5, TimeUnit.SECONDS))
        val stB = streamB.state.value.status
        assertTrue("expected Refused(PRESENCE_NEEDED), got $stB", stB is CatalogStream.Status.Refused && stB.stop == CatalogStream.StopReason.PRESENCE_NEEDED)
        assertEquals("catalog must NOT redial after foreground PIN decline in away probe", 1, catalogDialsB.get())
        assertEquals(1, probeDialsB.get())
        watchB.stop()
        hubB.release("fg-decline-away", streamB)
    }

    @Test
    fun paneControllerDelayedRedrawNeverTargetsReplacementAttachOrTriggersStaleReprint() {
        val mac = newMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val pane = CatalogPane(
            "11111111-1111-1111-1111-111111111111",
            "agterm-11111111111111111111111111111111",
            CatalogEndpoint("/Applications/agterm.app/Contents/MacOS/zmx", "/Users/me/zmx"),
        )
        val redrawChecks = CopyOnWriteArrayList<Boolean>()
        val controller = PaneController(
            connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
            pane = pane,
            agent = true,
            presenceEveryMs = 5_000,
            redrawDelayMs = 150,
            backoffMs = { 20 },
        )
        val attachCount = AtomicInteger()
        controller.onRedraw = { stillCurrent ->
            redrawChecks += stillCurrent()
        }
        controller.start(80, 24, object : com.termux.terminal.RemotePty.Sink {
            override fun onBytes(data: ByteArray, count: Int) {
                val chunk = String(data, 0, count, Charsets.UTF_8)
                Regex("\u001b]2;zmx-role;([^\u001b]*)\u001b\\\\").find(chunk)?.let {
                    attachCount.incrementAndGet()
                    controller.onRoleReport(it.groupValues[1])
                }
            }
            override fun onExit(code: Int) {}
        })
        try {
            waitUntil(msg = "attach A live") { controller.state.value == PaneController.Phase.Live && attachCount.get() == 1 }
            // Сразу заменяем attach A на B (через takeBack) ДО того, как сработает отложенная перерисовка A (150 мс)
            controller.takeBack()
            waitUntil(msg = "attach B live") { attachCount.get() >= 2 && controller.state.value == PaneController.Phase.Live }
            // Ждём срабатывания перерисовки B (ровно один Ctrl+L — от B, но не от A!)
            assertEquals("only attach B's redraw Ctrl+L may arrive", 0x0c, mac.attachInput.poll(3, TimeUnit.SECONDS))
            // Убеждаемся, что второго (лишнего) Ctrl+L от старого attach A нет
            assertEquals("stale attach A must not send a second Ctrl+L to B", null, mac.attachInput.poll(250, TimeUnit.MILLISECONDS))
            assertEquals("only attach B may invoke live onRedraw", listOf(true), redrawChecks.toList())
        } finally {
            controller.close()
        }
    }

    @Test
    fun hostWatchTwoAlertBatchStopsSecondAlertWhenResolvedAndPreservesEpisodeForReplacement() {
        val epoch = "D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity"
        val win = "7AD05211-9E89-434B-BA33-41F431BE096D"
        val twoBlocked = """{"frame":{"kind":"snapshot","snapshot":{"catalogID":"$win","epoch":"$epoch","rev":5,"versions":{"catalog":1,"live":true,"protocol":1,"server":"0.47.2","statusSince":true,"windows":true},"workspaces":[{"id":"W1","name":"Work","sessions":[""" +
            """{"id":"S1","name":"one","primary":"p1","lifecycle":"live","status":{"state":"blocked"}},""" +
            """{"id":"S2","name":"two","primary":"p2","lifecycle":"live","status":{"state":"blocked"}}""" +
            """],"tint":""}]}},"kind":"catalog.window","window":"$win"}"""
        val s2Resolved = """{"frame":{"epoch":"$epoch","kind":"session.changed","rev":6,"session":{"id":"S2","name":"two","primary":"p2","lifecycle":"live","status":{"state":"active"}}},"kind":"catalog.window","window":"$win"}"""

        // Часть A: батч из 2 уведомлений (S1, S2) -> удерживаем первый onAlert(S1) -> мак снимает S2 на ТОЙ ЖЕ попытке ->
        // отпускаем S1 -> S2 НЕ должен публиковаться и НЕ должен попасть в onSettled!
        run {
            val mac = newMac()
            val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
            val stream = CatalogStream(
                connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
                backoffMs = { 20 },
            ).also { streams += it; it.start() }
            waitUntil(msg = "live") { stream.state.value.status == CatalogStream.Status.Live && stream.state.value.fresh }

            val firstAlertHeld = CountDownLatch(1)
            val releaseFirst = CountDownLatch(1)
            val alerts = CopyOnWriteArrayList<dev.agdroid.core.AlertRules.Alert>()
            val settledAfterResolve = CopyOnWriteArrayList<Set<String>>()
            val resolvedFlag = AtomicBoolean(false)
            val settledPost = CountDownLatch(1)
            val watch = HostWatch(
                connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
                onAlert = { a ->
                    alerts += a
                    if (a.sessionId == "S1") {
                        firstAlertHeld.countDown()
                        assertTrue(releaseFirst.await(5, TimeUnit.SECONDS))
                    }
                },
                assumeAway = true,
                awayEveryMs = 5_000,
                acquire = { stream },
                release = {},
                onSettled = { s ->
                    if (resolvedFlag.get()) {
                        settledAfterResolve += s
                        if (s == setOf("S1")) settledPost.countDown()
                    }
                },
            ).also { watches += it; it.start() }

            mac.catalogOut!!(twoBlocked)
            assertTrue("first alert S1 held in onAlert", firstAlertHeld.await(5, TimeUnit.SECONDS))
            val revBeforeResolve = stream.state.value.revision
            mac.catalogOut!!(s2Resolved)
            waitUntil(msg = "next catalog revision resolved S2") { stream.state.value.revision > revBeforeResolve }
            resolvedFlag.set(true)
            releaseFirst.countDown()
            assertTrue("post-resolve settlement delivered only S1", settledPost.await(5, TimeUnit.SECONDS))
            assertEquals("second alert S2 must NOT post after same-attempt resolution", listOf("S1"), alerts.map { it.sessionId })
            assertTrue("settled must not claim S2 still waits: $settledAfterResolve", settledAfterResolve.none { "S2" in it })
            watch.stop()
        }

        // Часть B: батч из 2 уведомлений на A -> удерживаем onAlert(S1) -> заменяем A на B с тем же S2 ->
        // отпускаем A -> A не съедает эпизод S2, B доставляет уведомление S2!
        run {
            val mac = newMac()
            val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
            val stream = CatalogStream(
                connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
                backoffMs = { 20 },
            ).also { streams += it; it.start() }
            waitUntil(msg = "A live") { stream.state.value.status == CatalogStream.Status.Live && stream.state.value.fresh }
            val attemptA = stream.state.value.attemptId

            val firstHeld = CountDownLatch(1)
            val releaseFirst = CountDownLatch(1)
            val holdOnce = AtomicBoolean(true)
            val alerts = CopyOnWriteArrayList<Pair<Long, String>>()
            val watch = HostWatch(
                connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
                onAlert = { a ->
                    val att = stream.state.value.attemptId
                    alerts += att to a.sessionId
                    if (a.sessionId == "S1" && holdOnce.compareAndSet(true, false)) {
                        firstHeld.countDown()
                        assertTrue(releaseFirst.await(5, TimeUnit.SECONDS))
                    }
                },
                assumeAway = true,
                awayEveryMs = 5_000,
                acquire = { stream },
                release = {},
            ).also { watches += it; it.start() }

            mac.catalogOut!!(twoBlocked)
            assertTrue(firstHeld.await(5, TimeUnit.SECONDS))
            stream.retryNow()
            waitUntil(msg = "B live") { stream.state.value.status == CatalogStream.Status.Live && stream.state.value.fresh && stream.state.value.attemptId > attemptA }
            val attemptB = stream.state.value.attemptId
            mac.catalogOut!!(twoBlocked)
            waitUntil(msg = "B has S2 waiting") { stream.state.value.rows.filterIsInstance<SessionRow.Item>().any { it.session.id == "S2" && it.session.needsYou } }
            releaseFirst.countDown()
            waitUntil(msg = "replacement B delivers S2 alert") { alerts.any { it.first == attemptB && it.second == "S2" } }
            assertEquals("S2 must be delivered once (for B, never consumed by retired A)", 1, alerts.count { it.second == "S2" })
            watch.stop()
        }
    }

    @Test
    fun presenceLifecycleScopedAttemptsPreventStaleCancelFromKillingNewPromptAndQueuedPauseIsNoForeground() {
        // Часть A: A открыт -> Home -> Resume -> Retry отменяет ожидание A и запускает B ->
        // поздняя отмена A (systemCancel=true) НЕ отменяет B и НЕ вызывает лишний rearm; B завершается GRANTED с 0 лишних дозвонов!
        run {
            val gate = PresenceGate(waitMs = 5_000)
            val dials = AtomicInteger()
            val worker1Exited = CountDownLatch(1)
            val hub = CatalogHub { c ->
                CatalogStream(c, backoffMs = { 20 }).also { s ->
                    s.onWorkerExit = { gen -> if (gen == 1L) worker1Exited.countDown() }
                }
            }
            val lifecycle = dev.agdroid.ui.PresenceLifecycle(gate, hub) { false }
            val resumed = AtomicBoolean(true)
            val callbacks = CopyOnWriteArrayList<dev.agdroid.ui.PresenceLifecycle.PromptCallback>()
            val shownA = CountDownLatch(1)
            val shownB = CountDownLatch(1)
            val asker: ((PresenceGate.Outcome) -> Unit) -> Boolean = { done ->
                lifecycle.dispatchPrompt(
                    isResumed = { resumed.get() },
                    postToMain = { it() },
                    show = { finish ->
                        callbacks += finish
                        if (callbacks.size == 1) shownA.countDown() else shownB.countDown()
                    },
                    done = done,
                )
            }
            lifecycle.onResume(asker)

            val mac = newMac()
            val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
            val stream = hub.acquire("scoped-prompt") {
                val n = dials.incrementAndGet()
                if (n == 2) assertTrue("worker #1 abandons A before B enters gate", worker1Exited.await(5, TimeUnit.SECONDS))
                val out = gate.awaitOutcome(reuseFresh = true)
                if (out != PresenceGate.Outcome.GRANTED) throw PresenceNeeded(noForeground = out == PresenceGate.Outcome.NO_FOREGROUND)
                HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
            }.also { streams += it }

            assertTrue("prompt A shown", shownA.await(5, TimeUnit.SECONDS))
            // Home -> Resume, затем Retry отменяет старое ожидание A (прерывая его) и запускает B
            resumed.set(false)
            lifecycle.onPause(asker)
            lifecycle.onStop()
            lifecycle.onStart()
            resumed.set(true)
            lifecycle.onResume(asker)
            lifecycle.retryHost(stream)
            assertTrue("prompt B shown", shownB.await(5, TimeUnit.SECONDS))
            assertEquals(2, callbacks.size)

            // Поздняя отмена A (systemCancel=true): НЕ должна трогать B и НЕ должна делать лишний rearm/dial!
            val dialsBeforeLateA = dials.get()
            callbacks[0].invoke(false, systemCancel = true)
            // B успешно подтверждается пользователем -> каталог становится Live без лишнего дозвона!
            callbacks[1].invoke(true)
            waitUntil(msg = "catalog live from B's grant") { stream.state.value.status == CatalogStream.Status.Live }
            assertEquals("late A cancel must not cause extra catalog redial", dialsBeforeLateA, dials.get())
            hub.release("scoped-prompt", stream)
        }

        // Часть B: поставленный в очередь запуск окна отклонён ПОСЛЕ onPause, но ДО onStop ->
        // доставляет NO_FOREGROUND (не DECLINED!), поэтому возврат в RESUMED будит каталог на том же возврате!
        run {
            val gate = PresenceGate(waitMs = 5_000)
            val mac = newMac()
            val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
            val dials = AtomicInteger()
            val queued = AtomicReference<(() -> Unit)?>(null)
            val queuedLatch = CountDownLatch(1)
            val beforeOutcome = CountDownLatch(1)
            val releaseOutcome = CountDownLatch(1)
            val onceOutcome = AtomicBoolean(true)
            val hub = CatalogHub { c ->
                CatalogStream(c, backoffMs = { 20 }).also { s ->
                    s.onBeforePublishOutcome = {
                        if (onceOutcome.compareAndSet(true, false)) {
                            beforeOutcome.countDown()
                            assertTrue(releaseOutcome.await(5, TimeUnit.SECONDS))
                        }
                    }
                }
            }
            val lifecycle = dev.agdroid.ui.PresenceLifecycle(gate, hub) { false }
            val resumed = AtomicBoolean(true)
            val asker: ((PresenceGate.Outcome) -> Unit) -> Boolean = { done ->
                lifecycle.dispatchPrompt(
                    isResumed = { resumed.get() },
                    postToMain = { block ->
                        if (queued.compareAndSet(null, block)) queuedLatch.countDown()
                        else block()
                    },
                    show = { finish -> finish(true) },
                    done = done,
                )
            }
            lifecycle.onResume(asker)

            val stream = hub.acquire("queued-pause") {
                dials.incrementAndGet()
                signWithGate(
                    gate = gate,
                    onMainThread = false,
                    sign = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
                    isInvalidated = { false },
                    isAuthFailure = { true },
                )
            }.also { streams += it }

            assertTrue("prompt runnable queued", queuedLatch.await(5, TimeUnit.SECONDS))
            // Activity получает ON_PAUSE (НЕ ON_STOP!), затем выполняется runnable из очереди -> НЕ должно записывать DECLINED!
            resumed.set(false)
            lifecycle.onPause(asker)
            queued.get()!!.invoke()
            assertTrue("refusal reached beforeOutcome with noForeground=true", beforeOutcome.await(5, TimeUnit.SECONDS))
            // Теперь Activity возвращается (onStop -> onStart -> onResume), затем отпускаем отказ -> должен разбудить сам!
            lifecycle.onStop()
            lifecycle.onStart()
            resumed.set(true)
            lifecycle.onResume(asker)
            releaseOutcome.countDown()
            waitUntil(msg = "queued-during-pause refusal must recover to Live on Resume") {
                stream.state.value.status == CatalogStream.Status.Live
            }
            assertEquals(2, dials.get())
            hub.release("queued-pause", stream)
        }
    }

    @Test
    fun presentStreamCloseRetiresPageWaitersAndBlocksLateLinksBeforeGracefulOutputFlushes() {
        val mac = newMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val paneId = "11111111-1111-1111-1111-111111111111"
        val pageDialHeld = CountDownLatch(1)
        val releasePageDial = CountDownLatch(1)
        val gracefulWriteHeld = CountDownLatch(1)
        val releaseGracefulWrite = CountDownLatch(1)
        val connects = AtomicInteger()

        val present = PresentStream(
            connect = {
                val n = connects.incrementAndGet()
                if (n == 1) {
                    HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
                } else {
                    pageDialHeld.countDown()
                    assertTrue(releasePageDial.await(5, TimeUnit.SECONDS))
                    HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
                }
            },
            session = "S-CLOSE-LIVE",
            pane = paneId,
        )
        present.onBeforeCloseGracefulWrite = {
            gracefulWriteHeld.countDown()
            assertTrue(releaseGracefulWrite.await(5, TimeUnit.SECONDS))
        }
        try {
            present.start()
            waitUntil(msg = "presentation live") { present.link.value == PresentStream.Link.LIVE }
            present.setLeading(true)
            mac.awaitPresent { it.contains("\"lead.report\"") }

            // Открываем проброс и ставим 2-й сокет в очередь за удерживаемым page-дозвоном
            assertTrue(present.pages.openLink("http://127.0.0.1:18080/a"))
            val fwdPort = URI(present.pages.shown.value.single().forward!!.url).port
            val joined = CountDownLatch(1)
            present.pages.onDialJoined = { joined.countDown() }
            val waiterReturned = CountDownLatch(1)
            val leaderThread = thread {
                Socket("127.0.0.1", fwdPort).use { s ->
                    s.soTimeout = 5_000
                    s.getOutputStream().write("GET /1 HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
                    s.getOutputStream().flush()
                    runCatching { s.getInputStream().readBytes() }
                }
            }
            assertTrue(pageDialHeld.await(5, TimeUnit.SECONDS))
            val waiterThread = thread {
                try {
                    Socket("127.0.0.1", fwdPort).use { s ->
                        s.soTimeout = 5_000
                        s.getOutputStream().write("GET /2 HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
                        s.getOutputStream().flush()
                        runCatching { s.getInputStream().readBytes() }
                    }
                } finally {
                    waiterReturned.countDown()
                }
            }
            assertTrue("waiter joined held page dial", joined.await(5, TimeUnit.SECONDS))

            // Закрываем терминал: graceful write презентации УДЕРЖИВАЕТСЯ, но waiter ДОЛЖЕН вернуться сразу,
            // а новая ссылка НЕ должна открыться/занять порт ДО отпускания graceful write!
            present.close()
            assertTrue("present-close reached held graceful output", gracefulWriteHeld.await(5, TimeUnit.SECONDS))
            assertTrue("joined page waiter must return BEFORE graceful presentation output flushes", waiterReturned.await(3, TimeUnit.SECONDS))
            assertFalse("late openLink must fail and bind nothing before output gate releases", present.pages.openLink("http://127.0.0.1:18080/late"))
            assertTrue("no page slots remain after close", present.pages.shown.value.isEmpty())

            releaseGracefulWrite.countDown()
            releasePageDial.countDown()
            leaderThread.join(3_000)
            waiterThread.join(3_000)
        } finally {
            releaseGracefulWrite.countDown()
            releasePageDial.countDown()
            present.close()
        }
    }

    @Test
    fun catalogRefreshAbortsHeldUserAuthAndDeadlineRejectsHandoffDuringLoserCleanup() {
        // Часть A: сервер держит SSH userauth без ответа -> Refresh обрывает pre-adoption сокет,
        // старый воркер выходит, пока сервер всё ещё держит userauth #1, а замена #2 доходит до Live!
        run {
            val mac = newMac()
            val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
            val auth1Entered = CountDownLatch(1)
            val releaseAuth1 = CountDownLatch(1)
            val authCalls = AtomicInteger()
            mac.beforeAuth = {
                if (authCalls.incrementAndGet() == 1) {
                    auth1Entered.countDown()
                    releaseAuth1.await(15, TimeUnit.SECONDS)
                }
            }
            val worker1Exited = CountDownLatch(1)
            val stream = CatalogStream(
                connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
                backoffMs = { 20 },
            ).also {
                it.onWorkerExit = { gen -> if (gen == 1L) worker1Exited.countDown() }
                streams += it
                it.start()
            }
            try {
                assertTrue("attempt #1 entered held server userauth", auth1Entered.await(5, TimeUnit.SECONDS))
                val t0 = System.nanoTime()
                stream.retryNow()
                assertTrue("Refresh must return immediately", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0) < 500)
                assertTrue("retired worker #1 must exit while server userauth #1 is STILL held!", worker1Exited.await(5, TimeUnit.SECONDS))
                waitUntil(msg = "replacement #2 reaches Live while userauth #1 still held") {
                    stream.state.value.status == CatalogStream.Status.Live && stream.state.value.fresh
                }
            } finally {
                releaseAuth1.countDown()
            }
        }

        // Часть B: пауза ПОСЛЕ выбора/принятия победителя во время очистки проигравших съедает дедлайн ->
        // сокет закрывается ДО возврата из ProxyData и никогда не попадает в чтение баннера молчаливого SSH-пира!
        run {
            val silentPeer = java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
            val accepted = CopyOnWriteArrayList<Socket>()
            val acceptor = thread(isDaemon = true) {
                while (!silentPeer.isClosed) {
                    val s = runCatching { silentPeer.accept() }.getOrNull() ?: break
                    accepted += s
                }
            }
            val winnerClosed = CountDownLatch(1)
            val phone = ecKeyPair()
            try {
                val t0 = System.nanoTime()
                try {
                    HostConnection.openInternal(
                        host = "silent.example",
                        port = silentPeer.localPort,
                        user = "me",
                        check = HostCheck.Fingerprints(listOf("SHA256:any")),
                        auth = HostConnection.Auth.Key(phone),
                        connectTimeoutMs = 90,
                        resolver = { listOf(java.net.InetAddress.getByName("127.0.0.1")) },
                        socketFactory = {
                            object : Socket() {
                                private val real = Socket()
                                override fun connect(endpoint: java.net.SocketAddress, timeout: Int) = real.connect(endpoint, timeout)
                                override fun setSoTimeout(timeout: Int) { real.soTimeout = timeout }
                                override fun close() { runCatching { real.close() }; winnerClosed.countDown() }
                            }
                        },
                        onAfterLoserCleanup = { CountDownLatch(1).await(140, TimeUnit.MILLISECONDS) },
                    )
                    fail("expected SocketTimeoutException when deadline expired during loser cleanup")
                } catch (_: java.net.SocketTimeoutException) {
                    // ожидаемо
                }
                assertTrue("must not enter silent banner read", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0) < 1_000)
                assertTrue("winning socket must be closed when deadline expired during loser cleanup", winnerClosed.await(3, TimeUnit.SECONDS))
            } finally {
                accepted.forEach { runCatching { it.close() } }
                runCatching { silentPeer.close() }
                acceptor.join(2_000)
            }
        }
    }

    @Test
    fun panePagesSameUuidReadmissionIgnoresStaleFailureAndLateSuccessClient() {
        val mac = newMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val pageUuid = "22222222-2222-2222-2222-222222222222"
        val paneId = "11111111-1111-1111-1111-111111111111"
        mac.pageFiles["/index.html"] = "text/html" to "<h1>B-live</h1>".toByteArray()

        // Проверяем оба исхода старого page-serve A: и отказ (A упал), и поздний успешный клиент (A поднялся)!
        for (aSucceedsLate in listOf(false, true)) {
            val sent = CopyOnWriteArrayList<String>()
            val aEntered = CountDownLatch(1)
            val releaseA = CountDownLatch(1)
            val calls = AtomicInteger()
            val tokA = "tok-A-$aSucceedsLate"
            val tokB = "tok-B-$aSucceedsLate"
            if (aSucceedsLate) mac.pageTokens += tokA
            mac.pageTokens += tokB

            val aDone = CountDownLatch(1)
            val admissionARef = AtomicReference<Long>(0L)
            val pages = PanePages(
                connect = {
                    val n = calls.incrementAndGet()
                    if (n == 1) {
                        aEntered.countDown()
                        assertTrue(releaseA.await(5, TimeUnit.SECONDS))
                        if (!aSucceedsLate) throw IOException("A failed late")
                    }
                    HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
                },
                send = { sent += it },
            )
            pages.onPageServeDone = { id -> if (id == admissionARef.get()) aDone.countDown() }
            try {
                val frameA = Presentation.parse("""{"gen":1,"kind":"page.request","rev":1,"page":{"page":"$pageUuid","offer":1,"token":"$tokA","source":{"file":{"path":"/index.html"}}}}""") as Presentation.Frame.PageRequest
                pages.request(frameA, leading = true, pane = paneId)
                admissionARef.set(pages.shown.value.single().admissionId)
                assertTrue("A's page-serve entered connect", aEntered.await(5, TimeUnit.SECONDS))

                // Закрываем A и переоткрываем ТОТ ЖЕ UUID с токеном B (разные admissionId!)
                pages.closeFromOrigin(pageUuid, "replace")
                pages.resetAuthForRetry()
                sent.clear()
                val frameB = Presentation.parse("""{"gen":1,"kind":"page.request","rev":2,"page":{"page":"$pageUuid","offer":2,"token":"$tokB","source":{"file":{"path":"/index.html"}}}}""") as Presentation.Frame.PageRequest
                pages.request(frameB, leading = true, pane = paneId)
                val admissionB = pages.shown.value.single().admissionId
                // B поднимается и отдаёт файл!
                val respBefore = pages.fetch(pageUuid, "/index.html", admissionId = admissionB)
                assertEquals("<h1>B-live</h1>", String(respBefore.body))
                val bClient = pages.shown.value.single().client!!

                // Отпускаем A и ждём ЯВНОГО завершения потока A (onPageServeDone(admissionA)), а не счётчика B!
                releaseA.countDown()
                assertTrue("A's page-serve worker finished", aDone.await(5, TimeUnit.SECONDS))
                val respAfter = pages.fetch(pageUuid, "/index.html", admissionId = admissionB)
                assertEquals("<h1>B-live</h1>", String(respAfter.body))
                org.junit.Assert.assertSame("B's client must not be overwritten by A", bClient, pages.shown.value.single().client)
                assertTrue("retired token A must NEVER be EXEC'd on the wire: ${mac.commands}", mac.commands.none { it.contains(tokA) })
                assertTrue("stale A must send 0 page.closed frames: $sent", sent.none { it.contains("\"page.closed\"") })
            } finally {
                releaseA.countDown()
                pages.close()
            }
        }
    }

    @Test
    fun catalogHubLastReleaseDuringPrePublicationCachesKnownAuthStopUntilForget() {
        val dials = AtomicInteger()
        val beforeOutcome = CountDownLatch(1)
        val releaseOutcome = CountDownLatch(1)
        val holdOnce = AtomicBoolean(true)
        val hub = CatalogHub { c ->
            CatalogStream(c, backoffMs = { 20 }).also { s ->
                s.onBeforePublishOutcome = {
                    if (holdOnce.compareAndSet(true, false)) {
                        beforeOutcome.countDown()
                        assertTrue(releaseOutcome.await(5, TimeUnit.SECONDS))
                    }
                }
            }
        }
        val stream1 = hub.acquire("cached-stop") {
            dials.incrementAndGet()
            throw KeyRefused()
        }.also { streams += it }

        // Удерживаем A на pre-publication шве ПОСЛЕ классификации KeyRefused и отпускаем последнюю ссылку!
        assertTrue(beforeOutcome.await(5, TimeUnit.SECONDS))
        hub.release("cached-stop", stream1)
        releaseOutcome.countDown()

        // Повторный захват того же ключа обязан восстановить Refused(KEY_REFUSED) с 0 новых дозвонов!
        val stream2 = hub.acquire("cached-stop") {
            dials.incrementAndGet()
            throw KeyRefused()
        }.also { streams += it }
        val st2 = stream2.state.value.status
        assertTrue("reacquire must restore cached KEY_REFUSED, got $st2", st2 is CatalogStream.Status.Refused && st2.stop == CatalogStream.StopReason.KEY_REFUSED)
        assertEquals("reacquire must do 0 extra dials", 1, dials.get())

        // Явный forget() сбрасывает кэш и позволяет новый дозвон
        hub.forget("cached-stop")
        val mac = newMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val stream3 = hub.acquire("cached-stop") {
            dials.incrementAndGet()
            HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
        }.also { streams += it }
        waitUntil(msg = "fresh dial after forget reaches Live") { stream3.state.value.status == CatalogStream.Status.Live }
        assertEquals(2, dials.get())
        hub.release("cached-stop", stream3)
    }

    @Test
    fun paneControllerSameAttachRoleChangeFencesHeldAgentProbeRedraw() {
        val pane = CatalogPane(
            "11111111-1111-1111-1111-111111111111",
            "agterm-11111111111111111111111111111111",
            CatalogEndpoint("/Applications/agterm.app/Contents/MacOS/zmx", "/Users/me/zmx"),
        )

        // 1) Потеря лидерства (FOLLOWER / TakenBack) на ТОМ ЖЕ attach, пока реальная проба zmx tree держится
        run {
            val mac = newMac().apply { foreground = "claude" }
            val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
            val treeEntered = CountDownLatch(1)
            val releaseTree = CountDownLatch(1)
            mac.beforeTree = {
                treeEntered.countDown()
                assertTrue(releaseTree.await(5, TimeUnit.SECONDS))
            }
            val nonceRef = AtomicReference<String?>(null)
            val redrawCalls = AtomicInteger()
            val controller = PaneController(
                connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
                pane = pane,
                agent = false,
                presenceEveryMs = 5_000,
                redrawDelayMs = 20,
            )
            controller.onRedraw = { stillCurrent -> if (stillCurrent()) redrawCalls.incrementAndGet() }
            controller.start(80, 24, object : com.termux.terminal.RemotePty.Sink {
                override fun onBytes(data: ByteArray, count: Int) {
                    val chunk = String(data, 0, count, Charsets.UTF_8)
                    Regex("\u001b]2;zmx-role;([^\u001b]*)\u001b\\\\").find(chunk)?.let { m ->
                        val report = m.groupValues[1]
                        nonceRef.set(report.substringBefore(':'))
                        controller.onRoleReport(report)
                    }
                }
                override fun onExit(code: Int) {}
            })
            try {
                assertTrue("real agentNow zmx tree probe entered", treeEntered.await(5, TimeUnit.SECONDS))
                // На том же attach мак забирает лидерство (gen 2, follower) -> Phase.TakenBack
                controller.onRoleReport("${nonceRef.get()}:follower:2")
                assertEquals(PaneController.Phase.TakenBack, controller.state.value)
                releaseTree.countDown()
                assertEquals("held redraw must NOT send Ctrl+L after TakenBack on same attach", null, mac.attachInput.poll(250, TimeUnit.MILLISECONDS))
                assertEquals("held redraw must NOT trigger reprint after TakenBack", 0, redrawCalls.get())
            } finally {
                releaseTree.countDown()
                controller.close()
            }
        }

        // 2) Более свежее поколение LEADER (gen 3) на ТОМ ЖЕ attach, пока zmx tree от gen 1 держится ->
        //    уходит ровно ОДИН Ctrl+L (от gen 3), но не лишний от gen 1!
        run {
            val mac = newMac().apply { foreground = "claude" }
            val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
            val tree1Entered = CountDownLatch(1)
            val releaseTree1 = CountDownLatch(1)
            val treeCalls = AtomicInteger()
            mac.beforeTree = {
                if (treeCalls.incrementAndGet() == 1) {
                    tree1Entered.countDown()
                    assertTrue(releaseTree1.await(5, TimeUnit.SECONDS))
                }
            }
            val nonceRef = AtomicReference<String?>(null)
            val redrawCalls = AtomicInteger()
            val controller = PaneController(
                connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
                pane = pane,
                agent = false,
                presenceEveryMs = 5_000,
                redrawDelayMs = 20,
            )
            controller.onRedraw = { stillCurrent -> if (stillCurrent()) redrawCalls.incrementAndGet() }
            controller.start(80, 24, object : com.termux.terminal.RemotePty.Sink {
                override fun onBytes(data: ByteArray, count: Int) {
                    val chunk = String(data, 0, count, Charsets.UTF_8)
                    Regex("\u001b]2;zmx-role;([^\u001b]*)\u001b\\\\").find(chunk)?.let { m ->
                        val report = m.groupValues[1]
                        nonceRef.set(report.substringBefore(':'))
                        controller.onRoleReport(report)
                    }
                }
                override fun onExit(code: Int) {}
            })
            try {
                assertTrue("gen 1 tree probe entered", tree1Entered.await(5, TimeUnit.SECONDS))
                controller.onRoleReport("${nonceRef.get()}:leader:3")
                // Сначала дожидаемся Ctrl+L от gen 3
                assertEquals("gen 3 redraw sends 1 Ctrl+L", 0x0c, mac.attachInput.poll(3, TimeUnit.SECONDS))
                // Теперь отпускаем старую пробу gen 1: она НЕ должна слать второй Ctrl+L или вызывать reprint!
                releaseTree1.countDown()
                assertEquals("stale gen 1 probe must NOT send a second Ctrl+L", null, mac.attachInput.poll(250, TimeUnit.MILLISECONDS))
                assertEquals("only gen 3 may invoke live reprint", 1, redrawCalls.get())
            } finally {
                releaseTree1.countDown()
                controller.close()
            }
        }
    }

    @Test
    fun hostWatchAndCatalogStreamNeverDeadlockUnderOverlappingEvaluateProbeAndRefresh() {
        val mac = newMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        mac.awayReply = "agdroid-away 1 0 none"
        val stream = CatalogStream(
            connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
            backoffMs = { 20 },
        ).also { streams += it; it.start() }
        waitUntil(msg = "stream live") { stream.state.value.status == CatalogStream.Status.Live && stream.state.value.fresh }

        val probeAtPublish = CountDownLatch(1)
        val releaseProbe = CountDownLatch(1)
        val probeOnce = AtomicBoolean(true)
        val evalInsideAdmit = CountDownLatch(1)
        val releaseEval = CountDownLatch(1)
        val evalOnce = AtomicBoolean(true)

        val watch = HostWatch(
            connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
            onAlert = {},
            onAlertGuarded = { _, _, _, admit ->
                admit {
                    if (evalOnce.compareAndSet(true, false)) {
                        evalInsideAdmit.countDown()
                        assertTrue(releaseEval.await(5, TimeUnit.SECONDS))
                    }
                }
            },
            assumeAway = false,
            awayEveryMs = 30,
            acquire = { stream },
            release = {},
        ).also {
            it.onBeforePublishProbe = {
                if (probeOnce.compareAndSet(true, false)) {
                    probeAtPublish.countDown()
                    assertTrue(releaseProbe.await(5, TimeUnit.SECONDS))
                }
            }
            watches += it
            it.start()
        }

        val item = stream.state.value.rows.filterIsInstance<SessionRow.Item>().first().session
        val epoch = "D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity"
        // Сначала blocked без question запускает away-пробу (probe держит путь до stateLock + isLiveAttempt)
        mac.catalogOut!!("""{"frame":{"epoch":"$epoch","kind":"session.changed","rev":3,"session":{"id":"${item.id}","name":"${item.name}","primary":"${item.primary}","lifecycle":"live","status":{"state":"blocked"}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")
        assertTrue("away probe reached onBeforePublishProbe", probeAtPublish.await(5, TimeUnit.SECONDS))

        // Пока проба стоит на барьере, приходит вопрос -> evaluate входит в admit (удерживает CatalogStream.wake)!
        mac.catalogOut!!("""{"frame":{"epoch":"$epoch","kind":"session.changed","rev":4,"session":{"id":"${item.id}","name":"${item.name}","primary":"${item.primary}","lifecycle":"live","status":{"state":"blocked"},"question":{"pane":"${item.primary}","ask":{"id":"q-dl","title":"Deadlock?"}}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")
        assertTrue("evaluate entered admit holding CatalogStream.wake", evalInsideAdmit.await(5, TimeUnit.SECONDS))

        // Одновременно отпускаем пробу (берёт stateLock и проверяет liveToken БЕЗ wake!) и запускаем Refresh!
        val refreshDone = CountDownLatch(1)
        val refreshThread = thread {
            stream.retryNow()
            refreshDone.countDown()
        }
        releaseProbe.countDown()
        releaseEval.countDown()
        assertTrue("Refresh must complete promptly with zero ABBA deadlock", refreshDone.await(5, TimeUnit.SECONDS))
        refreshThread.join(3_000)
        waitUntil(msg = "catalog recovered Live after Refresh") {
            stream.state.value.status == CatalogStream.Status.Live && stream.state.value.fresh
        }
        watch.stop()
    }

    @Test
    fun alertRulesHeldUPrunesSettledXSoSuccessorDeliversNewQuestionOnX() {
        val mac = newMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val stream = CatalogStream(
            connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
            backoffMs = { 20 },
        ).also { streams += it; it.start() }
        waitUntil(msg = "stream live") { stream.state.value.status == CatalogStream.Status.Live && stream.state.value.fresh }

        val uHeld = CountDownLatch(1)
        val releaseU = CountDownLatch(1)
        val delivered = CopyOnWriteArrayList<Pair<String, String?>>()
        val watch = HostWatch(
            connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
            onAlert = {},
            onAlertGuarded = { alert, _, _, admit ->
                if (alert.sessionId == "U") {
                    uHeld.countDown()
                    assertTrue(releaseU.await(5, TimeUnit.SECONDS))
                }
                admit { delivered += alert.sessionId to alert.questionId }
            },
            assumeAway = true,
            awayEveryMs = 5_000,
            clock = { 10_000L },
            acquire = { stream },
            release = {},
        ).also { watches += it; it.start() }

        val window = "7AD05211-9E89-434B-BA33-41F431BE096D"
        val ws = "00FFDFF6-DE4B-46C0-BCB6-61A10760CDFA"
        val ep = "D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity"
        fun snap(rev: Int, sessions: String) =
            """{"frame":{"epoch":"$ep","kind":"snapshot","rev":$rev,"snapshot":{"epoch":"$ep","rev":$rev,"workspaces":[{"id":"$ws","name":"main","tint":"","sessions":[$sessions]}]}},"kind":"catalog.window","window":"$window"}"""

        // Rev 1: X имеет вопрос q1 -> уведомление по X доставлено и закоммичено
        mac.catalogOut!!(snap(10, """{"id":"X","name":"x","primary":"PX","lifecycle":"live","status":{"state":"blocked"},"question":{"pane":"PX","ask":{"id":"q1","title":"First"}}}"""))
        waitUntil(msg = "X q1 delivered") { delivered.any { it == ("X" to "q1") } }

        // Rev 2: X завершился (active), а U ждёт ответа -> pruneSettled(X) коммитится сразу под rev2, затем U держится до admit!
        mac.catalogOut!!(snap(11, """{"id":"X","name":"x","primary":"PX","lifecycle":"live","status":{"state":"active"}},{"id":"U","name":"u","primary":"PU","lifecycle":"live","status":{"state":"blocked"},"question":{"pane":"PU","ask":{"id":"qu","title":"Middle"}}}"""))
        assertTrue("U callback held before admit", uHeld.await(5, TimeUnit.SECONDS))

        // Rev 3 (пока U держится): X снова начинает НОВЫЙ вопрос q2 (и U уходит)!
        mac.catalogOut!!(snap(12, """{"id":"X","name":"x","primary":"PX","lifecycle":"live","status":{"state":"blocked"},"question":{"pane":"PX","ask":{"id":"q2","title":"Second"}}}"""))
        waitUntil(msg = "rev3 published") {
            stream.state.value.rows.filterIsInstance<SessionRow.Item>().any { it.session.id == "X" && it.session.question != null }
        }
        releaseU.countDown()

        // U отброшен охраной ревизии, а новый вопрос X (q2) ДОСТАВЛЕН, потому что эпизод X был очищен в rev2!
        waitUntil(msg = "X q2 delivered after pruned rev2") { delivered.any { it == ("X" to "q2") } }
        assertTrue("stale U must NOT be admitted after rev3 superseded rev2: $delivered", delivered.none { it.first == "U" })
        watch.stop()
    }

    @Test
    fun presenceLifecycleQueuedBNotCancelledByOldAAndPauseOnlyNoForegroundRecoversWithoutStop() {
        // Часть A: B зарезервировал activePromptId (в очереди postToMain, ЕЩЁ НЕ показан!), а другой хост припаркован
        // в PRESENCE_NEEDED -> поздняя системная отмена A НЕ отменяет B и НЕ будит другой припаркованный хост!
        run {
            val gate = PresenceGate(waitMs = 5_000)
            val parkedDials = AtomicInteger()
            val primaryDials = AtomicInteger()
            val otherParked = CountDownLatch(1)
            val primaryWorker1Exited = CountDownLatch(1)
            val streamSeq = AtomicInteger()
            val hub = CatalogHub { c ->
                val idx = streamSeq.incrementAndGet()
                CatalogStream(c, backoffMs = { 20 }).also { s ->
                    if (idx == 1) s.onParked = { otherParked.countDown() }
                    else s.onWorkerExit = { gen -> if (gen == 1L) primaryWorker1Exited.countDown() }
                }
            }
            val lifecycle = dev.agdroid.ui.PresenceLifecycle(gate, hub) { false }
            val resumed = AtomicBoolean(true)
            val callbacks = CopyOnWriteArrayList<dev.agdroid.ui.PresenceLifecycle.PromptCallback>()
            val shownA = CountDownLatch(1)
            val bQueued = CountDownLatch(1)
            val bRunnable = AtomicReference<(() -> Unit)?>(null)
            val shownB = CountDownLatch(1)
            val queueSecond = AtomicBoolean(false)

            val asker: ((PresenceGate.Outcome) -> Unit) -> Boolean = { done ->
                lifecycle.dispatchPrompt(
                    isResumed = { resumed.get() },
                    postToMain = { block ->
                        if (queueSecond.compareAndSet(true, false)) {
                            bRunnable.set(block)
                            bQueued.countDown()
                        } else {
                            block()
                        }
                    },
                    show = { finish ->
                        callbacks += finish
                        if (callbacks.size == 1) shownA.countDown() else shownB.countDown()
                    },
                    done = done,
                )
            }
            lifecycle.onResume(asker)

            // Другой хост уже припаркован в PRESENCE_NEEDED
            val otherStream = hub.acquire("other-parked") {
                parkedDials.incrementAndGet()
                throw PresenceNeeded(noForeground = false)
            }.also { streams += it }
            assertTrue(otherParked.await(5, TimeUnit.SECONDS))
            assertEquals(1, parkedDials.get())

            val mac = newMac()
            val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
            val primaryStream = hub.acquire("primary-queued-b") {
                val n = primaryDials.incrementAndGet()
                if (n == 2) assertTrue("worker #1 abandons A before B enters gate", primaryWorker1Exited.await(5, TimeUnit.SECONDS))
                val out = gate.awaitOutcome(reuseFresh = true)
                if (out != PresenceGate.Outcome.GRANTED) throw PresenceNeeded(noForeground = out == PresenceGate.Outcome.NO_FOREGROUND)
                HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
            }.also { streams += it }

            assertTrue("prompt A shown", shownA.await(5, TimeUnit.SECONDS))
            // Retry запускает B, но B остаётся в очереди postToMain (НЕ запущен!)
            queueSecond.set(true)
            lifecycle.retryHost(primaryStream)
            assertTrue("prompt B reserved and queued before show()", bQueued.await(5, TimeUnit.SECONDS))

            // Поздняя системная отмена старого A приходит ПОКА B ещё в очереди (launchedPromptId == 0)!
            callbacks[0].invoke(false, systemCancel = true)
            assertEquals("stale A cancel while B is queued must NOT rearm parked host", 1, parkedDials.get())

            // Теперь очередь запускает B -> B показывается и завершается GRANTED!
            bRunnable.get()!!.invoke()
            assertTrue("prompt B shown after stale A cancel", shownB.await(5, TimeUnit.SECONDS))
            callbacks[1].invoke(true)
            waitUntil(msg = "primary stream Live from B grant") { primaryStream.state.value.status == CatalogStream.Status.Live }
            assertEquals("other parked host remained untouched with 0 spurious dials", 1, parkedDials.get())
            hub.release("other-parked", otherStream)
            hub.release("primary-queued-b", primaryStream)
        }

        // Часть B: поставленный в очередь prompt отклонён в ON_PAUSE БЕЗ ON_STOP ->
        // ОБА порядка (парковка до RESUME и публикация после RESUME) обязаны восстановиться на RESUME,
        // а осознанная отмена PIN остаётся припаркованной!
        for (publishAfterResume in listOf(false, true)) {
            val gate = PresenceGate(waitMs = 5_000)
            val mac = newMac()
            val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
            val dials = AtomicInteger()
            val queued = AtomicReference<(() -> Unit)?>(null)
            val queuedLatch = CountDownLatch(1)
            val beforeOutcome = CountDownLatch(1)
            val releaseOutcome = CountDownLatch(1)
            val parked = CountDownLatch(1)
            val holdOnce = AtomicBoolean(publishAfterResume)
            val hub = CatalogHub { c ->
                CatalogStream(c, backoffMs = { 20 }).also { s ->
                    s.onBeforePublishOutcome = {
                        if (holdOnce.compareAndSet(true, false)) {
                            beforeOutcome.countDown()
                            assertTrue(releaseOutcome.await(5, TimeUnit.SECONDS))
                        }
                    }
                    s.onParked = { parked.countDown() }
                }
            }
            val lifecycle = dev.agdroid.ui.PresenceLifecycle(gate, hub) { false }
            val resumed = AtomicBoolean(true)
            val asker: ((PresenceGate.Outcome) -> Unit) -> Boolean = { done ->
                lifecycle.dispatchPrompt(
                    isResumed = { resumed.get() },
                    postToMain = { block ->
                        if (queued.compareAndSet(null, block)) queuedLatch.countDown()
                        else block()
                    },
                    show = { finish -> finish(true) },
                    done = done,
                )
            }
            lifecycle.onResume(asker)

            val stream = hub.acquire("pause-only-$publishAfterResume") {
                dials.incrementAndGet()
                val out = gate.awaitOutcome(reuseFresh = true)
                if (out != PresenceGate.Outcome.GRANTED) throw PresenceNeeded(noForeground = out == PresenceGate.Outcome.NO_FOREGROUND)
                HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
            }.also { streams += it }

            assertTrue(queuedLatch.await(5, TimeUnit.SECONDS))
            // Только ON_PAUSE (НИКАКОГО ON_STOP!) -> runnable из очереди видит !isResumed -> NO_FOREGROUND + rearm!
            resumed.set(false)
            lifecycle.onPause(asker)
            queued.get()!!.invoke()

            if (!publishAfterResume) {
                // Порядок 1: каталог уже припарковался в PRESENCE_NEEDED ДО ON_RESUME
                assertTrue("catalog parked before Resume", parked.await(5, TimeUnit.SECONDS))
                resumed.set(true)
                lifecycle.onResume(asker)
            } else {
                // Порядок 2: ON_RESUME приходит ДО публикации NO_FOREGROUND
                assertTrue("outcome held before Resume", beforeOutcome.await(5, TimeUnit.SECONDS))
                resumed.set(true)
                lifecycle.onResume(asker)
                releaseOutcome.countDown()
            }
            waitUntil(msg = "PAUSE-only NO_FOREGROUND must recover on RESUME (publishAfterResume=$publishAfterResume)") {
                stream.state.value.status == CatalogStream.Status.Live
            }
            assertEquals(2, dials.get())
            hub.release("pause-only-$publishAfterResume", stream)
        }

        // Контроль: осознанная отмена PIN при PAUSE->RESUME (без STOP) остаётся припаркованной!
        run {
            val gate = PresenceGate(waitMs = 5_000)
            val dials = AtomicInteger()
            val parked = CountDownLatch(1)
            val hub = CatalogHub { c -> CatalogStream(c, backoffMs = { 20 }).also { it.onParked = { parked.countDown() } } }
            val lifecycle = dev.agdroid.ui.PresenceLifecycle(gate, hub) { false }
            val resumed = AtomicBoolean(true)
            val shown = CountDownLatch(1)
            val finishRef = AtomicReference<dev.agdroid.ui.PresenceLifecycle.PromptCallback?>(null)
            val asker: ((PresenceGate.Outcome) -> Unit) -> Boolean = { done ->
                lifecycle.dispatchPrompt(
                    isResumed = { resumed.get() },
                    postToMain = { it() },
                    show = { finish -> finishRef.set(finish); shown.countDown() },
                    done = done,
                )
            }
            lifecycle.onResume(asker)
            val stream = hub.acquire("pause-only-decline") {
                dials.incrementAndGet()
                val out = gate.awaitOutcome(reuseFresh = true)
                if (out != PresenceGate.Outcome.GRANTED) throw PresenceNeeded(noForeground = out == PresenceGate.Outcome.NO_FOREGROUND)
                throw KeyRefused()
            }.also { streams += it }
            assertTrue(shown.await(5, TimeUnit.SECONDS))
            resumed.set(false)
            lifecycle.onPause(asker)
            finishRef.get()!!.invoke(false, systemCancel = false)
            assertTrue(parked.await(5, TimeUnit.SECONDS))
            resumed.set(true)
            lifecycle.onResume(asker)
            assertEquals("deliberate PIN decline must remain parked after PAUSE->RESUME", 1, dials.get())
            hub.release("pause-only-decline", stream)
        }
    }

    @Test
    fun heldUserAuthOnProbeAndPagesAbortsOnRetireAndBlockedChildCloseNeverBlocksMismatchTransport() {
        // Часть A: сервер держит SSH userauth для away-пробы HostWatch -> watch.stop() обрывает сокет и
        // воркер пробы выходит, пока сервер всё ещё держит userauth!
        run {
            val mac = newMac()
            val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
            val probeAuthHeld = CountDownLatch(1)
            val releaseProbeAuth = CountDownLatch(1)
            val probeConnectExited = CountDownLatch(1)
            val stream = CatalogStream(
                connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
                backoffMs = { 20 },
            ).also { streams += it; it.start() }
            waitUntil(msg = "catalog live") { stream.state.value.status == CatalogStream.Status.Live && stream.state.value.fresh }

            val holdProbeOnce = AtomicBoolean(true)
            mac.beforeAuth = {
                if (holdProbeOnce.compareAndSet(true, false)) {
                    probeAuthHeld.countDown()
                    releaseProbeAuth.await(15, TimeUnit.SECONDS)
                }
            }
            val watch = HostWatch(
                connect = {
                    try {
                        HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
                    } finally {
                        probeConnectExited.countDown()
                    }
                },
                onAlert = {},
                assumeAway = false,
                awayEveryMs = 20,
                acquire = { stream },
                release = {},
            ).also { watches += it; it.start() }

            val item = stream.state.value.rows.filterIsInstance<SessionRow.Item>().first().session
            val ep = "D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity"
            mac.catalogOut!!("""{"frame":{"epoch":"$ep","kind":"session.changed","rev":3,"session":{"id":"${item.id}","name":"${item.name}","primary":"${item.primary}","lifecycle":"live","status":{"state":"blocked"}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")
            assertTrue("away probe entered held server userauth", probeAuthHeld.await(5, TimeUnit.SECONDS))

            try {
                watch.stop()
                assertTrue("retired away-probe worker must exit while server userauth is STILL held!", probeConnectExited.await(5, TimeUnit.SECONDS))
            } finally {
                releaseProbeAuth.countDown()
            }
        }

        // Часть B: сервер держит SSH userauth для PanePages -> resetAuthForRetry() обрывает сокет #1,
        // воркер #1 выходит пока сервер держит userauth #1, а замена #2 обслуживает HTTP 200!
        run {
            val mac = newMac()
            val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
            val backend = java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
            val backendThread = thread(isDaemon = true) {
                while (!backend.isClosed) {
                    val s = runCatching { backend.accept() }.getOrNull() ?: break
                    thread(isDaemon = true) {
                        s.use {
                            it.getInputStream().bufferedReader().readLine()
                            it.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".toByteArray())
                            it.getOutputStream().flush()
                        }
                    }
                }
            }
            val auth1Held = CountDownLatch(1)
            val releaseAuth1 = CountDownLatch(1)
            val authCalls = AtomicInteger()
            mac.beforeAuth = {
                if (authCalls.incrementAndGet() == 1) {
                    auth1Held.countDown()
                    releaseAuth1.await(15, TimeUnit.SECONDS)
                }
            }
            val dial1Exited = CountDownLatch(1)
            val dialNum = AtomicInteger()
            val pages = PanePages(
                connect = {
                    val n = dialNum.incrementAndGet()
                    try {
                        HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
                    } finally {
                        if (n == 1) dial1Exited.countDown()
                    }
                },
                send = {},
            )
            try {
                assertTrue(pages.openLink("http://127.0.0.1:${backend.localPort}/test"))
                val fwdPort = URI(pages.shown.value.single().forward!!.url).port
                val t1 = thread {
                    Socket("127.0.0.1", fwdPort).use { s ->
                        s.soTimeout = 5_000
                        s.getOutputStream().write("GET /1 HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
                        s.getOutputStream().flush()
                        runCatching { s.getInputStream().readBytes() }
                    }
                }
                assertTrue("page dial #1 entered held server userauth", auth1Held.await(5, TimeUnit.SECONDS))
                pages.resetAuthForRetry()
                assertTrue("retired page dial #1 must exit while server userauth #1 is STILL held!", dial1Exited.await(5, TimeUnit.SECONDS))
                val reply = Socket("127.0.0.1", fwdPort).use { s ->
                    s.soTimeout = 5_000
                    s.getOutputStream().write("GET /2 HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
                    s.getOutputStream().flush()
                    s.getInputStream().readBytes().toString(Charsets.UTF_8)
                }
                assertTrue("replacement dial #2 served 200 OK while auth #1 still held", reply.contains("200 OK"))
                t1.join(3_000)
            } finally {
                releaseAuth1.countDown()
                pages.close()
                runCatching { backend.close() }
                backendThread.join(2_000)
            }
        }

        // Часть C: на живом PanePages открыты page-serve (с удерживаемым запросом) и соседний loopback-туннель ->
        // failHostKey немедленно рвёт сырой SSH-транспорт и соседний туннель независимо от дочернего клиента!
        run {
            val mac = newMac()
            val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
            val backend = java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
            val backendThread = thread(isDaemon = true) {
                while (!backend.isClosed) {
                    val s = runCatching { backend.accept() }.getOrNull() ?: break
                    thread(isDaemon = true) {
                        s.use {
                            it.getInputStream().bufferedReader().readLine()
                            it.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".toByteArray())
                            it.getOutputStream().flush()
                        }
                    }
                }
            }
            val pageUuid = "44444444-4444-4444-4444-444444444444"
            val paneId = "11111111-1111-1111-1111-111111111111"
            mac.pageTokens += "tok-hold"
            mac.pageFiles["/index.html"] = "text/html" to "<p>hi</p>".toByteArray()
            val bridgeHeld = CountDownLatch(1)
            val releaseBridge = CountDownLatch(1)
            mac.pageBridge = {
                bridgeHeld.countDown()
                releaseBridge.await(15, TimeUnit.SECONDS)
                """{"ok":true}"""
            }
            val sharedConnRef = AtomicReference<HostConnection?>(null)
            val pages = PanePages(
                connect = {
                    HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
                        .also { sharedConnRef.set(it) }
                },
                send = {},
            )
            try {
                val frame = Presentation.parse("""{"gen":1,"kind":"page.request","rev":1,"page":{"page":"$pageUuid","offer":1,"token":"tok-hold","source":{"file":{"path":"/index.html"}}}}""") as Presentation.Frame.PageRequest
                pages.request(frame, leading = true, pane = paneId)
                assertEquals("<p>hi</p>", String(pages.fetch(pageUuid, "/index.html").body))
                assertTrue(pages.openLink("http://127.0.0.1:${backend.localPort}/sib"))
                val sibPort = URI(pages.shown.value.first { it.slot == PanePages.LINK }.forward!!.url).port

                val bridgeDone = CountDownLatch(1)
                val bridgeThread = thread {
                    try { runCatching { pages.bridge(pageUuid, """{"op":"hold"}""") } } finally { bridgeDone.countDown() }
                }
                assertTrue("child page-serve bridge in flight", bridgeHeld.await(5, TimeUnit.SECONDS))

                // Смена ключа хоста рвёт сырой транспорт и соседний туннель, даже пока сервер держит bridge!
                pages.failHostKey(HostKeyMismatch(UiText.raw("mismatch"), "SHA256:bad"))
                waitUntil(msg = "shared SSH transport closed immediately on mismatch") { sharedConnRef.get()?.isAlive() == false }
                assertTrue("blocked child bridge unblocked by raw transport teardown", bridgeDone.await(5, TimeUnit.SECONDS))
                // Соседний туннель закрыт: подключение к его локальному порту падает
                val sibClosed = runCatching { Socket("127.0.0.1", sibPort).use { it.soTimeout = 500; it.getInputStream().read() } }
                assertTrue("sibling forward closed on mismatch", sibClosed.isFailure || sibClosed.getOrNull() == -1)
                assertFalse("new openLink stays blocked after mismatch", pages.openLink("http://127.0.0.1:${backend.localPort}/new"))
                bridgeThread.join(3_000)
            } finally {
                releaseBridge.countDown()
                pages.close()
                runCatching { backend.close() }
                backendThread.join(2_000)
            }
        }
    }

    @Test
    fun panePagesSameUuidReplacementBlocksOldBridgeAndStaleTextResult() {
        val mac = newMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val pageUuid = "55555555-5555-5555-5555-555555555555"
        val paneId = "11111111-1111-1111-1111-111111111111"
        mac.pageTokens += "tok-old"
        mac.pageTokens += "tok-new"
        mac.pageFiles["/index.html"] = "text/html" to "<h1>ok</h1>".toByteArray()
        val bridgeCalls = AtomicInteger()
        mac.pageBridge = { req ->
            bridgeCalls.incrementAndGet()
            """{"echo":$req}"""
        }
        val sent = CopyOnWriteArrayList<String>()
        val pages = PanePages(
            connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
            send = { sent += it },
        )
        try {
            val frameA = Presentation.parse("""{"gen":1,"kind":"page.request","rev":1,"page":{"page":"$pageUuid","offer":1,"token":"tok-old","source":{"file":{"path":"/index.html"}}}}""") as Presentation.Frame.PageRequest
            pages.request(frameA, leading = true, pane = paneId)
            val admissionA = pages.shown.value.single().admissionId
            assertEquals("<h1>ok</h1>", String(pages.fetch(pageUuid, "/index.html", admissionId = admissionA).body))

            // Закрываем A и переоткрываем B под тем же UUID (offer=2)
            pages.closeFromOrigin(pageUuid, "replace")
            val frameB = Presentation.parse("""{"gen":1,"kind":"page.request","rev":2,"page":{"page":"$pageUuid","offer":2,"token":"tok-new","source":{"file":{"path":"/index.html"}}}}""") as Presentation.Frame.PageRequest
            pages.request(frameB, leading = true, pane = paneId)
            val admissionB = pages.shown.value.single().admissionId
            assertTrue(admissionB > admissionA)
            assertEquals("<h1>ok</h1>", String(pages.fetch(pageUuid, "/index.html", admissionId = admissionB).body))
            sent.clear()

            // Отложенный bridge старого допуска A НЕ может использовать клиент B!
            val err = runCatching { pages.bridge(pageUuid, """{"from":"A"}""", admissionId = admissionA) }.exceptionOrNull()
            assertTrue("old A bridge must fail with page closed, got $err", err is PageServeClient.Failed && err.message == "page closed")
            assertEquals("old A bridge must make 0 calls on B's client", 0, bridgeCalls.get())

            // Отложенный result/applied/closeByUser старого допуска A НЕ отправляют кадры с offer=2 от B!
            pages.result(pageUuid, seq = 7, ok = true, text = "stale-A", admissionId = admissionA)
            pages.applied(pageUuid, seq = 7, admissionId = admissionA)
            pages.closeByUser(pageUuid, admissionId = admissionA)
            assertTrue("stale A must emit 0 frames after B replaced it: $sent", sent.isEmpty())
            assertTrue("B must remain admitted after stale A closeByUser", pages.isAdmitted(pageUuid, admissionB))

            // Допуск B работает штатно и маркирует результат своим offer=2!
            assertEquals("""{"echo":{"from":"B"}}""", pages.bridge(pageUuid, """{"from":"B"}""", admissionId = admissionB))
            pages.result(pageUuid, seq = 8, ok = true, text = "fresh-B", admissionId = admissionB)
            assertTrue("B's result carries offer=2: $sent", sent.any { it.contains("\"page.result\"") && it.contains("\"offer\":2") && it.contains("fresh-B") })
        } finally {
            pages.close()
        }
    }

    @Test
    fun paneControllerDelayedRedrawRevalidatesInsideSessionMonitorBeforeWrite() {
        val pane = CatalogPane(
            "11111111-1111-1111-1111-111111111111",
            "agterm-11111111111111111111111111111111",
            CatalogEndpoint("/Applications/agterm.app/Contents/MacOS/zmx", "/Users/me/zmx"),
        )
        val mac = newMac().apply { foreground = "claude" }
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val beforeWrite = CountDownLatch(1)
        val releaseWrite = CountDownLatch(1)
        val nonceRef = AtomicReference<String?>(null)
        val controller = PaneController(
            connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
            pane = pane,
            agent = false,
            presenceEveryMs = 5_000,
            redrawDelayMs = 15,
        )
        controller.onBeforeRedrawWrite = {
            beforeWrite.countDown()
            assertTrue(releaseWrite.await(5, TimeUnit.SECONDS))
        }
        controller.start(80, 24, object : com.termux.terminal.RemotePty.Sink {
            override fun onBytes(data: ByteArray, count: Int) {
                val chunk = String(data, 0, count, Charsets.UTF_8)
                Regex("\u001b]2;zmx-role;([^\u001b]*)\u001b\\\\").find(chunk)?.let { m ->
                    val report = m.groupValues[1]
                    nonceRef.set(report.substringBefore(':'))
                    controller.onRoleReport(report)
                }
            }
            override fun onExit(code: Int) {}
        })
        try {
            assertTrue("redraw reached post-stdin-acquisition check inside synchronized(s)", beforeWrite.await(5, TimeUnit.SECONDS))
            // На ТОМ ЖЕ attach роль меняется на follower (gen 2) прямо перед out.write(Ctrl+L)!
            controller.onRoleReport("${nonceRef.get()}:follower:2")
            assertEquals(PaneController.Phase.TakenBack, controller.state.value)
            releaseWrite.countDown()
            assertEquals("post-monitor revalidation must suppress Ctrl+L write", null, mac.attachInput.poll(250, TimeUnit.MILLISECONDS))
        } finally {
            releaseWrite.countDown()
            controller.close()
        }
    }

    @Test
    fun hostConnectionPostKexDeadlineAndAbortedSignerPreventLateUserAuth() {
        val mac = newMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }

        // 1) KEX завершился после истечения абсолютного дедлайна -> SocketTimeoutException и 0 попыток USERAUTH!
        val before = mac.authAttempts.get()
        try {
            HostConnection.openInternal(
                host = "127.0.0.1",
                port = mac.port,
                user = "me",
                check = HostCheck.Pinned(mac.hostKeyLine),
                auth = HostConnection.Auth.Key(phone),
                connectTimeoutMs = 90,
                onAfterKex = { CountDownLatch(1).await(140, TimeUnit.MILLISECONDS) },
            )
            fail("expected SocketTimeoutException when deadline expired after KEX")
        } catch (_: java.net.SocketTimeoutException) {
            // ожидаемо
        }
        assertEquals("expired post-KEX deadline must perform 0 USERAUTH attempts", before, mac.authAttempts.get())

        // 2) Прерванный DialAbort перед входом в Auth.Signer -> SignatureProxy.sign() НЕ вызывается!
        val signCalls = AtomicInteger()
        val abort = HostConnection.DialAbort()
        val proxy = object : com.trilead.ssh2.auth.SignatureProxy(phone.public) {
            override fun sign(data: ByteArray, algorithm: String): ByteArray {
                signCalls.incrementAndGet()
                throw AssertionError("retired signer must never be invoked")
            }
        }
        try {
            HostConnection.withAbort(abort) {
                HostConnection.openInternal(
                    host = "127.0.0.1",
                    port = mac.port,
                    user = "me",
                    check = HostCheck.Pinned(mac.hostKeyLine),
                    auth = HostConnection.Auth.Signer(proxy),
                    connectTimeoutMs = 5_000,
                    onAfterKex = { abort.abort() },
                )
            }
            fail("expected InterruptedIOException when DialAbort fired before signer")
        } catch (_: java.io.InterruptedIOException) {
            // ожидаемо
        }
        assertEquals("aborted DialAbort must never invoke SignatureProxy.sign()", 0, signCalls.get())
    }

    @Test
    fun paneControllerCloseAbortsHeldUserAuthAndExitsWorkerWhileServerHoldsAuth() {
        val mac = newMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val pane = CatalogPane(
            "11111111-1111-1111-1111-111111111111",
            "agterm-11111111111111111111111111111111",
            CatalogEndpoint("/Applications/agterm.app/Contents/MacOS/zmx", "/Users/me/zmx"),
        )
        val authHeld = CountDownLatch(1)
        val releaseAuth = CountDownLatch(1)
        val connectExited = CountDownLatch(1)
        mac.beforeAuth = {
            authHeld.countDown()
            releaseAuth.await(15, TimeUnit.SECONDS)
        }
        val controller = PaneController(
            connect = {
                try {
                    HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
                } finally {
                    connectExited.countDown()
                }
            },
            pane = pane,
            agent = false,
            presenceEveryMs = 5_000,
        )
        try {
            controller.start(80, 24, object : com.termux.terminal.RemotePty.Sink {
                override fun onBytes(data: ByteArray, count: Int) {}
                override fun onExit(code: Int) {}
            })
            assertTrue("PaneController dial entered held server userauth", authHeld.await(5, TimeUnit.SECONDS))
            val t0 = System.nanoTime()
            controller.close()
            assertTrue("PaneController.close() must return promptly", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0) < 500)
            assertTrue("retired PaneController dial worker must exit while server userauth is STILL held!", connectExited.await(5, TimeUnit.SECONDS))
        } finally {
            releaseAuth.countDown()
            controller.close()
        }
    }

    @Test
    fun dialAbortReleasesSignerWaitingOnPresenceGateWithoutDisturbingSiblingWaiter() {
        val mac = newMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val gate = PresenceGate(waitMs = 180_000)
        val promptShown = CountDownLatch(1)
        val promptDone = AtomicReference<((Boolean) -> Unit)?>(null)
        val prompts = AtomicInteger()
        gate.asker = { done ->
            prompts.incrementAndGet()
            promptDone.set(done)
            promptShown.countDown()
            true
        }

        // Caller 1: реальный HostConnection.openInternal с Auth.Signer, который ждёт на PresenceGate (держа монитор sshlib Connection!)
        val abort1 = HostConnection.DialAbort()
        val caller1Err = AtomicReference<Throwable?>(null)
        val caller1Done = CountDownLatch(1)
        val signerProxy = object : com.trilead.ssh2.auth.SignatureProxy(phone.public) {
            override fun sign(message: ByteArray, hashAlgorithm: String): ByteArray {
                return signWithGate(
                    gate = gate,
                    onMainThread = false,
                    sign = {
                        java.security.Signature.getInstance("SHA256withECDSA").apply {
                            initSign(phone.private)
                            update(message)
                        }.sign()
                    },
                    isInvalidated = { false },
                    isAuthFailure = { false },
                )
            }
        }
        val t1 = thread {
            try {
                HostConnection.withAbort(abort1) {
                    HostConnection.openInternal(
                        host = "127.0.0.1",
                        port = mac.port,
                        user = "me",
                        check = HostCheck.Pinned(mac.hostKeyLine),
                        auth = HostConnection.Auth.Signer(signerProxy),
                        connectTimeoutMs = 5_000,
                    ).close()
                }
            } catch (e: Throwable) {
                caller1Err.set(e)
            } finally {
                caller1Done.countDown()
            }
        }
        assertTrue("signer entered PresenceGate prompt", promptShown.await(5, TimeUnit.SECONDS))

        // Caller 2: второй ожидающий поток делит то же окно PresenceGate
        val siblingResult = AtomicReference<PresenceGate.Outcome?>(null)
        val siblingDone = CountDownLatch(1)
        val t2 = thread {
            siblingResult.set(gate.awaitOutcome(reuseFresh = true))
            siblingDone.countDown()
        }
        waitUntil(msg = "only 1 shared prompt launched") { prompts.get() == 1 }
        // Ждём, пока sibling точно присоединился к Attempt (не вернул немедленно)
        assertFalse(siblingDone.await(50, TimeUnit.MILLISECONDS))

        // Прерываем ТОЛЬКО abort1: abort() не висит на мониторе Connection, caller1 мгновенно выходит,
        // а sibling остаётся ждать на общем окне и получает GRANTED после подтверждения!
        val tAbort0 = System.nanoTime()
        abort1.abort()
        assertTrue("abort1.abort() must return promptly without blocking on Connection monitor", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - tAbort0) < 500)
        assertTrue("retired signer must exit promptly on abort", caller1Done.await(5, TimeUnit.SECONDS))
        assertTrue("retired signer failed with InterruptedIOException: ${caller1Err.get()}", caller1Err.get() is java.io.InterruptedIOException)
        assertFalse("sibling waiter must still be waiting on shared prompt", siblingDone.await(50, TimeUnit.MILLISECONDS))

        promptDone.get()!!.invoke(true)
        assertTrue("sibling waiter woke on prompt approval", siblingDone.await(5, TimeUnit.SECONDS))
        assertEquals(PresenceGate.Outcome.GRANTED, siblingResult.get())
        assertEquals("only one shared prompt was shown", 1, prompts.get())
        t1.join(3_000)
        t2.join(3_000)
    }

    @Test
    fun retiredForwardedPageNeverOpensTunnelToOldDestinationAfterSameUuidReplacement() {
        val mac = newMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val pageUuid = "77777777-7777-7777-7777-777777777777"
        val paneId = "11111111-1111-1111-1111-111111111111"

        val hitsA = AtomicInteger()
        val backendA = java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
        val threadA = thread(isDaemon = true) {
            while (!backendA.isClosed) {
                val s = runCatching { backendA.accept() }.getOrNull() ?: break
                hitsA.incrementAndGet()
                runCatching { s.close() }
            }
        }
        val backendB = java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
        val threadB = thread(isDaemon = true) {
            while (!backendB.isClosed) {
                val s = runCatching { backendB.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    s.use {
                        it.getInputStream().bufferedReader().readLine()
                        it.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 4\r\nConnection: close\r\n\r\nok-B".toByteArray())
                        it.getOutputStream().flush()
                    }
                }
            }
        }

        val dialHeld = CountDownLatch(1)
        val releaseDial = CountDownLatch(1)
        val dialOnce = AtomicBoolean(true)
        val pages = PanePages(
            connect = {
                if (dialOnce.compareAndSet(true, false)) {
                    dialHeld.countDown()
                    assertTrue(releaseDial.await(5, TimeUnit.SECONDS))
                }
                HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
            },
            send = {},
        )
        try {
            // 1) Открываем проброшенную страницу A -> клиент стучится в её проброс и ждёт общий SSH-вход
            val frameA = Presentation.parse("""{"gen":1,"kind":"page.request","rev":1,"page":{"page":"$pageUuid","offer":1,"token":"t-a","source":{"forwarded":{"_0":"http://127.0.0.1:${backendA.localPort}/old"}}}}""") as Presentation.Frame.PageRequest
            pages.request(frameA, leading = true, pane = paneId)
            val portA = URI(pages.shown.value.single().forward!!.url).port
            val oldClientDone = CountDownLatch(1)
            val oldClient = thread {
                try {
                    Socket("127.0.0.1", portA).use { s ->
                        s.soTimeout = 5_000
                        s.getOutputStream().write("GET /old HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
                        s.getOutputStream().flush()
                        runCatching { s.getInputStream().readBytes() }
                    }
                } finally {
                    oldClientDone.countDown()
                }
            }
            assertTrue("old forward A entered held sharedConn()", dialHeld.await(5, TimeUnit.SECONDS))

            // 2) Закрываем A и переоткрываем B под тем же UUID на другой локальный порт backendB
            pages.closeFromOrigin(pageUuid, "replace")
            val frameB = Presentation.parse("""{"gen":1,"kind":"page.request","rev":2,"page":{"page":"$pageUuid","offer":2,"token":"t-b","source":{"forwarded":{"_0":"http://127.0.0.1:${backendB.localPort}/new"}}}}""") as Presentation.Frame.PageRequest
            pages.request(frameB, leading = true, pane = paneId)
            val portB = URI(pages.shown.value.single().forward!!.url).port

            // 3) Отпускаем SSH-вход: A НЕ открывает direct-tcpip к backendA, а B успешно обслуживает запрос!
            releaseDial.countDown()
            assertTrue("old forward A client exited cleanly", oldClientDone.await(5, TimeUnit.SECONDS))
            val replyB = Socket("127.0.0.1", portB).use { s ->
                s.soTimeout = 5_000
                s.getOutputStream().write("GET /new HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
                s.getOutputStream().flush()
                s.getInputStream().readBytes().toString(Charsets.UTF_8)
            }
            assertTrue("replacement page B served HTTP 200: $replyB", replyB.contains("ok-B"))
            assertEquals("retired forward A must make 0 tunnel connections to old destination", 0, hitsA.get())
            oldClient.join(3_000)
        } finally {
            releaseDial.countDown()
            pages.close()
            runCatching { backendA.close() }
            runCatching { backendB.close() }
            threadA.join(2_000)
            threadB.join(2_000)
        }
    }

    @Test
    fun hostWatchPreservesSettlementAcrossCoalescedStateFlowRevisionsAndDeliversNewQuestion() {
        val mac = newMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val stream = CatalogStream(
            connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
            backoffMs = { 20 },
        ).also { streams += it; it.start() }
        waitUntil(msg = "stream live") { stream.state.value.status == CatalogStream.Status.Live && stream.state.value.fresh }

        val uHeld = CountDownLatch(1)
        val releaseU = CountDownLatch(1)
        val delivered = CopyOnWriteArrayList<Pair<String, String?>>()
        val watch = HostWatch(
            connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
            onAlert = {},
            onAlertGuarded = { alert, _, _, admit ->
                if (alert.sessionId == "U") {
                    uHeld.countDown()
                    assertTrue(releaseU.await(5, TimeUnit.SECONDS))
                }
                admit { delivered += alert.sessionId to alert.questionId }
            },
            assumeAway = true,
            awayEveryMs = 5_000,
            clock = { 10_000L },
            acquire = { stream },
            release = {},
        ).also { watches += it; it.start() }

        val window = "7AD05211-9E89-434B-BA33-41F431BE096D"
        val ws = "00FFDFF6-DE4B-46C0-BCB6-61A10760CDFA"
        val ep = "D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity"
        fun snap(rev: Int, sessions: String) =
            """{"frame":{"epoch":"$ep","kind":"snapshot","rev":$rev,"snapshot":{"epoch":"$ep","rev":$rev,"workspaces":[{"id":"$ws","name":"main","tint":"","sessions":[$sessions]}]}},"kind":"catalog.window","window":"$window"}"""

        // Rev 1: X имеет вопрос q1 -> уведомление X(q1) доставлено
        mac.catalogOut!!(snap(10, """{"id":"X","name":"x","primary":"PX","lifecycle":"live","status":{"state":"blocked"},"question":{"pane":"PX","ask":{"id":"q1","title":"First"}}}"""))
        waitUntil(msg = "X q1 delivered") { delivered.any { it == ("X" to "q1") } }

        // Rev 2: U начинает вопрос (X ещё в q1) -> коллектор HostWatch блокируется внутри onAlertGuarded(U)!
        mac.catalogOut!!(snap(11, """{"id":"X","name":"x","primary":"PX","lifecycle":"live","status":{"state":"blocked"},"question":{"pane":"PX","ask":{"id":"q1","title":"First"}}},{"id":"U","name":"u","primary":"PU","lifecycle":"live","status":{"state":"blocked"},"question":{"pane":"PU","ask":{"id":"qu","title":"Block collector"}}}"""))
        assertTrue("HostWatch collector held on U", uHeld.await(5, TimeUnit.SECONDS))
        val revHeld = stream.state.value.revision

        // Пока коллектор ЗАБЛОКИРОВАН на U:
        // Rev 3 снимает X (settled), затем Rev 4 сразу начинает новый вопрос X(q2)!
        // StateFlow схлопывает Rev 3 и доставляет коллектору только Rev 4!
        mac.catalogOut!!(snap(12, """{"id":"X","name":"x","primary":"PX","lifecycle":"live","status":{"state":"active"}}"""))
        waitUntil(msg = "CatalogStream published rev3 settlement of X") {
            stream.state.value.revision > revHeld && stream.state.value.settledRev["X"] != null
        }
        val revSettled = stream.state.value.revision
        mac.catalogOut!!(snap(13, """{"id":"X","name":"x","primary":"PX","lifecycle":"live","status":{"state":"blocked"},"question":{"pane":"PX","ask":{"id":"q2","title":"Second after coalesced settle"}}}"""))
        waitUntil(msg = "CatalogStream published rev4 X(q2) while collector still held on U") {
            stream.state.value.revision > revSettled
        }

        // Отпускаем U: U отклонён охраной ревизии, а X(q2) ДОСТАВЛЕН благодаря сохранённому settledRev["X"]!
        releaseU.countDown()
        waitUntil(msg = "X q2 delivered despite coalesced settlement revision") { delivered.any { it == ("X" to "q2") } }
        assertTrue("stale U must not be admitted: $delivered", delivered.none { it.first == "U" })
        watch.stop()
    }

    @Test
    fun paneControllerCloseAbortsBothConcurrentReattachAndRenewalDialsInUserAuth() {
        val mac = newMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val pane = CatalogPane(
            "11111111-1111-1111-1111-111111111111",
            "agterm-11111111111111111111111111111111",
            CatalogEndpoint("/Applications/agterm.app/Contents/MacOS/zmx", "/Users/me/zmx"),
        )
        val twoDialsInAuth = CountDownLatch(2)
        val releaseAuth = CountDownLatch(1)
        val holdNextDials = AtomicBoolean(false)
        val heldExited = CountDownLatch(2)
        val heldDialCount = AtomicInteger()

        mac.beforeAuth = {
            if (holdNextDials.get()) {
                twoDialsInAuth.countDown()
                releaseAuth.await(15, TimeUnit.SECONDS)
            }
        }
        val controller = PaneController(
            connect = {
                val tracked = holdNextDials.get() && heldDialCount.incrementAndGet() <= 2
                try {
                    HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
                } finally {
                    if (tracked) heldExited.countDown()
                }
            },
            pane = pane,
            agent = false,
            presenceEveryMs = 30,
            backoffMs = { 20 },
        )
        try {
            controller.start(80, 24, object : com.termux.terminal.RemotePty.Sink {
                override fun onBytes(data: ByteArray, count: Int) {
                    val chunk = String(data, 0, count, Charsets.UTF_8)
                    Regex("\u001b]2;zmx-role;([^\u001b]*)\u001b\\\\").find(chunk)?.let { controller.onRoleReport(it.groupValues[1]) }
                }
                override fun onExit(code: Int) {}
            })
            waitUntil(msg = "controller initially Live") { controller.state.value == PaneController.Phase.Live }

            // Включаем удержание USERAUTH и рвём соединение: одновременно дозваниваются и reattach, и presence renewal!
            holdNextDials.set(true)
            mac.attachDrop!!()
            assertTrue("both concurrent reattach and renewal dials entered held server userauth", twoDialsInAuth.await(5, TimeUnit.SECONDS))

            // Back (close) обязан прервать ОБА одновременных дозвона, пока сервер всё ещё держит USERAUTH!
            val t0 = System.nanoTime()
            controller.close()
            assertTrue("PaneController.close() returns promptly", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0) < 500)
            assertTrue("BOTH concurrent dial workers must exit while server userauth is STILL held!", heldExited.await(5, TimeUnit.SECONDS))
        } finally {
            releaseAuth.countDown()
            controller.close()
        }
    }

    @Test
    fun retiredForwardedPageBlockedOnConnectionMonitorNeverOpensOldDestination() {
        val mac = newMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val pageUuid = "88888888-8888-8888-8888-888888888888"
        val paneId = "11111111-1111-1111-1111-111111111111"

        val hitsA = AtomicInteger()
        val backendA = java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
        val threadA = thread(isDaemon = true) {
            while (!backendA.isClosed) {
                val s = runCatching { backendA.accept() }.getOrNull() ?: break
                hitsA.incrementAndGet()
                runCatching { s.close() }
            }
        }
        val sharedConnRef = AtomicReference<HostConnection?>(null)
        val pages = PanePages(
            connect = {
                HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
                    .also { sharedConnRef.set(it) }
            },
            send = {},
        )
        val openHeld = CountDownLatch(1)
        val releaseOpen = CountDownLatch(1)
        try {
            // 1) Прогреваем общее соединение PanePages через открытую страницу A
            val frameA = Presentation.parse("""{"gen":1,"kind":"page.request","rev":1,"page":{"page":"$pageUuid","offer":1,"token":"t-mon","source":{"forwarded":{"_0":"http://127.0.0.1:${backendA.localPort}/old"}}}}""") as Presentation.Frame.PageRequest
            pages.request(frameA, leading = true, pane = paneId)
            val portA = URI(pages.shown.value.single().forward!!.url).port

            // Первый запрос прогревает sharedConnRef (но не держит монитор)
            val warm = Socket("127.0.0.1", portA).use { s ->
                s.soTimeout = 3_000
                s.getOutputStream().write("GET /warm HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
                s.getOutputStream().flush()
                runCatching { s.getInputStream().read() }
            }
            waitUntil(msg = "sharedConn established and warm hit observed") { sharedConnRef.get() != null && hitsA.get() == 1 }
            hitsA.set(0)

            // 2) Соседний openSession() захватывает монитор sshlib Connection через mac.beforeSessionOpen
            val holdOnce = AtomicBoolean(true)
            mac.beforeSessionOpen = {
                if (holdOnce.compareAndSet(true, false)) {
                    openHeld.countDown()
                    releaseOpen.await(15, TimeUnit.SECONDS)
                }
            }
            val siblingOpen = thread { runCatching { sharedConnRef.get()!!.run("echo hold") } }
            assertTrue("sibling openSession holds Connection monitor", openHeld.await(5, TimeUnit.SECONDS))

            // 3) Клиент A подключается к пробросу и встаёт ждать монитор Connection внутри HostConnection.tunnel()
            val clientDone = CountDownLatch(1)
            val client = thread {
                try {
                    Socket("127.0.0.1", portA).use { s ->
                        s.soTimeout = 5_000
                        s.getOutputStream().write("GET /stale HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
                        s.getOutputStream().flush()
                        runCatching { s.getInputStream().readBytes() }
                    }
                } finally {
                    clientDone.countDown()
                }
            }
            // Ждём, пока поток forward-conn реально дойдёт до ожидания монитора Connection (BLOCKED)
            waitUntil(msg = "forward-conn waiting on Connection monitor") {
                Thread.getAllStackTraces().keys.any { it.name == "forward-conn" && it.state == Thread.State.BLOCKED }
            }

            // 4) Закрываем страницу A, ПОКА её forward-conn ждёт монитор Connection, затем отпускаем sibling!
            pages.closeFromOrigin(pageUuid, "retired")
            releaseOpen.countDown()
            assertTrue("stale forward client exited cleanly", clientDone.await(5, TimeUnit.SECONDS))
            siblingOpen.join(3_000)
            client.join(3_000)
            assertEquals("retired forward waiting on Connection monitor must send 0 direct-tcpip opens to old destination", 0, hitsA.get())
        } finally {
            releaseOpen.countDown()
            pages.close()
            runCatching { backendA.close() }
            threadA.join(2_000)
        }
    }

    @Test
    fun catalogRefreshWithInitialLoadingFrameNeverStampsFalseSettlementOrReplaysAlert() {
        val window = "7AD05211-9E89-434B-BA33-41F431BE096D"
        val ws = "00FFDFF6-DE4B-46C0-BCB6-61A10760CDFA"
        val ep = "D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity"
        val blockedSnap = """{"frame":{"epoch":"$ep","kind":"snapshot","rev":10,"snapshot":{"epoch":"$ep","rev":10,"workspaces":[{"id":"$ws","name":"main","tint":"","sessions":[{"id":"S-STAY","name":"stay","primary":"P-S","lifecycle":"live","status":{"state":"blocked"}}]}]}},"kind":"catalog.window","window":"$window"}"""

        val mac = newMac().apply { windowSnapshotOverride = blockedSnap }
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val stream = CatalogStream(
            connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
            backoffMs = { 20 },
        ).also { streams += it; it.start() }
        waitUntil(msg = "stream live with S-STAY") {
            stream.state.value.status == CatalogStream.Status.Live && stream.state.value.fresh && !stream.state.value.loading
        }

        val nowMs = java.util.concurrent.atomic.AtomicLong(1_000L)
        val alerts = CopyOnWriteArrayList<dev.agdroid.core.AlertRules.Alert>()
        val watch = HostWatch(
            connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
            onAlert = { alerts += it },
            assumeAway = true,
            awayEveryMs = 5_000,
            clock = { nowMs.get() },
            acquire = { stream },
            release = {},
        ).also { watches += it; it.start() }

        // 1) S-STAY ждёт и получает ровно 1 уведомление
        waitUntil(msg = "S-STAY notified once") { alerts.count { it.sessionId == "S-STAY" } == 1 }
        val attempt1 = stream.state.value.attemptId

        // 2) Refresh -> новый attempt сначала получает catalog.windows (loading=true, rows=[]), затем полный снимок с S-STAY!
        // Сдвигаем часы за пределы 10-минутного quietMs: ложный штамп settledRev привёл бы к повторному уведомлению!
        nowMs.set(700_000L)
        stream.retryNow()
        waitUntil(msg = "attempt2 received authoritative snapshot with S-STAY still blocked") {
            stream.state.value.status == CatalogStream.Status.Live &&
                stream.state.value.fresh &&
                !stream.state.value.loading &&
                stream.state.value.attemptId > attempt1 &&
                stream.state.value.rows.filterIsInstance<SessionRow.Item>().any { it.session.id == "S-STAY" && it.session.needsYou }
        }
        assertTrue("Refresh loading frame must NOT stamp false settledRev for S-STAY: ${stream.state.value.settledRev}", "S-STAY" !in stream.state.value.settledRev)
        assertEquals("S-STAY must NOT replay alert after Refresh + quiet window", 1, alerts.count { it.sessionId == "S-STAY" })
        watch.stop()
    }

    @Test
    fun activityOnDestroyDeliversNoForegroundSoReplacementActivityRecoversCatalog() {
        val gate = PresenceGate(waitMs = 5_000)
        val mac = newMac()
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val dials = AtomicInteger()
        val beforeOutcome = CountDownLatch(1)
        val releaseOutcome = CountDownLatch(1)
        val holdOnce = AtomicBoolean(true)
        val hub = CatalogHub { c ->
            CatalogStream(c, backoffMs = { 20 }).also { s ->
                s.onBeforePublishOutcome = {
                    if (holdOnce.compareAndSet(true, false)) {
                        beforeOutcome.countDown()
                        assertTrue(releaseOutcome.await(5, TimeUnit.SECONDS))
                    }
                }
            }
        }
        val lifecycle1 = dev.agdroid.ui.PresenceLifecycle(gate, hub) { false }
        val shown1 = CountDownLatch(1)
        val asker1: ((PresenceGate.Outcome) -> Unit) -> Boolean = { done ->
            lifecycle1.dispatchPrompt(
                isResumed = { true },
                postToMain = { it() },
                show = { shown1.countDown() },
                done = done,
            )
        }
        lifecycle1.onResume(asker1)

        val stream = hub.acquire("destroy-recover") {
            dials.incrementAndGet()
            val out = gate.awaitOutcome(reuseFresh = true)
            if (out != PresenceGate.Outcome.GRANTED) throw PresenceNeeded(noForeground = out == PresenceGate.Outcome.NO_FOREGROUND)
            HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
        }.also { streams += it }

        assertTrue("Activity 1 showed prompt", shown1.await(5, TimeUnit.SECONDS))
        // Activity 1 уничтожается (например, поворот экрана), пока WatchService держит поток каталога
        lifecycle1.onPause(asker1)
        lifecycle1.onStop()
        lifecycle1.onDestroy(asker1)
        assertTrue("destroyed prompt delivered NO_FOREGROUND before publish", beforeOutcome.await(5, TimeUnit.SECONDS))

        // Замещающая Activity 2 переходит в RESUMED ДО публикации отказа — затем отпускаем отказ!
        val lifecycle2 = dev.agdroid.ui.PresenceLifecycle(gate, hub) { false }
        val asker2: ((PresenceGate.Outcome) -> Unit) -> Boolean = { done ->
            lifecycle2.dispatchPrompt(
                isResumed = { true },
                postToMain = { it() },
                show = { finish -> finish(true) },
                done = done,
            )
        }
        lifecycle2.onResume(asker2)
        releaseOutcome.countDown()

        waitUntil(msg = "catalog must recover automatically after Activity destroy + replacement Resume") {
            stream.state.value.status == CatalogStream.Status.Live
        }
        assertEquals(2, dials.get())
        hub.release("destroy-recover", stream)
    }

    @Test
    fun healthyWindowSettlesAndDeliversNextQuestionWhileAnotherWindowIsRefused() {
        val w1 = "7AD05211-9E89-434B-BA33-41F431BE096D"
        val w2 = "88888888-9E89-434B-BA33-41F431BE096D"
        val ws = "00FFDFF6-DE4B-46C0-BCB6-61A10760CDFA"
        val ep = "D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity"
        fun snapW1(rev: Int, sessions: String) =
            """{"frame":{"epoch":"$ep","kind":"snapshot","rev":$rev,"snapshot":{"epoch":"$ep","rev":$rev,"workspaces":[{"id":"$ws","name":"main","tint":"","sessions":[$sessions]}]}},"kind":"catalog.window","window":"$w1"}"""

        val mac = newMac().apply {
            windowsReply = """{"kind":"catalog.windows","windows":[{"id":"$w1","name":"Main"},{"id":"$w2","name":"Refused"}]}"""
            refusedWindows += w2
            windowSnapshotOverride = snapW1(10, """{"id":"S1","name":"s1","primary":"P1","lifecycle":"live","status":{"state":"blocked"},"question":{"pane":"P1","ask":{"id":"q1","title":"First"}}}""")
        }
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val stream = CatalogStream(
            connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
            backoffMs = { 20 },
        ).also { streams += it; it.start() }
        waitUntil(msg = "W1 live while W2 refused") {
            stream.state.value.status == CatalogStream.Status.Live &&
                stream.state.value.fresh &&
                stream.state.value.refused.any { it.first.id == w2 }
        }

        val alerts = CopyOnWriteArrayList<Pair<String, String?>>()
        val settledHistory = CopyOnWriteArrayList<Set<String>>()
        val watch = HostWatch(
            connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
            onAlert = { alerts += it.sessionId to it.questionId },
            onSettled = { settledHistory += it },
            assumeAway = true,
            awayEveryMs = 5_000,
            clock = { 10_000L },
            acquire = { stream },
            release = {},
        ).also { watches += it; it.start() }

        // 1) W1 доставляет S1(q1), пока W2 в отказе
        waitUntil(msg = "S1 q1 delivered while W2 refused") { alerts.any { it == ("S1" to "q1") } }

        // 2) S1 завершает q1 в W1 (active): уведомление S1 снимается (onSettled без S1) и эпизод очищается!
        mac.catalogOut!!(snapW1(11, """{"id":"S1","name":"s1","primary":"P1","lifecycle":"live","status":{"state":"active"}}"""))
        waitUntil(msg = "S1 settled while W2 still refused") { settledHistory.any { "S1" !in it } }

        // 3) S1 задаёт новый вопрос q2 в W1 (W2 всё ещё в отказе) -> q2 ОБЯЗАН быть доставлен!
        mac.catalogOut!!(snapW1(12, """{"id":"S1","name":"s1","primary":"P1","lifecycle":"live","status":{"state":"blocked"},"question":{"pane":"P1","ask":{"id":"q2","title":"Second"}}}"""))
        waitUntil(msg = "S1 q2 delivered while W2 still refused") { alerts.any { it == ("S1" to "q2") } }
        watch.stop()
    }

    @Test
    fun busyCollectorDuringRefreshPreservesSettlementFromFirstCompleteSnapshotAndDeliversNewQuestion() {
        val window = "7AD05211-9E89-434B-BA33-41F431BE096D"
        val ws = "00FFDFF6-DE4B-46C0-BCB6-61A10760CDFA"
        val ep = "D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity"
        fun snap(rev: Int, sessions: String) =
            """{"frame":{"epoch":"$ep","kind":"snapshot","rev":$rev,"snapshot":{"epoch":"$ep","rev":$rev,"workspaces":[{"id":"$ws","name":"main","tint":"","sessions":[$sessions]}]}},"kind":"catalog.window","window":"$window"}"""

        val mac = newMac().apply {
            windowSnapshotOverride = snap(10, """{"id":"X","name":"x","primary":"PX","lifecycle":"live","status":{"state":"blocked"},"question":{"pane":"PX","ask":{"id":"q1","title":"First"}}}""")
        }
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val stream = CatalogStream(
            connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
            backoffMs = { 20 },
        ).also { streams += it; it.start() }
        waitUntil(msg = "attempt 1 live") { stream.state.value.status == CatalogStream.Status.Live && !stream.state.value.loading }

        val uHeld = CountDownLatch(1)
        val releaseU = CountDownLatch(1)
        val delivered = CopyOnWriteArrayList<Pair<String, String?>>()
        val watch = HostWatch(
            connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
            onAlert = {},
            onAlertGuarded = { alert, _, _, admit ->
                if (alert.sessionId == "U") {
                    uHeld.countDown()
                    assertTrue(releaseU.await(5, TimeUnit.SECONDS))
                }
                admit { delivered += alert.sessionId to alert.questionId }
            },
            assumeAway = true,
            awayEveryMs = 5_000,
            clock = { 10_000L },
            acquire = { stream },
            release = {},
        ).also { watches += it; it.start() }

        // 1) Attempt 1: X(q1) доставлен, затем U удерживает коллектор HostWatch!
        waitUntil(msg = "X q1 delivered") { delivered.any { it == ("X" to "q1") } }
        val attempt1 = stream.state.value.attemptId
        mac.catalogOut!!(snap(11, """{"id":"X","name":"x","primary":"PX","lifecycle":"live","status":{"state":"blocked"},"question":{"pane":"PX","ask":{"id":"q1","title":"First"}}},{"id":"U","name":"u","primary":"PU","lifecycle":"live","status":{"state":"blocked"},"question":{"pane":"PU","ask":{"id":"qu","title":"Hold"}}}"""))
        assertTrue("HostWatch collector held on U during Refresh", uHeld.await(5, TimeUnit.SECONDS))

        // 2) Пока коллектор занят на U: Refresh -> первый полный снимок attempt 2 показывает X уже active (settled)!
        mac.windowSnapshotOverride = snap(12, """{"id":"X","name":"x","primary":"PX","lifecycle":"live","status":{"state":"active"}}""")
        stream.retryNow()
        waitUntil(msg = "attempt 2 published first complete snapshot with X settled") {
            stream.state.value.attemptId > attempt1 && !stream.state.value.loading && stream.state.value.settledRev["X"] != null
        }
        val settledRev = stream.state.value.revision
        // Следующий кадр attempt 2 сразу начинает X(q2), схлопывая первый полный снимок через StateFlow!
        mac.catalogOut!!(snap(13, """{"id":"X","name":"x","primary":"PX","lifecycle":"live","status":{"state":"blocked"},"question":{"pane":"PX","ask":{"id":"q2","title":"After refresh settle"}}}"""))
        waitUntil(msg = "attempt 2 published X q2 while collector still held on U") {
            stream.state.value.revision > settledRev
        }

        // 3) Отпускаем U: X(q2) ОБЯЗАН быть доставлен!
        releaseU.countDown()
        waitUntil(msg = "X q2 delivered after coalesced Refresh settlement") { delivered.any { it == ("X" to "q2") } }
        assertTrue("stale U must not be admitted: $delivered", delivered.none { it.first == "U" })
        watch.stop()
    }
}
