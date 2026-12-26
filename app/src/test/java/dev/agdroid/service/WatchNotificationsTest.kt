package dev.agdroid.service

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.agdroid.core.AlertRules
import dev.agdroid.hosts.Host
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric

/** Уведомления о сессиях, что ждут ответа: на экране блокировки без текста, и не висят после ответа. */
@RunWith(AndroidJUnit4::class)
class WatchNotificationsTest {
    private val c = ApplicationProvider.getApplicationContext<Context>()
    private val nm = c.getSystemService(NotificationManager::class.java)
    private val service = Robolectric.buildService(WatchService::class.java).create().get().also { WatchService.channels(c) }
    private fun host(name: String, address: String) = Host(name, address, 22, "me", "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIExampleKeyOnly", "mac", presence = true)
    private val studio = host("Studio", "studio.example.ts.net")
    private val air = host("Air", "air.example.ts.net")
    private fun alert(id: String, title: String? = null) = AlertRules.Alert(id, "secret-project", "W", if (title != null) "Q-$id" else null, title)
    private fun shown() = nm.activeNotifications.filter { it.notification.channelId == WatchService.CH_WAITING }
        .map { it.tag to it.notification.extras.getString(WatchService.EXTRA_SESSION) }.toSet()

    // вопрос Claude и имя сессии могут быть рабочей тайной: на экране блокировки их не должно быть видно
    @Test fun theLockScreenShowsNeitherSessionNorQuestion() {
        service.notify(studio, alert("A", "Deploy to prod-db-7?"))
        val n = nm.activeNotifications.single { it.notification.channelId == WatchService.CH_WAITING }.notification
        assertEquals(Notification.VISIBILITY_PRIVATE, n.visibility)
        val public = n.publicVersion.extras.run { "${getCharSequence(Notification.EXTRA_TITLE)} ${getCharSequence(Notification.EXTRA_TEXT)}" }
        assertFalse(public, public.contains("prod-db-7") || public.contains("secret-project") || public.contains("Studio"))
    }

    // ответ дан на маке или с другого телефона: уведомление об этом больше не зовёт, а другие остаются
    @Test fun anAnsweredSessionIsTakenDownOnlyOnItsOwnMac() {
        service.notify(studio, alert("A"))
        service.notify(studio, alert("B", "Allow rm?"))
        service.notify(air, alert("A"))
        service.settle(studio, waiting = setOf("B"))
        val studioKey = "me@studio.example.ts.net:22"
        val airKey = "me@air.example.ts.net:22"
        assertEquals(setOf(studioKey to "B", airKey to "A"), shown())
    }

    // поокновое снятие: свежее окно A снимает свои ответы, ожидающее B остаётся нетронутым, удалённое C снимается сразу
    @Test fun perWindowSettlementPreservesPendingWindowAndClearsUnlistedWindow() {
        fun winAlert(win: String, id: String) = AlertRules.Alert(id, "proj-$id", win, null, null)
        service.notify(studio, winAlert("WIN-A", "SA"))
        service.notify(studio, winAlert("WIN-B", "SB"))
        service.notify(studio, winAlert("WIN-C", "SC"))
        service.notify(air, winAlert("WIN-C", "SC"))

        // C ушло из списка окон Studio → уведомление C снято только у Studio
        service.settleUnlisted(studio, listedWindows = setOf("WIN-A", "WIN-B"))
        // В свежем окне A сессию SA ответили → снята только SA; ожидающее B не трогаем
        service.settleWindow(studio, window = "WIN-A", waiting = emptySet())

        val studioKey = "me@studio.example.ts.net:22"
        val airKey = "me@air.example.ts.net:22"
        assertEquals(setOf(studioKey to "SB", airKey to "SC"), shown())
    }

    // legacy-уведомление (без EXTRA_WINDOW, как в main): держится, пока окна в ожидании, заменяется без дубля при новом
    // уведомлении и снимается при авторитативно полном/пустом каталоге
    @Test fun legacyAlertIsPreservedWhilePendingReplacedWithoutDuplicateAndClearedOnCompletion() {
        val studioKey = "me@studio.example.ts.net:22"
        fun seedLegacy(sessionId: String) {
            val n = Notification.Builder(c, WatchService.CH_WAITING)
                .setSmallIcon(dev.agdroid.R.drawable.ic_notify)
                .setContentTitle("Studio: $sessionId")
                .setContentText("Needs you")
                .setExtras(android.os.Bundle().apply { putString(WatchService.EXTRA_SESSION, sessionId) })
                .build()
            nm.notify(studioKey, sessionId.hashCode(), n)
        }
        seedLegacy("LEGACY-1")
        seedLegacy("LEGACY-2")

        // Частичное поокновое снятие и снятие закрытых окон не трогает legacy-уведомления с неизвестным окном
        service.settleUnlisted(studio, listedWindows = setOf("WIN-A"))
        service.settleWindow(studio, window = "WIN-A", waiting = emptySet())
        assertEquals(setOf(studioKey to "LEGACY-1", studioKey to "LEGACY-2"), shown())

        // Новое уведомление с EXTRA_WINDOW для LEGACY-1 в окне A, пока другое окно может быть в ожидании,
        // НЕ удаляет преждевременно неоднозначное legacy-уведомление до полной авторитативности
        service.notify(studio, AlertRules.Alert("LEGACY-1", "proj", "WIN-A", null, null))
        val activeWhilePending = nm.activeNotifications.filter {
            it.tag == studioKey && it.notification.extras.getString(WatchService.EXTRA_SESSION) == "LEGACY-1"
        }
        assertEquals("пока принадлежность legacy-уведомления не разрешена, оно сохраняется", 2, activeWhilePending.size)

        // Авторитативное завершение (все окна свежие): дубль legacy LEGACY-1 (уже покрыт WIN-A) и лишний LEGACY-2 снимаются
        service.settleLegacy(studio, waiting = setOf("LEGACY-1"))
        val activeAfterSettle = nm.activeNotifications.filter {
            it.tag == studioKey && it.notification.extras.getString(WatchService.EXTRA_SESSION) == "LEGACY-1"
        }
        assertEquals("после полного разрешения остаётся ровно одно поокновое уведомление", 1, activeAfterSettle.size)
        assertEquals("WIN-A", activeAfterSettle.single().notification.extras.getString(WatchService.EXTRA_WINDOW))
        assertEquals(setOf(studioKey to "LEGACY-1"), shown())
    }

    // Когда оба окна A и B свежие и ждут с одним sessionId, но поокновое уведомление есть только у A,
    // неоднозначное legacy-уведомление (может принадлежать B) сохраняется, пока B тоже не покрыто.
    @Test fun ambiguousLegacyAlertPreservedWhenBothFreshWindowsWaitAndOnlyOneIsCovered() {
        val studioKey = "me@studio.example.ts.net:22"
        val legacy = Notification.Builder(c, WatchService.CH_WAITING)
            .setSmallIcon(dev.agdroid.R.drawable.ic_notify)
            .setContentTitle("Studio: DUP")
            .setContentText("Needs you")
            .setExtras(android.os.Bundle().apply { putString(WatchService.EXTRA_SESSION, "DUP") })
            .build()
        nm.notify(studioKey, "DUP".hashCode(), legacy)

        // Покрыто только окно A, а окно B тоже свежее и ждёт "DUP" (например, ждёт away-пробы)
        service.notify(studio, AlertRules.Alert("DUP", "projA", "WIN-A", null, null))
        service.settleLegacy(studio, waitingByWindow = setOf("WIN-A" to "DUP", "WIN-B" to "DUP"))
        val afterOnlyA = nm.activeNotifications.filter {
            it.tag == studioKey && it.notification.extras.getString(WatchService.EXTRA_SESSION) == "DUP"
        }
        assertEquals("пока окно B не покрыто, legacy-уведомление сохраняется", 2, afterOnlyA.size)
        assertEquals(setOf(null, "WIN-A"), afterOnlyA.map { it.notification.extras.getString(WatchService.EXTRA_WINDOW) }.toSet())

        // Теперь покрыто и окно B → оба ждущих окна имеют свои поокновые уведомления, legacy снимается
        service.notify(studio, AlertRules.Alert("DUP", "projB", "WIN-B", null, null))
        service.settleLegacy(studio, waitingByWindow = setOf("WIN-A" to "DUP", "WIN-B" to "DUP"))
        val afterBoth = nm.activeNotifications.filter {
            it.tag == studioKey && it.notification.extras.getString(WatchService.EXTRA_SESSION) == "DUP"
        }
        assertEquals(setOf("WIN-A", "WIN-B"), afterBoth.map { it.notification.extras.getString(WatchService.EXTRA_WINDOW) }.toSet())
    }

    // Проверка sink-барьера admit(): при отзыве владельца или дельте прямо в момент post/cancel не происходит ни показа, ни снятия
    @Test fun sinkAdmitFalsePreventsNotificationPostAndAllCancellations() {
        val studioKey = WatchNotifications.hostTag(studio)
        // Отказ admit при показе → 0 новых уведомлений
        assertFalse(WatchNotifications.notify(c, studio, AlertRules.Alert("S1", "proj", "WIN-A", null, null)) { false })
        assertEquals(emptySet<Pair<String, String?>>(), shown())

        // Сажаем реальные уведомления (поокновое + legacy)
        WatchNotifications.notify(c, studio, AlertRules.Alert("S1", "proj", "WIN-A", null, null))
        val legacy = Notification.Builder(c, WatchService.CH_WAITING)
            .setSmallIcon(dev.agdroid.R.drawable.ic_notify)
            .setContentTitle("Studio: LEG")
            .setContentText("Needs you")
            .setExtras(android.os.Bundle().apply { putString(WatchService.EXTRA_SESSION, "LEG") })
            .build()
        nm.notify(studioKey, "LEG".hashCode(), legacy)
        val before = shown()
        assertEquals(setOf(studioKey to "S1", studioKey to "LEG"), before)

        // Отказ admit при всех трёх видах снятия → ни одно уведомление не снято
        assertFalse(WatchNotifications.settleWindow(c, studio, "WIN-A", emptySet()) { false })
        assertFalse(WatchNotifications.settleUnlisted(c, studio, emptySet()) { false })
        assertFalse(WatchNotifications.settleLegacy(c, studio, emptySet<Pair<String, String>>()) { false })
        assertEquals("при admit=false ни одно уведомление не должно быть снято", before, shown())
    }

    // Если окно потеряло свежесть ВО ВРЕМЯ перечисления activeNotifications (после первичного входа в sink),
    // перепроверка admit() перед каждым cancel() не даёт снять ни одно уведомление.
    @Test fun revocationDuringActiveNotificationsEnumerationPreventsAllCancellations() {
        val studioKey = WatchNotifications.hostTag(studio)
        WatchNotifications.notify(c, studio, AlertRules.Alert("S1", "proj", "WIN-A", null, null))
        val legacy = Notification.Builder(c, WatchService.CH_WAITING)
            .setSmallIcon(dev.agdroid.R.drawable.ic_notify)
            .setContentTitle("Studio: LEG")
            .setContentText("Needs you")
            .setExtras(android.os.Bundle().apply { putString(WatchService.EXTRA_SESSION, "LEG") })
            .build()
        nm.notify(studioKey, "LEG".hashCode(), legacy)
        val before = shown()

        val origList = WatchNotifications.listActiveNotifications
        try {
            for (op in listOf("window", "unlisted", "legacy")) {
                var admitted = true
                WatchNotifications.listActiveNotifications = { mgr ->
                    val list = mgr.activeNotifications
                    // Первичная проверка admit() на входе прошла (true), а во время перечисления окно ушло в pending!
                    admitted = false
                    list
                }
                val ok = when (op) {
                    "window" -> WatchNotifications.settleWindow(c, studio, "WIN-A", emptySet()) { admitted }
                    "unlisted" -> WatchNotifications.settleUnlisted(c, studio, emptySet()) { admitted }
                    else -> WatchNotifications.settleLegacy(c, studio, emptySet<Pair<String, String>>()) { admitted }
                }
                assertFalse("операция $op должна вернуть false после отзыва при перечислении", ok)
                assertEquals("операция $op не должна снимать уведомления после отзыва при перечислении", before, shown())
            }
        } finally {
            WatchNotifications.listActiveNotifications = origList
        }
    }
}
