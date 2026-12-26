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
import dev.agdroid.hosts.Folds
import dev.agdroid.hosts.Host
import dev.agdroid.hosts.HostEpochs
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
    private var watchedEpochs: Map<String, Long?> = emptyMap()
    /** Номер текущего допуска наблюдателей в этой службе: растёт перед пересборкой и onDestroy под [HostEpochs.lock]. */
    private var activeWatchGen = 0L

    /** Фабрика наблюдателя; в тестах подменяется, чтобы проверить пересборку и гонки допуска на настоящей службе. */
    internal var watchFactory: (Host, Long, Long, Boolean) -> HostWatch = { h, epoch, gen, assumeAway ->
        val app = applicationContext ?: this
        val connectAttempt: (dev.agdroid.ssh.AbortHandle) -> dev.agdroid.ssh.HostConnection = { abort -> HostLogin.open(h, abort) }
        val connectProbe: (dev.agdroid.ssh.AbortHandle) -> dev.agdroid.ssh.HostConnection = { abort ->
            HostEpochs.openConnection(app, h, epoch, abort, connectAttempt)
        }
        val hubKey = CatalogHub.keyFor(h.streamKey, epoch)
        HostWatch(
            connect = { HostEpochs.openConnection(app, h, epoch, opener = connectAttempt) },
            acquire = { CatalogHub.shared.acquireForHost(app, h, epoch, connectAttempt) },
            release = { CatalogHub.shared.release(hubKey, it) },
            onAlert = { postFromWatch(h, it, epoch, gen) },
            onSettled = { waiting -> settleFromWatch(h, waiting, epoch, gen) },
            watching = { Watching.session },
            assumeAway = assumeAway,
            connectProbe = connectProbe,
            admitted = { HostEpochs.isCurrent(app, h, epoch) },
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        channels(this)
        val hosts = HostStore(this).all()
        val epochs = hosts.associate { it.streamKey to HostEpochs.current(this, it) }
        startForeground(ONGOING_ID, ongoing(hosts.size), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        // для E2E в отладочной сборке: считать мак свободным, чтобы уведомление пришло без блокировки экрана
        val assumeAway = dev.agdroid.BuildConfig.DEBUG && intent?.getBooleanExtra(EXTRA_ASSUME_AWAY, false) == true
        // пересоздаём при смене маков, их поколений (remove -> re-add) и режима
        if (assumeAway != watchingAway || hosts.toSet() != watched || epochs != watchedEpochs) {
            // Сначала отзываем допуск старых наблюдателей под общей блокировкой, и только потом останавливаем их.
            val gen = synchronized(HostEpochs.lock) { ++activeWatchGen }
            watchingAway = assumeAway
            watched = hosts.toSet()
            watchedEpochs = epochs
            watches.values.forEach { it.stop() }
            watches.clear()
            hosts.forEach { h ->
                val epoch = epochs[h.streamKey] ?: return@forEach
                val w = watchFactory(h, epoch, gen, assumeAway)
                watches[key(h)] = w
                w.start()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        synchronized(HostEpochs.lock) { ++activeWatchGen }
        watches.values.forEach { it.stop() }
        watches.clear()
        super.onDestroy()
    }

    private fun key(h: Host) = hostTag(h)

    private fun ongoing(n: Int): Notification =
        Notification.Builder(this, CH_ONGOING)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(getString(R.string.watch_title))
            .setContentText(if (n == 1) getString(R.string.watch_text) else getString(R.string.watch_text_many, n))
            .setContentIntent(open(this, null, null))
            .setOngoing(true)
            .build()

    internal fun notify(h: Host, a: AlertRules.Alert) { postAlert(this, h, a) }

    internal fun postFromWatch(h: Host, a: AlertRules.Alert, epoch: Long, watchGen: Long): Boolean =
        synchronized(HostEpochs.lock) {
            if (watchGen != activeWatchGen) return@synchronized false
            postAlert(this, h, a, epoch)
        }

    internal fun settleFromWatch(h: Host, waiting: Set<String>, epoch: Long, watchGen: Long): Boolean =
        synchronized(HostEpochs.lock) {
            if (watchGen != activeWatchGen) return@synchronized false
            settle(h, waiting, epoch)
        }

    /** Снимает уведомления этого хоста о сессиях, что уже не ждут (iOS PushAlert `settled`, `unlisted`). */
    internal fun settle(h: Host, waiting: Set<String>, epoch: Long? = null): Boolean =
        synchronized(HostEpochs.lock) {
            if (epoch != null && !HostEpochs.isCurrent(this, h, epoch)) return@synchronized false
            val nm = getSystemService(NotificationManager::class.java)
            nm.activeNotifications.filter { matchesHostTag(it.tag, h) && it.notification.extras.getString(EXTRA_SESSION) !in waiting }
                .forEach { nm.cancel(it.tag, it.id) }
            true
        }

    companion object {
        const val CH_WAITING = "waiting"
        const val CH_ONGOING = "watch"
        const val ONGOING_ID = 1
        const val EXTRA_HOST = "host"
        const val EXTRA_SESSION = "session"
        const val EXTRA_PAIRING = "pairing"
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

        fun hostTag(h: Host) = "${h.user}@${h.address.lowercase()}:${h.port}"

        /** Совпадает ли тег уведомления с хостом: имя пользователя точно (включая `@`), DNS-адрес без учёта регистра. */
        fun matchesHostTag(tag: String?, h: Host): Boolean {
            if (tag == null) return false
            val at = tag.lastIndexOf('@')
            val colon = tag.lastIndexOf(':')
            if (at <= 0 || colon <= at + 1) return false
            val user = tag.substring(0, at)
            val addr = tag.substring(at + 1, colon)
            val port = tag.substring(colon + 1).toIntOrNull() ?: return false
            return user == h.user && addr.equals(h.address, ignoreCase = true) && port == h.port
        }

        /** Снимает все активные уведомления этого хоста (включая старые теги с другим регистром DNS), даже если служба выключена. */
        fun clearNotifications(c: Context, h: Host) {
            synchronized(HostEpochs.lock) {
                val nm = c.getSystemService(NotificationManager::class.java) ?: return
                nm.activeNotifications.filter { matchesHostTag(it.tag, h) }.forEach { nm.cancel(it.tag, it.id) }
            }
        }

        internal fun postAlert(c: Context, h: Host, a: AlertRules.Alert, epoch: Long? = null): Boolean =
            synchronized(HostEpochs.lock) {
                if (epoch != null && !HostEpochs.isCurrent(c, h, epoch)) return@synchronized false
                val title = dev.agdroid.core.TextSymbols.plain("${h.name}: ${a.sessionName}")
                val text = when {
                    a.questionId == null -> c.getString(R.string.alert_waiting)
                    a.questionTitle != null -> c.getString(R.string.alert_question_title, a.questionTitle)
                    else -> c.getString(R.string.alert_question)
                }
                val id = a.sessionId.hashCode()
                val public = Notification.Builder(c, CH_WAITING).setSmallIcon(R.drawable.ic_notify).setContentTitle(c.getString(R.string.app_name)).setContentText(c.getString(R.string.alert_public)).build()
                val n = Notification.Builder(c, CH_WAITING)
                    .setSmallIcon(R.drawable.ic_notify)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setStyle(Notification.BigTextStyle().bigText(text))
                    .setCategory(Notification.CATEGORY_MESSAGE)
                    .setVisibility(Notification.VISIBILITY_PRIVATE) // на экране блокировки без названия и текста вопроса
                    .setPublicVersion(public)
                    .setAutoCancel(true)
                    .setContentIntent(open(c, h, a.sessionId))
                    .setExtras(android.os.Bundle().apply { putString(EXTRA_SESSION, a.sessionId) })
                    .build()
                val canonicalTag = hostTag(h)
                val nm = c.getSystemService(NotificationManager::class.java)
                // Снимаем старое уведомление той же сессии под смешанным регистром DNS, чтобы не было дубля.
                nm.activeNotifications
                    .filter { it.tag != canonicalTag && matchesHostTag(it.tag, h) && it.notification.extras.getString(EXTRA_SESSION) == a.sessionId }
                    .forEach { nm.cancel(it.tag, it.id) }
                nm.notify(canonicalTag, id, n)
                true
            }

        private fun open(c: Context, h: Host?, session: String?): PendingIntent {
            val i = Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            val pairing = if (h != null) HostEpochs.pairingToken(c, h) else null
            if (h != null) {
                i.putExtra(EXTRA_HOST, hostTag(h))
                pairing?.let { i.putExtra(EXTRA_PAIRING, it) }
            }
            if (session != null) i.putExtra(EXTRA_SESSION, session)
            // Extras не участвуют в Intent.filterEquals: включаем в data и requestCode также токен сопряжения,
            // чтобы новый алерт после Forget + re-add не переписал старый PendingIntent новым токеном.
            if (h != null && session != null) {
                i.data = android.net.Uri.Builder()
                    .scheme("agdroid")
                    .authority("alert")
                    .appendPath(hostTag(h))
                    .appendPath(session)
                    .apply { pairing?.let(::appendPath) }
                    .build()
            }
            val req = if (h != null && session != null) "${hostTag(h)}\u0000$session\u0000${pairing.orEmpty()}".hashCode() else 0
            return PendingIntent.getActivity(c, req, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
    }
}

/** Какая сессия сейчас открыта терминалом на телефоне: по ней не уведомляем. */
object Watching {
    @Volatile var session: String? = null
}
