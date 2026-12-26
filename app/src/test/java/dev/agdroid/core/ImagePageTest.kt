package dev.agdroid.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ImagePageTest {
    private fun pngHeader(w: Int, h: Int): ByteArray {
        val bb = ByteBuffer.allocate(24).order(ByteOrder.BIG_ENDIAN)
        bb.put(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        bb.putInt(13)
        bb.put("IHDR".toByteArray(Charsets.US_ASCII))
        bb.putInt(w)
        bb.putInt(h)
        return bb.array()
    }

    private fun gifHeader(sig: String, w: Int, h: Int): ByteArray {
        val bb = ByteBuffer.allocate(10).order(ByteOrder.LITTLE_ENDIAN)
        bb.put(sig.toByteArray(Charsets.US_ASCII))
        bb.putShort(w.toShort())
        bb.putShort(h.toShort())
        return bb.array()
    }

    private fun jpegHeader(w: Int, h: Int, sofMarker: Int = 0xC0): ByteArray {
        val bb = ByteBuffer.allocate(24).order(ByteOrder.BIG_ENDIAN)
        bb.put(0xFF.toByte()).put(0xD8.toByte()) // SOI
        bb.put(0xFF.toByte()).put(0xE0.toByte()).putShort(4).putShort(0) // APP0
        bb.put(0xFF.toByte()).put(sofMarker.toByte()).putShort(11) // SOF
        bb.put(8) // precision
        bb.putShort(h.toShort())
        bb.putShort(w.toShort())
        bb.put(byteArrayOf(1, 1, 0x11, 0))
        return bb.array().copyOf(bb.position())
    }

    private fun webpVp8(w: Int, h: Int): ByteArray {
        val bb = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray(Charsets.US_ASCII)).putInt(22)
        bb.put("WEBP".toByteArray(Charsets.US_ASCII))
        bb.put("VP8 ".toByteArray(Charsets.US_ASCII)).putInt(10)
        bb.put(byteArrayOf(0x00, 0x00, 0x00, 0x9D.toByte(), 0x01, 0x2A))
        bb.putShort(w.toShort()).putShort(h.toShort())
        return bb.array()
    }

    private fun webpVp8L(w: Int, h: Int): ByteArray {
        val bb = ByteBuffer.allocate(25).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray(Charsets.US_ASCII)).putInt(17)
        bb.put("WEBP".toByteArray(Charsets.US_ASCII))
        bb.put("VP8L".toByteArray(Charsets.US_ASCII)).putInt(5)
        bb.put(0x2F.toByte())
        val bits = ((w - 1) and 0x3FFF) or (((h - 1) and 0x3FFF) shl 14)
        bb.putInt(bits)
        return bb.array()
    }

    private fun webpVp8X(w: Int, h: Int): ByteArray {
        val bb = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray(Charsets.US_ASCII)).putInt(22)
        bb.put("WEBP".toByteArray(Charsets.US_ASCII))
        bb.put("VP8X".toByteArray(Charsets.US_ASCII)).putInt(10)
        bb.putInt(0) // flags
        val wm = w - 1; val hm = h - 1
        bb.put((wm and 0xFF).toByte()).put(((wm ushr 8) and 0xFF).toByte()).put(((wm ushr 16) and 0xFF).toByte())
        bb.put((hm and 0xFF).toByte()).put(((hm ushr 8) and 0xFF).toByte()).put(((hm ushr 16) and 0xFF).toByte())
        return bb.array()
    }

    @Test fun exactPixelLimitAndOverflowSafety() {
        assertTrue(ImagePage.allowsPixels(10_000, 10_000))
        assertTrue(ImagePage.allowsPixels(100_000_000, 1))
        assertFalse(ImagePage.allowsPixels(10_000, 10_001))
        assertFalse(ImagePage.allowsPixels(100_000_001, 1))
        // 65536 * 65536 overflows 32-bit signed Int to 0!
        assertFalse(ImagePage.allowsPixels(65536, 65536))
        assertFalse(ImagePage.allowsPixels(Int.MAX_VALUE, 2))
        assertFalse(ImagePage.allowsPixels(Long.MAX_VALUE, Long.MAX_VALUE))
        assertFalse(ImagePage.allowsPixels(0, 100))
        assertFalse(ImagePage.allowsPixels(-10, 10))
    }

    @Test fun probesAllFourFormatsAndRejectsFalseMimeOrOversizedHeaders() {
        assertEquals(ImagePage.ProbeResult.Ok("image/png", 320, 240), ImagePage.probe(pngHeader(320, 240)))
        assertEquals(ImagePage.ProbeResult.Ok("image/gif", 64, 48), ImagePage.probe(gifHeader("GIF89a", 64, 48)))
        assertEquals(ImagePage.ProbeResult.Ok("image/gif", 12, 34), ImagePage.probe(gifHeader("GIF87a", 12, 34)))
        assertEquals(ImagePage.ProbeResult.Ok("image/jpeg", 800, 600), ImagePage.probe(jpegHeader(800, 600)))
        assertEquals(ImagePage.ProbeResult.Ok("image/jpeg", 400, 300), ImagePage.probe(jpegHeader(400, 300, sofMarker = 0xC2)))
        assertEquals(ImagePage.ProbeResult.Ok("image/webp", 512, 256), ImagePage.probe(webpVp8(512, 256)))
        assertEquals(ImagePage.ProbeResult.Ok("image/webp", 128, 96), ImagePage.probe(webpVp8L(128, 96)))
        assertEquals(ImagePage.ProbeResult.Ok("image/webp", 1920, 1080), ImagePage.probe(webpVp8X(1920, 1080)))

        // Integer-overflow decompression bomb in PNG IHDR (65536x65536) and exact 100M+1 boundary
        assertEquals(ImagePage.ProbeResult.TooManyPixels, ImagePage.probe(pngHeader(65536, 65536)))
        assertEquals(ImagePage.ProbeResult.TooManyPixels, ImagePage.probe(pngHeader(10_000, 10_001)))
        assertEquals(ImagePage.ProbeResult.Ok("image/png", 10_000, 10_000), ImagePage.probe(pngHeader(10_000, 10_000)))

        // False MIME types (HTML, SVG, text, PDF) and truncated headers
        for (bad in listOf(
            "<html><script>alert(1)</script></html>".toByteArray(),
            "<svg xmlns='http://www.w3.org/2000/svg'><script>alert(1)</script></svg>".toByteArray(),
            "%PDF-1.7".toByteArray(),
            byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A), // truncated PNG
            pngHeader(0, 10),
        )) {
            assertEquals(ImagePage.ProbeResult.NotAnImage, ImagePage.probe(bad))
        }
    }

    @Test fun exactMaxBytesBoundary() {
        val exact = pngHeader(10, 10)
        assertEquals(ImagePage.ProbeResult.Ok("image/png", 10, 10), ImagePage.probe(exact, maxBytes = exact.size))
        assertEquals(ImagePage.ProbeResult.TooLarge, ImagePage.probe(exact, maxBytes = exact.size - 1))
        assertEquals(64 * 1024 * 1024, ImagePage.MAX_BYTES)
        assertEquals(100_000_000L, ImagePage.MAX_PIXELS)
        assertNull(ImagePage.sniffMime("plain text".toByteArray()))
    }

    @Test fun standaloneImageHtmlUsesContainAndNoScript() {
        val html = ImagePage.html("data:image/png;base64,AA==", ":where(html){}")
        assertTrue(html.startsWith("<!doctype html>"))
        assertTrue(html.contains("object-fit:contain"))
        assertTrue(html.contains("default-src 'none'; img-src data:; style-src 'unsafe-inline'"))
        assertFalse(html.contains("<script"))
    }
}
