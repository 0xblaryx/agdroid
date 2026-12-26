package dev.agdroid.ui

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.agdroid.R
import dev.agdroid.core.Remote
import dev.agdroid.hosts.HostStore
import dev.agdroid.hosts.PairingChannel
import dev.agdroid.hosts.PairingConnection
import dev.agdroid.hosts.PairingTransport
import dev.agdroid.hosts.PhoneKey
import dev.agdroid.ssh.AbortHandle
import dev.agdroid.ssh.DeviceKey
import dev.agdroid.ssh.HostConnection
import dev.agdroid.ssh.PresenceNeeded
import dev.agdroid.ssh.ecKeyPair
import dev.agdroid.ssh.ecOpenSsh
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowKeyguardManager
import org.robolectric.shadows.ShadowLooper
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.URLEncoder
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Тень [KeyguardManager] на API 29: возвращает реальный Intent системного ConfirmDeviceCredential,
 * чтобы настоящий AndroidX `BiometricFragment.launchConfirmCredentialActivity()` отработал без подмены callback.
 */
@Implements(KeyguardManager::class)
class Api29KeyguardShadow : ShadowKeyguardManager() {
    @Implementation
    fun createConfirmDeviceCredentialIntent(title: CharSequence?, description: CharSequence?): Intent =
        Intent("android.app.action.CONFIRM_DEVICE_CREDENTIAL")
            .putExtra("title", title)
            .putExtra("description", description)
}

@Implements(android.hardware.biometrics.BiometricManager::class)
class Api29NoBiometricsShadow {
    @Implementation
    fun canAuthenticate(): Int = android.hardware.biometrics.BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE
}

/**
 * Настоящий API 29 runtime (`Build.VERSION.SDK_INT == 29`):
 * проверяет настоящий `MainActivity` API 29 ConfirmDeviceCredential handoff по уникальному requestCode (успех PIN,
 * Back, Home + защита от запоздавшего результата старого requestCode), Home ДО queued launch и посторонний запрос во время redeem.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [29], shadows = [Api29KeyguardShadow::class, Api29NoBiometricsShadow::class])
class Api29CredentialHandoffTest {
    @get:Rule val rule = createEmptyComposeRule()
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val prefsToClean = mutableListOf<String>()

    private val hostPub = ByteArray(65) { (it + 23).toByte() }
    private val hostKeyLine = "ecdsa-sha2-nistp256 " + Base64.getEncoder().encodeToString(hostPub)
    private val hostFp = Remote.fingerprint(hostPub)

    @After fun cleanup() {
        MainActivity.apiLevel = android.os.Build.VERSION.SDK_INT
        MainActivity.pairingTestConfig = null
        MainActivity.presencePrompt = null
        MainActivity.nativePromptHostFactory = null
        DeviceKey.gate.activeHandoffAttemptId = 0L
        prefsToClean.forEach { ctx.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
    }

    private fun isolatedStore(): HostStore {
        val name = "hosts-api29-real-" + UUID.randomUUID().toString().take(8)
        prefsToClean += name
        return HostStore(ctx, name, onSync = {})
    }

    private fun pairingUrl(confirm: Boolean = false): String {
        val seed = ByteArray(32) { (it * 7 + 1).toByte() }
        fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
        val c = if (confirm) "&c=1" else ""
        return "agterm://host?h=198.51.100.2&p=2222&u=tester&fp=${enc(hostFp)}&k=${enc(Base64.getEncoder().encodeToString(seed))}$c"
    }

    private fun gatedKey(): PhoneKey {
        val kp = ecKeyPair()
        return object : PhoneKey {
            override fun unlock(abort: AbortHandle) {
                DeviceKey.gate.reset()
                if (!DeviceKey.gate.hasAsker()) throw PresenceNeeded()
                if (!DeviceKey.gate.fresh() && !DeviceKey.gate.await(abort)) throw PresenceNeeded()
            }
            override fun isLiveCredentialHandoff(attemptId: Long): Boolean = DeviceKey.gate.isLiveHandoffFor(attemptId)
            override fun publicLine(comment: String) = ecOpenSsh(kp) + " " + comment
            override fun auth() = HostConnection.Auth.Key(kp)
        }
    }

    private fun enableDeviceSecure() {
        val km = ctx.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        Shadows.shadowOf(km).setIsDeviceSecure(true)
    }

    private fun takeNextCredentialLaunch(scenario: ActivityScenario<MainActivity>): org.robolectric.shadows.ShadowActivity.IntentForResult? {
        var launched: org.robolectric.shadows.ShadowActivity.IntentForResult? = null
        scenario.onActivity { act ->
            launched = Shadows.shadowOf(act).nextStartedActivityForResult
        }
        return launched
    }

    private fun deliverCredentialResult(scenario: ActivityScenario<MainActivity>, requestCode: Int, resultCode: Int) {
        scenario.onActivity { act ->
            act.deliverActivityResultForTest(requestCode, resultCode, null)
        }
        ShadowLooper.idleMainLooper()
    }

    @Test fun realApi29PinSuccessThroughBiometricFragmentCompletesSingleAttempt() {
        enableDeviceSecure()
        val store = isolatedStore()
        val redeemDials = AtomicInteger()
        val redeemStarted = CountDownLatch(1)
        val releaseRedeem = CountDownLatch(1)

        val transport = PairingTransport { _, _, _, _, _ ->
            object : PairingConnection {
                override val hostKey = hostKeyLine
                override fun open(command: String): PairingChannel {
                    if (command.contains("phone redeem")) {
                        redeemDials.incrementAndGet()
                        redeemStarted.countDown()
                        releaseRedeem.await(10, TimeUnit.SECONDS)
                    }
                    val reply = if (command.contains("phone redeem")) {
                        """{"added":true,"phone":{"id":"real-api29-ok","name":"Phone","paired":"2026-12-26"}}""" + "\n"
                    } else {
                        """{"ok":true,"result":{"macCatalog":{"live":true}}}""" + "\n"
                    }
                    return object : PairingChannel {
                        override val stdin = ByteArrayOutputStream()
                        override val stdout = ByteArrayInputStream(reply.toByteArray())
                        override val stderr = ByteArrayInputStream(ByteArray(0))
                        override fun awaitExitStatus(timeoutMs: Long): Int = 0
                        override fun close() {}
                    }
                }
                override fun close() {}
            }
        }

        DeviceKey.gate.expireGrant()
        MainActivity.apiLevel = 29
        MainActivity.pairingTestConfig = MainActivity.PairingTestConfig(store, gatedKey(), transport, startOnAddHost = true)

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            rule.onNode(hasSetTextAction() and hasText(ctx.getString(R.string.add_code_field))).performTextInput(pairingUrl())
            rule.onNodeWithTag("add-by-text").performClick()

            // ждём, пока MainActivity запустит системный ConfirmDeviceCredential Intent с собственным requestCode
            var started: org.robolectric.shadows.ShadowActivity.IntentForResult? = null
            rule.waitUntil(5_000) {
                ShadowLooper.idleMainLooper()
                if (started == null) started = takeNextCredentialLaunch(scenario)
                started != null && DeviceKey.gate.activeHandoffAttemptId != 0L
            }
            assertEquals("android.app.action.CONFIRM_DEVICE_CREDENTIAL", started!!.intent.action)

            // системный экран PIN уводит MainActivity в ON_STOP -> сопряжение НЕ приостанавливается
            scenario.moveToState(Lifecycle.State.CREATED)
            assertTrue(DeviceKey.gate.activeHandoffAttemptId != 0L)
            assertEquals(0, redeemDials.get())

            // Android доставляет RESULT_OK с тем же requestCode -> та же попытка идёт в redeem
            deliverCredentialResult(scenario, started!!.requestCode, Activity.RESULT_OK)
            assertTrue(redeemStarted.await(5, TimeUnit.SECONDS))
            scenario.moveToState(Lifecycle.State.RESUMED)
            releaseRedeem.countDown()

            rule.waitUntil(10_000) {
                ShadowLooper.idleMainLooper()
                runCatching { rule.onNodeWithTag("pairing-done").fetchSemanticsNode(); true }.getOrDefault(false)
            }
            assertEquals(1, redeemDials.get())
            assertEquals(1, store.all().size)
            assertEquals(0L, DeviceKey.gate.activeHandoffAttemptId)
        }
    }

    @Test fun realApi29BackAndOrphanHomeThroughBiometricFragmentSettleAndAllowRetry() {
        enableDeviceSecure()
        val store = isolatedStore()
        val redeemDials = AtomicInteger()
        val redeemStarted = CountDownLatch(1)
        val releaseRedeem = CountDownLatch(1)

        val transport = PairingTransport { _, _, _, _, _ ->
            object : PairingConnection {
                override val hostKey = hostKeyLine
                override fun open(command: String): PairingChannel {
                    if (command.contains("phone redeem")) {
                        redeemDials.incrementAndGet()
                        redeemStarted.countDown()
                        releaseRedeem.await(10, TimeUnit.SECONDS)
                    }
                    val reply = if (command.contains("phone redeem")) {
                        """{"added":true,"phone":{"id":"real-api29-retry","name":"Phone","paired":"2026-12-26"}}""" + "\n"
                    } else {
                        """{"ok":true,"result":{"macCatalog":{"live":true}}}""" + "\n"
                    }
                    return object : PairingChannel {
                        override val stdin = ByteArrayOutputStream()
                        override val stdout = ByteArrayInputStream(reply.toByteArray())
                        override val stderr = ByteArrayInputStream(ByteArray(0))
                        override fun awaitExitStatus(timeoutMs: Long): Int = 0
                        override fun close() {}
                    }
                }
                override fun close() {}
            }
        }

        DeviceKey.gate.expireGrant()
        MainActivity.apiLevel = 29
        MainActivity.pairingTestConfig = MainActivity.PairingTestConfig(store, gatedKey(), transport, startOnAddHost = true)

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            rule.onNode(hasSetTextAction() and hasText(ctx.getString(R.string.add_code_field))).performTextInput(pairingUrl())
            rule.onNodeWithTag("add-by-text").performClick()

            // 1. Back на системном экране PIN -> RESULT_CANCELED -> PresenceNeeded, 0 инвайтов
            var launch1: org.robolectric.shadows.ShadowActivity.IntentForResult? = null
            rule.waitUntil(5_000) {
                ShadowLooper.idleMainLooper()
                if (launch1 == null) launch1 = takeNextCredentialLaunch(scenario)
                launch1 != null && DeviceKey.gate.activeHandoffAttemptId != 0L
            }
            scenario.moveToState(Lifecycle.State.CREATED)
            deliverCredentialResult(scenario, launch1!!.requestCode, Activity.RESULT_CANCELED)
            scenario.moveToState(Lifecycle.State.RESUMED)
            rule.waitUntil(10_000) {
                ShadowLooper.idleMainLooper()
                runCatching { rule.onNodeWithTag("pairing-retry").fetchSemanticsNode(); true }.getOrDefault(false)
            }
            assertEquals(0, redeemDials.get())
            assertEquals(0L, DeviceKey.gate.activeHandoffAttemptId)

            // 2. Retry (launch2 = A) -> Home без возврата onActivityResult -> orphan cleanup -> Retry работает
            rule.onNodeWithTag("pairing-retry").performClick()
            var launch2: org.robolectric.shadows.ShadowActivity.IntentForResult? = null
            rule.waitUntil(5_000) {
                ShadowLooper.idleMainLooper()
                if (launch2 == null) launch2 = takeNextCredentialLaunch(scenario)
                launch2 != null && DeviceKey.gate.activeHandoffAttemptId != 0L
            }
            scenario.moveToState(Lifecycle.State.CREATED)
            scenario.moveToState(Lifecycle.State.RESUMED)
            ShadowLooper.idleMainLooper()
            rule.waitUntil(10_000) {
                ShadowLooper.idleMainLooper()
                runCatching { rule.onNodeWithTag("pairing-retry").fetchSemanticsNode(); true }.getOrDefault(false)
            }
            assertEquals(0, redeemDials.get())
            assertEquals(0L, DeviceKey.gate.activeHandoffAttemptId)

            // 3. Повторный Retry (launch3 = B) получает НОВЫЙ requestCode; запоздавшие RESULT_OK и RESULT_CANCELED от launch2 ИГНОРИРУЮТСЯ!
            rule.onNodeWithTag("pairing-retry").performClick()
            var launch3: org.robolectric.shadows.ShadowActivity.IntentForResult? = null
            rule.waitUntil(5_000) {
                ShadowLooper.idleMainLooper()
                if (launch3 == null) launch3 = takeNextCredentialLaunch(scenario)
                launch3 != null && DeviceKey.gate.activeHandoffAttemptId != 0L
            }
            assertTrue("новый Retry обязан получить новый requestCode", launch3!!.requestCode != launch2!!.requestCode)
            scenario.moveToState(Lifecycle.State.CREATED)

            // запоздавшие результаты осиротевшей попытки A (launch2) не закрывают и не подтверждают активную B (launch3)
            deliverCredentialResult(scenario, launch2!!.requestCode, Activity.RESULT_OK)
            deliverCredentialResult(scenario, launch2!!.requestCode, Activity.RESULT_CANCELED)
            org.junit.Assert.assertFalse("поздний RESULT_OK старого requestCode не должен делать grant свежим", DeviceKey.gate.fresh())
            assertEquals(0, redeemDials.get())
            assertTrue("B должна оставаться активной в ожидании своего requestCode", DeviceKey.gate.activeHandoffAttemptId != 0L)

            // собственный RESULT_OK для launch3 завершает B
            deliverCredentialResult(scenario, launch3!!.requestCode, Activity.RESULT_OK)
            assertTrue(redeemStarted.await(5, TimeUnit.SECONDS))
            scenario.moveToState(Lifecycle.State.RESUMED)
            releaseRedeem.countDown()
            rule.waitUntil(10_000) {
                ShadowLooper.idleMainLooper()
                runCatching { rule.onNodeWithTag("pairing-done").fetchSemanticsNode(); true }.getOrDefault(false)
            }
            assertEquals(1, redeemDials.get())
            assertEquals(1, store.all().size)
        }
    }

    @Test fun api29HomeBeforeQueuedMainLaunchSuspendsAndResumesSameTransaction() {
        val store = isolatedStore()
        val redeemDials = AtomicInteger()
        val prompts = AtomicInteger()
        val promptDone = AtomicReference<(Boolean) -> Unit>()
        val kp = ecKeyPair()
        val unlockEntered = CountDownLatch(1)
        val releaseUnlock = CountDownLatch(1)
        val firstWorker = AtomicReference<Thread>()

        val key = object : PhoneKey {
            override fun unlock(abort: AbortHandle) {
                if (firstWorker.compareAndSet(null, Thread.currentThread())) {
                    unlockEntered.countDown()
                    releaseUnlock.await(5, TimeUnit.SECONDS)
                }
                DeviceKey.gate.reset()
                if (!DeviceKey.gate.hasAsker()) throw PresenceNeeded()
                if (!DeviceKey.gate.fresh() && !DeviceKey.gate.await(abort)) throw PresenceNeeded()
            }
            override fun isLiveCredentialHandoff(attemptId: Long): Boolean = DeviceKey.gate.isLiveHandoffFor(attemptId)
            override fun publicLine(comment: String) = ecOpenSsh(kp) + " " + comment
            override fun auth() = HostConnection.Auth.Key(kp)
        }
        val transport = PairingTransport { _, _, _, _, _ ->
            object : PairingConnection {
                override val hostKey = hostKeyLine
                override fun open(command: String): PairingChannel {
                    if (command.contains("phone redeem")) redeemDials.incrementAndGet()
                    val reply = if (command.contains("phone redeem")) {
                        """{"added":true,"phone":{"id":"resumed-after-home","name":"Phone","paired":"2026-12-26"}}""" + "\n"
                    } else {
                        """{"ok":true,"result":{"macCatalog":{"live":true}}}""" + "\n"
                    }
                    return object : PairingChannel {
                        override val stdin = ByteArrayOutputStream()
                        override val stdout = ByteArrayInputStream(reply.toByteArray())
                        override val stderr = ByteArrayInputStream(ByteArray(0))
                        override fun awaitExitStatus(timeoutMs: Long): Int = 0
                        override fun close() {}
                    }
                }
                override fun close() {}
            }
        }

        DeviceKey.gate.expireGrant()
        MainActivity.apiLevel = 29
        MainActivity.presencePrompt = { _, _, done ->
            prompts.incrementAndGet()
            promptDone.set(done)
        }
        MainActivity.pairingTestConfig = MainActivity.PairingTestConfig(store, key, transport, startOnAddHost = true)

        val controller = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val mainShadow = Shadows.shadowOf(android.os.Looper.getMainLooper())
            rule.onNode(hasSetTextAction() and hasText(ctx.getString(R.string.add_code_field))).performTextInput(pairingUrl())

            // кликаем «Подключить», дожидаемся входа pairing-1 в unlock, ставим Main на паузу ДО gate.await(abort)
            rule.onNodeWithTag("add-by-text").performClick()
            assertTrue(unlockEntered.await(5, TimeUnit.SECONDS))
            mainShadow.pause()
            releaseUnlock.countDown()
            val end = System.currentTimeMillis() + 5_000
            while (firstWorker.get()?.state != Thread.State.TIMED_WAITING && System.currentTimeMillis() < end) Thread.yield()

            // до исполнения enqueue на Main флаг handoff обязан быть 0!
            assertEquals("до допуска запуска на Main флаг handoff обязан быть 0", 0L, DeviceKey.gate.activeHandoffAttemptId)
            assertEquals(0, prompts.get())

            // Home (onPause -> onStop) приходит ДО исполнения поставленного в очередь Main launch:
            // сопряжение ПРИОСТАНАВЛИВАЕТСЯ (suspend), а поставленный в очередь enqueue после прогона Main ничего не открывает
            controller.pause().stop()
            mainShadow.idle()
            assertEquals("отменённый при Home queued launch не должен открывать окно", 0, prompts.get())
            assertEquals(0, redeemDials.get())

            // возврат из Home (onStart -> onResume) автоматически возобновляет ТУ ЖЕ транзакцию и открывает окно
            controller.start().resume()
            rule.waitUntil(5_000) {
                mainShadow.idle()
                prompts.get() == 1 && promptDone.get() != null
            }
            promptDone.get()(true)
            rule.waitUntil(10_000) {
                mainShadow.idle()
                runCatching { rule.onNodeWithTag("pairing-done").fetchSemanticsNode(); true }.getOrDefault(false)
            }
            assertEquals(1, prompts.get())
            assertEquals(1, redeemDials.get())
            assertEquals(1, store.all().size)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun api29UnrelatedCatalogPromptDoesNotExemptRedeemingPairingFromSuspend() {
        val store = isolatedStore()
        val redeemDials = AtomicInteger()
        val firstChannelClosed = CountDownLatch(1)
        val firstConfirmWritten = CountDownLatch(1)
        val prompts = AtomicInteger()
        val promptDone = AtomicReference<(Boolean) -> Unit>()

        val transport = PairingTransport { _, _, _, _, _ ->
            object : PairingConnection {
                override val hostKey = hostKeyLine
                override fun open(command: String): PairingChannel {
                    if (command.contains("phone redeem")) {
                        val n = redeemDials.incrementAndGet()
                        val pipeOut = PipedOutputStream()
                        val pipeIn = PipedInputStream(pipeOut, 16 * 1024)
                        val exitLatch = CountDownLatch(1)
                        val exitCode = AtomicReference<Int?>(null)
                        return object : PairingChannel {
                            override val stdin: OutputStream = object : ByteArrayOutputStream() {
                                override fun close() {
                                    if (n == 1) {
                                        pipeOut.write("""{"confirm":"123456","expires":1}""".plus("\n").toByteArray())
                                        pipeOut.flush()
                                        firstConfirmWritten.countDown()
                                    } else {
                                        Thread {
                                            pipeOut.write("""{"confirm":"654321","expires":1}""".plus("\n").toByteArray())
                                            pipeOut.write("""{"added":true,"phone":{"id":"resumed-catalog","name":"Phone","paired":"2026-12-26"}}""".plus("\n").toByteArray())
                                            pipeOut.close()
                                            exitCode.set(0)
                                            exitLatch.countDown()
                                        }.start()
                                    }
                                }
                            }
                            override val stdout: InputStream = pipeIn
                            override val stderr: InputStream = ByteArrayInputStream(ByteArray(0))
                            override fun awaitExitStatus(timeoutMs: Long): Int? {
                                exitLatch.await(timeoutMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
                                return exitCode.get()
                            }
                            override fun close() {
                                runCatching { pipeOut.close() }
                                exitLatch.countDown()
                                if (n == 1) firstChannelClosed.countDown()
                            }
                        }
                    } else {
                        val reply = """{"ok":true,"result":{"macCatalog":{"live":true}}}""" + "\n"
                        return object : PairingChannel {
                            override val stdin = ByteArrayOutputStream()
                            override val stdout = ByteArrayInputStream(reply.toByteArray())
                            override val stderr = ByteArrayInputStream(ByteArray(0))
                            override fun awaitExitStatus(timeoutMs: Long): Int = 0
                            override fun close() {}
                        }
                    }
                }
                override fun close() {}
            }
        }

        DeviceKey.gate.expireGrant()
        MainActivity.apiLevel = 29
        MainActivity.presencePrompt = { _, _, done ->
            if (prompts.incrementAndGet() == 1) {
                done(true)
            } else {
                promptDone.set(done)
            }
        }
        MainActivity.pairingTestConfig = MainActivity.PairingTestConfig(store, gatedKey(), transport, startOnAddHost = true)

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            rule.onNode(hasSetTextAction() and hasText(ctx.getString(R.string.add_code_field)))
                .performTextInput(pairingUrl(confirm = true))
            rule.onNodeWithTag("add-by-text").performClick()

            // сопряжение уже в фазе Confirming (ожидает подтверждения на маке, НЕ в своём credential handoff)
            rule.waitUntil(5_000) {
                ShadowLooper.idleMainLooper()
                firstConfirmWritten.count == 0L &&
                    runCatching { rule.onNodeWithTag("pairing-digits").fetchSemanticsNode(); true }.getOrDefault(false)
            }
            assertEquals(1, redeemDials.get())

            // посторонний запрос присутствия (например, поток каталога) открывает свой API 29 handoff
            DeviceKey.gate.expireGrant()
            val catalogThread = Thread { DeviceKey.gate.await() }.apply { start() }
            rule.waitUntil(5_000) {
                ShadowLooper.idleMainLooper()
                prompts.get() == 2 && DeviceKey.gate.activeHandoffAttemptId != 0L
            }

            // ON_STOP обязан приостановить сопряжение, потому что handoff принадлежит каталогу, а НЕ сопряжению!
            scenario.moveToState(Lifecycle.State.CREATED)
            assertTrue("чужой API 29 handoff не смеет освобождать сопряжение от suspend на ON_STOP", firstChannelClosed.await(5, TimeUnit.SECONDS))

            // завершаем посторонний запрос, возвращаемся в RESUMED -> сопряжение возобновляется и доходит до Paired
            promptDone.get()(true)
            catalogThread.join(5_000)
            scenario.moveToState(Lifecycle.State.RESUMED)
            rule.waitUntil(10_000) {
                ShadowLooper.idleMainLooper()
                runCatching { rule.onNodeWithTag("pairing-done").fetchSemanticsNode(); true }.getOrDefault(false)
            }
            assertEquals(2, redeemDials.get())
            assertEquals(1, store.all().size)
        }
    }

    @Test fun api29BiometricLockoutPromotesToRequestCodedPinAndCancelledAttemptSkipsPromotion() {
        val pinLaunches = AtomicInteger()
        val lastReqCode = AtomicInteger()
        val handoffIds = java.util.concurrent.CopyOnWriteArrayList<Long>()
        val results = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        val host = object : MainActivity.NativePromptHost {
            override fun authenticate(info: androidx.biometric.BiometricPrompt.PromptInfo) {}
            override fun cancel() {}
            override fun launchApi29Credential(title: CharSequence, subtitle: CharSequence, requestCode: Int): Boolean {
                pinLaunches.incrementAndGet()
                lastReqCode.set(requestCode)
                return true
            }
        }
        val controller = MainActivity.NativePromptController(
            isResumed = { true },
            isApi29 = { true },
            buildInfo = {
                androidx.biometric.BiometricPrompt.PromptInfo.Builder()
                    .setTitle("Unlock")
                    .setNegativeButtonText("Use PIN")
                    .build()
            },
            promptTitleAndSub = { "Unlock" to "To connect" },
            host = host,
            onHandoffChange = { handoffIds += it },
        )

        // 1. Живая попытка получает ERROR_LOCKOUT / ERROR_LOCKOUT_PERMANENT / Use PIN -> переходит на request-coded PIN
        var alive1 = true
        controller.enqueue(attemptId = 101L, isActive = { alive1 }, done = { results += it })
        controller.onNativeResult(ok = false, fallbackToApi29Pin = true)
        assertEquals("lockout/Use PIN на API 29 обязан открыть системный экран PIN", 1, pinLaunches.get())
        assertEquals(101L, handoffIds.last())
        controller.onCredentialActivityResult(lastReqCode.get(), true)
        assertEquals(listOf(true), results.toList())
        assertEquals(0L, handoffIds.last())

        // 2. Попытка отменена через Back (isActive()==false), но native teardown ещё не дошёл (cancelling==false):
        //    запоздавший callback Use PIN / lockout НЕ смеет запускать экран PIN поверх списка хостов
        var alive2 = true
        controller.enqueue(attemptId = 202L, isActive = { alive2 }, done = { results += it })
        alive2 = false // имитирует синхронный abort.markAborted() при Back до cancel()
        controller.onNativeResult(ok = false, fallbackToApi29Pin = true)
        assertEquals("отменённая попытка не смеет открывать экран PIN при promotion", 1, pinLaunches.get())
        assertEquals(listOf(true, false), results.toList())
        assertEquals(0L, handoffIds.last())
    }
}
