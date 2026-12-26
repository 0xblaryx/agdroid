package dev.agdroid.ui

import android.content.Context
import android.view.InputDevice
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.webkit.WebView
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker as ComposeVelocityTracker
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import dev.agdroid.core.PageSwipe
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Проверка горизонтальной прокрутки в затронутой точке WebView:
 * бит [SCROLL_LEFT] — можно листать влево (палец вправо, `dx > 0`),
 * бит [SCROLL_RIGHT] — можно листать вправо (палец влево, `dx < 0`).
 */
interface HorizontalScrollProbe {
    /** Запускает проверку на `ACTION_DOWN`; возвращает false, если JS-проба недоступна (JS выключен). */
    fun probe(x: Float, y: Float, onResult: (mask: Int) -> Unit): Boolean

    companion object {
        const val SCROLL_LEFT = 1
        const val SCROLL_RIGHT = 2
    }
}

/**
 * WebView с сигналом горизонтального overscroll от Chromium: для страниц с выключенным JS позволяет
 * без включения JavaScript отличить упор в границу с нулевой прокруткой (`overScrollBy` с полным post-slop сдвигом)
 * от прокрутки вложенных `<pre>`/`<table>`.
 */
internal class SwipeWebView(context: Context) : WebView(context) {
    /** Вызывается при касании, когда ни один вложенный и корневой scroller не потребил горизонтальный сдвиг (`deltaX < 0` — левый край, `deltaX > 0` — правый). */
    var onHorizontalOverscroll: ((deltaX: Int) -> Unit)? = null

    override fun overScrollBy(
        deltaX: Int,
        deltaY: Int,
        scrollX: Int,
        scrollY: Int,
        scrollRangeX: Int,
        scrollRangeY: Int,
        maxOverScrollX: Int,
        maxOverScrollY: Int,
        isTouchEvent: Boolean,
    ): Boolean {
        if (isTouchEvent && deltaX != 0 && abs(deltaX) > abs(deltaY)) {
            onHorizontalOverscroll?.invoke(deltaX)
        }
        return super.overScrollBy(
            deltaX, deltaY, scrollX, scrollY,
            scrollRangeX, scrollRangeY,
            maxOverScrollX, maxOverScrollY, isTouchEvent,
        )
    }
}

/**
 * Проба для Android [WebView]: проверяет вложенные `overflow-x: auto/scroll` контейнеры (`<pre>`, `<table>` и обёртки)
 * только когда JavaScript в WebView уже включён (политика JS-off не меняется). При выключенном JS возвращает false,
 * и обработчик опирается на подтверждение границы без предварительной прокрутки через [SwipeWebView.overScrollBy].
 */
internal class WebViewScrollProbe(private val webView: WebView) : HorizontalScrollProbe {
    override fun probe(x: Float, y: Float, onResult: (mask: Int) -> Unit): Boolean {
        if (!webView.settings.javaScriptEnabled) return false
        val w = webView.width
        val h = webView.height
        if (w <= 0 || h <= 0) return false
        val rx = (x / w.toFloat()).coerceIn(0f, 1f)
        val ry = (y / h.toFloat()).coerceIn(0f, 1f)
        val script = scrollProbeScript(rx, ry)
        webView.evaluateJavascript(script) { raw ->
            val mask = raw?.trim()?.removeSurrounding("\"")?.toIntOrNull() ?: return@evaluateJavascript
            onResult(mask)
        }
        return true
    }

    companion object {
        /** Чистый read-only запрос геометрии прокрутки в затронутом элементе, shadow DOM, same-origin iframe и их предках (без изменения DOM). */
        internal fun scrollProbeScript(rx: Float, ry: Float): String = """(() => {
try {
  const vv = window.visualViewport;
  const vw = vv ? vv.width : window.innerWidth;
  const vh = vv ? vv.height : window.innerHeight;
  const ox = vv ? vv.offsetLeft : 0;
  const oy = vv ? vv.offsetTop : 0;
  let x = ox + $rx * vw;
  let y = oy + $ry * vh;
  let doc = document;
  let win = window;
  let left = false, right = false;
  if (vv && vv.scale > 1.01) {
    if (vv.offsetLeft > 1) left = true;
    const lw = doc.documentElement ? doc.documentElement.clientWidth : win.innerWidth;
    if (vv.offsetLeft + vv.width < lw - 1) right = true;
  }
  const check = (node, root, d, w, propBody) => {
    if (!node || node.scrollWidth <= node.clientWidth + 1) return;
    if (!root && propBody && node === d.body) return;
    const st = w.getComputedStyle(node);
    let ov = st.overflowX;
    if (root && propBody && node === d.documentElement) {
      ov = w.getComputedStyle(d.body).overflowX;
    }
    if (!root && ov !== 'auto' && ov !== 'scroll' && ov !== 'overlay') return;
    if (root && (ov === 'hidden' || ov === 'clip')) return;
    const sl = node.scrollLeft;
    if (st.direction === 'rtl') {
      const min = -(node.scrollWidth - node.clientWidth);
      if (sl > min + 1.5) left = true;
      if (sl < -1.5) right = true;
    } else {
      if (sl > 1.5) left = true;
      if (sl + node.clientWidth < node.scrollWidth - 1.5) right = true;
    }
  };
  const nextFlat = (cur) => cur.assignedSlot || cur.parentElement || (cur.getRootNode && cur.getRootNode().host) || null;
  const walk = (start, d, w) => {
    const se = d.scrollingElement || d.documentElement;
    const hs = d.documentElement && d.body ? w.getComputedStyle(d.documentElement) : null;
    const bs = hs ? w.getComputedStyle(d.body) : null;
    const noProp = (st) => /\b(layout|paint|strict|content)\b/.test(st.contain || '') ||
      (st.contentVisibility && st.contentVisibility !== 'visible');
    const propBody = !!(hs && bs && hs.overflowX === 'visible' && hs.overflowY === 'visible' &&
      bs.overflowX !== 'clip' && bs.overflowY !== 'clip' && !noProp(hs) && !noProp(bs));
    let cur = start, n = 0;
    while (cur && n++ < 256) {
      check(cur, cur === se, d, w, propBody);
      cur = nextFlat(cur);
    }
    check(se, true, d, w, propBody);
  };
  const badTransform = (node, w) => {
    let cur = node, n = 0;
    while (cur && n++ < 256) {
      const st = w.getComputedStyle(cur);
      if (st.rotate && st.rotate !== 'none') return true;
      if (st.scale && st.scale !== 'none' && st.scale.split(/\s+/).some(v => !(parseFloat(v) > 0))) return true;
      const t = st.transform;
      if (t && t !== 'none') {
        if (!t.startsWith('matrix(')) return true;
        const p = t.slice(7, -1).split(',').map(Number);
        if (p.length !== 6 || p.some(Number.isNaN) || Math.abs(p[1]) > 1e-4 || Math.abs(p[2]) > 1e-4 || p[0] <= 0 || p[3] <= 0) return true;
      }
      cur = nextFlat(cur);
    }
    return false;
  };
  let el = doc.elementFromPoint(x, y);
  for (let depth = 0; el && depth < 8; depth++) {
    while (el && el.shadowRoot) {
      const inner = el.shadowRoot.elementFromPoint(x, y);
      if (!inner || inner === el) break;
      el = inner;
    }
    walk(el, doc, win);
    if (el.tagName !== 'IFRAME') break;
    let cd, cw;
    try { cd = el.contentDocument; cw = el.contentWindow; } catch (_) { return 3; }
    if (!cd || !cw) return 3;
    const r = el.getBoundingClientRect();
    const ow = el.offsetWidth, oh = el.offsetHeight;
    if (ow <= 0 || oh <= 0 || r.width <= 0 || r.height <= 0 || badTransform(el, win)) return 3;
    const ist = win.getComputedStyle(el);
    const sx = r.width / ow, sy = r.height / oh;
    x = (x - r.left) / sx - (parseFloat(ist.borderLeftWidth) || 0) - (parseFloat(ist.paddingLeft) || 0);
    y = (y - r.top) / sy - (parseFloat(ist.borderTopWidth) || 0) - (parseFloat(ist.paddingTop) || 0);
    doc = cd;
    win = cw;
    el = doc.elementFromPoint(x, y);
  }
  return (left ? 1 : 0) | (right ? 2 : 0);
} catch (_) { return 3; }
})()"""
    }
}

/**
 * Обработчик бокового свайпа поверх [WebView] (iOS `PageLayer.swift` `PageSwipe`):
 * - игнорирует системные краевые зоны Android Back (слева и справа, минимум 20 dp);
 * - уступает вертикальной прокрутке, многопальцевому щипку, отмене и горизонтальной прокрутке элемента под пальцем;
 * - при JS-on ждёт ответа DOM-пробы о вложенных `<pre>`/`<table>`;
 * - при JS-off никогда не отвергает первый move до WebView и подтверждает границу через [onHorizontalOverscroll],
 *   только если до overscroll не было потреблено ни пикселя вложенной прокрутки;
 * - при захвате свайпа отменяет касание внутри WebView (`ACTION_CANCEL`), тянет вид на половину сдвига и откатывает за 200 мс.
 */
internal class PageSwipeTouchHandler(
    private val isInteractive: () -> Boolean,
    private val capabilities: () -> PageSwipe.Capabilities,
    private val scrollProbe: HorizontalScrollProbe,
    private val onCancelUnderlying: (MotionEvent) -> Unit,
    private val onAction: (PageSwipe.Action) -> Unit,
    private val systemGestureEdgesPx: (View) -> Pair<Int, Int> = ::readSystemGestureEdgesPx,
) {
    private enum class State { IDLE, PENDING, SWIPING, REJECTED }

    private var state = State.IDLE
    private var downRawX = 0f
    private var downRawY = 0f
    private var downWindowX = 0f
    private var rootWidthPx = 0f
    private var leftEdgeDp = PageSwipe.MIN_EDGE_DP
    private var rightEdgeDp = PageSwipe.MIN_EDGE_DP
    private var lockedAction: PageSwipe.Action? = null
    private var probeGen = 0
    private var probeActive = false
    private var probeMask: Int? = null
    /** Для JS-off: подтверждённая граница overscroll (-1 левый край / +1 правый край / 0 нет) и учёт post-slop ходов. */
    private var overscrollEdge = 0
    private var postSlopMoves = 0
    private var firstPostSlopPx = 0f
    private var velocity: VelocityTracker? = null

    /**
     * Подтверждение горизонтального overscroll от [SwipeWebView.overScrollBy] для JS-off (`deltaX < 0` — левый край,
     * `deltaX > 0` — правый). Принимается только на первом post-slop шаге и только если ни один целый пиксель не ушёл
     * во вложенный `<pre>`/`<table>` (`abs(deltaX) >= floor(firstPostSlopPx)`).
     */
    fun onHorizontalOverscroll(deltaX: Int) {
        if (state != State.PENDING || probeActive || deltaX == 0 || overscrollEdge != 0) return
        val mag = abs(deltaX).toFloat()
        val minZeroConsumed = kotlin.math.floor(firstPostSlopPx.toDouble()).toFloat()
        val maxZeroConsumed = kotlin.math.ceil(firstPostSlopPx.toDouble()).toFloat() + 1f
        if (postSlopMoves == 1 && firstPostSlopPx > 0f && mag in minZeroConsumed..maxZeroConsumed) {
            overscrollEdge = if (deltaX < 0) -1 else 1
        } else if (postSlopMoves > 0) {
            // Даже 1–2 px ушли во вложенный scroller: не превращаем упор в край в свайп навигации.
            state = State.REJECTED
        }
    }

    private fun trackRaw(event: MotionEvent) {
        val v = velocity ?: return
        // Смещение view.translationX двигает event.x; VelocityTracker кормим экранными координатами без джиттера.
        val raw = MotionEvent.obtain(event)
        raw.setLocation(event.rawX, event.rawY)
        v.addMovement(raw)
        raw.recycle()
    }

    fun onTouch(view: View, event: MotionEvent): Boolean {
        return when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> onDown(view, event)
            MotionEvent.ACTION_POINTER_DOWN -> onPointerDown(view)
            MotionEvent.ACTION_MOVE -> onMove(view, event)
            MotionEvent.ACTION_UP -> onUp(view, event)
            MotionEvent.ACTION_CANCEL -> onCancel(view)
            else -> state == State.SWIPING
        }
    }

    private fun onDown(view: View, event: MotionEvent): Boolean {
        clearVelocity()
        lockedAction = null
        probeMask = null
        probeActive = false
        overscrollEdge = 0
        postSlopMoves = 0
        firstPostSlopPx = 0f
        probeGen++

        if (!isInteractive() || !capabilities().any || event.isFromSource(InputDevice.SOURCE_MOUSE) || event.pointerCount > 1) {
            state = State.REJECTED
            return false
        }

        val density = view.resources.displayMetrics.density.coerceAtLeast(1f)
        val loc = IntArray(2)
        view.getLocationInWindow(loc)
        val rootW = (view.rootView?.width?.takeIf { it > 0 } ?: view.width).toFloat()
        val (leftPx, rightPx) = systemGestureEdgesPx(view)
        leftEdgeDp = maxOf(PageSwipe.MIN_EDGE_DP, leftPx / density)
        rightEdgeDp = maxOf(PageSwipe.MIN_EDGE_DP, rightPx / density)
        downWindowX = loc[0] + event.x
        rootWidthPx = rootW

        if (!PageSwipe.isInterior(downWindowX / density, rootWidthPx / density, leftEdgeDp, rightEdgeDp)) {
            state = State.REJECTED
            return false
        }

        downRawX = event.rawX
        downRawY = event.rawY
        state = State.PENDING
        velocity = VelocityTracker.obtain()
        trackRaw(event)

        val myGen = probeGen
        probeActive = scrollProbe.probe(event.x, event.y) { mask ->
            if (probeGen == myGen) probeMask = mask
        }
        return false
    }

    private fun onPointerDown(view: View): Boolean {
        val wasSwiping = state == State.SWIPING
        if (wasSwiping) snapBack(view)
        clearVelocity()
        lockedAction = null
        state = State.REJECTED
        return wasSwiping
    }

    private fun onMove(view: View, event: MotionEvent): Boolean {
        if (state == State.REJECTED || state == State.IDLE) return false
        if (event.pointerCount > 1) return onPointerDown(view)
        trackRaw(event)

        if (state == State.PENDING) {
            if (!isInteractive()) {
                state = State.REJECTED
                return false
            }
            val dx = event.rawX - downRawX
            val dy = event.rawY - downRawY
            val slop = ViewConfiguration.get(view.context).scaledTouchSlop
            if (dx * dx + dy * dy < slop * slop) return false
            if (!PageSwipe.starts(dx, dy)) {
                state = State.REJECTED
                return false
            }
            if (probeActive) {
                // JS-проба в полёте: никогда не крадём жест до ответа о вложенных <pre>/<table>, корне и visualViewport.
                // WebView.canScrollHorizontally(+1) здесь не вызываем: на дробном DPR Chromium оставляет зазор 1–2 физ. px
                // у правого края и возвращает true даже при scrollX == max.
                val mask = probeMask ?: return false
                val nestedScrolls = if (dx > 0f) (mask and HorizontalScrollProbe.SCROLL_LEFT) != 0
                else (mask and HorizontalScrollProbe.SCROLL_RIGHT) != 0
                if (nestedScrolls) {
                    state = State.REJECTED
                    return false
                }
            } else {
                // JS выключен: отдаём move в WebView (не отвергая до него!) и ждём подтверждения нулевой прокрутки от overScrollBy.
                val expectedEdge = if (dx > 0f) -1 else 1
                if (overscrollEdge != expectedEdge) {
                    val postSlop = (abs(dx) - slop).coerceAtLeast(1f)
                    postSlopMoves++
                    if (postSlopMoves == 1) firstPostSlopPx = postSlop
                    return false
                }
            }

            val density = view.resources.displayMetrics.density.coerceAtLeast(1f)
            val action = PageSwipe.actionFor(
                dx = dx,
                dy = dy,
                downX = downWindowX / density,
                width = rootWidthPx / density,
                capabilities = capabilities(),
                canScrollInDirection = false,
                leftEdge = leftEdgeDp,
                rightEdge = rightEdgeDp,
            )
            if (action == null) {
                state = State.REJECTED
                return false
            }

            state = State.SWIPING
            lockedAction = action
            val cancel = MotionEvent.obtain(event)
            cancel.action = MotionEvent.ACTION_CANCEL
            onCancelUnderlying(cancel)
            cancel.recycle()
        }

        val action = lockedAction ?: return false
        val pull = PageSwipe.clampPull(event.rawX - downRawX, action)
        view.animate().cancel()
        view.translationX = pull / 2f
        return true
    }

    private fun onUp(view: View, event: MotionEvent): Boolean {
        val movedPx = event.rawX - downRawX
        val dyPx = event.rawY - downRawY
        if (state == State.PENDING) {
            val confirmed = if (probeActive) {
                val mask = probeMask
                mask != null && !(if (movedPx > 0f) (mask and HorizontalScrollProbe.SCROLL_LEFT) != 0 else (mask and HorizontalScrollProbe.SCROLL_RIGHT) != 0)
            } else {
                movedPx != 0f && overscrollEdge == (if (movedPx > 0f) -1 else 1)
            }
            if (confirmed && isInteractive()) {
                trackRaw(event)
                velocity?.computeCurrentVelocity(1000)
                val flickPx = velocity?.xVelocity ?: 0f
                val density = view.resources.displayMetrics.density.coerceAtLeast(1f)
                val action = PageSwipe.actionFor(
                    dx = movedPx,
                    dy = dyPx,
                    downX = downWindowX / density,
                    width = rootWidthPx / density,
                    capabilities = capabilities(),
                    canScrollInDirection = false,
                    leftEdge = leftEdgeDp,
                    rightEdge = rightEdgeDp,
                )
                reset(view, animate = false)
                if (action != null) {
                    val widthDp = (view.width.takeIf { it > 0 } ?: rootWidthPx.toInt()).toFloat() / density
                    val resolved = PageSwipe.resolve(action, movedPx / density, flickPx / density, widthDp)
                    if (resolved != null) {
                        val cancel = MotionEvent.obtain(event)
                        cancel.action = MotionEvent.ACTION_CANCEL
                        onCancelUnderlying(cancel)
                        cancel.recycle()
                        onAction(resolved)
                        return true
                    }
                }
                return false
            }
            reset(view, animate = false)
            return false
        }
        if (state != State.SWIPING) {
            reset(view, animate = false)
            return false
        }
        val action = lockedAction
        trackRaw(event)
        velocity?.computeCurrentVelocity(1000)
        val flickPx = velocity?.xVelocity ?: 0f
        reset(view, animate = true)
        if (action != null && isInteractive()) {
            val density = view.resources.displayMetrics.density.coerceAtLeast(1f)
            val widthDp = (view.width.takeIf { it > 0 } ?: rootWidthPx.toInt()).toFloat() / density
            PageSwipe.resolve(action, movedPx / density, flickPx / density, widthDp)?.let(onAction)
        }
        return true
    }

    private fun onCancel(view: View): Boolean {
        val wasSwiping = state == State.SWIPING
        reset(view, animate = wasSwiping)
        return wasSwiping
    }

    private fun reset(view: View, animate: Boolean) {
        if (animate) snapBack(view)
        clearVelocity()
        lockedAction = null
        probeMask = null
        probeActive = false
        overscrollEdge = 0
        postSlopMoves = 0
        firstPostSlopPx = 0f
        state = State.IDLE
    }

    private fun snapBack(view: View) {
        if (view.translationX != 0f) {
            view.animate().translationX(0f).setDuration(200).setInterpolator(DecelerateInterpolator())
        }
    }

    private fun clearVelocity() {
        velocity?.recycle()
        velocity = null
    }
}

internal fun readSystemGestureEdgesPx(view: View): Pair<Int, Int> {
    val insets = ViewCompat.getRootWindowInsets(view)?.getInsets(WindowInsetsCompat.Type.systemGestures())
    return (insets?.left ?: 0) to (insets?.right ?: 0)
}

/**
 * Боковой свайп на Compose-поверхностях страницы (экран ошибки, загрузки, PDF) с теми же правилами [PageSwipe]
 * и поглощением hit-test, чтобы ни одно нажатие не провалилось в терминал или нижнюю страницу.
 */
@Composable
internal fun Modifier.pageSwipeSurface(
    enabled: Boolean,
    capabilities: PageSwipe.Capabilities,
    onAction: (PageSwipe.Action) -> Unit,
): Modifier = composed {
    val pull = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    val view = LocalView.current
    val density = LocalDensity.current.density.coerceAtLeast(1f)
    val slop = LocalViewConfiguration.current.touchSlop
    val enabledState by rememberUpdatedState(enabled)
    val capsState by rememberUpdatedState(capabilities)
    val actionState by rememberUpdatedState(onAction)
    var windowLeftPx by remember { mutableFloatStateOf(0f) }

    this
        .onGloballyPositioned { windowLeftPx = it.positionInWindow().x }
        // pointerInput ДО graphicsLayer: сдвиг translationX не должен искажать координаты и скорость пальца.
        .pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Main)
                val rootW = (view.rootView?.width?.takeIf { it > 0 } ?: size.width).toFloat()
                val (leftPx, rightPx) = readSystemGestureEdgesPx(view)
                val leftEdgeDp = maxOf(PageSwipe.MIN_EDGE_DP, leftPx / density)
                val rightEdgeDp = maxOf(PageSwipe.MIN_EDGE_DP, rightPx / density)
                val downWindowX = windowLeftPx + down.position.x
                val canStart = enabledState && capsState.any &&
                    PageSwipe.isInterior(downWindowX / density, rootW / density, leftEdgeDp, rightEdgeDp)

                var locked: PageSwipe.Action? = null
                var rejected = !canStart
                var lastX = down.position.x
                val vt = ComposeVelocityTracker()
                vt.addPosition(down.uptimeMillis, down.position)

                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Main)
                    val pressed = event.changes.filter { it.pressed }
                    if (pressed.size > 1) {
                        // Щипок / второй палец отменяют свайп.
                        rejected = true
                        locked = null
                        if (pull.value != 0f) scope.launch { pull.animateTo(0f, tween(200)) }
                    }
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    vt.addPosition(change.uptimeMillis, change.position)
                    lastX = change.position.x

                    if (!change.pressed) {
                        val active = locked
                        // Отмена жеста в Compose приходит как уже потреблённый release (changedToUp() == false): не коммитим.
                        if (change.changedToUp() && active != null && enabledState) {
                            change.consume()
                            val movedDp = (lastX - down.position.x) / density
                            val flickDp = vt.calculateVelocity().x / density
                            val widthDp = (size.width.takeIf { it > 0 } ?: rootW.toInt()).toFloat() / density
                            PageSwipe.resolve(active, movedDp, flickDp, widthDp)?.let { actionState(it) }
                        }
                        if (pull.value != 0f) scope.launch { pull.animateTo(0f, tween(200)) }
                        break
                    }

                    if (!rejected && locked == null) {
                        val dx = change.position.x - down.position.x
                        val dy = change.position.y - down.position.y
                        if (dx * dx + dy * dy >= slop * slop) {
                            val candidate = if (enabledState) PageSwipe.actionFor(
                                dx = dx,
                                dy = dy,
                                downX = downWindowX / density,
                                width = rootW / density,
                                capabilities = capsState,
                                canScrollInDirection = false,
                                leftEdge = leftEdgeDp,
                                rightEdge = rightEdgeDp,
                            ) else null
                            if (candidate != null) {
                                locked = candidate
                            } else {
                                rejected = true
                            }
                        }
                    }

                    val active = locked
                    if (active != null) {
                        change.consume()
                        val clamped = PageSwipe.clampPull(change.position.x - down.position.x, active)
                        scope.launch { pull.snapTo(clamped) }
                    }
                }
            }
        }
        .graphicsLayer { translationX = pull.value / 2f }
}
