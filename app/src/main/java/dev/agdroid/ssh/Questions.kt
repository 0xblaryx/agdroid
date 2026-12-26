package dev.agdroid.ssh

import dev.agdroid.core.AnswerOutcome
import dev.agdroid.core.Remote
import dev.agdroid.core.presenceAccepted
import kotlinx.serialization.json.JsonObject

/**
 * Ответ на удержанный вопрос Claude (docs/protocol/02 §3.3): JSON ответа на stdin, 15 с.
 * [CommandDenied] пробрасывается наверх, чтобы отличать локальный отказ до отправки от неопределённой доставки.
 */
fun HostConnection.answerQuestion(
    paneId: String,
    answer: JsonObject,
    beforeExec: (() -> String?)? = null,
    beforeStdin: (() -> String?)? = null,
): AnswerOutcome = try {
    val r = run(
        Remote.agtermctl("question answer --pane-id ${Remote.shQuote(paneId)} --json"),
        stdin = answer.toString() + "\n",
        timeoutMs = 15_000,
        beforeExec = beforeExec,
        beforeStdin = beforeStdin,
    )
    AnswerOutcome.parse(r.status, r.stdout)
} catch (e: CommandDenied) {
    throw e
} catch (e: Exception) {
    AnswerOutcome.Unknown(dev.agdroid.core.UiText.from(e))
}

/** Аренда «панель открыта на телефоне» (§3.4); true — мак принял. */
fun HostConnection.questionPresence(paneId: String, viewer: String, close: Boolean = false): Boolean = runCatching {
    val cmd = "question presence --pane-id ${Remote.shQuote(paneId)} --viewer ${Remote.shQuote(viewer)}" + (if (close) " --close" else "") + " --json"
    presenceAccepted(run(Remote.agtermctl(cmd), timeoutMs = 5000).stdout)
}.getOrDefault(false)

/**
 * Действие с сессией (core/SessionActions.kt): один запрос, без повтора — мак мог его уже выполнить.
 * [CommandDenied] пробрасывается наверх, чтобы отличать отказ до exec от неопределённой доставки.
 */
fun HostConnection.sessionAction(
    arguments: List<String>,
    operands: List<String> = emptyList(),
    beforeExec: (() -> String?)? = null,
): dev.agdroid.core.ActionReply = try {
    val r = run(
        Remote.agtermctl(dev.agdroid.core.SessionAction.command(arguments, operands)),
        timeoutMs = 15_000,
        beforeExec = beforeExec,
    )
    dev.agdroid.core.ActionReply.parse(r.status, r.stdout)
} catch (e: CommandDenied) {
    throw e
} catch (e: Exception) {
    dev.agdroid.core.ActionReply.Unanswered
}
