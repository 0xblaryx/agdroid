package dev.agdroid.ssh

import com.trilead.ssh2.Session
import dev.agdroid.core.PageAttach
import dev.agdroid.core.PageServeFrame
import dev.agdroid.core.Remote
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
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
fun HostConnection.pageServe(token: String, beforeExec: () -> Boolean = { true }, onClosed: () -> Unit = {}): PageServeClient =
    PageServeClient(open(Remote.agtermctl("session overlay page-serve ${Remote.shQuote(token)}"), beforeExec = beforeExec), onClosed)

/**
 * Клиент канала `page-serve`: [fetch] просит файл по абсолютному пути на маке и ждёт ответ целиком.
 * Не больше 8 запросов в полёте, как у мака: лишние ждут своей очереди, а не получают отказ.
 */
class PageServeClient(private val session: Session, private val onClosed: () -> Unit) : AutoCloseable {
    class Response(val mimeType: String, val body: ByteArray)
    class Failed(message: String) : IOException(message)

    private class Pending {
        val done = CountDownLatch(1)
        var mime = "application/octet-stream"
        val body = ByteArrayOutputStream()
        var error: String? = null
        var stamp: kotlinx.serialization.json.JsonObject? = null
        var offset = 0L
        var unchanged = false
        var reply: String? = null
    }

    /** Ответ на `log.tail`: null — файл не менялся с [stamp]. */
    class LogRead(val stamp: kotlinx.serialization.json.JsonObject, val offset: Long, val bytes: ByteArray)

    private class SlotPool(val max: Int) {
        val lock = Object()
        var used = 0
    }

    private val out: OutputStream = session.stdin
    private val stateLock = Any()
    private val writeLock = Any()
    private val nextId = AtomicInteger(1)
    private val pending = ConcurrentHashMap<Int, Pending>()
    private val inFlight = SlotPool(MAX_IN_FLIGHT)
    // у мака у bridge свои 8 мест: запрос, который ждёт человека на маке, не держит загрузку файлов
    private val bridges = SlotPool(MAX_IN_FLIGHT)
    @Volatile var closed = false
        private set
    /** Тестовый хук внутри `writeLock` прямо перед сетевой записью (проверка неблокирующего `retire()`). */
    @Volatile internal var onBeforeWrite: (() -> Unit)? = null

    init {
        thread(name = "page-serve", isDaemon = true) {
            try {
                session.stdout.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        if (line.length > PageServeFrame.MAX_LINE) break
                        val f = PageServeFrame.parse(line) ?: break
                        val p = pending[f.id] ?: continue
                        when (f) {
                            is PageServeFrame.Head -> p.mime = f.mimeType
                            is PageServeFrame.Chunk -> p.body.write(f.data)
                            is PageServeFrame.End -> finish(f.id)
                            is PageServeFrame.Failure -> { p.error = f.error; finish(f.id) }
                            is PageServeFrame.LogHead -> { p.stamp = f.stamp; p.offset = f.offset }
                            is PageServeFrame.LogUnchanged -> { p.unchanged = true; finish(f.id) }
                            is PageServeFrame.Reply -> { p.reply = f.response; finish(f.id) }
                            is PageServeFrame.Other -> {}
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                retire()
                runCatching { session.close() }
                onClosed()
            }
        }
    }

    private fun finish(id: Int) { pending.remove(id)?.done?.countDown() }

    /**
     * Логически закрывает клиент синхронно под коротким [stateLock] (без ожидания сетевого вывода [writeLock]):
     * будит ожидающие слоты, проваливает все активные запросы и запрещает новые записи.
     */
    fun retire() {
        val toFail = synchronized(stateLock) {
            if (closed) return
            closed = true
            pending.entries.toList().also { pending.clear() }
        }
        synchronized(inFlight.lock) { inFlight.lock.notifyAll() }
        synchronized(bridges.lock) { bridges.lock.notifyAll() }
        toFail.forEach { (_, p) -> p.error = "channel closed"; p.done.countDown() }
    }

    /** Хвост лог-файла страницы (`log.tail`); null — не менялся с [stamp]. [Failed] — файла нет, отказ или обрыв. */
    fun tail(stamp: kotlinx.serialization.json.JsonObject?, timeoutMs: Long = 30_000): LogRead? {
        val p = request(timeoutMs) { id -> PageServeFrame.logTail(id, stamp) }
        if (p.unchanged) return null
        return LogRead(p.stamp ?: throw Failed("no log head"), p.offset, p.body.toByteArray())
    }

    /** Файл с мака; [Failed] — отказ мака (вне папки страницы, нет файла) или обрыв канала. */
    fun fetch(path: String, timeoutMs: Long = 30_000): Response {
        val p = request(timeoutMs) { id -> PageServeFrame.resource(id, path) }
        return Response(p.mime, p.body.toByteArray())
    }

    /**
     * Запрос страницы к маку (`bridge`): ответ мака строкой JSON; [Failed] — отказ мака (`failure`) или обрыв.
     * Ответ может ждать человека на маке (`ask.open`), поэтому срок долгий; отмены у bridge нет.
     */
    fun bridge(request: String, timeoutMs: Long = BRIDGE_TIMEOUT_MS): String =
        request(timeoutMs, bridges, cancel = false) { id -> PageServeFrame.bridge(id, request) }.reply ?: throw Failed("no reply")

    private fun request(timeoutMs: Long, slots: SlotPool = inFlight, cancel: Boolean = true, frame: (Int) -> String): Pending {
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(1))
        synchronized(slots.lock) {
            while (!closed && slots.used >= slots.max) {
                val leftMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
                if (leftMs <= 0) throw Failed("timeout")
                try {
                    slots.lock.wait(leftMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw Failed("channel closed")
                }
            }
            if (closed) throw Failed("channel closed")
            slots.used++
        }
        try {
            val id = nextId.getAndIncrement()
            val p = Pending()
            val wire = frame(id)
            // writeLock сериализует вывод, а короткий stateLock (никогда не держится поверх I/O)
            // атомарно проверяет closed и регистрирует pending до записи: retire() не блокируется на I/O.
            synchronized(writeLock) {
                synchronized(stateLock) {
                    if (closed) throw Failed("channel closed")
                    pending[id] = p
                }
                try {
                    onBeforeWrite?.invoke()
                    if (closed) {
                        synchronized(stateLock) { pending.remove(id) }
                        throw Failed("channel closed")
                    }
                    out.write((wire + "\n").toByteArray())
                    out.flush()
                } catch (e: Throwable) {
                    synchronized(stateLock) { pending.remove(id) }
                    throw e
                }
            }
            val waitMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()).coerceAtLeast(1)
            if (!p.done.await(waitMs, TimeUnit.MILLISECONDS)) {
                pending.remove(id)
                if (cancel) runCatching { send(PageServeFrame.cancel(id)) }
                throw Failed("timeout")
            }
            p.error?.let { throw Failed(it) }
            return p
        } finally {
            synchronized(slots.lock) {
                slots.used--
                slots.lock.notifyAll()
            }
        }
    }

    private fun send(line: String) = synchronized(writeLock) {
        synchronized(stateLock) { if (closed) throw Failed("channel closed") }
        out.write((line + "\n").toByteArray())
        out.flush()
    }

    override fun close() { retire(); runCatching { session.close() } }

    companion object {
        const val MAX_IN_FLIGHT = 8
        const val BRIDGE_TIMEOUT_MS = 15 * 60_000L
    }
}
