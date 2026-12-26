package dev.agdroid.core

/** Строки списка сессий для экрана (docs/protocol/01 §2.11; iOS `Sessions/SessionList.swift`). */
sealed interface SessionRow {
    enum class Kind { NEEDS_YOU, WINDOW, WORKSPACE, SNOOZED }
    /** Явный раздел строки: различает «Ждут вас», дерево (включая корневые сессии без заголовка) и «Усыплённые». */
    enum class Section { NEEDS_YOU, WORKSPACE, SNOOZED }

    val rowKey: String

    /** У заголовка окна [key] — id окна, [worst] — худший статус его сессий (iOS SessionsView `WindowHeader`). */
    data class Header(
        val title: String,
        val kind: Kind = Kind.WORKSPACE,
        val tint: String? = null,
        val key: String? = null,
        val worst: CatalogStatus? = null,
        val tintOn: List<String>? = null,
        val window: String? = null,
    ) : SessionRow {
        override val rowKey: String
            get() = when (kind) {
                Kind.NEEDS_YOU -> "h:NEEDS_YOU"
                Kind.SNOOZED -> "h:SNOOZED"
                Kind.WINDOW -> "h:WINDOW:${key ?: title}"
                Kind.WORKSPACE -> "h:WORKSPACE:${window.orEmpty()}:${key ?: title}"
            }
    }

    /**
     * [parentName] показывается перед именем у строки, стоящей отдельно от родителя («Ждут вас», фильтр Flagged);
     * [companionOf] — имя родителя компаньона, где бы родитель ни стоял (iOS `SessionList.Row.companionOf`).
     * [place] — где сессия в «Ждут вас» и «Усыплённых»: окно (если окон несколько) и папка через « · ».
     * [section] — явный раздел строки (null допускается только для ручных тестовых списков, где раздел берётся из заголовка).
     */
    data class Item(
        val session: CatalogSession,
        val workspace: String,
        val window: String,
        val indent: Int,
        val parentName: String? = null,
        val companionOf: String? = null,
        val place: String? = null,
        /** Усыплена (своим snooze или родителя); [RowSnooze.held] — мак держит её уведомления. */
        val snooze: RowSnooze? = null,
        val section: Section? = null,
        val workspaceId: String? = null,
    ) : SessionRow {
        override val rowKey: String
            get() {
                val sec = section ?: Section.WORKSPACE
                val scope = if (sec == Section.WORKSPACE) ":${workspaceId.orEmpty()}" else ""
                return "s:$sec:$window$scope:${session.id.uppercase()}"
            }

        /** Сессия подходит под строку поиска: имя, родитель или контекст. */
        fun matches(query: String): Boolean {
            val q = query.trim()
            if (q.isEmpty()) return true
            return listOfNotNull(session.name, parentName, session.context).any { it.contains(q, ignoreCase = true) }
        }

        /**
         * Сессия занята или меняла статус после [cutoff] (epoch-секунды): статус не «простаивает»
         * или `statusSince` не раньше отсечки (iOS `SessionList.Row.isBusyOrChanged`).
         */
        fun busyOrChanged(cutoff: Double): Boolean =
            (session.status != null && session.status.state != "idle") || (session.statusSince?.let { it >= cutoff } ?: false)
    }
}

object SessionList {
    /** Ключ в наборе свёрток: раздел «Усыплённые» раскрыт. */
    const val SNOOZED_OPEN = "\u0000snoozed-open"

    /** Ключ свёрнутого окна мака в наборе свёрток. */
    fun windowFold(id: String) = "\u0000window:$id"

    /**
     * [now] — секунды Unix: snooze с прошедшим сроком уже не действует. Усыплённые уходят из дерева и «Ждут вас»
     * в раздел «Усыплённые» в конце, ближайшие к возврату первыми (iOS `SessionList.build`, `SnoozeVisibility`).
     */
    fun build(windows: List<Pair<MacFeed.Window, CatalogSnapshot>>, now: Double = System.currentTimeMillis() / 1000.0): List<SessionRow> {
        val rows = mutableListOf<SessionRow>()
        val snoozes = windows.associate { (win, snap) -> win.id to SnoozeVisibility(snap, now) }
        fun placeOf(win: MacFeed.Window, w: CatalogWorkspace): String? =
            listOfNotNull(win.name.takeIf { windows.size > 1 && it.isNotBlank() }, w.name.takeIf { w.root != true && it.isNotBlank() })
                .joinToString(" · ").ifEmpty { null }

        // iOS SessionList.build (#1273): «окно · папка · родитель › сессия», каждая часть — только когда она есть
        val needs = windows.flatMap { (win, snap) ->
            val names = snap.workspaces.flatMap { it.sessions }.associate { it.id.uppercase() to it.name }
            val snooze = snoozes.getValue(win.id)
            snap.workspaces.sortedBy { if (it.root == true) 0 else 1 }.flatMap { w ->
                val place = placeOf(win, w)
                w.sessions.filter { it.needsYou && !snooze.holdsDelivery(it.id) }
                    .map {
                        SessionRow.Item(
                            it, w.name, win.id, 0,
                            parentName = it.parent?.let { p -> names[p.uppercase()] },
                            place = place,
                            snooze = snooze.of(it.id),
                            section = SessionRow.Section.NEEDS_YOU,
                            workspaceId = w.id,
                        )
                    }
            }
        }
        if (needs.isNotEmpty()) { rows += SessionRow.Header("", SessionRow.Kind.NEEDS_YOU); rows += needs }
        val manyWindows = windows.size > 1
        for ((win, snap) in windows) {
            val names = snap.workspaces.flatMap { it.sessions }.associate { it.id.uppercase() to it.name }
            val snooze = snoozes.getValue(win.id)
            fun item(s: CatalogSession, w: CatalogWorkspace, indent: Int) = SessionRow.Item(
                s, w.name, win.id, indent,
                companionOf = s.parent?.let { names[it.uppercase()] },
                snooze = snooze.of(s.id),
                section = SessionRow.Section.WORKSPACE,
                workspaceId = w.id,
            )
            if (manyWindows) rows += SessionRow.Header(win.name, SessionRow.Kind.WINDOW, key = win.id, worst = worst(listOf(snap), now), window = win.id)
            val ordered = snap.workspaces.sortedBy { if (it.root == true) 0 else 1 }
            for (w0 in ordered) {
                val w = w0.copy(sessions = w0.sessions.filter { !snooze.isHidden(it.id) })
                if (w.sessions.isEmpty()) continue
                if (w.root != true) rows += SessionRow.Header(
                    w.name, SessionRow.Kind.WORKSPACE, w.tint?.takeIf { it.isNotBlank() },
                    key = w.id, tintOn = w.tintOn, window = win.id,
                )
                // iOS SessionList.tree: итеративный обход компаньонов любой глубины с защитой от циклов, отступ не больше 1 и проход по остаткам циклов
                val ids = w.sessions.map { it.id.uppercase() }.toSet()
                val children = w.sessions.filter { it.parent != null && it.parent.uppercase() in ids }.groupBy { it.parent!!.uppercase() }
                val listed = mutableSetOf<String>()
                val stack = ArrayDeque<Pair<CatalogSession, Int>>()
                fun emitFrom(root: CatalogSession) {
                    if (root.id.uppercase() in listed) return
                    stack.addLast(root to 0)
                    while (stack.isNotEmpty()) {
                        val (s, depth) = stack.removeLast()
                        val key = s.id.uppercase()
                        if (!listed.add(key)) continue
                        rows += item(s, w, minOf(depth, 1))
                        val kids = children[key] ?: continue
                        for (i in kids.lastIndex downTo 0) stack.addLast(kids[i] to (depth + 1))
                    }
                }
                for (s in w.sessions) if (s.parent == null || s.parent.uppercase() !in ids) emitFrom(s)
                for (s in w.sessions) emitFrom(s)
            }
        }
        val snoozed = windows.flatMap { (win, snap) ->
            val names = snap.workspaces.flatMap { it.sessions }.associate { it.id.uppercase() to it.name }
            val snooze = snoozes.getValue(win.id)
            snap.workspaces.sortedBy { if (it.root == true) 0 else 1 }.flatMap { w ->
                val place = placeOf(win, w)
                w.sessions.mapNotNull { s ->
                    snooze.of(s.id)?.let {
                        SessionRow.Item(
                            s, w.name, win.id, 0,
                            parentName = s.parent?.let { p -> names[p.uppercase()] },
                            place = place,
                            snooze = it,
                            section = SessionRow.Section.SNOOZED,
                            workspaceId = w.id,
                        )
                    }
                }
            }
        }.sortedBy { it.snooze!!.returns }
        if (snoozed.isNotEmpty()) { rows += SessionRow.Header(snoozed.size.toString(), SessionRow.Kind.SNOOZED); rows += snoozed }
        return rows
    }

    /** Худший статус среди всех сессий, для строки хоста (iOS `SessionList.worst`); усыплённая, чьи уведомления мак держит, не в счёт. */
    fun worst(windows: List<CatalogSnapshot>, now: Double = System.currentTimeMillis() / 1000.0): CatalogStatus? =
        windows.flatMap { s -> val v = SnoozeVisibility(s, now); s.workspaces.flatMap { it.sessions }.filter { !v.holdsDelivery(it.id) } }
            .filter { it.isLive }.mapNotNull { it.status }.filter { it.rank < 3 }.minByOrNull { it.rank }

    /**
     * Все ли загруженные снапшоты окон сообщают `statusSince` (iOS `HostSessions.reportsChangeTimes`):
     * null — пока не загрузился ни один снапшот; false — если хотя бы одно окно его не обещает.
     */
    fun reportsChangeTimes(snapshots: List<CatalogSnapshot>): Boolean? =
        if (snapshots.isEmpty()) null else snapshots.all { it.versions?.statusSince == true }

    /** Раздел строки [index]: явный [SessionRow.Item.section], иначе по последнему заголовку (для ручных списков в тестах). */
    fun itemSection(rows: List<SessionRow>, index: Int): SessionRow.Section {
        val item = rows[index] as? SessionRow.Item
        if (item?.section != null) return item.section
        return when ((rows.subList(0, index + 1).lastOrNull { it is SessionRow.Header } as? SessionRow.Header)?.kind) {
            SessionRow.Kind.NEEDS_YOU -> SessionRow.Section.NEEDS_YOU
            SessionRow.Kind.SNOOZED -> SessionRow.Section.SNOOZED
            else -> SessionRow.Section.WORKSPACE
        }
    }

    /** Стабильный уникальный ключ строки для `LazyColumn`: отличает «Ждут вас», корневой и обычный разделы и «Усыплённые». */
    fun rowKey(rows: List<SessionRow>, index: Int, row: SessionRow): String = when (row) {
        is SessionRow.Header -> row.rowKey
        is SessionRow.Item -> {
            val sec = itemSection(rows, index)
            val scope = if (sec == SessionRow.Section.WORKSPACE) ":${row.workspaceId.orEmpty()}" else ""
            "s:$sec:${row.window}$scope:${row.session.id.uppercase()}"
        }
    }

    /** Ключ свёртки для заголовка папки: id папки (если есть), иначе её имя. */
    fun workspaceFoldKey(header: SessionRow.Header): String = header.key ?: header.title

    /** Свёрнута ли папка в наборе [folded] (с учётом прежних свёрток по имени). */
    fun isWorkspaceFolded(header: SessionRow.Header, folded: Set<String>): Boolean =
        (header.key != null && header.key in folded) || (header.title.isNotEmpty() && header.title in folded)

    /** Сколько ждущих сессий без флага уйдёт из «Ждут вас» под фильтром по флагу. */
    fun hiddenFromNeedsYou(rows: List<SessionRow>): Int =
        rows.indices.count { i ->
            val r = rows[i]
            r is SessionRow.Item && itemSection(rows, i) == SessionRow.Section.NEEDS_YOU && r.session.flagged != true
        }

    /**
     * Что показать после поиска, фильтров и свёрнутых окон/папок (iOS `SessionList.narrowed`, `SessionsView.list`):
     * - «Ждут вас» не сужается поиском и фильтром времени; под Flagged сужается только при [flaggedNeedsYou];
     * - в дереве при поиске/времени совпадающий потомок тянет за собой цепочку предков (циклобезопасно);
     * - под Flagged отмеченные компаньоны стоят отдельно как «родитель › компаньон»;
     * - при любом сужении свёртки не действуют, но исходный [folded] не меняется и возвращается после сброса.
     */
    fun visibleRows(
        rows: List<SessionRow>,
        query: String,
        folded: Set<String>,
        cutoff: Double? = null,
        flagged: Boolean = false,
        flaggedNeedsYou: Boolean = false,
    ): List<SessionRow> {
        val searching = query.isNotBlank() || cutoff != null || flagged
        val out = mutableListOf<SessionRow>()
        var pendingWindow: SessionRow.Header? = null
        var windowFolded = false

        var i = 0
        while (i < rows.size) {
            val r = rows[i]
            when {
                r is SessionRow.Header && r.kind == SessionRow.Kind.NEEDS_YOU -> {
                    i++
                    val kept = mutableListOf<SessionRow.Item>()
                    while (i < rows.size && rows[i] is SessionRow.Item && itemSection(rows, i) == SessionRow.Section.NEEDS_YOU) {
                        val item = rows[i] as SessionRow.Item
                        if (!flagged || !flaggedNeedsYou || item.session.flagged == true) kept += item
                        i++
                    }
                    if (kept.isNotEmpty()) { out += r; out += kept }
                }
                r is SessionRow.Header && r.kind == SessionRow.Kind.WINDOW -> {
                    windowFolded = !searching && r.key != null && windowFold(r.key) in folded
                    if (windowFolded) { out += r; pendingWindow = null } else pendingWindow = r
                    i++
                }
                r is SessionRow.Header && r.kind == SessionRow.Kind.SNOOZED -> {
                    pendingWindow = null
                    windowFolded = false
                    i++
                    val block = mutableListOf<SessionRow.Item>()
                    while (i < rows.size && rows[i] is SessionRow.Item && itemSection(rows, i) == SessionRow.Section.SNOOZED) {
                        block += rows[i] as SessionRow.Item
                        i++
                    }
                    if (!searching) {
                        out += r
                        if (SNOOZED_OPEN in folded) out += block
                    } else {
                        val kept = block.filter { (!flagged || it.session.flagged == true) && it.matches(query) && (cutoff == null || it.busyOrChanged(cutoff)) }
                        if (kept.isNotEmpty()) { out += r.copy(title = kept.size.toString()); out += kept }
                    }
                }
                r is SessionRow.Header && r.kind == SessionRow.Kind.WORKSPACE -> {
                    i++
                    val block = mutableListOf<SessionRow.Item>()
                    while (i < rows.size && rows[i] is SessionRow.Item && itemSection(rows, i) == SessionRow.Section.WORKSPACE) {
                        block += rows[i] as SessionRow.Item
                        i++
                    }
                    if (windowFolded) continue
                    if (!searching && isWorkspaceFolded(r, folded)) {
                        pendingWindow?.let { out += it }; pendingWindow = null
                        out += r
                        continue
                    }
                    val kept = filterWorkspaceBlock(block, query, cutoff, flagged)
                    if (kept.isNotEmpty()) {
                        pendingWindow?.let { out += it }; pendingWindow = null
                        out += r
                        out += kept
                    }
                }
                r is SessionRow.Item && itemSection(rows, i) == SessionRow.Section.WORKSPACE -> {
                    // корневые сессии без заголовка папки
                    val block = mutableListOf<SessionRow.Item>()
                    val firstWindow = r.window
                    while (i < rows.size && rows[i] is SessionRow.Item && itemSection(rows, i) == SessionRow.Section.WORKSPACE && (rows[i] as SessionRow.Item).window == firstWindow) {
                        block += rows[i] as SessionRow.Item
                        i++
                    }
                    if (windowFolded) continue
                    val kept = filterWorkspaceBlock(block, query, cutoff, flagged)
                    if (kept.isNotEmpty()) {
                        pendingWindow?.let { out += it }; pendingWindow = null
                        out += kept
                    }
                }
                else -> i++
            }
        }
        return out
    }

    private fun filterWorkspaceBlock(block: List<SessionRow.Item>, query: String, cutoff: Double?, flagged: Boolean): List<SessionRow.Item> {
        val searching = query.isNotBlank() || cutoff != null || flagged
        if (!searching) return block
        if (flagged) {
            return block.mapNotNull { r ->
                val standalone = r.copy(indent = 0, parentName = r.companionOf)
                standalone.takeIf { it.session.flagged == true && it.matches(query) && (cutoff == null || it.busyOrChanged(cutoff)) }
            }
        }
        val byId = block.associateBy { it.session.id.uppercase() }
        val keptIds = mutableSetOf<String>()
        for (r in block) {
            if (!r.matches(query) || (cutoff != null && !r.busyOrChanged(cutoff))) continue
            var cur: SessionRow.Item? = r
            while (cur != null && keptIds.add(cur.session.id.uppercase())) {
                cur = cur.session.parent?.uppercase()?.let { byId[it] }
            }
        }
        return block.filter { it.session.id.uppercase() in keptIds }
    }
}
