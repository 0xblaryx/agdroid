package dev.agdroid.core

import dev.agdroid.R
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** Карточка вопроса agterm (`PresentationAsk`, docs/protocol/02 §2.7). Для вопроса Claude — один шаг AskUserQuestion. */
@Serializable
data class PresentationAsk(
    val id: String,
    val title: String,
    val message: String? = null,
    val buttons: List<AskButton> = emptyList(),
    val defaultID: String? = null,
    val destructiveID: String? = null,
    val cancelID: String? = null,
    val pane: JsonElement? = null,
    val owner: Int = 0,
    val input: AskInput? = null,
    val choices: AskChoices? = null,
    val offer: Int? = null,
    val remaining: Double? = null,
) {
    companion object {
        fun of(json: JsonObject): PresentationAsk? = runCatching { catalogJson.decodeFromJsonElement<PresentationAsk>(json) }.getOrNull()
    }
}

@Serializable data class AskButton(val id: String, val label: String, val hotkey: String? = null)
@Serializable data class AskChoice(val id: String, val label: String, val subtitle: String? = null)
@Serializable data class AskChoices(val choices: List<AskChoice> = emptyList(), val multiple: Boolean = false, val checked: List<String> = emptyList(), val other: String? = null)
@Serializable data class AskInput(val mode: String = "line", val value: String = "", val placeholder: String? = null)

/**
 * Черновик ответа на карточку и сборка `PresentationAskAnswer` для `question answer` (docs/protocol/02 §3.3, §2.7).
 * Для удержанного вопроса кнопка обязательна всегда: «В Claude» (cancelID) уходит как обычная кнопка.
 */
class AskDraft(val ask: PresentationAsk) {
    val selected = linkedSetOf<String>().apply { addAll(ask.choices?.checked.orEmpty()) }
    var otherOn = false
    var text = ask.input?.value ?: ""

    fun toggle(id: String) {
        val c = ask.choices ?: return
        if (c.multiple) { if (!selected.remove(id)) selected += id }
        else { selected.clear(); selected += id; otherOn = false }
    }

    fun toggleOther() {
        val c = ask.choices ?: return
        if (c.other == null) return
        if (c.multiple) otherOn = !otherOn else { selected.clear(); otherOn = true }
    }

    /** Почему кнопку нельзя нажать; null — можно. Кнопка отмены доступна всегда. */
    fun problem(button: String): UiText? {
        if (button == ask.cancelID) return null
        val c = ask.choices
        if (c != null) {
            val picked = selected.size + (if (otherOn) 1 else 0)
            if (otherOn && text.isBlank()) return UiText.of(R.string.ask_type_own)
            if (picked == 0) return UiText.of(if (c.multiple) R.string.ask_pick_some else R.string.ask_pick_one)
            if (!c.multiple && picked != 1) return UiText.of(R.string.ask_only_one)
        }
        val i = ask.input
        if (i != null && i.mode == "line" && text.any { it.isISOControl() }) return UiText.of(R.string.ask_no_newlines)
        if (i != null && text.toByteArray().size > 65536) return UiText.of(R.string.ask_too_long)
        return null
    }

    /** JSON ответа; null, если ответ не годится ([problem]). */
    fun answer(button: String): JsonObject? {
        if (problem(button) != null) return null
        return buildJsonObject {
            put("id", ask.id)
            put("owner", ask.owner)
            ask.offer?.let { put("offer", it) }
            put("button", button)
            if (button == ask.cancelID) return@buildJsonObject
            ask.choices?.let { c ->
                // id в порядке хоста, не в порядке нажатий
                putJsonArray("selected") { c.choices.filter { it.id in selected }.forEach { add(JsonPrimitive(it.id)) } }
                if (otherOn && text.isNotBlank()) put("text", text)
            }
            if (ask.input != null) put("text", text)
        }
    }
}

/**
 * Итог `agtermctl question answer` (последняя строка stdout, docs/protocol/02 §3.3 п.4, iOS `HostSessions.questionReply`).
 * Различает потерянный ответ транспорта ([Unanswered], где хост мог успеть принять ответ) и явный отказ ([Failed], [Misfit]).
 */
sealed interface AnswerOutcome {
    data object Accepted : AnswerOutcome
    /** Вопрос уже не ждёт: ответили в терминале, вернули Claude или истёк срок. */
    data object Ended : AnswerOutcome
    /** Явный отказ хоста: ответ не подходит к вопросу. */
    data object Misfit : AnswerOutcome
    /** Ответ не дошёл по транспорту (нет кода выхода / обрыв): хост мог успеть принять ответ. */
    data class Unanswered(val reason: UiText = UiText.of(R.string.mac_no_answer)) : AnswerOutcome
    /** Явный отказ хоста с известным кодом выхода: хост ответ не принял. */
    data class Failed(val reason: UiText) : AnswerOutcome

    companion object {
        fun parse(status: Int?, stdout: String): AnswerOutcome {
            val last = stdout.lines().lastOrNull { it.isNotBlank() }
            val obj = last?.let { runCatching { catalogJson.parseToJsonElement(it) as JsonObject }.getOrNull() }
            if (obj != null) {
                if ((obj["ok"] as? JsonPrimitive)?.content == "true") return Accepted
                val error = (obj["error"] as? JsonPrimitive)?.content.orEmpty()
                return when {
                    error.contains("question ended") -> Ended
                    error.contains("does not fit") -> Misfit
                    status == null || status < 0 -> Unanswered(if (error.isBlank()) UiText.of(R.string.mac_no_answer) else UiText.raw(error))
                    else -> Failed(if (error.isBlank()) UiText.of(R.string.mac_error) else UiText.raw(error))
                }
            }
            if (status == null || status < 0) return Unanswered(UiText.of(R.string.mac_no_answer))
            return Failed(UiText.of(R.string.mac_bad_answer))
        }
    }
}

/**
 * Строгая привязка открытой карточки вопроса и ответов на неё (iOS `PaneAsk.swift`, `QuestionSheet.swift`):
 * поздний ответ по прошлому предложению Q1 не может затронуть карточку Q2.
 */
data class QuestionKey(
    val hostKey: String,
    val window: String,
    val sessionId: String,
    val pane: String,
    val askId: String,
    val owner: Int,
    val offer: Int?,
) {
    fun matchesLive(window: String, sessionId: String, question: CatalogQuestion): Boolean {
        if (!this.window.equals(window, ignoreCase = true)) return false
        if (!this.sessionId.equals(sessionId, ignoreCase = true)) return false
        if (!this.pane.equals(question.pane, ignoreCase = true)) return false
        val ask = PresentationAsk.of(question.ask)
        val liveId = ask?.id ?: question.askId() ?: return false
        if (liveId != askId) return false
        if (ask != null) {
            if (ask.owner != owner) return false
            if (ask.offer != offer) return false
        }
        return true
    }

    companion object {
        fun of(hostKey: String, window: String, sessionId: String, question: CatalogQuestion): QuestionKey? {
            val ask = PresentationAsk.of(question.ask)
            val id = ask?.id ?: question.askId() ?: return null
            return QuestionKey(hostKey, window, sessionId, question.pane, id, ask?.owner ?: 0, ask?.offer)
        }
    }
}

/** Что живой каталог сейчас знает о вопросе в карточке (iOS `HostSessions.QuestionSource`). */
sealed interface QuestionSource {
    /** Поток переподключается или снапшот окна ещё не свежий: ни ответить, ни считать вопрос завершённым. */
    data object Reconnecting : QuestionSource
    /** Открытый поток уже прислал список окон, и этого окна в нём больше нет. */
    data object WindowClosed : QuestionSource
    /** Хост отказал в выдаче окна или телефон не смог его прочитать; это не закрытое окно. */
    data class Unavailable(val reason: UiText) : QuestionSource
    /** Окно свежее; [question] — текущий вопрос сессии или null, если его больше нет. */
    data class Current(val question: CatalogQuestion?) : QuestionSource
}

/** Состояние источника вопроса для открытой карточки (iOS `HostSessions.question(for:window:)`). */
fun questionSource(
    live: Boolean,
    listed: Boolean,
    listedWindows: Set<String>,
    freshWindows: Set<String>,
    windows: List<Pair<MacFeed.Window, CatalogSnapshot>>,
    refused: List<Pair<MacFeed.Window, UiText>>,
    window: String,
    sessionId: String,
): QuestionSource {
    val winKey = window.uppercase()
    if (live && listed && winKey !in listedWindows) return QuestionSource.WindowClosed
    val refusal = refused.firstOrNull { it.first.id.equals(window, ignoreCase = true) }?.second
    if (winKey !in freshWindows && refusal != null) return QuestionSource.Unavailable(refusal)
    if (!live || winKey !in freshWindows) return QuestionSource.Reconnecting
    val snap = windows.firstOrNull { it.first.id.equals(window, ignoreCase = true) }?.second
        ?: return QuestionSource.Reconnecting
    val session = snap.workspaces.asSequence().flatMap { it.sessions.asSequence() }
        .firstOrNull { it.id.equals(sessionId, ignoreCase = true) }
    return QuestionSource.Current(session?.question)
}

/**
 * Жизненный цикл отправки ответа на удержанный вопрос (iOS `QuestionSheet.swift:78-123`):
 * только потерянный ответ транспорта (`Unanswered`) с последующим `Ended` на ручной повтор даёт `endedAfterLostReply`.
 * Автоматического повтора никогда нет.
 */
data class HeldQuestionReplyState(
    val busy: Boolean = false,
    val unconfirmed: Boolean = false,
    val endedHere: UiText? = null,
    val notice: UiText? = null,
    val dismissed: Boolean = false,
) {
    fun sending(): HeldQuestionReplyState = copy(busy = true, notice = null)

    fun onOutcome(outcome: AnswerOutcome): HeldQuestionReplyState = when (outcome) {
        AnswerOutcome.Accepted -> copy(busy = false, dismissed = true)
        AnswerOutcome.Ended -> copy(
            busy = false,
            endedHere = UiText.of(if (unconfirmed) R.string.answer_ended_after_lost else R.string.answer_ended),
        )
        is AnswerOutcome.Unanswered -> copy(
            busy = false,
            unconfirmed = true,
            notice = UiText.of(R.string.answer_unanswered),
        )
        AnswerOutcome.Misfit -> copy(
            busy = false,
            notice = UiText.of(R.string.answer_misfit),
        )
        is AnswerOutcome.Failed -> copy(
            busy = false,
            notice = outcome.reason,
        )
    }

    /** Применить ответ только если привязка вопроса не сменилась; чужой/поздний ответ игнорируется. */
    fun applyIfBound(currentKey: QuestionKey?, replyKey: QuestionKey?, outcome: AnswerOutcome): HeldQuestionReplyState? =
        if (currentKey == null || currentKey != replyKey) null else onOutcome(outcome)
}

/** Принял ли мак `question presence` (старый agterm без этой команды тоже считается «принял», §3.4). */
fun presenceAccepted(stdout: String): Boolean {
    val last = stdout.lines().lastOrNull { it.isNotBlank() } ?: return false
    if (last.contains("\"ok\":true")) return true
    return last.contains("question.presence is not served by this agterm") ||
        (last.contains("invalid request") && last.contains("question.presence"))
}
