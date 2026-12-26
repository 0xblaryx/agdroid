package dev.agdroid.ui

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.agdroid.R
import dev.agdroid.core.Remote
import dev.agdroid.hosts.Host
import dev.agdroid.hosts.HostRegistry
import dev.agdroid.hosts.PairingChannel
import dev.agdroid.hosts.PairingConnection
import dev.agdroid.hosts.PairingTransport
import dev.agdroid.hosts.PhoneKey
import dev.agdroid.ssh.HostConnection
import dev.agdroid.ssh.PresenceNeeded
import dev.agdroid.ssh.ecKeyPair
import dev.agdroid.ssh.ecOpenSsh
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.URLEncoder
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Экран добавления хоста: 40sp цифры подтверждения, контекстные Retry / Scan Again, отмена Back и имя после сопряжения. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class AddHostScreenTest {
    @get:Rule val rule = createComposeRule()
    private val ctx = ApplicationProvider.getApplicationContext<Context>()

    private val hostPubBlob = ByteArray(65) { (it + 7).toByte() }
    private val hostKeyLine = "ecdsa-sha2-nistp256 " + Base64.getEncoder().encodeToString(hostPubBlob)
    private val hostFp = Remote.fingerprint(hostPubBlob)
    private val phoneKp = ecKeyPair()

    private class MemoryStore : HostRegistry {
        private val list = mutableListOf<Host>()
        override fun all(): List<Host> = synchronized(list) { list.toList() }
        override fun save(host: Host) = save(host, true)
        override fun save(host: Host, notify: Boolean) {
            synchronized(list) {
                val at = list.indexOfFirst { it.address.equals(host.address, true) && it.port == host.port && it.user == host.user }
                if (at < 0) list += host else list[at] = host
            }
        }
        override fun remove(host: Host) { synchronized(list) { list -= host } }
    }

    private class PipeChannel(
        private val onStdinClosed: (PipeChannel) -> Unit,
    ) : PairingChannel {
        private val out = PipedOutputStream()
        override val stdout: InputStream = PipedInputStream(out, 32 * 1024)
        override val stderr: InputStream = ByteArrayInputStream(ByteArray(0))
        private val exitLatch = CountDownLatch(1)
        @Volatile private var exitCode: Int? = null
        override val stdin: OutputStream = object : ByteArrayOutputStream() {
            override fun close() { onStdinClosed(this@PipeChannel) }
        }
        fun writeLine(line: String) = runCatching { out.write((line + "\n").toByteArray()); out.flush() }
        fun finish(code: Int?) { exitCode = code; runCatching { out.close() }; exitLatch.countDown() }
        override fun awaitExitStatus(timeoutMs: Long): Int? {
            exitLatch.await(timeoutMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            return exitCode
        }
        override fun close() { runCatching { out.close() }; exitLatch.countDown() }
    }

    private fun codeUrl(confirm: Boolean = true): String {
        val seed = ByteArray(32) { (it + 1).toByte() }
        fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
        val cFlag = if (confirm) "&c=1" else ""
        return "agterm://host?h=mac.example.ts.net&p=2222&u=me&fp=${enc(hostFp)}&k=${enc(Base64.getEncoder().encodeToString(seed))}$cFlag"
    }

    private fun testKey(unlock: () -> Unit = {}) = object : PhoneKey {
        override fun unlock() = unlock()
        override fun publicLine(comment: String) = ecOpenSsh(phoneKp) + " " + comment
        override fun auth() = HostConnection.Auth.Key(phoneKp)
    }

    private fun submit(url: String) {
        rule.onNode(hasSetTextAction() and hasText(ctx.getString(R.string.add_code_field))).performTextInput(url)
        rule.onNodeWithTag("add-by-text").performClick()
    }

    private fun waitTag(tag: String) = rule.waitUntil(5_000) {
        runCatching { rule.onNodeWithTag(tag).fetchSemanticsNode(); true }.getOrDefault(false)
    }

    @Test fun confirmationShowsDigitsAndPostPairRenamesHost() {
        val store = MemoryStore()
        val finishConfirm = CountDownLatch(1)
        val doneHost = AtomicReference<Host>()
        val transport = PairingTransport { _, _, _, _, _ ->
            object : PairingConnection {
                override val hostKey = hostKeyLine
                override fun open(command: String) = PipeChannel { ch ->
                    if (command.contains("phone redeem")) {
                        Thread {
                            ch.writeLine("""{"confirm":"bad"}""")
                            ch.writeLine("""{"confirm":"482910","expires":1}""")
                            ch.writeLine("""{"confirm":"000000","expires":1}""")
                            finishConfirm.await(5, TimeUnit.SECONDS)
                            ch.writeLine("""{"added":true,"phone":{"id":"id-1","name":"Phone","paired":"2026-12-26"}}""")
                            ch.finish(0)
                        }.start()
                    } else {
                        ch.writeLine("""{"ok":true,"result":{"macCatalog":{"live":true}}}""")
                        ch.finish(0)
                    }
                }
                override fun close() {}
            }
        }

        rule.setContent {
            AgTheme {
                AddHostScreen(
                    store = store,
                    initialPhoneName = "Phone",
                    onSavePhoneName = {},
                    onBack = {},
                    onDone = { doneHost.set(it) },
                    key = testKey(),
                    transport = transport,
                )
            }
        }

        submit(codeUrl(confirm = true))
        waitTag("pairing-digits")
        rule.onNodeWithTag("pairing-digits").assertIsDisplayed().assertTextEquals("482 910")

        finishConfirm.countDown()
        waitTag("pairing-host-name")
        rule.onNodeWithTag("pairing-host-name").performTextClearance()
        rule.onNodeWithTag("pairing-host-name").performTextInput("Work Mac")
        rule.onNodeWithTag("pairing-done").performClick()
        rule.waitForIdle()

        assertEquals("Work Mac", doneHost.get()?.name)
        assertEquals(1, store.all().size)
        assertEquals("Work Mac", store.all().single().name)
    }

    @Test fun declinedOffersScanAgainOnlyWhilePresenceNeededOffersRetry() {
        val store = MemoryStore()
        var allowUnlock = false
        val transport = PairingTransport { _, _, _, _, _ ->
            object : PairingConnection {
                override val hostKey = hostKeyLine
                override fun open(command: String) = PipeChannel { ch ->
                    ch.writeLine("""{"confirm":"123456","expires":1}""")
                    ch.writeLine("""{"added":false,"confirmed":false}""")
                    ch.finish(1)
                }
                override fun close() {}
            }
        }

        rule.setContent {
            AgTheme {
                AddHostScreen(
                    store = store,
                    initialPhoneName = "Phone",
                    onSavePhoneName = {},
                    onBack = {},
                    onDone = {},
                    key = testKey { if (!allowUnlock) throw PresenceNeeded() },
                    transport = transport,
                )
            }
        }

        // PresenceNeeded -> показывает и Retry, и Scan Again
        submit(codeUrl(confirm = true))
        waitTag("pairing-retry")
        rule.onNodeWithTag("pairing-retry").assertIsDisplayed()
        rule.onNodeWithTag("pairing-scan-again").assertIsDisplayed()

        // Разрешаем подпись, Retry -> хост отклоняет (confirmed:false) -> только Scan Again, без Retry
        allowUnlock = true
        rule.onNodeWithTag("pairing-retry").performClick()
        rule.waitUntil(5_000) {
            runCatching { rule.onNodeWithTag("pairing-retry").fetchSemanticsNode(); false }.getOrDefault(true) &&
                runCatching { rule.onNodeWithTag("pairing-scan-again").fetchSemanticsNode(); true }.getOrDefault(false)
        }
        rule.onNodeWithTag("pairing-retry").assertDoesNotExist()
        rule.onNodeWithTag("pairing-scan-again").assertIsDisplayed()
    }

    @Test fun backDuringConfirmationCancelsAndIgnoresLateCompletion() {
        val store = MemoryStore()
        val release = CountDownLatch(1)
        val doneCount = AtomicInteger()
        val shown = mutableStateOf(true)
        val transport = PairingTransport { _, _, _, _, _ ->
            object : PairingConnection {
                override val hostKey = hostKeyLine
                override fun open(command: String) = PipeChannel { ch ->
                    if (command.contains("phone redeem")) {
                        Thread {
                            ch.writeLine("""{"confirm":"654321","expires":1}""")
                            release.await(5, TimeUnit.SECONDS)
                            ch.writeLine("""{"added":true,"phone":{"id":"late","name":"Phone","paired":"2026-12-26"}}""")
                            ch.finish(0)
                        }.start()
                    } else {
                        ch.writeLine("""{"ok":true,"result":{"macCatalog":{"live":true}}}""")
                        ch.finish(0)
                    }
                }
                override fun close() {}
            }
        }

        rule.setContent {
            AgTheme {
                if (shown.value) {
                    AddHostScreen(
                        store = store,
                        initialPhoneName = "Phone",
                        onSavePhoneName = {},
                        onBack = { shown.value = false },
                        onDone = { doneCount.incrementAndGet() },
                        key = testKey(),
                        transport = transport,
                    )
                }
            }
        }

        submit(codeUrl(confirm = true))
        waitTag("pairing-digits")
        rule.onNodeWithContentDescription(ctx.getString(R.string.back)).performClick()
        rule.waitForIdle()

        release.countDown()
        Thread.sleep(200)
        assertTrue(store.all().isEmpty())
        assertEquals(0, doneCount.get())
    }

    @Test fun immediateOnStopDuringDelayedVersionProbeSuspendsEvenBeforeRecomposition() {
        val store = MemoryStore()
        val probeStarted = CountDownLatch(1)
        val releaseProbe = CountDownLatch(1)
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
            override val lifecycle: Lifecycle get() = registry
        }
        val transport = PairingTransport { _, _, _, _, _ ->
            object : PairingConnection {
                override val hostKey = hostKeyLine
                override fun open(command: String) = PipeChannel { ch ->
                    if (command.contains("phone redeem")) {
                        ch.writeLine("""{"added":true,"phone":{"id":"fast-stop","name":"Phone","paired":"2026-12-26"}}""")
                        ch.finish(0)
                    } else {
                        probeStarted.countDown()
                        Thread {
                            releaseProbe.await(5, TimeUnit.SECONDS)
                            ch.writeLine("""{"ok":true,"result":{"macCatalog":{"live":true}}}""")
                            ch.finish(0)
                        }.start()
                    }
                }
                override fun close() {}
            }
        }

        rule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                AgTheme {
                    AddHostScreen(
                        store = store,
                        initialPhoneName = "Phone",
                        onSavePhoneName = {},
                        onBack = {},
                        onDone = {},
                        key = testKey(),
                        transport = transport,
                    )
                }
            }
        }

        submit(codeUrl(confirm = false))
        assertTrue(probeStarted.await(5, TimeUnit.SECONDS))
        // ON_STOP сразу после старта (без ожидания рекомпозиции) должен приостановить probe и оставить kind="unknown"
        rule.runOnUiThread { owner.registry.currentState = Lifecycle.State.CREATED }
        rule.runOnUiThread { owner.registry.currentState = Lifecycle.State.RESUMED }
        waitTag("pairing-done")
        releaseProbe.countDown()
        Thread.sleep(150)

        assertEquals(1, store.all().size)
        assertEquals("unknown", store.all().single().kind)
    }

    @Test fun heldQrCallbackAfterBackPerformsZeroDialsAndZeroKeyPreparations() {
        val store = MemoryStore()
        val dials = AtomicInteger()
        val prepares = AtomicInteger()
        val heldScan = AtomicReference<(String) -> Unit>()
        val shown = mutableStateOf(true)
        val key = object : PhoneKey {
            override fun prepare(fresh: Boolean) { prepares.incrementAndGet() }
            override fun publicLine(comment: String) = ecOpenSsh(phoneKp) + " " + comment
            override fun auth() = HostConnection.Auth.Key(phoneKp)
        }
        val transport = PairingTransport { _, _, _, _, _ ->
            dials.incrementAndGet()
            error("unexpected dial after Back")
        }

        rule.setContent {
            AgTheme {
                if (shown.value) {
                    AddHostScreen(
                        store = store,
                        initialPhoneName = "Phone",
                        onSavePhoneName = {},
                        onBack = { shown.value = false },
                        onDone = {},
                        key = key,
                        transport = transport,
                        scanner = { onCode, _ -> heldScan.set(onCode) },
                    )
                }
            }
        }

        rule.onNodeWithTag("add-scan").performClick()
        rule.waitForIdle()
        assertTrue(heldScan.get() != null)
        // выходим по Back, после чего приходит запоздавший callback сканера
        rule.onNodeWithContentDescription(ctx.getString(R.string.back)).performClick()
        rule.waitForIdle()
        rule.runOnUiThread { heldScan.get()(codeUrl(confirm = false)) }
        rule.waitForIdle()

        assertEquals(0, dials.get())
        assertEquals(0, prepares.get())
        assertTrue(store.all().isEmpty())
    }

    @Test fun duplicateSubmissionsInSameFrameCreateOneTransactionAndOnePreparedKey() {
        val store = MemoryStore()
        val prepares = AtomicInteger()
        val redeems = AtomicInteger()
        val heldScan = AtomicReference<(String) -> Unit>()
        val finishConfirm = CountDownLatch(1)
        val key = object : PhoneKey {
            override fun prepare(fresh: Boolean) { prepares.incrementAndGet() }
            override fun publicLine(comment: String) = ecOpenSsh(phoneKp) + " " + comment
            override fun auth() = HostConnection.Auth.Key(phoneKp)
        }
        val transport = PairingTransport { _, _, _, _, _ ->
            object : PairingConnection {
                override val hostKey = hostKeyLine
                override fun open(command: String) = PipeChannel { ch ->
                    if (command.contains("phone redeem")) {
                        redeems.incrementAndGet()
                        Thread {
                            ch.writeLine("""{"confirm":"222333","expires":1}""")
                            finishConfirm.await(5, TimeUnit.SECONDS)
                            ch.writeLine("""{"added":true,"phone":{"id":"once","name":"Phone","paired":"2026-12-26"}}""")
                            ch.finish(0)
                        }.start()
                    } else {
                        ch.writeLine("""{"ok":true,"result":{"macCatalog":{"live":true}}}""")
                        ch.finish(0)
                    }
                }
                override fun close() {}
            }
        }

        rule.setContent {
            AgTheme {
                AddHostScreen(
                    store = store,
                    initialPhoneName = "Phone",
                    onSavePhoneName = {},
                    onBack = {},
                    onDone = {},
                    key = key,
                    transport = transport,
                    scanner = { onCode, _ -> heldScan.set(onCode) },
                )
            }
        }

        rule.onNodeWithTag("add-scan").performClick()
        rule.waitForIdle()
        // две отправки в одном кадре до рекомпозиции -> ровно одна транзакция и одна подготовка ключа
        val url = codeUrl(confirm = true)
        rule.runOnUiThread {
            val cb = heldScan.get()
            cb(url)
            cb(url)
        }
        waitTag("pairing-digits")
        finishConfirm.countDown()
        waitTag("pairing-done")

        assertEquals(1, prepares.get())
        assertEquals(1, redeems.get())
        assertEquals(1, store.all().size)
    }

    @Test fun resumesOnResumeNotOnStartAndDoneOnRemovedHostGoesBack() {
        val store = MemoryStore()
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
            override val lifecycle: Lifecycle get() = registry
        }
        val redeemCount = AtomicInteger()
        val transport = PairingTransport { _, _, _, _, _ ->
            object : PairingConnection {
                override val hostKey = hostKeyLine
                override fun open(command: String) = PipeChannel { ch ->
                    if (command.contains("phone redeem")) {
                        if (redeemCount.incrementAndGet() == 1) {
                            ch.writeLine("""{"confirm":"101010","expires":1}""")
                        } else {
                            Thread {
                                ch.writeLine("""{"confirm":"202020","expires":1}""")
                                ch.writeLine("""{"added":true,"phone":{"id":"r1","name":"Phone","paired":"2026-12-26"}}""")
                                ch.finish(0)
                            }.start()
                        }
                    } else {
                        ch.writeLine("""{"ok":true,"result":{"macCatalog":{"live":true}}}""")
                        ch.finish(0)
                    }
                }
                override fun close() {}
            }
        }
        val backCount = AtomicInteger()
        val doneCount = AtomicInteger()

        rule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                AgTheme {
                    AddHostScreen(
                        store = store,
                        initialPhoneName = "Phone",
                        onSavePhoneName = {},
                        onBack = { backCount.incrementAndGet() },
                        onDone = { doneCount.incrementAndGet() },
                        key = testKey(),
                        transport = transport,
                    )
                }
            }
        }

        submit(codeUrl(confirm = true))
        waitTag("pairing-digits")
        // ON_STOP -> ON_START (без ON_RESUME): попытка ещё НЕ возобновляется
        rule.runOnUiThread { owner.registry.currentState = Lifecycle.State.CREATED }
        rule.runOnUiThread { owner.registry.currentState = Lifecycle.State.STARTED }
        Thread.sleep(150)
        assertEquals(1, redeemCount.get())

        // ON_RESUME -> возобновляется и доходит до Paired
        rule.runOnUiThread { owner.registry.currentState = Lifecycle.State.RESUMED }
        waitTag("pairing-done")
        assertEquals(2, redeemCount.get())

        // удаляем хост из хранилища до нажатия Done -> навигация уходит в onBack, а не в onDone
        store.remove(store.all().single())
        rule.onNodeWithTag("pairing-done").performClick()
        rule.waitForIdle()
        assertEquals(0, doneCount.get())
        assertEquals(1, backCount.get())
    }

    @Test fun scannerCloseRejectsStaleDeliveryAndImmediateReopenWhileFrameFrozen() {
        val store = MemoryStore()
        val dials = AtomicInteger()
        val prepares = AtomicInteger()
        val scanCallbacks = java.util.concurrent.CopyOnWriteArrayList<(String) -> Unit>()
        val closeCallbacks = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()
        val key = object : PhoneKey {
            override fun prepare(fresh: Boolean) { prepares.incrementAndGet() }
            override fun publicLine(comment: String) = ecOpenSsh(phoneKp) + " " + comment
            override fun auth() = HostConnection.Auth.Key(phoneKp)
        }
        val transport = PairingTransport { _, _, _, _, _ ->
            dials.incrementAndGet()
            object : PairingConnection {
                override val hostKey = hostKeyLine
                override fun open(command: String) = PipeChannel { ch ->
                    if (command.contains("phone redeem")) {
                        ch.writeLine("""{"added":true,"phone":{"id":"reopened","name":"Phone","paired":"2026-12-26"}}""")
                        ch.finish(0)
                    } else {
                        ch.writeLine("""{"ok":true,"result":{"macCatalog":{"live":true}}}""")
                        ch.finish(0)
                    }
                }
                override fun close() {}
            }
        }

        rule.setContent {
            AgTheme {
                AddHostScreen(
                    store = store,
                    initialPhoneName = "Phone",
                    onSavePhoneName = {},
                    onBack = {},
                    onDone = {},
                    key = key,
                    transport = transport,
                    scanner = { onCode, onClose ->
                        scanCallbacks += onCode
                        closeCallbacks += onClose
                    },
                )
            }
        }

        rule.onNodeWithTag("add-scan").performClick()
        rule.waitForIdle()
        assertEquals(1, scanCallbacks.size)
        val firstScan = scanCallbacks[0]
        val firstClose = closeCallbacks[0]

        // замораживаем кадр Compose, закрываем сканер и доставляем запоздавший результат первого открытия
        rule.mainClock.autoAdvance = false
        rule.runOnUiThread {
            firstClose()
            firstScan(codeUrl(confirm = false))
        }
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
        assertEquals(0, prepares.get())
        assertEquals(0, dials.get())

        // немедленное повторное открытие: старый callback всё ещё отвергается, а новый работает
        rule.onNodeWithTag("add-scan").performClick()
        rule.waitForIdle()
        assertTrue(scanCallbacks.size >= 2)
        val secondScan = scanCallbacks.last()
        rule.runOnUiThread { firstScan(codeUrl(confirm = false)) }
        rule.waitForIdle()
        assertEquals(0, prepares.get())
        assertEquals(0, dials.get())

        rule.runOnUiThread { secondScan(codeUrl(confirm = false)) }
        waitTag("pairing-done")
        assertEquals(1, prepares.get())
        assertEquals(1, store.all().size)
    }

    @Test fun heldScanAcrossOnStopWithFreshGrantPerformsZeroPreparesAndZeroDials() {
        val store = MemoryStore()
        val dials = AtomicInteger()
        val prepares = AtomicInteger()
        val heldScan = AtomicReference<(String) -> Unit>()
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
            override val lifecycle: Lifecycle get() = registry
        }
        // имитируем свежий 5-минутный грант, который всё равно не должен пропустить запуск после ON_STOP
        val gate = dev.agdroid.ssh.PresenceGate()
        gate.asker = { done -> done(true); true }
        assertTrue(gate.await())
        assertTrue(gate.fresh())
        gate.asker = null // после onPause/onStop foreground-окна нет

        val key = object : PhoneKey {
            override fun prepare(fresh: Boolean) { prepares.incrementAndGet() }
            override fun unlock() {
                if (gate.asker == null) throw PresenceNeeded()
            }
            override fun publicLine(comment: String) = ecOpenSsh(phoneKp) + " " + comment
            override fun auth() = HostConnection.Auth.Key(phoneKp)
        }
        val transport = PairingTransport { _, _, _, _, _ ->
            dials.incrementAndGet()
            error("unexpected dial while stopped")
        }

        rule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                AgTheme {
                    AddHostScreen(
                        store = store,
                        initialPhoneName = "Phone",
                        onSavePhoneName = {},
                        onBack = {},
                        onDone = {},
                        key = key,
                        transport = transport,
                        scanner = { onCode, _ -> heldScan.set(onCode) },
                    )
                }
            }
        }

        rule.onNodeWithTag("add-scan").performClick()
        rule.waitForIdle()
        assertTrue(heldScan.get() != null)

        // уходим в фон (ON_STOP) при свежем гранте, затем прилетает отложенный скан -> 0 prepare и 0 dial
        rule.runOnUiThread { owner.registry.currentState = Lifecycle.State.CREATED }
        rule.waitForIdle()
        rule.runOnUiThread { heldScan.get()(codeUrl(confirm = false)) }
        rule.waitForIdle()

        assertEquals(0, prepares.get())
        assertEquals(0, dials.get())
        assertTrue(store.all().isEmpty())
    }

    @Test fun preStopScannerResultAndStaleCloseAreIgnoredAfterFullStopResumeWhileFreshScanWorks() {
        val store = MemoryStore()
        val dials = AtomicInteger()
        val prepares = AtomicInteger()
        val scanCallbacks = java.util.concurrent.CopyOnWriteArrayList<(String) -> Unit>()
        val closeCallbacks = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
            override val lifecycle: Lifecycle get() = registry
        }
        val key = object : PhoneKey {
            override fun prepare(fresh: Boolean) { prepares.incrementAndGet() }
            override fun publicLine(comment: String) = ecOpenSsh(phoneKp) + " " + comment
            override fun auth() = HostConnection.Auth.Key(phoneKp)
        }
        val transport = PairingTransport { _, _, _, _, _ ->
            dials.incrementAndGet()
            object : PairingConnection {
                override val hostKey = hostKeyLine
                override fun open(command: String) = PipeChannel { ch ->
                    if (command.contains("phone redeem")) {
                        ch.writeLine("""{"added":true,"phone":{"id":"fresh-scan","name":"Phone","paired":"2026-12-26"}}""")
                        ch.finish(0)
                    } else {
                        ch.writeLine("""{"ok":true,"result":{"macCatalog":{"live":true}}}""")
                        ch.finish(0)
                    }
                }
                override fun close() {}
            }
        }

        rule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                AgTheme {
                    AddHostScreen(
                        store = store,
                        initialPhoneName = "Phone",
                        onSavePhoneName = {},
                        onBack = {},
                        onDone = {},
                        key = key,
                        transport = transport,
                        scanner = { onCode, onClose ->
                            scanCallbacks += onCode
                            closeCallbacks += onClose
                        },
                    )
                }
            }
        }

        // открываем сканер (opening #1)
        rule.onNodeWithTag("add-scan").performClick()
        rule.waitForIdle()
        assertEquals(1, scanCallbacks.size)
        val preStopScan = scanCallbacks[0]
        val preStopClose = closeCallbacks[0]

        // полный цикл ON_STOP -> ON_RESUME: opening #1 инвалидируется, сканер перевзводится на opening #2
        rule.runOnUiThread { owner.registry.currentState = Lifecycle.State.CREATED }
        rule.waitForIdle()
        rule.runOnUiThread { owner.registry.currentState = Lifecycle.State.RESUMED }
        rule.waitForIdle()
        assertTrue("сканер должен перевзвестись новым открытием после ON_RESUME", scanCallbacks.size >= 2)
        val freshScan = scanCallbacks.last()

        // старый onClose от opening #1 не закрывает новое opening #2, а пред-стоповый скан игнорируется
        rule.runOnUiThread {
            preStopClose()
            preStopScan(codeUrl(confirm = false))
        }
        rule.waitForIdle()
        assertEquals(0, prepares.get())
        assertEquals(0, dials.get())
        assertTrue(store.all().isEmpty())

        // свежий скан от opening #2 работает нормально
        rule.runOnUiThread { freshScan(codeUrl(confirm = false)) }
        waitTag("pairing-done")
        assertEquals(1, prepares.get())
        assertEquals(1, store.all().size)
    }

    @Test fun twoRealHostStoreInstancesSerializeCommitAgainstRenameAndRemoval() {
        val prefsName = "hosts-concurrent-test-" + java.util.UUID.randomUUID().toString().take(8)
        try {
            val storeA = dev.agdroid.hosts.HostStore(ctx, prefsName, onSync = {})
            val storeB = dev.agdroid.hosts.HostStore(ctx, prefsName, onSync = {})
            val legacy = Host("Legacy Mac", "198.51.100.10", 22, "me", hostKeyLine, "mac", presence = false)
            storeA.save(legacy, notify = false)

            // удерживаем storeA внутри commitPaired, пока storeB пытается переименовать тот же файл настроек
            val inCommit = CountDownLatch(1)
            val releaseCommit = CountDownLatch(1)
            val commitDone = CountDownLatch(1)
            Thread {
                storeA.commitPaired("198.51.100.10", 22, "me", notify = false) { existing ->
                    inCommit.countDown()
                    releaseCommit.await(5, TimeUnit.SECONDS)
                    Host(
                        name = existing?.name ?: "auto",
                        address = "198.51.100.10",
                        port = 22,
                        user = "me",
                        hostKey = hostKeyLine,
                        kind = "unknown",
                        phoneId = "upgraded-id",
                        presence = true,
                    )
                }
                commitDone.countDown()
            }.start()
            assertTrue(inCommit.await(5, TimeUnit.SECONDS))

            val renameDone = CountDownLatch(1)
            Thread {
                storeB.rename("198.51.100.10", 22, "me", "Renamed By B")
                renameDone.countDown()
            }.start()
            // пока storeA держит общую блокировку prefsName, storeB ещё не завершил rename
            assertTrue(!renameDone.await(80, TimeUnit.MILLISECONDS))
            releaseCommit.countDown()
            assertTrue(commitDone.await(5, TimeUnit.SECONDS))
            assertTrue(renameDone.await(5, TimeUnit.SECONDS))

            val saved = storeA.all().single()
            assertEquals("Renamed By B", saved.name)
            assertTrue("storeB.rename не должен затереть presence после commitPaired", saved.presence)
            assertEquals("upgraded-id", saved.phoneId)

            // и удаление из storeB после commitPaired не откатывается
            val inCommit2 = CountDownLatch(1)
            val releaseCommit2 = CountDownLatch(1)
            val commitDone2 = CountDownLatch(1)
            storeA.save(legacy.copy(port = 2223), notify = false)
            Thread {
                storeA.commitPaired("198.51.100.10", 2223, "me", notify = false) { existing ->
                    inCommit2.countDown()
                    releaseCommit2.await(5, TimeUnit.SECONDS)
                    Host(existing?.name ?: "auto", "198.51.100.10", 2223, "me", hostKeyLine, "unknown", "id2", presence = true)
                }
                commitDone2.countDown()
            }.start()
            assertTrue(inCommit2.await(5, TimeUnit.SECONDS))
            val removeDone = CountDownLatch(1)
            Thread {
                storeB.all().firstOrNull { it.port == 2223 }?.let { storeB.remove(it) }
                removeDone.countDown()
            }.start()
            releaseCommit2.countDown()
            assertTrue(commitDone2.await(5, TimeUnit.SECONDS))
            assertTrue(removeDone.await(5, TimeUnit.SECONDS))
            assertTrue(storeA.all().none { it.port == 2223 })
        } finally {
            ctx.getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    @Test fun qrScannerPreservesDeniedPermissionHistoryAcrossStopAndResume() {
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
            override val lifecycle: Lifecycle get() = registry
        }
        // имитируем наличие камеры без выданного разрешения и фиксируем число системных запросов разрешения
        org.robolectric.Shadows.shadowOf(ctx.packageManager)
            .setSystemFeature(android.content.pm.PackageManager.FEATURE_CAMERA_ANY, true)
        val permissionRequests = AtomicInteger()
        val fakeRegistry = object : androidx.activity.result.ActivityResultRegistry() {
            override fun <I : Any?, O : Any?> onLaunch(
                requestCode: Int,
                contract: androidx.activity.result.contract.ActivityResultContract<I, O>,
                input: I,
                options: androidx.core.app.ActivityOptionsCompat?,
            ) {
                permissionRequests.incrementAndGet()
                @Suppress("UNCHECKED_CAST")
                dispatchResult(requestCode, false as O)
            }
        }
        val registryOwner = object : androidx.activity.result.ActivityResultRegistryOwner {
            override val activityResultRegistry: androidx.activity.result.ActivityResultRegistry = fakeRegistry
        }

        rule.setContent {
            CompositionLocalProvider(
                LocalLifecycleOwner provides owner,
                androidx.activity.compose.LocalActivityResultRegistryOwner provides registryOwner,
            ) {
                AgTheme {
                    AddHostScreen(
                        store = MemoryStore(),
                        initialPhoneName = "Phone",
                        onSavePhoneName = {},
                        onBack = {},
                        onDone = {},
                        key = testKey(),
                        transport = PairingTransport { _, _, _, _, _ -> error("no dial") },
                    )
                }
            }
        }

        rule.onNodeWithTag("add-scan").performClick()
        rule.waitForIdle()
        assertEquals(1, permissionRequests.get())
        rule.onNodeWithTag("camera-settings").assertIsDisplayed()

        // после ON_STOP -> ON_RESUME QrScanner не пересоздаётся: разрешение не спрашивается заново
        rule.runOnUiThread { owner.registry.currentState = Lifecycle.State.CREATED }
        rule.waitForIdle()
        rule.runOnUiThread { owner.registry.currentState = Lifecycle.State.RESUMED }
        rule.waitForIdle()
        assertEquals("после ON_STOP/ON_RESUME история отказа камеры должна сохраняться", 1, permissionRequests.get())
        rule.onNodeWithTag("camera-settings").assertIsDisplayed()
    }

    @Test fun samePinReplacementWithRealHostStoreBlocksStaleRenameAndDone() {
        val prefsName = "hosts-replace-same-pin-" + java.util.UUID.randomUUID().toString().take(8)
        try {
            val storeA = dev.agdroid.hosts.HostStore(ctx, prefsName, onSync = {})
            val storeB = dev.agdroid.hosts.HostStore(ctx, prefsName, onSync = {})
            val doneCalled = AtomicInteger()
            val backCalled = AtomicInteger()
            val transport = PairingTransport { _, _, _, _, _ ->
                object : PairingConnection {
                    override val hostKey = hostKeyLine
                    override fun open(command: String) = PipeChannel { ch ->
                        if (command.contains("phone redeem")) {
                            ch.writeLine("""{"added":true,"phone":{"id":"orig-a","name":"Phone","paired":"2026-12-26"}}""")
                            ch.finish(0)
                        } else {
                            ch.writeLine("""{"ok":true,"result":{"macCatalog":{"live":true}}}""")
                            ch.finish(0)
                        }
                    }
                    override fun close() {}
                }
            }

            rule.setContent {
                AgTheme {
                    AddHostScreen(
                        store = storeA,
                        initialPhoneName = "Phone",
                        onSavePhoneName = {},
                        onBack = { backCalled.incrementAndGet() },
                        onDone = { doneCalled.incrementAndGet() },
                        key = testKey(),
                        transport = transport,
                    )
                }
            }

            submit(codeUrl(confirm = false))
            waitTag("pairing-done")
            val original = storeA.all().single()
            assertEquals("orig-a", original.phoneId)

            // пока пользователь на экране подтверждения A, запись удалили и пере-сопрягли с ТЕМ ЖЕ пином hostKey (другой recordId)
            storeB.remove(original)
            val replacement = original.copy(
                name = "Replacement Mac",
                phoneId = "rep-b",
                recordId = "replacement-record-id",
            )
            storeB.save(replacement, notify = false)

            // пользователь вводит имя и жмёт «Готово» на устаревшем экране A -> B не тронут, onDone не вызван
            rule.onNodeWithTag("pairing-host-name").performTextClearance()
            rule.onNodeWithTag("pairing-host-name").performTextInput("Stale A Name")
            rule.onNodeWithTag("pairing-done").performClick()
            rule.waitForIdle()

            assertEquals(0, doneCalled.get())
            assertEquals(1, backCalled.get())
            val live = storeB.all().single()
            assertEquals("Replacement Mac", live.name)
            assertEquals("rep-b", live.phoneId)
            assertEquals("replacement-record-id", live.recordId)
        } finally {
            ctx.getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    @Test fun qrScanDeliveredWhileStartedBetweenPauseAndStopDoesNotConsumeScannerAndResumesCleanly() {
        val store = MemoryStore()
        val dials = AtomicInteger()
        val prepares = AtomicInteger()
        val scanCallbacks = java.util.concurrent.CopyOnWriteArrayList<(String) -> Unit>()
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
            override val lifecycle: Lifecycle get() = registry
        }
        val key = object : PhoneKey {
            override fun prepare(fresh: Boolean) { prepares.incrementAndGet() }
            override fun publicLine(comment: String) = ecOpenSsh(phoneKp) + " " + comment
            override fun auth() = HostConnection.Auth.Key(phoneKp)
        }
        val transport = PairingTransport { _, _, _, _, _ ->
            dials.incrementAndGet()
            object : PairingConnection {
                override val hostKey = hostKeyLine
                override fun open(command: String) = PipeChannel { ch ->
                    if (command.contains("phone redeem")) {
                        ch.writeLine("""{"added":true,"phone":{"id":"after-pause","name":"Phone","paired":"2026-12-26"}}""")
                        ch.finish(0)
                    } else {
                        ch.writeLine("""{"ok":true,"result":{"macCatalog":{"live":true}}}""")
                        ch.finish(0)
                    }
                }
                override fun close() {}
            }
        }

        rule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                AgTheme {
                    AddHostScreen(
                        store = store,
                        initialPhoneName = "Phone",
                        onSavePhoneName = {},
                        onBack = {},
                        onDone = {},
                        key = key,
                        transport = transport,
                        scanner = { onCode, _ -> scanCallbacks += onCode },
                    )
                }
            }
        }

        rule.onNodeWithTag("add-scan").performClick()
        rule.waitForIdle()
        assertEquals(1, scanCallbacks.size)
        val firstScan = scanCallbacks[0]

        // ON_PAUSE без ON_STOP (STARTED): результат скана не закрывает сканер и не тратит инвайт
        rule.runOnUiThread { owner.registry.currentState = Lifecycle.State.STARTED }
        rule.waitForIdle()
        rule.runOnUiThread { firstScan(codeUrl(confirm = false)) }
        rule.waitForIdle()
        assertEquals(0, prepares.get())
        assertEquals(0, dials.get())
        assertTrue(store.all().isEmpty())

        // полный ON_STOP -> ON_RESUME перевзводит открытый сканер и свежий скан успешно сопрягается
        rule.runOnUiThread { owner.registry.currentState = Lifecycle.State.CREATED }
        rule.waitForIdle()
        rule.runOnUiThread { owner.registry.currentState = Lifecycle.State.RESUMED }
        rule.waitForIdle()
        assertTrue("сканер должен остаться открытым и перевзвестись после ON_RESUME", scanCallbacks.size >= 2)

        rule.runOnUiThread { scanCallbacks.last()(codeUrl(confirm = false)) }
        waitTag("pairing-done")
        assertEquals(1, prepares.get())
        assertEquals(1, store.all().size)
    }
}
