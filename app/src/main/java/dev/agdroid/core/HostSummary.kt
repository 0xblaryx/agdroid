package dev.agdroid.core

/**
 * Сводка хоста на экране списка хостов (iOS `HostSessions.summary`, `HostsView.HostSummary`):
 * - [windows] — число всех перечисленных окон мака (включая 0 при пустом списке `[]`); null для сервера или пока
 *   мак не прислал список окон;
 * - [worst] — худший статус только по свежим каталогам;
 * - [incomplete] — истина, пока хост обслуживает сессии, но список окон ещё не получен или хотя бы одно окно не свежее
 *   (ждёт снапшота или в отказе).
 */
data class HostSummary(
    val windows: Int?,
    val worst: CatalogStatus?,
    val incomplete: Boolean,
) {
    companion object {
        fun of(
            isMac: Boolean,
            listed: Boolean,
            catalogs: List<MacFeed.WindowCatalog>,
            now: Double = System.currentTimeMillis() / 1000.0,
        ): HostSummary {
            val freshSnapshots = catalogs.mapNotNull { if (it.fresh) it.snapshot else null }
            val worst = SessionList.worst(freshSnapshots, now)
            val windows = if (isMac && listed) catalogs.size else null
            // Как в iOS HostSessions.swift: при известном пустом списке окон (noOpenWindows) сводка полная («0 windows»).
            val serving = !listed || catalogs.isNotEmpty()
            val incomplete = serving && (!listed || catalogs.any { !it.fresh })
            return HostSummary(windows = windows, worst = worst, incomplete = incomplete)
        }
    }
}
