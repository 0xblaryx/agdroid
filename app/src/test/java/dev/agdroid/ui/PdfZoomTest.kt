package dev.agdroid.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class PdfZoomTest {
    // без этого лист уезжает из-под пальцев или уходит за край, и страница кажется пустой
    @Test fun thePointUnderTheFingersStaysAndTheSheetNeverLeavesTheScreen() {
        val a = PdfZoom.zoom(PdfZoom.At(1f, 0f), 2f, focusX = 300f, width = 1000f)
        assertEquals(PdfZoom.At(2f, 300f), a)
        val b = PdfZoom.zoom(a, 1.5f, focusX = 100f, width = 1000f)
        assertEquals((300f + 100f) / 2f, (b.x + 100f) / b.scale, 0.01f)
        // сжали обратно у правого края: слева пустоты нет
        assertEquals(PdfZoom.At(1f, 0f), PdfZoom.zoom(PdfZoom.At(3f, 2000f), 0.1f, 900f, 1000f))
        assertEquals(PdfZoom.MAX, PdfZoom.zoom(a, 100f, 0f, 1000f).scale)
    }
}
