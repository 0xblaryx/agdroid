package dev.agdroid.ssh

import dev.agdroid.core.AlertRules
import dev.agdroid.core.MacAway
import dev.agdroid.core.PresentationAsk
import dev.agdroid.core.SessionRow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Наблюдатель одного мака для уведомлений: поток каталога + [AlertRules] + проверка «мак свободен» каждые 5 с,
 * пока есть blocked-сессия без уведомления. Фактические публикация и снятие уведомлений защищены проверкой
 * [admit] прямо на входе в sink (с точностью до поколения стрима, `admissionId` и `changeSeq` дельт), а
 * дедупликация (`AlertRules.commit`) фиксируется только для допущенного исхода.
 */
class HostWatch(
    private val connect: () -> HostConnection,
    private val onAlert: (AlertRules.Alert) -> Unit,
    private val watching: () -> String? = { null },
    private val isWatching: ((window: String, sessionId: String) -> Boolean)? = null,
    private val assumeAway: Boolean = false,
    private val awayEveryMs: Long = 5_000,
    private val clock: () -> Long = System::currentTimeMillis,
    rules: AlertRules = AlertRules(),
    private val acquire: () -> CatalogStream = { CatalogStream(connect).also { it.start() } },
    private val release: (CatalogStream) -> Unit = { it.stop() },
    /** Полностью свежий каталог: id сессий, что всё ещё ждут (для совместимости). */
    private val onSettled: (Set<String>) -> Unit = {},
    /** Полностью свежий каталог: пары `(window, sessionId)` всех ждущих сессий (для снятия legacy-уведомлений). */
    private val onAllSettled: (Set<Pair<String, String>>) -> Unit = {},
    /** Свежий каталог одного окна: id ждущих в нём сессий (ожидающие окна сюда не передаются). */
    private val onWindowSettled: (window: String, waiting: Set<String>) -> Unit = { _, _ -> },
    /** Авторитативный список окон мака: уведомления окон вне этого набора снимаются сразу. */
    private val onWindowsListed: (listedWindows: Set<String>) -> Unit = {},
    /** Sink-доставка уведомления с финальной проверкой [admit] непосредственно перед системным post. */
    private val deliverAlert: ((alert: AlertRules.Alert, admit: () -> Boolean) -> Boolean)? = null,
    /** Sink-снятие окна с финальной проверкой [admit] непосредственно перед системным cancel. */
    private val deliverWindowSettled: ((window: String, waiting: Set<String>, admit: () -> Boolean) -> Boolean)? = null,
    /** Sink-снятие закрытых окон с финальной проверкой [admit] непосредственно перед системным cancel. */
    private val deliverWindowsListed: ((listedWindows: Set<String>, admit: () -> Boolean) -> Boolean)? = null,
    /** Sink-снятие legacy-уведомлений с финальной проверкой [admit] непосредственно перед системным cancel. */
    private val deliverAllSettled: ((waitingByWindow: Set<Pair<String, String>>, admit: () -> Boolean) -> Boolean)? = null,
    /** Необязательный поток состояний (для детерминированных тестов без SSH-транспорта). */
    private val externalStates: StateFlow<CatalogStream.State>? = null,
    /** Необязательная проверка «мак свободен» (для детерминированных тестов без SSH). */
    private val probeAway: (() -> Boolean)? = null,
    /** Уведомление о завершении обработки одной проверки away (для детерминированных барьеров в тестах). */
    internal val onProbeEvaluated: ((Boolean) -> Unit)? = null,
    /** Уведомление о завершении обработки одного состояния коллектором (для детерминированных барьеров в тестах). */
    internal val onStateProcessed: ((CatalogStream.State) -> Unit)? = null,
) {
    private data class WindowVersion(val admissionId: Long, val changeSeq: Long)
    private data class ProbeTarget(val version: WindowVersion, val episodeId: Long)
    private data class ProbeSnapshot(
        val streamGen: Int,
        val targets: Map<Pair<String, String>, ProbeTarget>,
    )

    private val rules = rules
    private val rulesLock = Any()
    private val probeConnLock = Any()
    private val stopped = AtomicBoolean(false)
    var stream: CatalogStream? = null
        private set
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var probeConn: HostConnection? = null

    private fun extractFresh(st: CatalogStream.State): Triple<Set<String>, Set<String>?, List<SessionRow.Item>> {
        val live = st.status == CatalogStream.Status.Live
        val freshWinIds = if (live) {
            if (st.catalogs.isNotEmpty()) st.catalogs.filter { it.fresh }.map { it.window.id.uppercase() }.toSet()
            else if (st.fresh) st.rows.filterIsInstance<SessionRow.Item>().map { it.window.uppercase() }.toSet()
            else emptySet()
        } else emptySet()
        val listedWinIds = if (live && st.listed) st.listedWindows.map { it.id.uppercase() }.toSet() else null
        val freshItems = if (live) {
            st.rows.filterIsInstance<SessionRow.Item>()
                .filter { !it.stale && (st.catalogs.isEmpty() || it.window.uppercase() in freshWinIds) }
        } else emptyList()
        return Triple(freshWinIds, listedWinIds, freshItems)
    }

    private fun versionsOf(st: CatalogStream.State): Map<String, WindowVersion> =
        if (st.status == CatalogStream.Status.Live) {
            st.catalogs.mapNotNull { c ->
                if (c.fresh) c.window.id.uppercase() to WindowVersion(c.admissionId, c.changeSeq) else null
            }.toMap()
        } else emptyMap()

    private fun watchPredicate(): (String, String) -> Boolean =
        isWatching ?: { _, sid -> watching()?.let { it == sid } == true }

    /** Проверяет, что кандидат по-прежнему точно соответствует живому [cur] (поколение, версия окна, вопрос и watching). */
    private fun candidateMatchesLive(
        cur: CatalogStream.State,
        expectedGen: Int,
        expectedVersion: WindowVersion?,
        cand: AlertRules.Candidate,
    ): Boolean {
        if (stopped.get() || cur.status != CatalogStream.Status.Live || cur.streamGeneration != expectedGen) return false
        val normWin = cand.window.uppercase()
        if (cur.catalogs.isNotEmpty()) {
            val curVer = versionsOf(cur)[normWin] ?: return false
            if (expectedVersion != null && curVer != expectedVersion) return false
        } else if (!cur.fresh) {
            return false
        }
        if (watchPredicate().invoke(cand.alert.window, cand.sessionId)) return false
        val liveRow = cur.rows.firstOrNull {
            it is SessionRow.Item && !it.stale &&
                it.window.uppercase() == normWin &&
                it.session.id == cand.sessionId
        } as? SessionRow.Item ?: return false
        if (!liveRow.session.needsYou || liveRow.snooze?.held == true) return false
        val liveAsk = liveRow.session.question?.let { PresentationAsk.of(it.ask) }
        val liveQid = liveAsk?.id ?: liveRow.session.question?.let { "held" }
        return liveQid == cand.questionId
    }

    /** Допуск и фиксация одного кандидата (включая тихий исход тишины) прямо в точке sink-доставки. */
    private fun dispatchCandidate(
        states: StateFlow<CatalogStream.State>,
        expectedGen: Int,
        expectedVersion: WindowVersion?,
        cand: AlertRules.Candidate,
    ) {
        if (cand.silenced) {
            // Тихий исход тишины тоже проверяет актуальность состояния до фиксации ep.done!
            synchronized(rulesLock) {
                if (candidateMatchesLive(states.value, expectedGen, expectedVersion, cand)) {
                    rules.commit(cand, clock())
                }
            }
            return
        }
        val admitAtSink: () -> Boolean = {
            synchronized(rulesLock) {
                if (candidateMatchesLive(states.value, expectedGen, expectedVersion, cand)) {
                    rules.commit(cand, clock())
                } else false
            }
        }
        val customDeliver = deliverAlert
        if (customDeliver != null) {
            // Быстрый предварительный отсев без захвата sinkLock, затем окончательная проверка + commit внутри sinkLock
            if (!candidateMatchesLive(states.value, expectedGen, expectedVersion, cand)) return
            customDeliver(cand.alert, admitAtSink)
        } else {
            if (admitAtSink()) onAlert(cand.alert)
        }
    }

    fun start() {
        val states = externalStates ?: acquire().also { stream = it }.state
        scope.launch {
            states.collect { st ->
                if (stopped.get()) return@collect
                val (freshWinIds, listedWinIds, liveFreshItems) = extractFresh(st)
                val versions = versionsOf(st)

                val candidates = synchronized(rulesLock) {
                    rules.evaluate(
                        liveFreshItems,
                        freshWinIds,
                        listedWinIds,
                        away = assumeAway,
                        nowMs = clock(),
                        isWatching = watchPredicate(),
                    )
                }
                for (cand in candidates) {
                    val normWin = cand.window.uppercase()
                    dispatchCandidate(states, st.streamGeneration, versions[normWin], cand)
                }

                // Снятие закрытых окон с проверкой актуального live-state прямо в sink
                if (listedWinIds != null) {
                    val admitListed: () -> Boolean = {
                        val cur = states.value
                        !stopped.get() &&
                            cur.status == CatalogStream.Status.Live &&
                            cur.streamGeneration == st.streamGeneration &&
                            cur.listed &&
                            cur.listedWindows.map { it.id.uppercase() }.toSet() == listedWinIds
                    }
                    val customListed = deliverWindowsListed
                    if (customListed != null) {
                        if (admitListed()) customListed(listedWinIds, admitListed)
                    } else if (admitListed()) {
                        onWindowsListed(listedWinIds)
                    }
                }
                // Поокновое снятие с проверкой точного (streamGeneration, admissionId, changeSeq) прямо в sink
                for (winId in freshWinIds) {
                    val expectedVer = versions[winId]
                    val admitWin: () -> Boolean = {
                        val cur = states.value
                        !stopped.get() &&
                            cur.status == CatalogStream.Status.Live &&
                            cur.streamGeneration == st.streamGeneration &&
                            (cur.catalogs.isEmpty() || versionsOf(cur)[winId] == expectedVer)
                    }
                    val waitingInWin = liveFreshItems
                        .filter { it.window.uppercase() == winId && it.session.needsYou && it.snooze?.held != true }
                        .map { it.session.id }
                        .toSet()
                    val customWin = deliverWindowSettled
                    if (customWin != null) {
                        if (admitWin()) customWin(winId, waitingInWin, admitWin)
                    } else if (admitWin()) {
                        onWindowSettled(winId, waitingInWin)
                    }
                }
                // Полное снятие (legacy-уведомления) с проверкой всех версий окон прямо в sink
                if (st.status == CatalogStream.Status.Live && st.fresh) {
                    val admitAll: () -> Boolean = {
                        val cur = states.value
                        !stopped.get() &&
                            cur.status == CatalogStream.Status.Live &&
                            cur.fresh &&
                            cur.streamGeneration == st.streamGeneration &&
                            (cur.catalogs.isEmpty() || versionsOf(cur) == versions)
                    }
                    val waitingRows = liveFreshItems.filter { it.session.needsYou && it.snooze?.held != true }
                    val waitingByWindow = waitingRows.map { it.window.uppercase() to it.session.id.uppercase() }.toSet()
                    val customAll = deliverAllSettled
                    if (customAll != null) {
                        if (admitAll()) customAll(waitingByWindow, admitAll)
                    } else if (admitAll()) {
                        onSettled(waitingRows.map { it.session.id }.toSet())
                        onAllSettled(waitingByWindow)
                    }
                }
                onStateProcessed?.invoke(st)
            }
        }
        scope.launch {
            while (isActive && !stopped.get()) {
                delay(awayEveryMs)
                val snapshot = synchronized(rulesLock) {
                    val liveSt = states.value
                    if (stopped.get() || assumeAway || liveSt.status != CatalogStream.Status.Live || rules.awaitingAway.isEmpty()) null
                    else {
                        val vers = versionsOf(liveSt)
                        val targets = rules.awaitingAway.mapNotNull { (key, epId) ->
                            val v = vers[key.first] ?: if (liveSt.catalogs.isEmpty() && liveSt.fresh) WindowVersion(0L, 0L) else null
                            v?.let { key to ProbeTarget(it, epId) }
                        }.toMap()
                        if (targets.isEmpty()) null else ProbeSnapshot(liveSt.streamGeneration, targets)
                    }
                } ?: continue
                val isAway = probe()
                if (!isAway || stopped.get()) {
                    onProbeEvaluated?.invoke(false)
                    continue
                }
                // Оцениваем ТОЛЬКО цели этой пробы и сохраняем ТОЧНУЮ версию окна (evaluatedVersions), на которой они вычислены!
                val evaluated: List<Pair<AlertRules.Candidate, WindowVersion?>> = synchronized(rulesLock) {
                    val liveSt = states.value
                    if (stopped.get() || liveSt.status != CatalogStream.Status.Live || liveSt.streamGeneration != snapshot.streamGen) {
                        emptyList()
                    } else {
                        val (_, _, liveFreshItems) = extractFresh(liveSt)
                        val evaluatedVersions = versionsOf(liveSt)
                        val validTargets = snapshot.targets.mapNotNull { (key, target) ->
                            val v = evaluatedVersions[key.first] ?: if (liveSt.catalogs.isEmpty() && liveSt.fresh) WindowVersion(0L, 0L) else null
                            if (v != null && v.admissionId == target.version.admissionId) key to target.episodeId else null
                        }.toMap()
                        if (validTargets.isEmpty()) emptyList()
                        else rules.evaluateAwayTargets(liveFreshItems, validTargets, clock(), watchPredicate())
                            .map { cand -> cand to evaluatedVersions[cand.window.uppercase()] }
                    }
                }
                for ((cand, evaluatedVer) in evaluated) {
                    dispatchCandidate(states, snapshot.streamGen, evaluatedVer, cand)
                }
                onProbeEvaluated?.invoke(true)
            }
        }
    }

    fun stop() {
        stopped.set(true)
        scope.cancel()
        stream?.let(release); stream = null
        val oldProbe = synchronized(probeConnLock) { probeConn.also { probeConn = null } }
        if (oldProbe != null) thread(name = "watch-probe-close", isDaemon = true) { runCatching { oldProbe.abort() } }
    }

    private fun probe(): Boolean {
        if (stopped.get()) return false
        if (assumeAway) return true
        probeAway?.let { return runCatching { it() }.getOrDefault(false) }
        return runCatching {
            // Не держим probeConnLock во время сетевого isAlive(): stop() на Main должен отцеплять и обрывать мгновенно
            val candidate = synchronized(probeConnLock) { if (stopped.get()) null else probeConn }
            val existing = candidate?.takeIf { !stopped.get() && runCatching { it.isAlive() }.getOrDefault(false) }
            if (candidate != null && existing == null) {
                val drop = synchronized(probeConnLock) { if (probeConn === candidate) { probeConn = null; candidate } else null }
                if (drop != null) runCatching { drop.abort() }
            }
            val c = existing ?: run {
                if (stopped.get()) return false
                val opened = connect()
                val adopted = synchronized(probeConnLock) {
                    if (stopped.get()) false else { probeConn = opened; true }
                }
                if (!adopted) { runCatching { opened.abort() }; return false }
                opened
            }
            if (stopped.get()) return false
            MacAway.parse(c.run(MacAway.probe, timeoutMs = 5000).stdout) ?: false
        }.getOrElse {
            val old = synchronized(probeConnLock) { probeConn.also { probeConn = null } }
            if (old != null) runCatching { old.abort() }
            false
        }
    }
}
