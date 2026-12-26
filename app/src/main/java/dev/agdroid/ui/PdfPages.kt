package dev.agdroid.ui

import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import dev.agdroid.R
import dev.agdroid.ssh.PageServeClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.concurrent.thread
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Открытый PDF: рендерер не потокобезопасен и держит одну страницу — доступ и закрытие под замком. */
class PdfDoc(private val file: File) : AutoCloseable {
    private val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    private val renderer = try { PdfRenderer(fd) } catch (e: Throwable) { fd.close(); throw e }
    private val lock = Mutex()
    private var closed = false
    val count = renderer.pageCount

    /** Страница [i] шириной [width] пикселей на белом листе, но не больше [MAX_PIXELS]; null — документ уже закрыт. */
    suspend fun render(i: Int, width: Int): Bitmap? = lock.withLock {
        if (closed) return null
        withContext(Dispatchers.IO) {
            renderer.openPage(i).use { p ->
                val ratio = p.height.toDouble() / p.width
                val w = minOf(width.toDouble(), sqrt(MAX_PIXELS / ratio)).toInt().coerceAtLeast(1)
                Bitmap.createBitmap(w, (w * ratio).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888).also { b ->
                    b.eraseColor(android.graphics.Color.WHITE)
                    p.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                }
            }
        }
    }

    /** Закрывает после страницы, которая рисуется сейчас: иначе рендерер роняет процесс. */
    override fun close() {
        thread(name = "pdf-close", isDaemon = true) {
            runBlocking { lock.withLock { if (!closed) { closed = true; runCatching { renderer.close() }; runCatching { fd.close() }; file.delete() } } }
        }
    }

    companion object {
        /** 48 МБ на страницу: больше Android не рисует одним куском, а на телефоне видно одну-две. */
        const val MAX_PIXELS = 12_000_000.0
    }
}

/** Масштаб PDF: точка под пальцами остаётся на месте, края листа не отходят от краёв экрана. */
internal object PdfZoom {
    const val MAX = 5f
    const val DOUBLE_TAP = 2.5f

    data class At(val scale: Float, val x: Float)

    /** [x] — сколько листа ушло за левый край; [focusX] — место пальцев на экране шириной [width]. */
    fun zoom(from: At, factor: Float, focusX: Float, width: Float): At {
        val scale = (from.scale * factor).coerceIn(1f, MAX)
        return At(scale, clampX((from.x + focusX) * scale / from.scale - focusX, scale, width))
    }

    fun clampX(x: Float, scale: Float, width: Float) = x.coerceIn(0f, width * (scale - 1f))
}

/** PDF без WebView (он PDF не показывает): байты по каналу → PdfRenderer; страницы рисуются по мере прокрутки. */
@Composable
internal fun PdfPages(path: String, fetch: (String) -> PageServeClient.Response, modifier: Modifier, control: PageControl, onLoad: (WebLoad, String?) -> Unit) {
    val ctx = LocalContext.current
    var doc by remember { mutableStateOf<PdfDoc?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var generation by remember { mutableIntStateOf(0) }
    control.reloadOriginal = { error = null; generation++ }
    DisposableEffect(path) { onDispose { doc?.close(); doc = null } }
    LaunchedEffect(path, generation) {
        onLoad(WebLoad("loading"), path)
        var opened: PdfDoc? = null
        try {
            withContext(Dispatchers.IO) {
                val bytes = fetch(path).body
                require(bytes.size >= 4 && String(bytes, 0, 4, Charsets.ISO_8859_1) == "%PDF") { "not a PDF" }
                val file = File.createTempFile("page", ".pdf", ctx.cacheDir)
                opened = try { file.writeBytes(bytes); PdfDoc(file) } catch (e: Throwable) { file.delete(); throw e }
            }
            doc?.close() // прежний показывался, пока грузился новый
            doc = opened; opened = null
            onLoad(WebLoad("loaded", path.substringAfterLast('/')), path)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) { // и OutOfMemoryError: большой файл — ошибка страницы, а не конец приложения
            error = e.message ?: e.toString()
            onLoad(WebLoad("failed", error = error), path)
        } finally {
            opened?.close() // ушли со страницы, пока файл открывался
        }
    }
    Box(modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainer).testTag("page-pdf")) {
        val d = doc
        when {
            error != null -> Column(Modifier.align(Alignment.Center).padding(24.dp).testTag("page-error"), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(stringResource(R.string.page_load_failed), style = MaterialTheme.typography.titleMedium)
                Text(error.orEmpty(), Modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                Button(onClick = { control.reloadOriginal() }, Modifier.padding(top = 16.dp)) { Text(stringResource(R.string.page_reload)) }
            }
            d == null -> CircularProgressIndicator(Modifier.align(Alignment.Center))
            else -> PdfSheets(d)
        }
    }
}

@Composable
private fun PdfSheets(doc: PdfDoc) = BoxWithConstraints(Modifier.fillMaxSize().clipToBounds()) {
    val width = constraints.maxWidth
    val list = rememberLazyListState()
    var at by remember { mutableStateOf(PdfZoom.At(1f, 0f)) }
    // чёткость догоняет масштаб, когда пальцы остановились: перерисовывать лист на каждый кадр щипка слишком долго
    var sharp by remember { mutableFloatStateOf(1f) }
    LaunchedEffect(at.scale) { delay(200); sharp = at.scale }
    LaunchedEffect(width) { at = at.copy(x = PdfZoom.clampX(at.x, at.scale, width.toFloat())) }

    fun zoom(factor: Float, focus: Offset) {
        val next = PdfZoom.zoom(at, factor, focus.x, width.toFloat())
        val real = next.scale / at.scale
        if (real == 1f) return
        val into = list.firstVisibleItemScrollOffset + focus.y
        list.requestScrollToItem(list.firstVisibleItemIndex, (into * real - focus.y).roundToInt())
        at = next
    }
    LazyColumn(
        Modifier.fillMaxSize()
            .pointerInput(doc, width) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    do {
                        val e = awaitPointerEvent(PointerEventPass.Initial)
                        if (e.changes.count { it.pressed } > 1) {
                            val z = e.calculateZoom()
                            if (z != 1f) zoom(z, e.calculateCentroid(useCurrent = true))
                            e.changes.forEach { it.consume() }
                        }
                    } while (e.changes.any { it.pressed })
                }
            }
            .pointerInput(doc, width) { detectTapGestures(onDoubleTap = { p -> zoom(if (at.scale > 1f) 1f / at.scale else PdfZoom.DOUBLE_TAP, p) }) }
            .scrollable(rememberScrollableState { d ->
                val x = PdfZoom.clampX(at.x - d, at.scale, width.toFloat())
                (at.x - x).also { at = at.copy(x = x) }
            }, Orientation.Horizontal),
        state = list, verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(doc.count) { i ->
            var sheet by remember(doc, i) { mutableStateOf<Bitmap?>(null) }
            LaunchedEffect(doc, i, width, sharp) {
                // не хватило памяти на чёткий лист — остаётся прежний
                try { doc.render(i, (width * sharp).toInt())?.let { sheet = it } } catch (e: CancellationException) { throw e } catch (_: Throwable) {}
            }
            // лист шире экрана на масштаб и сдвинут на x
            Box(Modifier.layout { m, c ->
                val p = m.measure(Constraints.fixedWidth((c.maxWidth * at.scale).roundToInt()))
                layout(c.maxWidth, p.height) { p.place(-at.x.roundToInt(), 0) }
            }) {
                val b = sheet
                if (b == null) Box(Modifier.fillMaxWidth().aspectRatio(0.707f).background(Color.White))
                else Image(b.asImageBitmap(), null, Modifier.fillMaxWidth(), contentScale = ContentScale.FillWidth)
            }
        }
    }
}
