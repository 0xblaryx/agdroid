package dev.agdroid.device

import android.content.Context
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.agdroid.R
import dev.agdroid.core.Remote
import dev.agdroid.hosts.AliasKeystorePhoneKey
import dev.agdroid.hosts.HostStore
import dev.agdroid.hosts.PairingChannel
import dev.agdroid.hosts.PairingConnection
import dev.agdroid.hosts.PairingTransport
import dev.agdroid.ssh.DeviceKey
import dev.agdroid.ssh.HostCheck
import dev.agdroid.ui.MainActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Проверка жизненного цикла сопряжения через настоящий [MainActivity] (Home / возврат с истёкшим окном подтверждения):
 * изолированный alias в Android Keystore и изолированный файл настроек — реальные хосты и ключ не затрагиваются.
 */
@RunWith(AndroidJUnit4::class)
class PairingActivityDeviceTest {
    @get:Rule val rule = createEmptyComposeRule()

    private val ctx: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val alias = "agdroid-pairing-activity-test-" + UUID.randomUUID().toString().take(8)
    private val prefsName = "hosts-pairing-activity-test-" + UUID.randomUUID().toString().take(8)
    private val store = HostStore(ctx, prefsName, onSync = {})

    private val hostPubBlob: ByteArray = ByteArray(65) { (it + 19).toByte() }
    private val hostKeyLine: String = "ecdsa-sha2-nistp256 " + Base64.getEncoder().encodeToString(hostPubBlob)
    private val hostFp: String = Remote.fingerprint(hostPubBlob)

    @After fun cleanup() {
        MainActivity.apiLevel = android.os.Build.VERSION.SDK_INT
        MainActivity.pairingTestConfig = null
        MainActivity.presencePrompt = null
        MainActivity.nativePromptHostFactory = null
        DeviceKey.gate.activeHandoffAttemptId = 0L
        DeviceKey.delete(alias)
        ctx.getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun testCodeUrl(): String {
        val seed = ByteArray(32) { (it * 3 + 7).toByte() }
        fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
        return "agterm://host?h=198.51.100.2&p=2222&u=tester&fp=${enc(hostFp)}&k=${enc(Base64.getEncoder().encodeToString(seed))}&c=1"
    }

    private class ScriptedChannel(
        private val onStdinClosed: (ScriptedChannel, String) -> Unit,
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

    private fun waitForTag(tag: String, timeoutMs: Long = 10_000) {
        rule.waitUntil(timeoutMs) {
            runCatching { rule.onNodeWithTag(tag).fetchSemanticsNode(); true }.getOrDefault(false)
        }
    }

    @Test fun productionActivityHomeWithExpiredGrantPromptsOnResumeAndKeepsKeyAndPin() {
        val redeemKeys = CopyOnWriteArrayList<String>()
        val checksSeen = CopyOnWriteArrayList<HostCheck>()
        val dials = AtomicInteger()
        val prompts = AtomicInteger()
        val promptLifecycleStates = CopyOnWriteArrayList<Lifecycle.State>()
        val dialsWhenPrompted = CopyOnWriteArrayList<Int>()
        val redeemNum = AtomicInteger()
        val firstChannel = AtomicReference<ScriptedChannel>()

        val transport = PairingTransport { _, _, _, check, _ ->
            dials.incrementAndGet()
            checksSeen += check
            object : PairingConnection {
                override val hostKey: String = hostKeyLine
                override fun open(command: String): PairingChannel = ScriptedChannel { ch, req ->
                    if (command.contains("phone redeem")) {
                        Regex("\"key\":\"([^\"]+)\"").find(req)?.groupValues?.get(1)?.let { redeemKeys += it }
                        if (redeemNum.incrementAndGet() == 1) {
                            firstChannel.set(ch)
                            ch.writeLine("""{"confirm":"121212","expires":1}""")
                        } else {
                            Thread {
                                ch.writeLine("""{"confirm":"343434","expires":1}""")
                                ch.writeLine("""{"added":true,"phone":{"id":"prod-resumed","name":"TestPhone","paired":"2026-12-26"}}""")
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

        // настоящий DeviceKey.gate + настоящий MainActivity.askPresence + одноразовый alias Android Keystore
        val key = AliasKeystorePhoneKey(alias, DeviceKey.gate)
        DeviceKey.gate.expireGrant()
        MainActivity.presencePrompt = { activity, _, done ->
            prompts.incrementAndGet()
            promptLifecycleStates += activity.lifecycle.currentState
            dialsWhenPrompted += dials.get()
            done(true)
        }
        MainActivity.pairingTestConfig = MainActivity.PairingTestConfig(
            store = store,
            key = key,
            transport = transport,
            startOnAddHost = true,
        )

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            rule.onNode(hasSetTextAction() and hasText(ctx.getString(R.string.add_code_field))).performTextInput(testCodeUrl())
            rule.onNodeWithTag("add-by-text").performClick()
            waitForTag("pairing-digits")
            assertEquals(1, prompts.get())
            assertEquals(0, dialsWhenPrompted[0])
            assertEquals(Lifecycle.State.RESUMED, promptLifecycleStates[0])

            // Home / уход в фон через настоящий MainActivity lifecycle + истечение окна приложения
            scenario.moveToState(Lifecycle.State.CREATED)
            DeviceKey.gate.expireGrant()
            assertFalse(DeviceKey.gate.hasAsker())
            assertEquals(1, dials.get())
            assertTrue("канал первой попытки должен закрыться в фоне", firstChannel.get()?.awaitClosed() == true)

            // Возврат через настоящий Activity lifecycle (CREATED -> STARTED -> RESUMED):
            // ON_START идёт до MainActivity.onResume (asker == null), а возобновление на ON_RESUME
            // сначала вызывает MainActivity.askPresence в состоянии RESUMED ДО второго invite-входа
            scenario.moveToState(Lifecycle.State.RESUMED)
            waitForTag("pairing-done")

            assertEquals(2, prompts.get())
            assertEquals(Lifecycle.State.RESUMED, promptLifecycleStates[1])
            assertEquals("второй запрос присутствия обязан прийти ДО второго invite-входа", 1, dialsWhenPrompted[1])
            assertEquals(3, dials.get())
            assertEquals(2, redeemKeys.size)
            assertEquals(redeemKeys[0], redeemKeys[1])
            assertTrue(checksSeen.drop(1).all { it == HostCheck.Pinned(hostKeyLine) })
            assertEquals(1, store.all().size)
        }
    }

    @Test fun productionActivityApi29CredentialHandoffSurvivesOnStopAndOrphanHomeRecovers() {
        val redeemDials = AtomicInteger()
        val prompts = AtomicInteger()
        val promptQueue = java.util.concurrent.LinkedBlockingQueue<(Boolean) -> Unit>()
        val redeemStarted = CountDownLatch(1)
        val releaseRedeem = CountDownLatch(1)

        val transport = PairingTransport { _, _, _, _, _ ->
            object : PairingConnection {
                override val hostKey: String = hostKeyLine
                override fun open(command: String): PairingChannel = ScriptedChannel { ch, _ ->
                    if (command.contains("phone redeem")) {
                        redeemDials.incrementAndGet()
                        redeemStarted.countDown()
                        Thread {
                            ch.writeLine("""{"confirm":"555666","expires":1}""")
                            releaseRedeem.await(10, TimeUnit.SECONDS)
                            ch.writeLine("""{"added":true,"phone":{"id":"dev-api29","name":"TestPhone","paired":"2026-12-26"}}""")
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

        val key = AliasKeystorePhoneKey(alias, DeviceKey.gate)
        DeviceKey.gate.expireGrant()
        MainActivity.apiLevel = 29
        MainActivity.presencePrompt = { _, _, done ->
            prompts.incrementAndGet()
            promptQueue.put(done)
        }
        MainActivity.pairingTestConfig = MainActivity.PairingTestConfig(
            store = store,
            key = key,
            transport = transport,
            startOnAddHost = true,
        )

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            rule.onNode(hasSetTextAction() and hasText(ctx.getString(R.string.add_code_field))).performTextInput(testCodeUrl())
            rule.onNodeWithTag("add-by-text").performClick()

            // 1. Осиротевший API 29 handoff (Home без onActivityResult): ON_STOP -> RESUMED -> очистка -> Retry
            assertTrue(promptQueue.poll(5, TimeUnit.SECONDS) != null)
            assertTrue(DeviceKey.gate.activeHandoffAttemptId != 0L)
            scenario.moveToState(Lifecycle.State.CREATED)
            assertTrue(DeviceKey.gate.activeHandoffAttemptId != 0L)
            scenario.moveToState(Lifecycle.State.RESUMED)
            waitForTag("pairing-retry")
            assertEquals(0, redeemDials.get())
            assertEquals(0L, DeviceKey.gate.activeHandoffAttemptId)

            // 2. Retry -> API 29 credential Activity (ON_STOP) -> успех PIN -> RESUMED -> та же попытка завершается
            rule.onNodeWithTag("pairing-retry").performClick()
            val done2 = promptQueue.poll(5, TimeUnit.SECONDS)!!
            assertTrue(DeviceKey.gate.activeHandoffAttemptId != 0L)
            scenario.moveToState(Lifecycle.State.CREATED)
            assertTrue(DeviceKey.gate.activeHandoffAttemptId != 0L)
            done2(true)
            assertTrue("та же попытка должна сразу перейти к redeem после PIN", redeemStarted.await(5, TimeUnit.SECONDS))
            scenario.moveToState(Lifecycle.State.RESUMED)
            releaseRedeem.countDown()
            waitForTag("pairing-done")

            assertEquals(2, prompts.get())
            assertEquals(1, redeemDials.get())
            assertEquals(1, store.all().size)
            assertEquals(0L, DeviceKey.gate.activeHandoffAttemptId)
        }
    }
}
