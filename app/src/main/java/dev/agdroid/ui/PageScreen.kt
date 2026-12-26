package dev.agdroid.ui

import androidx.compose.runtime.rememberUpdatedState

import android.annotation.SuppressLint
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import dev.agdroid.core.HostLook
import dev.agdroid.core.PageBridge
import java.util.concurrent.atomic.AtomicReference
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
import android.content.res.Configuration
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.view.ContextThemeWrapper
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebSettingsCompat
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
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.agdroid.R
import dev.agdroid.core.MarkdownPage
import dev.agdroid.core.PageOrigin
import dev.agdroid.core.PageSource
import dev.agdroid.core.PageTheme
import dev.agdroid.core.PresentationPage
import dev.agdroid.ssh.PageLink
import dev.agdroid.ssh.PageServeClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock
import androidx.compose.foundation.layout.aspectRatio
import java.io.ByteArrayInputStream
import java.util.Base64
import java.util.UUID

/** Цвета страницы: тема телефона или терминала мака с учётом `backgroundColor` страницы (04 §5.1). */
typealias PageColors = PageTheme.Resolved

private fun Color.hex() = "#%06x".format(toArgb() and 0xffffff)

@Composable
fun pageColors(hostLook: HostLook? = null, pageBackground: String? = null): PageColors {
    val bg = MaterialTheme.colorScheme.background.hex()
    val fg = MaterialTheme.colorScheme.onBackground.hex()
    return PageTheme.resolve(
        phoneBackground = bg,
        phoneForeground = fg,
        phoneDark = PageTheme.isDarkHex(bg),
        hostLook = hostLook,
        pageBackground = pageBackground,
    )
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

/**
 * Синхронизирует `prefers-color-scheme` WebView с темой страницы без перезагрузки (как `overrideUserInterfaceStyle`
 * на iPhone в `PaneSession.swift:187` и `PageSession.swift:210`): на API 33+ Chromium читает `android:isLightTheme`
 * из темы контекста `WebView` при обновлении `WebPreferences`, на API 29–32 — `FORCE_DARK` с `MEDIA_QUERY_ONLY`.
 */
internal fun webThemeRes(dark: Boolean) =
    if (dark) android.R.style.Theme_Material_NoActionBar else android.R.style.Theme_Material_Light_NoActionBar

internal fun applyWebColorScheme(view: WebView, dark: Boolean) {
    (view.context as? ContextThemeWrapper)?.setTheme(webThemeRes(dark))
    val cfg = Configuration(view.resources.configuration).apply {
        uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
            if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
    }
    view.dispatchConfigurationChanged(cfg)
    if (Build.VERSION.SDK_INT >= 33) {
        // В Chromium AwDarkMode перечитывает isLightTheme при updateWebkitPreferencesLocked (AwSettings.setAlgorithmicDarkeningAllowed).
        runCatching {
            view.settings.isAlgorithmicDarkeningAllowed = true
            view.settings.isAlgorithmicDarkeningAllowed = false
        }
    } else {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.FORCE_DARK_STRATEGY)) {
            @Suppress("DEPRECATION")
            WebSettingsCompat.setForceDarkStrategy(view.settings, WebSettingsCompat.DARK_STRATEGY_WEB_THEME_DARKENING_ONLY)
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.FORCE_DARK)) {
            @Suppress("DEPRECATION")
            WebSettingsCompat.setForceDark(view.settings, if (dark) WebSettingsCompat.FORCE_DARK_ON else WebSettingsCompat.FORCE_DARK_OFF)
        }
    }
}

private const val HTML_SPACE = " \t\r\n\u000C"
private const val WS = """[ \t\r\n\u000C]"""
private const val ATTR_NAME = """[A-Za-z_:][A-Za-z0-9_.:-]*"""
private const val ATTR_VAL = """(?:"[^<>"]*"|'[^<>']*'|[^ \t\r\n\u000C<>"'`=]+)"""
private const val TAG_ATTRS = """(?:$WS+$ATTR_NAME(?:$WS*=$WS*$ATTR_VAL)?)*$WS*"""
private val DOCTYPE_AT = Regex("""<!doctype\b[^<>]*>""", RegexOption.IGNORE_CASE)
private val HTML_TAG_AT = Regex("""<html$TAG_ATTRS>""", RegexOption.IGNORE_CASE)
private val HEAD_TAG_AT = Regex("""<head$TAG_ATTRS>""", RegexOption.IGNORE_CASE)

/**
 * Сканирует комментарий HTML5 от `<!--` в [start] по состояниям WHATWG HTML 13.2.5.42–13.2.5.50
 * (`<!-->`, `<!--->`, `-->`, `--!>`). Возвращает индекс сразу после `>`, либо -1 если комментарий не закрыт.
 */
private fun skipHtmlComment(html: String, start: Int): Int {
    if (!html.startsWith("<!--", start)) return -1
    var i = start + 4
    val n = html.length
    if (i >= n) return -1
    if (html[i] == '>') return i + 1
    var state = 0 // 0=body, 1=end-dash, 2=end, 3=end-bang
    if (html[i] == '-') {
        i++
        if (i >= n) return -1
        if (html[i] == '>') return i + 1
        state = if (html[i] == '-') { i++; 2 } else 0
    }
    while (i < n) {
        val c = html[i++]
        state = when (state) {
            0 -> if (c == '-') 1 else 0
            1 -> if (c == '-') 2 else 0
            2 -> when (c) { '>' -> return i; '-' -> 2; '!' -> 3; else -> 0 }
            else -> when (c) { '>' -> return i; '-' -> 1; else -> 0 }
        }
    }
    return -1
}

/**
 * Позиция в начале реального `<head>` строго по правилам разбора HTML5: проходит только BOM, ASCII-пробелы HTML
 * (` `, `\t`, `\r`, `\n`, `\f` — не `\v`), корректные комментарии HTML5, `<!doctype>`, `<html>` и `<head>` без `<`/`>`
 * в атрибутах. Сохраняет standards mode при комментарии до doctype и всегда кладёт CSP-meta в `<head>` до скриптов.
 */
private fun headInsertIndex(html: String): Int {
    var i = if (html.startsWith('\uFEFF')) 1 else 0
    fun skipSpaceAndComments() {
        while (i < html.length) {
            if (html[i] in HTML_SPACE) { i++; continue }
            val after = skipHtmlComment(html, i)
            if (after > i) { i = after; continue }
            break
        }
    }
    fun skip(r: Regex): Boolean {
        val m = r.matchAt(html, i) ?: return false
        i = m.range.last + 1
        return true
    }
    skipSpaceAndComments()
    if (skip(DOCTYPE_AT)) skipSpaceAndComments()
    if (skip(HTML_TAG_AT)) skipSpaceAndComments()
    skip(HEAD_TAG_AT)
    return i
}

/** Вставка темы и viewport в HTML-файл страницы: `<style id="agterm-theme">` первым в документе. */
fun injectTheme(
    html: String,
    css: String,
    nonce: String? = null,
    script: String = "",
    noScript: Boolean = false,
    policy: String? = null,
): String {
    val viewport = if (Regex("<meta[^>]+name\\s*=\\s*[\"']?viewport", RegexOption.IGNORE_CASE).containsMatchIn(html)) ""
        else "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">"
    val n = nonce?.let { " nonce=\"$it\"" }.orEmpty()
    // без --js страница получает политику и первым же тегом: заголовок ответа WebView применяет не во всех версиях
    val csp = if (noScript) {
        val value = policy ?: if (nonce != null) dev.agdroid.core.PageBridge.noScriptPolicy(nonce) else dev.agdroid.core.PageBridge.noScriptPolicy()
        "<meta http-equiv=\"Content-Security-Policy\" content=\"$value\">"
    } else ""
    val scripts = if (noScript && nonce == null) "" else {
        "<script$n>$FILE_GUARD</script>" + if (script.isNotEmpty()) "<script$n>$script</script>" else ""
    }
    val tag = "$csp$viewport<style id=\"agterm-theme\">$css</style>$scripts"
    val at = headInsertIndex(html)
    return html.substring(0, at) + tag + html.substring(at)
}

/** Политика для HTML-подфреймов без `--js`, чтобы запрет авторских скриптов действовал и без CSP-заголовка WebView. */
private fun injectNoScriptPolicy(html: String, nonce: String?): String {
    val value = if (nonce != null) PageBridge.noScriptPolicy(nonce) else PageBridge.noScriptPolicy()
    val policy = "<meta http-equiv=\"Content-Security-Policy\" content=\"$value\">"
    val at = headInsertIndex(html)
    return html.substring(0, at) + policy + html.substring(at)
}

/** Markdown-страница целиком: `.md` и картинки по каналу, HTML из ассетов (04 §5.4). */
suspend fun buildMarkdown(fetch: (String) -> PageServeClient.Response, path: String, assets: (String) -> String, css: String, links: Boolean = false): String =
    withContext(Dispatchers.IO) {
        val md = fetch(path).body
        require(md.size <= MarkdownPage.MAX_BYTES) { "markdown is over 4 MiB" }
        val text = md.toString(Charsets.UTF_8)
        var total = 0
        val images = MarkdownPage.imageReferences(text, MarkdownPage.folderOf(path)).mapNotNull { img ->
            val r = runCatching { fetch(img.path) }.getOrNull() ?: return@mapNotNull null
            if (!r.mimeType.startsWith("image/") || total + r.body.size > MarkdownPage.MAX_IMAGE_BYTES) return@mapNotNull null
            total += r.body.size
            img.reference to "data:${r.mimeType};base64," + Base64.getEncoder().encodeToString(r.body)
        }
        MarkdownPage.html(text, images, assets("markdown/page.css"),
            listOf(assets("markdown/markdown-it-14.1.0.min.js"), assets("markdown/highlight-11.11.1.min.js"), assets("markdown/render.js")),
            UUID.randomUUID().toString().replace("-", ""), css, links)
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
            PageWeb(page, link::fetch, bridge = link::bridge, ownSession = link.session, onBars = { barsHidden = it }, barsHidden = barsHidden)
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
    internal var beforeNavigate: ((WebView) -> Unit)? = null
    fun back() { web?.takeIf { it.canGoBack() }?.let { beforeNavigate?.invoke(it); it.goBack() } }
    fun forward() { web?.takeIf { it.canGoForward() }?.let { beforeNavigate?.invoke(it); it.goForward() } }
    fun reload() { web?.let { beforeNavigate?.invoke(it); it.reload() } ?: reloadOriginal?.invoke() }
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

/** Картинка во всю ширину на фоне темы, по высоте — по центру окна; [src] — data-URI. */
fun imageHtml(src: String, css: String) =
    "<!doctype html><html><head><meta name=\"viewport\" content=\"width=device-width, initial-scale=1\"><style id=\"agterm-theme\">$css</style>" +
        "<style>html,body{margin:0;background-color:var(--agterm-background)}img{display:block;width:100%;height:auto}</style></head><body><img src=\"${MarkdownPage.escaped(src)}\">" +
        "<script>function c(){var i=document.images[0];document.body.style.paddingTop=Math.max(0,(innerHeight-i.offsetHeight)/2)+'px'}" +
        "addEventListener('resize',c);document.images[0].addEventListener('load',c);c()</script></body></html>"

/** Своя команда page-строки (iOS `PanePages.ownCommand`): null — выполнена, иначе отказ, как его дал бы мак. */
private fun ownCommand(view: WebView, control: PageControl, own: PageBridge.Own): String? = when (own) {
    is PageBridge.Own.Reload -> { if (own.current) view.reload() else control.reloadOriginal(); null }
    is PageBridge.Own.Navigate -> when (own.to) {
        "back" -> if (view.canGoBack()) { view.goBack(); null } else PageBridge.noHistory("back")
        "forward" -> if (view.canGoForward()) { view.goForward(); null } else PageBridge.noHistory("forward")
        "browser", "finder" -> PageBridge.REMOTE_FILE
        else -> PageBridge.NAVIGATION
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun PageWeb(
    page: PresentationPage,
    fetch: (String) -> PageServeClient.Response,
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
    /** Тема терминала мака для страниц поверх панели (iOS `PhoneWeb.swift:150-166`); null — цвета телефона. */
    hostLook: HostLook? = null,
) {
    if (page.source is PageSource.Pdf) return PdfPages(page.source.path, fetch, modifier, onLoad)
    if (page.source is PageSource.Text) {
        val t = remember(page.page) { TextController(log = false, follow = false, path = page.source.path) }
        return TextPageView(page, fetch, null, t, modifier, onLoad = onLoad, hostLook = hostLook)
    }
    val ctx = LocalContext.current
    val colors = pageColors(hostLook, page.backgroundColor)
    val styled = PageTheme.styled(page.source)
    // shouldInterceptRequest работает в фоновом IO-потоке WebView: держим актуальную тему потокобезопасно
    val currentColors = remember { AtomicReference(colors) }
    SideEffect { currentColors.set(colors) }
    val lastApplied = remember { AtomicReference<PageColors?>(null) }
    val lastServedColors = remember { AtomicReference<PageColors?>(null) }
    val docStart = remember { arrayOfNulls<ScriptHandler>(1) }
    var web by remember { mutableStateOf<WebView?>(null) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var outside by remember { mutableStateOf<Uri?>(null) }
    var canBack by remember { mutableStateOf(false) }
    var canForward by remember { mutableStateOf(false) }
    var released by remember { mutableStateOf(false) }
    var activeLoadUrl by remember { mutableStateOf<String?>(null) }
    var chromeProgress by remember { mutableStateOf(-1) }
    var navEpoch by remember { mutableStateOf(0) }
    var transientJsDepth by remember { mutableStateOf(0) }
    var pendingThemeSync by remember { mutableStateOf(false) }
    val origin = PageOrigin.host(page.page)
    val firstHost = (page.source as? PageSource.Url)?.let { Uri.parse(it.url).host }
    val assets = remember { { name: String -> ctx.assets.open(name).bufferedReader().use { it.readText() } } }
    val document = page.source is PageSource.Document
    val links = page.markdownLinks?.takeIf { page.source is PageSource.Markdown }
    val bridged = bridge != null && PageBridge.bridged(page.source) && WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
    val nonce = remember(page.page) { java.util.UUID.randomUUID().toString().replace("-", "") }
    val bridgeScript = remember(page.page) { PageBridge.script(page.javascript) + if (refusesText) dev.agdroid.core.Panels.TEXT_GUARD else "" }
    // У file-страницы без --js с мостом JS включён ради `data-agterm`, авторские скрипты держит HTTP CSP с nonce.
    // У document и file без --js и без моста `javaScriptEnabled` остаётся `false` при разборе и в покое (нативный
    // `<noscript>` везде, включая закрытый Declarative Shadow DOM) + HTTP CSP `script-src 'none'`; при живой смене
    // темы JS включается только на время `evaluateJavascript(updateScript)` и возвращается в `false` в колбэке, а
    // `@media (scripting: none)` на `:root` гарантирует перерасчёт и возврат `<noscript>` после выключения JS.
    // У внешней URL-страницы без --js `javaScriptEnabled` не включается вовсе: обновляются фон и `prefers-color-scheme`.
    val noScript = (page.source is PageSource.File && !page.javascript) || document
    val transientJs = noScript && !bridged
    // В Chromium `view.progress` синхронно читает `!mWebContents.isLoading() ? 100 : loadProgress*100` (10..100);
    // в Robolectric `getProgress()` всегда 0, поэтому падаем на `chromeProgress` из `onProgressChanged`.
    fun loadProgress(view: WebView): Int = if (view.progress > 0 || chromeProgress < 0) view.progress else chromeProgress
    fun themeCss(resolved: PageColors): String = resolved.css(styled) +
        if (transientJs) " @media (scripting: none) { :root { --agterm-scripting: 0; } }" else ""
    fun cancelTransientJs(view: WebView) {
        if (chromeProgress >= 0) chromeProgress = 0
        if (transientJs) {
            navEpoch++
            transientJsDepth = 0
            view.settings.javaScriptEnabled = false
        }
    }
    fun applyCssLive(view: WebView, resolved: PageColors) {
        if (transientJs) {
            if (loading || loadProgress(view) < 100) {
                pendingThemeSync = true
                return
            }
            pendingThemeSync = false
            val epoch = navEpoch
            transientJsDepth++
            view.settings.javaScriptEnabled = true
            view.evaluateJavascript(PageTheme.updateScript(themeCss(resolved))) {
                if (epoch != navEpoch) return@evaluateJavascript
                transientJsDepth = (transientJsDepth - 1).coerceAtLeast(0)
                if (transientJsDepth == 0 && !released) view.settings.javaScriptEnabled = false
            }
        } else if (view.settings.javaScriptEnabled) {
            view.evaluateJavascript(PageTheme.updateScript(resolved.css(styled)), null)
        }
    }
    // включён только пока есть куда листать: иначе predictive back показал бы уход со страницы, а не случилось бы ничего
    androidx.activity.compose.BackHandler(enabled = takesBack && canBack) {
        web?.takeIf { it.canGoBack() }?.let { cancelTransientJs(it); it.goBack() }
    }
    fun installDocStart(view: WebView, resolved: PageColors) {
        docStart[0]?.remove()
        docStart[0] = null
        if (page.source is PageSource.Url && view.settings.javaScriptEnabled &&
            WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
        ) {
            docStart[0] = WebViewCompat.addDocumentStartJavaScript(
                view,
                PageTheme.documentStartScript(resolved.css(styled = false)),
                setOf("*"),
            )
        }
    }
    /** Документ по ссылке markdown-страницы: только `.md` внутри `root`, собранный как первый; всё прочее — 404. */
    fun linkedMarkdown(path: String, mainFrame: Boolean): WebResourceResponse {
        fun refuse(why: String) = WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(why.toByteArray()))
        val src = (page.source as PageSource.Markdown).path
        val file = if (MarkdownPage.normalize(path) == MarkdownPage.normalize(src)) src else MarkdownPage.linkedDocument(path, links!!.root)
        if (!mainFrame || file == null) return refuse("not a linked markdown file")
        return try {
            val html = kotlinx.coroutines.runBlocking { buildMarkdown(fetch, file, assets, currentColors.get().css(styled = true), links = true) }
            WebResourceResponse("text/html", "utf-8", 200, "OK", mapOf("Cache-Control" to "no-store"), ByteArrayInputStream(html.toByteArray()))
        } catch (e: Exception) { refuse(e.message ?: e.toString()) }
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
                val initial = currentColors.get()
                WebView(ContextThemeWrapper(c, webThemeRes(initial.dark))).apply {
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
                    // свой JS у markdown, текста и картинки, у HTML-файла с мостом скрипты автора держит HTTP CSP с nonce;
                    // у document, file без --js/моста и URL без --js `javaScriptEnabled` выключен
                    settings.javaScriptEnabled = !transientJs && (page.javascript || bridged || page.source is PageSource.Markdown || page.source is PageSource.Text || page.source is PageSource.Image)
                    settings.domStorageEnabled = page.javascript && !document
                    // У документа сеть и сторонние запросы режут HTTP CSP (`default-src 'none'`) и `shouldInterceptRequest` (403);
                    // сам документ отдаётся через `shouldInterceptRequest`, чтобы Chromium применял HTTP-заголовок CSP до разбора HTML.
                    settings.blockNetworkLoads = false
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    runCatching { settings.isAlgorithmicDarkeningAllowed = false }
                    lastApplied.set(initial)
                    setBackgroundColor(android.graphics.Color.parseColor(initial.background))
                    applyWebColorScheme(this, initial.dark)
                    installDocStart(this, initial)
                    // снаружи в страницу тащат только текст: файл (uri, картинка) не принимаем
                    setOnDragListener { _, e ->
                        e.action == android.view.DragEvent.ACTION_DRAG_STARTED && e.clipDescription?.let { d ->
                            (0 until d.mimeTypeCount).any { !d.getMimeType(it).startsWith("text/") }
                        } == true
                    }
                    webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                            if (page.source is PageSource.Document) {
                                val docPath = page.source.path
                                if (!request.isForMainFrame || request.url.host != origin || request.url.path != docPath) {
                                    return WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                                }
                                return try {
                                    val bytes = fetch(docPath).body
                                    require(bytes.size <= MarkdownPage.MAX_BYTES) { "document is over 4 MiB" }
                                    val served = currentColors.get()
                                    lastServedColors.set(served)
                                    val policy = PageBridge.documentNoScriptPolicy()
                                    val body = injectTheme(bytes.toString(Charsets.UTF_8), themeCss(served), noScript = true, policy = policy).toByteArray()
                                    WebResourceResponse("text/html", "utf-8", 200, "OK",
                                        mapOf("Cache-Control" to "no-store", "Content-Security-Policy" to policy), ByteArrayInputStream(body))
                                } catch (e: Exception) {
                                    WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), ByteArrayInputStream((e.message ?: "").toByteArray()))
                                }
                            }
                            if (request.url.host != origin) {
                                // WebView не вызывает shouldOverrideUrlLoading для POST-форм: не даём не-URL странице
                                // уйти на чужой хост мимо origin и CSP-политики
                                if (page.source !is PageSource.Url && request.isForMainFrame) {
                                    return WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                                }
                                return null
                            }
                            val path = request.url.path ?: return null
                            if (links != null) return linkedMarkdown(path, request.isForMainFrame)
                            return try {
                                val r = fetch(path)
                                val (mime, charset) = r.mimeType.split(";").let { it[0].trim() to it.getOrNull(1)?.substringAfter("charset=")?.trim() }
                                val isHtml = mime.equals("text/html", ignoreCase = true)
                                val csp = if (bridged) PageBridge.noScriptPolicy(nonce) else PageBridge.noScriptPolicy()
                                val body = when {
                                    isHtml && request.isForMainFrame -> {
                                        val served = currentColors.get()
                                        lastServedColors.set(served)
                                        injectTheme(
                                            r.body.toString(Charsets.UTF_8),
                                            themeCss(served),
                                            nonce.takeIf { bridged },
                                            if (bridged) bridgeScript else "",
                                            noScript,
                                            csp.takeIf { noScript },
                                        ).toByteArray()
                                    }
                                    isHtml && noScript -> injectNoScriptPolicy(r.body.toString(Charsets.UTF_8), nonce.takeIf { bridged }).toByteArray()
                                    else -> r.body
                                }
                                val headers = mapOf("Cache-Control" to "no-store") +
                                    if (noScript) mapOf("Content-Security-Policy" to csp) else emptyMap()
                                WebResourceResponse(mime, charset ?: if (mime.startsWith("text/")) "utf-8" else null, 200, "OK",
                                    headers, ByteArrayInputStream(body))
                            } catch (e: Exception) {
                                WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), ByteArrayInputStream((e.message ?: "").toByteArray()))
                            }
                        }

                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                            val u = request.url
                            if (u.host == origin && links != null) {
                                // чужая или не-.md ссылка под своим хостом: не переходим вовсе
                                val p = u.path.orEmpty()
                                return MarkdownPage.normalize(p) != MarkdownPage.normalize((page.source as PageSource.Markdown).path) &&
                                    MarkdownPage.linkedDocument(p, links.root) == null
                            }
                            if (u.host == origin && !document) {
                                if (request.isForMainFrame) cancelTransientJs(view)
                                return false
                            }
                            val isWeb = u.scheme == "http" || u.scheme == "https"
                            if (page.source is PageSource.Url && isWeb && (page.browse || u.host == firstHost)) return false
                            if (isWeb) outside = u
                            return true
                        }

                        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                            loading = true
                            activeLoadUrl = url
                            cancelTransientJs(view)
                            error = null
                            onLoad(WebLoad("loading", canGoBack = view.canGoBack(), canGoForward = view.canGoForward()), address(url))
                        }
                        // и pushState/replaceState одностраничного приложения: страница не перезагружается,
                        // а activeLoadUrl обновляется, чтобы последующий onPageFinished с новым URL не был отброшен
                        override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                            if (url != null) activeLoadUrl = url
                            canBack = view.canGoBack(); canForward = view.canGoForward()
                        }
                        override fun onPageCommitVisible(view: WebView, url: String?) {
                            if (!transientJs && view.settings.javaScriptEnabled) {
                                view.evaluateJavascript(PageTheme.updateScript(currentColors.get().css(styled)), null)
                            }
                        }
                        override fun onPageFinished(view: WebView, url: String?) {
                            // Отменённая загрузка (ERR_ABORTED) тоже шлёт onPageFinished; пока идёт новая загрузка
                            // (`progress < 100`) или адрес принадлежит старой навигации (не считая якорь `#hash`),
                            // не снимаем loading и не включаем JS.
                            val active = activeLoadUrl
                            val isFragment = active != null && url != null && url.substringBefore('#') == active.substringBefore('#')
                            val staleUrl = active != null && url != null && url != active && !isFragment
                            if (loadProgress(view) < 100 || staleUrl) return
                            activeLoadUrl = url
                            loading = false; canBack = view.canGoBack(); canForward = view.canGoForward()
                            if (transientJs) {
                                val latest = currentColors.get()
                                val served = lastServedColors.get()
                                if (pendingThemeSync || (served != null && served != latest)) applyCssLive(view, latest)
                            } else if (view.settings.javaScriptEnabled) {
                                view.evaluateJavascript(PageTheme.updateScript(currentColors.get().css(styled)), null)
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
                    webChromeClient = object : android.webkit.WebChromeClient() {
                        override fun onProgressChanged(view: WebView?, newProgress: Int) { chromeProgress = newProgress }
                        override fun onCloseWindow(window: WebView?) { onClose?.invoke() }
                    }
                    web = this
                    control.web = this
                    control.beforeNavigate = ::cancelTransientJs
                }
            }, onRelease = {
                released = true
                docStart[0]?.remove(); docStart[0] = null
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
                IconButton(onClick = { web?.takeIf { it.canGoBack() }?.let { cancelTransientJs(it); it.goBack() } }, enabled = canBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.page_back)) }
                IconButton(onClick = { web?.takeIf { it.canGoForward() }?.let { cancelTransientJs(it); it.goForward() } }, enabled = canForward) { Icon(Icons.AutoMirrored.Filled.ArrowForward, stringResource(R.string.page_forward)) }
                IconButton(onClick = { web?.let { cancelTransientJs(it); it.reload() } }) { Icon(Icons.Filled.Refresh, stringResource(R.string.page_reload)) }
            }
        }
    }

    // Живое обновление темы без перезагрузки: сохраняет открытый документ, ввод формы, прокрутку и историю.
    LaunchedEffect(web, colors) {
        val w = web ?: return@LaunchedEffect
        val prev = lastApplied.getAndSet(colors)
        if (prev == colors) return@LaunchedEffect
        w.setBackgroundColor(android.graphics.Color.parseColor(colors.background))
        if (prev?.dark != colors.dark) applyWebColorScheme(w, colors.dark)
        installDocStart(w, colors)
        applyCssLive(w, colors)
    }

    // Загрузка: только при смене страницы или явной перезагрузке (смена темы документ не перезагружает).
    // WebView — только из главного потока: после IO корутина не обязана на него вернуться (E2E это поймал).
    var generation by remember { mutableStateOf(0) }
    control.reloadOriginal = { error = null; generation++ }
    LaunchedEffect(web, page.source, generation) {
        val w = web ?: return@LaunchedEffect
        val base = "https://$origin/"
        try {
            when (val s = page.source) {
                is PageSource.Url -> withContext(Dispatchers.Main) { w.loadUrl(s.url) }
                is PageSource.File -> withContext(Dispatchers.Main) { cancelTransientJs(w); w.loadUrl(PageOrigin.url(page.page, s.path)) }
                is PageSource.Markdown -> if (links != null) {
                    // со ссылками — настоящая навигация: каждый .md собирает перехват, история и «назад» у WebView
                    withContext(Dispatchers.Main) { w.loadUrl(PageOrigin.url(page.page, s.path)) }
                } else {
                    loading = true
                    val html = buildMarkdown(fetch, s.path, assets, currentColors.get().css(styled = true))
                    withContext(Dispatchers.Main) { w.loadDataWithBaseURL(base, html, "text/html", "utf-8", null) }
                }
                is PageSource.Image -> {
                    loading = true
                    val r = withContext(Dispatchers.IO) { fetch(s.path) }
                    require(r.body.size <= MarkdownPage.MAX_IMAGE_BYTES) { "image is over 32 MiB" }
                    val mime = r.mimeType.substringBefore(';').trim().takeIf { it.startsWith("image/") } ?: "image/png"
                    val uri = "data:$mime;base64," + java.util.Base64.getEncoder().encodeToString(r.body)
                    withContext(Dispatchers.Main) { w.loadDataWithBaseURL(base, imageHtml(uri, currentColors.get().css(styled = false)), "text/html", "utf-8", null) }
                }
                is PageSource.Text -> {
                    loading = true
                    val text = withContext(Dispatchers.IO) { fetch(s.path).body }
                    require(text.size <= MarkdownPage.MAX_BYTES) { "text is over 4 MiB" }
                    val html = textHtml(text.toString(Charsets.UTF_8), s.line, currentColors.get().css(styled = true))
                    withContext(Dispatchers.Main) { w.loadDataWithBaseURL(base, html, "text/html", "utf-8", null) }
                }
                is PageSource.Document -> withContext(Dispatchers.Main) { cancelTransientJs(w); w.loadUrl(PageOrigin.url(page.page, s.path)) }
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
