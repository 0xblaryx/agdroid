package dev.agdroid.ssh

import com.trilead.ssh2.auth.SignatureProxy
import com.trilead.ssh2.signature.ECDSASHA2Verify.ECDSASHA2NISTP256Verify
import dev.agdroid.R
import dev.agdroid.core.AskForm
import dev.agdroid.core.PageSource
import dev.agdroid.core.Presentation
import dev.agdroid.core.PresentationPage
import dev.agdroid.core.Remote
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.KeyPair
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Обновление ключа телефона при запрете `direct-tcpip` (`SSH_OPEN_ADMINISTRATIVELY_PROHIBITED`, код 1):
 * реальный sshd (FakeMac на MINA), фактический подписант (ALIAS и LEGACY), склейка параллельных сокетов и страниц
 * на одном линке, списание старого линка на `changed` и на неопределённый таймаут, асинхронное закрытие канала и линка,
 * закреплённый отказ при повторном запрете нового линка (включая гонку с чужим обновлением) и проверка переполнения stdout.
 */
class PhoneForwardUpgradeTest {
    private val mac = FakeMac()
    private val presenceKey = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
    private val legacyKey = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
    private val pane = "11111111-1111-1111-1111-111111111111"
    private val pageId = "6AC1F12D-6865-4A48-9E7D-51A055FFBBC1"
    private val pageId2 = "7AC1F12D-6865-4A48-9E7D-51A055FFBBC2"
    private val dev = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private var stream: PresentStream? = null
    private var imposter: FakeMac? = null
    private var rev = 10

    init {
        thread(isDaemon = true) {
            while (true) {
                val s = try { dev.accept() } catch (_: Exception) { break }
                thread(isDaemon = true) {
                    s.use {
                        val req = it.getInputStream().bufferedReader().readLine().orEmpty()
                        it.getOutputStream().write("OK:$req\n".toByteArray())
                        it.getOutputStream().flush()
                    }
                }
            }
        }
    }

    @After fun tearDown() {
        stream?.close()
        runCatching { dev.close() }
        runCatching { imposter?.close() }
        mac.close()
    }

    /** Подписант через `SignatureProxy` — так же, как `DeviceKey.auth(presence)` для ALIAS или LEGACY. */
    private fun signerAuth(kp: KeyPair): HostConnection.Auth.Signer = HostConnection.Auth.Signer(
        object : SignatureProxy(kp.public) {
            override fun sign(message: ByteArray, hashAlgorithm: String): ByteArray =
                ECDSASHA2NISTP256Verify.get().generateSignature(message, kp.private, null)
        }
    )

    private fun startLeading(
        auth: HostConnection.Auth,
        upgradeTimeoutMs: Long = 15_000,
        connectOverride: (() -> HostConnection)? = null,
    ): PresentStream {
        val connect = connectOverride ?: {
            HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), auth)
        }
        val s = PresentStream(connect, "SESSION-1", pane, backoffMs = { 50 }, upgradeTimeoutMs = upgradeTimeoutMs)
        stream = s
        s.start()
        runBlocking { withTimeout(5_000) { s.link.first { it == PresentStream.Link.LIVE } } }
        s.setLeading(true)
        mac.awaitPresent { it.contains("lead.report") && it.contains(pane) }
        return s
    }

    private fun sendForwardedPage(id: String = pageId, offer: Int = 9, url: String = "http://localhost:${dev.localPort}/app") {
        mac.presentOut!!(
            """{"gen":7,"kind":"page.request","rev":${rev++},"page":{"page":"$id","offer":$offer,"token":"FT","identity":"app","javascript":true,"navigation":true,"browse":true,"persistent":false,"pane":"$pane","source":{"forwarded":{"_0":"$url"}}}}"""
        )
    }

    private fun roundTrip(port: Int, text: String): String = Socket("127.0.0.1", port).use { s ->
        s.soTimeout = 5_000
        s.getOutputStream().write("$text\n".toByteArray())
        s.getOutputStream().flush()
        s.getInputStream().bufferedReader().readLine().orEmpty()
    }

    private fun fireParallelProbes(ports: List<Int>) {
        val pool = Executors.newFixedThreadPool(ports.size)
        val ready = CountDownLatch(ports.size)
        val go = CountDownLatch(1)
        val done = CountDownLatch(ports.size)
        ports.forEachIndexed { i, port ->
            pool.submit {
                ready.countDown()
                go.await(5, TimeUnit.SECONDS)
                runCatching { roundTrip(port, "asset-$i") }
                done.countDown()
            }
        }
        assertTrue(ready.await(5, TimeUnit.SECONDS))
        go.countDown()
        assertTrue(done.await(10, TimeUnit.SECONDS))
        pool.shutdownNow()
    }

    private fun fireParallelProbes(port: Int, count: Int) = fireParallelProbes(List(count) { port })

    @Test fun offeredForwardProhibitedUpgradesOnceWithPresenceSignerRedialsOnceAndServes() {
        val presenceLine = ecOpenSsh(presenceKey)
        mac.forwardProhibitedKeys += presenceLine
        val s = startLeading(signerAuth(presenceKey))
        val authsBeforeForward = mac.authAttempts.get()

        sendForwardedPage()
        mac.awaitPresent { it.contains("page.state") && it.contains("\"offer\":9") }
        val forward = s.pages.shown.value.single().forward!!

        fireParallelProbes(forward.port, 5)
        val reloaded = runBlocking { withTimeout(5_000) { s.pages.shown.first { it.single().forwardReload == 1 }.single() } }

        assertNull(reloaded.pinnedError)
        assertEquals(listOf(presenceLine), mac.phoneUpgradeKeys.toList())
        assertTrue(mac.phoneUpgradeCommands.single().contains("agtermctl phone upgrade --key '\\''$presenceLine'\\''"))
        assertEquals(authsBeforeForward + 2, mac.authAttempts.get())
        assertEquals("OK:index", roundTrip(forward.port, "index"))
        assertEquals("OK:img", roundTrip(forward.port, "img"))
        assertEquals(1, mac.phoneUpgradeKeys.size)
        assertEquals(authsBeforeForward + 2, mac.authAttempts.get())
    }

    @Test fun legacySignerPassesActualLegacyKeyLineNotPresenceAlias() {
        val legacyLine = ecOpenSsh(legacyKey)
        val presenceLine = ecOpenSsh(presenceKey)
        mac.forwardProhibitedKeys += legacyLine
        val s = startLeading(signerAuth(legacyKey))

        sendForwardedPage()
        mac.awaitPresent { it.contains("page.state") && it.contains("\"offer\":9") }
        val forward = s.pages.shown.value.single().forward!!

        fireParallelProbes(forward.port, 3)
        runBlocking { withTimeout(5_000) { s.pages.shown.first { it.single().forwardReload == 1 } } }

        assertEquals(listOf(legacyLine), mac.phoneUpgradeKeys.toList())
        assertTrue(mac.phoneUpgradeKeys.single() != presenceLine)
        assertEquals("OK:legacy-ok", roundTrip(forward.port, "legacy-ok"))
    }

    @Test fun clickedLinkProhibitedUpgradesOnceRedialsOnceAndNeverReportsToMac() {
        val presenceLine = ecOpenSsh(presenceKey)
        mac.forwardProhibitedKeys += presenceLine
        val s = startLeading(signerAuth(presenceKey))
        val authsBeforeLink = mac.authAttempts.get()

        assertTrue(s.pages.openLink("http://localhost:${dev.localPort}/clicked"))
        val link = s.pages.shown.value.single()
        val forward = link.forward!!

        fireParallelProbes(forward.port, 4)
        runBlocking { withTimeout(5_000) { s.pages.shown.first { it.single().forwardReload == 1 } } }

        assertEquals(listOf(presenceLine), mac.phoneUpgradeKeys.toList())
        assertEquals(authsBeforeLink + 2, mac.authAttempts.get())
        assertEquals("OK:clicked", roundTrip(forward.port, "clicked"))

        mac.presentOut!!(
            """{"gen":7,"kind":"page.request","rev":${rev++},"page":{"page":"$pageId2","offer":12,"token":"U","identity":"ex","javascript":false,"navigation":false,"browse":false,"persistent":false,"pane":"$pane","source":{"url":{"_0":"https://example.com/"}}}}"""
        )
        val before = mutableListOf<String>()
        mac.awaitPresent { before += it; it.contains("page.state") && it.contains(pageId2) }
        assertTrue(before.none { it.contains(link.page.page) })
    }

    @Test fun simultaneousRefusalsFromOfferedPageAndClickedLinkCoalesceToOneUpgradeAndRedial() {
        val presenceLine = ecOpenSsh(presenceKey)
        mac.forwardProhibitedKeys += presenceLine
        val upgradeEntered = CountDownLatch(1)
        val releaseUpgrade = CountDownLatch(1)
        val settled = CountDownLatch(1)
        val offeredJoined = CountDownLatch(1)
        val clickedJoined = CountDownLatch(1)
        mac.phoneUpgradeReply = { key ->
            upgradeEntered.countDown()
            assertTrue(releaseUpgrade.await(5, TimeUnit.SECONDS))
            mac.forwardProhibitedKeys.remove(key)
            0 to "changed\n"
        }
        val s = startLeading(signerAuth(presenceKey))
        s.pages.onForwardUpgradeSettled = { settled.countDown() }
        val authsBefore = mac.authAttempts.get()

        sendForwardedPage()
        mac.awaitPresent { it.contains("page.state") && it.contains("\"offer\":9") }
        assertTrue(s.pages.openLink("http://localhost:${dev.localPort}/link"))
        val offered = s.pages.shown.value.first { it.page.page == pageId }
        val clicked = s.pages.shown.value.first { it.slot == PanePages.LINK }
        s.pages.onForwardRefusalJoined = { id ->
            if (id == offered.page.page) offeredJoined.countDown()
            if (id == clicked.page.page) clickedJoined.countDown()
        }

        thread(isDaemon = true) { runCatching { roundTrip(offered.forward!!.port, "o1") } }
        assertTrue(offeredJoined.await(5, TimeUnit.SECONDS))
        assertTrue(upgradeEntered.await(5, TimeUnit.SECONDS))

        // Wait until clicked page actually joined pending.affected before releasing upgrade!
        fireParallelProbes(clicked.forward!!.port, 2)
        assertTrue("clicked page must join active upgrade before release", clickedJoined.await(5, TimeUnit.SECONDS))
        releaseUpgrade.countDown()

        assertTrue(settled.await(5, TimeUnit.SECONDS))
        runBlocking {
            withTimeout(5_000) {
                s.pages.shown.first { list -> list.size == 2 && list.all { it.forwardReload == 1 && it.pinnedError == null } }
            }
        }
        assertEquals(1, mac.phoneUpgradeKeys.size)
        assertEquals(authsBefore + 2, mac.authAttempts.get())
        assertEquals("OK:offered", roundTrip(offered.forward!!.port, "offered"))
        assertEquals("OK:clicked", roundTrip(clicked.forward.port, "clicked"))
        assertTrue(mac.presentReceived.none { it.contains(clicked.page.page) })
    }

    @Test fun simultaneousRefusalsOnCurrentPinBothAndReportOnlyOfferedToMac() {
        val presenceLine = ecOpenSsh(presenceKey)
        mac.forwardProhibitedKeys += presenceLine
        val upgradeEntered = CountDownLatch(1)
        val releaseUpgrade = CountDownLatch(1)
        val settled = CountDownLatch(1)
        val offeredJoined = CountDownLatch(1)
        val clickedJoined = CountDownLatch(1)
        mac.phoneUpgradeReply = {
            upgradeEntered.countDown()
            assertTrue(releaseUpgrade.await(5, TimeUnit.SECONDS))
            0 to "current\n"
        }
        val s = startLeading(signerAuth(presenceKey))
        s.pages.onForwardUpgradeSettled = { settled.countDown() }
        val authsBefore = mac.authAttempts.get()

        sendForwardedPage()
        mac.awaitPresent { it.contains("page.state") && it.contains("\"offer\":9") }
        assertTrue(s.pages.openLink("http://localhost:${dev.localPort}/link-current"))
        val offered = s.pages.shown.value.first { it.page.page == pageId }
        val clicked = s.pages.shown.value.first { it.slot == PanePages.LINK }
        s.pages.onForwardRefusalJoined = { id ->
            if (id == offered.page.page) offeredJoined.countDown()
            if (id == clicked.page.page) clickedJoined.countDown()
        }

        thread(isDaemon = true) { runCatching { roundTrip(offered.forward!!.port, "o1") } }
        assertTrue(offeredJoined.await(5, TimeUnit.SECONDS))
        assertTrue(upgradeEntered.await(5, TimeUnit.SECONDS))

        fireParallelProbes(clicked.forward!!.port, 2)
        assertTrue("clicked page must join active upgrade before release", clickedJoined.await(5, TimeUnit.SECONDS))
        releaseUpgrade.countDown()

        assertTrue(settled.await(5, TimeUnit.SECONDS))
        runBlocking {
            withTimeout(5_000) {
                s.pages.shown.first { list -> list.size == 2 && list.all { it.pinnedError?.id == R.string.page_forward_refused } }
            }
        }
        assertEquals(1, mac.phoneUpgradeKeys.size)
        assertEquals(authsBefore + 1, mac.authAttempts.get())
        mac.awaitPresent { it.contains("page.state") && it.contains(pageId) && it.contains("failed") && it.contains(PanePages.FORWARD_REFUSED_WIRE) }
        assertTrue(mac.presentReceived.none { it.contains(clicked.page.page) })
    }

    @Test fun spentPageDeniedOnFreshLinkPinsImmediatelyWhileAnotherPagesUpgradeIsHeld() {
        val presenceLine = ecOpenSsh(presenceKey)
        mac.forwardProhibitedKeys += presenceLine
        val upgradeCall = AtomicInteger(0)
        val bUpgradeEntered = CountDownLatch(1)
        val releaseBUpgrade = CountDownLatch(1)
        val bSettled = CountDownLatch(1)
        mac.phoneUpgradeReply = {
            when (upgradeCall.incrementAndGet()) {
                // Upgrade 1 (for offered A on L1): returns "changed" while keeping forwarding prohibited on L2
                1 -> 0 to "changed\n"
                // Upgrade 2 (for clicked B on L2): held while A's reload gets denied on L2!
                else -> {
                    bUpgradeEntered.countDown()
                    assertTrue(releaseBUpgrade.await(5, TimeUnit.SECONDS))
                    0 to "current\n"
                }
            }
        }
        val s = startLeading(signerAuth(presenceKey))
        val authsBefore = mac.authAttempts.get()

        sendForwardedPage()
        mac.awaitPresent { it.contains("page.state") && it.contains("\"offer\":9") }
        val offeredA = s.pages.shown.value.single()

        // 1. Offered A triggers upgrade on L1 -> redials to L2 -> forwardReload == 1 (A has now spent its budget)
        fireParallelProbes(offeredA.forward!!.port, 1)
        runBlocking { withTimeout(5_000) { s.pages.shown.first { it.single().forwardReload == 1 } } }
        assertEquals(1, mac.phoneUpgradeKeys.size)
        assertEquals(authsBefore + 2, mac.authAttempts.get())

        // 2. Clicked B opens and triggers a HELD upgrade on L2
        s.pages.onForwardUpgradeSettled = { bSettled.countDown() }
        assertTrue(s.pages.openLink("http://localhost:${dev.localPort}/b"))
        val clickedB = s.pages.shown.value.first { it.slot == PanePages.LINK }
        thread(isDaemon = true) { runCatching { roundTrip(clickedB.forward!!.port, "b1") } }
        assertTrue(bUpgradeEntered.await(5, TimeUnit.SECONDS))

        // 3. While B's upgrade is STILL held on L2, A's reload hits L2 and is denied -> A MUST pin immediately!
        fireParallelProbes(offeredA.forward.port, 1)
        val aPinned = runBlocking {
            withTimeout(5_000) { s.pages.shown.first { list -> list.first { it.page.page == pageId }.pinnedError != null } }
        }.first { it.page.page == pageId }
        assertEquals(R.string.page_forward_refused, aPinned.pinnedError?.id)
        mac.awaitPresent { it.contains("page.state") && it.contains(pageId) && it.contains("failed") && it.contains(PanePages.FORWARD_REFUSED_WIRE) }
        // B is NOT settled yet while held
        assertNull(s.pages.shown.value.first { it.slot == PanePages.LINK }.pinnedError)

        // 4. Release B's upgrade -> B pins too, total upgrade commands == 2 (never 3!)
        releaseBUpgrade.countDown()
        assertTrue(bSettled.await(5, TimeUnit.SECONDS))
        runBlocking {
            withTimeout(5_000) { s.pages.shown.first { list -> list.first { it.slot == PanePages.LINK }.pinnedError != null } }
        }
        assertEquals(2, mac.phoneUpgradeKeys.size)
        assertEquals(authsBefore + 2, mac.authAttempts.get())
    }

    @Test fun freshLinkStillProhibitedPinsRefusalImmediatelyWithoutSecondUpgrade() {
        val presenceLine = ecOpenSsh(presenceKey)
        mac.forwardProhibitedKeys += presenceLine
        mac.phoneUpgradeReply = { 0 to "changed\n" }
        val s = startLeading(signerAuth(presenceKey))
        val authsBefore = mac.authAttempts.get()

        sendForwardedPage()
        mac.awaitPresent { it.contains("page.state") && it.contains("\"offer\":9") }
        val forward = s.pages.shown.value.single().forward!!

        fireParallelProbes(forward.port, 2)
        runBlocking { withTimeout(5_000) { s.pages.shown.first { it.single().forwardReload == 1 } } }
        assertEquals(1, mac.phoneUpgradeKeys.size)
        assertEquals(authsBefore + 2, mac.authAttempts.get())

        fireParallelProbes(forward.port, 2)
        val pinned = runBlocking { withTimeout(5_000) { s.pages.shown.first { it.single().pinnedError != null }.single() } }
        assertEquals(R.string.page_forward_refused, pinned.pinnedError?.id)
        assertEquals(1, mac.phoneUpgradeKeys.size)
        assertEquals(authsBefore + 2, mac.authAttempts.get())
        mac.awaitPresent { it.contains("page.state") && it.contains("failed") && it.contains(PanePages.FORWARD_REFUSED_WIRE) }
    }

    @Test fun currentAnswerPinsRefusalWithoutRedialingAndLocksState() {
        val presenceLine = ecOpenSsh(presenceKey)
        mac.forwardProhibitedKeys += presenceLine
        mac.phoneUpgradeReply = { 0 to "current\n" }
        val s = startLeading(signerAuth(presenceKey))
        val authsBefore = mac.authAttempts.get()

        sendForwardedPage()
        mac.awaitPresent { it.contains("page.state") && it.contains("\"offer\":9") }
        val forward = s.pages.shown.value.single().forward!!

        fireParallelProbes(forward.port, 4)
        val failed = runBlocking { withTimeout(5_000) { s.pages.shown.first { it.single().pinnedError != null }.single() } }

        assertEquals(R.string.page_forward_refused, failed.pinnedError?.id)
        assertEquals(0, failed.forwardReload)
        assertEquals("failed", failed.state.load)
        assertEquals(PanePages.FORWARD_REFUSED_WIRE, failed.state.error)
        mac.awaitPresent { it.contains("page.state") && it.contains("failed") && it.contains(PanePages.FORWARD_REFUSED_WIRE) }
        assertEquals(authsBefore + 1, mac.authAttempts.get())
        assertEquals(1, mac.phoneUpgradeKeys.size)

        s.pages.report(pageId) { it.copy(load = "loaded", error = null, title = "late") }
        val afterReport = s.pages.shown.value.single()
        assertEquals("failed", afterReport.state.load)
        assertEquals(PanePages.FORWARD_REFUSED_WIRE, afterReport.state.error)
        assertEquals(R.string.page_forward_refused, afterReport.pinnedError?.id)
    }

    @Test fun failedOrUnexpectedUpgradeReplyPinsRefusalWithoutRedialing() {
        val presenceLine = ecOpenSsh(presenceKey)
        mac.forwardProhibitedKeys += presenceLine
        mac.phoneUpgradeReply = { 1 to "changed\n" }
        val s = startLeading(signerAuth(presenceKey))
        val authsBefore = mac.authAttempts.get()

        assertTrue(s.pages.openLink("http://localhost:${dev.localPort}/fail"))
        val forward = s.pages.shown.value.single().forward!!
        fireParallelProbes(forward.port, 2)

        val failed = runBlocking { withTimeout(5_000) { s.pages.shown.first { it.single().pinnedError != null }.single() } }
        assertEquals(R.string.page_forward_refused, failed.pinnedError?.id)
        assertEquals(0, failed.forwardReload)
        assertEquals(authsBefore + 1, mac.authAttempts.get())
    }

    @Test fun stdoutOverflowAfterChangedIsRejectedAsFailed() {
        val presenceLine = ecOpenSsh(presenceKey)
        mac.forwardProhibitedKeys += presenceLine
        // "changed" + 4096 spaces + trailing junk past 4096 bytes must NOT truncate to "changed"!
        mac.phoneUpgradeReply = { 0 to ("changed" + " ".repeat(4096) + "unexpected\n") }
        val s = startLeading(signerAuth(presenceKey))
        val authsBefore = mac.authAttempts.get()

        sendForwardedPage()
        mac.awaitPresent { it.contains("page.state") && it.contains("\"offer\":9") }
        val forward = s.pages.shown.value.single().forward!!

        fireParallelProbes(forward.port, 1)
        val failed = runBlocking { withTimeout(5_000) { s.pages.shown.first { it.single().pinnedError != null }.single() } }
        assertEquals(R.string.page_forward_refused, failed.pinnedError?.id)
        assertEquals(0, failed.forwardReload)
        assertEquals(authsBefore + 1, mac.authAttempts.get())
    }

    @Test fun failedRedialValidatesPinAndRetiresStaleLinkSoNextPageGetsFreshDial() {
        val presenceLine = ecOpenSsh(presenceKey)
        mac.forwardProhibitedKeys += presenceLine
        val rogue = FakeMac().also {
            imposter = it
            it.allowed += presenceLine
        }
        val routeToRogue = AtomicBoolean(false)
        val dialCount = AtomicInteger(0)
        val s = startLeading(signerAuth(presenceKey)) {
            val n = dialCount.incrementAndGet()
            val targetPort = if (n == 3 && routeToRogue.get()) rogue.port else mac.port
            HostConnection.open("127.0.0.1", targetPort, "me", HostCheck.Pinned(mac.hostKeyLine), signerAuth(presenceKey))
        }
        routeToRogue.set(true)

        sendForwardedPage()
        mac.awaitPresent { it.contains("page.state") && it.contains("\"offer\":9") }
        val forwardA = s.pages.shown.value.single().forward!!

        fireParallelProbes(forwardA.port, 2)
        val failedA = runBlocking { withTimeout(5_000) { s.pages.shown.first { it.single().pinnedError != null }.single() } }
        assertEquals(R.string.page_forward_refused, failedA.pinnedError?.id)
        assertEquals(0, failedA.forwardReload)
        assertEquals(1, mac.phoneUpgradeKeys.size)
        assertEquals(0, rogue.authAttempts.get())

        s.pages.closeByUser(pageId)
        mac.awaitPresent { it.contains("page.closed") }
        routeToRogue.set(false)
        sendForwardedPage(id = pageId2, offer = 10)
        mac.awaitPresent { it.contains("page.state") && it.contains("\"offer\":10") }
        val forwardB = s.pages.shown.value.single().forward!!

        assertEquals("OK:page-b", roundTrip(forwardB.port, "page-b"))
        assertEquals(1, mac.phoneUpgradeKeys.size)
        assertNull(s.pages.shown.value.single().pinnedError)
    }

    @Test fun connectRefusedReason2NeverTriggersUpgrade() {
        val closedPort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val s = startLeading(signerAuth(presenceKey))
        val authsBefore = mac.authAttempts.get()

        sendForwardedPage(url = "http://localhost:$closedPort/down")
        mac.awaitPresent { it.contains("page.state") && it.contains("\"offer\":9") }
        val forward = s.pages.shown.value.single().forward!!

        fireParallelProbes(forward.port, 3)

        assertTrue(mac.phoneUpgradeKeys.isEmpty())
        assertEquals(authsBefore + 1, mac.authAttempts.get())
        val shown = s.pages.shown.value.single()
        assertNull(shown.pinnedError)
        assertEquals(0, shown.forwardReload)
    }

    @Test fun replacingLinkDuringUpgradeIgnoresStaleResult() {
        val presenceLine = ecOpenSsh(presenceKey)
        mac.forwardProhibitedKeys += presenceLine
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val settled = CountDownLatch(1)
        mac.phoneUpgradeReply = {
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            0 to "current\n"
        }
        val s = startLeading(signerAuth(presenceKey))
        s.pages.onForwardUpgradeSettled = { settled.countDown() }
        val authsBefore = mac.authAttempts.get()

        assertTrue(s.pages.openLink("http://localhost:${dev.localPort}/first"))
        val first = s.pages.shown.value.single()
        thread(isDaemon = true) { runCatching { roundTrip(first.forward!!.port, "a") } }
        assertTrue(entered.await(5, TimeUnit.SECONDS))

        assertTrue(s.pages.openLink("http://localhost:${dev.localPort}/second"))
        val second = s.pages.shown.value.single()
        assertTrue(second.page.page != first.page.page)

        release.countDown()
        assertTrue(settled.await(5, TimeUnit.SECONDS))

        val current = s.pages.shown.value.single()
        assertEquals(second.page.page, current.page.page)
        assertNull(current.pinnedError)
        assertEquals(0, current.forwardReload)
        assertEquals(authsBefore + 1, mac.authAttempts.get())
    }

    @Test fun closingPageDuringChangedRetiresOldLinkLazilyAndServesNextPageOnDemand() {
        val presenceLine = ecOpenSsh(presenceKey)
        mac.forwardProhibitedKeys += presenceLine
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val settled = CountDownLatch(1)
        mac.phoneUpgradeReply = {
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            mac.forwardProhibitedKeys.remove(presenceLine)
            0 to "changed\n"
        }
        val s = startLeading(signerAuth(presenceKey))
        s.pages.onForwardUpgradeSettled = { settled.countDown() }
        val authsBefore = mac.authAttempts.get()

        sendForwardedPage()
        mac.awaitPresent { it.contains("page.state") && it.contains("\"offer\":9") }
        val forwardA = s.pages.shown.value.single().forward!!
        thread(isDaemon = true) { runCatching { roundTrip(forwardA.port, "a") } }
        assertTrue(entered.await(5, TimeUnit.SECONDS))

        s.pages.closeByUser(pageId)
        mac.awaitPresent { it.contains("page.closed") }

        release.countDown()
        assertTrue(settled.await(5, TimeUnit.SECONDS))

        assertTrue(s.pages.shown.value.isEmpty())
        assertEquals(authsBefore + 1, mac.authAttempts.get())

        sendForwardedPage(id = pageId2, offer = 10)
        mac.awaitPresent { it.contains("page.state") && it.contains("\"offer\":10") }
        val forwardB = s.pages.shown.value.single().forward!!
        assertEquals("OK:lazy-redial", roundTrip(forwardB.port, "lazy-redial"))
        assertEquals(authsBefore + 2, mac.authAttempts.get())
        assertEquals(1, mac.phoneUpgradeKeys.size)
        assertNull(s.pages.shown.value.single().pinnedError)
    }

    @Test fun heldUpgradeCommandTimesOutRetiresUncertainLinkLazilyAndServesNextPageOnDemand() {
        val presenceLine = ecOpenSsh(presenceKey)
        mac.forwardProhibitedKeys += presenceLine
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val settled = CountDownLatch(1)
        val serverReplyFinished = CountDownLatch(1)
        mac.phoneUpgradeStderr = { ByteArray(64 * 1024) { 'e'.code.toByte() } }
        mac.onPhoneUpgradeFinished = { serverReplyFinished.countDown() }
        mac.phoneUpgradeReply = {
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            // Late application succeeds on Mac AFTER phone timed out!
            mac.forwardProhibitedKeys.remove(presenceLine)
            0 to "changed\n"
        }
        val s = startLeading(signerAuth(presenceKey), upgradeTimeoutMs = 400)
        s.pages.onForwardUpgradeSettled = { settled.countDown() }
        val authsBefore = mac.authAttempts.get()

        sendForwardedPage()
        mac.awaitPresent { it.contains("page.state") && it.contains("\"offer\":9") }
        val forwardA = s.pages.shown.value.single().forward!!

        thread(isDaemon = true) { runCatching { roundTrip(forwardA.port, "held") } }
        assertTrue(entered.await(5, TimeUnit.SECONDS))

        // Must settle to pinned refusal within the bounded deadline BEFORE release, with zero eager redial
        assertTrue("upgrade should time out before server releases", settled.await(3, TimeUnit.SECONDS))
        val failed = runBlocking { withTimeout(2_000) { s.pages.shown.first { it.single().pinnedError != null }.single() } }
        assertEquals(R.string.page_forward_refused, failed.pinnedError?.id)
        assertEquals(0, failed.forwardReload)
        assertEquals(authsBefore + 1, mac.authAttempts.get())

        // Release the late "changed" reply and wait for the server's output+exit to complete completely
        release.countDown()
        assertTrue(serverReplyFinished.await(5, TimeUnit.SECONDS))
        assertEquals(authsBefore + 1, mac.authAttempts.get())
        assertEquals(0, s.pages.shown.value.single().forwardReload)
        assertEquals(R.string.page_forward_refused, s.pages.shown.value.single().pinnedError?.id)

        // Close A and open B with normal server behavior: uncertain link was retired lazily, so B gets ONE
        // fresh pinned login on demand, serves bytes, and runs ZERO second phone upgrade!
        s.pages.closeByUser(pageId)
        mac.awaitPresent { it.contains("page.closed") }
        mac.phoneUpgradeReply = { 0 to "current\n" }
        sendForwardedPage(id = pageId2, offer = 10)
        mac.awaitPresent { it.contains("page.state") && it.contains("\"offer\":10") }
        val forwardB = s.pages.shown.value.single().forward!!

        assertEquals("OK:after-timeout", roundTrip(forwardB.port, "after-timeout"))
        assertEquals(authsBefore + 2, mac.authAttempts.get())
        assertEquals(1, mac.phoneUpgradeKeys.size)
        assertNull(s.pages.shown.value.single().pinnedError)
    }

    @Test fun heldChannelCloseDoesNotBlockUpgradeTimeout() {
        val closeGate = CountDownLatch(1)
        val closeStarted = CountDownLatch(1)
        val readHold = CountDownLatch(1)
        val ch = object : HostConnection.UpgradeChannel {
            override fun execCommand(wireCommand: String) {}
            override val stdin: OutputStream = ByteArrayOutputStream()
            override val stdout: InputStream = object : InputStream() {
                override fun read(): Int {
                    runCatching { readHold.await(10, TimeUnit.SECONDS) }
                    return -1
                }
            }
            override val stderr: InputStream = ByteArrayInputStream(ByteArray(0))
            override fun waitForExit(timeoutMs: Long) {}
            override val exitStatus: Int? = null
            override fun close() {
                closeStarted.countDown()
                runCatching { closeGate.await(10, TimeUnit.SECONDS) }
            }
        }
        val startNanos = System.nanoTime()
        val outcome = HostConnection.runBoundedUpgrade(open = { ch }, wireCommand = "upgrade", timeoutMs = 200)
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)
        // Must settle to INDETERMINATE BEFORE closeGate is released!
        assertEquals(Remote.KeyUpgrade.INDETERMINATE, outcome)
        assertTrue("close should have been scheduled asynchronously", closeStarted.await(2, TimeUnit.SECONDS))
        assertTrue("timeout was blocked by close(): ${elapsedMs}ms", elapsedMs < 2_000)
        // Cleanup held test gates after assertions
        readHold.countDown()
        closeGate.countDown()
    }

    @Test fun heldUnansweredSshOpenAbortsTransportWithoutStrandingAndServesNextPage() {
        val presenceLine = ecOpenSsh(presenceKey)
        mac.forwardProhibitedKeys += presenceLine
        val openHeld = CountDownLatch(1)
        val heldSessionClosed = CountDownLatch(1)
        val workerExited = CountDownLatch(1)
        val settled = CountDownLatch(1)
        HostConnection.onUpgradeWorkerExit = { workerExited.countDown() }
        try {
            val s = startLeading(signerAuth(presenceKey), upgradeTimeoutMs = 300)
            s.pages.onForwardUpgradeSettled = { settled.countDown() }
            val authsBefore = mac.authAttempts.get()

            sendForwardedPage()
            mac.awaitPresent { it.contains("page.state") && it.contains("\"offer\":9") }
            val forwardA = s.pages.shown.value.single().forward!!

            // Withhold SSH_MSG_CHANNEL_OPEN confirmation on FakeMac BEFORE any upgrade channel exists
            mac.onHeldSessionClosed = { heldSessionClosed.countDown() }
            mac.onSessionOpenHeld = { openHeld.countDown() }
            mac.holdSessionOpen = true

            thread(isDaemon = true) { runCatching { roundTrip(forwardA.port, "held-open") } }
            assertTrue("expected SSH OPEN to be held on FakeMac", openHeld.await(5, TimeUnit.SECONDS))

            // Must settle to pinned refusal within the deadline AND close the original SSH session + unblock the
            // original ssh-upgrade-cmd worker BEFORE holdSessionOpen is released!
            assertTrue("held SSH OPEN should time out boundedly", settled.await(3, TimeUnit.SECONDS))
            assertTrue("aborted transport should close original SSH session before releasing gate", heldSessionClosed.await(3, TimeUnit.SECONDS))
            assertTrue("original SSH open worker must exit before releasing gate", workerExited.await(3, TimeUnit.SECONDS))
            val failedA = runBlocking { withTimeout(2_000) { s.pages.shown.first { it.single().pinnedError != null }.single() } }
            assertEquals(R.string.page_forward_refused, failedA.pinnedError?.id)
            assertEquals(0, failedA.forwardReload)
            assertEquals(authsBefore + 1, mac.authAttempts.get())

            // Restore server OPEN + forwarding, close A, open B -> fresh pinned login on demand serves bytes cleanly!
            mac.holdSessionOpen = false
            mac.forwardProhibitedKeys.remove(presenceLine)
            s.pages.closeByUser(pageId)
            mac.awaitPresent { it.contains("page.closed") }

            sendForwardedPage(id = pageId2, offer = 10)
            mac.awaitPresent { it.contains("page.state") && it.contains("\"offer\":10") }
            val forwardB = s.pages.shown.value.single().forward!!
            assertEquals("OK:after-held-open", roundTrip(forwardB.port, "after-held-open"))
            assertEquals(authsBefore + 2, mac.authAttempts.get())
            assertTrue(mac.phoneUpgradeKeys.isEmpty())
        } finally {
            HostConnection.onUpgradeWorkerExit = null
        }
    }

    @Test fun happyEyeballsStaggersBothFamilyOrdersAndClosesLosingAndLateSockets() {
        val v6 = InetAddress.getByName("2001:db8::1")
        val v4 = InetAddress.getByName("198.51.100.1")
        val v6b = InetAddress.getByName("2001:db8::2")
        // Preserves DNS-first family preference while interleaving families
        assertEquals(listOf(v6, v4, v6b), HostConnection.interleaveByFamily(listOf(v6, v6b, v4)))
        assertEquals(listOf(v4, v6, v6b), HostConnection.interleaveByFamily(listOf(v4, v6, v6b)))

        class TrackedSocket(val id: Int) : Socket() {
            val closedFlag = AtomicBoolean(false)
            val closedLatch = CountDownLatch(1)
            override fun close() {
                closedFlag.set(true)
                closedLatch.countDown()
                super.close()
            }
            override fun isClosed(): Boolean = closedFlag.get()
        }

        // Test BOTH family orders: (v6 stalled -> v4 wins) AND (v4 stalled -> v6 wins), including a late-finishing loser
        for (order in listOf(listOf(v6, v4), listOf(v4, v6))) {
            val stalledAddr = order[0]
            val fastAddr = order[1]
            val seq = AtomicInteger(0)
            val created = java.util.concurrent.CopyOnWriteArrayList<TrackedSocket>()
            val firstStarted = CountDownLatch(1)
            val releaseLateLoser = CountDownLatch(1)
            val lateLoserFinished = CountDownLatch(1)
            val startNanos = System.nanoTime()

            val winner = HostConnection.openTransportSocket(
                host = "dual.example.test",
                port = 22,
                timeoutMs = 3_000,
                resolve = { order.toTypedArray() },
                socketFactory = { TrackedSocket(seq.incrementAndGet()).also { created += it } },
                connectSocket = { s, ep, _ ->
                    if (ep.address == stalledAddr) {
                        firstStarted.countDown()
                        // Simulate a stalled connect that ignores close until released late after winner returns
                        releaseLateLoser.await(5, TimeUnit.SECONDS)
                        lateLoserFinished.countDown()
                    } else {
                        assertEquals(fastAddr, ep.address)
                    }
                },
                staggerMs = 60,
            )
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)
            assertTrue("staggered fallback must not wait for stalled first candidate (${elapsedMs}ms)", elapsedMs < 1_000)
            assertTrue(firstStarted.await(2, TimeUnit.SECONDS))

            val loser = created.first { it !== winner }
            assertTrue("losing socket must be closed immediately when winner completes", loser.closedLatch.await(2, TimeUnit.SECONDS))
            assertFalse("winning socket must remain open", winner.isClosed)

            // Release the stalled first attempt so it returns late; its socket must remain closed
            releaseLateLoser.countDown()
            assertTrue(lateLoserFinished.await(2, TimeUnit.SECONDS))
            assertTrue("late-completing losing socket must stay closed", loser.isClosed)
            assertFalse("winning socket must stay open after late loser finishes", winner.isClosed)
        }

        // Shared deadline test: two stalled candidates must fail within the single shared budget (no 500ms floor!)
        val seq = AtomicInteger(0)
        val created = java.util.concurrent.CopyOnWriteArrayList<TrackedSocket>()
        val releaseAll = CountDownLatch(1)
        val t0 = System.nanoTime()
        val thrown = try {
            HostConnection.openTransportSocket(
                host = "blackhole.example.test",
                port = 22,
                timeoutMs = 150,
                resolve = { arrayOf(v6, v4) },
                socketFactory = { TrackedSocket(seq.incrementAndGet()).also { created += it } },
                connectSocket = { _, _, _ -> releaseAll.await(5, TimeUnit.SECONDS) },
                staggerMs = 50,
            )
            null
        } catch (e: IOException) {
            e
        } finally {
            releaseAll.countDown()
        }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
        assertNotNull("all-stalled dial must throw IOException", thrown)
        assertTrue("all-stalled dial must honor single shared deadline (${elapsedMs}ms)", elapsedMs < 900)
        assertTrue(created.isNotEmpty())
        created.forEach { assertTrue("all timed-out candidate sockets must close", it.closedLatch.await(2, TimeUnit.SECONDS)) }
    }

    @Test fun monotonicDeadlineBlocksLateExecAndLateExit() {
        // Case A: deadline expires during open() -> execCommand must NEVER be called
        val nowA = java.util.concurrent.atomic.AtomicLong(0L)
        val execCalled = AtomicBoolean(false)
        val chA = object : HostConnection.UpgradeChannel {
            override fun execCommand(wireCommand: String) { execCalled.set(true) }
            override val stdin: OutputStream = ByteArrayOutputStream()
            override val stdout: InputStream = ByteArrayInputStream("changed\n".toByteArray())
            override val stderr: InputStream = ByteArrayInputStream(ByteArray(0))
            override fun waitForExit(timeoutMs: Long) {}
            override val exitStatus: Int = 0
            override fun close() {}
        }
        val outcomeA = HostConnection.runBoundedUpgrade(
            open = {
                nowA.addAndGet(TimeUnit.MILLISECONDS.toNanos(500))
                chA
            },
            wireCommand = "upgrade",
            timeoutMs = 200,
            clockNanos = { nowA.get() },
        )
        assertEquals(Remote.KeyUpgrade.INDETERMINATE, outcomeA)
        assertFalse("execCommand must not run after monotonic deadline elapsed", execCalled.get())

        // Case B: deadline expires during waitForExit() -> late exit 0 + "changed" must NOT be accepted
        val nowB = java.util.concurrent.atomic.AtomicLong(0L)
        val chB = object : HostConnection.UpgradeChannel {
            override fun execCommand(wireCommand: String) {}
            override val stdin: OutputStream = ByteArrayOutputStream()
            override val stdout: InputStream = ByteArrayInputStream("changed\n".toByteArray())
            override val stderr: InputStream = ByteArrayInputStream(ByteArray(0))
            override fun waitForExit(timeoutMs: Long) {
                nowB.addAndGet(TimeUnit.MILLISECONDS.toNanos(500))
            }
            override val exitStatus: Int = 0
            override fun close() {}
        }
        val outcomeB = HostConnection.runBoundedUpgrade(
            open = { chB },
            wireCommand = "upgrade",
            timeoutMs = 200,
            clockNanos = { nowB.get() },
        )
        assertEquals(Remote.KeyUpgrade.INDETERMINATE, outcomeB)

        // Case C: deadline is crossed INSIDE exitStatus getter while caller is still waiting -> must settle INDETERMINATE!
        val nowC = java.util.concurrent.atomic.AtomicLong(0L)
        val chC = object : HostConnection.UpgradeChannel {
            override fun execCommand(wireCommand: String) {}
            override val stdin: OutputStream = ByteArrayOutputStream()
            override val stdout: InputStream = ByteArrayInputStream("changed\n".toByteArray())
            override val stderr: InputStream = ByteArrayInputStream(ByteArray(0))
            override fun waitForExit(timeoutMs: Long) {}
            override val exitStatus: Int
                get() {
                    nowC.addAndGet(TimeUnit.MILLISECONDS.toNanos(500))
                    return 0
                }
            override fun close() {}
        }
        val outcomeC = HostConnection.runBoundedUpgrade(
            open = { chC },
            wireCommand = "upgrade",
            timeoutMs = 200,
            clockNanos = { nowC.get() },
        )
        assertEquals(Remote.KeyUpgrade.INDETERMINATE, outcomeC)
    }

    @Test fun heldOldLinkCloseDoesNotBlockRedialOrReload() {
        val oldCloseStarted = CountDownLatch(1)
        val oldCloseGate = CountDownLatch(1)
        val opens = AtomicInteger(0)
        val transport = object : ForwardTransport {
            override fun open(): ForwardTransport.Link {
                val n = opens.incrementAndGet()
                return object : ForwardTransport.Link {
                    @Volatile override var isOpen = true
                    override fun tunnel(host: String, port: Int): PhoneForward.Tunnel {
                        if (n == 1) throw ForwardProhibited()
                        val s = Socket("127.0.0.1", port)
                        return object : PhoneForward.Tunnel {
                            override val input = s.getInputStream()
                            override val output = s.getOutputStream()
                            override fun close() { runCatching { s.close() } }
                        }
                    }
                    override fun upgradeKey(): Remote.KeyUpgrade = Remote.KeyUpgrade.CHANGED
                    override fun close() {
                        isOpen = false
                        if (n == 1) {
                            oldCloseStarted.countDown()
                            runCatching { oldCloseGate.await(10, TimeUnit.SECONDS) }
                        }
                    }
                }
            }
        }
        val pages = PanePages(
            connect = { error("unused") },
            send = {},
            forwards = transport,
        )
        try {
            assertTrue(pages.openLink("http://localhost:${dev.localPort}/async-close"))
            val forward = pages.shown.value.single().forward!!
            fireParallelProbes(forward.port, 1)

            // Redial, reload, and serving bytes MUST all complete BEFORE oldCloseGate is released!
            runBlocking { withTimeout(3_000) { pages.shown.first { it.single().forwardReload == 1 } } }
            assertTrue(oldCloseStarted.await(2, TimeUnit.SECONDS))
            assertEquals(2, opens.get())
            assertEquals("OK:while-old-close-held", roundTrip(forward.port, "while-old-close-held"))
        } finally {
            oldCloseGate.countDown()
            pages.close()
        }
    }

    @Test fun saturatedStderrDoesNotDeadlockUpgradeCommand() {
        val presenceLine = ecOpenSsh(presenceKey)
        mac.forwardProhibitedKeys += presenceLine
        mac.phoneUpgradeStderr = { ByteArray(128 * 1024) { 'x'.code.toByte() } }
        val s = startLeading(signerAuth(presenceKey))

        sendForwardedPage()
        mac.awaitPresent { it.contains("page.state") && it.contains("\"offer\":9") }
        val forward = s.pages.shown.value.single().forward!!

        fireParallelProbes(forward.port, 2)
        runBlocking { withTimeout(5_000) { s.pages.shown.first { it.single().forwardReload == 1 } } }
        assertEquals("OK:stderr-ok", roundTrip(forward.port, "stderr-ok"))
    }

    @Test fun openLinkAfterCloseIsRejectedWithoutLeakingListener() {
        val s = startLeading(signerAuth(presenceKey))
        s.pages.close()
        assertFalse(s.pages.openLink("http://localhost:${dev.localPort}/after-close"))
        assertTrue(s.pages.shown.value.isEmpty())
    }

    @Test fun onlyReasonCode1MatchesForwardProhibitedPredicate() {
        assertTrue(HostConnection.isForwardProhibited(
            IOException("Could not open channel (The server refused to open the channel (SSH_OPEN_ADMINISTRATIVELY_PROHIBITED, 'open failed'))")
        ))
        assertFalse(HostConnection.isForwardProhibited(
            IOException("Could not open channel (The server refused to open the channel (SSH_OPEN_CONNECT_FAILED, 'SSH_OPEN_ADMINISTRATIVELY_PROHIBITED'))")
        ))
        assertFalse(HostConnection.isForwardProhibited(
            IOException("Could not open channel (The server refused to open the channel (SSH_OPEN_UNKNOWN_CHANNEL_TYPE, 'unknown'))")
        ))
        assertFalse(HostConnection.isForwardProhibited(
            IOException("Could not open channel (The server refused to open the channel (SSH_OPEN_RESOURCE_SHORTAGE, 'busy'))")
        ))
        assertFalse(HostConnection.isForwardProhibited(UnknownHostException("localhost")))
        assertFalse(HostConnection.isForwardProhibited(SocketTimeoutException("connect timed out")))
        assertFalse(HostConnection.isForwardProhibited(IOException("Connection reset")))
    }

    @Test fun parseKeyUpgradeAndSingleShellQuotedCommand() {
        assertEquals(Remote.KeyUpgrade.CHANGED, Remote.parseKeyUpgrade(0, "changed\n"))
        assertEquals(Remote.KeyUpgrade.CHANGED, Remote.parseKeyUpgrade(0, "  changed \r\n"))
        assertEquals(Remote.KeyUpgrade.CURRENT, Remote.parseKeyUpgrade(0, "current\n"))
        assertEquals(Remote.KeyUpgrade.FAILED, Remote.parseKeyUpgrade(1, "changed\n"))
        assertEquals(Remote.KeyUpgrade.FAILED, Remote.parseKeyUpgrade(null, "changed\n"))
        assertEquals(Remote.KeyUpgrade.FAILED, Remote.parseKeyUpgrade(0, "changed extra\n"))
        assertEquals(Remote.KeyUpgrade.FAILED, Remote.parseKeyUpgrade(0, ""))

        val keyLine = "ecdsa-sha2-nistp256 AAAAE2VjZHNhLXNoYTItbmlzdHAyNTY="
        val cmd = Remote.phoneUpgrade(keyLine)
        assertNotNull(cmd)
        assertTrue(cmd, cmd.contains("exec agtermctl phone upgrade --key '\\''$keyLine'\\''"))
    }

    @Test fun happyEyeballsPreservesInterruptionClosesElectedWinnerAndEnforcesBannerDeadline() {
        val v6 = InetAddress.getByName("2001:db8::1")
        val v4 = InetAddress.getByName("198.51.100.1")

        class TrackedSocket : Socket() {
            val closedLatch = CountDownLatch(1)
            @Volatile var closedFlag = false
            override fun close() {
                closedFlag = true
                closedLatch.countDown()
                super.close()
            }
            override fun isClosed(): Boolean = closedFlag
        }

        // (a) Interruption during stagger -> preserves interrupt flag, throws InterruptedIOException, closes all sockets
        run {
            val created = java.util.concurrent.CopyOnWriteArrayList<TrackedSocket>()
            val firstStarted = CountDownLatch(1)
            val release = CountDownLatch(1)
            val err = java.util.concurrent.atomic.AtomicReference<Throwable?>()
            val interruptedAfter = AtomicBoolean(false)
            val caller = thread(isDaemon = true) {
                try {
                    HostConnection.openTransportSocket(
                        host = "stagger.example.test",
                        port = 22,
                        timeoutMs = 5_000,
                        resolve = { arrayOf(v6, v4) },
                        socketFactory = { TrackedSocket().also { created += it } },
                        connectSocket = { _, _, _ ->
                            firstStarted.countDown()
                            release.await(5, TimeUnit.SECONDS)
                        },
                        staggerMs = 1_500,
                    )
                } catch (t: Throwable) {
                    err.set(t)
                    interruptedAfter.set(Thread.currentThread().isInterrupted)
                }
            }
            assertTrue(firstStarted.await(2, TimeUnit.SECONDS))
            caller.interrupt()
            caller.join(2_000)
            assertFalse("caller should exit immediately on interrupt during stagger", caller.isAlive)
            assertTrue("expected InterruptedIOException, got ${err.get()}", err.get() is java.io.InterruptedIOException)
            assertTrue("interrupt flag must be preserved", interruptedAfter.get())
            created.forEach { assertTrue("all sockets must close on stagger interrupt", it.closedLatch.await(2, TimeUnit.SECONDS)) }
            release.countDown()
        }

        // (b) Interruption AFTER production elects a winner -> closes EVEN THE ELECTED WINNER and preserves interrupt flag
        run {
            val created = java.util.concurrent.CopyOnWriteArrayList<TrackedSocket>()
            val electedReached = CountDownLatch(1)
            val err = java.util.concurrent.atomic.AtomicReference<Throwable?>()
            val interruptedAfter = AtomicBoolean(false)
            val callerRef = java.util.concurrent.atomic.AtomicReference<Thread?>()
            val caller = thread(isDaemon = true) {
                callerRef.set(Thread.currentThread())
                try {
                    HostConnection.openTransportSocket(
                        host = "elected.example.test",
                        port = 22,
                        timeoutMs = 5_000,
                        resolve = { arrayOf(v6, v4) },
                        socketFactory = { TrackedSocket().also { created += it } },
                        connectSocket = { _, ep, _ ->
                            if (ep.address == v4) electedReached.await(5, TimeUnit.SECONDS)
                        },
                        staggerMs = 500,
                        onWinnerElected = {
                            // Runs AFTER production assigned winner = sock inside synchronized(lock), before caller wakes!
                            callerRef.get()?.interrupt()
                            electedReached.countDown()
                        },
                    )
                } catch (t: Throwable) {
                    err.set(t)
                    interruptedAfter.set(Thread.currentThread().isInterrupted)
                }
            }
            assertTrue("production must actually elect winner before interrupt", electedReached.await(2, TimeUnit.SECONDS))
            caller.join(2_000)
            assertFalse("caller should exit immediately on post-election interrupt", caller.isAlive)
            assertTrue("expected InterruptedIOException, got ${err.get()}", err.get() is java.io.InterruptedIOException)
            assertTrue("interrupt flag must be preserved", interruptedAfter.get())
            assertTrue(created.isNotEmpty())
            created.forEach { assertTrue("elected winner and all sockets must close on abort", it.closedLatch.await(2, TimeUnit.SECONDS)) }
        }

        // (c) Single-address late success past deadline -> closes late socket and throws SocketTimeoutException
        run {
            val now = java.util.concurrent.atomic.AtomicLong(0L)
            val sock = TrackedSocket()
            val thrown = try {
                HostConnection.openTransportSocket(
                    host = "single.example.test",
                    port = 22,
                    timeoutMs = 200,
                    resolve = { arrayOf(v4) },
                    socketFactory = { sock },
                    connectSocket = { _, _, _ ->
                        now.addAndGet(TimeUnit.MILLISECONDS.toNanos(500))
                    },
                    clockNanos = { now.get() },
                )
                null
            } catch (e: IOException) {
                e
            }
            assertTrue("expected SocketTimeoutException, got $thrown", thrown is SocketTimeoutException)
            assertTrue("late single-address socket must be closed", sock.isClosed)
        }

        // (d) TCP-to-banner boundary under SSH deadline: peer stays open draining client banner without sending its own
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { silent ->
            val accepted = CountDownLatch(1)
            val releaseSilent = CountDownLatch(1)
            val acceptor = thread(isDaemon = true) {
                runCatching {
                    silent.accept().use { s ->
                        accepted.countDown()
                        // Drain client SSH banner without closing socket until AFTER client times out
                        s.soTimeout = 50
                        val buf = ByteArray(256)
                        while (releaseSilent.count > 0) {
                            try {
                                if (s.getInputStream().read(buf) < 0) break
                            } catch (_: SocketTimeoutException) { /* stay open */ }
                        }
                    }
                }
            }
            val t0 = System.nanoTime()
            val thrown = try {
                HostConnection.open(
                    "127.0.0.1",
                    silent.localPort,
                    "me",
                    HostCheck.Pinned(mac.hostKeyLine),
                    HostConnection.Auth.Key(presenceKey),
                    connectTimeoutMs = 250,
                ).close()
                null
            } catch (e: IOException) {
                e
            } finally {
                releaseSilent.countDown()
            }
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
            assertTrue("silent TCP server should have accepted connection", accepted.await(2, TimeUnit.SECONDS))
            assertNotNull("silent SSH banner must fail with IOException", thrown)
            assertTrue("silent SSH banner must wait through real timeout (${elapsedMs}ms)", elapsedMs >= 150)
            assertTrue("silent SSH banner must time out boundedly under SSH deadline (${elapsedMs}ms)", elapsedMs < 2_500)
            acceptor.join(2_000)
        }

        // (e) Interrupted held DNS lookup -> ZERO connectSocket calls for BOTH single-address and multi-address shapes!
        for (addrs in listOf(arrayOf(v4), arrayOf(v6, v4))) {
            val dnsEntered = CountDownLatch(1)
            val connects = AtomicInteger(0)
            val err = java.util.concurrent.atomic.AtomicReference<Throwable?>()
            val interruptedAfter = AtomicBoolean(false)
            val caller = thread(isDaemon = true) {
                try {
                    HostConnection.openTransportSocket(
                        host = "dns-held.example.test",
                        port = 22,
                        timeoutMs = 5_000,
                        resolve = {
                            dnsEntered.countDown()
                            try {
                                Thread.sleep(5_000)
                            } catch (_: InterruptedException) {
                                // Simulate a DNS resolver that catches/restores interrupt and still returns addresses
                                Thread.currentThread().interrupt()
                            }
                            addrs
                        },
                        connectSocket = { _, _, _ -> connects.incrementAndGet() },
                    )
                } catch (t: Throwable) {
                    err.set(t)
                    interruptedAfter.set(Thread.currentThread().isInterrupted)
                }
            }
            assertTrue(dnsEntered.await(2, TimeUnit.SECONDS))
            caller.interrupt()
            caller.join(2_000)
            assertFalse("caller should exit immediately after interrupted DNS", caller.isAlive)
            assertTrue("expected InterruptedIOException after interrupted DNS, got ${err.get()}", err.get() is java.io.InterruptedIOException)
            assertTrue("interrupt flag must be preserved after interrupted DNS", interruptedAfter.get())
            assertEquals("zero connects may start after interrupted DNS (shape=${addrs.size})", 0, connects.get())
        }
    }

    @Test fun closingPagesUnblocksForwardedRequestsJoinedToHeldInitialLogin() {
        val loginEntered = CountDownLatch(1)
        val releaseLogin = CountDownLatch(1)
        val lateLinkClosed = CountDownLatch(1)
        val transport = object : ForwardTransport {
            override fun open(): ForwardTransport.Link {
                loginEntered.countDown()
                releaseLogin.await(10, TimeUnit.SECONDS)
                return object : ForwardTransport.Link {
                    @Volatile override var isOpen = true
                    override fun tunnel(host: String, port: Int): PhoneForward.Tunnel = throw IOException("unused")
                    override fun upgradeKey(): Remote.KeyUpgrade = Remote.KeyUpgrade.CURRENT
                    override fun close() {
                        isOpen = false
                        lateLinkClosed.countDown()
                    }
                }
            }
        }
        val pages = PanePages(connect = { error("unused") }, send = {}, forwards = transport)

        // Launch 1 leader + 3 joined server-side waiters directly on currentForwardLink() (not masked by PhoneForward.stop()!)
        val joinedWaiters = CountDownLatch(4) // 3 direct waiters + 1 real forwarded page socket
        pages.onForwardWaiterJoined = { joinedWaiters.countDown() }
        val joinedWaitersExited = CountDownLatch(3)
        val leader = thread(isDaemon = true) { runCatching { pages.acquireForwardLinkForTest() } }
        assertTrue("initial forward login should start", loginEntered.await(5, TimeUnit.SECONDS))
        repeat(3) {
            thread(isDaemon = true) {
                try {
                    runCatching { pages.acquireForwardLinkForTest() }
                } finally {
                    joinedWaitersExited.countDown()
                }
            }
        }
        // Also open a real forwarded page and connect through it
        assertTrue(pages.openLink("http://localhost:${dev.localPort}/held-login"))
        val forward = pages.shown.value.single().forward!!
        val socketDone = CountDownLatch(1)
        thread(isDaemon = true) {
            try { runCatching { roundTrip(forward.port, "req") } } finally { socketDone.countDown() }
        }
        assertTrue("every launched waiter must actually join PendingOpen before pages.close()", joinedWaiters.await(5, TimeUnit.SECONDS))

        // Close pages BEFORE releasing the held login -> ALL joined waiter threads MUST exit immediately!
        val t0 = System.nanoTime()
        pages.close()
        val closeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
        assertTrue("pages.close() must not block on held forward login (${closeMs}ms)", closeMs < 2_000)
        assertTrue("all server-side joined forward waiters must exit BEFORE login releases", joinedWaitersExited.await(3, TimeUnit.SECONDS))
        assertTrue("client socket must also unblock", socketDone.await(3, TimeUnit.SECONDS))

        // Releasing the late login must immediately close its orphaned link without adopting it
        releaseLogin.countDown()
        leader.join(2_000)
        assertTrue("late-opened forward link after close must be closed", lateLinkClosed.await(3, TimeUnit.SECONDS))
    }

    @Test fun exitingLiveTerminalWithHeldPresentationOutputAndSiblingCloseStillSettlesWaitersAndCleanup() {
        // (a) Exit a live PresentStream while its SSH presentation output write is HELD -> joined forward waiters
        //     AND temporary profile cleanup MUST complete BEFORE releasing the held presentation write!
        run {
            val writeHoldEntered = CountDownLatch(1)
            val releaseWriteHold = CountDownLatch(1)
            val loginEntered = CountDownLatch(1)
            val releaseLogin = CountDownLatch(1)
            val joinedWaitersExited = CountDownLatch(2)
            val cleanupRan = CountDownLatch(1)

            val connectCalls = AtomicInteger(0)
            val s = PresentStream(
                connect = {
                    val n = connectCalls.incrementAndGet()
                    if (n >= 2) {
                        loginEntered.countDown()
                        releaseLogin.await(10, TimeUnit.SECONDS)
                        throw IOException("aborted")
                    }
                    HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), signerAuth(presenceKey))
                },
                session = "S",
                pane = pane,
                backoffMs = { 50 },
            )
            s.onBeforeCloseWrite = {
                writeHoldEntered.countDown()
                releaseWriteHold.await(10, TimeUnit.SECONDS)
            }
            try {
                s.start()
                runBlocking { withTimeout(5_000) { s.link.first { it == PresentStream.Link.LIVE } } }
                s.setLeading(true)
                mac.awaitPresent { it.contains("lead.report") && it.contains(pane) }

                val page = PresentationPage(pageId, "FT", "tmp", PageSource.Forwarded("http://localhost:${dev.localPort}/"), true, true, false, persistent = false)
                s.pages.request(Presentation.Frame.PageRequest(7, 1, pageId, 1, pane, page), leading = true, pane = pane)
                val id = s.pages.shown.value.single().instanceId
                s.pages.registerCleanup(id) { cleanupRan.countDown() }

                val joined = CountDownLatch(2)
                s.pages.onForwardWaiterJoined = { joined.countDown() }
                thread(isDaemon = true) { runCatching { s.pages.acquireForwardLinkForTest() } }
                assertTrue(loginEntered.await(5, TimeUnit.SECONDS))
                repeat(2) {
                    thread(isDaemon = true) {
                        try { runCatching { s.pages.acquireForwardLinkForTest() } } finally { joinedWaitersExited.countDown() }
                    }
                }
                assertTrue("both waiters must join PendingOpen before s.close()", joined.await(5, TimeUnit.SECONDS))

                // Exit terminal while graceful SSH output write is held!
                s.close()
                assertTrue("graceful close write should be held", writeHoldEntered.await(5, TimeUnit.SECONDS))
                assertTrue("joined forward waiters must exit BEFORE held SSH write releases", joinedWaitersExited.await(3, TimeUnit.SECONDS))
                assertTrue("temporary profile cleanup must run BEFORE held SSH write releases", cleanupRan.await(3, TimeUnit.SECONDS))
            } finally {
                releaseWriteHold.countDown()
                releaseLogin.countDown()
                s.close()
            }
        }

        // (b) Exit PanePages while a sibling page's page-serve transport close is HELD -> joined forward waiters
        //     AND the other page's profile cleanup MUST complete BEFORE releasing the held sibling close!
        run {
            val siblingCloseEntered = CountDownLatch(1)
            val releaseSiblingClose = CountDownLatch(1)
            val loginEntered = CountDownLatch(1)
            val releaseLogin = CountDownLatch(1)
            val joinedWaitersExited = CountDownLatch(2)
            val profileCleanupRan = CountDownLatch(1)

            mac.pageTokens += "TOK-SIBLING"
            val heldTransport = object : ForwardTransport {
                override fun open(): ForwardTransport.Link {
                    loginEntered.countDown()
                    releaseLogin.await(10, TimeUnit.SECONDS)
                    throw IOException("aborted")
                }
            }
            val pages = PanePages(
                connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), signerAuth(presenceKey)) },
                send = {},
                forwards = heldTransport,
            )
            pages.onBeforePageServeConnClose = {
                siblingCloseEntered.countDown()
                releaseSiblingClose.await(10, TimeUnit.SECONDS)
            }
            try {
                val mdPage = PresentationPage(pageId, "TOK-SIBLING", "md", PageSource.Markdown("/n/a.md"), false, false, false, persistent = false)
                pages.request(Presentation.Frame.PageRequest(7, 1, pageId, 1, pane, mdPage), leading = true, pane = pane)
                runBlocking { withTimeout(5_000) { pages.shown.first { it.any { s -> s.page.page == pageId && s.client != null } } } }

                val fwPage = PresentationPage(pageId2, "FT2", "fw", PageSource.Forwarded("http://localhost:${dev.localPort}/"), true, true, false, persistent = false)
                pages.request(Presentation.Frame.PageRequest(7, 2, pageId2, 2, null, fwPage), leading = true, pane = pane)
                val fwId = pages.shown.value.first { it.page.page == pageId2 }.instanceId
                pages.registerCleanup(fwId) { profileCleanupRan.countDown() }

                val joined = CountDownLatch(2)
                pages.onForwardWaiterJoined = { joined.countDown() }
                thread(isDaemon = true) { runCatching { pages.acquireForwardLinkForTest() } }
                assertTrue(loginEntered.await(5, TimeUnit.SECONDS))
                repeat(2) {
                    thread(isDaemon = true) {
                        try { runCatching { pages.acquireForwardLinkForTest() } } finally { joinedWaitersExited.countDown() }
                    }
                }
                assertTrue("both waiters must join PendingOpen before pages.close()", joined.await(5, TimeUnit.SECONDS))

                pages.close()
                assertTrue("sibling transport close should be held", siblingCloseEntered.await(5, TimeUnit.SECONDS))
                assertTrue("joined forward waiters must exit BEFORE held sibling close releases", joinedWaitersExited.await(3, TimeUnit.SECONDS))
                assertTrue("profile cleanup must run BEFORE held sibling close releases", profileCleanupRan.await(3, TimeUnit.SECONDS))
            } finally {
                releaseSiblingClose.countDown()
                releaseLogin.countDown()
                pages.close()
            }
        }
    }

    @Test fun heldUserAuthExitsWorkerAndClosesServerSessionOnRetirement() {
        val authEntered = CountDownLatch(1)
        val authSessionClosed = CountDownLatch(1)
        val workerExited = CountDownLatch(1)
        val releaseAuth = java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>()
        val pages = PanePages(
            connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), signerAuth(presenceKey)) },
            send = {},
        )
        pages.onPageServeWorkerExit = { workerExited.countDown() }
        // Hold SSH_MSG_USERAUTH_REQUEST asynchronously on MINA without blocking its NIO reader
        mac.holdUserAuth = { session, release ->
            session.addCloseFutureListener { authSessionClosed.countDown() }
            releaseAuth.set(release)
            authEntered.countDown()
            true
        }
        try {
            val mdPage = PresentationPage(pageId, "TOK-AUTH", "md", PageSource.Markdown("/n/a.md"), false, false, false, persistent = false)
            pages.request(Presentation.Frame.PageRequest(7, 1, pageId, 1, pane, mdPage), leading = true, pane = pane)
            assertTrue("SSH userauth should be held on FakeMac", authEntered.await(5, TimeUnit.SECONDS))
            // Session must STILL be open while held (proves real hold, not server rejection!)
            assertEquals(1L, authSessionClosed.count)

            // Retire the page while real SSH userauth is STILL held -> worker MUST exit and server session MUST close
            // BEFORE releaseAuth is ever invoked!
            pages.closeFromOrigin(pageId, "closed")
            assertTrue("held userauth server session must close on retirement BEFORE gate releases", authSessionClosed.await(3, TimeUnit.SECONDS))
            assertTrue("old page-serve worker must exit BEFORE userauth gate releases", workerExited.await(3, TimeUnit.SECONDS))
        } finally {
            mac.holdUserAuth = null
            releaseAuth.get()?.invoke()
            pages.close()
        }
    }

    @Test fun confirmedUpgradeConvergesOriginalPagesWhenReplacementLinkAlreadyInstalled() {
        val upgradeEntered = CountDownLatch(1)
        val releaseUpgrade = CountDownLatch(1)
        val upgradeSettled = CountDownLatch(1)
        val opens = AtomicInteger(0)
        val upgrades = AtomicInteger(0)
        val link1Ref = java.util.concurrent.atomic.AtomicReference<ForwardTransport.Link?>()

        val transport = object : ForwardTransport {
            override fun open(): ForwardTransport.Link {
                val n = opens.incrementAndGet()
                val link = object : ForwardTransport.Link {
                    @Volatile override var isOpen = true
                    override fun tunnel(host: String, port: Int): PhoneForward.Tunnel {
                        if (n == 1) throw ForwardProhibited()
                        val s = Socket("127.0.0.1", port)
                        return object : PhoneForward.Tunnel {
                            override val input = s.getInputStream()
                            override val output = s.getOutputStream()
                            override fun close() { runCatching { s.close() } }
                        }
                    }
                    override fun upgradeKey(): Remote.KeyUpgrade {
                        upgrades.incrementAndGet()
                        upgradeEntered.countDown()
                        releaseUpgrade.await(10, TimeUnit.SECONDS)
                        return Remote.KeyUpgrade.CHANGED
                    }
                    override fun close() { isOpen = false }
                }
                if (n == 1) link1Ref.set(link)
                return link
            }
        }

        val pages = PanePages(connect = { error("unused") }, send = {}, forwards = transport)
        pages.onForwardUpgradeSettled = { upgradeSettled.countDown() }
        try {
            val pageA = PresentationPage(
                page = pageId, token = "FA", identity = "a",
                source = PageSource.Forwarded("http://localhost:${dev.localPort}/a"),
                javascript = true, navigation = true, browse = true, persistent = false,
            )
            pages.request(Presentation.Frame.PageRequest(1, 1, pageId, 1, pane, pageA), leading = true, pane = pane)
            val forwardA = pages.shown.value.single().forward!!

            // A triggers upgrade on L1 and holds before returning CHANGED
            thread(isDaemon = true) { runCatching { roundTrip(forwardA.port, "first") } }
            assertTrue("A's upgrade should enter", upgradeEntered.await(5, TimeUnit.SECONDS))

            // While A's upgrade is held: L1 disconnects and another request installs replacement L2!
            link1Ref.get()!!.close()
            val link2 = pages.acquireForwardLinkForTest()
            assertTrue(link2 !== link1Ref.get())
            assertEquals(2, opens.get())

            // Now release A's confirmed CHANGED -> A MUST receive ONE reload on already-installed L2, ZERO extra upgrade/login!
            releaseUpgrade.countDown()
            assertTrue("A's upgrade should settle", upgradeSettled.await(5, TimeUnit.SECONDS))
            runBlocking { withTimeout(3_000) { pages.shown.first { it.single().forwardReload == 1 } } }
            val shownA = pages.shown.value.single()
            assertNull(shownA.pinnedError)
            assertEquals(1, upgrades.get())
            assertEquals(2, opens.get())
            assertEquals("OK:on-already-installed-l2", roundTrip(forwardA.port, "on-already-installed-l2"))
        } finally {
            releaseUpgrade.countDown()
            pages.close()
        }
    }

    @Test fun lateOldLinkRefusalOnSecondPageAfterFirstSettlesConvergesWithoutSecondUpgrade() {
        val oldCloseStarted = CountDownLatch(1)
        val oldCloseGate = CountDownLatch(1)
        val bEnteredOldLink = CountDownLatch(1)
        val releaseBRefusal = CountDownLatch(1)
        val aSettled = CountDownLatch(1)
        val opens = AtomicInteger(0)
        val upgrades = AtomicInteger(0)

        val dev2 = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val dev2Thread = thread(isDaemon = true) {
            while (!dev2.isClosed) {
                val s = try { dev2.accept() } catch (_: Exception) { break }
                thread(isDaemon = true) {
                    s.use { sock ->
                        val line = sock.getInputStream().bufferedReader().readLine() ?: return@use
                        sock.getOutputStream().write("OK2:$line\n".toByteArray())
                        sock.getOutputStream().flush()
                    }
                }
            }
        }

        val transport = object : ForwardTransport {
            override fun open(): ForwardTransport.Link {
                val n = opens.incrementAndGet()
                return object : ForwardTransport.Link {
                    @Volatile override var isOpen = true
                    override fun tunnel(host: String, port: Int): PhoneForward.Tunnel {
                        if (n == 1) {
                            if (port == dev2.localPort) {
                                bEnteredOldLink.countDown()
                                releaseBRefusal.await(10, TimeUnit.SECONDS)
                            }
                            throw ForwardProhibited()
                        }
                        val s = Socket("127.0.0.1", port)
                        return object : PhoneForward.Tunnel {
                            override val input = s.getInputStream()
                            override val output = s.getOutputStream()
                            override fun close() { runCatching { s.close() } }
                        }
                    }
                    override fun upgradeKey(): Remote.KeyUpgrade {
                        upgrades.incrementAndGet()
                        return Remote.KeyUpgrade.CHANGED
                    }
                    override fun close() {
                        isOpen = false
                        if (n == 1) {
                            oldCloseStarted.countDown()
                            runCatching { oldCloseGate.await(10, TimeUnit.SECONDS) }
                        }
                    }
                }
            }
        }

        val pages = PanePages(connect = { error("unused") }, send = {}, forwards = transport)
        pages.onForwardUpgradeSettled = { aSettled.countDown() }
        try {
            val pageA = PresentationPage(
                page = pageId, token = "FA", identity = "a",
                source = PageSource.Forwarded("http://localhost:${dev.localPort}/a"),
                javascript = true, navigation = true, browse = true, persistent = false,
            )
            pages.request(
                Presentation.Frame.PageRequest(1, 1, pageId, 1, pane, pageA),
                leading = true, pane = pane,
            )
            assertTrue(pages.openLink("http://localhost:${dev2.localPort}/b"))
            val forwardA = pages.shown.value.first { it.page.page == pageId }.forward!!
            val forwardB = pages.shown.value.first { it.slot == PanePages.LINK }.forward!!

            // Start B's request on L1 FIRST so B holds an in-flight old-link tunnel attempt (before throwing)
            val bProbe = thread(isDaemon = true) { runCatching { roundTrip(forwardB.port, "b-initial") } }
            assertTrue("B should acquire L1 before A upgrades", bEnteredOldLink.await(5, TimeUnit.SECONDS))

            // Now A hits L1 refusal -> upgrades once, retires L1 (close held!), redials L2, reloads A
            fireParallelProbes(forwardA.port, 1)
            assertTrue("A's upgrade should settle cleanly", aSettled.await(5, TimeUnit.SECONDS))
            assertTrue("L1 close should be held in background", oldCloseStarted.await(2, TimeUnit.SECONDS))
            runBlocking { withTimeout(3_000) { pages.shown.first { it.first { s -> s.page.page == pageId }.forwardReload == 1 } } }
            assertEquals("OK:a-after", roundTrip(forwardA.port, "a-after"))
            assertEquals(1, upgrades.get())
            assertEquals(2, opens.get())

            // NOW release B's first old-link refusal AFTER A settled and while L1.close() is STILL held!
            releaseBRefusal.countDown()
            bProbe.join(3_000)

            // B must converge on the confirmed replacement (forwardReload == 1, NO pin, NO second upgrade, NO extra dial)!
            runBlocking { withTimeout(3_000) { pages.shown.first { it.first { s -> s.slot == PanePages.LINK }.forwardReload == 1 } } }
            val shownB = pages.shown.value.first { it.slot == PanePages.LINK }
            assertNull(shownB.pinnedError)
            assertEquals(1, upgrades.get())
            assertEquals(2, opens.get())
            assertEquals("OK2:b-after", roundTrip(forwardB.port, "b-after"))

            // Also verify failure variant: L_fail settles CURRENT on A, then B's late refusal on L_fail pins B with ZERO second upgrade!
            val failUpgrades = AtomicInteger(0)
            val bFailEntered = CountDownLatch(1)
            val releaseBFail = CountDownLatch(1)
            val aFailSettled = CountDownLatch(1)
            val failTransport = object : ForwardTransport {
                override fun open(): ForwardTransport.Link = object : ForwardTransport.Link {
                    @Volatile override var isOpen = true
                    override fun tunnel(host: String, port: Int): PhoneForward.Tunnel {
                        if (port == dev2.localPort) {
                            bFailEntered.countDown()
                            releaseBFail.await(10, TimeUnit.SECONDS)
                        }
                        throw ForwardProhibited()
                    }
                    override fun upgradeKey(): Remote.KeyUpgrade {
                        failUpgrades.incrementAndGet()
                        return Remote.KeyUpgrade.CURRENT
                    }
                    override fun close() { isOpen = false }
                }
            }
            val failPages = PanePages(connect = { error("unused") }, send = {}, forwards = failTransport)
            failPages.onForwardUpgradeSettled = { aFailSettled.countDown() }
            try {
                failPages.request(
                    Presentation.Frame.PageRequest(1, 1, pageId, 1, pane, pageA),
                    leading = true, pane = pane,
                )
                assertTrue(failPages.openLink("http://localhost:${dev2.localPort}/b-fail"))
                val fwA2 = failPages.shown.value.first { it.page.page == pageId }.forward!!
                val fwB2 = failPages.shown.value.first { it.slot == PanePages.LINK }.forward!!
                val bFailProbe = thread(isDaemon = true) { runCatching { roundTrip(fwB2.port, "b-fail") } }
                assertTrue(bFailEntered.await(5, TimeUnit.SECONDS))
                fireParallelProbes(fwA2.port, 1)
                assertTrue(aFailSettled.await(5, TimeUnit.SECONDS))
                runBlocking { withTimeout(3_000) { failPages.shown.first { it.first { s -> s.page.page == pageId }.pinnedError != null } } }
                releaseBFail.countDown()
                bFailProbe.join(3_000)
                runBlocking { withTimeout(3_000) { failPages.shown.first { it.first { s -> s.slot == PanePages.LINK }.pinnedError != null } } }
                assertEquals(1, failUpgrades.get())
            } finally {
                releaseBFail.countDown()
                failPages.close()
            }
        } finally {
            releaseBRefusal.countDown()
            oldCloseGate.countDown()
            pages.close()
            runCatching { dev2.close() }
            dev2Thread.interrupt()
        }
    }

    @Test fun closingSingleForwardedPageAndLeadLossCancelHeldForwardLoginWithZeroTunnelOpens() {
        val dev2 = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val dev2Thread = thread(isDaemon = true) {
            while (!dev2.isClosed) {
                val s = try { dev2.accept() } catch (_: Exception) { break }
                thread(isDaemon = true) {
                    s.use { sock ->
                        val line = sock.getInputStream().bufferedReader().readLine() ?: return@use
                        sock.getOutputStream().write("OK2:$line\n".toByteArray())
                        sock.getOutputStream().flush()
                    }
                }
            }
        }
        try {
            // (a) Single forwarded page B alone: hold forward USERAUTH, close B while terminal stays alive ->
            //     B's login aborts immediately BEFORE auth release with ZERO direct-tcpip OPEN!
            run {
                val authEntered = CountDownLatch(1)
                val authSessionClosed = CountDownLatch(1)
                val releaseAuth = java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>()
                mac.forwardConnectAttempts.clear()
                mac.holdUserAuth = { session, release ->
                    session.addCloseFutureListener { authSessionClosed.countDown() }
                    releaseAuth.set(release)
                    authEntered.countDown()
                    true
                }
                val pages = PanePages(
                    connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), signerAuth(presenceKey)) },
                    send = {},
                )
                try {
                    val pageB = PresentationPage(pageId, "FB", "b", PageSource.Forwarded("http://localhost:${dev2.localPort}/b"), true, true, true, false)
                    pages.request(Presentation.Frame.PageRequest(7, 1, pageId, 1, pane, pageB), leading = true, pane = pane)
                    val fwB = pages.shown.value.single().forward!!
                    val bDone = CountDownLatch(1)
                    thread(isDaemon = true) { try { runCatching { roundTrip(fwB.port, "b-alone") } } finally { bDone.countDown() } }
                    assertTrue("B forward USERAUTH should be held", authEntered.await(5, TimeUnit.SECONDS))
                    assertEquals("server session must remain open while USERAUTH is held", 1L, authSessionClosed.count)

                    pages.closeFromOrigin(pageId, "closed")
                    assertTrue("B's held USERAUTH server session must close immediately on single-page close", authSessionClosed.await(3, TimeUnit.SECONDS))
                    assertTrue("B's local socket must exit BEFORE auth release", bDone.await(3, TimeUnit.SECONDS))
                    releaseAuth.get()?.invoke()
                    assertTrue("zero direct-tcpip OPEN may reach Mac for closed B: ${mac.forwardConnectAttempts}", mac.forwardConnectAttempts.isEmpty())
                } finally {
                    mac.holdUserAuth = null
                    releaseAuth.get()?.invoke()
                    pages.close()
                }
            }

            // (b) Both A and B waiting on the same held forward login (B is leader, A joins):
            //     close B -> B exits immediately with ZERO B tunnel opens, while A stays waiting;
            //     releasing auth lets A open its tunnel and serve traffic cleanly!
            run {
                val authEntered = CountDownLatch(1)
                val authSessionClosed = CountDownLatch(1)
                val aJoined = CountDownLatch(1)
                val releaseAuth = java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>()
                mac.forwardConnectAttempts.clear()
                mac.holdUserAuth = { session, release ->
                    session.addCloseFutureListener { authSessionClosed.countDown() }
                    releaseAuth.set(release)
                    authEntered.countDown()
                    true
                }
                val pages = PanePages(
                    connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), signerAuth(presenceKey)) },
                    send = {},
                )
                pages.onForwardWaiterJoined = { aJoined.countDown() }
                try {
                    val pageA = PresentationPage(pageId, "FA", "a", PageSource.Forwarded("http://localhost:${dev.localPort}/a"), true, true, true, false)
                    pages.request(Presentation.Frame.PageRequest(7, 1, pageId, 1, pane, pageA), leading = true, pane = pane)
                    assertTrue(pages.openLink("http://localhost:${dev2.localPort}/b"))
                    val fwA = pages.shown.value.first { it.page.page == pageId }.forward!!
                    val fwB = pages.shown.value.first { it.slot == PanePages.LINK }.forward!!

                    val bWorkerExited = CountDownLatch(1)
                    fwB.onWorkerExit = { bWorkerExited.countDown() }
                    val bDone = CountDownLatch(1)
                    thread(isDaemon = true) { try { runCatching { roundTrip(fwB.port, "b-leader") } } finally { bDone.countDown() } }
                    assertTrue("B leader USERAUTH should be held", authEntered.await(5, TimeUnit.SECONDS))
                    assertEquals("shared forward session must stay open while held", 1L, authSessionClosed.count)

                    val aReply = java.util.concurrent.atomic.AtomicReference<String?>()
                    val aDone = CountDownLatch(1)
                    thread(isDaemon = true) {
                        try { aReply.set(roundTrip(fwA.port, "a-waiter")) } finally { aDone.countDown() }
                    }
                    assertTrue("A must actually join held PendingOpen before closing B", aJoined.await(5, TimeUnit.SECONDS))

                    // Close B (leader) while A is waiting -> BOTH B's server-side forward-conn worker AND client socket exit immediately,
                    // while shared `forward-dial` stays alive for A!
                    val bId = pages.shown.value.first { it.slot == PanePages.LINK }.page.page
                    pages.closeByUser(bId)
                    assertTrue("B's server-side forward-conn worker must exit immediately on close", bWorkerExited.await(3, TimeUnit.SECONDS))
                    assertTrue("B's socket must exit immediately on close", bDone.await(3, TimeUnit.SECONDS))
                    assertEquals("shared USERAUTH session must stay open for live waiter A", 1L, authSessionClosed.count)
                    assertEquals("A must still wait while USERAUTH is held", 1L, aDone.count)

                    // Release USERAUTH -> A succeeds, ZERO direct-tcpip OPEN for closed B's port!
                    mac.holdUserAuth = null
                    releaseAuth.get()!!.invoke()
                    assertTrue("A must complete after USERAUTH releases", aDone.await(5, TimeUnit.SECONDS))
                    assertEquals("OK:a-waiter", aReply.get())
                    assertTrue("zero direct-tcpip OPEN may target closed B (${dev2.localPort}): ${mac.forwardConnectAttempts}",
                        mac.forwardConnectAttempts.none { it.endsWith(":${dev2.localPort}") })
                    assertTrue("A's direct-tcpip OPEN must succeed (${dev.localPort}): ${mac.forwardConnectAttempts}",
                        mac.forwardConnectAttempts.any { it.endsWith(":${dev.localPort}") })
                } finally {
                    mac.holdUserAuth = null
                    releaseAuth.get()?.invoke()
                    pages.close()
                }
            }

            // (c) Lead loss (`takeDown()`) during held forward USERAUTH:
            //     cancels shared dial immediately with ZERO direct-tcpip OPEN!
            run {
                val authEntered = CountDownLatch(1)
                val authSessionClosed = CountDownLatch(1)
                val releaseAuth = java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>()
                mac.forwardConnectAttempts.clear()
                mac.holdUserAuth = { session, release ->
                    session.addCloseFutureListener { authSessionClosed.countDown() }
                    releaseAuth.set(release)
                    authEntered.countDown()
                    true
                }
                val pages = PanePages(
                    connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), signerAuth(presenceKey)) },
                    send = {},
                )
                try {
                    val pageB = PresentationPage(pageId, "FB", "b", PageSource.Forwarded("http://localhost:${dev2.localPort}/lead"), true, true, true, false)
                    pages.request(Presentation.Frame.PageRequest(7, 1, pageId, 1, pane, pageB), leading = true, pane = pane)
                    val fwB = pages.shown.value.single().forward!!
                    val bDone = CountDownLatch(1)
                    thread(isDaemon = true) { try { runCatching { roundTrip(fwB.port, "lead-loss") } } finally { bDone.countDown() } }
                    assertTrue("lead-loss USERAUTH should be held", authEntered.await(5, TimeUnit.SECONDS))
                    assertEquals("server session must remain open while held", 1L, authSessionClosed.count)

                    pages.takeDown()
                    assertTrue("lead loss must cancel held USERAUTH immediately", authSessionClosed.await(3, TimeUnit.SECONDS))
                    assertTrue("local forward socket must exit immediately on lead loss", bDone.await(3, TimeUnit.SECONDS))
                    releaseAuth.get()?.invoke()
                    assertTrue("zero direct-tcpip OPEN may reach Mac after lead loss: ${mac.forwardConnectAttempts}", mac.forwardConnectAttempts.isEmpty())
                } finally {
                    mac.holdUserAuth = null
                    releaseAuth.get()?.invoke()
                    pages.close()
                }
            }
        } finally {
            runCatching { dev2.close() }
            dev2Thread.interrupt()
        }
    }

    @Test fun cancellingRetiredDialWakesLocalPresenceWaitWithoutDisruptingLiveDial() {
        val gate = PresenceGate(waitMs = 30_000)
        val askCount = AtomicInteger(0)
        val askEntered = CountDownLatch(1)
        val promptDone = java.util.concurrent.atomic.AtomicReference<((Boolean) -> Unit)?>()
        gate.asker = { done ->
            askCount.incrementAndGet()
            promptDone.set(done)
            askEntered.countDown()
            true
        }
        val signEntered = CountDownLatch(2)
        val signedCount = AtomicInteger(0)
        fun presenceAuth() = HostConnection.Auth.Signer(object : com.trilead.ssh2.auth.SignatureProxy(presenceKey.public) {
            override fun sign(message: ByteArray, hashAlgorithm: String): ByteArray {
                signEntered.countDown()
                if (!gate.fresh() && !gate.await()) throw PresenceNeeded()
                signedCount.incrementAndGet()
                return com.trilead.ssh2.signature.ECDSASHA2Verify.ECDSASHA2NISTP256Verify.get()
                    .generateSignature(message, presenceKey.private, null)
            }
        })

        mac.pageTokens += "TOK-PRESENCE-B"
        val bWorkerExited = CountDownLatch(1)
        val pages = PanePages(
            connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), presenceAuth()) },
            send = {},
        )
        pages.onPageServeWorkerExit = { bWorkerExited.countDown() }

        val aDone = CountDownLatch(1)
        val aConn = java.util.concurrent.atomic.AtomicReference<HostConnection?>()
        val aErr = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val scopeA = HostConnection.DialScope()
        try {
            // 1. Start retired candidate B (via PanePages page-serve) AND independent live dial A on the SAME PresenceGate
            val mdPage = PresentationPage(pageId, "TOK-PRESENCE-B", "b", PageSource.Markdown("/n/b.md"), false, false, false, false)
            pages.request(Presentation.Frame.PageRequest(7, 1, pageId, 1, pane, mdPage), leading = true, pane = pane)
            assertTrue("shared PresenceGate prompt should open", askEntered.await(5, TimeUnit.SECONDS))

            thread(name = "live-dial-a", isDaemon = true) {
                try {
                    aConn.set(HostConnection.withDialScope(scopeA) {
                        HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), presenceAuth())
                    })
                } catch (t: Throwable) {
                    aErr.set(t)
                } finally {
                    aDone.countDown()
                }
            }
            assertTrue("both B and live A should reach local presence wait", signEntered.await(5, TimeUnit.SECONDS))
            assertEquals("both dials must share one prompt", 1, askCount.get())

            // 2. Close B while the PIN/biometric prompt is STILL unanswered!
            pages.closeFromOrigin(pageId, "closed")
            assertTrue("retired dial B worker must exit immediately BEFORE prompt settles", bWorkerExited.await(3, TimeUnit.SECONDS))
            assertEquals("retired dial B must produce zero signatures", 0, signedCount.get())
            assertEquals("live dial A must remain waiting on the shared prompt", 1L, aDone.count)
            assertTrue("retired B must never execute page-serve: ${mac.commands}", mac.commands.none { it.contains("TOK-PRESENCE-B") })

            // 3. Now confirm the prompt -> live dial A authenticates and succeeds; B remains dead with zero EXEC!
            promptDone.get()!!.invoke(true)
            assertTrue("live dial A must succeed once prompt is confirmed", aDone.await(5, TimeUnit.SECONDS))
            assertNull("live dial A error: ${aErr.get()}", aErr.get())
            assertTrue("live dial A must be open", aConn.get()?.isOpen == true)
            assertEquals(1, askCount.get())
            assertEquals("only live dial A should sign", 1, signedCount.get())
            assertTrue("zero page-serve EXEC for retired B even after prompt confirms", mac.commands.none { it.contains("TOK-PRESENCE-B") })
        } finally {
            scopeA.cancel()
            promptDone.get()?.invoke(false)
            runCatching { aConn.get()?.close() }
            pages.close()
        }
    }

    @Test fun closingPresentStreamCancelsHeldInitialUserAuthAndAbortsBlockedOutputWrite() {
        // (a) Closing PresentStream while initial presentation USERAUTH is held ->
        //     server session closes, worker exits, and ZERO `zmx present` EXEC reaches Mac!
        run {
            val authEntered = CountDownLatch(1)
            val authSessionClosed = CountDownLatch(1)
            val workerExited = CountDownLatch(1)
            val releaseAuth = java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>()
            mac.commands.clear()
            mac.presents.set(0)
            mac.holdUserAuth = { session, release ->
                session.addCloseFutureListener { authSessionClosed.countDown() }
                releaseAuth.set(release)
                authEntered.countDown()
                true
            }
            val s = PresentStream(
                connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), signerAuth(presenceKey)) },
                session = "S",
                pane = pane,
                backoffMs = { 50 },
            )
            s.onWorkerExit = { workerExited.countDown() }
            try {
                s.start()
                assertTrue("initial presentation USERAUTH should be held", authEntered.await(5, TimeUnit.SECONDS))
                assertEquals("initial presentation session must stay open while held", 1L, authSessionClosed.count)

                s.close()
                assertTrue("held initial presentation session must close BEFORE auth release", authSessionClosed.await(3, TimeUnit.SECONDS))
                assertTrue("PresentStream worker must exit BEFORE auth release", workerExited.await(3, TimeUnit.SECONDS))
                releaseAuth.get()?.invoke()
                assertEquals("zero presentation EXEC may reach Mac", 0, mac.presents.get())
                assertTrue("zero zmx present commands may reach Mac: ${mac.commands}", mac.commands.none { it.contains("zmx present") })
            } finally {
                mac.holdUserAuth = null
                releaseAuth.get()?.invoke()
                s.close()
            }
        }

        // (b) Closing a LIVE PresentStream during a real blocked output write holding `synchronized(o)` ->
        //     graceful output times out within `gracefulCloseMs`, aborts transport, closes the actual server
        //     presentation session, and exits both `present-write` and `PresentStream` worker!
        run {
            val writeBlocked = CountDownLatch(1)
            val releaseWrite = CountDownLatch(1)
            val writerExited = CountDownLatch(1)
            val workerExited = CountDownLatch(1)
            val serverSessionClosed = CountDownLatch(1)
            mac.onSessionClosed = { serverSessionClosed.countDown() }
            val s = PresentStream(
                connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), signerAuth(presenceKey)) },
                session = "S",
                pane = pane,
                backoffMs = { 50 },
                gracefulCloseMs = 150,
            )
            s.onWorkerExit = { workerExited.countDown() }
            try {
                s.start()
                runBlocking { withTimeout(5_000) { s.link.first { it == PresentStream.Link.LIVE } } }
                s.setLeading(true)
                mac.awaitPresent { it.contains("lead.report") && it.contains(pane) }

                // Block the next `present-write` inside `synchronized(o)` without ever releasing `releaseWrite`!
                s.onWriteEnter = {
                    writeBlocked.countDown()
                    try {
                        releaseWrite.await(30, TimeUnit.SECONDS)
                    } finally {
                        writerExited.countDown()
                    }
                }
                s.setLeading(false)
                assertTrue("writer should enter blocked write holding output monitor", writeBlocked.await(5, TimeUnit.SECONDS))

                val t0 = System.nanoTime()
                s.close()
                assertTrue("actual server presentation session must close despite blocked write", serverSessionClosed.await(3, TimeUnit.SECONDS))
                assertTrue("blocked present-write thread must exit on transport abort/shutdownNow", writerExited.await(3, TimeUnit.SECONDS))
                assertTrue("PresentStream worker must exit on transport abort", workerExited.await(3, TimeUnit.SECONDS))
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
                assertTrue("bounded teardown should complete promptly (${elapsedMs}ms)", elapsedMs < 3_000)
            } finally {
                mac.onSessionClosed = null
                releaseWrite.countDown()
                s.close()
            }
        }
    }

    @Test fun queuedPageServeBridgeNeverReachesMacAfterCloseWhileSiblingStaysHealthy() {
        val slotsFull = CountDownLatch(PageServeClient.MAX_IN_FLIGHT)
        val releaseSlots = CountDownLatch(1)
        val physicalCloseHeld = CountDownLatch(1)
        val releasePhysicalClose = CountDownLatch(1)
        val bridgeReceived = java.util.concurrent.CopyOnWriteArrayList<String>()

        mac.pageFiles["/n/a.md"] = "text/markdown" to "# Healthy Sibling A".toByteArray()
        mac.pageTokens += listOf("TOK-SIB-A", "TOK-BRIDGE-B")
        mac.pageBridge = { req ->
            bridgeReceived += req
            slotsFull.countDown()
            releaseSlots.await(10, TimeUnit.SECONDS)
            """{"ok":true}"""
        }

        val pages = PanePages(
            connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), signerAuth(presenceKey)) },
            send = {},
        )
        try {
            // 1. Open healthy sibling A ("pane") and page B ("session")
            val pageA = PresentationPage(pageId, "TOK-SIB-A", "a", PageSource.Markdown("/n/a.md"), false, false, false, false)
            val pageB = PresentationPage(pageId2, "TOK-BRIDGE-B", "b", PageSource.Markdown("/n/a.md"), false, false, false, false)
            pages.request(Presentation.Frame.PageRequest(7, 1, pageId, 1, pane, pageA), leading = true, pane = pane)
            pages.request(Presentation.Frame.PageRequest(7, 2, pageId2, 2, null, pageB), leading = true, pane = pane)
            runBlocking {
                withTimeout(5_000) {
                    pages.shown.first { list ->
                        list.any { it.page.page == pageId && it.client != null } &&
                            list.any { it.page.page == pageId2 && it.client != null }
                    }
                }
            }
            val aId = pages.shown.value.first { it.page.page == pageId }.instanceId
            val bId = pages.shown.value.first { it.page.page == pageId2 }.instanceId

            // 2. Saturate all 8 bridge slots on B
            val slotThreads = (1..PageServeClient.MAX_IN_FLIGHT).map { i ->
                thread(isDaemon = true) { runCatching { pages.bridge(bId, """{"slot":$i}""") } }
            }
            assertTrue("all 8 bridge slots should be occupied on Mac", slotsFull.await(5, TimeUnit.SECONDS))

            // 3. Queue a 9th bridge request on B and confirm the caller is parked waiting for a bridge slot
            val ninthErr = java.util.concurrent.atomic.AtomicReference<Throwable?>()
            val ninthDone = CountDownLatch(1)
            val ninthThread = thread(name = "queued-bridge-9", isDaemon = true) {
                try {
                    pages.bridge(bId, """{"slot":"ninth"}""")
                } catch (t: Throwable) {
                    ninthErr.set(t)
                } finally {
                    ninthDone.countDown()
                }
            }
            val parkDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < parkDeadline && ninthThread.state != Thread.State.TIMED_WAITING && ninthThread.state != Thread.State.WAITING) {
                Thread.yield()
            }
            assertTrue("9th bridge caller must be queued waiting for a bridge slot (state=${ninthThread.state})",
                ninthThread.state == Thread.State.TIMED_WAITING || ninthThread.state == Thread.State.WAITING)

            // 4. Hold physical transport close, close B, then release the 8 slots while physical close stays held!
            pages.onBeforePageServeConnClose = {
                physicalCloseHeld.countDown()
                releasePhysicalClose.await(10, TimeUnit.SECONDS)
            }
            pages.closeFromOrigin(pageId2, "closed")
            assertTrue("physical transport close of B should be held", physicalCloseHeld.await(5, TimeUnit.SECONDS))
            releaseSlots.countDown()

            // 5. 9th caller fails immediately BEFORE physical close releases, ZERO 9th bridge frame reaches Mac,
            //    and sibling A keeps fetching cleanly!
            assertTrue("queued 9th bridge caller must fail immediately on close", ninthDone.await(3, TimeUnit.SECONDS))
            assertTrue("expected PageServeClient.Failed, got ${ninthErr.get()}", ninthErr.get() is PageServeClient.Failed)
            slotThreads.forEach { it.join(3_000) }
            assertTrue("9th queued bridge frame must NEVER reach Mac: $bridgeReceived",
                bridgeReceived.none { it.contains("ninth") })
            assertEquals(PageServeClient.MAX_IN_FLIGHT, bridgeReceived.size)
            assertEquals("# Healthy Sibling A", pages.fetch(aId, "/n/a.md").body.toString(Charsets.UTF_8))
        } finally {
            pages.onBeforePageServeConnClose = null
            releaseSlots.countDown()
            releasePhysicalClose.countDown()
            pages.close()
        }
    }

    @Test fun postKexMonotonicDeadlineRejectsBeforeStartingUserAuth() {
        val fakeNow = java.util.concurrent.atomic.AtomicLong(0L)
        mac.authAttempts.set(0)
        // Advance monotonic clock past the 5s deadline during KEX negotiation BEFORE server sends KEX reply
        // (guarantees TCP happens-before client exits conn.connect(), while sshlib's own 5s timer has NOT fired!)
        mac.onKexStart = { fakeNow.set(TimeUnit.SECONDS.toNanos(10)) }
        try {
            var err: Throwable? = null
            try {
                HostConnection.open(
                    host = "127.0.0.1",
                    port = mac.port,
                    user = "me",
                    check = HostCheck.Pinned(mac.hostKeyLine),
                    auth = signerAuth(presenceKey),
                    connectTimeoutMs = 5_000,
                    clockNanos = { fakeNow.get() },
                ).close()
            } catch (t: Throwable) {
                err = t
            }
            assertTrue("expected SocketTimeoutException after post-KEX monotonic expiry, got $err", err is java.net.SocketTimeoutException)
            assertEquals("zero USERAUTH attempts may start after monotonic deadline expires during KEX", 0, mac.authAttempts.get())
        } finally {
            mac.onKexStart = null
        }
    }

    @Test fun closingPageDoesNotBlockBehindStalledPageServeWriteAndFailsQueuedRequestsWhileSiblingFetches() {
        val writeEntered = CountDownLatch(1)
        val releaseWrite = CountDownLatch(1)
        mac.pageFiles["/n/a.md"] = "text/markdown" to "# Healthy Sibling A".toByteArray()
        mac.pageFiles["/n/b1.md"] = "text/markdown" to "# B1".toByteArray()
        mac.pageFiles["/n/b2.md"] = "text/markdown" to "# B2".toByteArray()
        mac.pageTokens += listOf("TOK-SIB-A", "TOK-STALL-B")

        val pages = PanePages(
            connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), signerAuth(presenceKey)) },
            send = {},
        )
        try {
            val pageA = PresentationPage(pageId, "TOK-SIB-A", "a", PageSource.Markdown("/n/a.md"), false, false, false, false)
            val pageB = PresentationPage(pageId2, "TOK-STALL-B", "b", PageSource.Markdown("/n/b1.md"), false, false, false, false)
            pages.request(Presentation.Frame.PageRequest(7, 1, pageId, 1, pane, pageA), leading = true, pane = pane)
            pages.request(Presentation.Frame.PageRequest(7, 2, pageId2, 2, null, pageB), leading = true, pane = pane)
            runBlocking {
                withTimeout(5_000) {
                    pages.shown.first { list ->
                        list.any { it.page.page == pageId && it.client != null } &&
                            list.any { it.page.page == pageId2 && it.client != null }
                    }
                }
            }
            val aId = pages.shown.value.first { it.page.page == pageId }.instanceId
            val bShown = pages.shown.value.first { it.page.page == pageId2 }
            val bId = bShown.instanceId
            val bClient = bShown.client!!

            // Hold B's real page-serve write inside writeLock!
            val firstWrite = AtomicBoolean(true)
            bClient.onBeforeWrite = {
                if (firstWrite.compareAndSet(true, false)) {
                    writeEntered.countDown()
                    releaseWrite.await(10, TimeUnit.SECONDS)
                }
            }
            val req1Err = java.util.concurrent.atomic.AtomicReference<Throwable?>()
            val req1Done = CountDownLatch(1)
            thread(isDaemon = true) {
                try { pages.fetch(bId, "/n/b1.md") } catch (t: Throwable) { req1Err.set(t) } finally { req1Done.countDown() }
            }
            assertTrue("B's first write should be held in writeLock", writeEntered.await(5, TimeUnit.SECONDS))

            // Start a second request on B that queues on B's write/slot state
            val req2Err = java.util.concurrent.atomic.AtomicReference<Throwable?>()
            val req2Done = CountDownLatch(1)
            thread(isDaemon = true) {
                try { pages.fetch(bId, "/n/b2.md") } catch (t: Throwable) { req2Err.set(t) } finally { req2Done.countDown() }
            }

            // Close B while write #1 is STILL HELD -> Close MUST return immediately, NOT freeze behind writeLock!
            val t0 = System.nanoTime()
            pages.closeFromOrigin(pageId2, "closed")
            val closeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
            assertTrue("closeFromOrigin must not block behind stalled page-serve write (${closeMs}ms)", closeMs < 1_000)

            // Sibling A MUST keep fetching cleanly BEFORE write #1 gate releases!
            assertEquals("# Healthy Sibling A", pages.fetch(aId, "/n/a.md").body.toString(Charsets.UTF_8))

            // Release write #1 -> BOTH requests fail cleanly and ZERO /n/b2.md frame reaches Mac!
            releaseWrite.countDown()
            assertTrue("req1 must fail after close", req1Done.await(3, TimeUnit.SECONDS))
            assertTrue("req2 must fail after close", req2Done.await(3, TimeUnit.SECONDS))
            assertTrue("expected req1 Failed, got ${req1Err.get()}", req1Err.get() is PageServeClient.Failed)
            assertTrue("expected req2 Failed, got ${req2Err.get()}", req2Err.get() is PageServeClient.Failed)
            assertTrue("zero /n/b2.md frame may reach Mac after close: ${mac.pageServeRequestsByToken["TOK-STALL-B"]}",
                mac.pageServeRequestsByToken["TOK-STALL-B"].orEmpty().none { it.contains("/n/b2.md") })
        } finally {
            releaseWrite.countDown()
            pages.close()
        }
    }

    @Test fun upgradeRedialBindsToAffectedPageOwnersAndCancelsWhenLastOwnerClosesWhileSiblingSurvives() {
        val dev2 = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val dev2Thread = thread(isDaemon = true) {
            while (!dev2.isClosed) {
                val s = try { dev2.accept() } catch (_: Exception) { break }
                thread(isDaemon = true) {
                    s.use { sock ->
                        val line = sock.getInputStream().bufferedReader().readLine() ?: return@use
                        sock.getOutputStream().write("OK2:$line\n".toByteArray())
                        sock.getOutputStream().flush()
                    }
                }
            }
        }
        try {
            // (a) After confirmed `changed`, hold replacement USERAUTH, close the LAST affected page with terminal still open ->
            //     replacement dial worker & server session MUST exit BEFORE release, adopting ZERO cached link!
            run {
                mac.forwardProhibitedKeys.clear()
                mac.forwardProhibitedKeys += ecOpenSsh(presenceKey)
                val authCount = AtomicInteger(0)
                val redialAuthEntered = CountDownLatch(1)
                val redialSessionClosed = CountDownLatch(1)
                val redialDialExited = CountDownLatch(1)
                val upgradeSettled = CountDownLatch(1)
                val releaseRedial = java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>()

                mac.holdUserAuth = { session, release ->
                    if (authCount.incrementAndGet() == 2) {
                        session.addCloseFutureListener { redialSessionClosed.countDown() }
                        releaseRedial.set(release)
                        redialAuthEntered.countDown()
                        true
                    } else false
                }
                val pages = PanePages(
                    connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), signerAuth(presenceKey)) },
                    send = {},
                )
                val dialCount = AtomicInteger(0)
                pages.onForwardDialExit = { if (dialCount.incrementAndGet() == 2) redialDialExited.countDown() }
                pages.onForwardUpgradeSettled = { upgradeSettled.countDown() }
                try {
                    val pageA = PresentationPage(pageId, "FA", "a", PageSource.Forwarded("http://localhost:${dev.localPort}/a"), true, true, true, false)
                    pages.request(Presentation.Frame.PageRequest(7, 1, pageId, 1, pane, pageA), leading = true, pane = pane)
                    val fwA = pages.shown.value.single().forward!!
                    fireParallelProbes(fwA.port, 1)

                    assertTrue("replacement USERAUTH after changed should be held", redialAuthEntered.await(5, TimeUnit.SECONDS))
                    assertEquals("replacement session should stay open while A is alive", 1L, redialSessionClosed.count)

                    // Close the last affected page while PanePages stays open!
                    pages.closeFromOrigin(pageId, "closed")
                    assertTrue("replacement USERAUTH server session must close BEFORE release", redialSessionClosed.await(3, TimeUnit.SECONDS))
                    assertTrue("replacement forward-dial worker must exit BEFORE release", redialDialExited.await(3, TimeUnit.SECONDS))
                    assertTrue("upgrade worker must settle promptly", upgradeSettled.await(3, TimeUnit.SECONDS))

                    // Release late gate and verify a new page performs a clean fresh login (authCount == 3) and serves traffic!
                    mac.holdUserAuth = null
                    releaseRedial.get()?.invoke()
                    assertTrue(pages.openLink("http://localhost:${dev2.localPort}/fresh"))
                    val freshFw = pages.shown.value.single().forward!!
                    assertEquals("OK2:fresh-after-cancelled-redial", roundTrip(freshFw.port, "fresh-after-cancelled-redial"))
                } finally {
                    mac.holdUserAuth = null
                    releaseRedial.get()?.invoke()
                    pages.close()
                }
            }

            // (b) Two affected pages A & B share confirmed `changed` replacement USERAUTH:
            //     closing A keeps replacement USERAUTH alive for surviving sibling B, which reloads and serves!
            run {
                mac.forwardProhibitedKeys.clear()
                mac.forwardProhibitedKeys += ecOpenSsh(presenceKey)
                val authCount = AtomicInteger(0)
                val bothJoined = CountDownLatch(2)
                val upgradeEntered = CountDownLatch(1)
                val releaseUpgrade = CountDownLatch(1)
                val redialAuthEntered = CountDownLatch(1)
                val redialSessionClosed = CountDownLatch(1)
                val releaseRedial = java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>()

                val defaultUpgrade = mac.phoneUpgradeReply
                mac.phoneUpgradeReply = { key ->
                    upgradeEntered.countDown()
                    releaseUpgrade.await(10, TimeUnit.SECONDS)
                    defaultUpgrade(key)
                }
                mac.holdUserAuth = { session, release ->
                    if (authCount.incrementAndGet() == 2) {
                        session.addCloseFutureListener { redialSessionClosed.countDown() }
                        releaseRedial.set(release)
                        redialAuthEntered.countDown()
                        true
                    } else false
                }
                val pages = PanePages(
                    connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), signerAuth(presenceKey)) },
                    send = {},
                )
                pages.onForwardRefusalJoined = { bothJoined.countDown() }
                try {
                    val pageA = PresentationPage(pageId, "FA", "a", PageSource.Forwarded("http://localhost:${dev.localPort}/a"), true, true, true, false)
                    pages.request(Presentation.Frame.PageRequest(7, 1, pageId, 1, pane, pageA), leading = true, pane = pane)
                    assertTrue(pages.openLink("http://localhost:${dev2.localPort}/b"))
                    val fwA = pages.shown.value.first { it.page.page == pageId }.forward!!
                    val fwB = pages.shown.value.first { it.slot == PanePages.LINK }.forward!!

                    fireParallelProbes(fwA.port, 1)
                    assertTrue(upgradeEntered.await(5, TimeUnit.SECONDS))
                    fireParallelProbes(fwB.port, 1)
                    assertTrue("both A and B must join active upgrade before releasing upgrade", bothJoined.await(5, TimeUnit.SECONDS))
                    releaseUpgrade.countDown()

                    assertTrue("replacement USERAUTH should be held", redialAuthEntered.await(5, TimeUnit.SECONDS))
                    // Close A while sibling B survives -> replacement USERAUTH MUST stay open!
                    pages.closeFromOrigin(pageId, "closed")
                    assertEquals("replacement USERAUTH must stay open for surviving sibling B", 1L, redialSessionClosed.count)

                    mac.holdUserAuth = null
                    releaseRedial.get()!!.invoke()
                    runBlocking { withTimeout(5_000) { pages.shown.first { it.single().forwardReload == 1 } } }
                    assertEquals("OK2:b-survived", roundTrip(fwB.port, "b-survived"))
                } finally {
                    mac.phoneUpgradeReply = defaultUpgrade
                    mac.holdUserAuth = null
                    releaseUpgrade.countDown()
                    releaseRedial.get()?.invoke()
                    pages.close()
                }
            }

            // (c) Late refusal joining `pending.affected` AFTER `changed` redial started with ONLY A:
            //     closing A must keep replacement USERAUTH alive for late-joining B and reload B cleanly (never pin B)!
            run {
                mac.forwardProhibitedKeys.clear()
                mac.forwardProhibitedKeys += ecOpenSsh(presenceKey)
                val authCount = AtomicInteger(0)
                val bJoined = CountDownLatch(1)
                val redialAuthEntered = CountDownLatch(1)
                val redialSessionClosed = CountDownLatch(1)
                val releaseRedial = java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>()
                val bLinkRef = java.util.concurrent.atomic.AtomicReference<PhoneForward?>()

                mac.holdUserAuth = { session, release ->
                    if (authCount.incrementAndGet() == 2) {
                        session.addCloseFutureListener { redialSessionClosed.countDown() }
                        releaseRedial.set(release)
                        redialAuthEntered.countDown()
                        true
                    } else false
                }
                val pages = PanePages(
                    connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), signerAuth(presenceKey)) },
                    send = {},
                )
                pages.onForwardRefusalJoined = { joinedId ->
                    val bId = pages.shown.value.firstOrNull { it.slot == PanePages.LINK }?.page?.page
                    if (bId != null && joinedId == bId) bJoined.countDown()
                }
                try {
                    val pageA = PresentationPage(pageId, "FA", "a", PageSource.Forwarded("http://localhost:${dev.localPort}/a"), true, true, true, false)
                    pages.request(Presentation.Frame.PageRequest(7, 1, pageId, 1, pane, pageA), leading = true, pane = pane)
                    assertTrue(pages.openLink("http://localhost:${dev2.localPort}/b-late"))
                    val fwA = pages.shown.value.first { it.page.page == pageId }.forward!!
                    val fwB = pages.shown.value.first { it.slot == PanePages.LINK }.forward!!
                    bLinkRef.set(fwB)

                    // Only A hits prohibited on L1 -> upgrade succeeds -> replacement USERAUTH starts with ONLY A registered!
                    val bHeldOnL1 = CountDownLatch(1)
                    val releaseBOnL1 = CountDownLatch(1)
                    val transport = object : ForwardTransport {
                        private val opens = AtomicInteger(0)
                        override fun open(): ForwardTransport.Link {
                            val n = opens.incrementAndGet()
                            if (n == 2) {
                                // Hold replacement login via real FakeMac USERAUTH!
                                return object : ForwardTransport.Link {
                                    private val real = HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), signerAuth(presenceKey))
                                    override val isOpen get() = real.isOpen
                                    override fun tunnel(host: String, port: Int) = real.tunnel(host, port)
                                    override fun tunnel(host: String, port: Int, isAlive: () -> Boolean, registerWake: ((() -> Unit) -> (() -> Unit))?) =
                                        real.tunnel(host, port, isAlive, registerWake)
                                    override fun upgradeKey() = real.upgradeKey()
                                    override fun close() = real.close()
                                }
                            }
                            return object : ForwardTransport.Link {
                                @Volatile override var isOpen = true
                                override fun tunnel(host: String, port: Int): PhoneForward.Tunnel {
                                    if (port == dev2.localPort) {
                                        bHeldOnL1.countDown()
                                        releaseBOnL1.await(10, TimeUnit.SECONDS)
                                    }
                                    throw ForwardProhibited()
                                }
                                override fun upgradeKey(): Remote.KeyUpgrade {
                                    mac.forwardProhibitedKeys.remove(ecOpenSsh(presenceKey))
                                    return Remote.KeyUpgrade.CHANGED
                                }
                                override fun close() { isOpen = false }
                            }
                        }
                    }
                    pages.close()
                    authCount.set(1) // next real SSH auth (n==2) will be #2 and held!
                    val latePages = PanePages(connect = { error("unused") }, send = {}, forwards = transport)
                    latePages.onForwardRefusalJoined = { joinedId ->
                        val bId = latePages.shown.value.firstOrNull { it.slot == PanePages.LINK }?.page?.page
                        if (bId != null && joinedId == bId) bJoined.countDown()
                    }
                    try {
                        latePages.request(Presentation.Frame.PageRequest(7, 1, pageId, 1, pane, pageA), leading = true, pane = pane)
                        assertTrue(latePages.openLink("http://localhost:${dev2.localPort}/b-late"))
                        val lateFwA = latePages.shown.value.first { it.page.page == pageId }.forward!!
                        val lateFwB = latePages.shown.value.first { it.slot == PanePages.LINK }.forward!!

                        // B acquires L1 before L1 is retired so B's refusal arrives AFTER redial USERAUTH has started with only A
                        val bProbe = thread(isDaemon = true) { runCatching { roundTrip(lateFwB.port, "b-late") } }
                        assertTrue("B must hold L1 before A triggers upgrade", bHeldOnL1.await(5, TimeUnit.SECONDS))

                        fireParallelProbes(lateFwA.port, 1)
                        assertTrue("replacement USERAUTH should start with ONLY A registered", redialAuthEntered.await(5, TimeUnit.SECONDS))

                        // Now release B's refusal on L1 WHILE replacement USERAUTH is held -> B joins `pending.affected` AND `redialOpen`!
                        releaseBOnL1.countDown()
                        bProbe.join(3_000)
                        assertTrue("late B must join active upgrade while redial is in flight", bJoined.await(5, TimeUnit.SECONDS))

                        // Close A -> replacement USERAUTH MUST stay alive for late-joining B!
                        latePages.closeFromOrigin(pageId, "closed")
                        assertEquals("replacement USERAUTH must stay open for late-joining sibling B", 1L, redialSessionClosed.count)

                        // Release replacement USERAUTH -> B reloads cleanly, ZERO pin, and serves traffic!
                        mac.holdUserAuth = null
                        releaseRedial.get()!!.invoke()
                        runBlocking { withTimeout(5_000) { latePages.shown.first { it.single().forwardReload == 1 } } }
                        assertNull("late-joining B must NOT be pinned after confirmed changed", latePages.shown.value.single().pinnedError)
                        assertEquals("OK2:late-b-survived", roundTrip(lateFwB.port, "late-b-survived"))
                    } finally {
                        releaseBOnL1.countDown()
                        latePages.close()
                    }
                } finally {
                    mac.holdUserAuth = null
                    releaseRedial.get()?.invoke()
                    pages.close()
                }
            }

            // (d) Closing A during held `changed` redial BEFORE B's delayed refusal arrives:
            //     A's cancelled redial must preserve `CHANGED_REDIAL_OK` so B's later refusal redials under B's ownership (never pins B)!
            run {
                mac.forwardProhibitedKeys.clear()
                mac.forwardProhibitedKeys += ecOpenSsh(presenceKey)
                val bHeldOnL1 = CountDownLatch(1)
                val releaseBOnL1 = CountDownLatch(1)
                val redialAuthEntered = CountDownLatch(1)
                val redialSessionClosed = CountDownLatch(1)
                val aSettled = CountDownLatch(1)
                val releaseRedial = java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>()
                val authCount = AtomicInteger(0)
                mac.holdUserAuth = { session, release ->
                    if (authCount.incrementAndGet() == 1) {
                        session.addCloseFutureListener { redialSessionClosed.countDown() }
                        releaseRedial.set(release)
                        redialAuthEntered.countDown()
                        true
                    } else false
                }
                val transport = object : ForwardTransport {
                    private val opens = AtomicInteger(0)
                    override fun open(): ForwardTransport.Link {
                        val n = opens.incrementAndGet()
                        if (n >= 2) {
                            return object : ForwardTransport.Link {
                                private val real = HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), signerAuth(presenceKey))
                                override val isOpen get() = real.isOpen
                                override fun tunnel(host: String, port: Int) = real.tunnel(host, port)
                                override fun tunnel(host: String, port: Int, isAlive: () -> Boolean, registerWake: ((() -> Unit) -> (() -> Unit))?) =
                                    real.tunnel(host, port, isAlive, registerWake)
                                override fun upgradeKey() = real.upgradeKey()
                                override fun close() = real.close()
                            }
                        }
                        return object : ForwardTransport.Link {
                            @Volatile override var isOpen = true
                            override fun tunnel(host: String, port: Int): PhoneForward.Tunnel {
                                if (port == dev2.localPort) {
                                    bHeldOnL1.countDown()
                                    releaseBOnL1.await(10, TimeUnit.SECONDS)
                                }
                                throw ForwardProhibited()
                            }
                            override fun upgradeKey(): Remote.KeyUpgrade {
                                mac.forwardProhibitedKeys.remove(ecOpenSsh(presenceKey))
                                return Remote.KeyUpgrade.CHANGED
                            }
                            override fun close() { isOpen = false }
                        }
                    }
                }
                val pages = PanePages(connect = { error("unused") }, send = {}, forwards = transport)
                pages.onForwardUpgradeSettled = { aSettled.countDown() }
                try {
                    val pageA = PresentationPage(pageId, "FA", "a", PageSource.Forwarded("http://localhost:${dev.localPort}/a"), true, true, true, false)
                    pages.request(Presentation.Frame.PageRequest(7, 1, pageId, 1, pane, pageA), leading = true, pane = pane)
                    assertTrue(pages.openLink("http://localhost:${dev2.localPort}/b-after-a"))
                    val fwA = pages.shown.value.first { it.page.page == pageId }.forward!!
                    val fwB = pages.shown.value.first { it.slot == PanePages.LINK }.forward!!

                    val bProbe = thread(isDaemon = true) { runCatching { roundTrip(fwB.port, "b-delayed") } }
                    assertTrue(bHeldOnL1.await(5, TimeUnit.SECONDS))

                    // A hits prohibited -> `changed` -> replacement USERAUTH starts with ONLY A
                    fireParallelProbes(fwA.port, 1)
                    assertTrue(redialAuthEntered.await(5, TimeUnit.SECONDS))

                    // Close A BEFORE B's refusal arrives -> A's replacement login cancels and A's upgrade settles!
                    pages.closeFromOrigin(pageId, "closed")
                    assertTrue(redialSessionClosed.await(3, TimeUnit.SECONDS))
                    assertTrue("A's upgrade should settle cleanly after owner cancel", aSettled.await(5, TimeUnit.SECONDS))

                    // Now release B's delayed refusal from L1 -> B MUST redial under its own ownership, NOT get pinned!
                    mac.holdUserAuth = null
                    releaseRedial.get()?.invoke()
                    releaseBOnL1.countDown()
                    bProbe.join(5_000)

                    runBlocking { withTimeout(5_000) { pages.shown.first { it.single().forwardReload == 1 } } }
                    assertNull("delayed B must NOT be pinned when A cancelled redial after changed", pages.shown.value.single().pinnedError)
                    assertEquals("OK2:b-after-a-closed-first", roundTrip(fwB.port, "b-after-a-closed-first"))
                } finally {
                    mac.holdUserAuth = null
                    releaseRedial.get()?.invoke()
                    releaseBOnL1.countDown()
                    pages.close()
                }
            }

            // (e) Exact settlement window: A closes during replacement login -> redial cancels -> BEFORE upgrade records
            //     its outcome in `settledLinkOutcomes`, B's refusal joins `pending.affected` -> upgrade MUST STILL know
            //     the redial was owner-cancelled (NOT failed), retry under B's ownership, and reload B without pinning!
            run {
                mac.forwardProhibitedKeys.clear()
                mac.forwardProhibitedKeys += ecOpenSsh(presenceKey)
                val bHeldOnL1 = CountDownLatch(1)
                val releaseBOnL1 = CountDownLatch(1)
                val bJoined = CountDownLatch(1)
                val redialAuthEntered = CountDownLatch(1)
                val redialSessionClosed = CountDownLatch(1)
                val beforeSettleEntered = CountDownLatch(1)
                val releaseBeforeSettle = CountDownLatch(1)
                val releaseRedial = java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>()
                val authCount = AtomicInteger(0)
                mac.holdUserAuth = { session, release ->
                    if (authCount.incrementAndGet() == 1) {
                        session.addCloseFutureListener { redialSessionClosed.countDown() }
                        releaseRedial.set(release)
                        redialAuthEntered.countDown()
                        true
                    } else false
                }
                val transport = object : ForwardTransport {
                    private val opens = AtomicInteger(0)
                    override fun open(): ForwardTransport.Link {
                        val n = opens.incrementAndGet()
                        if (n >= 2) {
                            return object : ForwardTransport.Link {
                                private val real = HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), signerAuth(presenceKey))
                                override val isOpen get() = real.isOpen
                                override fun tunnel(host: String, port: Int) = real.tunnel(host, port)
                                override fun tunnel(host: String, port: Int, isAlive: () -> Boolean, registerWake: ((() -> Unit) -> (() -> Unit))?) =
                                    real.tunnel(host, port, isAlive, registerWake)
                                override fun upgradeKey() = real.upgradeKey()
                                override fun close() = real.close()
                            }
                        }
                        return object : ForwardTransport.Link {
                            @Volatile override var isOpen = true
                            override fun tunnel(host: String, port: Int): PhoneForward.Tunnel {
                                if (port == dev2.localPort) {
                                    bHeldOnL1.countDown()
                                    releaseBOnL1.await(10, TimeUnit.SECONDS)
                                }
                                throw ForwardProhibited()
                            }
                            override fun upgradeKey(): Remote.KeyUpgrade {
                                mac.forwardProhibitedKeys.remove(ecOpenSsh(presenceKey))
                                return Remote.KeyUpgrade.CHANGED
                            }
                            override fun close() { isOpen = false }
                        }
                    }
                }
                val pages = PanePages(connect = { error("unused") }, send = {}, forwards = transport)
                pages.onForwardRefusalJoined = { joinedId ->
                    val bId = pages.shown.value.firstOrNull { it.slot == PanePages.LINK }?.page?.page
                    if (bId != null && joinedId == bId) bJoined.countDown()
                }
                pages.onBeforeUpgradeSettle = {
                    beforeSettleEntered.countDown()
                    releaseBeforeSettle.await(10, TimeUnit.SECONDS)
                }
                try {
                    val pageA = PresentationPage(pageId, "FA", "a", PageSource.Forwarded("http://localhost:${dev.localPort}/a"), true, true, true, false)
                    pages.request(Presentation.Frame.PageRequest(7, 1, pageId, 1, pane, pageA), leading = true, pane = pane)
                    assertTrue(pages.openLink("http://localhost:${dev2.localPort}/b-settle-window"))
                    val fwA = pages.shown.value.first { it.page.page == pageId }.forward!!
                    val fwB = pages.shown.value.first { it.slot == PanePages.LINK }.forward!!

                    val bProbe = thread(isDaemon = true) { runCatching { roundTrip(fwB.port, "b-window") } }
                    assertTrue(bHeldOnL1.await(5, TimeUnit.SECONDS))

                    fireParallelProbes(fwA.port, 1)
                    assertTrue(redialAuthEntered.await(5, TimeUnit.SECONDS))

                    // Close A -> replacement redial cancels with ForwardOwnerCancelledException and pauses right BEFORE recording outcome!
                    pages.closeFromOrigin(pageId, "closed")
                    assertTrue(redialSessionClosed.await(3, TimeUnit.SECONDS))
                    assertTrue("upgrade worker should pause right before recording outcome", beforeSettleEntered.await(5, TimeUnit.SECONDS))

                    // Release B's refusal so B joins `pending.affected` BEFORE outcome is recorded!
                    mac.holdUserAuth = null
                    releaseRedial.get()?.invoke()
                    releaseBOnL1.countDown()
                    bProbe.join(3_000)
                    assertTrue("B must join pending.affected before upgrade records outcome", bJoined.await(5, TimeUnit.SECONDS))

                    // Now release upgrade settlement -> MUST retry under B's ownership and reload B (NEVER pin B!)
                    releaseBeforeSettle.countDown()
                    runBlocking { withTimeout(5_000) { pages.shown.first { it.single().forwardReload == 1 } } }
                    assertNull("B joining during settlement after owner-cancelled redial must NOT be pinned", pages.shown.value.single().pinnedError)
                    assertEquals("OK2:b-joined-during-settle", roundTrip(fwB.port, "b-joined-during-settle"))
                } finally {
                    mac.holdUserAuth = null
                    releaseRedial.get()?.invoke()
                    releaseBOnL1.countDown()
                    releaseBeforeSettle.countDown()
                    pages.close()
                }
            }

            // (f) Canceling the follow-up redial for B must ALSO preserve `CHANGED_REDIAL_OK` so a third page C's
            //     delayed refusal on L1 still redials under C's ownership instead of getting pinned!
            run {
                mac.forwardProhibitedKeys.clear()
                mac.forwardProhibitedKeys += ecOpenSsh(presenceKey)
                val bHeldOnL1 = CountDownLatch(1)
                val releaseBOnL1 = CountDownLatch(1)
                val cHeldOnL1 = CountDownLatch(1)
                val releaseCOnL1 = CountDownLatch(1)
                val bJoined = CountDownLatch(1)
                val firstRedialEntered = CountDownLatch(1)
                val firstRedialClosed = CountDownLatch(1)
                val secondRedialEntered = CountDownLatch(1)
                val secondRedialClosed = CountDownLatch(1)
                val beforeSettleEntered = CountDownLatch(1)
                val releaseBeforeSettle = CountDownLatch(1)
                val upgradeSettled = CountDownLatch(1)
                val releaseFirstRedial = java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>()
                val releaseSecondRedial = java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>()
                val authCount = AtomicInteger(0)

                val dev3 = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
                val dev3Thread = thread(isDaemon = true) {
                    while (!dev3.isClosed) {
                        val s = try { dev3.accept() } catch (_: Exception) { break }
                        thread(isDaemon = true) {
                            s.use { sock ->
                                val line = sock.getInputStream().bufferedReader().readLine() ?: return@use
                                sock.getOutputStream().write("OK3:$line\n".toByteArray())
                                sock.getOutputStream().flush()
                            }
                        }
                    }
                }
                mac.holdUserAuth = { session, release ->
                    when (authCount.incrementAndGet()) {
                        1 -> {
                            session.addCloseFutureListener { firstRedialClosed.countDown() }
                            releaseFirstRedial.set(release)
                            firstRedialEntered.countDown()
                            true
                        }
                        2 -> {
                            session.addCloseFutureListener { secondRedialClosed.countDown() }
                            releaseSecondRedial.set(release)
                            secondRedialEntered.countDown()
                            true
                        }
                        else -> false
                    }
                }
                val transport = object : ForwardTransport {
                    private val opens = AtomicInteger(0)
                    override fun open(): ForwardTransport.Link {
                        val n = opens.incrementAndGet()
                        if (n >= 2) {
                            return object : ForwardTransport.Link {
                                private val real = HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), signerAuth(presenceKey))
                                override val isOpen get() = real.isOpen
                                override fun tunnel(host: String, port: Int) = real.tunnel(host, port)
                                override fun tunnel(host: String, port: Int, isAlive: () -> Boolean, registerWake: ((() -> Unit) -> (() -> Unit))?) =
                                    real.tunnel(host, port, isAlive, registerWake)
                                override fun upgradeKey() = real.upgradeKey()
                                override fun close() = real.close()
                            }
                        }
                        return object : ForwardTransport.Link {
                            @Volatile override var isOpen = true
                            override fun tunnel(host: String, port: Int): PhoneForward.Tunnel {
                                when (port) {
                                    dev2.localPort -> { bHeldOnL1.countDown(); releaseBOnL1.await(10, TimeUnit.SECONDS) }
                                    dev3.localPort -> { cHeldOnL1.countDown(); releaseCOnL1.await(10, TimeUnit.SECONDS) }
                                }
                                throw ForwardProhibited()
                            }
                            override fun upgradeKey(): Remote.KeyUpgrade {
                                mac.forwardProhibitedKeys.remove(ecOpenSsh(presenceKey))
                                return Remote.KeyUpgrade.CHANGED
                            }
                            override fun close() { isOpen = false }
                        }
                    }
                }
                val pages = PanePages(connect = { error("unused") }, send = {}, forwards = transport)
                pages.onForwardRefusalJoined = { joinedId -> if (joinedId == pageId2) bJoined.countDown() }
                pages.onBeforeUpgradeSettle = {
                    beforeSettleEntered.countDown()
                    releaseBeforeSettle.await(10, TimeUnit.SECONDS)
                }
                pages.onForwardUpgradeSettled = { upgradeSettled.countDown() }
                try {
                    val pageA = PresentationPage(pageId, "FA", "a", PageSource.Forwarded("http://localhost:${dev.localPort}/a"), true, true, true, false)
                    val pageB = PresentationPage(pageId2, "FB", "b", PageSource.Forwarded("http://localhost:${dev2.localPort}/b"), true, true, true, false)
                    pages.request(Presentation.Frame.PageRequest(7, 1, pageId, 1, pane, pageA), leading = true, pane = pane)
                    pages.request(Presentation.Frame.PageRequest(7, 2, pageId2, 2, null, pageB), leading = true, pane = pane)
                    assertTrue(pages.openLink("http://localhost:${dev3.localPort}/c"))
                    val fwA = pages.shown.value.first { it.page.page == pageId }.forward!!
                    val fwB = pages.shown.value.first { it.page.page == pageId2 }.forward!!
                    val fwC = pages.shown.value.first { it.slot == PanePages.LINK }.forward!!

                    val bProbe = thread(isDaemon = true) { runCatching { roundTrip(fwB.port, "b") } }
                    val cProbe = thread(isDaemon = true) { runCatching { roundTrip(fwC.port, "c") } }
                    assertTrue(bHeldOnL1.await(5, TimeUnit.SECONDS))
                    assertTrue(cHeldOnL1.await(5, TimeUnit.SECONDS))

                    // 1. A triggers upgrade -> first redial starts -> close A -> pauses before settlement
                    fireParallelProbes(fwA.port, 1)
                    assertTrue(firstRedialEntered.await(5, TimeUnit.SECONDS))
                    pages.closeFromOrigin(pageId, "closed")
                    assertTrue(firstRedialClosed.await(3, TimeUnit.SECONDS))
                    assertTrue(beforeSettleEntered.await(5, TimeUnit.SECONDS))

                    // 2. B joins during settlement -> follow-up redial starts for B -> close B during follow-up redial!
                    releaseBOnL1.countDown()
                    bProbe.join(3_000)
                    assertTrue(bJoined.await(5, TimeUnit.SECONDS))
                    releaseBeforeSettle.countDown()
                    assertTrue("follow-up redial for B should start", secondRedialEntered.await(5, TimeUnit.SECONDS))
                    pages.closeFromOrigin(pageId2, "closed")
                    assertTrue("follow-up redial for B must cancel on B close", secondRedialClosed.await(3, TimeUnit.SECONDS))
                    assertTrue("upgrade worker must settle after B closes", upgradeSettled.await(5, TimeUnit.SECONDS))

                    // 3. Delayed refusal from C arrives AFTER B's follow-up redial cancelled -> C MUST still redial & reload (NEVER pin)!
                    mac.holdUserAuth = null
                    releaseFirstRedial.get()?.invoke()
                    releaseSecondRedial.get()?.invoke()
                    releaseCOnL1.countDown()
                    cProbe.join(5_000)

                    runBlocking { withTimeout(5_000) { pages.shown.first { it.single().forwardReload == 1 } } }
                    assertNull("delayed C must NOT be pinned after follow-up redial cancelled by B close", pages.shown.value.single().pinnedError)
                    assertEquals("OK3:c-after-followup-cancel", roundTrip(fwC.port, "c-after-followup-cancel"))
                } finally {
                    mac.holdUserAuth = null
                    releaseFirstRedial.get()?.invoke()
                    releaseSecondRedial.get()?.invoke()
                    releaseBOnL1.countDown()
                    releaseCOnL1.countDown()
                    releaseBeforeSettle.countDown()
                    pages.close()
                    runCatching { dev3.close() }
                    dev3Thread.interrupt()
                }
            }
        } finally {
            runCatching { dev2.close() }
            dev2Thread.interrupt()
        }
    }

    @Test fun queuedDirectTcpipOpenCannotCrossPageCloseAndAlreadyIssuedOpenPreservesSibling() {
        val dev2 = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val dev2Thread = thread(isDaemon = true) {
            while (!dev2.isClosed) {
                val s = try { dev2.accept() } catch (_: Exception) { break }
                thread(isDaemon = true) {
                    s.use { sock ->
                        val line = sock.getInputStream().bufferedReader().readLine() ?: return@use
                        sock.getOutputStream().write("OK2:$line\n".toByteArray())
                        sock.getOutputStream().flush()
                    }
                }
            }
        }
        val l1ConnRef = java.util.concurrent.atomic.AtomicReference<HostConnection?>()
        val pages = PanePages(
            connect = {
                HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), signerAuth(presenceKey)).also { c ->
                    l1ConnRef.compareAndSet(null, c)
                }
            },
            send = {},
        )
        try {
            // 1. Establish adopted forward link L1 via A
            val pageA = PresentationPage(pageId, "FA", "a", PageSource.Forwarded("http://localhost:${dev.localPort}/a"), true, true, true, false)
            pages.request(Presentation.Frame.PageRequest(7, 1, pageId, 1, pane, pageA), leading = true, pane = pane)
            val fwA = pages.shown.value.single().forward!!
            assertEquals("OK:warmup", roundTrip(fwA.port, "warmup"))

            // (a) Hold A's actual direct-tcpip OPEN on FakeMac, queue B behind A on tunnelGate,
            //     close B BEFORE releasing A -> B's worker exits immediately and ZERO B direct-tcpip OPEN reaches Mac!
            assertTrue(pages.openLink("http://localhost:${dev2.localPort}/b-queued"))
            val bShown = pages.shown.value.first { it.slot == PanePages.LINK }
            val fwB = bShown.forward!!
            val bWorkerExited = CountDownLatch(1)
            fwB.onWorkerExit = { bWorkerExited.countDown() }

            val aOpenHeld = CountDownLatch(1)
            val releaseAOpen = java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>()
            mac.forwardConnectAttempts.clear()
            mac.holdDirectTcpipOpen = { port, release ->
                if (port == dev.localPort) {
                    releaseAOpen.set(release)
                    aOpenHeld.countDown()
                    true
                } else false
            }

            val aReply = java.util.concurrent.atomic.AtomicReference<String?>()
            val aDone = CountDownLatch(1)
            thread(isDaemon = true) { try { aReply.set(roundTrip(fwA.port, "a-held")) } finally { aDone.countDown() } }
            assertTrue("A's direct-tcpip OPEN should be held on FakeMac", aOpenHeld.await(5, TimeUnit.SECONDS))

            // Start B request -> queues behind A on HostConnection.tunnelGate!
            val bDone = CountDownLatch(1)
            thread(isDaemon = true) { try { runCatching { roundTrip(fwB.port, "b-queued") } } finally { bDone.countDown() } }
            // Wait briefly for B's local socket to be accepted and enter tunnelGate wait
            val bStartDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (System.nanoTime() < bStartDeadline && bDone.count > 0 && Thread.getAllStackTraces().keys.none { it.name == "forward-conn" && (it.state == Thread.State.TIMED_WAITING || it.state == Thread.State.WAITING) }) {
                Thread.yield()
            }

            // Close B while A's OPEN is STILL HELD -> B wakes and exits BEFORE A releases!
            pages.closeByUser(bShown.page.page)
            assertTrue("queued B forward-conn worker must exit immediately on close", bWorkerExited.await(3, TimeUnit.SECONDS))
            assertTrue("queued B local socket must exit immediately on close", bDone.await(3, TimeUnit.SECONDS))

            // Release A's OPEN -> A serves cleanly, ZERO direct-tcpip OPEN for closed B!
            mac.holdDirectTcpipOpen = null
            releaseAOpen.get()!!.invoke()
            assertTrue("A must complete after OPEN releases", aDone.await(5, TimeUnit.SECONDS))
            assertEquals("OK:a-held", aReply.get())
            assertTrue("zero direct-tcpip OPEN may target closed B (${dev2.localPort}): ${mac.forwardConnectAttempts}",
                mac.forwardConnectAttempts.none { it.endsWith(":${dev2.localPort}") })

            // (b) Unanswered already-issued B OPEN: hold B's actual direct-tcpip OPEN permanently, close B ->
            //     1. An already-open sibling A tunnel keeps streaming with ZERO interruption,
            //     2. A FRESH sibling A request succeeds immediately BEFORE B's unanswered OPEN is ever released, AND
            //     3. Once A's last useful tunnel on L1 closes, detached L1 auto-reclaims (closing its server session
            //        and exiting B's stuck worker) WITHOUT calling pages.close() or releasing B's unanswered OPEN!
            assertTrue(pages.openLink("http://localhost:${dev2.localPort}/b-issued"))
            val b2Shown = pages.shown.value.first { it.slot == PanePages.LINK }
            val fwB2 = b2Shown.forward!!
            val b2WorkerExited = CountDownLatch(1)
            fwB2.onWorkerExit = { b2WorkerExited.countDown() }
            val l1SessionClosed = CountDownLatch(1)
            mac.onSessionClosed = { l1SessionClosed.countDown() }
            val bOpenHeld = CountDownLatch(1)
            val releaseBOpen = java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>()
            mac.holdDirectTcpipOpen = { port, release ->
                if (port == dev2.localPort) {
                    releaseBOpen.set(release)
                    bOpenHeld.countDown()
                    true
                } else false
            }
            // Establish an already-open streaming socket on sibling A BEFORE B's OPEN wedges L1!
            val existingASocket = Socket("127.0.0.1", fwA.port).apply { soTimeout = 5_000 }
            try {
                // Trigger B's already-issued direct-tcpip OPEN (remains UNANSWERED on FakeMac!)
                thread(isDaemon = true) { runCatching { roundTrip(fwB2.port, "b-issued") } }
                assertTrue("B's already-issued direct-tcpip OPEN should be held", bOpenHeld.await(5, TimeUnit.SECONDS))

                // Close B while B's OPEN stays UNANSWERED -> do NOT release B's OPEN!
                pages.closeByUser(b2Shown.page.page)

                // (1) Existing sibling A socket on L1 STILL streams cleanly (L1 was NOT torn down!)
                existingASocket.getOutputStream().write("existing-a-alive\n".toByteArray())
                existingASocket.getOutputStream().flush()
                assertEquals("OK:existing-a-alive", existingASocket.getInputStream().bufferedReader().readLine())

                // (2) Fresh sibling A request succeeds IMMEDIATELY on a fresh link BEFORE B's unanswered OPEN is ever released!
                assertEquals("OK:fresh-a-unblocked", roundTrip(fwA.port, "fresh-a-unblocked"))

                // (3) Closing A's last live tunnel on L1 automatically reclaims detached L1 & unblocks B2's stuck worker
                //     EVEN IF `f.close()` (SSH CHANNEL_CLOSE) stalls behind a blocked write or rekey!
                val tunnelCloseStalled = CountDownLatch(1)
                val releaseTunnelClose = CountDownLatch(1)
                l1ConnRef.get()!!.onBeforeTunnelClose = {
                    tunnelCloseStalled.countDown()
                    releaseTunnelClose.await(10, TimeUnit.SECONDS)
                }
                try {
                    existingASocket.close()
                    assertTrue("f.close() should be stalled on L1", tunnelCloseStalled.await(5, TimeUnit.SECONDS))
                    assertTrue("detached wedged L1 server session must close BEFORE stalled f.close() finishes",
                        l1SessionClosed.await(3, TimeUnit.SECONDS))
                    assertTrue("retired B2 worker stuck on unanswered OPEN must exit BEFORE stalled f.close() finishes",
                        b2WorkerExited.await(3, TimeUnit.SECONDS))
                    // Fresh A continues working cleanly on L2 after L1 reclaimed
                    assertEquals("OK:fresh-a-after-reclaim", roundTrip(fwA.port, "fresh-a-after-reclaim"))
                } finally {
                    l1ConnRef.get()?.onBeforeTunnelClose = null
                    releaseTunnelClose.countDown()
                }
            } finally {
                mac.onSessionClosed = null
                runCatching { existingASocket.close() }
                mac.holdDirectTcpipOpen = null
                releaseBOpen.get()?.invoke()
            }
        } finally {
            mac.holdDirectTcpipOpen = null
            pages.close()
            runCatching { dev2.close() }
            dev2Thread.interrupt()
        }
    }

    @Test fun closingForwardedPageDoesNotBlockBehindStalledSshTunnelClose() {
        val tunnelCloseEntered = CountDownLatch(1)
        val releaseTunnelClose = CountDownLatch(1)
        val tunnelReady = CountDownLatch(1)
        val transport = object : ForwardTransport {
            override fun open(): ForwardTransport.Link = object : ForwardTransport.Link {
                @Volatile override var isOpen = true
                override fun tunnel(host: String, port: Int): PhoneForward.Tunnel {
                    val s = Socket("127.0.0.1", port)
                    tunnelReady.countDown()
                    return object : PhoneForward.Tunnel {
                        override val input = s.getInputStream()
                        override val output = s.getOutputStream()
                        override fun close() {
                            tunnelCloseEntered.countDown()
                            releaseTunnelClose.await(10, TimeUnit.SECONDS)
                            runCatching { s.close() }
                        }
                    }
                }
                override fun upgradeKey() = Remote.KeyUpgrade.CURRENT
                override fun close() { isOpen = false }
            }
        }
        val pages = PanePages(connect = { error("unused") }, send = {}, forwards = transport)
        try {
            val pageA = PresentationPage(pageId, "FA", "a", PageSource.Forwarded("http://localhost:${dev.localPort}/a"), true, true, true, false)
            pages.request(Presentation.Frame.PageRequest(7, 1, pageId, 1, pane, pageA), leading = true, pane = pane)
            val fwA = pages.shown.value.single().forward!!

            val clientSock = Socket("127.0.0.1", fwA.port).apply { soTimeout = 3_000 }
            assertTrue("tunnel should be established before close", tunnelReady.await(5, TimeUnit.SECONDS))

            // Close page A while SSH Tunnel.close() blocks -> closeByUser MUST return immediately AND local socket sees EOF!
            val t0 = System.nanoTime()
            pages.closeByUser(pageId)
            val closeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
            assertTrue("closeByUser must not block behind SSH tunnel close (${closeMs}ms)", closeMs < 1_000)
            assertTrue("SSH tunnel close should run asynchronously", tunnelCloseEntered.await(3, TimeUnit.SECONDS))
            val readResult = runCatching { clientSock.getInputStream().read() }.getOrDefault(-1)
            assertEquals("local client socket must close immediately without waiting for SSH CHANNEL_CLOSE", -1, readResult)
            runCatching { clientSock.close() }
        } finally {
            releaseTunnelClose.countDown()
            pages.close()
        }
    }

    @Test fun upgradeSessionOpenSharesGateWithTunnelSoRetiredPageCannotEmitDirectTcpip() {
        val dev2 = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val dev2Thread = thread(isDaemon = true) {
            while (!dev2.isClosed) {
                val s = try { dev2.accept() } catch (_: Exception) { break }
                thread(isDaemon = true) {
                    s.use { sock ->
                        val line = sock.getInputStream().bufferedReader().readLine() ?: return@use
                        sock.getOutputStream().write("OK2:$line\n".toByteArray())
                        sock.getOutputStream().flush()
                    }
                }
            }
        }
        val conn = HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), signerAuth(presenceKey))
        val sessionOpenHeld = CountDownLatch(1)
        val releaseSessionOpen = java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>()
        val holdFirst = AtomicBoolean(true)
        mac.forwardConnectAttempts.clear()
        mac.onSessionOpenRelease = { _, release -> releaseSessionOpen.set(release) }
        mac.onSessionOpenHeld = { sessionOpenHeld.countDown() }
        mac.holdSessionOpenWhen = { holdFirst.compareAndSet(true, false) }
        try {
            // 1. Start upgradeKey() -> stalls inside real SSH_MSG_CHANNEL_OPEN ("session") holding openGate!
            val upgradeDone = CountDownLatch(1)
            thread(isDaemon = true) {
                try { conn.upgradeKey(timeoutMs = 5_000) } finally { upgradeDone.countDown() }
            }
            assertTrue("upgradeKey session OPEN should be held on FakeMac", sessionOpenHeld.await(5, TimeUnit.SECONDS))

            // 2. Queue B's tunnel() behind upgradeKey() on the shared openGate
            val bAlive = AtomicBoolean(true)
            val bWake = java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>()
            val bErr = java.util.concurrent.atomic.AtomicReference<Throwable?>()
            val bDone = CountDownLatch(1)
            val bThread = thread(name = "b-tunnel-behind-upgrade", isDaemon = true) {
                try {
                    conn.tunnel(
                        host = "localhost",
                        port = dev2.localPort,
                        isAlive = { bAlive.get() },
                        registerWake = { w -> bWake.set(w); { bWake.compareAndSet(w, null) } },
                    ).close()
                } catch (t: Throwable) {
                    bErr.set(t)
                } finally {
                    bDone.countDown()
                }
            }
            val parkDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (System.nanoTime() < parkDeadline && bWake.get() == null) Thread.yield()
            assertNotNull("B must register on shared openGate behind upgradeKey", bWake.get())

            // 3. Retire B BEFORE releasing upgradeKey's session OPEN -> B exits immediately!
            bAlive.set(false)
            bWake.get()?.invoke()
            assertTrue("retired B queued behind upgradeKey must exit BEFORE session OPEN releases", bDone.await(3, TimeUnit.SECONDS))
            assertTrue("expected IOException for retired B, got ${bErr.get()}", bErr.get() is IOException)

            // 4. Release upgradeKey's session OPEN -> ZERO direct-tcpip OPEN may ever reach Mac for retired B!
            mac.holdSessionOpenWhen = null
            releaseSessionOpen.get()!!.invoke()
            assertTrue("upgradeKey must finish after session OPEN releases", upgradeDone.await(5, TimeUnit.SECONDS))
            assertTrue("zero direct-tcpip OPEN may reach Mac for retired B: ${mac.forwardConnectAttempts}",
                mac.forwardConnectAttempts.none { it.endsWith(":${dev2.localPort}") })
            bThread.join(1_000)
        } finally {
            mac.holdSessionOpenWhen = null
            mac.onSessionOpenHeld = null
            mac.onSessionOpenRelease = null
            releaseSessionOpen.get()?.invoke()
            conn.close()
            runCatching { dev2.close() }
            dev2Thread.interrupt()
        }
    }

    @Test fun solePresenceWaiterRetirementCancelsQueuedLaunchVisiblePromptAndIgnoresLateSuccess() {
        // (a) Queued-launch boundary: sole waiter cancels BEFORE Main runs posted launch -> ZERO native prompt shown!
        run {
            val gate = PresenceGate(waitMs = 30_000)
            val mainQueue = java.util.concurrent.ConcurrentLinkedQueue<() -> Unit>()
            val nativeShown = AtomicInteger(0)
            val nativeCancelled = AtomicInteger(0)
            val promptOwner = PresenceGate.NativePromptOwner(
                canShowNow = { true },
                postMain = { mainQueue += it },
                showNative = { _, _ ->
                    nativeShown.incrementAndGet()
                    PresenceGate.CancelHandle { nativeCancelled.incrementAndGet() }
                },
            )
            gate.bindAsker(promptOwner) { isLive, done -> promptOwner.launch(isLive, done) }
            val scopeB = HostConnection.DialScope()
            val bDone = CountDownLatch(1)
            val bRes = AtomicBoolean(true)
            thread(isDaemon = true) {
                bRes.set(HostConnection.withDialScope(scopeB) { gate.await() })
                bDone.countDown()
            }
            val enqueueDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (mainQueue.isEmpty() && System.nanoTime() < enqueueDeadline) Thread.yield()
            assertEquals("launch task must be queued on Main before cancelling", 1, mainQueue.size)

            scopeB.cancel()
            assertTrue("sole waiter must exit immediately on cancel", bDone.await(3, TimeUnit.SECONDS))
            assertFalse(bRes.get())

            // Drain Main queue -> final isLive() fence must prevent native PIN UI from ever launching!
            while (true) { (mainQueue.poll() ?: break).invoke() }
            assertEquals("zero native prompts may show after sole waiter retired pre-launch", 0, nativeShown.get())
            assertFalse("retired attempt must not grant freshness", gate.fresh())
        }

        // (b) Visible-prompt boundary + immediate retirement at scope.cancel() + serialized replacement through terminal callback!
        //     Simulates AndroidX Biometric 1.4.0's shared BiometricFragment callback slot: prompt #2 MUST NOT launch
        //     until prompt #1 delivers its terminal callback (error OR late success), and prompt #1's terminal callback
        //     can NEVER refresh `gate.fresh()` or settle replacement dial C!
        run {
            val gate = PresenceGate(waitMs = 30_000)
            val nativeShown = AtomicInteger(0)
            val nativeCancelled = AtomicInteger(0)
            val activeCallback = java.util.concurrent.atomic.AtomicReference<Pair<() -> Unit, () -> Unit>?>()
            val promptReady = java.util.concurrent.atomic.AtomicReference(CountDownLatch(1))
            val promptOwner = PresenceGate.NativePromptOwner(
                canShowNow = { true },
                postMain = { it() },
                showNative = { onSuccess, onError ->
                    nativeShown.incrementAndGet()
                    // Shared Activity BiometricFragment slot: a new launch overwrites the single active callback!
                    activeCallback.set(onSuccess to onError)
                    promptReady.get().countDown()
                    PresenceGate.CancelHandle { nativeCancelled.incrementAndGet() }
                },
            )
            gate.bindAsker(promptOwner) { isLive, done -> promptOwner.launch(isLive, done) }
            val scopeB = HostConnection.DialScope()
            val bDone = CountDownLatch(1)
            val bRes = AtomicBoolean(true)
            thread(isDaemon = true) {
                bRes.set(HostConnection.withDialScope(scopeB) { gate.await() })
                bDone.countDown()
            }
            assertTrue("native prompt #1 should become visible", promptReady.get().await(5, TimeUnit.SECONDS))
            assertEquals(1, nativeShown.get())

            // Cancel sole waiter -> retires attempt SYNCHRONOUSLY inside scopeB.cancel() and cancels native prompt #1!
            scopeB.cancel()
            assertTrue("sole waiter must exit immediately on cancel", bDone.await(3, TimeUnit.SECONDS))
            assertFalse(bRes.get())
            assertEquals("retiring sole waiter must cancel active native prompt", 1, nativeCancelled.get())

            // Start replacement live dial C BEFORE prompt #1's terminal callback has fired!
            promptReady.set(CountDownLatch(1))
            val scopeC = HostConnection.DialScope()
            val cDone = CountDownLatch(1)
            val cRes = AtomicBoolean(false)
            thread(isDaemon = true) {
                cRes.set(HostConnection.withDialScope(scopeC) { gate.await() })
                cDone.countDown()
            }
            // Wait briefly for C to enter gate.await() and queue behind prompt #1
            val cQueueDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(150)
            while (System.nanoTime() < cQueueDeadline && nativeShown.get() == 1) Thread.yield()
            assertEquals("prompt #2 must NOT overwrite shared BiometricFragment before prompt #1 terminal callback", 1, nativeShown.get())

            // Deliver prompt #1's late terminal onSuccess() -> MUST NOT grant freshness or settle C, and MUST now launch prompt #2!
            activeCallback.get()!!.first.invoke()
            assertFalse("late success from retired prompt #1 must never grant freshness", gate.fresh())
            assertEquals("late success from retired prompt #1 must not settle replacement C", 1L, cDone.count)
            assertTrue("prompt #2 must launch once prompt #1 terminal callback completes", promptReady.get().await(5, TimeUnit.SECONDS))
            assertEquals(2, nativeShown.get())

            // Confirm prompt #2 -> C succeeds and refreshes shared grant!
            activeCallback.get()!!.first.invoke()
            assertTrue(cDone.await(3, TimeUnit.SECONDS))
            assertTrue(cRes.get())
            assertTrue(gate.fresh())
        }

        // (c) Surviving coalesced waiter: cancelling B keeps native prompt alive for A (zero cancel) and A succeeds!
        run {
            val gate = PresenceGate(waitMs = 30_000)
            val nativeShown = AtomicInteger(0)
            val nativeCancelled = AtomicInteger(0)
            val lastSuccess = java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>()
            val promptReady = CountDownLatch(1)
            val promptOwner = PresenceGate.NativePromptOwner(
                canShowNow = { true },
                postMain = { it() },
                showNative = { onSuccess, _ ->
                    nativeShown.incrementAndGet()
                    lastSuccess.set(onSuccess)
                    promptReady.countDown()
                    PresenceGate.CancelHandle { nativeCancelled.incrementAndGet() }
                },
            )
            gate.bindAsker(promptOwner) { isLive, done -> promptOwner.launch(isLive, done) }
            val scopeB = HostConnection.DialScope()
            val scopeA = HostConnection.DialScope()
            val bDone = CountDownLatch(1)
            val aDone = CountDownLatch(1)
            val aRes = AtomicBoolean(false)
            thread(isDaemon = true) { HostConnection.withDialScope(scopeB) { gate.await() }; bDone.countDown() }
            assertTrue(promptReady.await(5, TimeUnit.SECONDS))
            val aThread = thread(isDaemon = true) {
                aRes.set(HostConnection.withDialScope(scopeA) { gate.await() })
                aDone.countDown()
            }
            val joinDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (System.nanoTime() < joinDeadline && aThread.state != Thread.State.TIMED_WAITING) Thread.yield()

            scopeB.cancel()
            assertTrue(bDone.await(3, TimeUnit.SECONDS))
            assertEquals("surviving coalesced waiter A must keep native prompt alive", 0, nativeCancelled.get())
            assertEquals(1L, aDone.count)

            lastSuccess.get()!!.invoke()
            assertTrue(aDone.await(3, TimeUnit.SECONDS))
            assertTrue(aRes.get())
            assertTrue(gate.fresh())
        }

        // (d) Android 10 credential activity: MainActivity enters onPause() (`unbindAsker` + `!canShowNow`) while prompt is visible ->
        //     ownership MUST stay alive so PIN success still settles waiters and refreshes `gate.fresh()`!
        //     And `abandon()` (Activity destroyed) MUST settle active waiters immediately with `false` (no 3-minute hang)!
        run {
            val gate = PresenceGate(waitMs = 30_000)
            val resumed = AtomicBoolean(true)
            val lastSuccess = java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>()
            val promptReady = CountDownLatch(1)
            val promptOwner = PresenceGate.NativePromptOwner(
                canShowNow = { resumed.get() },
                postMain = { it() },
                showNative = { onSuccess, _ ->
                    lastSuccess.set(onSuccess)
                    promptReady.countDown()
                    PresenceGate.CancelHandle { }
                },
            )
            gate.bindAsker(promptOwner) { isLive, done -> promptOwner.launch(isLive, done) }
            val aDone = CountDownLatch(1)
            val aRes = AtomicBoolean(false)
            thread(isDaemon = true) { aRes.set(gate.await()); aDone.countDown() }
            assertTrue(promptReady.await(5, TimeUnit.SECONDS))

            // Simulate Android 10 ConfirmDeviceCredentialActivity pausing MainActivity (unbindAsker WITHOUT reset!)
            resumed.set(false)
            gate.unbindAsker(promptOwner)
            lastSuccess.get()!!.invoke()
            assertTrue("PIN result across Android 10 onPause must settle waiter", aDone.await(3, TimeUnit.SECONDS))
            assertTrue("PIN success across Android 10 onPause must grant access", aRes.get())
            assertTrue("PIN success across Android 10 onPause must refresh freshness", gate.fresh())

            // Separate gate: `abandon()` (onDestroy) settles waiting dial immediately with false
            val gate2 = PresenceGate(waitMs = 30_000)
            val p2Ready = CountDownLatch(1)
            val p2Cancelled = AtomicInteger(0)
            val owner2 = PresenceGate.NativePromptOwner(
                canShowNow = { true },
                postMain = { it() },
                showNative = { _, _ -> p2Ready.countDown(); PresenceGate.CancelHandle { p2Cancelled.incrementAndGet() } },
            )
            gate2.bindAsker(owner2) { isLive, done -> owner2.launch(isLive, done) }
            val d2Done = CountDownLatch(1)
            val d2Res = AtomicBoolean(true)
            thread(isDaemon = true) { d2Res.set(gate2.await()); d2Done.countDown() }
            assertTrue(p2Ready.await(5, TimeUnit.SECONDS))
            owner2.abandon()
            assertTrue("abandon() must settle waiter immediately without 3-minute hang", d2Done.await(3, TimeUnit.SECONDS))
            assertFalse(d2Res.get())
            assertEquals(1, p2Cancelled.get())
        }

        // (e) Delayed posted `cancelAuthentication()` queued on Main AFTER prompt #1's terminal callback promotes prompt #2:
        //     revalidating `active === req` on Main MUST prevent prompt #1's delayed cancel from cancelling replacement prompt #2!
        run {
            val gate = PresenceGate(waitMs = 30_000)
            val mainQueue = java.util.concurrent.ConcurrentLinkedQueue<() -> Unit>()
            val nativeShown = AtomicInteger(0)
            val fragmentCancelledByPrompt = java.util.concurrent.CopyOnWriteArrayList<Int>()
            val activeFragmentCallbacks = java.util.concurrent.atomic.AtomicReference<Pair<() -> Unit, () -> Unit>?>()
            val promptOwner = PresenceGate.NativePromptOwner(
                canShowNow = { true },
                postMain = { mainQueue += it },
                showNative = { onSuccess, onError ->
                    val num = nativeShown.incrementAndGet()
                    activeFragmentCallbacks.set(onSuccess to onError)
                    // Real AndroidX Biometric 1.4.0 resolves the single shared Activity fragment at execution time!
                    PresenceGate.CancelHandle { fragmentCancelledByPrompt += nativeShown.get() }
                },
            )
            gate.bindAsker(promptOwner) { isLive, done -> promptOwner.launch(isLive, done) }

            val scopeB = HostConnection.DialScope()
            val bDone = CountDownLatch(1)
            thread(isDaemon = true) { HostConnection.withDialScope(scopeB) { gate.await() }; bDone.countDown() }
            val waitQ1 = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (mainQueue.isEmpty() && System.nanoTime() < waitQ1) Thread.yield()
            // Drain Main -> prompt #1 launches!
            while (true) { (mainQueue.poll() ?: break).invoke() }
            assertEquals(1, nativeShown.get())
            val prompt1Error = activeFragmentCallbacks.get()!!.second

            // Enqueue prompt #1's terminal callback onto Main AHEAD of scopeB.cancel()'s delayed cancel runnable!
            mainQueue += { prompt1Error() }
            scopeB.cancel()
            assertTrue(bDone.await(3, TimeUnit.SECONDS))

            // Start replacement dial C while prompt #1's terminal callback + delayed cancel are both sitting in mainQueue
            val scopeC = HostConnection.DialScope()
            val cDone = CountDownLatch(1)
            val cRes = AtomicBoolean(false)
            val cThread = thread(isDaemon = true) {
                cRes.set(HostConnection.withDialScope(scopeC) { gate.await() })
                cDone.countDown()
            }
            val waitC = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (System.nanoTime() < waitC && cThread.state != Thread.State.TIMED_WAITING) Thread.yield()

            // Drain Main: (1) prompt1Error runs -> promotes C & queues drainOnMain -> (2) delayed cancel for prompt #1 runs
            // -> (3) drainOnMain launches prompt #2. Even if drainOnMain runs BEFORE delayed cancel (ordering #2 below!),
            // delayed cancel sees active !== req1 and MUST NEVER cancel prompt #2!
            // Run prompt1Error, then explicitly launch prompt #2 BEFORE running the delayed cancel runnable!
            val firstTask = mainQueue.poll()!! // prompt1Error
            val delayedCancel = mainQueue.poll()!! // cancel runnable posted by scopeB.cancel()
            firstTask() // promotes C -> enqueues drainOnMain
            while (true) { (mainQueue.poll() ?: break).invoke() } // launches prompt #2 (nativeShown == 2)!
            assertEquals("prompt #2 must now own the shared BiometricFragment", 2, nativeShown.get())
            // NOW run prompt #1's delayed cancel runnable on Main -> MUST be a no-op because active === req2!
            delayedCancel()
            assertTrue("delayed cancel from prompt #1 must NEVER cancel replacement prompt #2: $fragmentCancelledByPrompt",
                fragmentCancelledByPrompt.none { it == 2 })

            // Confirm prompt #2 -> C succeeds!
            activeFragmentCallbacks.get()!!.first.invoke()
            assertTrue(cDone.await(3, TimeUnit.SECONDS))
            assertTrue(cRes.get())
            assertTrue(gate.fresh())
        }

        // (f) Native success arriving while an EARLIER DialScope.cancel() abort callback is held:
        //     `scope.isCancelled` is already true before PresenceGate's own abort callback runs, so `finish()`
        //     checking `hasLiveWaiter()` MUST NOT refresh `gate.fresh()`!
        run {
            val gate = PresenceGate(waitMs = 30_000)
            val earlierAbortEntered = CountDownLatch(1)
            val releaseEarlierAbort = CountDownLatch(1)
            val lastSuccess = java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>()
            val promptReady = CountDownLatch(1)
            val promptOwner = PresenceGate.NativePromptOwner(
                canShowNow = { true },
                postMain = { it() },
                showNative = { onSuccess, _ ->
                    lastSuccess.set(onSuccess)
                    promptReady.countDown()
                    PresenceGate.CancelHandle { }
                },
            )
            gate.bindAsker(promptOwner) { isLive, done -> promptOwner.launch(isLive, done) }
            val scopeB = HostConnection.DialScope()
            // Register an earlier abort callback BEFORE PresenceGate.await() registers its own release callback
            scopeB.register {
                earlierAbortEntered.countDown()
                releaseEarlierAbort.await(10, TimeUnit.SECONDS)
            }
            val bDone = CountDownLatch(1)
            val bRes = AtomicBoolean(true)
            thread(isDaemon = true) {
                bRes.set(HostConnection.withDialScope(scopeB) { gate.await() })
                bDone.countDown()
            }
            assertTrue(promptReady.await(5, TimeUnit.SECONDS))

            // Start scopeB.cancel() -> flips scopeB.isCancelled = true and blocks inside the earlier abort callback!
            val cancelThread = thread(isDaemon = true) { scopeB.cancel() }
            assertTrue("earlier abort callback must be held", earlierAbortEntered.await(5, TimeUnit.SECONDS))

            // Deliver native success WHILE the earlier abort callback is still held (before PresenceGate's callback runs)!
            lastSuccess.get()!!.invoke()
            assertFalse("success arriving during earlier DialScope.cancel() callback must NEVER refresh grant", gate.fresh())

            releaseEarlierAbort.countDown()
            cancelThread.join(3_000)
            assertTrue(bDone.await(3, TimeUnit.SECONDS))
            assertFalse(bRes.get())
            assertFalse("grant must remain unrefreshed after cancel finishes", gate.fresh())
        }

        // (g) Queued native launch draining on Main while an EARLIER DialScope.cancel() abort callback is held:
        //     `isLive()` checks `hasLiveWaiter()` so Main MUST NOT launch any PIN UI over the terminal!
        run {
            val gate = PresenceGate(waitMs = 30_000)
            val mainQueue = java.util.concurrent.ConcurrentLinkedQueue<() -> Unit>()
            val earlierAbortEntered = CountDownLatch(1)
            val releaseEarlierAbort = CountDownLatch(1)
            val nativeShown = AtomicInteger(0)
            val promptOwner = PresenceGate.NativePromptOwner(
                canShowNow = { true },
                postMain = { mainQueue += it },
                showNative = { _, _ ->
                    nativeShown.incrementAndGet()
                    PresenceGate.CancelHandle { }
                },
            )
            gate.bindAsker(promptOwner) { isLive, done -> promptOwner.launch(isLive, done) }
            val scopeB = HostConnection.DialScope()
            scopeB.register {
                earlierAbortEntered.countDown()
                releaseEarlierAbort.await(10, TimeUnit.SECONDS)
            }
            val bDone = CountDownLatch(1)
            val bRes = AtomicBoolean(true)
            thread(isDaemon = true) {
                bRes.set(HostConnection.withDialScope(scopeB) { gate.await() })
                bDone.countDown()
            }
            val waitQ = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (mainQueue.isEmpty() && System.nanoTime() < waitQ) Thread.yield()
            assertEquals("launch should be queued on Main", 1, mainQueue.size)

            // Start scopeB.cancel() -> flips scopeB.isCancelled = true and holds inside earlier abort callback!
            val cancelThread = thread(isDaemon = true) { scopeB.cancel() }
            assertTrue("earlier abort callback must be held", earlierAbortEntered.await(5, TimeUnit.SECONDS))

            // Drain Main while earlier abort callback is STILL HELD -> `isLive()` sees `!hasLiveWaiter()` -> ZERO native prompt!
            while (true) { (mainQueue.poll() ?: break).invoke() }
            assertEquals("queued PIN prompt must NOT launch when sole scope is already cancelled", 0, nativeShown.get())

            releaseEarlierAbort.countDown()
            cancelThread.join(3_000)
            assertTrue(bDone.await(3, TimeUnit.SECONDS))
            assertFalse(bRes.get())
            assertEquals(0, nativeShown.get())
        }
    }

    @Test fun stalledDnsIgnoringInterruptExitsCallerOnCancelAndDeadlineWithZeroTcpDials() {
        // (a) DialScope cancellation wakes caller even when resolver ignores Thread.interrupt()
        run {
            val dnsEntered = CountDownLatch(1)
            val releaseDns = CountDownLatch(1)
            val connects = AtomicInteger(0)
            val scope = HostConnection.DialScope()
            val err = java.util.concurrent.atomic.AtomicReference<Throwable?>()
            val caller = thread(isDaemon = true) {
                try {
                    HostConnection.openTransportSocket(
                        host = "dns-uninterruptible.example.test",
                        port = 22,
                        timeoutMs = 10_000,
                        resolve = {
                            dnsEntered.countDown()
                            // Swallow InterruptedException to simulate uninterruptible native getaddrinfo()
                            while (releaseDns.count > 0) {
                                try { releaseDns.await(10, TimeUnit.SECONDS) } catch (_: InterruptedException) {}
                            }
                            arrayOf(InetAddress.getByName("127.0.0.1"))
                        },
                        connectSocket = { _, _, _ -> connects.incrementAndGet() },
                        dialScope = scope,
                    )
                } catch (t: Throwable) {
                    err.set(t)
                }
            }
            assertTrue(dnsEntered.await(3, TimeUnit.SECONDS))
            scope.cancel()
            caller.join(2_000)
            assertFalse("caller must exit BEFORE uninterruptible DNS releases", caller.isAlive)
            assertTrue("expected InterruptedIOException, got ${err.get()}", err.get() is java.io.InterruptedIOException)
            releaseDns.countDown()
            assertEquals("zero TCP dials may start after late DNS resolves", 0, connects.get())
        }

        // (b) Deadline expiry wakes caller even when resolver ignores Thread.interrupt()
        run {
            val dnsEntered = CountDownLatch(1)
            val releaseDns = CountDownLatch(1)
            val connects = AtomicInteger(0)
            val err = java.util.concurrent.atomic.AtomicReference<Throwable?>()
            val caller = thread(isDaemon = true) {
                try {
                    HostConnection.openTransportSocket(
                        host = "dns-deadline.example.test",
                        port = 22,
                        timeoutMs = 120,
                        resolve = {
                            dnsEntered.countDown()
                            while (releaseDns.count > 0) {
                                try { releaseDns.await(10, TimeUnit.SECONDS) } catch (_: InterruptedException) {}
                            }
                            arrayOf(InetAddress.getByName("127.0.0.1"))
                        },
                        connectSocket = { _, _, _ -> connects.incrementAndGet() },
                    )
                } catch (t: Throwable) {
                    err.set(t)
                }
            }
            assertTrue(dnsEntered.await(3, TimeUnit.SECONDS))
            caller.join(2_000)
            assertFalse("caller must exit at deadline BEFORE uninterruptible DNS releases", caller.isAlive)
            assertTrue("expected SocketTimeoutException, got ${err.get()}", err.get() is java.net.SocketTimeoutException)
            releaseDns.countDown()
            assertEquals("zero TCP dials may start after timed-out DNS resolves", 0, connects.get())
        }
    }

    @Test fun gracefulClosePreservesQueuedAskResolveOrderBeforeLeadReport() {
        val writeBlocked = CountDownLatch(1)
        val releaseWrite = CountDownLatch(1)
        val s = PresentStream(
            connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), signerAuth(presenceKey)) },
            session = "S",
            pane = pane,
            backoffMs = { 50 },
            gracefulCloseMs = 3_000,
        )
        try {
            s.start()
            runBlocking { withTimeout(5_000) { s.link.first { it == PresentStream.Link.LIVE } } }
            s.setLeading(true)
            mac.awaitPresent { it.contains("lead.report") && it.contains(pane) }
            mac.presentOut!!("""{"gen":7,"kind":"ask.request","rev":2,"ask":{"id":"Q1","owner":7,"offer":3,"title":"Go?","buttons":[{"id":"yes","label":"Yes"}],"pane":"$pane"}}""")
            val ask = runBlocking { withTimeout(5_000) { s.ask.first { it?.id == "Q1" }!! } }
            mac.presentReceived.clear()

            // Hold the first write briefly while both `answer()` and `close()` enqueue onto the same writer
            val holdOnce = AtomicBoolean(true)
            s.onWriteEnter = {
                if (holdOnce.compareAndSet(true, false)) {
                    writeBlocked.countDown()
                    releaseWrite.await(5, TimeUnit.SECONDS)
                }
            }
            s.answer(ask, AskForm.Answer(button = "yes"))
            assertTrue("answer should enter writer", writeBlocked.await(5, TimeUnit.SECONDS))
            s.close()
            releaseWrite.countDown()

            val frames = mutableListOf<String>()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < deadline && frames.none { it.contains("lead.report") && it.contains("[]") }) {
                mac.presentReceived.poll(100, TimeUnit.MILLISECONDS)?.let { frames += it }
            }
            val resolveIdx = frames.indexOfFirst { it.contains("ask.resolve") && it.contains("Q1") }
            val leadOffIdx = frames.indexOfFirst { it.contains("lead.report") && it.contains("[]") }
            assertTrue("ask.resolve must be delivered before close completes: $frames", resolveIdx >= 0)
            assertTrue("graceful lead.report([]) must be delivered: $frames", leadOffIdx >= 0)
            assertTrue("ask.resolve ($resolveIdx) must strictly precede graceful lead.report([]) ($leadOffIdx): $frames", resolveIdx < leadOffIdx)
            assertTrue("answered ask must never emit ask.rejected: $frames", frames.none { it.contains("ask.rejected") })
        } finally {
            releaseWrite.countDown()
            s.close()
        }
    }
}
