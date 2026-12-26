package dev.agdroid.core

/**
 * Страница картинки (`agtermCore/Sources/agtermCore/ImagePage.swift`, `agterm/Views/ImageProbe.swift`):
 * жёсткий предел 64 MiB и 100M пикселей, проверка сигнатуры (PNG/JPEG/GIF/WebP) и размеров по заголовку
 * до полного декодирования, отображение целиком в окне (`object-fit: contain`).
 */
object ImagePage {
    const val MAX_BYTES = 64 shl 20
    const val MAX_PIXELS = 100_000_000L

    data class Dimensions(val width: Long, val height: Long)

    sealed interface ProbeResult {
        data class Ok(val mimeType: String, val width: Long, val height: Long) : ProbeResult {
            val pixels: Long get() = width * height
        }
        data object TooLarge : ProbeResult
        data object NotAnImage : ProbeResult
        data object TooManyPixels : ProbeResult
    }

    /** Проверка лимита пикселей без переполнения: [width] * [height] <= [MAX_PIXELS]. */
    fun allowsPixels(width: Long, height: Long): Boolean {
        if (width <= 0L || height <= 0L) return false
        return width <= MAX_PIXELS / height
    }

    fun allowsPixels(width: Int, height: Int): Boolean = allowsPixels(width.toLong(), height.toLong())

    /**
     * Тип картинки по магическим байтам (`ImagePage.mimeType(sniffing:)`): только PNG, JPEG, GIF и WebP.
     * Всё прочее (включая SVG, HTML и произвольный текст с поддельным MIME) отклоняется.
     */
    fun sniffMime(data: ByteArray): String? {
        if (startsWith(data, PNG_SIG)) return "image/png"
        if (startsWith(data, JPEG_SIG)) return "image/jpeg"
        if (startsWith(data, GIF87A_SIG) || startsWith(data, GIF89A_SIG)) return "image/gif"
        if (data.size >= 12 && startsWith(data, RIFF_SIG) &&
            data[8] == 'W'.code.toByte() && data[9] == 'E'.code.toByte() &&
            data[10] == 'B'.code.toByte() && data[11] == 'P'.code.toByte()
        ) return "image/webp"
        return null
    }

    /** Размеры картинки из заголовка контейнера без декодирования пикселей. */
    fun dimensions(data: ByteArray, mimeType: String? = sniffMime(data)): Dimensions? = when (mimeType) {
        "image/png" -> pngDimensions(data)
        "image/jpeg" -> jpegDimensions(data)
        "image/gif" -> gifDimensions(data)
        "image/webp" -> webpDimensions(data)
        else -> null
    }

    /** Полная проверка байтов до декодирования битмапа. */
    fun probe(data: ByteArray, maxBytes: Int = MAX_BYTES): ProbeResult {
        if (data.size > maxBytes) return ProbeResult.TooLarge
        val mime = sniffMime(data) ?: return ProbeResult.NotAnImage
        val dims = dimensions(data, mime) ?: return ProbeResult.NotAnImage
        if (!allowsPixels(dims.width, dims.height)) return ProbeResult.TooManyPixels
        return ProbeResult.Ok(mime, dims.width, dims.height)
    }

    /** Страница отдельной картинки (`ImagePage.html`): целиком по экрану с сохранением пропорций (`contain`), без JS. */
    fun html(src: String, themeCss: String): String =
        "<!doctype html><html><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">" +
            "<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; img-src data:; style-src 'unsafe-inline'\">" +
            "<style id=\"agterm-theme\">$themeCss</style>" +
            "<style>html,body{margin:0;width:100%;height:100%;background-color:var(--agterm-background);overflow:hidden}" +
            "img{display:block;width:100%;height:100%;object-fit:contain}</style></head>" +
            "<body><img alt=\"\" src=\"${MarkdownPage.escaped(src)}\"></body></html>"

    private fun pngDimensions(data: ByteArray): Dimensions? {
        if (data.size < 24 || !startsWith(data, PNG_SIG)) return null
        if (u32be(data, 8) != 13L) return null
        if (data[12] != 'I'.code.toByte() || data[13] != 'H'.code.toByte() ||
            data[14] != 'D'.code.toByte() || data[15] != 'R'.code.toByte()
        ) return null
        val w = u32be(data, 16)
        val h = u32be(data, 20)
        return if (w > 0L && h > 0L) Dimensions(w, h) else null
    }

    private fun gifDimensions(data: ByteArray): Dimensions? {
        if (data.size < 10) return null
        if (!startsWith(data, GIF87A_SIG) && !startsWith(data, GIF89A_SIG)) return null
        val w = u16le(data, 6).toLong()
        val h = u16le(data, 8).toLong()
        return if (w > 0L && h > 0L) Dimensions(w, h) else null
    }

    private fun jpegDimensions(data: ByteArray): Dimensions? {
        if (data.size < 4 || !startsWith(data, JPEG_SIG)) return null
        var pos = 2
        while (pos < data.size) {
            if ((data[pos].toInt() and 0xFF) != 0xFF) return null
            while (pos < data.size && (data[pos].toInt() and 0xFF) == 0xFF) pos++
            if (pos >= data.size) return null
            val marker = data[pos].toInt() and 0xFF
            pos++
            if (marker == 0xD9 || marker == 0xDA) return null // EOI / SOS без SOF
            if (marker == 0x01 || marker in 0xD0..0xD8) continue
            if (pos + 2 > data.size) return null
            val segLen = u16be(data, pos)
            if (segLen < 2 || pos + segLen > data.size) return null
            val isSof = marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC
            if (isSof) {
                if (segLen < 7) return null
                val h = u16be(data, pos + 3).toLong()
                val w = u16be(data, pos + 5).toLong()
                return if (w > 0L && h > 0L) Dimensions(w, h) else null
            }
            pos += segLen
        }
        return null
    }

    private fun webpDimensions(data: ByteArray): Dimensions? {
        if (data.size < 16) return null
        val fourcc = String(data, 12, 4, Charsets.US_ASCII)
        return when (fourcc) {
            "VP8 " -> {
                if (data.size < 30) return null
                // keyframe bit (bit 0 of byte 20) == 0 и стартовый код 9D 01 2A
                if ((data[20].toInt() and 1) != 0) return null
                if ((data[23].toInt() and 0xFF) != 0x9D || (data[24].toInt() and 0xFF) != 0x01 ||
                    (data[25].toInt() and 0xFF) != 0x2A
                ) return null
                val w = (u16le(data, 26) and 0x3FFF).toLong()
                val h = (u16le(data, 28) and 0x3FFF).toLong()
                if (w > 0L && h > 0L) Dimensions(w, h) else null
            }
            "VP8L" -> {
                if (data.size < 25 || (data[20].toInt() and 0xFF) != 0x2F) return null
                val bits = u32le(data, 21)
                val w = (bits and 0x3FFFL) + 1L
                val h = ((bits ushr 14) and 0x3FFFL) + 1L
                Dimensions(w, h)
            }
            "VP8X" -> {
                if (data.size < 30 || u32le(data, 16) < 10L) return null
                val w = u24le(data, 24) + 1L
                val h = u24le(data, 27) + 1L
                Dimensions(w, h)
            }
            else -> null
        }
    }

    private fun startsWith(data: ByteArray, prefix: ByteArray): Boolean {
        if (data.size < prefix.size) return false
        for (i in prefix.indices) if (data[i] != prefix[i]) return false
        return true
    }

    private fun u16be(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)

    private fun u16le(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)

    private fun u24le(b: ByteArray, o: Int): Long =
        (b[o].toLong() and 0xFFL) or ((b[o + 1].toLong() and 0xFFL) shl 8) or ((b[o + 2].toLong() and 0xFFL) shl 16)

    private fun u32be(b: ByteArray, o: Int): Long =
        ((b[o].toLong() and 0xFFL) shl 24) or ((b[o + 1].toLong() and 0xFFL) shl 16) or
            ((b[o + 2].toLong() and 0xFFL) shl 8) or (b[o + 3].toLong() and 0xFFL)

    private fun u32le(b: ByteArray, o: Int): Long =
        (b[o].toLong() and 0xFFL) or ((b[o + 1].toLong() and 0xFFL) shl 8) or
            ((b[o + 2].toLong() and 0xFFL) shl 16) or ((b[o + 3].toLong() and 0xFFL) shl 24)

    private val PNG_SIG = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
    private val JPEG_SIG = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
    private val GIF87A_SIG = "GIF87a".toByteArray(Charsets.US_ASCII)
    private val GIF89A_SIG = "GIF89a".toByteArray(Charsets.US_ASCII)
    private val RIFF_SIG = "RIFF".toByteArray(Charsets.US_ASCII)
}
