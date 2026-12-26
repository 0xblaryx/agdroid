package dev.agdroid.ui

import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenu
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.produceState
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.ui.draw.alpha
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.background
import dev.agdroid.hosts.LastSeen
import dev.agdroid.core.SessionList
import dev.agdroid.ssh.HostLogin
import dev.agdroid.ssh.sessionAction
import dev.agdroid.core.SessionAction
import dev.agdroid.core.ActionReply
import dev.agdroid.core.UiText
import dev.agdroid.R
import androidx.compose.runtime.SideEffect
import androidx.compose.foundation.layout.height
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.ui.graphics.Color
import androidx.compose.material3.ListItemDefaults
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.ui.res.stringResource
import android.Manifest
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.BatteryAlert
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.LaptopMac
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.ListItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Switch
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.testTag
import dev.agdroid.service.WatchService
import dev.agdroid.service.Watching
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.TextButton
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.platform.LocalContext
import android.widget.Toast
import androidx.compose.runtime.LaunchedEffect
import dev.agdroid.ssh.CatalogStream
import dev.agdroid.ssh.CatalogHub
import dev.agdroid.ssh.PaneController
import dev.agdroid.ssh.PageLink
import dev.agdroid.ssh.answerQuestion
import dev.agdroid.core.AnswerOutcome
import dev.agdroid.core.CatalogSession
import dev.agdroid.core.SessionRow
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.key
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.agdroid.core.Remote
import dev.agdroid.hosts.Host
import dev.agdroid.hosts.HostStore
import dev.agdroid.ssh.DeviceKey
import kotlin.concurrent.thread

class MainActivity : androidx.fragment.app.FragmentActivity() {

    @androidx.annotation.VisibleForTesting
    internal data class PairingTestConfig(
        val store: dev.agdroid.hosts.HostRegistry,
        val key: dev.agdroid.hosts.PhoneKey,
        val transport: dev.agdroid.hosts.PairingTransport,
        val startOnAddHost: Boolean = true,
    )

    companion object {
        @androidx.annotation.VisibleForTesting
        internal var pairingTestConfig: PairingTestConfig? = null

        @androidx.annotation.VisibleForTesting
        internal var presencePrompt: ((
            androidx.fragment.app.FragmentActivity,
            androidx.biometric.BiometricPrompt.PromptInfo,
            (Boolean) -> Unit,
        ) -> Unit)? = null

        /** Переопределение общего нативного слота BiometricPrompt для тестов AndroidX callback/cancel-сериализации. */
        @androidx.annotation.VisibleForTesting
        internal var nativePromptHostFactory: ((
            androidx.fragment.app.FragmentActivity,
            onResult: (Boolean) -> Unit,
        ) -> NativePromptHost)? = null

        /** Переопределение SDK-версии в тестах для проверки API 29 full-screen credential handoff. */
        @androidx.annotation.VisibleForTesting
        internal var apiLevel: Int = android.os.Build.VERSION.SDK_INT

        private const val CREDENTIAL_REQUEST_BASE = 0x2900
    }

    /** Один на Activity слот системного окна (как один `BiometricViewModel` / `BiometricFragment` в AndroidX Biometric). */
    internal interface NativePromptHost {
        fun authenticate(info: androidx.biometric.BiometricPrompt.PromptInfo)
        fun cancel()
        /** Запуск системного API 29 ConfirmDeviceCredential с уникальным [requestCode]; false — запуск не удался. */
        fun launchApi29Credential(title: CharSequence, subtitle: CharSequence, requestCode: Int): Boolean = false
        /** Возвращает true, если на API 29 нужно сразу идти в системный экран PIN (нет биометрии). */
        fun preferDirectApi29Credential(): Boolean = false
    }

    /**
     * Единственный Main-thread владелец нативного окна подтверждения на [MainActivity]:
     * - на API 30+ (и для биометрического окна на API 29) сериализует запросы через один `BiometricPrompt`
     *   до терминального ответа предыдущего владельца;
     * - для полноэкранного API 29 ConfirmDeviceCredential выдаёт уникальный `requestCode` на каждый запуск,
     *   так что запоздавший `onActivityResult` от осиротевшей попытки A никогда не закроет новую попытку B.
     */
    internal class NativePromptController(
        private val isResumed: () -> Boolean,
        private val isApi29: () -> Boolean,
        private val buildInfo: (api29BiometricOnly: Boolean) -> androidx.biometric.BiometricPrompt.PromptInfo,
        private val promptTitleAndSub: () -> Pair<CharSequence, CharSequence>,
        private val host: NativePromptHost,
        private val onHandoffChange: (Long) -> Unit,
    ) {
        private data class Request(
            val attemptId: Long,
            val isActive: () -> Boolean,
            val done: (Boolean) -> Unit,
        )
        private data class ActiveOwner(
            val attemptId: Long,
            val isActive: () -> Boolean,
            val done: (Boolean) -> Unit,
            var isApi29Handoff: Boolean,
            var credentialRequestCode: Int = 0,
            var cancelling: Boolean = false,
        )

        private var active: ActiveOwner? = null
        private var queued: Request? = null
        private var stoppedHandoffId: Long = 0L
        private var nextCredentialRequestCode: Int = CREDENTIAL_REQUEST_BASE

        private fun allocateCredentialRequestCode(): Int {
            val code = nextCredentialRequestCode++
            if (nextCredentialRequestCode > 0x7FFF) nextCredentialRequestCode = CREDENTIAL_REQUEST_BASE
            return code
        }

        fun enqueue(attemptId: Long, isActive: () -> Boolean, done: (Boolean) -> Unit) {
            if (!isActive() || !isResumed()) {
                done(false)
                return
            }
            val cur = active
            if (cur == null) {
                launch(Request(attemptId, isActive, done))
                return
            }
            if (cur.attemptId == attemptId) return
            // старый владелец A ещё завершается в AndroidX BiometricFragment: ставим B в очередь и НЕ трогаем его callback
            queued = Request(attemptId, isActive, done)
            if (!cur.cancelling) {
                cur.cancelling = true
                runCatching { host.cancel() }
            }
        }

        fun cancel(attemptId: Long) {
            if (queued?.attemptId == attemptId) {
                queued = null
                return
            }
            val cur = active ?: return
            if (cur.attemptId != attemptId) return
            if (cur.credentialRequestCode != 0) {
                // API 29 credential Activity имеет свой requestCode: отвязываем его, поздний onActivityResult будет проигнорирован
                completeActive(cur, false)
                return
            }
            if (!cur.cancelling) {
                cur.cancelling = true
                runCatching { host.cancel() }
            }
        }

        fun onStop() {
            val cur = active ?: return
            if (cur.isApi29Handoff) {
                stoppedHandoffId = cur.attemptId
                return
            }
            if (!cur.cancelling) {
                cur.cancelling = true
                runCatching { host.cancel() }
            }
        }

        /** Возвращает attemptId запущенного API 29 handoff, если Activity вернулась из onStop и он ещё висит. */
        fun takeStoppedHandoffId(): Long {
            val id = stoppedHandoffId
            stoppedHandoffId = 0L
            return id
        }

        fun retireStrandedHandoff(attemptId: Long) {
            if (attemptId == 0L) return
            val cur = active ?: return
            if (cur.attemptId == attemptId && cur.isApi29Handoff) {
                // отменяем и отвязываем requestCode/overrideToken осиротевшего A: поздний результат A не сможет закрыть B
                runCatching { host.cancel() }
                if (active === cur) completeActive(cur, false)
            }
        }

        fun destroyAll() {
            queued = null
            stoppedHandoffId = 0L
            val cur = active ?: return
            active = null
            onHandoffChange(0L)
            if (!cur.cancelling && cur.credentialRequestCode == 0) {
                cur.cancelling = true
                runCatching { host.cancel() }
            }
            cur.done(false)
        }

        /** Ответ от общего AndroidX `BiometricPrompt` (или override-хоста). */
        fun onNativeResult(ok: Boolean, fallbackToApi29Pin: Boolean = false) {
            val cur = active ?: return
            if (cur.credentialRequestCode != 0) return // владелец уже переведён на per-launch requestCode
            if (!ok && fallbackToApi29Pin && isApi29() && !cur.cancelling && cur.isActive() && isResumed()) {
                val reqCode = allocateCredentialRequestCode()
                cur.isApi29Handoff = true
                cur.credentialRequestCode = reqCode
                onHandoffChange(cur.attemptId)
                val (title, sub) = promptTitleAndSub()
                val launched = runCatching { host.launchApi29Credential(title, sub, reqCode) }.getOrDefault(false)
                if (launched) return
                cur.credentialRequestCode = 0
            }
            completeActive(cur, ok)
        }

        /** Ответ системного API 29 ConfirmDeviceCredential строго по его уникальному [requestCode]. */
        fun onCredentialActivityResult(requestCode: Int, ok: Boolean) {
            val cur = active ?: return
            if (cur.credentialRequestCode == 0 || cur.credentialRequestCode != requestCode) return
            cur.credentialRequestCode = 0
            completeActive(cur, ok)
        }

        private fun completeActive(cur: ActiveOwner, ok: Boolean) {
            if (active !== cur) return
            active = null
            cur.credentialRequestCode = 0
            if (cur.isApi29Handoff) {
                if (stoppedHandoffId == cur.attemptId) stoppedHandoffId = 0L
                onHandoffChange(0L)
            }
            cur.done(ok)
            val next = queued
            queued = null
            if (next != null) {
                if (next.isActive() && isResumed()) launch(next)
                else next.done(false)
            }
        }

        private fun launch(req: Request) {
            val api29 = isApi29()
            if (api29 && host.preferDirectApi29Credential()) {
                val reqCode = allocateCredentialRequestCode()
                val owner = ActiveOwner(req.attemptId, req.isActive, req.done, isApi29Handoff = true, credentialRequestCode = reqCode)
                active = owner
                onHandoffChange(req.attemptId)
                val (title, sub) = promptTitleAndSub()
                val ok = runCatching { host.launchApi29Credential(title, sub, reqCode) }.getOrDefault(false)
                if (!ok) completeActive(owner, false)
                return
            }
            val owner = ActiveOwner(req.attemptId, req.isActive, req.done, isApi29Handoff = api29 && presencePrompt != null)
            active = owner
            if (owner.isApi29Handoff) onHandoffChange(req.attemptId)
            val launched = runCatching {
                val info = buildInfo(api29 && presencePrompt == null)
                host.authenticate(info)
            }
            if (launched.isFailure) {
                completeActive(owner, false)
            }
        }
    }

    private lateinit var store: dev.agdroid.hosts.HostRegistry

    private sealed interface Screen {
        data object Hosts : Screen
        data object AddHost : Screen
        data object Settings : Screen
        data object Welcome : Screen
        /** [focus] — сессия из уведомления: открыть её вопрос или терминал, когда придёт список. */
        data class HostDetail(val host: Host, val focus: String? = null) : Screen
        /** [window] — окно каталога сессии: его ждут команды мака (`keymap run --window`). */
        /** [keeping] — размер на это открытие из меню строки (iOS `open(keeping:)`); null — настройка «Сохранять текущий размер». */
        data class Terminal(val host: Host, val session: CatalogSession, val window: String? = null, val keeping: Boolean? = null) : Screen
        data class Page(val host: Host, val session: CatalogSession, val window: String? = null) : Screen
    }

    /** Переход из уведомления; читает экран при каждом новом интенте. */
    private var notified by mutableStateOf<Screen?>(null)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        notified = fromNotification(intent)
        // E2E в отладочной сборке: `--ez assumeAway false` возвращает службе обычный режим после теста уведомлений
        if (dev.agdroid.BuildConfig.DEBUG && intent.hasExtra(WatchService.EXTRA_ASSUME_AWAY) && WatchService.enabled(this))
            WatchService.start(this, intent.getBooleanExtra(WatchService.EXTRA_ASSUME_AWAY, false))
    }

    private fun fromNotification(i: Intent?): Screen? {
        val key = i?.getStringExtra(WatchService.EXTRA_HOST) ?: return null
        val host = store.all().firstOrNull { "${it.user}@${it.address}:${it.port}" == key } ?: return null
        return Screen.HostDetail(host, i.getStringExtra(WatchService.EXTRA_SESSION))
    }

    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        WatchService.setEnabled(this, granted)
        if (!granted) Toast.makeText(this, getString(R.string.notifications_denied), Toast.LENGTH_LONG).show()
    }

    private fun enableNotifications(on: Boolean) {
        if (on && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else WatchService.setEnabled(this, on)
    }

    override fun onStart() {
        super.onStart()
        if (AppLock.started(this)) lockAsk = true
    }

    override fun onStop() {
        promptController.onStop()
        AppLock.stopped()
        super.onStop()
    }

    override fun onDestroy() {
        promptController.destroyAll()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode >= CREDENTIAL_REQUEST_BASE) {
            promptController.onCredentialActivityResult(requestCode, resultCode == RESULT_OK)
        }
    }

    @androidx.annotation.VisibleForTesting
    @Suppress("DEPRECATION")
    internal fun deliverActivityResultForTest(requestCode: Int, resultCode: Int, data: Intent? = null) {
        onActivityResult(requestCode, resultCode, data)
    }

    private var singleBiometricPrompt: androidx.biometric.BiometricPrompt? = null

    private fun sharedBiometricPrompt(): androidx.biometric.BiometricPrompt {
        singleBiometricPrompt?.let { return it }
        return androidx.biometric.BiometricPrompt(
            this,
            androidx.core.content.ContextCompat.getMainExecutor(this),
            object : androidx.biometric.BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: androidx.biometric.BiometricPrompt.AuthenticationResult) {
                    promptController.onNativeResult(true)
                }
                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    val usePin = errorCode == androidx.biometric.BiometricPrompt.ERROR_NEGATIVE_BUTTON ||
                        errorCode == androidx.biometric.BiometricPrompt.ERROR_LOCKOUT ||
                        errorCode == androidx.biometric.BiometricPrompt.ERROR_LOCKOUT_PERMANENT
                    promptController.onNativeResult(false, fallbackToApi29Pin = usePin)
                }
            },
        ).also { singleBiometricPrompt = it }
    }

    private val defaultPromptHost = object : NativePromptHost {
        private var overrideActive = false
        private var overrideToken = 0L
        override fun preferDirectApi29Credential(): Boolean {
            if (presencePrompt != null) return false
            val canBio = androidx.biometric.BiometricManager.from(this@MainActivity)
                .canAuthenticate(androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK)
            return canBio != androidx.biometric.BiometricManager.BIOMETRIC_SUCCESS
        }
        @Suppress("DEPRECATION")
        override fun launchApi29Credential(title: CharSequence, subtitle: CharSequence, requestCode: Int): Boolean {
            val km = getSystemService(android.app.KeyguardManager::class.java) ?: return false
            val intent = km.createConfirmDeviceCredentialIntent(title, subtitle) ?: return false
            startActivityForResult(intent, requestCode)
            return true
        }
        override fun authenticate(info: androidx.biometric.BiometricPrompt.PromptInfo) {
            val override = presencePrompt
            if (override != null) {
                val myToken = ++overrideToken
                overrideActive = true
                override(this@MainActivity, info) { ok ->
                    if (overrideToken == myToken && overrideActive) {
                        overrideActive = false
                        promptController.onNativeResult(ok)
                    }
                }
            } else {
                overrideActive = false
                sharedBiometricPrompt().authenticate(info)
            }
        }
        override fun cancel() {
            if (overrideActive) {
                overrideActive = false
                overrideToken++
                promptController.onNativeResult(false)
            } else {
                singleBiometricPrompt?.cancelAuthentication()
            }
        }
    }

    private val promptController: NativePromptController by lazy {
        val host = nativePromptHostFactory?.invoke(this) { ok -> promptController.onNativeResult(ok) }
            ?: defaultPromptHost
        NativePromptController(
            isResumed = { lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) },
            isApi29 = { apiLevel < 30 },
            buildInfo = ::buildPromptInfo,
            promptTitleAndSub = ::promptTitleAndSub,
            host = host,
            onHandoffChange = { id -> DeviceKey.gate.activeHandoffAttemptId = id },
        )
    }

    private fun promptTitleAndSub(): Pair<CharSequence, CharSequence> =
        if (AppLock.locked.value) getString(R.string.app_lock_title) to getString(R.string.app_lock_sub)
        else getString(R.string.presence_title) to getString(R.string.presence_sub)

    private fun buildPromptInfo(api29BiometricOnly: Boolean): androidx.biometric.BiometricPrompt.PromptInfo {
        val (title, sub) = promptTitleAndSub()
        return androidx.biometric.BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setSubtitle(sub)
            // лицо узнано — сразу дальше, без кнопки «Подтвердить» (подсказка: производитель может её не учесть)
            .setConfirmationRequired(false)
            .apply {
                when {
                    apiLevel >= 30 -> setAllowedAuthenticators(
                        androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG or androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL)
                    api29BiometricOnly -> setNegativeButtonText(getString(R.string.presence_use_pin))
                    else -> @Suppress("DEPRECATION") setDeviceCredentialAllowed(true)
                }
            }
            .build()
    }

    /** Замок только что встал: спросить отпечаток при первом onResume, а не при каждом (окно само ставит экран на паузу). */
    private var lockAsk = false
    private val unlocking = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Отпечаток для замка — тем же окном, что и для ключа: ответ засчитывается и подключениям на 5 минут. */
    private fun unlock() {
        if (!unlocking.compareAndSet(false, true)) return
        DeviceKey.gate.reset()
        thread(name = "app-unlock") {
            try { if (DeviceKey.gate.await()) runOnUiThread { AppLock.locked.value = false } } finally { unlocking.set(false) }
        }
    }

    override fun onResume() {
        // устанавливаем scopedAsker до super.onResume(), чтобы ON_RESUME у AddHostScreen всегда видел готовое окно
        DeviceKey.gate.reset()
        DeviceKey.gate.scopedAsker = ::askPresenceScoped
        super.onResume()
        UpdateInstall.resume(this) // вернулись из настройки «Установка приложений»
        DeviceKey.dropLegacyUnless(store.all())
        // если запуск WatchService был отклонён в фоне при сохранении хоста, повторяем его в foreground
        store.flushPendingSync()
        // На API 29 после возврата из onStop onActivityResult доставляет результат PIN до очереди Main;
        // если после прохода очереди запущенный handoff всё ещё висит без ответа (Home), закрываем именно его
        val stranded = promptController.takeStoppedHandoffId()
        if (stranded != 0L) {
            window.decorView.post { promptController.retireStrandedHandoff(stranded) }
        }
        // после onResume: окно отпечатка показывается только экрану в состоянии RESUMED, а оно наступает после возврата отсюда
        if (lockAsk) { lockAsk = false; window.decorView.post { unlock() } }
    }

    override fun onPause() {
        if (DeviceKey.gate.scopedAsker == ::askPresenceScoped) DeviceKey.gate.scopedAsker = null
        super.onPause()
    }

    /** Окно отпечатка или PIN (iOS PresenceGate.authorizeSigning): сериализовано на Main через [promptController]. */
    private fun askPresenceScoped(attemptId: Long, isActive: () -> Boolean, done: (Boolean) -> Unit): (() -> Unit)? {
        if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) || !isActive()) return null
        runOnUiThread { promptController.enqueue(attemptId, isActive, done) }
        return { runOnUiThread { promptController.cancel(attemptId) } }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val testCfg = pairingTestConfig
        store = testCfg?.store ?: HostStore(this)
        Appearance.load(this)
        // E2E: `am start … --ez assumeAway true` в отладочной сборке — служба считает мак свободным
        val assumeAway = dev.agdroid.BuildConfig.DEBUG && intent.getBooleanExtra(WatchService.EXTRA_ASSUME_AWAY, false)
        if (WatchService.enabled(this)) WatchService.start(this, assumeAway)
        notified = fromNotification(intent)
        AppLock.hideRecents(this)
        // без сохранённого состояния экран открыт заново, а не пересоздан сменой языка или поворотом
        if (savedInstanceState == null) AppLock.launched()
        setContent {
            AgTheme {
                // смена языка пересоздаёт экран: настройки остаются открытыми
                var screen by remember { mutableStateOf<Screen>(when {
                    testCfg?.startOnAddHost == true -> Screen.AddHost
                    savedInstanceState?.getBoolean("settings") == true -> Screen.Settings
                    Welcome.due(this@MainActivity, store.all().isNotEmpty()) -> Screen.Welcome
                    // единственный хост открывается сразу, назад — к списку (iOS HostsView, a7a2b5bd)
                    else -> store.all().singleOrNull()?.let { Screen.HostDetail(it) } ?: Screen.Hosts
                }) }
                SideEffect { onSettings = screen == Screen.Settings }
                // флаг окна действует, только пока окно видно: ушли из приложения — экран снова гаснет сам
                val awake = Appearance.keepAwake.value
                SideEffect {
                    if (awake) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    else window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
                LaunchedEffect(notified) { notified?.let { screen = it; notified = null } }
                LaunchedEffect(Unit) { UpdateCheck.run(this@MainActivity) }
                var hosts by remember { mutableStateOf(store.all()) }
                val hostsRefreshSeq = remember { java.util.concurrent.atomic.AtomicLong(0L) }
                // каждая прямая мутация списка инвалидирует более ранние фоновые снимки refreshHostsAsync
                val setHosts: (List<Host>) -> Unit = { fresh ->
                    hostsRefreshSeq.incrementAndGet()
                    hosts = fresh
                }
                val refreshHostsAsync = {
                    val seq = hostsRefreshSeq.incrementAndGet()
                    thread(name = "hosts-refresh", isDaemon = true) {
                        val fresh = store.all()
                        runOnUiThread {
                            if (hostsRefreshSeq.get() == seq) hosts = fresh
                        }
                    }
                    Unit
                }
                val back = {
                    screen = when (val s = screen) { is Screen.Terminal -> Screen.HostDetail(s.host); is Screen.Page -> Screen.HostDetail(s.host); else -> Screen.Hosts }
                    // чтение реестра вынесено с Main, чтобы Back при удержанной блокировке HostStore возвращался мгновенно
                    refreshHostsAsync()
                }
                BackHandler(enabled = screen != Screen.Hosts) { back() }
                val locked = AppLock.locked.value
                androidx.compose.foundation.layout.Box(Modifier.fillMaxSize()) {
                // под замком приложение не видно и спецвозможностям: дерево семантики пустое
                Surface(Modifier.fillMaxSize().then(if (locked) Modifier.clearAndSetSemantics {} else Modifier)) {
                    when (val s = screen) {
                        Screen.Hosts -> HostsScreen(hosts, onAdd = { screen = Screen.AddHost }, onOpen = { screen = Screen.HostDetail(it) }, onSettings = { screen = Screen.Settings })
                        Screen.Settings -> SettingsScreen(onBack = back, notifications = { NotificationsRow() })
                        Screen.Welcome -> WelcomeScreen(notifications = { NotificationsRow() }, onDone = { screen = Screen.Hosts })
                        Screen.AddHost -> AddHostScreen(
                            store = store,
                            initialPhoneName = pairingName(),
                            onSavePhoneName = { getSharedPreferences("settings", MODE_PRIVATE).edit().putString("pairingName", it).apply() },
                            onBack = back,
                            onDone = { screen = Screen.HostDetail(it); setHosts(store.all()) },
                            key = testCfg?.key ?: dev.agdroid.hosts.KeystorePhoneKey,
                            transport = testCfg?.transport ?: dev.agdroid.hosts.SshPairingTransport,
                        )
                        // свой экран на хост: окно с ответом одного хоста не остаётся над другим, открытым из уведомления
                        is Screen.HostDetail -> key(s.host.streamKey) { HostDetailScreen(s.host, s.focus, onBack = back,
                            onOpen = { row, keeping -> screen = if (row.session.isPage) Screen.Page(s.host, row.session, row.window) else Screen.Terminal(s.host, row.session, row.window, keeping) },
                            onRemoved = { store.remove(s.host); setHosts(store.all()); screen = Screen.Hosts },
                            onRenamed = { renamed ->
                                val saved = store.rename(s.host, renamed.name)
                                setHosts(store.all())
                                screen = if (saved != null) s.copy(host = saved) else Screen.Hosts
                            }) }
                        is Screen.Terminal -> PaneScreen(s.host, s.session, s.window, s.keeping, onBack = back)
                        is Screen.Page -> {
                            val link = remember(s.host, s.session.id) {
                                PageLink({ HostLogin.open(s.host) }, s.session.id)
                            }
                            PageScreen(s.session.name, s.host.name, link, onBack = back,
                                actions = { live -> CustomCommandsMenu(s.host, s.session.id, s.window, null, enabled = live) })
                        }
                    }
                }
                if (locked) LockScreen(onUnlock = ::unlock, onBack = { moveTaskToBack(true) })
                }
            }
        }
    }

    private var onSettings = false

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("settings", onSettings)
    }

    private fun deviceName(): String =
        Settings.Global.getString(contentResolver, "device_name")?.takeIf { it.isNotBlank() } ?: Build.MODEL

    /** Имя, под которым телефон виден на хосте (iOS AddHostView `pairingName`): по умолчанию имя устройства, пробелы — дефисами. */
    private fun pairingName(): String = getSharedPreferences("settings", MODE_PRIVATE).getString("pairingName", null)
        ?: dev.agdroid.hosts.cleanPhoneName(deviceName().trim().replace(Regex("\\s+"), "-"))

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun HostsScreen(hosts: List<Host>, onAdd: () -> Unit, onOpen: (Host) -> Unit, onSettings: () -> Unit) {
        val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
        Scaffold(
            modifier = Modifier.readableScreen(MaterialTheme.colorScheme.background).nestedScroll(scroll.nestedScrollConnection),
            topBar = {
                LargeTopAppBar(title = { Text(stringResource(R.string.hosts_title)) }, scrollBehavior = scroll,
                    actions = { IconButton(onClick = onSettings, modifier = Modifier.testTag("settings")) { Icon(Icons.Outlined.Settings, stringResource(R.string.settings)) } })
            },
            floatingActionButton = {
                ExtendedFloatingActionButton(onClick = onAdd, icon = { Icon(Icons.Outlined.Add, null) }, text = { Text(stringResource(R.string.hosts_add)) })
            },
        ) { inner ->
            LazyColumn(Modifier.padding(inner).fillMaxSize().readable()) {
                UpdateCheck.offer.value?.let { r -> item(key = "update") {
                    var details by remember { mutableStateOf(false) }
                    UpdateBanner(r, onLater = { UpdateCheck.later(this@MainActivity) }, onDetails = { details = true },
                        Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                    if (details) UpdateDialog(r, onLater = { details = false; UpdateCheck.later(this@MainActivity) },
                        onSkip = { details = false; UpdateCheck.skip(this@MainActivity) }, onClose = { details = false })
                } }
                if (hosts.isEmpty()) item {
                    Text(stringResource(R.string.hosts_empty),
                        Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                itemsIndexed(hosts, key = { _, it -> "${it.user}@${it.address}:${it.port}" }) { i, h ->
                    HostRow(h, Modifier.groupedItem(i, hosts.size)) { onOpen(h) }
                }
                if (hosts.isNotEmpty()) item {
                    Text(stringResource(R.string.hosts_footer),
                        Modifier.padding(horizontal = 32.dp, vertical = 8.dp), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }

    /**
     * Строка хоста (iOS HostsView.swift `HostRow`, `HostSummary`): как стоит связь, когда был на связи, число окон
     * и худший статус. Держит тот же общий поток каталога, что экран сессий и фоновая служба.
     */
    @Composable
    private fun HostRow(h: Host, modifier: Modifier, onOpen: () -> Unit) {
        val stream = remember(h) {
            CatalogHub.shared.acquire(h.streamKey) { HostLogin.open(h) }
        }
        DisposableEffect(stream) { onDispose { CatalogHub.shared.release(h.streamKey, stream) } }
        val state by stream.state.collectAsState()
        SeenWhileLive(h, state.status)
        val unreachable = state.status is CatalogStream.Status.Retrying
        val muted = MaterialTheme.colorScheme.onSurfaceVariant
        ListItem(
            modifier = modifier.clickable(onClick = onOpen).alpha(if (unreachable) 0.5f else 1f).testTag("host:${h.name}"),
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            leadingContent = { Icon(if (h.kind == "server") Icons.Outlined.Dns else Icons.Outlined.LaptopMac, null, Modifier.size(28.dp)) },
            headlineContent = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(h.name, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(if (h.kind == "server") R.string.host_kind_server else R.string.host_kind_mac),
                        style = MaterialTheme.typography.labelSmall, color = muted)
                }
            },
            supportingContent = { Column {
                when (val s = state.status) {
                    CatalogStream.Status.Live -> Text(stringResource(R.string.sessions_connected))
                    CatalogStream.Status.Connecting -> Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(12.dp), strokeWidth = 1.5.dp)
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.sessions_connecting))
                    }
                    // без подтверждения личности хост не «недоступен»: связь есть, ключ ждёт отпечатка
                    is CatalogStream.Status.Retrying -> if (s.reason.id == R.string.presence_needed || s.reason.id == R.string.presence_key_invalidated)
                        Text(s.reason.get(this@MainActivity), color = MaterialTheme.colorScheme.error, maxLines = 2, overflow = TextOverflow.Ellipsis) else {
                        val now by produceState(System.currentTimeMillis()) { while (true) { kotlinx.coroutines.delay(30_000); value = System.currentTimeMillis() } }
                        val ago = LastSeen.get(this@MainActivity, h)?.let {
                            if (now - it < 60_000) stringResource(R.string.host_seen_now)
                            else android.text.format.DateUtils.getRelativeTimeSpanString(it, now, android.text.format.DateUtils.MINUTE_IN_MILLIS,
                                android.text.format.DateUtils.FORMAT_ABBREV_RELATIVE).toString()
                        }
                        Text(ago?.let { stringResource(R.string.host_unreachable_seen, it) } ?: stringResource(R.string.host_unreachable),
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    is CatalogStream.Status.Refused -> Text(if (s.keyChanged != null) stringResource(R.string.key_changed_row) else s.reason.get(this@MainActivity),
                        color = if (s.keyChanged != null) MaterialTheme.colorScheme.error else StatusColors.blocked, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                // сопряжён до ключа с подтверждением личности: входит без отпечатка, пока не сопрягут заново
                if (!h.presence) Text(stringResource(R.string.presence_repair_row), color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("repair-host"))
            } },
            trailingContent = {
                if (state.status == CatalogStream.Status.Live) Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.testTag("host-summary")) {
                    // число окон знает только мак; пока каталог не свежий, худший статус может быть неполным
                    val windows = state.windows.size.takeIf { h.kind != "server" && it > 0 }
                        ?.let { pluralStringResource(R.plurals.host_windows, it, it) }
                    val text = listOfNotNull(windows, stringResource(R.string.host_incomplete).takeIf { !state.fresh }).joinToString(" · ")
                    if (text.isNotEmpty()) Text(text, style = MaterialTheme.typography.labelMedium, color = muted)
                    SessionList.worst(state.windows.map { it.second })?.let { w ->
                        Spacer(Modifier.width(6.dp))
                        StatusMark(w)
                    }
                }
            },
        )
    }

    /** Отметка «был на связи», пока поток живой: и при входе, и раз в минуту, чтобы после обрыва время было верным. */
    @Composable
    private fun SeenWhileLive(h: Host, status: CatalogStream.Status) {
        LaunchedEffect(h, status == CatalogStream.Status.Live) {
            while (status == CatalogStream.Status.Live) { LastSeen.mark(this@MainActivity, h); kotlinx.coroutines.delay(60_000) }
        }
    }

    @Composable
    private fun NotificationsRow() {
        var on by remember { mutableStateOf(WatchService.enabled(this@MainActivity)) }
        val power = getSystemService(PowerManager::class.java)
        val battery = on && !power.isIgnoringBatteryOptimizations(packageName)
        ListItem(
            modifier = Modifier.clickable { on = !on; enableNotifications(on) }.testTag("notifications"),
            leadingContent = { Icon(Icons.Outlined.Notifications, null) },
            headlineContent = { Text(stringResource(R.string.notifications_switch)) },
            supportingContent = { Text(stringResource(R.string.notifications_sub)) },
            trailingContent = { Switch(on, { on = it; enableNotifications(it) }) },
        )
        if (battery) {
            ListItem(
                leadingContent = { Icon(Icons.Outlined.BatteryAlert, null, tint = MaterialTheme.colorScheme.error) },
                headlineContent = { Text(stringResource(R.string.battery_title)) },
                supportingContent = {
                    Column {
                        Text(stringResource(R.string.battery_sub))
                        FilledTonalButton(modifier = Modifier.padding(top = 8.dp), onClick = {
                            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
                        }) { Text(stringResource(R.string.battery_button)) }
                    }
                },
            )
        }
    }

    @Composable
    private fun PaneScreen(host: Host, session: CatalogSession, window: String?, keeping: Boolean?, onBack: () -> Unit) {
        val first = session.attachPane()
        if (first == null) { LaunchedEffect(Unit) { onBack() }; return } // список такую не открывает
        // разделённая сессия: какая половина на экране; смена отпускает одну панель и берёт другую (как iOS switchPane)
        var shown by remember(host, session.id) { mutableStateOf(first.identity) }
        val pane = session.panes.firstOrNull { it.identity == shown && it.held != true && it.endpoint != null } ?: first
        // свайп вбок по терминалу тоже переключает половину (iOS #1324)
        val swipe: ((Int) -> Unit)? = if (session.panes.size > 1) { step -> dev.agdroid.core.PaneSides.beside(session, pane.identity, step)?.let { shown = it } } else null
        val drafts = dev.agdroid.core.ComposeDrafts.of(host.hostKey)
        val kept by drafts.drafts.collectAsState()
        // половина с черновиком закончилась и ушла из разделения: дотянуться до неё больше нельзя — скопировать или
        // выбросить (iOS PaneView `stranded`)
        val stranded = if (kept.isEmpty()) null else drafts.stranded(session.id, pane.identity, session.panes.map { it.identity })
        if (stranded != null) {
            val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
            AlertDialog(onDismissRequest = {}, title = { Text(stringResource(R.string.split_other_ended)) },
                dismissButton = { TextButton(onClick = { drafts.drop(stranded) }, modifier = Modifier.testTag("stranded-discard")) { Text(stringResource(R.string.discard)) } },
                confirmButton = { TextButton(onClick = { clipboard.setText(androidx.compose.ui.text.AnnotatedString(drafts.text(stranded).orEmpty())); drafts.drop(stranded) },
                    modifier = Modifier.testTag("stranded-copy")) { Text(stringResource(R.string.copy_draft)) } })
        }
        // спрятанная строка половин (iOS «Hide split switch»): сторона уходит в подзаголовок, переключает свайп
        val hide = remember { ComposePrefs.hideSplitSwitch(this@MainActivity) }
        val shownSide = if (hide && session.panes.size > 1) shownSideLabel(session, pane.identity) else null
        key(pane.identity) { PaneTerminal(host, session, window, pane, keeping, onBack, swipe, drafts, shownSide) {
            if (session.panes.size > 1 && !hide) PaneSwitcher(session, pane.identity, drafted = kept.keys, drafts = drafts) { shown = it } } }
    }

    @Composable
    private fun PaneTerminal(host: Host, session: CatalogSession, window: String?, pane: dev.agdroid.core.CatalogPane, keeping: Boolean?, onBack: () -> Unit,
                             switchPane: ((Int) -> Unit)?, drafts: dev.agdroid.core.ComposeDrafts, shownSide: String?, header: @Composable () -> Unit) {
        val controller = remember(host, session.id) {
            PaneController({ HostLogin.open(host) }, pane, session.hasAgent,
                // выбор из меню строки держится и при смене половины, пока не вернулись к списку (iOS #1301)
                keepHostSize = { keeping ?: ComposePrefs.keepHostSize(this@MainActivity) })
        }
        DisposableEffect(session.id) { Watching.session = session.id; onDispose { if (Watching.session == session.id) Watching.session = null } }
        val stream = remember(host, session.id) {
            dev.agdroid.ssh.PresentStream({ HostLogin.open(host) }, session.id, pane.identity)
        }
        // в разделённой сессии — половина, которую ведёт телефон: первая — primary
        val side = if (session.panes.size > 1) (if (session.panes.indexOfFirst { it.identity == pane.identity } == 0) "primary" else "split") else null
        val openOriginal: (String, (Boolean) -> Unit) -> Unit = { path, done ->
            thread {
                val reply = runCatching {
                    val c = HostLogin.open(host)
                    try { c.sessionAction(SessionAction.imageArguments(session.id, window, side, path)) } finally { c.close() }
                }.getOrElse { ActionReply.Unanswered }
                done(reply is ActionReply.Ok)
            }
        }
        TerminalScreen(session.name, controller, subtitle = host.name, side = shownSide, onBack = onBack, stream = stream, header = header, switchPane = switchPane,
            drafts = drafts, draftPane = pane.identity, draftSession = session.id, openOriginal = openOriginal, actions = {
            // в разделённой сессии — в показанной половине (`--pane-id`, новый мак)
            CustomCommandsMenu(host, session.id, window, pane.identity.takeIf { session.panes.size > 1 })
        })
    }

    /**
     * «⋮ → Свои команды» мака (iOS CustomCommands, #1272) для терминала и страницы: список `keymap list`, запуск
     * `keymap run` в окне сессии. У agterm-server своих команд нет — меню не показываем; [enabled] — канал живой.
     */
    @Composable
    private fun CustomCommandsMenu(host: Host, session: String, window: String?, pane: String?, enabled: Boolean = true) {
        if (host.kind == "server" || window == null) return
        var commands by remember { mutableStateOf(false) }
        var names by remember { mutableStateOf<List<String>?>(null) }
        var failure by remember { mutableStateOf<String?>(null) }
        var commandOutcome by remember { mutableStateOf<String?>(null) }
        var menu by remember { mutableStateOf(false) }
        LaunchedEffect(enabled) { if (!enabled) { commands = false; menu = false } }
        fun request(arguments: List<String>, operands: List<String> = emptyList(), done: (ActionReply) -> Unit) = thread {
            val reply = runCatching {
                val c = HostLogin.open(host)
                try { c.sessionAction(arguments, operands) } finally { c.close() }
            }.getOrElse { ActionReply.Unanswered }
            runOnUiThread { done(reply) }
        }
        Box {
            IconButton(onClick = { menu = true }, enabled = enabled, modifier = Modifier.testTag("terminal-more")) { Icon(Icons.Outlined.MoreVert, stringResource(R.string.more)) }
            DropdownMenu(menu, { menu = false }) {
                DropdownMenuItem(text = { Text(stringResource(R.string.custom_commands)) }, modifier = Modifier.testTag("custom-commands-open"), onClick = {
                    menu = false; commands = true; names = null; failure = null
                    request(listOf("keymap", "list")) { r ->
                        when (r) {
                            is ActionReply.Ok -> names = ActionReply.commandNames(r.result)
                            is ActionReply.Refused -> failure = r.reason.get(this@MainActivity)
                            ActionReply.TooOld -> failure = getString(R.string.action_too_old, host.name)
                            ActionReply.Unanswered -> failure = getString(R.string.custom_commands_unanswered, host.name)
                        }
                    }
                })
            }
        }
        if (commands) CustomCommandsSheet(host.name, names, failure, onDismiss = { commands = false }, onRun = { name ->
            commands = false
            request(SessionAction.runArguments(session, window, pane), listOf(name)) { r ->
                commandOutcome = when (r) {
                    is ActionReply.Ok -> null
                    is ActionReply.Refused -> r.reason.get(this@MainActivity)
                    ActionReply.TooOld -> getString(R.string.action_too_old, host.name)
                    ActionReply.Unanswered -> getString(R.string.custom_command_unanswered, host.name, name)
                }
            }
        })
        commandOutcome?.let { OutcomeDialog(host.name, it) { commandOutcome = null } }
    }

    @Composable
    private fun HostDetailScreen(host: Host, focus: String?, onBack: () -> Unit, onOpen: (SessionRow.Item, Boolean?) -> Unit, onRemoved: () -> Unit,
                                 onRenamed: (Host) -> Unit = {}) {
        // тот же поток, что у фоновой службы: второй catalog subscribe на тот же мак не открываем
        val stream = remember(host) {
            CatalogHub.shared.acquire(host.streamKey) { HostLogin.open(host) }
        }
        DisposableEffect(stream) { onDispose { CatalogHub.shared.release(host.streamKey, stream) } }
        val state by stream.state.collectAsState()
        SeenWhileLive(host, state.status)
        var confirmForget by remember { mutableStateOf(false) }
        var renamingHost by remember { mutableStateOf(false) }
        val context = LocalContext.current
        // карточка вопроса: id сессии, отправка, итог
        var asking by remember { mutableStateOf<String?>(null) }
        var busy by remember { mutableStateOf(false) }
        var note by remember { mutableStateOf<String?>(null) }
        // действия с сессиями (iOS SessionsView, #1272): один запрос за раз, без повтора — мак мог его уже выполнить
        var creating by remember { mutableStateOf(false) }
        var renaming by remember { mutableStateOf<SessionRow.Item?>(null) }
        var closingGroup by remember { mutableStateOf<Closing?>(null) }
        var working by remember { mutableStateOf<String?>(null) }
        var outcome by remember { mutableStateOf<String?>(null) }
        var created by remember { mutableStateOf<String?>(null) }
        val acting = state.status == CatalogStream.Status.Live && state.fresh && working == null
        fun perform(label: String, unanswered: String, arguments: List<String>, operands: List<String> = emptyList(), onOk: (ActionReply.Ok) -> Unit = {},
                    onRefused: (ActionReply.Refused) -> Unit = { outcome = it.reason.get(this@MainActivity) }) {
            working = label
            thread {
                val reply = runCatching {
                    val c = HostLogin.open(host)
                    try { c.sessionAction(arguments, operands) } finally { c.close() }
                }.getOrElse { ActionReply.Unanswered }
                runOnUiThread {
                    working = null
                    when (reply) {
                        is ActionReply.Ok -> onOk(reply)
                        is ActionReply.Refused -> onRefused(reply)
                        ActionReply.TooOld -> outcome = getString(R.string.action_too_old, host.name)
                        ActionReply.Unanswered -> outcome = unanswered
                    }
                }
            }
        }
        fun create(action: SessionAction, window: String) = perform(getString(R.string.working_creating),
            getString(R.string.action_unanswered_create, host.name), action.arguments(window),
            onOk = { ok -> ok.id?.let { created = it } ?: run { outcome = getString(R.string.action_not_yet) } })
        fun close(group: Closing) = perform(getString(R.string.working_closing, group.name),
            getString(R.string.action_unanswered_close, host.name, group.name),
            SessionAction.closeArguments(group.id, group.catalog, group.companions.map { it.id }),
            onRefused = { refused ->
                // группа могла измениться, пока спрашивали: тогда спросить заново с новым списком компаньонов
                val now = closing(stream.state.value.windows, group.id, group.window)
                if (now != null && now.companions.map { it.id } != group.companions.map { it.id }) closingGroup = now
                else outcome = refused.reason.get(this@MainActivity)
            })
        fun snooze(row: SessionRow.Item, preset: String?, wake: dev.agdroid.core.SnoozeWake?) = perform(
            if (preset == null) getString(R.string.working_wake_mode) else getString(R.string.working_snoozing, row.session.name),
            getString(R.string.action_unanswered_snooze, host.name),
            dev.agdroid.core.Snooze.snoozeArguments(row.snooze?.owner ?: row.session.id, row.window, preset, wake))
        fun unsnooze(row: SessionRow.Item, then: () -> Unit = {}) = perform(getString(R.string.working_unsnoozing, row.session.name),
            getString(R.string.action_unanswered_unsnooze, host.name, row.session.name),
            dev.agdroid.core.Snooze.unsnoozeArguments(row.session.id, row.window), onOk = { then() })
        // не открылась — говорим почему, окном поверх списка, где бы он ни был прокручен (iOS #1423)
        fun open(row: SessionRow.Item, keeping: Boolean?) {
            val why = row.session.notOpening(host.name)
            when {
                why != null -> outcome = why.get(this@MainActivity)
                // усыплённую, чьи уведомления мак держит, сначала будим, как клик на маке (iOS `HostSessions.reach`)
                row.snooze?.held == true && acting -> unsnooze(row) {
                    // пока будили, сессия могла закончиться
                    val now = stream.state.value.rows.firstOrNull { it is SessionRow.Item && it.session.id == row.session.id } as? SessionRow.Item
                    val gone = if (now == null) getString(R.string.session_not_listed) else now.session.notOpening(host.name)?.get(this@MainActivity)
                    if (gone != null) outcome = gone else onOpen(now!!, keeping)
                }
                else -> onOpen(row, keeping)
            }
        }
        val keyChanged = (state.status as? CatalogStream.Status.Refused)?.keyChanged
        if (keyChanged != null) HostKeyMismatchScreen(host.name, pairedFingerprint(host.hostKey), keyChanged, onBack = onBack,
            onRemove = { confirmForget = true })
        else SessionsScreen(
            title = host.name, state = state,
            onOpen = { row -> open(row, null) },
            // другой размер на одно открытие (iOS SessionsView `otherSize`): те же правила snooze, что у нажатия
            otherSize = if (ComposePrefs.keepHostSize(this@MainActivity)) R.string.open_phone_size_once else R.string.open_host_size_once,
            onOpenOtherSize = { row -> open(row, !ComposePrefs.keepHostSize(this@MainActivity)) },
            onRetry = { stream.retryNow() },
            onForget = { confirmForget = true },
            onRenameHost = { renamingHost = true },
            onQuestion = { asking = it.session.id; note = null },
            onBack = onBack,
            rowActions = { row ->
                if (!acting) emptyList()
                else {
                    // как iOS `offered`: snooze-действия усыплённой, потом действия живой; «Усыпить» — у неусыплённой
                    val snoozed = if (row.snooze != null) listOf(RowAction.UNSNOOZE, RowAction.SNOOZE, RowAction.WAKE_MODE) else emptyList()
                    if (!row.session.isLive) snoozed
                    // флаг — только у мака, который их присылает (iOS: `flagged` не nil)
                    else snoozed + listOf(RowAction.RENAME, RowAction.DUPLICATE, RowAction.COMPANION) +
                        (if (row.session.flagged != null) listOf(RowAction.FLAG) else emptyList()) +
                        (if (row.snooze == null) listOf(RowAction.SNOOZE) else emptyList()) +
                        (if (state.checkedClose) listOf(RowAction.CLOSE) else emptyList())
                }
            },
            onSnooze = { row, preset, wake -> snooze(row, preset, wake) },
            onRowAction = { action, row ->
                when (action) {
                    RowAction.RENAME -> renaming = row
                    RowAction.DUPLICATE -> create(SessionAction.Duplicate(row.session.id, row.session.cwd), row.window)
                    RowAction.COMPANION -> create(SessionAction.CompanionOf(row.session.id), row.window)
                    RowAction.CLOSE -> closingGroup = closing(state.windows, row.session.id, row.window)
                        ?: run { outcome = getString(R.string.action_catching_up, host.name); null }
                    RowAction.UNSNOOZE -> unsnooze(row)
                    RowAction.FLAG -> {
                        val on = row.session.flagged != true
                        perform(getString(if (on) R.string.working_flagging else R.string.working_unflagging, row.session.name),
                            getString(R.string.action_unanswered_flag, host.name), SessionAction.flagArguments(row.session, row.window))
                    }
                    RowAction.SNOOZE, RowAction.WAKE_MODE -> {} // подменю в строке
                }
            },
            onNewSession = if (acting) ({ creating = true }) else null,
            initialFolded = remember(host) { dev.agdroid.hosts.Folds.get(this@MainActivity, host) },
            onFolded = { dev.agdroid.hosts.Folds.set(this@MainActivity, host, it) },
            panelLink = { tab ->
                PageLink({ HostLogin.open(host) },
                    tab.window, claim = dev.agdroid.core.PageAttach.panelArgs(tab.window), expectPage = tab.panel.page)
            },
            onPanelCommand = if (acting) ({ verb, tab ->
                perform(getString(if (verb == "close") R.string.working_panel_close else R.string.working_panel_reload),
                    getString(R.string.action_unanswered_panel, host.name), SessionAction.panelArguments(verb, tab.window, tab.panel.page))
            }) else null,
            initialPanelFolded = remember(host) { dev.agdroid.hosts.PanelPrefs.folded(this@MainActivity, host) },
            onPanelFolded = { dev.agdroid.hosts.PanelPrefs.setFolded(this@MainActivity, host, it) },
            initialPanelTab = remember(host) { dev.agdroid.hosts.PanelPrefs.tab(this@MainActivity, host) },
            onPanelTab = { dev.agdroid.hosts.PanelPrefs.setTab(this@MainActivity, host, it) },
        )
        if (creating) NewSessionSheet(state.windows, state.refused, state.loading, onPick = { action, window -> creating = false; create(action, window) }, onDismiss = { creating = false })
        renaming?.let { row ->
            RenameDialog(row.session.name, onDismiss = { renaming = null }, onRename = { name ->
                renaming = null
                perform(getString(R.string.working_renaming, row.session.name), getString(R.string.action_unanswered_rename, host.name, row.session.name),
                    SessionAction.renameArguments(row.session.id, row.window), listOf(name))
            })
        }
        closingGroup?.let { group -> CloseDialog(group, host.name, onClose = { closingGroup = null; close(group) }, onDismiss = { closingGroup = null }) }
        // созданная сессия открывается, как только каталог покажет её живой; не дождались за 10 с — говорим об этом
        created?.let { id ->
            WorkingDialog(stringResource(R.string.working_creating))
            val item = state.rows.firstOrNull { it is SessionRow.Item && it.session.id.equals(id, ignoreCase = true) && it.session.openable } as? SessionRow.Item
            LaunchedEffect(item != null) { if (item != null) { created = null; onOpen(item, null) } }
            LaunchedEffect(id) { kotlinx.coroutines.delay(10_000); if (created == id) { created = null; outcome = getString(R.string.action_not_yet) } }
        }
        working?.let { WorkingDialog(it) }
        outcome?.let { OutcomeDialog(host.name, it) { outcome = null } }
        // из уведомления: как только сессия появится в списке — её вопрос или терминал
        var focusDone by remember(focus) { mutableStateOf(focus == null) }
        if (!focusDone) {
            val target = state.rows.firstOrNull { it is SessionRow.Item && it.session.id == focus } as? SessionRow.Item
            if (target != null) LaunchedEffect(target.session.id) {
                focusDone = true
                if (target.session.question != null) asking = target.session.id
                else target.session.notOpening(host.name)?.let { outcome = it.get(this@MainActivity) } ?: onOpen(target, null)
            } else if (state.fresh) LaunchedEffect(Unit) {
                // окна мака приходят по одному: сессия может быть в том, что ещё не дошло
                kotlinx.coroutines.delay(3_000)
                focusDone = true; outcome = getString(R.string.session_not_listed)
            }
        }
        val row = asking?.let { id -> state.rows.firstOrNull { it is SessionRow.Item && it.session.id == id } as? SessionRow.Item }
        val question = row?.session?.question
        if (asking != null && question == null && !busy) {
            // вопрос ушёл из каталога: ответили, вернули Claude или истёк
            LaunchedEffect(asking) {
                if (note == null) Toast.makeText(context, context.getString(R.string.question_gone), Toast.LENGTH_SHORT).show()
                asking = null
            }
        }
        // следующий шаг AskUserQuestion — новый ask: старая подпись к нему не относится
        val askId = question?.ask?.get("id")?.toString()
        LaunchedEffect(askId) { if (!busy) note = null }
        if (row != null && question != null) QuestionCard(
            session = row.session.name, question = question, busy = busy, note = note,
            onAnswer = { _, answer ->
                busy = true; note = null
                thread {
                    val outcome = runCatching {
                        val c = HostLogin.open(host)
                        try { c.answerQuestion(question.pane, answer) } finally { c.close() }
                    }.getOrElse { AnswerOutcome.Unknown(UiText.from(it)) }
                    runOnUiThread {
                        busy = false
                        when (outcome) {
                            AnswerOutcome.Accepted -> { note = getString(R.string.answer_sent); Toast.makeText(context, getString(R.string.answer_sent), Toast.LENGTH_SHORT).show() }
                            AnswerOutcome.Ended -> { note = getString(R.string.answer_ended) }
                            AnswerOutcome.Misfit -> note = getString(R.string.answer_misfit)
                            is AnswerOutcome.Unknown -> note = getString(R.string.answer_unknown, outcome.reason.get(this@MainActivity))
                        }
                    }
                }
            },
            onOpenSession = { asking = null; open(row, null) },
            onDismiss = { asking = null },
        )
        // имя хоста живёт только на телефоне (на iPhone оно задаётся при добавлении): мак об этом не знает
        if (renamingHost) HostNameDialog(host.name, onDismiss = { renamingHost = false }, onSave = { renamingHost = false; onRenamed(host.copy(name = it.ifEmpty { Host.nameAt(host.address) })) })
        if (confirmForget) AlertDialog(
            onDismissRequest = { confirmForget = false },
            title = { Text(stringResource(R.string.forget_title, host.name)) },
            text = { Text(stringResource(R.string.forget_text)) },
            confirmButton = { TextButton(onClick = { confirmForget = false; onRemoved() }) { Text(stringResource(R.string.forget)) } },
            dismissButton = { TextButton(onClick = { confirmForget = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}
