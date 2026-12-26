package dev.agdroid.ssh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class PresenceGateTest {
    // три подключения сразу (каталог, панель, презентация) — одно окно, и ответ получают все
    @Test fun dialsWaitingTogetherShareOnePrompt() {
        val gate = PresenceGate()
        val asked = AtomicInteger()
        val answers = CopyOnWriteArrayList<(Boolean) -> Unit>()
        val shown = CountDownLatch(1)
        gate.asker = { done -> asked.incrementAndGet(); answers += done; shown.countDown(); true }
        val results = CopyOnWriteArrayList<Boolean>()
        val dials = (1..3).map { Thread { results += gate.await() }.apply { start() } }
        assertTrue(shown.await(5, TimeUnit.SECONDS))
        // отвечаем, когда ждут все три: опоздавшему после ответа Keystore и так подпишет без окна
        val end = System.currentTimeMillis() + 5000
        while (dials.any { it.state != Thread.State.TIMED_WAITING } && System.currentTimeMillis() < end) Thread.yield()
        answers.single()(true)
        dials.forEach { it.join(5000) }
        assertEquals(listOf(true, true, true), results.toList())
        assertEquals(1, asked.get())
    }

    // повтор потока после отказа не открывает окно снова, пока пользователь не вернётся в приложение
    @Test fun aDeclineStaysQuietUntilReset() {
        val gate = PresenceGate()
        val asked = AtomicInteger()
        gate.asker = { done -> asked.incrementAndGet(); done(false); true }
        assertFalse(gate.await())
        assertFalse(gate.await())
        assertEquals(1, asked.get())
        gate.reset()
        assertFalse(gate.await())
        assertEquals(2, asked.get())
    }

    // приложение не на экране (фоновое наблюдение): ответ сразу, без ожидания окна
    @Test fun aKeyThatStillFailsAfterYesStopsAskingUntilReset() {
        val gate = PresenceGate()
        val asked = AtomicInteger()
        gate.asker = { done -> asked.incrementAndGet(); done(true); true }
        assertTrue(gate.await())
        gate.quiet() // подтвердили, а ключ не подписал
        assertFalse(gate.await())
        assertEquals(1, asked.get())
        gate.reset()
        assertTrue(gate.await())
        assertEquals(2, asked.get())
    }

    @Test fun nobodyToAskAnswersAtOnce() {
        val gate = PresenceGate(waitMs = 60_000)
        assertFalse(gate.await())
        gate.asker = { false }
        assertFalse(gate.await())
    }

    // подключение из приложения не должно пройти по разблокировке экрана: только ответ в приложении, и не дольше 5 минут
    @Test fun onlyAYesInTheAppWithinFiveMinutesCountsAsFresh() {
        var clock = 1_000L
        val gate = PresenceGate(waitMs = 1000, now = { clock })
        assertFalse(gate.fresh())
        var answer = false
        gate.asker = { done -> done(answer); true }
        assertFalse(gate.await())
        assertFalse(gate.fresh())
        gate.reset(); answer = true
        assertTrue(gate.await())
        clock += PresenceGate.LIFETIME_MS - 1
        assertTrue(gate.fresh())
        clock += 1
        assertFalse(gate.fresh())
    }

    // запоздавшая отмена и поздний ответ от старой попытки A не трогают более новую попытку B
    @Test fun retiredAttemptTeardownAndLateCallbackNeverTouchNewerAttemptB() {
        val gate = PresenceGate(waitMs = 60_000)
        val shownA = CountDownLatch(1)
        val shownB = CountDownLatch(1)
        val cancelACount = AtomicInteger()
        val cancelBCount = AtomicInteger()
        var doneA: ((Boolean) -> Unit)? = null
        var doneB: ((Boolean) -> Unit)? = null
        var isActiveB: (() -> Boolean)? = null
        var cancelAFn: (() -> Unit)? = null
        val launchSeq = AtomicInteger()

        gate.scopedAsker = { _, isActive, done ->
            when (launchSeq.incrementAndGet()) {
                1 -> {
                    doneA = done
                    shownA.countDown()
                    val fn: () -> Unit = { cancelACount.incrementAndGet() }
                    cancelAFn = fn
                    fn
                }
                else -> {
                    doneB = done
                    isActiveB = isActive
                    shownB.countDown()
                    ({ cancelBCount.incrementAndGet() })
                }
            }
        }

        val abortA = AbortHandle()
        val resultA = CopyOnWriteArrayList<Boolean>()
        val tA = Thread { resultA += gate.await(abortA) }.apply { start() }
        assertTrue(shownA.await(5, TimeUnit.SECONDS))
        abortA.abort()
        tA.join(5_000)
        assertEquals(listOf(false), resultA.toList())
        assertEquals(1, cancelACount.get())

        val abortB = AbortHandle()
        val resultB = CopyOnWriteArrayList<Boolean>()
        val tB = Thread { resultB += gate.await(abortB) }.apply { start() }
        assertTrue(shownB.await(5, TimeUnit.SECONDS))

        // имитируем задержанный teardown A и запоздавшие коллбэки A поверх активной попытки B
        cancelAFn!!()
        doneA!!(false)
        doneA!!(true)
        assertEquals("отмена A не смеет отменить B", 0, cancelBCount.get())
        assertTrue("попытка B должна оставаться активной", isActiveB!!())
        assertFalse("поздний doneA(true) не должен делать grant свежим", gate.fresh())

        doneB!!(true)
        tB.join(5_000)
        assertEquals(listOf(true), resultB.toList())
        assertTrue(gate.fresh())
    }

    // отмена одного из слившихся ожидающих не закрывает общее окно для оставшегося ожидающего
    @Test fun cancellingOneCoalescedWaiterKeepsNativePromptAliveForSurvivingWaiter() {
        val gate = PresenceGate(waitMs = 60_000)
        val shown = CountDownLatch(1)
        val cancelNativeCount = AtomicInteger()
        var doneFn: ((Boolean) -> Unit)? = null
        var isActiveFn: (() -> Boolean)? = null
        gate.scopedAsker = { _, isActive, done ->
            isActiveFn = isActive
            doneFn = done
            shown.countDown()
            ({ cancelNativeCount.incrementAndGet() })
        }

        val abort1 = AbortHandle()
        val abort2 = AbortHandle()
        val res1 = CopyOnWriteArrayList<Boolean>()
        val res2 = CopyOnWriteArrayList<Boolean>()
        val t1 = Thread { res1 += gate.await(abort1) }.apply { start() }
        assertTrue(shown.await(5, TimeUnit.SECONDS))
        val t2 = Thread { res2 += gate.await(abort2) }.apply { start() }
        val end = System.currentTimeMillis() + 5_000
        while ((t1.state != Thread.State.TIMED_WAITING || t2.state != Thread.State.TIMED_WAITING) &&
            System.currentTimeMillis() < end
        ) Thread.yield()

        abort1.abort()
        t1.join(5_000)
        assertEquals(listOf(false), res1.toList())
        assertEquals("нативное окно нельзя закрывать, пока остаётся второй ожидающий", 0, cancelNativeCount.get())
        assertTrue(isActiveFn!!())

        doneFn!!(true)
        t2.join(5_000)
        assertEquals(listOf(true), res2.toList())
    }

    // отмена до исполнения поставленного в очередь на Main запуска не показывает нативное окно
    @Test fun backBeforeQueuedMainLaunchPreventsNativePromptExecution() {
        val gate = PresenceGate(waitMs = 60_000)
        val queued = CountDownLatch(1)
        val nativeShown = AtomicInteger()
        var queuedMainWork: (() -> Unit)? = null
        gate.scopedAsker = { _, isActive, _ ->
            queuedMainWork = {
                if (isActive()) nativeShown.incrementAndGet()
            }
            queued.countDown()
            ({})
        }

        val abort = AbortHandle()
        val res = CopyOnWriteArrayList<Boolean>()
        val t = Thread { res += gate.await(abort) }.apply { start() }
        assertTrue(queued.await(5, TimeUnit.SECONDS))

        // Back происходит ДО исполнения queuedMainWork на Main
        abort.abort()
        t.join(5_000)
        assertEquals(listOf(false), res.toList())

        queuedMainWork!!()
        assertEquals("просроченный запуск на Main не смеет открыть окно", 0, nativeShown.get())
    }

    // собственный таймаут окна присутствия закрывает видимый нативный диалог и игнорирует поздний ответ
    @Test fun promptTimeoutRetiresAttemptAndClosesVisibleNativePrompt() {
        val gate = PresenceGate(waitMs = 40)
        val cancelled = CountDownLatch(1)
        var lateDone: ((Boolean) -> Unit)? = null
        var isActiveFn: (() -> Boolean)? = null
        gate.scopedAsker = { _, isActive, done ->
            isActiveFn = isActive
            lateDone = done
            { cancelled.countDown() }
        }

        assertFalse(gate.await())
        assertTrue("таймаут окна обязан вызвать cancelNative", cancelled.await(5, TimeUnit.SECONDS))
        assertFalse(isActiveFn!!())
        lateDone!!(true)
        assertFalse("поздний done(true) после таймаута не должен делать grant свежим", gate.fresh())
    }

    // markAborted() при задержанном teardown (до abort()) закрывает и запуск на Main, и публикацию гранта,
    // но сохраняет общее окно, если на попытке есть другой живой ожидающий B
    @Test fun markAbortedWithTeardownHeldBlocksQueuedLaunchAndLateGrantWhilePreservingCoalescedWaiter() {
        val gate = PresenceGate(waitMs = 60_000)
        val queued = CountDownLatch(1)
        val nativeShown = AtomicInteger()
        var queuedMainWork: (() -> Unit)? = null
        var lateDoneA: ((Boolean) -> Unit)? = null
        gate.scopedAsker = { _, isActive, done ->
            lateDoneA = done
            queuedMainWork = { if (isActive()) nativeShown.incrementAndGet() }
            queued.countDown()
            ({})
        }

        // 1. Одиночный ожидающий A: только markAborted() (teardown ещё не выполнялся!)
        val abortA = AbortHandle()
        val resA = CopyOnWriteArrayList<Boolean>()
        val tA = Thread { resA += gate.await(abortA) }.apply { start() }
        assertTrue(queued.await(5, TimeUnit.SECONDS))
        val endA = System.currentTimeMillis() + 5_000
        while (tA.state != Thread.State.TIMED_WAITING && System.currentTimeMillis() < endA) Thread.yield()

        abortA.markAborted() // teardown НЕ вызван!
        queuedMainWork!!()
        assertEquals("после markAborted() при задержанном teardown окно не смеет открыться", 0, nativeShown.get())

        // даже если пришёл поздний done(true) до teardown -> grant не публикуется, A получает false
        lateDoneA!!(true)
        tA.join(5_000)
        assertEquals(listOf(false), resA.toList())
        assertFalse("поздний done(true) для логически отменённого ожидающего не смеет публиковать grant", gate.fresh())

        // 2. Два слившихся ожидающих (A и B): markAborted() только у A сохраняет окно и результат для B
        val gate2 = PresenceGate(waitMs = 60_000)
        val queued2 = CountDownLatch(1)
        val nativeShown2 = AtomicInteger()
        var queuedMainWork2: (() -> Unit)? = null
        var done2: ((Boolean) -> Unit)? = null
        gate2.scopedAsker = { _, isActive, done ->
            done2 = done
            queuedMainWork2 = { if (isActive()) nativeShown2.incrementAndGet() }
            queued2.countDown()
            ({})
        }
        val abort1 = AbortHandle()
        val abort2 = AbortHandle()
        val res1 = CopyOnWriteArrayList<Boolean>()
        val res2 = CopyOnWriteArrayList<Boolean>()
        val t1 = Thread { res1 += gate2.await(abort1) }.apply { start() }
        assertTrue(queued2.await(5, TimeUnit.SECONDS))
        val t2 = Thread { res2 += gate2.await(abort2) }.apply { start() }
        val end2 = System.currentTimeMillis() + 5_000
        while ((t1.state != Thread.State.TIMED_WAITING || t2.state != Thread.State.TIMED_WAITING) &&
            System.currentTimeMillis() < end2
        ) Thread.yield()

        abort1.markAborted() // только A отменён, B жив
        queuedMainWork2!!()
        assertEquals("для живого ожидающего B окно обязано открыться", 1, nativeShown2.get())

        done2!!(true)
        t1.join(5_000)
        t2.join(5_000)
        assertEquals(listOf(false), res1.toList())
        assertEquals(listOf(true), res2.toList())
        assertTrue(gate2.fresh())
    }

    // устаревший сбой Keystore у A не сбрасывает более свежий грант B и не приглушает будущие запросы
    @Test fun staleKeystoreFailureDoesNotExpireOrQuietNewerGrant() {
        var nowMs = 1_000L
        val gate = PresenceGate(waitMs = 5_000, now = { nowMs })
        val prompts = AtomicInteger()
        gate.asker = { done ->
            prompts.incrementAndGet()
            done(true)
            true
        }

        // 1. Неинтерактивная подпись A стартует на гранте #1, B обновляет до гранта #2, затем A падает UserNotAuthenticatedException
        assertTrue(gate.await())
        assertEquals(1, prompts.get())
        val gen1 = gate.grantGeneration()

        val aInKeystore = CountDownLatch(1)
        val releaseA = CountDownLatch(1)
        val aFailed = CountDownLatch(1)
        val aThrewPresence = java.util.concurrent.atomic.AtomicBoolean(false)
        Thread {
            try {
                DeviceKey.signWithPresence(
                    gate = gate,
                    requireForeground = true,
                    interactive = false,
                    abort = null,
                    isMainThread = { false },
                    once = {
                        aInKeystore.countDown()
                        releaseA.await(5, TimeUnit.SECONDS)
                        throw android.security.keystore.UserNotAuthenticatedException()
                    },
                )
            } catch (_: PresenceNeeded) {
                aThrewPresence.set(true)
            } finally {
                aFailed.countDown()
            }
        }.start()
        assertTrue(aInKeystore.await(5, TimeUnit.SECONDS))

        // пока A застрял в старом сбое Keystore, B получает новый грант #2
        gate.expireGrant(gen1)
        assertFalse(gate.fresh())
        assertTrue(gate.await())
        assertEquals(2, prompts.get())
        assertTrue(gate.grantGeneration() > gen1)
        assertTrue(gate.fresh())

        // отпускаем старый сбой A -> грант #2 обязан остаться свежим, и новая подпись проходит без окна
        releaseA.countDown()
        assertTrue(aFailed.await(5, TimeUnit.SECONDS))
        assertTrue(aThrewPresence.get())
        assertTrue("старый сбой Keystore не смеет сбросить более новый грант", gate.fresh())
        val sig = DeviceKey.signWithPresence(
            gate = gate,
            requireForeground = true,
            interactive = false,
            abort = null,
            isMainThread = { false },
            once = { byteArrayOf(1, 2, 3) },
        )
        assertEquals(3, sig.size)
        assertEquals("новая подпись на свежем гранте #2 не должна открывать окно", 2, prompts.get())

        // 2. Интерактивный повтор A падает на поколении #3 уже ПОСЛЕ того, как B получил поколение #4: quiet() не приглушает gate
        gate.expireGrant()
        val retryEntered = CountDownLatch(1)
        val releaseRetry = CountDownLatch(1)
        val retryDone = CountDownLatch(1)
        val retryCalls = AtomicInteger()
        val aRefused = java.util.concurrent.atomic.AtomicBoolean(false)
        Thread {
            try {
                DeviceKey.signWithPresence(
                    gate = gate,
                    requireForeground = true,
                    interactive = true,
                    abort = null,
                    isMainThread = { false },
                    once = {
                        if (retryCalls.incrementAndGet() == 1) {
                            throw android.security.keystore.UserNotAuthenticatedException()
                        } else {
                            retryEntered.countDown()
                            releaseRetry.await(5, TimeUnit.SECONDS)
                            throw android.security.keystore.UserNotAuthenticatedException()
                        }
                    },
                )
            } catch (e: PresenceNeeded) {
                aRefused.set(e.refused)
            } finally {
                retryDone.countDown()
            }
        }.start()
        assertTrue(retryEntered.await(5, TimeUnit.SECONDS))

        // B получает ещё более новый грант #4 (увеличивает grantGeneration)
        gate.expireGrant()
        assertTrue(gate.await())
        val genAfterB = gate.grantGeneration()

        // отпускаем старый retry A -> A получает refused=true, но gate НЕ приглушён для будущих запросов
        releaseRetry.countDown()
        assertTrue(retryDone.await(5, TimeUnit.SECONDS))
        assertTrue(aRefused.get())
        assertTrue(gate.fresh())
        // после истечения гранта #4 новый запрос всё ещё может спросить без reset()
        nowMs += PresenceGate.LIFETIME_MS + 1
        assertFalse(gate.fresh())
        assertTrue("старый refused A не смеет приглушать gate поверх более нового гранта", gate.await())
        assertTrue(gate.grantGeneration() > genAfterB)
    }

    // abort.presenceAttemptId обязан быть выставлен ДО вызова scopedAsker (до постановки launch на Main),
    // чтобы немедленный ON_STOP на API 29 никогда не увидел 0
    @Test fun attemptIdIsBoundOnAbortHandleBeforeScopedAskerDispatch() {
        val gate = PresenceGate(waitMs = 5_000)
        val abort = AbortHandle()
        val seenAbortIdInsideAsker = java.util.concurrent.atomic.AtomicLong(-1L)
        val seenLiveHandoffInsideAsker = java.util.concurrent.atomic.AtomicBoolean(false)
        gate.scopedAsker = { attemptId, _, done ->
            seenAbortIdInsideAsker.set(abort.presenceAttemptId)
            gate.activeHandoffAttemptId = attemptId
            seenLiveHandoffInsideAsker.set(gate.isLiveHandoffFor(abort.presenceAttemptId))
            gate.activeHandoffAttemptId = 0L
            done(true)
            ({})
        }
        assertTrue(gate.await(abort))
        assertTrue("abort.presenceAttemptId должен быть привязан ДО вызова scopedAsker", seenAbortIdInsideAsker.get() > 0L)
        assertTrue("проверка isLiveHandoffFor должна срабатывать уже во время dispatch", seenLiveHandoffInsideAsker.get())
        assertEquals("после выхода из await привязка снимается", 0L, abort.presenceAttemptId)
    }
}
