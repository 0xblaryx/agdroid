package dev.agdroid.core

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.net.URLDecoder
import java.util.Base64

/**
 * Markdown-страница по образцу agterm (`agtermCore/Sources/agtermCore/MarkdownPage.swift` и
 * `agterm/Views/MarkdownProbe.swift`): телефон сам читает `.md` по каналу, картинки из той же папки
 * встраивает как `data:` под общим бюджетом байтов, пикселей и числа уникальных проверок, а HTML собирает
 * тем же каркасом — текст в скрытом div, рендер markdown-it + highlight.js + render.js из ассетов.
 */
object MarkdownPage {
    const val MAX_BYTES = 4 shl 20
    const val MAX_IMAGE_BYTES = 32 shl 20
    const val MAX_IMAGE_PIXELS = ImagePage.MAX_PIXELS
    const val MAX_IMAGES = 256

    data class Image(val reference: String, val path: String)

    /** Встроенные картинки (`MarkdownPage.Embedded`): каждый файл один раз в [uris], все алиасы ссылаются на его индекс. */
    data class Embedded(val uris: List<String> = emptyList(), val references: Map<String, Int> = emptyMap())

    /** Проверяет размер (≤ 4 MiB), валидный UTF-8 и отсутствие NUL (`MarkdownProbe.read` / `TextPage.validate`). */
    fun validate(data: ByteArray): String? =
        if (data.size <= MAX_BYTES) TextPage.validate(data) else null

    /**
     * Отделяет ведущий YAML-блок так же, как `MarkdownPage.frontmatter` и `render.js`:
     * `---` на первой строке, тело, закрывающий `---` с опциональными пробелами/табами и LF/CRLF или EOF.
     * Незакрытый открывающий `---` остаётся обычным markdown.
     */
    fun frontmatter(markdown: String): Pair<String?, String> {
        fun isFence(at: Int) = at + 3 <= markdown.length &&
            markdown[at] == '-' && markdown[at + 1] == '-' && markdown[at + 2] == '-'
        fun lineEnd(at: Int): Int? = when {
            at < markdown.length && markdown[at] == '\n' -> at + 1
            at + 1 < markdown.length && markdown[at] == '\r' && markdown[at + 1] == '\n' -> at + 2
            else -> null
        }
        if (!isFence(0)) return null to markdown
        val start = lineEnd(3) ?: return null to markdown
        for (end in start until markdown.length) {
            val line = lineEnd(end) ?: continue
            if (!isFence(line)) continue
            var after = line + 3
            while (after < markdown.length && (markdown[after] == ' ' || markdown[after] == '\t')) after++
            if (after != markdown.length && lineEnd(after) == null) continue
            val rest = lineEnd(after) ?: markdown.length
            return markdown.substring(start, end) to markdown.substring(rest)
        }
        return null to markdown
    }

    /**
     * Картинки документа в порядке появления, только файлы строго внутри [folder] (лексически).
     * Пропускает YAML frontmatter, огороженные блоки кода (`` ``` `` / `~~~`, в том числе в цитатах `>`)
     * и встроенный код в обратных кавычках. Дедупликация по нормализованному пути и лимит [MAX_IMAGES]
     * выполняются в [MarkdownEmbedding], чтобы алиасы одной картинки не тратили квоту и не запрашивались дважды.
     */
    fun imageReferences(markdown: String, folder: String): List<Image> {
        val body = stripInlineCode(stripFencedCode(frontmatter(markdown).second))
        val defs = referenceDefinitions(body)
        val raw = mutableListOf<Pair<Int, String>>()

        // 1. Inline markdown images: ![alt](<dest> "title") or ![alt](dest "title")
        val mdInline = Regex("""!\[[^\]]*]\(\s*(?:<([^>\r\n]+)>|([^\s)>]+))(?:\s+(?:"[^"]*"|'[^']*'|\([^)]*\)))?\s*\)""")
        for (m in mdInline.findAll(body)) {
            if (isEscaped(body, m.range.first)) continue
            val dest = m.groupValues[1].ifEmpty { m.groupValues[2] }
            raw += m.range.first to dest
        }

        // 2. Reference-style markdown images: ![alt][label], ![label][], and shortcut ![label]
        val mdRef = Regex("""!\[([^\]]*)]\[([^\]]*)]""")
        for (m in mdRef.findAll(body)) {
            if (isEscaped(body, m.range.first)) continue
            val label = normalizeLabel(m.groupValues[2].ifEmpty { m.groupValues[1] })
            val dest = defs[label] ?: continue
            raw += m.range.first to dest
        }
        val mdShortcut = Regex("""!\[([^\]]+)](?![(\[])""")
        for (m in mdShortcut.findAll(body)) {
            if (isEscaped(body, m.range.first)) continue
            val dest = defs[normalizeLabel(m.groupValues[1])] ?: continue
            raw += m.range.first to dest
        }

        // 3. HTML <img src="..."> outside frontmatter and code blocks
        val html = Regex("""<img\b[^>]*\bsrc\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        for (m in html.findAll(body)) {
            raw += m.range.first to m.groupValues[1]
        }

        val found = mutableListOf<Image>()
        val seen = mutableSetOf<String>()
        for ((_, src) in raw.sortedBy { it.first }) {
            val reference = runCatching { URLDecoder.decode(src.replace("+", "%2B"), "UTF-8") }.getOrDefault(src)
            if (!seen.add(reference)) continue
            if (isMarkdown(reference)) continue // мак отдал бы его текстом
            val path = lexicalPath(reference, folder) ?: continue
            found += Image(reference, path)
        }
        return found
    }

    /** Путь [reference] относительно [folder] без чтения диска; null, если выходит за папку, `~`, NUL, схема или пусто. */
    fun lexicalPath(reference: String, folder: String): String? {
        if (!folder.startsWith("/") || reference.isEmpty() || reference.contains('\u0000') || folder.contains('\u0000')) return null
        if (reference.startsWith("~") || Regex("^[A-Za-z][A-Za-z0-9+.-]*:").containsMatchIn(reference)) return null
        val candidate = if (reference.startsWith("/")) reference else "$folder/$reference"
        val root = normalize(folder)
        val path = normalize(candidate)
        return if (path != root && path.startsWith(if (root == "/") "/" else "$root/")) path else null
    }

    fun normalize(path: String): String {
        val out = ArrayDeque<String>()
        for (part in path.split('/')) when (part) {
            "", "." -> {}
            ".." -> out.removeLastOrNull()
            else -> out.addLast(part)
        }
        return "/" + out.joinToString("/")
    }

    fun folderOf(path: String) = normalize(path).substringBeforeLast('/').ifEmpty { "/" }

    fun isMarkdown(path: String) = path.substringAfterLast('/').substringAfterLast('.', "").lowercase() in setOf("md", "markdown")

    /**
     * Переход по ссылке markdown-страницы с `markdownLinks` (`MarkdownPage.linkedDocument` в agterm): абсолютный путь
     * к `.md` строго внутри [root] (не `/` и без NUL/обратных слешей); null — ссылку не открываем.
     * Мак перепроверяет канонический путь с симлинками при чтении.
     */
    fun linkedDocument(requested: String, root: String): String? {
        if (!requested.startsWith("/") || !root.startsWith("/")) return null
        if (requested.contains('\u0000') || root.contains('\u0000') || requested.contains('\\')) return null
        val normRoot = normalize(root)
        if (normRoot == "/" || !isMarkdown(requested)) return null
        val path = lexicalPath(requested, normRoot) ?: return null
        return path.takeIf { isMarkdown(it) }
    }

    /**
     * Документ для WebView: markdown — текстом скрытого div (экранирован, в скрипт не попадает), картинки — JSON
     * `{uris, references}` в атрибуте. Политика: картинки только `data:`, стили встроенные, скрипты — только наши,
     * с [nonce] (встроенные обработчики из markdown не исполнятся, к тому же markdown-it собран с `html:false`).
     */
    fun html(markdown: String, images: Embedded, style: String, scripts: List<String>, nonce: String, theme: String, links: Boolean = false): String {
        val map = buildJsonObject {
            put("uris", buildJsonArray { images.uris.forEach { add(JsonPrimitive(it)) } })
            putJsonObject("references") { images.references.forEach { (ref, idx) -> put(ref, idx) } }
        }.toString()
        val js = scripts.joinToString("") { "<script nonce=\"$nonce\">$it</script>" }
        return "<!doctype html><html><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">" +
            "<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; img-src data:; style-src 'unsafe-inline'; script-src 'nonce-$nonce'\">" +
            "<style id=\"agterm-theme\">$theme</style><style>$style</style><style>html { background-color: var(--agterm-background); }</style></head><body>" +
            "<div id=\"agterm-markdown\" hidden data-images=\"${escaped(map)}\"${if (links) " data-links=\"local\"" else ""}>${escaped(markdown)}</div>" +
            "<main id=\"agterm-page\"></main>$js</body></html>"
    }

    fun html(markdown: String, images: List<Pair<String, String>>, style: String, scripts: List<String>, nonce: String, theme: String, links: Boolean = false): String {
        val uris = images.map { it.second }
        val refs = images.mapIndexed { i, (ref, _) -> ref to i }.toMap()
        return html(markdown, Embedded(uris, refs), style, scripts, nonce, theme, links)
    }

    fun escaped(text: String): String = buildString(text.length) {
        for (c in text) when (c) {
            '&' -> append("&amp;"); '<' -> append("&lt;"); '>' -> append("&gt;")
            '"' -> append("&quot;"); '\'' -> append("&#39;"); else -> append(c)
        }
    }

    private sealed interface Container {
        data object Quote : Container
        data class ListIndent(val width: Int) : Container
    }

    /**
     * Однопроходный курсор по строке CommonMark с табуляцией по стопам 4 колонок (CommonMark §2.2).
     * Продвигается только вперёд, никогда не пересканирует оставшийся хвост пробелов -> O(длины строки).
     */
    private class LineCursor(val body: String, var pos: Int, val end: Int) {
        var col: Int = 0
        var virtSpaces: Int = 0

        fun peekSpaces(limit: Int): Int {
            var got = virtSpaces
            var p = pos
            var c = col + virtSpaces
            while (got < limit && p < end) {
                when (body[p]) {
                    ' ' -> { got++; c++; p++ }
                    '\t' -> { val step = 4 - (c % 4); got += step; c += step; p++ }
                    else -> break
                }
            }
            return got
        }

        fun advanceColumns(columns: Int): Boolean {
            if (peekSpaces(columns) < columns) return false
            var need = columns
            if (virtSpaces > 0) {
                val take = minOf(virtSpaces, need)
                virtSpaces -= take
                col += take
                need -= take
            }
            while (need > 0 && pos < end) {
                when (body[pos]) {
                    ' ' -> { pos++; col++; need-- }
                    '\t' -> {
                        val step = 4 - (col % 4)
                        pos++
                        if (step <= need) {
                            col += step
                            need -= step
                        } else {
                            col += need
                            virtSpaces = step - need
                            need = 0
                        }
                    }
                    else -> return false
                }
            }
            return need == 0
        }

        fun skipUpToColumns(maxCols: Int): Int {
            var skipped = 0
            while (skipped < maxCols) {
                if (virtSpaces > 0) {
                    val take = minOf(virtSpaces, maxCols - skipped)
                    virtSpaces -= take; col += take; skipped += take
                } else if (pos < end && body[pos] == ' ') {
                    pos++; col++; skipped++
                } else if (pos < end && body[pos] == '\t') {
                    val step = 4 - (col % 4)
                    val take = minOf(step, maxCols - skipped)
                    pos++; col += take; skipped += take
                    virtSpaces = step - take
                } else break
            }
            return skipped
        }

        fun advanceRawChar() {
            virtSpaces = 0
            if (pos < end) {
                col += if (body[pos] == '\t') 4 - (col % 4) else 1
                pos++
            }
        }
    }

    private fun stripFencedCode(body: String): String {
        val out = StringBuilder(body.length)
        var fenceChar: Char? = null
        var fenceLen = 0
        var fenceContainers: List<Container> = emptyList()
        var fenceLastQuote = -1
        var activeLists: List<Container> = emptyList()
        var lineStart = 0
        while (lineStart <= body.length) {
            val nl = body.indexOf('\n', lineStart)
            var lineEnd = if (nl >= 0) nl else body.length
            if (lineEnd > lineStart && body[lineEnd - 1] == '\r') lineEnd--

            // Правая граница непробельного содержимого строки — O(1) проверка пустого хвоста для любых контейнеров
            var trimmedEnd = lineEnd
            while (trimmedEnd > lineStart && (body[trimmedEnd - 1] == ' ' || body[trimmedEnd - 1] == '\t')) trimmedEnd--
            val blankLine = trimmedEnd == lineStart

            // Предрасчёт тематического разделителя за один проход с конца строки (O(line), без пересканирования на каждом маркере)
            val tbChar = if (!blankLine) body[trimmedEnd - 1].takeIf { it == '-' || it == '*' || it == '_' } else null
            var tbStart = trimmedEnd
            var tbCount = 0
            if (tbChar != null) {
                var k = trimmedEnd
                while (k > lineStart) {
                    val c = body[k - 1]
                    if (c == tbChar) { tbCount++; k-- }
                    else if (c == ' ' || c == '\t') k--
                    else break
                }
                tbStart = k
            }

            // Если забор открыт, проверяем ТОЛЬКО те контейнеры, которые его открыли (лишние `>` — часть кода!)
            if (fenceChar != null) {
                val cursor = LineCursor(body, lineStart, lineEnd)
                if (matchContainers(cursor, trimmedEnd, fenceContainers, fenceLastQuote)) {
                    if (!blankLine && cursor.peekSpaces(4) <= 3) {
                        cursor.skipUpToColumns(3)
                        if (cursor.virtSpaces == 0 && cursor.pos < lineEnd && body[cursor.pos] == fenceChar) {
                            var run = 0
                            while (cursor.pos + run < lineEnd && body[cursor.pos + run] == fenceChar) run++
                            if (run >= fenceLen && cursor.pos + run >= trimmedEnd) {
                                fenceChar = null
                                fenceLen = 0
                                fenceContainers = emptyList()
                                fenceLastQuote = -1
                            }
                        }
                    }
                    if (nl >= 0) {
                        out.append('\n')
                        lineStart = nl + 1
                        continue
                    } else break
                } else {
                    fenceChar = null
                    fenceLen = 0
                    fenceContainers = emptyList()
                    fenceLastQuote = -1
                }
            }

            // Вне забора: однопроходный разбор чередующихся контейнеров (цитаты и списки) с поддержкой табов за O(line)
            val containers = mutableListOf<Container>()
            val cursor = LineCursor(body, lineStart, lineEnd)
            var activeIdx = 0
            if (!blankLine) {
                while (cursor.pos < trimmedEnd || cursor.virtSpaces > 0) {
                    if (activeIdx < activeLists.size) {
                        if (matchOneContainer(cursor, trimmedEnd, activeLists[activeIdx])) {
                            containers += activeLists[activeIdx]
                            activeIdx++
                            continue
                        } else {
                            activeIdx = activeLists.size
                        }
                    }
                    // Новая цитата `>` с ≤3 колонками отступа
                    val sp = cursor.peekSpaces(4)
                    if (sp <= 3) {
                        val savedPos = cursor.pos; val savedCol = cursor.col; val savedVirt = cursor.virtSpaces
                        cursor.skipUpToColumns(sp)
                        if (cursor.virtSpaces == 0 && cursor.pos < lineEnd && body[cursor.pos] == '>') {
                            cursor.advanceRawChar()
                            cursor.skipUpToColumns(1) // необязательная 1 колонка после `>`
                            containers += Container.Quote
                            continue
                        }
                        cursor.pos = savedPos; cursor.col = savedCol; cursor.virtSpaces = savedVirt
                    }
                    // Тематический разделитель (`- - -`, `---`, `* * *`, `_ _ _`) приоритетнее маркера списка (CommonMark §4.1), O(1)
                    if (tbChar != null && tbCount >= 3 && cursor.pos >= tbStart && cursor.peekSpaces(4) <= 3) break
                    // Новый маркер списка (`- `, `* `, `+ `, `1. `, `1) `)
                    val listWidth = consumeListMarker(cursor)
                    if (listWidth != null) {
                        containers += Container.ListIndent(listWidth)
                        continue
                    }
                    break
                }
                activeLists = if (containers.any { it is Container.ListIndent }) containers.toList() else emptyList()
            }

            if (!blankLine && cursor.peekSpaces(4) <= 3) {
                cursor.skipUpToColumns(3)
                val opener = if (cursor.virtSpaces == 0 && cursor.pos < lineEnd) body[cursor.pos] else null
                if (opener == '`' || opener == '~') {
                    var run = 0
                    while (cursor.pos + run < lineEnd && body[cursor.pos + run] == opener) run++
                    if (run >= 3 && (opener == '~' || !hasChar(body, cursor.pos + run, lineEnd, '`'))) {
                        fenceChar = opener
                        fenceLen = run
                        fenceContainers = containers
                        fenceLastQuote = containers.indexOfLast { it is Container.Quote }
                    } else {
                        out.append(body, lineStart, lineEnd)
                    }
                } else {
                    out.append(body, lineStart, lineEnd)
                }
            } else {
                out.append(body, lineStart, lineEnd)
            }

            if (nl >= 0) {
                out.append('\n')
                lineStart = nl + 1
            } else break
        }
        return out.toString()
    }

    /**
     * Проверяет точный стек контейнеров, открывших забор.
     * Как только курсор доходит до пустого хвоста (`cursor.pos >= trimmedEnd`), остаток проверяется за O(1):
     * он совпадает тогда и только тогда, когда впереди нет `Container.Quote` (`i > lastQuote`).
     */
    private fun matchContainers(cursor: LineCursor, trimmedEnd: Int, containers: List<Container>, lastQuote: Int): Boolean {
        for (i in containers.indices) {
            if (cursor.pos >= trimmedEnd) return i > lastQuote
            if (!matchOneContainer(cursor, trimmedEnd, containers[i])) return false
        }
        return true
    }

    private fun matchOneContainer(cursor: LineCursor, trimmedEnd: Int, c: Container): Boolean = when (c) {
        Container.Quote -> {
            val sp = cursor.peekSpaces(4)
            if (sp > 3) false
            else {
                val savedPos = cursor.pos; val savedCol = cursor.col; val savedVirt = cursor.virtSpaces
                cursor.skipUpToColumns(sp)
                if (cursor.virtSpaces == 0 && cursor.pos < cursor.end && cursor.body[cursor.pos] == '>') {
                    cursor.advanceRawChar()
                    cursor.skipUpToColumns(1)
                    true
                } else {
                    cursor.pos = savedPos; cursor.col = savedCol; cursor.virtSpaces = savedVirt
                    false
                }
            }
        }
        is Container.ListIndent -> {
            if (cursor.pos >= trimmedEnd) {
                cursor.pos = cursor.end; cursor.virtSpaces = 0
                true
            } else {
                cursor.advanceColumns(c.width)
            }
        }
    }

    /** Пробует прочитать маркер списка CommonMark с ≤3 колонками отступа; возвращает ширину отступа в колонках или null. */
    private fun consumeListMarker(cursor: LineCursor): Int? {
        val sp = cursor.peekSpaces(4)
        if (sp > 3) return null
        val savedPos = cursor.pos; val savedCol = cursor.col; val savedVirt = cursor.virtSpaces
        cursor.skipUpToColumns(sp)
        if (cursor.virtSpaces != 0 || cursor.pos >= cursor.end) {
            cursor.pos = savedPos; cursor.col = savedCol; cursor.virtSpaces = savedVirt
            return null
        }
        val body = cursor.body
        val c = body[cursor.pos]
        if (c == '-' || c == '*' || c == '+') {
            cursor.advanceRawChar()
        } else if (c.isDigit()) {
            var digits = 0
            while (cursor.pos < cursor.end && body[cursor.pos].isDigit() && digits < 9) {
                cursor.advanceRawChar(); digits++
            }
            if (digits == 0 || cursor.pos >= cursor.end || (body[cursor.pos] != '.' && body[cursor.pos] != ')')) {
                cursor.pos = savedPos; cursor.col = savedCol; cursor.virtSpaces = savedVirt
                return null
            }
            cursor.advanceRawChar()
        } else {
            cursor.pos = savedPos; cursor.col = savedCol; cursor.virtSpaces = savedVirt
            return null
        }
        if (cursor.pos == cursor.end) return cursor.col - savedCol + 1
        val after = cursor.peekSpaces(5)
        if (after == 0) {
            cursor.pos = savedPos; cursor.col = savedCol; cursor.virtSpaces = savedVirt
            return null
        }
        // CommonMark §5.2: 1..4 колонки пробелов/табов — отступ элемента; ≥5 колонок (или пустая строка) — 1 колонка
        val take = if (after in 1..4) after else 1
        cursor.advanceColumns(take)
        return cursor.col - savedCol
    }

    private fun hasChar(s: String, from: Int, end: Int, target: Char): Boolean {
        var i = from
        while (i < end) {
            if (s[i] == target) return true
            i++
        }
        return false
    }

    /**
     * Удаляет inline-код в обратных кавычках строго за O(N) на каждый блок (абзац/заголовок/элемент):
     * обратные кавычки не спариваются через границы блоков CommonMark (пустая строка, ATX-заголовок,
     * тематический разделитель, вход в более глубокую цитату, маркер списка), но продолжаются через
     * обычные и ленивые продолжения цитат (`> ...` -> `...` и `- > ...` -> `  > ...`).
     */
    private fun stripInlineCode(text: String): String {
        val out = StringBuilder(text.length)
        var pStart = 0
        while (pStart < text.length) {
            var pEnd = pStart
            var openListIndent = 0
            var openQuoteDepth = 0
            var firstLine = true
            while (pEnd < text.length) {
                val nl = text.indexOf('\n', pEnd)
                val curEnd = if (nl >= 0) (if (nl > pEnd && text[nl - 1] == '\r') nl - 1 else nl) else text.length
                if (firstLine) {
                    val info = parseInlineLineContainers(text, pEnd, curEnd, 0, allowListMarkers = true)
                    openListIndent = info.listIndent
                    openQuoteDepth = info.quoteDepth
                    firstLine = false
                    if (isAtxHeading(text, info.contentStart, curEnd)) {
                        pEnd = if (nl >= 0) nl + 1 else text.length
                        break
                    }
                }
                if (nl < 0) { pEnd = text.length; break }
                val nextStart = nl + 1
                if (nextStart >= text.length) { pEnd = text.length; break }
                val nextNl = text.indexOf('\n', nextStart)
                var nextEnd = if (nextNl >= 0) nextNl else text.length
                if (nextEnd > nextStart && text[nextEnd - 1] == '\r') nextEnd--
                val next = parseInlineLineContainers(text, nextStart, nextEnd, openListIndent, allowListMarkers = false)
                // Вход в более глубокую цитату (`next.quoteDepth > openQuoteDepth`) начинает новый блок;
                // та же глубина или ленивое продолжение (`next.quoteDepth <= openQuoteDepth`) остаётся в том же
                // абзаце, причём глубина открытого контейнера не уменьшается на ленивой строке (CommonMark §5.1).
                if (next.quoteDepth > openQuoteDepth || startsNewInlineBlock(text, next.contentStart, nextEnd)) {
                    pEnd = nextStart
                    break
                }
                pEnd = nextStart
            }
            stripInlineCodeParagraph(text, pStart, pEnd, out)
            pStart = pEnd
        }
        return out.toString()
    }

    private data class InlineLineInfo(val quoteDepth: Int, val listIndent: Int, val contentStart: Int)

    /** Снимает префиксы цитат и (на первой строке или по отступу) списков, чтобы корректно распознать `- >` и `  >`. */
    private fun parseInlineLineContainers(
        text: String,
        lineStart: Int,
        lineEnd: Int,
        activeListIndent: Int,
        allowListMarkers: Boolean,
    ): InlineLineInfo {
        val cursor = LineCursor(text, lineStart, lineEnd)
        var quoteDepth = 0
        var listIndent = 0
        var consumedContinuation = false
        while (cursor.pos < lineEnd) {
            if (!consumedContinuation && activeListIndent > 0 && cursor.advanceColumns(activeListIndent)) {
                listIndent = activeListIndent
                consumedContinuation = true
                continue
            }
            val sp = cursor.peekSpaces(4)
            if (sp <= 3) {
                val savedPos = cursor.pos; val savedCol = cursor.col; val savedVirt = cursor.virtSpaces
                cursor.skipUpToColumns(sp)
                if (cursor.virtSpaces == 0 && cursor.pos < lineEnd && text[cursor.pos] == '>') {
                    cursor.advanceRawChar()
                    cursor.skipUpToColumns(1)
                    quoteDepth++
                    continue
                }
                cursor.pos = savedPos; cursor.col = savedCol; cursor.virtSpaces = savedVirt
            }
            if (allowListMarkers) {
                val width = consumeListMarker(cursor)
                if (width != null) {
                    listIndent += width
                    continue
                }
            }
            break
        }
        return InlineLineInfo(quoteDepth, listIndent, cursor.pos)
    }

    private fun isAtxHeading(text: String, lineStart: Int, lineEnd: Int): Boolean {
        var i = lineStart
        var spaces = 0
        while (i < lineEnd && (text[i] == ' ' || text[i] == '\t')) {
            if (text[i] == ' ') spaces++ else spaces += 4 - (spaces % 4)
            i++
        }
        if (spaces > 3 || i >= lineEnd || text[i] != '#') return false
        var hashes = 0
        while (i + hashes < lineEnd && text[i + hashes] == '#' && hashes <= 6) hashes++
        return hashes in 1..6 && (i + hashes == lineEnd || text[i + hashes] == ' ' || text[i + hashes] == '\t')
    }

    /** Граница блока CommonMark внутри текущей глубины цитаты, прерывающая абзац (inline-код не переходит через неё). */
    private fun startsNewInlineBlock(text: String, lineStart: Int, lineEnd: Int): Boolean {
        var i = lineStart
        var spaces = 0
        while (i < lineEnd && (text[i] == ' ' || text[i] == '\t')) {
            if (text[i] == ' ') spaces++ else spaces += 4 - (spaces % 4)
            i++
        }
        if (i == lineEnd) return true // пустая строка
        if (spaces > 3) return false
        val c = text[i]
        if (isAtxHeading(text, lineStart, lineEnd)) return true
        // Тематический разделитель или setext-подчёркивание (`---`, `===`, `* * *`, `_ _ _`)
        if (c == '=' || c == '-' || c == '*' || c == '_') {
            var tEnd = lineEnd
            while (tEnd > i && (text[tEnd - 1] == ' ' || text[tEnd - 1] == '\t')) tEnd--
            var k = i
            var count = 0
            var onlySameOrSpace = true
            while (k < tEnd) {
                val ch = text[k]
                if (ch == c) count++
                else if (c == '=' || (ch != ' ' && ch != '\t')) { onlySameOrSpace = false; break }
                k++
            }
            if (onlySameOrSpace && ((c == '=' && count >= 1) || (c != '=' && count >= 3))) return true
        }
        // Маркер списка (`- `, `* `, `+ `, `1. `, `1) `)
        if ((c == '-' || c == '*' || c == '+') && (i + 1 == lineEnd || text[i + 1] == ' ' || text[i + 1] == '\t')) return true
        if (c == '1' && i + 1 < lineEnd && (text[i + 1] == '.' || text[i + 1] == ')') &&
            (i + 2 == lineEnd || text[i + 2] == ' ' || text[i + 2] == '\t')
        ) return true
        return false
    }

    private fun stripInlineCodeParagraph(text: String, start: Int, end: Int, out: StringBuilder) {
        // Проход 1: индексируем позиции всех максимальных серий обратных кавычек по длине — O(P)
        val runsByLen = HashMap<Int, ArrayList<Int>>()
        var scan = start
        while (scan < end) {
            if (text[scan] == '`') {
                val runStart = scan
                while (scan < end && text[scan] == '`') scan++
                runsByLen.getOrPut(scan - runStart) { ArrayList() }.add(runStart)
            } else {
                scan++
            }
        }
        if (runsByLen.isEmpty()) {
            out.append(text, start, end)
            return
        }
        // Проход 2: монотонные курсоры по runsByLen — O(P) амортизированно даже при всех уникальных длинах серий
        val cursors = HashMap<Int, Int>(runsByLen.size)
        var i = start
        while (i < end) {
            val c = text[i]
            if (c == '\\' && i + 1 < end) {
                out.append(c).append(text[i + 1])
                i += 2
                continue
            }
            if (c == '`') {
                var n = 0
                while (i + n < end && text[i + n] == '`') n++
                val list = runsByLen[n]
                if (list != null) {
                    var idx = cursors[n] ?: 0
                    while (idx < list.size && list[idx] < i + n) idx++
                    cursors[n] = idx
                    if (idx < list.size) {
                        val close = list[idx]
                        cursors[n] = idx + 1
                        out.append(' ')
                        i = close + n
                        continue
                    }
                }
                repeat(n) { out.append('`') }
                i += n
                continue
            }
            out.append(c)
            i++
        }
    }

    private fun referenceDefinitions(body: String): Map<String, String> {
        val defs = mutableMapOf<String, String>()
        val rx = Regex("""^[ ]{0,3}\[([^\]]+)\]:[ \t]*(?:\n[ \t]*)?(?:<([^>\n]+)>|([^\s]+))""", RegexOption.MULTILINE)
        for (m in rx.findAll(body)) {
            val label = normalizeLabel(m.groupValues[1])
            val dest = m.groupValues[2].ifEmpty { m.groupValues[3] }
            defs.putIfAbsent(label, dest)
        }
        return defs
    }

    private fun normalizeLabel(label: String): String =
        label.trim().replace(Regex("\\s+"), " ").lowercase()

    private fun isEscaped(text: String, pos: Int): Boolean {
        var backslashes = 0
        var i = pos - 1
        while (i >= 0 && text[i] == '\\') { backslashes++; i-- }
        return (backslashes and 1) == 1
    }
}

/**
 * Сборщик встроенных картинок одной markdown-страницы (`agterm/Views/MarkdownProbe.swift` `MarkdownEmbedding`):
 * каждый уникальный нормализованный путь проверяется не больше одного раза (ошибки тоже засчитываются в лимит 256),
 * общий бюджет 32 MiB байтов и 100M пикселей, а алиасы одной картинки делят один data-URI.
 */
class MarkdownEmbedding(
    private val maxImages: Int = MarkdownPage.MAX_IMAGES,
    private val maxBytes: Int = MarkdownPage.MAX_IMAGE_BYTES,
    private val maxPixels: Long = MarkdownPage.MAX_IMAGE_PIXELS,
) {
    private val uris = mutableListOf<String>()
    private val references = linkedMapOf<String, Int>()
    private val probed = mutableMapOf<String, Int?>()
    var totalBytes: Long = 0L
        private set
    var totalPixels: Long = 0L
        private set
    val probeCount: Int get() = probed.size

    /**
     * Остаток байтового бюджета для чтения [image], либо null, если путь уже проверяли (алиас сразу привязывается
     * к найденному индексу без повторного запроса) или исчерпан любой из лимитов (число проверок, байты, пиксели).
     */
    fun room(image: MarkdownPage.Image): Int? {
        if (probed.containsKey(image.path)) {
            probed[image.path]?.let { references[image.reference] = it }
            return null
        }
        if (probed.size >= maxImages || totalBytes >= maxBytes.toLong() || totalPixels >= maxPixels) return null
        return (maxBytes.toLong() - totalBytes).toInt()
    }

    /**
     * Записывает результат проверки [image]: неудачный запрос, неверный формат или перерасход пикселей/байтов
     * фиксируются как `null` (засчитывается в лимит [maxImages], повторные алиасы пропускаются).
     */
    fun add(image: MarkdownPage.Image, result: ImagePage.ProbeResult?, data: ByteArray?) {
        val ok = result as? ImagePage.ProbeResult.Ok
        if (ok == null || data == null) {
            probed[image.path] = null
            return
        }
        if (data.size.toLong() > maxBytes.toLong() - totalBytes) {
            probed[image.path] = null
            return
        }
        if (!ImagePage.allowsPixels(ok.width, ok.height) || ok.pixels > maxPixels - totalPixels) {
            probed[image.path] = null
            return
        }
        totalBytes += data.size.toLong()
        totalPixels += ok.pixels
        val index = uris.size
        uris += "data:${ok.mimeType};base64," + Base64.getEncoder().encodeToString(data)
        probed[image.path] = index
        references[image.reference] = index
    }

    fun embedded(): MarkdownPage.Embedded = MarkdownPage.Embedded(uris.toList(), references.toMap())
}

/**
 * Тема страницы (04 §5.1): `<style id="agterm-theme">` с цветами телефона. color-scheme и color — только у
 * «оформленных» страниц (markdown и HTML-файл), у ссылок только переменные.
 */
object PageTheme {
    fun css(background: String, foreground: String, dark: Boolean, palette: List<String>, styled: Boolean): String {
        val vars = buildString {
            append("--agterm-background: $background; --agterm-foreground: $foreground;")
            palette.forEachIndexed { i, c -> append(" --agterm-color-$i: $c;") }
        }
        val scheme = if (styled) "color-scheme: ${if (dark) "dark" else "light"}; color: $foreground; background-color: $background; " else ""
        return ":where(html) { $scheme$vars }"
    }

    /** Палитра как у iPhone (`PhonePageTheme`): чёрный, red, green, yellow, blue, purple, cyan, gray, gray, те же 6, белый. */
    fun palette(dark: Boolean): List<String> {
        val six = if (dark) listOf("#ff453a", "#32d74b", "#ffd60a", "#0a84ff", "#bf5af2", "#64d2ff")
                  else listOf("#ff3b30", "#34c759", "#ffcc00", "#007aff", "#af52de", "#32ade6")
        val gray = if (dark) "#98989d" else "#8e8e93"
        return listOf("#000000") + six + listOf(gray, gray) + six + listOf("#ffffff")
    }
}
