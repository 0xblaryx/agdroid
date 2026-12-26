package dev.agdroid.core

/**
 * Результат проверки сессии в каталоге (iOS `CatalogLookup` в `PaneSession.swift:16-20`):
 * [Found] — актуальный снимок знает сессию; [Missing] — актуальный снимок подтвердил, что её или окна нет;
 * [Unknown] — каталог не на связи, ещё грузится или окно отказано, поэтому выводов о пропаже делать нельзя.
 */
sealed interface CatalogLookup {
    data class Found(val session: CatalogSession, val snoozeHeld: Boolean = false) : CatalogLookup
    data object Missing : CatalogLookup
    data object Unknown : CatalogLookup
}

/** Причина немедленной блокировки ввода на показанной панели (до закрытия attach). */
enum class InputGate {
    OPEN,
    HELD,
    SNOOZED,
    DAEMON_CHANGED,
    DISAPPEARED,
}

/** Итог оценки завершения attach по свежему каталогу (iOS `PaneSession.judgeExit`, `PaneSession.swift:847-899`). */
sealed interface ExitDecision {
    data object Unknown : ExitDecision
    data object Gone : ExitDecision
    /** Ушедшую половину заменяет исходная живая соседка — без захвата лидерства (`claim = false`). */
    data class FallbackSibling(val pane: CatalogPane) : ExitDecision
    /** Та же панель и демон живы (например, сервер сменил путь zmx) — можно переподключиться. */
    data class Reattach(val pane: CatalogPane) : ExitDecision
}

/** Итог явного переключения половины после завершения выхода с предыдущей (iOS `PaneSession.switchPane`, `PaneSession.swift:352-371`). */
sealed interface SwitchOutcome {
    data class Open(val pane: CatalogPane, val claim: Boolean) : SwitchOutcome
    /** Каталог стал неактуальным во время ухода: цель не захватываем, оставляем экран в Unknown с возможностью Retry. */
    data object Unknown : SwitchOutcome
    data object Gone : SwitchOutcome
}

/**
 * Правила живого наблюдения терминала за каталогом: выбор панели по identity, не-захватывающие переходы на соседку,
 * мгновенная блокировка ввода и различие между [CatalogLookup.Unknown] и подтверждённой пропажей.
 */
object LiveTerminal {
    fun sameId(a: String?, b: String?): Boolean = a != null && b != null && a.equals(b, ignoreCase = true)

    fun lookup(
        fresh: Boolean,
        listed: List<MacFeed.Window>,
        listedKnown: Boolean,
        windows: List<Pair<MacFeed.Window, CatalogSnapshot>>,
        refused: List<Pair<MacFeed.Window, UiText>>,
        loading: Boolean,
        sessionId: String,
        window: String?,
        nowSeconds: Double,
        freshWindows: Set<String> = if (fresh) windows.map { it.first.id.uppercase() }.toSet() else emptySet(),
    ): CatalogLookup {
        if (!fresh) return CatalogLookup.Unknown
        val freshSet = freshWindows.map { it.uppercase() }.toSet()
        if (window != null) {
            if (listedKnown && listed.none { sameId(it.id, window) }) return CatalogLookup.Missing
            if (refused.any { sameId(it.first.id, window) }) return CatalogLookup.Unknown
            if (window.uppercase() !in freshSet) return CatalogLookup.Unknown
            val snapshot = windows.firstOrNull { sameId(it.first.id, window) }?.second ?: return CatalogLookup.Unknown
            val session = findSession(snapshot, sessionId) ?: return CatalogLookup.Missing
            return CatalogLookup.Found(session, SnoozeVisibility(snapshot, nowSeconds).holdsDelivery(session.id))
        }
        for ((w, snapshot) in windows) {
            if (w.id.uppercase() !in freshSet) continue
            val session = findSession(snapshot, sessionId)
            if (session != null) {
                return CatalogLookup.Found(session, SnoozeVisibility(snapshot, nowSeconds).holdsDelivery(session.id))
            }
        }
        val allListedFresh = listed.all { it.id.uppercase() in freshSet }
        return if (!loading && refused.isEmpty() && allListedFresh && (listedKnown || windows.isNotEmpty())) CatalogLookup.Missing
        else CatalogLookup.Unknown
    }

    fun findSession(snapshot: CatalogSnapshot, sessionId: String): CatalogSession? =
        snapshot.workspaces.asSequence().flatMap { it.sessions.asSequence() }.firstOrNull { sameId(it.id, sessionId) }

    fun runningPane(session: CatalogSession, identity: String): CatalogPane? =
        session.panes.firstOrNull { sameId(it.identity, identity) && it.held != true && it.endpoint != null }

    fun siblingsOf(session: CatalogSession, paneIdentity: String): Set<String> {
        // если самой панели уже нет в снимке, оставшиеся панели могли заменить её — они не соседки
        if (session.panes.none { sameId(it.identity, paneIdentity) }) return emptySet()
        return session.panes.mapNotNull { it.identity.uppercase().takeUnless { id -> id == paneIdentity.uppercase() } }.toSet()
    }

    /**
     * Обновляет блокировку ввода по живому каталогу. При [CatalogLookup.Unknown] не снимает уже поднятый запрет
     * и не закрывает уже открытый ввод, чтобы временный обрыв каталога не выдавал ложную потерю.
     */
    fun inputGate(lookup: CatalogLookup, activePane: CatalogPane, current: InputGate): InputGate = when (lookup) {
        CatalogLookup.Unknown -> current
        CatalogLookup.Missing -> InputGate.DISAPPEARED
        is CatalogLookup.Found -> {
            val session = lookup.session
            if (!session.isLive) InputGate.DISAPPEARED
            else {
                val same = session.panes.firstOrNull { sameId(it.identity, activePane.identity) }
                when {
                    same == null -> InputGate.DISAPPEARED
                    same.daemon != activePane.daemon -> InputGate.DAEMON_CHANGED
                    same.held == true -> InputGate.HELD
                    lookup.snoozeHeld -> InputGate.SNOOZED
                    same.endpoint == null -> InputGate.DISAPPEARED
                    else -> InputGate.OPEN
                }
            }
        }
    }

    /**
     * Новые метаданные (например, переехавший путь zmx) только для той же панели и того же демона
     * (iOS `PaneSession.swift:874-875`); при смене демона возвращает старую панель, чтобы attach не ушёл к чужому демону.
     */
    fun updatedPane(lookup: CatalogLookup, activePane: CatalogPane): CatalogPane {
        val found = lookup as? CatalogLookup.Found ?: return activePane
        val same = found.session.panes.firstOrNull { sameId(it.identity, activePane.identity) } ?: return activePane
        return if (same.daemon == activePane.daemon && same.endpoint != null) same else activePane
    }

    /**
     * Первая живая панель, которая уже была соседкой при старте текущего attach (iOS `PaneSession.showSibling`,
     * `PaneSession.swift:886-899`): панель, заменившая сессию позже, сюда не попадает.
     */
    fun fallbackSibling(session: CatalogSession, knownSiblings: Set<String>): CatalogPane? {
        if (knownSiblings.isEmpty()) return null
        val allowed = knownSiblings.map { it.uppercase() }.toSet()
        return session.panes.firstOrNull { it.identity.uppercase() in allowed && it.held != true && it.endpoint != null }
    }

    fun judgeExit(lookup: CatalogLookup, activePane: CatalogPane, knownSiblings: Set<String>): ExitDecision = when (lookup) {
        CatalogLookup.Unknown -> ExitDecision.Unknown
        CatalogLookup.Missing -> ExitDecision.Gone
        is CatalogLookup.Found -> {
            val session = lookup.session
            if (!session.isLive) {
                ExitDecision.Gone
            } else {
                val same = session.panes.firstOrNull { sameId(it.identity, activePane.identity) }
                when {
                    same == null -> fallbackSibling(session, knownSiblings)?.let(ExitDecision::FallbackSibling) ?: ExitDecision.Gone
                    same.daemon != activePane.daemon || same.held == true || same.endpoint == null -> ExitDecision.Gone
                    else -> ExitDecision.Reattach(same)
                }
            }
        }
    }

    /**
     * Решение после завершения ухода с [previousPane] ради [targetIdentity] (iOS `PaneSession.switchPane`,
     * `PaneSession.swift:352-371`):
     * - только актуальный [CatalogLookup.Found] разрешает захват цели (`claim = true`);
     * - при [CatalogLookup.Unknown] цель не захватываем: возвращаем [SwitchOutcome.Unknown], чтобы Retry разрешил переход;
     * - цель пропала/остановлена во время ухода, но прежняя панель жива с тем же демоном → остаться на прежней
     *   без захвата (`claim = false`), ведь мы её только что отпустили;
     * - обе недоступны → [SwitchOutcome.Gone], никогда не захватывая третью панель.
     */
    fun resolveSwitchAfterLeave(
        lookup: CatalogLookup,
        targetIdentity: String,
        previousPane: CatalogPane,
    ): SwitchOutcome = when (lookup) {
        CatalogLookup.Unknown -> SwitchOutcome.Unknown
        CatalogLookup.Missing -> SwitchOutcome.Gone
        is CatalogLookup.Found -> {
            val session = lookup.session
            if (!session.isLive) {
                SwitchOutcome.Gone
            } else {
                runningPane(session, targetIdentity)?.let { return SwitchOutcome.Open(it, claim = true) }
                val prev = runningPane(session, previousPane.identity)?.takeIf { it.daemon == previousPane.daemon }
                if (prev != null) SwitchOutcome.Open(prev, claim = false) else SwitchOutcome.Gone
            }
        }
    }

    /** Цель для `keymap run`: null для одиночной сессии, identity показанной панели для разделённой. */
    data class CommandTarget(val pane: String?)

    /**
     * Проверяет, можно ли запускать команду мака прямо сейчас, и вычисляет `--pane-id` из актуального каталога:
     * требует свежего [CatalogLookup.Found] с той же живой панелью, тем же демоном и открытыми воротами ввода.
     */
    fun resolveCommandTarget(lookup: CatalogLookup, activePane: CatalogPane): CommandTarget? {
        val found = lookup as? CatalogLookup.Found ?: return null
        if (inputGate(found, activePane, InputGate.OPEN) != InputGate.OPEN) return null
        return CommandTarget(activePane.identity.takeIf { found.session.panes.size > 1 })
    }

    /**
     * Застрявший черновик ушедшей половины разделения (iOS `PaneView.stranded`, `PaneView.swift:188-193`):
     * показываем только когда каталог актуален, сессия подтверждена, экран устоялся и ухода нет.
     */
    fun strandedDraft(
        drafts: ComposeDrafts,
        lookup: CatalogLookup,
        settled: Boolean,
        leaving: Boolean,
        sessionId: String,
        shownIdentity: String,
    ): String? {
        if (!settled || leaving) return null
        val found = lookup as? CatalogLookup.Found ?: return null
        if (!found.session.isLive) return null
        return drafts.stranded(sessionId, shownIdentity, found.session.panes.map { it.identity })
    }
}
