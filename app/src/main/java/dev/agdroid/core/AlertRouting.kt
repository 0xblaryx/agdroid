package dev.agdroid.core

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Opaque `ask.id` из `CatalogQuestion.ask`, даже если карточка неполная. */
fun CatalogQuestion.askId(): String? = (ask["id"] as? JsonPrimitive)?.contentOrNull

/**
 * Событие нажатия на уведомление (iOS `PushAlert.swift:7-59`, `HostSessions.swift:561-605`).
 * [eventId] уникален на каждое нажатие, чтобы повторное нажатие на ту же сессию всегда маршрутизировалось заново.
 */
data class NotificationRoute(
    val hostKey: String,
    val sessionId: String,
    val window: String? = null,
    val pane: String? = null,
    val questionId: String? = null,
    val eventId: Long = 0L,
) {
    sealed interface Target {
        data class Question(val row: SessionRow.Item) : Target
        data class Session(val row: SessionRow.Item, val pane: String?) : Target
        /** [missing] — сессии вообще нет в свежем каталоге (для показа уведомления «нет в списке» при blocked-алерте). */
        data class List(val missing: Boolean = false) : Target
    }

    /** Куда ведёт нажатие по свежей строке каталога (iOS `PushAlert.target(_:)`). */
    fun target(row: SessionRow.Item?): Target {
        if (row == null) return Target.List(missing = true)
        if (!row.session.isLive) return Target.List(missing = false)
        val held = row.session.question
        if (held != null) {
            return if (questionId == null || questionId == held.askId()) Target.Question(row)
            else Target.List(missing = false)
        }
        return if (questionId == null) Target.Session(row, pane ?: row.session.attachPane()?.identity)
        else Target.List(missing = false)
    }
}

/** Итог свежего поиска сессии в каталоге (iOS `CatalogLookup`). */
sealed interface CatalogLookup {
    data class Found(val row: SessionRow.Item) : CatalogLookup
    data object Missing : CatalogLookup
    data object Unknown : CatalogLookup
}

/** Собрать актуальную строку сессии и её snooze из свежего снапшота окна. */
fun lookupSessionRow(
    window: String,
    snapshot: CatalogSnapshot,
    sessionId: String,
    now: Double = System.currentTimeMillis() / 1000.0,
): SessionRow.Item? {
    val snooze = SnoozeVisibility(snapshot, now)
    val names = snapshot.workspaces.flatMap { it.sessions }.associate { it.id.uppercase() to it.name }
    for (ws in snapshot.workspaces) {
        val s = ws.sessions.firstOrNull { it.id.equals(sessionId, ignoreCase = true) } ?: continue
        return SessionRow.Item(
            session = s,
            workspace = ws.name,
            window = window,
            indent = 0,
            companionOf = s.parent?.let { names[it.uppercase()] },
            snooze = snooze.of(s.id),
        )
    }
    return null
}
