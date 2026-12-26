package dev.agdroid.core

/**
 * Защёлка прерванной загрузки и выбор действия при возврате связи для отдельной страницы
 * (iOS `PageSession.swift:76-100, 170-181` и `PanePages.swift:25-26, 276-290, 446-456`).
 *
 * Обрыв канала во время загрузки ставит [cutShort] синхронно — до того, как WebView пришлёт поздний
 * `onPageFinished` без недогруженных ресурсов. При переподключении перезагружается только прерванная или
 * упавшая страница; полностью загруженная сохраняет DOM, ввод в формах и историю без перезагрузки.
 */
class PageLoadLatch {
    enum class LoadState { IDLE, LOADING, LOADED, FAILED }
    enum class RejoinAction { NONE, RELOAD_CURRENT, REPLACE }

    private var source: PageSource? = null
    private var loadState: LoadState = LoadState.IDLE
    private var cutShort: Boolean = false
    private var hasShown: Boolean = false
    private var activeEpoch: Long = 0L

    @Synchronized fun isCutShort(): Boolean = cutShort

    @Synchronized fun currentLoadState(): LoadState = loadState

    @Synchronized fun onLoadStarted() {
        loadState = LoadState.LOADING
    }

    @Synchronized fun onLoadFinished() {
        // Поздний onPageFinished после обрыва не сбрасывает cutShort; после main-frame ошибки не переводит в LOADED.
        if (loadState != LoadState.FAILED) loadState = LoadState.LOADED
    }

    @Synchronized fun onLoadFailed() {
        loadState = LoadState.FAILED
    }

    /**
     * Обрыв связи или канала: если страница уже показывалась и не догрузилась, защёлкиваем [cutShort].
     * Когда передан [epoch], игнорируется только строго более старый ([epoch] < [activeEpoch]): запоздалый
     * отказ прошлого канала не перевзводит защёлку поверх загрузки восстановления, а быстрый обрыв нового
     * канала до обработки его `onRejoin` в UI ([epoch] > [activeEpoch]) защёлкивается без потерь.
     */
    @Synchronized fun onConnectionLost(epoch: Long? = null) {
        if (!hasShown || loadState == LoadState.LOADED) return
        if (epoch != null && epoch < activeEpoch) return
        cutShort = true
    }

    /**
     * Возврат в Live с [offered]: решает, оставить страницу нетронутой, перезагрузить текущую или заменить новой.
     * Идентификатор `page` не сравнивается: после перезапуска хоста у той же страницы новый UUID.
     */
    @Synchronized fun onRejoin(offered: PageSource, epoch: Long = activeEpoch + 1L): RejoinAction {
        activeEpoch = epoch
        if (!hasShown || source != offered) {
            source = offered
            hasShown = true
            loadState = LoadState.LOADING
            cutShort = false
            return RejoinAction.REPLACE
        }
        val needsReload = cutShort || loadState != LoadState.LOADED
        cutShort = false
        return if (needsReload) {
            loadState = LoadState.LOADING
            RejoinAction.RELOAD_CURRENT
        } else {
            RejoinAction.NONE
        }
    }

    @Synchronized fun reset() {
        source = null
        loadState = LoadState.IDLE
        cutShort = false
        hasShown = false
        activeEpoch = 0L
    }
}

/**
 * Состояние отдельной страницы в живом каталоге хоста (iOS `HostSessions.updated`/`removed` + `PageSession.catalog`).
 */
sealed interface PageCatalogWatch {
    /** Каталог ещё подключается, догоняет окно или окно отказано — подтвердить закрытие нельзя. */
    data object Pending : PageCatalogWatch
    /** Страница жива в каталоге; [name] — её актуальное имя (обновляется при переименовании). */
    data class Present(val name: String) : PageCatalogWatch
    /** Каталог подтвердил, что страница закрыта, завершилась или её окно закрыто на маке. */
    data object Gone : PageCatalogWatch
}

object PageCatalog {
    fun observe(
        sessionId: String,
        windowId: String?,
        live: Boolean,
        fresh: Boolean,
        loading: Boolean,
        windows: List<Pair<MacFeed.Window, CatalogSnapshot>>,
        refusedWindows: Set<String>,
    ): PageCatalogWatch {
        if (!live || !fresh) return PageCatalogWatch.Pending
        if (windowId != null) {
            val snap = windows.firstOrNull { it.first.id.equals(windowId, ignoreCase = true) }?.second
            if (snap != null) {
                val found = snap.workspaces.asSequence()
                    .flatMap { it.sessions.asSequence() }
                    .firstOrNull { it.id.equals(sessionId, ignoreCase = true) }
                return if (found != null && found.isLive) PageCatalogWatch.Present(found.name) else PageCatalogWatch.Gone
            }
            if (refusedWindows.any { it.equals(windowId, ignoreCase = true) }) return PageCatalogWatch.Pending
            if (loading) return PageCatalogWatch.Pending
            return PageCatalogWatch.Gone
        }
        val found = windows.asSequence()
            .flatMap { it.second.workspaces.asSequence() }
            .flatMap { it.sessions.asSequence() }
            .firstOrNull { it.id.equals(sessionId, ignoreCase = true) }
        if (found != null) {
            return if (found.isLive) PageCatalogWatch.Present(found.name) else PageCatalogWatch.Gone
        }
        if (loading || refusedWindows.isNotEmpty()) return PageCatalogWatch.Pending
        return PageCatalogWatch.Gone
    }
}
