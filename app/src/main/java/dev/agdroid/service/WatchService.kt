package dev.agdroid.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import dev.agdroid.R
import dev.agdroid.core.AlertRules
import dev.agdroid.hosts.Host
import dev.agdroid.hosts.HostStore
import dev.agdroid.ssh.CatalogHub
import dev.agdroid.ssh.HostLogin
import dev.agdroid.ssh.HostWatch
import dev.agdroid.ui.MainActivity

/**
 * Фоновое наблюдение за маками (этап 7, вариант B): держит поток каталога по каждому маку и показывает
 * уведомление, когда сессия ждёт ответа и мак свободен. Сервер и сторонние сервисы не нужны.
 */
class WatchService : Service() {

    private val watches = mutableMapOf<String, HostWatch>()
    private val notifyWorker = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "watch-notify").apply { isDaemon = true }
    }
    @Volatile private var destroyed = false
    private var watchingAway: Boolean? = null
    /** Test hooks invoked before O(1) admission and before off-lock NotificationManager IPC on [notifyWorker]. */
    @Volatile internal var beforeNotifyEffect: ((AlertRules.Alert) -> Unit)? = null
    @Volatile internal var beforeSettleEffect: ((Set<String>) -> Unit)? = null
    @Volatile internal var beforeNotifyIpc: ((AlertRules.Alert) -> Unit)? = null
    @Volatile internal var beforeSettleIpc: ((Set<String>) -> Unit)? = null
    @Volatile internal var onNotifyIpcExecuted: ((AlertRules.Alert) -> Unit)? = null
    @Volatile internal var onCancelIpcExecuted: ((String) -> Unit)? = null
    @Volatile internal var onWorkerEffectDone: (() -> Unit)? = null
    /** Маки, за которыми следим: весь [Host], а не адрес — новый ключ мака или имя в уведомлениях тоже пересобирают слежение. */
    internal var watched: Set<Host> = emptySet()
        private set

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        channels(this)
        val hosts = HostStore(this).all()
        startForeground(ONGOING_ID, ongoing(hosts.size), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        // для E2E в отладочной сборке: считать мак свободным, чтобы уведомление пришло без блокировки экрана
        val assumeAway = dev.agdroid.BuildConfig.DEBUG && intent?.getBooleanExtra(EXTRA_ASSUME_AWAY, false) == true
        // пересоздаём при смене маков и при смене режима: иначе отладочное «мак свободен» пережило бы обычный запуск
        if (assumeAway != watchingAway || hosts.toSet() != watched) {
            watchingAway = assumeAway
            watched = hosts.toSet()
            watches.values.forEach { it.stop() }
            watches.clear()
            hosts.forEach { h ->
                val connect = { HostLogin.open(h) }
                val w = HostWatch(
                    connect = connect,
                    acquire = { CatalogHub.shared.acquire(h.streamKey, connect) },
                    release = { CatalogHub.shared.release(h.streamKey, it) },
                    onAlert = { notify(h, it) },
                    onSettled = { waiting -> settle(h, waiting) },
                    deliverAlert = { alert, gate -> notify(h, alert, gate) },
                    deliverSettled = { waiting, gate -> settle(h, waiting, gate) },
                    watching = { Watching.session },
                    watchingLeaveSeq = Watching.leaveSeq,
                    assumeAway = assumeAway,
                )
                watches[key(h)] = w
                w.start()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        destroyed = true
        watches.values.forEach { it.stop() }
        watches.clear()
        notifyWorker.shutdown()
        super.onDestroy()
    }

    private fun key(h: Host) = "${h.user}@${h.address}:${h.port}"

    private fun ongoing(n: Int): Notification =
        Notification.Builder(this, CH_ONGOING)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(getString(R.string.watch_title))
            .setContentText(if (n == 1) getString(R.string.watch_text) else getString(R.string.watch_text_many, n))
            .setContentIntent(open(this, null, null, 0))
            .setOngoing(true)
            .build()

    internal fun notify(h: Host, a: AlertRules.Alert, gate: HostWatch.EffectGate? = null): Boolean {
        val title = dev.agdroid.core.TextSymbols.plain("${h.name}: ${a.sessionName}")
        val text = when {
            a.questionId == null -> getString(R.string.alert_waiting)
            a.questionTitle != null -> getString(R.string.alert_question_title, a.questionTitle)
            else -> getString(R.string.alert_question)
        }
        val id = a.sessionId.hashCode()
        val public = Notification.Builder(this, CH_WAITING).setSmallIcon(R.drawable.ic_notify).setContentTitle(getString(R.string.app_name)).setContentText(getString(R.string.alert_public)).build()
        val n = Notification.Builder(this, CH_WAITING)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setVisibility(Notification.VISIBILITY_PRIVATE) // на экране блокировки без названия и текста вопроса
            .setPublicVersion(public)
            .setAutoCancel(true)
            .setContentIntent(open(this, h, a.sessionId, id))
            .setExtras(android.os.Bundle().apply { putString(EXTRA_SESSION, a.sessionId) })
            .build()
        beforeNotifyEffect?.invoke(a)
        if (gate == null) {
            getSystemService(NotificationManager::class.java).notify(key(h), id, n)
            onNotifyIpcExecuted?.invoke(a)
            return true
        }
        val hostTag = key(h)
        // Admit O(1) under CatalogStream.stateLock (no IPC under the lock), then deliver on the serialized
        // service worker after rechecking watcher/snapshot/watching validity with ZERO locks held during IPC.
        return gate.admit {
            if (!destroyed && !notifyWorker.isShutdown) {
                val submitted = runCatching {
                    notifyWorker.execute {
                        var delivered = false
                        try {
                            beforeNotifyIpc?.invoke(a)
                            if (!destroyed && gate.stillValidForDelivery()) {
                                getSystemService(NotificationManager::class.java).notify(hostTag, id, n)
                                delivered = true
                                gate.onDelivered()
                                onNotifyIpcExecuted?.invoke(a)
                            }
                        } finally {
                            if (!delivered) gate.onDropped()
                            onWorkerEffectDone?.invoke()
                        }
                    }
                }.isSuccess
                if (!submitted) gate.onDropped()
            } else {
                gate.onDropped()
            }
        }
    }

    /** Снимает уведомления этого хоста о сессиях, что уже не ждут (iOS PushAlert `settled`, `unlisted`). */
    internal fun settle(h: Host, waiting: Set<String>, gate: HostWatch.EffectGate? = null) {
        beforeSettleEffect?.invoke(waiting)
        val hostTag = key(h)
        if (gate == null) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.activeNotifications.filter { it.tag == hostTag && it.notification.extras.getString(EXTRA_SESSION) !in waiting }
                .forEach {
                    nm.cancel(it.tag, it.id)
                    onCancelIpcExecuted?.invoke(it.notification.extras.getString(EXTRA_SESSION).orEmpty())
                }
            return
        }
        gate.admit {
            if (!destroyed && !notifyWorker.isShutdown) {
                runCatching {
                    notifyWorker.execute {
                        try {
                            beforeSettleIpc?.invoke(waiting)
                            if (!destroyed && gate.stillValidForDelivery()) {
                                val nm = getSystemService(NotificationManager::class.java)
                                val onlyConfirmed = gate.confirmedSettled
                                val stale = nm.activeNotifications.filter { sbn ->
                                    if (sbn.tag != hostTag) return@filter false
                                    val sid = sbn.notification.extras.getString(EXTRA_SESSION)
                                    if (onlyConfirmed != null) sid in onlyConfirmed else sid !in waiting
                                }
                                for (sbn in stale) {
                                    if (destroyed || !gate.stillValidForDelivery()) break
                                    nm.cancel(sbn.tag, sbn.id)
                                    onCancelIpcExecuted?.invoke(sbn.notification.extras.getString(EXTRA_SESSION).orEmpty())
                                }
                            }
                        } finally {
                            onWorkerEffectDone?.invoke()
                        }
                    }
                }
            }
        }
    }

    companion object {
        const val CH_WAITING = "waiting"
        const val CH_ONGOING = "watch"
        const val ONGOING_ID = 1
        const val EXTRA_HOST = "host"
        const val EXTRA_SESSION = "session"
        const val EXTRA_ASSUME_AWAY = "assumeAway"
        private const val PREFS = "watch"

        fun enabled(c: Context) = c.getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean("on", false)

        fun setEnabled(c: Context, on: Boolean) {
            c.getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("on", on).apply()
            if (on) start(c) else c.stopService(Intent(c, WatchService::class.java))
        }

        /** Список маков сменился (сопряжение, «Забыть», имя): служба читает его только при запуске. */
        fun sync(c: Context) {
            if (!enabled(c)) return
            if (HostStore(c).all().isEmpty()) c.stopService(Intent(c, WatchService::class.java)) else start(c)
        }

        fun start(c: Context, assumeAway: Boolean = false) {
            if (HostStore(c).all().isEmpty()) return
            c.startForegroundService(Intent(c, WatchService::class.java).putExtra(EXTRA_ASSUME_AWAY, assumeAway))
        }

        fun channels(c: Context) {
            val nm = c.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CH_WAITING, c.getString(R.string.channel_waiting), NotificationManager.IMPORTANCE_HIGH)
                .apply { description = c.getString(R.string.channel_waiting_desc) })
            nm.createNotificationChannel(NotificationChannel(CH_ONGOING, c.getString(R.string.channel_watch), NotificationManager.IMPORTANCE_MIN)
                .apply { description = c.getString(R.string.channel_watch_desc) })
        }

        private fun open(c: Context, h: Host?, session: String?, req: Int): PendingIntent {
            val i = Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            if (h != null) i.putExtra(EXTRA_HOST, "${h.user}@${h.address}:${h.port}")
            if (session != null) i.putExtra(EXTRA_SESSION, session)
            return PendingIntent.getActivity(c, req, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
    }
}

/** Какая сессия сейчас открыта терминалом на телефоне: по ней не уведомляем; при уходе будим [HostWatch]. */
object Watching {
    private val lock = Any()
    @Volatile private var current: String? = null
    private val _leaveSeq = kotlinx.coroutines.flow.MutableStateFlow(0L)
    /** Monotonic counter bumped on every leave from a non-null session (never conflated by null->id->null). */
    val leaveSeq: kotlinx.coroutines.flow.StateFlow<Long> = _leaveSeq
    var session: String?
        get() = current
        set(value) {
            synchronized(lock) {
                val prev = current
                current = value
                if (prev != null && prev != value) {
                    _leaveSeq.value = _leaveSeq.value + 1L
                }
            }
        }
}
