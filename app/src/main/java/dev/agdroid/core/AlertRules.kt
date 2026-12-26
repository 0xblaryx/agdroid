package dev.agdroid.core

/**
 * Активная сессия на экране телефона (терминал или страница): уведомления подавляются только для
 * точного кортежа (хост, окно, сессия), а не для одноимённой сессии другого хоста или окна.
 */
data class ActiveTarget(val host: String, val window: String?, val session: String) {
    fun matches(host: String, window: String?, session: String): Boolean =
        this.host == host &&
            this.session.equals(session, ignoreCase = true) &&
            (this.window == null || window == null || this.window.equals(window, ignoreCase = true))
}

/**
 * Когда показать уведомление «сессия ждёт вас» — правила agterm `PhonePush` (docs/protocol/03 §4.2), повторённые на телефоне:
 * - эпизод: от первого вопроса/blocked до момента, когда нет ни того, ни другого; в эпизоде одно уведомление;
 * - вопрос в каталоге значит, что agterm уже счёл мак свободным; просто blocked — ждём, пока мак освободится ([away]);
 * - 10 минут тишины по сессии после уведомления: новый эпизод молчит, если в нём нет нового вопроса;
 * - сессию, открытую на телефоне, не уведомляем.
 */
class AlertRules(private val quietMs: Long = 600_000) {

    data class Alert(
        val sessionId: String,
        val sessionName: String,
        val window: String,
        val questionId: String?,
        val questionTitle: String?,
        val pane: String? = null,
    )

    private class Episode { var done = false }

    private val episodes = mutableMapOf<Pair<String, String>, Episode>()
    private val lastAlertAt = mutableMapOf<Pair<String, String>, Long>()
    private val lastQuestion = mutableMapOf<Pair<String, String>, String>()

    /** Есть эпизод, который ждёт только того, что мак освободится: надо проверять [away]. */
    var needsAwayCheck = false
        private set

    fun update(items: List<SessionRow.Item>, away: Boolean, nowMs: Long, watching: String? = null): List<Alert> =
        update(items, away, nowMs) { _, sessionId -> watching != null && sessionId.equals(watching, ignoreCase = true) }

    fun update(
        items: List<SessionRow.Item>,
        away: Boolean,
        nowMs: Long,
        isWatching: (window: String, sessionId: String) -> Boolean,
    ): List<Alert> {
        fun key(row: SessionRow.Item) = row.window.uppercase() to row.session.id.uppercase()
        // усыплённую мак держит: ни уведомления, ни «ждёт вас», пока её эпизод не показан;
        // дедупликация по (window, sessionId), чтобы активное окно не выкинуло такую же сессию из другого окна
        val waiting = items.distinctBy(::key).filter { it.session.needsYou && it.snooze?.held != true }
        episodes.keys.retainAll(waiting.map(::key).toSet())
        val out = mutableListOf<Alert>()
        var pending = false
        for (row in waiting) {
            val s = row.session
            val k = key(row)
            val ep = episodes.getOrPut(k) { Episode() }
            if (ep.done) continue
            if (isWatching(row.window, s.id)) continue
            val ask = s.question?.let { PresentationAsk.of(it.ask) }
            val qid = ask?.id ?: s.question?.askId() ?: s.question?.let { "held" }
            if (qid == null && !away) { pending = true; continue }
            val last = lastAlertAt[k]
            val freshQuestion = qid != null && qid != lastQuestion[k]
            ep.done = true
            if (last != null && nowMs - last < quietMs && !freshQuestion) continue // тишина: эпизод молчит
            lastAlertAt[k] = nowMs
            if (qid != null) lastQuestion[k] = qid
            val pane = s.question?.pane ?: s.status?.pane ?: s.attachPane()?.identity
            out += Alert(s.id, s.name.ifBlank { "agterm" }.take(64), row.window, qid, ask?.title, pane)
        }
        needsAwayCheck = pending
        return out
    }
}

/**
 * Свободен ли мак — правило agterm `macInUse` (docs/protocol/03 §4.2): экран заблокирован (у автора блокировка
 * сразу при сне экрана), либо включён таймер неактивности и ввода не было дольше него.
 */
object MacAway {
    private const val SETTINGS = "\$HOME/Library/Application Support/agterm/settings.json"

    /** Печатает `<заблокирован 0|1> <простой, с> <таймер, мин|none>`. */
    val probe = "locked=\$(/usr/sbin/ioreg -n Root -d1 | grep -c '\"CGSSessionScreenIsLocked\"=Yes'); " +
        "idle=\$(/usr/sbin/ioreg -c IOHIDSystem | awk '/HIDIdleTime/ {print int(\$NF/1000000000); exit}'); " +
        "timer=\$(/usr/bin/plutil -extract macIdleMinutes raw -o - \"$SETTINGS\" 2>/dev/null || echo none); " +
        "echo \"agdroid-away \$locked \$idle \$timer\""

    private val timers = setOf(2, 5, 10, 30)

    /** null — не разобрали ответ (считаем, что мак занят). */
    fun parse(out: String): Boolean? {
        val line = out.lines().firstOrNull { it.startsWith("agdroid-away ") } ?: return null
        val p = line.split(' ')
        if (p.size < 4) return null
        val locked = p[1].toIntOrNull() ?: return null
        if (locked > 0) return true
        val idle = p[2].toLongOrNull() ?: return false
        val timer = p[3].toIntOrNull()?.takeIf { it in timers } ?: return false
        return idle >= timer * 60L
    }
}
