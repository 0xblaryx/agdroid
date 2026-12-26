package dev.agdroid.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DocumentPageTest {
    @Test fun exactFourMiBBoundaryAndUtf8NulValidation() {
        assertEquals(4 * 1024 * 1024, DocumentPage.MAX_BYTES)
        val exact = ByteArray(DocumentPage.MAX_BYTES) { 'a'.code.toByte() }
        assertNotNull(DocumentPage.page(exact))
        val over = ByteArray(DocumentPage.MAX_BYTES + 1) { 'a'.code.toByte() }
        assertNull(DocumentPage.page(over))

        // NUL byte rejected
        assertNull(DocumentPage.page("<!doctype html><p>hi\u0000</p>".toByteArray()))
        assertNull(DocumentPage.render("<!doctype html><p>hi\u0000</p>".toByteArray(), ""))

        // Invalid UTF-8 sequences rejected (lone continuation, overlong, truncated, surrogate, 0xFF)
        for (bad in listOf(
            byteArrayOf(0x80.toByte()),
            byteArrayOf(0xC0.toByte(), 0xAF.toByte()),
            byteArrayOf(0xE2.toByte(), 0x82.toByte()),
            byteArrayOf(0xED.toByte(), 0xA0.toByte(), 0x80.toByte()),
            byteArrayOf(0xFF.toByte()),
        )) {
            assertNull(DocumentPage.page(bad))
            assertNull(DocumentPage.render(bad, ""))
        }

        // Valid multi-byte UTF-8 accepted
        val utf8 = "<!doctype html><p>Привет 🚀</p>".toByteArray(Charsets.UTF_8)
        assertTrue(DocumentPage.page(utf8)!!.contains("Привет 🚀"))
    }

    @Test fun cspIsPlacedStrictlyAfterLeadingDoctypeAndBeforeAnyAuthorContent() {
        // Standard doctype with <head>
        val standard = DocumentPage.withPolicy("<!doctype html><html><head><title>t</title></head><body>ok</body></html>")
        assertTrue(standard.startsWith("<!doctype html>${DocumentPage.POLICY}<html><head>"))

        // Uppercase doctype + leading whitespace + no <head> + author script immediately after doctype
        val noHead = DocumentPage.withPolicy(" \n\t <!DOCTYPE HTML><script>alert(1)</script><p>hi</p>")
        assertTrue(noHead.startsWith(" \n\t <!DOCTYPE HTML>${DocumentPage.POLICY}<script>alert(1)</script>"))

        // UTF-8 BOM before doctype
        val withBom = DocumentPage.withPolicy("\uFEFF<!doctype html><p>bom</p>")
        assertTrue(withBom.startsWith("\uFEFF<!doctype html>${DocumentPage.POLICY}<p>bom</p>"))

        // Leading HTML comments before doctype keep standards mode and still place CSP before author content
        val withComment = DocumentPage.withPolicy("<!-- generated --><!doctype html><script>evil()</script><p>ok</p>")
        assertTrue(withComment.startsWith("<!-- generated --><!doctype html>${DocumentPage.POLICY}<script>evil()</script>"))
        val bangComment = DocumentPage.withPolicy("<!-- generated --!><!doctype html><script>evil()</script><p>ok</p>")
        assertTrue(bangComment.startsWith("<!-- generated --!><!doctype html>${DocumentPage.POLICY}<script>evil()</script>"))
        val multiComment = DocumentPage.withPolicy("\uFEFF <!-- a -->\n<!--> <!DOCTYPE html><p>ok</p>")
        assertTrue(multiComment.startsWith("\uFEFF <!-- a -->\n<!--> <!DOCTYPE html>${DocumentPage.POLICY}<p>ok</p>"))
        val unclosedComment = DocumentPage.withPolicy("<!-- unclosed <!doctype html><p>x</p>")
        assertTrue(unclosedComment.startsWith("${DocumentPage.POLICY}<!-- unclosed"))

        // Author puts <script> before <head> (must NOT wait for <head> regex!)
        val scriptBeforeHead = DocumentPage.render("<!doctype html><script>evil()</script><head><title>x</title></head><body>ok</body>", ":where(html){}")
        val policyAt = scriptBeforeHead.indexOf(DocumentPage.POLICY)
        val doctypeEnd = scriptBeforeHead.indexOf('>')
        val scriptAt = scriptBeforeHead.indexOf("<script>evil()</script>")
        assertTrue("policy must come right after doctype", policyAt == doctypeEnd + 1)
        assertTrue("policy must precede author script", policyAt < scriptAt)
        assertFalse("document must not inject FILE_GUARD script", scriptBeforeHead.contains("FILE_GUARD"))
        assertEquals(1, Regex("<script").findAll(scriptBeforeHead).count()) // only the author's inert script

        // No doctype: policy goes at index 0 before author content
        val bare = DocumentPage.withPolicy("<p>bare</p>")
        assertTrue(bare.startsWith("${DocumentPage.POLICY}<p>bare</p>"))

        // Non-whitespace text before doctype: policy goes at index 0
        val prefixed = DocumentPage.withPolicy("text<!doctype html><p>x</p>")
        assertTrue(prefixed.startsWith("${DocumentPage.POLICY}text<!doctype html>"))
    }
}
