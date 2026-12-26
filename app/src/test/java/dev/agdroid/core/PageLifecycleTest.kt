package dev.agdroid.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Правила жизненного цикла отдельной страницы (iOS `PageSession.swift`, `PanePages.swift`, `HtmlOverlay.swift`):
 * защёлка прерванной загрузки, выборочная перезагрузка при возврате связи, origin после редиректов и живой каталог.
 */
class PageLifecycleTest {

    @Test fun interruptedLoadLatchBeatsLateOnPageFinishedAndReloadsOnceOnRejoin() {
        val latch = PageLoadLatch()
        val file = PageSource.File("/docs/index.html", "/docs")

        assertEquals(PageLoadLatch.RejoinAction.REPLACE, latch.onRejoin(file))
        latch.onLoadStarted()
        // Канал оборвался во время загрузки ресурсов — защёлка ставится до позднего onPageFinished
        latch.onConnectionLost()
        assertTrue(latch.isCutShort())

        // Поздний onPageFinished не имеет права сбросить защёлку
        latch.onLoadFinished()
        assertTrue(latch.isCutShort())
        assertEquals(PageLoadLatch.LoadState.LOADED, latch.currentLoadState())

        // При возврате связи с тем же source перезагружаем ровно один раз
        assertEquals(PageLoadLatch.RejoinAction.RELOAD_CURRENT, latch.onRejoin(file))
        assertFalse(latch.isCutShort())
        latch.onLoadFinished()

        // Повторный обрыв после чистой загрузки перезагрузки не требует
        latch.onConnectionLost()
        assertFalse(latch.isCutShort())
        assertEquals(PageLoadLatch.RejoinAction.NONE, latch.onRejoin(file))
    }

    @Test fun staleChannelLossUnwindingDuringRecoveryLoadDoesNotReArmLatch() {
        val latch = PageLoadLatch()
        val file = PageSource.File("/docs/form.html", "/docs")

        assertEquals(PageLoadLatch.RejoinAction.REPLACE, latch.onRejoin(file, epoch = 1L))
        latch.onLoadStarted()
        latch.onConnectionLost(epoch = 1L)
        assertTrue(latch.isCutShort())

        // Возврат связи на канале 2: защёлка сброшена, идёт загрузка восстановления (loadState == LOADING)
        assertEquals(PageLoadLatch.RejoinAction.RELOAD_CURRENT, latch.onRejoin(file, epoch = 2L))
        assertFalse(latch.isCutShort())
        assertEquals(PageLoadLatch.LoadState.LOADING, latch.currentLoadState())

        // Запоздалый отказ старого канала 1 приходит посреди загрузки восстановления — защёлка НЕ должна перевзводиться
        latch.onConnectionLost(epoch = 1L)
        assertFalse("stale epoch=1 loss must not re-arm cutShort during epoch=2 recovery", latch.isCutShort())

        // После завершения загрузки восстановления следующий реконнект (epoch=3) не перезагружает страницу
        latch.onLoadFinished()
        latch.onConnectionLost(epoch = 2L)
        assertFalse(latch.isCutShort())
        assertEquals(PageLoadLatch.RejoinAction.NONE, latch.onRejoin(file, epoch = 3L))
    }

    @Test fun fastDropOnNewEpochBeforeUiHandlesRejoinStillLatchesCutShort() {
        val latch = PageLoadLatch()
        val file = PageSource.File("/docs/form.html", "/docs")

        assertEquals(PageLoadLatch.RejoinAction.REPLACE, latch.onRejoin(file, epoch = 1L))
        latch.onLoadFinished()

        // Канал 2 открылся, но UI ещё не вызвал onRejoin(..., epoch = 2); WebView начал загрузку и канал 2 сразу упал
        latch.onLoadStarted()
        latch.onConnectionLost(epoch = 2L)
        assertTrue("drop on newer epoch=2 before UI onRejoin must latch cutShort", latch.isCutShort())

        // Поздний onPageFinished не сбрасывает защёлку; возврат на epoch=3 перезагружает страницу один раз
        latch.onLoadFinished()
        assertTrue(latch.isCutShort())
        assertEquals(PageLoadLatch.RejoinAction.RELOAD_CURRENT, latch.onRejoin(file, epoch = 3L))
        assertFalse(latch.isCutShort())
    }

    @Test fun completedLoadSurvivesReconnectWithZeroReloads() {
        val latch = PageLoadLatch()
        val file = PageSource.File("/docs/form.html", "/docs")

        assertEquals(PageLoadLatch.RejoinAction.REPLACE, latch.onRejoin(file))
        latch.onLoadStarted()
        latch.onLoadFinished()

        latch.onConnectionLost()
        assertFalse(latch.isCutShort())
        assertEquals(PageLoadLatch.RejoinAction.NONE, latch.onRejoin(file))
    }

    @Test fun failedLoadReloadsOnceOnRejoinAndIgnoresTrailingPageFinished() {
        val latch = PageLoadLatch()
        val file = PageSource.File("/docs/app.html", "/docs")

        assertEquals(PageLoadLatch.RejoinAction.REPLACE, latch.onRejoin(file))
        latch.onLoadStarted()
        latch.onLoadFailed()
        // Chromium часто шлёт onPageFinished сразу после onReceivedError
        latch.onLoadFinished()
        assertEquals(PageLoadLatch.LoadState.FAILED, latch.currentLoadState())

        assertEquals(PageLoadLatch.RejoinAction.RELOAD_CURRENT, latch.onRejoin(file))
        latch.onLoadFinished()
        assertEquals(PageLoadLatch.RejoinAction.NONE, latch.onRejoin(file))
    }

    @Test fun differentSourceOnRejoinReplacesPage() {
        val latch = PageLoadLatch()
        val first = PageSource.File("/docs/a.html", "/docs")
        val second = PageSource.File("/docs/b.html", "/docs")

        assertEquals(PageLoadLatch.RejoinAction.REPLACE, latch.onRejoin(first))
        latch.onLoadFinished()
        assertEquals(PageLoadLatch.RejoinAction.REPLACE, latch.onRejoin(second))
    }

    @Test fun urlPageWithoutChannelPreservesCompletedAndReloadsFailed() {
        val latch = PageLoadLatch()
        val url = PageSource.Url("https://example.com/")
        assertFalse(url.usesChannel)

        assertEquals(PageLoadLatch.RejoinAction.REPLACE, latch.onRejoin(url))
        latch.onLoadFinished()
        assertEquals(PageLoadLatch.RejoinAction.NONE, latch.onRejoin(url))

        latch.onLoadStarted()
        latch.onLoadFailed()
        assertEquals(PageLoadLatch.RejoinAction.RELOAD_CURRENT, latch.onRejoin(url))
    }

    @Test fun webOriginStripsCredentialsAndPathAndKeepsHttpAndNonDefaultPorts() {
        assertEquals("example.com", PageOrigin.webOrigin("https://example.com/"))
        assertEquals("example.com", PageOrigin.webOrigin("https://user:secret@example.com:443/a/b?q=1#top"))
        assertEquals("example.com:8443", PageOrigin.webOrigin("https://user:p@ss@Example.COM:8443/private/path?k=v"))
        assertEquals("http://example.com", PageOrigin.webOrigin("http://example.com/login"))
        assertEquals("http://example.com", PageOrigin.webOrigin("http://alice:pw@example.com:80/a b?q=1"))
        assertEquals("http://example.com:8080", PageOrigin.webOrigin("HTTP://alice:pw@Example.Com:8080/dashboard#x"))
        assertEquals("[2001:db8::1]:8443", PageOrigin.webOrigin("https://user:pw@[2001:DB8::1]:8443/path"))
        assertEquals("http://[::1]", PageOrigin.webOrigin("http://[::1]:80/path"))
        assertEquals("http://[::1]:3000", PageOrigin.webOrigin("http://[::1]:3000/path"))
        assertEquals("my_host.local:9000", PageOrigin.webOrigin("https://u:p@my_host.local:9000/app"))

        assertNull(PageOrigin.webOrigin("about:blank"))
        assertNull(PageOrigin.webOrigin("data:text/html,hi"))
        assertNull(PageOrigin.webOrigin("ftp://example.com/file"))
        assertNull(PageOrigin.webOrigin("https://user:pw@/no-host"))
        assertNull(PageOrigin.webOrigin("https://example.com:99999/bad-port"))
        assertNull(PageOrigin.webOrigin("https://a:b:c/bad"))
    }

    @Test fun shownIdentityFollowsUrlRedirectsAndFileNavigation() {
        val urlPage = PresentationPage("P1", "T", "https://example.com/", PageSource.Url("https://user:pw@example.com/start"), browse = true)
        assertEquals("example.com", PageOrigin.shownIdentity(urlPage, null))
        assertEquals("http://staging.example:8080", PageOrigin.shownIdentity(urlPage, "http://bob:secret@staging.example:8080/next?x=1"))
        assertEquals("about:blank", PageOrigin.shownIdentity(urlPage, "about:blank"))
        // Некорректный URL (например порт 0) с логином/паролем никогда не возвращается сырым
        val badUrlPage = PresentationPage("P1B", "T", "bad", PageSource.Url("https://user:secret@example.com:0/private?token=123"))
        assertNull(PageOrigin.shownIdentity(badUrlPage, null))
        assertNull(PageOrigin.shownIdentity(urlPage, "https://user:secret@example.com:0/private?token=123"))

        val filePage = PresentationPage("P2", "T", "index.html", PageSource.File("/docs/index.html", "/docs"))
        assertEquals("index.html", PageOrigin.shownIdentity(filePage, null))
        assertEquals("second.html", PageOrigin.shownIdentity(filePage, "/docs/second.html"))
        assertEquals("index.html", PageOrigin.shownIdentity(filePage, "about:blank"))
    }

    @Test fun catalogObserveDistinguishesPendingLiveRenameAndConfirmedGone() {
        val win = MacFeed.Window("W1", "Main")
        val liveSession = CatalogSession("S1", "Report v2", lifecycle = "live")
        val endedSession = CatalogSession("S1", "Report v2", lifecycle = "ended")
        val otherSession = CatalogSession("S2", "Other", lifecycle = "live")
        fun snap(vararg sessions: CatalogSession) = CatalogSnapshot(
            epoch = "e1",
            rev = 1,
            workspaces = listOf(CatalogWorkspace("WS1", "Work", sessions = sessions.toList())),
        )

        // Не на связи или несвежий снапшот -> Pending (никогда не помечает Gone)
        assertEquals(PageCatalogWatch.Pending, PageCatalog.observe("S1", "W1", live = false, fresh = true, loading = false, windows = emptyList(), refusedWindows = emptySet()))
        assertEquals(PageCatalogWatch.Pending, PageCatalog.observe("S1", "W1", live = true, fresh = false, loading = false, windows = emptyList(), refusedWindows = emptySet()))
        // Окно ещё грузится -> Pending
        assertEquals(PageCatalogWatch.Pending, PageCatalog.observe("S1", "W1", live = true, fresh = true, loading = true, windows = emptyList(), refusedWindows = emptySet()))
        // Окно отказано маком -> Pending
        assertEquals(PageCatalogWatch.Pending, PageCatalog.observe("S1", "W1", live = true, fresh = true, loading = false, windows = emptyList(), refusedWindows = setOf("w1")))

        // Живое переименование
        assertEquals(
            PageCatalogWatch.Present("Report v2"),
            PageCatalog.observe("s1", "w1", live = true, fresh = true, loading = false, windows = listOf(win to snap(liveSession)), refusedWindows = emptySet()),
        )

        // Завершилась (lifecycle != live) -> Gone
        assertEquals(
            PageCatalogWatch.Gone,
            PageCatalog.observe("S1", "W1", live = true, fresh = true, loading = false, windows = listOf(win to snap(endedSession)), refusedWindows = emptySet()),
        )

        // Исчезла из свежего снапшота окна -> Gone
        assertEquals(
            PageCatalogWatch.Gone,
            PageCatalog.observe("S1", "W1", live = true, fresh = true, loading = false, windows = listOf(win to snap(otherSession)), refusedWindows = emptySet()),
        )

        // Само окно закрыто на маке (loading == false, не в refused, не в windows) -> Gone
        assertEquals(
            PageCatalogWatch.Gone,
            PageCatalog.observe("S1", "W1", live = true, fresh = true, loading = false, windows = emptyList(), refusedWindows = emptySet()),
        )

        // Без windowId: если какое-то окно ещё грузится или отказано -> Pending, иначе Gone
        assertEquals(
            PageCatalogWatch.Pending,
            PageCatalog.observe("S1", null, live = true, fresh = true, loading = true, windows = listOf(win to snap(otherSession)), refusedWindows = emptySet()),
        )
        assertEquals(
            PageCatalogWatch.Pending,
            PageCatalog.observe("S1", null, live = true, fresh = true, loading = false, windows = listOf(win to snap(otherSession)), refusedWindows = setOf("W2")),
        )
        assertEquals(
            PageCatalogWatch.Gone,
            PageCatalog.observe("S1", null, live = true, fresh = true, loading = false, windows = listOf(win to snap(otherSession)), refusedWindows = emptySet()),
        )
    }
}
