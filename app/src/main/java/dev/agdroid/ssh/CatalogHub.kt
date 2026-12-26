package dev.agdroid.ssh

/**
 * Один поток каталога на мак для всего процесса: экран сессий и фоновая служба берут один и тот же
 * [CatalogStream] по ключу и отпускают его; последний отпустивший останавливает поток. Ключ включает host key,
 * чтобы после повторного сопряжения не жил поток со старым пиннингом.
 */
class CatalogHub(private val make: (connect: () -> HostConnection) -> CatalogStream = { CatalogStream(it) }) {
    private class Entry(val stream: CatalogStream, var refs: Int)
    private val entries = mutableMapOf<String, Entry>()
    /** Остановка, переживающая уход всех ссылок: повторный вход на экран не начинает дозвон к отклонённому хосту. */
    private val stopped = mutableMapOf<String, CatalogStream.Status.Refused>()

    @Synchronized
    fun acquire(key: String, connect: () -> HostConnection): CatalogStream {
        val e = entries.getOrPut(key) { Entry(make(connect), 0) }
        if (e.refs++ == 0) {
            val saved = stopped[key]
            if (saved != null) e.stream.restoreStopped(saved) else e.stream.start()
        }
        return e.stream
    }

    fun release(key: String, stream: CatalogStream) {
        val toStop = synchronized(this) {
            val e = entries[key]?.takeIf { it.stream === stream } ?: return
            if (--e.refs == 0) {
                val status = e.stream.stopToCache()
                if (status != null) stopped[key] = status else stopped.remove(key)
                entries.remove(key)
                e.stream
            } else null
        }
        toStop?.stop()
    }

    /** Возврат в приложение (уже в RESUMED): разбудить потоки, остановленные только из-за подтверждения личности. */
    @Synchronized
    fun rearmPresence() {
        stopped.entries.removeAll { it.value.stop == CatalogStream.StopReason.PRESENCE_NEEDED }
        entries.values.forEach { it.stream.onForegroundReturn() }
    }

    /** Хост забыт: атомарно отцепляем активный поток и снимаем сохранённую остановку; поздние release() игнорируются. */
    fun forget(key: String) {
        val retired = synchronized(this) {
            stopped.remove(key)
            entries.remove(key)?.stream
        }
        retired?.stop()
    }

    companion object { val shared = CatalogHub() }
}
