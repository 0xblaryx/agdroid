package dev.agdroid.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownPageTest {
    @Test fun imagesInsideFolderOnlyInOrder() {
        val md = """
            ![a](img/a.png) text <img src="b.jpg"> ![again](img/a.png)
            ![up](../secret.png) ![abs](/etc/x.png) ![web](https://x/y.png) ![home](~/z.png)
            ![doc](other.md) ![sp](my%20pic.png "title")
        """.trimIndent()
        val refs = MarkdownPage.imageReferences(md, "/Users/u/proj")
        assertEquals(listOf("img/a.png" to "/Users/u/proj/img/a.png", "b.jpg" to "/Users/u/proj/b.jpg", "my pic.png" to "/Users/u/proj/my pic.png"),
            refs.map { it.reference to it.path })
    }

    @Test fun lexicalPathStaysInside() {
        assertEquals("/r/a/b.png", MarkdownPage.lexicalPath("a/./c/../b.png", "/r"))
        assertNull(MarkdownPage.lexicalPath("../x", "/r"))
        assertNull(MarkdownPage.lexicalPath(".", "/r"))
        assertNull(MarkdownPage.lexicalPath("data:image/png;base64,AA", "/r"))
        assertNull(MarkdownPage.lexicalPath("x", "relative"))
        assertEquals("/r/x", MarkdownPage.lexicalPath("/r/x", "/r"))
        assertEquals("/r", MarkdownPage.folderOf("/r/README.md"))
    }

    @Test fun htmlEscapesAuthoredTextAndOnlyNoncedScripts() {
        val html = MarkdownPage.html("# Hi <script>alert(1)</script> \"q\"", listOf("a.png" to "data:image/png;base64,AA"), "body{}", listOf("run()"), "N0", ":where(html){}")
        assertFalse(html.contains("<script>alert"))
        assertTrue(html.contains("&lt;script&gt;alert(1)&lt;/script&gt; &quot;q&quot;"))
        assertTrue(html.contains("script-src 'nonce-N0'"))
        assertTrue(html.contains("<script nonce=\"N0\">run()</script>"))
        assertTrue(html.contains("data-images=\"{&quot;uris&quot;:[&quot;data:image/png;base64,AA&quot;],&quot;references&quot;:{&quot;a.png&quot;:0}}\""))
        assertTrue(html.contains("<style id=\"agterm-theme\">:where(html){}</style>"))
    }

    @Test fun themeCss() {
        val styled = PageTheme.css("#000000", "#ffffff", true, PageTheme.palette(true), styled = true)
        assertTrue(styled.startsWith(":where(html) { color-scheme: dark; color: #ffffff; background-color: #000000; --agterm-background: #000000;"))
        assertTrue(styled.contains("--agterm-color-15: #ffffff;"))
        val plain = PageTheme.css("#fff", "#000", false, PageTheme.palette(false), styled = false)
        assertFalse(plain.contains("color-scheme"))
        assertEquals(16, PageTheme.palette(false).size)
    }

    @Test fun linkedDocumentStaysInsideRootAndOnlyMarkdown() {
        val root = "/Users/u/proj"
        assertEquals("/Users/u/proj/docs/a.md", MarkdownPage.linkedDocument("/Users/u/proj/docs/a.md", root))
        assertEquals("/Users/u/proj/b.MARKDOWN", MarkdownPage.linkedDocument("/Users/u/proj/docs/../b.MARKDOWN", root))
        assertEquals(null, MarkdownPage.linkedDocument("/Users/u/proj/../secret.md", root)) // вне папки
        assertEquals(null, MarkdownPage.linkedDocument("/Users/u/proj/run.sh", root)) // не markdown
        assertEquals(null, MarkdownPage.linkedDocument("docs/a.md", root)) // только абсолютный
        assertEquals(null, MarkdownPage.linkedDocument("/etc/passwd.md", root))
    }

    @Test fun linksFlagReachesRenderer() {
        assertTrue(MarkdownPage.html("x", emptyList(), "", emptyList(), "n", "", links = true).contains("""data-links="local""""))
        assertFalse(MarkdownPage.html("x", emptyList(), "", emptyList(), "n", "").contains("data-links"))
        val p = PresentationPage.of(kotlinx.serialization.json.Json.parseToJsonElement(
            """{"page":"P","token":"T","identity":"README.md","source":{"markdown":{"path":"/Users/u/proj/README.md"}},"markdownLinks":{"path":"/Users/u/proj/README.md","root":"/Users/u/proj"}}""") as kotlinx.serialization.json.JsonObject)!!
        assertEquals(MarkdownLinks("/Users/u/proj/README.md", "/Users/u/proj"), p.markdownLinks)
    }

    @Test fun markdownValidationEnforcesFourMiBAndUtf8WithoutNul() {
        assertEquals(4 * 1024 * 1024, MarkdownPage.MAX_BYTES)
        assertNotNull(MarkdownPage.validate(ByteArray(MarkdownPage.MAX_BYTES) { 'x'.code.toByte() }))
        assertNull(MarkdownPage.validate(ByteArray(MarkdownPage.MAX_BYTES + 1) { 'x'.code.toByte() }))
        assertNull(MarkdownPage.validate("# hi\u0000".toByteArray()))
        assertNull(MarkdownPage.validate(byteArrayOf(0xC3.toByte(), 0x28))) // invalid UTF-8
    }

    @Test fun frontmatterAndFencedAndInlineCodeAreIgnoredWhenExtractingImages() {
        val md = """
            ---
            cover: ![fm](frontmatter.png)
            html: <img src="frontmatter2.png">
            ---
            # Doc

            ```md
            ![fenced-bt](fenced-bt.png)
            <img src="fenced-html.png">
            ```

            ~~~
            > ~~~
            ![fenced-tilde](fenced-tilde.png)
            ~~~

            ![after-tilde-with-quote](after-tilde-with-quote.png)

            > ```
            > ![quoted-fence](quoted-fence.png)
            > ```

            - ~~~
              ![list-tilde](list-tilde.png)
              ~~~

            - ~~~
            ${"\t"}![tab-list-tilde](tab-list-tilde.png)
            ${"\t"}~~~

            -${"\t"}```
            ${"\t"}![tab-marker-fence](tab-marker-fence.png)
            ${"\t"}```

            - > ~~~
              > ![list-quote-tilde](list-quote-tilde.png)
              > ~~~

            > - > ```
            >   > ![quote-list-quote](quote-list-quote.png)
            >   > ```

            1. ```md
               ![ordered-bt](ordered-bt.png)
               ```

            - item
              ```
              ![list-cont](list-cont.png)
              ```

            - ```
              ![unclosed-in-list](unclosed-in-list.png)

            ![after-unclosed](after-unclosed.png)

            - - -
              ```
            ![inside-after-thematic-break](inside-after-thematic-break.png)
              ```
            ![visible-after-thematic-break](visible-after-thematic-break.png)

            Paragraph with unmatched `backtick
            # Heading with `![in-heading-code](in-heading-code.png)` and ![real-in-heading](real-in-heading.png)

            > Multiline `code inside
            > ![in-quoted-multiline-code](in-quoted-multiline-code.png)` quote

            > Lazy `code inside
            lazy middle line
            > ![in-resumed-quote-code](in-resumed-quote-code.png)` quote

            - > List-quote `code inside
              > ![in-list-quote-code](in-list-quote-code.png)` quote

            Inline `![inline1](inline1.png)` and ``![inline2](inline2.png) `x` `` and `<img src="inline-html.png">`.
            Escaped \![escaped](escaped.png).

            Real ![one](real.png) and ![ref][r1] and ![r2].

            [r1]: sub/ref1.png
            [r2]: <sub/ref 2.png>
        """.trimIndent()
        val refs = MarkdownPage.imageReferences(md, "/Users/u/proj")
        assertEquals(
            listOf(
                "after-tilde-with-quote.png" to "/Users/u/proj/after-tilde-with-quote.png",
                "after-unclosed.png" to "/Users/u/proj/after-unclosed.png",
                "visible-after-thematic-break.png" to "/Users/u/proj/visible-after-thematic-break.png",
                "real-in-heading.png" to "/Users/u/proj/real-in-heading.png",
                "real.png" to "/Users/u/proj/real.png",
                "sub/ref1.png" to "/Users/u/proj/sub/ref1.png",
                "sub/ref 2.png" to "/Users/u/proj/sub/ref 2.png",
            ),
            refs.map { it.reference to it.path },
        )

        // Adversarial long line with tens of thousands of container markers, nested list blank lines, and distinct backtick runs stays linear
        val manyMarkers = "> ".repeat(20_000) + "![ok](ok.png)"
        assertEquals(listOf("ok.png" to "/Users/u/proj/ok.png"), MarkdownPage.imageReferences(manyMarkers, "/Users/u/proj").map { it.reference to it.path })

        val nestedLists = "- ".repeat(5_000) + "~~~\n" + "\n".repeat(5_000) + "  ".repeat(5_000) + "![in](in.png)\n" + "  ".repeat(5_000) + "~~~\n![out](out.png)"
        assertEquals(listOf("out.png" to "/Users/u/proj/out.png"), MarkdownPage.imageReferences(nestedLists, "/Users/u/proj").map { it.reference to it.path })

        val distinctTicks = buildString {
            for (len in 1..600) { repeat(len) { append('`') }; append('x') }
            append(" ![after](after.png)")
        }
        assertEquals(listOf("after.png" to "/Users/u/proj/after.png"), MarkdownPage.imageReferences(distinctTicks, "/Users/u/proj").map { it.reference to it.path })
    }

    @Test fun embeddingDeduplicatesAliasesCountsFailuresAndEnforcesBudgets() {
        val small = byteArrayOf(1, 2, 3, 4)
        val okSmall = ImagePage.ProbeResult.Ok("image/png", 10, 10)

        // 1. Aliases normalize to the same path: probed ONCE, 1 URI, all aliases map to index 0
        val aliasEmb = MarkdownEmbedding()
        val aliases = MarkdownPage.imageReferences(
            "![a](a.png) ![b](./a.png) ![c](sub/../a.png) ![d](missing.png) ![e](./missing.png)",
            "/Users/u/proj",
        )
        var fetched = mutableListOf<String>()
        for (img in aliases) {
            val room = aliasEmb.room(img) ?: continue
            assertEquals(MarkdownPage.MAX_IMAGE_BYTES - aliasEmb.totalBytes.toInt(), room)
            fetched += img.path
            if (img.path.endsWith("a.png")) aliasEmb.add(img, okSmall, small) else aliasEmb.add(img, null, null)
        }
        assertEquals(listOf("/Users/u/proj/a.png", "/Users/u/proj/missing.png"), fetched)
        assertEquals(2, aliasEmb.probeCount)
        val embedded = aliasEmb.embedded()
        assertEquals(1, embedded.uris.size)
        assertEquals(mapOf("a.png" to 0, "./a.png" to 0, "sub/../a.png" to 0), embedded.references)

        // 2. 256 distinct normalized probe cap (counting failures)
        val capEmb = MarkdownEmbedding()
        repeat(MarkdownPage.MAX_IMAGES) { i ->
            val img = MarkdownPage.Image("fail$i.png", "/r/fail$i.png")
            assertNotNull(capEmb.room(img))
            capEmb.add(img, null, null) // failure counts toward 256 cap
        }
        assertEquals(256, capEmb.probeCount)
        assertNull(capEmb.room(MarkdownPage.Image("extra.png", "/r/extra.png")))

        // 3. Shared 32 MiB byte budget
        val byteEmb = MarkdownEmbedding()
        val chunk16 = ByteArray(16 shl 20)
        val img1 = MarkdownPage.Image("1.png", "/r/1.png")
        val img2 = MarkdownPage.Image("2.png", "/r/2.png")
        val img3 = MarkdownPage.Image("3.png", "/r/3.png")
        assertEquals(32 shl 20, byteEmb.room(img1))
        byteEmb.add(img1, okSmall, chunk16)
        assertEquals(16 shl 20, byteEmb.room(img2))
        byteEmb.add(img2, okSmall, chunk16)
        assertNull(byteEmb.room(img3)) // exact 32 MiB spent

        // 4. Shared 100M pixel budget (including overflow-prone dimensions)
        val pxEmb = MarkdownEmbedding()
        val p1 = MarkdownPage.Image("p1.png", "/r/p1.png")
        val p2 = MarkdownPage.Image("p2.png", "/r/p2.png")
        val p3 = MarkdownPage.Image("p3.png", "/r/p3.png")
        val bomb = MarkdownPage.Image("bomb.png", "/r/bomb.png")
        assertNotNull(pxEmb.room(p1))
        pxEmb.add(p1, ImagePage.ProbeResult.Ok("image/png", 10_000, 5_000), small) // 50M px
        assertNotNull(pxEmb.room(p2))
        pxEmb.add(p2, ImagePage.ProbeResult.Ok("image/png", 10_000, 5_000), small) // +50M = 100M px exact
        assertEquals(100_000_000L, pxEmb.totalPixels)
        assertNull(pxEmb.room(p3)) // 100M px budget spent

        val bombEmb = MarkdownEmbedding()
        assertNotNull(bombEmb.room(bomb))
        bombEmb.add(bomb, ImagePage.ProbeResult.Ok("image/png", 65536, 65536), small)
        assertEquals(0, bombEmb.embedded().uris.size)
        assertEquals(1, bombEmb.probeCount)
    }

    @Test fun markdownLinksPathMustStayInsideImmutableRoot() {
        val valid = MarkdownLinks("/Users/u/proj/sub/../README.md", "/Users/u/proj").validated()
        assertEquals(MarkdownLinks("/Users/u/proj/README.md", "/Users/u/proj"), valid)

        // Path traversal, outside root, root="/", NUL, backslash, non-markdown all rejected
        for (bad in listOf(
            MarkdownLinks("/Users/u/proj/../secret.md", "/Users/u/proj"),
            MarkdownLinks("/etc/passwd.md", "/Users/u/proj"),
            MarkdownLinks("/Users/u/proj/notes.txt", "/Users/u/proj"),
            MarkdownLinks("/Users/u/proj/a\u0000.md", "/Users/u/proj"),
            MarkdownLinks("/Users/u/proj/sub\\a.md", "/Users/u/proj"),
            MarkdownLinks("/README.md", "/"),
            MarkdownLinks("README.md", "/Users/u/proj"),
            MarkdownLinks("/Users/u/proj/a.md", "relative"),
        )) {
            assertNull("expected null for $bad", bad.validated())
        }

        // PresentationPage.of drops invalid markdownLinks
        val escapedJson = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"page":"P","token":"T","identity":"README.md","source":{"markdown":{"path":"/Users/u/proj/README.md"}},"markdownLinks":{"path":"/Users/u/proj/../secret.md","root":"/Users/u/proj"}}"""
        ) as kotlinx.serialization.json.JsonObject
        assertNull(PresentationPage.of(escapedJson)!!.markdownLinks)
    }
}
