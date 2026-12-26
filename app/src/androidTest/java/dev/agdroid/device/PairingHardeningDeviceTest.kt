package dev.agdroid.device

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.semantics.SemanticsActions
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
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.agdroid.R
import dev.agdroid.core.Remote
import dev.agdroid.hosts.AbortablePairingTransport
import dev.agdroid.hosts.AliasKeystorePhoneKey
import dev.agdroid.hosts.Host
import dev.agdroid.hosts.HostStore
import dev.agdroid.hosts.PairingChannel
import dev.agdroid.hosts.PairingConnection
import dev.agdroid.hosts.PairingTransport
import dev.agdroid.hosts.PhoneKey
import dev.agdroid.ssh.AbortHandle
import dev.agdroid.ssh.DeviceKey
import dev.agdroid.ssh.HostCheck
import dev.agdroid.ssh.HostConnection
import dev.agdroid.ssh.KeyRefused
import dev.agdroid.ssh.PresenceGate
import dev.agdroid.ui.AddHostScreen
import dev.agdroid.ui.AgTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.URLEncoder
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Углублённые инструментальные тесты защищённого сопряжения на устройстве/эмуляторе:
 * используют только одноразовый тестовый хост (`198.51.100.1`), изолированный alias в Android Keystore
 * и изолированный файл настроек — реальные сопряжённые хосты и реальный ключ устройства не затрагиваются.
 */
@RunWith(AndroidJUnit4::class)
class PairingHardeningDeviceTest {
    @get:Rule val rule = createComposeRule()

    private val ctx: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val alias = "agdroid-pairing-hardening-test-" + UUID.randomUUID().toString().take(8)
    private val prefsName = "hosts-pairing-test-" + UUID.randomUUID().toString().take(8)
    private val store = HostStore(ctx, prefsName, onSync = {})

    private val hostPubBlob: ByteArray = ByteArray(65) { (it + 11).toByte() }
    private val hostKeyLine: String = "ecdsa-sha2-nistp256 " + Base64.getEncoder().encodeToString(hostPubBlob)
    private val hostFp: String = Remote.fingerprint(hostPubBlob)

    @After fun cleanup() {
        DeviceKey.delete(alias)
        ctx.getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun testCodeUrl(confirm: Boolean = true): String {
        val seed = ByteArray(32) { (it * 5 + 1).toByte() }
        fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
        val cFlag = if (confirm) "&c=1" else ""
        return "agterm://host?h=198.51.100.1&p=2222&u=tester&fp=${enc(hostFp)}&k=${enc(Base64.getEncoder().encodeToString(seed))}$cFlag"
    }

    private fun softwarePhoneKey(): PhoneKey {
        val kp: KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val pub = "ecdsa-sha2-nistp256 " + Base64.getEncoder().encodeToString(kp.public.encoded)
        return object : PhoneKey {
            override fun publicLine(comment: String) = "$pub $comment"
            override fun auth() = HostConnection.Auth.Key(kp)
        }
    }

    private class TestLifecycleOwner : LifecycleOwner {
        val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry

        init {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                registry.currentState = Lifecycle.State.RESUMED
            }
        }
    }

    /** Управляемый детерминированный канал для проверок UI/жизненного цикла без настоящего мака. */
    private class ScriptedChannel(
        private val onStdinClosed: (ScriptedChannel, String) -> Unit = { _, _ -> },
    ) : PairingChannel {
        private val stdoutPipeOut = PipedOutputStream()
        override val stdout: InputStream = PipedInputStream(stdoutPipeOut, 64 * 1024)
        override val stderr: InputStream = ByteArrayInputStream(ByteArray(0))
        private val stdinBuf = ByteArrayOutputStream()
        private val exitLatch = CountDownLatch(1)
        private val closeLatch = CountDownLatch(1)
        @Volatile private var exitStatus: Int? = null
        @Volatile var closed = false
            private set

        override val stdin: OutputStream = object : OutputStream() {
            override fun write(b: Int) { stdinBuf.write(b) }
            override fun write(b: ByteArray, off: Int, len: Int) { stdinBuf.write(b, off, len) }
            override fun close() { onStdinClosed(this@ScriptedChannel, stdinBuf.toString(Charsets.UTF_8.name())) }
        }

        fun writeLine(line: String) {
            if (closed) return
            runCatching {
                stdoutPipeOut.write((line + "\n").toByteArray(Charsets.UTF_8))
                stdoutPipeOut.flush()
            }
        }

        fun finish(code: Int?) {
            exitStatus = code
            runCatching { stdoutPipeOut.close() }
            exitLatch.countDown()
        }

        override fun awaitExitStatus(timeoutMs: Long): Int? {
            exitLatch.await(timeoutMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            return exitStatus
        }

        fun awaitClosed(timeoutMs: Long = 5_000): Boolean = closeLatch.await(timeoutMs, TimeUnit.MILLISECONDS)

        override fun close() {
            closed = true
            runCatching { stdoutPipeOut.close() }
            exitLatch.countDown()
            closeLatch.countDown()
        }
    }

    private fun submitCode(code: String) {
        rule.onNode(hasSetTextAction() and hasText(ctx.getString(R.string.add_code_field))).performTextInput(code)
        rule.onNodeWithTag("add-by-text").performClick()
    }

    private fun waitForTag(tag: String, timeoutMs: Long = 10_000) {
        rule.waitUntil(timeoutMs) {
            runCatching { rule.onNodeWithTag(tag).fetchSemanticsNode(); true }.getOrDefault(false)
        }
    }

    @Test fun realCredentialCancelLeavesInviteUntouched() {
        val gate = PresenceGate(waitMs = 5_000)
        val allow = AtomicReference(false)
        val prompts = AtomicInteger()
        gate.asker = { done ->
            prompts.incrementAndGet()
            done(allow.get())
            true
        }
        val key = AliasKeystorePhoneKey(alias, gate)
        val dials = AtomicInteger()
        val redeemKeySeen = AtomicReference<String>()
        val transport = PairingTransport { _, _, _, _, _ ->
            dials.incrementAndGet()
            object : PairingConnection {
                override val hostKey: String = hostKeyLine
                override fun open(command: String): PairingChannel = ScriptedChannel { ch, req ->
                    if (command.contains("phone redeem")) {
                        Regex("\"key\":\"([^\"]+)\"").find(req)?.groupValues?.get(1)?.let { redeemKeySeen.set(it) }
                        ch.writeLine("""{"added":true,"phone":{"id":"dev-1","name":"Pixel","paired":"2026-12-26"}}""")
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
                    initialPhoneName = "TestPhone",
                    onSavePhoneName = {},
                    onBack = {},
                    onDone = {},
                    key = key,
                    transport = transport,
                )
            }
        }

        submitCode(testCodeUrl(confirm = false))
        waitForTag("pairing-retry")
        // отмена подтверждения личности до инвайта: 0 SSH-подключений и 0 сохранённых хостов
        assertEquals(0, dials.get())
        assertTrue(prompts.get() >= 1)
        assertTrue(store.all().isEmpty())

        // разрешаем подпись (реальный ключ в Android Keystore под одноразовым alias) и жмём Retry
        val expectedPubLine = DeviceKey.openSshLine("TestPhone", alias)
        allow.set(true)
        rule.onNodeWithTag("pairing-retry").performClick()
        waitForTag("pairing-done")
        assertEquals(2, dials.get())
        assertEquals(expectedPubLine, redeemKeySeen.get())
        assertEquals(1, store.all().size)
    }

    @Test fun malformedAndDuplicateDigitsShowFirstValidSixDigitsAt40Sp() {
        val finishConfirm = CountDownLatch(1)
        val transport = PairingTransport { _, _, _, _, _ ->
            object : PairingConnection {
                override val hostKey: String = hostKeyLine
                override fun open(command: String): PairingChannel = ScriptedChannel { ch, _ ->
                    if (command.contains("phone redeem")) {
                        Thread {
                            ch.writeLine("not-json")
                            ch.writeLine("""{"confirm":"12345"}""")
                            ch.writeLine("""{"confirm":"1234567"}""")
                            ch.writeLine("""{"confirm":"12ab56"}""")
                            ch.writeLine("""{"confirm":123456}""")
                            ch.writeLine("""{"confirm":"482910","expires":1}""")
                            ch.writeLine("""{"confirm":"999999","expires":1}""")
                            finishConfirm.await(5, TimeUnit.SECONDS)
                            ch.writeLine("""{"added":true,"phone":{"id":"d2","name":"TestPhone","paired":"2026-12-26"}}""")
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
                    initialPhoneName = "TestPhone",
                    onSavePhoneName = {},
                    onBack = {},
                    onDone = {},
                    key = softwarePhoneKey(),
                    transport = transport,
                )
            }
        }

        submitCode(testCodeUrl(confirm = true))
        waitForTag("pairing-digits")
        val digitsNode = rule.onNodeWithTag("pairing-digits")
        digitsNode.assertIsDisplayed()
        digitsNode.assertTextEquals("482 910")

        // проверяем фактический размер шрифта 40sp у TextLayoutResult
        val layouts = mutableListOf<TextLayoutResult>()
        val sem = digitsNode.fetchSemanticsNode()
        sem.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
        assertTrue("ожидали TextLayoutResult для цифр", layouts.isNotEmpty())
        assertEquals(40.sp, layouts.first().layoutInput.style.fontSize)

        finishConfirm.countDown()
        waitForTag("pairing-done")
    }

    @Test fun backDuringConfirmationCancelsAndIgnoresLateSuccess() {
        val releaseLate = CountDownLatch(1)
        val backCount = AtomicInteger()
        val doneCount = AtomicInteger()
        val ownDials = AtomicInteger()
        val redeemChannel = AtomicReference<ScriptedChannel>()
        val dialIndex = AtomicInteger()

        val transport = PairingTransport { _, _, _, _, _ ->
            val n = dialIndex.incrementAndGet()
            if (n > 1) ownDials.incrementAndGet()
            object : PairingConnection {
                override val hostKey: String = hostKeyLine
                override fun open(command: String): PairingChannel = ScriptedChannel { ch, _ ->
                    if (command.contains("phone redeem")) {
                        redeemChannel.set(ch)
                        Thread {
                            ch.writeLine("""{"confirm":"135790","expires":1}""")
                            releaseLate.await(5, TimeUnit.SECONDS)
                            ch.writeLine("""{"added":true,"phone":{"id":"late","name":"TestPhone","paired":"2026-12-26"}}""")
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

        val showAddHost = mutableStateOf(true)
        rule.setContent {
            AgTheme {
                if (showAddHost.value) {
                    AddHostScreen(
                        store = store,
                        initialPhoneName = "TestPhone",
                        onSavePhoneName = {},
                        onBack = { backCount.incrementAndGet(); showAddHost.value = false },
                        onDone = { doneCount.incrementAndGet() },
                        key = softwarePhoneKey(),
                        transport = transport,
                    )
                }
            }
        }

        submitCode(testCodeUrl(confirm = true))
        waitForTag("pairing-digits")
        rule.onNodeWithContentDescription(ctx.getString(R.string.back)).performClick()
        rule.waitForIdle()

        assertEquals(1, backCount.get())
        assertTrue("канал redeem должен закрыться при отмене", redeemChannel.get()?.awaitClosed() == true)

        // запоздавший ответ после Back полностью игнорируется: 0 хостов и 0 запоздавших переходов
        releaseLate.countDown()
        Thread.sleep(250)
        assertEquals(0, ownDials.get())
        assertEquals(0, doneCount.get())
        assertTrue(store.all().isEmpty())
    }

    @Test fun homeBackgroundDuringConfirmationSuspendsAndResumesCleanly() {
        val owner = TestLifecycleOwner()
        val redeemKeys = CopyOnWriteArrayList<String>()
        val checksSeen = CopyOnWriteArrayList<HostCheck>()
        val firstChannel = AtomicReference<ScriptedChannel>()
        val redeemNum = AtomicInteger()

        val transport = PairingTransport { _, _, _, check, _ ->
            checksSeen += check
            object : PairingConnection {
                override val hostKey: String = hostKeyLine
                override fun open(command: String): PairingChannel = ScriptedChannel { ch, req ->
                    if (command.contains("phone redeem")) {
                        Regex("\"key\":\"([^\"]+)\"").find(req)?.groupValues?.get(1)?.let { redeemKeys += it }
                        val n = redeemNum.incrementAndGet()
                        if (n == 1) {
                            firstChannel.set(ch)
                            ch.writeLine("""{"confirm":"111222","expires":1}""")
                        } else {
                            Thread {
                                ch.writeLine("""{"confirm":"333444","expires":1}""")
                                ch.writeLine("""{"added":true,"phone":{"id":"resumed","name":"TestPhone","paired":"2026-12-26"}}""")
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

        rule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                AgTheme {
                    AddHostScreen(
                        store = store,
                        initialPhoneName = "TestPhone",
                        onSavePhoneName = {},
                        onBack = {},
                        onDone = {},
                        key = softwarePhoneKey(),
                        transport = transport,
                    )
                }
            }
        }

        submitCode(testCodeUrl(confirm = true))
        waitForTag("pairing-digits")
        rule.onNodeWithTag("pairing-digits").assertTextEquals("111 222")

        // Home / уход в фон (ON_STOP): первая попытка приостановлена, хост ещё не сохранён
        rule.runOnUiThread { owner.registry.currentState = Lifecycle.State.CREATED }
        rule.waitForIdle()
        assertTrue(firstChannel.get()?.awaitClosed() == true)
        assertTrue(store.all().isEmpty())

        // Возврат на экран (ON_START -> RESUMED): возобновляется тем же ключом и закреплённым hostKey
        rule.runOnUiThread { owner.registry.currentState = Lifecycle.State.RESUMED }
        waitForTag("pairing-done")
        assertEquals(2, redeemKeys.size)
        assertEquals(redeemKeys[0], redeemKeys[1])
        assertTrue(checksSeen.drop(1).all { it == HostCheck.Pinned(hostKeyLine) })
        assertEquals(1, store.all().size)
    }

    @Test fun failedVersionProbeAfterPinKeepsHostSavedAsUnknown() {
        val transport = PairingTransport { _, _, _, _, _ ->
            object : PairingConnection {
                override val hostKey: String = hostKeyLine
                override fun open(command: String): PairingChannel = ScriptedChannel { ch, _ ->
                    if (command.contains("phone redeem")) {
                        ch.writeLine("""{"added":true,"phone":{"id":"p-fail-ver","name":"TestPhone","paired":"2026-12-26"}}""")
                        ch.finish(0)
                    } else {
                        ch.finish(1) // version --json падает
                    }
                }
                override fun close() {}
            }
        }

        rule.setContent {
            AgTheme {
                AddHostScreen(
                    store = store,
                    initialPhoneName = "TestPhone",
                    onSavePhoneName = {},
                    onBack = {},
                    onDone = {},
                    key = softwarePhoneKey(),
                    transport = transport,
                )
            }
        }

        submitCode(testCodeUrl(confirm = false))
        waitForTag("pairing-done")
        val saved = store.all().single()
        assertEquals("unknown", saved.kind)
        assertEquals(hostKeyLine, saved.hostKey)
    }

    @Test fun delayedVersionProbeSuspendedOnBackgroundKeepsHostSavedWithoutOverwrite() {
        val owner = TestLifecycleOwner()
        val probeStarted = CountDownLatch(1)
        val releaseProbe = CountDownLatch(1)
        val probeChannel = AtomicReference<ScriptedChannel>()

        val transport = PairingTransport { _, _, _, _, _ ->
            object : PairingConnection {
                override val hostKey: String = hostKeyLine
                override fun open(command: String): PairingChannel = ScriptedChannel { ch, _ ->
                    if (command.contains("phone redeem")) {
                        ch.writeLine("""{"added":true,"phone":{"id":"p-delay-ver","name":"TestPhone","paired":"2026-12-26"}}""")
                        ch.finish(0)
                    } else {
                        probeChannel.set(ch)
                        probeStarted.countDown()
                        Thread {
                            releaseProbe.await(15, TimeUnit.SECONDS)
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
                        initialPhoneName = "TestPhone",
                        onSavePhoneName = {},
                        onBack = {},
                        onDone = {},
                        key = softwarePhoneKey(),
                        transport = transport,
                    )
                }
            }
        }

        submitCode(testCodeUrl(confirm = false))
        assertTrue(probeStarted.await(5, TimeUnit.SECONDS))
        // хост уже сохранён до завершения version --json
        assertEquals(1, store.all().size)
        assertEquals("unknown", store.all().single().kind)

        // уход в фон переводит уже закреплённый хост в Paired с kind="unknown" и закрывает канал зондирования
        rule.runOnUiThread { owner.registry.currentState = Lifecycle.State.CREATED }
        rule.runOnUiThread { owner.registry.currentState = Lifecycle.State.RESUMED }
        waitForTag("pairing-done")
        assertTrue("канал version --json должен закрыться при suspend", probeChannel.get()?.awaitClosed() == true)
        releaseProbe.countDown()
        Thread.sleep(150)

        assertEquals(1, store.all().size)
        assertEquals("unknown", store.all().single().kind)
    }

    @Test fun postPairNamingAndReopeningConfirmsExactlyOneSavedHost() {
        val transport = PairingTransport { _, _, _, _, _ ->
            object : PairingConnection {
                override val hostKey: String = hostKeyLine
                override fun open(command: String): PairingChannel = ScriptedChannel { ch, _ ->
                    if (command.contains("phone redeem")) {
                        ch.writeLine("""{"added":true,"phone":{"id":"p-name","name":"TestPhone","paired":"2026-12-26"}}""")
                        ch.finish(0)
                    } else {
                        ch.writeLine("""{"ok":true,"result":{"macCatalog":{"live":true}}}""")
                        ch.finish(0)
                    }
                }
                override fun close() {}
            }
        }

        val finishedHost = AtomicReference<Host>()
        val openScreen = mutableStateOf(1)
        rule.setContent {
            AgTheme {
                when (openScreen.value) {
                    1 -> AddHostScreen(
                        store = store,
                        initialPhoneName = "TestPhone",
                        onSavePhoneName = {},
                        onBack = {},
                        onDone = { finishedHost.set(it); openScreen.value = 0 },
                        key = softwarePhoneKey(),
                        transport = transport,
                    )
                    2 -> AddHostScreen(
                        store = store,
                        initialPhoneName = "TestPhone",
                        onSavePhoneName = {},
                        onBack = {},
                        onDone = {},
                        key = softwarePhoneKey(),
                        transport = transport,
                    )
                }
            }
        }

        submitCode(testCodeUrl(confirm = false))
        waitForTag("pairing-host-name")
        rule.onNodeWithTag("pairing-host-name").performTextClearance()
        rule.onNodeWithTag("pairing-host-name").performTextInput("Lab Mac")
        rule.onNodeWithTag("pairing-done").performClick()
        rule.waitForIdle()

        assertEquals("Lab Mac", finishedHost.get()?.name)
        assertEquals(1, store.all().size)
        assertEquals("Lab Mac", store.all().single().name)

        // повторное открытие экрана добавления и попытка повторного сопряжения того же кода
        rule.runOnUiThread { openScreen.value = 2 }
        rule.waitForIdle()
        submitCode(testCodeUrl(confirm = false))
        waitForTag("pairing-scan-again")
        // в хранилище ровно один сохранённый хост под новым именем
        val reloaded = HostStore(ctx, prefsName, onSync = {}).all()
        assertEquals(1, reloaded.size)
        assertEquals("Lab Mac", reloaded.single().name)
    }

    @Test fun heldOpenAndExecAbortOffMainWithoutFreezingUi() {
        val owner = TestLifecycleOwner()
        val execHeld = CountDownLatch(1)
        val releaseExec = CountDownLatch(1)
        val syncCount = AtomicInteger()
        val syncStore = HostStore(ctx, prefsName, onSync = { syncCount.incrementAndGet() })

        val transport = object : AbortablePairingTransport {
            override fun open(
                host: String,
                port: Int,
                user: String,
                check: HostCheck,
                auth: HostConnection.Auth,
                abort: AbortHandle,
            ): PairingConnection = object : PairingConnection {
                override val hostKey: String = hostKeyLine
                override fun open(command: String): PairingChannel {
                    if (command.contains("version --json")) {
                        execHeld.countDown()
                        val aborted = CountDownLatch(1)
                        abort.onAbort { aborted.countDown() }
                        aborted.await(15, TimeUnit.SECONDS)
                        if (abort.isAborted) throw java.io.IOException("aborted")
                        releaseExec.await(15, TimeUnit.SECONDS)
                    }
                    return ScriptedChannel { ch, _ ->
                        ch.writeLine("""{"added":true,"phone":{"id":"held-ver","name":"TestPhone","paired":"2026-12-26"}}""")
                        ch.finish(0)
                    }
                }
                override fun close() { abort.abort() }
            }
        }

        rule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                AgTheme {
                    AddHostScreen(
                        store = syncStore,
                        initialPhoneName = "TestPhone",
                        onSavePhoneName = {},
                        onBack = {},
                        onDone = {},
                        key = softwarePhoneKey(),
                        transport = transport,
                    )
                }
            }
        }

        submitCode(testCodeUrl(confirm = false))
        assertTrue(execHeld.await(5, TimeUnit.SECONDS))
        assertEquals(0, syncCount.get())

        val t0 = System.nanoTime()
        rule.runOnUiThread { owner.registry.currentState = Lifecycle.State.CREATED }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
        assertTrue("ON_STOP не должен блокировать Main (было $elapsedMs мс)", elapsedMs < 500)

        rule.runOnUiThread { owner.registry.currentState = Lifecycle.State.RESUMED }
        waitForTag("pairing-done")
        val deadline = System.currentTimeMillis() + 3_000
        while (syncCount.get() < 1 && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertEquals(1, syncCount.get())
        assertEquals("unknown", syncStore.all().single().kind)
        releaseExec.countDown()
    }

    @Test fun declinedLineWithHeldExitSurvivesBackgroundAndResumeWithZeroDials() {
        val owner = TestLifecycleOwner()
        val declinedRead = CountDownLatch(1)
        val releaseExit = CountDownLatch(1)
        val dials = AtomicInteger()

        val transport = PairingTransport { _, _, _, _, _ ->
            dials.incrementAndGet()
            object : PairingConnection {
                override val hostKey: String = hostKeyLine
                override fun open(command: String): PairingChannel {
                    val base = ScriptedChannel { ch, _ ->
                        Thread {
                            ch.writeLine("""{"confirm":"555666","expires":1}""")
                            ch.writeLine("""{"added":false,"confirmed":false}""")
                            releaseExit.await(15, TimeUnit.SECONDS)
                            ch.finish(1)
                        }.start()
                    }
                    // вход в read() после 2-го '\n' гарантирует, что onLine уже разобрал и зафиксировал confirmed:false
                    val watchedStdout = object : InputStream() {
                        private var newlines = 0
                        override fun read(): Int {
                            if (newlines >= 2) declinedRead.countDown()
                            val b = base.stdout.read()
                            if (b == '\n'.code) newlines++
                            return b
                        }
                    }
                    return object : PairingChannel by base {
                        override val stdout: InputStream get() = watchedStdout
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
                        initialPhoneName = "TestPhone",
                        onSavePhoneName = {},
                        onBack = {},
                        onDone = {},
                        key = softwarePhoneKey(),
                        transport = transport,
                    )
                }
            }
        }

        submitCode(testCodeUrl(confirm = true))
        waitForTag("pairing-digits")
        assertTrue("клиент должен прочитать строку confirmed:false до ON_STOP", declinedRead.await(5, TimeUnit.SECONDS))
        // следующая итерация read() блокируется в ожидании 3-й строки/EOF, значит строка confirmed:false уже разобрана
        rule.runOnUiThread { owner.registry.currentState = Lifecycle.State.CREATED }
        rule.runOnUiThread { owner.registry.currentState = Lifecycle.State.RESUMED }
        waitForTag("pairing-scan-again")
        releaseExit.countDown()

        assertEquals("после confirmed:false не должно быть повторных SSH-подключений", 1, dials.get())
        assertTrue(store.all().isEmpty())
    }

    @Test fun freshGrantWithoutForegroundAskerStillRefusesPairingVerifySigning() {
        DeviceKey.renew(alias)
        val gate = PresenceGate(waitMs = 5_000)
        gate.asker = { done -> done(true); true }
        assertTrue(gate.await())
        assertTrue(gate.fresh())
        // после onPause foreground-окна нет: даже при свежем 5-минутном окне verifySigning обязан отказать
        gate.asker = null
        var refused = false
        try {
            DeviceKey.verifySigning(alias, gate)
        } catch (_: dev.agdroid.ssh.PresenceNeeded) {
            refused = true
        }
        assertTrue("сопряжение не должно подписывать без активного foreground asker", refused)
    }
}
