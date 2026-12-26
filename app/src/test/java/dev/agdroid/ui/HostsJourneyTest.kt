package dev.agdroid.ui

import android.content.Context
import android.content.Intent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.agdroid.R
import dev.agdroid.hosts.Host
import dev.agdroid.hosts.HostStore
import dev.agdroid.service.WatchService
import dev.agdroid.ssh.FakeMac
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** Путь до первого мака на настоящем MainActivity: новый пользователь не застревает, а мак не забывается одним нажатием. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class HostsJourneyTest {
    @get:Rule val rule = createEmptyComposeRule()
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val store = HostStore(ctx)
    private fun text(id: Int) = rule.onNodeWithText(ctx.getString(id), useUnmergedTree = true)

    @Test fun aFirstLaunchLeadsToAddingAHostAndBack() {
        ActivityScenario.launch(MainActivity::class.java).use {
            rule.onNodeWithTag("welcome-done").performClick()
            text(R.string.hosts_empty).assertIsDisplayed()
            text(R.string.hosts_add).performClick()
            // код не того вида не начинает сопряжение и не заводит хост: экран говорит, что не так
            rule.onNode(hasSetTextAction() and androidx.compose.ui.test.hasText(ctx.getString(R.string.add_code_field))).performTextInput("https://example.com")
            rule.onNodeWithTag("add-by-text").performClick()
            rule.waitForIdle()
            assertTrue(store.all().isEmpty())
            rule.onNodeWithTag("add-scan").assertIsDisplayed()
            rule.onNodeWithContentDescription(ctx.getString(R.string.back)).performClick()
            text(R.string.hosts_empty).assertIsDisplayed()
        }
    }

    @Test fun forgettingAMacAsksFirstAndCancelKeepsIt() {
        Welcome.done(ctx)
        // порт, где никто не слушает: строка и список сессий просто не подключатся
        val mac = Host("Mac Studio", "127.0.0.1", 1, "me", "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIExampleKeyOnly", "mac", presence = true)
        store.save(mac)
        ActivityScenario.launch(MainActivity::class.java).use {
            // единственный мак открывается сам, без касания строки в списке
            fun forget() {
                rule.onNodeWithContentDescription(ctx.getString(R.string.more)).performClick()
                text(R.string.forget).performClick()
            }
            forget()
            text(R.string.cancel).performClick()
            assertEquals(listOf(mac.name), store.all().map { it.name })
            forget()
            text(R.string.forget).performClick() // кнопка окна подтверждения: меню уже закрыто
            rule.waitForIdle()
            assertTrue(store.all().isEmpty())
            text(R.string.hosts_empty).assertIsDisplayed()
        }
    }

    @Test fun anEmptyNameGivesTheHostItsAutomaticOneBack() {
        Welcome.done(ctx)
        store.save(Host("Mac Studio", "127.0.0.1", 1, "me", "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIExampleKeyOnly", "mac", presence = true))
        ActivityScenario.launch(MainActivity::class.java).use {
            rule.onNodeWithContentDescription(ctx.getString(R.string.more)).performClick()
            text(R.string.host_rename).performClick()
            rule.onNodeWithTag("host-name-field").performTextClearance()
            rule.onNodeWithTag("host-name-save").performClick()
            rule.waitForIdle()
            assertEquals(listOf("127.0.0.1"), store.all().map { it.name })
        }
    }

    @Test fun renamingDisplayedLegacyHostPreservesUpgradedPresenceAndPhoneId() {
        Welcome.done(ctx)
        val key = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIExampleKeyOnly"
        // имитируем сохранённую pre-v10 запись без поля recordId в JSON
        ctx.getSharedPreferences("hosts", Context.MODE_PRIVATE).edit().putString(
            "hosts",
            """[{"name":"Old Mac","address":"127.0.0.1","port":1,"user":"me","hostKey":"$key","kind":"mac","presence":false}]""",
        ).commit()
        val originalId = store.all().single().recordId

        ActivityScenario.launch(MainActivity::class.java).use {
            // пока открыт экран legacy-хоста, другой экземпляр HostStore обновляет его in-place с тем же пином (сохраняя recordId)
            HostStore(ctx).commitPaired("127.0.0.1", 1, "me", notify = false) { existing ->
                Host(
                    name = existing?.name ?: "127.0.0.1",
                    address = "127.0.0.1",
                    port = 1,
                    user = "me",
                    hostKey = key,
                    kind = "mac",
                    phoneId = "upgraded-99",
                    presence = true,
                    recordId = existing?.takeIf { !it.presence && it.hostKey == key }?.recordId,
                )
            }
            rule.onNodeWithContentDescription(ctx.getString(R.string.more)).performClick()
            text(R.string.host_rename).performClick()
            rule.onNodeWithTag("host-name-field").performTextClearance()
            rule.onNodeWithTag("host-name-field").performTextInput("Studio Mac")
            rule.onNodeWithTag("host-name-save").performClick()
            rule.waitForIdle()
            val saved = HostStore(ctx).all().single()
            assertEquals("Studio Mac", saved.name)
            assertTrue("переименование со старой модели экрана не должно стирать presence", saved.presence)
            assertEquals("upgraded-99", saved.phoneId)
            assertEquals(originalId, saved.recordId)
        }
    }

    @Test fun persistedPreV10HostMigratesIdAndStaleDetailCannotRenameSamePinReplacement() {
        Welcome.done(ctx)
        val samePin = "ecdsa-sha2-nistp256 AAAAC3NzaC1lZDI1NTE5AAAAISamePinReplacementTest"
        // пишем сырой pre-v10 JSON БЕЗ поля recordId (recordId == null)
        ctx.getSharedPreferences("hosts", Context.MODE_PRIVATE).edit().putString(
            "hosts",
            """[{"name":"Old Same-Pin Mac","address":"127.0.0.1","port":1,"user":"me","hostKey":"$samePin","kind":"mac","presence":true}]""",
        ).commit()

        ActivityScenario.launch(MainActivity::class.java).use {
            val original = HostStore(ctx).all().single()
            assertEquals(null, original.recordId)

            // Forget + новое сопряжение с ТЕМ ЖЕ адресом, пользователем и ТЕМ ЖЕ пином hostKey -> получает НОВЫЙ непустой recordId
            val otherStore = HostStore(ctx)
            otherStore.remove(original)
            otherStore.commitPaired("127.0.0.1", 1, "me", notify = false) { existing ->
                assertEquals(null, existing)
                Host("Re-paired Mac", "127.0.0.1", 1, "me", samePin, "mac", phoneId = "new-phone", presence = true)
            }
            val replacement = otherStore.all().single()
            assertTrue("новая запись после Forget обязана получить непустой recordId", !replacement.recordId.isNullOrBlank())
            assertTrue(replacement.recordId != original.recordId)

            // устаревший экран HostDetail пытается переименовать -> новая запись не затронута, экран уходит к списку хостов
            rule.onNodeWithContentDescription(ctx.getString(R.string.more)).performClick()
            text(R.string.host_rename).performClick()
            rule.onNodeWithTag("host-name-field").performTextClearance()
            rule.onNodeWithTag("host-name-field").performTextInput("Stale Rename")
            rule.onNodeWithTag("host-name-save").performClick()
            rule.waitForIdle()

            val live = HostStore(ctx).all().single()
            assertEquals("Re-paired Mac", live.name)
            assertEquals("new-phone", live.phoneId)
            assertEquals(replacement.recordId, live.recordId)
        }
    }

    private fun withMac(block: (FakeMac, Host) -> Unit) = withMac(rule, ctx, block)
    private fun waitFor(text: String) = rule.waitUntil(10_000) { rule.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty() }

    @Test fun aTapOnAnEndedSessionSaysWhyItDidNotOpen() = withMac { mac, host ->
        val id = "38B510D1-2C4F-4686-8AA0-72052852E8B9"
        val window = "7AD05211-9E89-434B-BA33-41F431BE096D"
        val changed = """{"frame":{"epoch":"D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity","kind":"session.changed","rev":3,"session":{"id":"$id","lifecycle":"ended","name":"build","primary":"","shown":false}},"kind":"catalog.window","window":"$window"}"""
        ActivityScenario.launch(MainActivity::class.java).use {
            mac.catalogOut!!(changed)
            waitFor(ctx.getString(R.string.status_ended))
            rule.onNodeWithTag("session:$id").performClick()
            waitFor(ctx.getString(R.string.session_ended_on, "build", host.name))
            rule.onNodeWithTag("outcome-ok").performClick()
            rule.onNodeWithTag("session:$id").assertIsDisplayed()
        }
    }

    @Test fun aNotificationOfASessionThatIsGoneSaysSo() = withMac { _, host ->
        val tap = Intent(ctx, MainActivity::class.java)
            .putExtra(WatchService.EXTRA_HOST, "${host.user}@${host.address}:${host.port}").putExtra(WatchService.EXTRA_SESSION, "NOT-THERE")
        ActivityScenario.launch<MainActivity>(tap).use { waitFor(ctx.getString(R.string.session_not_listed)) }
    }

    // ответ одного мака не остаётся над другим, открытым из уведомления: его приняли бы за ответ второго
    @Test fun anAnswerOfOneHostIsNotShownOverAnother() = withMac { _, host ->
        val other = host.copy(name = "Mac mini", port = 1)
        store.save(other)
        fun tap(h: Host) = Intent(ctx, MainActivity::class.java)
            .putExtra(WatchService.EXTRA_HOST, "${h.user}@${h.address}:${h.port}").putExtra(WatchService.EXTRA_SESSION, "NOT-THERE")
        ActivityScenario.launch<MainActivity>(tap(host)).use { scenario ->
            waitFor(ctx.getString(R.string.session_not_listed))
            scenario.onActivity { InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(it, tap(other)) }
            waitFor(other.name)
            rule.onNodeWithTag("outcome-ok").assertDoesNotExist()
        }
    }

    @Test fun staleHostDetailRenameDoesNotOverwriteDifferentPinReplacement() {
        Welcome.done(ctx)
        val key1 = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIExampleKeyOne111"
        val key2 = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIExampleKeyTwo222"
        store.save(Host("Old Mac", "127.0.0.1", 1, "me", key1, "mac", presence = true, recordId = "rec-1"))
        ActivityScenario.launch(MainActivity::class.java).use {
            // другой экземпляр заменил хост на том же адресе новым пином и recordId
            val otherStore = HostStore(ctx)
            otherStore.remove(otherStore.all().single())
            otherStore.save(Host("Replaced Mac", "127.0.0.1", 1, "me", key2, "mac", presence = true, recordId = "rec-2"), notify = false)

            rule.onNodeWithContentDescription(ctx.getString(R.string.more)).performClick()
            text(R.string.host_rename).performClick()
            rule.onNodeWithTag("host-name-field").performTextClearance()
            rule.onNodeWithTag("host-name-field").performTextInput("Stale Name")
            rule.onNodeWithTag("host-name-save").performClick()
            rule.waitForIdle()

            val saved = HostStore(ctx).all().single()
            assertEquals("Replaced Mac", saved.name)
            assertEquals(key2, saved.hostKey)
            assertEquals("rec-2", saved.recordId)
        }
    }

    private fun testPairingUrl(hostFp: String): String {
        val seed = ByteArray(32) { (it * 5 + 3).toByte() }
        fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")
        return "agterm://host?h=198.51.100.2&p=2222&u=tester&fp=${enc(hostFp)}&k=${enc(java.util.Base64.getEncoder().encodeToString(seed))}"
    }

    private fun stubPairingTransport(hostKeyLine: String, redeemDials: java.util.concurrent.atomic.AtomicInteger) =
        dev.agdroid.hosts.PairingTransport { _, _, _, _, _ ->
            object : dev.agdroid.hosts.PairingConnection {
                override val hostKey: String = hostKeyLine
                override fun open(command: String): dev.agdroid.hosts.PairingChannel {
                    if (command.contains("phone redeem")) redeemDials.incrementAndGet()
                    val reply = if (command.contains("phone redeem")) {
                        """{"added":true,"phone":{"id":"api29-ok","name":"Phone","paired":"2026-12-26"}}""" + "\n"
                    } else {
                        """{"ok":true,"result":{"macCatalog":{"live":true}}}""" + "\n"
                    }
                    return object : dev.agdroid.hosts.PairingChannel {
                        override val stdin = java.io.ByteArrayOutputStream()
                        override val stdout = java.io.ByteArrayInputStream(reply.toByteArray())
                        override val stderr = java.io.ByteArrayInputStream(ByteArray(0))
                        override fun awaitExitStatus(timeoutMs: Long): Int = 0
                        override fun close() {}
                    }
                }
                override fun close() {}
            }
        }

    @Test fun api29CredentialHandoffSurvivesOnStopAndCompletesSinglePairingAttempt() {
        val hostPub = ByteArray(65) { (it + 7).toByte() }
        val hostKeyLine = "ecdsa-sha2-nistp256 " + java.util.Base64.getEncoder().encodeToString(hostPub)
        val hostFp = dev.agdroid.core.Remote.fingerprint(hostPub)
        val kp = dev.agdroid.ssh.ecKeyPair()
        val redeemDials = java.util.concurrent.atomic.AtomicInteger()
        val prompts = java.util.concurrent.atomic.AtomicInteger()
        val promptShown = java.util.concurrent.CountDownLatch(1)
        val promptDone = java.util.concurrent.atomic.AtomicReference<(Boolean) -> Unit>()
        val usedLegacyCredential = java.util.concurrent.atomic.AtomicBoolean(false)
        val prefsName = "hosts-api29-ok-" + java.util.UUID.randomUUID().toString().take(8)
        val isolatedStore = HostStore(ctx, prefsName, onSync = {})

        val gatedKey = object : dev.agdroid.hosts.PhoneKey {
            override fun unlock(abort: dev.agdroid.ssh.AbortHandle) {
                dev.agdroid.ssh.DeviceKey.gate.reset()
                if (!dev.agdroid.ssh.DeviceKey.gate.hasAsker()) throw dev.agdroid.ssh.PresenceNeeded()
                if (!dev.agdroid.ssh.DeviceKey.gate.fresh() && !dev.agdroid.ssh.DeviceKey.gate.await(abort)) {
                    throw dev.agdroid.ssh.PresenceNeeded()
                }
            }
            override fun isLiveCredentialHandoff(attemptId: Long): Boolean =
                dev.agdroid.ssh.DeviceKey.gate.isLiveHandoffFor(attemptId)
            override fun publicLine(comment: String) = dev.agdroid.ssh.ecOpenSsh(kp) + " " + comment
            override fun auth() = dev.agdroid.ssh.HostConnection.Auth.Key(kp)
        }

        val redeemStarted = java.util.concurrent.CountDownLatch(1)
        val releaseRedeem = java.util.concurrent.CountDownLatch(1)
        val gatedTransport = dev.agdroid.hosts.PairingTransport { _, _, _, _, _ ->
            object : dev.agdroid.hosts.PairingConnection {
                override val hostKey: String = hostKeyLine
                override fun open(command: String): dev.agdroid.hosts.PairingChannel {
                    if (command.contains("phone redeem")) {
                        redeemDials.incrementAndGet()
                        redeemStarted.countDown()
                        releaseRedeem.await(10, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    val reply = if (command.contains("phone redeem")) {
                        """{"added":true,"phone":{"id":"api29-ok","name":"Phone","paired":"2026-12-26"}}""" + "\n"
                    } else {
                        """{"ok":true,"result":{"macCatalog":{"live":true}}}""" + "\n"
                    }
                    return object : dev.agdroid.hosts.PairingChannel {
                        override val stdin = java.io.ByteArrayOutputStream()
                        override val stdout = java.io.ByteArrayInputStream(reply.toByteArray())
                        override val stderr = java.io.ByteArrayInputStream(ByteArray(0))
                        override fun awaitExitStatus(timeoutMs: Long): Int = 0
                        override fun close() {}
                    }
                }
                override fun close() {}
            }
        }

        try {
            dev.agdroid.ssh.DeviceKey.gate.expireGrant()
            MainActivity.apiLevel = 29
            MainActivity.presencePrompt = { _, info, done ->
                @Suppress("DEPRECATION")
                usedLegacyCredential.set(info.isDeviceCredentialAllowed)
                prompts.incrementAndGet()
                promptDone.set(done)
                promptShown.countDown()
            }
            MainActivity.pairingTestConfig = MainActivity.PairingTestConfig(
                store = isolatedStore,
                key = gatedKey,
                transport = gatedTransport,
                startOnAddHost = true,
            )

            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                rule.onNode(hasSetTextAction() and hasText(ctx.getString(R.string.add_code_field)))
                    .performTextInput(testPairingUrl(hostFp))
                rule.onNodeWithTag("add-by-text").performClick()
                rule.waitUntil(5_000) {
                    org.robolectric.shadows.ShadowLooper.idleMainLooper()
                    prompts.get() == 1 && promptDone.get() != null
                }
                assertTrue("на API 29 должен использоваться legacy device credential", usedLegacyCredential.get())
                assertTrue("флаг системного credential handoff должен быть поднят", dev.agdroid.ssh.DeviceKey.gate.activeHandoffAttemptId != 0L)

                // API 29 полноэкранный ConfirmDeviceCredentialActivity уводит MainActivity в ON_STOP
                scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
                assertTrue("handoff не должен отменяться на ON_STOP", dev.agdroid.ssh.DeviceKey.gate.activeHandoffAttemptId != 0L)
                assertEquals(0, redeemDials.get())

                // пользователь вводит правильный PIN -> onActivityResult доставляет успех, та же попытка идёт в redeem, затем MainActivity возвращается в RESUMED
                promptDone.get()(true)
                assertTrue("та же попытка должна сразу перейти к redeem после PIN", redeemStarted.await(5, java.util.concurrent.TimeUnit.SECONDS))
                scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
                releaseRedeem.countDown()
                rule.waitUntil(10_000) {
                    runCatching { rule.onNodeWithTag("pairing-done").fetchSemanticsNode(); true }.getOrDefault(false)
                }

                assertEquals("та же единственная попытка обязана завершиться без повторного окна", 1, prompts.get())
                assertEquals(1, redeemDials.get())
                assertEquals(1, isolatedStore.all().size)
                assertEquals(0L, dev.agdroid.ssh.DeviceKey.gate.activeHandoffAttemptId)
            }
        } finally {
            MainActivity.apiLevel = android.os.Build.VERSION.SDK_INT
            MainActivity.pairingTestConfig = null
            MainActivity.presencePrompt = null
            dev.agdroid.ssh.DeviceKey.gate.activeHandoffAttemptId = 0L
            ctx.getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    @Test fun api29CredentialHandoffBackAndOrphanHomeSettleCleanlyAndAllowRetry() {
        val hostPub = ByteArray(65) { (it + 11).toByte() }
        val hostKeyLine = "ecdsa-sha2-nistp256 " + java.util.Base64.getEncoder().encodeToString(hostPub)
        val hostFp = dev.agdroid.core.Remote.fingerprint(hostPub)
        val kp = dev.agdroid.ssh.ecKeyPair()
        val redeemDials = java.util.concurrent.atomic.AtomicInteger()
        val prompts = java.util.concurrent.atomic.AtomicInteger()
        val promptQueue = java.util.concurrent.LinkedBlockingQueue<(Boolean) -> Unit>()
        val prefsName = "hosts-api29-back-home-" + java.util.UUID.randomUUID().toString().take(8)
        val isolatedStore = HostStore(ctx, prefsName, onSync = {})

        val gatedKey = object : dev.agdroid.hosts.PhoneKey {
            override fun unlock(abort: dev.agdroid.ssh.AbortHandle) {
                dev.agdroid.ssh.DeviceKey.gate.reset()
                if (!dev.agdroid.ssh.DeviceKey.gate.hasAsker()) throw dev.agdroid.ssh.PresenceNeeded()
                if (!dev.agdroid.ssh.DeviceKey.gate.fresh() && !dev.agdroid.ssh.DeviceKey.gate.await(abort)) {
                    throw dev.agdroid.ssh.PresenceNeeded()
                }
            }
            override fun isLiveCredentialHandoff(attemptId: Long): Boolean =
                dev.agdroid.ssh.DeviceKey.gate.isLiveHandoffFor(attemptId)
            override fun publicLine(comment: String) = dev.agdroid.ssh.ecOpenSsh(kp) + " " + comment
            override fun auth() = dev.agdroid.ssh.HostConnection.Auth.Key(kp)
        }

        try {
            dev.agdroid.ssh.DeviceKey.gate.expireGrant()
            MainActivity.apiLevel = 29
            MainActivity.presencePrompt = { _, _, done ->
                prompts.incrementAndGet()
                promptQueue.put(done)
            }
            MainActivity.pairingTestConfig = MainActivity.PairingTestConfig(
                store = isolatedStore,
                key = gatedKey,
                transport = stubPairingTransport(hostKeyLine, redeemDials),
                startOnAddHost = true,
            )

            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                rule.onNode(hasSetTextAction() and hasText(ctx.getString(R.string.add_code_field)))
                    .performTextInput(testPairingUrl(hostFp))
                rule.onNodeWithTag("add-by-text").performClick()

                // 1. Back на системном экране PIN: ON_STOP -> done(false) -> RESUMED -> PresenceNeeded, 0 инвайтов
                rule.waitUntil(5_000) {
                    org.robolectric.shadows.ShadowLooper.idleMainLooper()
                    prompts.get() == 1 && promptQueue.isNotEmpty()
                }
                val done1 = promptQueue.poll()!!
                scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
                done1(false)
                scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
                rule.waitUntil(10_000) {
                    org.robolectric.shadows.ShadowLooper.idleMainLooper()
                    runCatching { rule.onNodeWithTag("pairing-retry").fetchSemanticsNode(); true }.getOrDefault(false)
                }
                assertEquals(0, redeemDials.get())
                assertEquals(0L, dev.agdroid.ssh.DeviceKey.gate.activeHandoffAttemptId)

                // 2. Retry -> Home (осиротевший handoff без onActivityResult): ON_STOP -> RESUMED -> очистка в очереди Main
                rule.onNodeWithTag("pairing-retry").performClick()
                rule.waitUntil(5_000) {
                    org.robolectric.shadows.ShadowLooper.idleMainLooper()
                    prompts.get() == 2 && promptQueue.isNotEmpty()
                }
                assertTrue(promptQueue.poll() != null)
                assertEquals(2, prompts.get())
                scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
                scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
                org.robolectric.shadows.ShadowLooper.idleMainLooper()
                rule.waitForIdle()
                rule.waitUntil(10_000) {
                    org.robolectric.shadows.ShadowLooper.idleMainLooper()
                    runCatching { rule.onNodeWithTag("pairing-retry").fetchSemanticsNode(); true }.getOrDefault(false)
                }
                assertEquals(0, redeemDials.get())
                assertEquals(0L, dev.agdroid.ssh.DeviceKey.gate.activeHandoffAttemptId)

                // 3. Повторный Retry получает свежее окно и при подтверждении завершает сопряжение
                rule.onNodeWithTag("pairing-retry").performClick()
                rule.waitUntil(5_000) {
                    org.robolectric.shadows.ShadowLooper.idleMainLooper()
                    prompts.get() == 3 && promptQueue.isNotEmpty()
                }
                val done3 = promptQueue.poll()!!
                assertEquals(3, prompts.get())
                done3(true)
                rule.waitUntil(10_000) {
                    runCatching { rule.onNodeWithTag("pairing-done").fetchSemanticsNode(); true }.getOrDefault(false)
                }
                assertEquals(1, redeemDials.get())
                assertEquals(1, isolatedStore.all().size)
            }
        } finally {
            MainActivity.apiLevel = android.os.Build.VERSION.SDK_INT
            MainActivity.pairingTestConfig = null
            MainActivity.presencePrompt = null
            dev.agdroid.ssh.DeviceKey.gate.activeHandoffAttemptId = 0L
            ctx.getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    @Test fun backBeforeMainPromptLaunchPreventsBiometricPromptFromOpening() {
        val prompts = java.util.concurrent.atomic.AtomicInteger()
        try {
            dev.agdroid.ssh.DeviceKey.gate.expireGrant()
            MainActivity.presencePrompt = { _, _, done ->
                prompts.incrementAndGet()
                done(true)
            }
            Welcome.done(ctx)
            ActivityScenario.launch(MainActivity::class.java).use {
                assertTrue(dev.agdroid.ssh.DeviceKey.gate.hasAsker())
                val mainShadow = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                mainShadow.pause()
                val abort = dev.agdroid.ssh.AbortHandle()
                val doneLatch = java.util.concurrent.CountDownLatch(1)
                val outcome = java.util.concurrent.atomic.AtomicBoolean(true)
                val worker = Thread {
                    outcome.set(dev.agdroid.ssh.DeviceKey.gate.await(abort))
                    doneLatch.countDown()
                }.apply { start() }

                // ждём, пока scopedAsker поставит runOnUiThread в очередь Main (сам Main сейчас на паузе)
                val end = System.currentTimeMillis() + 5_000
                while (worker.state != Thread.State.TIMED_WAITING && System.currentTimeMillis() < end) Thread.yield()

                // Back отменяет попытку ДО того, как Main выполнит runOnUiThread
                abort.abort()
                assertTrue(doneLatch.await(5, java.util.concurrent.TimeUnit.SECONDS))
                org.junit.Assert.assertFalse(outcome.get())

                // теперь Main прогоняет очередь: isActive() == false -> окно не открывается
                mainShadow.idle()
                assertEquals("отменённый до запуска на Main запрос не смеет открыть окно", 0, prompts.get())
            }
        } finally {
            MainActivity.presencePrompt = null
        }
    }

    // имитация общего Activity-слота AndroidX Biometric (один callback/cancel на Activity):
    // запоздавшая отмена и терминальный ответ A, пришедшие после постановки B в очередь, никогда не закрывают и не подтверждают B
    @Test fun delayedCancelAndTerminalResultOfOldNativePromptNeverSettleQueuedAttemptB() {
        val authLaunches = java.util.concurrent.atomic.AtomicInteger()
        val cancelCalls = java.util.concurrent.atomic.AtomicInteger()
        val inFlight = java.util.concurrent.atomic.AtomicBoolean(false)
        val deliverNativeResult = java.util.concurrent.atomic.AtomicReference<(Boolean) -> Unit>()
        try {
            dev.agdroid.ssh.DeviceKey.gate.expireGrant()
            MainActivity.nativePromptHostFactory = { _, onResult ->
                deliverNativeResult.set { ok ->
                    inFlight.set(false)
                    onResult(ok)
                }
                object : MainActivity.NativePromptHost {
                    override fun authenticate(info: androidx.biometric.BiometricPrompt.PromptInfo) {
                        assertTrue("запрещено запускать B в общем слоте AndroidX до терминального ответа A", inFlight.compareAndSet(false, true))
                        authLaunches.incrementAndGet()
                    }
                    override fun cancel() {
                        cancelCalls.incrementAndGet()
                    }
                }
            }
            Welcome.done(ctx)
            ActivityScenario.launch(MainActivity::class.java).use {
                val mainShadow = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())

                // 1. Запускаем попытку A -> она занимает единственный нативный слот
                val abortA = dev.agdroid.ssh.AbortHandle()
                val doneA = java.util.concurrent.CountDownLatch(1)
                val outA = java.util.concurrent.atomic.AtomicBoolean(true)
                Thread {
                    outA.set(dev.agdroid.ssh.DeviceKey.gate.await(abortA))
                    doneA.countDown()
                }.start()
                rule.waitUntil(5_000) { mainShadow.idle(); authLaunches.get() == 1 }

                // 2. Отменяем A -> контроллер вызывает host.cancel(), но терминальный ответ AndroidX для A ещё в полёте
                abortA.abort()
                assertTrue(doneA.await(5, java.util.concurrent.TimeUnit.SECONDS))
                org.junit.Assert.assertFalse(outA.get())
                mainShadow.idle()
                assertEquals(1, cancelCalls.get())
                assertTrue(inFlight.get())

                // 3. Запускаем попытку B, пока терминальный ответ A ещё не пришёл: B ждёт в очереди, НЕ перезаписывая слот
                val abortB = dev.agdroid.ssh.AbortHandle()
                val doneB = java.util.concurrent.CountDownLatch(1)
                val outB = java.util.concurrent.atomic.AtomicBoolean(false)
                val tB = Thread {
                    outB.set(dev.agdroid.ssh.DeviceKey.gate.await(abortB))
                    doneB.countDown()
                }.apply { start() }
                val waitEnd = System.currentTimeMillis() + 5_000
                while (tB.state != Thread.State.TIMED_WAITING && System.currentTimeMillis() < waitEnd) Thread.yield()
                mainShadow.idle()
                assertEquals("B не должен запускаться в общем слоте до терминального результата A", 1, authLaunches.get())

                // 4. Приходит уже поставленный в очередь терминальный onAuthenticationSucceeded от A:
                //    он съедается отменённым A (grant не свежий, B не завершён!) и ТОЛЬКО ТЕПЕРЬ запускается B
                deliverNativeResult.get()(true)
                mainShadow.idle()
                org.junit.Assert.assertFalse("терминальный успех A не смеет публиковать grant", dev.agdroid.ssh.DeviceKey.gate.fresh())
                org.junit.Assert.assertFalse("терминальный успех A не смеет завершать B", doneB.await(50, java.util.concurrent.TimeUnit.MILLISECONDS))
                assertEquals("после терминального ответа A должен запуститься B", 2, authLaunches.get())
                assertEquals("поздняя отмена A не должна трогать B", 1, cancelCalls.get())

                // 5. B требует СВОЕГО собственного ответа
                deliverNativeResult.get()(true)
                mainShadow.idle()
                assertTrue(doneB.await(5, java.util.concurrent.TimeUnit.SECONDS))
                assertTrue(outB.get())
                assertTrue(dev.agdroid.ssh.DeviceKey.gate.fresh())
            }
        } finally {
            MainActivity.nativePromptHostFactory = null
            MainActivity.presencePrompt = null
            dev.agdroid.ssh.DeviceKey.gate.activeHandoffAttemptId = 0L
        }
    }

    @Test fun uiBackAndHomeDuringBlockedStoreLockReturnImmediatelyOnMain() {
        val hostPub = ByteArray(65) { (it + 41).toByte() }
        val hostKeyLine = "ecdsa-sha2-nistp256 " + java.util.Base64.getEncoder().encodeToString(hostPub)
        val hostFp = dev.agdroid.core.Remote.fingerprint(hostPub)
        val kp = dev.agdroid.ssh.ecKeyPair()
        val simpleKey = object : dev.agdroid.hosts.PhoneKey {
            override fun publicLine(comment: String) = dev.agdroid.ssh.ecOpenSsh(kp) + " " + comment
            override fun auth() = dev.agdroid.ssh.HostConnection.Auth.Key(kp)
        }

        // 1. UI Back во время ожидания commitPaired на заблокированном storeLock: Main возвращается мгновенно, 0 хостов сохранено
        val storeLock1 = Any()
        val list1 = mutableListOf<Host>()
        val waitingCommit1 = java.util.concurrent.CountDownLatch(1)
        val commitReturned1 = java.util.concurrent.CountDownLatch(1)
        val redeemReached1 = java.util.concurrent.CountDownLatch(1)
        val releaseRedeem1 = java.util.concurrent.CountDownLatch(1)
        val blockingStore1 = object : dev.agdroid.hosts.HostRegistry {
            override fun all(): List<Host> = synchronized(storeLock1) { list1.toList() }
            override fun save(host: Host) {
                synchronized(storeLock1) {
                    val at = list1.indexOfFirst { it.address.equals(host.address, true) && it.port == host.port && it.user == host.user }
                    if (at < 0) list1 += host else list1[at] = host
                }
            }
            override fun remove(host: Host) { synchronized(storeLock1) { list1 -= host } }
            override fun commitPaired(
                address: String,
                port: Int,
                user: String,
                notify: Boolean,
                build: (existing: Host?) -> Host?,
            ): dev.agdroid.hosts.CommitResult {
                waitingCommit1.countDown()
                return synchronized(storeLock1) {
                    val host = build(null) ?: return@synchronized dev.agdroid.hosts.CommitResult.Aborted
                    list1 += host
                    dev.agdroid.hosts.CommitResult.Saved(host)
                }.also { commitReturned1.countDown() }
            }
        }
        val gatedRedeemTransport1 = dev.agdroid.hosts.PairingTransport { _, _, _, _, _ ->
            object : dev.agdroid.hosts.PairingConnection {
                override val hostKey = hostKeyLine
                override fun open(command: String): dev.agdroid.hosts.PairingChannel {
                    if (command.contains("phone redeem")) {
                        redeemReached1.countDown()
                        releaseRedeem1.await(10, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    val reply = if (command.contains("phone redeem")) {
                        """{"added":true,"phone":{"id":"cancel-ui-back","name":"Phone","paired":"2026-12-26"}}""" + "\n"
                    } else {
                        """{"ok":true,"result":{"macCatalog":{"live":true}}}""" + "\n"
                    }
                    return object : dev.agdroid.hosts.PairingChannel {
                        override val stdin = java.io.ByteArrayOutputStream()
                        override val stdout = java.io.ByteArrayInputStream(reply.toByteArray())
                        override val stderr = java.io.ByteArrayInputStream(ByteArray(0))
                        override fun awaitExitStatus(timeoutMs: Long): Int = 0
                        override fun close() {}
                    }
                }
                override fun close() {}
            }
        }

        try {
            MainActivity.pairingTestConfig = MainActivity.PairingTestConfig(
                store = blockingStore1,
                key = simpleKey,
                transport = gatedRedeemTransport1,
                startOnAddHost = true,
            )
            ActivityScenario.launch(MainActivity::class.java).use {
                rule.onNode(hasSetTextAction() and hasText(ctx.getString(R.string.add_code_field)))
                    .performTextInput(testPairingUrl(hostFp))
                rule.onNodeWithTag("add-by-text").performClick()
                assertTrue(redeemReached1.await(5, java.util.concurrent.TimeUnit.SECONDS))

                // захватываем storeLock1 ДО commitPaired, затем отпускаем redeem -> поток сопряжения встаёт перед commitPaired
                val holdLock1 = java.util.concurrent.CountDownLatch(1)
                val lockHeld1 = java.util.concurrent.CountDownLatch(1)
                Thread {
                    synchronized(storeLock1) {
                        lockHeld1.countDown()
                        holdLock1.await(10, java.util.concurrent.TimeUnit.SECONDS)
                    }
                }.start()
                assertTrue(lockHeld1.await(5, java.util.concurrent.TimeUnit.SECONDS))
                releaseRedeem1.countDown()
                assertTrue(waitingCommit1.await(5, java.util.concurrent.TimeUnit.SECONDS))

                // жмём Back в UI MainActivity ПОКА storeLock1 всё ещё удерживается: Main не виснет на store.all()!
                rule.onNodeWithContentDescription(ctx.getString(R.string.back)).performClick()
                rule.waitForIdle()
                text(R.string.hosts_empty).assertIsDisplayed()

                // отпускаем storeLock1 -> отменённый commit ничего не записывает
                holdLock1.countDown()
                assertTrue(commitReturned1.await(5, java.util.concurrent.TimeUnit.SECONDS))
                assertTrue(blockingStore1.all().isEmpty())
            }
        } finally {
            MainActivity.pairingTestConfig = null
        }

        // 2. UI ON_STOP (Home) во время version-проба при удержанном storeLock: ON_STOP не блокирует Main в findMatching()
        val storeLock2 = Any()
        val list2 = mutableListOf<Host>()
        val probeEntered = java.util.concurrent.CountDownLatch(1)
        val releaseProbe = java.util.concurrent.CountDownLatch(1)
        val blockingStore2 = object : dev.agdroid.hosts.HostRegistry {
            override fun all(): List<Host> = synchronized(storeLock2) { list2.toList() }
            override fun findMatching(host: Host): Host? = synchronized(storeLock2) {
                list2.firstOrNull { it.hostKey == host.hostKey && it.recordId == host.recordId }
            }
            override fun save(host: Host) { synchronized(storeLock2) { list2 += host } }
            override fun remove(host: Host) { synchronized(storeLock2) { list2 -= host } }
            override fun commitPaired(
                address: String,
                port: Int,
                user: String,
                notify: Boolean,
                build: (existing: Host?) -> Host?,
            ): dev.agdroid.hosts.CommitResult = synchronized(storeLock2) {
                val host = build(null) ?: return@synchronized dev.agdroid.hosts.CommitResult.Aborted
                list2 += host
                dev.agdroid.hosts.CommitResult.Saved(host)
            }
        }
        val slowProbeTransport = dev.agdroid.hosts.PairingTransport { _, _, _, _, _ ->
            object : dev.agdroid.hosts.PairingConnection {
                override val hostKey = hostKeyLine
                override fun open(command: String): dev.agdroid.hosts.PairingChannel {
                    if (command.contains("version")) {
                        probeEntered.countDown()
                        releaseProbe.await(10, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    val reply = if (command.contains("phone redeem")) {
                        """{"added":true,"phone":{"id":"home-off-main","name":"Phone","paired":"2026-12-26"}}""" + "\n"
                    } else {
                        """{"ok":true,"result":{"macCatalog":{"live":true}}}""" + "\n"
                    }
                    return object : dev.agdroid.hosts.PairingChannel {
                        override val stdin = java.io.ByteArrayOutputStream()
                        override val stdout = java.io.ByteArrayInputStream(reply.toByteArray())
                        override val stderr = java.io.ByteArrayInputStream(ByteArray(0))
                        override fun awaitExitStatus(timeoutMs: Long): Int = 0
                        override fun close() {}
                    }
                }
                override fun close() {}
            }
        }

        try {
            MainActivity.pairingTestConfig = MainActivity.PairingTestConfig(
                store = blockingStore2,
                key = simpleKey,
                transport = slowProbeTransport,
                startOnAddHost = true,
            )
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                rule.onNode(hasSetTextAction() and hasText(ctx.getString(R.string.add_code_field)))
                    .performTextInput(testPairingUrl(hostFp))
                rule.onNodeWithTag("add-by-text").performClick()
                assertTrue(probeEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))

                // удерживаем storeLock2 и уходим в ON_STOP (Home): ON_STOP завершается немедленно ДО отпускания storeLock2
                val holdLock2 = java.util.concurrent.CountDownLatch(1)
                val lockHeld2 = java.util.concurrent.CountDownLatch(1)
                Thread {
                    synchronized(storeLock2) {
                        lockHeld2.countDown()
                        holdLock2.await(10, java.util.concurrent.TimeUnit.SECONDS)
                    }
                }.start()
                assertTrue(lockHeld2.await(5, java.util.concurrent.TimeUnit.SECONDS))

                scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
                // отпускаем storeLock2 и возвращаемся -> сохранённый хост остаётся в Paired с kind="unknown"
                holdLock2.countDown()
                scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
                rule.waitUntil(5_000) {
                    runCatching { rule.onNodeWithTag("pairing-done").fetchSemanticsNode(); true }.getOrDefault(false)
                }
                assertEquals("unknown", blockingStore2.all().single().kind)
                releaseProbe.countDown()
            }
        } finally {
            MainActivity.pairingTestConfig = null
        }
    }

    @Test fun delayedBackRefreshDoesNotRestoreRemovedHost() {
        Welcome.done(ctx)
        val host = Host("Studio Mac", "127.0.0.1", 1, "me", "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIExampleKeyOnly", "mac", presence = true, recordId = "rec-del-1")
        val list = mutableListOf(host)
        val backRefreshEntered = java.util.concurrent.CountDownLatch(1)
        val releaseBackRefresh = java.util.concurrent.CountDownLatch(1)
        val allCalls = java.util.concurrent.atomic.AtomicInteger()
        val staleSnapshotStore = object : dev.agdroid.hosts.HostRegistry {
            override fun all(): List<Host> {
                val snapshot = synchronized(list) { list.toList() }
                if (Thread.currentThread().name == "hosts-refresh" && allCalls.incrementAndGet() == 1) {
                    // фоновый снимок от Back прочитал host ДО удаления, но доставится на Main ПОСЛЕ удаления
                    backRefreshEntered.countDown()
                    releaseBackRefresh.await(10, java.util.concurrent.TimeUnit.SECONDS)
                }
                return snapshot
            }
            override fun save(host: Host) { synchronized(list) { list += host } }
            override fun remove(host: Host) { synchronized(list) { list -= host } }
        }

        try {
            MainActivity.pairingTestConfig = MainActivity.PairingTestConfig(
                store = staleSnapshotStore,
                key = object : dev.agdroid.hosts.PhoneKey {
                    override fun publicLine(comment: String) = ""
                    override fun auth() = error("unused")
                },
                transport = dev.agdroid.hosts.PairingTransport { _, _, _, _, _ -> error("unused") },
                startOnAddHost = false,
            )
            ActivityScenario.launch(MainActivity::class.java).use {
                // единственный хост открыт сразу (HostDetail): жмём Back -> стартует фоновый hosts-refresh со снимком [host]
                rule.onNodeWithContentDescription(ctx.getString(R.string.back)).performClick()
                assertTrue(backRefreshEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))

                // снова открываем host со списка и удаляем его (onRemoved -> setHosts([]) продвигает hostsRefreshSeq)
                rule.onNodeWithText("Studio Mac").performClick()
                rule.onNodeWithContentDescription(ctx.getString(R.string.more)).performClick()
                text(R.string.forget).performClick()
                text(R.string.forget).performClick()
                rule.waitForIdle()
                text(R.string.hosts_empty).assertIsDisplayed()

                // отпускаем старый фоновый снимок [host] -> он обязан быть отброшен, удалённый хост не возвращается!
                releaseBackRefresh.countDown()
                val end = System.currentTimeMillis() + 3_000
                while (Thread.getAllStackTraces().keys.any { it.name == "hosts-refresh" && it.isAlive } && System.currentTimeMillis() < end) {
                    org.robolectric.shadows.ShadowLooper.idleMainLooper()
                    Thread.yield()
                }
                org.robolectric.shadows.ShadowLooper.idleMainLooper()
                rule.waitForIdle()
                text(R.string.hosts_empty).assertIsDisplayed()
                assertTrue(staleSnapshotStore.all().isEmpty())
            }
        } finally {
            MainActivity.pairingTestConfig = null
        }
    }

    @Test fun foregroundResumeRetriesHostStoreSyncRejectedInBackground() {
        val prefsName = "hosts-pending-sync-" + java.util.UUID.randomUUID().toString().take(8)
        val syncAttempts = java.util.concurrent.atomic.AtomicInteger()
        val failFirst = java.util.concurrent.atomic.AtomicBoolean(true)
        val isolatedStore = HostStore(ctx, prefsName, onSync = {
            syncAttempts.incrementAndGet()
            if (failFirst.compareAndSet(true, false)) {
                throw IllegalStateException("ForegroundServiceStartNotAllowedException")
            }
        })
        try {
            Welcome.done(ctx)
            // имитируем отклонённый фоновый запуск WatchService при сохранении хоста
            runCatching { isolatedStore.sync() }
            assertEquals(1, syncAttempts.get())

            MainActivity.pairingTestConfig = MainActivity.PairingTestConfig(
                store = isolatedStore,
                key = object : dev.agdroid.hosts.PhoneKey {
                    override fun publicLine(comment: String) = ""
                    override fun auth() = error("unused")
                },
                transport = dev.agdroid.hosts.PairingTransport { _, _, _, _, _ -> error("unused") },
                startOnAddHost = false,
            )
            // возврат в MainActivity (onResume -> store.flushPendingSync()) повторяет отложенный sync в foreground
            ActivityScenario.launch(MainActivity::class.java).use {
                assertEquals("MainActivity.onResume обязан повторить отложенный sync", 2, syncAttempts.get())
                // повторный цикл onStop/onResume больше не вызывает sync повторно
                it.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
                it.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
                assertEquals(2, syncAttempts.get())
            }
        } finally {
            MainActivity.pairingTestConfig = null
            ctx.getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    @Test fun olderSuccessfulSyncDoesNotClearNewerRejectedSync() {
        val prefsName = "hosts-sync-order-" + java.util.UUID.randomUUID().toString().take(8)
        val syncAEntered = java.util.concurrent.CountDownLatch(1)
        val releaseSyncA = java.util.concurrent.CountDownLatch(1)
        val syncADone = java.util.concurrent.CountDownLatch(1)
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val isolatedStore = HostStore(ctx, prefsName, onSync = {
            when (calls.incrementAndGet()) {
                1 -> {
                    syncAEntered.countDown()
                    releaseSyncA.await(10, java.util.concurrent.TimeUnit.SECONDS)
                }
                2 -> throw IllegalStateException("ForegroundServiceStartNotAllowedException")
                else -> Unit
            }
        })
        try {
            Welcome.done(ctx)
            // sync A (более старый) держится внутри onSync()
            Thread {
                isolatedStore.sync()
                syncADone.countDown()
            }.start()
            assertTrue(syncAEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))

            // sync B (более новый) падает из-за фонового ограничения Android
            runCatching { isolatedStore.sync() }
            // теперь более старый sync A успешно завершается -> он НЕ смеет стереть отметку отказавшего sync B!
            releaseSyncA.countDown()
            assertTrue(syncADone.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(2, calls.get())

            MainActivity.pairingTestConfig = MainActivity.PairingTestConfig(
                store = isolatedStore,
                key = object : dev.agdroid.hosts.PhoneKey {
                    override fun publicLine(comment: String) = ""
                    override fun auth() = error("unused")
                },
                transport = dev.agdroid.hosts.PairingTransport { _, _, _, _, _ -> error("unused") },
                startOnAddHost = false,
            )
            // возврат в MainActivity всё равно видит отложенный sync B и выполняет sync C в foreground
            ActivityScenario.launch(MainActivity::class.java).use {
                assertEquals("старый sync A не должен стирать отложенный sync B", 3, calls.get())
            }
        } finally {
            MainActivity.pairingTestConfig = null
            ctx.getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }
}
