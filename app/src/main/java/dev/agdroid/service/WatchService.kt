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
                val hostTag = WatchNotifications.hostTag(h)
                val watchRef = java.util.concurrent.atomic.AtomicReference<HostWatch?>()
                val isOwner: () -> Boolean = { synchronized(watches) { watches[hostTag] === watchRef.get() } }
                val w = HostWatch(
                    connect = connect,
                    acquire = { CatalogHub.shared.acquire(h.streamKey, connect) },
                    release = { CatalogHub.shared.release(h.streamKey, it) },
                    onAlert = { notify(h, it) },
                    deliverAlert = { alert, admit -> WatchNotifications.notify(this, h, alert) { isOwner() && admit() } },
                    deliverWindowSettled = { window, waiting, admit ->
                        WatchNotifications.settleWindow(this, h, window, waiting) { isOwner() && admit() }
                    },
                    deliverWindowsListed = { listed, admit ->
                        WatchNotifications.settleUnlisted(this, h, listed) { isOwner() && admit() }
                    },
                    deliverAllSettled = { waitingByWindow, admit ->
                        WatchNotifications.settleLegacy(this, h, waitingByWindow) { isOwner() && admit() }
                    },
                    isWatching = { window, sessionId -> Watching.isWatching(hostTag, window, sessionId) },
                    assumeAway = assumeAway,
                )
                watchRef.set(w)
                synchronized(watches) { watches[hostTag] = w }
                w.start()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        val old = synchronized(watches) { watches.values.toList().also { watches.clear() } }
        old.forEach { it.stop() }
        super.onDestroy()
    }

    private fun ongoing(n: Int): Notification =
        Notification.Builder(this, CH_ONGOING)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(getString(R.string.watch_title))
            .setContentText(if (n == 1) getString(R.string.watch_text) else getString(R.string.watch_text_many, n))
            .setContentIntent(WatchNotifications.open(this, null, null, null, 0))
            .setOngoing(true)
            .build()

    internal fun notify(h: Host, a: AlertRules.Alert) = WatchNotifications.notify(this, h, a)

    /** Снимает уведомления этого хоста о сессиях, что уже не ждут (legacy/full settle). */
    internal fun settle(h: Host, waiting: Set<String>) = WatchNotifications.settle(this, h, waiting)

    /** Снимает legacy-уведомления без EXTRA_WINDOW, когда все перечисленные окна мака авторитативно свежие. */
    internal fun settleLegacy(h: Host, waiting: Set<String>) = WatchNotifications.settleLegacy(this, h, waiting)

    /** Снимает legacy-уведомления только когда ни одно окно не ждёт сессию или все ждущие её окна покрыты поокновыми уведомлениями. */
    @JvmName("settleLegacyByWindow")
    internal fun settleLegacy(h: Host, waitingByWindow: Set<Pair<String, String>>) =
        WatchNotifications.settleLegacy(this, h, waitingByWindow)

    /** Снимает уведомления одного свежего окна хоста, не трогая ожидающие окна (iOS `PushAlert.settled`). */
    internal fun settleWindow(h: Host, window: String, waiting: Set<String>) =
        WatchNotifications.settleWindow(this, h, window, waiting)

    /** Снимает уведомления окон хоста, которых больше нет в списке мака (iOS `PushAlert.unlisted`). */
    internal fun settleUnlisted(h: Host, listedWindows: Set<String>) =
        WatchNotifications.settleUnlisted(this, h, listedWindows)

    companion object {
        const val CH_WAITING = "waiting"
        const val CH_ONGOING = "watch"
        const val ONGOING_ID = 1
        const val EXTRA_HOST = "host"
        const val EXTRA_SESSION = "session"
        const val EXTRA_WINDOW = "window"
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
    }
}

/**
 * Показ и поокновое снятие уведомлений через системный [NotificationManager] (iOS `PushAlert.settled`/`unlisted`).
 */
object WatchNotifications {
    private val sinkLock = Any()
    /** Тестовый хук для удержания перечисления activeNotifications (проверка отзыва между перечислением и cancel). */
    @Volatile internal var listActiveNotifications: (NotificationManager) -> Array<android.service.notification.StatusBarNotification> =
        { it.activeNotifications }

    fun hostTag(h: Host) = "${h.user}@${h.address}:${h.port}"

    fun notify(c: Context, h: Host, a: AlertRules.Alert, admit: () -> Boolean = { true }): Boolean {
        val title = dev.agdroid.core.TextSymbols.plain("${h.name}: ${a.sessionName}")
        val text = when {
            a.questionId == null -> c.getString(R.string.alert_waiting)
            a.questionTitle != null -> c.getString(R.string.alert_question_title, a.questionTitle)
            else -> c.getString(R.string.alert_question)
        }
        val normWindow = a.window.uppercase()
        val id = "$normWindow:${a.sessionId.uppercase()}".hashCode()
        val tag = hostTag(h)
        val nm = c.getSystemService(NotificationManager::class.java)
        val public = Notification.Builder(c, WatchService.CH_WAITING)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(c.getString(R.string.app_name))
            .setContentText(c.getString(R.string.alert_public))
            .build()
        val n = Notification.Builder(c, WatchService.CH_WAITING)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setVisibility(Notification.VISIBILITY_PRIVATE) // на экране блокировки без названия и текста вопроса
            .setPublicVersion(public)
            .setAutoCancel(true)
            .setContentIntent(open(c, h, a.sessionId, normWindow, id))
            .setExtras(android.os.Bundle().apply {
                putString(WatchService.EXTRA_SESSION, a.sessionId)
                putString(WatchService.EXTRA_WINDOW, normWindow)
            })
            .build()
        return synchronized(sinkLock) {
            if (!admit()) return false
            nm.notify(tag, id, n)
            true
        }
    }

    fun settle(c: Context, h: Host, waiting: Set<String>) = synchronized(sinkLock) {
        val nm = c.getSystemService(NotificationManager::class.java)
        val tag = hostTag(h)
        nm.activeNotifications.filter { it.tag == tag && it.notification.extras.getString(WatchService.EXTRA_SESSION) !in waiting }
            .forEach { nm.cancel(it.tag, it.id) }
    }

    /**
     * Снимает legacy-уведомления (без EXTRA_WINDOW), когда каталог хоста полностью свежий (включая пустой `[]`):
     * сохраняет неоднозначное legacy-уведомление, если хотя бы одно ждущее эту сессию окно ещё не имеет своего
     * поокнового уведомления (например ждёт проверки «мак свободен»).
     */
    @JvmName("settleLegacyByWindow")
    fun settleLegacy(c: Context, h: Host, waitingByWindow: Set<Pair<String, String>>, admit: () -> Boolean = { true }): Boolean =
        synchronized(sinkLock) {
            if (!admit()) return false
            val nm = c.getSystemService(NotificationManager::class.java)
            val tag = hostTag(h)
            val active = listActiveNotifications(nm)
            val normWaiting = waitingByWindow.map { (w, s) -> w.uppercase() to s.uppercase() }.toSet()
            val coveredScoped = active
                .filter { it.tag == tag && it.notification.extras.getString(WatchService.EXTRA_WINDOW) != null }
                .mapNotNull { n ->
                    val w = n.notification.extras.getString(WatchService.EXTRA_WINDOW)?.uppercase()
                    val s = n.notification.extras.getString(WatchService.EXTRA_SESSION)?.uppercase()
                    if (w != null && s != null) w to s else null
                }
                .toSet()
            val toCancel = active.filter { n ->
                if (n.tag != tag || n.notification.extras.getString(WatchService.EXTRA_WINDOW) != null) return@filter false
                val sid = n.notification.extras.getString(WatchService.EXTRA_SESSION)?.uppercase() ?: return@filter true
                val plausibleWindows = normWaiting.filter { (_, s) -> s == sid }
                plausibleWindows.isEmpty() || plausibleWindows.all { it in coveredScoped }
            }
            for (n in toCancel) {
                if (!admit()) return false
                nm.cancel(n.tag, n.id)
            }
            admit()
        }

    /** Упрощённая перегрузка для пустого или однооконного ожидания (сохраняет совместимость). */
    fun settleLegacy(c: Context, h: Host, waiting: Set<String>) {
        if (waiting.isEmpty()) settleLegacy(c, h, emptySet<Pair<String, String>>())
        else synchronized(sinkLock) {
            val nm = c.getSystemService(NotificationManager::class.java)
            val tag = hostTag(h)
            val normWaiting = waiting.map { it.uppercase() }.toSet()
            val coveredByWindow = nm.activeNotifications
                .filter { it.tag == tag && it.notification.extras.getString(WatchService.EXTRA_WINDOW) != null }
                .mapNotNull { it.notification.extras.getString(WatchService.EXTRA_SESSION)?.uppercase() }
                .toSet()
            nm.activeNotifications.filter { n ->
                if (n.tag != tag || n.notification.extras.getString(WatchService.EXTRA_WINDOW) != null) return@filter false
                val sid = n.notification.extras.getString(WatchService.EXTRA_SESSION)?.uppercase() ?: return@filter true
                sid !in normWaiting || sid in coveredByWindow
            }.forEach { nm.cancel(it.tag, it.id) }
        }
    }

    fun settleWindow(c: Context, h: Host, window: String, waiting: Set<String>, admit: () -> Boolean = { true }): Boolean =
        synchronized(sinkLock) {
            if (!admit()) return false
            val nm = c.getSystemService(NotificationManager::class.java)
            val tag = hostTag(h)
            val normWindow = window.uppercase()
            val normWaiting = waiting.map { it.uppercase() }.toSet()
            val toCancel = listActiveNotifications(nm).filter { n ->
                n.tag == tag &&
                    n.notification.extras.getString(WatchService.EXTRA_WINDOW)?.uppercase() == normWindow &&
                    n.notification.extras.getString(WatchService.EXTRA_SESSION)?.uppercase() !in normWaiting
            }
            for (n in toCancel) {
                if (!admit()) return false
                nm.cancel(n.tag, n.id)
            }
            admit()
        }

    fun settleUnlisted(c: Context, h: Host, listedWindows: Set<String>, admit: () -> Boolean = { true }): Boolean =
        synchronized(sinkLock) {
            if (!admit()) return false
            val nm = c.getSystemService(NotificationManager::class.java)
            val tag = hostTag(h)
            val normListed = listedWindows.map { it.uppercase() }.toSet()
            val toCancel = listActiveNotifications(nm).filter { n ->
                n.tag == tag &&
                    n.notification.extras.getString(WatchService.EXTRA_WINDOW)?.let { it.uppercase() !in normListed } == true
            }
            for (n in toCancel) {
                if (!admit()) return false
                nm.cancel(n.tag, n.id)
            }
            admit()
        }

    internal fun open(c: Context, h: Host?, session: String?, window: String?, req: Int): PendingIntent {
        val i = Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (h != null) i.putExtra(WatchService.EXTRA_HOST, hostTag(h))
        if (session != null) i.putExtra(WatchService.EXTRA_SESSION, session)
        if (window != null) i.putExtra(WatchService.EXTRA_WINDOW, window)
        if (h != null && session != null) {
            i.data = android.net.Uri.Builder()
                .scheme("agdroid")
                .authority("alert")
                .appendPath(hostTag(h))
                .appendPath(window.orEmpty())
                .appendPath(session)
                .build()
        }
        return PendingIntent.getActivity(c, req, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }
}

/** Какая сессия сейчас открыта на телефоне: подавление уведомлений привязано к `(host, window, session)`. */
object Watching {
    data class Target(val host: String, val window: String?, val session: String)

    @Volatile var target: Target? = null

    var session: String?
        get() = target?.session
        set(value) { target = value?.let { Target("", null, it) } }

    fun isWatching(hostKey: String, window: String, sessionId: String): Boolean {
        val t = target ?: return false
        if (t.host.isNotEmpty() && t.host != hostKey) return false
        if (t.window != null && !t.window.equals(window, ignoreCase = true)) return false
        return t.session.equals(sessionId, ignoreCase = true)
    }
}
