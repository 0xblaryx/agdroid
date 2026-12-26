package dev.agdroid.ssh

import dev.agdroid.core.AnswerOutcome
import dev.agdroid.core.Remote
import dev.agdroid.core.presenceAccepted
import kotlinx.serialization.json.JsonObject

/** Ответ на удержанный вопрос Claude (docs/protocol/02 §3.3): JSON ответа на stdin, 15 с. */
fun HostConnection.answerQuestion(paneId: String, answer: JsonObject): AnswerOutcome = try {
    val r = run(Remote.agtermctl("question answer --pane-id ${Remote.shQuote(paneId)} --json"), stdin = answer.toString() + "\n", timeoutMs = 15_000)
    AnswerOutcome.parse(r.status, r.stdout)
} catch (e: Exception) {
    AnswerOutcome.Unknown(dev.agdroid.core.UiText.from(e))
}

/**
 * Аренда «панель открыта на телефоне» (§3.4): true — мак принял, false — мак явно отказал;
 * сетевые сбои и таймауты пробрасываются, чтобы старт терминала мог сменить мёртвое соединение.
 */
fun HostConnection.requestQuestionPresence(paneId: String, viewer: String, close: Boolean = false, timeoutMs: Long = 5_000): Boolean {
    val cmd = "question presence --pane-id ${Remote.shQuote(paneId)} --viewer ${Remote.shQuote(viewer)}" + (if (close) " --close" else "") + " --json"
    val r = run(Remote.agtermctl(cmd), timeoutMs = timeoutMs)
    if (r.status == null && r.stdout.isBlank()) throw ConnectionFailedException(dev.agdroid.core.UiText.of(dev.agdroid.R.string.link_dropped))
    return presenceAccepted(r.stdout)
}

/** Аренда «панель открыта на телефоне» (§3.4); true — мак принял (для фоновых продлений и закрытия). */
fun HostConnection.questionPresence(paneId: String, viewer: String, close: Boolean = false, timeoutMs: Long = 5_000): Boolean =
    runCatching { requestQuestionPresence(paneId, viewer, close, timeoutMs) }.getOrDefault(false)

/** Действие с сессией (core/SessionActions.kt): один запрос, без повтора — мак мог его уже выполнить. */
fun HostConnection.sessionAction(arguments: List<String>, operands: List<String> = emptyList()): dev.agdroid.core.ActionReply = try {
    val r = run(Remote.agtermctl(dev.agdroid.core.SessionAction.command(arguments, operands)), timeoutMs = 15_000)
    dev.agdroid.core.ActionReply.parse(r.status, r.stdout)
} catch (e: Exception) {
    if (e is dev.agdroid.core.HasUiText) dev.agdroid.core.ActionReply.Failed(e.text)
    else dev.agdroid.core.ActionReply.Unanswered
}
