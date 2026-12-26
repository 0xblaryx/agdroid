package dev.agdroid.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PageThemeTest {
    private val catppuccinPalette = listOf(
        "#45475a", "#f38ba8", "#a6e3a1", "#f9e2af",
        "#89b4fa", "#f5c2e7", "#94e2d5", "#bac2de",
        "#585b70", "#f38ba8", "#a6e3a1", "#f9e2af",
        "#89b4fa", "#f5c2e7", "#94e2d5", "#a6adc8",
    )

    private val lightHostPalette = listOf(
        "#111111", "#cf222e", "#116329", "#4d2d00",
        "#0969da", "#8250df", "#1b7c83", "#57606a",
        "#6e7781", "#a40e26", "#1a7f37", "#633c01",
        "#218bff", "#a475f9", "#3192aa", "#8c959f",
    )

    @Test fun hostLookPropagatesForegroundBackgroundFullPaletteAndDarkness() {
        val look = HostLook(
            foreground = "#CDD6F4",
            background = "#1E1E2E",
            cursor = "#f5e0dc",
            palette = catppuccinPalette,
        )
        // Light phone theme + dark terminal host look: host look wins cleanly
        val resolved = PageTheme.resolve(
            phoneBackground = "#f2f2f7",
            phoneForeground = "#1c1c1e",
            phoneDark = false,
            hostLook = look,
            pageBackground = null,
        )
        assertEquals("#1e1e2e", resolved.background)
        assertEquals("#cdd6f4", resolved.foreground)
        assertTrue(resolved.dark)
        assertEquals(catppuccinPalette, resolved.palette)

        val css = resolved.css(styled = true)
        assertTrue(css.startsWith(":where(html) { color-scheme: dark; color: #cdd6f4; background-color: #1e1e2e; --agterm-background: #1e1e2e; --agterm-foreground: #cdd6f4;"))
        catppuccinPalette.forEachIndexed { i, color ->
            assertTrue("missing slot $i", css.contains("--agterm-color-$i: $color;"))
        }

        val urlCss = resolved.css(styled = false)
        assertFalse(urlCss.contains("color-scheme"))
        assertFalse(urlCss.contains("background-color"))
        assertTrue(urlCss.contains("--agterm-background: #1e1e2e;"))
        assertTrue(urlCss.contains("--agterm-color-15: #a6adc8;"))
    }

    @Test fun darkPhoneWithLightHostLookUsesLightColorSchemeAndHostPalette() {
        val look = HostLook(
            foreground = "#24292f",
            background = "#fafafa",
            palette = lightHostPalette,
        )
        val resolved = PageTheme.resolve(
            phoneBackground = "#1c1c1e",
            phoneForeground = "#f2f2f7",
            phoneDark = true,
            hostLook = look,
        )
        assertEquals("#fafafa", resolved.background)
        assertEquals("#24292f", resolved.foreground)
        assertFalse(resolved.dark)
        assertEquals(lightHostPalette, resolved.palette)
        assertTrue(resolved.css(styled = true).contains("color-scheme: light;"))
    }

    @Test fun validPageBackgroundOverrideReplacesBackgroundAndRecalculatesDarkness() {
        val look = HostLook(
            foreground = "#cdd6f4",
            background = "#1e1e2e",
            palette = catppuccinPalette,
        )
        // Dark host look + explicit light page background (PhoneWeb.swift:159-165)
        val withHost = PageTheme.resolve(
            phoneBackground = "#1c1c1e",
            phoneForeground = "#f2f2f7",
            phoneDark = true,
            hostLook = look,
            pageBackground = "#FDF6E3",
        )
        assertEquals("#fdf6e3", withHost.background)
        assertEquals("#cdd6f4", withHost.foreground)
        assertFalse(withHost.dark)
        assertEquals(catppuccinPalette, withHost.palette)

        // Standalone / no host look + explicit light page background on dark phone (PhonePageTheme.swift:48-60)
        val standalone = PageTheme.resolve(
            phoneBackground = "#1c1c1e",
            phoneForeground = "#f2f2f7",
            phoneDark = true,
            hostLook = null,
            pageBackground = "#fdf6e3",
        )
        assertEquals("#fdf6e3", standalone.background)
        assertEquals("#1c1c1e", standalone.foreground)
        assertFalse(standalone.dark)
        assertEquals(PageTheme.palette(dark = false), standalone.palette)
    }

    @Test fun invalidBackgroundOverridesAndMalformedHostLookValuesAreRejected() {
        val badLook = HostLook(
            foreground = "red; } body { display: none",
            background = "#123",
            palette = listOf("#112233", "not-a-color", "#445566; evil"),
        )
        val resolved = PageTheme.resolve(
            phoneBackground = "#1c1c1e",
            phoneForeground = "#f2f2f7",
            phoneDark = true,
            hostLook = badLook,
            pageBackground = "url(javascript:alert(1))",
        )
        assertEquals("#1c1c1e", resolved.background)
        assertEquals("#f2f2f7", resolved.foreground)
        assertTrue(resolved.dark)
        assertEquals(16, resolved.palette.size)
        assertEquals("#112233", resolved.palette[0])
        assertEquals(PageTheme.palette(dark = true)[1], resolved.palette[1])
        assertEquals(PageTheme.palette(dark = true)[2], resolved.palette[2])
        assertFalse(resolved.css(styled = true).contains("display"))
        assertFalse(resolved.css(styled = true).contains("evil"))
        assertFalse(resolved.css(styled = true).contains("javascript"))
    }

    @Test fun standaloneAndEmptyHostLookFallBackToPhoneColors() {
        val noHost = PageTheme.resolve("#f2f2f7", "#1c1c1e", phoneDark = false, hostLook = null)
        val emptyHost = PageTheme.resolve("#f2f2f7", "#1c1c1e", phoneDark = false, hostLook = HostLook.EMPTY)
        assertEquals(noHost, emptyHost)
        assertEquals("#f2f2f7", noHost.background)
        assertEquals("#1c1c1e", noHost.foreground)
        assertFalse(noHost.dark)
        assertEquals(PageTheme.palette(dark = false), noHost.palette)
    }

    @Test fun directCssCallRejectsInjectionStrings() {
        val css = PageTheme.css(
            background = "#000000; } body { color: red",
            foreground = "expression(alert(1))",
            dark = true,
            palette = listOf("#00ff00", "bad;color:red"),
            styled = true,
        )
        assertTrue(css.contains("--agterm-background: #1e1e1e;"))
        assertTrue(css.contains("--agterm-foreground: #d4d4d4;"))
        assertTrue(css.contains("--agterm-color-0: #00ff00;"))
        assertFalse(css.contains("--agterm-color-1:"))
        assertFalse(css.contains("expression"))
        assertFalse(css.contains("display"))
    }

    @Test fun hexValidationAndRec601Brightness() {
        assertEquals("#0a1b2c", PageTheme.validHex("#0A1b2C"))
        assertNull(PageTheme.validHex("#fff"))
        assertNull(PageTheme.validHex("000000"))
        assertNull(PageTheme.validHex("#12345g"))
        assertNull(PageTheme.validHex(null))
        assertTrue(PageTheme.isDarkHex("#1e1e2e"))
        assertTrue(PageTheme.isDarkHex("#000000"))
        assertFalse(PageTheme.isDarkHex("#ffffff"))
        assertFalse(PageTheme.isDarkHex("#fdf6e3"))
    }

    @Test fun styledMappingAndScriptsPreserveSecurityInvariants() {
        assertTrue(PageTheme.styled(PageSource.File("/a.html", null)))
        assertTrue(PageTheme.styled(PageSource.Markdown("/a.md")))
        assertTrue(PageTheme.styled(PageSource.Text("/a.txt", null)))
        assertTrue(PageTheme.styled(PageSource.Document("/a.html")))
        assertFalse(PageTheme.styled(PageSource.Url("https://example.com/")))
        assertFalse(PageTheme.styled(PageSource.Image("/a.png", null, null)))

        val css = PageTheme.css("#1e1e2e", "#cdd6f4", true, catppuccinPalette, styled = false)
        val update = PageTheme.updateScript(css)
        assertTrue(update.contains("style#agterm-theme"))
        assertTrue(update.contains("--agterm-background: #1e1e2e;"))
        val docStart = PageTheme.documentStartScript(css)
        assertTrue(docStart.contains("window!==window.top"))
        assertTrue(docStart.contains("style#agterm-theme"))
    }
}
