package dev.agdroid.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Расчёт высоты панели в альбомном/коротком окне и разбор ошибки панели из каталога. */
class PanelsTest {
    @Test fun pageHeightCapsToShareInTallViewport() {
        assertEquals(300f, Panels.pageHeightDp(requestedDp = 400, availableDp = 750f, chromeDp = 56f), 0.01f)
        assertEquals(180f, Panels.pageHeightDp(requestedDp = 180, availableDp = 750f, chromeDp = 56f), 0.01f)
    }

    @Test fun pageHeightReservesUsableListViewportInLandscape() {
        // альбом 360dp, шапка 64dp -> доступно 296dp, обвязка дока 50dp -> списку остаётся 160dp, странице 86dp
        val page = Panels.pageHeightDp(requestedDp = 300, availableDp = 296f, chromeDp = 50f)
        assertEquals(86f, page, 0.01f)
        assertEquals(Panels.MIN_LIST_HEIGHT_DP, 296f - 50f - page, 0.01f)
        // две вкладки на коротком экране (272dp, обвязка 112dp): страница держит минимум 72dp (для ошибок/Retry), а списку остаётся 88dp
        val shortTwoTabs = Panels.pageHeightDp(requestedDp = 300, availableDp = 272f, chromeDp = 112f)
        assertEquals(Panels.MIN_PAGE_HEIGHT_DP, shortTwoTabs, 0.01f)
        assertEquals(Panels.LIST_FLOOR_DP, 272f - 112f - shortTwoTabs, 0.01f)
        // короткая панель 40dp в том же тесном альбоме тоже не обнуляется
        assertEquals(40f, Panels.pageHeightDp(requestedDp = 40, availableDp = 272f, chromeDp = 112f), 0.01f)
        // сверхкороткий экран (< LIST_FLOOR_DP остатка): страница уступает всё списку
        assertEquals(0f, Panels.pageHeightDp(requestedDp = 300, availableDp = 180f, chromeDp = 112f), 0.01f)
    }

    @Test fun pageHeightHandlesZeroAndNegativeInputs() {
        assertEquals(0f, Panels.pageHeightDp(requestedDp = 0, availableDp = 600f, chromeDp = 48f), 0.01f)
        assertEquals(0f, Panels.pageHeightDp(requestedDp = -20, availableDp = 600f, chromeDp = 48f), 0.01f)
        assertEquals(0f, Panels.pageHeightDp(requestedDp = 200, availableDp = 0f, chromeDp = 48f), 0.01f)
        assertEquals(0f, Panels.pageHeightDp(requestedDp = 200, availableDp = 100f, chromeDp = 200f), 0.01f)
    }

    @Test fun catalogErrorDetailTrimsAndDropsBlank() {
        assertNull(Panels.catalogErrorDetail(CatalogPanel("P", "T", 200, error = null)))
        assertNull(Panels.catalogErrorDetail(CatalogPanel("P", "T", 200, error = "   ")))
        assertEquals("file unreadable", Panels.catalogErrorDetail(CatalogPanel("P", "T", 200, error = "  file unreadable  ")))
    }
}
