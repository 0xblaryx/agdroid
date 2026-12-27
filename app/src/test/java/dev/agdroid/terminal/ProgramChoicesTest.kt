package dev.agdroid.terminal

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalOutput
import com.termux.terminal.TerminalSessionClient
import com.termux.terminal.TextStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.lang.reflect.Proxy

/** То, что программа в терминале выбрала сама: цвета, курсор и приём вставки. */
@RunWith(AndroidJUnit4::class)
class ProgramChoicesTest {
    private var themeCursor = TerminalEmulator.TERMINAL_CURSOR_STYLE_BLOCK
    private val client = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(TerminalSessionClient::class.java)) { _, m, _ ->
        when { m.name == "getTerminalCursorStyle" -> themeCursor; m.returnType == java.lang.Boolean.TYPE -> false; else -> null }
    } as TerminalSessionClient
    private val writes = mutableListOf<String>()
    private val e = TerminalEmulator(object : TerminalOutput() {
        override fun write(data: ByteArray, offset: Int, count: Int) { writes += String(data, offset, count) }
        override fun titleChanged(oldTitle: String?, newTitle: String?) {}
        override fun onCopyTextToClipboard(text: String?) {}
        override fun onPasteTextFromClipboard() {}
        override fun onBell() {}
        override fun onColorsChanged() {}
    }, 20, 3, 10, 20, 100, client)

    private fun feed(s: String) = s.toByteArray().let { e.append(it, it.size) }

    // без bracketed paste каждая строка выполнилась бы сразу, без Enter человека
    @Test fun linesAreRefusedUnlessTheProgramAskedForAPaste() {
        for (text in listOf("rm a\nrm b", "rm a\r", "a\u2028b")) assertFalse(text, e.paste(text))
        assertEquals(emptyList<String>(), writes)
        assertTrue(e.paste("ls"))
        feed("\u001b[?2004h")
        assertTrue(e.paste("rm a\nrm b"))
        assertEquals(listOf("ls", "\u001b[200~rm a\rrm b\u001b[201~"), writes)
    }

    // фон программы закрашивал только строки с текстом, остальной экран оставался цвета темы
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test fun aBackgroundTheProgramSetFillsTheEmptyScreen() {
        feed("\u001b]11;#c81e1e\u0007")
        val b = android.graphics.Bitmap.createBitmap(200, 100, android.graphics.Bitmap.Config.ARGB_8888)
        com.termux.view.TerminalRenderer(20, android.graphics.Typeface.MONOSPACE).render(e, android.graphics.Canvas(b), 0, -1, -1, -1, -1)
        assertEquals(0xFFC81E1E.toInt(), b.getPixel(195, 95))
    }

    // смена темы на маке стирала цвета и курсор, заданные программой
    @Test fun aNewThemeKeepsWhatTheProgramSet() {
        val colors = e.mColors.mCurrentColors
        val red = colors[1]
        feed("\u001b]4;1;#010203\u0007\u001b]11;#040506\u0007\u001b[6 q")
        themeCursor = TerminalEmulator.TERMINAL_CURSOR_STYLE_UNDERLINE
        e.mColors.applyDefaults(); e.applyDefaultCursorStyle()
        assertEquals(0xFF010203.toInt(), colors[1])
        assertEquals(0xFF040506.toInt(), colors[TextStyle.COLOR_INDEX_BACKGROUND])
        assertEquals(TerminalEmulator.TERMINAL_CURSOR_STYLE_BAR, e.cursorStyle)

        feed("\u001b]104\u0007\u001b[0 q") // программа вернула палитру и курсор, но не фон
        assertEquals(red, colors[1])
        assertEquals(0xFF040506.toInt(), colors[TextStyle.COLOR_INDEX_BACKGROUND])
        assertEquals(TerminalEmulator.TERMINAL_CURSOR_STYLE_UNDERLINE, e.cursorStyle)
    }
}
