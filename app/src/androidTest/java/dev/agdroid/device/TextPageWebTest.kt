package dev.agdroid.device

import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.agdroid.ui.TextController
import dev.agdroid.ui.textPageHtml
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** Текстовая страница в настоящем WebView: что в файле, то и на экране, и текст файла не становится разметкой. */
@RunWith(AndroidJUnit4::class)
class TextPageWebTest {
    private val main = InstrumentationRegistry.getInstrumentation()
    private lateinit var web: WebView

    @After fun tearDown() = main.runOnMainSync { web.destroy() }

    private fun open(path: String, text: String): TextController {
        lateinit var c: TextController
        main.runOnMainSync {
            c = TextController(log = false, follow = false, path = path)
            web = WebView(main.targetContext).apply {
                settings.javaScriptEnabled = true
                val exactly = android.view.View.MeasureSpec.EXACTLY
                measure(android.view.View.MeasureSpec.makeMeasureSpec(1080, exactly), android.view.View.MeasureSpec.makeMeasureSpec(1500, exactly))
                layout(0, 0, 1080, 1500)
                webViewClient = object : WebViewClient() { override fun onPageFinished(view: WebView, url: String?) { c.ready.complete(Unit) } }
                loadDataWithBaseURL("https://text.agterm-page.invalid/", textPageHtml("", true) { n -> main.targetContext.assets.open(n).bufferedReader().use { it.readText() } }, "text/html", "utf-8", null)
            }
            c.web = web
        }
        on { c.show(text) }
        return c
    }

    private fun <T> on(f: suspend () -> T): T = runBlocking(kotlinx.coroutines.Dispatchers.Main) { withTimeout(10_000) { f() } }
    private fun TextController.eval(js: String) = on { this@eval.js(js) }

    private val lines = "Array.from(document.querySelectorAll('#t>div')).map(e=>e.textContent).join('\\n')"

    @Test fun codeIsColoredButStaysTextAndSearchable() {
        val text = "val a = \"<img src=x onerror=\\\"window.hacked=1\\\">&amp;\" // note\n/* two\nlines */\nfun b() {}"
        val c = open("/a/Main.kt", text)
        assertEquals("true", c.eval("$lines===${kotlinx.serialization.json.JsonPrimitive(text)}"))
        assertEquals("0", c.eval("document.images.length"))
        assertEquals("true", c.eval("document.querySelectorAll('.hljs-keyword').length>0&&document.querySelectorAll('#L3 .hljs-comment').length===1"))
        // совпадение проходит через границу подсветки
        on { c.search("val a = \"<img") }
        assertEquals(1, c.state.value.matches)
        assertEquals("\"val a = \\\"\\u003Cimg\"", c.eval("Array.from(document.querySelectorAll('mark.cur')).map(e=>e.textContent).join('')"))
    }

    @Test fun aDiffSavedWithColorsKeepsItsChangesAndEachFileItsLanguage() {
        val e = "\u001b["
        val c = open("/a/x.patch", "--- a/A.kt\n+++ b/A.kt\n@@ -1,2 +1,2 @@\n fun a() {}\n$e" + "31m-val x = 1$e" + "m\n$e" + "32m+val x = 2$e" + "m\n--- a/b.txt\n+++ b/b.txt\n@@ -1 +1 @@\n-val x\n+val y\n")
        assertEquals(2, c.state.value.changes?.count)
        assertEquals("\"+val x = 2\"", c.eval("document.querySelector('.da').textContent"))
        assertEquals("\"3 0\"", c.eval("document.querySelectorAll('#L4 .hljs-keyword,#L5 .hljs-keyword,#L6 .hljs-keyword').length+' '+document.querySelectorAll('#L10 .hljs-keyword,#L11 .hljs-keyword').length"))
    }

    // длинная строка расширяла окно, каким его видит скрипт, и «следующее изменение» считалось уже показанным
    @Test fun steppingToAChangeBelowTheScreenScrollsToItEvenWithLongLines() {
        val rows = (1..200).joinToString("\n") { " " + "long ".repeat(80) }
        val c = open("/a/x.diff", "--- a/x\n+++ b/x\n@@ -1,200 +1,201 @@\n$rows\n+added\n")
        on { c.stepChange(true) }
        assertEquals("true", c.eval("(()=>{const r=document.querySelector('.da').getBoundingClientRect();return r.top>=0&&r.bottom<=document.documentElement.clientHeight})()"))
    }
}
