package dev.agdroid.core

/**
 * Когда показать уведомление «сессия ждёт вас» — правила agterm `PhonePush` (docs/protocol/03 §4.2), повторённые на телефоне:
 * - эпизод: от первого вопроса/blocked до момента, когда нет ни того, ни другого; в эпизоде одно уведомление;
 * - вопрос в каталоге значит, что agterm уже счёл мак свободным; просто blocked — ждём, пока мак освободится ([away]);
 * - 10 минут тишины по `(window, sessionId)` после уведомления: новый эпизод молчит, если в нём нет нового вопроса;
 * - сессию, открытую на телефоне на том же `(host, window, sessionId)`, не уведомляем;
 * - эпизоды привязаны к окну: в окнах, ждущих свежего снапшота, эпизоды сохраняются и не рождают повторов,
 *   а в окнах, которых больше нет в списке мака, снимаются сразу;
 * - и обычные, и заглушённые тишиной ([Candidate.silenced]) исходы фиксируются только через [commit] после проверки
 *   актуального состояния, чтобы устаревшая оценка в тишине не заглушила пришедший следом новый вопрос.
 */
class AlertRules(private val quietMs: Long = 600_000) {

    data class Alert(val sessionId: String, val sessionName: String, val window: String, val questionId: String?, val questionTitle: String?)

    /**
     * Незафиксированный исход оценки: [commit] фиксирует эпизод и тишину только после проверки актуальности на выходе.
     * Если [silenced] == true, фиксация закрывает эпизод без отправки уведомления.
     */
    data class Candidate(
        val alert: Alert,
        val window: String,
        val sessionId: String,
        val episodeId: Long,
        val questionId: String?,
        val silenced: Boolean = false,
    )

    private data class EpisodeKey(val window: String, val sessionId: String)
    private class Episode(val id: Long) { var done = false }

    private var nextEpisodeId: Long = 0L
    private val episodes = mutableMapOf<EpisodeKey, Episode>()
    private val lastAlertAt = mutableMapOf<EpisodeKey, Long>()
    private val lastQuestion = mutableMapOf<EpisodeKey, String>()

    /** Есть эпизод, который ждёт только того, что мак освободится: надо проверять [away]. */
    var needsAwayCheck = false
        private set

    /** Карта `(window.uppercase(), sessionId) -> episodeId` для blocked-эпизодов, ждущих проверки «мак свободен». */
    var awaitingAway: Map<Pair<String, String>, Long> = emptyMap()
        private set

    fun update(items: List<SessionRow.Item>, away: Boolean, nowMs: Long, watching: String? = null): List<Alert> {
        val windows = items.map { it.window.uppercase() }.toSet()
        return update(items, freshWindows = windows, listedWindows = windows, away = away, nowMs = nowMs, watching = watching)
    }

    /**
     * Обновление по окнам с немедленной фиксацией кандидатов (удобно для прямых вызовов и юнит-тестов).
     */
    fun update(
        freshItems: List<SessionRow.Item>,
        freshWindows: Set<String>,
        listedWindows: Set<String>?,
        away: Boolean,
        nowMs: Long,
        watching: String? = null,
        isWatching: ((window: String, sessionId: String) -> Boolean)? = null,
        awayFor: Map<Pair<String, String>, Long>? = null,
    ): List<Alert> {
        val candidates = evaluate(freshItems, freshWindows, listedWindows, away, nowMs, watching, isWatching, awayFor)
        val out = mutableListOf<Alert>()
        for (c in candidates) {
            if (commit(c, nowMs)) out += c.alert
        }
        return out
    }

    /**
     * Вычисляет кандидатов на уведомление по свежим окнам, не фиксируя `ep.done`/`lastAlertAt` (даже для тишины!):
     * вызывающий код сначала проверяет актуальный live-state на выходе, затем вызывает [commit].
     */
    fun evaluate(
        freshItems: List<SessionRow.Item>,
        freshWindows: Set<String>,
        listedWindows: Set<String>?,
        away: Boolean,
        nowMs: Long,
        watching: String? = null,
        isWatching: ((window: String, sessionId: String) -> Boolean)? = null,
        awayFor: Map<Pair<String, String>, Long>? = null,
    ): List<Candidate> {
        val normFresh = freshWindows.map { it.uppercase() }.toSet()
        val normListed = listedWindows?.map { it.uppercase() }?.toSet()
        val waiting = freshItems
            .filter { !it.stale && it.window.uppercase() in normFresh && it.session.needsYou && it.snooze?.held != true }
            .distinctBy { EpisodeKey(it.window.uppercase(), it.session.id) }
        val waitingKeys = waiting.map { EpisodeKey(it.window.uppercase(), it.session.id) }.toSet()

        val it = episodes.entries.iterator()
        while (it.hasNext()) {
            val key = it.next().key
            val unlisted = normListed != null && key.window !in normListed
            val settledInFreshWindow = key.window in normFresh && key !in waitingKeys
            if (unlisted || settledInFreshWindow) it.remove()
        }

        val out = mutableListOf<Candidate>()
        val pendingAway = mutableMapOf<Pair<String, String>, Long>()
        for (row in waiting) {
            val s = row.session
            val normWin = row.window.uppercase()
            val key = EpisodeKey(normWin, s.id)
            val ep = episodes.getOrPut(key) { Episode(++nextEpisodeId) }
            if (ep.done) continue
            val suppressed = isWatching?.invoke(row.window, s.id) ?: (s.id == watching)
            if (suppressed) continue
            val ask = s.question?.let { PresentationAsk.of(it.ask) }
            val qid = ask?.id ?: s.question?.let { "held" }
            val isAway = away || (awayFor != null && awayFor[normWin to s.id] == ep.id)
            if (qid == null && !isAway) { pendingAway[normWin to s.id] = ep.id; continue }
            out += Candidate(
                alert = Alert(s.id, s.name.ifBlank { "agterm" }.take(64), row.window, qid, ask?.title),
                window = normWin,
                sessionId = s.id,
                episodeId = ep.id,
                questionId = qid,
                silenced = silencedByQuiet(key, qid, nowMs),
            )
        }
        awaitingAway = pendingAway
        needsAwayCheck = pendingAway.isNotEmpty()
        return out
    }

    /**
     * Оценивает ТОЛЬКО цели конкретной away-пробы `(window.uppercase(), sessionId) -> episodeId`:
     * никогда не трогает, не создаёт и не помечает выполненными посторонние сессии, прямые вопросы или тишину до [commit].
     */
    fun evaluateAwayTargets(
        liveFreshItems: List<SessionRow.Item>,
        targets: Map<Pair<String, String>, Long>,
        nowMs: Long,
        isWatching: ((window: String, sessionId: String) -> Boolean)? = null,
    ): List<Candidate> {
        if (targets.isEmpty()) return emptyList()
        val out = mutableListOf<Candidate>()
        val seen = mutableSetOf<EpisodeKey>()
        for (row in liveFreshItems) {
            if (row.stale || !row.session.needsYou || row.snooze?.held == true) continue
            val normWin = row.window.uppercase()
            val s = row.session
            val expectedEp = targets[normWin to s.id] ?: continue
            val key = EpisodeKey(normWin, s.id)
            if (!seen.add(key)) continue
            val ep = episodes[key] ?: continue
            if (ep.id != expectedEp || ep.done) continue
            if (isWatching?.invoke(row.window, s.id) == true) continue
            val ask = s.question?.let { PresentationAsk.of(it.ask) }
            val qid = ask?.id ?: s.question?.let { "held" }
            out += Candidate(
                alert = Alert(s.id, s.name.ifBlank { "agterm" }.take(64), row.window, qid, ask?.title),
                window = normWin,
                sessionId = s.id,
                episodeId = ep.id,
                questionId = qid,
                silenced = silencedByQuiet(key, qid, nowMs),
            )
        }
        return out
    }

    /**
     * Фиксирует эпизод и окно тишины для допущенного к публикации (или валидированного тихого) кандидата.
     * Возвращает true, если уведомление действительно следует отправить (не задублировано и не в тишине).
     */
    fun commit(candidate: Candidate, nowMs: Long): Boolean {
        val key = EpisodeKey(candidate.window.uppercase(), candidate.sessionId)
        val ep = episodes[key] ?: return false
        if (ep.id != candidate.episodeId || ep.done) return false
        val silenced = candidate.silenced || silencedByQuiet(key, candidate.questionId, nowMs)
        ep.done = true
        awaitingAway = awaitingAway - (key.window to key.sessionId)
        needsAwayCheck = awaitingAway.isNotEmpty()
        if (silenced) return false
        lastAlertAt[key] = nowMs
        if (candidate.questionId != null) lastQuestion[key] = candidate.questionId
        return true
    }

    private fun silencedByQuiet(key: EpisodeKey, qid: String?, nowMs: Long): Boolean {
        val last = lastAlertAt[key] ?: return false
        val freshQuestion = qid != null && qid != lastQuestion[key]
        return nowMs - last < quietMs && !freshQuestion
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
