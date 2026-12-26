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

    private class Episode { var done = false }

    private val episodes = mutableMapOf<String, Episode>()
    private val episodeWindow = mutableMapOf<String, String>()
    private val lastAlertAt = mutableMapOf<String, Long>()
    private val lastQuestion = mutableMapOf<String, String>()

    /** Снимок внутреннего состояния правил для отката при отзыве ревизии. */
    class Snapshot internal constructor(
        internal val episodes: Map<String, Boolean>,
        internal val episodeWindow: Map<String, String>,
        internal val lastAlertAt: Map<String, Long>,
        internal val lastQuestion: Map<String, String>,
        internal val needsAwayCheck: Boolean,
    )

    /** Подготовленный шаг правил без мутации состояния: применяется только через [commit]. */
    class Draft internal constructor(
        val alerts: List<Alert>,
        internal val nextEpisodes: Map<String, Boolean>,
        internal val nextEpisodeWindow: Map<String, String>,
        internal val nextLastAlertAt: Map<String, Long>,
        internal val nextLastQuestion: Map<String, String>,
        internal val nextNeedsAwayCheck: Boolean,
    )

    /** Есть эпизод, который ждёт только того, что мак освободится: надо проверять [away]. */
    var needsAwayCheck = false
        private set

    fun snapshot(): Snapshot = Snapshot(
        episodes = episodes.mapValues { it.value.done },
        episodeWindow = HashMap(episodeWindow),
        lastAlertAt = HashMap(lastAlertAt),
        lastQuestion = HashMap(lastQuestion),
        needsAwayCheck = needsAwayCheck,
    )

    fun restore(snap: Snapshot) {
        episodes.clear()
        snap.episodes.forEach { (id, done) -> episodes[id] = Episode().apply { this.done = done } }
        episodeWindow.clear(); episodeWindow.putAll(snap.episodeWindow)
        lastAlertAt.clear(); lastAlertAt.putAll(snap.lastAlertAt)
        lastQuestion.clear(); lastQuestion.putAll(snap.lastQuestion)
        needsAwayCheck = snap.needsAwayCheck
    }

    /** Сессии из незагруженных/отказавших окон, чьи уведомления нельзя снимать до возврата их окна. */
    fun unloadedEpisodeIds(unloadedWindows: Set<String>): Set<String> =
        if (unloadedWindows.isEmpty()) emptySet()
        else episodes.keys.filterTo(mutableSetOf()) { id -> episodeWindow[id] in unloadedWindows }

    /**
     * Удаляет завершившиеся эпизоды по подтверждённой ревизии каталога (независимо от доставки новых уведомлений).
     * - Эпизоды из окон в [unloadedWindows] (ещё грузятся или отказали) не трогаем.
     * - Эпизоды из загруженных И закрытых окон (их нет в [unloadedWindows]) очищаются сразу.
     * - [settledIds] — сессии, завершившие ожидание в промежуточной ревизии, схлопнутой `StateFlow`.
     */
    fun pruneSettled(
        items: List<SessionRow.Item>,
        unloadedWindows: Set<String> = emptySet(),
        settledIds: Set<String> = emptySet(),
    ) {
        val waitingIds = items.asSequence()
            .filter { it.session.needsYou && it.snooze?.held != true }
            .map { it.session.id }
            .toSet()
        for (id in episodes.keys.toList()) {
            val protectedByUnloaded = episodeWindow[id]?.let { it in unloadedWindows } == true
            if (id in settledIds || (id !in waitingIds && !protectedByUnloaded)) {
                episodes.remove(id)
                episodeWindow.remove(id)
            }
        }
    }

    /**
     * Подготавливает ровно ОДНО следующее уведомление без мутации остальных ждущих сессий в батче:
     * если ревизия сменится во время показа первого уведомления, остальные эпизоды останутся нетронутыми.
     * Когда уведомлений больше нет, [Draft.alerts] пуст, а [Draft] фиксирует финальные `episodes` и `needsAwayCheck`.
     */
    fun stageNext(
        items: List<SessionRow.Item>,
        away: Boolean,
        nowMs: Long,
        watching: String? = null,
        unloadedWindows: Set<String> = emptySet(),
    ): Draft {
        val nextEpisodes = episodes.mapValuesTo(mutableMapOf()) { it.value.done }
        val nextEpisodeWindow = HashMap(episodeWindow)
        val nextLastAlertAt = HashMap(lastAlertAt)
        val nextLastQuestion = HashMap(lastQuestion)
        val waiting = items.distinctBy { it.session.id }.filter { it.session.needsYou && it.snooze?.held != true }
        val waitingIds = waiting.map { it.session.id }.toSet()
        for (id in nextEpisodes.keys.toList()) {
            val protectedByUnloaded = nextEpisodeWindow[id]?.let { it in unloadedWindows } == true
            if (id !in waitingIds && !protectedByUnloaded) {
                nextEpisodes.remove(id)
                nextEpisodeWindow.remove(id)
            }
        }
        var pending = false
        for (row in waiting) {
            val s = row.session
            val done = nextEpisodes[s.id] == true
            if (done) {
                nextEpisodeWindow[s.id] = row.window
                continue
            }
            if (s.id == watching) continue
            val ask = s.question?.let { PresentationAsk.of(it.ask) }
            val qid = ask?.id ?: s.question?.let { "held" }
            if (qid == null && !away) { pending = true; continue }
            val last = nextLastAlertAt[s.id]
            val freshQuestion = qid != null && qid != nextLastQuestion[s.id]
            nextEpisodes[s.id] = true
            nextEpisodeWindow[s.id] = row.window
            if (last != null && nowMs - last < quietMs && !freshQuestion) continue
            nextLastAlertAt[s.id] = nowMs
            if (qid != null) nextLastQuestion[s.id] = qid
            val alert = Alert(s.id, s.name.ifBlank { "agterm" }.take(64), row.window, qid, ask?.title)
            return Draft(listOf(alert), nextEpisodes, nextEpisodeWindow, nextLastAlertAt, nextLastQuestion, pending || needsAwayCheck)
        }
        return Draft(emptyList(), nextEpisodes, nextEpisodeWindow, nextLastAlertAt, nextLastQuestion, pending || (unloadedWindows.isNotEmpty() && needsAwayCheck))
    }

    fun stage(items: List<SessionRow.Item>, away: Boolean, nowMs: Long, watching: String? = null): Draft {
        // усыплённую мак держит: ни уведомления, ни «ждёт вас», пока её эпизод не показан
        val nextEpisodes = episodes.mapValuesTo(mutableMapOf()) { it.value.done }
        val nextEpisodeWindow = HashMap(episodeWindow)
        val nextLastAlertAt = HashMap(lastAlertAt)
        val nextLastQuestion = HashMap(lastQuestion)
        val waiting = items.distinctBy { it.session.id }.filter { it.session.needsYou && it.snooze?.held != true }
        val waitingIds = waiting.map { it.session.id }.toSet()
        nextEpisodes.keys.retainAll(waitingIds)
        nextEpisodeWindow.keys.retainAll(waitingIds)
        val out = mutableListOf<Alert>()
        var pending = false
        for (row in waiting) {
            val s = row.session
            val done = nextEpisodes.getOrPut(s.id) { false }
            if (done) {
                nextEpisodeWindow[s.id] = row.window
                continue
            }
            if (s.id == watching) continue
            val ask = s.question?.let { PresentationAsk.of(it.ask) }
            val qid = ask?.id ?: s.question?.let { "held" }
            if (qid == null && !away) { pending = true; continue }
            val last = nextLastAlertAt[s.id]
            val freshQuestion = qid != null && qid != nextLastQuestion[s.id]
            nextEpisodes[s.id] = true
            nextEpisodeWindow[s.id] = row.window
            if (last != null && nowMs - last < quietMs && !freshQuestion) continue // тишина: эпизод молчит
            nextLastAlertAt[s.id] = nowMs
            if (qid != null) nextLastQuestion[s.id] = qid
            out += Alert(s.id, s.name.ifBlank { "agterm" }.take(64), row.window, qid, ask?.title)
        }
        return Draft(out, nextEpisodes, nextEpisodeWindow, nextLastAlertAt, nextLastQuestion, pending)
    }

    fun commit(draft: Draft): List<Alert> {
        episodes.clear()
        draft.nextEpisodes.forEach { (id, done) -> episodes[id] = Episode().apply { this.done = done } }
        episodeWindow.clear(); episodeWindow.putAll(draft.nextEpisodeWindow)
        lastAlertAt.clear(); lastAlertAt.putAll(draft.nextLastAlertAt)
        lastQuestion.clear(); lastQuestion.putAll(draft.nextLastQuestion)
        needsAwayCheck = draft.nextNeedsAwayCheck
        return draft.alerts
    }

    fun update(items: List<SessionRow.Item>, away: Boolean, nowMs: Long, watching: String? = null): List<Alert> =
        commit(stage(items, away, nowMs, watching))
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
