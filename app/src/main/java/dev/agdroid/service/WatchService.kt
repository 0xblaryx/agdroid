package dev.agdroid.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.IBinder
import dev.agdroid.R
import dev.agdroid.core.ActiveTarget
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
    private var watchingAway: Boolean? = null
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
                val hk = hostKey(h)
                val w = HostWatch(
                    connect = connect,
                    acquire = { CatalogHub.shared.acquire(h.streamKey, connect) },
                    release = { CatalogHub.shared.release(h.streamKey, it) },
                    onAlert = { notify(h, it) },
                    onSettledTargets = { waiting -> settleTargets(h, waiting) },
                    isWatching = { window, sessionId -> Watching.active?.matches(hk, window, sessionId) == true },
                    assumeAway = assumeAway,
                )
                watches[hk] = w
                w.start()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        watches.values.forEach { it.stop() }
        watches.clear()
        super.onDestroy()
    }

    private fun ongoing(n: Int): Notification =
        Notification.Builder(this, CH_ONGOING)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(getString(R.string.watch_title))
            .setContentText(if (n == 1) getString(R.string.watch_text) else getString(R.string.watch_text_many, n))
            .setContentIntent(ongoingIntent(this))
            .setOngoing(true)
            .build()

    internal fun notify(h: Host, a: AlertRules.Alert) {
        val title = dev.agdroid.core.TextSymbols.plain("${h.name}: ${a.sessionName}")
        val text = when {
            a.questionId == null -> getString(R.string.alert_waiting)
            a.questionTitle != null -> getString(R.string.alert_question_title, a.questionTitle)
            else -> getString(R.string.alert_question)
        }
        val hk = hostKey(h)
        val id = notificationId(hk, a.window, a.sessionId)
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
            .setContentIntent(contentIntent(this, h, a))
            .setExtras(android.os.Bundle().apply {
                putString(EXTRA_HOST, hk)
                putString(EXTRA_WINDOW, a.window)
                putString(EXTRA_SESSION, a.sessionId)
                a.pane?.let { putString(EXTRA_PANE, it) }
                a.questionId?.let { putString(EXTRA_QUESTION, it) }
            })
            .build()
        getSystemService(NotificationManager::class.java).notify(hk, id, n)
    }

    /** Снимает уведомления этого хоста о сессиях, что уже не ждут (iOS PushAlert `settled`, `unlisted`). */
    internal fun settle(h: Host, waiting: Set<String>) {
        val nm = getSystemService(NotificationManager::class.java)
        val hk = hostKey(h)
        nm.activeNotifications.filter { it.tag == hk && it.notification.extras.getString(EXTRA_SESSION) !in waiting }
            .forEach { nm.cancel(it.tag, it.id) }
    }

    /** Снимает устаревшие уведомления этого хоста с учётом `(window, session)` — закрытие W1 снимает его уведомление даже при ждущей W2. */
    internal fun settleTargets(h: Host, waiting: Set<Pair<String, String>>) {
        val nm = getSystemService(NotificationManager::class.java)
        val hk = hostKey(h)
        nm.activeNotifications.filter { n ->
            if (n.tag != hk) return@filter false
            val sid = n.notification.extras.getString(EXTRA_SESSION)?.uppercase() ?: return@filter true
            val win = n.notification.extras.getString(EXTRA_WINDOW)?.uppercase() ?: return@filter true
            (win to sid) !in waiting
        }.forEach { nm.cancel(it.tag, it.id) }
    }

    companion object {
        const val CH_WAITING = "waiting"
        const val CH_ONGOING = "watch"
        const val ONGOING_ID = 1
        const val EXTRA_HOST = "host"
        const val EXTRA_WINDOW = "window"
        const val EXTRA_SESSION = "session"
        const val EXTRA_PANE = "pane"
        const val EXTRA_QUESTION = "question"
        const val EXTRA_ASSUME_AWAY = "assumeAway"
        private const val PREFS = "watch"

        fun hostKey(h: Host): String = "${h.user}@${h.address}:${h.port}"

        /** Стабильный id уведомления и requestCode для `(host, window, session)`, не совпадающий с [ONGOING_ID]. */
        internal fun notificationId(hostKey: String, window: String?, sessionId: String): Int {
            val h = Triple(hostKey, window.orEmpty().uppercase(), sessionId.uppercase()).hashCode()
            return if (h == ONGOING_ID) ONGOING_ID + 1 else h
        }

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

        private fun ongoingIntent(c: Context): PendingIntent {
            val i = Intent(c, MainActivity::class.java)
                .setData(Uri.parse("agdroid://notify/ongoing"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            return PendingIntent.getActivity(c, 0, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }

        /**
         * Отдельный `PendingIntent` на каждый `(host, window, session)`: уникальный data URI гарантирует,
         * что `Intent.filterEquals` не склеит уведомления с одинаковым `sessionId` на разных хостах.
         */
        internal fun contentIntent(c: Context, h: Host, a: AlertRules.Alert): PendingIntent {
            val hk = hostKey(h)
            val uri = Uri.Builder()
                .scheme("agdroid")
                .authority("notify")
                .appendPath(hk)
                .appendPath(a.window.uppercase())
                .appendPath(a.sessionId.uppercase())
                .build()
            val i = Intent(c, MainActivity::class.java)
                .setData(uri)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(EXTRA_HOST, hk)
                .putExtra(EXTRA_WINDOW, a.window)
                .putExtra(EXTRA_SESSION, a.sessionId)
            a.pane?.let { i.putExtra(EXTRA_PANE, it) }
            a.questionId?.let { i.putExtra(EXTRA_QUESTION, it) }
            val req = notificationId(hk, a.window, a.sessionId)
            return PendingIntent.getActivity(c, req, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
    }
}

/** Активная сессия (терминал или страница) на переднем плане: уведомления по ней подавляются. */
object Watching {
    @Volatile var active: ActiveTarget? = null
}
