package dev.agdroid.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive

/**
 * Тема страницы (04 §5.1, iOS `ios/App/Pages/PhoneWeb.swift` `TerminalScreen.pageTheme`,
 * `ios/App/Pages/PhonePageTheme.swift` `HtmlOverlayTheme.phone`, `agtermCore/HtmlOverlay.swift`
 * `HtmlOverlayTheme`, `agtermCore/ThemeBrightness.swift`).
 *
 * `<style id="agterm-theme">` задаёт переменные `--agterm-background`, `--agterm-foreground` и 16 цветов
 * `--agterm-color-0`..`15`. `color-scheme`, `color` и `background-color` ставятся только «оформленным» страницам
 * (markdown, text, document, file); у ссылок и картинок — только переменные.
 */
object PageTheme {
    private const val LIGHT_FOREGROUND = "#1c1c1e"
    private const val DARK_FOREGROUND = "#f2f2f7"
    private const val LIGHT_BACKGROUND = "#f2f2f7"
    private const val DARK_BACKGROUND = "#1c1c1e"

    data class Resolved(
        val background: String,
        val foreground: String,
        val dark: Boolean,
        val palette: List<String>,
    ) {
        fun css(styled: Boolean): String = PageTheme.css(background, foreground, dark, palette, styled)
    }

    /** Валидный `#rrggbb` (как `UIColor(agtermHex:)` в `PhoneWeb.swift`), приведённый к нижнему регистру; иначе null. */
    fun validHex(value: String?): String? {
        if (value == null || value.length != 7 || value[0] != '#') return null
        for (i in 1..6) {
            val c = value[i]
            if (c !in '0'..'9' && c !in 'a'..'f' && c !in 'A'..'F') return null
        }
        return value.lowercase()
    }

    /** Тёмный ли `#rrggbb` по яркости Rec. 601 (agtermCore `ThemeBrightness.isDark`). */
    fun isDarkHex(hex: String): Boolean {
        val v = validHex(hex) ?: return true
        val r = v.substring(1, 3).toInt(16) / 255.0
        val g = v.substring(3, 5).toInt(16) / 255.0
        val b = v.substring(5, 7).toInt(16) / 255.0
        return 0.299 * r + 0.587 * g + 0.114 * b < 0.5
    }

    /** Нужны ли `color-scheme` и цвета текста/фона поверх переменных (agterm `HtmlOverlayPage.styled`). */
    fun styled(source: PageSource): Boolean =
        source is PageSource.File || source is PageSource.Markdown || source is PageSource.Text || source is PageSource.Document

    /**
     * Итоговая тема страницы:
     * - без [hostLook] (отдельная page-строка, панель окна или мак не делится темой): цвета телефона; валидный
     *   [pageBackground] подменяет фон и подбирает читаемую светлую/тёмную пару и палитру (`PhonePageTheme.swift`).
     * - с [hostLook] (страница поверх терминала): фон, текст и 16-цветная палитра мака; валидный [pageBackground]
     *   подменяет фон и пересчитывает яркость (`PhoneWeb.swift:150-166`). Невалидные значения отбрасываются.
     */
    fun resolve(
        phoneBackground: String,
        phoneForeground: String,
        phoneDark: Boolean,
        hostLook: HostLook? = null,
        pageBackground: String? = null,
    ): Resolved {
        val safePhoneBg = validHex(phoneBackground) ?: if (phoneDark) DARK_BACKGROUND else LIGHT_BACKGROUND
        val safePhoneFg = validHex(phoneForeground) ?: if (phoneDark) DARK_FOREGROUND else LIGHT_FOREGROUND
        val validPageBg = validHex(pageBackground)
        val host = hostLook?.takeIf { it != HostLook.EMPTY }
        if (host == null) {
            if (validPageBg != null) {
                val dark = isDarkHex(validPageBg)
                val fg = if (dark == phoneDark) safePhoneFg else if (dark) DARK_FOREGROUND else LIGHT_FOREGROUND
                return Resolved(validPageBg, fg, dark, palette(dark))
            }
            return Resolved(safePhoneBg, safePhoneFg, phoneDark, palette(phoneDark))
        }
        val termBg = validHex(host.background) ?: safePhoneBg
        val termDark = isDarkHex(termBg)
        val termFg = validHex(host.foreground)
            ?: if (termDark == phoneDark) safePhoneFg else if (termDark) DARK_FOREGROUND else LIGHT_FOREGROUND
        val basePalette = palette(termDark)
        val resolvedPalette = List(16) { i -> validHex(host.palette.getOrNull(i)) ?: basePalette[i] }
        val shownBg = validPageBg ?: termBg
        return Resolved(shownBg, termFg, isDarkHex(shownBg), resolvedPalette)
    }

    fun css(background: String, foreground: String, dark: Boolean, palette: List<String>, styled: Boolean): String {
        val bg = validHex(background) ?: if (dark) "#1e1e1e" else "#ffffff"
        val fg = validHex(foreground) ?: if (dark) "#d4d4d4" else "#1e1e1e"
        val vars = buildString {
            append("--agterm-background: $bg; --agterm-foreground: $fg;")
            palette.take(16).forEachIndexed { i, c -> validHex(c)?.let { append(" --agterm-color-$i: $it;") } }
        }
        val scheme = if (styled) "color-scheme: ${if (dark) "dark" else "light"}; color: $fg; background-color: $bg; " else ""
        return ":where(html) { $scheme$vars }"
    }

    /** Палитра как у iPhone (`PhonePageTheme`): чёрный, red, green, yellow, blue, purple, cyan, gray, gray, те же 6, белый. */
    fun palette(dark: Boolean): List<String> {
        val six = if (dark) listOf("#ff453a", "#32d74b", "#ffd60a", "#0a84ff", "#bf5af2", "#64d2ff")
        else listOf("#ff3b30", "#34c759", "#ffcc00", "#007aff", "#af52de", "#32ade6")
        val gray = if (dark) "#98989d" else "#8e8e93"
        return listOf("#000000") + six + listOf(gray, gray) + six + listOf("#ffffff")
    }

    /**
     * Обновляет `<style id="agterm-theme">` на уже загруженной странице без перезагрузки (сохраняются форма,
     * прокрутка, история и открытый документ).
     */
    fun updateScript(css: String): String {
        val encoded = Json.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(css))
        return "(()=>{const r=document.documentElement;if(!r)return;let s=r.querySelector('style#agterm-theme');" +
            "if(!s){s=document.createElement('style');s.id='agterm-theme';r.prepend(s)}s.textContent=$encoded})();"
    }

    /** Скрипт старта документа для URL-страниц (`addDocumentStartJavaScript`): только главный фрейм. */
    fun documentStartScript(css: String): String {
        val encoded = Json.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(css))
        return "(()=>{try{if(window!==window.top)return}catch(_){return}" +
            "const a=()=>{const r=document.documentElement;if(!r)return false;let s=r.querySelector('style#agterm-theme');" +
            "if(!s){s=document.createElement('style');s.id='agterm-theme';r.prepend(s)}s.textContent=$encoded;return true};" +
            "if(!a())document.addEventListener('DOMContentLoaded',a,{once:true})})();"
    }
}
