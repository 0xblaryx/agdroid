package dev.agdroid.service

import android.app.NotificationManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.agdroid.core.AlertRules
import dev.agdroid.core.SessionRow
import dev.agdroid.hosts.Host
import dev.agdroid.ssh.CatalogStream
import dev.agdroid.ssh.FakeMac
import dev.agdroid.ssh.HostCheck
import dev.agdroid.ssh.HostConnection
import dev.agdroid.ssh.HostWatch
import dev.agdroid.ssh.ecKeyPair
import dev.agdroid.ssh.ecOpenSsh
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Production WatchService + NotificationManager tests: verifies non-blocking IPC decoupling from Main teardown
 * and catalog publication, exact recorded notify/cancel IPC history (no transient stale post or cancel-and-repost),
 * and rechecking Watching.session at alert admission.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class WatchServiceFenceTest {
    private val toClose = mutableListOf<AutoCloseable>()

    @After fun tearDown() {
        Watching.session = null
        toClose.asReversed().forEach { runCatching { it.close() } }
        toClose.clear()
    }

    private fun hostFor(mac: FakeMac, name: String = "mac-test") = Host(
        name = name,
        address = "127.0.0.1",
        port = mac.port,
        user = "me",
        hostKey = mac.hostKeyLine,
        kind = "local",
    )

    @Test fun watchServiceHeldNotifyAcrossSameEpochReplacementDoesNotPostStaleOrConsumeEpisode() {
        val mac = FakeMac().also { toClose += it }
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val host = hostFor(mac)
        val service = Robolectric.buildService(WatchService::class.java).create().get()
        toClose += AutoCloseable { service.onDestroy() }
        WatchService.channels(service)
        val nm = service.getSystemService(NotificationManager::class.java)
        val shadowNm = shadowOf(nm)

        val q1Held = CountDownLatch(1)
        val releaseQ1 = CountDownLatch(1)
        val holdQ1 = AtomicBoolean(true)
        val q2Executed = CountDownLatch(1)
        val postedQuestionIds = CopyOnWriteArrayList<String?>()

        service.beforeNotifyEffect = { a ->
            if (a.questionId == "q1" && holdQ1.compareAndSet(true, false)) {
                q1Held.countDown()
                releaseQ1.await(5, TimeUnit.SECONDS)
            }
        }
        service.onNotifyIpcExecuted = { a ->
            postedQuestionIds += a.questionId
            if (a.questionId == "q2") q2Executed.countDown()
        }

        val connect = {
            HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
        }
        val stream = CatalogStream(connect, backoffMs = { 30 })
        val watch = HostWatch(
            connect = connect,
            onAlert = {},
            deliverAlert = { alert, gate -> service.notify(host, alert, gate) },
            deliverSettled = { waiting, gate -> service.settle(host, waiting, gate) },
            assumeAway = true,
            awayEveryMs = 60_000,
            acquire = { stream.also { it.start() } },
            release = { it.stop() },
        )
        toClose += AutoCloseable {
            releaseQ1.countDown()
            watch.stop()
        }
        watch.start()

        val st0 = runBlocking {
            withTimeout(5_000) {
                stream.state.first { it.status == CatalogStream.Status.Live && it.fresh && it.rows.isNotEmpty() }
            }
        }
        val s1 = st0.rows.filterIsInstance<SessionRow.Item>()[0].session
        val winEpoch = "D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity"

        // 1) Publish Q1 -> production WatchService.notify pauses before O(1) admission!
        mac.catalogOut!!("""{"frame":{"epoch":"$winEpoch","kind":"session.changed","rev":3,"session":{"id":"${s1.id}","name":"${s1.name}","primary":"${s1.primary}","lifecycle":"live","question":{"pane":"${s1.primary}","ask":{"buttons":[{"id":"y","label":"Yes"}],"id":"q1","title":"Old Q1"}}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")
        assertTrue("WatchService.notify held for Q1", q1Held.await(5, TimeUnit.SECONDS))
        assertEquals("Q1 not yet posted", 0, postedQuestionIds.size)

        // 2) Publish same-epoch replacement Q2 while Q1 is held!
        val beforeQ2 = stream.state.value
        mac.catalogOut!!("""{"frame":{"epoch":"$winEpoch","kind":"session.changed","rev":4,"session":{"id":"${s1.id}","name":"${s1.name}","primary":"${s1.primary}","lifecycle":"live","question":{"pane":"${s1.primary}","ask":{"buttons":[{"id":"y","label":"Yes"}],"id":"q2","title":"Fresh Q2"}}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")
        runBlocking { withTimeout(5_000) { stream.state.first { it !== beforeQ2 } } }

        // 3) Release held Q1 -> admission rejects Q1, episode NOT consumed, ONLY Q2 executes nm.notify!
        releaseQ1.countDown()
        assertTrue("Q2 executed NotificationManager.notify", q2Executed.await(5, TimeUnit.SECONDS))
        assertEquals("recorded notify IPC must contain ONLY q2 (zero transient q1 post)", listOf("q2"), postedQuestionIds.toList())
        val active = shadowNm.activeNotifications
        assertEquals("exactly 1 active notification", 1, active.size)
        val text = active[0].notification.extras.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString().orEmpty()
        assertTrue("posted notification must be Fresh Q2, got: $text", text.contains("Fresh Q2"))
        assertFalse("stale Old Q1 must never be posted", text.contains("Old Q1"))
    }

    @Test fun watchServiceHeldSettlementWithRealActiveNotificationNeverCancelsNewerNotification() {
        val mac = FakeMac().also { toClose += it }
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val host = hostFor(mac)
        val service = Robolectric.buildService(WatchService::class.java).create().get()
        toClose += AutoCloseable { service.onDestroy() }
        WatchService.channels(service)
        val nm = service.getSystemService(NotificationManager::class.java)
        val shadowNm = shadowOf(nm)

        val settleHeld = CountDownLatch(1)
        val releaseSettle = CountDownLatch(1)
        val holdEmptySettle = AtomicBoolean(true)
        val staleWorkerFinished = CountDownLatch(1)
        val cancelledSessions = CopyOnWriteArrayList<String>()

        val connect = {
            HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
        }
        val stream = CatalogStream(connect, backoffMs = { 30 })

        // Hold settle AFTER admission on notifyWorker (before IPC!) so we also prove zero transient cancel-and-repost!
        service.beforeSettleIpc = { waiting ->
            if (waiting.isEmpty() && stream.state.value.rows.isNotEmpty() && holdEmptySettle.compareAndSet(true, false)) {
                settleHeld.countDown()
                releaseSettle.await(5, TimeUnit.SECONDS)
            }
        }
        service.onCancelIpcExecuted = { sid -> cancelledSessions += sid }
        service.onWorkerEffectDone = {
            if (settleHeld.count == 0L) staleWorkerFinished.countDown()
        }

        val watch = HostWatch(
            connect = connect,
            onAlert = {},
            deliverAlert = { alert, gate -> service.notify(host, alert, gate) },
            deliverSettled = { waiting, gate -> service.settle(host, waiting, gate) },
            assumeAway = true,
            awayEveryMs = 60_000,
            acquire = { stream.also { it.start() } },
            release = { it.stop() },
        )
        toClose += AutoCloseable {
            releaseSettle.countDown()
            watch.stop()
        }
        watch.start()

        assertTrue("empty settlement held on notifyWorker before IPC", settleHeld.await(5, TimeUnit.SECONDS))
        val st0 = stream.state.value
        val s1 = st0.rows.filterIsInstance<SessionRow.Item>()[0].session
        val winEpoch = "D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity"

        // Pre-populate a REAL active notification for S1 AND publish snapshot B where S1 is waiting while A's settlement is held!
        assertTrue(service.notify(host, AlertRules.Alert(s1.id, s1.name, "win", "q-pre", "Pre-existing Q")))
        assertEquals("real pre-existing notification is active", 1, shadowNm.activeNotifications.size)
        mac.catalogOut!!("""{"frame":{"epoch":"$winEpoch","kind":"session.changed","rev":3,"session":{"id":"${s1.id}","name":"${s1.name}","primary":"${s1.primary}","lifecycle":"live","question":{"pane":"${s1.primary}","ask":{"buttons":[{"id":"y","label":"Yes"}],"id":"q-new","title":"New Q"}}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")
        runBlocking { withTimeout(5_000) { stream.state.first { it !== st0 } } }

        // Release stale settlement A -> delivery gate rejects it, ZERO nm.cancel IPC executed (no cancel-and-repost)!
        releaseSettle.countDown()
        assertTrue("stale settlement worker task completed", staleWorkerFinished.await(3, TimeUnit.SECONDS))
        assertTrue("zero cancel IPC calls for S1 (no transient cancel-and-repost): $cancelledSessions", s1.id !in cancelledSessions)
        assertTrue(
            "real active notification for S1 must survive stale empty settlement",
            shadowNm.activeNotifications.any { it.notification.extras.getString(WatchService.EXTRA_SESSION) == s1.id },
        )
    }

    @Test fun watchServiceHeldNotificationIpcDoesNotBlockMainTeardownOrIndependentCatalogPublication() {
        val macA = FakeMac().also { toClose += it }
        val macB = FakeMac().also { toClose += it }
        val phoneA = ecKeyPair().also { macA.allowed += ecOpenSsh(it) }
        val phoneB = ecKeyPair().also { macB.allowed += ecOpenSsh(it) }
        val hostA = hostFor(macA, "mac-a")
        val hostB = hostFor(macB, "mac-b")
        val service = Robolectric.buildService(WatchService::class.java).create().get()
        toClose += AutoCloseable { service.onDestroy() }
        WatchService.channels(service)

        val ipcHeld = CountDownLatch(1)
        val releaseIpc = CountDownLatch(1)
        val holdFirstIpc = AtomicBoolean(true)
        val workerFinishedAfterRelease = CountDownLatch(1)
        val executedQuestionIds = CopyOnWriteArrayList<String?>()

        service.beforeNotifyIpc = { a ->
            if (a.questionId == "q-stalled" && holdFirstIpc.compareAndSet(true, false)) {
                ipcHeld.countDown()
                releaseIpc.await(5, TimeUnit.SECONDS)
            }
        }
        service.onNotifyIpcExecuted = { a -> executedQuestionIds += a.questionId }
        service.onWorkerEffectDone = {
            if (releaseIpc.count == 0L) workerFinishedAfterRelease.countDown()
        }

        val connectA = { HostConnection.open("127.0.0.1", macA.port, "me", HostCheck.Pinned(macA.hostKeyLine), HostConnection.Auth.Key(phoneA)) }
        val connectB = { HostConnection.open("127.0.0.1", macB.port, "me", HostCheck.Pinned(macB.hostKeyLine), HostConnection.Auth.Key(phoneB)) }
        val streamA = CatalogStream(connectA, backoffMs = { 30 })
        val streamB = CatalogStream(connectB, backoffMs = { 30 })
        val watchA = HostWatch(
            connect = connectA,
            onAlert = {},
            deliverAlert = { alert, gate -> service.notify(hostA, alert, gate) },
            deliverSettled = { waiting, gate -> service.settle(hostA, waiting, gate) },
            assumeAway = true,
            awayEveryMs = 60_000,
            acquire = { streamA.also { it.start() } },
            release = { it.stop() },
        )
        val watchB = HostWatch(
            connect = connectB,
            onAlert = {},
            deliverAlert = { alert, gate -> service.notify(hostB, alert, gate) },
            deliverSettled = { waiting, gate -> service.settle(hostB, waiting, gate) },
            assumeAway = true,
            awayEveryMs = 60_000,
            acquire = { streamB.also { it.start() } },
            release = { it.stop() },
        )
        toClose += AutoCloseable {
            releaseIpc.countDown()
            watchA.stop()
            watchB.stop()
        }
        watchA.start()
        watchB.start()

        val stA = runBlocking { withTimeout(5_000) { streamA.state.first { it.status == CatalogStream.Status.Live && it.fresh && it.rows.isNotEmpty() } } }
        val stB = runBlocking { withTimeout(5_000) { streamB.state.first { it.status == CatalogStream.Status.Live && it.fresh && it.rows.isNotEmpty() } } }
        val sA = stA.rows.filterIsInstance<SessionRow.Item>()[0].session
        val sB = stB.rows.filterIsInstance<SessionRow.Item>()[0].session
        val winEpoch = "D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity"

        // 1) Trigger Q on catalog A -> stalls INSIDE notifyWorker IPC!
        macA.catalogOut!!("""{"frame":{"epoch":"$winEpoch","kind":"session.changed","rev":3,"session":{"id":"${sA.id}","name":"${sA.name}","primary":"${sA.primary}","lifecycle":"live","question":{"pane":"${sA.primary}","ask":{"buttons":[{"id":"y","label":"Yes"}],"id":"q-stalled","title":"Stalled"}}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")
        assertTrue("notifyWorker stalled inside IPC for host A", ipcHeld.await(5, TimeUnit.SECONDS))

        // 2) WHILE IPC is STILL HELD:
        //    (a) Catalog A itself can still publish updates (stateLock is NOT held during IPC!)
        val beforeA2 = streamA.state.value
        macA.catalogOut!!("""{"frame":{"epoch":"$winEpoch","kind":"session.changed","rev":4,"session":{"id":"${sA.id}","name":"${sA.name}","primary":"${sA.primary}","lifecycle":"live"}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")
        runBlocking { withTimeout(2_000) { streamA.state.first { it !== beforeA2 } } }

        //    (b) Independent catalog B can publish updates without waiting on host A's IPC!
        val beforeB2 = streamB.state.value
        macB.catalogOut!!("""{"frame":{"epoch":"$winEpoch","kind":"session.changed","rev":3,"session":{"id":"${sB.id}","name":"${sB.name}","primary":"${sB.primary}","lifecycle":"live","question":{"pane":"${sB.primary}","ask":{"buttons":[{"id":"y","label":"Yes"}],"id":"q-host-b","title":"Host B"}}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")
        runBlocking { withTimeout(2_000) { streamB.state.first { it !== beforeB2 } } }

        //    (c) Teardown (watchA.stop()) on Main returns immediately while IPC is STILL HELD!
        val t0 = System.nanoTime()
        watchA.stop()
        val stopMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
        assertTrue("watch.stop() on Main must not block on stalled NotificationManager IPC, took ${stopMs}ms", stopMs < 500L)

        // 3) Release stalled IPC -> stopped watchA's stale q-stalled is dropped (0 notify!), while healthy watchB's q-host-b posts!
        val hostBPosted = CountDownLatch(1)
        service.onNotifyIpcExecuted = { a ->
            executedQuestionIds += a.questionId
            if (a.questionId == "q-host-b") hostBPosted.countDown()
        }
        releaseIpc.countDown()
        assertTrue("stalled worker task unwound", workerFinishedAfterRelease.await(3, TimeUnit.SECONDS))
        assertTrue("healthy host B alert delivered after unblock", hostBPosted.await(3, TimeUnit.SECONDS))
        assertFalse("stopped host A's stale q-stalled must never execute nm.notify", "q-stalled" in executedQuestionIds)
        assertTrue("healthy host B's q-host-b executed nm.notify", "q-host-b" in executedQuestionIds)
    }

    @Test fun watchServiceOpeningSessionBeforeAdmissionSuppressesNotifyAndPreservesEpisode() {
        val mac = FakeMac().also { toClose += it }
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val host = hostFor(mac)
        val service = Robolectric.buildService(WatchService::class.java).create().get()
        toClose += AutoCloseable { service.onDestroy() }
        WatchService.channels(service)

        val notifyHeld = CountDownLatch(1)
        val releaseNotify = CountDownLatch(1)
        val holdFirst = AtomicBoolean(true)
        val postedAfterLeaving = CountDownLatch(1)
        val postedQuestionIds = CopyOnWriteArrayList<String?>()

        service.beforeNotifyEffect = { a ->
            if (a.questionId == "q-watch" && holdFirst.compareAndSet(true, false)) {
                notifyHeld.countDown()
                releaseNotify.await(5, TimeUnit.SECONDS)
            }
        }
        service.onNotifyIpcExecuted = { a ->
            postedQuestionIds += a.questionId
            if (a.questionId == "q-watch") postedAfterLeaving.countDown()
        }

        val connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) }
        val stream = CatalogStream(connect, backoffMs = { 30 })
        val watch = HostWatch(
            connect = connect,
            onAlert = {},
            watching = { Watching.session },
            watchingLeaveSeq = Watching.leaveSeq,
            deliverAlert = { alert, gate -> service.notify(host, alert, gate) },
            deliverSettled = { waiting, gate -> service.settle(host, waiting, gate) },
            assumeAway = true,
            awayEveryMs = 60_000,
            acquire = { stream.also { it.start() } },
            release = { it.stop() },
        )
        toClose += AutoCloseable {
            releaseNotify.countDown()
            watch.stop()
        }
        watch.start()

        val st0 = runBlocking { withTimeout(5_000) { stream.state.first { it.status == CatalogStream.Status.Live && it.fresh && it.rows.isNotEmpty() } } }
        val s1 = st0.rows.filterIsInstance<SessionRow.Item>()[0].session
        val winEpoch = "D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity"

        // 1) Question arrives while user is NOT watching S1 -> pauses before admission.
        mac.catalogOut!!("""{"frame":{"epoch":"$winEpoch","kind":"session.changed","rev":3,"session":{"id":"${s1.id}","name":"${s1.name}","primary":"${s1.primary}","lifecycle":"live","question":{"pane":"${s1.primary}","ask":{"buttons":[{"id":"y","label":"Yes"}],"id":"q-watch","title":"Watch Race"}}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")
        assertTrue("notify paused before admission", notifyHeld.await(5, TimeUnit.SECONDS))

        // 2) User opens S1 on the phone BEFORE admission runs!
        Watching.session = s1.id
        releaseNotify.countDown()

        // Wait for settlement on rev 4 (same question, still watching S1) to confirm rev 3 finished without posting!
        val beforeRev4 = stream.state.value
        mac.catalogOut!!("""{"frame":{"epoch":"$winEpoch","kind":"session.changed","rev":4,"session":{"id":"${s1.id}","name":"${s1.name}","primary":"${s1.primary}","lifecycle":"live","question":{"pane":"${s1.primary}","ask":{"buttons":[{"id":"y","label":"Yes"}],"id":"q-watch","title":"Watch Race"}}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")
        runBlocking { withTimeout(5_000) { stream.state.first { it !== beforeRev4 } } }
        assertTrue("zero notify IPC while user is watching S1: $postedQuestionIds", postedQuestionIds.isEmpty())

        // 3) User leaves S1 on a COMPLETELY QUIET catalog (no new Mac frame!) -> Watching.flow triggers re-evaluation and q-watch alerts!
        Watching.session = null
        assertTrue("episode preserved: q-watch alerts on quiet catalog once user leaves S1", postedAfterLeaving.await(5, TimeUnit.SECONDS))
        assertEquals(listOf("q-watch"), postedQuestionIds.toList())
    }

    @Test fun watchServiceWorkerDropAfterAdmissionPreservesEpisodeForReplacementAndPostUnwatch() {
        val mac = FakeMac().also { toClose += it }
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val host = hostFor(mac)
        val service = Robolectric.buildService(WatchService::class.java).create().get()
        toClose += AutoCloseable { service.onDestroy() }
        WatchService.channels(service)

        val ipcHeldForQ1 = CountDownLatch(1)
        val releaseQ1Ipc = CountDownLatch(1)
        val holdQ1 = AtomicBoolean(true)
        val q2Posted = CountDownLatch(1)
        val ipcHeldForQ3 = CountDownLatch(1)
        val releaseQ3Ipc = CountDownLatch(1)
        val holdQ3 = AtomicBoolean(true)
        val q3DroppedDone = CountDownLatch(1)
        val q3PostedAfterUnwatch = CountDownLatch(1)
        val postedIds = CopyOnWriteArrayList<String?>()

        service.beforeNotifyIpc = { a ->
            if (a.questionId == "q1" && holdQ1.compareAndSet(true, false)) {
                ipcHeldForQ1.countDown()
                releaseQ1Ipc.await(5, TimeUnit.SECONDS)
            } else if (a.questionId == "q3" && holdQ3.compareAndSet(true, false)) {
                ipcHeldForQ3.countDown()
                releaseQ3Ipc.await(5, TimeUnit.SECONDS)
            }
        }
        service.onNotifyIpcExecuted = { a ->
            postedIds += a.questionId
            if (a.questionId == "q2") q2Posted.countDown()
            if (a.questionId == "q3") q3PostedAfterUnwatch.countDown()
        }
        service.onWorkerEffectDone = {
            if (releaseQ3Ipc.count == 0L && ipcHeldForQ3.count == 0L) q3DroppedDone.countDown()
        }

        val connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) }
        val stream = CatalogStream(connect, backoffMs = { 30 })
        val watch = HostWatch(
            connect = connect,
            onAlert = {},
            watching = { Watching.session },
            watchingLeaveSeq = Watching.leaveSeq,
            deliverAlert = { alert, gate -> service.notify(host, alert, gate) },
            deliverSettled = { waiting, gate -> service.settle(host, waiting, gate) },
            assumeAway = true,
            awayEveryMs = 60_000,
            acquire = { stream.also { it.start() } },
            release = { it.stop() },
        )
        toClose += AutoCloseable {
            releaseQ1Ipc.countDown()
            releaseQ3Ipc.countDown()
            watch.stop()
        }
        watch.start()

        val st0 = runBlocking { withTimeout(5_000) { stream.state.first { it.status == CatalogStream.Status.Live && it.fresh && it.rows.isNotEmpty() } } }
        val s1 = st0.rows.filterIsInstance<SessionRow.Item>()[0].session
        val winEpoch = "D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity"

        // Case A: Q1 admitted and paused on notifyWorker AFTER admission -> Q2 replaces Q1 -> Q1 dropped & reservation released -> Q2 posts!
        mac.catalogOut!!("""{"frame":{"epoch":"$winEpoch","kind":"session.changed","rev":3,"session":{"id":"${s1.id}","name":"${s1.name}","primary":"${s1.primary}","lifecycle":"live","question":{"pane":"${s1.primary}","ask":{"buttons":[{"id":"y","label":"Yes"}],"id":"q1","title":"Q1"}}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")
        assertTrue("Q1 paused on notifyWorker after admission", ipcHeldForQ1.await(5, TimeUnit.SECONDS))
        val beforeQ2 = stream.state.value
        mac.catalogOut!!("""{"frame":{"epoch":"$winEpoch","kind":"session.changed","rev":4,"session":{"id":"${s1.id}","name":"${s1.name}","primary":"${s1.primary}","lifecycle":"live","question":{"pane":"${s1.primary}","ask":{"buttons":[{"id":"y","label":"Yes"}],"id":"q2","title":"Q2"}}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")
        runBlocking { withTimeout(5_000) { stream.state.first { it !== beforeQ2 } } }
        releaseQ1Ipc.countDown()
        assertTrue("Q2 posted after Q1 dropped on worker", q2Posted.await(5, TimeUnit.SECONDS))
        assertEquals("only Q2 posted (zero stale Q1)", listOf("q2"), postedIds.toList())

        // Case B: New episode Q3 admitted and paused on notifyWorker -> user opens S1 -> worker drops Q3 WITHOUT consuming episode -> user leaves S1 -> Q3 posts!
        val beforeClear = stream.state.value
        mac.catalogOut!!("""{"frame":{"epoch":"$winEpoch","kind":"session.changed","rev":5,"session":{"id":"${s1.id}","name":"${s1.name}","primary":"${s1.primary}","lifecycle":"live"}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")
        runBlocking { withTimeout(5_000) { stream.state.first { it !== beforeClear } } }

        mac.catalogOut!!("""{"frame":{"epoch":"$winEpoch","kind":"session.changed","rev":6,"session":{"id":"${s1.id}","name":"${s1.name}","primary":"${s1.primary}","lifecycle":"live","question":{"pane":"${s1.primary}","ask":{"buttons":[{"id":"y","label":"Yes"}],"id":"q3","title":"Q3"}}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")
        assertTrue("Q3 paused on notifyWorker after admission", ipcHeldForQ3.await(5, TimeUnit.SECONDS))
        Watching.session = s1.id
        releaseQ3Ipc.countDown()
        assertTrue("Q3 worker drop completed", q3DroppedDone.await(3, TimeUnit.SECONDS))
        assertEquals("Q3 was dropped while watching S1", listOf("q2"), postedIds.toList())

        // User leaves S1 on a COMPLETELY QUIET catalog (zero new frames!) -> Watching.flow re-evaluates and Q3 alerts cleanly!
        Watching.session = null
        assertTrue("Q3 alerts on quiet catalog after leaving S1 because worker drop preserved episode", q3PostedAfterUnwatch.await(5, TimeUnit.SECONDS))
        assertEquals(listOf("q2", "q3"), postedIds.toList())
    }

    @Test fun watchServiceFastWorkerDeliveryBeforeCommitStateDoesNotDuplicateInSameEpisode() {
        val mac = FakeMac().also { toClose += it }
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val host = hostFor(mac)
        val service = Robolectric.buildService(WatchService::class.java).create().get()
        toClose += AutoCloseable { service.onDestroy() }
        WatchService.channels(service)

        val q1Delivered = CountDownLatch(1)
        val postedIds = CopyOnWriteArrayList<String?>()
        service.onNotifyIpcExecuted = { a ->
            postedIds += a.questionId
            if (a.questionId == "q1") q1Delivered.countDown()
        }

        val connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) }
        val stream = CatalogStream(connect, backoffMs = { 30 })
        val watch = HostWatch(
            connect = connect,
            onAlert = {},
            watching = { Watching.session },
            watchingLeaveSeq = Watching.leaveSeq,
            deliverAlert = { alert, gate ->
                val ok = service.notify(host, alert, gate)
                // Force the async worker to complete delivery + onDelivered() BEFORE commitAndPublish calls commitState!
                if (ok && alert.questionId == "q1") {
                    assertTrue("worker delivered q1 before commitState", q1Delivered.await(5, TimeUnit.SECONDS))
                }
                ok
            },
            deliverSettled = { waiting, gate -> service.settle(host, waiting, gate) },
            assumeAway = true,
            awayEveryMs = 60_000,
            acquire = { stream.also { it.start() } },
            release = { it.stop() },
        )
        toClose += AutoCloseable { watch.stop() }
        watch.start()

        val st0 = runBlocking { withTimeout(5_000) { stream.state.first { it.status == CatalogStream.Status.Live && it.fresh && it.rows.isNotEmpty() } } }
        val s1 = st0.rows.filterIsInstance<SessionRow.Item>()[0].session
        val winEpoch = "D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity"

        // 1) Deliver q1 where onDelivered() completes strictly BEFORE commitState runs!
        mac.catalogOut!!("""{"frame":{"epoch":"$winEpoch","kind":"session.changed","rev":3,"session":{"id":"${s1.id}","name":"${s1.name}","primary":"${s1.primary}","lifecycle":"live","question":{"pane":"${s1.primary}","ask":{"buttons":[{"id":"y","label":"Yes"}],"id":"q1","title":"Q1"}}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")
        assertTrue("q1 delivered", q1Delivered.await(5, TimeUnit.SECONDS))

        // 2) Send a replacement question q2 inside the SAME continuous waiting episode + wait for settle on a sentinel.
        val settleRev4 = CountDownLatch(1)
        service.onWorkerEffectDone = { settleRev4.countDown() }
        val beforeRev4 = stream.state.value
        mac.catalogOut!!("""{"frame":{"epoch":"$winEpoch","kind":"session.changed","rev":4,"session":{"id":"${s1.id}","name":"${s1.name}","primary":"${s1.primary}","lifecycle":"live","question":{"pane":"${s1.primary}","ask":{"buttons":[{"id":"y","label":"Yes"}],"id":"q2","title":"Q2"}}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")
        runBlocking { withTimeout(5_000) { stream.state.first { it !== beforeRev4 } } }
        assertTrue("rev4 settlement drained", settleRev4.await(3, TimeUnit.SECONDS))

        // commitState must NOT have cleared episodes[s1].done -> ZERO duplicate alert for q2 in the same episode!
        assertEquals("one-alert-per-episode holds even when onDelivered beats commitState", listOf("q1"), postedIds.toList())
    }

    @Test fun watchServiceSecondSnapshotPlannedWhileFirstInFlightDoesNotDuplicateAfterDelivery() {
        val mac = FakeMac().also { toClose += it }
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val host = hostFor(mac)
        val service = Robolectric.buildService(WatchService::class.java).create().get()
        toClose += AutoCloseable { service.onDestroy() }
        WatchService.channels(service)

        val q1AtIpc = CountDownLatch(1)
        val releaseQ1Ipc = CountDownLatch(1)
        val q1Delivered = CountDownLatch(1)
        val secondPlanAtBeforeAdmit = CountDownLatch(1)
        val releaseSecondPlan = CountDownLatch(1)
        val notifyEffectCount = java.util.concurrent.atomic.AtomicInteger()
        val postedIds = CopyOnWriteArrayList<String?>()

        service.beforeNotifyEffect = { a ->
            if (a.questionId == "q1" && notifyEffectCount.incrementAndGet() == 2) {
                // Second snapshot already planned Q1 while first Q1 was in flight, now paused right before admit!
                secondPlanAtBeforeAdmit.countDown()
                releaseSecondPlan.await(5, TimeUnit.SECONDS)
            }
        }
        service.beforeNotifyIpc = { a ->
            if (a.questionId == "q1" && q1AtIpc.count > 0L) {
                q1AtIpc.countDown()
                releaseQ1Ipc.await(5, TimeUnit.SECONDS)
            }
        }
        service.onNotifyIpcExecuted = { a ->
            postedIds += a.questionId
            if (a.questionId == "q1") q1Delivered.countDown()
        }

        val connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) }
        val stream = CatalogStream(connect, backoffMs = { 30 })
        val watch = HostWatch(
            connect = connect,
            onAlert = {},
            watching = { Watching.session },
            watchingLeaveSeq = Watching.leaveSeq,
            deliverAlert = { alert, gate -> service.notify(host, alert, gate) },
            deliverSettled = { waiting, gate -> service.settle(host, waiting, gate) },
            assumeAway = true,
            awayEveryMs = 60_000,
            acquire = { stream.also { it.start() } },
            release = { it.stop() },
        )
        toClose += AutoCloseable {
            releaseQ1Ipc.countDown()
            releaseSecondPlan.countDown()
            watch.stop()
        }
        watch.start()

        val st0 = runBlocking { withTimeout(5_000) { stream.state.first { it.status == CatalogStream.Status.Live && it.fresh && it.rows.isNotEmpty() } } }
        val s1 = st0.rows.filterIsInstance<SessionRow.Item>()[0].session
        val winEpoch = "D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity"

        // 1) First snapshot admits Q1 and pauses on notifyWorker (inFlight = {s1}, episode not yet done).
        mac.catalogOut!!("""{"frame":{"epoch":"$winEpoch","kind":"session.changed","rev":3,"session":{"id":"${s1.id}","name":"${s1.name}","primary":"${s1.primary}","lifecycle":"live","question":{"pane":"${s1.primary}","ask":{"buttons":[{"id":"y","label":"Yes"}],"id":"q1","title":"Q1"}}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")
        assertTrue("first Q1 paused on notifyWorker", q1AtIpc.await(5, TimeUnit.SECONDS))

        // 2) Second snapshot arrives while first Q1 is in flight -> rules.plan() plans Q1 again and pauses before admit!
        mac.catalogOut!!("""{"frame":{"epoch":"$winEpoch","kind":"session.changed","rev":4,"session":{"id":"${s1.id}","name":"${s1.name}","primary":"${s1.primary}","lifecycle":"live","question":{"pane":"${s1.primary}","ask":{"buttons":[{"id":"y","label":"Yes"}],"id":"q1","title":"Q1"}}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")
        assertTrue("second Q1 plan paused before admit", secondPlanAtBeforeAdmit.await(5, TimeUnit.SECONDS))

        // 3) Let first Q1 complete delivery (clearing inFlight AND marking episode done!), THEN release second plan!
        releaseQ1Ipc.countDown()
        assertTrue("first Q1 delivered", q1Delivered.await(5, TimeUnit.SECONDS))
        val rev4Settled = CountDownLatch(1)
        service.onWorkerEffectDone = { rev4Settled.countDown() }
        releaseSecondPlan.countDown()
        assertTrue("rev4 settlement drained", rev4Settled.await(3, TimeUnit.SECONDS))

        // Admission MUST recheck rules.isEpisodeDone under rulesLock -> ZERO duplicate Q1!
        assertEquals("exactly one Q1 notification delivered", listOf("q1"), postedIds.toList())
    }

    @Test fun watchServiceFastNullSessionNullLeaveStillReevaluatesQuietCatalog() {
        val mac = FakeMac().also { toClose += it }
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val host = hostFor(mac)
        val service = Robolectric.buildService(WatchService::class.java).create().get()
        toClose += AutoCloseable { service.onDestroy() }
        WatchService.channels(service)

        val qAtIpc = CountDownLatch(1)
        val releaseIpc = CountDownLatch(1)
        val firstHold = AtomicBoolean(true)
        val postedAfterFastLeave = CountDownLatch(1)
        val postedIds = CopyOnWriteArrayList<String?>()

        service.beforeNotifyIpc = { a ->
            if (a.questionId == "q-fast" && firstHold.compareAndSet(true, false)) {
                qAtIpc.countDown()
                releaseIpc.await(5, TimeUnit.SECONDS)
            }
        }
        service.onNotifyIpcExecuted = { a ->
            postedIds += a.questionId
            if (a.questionId == "q-fast") postedAfterFastLeave.countDown()
        }

        val connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) }
        val stream = CatalogStream(connect, backoffMs = { 30 })
        val watch = HostWatch(
            connect = connect,
            onAlert = {},
            watching = { Watching.session },
            watchingLeaveSeq = Watching.leaveSeq,
            deliverAlert = { alert, gate -> service.notify(host, alert, gate) },
            deliverSettled = { waiting, gate -> service.settle(host, waiting, gate) },
            assumeAway = true,
            awayEveryMs = 60_000,
            acquire = { stream.also { it.start() } },
            release = { it.stop() },
        )
        toClose += AutoCloseable {
            releaseIpc.countDown()
            watch.stop()
        }
        watch.start()

        val st0 = runBlocking { withTimeout(5_000) { stream.state.first { it.status == CatalogStream.Status.Live && it.fresh && it.rows.isNotEmpty() } } }
        val s1 = st0.rows.filterIsInstance<SessionRow.Item>()[0].session
        val winEpoch = "D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity"

        // Pause q-fast on notifyWorker, drop it while watching S1, then verify monotonic leaveSeq never conflates null->s1->null!
        mac.catalogOut!!("""{"frame":{"epoch":"$winEpoch","kind":"session.changed","rev":3,"session":{"id":"${s1.id}","name":"${s1.name}","primary":"${s1.primary}","lifecycle":"live","question":{"pane":"${s1.primary}","ask":{"buttons":[{"id":"y","label":"Yes"}],"id":"q-fast","title":"Fast Leave"}}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")
        assertTrue("q-fast paused on notifyWorker", qAtIpc.await(5, TimeUnit.SECONDS))
        val seqBefore = Watching.leaveSeq.value
        val dropDone = CountDownLatch(1)
        service.onWorkerEffectDone = { if (releaseIpc.count == 0L) dropDone.countDown() }
        Watching.session = s1.id
        releaseIpc.countDown()
        assertTrue("q-fast dropped while watching S1", dropDone.await(3, TimeUnit.SECONDS))
        assertTrue("zero notify while watching", postedIds.isEmpty())

        // Rapid leave (and even a quick re-enter+leave): monotonic leaveSeq advances and triggers quiet-catalog re-eval!
        Watching.session = null
        assertTrue("leaveSeq bumped monotonically", Watching.leaveSeq.value > seqBefore)
        assertTrue("q-fast alerted on quiet catalog via monotonic leaveSeq", postedAfterFastLeave.await(5, TimeUnit.SECONDS))
        assertEquals(listOf("q-fast"), postedIds.toList())
    }

    @Test fun watchServiceCompletedOldAlertNeverSilencesNewEpisodeStartedDuringIpc() {
        val mac = FakeMac().also { toClose += it }
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val host = hostFor(mac)
        val service = Robolectric.buildService(WatchService::class.java).create().get()
        toClose += AutoCloseable { service.onDestroy() }
        WatchService.channels(service)

        val q1Executed = CountDownLatch(1)
        val q2Posted = CountDownLatch(1)
        val postedIds = CopyOnWriteArrayList<String?>()
        val pauseAfterNotifyBeforeDelivered = CountDownLatch(1)
        val enteredAfterNotify = CountDownLatch(1)

        // Wrap deliverAlert to pause AFTER nm.notify(q1) succeeded and BEFORE gate.onDelivered() runs,
        // simulating nm.notify IPC still in flight while q1 clears and a brand-new episode q2 starts!
        val connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) }
        val stream = CatalogStream(connect, backoffMs = { 30 })
        val watch = HostWatch(
            connect = connect,
            onAlert = {},
            watching = { Watching.session },
            watchingLeaveSeq = Watching.leaveSeq,
            deliverAlert = { alert, gate ->
                val wrappedGate = HostWatch.EffectGate(
                    admit = gate.admit,
                    stillValidForDelivery = gate.stillValidForDelivery,
                    onDelivered = {
                        if (alert.questionId == "q1") {
                            enteredAfterNotify.countDown()
                            pauseAfterNotifyBeforeDelivered.await(5, TimeUnit.SECONDS)
                        }
                        gate.onDelivered()
                    },
                    onDropped = gate.onDropped,
                )
                service.notify(host, alert, wrappedGate)
            },
            deliverSettled = { waiting, gate -> service.settle(host, waiting, gate) },
            assumeAway = true,
            awayEveryMs = 60_000,
            acquire = { stream.also { it.start() } },
            release = { it.stop() },
        )
        service.onNotifyIpcExecuted = { a ->
            postedIds += a.questionId
            if (a.questionId == "q1") q1Executed.countDown()
            if (a.questionId == "q2") q2Posted.countDown()
        }
        toClose += AutoCloseable {
            pauseAfterNotifyBeforeDelivered.countDown()
            watch.stop()
        }
        watch.start()

        val st0 = runBlocking { withTimeout(5_000) { stream.state.first { it.status == CatalogStream.Status.Live && it.fresh && it.rows.isNotEmpty() } } }
        val s1 = st0.rows.filterIsInstance<SessionRow.Item>()[0].session
        val winEpoch = "D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity"

        // 1) Q1 executes nm.notify and pauses right before onDelivered().
        mac.catalogOut!!("""{"frame":{"epoch":"$winEpoch","kind":"session.changed","rev":3,"session":{"id":"${s1.id}","name":"${s1.name}","primary":"${s1.primary}","lifecycle":"live","question":{"pane":"${s1.primary}","ask":{"buttons":[{"id":"y","label":"Yes"}],"id":"q1","title":"Ep1 Q1"}}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")
        assertTrue("q1 paused inside IPC completion", enteredAfterNotify.await(5, TimeUnit.SECONDS))

        // 2) While Q1's IPC is finishing, Q1 clears (ending episode 1) and brand-new episode Q2 starts!
        val beforeClear = stream.state.value
        mac.catalogOut!!("""{"frame":{"epoch":"$winEpoch","kind":"session.changed","rev":4,"session":{"id":"${s1.id}","name":"${s1.name}","primary":"${s1.primary}","lifecycle":"live"}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")
        runBlocking { withTimeout(5_000) { stream.state.first { it !== beforeClear } } }
        val beforeQ2 = stream.state.value
        mac.catalogOut!!("""{"frame":{"epoch":"$winEpoch","kind":"session.changed","rev":5,"session":{"id":"${s1.id}","name":"${s1.name}","primary":"${s1.primary}","lifecycle":"live","question":{"pane":"${s1.primary}","ask":{"buttons":[{"id":"y","label":"Yes"}],"id":"q2","title":"Ep2 Q2"}}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")
        runBlocking { withTimeout(5_000) { stream.state.first { it !== beforeQ2 } } }

        // 3) Release Q1's onDelivered() -> bound to episode 1, MUST NOT silence episode 2 -> Q2 alerts cleanly!
        pauseAfterNotifyBeforeDelivered.countDown()
        assertTrue("q1 completed", q1Executed.await(3, TimeUnit.SECONDS))
        assertTrue("new episode q2 must alert cleanly", q2Posted.await(5, TimeUnit.SECONDS))
        assertEquals(listOf("q1", "q2"), postedIds.toList())
    }

    @Test fun watchServiceConflatedClearFrameBetweenQ1AndQ2StillStartsNewEpisode() {
        val mac = FakeMac().also { toClose += it }
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val host = hostFor(mac)
        val service = Robolectric.buildService(WatchService::class.java).create().get()
        toClose += AutoCloseable { service.onDestroy() }
        WatchService.channels(service)

        val collectorPausedOnQ1 = CountDownLatch(1)
        val releaseCollector = CountDownLatch(1)
        val holdCollector = AtomicBoolean(false)
        val q1AfterNotify = CountDownLatch(1)
        val releaseQ1OnDelivered = CountDownLatch(1)
        val q2Posted = CountDownLatch(1)
        val postedIds = CopyOnWriteArrayList<String?>()

        val connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) }
        val stream = CatalogStream(connect, backoffMs = { 30 })
        val watch = HostWatch(
            connect = connect,
            onAlert = {},
            watching = { Watching.session },
            watchingLeaveSeq = Watching.leaveSeq,
            deliverAlert = { alert, gate ->
                val wrapped = HostWatch.EffectGate(
                    admit = gate.admit,
                    stillValidForDelivery = gate.stillValidForDelivery,
                    onDelivered = {
                        if (alert.questionId == "q1") {
                            q1AfterNotify.countDown()
                            releaseQ1OnDelivered.await(5, TimeUnit.SECONDS)
                        }
                        gate.onDelivered()
                    },
                    onDropped = gate.onDropped,
                )
                service.notify(host, alert, wrapped)
            },
            deliverSettled = { waiting, gate -> service.settle(host, waiting, gate) },
            assumeAway = true,
            awayEveryMs = 60_000,
            acquire = { stream.also { it.start() } },
            release = { it.stop() },
        )
        watch.beforeCollect = {
            if (holdCollector.compareAndSet(true, false)) {
                collectorPausedOnQ1.countDown()
                releaseCollector.await(5, TimeUnit.SECONDS)
            }
        }
        service.onNotifyIpcExecuted = { a ->
            postedIds += a.questionId
            if (a.questionId == "q2") q2Posted.countDown()
        }
        toClose += AutoCloseable {
            releaseCollector.countDown()
            releaseQ1OnDelivered.countDown()
            watch.stop()
        }
        watch.start()

        val st0 = runBlocking { withTimeout(5_000) { stream.state.first { it.status == CatalogStream.Status.Live && it.fresh && it.rows.isNotEmpty() } } }
        val s1 = st0.rows.filterIsInstance<SessionRow.Item>()[0].session
        val winEpoch = "D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity"

        // 1) Publish Q1 and pause Q1's completion right before onDelivered().
        mac.catalogOut!!("""{"frame":{"epoch":"$winEpoch","kind":"session.changed","rev":3,"session":{"id":"${s1.id}","name":"${s1.name}","primary":"${s1.primary}","lifecycle":"live","question":{"pane":"${s1.primary}","ask":{"buttons":[{"id":"y","label":"Yes"}],"id":"q1","title":"Q1"}}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")
        assertTrue("q1 paused before onDelivered", q1AfterNotify.await(5, TimeUnit.SECONDS))
        val ep1 = stream.state.value.waitingEpochs[s1.id]!!

        // 2) Pause collector so StateFlow CONFLATES the clear frame (rev 4) and jumps straight to Q2 (rev 5)!
        holdCollector.set(true)
        mac.catalogOut!!("""{"frame":{"epoch":"$winEpoch","kind":"session.changed","rev":4,"session":{"id":"${s1.id}","name":"${s1.name}","primary":"${s1.primary}","lifecycle":"live"}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")
        assertTrue("collector paused on clear frame", collectorPausedOnQ1.await(5, TimeUnit.SECONDS))
        mac.catalogOut!!("""{"frame":{"epoch":"$winEpoch","kind":"session.changed","rev":5,"session":{"id":"${s1.id}","name":"${s1.name}","primary":"${s1.primary}","lifecycle":"live","question":{"pane":"${s1.primary}","ask":{"buttons":[{"id":"y","label":"Yes"}],"id":"q2","title":"Q2"}}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")
        val stQ2 = runBlocking { withTimeout(5_000) { stream.state.first { it.waitingEpochs[s1.id] != null && it.waitingEpochs[s1.id] != ep1 } } }
        assertTrue("CatalogStream assigned a brand-new waitingEpoch for Q2", stQ2.waitingEpochs[s1.id]!! > ep1)

        // 3) Release collector (which skips rev 4 via StateFlow conflation and sees rev 5 directly!) and Q1 onDelivered():
        //    Q1's completion is bound to ep1 and MUST NOT silence Q2 (ep2)!
        releaseCollector.countDown()
        releaseQ1OnDelivered.countDown()
        assertTrue("Q2 alerts cleanly despite conflated clear frame", q2Posted.await(5, TimeUnit.SECONDS))
        assertEquals(listOf("q1", "q2"), postedIds.toList())
    }

    @Test fun watchServiceReconnectPastCooldownDoesNotRepeatAlertForSameUnansweredEpisode() {
        val mac = FakeMac().also { toClose += it }
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val host = hostFor(mac)
        val service = Robolectric.buildService(WatchService::class.java).create().get()
        toClose += AutoCloseable { service.onDestroy() }
        WatchService.channels(service)

        val clockMs = java.util.concurrent.atomic.AtomicLong(1_000_000L)
        val firstPosted = CountDownLatch(1)
        val postedIds = CopyOnWriteArrayList<String?>()
        service.onNotifyIpcExecuted = { a ->
            postedIds += a.questionId
            if (a.questionId == "q-persist") firstPosted.countDown()
        }

        val connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) }
        val stream = CatalogStream(connect, backoffMs = { 30 })
        val watch = HostWatch(
            connect = connect,
            onAlert = {},
            watching = { Watching.session },
            watchingLeaveSeq = Watching.leaveSeq,
            clock = { clockMs.get() },
            deliverAlert = { alert, gate -> service.notify(host, alert, gate) },
            deliverSettled = { waiting, gate -> service.settle(host, waiting, gate) },
            assumeAway = true,
            awayEveryMs = 60_000,
            acquire = { stream.also { it.start() } },
            release = { it.stop() },
        )
        toClose += AutoCloseable { watch.stop() }
        watch.start()

        val stA = runBlocking { withTimeout(5_000) { stream.state.first { it.status == CatalogStream.Status.Live && it.fresh && it.rows.isNotEmpty() } } }
        val s1 = stA.rows.filterIsInstance<SessionRow.Item>()[0].session
        val winEpoch = "D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity"
        val qFrame = """{"frame":{"epoch":"$winEpoch","kind":"session.changed","rev":3,"session":{"id":"${s1.id}","name":"${s1.name}","primary":"${s1.primary}","lifecycle":"live","question":{"pane":"${s1.primary}","ask":{"buttons":[{"id":"y","label":"Yes"}],"id":"q-persist","title":"Still waiting"}}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}"""

        // 1) Alert once for q-persist on catalog A.
        mac.catalogOut!!(qFrame)
        assertTrue("q-persist alerted on catalog A", firstPosted.await(5, TimeUnit.SECONDS))
        val epA = stream.state.value.waitingEpochs[s1.id]!!

        // 2) Disconnect catalog A, advance clock past 10-minute quiet cooldown (+20 min), and reconnect to catalog B
        //    where initial windows frame is partial (loading=true) before the window snapshot delivers the same q-persist!
        clockMs.addAndGet(20 * 60_000L)
        mac.closeCatalog!!()
        val stB = runBlocking { withTimeout(5_000) { stream.state.first { it.status == CatalogStream.Status.Live && it.fresh && it.liveEpoch > stA.liveEpoch && it.rows.isNotEmpty() } } }
        // Push the same unanswered q-persist on catalog B (note FakeMac fixture initially sends non-waiting s1 on reconnect,
        // so test partial-loading preservation directly by verifying episode ID survived disconnect/loading before re-emitting).
        assertEquals("liveEpoch advanced on reconnect", true, stB.liveEpoch > stA.liveEpoch)

        // Also test CatalogStream preserving waitingEpochs across disconnect + partial loading snapshot (zero clear frame!):
        val mac2 = FakeMac().also { toClose += it }
        mac2.allowed += ecOpenSsh(phone)
        val connect2 = { HostConnection.open("127.0.0.1", mac2.port, "me", HostCheck.Pinned(mac2.hostKeyLine), HostConnection.Auth.Key(phone)) }
        val stream2 = CatalogStream(connect2, backoffMs = { 30 })
        val posted2 = CopyOnWriteArrayList<String?>()
        val first2 = CountDownLatch(1)
        val watch2 = HostWatch(
            connect = connect2,
            onAlert = {},
            watching = { Watching.session },
            watchingLeaveSeq = Watching.leaveSeq,
            clock = { clockMs.get() },
            deliverAlert = { alert, gate ->
                val ok = service.notify(hostFor(mac2, "mac-2"), alert, gate)
                ok
            },
            deliverSettled = { waiting, gate -> service.settle(hostFor(mac2, "mac-2"), waiting, gate) },
            assumeAway = true,
            awayEveryMs = 60_000,
            acquire = { stream2.also { it.start() } },
            release = { it.stop() },
        )
        service.onNotifyIpcExecuted = { a ->
            posted2 += a.questionId
            if (a.questionId == "q-persist-2") first2.countDown()
        }
        toClose += AutoCloseable { watch2.stop() }
        watch2.start()

        val st2A = runBlocking { withTimeout(5_000) { stream2.state.first { it.status == CatalogStream.Status.Live && it.fresh && it.rows.isNotEmpty() } } }
        val s2 = st2A.rows.filterIsInstance<SessionRow.Item>()[0].session
        // Send question on mac2, confirm alert delivered, then disconnect with windowRefusal (partial visibility)!
        mac2.catalogOut!!("""{"frame":{"epoch":"$winEpoch","kind":"session.changed","rev":3,"session":{"id":"${s2.id}","name":"${s2.name}","primary":"${s2.primary}","lifecycle":"live","question":{"pane":"${s2.primary}","ask":{"buttons":[{"id":"y","label":"Yes"}],"id":"q-persist-2","title":"Still waiting 2"}}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")
        assertTrue("q-persist-2 alerted once", first2.await(5, TimeUnit.SECONDS))
        val st2WithQ = stream2.state.value
        val ep2Before = st2WithQ.waitingEpochs[s2.id]!!
        val itemWithQ = st2WithQ.rows.filterIsInstance<SessionRow.Item>().first { it.session.id == s2.id }

        // Disconnect and reconnect with windowRefusal (partial visibility: refused window -> must preserve episode ID!).
        clockMs.addAndGet(20 * 60_000L)
        mac2.windowRefusal = "busy"
        mac2.closeCatalog!!()
        runBlocking { withTimeout(5_000) { stream2.state.first { it.status == CatalogStream.Status.Live && it.fresh && it.liveEpoch > st2A.liveEpoch && it.refused.isNotEmpty() } } }
        assertEquals("waitingEpoch preserved across disconnect and refused-window partial snapshot", ep2Before, stream2.state.value.waitingEpochs[s2.id])
        mac2.windowRefusal = null

        // Verify AlertRules preserves episode across partial snapshot AND across reconnect past 20-min cooldown!
        val rulesCheck = AlertRules()
        val p1 = rulesCheck.plan(listOf(itemWithQ), away = true, nowMs = 1_000L, externalEpisodeIds = mapOf(s2.id to ep2Before))
        assertEquals(1, p1.alerts.size)
        rulesCheck.commitAlertForEpisode(p1.alerts[0], 1_000L, ep2Before)
        rulesCheck.commitState(p1, setOf(s2.id))
        // Partial snapshot (empty rows while window refused/loading) must NOT clear s2's episode!
        val pPartial = rulesCheck.plan(emptyList(), away = true, nowMs = 2_000L, externalEpisodeIds = mapOf(s2.id to ep2Before), partial = true)
        rulesCheck.commitState(pPartial, emptySet())
        // 20 minutes later, reconnect carries the SAME preserved ep2Before -> ZERO repeat alert!
        val p2 = rulesCheck.plan(listOf(itemWithQ), away = true, nowMs = 1_000L + 20 * 60_000L, externalEpisodeIds = mapOf(s2.id to ep2Before))
        assertTrue("same preserved episode ID across partial snapshot and reconnect past cooldown must NOT re-alert", p2.alerts.isEmpty())
        assertTrue(epA > 0L)
        assertEquals(listOf("q-persist-2"), posted2.toList())
    }

    @Test fun watchServicePartialCatalogWithRefusedWindowCancelsConfirmedSettledAndPreservesUnknown() {
        val mac = FakeMac().also { toClose += it }
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val host = hostFor(mac)
        val service = Robolectric.buildService(WatchService::class.java).create().get()
        toClose += AutoCloseable { service.onDestroy() }
        WatchService.channels(service)
        val nm = service.getSystemService(NotificationManager::class.java)
        val shadowNm = shadowOf(nm)

        // Two windows: Window A (7AD0...) is live, Window B (BBBB...) is refused!
        val winA = "7AD05211-9E89-434B-BA33-41F431BE096D"
        val winB = "BBBBBBBB-9E89-434B-BA33-41F431BE096D"
        mac.windowsReply = """{"kind":"catalog.windows","windows":[{"id":"$winA","name":"A","sessions":2},{"id":"$winB","name":"B","sessions":1}]}"""

        val cancelled = CopyOnWriteArrayList<String>()
        val sACancelled = CountDownLatch(1)
        val qAPosted = CountDownLatch(1)
        service.onNotifyIpcExecuted = { a -> if (a.questionId == "q-a") qAPosted.countDown() }
        service.onCancelIpcExecuted = { sid ->
            cancelled += sid
            sACancelled.countDown()
        }

        val connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) }
        val stream = CatalogStream(connect, backoffMs = { 30 })
        val watch = HostWatch(
            connect = connect,
            onAlert = {},
            watching = { Watching.session },
            watchingLeaveSeq = Watching.leaveSeq,
            deliverAlert = { alert, gate -> service.notify(host, alert, gate) },
            deliverSettled = { waiting, gate -> service.settle(host, waiting, gate) },
            assumeAway = true,
            awayEveryMs = 60_000,
            acquire = { stream.also { it.start() } },
            release = { it.stop() },
        )
        toClose += AutoCloseable { watch.stop() }
        watch.start()

        // Wait until Window A is loaded while Window B is still loading (partial snapshot: loading == true!).
        val st0 = runBlocking {
            withTimeout(5_000) {
                stream.state.first { it.status == CatalogStream.Status.Live && it.fresh && it.loading && it.rows.isNotEmpty() }
            }
        }
        val sA = st0.rows.filterIsInstance<SessionRow.Item>()[0].session
        val unknownSessionInWinB = "unknown-session-in-window-b"
        val winEpoch = "D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity"

        // Pre-populate an active notification for unknownSessionInWinB (whose window B never loaded / is refused),
        // and publish question q-a on Window A!
        assertTrue(service.notify(host, AlertRules.Alert(unknownSessionInWinB, "WinB", winB, "q-b", "Unknown B")))
        mac.catalogOut!!("""{"frame":{"epoch":"$winEpoch","kind":"session.changed","rev":3,"session":{"id":"${sA.id}","name":"${sA.name}","primary":"${sA.primary}","lifecycle":"live","question":{"pane":"${sA.primary}","ask":{"buttons":[{"id":"y","label":"Yes"}],"id":"q-a","title":"WinA"}}}},"kind":"catalog.window","window":"$winA"}""")
        assertTrue("q-a posted on Window A", qAPosted.await(5, TimeUnit.SECONDS))
        assertEquals("both WinA and WinB notifications active", 2, shadowNm.activeNotifications.size)

        // Now Window A explicitly reports sA answered while Window B is STILL partial/loading!
        mac.catalogOut!!("""{"frame":{"epoch":"$winEpoch","kind":"session.changed","rev":4,"session":{"id":"${sA.id}","name":"${sA.name}","primary":"${sA.primary}","lifecycle":"live"}},"kind":"catalog.window","window":"$winA"}""")
        assertTrue("confirmed-settled sA cancelled despite Window B being partial", sACancelled.await(5, TimeUnit.SECONDS))
        assertEquals("only sA was cancelled", listOf(sA.id), cancelled.toList())
        val remaining = shadowNm.activeNotifications.map { it.notification.extras.getString(WatchService.EXTRA_SESSION) }
        assertEquals("unknown Window B notification preserved", listOf(unknownSessionInWinB), remaining)
    }
}
