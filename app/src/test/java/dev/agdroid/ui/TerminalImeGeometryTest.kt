package dev.agdroid.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.RectF
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.termux.terminal.RemotePty
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import dev.agdroid.core.Hud
import dev.agdroid.core.HudPosition
import dev.agdroid.core.HudSpec
import dev.agdroid.ssh.PaneController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.lang.reflect.Proxy
import java.time.Duration

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w420dp-h840dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TerminalImeGeometryTest {

    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private class RecordingPty : RemotePty {
        lateinit var sink: RemotePty.Sink
        val resizes = mutableListOf<Pair<Int, Int>>()
        val written = StringBuilder()
        val rawWritten = java.io.ByteArrayOutputStream()

        override fun start(columns: Int, rows: Int, s: RemotePty.Sink) {
            sink = s
        }

        override fun write(data: ByteArray, offset: Int, count: Int) {
            written.append(String(data, offset, count, Charsets.UTF_8))
            rawWritten.write(data, offset, count)
        }

        override fun resize(columns: Int, rows: Int) {
            resizes += columns to rows
        }

        override fun close() {}

        fun emit(text: String) {
            val bytes = text.toByteArray(Charsets.UTF_8)
            sink.onBytes(bytes, bytes.size)
        }
    }

    private inline fun <reified T> stubClient(
        crossinline onCall: (String, Array<out Any?>?) -> Any? = { _, _ -> null },
    ): T = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(T::class.java)) { _, m, args ->
        onCall(m.name, args) ?: when (m.returnType) {
            Integer.TYPE -> 0
            java.lang.Boolean.TYPE -> false
            java.lang.Float.TYPE -> 1f
            else -> null
        }
    } as T

    private fun mountDirect(
        widthPx: Int = 400,
        heightPx: Int = 800,
        textSizePx: Int = 24,
        onLink: (String) -> Unit = {},
        onSingleTap: () -> Unit = {},
        onCopy: ((String) -> Unit)? = null,
    ): Triple<TerminalView, RecordingPty, ReplayHold> {
        val looper = shadowOf(Looper.getMainLooper())
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val pty = RecordingPty()
        val view = TerminalView(activity, null)
        val hold = ReplayHold { view }
        view.isFocusable = true
        view.isFocusableInTouchMode = true
        view.setTextSize(textSizePx)
        view.setHoldListener(hold)
        view.setTerminalViewClient(stubClient<TerminalViewClient> { name, args ->
            if (name == "onOpenLink") onLink(args!![0] as String)
            if (name == "onSingleTapUp") onSingleTap()
            if (name == "isTerminalViewSelected") true else null
        })
        val session = TerminalSession(pty, 500, stubClient<TerminalSessionClient> { name, args ->
            if (name == "onTextChanged") {
                hold.output()
                view.onScreenUpdated()
            }
            if (name == "onCopyTextToClipboard" && onCopy != null) {
                onCopy(args!![1] as String)
            }
            null
        })
        activity.setContentView(view, ViewGroup.LayoutParams(widthPx, heightPx))
        view.measure(
            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, widthPx, heightPx)
        view.attachSession(session)
        view.updateSize()
        looper.idle()
        return Triple(view, pty, hold)
    }

    private fun draw(view: TerminalView) {
        val bmp = Bitmap.createBitmap(view.width.coerceAtLeast(1), view.height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bmp))
    }

    private fun dispatchIme(navBottom: Int, imeBottom: Int) {
        rule.runOnIdle {
            val insets = WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, navBottom))
                .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, imeBottom))
                .build()
            ViewCompat.dispatchApplyWindowInsets(rule.activity.window.decorView, insets)
        }
        rule.waitForIdle()
    }

    @Test fun imeInsetChangesDoNotResizePtyOrTriggerReplayHoldWhileBoundsChangeDoes() {
        val pty = RecordingPty()
        var termView: TerminalView? = null
        val hold = ReplayHold { termView }
        var containerHeight by mutableStateOf(700.dp)
        var containerWidth by mutableStateOf(400.dp)
        val compose = ComposeState()
        val covers = mutableListOf<Int>()
        var resizedCallbacks = 0

        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Box(Modifier.width(containerWidth).height(containerHeight)) {
                    TerminalChrome(
                        title = "ime-test",
                        phase = PaneController.Phase.Live,
                        ctrl = false,
                        onTakeBack = {},
                        onKey = {},
                        onCtrl = {},
                        compose = compose,
                        onBottomCover = { cover ->
                            covers += cover
                            termView?.setBottomCover(cover)
                        },
                    ) { modifier ->
                        AndroidView(
                            modifier = modifier.testTag("terminal"),
                            factory = { ctx ->
                                TerminalView(ctx, null).apply {
                                    termView = this
                                    setTextSize(20)
                                    setTerminalViewClient(stubClient<TerminalViewClient>())
                                    setHoldListener(object : TerminalView.HoldListener by hold {
                                        override fun onResized() {
                                            resizedCallbacks++
                                            hold.onResized()
                                        }
                                    })
                                    val session = TerminalSession(pty, 500, stubClient<TerminalSessionClient> { name, _ ->
                                        if (name == "onTextChanged") {
                                            hold.output()
                                            onScreenUpdated()
                                        }
                                        null
                                    })
                                    attachSession(session)
                                }
                            },
                        )
                    }
                }
            }
        }
        rule.waitForIdle()

        val view = termView!!
        // Establish steady system navigation bar before measuring IME transitions.
        dispatchIme(navBottom = 60, imeBottom = 0)
        val initialCols = view.mEmulator.mColumns
        val initialRows = view.mEmulator.mRows
        val initialHeight = view.height
        assertTrue(initialCols >= 4 && initialRows >= 4)

        // Emit lines so cursor sits at the bottom row.
        rule.runOnIdle {
            pty.emit((1..initialRows + 10).joinToString("\r\n") { "line $it" })
        }
        rule.waitForIdle()
        val resizesBeforeIme = pty.resizes.size
        val callbacksBeforeIme = resizedCallbacks

        // Repeatedly animate IME with an already-consumed nav bar inset and toggle Compose top/bottom.
        dispatchIme(navBottom = 60, imeBottom = 180)
        dispatchIme(navBottom = 60, imeBottom = 360)
        // Nav bar (60) is subtracted once: cover must be 300, not 360.
        assertEquals(300, view.bottomCover)
        val cursor = RectF()
        rule.runOnIdle { view.getCursorBoundsInView(cursor) }
        assertTrue("cursor $cursor above visibleHeight=${view.visibleHeight}", cursor.bottom <= view.visibleHeight + 1f)

        // Open Compose at bottom, flip to top, close, hide IME.
        rule.runOnIdle { compose.atBottom = true; compose.open = true }
        rule.waitForIdle()
        rule.runOnIdle { view.getCursorBoundsInView(cursor) }
        assertTrue("cursor $cursor above compose-bottom cover", cursor.bottom <= view.visibleHeight + 1f)

        rule.runOnIdle { compose.atBottom = false }
        rule.waitForIdle()
        rule.runOnIdle { compose.open = false }
        rule.waitForIdle()
        dispatchIme(navBottom = 60, imeBottom = 0)
        assertEquals(0, view.bottomCover)
        assertEquals(0f, view.contentOffsetY, 0.01f)

        // Zero PTY resizes and zero ReplayHold triggers across every IME / Compose change.
        assertEquals(initialHeight, view.height)
        assertEquals(initialCols, view.mEmulator.mColumns)
        assertEquals(initialRows, view.mEmulator.mRows)
        assertEquals(resizesBeforeIme, pty.resizes.size)
        assertEquals(callbacksBeforeIme, resizedCallbacks)
        assertFalse(hold.opening)

        // Real bounds change (e.g. rotation while IME is open) DOES resize the phone grid.
        dispatchIme(navBottom = 60, imeBottom = 260)
        containerWidth = 700.dp
        containerHeight = 420.dp
        rule.waitForIdle()
        assertTrue("phone grid resized on real bounds change", pty.resizes.isNotEmpty())
        assertTrue(view.mEmulator.mColumns > initialCols)
        assertTrue(view.mEmulator.mRows < initialRows)

        // Kept-size grid stays fixed across another real bounds change.
        val resizesBeforeFixed = pty.resizes.size
        rule.runOnIdle { view.setFixedGrid(110, 36) }
        rule.waitForIdle()
        val resizesAfterFixed = pty.resizes.size
        containerWidth = 400.dp
        containerHeight = 700.dp
        rule.waitForIdle()
        assertEquals(110, view.mEmulator.mColumns)
        assertEquals(36, view.mEmulator.mRows)
        assertEquals(resizesAfterFixed, pty.resizes.size)
        assertTrue(resizesAfterFixed >= resizesBeforeFixed)
    }

    @Test fun fittedGridFollowsCursorMinimallySuspendsOnManualScrollAndResumesOnInput() {
        val looper = shadowOf(Looper.getMainLooper())
        val (view, pty, _) = mountDirect(widthPx = 400, heightPx = 800, textSizePx = 24)
        pty.emit("top prompt")
        looper.idle()

        // Cursor on row 0: applying bottom cover must NOT shift viewport at all.
        view.setBottomCover(360)
        assertEquals(0f, view.contentOffsetY, 0.01f)

        // Print down to the bottom row -> shifts minimally so cursor sits above cover.
        pty.emit("\r\n" + (1..view.mEmulator.mRows + 8).joinToString("\r\n") { "row $it" })
        looper.idle()
        assertTrue("viewport shifted up", view.contentOffsetY > 0f)
        val cursor = RectF()
        view.getCursorBoundsInView(cursor)
        assertTrue("cursor bottom ${cursor.bottom} <= visibleHeight ${view.visibleHeight}", cursor.bottom <= view.visibleHeight + 1f)
        assertTrue("shift is minimal", cursor.bottom >= view.visibleHeight - view.mRenderer.fontLineSpacing)

        // Manual scroll away into scrollback (staying within visibleHeight) suspends auto-following across new output.
        val linePx = view.mRenderer.fontLineSpacing
        val dragStep = (view.visibleHeight - 80f).coerceAtLeast(linePx * 4f)
        repeat(2) {
            val downTime = SystemClock.uptimeMillis()
            fun ev(action: Int, y: Float) = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, 100f, y, 0)
            view.onTouchEvent(ev(MotionEvent.ACTION_DOWN, 40f))
            view.onTouchEvent(ev(MotionEvent.ACTION_MOVE, 40f + dragStep))
            view.onTouchEvent(ev(MotionEvent.ACTION_UP, 40f + dragStep))
            looper.idleFor(Duration.ofMillis(350))
        }

        assertFalse(view.isFollowingCursor)
        val topRowBeforeOutput = view.topRow
        assertTrue("scrolled into scrollback: $topRowBeforeOutput", topRowBeforeOutput < 0)

        pty.emit("\r\nbackground 1\r\nbackground 2")
        looper.idle()
        assertFalse(view.isFollowingCursor)
        assertTrue("scrollback preserved: ${view.topRow}", view.topRow <= topRowBeforeOutput)

        // New user input resumes cursor following and returns to live bottom above cover.
        view.inputCodePoint('x'.code, false, false)
        looper.idle()
        assertTrue(view.isFollowingCursor)
        assertEquals(0, view.topRow)
        view.getCursorBoundsInView(cursor)
        assertTrue(cursor.bottom <= view.visibleHeight + 1f)
    }

    @Test fun fixedGridAutoPansToFollowCursorSuspendsOnManualPanAndResumesOnInput() {
        val looper = shadowOf(Looper.getMainLooper())
        val (view, pty, _) = mountDirect(widthPx = 400, heightPx = 800, textSizePx = 24)
        view.setFixedGrid(120, 40)
        looper.idle()

        val initialZoom = view.contentScale
        // Zoom in via two-finger pinch so grid is wider & taller than viewport.
        val t0 = SystemClock.uptimeMillis()
        fun twoFinger(action: Int, x0: Float, y0: Float, x1: Float, y1: Float): MotionEvent {
            val props = arrayOf(
                MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER },
                MotionEvent.PointerProperties().apply { id = 1; toolType = MotionEvent.TOOL_TYPE_FINGER },
            )
            val coords = arrayOf(
                MotionEvent.PointerCoords().apply { x = x0; y = y0; pressure = 1f; size = 1f },
                MotionEvent.PointerCoords().apply { x = x1; y = y1; pressure = 1f; size = 1f },
            )
            return MotionEvent.obtain(t0, SystemClock.uptimeMillis(), action, 2, props, coords, 0, 0, 1f, 1f, 0, 0, 0, 0)
        }
        view.onTouchEvent(twoFinger(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 150f, 300f, 250f, 300f))
        view.onTouchEvent(twoFinger(MotionEvent.ACTION_MOVE, 50f, 300f, 350f, 300f))
        view.onTouchEvent(twoFinger(MotionEvent.ACTION_UP, 50f, 300f, 350f, 300f))
        assertTrue("zoomed in: ${view.contentScale} > $initialZoom", view.contentScale > initialZoom * 2f)

        // Keyboard cover + typing re-enables cursor following; move cursor far right & down.
        view.setBottomCover(300)
        view.followCursorOnInput()
        pty.emit("\u001b[30;80H") // row 30, col 80 (1-based)
        looper.idle()
        val cursor = RectF()
        view.getCursorBoundsInView(cursor)
        assertTrue("panned right: ${view.contentOffsetX}", view.contentOffsetX > 0f)
        assertTrue("panned down: ${view.contentOffsetY}", view.contentOffsetY > 0f)
        assertTrue("cursor X visible: $cursor in 0..${view.width}", cursor.left >= -0.5f && cursor.right <= view.width + 0.5f)
        assertTrue("cursor Y visible: $cursor in 0..${view.visibleHeight}", cursor.top >= -0.5f && cursor.bottom <= view.visibleHeight + 0.5f)

        // Manual two-finger pan away suspends following across output.
        view.onTouchEvent(twoFinger(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 100f, 200f, 200f, 200f))
        view.onTouchEvent(twoFinger(MotionEvent.ACTION_MOVE, 240f, 340f, 340f, 340f))
        view.onTouchEvent(twoFinger(MotionEvent.ACTION_UP, 240f, 340f, 340f, 340f))
        assertFalse(view.isFollowingCursor)
        val panX = view.contentOffsetX
        val panY = view.contentOffsetY

        pty.emit("more output\r\nnext")
        looper.idle()
        assertEquals(panX, view.contentOffsetX, 0.5f)
        assertEquals(panY, view.contentOffsetY, 0.5f)

        // Typing resumes cursor following and brings cursor back into the visible area.
        view.inputCodePoint('a'.code, false, false)
        looper.idle()
        assertTrue(view.isFollowingCursor)
        view.getCursorBoundsInView(cursor)
        assertTrue("cursor X back in view: $cursor", cursor.left >= -0.5f && cursor.right <= view.width + 0.5f)
        assertTrue("cursor Y back in view: $cursor", cursor.top >= -0.5f && cursor.bottom <= view.visibleHeight + 0.5f)
    }

    @Test fun unifiedTransformAlignsSelectionToolbarWideCharsAndLinkTaps() {
        val looper = shadowOf(Looper.getMainLooper())
        val openedLinks = mutableListOf<String>()
        var copiedPartial = ""
        val (view, pty, _) = mountDirect(
            widthPx = 600,
            heightPx = 800,
            textSizePx = 22,
            onLink = { openedLinks += it },
            onCopy = { copiedPartial = it },
        )

        // Fill terminal so the last rows hold a known wide-cell phrase and a known link without wrapping.
        val rows = view.mEmulator.mRows
        val prefix = (1..rows - 2).joinToString("\r\n") { "filler $it" }
        pty.emit("$prefix\r\npre 界漢 post\r\nvisit https://example.test/hit ok")
        looper.idle()
        val wideRow = rows - 2
        val linkRow = rows - 1

        // Apply IME bottom cover -> viewport shifts upward.
        view.setBottomCover(360)
        draw(view)
        assertTrue("viewport shifted: ${view.contentOffsetY}", view.contentOffsetY > 0f)

        // Single-tap on the link using its shifted view coordinates -> opens exact URL with zero stray PTY bytes.
        val linkX = view.getPointX(10) + 2f
        val linkY = (view.getPointY(linkRow) + view.getPointY(linkRow + 1)) / 2f
        val tapDown = SystemClock.uptimeMillis()
        view.dispatchTouchEvent(MotionEvent.obtain(tapDown, tapDown, MotionEvent.ACTION_DOWN, linkX, linkY, 0))
        view.dispatchTouchEvent(MotionEvent.obtain(tapDown, tapDown + 30, MotionEvent.ACTION_UP, linkX, linkY, 0))
        looper.idleFor(Duration.ofMillis(400))
        assertEquals(listOf("https://example.test/hit"), openedLinks)
        assertEquals("", pty.written.toString())

        // Long-press on wide-cell word under IME shift -> exact wide selection and transformed toolbar anchor rect.
        val wideX = view.getPointX(5) + 1f
        val wideY = (view.getPointY(wideRow) + view.getPointY(wideRow + 1)) / 2f
        view.startTextSelectionMode(MotionEvent.obtain(tapDown, tapDown, MotionEvent.ACTION_DOWN, wideX, wideY, 0))
        draw(view)
        assertEquals("界漢", view.selectedText)

        val toolbarRect = Rect()
        view.getSelectionContentRect(toolbarRect)
        // Expected left/right/top come directly from the unified transform getPointX / getPointY.
        assertEquals(view.getPointX(4), toolbarRect.left)
        assertEquals(view.getPointX(8), toolbarRect.right)
        assertEquals(view.getPointY(wideRow), toolbarRect.top)
        assertTrue("toolbar bottom ${toolbarRect.bottom} <= visibleHeight ${view.visibleHeight}", toolbarRect.bottom <= view.visibleHeight)
        // Without the unified transform, raw top would be >= view.visibleHeight (behind the keyboard).
        val rawTop = wideRow * view.mRenderer.fontLineSpacing
        assertTrue("shifted top ${toolbarRect.top} < raw top $rawTop", toolbarRect.top < rawTop)

        // Lift the originating long-press finger, then verify an idle selection keeps viewport steady when cover grows while visible.
        view.onTouchEvent(MotionEvent.obtain(tapDown, tapDown + 40, MotionEvent.ACTION_UP, wideX, wideY, 0))
        val shiftBefore = view.contentOffsetY
        view.setBottomCover(360)
        assertEquals(shiftBefore, view.contentOffsetY, 0.5f)
        assertTrue(view.isSelectingText)
        assertEquals("界漢", view.selectedText)
    }

    @Test fun fixedGridZoomPanSelectionHandlesToolbarAnchorAndWideChars() {
        val looper = shadowOf(Looper.getMainLooper())
        val openedLinks = mutableListOf<String>()
        val (view, pty, _) = mountDirect(widthPx = 420, heightPx = 760, textSizePx = 22, onLink = { openedLinks += it })
        view.setFixedGrid(80, 30)
        looper.idle()

        val pad = " ".repeat(24)
        val filler = (1..27).joinToString("\r\n") { "line $it" }
        pty.emit("$filler\r\n${pad}pre 界漢語 post\r\n${pad}https://a.co/z ok")
        looper.idle()
        val wideRow = 27
        val linkRow = 28

        val initialZoom = view.contentScale
        val t1 = SystemClock.uptimeMillis()
        fun twoFinger(action: Int, x0: Float, y0: Float, x1: Float, y1: Float): MotionEvent {
            val props = arrayOf(
                MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER },
                MotionEvent.PointerProperties().apply { id = 1; toolType = MotionEvent.TOOL_TYPE_FINGER },
            )
            val coords = arrayOf(
                MotionEvent.PointerCoords().apply { x = x0; y = y0; pressure = 1f; size = 1f },
                MotionEvent.PointerCoords().apply { x = x1; y = y1; pressure = 1f; size = 1f },
            )
            return MotionEvent.obtain(t1, SystemClock.uptimeMillis(), action, 2, props, coords, 0, 0, 1f, 1f, 0, 0, 0, 0)
        }
        view.onTouchEvent(twoFinger(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 120f, 200f, 220f, 200f))
        view.onTouchEvent(twoFinger(MotionEvent.ACTION_MOVE, 60f, 160f, 320f, 160f))
        view.onTouchEvent(twoFinger(MotionEvent.ACTION_UP, 60f, 160f, 320f, 160f))
        view.followCursorOnInput()
        draw(view)
        assertTrue("fixed grid zoomed: ${view.contentScale} > $initialZoom", view.contentScale > initialZoom * 2f)
        assertTrue("fixed grid panned X: ${view.contentOffsetX}", view.contentOffsetX > 0f)
        assertTrue("fixed grid panned Y: ${view.contentOffsetY}", view.contentOffsetY > 0f)

        // Single-tap link under zoom + pan hits exact URL with zero stray PTY input.
        val linkX = view.getPointX(28) + 2f
        val linkY = (view.getPointY(linkRow) + view.getPointY(linkRow + 1)) / 2f
        val tapT = SystemClock.uptimeMillis()
        view.dispatchTouchEvent(MotionEvent.obtain(tapT, tapT, MotionEvent.ACTION_DOWN, linkX, linkY, 0))
        view.dispatchTouchEvent(MotionEvent.obtain(tapT, tapT + 30, MotionEvent.ACTION_UP, linkX, linkY, 0))
        looper.idleFor(Duration.ofMillis(400))
        assertEquals(listOf("https://a.co/z"), openedLinks)
        assertEquals("", pty.written.toString())

        // Start selection on "pre" (cols 24..26), then drag end handle into wide chars "界漢語" under zoom + pan.
        val preX = view.getPointX(25) + 2f
        val preY = (view.getPointY(wideRow) + view.getPointY(wideRow + 1)) / 2f
        view.startTextSelectionMode(MotionEvent.obtain(tapT, tapT, MotionEvent.ACTION_DOWN, preX, preY, 0))
        draw(view)
        looper.idle()
        assertEquals("pre", view.selectedText)

        val handles = android.view.inspector.WindowInspector.getGlobalWindowViews()
            .flatMap { root ->
                fun all(v: View): List<View> = listOf(v) + if (v is ViewGroup) (0 until v.childCount).flatMap { all(v.getChildAt(it)) } else emptyList()
                all(root)
            }
            .filterIsInstance<com.termux.view.textselection.TextSelectionHandleView>()
        assertEquals(2, handles.size)
        val endHandle = handles.last()
        val loc = IntArray(2)
        view.getLocationInWindow(loc)
        // "pre" ends at col 26 (edge 27); '界' is cols 28..29, '漢' is cols 30..31 (lead half edge = 31, full edge = 32).
        val curX = loc[0] + view.getPointX(27).toFloat()
        val curY = loc[1] + view.getPointY(wideRow + 1).toFloat()
        val dstX = loc[0] + view.getPointX(31).toFloat()
        endHandle.onTouchEvent(MotionEvent.obtain(tapT, tapT, MotionEvent.ACTION_DOWN, curX, curY, 0))
        endHandle.onTouchEvent(MotionEvent.obtain(tapT, tapT + 20, MotionEvent.ACTION_MOVE, dstX, curY, 0))
        endHandle.onTouchEvent(MotionEvent.obtain(tapT, tapT + 40, MotionEvent.ACTION_UP, dstX, curY, 0))
        draw(view)

        assertEquals("pre 界漢", view.selectedText)
        val toolbarRect = Rect()
        view.getSelectionContentRect(toolbarRect)
        assertEquals(view.getPointX(24).coerceIn(0, view.width), toolbarRect.left)
        assertEquals(view.getPointX(32).coerceIn(toolbarRect.left, view.width), toolbarRect.right)
        assertEquals(view.getPointY(wideRow).coerceIn(0, view.visibleHeight), toolbarRect.top)
        assertEquals("", pty.written.toString())
    }

    @Test fun raisedKeyBarAbsorbsPaddingAndGapTapsWithoutLeakingMouseOrSelectionToHiddenPty() {
        val pty = RecordingPty()
        val keys = mutableListOf<TerminalKey>()
        var termView: TerminalView? = null

        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Box(Modifier.width(400.dp).height(700.dp)) {
                    TerminalChrome(
                        title = "keybar-guard",
                        phase = PaneController.Phase.Live,
                        ctrl = false,
                        onTakeBack = {},
                        onKey = { keys += it },
                        onCtrl = {},
                        onBottomCover = { termView?.setBottomCover(it) },
                    ) { modifier ->
                        AndroidView(
                            modifier = modifier.testTag("terminal"),
                            factory = { ctx ->
                                TerminalView(ctx, null).apply {
                                    termView = this
                                    setTextSize(20)
                                    setTerminalViewClient(stubClient<TerminalViewClient>())
                                    val session = TerminalSession(pty, 200, stubClient<TerminalSessionClient> { name, _ ->
                                        if (name == "onTextChanged") onScreenUpdated()
                                        null
                                    })
                                    attachSession(session)
                                }
                            },
                        )
                    }
                }
            }
        }
        rule.waitForIdle()
        val view = termView!!

        // Enable X10/normal mouse reporting (DECSET 1000) and raise KeyBar over the terminal with IME.
        rule.runOnIdle { pty.emit("\u001b[?1000h" + (1..40).joinToString("\r\n") { "cell $it" }) }
        rule.waitForIdle()
        dispatchIme(navBottom = 60, imeBottom = 360)
        assertTrue("mouse tracking active", view.mEmulator.isMouseTrackingActive)
        assertEquals(300, view.bottomCover)

        val barBounds = rule.onNodeWithTag("keybar").getBoundsInRoot()
        val escBounds = rule.onNodeWithText("Esc").getBoundsInRoot()
        val tabBounds = rule.onNodeWithText("Tab").getBoundsInRoot()
        val density = rule.density.density
        val decor = rule.activity.window.decorView

        fun tapRoot(xPx: Float, yPx: Float, holdMs: Long = 30L) {
            val t = SystemClock.uptimeMillis()
            rule.runOnIdle {
                val down = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, xPx, yPx, 0)
                decor.dispatchTouchEvent(down)
                down.recycle()
            }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(holdMs))
            rule.runOnIdle {
                val up = MotionEvent.obtain(t, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, xPx, yPx, 0)
                decor.dispatchTouchEvent(up)
                up.recycle()
            }
            rule.waitForIdle()
        }

        val shiftBefore = view.contentOffsetY
        // 1. Tap and long-press inside KeyBar's top-left outer padding (strictly outside Esc cap, over covered terminal).
        val padX = (barBounds.left.value + 2f) * density
        val padY = (barBounds.top.value + 2f) * density
        assertTrue(padX < escBounds.left.value * density && padY < escBounds.top.value * density)
        tapRoot(padX, padY)
        tapRoot(padX, padY, holdMs = 700L)

        // 2. Tap and long-press inside the inter-cap gap between Esc and Tab.
        val gapX = ((escBounds.right.value + tabBounds.left.value) / 2f) * density
        val gapY = ((escBounds.top.value + escBounds.bottom.value) / 2f) * density
        assertTrue(gapX > escBounds.right.value * density && gapX < tabBounds.left.value * density)
        tapRoot(gapX, gapY)
        tapRoot(gapX, gapY, holdMs = 700L)

        // 3. Direct covered-area touch, long press, and generic mouse scroll on TerminalView itself are also guarded.
        rule.runOnIdle {
            val coveredY = view.visibleHeight + 20f
            val t = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 80f, coveredY, 0)
            val up = MotionEvent.obtain(t, t + 20, MotionEvent.ACTION_UP, 80f, coveredY, 0)
            assertFalse(view.onTouchEvent(down))
            assertFalse(view.onTouchEvent(up))
            down.recycle()
            up.recycle()

            val props = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_MOUSE })
            val coords = arrayOf(MotionEvent.PointerCoords().apply {
                x = 80f; y = coveredY; setAxisValue(MotionEvent.AXIS_VSCROLL, 1f)
            })
            val wheel = MotionEvent.obtain(t, t, MotionEvent.ACTION_SCROLL, 1, props, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0)
            assertFalse(view.onGenericMotionEvent(wheel))
            wheel.recycle()
        }

        assertEquals("", pty.written.toString())
        assertFalse(view.isSelectingText)
        assertEquals(shiftBefore, view.contentOffsetY, 0.5f)
        assertEquals(emptyList<TerminalKey>(), keys)

        // 4. Root DOWN -> 1 px MOVE -> UP on Esc cap delivers exactly one ESC key (small MOVE must not cancel click).
        val escX = ((escBounds.left.value + escBounds.right.value) / 2f) * density
        val escY = ((escBounds.top.value + escBounds.bottom.value) / 2f) * density
        run {
            val t = SystemClock.uptimeMillis()
            rule.runOnIdle {
                val down = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, escX, escY, 0)
                val move = MotionEvent.obtain(t, t + 10, MotionEvent.ACTION_MOVE, escX + 1f, escY + 1f, 0)
                val up = MotionEvent.obtain(t, t + 25, MotionEvent.ACTION_UP, escX + 1f, escY + 1f, 0)
                decor.dispatchTouchEvent(down)
                decor.dispatchTouchEvent(move)
                decor.dispatchTouchEvent(up)
                down.recycle(); move.recycle(); up.recycle()
            }
            rule.waitForIdle()
        }
        assertEquals(listOf(TerminalKey.ESC), keys)
        assertEquals("", pty.written.toString())

        // 5. Held repeating arrow (Up) keeps repeating across a small in-cap MOVE and stops cleanly on lift.
        val upBounds = rule.onNodeWithContentDescription("Up").getBoundsInRoot()
        val upX = ((upBounds.left.value + upBounds.right.value) / 2f) * density
        val upY = ((upBounds.top.value + upBounds.bottom.value) / 2f) * density
        val holdStart = SystemClock.uptimeMillis()
        rule.runOnIdle {
            val down = MotionEvent.obtain(holdStart, holdStart, MotionEvent.ACTION_DOWN, upX, upY, 0)
            val move = MotionEvent.obtain(holdStart, holdStart + 20, MotionEvent.ACTION_MOVE, upX + 1f, upY + 1f, 0)
            decor.dispatchTouchEvent(down)
            decor.dispatchTouchEvent(move)
            down.recycle(); move.recycle()
        }
        rule.mainClock.advanceTimeBy(650)
        rule.waitForIdle()
        val upsBeforeLift = keys.count { it == TerminalKey.UP }
        assertTrue("held arrow repeated across 1px MOVE: got $upsBeforeLift", upsBeforeLift >= 3)

        rule.runOnIdle {
            val up = MotionEvent.obtain(holdStart, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, upX + 1f, upY + 1f, 0)
            decor.dispatchTouchEvent(up)
            up.recycle()
        }
        rule.mainClock.advanceTimeBy(300)
        rule.waitForIdle()
        assertEquals("arrow stopped repeating after lift", upsBeforeLift, keys.count { it == TerminalKey.UP })
        assertEquals("", pty.written.toString())
    }

    @Test fun streamCrossingIntoCoverOrOvertakenByCoverBalancesMouseAndSuppressesFling() {
        val looper = shadowOf(Looper.getMainLooper())
        val (view, pty, _) = mountDirect(widthPx = 420, heightPx = 760, textSizePx = 22)
        // Enable DEC 1000 + DEC 1006 SGR mouse reporting so press/release sequences are distinct (<0;x;yM vs <0;x;ym).
        pty.emit("\u001b[?1000h\u001b[?1006h" + (1..40).joinToString("\r\n") { "row $it" })
        looper.idle()
        view.setBottomCover(300)
        assertEquals(460, view.visibleHeight)

        fun mouseEvent(downTime: Long, action: Int, x: Float, y: Float, buttons: Int): MotionEvent {
            val props = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_MOUSE })
            val coords = arrayOf(MotionEvent.PointerCoords().apply { this.x = x; this.y = y; pressure = 1f; size = 1f })
            return MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, 1, props, coords, 0, buttons, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0)
        }

        // Case A: Physical mouse press starts above cover and drags into cover -> one matched press + release at last valid cell.
        val t0 = SystemClock.uptimeMillis()
        val startY = view.visibleHeight - 30f
        view.onTouchEvent(mouseEvent(t0, MotionEvent.ACTION_DOWN, 80f, startY, MotionEvent.BUTTON_PRIMARY))
        view.onTouchEvent(mouseEvent(t0, MotionEvent.ACTION_MOVE, 80f, view.visibleHeight + 25f, MotionEvent.BUTTON_PRIMARY))
        view.onTouchEvent(mouseEvent(t0, MotionEvent.ACTION_MOVE, 80f, view.visibleHeight + 60f, MotionEvent.BUTTON_PRIMARY))
        view.onTouchEvent(mouseEvent(t0, MotionEvent.ACTION_UP, 80f, view.visibleHeight + 60f, 0))
        val outA = pty.written.toString()
        val pressesA = Regex("\u001b\\[<0;\\d+;\\d+M").findAll(outA).toList()
        val releasesA = Regex("\u001b\\[<0;\\d+;\\d+m").findAll(outA).toList()
        assertEquals("one press in $outA", 1, pressesA.size)
        assertEquals("one balancing release in $outA", 1, releasesA.size)
        assertEquals("release cell matches last valid press cell", pressesA[0].value.dropLast(1) + "m", releasesA[0].value)

        // Next tap above cover works normally.
        pty.written.setLength(0)
        val t1 = SystemClock.uptimeMillis()
        view.onTouchEvent(mouseEvent(t1, MotionEvent.ACTION_DOWN, 80f, startY, MotionEvent.BUTTON_PRIMARY))
        view.onTouchEvent(mouseEvent(t1, MotionEvent.ACTION_UP, 80f, startY, 0))
        val outNext = pty.written.toString()
        assertEquals(1, Regex("\u001b\\[<0;\\d+;\\d+M").findAll(outNext).count())
        assertEquals(1, Regex("\u001b\\[<0;\\d+;\\d+m").findAll(outNext).count())

        // Case B: Cover grows OVER an active mouse press -> immediately balances release and suppresses later MOVE/UP.
        pty.written.setLength(0)
        val t2 = SystemClock.uptimeMillis()
        view.onTouchEvent(mouseEvent(t2, MotionEvent.ACTION_DOWN, 80f, startY, MotionEvent.BUTTON_PRIMARY))
        view.setBottomCover(400) // visibleHeight drops from 460 -> 360, overtaking startY = 430!
        view.onTouchEvent(mouseEvent(t2, MotionEvent.ACTION_MOVE, 80f, startY, MotionEvent.BUTTON_PRIMARY))
        view.onTouchEvent(mouseEvent(t2, MotionEvent.ACTION_UP, 80f, startY, 0))
        val outB = pty.written.toString()
        assertEquals("one press before cover grew", 1, Regex("\u001b\\[<0;\\d+;\\d+M").findAll(outB).count())
        assertEquals("one balancing release when cover overtook pointer", 1, Regex("\u001b\\[<0;\\d+;\\d+m").findAll(outB).count())

        // Case C: Finger drag starts above cover and crosses into cover -> cancels recognition with zero residual fling.
        pty.emit("\u001b[?1000l\u001b[?1006l")
        looper.idle()
        val t3 = SystemClock.uptimeMillis()
        view.onTouchEvent(MotionEvent.obtain(t3, t3, MotionEvent.ACTION_DOWN, 100f, 120f, 0))
        view.onTouchEvent(MotionEvent.obtain(t3, t3 + 15, MotionEvent.ACTION_MOVE, 100f, 240f, 0))
        view.onTouchEvent(MotionEvent.obtain(t3, t3 + 30, MotionEvent.ACTION_MOVE, 100f, view.visibleHeight + 40f, 0))
        val topAtCrossing = view.topRow
        val shiftAtCrossing = view.contentOffsetY
        view.onTouchEvent(MotionEvent.obtain(t3, t3 + 45, MotionEvent.ACTION_UP, 100f, view.visibleHeight + 80f, 0))
        looper.idleFor(Duration.ofMillis(400))
        assertEquals("no residual fling scroll after crossing cover", topAtCrossing, view.topRow)
        assertEquals("no residual shift glide after crossing cover", shiftAtCrossing, view.contentOffsetY, 0.5f)
    }

    @Test fun nonExpandedOverlayAndBottomHudStayAboveRaisedKeyBarWithoutResizingPty() {
        val pty = RecordingPty()
        var termView: TerminalView? = null
        var overlayChild: View? = null
        var overlayChildCreations = 0
        var bottomButtonClicks = 0
        var expand by mutableStateOf(false)
        val bottomHud = Hud(
            pane = "p1",
            generation = 1,
            spec = HudSpec(message = "bottom status", position = HudPosition.BOTTOM_CENTER),
            remaining = null,
        )

        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Box(Modifier.width(400.dp).height(700.dp)) {
                    TerminalChrome(
                        title = "overlay-ime",
                        phase = PaneController.Phase.Live,
                        ctrl = false,
                        onTakeBack = {},
                        onKey = {},
                        onCtrl = {},
                        expandOverlay = expand,
                        onBottomCover = { termView?.setBottomCover(it) },
                        overlay = {
                            Box(Modifier.fillMaxSize().testTag("page-overlay")) {
                                AndroidView(
                                    modifier = Modifier.fillMaxSize(),
                                    factory = { ctx ->
                                        overlayChildCreations++
                                        View(ctx).also { overlayChild = it }
                                    },
                                )
                                Button(
                                    onClick = { bottomButtonClicks++ },
                                    modifier = Modifier.align(Alignment.BottomCenter).testTag("page-bottom-btn"),
                                ) { Text("Bottom action") }
                                HudPanel(bottomHud, Color.Black, Color.White, 12f)
                            }
                        },
                    ) { modifier ->
                        AndroidView(
                            modifier = modifier.testTag("terminal"),
                            factory = { ctx ->
                                TerminalView(ctx, null).apply {
                                    termView = this
                                    setTextSize(20)
                                    setTerminalViewClient(stubClient<TerminalViewClient>())
                                    val session = TerminalSession(pty, 200, stubClient<TerminalSessionClient> { name, _ ->
                                        if (name == "onTextChanged") onScreenUpdated()
                                        null
                                    })
                                    attachSession(session)
                                }
                            },
                        )
                    }
                }
            }
        }
        rule.waitForIdle()
        dispatchIme(navBottom = 60, imeBottom = 0)
        val view = termView!!
        val initialOverlayView = overlayChild!!
        val initialHeight = view.height
        val resizesBefore = pty.resizes.size

        // Open IME -> non-expanded overlay and bottom HUD stay strictly above raised KeyBar, WebView identity preserved, 0 PTY resizes.
        dispatchIme(navBottom = 60, imeBottom = 340)
        val barTop = rule.onNodeWithTag("keybar").getBoundsInRoot().top
        val overlayBounds = rule.onNodeWithTag("page-overlay").getBoundsInRoot()
        val hudBounds = rule.onNodeWithTag("pane-hud").getBoundsInRoot()
        val btnBounds = rule.onNodeWithTag("page-bottom-btn").getBoundsInRoot()

        assertTrue("overlay bottom ${overlayBounds.bottom} <= keybar top $barTop", overlayBounds.bottom <= barTop + 0.5.dp)
        assertTrue("hud bottom ${hudBounds.bottom} <= keybar top $barTop", hudBounds.bottom <= barTop + 0.5.dp)
        assertTrue("bottom btn ${btnBounds.bottom} <= keybar top $barTop", btnBounds.bottom <= barTop + 0.5.dp)
        rule.onNodeWithTag("page-bottom-btn").performClick()
        assertEquals(1, bottomButtonClicks)

        // Hide IME -> overlay returns to full slot, still same view instance and zero PTY resizes.
        dispatchIme(navBottom = 60, imeBottom = 0)
        assertSame(initialOverlayView, overlayChild)
        assertEquals(1, overlayChildCreations)
        assertEquals(initialHeight, view.height)
        assertEquals(resizesBefore, pty.resizes.size)

        // Expanded overlay still covers bars without resizing terminal.
        expand = true
        rule.waitForIdle()
        assertEquals(initialHeight, view.height)
        assertEquals(resizesBefore, pty.resizes.size)
        assertSame(initialOverlayView, overlayChild)
    }

    @Test fun topDockedComposePreservesRow1PromptAndBottomPromptWithImeOpen() {
        val pty = RecordingPty()
        var termView: TerminalView? = null
        val compose = ComposeState(atBottom = false)

        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Box(Modifier.width(400.dp).height(700.dp)) {
                    TerminalChrome(
                        title = "top-compose",
                        phase = PaneController.Phase.Live,
                        ctrl = false,
                        onTakeBack = {},
                        onKey = {},
                        onCtrl = {},
                        compose = compose,
                        onBottomCover = { termView?.setBottomCover(it) },
                    ) { modifier ->
                        AndroidView(
                            modifier = modifier.testTag("terminal"),
                            factory = { ctx ->
                                TerminalView(ctx, null).apply {
                                    termView = this
                                    setTextSize(20)
                                    setTerminalViewClient(stubClient<TerminalViewClient>())
                                    val session = TerminalSession(pty, 200, stubClient<TerminalSessionClient> { name, _ ->
                                        if (name == "onTextChanged") onScreenUpdated()
                                        null
                                    })
                                    attachSession(session)
                                }
                            },
                        )
                    }
                }
            }
        }
        rule.waitForIdle()
        dispatchIme(navBottom = 60, imeBottom = 0)
        val view = termView!!
        val keyBarHeightPx = (rule.onNodeWithTag("keybar").getBoundsInRoot().let { it.bottom - it.top }.value * rule.density.density)
        val resizesBefore = pty.resizes.size

        // Open IME and top-docked Compose on a freshly cleared shell (prompt on row 0), then grow a multiline draft.
        rule.runOnIdle { pty.emit("\u001b[2J\u001b[Hrow1$ ") }
        rule.waitForIdle()
        dispatchIme(navBottom = 60, imeBottom = 320)
        rule.runOnIdle { compose.atBottom = false; compose.open = true }
        rule.waitForIdle()
        rule.onNodeWithTag("compose-field").performTextInput("line 1\nline 2\nline 3\nline 4")
        rule.waitForIdle()

        val composePanel = rule.onNodeWithTag("compose-panel").getBoundsInRoot()
        val termBounds = rule.onNodeWithTag("terminal").getBoundsInRoot()
        val density = rule.density.density
        val row0Cursor = RectF()
        rule.runOnIdle { view.getCursorBoundsInView(row0Cursor) }
        val row0TopInRootPx = termBounds.top.value * density + row0Cursor.top
        val composeBottomPx = composePanel.bottom.value * density
        // Even with a growing multiline draft, row 0 top sits clear below the top-docked Compose panel and above IME.
        assertTrue("row0 top ($row0TopInRootPx) >= compose bottom ($composeBottomPx) (keyBar=$keyBarHeightPx)",
            row0TopInRootPx >= composeBottomPx - 1f)
        assertTrue("row0 above IME", row0Cursor.bottom <= view.visibleHeight + 1f)

        // Now print to bottom row with top-docked Compose + IME still open: bottom prompt shifts cleanly above IME.
        rule.runOnIdle { pty.emit((1..view.mEmulator.mRows + 6).joinToString("\r\n") { "bottom $it" }) }
        rule.waitForIdle()
        val bottomCursor = RectF()
        rule.runOnIdle { view.getCursorBoundsInView(bottomCursor) }
        assertTrue("bottom prompt shifted up: ${view.contentOffsetY}", view.contentOffsetY > 0f)
        assertTrue("bottom prompt visible above IME: ${bottomCursor.bottom} <= ${view.visibleHeight}", bottomCursor.bottom <= view.visibleHeight + 1f)
        assertEquals(resizesBefore, pty.resizes.size)
    }

    @Test fun typingDuringCoveredFlingCancelsGlideAndKeepsPromptVisible() {
        val looper = shadowOf(Looper.getMainLooper())
        val (view, pty, _) = mountDirect(widthPx = 400, heightPx = 800, textSizePx = 24)
        pty.emit((1..view.mEmulator.mRows + 12).joinToString("\r\n") { "line $it" })
        looper.idle()
        view.setBottomCover(360)
        assertTrue("shifted up: ${view.contentOffsetY}", view.contentOffsetY > 200f)

        // Start a fling within the covered live area (mTopRow == 0, mPixelOffset == 0, positive mViewportShiftY).
        val t0 = SystemClock.uptimeMillis()
        view.onTouchEvent(MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, 120f, 100f, 0))
        view.onTouchEvent(MotionEvent.obtain(t0, t0 + 15, MotionEvent.ACTION_MOVE, 120f, 220f, 0))
        view.onTouchEvent(MotionEvent.obtain(t0, t0 + 30, MotionEvent.ACTION_UP, 120f, 360f, 0))
        assertEquals(0, view.topRow)

        // Type BEFORE the fling settles, then advance animation frames: glide must stay cancelled and prompt stay visible.
        view.inputCodePoint('k'.code, false, false)
        looper.idleFor(Duration.ofMillis(400))
        assertTrue("typing kept cursor following active", view.isFollowingCursor)
        val cursor = RectF()
        view.getCursorBoundsInView(cursor)
        assertTrue("cursor stayed above cover: ${cursor.bottom} <= ${view.visibleHeight}", cursor.bottom <= view.visibleHeight + 1f)
    }

    @Test fun pasteResumesFollowingWhileAlternateScreenScrollDoesNot() {
        val looper = shadowOf(Looper.getMainLooper())
        val clipboard = rule.activity.getSystemService(ClipboardManager::class.java)
        val (view, pty, _) = mountDirect(widthPx = 420, heightPx = 760, textSizePx = 22)
        // Use the REAL production SessionClient (not a test-side copy).
        val session = TerminalSession(pty, 500, SessionClient(rule.activity) { view })
        view.attachSession(session)
        view.updateSize()
        view.setFixedGrid(100, 40)
        looper.idle()

        // Zoom in and move cursor to far right/bottom, then pan back to top-left (suspending follow).
        val t0 = SystemClock.uptimeMillis()
        fun twoFinger(action: Int, x0: Float, y0: Float, x1: Float, y1: Float): MotionEvent {
            val props = arrayOf(
                MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER },
                MotionEvent.PointerProperties().apply { id = 1; toolType = MotionEvent.TOOL_TYPE_FINGER },
            )
            val coords = arrayOf(
                MotionEvent.PointerCoords().apply { x = x0; y = y0; pressure = 1f; size = 1f },
                MotionEvent.PointerCoords().apply { x = x1; y = y1; pressure = 1f; size = 1f },
            )
            return MotionEvent.obtain(t0, SystemClock.uptimeMillis(), action, 2, props, coords, 0, 0, 1f, 1f, 0, 0, 0, 0)
        }
        view.onTouchEvent(twoFinger(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 120f, 200f, 220f, 200f))
        view.onTouchEvent(twoFinger(MotionEvent.ACTION_MOVE, 20f, 200f, 360f, 200f))
        view.onTouchEvent(twoFinger(MotionEvent.ACTION_UP, 20f, 200f, 360f, 200f))
        // Switch to alternate screen and put cursor far offscreen to the right/bottom.
        pty.emit("\u001b[?1049h\u001b[35;85Halt")
        looper.idle()
        assertFalse(view.isFollowingCursor)
        val panXBeforeScroll = view.contentOffsetX
        val panYBeforeScroll = view.contentOffsetY

        // Drag vertically in alternate screen -> sends synthetic arrow keys, must NOT snap panned grid back to cursor.
        val t1 = SystemClock.uptimeMillis()
        view.onTouchEvent(MotionEvent.obtain(t1, t1, MotionEvent.ACTION_DOWN, 120f, 200f, 0))
        view.onTouchEvent(MotionEvent.obtain(t1, t1 + 30, MotionEvent.ACTION_MOVE, 120f, 320f, 0))
        view.onTouchEvent(MotionEvent.obtain(t1, t1 + 60, MotionEvent.ACTION_UP, 120f, 320f, 0))
        looper.idle()
        assertTrue("synthetic arrow sent to PTY", pty.written.isNotEmpty())
        assertFalse("alt-screen scroll did not resume following", view.isFollowingCursor)
        assertEquals(panXBeforeScroll, view.contentOffsetX, 0.5f)
        assertEquals(panYBeforeScroll, view.contentOffsetY, 0.5f)

        // Empty clipboard paste must NOT resume following.
        clipboard.setPrimaryClip(ClipData.newPlainText("empty", ""))
        session.onPasteTextFromClipboard()
        assertFalse(view.isFollowingCursor)

        // Non-empty middle-click paste resumes following and brings cursor into view.
        clipboard.setPrimaryClip(ClipData.newPlainText("text", "hello"))
        val mProps = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_MOUSE })
        val mCoords = arrayOf(MotionEvent.PointerCoords().apply { x = 80f; y = 80f })
        val middleClick = MotionEvent.obtain(t1, t1, MotionEvent.ACTION_DOWN, 1, mProps, mCoords, 0, MotionEvent.BUTTON_TERTIARY, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0)
        view.onTouchEvent(middleClick)
        middleClick.recycle()
        assertTrue("middle-click paste resumed following", view.isFollowingCursor)
        assertTrue("panned to cursor X: ${view.contentOffsetX}", view.contentOffsetX > panXBeforeScroll)

        // Pan away again, start selection, then click the REAL floating toolbar ACTION_PASTE item (<300ms) -> ends selection, pastes once, resumes following.
        view.onTouchEvent(twoFinger(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 100f, 150f, 200f, 150f))
        view.onTouchEvent(twoFinger(MotionEvent.ACTION_MOVE, 350f, 400f, 450f, 400f))
        view.onTouchEvent(twoFinger(MotionEvent.ACTION_UP, 350f, 400f, 450f, 400f))
        assertFalse(view.isFollowingCursor)
        pty.written.setLength(0)
        view.startTextSelectionMode(MotionEvent.obtain(t1, t1, MotionEvent.ACTION_DOWN, 80f, 80f, 0))
        assertTrue(view.isSelectingText)
        val controllerField = TerminalView::class.java.getDeclaredField("mTextSelectionCursorController").apply { isAccessible = true }
        val controller = controllerField.get(view) as com.termux.view.textselection.TextSelectionCursorController
        val mode = controller.actionMode
        assertTrue("ActionMode created", mode != null)
        // Dispatch through the actual ActionMode menu item (production TextSelectionCursorController -> SessionClient).
        assertTrue(mode!!.menu.performIdentifierAction(controller.ACTION_PASTE, 0))
        assertFalse("toolbar Paste ended selection", view.isSelectingText)
        assertTrue("toolbar Paste resumed following", view.isFollowingCursor)
        assertEquals("exactly one pasted payload", "hello", pty.written.toString())
    }

    @Test fun hiddenCursorDoesNotPanAndSecondCellWideCursorResolvesLeadColumn() {
        val looper = shadowOf(Looper.getMainLooper())
        val (view, pty, _) = mountDirect(widthPx = 420, heightPx = 760, textSizePx = 22)
        view.setFixedGrid(100, 40)
        looper.idle()

        // Zoom in so viewport shows ~18 columns.
        val t0 = SystemClock.uptimeMillis()
        fun twoFinger(action: Int, x0: Float, y0: Float, x1: Float, y1: Float): MotionEvent {
            val props = arrayOf(
                MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER },
                MotionEvent.PointerProperties().apply { id = 1; toolType = MotionEvent.TOOL_TYPE_FINGER },
            )
            val coords = arrayOf(
                MotionEvent.PointerCoords().apply { x = x0; y = y0; pressure = 1f; size = 1f },
                MotionEvent.PointerCoords().apply { x = x1; y = y1; pressure = 1f; size = 1f },
            )
            return MotionEvent.obtain(t0, SystemClock.uptimeMillis(), action, 2, props, coords, 0, 0, 1f, 1f, 0, 0, 0, 0)
        }
        view.onTouchEvent(twoFinger(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 120f, 200f, 220f, 200f))
        view.onTouchEvent(twoFinger(MotionEvent.ACTION_MOVE, 20f, 200f, 360f, 200f))
        view.onTouchEvent(twoFinger(MotionEvent.ACTION_UP, 20f, 200f, 360f, 200f))
        view.followCursorOnInput()
        draw(view)

        val panXBeforeHide = view.contentOffsetX
        val panYBeforeHide = view.contentOffsetY
        // DEC mode 25 off (program-hidden cursor) + repaint far away must NOT pan the viewport.
        pty.emit("\u001b[?25l\u001b[36;90Hdashboard")
        looper.idle()
        draw(view)
        assertEquals(panXBeforeHide, view.contentOffsetX, 0.5f)
        assertEquals(panYBeforeHide, view.contentOffsetY, 0.5f)
        val hiddenBounds = RectF()
        view.getCursorBoundsInView(hiddenBounds)
        assertTrue("hidden cursor reports empty bounds", hiddenBounds.isEmpty)

        // Re-enable cursor, draw '界' at cols 10..11 on row 5, pan far right, then place cursor on SECOND cell (col 11).
        pty.emit("\u001b[?25h\u001b[6;11H界\u001b[6;90H")
        looper.idle()
        draw(view)
        assertTrue("panned far right: ${view.contentOffsetX}", view.contentOffsetX > 500f)

        // Move cursor to col 11 (1-based col 12: second cell of '界'). Leading col 10 must become visible!
        pty.emit("\u001b[6;12H")
        looper.idle()
        draw(view)
        val leadLeft = 10 * view.mRenderer.fontWidth * view.contentScale - view.contentOffsetX
        val trailRight = 12 * view.mRenderer.fontWidth * view.contentScale - view.contentOffsetX
        assertTrue("leading cell 10 visible: left=$leadLeft", leadLeft >= -0.5f)
        assertTrue("trailing cell 11 visible: right=$trailRight <= ${view.width}", trailRight <= view.width + 0.5f)

        // getCursorBoundsInView is read-only and matches the resolved [10, 12) wide cell.
        val bounds = RectF()
        view.getCursorBoundsInView(bounds)
        assertEquals(leadLeft, bounds.left, 1f)
        assertEquals(trailRight, bounds.right, 1f)
    }

    @Test fun ascentStripDoesNotOpenHistoryLinkAndBrakedFlingSelectionStaysAligned() {
        val looper = shadowOf(Looper.getMainLooper())
        val openedLinks = mutableListOf<String>()
        var copiedPartial = ""
        val (view, pty, _) = mountDirect(
            widthPx = 600,
            heightPx = 800,
            textSizePx = 22,
            onLink = { openedLinks += it },
            onCopy = { copiedPartial = it },
        )

        // Push history rows so row -1 holds a link and distinct adjacent text sits on rows 0 and 1.
        val rows = view.mEmulator.mRows
        val body = (2 until rows).joinToString("\r\n") { "body $it" }
        val history = "hist0\r\nhist1\r\nhist2\r\nhist3\r\nhttps://history.example/old"
        pty.emit("$history\r\nrowzero alpha\r\nrowone beta\r\n$body")
        looper.idle()
        draw(view)
        assertEquals(5, view.mEmulator.screen.activeTranscriptRows)

        // 1. Tapping in the blank ascent strip above row 0 (y = 1) must NOT open the offscreen history link at row -1.
        val t0 = SystemClock.uptimeMillis()
        view.dispatchTouchEvent(MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, view.getPointX(4).toFloat(), 1f, 0))
        view.dispatchTouchEvent(MotionEvent.obtain(t0, t0 + 30, MotionEvent.ACTION_UP, view.getPointX(4).toFloat(), 1f, 0))
        looper.idleFor(Duration.ofMillis(400))
        assertEquals(emptyList<String>(), openedLinks)

        // 2. Adjacent rows 0 and 1 resolve to distinct words.
        val r0y = (view.getPointY(0) + view.getPointY(1)) / 2f
        val r1y = (view.getPointY(1) + view.getPointY(2)) / 2f
        val r0 = view.getColumnAndRow(MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, view.getPointX(2) + 2f, r0y, 0), true)
        val r1 = view.getColumnAndRow(MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, view.getPointX(2) + 2f, r1y, 0), true)
        assertEquals(0, r0[1])
        assertEquals(1, r1[1])

        // 3. Brake a smooth scroll mid-row (nonzero fractional mPixelOffset): derive tap Y from independent renderer metrics.
        val linePx = view.mRenderer.fontLineSpacing
        val ascentPx = view.mRenderer.fontLineSpacingAndAscent
        val slop = android.view.ViewConfiguration.get(view.context).scaledTouchSlop
        val wholeRowsPastSlop = ((slop / linePx) + 1) * linePx.toFloat()
        val fracPx = linePx * 0.65f
        val tScroll = SystemClock.uptimeMillis()
        view.onTouchEvent(MotionEvent.obtain(tScroll, tScroll, MotionEvent.ACTION_DOWN, 100f, 100f, 0))
        view.onTouchEvent(MotionEvent.obtain(tScroll, tScroll + 15, MotionEvent.ACTION_MOVE, 100f, 100f + wholeRowsPastSlop, 0))
        view.onTouchEvent(MotionEvent.obtain(tScroll, tScroll + 30, MotionEvent.ACTION_MOVE, 100f, 100f + wholeRowsPastSlop + fracPx, 0))
        val residual = view.pixelOffset
        assertTrue("nonzero fractional smooth-scroll offset established: $residual (linePx=$linePx)", residual > 4f && residual < linePx)
        // Compute row 1's drawn vertical position independently of getPointY:
        // top of terminal row 1 is ascent + (1 - mTopRow) * linePx + residual.
        val row1ScreenIdx = 1 - view.topRow
        val independentRow1Y = ascentPx + row1ScreenIdx * linePx + residual + linePx * 0.5f
        // An unshifted coordinate just below row 1's rest top (without +residual) sits inside drawn row 0!
        val unshiftedRow1Top = ascentPx + row1ScreenIdx * linePx + 2f
        assertEquals(0, view.getColumnAndRow(MotionEvent.obtain(tScroll, tScroll + 35, MotionEvent.ACTION_DOWN, 20f, unshiftedRow1Top, 0), true)[1])

        view.startTextSelectionMode(MotionEvent.obtain(tScroll, tScroll + 40, MotionEvent.ACTION_DOWN, 2f * view.mRenderer.fontWidth + 2f, independentRow1Y, 0))
        draw(view)
        assertEquals("rowone", view.selectedText)
        view.stopTextSelectionMode(true)

        // 3b. Long-press a visible glyph on the partially rendered history row (mTopRow - 1) before glide settles -> selects & copies that row, not mTopRow!
        val partialRow = view.topRow - 1
        val expectedPartialWord = view.mEmulator.screen.getSelectedText(0, partialRow, 10, partialRow).trim()
        assertTrue("partial row $partialRow has text '$expectedPartialWord'", expectedPartialWord.startsWith("hist"))
        val partialRowY = ascentPx + residual * 0.5f
        view.startTextSelectionMode(MotionEvent.obtain(tScroll, tScroll + 45, MotionEvent.ACTION_DOWN, 2f * view.mRenderer.fontWidth + 2f, partialRowY, 0))
        draw(view)
        assertEquals("partial top history row must select its own word, not neighbor", expectedPartialWord, view.selectedText)
        val ctrlF = TerminalView::class.java.getDeclaredField("mTextSelectionCursorController").apply { isAccessible = true }
        val ctrlP = ctrlF.get(view) as com.termux.view.textselection.TextSelectionCursorController
        val modeP = ctrlP.actionMode!!
        val cbP = modeP.javaClass.getDeclaredField("mCallback").apply { isAccessible = true }.get(modeP) as android.view.ActionMode.Callback
        cbP.onActionItemClicked(modeP, modeP.menu.findItem(ctrlP.ACTION_COPY))
        assertEquals(expectedPartialWord, copiedPartial)

        // 4. Bottom-row handle at the exact cover boundary is hidden (never overlaps KeyBar/IME).
        view.followCursorOnInput()
        view.setBottomCover(360)
        draw(view)
        val bottomRow = rows - 1
        assertEquals(view.visibleHeight, view.getPointY(bottomRow + 1))
        val bottomRowY = (view.getPointY(bottomRow) + view.getPointY(bottomRow + 1)) / 2f
        view.startTextSelectionMode(MotionEvent.obtain(t0, t0 + 50, MotionEvent.ACTION_DOWN, view.getPointX(1) + 2f, bottomRowY, 0))
        draw(view)
        looper.idle()
        val handles = android.view.inspector.WindowInspector.getGlobalWindowViews()
            .flatMap { root ->
                fun all(v: View): List<View> = listOf(v) + if (v is ViewGroup) (0 until v.childCount).flatMap { all(v.getChildAt(it)) } else emptyList()
                all(root)
            }
            .filterIsInstance<com.termux.view.textselection.TextSelectionHandleView>()
        assertEquals("handles at exact cover boundary must not paint over cover", 0, handles.size)
    }

    @Test fun activeHandleDragPastCoverBoundaryStaysClippedAndExcludesHiddenRows() {
        val looper = shadowOf(Looper.getMainLooper())
        val (view, pty, _) = mountDirect(widthPx = 420, heightPx = 760, textSizePx = 22)
        val rows = view.mEmulator.mRows
        // Fill all rows with numbered markers, then put cursor back on row 0 so mViewportShiftY == 0 under bottom cover.
        pty.emit((0 until rows).joinToString("\r\n") { "r${it}_tok" } + "\u001b[1;1H")
        looper.idle()
        view.setBottomCover(340) // visibleHeight = 420; bottom rows are hidden behind cover.
        draw(view)
        assertEquals(0f, view.contentOffsetY, 0.5f)
        val maxVisRow = view.maxVisibleRow
        assertTrue("some rows are hidden under cover: maxVisRow=$maxVisRow < ${rows - 1}", maxVisRow < rows - 3)

        // Start selection on row 5, then drag end handle PAST visibleHeight into the covered region and hold for a frame.
        val t0 = SystemClock.uptimeMillis()
        val r5Y = (view.getPointY(5) + view.getPointY(6)) / 2f
        view.startTextSelectionMode(MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, view.getPointX(1) + 2f, r5Y, 0))
        draw(view)
        looper.idle()
        assertEquals("r5_tok", view.selectedText)

        fun visibleHandles() = android.view.inspector.WindowInspector.getGlobalWindowViews()
            .flatMap { root ->
                fun all(v: View): List<View> = listOf(v) + if (v is ViewGroup) (0 until v.childCount).flatMap { all(v.getChildAt(it)) } else emptyList()
                all(root)
            }
            .filterIsInstance<com.termux.view.textselection.TextSelectionHandleView>()

        val handles = visibleHandles()
        assertEquals(2, handles.size)
        val endHandle = handles.last()
        val viewLoc = IntArray(2)
        view.getLocationInWindow(viewLoc)
        val coverBottomInWindow = viewLoc[1] + view.visibleHeight

        val curX = viewLoc[0] + view.getPointX(6).toFloat()
        val curY = viewLoc[1] + view.getPointY(6).toFloat()
        val wideEndX = viewLoc[0] + view.getPointX(10).toFloat()
        val pastCoverY = coverBottomInWindow + 180f
        endHandle.onTouchEvent(MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, curX, curY, 0))
        endHandle.onTouchEvent(MotionEvent.obtain(t0, t0 + 30, MotionEvent.ACTION_MOVE, wideEndX, pastCoverY, 0))
        draw(view)
        looper.idle()

        // While actively held past cover boundary: selection excludes hidden rows and popup never overlaps KeyBar/IME.
        assertFalse("hidden row must not be selected during drag", view.selectedText.contains("r${maxVisRow + 1}_tok"))
        assertTrue("max visible row included in '${view.selectedText}'", view.selectedText.contains("r${maxVisRow}_tok"))
        for (h in visibleHandles()) {
            val hLoc = IntArray(2)
            h.rootView.getLocationInWindow(hLoc)
            assertTrue("handle bottom ${hLoc[1] + h.rootView.height} <= cover $coverBottomInWindow",
                hLoc[1] + h.rootView.height <= coverBottomInWindow + 1)
        }

        // Release handle -> selection remains strictly within visible rows and popup stays clipped above cover.
        endHandle.onTouchEvent(MotionEvent.obtain(t0, t0 + 60, MotionEvent.ACTION_UP, wideEndX, pastCoverY, 0))
        draw(view)
        looper.idle()
        assertFalse("hidden row excluded after release", view.selectedText.contains("r${maxVisRow + 1}_tok"))
        for (h in visibleHandles()) {
            val hLoc = IntArray(2)
            h.rootView.getLocationInWindow(hLoc)
            assertTrue("handle bottom after lift ${hLoc[1] + h.rootView.height} <= cover $coverBottomInWindow",
                hLoc[1] + h.rootView.height <= coverBottomInWindow + 1)
        }
    }

    @Test fun fingerScrollCrossingCoverResetsStateSoNextTapSendsBalancedMouseAndNoKeyboard() {
        val looper = shadowOf(Looper.getMainLooper())
        var keyboardRequests = 0
        val (view, pty, _) = mountDirect(widthPx = 420, heightPx = 760, textSizePx = 22, onSingleTap = { keyboardRequests++ })
        pty.emit("\u001b[?1000h\u001b[?1006h")
        looper.idle()
        view.setBottomCover(300) // visibleHeight = 460
        draw(view)

        // Finger scroll starts above cover (sets mScrolledWithFinger = true), crosses into cover (cancels), then lifts.
        val t0 = SystemClock.uptimeMillis()
        view.onTouchEvent(MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, 120f, 180f, 0))
        view.onTouchEvent(MotionEvent.obtain(t0, t0 + 20, MotionEvent.ACTION_MOVE, 120f, 280f, 0))
        view.onTouchEvent(MotionEvent.obtain(t0, t0 + 40, MotionEvent.ACTION_MOVE, 120f, view.visibleHeight + 40f, 0))
        view.onTouchEvent(MotionEvent.obtain(t0, t0 + 60, MotionEvent.ACTION_UP, 120f, view.visibleHeight + 60f, 0))
        looper.idleFor(Duration.ofMillis(400))

        // Next visible finger tap MUST send exact balanced SGR mouse press+release and ZERO keyboard requests.
        pty.written.setLength(0)
        keyboardRequests = 0
        val t1 = SystemClock.uptimeMillis()
        val tapX = view.getPointX(3) + 2f
        val tapY = (view.getPointY(4) + view.getPointY(5)) / 2f
        view.onTouchEvent(MotionEvent.obtain(t1, t1, MotionEvent.ACTION_DOWN, tapX, tapY, 0))
        view.onTouchEvent(MotionEvent.obtain(t1, t1 + 30, MotionEvent.ACTION_UP, tapX, tapY, 0))
        looper.idleFor(Duration.ofMillis(400))

        val out = pty.written.toString()
        val presses = Regex("\u001b\\[<0;\\d+;\\d+M").findAll(out).toList()
        val releases = Regex("\u001b\\[<0;\\d+;\\d+m").findAll(out).toList()
        assertEquals("exactly one SGR press in $out", 1, presses.size)
        assertEquals("exactly one SGR release in $out", 1, releases.size)
        assertEquals("balanced press/release cell", presses[0].value.dropLast(1) + "m", releases[0].value)
        assertEquals("no keyboard single-tap request after cover-cancelled finger scroll", 0, keyboardRequests)
    }

    @Test fun legacyWideGridMouseReleaseAndPostLiftMouseFlingCoverAbort() {
        val looper = shadowOf(Looper.getMainLooper())

        // 1. Legacy DEC 1000 (no SGR) on a 260-column kept grid: press col 220, move to col 230 (>223), cross cover.
        val (wideView, widePty, _) = mountDirect(widthPx = 600, heightPx = 760, textSizePx = 22)
        wideView.setFixedGrid(260, 30)
        widePty.emit("\u001b[?1000h\u001b[?1002h\u001b[5;234H")
        looper.idle()
        wideView.setBottomCover(300) // visibleHeight = 460
        // Zoom moderately so cols 215..235 span the viewport comfortably.
        val tz = SystemClock.uptimeMillis()
        fun twoFinger(action: Int, x0: Float, y0: Float, x1: Float, y1: Float): MotionEvent {
            val props = arrayOf(
                MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER },
                MotionEvent.PointerProperties().apply { id = 1; toolType = MotionEvent.TOOL_TYPE_FINGER },
            )
            val coords = arrayOf(
                MotionEvent.PointerCoords().apply { x = x0; y = y0; pressure = 1f; size = 1f },
                MotionEvent.PointerCoords().apply { x = x1; y = y1; pressure = 1f; size = 1f },
            )
            return MotionEvent.obtain(tz, SystemClock.uptimeMillis(), action, 2, props, coords, 0, 0, 1f, 1f, 0, 0, 0, 0)
        }
        wideView.onTouchEvent(twoFinger(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 200f, 150f, 300f, 150f))
        wideView.onTouchEvent(twoFinger(MotionEvent.ACTION_MOVE, 100f, 150f, 400f, 150f))
        wideView.onTouchEvent(twoFinger(MotionEvent.ACTION_UP, 100f, 150f, 400f, 150f))
        wideView.followCursorOnInput()
        draw(wideView)
        val col220X = (wideView.getPointX(219) + wideView.getPointX(220)) / 2f
        val col230X = (wideView.getPointX(229) + wideView.getPointX(230)) / 2f
        val row5Y = (wideView.getPointY(4) + wideView.getPointY(5)) / 2f
        assertTrue("col 220 visible: $col220X", col220X in 1f..(wideView.width - 1f))
        assertTrue("col 230 visible: $col230X", col230X in 1f..(wideView.width - 1f))
        assertTrue("row 5 visible: $row5Y < ${wideView.visibleHeight}", row5Y in 1f..(wideView.visibleHeight - 1f))

        fun mouseEvent(downTime: Long, action: Int, x: Float, y: Float, buttons: Int): MotionEvent {
            val props = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_MOUSE })
            val coords = arrayOf(MotionEvent.PointerCoords().apply { this.x = x; this.y = y; pressure = 1f; size = 1f })
            return MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, 1, props, coords, 0, buttons, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0)
        }

        fun containsSeq(haystack: ByteArray, needle: ByteArray): Boolean =
            (0..(haystack.size - needle.size)).any { i -> needle.indices.all { j -> haystack[i + j] == needle[j] } }
        fun countSeq(haystack: ByteArray, needle: ByteArray): Int =
            (0..(haystack.size - needle.size)).count { i -> needle.indices.all { j -> haystack[i + j] == needle[j] } }
        val expectedPress = byteArrayOf(0x1b, '['.code.toByte(), 'M'.code.toByte(), (32 + 0).toByte(), (32 + 220).toByte(), (32 + 5).toByte())
        val expectedRelease = byteArrayOf(0x1b, '['.code.toByte(), 'M'.code.toByte(), (32 + 3).toByte(), (32 + 220).toByte(), (32 + 5).toByte())

        // 1a. Normal VISIBLE DOWN (col 220) -> MOVE (col 230) -> VISIBLE UP (col 230) without cover crossing: must balance!
        widePty.written.setLength(0)
        widePty.rawWritten.reset()
        val tv = SystemClock.uptimeMillis()
        wideView.onTouchEvent(mouseEvent(tv, MotionEvent.ACTION_DOWN, col220X, row5Y, MotionEvent.BUTTON_PRIMARY))
        wideView.onTouchEvent(mouseEvent(tv, MotionEvent.ACTION_MOVE, col230X, row5Y, MotionEvent.BUTTON_PRIMARY))
        wideView.onTouchEvent(mouseEvent(tv, MotionEvent.ACTION_UP, col230X, row5Y, 0))
        val visibleLegacyBytes = widePty.rawWritten.toByteArray()
        assertEquals("visible legacy press count at col 220", 1, countSeq(visibleLegacyBytes, expectedPress))
        assertEquals("visible legacy release count at col 220 (not dropped at col 230)", 1, countSeq(visibleLegacyBytes, expectedRelease))

        // 1b. Cover-crossing DOWN (col 220) -> MOVE (col 230) -> covered MOVE -> UP: must balance!
        widePty.written.setLength(0)
        widePty.rawWritten.reset()
        val tm = SystemClock.uptimeMillis()
        wideView.onTouchEvent(mouseEvent(tm, MotionEvent.ACTION_DOWN, col220X, row5Y, MotionEvent.BUTTON_PRIMARY))
        wideView.onTouchEvent(mouseEvent(tm, MotionEvent.ACTION_MOVE, col230X, row5Y, MotionEvent.BUTTON_PRIMARY))
        wideView.onTouchEvent(mouseEvent(tm, MotionEvent.ACTION_MOVE, col230X, wideView.visibleHeight + 40f, MotionEvent.BUTTON_PRIMARY))
        wideView.onTouchEvent(mouseEvent(tm, MotionEvent.ACTION_UP, col230X, wideView.visibleHeight + 40f, 0))
        val legacyBytes = widePty.rawWritten.toByteArray()
        assertEquals("cover-crossed legacy press count at col 220", 1, countSeq(legacyBytes, expectedPress))
        assertEquals("cover-crossed legacy release count at col 220", 1, countSeq(legacyBytes, expectedRelease))

        // 1c. Pressed primary stream that enters local selection and receives ACTION_CANCEL: balances release AND restores toolbar!
        widePty.written.setLength(0)
        widePty.rawWritten.reset()
        val ts = SystemClock.uptimeMillis()
        wideView.onTouchEvent(mouseEvent(ts, MotionEvent.ACTION_DOWN, col220X, row5Y, MotionEvent.BUTTON_PRIMARY))
        wideView.startTextSelectionMode(MotionEvent.obtain(ts, ts + 10, MotionEvent.ACTION_DOWN, col220X, row5Y, 0))
        wideView.onTouchEvent(MotionEvent.obtain(ts, ts + 20, MotionEvent.ACTION_MOVE, col220X + 4f, row5Y, 0))
        wideView.onTouchEvent(MotionEvent.obtain(ts, ts + 30, MotionEvent.ACTION_CANCEL, col220X + 4f, row5Y, 0))
        val showToolbarField = TerminalView::class.java.getDeclaredField("mShowFloatingToolbar").apply { isAccessible = true }
        val showToolbarRunnable = showToolbarField.get(wideView) as Runnable
        assertTrue("selection ACTION_CANCEL restores floating toolbar", wideView.handler.hasCallbacks(showToolbarRunnable))
        val selCancelBytes = widePty.rawWritten.toByteArray()
        assertEquals("selection-cancel press count at col 220", 1, countSeq(selCancelBytes, expectedPress))
        assertEquals("selection-cancel balancing release count at col 220", 1, countSeq(selCancelBytes, expectedRelease))
        wideView.stopTextSelectionMode(true)

        // 2. Post-lift mouse-reporting fling: lift stays VISIBLE (y=360 < visibleHeight=400) while cached wheel cell (y=440 > 400) becomes covered!
        val (flingView, flingPty, _) = mountDirect(widthPx = 420, heightPx = 760, textSizePx = 22)
        flingPty.emit("\u001b[?1000h\u001b[?1006h\u001b[1;1H")
        looper.idle()
        flingView.setBottomCover(100) // visibleHeight = 660
        draw(flingView)
        val tf = SystemClock.uptimeMillis()
        flingView.onTouchEvent(MotionEvent.obtain(tf, tf, MotionEvent.ACTION_DOWN, 120f, 520f, 0))
        flingView.onTouchEvent(MotionEvent.obtain(tf, tf + 10, MotionEvent.ACTION_MOVE, 120f, 440f, 0))
        flingView.onTouchEvent(MotionEvent.obtain(tf, tf + 20, MotionEvent.ACTION_UP, 120f, 360f, 0))
        val bytesAtUp = flingPty.written.length
        // Assert NEW wheel bytes emitted strictly AFTER UP and BEFORE cover growth!
        looper.idleFor(Duration.ofMillis(40))
        val bytesAfterPostLiftTick = flingPty.written.length
        assertTrue("post-lift fling emitted new wheel bytes after UP ($bytesAfterPostLiftTick > $bytesAtUp)", bytesAfterPostLiftTick > bytesAtUp)
        // Grow cover to visibleHeight = 400: lift (y=360) stays visible while cached wheel cell (y=440) is now covered!
        flingView.setBottomCover(360)
        val bytesAtCover = flingPty.written.length
        looper.idleFor(Duration.ofMillis(600))
        assertEquals("growing cover over cached wheel cell must abort post-lift fling even when lift stayed visible", bytesAtCover, flingPty.written.length)
    }

    @Test fun twoFingerPinchStopsWhenSecondFingerCrossesCover() {
        val looper = shadowOf(Looper.getMainLooper())
        val (view, _, _) = mountDirect(widthPx = 420, heightPx = 760, textSizePx = 22)
        view.setFixedGrid(120, 40)
        looper.idle()
        view.setBottomCover(300) // visibleHeight = 460
        draw(view)
        val t0 = SystemClock.uptimeMillis()
        fun twoFinger(downTime: Long, action: Int, x0: Float, y0: Float, x1: Float, y1: Float): MotionEvent {
            val props = arrayOf(
                MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER },
                MotionEvent.PointerProperties().apply { id = 1; toolType = MotionEvent.TOOL_TYPE_FINGER },
            )
            val coords = arrayOf(
                MotionEvent.PointerCoords().apply { x = x0; y = y0; pressure = 1f; size = 1f },
                MotionEvent.PointerCoords().apply { x = x1; y = y1; pressure = 1f; size = 1f },
            )
            return MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, 2, props, coords, 0, 0, 1f, 1f, 0, 0, 0, 0)
        }
        view.onTouchEvent(MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, 140f, 180f, 0))
        view.onTouchEvent(twoFinger(t0, MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 140f, 180f, 260f, 240f))
        view.onTouchEvent(twoFinger(t0, MotionEvent.ACTION_MOVE, 140f, 140f, 260f, 340f))
        val scaleBeforeCross = view.contentScale
        // Second finger crosses into cover (y1 = 500 >= visibleHeight 460) while finger 0 stays above cover (y0 = 100).
        view.onTouchEvent(twoFinger(t0, MotionEvent.ACTION_MOVE, 140f, 100f, 260f, 500f))
        view.onTouchEvent(twoFinger(t0, MotionEvent.ACTION_MOVE, 140f, 60f, 260f, 560f))
        assertEquals("pinch zoom must stop once second finger crosses cover", scaleBeforeCross, view.contentScale, 0.001f)
        view.onTouchEvent(MotionEvent.obtain(t0, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, 140f, 60f, 0))

        // Lifting the lower finger then growing cover over its OLD position must NOT cancel the surviving visible upper finger!
        view.setBottomCover(200) // visibleHeight = 560
        draw(view)
        val t1 = SystemClock.uptimeMillis()
        view.onTouchEvent(MotionEvent.obtain(t1, t1, MotionEvent.ACTION_DOWN, 140f, 140f, 0))
        view.onTouchEvent(twoFinger(t1, MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 140f, 140f, 260f, 380f))
        view.onTouchEvent(twoFinger(t1, MotionEvent.ACTION_MOVE, 140f, 140f, 320f, 380f)) // zoomed in so grid can pan
        // Lift lower pointer (index 1, y=380), then grow cover to visibleHeight = 300 (covering old y=380, leaving y=140 visible).
        view.onTouchEvent(twoFinger(t1, MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 140f, 140f, 320f, 380f))
        view.setBottomCover(460) // visibleHeight = 300: old lifted y=380 is covered, surviving finger y=140 is visible!
        val panXBefore = view.contentOffsetX
        val panYBefore = view.contentOffsetY
        view.onTouchEvent(MotionEvent.obtain(t1, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, 80f, 100f, 0))
        assertTrue(
            "surviving visible upper finger must still pan after lower finger lifted and cover grew (panX=$panXBefore->${view.contentOffsetX}, panY=$panYBefore->${view.contentOffsetY})",
            view.contentOffsetX != panXBefore || view.contentOffsetY != panYBefore,
        )
    }

    @Test fun originatingLongPressDragCancelHandleDownAndBackAndCoverGrowthExcludeHiddenRows() {
        val looper = shadowOf(Looper.getMainLooper())
        var copiedText = "sentinel-clipboard"
        val (view, pty, _) = mountDirect(widthPx = 420, heightPx = 760, textSizePx = 22, onCopy = { copiedText = it })
        val rows = view.mEmulator.mRows
        // Emit history lines too so start-handle edge autoscroll can decrement topRow!
        val historyLines = (1..5).joinToString("\r\n") { "h${it}_tok" }
        pty.emit("$historyLines\r\n" + (0 until rows).joinToString("\r\n") { "r${it}_tok" } + "\u001b[1;1H")
        looper.idle()
        view.setBottomCover(340) // visibleHeight = 420
        draw(view)
        val maxVisRow = view.maxVisibleRow
        assertTrue(maxVisRow < rows - 3)
        val showToolbarRunnable = TerminalView::class.java.getDeclaredField("mShowFloatingToolbar").apply { isAccessible = true }.get(view) as Runnable

        // 1. Real long-press -> originating finger drags into covered rows -> ACTION_CANCEL -> clamped & toolbar restored.
        val t0 = SystemClock.uptimeMillis()
        val r5Y = (view.getPointY(5) + view.getPointY(6)) / 2f
        val r5X = view.getPointX(1) + 2f
        view.onTouchEvent(MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, r5X, r5Y, 0))
        looper.idleFor(Duration.ofMillis(600))
        assertTrue("long press started selection", view.isSelectingText)
        view.onTouchEvent(MotionEvent.obtain(t0, t0 + 620, MotionEvent.ACTION_MOVE, view.getPointX(6).toFloat(), view.visibleHeight + 160f, 0))
        draw(view)
        assertFalse("toolbar hidden during drag", view.handler.hasCallbacks(showToolbarRunnable))
        assertFalse("originating drag must not select hidden row", view.selectedText.contains("r${maxVisRow + 1}_tok"))
        assertTrue("originating drag reaches maxVisRow: '${view.selectedText}'", view.selectedText.contains("r${maxVisRow}_tok"))
        view.onTouchEvent(MotionEvent.obtain(t0, t0 + 640, MotionEvent.ACTION_CANCEL, view.getPointX(6).toFloat(), view.visibleHeight + 160f, 0))
        assertTrue("ACTION_CANCEL schedules floating toolbar restoration", view.handler.hasCallbacks(showToolbarRunnable))
        looper.idleFor(Duration.ofMillis(400))
        assertTrue("selection stays active after ACTION_CANCEL", view.isSelectingText)
        assertFalse("hidden row still excluded after ACTION_CANCEL", view.selectedText.contains("r${maxVisRow + 1}_tok"))
        view.stopTextSelectionMode(true)

        // 2. Physical handle drag down to/past cover boundary and BACK UP before lifting preserves capture & updates selection.
        fun allHandles() = android.view.inspector.WindowInspector.getGlobalWindowViews()
            .flatMap { root ->
                fun all(v: View): List<View> = listOf(v) + if (v is ViewGroup) (0 until v.childCount).flatMap { all(v.getChildAt(it)) } else emptyList()
                all(root)
            }
            .filterIsInstance<com.termux.view.textselection.TextSelectionHandleView>()

        val t1 = SystemClock.uptimeMillis()
        view.startTextSelectionMode(MotionEvent.obtain(t1, t1, MotionEvent.ACTION_DOWN, r5X, r5Y, 0))
        draw(view)
        looper.idle()
        val endHandle = allHandles().last()
        val viewLoc = IntArray(2)
        view.getLocationInWindow(viewLoc)
        val coverBottomInWindow = viewLoc[1] + view.visibleHeight
        val startX = viewLoc[0] + view.getPointX(6).toFloat()
        val startY = viewLoc[1] + view.getPointY(6).toFloat()
        val wideX = viewLoc[0] + view.getPointX(10).toFloat()
        endHandle.onTouchEvent(MotionEvent.obtain(t1, t1, MotionEvent.ACTION_DOWN, startX, startY, 0))
        endHandle.onTouchEvent(MotionEvent.obtain(t1, t1 + 20, MotionEvent.ACTION_MOVE, wideX, coverBottomInWindow + 120f, 0))
        draw(view)
        assertTrue("handle retains drag capture at/past exact cover boundary", endHandle.isDragging && endHandle.isShowing)
        assertTrue(view.selectedText.contains("r${maxVisRow}_tok"))
        assertFalse(view.selectedText.contains("r${maxVisRow + 1}_tok"))
        // Drag back UP to row 7 before lifting -> selection follows back up cleanly!
        val row7Y = viewLoc[1] + view.getPointY(8).toFloat()
        endHandle.onTouchEvent(MotionEvent.obtain(t1, t1 + 40, MotionEvent.ACTION_MOVE, wideX, row7Y, 0))
        endHandle.onTouchEvent(MotionEvent.obtain(t1, t1 + 60, MotionEvent.ACTION_UP, wideX, row7Y, 0))
        draw(view)
        assertTrue("dragged back to r7_tok: '${view.selectedText}'", view.selectedText.contains("r7_tok"))
        assertFalse("row 8 no longer selected after dragging back up", view.selectedText.contains("r8_tok"))
        view.stopTextSelectionMode(true)

        // 3a. Partly clipped selection (rows 5..18, cover grows so maxVisRow < 18) -> Copy yields EXACT visible prefix!
        view.setBottomCover(0)
        draw(view)
        val t2 = SystemClock.uptimeMillis()
        val deepRow = rows - 2
        view.startTextSelectionMode(MotionEvent.obtain(t2, t2, MotionEvent.ACTION_DOWN, r5X, r5Y, 0))
        draw(view)
        looper.idle()
        val partEndHandle = allHandles().last()
        val pStartX = viewLoc[0] + view.getPointX(6).toFloat()
        val pStartY = viewLoc[1] + view.getPointY(6).toFloat()
        val pDeepY = viewLoc[1] + view.getPointY(deepRow + 1).toFloat()
        partEndHandle.onTouchEvent(MotionEvent.obtain(t2, t2, MotionEvent.ACTION_DOWN, pStartX, pStartY, 0))
        partEndHandle.onTouchEvent(MotionEvent.obtain(t2, t2 + 20, MotionEvent.ACTION_MOVE, wideX, pDeepY, 0))
        draw(view)
        assertTrue(view.selectedText.contains("r${deepRow}_tok"))
        // Grow cover so deepRow is hidden while row 5 remains visible!
        view.setBottomCover(420)
        draw(view)
        partEndHandle.onTouchEvent(MotionEvent.obtain(t2, t2 + 40, MotionEvent.ACTION_UP, wideX, pDeepY, 0))
        draw(view)
        val clippedMaxRow = view.maxVisibleRow
        val expectedClipped = (5..clippedMaxRow).joinToString("\n") { "r${it}_tok" }
        val ctrlField = TerminalView::class.java.getDeclaredField("mTextSelectionCursorController").apply { isAccessible = true }
        val ctrlPart = ctrlField.get(view) as com.termux.view.textselection.TextSelectionCursorController
        val modePart = ctrlPart.actionMode!!
        val cbPart = modePart.javaClass.getDeclaredField("mCallback").apply { isAccessible = true }.get(modePart) as android.view.ActionMode.Callback
        cbPart.onActionItemClicked(modePart, modePart.menu.findItem(ctrlPart.ACTION_COPY))
        assertEquals("partly clipped selection must copy exact visible prefix", expectedClipped, copiedText)

        // 3b. Entirely covered selection (single deepRow, cover grows over BOTH endpoints) -> Copy disabled & clipboard UNCHANGED (no invented line!).
        copiedText = "sentinel-clipboard"
        view.setBottomCover(0)
        draw(view)
        val t3 = SystemClock.uptimeMillis()
        val deepY = (view.getPointY(deepRow) + view.getPointY(deepRow + 1)) / 2f
        view.startTextSelectionMode(MotionEvent.obtain(t3, t3, MotionEvent.ACTION_DOWN, view.getPointX(1) + 2f, deepY, 0))
        draw(view)
        looper.idle()
        assertEquals("r${deepRow}_tok", view.selectedText)
        val deepEndHandle = allHandles().last()
        val deepHandleX = viewLoc[0] + view.getPointX(8).toFloat()
        val deepHandleY = viewLoc[1] + view.getPointY(deepRow + 1).toFloat()
        deepEndHandle.onTouchEvent(MotionEvent.obtain(t3, t3, MotionEvent.ACTION_DOWN, deepHandleX, deepHandleY, 0))
        view.setBottomCover(420)
        draw(view)
        deepEndHandle.onTouchEvent(MotionEvent.obtain(t3, t3 + 20, MotionEvent.ACTION_MOVE, deepHandleX, deepHandleY, 0))
        deepEndHandle.onTouchEvent(MotionEvent.obtain(t3, t3 + 40, MotionEvent.ACTION_UP, deepHandleX, deepHandleY, 0))
        draw(view)
        assertEquals("entirely covered selection must yield empty string, not an unrelated line", "", view.selectedText)
        val ctrlFull = ctrlField.get(view) as com.termux.view.textselection.TextSelectionCursorController
        val modeFull = ctrlFull.actionMode!!
        val cbFull = modeFull.javaClass.getDeclaredField("mCallback").apply { isAccessible = true }.get(modeFull) as android.view.ActionMode.Callback
        cbFull.onPrepareActionMode(modeFull, modeFull.menu)
        val copyItemFull = modeFull.menu.findItem(ctrlFull.ACTION_COPY)
        assertFalse("Copy must be disabled when entire selection is covered", copyItemFull.isEnabled)
        cbFull.onActionItemClicked(modeFull, copyItemFull)
        assertEquals("clipboard must remain unchanged when entire selection is covered", "sentinel-clipboard", copiedText)

        // 4. Start-handle edge autoscroll (topRow--) with stationary end at prior visible boundary -> re-clamps end so newly hidden row is excluded!
        view.setBottomCover(340) // visibleHeight = 420
        draw(view)
        val priorMaxRow = view.maxVisibleRow
        val t4 = SystemClock.uptimeMillis()
        val r2Y = (view.getPointY(2) + view.getPointY(3)) / 2f
        view.startTextSelectionMode(MotionEvent.obtain(t4, t4, MotionEvent.ACTION_DOWN, view.getPointX(1) + 2f, r2Y, 0))
        draw(view)
        looper.idle()
        // Move end handle to priorMaxRow (exact bottom visible boundary).
        val autoEnd = allHandles().last()
        val r2EndX = viewLoc[0] + view.getPointX(6).toFloat()
        val r2EndY = viewLoc[1] + view.getPointY(3).toFloat()
        val priorBottomY = viewLoc[1] + view.getPointY(priorMaxRow + 1).toFloat()
        autoEnd.onTouchEvent(MotionEvent.obtain(t4, t4, MotionEvent.ACTION_DOWN, r2EndX, r2EndY, 0))
        autoEnd.onTouchEvent(MotionEvent.obtain(t4, t4 + 15, MotionEvent.ACTION_MOVE, wideX, priorBottomY, 0))
        autoEnd.onTouchEvent(MotionEvent.obtain(t4, t4 + 30, MotionEvent.ACTION_UP, wideX, priorBottomY, 0))
        draw(view)
        assertTrue(view.selectedText.contains("r${priorMaxRow}_tok"))

        // Now drag start handle UP to topRow (row 0) -> triggers edge autoscroll (topRow becomes -1), pushing priorMaxRow behind cover!
        val autoStart = allHandles().first()
        val sStartX = viewLoc[0] + view.getPointX(0).toFloat()
        val sStartY = viewLoc[1] + view.getPointY(3).toFloat()
        val topEdgeY = viewLoc[1] + view.getPointY(0).toFloat()
        autoStart.onTouchEvent(MotionEvent.obtain(t4, t4 + 40, MotionEvent.ACTION_DOWN, sStartX, sStartY, 0))
        autoStart.onTouchEvent(MotionEvent.obtain(t4, t4 + 55, MotionEvent.ACTION_MOVE, sStartX, topEdgeY, 0))
        autoStart.onTouchEvent(MotionEvent.obtain(t4, t4 + 70, MotionEvent.ACTION_UP, sStartX, topEdgeY, 0))
        draw(view)
        assertTrue("start-handle edge drag scrolled topRow negative: ${view.topRow}", view.topRow < 0)
        assertFalse("stationary end at priorMaxRow must be clipped after autoscroll pushed it under cover", view.selectedText.contains("r${priorMaxRow}_tok"))
        assertTrue("newly visible bottom row remains selected", view.selectedText.contains("r${view.maxVisibleRow}_tok"))
    }

    @Test fun raisedKeyBarIsInertUnderCoveringPageAndResumesWhenUncovered() {
        val pty = RecordingPty()
        val keys = mutableListOf<TerminalKey>()
        var pastes = 0
        var keyboardClicks = 0
        var covered by mutableStateOf(true)
        val compose = ComposeState()
        var termView: TerminalView? = null

        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Box(Modifier.width(400.dp).height(700.dp)) {
                    TerminalChrome(
                        title = "covered-keybar",
                        phase = PaneController.Phase.Live,
                        ctrl = false,
                        onTakeBack = {},
                        onKey = { keys += it; pty.write((it.bytes ?: "k").toByteArray(), 0, 1) },
                        onCtrl = {},
                        onPaste = { pastes++ },
                        onKeyboard = { keyboardClicks++ },
                        compose = compose,
                        covered = covered,
                        onBottomCover = { termView?.setBottomCover(it) },
                        overlay = {
                            if (covered) {
                                Box(Modifier.fillMaxSize().testTag("covering-page"))
                            }
                        },
                    ) { modifier ->
                        AndroidView(
                            modifier = modifier.testTag("terminal"),
                            factory = { ctx ->
                                TerminalView(ctx, null).apply {
                                    termView = this
                                    setTextSize(22)
                                    setTerminalViewClient(stubClient<TerminalViewClient> { n, _ -> if (n == "isTerminalViewSelected") true else null })
                                    attachSession(TerminalSession(pty, 500, stubClient()))
                                }
                            },
                        )
                    }
                }
            }
        }
        rule.waitForIdle()
        rule.runOnIdle { pty.emit("\u001b[?1000h" + (1..30).joinToString("\r\n") { "bg $it" }) }
        dispatchIme(navBottom = 0, imeBottom = 260)

        val bar = rule.onNodeWithTag("keybar").getBoundsInRoot()
        val d = rule.density.density
        val barTopPx = bar.top.value * d
        val barBotPx = bar.bottom.value * d
        val barLeftPx = bar.left.value * d
        val barWidthPx = (bar.right - bar.left).value * d

        // Physically tap Esc (top-left), Paste (top-right), Keyboard (bottom-left), and Text (bottom-2nd) while covered.
        val root = rule.activity.window.decorView
        fun tapRoot(x: Float, y: Float) {
            val t = SystemClock.uptimeMillis()
            rule.runOnIdle {
                root.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0))
                root.dispatchTouchEvent(MotionEvent.obtain(t, t + 25, MotionEvent.ACTION_UP, x, y, 0))
            }
            rule.waitForIdle()
        }
        val row1Y = barTopPx + (barBotPx - barTopPx) * 0.28f
        val row2Y = barTopPx + (barBotPx - barTopPx) * 0.72f
        tapRoot(barLeftPx + barWidthPx * 0.08f, row1Y) // Esc
        tapRoot(barLeftPx + barWidthPx * 0.92f, row1Y) // Paste
        tapRoot(barLeftPx + barWidthPx * 0.08f, row2Y) // Keyboard
        tapRoot(barLeftPx + barWidthPx * 0.22f, row2Y) // Text

        assertEquals("covered KeyBar must send zero keys", emptyList<TerminalKey>(), keys)
        assertEquals("covered KeyBar must send zero PTY/mouse bytes", "", pty.written.toString())
        assertEquals("covered KeyBar must not trigger paste", 0, pastes)
        assertEquals("covered KeyBar must not trigger keyboard focus", 0, keyboardClicks)
        assertFalse("covered KeyBar must not open Compose/Text", compose.open)

        // Uncover (page hidden) -> raised KeyBar resumes normal terminal input.
        covered = false
        rule.waitForIdle()
        tapRoot(barLeftPx + barWidthPx * 0.08f, row1Y) // Esc
        assertEquals(listOf(TerminalKey.ESC), keys)
    }

    @Test fun whollyCoveredStartEndAndOriginatingDragsDoNotInventTextUntilCrossingVisible() {
        val looper = shadowOf(Looper.getMainLooper())
        var copiedText = "sentinel-clip"
        val (view, pty, _) = mountDirect(widthPx = 420, heightPx = 760, textSizePx = 22, onCopy = { copiedText = it })
        val rows = view.mEmulator.mRows
        pty.emit((0 until rows).joinToString("\r\n") { "r${it}_tok" } + "\u001b[1;1H")
        looper.idle()
        draw(view)
        val deepRow = rows - 2
        val viewLoc = IntArray(2)
        view.getLocationInWindow(viewLoc)
        val ctrlField = TerminalView::class.java.getDeclaredField("mTextSelectionCursorController").apply { isAccessible = true }

        fun allHandles() = android.view.inspector.WindowInspector.getGlobalWindowViews()
            .flatMap { root ->
                fun all(v: View): List<View> = listOf(v) + if (v is ViewGroup) (0 until v.childCount).flatMap { all(v.getChildAt(it)) } else emptyList()
                all(root)
            }
            .filterIsInstance<com.termux.view.textselection.TextSelectionHandleView>()

        fun invokeCopy(): Boolean {
            val ctrl = ctrlField.get(view) as com.termux.view.textselection.TextSelectionCursorController
            val mode = ctrl.actionMode!!
            val cb = mode.javaClass.getDeclaredField("mCallback").apply { isAccessible = true }.get(mode) as android.view.ActionMode.Callback
            cb.onPrepareActionMode(mode, mode.menu)
            val item = mode.menu.findItem(ctrl.ACTION_COPY)
            val enabled = item.isEnabled
            cb.onActionItemClicked(mode, item)
            return enabled
        }

        // Case A: START handle stays below newly grown cover aligned to a cell bottom -> must NOT invent visible row, then crosses UP -> visible intersection!
        val t0 = SystemClock.uptimeMillis()
        val deepY = (view.getPointY(deepRow) + view.getPointY(deepRow + 1)) / 2f
        view.startTextSelectionMode(MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, view.getPointX(1) + 2f, deepY, 0))
        draw(view)
        looper.idle()
        val startHandle = allHandles().first()
        val startDownX = viewLoc[0] + view.getPointX(0).toFloat()
        val startDownY = viewLoc[1] + view.getPointY(deepRow + 1).toFloat()
        startHandle.onTouchEvent(MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, startDownX, startDownY, 0))
        // Align cover bottom exactly with row 14 bottom so visibleHeight == getPointY(15)!
        val exactCover = view.height - view.getPointY(15)
        view.setBottomCover(exactCover)
        draw(view)
        val maxVisRow = view.maxVisibleRow
        assertTrue(deepRow > maxVisRow)
        // Move start handle to 1 px below cell-aligned cover (within half-cell snap window) AND deeper below cover ->
        // selection MUST stay empty (NO invented visible row!) and Copy disabled without dismissing mid-drag.
        val onePxBelowCoverY = viewLoc[1] + view.visibleHeight + 1f
        startHandle.onTouchEvent(MotionEvent.obtain(t0, t0 + 10, MotionEvent.ACTION_MOVE, startDownX, onePxBelowCoverY, 0))
        draw(view)
        assertEquals("START drag 1 px below cell-aligned cover must not invent text", "", view.selectedText)
        run {
            val ctrl = ctrlField.get(view) as com.termux.view.textselection.TextSelectionCursorController
            val mode = ctrl.actionMode!!
            val cb = mode.javaClass.getDeclaredField("mCallback").apply { isAccessible = true }.get(mode) as android.view.ActionMode.Callback
            cb.onPrepareActionMode(mode, mode.menu)
            assertFalse("Copy disabled 1 px below cell-aligned cover", mode.menu.findItem(ctrl.ACTION_COPY).isEnabled)
        }
        val stillCoveredY = viewLoc[1] + view.visibleHeight + 90f
        startHandle.onTouchEvent(MotionEvent.obtain(t0, t0 + 20, MotionEvent.ACTION_MOVE, startDownX, stillCoveredY, 0))
        draw(view)
        assertEquals("START drag staying under cover must not invent text", "", view.selectedText)
        // Cross back UP into visible row 6 -> visible intersection is rows 6..maxVisRow!
        val row6Y = viewLoc[1] + view.getPointY(7).toFloat()
        startHandle.onTouchEvent(MotionEvent.obtain(t0, t0 + 40, MotionEvent.ACTION_MOVE, startDownX, row6Y, 0))
        startHandle.onTouchEvent(MotionEvent.obtain(t0, t0 + 60, MotionEvent.ACTION_UP, startDownX, row6Y, 0))
        draw(view)
        val expectedA = (6..maxVisRow).joinToString("\n") { "r${it}_tok" }
        assertEquals(expectedA, view.selectedText)
        assertTrue(invokeCopy())
        assertEquals(expectedA, copiedText)

        // Case B: END handle stays below cover -> unchanged clipboard sentinel!
        copiedText = "sentinel-clip"
        view.setBottomCover(0)
        draw(view)
        val t1 = SystemClock.uptimeMillis()
        view.startTextSelectionMode(MotionEvent.obtain(t1, t1, MotionEvent.ACTION_DOWN, view.getPointX(1) + 2f, deepY, 0))
        draw(view)
        looper.idle()
        val endHandle = allHandles().last()
        val endDownX = viewLoc[0] + view.getPointX(7).toFloat()
        endHandle.onTouchEvent(MotionEvent.obtain(t1, t1, MotionEvent.ACTION_DOWN, endDownX, startDownY, 0))
        view.setBottomCover(exactCover)
        draw(view)
        endHandle.onTouchEvent(MotionEvent.obtain(t1, t1 + 20, MotionEvent.ACTION_MOVE, endDownX, stillCoveredY, 0))
        endHandle.onTouchEvent(MotionEvent.obtain(t1, t1 + 40, MotionEvent.ACTION_UP, endDownX, stillCoveredY, 0))
        draw(view)
        assertEquals("", view.selectedText)
        assertFalse(invokeCopy())
        assertEquals("sentinel-clip", copiedText)

        // Case C: Originating long-press finger stays below newly grown cover -> unchanged sentinel, then crosses UP -> visible intersection!
        copiedText = "sentinel-clip"
        view.setBottomCover(0)
        draw(view)
        val t2 = SystemClock.uptimeMillis()
        view.onTouchEvent(MotionEvent.obtain(t2, t2, MotionEvent.ACTION_DOWN, view.getPointX(1) + 2f, deepY, 0))
        looper.idleFor(Duration.ofMillis(600))
        assertTrue(view.isSelectingText)
        view.setBottomCover(exactCover)
        draw(view)
        // Finger moves while staying under cover -> selection stays empty!
        view.onTouchEvent(MotionEvent.obtain(t2, t2 + 620, MotionEvent.ACTION_MOVE, view.getPointX(2).toFloat(), view.visibleHeight + 90f, 0))
        draw(view)
        assertEquals("originating finger staying under cover must not invent text", "", view.selectedText)
        // Cross UP into visible row 6 -> visible intersection rows 6..maxVisRow!
        val r6MidY = (view.getPointY(6) + view.getPointY(7)) / 2f
        view.onTouchEvent(MotionEvent.obtain(t2, t2 + 640, MotionEvent.ACTION_MOVE, view.getPointX(1) + 2f, r6MidY, 0))
        view.onTouchEvent(MotionEvent.obtain(t2, t2 + 660, MotionEvent.ACTION_UP, view.getPointX(1) + 2f, r6MidY, 0))
        draw(view)
        assertEquals(expectedA, view.selectedText)
        assertTrue(invokeCopy())
        assertEquals(expectedA, copiedText)
    }

    @Test fun fullCoverZeroVisibleHeightAndCoveredUrlGateAllSelectionActions() {
        val looper = shadowOf(Looper.getMainLooper())
        var copiedText = "sentinel-clip"
        val openedLinks = mutableListOf<String>()
        val (view, pty, _) = mountDirect(
            widthPx = 420,
            heightPx = 760,
            textSizePx = 22,
            onLink = { openedLinks += it },
            onCopy = { copiedText = it },
        )
        val rows = view.mEmulator.mRows
        val lines = (0 until rows).map { i -> if (i == rows - 2) "https://covered.example/p" else "row${i}_word" }
        pty.emit(lines.joinToString("\r\n") + "\u001b[1;1H")
        looper.idle()
        draw(view)
        val ctrlField = TerminalView::class.java.getDeclaredField("mTextSelectionCursorController").apply { isAccessible = true }

        // 1. Select row 0 and apply FULL cover (visibleHeight == 0) -> maxVisibleRow < topRow, Copy disabled, clipboard unchanged!
        val t0 = SystemClock.uptimeMillis()
        val r0Y = (view.getPointY(0) + view.getPointY(1)) / 2f
        view.startTextSelectionMode(MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, view.getPointX(1) + 2f, r0Y, 0))
        draw(view)
        assertEquals("row0_word", view.selectedText)
        view.setBottomCover(view.height) // visibleHeight == 0
        draw(view)
        assertTrue("full cover yields maxVisibleRow < topRow: ${view.maxVisibleRow}", view.maxVisibleRow < view.topRow)
        assertEquals("full cover yields empty selectedText even on row 0", "", view.selectedText)
        val ctrl0 = ctrlField.get(view) as com.termux.view.textselection.TextSelectionCursorController
        val mode0 = ctrl0.actionMode!!
        val cb0 = mode0.javaClass.getDeclaredField("mCallback").apply { isAccessible = true }.get(mode0) as android.view.ActionMode.Callback
        cb0.onPrepareActionMode(mode0, mode0.menu)
        assertFalse(mode0.menu.findItem(ctrl0.ACTION_COPY).isEnabled)
        cb0.onActionItemClicked(mode0, mode0.menu.findItem(ctrl0.ACTION_COPY))
        assertEquals("sentinel-clip", copiedText)

        // 2. Select URL, verify link actions present when visible, then cover the URL -> Open link & Copy link both gated!
        view.setBottomCover(0)
        draw(view)
        val urlRow = rows - 2
        val urlY = (view.getPointY(urlRow) + view.getPointY(urlRow + 1)) / 2f
        val t1 = SystemClock.uptimeMillis()
        view.startTextSelectionMode(MotionEvent.obtain(t1, t1, MotionEvent.ACTION_DOWN, view.getPointX(3) + 2f, urlY, 0))
        draw(view)
        val ctrl1 = ctrlField.get(view) as com.termux.view.textselection.TextSelectionCursorController
        val mode1 = ctrl1.actionMode!!
        val cb1 = mode1.javaClass.getDeclaredField("mCallback").apply { isAccessible = true }.get(mode1) as android.view.ActionMode.Callback
        val openItem = mode1.menu.findItem(ctrl1.ACTION_OPEN_LINK)
        val copyLinkItem = mode1.menu.findItem(ctrl1.ACTION_COPY_LINK)
        assertNotNull("Open link offered while URL visible", openItem)
        assertNotNull("Copy link offered while URL visible", copyLinkItem)

        // Cover the URL row -> onPrepareActionMode removes link items AND invoking saved items is a no-op!
        view.setBottomCover(420)
        draw(view)
        cb1.onPrepareActionMode(mode1, mode1.menu)
        assertEquals(null, mode1.menu.findItem(ctrl1.ACTION_OPEN_LINK))
        assertEquals(null, mode1.menu.findItem(ctrl1.ACTION_COPY_LINK))
        cb1.onActionItemClicked(mode1, copyLinkItem)
        assertEquals("covered Copy link must not overwrite clipboard", "sentinel-clip", copiedText)
        assertEquals("covered Copy link must not open link", emptyList<String>(), openedLinks)

        // Re-select covered URL scenario for Open link direct invocation too.
        view.setBottomCover(0)
        draw(view)
        view.startTextSelectionMode(MotionEvent.obtain(t1, t1 + 20, MotionEvent.ACTION_DOWN, view.getPointX(3) + 2f, urlY, 0))
        draw(view)
        val mode2 = ctrl1.actionMode!!
        val cb2 = mode2.javaClass.getDeclaredField("mCallback").apply { isAccessible = true }.get(mode2) as android.view.ActionMode.Callback
        val openItem2 = mode2.menu.findItem(ctrl1.ACTION_OPEN_LINK)!!
        view.setBottomCover(420)
        draw(view)
        cb2.onActionItemClicked(mode2, openItem2)
        assertEquals("covered Open link must not open link", emptyList<String>(), openedLinks)
        assertEquals("sentinel-clip", copiedText)
    }

    @Test fun temporaryCoverPreservesStationaryAnchorAndPartialBottomRowRejectsFreshLongPress() {
        val looper = shadowOf(Looper.getMainLooper())
        val (view, pty, _) = mountDirect(widthPx = 420, heightPx = 760, textSizePx = 22)
        val rows = view.mEmulator.mRows
        pty.emit((0 until rows).joinToString("\r\n") { "line${it}_abc" } + "\u001b[1;1H")
        looper.idle()
        draw(view)
        val viewLoc = IntArray(2)
        view.getLocationInWindow(viewLoc)

        fun allHandles() = android.view.inspector.WindowInspector.getGlobalWindowViews()
            .flatMap { root ->
                fun all(v: View): List<View> = listOf(v) + if (v is ViewGroup) (0 until v.childCount).flatMap { all(v.getChildAt(it)) } else emptyList()
                all(root)
            }
            .filterIsInstance<com.termux.view.textselection.TextSelectionHandleView>()

        // 1. Select line5..line18, drag START handle slightly while a temporary cover hides lines 15..18, then shrink cover before lift -> line18 restored!
        val t0 = SystemClock.uptimeMillis()
        val r5Y = (view.getPointY(5) + view.getPointY(6)) / 2f
        view.startTextSelectionMode(MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, view.getPointX(1) + 2f, r5Y, 0))
        draw(view)
        looper.idle()
        val endH = allHandles().last()
        val r18Y = viewLoc[1] + view.getPointY(19).toFloat()
        val endX = viewLoc[0] + view.getPointX(12).toFloat()
        endH.onTouchEvent(MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, viewLoc[0] + view.getPointX(9).toFloat(), viewLoc[1] + view.getPointY(6).toFloat(), 0))
        endH.onTouchEvent(MotionEvent.obtain(t0, t0 + 15, MotionEvent.ACTION_MOVE, endX, r18Y, 0))
        endH.onTouchEvent(MotionEvent.obtain(t0, t0 + 30, MotionEvent.ACTION_UP, endX, r18Y, 0))
        draw(view)
        assertTrue(view.selectedText.contains("line18_abc"))

        val startH = allHandles().first()
        val startX = viewLoc[0] + view.getPointX(0).toFloat()
        startH.onTouchEvent(MotionEvent.obtain(t0, t0 + 40, MotionEvent.ACTION_DOWN, startX, viewLoc[1] + view.getPointY(6).toFloat(), 0))
        view.setBottomCover(420) // temporarily hides line18_abc
        draw(view)
        startH.onTouchEvent(MotionEvent.obtain(t0, t0 + 55, MotionEvent.ACTION_MOVE, startX, viewLoc[1] + view.getPointY(5).toFloat(), 0))
        draw(view)
        assertFalse("line18 hidden while cover active", view.selectedText.contains("line18_abc"))
        assertTrue("line4 added while dragging start handle", view.selectedText.contains("line4_abc"))
        // Cover shrinks back before lift -> stationary logical anchor line18_abc is STILL intact!
        view.setBottomCover(0)
        draw(view)
        startH.onTouchEvent(MotionEvent.obtain(t0, t0 + 70, MotionEvent.ACTION_UP, startX, viewLoc[1] + view.getPointY(5).toFloat(), 0))
        draw(view)
        assertTrue("stationary anchor line18_abc preserved after temporary cover shrank", view.selectedText.contains("line18_abc"))
        view.stopTextSelectionMode(true)

        // 2. Fresh long press in a PARTIALLY visible bottom row (above visibleHeight, below last full row) is rejected (does NOT clamp to previous word).
        val partialRow = 12
        val partialTop = view.getPointY(partialRow)
        val partialBottom = view.getPointY(partialRow + 1)
        val midPartial = (partialTop + partialBottom) / 2
        view.setBottomCover(view.height - midPartial) // visibleHeight cuts right through partialRow!
        draw(view)
        assertEquals(partialRow - 1, view.maxVisibleRow)
        val t1 = SystemClock.uptimeMillis()
        val tapPartialY = partialTop + 2f
        assertTrue(tapPartialY < view.visibleHeight)
        view.onTouchEvent(MotionEvent.obtain(t1, t1, MotionEvent.ACTION_DOWN, view.getPointX(2).toFloat(), tapPartialY, 0))
        looper.idleFor(Duration.ofMillis(600))
        assertFalse("fresh long press on partially obscured bottom row must not select previous row", view.isSelectingText)
    }

    @Test fun hardwareWheelTicksUseCurrentCoordsAndLegacyDragHasSingleTrackedPath() {
        val looper = shadowOf(Looper.getMainLooper())

        // 1. Two independent hardware ACTION_SCROLL ticks sharing downTime across cover growth -> second visible tick NOT dropped!
        val (wView, wPty, _) = mountDirect(widthPx = 420, heightPx = 760, textSizePx = 22)
        wPty.emit("\u001b[?1000h\u001b[?1006h\u001b[1;1H")
        looper.idle()
        wView.setBottomCover(100) // visibleHeight = 660
        draw(wView)
        fun wheelEvent(downTime: Long, y: Float): MotionEvent {
            val props = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_MOUSE })
            val coords = arrayOf(MotionEvent.PointerCoords().apply {
                x = 120f; this.y = y; setAxisValue(MotionEvent.AXIS_VSCROLL, 1f)
            })
            return MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_SCROLL, 1, props, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0)
        }
        val sharedDown = SystemClock.uptimeMillis()
        assertTrue(wView.onGenericMotionEvent(wheelEvent(sharedDown, 440f)))
        // Grow cover so y=440 is covered while y=360 remains visible!
        wView.setBottomCover(360) // visibleHeight = 400
        draw(wView)
        wPty.written.setLength(0)
        val expectedRow360 = wView.getColumnAndRow(MotionEvent.obtain(sharedDown, sharedDown, MotionEvent.ACTION_DOWN, 120f, 360f, 0), false)[1] + 1
        assertTrue(wView.onGenericMotionEvent(wheelEvent(sharedDown, 360f)))
        val outWheel = wPty.written.toString()
        assertTrue("second hardware wheel tick must emit at y=360 row $expectedRow360, got '$outWheel'",
            Regex("\u001b\\[<64;\\d+;$expectedRow360[Mm]").containsMatchIn(outWheel))

        // 2. Legacy drag reporting (DEC 1000 + DEC 1002, no SGR): invalid col 230 DOWN sends 0 bytes even after moving back to col 220;
        //    valid col 220 DOWN -> MOVE to col 221 -> UP sends exact 1 press + 1 drag (no duplicate!) + 1 release!
        val (mView, mPty, _) = mountDirect(widthPx = 600, heightPx = 760, textSizePx = 22)
        mView.setFixedGrid(260, 30)
        mPty.emit("\u001b[?1000h\u001b[?1002h\u001b[5;234H")
        looper.idle()
        val tz = SystemClock.uptimeMillis()
        fun twoFinger(action: Int, x0: Float, x1: Float): MotionEvent {
            val props = arrayOf(
                MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER },
                MotionEvent.PointerProperties().apply { id = 1; toolType = MotionEvent.TOOL_TYPE_FINGER },
            )
            val coords = arrayOf(
                MotionEvent.PointerCoords().apply { x = x0; y = 150f; pressure = 1f; size = 1f },
                MotionEvent.PointerCoords().apply { x = x1; y = 150f; pressure = 1f; size = 1f },
            )
            return MotionEvent.obtain(tz, SystemClock.uptimeMillis(), action, 2, props, coords, 0, 0, 1f, 1f, 0, 0, 0, 0)
        }
        mView.onTouchEvent(twoFinger(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 200f, 300f))
        mView.onTouchEvent(twoFinger(MotionEvent.ACTION_MOVE, 100f, 400f))
        mView.onTouchEvent(twoFinger(MotionEvent.ACTION_UP, 100f, 400f))
        mView.followCursorOnInput()
        draw(mView)
        fun mouseEvent(downTime: Long, action: Int, x: Float, y: Float, buttons: Int): MotionEvent {
            val props = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_MOUSE })
            val coords = arrayOf(MotionEvent.PointerCoords().apply { this.x = x; this.y = y; pressure = 1f; size = 1f })
            return MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, 1, props, coords, 0, buttons, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0)
        }
        val col220X = (mView.getPointX(219) + mView.getPointX(220)) / 2f
        val col221X = (mView.getPointX(220) + mView.getPointX(221)) / 2f
        val col230X = (mView.getPointX(229) + mView.getPointX(230)) / 2f
        val row5Y = (mView.getPointY(4) + mView.getPointY(5)) / 2f

        // 2a. Fast vertical physical mouse drag starting on invalid col 230 -> MOVE down -> UP: ZERO bytes (no orphan drag, release, or wheel fling!).
        mPty.rawWritten.reset()
        val ti = SystemClock.uptimeMillis()
        mView.onTouchEvent(mouseEvent(ti, MotionEvent.ACTION_DOWN, col230X, row5Y, MotionEvent.BUTTON_PRIMARY))
        mView.onTouchEvent(mouseEvent(ti, MotionEvent.ACTION_MOVE, col220X, row5Y + 120f, MotionEvent.BUTTON_PRIMARY))
        mView.onTouchEvent(mouseEvent(ti, MotionEvent.ACTION_UP, col220X, row5Y + 240f, 0))
        looper.idleFor(Duration.ofMillis(600))
        assertEquals("fast vertical invalid legacy mouse drag must emit zero bytes (no wheel fling)", 0, mPty.rawWritten.toByteArray().size)

        // 2b. Fast vertical physical mouse drag starting on valid col 220 -> MOVE to col 221/row 10 -> UP: exact 1 press + 1 drag + 1 release (18 bytes, zero wheel fling!).
        mPty.rawWritten.reset()
        val tv = SystemClock.uptimeMillis()
        val row10Y = (mView.getPointY(9) + mView.getPointY(10)) / 2f
        mView.onTouchEvent(mouseEvent(tv, MotionEvent.ACTION_DOWN, col220X, row5Y, MotionEvent.BUTTON_PRIMARY))
        mView.onTouchEvent(mouseEvent(tv, MotionEvent.ACTION_MOVE, col221X, row10Y, MotionEvent.BUTTON_PRIMARY))
        mView.onTouchEvent(mouseEvent(tv, MotionEvent.ACTION_UP, col221X, row10Y, 0))
        looper.idleFor(Duration.ofMillis(600))
        val valid = mPty.rawWritten.toByteArray()
        val expected = byteArrayOf(
            0x1b, '['.code.toByte(), 'M'.code.toByte(), (32 + 0).toByte(), (32 + 220).toByte(), (32 + 5).toByte(),
            0x1b, '['.code.toByte(), 'M'.code.toByte(), (32 + 32).toByte(), (32 + 221).toByte(), (32 + 10).toByte(),
            0x1b, '['.code.toByte(), 'M'.code.toByte(), (32 + 3).toByte(), (32 + 221).toByte(), (32 + 10).toByte(),
        )
        assertTrue("exact single press+drag+release with zero wheel fling expected ${expected.contentToString()} got ${valid.contentToString()}", expected.contentEquals(valid))
    }

    @Test fun coverGrowthAfterManualPanPreservesManualSuspensionUntilInput() {
        val looper = shadowOf(Looper.getMainLooper())
        val (view, pty, _) = mountDirect(widthPx = 420, heightPx = 760, textSizePx = 22)
        view.setFixedGrid(120, 40)
        pty.emit("\u001b[32;90Hprompt")
        looper.idle()
        view.setBottomCover(300) // IME opens
        val tz = SystemClock.uptimeMillis()
        fun twoFinger(downTime: Long, action: Int, x0: Float, y0: Float, x1: Float, y1: Float): MotionEvent {
            val props = arrayOf(
                MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER },
                MotionEvent.PointerProperties().apply { id = 1; toolType = MotionEvent.TOOL_TYPE_FINGER },
            )
            val coords = arrayOf(
                MotionEvent.PointerCoords().apply { x = x0; y = y0; pressure = 1f; size = 1f },
                MotionEvent.PointerCoords().apply { x = x1; y = y1; pressure = 1f; size = 1f },
            )
            return MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, 2, props, coords, 0, 0, 1f, 1f, 0, 0, 0, 0)
        }
        view.onTouchEvent(twoFinger(tz, MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 120f, 180f, 220f, 180f))
        view.onTouchEvent(twoFinger(tz, MotionEvent.ACTION_MOVE, 40f, 180f, 340f, 180f))
        view.onTouchEvent(twoFinger(tz, MotionEvent.ACTION_UP, 40f, 180f, 340f, 180f))
        view.followCursorOnInput()
        draw(view)
        assertTrue(view.isFollowingCursor)

        // User manually pans away while IME is open.
        val tp = SystemClock.uptimeMillis()
        view.onTouchEvent(twoFinger(tp, MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 100f, 180f, 200f, 180f))
        view.onTouchEvent(twoFinger(tp, MotionEvent.ACTION_MOVE, 240f, 290f, 340f, 290f))
        view.onTouchEvent(twoFinger(tp, MotionEvent.ACTION_UP, 240f, 290f, 340f, 290f))
        draw(view)
        assertFalse(view.isFollowingCursor)
        val pannedX = view.contentOffsetX
        val pannedY = view.contentOffsetY

        // Subsequent cover increments must preserve manual pan suspension (no snap-back without typing!).
        view.setBottomCover(360)
        draw(view)
        view.setBottomCover(410)
        draw(view)
        assertFalse("subsequent cover growth must not rearm auto-follow after manual pan", view.isFollowingCursor)
        assertEquals(pannedX, view.contentOffsetX, 0.5f)
        assertEquals(pannedY, view.contentOffsetY, 0.5f)

        // Next typing input resumes following and brings cursor into view.
        view.inputCodePoint('x'.code, false, false)
        draw(view)
        assertTrue(view.isFollowingCursor)
        val cursor = RectF()
        view.getCursorBoundsInView(cursor)
        assertTrue("cursor refollowed after typing: $cursor", cursor.left >= -1f && cursor.right <= view.width + 1f && cursor.bottom <= view.visibleHeight + 1f)

        // One-finger continuation of a two-finger touch with ZERO two-finger MOVE beforehand -> must STILL suspend auto-follow!
        view.setBottomCover(300)
        draw(view)
        assertTrue(view.isFollowingCursor)
        val tc = SystemClock.uptimeMillis()
        view.onTouchEvent(MotionEvent.obtain(tc, tc, MotionEvent.ACTION_DOWN, 120f, 180f, 0))
        view.onTouchEvent(twoFinger(tc, MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 120f, 180f, 220f, 180f))
        view.onTouchEvent(twoFinger(tc, MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 120f, 180f, 220f, 180f))
        view.onTouchEvent(MotionEvent.obtain(tc, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, 240f, 290f, 0))
        view.onTouchEvent(MotionEvent.obtain(tc, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, 240f, 290f, 0))
        draw(view)
        assertFalse("one-finger continuation pan must suspend auto-follow", view.isFollowingCursor)
        val contX = view.contentOffsetX
        val contY = view.contentOffsetY
        view.setBottomCover(390)
        draw(view)
        assertFalse("cover growth after one-finger continuation pan must not rearm auto-follow", view.isFollowingCursor)
        assertEquals(contX, view.contentOffsetX, 0.5f)
        assertEquals(contY, view.contentOffsetY, 0.5f)
    }

    @Test fun fractionalScrollFullCoverAndWrappedUrlGateAllSelectionActions() {
        val looper = shadowOf(Looper.getMainLooper())
        var copiedText = "sentinel-clip"
        val openedLinks = mutableListOf<String>()
        val (view, pty, _) = mountDirect(
            widthPx = 420,
            heightPx = 760,
            textSizePx = 22,
            onLink = { openedLinks += it },
            onCopy = { copiedText = it },
        )
        val rows = view.mEmulator.mRows
        val cols = view.mEmulator.mColumns
        val ctrlField = TerminalView::class.java.getDeclaredField("mTextSelectionCursorController").apply { isAccessible = true }

        // 1. History URLs in transcript rows under fractional smooth scroll -> visible actions work, then full cover (visibleHeight == 0) gates EVERYTHING!
        val hist = (0..5).joinToString("\r\n") { "https://frac.example/h$it" } + "\r\n" + (0 until rows).joinToString("\r\n") { "line$it" }
        pty.emit(hist)
        looper.idle()
        draw(view)
        val linePx = view.mRenderer.fontLineSpacing
        val ascentPx = view.mRenderer.fontLineSpacingAndAscent
        val slop = android.view.ViewConfiguration.get(view.context).scaledTouchSlop
        val dragWhole = ((slop / linePx) + 1) * linePx.toFloat()
        val fracPx = linePx * 0.65f
        val ts = SystemClock.uptimeMillis()
        view.onTouchEvent(MotionEvent.obtain(ts, ts, MotionEvent.ACTION_DOWN, 100f, 100f, 0))
        view.onTouchEvent(MotionEvent.obtain(ts, ts + 15, MotionEvent.ACTION_MOVE, 100f, 100f + dragWhole, 0))
        view.onTouchEvent(MotionEvent.obtain(ts, ts + 30, MotionEvent.ACTION_MOVE, 100f, 100f + dragWhole + fracPx, 0))
        assertTrue("fractional scroll active: ${view.pixelOffset}", view.pixelOffset > 4f)
        // Select the partially visible history URL at mTopRow - 1.
        val histUrlY = ascentPx + view.pixelOffset * 0.5f
        view.startTextSelectionMode(MotionEvent.obtain(ts, ts + 40, MotionEvent.ACTION_DOWN, view.getPointX(3) + 2f, histUrlY, 0))
        draw(view)
        val ctrl = ctrlField.get(view) as com.termux.view.textselection.TextSelectionCursorController
        val mode = ctrl.actionMode!!
        val cb = mode.javaClass.getDeclaredField("mCallback").apply { isAccessible = true }.get(mode) as android.view.ActionMode.Callback
        val savedCopy = mode.menu.findItem(ctrl.ACTION_COPY)!!
        val savedOpen = mode.menu.findItem(ctrl.ACTION_OPEN_LINK)!!
        val savedCopyLink = mode.menu.findItem(ctrl.ACTION_COPY_LINK)!!
        assertTrue("visible fractional history URL offers link actions: '${view.selectedText}'", view.selectedText.contains("frac.example"))

        // Full cover (visibleHeight == 0) while fractional history scroll is active!
        view.setBottomCover(view.height)
        draw(view)
        assertTrue("full cover yields empty row range: max=${view.maxVisibleRow} < min=${view.minVisibleRow}", view.maxVisibleRow < view.minVisibleRow)
        assertEquals("", view.selectedText)
        val selectors = IntArray(4)
        ctrl.getSelectors(selectors)
        assertTrue("selectors empty under full cover: ${selectors.contentToString()}", selectors.contentEquals(intArrayOf(-1, -1, -1, -1)))
        val contentRect = Rect()
        view.getSelectionContentRect(contentRect)
        assertTrue("selection content rect empty under full cover: $contentRect", contentRect.isEmpty)
        cb.onPrepareActionMode(mode, mode.menu)
        assertFalse("Copy disabled under fractional full cover", savedCopy.isEnabled)
        assertEquals(null, mode.menu.findItem(ctrl.ACTION_OPEN_LINK))
        assertEquals(null, mode.menu.findItem(ctrl.ACTION_COPY_LINK))
        cb.onActionItemClicked(mode, savedCopy)
        cb.onActionItemClicked(mode, savedCopyLink)
        cb.onActionItemClicked(mode, savedOpen)
        assertEquals("sentinel-clip", copiedText)
        assertEquals(emptyList<String>(), openedLinks)
        view.stopTextSelectionMode(true)

        // 2. Wrapped URL spanning rows 10..11 with row 11 covered -> Copy Link & Open Link must NOT expose the hidden suffix!
        view.setBottomCover(0)
        view.followCursorOnInput()
        draw(view)
        val wrappedUrl = "https://wrap.example/" + "a".repeat(cols)
        val wrappedLines = (0 until rows).map { i -> if (i == 10) wrappedUrl else if (i == 11) "" else "plain_$i" }
        pty.emit("\u001b[2J\u001b[1;1H" + wrappedLines.filter { it.isNotEmpty() }.joinToString("\r\n") + "\u001b[1;1H")
        looper.idle()
        // Cover everything below row 10 so row 10 (prefix) is visible and row 11 (suffix) is hidden.
        view.setBottomCover(view.height - view.getPointY(11))
        draw(view)
        assertEquals(10, view.maxVisibleRow)
        val r10Y = (view.getPointY(10) + view.getPointY(11)) / 2f
        val tw = SystemClock.uptimeMillis()
        view.startTextSelectionMode(MotionEvent.obtain(tw, tw, MotionEvent.ACTION_DOWN, view.getPointX(3) + 2f, r10Y, 0))
        draw(view)
        val modeW = ctrl.actionMode!!
        val cbW = modeW.javaClass.getDeclaredField("mCallback").apply { isAccessible = true }.get(modeW) as android.view.ActionMode.Callback
        cbW.onPrepareActionMode(modeW, modeW.menu)
        assertEquals("Open link must not be offered when wrapped URL tail is covered", null, modeW.menu.findItem(ctrl.ACTION_OPEN_LINK))
        assertEquals("Copy link must not be offered when wrapped URL tail is covered", null, modeW.menu.findItem(ctrl.ACTION_COPY_LINK))

        // Direct physical tap on the visible prefix on row 10 while row 11 (suffix) is covered must NOT open the wrapped URL!
        val tapCoveredX = view.getPointX(3) + 2f
        val td0 = SystemClock.uptimeMillis()
        view.stopTextSelectionMode(true)
        view.dispatchTouchEvent(MotionEvent.obtain(td0, td0, MotionEvent.ACTION_DOWN, tapCoveredX, r10Y, 0))
        view.dispatchTouchEvent(MotionEvent.obtain(td0, td0 + 25, MotionEvent.ACTION_UP, tapCoveredX, r10Y, 0))
        looper.idleFor(Duration.ofMillis(400))
        assertEquals("direct tap on covered wrapped URL prefix must not open hidden suffix", emptyList<String>(), openedLinks)

        // Uncover row 11 -> full wrapped URL is visible: BOTH selection link actions AND the exact same direct tap open it!
        view.setBottomCover(0)
        draw(view)
        view.startTextSelectionMode(MotionEvent.obtain(tw, tw + 20, MotionEvent.ACTION_DOWN, tapCoveredX, r10Y, 0))
        draw(view)
        val modeW2 = ctrl.actionMode!!
        val cbW2 = modeW2.javaClass.getDeclaredField("mCallback").apply { isAccessible = true }.get(modeW2) as android.view.ActionMode.Callback
        cbW2.onPrepareActionMode(modeW2, modeW2.menu)
        assertNotNull("Open link offered once wrapped URL tail is uncovered", modeW2.menu.findItem(ctrl.ACTION_OPEN_LINK))
        assertNotNull("Copy link offered once wrapped URL tail is uncovered", modeW2.menu.findItem(ctrl.ACTION_COPY_LINK))
        view.stopTextSelectionMode(true)
        val td1 = SystemClock.uptimeMillis()
        view.dispatchTouchEvent(MotionEvent.obtain(td1, td1, MotionEvent.ACTION_DOWN, tapCoveredX, r10Y, 0))
        view.dispatchTouchEvent(MotionEvent.obtain(td1, td1 + 25, MotionEvent.ACTION_UP, tapCoveredX, r10Y, 0))
        looper.idleFor(Duration.ofMillis(400))
        assertEquals("direct tap opens full wrapped URL once uncovered", listOf(wrappedUrl), openedLinks)
    }

    @Test fun stackedPaneOverlaySingleOwnerAndHiddenSlotsReleaseTerminalBody() {
        val mac = dev.agdroid.ssh.FakeMac()
        val phone = dev.agdroid.ssh.ecKeyPair().also { mac.allowed += dev.agdroid.ssh.ecOpenSsh(it) }
        val paneId = "11111111-1111-1111-1111-111111111111"
        val pageA = "6AC1F12D-6865-4A48-9E7D-51A055FFBBC1"
        val pageB = "7BD2E23E-7976-4B59-8F8E-62B166AACCD2"
        val pane = dev.agdroid.core.CatalogPane(paneId, "agterm-11111111111111111111111111111111", dev.agdroid.core.CatalogEndpoint("/Applications/agterm.app/Contents/MacOS/zmx", "/Users/me/zmx"))
        val openConn = { dev.agdroid.ssh.HostConnection.open("127.0.0.1", mac.port, "me", dev.agdroid.ssh.HostCheck.Pinned(mac.hostKeyLine), dev.agdroid.ssh.HostConnection.Auth.Key(phone)) }
        val controller = PaneController(openConn, pane, agent = false, openDeadlineMs = 10_000, redrawDelayMs = 100, backoffMs = { 50 })
        val stream = dev.agdroid.ssh.PresentStream(openConn, "S", paneId, backoffMs = { 50 })
        var rev = 10
        fun send(kind: String, body: String) { mac.presentOut!!("""{"gen":7,"kind":"$kind","rev":${rev++},$body}""") }
        fun allViews(root: View): List<View> = listOf(root) + if (root is ViewGroup) (0 until root.childCount).flatMap { allViews(root.getChildAt(it)) } else emptyList()

        try {
            rule.setContent {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    TerminalScreen("live", controller, stream = stream)
                }
            }
            rule.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                controller.state.value == PaneController.Phase.Live && stream.link.value == dev.agdroid.ssh.PresentStream.Link.LIVE
            }
            rule.waitForIdle()
            mac.awaitPresent { it.contains("lead.report") && it.contains(paneId) }
            val decor = rule.activity.window.decorView
            val termView = allViews(decor).filterIsInstance<TerminalView>().single()
            // Enable SGR mouse reporting on the live terminal so terminal body taps emit identifiable PTY bytes.
            rule.runOnIdle {
                val seq = "\u001b[?1000h\u001b[?1006h".toByteArray()
                termView.mEmulator.append(seq, seq.size)
            }
            while (mac.attachInput.poll() != null) {}

            // 1. Open page A (pane slot), focus its WebView -> terminal loses focusability; page A is visible & focused.
            send("page.request", """"page":{"page":"$pageA","offer":1,"token":"TA","identity":"page-a.example","javascript":false,"navigation":false,"pane":"$paneId","source":{"url":{"_0":"https://page-a.example/"}}}""")
            rule.waitUntil(5_000) { allViews(decor).filterIsInstance<android.webkit.WebView>().size == 1 }
            rule.waitForIdle()
            shadowOf(Looper.getMainLooper()).idle()
            val webA = allViews(decor).filterIsInstance<android.webkit.WebView>().single()
            val webAHolder = webA.parent as View
            val imm = rule.activity.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
            val immShadow = shadowOf(imm)
            // Robolectric's ShadowWebView stubs WebViewProvider.requestFocus() to false; attach a focusable child inside
            // WebView (which is a ViewGroup) so webA.hasFocus() and InputMethodManager follow real Android ViewGroup focus!
            val webAInput = android.widget.EditText(rule.activity)
            rule.runOnIdle {
                webA.addView(webAInput, ViewGroup.LayoutParams(100, 50))
                webAInput.layout(0, 0, 100, 50)
                webAInput.requestFocus()
                imm.showSoftInput(webAInput, 0)
            }
            rule.waitForIdle()
            assertEquals(View.VISIBLE, webA.visibility)
            assertTrue("visible page A holder has non-zero size (${webAHolder.width}x${webAHolder.height})", webAHolder.width > 0 && webAHolder.height > 0)
            assertTrue("page A WebView has focus", webA.hasFocus())
            assertTrue("IME open while page A is focused", immShadow.isSoftInputVisible)
            assertFalse("TerminalView non-focusable while covered", termView.isFocusable)

            // 2. Stack page B (session slot) on top of page A -> page A loses focus, becomes INVISIBLE & non-focusable, and hides IME!
            send("page.request", """"page":{"page":"$pageB","offer":2,"token":"TB","identity":"page-b.example","javascript":false,"navigation":false,"source":{"url":{"_0":"https://page-b.example/"}}}""")
            rule.waitUntil(5_000) { allViews(decor).filterIsInstance<android.webkit.WebView>().size == 2 }
            rule.waitForIdle()
            val webs = allViews(decor).filterIsInstance<android.webkit.WebView>()
            val webB = webs.first { it !== webA }
            val webBHolder = webB.parent as View
            assertEquals("covered lower page A WebView must be INVISIBLE", View.INVISIBLE, webA.visibility)
            assertFalse("covered lower page A WebView must lose focus", webA.hasFocus())
            assertFalse("covered lower page A WebView must be non-focusable", webA.isFocusable)
            assertEquals("top visible page B WebView must be VISIBLE", View.VISIBLE, webB.visibility)
            assertTrue("top visible page B WebView must be focusable", webB.isFocusable)
            assertFalse("IME hidden when lower page A lost active ownership", immShadow.isSoftInputVisible)

            // 3. Hide page B via PageBar -> page A regains top-visible ownership; then hide page A -> both hidden (0dp/INVISIBLE),
            //    TerminalView regains focus, and tapping the terminal body reaches TerminalView (emits SGR mouse to FakeMac)!
            val hideLabel = rule.activity.getString(dev.agdroid.R.string.page_hide)
            rule.onNodeWithContentDescription(hideLabel).performClick()
            rule.waitUntil(5_000) { webB.visibility == View.INVISIBLE && webA.visibility == View.VISIBLE }
            assertTrue("page A becomes focusable again once B is hidden", webA.isFocusable)

            rule.onNodeWithContentDescription(hideLabel).performClick()
            rule.waitUntil(5_000) { webA.visibility == View.INVISIBLE && termView.isFocusable && termView.hasFocus() }
            rule.onNodeWithTag("page-show").assertExists()
            assertEquals("hidden page A holder has 0 width", 0, webAHolder.width)
            assertEquals("hidden page B holder has 0 width", 0, webBHolder.width)

            while (mac.attachInput.poll() != null) {}
            val loc = IntArray(2)
            rule.runOnIdle { termView.getLocationInWindow(loc) }
            val tapX = loc[0] + termView.width * 0.5f
            val tapY = loc[1] + termView.height * 0.5f
            val t = SystemClock.uptimeMillis()
            rule.runOnIdle {
                decor.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, tapX, tapY, 0))
                decor.dispatchTouchEvent(MotionEvent.obtain(t, t + 25, MotionEvent.ACTION_UP, tapX, tapY, 0))
            }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400))
            val received = buildString {
                while (true) {
                    val b = mac.attachInput.poll(150, java.util.concurrent.TimeUnit.MILLISECONDS) ?: break
                    append(b.toChar())
                }
            }
            assertTrue("tapping terminal body after hiding pages must reach TerminalView (got '$received')", received.contains("\u001b[<0;"))
        } finally {
            stream.close()
            controller.close()
            Thread.sleep(150)
            mac.close()
        }
    }

    @Test fun liveCoverEpochGatesDelayedReturnHeldWriterOldImeAndMouseWhilePreservingReplies() {
        val mac = dev.agdroid.ssh.FakeMac()
        val phone = dev.agdroid.ssh.ecKeyPair().also { mac.allowed += dev.agdroid.ssh.ecOpenSsh(it) }
        val paneId = "11111111-1111-1111-1111-111111111111"
        val page1 = "6AC1F12D-6865-4A48-9E7D-51A055FFBBC1"
        val page2 = "8CE3F34F-8A87-4C6A-9A9F-73C277BBDDE3"
        val page3 = "9DF40450-9B98-4D7B-8B0A-84D388CCEEF4"
        val page4 = "AE051561-AC09-4E8C-9C1B-95E499DDFF05"
        val pane = dev.agdroid.core.CatalogPane(paneId, "agterm-11111111111111111111111111111111", dev.agdroid.core.CatalogEndpoint("/Applications/agterm.app/Contents/MacOS/zmx", "/Users/me/zmx"))
        val openConn = { dev.agdroid.ssh.HostConnection.open("127.0.0.1", mac.port, "me", dev.agdroid.ssh.HostCheck.Pinned(mac.hostKeyLine), dev.agdroid.ssh.HostConnection.Auth.Key(phone)) }
        val controller = PaneController(openConn, pane, agent = false, openDeadlineMs = 10_000, redrawDelayMs = 100, backoffMs = { 50 })
        val stream = dev.agdroid.ssh.PresentStream(openConn, "S", paneId, backoffMs = { 50 })
        var rev = 10
        fun send(kind: String, body: String) { mac.presentOut!!("""{"gen":7,"kind":"$kind","rev":${rev++},$body}""") }
        fun allViews(root: View): List<View> = listOf(root) + if (root is ViewGroup) (0 until root.childCount).flatMap { allViews(root.getChildAt(it)) } else emptyList()
        fun awaitPtyText(expected: String, timeoutMs: Long = 3_000): String {
            val out = StringBuilder()
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                val b = mac.attachInput.poll(25, java.util.concurrent.TimeUnit.MILLISECONDS)
                if (b != null) {
                    out.append(b.toChar())
                    if (out.contains(expected)) return out.toString()
                }
            }
            return out.toString()
        }
        fun drainPty(waitMs: Long = 120): String = buildString {
            while (true) {
                val b = mac.attachInput.poll(waitMs, java.util.concurrent.TimeUnit.MILLISECONDS) ?: break
                append(b.toChar())
            }
        }
        fun awaitCondition(timeoutMs: Long = 3_000, cond: () -> Boolean) {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                if (cond()) return
                Thread.sleep(10)
            }
            assertTrue("timed out waiting for condition", cond())
        }

        try {
            rule.setContent {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    TerminalScreen("live", controller, stream = stream)
                }
            }
            rule.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                controller.state.value == PaneController.Phase.Live && stream.link.value == dev.agdroid.ssh.PresentStream.Link.LIVE
            }
            rule.waitForIdle()
            mac.awaitPresent { it.contains("lead.report") && it.contains(paneId) }
            val decor = rule.activity.window.decorView
            val termView = allViews(decor).filterIsInstance<TerminalView>().single()
            while (mac.attachInput.poll() != null) {}

            // 1A. Stale Compose frame (autoAdvance = false): cover arrives BEFORE 300ms Return deadline without a new Compose frame ->
            //     paste arrives, delayed Return is DROPPED!
            rule.onNodeWithContentDescription(rule.activity.getString(dev.agdroid.R.string.key_compose)).performClick()
            rule.onNodeWithTag("compose-field").performTextInput("echo_one")
            rule.mainClock.autoAdvance = false
            rule.onNodeWithTag("compose-send").performClick()
            val p1 = awaitPtyText("echo_one")
            assertTrue("paste barrier reached PTY: '$p1'", p1.contains("echo_one"))
            // Publish cover while Compose frames remain FROZEN!
            send("page.request", """"page":{"page":"$page1","offer":1,"token":"T1","identity":"cover1.example","javascript":false,"navigation":false,"pane":"$paneId","source":{"url":{"_0":"https://cover1.example/"}}}""")
            awaitCondition { stream.pages.isCoveredNow }
            rule.mainClock.advanceTimeBy(600)
            assertEquals("no delayed Return on stale Compose frame under cover", "", drainPty(200))
            send("page.close", """"page":{"page":"$page1","reason":"closed"}""")
            awaitCondition { !stream.pages.isCoveredNow }
            rule.mainClock.autoAdvance = true
            rule.waitUntil(5_000) { allViews(decor).filterIsInstance<android.webkit.WebView>().isEmpty() && termView.isFocusable }

            // 1B. Cover-then-immediate-uncover between Compose frames BEFORE 300ms Return deadline -> epoch bumped -> delayed Return DROPPED!
            rule.onNodeWithContentDescription(rule.activity.getString(dev.agdroid.R.string.key_compose)).performClick()
            rule.onNodeWithTag("compose-field").performTextInput("echo_two")
            rule.mainClock.autoAdvance = false
            rule.onNodeWithTag("compose-send").performClick()
            val p2 = awaitPtyText("echo_two")
            assertTrue("second paste barrier reached PTY: '$p2'", p2.contains("echo_two"))
            val epochBefore = stream.pages.coverEpoch
            send("page.request", """"page":{"page":"$page2","offer":2,"token":"T2","identity":"cover2.example","javascript":false,"navigation":false,"pane":"$paneId","source":{"url":{"_0":"https://cover2.example/"}}}""")
            awaitCondition { stream.pages.isCoveredNow }
            send("page.close", """"page":{"page":"$page2","reason":"closed"}""")
            awaitCondition { !stream.pages.isCoveredNow && stream.pages.coverEpoch >= epochBefore + 2 }
            rule.mainClock.advanceTimeBy(600)
            assertEquals("cover+uncover before Return deadline must drop delayed Return", "", drainPty(200))
            rule.mainClock.autoAdvance = true
            rule.waitForIdle()

            // 1C. Held PaneController writer queue: block writer thread on latch, enqueue user write, cover terminal,
            //     emit VT DSR query (\u001b[5n] -> \u001b[0n]) + balancing mouse release -> release latch ->
            //     stale user write DROPPED at dequeue, BOTH VT reply and balancing mouse release DELIVERED!
            val writerField = PaneController::class.java.getDeclaredField("writer").apply { isAccessible = true }
            val writerExec = writerField.get(controller) as java.util.concurrent.ExecutorService
            val entered = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            rule.runOnIdle {
                val seq = "\u001b[?1000h\u001b[?1006h".toByteArray()
                termView.mEmulator.append(seq, seq.size)
            }
            while (mac.attachInput.poll() != null) {}
            writerExec.execute { entered.countDown(); release.await(5, java.util.concurrent.TimeUnit.SECONDS) }
            assertTrue("writer barrier entered", entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
            val staleBytes = "STALE_QUEUED".toByteArray()
            controller.write(staleBytes, 0, staleBytes.size)
            // Cover while user write is sitting queued behind held writer!
            send("page.request", """"page":{"page":"$page3","offer":3,"token":"T3","identity":"cover3.example","javascript":false,"navigation":false,"pane":"$paneId","source":{"url":{"_0":"https://cover3.example/"}}}""")
            awaitCondition { stream.pages.isCoveredNow }
            rule.runOnIdle {
                val dsr = "\u001b[5n".toByteArray()
                termView.mEmulator.append(dsr, dsr.size) // VT reply \u001b[0n
                termView.mEmulator.sendMouseReleaseResponse(com.termux.terminal.TerminalEmulator.MOUSE_LEFT_BUTTON, 4, 5)
            }
            release.countDown()
            val replies = awaitPtyText("\u001b[<0;4;5m")
            assertFalse("queued user write must be dropped at dequeue after cover: '$replies'", replies.contains("STALE_QUEUED"))
            assertTrue("VT DSR reply preserved under cover: '$replies'", replies.contains("\u001b[0n"))
            assertTrue("balancing mouse release preserved under cover: '$replies'", replies.contains("\u001b[<0;4;5m"))
            send("page.close", """"page":{"page":"$page3","reason":"closed"}""")
            rule.waitUntil(5_000) { allViews(decor).filterIsInstance<android.webkit.WebView>().isEmpty() && termView.isFocusable }

            // 1C-bis. Held writer during normal mouse UP: host already received DOWN, user lifts (clearing mMousePrimaryPressed),
            //         then cover arrives BEFORE queued UP drains -> queued UP MUST STILL reach host (never strand remote drag)!
            val enteredUp = java.util.concurrent.CountDownLatch(1)
            val releaseUp = java.util.concurrent.CountDownLatch(1)
            fun mouseEv(downTime: Long, action: Int, x: Float, y: Float, buttons: Int): MotionEvent {
                val props = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_MOUSE })
                val coords = arrayOf(MotionEvent.PointerCoords().apply { this.x = x; this.y = y; pressure = 1f; size = 1f })
                return MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, 1, props, coords, 0, buttons, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0)
            }
            val tUp = SystemClock.uptimeMillis()
            val upX = termView.getPointX(3) + 2f
            val upY = (termView.getPointY(3) + termView.getPointY(4)) / 2f
            rule.runOnIdle { termView.onTouchEvent(mouseEv(tUp, MotionEvent.ACTION_DOWN, upX, upY, MotionEvent.BUTTON_PRIMARY)) }
            val downPkt = awaitPtyText("M")
            assertTrue("host received DOWN before writer hold: '$downPkt'", downPkt.contains("\u001b[<0;") && downPkt.endsWith("M"))
            while (mac.attachInput.poll() != null) {}
            writerExec.execute { enteredUp.countDown(); releaseUp.await(5, java.util.concurrent.TimeUnit.SECONDS) }
            assertTrue("mouse-UP writer barrier entered", enteredUp.await(2, java.util.concurrent.TimeUnit.SECONDS))
            // Normal visible UP clears mMousePrimaryPressed while its write sits queued behind held writer!
            rule.runOnIdle { termView.onTouchEvent(mouseEv(tUp, MotionEvent.ACTION_UP, upX, upY, 0)) }
            send("page.request", """"page":{"page":"$page3","offer":30,"token":"T30","identity":"cover30.example","javascript":false,"navigation":false,"pane":"$paneId","source":{"url":{"_0":"https://cover30.example/"}}}""")
            awaitCondition { stream.pages.isCoveredNow }
            releaseUp.countDown()
            val queuedUp = awaitPtyText("m")
            assertTrue("queued normal mouse UP must still reach host across page takeover: '$queuedUp'", queuedUp.contains("\u001b[<0;") && queuedUp.endsWith("m"))
            send("page.close", """"page":{"page":"$page3","reason":"closed"}""")
            rule.waitUntil(5_000) { allViews(decor).filterIsInstance<android.webkit.WebView>().isEmpty() && termView.isFocusable }

            // 1D. Real old InputConnection, tertiary mouse paste, in-flight mouse stream across cancelActiveGestures(),
            //     AND saved selection ActionMode Paste -> ZERO stale bytes; fresh InputConnection succeeds after regain!
            val cm = rule.activity.getSystemService(ClipboardManager::class.java)
            cm.setPrimaryClip(ClipData.newPlainText("test", "never-paste-under-page"))
            val oldIc = rule.runOnIdle { termView.onCreateInputConnection(android.view.inputmethod.EditorInfo()) }
            rule.runOnIdle { oldIc.commitText("pre", 1) }
            assertTrue("old InputConnection works before cover", awaitPtyText("pre").contains("pre"))
            while (mac.attachInput.poll() != null) {}

            // Start an active primary mouse drag stream AND a text selection toolbar (capturing saved Paste).
            fun mouseEvent(downTime: Long, action: Int, x: Float, y: Float, buttons: Int): MotionEvent {
                val props = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_MOUSE })
                val coords = arrayOf(MotionEvent.PointerCoords().apply { this.x = x; this.y = y; pressure = 1f; size = 1f })
                return MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, 1, props, coords, 0, buttons, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0)
            }
            val tm = SystemClock.uptimeMillis()
            val mx = termView.getPointX(2) + 2f
            val my = (termView.getPointY(2) + termView.getPointY(3)) / 2f
            rule.runOnIdle {
                termView.onTouchEvent(mouseEvent(tm, MotionEvent.ACTION_DOWN, mx, my, MotionEvent.BUTTON_PRIMARY))
            }
            assertTrue("primary mouse press sent before cover", awaitPtyText("\u001b[<0;").contains("\u001b[<0;"))
            val ctrlField = TerminalView::class.java.getDeclaredField("mTextSelectionCursorController").apply { isAccessible = true }
            lateinit var savedMode: android.view.ActionMode
            lateinit var savedCb: android.view.ActionMode.Callback
            lateinit var savedPasteItem: android.view.MenuItem
            rule.runOnIdle {
                val bytes = "selectable word\r\n".toByteArray()
                termView.mEmulator.append(bytes, bytes.size)
                val ts = SystemClock.uptimeMillis()
                termView.startTextSelectionMode(MotionEvent.obtain(ts, ts, MotionEvent.ACTION_DOWN, termView.getPointX(2) + 2f, (termView.getPointY(0) + termView.getPointY(1)) / 2f, 0))
                val ctrl = ctrlField.get(termView) as com.termux.view.textselection.TextSelectionCursorController
                savedMode = ctrl.actionMode!!
                savedCb = savedMode.javaClass.getDeclaredField("mCallback").apply { isAccessible = true }.get(savedMode) as android.view.ActionMode.Callback
                savedPasteItem = savedMode.menu.findItem(ctrl.ACTION_PASTE)!!
            }
            while (mac.attachInput.poll() != null) {}

            // Offer page 4 -> retires selection & cancels active gestures (emitting balancing release).
            send("page.request", """"page":{"page":"$page4","offer":4,"token":"T4","identity":"cover4.example","javascript":false,"navigation":false,"pane":"$paneId","source":{"url":{"_0":"https://cover4.example/"}}}""")
            rule.waitUntil(5_000) { allViews(decor).filterIsInstance<android.webkit.WebView>().isNotEmpty() && !termView.isSelectingText }
            val balanced = awaitPtyText("m")
            assertTrue("balancing mouse release emitted on page takeover: '$balanced'", balanced.contains("\u001b[<0;") && balanced.endsWith("m"))
            while (mac.attachInput.poll() != null) {}

            // Fire late callbacks on old InputConnection, tertiary mouse paste, continuation of old mouse stream, and saved Paste!
            rule.runOnIdle {
                oldIc.setComposingText("stale_comp", 1)
                oldIc.commitText("stale_commit", 1)
                oldIc.deleteSurroundingText(2, 0)
                termView.onTouchEvent(mouseEvent(tm, MotionEvent.ACTION_MOVE, mx + 20f, my, MotionEvent.BUTTON_PRIMARY))
                termView.onTouchEvent(mouseEvent(tm, MotionEvent.ACTION_UP, mx + 20f, my, 0))
                termView.onTouchEvent(mouseEvent(tm + 50, MotionEvent.ACTION_DOWN, mx, my, MotionEvent.BUTTON_TERTIARY))
                savedCb.onActionItemClicked(savedMode, savedPasteItem)
            }
            rule.waitForIdle()
            assertEquals("zero stale bytes from old IC, tertiary paste, old mouse stream, or saved Paste under cover", "", drainPty(200))

            // Hide page 4 (regain ownership): OLD InputConnection is STILL rejected (stale epoch), while a FRESH one writes cleanly!
            send("page.close", """"page":{"page":"$page4","reason":"closed"}""")
            rule.waitUntil(5_000) { allViews(decor).filterIsInstance<android.webkit.WebView>().isEmpty() && termView.isFocusable }
            rule.runOnIdle { oldIc.commitText("still_stale", 1) }
            assertEquals("old InputConnection stays dead even after regain", "", drainPty(150))
            val freshIc = rule.runOnIdle { termView.onCreateInputConnection(android.view.inputmethod.EditorInfo()) }
            rule.runOnIdle { freshIc.commitText("regained", 1) }
            assertTrue("fresh InputConnection writes after regain", awaitPtyText("regained").contains("regained"))
        } finally {
            rule.mainClock.autoAdvance = true
            stream.close()
            controller.close()
            Thread.sleep(150)
            mac.close()
        }
    }

    @Test fun coveredComposeEditorSuspendsInputAndRetainsDraftOnRejectedSubmit() {
        val mac = dev.agdroid.ssh.FakeMac()
        val phone = dev.agdroid.ssh.ecKeyPair().also { mac.allowed += dev.agdroid.ssh.ecOpenSsh(it) }
        val paneId = "11111111-1111-1111-1111-111111111111"
        val pageId = "6AC1F12D-6865-4A48-9E7D-51A055FFBBC1"
        val pane = dev.agdroid.core.CatalogPane(paneId, "agterm-11111111111111111111111111111111", dev.agdroid.core.CatalogEndpoint("/Applications/agterm.app/Contents/MacOS/zmx", "/Users/me/zmx"))
        val openConn = { dev.agdroid.ssh.HostConnection.open("127.0.0.1", mac.port, "me", dev.agdroid.ssh.HostCheck.Pinned(mac.hostKeyLine), dev.agdroid.ssh.HostConnection.Auth.Key(phone)) }
        val controller = PaneController(openConn, pane, agent = false, openDeadlineMs = 10_000, redrawDelayMs = 100, backoffMs = { 50 })
        val stream = dev.agdroid.ssh.PresentStream(openConn, "S", paneId, backoffMs = { 50 })
        var rev = 10
        fun send(kind: String, body: String) { mac.presentOut!!("""{"gen":7,"kind":"$kind","rev":${rev++},$body}""") }
        fun awaitPtyText(expected: String, timeoutMs: Long = 3_000): String {
            val out = StringBuilder()
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                val b = mac.attachInput.poll(25, java.util.concurrent.TimeUnit.MILLISECONDS)
                if (b != null) {
                    out.append(b.toChar())
                    if (out.contains(expected)) return out.toString()
                }
            }
            return out.toString()
        }
        fun drainPty(waitMs: Long = 150): String = buildString {
            while (true) {
                val b = mac.attachInput.poll(waitMs, java.util.concurrent.TimeUnit.MILLISECONDS) ?: break
                append(b.toChar())
            }
        }

        try {
            rule.setContent {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    TerminalScreen("live", controller, stream = stream)
                }
            }
            rule.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                controller.state.value == PaneController.Phase.Live && stream.link.value == dev.agdroid.ssh.PresentStream.Link.LIVE
            }
            rule.waitForIdle()
            mac.awaitPresent { it.contains("lead.report") && it.contains(paneId) }
            while (mac.attachInput.poll() != null) {}

            // Open Compose editor and type draft.
            rule.onNodeWithContentDescription(rule.activity.getString(dev.agdroid.R.string.key_compose)).performClick()
            rule.onNodeWithTag("compose-field").performTextInput("keep draft")
            rule.waitForIdle()

            // Part 1: Hold PaneController writer -> Submit -> page takes over BEFORE writer drains ->
            //         paste is dropped (0 PTY bytes) AND draft is NOT erased!
            val writerField = PaneController::class.java.getDeclaredField("writer").apply { isAccessible = true }
            val writerExec = writerField.get(controller) as java.util.concurrent.ExecutorService
            val entered = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            writerExec.execute { entered.countDown(); release.await(5, java.util.concurrent.TimeUnit.SECONDS) }
            assertTrue("writer barrier entered", entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
            rule.onNodeWithTag("compose-send").performClick()
            send("page.request", """"page":{"page":"$pageId","offer":1,"token":"T1","identity":"cover.example","javascript":false,"navigation":false,"pane":"$paneId","source":{"url":{"_0":"https://cover.example/"}}}""")
            val dl0 = System.currentTimeMillis() + 3_000
            while (!stream.pages.isCoveredNow && System.currentTimeMillis() < dl0) Thread.sleep(10)
            release.countDown()
            assertEquals("dropped queued Submit must emit zero PTY bytes", "", drainPty(200))
            shadowOf(Looper.getMainLooper()).idle()
            rule.waitForIdle()
            rule.onNodeWithContentDescription(rule.activity.getString(dev.agdroid.R.string.page_hide)).performClick()
            rule.waitUntil(5_000) { !stream.pages.isCoveredNow }
            rule.onNodeWithContentDescription(rule.activity.getString(dev.agdroid.R.string.key_compose)).performClick()
            rule.waitForIdle()
            val afterHeldDrop = rule.onNodeWithTag("compose-field").fetchSemanticsNode()
                .config[androidx.compose.ui.semantics.SemanticsProperties.EditableText].text
            assertEquals("dropped queued Submit must NOT erase draft", "keep draft", afterHeldDrop)
            send("page.close", """"page":{"page":"$pageId","reason":"closed"}""")
            rule.waitUntil(5_000) { stream.pages.shown.value.isEmpty() }

            // Part 2: Freeze Compose frame so the old Compose editor & Submit button remain mounted while a page takes over!
            rule.mainClock.autoAdvance = false
            send("page.request", """"page":{"page":"$pageId","offer":2,"token":"T2","identity":"cover2.example","javascript":false,"navigation":false,"pane":"$paneId","source":{"url":{"_0":"https://cover2.example/"}}}""")
            val deadline = System.currentTimeMillis() + 3_000
            while (!stream.pages.isCoveredNow && System.currentTimeMillis() < deadline) Thread.sleep(10)
            assertTrue("page cover active before next frame", stream.pages.isCoveredNow)

            // Exercise the held Compose field edit and held Submit callback on the stale frame -> BOTH declined, draft preserved!
            rule.onNodeWithTag("compose-field").performTextInput("extra")
            rule.onNodeWithTag("compose-send").performClick()
            assertEquals("held Submit while covered must emit zero PTY bytes", "", drainPty(200))

            // Unfreeze frames -> Compose editor unmounts under the covering page.
            rule.mainClock.autoAdvance = true
            rule.waitForIdle()
            assertEquals("compose-panel unmounted while covered", 0, rule.onAllNodes(androidx.compose.ui.test.hasTestTag("compose-panel")).fetchSemanticsNodes().size)

            // Hide the page via PageBar, reopen Compose -> exact retained draft "keep draft" (without "extra") submits cleanly!
            // Also verify: (a) fast cover+uncover while editor open never leaks typing into hidden TerminalView,
            // (b) dropped earlier paste never cancels a later retry's Return, and Return waits GAP_MS AFTER paste drains!
            rule.onNodeWithContentDescription(rule.activity.getString(dev.agdroid.R.string.page_hide)).performClick()
            rule.waitUntil(5_000) { !stream.pages.isCoveredNow }
            send("page.close", """"page":{"page":"$pageId","reason":"closed"}""")
            rule.waitUntil(5_000) { stream.pages.shown.value.isEmpty() }

            // Fast cover+uncover between frozen frames while Compose editor is open -> TerminalView rejects typing behind open editor,
            // and once Compose settles the editor yields cleanly while preserving the draft!
            rule.onNodeWithContentDescription(rule.activity.getString(dev.agdroid.R.string.key_compose)).performClick()
            rule.waitForIdle()
            val decor = rule.activity.window.decorView
            fun allViews(root: View): List<View> = listOf(root) + if (root is ViewGroup) (0 until root.childCount).flatMap { allViews(root.getChildAt(it)) } else emptyList()
            val termView = allViews(decor).filterIsInstance<TerminalView>().single()
            val epFast = stream.pages.coverEpoch
            rule.mainClock.autoAdvance = false
            send("page.request", """"page":{"page":"$pageId","offer":3,"token":"T3","identity":"burst.example","javascript":false,"navigation":false,"pane":"$paneId","source":{"url":{"_0":"https://burst.example/"}}}""")
            while (!stream.pages.isCoveredNow && System.currentTimeMillis() < deadline + 3_000) Thread.sleep(10)
            send("page.close", """"page":{"page":"$pageId","reason":"closed"}""")
            while ((stream.pages.isCoveredNow || stream.pages.coverEpoch < epFast + 2) && System.currentTimeMillis() < deadline + 3_000) Thread.sleep(10)
            // Even while editor is still mounted on the frozen frame after uncover, TerminalView must reject typing underneath it!
            rule.runOnIdle { termView.inputCodePoint('Z'.code, false, false) }
            assertEquals("TerminalView must not accept typing under open Text editor", "", drainPty(150))
            rule.mainClock.autoAdvance = true
            rule.waitForIdle()
            assertEquals("fast cover+uncover yields compose-panel cleanly", 0, rule.onAllNodes(androidx.compose.ui.test.hasTestTag("compose-panel")).fetchSemanticsNodes().size)

            // Reopen Compose -> draft preserved; now hold writer, submit (paste1), cover+uncover (so paste1 will drop),
            // retry submit (paste2) BEFORE releasing writer -> paste1 drops, paste2 delivers, AND Return fires AFTER GAP_MS!
            rule.onNodeWithContentDescription(rule.activity.getString(dev.agdroid.R.string.key_compose)).performClick()
            rule.waitForIdle()
            val retainedText = rule.onNodeWithTag("compose-field").fetchSemanticsNode()
                .config[androidx.compose.ui.semantics.SemanticsProperties.EditableText].text
            assertEquals("rejected covered Submit must preserve exact draft", "keep draft", retainedText)

            val entered2 = java.util.concurrent.CountDownLatch(1)
            val release2 = java.util.concurrent.CountDownLatch(1)
            writerExec.execute { entered2.countDown(); release2.await(5, java.util.concurrent.TimeUnit.SECONDS) }
            assertTrue("retry writer barrier entered", entered2.await(2, java.util.concurrent.TimeUnit.SECONDS))
            rule.onNodeWithTag("compose-send").performClick() // paste1 queued on held writer
            val epRetry = stream.pages.coverEpoch
            send("page.request", """"page":{"page":"$pageId","offer":4,"token":"T4","identity":"retry.example","javascript":false,"navigation":false,"pane":"$paneId","source":{"url":{"_0":"https://retry.example/"}}}""")
            while (!stream.pages.isCoveredNow && System.currentTimeMillis() < deadline + 3_000) Thread.sleep(10)
            send("page.close", """"page":{"page":"$pageId","reason":"closed"}""")
            while ((stream.pages.isCoveredNow || stream.pages.coverEpoch < epRetry + 2) && System.currentTimeMillis() < deadline + 3_000) Thread.sleep(10)
            rule.waitForIdle()
            // Reopen Compose and retry Submit while paste1 is STILL waiting to drop on the held writer!
            rule.onNodeWithContentDescription(rule.activity.getString(dev.agdroid.R.string.key_compose)).performClick()
            rule.waitForIdle()
            rule.mainClock.autoAdvance = false
            rule.onNodeWithTag("compose-send").performClick() // paste2 queued behind paste1
            // While paste2 is still in flight in the SAME cover epoch, reopen Compose -> second Send is declined
            // AND once paste2 drains, the reopened field clears cleanly so the sent command is NOT replayed on next edit!
            rule.mainClock.autoAdvance = true
            rule.onNodeWithContentDescription(rule.activity.getString(dev.agdroid.R.string.key_compose)).performClick()
            rule.waitForIdle()
            rule.mainClock.autoAdvance = false
            rule.onNodeWithTag("compose-send").performClick() // declined while paste2 is in flight
            // Stall > 300ms BEFORE releasing writer so an enqueue-started Return timer would have already fired!
            rule.mainClock.advanceTimeBy(400)
            release2.countDown()
            val sent = awaitPtyText("keep draft")
            assertEquals("only retry paste2 delivered (paste1 dropped, second same-epoch Send declined, no early Return)", "keep draft", sent)
            shadowOf(Looper.getMainLooper()).idle()
            rule.mainClock.advanceTimeByFrame()
            // Reopened compose-field MUST sync to empty once paste2 confirmed delivery (preventing replay of "keep draft")!
            val syncedField = rule.onNodeWithTag("compose-field").fetchSemanticsNode()
                .config[androidx.compose.ui.semantics.SemanticsProperties.EditableText].text
            assertEquals("reopened Compose field clears once pending Send drains", "", syncedField)
            // Full GAP_MS (300ms) has NOT elapsed since paste2 drained: Return must NOT have fired yet!
            rule.mainClock.advanceTimeBy(100)
            assertEquals("Return waits full GAP_MS after paste delivery", "", drainPty(120))
            // Advance past GAP_MS -> retry's Return fires cleanly (NOT cancelled by paste1's drop callback)!
            rule.mainClock.advanceTimeBy(300)
            val ret = awaitPtyText("\r")
            assertEquals("retry Return fires cleanly after GAP_MS", "\r", ret)
            assertEquals("no concatenated second paste after Return", "", drainPty(120))
            rule.mainClock.autoAdvance = true
        } finally {
            rule.mainClock.autoAdvance = true
            stream.close()
            controller.close()
            Thread.sleep(150)
            mac.close()
        }
    }

    @Test fun coveredLowerPageRetiresSearchFocusExternalDialogAndPendingBarGestures() {
        val mac = dev.agdroid.ssh.FakeMac()
        val phone = dev.agdroid.ssh.ecKeyPair().also { mac.allowed += dev.agdroid.ssh.ecOpenSsh(it) }
        val paneId = "11111111-1111-1111-1111-111111111111"
        val textPageId = "11111111-2222-4333-8444-555555555551"
        val urlPageA = "22222222-3333-4444-8555-666666666662"
        val imgPageA = "33333333-4444-4555-8666-777777777773"
        val upperPageB = "44444444-5555-4666-8777-888888888884"
        val openConn = { dev.agdroid.ssh.HostConnection.open("127.0.0.1", mac.port, "me", dev.agdroid.ssh.HostCheck.Pinned(mac.hostKeyLine), dev.agdroid.ssh.HostConnection.Auth.Key(phone)) }
        val stream = dev.agdroid.ssh.PresentStream(openConn, "S", paneId, backoffMs = { 50 })
        val bars = PageBars()
        var rev = 10
        fun send(kind: String, body: String) { mac.presentOut!!("""{"gen":7,"kind":"$kind","rev":${rev++},$body}""") }
        fun allViews(root: View): List<View> = listOf(root) + if (root is ViewGroup) (0 until root.childCount).flatMap { allViews(root.getChildAt(it)) } else emptyList()

        try {
            stream.start()
            kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeout(5_000) { stream.link.collect { if (it == dev.agdroid.ssh.PresentStream.Link.LIVE) throw kotlinx.coroutines.CancellationException() } } }
        } catch (_: kotlinx.coroutines.CancellationException) {}

        try {
            stream.setLeading(true)
            mac.awaitPresent { it.contains("lead.report") && it.contains(paneId) }
            val diffBody = "diff --git a/a.kt b/a.kt\n--- a/a.kt\n+++ b/a.kt\n@@ -1 +1 @@\n-old\n+new\ndiff --git a/b.kt b/b.kt\n--- a/b.kt\n+++ b/b.kt\n@@ -1 +1 @@\n-x\n+y\n"
            mac.pageTokens += listOf("TTEXT", "TIMG")
            mac.pageFiles["/changes.diff"] = "text/plain" to diffBody.toByteArray()
            val bmp = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
            val png = java.io.ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
            mac.pageFiles["/pic.png"] = "image/png" to png

            rule.setContent {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    Box(Modifier.fillMaxSize()) { PaneOverlay(stream.pages, bars) }
                }
            }
            val decor = rule.activity.window.decorView

            // 1. Lower TextPageView with focused search field + open file picker -> offer upper page B -> search & file picker retired!
            send("page.request", """"page":{"page":"$textPageId","offer":1,"token":"TTEXT","identity":"changes.diff","javascript":false,"navigation":false,"pane":"$paneId","source":{"text":{"path":"/changes.diff"}}}""")
            rule.waitUntil(5_000) {
                rule.onAllNodes(androidx.compose.ui.test.hasTestTag("text-search")).fetchSemanticsNodes().isNotEmpty() &&
                    allViews(decor).filterIsInstance<android.webkit.WebView>().size == 1
            }
            val textWeb = allViews(decor).filterIsInstance<android.webkit.WebView>().single()
            // Robolectric's ShadowWebView does not invoke onPageFinished automatically; trigger it so TextController.ready completes.
            rule.runOnIdle { textWeb.webViewClient.onPageFinished(textWeb, "https://text.agterm-page.invalid/") }
            rule.onNodeWithTag("text-search").performClick()
            rule.waitUntil(3_000) { rule.onAllNodes(androidx.compose.ui.test.hasTestTag("text-query")).fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithTag("text-query").performTextInput("needle")
            rule.waitUntil(3_000) { rule.onAllNodes(androidx.compose.ui.test.hasTestTag("text-files")).fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithTag("text-files").performClick()
            rule.waitForIdle()
            rule.onNodeWithText("2. b.kt").assertExists()

            send("page.request", """"page":{"page":"$upperPageB","offer":2,"token":"TB","identity":"upper-b.example","javascript":false,"navigation":false,"source":{"url":{"_0":"https://upper-b.example/"}}}""")
            rule.waitUntil(5_000) { rule.onAllNodes(androidx.compose.ui.test.hasText("upper-b.example")).fetchSemanticsNodes().isNotEmpty() }
            rule.waitForIdle()
            assertEquals("lower text page search field must unmount when covered by B", 0, rule.onAllNodes(androidx.compose.ui.test.hasTestTag("text-query")).fetchSemanticsNodes().size)
            assertEquals("lower text page file picker dropdown must dismiss when covered by B", 0, rule.onAllNodes(androidx.compose.ui.test.hasText("2. b.kt")).fetchSemanticsNodes().size)

            send("page.close", """"page":{"page":"$upperPageB","reason":"closed"}""")
            send("page.close", """"page":{"page":"$textPageId","reason":"closed"}""")
            rule.waitUntil(5_000) { stream.pages.shown.value.isEmpty() }

            // 2. Lower PageWeb with pending external-browser confirmation dialog -> offer upper page B -> dialog dismissed!
            send("page.request", """"page":{"page":"$urlPageA","offer":3,"token":"TU","identity":"site-a.example","javascript":false,"navigation":false,"pane":"$paneId","source":{"url":{"_0":"https://site-a.example/"}}}""")
            rule.waitUntil(5_000) { allViews(decor).filterIsInstance<android.webkit.WebView>().size == 1 }
            val webUrlA = allViews(decor).filterIsInstance<android.webkit.WebView>().single()
            val extReq = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(android.webkit.WebResourceRequest::class.java)) { _, m, _ ->
                when (m.name) {
                    "getUrl" -> android.net.Uri.parse("https://external.example/escape")
                    "isForMainFrame" -> true
                    else -> null
                }
            } as android.webkit.WebResourceRequest
            rule.runOnIdle { webUrlA.webViewClient.shouldOverrideUrlLoading(webUrlA, extReq) }
            rule.waitUntil(3_000) { rule.onAllNodes(androidx.compose.ui.test.hasText("https://external.example/escape")).fetchSemanticsNodes().isNotEmpty() }

            send("page.request", """"page":{"page":"$upperPageB","offer":4,"token":"TB2","identity":"upper-b2.example","javascript":false,"navigation":false,"source":{"url":{"_0":"https://upper-b2.example/"}}}""")
            rule.waitUntil(5_000) { rule.onAllNodes(androidx.compose.ui.test.hasText("upper-b2.example")).fetchSemanticsNodes().isNotEmpty() }
            rule.waitForIdle()
            assertEquals("lower page external-browser dialog must be dismissed under B", 0, rule.onAllNodes(androidx.compose.ui.test.hasText("https://external.example/escape")).fetchSemanticsNodes().size)

            send("page.close", """"page":{"page":"$upperPageB","reason":"closed"}""")
            send("page.close", """"page":{"page":"$urlPageA","reason":"closed"}""")
            rule.waitUntil(5_000) { stream.pages.shown.value.isEmpty() }

            // 3. Lower image PageWeb with pending tap inside confirmation delay + active scroll -> offer upper page B -> bars stay visible!
            send("page.request", """"page":{"page":"$imgPageA","offer":5,"token":"TIMG","identity":"pic.png","javascript":false,"navigation":false,"pane":"$paneId","source":{"image":{"path":"/pic.png"}}}""")
            rule.waitUntil(5_000) { allViews(decor).filterIsInstance<android.webkit.WebView>().size == 1 }
            val webImgA = allViews(decor).filterIsInstance<android.webkit.WebView>().single()
            val tImg = SystemClock.uptimeMillis()
            rule.runOnIdle {
                webImgA.dispatchTouchEvent(MotionEvent.obtain(tImg, tImg, MotionEvent.ACTION_DOWN, 50f, 50f, 0))
                webImgA.dispatchTouchEvent(MotionEvent.obtain(tImg, tImg + 20, MotionEvent.ACTION_UP, 50f, 50f, 0))
            }
            // Offer upper page B BEFORE GestureDetector's single-tap confirmation fires!
            send("page.request", """"page":{"page":"$upperPageB","offer":6,"token":"TB3","identity":"upper-b3.example","javascript":false,"navigation":false,"source":{"url":{"_0":"https://upper-b3.example/"}}}""")
            rule.waitUntil(5_000) { rule.onAllNodes(androidx.compose.ui.test.hasText("upper-b3.example")).fetchSemanticsNodes().isNotEmpty() }
            rule.runOnIdle { webImgA.scrollTo(0, 240) }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
            rule.waitForIdle()
            assertFalse("lower page pending image tap or scroll must not hide upper page B bars", bars.hidden)
            rule.onNodeWithTag("page-bar").assertExists()
        } finally {
            stream.close()
            Thread.sleep(150)
            mac.close()
        }
    }

    @Test fun deferredTerminalTapAndExistingModalsFencedAcrossCoverAndImmediateUncover() {
        val mac = dev.agdroid.ssh.FakeMac()
        val phone = dev.agdroid.ssh.ecKeyPair().also { mac.allowed += dev.agdroid.ssh.ecOpenSsh(it) }
        val paneId = "11111111-1111-1111-1111-111111111111"
        val page1 = "55555555-6666-4777-8888-999999999991"
        val page2 = "66666666-7777-4888-8999-aaaaaaaaaaa2"
        val page3 = "77777777-8888-4999-8aaa-bbbbbbbbbbb3"
        val pane = dev.agdroid.core.CatalogPane(paneId, "agterm-11111111111111111111111111111111", dev.agdroid.core.CatalogEndpoint("/Applications/agterm.app/Contents/MacOS/zmx", "/Users/me/zmx"))
        val openConn = { dev.agdroid.ssh.HostConnection.open("127.0.0.1", mac.port, "me", dev.agdroid.ssh.HostCheck.Pinned(mac.hostKeyLine), dev.agdroid.ssh.HostConnection.Auth.Key(phone)) }
        val controller = PaneController(openConn, pane, agent = false, openDeadlineMs = 10_000, redrawDelayMs = 100, backoffMs = { 50 })
        val stream = dev.agdroid.ssh.PresentStream(openConn, "S", paneId, backoffMs = { 50 })
        var rev = 10
        fun send(kind: String, body: String) { mac.presentOut!!("""{"gen":7,"kind":"$kind","rev":${rev++},$body}""") }
        fun allViews(root: View): List<View> = listOf(root) + if (root is ViewGroup) (0 until root.childCount).flatMap { allViews(root.getChildAt(it)) } else emptyList()

        var pendingOriginalCb: ((Boolean) -> Unit)? = null
        try {
            rule.setContent {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    TerminalScreen("live", controller, stream = stream, openOriginal = { _, cb -> pendingOriginalCb = cb })
                }
            }
            rule.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                controller.state.value == PaneController.Phase.Live && stream.link.value == dev.agdroid.ssh.PresentStream.Link.LIVE
            }
            rule.waitForIdle()
            mac.awaitPresent { it.contains("lead.report") && it.contains(paneId) }
            val decor = rule.activity.window.decorView
            val termView = allViews(decor).filterIsInstance<TerminalView>().single()
            val imm = rule.activity.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
            val immShadow = shadowOf(imm)
            rule.runOnIdle {
                val txt = "\u001b[2J\u001b[1;1Hhttps://deferred.example/go\r\nplain line\r\n".toByteArray()
                termView.mEmulator.append(txt, txt.size)
            }
            rule.waitForIdle()
            val linkX = termView.getPointX(3) + 2f
            val linkY = (termView.getPointY(0) + termView.getPointY(1)) / 2f
            val plainY = (termView.getPointY(1) + termView.getPointY(2)) / 2f

            // 1. DOWN/UP on terminal link, then offer page BEFORE single-tap confirmation fires -> NO LinkDialog over the page!
            val t0 = SystemClock.uptimeMillis()
            rule.runOnIdle {
                termView.onTouchEvent(MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, linkX, linkY, 0))
                termView.onTouchEvent(MotionEvent.obtain(t0, t0 + 20, MotionEvent.ACTION_UP, linkX, linkY, 0))
            }
            send("page.request", """"page":{"page":"$page1","offer":1,"token":"T1","identity":"p1.example","javascript":false,"navigation":false,"pane":"$paneId","source":{"url":{"_0":"https://p1.example/"}}}""")
            rule.waitUntil(5_000) { stream.pages.isCoveredNow }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
            rule.waitForIdle()
            assertEquals("deferred terminal tap must not open LinkDialog over covering page", 0, rule.onAllNodes(androidx.compose.ui.test.hasTestTag("link-address")).fetchSemanticsNodes().size)
            send("page.close", """"page":{"page":"$page1","reason":"closed"}""")
            rule.waitUntil(5_000) { !stream.pages.isCoveredNow && termView.isFocusable }

            // 2. DOWN/UP on plain terminal row, then cover AND immediately uncover within confirmation delay -> NO old IME request!
            val t1 = SystemClock.uptimeMillis()
            rule.runOnIdle {
                imm.hideSoftInputFromWindow(termView.windowToken, 0)
                termView.onTouchEvent(MotionEvent.obtain(t1, t1, MotionEvent.ACTION_DOWN, linkX, plainY, 0))
                termView.onTouchEvent(MotionEvent.obtain(t1, t1 + 20, MotionEvent.ACTION_UP, linkX, plainY, 0))
            }
            send("page.request", """"page":{"page":"$page2","offer":2,"token":"T2","identity":"p2.example","javascript":false,"navigation":false,"pane":"$paneId","source":{"url":{"_0":"https://p2.example/"}}}""")
            val dl = System.currentTimeMillis() + 3_000
            while (!stream.pages.isCoveredNow && System.currentTimeMillis() < dl) Thread.sleep(10)
            send("page.close", """"page":{"page":"$page2","reason":"closed"}""")
            while (stream.pages.isCoveredNow && System.currentTimeMillis() < dl) Thread.sleep(10)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
            rule.waitForIdle()
            assertFalse("cover+immediate-uncover must fence old single-tap IME request", immShadow.isSoftInputVisible)

            // 3. Existing terminal LinkDialog is dismissed when a page takes over!
            val t2 = SystemClock.uptimeMillis()
            rule.runOnIdle {
                termView.onTouchEvent(MotionEvent.obtain(t2, t2, MotionEvent.ACTION_DOWN, linkX, linkY, 0))
                termView.onTouchEvent(MotionEvent.obtain(t2, t2 + 20, MotionEvent.ACTION_UP, linkX, linkY, 0))
            }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400))
            rule.waitUntil(3_000) { rule.onAllNodes(androidx.compose.ui.test.hasTestTag("link-address")).fetchSemanticsNodes().isNotEmpty() }
            send("page.request", """"page":{"page":"$page3","offer":3,"token":"T3","identity":"p3.example","javascript":false,"navigation":false,"pane":"$paneId","source":{"url":{"_0":"https://p3.example/"}}}""")
            rule.waitUntil(5_000) { stream.pages.isCoveredNow && rule.onAllNodes(androidx.compose.ui.test.hasTestTag("link-address")).fetchSemanticsNodes().isEmpty() }
            // 4. Fast cover+uncover between frozen Compose frames:
            //    (a) Async openOriginal failure returning AFTER cover+uncover (epoch changed) must NOT open full-screen ImageViewer!
            //    (b) Epoch StateFlow still triggers recomposition + LaunchedEffect(covered, coverEpoch), retiring old IC while fresh IC types!
            send("page.close", """"page":{"page":"$page3","reason":"closed"}""")
            rule.waitUntil(5_000) { !stream.pages.isCoveredNow && termView.isFocusable }
            val preBurstIc = rule.runOnIdle { termView.onCreateInputConnection(android.view.inputmethod.EditorInfo()) }
            val img = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
            rule.runOnIdle { termView.mClient.onOpenImage(img, "\uD83D\uDDBC /Users/me/pic.png", 0, 1) }
            assertNotNull("openOriginal captured callback", pendingOriginalCb)
            val epBeforeImg = stream.pages.coverEpoch
            rule.mainClock.autoAdvance = false
            send("page.request", """"page":{"page":"$page3","offer":4,"token":"T4","identity":"p4.example","javascript":false,"navigation":false,"pane":"$paneId","source":{"url":{"_0":"https://p4.example/"}}}""")
            while (!stream.pages.isCoveredNow && System.currentTimeMillis() < dl + 3_000) Thread.sleep(10)
            send("page.close", """"page":{"page":"$page3","reason":"closed"}""")
            while ((stream.pages.isCoveredNow || stream.pages.coverEpoch < epBeforeImg + 2) && System.currentTimeMillis() < dl + 3_000) Thread.sleep(10)
            rule.mainClock.autoAdvance = true
            rule.waitForIdle()
            while (mac.attachInput.poll() != null) {}
            assertFalse("old IC from before fast cover+uncover rejects commits", rule.runOnIdle { preBurstIc.commitText("dead", 1) })
            val postBurstIc = rule.runOnIdle { termView.onCreateInputConnection(android.view.inputmethod.EditorInfo()) }
            assertTrue("fresh IC after fast cover+uncover accepts commits", rule.runOnIdle { postBurstIc.commitText("live", 1) })
            val liveOut = buildString {
                val end = System.currentTimeMillis() + 2_000
                while (System.currentTimeMillis() < end && !contains("live")) {
                    mac.attachInput.poll(25, java.util.concurrent.TimeUnit.MILLISECONDS)?.let { append(it.toChar()) }
                }
            }
            assertTrue("fresh IC typed cleanly after fast cover+uncover: '$liveOut'", liveOut.contains("live"))
            // Now fail the earlier openOriginal request -> MUST NOT open full-screen ImageViewer!
            pendingOriginalCb!!.invoke(false)
            shadowOf(Looper.getMainLooper()).idle()
            rule.waitForIdle()
            assertEquals("retired image tap must not open ImageViewer after cover+uncover", 0, rule.onAllNodes(androidx.compose.ui.test.hasContentDescription(rule.activity.getString(dev.agdroid.R.string.close))).fetchSemanticsNodes().size)
        } finally {
            stream.close()
            controller.close()
            Thread.sleep(150)
            mac.close()
        }
    }

    @Test fun sameUuidOriginCloseAndReofferWhileHiddenShowsReplacementVisibly() {
        val mac = dev.agdroid.ssh.FakeMac()
        val phone = dev.agdroid.ssh.ecKeyPair().also { mac.allowed += dev.agdroid.ssh.ecOpenSsh(it) }
        val paneId = "11111111-1111-1111-1111-111111111111"
        val reusedId = "6AC1F12D-6865-4A48-9E7D-51A055FFBBC1"
        val pane = dev.agdroid.core.CatalogPane(paneId, "agterm-11111111111111111111111111111111", dev.agdroid.core.CatalogEndpoint("/Applications/agterm.app/Contents/MacOS/zmx", "/Users/me/zmx"))
        val openConn = { dev.agdroid.ssh.HostConnection.open("127.0.0.1", mac.port, "me", dev.agdroid.ssh.HostCheck.Pinned(mac.hostKeyLine), dev.agdroid.ssh.HostConnection.Auth.Key(phone)) }
        val controller = PaneController(openConn, pane, agent = false, openDeadlineMs = 10_000, redrawDelayMs = 100, backoffMs = { 50 })
        val stream = dev.agdroid.ssh.PresentStream(openConn, "S", paneId, backoffMs = { 50 })
        var rev = 10
        fun send(kind: String, body: String) { mac.presentOut!!("""{"gen":7,"kind":"$kind","rev":${rev++},$body}""") }
        fun allViews(root: View): List<View> = listOf(root) + if (root is ViewGroup) (0 until root.childCount).flatMap { allViews(root.getChildAt(it)) } else emptyList()

        try {
            rule.setContent {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    TerminalScreen("live", controller, stream = stream)
                }
            }
            rule.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                controller.state.value == PaneController.Phase.Live && stream.link.value == dev.agdroid.ssh.PresentStream.Link.LIVE
            }
            rule.waitForIdle()
            mac.awaitPresent { it.contains("lead.report") && it.contains(paneId) }
            val decor = rule.activity.window.decorView
            val termView = allViews(decor).filterIsInstance<TerminalView>().single()
            val hideLabel = rule.activity.getString(dev.agdroid.R.string.page_hide)

            // 1. Offer page A and hide it via PageBar.
            send("page.request", """"page":{"page":"$reusedId","offer":1,"token":"T1","identity":"first.example","javascript":false,"navigation":false,"pane":"$paneId","source":{"url":{"_0":"https://first.example/"}}}""")
            rule.waitUntil(5_000) { rule.onAllNodes(androidx.compose.ui.test.hasText("first.example")).fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithContentDescription(hideLabel).performClick()
            rule.waitUntil(5_000) { !stream.pages.isCoveredNow && rule.onAllNodes(androidx.compose.ui.test.hasTestTag("page-show")).fetchSemanticsNodes().isNotEmpty() }
            val oldAdmission = stream.pages.shown.value.single().admission

            // 2. Freeze Main's next Compose frame -> send queued Hide command for admission 1, then origin closes A and
            //    immediately reoffers the SAME UUID as admission 2! Neither stale hidden state nor queued Hide may hide admission 2!
            rule.mainClock.autoAdvance = false
            send("page.command", """"page":{"page":"$reusedId","seq":9,"action":"hide"}""")
            send("page.close", """"page":{"page":"$reusedId","reason":"replaced"}""")
            send("page.request", """"page":{"page":"$reusedId","offer":2,"token":"T2","identity":"reoffered.example","javascript":false,"navigation":false,"pane":"$paneId","source":{"url":{"_0":"https://reoffered.example/"}}}""")
            val dl = System.currentTimeMillis() + 3_000
            while (System.currentTimeMillis() < dl) {
                val cur = stream.pages.shown.value.singleOrNull()
                if (cur != null && cur.admission != oldAdmission) break
                Thread.sleep(10)
            }
            rule.mainClock.autoAdvance = true
            rule.waitUntil(5_000) { rule.onAllNodes(androidx.compose.ui.test.hasText("reoffered.example")).fetchSemanticsNodes().isNotEmpty() }
            rule.waitForIdle()

            // Replacement MUST be visible, interactive, and NOT hidden by stale UUID state or queued Hide!
            assertTrue("reoffered replacement covers terminal", stream.pages.isCoveredNow)
            assertEquals("page-show chip absent while replacement is visible", 0, rule.onAllNodes(androidx.compose.ui.test.hasTestTag("page-show")).fetchSemanticsNodes().size)
            val web = allViews(decor).filterIsInstance<android.webkit.WebView>().single()
            assertEquals("replacement WebView is VISIBLE", View.VISIBLE, web.visibility)
            assertTrue("replacement WebView is focusable", web.isFocusable)

            // A suspended text command completing from oldAdmission MUST NOT emit a page.result tagged with offer=2!
            while (mac.presentReceived.poll() != null) {}
            stream.pages.result(reusedId, seq = 42, ok = true, text = "stale-from-old", admission = oldAdmission)
            val staleFrame = mac.presentReceived.poll(150, java.util.concurrent.TimeUnit.MILLISECONDS)
            assertEquals("stale admission result must not be emitted under replacement offer", null, staleFrame)

            // 3. Clicking PageBar Hide on the replacement restores terminal input!
            while (mac.attachInput.poll() != null) {}
            rule.onNodeWithContentDescription(hideLabel).performClick()
            rule.waitUntil(5_000) { !stream.pages.isCoveredNow && termView.isFocusable && termView.hasFocus() }
            rule.onNodeWithText("Esc").performClick()
            val esc = mac.attachInput.poll(2, java.util.concurrent.TimeUnit.SECONDS)
            assertEquals("Esc writes to PTY after hiding replacement", 0x1b, esc)
            // 4. Closing a loading text page with an in-flight text command must NOT stall subsequent Hide commands on a replacement page!
            send("page.close", """"page":{"page":"$reusedId","reason":"done"}""")
            rule.waitUntil(5_000) { stream.pages.shown.value.isEmpty() }
            mac.pageTokens += "TLOAD"
            mac.pageFiles["/slow.txt"] = "text/plain" to "hello".toByteArray()
            send("page.request", """"page":{"page":"$reusedId","offer":3,"token":"TLOAD","identity":"slow.txt","javascript":false,"navigation":false,"pane":"$paneId","source":{"text":{"path":"/slow.txt"}}}""")
            rule.waitUntil(5_000) { rule.onAllNodes(androidx.compose.ui.test.hasText("slow.txt")).fetchSemanticsNodes().isNotEmpty() }
            // Send text command while WebView ready has not completed, then close & reoffer URL page, then send Hide!
            send("page.command", """"page":{"page":"$reusedId","seq":10,"action":"wrap","toggle":"on"}""")
            send("page.close", """"page":{"page":"$reusedId","reason":"closed-loading"}""")
            send("page.request", """"page":{"page":"$reusedId","offer":4,"token":"T4","identity":"after-text.example","javascript":false,"navigation":false,"pane":"$paneId","source":{"url":{"_0":"https://after-text.example/"}}}""")
            rule.waitUntil(5_000) { rule.onAllNodes(androidx.compose.ui.test.hasText("after-text.example")).fetchSemanticsNodes().isNotEmpty() }
            send("page.command", """"page":{"page":"$reusedId","seq":11,"action":"hide"}""")
            rule.waitUntil(5_000) { !stream.pages.isCoveredNow && rule.onAllNodes(androidx.compose.ui.test.hasTestTag("page-show")).fetchSemanticsNodes().isNotEmpty() }
        } finally {
            rule.mainClock.autoAdvance = true
            stream.close()
            controller.close()
            Thread.sleep(150)
            mac.close()
        }
    }
}
