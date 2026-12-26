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
 * кадры окна обёрнуты в `catalog.window`. По каждому окну отдельно хранит последний кэшированный снапшот, свежесть
 * текущего потока и отказ; старые `hello`/`refused` отсекаются по счётчику ожидаемых ответов и поколению стрима.
 */
class MacFeed {
    data class Window(val id: String, val name: String)

    data class Refusal(val reason: UiText, val final: Boolean)

    data class WindowCatalog(
        val window: Window,
        /** Последний известный снапшот окна (кэшированный, пока [fresh] == false). */
        val snapshot: CatalogSnapshot? = null,
        /** Истина только когда [snapshot] пришёл в текущем поколении стрима по последнему запросу окна. */
        val fresh: Boolean = false,
        /** Причина, по которой мак не отдаёт окно (или телефон не смог его прочитать). */
        val refusal: Refusal? = null,
        /** Монотонный номер свежего целого снапшота окна: меняется при каждом переподключении/переподписке, даже если epoch тот же. */
        val admissionId: Long = 0L,
        /** Монотонный счётчик всех свежих обновлений окна (целый снапшот и каждая дельта). */
        val changeSeq: Long = 0L,
    ) {
        val pending: Boolean get() = !fresh && refusal == null
    }

    /** Повтор нефинального отказа окна, привязанный к окну, поколению стрима и монотонному токену отказа (iOS `retryClosed`). */
    data class WindowRetry(val window: String, val generation: Int, val attempt: Int, val token: Long)

    data class Result(
        val send: List<String> = emptyList(),
        val changed: Boolean = false,
        /** Стрим надо открыть заново (через backoff). */
        val restart: Boolean = false,
        /** Хост отказал насовсем (например, выключены Live sessions). */
        val hostRefused: UiText? = null,
        /** Окна, которых нет в новом `catalog.windows` (авторитативное удаление). */
        val removedWindows: Set<String> = emptySet(),
        /** Окно, для которого только что пришёл свежий снапшот или дельта. */
        val updatedWindow: String? = null,
        /** Истина, если для [updatedWindow] пришёл целый снапшот, а не дельта. */
        val wholeSnapshot: Boolean = false,
        /** Запрос повтора нефинального отказа окна через backoff. */
        val retryWindow: WindowRetry? = null,
    )

    private class Entry(
        var snapshot: CatalogSnapshot? = null,
        var fresh: Boolean = false,
        var refusal: Refusal? = null,
        var admissionId: Long = 0L,
        var changeSeq: Long = 0L,
    )

    /** Текущее поколение стрима: растёт при каждом [resetStream], отсекает запоздалые повторы прошлого стрима. */
    var generation: Int = 0
        private set

    /** Истина после получения `catalog.windows` в текущем поколении стрима (включая пустой список `[]`). */
    var listed: Boolean = false
        private set

    /** Последний список окон мака в порядке окон мака; сохраняется на время переподключения. */
    var windows: List<Window> = emptyList()
        private set

    private val entries = mutableMapOf<String, Entry>()
    private val cursors = mutableMapOf<String, CatalogCursor>()
    private val unanswered = mutableMapOf<String, Int>()
    private val rereads = mutableMapOf<String, Int>()
    private val closedRetries = mutableMapOf<String, Int>()
    private val pendingRetryToken = mutableMapOf<String, Long>()
    private var nextRetryToken: Long = 0L
    private var nextAdmissionId: Long = 0L
    private var nextChangeSeq: Long = 0L
    private val windowAskSeq = mutableMapOf<String, Long>()
    private var nextAskSeq: Long = 0L
    private val refusedInGeneration = mutableSetOf<String>()
    private val queue = ArrayDeque<String>()
    private var asking: String? = null

    /** Состояние всех перечисленных окон в порядке окон мака. */
    val catalogs: List<WindowCatalog>
        get() = windows.map { w ->
            val e = entries[w.id]
            WindowCatalog(w, e?.snapshot, e?.fresh == true, e?.refusal, e?.admissionId ?: 0L, e?.changeSeq ?: 0L)
        }

    /** Текущий монотонный номер подписки окна (для отсечения устаревших кадров в очереди записи). */
    fun askSeq(window: String): Long = windowAskSeq[window.uppercase()] ?: 0L

    val listedWindowIds: List<String> get() = windows.map { it.id }

    val pendingWindows: Set<String>
        get() = catalogs.filter { it.pending }.map { it.window.id }.toSet()

    val refusals: Map<String, UiText>
        get() = windows.mapNotNull { w -> entries[w.id]?.refusal?.let { w.id to it.reason } }.toMap()

    /** Свежий снапшот окна; null, если окно ещё не загрузилось, переподключается или в отказе. */
    fun snapshot(window: String): CatalogSnapshot? = entries[window.uppercase()]?.takeIf { it.fresh }?.snapshot

    /** Последний кэшированный снапшот окна для приглушённого показа во время переподключения. */
    fun cachedSnapshot(window: String): CatalogSnapshot? = entries[window.uppercase()]?.snapshot

    fun isFresh(window: String): Boolean = entries[window.uppercase()]?.fresh == true

    /** Версии из hello потока: что умеет мак. */
    var versions: CatalogVersions? = null
        private set

    fun hello(): String = buildJsonObject {
        putJsonObject("hello") { put("activity", true); put("version", CatalogCursor.CODEC_VERSION); put("windows", true) }
        put("kind", "hello")
    }.toString()

    /**
     * Сброс транспортного стрима (iOS `MacFeed.close()`): сбрасывает курсоры, очередь и незавершённые запросы,
     * оставляя список окон и кэшированные снапшоты помеченными устаревшими (`fresh = false`).
     */
    fun resetStream() {
        generation++
        cursors.clear()
        unanswered.clear()
        rereads.clear()
        closedRetries.clear()
        pendingRetryToken.clear()
        windowAskSeq.clear()
        refusedInGeneration.clear()
        queue.clear()
        asking = null
        listed = false
        for (e in entries.values) e.fresh = false
    }

    /** Запрашивает заново целый снапшот окна [window] в текущем стриме (iOS `MacFeed.refresh`). */
    fun refresh(window: String): Result {
        val id = window.uppercase()
        if (!listed || windows.none { it.id == id }) return Result()
        queue.remove(id)
        refusedInGeneration.remove(id)
        closedRetries.remove(id)
        pendingRetryToken.remove(id)
        return Result(send = listOf(ask(id)), changed = true)
    }

    /**
     * Выполняет запланированный повтор нефинального отказа окна только пока окно, поколение стрима и монотонный
     * токен отказа всё ещё актуальны; при допуске токен расходуется, чтобы повтор не сработал дважды или для
     * повторно добавленного окна с тем же UUID (iOS `MacFeed.retryClosed`).
     */
    fun retryWindow(retry: WindowRetry): Result {
        val id = retry.window.uppercase()
        if (retry.generation != generation || !listed) return Result()
        if (windows.none { it.id == id }) return Result()
        if (pendingRetryToken[id] != retry.token) return Result()
        pendingRetryToken.remove(id)
        refusedInGeneration.remove(id)
        queue.remove(id)
        queue.addLast(id)
        return Result(send = askNext())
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
                if (frame.bool("final") == true) Result(hostRefused = reason) else Result(restart = true)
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
        for (gone in (entries.keys + cursors.keys + unanswered.keys + rereads.keys + closedRetries.keys + pendingRetryToken.keys + windowAskSeq.keys + refusedInGeneration).filter { it !in ids }) {
            entries.remove(gone)
            cursors.remove(gone)
            unanswered.remove(gone)
            rereads.remove(gone)
            closedRetries.remove(gone)
            pendingRetryToken.remove(gone)
            windowAskSeq.remove(gone)
            refusedInGeneration.remove(gone)
        }
        queue.retainAll { it in ids }
        if (asking != null && asking !in ids) asking = null
        for (id in windows.map { it.id }) {
            if (id !in cursors && id != asking && id !in queue && id !in refusedInGeneration) {
                queue.addLast(id)
            }
        }
        val send = askNext()
        return Result(send = send, changed = true, removedWindows = removed)
    }

    private fun onWindowFrame(frame: JsonObject): Result {
        val window = frame.str("window")?.uppercase() ?: return Result()
        if (!listed || windows.none { it.id == window }) return Result()
        val inner = frame["frame"] as? JsonObject ?: return Result()
        val kind = inner.str("kind")
        // на ping отвечаем даже для окна в отказе: мак держит подписку и закроет весь стрим без ack
        if (kind == "ping") return Result(send = listOf(wrap(window, """{"kind":"ack"}""")))
        val waiting = unanswered[window] ?: 0
        if (waiting > 0) {
            // запрос окна закрывается своим hello или отказом вместо него; хвост прошлой подписки отбрасываем
            if (kind != "hello" && kind != "refused") return Result()
            unanswered[window] = waiting - 1
            if (waiting > 1) return Result()
        }
        val cursor = cursors[window] ?: return Result()
        if (kind == "refused") {
            val reason = inner.str("reason")?.let(UiText::raw) ?: UiText.of(R.string.window_unavailable)
            val final = inner.bool("final") ?: true
            val entry = entries.getOrPut(window) { Entry() }
            entry.refusal = Refusal(reason, final)
            entry.fresh = false
            cursors.remove(window)
            refusedInGeneration += window
            val retry = if (!final) {
                val attempt = (closedRetries[window] ?: 0) + 1
                closedRetries[window] = attempt
                val token = ++nextRetryToken
                pendingRetryToken[window] = token
                WindowRetry(window, generation, attempt, token)
            } else {
                closedRetries.remove(window)
                pendingRetryToken.remove(window)
                null
            }
            return Result(send = advance(window), changed = true, retryWindow = retry)
        }
        return when (cursor.handle(inner)) {
            CatalogCursor.Outcome.NONE -> {
                cursor.snapshot?.let { snap -> entries[window]?.takeIf { it.fresh }?.snapshot = snap }
                Result()
            }
            CatalogCursor.Outcome.SNAPSHOT -> {
                val snap = cursor.snapshot ?: return Result()
                entries[window] = Entry(snapshot = snap, fresh = true, refusal = null, admissionId = ++nextAdmissionId, changeSeq = ++nextChangeSeq)
                rereads.remove(window)
                closedRetries.remove(window)
                pendingRetryToken.remove(window)
                refusedInGeneration.remove(window)
                Result(send = advance(window), changed = true, updatedWindow = window, wholeSnapshot = true)
            }
            CatalogCursor.Outcome.CHANGED -> {
                val snap = cursor.snapshot ?: return Result()
                val e = entries.getOrPut(window) { Entry() }
                e.snapshot = snap
                e.changeSeq = ++nextChangeSeq
                Result(changed = true, updatedWindow = window, wholeSnapshot = false)
            }
            CatalogCursor.Outcome.RESUBSCRIBE -> {
                val n = (rereads[window] ?: 0) + 1
                rereads[window] = n
                if (n > REREADS) {
                    val entry = entries.getOrPut(window) { Entry() }
                    entry.fresh = false
                    entry.refusal = Refusal(UiText.of(R.string.window_unreadable), final = true)
                    cursors.remove(window)
                    unanswered.remove(window)
                    closedRetries.remove(window)
                    pendingRetryToken.remove(window)
                    refusedInGeneration += window
                    Result(send = advance(window), changed = true)
                } else {
                    Result(send = listOf(ask(window)), changed = true)
                }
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
        unanswered[window] = (unanswered[window] ?: 0) + 1
        windowAskSeq[window] = ++nextAskSeq
        entries.getOrPut(window) { Entry() }.fresh = false
        return wrap(window, """{"hello":{"activity":true,"pageRows":true,"panel":true,"version":${CatalogCursor.CODEC_VERSION}},"kind":"hello"}""")
    }

    private fun wrap(window: String, inner: String) =
        buildJsonObject {
            put("frame", catalogJson.decodeFromString<JsonObject>(inner))
            put("kind", "catalog.window")
            put("window", window)
        }.toString()

    companion object {
        const val REREADS = 2
    }
}
