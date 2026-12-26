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
 * Протокол каталога мака в режиме «все окна» (docs/protocol/01 §2.5): один стрим, окна по одному,
 * кадры окна обёрнуты в `catalog.window`. Без сети: строка на вход, строки на отправку на выход.
 */
class MacFeed {
    data class Window(val id: String, val name: String)

    data class Result(
        val send: List<String> = emptyList(),
        val changed: Boolean = false,
        /** Стрим надо открыть заново (через backoff). */
        val restart: Boolean = false,
        /** Хост отказал насовсем (например, выключены Live sessions). */
        val hostRefused: UiText? = null,
        /** Окно получило свежий полный снапшот (iOS `MacFeed.Events.catalog(..., whole: true)`). */
        val wholeWindow: String? = null,
        /** Окна, ушедшие из списка `catalog.windows` (iOS `MacFeed.Events.removed`). */
        val removedWindows: Set<String> = emptySet(),
    )

    var windows: List<Window> = emptyList()
        private set
    var listed: Boolean = false
        private set
    private val cursors = mutableMapOf<String, CatalogCursor>()
    private val lastSnapshots = mutableMapOf<String, CatalogSnapshot>()
    private val freshWindows = mutableSetOf<String>()
    private val finalRefusals = mutableSetOf<String>()
    private val unanswered = mutableMapOf<String, Int>()
    private val rereads = mutableMapOf<String, Int>()
    val refusals = mutableMapOf<String, UiText>()
    private val queue = ArrayDeque<String>()
    private var asking: String? = null

    fun snapshot(window: String): CatalogSnapshot? = cursors[window]?.snapshot

    /** Последний известный снимок окна (сохраняется на время [refresh], чтобы список не мигал). */
    fun displaySnapshot(window: String): CatalogSnapshot? = cursors[window]?.snapshot ?: lastSnapshots[window]

    fun isWindowFresh(window: String): Boolean = window.uppercase() in freshWindows

    val freshWindowIds: Set<String> get() = freshWindows.toSet()

    fun isWindowFinalRefusal(window: String): Boolean = window.uppercase() in finalRefusals

    /** Повторно запросить полный снапшот окна [window] (iOS `MacFeed.refresh`). */
    fun refresh(window: String): String? {
        val id = window.uppercase()
        if (!listed || windows.none { it.id == id } || id in finalRefusals) return null
        queue.remove(id)
        refusals.remove(id)
        return ask(id)
    }

    /** Версии из hello потока: что умеет мак. */
    var versions: CatalogVersions? = null
        private set

    fun hello(): String = buildJsonObject {
        putJsonObject("hello") { put("activity", true); put("version", CatalogCursor.CODEC_VERSION); put("windows", true) }
        put("kind", "hello")
    }.toString()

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
        val previousIds = windows.map { it.id }.toSet()
        windows = list.map { Window(it.id.uppercase(), it.name) }
        listed = true
        val ids = windows.map { it.id }.toSet()
        val removed = previousIds - ids
        for (gone in (cursors.keys + lastSnapshots.keys).filter { it !in ids }) {
            cursors.remove(gone); lastSnapshots.remove(gone); freshWindows.remove(gone); finalRefusals.remove(gone); unanswered.remove(gone); rereads.remove(gone)
        }
        refusals.keys.retainAll(ids)
        finalRefusals.retainAll(ids)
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
            if (kind != "hello" && kind != "refused") return Result() // хвост прошлой подписки
            unanswered[window] = waiting - 1
            if (waiting - 1 > 0) return Result()
        }
        if (kind == "refused") {
            refusals[window] = inner.str("reason")?.let(UiText::raw) ?: UiText.of(R.string.window_unavailable)
            if (inner["final"]?.toString() == "true") finalRefusals += window else finalRefusals -= window
            cursors.remove(window)
            freshWindows.remove(window)
            return Result(send = advance(window), changed = true)
        }
        val cursor = cursors[window] ?: return Result()
        return when (cursor.handle(inner)) {
            CatalogCursor.Outcome.NONE -> Result()
            CatalogCursor.Outcome.SNAPSHOT -> {
                cursor.snapshot?.let { lastSnapshots[window] = it }
                freshWindows += window
                refusals.remove(window)
                finalRefusals.remove(window)
                rereads.remove(window)
                Result(send = advance(window), changed = true, wholeWindow = window)
            }
            CatalogCursor.Outcome.CHANGED -> {
                cursor.snapshot?.let { lastSnapshots[window] = it }
                rereads.remove(window)
                Result(send = advance(window), changed = true)
            }
            CatalogCursor.Outcome.RESUBSCRIBE -> {
                val n = (rereads[window] ?: 0) + 1
                rereads[window] = n
                lastSnapshots.remove(window)
                if (n > 2) {
                    refusals[window] = UiText.of(R.string.window_unreadable)
                    finalRefusals += window
                    cursors.remove(window)
                    freshWindows.remove(window)
                    Result(send = advance(window), changed = true)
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
        cursors[window] = CatalogCursor()
        freshWindows.remove(window)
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
