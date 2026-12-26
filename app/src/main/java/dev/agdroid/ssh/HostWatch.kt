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
     * Охраняемые эффекты (для [dev.agdroid.service.WatchService]): сборка уведомления / чтение активных уведомлений
     * идут вне замка, а реальная публикация (`notify`) / отмена (`cancel`) и коммит дедупликации выполняются
     * атомарно внутри переданного `admit { ... }` под замком ревизии каталога.
     */
    private val onAlertGuarded: ((AlertRules.Alert, streamId: String, revision: Long, admit: (() -> Unit) -> Boolean) -> Unit)? = null,
    private val onSettledGuarded: ((waiting: Set<String>, unloadedWindows: Set<String>, streamId: String, settledRev: Map<String, Long>, admit: (() -> Unit) -> Boolean) -> Unit)? = null,
) {
    private val rules = rules
    var stream: CatalogStream? = null
        private set
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val stateLock = Any()
    private val probeLock = Any()

    private data class Snapshot(
        val attemptId: Long = 0L,
        val revision: Long = 0L,
        val items: List<SessionRow.Item> = emptyList(),
        val settledRev: Map<String, Long> = emptyMap(),
        val unloadedWindows: Set<String> = emptySet(),
        val freshLive: Boolean = false,
        val refused: Boolean = false,
        val probeStopped: Boolean = false,
        val away: Boolean = false,
    )

    @Volatile private var snap = Snapshot()
    @Volatile private var stopped = false
    private val seenSettledRev = mutableMapOf<String, Long>()
    private var probeConn: HostConnection? = null
    private var probeAbort: HostConnection.DialAbort? = null
    private var probeGen = 0L

    /** Тестовые барьеры: вызываются в ключевых точках вместо фиксированных sleep. */
    @Volatile internal var onProbeTick: (() -> Unit)? = null
    @Volatile internal var onBeforePublishProbe: (() -> Unit)? = null
    @Volatile internal var onBeforeStopProbe: (() -> Unit)? = null

    fun start() {
        val stream = acquire().also { stream = it }
        scope.launch {
            stream.state.collect { st ->
                if (stopped) return@collect
                // Весь снимок (attemptId, revision, строки, fresh/refused) фиксируется атомарно под stateLock.
                // stateLock НИКОГДА не вкладывается в CatalogStream.wake (и обратно) — ABBA исключён.
                val attemptId = st.attemptId
                val revision = st.revision
                val refused = st.status is CatalogStream.Status.Refused
                val freshLive = st.status == CatalogStream.Status.Live && st.fresh && attemptId != 0L && revision != 0L
                val rowItems = st.rows.filterIsInstance<SessionRow.Item>()
                var detachProbe = false
                synchronized(stateLock) {
                    if (stopped) return@collect
                    val attemptChanged = attemptId != snap.attemptId
                    if (attemptChanged || refused) detachProbe = true
                    val loadedWindowIds = st.windows.map { it.first.id }.toSet()
                    val unloaded = st.knownWindows - loadedWindowIds
                    snap = Snapshot(
                        attemptId = attemptId,
                        revision = revision,
                        items = rowItems,
                        settledRev = st.settledRev,
                        unloadedWindows = unloaded,
                        freshLive = freshLive,
                        refused = refused,
                        probeStopped = if (refused) true else if (freshLive) false else snap.probeStopped,
                        away = if (attemptChanged || !freshLive || refused) false else snap.away,
                    )
                }
                if (detachProbe) closeProbeOffMain(detachProbeConn())
                if (freshLive) {
                    evaluate(attemptId, revision, stream, settle = true)
                }
            }
        }
        scope.launch {
            while (isActive && !stopped) {
                delay(awayEveryMs)
                if (stopped) break
                val candidateAttemptId = synchronized(stateLock) {
                    val cur = snap
                    if (stopped || !cur.freshLive || cur.refused || cur.probeStopped || cur.attemptId == 0L) 0L
                    else if (!synchronized(rules) { rules.needsAwayCheck }) {
                        if (cur.away) snap = cur.copy(away = false)
                        0L
                    } else if (isLiveAttempt(stream, cur.attemptId)) cur.attemptId
                    else 0L
                }
                if (candidateAttemptId != 0L) {
                    val probeRearmEpoch = stream.currentRearmEpoch()
                    val result = probe(candidateAttemptId, probeRearmEpoch)
                    onBeforePublishProbe?.invoke()
                    val evalRevision = synchronized(stateLock) {
                        val cur = snap
                        val valid = !stopped && cur.freshLive && !cur.refused && !cur.probeStopped &&
                            cur.attemptId == candidateAttemptId && isLiveAttempt(stream, candidateAttemptId)
                        if (valid) {
                            snap = cur.copy(away = result)
                            cur.revision
                        } else 0L
                    }
                    if (evalRevision != 0L) {
                        evaluate(candidateAttemptId, evalRevision, stream, settle = false)
                    }
                }
                onProbeTick?.invoke()
            }
        }
    }

    fun stop() {
        stopped = true
        synchronized(stateLock) { snap = Snapshot() }
        val toClose = detachProbeConn()
        scope.cancel()
        stream?.let(release); stream = null
        closeProbeOffMain(toClose)
    }

    private fun detachProbeConn(): Pair<HostConnection?, HostConnection.DialAbort?> = synchronized(probeLock) {
        probeGen++
        val c = probeConn.also { probeConn = null }
        val a = probeAbort.also { probeAbort = null }
        c to a
    }

    private fun closeProbeOffMain(pair: Pair<HostConnection?, HostConnection.DialAbort?>) {
        val (c, a) = pair
        if (c != null || a != null) {
            kotlin.concurrent.thread(name = "watch-probe-close", isDaemon = true) {
                runCatching { a?.abort() }
                runCatching { c?.close() }
            }
        }
    }

    /** Проверка живой попытки без захвата CatalogStream.wake (через @Volatile liveToken). */
    private fun isLiveAttempt(s: CatalogStream, expectedAttemptId: Long): Boolean {
        if (expectedAttemptId == 0L) return false
        val token = s.liveToken
        val st = s.state.value
        return token.attemptId == expectedAttemptId &&
            st.status == CatalogStream.Status.Live && st.fresh && st.attemptId == expectedAttemptId
    }

    /** Проверка точной ревизии без захвата CatalogStream.wake (через @Volatile liveToken). */
    private fun isLiveRevision(s: CatalogStream, expectedAttemptId: Long, expectedRevision: Long): Boolean {
        if (expectedAttemptId == 0L || expectedRevision == 0L) return false
        val token = s.liveToken
        val st = s.state.value
        return token.attemptId == expectedAttemptId && token.revision == expectedRevision &&
            st.status == CatalogStream.Status.Live && st.fresh &&
            st.attemptId == expectedAttemptId && st.revision == expectedRevision
    }

    private fun isSnapCurrent(expectedAttemptId: Long, expectedRevision: Long): Boolean {
        val cur = snap
        return !stopped && cur.freshLive && !cur.refused &&
            cur.attemptId == expectedAttemptId && cur.revision == expectedRevision
    }

    private fun canProbe(expectedAttemptId: Long): Boolean {
        val s = stream ?: return false
        val cur = snap
        return !stopped && cur.freshLive && !cur.refused && !cur.probeStopped &&
            cur.attemptId == expectedAttemptId && isLiveAttempt(s, expectedAttemptId)
    }

    /**
     * Вычисляет и фиксирует уведомления по одному, проверяя точную ревизию каталога под [CatalogStream.ifCurrentRevision]
     * (без захвата [stateLock] внутри `wake` — ABBA невозможен).
     * - При [onAlertGuarded] коммит дедупликации и сам Android `NotificationManager.notify` выполняются атомарно
     *   внутри одного `ifCurrentRevision`; отмена уведомлений (`onSettledGuarded`) также проверяется внутри него.
     */
    private suspend fun evaluate(
        expectedAttemptId: Long,
        expectedRevision: Long,
        s: CatalogStream,
        settle: Boolean,
    ) {
        mutex.withLock {
            val initial = snap
            if (stopped || !initial.freshLive || initial.refused ||
                initial.attemptId != expectedAttemptId || initial.revision != expectedRevision ||
                !isLiveRevision(s, expectedAttemptId, expectedRevision)) return
            val evalItems = initial.items
            val isAway = initial.away || assumeAway
            val nowMs = clock()
            val watched = watching()

            val unloaded = initial.unloadedWindows
            // Фиксируем завершение ушедших эпизодов по каждому загруженному и закрытому окну
            // (не трогая только открытые незагруженные/отказавшие окна из unloadedWindows).
            val pruned = s.ifCurrentRevision(expectedAttemptId, expectedRevision) {
                if (!isSnapCurrent(expectedAttemptId, expectedRevision)) return@ifCurrentRevision false
                synchronized(rules) {
                    val newlySettled = mutableSetOf<String>()
                    for ((id, rev) in initial.settledRev) {
                        val prev = seenSettledRev[id] ?: 0L
                        if (rev > prev) {
                            newlySettled += id
                            seenSettledRev[id] = rev
                        }
                    }
                    rules.pruneSettled(evalItems, unloadedWindows = unloaded, settledIds = newlySettled)
                }
                true
            } == true
            if (!pruned) return

            while (true) {
                val guarded = onAlertGuarded
                if (guarded != null) {
                    val draft = synchronized(rules) {
                        rules.stageNext(evalItems, isAway, nowMs, watched, unloadedWindows = unloaded)
                    }
                    if (draft.alerts.isEmpty()) {
                        s.ifCurrentRevision(expectedAttemptId, expectedRevision) {
                            if (isSnapCurrent(expectedAttemptId, expectedRevision)) {
                                synchronized(rules) { rules.commit(draft) }
                            }
                        }
                        break
                    }
                    val alert = draft.alerts.single()
                    var admitted = false
                    guarded(alert, s.streamId, expectedRevision) { postEffect ->
                        val ok = s.ifCurrentRevision(expectedAttemptId, expectedRevision) {
                            if (!isSnapCurrent(expectedAttemptId, expectedRevision)) return@ifCurrentRevision false
                            synchronized(rules) { rules.commit(draft) }
                            postEffect()
                            true
                        } == true
                        admitted = ok
                        ok
                    }
                    if (!admitted) return
                } else {
                    val before = synchronized(rules) { rules.snapshot() }
                    val step = s.ifCurrentRevision(expectedAttemptId, expectedRevision) {
                        if (!isSnapCurrent(expectedAttemptId, expectedRevision)) return@ifCurrentRevision null
                        synchronized(rules) {
                            val draft = rules.stageNext(evalItems, isAway, nowMs, watched, unloadedWindows = unloaded)
                            rules.commit(draft)
                        }
                    } ?: return

                    if (step.isEmpty()) break
                    val alert = step.single()
                    if (!isSnapCurrent(expectedAttemptId, expectedRevision) || !isLiveRevision(s, expectedAttemptId, expectedRevision)) {
                        synchronized(rules) { rules.restore(before) }
                        return
                    }
                    onAlert(alert)
                }
            }

            if (settle) {
                val waiting = s.ifCurrentRevision(expectedAttemptId, expectedRevision) {
                    if (isSnapCurrent(expectedAttemptId, expectedRevision)) {
                        evalItems.filter { it.session.needsYou && it.snooze?.held != true }.map { it.session.id }.toSet()
                    } else null
                } ?: return
                val settleGuarded = onSettledGuarded
                if (settleGuarded != null) {
                    settleGuarded(waiting, unloaded, s.streamId, initial.settledRev) { cancelEffect ->
                        s.ifCurrentRevision(expectedAttemptId, expectedRevision) {
                            if (!isSnapCurrent(expectedAttemptId, expectedRevision)) return@ifCurrentRevision false
                            cancelEffect()
                            true
                        } == true
                    }
                } else if (isSnapCurrent(expectedAttemptId, expectedRevision) && isLiveRevision(s, expectedAttemptId, expectedRevision)) {
                    val keep = if (unloaded.isEmpty()) waiting else waiting + synchronized(rules) { rules.unloadedEpisodeIds(unloaded) }
                    onSettled(keep)
                }
            }
        }
    }

    private fun stopProbe(
        refused: CatalogStream.Status.Refused,
        expectedAttemptId: Long,
        probeRearmEpoch: Long,
        rearmableAcrossReturn: Boolean = false,
    ) {
        onBeforeStopProbe?.invoke()
        val s = stream ?: return
        val marked = synchronized(stateLock) {
            val cur = snap
            if (stopped || expectedAttemptId == 0L || cur.attemptId != expectedAttemptId || s.liveToken.attemptId != expectedAttemptId) false
            else {
                snap = cur.copy(probeStopped = true, away = false)
                true
            }
        }
        if (!marked) return
        val (oldConn, oldAbort) = detachProbeConn()
        runCatching { oldAbort?.abort() }
        if (oldConn != null) runCatching { oldConn.close() }
        s.stopWith(
            refused,
            expectedAttemptId = expectedAttemptId,
            probeRearmEpoch = probeRearmEpoch,
            rearmableAcrossReturn = rearmableAcrossReturn,
        )
    }

    private fun probe(attemptId: Long, probeRearmEpoch: Long): Boolean {
        if (assumeAway) return canProbe(attemptId)
        if (!canProbe(attemptId)) return false
        val (existing, gen) = synchronized(probeLock) { probeConn to probeGen }
        val reusable = existing?.takeIf { it.isAlive() }
        if (reusable == null && existing != null) {
            val stale = synchronized(probeLock) {
                if (probeGen == gen && probeConn === existing) { probeConn = null; existing } else null
            }
            runCatching { stale?.close() }
        }
        if (reusable == null && !canProbe(attemptId)) return false
        val dialAbort = HostConnection.DialAbort()
        return try {
            val c = reusable ?: run {
                val registered = synchronized(probeLock) {
                    if (canProbe(attemptId) && probeGen == gen) { probeAbort = dialAbort; true } else false
                }
                if (!registered) return false
                val freshConn = try {
                    HostConnection.withAbort(dialAbort) { connect() }
                } finally {
                    synchronized(probeLock) { if (probeAbort === dialAbort) probeAbort = null }
                }
                val installed = synchronized(probeLock) {
                    if (canProbe(attemptId) && probeGen == gen && !dialAbort.isAborted) { probeConn = freshConn; true } else false
                }
                if (!installed) {
                    runCatching { freshConn.close() }
                    return false
                }
                freshConn
            }
            if (!canProbe(attemptId)) return false
            val res = MacAway.parse(c.run(MacAway.probe, timeoutMs = 5000).stdout) ?: false
            if (canProbe(attemptId)) res else false
        } catch (e: HostKeyMismatch) {
            if (!stopped && probeGen == gen && !dialAbort.isAborted) stopProbe(CatalogStream.Status.Refused(e.text, e.presented, CatalogStream.StopReason.HOST_KEY_CHANGED), attemptId, probeRearmEpoch)
            false
        } catch (e: KeyRefused) {
            if (!stopped && probeGen == gen && !dialAbort.isAborted) stopProbe(CatalogStream.Status.Refused(e.text, stop = CatalogStream.StopReason.KEY_REFUSED), attemptId, probeRearmEpoch)
            false
        } catch (e: PresenceNeeded) {
            if (!stopped && probeGen == gen && !dialAbort.isAborted) {
                stopProbe(
                    CatalogStream.Status.Refused(e.text, stop = e.stopReason()),
                    attemptId,
                    probeRearmEpoch,
                    rearmableAcrossReturn = e.noForeground && !e.invalidated && !e.refused,
                )
            }
            false
        } catch (_: Exception) {
            val drop = synchronized(probeLock) {
                if (probeGen == gen) probeConn.also { probeConn = null } else null
            }
            runCatching { drop?.close() }
            false
        }
    }
}
