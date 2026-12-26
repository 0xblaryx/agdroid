package dev.agdroid.ui

import androidx.compose.runtime.rememberUpdatedState

import android.annotation.SuppressLint
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import dev.agdroid.core.PageBridge
import kotlin.concurrent.thread
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.BottomAppBar
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.agdroid.R
import dev.agdroid.core.DocumentPage
import dev.agdroid.core.ImagePage
import dev.agdroid.core.MarkdownEmbedding
import dev.agdroid.core.MarkdownPage
import dev.agdroid.core.PageOrigin
import dev.agdroid.core.PageSource
import dev.agdroid.core.PageTheme
import dev.agdroid.core.PresentationPage
import dev.agdroid.core.TextPage
import dev.agdroid.ssh.PageLink
import dev.agdroid.ssh.PageServeClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock
import androidx.compose.foundation.layout.aspectRatio
import java.io.ByteArrayInputStream
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Цвета страницы из темы приложения (04 §5.1). */
data class PageColors(val background: String, val foreground: String, val dark: Boolean) {
    fun css(styled: Boolean) = PageTheme.css(background, foreground, dark, PageTheme.palette(dark), styled)
}

private fun Color.hex() = "#%06x".format(toArgb() and 0xffffff)

@Composable
fun pageColors(): PageColors {
    val bg = MaterialTheme.colorScheme.background
    // определяем dark по текущей палитре, а не повторным чтением isSystemInDarkTheme():
    // первая инициализация WebView на Activity может сбросить uiMode и перезапустить загрузку страницы
    return PageColors(bg.hex(), MaterialTheme.colorScheme.onBackground.hex(), bg.luminance() < 0.5f)
}

/**
 * Страница не получает файлы (как iOS `fileGuardScript`, 04 §5.8): клик по `<input type=file>`, брошенный и вставленный
 * файл гасятся. Поэтому `page.accept` телефон объявляет, а файлы в страницу не идут. Выбора файла у WebView и так нет
 * (нет `onShowFileChooser`), скрипт — второй слой; перетаскивание файлов снаружи режет ещё и `OnDragListener`.
 */
const val FILE_GUARD = """(()=>{const stop=e=>{e.preventDefault();e.stopImmediatePropagation()};
const files=e=>!!e.dataTransfer&&Array.from(e.dataTransfer.types||[]).includes('Files');
addEventListener('click',e=>{if(e.composedPath().some(n=>n instanceof HTMLInputElement&&n.type==='file'))stop(e)},true);
for(const t of['dragenter','dragover'])addEventListener(t,e=>{if(files(e))e.stopImmediatePropagation()},true);
addEventListener('drop',e=>{if(files(e))stop(e)},true);
addEventListener('paste',e=>{const i=e.clipboardData?Array.from(e.clipboardData.items):[];if(i.some(x=>x.kind==='file'))stop(e)},true)})();"""

/** Вставка темы и viewport в HTML-файл страницы: `<style id="agterm-theme">` первым в документе. */
fun injectTheme(html: String, css: String, nonce: String? = null, script: String = "", noScript: Boolean = false): String {
    val viewport = if (Regex("<meta[^>]+name\\s*=\\s*[\"']?viewport", RegexOption.IGNORE_CASE).containsMatchIn(html)) ""
        else "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">"
    val n = nonce?.let { " nonce=\"$it\"" }.orEmpty()
    // без --js страница получает политику и первым же тегом: заголовок ответа WebView применяет не во всех версиях
    val policy = if (nonce != null && noScript)
        "<meta http-equiv=\"Content-Security-Policy\" content=\"${dev.agdroid.core.PageBridge.noScriptPolicy(nonce)}\">" else ""
    val tag = "$policy$viewport<style id=\"agterm-theme\">$css</style><script$n>$FILE_GUARD</script>" +
        if (script.isNotEmpty()) "<script$n>$script</script>" else ""
    val head = Regex("<head[^>]*>", RegexOption.IGNORE_CASE).find(html)
    return if (head != null) html.substring(0, head.range.last + 1) + tag + html.substring(head.range.last + 1) else tag + html
}

/** Проверка картинки до полного декодирования битмапа: сигнатура + заголовок контейнера + BitmapFactory.inJustDecodeBounds. */
fun probeImageBytes(bytes: ByteArray, maxBytes: Int): ImagePage.ProbeResult {
    val parsed = ImagePage.probe(bytes, maxBytes)
    if (parsed !is ImagePage.ProbeResult.Ok) return parsed
    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    if (opts.outWidth <= 0 || opts.outHeight <= 0) return ImagePage.ProbeResult.NotAnImage
    if (opts.outMimeType != null && opts.outMimeType != parsed.mimeType) return ImagePage.ProbeResult.NotAnImage
    val width = maxOf(parsed.width, opts.outWidth.toLong())
    val height = maxOf(parsed.height, opts.outHeight.toLong())
    if (!ImagePage.allowsPixels(width, height)) return ImagePage.ProbeResult.TooManyPixels
    return ImagePage.ProbeResult.Ok(parsed.mimeType, width, height)
}

/** Markdown-страница целиком: `.md` и картинки по каналу под бюджетами 4 MiB / 32 MiB / 100M px / 256 проб (04 §5.4). */
suspend fun buildMarkdown(
    fetch: (String, Int?) -> PageServeClient.Response,
    path: String,
    assets: (String) -> String,
    css: String,
    links: Boolean = false,
    probe: (ByteArray, Int) -> ImagePage.ProbeResult = ::probeImageBytes,
): String = withContext(Dispatchers.IO) {
    val md = try {
        fetch(path, MarkdownPage.MAX_BYTES).body
    } catch (e: PageServeClient.TooLarge) {
        throw IllegalArgumentException("markdown is over 4 MiB", e)
    }
    require(md.size <= MarkdownPage.MAX_BYTES) { "markdown is over 4 MiB" }
    val text = MarkdownPage.validate(md) ?: throw IllegalArgumentException("not a UTF-8 markdown file")
    val embedding = MarkdownEmbedding()
    for (img in MarkdownPage.imageReferences(text, MarkdownPage.folderOf(path))) {
        ensureActive()
        val room = embedding.room(img) ?: continue
        val body = runCatching { fetch(img.path, room).body }.getOrNull()
        val result = body?.let { probe(it, room) }
        embedding.add(img, result, body)
    }
    MarkdownPage.html(
        text,
        embedding.embedded(),
        assets("markdown/page.css"),
        listOf(assets("markdown/markdown-it-14.1.0.min.js"), assets("markdown/highlight-11.11.1.min.js"), assets("markdown/render.js")),
        UUID.randomUUID().toString().replace("-", ""),
        css,
        links,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PageScreen(title: String, subtitle: String?, link: PageLink, onBack: () -> Unit, actions: @Composable (live: Boolean) -> Unit = {}) {
    val phase by link.state.collectAsState()
    DisposableEffect(link) { link.start(); onDispose { link.close() } }
    val page = when (val p = phase) {
        is PageLink.Phase.Live -> p.page
        is PageLink.Phase.Reconnecting -> p.page
        else -> null
    }
    // прокрутили страницу вниз — панели уходят, вверх — возвращаются
    var barsHidden by remember(page?.page) { mutableStateOf(false) }
    Scaffold(
        topBar = { if (!barsHidden || page == null) {
            TopAppBar(
                title = {
                    Column {
                        Text(dev.agdroid.core.TextSymbols.plain(title), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(listOfNotNull(subtitle, page?.identity).joinToString(" · "), maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) } },
                // свои команды мака, как в iOS PageView; пока страница не на связи, запуск только заменил бы её ошибкой
                actions = { actions(phase is PageLink.Phase.Live) },
            )
        } },
    ) { inner ->
        Column(Modifier.padding(inner).fillMaxSize()) {
            val ctx = LocalContext.current
            when (val p = phase) {
                is PageLink.Phase.Reconnecting -> Banner(stringResource(R.string.phase_reconnecting, p.reason.get(ctx)))
                PageLink.Phase.Gone -> {
                    Message(stringResource(R.string.page_gone, title, subtitle.orEmpty()), action = stringResource(R.string.back), onAction = onBack)
                    return@Column
                }
                is PageLink.Phase.Failed -> {
                    Message(p.reason.get(ctx), action = stringResource(R.string.back), onAction = onBack)
                    return@Column
                }
                else -> {}
            }
            if (page == null) { Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }; return@Column }
            if (page.source is PageSource.Other) {
                Message(stringResource(R.string.page_unsupported, page.source.kind), action = stringResource(R.string.back), onAction = onBack)
                return@Column
            }
            PageWeb(page, { path, maxBytes -> link.fetch(path, maxBytes = maxBytes) }, bridge = link::bridge, ownSession = link.session, onBars = { barsHidden = it }, barsHidden = barsHidden)
        }
    }
}

@Composable
private fun Banner(text: String) = Card(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp).testTag("page-banner"),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
    Text(text, Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium)
}

@Composable
private fun Message(text: String, action: String, onAction: () -> Unit) =
    Column(Modifier.fillMaxSize().padding(24.dp).testTag("page-message"), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(text, style = MaterialTheme.typography.bodyLarge)
        Button(onClick = onAction, Modifier.padding(top = 16.dp)) { Text(action) }
    }

/** Что WebView сообщает о загрузке: маку уходит в `page.state` страницы панели. */
data class WebLoad(val load: String, val title: String? = null, val error: String? = null, val canGoBack: Boolean = false, val canGoForward: Boolean = false)

/** Управление WebView снаружи (команды мака для страницы панели). */
class PageControl {
    internal var web: WebView? = null
    internal var reloadOriginal: (() -> Unit)? = null
    internal var goBack: (() -> Unit)? = null
    internal var goForward: (() -> Unit)? = null
    internal var reloadCurrent: (() -> Unit)? = null
    fun back() { goBack?.invoke() ?: web?.goBack() }
    fun forward() { goForward?.invoke() ?: web?.goForward() }
    fun reload() { reloadCurrent?.invoke() ?: web?.reload() ?: reloadOriginal?.invoke() }
    fun reloadOriginal() = reloadOriginal?.invoke()
}

/** Текстовая страница: экранированный текст, строки с якорями, прокрутка к [line]. */
fun textHtml(text: String, line: Int?, css: String): String {
    val body = text.split('\n').mapIndexed { i, l -> "<span id=\"L${i + 1}\">${MarkdownPage.escaped(l)}</span>" }.joinToString("\n")
    val jump = line?.let { "<script>document.getElementById('L$it')?.scrollIntoView({block:'center'});var e=document.getElementById('L$it');if(e)e.style.background='color-mix(in srgb, var(--agterm-color-3) 30%, transparent)';</script>" } ?: ""
    return "<!doctype html><html><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">" +
        "<style id=\"agterm-theme\">$css</style><style>html{background-color:var(--agterm-background)}body{margin:0;padding:12px}" +
        "pre{margin:0;font:13px/1.45 ui-monospace,monospace;white-space:pre-wrap;overflow-wrap:anywhere}</style></head>" +
        "<body><pre>$body</pre>$jump</body></html>"
}

/** Картинка целиком в окне с сохранением пропорций (`contain`), на фоне темы, без JS (`ImagePage.html`). */
fun imageHtml(src: String, css: String): String = ImagePage.html(src, css)

/** Своя команда page-строки (iOS `PanePages.ownCommand`): null — выполнена, иначе отказ, как его дал бы мак. */
private fun ownCommand(view: WebView, control: PageControl, own: PageBridge.Own): String? = when (own) {
    is PageBridge.Own.Reload -> { if (own.current) control.reload() else control.reloadOriginal(); null }
    is PageBridge.Own.Navigate -> when (own.to) {
        "back" -> if (view.canGoBack()) { control.back(); null } else PageBridge.noHistory("back")
        "forward" -> if (view.canGoForward()) { control.forward(); null } else PageBridge.noHistory("forward")
        "browser", "finder" -> PageBridge.REMOTE_FILE
        else -> PageBridge.NAVIGATION
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun PageWeb(
    page: PresentationPage,
    fetch: (String, Int?) -> PageServeClient.Response,
    modifier: Modifier = Modifier,
    showNavigation: Boolean = page.navigation,
    control: PageControl = remember { PageControl() },
    onLoad: (WebLoad, String?) -> Unit = { _, _ -> },
    /** Страница ещё открыта (только скрыта): её куки и вход оставляем до закрытия. */
    stillOpen: () -> Boolean = { false },
    /** Запрос страницы к маку (`bridge`): у `file`-страниц кнопки `data-agterm` и `agterm.request`; null — моста нет. */
    bridge: ((String) -> String)? = null,
    /** Page-строка: свою перезагрузку и навигацию без адреса страница делает здесь (iOS `ownCommandsLocal`), ответ — с этим id. */
    ownSession: String? = null,
    /** Отказ мака на запрос страницы: панель показывает причину поверх страницы ([dev.agdroid.core.Panels.phoneRefusals]). */
    onRefused: ((String) -> Unit)? = null,
    /** Поля не берут клавиатуру, как у панели мака ([dev.agdroid.core.Panels.TEXT_GUARD]). */
    refusesText: Boolean = false,
    /** Страница сама закрылась (`window.close()`): панель закрывают на маке. */
    onClose: (() -> Unit)? = null,
    /** Прятать ли панели вокруг страницы ([dev.agdroid.core.ScrollBars]): по прокрутке, у картинки — по нажатию. */
    onBars: ((Boolean) -> Unit)? = null,
    barsHidden: Boolean = false,
    /** Системное «назад» сначала листает историю страницы (iOS #1399); у страницы панели и скрытой — нет: список и терминал над ней. */
    takesBack: Boolean = true,
) {
    if (page.source is PageSource.Pdf) return PdfPages(page.source.path, { path -> fetch(path, null) }, modifier, onLoad)
    if (page.source is PageSource.Text) {
        val t = remember(page.page) { TextController(log = false, follow = false, path = page.source.path) }
        return TextPageView(page, { path -> fetch(path, TextPage.MAX_BYTES) }, null, t, modifier, onLoad = onLoad)
    }
    val ctx = LocalContext.current
    val colors = pageColors()
    var web by remember { mutableStateOf<WebView?>(null) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var outside by remember { mutableStateOf<Uri?>(null) }
    var canBack by remember { mutableStateOf(false) }
    var canForward by remember { mutableStateOf(false) }
    // включён только пока есть куда листать: иначе predictive back показал бы уход со страницы, а не случилось бы ничего
    androidx.activity.compose.BackHandler(enabled = takesBack && canBack) { control.back() }
    val origin = PageOrigin.host(page.page)
    val firstHost = (page.source as? PageSource.Url)?.let { Uri.parse(it.url).host }
    val assets = remember { { name: String -> ctx.assets.open(name).bufferedReader().use { it.readText() } } }
    val document = page.source is PageSource.Document
    // одноразовый пропуск main-frame data:-запроса от loadDataWithBaseURL на Chromium WebView 145+
    val allowDocumentLoad = remember(page.page) { AtomicBoolean(false) }
    // грант ссылок проверяется и замораживается на время жизни страницы: root неизменяем
    val links = remember(page.page) { page.markdownLinks?.takeIf { page.source is PageSource.Markdown }?.validated() }
    val styled = colors.css(styled = true)
    val currentStyled = rememberUpdatedState(styled)
    val currentFetch = rememberUpdatedState(fetch)
    val scope = rememberCoroutineScope()
    val stagedMarkdown = remember(page.page) { ConcurrentHashMap<String, String>() }
    val currentMarkdownPath = remember(page.page) { mutableStateOf<String?>(null) }
    val prepareSeq = remember(page.page) { AtomicInteger(0) }
    val prepareJob = remember(page.page) { mutableStateOf<Job?>(null) }
    val bridged = bridge != null && PageBridge.bridged(page.source) && WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
    val nonce = remember(page.page) { java.util.UUID.randomUUID().toString().replace("-", "") }
    val bridgeScript = remember(page.page) { PageBridge.script(page.javascript) + if (refusesText) dev.agdroid.core.Panels.TEXT_GUARD else "" }
    val noScript = bridged && !page.javascript

    fun cancelPendingMarkdown() {
        prepareSeq.incrementAndGet()
        prepareJob.value?.cancel()
        prepareJob.value = null
    }

    /** Готовит связанный markdown до коммита навигации: при 404/ошибке DOM, прокрутка и история текущей страницы целы. */
    fun prepareAndCommitMarkdown(view: WebView, target: String, commit: () -> Unit) {
        val seq = prepareSeq.incrementAndGet()
        prepareJob.value?.cancel()
        prepareJob.value = scope.launch {
            val html = try {
                buildMarkdown(currentFetch.value, target, assets, currentStyled.value, links = true)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                return@launch
            }
            if (seq != prepareSeq.get()) return@launch
            stagedMarkdown[target] = html
            withContext(Dispatchers.Main) {
                if (seq == prepareSeq.get()) commit()
            }
        }
    }

    fun navigateLinkedHistory(view: WebView, delta: Int) {
        val grant = links ?: return
        val list = runCatching { view.copyBackForwardList() }.getOrNull() ?: return
        val idx = list.currentIndex + delta
        if (idx !in 0 until list.size) return
        val itemUrl = list.getItemAtIndex(idx)?.url ?: return
        val target = MarkdownPage.linkedDocument(Uri.parse(itemUrl).path.orEmpty(), grant.root) ?: return
        val currentUrl = list.currentItem?.url ?: view.url
        val currentPath = currentUrl?.let { MarkdownPage.linkedDocument(Uri.parse(it).path.orEmpty(), grant.root) }
        fun step() = when (delta) {
            -1 -> view.goBack()
            1 -> view.goForward()
            else -> view.goBackOrForward(delta)
        }
        // переход между якорями одного документа отменяет незавершённую подготовку ссылки и не ходит в канал
        if (target == currentPath) {
            cancelPendingMarkdown()
            step()
            return
        }
        prepareAndCommitMarkdown(view, target) { step() }
    }

    /** Документ по ссылке markdown-страницы: только `.md` внутри `root`, собранный заранее или здесь; всё прочее — 404. */
    fun linkedMarkdown(path: String, mainFrame: Boolean): WebResourceResponse {
        fun refuse(why: String) = WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(why.toByteArray()))
        val grant = links ?: return refuse("not a linked markdown file")
        val file = MarkdownPage.linkedDocument(path, grant.root)
        if (!mainFrame || file == null) return refuse("not a linked markdown file")
        val staged = stagedMarkdown.remove(file)
        val html = staged ?: try {
            kotlinx.coroutines.runBlocking { buildMarkdown(currentFetch.value, file, assets, currentStyled.value, links = true) }
        } catch (e: Exception) { return refuse(e.message ?: e.toString()) }
        return WebResourceResponse("text/html", "utf-8", 200, "OK", mapOf("Cache-Control" to "no-store"), ByteArrayInputStream(html.toByteArray()))
    }
    // адрес для мака — логический (путь на маке или URL), не наш выдуманный origin
    fun address(url: String?): String? = when {
        url == null -> null
        Uri.parse(url).host == origin -> Uri.parse(url).path?.takeIf { it.length > 1 } ?: when (val s = page.source) {
            is PageSource.Markdown -> s.path; is PageSource.Text -> s.path; is PageSource.Image -> s.path; is PageSource.Document -> s.path; else -> null }
        else -> url
    }

    val bars = rememberUpdatedState(onBars)
    Column(modifier.fillMaxSize()) {
        Box(Modifier.weight(1f).fillMaxWidth().background(Color(android.graphics.Color.parseColor(colors.background)))) {
            AndroidView(modifier = Modifier.fillMaxSize().testTag("page-web"), factory = { c ->
                WebView(c).apply {
                    PageProfiles.attach(this, page.page, page.persistent)
                    val scroll = dev.agdroid.core.ScrollBars((24 * c.resources.displayMetrics.density).toInt())
                    var told = false
                    fun tell(hidden: Boolean) { if (hidden != told) { told = hidden; bars.value?.invoke(hidden) } }
                    // считается только прокрутка пальцем и её инерция: загрузка, якорь и смена размера страницы тоже двигают её.
                    // Панели меняются, когда палец отпущен: WebView, которому меняют размер под пальцем, сбрасывает прокрутку,
                    // и панели прыгали бы туда-сюда
                    var touching = false
                    var lifted = Long.MIN_VALUE / 2
                    var lastHeight = -1
                    fun byUser() = touching || android.os.SystemClock.uptimeMillis() - lifted < 1500
                    setOnScrollChangeListener { v, _, y, _, oldY ->
                        val resized = v.height != lastHeight
                        lastHeight = v.height
                        if (bars.value != null && byUser() && !resized) scroll.scrolled(y, y - oldY).let { if (!touching) tell(it) }
                    }
                    // картинку обычно не прокрутить: панели прячет и возвращает нажатие
                    val taps = if (page.source !is PageSource.Image) null else android.view.GestureDetector(c, object : android.view.GestureDetector.SimpleOnGestureListener() {
                        override fun onSingleTapConfirmed(e: android.view.MotionEvent): Boolean { if (bars.value != null) tell(scroll.toggle()); return false }
                    })
                    setOnTouchListener { _, e ->
                        when (e.actionMasked) {
                            android.view.MotionEvent.ACTION_DOWN -> touching = true
                            android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                                touching = false; lifted = android.os.SystemClock.uptimeMillis()
                                if (bars.value != null) tell(scroll.hidden)
                            }
                        }
                        taps?.onTouchEvent(e); false
                    }
                    // свой JS у markdown и текста (рендер и прокрутка), у HTML и ссылки — по флагу страницы, у документа и картинки — никогда
                    // мосту нужен JavaScript и у страницы без --js: её собственные скрипты держит политика (PageBridge.noScriptPolicy)
                    settings.javaScriptEnabled = !document && (page.javascript || bridged || page.source is PageSource.Markdown || page.source is PageSource.Text)
                    settings.domStorageEnabled = page.javascript && !document
                    settings.blockNetworkLoads = document
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    runCatching { settings.isAlgorithmicDarkeningAllowed = false }
                    setBackgroundColor(android.graphics.Color.parseColor(colors.background))
                    // снаружи в страницу тащат только текст: файл (uri, картинка) не принимаем
                    setOnDragListener { _, e ->
                        e.action == android.view.DragEvent.ACTION_DRAG_STARTED && e.clipDescription?.let { d ->
                            (0 until d.mimeTypeCount).any { !d.getMimeType(it).startsWith("text/") }
                        } == true
                    }
                    webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                            if (document) {
                                // loadDataWithBaseURL доставляет документ через main-frame data:-запрос в Chromium WebView:
                                // пропускаем ровно один такой запрос (и встроенные data:-подресурсы, ограниченные CSP),
                                // а любые сетевые, файловые и повторные data:-навигации режем 403
                                if (request.url.scheme == "data" && (!request.isForMainFrame || allowDocumentLoad.compareAndSet(true, false))) return null
                                return WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                            }
                            if (request.url.host != origin) return null
                            val path = request.url.path ?: return null
                            if (links != null) return linkedMarkdown(path, request.isForMainFrame)
                            if (page.source !is PageSource.File) {
                                return WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                            }
                            return try {
                                val r = currentFetch.value(path, null)
                                val (mime, charset) = r.mimeType.split(";").let { it[0].trim() to it.getOrNull(1)?.substringAfter("charset=")?.trim() }
                                val body = if (mime == "text/html" && request.isForMainFrame)
                                    injectTheme(r.body.toString(Charsets.UTF_8), currentStyled.value, nonce.takeIf { bridged },
                                        if (bridged) bridgeScript else "", noScript).toByteArray() else r.body
                                val headers = mapOf("Cache-Control" to "no-store") +
                                    if (noScript) mapOf("Content-Security-Policy" to PageBridge.noScriptPolicy(nonce)) else emptyMap()
                                WebResourceResponse(mime, charset ?: if (mime.startsWith("text/")) "utf-8" else null, 200, "OK",
                                    headers, ByteArrayInputStream(body))
                            } catch (e: Exception) {
                                WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), ByteArrayInputStream((e.message ?: "").toByteArray()))
                            }
                        }

                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                            val u = request.url
                            if (u.host == origin && links != null) {
                                // чужая или не-.md ссылка под своим хостом: не переходим и не ходим в канал;
                                // валидную ссылку сначала готовим заранее и коммитим только при успехе
                                val target = MarkdownPage.linkedDocument(u.path.orEmpty(), links.root) ?: return true
                                if (target == currentMarkdownPath.value && !u.fragment.isNullOrEmpty()) {
                                    cancelPendingMarkdown()
                                    return false
                                }
                                val commitUrl = PageOrigin.url(page.page, target) + (u.encodedFragment?.let { "#$it" }.orEmpty())
                                prepareAndCommitMarkdown(view, target) { view.loadUrl(commitUrl) }
                                return true
                            }
                            if (u.host == origin && !document) return false
                            val isWeb = u.scheme == "http" || u.scheme == "https"
                            if (page.source is PageSource.Url && isWeb && (page.browse || u.host == firstHost)) return false
                            if (isWeb) outside = u
                            return true
                        }

                        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                            loading = true; error = null
                            onLoad(WebLoad("loading", canGoBack = view.canGoBack(), canGoForward = view.canGoForward()), address(url))
                        }
                        // и pushState одностраничного приложения: страница со списком и карточкой не перезагружается
                        override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                            canBack = view.canGoBack(); canForward = view.canGoForward()
                        }
                        override fun onPageFinished(view: WebView, url: String?) {
                            if (document) allowDocumentLoad.set(false)
                            loading = false; canBack = view.canGoBack(); canForward = view.canGoForward()
                            if (links != null && url != null && Uri.parse(url).host == origin) {
                                currentMarkdownPath.value = MarkdownPage.linkedDocument(Uri.parse(url).path.orEmpty(), links.root)
                            }
                            // у документа из loadData WebView подставляет в заголовок адрес («about:blank»): это не заголовок
                            // без <title> WebView отдаёт адрес (у своего хоста — без схемы): это не заголовок.
                            // Markdown со ссылками называем текущим файлом, как строку в полосе.
                            val title = view.title?.takeIf { it.isNotBlank() && it != "about:blank" && it != url && !it.startsWith("https://$origin") && !it.startsWith(origin) }
                                ?: if (links != null) address(url)?.substringAfterLast('/') else null
                            if (error == null) onLoad(WebLoad("loaded", title, canGoBack = canBack, canGoForward = canForward), address(url))
                        }
                        override fun onReceivedError(view: WebView, request: WebResourceRequest, e: WebResourceError) {
                            if (request.isForMainFrame) {
                                error = e.description?.toString(); loading = false
                                onLoad(WebLoad("failed", error = error, canGoBack = view.canGoBack(), canGoForward = view.canGoForward()), address(request.url.toString()))
                            }
                        }
                        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, r: WebResourceResponse) {
                            if (request.isForMainFrame && request.url.host == origin) {
                                error = "${r.statusCode} ${r.reasonPhrase}"; loading = false
                                onLoad(WebLoad("failed", error = error), address(request.url.toString()))
                            }
                        }
                    }
                    if (bridged) WebViewCompat.addWebMessageListener(this, PageBridge.LISTENER, setOf("https://$origin")) { view, message, _, mainFrame, reply ->
                        val o = runCatching { Json.parseToJsonElement(message.data ?: "").jsonObject }.getOrNull() ?: return@addWebMessageListener
                        val id = (o["id"] as? JsonPrimitive)?.intOrNull ?: return@addWebMessageListener
                        // не view.post: у WebView вне окна (страница скрыта) он ждал бы, пока её покажут
                        fun answer(result: JsonElement?, error: String?) = android.os.Handler(android.os.Looper.getMainLooper()).post { reply.postMessage(PageBridge.answer(id, result, error)) }
                        val body = o["body"] as? JsonObject
                        when {
                            !mainFrame -> answer(null, "requests from frames are refused")
                            body == null -> answer(null, "invalid request")
                            ownSession != null && PageBridge.addressesOwnPage(body) -> {
                                val refusal = ownCommand(view, control, PageBridge.own(body))
                                answer(if (refusal == null) buildJsonObject { put("id", ownSession) } else null, refusal)
                            }
                            // запрос уходит как есть: умолчания (окно, сессия) подставляет мак по месту страницы
                            else -> thread(name = "page-bridge", isDaemon = true) {
                                val (result, error) = try { PageBridge.reply(bridge!!(body.toString())) }
                                    catch (e: PageServeClient.Failed) {
                                        val why = e.message ?: "request failed"
                                        onRefused?.let { tell -> android.os.Handler(android.os.Looper.getMainLooper()).post { tell(why) } }
                                        null to why
                                    }
                                    catch (e: Exception) { null to (e.message ?: "request failed") }
                                answer(result, error)
                            }
                        }
                    }
                    if (onClose != null) webChromeClient = object : android.webkit.WebChromeClient() {
                        override fun onCloseWindow(window: WebView?) { onClose() }
                    }
                    web = this
                    control.web = this
                    if (links != null) {
                        control.goBack = { navigateLinkedHistory(this, -1) }
                        control.goForward = { navigateLinkedHistory(this, +1) }
                        control.reloadCurrent = {
                            val target = currentMarkdownPath.value ?: links.path
                            prepareAndCommitMarkdown(this, target) { this.reload() }
                        }
                    } else if (document || page.source is PageSource.Image || page.source is PageSource.Markdown) {
                        // loadDataWithBaseURL-страницы (как iOS `textLoaded`): Refresh перечитывает файл и заново взводит allowDocumentLoad
                        control.goBack = null; control.goForward = null
                        control.reloadCurrent = { control.reloadOriginal() }
                    } else {
                        control.goBack = null; control.goForward = null; control.reloadCurrent = null
                    }
                }
            }, onRelease = {
                prepareJob.value?.cancel()
                stagedMarkdown.clear()
                it.destroy()
                if (!page.persistent && !stillOpen()) PageProfiles.drop(page.page)
            })
            if (error != null) {
                Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(24.dp).testTag("page-error"),
                    verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(stringResource(R.string.page_load_failed), style = MaterialTheme.typography.titleMedium)
                    Text(error.orEmpty(), Modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Button(onClick = { error = null; control.reloadOriginal() }, Modifier.padding(top = 16.dp)) { Text(stringResource(R.string.page_reload)) }
                }
            } else if (loading) {
                CircularProgressIndicator(Modifier.align(Alignment.Center).testTag("page-loading"))
            }
        }
        if (showNavigation && (page.source !is PageSource.Markdown || links != null) && !barsHidden) {
            BottomAppBar(Modifier.testTag("page-nav")) {
                IconButton(onClick = { control.back() }, enabled = canBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.page_back)) }
                IconButton(onClick = { control.forward() }, enabled = canForward) { Icon(Icons.AutoMirrored.Filled.ArrowForward, stringResource(R.string.page_forward)) }
                IconButton(onClick = { control.reload() }) { Icon(Icons.Filled.Refresh, stringResource(R.string.page_reload)) }
            }
        }
    }

    // Загрузка: заново только при смене страницы или темы. WebView — только из главного потока:
    // после IO корутина не обязана на него вернуться (E2E это поймал).
    // Не входим в LaunchedEffect, пока web == null: AndroidView.factory задаёт web во время applyChanges
    // до старта корутины, иначе первый эффект с ключом null успел бы прочитать уже не-null web и
    // запустить лишнее чтение, которое сразу перезапустилось бы при смене ключа с null на WebView.
    var generation by remember { mutableStateOf(0) }
    control.reloadOriginal = { error = null; generation++ }
    val w = web
    if (w != null) LaunchedEffect(w, page.source, colors, generation) {
        val base = "https://$origin/"
        try {
            when (val s = page.source) {
                is PageSource.Url -> withContext(Dispatchers.Main) { w.loadUrl(s.url) }
                is PageSource.File -> withContext(Dispatchers.Main) { w.loadUrl(PageOrigin.url(page.page, s.path)) }
                is PageSource.Markdown -> if (links != null) {
                    // со ссылками — настоящая навигация с подготовкой до коммита: первый документ готовим здесь
                    cancelPendingMarkdown()
                    loading = true
                    stagedMarkdown.clear()
                    val html = buildMarkdown(fetch, links.path, assets, colors.css(styled = true), links = true)
                    stagedMarkdown[links.path] = html
                    withContext(Dispatchers.Main) { w.loadUrl(PageOrigin.url(page.page, links.path)) }
                } else {
                    loading = true
                    val html = buildMarkdown(fetch, s.path, assets, colors.css(styled = true))
                    withContext(Dispatchers.Main) { w.loadDataWithBaseURL(base, html, "text/html", "utf-8", null) }
                }
                is PageSource.Image -> {
                    loading = true
                    val r = withContext(Dispatchers.IO) {
                        try { fetch(s.path, ImagePage.MAX_BYTES) }
                        catch (e: PageServeClient.TooLarge) { throw IllegalArgumentException("image is over 64 MiB", e) }
                    }
                    when (val probed = withContext(Dispatchers.Default) { probeImageBytes(r.body, ImagePage.MAX_BYTES) }) {
                        ImagePage.ProbeResult.TooLarge -> throw IllegalArgumentException("image is over 64 MiB")
                        ImagePage.ProbeResult.NotAnImage -> throw IllegalArgumentException("not an image")
                        ImagePage.ProbeResult.TooManyPixels -> throw IllegalArgumentException("image has too many pixels")
                        is ImagePage.ProbeResult.Ok -> {
                            val uri = "data:${probed.mimeType};base64," + Base64.getEncoder().encodeToString(r.body)
                            withContext(Dispatchers.Main) { w.loadDataWithBaseURL(base, imageHtml(uri, colors.css(styled = false)), "text/html", "utf-8", null) }
                        }
                    }
                }
                is PageSource.Text -> {
                    loading = true
                    val text = withContext(Dispatchers.IO) {
                        try { fetch(s.path, TextPage.MAX_BYTES).body }
                        catch (e: PageServeClient.TooLarge) { throw IllegalArgumentException("text is over 4 MiB", e) }
                    }
                    require(text.size <= TextPage.MAX_BYTES) { "text is over 4 MiB" }
                    val valid = TextPage.validate(text) ?: throw IllegalArgumentException("not a UTF-8 text file")
                    val html = textHtml(valid, s.line, colors.css(styled = true))
                    withContext(Dispatchers.Main) { w.loadDataWithBaseURL(base, html, "text/html", "utf-8", null) }
                }
                is PageSource.Document -> {
                    loading = true
                    val html = withContext(Dispatchers.IO) {
                        try { fetch(s.path, DocumentPage.MAX_BYTES).body }
                        catch (e: PageServeClient.TooLarge) { throw IllegalArgumentException("document is over 4 MiB", e) }
                    }
                    require(html.size <= DocumentPage.MAX_BYTES) { "document is over 4 MiB" }
                    val rendered = DocumentPage.render(html, colors.css(styled = true))
                        ?: throw IllegalArgumentException("not a UTF-8 html file")
                    withContext(Dispatchers.Main) {
                        allowDocumentLoad.set(true)
                        w.loadDataWithBaseURL(base, rendered, "text/html", "utf-8", null)
                    }
                }
                is PageSource.Pdf, is PageSource.Other, is PageSource.Forwarded -> {} // проброс приходит сюда уже ссылкой (PaneOverlay)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e // экран ушёл или загрузка перезапущена: не ошибка страницы
        } catch (e: Exception) {
            error = e.message ?: e.toString(); loading = false
            onLoad(WebLoad("failed", error = error), null)
        }
    }

    outside?.let { u ->
        AlertDialog(onDismissRequest = { outside = null },
            title = { Text(stringResource(R.string.page_open_browser)) }, text = { Text(u.toString()) },
            confirmButton = { TextButton(onClick = { outside = null; runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, u)) } }) { Text(stringResource(R.string.open)) } },
            dismissButton = { TextButton(onClick = { outside = null }) { Text(stringResource(android.R.string.cancel)) } })
    }
}

/** Открытый PDF: рендерер не потокобезопасен и держит одну страницу — доступ под замком. */
class PdfDoc(private val file: java.io.File) : AutoCloseable {
    private val fd = android.os.ParcelFileDescriptor.open(file, android.os.ParcelFileDescriptor.MODE_READ_ONLY)
    private val renderer = android.graphics.pdf.PdfRenderer(fd)
    private val lock = kotlinx.coroutines.sync.Mutex()
    val count get() = renderer.pageCount

    /** Страница [i] шириной [width] пикселей, на белом листе. */
    suspend fun render(i: Int, width: Int): android.graphics.Bitmap = lock.withLock {
        withContext(Dispatchers.IO) {
            renderer.openPage(i).use { p ->
                val h = (p.height.toFloat() * width / p.width).toInt().coerceIn(1, 8192)
                android.graphics.Bitmap.createBitmap(width, h, android.graphics.Bitmap.Config.ARGB_8888).also { b ->
                    b.eraseColor(android.graphics.Color.WHITE)
                    p.render(b, null, null, android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                }
            }
        }
    }

    override fun close() { runCatching { renderer.close() }; runCatching { fd.close() }; file.delete() }
}

/** PDF без WebView (он PDF не показывает): байты по каналу → PdfRenderer; страницы рисуются по мере прокрутки. */
@Composable
private fun PdfPages(path: String, fetch: (String) -> PageServeClient.Response, modifier: Modifier, onLoad: (WebLoad, String?) -> Unit) {
    val ctx = LocalContext.current
    var doc by remember { mutableStateOf<PdfDoc?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    DisposableEffect(path) { onDispose { doc?.close(); doc = null } }
    LaunchedEffect(path) {
        onLoad(WebLoad("loading"), path)
        try {
            doc = withContext(Dispatchers.IO) {
                val bytes = fetch(path).body
                require(bytes.size >= 4 && String(bytes, 0, 4, Charsets.ISO_8859_1) == "%PDF") { "not a PDF" }
                PdfDoc(java.io.File.createTempFile("page", ".pdf", ctx.cacheDir).apply { writeBytes(bytes) })
            }
            onLoad(WebLoad("loaded", path.substringAfterLast('/')), path)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: e.toString()
            onLoad(WebLoad("failed", error = error), path)
        }
    }
    val width = ctx.resources.displayMetrics.widthPixels
    Box(modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainer).testTag("page-pdf")) {
        val d = doc
        when {
            error != null -> Text(stringResource(R.string.page_load_failed) + "\n" + error, Modifier.align(Alignment.Center).padding(24.dp))
            d == null -> CircularProgressIndicator(Modifier.align(Alignment.Center))
            else -> androidx.compose.foundation.lazy.LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(d.count) { i ->
                    val bmp by androidx.compose.runtime.produceState<android.graphics.Bitmap?>(null, d, i) { value = runCatching { d.render(i, width) }.getOrNull() }
                    val b = bmp
                    if (b == null) Box(Modifier.fillMaxWidth().aspectRatio(0.707f).background(Color.White))
                    else androidx.compose.foundation.Image(b.asImageBitmap(), null, Modifier.fillMaxWidth(), contentScale = androidx.compose.ui.layout.ContentScale.FillWidth)
                }
            }
        }
    }
}
