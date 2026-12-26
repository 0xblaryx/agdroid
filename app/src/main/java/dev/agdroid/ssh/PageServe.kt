package dev.agdroid.ssh

import com.trilead.ssh2.Session
import dev.agdroid.core.PageAttach
import dev.agdroid.core.PageServeFrame
import dev.agdroid.core.Remote
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** Открыть page-строку на телефоне: страница с одноразовым токеном (04 §2.2). */
fun HostConnection.pageAttach(session: String): PageAttach.Result = pageClaim(PageAttach.args(session))

/** Захват страницы по разовой команде [args] (`page-attach` строки или `sidebar panel attach` окна). */
fun HostConnection.pageClaim(args: String): PageAttach.Result = try {
    val r = run(Remote.agtermctl(args))
    PageAttach.parse(r.status, r.stdout)
} catch (e: Exception) {
    PageAttach.Result.NoAnswer
}

/** Канал файлов страницы по токену: `exec agtermctl session overlay page-serve <token>`, без pty (04 §4.1). */
fun HostConnection.pageServe(token: String, onClosed: () -> Unit = {}): PageServeClient =
    PageServeClient(open(Remote.agtermctl("session overlay page-serve ${Remote.shQuote(token)}")), onClosed)

/**
 * Читает одну строку до `\n` не длиннее [maxBytes] байт без неограниченной буферизации.
 * Возвращает null на EOF или при превышении [maxBytes].
 */
internal fun readBoundedLine(input: InputStream, maxBytes: Int): String? {
    val buf = ByteArrayOutputStream(minOf(maxBytes, 4096))
    var count = 0
    while (true) {
        val b = input.read()
        if (b < 0) return if (count == 0) null else buf.toString(Charsets.UTF_8.name())
        if (b == '\n'.code) {
            val bytes = buf.toByteArray()
            val len = if (bytes.isNotEmpty() && bytes[bytes.size - 1] == '\r'.code.toByte()) bytes.size - 1 else bytes.size
            return String(bytes, 0, len, Charsets.UTF_8)
        }
        if (count >= maxBytes) return null
        buf.write(b)
        count++
    }
}

/**
 * Клиент канала `page-serve`: [fetch] просит файл по абсолютному пути на маке и ждёт ответ целиком,
 * обрывая передачу по [maxBytes] на уровне входящих кусков до декодирования base64 и буферизации.
 * Не больше 8 запросов в полёте, как у мака: лишние ждут своей очереди, а не получают отказ.
 */
class PageServeClient(private val session: Session, private val onClosed: () -> Unit) : AutoCloseable {
    class Response(val mimeType: String, val body: ByteArray)
    open class Failed(message: String) : IOException(message)
    class TooLarge(val limit: Int) : Failed("response exceeds $limit bytes")

    private class Pending(val maxBytes: Int? = null) {
        val done = CountDownLatch(1)
        var mime = "application/octet-stream"
        val body = ByteArrayOutputStream()
        var received: Long = 0L
        @Volatile var aborted = false
        var error: Failed? = null
        var stamp: kotlinx.serialization.json.JsonObject? = null
        var offset = 0L
        var unchanged = false
        var reply: String? = null
    }

    /** Ответ на `log.tail`: null — файл не менялся с [stamp]. */
    class LogRead(val stamp: kotlinx.serialization.json.JsonObject, val offset: Long, val bytes: ByteArray)

    private val out: OutputStream = session.stdin
    private val nextId = AtomicInteger(1)
    private val pending = ConcurrentHashMap<Int, Pending>()
    private val inFlight = Semaphore(MAX_IN_FLIGHT)
    // у мака у bridge свои 8 мест: запрос, который ждёт человека на маке, не держит загрузку файлов
    private val bridges = Semaphore(MAX_IN_FLIGHT)
    @Volatile var closed = false
        private set

    init {
        thread(name = "page-serve", isDaemon = true) {
            try {
                BufferedInputStream(session.stdout, 16 * 1024).use { input ->
                    while (true) {
                        val line = readBoundedLine(input, PageServeFrame.MAX_LINE) ?: break
                        val f = PageServeFrame.parse(line) { id, decodedSize ->
                            val p = pending[id] ?: return@parse false
                            val limit = p.maxBytes ?: return@parse true
                            !p.aborted && p.received + decodedSize.toLong() <= limit.toLong()
                        } ?: break
                        val p = pending[f.id] ?: continue
                        when (f) {
                            is PageServeFrame.Head -> p.mime = f.mimeType
                            is PageServeFrame.ChunkOverflow -> abortTooLarge(f.id, p)
                            is PageServeFrame.Chunk -> {
                                val limit = p.maxBytes
                                if (p.aborted || (limit != null && p.received + f.data.size.toLong() > limit.toLong())) {
                                    abortTooLarge(f.id, p)
                                } else {
                                    p.received += f.data.size.toLong()
                                    p.body.write(f.data)
                                }
                            }
                            is PageServeFrame.End -> finish(f.id)
                            is PageServeFrame.Failure -> { p.error = Failed(f.error); finish(f.id) }
                            is PageServeFrame.LogHead -> { p.stamp = f.stamp; p.offset = f.offset }
                            is PageServeFrame.LogUnchanged -> { p.unchanged = true; finish(f.id) }
                            is PageServeFrame.Reply -> { p.reply = f.response; finish(f.id) }
                            is PageServeFrame.Other -> {}
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                closed = true
                pending.keys.toList().forEach { id -> pending[id]?.let { if (it.error == null) it.error = Failed("channel closed") }; finish(id) }
                runCatching { session.close() }
                onClosed()
            }
        }
    }

    private fun abortTooLarge(id: Int, p: Pending) {
        p.aborted = true
        p.body.reset()
        p.error = TooLarge(p.maxBytes ?: 0)
        runCatching { send(PageServeFrame.cancel(id)) }
        finish(id)
    }

    private fun finish(id: Int) { pending.remove(id)?.done?.countDown() }

    /** Хвост лог-файла страницы (`log.tail`); null — не менялся с [stamp]. [Failed] — файла нет, отказ или обрыв. */
    fun tail(stamp: kotlinx.serialization.json.JsonObject?, timeoutMs: Long = 30_000): LogRead? {
        val p = request(timeoutMs) { id -> PageServeFrame.logTail(id, stamp) }
        if (p.unchanged) return null
        return LogRead(p.stamp ?: throw Failed("no log head"), p.offset, p.body.toByteArray())
    }

    /** Файл с мака; [maxBytes] ограничивает ответ на уровне кусков до декодирования base64 и буферизации. */
    fun fetch(path: String, timeoutMs: Long = 30_000, maxBytes: Int? = null): Response {
        if (maxBytes != null && maxBytes < 0) throw TooLarge(maxBytes)
        val p = request(timeoutMs, maxBytes = maxBytes) { id -> PageServeFrame.resource(id, path) }
        return Response(p.mime, p.body.toByteArray())
    }

    /**
     * Запрос страницы к маку (`bridge`): ответ мака строкой JSON; [Failed] — отказ мака (`failure`) или обрыв.
     * Ответ может ждать человека на маке (`ask.open`), поэтому срок долгий; отмены у bridge нет.
     */
    fun bridge(request: String, timeoutMs: Long = BRIDGE_TIMEOUT_MS): String =
        request(timeoutMs, bridges, cancel = false) { id -> PageServeFrame.bridge(id, request) }.reply ?: throw Failed("no reply")

    private fun request(
        timeoutMs: Long,
        slots: Semaphore = inFlight,
        cancel: Boolean = true,
        maxBytes: Int? = null,
        frame: (Int) -> String,
    ): Pending {
        if (closed) throw Failed("channel closed")
        if (!slots.tryAcquire(timeoutMs, TimeUnit.MILLISECONDS)) throw Failed("timeout")
        try {
            val id = nextId.getAndIncrement()
            val p = Pending(maxBytes)
            pending[id] = p
            send(frame(id))
            if (!p.done.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                pending.remove(id)
                if (cancel) runCatching { send(PageServeFrame.cancel(id)) }
                throw Failed("timeout")
            }
            p.error?.let { throw it }
            return p
        } finally { slots.release() }
    }

    private fun send(line: String) = synchronized(out) { out.write((line + "\n").toByteArray()); out.flush() }

    override fun close() { closed = true; runCatching { session.close() } }

    companion object {
        const val MAX_IN_FLIGHT = 8
        const val BRIDGE_TIMEOUT_MS = 15 * 60_000L
    }
}
