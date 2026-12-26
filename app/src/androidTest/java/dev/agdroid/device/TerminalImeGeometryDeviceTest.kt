package dev.agdroid.device

import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.ActivityInfo
import android.graphics.Rect
import android.graphics.RectF
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.webkit.WebView
import android.widget.EditText
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.termux.terminal.RemotePty
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import com.termux.view.textselection.TextSelectionHandleView
import dev.agdroid.core.Hud
import dev.agdroid.core.HudPosition
import dev.agdroid.core.HudSpec
import dev.agdroid.core.PageSource
import dev.agdroid.core.PresentationPage
import dev.agdroid.ssh.PageServeClient
import dev.agdroid.ssh.PaneController
import dev.agdroid.ui.ComposeState
import dev.agdroid.ui.HudPanel
import dev.agdroid.ui.PageBars
import dev.agdroid.ui.PageControl
import dev.agdroid.ui.PageWeb
import dev.agdroid.ui.PaneOverlay
import dev.agdroid.ui.ReplayHold
import dev.agdroid.ui.TerminalChrome
import dev.agdroid.ui.TerminalKey
import dev.agdroid.ui.TerminalTestHostActivity
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.roundToInt

/**
 * Real-device / emulator verification of W12 terminal IME geometry, raised KeyBar touch absorption,
 * non-expanded overlay/HUD avoidance, top/bottom Compose prompt clearance, real window rotation,
 * cursor-following pan + manual-pan suspension, physical handle drag + real floating toolbar Copy,
 * and shifted link hit-testing.
 */
@RunWith(AndroidJUnit4::class)
class TerminalImeGeometryDeviceTest {

    @get:Rule val rule = createAndroidComposeRule<TerminalTestHostActivity>()

    private val device: UiDevice
        get() = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())

    @After fun restoreOrientation() {
        runCatching {
            device.setOrientationNatural()
            device.unfreezeRotation()
        }
        rule.runOnUiThread {
            rule.activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    private class FakePty : RemotePty {
        @Volatile lateinit var sink: RemotePty.Sink
        val resizes = CopyOnWriteArrayList<Pair<Int, Int>>()
        val written = StringBuffer()

        override fun start(columns: Int, rows: Int, s: RemotePty.Sink) {
            sink = s
        }

        override fun write(data: ByteArray, offset: Int, count: Int) {
            written.append(String(data, offset, count, Charsets.UTF_8))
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

    private class Harness(
        val pty: FakePty,
        val view: () -> TerminalView,
        val hold: ReplayHold,
        val compose: ComposeState,
        val keys: MutableList<TerminalKey>,
        val openedLinks: MutableList<String>,
        val resizeEvents: () -> Int,
        val setBounds: (Dp?, Dp?) -> Unit,
    )

    private fun mountChrome(
        initialWidth: Dp? = null,
        initialHeight: Dp? = null,
        covered: Boolean = false,
        coveredState: (@Composable () -> Boolean)? = null,
        writeKeysToPty: Boolean = false,
        overlay: @Composable androidx.compose.foundation.layout.BoxScope.() -> Unit = {},
    ): Harness {
        val pty = FakePty()
        var holder: TerminalView? = null
        val hold = ReplayHold { holder }
        val compose = ComposeState()
        val keys = CopyOnWriteArrayList<TerminalKey>()
        val openedLinks = CopyOnWriteArrayList<String>()
        var resizedCallbacks = 0
        val lastCover = intArrayOf(0)
        var boxWidth by mutableStateOf(initialWidth)
        var boxHeight by mutableStateOf(initialHeight)

        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                val isCovered = coveredState?.invoke() ?: covered
                var wasCovered by remember { mutableStateOf(isCovered) }
                androidx.compose.runtime.LaunchedEffect(isCovered) {
                    val v = holder
                    if (isCovered && v != null) {
                        if (v.isSelectingText) v.stopTextSelectionMode(true)
                        v.cancelActiveGestures()
                        if (v.hasFocus()) {
                            v.context.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                                .hideSoftInputFromWindow(v.windowToken, 0)
                            v.clearFocus()
                        }
                        v.isFocusable = false
                        v.isFocusableInTouchMode = false
                    } else if (!isCovered && v != null) {
                        v.isFocusable = true
                        v.isFocusableInTouchMode = true
                        if (wasCovered) v.requestFocus()
                    }
                    wasCovered = isCovered
                }
                val containerMod = if (boxWidth != null && boxHeight != null) {
                    Modifier.width(boxWidth!!).height(boxHeight!!)
                } else {
                    Modifier.fillMaxSize()
                }
                Box(containerMod) {
                    TerminalChrome(
                        title = "device-w12",
                        phase = PaneController.Phase.Live,
                        ctrl = false,
                        onTakeBack = {},
                        onKey = { key ->
                            keys += key
                            holder?.followCursorOnInput()
                            if (writeKeysToPty) {
                                key.bytes?.toByteArray()?.let { pty.write(it, 0, it.size) }
                            }
                        },
                        onCtrl = {},
                        onKeyboard = {
                            holder?.requestFocus()
                        },
                        compose = compose,
                        covered = isCovered,
                        overlay = overlay,
                        onBottomCover = { cover ->
                            lastCover[0] = cover
                            holder?.setBottomCover(cover)
                        },
                    ) { modifier ->
                        AndroidView(
                            modifier = modifier.testTag("terminal"),
                            factory = { ctx ->
                                TerminalView(ctx, null).apply {
                                    holder = this
                                    isFocusable = true
                                    isFocusableInTouchMode = true
                                    setTextSize(28)
                                    setHoldListener(object : TerminalView.HoldListener by hold {
                                        override fun onResized() {
                                            resizedCallbacks++
                                            hold.onResized()
                                        }
                                    })
                                    setTerminalViewClient(stubClient<TerminalViewClient> { name, args ->
                                        when (name) {
                                            "onOpenLink" -> {
                                                openedLinks += args!![0] as String
                                                null
                                            }
                                            "isTerminalViewSelected" -> true
                                            else -> null
                                        }
                                    })
                                    val session = TerminalSession(pty, 1000, stubClient<TerminalSessionClient> { name, args ->
                                        when (name) {
                                            "onTextChanged" -> {
                                                hold.output()
                                                onScreenUpdated()
                                            }
                                            "onCopyTextToClipboard" -> {
                                                val text = args!![1] as String
                                                ctx.getSystemService(ClipboardManager::class.java)
                                                    .setPrimaryClip(ClipData.newPlainText("terminal", text))
                                            }
                                            "onPasteTextFromClipboard" -> {
                                                val text = ctx.getSystemService(ClipboardManager::class.java)
                                                    .primaryClip?.getItemAt(0)?.coerceToText(ctx)?.toString()
                                                if (!text.isNullOrEmpty()) {
                                                    followCursorOnInput()
                                                    mEmulator?.paste(text)
                                                }
                                            }
                                        }
                                        null
                                    })
                                    setBottomCover(lastCover[0])
                                    attachSession(session)
                                    if (!covered) requestFocus()
                                }
                            },
                            update = { v -> v.setBottomCover(lastCover[0]) },
                        )
                    }
                }
            }
        }
        rule.waitUntil(5_000) { holder?.let { it.mEmulator != null && it.width > 0 && it.height > 0 } == true }
        rule.waitForIdle()
        return Harness(
            pty = pty,
            view = { holder!! },
            hold = hold,
            compose = compose,
            keys = keys,
            openedLinks = openedLinks,
            resizeEvents = { resizedCallbacks },
            setBounds = { w, h ->
                boxWidth = w
                boxHeight = h
            },
        )
    }

    /** Synchronously evaluates [block] on the UI thread (safe to call inside `rule.waitUntil` for main-thread-only TerminalBuffer reads). */
    private fun <T> readOnUi(block: () -> T): T {
        var value: T? = null
        rule.runOnUiThread { value = block() }
        @Suppress("UNCHECKED_CAST")
        return value as T
    }

    /**
     * Requires a genuine real root IME transition (no synthetic fallback) and waits until the observed root IME
     * inset crosses the nav-bar threshold and stays unchanged across consecutive frames (>= 250ms).
     * Returns the observed pair (imeBottomPx, navBottomPx).
     */
    private fun requireRealIme(target: View, visible: Boolean): Pair<Int, Int> {
        val navBottom = rule.runOnIdle {
            ViewCompat.getRootWindowInsets(rule.activity.window.decorView)
                ?.getInsets(WindowInsetsCompat.Type.navigationBars())?.bottom ?: 0
        }
        rule.runOnUiThread {
            val controller = WindowInsetsControllerCompat(rule.activity.window, target)
            if (visible) {
                target.requestFocus()
                controller.show(WindowInsetsCompat.Type.ime())
            } else {
                controller.hide(WindowInsetsCompat.Type.ime())
            }
        }
        var lastIme = -1
        var stableSince = SystemClock.uptimeMillis()
        rule.waitUntil(4_000) {
            val ime = ViewCompat.getRootWindowInsets(rule.activity.window.decorView)
                ?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: 0
            val matches = if (visible) ime > navBottom else ime <= navBottom
            val now = SystemClock.uptimeMillis()
            if (matches) {
                if (ime != lastIme) {
                    lastIme = ime
                    stableSince = now
                    false
                } else {
                    now - stableSince >= 250
                }
            } else {
                lastIme = ime
                stableSince = now
                false
            }
        }
        rule.waitForIdle()
        val observedIme = rule.runOnIdle {
            ViewCompat.getRootWindowInsets(rule.activity.window.decorView)
                ?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: 0
        }
        if (visible) {
            assertTrue("Expected real IME inset > navBottom ($navBottom), observed $observedIme", observedIme > navBottom)
        } else {
            assertTrue("Expected real IME inset <= navBottom ($navBottom), observed $observedIme", observedIme <= navBottom)
        }
        return observedIme to navBottom
    }

    private fun inside(v: View): List<View> =
        listOf(v) + if (v is ViewGroup) (0 until v.childCount).flatMap { inside(v.getChildAt(it)) } else emptyList()

    /** Computes rendered cell rect in TerminalView coordinates directly from renderer metrics & active transform (without getPointX/Y). */
    private fun renderedCellRect(view: TerminalView, colStart: Int, colEndExclusive: Int, row: Int): RectF {
        val scale = view.contentScale
        val ox = view.contentOffsetX
        val oy = view.contentOffsetY
        val fontW = view.mRenderer.fontWidth
        val lineH = view.mRenderer.fontLineSpacing.toFloat()
        val ascent = view.mRenderer.fontLineSpacingAndAscent.toFloat()
        val left = colStart * fontW * scale - ox
        val right = colEndExclusive * fontW * scale - ox
        val top = (ascent + (row - view.topRow) * lineH) * scale - oy
        val bottom = (ascent + (row + 1 - view.topRow) * lineH) * scale - oy
        return RectF(left, top, right, bottom)
    }

    @Test fun imeToggleComposeClearanceAndKeyBarGuardKeepPtyStable() {
        val h = mountChrome()
        val view = h.view()
        requireRealIme(view, false)

        val initialCols = view.mEmulator.mColumns
        val initialRows = view.mEmulator.mRows
        val initialHeight = view.height
        val resizesBeforeIme = h.pty.resizes.size
        val callbacksBeforeIme = h.resizeEvents()

        // Start on a freshly cleared shell with prompt on row 0, and enable mouse reporting to verify KeyBar touch guard.
        rule.runOnUiThread { h.pty.emit("\u001b[?1000h\u001b[2J\u001b[Hrow1$ ") }
        rule.waitUntil(2_000) { readOnUi { view.mEmulator.screen.transcriptText.contains("row1$") } }
        rule.waitForIdle()

        // 1. Real IME open + top-docked multiline Compose on freshly cleared shell -> row 0 top clears panel bottom AND stays above IME.
        val (imePx, navPx) = requireRealIme(view, true)
        rule.waitUntil(2_000) { view.bottomCover == imePx - navPx }
        rule.runOnUiThread { h.compose.atBottom = false; h.compose.open = true }
        rule.waitForIdle()
        rule.onNodeWithTag("compose-field").performTextInput("draft 1\ndraft 2\ndraft 3\ndraft 4")
        rule.waitForIdle()

        val composePanel = rule.onNodeWithTag("compose-panel").getBoundsInRoot()
        val termBounds = rule.onNodeWithTag("terminal").getBoundsInRoot()
        val density = rule.density.density
        val row0Cursor = RectF()
        rule.runOnIdle { view.getCursorBoundsInView(row0Cursor) }
        val row0TopRootPx = termBounds.top.value * density + row0Cursor.top
        assertTrue("row 0 top ($row0TopRootPx) clears multiline top-docked compose bottom (${composePanel.bottom.value * density})",
            row0TopRootPx >= composePanel.bottom.value * density - 1f)
        assertTrue("row 0 stays above IME: ${row0Cursor.bottom} <= ${view.visibleHeight}", row0Cursor.bottom <= view.visibleHeight + 1f)

        // Close Compose, test raised KeyBar outer padding & inter-cap gap taps with mouse reporting ON -> zero mouse bytes!
        rule.runOnUiThread { h.compose.text = ""; h.compose.open = false }
        rule.waitForIdle()
        val barBounds = rule.onNodeWithTag("keybar").getBoundsInRoot()
        val escBounds = rule.onNodeWithText("Esc").getBoundsInRoot()
        val tabBounds = rule.onNodeWithText("Tab").getBoundsInRoot()
        val rootLoc = IntArray(2)
        rule.runOnIdle { rule.activity.window.decorView.getLocationOnScreen(rootLoc) }

        val padX = (rootLoc[0] + (barBounds.left.value + 2f) * density).roundToInt()
        val padY = (rootLoc[1] + (barBounds.top.value + 2f) * density).roundToInt()
        val gapX = (rootLoc[0] + ((escBounds.right.value + tabBounds.left.value) / 2f) * density).roundToInt()
        val gapY = (rootLoc[1] + ((escBounds.top.value + escBounds.bottom.value) / 2f) * density).roundToInt()
        assertTrue("pad ($padX,$padY) is in KeyBar outer padding outside Esc",
            padX < (rootLoc[0] + escBounds.left.value * density) && padY < (rootLoc[1] + escBounds.top.value * density))
        assertTrue("gap ($gapX) lies strictly between Esc and Tab",
            gapX > (rootLoc[0] + escBounds.right.value * density) && gapX < (rootLoc[0] + tabBounds.left.value * density))
        device.click(padX, padY)
        device.click(gapX, gapY)
        rule.waitForIdle()
        assertEquals("padding/gap taps must send zero mouse bytes to hidden PTY", "", h.pty.written.toString())
        assertEquals(emptyList<TerminalKey>(), h.keys.toList())

        // Physical drag (1-2px slight movement) on actual Esc cap -> delivers 1 ESC key and 0 mouse bytes.
        val escX = (rootLoc[0] + ((escBounds.left.value + escBounds.right.value) / 2f) * density).roundToInt()
        val escY = (rootLoc[1] + ((escBounds.top.value + escBounds.bottom.value) / 2f) * density).roundToInt()
        device.drag(escX, escY, escX + 1, escY + 1, 4)
        rule.waitUntil(2_000) { h.keys.contains(TerminalKey.ESC) }
        assertEquals(listOf(TerminalKey.ESC), h.keys.toList())
        assertEquals("", h.pty.written.toString())

        // 2. Print to bottom row and toggle real IME + Compose bottom/top twice -> cursor always above cover, 0 PTY resizes.
        rule.runOnUiThread { h.pty.emit("\u001b[?1000l\r\n" + (1..initialRows + 12).joinToString("\r\n") { "prompt line $it" }) }
        rule.waitUntil(2_000) { readOnUi { view.mEmulator.screen.transcriptText.contains("prompt line ${initialRows + 12}") } }
        rule.waitForIdle()

        repeat(2) {
            requireRealIme(view, true)
            rule.waitUntil(2_000) { view.bottomCover > 0 && view.contentOffsetY > 0f }
            val cursor = RectF()
            rule.runOnIdle { view.getCursorBoundsInView(cursor) }
            assertTrue("bottom cursor $cursor above visibleHeight=${view.visibleHeight}", cursor.bottom <= view.visibleHeight + 1f)

            rule.runOnUiThread { h.compose.atBottom = true; h.compose.open = true }
            rule.waitForIdle()
            rule.onNodeWithTag("compose-field").performTextInput("ok")
            rule.runOnIdle { view.getCursorBoundsInView(cursor) }
            assertTrue("bottom cursor $cursor above compose-bottom cover", cursor.bottom <= view.visibleHeight + 1f)

            rule.runOnUiThread { h.compose.atBottom = false }
            rule.waitForIdle()
            rule.runOnIdle { view.getCursorBoundsInView(cursor) }
            assertTrue("bottom cursor $cursor above compose-top IME cover", cursor.bottom <= view.visibleHeight + 1f)

            rule.runOnUiThread { h.compose.text = ""; h.compose.open = false }
            rule.waitForIdle()

            requireRealIme(view, false)
            rule.waitUntil(2_000) { view.bottomCover == 0 }
            assertEquals(0f, view.contentOffsetY, 0.5f)
        }

        assertEquals(initialHeight, view.height)
        assertEquals(initialCols, view.mEmulator.mColumns)
        assertEquals(initialRows, view.mEmulator.mRows)
        assertEquals(resizesBeforeIme, h.pty.resizes.size)
        assertEquals(callbacksBeforeIme, h.resizeEvents())
        assertFalse(h.hold.opening)
    }

    @Test fun startWithRealImeAlreadyOpenKeepsFullPtySizeAndShiftsCursor() {
        val pty = FakePty()
        var preEditor: EditText? = null
        var holder: TerminalView? = null
        val hold = ReplayHold { holder }
        var showTerminal by mutableStateOf(false)
        var resizedCallbacks = 0
        val lastCover = intArrayOf(0)

        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Box(Modifier.fillMaxSize()) {
                    AndroidView(
                        modifier = Modifier.width(1.dp).height(1.dp),
                        factory = { ctx ->
                            EditText(ctx).apply {
                                preEditor = this
                                isFocusable = true
                                isFocusableInTouchMode = true
                            }
                        },
                    )
                    if (showTerminal) {
                        TerminalChrome(
                            title = "device-w12-preopen",
                            phase = PaneController.Phase.Live,
                            ctrl = false,
                            onTakeBack = {},
                            onKey = {},
                            onCtrl = {},
                            onBottomCover = { cover ->
                                lastCover[0] = cover
                                holder?.setBottomCover(cover)
                            },
                        ) { modifier ->
                            AndroidView(
                                modifier = modifier.testTag("terminal"),
                                factory = { ctx ->
                                    TerminalView(ctx, null).apply {
                                        holder = this
                                        isFocusable = true
                                        isFocusableInTouchMode = true
                                        setTextSize(28)
                                        setHoldListener(object : TerminalView.HoldListener by hold {
                                            override fun onResized() {
                                                resizedCallbacks++
                                                hold.onResized()
                                            }
                                        })
                                        setTerminalViewClient(stubClient<TerminalViewClient> { name, _ ->
                                            if (name == "isTerminalViewSelected") true else null
                                        })
                                        val session = TerminalSession(pty, 1000, stubClient<TerminalSessionClient> { name, _ ->
                                            if (name == "onTextChanged") {
                                                hold.output()
                                                onScreenUpdated()
                                            }
                                            null
                                        })
                                        setBottomCover(lastCover[0])
                                        attachSession(session)
                                        requestFocus()
                                    }
                                },
                                update = { v -> v.setBottomCover(lastCover[0]) },
                            )
                        }
                    }
                }
            }
        }
        rule.waitUntil(3_000) { preEditor != null }
        requireRealIme(preEditor!!, true)

        showTerminal = true
        rule.waitUntil(5_000) { holder?.let { it.mEmulator != null && it.width > 0 && it.height > 0 } == true }
        rule.waitForIdle()

        val view = holder!!
        val colsAtStart = view.mEmulator.mColumns
        val rowsAtStart = view.mEmulator.mRows
        val heightAtStart = view.height
        val resizesAtStart = pty.resizes.size
        val callbacksAtStart = resizedCallbacks

        rule.runOnUiThread {
            pty.emit((1..rowsAtStart + 6).joinToString("\r\n") { "started open $it" })
        }
        rule.waitUntil(2_000) { readOnUi { view.mEmulator.screen.transcriptText.contains("started open ${rowsAtStart + 6}") } }
        rule.waitForIdle()

        assertTrue("bottomCover active on start: ${view.bottomCover}", view.bottomCover > 0)
        val cursor = RectF()
        rule.runOnIdle { view.getCursorBoundsInView(cursor) }
        assertTrue("cursor $cursor above visibleHeight=${view.visibleHeight}", cursor.bottom <= view.visibleHeight + 1f)

        requireRealIme(view, false)
        rule.waitUntil(2_000) { view.bottomCover == 0 }
        assertEquals(heightAtStart, view.height)
        assertEquals(colsAtStart, view.mEmulator.mColumns)
        assertEquals(rowsAtStart, view.mEmulator.mRows)
        assertEquals(resizesAtStart, pty.resizes.size)
        assertEquals(callbacksAtStart, resizedCallbacks)
        assertEquals(0f, view.contentOffsetY, 0.5f)
    }

    @Test fun nonExpandedOverlayAndBottomHudStayAboveRaisedKeyBarWithRealIme() {
        val pageControl = PageControl()
        var pageLoaded = false
        val html = """
            <!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
            <style>html{margin:0;padding:0}
            body{margin:0;padding:8px;box-sizing:border-box;height:100dvh;display:flex;flex-direction:column;justify-content:space-between}</style></head><body>
            <input id="q" type="text" value="keep-me" style="width:100%;height:64px;font-size:18px;box-sizing:border-box;flex:0 0 auto" />
            <div id="out">waiting</div>
            <button id="go" type="button" style="width:100%;height:64px;font-size:18px;box-sizing:border-box;flex:0 0 auto" onclick="document.getElementById('out').textContent='clicked:'+document.getElementById('q').value">Submit</button>
            <script>
            window.__docToken=String(Date.now())+':'+Math.random();
            window.__ev=[];
            for(const t of ['touchstart','touchend','click','focusin']){
              document.addEventListener(t,e=>{
                const p=e.changedTouches&&e.changedTouches[0];
                const xy=p?Math.round(p.clientX)+','+Math.round(p.clientY):(e.clientX!=null?Math.round(e.clientX)+','+Math.round(e.clientY):'');
                window.__ev.push(t+':'+(e.target&&e.target.id?e.target.id:(e.target&&e.target.tagName))+'@'+xy);
              },true);
            }
            </script>
            </body></html>
        """.trimIndent()
        val htmlBytes = html.toByteArray(Charsets.UTF_8)
        val mainDocLoads = java.util.concurrent.atomic.AtomicInteger(0)
        val server = java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
        val serverThread = Thread({
            while (!server.isClosed) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                runCatching {
                    sock.use { s ->
                        s.soTimeout = 2_000
                        val reader = s.getInputStream().bufferedReader()
                        val requestLine = reader.readLine().orEmpty()
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        if (requestLine.startsWith("GET / ")) {
                            mainDocLoads.incrementAndGet()
                            val header = "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nCache-Control: no-store\r\nContent-Length: ${htmlBytes.size}\r\nConnection: close\r\n\r\n"
                            s.getOutputStream().write(header.toByteArray(Charsets.US_ASCII))
                            s.getOutputStream().write(htmlBytes)
                        } else if (requestLine.startsWith("GET /?p=lower ")) {
                            val lowerBytes = "<!doctype html><html><body><p id='lower'>lower</p></body></html>".toByteArray(Charsets.UTF_8)
                            val header = "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nCache-Control: no-store\r\nContent-Length: ${lowerBytes.size}\r\nConnection: close\r\n\r\n"
                            s.getOutputStream().write(header.toByteArray(Charsets.US_ASCII))
                            s.getOutputStream().write(lowerBytes)
                        } else {
                            val notFound = "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                            s.getOutputStream().write(notFound.toByteArray(Charsets.US_ASCII))
                        }
                        s.getOutputStream().flush()
                    }
                }
            }
        }, "w12-page-http").apply { isDaemon = true; start() }

        try {
        val paneId = "11111111-1111-1111-1111-111111111111"
        val lowerPageId = "11111111-2222-4333-8444-555555555551"
        val upperPageId = "22222222-3333-4444-8555-666666666662"
        val pages = dev.agdroid.ssh.PanePages(
            connect = { throw java.io.IOException("no ssh") },
            send = {},
        )
        val lowerPage = PresentationPage(
            page = lowerPageId,
            token = "tok-a",
            identity = "lower-a.example",
            source = PageSource.Url("http://127.0.0.1:${server.localPort}/?p=lower"),
            javascript = true,
            navigation = false,
        )
        val upperPage = PresentationPage(
            page = upperPageId,
            token = "tok-b",
            identity = "upper-b.example",
            source = PageSource.Url("http://127.0.0.1:${server.localPort}/"),
            javascript = true,
            navigation = false,
        )
        pages.request(dev.agdroid.core.Presentation.Frame.PageRequest(gen = 1, rev = 1, pageId = lowerPageId, offer = 1, pane = paneId, page = lowerPage), leading = true, pane = paneId)
        pages.request(dev.agdroid.core.Presentation.Frame.PageRequest(gen = 1, rev = 2, pageId = upperPageId, offer = 2, pane = null, page = upperPage), leading = true, pane = paneId)
        val bottomHud = Hud(pane = paneId, generation = 1, spec = HudSpec(message = "bottom hud", position = HudPosition.BOTTOM_CENTER), remaining = null)
        val bars = PageBars()

        val h = mountChrome(
            covered = true,
            coveredState = {
                val shown by pages.shown.collectAsState()
                shown.any { !it.state.hidden }
            },
            writeKeysToPty = true,
            overlay = {
                Box(Modifier.fillMaxSize().testTag("page-overlay")) {
                    PaneOverlay(pages, bars)
                    if (pages.shown.collectAsState().value.any { !it.state.hidden }) {
                        HudPanel(bottomHud, Color.Black, Color.White, 12f)
                    }
                }
            },
        )
        val view = h.view()
        fun allWebViews(): List<WebView> {
            fun walk(v: View): List<View> = listOf(v) + if (v is ViewGroup) (0 until v.childCount).flatMap { walk(v.getChildAt(it)) } else emptyList()
            return readOnUi { walk(rule.activity.window.decorView).filterIsInstance<WebView>() }
        }
        rule.waitUntil(5_000) {
            allWebViews().size == 2 &&
                pages.shown.value.firstOrNull { it.page.page == upperPageId }?.state?.load == "loaded"
        }
        requireRealIme(view, false)

        val webs = allWebViews()
        val lowerWebView: WebView = webs[0]
        val initialWebView: WebView = webs[1]
        assertEquals("lower stacked page A WebView must start INVISIBLE", View.INVISIBLE, readOnUi { lowerWebView.visibility })
        assertEquals("upper stacked page B WebView must start VISIBLE", View.VISIBLE, readOnUi { initialWebView.visibility })
        val initialHeight = view.height
        val resizesBefore = h.pty.resizes.size

        fun evalString(web: WebView, expr: String): String {
            val latch = java.util.concurrent.CountDownLatch(1)
            var result: String? = null
            rule.runOnUiThread {
                web.evaluateJavascript(expr) { raw ->
                    result = runCatching { (Json.parseToJsonElement(raw) as JsonPrimitive).content }.getOrDefault(raw)
                    latch.countDown()
                }
            }
            assertTrue("evaluateJavascript timed out: $expr", latch.await(2, java.util.concurrent.TimeUnit.SECONDS))
            return result!!
        }

        fun awaitWebFrame(web: WebView) {
            val latch = java.util.concurrent.CountDownLatch(1)
            rule.runOnUiThread {
                web.postVisualStateCallback(SystemClock.uptimeMillis(), object : WebView.VisualStateCallback() {
                    override fun onComplete(requestId: Long) { latch.countDown() }
                })
            }
            assertTrue("WebView visual state commit timed out", latch.await(3, java.util.concurrent.TimeUnit.SECONDS))
        }

        fun elementScreenCenter(web: WebView, id: String): Pair<Int, Int> {
            val rect = evalString(
                web,
                "(()=>{const r=document.getElementById('$id').getBoundingClientRect();" +
                    "return ((r.left+r.width/2)/window.innerWidth)+','+((r.top+r.height/2)/window.innerHeight);})()",
            )
            val parts = rect.split(",")
            val fracX = parts[0].toFloat()
            val fracY = parts[1].toFloat()
            val loc = IntArray(2)
            var w = 0
            var h = 0
            rule.runOnIdle {
                web.getLocationOnScreen(loc)
                w = web.width
                h = web.height
            }
            return (loc[0] + fracX * w).roundToInt() to (loc[1] + fracY * h).roundToInt()
        }

        rule.waitUntil(3_000) {
            initialWebView.width > 0 && initialWebView.height > 0 &&
                evalString(initialWebView, "String(window.innerWidth > 0 && window.innerHeight > 0)") == "true"
        }
        awaitWebFrame(initialWebView)
        val preImeInnerHeight = evalString(initialWebView, "String(window.innerHeight)").toFloat()
        val docTokenBefore = evalString(initialWebView, "String(window.__docToken)")
        val loadsBeforeIme = mainDocLoads.get()
        assertTrue("initial main document loaded at least once: $loadsBeforeIme", loadsBeforeIme >= 1)

        // Focus the real HTML <input> inside PageWeb via physical screen tap.
        val (inX, inY) = elementScreenCenter(initialWebView, "q")
        device.click(inX, inY)
        val focused = runCatching {
            rule.waitUntil(2_000) { evalString(initialWebView, "String(document.activeElement && document.activeElement.id)") == "q" }
            true
        }.getOrDefault(false)
        if (!focused) {
            device.click(inX, inY)
            val focusedRetry = runCatching {
                rule.waitUntil(2_000) { evalString(initialWebView, "String(document.activeElement && document.activeElement.id)") == "q" }
                true
            }.getOrDefault(false)
            if (!focusedRetry) {
                val diagLoc = IntArray(2)
                var diagInfo = ""
                rule.runOnIdle {
                    initialWebView.getLocationOnScreen(diagLoc)
                    diagInfo = "webLoc=(${diagLoc[0]},${diagLoc[1]}) ${initialWebView.width}x${initialWebView.height} " +
                        "webFocused=${initialWebView.hasFocus()} termFocused=${view.hasFocus()}"
                }
                val domDiag = evalString(
                    initialWebView,
                    "(()=>{const a=document.activeElement;const r=document.getElementById('q').getBoundingClientRect();" +
                        "const br=document.body.getBoundingClientRect();const el=document.elementFromPoint(r.left+r.width/2,r.top+r.height/2);" +
                        "return 'active='+(a?a.tagName+'#'+a.id:'null')+' qRect='+r.left+','+r.top+','+r.right+','+r.bottom+" +
                        "' bodyH='+br.height+' elAt='+(el?el.tagName+'#'+el.id:'null')+' inner='+window.innerWidth+'x'+window.innerHeight+' ev='+window.__ev.join('|');})()",
                )
                fail("Physical tap ($inX,$inY) did not focus <input id='q'>: $diagInfo $domDiag")
            }
        }

        // Wait for real root IME insets from tapping <input>; on emulators with a hardware keyboard attached,
        // Android suppresses implicit soft-IME show so explicitly request real IME on the focused WebView.
        val navBottom = rule.runOnIdle {
            ViewCompat.getRootWindowInsets(rule.activity.window.decorView)
                ?.getInsets(WindowInsetsCompat.Type.navigationBars())?.bottom ?: 0
        }
        val openedImplicitly = runCatching {
            var lastIme = -1
            var stableSince = SystemClock.uptimeMillis()
            rule.waitUntil(1_200) {
                val ime = ViewCompat.getRootWindowInsets(rule.activity.window.decorView)
                    ?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: 0
                val now = SystemClock.uptimeMillis()
                if (ime > navBottom) {
                    if (ime != lastIme) { lastIme = ime; stableSince = now; false } else now - stableSince >= 250
                } else { lastIme = ime; stableSince = now; false }
            }
            true
        }.getOrDefault(false)
        if (!openedImplicitly) {
            requireRealIme(initialWebView, true)
        }
        rule.waitForIdle()

        // Wait for WebView DOM viewport to reflow and commit a compositor frame at the shrunk overlay height.
        rule.waitUntil(3_000) {
            evalString(
                initialWebView,
                "String(window.innerHeight < ${preImeInnerHeight - 10f} && " +
                    "document.getElementById('go').getBoundingClientRect().bottom <= window.innerHeight + 1)",
            ) == "true"
        }
        awaitWebFrame(initialWebView)

        // Non-expanded PageWeb overlay and bottom HUD stay strictly above the raised KeyBar.
        val barBounds = rule.onNodeWithTag("keybar").getBoundsInRoot()
        val barTop = barBounds.top
        val overlayBounds = rule.onNodeWithTag("page-overlay").getBoundsInRoot()
        val hudBounds = rule.onNodeWithTag("pane-hud").getBoundsInRoot()
        assertTrue("overlay ${overlayBounds.bottom} <= keybar $barTop", overlayBounds.bottom <= barTop + 1.dp)
        assertTrue("hud ${hudBounds.bottom} <= keybar $barTop", hudBounds.bottom <= barTop + 1.dp)

        // Type a non-default value into the focused HTML <input> so a reload cannot silently pass via HTML initializer.
        device.executeShellCommand("input text typed")
        rule.waitUntil(2_000) { evalString(initialWebView, "document.getElementById('q').value").contains("typed") }
        val typedValue = evalString(initialWebView, "document.getElementById('q').value")
        assertTrue("non-default value typed into WebView input: '$typedValue'", typedValue != "keep-me" && typedValue.contains("typed"))

        // Physically tap the raised terminal KeyBar caps (Esc, Keyboard, Text) under real IME while PageWeb is focused ->
        // ZERO PTY bytes, ZERO keys, Compose stays closed, WebView keeps focus, TerminalView does NOT steal focus!
        val barLoc = IntArray(2)
        rule.runOnIdle { rule.activity.window.decorView.getLocationOnScreen(barLoc) }
        val density = rule.density.density
        val barTopScreenPx = barLoc[1] + barTop.value * density
        val barLeftPx = barLoc[0] + barBounds.left.value * density
        val barWidthPx = (barBounds.right - barBounds.left).value * density
        val barHeightPx = (barBounds.bottom - barBounds.top).value * density
        device.click((barLeftPx + barWidthPx * 0.08f).roundToInt(), (barTopScreenPx + barHeightPx * 0.28f).roundToInt()) // Esc
        device.click((barLeftPx + barWidthPx * 0.08f).roundToInt(), (barTopScreenPx + barHeightPx * 0.72f).roundToInt()) // Keyboard
        device.click((barLeftPx + barWidthPx * 0.22f).roundToInt(), (barTopScreenPx + barHeightPx * 0.72f).roundToInt()) // Text
        rule.waitForIdle()
        assertEquals("covered KeyBar must send zero PTY bytes", "", h.pty.written.toString())
        assertEquals("covered KeyBar must dispatch zero terminal keys", emptyList<TerminalKey>(), h.keys.toList())
        assertFalse("covered KeyBar must not open Text/Compose", h.compose.open)
        assertTrue("PageWeb must keep native focus when covered KeyBar tapped", readOnUi { initialWebView.hasFocus() })
        assertFalse("TerminalView must not steal focus under covering PageWeb", readOnUi { view.hasFocus() })

        // Physically tap the bottom HTML <button id="go"> -> reachable above IME & KeyBar, echoes typed non-default value!
        val (btnX, btnY) = elementScreenCenter(initialWebView, "go")
        assertTrue("HTML button center $btnY is above raised KeyBar top $barTopScreenPx", btnY < barTopScreenPx)
        device.click(btnX, btnY)
        rule.waitUntil(2_000) { evalString(initialWebView, "document.getElementById('out').textContent") == "clicked:$typedValue" }
        assertEquals(typedValue, evalString(initialWebView, "document.getElementById('q').value"))

        // Verify same WebView, same JS document token, single load, and preserved DOM BEFORE hiding via real production PageBar Hide!
        assertEquals("JS document instance must stay identical while IME open", docTokenBefore, evalString(initialWebView, "String(window.__docToken)"))
        assertEquals("PageWeb must not fetch/reload main document while IME open", loadsBeforeIme, mainDocLoads.get())
        assertEquals(typedValue, evalString(initialWebView, "document.getElementById('q').value"))
        assertEquals("clicked:$typedValue", evalString(initialWebView, "document.getElementById('out').textContent"))
        assertEquals(initialHeight, view.height)
        assertEquals(resizesBefore, h.pty.resizes.size)

        // Physically tap the REAL production PageBar Hide button WHILE THE REAL IME IS STILL OPEN ->
        // PageWeb deactivation must close the real IME, hide upper page B (INVISIBLE/0-width), reveal lower page A!
        val hideDesc = rule.activity.getString(dev.agdroid.R.string.page_hide)
        val hideUpperBounds = rule.onNodeWithContentDescription(hideDesc).getBoundsInRoot()
        device.click(
            (barLoc[0] + (hideUpperBounds.left.value + hideUpperBounds.right.value) * 0.5f * density).roundToInt(),
            (barLoc[1] + (hideUpperBounds.top.value + hideUpperBounds.bottom.value) * 0.5f * density).roundToInt(),
        )
        rule.waitUntil(4_000) {
            readOnUi {
                val ime = ViewCompat.getRootWindowInsets(rule.activity.window.decorView)
                    ?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: 0
                ime <= navBottom &&
                    !initialWebView.hasFocus() &&
                    initialWebView.visibility == View.INVISIBLE &&
                    lowerWebView.visibility == View.VISIBLE
            }
        }
        rule.waitForIdle()
        assertEquals("upper page B state marked hidden", true, pages.shown.value.first { it.page.page == upperPageId }.state.hidden)
        assertEquals("PageWeb must not reload main document on direct PageBar Hide", loadsBeforeIme, mainDocLoads.get())
        assertEquals("typed DOM preserved after direct PageBar Hide", typedValue, evalString(initialWebView, "document.getElementById('q').value"))
        assertEquals("submitted DOM preserved after direct PageBar Hide", "clicked:$typedValue", evalString(initialWebView, "document.getElementById('out').textContent"))

        // Physically tap the REAL production PageBar Hide button on lower page A -> both pages hidden, TerminalView regains native focus!
        val hideLowerBounds = rule.onNodeWithContentDescription(hideDesc).getBoundsInRoot()
        device.click(
            (barLoc[0] + (hideLowerBounds.left.value + hideLowerBounds.right.value) * 0.5f * density).roundToInt(),
            (barLoc[1] + (hideLowerBounds.top.value + hideLowerBounds.bottom.value) * 0.5f * density).roundToInt(),
        )
        rule.waitUntil(4_000) {
            readOnUi {
                !pages.isCoveredNow &&
                    lowerWebView.visibility == View.INVISIBLE &&
                    initialWebView.visibility == View.INVISIBLE &&
                    view.hasFocus()
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("page-show").assertExists()
        assertEquals(initialHeight, view.height)
        assertEquals(resizesBefore, h.pty.resizes.size)

        // Tap the terminal body with DEC mouse reporting enabled -> must reach TerminalView (NOT intercepted by hidden page)!
        rule.runOnUiThread { h.pty.emit("\u001b[?1000h\u001b[?1006h") }
        rule.waitForIdle()
        val termLoc = IntArray(2)
        rule.runOnIdle { view.getLocationOnScreen(termLoc) }
        device.click(termLoc[0] + view.width / 2, termLoc[1] + view.height / 2)
        rule.waitUntil(2_000) { h.pty.written.toString().contains("\u001b[<0;") }
        rule.runOnUiThread { h.pty.written.setLength(0); h.pty.emit("\u001b[?1000l\u001b[?1006l") }
        rule.waitForIdle()

        // KeyBar resumes sending PTY bytes once uncovered!
        val uncoveredBar = rule.onNodeWithTag("keybar").getBoundsInRoot()
        val uncEscX = (barLoc[0] + (uncoveredBar.left.value + (uncoveredBar.right.value - uncoveredBar.left.value) * 0.08f) * density).roundToInt()
        val uncEscY = (barLoc[1] + (uncoveredBar.top.value + (uncoveredBar.bottom.value - uncoveredBar.top.value) * 0.28f) * density).roundToInt()
        device.click(uncEscX, uncEscY)
        rule.waitUntil(2_000) { h.keys.contains(TerminalKey.ESC) }
        assertEquals("\u001b", h.pty.written.toString())
        } finally {
            runCatching { server.close() }
            serverThread.join(1_000)
        }
    }

    @Test fun realWindowRotationWithImeOpenResizesPhoneGridWhileKeptGridStaysFixed() {
        device.setOrientationNatural()
        val h = mountChrome()
        val view = h.view()
        requireRealIme(view, true)
        rule.waitUntil(2_000) { view.bottomCover > 0 }
        assertTrue("portrait leaves visible terminal room above cover", view.visibleHeight > 0)
        val portraitCursor = RectF()
        rule.runOnIdle { view.getCursorBoundsInView(portraitCursor) }
        assertTrue("cursor stays above cover in portrait: $portraitCursor <= ${view.visibleHeight}", portraitCursor.bottom <= view.visibleHeight + 1f)

        val portraitCols = view.mEmulator.mColumns
        val portraitRows = view.mEmulator.mRows
        val resizesBeforeRotate = h.pty.resizes.size

        // Rotate the actual emulator/device window to landscape while IME is open -> phone grid converges to landscape bounds.
        device.setOrientationLeft()
        rule.waitUntil(5_000) { view.mEmulator.mColumns > portraitCols && view.mEmulator.mRows < portraitRows }
        // Recheck real IME & bottomCover after rotation (re-request if platform closed IME during orientation change).
        requireRealIme(view, true)
        rule.waitUntil(2_000) { view.bottomCover > 0 }
        assertTrue("phone grid resized on real rotation", h.pty.resizes.size > resizesBeforeRotate)
        val landscapeCursor = RectF()
        rule.runOnIdle { view.getCursorBoundsInView(landscapeCursor) }
        val landscapeLineH = landscapeCursor.bottom - landscapeCursor.top
        if (view.visibleHeight >= landscapeLineH) {
            assertTrue("cursor stays above cover in landscape: $landscapeCursor <= ${view.visibleHeight}", landscapeCursor.bottom <= view.visibleHeight + 1f)
        } else {
            // On compact phone landscape screens, real landscape IME + KeyBar can cover the entire pane height (visibleHeight == 0):
            // verify the viewport stays valid (no negative/NaN shift) and closing/re-opening IME restores cursor visibility with 0 PTY resizes.
            assertTrue("visibleHeight non-negative: ${view.visibleHeight}", view.visibleHeight >= 0)
            assertTrue("contentOffsetY valid: ${view.contentOffsetY}", !view.contentOffsetY.isNaN() && view.contentOffsetY >= 0f)
            val landscapeResizes = h.pty.resizes.size
            requireRealIme(view, false)
            rule.waitUntil(2_000) { view.bottomCover == 0 }
            rule.runOnIdle { view.getCursorBoundsInView(landscapeCursor) }
            assertTrue("cursor visible after hiding landscape IME: $landscapeCursor <= ${view.visibleHeight}", landscapeCursor.bottom <= view.visibleHeight + 1f)
            requireRealIme(view, true)
            rule.waitUntil(2_000) { view.bottomCover > 0 }
            assertEquals("toggling IME in landscape must not resize PTY", landscapeResizes, h.pty.resizes.size)
        }

        // Switch to kept host-size grid (120x40) with IME still open, rotate back to portrait -> cols/rows stay fixed with zero new PTY resizes.
        rule.runOnUiThread { view.setFixedGrid(120, 40) }
        rule.waitUntil(2_000) { view.mEmulator.mColumns == 120 && view.mEmulator.mRows == 40 }
        requireRealIme(view, true)
        rule.waitUntil(2_000) { view.bottomCover > 0 }
        val resizesAfterFixed = h.pty.resizes.size

        device.setOrientationNatural()
        rule.waitUntil(5_000) { view.height > view.width }
        requireRealIme(view, true)
        rule.waitUntil(2_000) { view.bottomCover > 0 && view.visibleHeight > 0 }
        assertEquals(120, view.mEmulator.mColumns)
        assertEquals(40, view.mEmulator.mRows)
        assertEquals(resizesAfterFixed, h.pty.resizes.size)
        val restoredCursor = RectF()
        rule.runOnIdle { view.getCursorBoundsInView(restoredCursor) }
        assertTrue("cursor stays above cover after returning to portrait: $restoredCursor <= ${view.visibleHeight}", restoredCursor.bottom <= view.visibleHeight + 1f)
    }

    @Test fun manualPanSuspendsCursorFollowingAcrossOutputAndTypingRefollows() {
        val h = mountChrome()
        val view = h.view()
        rule.runOnUiThread { view.setFixedGrid(120, 40) }
        rule.waitUntil(2_000) { view.isFixedGrid }
        requireRealIme(view, true)

        // Pinch-zoom in so grid exceeds viewport in both axes.
        rule.runOnUiThread {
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
            view.onTouchEvent(twoFinger(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 120f, 220f, 220f, 220f))
            view.onTouchEvent(twoFinger(MotionEvent.ACTION_MOVE, 40f, 220f, 340f, 220f))
            view.onTouchEvent(twoFinger(MotionEvent.ACTION_UP, 40f, 220f, 340f, 220f))
            view.followCursorOnInput()
            h.pty.emit("\u001b[32;90Hcursor")
        }
        rule.waitUntil(2_000) { view.contentOffsetX > 0f && view.contentOffsetY > 0f }
        rule.waitForIdle()

        val cursor = RectF()
        rule.runOnIdle { view.getCursorBoundsInView(cursor) }
        assertTrue("cursor visible: $cursor", cursor.left >= -1f && cursor.right <= view.width + 1f && cursor.bottom <= view.visibleHeight + 1f)

        // Pan away with two fingers -> manual pan suspends auto-following.
        rule.runOnUiThread {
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
            view.onTouchEvent(twoFinger(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 100f, 150f, 200f, 150f))
            view.onTouchEvent(twoFinger(MotionEvent.ACTION_MOVE, 260f, 310f, 360f, 310f))
            view.onTouchEvent(twoFinger(MotionEvent.ACTION_UP, 260f, 310f, 360f, 310f))
        }
        rule.waitForIdle()
        assertFalse(view.isFollowingCursor)
        val pannedX = view.contentOffsetX
        val pannedY = view.contentOffsetY

        // Deliver output -> manual pan stays suspended.
        rule.runOnUiThread { h.pty.emit(" stream1\r\nstream2") }
        rule.waitUntil(2_000) { readOnUi { view.mEmulator.screen.transcriptText.contains("stream2") } }
        rule.waitForIdle()
        assertFalse(view.isFollowingCursor)
        assertEquals(pannedX, view.contentOffsetX, 1f)
        assertEquals(pannedY, view.contentOffsetY, 1f)

        // Type input -> resumes cursor following and brings cursor back into visible viewport.
        rule.runOnUiThread { view.inputCodePoint('z'.code, false, false) }
        rule.waitUntil(2_000) { view.isFollowingCursor }
        rule.waitForIdle()
        rule.runOnIdle { view.getCursorBoundsInView(cursor) }
        assertTrue("cursor refollowed: $cursor", cursor.left >= -1f && cursor.right <= view.width + 1f && cursor.bottom <= view.visibleHeight + 1f)
    }

    @Test fun zoomPanPhysicalHandleDragRealToolbarCopyAndShiftedLinkTap() {
        val h = mountChrome()
        val view = h.view()
        requireRealIme(view, false)

        val rows = view.mEmulator.mRows
        val filler = (1..rows - 3).joinToString("\r\n") { "line $it" }
        rule.runOnUiThread {
            h.pty.emit("$filler\r\npre 界漢語 post\r\nsee https://a.co/w12 ok\r\nprompt$")
        }
        rule.waitUntil(2_000) { readOnUi { view.mEmulator.screen.transcriptText.contains("prompt$") } }
        rule.waitForIdle()
        val linkRow = rule.runOnIdle { view.mEmulator.cursorRow - 1 }
        val wideRow = linkRow - 1

        // 1. Shift viewport with real settled IME cover and tap the shifted link via physical screen coordinates.
        requireRealIme(view, true)
        rule.waitUntil(2_000) { view.contentOffsetY > 0f }

        val viewLoc = IntArray(2)
        val linkCell = rule.runOnIdle {
            view.getLocationOnScreen(viewLoc)
            renderedCellRect(view, 8, 9, linkRow)
        }
        device.click((viewLoc[0] + linkCell.centerX()).roundToInt(), (viewLoc[1] + linkCell.centerY()).roundToInt())
        rule.waitUntil(2_000) { h.openedLinks.isNotEmpty() }
        assertEquals(listOf("https://a.co/w12"), h.openedLinks.toList())
        assertEquals("", h.pty.written.toString())

        // 2. Switch to kept grid, pinch-zoom & pan, physically long-press "pre", physically drag right handle across "界漢",
        //    verify toolbar anchor against independently computed rendered cell bounds, and tap actual floating toolbar "Copy".
        requireRealIme(view, false)
        rule.runOnUiThread {
            view.setFixedGrid(80, rows)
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
            view.onTouchEvent(twoFinger(MotionEvent.ACTION_MOVE, 60f, 180f, 320f, 180f))
            view.onTouchEvent(twoFinger(MotionEvent.ACTION_UP, 60f, 180f, 320f, 180f))
            h.pty.emit("\u001b[${wideRow + 1};1H")
            view.followCursorOnInput()
        }
        rule.waitUntil(2_000) { readOnUi { view.mEmulator.cursorRow == wideRow && view.mEmulator.cursorCol == 0 } }
        rule.waitForIdle()

        val preCell = rule.runOnIdle {
            view.getLocationOnScreen(viewLoc)
            renderedCellRect(view, 1, 2, wideRow)
        }
        // Physical long press on "pre" (~700ms hold at same point via UiDevice.drag with 0 displacement).
        val preScreenX = (viewLoc[0] + preCell.centerX()).roundToInt()
        val preScreenY = (viewLoc[1] + preCell.centerY()).roundToInt()
        device.drag(preScreenX, preScreenY, preScreenX, preScreenY, 140)
        rule.waitUntil(2_000) { readOnUi { view.isSelectingText && view.selectedText == "pre" } }

        // Physically drag the right selection handle onto the lead half of '漢' (col 6..7 -> edge col 7) to verify wide-cell snap.
        rule.waitUntil(2_000) {
            readOnUi { WindowInspector.getGlobalWindowViews().flatMap(::inside).filterIsInstance<TextSelectionHandleView>().size == 2 }
        }
        val handleLoc = IntArray(2)
        val dragTarget = rule.runOnIdle {
            val endHandle = WindowInspector.getGlobalWindowViews().flatMap(::inside)
                .filterIsInstance<TextSelectionHandleView>().last()
            endHandle.getLocationOnScreen(handleLoc)
            val fromX = handleLoc[0] + endHandle.width / 2
            val fromY = handleLoc[1] + endHandle.height / 2
            val targetCell = renderedCellRect(view, 6, 7, wideRow)
            val dx = (viewLoc[0] + targetCell.right - (viewLoc[0] + renderedCellRect(view, 0, 3, wideRow).right)).roundToInt()
            intArrayOf(fromX, fromY, fromX + dx, fromY)
        }
        device.drag(dragTarget[0], dragTarget[1], dragTarget[2], dragTarget[3], 25)
        rule.waitUntil(2_000) { readOnUi { view.selectedText == "pre 界漢" } }

        // Verify floating toolbar anchor rect against independently computed rendered cell bounds for cols [0, 8) on wideRow.
        val expectedBounds = rule.runOnIdle { renderedCellRect(view, 0, 8, wideRow) }
        val anchor = Rect()
        rule.runOnIdle { view.getSelectionContentRect(anchor) }
        assertEquals(expectedBounds.left.roundToInt().coerceIn(0, view.width), anchor.left)
        assertEquals(expectedBounds.right.roundToInt().coerceIn(anchor.left, view.width), anchor.right)
        assertEquals(expectedBounds.top.roundToInt().coerceIn(0, view.visibleHeight), anchor.top)
        assertTrue(anchor.bottom <= view.visibleHeight)

        // Tap the ACTUAL floating toolbar "Copy" button and verify clipboard receives "pre 界漢".
        val copyLabel = rule.runOnIdle { view.context.getString(com.termux.view.R.string.copy_text) }
        val copyBtn = device.wait(Until.findObject(By.text(copyLabel)), 2_000)
        assertNotNull("Floating selection toolbar '$copyLabel' button not found", copyBtn)
        copyBtn.click()
        rule.waitUntil(2_000) { !view.isSelectingText }

        val copied = rule.runOnIdle {
            rule.activity.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text?.toString()
        }
        assertEquals("pre 界漢", copied)
        assertEquals("", h.pty.written.toString())

        // 3. Real popup-boundary handle drag WITH REAL IME OPEN: one continuous platform swipe down across the IME cover
        //    boundary and back up before lifting must preserve popup touch capture, update selection cleanly, show the
        //    floating toolbar, and copy the exact visible selection without any hidden rows.
        rule.runOnUiThread {
            view.setFixedGrid(0, 0)
            h.pty.emit("\u001b[2J\u001b[H" + (0 until rows).joinToString("\r\n") { "b${it}_tok" } + "\u001b[1;1H")
        }
        rule.waitUntil(2_000) { readOnUi { view.mEmulator.screen.transcriptText.contains("b${rows - 1}_tok") } }
        requireRealIme(view, true)
        rule.waitUntil(2_000) { view.bottomCover > 0 && view.visibleHeight > 0 }
        val maxVisRow = rule.runOnIdle { view.maxVisibleRow }
        assertTrue("some rows hidden under real IME cover: maxVisRow=$maxVisRow < ${rows - 2}", maxVisRow < rows - 2)
        val startRow = if (maxVisRow >= 8) 5 else 2
        val targetBackRow = minOf(startRow + 2, maxVisRow - 1)
        assertTrue("room above cover for boundary round-trip drag: startRow=$startRow targetBackRow=$targetBackRow", targetBackRow > startRow)

        val startCell = rule.runOnIdle {
            view.getLocationOnScreen(viewLoc)
            renderedCellRect(view, 1, 2, startRow)
        }
        val startWord = "b${startRow}_tok"
        val startX = (viewLoc[0] + startCell.centerX()).roundToInt()
        val startY = (viewLoc[1] + startCell.centerY()).roundToInt()
        device.drag(startX, startY, startX, startY, 140)
        rule.waitUntil(2_000) { readOnUi { view.isSelectingText && view.selectedText == startWord } }
        rule.waitUntil(2_000) {
            readOnUi {
                val hs = WindowInspector.getGlobalWindowViews().flatMap(::inside).filterIsInstance<TextSelectionHandleView>()
                hs.size == 2 && hs.all { it.width > 0 && it.height > 0 }
            }
        }
        val boundaryPath = rule.runOnIdle {
            view.getLocationOnScreen(viewLoc)
            val endHandle = WindowInspector.getGlobalWindowViews().flatMap(::inside)
                .filterIsInstance<TextSelectionHandleView>()
                .maxBy { h -> val l = IntArray(2); h.getLocationOnScreen(l); l[0] }
            endHandle.getLocationOnScreen(handleLoc)
            val fromX = handleLoc[0] + endHandle.width / 2
            val fromY = handleLoc[1] + endHandle.height / 2
            val pastCoverY = viewLoc[1] + view.visibleHeight + 120
            val backDeltaY = (renderedCellRect(view, 0, 6, targetBackRow).bottom - renderedCellRect(view, 0, 6, startRow).bottom).roundToInt()
            val backUpY = fromY + backDeltaY
            arrayOf(
                android.graphics.Point(fromX, fromY),
                android.graphics.Point(fromX, pastCoverY),
                android.graphics.Point(fromX, backUpY),
                // Repeat final point because UiDevice.swipe stops ACTION_MOVE at step (segmentSteps - 1) before ACTION_UP.
                android.graphics.Point(fromX, backUpY),
            )
        }
        device.swipe(boundaryPath, 24)
        val expectedBoundarySelection = (startRow..targetBackRow).joinToString("\n") { "b${it}_tok" }
        val reached = runCatching {
            rule.waitUntil(2_000) { readOnUi { view.selectedText == expectedBoundarySelection } }
            true
        }.getOrDefault(false)
        if (!reached) {
            val diag = readOnUi {
                "selected='${view.selectedText}' selecting=${view.isSelectingText} topRow=${view.topRow} " +
                    "offsetY=${view.contentOffsetY} visibleH=${view.visibleHeight} maxVisRow=${view.maxVisibleRow} " +
                    "viewLoc=(${viewLoc[0]},${viewLoc[1]}) handleLoc=(${handleLoc[0]},${handleLoc[1]}) " +
                    "path=${boundaryPath.joinToString("->") { "(${it.x},${it.y})" }}"
            }
            assertEquals("boundary swipe mismatch ($diag)", expectedBoundarySelection, readOnUi { view.selectedText })
        }

        val boundaryCopyBtn = device.wait(Until.findObject(By.text(copyLabel)), 2_000)
        assertNotNull("Floating selection toolbar '$copyLabel' must return after boundary round-trip drag", boundaryCopyBtn)
        boundaryCopyBtn.click()
        rule.waitUntil(2_000) { !view.isSelectingText }

        val copiedBoundary = rule.runOnIdle {
            rule.activity.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text?.toString()
        }
        assertEquals(expectedBoundarySelection, copiedBoundary)
        assertFalse(copiedBoundary.orEmpty().contains("b${maxVisRow + 1}_tok"))
        assertEquals("", h.pty.written.toString())
    }
}
