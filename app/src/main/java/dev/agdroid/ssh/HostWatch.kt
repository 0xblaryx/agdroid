package dev.agdroid.ssh

import dev.agdroid.core.AlertRules
import dev.agdroid.core.MacAway
import dev.agdroid.core.SessionRow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Наблюдатель одного мака для уведомлений: поток каталога + [AlertRules] + проверка «мак свободен» каждые 5 с,
 * пока есть blocked-сессия без уведомления. Без Android: гоняется в JVM-тестах против подставного мака.
 */
class HostWatch(
    private val connect: () -> HostConnection,
    private val onAlert: (AlertRules.Alert) -> Unit,
    private val watching: () -> String? = { null },
    /** Monotonic counter bumped whenever the user leaves a watched session (never conflated by null->id->null). */
    private val watchingLeaveSeq: kotlinx.coroutines.flow.StateFlow<Long>? = null,
    private val assumeAway: Boolean = false,
    private val awayEveryMs: Long = 5_000,
    private val clock: () -> Long = System::currentTimeMillis,
    rules: AlertRules = AlertRules(),
    private val acquire: () -> CatalogStream = { CatalogStream(connect).also { it.start() } },
    private val release: (CatalogStream) -> Unit = { it.stop() },
    /**
     * Свежий каталог: id сессий, что всё ещё ждут. Уведомления остальных устарели — ответили, сессию или окно закрыли
     * (iOS `DeliveredAlerts`). Только по свежему: в неполном каталоге ждущей сессии может просто не быть.
     */
    private val onSettled: (Set<String>) -> Unit = {},
    /**
     * Pure-memory linearized alert sink: admits an ordered effect via [EffectGate.admit] under
     * [CatalogStream.stateLock] (no IPC under the lock) and delivers on its own worker after rechecking
     * [EffectGate.stillValidForDelivery]. Returns true ONLY when admitted.
     */
    private val deliverAlert: ((AlertRules.Alert, EffectGate) -> Boolean)? = null,
    /** Pure-memory linearized settlement sink: admits via [EffectGate.admit], reconciles off-lock on its worker. */
    private val deliverSettled: ((Set<String>, EffectGate) -> Unit)? = null,
) {
    /**
     * Pure-memory reservation + delivery-time validity + commit/release callbacks passed to notification sinks.
     * [admit] reserves the session under [CatalogStream.stateLock] without consuming the episode; [onDelivered]
     * commits the episode/cooldown once NotificationManager IPC executes; [onDropped] releases the reservation
     * without consuming the episode and triggers re-evaluation of any waiting replacement question.
     */
    class EffectGate(
        val admit: (() -> Unit) -> Boolean,
        val stillValidForDelivery: () -> Boolean,
        val onDelivered: () -> Unit = {},
        val onDropped: () -> Unit = {},
        /** When non-null (partial catalog with loading/refused windows), cancel ONLY these confirmed-settled session IDs. */
        val confirmedSettled: Set<String>? = null,
    )

    private val rules = rules
    private val rulesLock = Any()
    private val inFlightAlerts = mutableSetOf<String>()
    var stream: CatalogStream? = null
        private set
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val probeLock = Object()
    /** Live catalog epoch for which the Mac was last confirmed away; never carried across reconnects. */
    @Volatile private var awayEpoch: Long? = null
    @Volatile private var stopped = false
    private var probeConn: HostConnection? = null
    private var pendingProbeLogin: HostConnection.CancelHandle? = null
    private var pendingProbeEpoch: Long = 0L
    /** Injectable liveness probe, tick, collector, and post-evaluation probe-completion hooks for deterministic tests. */
    @Volatile internal var checkAlive: (HostConnection) -> Boolean = { it.isAlive() }
    @Volatile internal var onAwayTick: (() -> Unit)? = null
    @Volatile internal var onProbeFinished: ((epoch: Long) -> Unit)? = null
    @Volatile internal var beforeCollect: ((CatalogStream.State) -> Unit)? = null

    private fun liveEpochOf(s: CatalogStream?): Long? {
        if (stopped || s == null) return null
        val st = s.state.value
        return if (st.status == CatalogStream.Status.Live && st.fresh && st.liveEpoch > 0L) st.liveEpoch else null
    }

    private fun cancelStaleProbeLogin(currentLiveEpoch: Long?) {
        val stale = synchronized(probeLock) {
            if (pendingProbeLogin != null && (currentLiveEpoch == null || pendingProbeEpoch != currentLiveEpoch)) {
                pendingProbeEpoch = 0L
                pendingProbeLogin.also { pendingProbeLogin = null }
            } else {
                null
            }
        }
        stale?.cancel()
    }

    fun start() {
        val stream = acquire().also { stream = it }
        // Capture watchingLeaveSeq baseline synchronously BEFORE launching either collector so a leave occurring
        // after catalog suppression and before the leave collector starts can never be skipped.
        val initialLeaveSeq = watchingLeaveSeq?.value ?: 0L
        scope.launch {
            stream.state.collect { st ->
                val curEpoch = if (st.status == CatalogStream.Status.Live && st.fresh && st.liveEpoch > 0L) st.liveEpoch else null
                // Retire any in-flight away-probe login for a lost or superseded catalog epoch immediately so a
                // stuck old server USERAUTH can never starve the replacement catalog's blocked-session alerts.
                cancelStaleProbeLogin(curEpoch)
                beforeCollect?.invoke(st)
                evaluateSnapshot(st, settle = true)
            }
        }
        watchingLeaveSeq?.let { wf ->
            scope.launch {
                var seen = initialLeaveSeq
                wf.collect { seq ->
                    if (seq != seen) {
                        seen = seq
                        if (!stopped) {
                            this@HostWatch.stream?.state?.value?.let { evaluateSnapshot(it, settle = false) }
                        }
                    }
                }
            }
        }
        scope.launch {
            while (isActive && !stopped) {
                delay(awayEveryMs)
                if (stopped) break
                onAwayTick?.invoke()
                val s = this@HostWatch.stream
                val epoch = liveEpochOf(s)
                if (epoch != null && rules.needsAwayCheck) {
                    try {
                        val result = probe(s!!, epoch)
                        // Bind away result strictly to the live epoch that was probed and evaluate against the
                        // current live snapshot inside mutex so old rows from a previous catalog can never alert.
                        finishAwayProbe(s, epoch, result)
                    } finally {
                        onProbeFinished?.invoke(epoch)
                    }
                } else {
                    awayEpoch = null
                }
            }
        }
    }

    fun stop() {
        val currentStream = stream
        if (currentStream != null) {
            synchronized(currentStream.stateLock) {
                stopped = true
                awayEpoch = null
            }
        } else {
            stopped = true
            awayEpoch = null
        }
        cancelStaleProbeLogin(null)
        scope.cancel()
        stream?.let(release); stream = null
        retireProbeConn(null)
    }

    private suspend fun evaluateSnapshot(st: CatalogStream.State, settle: Boolean) = mutex.withLock {
        val s = stream ?: return
        if (stopped || st !== s.state.value) return
        val epoch = if (st.status == CatalogStream.Status.Live && st.fresh && st.liveEpoch > 0L) st.liveEpoch else null
        if (epoch == null) return
        val rows = st.rows.filterIsInstance<SessionRow.Item>()
        val isAwayForSnapshot = assumeAway || (awayEpoch == epoch)
        commitAndPublish(s, st, rows, isAwayForSnapshot, settle)
    }

    private suspend fun finishAwayProbe(s: CatalogStream, epoch: Long, result: Boolean) = mutex.withLock {
        if (stopped || stream !== s) {
            awayEpoch = null
            return
        }
        val current = s.state.value
        val currentEpoch = if (current.status == CatalogStream.Status.Live && current.fresh && current.liveEpoch > 0L) current.liveEpoch else null
        if (currentEpoch != epoch) {
            awayEpoch = null
            return
        }
        awayEpoch = if (result) epoch else null
        val rows = current.rows.filterIsInstance<SessionRow.Item>()
        val isAwayForSnapshot = assumeAway || (awayEpoch == epoch)
        commitAndPublish(s, current, rows, isAwayForSnapshot, settle = false)
    }

    /**
     * Stages rule updates without mutating [rules], reserves each alert in memory under [CatalogStream.stateLock]
     * (never holding locks across NotificationManager IPC), commits episode/cooldown ONLY on delivery via
     * [EffectGate.onDelivered], and releases the reservation cleanly via [EffectGate.onDropped] if dropped.
     */
    private fun commitAndPublish(
        s: CatalogStream,
        st: CatalogStream.State,
        rows: List<SessionRow.Item>,
        isAwayForSnapshot: Boolean,
        settle: Boolean,
    ) {
        fun stillCurrent(): Boolean = !stopped && stream === s && s.state.value === st
        fun alertStillValidAtDelivery(alert: AlertRules.Alert, episodeId: Long): Boolean = synchronized(s.stateLock) {
            if (stopped || stream !== s || watching() == alert.sessionId) return false
            val cur = s.state.value
            if (cur.status != CatalogStream.Status.Live || !cur.fresh || cur.liveEpoch != st.liveEpoch) return false
            val curEpId = cur.waitingEpochs[alert.sessionId]
            if (curEpId != null && curEpId != episodeId) return false
            val item = cur.rows.filterIsInstance<SessionRow.Item>().firstOrNull { it.session.id == alert.sessionId }
                ?: return false
            val qid = item.session.question?.let { dev.agdroid.core.PresentationAsk.of(it.ask)?.id ?: "held" }
            item.session.needsYou && item.snooze?.held != true && qid == alert.questionId
        }
        fun settleStillValidAtDelivery(): Boolean = synchronized(s.stateLock) { stillCurrent() }

        val nowMs = clock()
        val watchingId = watching()
        val partial = st.loading || st.refused.isNotEmpty()
        val staged = synchronized(rulesLock) {
            rules.plan(rows, isAwayForSnapshot, nowMs, watchingId, externalEpisodeIds = st.waitingEpochs, partial = partial)
        }
        if (!stillCurrent()) return
        val committed = HashSet<String>(staged.alerts.size)
        for (alert in staged.alerts) {
            if (!stillCurrent()) return
            val episodeId = staged.nextEpisodes[alert.sessionId]?.first ?: 0L
            var reserved = false
            val gate = EffectGate(
                admit = { enqueue ->
                    synchronized(s.stateLock) {
                        if (!stillCurrent() || watching() == alert.sessionId) return@synchronized false
                        val canReserve = synchronized(rulesLock) {
                            if (alert.sessionId in inFlightAlerts || rules.isEpisodeDone(alert.sessionId, episodeId)) false else {
                                rules.reserveEpisode(alert.sessionId, episodeId)
                                inFlightAlerts += alert.sessionId
                                true
                            }
                        }
                        if (!canReserve) return@synchronized false
                        reserved = true
                        enqueue()
                        true
                    }
                },
                stillValidForDelivery = { alertStillValidAtDelivery(alert, episodeId) },
                onDelivered = {
                    val supersededEpisode = synchronized(rulesLock) {
                        inFlightAlerts.remove(alert.sessionId)
                        !rules.commitAlertForEpisode(alert, nowMs, episodeId)
                    }
                    // If a brand-new episode started while IPC ran, re-evaluate so the new episode alerts cleanly.
                    if (supersededEpisode && !stopped && stream === s) {
                        scope.launch { evaluateSnapshot(s.state.value, settle = false) }
                    }
                },
                onDropped = {
                    synchronized(rulesLock) {
                        inFlightAlerts.remove(alert.sessionId)
                    }
                    // A replacement question or cleared watching state may have arrived while this alert was in-flight.
                    if (!stopped && stream === s) {
                        scope.launch { evaluateSnapshot(s.state.value, settle = false) }
                    }
                },
            )
            val accepted = if (deliverAlert != null) {
                deliverAlert.invoke(alert, gate)
            } else {
                val ok = gate.admit { onAlert(alert) }
                if (ok) gate.onDelivered()
                ok
            }
            if (!accepted) {
                if (reserved) {
                    synchronized(rulesLock) { inFlightAlerts.remove(alert.sessionId) }
                }
                if (!stillCurrent()) return
                continue
            }
            if (deliverAlert == null) {
                committed += alert.sessionId
            }
        }
        if (!stillCurrent()) return
        synchronized(rulesLock) { rules.commitState(staged, committed) }
        if (settle && stillCurrent()) {
            val waiting = rows.filter { it.session.needsYou && it.snooze?.held != true }.map { it.session.id }.toSet()
            val confirmedSettled = if (partial) rows.map { it.session.id }.filterTo(HashSet()) { it !in waiting } else null
            if (confirmedSettled == null || confirmedSettled.isNotEmpty()) {
                val settleGate = EffectGate(
                    admit = { enqueue ->
                        synchronized(s.stateLock) {
                            if (!stillCurrent()) return@synchronized false
                            enqueue()
                            true
                        }
                    },
                    stillValidForDelivery = { settleStillValidAtDelivery() },
                    confirmedSettled = confirmedSettled,
                )
                if (deliverSettled != null) {
                    deliverSettled.invoke(waiting, settleGate)
                } else if (!partial) {
                    settleGate.admit { onSettled(waiting) }
                }
            }
        }
    }

    private fun retireProbeConn(expected: HostConnection?) {
        val toClose = synchronized(probeLock) {
            if (expected == null || probeConn === expected) {
                probeConn.also { probeConn = null }
            } else {
                expected
            }
        }
        runCatching { toClose?.close() }
    }

    private fun probe(s: CatalogStream, expectedEpoch: Long): Boolean {
        if (assumeAway) return true
        fun stillValid() = !stopped && liveEpochOf(s) == expectedEpoch
        if (!stillValid()) return false
        return runCatching {
            val existing = synchronized(probeLock) { probeConn }
            val alive = existing != null && checkAlive(existing)
            if (!stillValid()) {
                if (!alive && existing != null) retireProbeConn(existing)
                return false
            }
            val c = if (alive) {
                existing
            } else {
                if (existing != null) retireProbeConn(existing)
                val handle = HostConnection.CancelHandle()
                val registered = synchronized(probeLock) {
                    if (!stillValid()) {
                        false
                    } else {
                        pendingProbeLogin = handle
                        pendingProbeEpoch = expectedEpoch
                        true
                    }
                }
                if (!registered) {
                    handle.cancel()
                    return false
                }
                val fresh = try {
                    HostConnection.withCancel(handle) { connect() }
                } finally {
                    synchronized(probeLock) {
                        if (pendingProbeLogin === handle) {
                            pendingProbeLogin = null
                            pendingProbeEpoch = 0L
                        }
                    }
                }
                val adopted = synchronized(probeLock) {
                    if (!stillValid()) {
                        false
                    } else {
                        val prev = probeConn
                        probeConn = fresh
                        if (prev != null && prev !== fresh) runCatching { prev.close() }
                        true
                    }
                }
                if (!adopted) {
                    runCatching { fresh.close() }
                    return false
                }
                fresh
            }
            if (!stillValid()) return false
            MacAway.parse(c.run(MacAway.probe, timeoutMs = 5000).stdout) ?: false
        }.getOrElse {
            retireProbeConn(null)
            false
        }
    }
}
