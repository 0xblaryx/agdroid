package dev.agdroid.core

import dev.agdroid.R
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * Протокол каталога мака в режиме «все окна» (docs/protocol/01 §2.5, iOS `MacFeed.swift`): один стрим, окна по одному,
 * кадры окна обёрнуты в `catalog.window`. Без сети: строка на вход, строки на отправку на выход.
 */
class MacFeed {
    data class Window(val id: String, val name: String)

    data class Result(
        val send: List<String> = emptyList(),
        val changed: Boolean = false,
        /** Окна, для которых только что пришёл целый снапшот (не дельта). */
        val wholeWindows: Set<String> = emptySet(),
        /** Окна, ушедшие из очередного `catalog.windows`. */
        val removedWindows: Set<String> = emptySet(),
        /** Окна, по которым мак только что прислал отказ. */
        val refusedWindows: Set<String> = emptySet(),
        /** Стрим надо открыть заново (через backoff). */
        val restart: Boolean = false,
        /** Хост отказал насовсем (например, выключены Live sessions). */
        val hostRefused: UiText? = null,
    )

    var windows: List<Window> = emptyList()
        private set
    /** Получен ли от этого потока список окон `catalog.windows` (iOS `MacFeed.listed`). */
    var listed: Boolean = false
        private set
    private val cursors = mutableMapOf<String, CatalogCursor>()
    /** Последний снапшот окна, пока поверх него едет повторный запрос (`refresh`), чтобы экран не моргал. */
    private val staleSnapshots = mutableMapOf<String, CatalogSnapshot>()
    private val unanswered = mutableMapOf<String, Int>()
    private val rereads = mutableMapOf<String, Int>()
    val refusals = mutableMapOf<String, UiText>()
    private val queue = ArrayDeque<String>()
    private var asking: String? = null

    fun snapshot(window: String): CatalogSnapshot? = cursors[window.uppercase()]?.snapshot

    /** Снапшот для показа в списке: свежий из курсора или предыдущий, пока идёт `refresh`. */
    fun displaySnapshot(window: String): CatalogSnapshot? {
        val id = window.uppercase()
        return cursors[id]?.snapshot ?: staleSnapshots[id]
    }

    /** Принадлежит ли снапшот окна последнему запросу открытого потока (iOS `MacFeed.Catalog.fresh`). */
    fun isFresh(window: String): Boolean {
        val id = window.uppercase()
        return cursors[id]?.snapshot != null && id !in refusals
    }

    /** Версии из hello потока: что умеет мак. */
    var versions: CatalogVersions? = null
        private set

    fun hello(): String = buildJsonObject {
        putJsonObject("hello") { put("activity", true); put("version", CatalogCursor.CODEC_VERSION); put("windows", true) }
        put("kind", "hello")
    }.toString()

    /** Запросить свежий целый снапшот окна сразу, даже пока поток уже `Live` (iOS `MacFeed.refresh`). */
    fun refresh(window: String): List<String> {
        val id = window.uppercase()
        if (!listed || windows.none { it.id == id }) return emptyList()
        queue.remove(id)
        refusals.remove(id)
        return listOf(ask(id))
    }

    fun onLine(line: String): Result {
        val frame = runCatching { catalogJson.parseToJsonElement(line).jsonObject }.getOrNull() ?: return Result(restart = true)
        return when (frame.str("kind")) {
            "hello" -> {
                val versions = (frame["hello"] as? JsonObject)?.get("versions")
                    ?.let { runCatching { catalogJson.decodeFromJsonElement<CatalogVersions>(it) }.getOrNull() }
                this.versions = versions
                if (versions != null && versions.catalog < 1) Result(hostRefused = UiText.of(R.string.mac_unknown_format)) else Result()
            }
            "ping" -> Result(send = listOf("""{"kind":"ack"}"""))
            "refused" -> {
                val reason = frame.str("reason")?.let(UiText::raw) ?: UiText.of(R.string.mac_refused)
                if (frame["final"]?.toString() == "true") Result(hostRefused = reason) else Result(restart = true)
            }
            "catalog.windows" -> onWindows(frame)
            "catalog.window" -> onWindowFrame(frame)
            else -> Result()
        }
    }

    private fun onWindows(frame: JsonObject): Result {
        val list = runCatching {
            catalogJson.decodeFromJsonElement<List<CatalogWindowEntry>>(frame["windows"]!!)
        }.getOrNull() ?: return Result(restart = true)
        val previous = windows.map { it.id }.toSet()
        windows = list.map { Window(it.id.uppercase(), it.name) }
        listed = true
        val ids = windows.map { it.id }.toSet()
        val removed = previous - ids
        for (gone in cursors.keys.filter { it !in ids }) { cursors.remove(gone); unanswered.remove(gone); rereads.remove(gone) }
        staleSnapshots.keys.retainAll(ids)
        refusals.keys.retainAll(ids)
        queue.retainAll { it in ids }
        if (asking != null && asking !in ids) asking = null
        for (id in windows.map { it.id }) if (id !in cursors && id != asking && id !in queue && id !in refusals) queue.addLast(id)
        val send = askNext()
        return Result(send = send, changed = true, removedWindows = removed)
    }

    private fun onWindowFrame(frame: JsonObject): Result {
        val window = frame.str("window")?.uppercase() ?: return Result()
        if (windows.none { it.id == window }) return Result()
        val inner = frame["frame"] as? JsonObject ?: return Result()
        val kind = inner.str("kind")
        if (kind == "ping") return Result(send = listOf(wrap(window, """{"kind":"ack"}""")))
        val waiting = unanswered[window] ?: 0
        if (waiting > 0) {
            // ответ на запрос окна — его hello или отказ вместо него (iOS MacFeed.swift:127-135)
            if (kind != "hello" && kind != "refused") return Result()
            unanswered[window] = waiting - 1
            if (waiting - 1 > 0) return Result()
        }
        if (kind == "refused") {
            refusals[window] = inner.str("reason")?.let(UiText::raw) ?: UiText.of(R.string.window_unavailable)
            cursors.remove(window)
            staleSnapshots.remove(window)
            return Result(send = advance(window), changed = true, refusedWindows = setOf(window))
        }
        val cursor = cursors[window] ?: return Result()
        return when (cursor.handle(inner)) {
            CatalogCursor.Outcome.NONE -> Result()
            CatalogCursor.Outcome.SNAPSHOT -> {
                rereads.remove(window)
                refusals.remove(window)
                staleSnapshots.remove(window)
                Result(send = advance(window), changed = true, wholeWindows = setOf(window))
            }
            CatalogCursor.Outcome.CHANGED -> {
                rereads.remove(window)
                Result(changed = true)
            }
            CatalogCursor.Outcome.RESUBSCRIBE -> {
                val n = (rereads[window] ?: 0) + 1
                rereads[window] = n
                if (n > 2) {
                    refusals[window] = UiText.of(R.string.window_unreadable)
                    cursors.remove(window)
                    staleSnapshots.remove(window)
                    Result(send = advance(window), changed = true, refusedWindows = setOf(window))
                } else Result(send = listOf(ask(window)), changed = true)
            }
        }
    }

    private fun advance(window: String): List<String> {
        if (asking != window) return emptyList()
        asking = null
        return askNext()
    }

    private fun askNext(): List<String> {
        if (asking != null) return emptyList()
        val next = queue.removeFirstOrNull() ?: return emptyList()
        asking = next
        return listOf(ask(next))
    }

    private fun ask(window: String): String {
        cursors[window]?.snapshot?.let { staleSnapshots[window] = it }
        cursors[window] = CatalogCursor()
        unanswered[window] = (unanswered[window] ?: 0) + 1
        return wrap(window, """{"hello":{"activity":true,"pageRows":true,"panel":true,"version":${CatalogCursor.CODEC_VERSION}},"kind":"hello"}""")
    }

    private fun wrap(window: String, inner: String) =
        buildJsonObject {
            put("frame", catalogJson.decodeFromString<JsonObject>(inner))
            put("kind", "catalog.window")
            put("window", window)
        }.toString()
}
