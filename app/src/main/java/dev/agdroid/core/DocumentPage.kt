package dev.agdroid.core

/**
 * HTML-документ из вывода терминала (`agtermCore/Sources/agtermCore/DocumentPage.swift`): без скриптов, моста,
 * сети и доступа к файлам. CSP вставляется строго после ведущего `<!doctype ...>` (чтобы сохранить standards mode)
 * и до любого авторского содержимого, независимо от наличия и расположения `<head>`.
 */
object DocumentPage {
    const val MAX_BYTES = 4 shl 20
    const val CSP = "default-src 'none'; img-src data:; style-src 'unsafe-inline'; font-src data:; media-src data:"
    const val POLICY = "<meta http-equiv=\"Content-Security-Policy\" content=\"$CSP\">"

    /** Проверяет размер (≤ 4 MiB), валидный UTF-8 и отсутствие NUL; вставляет [POLICY] после ведущего doctype. */
    fun page(data: ByteArray): String? {
        if (data.size > MAX_BYTES) return null
        val text = TextPage.validate(data) ?: return null
        return withPolicy(text)
    }

    /**
     * Вставляет [POLICY] сразу после ведущего `<!doctype ...>`, если перед ним только опциональный BOM и
     * ASCII-пробелы HTML (`\t`, `\n`, `\u000C`, `\r`, `' '`), иначе в самое начало документа.
     */
    fun withPolicy(html: String): String = insertAfterDoctype(html, POLICY)

    /** Собирает HTML документа для WebView: CSP, viewport и тема строго после ведущего doctype и до авторского HTML. */
    fun render(data: ByteArray, themeCss: String): String? {
        if (data.size > MAX_BYTES) return null
        val text = TextPage.validate(data) ?: return null
        return render(text, themeCss)
    }

    fun render(html: String, themeCss: String): String {
        val viewport = if (VIEWPORT.containsMatchIn(html)) ""
        else "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">"
        val prelude = "$POLICY$viewport<style id=\"agterm-theme\">$themeCss</style>"
        return insertAfterDoctype(html, prelude)
    }

    private fun insertAfterDoctype(html: String, insertion: String): String {
        var i = 0
        if (html.isNotEmpty() && html[0] == '\uFEFF') i = 1
        // HTML5 initial mode пропускает ASCII-пробелы и HTML-комментарии перед <!doctype ...>
        while (i < html.length) {
            while (i < html.length && isHtmlAsciiWhitespace(html[i])) i++
            if (html.startsWith("<!--", i)) {
                i = htmlCommentEnd(html, i) ?: return insertion + html
            } else break
        }
        if (html.regionMatches(i, "<!doctype", 0, 9, ignoreCase = true)) {
            val end = html.indexOf('>', i + 9)
            if (end >= 0) {
                return html.substring(0, end + 1) + insertion + html.substring(end + 1)
            }
        }
        return insertion + html
    }

    /** Конец HTML-комментария по WHATWG HTML5 (`<!-->`, `<!--->`, `-->`, `--!>`), либо null если не закрыт. */
    private fun htmlCommentEnd(html: String, start: Int): Int? {
        if (html.startsWith("<!-->", start)) return start + 5
        if (html.startsWith("<!--->", start)) return start + 6
        var j = start + 4
        while (j + 2 < html.length) {
            if (html[j] == '-' && html[j + 1] == '-') {
                if (html[j + 2] == '>') return j + 3
                if (html[j + 2] == '!' && j + 3 < html.length && html[j + 3] == '>') return j + 4
            }
            j++
        }
        return null
    }

    private fun isHtmlAsciiWhitespace(c: Char): Boolean =
        c == '\t' || c == '\n' || c == '\u000C' || c == '\r' || c == ' '

    private val VIEWPORT = Regex("<meta[^>]+name\\s*=\\s*[\"']?viewport", RegexOption.IGNORE_CASE)
}
