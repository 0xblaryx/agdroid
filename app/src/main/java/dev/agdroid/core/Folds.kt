package dev.agdroid.core

/**
 * Лёгкое состояние папок окна для свёрток на момент целого снимка (`snapshot`/`snapshot.commit`, без сессий и панелей):
 * [presentIds] — верхний регистр UUID папок этого снимка;
 * [legacyTitles] — названия не-root папок (`wsIdUpper -> name`) для переноса старых свёрток по имени.
 */
data class WindowFoldState(
    val generation: Long,
    val presentIds: Set<String>,
    val legacyTitles: Map<String, String> = emptyMap(),
) {
    companion object {
        fun fromSnapshot(generation: Long, workspaces: List<CatalogWorkspace>): WindowFoldState {
            val ids = LinkedHashSet<String>(workspaces.size)
            val titles = LinkedHashMap<String, String>(workspaces.size)
            for (w in workspaces) {
                val id = w.id.uppercase()
                ids += id
                if (w.root != true && w.name.isNotEmpty()) titles[id] = w.name
            }
            return WindowFoldState(generation, ids, titles)
        }
    }
}

/**
 * Ключи свёрнутых разделов списка сессий (iOS `HostSessions.toggleFold`, `prune`).
 * Папки различаются по `(window, workspaceId)`, а не по имени — одинаковые названия не сталкиваются и
 * переименование папки не сбрасывает её состояние. Старые записи по имени папки (до перехода на UUID)
 * применяются к каждому окну ровно один раз (отмечается `\u0000legacy-done:<WIN>`) при его первом целом снимке,
 * поэтому последующий пропуск папки в целом снимке этого окна не свёртывает её обратно через сырое имя,
 * пока остальные окна ещё загружаются; разворачивание папки до миграции запоминается отдельно (`\u0000ws-open:...`).
 */
object FoldKeys {
    /** Ключ в наборе свёрток: раздел «Усыплённые» раскрыт (только в памяти, не сохраняется). */
    const val SNOOZED_OPEN = "\u0000snoozed-open"
    private const val WINDOW_PREFIX = "\u0000window:"
    private const val WORKSPACE_PREFIX = "\u0000ws:"
    private const val WORKSPACE_OPEN_PREFIX = "\u0000ws-open:"
    private const val LEGACY_DONE_PREFIX = "\u0000legacy-done:"
    private const val SERVER_WINDOW = "server"

    fun window(windowId: String): String = "$WINDOW_PREFIX${windowId.uppercase()}"

    fun workspace(windowId: String?, workspaceId: String): String =
        "$WORKSPACE_PREFIX${windowId?.uppercase() ?: SERVER_WINDOW}:${workspaceId.uppercase()}"

    internal fun workspaceOpen(windowId: String?, workspaceId: String): String =
        "$WORKSPACE_OPEN_PREFIX${windowId?.uppercase() ?: SERVER_WINDOW}:${workspaceId.uppercase()}"

    internal fun legacyDone(windowId: String): String = "$LEGACY_DONE_PREFIX${windowId.uppercase()}"

    /** Ключ заголовка в наборе свёрток; у заголовка папки без id (в синтетических тестах) — имя. */
    fun forHeader(header: SessionRow.Header): String? = when (header.kind) {
        SessionRow.Kind.SNOOZED -> SNOOZED_OPEN
        SessionRow.Kind.WINDOW -> header.key?.let(::window)
        SessionRow.Kind.WORKSPACE -> header.key?.let { workspace(header.window, it) } ?: header.title
        SessionRow.Kind.NEEDS_YOU -> null
    }

    /** Запись из прежней версии, где папки хранились просто по названию (без префикса `\u0000`). */
    fun isLegacyWorkspaceKey(key: String): Boolean = key.isNotEmpty() && key[0] != '\u0000'

    /**
     * Свёрнут ли заголовок с учётом ещё не перенесённых старых записей по имени, их исключений и регистра id окна.
     * Для окна, которое уже применило старые записи (`\u0000legacy-done:<WIN>`), сырой fallback по имени не действует.
     */
    fun isFolded(header: SessionRow.Header, folded: Set<String>): Boolean {
        val key = forHeader(header) ?: return false
        return when (header.kind) {
            SessionRow.Kind.SNOOZED -> key !in folded
            SessionRow.Kind.WINDOW -> key in folded || (header.key != null && "$WINDOW_PREFIX${header.key}" in folded)
            SessionRow.Kind.WORKSPACE -> {
                if (key in folded) true
                else header.key != null &&
                    header.title in folded &&
                    (header.window == null || legacyDone(header.window) !in folded) &&
                    workspaceOpen(header.window, header.key) !in folded
            }
            SessionRow.Kind.NEEDS_YOU -> false
        }
    }

    /**
     * Переключает свёртку заголовка. Пока в [folded] ещё есть неперенесённые старые записи по имени
     * и окно ещё не прошло миграцию, разворачивание запоминает папку в `\u0000ws-open:...`, чтобы её не
     * свернуло обратно и не раскрыло остальные совпадения.
     */
    fun toggle(header: SessionRow.Header, folded: Set<String>): Set<String> {
        val key = forHeader(header) ?: return folded
        return when (header.kind) {
            SessionRow.Kind.SNOOZED -> if (key in folded) folded - key else folded + key
            SessionRow.Kind.WINDOW -> {
                val raw = header.key?.let { "$WINDOW_PREFIX$it" }
                if (isFolded(header, folded)) folded - key - listOfNotNull(raw).toSet() else folded + key
            }
            SessionRow.Kind.WORKSPACE -> {
                val openKey = header.key?.let { workspaceOpen(header.window, it) }
                val windowStillLegacy = header.key != null &&
                    folded.any(::isLegacyWorkspaceKey) &&
                    (header.window == null || legacyDone(header.window) !in folded)
                if (isFolded(header, folded)) {
                    if (windowStillLegacy) folded - key + openKey!!
                    else folded - key - listOfNotNull(openKey).toSet()
                } else {
                    folded + key - listOfNotNull(openKey).toSet()
                }
            }
            SessionRow.Kind.NEEDS_YOU -> folded
        }
    }

    /** Разбирает ключ папки на `(windowId, workspaceId)`; для остальных ключей возвращает null. */
    fun parseWorkspace(key: String): Pair<String, String>? = parseScoped(key, WORKSPACE_PREFIX)

    private fun parseWorkspaceOpen(key: String): Pair<String, String>? = parseScoped(key, WORKSPACE_OPEN_PREFIX)

    private fun parseLegacyDone(key: String): String? =
        if (key.startsWith(LEGACY_DONE_PREFIX) && key.length > LEGACY_DONE_PREFIX.length) {
            key.substring(LEGACY_DONE_PREFIX.length)
        } else null

    private fun parseScoped(key: String, prefix: String): Pair<String, String>? {
        if (!key.startsWith(prefix)) return null
        val rest = key.substring(prefix.length)
        val sep = rest.indexOf(':')
        if (sep <= 0 || sep == rest.lastIndex) return null
        return rest.substring(0, sep) to rest.substring(sep + 1)
    }

    /**
     * Обновляет свёртки по целым снимкам окон ([foldWindows]):
     * 1) для старых записей по имени папки материализует совпавшие UUID ровно один раз на окно (помечая его
     *    `\u0000legacy-done:<WIN>`), чтобы повторный снимок этого окна после пропуска папки не свёртывал её снова;
     *    старые записи, исключения и маркеры удаляются только при [retireLegacy] == true;
     * 2) при [prune] == true убирает UUID-свёртки папок, отсутствующих в [WindowFoldState.presentIds]
     *    своего окна (окна вне [foldWindows] не трогаются).
     */
    fun reconcile(
        folded: Set<String>,
        foldWindows: Map<String, WindowFoldState>,
        prune: Boolean = true,
        retireLegacy: Boolean = true,
    ): Set<String> {
        if (folded.isEmpty()) return folded
        if (foldWindows.isEmpty() && !retireLegacy) return folded
        val normalized = foldWindows.entries.associate { (winId, st) -> winId.uppercase() to st }
        val openOverrides = folded.mapNotNull(::parseWorkspaceOpen).toSet()
        val alreadyDone = folded.mapNotNull(::parseLegacyDone).toSet()
        val hasLegacy = folded.any(::isLegacyWorkspaceKey)
        val out = LinkedHashSet<String>()
        for (key in folded) {
            when {
                key.startsWith(WINDOW_PREFIX) -> out += window(key.substring(WINDOW_PREFIX.length))
                key.startsWith(WORKSPACE_OPEN_PREFIX) -> if (!retireLegacy) out += key
                key.startsWith(LEGACY_DONE_PREFIX) -> if (!retireLegacy && hasLegacy) out += key
                isLegacyWorkspaceKey(key) -> {
                    for ((winId, st) in normalized) {
                        if (winId in alreadyDone) continue
                        for ((wsId, name) in st.legacyTitles) {
                            if (name == key && (winId to wsId) !in openOverrides) {
                                out += workspace(winId, wsId)
                            }
                        }
                    }
                    if (!retireLegacy) out += key
                }
                else -> {
                    val parsed = parseWorkspace(key)
                    if (parsed == null || !prune) {
                        out += key
                    } else {
                        val (winId, wsId) = parsed
                        val st = normalized[winId]
                        if (st == null || wsId in st.presentIds) out += key
                    }
                }
            }
        }
        if (!retireLegacy && hasLegacy) {
            for (winId in normalized.keys) out += legacyDone(winId)
        }
        return out
    }

    fun pruneWorkspaces(
        folded: Set<String>,
        windows: List<Pair<MacFeed.Window, CatalogSnapshot>>,
        authoritative: Boolean = true,
    ): Set<String> {
        if (!authoritative || windows.isEmpty() || folded.isEmpty()) return folded
        val foldWindows = windows.associate { (win, snap) -> win.id to WindowFoldState.fromSnapshot(1L, snap.workspaces) }
        return reconcile(folded = folded, foldWindows = foldWindows, prune = true, retireLegacy = true)
    }
}
