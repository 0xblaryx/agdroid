package dev.agdroid.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.outlined.QrCodeScanner
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import dev.agdroid.R
import dev.agdroid.core.PairingCode
import dev.agdroid.hosts.Host
import dev.agdroid.hosts.HostRegistry
import dev.agdroid.hosts.KeystorePhoneKey
import dev.agdroid.hosts.PairingClock
import dev.agdroid.hosts.PairingSession
import dev.agdroid.hosts.PairingState
import dev.agdroid.hosts.PairingTiming
import dev.agdroid.hosts.PairingTransport
import dev.agdroid.hosts.PhoneKey
import dev.agdroid.hosts.SshPairingTransport
import dev.agdroid.hosts.SystemPairingClock
import dev.agdroid.hosts.cleanPhoneName

/**
 * Экран добавления хоста (по iOS `ios/App/Views/AddHostView.swift`, Material 3):
 * сканирование или ввод кода, прогресс и крупные цифры подтверждения (40sp),
 * контекстные «Повторить» / «Сканировать заново» и подтверждение сопряжения с именем хоста.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddHostScreen(
    store: HostRegistry,
    initialPhoneName: String,
    onSavePhoneName: (String) -> Unit,
    onBack: () -> Unit,
    onDone: (Host) -> Unit,
    key: PhoneKey = KeystorePhoneKey,
    transport: PairingTransport = SshPairingTransport,
    clock: PairingClock = SystemPairingClock,
    timing: PairingTiming = PairingTiming(),
    isCredentialHandoff: (PairingSession) -> Boolean = { it.isAwaitingOwnCredentialHandoff() },
    scanner: (@Composable (onCode: (String) -> Unit, onClose: () -> Unit) -> Unit)? = null,
) {
    val ctx = LocalContext.current
    val focus = LocalFocusManager.current
    var phoneName by remember { mutableStateOf(initialPhoneName) }
    var codeText by remember { mutableStateOf("") }
    var scanProblem by remember { mutableStateOf<String?>(null) }
    var scanning by remember { mutableStateOf(false) }
    val scanningRef = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    var scanOpening by remember { mutableIntStateOf(0) }
    val activeScanOpening = remember { java.util.concurrent.atomic.AtomicInteger(0) }
    var session by remember { mutableStateOf<PairingSession?>(null) }
    // синхронные флаги, чтобы запоздавший callback QR после Close/Back/ON_STOP или двойная отправка до рекомпозиции не запустили сопряжение
    val screenActive = remember { java.util.concurrent.atomic.AtomicBoolean(true) }
    val activeSessionRef = remember { java.util.concurrent.atomic.AtomicReference<PairingSession?>(null) }
    val state = session?.state?.collectAsState()?.value
    val pairedHost = (state as? PairingState.Paired)?.host
    var editedHostName by remember(pairedHost?.streamKey) { mutableStateOf<String?>(null) }

    // ON_STOP приостанавливает попытку (кроме собственного API 29 credential handoff) и инвалидирует старое открытие сканера;
    // ON_RESUME возобновляет и перевзводит сканер
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> {
                    val active = activeSessionRef.get()
                    if (active != null && !isCredentialHandoff(active)) active.suspend()
                    if (scanningRef.get()) activeScanOpening.incrementAndGet()
                }
                Lifecycle.Event.ON_RESUME -> {
                    activeSessionRef.get()?.resume()
                    if (scanningRef.get() && activeSessionRef.get() == null) {
                        scanOpening = activeScanOpening.incrementAndGet()
                    }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // уход с экрана в любом случае останавливает активную попытку сопряжения и закрывает приём коллбэков
    DisposableEffect(Unit) {
        onDispose {
            screenActive.set(false)
            activeScanOpening.incrementAndGet()
            activeSessionRef.getAndSet(null)?.cancel()
        }
    }

    fun canAcceptSubmission(): Boolean =
        screenActive.get() &&
            lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
            activeSessionRef.get() == null

    fun commitHostName(host: Host): Host? {
        val typed = editedHostName
        if (typed == null) {
            return store.findMatching(host)
        }
        val nextName = typed.trim().ifEmpty { Host.nameAt(host.address) }
        if (nextName == host.name) {
            return store.findMatching(host)
        }
        return store.updateIfPresent(
            host.address, host.port, host.user, host.hostKey,
            notify = true,
            recordId = host.recordId,
            strictRecordId = true,
        ) {
            it.copy(name = nextName)
        }
    }

    fun handleBack() {
        screenActive.set(false)
        activeScanOpening.incrementAndGet()
        val host = pairedHost
        if (host != null) {
            commitHostName(host)
            onBack()
            return
        }
        activeSessionRef.getAndSet(null)?.cancel()
        session = null
        onBack()
    }

    fun handleDone(host: Host) {
        screenActive.set(false)
        activeScanOpening.incrementAndGet()
        val finalHost = commitHostName(host)
        if (finalHost != null) onDone(finalHost) else onBack()
    }

    fun startPairing(raw: String) {
        if (!screenActive.get()) return
        // начальный запуск допустим только на активном RESUMED-экране (очередной скан после ON_STOP не тратит инвайт)
        if (!lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        // допускается ровно одна начальная отправка, как в iOS AddHostView.swift:109
        if (activeSessionRef.get() != null) return
        focus.clearFocus()
        val parsed = try {
            PairingCode.parse(raw)
        } catch (e: PairingCode.Error) {
            scanProblem = e.text.get(ctx)
            return
        }
        val effectiveName = phoneName.ifEmpty { initialPhoneName }.ifEmpty { "android" }
        val next = PairingSession(parsed, store, effectiveName, key, transport, clock, timing)
        if (!activeSessionRef.compareAndSet(null, next)) return
        activeScanOpening.incrementAndGet()
        scanningRef.set(false)
        scanProblem = null
        scanning = false
        session = next
        next.start()
    }

    BackHandler(enabled = true) { handleBack() }

    Scaffold(
        modifier = Modifier.readableScreen(MaterialTheme.colorScheme.background),
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.hosts_add)) },
                navigationIcon = {
                    IconButton(onClick = { handleBack() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back))
                    }
                },
                actions = {
                    if (pairedHost != null) {
                        TextButton(
                            onClick = { handleDone(pairedHost) },
                            modifier = Modifier.testTag("pairing-done"),
                        ) {
                            Text(stringResource(R.string.pair_done))
                        }
                    }
                },
            )
        },
    ) { inner ->
        Column(
            Modifier
                .padding(inner)
                .readable()
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val activeSession = session
            val activeState = state
            if (activeSession == null || activeState == null) {
                AddHostInputForm(
                    phoneName = phoneName,
                    onPhoneNameChange = { typed ->
                        phoneName = cleanPhoneName(typed)
                        onSavePhoneName(phoneName)
                    },
                    codeText = codeText,
                    onCodeTextChange = { codeText = it },
                    scanning = scanning,
                    scanOpening = scanOpening,
                    onOpenScanner = {
                        scanOpening = activeScanOpening.incrementAndGet()
                        scanningRef.set(true)
                        scanning = true
                    },
                    onCloseScanner = { opening ->
                        // синхронная инвалидация ровно этого открытия сканера: старый Close не закроет новое открытие
                        if (!activeScanOpening.compareAndSet(opening, opening + 1)) return@AddHostInputForm
                        scanningRef.set(false)
                        scanning = false
                    },
                    isScanOpeningCurrent = { opening -> activeScanOpening.get() == opening },
                    canAcceptScan = ::canAcceptSubmission,
                    problem = scanProblem,
                    scanner = scanner,
                    onSubmit = ::startPairing,
                )
            } else {
                PairingProgressContent(
                    session = activeSession,
                    state = activeState,
                    editedHostName = editedHostName,
                    onHostNameChange = { editedHostName = it },
                    onRetry = { activeSession.start() },
                    onScanAgain = {
                        activeSessionRef.compareAndSet(activeSession, null)
                        activeSession.cancel()
                        session = null
                        codeText = ""
                        scanProblem = null
                    },
                    onDone = ::handleDone,
                )
            }
        }
    }
}

@Composable
private fun AddHostInputForm(
    phoneName: String,
    onPhoneNameChange: (String) -> Unit,
    codeText: String,
    onCodeTextChange: (String) -> Unit,
    scanning: Boolean,
    scanOpening: Int,
    onOpenScanner: () -> Unit,
    onCloseScanner: (Int) -> Unit,
    isScanOpeningCurrent: (Int) -> Boolean,
    canAcceptScan: () -> Boolean,
    problem: String?,
    scanner: (@Composable (onCode: (String) -> Unit, onClose: () -> Unit) -> Unit)?,
    onSubmit: (String) -> Unit,
) {
    Text(
        stringResource(R.string.add_hint),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    OutlinedTextField(
        value = phoneName,
        onValueChange = onPhoneNameChange,
        label = { Text(stringResource(R.string.add_name)) },
        supportingText = { Text(stringResource(R.string.add_name_sub)) },
        singleLine = true,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("add-name"),
        keyboardOptions = KeyboardOptions(
            autoCorrectEnabled = false,
            capitalization = KeyboardCapitalization.None,
        ),
    )

    if (scanning) {
        val currentOpening = scanOpening
        val onScanned: (String) -> Unit = { scanned ->
            // проверяем передний план (RESUMED) ДО закрытия сканера и подстановки текста,
            // чтобы скан в STARTED (между PAUSE и STOP) не погасил сканер без запуска сопряжения
            if (isScanOpeningCurrent(currentOpening) && canAcceptScan()) {
                onCloseScanner(currentOpening)
                onCodeTextChange(scanned)
                onSubmit(scanned)
            }
        }
        val onCloseCurrent: () -> Unit = { onCloseScanner(currentOpening) }
        // QrScanner не пересоздаётся целиком при ON_RESUME, чтобы сохранить историю запроса разрешения камеры;
        // sessionKey перевзводит только CameraPreview и токен выдачи результата
        if (scanner != null) scanner(onScanned, onCloseCurrent)
        else QrScanner(onCode = onScanned, onClose = onCloseCurrent, sessionKey = currentOpening)
    } else {
        Button(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("add-scan"),
            onClick = onOpenScanner,
        ) {
            Icon(Icons.Outlined.QrCodeScanner, null)
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.add_scan))
        }
    }

    OutlinedTextField(
        value = codeText,
        onValueChange = onCodeTextChange,
        label = { Text(stringResource(R.string.add_code_field)) },
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
        keyboardActions = KeyboardActions(onGo = { if (codeText.isNotBlank()) onSubmit(codeText.trim()) }),
    )

    val ready = codeText.isNotBlank()
    if (ready) {
        Button(
            onClick = { onSubmit(codeText.trim()) },
            modifier = Modifier
                .fillMaxWidth()
                .testTag("add-by-text"),
        ) { Text(stringResource(R.string.add_by_text)) }
    } else {
        OutlinedButton(
            onClick = {},
            modifier = Modifier
                .fillMaxWidth()
                .testTag("add-by-text"),
            enabled = false,
        ) { Text(stringResource(R.string.add_by_text)) }
    }

    if (problem != null) {
        Text(
            problem,
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.testTag("add-problem"),
        )
    }
}

@Composable
private fun PairingProgressContent(
    session: PairingSession,
    state: PairingState,
    editedHostName: String?,
    onHostNameChange: (String) -> Unit,
    onRetry: () -> Unit,
    onScanAgain: () -> Unit,
    onDone: (Host) -> Unit,
) {
    val ctx = LocalContext.current
    val hostLabel = Host.nameAt(session.code.host)
    val muted = MaterialTheme.colorScheme.onSurfaceVariant

    when (state) {
        PairingState.Connecting -> {
            Column(
                Modifier
                    .fillMaxWidth()
                    .testTag("pairing-state"),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(12.dp))
                    Text(
                        stringResource(R.string.pair_connecting_title, hostLabel),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Text(stringResource(R.string.pair_connecting_sub), color = muted)
            }
        }

        PairingState.WaitingForHost -> {
            Row(
                Modifier
                    .fillMaxWidth()
                    .testTag("pairing-state"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(12.dp))
                Text(
                    stringResource(R.string.pair_waiting_host, hostLabel),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }

        is PairingState.Confirming -> {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(vertical = 12.dp)
                    .testTag("pairing-state"),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    stringResource(R.string.pair_confirm_title, hostLabel),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    "${state.digits.take(3)} ${state.digits.drop(3)}",
                    fontSize = 40.sp,
                    fontWeight = FontWeight.SemiBold,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.testTag("pairing-digits"),
                )
                Text(
                    stringResource(R.string.pair_confirm_sub, hostLabel),
                    color = muted,
                    textAlign = TextAlign.Center,
                )
            }
        }

        PairingState.Finishing -> {
            Row(
                Modifier
                    .fillMaxWidth()
                    .testTag("pairing-state"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(12.dp))
                Text(
                    stringResource(R.string.pair_finishing),
                    style = MaterialTheme.typography.titleMedium,
                )
            }
        }

        PairingState.NotConfirmed -> {
            PairingErrorBlock(
                message = stringResource(R.string.pair_not_confirmed, hostLabel),
                canRetry = false,
                onRetry = onRetry,
                onScanAgain = onScanAgain,
            )
        }

        PairingState.CodeRefused -> {
            PairingErrorBlock(
                message = stringResource(R.string.pair_code_refused, hostLabel),
                canRetry = false,
                onRetry = onRetry,
                onScanAgain = onScanAgain,
            )
        }

        PairingState.KeyRefused -> {
            PairingErrorBlock(
                message = stringResource(R.string.pair_key_refused, hostLabel),
                canRetry = true,
                onRetry = onRetry,
                onScanAgain = onScanAgain,
            )
        }

        is PairingState.PresenceNeeded -> {
            PairingErrorBlock(
                message = state.text.get(ctx),
                canRetry = true,
                onRetry = onRetry,
                onScanAgain = onScanAgain,
            )
        }

        is PairingState.HostKeyNotInCode -> {
            Column(
                Modifier
                    .fillMaxWidth()
                    .testTag("pairing-state"),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    stringResource(R.string.pair_other_server_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.error,
                )
                Text(state.text.get(ctx))
                Button(
                    onClick = onScanAgain,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("pairing-scan-again"),
                ) { Text(stringResource(R.string.pair_scan_again)) }
            }
        }

        is PairingState.HostKeyChanged -> {
            Column(
                Modifier
                    .fillMaxWidth()
                    .testTag("pairing-state"),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    state.text.get(ctx),
                    color = MaterialTheme.colorScheme.error,
                )
                Button(
                    onClick = onScanAgain,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("pairing-scan-again"),
                ) { Text(stringResource(R.string.pair_scan_again)) }
            }
        }

        is PairingState.Duplicate -> {
            PairingErrorBlock(
                message = stringResource(R.string.pair_already_detail, state.existingName),
                canRetry = false,
                onRetry = onRetry,
                onScanAgain = onScanAgain,
            )
        }

        is PairingState.Failed -> {
            PairingErrorBlock(
                message = stringResource(R.string.failed_with, state.text.get(ctx)),
                canRetry = true,
                onRetry = onRetry,
                onScanAgain = onScanAgain,
            )
        }

        PairingState.Removed -> {
            PairingErrorBlock(
                message = stringResource(R.string.pair_host_removed),
                canRetry = false,
                onRetry = onRetry,
                onScanAgain = onScanAgain,
            )
        }

        is PairingState.Paired -> {
            val host = state.host
            Column(
                Modifier
                    .fillMaxWidth()
                    .testTag("pairing-state"),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        Icons.Filled.CheckCircle,
                        contentDescription = null,
                        tint = StatusColors.completed,
                        modifier = Modifier.size(48.dp),
                    )
                    Text(
                        stringResource(R.string.pair_paired),
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                }

                OutlinedTextField(
                    value = editedHostName ?: host.name,
                    onValueChange = onHostNameChange,
                    label = { Text(stringResource(R.string.session_name)) },
                    placeholder = { Text(Host.nameAt(host.address)) },
                    supportingText = { Text(stringResource(R.string.session_rename_hint)) },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("pairing-host-name"),
                    keyboardOptions = KeyboardOptions(
                        autoCorrectEnabled = false,
                        capitalization = KeyboardCapitalization.None,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(onDone = { onDone(host) }),
                )

                Column(Modifier.fillMaxWidth()) {
                    ListItem(
                        modifier = Modifier.groupedItem(0, 2, dividerInset = 16.dp),
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        headlineContent = { Text(stringResource(R.string.pair_host_label)) },
                        trailingContent = { Text(host.address, color = muted) },
                    )
                    ListItem(
                        modifier = Modifier.groupedItem(1, 2, dividerInset = 16.dp),
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        headlineContent = { Text(stringResource(R.string.pair_account_label)) },
                        trailingContent = { Text(host.user, color = muted) },
                    )
                }
            }
        }
    }
}

@Composable
private fun PairingErrorBlock(
    message: String,
    canRetry: Boolean,
    onRetry: () -> Unit,
    onScanAgain: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .testTag("pairing-state"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(message, style = MaterialTheme.typography.bodyLarge)
        if (canRetry) {
            Button(
                onClick = onRetry,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("pairing-retry"),
            ) { Text(stringResource(R.string.retry)) }
            OutlinedButton(
                onClick = onScanAgain,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("pairing-scan-again"),
            ) { Text(stringResource(R.string.pair_scan_again)) }
        } else {
            Button(
                onClick = onScanAgain,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("pairing-scan-again"),
            ) { Text(stringResource(R.string.pair_scan_again)) }
        }
    }
}
