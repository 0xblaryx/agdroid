package dev.agdroid.core

/**
 * Когда показать уведомление «сессия ждёт вас» — правила agterm `PhonePush` (docs/protocol/03 §4.2), повторённые на телефоне:
 * - эпизод: от первого вопроса/blocked до момента, когда нет ни того, ни другого; в эпизоде одно уведомление;
 * - вопрос в каталоге значит, что agterm уже счёл мак свободным; просто blocked — ждём, пока мак освободится ([away]);
 * - 10 минут тишины по сессии после уведомления: новый эпизод молчит, если в нём нет нового вопроса;
 * - сессию, открытую на телефоне, не уведомляем.
 */
class AlertRules(private val quietMs: Long = 600_000) {

    data class Alert(val sessionId: String, val sessionName: String, val window: String, val questionId: String?, val questionTitle: String?)

    private class Episode(val id: Long, var done: Boolean = false)

    class Plan internal constructor(
        val alerts: List<Alert>,
        internal val nextEpisodes: Map<String, Pair<Long, Boolean>>,
        internal val nextNeedsAwayCheck: Boolean,
    )

    private var episodeSeq = 0L
    private val episodes = mutableMapOf<String, Episode>()
    private val endedEpisodeId = mutableMapOf<String, Long>()
    private val lastAlertAt = mutableMapOf<String, Long>()
    private val lastQuestion = mutableMapOf<String, String>()

    /** Есть эпизод, который ждёт только того, что мак освободится: надо проверять [away]. */
    @Volatile var needsAwayCheck = false
        private set

    /** Computes the next rule state and candidate alerts without mutating this [AlertRules] instance. */
    fun plan(
        items: List<SessionRow.Item>,
        away: Boolean,
        nowMs: Long,
        watching: String? = null,
        externalEpisodeIds: Map<String, Long> = emptyMap(),
        partial: Boolean = false,
    ): Plan {
        // усыплённую мак держит: ни уведомления, ни «ждёт вас», пока её эпизод не показан
        val presentIds = items.map { it.session.id }.toSet()
        val waiting = items.distinctBy { it.session.id }.filter { it.session.needsYou && it.snooze?.held != true }
        val waitingIds = waiting.map { it.session.id }.toSet()
        val nextEpisodes = LinkedHashMap<String, Pair<Long, Boolean>>(episodes.size)
        for ((id, ep) in episodes) {
            if (id in waitingIds) {
                val extId = externalEpisodeIds[id]
                if (extId == null || extId == ep.id) {
                    nextEpisodes[id] = ep.id to ep.done
                } else {
                    // Catalog applied a clear frame that StateFlow conflated: start a fresh episode with extId.
                    nextEpisodes[id] = extId to false
                }
            } else if (partial && id !in presentIds) {
                // Incomplete catalog (loading or refused window): preserve episodes for sessions not in this partial view.
                nextEpisodes[id] = ep.id to ep.done
            }
        }
        val out = mutableListOf<Alert>()
        var pending = false
        for (row in waiting) {
            val s = row.session
            val (epId, done) = nextEpisodes.getOrPut(s.id) {
                (externalEpisodeIds[s.id] ?: ++episodeSeq) to false
            }
            if (done) continue
            if (s.id == watching) continue
            val ask = s.question?.let { PresentationAsk.of(it.ask) }
            val qid = ask?.id ?: s.question?.let { "held" }
            if (qid == null && !away) { pending = true; continue }
            val last = lastAlertAt[s.id]
            val freshQuestion = qid != null && qid != lastQuestion[s.id]
            nextEpisodes[s.id] = epId to true
            if (last != null && nowMs - last < quietMs && !freshQuestion) continue // тишина: эпизод молчит
            out += Alert(s.id, s.name.ifBlank { "agterm" }.take(64), row.window, qid, ask?.title)
        }
        return Plan(out, nextEpisodes, pending)
    }

    /** Persists [episodeId] at admission so a subsequent snapshot before [commitState] keeps the same episode ID. */
    fun reserveEpisode(sessionId: String, episodeId: Long) {
        if ((endedEpisodeId[sessionId] ?: 0L) >= episodeId) return
        val cur = episodes[sessionId]
        if (cur == null || cur.id < episodeId) {
            if (cur != null && cur.id < episodeId) {
                val prevEnded = endedEpisodeId[sessionId] ?: 0L
                if (cur.id > prevEnded) endedEpisodeId[sessionId] = cur.id
            }
            episodes[sessionId] = Episode(episodeId, done = false)
        }
    }

    /** True if [sessionId] already delivered an alert in its current waiting episode [episodeId]. */
    fun isEpisodeDone(sessionId: String, episodeId: Long? = null): Boolean {
        val ep = episodes[sessionId] ?: return false
        return ep.done && (episodeId == null || ep.id == episodeId)
    }

    /** Commits a single emitted [alert]'s episode, cooldown, and question state. */
    fun commitAlert(alert: Alert, nowMs: Long) {
        val ep = episodes.getOrPut(alert.sessionId) { Episode(++episodeSeq) }
        ep.done = true
        lastAlertAt[alert.sessionId] = nowMs
        if (alert.questionId != null) lastQuestion[alert.sessionId] = alert.questionId
    }

    /**
     * Commits [alert] ONLY if [alert.sessionId] is still in the exact waiting episode [episodeId] that
     * reserved it (or has not yet had [commitState] run for that episode); never marks a newer episode done.
     * Returns true if committed to the matching episode, false if the episode already ended/was replaced.
     */
    fun commitAlertForEpisode(alert: Alert, nowMs: Long, episodeId: Long): Boolean {
        if ((endedEpisodeId[alert.sessionId] ?: 0L) >= episodeId) return false
        val cur = episodes[alert.sessionId]
        if (cur != null && cur.id != episodeId) return false
        val ep = cur ?: Episode(episodeId).also { episodes[alert.sessionId] = it }
        ep.done = true
        lastAlertAt[alert.sessionId] = nowMs
        if (alert.questionId != null) lastQuestion[alert.sessionId] = alert.questionId
        return true
    }

    /** Commits non-alert episode state and [needsAwayCheck] for an accepted [plan], preserving any async deliveries. */
    fun commitState(plan: Plan, committedAlertIds: Set<String>) {
        val candidateAlertIds = plan.alerts.map { it.sessionId }.toSet()
        val alreadyDoneByEpisode = episodes.filterValues { it.done }.mapValues { it.value.id }
        for ((id, ep) in episodes) {
            val nextPair = plan.nextEpisodes[id]
            if (nextPair == null || nextPair.first != ep.id) {
                val prevEnded = endedEpisodeId[id] ?: 0L
                if (ep.id > prevEnded) endedEpisodeId[id] = ep.id
            }
        }
        episodes.clear()
        for ((id, pair) in plan.nextEpisodes) {
            val (epId, done) = pair
            val asyncDone = alreadyDoneByEpisode[id] == epId
            val isDone = if (id in candidateAlertIds) (id in committedAlertIds || asyncDone) else (done || asyncDone)
            episodes[id] = Episode(epId, isDone)
        }
        needsAwayCheck = plan.nextNeedsAwayCheck ||
            plan.alerts.any {
                val epId = plan.nextEpisodes[it.sessionId]?.first
                it.sessionId !in committedAlertIds && alreadyDoneByEpisode[it.sessionId] != epId
            }
    }

    fun update(items: List<SessionRow.Item>, away: Boolean, nowMs: Long, watching: String? = null): List<Alert> {
        val staged = plan(items, away, nowMs, watching)
        val committed = HashSet<String>(staged.alerts.size)
        for (alert in staged.alerts) {
            commitAlert(alert, nowMs)
            committed += alert.sessionId
        }
        commitState(staged, committed)
        return staged.alerts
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
