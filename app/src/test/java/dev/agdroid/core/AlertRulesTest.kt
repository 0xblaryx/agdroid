package dev.agdroid.core

import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Правила уведомлений — как `PhonePush` agterm (docs/protocol/03 §4.2). */
class AlertRulesTest {
    private val pane = listOf(CatalogPane("P", "agterm-1"))
    private fun blocked(id: String = "S") = SessionRow.Item(CatalogSession(id, "api", status = CatalogStatus("blocked"), panes = pane), "W", "WIN", 0)
    private fun idle(id: String = "S") = SessionRow.Item(CatalogSession(id, "api", panes = pane), "W", "WIN", 0)
    private fun asked(qid: String, id: String = "S") = SessionRow.Item(
        CatalogSession(id, "api", panes = pane, question = CatalogQuestion(
            catalogJson.parseToJsonElement("""{"id":"$qid","title":"Which database?","owner":0}""") as JsonObject, "P")), "W", "WIN", 0)

    @Test fun questionAlertsAtOnceWithTitle() {
        // вопрос в каталоге уже значит «мак свободен»: agterm держит его только тогда
        val a = AlertRules().update(listOf(asked("q1")), away = false, nowMs = 0).single()
        assertEquals(AlertRules.Alert("S", "api", "WIN", "q1", "Which database?", pane = "P"), a)
    }

    @Test fun activeTargetSuppressesOnlyMatchingHostWindowAndSession() {
        val active = ActiveTarget("me@studio:22", "W1", "S1")
        assertTrue(active.matches("me@studio:22", "W1", "S1"))
        assertTrue(active.matches("me@studio:22", "w1", "s1"))
        assertFalse(active.matches("me@air:22", "W1", "S1"))
        assertFalse(active.matches("me@studio:22", "W2", "S1"))
        assertFalse(active.matches("me@studio:22", "W1", "S2"))

        val r = AlertRules()
        val w1 = SessionRow.Item(CatalogSession("S1", "api", status = CatalogStatus("blocked"), panes = pane), "WS", "W1", 0)
        val w2 = SessionRow.Item(CatalogSession("S1", "api", status = CatalogStatus("blocked"), panes = pane), "WS", "W2", 0)
        // обе строки в одном update(): активное W1 подавлено, но W2 с тем же sessionId НЕ потеряно при дедупликации
        val sameCall = r.update(listOf(w1, w2), true, 0) { w, s -> active.matches("me@studio:22", w, s) }
        assertEquals(listOf("W2" to "S1"), sameCall.map { it.window to it.sessionId })
        assertEquals(1, AlertRules().update(listOf(w1), true, 0) { w, s -> active.matches("me@air:22", w, s) }.size)
    }

    @Test fun notificationRouteFollowsPushAlertRules() {
        val q1 = asked("q1", "S")
        val q2 = asked("q2", "S")
        val blk = blocked("S")
        val ended = SessionRow.Item(CatalogSession("S", "api", lifecycle = "ended", panes = pane), "W", "WIN", 0)

        // совпавший вопрос -> Question
        assertEquals(NotificationRoute.Target.Question(q1), NotificationRoute("h", "S", "WIN", "P", "q1").target(q1))
        // устаревший вопрос (Q1 -> Q2) -> остаёмся на списке, не открываем Q2
        assertEquals(NotificationRoute.Target.List(missing = false), NotificationRoute("h", "S", "WIN", "P", "q1").target(q2))
        // вопрос закончился (вопроса нет) -> остаёмся на списке
        assertEquals(NotificationRoute.Target.List(missing = false), NotificationRoute("h", "S", "WIN", "P", "q1").target(blk))
        // blocked-only уведомление без questionId может дойти до текущего вопроса
        assertEquals(NotificationRoute.Target.Question(q2), NotificationRoute("h", "S", "WIN", "P", null).target(q2))
        // blocked-only уведомление без вопроса открывает сессию на целевой панели
        assertEquals(NotificationRoute.Target.Session(blk, "P2"), NotificationRoute("h", "S", "WIN", "P2", null).target(blk))
        // завершённая или пропавшая сессия -> список
        assertEquals(NotificationRoute.Target.List(missing = false), NotificationRoute("h", "S", "WIN", "P", null).target(ended))
        assertEquals(NotificationRoute.Target.List(missing = true), NotificationRoute("h", "S", "WIN", "P", null).target(null))
    }

    @Test fun blockedWaitsUntilMacIsFree() {
        val r = AlertRules()
        assertTrue(r.update(listOf(blocked()), away = false, nowMs = 0).isEmpty())
        assertTrue(r.needsAwayCheck)
        assertEquals(1, r.update(listOf(blocked()), away = true, nowMs = 5_000).size)
        assertFalse(r.needsAwayCheck)
    }

    @Test fun oneAlertPerEpisode() {
        val r = AlertRules()
        assertEquals(1, r.update(listOf(blocked()), true, 0).size)
        assertTrue(r.update(listOf(blocked()), true, 1_000).isEmpty())
        // шаг 2 того же разговора — новый ask, но эпизод тот же
        assertTrue(r.update(listOf(asked("q2")), true, 2_000).isEmpty())
    }

    @Test fun tenMinutesOfQuiet() {
        val r = AlertRules()
        assertEquals(1, r.update(listOf(blocked()), true, 0).size)
        r.update(listOf(idle()), true, 60_000) // эпизод кончился
        assertTrue("новый эпизод в тишине молчит", r.update(listOf(blocked()), true, 120_000).isEmpty())
        r.update(listOf(idle()), true, 130_000)
        assertEquals("после 10 минут — снова", 1, r.update(listOf(blocked()), true, 700_000).size)
    }

    @Test fun newQuestionBreaksQuiet() {
        val r = AlertRules()
        assertEquals(1, r.update(listOf(asked("q1")), false, 0).size)
        r.update(listOf(idle()), false, 10_000)
        assertTrue("тот же вопрос снова — молчим", r.update(listOf(asked("q1")), false, 20_000).isEmpty())
        r.update(listOf(idle()), false, 30_000)
        assertEquals(1, r.update(listOf(asked("q9")), false, 40_000).size)
    }

    @Test fun openOnPhoneIsNotAlerted() {
        val r = AlertRules()
        assertTrue(r.update(listOf(blocked()), true, 0, watching = "S").isEmpty())
        // ушёл с панели — эпизод ещё жив, уведомляем
        assertEquals(1, r.update(listOf(blocked()), true, 1_000, watching = null).size)
    }

    @Test fun sessionsAreIndependentAndDeduplicated() {
        // сессия стоит и в «Ждут вас», и в своей папке — уведомление одно
        val out = AlertRules().update(listOf(blocked("A"), blocked("A"), blocked("B")), true, 0)
        assertEquals(listOf("A", "B"), out.map { it.sessionId })
    }

    @Test fun awayProbe() {
        assertEquals(true, MacAway.parse("agdroid-away 1 0 none"))
        assertEquals(false, MacAway.parse("agdroid-away 0 9999 none"))
        assertEquals(true, MacAway.parse("agdroid-away 0 130 2"))
        assertEquals(false, MacAway.parse("agdroid-away 0 100 2"))
        assertEquals(false, MacAway.parse("agdroid-away 0 9999 7")) // не из списка agterm — таймера нет
        assertEquals(null, MacAway.parse("zsh: command not found"))
    }
}
