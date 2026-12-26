package dev.agdroid.device

import android.content.Context
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.agdroid.R
import dev.agdroid.core.UiText
import dev.agdroid.hosts.Host
import dev.agdroid.ssh.CatalogHub
import dev.agdroid.ssh.CatalogStream
import dev.agdroid.ssh.HostKeyMismatch
import dev.agdroid.ssh.KeyRefused
import dev.agdroid.ssh.PresenceGate
import dev.agdroid.ssh.PresenceNeeded
import dev.agdroid.ssh.signWithGate
import dev.agdroid.ui.AgTheme
import dev.agdroid.ui.HostKeyMismatchScreen
import dev.agdroid.ui.HostsListScreen
import dev.agdroid.ui.PresenceLifecycle
import dev.agdroid.ui.StatusColors
import dev.agdroid.ui.pairedFingerprint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Инструментальная проверка HostsListScreen / HostRow и производственной связки [PresenceLifecycle] на Android:
 * оранжевые подписи остановленных хостов, маршрутизация reconnecting vs unreachable, переход к двум отпечаткам
 * при HostKeyMismatch без повторного дозвона, Retry/возврат из фона через [PresenceLifecycle], долгое нажатие
 * и переполнение для переименования/удаления.
 */
@RunWith(AndroidJUnit4::class)
class AuthStopHostRowDeviceTest {
    @get:Rule val rule = createComposeRule()

    private val ctx: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun host(name: String, address: String, port: Int = 22) = Host(
        name = name,
        address = address,
        port = port,
        user = "me",
        hostKey = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIExampleKeyOnly0000000000000000000000000000",
        kind = "mac",
        presence = true,
    )

    private fun textColorOf(tag: String) = buildList {
        val node = rule.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode()
        val action = node.config[SemanticsActions.GetTextLayoutResult].action!!
        val results = mutableListOf<TextLayoutResult>()
        action(results)
        results.firstOrNull()?.let { add(it.layoutInput.style.color) }
    }.single()

    @Test
    fun stoppedRowsShowDistinctOrangeCopyForMismatchKeyRefusedAndLocked() {
        val hMismatch = host("Studio", "studio.example.ts.net")
        val hRefused = host("Mini", "mini.example.ts.net")
        val hLocked = host("Book", "book.example.ts.net")
        val states = mapOf(
            hMismatch.streamKey to CatalogStream.State(
                CatalogStream.Status.Refused(
                    UiText.of(R.string.host_key_mismatch, "SHA256:presented"),
                    keyChanged = "SHA256:presented",
                    stop = CatalogStream.StopReason.HOST_KEY_CHANGED,
                ),
            ),
            hRefused.streamKey to CatalogStream.State(
                CatalogStream.Status.Refused(
                    UiText.of(R.string.key_refused),
                    stop = CatalogStream.StopReason.KEY_REFUSED,
                ),
            ),
            hLocked.streamKey to CatalogStream.State(
                CatalogStream.Status.Refused(
                    UiText.of(R.string.presence_needed),
                    stop = CatalogStream.StopReason.PRESENCE_NEEDED,
                ),
            ),
        )

        rule.setContent {
            AgTheme {
                HostsListScreen(
                    hosts = listOf(hMismatch, hRefused, hLocked),
                    rowState = { states.getValue(it.streamKey) },
                    lastSeenMs = { null },
                    onAdd = {},
                    onOpen = {},
                    onRetry = {},
                    onMismatch = { _, _ -> },
                    onRename = { _, _ -> },
                    onRemove = {},
                    onSettings = {},
                )
            }
        }

        rule.onNodeWithText(ctx.getString(R.string.key_changed_row), useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText(ctx.getString(R.string.host_key_refused_row), useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText(ctx.getString(R.string.host_locked_row), useUnmergedTree = true).assertIsDisplayed()

        assertEquals(StatusColors.blocked, textColorOf("host-status:Studio"))
        assertEquals(StatusColors.blocked, textColorOf("host-status:Mini"))
        assertEquals(StatusColors.blocked, textColorOf("host-status:Book"))
    }

    @Test
    fun reconnectingOpensHostWhileUnreachableRetriesInPlace() {
        val hReconnecting = host("Studio", "studio.example.ts.net")
        val hUnreachable = host("Mini", "mini.example.ts.net")
        val opened = CopyOnWriteArrayList<String>()
        val retried = CopyOnWriteArrayList<String>()
        val now = System.currentTimeMillis()
        val states = mapOf(
            hReconnecting.streamKey to CatalogStream.State(
                CatalogStream.Status.Retrying(UiText.raw("connection dropped"), reconnecting = true),
            ),
            hUnreachable.streamKey to CatalogStream.State(
                CatalogStream.Status.Retrying(UiText.raw("timed out"), reconnecting = false),
            ),
        )

        rule.setContent {
            AgTheme {
                HostsListScreen(
                    hosts = listOf(hReconnecting, hUnreachable),
                    rowState = { states.getValue(it.streamKey) },
                    lastSeenMs = { if (it == hUnreachable) now else null },
                    onAdd = {},
                    onOpen = { opened += it.name },
                    onRetry = { retried += it.name },
                    onMismatch = { _, _ -> },
                    onRename = { _, _ -> },
                    onRemove = {},
                    onSettings = {},
                )
            }
        }

        rule.onNodeWithTag("host-spinner:Studio", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText("${ctx.getString(R.string.sessions_reconnecting)} · connection dropped", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithTag("host-spinner:Mini", useUnmergedTree = true).assertDoesNotExist()
        val expectedUnreachable = listOf(
            ctx.getString(R.string.host_unreachable),
            "timed out",
            ctx.getString(R.string.host_last_seen, ctx.getString(R.string.host_seen_now)),
        ).joinToString(" · ")
        rule.onNodeWithText(expectedUnreachable, useUnmergedTree = true).assertIsDisplayed()

        rule.onNodeWithTag("host:Studio").performClick()
        rule.onNodeWithTag("host:Mini").performClick()
        rule.waitForIdle()

        assertEquals(listOf("Studio"), opened.toList())
        assertEquals(listOf("Mini"), retried.toList())
    }

    @Test
    fun hostKeyMismatchRoutesToTwoFingerprintDetailsWithZeroExtraDials() {
        val h = host("Studio", "studio.example.ts.net")
        val presented = "SHA256:NewUnexpectedHostKeyFingerprint"
        val dials = AtomicInteger()
        val parked = CountDownLatch(1)
        val hub = CatalogHub { c -> CatalogStream(c, backoffMs = { 20 }).also { it.onParked = { parked.countDown() } } }

        rule.setContent {
            AgTheme {
                var detail by remember { mutableStateOf<Host?>(null) }
                if (detail == null) {
                    HostsListScreen(
                        hosts = listOf(h),
                        rowState = { item ->
                            val stream = remember(item.streamKey) {
                                hub.acquire(item.streamKey) {
                                    dials.incrementAndGet()
                                    throw HostKeyMismatch(UiText.of(R.string.host_key_mismatch, presented), presented)
                                }
                            }
                            DisposableEffect(item.streamKey, stream) { onDispose { hub.release(item.streamKey, stream) } }
                            val st by stream.state.collectAsState()
                            st
                        },
                        lastSeenMs = { null },
                        onAdd = {},
                        onOpen = { detail = it },
                        onRetry = {},
                        onMismatch = { item, _ -> detail = item },
                        onRename = { _, _ -> },
                        onRemove = {},
                        onSettings = {},
                    )
                } else {
                    val item = detail!!
                    val stream = remember(item.streamKey) {
                        hub.acquire(item.streamKey) {
                            dials.incrementAndGet()
                            throw HostKeyMismatch(UiText.of(R.string.host_key_mismatch, presented), presented)
                        }
                    }
                    DisposableEffect(item.streamKey, stream) { onDispose { hub.release(item.streamKey, stream) } }
                    val st by stream.state.collectAsState()
                    val keyChanged = (st.status as? CatalogStream.Status.Refused)?.keyChanged
                    if (keyChanged != null) {
                        HostKeyMismatchScreen(
                            name = item.name,
                            paired = pairedFingerprint(item.hostKey),
                            presented = keyChanged,
                            onBack = { detail = null },
                            onRemove = {},
                        )
                    }
                }
            }
        }

        assertTrue(parked.await(5, TimeUnit.SECONDS))
        rule.waitUntil(5_000) {
            rule.onAllNodes(hasText(ctx.getString(R.string.key_changed_row)), useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(1, dials.get())

        rule.onNodeWithTag("host:Studio").performClick()
        rule.onNodeWithTag("key-mismatch").assertIsDisplayed()
        rule.onNodeWithText(pairedFingerprint(h.hostKey)).assertIsDisplayed()
        rule.onNodeWithTag("mismatch-presented").assertIsDisplayed()
        rule.onNodeWithText(presented).assertIsDisplayed()
        rule.onNodeWithTag("mismatch-remove").assertIsDisplayed()
        assertEquals("HostKeyMismatch tap must trigger zero extra dials", 1, dials.get())
    }

    @Test
    fun productionPresenceLifecycleHandlesRetryPromptDismissalAndGenuineReturn() {
        val hLocked = host("Book", "book.example.ts.net")
        val hRefused = host("Mini", "mini.example.ts.net")
        val gate = PresenceGate(waitMs = 5_000)
        val parkedByStop = mapOf(
            CatalogStream.StopReason.PRESENCE_NEEDED to AtomicReference(CountDownLatch(1)),
            CatalogStream.StopReason.KEY_REFUSED to AtomicReference(CountDownLatch(1)),
        )
        val hub = CatalogHub { c ->
            CatalogStream(c, backoffMs = { 20 }).also { s ->
                s.onParked = {
                    val stop = (s.state.value.status as? CatalogStream.Status.Refused)?.stop
                    parkedByStop[stop]?.get()?.countDown()
                }
            }
        }
        val lifecycle = PresenceLifecycle(gate, hub) { false }

        val prompts = AtomicInteger()
        val refusedDials = AtomicInteger()
        val pendingFinish = AtomicReference<PresenceLifecycle.PromptCallback?>(null)
        val promptArrived = AtomicReference(CountDownLatch(1))
        val resumed = AtomicReference(true)
        val asker: ((PresenceGate.Outcome) -> Unit) -> Boolean = { done ->
            lifecycle.dispatchPrompt(
                isResumed = { resumed.get() },
                postToMain = { block -> InstrumentationRegistry.getInstrumentation().runOnMainSync(block) },
                show = { finish ->
                    prompts.incrementAndGet()
                    pendingFinish.set(finish)
                    promptArrived.get().countDown()
                },
                done = done,
            )
        }
        lifecycle.onResume(asker)

        rule.setContent {
            AgTheme {
                val streams = remember { mutableMapOf<String, CatalogStream>() }
                HostsListScreen(
                    hosts = listOf(hLocked, hRefused),
                    rowState = { item ->
                        val stream = remember(item.streamKey) {
                            hub.acquire(item.streamKey) {
                                if (item == hRefused) {
                                    refusedDials.incrementAndGet()
                                    throw KeyRefused()
                                }
                                signWithGate(
                                    gate = gate,
                                    onMainThread = false,
                                    sign = { throw PresenceNeeded() },
                                    isInvalidated = { false },
                                    isAuthFailure = { false },
                                )
                            }
                        }
                        streams[item.streamKey] = stream
                        DisposableEffect(item.streamKey, stream) { onDispose { hub.release(item.streamKey, stream) } }
                        val st by stream.state.collectAsState()
                        st
                    },
                    lastSeenMs = { null },
                    onAdd = {},
                    onOpen = {},
                    onRetry = { item -> lifecycle.retryHost(streams[item.streamKey]) },
                    onMismatch = { _, _ -> },
                    onRename = { _, _ -> },
                    onRemove = {},
                    onSettings = {},
                )
            }
        }

        // Первый показ окна биометрии: отменяем (onPause -> done(false) -> onResume без ухода в фон) -> не зацикливается!
        assertTrue(promptArrived.get().await(5, TimeUnit.SECONDS))
        lifecycle.onPause(asker)
        pendingFinish.getAndSet(null)!!.invoke(false)
        assertTrue(parkedByStop.getValue(CatalogStream.StopReason.PRESENCE_NEEDED).get().await(5, TimeUnit.SECONDS))
        assertTrue(parkedByStop.getValue(CatalogStream.StopReason.KEY_REFUSED).get().await(5, TimeUnit.SECONDS))
        lifecycle.onResume(asker)
        rule.waitUntil(5_000) {
            rule.onAllNodes(hasText(ctx.getString(R.string.host_locked_row)), useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(1, prompts.get())
        assertEquals(1, refusedDials.get())

        // Явное нажатие на заблокированную строку идёт через производственный PresenceLifecycle.retryHost():
        // сбрасывает отказ и спрашивает биометрию ровно один раз, затем снова паркуется при отказе
        val secondParked = CountDownLatch(1)
        parkedByStop.getValue(CatalogStream.StopReason.PRESENCE_NEEDED).set(secondParked)
        val secondPrompt = CountDownLatch(1)
        promptArrived.set(secondPrompt)
        rule.onNodeWithTag("host:Book").performClick()
        assertTrue(secondPrompt.await(5, TimeUnit.SECONDS))
        pendingFinish.getAndSet(null)!!.invoke(false)
        assertTrue(secondParked.await(5, TimeUnit.SECONDS))
        assertEquals(2, prompts.get())

        // Реальный уход в фон (onStop при !isPrompting) и возврат (onResume): будит Book (#3), но НЕ Mini (KEY_REFUSED = 1)
        val thirdParked = CountDownLatch(1)
        parkedByStop.getValue(CatalogStream.StopReason.PRESENCE_NEEDED).set(thirdParked)
        val thirdPrompt = CountDownLatch(1)
        promptArrived.set(thirdPrompt)
        lifecycle.onPause(asker)
        lifecycle.onStop()
        lifecycle.onStart()
        lifecycle.onResume(asker)
        assertTrue(thirdPrompt.await(5, TimeUnit.SECONDS))
        // Нажатие Home, пока окно биометрии уже открыто (onStop до отмены окна): возврат обязан снова разбудить Book (#4),
        // тогда как отмена на месте оставляла остановку защёлкнутой (#1)
        resumed.set(false)
        lifecycle.onPause(asker)
        lifecycle.onStop()
        pendingFinish.getAndSet(null)!!.invoke(false)
        assertTrue(thirdParked.await(5, TimeUnit.SECONDS))

        val fourthParked = CountDownLatch(1)
        parkedByStop.getValue(CatalogStream.StopReason.PRESENCE_NEEDED).set(fourthParked)
        val fourthPrompt = CountDownLatch(1)
        promptArrived.set(fourthPrompt)
        lifecycle.onStart()
        resumed.set(true)
        lifecycle.onResume(asker)
        assertTrue("returning after Home while prompt was visible must rearm Book", fourthPrompt.await(5, TimeUnit.SECONDS))

        // Home при открытом окне #4 с системной отменой (ERROR_CANCELED, systemCancel=true) ПОСЛЕ возврата (onStart -> onResume):
        // возврат обязан разбудить #5, а осознанная отмена #5 (systemCancel=false) даже после RESUME оставляет остановку защёлкнутой!
        val fifthPrompt = CountDownLatch(1)
        promptArrived.set(fifthPrompt)
        resumed.set(false)
        lifecycle.onPause(asker)
        lifecycle.onStop()
        lifecycle.onStart()
        resumed.set(true)
        lifecycle.onResume(asker)
        pendingFinish.getAndSet(null)!!.invoke(false, systemCancel = true)
        assertTrue("Home systemCancel arriving after RESUME must rearm Book (#5)", fifthPrompt.await(5, TimeUnit.SECONDS))

        val fifthParked = CountDownLatch(1)
        parkedByStop.getValue(CatalogStream.StopReason.PRESENCE_NEEDED).set(fifthParked)
        resumed.set(false)
        lifecycle.onPause(asker)
        lifecycle.onStop()
        lifecycle.onStart()
        resumed.set(true)
        lifecycle.onResume(asker)
        pendingFinish.getAndSet(null)!!.invoke(false, systemCancel = false)
        assertTrue("deliberate Back delivered after RESUME must park without rearm", fifthParked.await(5, TimeUnit.SECONDS))
        assertEquals(5, prompts.get())
        assertEquals(1, refusedDials.get())
    }

    @Test
    fun hostRowLongPressAndOverflowMenuRenameAndRestoreAutomaticName() {
        val initial = host("Mac Studio", "studio.example.ts.net")

        rule.setContent {
            AgTheme {
                var hosts by remember { mutableStateOf(listOf(initial)) }
                HostsListScreen(
                    hosts = hosts,
                    rowState = { CatalogStream.State(CatalogStream.Status.Live) },
                    lastSeenMs = { null },
                    onAdd = {},
                    onOpen = {},
                    onRetry = {},
                    onMismatch = { _, _ -> },
                    onRename = { target, newName ->
                        hosts = hosts.map { if (it == target) it.copy(name = newName) else it }
                    },
                    onRemove = {},
                    onSettings = {},
                )
            }
        }

        // Контекстное меню по долгому нажатию на строку
        rule.onNodeWithTag("host:Mac Studio").performTouchInput { longClick() }
        rule.onNodeWithTag("host-action-rename:Mac Studio").performClick()
        rule.onNodeWithTag("host-name-field").performTextReplacement("Build Box")
        rule.onNodeWithTag("host-name-save").performClick()
        rule.onNodeWithTag("host:Build Box").assertIsDisplayed()

        // Меню переполнения ⋮ + очистка имени возвращает автоматическое (первая метка адреса)
        rule.onNodeWithTag("host-menu:Build Box").performClick()
        rule.onNodeWithTag("host-action-rename:Build Box").performClick()
        rule.onNodeWithTag("field-clear").performClick()
        rule.onNodeWithTag("host-name-save").performClick()
        rule.onNodeWithTag("host:studio").assertIsDisplayed()
    }

    @Test
    fun hostRowMenuRemoveConfirmationPlacesCancelLeftAndRespectsCancelVsConfirm() {
        val h1 = host("Studio", "studio.example.ts.net")
        val h2 = host("Mini", "mini.example.ts.net")

        rule.setContent {
            AgTheme {
                var hosts by remember { mutableStateOf(listOf(h1, h2)) }
                HostsListScreen(
                    hosts = hosts,
                    rowState = { CatalogStream.State(CatalogStream.Status.Live) },
                    lastSeenMs = { null },
                    onAdd = {},
                    onOpen = {},
                    onRetry = {},
                    onMismatch = { _, _ -> },
                    onRename = { _, _ -> },
                    onRemove = { target -> hosts = hosts - target },
                    onSettings = {},
                )
            }
        }

        rule.onNodeWithTag("host:Studio").performTouchInput { longClick() }
        rule.onNodeWithTag("host-action-remove:Studio").performClick()
        val cancelBounds = rule.onNodeWithTag("forget-cancel").getUnclippedBoundsInRoot()
        val confirmBounds = rule.onNodeWithTag("forget-confirm").getUnclippedBoundsInRoot()
        assertTrue("Cancel ($cancelBounds) must sit to the left of confirm ($confirmBounds)", cancelBounds.left < confirmBounds.left)
        rule.onNodeWithTag("forget-cancel").performClick()
        rule.onNodeWithTag("host:Studio").assertIsDisplayed()
        rule.onNodeWithTag("host:Mini").assertIsDisplayed()

        rule.onNodeWithTag("host-menu:Studio").performClick()
        rule.onNodeWithTag("host-action-remove:Studio").performClick()
        rule.onNodeWithTag("forget-confirm").performClick()
        rule.onNodeWithTag("host:Studio").assertDoesNotExist()
        rule.onNodeWithTag("host:Mini").assertIsDisplayed()
    }
}
